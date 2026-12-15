package io.github.neutronlyrichook

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.LruCache
import java.io.File
import java.io.RandomAccessFile

internal object QueueCoverRepository {
    // Keep the old 192-entry ceiling and bound the cost of large or non-square thumbnails.
    private const val CACHE_BYTES = 24 * 1024 * 1024
    private const val MAX_HEADER_SCAN_BYTES = 8 * 1024 * 1024
    private const val MAX_EMBEDDED_COVER_BYTES = 6 * 1024 * 1024

    private val coverCache = object : LruCache<Long, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap): Int =
            value.allocationByteCount.coerceAtLeast(CACHE_BYTES / 192)
    }
    private val folderCoverCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            value.allocationByteCount.coerceAtLeast(64 * 1024)
    }
    private val noCoverCache = LruCache<Long, Boolean>(2048)

    internal sealed class FastEmbeddedResult {
        class Found(val bytes: ByteArray) : FastEmbeddedResult()
        object DefinitelyNone : FastEmbeddedResult()
        object Unknown : FastEmbeddedResult()
    }

    fun isKnownMissing(guid: Long): Boolean = guid != 0L && noCoverCache.get(guid) == true

    fun invalidatePan115(guid: Long) {
        coverCache.remove(guid)
        noCoverCache.remove(guid)
    }

    fun getCachedCoverThumbnail(guid: Long): Bitmap? {
        if (guid == 0L) return null
        return coverCache.get(guid)
    }

    fun loadCoverThumbnail(item: QueueTrackItem, targetPx: Int): Bitmap? {
        if (item.guid != 0L) {
            coverCache.get(item.guid)?.let { if (!it.isRecycled) return it }
            if (isKnownMissing(item.guid)) return null
        }
        val side = targetPx.coerceIn(64, 240)
        var bmp: Bitmap? = null

        val fPath = item.filePath
        val remote = isRemoteTrackPath(fPath)
        if (remote) {
            bmp = Pan115Runtime.getCachedCoverFile(item.guid)?.let { decodeSampledFile(it.absolutePath, side) }
        } else if (!fPath.isNullOrBlank()) {
            val audioFile = File(fPath)
            if (audioFile.isFile) {
                when (val fast = extractEmbeddedArtworkFast(audioFile)) {
                    is FastEmbeddedResult.Found -> {
                        bmp = decodeSampledBytes(fast.bytes, side)
                    }
                    FastEmbeddedResult.DefinitelyNone -> {
                        // Fast header scan confirmed no embedded artwork; skip MediaMetadataRetriever IPC.
                    }
                    FastEmbeddedResult.Unknown -> {
                        val retriever = MediaMetadataRetriever()
                        try {
                            retriever.setDataSource(fPath)
                            val embedded = retriever.embeddedPicture
                            if (embedded != null && embedded.isNotEmpty()) {
                                bmp = decodeSampledBytes(embedded, side)
                            }
                        } catch (_: Throwable) {
                        } finally {
                            runCatching { retriever.release() }
                        }
                    }
                }
            }
        }

        if (bmp == null) {
            val cPath = item.coverPath
            if (!cPath.isNullOrBlank() && !isRemoteTrackPath(cPath)) {
                val cachedFolder = folderCoverCache.get(cPath)?.takeIf { !it.isRecycled }
                if (cachedFolder != null) {
                    bmp = cachedFolder
                } else if (File(cPath).isFile) {
                    bmp = decodeSampledFile(cPath, side)?.also { decoded ->
                        if (decoded.allocationByteCount <= 2 * 1024 * 1024) {
                            folderCoverCache.put(cPath, decoded)
                        }
                    }
                }
            }
        }

        if (item.guid != 0L) {
            if (bmp != null) {
                if (bmp.allocationByteCount <= CACHE_BYTES) coverCache.put(item.guid, bmp)
            } else if (!remote) {
                noCoverCache.put(item.guid, true)
            }
        }
        return bmp
    }

    /**
     * In-process FLAC PICTURE and MP3 ID3v2.3/v2.4 APIC parser.
     * Avoids expensive MediaMetadataRetriever Binder IPCs on every track during scrolling.
     */
    internal fun extractEmbeddedArtworkFast(file: File): FastEmbeddedResult {
        val ext = file.extension.lowercase()
        if (ext != "flac" && ext != "mp3") return FastEmbeddedResult.Unknown
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                if (len < 16L) return FastEmbeddedResult.DefinitelyNone
                if (ext == "flac") readFlacPicture(raf, len) else readId3v2Picture(raf, len)
            }
        }.getOrDefault(FastEmbeddedResult.Unknown)
    }

    private fun readFlacPicture(raf: RandomAccessFile, fileLen: Long): FastEmbeddedResult {
        val magic = ByteArray(4)
        raf.readFully(magic)
        if (magic[0] != 'f'.code.toByte() || magic[1] != 'L'.code.toByte() ||
            magic[2] != 'a'.code.toByte() || magic[3] != 'C'.code.toByte()
        ) {
            return FastEmbeddedResult.Unknown
        }
        val hdr = ByteArray(4)
        var blocks = 0
        while (blocks++ < 64 && raf.filePointer + 4L <= fileLen && raf.filePointer < MAX_HEADER_SCAN_BYTES) {
            raf.readFully(hdr)
            val isLast = (hdr[0].toInt() and 0x80) != 0
            val type = hdr[0].toInt() and 0x7F
            val blockLen = ((hdr[1].toInt() and 0xFF) shl 16) or
                ((hdr[2].toInt() and 0xFF) shl 8) or
                (hdr[3].toInt() and 0xFF)
            val blockStart = raf.filePointer
            val blockEnd = blockStart + blockLen.toLong()
            if (blockLen < 0 || blockEnd > fileLen) return FastEmbeddedResult.Unknown
            if (type == 6 && blockLen >= 32) {
                raf.skipBytes(4) // picture type
                val mimeLen = raf.readInt()
                if (mimeLen < 0 || raf.filePointer + mimeLen > blockEnd) return FastEmbeddedResult.Unknown
                raf.skipBytes(mimeLen)
                val descLen = raf.readInt()
                if (descLen < 0 || raf.filePointer + descLen + 20 > blockEnd) return FastEmbeddedResult.Unknown
                raf.skipBytes(descLen + 16) // desc + width/height/depth/colors
                val picLen = raf.readInt()
                if (picLen in 16..MAX_EMBEDDED_COVER_BYTES && raf.filePointer + picLen <= blockEnd) {
                    val bytes = ByteArray(picLen)
                    raf.readFully(bytes)
                    return FastEmbeddedResult.Found(bytes)
                }
            }
            if (isLast) return FastEmbeddedResult.DefinitelyNone
            raf.seek(blockEnd)
        }
        return FastEmbeddedResult.Unknown
    }

    private fun readId3v2Picture(raf: RandomAccessFile, fileLen: Long): FastEmbeddedResult {
        val hdr = ByteArray(10)
        raf.readFully(hdr)
        if (hdr[0] != 'I'.code.toByte() || hdr[1] != 'D'.code.toByte() || hdr[2] != '3'.code.toByte()) {
            // Raw MPEG sync frame without ID3v2 tag has no embedded artwork.
            return if ((hdr[0].toInt() and 0xFF) == 0xFF && (hdr[1].toInt() and 0xE0) == 0xE0) {
                FastEmbeddedResult.DefinitelyNone
            } else {
                FastEmbeddedResult.Unknown
            }
        }
        val major = hdr[3].toInt() and 0xFF
        val flags = hdr[5].toInt() and 0xFF
        if ((major != 3 && major != 4) || (flags and 0xC0) != 0) {
            return FastEmbeddedResult.Unknown
        }
        val tagSize = ((hdr[6].toInt() and 0x7F) shl 21) or
            ((hdr[7].toInt() and 0x7F) shl 14) or
            ((hdr[8].toInt() and 0x7F) shl 7) or
            (hdr[9].toInt() and 0x7F)
        val tagEnd = (10L + tagSize.toLong()).coerceAtMost(fileLen)
        if (tagSize > MAX_HEADER_SCAN_BYTES) return FastEmbeddedResult.Unknown

        val fhdr = ByteArray(10)
        var frames = 0
        while (frames++ < 256 && raf.filePointer + 10L <= tagEnd) {
            raf.readFully(fhdr)
            if (fhdr[0].toInt() == 0) return FastEmbeddedResult.DefinitelyNone
            val frameSize = if (major == 4) {
                ((fhdr[4].toInt() and 0x7F) shl 21) or
                    ((fhdr[5].toInt() and 0x7F) shl 14) or
                    ((fhdr[6].toInt() and 0x7F) shl 7) or
                    (fhdr[7].toInt() and 0x7F)
            } else {
                ((fhdr[4].toInt() and 0xFF) shl 24) or
                    ((fhdr[5].toInt() and 0xFF) shl 16) or
                    ((fhdr[6].toInt() and 0xFF) shl 8) or
                    (fhdr[7].toInt() and 0xFF)
            }
            val frameStart = raf.filePointer
            val frameEnd = frameStart + frameSize.toLong()
            if (frameSize <= 0 || frameEnd > tagEnd) return FastEmbeddedResult.Unknown

            if (fhdr[0] == 'A'.code.toByte() && fhdr[1] == 'P'.code.toByte() &&
                fhdr[2] == 'I'.code.toByte() && fhdr[3] == 'C'.code.toByte()
            ) {
                val formatFlags = fhdr[9].toInt() and 0xFF
                if ((formatFlags and 0x0F) != 0 || frameSize > MAX_EMBEDDED_COVER_BYTES) {
                    return FastEmbeddedResult.Unknown
                }
                val payload = ByteArray(frameSize)
                raf.readFully(payload)
                val picBytes = parseApicPayload(payload)
                if (picBytes != null) return FastEmbeddedResult.Found(picBytes)
                return FastEmbeddedResult.Unknown
            }
            raf.seek(frameEnd)
        }
        return FastEmbeddedResult.DefinitelyNone
    }

    private fun parseApicPayload(payload: ByteArray): ByteArray? {
        if (payload.size < 16) return null
        val encoding = payload[0].toInt() and 0xFF
        var pos = 1
        while (pos < payload.size && payload[pos].toInt() != 0) pos++
        pos += 2 // skip NUL terminator + picture type byte
        if (pos >= payload.size) return null
        if (encoding == 1 || encoding == 2) {
            // UTF-16 double-NUL terminated description
            while (pos + 1 < payload.size) {
                if (payload[pos].toInt() == 0 && payload[pos + 1].toInt() == 0) {
                    pos += 2
                    break
                }
                pos += 2
            }
        } else {
            while (pos < payload.size && payload[pos].toInt() != 0) pos++
            pos += 1
        }
        if (pos >= payload.size || payload.size - pos < 16) return null
        return payload.copyOfRange(pos, payload.size)
    }

    private fun decodeSampledBytes(bytes: ByteArray, reqSide: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, reqSide)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    internal fun decodeSampledFile(path: String, reqSide: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, reqSide)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun computeInSampleSize(w: Int, h: Int, req: Int): Int {
        var sample = 1
        while ((w / (sample * 2)) >= req && (h / (sample * 2)) >= req) {
            sample *= 2
        }
        return sample
    }
}
