package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors

internal enum class AnalysisMode(val code: Int, val label: String) {
    BPM(0, "BPM"),
    PEAK(1, "Peak 峰值增益"),
    R128(2, "Replay Gain（EBU R128）");

    fun tags(result: Float): AnalysisTags? {
        if (!result.isFinite() || result <= 0f) return null
        return if (this == BPM) {
            val bpm = result.toInt()
            if (bpm !in 1..65535 || bpm.toFloat() != result) null else AnalysisTags(bpm, 0f)
        } else AnalysisTags(null, result)
    }

    companion object {
        fun gain(code: Int): AnalysisMode? = when (code) {
            1 -> PEAK
            2 -> R128
            else -> null
        }
    }
}

internal data class AnalysisTrack(
    val guid: Long, val path: String, val file: File?, val album: Long, val genre: Int, val directory: Long
) {
    val isRemote: Boolean get() = file == null
}

internal fun joinTrackPath(dirPath: String, fileName: String): String =
    if (isRemoteTrackPath(dirPath)) dirPath.trimEnd('/') + "/" + fileName.trimStart('/')
    else File(dirPath, fileName).absolutePath

internal data class AnalysisContainerScope(
    val containerType: Int,
    val containerGuid: Long,
    val title: String,
    val browsePath: String = ""
)

internal data class ScopedTrackRef(
    val guid: Long,
    val album: Long,
    val dirPath: String
)

internal data class ScopedAnalysisPlan(
    val groups: LinkedHashMap<Long, MutableList<Long>>,
    val remoteCount: Int,
    val totalFound: Int
)

internal data class GainMeasurement(val tags: AnalysisTags, val blocks: DoubleArray) {
    companion object {
        fun read(mode: AnalysisMode, raw: DoubleArray): GainMeasurement? {
            if (raw.size < 3 || mode == AnalysisMode.BPM) return null
            val gain = mode.tags(raw[0].toFloat()) ?: return null
            val peak = raw[1]
            val reference = raw[2]
            if (!peak.isFinite() || peak <= 0 || !reference.isFinite()) return null
            val blocks = raw.copyOfRange(3, raw.size)
            if (blocks.any { !it.isFinite() || it <= 0 }) return null
            return GainMeasurement(gain.copy(peak = peak, reference = reference), blocks)
        }

        fun album(mode: AnalysisMode, tracks: List<GainMeasurement>): Pair<Double, Double>? {
            val reference = tracks.firstOrNull()?.tags?.reference ?: return null
            if (tracks.any { it.tags.reference != reference }) return null
            val peak = tracks.maxOf { it.tags.peak ?: return null }
            val db = when (mode) {
                AnalysisMode.BPM -> return null
                AnalysisMode.PEAK -> 20 * kotlin.math.log10(tracks.minOf { it.tags.linearGain }.toDouble())
                AnalysisMode.R128 -> {
                    // Neutron already rejected blocks below the absolute gate.
                    // Calculate a single -10 LU relative gate across the album.
                    if (tracks.any { it.blocks.isEmpty() }) return null
                    val gate = tracks.sumOf { it.blocks.sum() } / tracks.sumOf { it.blocks.size.toLong() } * 0.1
                    var sum = 0.0
                    var count = 0L
                    for (track in tracks) for (energy in track.blocks) {
                        if (energy >= gate) {
                            sum += energy
                            count++
                        }
                    }
                    if (count == 0L) return null
                    reference - (-0.691 + 10 * kotlin.math.log10(sum / count))
                }
            }
            return if (db.isFinite()) db to peak else null
        }
    }
}

/** One job at a time. Each file needs a fresh, successful save from Neutron's worker. */
internal object BpmAnalysis {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    private val hostReloadLock = Any()
    private var hostReloadDeferred = false
    private var status = ""
    private val observers = mutableSetOf<(String) -> Unit>()
    @Volatile private var stop = false

    private val playlistContainerTypes = setOf(2, 6, 7, 9, 10, 18, 19, 20, 27)
    private val zeroGuidContainerTypes = setOf(6, 19, 20, 27)

    fun observe(view: View, update: (String) -> Unit) {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                observers.add(update)
                update(status)
            }
            override fun onViewDetachedFromWindow(v: View) { observers.remove(update) }
        })
    }

    private fun publish(message: String) {
        status = message
        observers.toList().forEach { it(message) }
    }

    var isGain: Boolean = false
        private set
    val isRunning: Boolean get() = running
    val currentStatus: String get() = status

    fun deferHostReload(): Boolean = synchronized(hostReloadLock) {
        if (running) hostReloadDeferred = true
        running
    }

    fun stopAdding() {
        if (running) stop = true
    }

    fun gainLabel(): String = when (HookEntry.gainMode()) {
        1 -> "Peak"
        2 -> "EBU R128"
        0 -> "请先在中子归一化设置中开启增益"
        else -> "当前版本不支持增益计算"
    }

    internal fun isAnalyzablePlaylistGroup(tab: QueueTab, item: LibraryBrowseItem): Boolean {
        if (!item.isGroup || tab != QueueTab.PLAYLISTS) return false
        if (item.containerType in playlistContainerTypes &&
            (item.containerGuid != 0L || item.containerType in zeroGuidContainerTypes)
        ) {
            return true
        }
        return item.browsePath.isNotBlank()
    }

    internal fun planScopedGroups(
        mode: AnalysisMode,
        tracks: List<ScopedTrackRef>,
        libraryAlbumCounts: Map<Long, Int> = emptyMap()
    ): ScopedAnalysisPlan {
        val seen = HashSet<Long>(tracks.size)
        val unique = ArrayList<ScopedTrackRef>(tracks.size)
        for (track in tracks) {
            if (track.guid != 0L && seen.add(track.guid)) {
                unique.add(track)
            }
        }
        var remoteCount = 0
        val supported = ArrayList<ScopedTrackRef>(unique.size)
        for (track in unique) {
            if (isPan115SourcePath(track.dirPath) || track.dirPath.startsWith("/")) {
                supported.add(track)
            } else if (isRemoteTrackPath(track.dirPath)) {
                remoteCount++
            }
        }
        val groups = linkedMapOf<Long, MutableList<Long>>()
        if (mode == AnalysisMode.BPM) {
            if (supported.isNotEmpty()) {
                groups[0L] = supported.mapTo(mutableListOf()) { it.guid }
            }
        } else {
            val inScopeAlbumCounts = HashMap<Long, Int>()
            for (track in supported) {
                if (track.album != 0L) {
                    inScopeAlbumCounts[track.album] = (inScopeAlbumCounts[track.album] ?: 0) + 1
                }
            }
            for (track in supported) {
                val totalInAlbum = libraryAlbumCounts[track.album] ?: 0
                val isCompleteAlbum = track.album != 0L &&
                    totalInAlbum > 0 &&
                    inScopeAlbumCounts[track.album] == totalInAlbum
                val key = if (isCompleteAlbum) track.album else 0L
                groups.getOrPut(key) { mutableListOf() }.add(track.guid)
            }
        }
        return ScopedAnalysisPlan(groups, remoteCount, unique.size)
    }

    internal fun guidVariants(guid: Long): List<Long> {
        if (guid == 0L) return listOf(0L)
        val alternate = when {
            guid in 0x8000_0000L..0xFFFF_FFFFL -> guid.toInt().toLong()
            guid in Int.MIN_VALUE.toLong()..-1L -> guid and 0xFFFF_FFFFL
            else -> null
        }
        return if (alternate != null && alternate != guid) listOf(guid, alternate) else listOf(guid)
    }

    fun startForContainer(context: Context, item: LibraryBrowseItem, gain: Boolean = false) {
        if (item.containerType == 5 && item.containerGuid != 0L && gain) {
            start(context, null, gain = true, album = item.containerGuid)
            return
        }
        start(
            context = context,
            guid = null,
            gain = gain,
            album = null,
            scope = AnalysisContainerScope(
                containerType = item.containerType,
                containerGuid = item.containerGuid,
                title = item.title,
                browsePath = item.browsePath
            )
        )
    }

    fun start(
        context: Context,
        guid: Long?,
        gain: Boolean = false,
        album: Long? = null,
        scope: AnalysisContainerScope? = null
    ) {
        val app = context.applicationContext
        if (running) {
            Toast.makeText(app, status, Toast.LENGTH_SHORT).show()
            return
        }
        val mode = if (gain) AnalysisMode.gain(HookEntry.gainMode()) else AnalysisMode.BPM
        if (mode == null) {
            Toast.makeText(app, gainLabel(), Toast.LENGTH_LONG).show()
            return
        }
        isGain = gain
        synchronized(hostReloadLock) { running = true }
        stop = false
        publish("正在读取曲库…")
        when {
            guid != null -> Toast.makeText(app, "正在分析 ${mode.label}…", Toast.LENGTH_SHORT).show()
            scope != null -> {
                val label = scope.title.ifBlank { "当前歌单" }
                Toast.makeText(app, "正在分析「$label」的 ${mode.label}…", Toast.LENGTH_SHORT).show()
            }
            album != null -> Toast.makeText(app, "正在分析专辑 ${mode.label}…", Toast.LENGTH_SHORT).show()
        }
        executor.execute {
            val message = try {
                val runtime = Pan115Runtime.loaded() ?: runCatching { Pan115Runtime.get(app) }.getOrNull()
                val streaming = runtime != null && (runtime.hasSources() ||
                    (guid != null && runtime.isPan115Track(guid))) && runtime.ensureStreaming()
                BpmCatalog.open(app).use { analyze(app, it, guid, mode, album, scope, runtime, streaming) }
            } catch (e: Exception) {
                Log.w("NeutronLyricHook", "Analysis failed", e)
                "${mode.label} 分析中断，请检查曲库和播放器状态"
            }
            main.post {
                val reloadHost = synchronized(hostReloadLock) {
                    running = false
                    hostReloadDeferred.also { hostReloadDeferred = false }
                }
                publish(message)
                if (reloadHost) PlaybackStateStore.notifyExternalLibraryChanged(reloadHost = true, immediate = true)
                else PlaybackStateStore.onLibraryDatabaseUpdated()
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun readTrackRefs(db: SQLiteDatabase, sql: String, args: Array<String>?): List<ScopedTrackRef> {
        val out = ArrayList<ScopedTrackRef>()
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                if (id == 0L) continue
                out.add(ScopedTrackRef(id, c.getLong(1), c.getString(2).orEmpty()))
            }
        }
        return out
    }

    private fun queryRefsByGuids(db: SQLiteDatabase, guids: List<Long>): List<ScopedTrackRef> {
        if (guids.isEmpty()) return emptyList()
        val byGuid = HashMap<Long, ScopedTrackRef>(guids.size)
        for (batch in guids.distinct().chunked(500)) {
            val placeholders = batch.joinToString(",") { "?" }
            val args = batch.map(Long::toString).toTypedArray()
            for (ref in readTrackRefs(
                db,
                "SELECT m.guid,m.album,d.path FROM plist_music_details m " +
                    "JOIN plist_directory d ON d.guid=m.loc WHERE m.guid IN ($placeholders)",
                args
            )) {
                byGuid[ref.guid] = ref
            }
        }
        return guids.mapNotNull { byGuid[it] }
    }

    private fun queryRefsByPlist(db: SQLiteDatabase, plistGuids: List<Long>): List<ScopedTrackRef> {
        if (plistGuids.isEmpty()) return emptyList()
        val placeholders = plistGuids.joinToString(",") { "?" }
        val args = plistGuids.map(Long::toString).toTypedArray()
        return readTrackRefs(
            db,
            "SELECT m.guid,m.album,d.path FROM plist_music pm " +
                "JOIN plist_music_details m ON pm.guid=m.guid " +
                "JOIN plist_directory d ON d.guid=m.loc " +
                "WHERE m.guid<>0 AND pm.plist IN ($placeholders) " +
                "GROUP BY m.guid ORDER BY COALESCE(pm.plorder, pm.rowid), pm.rowid",
            args
        )
    }

    private fun topLevelDirGuidsForPlist(db: SQLiteDatabase, plistGuids: List<Long>): List<Long> {
        if (plistGuids.isEmpty()) return emptyList()
        val placeholders = plistGuids.joinToString(",") { "?" }
        val args = plistGuids.map(Long::toString).toTypedArray()
        val out = LinkedHashSet<Long>()
        db.rawQuery("SELECT guid FROM plist_directory_top_level WHERE plist IN ($placeholders)", args).use { c ->
            while (c.moveToNext()) out.add(c.getLong(0))
        }
        return out.toList()
    }

    private fun expandDirectorySubtree(db: SQLiteDatabase, seedDirGuids: List<Long>): List<Long> {
        val visited = LinkedHashSet<Long>()
        var frontier = ArrayList<Long>()
        for (g in seedDirGuids) {
            if (visited.add(g)) frontier.add(g)
        }
        while (frontier.isNotEmpty()) {
            val next = ArrayList<Long>()
            for (batch in frontier.chunked(500)) {
                val placeholders = batch.joinToString(",") { "?" }
                val args = batch.map(Long::toString).toTypedArray()
                db.rawQuery("SELECT guid FROM plist_directory WHERE parent IN ($placeholders)", args).use { c ->
                    while (c.moveToNext()) {
                        val child = c.getLong(0)
                        if (visited.add(child)) next.add(child)
                    }
                }
            }
            frontier = next
        }
        return visited.toList()
    }

    private fun queryRefsByDirs(db: SQLiteDatabase, dirGuids: List<Long>): List<ScopedTrackRef> {
        if (dirGuids.isEmpty()) return emptyList()
        val out = ArrayList<ScopedTrackRef>()
        for (batch in dirGuids.distinct().chunked(500)) {
            val placeholders = batch.joinToString(",") { "?" }
            val args = batch.map(Long::toString).toTypedArray()
            out.addAll(
                readTrackRefs(
                    db,
                    "SELECT m.guid,m.album,d.path FROM plist_music_details m " +
                        "JOIN plist_directory d ON d.guid=m.loc " +
                        "WHERE m.guid<>0 AND m.loc IN ($placeholders) " +
                        "ORDER BY m.album,m.disc_nr,m.track_nr,m.filename",
                    args
                )
            )
        }
        return out
    }

    private fun resolveContainerTrackRefs(
        app: Context,
        db: SQLiteDatabase,
        scope: AnalysisContainerScope
    ): List<ScopedTrackRef> {
        val variants = guidVariants(scope.containerGuid)
        val placeholders = variants.joinToString(",") { "?" }
        val args = variants.map(Long::toString).toTypedArray()
        val fromDb = when (scope.containerType) {
            2 -> queryRefsByPlist(db, variants)
            3 -> readTrackRefs(
                db,
                "SELECT m.guid,m.album,d.path FROM plist_music_details m " +
                    "JOIN plist_directory d ON d.guid=m.loc WHERE m.guid<>0 AND m.genre IN ($placeholders) " +
                    "ORDER BY m.album,m.disc_nr,m.track_nr",
                args
            )
            4 -> readTrackRefs(
                db,
                "SELECT m.guid,m.album,d.path FROM plist_music_details m " +
                    "JOIN plist_directory d ON d.guid=m.loc WHERE m.guid<>0 AND m.artist IN ($placeholders) " +
                    "ORDER BY m.album,m.disc_nr,m.track_nr",
                args
            )
            5 -> readTrackRefs(
                db,
                "SELECT m.guid,m.album,d.path FROM plist_music_details m " +
                    "JOIN plist_directory d ON d.guid=m.loc WHERE m.guid<>0 AND m.album IN ($placeholders) " +
                    "ORDER BY m.disc_nr,m.track_nr",
                args
            )
            6 -> readTrackRefs(
                db,
                "SELECT m.guid,m.album,d.path FROM plist_music_details m " +
                    "JOIN plist_directory d ON d.guid=m.loc WHERE m.guid<>0 " +
                    "ORDER BY m.album,m.disc_nr,m.track_nr",
                null
            )
            7 -> readTrackRefs(
                db,
                "SELECT m.guid,m.album,d.path FROM plist_queue_music_v2 q " +
                    "JOIN plist_music_details m ON q.music=m.guid " +
                    "JOIN plist_directory d ON d.guid=m.loc WHERE m.guid<>0 AND q.queue IN ($placeholders) " +
                    "ORDER BY q.sorder,q.rowid",
                args
            )
            9, 18 -> {
                val direct = queryRefsByDirs(db, expandDirectorySubtree(db, variants))
                if (direct.isNotEmpty()) direct else {
                    val topDirs = topLevelDirGuidsForPlist(db, variants)
                    val viaTop = if (topDirs.isNotEmpty()) {
                        queryRefsByDirs(db, expandDirectorySubtree(db, topDirs))
                    } else emptyList()
                    if (viaTop.isNotEmpty()) viaTop else queryRefsByPlist(db, variants)
                }
            }
            10 -> {
                val viaPlist = queryRefsByPlist(db, variants)
                if (viaPlist.isNotEmpty()) viaPlist else {
                    val topDirs = topLevelDirGuidsForPlist(db, variants)
                    val viaTop = if (topDirs.isNotEmpty()) {
                        queryRefsByDirs(db, expandDirectorySubtree(db, topDirs))
                    } else emptyList()
                    if (viaTop.isNotEmpty()) viaTop else queryRefsByDirs(db, expandDirectorySubtree(db, variants))
                }
            }
            11 -> readTrackRefs(
                db,
                "SELECT m.guid,m.album,d.path FROM rating_music r " +
                    "JOIN plist_music_details m ON r.guid=m.guid " +
                    "JOIN plist_directory d ON d.guid=m.loc WHERE m.guid<>0 AND r.user IN ($placeholders)",
                args
            )
            19 -> readTrackRefs(
                db,
                "SELECT m.guid,m.album,d.path FROM plist_recently_added ra " +
                    "JOIN plist_music_details m ON ra.guid=m.guid " +
                    "JOIN plist_directory d ON d.guid=m.loc WHERE m.guid<>0 ORDER BY ra.timestamp DESC",
                null
            )
            20 -> readTrackRefs(
                db,
                "SELECT m.guid,m.album,d.path FROM plist_recently_played_v2 rp " +
                    "JOIN plist_music_details m ON rp.guid=m.guid " +
                    "JOIN plist_directory d ON d.guid=m.loc WHERE m.guid<>0 ORDER BY rp.timestamp DESC",
                null
            )
            27 -> readTrackRefs(
                db,
                "SELECT m.guid,m.album,d.path FROM plist_most_played mp " +
                    "JOIN plist_music_details m ON mp.guid=m.guid " +
                    "JOIN plist_directory d ON d.guid=m.loc WHERE m.guid<>0 AND mp.times_play > 0 " +
                    "ORDER BY mp.times_play DESC",
                null
            )
            else -> emptyList()
        }
        if (fromDb.isNotEmpty() || scope.browsePath.isBlank()) return fromDb
        val browsed = PlaybackStateStore.browseContainerTrackGuids(app, scope.browsePath)
        return queryRefsByGuids(db, browsed)
    }

    private fun queryLibraryAlbumCounts(db: SQLiteDatabase, albumIds: Collection<Long>): Map<Long, Int> {
        val ids = albumIds.filter { it != 0L }.distinct()
        if (ids.isEmpty()) return emptyMap()
        val counts = HashMap<Long, Int>(ids.size)
        for (batch in ids.chunked(500)) {
            val placeholders = batch.joinToString(",") { "?" }
            val args = batch.map(Long::toString).toTypedArray()
            db.rawQuery(
                "SELECT album, COUNT(*) FROM plist_music_details WHERE guid<>0 AND album IN ($placeholders) GROUP BY album",
                args
            ).use { c ->
                while (c.moveToNext()) counts[c.getLong(0)] = c.getInt(1)
            }
        }
        return counts
    }

    private fun tracks(db: SQLiteDatabase, ids: List<Long>): Map<Long, AnalysisTrack> = buildMap {
        val params = ids.joinToString(",") { "?" }
        db.rawQuery("""
            SELECT m.guid,d.path,m.filename,m.album,m.genre,m.loc FROM plist_music_details m
            JOIN plist_directory d ON d.guid=m.loc
            WHERE m.guid IN ($params) AND COALESCE(m.cue,0)=0
                AND (d.path GLOB '/*' OR d.path GLOB 'http://127.0.0.1:*/p115/*')
        """.trimIndent(), ids.map(Long::toString).toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val dir = c.getString(1) ?: continue
                val name = c.getString(2) ?: continue
                if (name.contains('/') || name == "." || name == "..") continue
                val path = joinTrackPath(dir, name)
                val file = if (isPan115SourcePath(dir)) null else File(path)
                if (file != null && (!file.isAbsolute || !file.isFile || !file.canRead())) continue
                val id = c.getLong(0)
                put(id, AnalysisTrack(id, path, file, c.getLong(3), c.getInt(4), c.getLong(5)))
            }
        }
    }

    private data class Pending(val file: File, val source: AnalysisSource?, val tags: AnalysisTags) {
        fun write(album: Pair<Double, Double>?): String? {
            if (!file.isFile) return "找不到原文件"
            if (source == null) return "无法校验原文件"
            if (!file.canWrite()) return "文件不可写"
            val output = if (album == null) tags else tags.copy(albumGain = album.first, albumPeak = album.second)
            return try {
                if (AudioTagWriter.writeAnalysis(file, output, source)) null else "暂不支持该格式或标签结构"
            } catch (e: AnalysisSource.SourceChanged) {
                "分析期间文件内容已改变"
            } catch (e: Exception) {
                Log.w("NeutronLyricHook", "Tag write failed", e)
                when (e) {
                    is SecurityException, is java.nio.file.AccessDeniedException -> "系统拒绝写入"
                    is java.nio.file.AtomicMoveNotSupportedException -> "存储位置不支持安全替换"
                    is java.nio.file.FileSystemException -> "文件替换失败"
                    is IllegalArgumentException -> "文件标签结构异常"
                    else -> "读写失败，请检查存储空间和文件状态"
                }
            }
        }
    }

    private fun analyze(
        app: Context,
        db: SQLiteDatabase,
        guid: Long?,
        mode: AnalysisMode,
        album: Long?,
        scope: AnalysisContainerScope?,
        runtime: Pan115Runtime.State?,
        streaming: Boolean
    ): String {
        val refs = when {
            scope != null -> resolveContainerTrackRefs(app, db, scope)
            guid != null -> queryRefsByGuids(db, listOf(guid))
            else -> {
                val where = if (album == null) "" else " AND m.album=?"
                readTrackRefs(
                    db,
                    "SELECT m.guid,m.album,d.path FROM plist_music_details m JOIN plist_directory d ON d.guid=m.loc " +
                        "WHERE m.guid<>0 AND COALESCE(m.cue,0)=0 " +
                        "AND (d.path GLOB '/*' OR d.path GLOB 'http://127.0.0.1:*/p115/*')$where " +
                        "ORDER BY m.album,m.disc_nr,m.track_nr",
                    album?.let { arrayOf(it.toString()) }
                )
            }
        }
        val albumCounts = if (mode == AnalysisMode.BPM || guid != null) emptyMap()
            else queryLibraryAlbumCounts(db, refs.map { it.album })
        val plan = planScopedGroups(mode, refs, albumCounts)
        val total = plan.groups.values.sumOf { it.size }
        val scopePrefix = scope?.title?.takeIf { it.isNotBlank() }?.let { "「$it」" }.orEmpty()
        if (total == 0) {
            return if (plan.remoteCount > 0) "${scopePrefix}没有可分析的曲目，当前远端来源不受支持"
                else "${scopePrefix}没有找到可分析的歌曲"
        }
        val cloudCount = refs.asSequence().filter { it.guid != 0L && isPan115SourcePath(it.dirPath) }
            .distinctBy { it.guid }.count()
        val cloudProblem = when {
            cloudCount == 0 -> null
            runtime?.client?.account() == null -> "请先登录 115 后再分析云端曲目"
            !streaming -> "115 流式代理未就绪，请重试"
            !HookEntry.setLoopbackNetworkAnalysis(mode.code, true) -> "当前中子版本的 115 流式分析接口不可用"
            else -> null
        }
        if (cloudCount == total && cloudProblem != null) return cloudProblem
        val cloudEnabled = cloudCount > 0 && cloudProblem == null
        var processed = 0
        var saved = 0
        var cloudSaved = 0
        var cloudFailures = 0
        var written = 0
        var albums = 0
        var lastProgress = 0L
        var single = ""
        var interrupted = ""
        try {
            groups@ for ((albumId, ids) in plan.groups) {
                val wholeAlbum = albumId != 0L
                val measurements = mutableListOf<GainMeasurement>()
                val pendingFiles = mutableListOf<Pending>()
                for (batch in ids.chunked(64)) {
                    if (stop) break@groups
                    val tracks = tracks(db, batch)
                    for (id in batch) {
                        if (stop) break@groups
                        val track = tracks[id]
                        if (track == null || (wholeAlbum && track.album != albumId) || (track.isRemote && !cloudEnabled)) {
                            if (guid != null) return "无法分析，请检查文件路径或 CUE 分轨"
                            processed++
                            continue
                        }
                        val now = SystemClock.elapsedRealtime()
                        if (processed == 0 || now - lastProgress >= 300L) {
                            val text = "$scopePrefix${mode.label}  $processed / $total  ·  ${processed * 100 / total}%"
                            main.post { publish(text) }
                            lastProgress = now
                        }
                        val file = track.file
                        val source = file?.let {
                            try {
                                AnalysisSource(it)
                            } catch (e: Exception) {
                                Log.w("NeutronLyricHook", "Could not fingerprint analysis input", e)
                                null
                            }
                        }
                        if (stop) break@groups
                        var pending = HookEntry.analysisRemaining(mode, track)
                        while (pending > 0) {
                            if (SystemClock.elapsedRealtime() - now > 300_000L) return "分析超时，已停止添加任务"
                            Thread.sleep(150)
                            pending = HookEntry.analysisRemaining(mode)
                        }
                        if (pending < 0) return when (pending) {
                            -2 -> "中子增益设置已改变，请重新开始"
                            -3 -> "中子正在分析其他歌曲，请稍后重试"
                            else -> "${mode.label} 分析接口不可用"
                        }
                        val raw = HookEntry.takeAnalysis(id) ?: doubleArrayOf()
                        val measurement = GainMeasurement.read(mode, raw)
                        val tags = if (mode == AnalysisMode.BPM) raw.firstOrNull()?.let { mode.tags(it.toFloat()) }
                            else measurement?.tags
                        processed++
                        if (tags == null) {
                            if (track.isRemote && ++cloudFailures >= 3 && runtime?.isStreamingReady() != true) {
                                interrupted = " · 115 会话或流式代理已断开"
                                break@groups
                            }
                            if (guid != null) return if (track.isRemote) {
                                "未获得有效的 ${mode.label} 结果，请检查 115 登录和网络连接"
                            } else "未获得有效的 ${mode.label} 结果，未修改文件"
                            continue
                        }
                        saved++
                        if (track.isRemote) {
                            cloudSaved++
                            cloudFailures = 0
                        }
                        if (wholeAlbum) measurements.add(checkNotNull(measurement))
                        val value = tags.trackGain ?: "${tags.bpm} BPM"
                        if (file == null) {
                            if (guid != null) single = "$value · 115 曲目已保存到中子本地曲库"
                            continue
                        }
                        if (stop) break@groups
                        val pendingFile = Pending(file, source, tags)
                        if (wholeAlbum) {
                            pendingFiles.add(pendingFile)
                        } else {
                            val failure = pendingFile.write(null)
                            if (failure == null) written++
                            if (guid != null) {
                                single = if (failure == null) "$value · 已写入曲库和文件"
                                    else "$value · 仅更新曲库，$failure"
                            }
                        }
                    }
                }
                if (wholeAlbum) {
                    // Incomplete albums can still receive track-level tags.
                    val result = if (measurements.size == ids.size) GainMeasurement.album(mode, measurements) else null
                    var complete = result != null && pendingFiles.isNotEmpty()
                    for (file in pendingFiles) {
                        if (stop) break@groups
                        if (file.write(result) == null) written++ else complete = false
                    }
                    if (complete) albums++
                }
            }
        } finally {
            if (cloudEnabled) HookEntry.setLoopbackNetworkAnalysis(mode.code, false)
            if (cloudSaved > 0) deferHostReload()
        }
        if (single.isNotEmpty()) return single
        val label = if (stop || interrupted.isNotEmpty()) "已停止" else "已完成"
        val extra = if (albums > 0) " · 写入 $albums 张专辑的增益标签" else ""
        val skipped = if (plan.remoteCount > 0) " · 跳过 ${plan.remoteCount} 首不支持的远端曲目" else ""
        val cloud = if (cloudCount > 0) " · 115 曲目仅存本地曲库 $cloudSaved 首" else ""
        val unavailable = if (cloudProblem != null) " · 跳过 $cloudCount 首 115 曲目，$cloudProblem" else ""
        return "$scopePrefix${mode.label} $label · 处理 $processed/$total 首，曲库 $saved 首，本地文件 $written 首" +
            "$cloud$extra$skipped$unavailable$interrupted"
    }
}
