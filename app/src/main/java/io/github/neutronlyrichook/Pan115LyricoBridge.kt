package io.github.neutronlyrichook

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import de.robv.android.xposed.XposedBridge
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Bridges Lyrico lyric editing for 115 cloud tracks:
 * 1. Creates a minimal tagged local MP3 stub with the exact same stem as the 115 track
 *    so Lyrico can search and save lyrics normally.
 * 2. When returning to Neutron, extracts either the sidecar lyric file written by Lyrico
 *    or the embedded lyric tag written into the stub, converts it to a same-name lyric file
 *    (`<stem>.lrc` or `<stem>.ttml`), uploads it into the 115 track's exact folder (`cid`),
 *    and immediately prioritizes it in local cache & `pan115_lyrics`.
 */
internal object Pan115LyricoBridge {
    private const val TAG = "NeutronLyricHook"
    private const val SESSION_TTL_MS = 60 * 60_000L
    private const val STAGING_DIR_NAME = "NeutronPan115Lyrics"

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Pan115LyricoBridge").apply { isDaemon = true }
    }

    private data class FileStamp(val size: Long, val mtime: Long)

    private data class PendingSession(
        val guid: Long,
        val sourceId: Int,
        val cid: String,
        val originalStem: String,
        val stagingDir: File,
        val stagingAudio: File,
        val mediaUri: Uri?,
        val beforeAudioStamp: FileStamp,
        val beforeSidecars: Map<String, FileStamp>,
        val beforeLyrics: String?,
        val launchedAtMs: Long
    )

    private val pending = AtomicReference<PendingSession?>(null)

    fun openForTrack(
        context: Context,
        snapshot: PlaybackSnapshot,
        startLyrico: (Intent) -> Boolean
    ) {
        val appCtx = context.applicationContext ?: context
        val state = runCatching { Pan115Runtime.get(appCtx) }.getOrNull()
        val account = state?.client?.account()?.id
        if (state == null || account == null) {
            toast(context, "请先授权 115 网盘后再使用 Lyrico 保存云端歌词")
            return
        }
        val record = runCatching { state.db.fileByGuid(snapshot.guid) }.getOrNull()
        if (record == null) {
            toast(context, "未找到该 115 曲目的云端目录信息")
            return
        }
        val originalStem = record.name.substringBeforeLast('.', record.name).trim()
        if (originalStem.isBlank()) {
            toast(context, "曲目文件名为空，无法生成同名歌词")
            return
        }

        val stagingDir = stagingDirectory(appCtx)
        if (!stagingDir.isDirectory && !stagingDir.mkdirs()) {
            toast(context, "无法创建临时歌词编辑目录")
            return
        }
        cleanupStaging(stagingDir)

        val safeStem = sanitizeLocalStem(originalStem)
        val stubFile = File(stagingDir, "$safeStem.mp3")
        val existingLyrics = state.getExternalLyrics(snapshot.guid)?.first
            ?: state.getLyrics(snapshot.guid)
        val title = snapshot.title.ifBlank { record.metadata.title }.ifBlank { originalStem }
        val artist = snapshot.artist.ifBlank { record.metadata.artist }
        val album = snapshot.album.ifBlank { record.metadata.album }

        try {
            stubFile.writeBytes(buildMinimalTaggedMp3(title, artist, album, existingLyrics))
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: [Pan115] failed writing Lyrico stub: ${t.message}")
            toast(context, "创建临时音频文件失败")
            return
        }

        val contentUri = scanToContentUri(appCtx, stubFile.absolutePath)
        if (contentUri == null) {
            stubFile.delete()
            toast(context, "无法向媒体库注册临时文件以打开 Lyrico")
            return
        }

        val beforeStamp = FileStamp(stubFile.length(), stubFile.lastModified())
        val beforeSidecars = snapshotSidecars(stagingDir, safeStem)
        val session = PendingSession(
            guid = snapshot.guid,
            sourceId = record.sourceId,
            cid = record.cid,
            originalStem = originalStem,
            stagingDir = stagingDir,
            stagingAudio = stubFile,
            mediaUri = contentUri,
            beforeAudioStamp = beforeStamp,
            beforeSidecars = beforeSidecars,
            beforeLyrics = existingLyrics,
            launchedAtMs = SystemClock.elapsedRealtime()
        )

        val openIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(contentUri, "audio/mpeg")
            .apply {
                clipData = ClipData.newRawUri(title, contentUri)
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_NEW_TASK
                )
            }

        mainHandler.post {
            Toast.makeText(
                appCtx,
                "在 Lyrico 中搜索并保存歌词，返回后将自动上传同名歌词到 115 歌曲同目录",
                Toast.LENGTH_LONG
            ).show()
            if (startLyrico(openIntent)) {
                pending.set(session)
            } else {
                cleanupSession(appCtx, session)
                toast(context, "未找到支持该文件的 Lyrico，请先安装")
            }
        }
    }

    fun onHostResume(context: Context?) {
        val current = pending.get() ?: return
        val elapsed = SystemClock.elapsedRealtime() - current.launchedAtMs
        // Ignore immediate onResume firing before Lyrico actually took focus.
        if (elapsed < 600L) return
        if (!pending.compareAndSet(current, null)) return
        val appCtx = context?.applicationContext ?: return
        val expired = elapsed >= SESSION_TTL_MS

        ioExecutor.execute {
            try {
                // Give Lyrico a brief moment to finish flushing to disk.
                Thread.sleep(350L)
                val extracted = extractEditedLyrics(current)
                if (extracted == null) {
                    if (expired) {
                        pan115Log("Lyrico 115 编辑会话已超时清理: ${current.originalStem}")
                    }
                    cleanupSession(appCtx, current)
                    return@execute
                }
                val (lyricText, ext) = extracted
                val targetName = "${current.originalStem}.$ext"
                val state = Pan115Runtime.get(appCtx)
                // Immediately show and prioritize the edited lyric locally while uploading to 115.
                state.saveExternalLyrics(current.guid, lyricText, ext)

                val account = state.client.account()?.id
                if (account == null) {
                    toast(appCtx, "歌词已本地生效，但 115 未登录，未能上传云端")
                    return@execute
                }

                val cancel = Pan115Cancellation()
                val existingId = findExistingFileId(state.client, current.cid, targetName, account, cancel)
                if (existingId != null) {
                    runCatching { state.client.deleteFile(account, current.cid, existingId, cancel) }
                        .onFailure { pan115Log("删除旧同名歌词失败", it as? Exception) }
                }

                val payload = lyricText.toByteArray(Charsets.UTF_8)
                state.client.uploadFile(
                    accountId = account,
                    parent = current.cid,
                    name = targetName,
                    size = payload.size.toLong(),
                    open = { payload.inputStream() },
                    cancel = cancel,
                    progress = {}
                )

                val uploaded = findUploadedEntry(state.client, current.cid, targetName, payload.size.toLong(), account, cancel)
                val lyricRecord = uploaded?.let { entry ->
                    Pan115LyricRecord(
                        sourceId = current.sourceId,
                        fileId = entry.id,
                        cid = current.cid,
                        stemKey = pan115StemKey(targetName),
                        name = targetName,
                        ext = ext,
                        pickCode = entry.pickCode,
                        size = entry.size,
                        modified = entry.modified
                    )
                }
                state.saveExternalLyrics(current.guid, lyricText, ext, lyricRecord)
                pan115Log("Lyrico 同名歌词已上传到 115: $targetName (cid=${current.cid})")
                toast(appCtx, "已保存同名歌词 $targetName 到 115 歌曲同目录")
            } catch (error: Exception) {
                pan115Log("Lyrico 歌词上传 115 失败", error)
                toast(appCtx, "歌词已本地显示，上传 115 失败：${pan115UserMessage(error)}")
            } finally {
                cleanupSession(appCtx, current)
            }
        }
    }

    private fun extractEditedLyrics(session: PendingSession): Pair<String, String>? {
        val safeStem = session.stagingAudio.nameWithoutExtension
        val sidecar = findModifiedSidecar(session.stagingDir, safeStem, session.beforeSidecars)
        if (sidecar != null) {
            val text = runCatching { sidecar.readText(Charsets.UTF_8) }.getOrNull()?.trim()
            if (!text.isNullOrBlank()) {
                val ext = detectLyricExtension(text, pan115Extension(sidecar.name))
                return text to ext
            }
        }

        if (session.stagingAudio.isFile) {
            val afterStamp = FileStamp(session.stagingAudio.length(), session.stagingAudio.lastModified())
            if (afterStamp != session.beforeAudioStamp) {
                val embedded = runCatching {
                    EmbeddedLyricsReader.readEmbeddedLyrics(session.stagingAudio)
                }.getOrNull()?.trim()
                if (!embedded.isNullOrBlank() && embedded != session.beforeLyrics?.trim()) {
                    val ext = detectLyricExtension(embedded, null)
                    return embedded to ext
                }
            }
        }
        return null
    }

    private fun findModifiedSidecar(
        dir: File,
        stem: String,
        before: Map<String, FileStamp>
    ): File? {
        val children = dir.listFiles() ?: return null
        return children
            .filter { f ->
                f.isFile && isPan115Lyric(f.name) &&
                    f.nameWithoutExtension.equals(stem, ignoreCase = true) &&
                    f.length() in 1..(2L * 1024 * 1024)
            }
            .filter { f ->
                val prev = before[f.name]
                prev == null || prev.size != f.length() || prev.mtime != f.lastModified()
            }
            .maxWithOrNull(compareBy<File>({ pan115LyricPriority(pan115Extension(it.name)) }, { it.lastModified() }))
    }

    private fun snapshotSidecars(dir: File, stem: String): Map<String, FileStamp> {
        val out = HashMap<String, FileStamp>()
        dir.listFiles()?.forEach { f ->
            if (f.isFile && isPan115Lyric(f.name) && f.nameWithoutExtension.equals(stem, ignoreCase = true)) {
                out[f.name] = FileStamp(f.length(), f.lastModified())
            }
        }
        return out
    }

    private fun findExistingFileId(
        client: Pan115Client,
        cid: String,
        fileName: String,
        account: String,
        cancel: Pan115Cancellation
    ): String? {
        var offset: Int? = 0
        while (offset != null) {
            val page = client.listFiles(cid, offset, accountId = account, cancel = cancel)
            val hit = page.entries.firstOrNull { !it.isDirectory && it.name.equals(fileName, ignoreCase = true) }
            if (hit != null) return hit.id
            offset = page.nextOffset
        }
        return null
    }

    private fun findUploadedEntry(
        client: Pan115Client,
        cid: String,
        fileName: String,
        size: Long,
        account: String,
        cancel: Pan115Cancellation
    ): Pan115Entry? {
        var offset: Int? = 0
        var fallback: Pan115Entry? = null
        while (offset != null) {
            val page = client.listFiles(cid, offset, accountId = account, cancel = cancel)
            for (entry in page.entries) {
                if (entry.isDirectory || !entry.name.equals(fileName, ignoreCase = true)) continue
                if (entry.size == size) return entry
                fallback = entry
            }
            offset = page.nextOffset
        }
        return fallback
    }

    private fun stagingDirectory(context: Context): File {
        val downloads = runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }.getOrNull()
        return if (downloads != null && (downloads.isDirectory || downloads.mkdirs())) {
            File(downloads, STAGING_DIR_NAME)
        } else {
            File(context.cacheDir, STAGING_DIR_NAME)
        }
    }

    private fun cleanupStaging(dir: File) {
        dir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun cleanupSession(context: Context, session: PendingSession) {
        session.mediaUri?.let { uri ->
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
        runCatching { session.stagingAudio.delete() }
        val safeStem = session.stagingAudio.nameWithoutExtension
        session.stagingDir.listFiles()?.forEach { f ->
            if (f.isFile && f.nameWithoutExtension.equals(safeStem, ignoreCase = true)) {
                runCatching { f.delete() }
            }
        }
    }

    private fun scanToContentUri(context: Context, absPath: String): Uri? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<Uri?>(null)
        return try {
            MediaScannerConnection.scanFile(context, arrayOf(absPath), arrayOf("audio/mpeg")) { _, uri ->
                if (uri != null && uri.scheme == "content") ref.set(uri)
                latch.countDown()
            }
            latch.await(2500L, TimeUnit.MILLISECONDS)
            ref.get()
        } catch (_: Throwable) {
            null
        }
    }

    private fun toast(context: Context, message: String) {
        mainHandler.post { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }

    internal fun sanitizeLocalStem(stem: String): String =
        stem.replace('/', '_').replace('\\', '_').replace('\u0000', '_').trim().ifBlank { "track" }

    internal fun detectLyricExtension(text: String, preferredExt: String?): String {
        val trimmed = text.trimStart()
        if (trimmed.startsWith("<tt", ignoreCase = true) ||
            (trimmed.startsWith("<?xml", ignoreCase = true) && trimmed.contains("<tt", ignoreCase = true))
        ) {
            return "ttml"
        }
        val ext = preferredExt?.lowercase(Locale.ROOT)?.takeIf { it in pan115LyricExtensions }
        return ext ?: "lrc"
    }

    /**
     * Generates a minimal, spec-valid ID3v2.3 + MPEG1 Layer3 MP3 stub so Lyrico can
     * open, identify, and save lyrics for a 115 cloud track without downloading the real audio.
     */
    internal fun buildMinimalTaggedMp3(
        title: String,
        artist: String,
        album: String,
        existingLyrics: String? = null
    ): ByteArray {
        val frames = ByteArrayOutputStream()
        fun writeUtf16TextFrame(id: String, value: String) {
            if (value.isBlank()) return
            val encoded = value.toByteArray(Charsets.UTF_16LE)
            val payloadSize = 1 + 2 + encoded.size
            frames.write(id.toByteArray(Charsets.US_ASCII))
            writeIntBE(frames, payloadSize)
            frames.write(0)
            frames.write(0)
            frames.write(1) // UTF-16 with BOM (ID3v2.3)
            frames.write(0xFF)
            frames.write(0xFE)
            frames.write(encoded)
        }
        writeUtf16TextFrame("TIT2", title)
        writeUtf16TextFrame("TPE1", artist)
        writeUtf16TextFrame("TALB", album)
        if (!existingLyrics.isNullOrBlank()) {
            val encoded = existingLyrics.toByteArray(Charsets.UTF_16LE)
            // encoding(1) + lang(3) + empty descriptor BOM+NUL(4) + text BOM(2) + text
            val payloadSize = 1 + 3 + 4 + 2 + encoded.size
            frames.write("USLT".toByteArray(Charsets.US_ASCII))
            writeIntBE(frames, payloadSize)
            frames.write(0)
            frames.write(0)
            frames.write(1)
            frames.write("eng".toByteArray(Charsets.US_ASCII))
            frames.write(0xFF); frames.write(0xFE); frames.write(0x00); frames.write(0x00)
            frames.write(0xFF); frames.write(0xFE)
            frames.write(encoded)
        }

        val frameBytes = frames.toByteArray()
        val out = ByteArrayOutputStream(10 + frameBytes.size + 4 * 417)
        // ID3v2.3 header with syncsafe size
        out.write("ID3".toByteArray(Charsets.US_ASCII))
        out.write(3)
        out.write(0)
        out.write(0)
        val sz = frameBytes.size
        out.write((sz ushr 21) and 0x7F)
        out.write((sz ushr 14) and 0x7F)
        out.write((sz ushr 7) and 0x7F)
        out.write(sz and 0x7F)
        out.write(frameBytes)

        // 4 silent MPEG1 Layer3 128kbps 44.1kHz stereo frames (417 bytes each)
        val silentFrame = ByteArray(417).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xFB.toByte()
            this[2] = 0x90.toByte()
            this[3] = 0x00.toByte()
        }
        repeat(4) { out.write(silentFrame) }
        return out.toByteArray()
    }

    private fun writeIntBE(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }
}
