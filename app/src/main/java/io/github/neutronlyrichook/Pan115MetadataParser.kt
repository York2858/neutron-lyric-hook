package io.github.neutronlyrichook

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.Base64
import java.util.Locale

internal data class Pan115Metadata(
    val title: String = "", val artist: String = "", val album: String = "", val albumArtist: String = "",
    val composer: String = "", val genre: String = "", val year: Int = 0, val disc: Int = 0, val track: Int = 0,
    val durationMs: Long = 0, val codec: String = "", val channels: Int = 0, val bits: Int = 0, val sampleRate: Int = 0
) {
    val formatUid: String get() = if (codec.isBlank()) "" else "FMT<$codec>"
    val format: String get() = "0 $channels $bits $sampleRate 3"

    fun withTags(tags: Pan115Metadata) = Pan115Metadata(
        tags.title.ifBlank { title }, tags.artist.ifBlank { artist }, tags.album.ifBlank { album },
        tags.albumArtist.ifBlank { albumArtist }, tags.composer.ifBlank { composer }, tags.genre.ifBlank { genre },
        tags.year.takeIf { it > 0 } ?: year, tags.disc.takeIf { it > 0 } ?: disc, tags.track.takeIf { it > 0 } ?: track,
        tags.durationMs.takeIf { it > 0 } ?: durationMs, tags.codec.ifBlank { codec },
        tags.channels.takeIf { it > 0 } ?: channels, tags.bits.takeIf { it > 0 } ?: bits,
        tags.sampleRate.takeIf { it > 0 } ?: sampleRate
    )
}

internal class Pan115ParsedMetadata(
    val tags: Pan115Metadata = Pan115Metadata(),
    val cover: ByteArray? = null,
    val lyrics: String? = null,
    val comment: String? = null
)

internal object Pan115MetadataParser {
    private val discName = Regex("(?i)^(?:CD|DISC|DISK|碟|盘)[ _.-]*(\\d{1,2})$")
    private val trackTitle = Regex("^(\\d{1,3})[ ._-]+(.+)$")
    private val discTrackTitle = Regex("^(\\d{1,2})-(\\d{1,3})[ ._-]+(.+)$")
    private val yearFirst = Regex("^(?:\\[|\\(|（)?(\\d{4})(?:\\]|\\)|）)?[ ._-]+(.+)$")
    private val yearLast = Regex("^(.+?)[ _]*(?:\\[|\\(|（)(\\d{4})(?:\\]|\\)|）)$")
    private val yearAnywhere = Regex("(?:19|20)\\d{2}")

    fun guess(name: String, relativeDirectories: List<String>): Pan115Metadata {
        val info = relativeDirectories.toMutableList()
        val disc = info.lastOrNull()?.let { discName.matchEntire(it.trim()) }?.groupValues?.get(1)?.toInt()
        if (disc != null) info.removeAt(info.lastIndex)
        var album = info.lastOrNull().orEmpty()
        var artist = info.getOrNull(info.lastIndex - 1).orEmpty()
        var year = 0
        yearFirst.matchEntire(album)?.let { match ->
            val value = match.groupValues[1].toInt()
            if (value in 1900..2099) {
                year = value
                album = match.groupValues[2].trim()
            }
        }
        yearLast.matchEntire(album)?.let { match ->
            val value = match.groupValues[2].toInt()
            if (value in 1900..2099) {
                year = value
                album = match.groupValues[1].trim()
            }
        }
        if (artist.isBlank() && " - " in album) {
            artist = album.substringBefore(" - ").trim()
            album = album.substringAfter(" - ").trim()
        }
        var title = name.substringBeforeLast('.').trim()
        var track = 0
        var trackDisc = 0
        val pair = discTrackTitle.matchEntire(title)
        if (pair != null) {
            trackDisc = pair.groupValues[1].toInt()
            track = pair.groupValues[2].toInt()
            title = pair.groupValues[3].trim()
        } else {
            trackTitle.matchEntire(title)?.let {
                track = it.groupValues[1].toInt()
                title = it.groupValues[2].trim()
            }
        }
        if (" - " in title) {
            val tagArtist = title.substringBefore(" - ").trim()
            if (artist.isBlank() || artist.equals(tagArtist, ignoreCase = true)) {
                artist = tagArtist
                title = title.substringAfter(" - ").trim()
            }
        }
        return Pan115Metadata(title.ifBlank { name }, artist, album, artist, year = year,
            disc = disc ?: trackDisc, track = track, codec = codecForName(name))
    }

    fun codecForName(name: String) = when (val ext = pan115Extension(name)) {
        "m4a", "m4b" -> "aac"
        "oga" -> "vorbis"
        "ogg" -> "vorbis"
        "aif" -> "aiff"
        "dsf", "dff" -> "dsd"
        else -> ext
    }

    fun parse(bytes: ByteArray, name: String, size: Long, tail: ByteArray? = null): Pan115ParsedMetadata {
        val result = Tags()
        val input = Data(bytes)
        val start = readId3(input, result, size)
        when {
            input.type(start, 4) == "fLaC" -> flac(input, start, result)
            input.type(start, 4) == "OggS" -> ogg(input, result, tail)
            input.type(start, 4) == "RIFF" && input.type(start + 8, 4) == "WAVE" -> wav(input, start, result)
            input.type(start, 4) == "DSD " -> dsf(input, start, result)
            pan115Extension(name) in setOf("m4a", "m4b", "alac") -> {
                val moov = boxes(input, start, input.size).firstOrNull { it.type == "moov" }
                if (moov != null) mp4(input, moov, result)
                if (moov == null && tail != null) {
                    val end = Data(tail)
                    val direct = boxes(end, 0, end.size).firstOrNull { it.type == "moov" }
                    if (direct != null) {
                        mp4(end, direct, result)
                    } else {
                        for (i in 4 until end.size - 4) {
                            if (end.u(i) != 'm'.code || end.type(i, 4) != "moov") continue
                            val atom = boxes(end, i - 4, end.size).firstOrNull() ?: continue
                            if (atom.type != "moov") continue
                            mp4(end, atom, result)
                            break
                        }
                    }
                }
            }
        }
        return result.result()
    }

    private class Tags {
        val strings = HashMap<String, String>()
        var duration = 0L
        var codec = ""
        var channels = 0
        var bits = 0
        var rate = 0
        var cover: ByteArray? = null
        fun put(key: String, text: String) {
            val value = text.trim('\u0000', ' ', '\r', '\n', '\t', '\ufeff')
            if (value.isNotEmpty()) strings[key] = value
        }
        fun result(): Pan115ParsedMetadata {
            fun text(key: String) = strings[key].orEmpty()
            fun number(key: String) = text(key).substringBefore('/').trim().toIntOrNull() ?: 0
            val comment = listOf("COMMENT", "DESCRIPTION", "LONGDESCRIPTION")
                .firstNotNullOfOrNull { strings[it]?.takeIf(::isMeaningfulComment) }
            return Pan115ParsedMetadata(
                Pan115Metadata(
                    text("TITLE"), text("ARTIST"), text("ALBUM"), text("ALBUMARTIST").ifBlank { text("ALBUM ARTIST") },
                    text("COMPOSER"), text("GENRE"),
                    yearAnywhere.find(text("DATE").ifBlank { text("YEAR") })?.value?.toInt() ?: 0,
                    number("DISCNUMBER"), number("TRACKNUMBER"), duration, codec, channels, bits, rate
                ),
                cover,
                listOf("LYRICS", "SYNCEDLYRICS", "UNSYNCEDLYRICS").firstNotNullOfOrNull(strings::get),
                comment
            )
        }
    }

    private class Data(val bytes: ByteArray) {
        val size get() = bytes.size
        fun has(start: Int, len: Int, end: Int = size) = start >= 0 && len >= 0 && end <= size && start <= end - len
        fun u(i: Int) = bytes[i].toInt() and 255
        fun uint(i: Int, len: Int, le: Boolean = false): Long {
            if (!has(i, len)) return 0
            var value = 0L
            for (n in 0 until len) value = (value shl 8) or u(i + if (le) len - 1 - n else n).toLong()
            return value
        }
        fun type(i: Int, len: Int) = if (has(i, len)) String(bytes, i, len, Charsets.ISO_8859_1) else ""
        fun text(i: Int, len: Int, charset: Charset = Charsets.UTF_8) =
            if (has(i, len)) String(bytes, i, len, charset) else ""
        fun sync(i: Int): Int {
            if (!has(i, 4) || (0..3).any { u(i + it) >= 128 }) return -1
            return (u(i) shl 21) or (u(i + 1) shl 14) or (u(i + 2) shl 7) or u(i + 3)
        }
        fun copy(i: Int, len: Int) = bytes.copyOfRange(i, i + len)
    }

    private fun flac(input: Data, offset: Int, tags: Tags) {
        tags.codec = "flac"
        var cursor = offset + 4
        while (input.has(cursor, 4)) {
            val header = input.u(cursor)
            val length = input.uint(cursor + 1, 3).toInt()
            cursor += 4
            if (!input.has(cursor, length)) break
            when (header and 127) {
                0 -> if (length >= 34) {
                    val audio = input.uint(cursor + 10, 8)
                    tags.rate = (audio ushr 44).toInt()
                    tags.channels = ((audio ushr 41).toInt() and 7) + 1
                    tags.bits = ((audio ushr 36).toInt() and 31) + 1
                    tags.duration = millis(audio and 0xfffffffffL, tags.rate.toLong())
                }
                4 -> vorbis(input, cursor, cursor + length, tags)
                6 -> picture(input, cursor, cursor + length, tags)
            }
            if ((header and 128) != 0) break
            cursor += length
        }
    }

    private fun vorbis(input: Data, start: Int, end: Int, tags: Tags) {
        var p = start
        fun length(): Int {
            if (!input.has(p, 4, end)) return -1
            val n = input.uint(p, 4, true)
            p += 4
            return n.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: -1
        }
        val vendor = length()
        if (!input.has(p, vendor, end)) return
        p += vendor
        val count = length()
        if (count < 0) return
        repeat(minOf(count, (end - p) / 4)) {
            val size = length()
            if (!input.has(p, size, end)) return
            val text = input.text(p, size)
            p += size
            val key = text.substringBefore('=').uppercase(Locale.ROOT)
            val value = text.substringAfter('=', "")
            if (key == "METADATA_BLOCK_PICTURE") {
                val payload = runCatching { Base64.getDecoder().decode(value) }.getOrNull() ?: return@repeat
                picture(Data(payload), 0, payload.size, tags)
            } else {
                tags.put(key, value)
            }
        }
    }

    private fun picture(input: Data, start: Int, end: Int, tags: Tags) {
        if (!input.has(start, 8, end)) return
        val type = input.uint(start, 4)
        if (tags.cover != null && type != 3L) return
        var p = start + 4
        repeat(2) {
            if (!input.has(p, 4, end)) return
            val len = input.uint(p, 4)
            p += 4
            if (len > end - p) return
            p += len.toInt()
        }
        if (!input.has(p, 20, end)) return
        val length = input.uint(p + 16, 4)
        p += 20
        if (length in 1L..(end - p).toLong()) tags.cover = input.copy(p, length.toInt())
    }

    private fun readId3(input: Data, tags: Tags, size: Long): Int {
        if (input.type(0, 3) != "ID3" || !input.has(0, 10)) {
            mpegAudio(input, 0, tags, size)
            return 0
        }
        val version = input.u(3)
        val length = input.sync(6)
        if (version !in 3..4 || length < 0) return 0
        val declaredEnd = 10 + length
        val end = minOf(declaredEnd, input.size)
        val flags = input.u(5)
        val start = if (flags and 64 == 0) 10 else if (version == 3) {
            val ext = input.uint(10, 4)
            if (ext > end - 14) end else 14 + ext.toInt()
        } else {
            val ext = input.sync(10)
            if (ext < 4) end else 10 + ext
        }
        var p = start
        while (input.has(p, 10, end)) {
            val key = input.type(p, 4)
            if (key.any { it !in 'A'..'Z' && it !in '0'..'9' }) break
            val n = if (version == 4) input.sync(p + 4).toLong() else input.uint(p + 4, 4)
            val frameFlags = input.u(p + 9)
            p += 10
            if (n <= 0 || n > end - p) break
            val forbidden = if (version == 3) 0xE0 else 0x4D
            if (frameFlags and forbidden == 0) {
                var payload = input.copy(p, n.toInt())
                if (flags and 128 != 0 || version == 4 && frameFlags and 2 != 0) {
                    val clean = ByteArrayOutputStream(payload.size)
                    for (i in payload.indices) {
                        if (i > 1 && payload[i] == 0.toByte() && payload[i - 1] == (-1).toByte() &&
                            (i == payload.lastIndex || payload[i + 1] == 0.toByte() ||
                                payload[i + 1].toInt() and 255 >= 224)) continue
                        clean.write(payload[i].toInt())
                    }
                    payload = clean.toByteArray()
                }
                frame(key, Data(payload), tags)
            }
            p += n.toInt()
        }
        val audio = declaredEnd + if (version == 4 && flags and 16 != 0) 10 else 0
        mpegAudio(input, audio, tags, size)
        return audio
    }

    private fun frame(key: String, input: Data, tags: Tags) {
        if (input.size < 2) return
        val encoding = input.u(0)
        val charset = when (encoding) {
            0 -> Charsets.ISO_8859_1
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> return
        }
        val unit = if (encoding == 1 || encoding == 2) 2 else 1
        fun endAt(start: Int, width: Int): Int {
            for (p in start..(input.size - width) step width) {
                if (input.u(p) == 0 && (width == 1 || input.u(p + 1) == 0)) return p + width
            }
            return input.size
        }
        when (key) {
            "APIC" -> {
                val mimeEnd = endAt(1, 1)
                if (mimeEnd >= input.size) return
                val type = input.u(mimeEnd)
                if (tags.cover != null && type != 3) return
                val image = endAt(mimeEnd + 1, unit)
                if (image < input.size) tags.cover = input.copy(image, input.size - image)
            }
            "USLT" -> {
                if (input.size <= 4) return
                val lyrics = endAt(4, unit)
                tags.put("LYRICS", input.text(lyrics, input.size - lyrics, charset))
            }
            "COMM" -> {
                if (input.size <= 4) return
                val bodyStart = endAt(4, unit)
                if (bodyStart >= input.size) return
                val descLen = (bodyStart - unit - 4).coerceAtLeast(0)
                val desc = input.text(4, descLen, charset).trim('\u0000', ' ', '\ufeff')
                if (desc.startsWith("iTun", ignoreCase = true)) return
                val body = input.text(bodyStart, input.size - bodyStart, charset)
                if (!isMeaningfulComment(body)) return
                val existing = tags.strings["COMMENT"]
                if (existing.isNullOrBlank() || desc.isEmpty() || body.length > existing.length) {
                    tags.put("COMMENT", body)
                }
            }
            "TLEN" -> tags.duration = input.text(1, input.size - 1, charset).trim('\u0000').toLongOrNull() ?: tags.duration
            else -> {
                val field = when (key) {
                    "TIT2" -> "TITLE"
                    "TPE1" -> "ARTIST"
                    "TPE2" -> "ALBUMARTIST"
                    "TALB" -> "ALBUM"
                    "TCOM" -> "COMPOSER"
                    "TRCK" -> "TRACKNUMBER"
                    "TPOS" -> "DISCNUMBER"
                    "TCON" -> "GENRE"
                    "TDRC", "TYER" -> "DATE"
                    else -> return
                }
                tags.put(field, input.text(1, input.size - 1, charset).substringBefore('\u0000'))
            }
        }
    }

    private fun mpegAudio(input: Data, position: Int, tags: Tags, size: Long) {
        if (!input.has(position, 4)) return
        val h = input.uint(position, 4).toInt()
        val version = (h ushr 19) and 3
        val layer = (h ushr 17) and 3
        val rateIndex = (h ushr 10) and 3
        val bitrate = (h ushr 12) and 15
        if (h ushr 21 != 0x7ff || version == 1 || layer != 1 || rateIndex == 3 || bitrate !in 1..14) return
        val rate = intArrayOf(44100, 48000, 32000)[rateIndex] / when (version) { 3 -> 1; 2 -> 2; else -> 4 }
        val mono = (h ushr 6) and 3 == 3
        tags.codec = "mp3"
        tags.rate = rate
        tags.channels = if (mono) 1 else 2
        val xing = position + 4 + (if ((h ushr 16) and 1 == 0) 2 else 0) +
            if (version == 3) { if (mono) 17 else 32 } else { if (mono) 9 else 17 }
        val marker = input.type(xing, 4)
        if (marker in setOf("Xing", "Info") && input.uint(xing + 4, 4) and 1 != 0L) {
            tags.duration = millis(input.uint(xing + 8, 4) * if (version == 3) 1152 else 576, rate.toLong())
        } else if (tags.duration == 0L && size > position && marker != "Xing") {
            val kbps = (if (version == 3) intArrayOf(32,40,48,56,64,80,96,112,128,160,192,224,256,320)
                else intArrayOf(8,16,24,32,40,48,56,64,80,96,112,128,144,160))[bitrate - 1]
            tags.duration = (size - position) * 8 / kbps
        }
    }

    private data class Box(val type: String, val start: Int, val end: Int)

    fun hasCompleteMoov(prefix: ByteArray): Boolean = boxes(Data(prefix), 0, prefix.size).any { it.type == "moov" }

    private fun boxes(input: Data, start: Int, end: Int): Sequence<Box> = sequence {
        var p = start
        while (input.has(p, 8, end)) {
            var length = input.uint(p, 4)
            val header = if (length == 1L) 16 else 8
            if (!input.has(p, header, end)) break
            if (length == 1L) length = input.uint(p + 8, 8)
            if (length == 0L) length = (end - p).toLong()
            if (length < header || length > end - p) break
            val next = p + length.toInt()
            yield(Box(input.type(p + 4, 4), p + header, next))
            p = next
        }
    }

    fun mp4MoovRange(prefix: ByteArray, fileSize: Long): LongRange? {
        if (prefix.size < 8 || fileSize <= prefix.size) return null
        val input = Data(prefix)
        var p = 0
        var mdatEnd = -1L
        while (input.has(p, 8)) {
            var length = input.uint(p, 4)
            val type = input.type(p + 4, 4)
            val header = if (length == 1L) 16 else 8
            if (!input.has(p, header)) break
            if (length == 1L) length = input.uint(p + 8, 8)
            if (length == 0L) length = fileSize - p
            if (length < header || length > fileSize - p) break
            val boxEnd = p.toLong() + length
            if (type == "moov") {
                if (boxEnd <= prefix.size.toLong()) return null
                return if (length <= PAN115_MAX_MOOV_BYTES) p.toLong() until boxEnd else null
            }
            if (type == "mdat" && boxEnd < fileSize) {
                mdatEnd = boxEnd
            }
            if (boxEnd > prefix.size.toLong()) break
            p = boxEnd.toInt()
        }
        if (mdatEnd in prefix.size.toLong() until fileSize) {
            val tailLen = fileSize - mdatEnd
            if (tailLen in 8L..PAN115_MAX_MOOV_BYTES.toLong()) {
                return mdatEnd until fileSize
            }
        }
        return null
    }

    fun flacMetadataRange(prefix: ByteArray, fileSize: Long): LongRange? {
        val input = Data(prefix)
        if (input.type(0, 4) != "fLaC" || prefix.size >= fileSize) return null
        val limit = minOf(fileSize, PAN115_MAX_MOOV_BYTES.toLong())
        var start = 4
        while (start + 4 <= limit) {
            if (!input.has(start, 4)) return 0L until (start + 4L)
            val last = input.u(start) and 0x80 != 0
            val end = start + 4L + input.uint(start + 1, 3)
            if (end > limit) return null
            if (last) return if (end > prefix.size) 0L until end else null
            val next = end + 4
            if (next > limit) return null
            if (next > prefix.size) return 0L until next
            start = end.toInt()
        }
        return null
    }

    fun id3v2Range(prefix: ByteArray, fileSize: Long): LongRange? {
        val input = Data(prefix)
        if (input.type(0, 3) != "ID3" || !input.has(0, 10)) return null
        val length = input.sync(6)
        val end = 10L + length
        return if (length >= 0 && end <= PAN115_MAX_MOOV_BYTES && minOf(end, fileSize) > prefix.size) {
            0L until minOf(end, fileSize)
        } else null
    }

    private fun mp4(input: Data, moov: Box, tags: Tags) {
        fun visit(box: Box, depth: Int) {
            if (depth > 8) return
            when (box.type) {
                "moov", "trak", "mdia", "minf", "stbl", "udta" ->
                    boxes(input, box.start, box.end).forEach { visit(it, depth + 1) }
                "meta" -> {
                    val fullBoxStart = box.start + 4
                    val child = boxes(input, fullBoxStart, box.end).firstOrNull()
                    val start = if (child != null && child.type.all { it in ' '..'~' }) fullBoxStart else box.start
                    boxes(input, start, box.end).forEach { visit(it, depth + 1) }
                }
                "mvhd" -> {
                    val p = box.start
                    if (!input.has(p, 20, box.end)) return
                    val version = input.u(p)
                    val offset = if (version == 1) 20 else 12
                    val length = if (version == 1) 8 else 4
                    if (input.has(p + offset, 4 + length, box.end)) {
                        tags.duration = millis(input.uint(p + offset + 4, length), input.uint(p + offset, 4))
                    }
                }
                "stsd" -> {
                    for (sample in boxes(input, box.start + 8, box.end)) {
                        if (sample.type !in setOf("alac", "mp4a", "fLaC", "Opus")) continue
                        tags.codec = when (sample.type) { "mp4a" -> "aac"; else -> sample.type.lowercase(Locale.ROOT) }
                        if (input.has(sample.start, 28, sample.end)) {
                            tags.channels = input.uint(sample.start + 16, 2).toInt()
                            tags.bits = input.uint(sample.start + 18, 2).toInt()
                            tags.rate = input.uint(sample.start + 24, 2).toInt()
                        }
                    }
                }
                "ilst" -> for (entry in boxes(input, box.start, box.end)) {
                    val data = boxes(input, entry.start, entry.end).filter { it.type == "data" && it.end - it.start >= 8 }
                    when (entry.type) {
                        "covr" -> if (tags.cover == null) data.firstOrNull { it.end - it.start > 8 }?.let {
                            tags.cover = input.copy(it.start + 8, it.end - it.start - 8)
                        }
                        "trkn", "disk" -> data.firstOrNull { it.end - it.start >= 12 }?.let {
                            tags.put(if (entry.type == "trkn") "TRACKNUMBER" else "DISCNUMBER",
                                input.uint(it.start + 10, 2).toString())
                        }
                        else -> {
                            val key = when (entry.type) {
                                "\u00a9nam" -> "TITLE"
                                "\u00a9ART" -> "ARTIST"
                                "aART" -> "ALBUMARTIST"
                                "\u00a9alb" -> "ALBUM"
                                "\u00a9wrt" -> "COMPOSER"
                                "\u00a9gen" -> "GENRE"
                                "\u00a9day" -> "DATE"
                                "\u00a9lyr" -> "LYRICS"
                                "\u00a9cmt" -> "COMMENT"
                                "desc" -> "DESCRIPTION"
                                "ldes" -> "LONGDESCRIPTION"
                                else -> continue
                            }
                            val values = data.mapNotNull { value ->
                                val charset = when (input.uint(value.start, 4) and 0xffffffL) {
                                    0L, 1L -> Charsets.UTF_8
                                    2L -> Charsets.UTF_16BE
                                    else -> return@mapNotNull null
                                }
                                input.text(value.start + 8, value.end - value.start - 8, charset)
                                    .trim { it == '\u0000' || it == '\ufeff' || it.isWhitespace() }
                                    .takeIf { it.isNotEmpty() }
                            }
                            tags.put(key, values.joinToString(" / "))
                        }
                    }
                }
            }
        }
        if (moov.end - moov.start <= PAN115_MAX_MOOV_BYTES) visit(moov, 0)
        if (tags.strings["ARTIST"].isNullOrBlank()) tags.put("ARTIST", tags.strings["ALBUMARTIST"].orEmpty())
    }

    private fun ogg(input: Data, tags: Tags, tail: ByteArray?) {
        val packet = ByteArrayOutputStream()
        val serial = input.uint(14, 4, true)
        var p = 0
        var preSkip = 0L
        var lastGranule = -1L
        var packets = 0
        pages@ while (input.has(p, 27) && input.type(p, 4) == "OggS") {
            val laces = input.u(p + 26)
            if (!input.has(p + 27, laces)) break
            var cursor = p + 27 + laces
            val sameStream = input.uint(p + 14, 4, true) == serial
            if (sameStream && input.u(p + 5) and 4 != 0) lastGranule = input.uint(p + 6, 8, true)
            for (i in 0 until laces) {
                val length = input.u(p + 27 + i)
                if (!input.has(cursor, length)) break@pages
                if (sameStream && packets < 3) {
                    packet.write(input.bytes, cursor, length)
                    if (length < 255) {
                        val body = Data(packet.toByteArray())
                        when {
                            body.type(0, 8) == "OpusHead" && body.has(0, 19) -> {
                                tags.codec = "opus"
                                tags.channels = body.u(9)
                                tags.rate = 48000
                                preSkip = body.uint(10, 2, true)
                            }
                            body.type(0, 8) == "OpusTags" -> vorbis(body, 8, body.size, tags)
                            body.type(0, 7) == "\u0001vorbis" && body.has(0, 16) -> {
                                tags.codec = "vorbis"
                                tags.channels = body.u(11)
                                tags.rate = body.uint(12, 4, true).toInt()
                            }
                            body.type(0, 7) == "\u0003vorbis" -> vorbis(body, 7, body.size, tags)
                        }
                        packet.reset()
                        packets++
                    }
                }
                cursor += length
            }
            p = cursor
        }
        if (lastGranule < 0 && tail != null) {
            val end = Data(tail)
            for (i in 0 until end.size - 26) {
                if (end.u(i) == 'O'.code && end.type(i, 4) == "OggS" && end.u(i + 4) == 0 &&
                    end.u(i + 5) and 4 != 0 && end.uint(i + 14, 4, true) == serial) {
                    lastGranule = end.uint(i + 6, 8, true)
                }
            }
        }
        tags.duration = millis(lastGranule - preSkip, tags.rate.toLong())
    }

    private fun wav(input: Data, start: Int, tags: Tags) {
        tags.codec = "wav"
        var p = start + 12
        var byteRate = 0L
        var length = 0L
        while (input.has(p, 8)) {
            val n = input.uint(p + 4, 4, true)
            when (input.type(p, 4)) {
                "fmt " -> if (n >= 16 && input.has(p + 8, 16)) {
                    tags.channels = input.uint(p + 10, 2, true).toInt()
                    tags.rate = input.uint(p + 12, 4, true).toInt()
                    byteRate = input.uint(p + 16, 4, true)
                    tags.bits = input.uint(p + 22, 2, true).toInt()
                }
                "data" -> length = n
            }
            if (n > input.size - p - 8) break
            p += 8 + n.toInt() + (n.toInt() and 1)
        }
        tags.duration = millis(length, byteRate)
    }

    private fun dsf(input: Data, start: Int, tags: Tags) {
        val p = start + 28
        if (input.type(p, 4) != "fmt " || !input.has(p, 44)) return
        tags.codec = "dsd"
        tags.channels = input.uint(p + 24, 4, true).toInt()
        tags.rate = input.uint(p + 28, 4, true).toInt()
        tags.bits = 1
        tags.duration = millis(input.uint(p + 36, 8, true), tags.rate.toLong())
    }

    private fun millis(samples: Long, rate: Long) =
        if (samples in 1..(Long.MAX_VALUE / 1000) && rate > 0) samples * 1000 / rate else 0

    internal fun isMeaningfulComment(raw: String?): Boolean {
        val text = raw?.trim('\u0000', ' ', '\r', '\n', '\t', '\ufeff').orEmpty()
        if (text.isEmpty()) return false
        // Skip technical iTunes ReplayGain / gapless hex strings (e.g. "00000A1B 00000C2D ...")
        if (text.matches(Regex("""^[0-9A-Fa-f]{8}(?:\s+[0-9A-Fa-f]{8})+$"""))) return false
        return true
    }
}
