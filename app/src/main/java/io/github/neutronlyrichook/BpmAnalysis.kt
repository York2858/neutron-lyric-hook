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
    val guid: Long, val file: File, val album: Long, val genre: Int, val directory: Long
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
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var running = false
    private var status = ""
    private val observers = mutableSetOf<(String) -> Unit>()
    @Volatile private var stop = false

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

    fun stopAdding() {
        if (running) stop = true
    }

    fun gainLabel(): String = when (HookEntry.gainMode()) {
        1 -> "Peak"
        2 -> "EBU R128"
        0 -> "请先在中子归一化设置中开启增益"
        else -> "当前版本不支持增益计算"
    }

    fun start(context: Context, guid: Long?, gain: Boolean = false, album: Long? = null) {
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
        running = true
        stop = false
        publish("正在读取曲库…")
        if (guid != null) Toast.makeText(app, "正在分析 ${mode.label}…", Toast.LENGTH_SHORT).show()
        executor.execute {
            val message = try {
                BpmCatalog.open(app).use { analyze(it, guid, mode, album) }
            } catch (e: Exception) {
                Log.w("NeutronLyricHook", "Analysis failed", e)
                "${mode.label} 分析中断，请检查曲库和播放器状态"
            }
            main.post {
                running = false
                publish(message)
                PlaybackStateStore.onLibraryDatabaseUpdated()
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun tracks(db: SQLiteDatabase, ids: List<Long>): Map<Long, AnalysisTrack> = buildMap {
        val params = ids.joinToString(",") { "?" }
        db.rawQuery("""
            SELECT m.guid,d.path,m.filename,m.album,m.genre,m.loc FROM plist_music_details m
            JOIN plist_directory d ON d.guid=m.loc
            WHERE m.guid IN ($params) AND COALESCE(m.cue,0)=0
        """.trimIndent(), ids.map(Long::toString).toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val dir = c.getString(1) ?: continue
                val name = c.getString(2) ?: continue
                if (name.contains('/') || name == "." || name == "..") continue
                val file = File(dir, name)
                if (!file.isAbsolute || !file.isFile || !file.canRead()) continue
                val id = c.getLong(0)
                put(id, AnalysisTrack(id, file, c.getLong(3), c.getInt(4), c.getLong(5)))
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

    private fun analyze(db: SQLiteDatabase, guid: Long?, mode: AnalysisMode, album: Long?): String {
        val groups = linkedMapOf<Long, MutableList<Long>>()
        if (guid != null) groups[0] = mutableListOf(guid)
        else {
            val where = if (album == null) "" else " AND album=?"
            val args = album?.let { arrayOf(it.toString()) }
            db.rawQuery("SELECT guid,album FROM plist_music_details WHERE guid<>0$where ORDER BY album,disc_nr,track_nr", args).use { c ->
                while (c.moveToNext()) {
                    val key = if (mode == AnalysisMode.BPM) 0L else c.getLong(1)
                    groups.getOrPut(key) { mutableListOf() }.add(c.getLong(0))
                }
            }
        }
        val total = groups.values.sumOf { it.size }
        if (total == 0) return "曲库中没有找到歌曲"
        var processed = 0
        var saved = 0
        var written = 0
        var albums = 0
        var lastProgress = 0L
        var single = ""
        groups@ for ((albumId, ids) in groups) {
            val wholeAlbum = albumId != 0L
            val measurements = mutableListOf<GainMeasurement>()
            val pendingFiles = mutableListOf<Pending>()
            for (batch in ids.chunked(64)) {
                if (stop) break@groups
                val tracks = tracks(db, batch)
                for (id in batch) {
                    if (stop) break@groups
                    val track = tracks[id]
                    if (track == null || (wholeAlbum && track.album != albumId)) {
                        if (guid != null) return "无法分析，请检查本地路径或 CUE 分轨"
                        processed++
                        continue
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (processed == 0 || now - lastProgress >= 300L) {
                        val text = "${mode.label}  $processed / $total  ·  ${processed * 100 / total}%"
                        main.post { publish(text) }
                        lastProgress = now
                    }
                    val source = try {
                        AnalysisSource(track.file)
                    } catch (e: Exception) {
                        Log.w("NeutronLyricHook", "Could not fingerprint analysis input", e)
                        null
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
                        if (guid != null) return "未获得有效的 ${mode.label} 结果，未修改文件"
                        continue
                    }
                    saved++
                    if (stop) break@groups
                    val file = Pending(track.file, source, tags)
                    if (wholeAlbum) {
                        pendingFiles.add(file)
                        measurements.add(checkNotNull(measurement))
                    } else {
                        val failure = file.write(null)
                        if (failure == null) written++
                        if (guid != null) {
                            val value = tags.trackGain ?: "${tags.bpm} BPM"
                            single = if (failure == null) "$value · 已写入曲库和文件"
                                else "$value · 仅更新曲库，$failure"
                        }
                    }
                }
            }
            if (wholeAlbum) {
                // Incomplete albums may still get valid track tags, never a partial album gain.
                val result = if (measurements.size == ids.size) GainMeasurement.album(mode, measurements) else null
                var complete = result != null
                for (file in pendingFiles) {
                    if (stop) break@groups
                    if (file.write(result) == null) written++ else complete = false
                }
                if (complete) albums++
            }
        }
        if (single.isNotEmpty()) return single
        val label = if (stop) "已停止" else "已完成"
        val extra = if (mode != AnalysisMode.BPM && guid == null) " · 完整写入 $albums 张专辑" else ""
        return "${mode.label} $label · 处理 $processed/$total 首，曲库 $saved 首，文件 $written 首$extra"
    }
}
