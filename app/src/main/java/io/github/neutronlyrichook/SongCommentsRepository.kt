package io.github.neutronlyrichook

import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Song comment repository ported from Lyrico's `CommentRepository`.
 *
 * Flow: local track (title/artist/album) -> search candidates on the target platform -> score with
 * [CommentMatchUtils] -> fetch comments / album comments / floor replies. All calls are blocking and
 * must be invoked from a worker thread; results are cached in memory like the Lyrico app.
 */
internal class SongCommentsRepository {
    private val ne = NeCommentsApi()
    private val qm = QmCommentsApi()
    private val kg = KgCommentsApi()

    private val pool = Executors.newFixedThreadPool(3) { runnable ->
        Thread(runnable, "NLH-SongComments-Net").apply { isDaemon = true }
    }

    private class LruCache<K, V>(private val maxSize: Int) {
        private val map = object : LinkedHashMap<K, V>(maxSize, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxSize
        }

        @Synchronized
        fun get(key: K): V? = map[key]

        @Synchronized
        fun put(key: K, value: V) {
            map[key] = value
        }
    }

    private val pageCache = LruCache<String, MusicCommentPage>(64)
    private val matchCache = LruCache<String, PlatformSong>(256)

    val supportedPlatforms: List<CommentPlatform> = listOf(
        CommentPlatform.NE, CommentPlatform.QM, CommentPlatform.KG
    )

    val allSourcesSorts: List<CommentSort> = listOf(CommentSort.HOT, CommentSort.LATEST)

    fun sortsFor(platform: CommentPlatform, scope: CommentScope): List<CommentSort> = when (platform) {
        CommentPlatform.NE -> listOf(CommentSort.HOT, CommentSort.LATEST)
        CommentPlatform.QM -> if (scope == CommentScope.SONG) {
            listOf(CommentSort.HOT, CommentSort.RECOMMEND, CommentSort.LATEST)
        } else {
            listOf(CommentSort.HOT, CommentSort.LATEST)
        }
        CommentPlatform.KG -> if (scope == CommentScope.ALBUM) {
            listOf(CommentSort.HOT)
        } else {
            listOf(CommentSort.HOT, CommentSort.LATEST)
        }
    }

    fun supportsReplies(platform: CommentPlatform, scope: CommentScope = CommentScope.SONG): Boolean = when (platform) {
        CommentPlatform.NE, CommentPlatform.QM, CommentPlatform.KG -> true
    }

    fun searchCandidates(keyword: String, platform: CommentPlatform, limit: Int = 10): List<PlatformSong> {
        val query = keyword.trim()
        if (query.isEmpty()) return emptyList()
        return runCatching { searchPlatform(platform, query, 1, limit) }.getOrDefault(emptyList())
    }

    fun searchCandidates(
        title: String,
        artist: String,
        platform: CommentPlatform,
        limit: Int = 10
    ): List<PlatformSong> = searchCandidates(CommentMatchUtils.buildQuery(title, artist), platform, limit)

    fun searchAllCandidates(keyword: String, limit: Int = 10): List<PlatformSong> {
        val query = keyword.trim()
        if (query.isEmpty()) return emptyList()
        val results = parallelAll(supportedPlatforms.map { platform ->
            { searchCandidates(query, platform, limit) }
        })
        return results.filterNotNull().flatten().distinctBy { "${it.platform.name}|${it.id}" }
    }

    fun resolveBestMatch(
        title: String,
        artist: String,
        album: String,
        durationMillis: Long,
        platform: CommentPlatform
    ): PlatformSong? {
        val key = matchKey(title, artist, album, platform)
        matchCache.get(key)?.let { return it }

        val cleanTitle = CommentMatchUtils.titleWithoutArtist(title, artist).ifBlank { title }
        // 与批量匹配元数据一致：先「标题 + 歌手」，再退回只搜标题，最后只搜原标题
        val queries = listOf(
            CommentMatchUtils.buildQuery(title, artist),
            cleanTitle,
            title
        ).filter { it.isNotBlank() }.distinct()

        val candidates = ArrayList<PlatformSong>()
        var best: Pair<PlatformSong, Double>? = null
        for (query in queries) {
            candidates += searchCandidates(query, platform, limit = 20)
            val current = CommentMatchUtils.pickBestMatch(cleanTitle, artist, album, durationMillis, candidates)
            if (current != null) {
                best = current
                if (current.second > 0.9) break
            }
        }

        val matched = best?.first ?: return null
        matchCache.put(key, matched)
        return matched
    }

    fun resolveAllTargets(
        title: String,
        artist: String,
        album: String,
        durationMillis: Long
    ): Map<CommentPlatform, PlatformSong> {
        val results = parallelAll(supportedPlatforms.map { platform ->
            { resolveBestMatch(title, artist, album, durationMillis, platform) }
        })
        val map = LinkedHashMap<CommentPlatform, PlatformSong>()
        supportedPlatforms.forEachIndexed { index, platform ->
            results.getOrNull(index)?.let { map[platform] = it }
        }
        return map
    }

    fun saveMatch(
        title: String,
        artist: String,
        album: String,
        platform: CommentPlatform,
        target: PlatformSong
    ) {
        matchCache.put(matchKey(title, artist, album, platform), target)
    }

    fun loadComments(
        platform: CommentPlatform,
        scope: CommentScope,
        target: PlatformSong,
        page: Int,
        sort: CommentSort,
        pageSize: Int = 20
    ): Result<MusicCommentPage> {
        val key = pageKey(platform, scope, target, page, sort, pageSize)
        pageCache.get(key)?.let { return Result.success(it) }
        return runCatching {
            val pageData = loadPlatformComments(platform, scope, target, page, pageSize, sort)
                ?: error("$platform returned no comments")
            pageCache.put(key, pageData)
            pageData
        }
    }

    fun loadAllComments(
        targets: Map<CommentPlatform, PlatformSong>,
        scope: CommentScope,
        page: Int,
        sort: CommentSort,
        pageSize: Int = 20
    ): Result<MusicCommentPage> {
        val sources = supportedPlatforms.filter { targets.containsKey(it) }
        if (sources.isEmpty()) {
            return Result.failure(IllegalStateException("no matched source"))
        }
        val key = allPageKey(targets, scope, page, sort, pageSize)
        pageCache.get(key)?.let { return Result.success(it) }

        return runCatching {
            val pages = parallelAll(sources.map { source ->
                {
                    runCatching {
                        val target = targets.getValue(source)
                        loadPlatformComments(source, scope, target, page, pageSize, sort)
                    }.getOrNull()
                }
            }).filterNotNull()
            if (pages.isEmpty()) error("no comments")
            val pageData = MusicCommentPage(
                comments = CommentMergeUtils.mergeAllPages(pages, sort),
                total = pages.sumOf { it.total },
                page = page,
                pageSize = pageSize,
                hasMore = pages.any { it.hasMore }
            )
            pageCache.put(key, pageData)
            pageData
        }
    }

    fun loadReplies(
        platform: CommentPlatform,
        scope: CommentScope,
        target: PlatformSong,
        comment: MusicComment,
        page: Int,
        pageSize: Int = 20
    ): Result<List<MusicComment>?> = runCatching {
        loadPlatformReplies(platform, scope, target, comment, page, pageSize)
    }

    fun release() {
        pool.shutdownNow()
    }

    private fun <T> parallelAll(tasks: List<() -> T>): List<T?> {
        val futures = tasks.map { task -> pool.submit(Callable { task() }) }
        return futures.map { future -> runCatching { future.get() }.getOrNull() }
    }

    private fun searchPlatform(
        platform: CommentPlatform,
        keyword: String,
        page: Int,
        pageSize: Int
    ): List<PlatformSong> = when (platform) {
        CommentPlatform.NE -> ne.search(keyword, page, pageSize)
        CommentPlatform.QM -> qm.search(keyword, page, pageSize)
        CommentPlatform.KG -> kg.search(keyword, page, pageSize)
    }

    private fun loadPlatformComments(
        platform: CommentPlatform,
        scope: CommentScope,
        target: PlatformSong,
        page: Int,
        pageSize: Int,
        sort: CommentSort
    ): MusicCommentPage? = when (platform) {
        CommentPlatform.NE -> if (scope == CommentScope.SONG) {
            ne.getComments(target, page, pageSize, sort)
        } else {
            ne.getAlbumComments(target, page, pageSize, sort)
        }
        CommentPlatform.QM -> if (scope == CommentScope.SONG) {
            qm.getComments(target, page, pageSize, sort)
        } else {
            qm.getAlbumComments(target, page, pageSize, sort)
        }
        CommentPlatform.KG -> if (scope == CommentScope.SONG) {
            kg.getComments(target, page, pageSize, sort)
        } else {
            kg.getAlbumComments(target, page, pageSize, sort)
        }
    }

    private fun loadPlatformReplies(
        platform: CommentPlatform,
        scope: CommentScope,
        target: PlatformSong,
        comment: MusicComment,
        page: Int,
        pageSize: Int
    ): List<MusicComment>? = when (platform) {
        CommentPlatform.NE -> if (scope == CommentScope.SONG) {
            ne.getCommentReplies(target, comment, page, pageSize)
        } else {
            ne.getAlbumCommentReplies(target, comment, page, pageSize)
        }
        CommentPlatform.QM -> if (scope == CommentScope.SONG) {
            qm.getCommentReplies(target, comment, page, pageSize)
        } else {
            qm.getAlbumCommentReplies(target, comment, page, pageSize)
        }
        CommentPlatform.KG -> if (scope == CommentScope.SONG) {
            kg.getCommentReplies(target, comment, page, pageSize)
        } else {
            kg.getAlbumCommentReplies(target, comment, page, pageSize)
        }
    }

    private fun matchKey(title: String, artist: String, album: String, platform: CommentPlatform): String =
        "${platform.name}|${title.trim()}|${artist.trim()}|${album.trim()}"

    private fun pageKey(
        platform: CommentPlatform,
        scope: CommentScope,
        target: PlatformSong,
        page: Int,
        sort: CommentSort,
        pageSize: Int
    ): String = "${platform.name}|${scope.name}|${target.id}|${sort.name}|$page|$pageSize"

    private fun allPageKey(
        targets: Map<CommentPlatform, PlatformSong>,
        scope: CommentScope,
        page: Int,
        sort: CommentSort,
        pageSize: Int
    ): String {
        val targetKey = targets.entries
            .sortedBy { it.key.name }
            .joinToString(",") { "${it.key.name}:${it.value.id}" }
        return "ALL|${scope.name}|$targetKey|${sort.name}|$page|$pageSize"
    }
}
