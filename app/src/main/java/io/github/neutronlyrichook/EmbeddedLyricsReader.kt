package io.github.neutronlyrichook

import de.robv.android.xposed.XposedBridge
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

internal object EmbeddedLyricsReader {
    private const val TAG = "NeutronLyricHook"

    internal fun readEmbeddedLyrics(file: File): String? = extractEmbeddedLyrics(file)

    internal fun readEmbeddedComment(file: File): String? {
        if (!file.isFile) return null
        return try {
            when (file.extension.lowercase()) {
                "m4a", "mp4", "alac", "aac", "m4b" -> readMp4Comment(file)
                "flac" -> readFlacComment(file)
                "mp3" -> readId3v2Comment(file)
                "ogg", "oga", "opus", "wav", "dsf" -> readHeaderViaParser(file)
                else -> readHeaderViaParser(file)
            }?.trim('\u0000', ' ', '\r', '\n', '\t', '\ufeff')
                ?.takeIf(Pan115MetadataParser::isMeaningfulComment)
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractEmbeddedLyrics(file: File): String? {
        return try {
            when (file.extension.lowercase()) {
                "m4a", "mp4", "alac", "aac" -> readMp4Lyrics(file)
                "flac" -> readFlacLyrics(file)
                "mp3" -> readId3v2Lyrics(file)
                else -> null
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Embedded lyrics read failed for ${file.name}: ${t.message}")
            null
        }
    }

    private fun readMp4Lyrics(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val moov = findMp4Atom(raf, 0L, len, "moov") ?: return null
            val udta = findMp4Atom(raf, moov.contentStart, moov.end, "udta") ?: return null
            val meta = findMp4Atom(raf, udta.contentStart, udta.end, "meta") ?: return null
            // 'meta' is a fullbox: 4 bytes version+flags before children
            val ilst = findMp4Atom(raf, meta.contentStart + 4, meta.end, "ilst") ?: return null
            val lyr = findMp4Atom(raf, ilst.contentStart, ilst.end, "\u00A9lyr") ?: return null
            val data = findMp4Atom(raf, lyr.contentStart, lyr.end, "data") ?: return null
            // 'data' atom has 8-byte header (type/flags + locale) before UTF-8 payload
            val payloadStart = data.contentStart + 8
            val payloadLen = (data.end - payloadStart).toInt()
            if (payloadLen <= 0 || payloadLen > 1024 * 1024) return null
            val buf = ByteArray(payloadLen)
            raf.seek(payloadStart)
            raf.readFully(buf)
            return String(buf, StandardCharsets.UTF_8)
        }
    }

    private data class Mp4Atom(val contentStart: Long, val end: Long)

    private fun findMp4Atom(raf: RandomAccessFile, start: Long, end: Long, target: String): Mp4Atom? {
        var pos = start
        val hdr = ByteArray(8)
        while (pos + 8 <= end) {
            raf.seek(pos)
            if (raf.read(hdr) != 8) break
            val bb = ByteBuffer.wrap(hdr)
            var size = bb.int.toLong() and 0xFFFFFFFFL
            val type = String(hdr, 4, 4, StandardCharsets.ISO_8859_1)
            var headerSize = 8L
            if (size == 1L) {
                if (pos + 16 > end) break
                val ext = ByteArray(8)
                raf.readFully(ext)
                size = ByteBuffer.wrap(ext).long
                headerSize = 16L
            } else if (size == 0L) {
                size = end - pos
            }
            if (size < headerSize || pos + size > end) break
            if (type == target) {
                return Mp4Atom(pos + headerSize, pos + size)
            }
            pos += size
        }
        return null
    }

    private fun readFlacLyrics(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4)
            if (raf.read(magic) != 4 || String(magic, StandardCharsets.US_ASCII) != "fLaC") return null
            var isLast = false
            val hdr = ByteArray(4)
            while (!isLast) {
                if (raf.read(hdr) != 4) break
                val first = hdr[0].toInt() and 0xFF
                isLast = (first and 0x80) != 0
                val blockType = first and 0x7F
                val blockSize = ((hdr[1].toInt() and 0xFF) shl 16) or
                    ((hdr[2].toInt() and 0xFF) shl 8) or
                    (hdr[3].toInt() and 0xFF)
                if (blockType == 4 && blockSize in 8..(2 * 1024 * 1024)) {
                    val data = ByteArray(blockSize)
                    raf.readFully(data)
                    return parseVorbisCommentLyrics(data)
                } else {
                    raf.seek(raf.filePointer + blockSize)
                }
            }
        }
        return null
    }

    private fun parseVorbisCommentLyrics(data: ByteArray): String? {
        var idx = 0
        fun readLEInt(): Int {
            if (idx + 4 > data.size) return -1
            val v = (data[idx].toInt() and 0xFF) or
                ((data[idx + 1].toInt() and 0xFF) shl 8) or
                ((data[idx + 2].toInt() and 0xFF) shl 16) or
                ((data[idx + 3].toInt() and 0xFF) shl 24)
            idx += 4
            return v
        }
        val vendorLen = readLEInt()
        if (vendorLen < 0 || idx + vendorLen > data.size) return null
        idx += vendorLen
        val count = readLEInt()
        if (count < 0) return null
        var unsynced: String? = null
        for (i in 0 until count) {
            val len = readLEInt()
            if (len < 0 || idx + len > data.size) break
            val comment = String(data, idx, len, StandardCharsets.UTF_8)
            idx += len
            val eq = comment.indexOf('=')
            if (eq > 0) {
                val key = comment.substring(0, eq).uppercase()
                val value = comment.substring(eq + 1)
                if (key == "LYRICS" || key == "SYNCEDLYRICS") return value
                if (key == "UNSYNCEDLYRICS" && unsynced == null) unsynced = value
            }
        }
        return unsynced
    }

    private fun readId3v2Lyrics(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            val hdr = ByteArray(10)
            if (raf.read(hdr) != 10) return null
            if (hdr[0] != 'I'.code.toByte() || hdr[1] != 'D'.code.toByte() || hdr[2] != '3'.code.toByte()) {
                return null
            }
            val majorVersion = hdr[3].toInt() and 0xFF
            val tagSize = ((hdr[6].toInt() and 0x7F) shl 21) or
                ((hdr[7].toInt() and 0x7F) shl 14) or
                ((hdr[8].toInt() and 0x7F) shl 7) or
                (hdr[9].toInt() and 0x7F)
            if (tagSize <= 0 || tagSize > 16 * 1024 * 1024) return null
            val tagBytes = ByteArray(tagSize)
            raf.readFully(tagBytes)

            var pos = 0
            while (pos + 10 <= tagBytes.size) {
                val frameId = String(tagBytes, pos, 4, StandardCharsets.ISO_8859_1)
                if (frameId[0] == '\u0000') break
                val frameSize = if (majorVersion >= 4) {
                    ((tagBytes[pos + 4].toInt() and 0x7F) shl 21) or
                        ((tagBytes[pos + 5].toInt() and 0x7F) shl 14) or
                        ((tagBytes[pos + 6].toInt() and 0x7F) shl 7) or
                        (tagBytes[pos + 7].toInt() and 0x7F)
                } else {
                    ((tagBytes[pos + 4].toInt() and 0xFF) shl 24) or
                        ((tagBytes[pos + 5].toInt() and 0xFF) shl 16) or
                        ((tagBytes[pos + 6].toInt() and 0xFF) shl 8) or
                        (tagBytes[pos + 7].toInt() and 0xFF)
                }
                pos += 10
                if (frameSize <= 0 || pos + frameSize > tagBytes.size) break
                if (frameId == "USLT") {
                    return decodeId3Uslt(tagBytes, pos, frameSize)
                }
                pos += frameSize
            }
        }
        return null
    }

    private fun decodeId3Uslt(data: ByteArray, offset: Int, length: Int): String? {
        if (length < 5) return null
        val encoding = data[offset].toInt() and 0xFF
        // Skip encoding(1) + language(3) + content descriptor (null-terminated)
        val charset = when (encoding) {
            1 -> StandardCharsets.UTF_16
            2 -> StandardCharsets.UTF_16BE
            3 -> StandardCharsets.UTF_8
            else -> StandardCharsets.ISO_8859_1
        }
        var p = offset + 4
        val end = offset + length
        if (encoding == 1 || encoding == 2) {
            while (p + 1 < end) {
                if (data[p] == 0.toByte() && data[p + 1] == 0.toByte()) {
                    p += 2
                    break
                }
                p += 2
            }
        } else {
            while (p < end) {
                if (data[p] == 0.toByte()) {
                    p++
                    break
                }
                p++
            }
        }
        if (p >= end) return null
        return String(data, p, end - p, charset)
    }

    private fun readMp4Comment(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val moov = findMp4Atom(raf, 0L, len, "moov") ?: return null
            val udta = findMp4Atom(raf, moov.contentStart, moov.end, "udta") ?: return null
            val meta = findMp4Atom(raf, udta.contentStart, udta.end, "meta") ?: return null
            val ilst = findMp4Atom(raf, meta.contentStart + 4, meta.end, "ilst")
                ?: findMp4Atom(raf, meta.contentStart, meta.end, "ilst")
                ?: return null
            for (tag in arrayOf("\u00A9cmt", "desc", "ldes")) {
                val atom = findMp4Atom(raf, ilst.contentStart, ilst.end, tag) ?: continue
                val data = findMp4Atom(raf, atom.contentStart, atom.end, "data") ?: continue
                val payloadStart = data.contentStart + 8
                val payloadLen = (data.end - payloadStart).toInt()
                if (payloadLen <= 0 || payloadLen > 512 * 1024) continue
                raf.seek(data.contentStart)
                val typeBuf = ByteArray(4)
                if (raf.read(typeBuf) != 4) continue
                val dataType = ((typeBuf[1].toInt() and 0xFF) shl 16) or
                    ((typeBuf[2].toInt() and 0xFF) shl 8) or
                    (typeBuf[3].toInt() and 0xFF)
                val charset = when (dataType) {
                    0, 1 -> StandardCharsets.UTF_8
                    2 -> StandardCharsets.UTF_16BE
                    else -> continue
                }
                val buf = ByteArray(payloadLen)
                raf.seek(payloadStart)
                raf.readFully(buf)
                val text = String(buf, charset).trim('\u0000', ' ', '\r', '\n', '\t', '\ufeff')
                if (Pan115MetadataParser.isMeaningfulComment(text)) return text
            }
        }
        return null
    }

    private fun readFlacComment(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4)
            if (raf.read(magic) != 4 || String(magic, StandardCharsets.US_ASCII) != "fLaC") return null
            var isLast = false
            val hdr = ByteArray(4)
            while (!isLast) {
                if (raf.read(hdr) != 4) break
                val first = hdr[0].toInt() and 0xFF
                isLast = (first and 0x80) != 0
                val blockType = first and 0x7F
                val blockSize = ((hdr[1].toInt() and 0xFF) shl 16) or
                    ((hdr[2].toInt() and 0xFF) shl 8) or
                    (hdr[3].toInt() and 0xFF)
                if (blockType == 4 && blockSize in 8..(2 * 1024 * 1024)) {
                    val data = ByteArray(blockSize)
                    raf.readFully(data)
                    return parseVorbisCommentField(data)
                } else {
                    raf.seek(raf.filePointer + blockSize)
                }
            }
        }
        return null
    }

    private fun parseVorbisCommentField(data: ByteArray): String? {
        var idx = 0
        fun readLEInt(): Int {
            if (idx + 4 > data.size) return -1
            val v = (data[idx].toInt() and 0xFF) or
                ((data[idx + 1].toInt() and 0xFF) shl 8) or
                ((data[idx + 2].toInt() and 0xFF) shl 16) or
                ((data[idx + 3].toInt() and 0xFF) shl 24)
            idx += 4
            return v
        }
        val vendorLen = readLEInt()
        if (vendorLen < 0 || idx + vendorLen > data.size) return null
        idx += vendorLen
        val count = readLEInt()
        if (count < 0) return null
        var fallbackDesc: String? = null
        for (i in 0 until count) {
            val len = readLEInt()
            if (len < 0 || idx + len > data.size) break
            val entry = String(data, idx, len, StandardCharsets.UTF_8)
            idx += len
            val eq = entry.indexOf('=')
            if (eq > 0) {
                val key = entry.substring(0, eq).uppercase()
                val value = entry.substring(eq + 1).trim('\u0000', ' ', '\r', '\n', '\t', '\ufeff')
                if (!Pan115MetadataParser.isMeaningfulComment(value)) continue
                if (key == "COMMENT") return value
                if (key == "DESCRIPTION" && fallbackDesc == null) fallbackDesc = value
            }
        }
        return fallbackDesc
    }

    private fun readId3v2Comment(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            val hdr = ByteArray(10)
            if (raf.read(hdr) != 10) return null
            if (hdr[0] != 'I'.code.toByte() || hdr[1] != 'D'.code.toByte() || hdr[2] != '3'.code.toByte()) {
                return null
            }
            val majorVersion = hdr[3].toInt() and 0xFF
            val flags = hdr[5].toInt() and 0xFF
            val tagSize = ((hdr[6].toInt() and 0x7F) shl 21) or
                ((hdr[7].toInt() and 0x7F) shl 14) or
                ((hdr[8].toInt() and 0x7F) shl 7) or
                (hdr[9].toInt() and 0x7F)
            if (tagSize <= 0 || tagSize > 16 * 1024 * 1024) return null
            val tagBytes = ByteArray(tagSize)
            raf.readFully(tagBytes)

            var pos = 0
            if ((flags and 0x40) != 0 && tagBytes.size >= 4) {
                val extSize = if (majorVersion >= 4) {
                    ((tagBytes[0].toInt() and 0x7F) shl 21) or
                        ((tagBytes[1].toInt() and 0x7F) shl 14) or
                        ((tagBytes[2].toInt() and 0x7F) shl 7) or
                        (tagBytes[3].toInt() and 0x7F)
                } else {
                    4 + (((tagBytes[0].toInt() and 0xFF) shl 24) or
                        ((tagBytes[1].toInt() and 0xFF) shl 16) or
                        ((tagBytes[2].toInt() and 0xFF) shl 8) or
                        (tagBytes[3].toInt() and 0xFF))
                }
                if (extSize in 4..tagBytes.size) pos = extSize
            }

            var bestComment: String? = null
            var bestIsDefaultDesc = false
            while (pos + 10 <= tagBytes.size) {
                val frameId = String(tagBytes, pos, 4, StandardCharsets.ISO_8859_1)
                if (frameId[0] == '\u0000') break
                val frameSize = if (majorVersion >= 4) {
                    ((tagBytes[pos + 4].toInt() and 0x7F) shl 21) or
                        ((tagBytes[pos + 5].toInt() and 0x7F) shl 14) or
                        ((tagBytes[pos + 6].toInt() and 0x7F) shl 7) or
                        (tagBytes[pos + 7].toInt() and 0x7F)
                } else {
                    ((tagBytes[pos + 4].toInt() and 0xFF) shl 24) or
                        ((tagBytes[pos + 5].toInt() and 0xFF) shl 16) or
                        ((tagBytes[pos + 6].toInt() and 0xFF) shl 8) or
                        (tagBytes[pos + 7].toInt() and 0xFF)
                }
                pos += 10
                if (frameSize <= 0 || pos + frameSize > tagBytes.size) break
                if (frameId == "COMM") {
                    val decoded = decodeId3Comm(tagBytes, pos, frameSize)
                    if (decoded != null) {
                        val (desc, body) = decoded
                        if (!desc.startsWith("iTun", ignoreCase = true) &&
                            Pan115MetadataParser.isMeaningfulComment(body)
                        ) {
                            val isDefault = desc.isEmpty()
                            if (bestComment == null || (isDefault && !bestIsDefaultDesc) ||
                                (isDefault == bestIsDefaultDesc && body.length > bestComment.length)
                            ) {
                                bestComment = body
                                bestIsDefaultDesc = isDefault
                            }
                        }
                    }
                }
                pos += frameSize
            }
            return bestComment
        }
    }

    private fun decodeId3Comm(data: ByteArray, offset: Int, length: Int): Pair<String, String>? {
        if (length < 5) return null
        val encoding = data[offset].toInt() and 0xFF
        val charset = when (encoding) {
            1 -> StandardCharsets.UTF_16
            2 -> StandardCharsets.UTF_16BE
            3 -> StandardCharsets.UTF_8
            else -> StandardCharsets.ISO_8859_1
        }
        val descStart = offset + 4
        var p = descStart
        val end = offset + length
        var descEnd = end
        if (encoding == 1 || encoding == 2) {
            while (p + 1 < end) {
                if (data[p] == 0.toByte() && data[p + 1] == 0.toByte()) {
                    descEnd = p
                    p += 2
                    break
                }
                p += 2
            }
        } else {
            while (p < end) {
                if (data[p] == 0.toByte()) {
                    descEnd = p
                    p++
                    break
                }
                p++
            }
        }
        if (p >= end) return null
        val desc = String(data, descStart, (descEnd - descStart).coerceAtLeast(0), charset)
            .trim('\u0000', ' ', '\ufeff')
        val body = String(data, p, end - p, charset)
            .trim('\u0000', ' ', '\r', '\n', '\t', '\ufeff')
        return if (body.isNotEmpty()) desc to body else null
    }

    private fun readHeaderViaParser(file: File): String? {
        val len = file.length()
        if (len <= 0L) return null
        val headSize = minOf(len, 256L * 1024L).toInt()
        val head = ByteArray(headSize)
        var tail: ByteArray? = null
        RandomAccessFile(file, "r").use { raf ->
            raf.readFully(head)
            if (len > headSize) {
                val tailSize = minOf(len - headSize, 128L * 1024L).toInt()
                val buf = ByteArray(tailSize)
                raf.seek(len - tailSize)
                raf.readFully(buf)
                tail = buf
            }
        }
        return Pan115MetadataParser.parse(head, file.name, len, tail).comment
    }
}
