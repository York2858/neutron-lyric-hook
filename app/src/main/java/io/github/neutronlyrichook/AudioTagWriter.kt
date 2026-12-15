package io.github.neutronlyrichook

import android.content.Context
import android.media.MediaScannerConnection
import de.robv.android.xposed.XposedBridge
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

internal data class AnalysisTags(val bpm: Int?, val linearGain: Float,
    val peak: Double? = null, val reference: Double? = null,
    val albumGain: Double? = null, val albumPeak: Double? = null
) {
    init { require(bpm == null || bpm in 1..65535) }

    val trackGain: String? = linearGain.takeIf { it.isFinite() && it > 0f }?.let {
        String.format(java.util.Locale.ROOT, "%+.2f dB", 20.0 * kotlin.math.log10(it.toDouble()))
    }

    val replayGain = buildMap {
        val gain = trackGain ?: return@buildMap
        fun format(pattern: String, v: Double) = String.format(java.util.Locale.ROOT, pattern, v)
        put("REPLAYGAIN_TRACK_GAIN", gain)
        peak?.let { put("REPLAYGAIN_TRACK_PEAK", format("%.8f", it)) }
        reference?.let { put("REPLAYGAIN_REFERENCE_LOUDNESS", format("%.2f LUFS", it)) }
        albumGain?.let { put("REPLAYGAIN_ALBUM_GAIN", format("%+.2f dB", it)) }
        albumPeak?.let { put("REPLAYGAIN_ALBUM_PEAK", format("%.8f", it)) }
    }
}

// File timestamps can be restored asynchronously after a successful rename.
internal class AnalysisSource(file: File) {
    private val length = file.length()
    private val hash = digest(file)

    private fun digest(file: File): ByteArray {
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                sha.update(buffer, 0, n)
            }
        }
        return sha.digest()
    }

    fun verify(file: File) {
        if (file.length() != length || !hash.contentEquals(digest(file))) throw SourceChanged()
    }

    class SourceChanged : java.io.IOException("Audio file changed during analysis")
}

object AudioTagWriter {

    internal fun writeAnalysis(file: File, tags: AnalysisTags, source: AnalysisSource = AnalysisSource(file)): Boolean = synchronized(writeLock) {
        if (tags.bpm == null && tags.trackGain == null) return@synchronized false
        if (!file.isFile || !file.canWrite()) return@synchronized false
        when (file.extension.lowercase()) {
            "m4a", "m4b", "mp4", "alac" -> writeMp4Tags(file, null, null, tags, source)
            "mp3" -> writeId3v2Tags(file, null, null, tags, source)
            "flac" -> writeFlacTags(file, null, null, tags, source)
            else -> false
        }
    }

    private const val TAG = "NeutronLyricHook"
    private val writerExecutor = Executors.newSingleThreadExecutor()
    private val writeLock = Any()

    fun writeRatingAsync(context: Context?, guid: Long, rating: Int, trackTitle: String = "") {
        if (guid == 0L) return
        val normalized = rating.coerceIn(0, 5)
        val appCtx = context?.applicationContext
        writerExecutor.execute {
            try {
                val path = QueueRepository.findAudioFilePathByGuid(guid)
                if (path.isNullOrBlank()) {
                    XposedBridge.log("$TAG: tag write skipped, no path for guid=$guid ($trackTitle)")
                    return@execute
                }
                if (isRemoteTrackPath(path)) return@execute
                val file = File(path)
                if (!file.isFile || !file.canRead()) {
                    XposedBridge.log("$TAG: tag write skipped, unreadable: $path")
                    return@execute
                }
                val ok = writeRatingToFile(file, normalized)
                XposedBridge.log("$TAG: tag write rating=$normalized ok=$ok file=${file.name}")
                if (ok && appCtx != null) {
                    runCatching {
                        MediaScannerConnection.scanFile(appCtx, arrayOf(file.absolutePath), null, null)
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: tag write failed: ${t.message}")
            }
        }
    }

    internal fun writeRatingToFile(file: File, rating: Int): Boolean =
        writeTagsToFile(file, rating = rating, lyrics = null)

    internal fun writeLyricsToFile(file: File, lyrics: String): Boolean =
        writeTagsToFile(file, rating = null, lyrics = lyrics)

    private fun writeTagsToFile(file: File, rating: Int?, lyrics: String?): Boolean = synchronized(writeLock) {
        if (rating == null && lyrics == null) return@synchronized false
        val ext = file.extension.lowercase()
        val magic = ByteArray(12)
        val readCount = FileInputStream(file).use { it.read(magic) }
        if (readCount < 4) return@synchronized false

        when {
            magic[0] == 'f'.code.toByte() && magic[1] == 'L'.code.toByte() &&
                magic[2] == 'a'.code.toByte() && magic[3] == 'C'.code.toByte() ->
                writeFlacTags(file, rating, lyrics)

            readCount >= 8 && magic[4] == 'f'.code.toByte() && magic[5] == 't'.code.toByte() &&
                magic[6] == 'y'.code.toByte() && magic[7] == 'p'.code.toByte() ->
                writeMp4Tags(file, rating, lyrics)

            magic[0] == 'I'.code.toByte() && magic[1] == 'D'.code.toByte() &&
                magic[2] == '3'.code.toByte() ->
                writeId3v2Tags(file, rating, lyrics)

            ext == "mp3" -> writeId3v2Tags(file, rating, lyrics)
            ext in setOf("m4a", "mp4", "m4b", "aac", "alac") -> writeMp4Tags(file, rating, lyrics)
            ext == "flac" -> writeFlacTags(file, rating, lyrics)
            else -> false
        }
    }

    // -------------------------------------------------------------------------
    // FLAC: VORBIS_COMMENT RATING=20..100 (or remove when 0)
    // -------------------------------------------------------------------------

    private data class FlacBlock(val type: Int, val data: ByteArray)

    private fun writeFlacTags(file: File, rating: Int?, lyrics: String?, analysis: AnalysisTags? = null, source: AnalysisSource? = null): Boolean {
        val totalLen = file.length()
        if (totalLen < 8L) return false

        val blocks = ArrayList<FlacBlock>()
        var audioStart = -1L

        RandomAccessFile(file, "r").use { raf ->
            val sig = ByteArray(4)
            raf.readFully(sig)
            if (String(sig, StandardCharsets.US_ASCII) != "fLaC") return false
            while (raf.filePointer + 4 <= totalLen) {
                val hdr = ByteArray(4)
                raf.readFully(hdr)
                val isLast = (hdr[0].toInt() and 0x80) != 0
                val type = hdr[0].toInt() and 0x7F
                val len = ((hdr[1].toInt() and 0xFF) shl 16) or
                    ((hdr[2].toInt() and 0xFF) shl 8) or
                    (hdr[3].toInt() and 0xFF)
                if (len < 0 || raf.filePointer + len > totalLen) return false
                val payload = ByteArray(len)
                raf.readFully(payload)
                blocks.add(FlacBlock(type, payload))
                if (isLast) {
                    audioStart = raf.filePointer
                    break
                }
            }
        }
        if (audioStart < 8L) return false

        val vorbisIdx = blocks.indexOfFirst { it.type == 4 }
        val updatedVorbisPayload = buildFlacVorbisComment(
            existing = if (vorbisIdx >= 0) blocks[vorbisIdx].data else null,
            rating = rating,
            lyrics = lyrics,
            analysis = analysis
        )
        if (updatedVorbisPayload.size > 0xffffff) return false

        val nonPadding = ArrayList<FlacBlock>()
        for ((idx, b) in blocks.withIndex()) {
            if (b.type == 1 || idx == vorbisIdx) continue
            nonPadding.add(b)
        }
        nonPadding.add(FlacBlock(4, updatedVorbisPayload))

        val requiredMetaPayloadAndHeaders = 4L + nonPadding.sumOf { 4L + it.data.size }
        val availableMetaRegion = audioStart

        // Check if we can rewrite metadata region in-place without moving audio frames
        val canFitInPlace = requiredMetaPayloadAndHeaders == availableMetaRegion ||
            requiredMetaPayloadAndHeaders + 4L <= availableMetaRegion
        if (canFitInPlace && analysis == null) {
            val out = ByteArrayOutputStream(availableMetaRegion.toInt())
            out.write("fLaC".toByteArray(StandardCharsets.US_ASCII))
            val paddingNeeded = (availableMetaRegion - requiredMetaPayloadAndHeaders).toInt()
            for (i in nonPadding.indices) {
                val b = nonPadding[i]
                val isLast = (paddingNeeded == 0 && i == nonPadding.lastIndex)
                writeFlacBlock(out, b.type, b.data, isLast)
            }
            if (paddingNeeded >= 4) {
                writeFlacBlock(out, 1, ByteArray(paddingNeeded - 4), isLast = true)
            }
            val metaBytes = out.toByteArray()
            if (metaBytes.size.toLong() == availableMetaRegion) {
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(0L)
                    raf.write(metaBytes)
                }
                return true
            }
        }

        // Fallback: safe temp-file rewrite with extra 4096B PADDING block
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(StandardCharsets.US_ASCII))
        for (b in nonPadding) {
            writeFlacBlock(out, b.type, b.data, isLast = false)
        }
        writeFlacBlock(out, 1, ByteArray(4096), isLast = true)
        return rewriteWithPrefix(file, audioStart, out.toByteArray(), source)
    }

    private fun writeFlacBlock(out: ByteArrayOutputStream, type: Int, payload: ByteArray, isLast: Boolean) {
        val len = payload.size
        out.write((type and 0x7F) or (if (isLast) 0x80 else 0))
        out.write((len ushr 16) and 0xFF)
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(payload)
    }

    private fun buildFlacVorbisComment(existing: ByteArray?, rating: Int?, lyrics: String?, analysis: AnalysisTags?): ByteArray {
        var vendor = "NeutronMP".toByteArray(StandardCharsets.UTF_8)
        val comments = ArrayList<String>()

        if (existing != null && analysis != null) require(existing.size >= 8)
        if (existing != null && existing.size >= 8) {
            val buf = ByteBuffer.wrap(existing).order(ByteOrder.LITTLE_ENDIAN)
            val vLen = buf.int
            if (analysis != null) require(vLen in 0..existing.size - 8)
            if (vLen >= 0 && vLen <= existing.size - 8) {
                vendor = ByteArray(vLen)
                buf.get(vendor)
                val count = buf.int
                if (analysis != null) require(count in 0..10000)
                if (count in 0..10000) {
                    for (i in 0 until count) {
                        if (analysis != null) require(buf.remaining() >= 4)
                        if (buf.remaining() < 4) break
                        val cLen = buf.int
                        if (analysis != null) require(cLen in 0..buf.remaining())
                        if (cLen < 0 || cLen > buf.remaining()) break
                        val cBytes = ByteArray(cLen)
                        buf.get(cBytes)
                        val str = String(cBytes, StandardCharsets.UTF_8)
                        val key = str.substringBefore('=').uppercase()
                        if (rating != null && (key == "RATING" || key.startsWith("RATING:"))) continue
                        if (lyrics != null && (key == "LYRICS" || key == "SYNCEDLYRICS" || key == "UNSYNCEDLYRICS")) continue
                        if (analysis?.bpm != null && key == "BPM") continue
                        if (analysis?.replayGain?.containsKey(key) == true) continue
                        comments.add(str)
                    }
                }
            }
        }

        if (rating != null && rating > 0) {
            comments.add("RATING=${rating * 20}")
        }
        if (lyrics != null) {
            comments.add("LYRICS=$lyrics")
        }

        val out = ByteArrayOutputStream()
        analysis?.bpm?.let { comments.add("BPM=$it") }
        analysis?.replayGain?.forEach { (key, value) -> comments.add("$key=$value") }
        writeLeInt(out, vendor.size)
        out.write(vendor)
        writeLeInt(out, comments.size)
        for (c in comments) {
            val cb = c.toByteArray(StandardCharsets.UTF_8)
            writeLeInt(out, cb.size)
            out.write(cb)
        }
        return out.toByteArray()
    }

    // -------------------------------------------------------------------------
    // MP3 / ID3v2: POPM frame ("NeutronMP\0" + rating byte + 4-byte playcount)
    // -------------------------------------------------------------------------

    private fun writeId3v2Tags(file: File, rating: Int?, lyrics: String?, analysis: AnalysisTags? = null, source: AnalysisSource? = null): Boolean {
        val len = file.length()
        val hasId3 = RandomAccessFile(file, "r").use { raf ->
            if (len < 10L) false else {
                val hdr = ByteArray(3)
                raf.readFully(hdr)
                hdr[0] == 'I'.code.toByte() && hdr[1] == 'D'.code.toByte() && hdr[2] == '3'.code.toByte()
            }
        }

        if (!hasId3) {
            if ((rating == null || rating <= 0) && lyrics == null && analysis == null) return true
            val frames = ByteArrayOutputStream()
            if (rating != null && rating > 0) frames.write(buildPopmFrame(majorVersion = 3, rating = rating))
            if (lyrics != null) frames.write(buildUsltFrame(majorVersion = 3, lyrics = lyrics))
            analysis?.let { appendAnalysisFrames(frames, 3, it) }
            val frameBytes = frames.toByteArray()
            val tagBodySize = frameBytes.size + 1024
            val out = ByteArrayOutputStream(10 + tagBodySize)
            out.write("ID3".toByteArray(StandardCharsets.US_ASCII))
            out.write(3) // v2.3
            out.write(0)
            out.write(0)
            writeSynchsafeInt(out, tagBodySize)
            out.write(frameBytes)
            out.write(ByteArray(1024))
            return rewriteWithPrefix(file, 0L, out.toByteArray(), source)
        }

        val hdr = ByteArray(10)
        var oldTagSize = 0
        var majorVersion = 3
        var minorVersion = 0
        var flags = 0
        var oldTagBytes = ByteArray(0)

        RandomAccessFile(file, "r").use { raf ->
            raf.readFully(hdr)
            majorVersion = hdr[3].toInt() and 0xFF
            minorVersion = hdr[4].toInt() and 0xFF
            flags = hdr[5].toInt() and 0xFF
            oldTagSize = ((hdr[6].toInt() and 0x7F) shl 21) or
                ((hdr[7].toInt() and 0x7F) shl 14) or
                ((hdr[8].toInt() and 0x7F) shl 7) or
                (hdr[9].toInt() and 0x7F)
            if (oldTagSize < 0 || 10L + oldTagSize > len || oldTagSize > 64 * 1024 * 1024) return false
            oldTagBytes = ByteArray(oldTagSize)
            raf.readFully(oldTagBytes)
        }

        // Only rewrite v2.3 and v2.4 directly; fallback if flags have global unsync or unknown version
        if ((majorVersion != 3 && majorVersion != 4) || (flags and 0x80) != 0) {
            return false
        }

        if (analysis != null && flags != 0) return false
        var pos = 0
        val extHeaderBytes: ByteArray
        if ((flags and 0x40) != 0 && oldTagBytes.size >= 4) {
            val extSize = if (majorVersion == 4) {
                readSynchsafeInt(oldTagBytes, 0)
            } else {
                4 + readBeInt(oldTagBytes, 0)
            }
            if (extSize in 4..oldTagBytes.size) {
                extHeaderBytes = oldTagBytes.copyOfRange(0, extSize)
                pos = extSize
            } else {
                extHeaderBytes = ByteArray(0)
            }
        } else {
            extHeaderBytes = ByteArray(0)
        }

        val framesOut = ByteArrayOutputStream(oldTagBytes.size + 64)
        framesOut.write(extHeaderBytes)

        while (pos + 10 <= oldTagBytes.size) {
            val f0 = oldTagBytes[pos].toInt() and 0xFF
            if (f0 == 0) break // padding reached
            val frameId = String(oldTagBytes, pos, 4, StandardCharsets.ISO_8859_1)
            val fSize = if (majorVersion == 4) {
                readSynchsafeInt(oldTagBytes, pos + 4)
            } else {
                readBeInt(oldTagBytes, pos + 4)
            }
            if (fSize < 0 || fSize > oldTagBytes.size - pos - 10) {
                return false
            }
            val replace = when {
                frameId == "TBPM" -> analysis?.bpm != null
                frameId == "TXXX" && analysis?.trackGain != null -> {
                    if (oldTagBytes[pos + 9].toInt() != 0 || fSize < 2) return false
                    val charset = when (oldTagBytes[pos + 10].toInt()) {
                        0 -> Charsets.ISO_8859_1
                        1 -> Charsets.UTF_16
                        2 -> Charsets.UTF_16BE
                        3 -> Charsets.UTF_8
                        else -> return false
                    }
                    String(oldTagBytes, pos + 11, fSize - 1, charset)
                        .substringBefore('\u0000').uppercase() in analysis.replayGain
                }
                else -> false
            }
            if (!replace && (frameId != "POPM" || rating == null)) {
                if (frameId != "USLT" || lyrics == null) {
                    framesOut.write(oldTagBytes, pos, 10 + fSize)
                }
            }
            pos += 10 + fSize
        }

        if (rating != null && rating > 0) {
            framesOut.write(buildPopmFrame(majorVersion, rating))
        }
        if (lyrics != null) {
            framesOut.write(buildUsltFrame(majorVersion, lyrics))
        }

        if (analysis != null) {
            if ((pos until oldTagBytes.size).any { oldTagBytes[it].toInt() != 0 }) return false
            appendAnalysisFrames(framesOut, majorVersion, analysis)
        }
        val newFrames = framesOut.toByteArray()
        if (analysis == null && newFrames.size <= oldTagSize) {
            // Fast in-place rewrite inside existing ID3v2 padding
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(10L)
                raf.write(newFrames)
                val pad = ByteArray(oldTagSize - newFrames.size)
                if (pad.isNotEmpty()) raf.write(pad)
            }
            return true
        }

        val newTagBodySize = newFrames.size + 1024
        val out = ByteArrayOutputStream(10 + newTagBodySize)
        out.write("ID3".toByteArray(StandardCharsets.US_ASCII))
        out.write(majorVersion)
        out.write(minorVersion)
        out.write(flags and 0x4F) // preserve ext header flag only if valid
        writeSynchsafeInt(out, newTagBodySize)
        out.write(newFrames)
        out.write(ByteArray(1024))
        return rewriteWithPrefix(file, 10L + oldTagSize, out.toByteArray(), source)
    }

    private fun appendAnalysisFrames(out: ByteArrayOutputStream, version: Int, tags: AnalysisTags) {
        fun textFrame(id: String, text: String) {
            val bytes = text.toByteArray(Charsets.ISO_8859_1)
            out.write(id.toByteArray(Charsets.US_ASCII))
            if (version == 4) writeSynchsafeInt(out, bytes.size + 1) else writeBeInt(out, bytes.size + 1)
            out.write(byteArrayOf(0, 0, 0)) // flags and Latin-1 encoding
            out.write(bytes)
        }
        tags.bpm?.let { textFrame("TBPM", it.toString()) }
        tags.replayGain.forEach { (key, value) -> textFrame("TXXX", "$key\u0000$value") }
    }

    private fun buildPopmFrame(majorVersion: Int, rating: Int): ByteArray {
        val popmByte = when (rating.coerceIn(0, 5)) {
            5 -> 255
            4 -> 196
            3 -> 128
            2 -> 64
            1 -> 1
            else -> 0
        }
        val payload = ByteArrayOutputStream(15).apply {
            write("NeutronMP".toByteArray(StandardCharsets.ISO_8859_1))
            write(0)
            write(popmByte)
            write(0)
            write(0)
            write(0)
            write(0)
        }.toByteArray()

        return ByteArrayOutputStream(10 + payload.size).apply {
            write("POPM".toByteArray(StandardCharsets.ISO_8859_1))
            if (majorVersion == 4) writeSynchsafeInt(this, payload.size) else writeBeInt(this, payload.size)
            write(0)
            write(0)
            write(payload)
        }.toByteArray()
    }

    private fun buildUsltFrame(majorVersion: Int, lyrics: String): ByteArray {
        val text = lyrics.toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArrayOutputStream(5 + text.size).apply {
            write(3) // UTF-8
            write('e'.code)
            write('n'.code)
            write('g'.code)
            write(0) // empty content descriptor
            write(text)
        }.toByteArray()

        return ByteArrayOutputStream(10 + payload.size).apply {
            write("USLT".toByteArray(StandardCharsets.ISO_8859_1))
            if (majorVersion == 4) writeSynchsafeInt(this, payload.size) else writeBeInt(this, payload.size)
            write(0)
            write(0)
            write(payload)
        }.toByteArray()
    }

    // -------------------------------------------------------------------------
    // MP4 / M4A: moov -> udta -> meta -> ilst -> ----:com.apple.iTunes:RATING
    // -------------------------------------------------------------------------

    private data class AtomRef(val type: String, val start: Long, val size: Long, val headerSize: Int)

    private fun writeMp4Tags(file: File, rating: Int?, lyrics: String?, analysis: AnalysisTags? = null, source: AnalysisSource? = null): Boolean {
        val fileLen = file.length()
        if (fileLen < 16L) return false

        val topAtoms = RandomAccessFile(file, "r").use { raf ->
            readAtomsInRange(raf, 0L, fileLen)
        }
        val moovAtom = topAtoms.firstOrNull { it.type == "moov" } ?: return false
        val mdatAtom = topAtoms.firstOrNull { it.type == "mdat" }

        if (analysis != null && (mdatAtom == null || moovAtom.headerSize != 8 ||
                topAtoms.count { it.type == "mdat" } != 1 || topAtoms.any { it.type == "moof" })) return false
        val oldMoovSize = moovAtom.size
        if (oldMoovSize < 8L || oldMoovSize > 64L * 1024L * 1024L) return false

        val oldMoov = ByteArray(oldMoovSize.toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(moovAtom.start)
            raf.readFully(oldMoov)
        }

        // Try fast in-place update inside existing moov padding (`free` atom) first!
        val moovChildren = readAtomsInBytes(oldMoov, moovAtom.headerSize, oldMoov.size)
        if (analysis != null && (moovChildren.sumOf { it.size } + moovAtom.headerSize != oldMoovSize ||
                moovChildren.count { it.type == "udta" } > 1)) return false
        val newMoov = rebuildMoovWithTags(oldMoov, moovAtom.headerSize, moovChildren, rating, lyrics, analysis)
            ?: return false

        val freeTopRightAfterMoov = topAtoms.firstOrNull {
            it.type == "free" && it.start == moovAtom.start + moovAtom.size
        }

        if (analysis == null && newMoov.size == oldMoov.size) {
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(moovAtom.start)
                raf.write(newMoov)
            }
            return true
        }

        // If `moov` grew or shrank but a top-level `free` atom immediately follows `moov` and can absorb delta:
        val delta = newMoov.size - oldMoov.size
        if (analysis == null && freeTopRightAfterMoov != null && freeTopRightAfterMoov.size - delta >= 8L && delta < freeTopRightAfterMoov.size) {
            val newFreeSize = (freeTopRightAfterMoov.size - delta).toInt()
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(moovAtom.start)
                raf.write(newMoov)
                writeBeIntToRaf(raf, newFreeSize)
                raf.write("free".toByteArray(StandardCharsets.US_ASCII))
                if (newFreeSize > 8) {
                    raf.write(ByteArray(minOf(newFreeSize - 8, 4096)))
                }
            }
            return true
        }

        // Otherwise, rewrite file safely via temp file; if `moov` precedes `mdat`, shift all stco/co64 offsets by `delta`!
        val moovBeforeMdat = mdatAtom == null || moovAtom.start < mdatAtom.start
        val patchedMoov = if (moovBeforeMdat) {
            shiftMp4ChunkOffsets(newMoov, moovAtom.headerSize, newMoov.size, delta.toLong())
        } else {
            newMoov
        }

        val tmpFile = File.createTempFile(".neutron-", ".tmp", file.absoluteFile.parentFile)
        try {
            FileInputStream(file).use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val beforeSize = moovAtom.start
                    copyStreamExact(input, output, beforeSize)
                    skipExact(input, oldMoovSize)
                    output.write(patchedMoov)
                    copyStreamRemaining(input, output)
                    output.fd.sync()
                }
            }
            return replaceFileAtomically(tmpFile, file, source)
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
    }

    private fun rebuildMoovWithTags(
        moovBytes: ByteArray,
        childrenStart: Int,
        moovChildren: List<AtomRef>,
        rating: Int?,
        lyrics: String?,
        analysis: AnalysisTags?
    ): ByteArray? {
        val udta = moovChildren.firstOrNull { it.type == "udta" }
        val newUdtaBytes = if (udta != null) {
            val udtaPayload = moovBytes.copyOfRange(udta.start.toInt() + udta.headerSize, (udta.start + udta.size).toInt())
            val udtaChildren = readAtomsInBytes(udtaPayload, 0, udtaPayload.size)
            if (analysis != null && (udtaChildren.sumOf { it.size } != udtaPayload.size.toLong() ||
                    udtaChildren.count { it.type == "meta" } > 1)) return null
            val meta = udtaChildren.firstOrNull { it.type == "meta" }
            val newMeta = buildMetaAtom(
                if (meta != null) udtaPayload.copyOfRange(meta.start.toInt(), (meta.start + meta.size).toInt()) else null,
                rating,
                lyrics,
                analysis
            ) ?: return null
            val childrenOut = ByteArrayOutputStream()
            var wroteMeta = false
            for (c in udtaChildren) {
                if (c.type == "meta") {
                    childrenOut.write(newMeta)
                    wroteMeta = true
                } else {
                    childrenOut.write(udtaPayload, c.start.toInt(), c.size.toInt())
                }
            }
            if (!wroteMeta) childrenOut.write(newMeta)
            wrapBox("udta", childrenOut.toByteArray())
        } else {
            val newMeta = buildMetaAtom(null, rating, lyrics, analysis) ?: return null
            wrapBox("udta", newMeta)
        }

        // Check if a `free` atom directly inside `moov` can keep moov size exact
        val moovFree = moovChildren.firstOrNull { it.type == "free" || it.type == "skip" }
        val nonFreeSize = childrenStart + moovChildren.sumOf {
            when (it.type) {
                "udta" -> newUdtaBytes.size
                "free", "skip" -> 0
                else -> it.size.toInt()
            }
        } + (if (udta == null) newUdtaBytes.size else 0)

        val out = ByteArrayOutputStream(maxOf(moovBytes.size, nonFreeSize + 64))
        // Reserve 8-byte header
        out.write(ByteArray(8))
        var wroteUdta = false
        for (c in moovChildren) {
            when (c.type) {
                "udta" -> {
                    out.write(newUdtaBytes)
                    wroteUdta = true
                }
                "free", "skip" -> {
                    // Defer to keep size constant if possible
                }
                else -> out.write(moovBytes, c.start.toInt(), c.size.toInt())
            }
        }
        if (!wroteUdta) out.write(newUdtaBytes)

        val deltaToOriginal = moovBytes.size - nonFreeSize
        if (deltaToOriginal == 0) {
            // Exact match!
        } else if (deltaToOriginal >= 8 && moovFree != null) {
            out.write(wrapBox("free", ByteArray(deltaToOriginal - 8)))
        } else if (deltaToOriginal > 0 && moovFree != null && deltaToOriginal < 8) {
            // Leave out free and shift offsets safely
        }
        val body = out.toByteArray()
        writeBeIntToArray(body, 0, body.size)
        System.arraycopy("moov".toByteArray(StandardCharsets.US_ASCII), 0, body, 4, 4)
        return body
    }

    private fun buildMetaAtom(existingMetaAtom: ByteArray?, rating: Int?, lyrics: String?, analysis: AnalysisTags?): ByteArray? {
        val ratingStr = if (rating != null && rating > 0) (rating * 20).toString() else null
        val touchesRating = rating != null
        val touchesLyrics = lyrics != null
        if (!touchesRating && !touchesLyrics && analysis == null) return existingMetaAtom

        if (existingMetaAtom == null) {
            if (ratingStr == null && lyrics == null && analysis == null) return null
            val hdlr = ByteArrayOutputStream(33).apply {
                write(ByteArray(4)) // version/flags
                write(ByteArray(4)) // pre_defined
                write("mdir".toByteArray(StandardCharsets.US_ASCII))
                write("appl".toByteArray(StandardCharsets.US_ASCII))
                write(ByteArray(8)) // reserved
                write(0) // name null
            }.toByteArray()
            val ilstOut = ByteArrayOutputStream()
            if (ratingStr != null) ilstOut.write(buildFreeformAtom("RATING", ratingStr))
            if (lyrics != null) ilstOut.write(buildLyricAtom(lyrics))
            appendAnalysisAtoms(ilstOut, analysis)
            val ilst = wrapBox("ilst", ilstOut.toByteArray())
            val metaBody = ByteArrayOutputStream().apply {
                write(ByteArray(4)) // meta version/flags
                write(wrapBox("hdlr", hdlr))
                write(ilst)
                write(wrapBox("free", ByteArray(512)))
            }.toByteArray()
            return wrapBox("meta", metaBody)
        }

        if (existingMetaAtom.size < 12) return null
        val hdrSize = if (readBeInt(existingMetaAtom, 0) == 1) 16 else 8
        if (hdrSize + 4 > existingMetaAtom.size) return null
        val metaChildren = readAtomsInBytes(existingMetaAtom, hdrSize + 4, existingMetaAtom.size)
        if (analysis != null && (metaChildren.sumOf { it.size } + hdrSize + 4 != existingMetaAtom.size.toLong() ||
                metaChildren.any { it.type == "keys" } || metaChildren.count { it.type == "ilst" } > 1)) return null
        val ilstRef = metaChildren.firstOrNull { it.type == "ilst" }
        val newIlst = if (ilstRef != null) {
            val ilstStart = ilstRef.start.toInt()
            val ilstEnd = (ilstRef.start + ilstRef.size).toInt()
            val items = readAtomsInBytes(existingMetaAtom, ilstStart + ilstRef.headerSize, ilstEnd)
            if (analysis != null && items.sumOf { it.size } + ilstRef.headerSize != ilstRef.size) return null
            val ilstOut = ByteArrayOutputStream()
            for (item in items) {
                val itemBytes = existingMetaAtom.copyOfRange(item.start.toInt(), (item.start + item.size).toInt())
                if (analysis?.bpm != null && item.type == "tmpo") continue
                if (analysis?.trackGain != null && item.type == "----" &&
                    analysis.replayGain.keys.any { isFreeformItunesAtom(itemBytes, item.headerSize, it) }) continue
                if (touchesRating && item.type == "----" && isFreeformItunesAtom(itemBytes, item.headerSize, "RATING")) {
                    continue
                }
                if (touchesLyrics && item.type == "\u00A9lyr") {
                    continue
                }
                ilstOut.write(itemBytes)
            }
            if (ratingStr != null) {
                ilstOut.write(buildFreeformAtom("RATING", ratingStr))
            }
            if (lyrics != null) {
                ilstOut.write(buildLyricAtom(lyrics))
            }
            appendAnalysisAtoms(ilstOut, analysis)
            wrapBox("ilst", ilstOut.toByteArray())
        } else {
            if (ratingStr == null && lyrics == null && analysis == null) return existingMetaAtom
            val ilstOut = ByteArrayOutputStream()
            if (ratingStr != null) ilstOut.write(buildFreeformAtom("RATING", ratingStr))
            if (lyrics != null) ilstOut.write(buildLyricAtom(lyrics))
            appendAnalysisAtoms(ilstOut, analysis)
            wrapBox("ilst", ilstOut.toByteArray())
        }

        val nonFreeMetaChildrenSize = 4 + metaChildren.sumOf {
            when (it.type) {
                "ilst" -> newIlst.size
                "free", "skip" -> 0
                else -> it.size.toInt()
            }
        } + (if (ilstRef == null) newIlst.size else 0)

        val origBodySize = existingMetaAtom.size - hdrSize
        val freeSpare = origBodySize - nonFreeMetaChildrenSize

        val out = ByteArrayOutputStream()
        // Version & flags (4 bytes)
        out.write(existingMetaAtom, hdrSize, 4)
        var wroteIlst = false
        for (c in metaChildren) {
            when (c.type) {
                "ilst" -> {
                    out.write(newIlst)
                    wroteIlst = true
                }
                "free", "skip" -> {
                    // Replace with adjusted padding
                }
                else -> out.write(existingMetaAtom, c.start.toInt(), c.size.toInt())
            }
        }
        if (!wroteIlst) out.write(newIlst)

        // If new meta fits cleanly inside original `meta` via padding, keep EXACT meta size (0 moov growth -> 0 stco rewrite)!
        if (freeSpare == 0) {
            // Exact size!
        } else if (freeSpare >= 8) {
            out.write(wrapBox("free", ByteArray(freeSpare - 8)))
        } else {
            out.write(wrapBox("free", ByteArray(512)))
        }
        return wrapBox("meta", out.toByteArray())
    }

    private fun appendAnalysisAtoms(out: ByteArrayOutputStream, tags: AnalysisTags?) {
        tags?.bpm?.let { bpm ->
            val payload = ByteBuffer.allocate(10).putInt(21).putInt(0).putShort(bpm.toShort()).array()
            out.write(wrapBox("tmpo", wrapBox("data", payload)))
        }
        tags?.replayGain?.forEach { (key, value) -> out.write(buildFreeformAtom(key, value)) }
    }

    private fun isFreeformItunesAtom(atomBytes: ByteArray, hdrSize: Int, key: String): Boolean {
        val children = readAtomsInBytes(atomBytes, hdrSize, atomBytes.size)
        var meanOk = false
        var nameOk = false
        for (c in children) {
            val payloadStart = c.start.toInt() + c.headerSize + 4 // +4 FullBox version/flags
            val payloadEnd = (c.start + c.size).toInt()
            if (payloadStart > payloadEnd) continue
            val text = String(atomBytes, payloadStart, payloadEnd - payloadStart, StandardCharsets.UTF_8)
            if (c.type == "mean" && text == "com.apple.iTunes") meanOk = true
            if (c.type == "name" && text.equals(key, ignoreCase = true)) nameOk = true
        }
        return meanOk && nameOk
    }

    private fun buildFreeformAtom(key: String, value: String): ByteArray {
        val mean = wrapFullBox("mean", "com.apple.iTunes".toByteArray(StandardCharsets.UTF_8))
        val name = wrapFullBox("name", key.toByteArray(StandardCharsets.UTF_8))
        // data box: 4 bytes (version=0, flags/type=1 UTF-8) + 4 bytes locale (0) + utf8 bytes
        val dataPayload = ByteArrayOutputStream().apply {
            write(0); write(0); write(0); write(1) // type = 1 (UTF-8)
            write(0); write(0); write(0); write(0) // locale = 0
            write(value.toByteArray(StandardCharsets.UTF_8))
        }.toByteArray()
        val data = wrapBox("data", dataPayload)
        val inner = ByteArrayOutputStream().apply {
            write(mean); write(name); write(data)
        }.toByteArray()
        return wrapBox("----", inner)
    }

    private fun buildLyricAtom(lyrics: String): ByteArray {
        // ©lyr atom: UTF-8 'data' box payload (version/flags=1, locale=0)
        val dataPayload = ByteArrayOutputStream().apply {
            write(0); write(0); write(0); write(1) // type = 1 (UTF-8)
            write(0); write(0); write(0); write(0) // locale = 0
            write(lyrics.toByteArray(StandardCharsets.UTF_8))
        }.toByteArray()
        return wrapBox("\u00A9lyr", wrapBox("data", dataPayload))
    }

    private fun shiftMp4ChunkOffsets(buf: ByteArray, start: Int, end: Int, delta: Long): ByteArray {
        if (delta == 0L) return buf
        fun walk(s: Int, e: Int) {
            for (a in readAtomsInBytes(buf, s, e)) {
                val aStart = a.start.toInt()
                val aEnd = (a.start + a.size).toInt()
                when (a.type) {
                    "trak", "mdia", "minf", "stbl", "udta", "edts" -> {
                        walk(aStart + a.headerSize, aEnd)
                    }
                    "meta" -> walk(aStart + a.headerSize + 4, aEnd)
                    "stco" -> {
                        val base = aStart + a.headerSize
                        if (base + 8 <= aEnd) {
                            val count = readBeInt(buf, base + 4)
                            var p = base + 8
                            for (i in 0 until count) {
                                if (p + 4 > aEnd) break
                                val oldOff = readBeInt(buf, p).toLong() and 0xFFFFFFFFL
                                writeBeIntToArray(buf, p, (oldOff + delta).toInt())
                                p += 4
                            }
                        }
                    }
                    "co64" -> {
                        val base = aStart + a.headerSize
                        if (base + 8 <= aEnd) {
                            val count = readBeInt(buf, base + 4)
                            var p = base + 8
                            val bb = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN)
                            for (i in 0 until count) {
                                if (p + 8 > aEnd) break
                                val oldOff = bb.getLong(p)
                                bb.putLong(p, oldOff + delta)
                                p += 8
                            }
                        }
                    }
                }
            }
        }
        walk(start, end)
        return buf
    }

    private fun readAtomsInRange(raf: RandomAccessFile, start: Long, end: Long): List<AtomRef> {
        val list = ArrayList<AtomRef>()
        var pos = start
        val hdr = ByteArray(16)
        while (pos + 8 <= end) {
            raf.seek(pos)
            raf.readFully(hdr, 0, 8)
            var size = readBeInt(hdr, 0).toLong() and 0xFFFFFFFFL
            val type = String(hdr, 4, 4, StandardCharsets.ISO_8859_1)
            var headerSize = 8
            if (size == 1L && pos + 16 <= end) {
                raf.readFully(hdr, 8, 8)
                size = ByteBuffer.wrap(hdr, 8, 8).order(ByteOrder.BIG_ENDIAN).long
                headerSize = 16
            } else if (size == 0L) {
                size = end - pos
            }
            if (size < headerSize || pos + size > end) break
            list.add(AtomRef(type, pos, size, headerSize))
            pos += size
        }
        return list
    }

    private fun readAtomsInBytes(buf: ByteArray, start: Int, end: Int): List<AtomRef> {
        val list = ArrayList<AtomRef>()
        var pos = start
        while (pos + 8 <= end) {
            var size = readBeInt(buf, pos).toLong() and 0xFFFFFFFFL
            val type = String(buf, pos + 4, 4, StandardCharsets.ISO_8859_1)
            var headerSize = 8
            if (size == 1L && pos + 16 <= end) {
                size = ByteBuffer.wrap(buf, pos + 8, 8).order(ByteOrder.BIG_ENDIAN).long
                headerSize = 16
            } else if (size == 0L) {
                size = (end - pos).toLong()
            }
            if (size < headerSize || pos + size > end) break
            list.add(AtomRef(type, pos.toLong(), size, headerSize))
            pos += size.toInt()
        }
        return list
    }

    private fun wrapBox(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        writeBeIntToArray(out, 0, out.size)
        System.arraycopy(type.toByteArray(StandardCharsets.ISO_8859_1), 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun wrapFullBox(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(12 + payload.size)
        writeBeIntToArray(out, 0, out.size)
        System.arraycopy(type.toByteArray(StandardCharsets.ISO_8859_1), 0, out, 4, 4)
        // version=0, flags=0 at 8..11
        System.arraycopy(payload, 0, out, 12, payload.size)
        return out
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun rewriteWithPrefix(file: File, skipBytes: Long, prefix: ByteArray, source: AnalysisSource?): Boolean {
        val tmpFile = File.createTempFile(".neutron-", ".tmp", file.absoluteFile.parentFile)
        try {
            FileInputStream(file).use { input ->
                skipExact(input, skipBytes)
                FileOutputStream(tmpFile).use { output ->
                    output.write(prefix)
                    copyStreamRemaining(input, output)
                    output.fd.sync()
                }
            }
            return replaceFileAtomically(tmpFile, file, source)
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
    }

    private fun replaceFileAtomically(tmpFile: File, targetFile: File, source: AnalysisSource?): Boolean {
        if (source != null) {
            source.verify(targetFile)
            java.nio.file.Files.move(tmpFile.toPath(), targetFile.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            return true
        }
        if (!tmpFile.isFile) return false
        if (tmpFile.renameTo(targetFile)) return true
        // Some Android filesystems forbid renameTo over existing file
        val backup = File(targetFile.parentFile, "${targetFile.name}.lrc_tag_bak")
        runCatching { backup.delete() }
        if (!targetFile.renameTo(backup)) {
            FileInputStream(tmpFile).use { inp ->
                FileOutputStream(targetFile).use { out ->
                    copyStreamRemaining(inp, out)
                    out.fd.sync()
                }
            }
            tmpFile.delete()
            return true
        }
        return if (tmpFile.renameTo(targetFile)) {
            backup.delete()
            true
        } else {
            backup.renameTo(targetFile)
            tmpFile.delete()
            false
        }
    }

    private fun copyStreamExact(input: FileInputStream, output: FileOutputStream, totalBytes: Long) {
        val buf = ByteArray(65536)
        var left = totalBytes
        while (left > 0L) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) throw java.io.EOFException()
            output.write(buf, 0, n)
            left -= n
        }
    }

    private fun skipExact(input: FileInputStream, bytes: Long) {
        var left = bytes
        while (left > 0L) {
            val skipped = input.skip(left)
            if (skipped <= 0L) {
                if (input.read() == -1) throw java.io.EOFException()
                left--
            } else {
                left -= skipped
            }
        }
    }

    private fun copyStreamRemaining(input: FileInputStream, output: FileOutputStream) {
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
        }
    }

    private fun writeLeInt(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun writeBeInt(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeBeIntToRaf(raf: RandomAccessFile, v: Int) {
        raf.write((v ushr 24) and 0xFF)
        raf.write((v ushr 16) and 0xFF)
        raf.write((v ushr 8) and 0xFF)
        raf.write(v and 0xFF)
    }

    private fun writeBeIntToArray(arr: ByteArray, off: Int, v: Int) {
        arr[off] = ((v ushr 24) and 0xFF).toByte()
        arr[off + 1] = ((v ushr 16) and 0xFF).toByte()
        arr[off + 2] = ((v ushr 8) and 0xFF).toByte()
        arr[off + 3] = (v and 0xFF).toByte()
    }

    private fun writeSynchsafeInt(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 21) and 0x7F)
        out.write((v ushr 14) and 0x7F)
        out.write((v ushr 7) and 0x7F)
        out.write(v and 0x7F)
    }

    private fun readBeInt(arr: ByteArray, off: Int): Int {
        return ((arr[off].toInt() and 0xFF) shl 24) or
            ((arr[off + 1].toInt() and 0xFF) shl 16) or
            ((arr[off + 2].toInt() and 0xFF) shl 8) or
            (arr[off + 3].toInt() and 0xFF)
    }

    private fun readSynchsafeInt(arr: ByteArray, off: Int): Int {
        return ((arr[off].toInt() and 0x7F) shl 21) or
            ((arr[off + 1].toInt() and 0x7F) shl 14) or
            ((arr[off + 2].toInt() and 0x7F) shl 7) or
            (arr[off + 3].toInt() and 0x7F)
    }
}
