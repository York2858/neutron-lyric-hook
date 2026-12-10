package io.github.neutronlyrichook

import android.os.Environment
import android.os.SystemClock
import android.util.Log
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal object VideoCoverIndex {
    data class Match(val file: File, val tier: Int)

    private const val STAT_INTERVAL_MS = 3_000L
    private const val MISSING_INTERVAL_MS = 60_000L
    private val whitespace = Regex("[\\p{Z}\\p{javaWhitespace}]+")
    private val singleSuffix = Regex(" *- *single$")
    private val edition = Regex(
        """ *[(\[][^)\]]*(remaster|deluxe|edition|expanded|bonus|mono|stereo|anniversary)[^)\]]*[)\]]$"""
    )
    private val invalidated = AtomicBoolean()
    private var directory: File? = null
    private var directoryMtime = 0L
    private var nextStatMs = 0L
    private var index = Index(emptyList())
    private var loggedMissing = false

    // 仅在索引线程查询。重建索引时同时丢弃命中和未命中的缓存。
    @Synchronized
    fun resolve(album: String, artist: String): Match? {
        if (album.isBlank()) return null
        refreshIfNeeded()
        return index.resolve(album, artist)
    }

    fun invalidate() {
        invalidated.set(true)
    }

    private fun refreshIfNeeded() {
        val now = SystemClock.elapsedRealtime()
        val force = invalidated.getAndSet(false)
        if (!force && now < nextStatMs) return

        val previous = directory
        var dir = previous
        var mtime = dir?.lastModified() ?: 0L
        if (mtime == 0L) {
            dir = findDirectory()
            mtime = dir?.lastModified() ?: 0L
        }
        nextStatMs = now + if (dir == null) MISSING_INTERVAL_MS else STAT_INTERVAL_MS
        if (dir == null && !loggedMissing) {
            loggedMissing = true
            videoCoverLog("index directory missing or unreadable: Music/视频封面")
        }
        if (!force && dir == previous && mtime == directoryMtime) return

        directory = dir
        directoryMtime = mtime
        index = dir?.let(::buildFromDirectory) ?: Index(emptyList())
        videoCoverLog("index built dir=$dir count=${index.fileCount} ms=${SystemClock.elapsedRealtime() - now}")
    }

    @Suppress("DEPRECATION")
    private fun findDirectory(): File? {
        val relativePath = "Music/视频封面"
        return listOf(
            File(Environment.getExternalStorageDirectory(), relativePath),
            File("/storage/emulated/0", relativePath),
            File("/sdcard", relativePath)
        ).firstOrNull { it.isDirectory && it.canRead() }
    }

    internal fun strictKey(value: String?): String = buildString {
        for (char in Normalizer.normalize(value.orEmpty(), Normalizer.Form.NFC)) {
            append(when {
                char in "‘’′＇" -> '\''
                char in "\\/:*?\"<>|“”＂" || char < ' ' -> '_'
                else -> char
            })
        }
    }.replace(whitespace, " ").trim().trimEnd('.', ' ').lowercase(Locale.ROOT)

    internal fun looseKey(value: String?): String = buildString {
        Normalizer.normalize(strictKey(value), Normalizer.Form.NFKD).codePoints().forEach { codePoint ->
            when (Character.getType(codePoint)) {
                Character.NON_SPACING_MARK.toInt(),
                Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
                Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
                Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                Character.OTHER_PUNCTUATION.toInt(),
                Character.SPACE_SEPARATOR.toInt(), Character.LINE_SEPARATOR.toInt(),
                Character.PARAGRAPH_SEPARATOR.toInt(), Character.CONTROL.toInt(),
                Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
                Character.PRIVATE_USE.toInt(), Character.UNASSIGNED.toInt() -> Unit
                else -> appendCodePoint(codePoint)
            }
        }
    }

    private fun editionKey(stem: String): String = looseKey(stem.replace(edition, ""))
        .takeIf { it.codePointCount(0, it.length) >= 2 }.orEmpty()

    internal fun buildFromDirectory(dir: File): Index = Index(
        dir.listFiles { file ->
            file.name.endsWith(".mp4", ignoreCase = true) && file.isFile && file.length() > 0L
        }?.asList().orEmpty()
    )

    internal fun buildFromNames(names: List<String>, dir: File): Index = Index(
        names.filter { it.endsWith(".mp4", ignoreCase = true) }.map { File(dir, it) }
    )

    internal class Index(files: List<File>) {
        private data class Query(val album: String, val artistAlbum: String, val artistAlbumTight: String)

        val fileCount = files.size
        private val strict = files.groupBy { strictKey(it.name.dropLast(4)) }
        private val withoutSingle = files.mapNotNull { file ->
            val stem = strictKey(file.name.dropLast(4))
            val suffix = singleSuffix.find(stem) ?: return@mapNotNull null
            stem.substring(0, suffix.range.first).trimEnd('.', ' ') to file
        }.groupBy({ it.first }, { it.second })
        private val loose = files.groupBy { editionKey(strictKey(it.name.dropLast(4))) }
        private val cache = object : LinkedHashMap<Query, Match?>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Query, Match?>) = size > 64
        }

        internal fun resolve(album: String, artist: String): Match? {
            val albumKey = strictKey(album)
            if (albumKey.isEmpty()) return null
            val artistName = artist.trim()
            val albumName = album.trim()
            val key = Query(
                albumKey,
                if (artistName.isEmpty()) "" else strictKey("$artistName - $albumName"),
                if (artistName.isEmpty()) "" else strictKey("$artistName-$albumName")
            )
            if (key in cache) return cache[key]

            return (strict[albumKey]?.singleOrNull()?.let { Match(it, 2) }
                ?: strict[key.artistAlbum]?.takeIf { key.artistAlbum.isNotEmpty() }?.singleOrNull()?.let { Match(it, 3) }
                ?: strict[key.artistAlbumTight]?.takeIf { key.artistAlbumTight.isNotEmpty() }?.singleOrNull()?.let { Match(it, 3) }
                ?: withoutSingle[albumKey]?.singleOrNull()?.let { Match(it, 5) }
                // 宽松匹配也保留 Single，避免单曲误用同名文件。
                ?: editionKey(albumKey).takeIf { it.isNotEmpty() }?.let { loose[it]?.singleOrNull() }?.let { Match(it, 6) })
                .also { cache[key] = it }
        }
    }
}

internal fun videoCoverLog(message: String, error: Throwable? = null) {
    val tag = "NLH-VideoCover"
    if (error == null) Log.i(tag, message) else Log.w(tag, message, error)
    XposedBridge.log("$tag: $message${error?.let { " (${it.message})" }.orEmpty()}")
}
