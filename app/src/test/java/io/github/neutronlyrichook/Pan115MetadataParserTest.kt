package io.github.neutronlyrichook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Pan115MetadataParserTest {
    @Test fun filenameGuessFindsArtistAlbumYearDiscTrackAndTitleWithoutMedia() {
        val guess = Pan115MetadataParser.guess("07. Artist - Song#?.FLAC", listOf("Artist", "[2022] Album", "CD 2"))
        assertEquals("Artist", guess.artist)
        assertEquals("Album", guess.album)
        assertEquals(2022, guess.year)
        assertEquals(2, guess.disc)
        assertEquals(7, guess.track)
        assertEquals("Song#?", guess.title)
        assertEquals("FMT<flac>", guess.formatUid)
        val flat = Pan115MetadataParser.guess("2-13 Singer - Title.m4a", emptyList())
        assertEquals("Singer", flat.artist)
        assertEquals(2, flat.disc)
        assertEquals(13, flat.track)
        assertEquals("Title", flat.title)
        assertEquals("FMT<aac>", flat.formatUid)
    }

    @Test fun flacUsesStreamInfoVorbisPictureAndLyrics() {
        val sampleInfo = (44100L shl 44) or (1L shl 41) or (23L shl 36) or 132300L
        val streamInfo = ByteArray(10) + be(sampleInfo, 8) + ByteArray(16)
        val cover = byteArrayOf(7, 8, 9, 10)
        val image = be(3, 4) + be(9, 4) + "image/png".toByteArray() + be(0, 4) + ByteArray(16) +
            be(cover.size.toLong(), 4) + cover
        val comments = vorbis("TITLE=歌名", "ARTIST=歌手", "ALBUM=专辑", "TRACKNUMBER=6/11", "DISCNUMBER=2/3",
            "SYNCEDLYRICS=[00:01.00]Line", "DATE=2009-04-01")
        val bytes = "fLaC".toByteArray() + block(0, streamInfo) + block(4, comments) + block(0x86, image)
        val parsed = Pan115MetadataParser.parse(bytes, "audio.flac", bytes.size.toLong())
        assertEquals("歌名", parsed.tags.title)
        assertEquals("歌手", parsed.tags.artist)
        assertEquals("专辑", parsed.tags.album)
        assertEquals(2, parsed.tags.disc)
        assertEquals(6, parsed.tags.track)
        assertEquals(2009, parsed.tags.year)
        assertEquals(24, parsed.tags.bits)
        assertEquals(2, parsed.tags.channels)
        assertEquals(44100, parsed.tags.sampleRate)
        assertEquals(3000L, parsed.tags.durationMs)
        assertEquals("[00:01.00]Line", parsed.lyrics)
        assertArrayEquals(cover, parsed.cover)
        Pan115MetadataParser.parse(bytes.copyOf(25), "truncated.flac", 25)
    }

    @Test fun id3v23AndV24ReadTextLyricsAndArtwork() {
        for (version in 3..4) {
            val cover = byteArrayOf(20, 50, 23)
            fun text(key: String, value: String) = frame(key, byteArrayOf(3) + value.toByteArray(), version)
            val art = byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + cover
            val uslt = byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(0) + "[00:06.00]one".toByteArray()
            val body = text("TIT2", "Track") + text("TPE1", "Band") + text("TALB", "Album") +
                text("TRCK", "3/12") + text("TPOS", "2/2") + text("TCON", "Rock") + text("TDRC", "2018") +
                text("TLEN", "231133") + frame("APIC", art, version) + frame("USLT", uslt, version)
            val bytes = "ID3".toByteArray() + byteArrayOf(version.toByte(), 0, 0) + sync(body.size) + body
            val parsed = Pan115MetadataParser.parse(bytes, "file.mp3", bytes.size.toLong())
            assertEquals("Track", parsed.tags.title)
            assertEquals("Band", parsed.tags.artist)
            assertEquals("Rock", parsed.tags.genre)
            assertEquals(2018, parsed.tags.year)
            assertEquals(231133, parsed.tags.durationMs)
            assertEquals(3, parsed.tags.track)
            assertEquals(2, parsed.tags.disc)
            assertArrayEquals(cover, parsed.cover)
            assertEquals("[00:06.00]one", parsed.lyrics)
        }
    }

    @Test fun mp4ReadsFrontAndTailMoovAtoms() {
        val movieHeader = box("mvhd", ByteArray(12) + be(1000, 4) + be(231133, 4))
        val fields = box("\u00a9nam", box("data", ByteArray(8) + "Audio".toByteArray())) +
            box("trkn", box("data", ByteArray(10) + be(4, 2))) +
            box("\u00a9lyr", box("data", ByteArray(8) + "[00:01.00]Movie".toByteArray()))
        val specific = ByteArray(16) + be(2, 2) + be(24, 2) + ByteArray(4) + be(48000, 2) + ByteArray(2)
        val samples = box("stsd", ByteArray(4) + be(1, 4) + box("alac", specific))
        val movie = box("moov", movieHeader + box("trak", box("mdia", box("minf", box("stbl", samples)))) +
            box("udta", box("meta", ByteArray(4) + box("ilst", fields))))
        val head = box("ftyp", "M4A ".toByteArray())
        for ((prefix, tail) in listOf((head + movie) to null, head to (ByteArray(19) + movie))) {
            val parsed = Pan115MetadataParser.parse(prefix, "file.m4a", 2_000_000, tail)
            assertEquals("Audio", parsed.tags.title)
            assertEquals("alac", parsed.tags.codec)
            assertEquals(4, parsed.tags.track)
            assertEquals(48000, parsed.tags.sampleRate)
            assertEquals(231133, parsed.tags.durationMs)
            assertEquals("[00:01.00]Movie", parsed.lyrics)
        }
    }

    @Test fun mp4LargeFrontAndTailMoovExceeding256KiBStillParseCompletely() {
        val bigCover = ByteArray(400 * 1024) { (it and 0xff).toByte() }
        val movieHeader = box("mvhd", ByteArray(12) + be(1000, 4) + be(245000, 4))
        val fields = box("\u00a9nam", box("data", ByteArray(8) + "Big Cover Song".toByteArray())) +
            box("\u00a9alb", box("data", ByteArray(8) + "Big Album".toByteArray())) +
            box("covr", box("data", ByteArray(8) + bigCover))
        val specific = ByteArray(16) + be(2, 2) + be(16, 2) + ByteArray(4) + be(44100, 2) + ByteArray(2)
        val samples = box("stsd", ByteArray(4) + be(1, 4) + box("alac", specific))
        val bigMovie = box("moov", movieHeader + box("trak", box("mdia", box("minf", box("stbl", samples)))) +
            box("udta", box("meta", ByteArray(4) + box("ilst", fields))))
        assertTrue(bigMovie.size > PAN115_META_BYTES)

        val head = box("ftyp", "M4A ".toByteArray())
        val fullFront = head + bigMovie
        val prefix256k = fullFront.copyOf(PAN115_META_BYTES)
        val totalSize = fullFront.size.toLong() + 10_000_000L
        val frontRange = Pan115MetadataParser.mp4MoovRange(prefix256k, totalSize)
        assertEquals(head.size.toLong() until fullFront.size.toLong(), frontRange)
        val parsedFront = Pan115MetadataParser.parse(prefix256k, "big.m4a", totalSize, bigMovie)
        assertEquals("Big Cover Song", parsedFront.tags.title)
        assertEquals("Big Album", parsedFront.tags.album)
        assertEquals("alac", parsedFront.tags.codec)
        assertEquals(245000L, parsedFront.tags.durationMs)
        assertEquals(bigCover.size, parsedFront.cover?.size)

        // Tail moov after a 40 MiB mdat box
        val mdatSize = 40_000_000L
        val mdatHeader = be(mdatSize, 4) + "mdat".toByteArray() + ByteArray(64)
        val tailPrefix = head + mdatHeader
        val tailFileSize = head.size.toLong() + mdatSize + bigMovie.size.toLong()
        val tailRange = Pan115MetadataParser.mp4MoovRange(tailPrefix, tailFileSize)
        assertEquals((head.size.toLong() + mdatSize) until tailFileSize, tailRange)
        val parsedTail = Pan115MetadataParser.parse(tailPrefix, "tail.m4a", tailFileSize, bigMovie)
        assertEquals("Big Cover Song", parsedTail.tags.title)
        assertEquals(245000L, parsedTail.tags.durationMs)
    }

    @Test fun oggReadsOpusAndVorbisCommentsAndEndGranule() {
        val preSkip = 312L
        val opus = "OpusHead".toByteArray() + byteArrayOf(1, 2) + le(preSkip, 2) + ByteArray(7)
        val tags = "OpusTags".toByteArray() + vorbis("TITLE=Opus", "LYRICS=[00:01.0]Opus line")
        val prefix = oggPage(2, 0, opus, tags)
        val opusMeta = Pan115MetadataParser.parse(prefix, "part.opus", 50000,
            oggPage(4, 144000 + preSkip, byteArrayOf(7)))
        assertEquals("opus", opusMeta.tags.codec)
        assertEquals("Opus", opusMeta.tags.title)
        assertEquals("[00:01.0]Opus line", opusMeta.lyrics)
        assertEquals(3000, opusMeta.tags.durationMs)

        val ident = "\u0001vorbis".toByteArray() + ByteArray(4) + byteArrayOf(2) + le(44100, 4)
        val comment = "\u0003vorbis".toByteArray() + vorbis("ARTIST=Vorbis")
        val ogg = oggPage(2, 0, ident, comment) + oggPage(4, 88200, byteArrayOf(7))
        val vorbisMeta = Pan115MetadataParser.parse(ogg, "part.ogg", ogg.size.toLong())
        assertEquals("vorbis", vorbisMeta.tags.codec)
        assertEquals("Vorbis", vorbisMeta.tags.artist)
        assertEquals(2000, vorbisMeta.tags.durationMs)
    }

    @Test fun mp4LargeSizeUses64BitOffsetsAndAnEightMiBLimit() {
        fun largeHeader(type: String, size: Long) = be(1, 4) + type.toByteArray(Charsets.ISO_8859_1) + be(size, 8)
        val length = 6L * 1024 * 1024
        val ftyp = box("ftyp", "M4A ".toByteArray())
        val prefix = ftyp + largeHeader("moov", length)
        val end = ftyp.size + length
        assertEquals(ftyp.size.toLong() until end, Pan115MetadataParser.mp4MoovRange(prefix, end + 500))
        assertNull(Pan115MetadataParser.mp4MoovRange(ftyp + largeHeader("moov", PAN115_MAX_MOOV_BYTES + 1L), end * 2))
        val mediaSize = 5L * 1024 * 1024 * 1024
        val afterMdat = ftyp.size + mediaSize
        assertEquals(afterMdat until afterMdat + length,
            Pan115MetadataParser.mp4MoovRange(ftyp + largeHeader("mdat", mediaSize), afterMdat + length))

        val tags = box("ilst", box("\u00a9nam", box("data", ByteArray(8) + "Large".toByteArray())))
        val body = box("meta", tags)
        val moov = largeHeader("moov", body.size + 16L) + body
        assertEquals("Large", Pan115MetadataParser.parse(moov, "audio.m4a", moov.size.toLong()).tags.title)
    }

    @Test fun mp4ReadsNonFullBoxMetaAndMultipleLatin1FourCcTagValues() {
        fun data(text: String, type: Int) = box("data", be(type.toLong(), 4) + ByteArray(4) +
            text.toByteArray(if (type == 2) Charsets.UTF_16BE else Charsets.UTF_8))
        val title = box("\u00a9nam", data("曲名", 1))
        assertEquals(0xa9, title[4].toInt() and 255)
        val artists = box("\u00a9ART", data("\u0000甲\u0000", 0) + data("乙", 2) + data("ignored", 13))
        val albumArtist = box("aART", data("全体", 1))
        fun tags(fields: ByteArray): Pan115Metadata {
            val bytes = box("moov", box("udta", box("meta", box("ilst", title + fields))))
            return Pan115MetadataParser.parse(bytes, "audio.m4a", bytes.size.toLong()).tags
        }
        assertEquals("曲名", tags(artists + albumArtist).title)
        assertEquals("甲 / 乙", tags(artists + albumArtist).artist)
        assertEquals("全体", tags(box("\u00a9ART", data("\u0000", 1)) + albumArtist).artist)
        assertEquals("全体", tags(albumArtist).albumArtist)
    }

    @Test fun flacRangeFindsCommentsAfterATruncatedLargePicture() {
        val beforeComment = "fLaC".toByteArray() + block(0, ByteArray(34)) + block(6, ByteArray(500 * 1024))
        val fullHeader = beforeComment + block(0x84, vorbis("ARTIST=Cloud singer", "ALBUM=Cloud album"))
        val size = fullHeader.size + 100L
        assertEquals(0L until beforeComment.size + 4L,
            Pan115MetadataParser.flacMetadataRange(beforeComment.copyOf(PAN115_META_BYTES), size))
        assertEquals(0L until fullHeader.size.toLong(),
            Pan115MetadataParser.flacMetadataRange(fullHeader.copyOf(beforeComment.size + 4), size))
        assertNull(Pan115MetadataParser.flacMetadataRange(fullHeader, size))
        assertEquals("Cloud singer", Pan115MetadataParser.parse(fullHeader, "audio.flac", size).tags.artist)
    }

    @Test fun id3RangeIncludesLargeApicAndTagsAfterIt() {
        val picture = byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + ByteArray(500 * 1024)
        val tags = frame("APIC", picture, 4) + frame("TALB", byteArrayOf(3) + "Real album".toByteArray(), 4)
        val fullHeader = "ID3".toByteArray() + byteArrayOf(4, 0, 0) + sync(tags.size) + tags
        val prefix = fullHeader.copyOf(PAN115_META_BYTES)
        val size = fullHeader.size + 1000L
        assertEquals(0L until fullHeader.size.toLong(), Pan115MetadataParser.id3v2Range(prefix, size))
        assertEquals(0L until (size - 1010), Pan115MetadataParser.id3v2Range(prefix, size - 1010))
        assertEquals("Real album", Pan115MetadataParser.parse(fullHeader, "audio.mp3", size).tags.album)
        assertNull(Pan115MetadataParser.id3v2Range("ID3".toByteArray() + byteArrayOf(4, 0, 0) +
            sync(PAN115_MAX_MOOV_BYTES), 2L * PAN115_MAX_MOOV_BYTES))
    }

    @Test fun percentDecoderPreservesPlusAndMalformedEscapes() {
        assertEquals("中文 (live)+ mix", pan115DecodeSegment("%E4%B8%AD%E6%96%87%20%28live%29+%20mix"))
        assertEquals("%ZZ A %E4中 %C0%80 %ED%A0%80 😀", pan115DecodeSegment(
            "%ZZ%20%41%20%E4%E4%B8%AD%20%C0%80%20%ED%A0%80%20%F0%9F%98%80"
        ))
        assertEquals("%%2", pan115DecodeSegment("%%2"))
    }

    @Test fun wavAndDsfReadDurationFromHeaderWithoutPayload() {
        val fmt = le(1, 2) + le(2, 2) + le(48000, 4) + le(192000, 4) + le(4, 2) + le(16, 2)
        val wav = "RIFF".toByteArray() + le(384036, 4) + "WAVEfmt ".toByteArray() +
            le(16, 4) + fmt + "data".toByteArray() + le(384000, 4)
        val wavTags = Pan115MetadataParser.parse(wav, "part.wav", 384044).tags
        assertEquals(2000, wavTags.durationMs)
        assertEquals(48000, wavTags.sampleRate)
        assertEquals(16, wavTags.bits)
        assertEquals(2, wavTags.channels)

        val dsf = "DSD ".toByteArray() + ByteArray(24) + "fmt ".toByteArray() + le(52, 8) +
            le(1, 4) + le(0, 4) + le(2, 4) + le(2, 4) + le(2822400, 4) + le(1, 4) + le(5644800, 8)
        val dsfTags = Pan115MetadataParser.parse(dsf, "sample.dsf", 1000000).tags
        assertEquals("dsd", dsfTags.codec)
        assertEquals(2000, dsfTags.durationMs)
        assertEquals(1, dsfTags.bits)
        assertEquals(2, dsfTags.channels)
    }

    @Test fun qrHandlesBothDeviceUrlLengthsAndKeepsFinderPatterns() {
        val small = Pan115QrCode.encode("https://115.com/qrcode/device")!!
        val large = Pan115QrCode.encode("https://115.com/qrcode/" + "X".repeat(180))!!
        assertEquals(41, small.size)
        assertEquals(57, large.size)
        assertNull(Pan115QrCode.encode("a".repeat(272)))
        for (image in listOf(small, large)) {
            assertTrue(image[0][0])
            assertFalse(image[1][1])
            assertTrue(image[3][3])
            assertTrue(image[3][image.size - 4])
            assertTrue(image[image.size - 4][3])
        }
    }

    private fun vorbis(vararg items: String) = le(0, 4) + le(items.size.toLong(), 4) +
        items.fold(byteArrayOf()) { result, text ->
            val data = text.toByteArray()
            result + le(data.size.toLong(), 4) + data
        }
    private fun block(type: Int, data: ByteArray) = byteArrayOf(type.toByte()) + be(data.size.toLong(), 3) + data
    private fun box(type: String, data: ByteArray) = be((data.size + 8).toLong(), 4) +
        type.toByteArray(Charsets.ISO_8859_1) + data
    private fun frame(key: String, data: ByteArray, version: Int) = key.toByteArray() +
        (if (version == 3) be(data.size.toLong(), 4) else sync(data.size)) + byteArrayOf(0, 0) + data
    private fun sync(n: Int) = ByteArray(4) { i -> (n ushr (21 - i * 7) and 127).toByte() }
    private fun be(n: Long, size: Int) = ByteArray(size) { i -> (n ushr ((size - 1 - i) * 8)).toByte() }
    private fun le(n: Long, size: Int) = be(n, size).reversedArray()
    private fun oggPage(flags: Int, granule: Long, vararg packets: ByteArray) =
        "OggS".toByteArray() + byteArrayOf(0, flags.toByte()) + le(granule, 8) + le(1234, 4) +
            ByteArray(8) + byteArrayOf(packets.size.toByte()) + packets.map { it.size.toByte() }.toByteArray() +
            packets.fold(byteArrayOf(), ByteArray::plus)
}
