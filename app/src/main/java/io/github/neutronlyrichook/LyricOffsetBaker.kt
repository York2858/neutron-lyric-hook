package io.github.neutronlyrichook

import android.content.Context
import android.media.MediaScannerConnection
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/**
 * Bakes a per-track lyric offset into the actual lyric payload when playback moves to another
 * track. The offset is written to:
 *  - the sidecar lyric file that produced the displayed lyrics (LRC / TTML / YRC / QRC / KRC / LYS), and
 *  - the audio file's embedded lyrics tag when the container supports it.
 *
 * After a successful bake the SharedPreferences offset is reset to zero so the shift is not
 * applied twice. No `.bak` copies are left behind.
 */
object LyricOffsetBaker {
    private const val TAG = "NeutronLyricHook"
    private val executor = Executors.newSingleThreadExecutor()

    fun bakeOnTrackChange(context: Context?, previous: PlaybackSnapshot, offsetMs: Int) {
        if (context == null || offsetMs == 0) return
        if (previous.guid == 0L && previous.title.isBlank()) return
        val appCtx = context.applicationContext ?: context
        executor.execute {
            try {
                bake(appCtx, previous, offsetMs)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: lyric offset bake failed: ${t.message}")
            }
        }
    }

    private fun bake(context: Context, snapshot: PlaybackSnapshot, offsetMs: Int) {
        val key = LyricSettingsStore.trackOffsetKey(snapshot.guid, snapshot.title, snapshot.artist)
        if (key.isBlank()) return
        val store = LyricSettingsStore(context)
        // The user may have changed the offset again after the switch was observed.
        if (store.getTrackOffsetMs(key) != offsetMs) return

        var lyrics = snapshot.lyrics
        if (lyrics.lines.isEmpty() && snapshot.title.isNotBlank()) {
            lyrics = LyricResolver.resolve(context, snapshot.guid, snapshot.title, snapshot.artist)
        }
        val audioFile = (lyrics.audioPath ?: LyricResolver.findAudioFilePathByGuid(context, snapshot.guid))
            ?.let { File(it) }
            ?.takeIf { it.isFile }

        val sourcePath = lyrics.sourcePath
        if (!sourcePath.isNullOrBlank()) {
            val sourceFile = File(sourcePath)
            if (!sourceFile.isFile) {
                XposedBridge.log("$TAG: offset bake skipped, missing lyric file: $sourcePath")
                return
            }
            val payload = decodeText(sourceFile.readBytes())
            if (payload == null) {
                XposedBridge.log("$TAG: offset bake skipped, unsupported encoding: ${sourceFile.name}")
                return
            }
            val shifted = LyricTimelineShifter.shift(payload.text, offsetMs, sourceFile.extension)
            if (shifted == payload.text) {
                // Nothing time-based in the file; do not clear the offset silently.
                XposedBridge.log("$TAG: offset bake skipped, no timestamps in ${sourceFile.name}")
                return
            }
            if (!writeText(sourceFile, shifted, payload.charset, payload.bom)) {
                XposedBridge.log("$TAG: offset bake failed writing ${sourceFile.name}")
                return
            }
            val tagOk = runCatching {
                audioFile?.let { AudioTagWriter.writeLyricsToFile(it, shifted) } ?: false
            }.getOrDefault(false)
            if (tagOk) {
                audioFile?.let { scan(context, it) }
            }
            store.setTrackOffsetMs(key, 0)
            XposedBridge.log(
                "$TAG: offset baked ${offsetMs}ms into ${sourceFile.name} (tag=$tagOk)"
            )
            return
        }

        if (lyrics.source.contains("内嵌", ignoreCase = true) && audioFile != null) {
            val raw = LyricResolver.readEmbeddedLyrics(audioFile)
            if (raw.isNullOrBlank()) {
                XposedBridge.log("$TAG: offset bake skipped, embedded lyrics missing: ${audioFile.name}")
                return
            }
            val shifted = LyricTimelineShifter.shift(raw, offsetMs, audioFile.extension)
            if (shifted == raw) {
                XposedBridge.log("$TAG: offset bake skipped, no timestamps in embedded lyrics")
                return
            }
            if (AudioTagWriter.writeLyricsToFile(audioFile, shifted)) {
                scan(context, audioFile)
                store.setTrackOffsetMs(key, 0)
                XposedBridge.log("$TAG: offset baked ${offsetMs}ms into embedded lyrics of ${audioFile.name}")
            } else {
                XposedBridge.log("$TAG: offset bake failed writing tags of ${audioFile.name}")
            }
            return
        }

        XposedBridge.log("$TAG: offset bake skipped, no writable lyric source (source=${lyrics.source})")
    }

    private fun scan(context: Context, file: File) {
        runCatching {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
        }
    }

    // ------------------------------------------------------------------ text IO

    private data class TextPayload(val text: String, val charset: Charset, val bom: ByteArray?)

    private fun decodeText(bytes: ByteArray): TextPayload? {
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return TextPayload(
                String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE),
                StandardCharsets.UTF_16LE,
                byteArrayOf(0xFF.toByte(), 0xFE.toByte())
            )
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return TextPayload(
                String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE),
                StandardCharsets.UTF_16BE,
                byteArrayOf(0xFE.toByte(), 0xFF.toByte())
            )
        }
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return TextPayload(
                String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8),
                StandardCharsets.UTF_8,
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
            )
        }
        val utf8 = String(bytes, StandardCharsets.UTF_8)
        if (!utf8.contains('\uFFFD')) {
            return TextPayload(utf8, StandardCharsets.UTF_8, null)
        }
        return try {
            TextPayload(String(bytes, Charset.forName("GB18030")), Charset.forName("GB18030"), null)
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeText(file: File, text: String, charset: Charset, bom: ByteArray?): Boolean {
        return try {
            val body = text.toByteArray(charset)
            val bytes = if (bom == null) body else bom + body
            val tmp = File(file.parentFile, ".${file.name}.offset_tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                if (!tmp.renameTo(file)) {
                    // renameTo over an existing file is not supported on every Android filesystem.
                    FileOutputStream(file).use { out ->
                        out.write(bytes)
                        out.fd.sync()
                    }
                    tmp.delete()
                }
                true
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: lyric file write failed for ${file.name}: ${t.message}")
            false
        }
    }
}
