package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class MediaDetailRepositoryTest {

    @Test
    fun splitsMultiArtistCollaborationsCleanlyAndDeduplicates() {
        assertEquals(
            listOf("周杰伦", "费玉清"),
            MediaDetailRepository.splitArtistNames("周杰伦 / 费玉清")
        )
        assertEquals(
            listOf("Taylor Swift", "Post Malone"),
            MediaDetailRepository.splitArtistNames("Taylor Swift feat. Post Malone")
        )
        assertEquals(
            listOf("Aimer", "Vaundy"),
            MediaDetailRepository.splitArtistNames("Aimer & Vaundy, aimer")
        )
        assertTrue(MediaDetailRepository.splitArtistNames("   ").isEmpty())
    }

    @Test
    fun formatsTrackAndAlbumDurationsAndTrackNumbers() {
        assertEquals(240_000L, MediaDetailRepository.normalizeDurationMs(240_000L))
        assertEquals(240_000L, MediaDetailRepository.normalizeDurationMs(240L))
        assertEquals(0L, MediaDetailRepository.normalizeDurationMs(0L))

        assertEquals("3:05", MediaDetailRepository.formatTrackDuration(185_000L))
        assertEquals("1:02:09", MediaDetailRepository.formatTrackDuration(3_729_000L))
        assertEquals("45 分钟", MediaDetailRepository.formatTotalDuration(45 * 60_000L))
        assertEquals("1 小时 15 分钟", MediaDetailRepository.formatTotalDuration(75 * 60_000L))

        val numbered = sampleTrack(1L, "One", trackNr = 7)
        val unnumbered = sampleTrack(2L, "Two", trackNr = 0)
        assertEquals("7", MediaDetailRepository.resolveTrackNumberLabel(numbered, 0))
        assertEquals("4", MediaDetailRepository.resolveTrackNumberLabel(unnumbered, 3))

        assertEquals("2002", MediaDetailRepository.formatAlbumHeaderYear("2002-08-09"))
        assertEquals("2002", MediaDetailRepository.formatAlbumHeaderYear("2002"))
        assertEquals("2002年8月9日", MediaDetailRepository.formatAlbumFooterDate("2002-08-09"))
        assertEquals("2002年", MediaDetailRepository.formatAlbumFooterDate("2002"))
    }

    @Test
    fun sortsArtistAlbumsAndTracksAcrossAllModes() {
        val albums = listOf(
            DetailAlbumSummary(1L, "Midnights", "Taylor", 13, 2_600_000L, 1L, null, null, 200L),
            DetailAlbumSummary(2L, "1989", "Taylor", 16, 3_200_000L, 2L, null, null, 100L),
            DetailAlbumSummary(3L, "Fearless", "Taylor", 13, 3_100_000L, 3L, null, null, 300L)
        )
        assertEquals(
            listOf("1989", "Fearless", "Midnights"),
            MediaDetailRepository.sortArtistAlbums(albums, DetailArtistAlbumSort.NAME, ascending = true).map { it.albumName }
        )
        assertEquals(
            listOf("1989", "Midnights", "Fearless"),
            MediaDetailRepository.sortArtistAlbums(albums, DetailArtistAlbumSort.TRACK_COUNT, ascending = false).map { it.albumName }
        )
        assertEquals(
            listOf("Fearless", "Midnights", "1989"),
            MediaDetailRepository.sortArtistAlbums(albums, DetailArtistAlbumSort.RECENT, ascending = false).map { it.albumName }
        )

        val tracks = listOf(
            sampleTrack(1L, "Style", artist = "Taylor Swift", album = "1989", trackNr = 3, durationMs = 231_000L, fileTime = 100L),
            sampleTrack(2L, "Blank Space", artist = "Adele", album = "1989", trackNr = 2, durationMs = 231_000L, fileTime = 300L),
            sampleTrack(3L, "Anti-Hero", artist = "Taylor Swift", album = "Midnights", trackNr = 1, durationMs = 200_000L, fileTime = 200L)
        )
        assertEquals(
            listOf("Anti-Hero", "Blank Space", "Style"),
            MediaDetailRepository.sortArtistTracks(tracks, DetailArtistSongSort.TITLE, ascending = true).map { it.title }
        )
        assertEquals(
            listOf("Blank Space", "Anti-Hero", "Style"),
            MediaDetailRepository.sortArtistTracks(tracks, DetailArtistSongSort.ARTIST, ascending = true).map { it.title }
        )
        assertEquals(
            listOf("Blank Space", "Style", "Anti-Hero"),
            MediaDetailRepository.sortArtistTracks(tracks, DetailArtistSongSort.ALBUM, ascending = true).map { it.title }
        )
        assertEquals(
            listOf("Anti-Hero", "Blank Space", "Style"),
            MediaDetailRepository.sortArtistTracks(tracks, DetailArtistSongSort.TRACK_NUMBER, ascending = true).map { it.title }
        )
        assertEquals(
            listOf("Anti-Hero", "Blank Space", "Style"),
            MediaDetailRepository.sortArtistTracks(tracks, DetailArtistSongSort.DURATION, ascending = true).map { it.title }
        )
    }

    @Test
    fun paletteChoosesContrastingInkForDarkAndLightSurfaces() {
        val dark = MediaDetailPalette.fromBaseColor(0xFF1A1E28.toInt())
        assertTrue(dark.isDark)
        assertEquals(0xFFFFFFFF.toInt(), dark.primaryInk)

        val light = MediaDetailPalette.fromBaseColor(0xFFE6E2D8.toInt())
        assertFalse(light.isDark)
        assertEquals(0xFF14161A.toInt(), light.primaryInk)
    }

    @Test
    fun paletteAdaptsProjectHalcyonPaletteDirectly() {
        val custom = HalcyonPalette(
            top = 0xFF213141.toInt(),
            middle = 0xFF182430.toInt(),
            bottom = 0xFF101820.toInt(),
            accent = 0xFF7FD4FF.toInt(),
            onBackground = 0xFFF7FAFC.toInt()
        )
        val mapped = MediaDetailPalette.fromHalcyonPalette(custom)
        assertTrue(mapped.isDark)
        assertEquals(custom.middle, mapped.background)
        assertEquals(custom.bottom, mapped.backgroundEnd)
        assertEquals(custom.accent, mapped.accentInk)
        assertEquals(custom.onBackground, mapped.primaryInk)
    }

    @Test
    fun extractsMeaningfulCommentsFromFlacId3AndMp4Containers() {
        assertFalse(Pan115MetadataParser.isMeaningfulComment(null))
        assertFalse(Pan115MetadataParser.isMeaningfulComment("   \n\t  "))
        assertFalse(Pan115MetadataParser.isMeaningfulComment(" 00000A1B 00000C2D 00000E3F 00001024 "))
        assertTrue(Pan115MetadataParser.isMeaningfulComment("陶喆2002年发行的这张专辑，有想法也有态度。"))

        val flacNote = "陶喆2002年发行的这张专辑，有想法也有态度。"
        val flacBytes = buildFlacWithComment(flacNote)
        assertEquals(flacNote, Pan115MetadataParser.parse(flacBytes, "01.flac", flacBytes.size.toLong()).comment)
        withTempFile(".flac", flacBytes) { file ->
            assertEquals(flacNote, EmbeddedLyricsReader.readEmbeddedComment(file))
        }

        val mp3Note = "《黑色柳丁》以重金属的风格抒发了对社会阴暗面的愤懑。"
        val mp3Bytes = buildId3v23WithComments(
            listOf(
                "iTunNORM" to " 00000A1B 00000C2D 00000E3F 00001024",
                "" to mp3Note
            )
        )
        assertEquals(mp3Note, Pan115MetadataParser.parse(mp3Bytes, "01.mp3", mp3Bytes.size.toLong()).comment)
        withTempFile(".mp3", mp3Bytes) { file ->
            assertEquals(mp3Note, EmbeddedLyricsReader.readEmbeddedComment(file))
        }

        val m4aNote = "混搭东西方文化和音乐元素的精彩尝试都令人击节叫好。"
        val m4aBytes = buildMp4WithComment(m4aNote)
        assertEquals(m4aNote, Pan115MetadataParser.parse(m4aBytes, "01.m4a", m4aBytes.size.toLong()).comment)
        withTempFile(".m4a", m4aBytes) { file ->
            assertEquals(m4aNote, EmbeddedLyricsReader.readEmbeddedComment(file))
        }
    }

    private fun withTempFile(suffix: String, bytes: ByteArray, block: (File) -> Unit) {
        val file = File.createTempFile("media-detail-comment-", suffix)
        try {
            file.writeBytes(bytes)
            block(file)
        } finally {
            file.delete()
        }
    }

    private fun buildFlacWithComment(comment: String): ByteArray {
        val vendor = "test".toByteArray(StandardCharsets.UTF_8)
        val entry = "COMMENT=$comment".toByteArray(StandardCharsets.UTF_8)
        val vorbis = ByteArrayOutputStream().apply {
            write(intLe(vendor.size))
            write(vendor)
            write(intLe(1))
            write(intLe(entry.size))
            write(entry)
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            write("fLaC".toByteArray(StandardCharsets.US_ASCII))
            // Last metadata block (0x80) | VORBIS_COMMENT (4)
            write(0x84)
            write((vorbis.size ushr 16) and 0xFF)
            write((vorbis.size ushr 8) and 0xFF)
            write(vorbis.size and 0xFF)
            write(vorbis)
        }.toByteArray()
    }

    private fun buildId3v23WithComments(entries: List<Pair<String, String>>): ByteArray {
        val frames = ByteArrayOutputStream()
        for ((desc, text) in entries) {
            val payload = ByteArrayOutputStream().apply {
                write(3) // UTF-8
                write("chi".toByteArray(StandardCharsets.US_ASCII))
                write(desc.toByteArray(StandardCharsets.UTF_8))
                write(0)
                write(text.toByteArray(StandardCharsets.UTF_8))
            }.toByteArray()
            frames.write("COMM".toByteArray(StandardCharsets.US_ASCII))
            frames.write(intBe(payload.size))
            frames.write(0)
            frames.write(0)
            frames.write(payload)
        }
        val body = frames.toByteArray()
        val syncSafe = byteArrayOf(
            ((body.size ushr 21) and 0x7F).toByte(),
            ((body.size ushr 14) and 0x7F).toByte(),
            ((body.size ushr 7) and 0x7F).toByte(),
            (body.size and 0x7F).toByte()
        )
        return ByteArrayOutputStream().apply {
            write("ID3".toByteArray(StandardCharsets.US_ASCII))
            write(3) // v2.3
            write(0)
            write(0)
            write(syncSafe)
            write(body)
        }.toByteArray()
    }

    private fun buildMp4WithComment(comment: String): ByteArray {
        val textBytes = comment.toByteArray(StandardCharsets.UTF_8)
        val dataPayload = ByteArrayOutputStream().apply {
            write(intBe(1)) // UTF-8 data type
            write(intBe(0)) // locale
            write(textBytes)
        }.toByteArray()
        val dataBox = mp4Box("data", dataPayload)
        val cmtBox = mp4Box("\u00a9cmt", dataBox)
        val ilstBox = mp4Box("ilst", cmtBox)
        val metaPayload = ByteArrayOutputStream().apply {
            write(intBe(0)) // fullbox version + flags
            write(ilstBox)
        }.toByteArray()
        val metaBox = mp4Box("meta", metaPayload)
        val udtaBox = mp4Box("udta", metaBox)
        val moovBox = mp4Box("moov", udtaBox)
        val ftypBox = mp4Box("ftyp", "M4A ".toByteArray(StandardCharsets.US_ASCII))
        return ByteArrayOutputStream().apply {
            write(ftypBox)
            write(moovBox)
        }.toByteArray()
    }

    private fun mp4Box(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        return ByteArrayOutputStream().apply {
            write(intBe(size))
            write(type.toByteArray(StandardCharsets.ISO_8859_1))
            write(payload)
        }.toByteArray()
    }

    private fun intLe(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun intBe(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()

    @Test
    fun ranksArtistTracksByPlayCountThenAlbumTotalPlaysThenTrackNumber() {
        // Album A total plays = 8 + 5 + 5 + 2 = 20
        val a1 = sampleTrack(1L, "A1", album = "Album A", albumGuid = 100L, trackNr = 1, playCount = 8)
        val a2 = sampleTrack(2L, "A2", album = "Album A", albumGuid = 100L, trackNr = 2, playCount = 5)
        val a3 = sampleTrack(3L, "A3", album = "Album A", albumGuid = 100L, trackNr = 3, playCount = 5)
        val a4 = sampleTrack(4L, "A4", album = "Album A", albumGuid = 100L, trackNr = 4, playCount = 2)
        // Album B total plays = 5 + 5 = 10
        val b1 = sampleTrack(5L, "B1", album = "Album B", albumGuid = 200L, trackNr = 1, playCount = 5)
        val b2 = sampleTrack(6L, "B2", album = "Album B", albumGuid = 200L, trackNr = 2, playCount = 5)
        // Album C total plays = 0, disc/track ordering check
        val c2 = sampleTrack(7L, "C2", album = "Album C", albumGuid = 300L, discNr = 1, trackNr = 2, playCount = 0)
        val c1 = sampleTrack(8L, "C1", album = "Album C", albumGuid = 300L, discNr = 1, trackNr = 1, playCount = 0)
        val c3 = sampleTrack(9L, "C3", album = "Album C", albumGuid = 300L, discNr = 2, trackNr = 1, playCount = 0)

        val ranked = MediaDetailRepository.rankArtistTracks(listOf(b2, a3, c3, a4, b1, c2, a2, a1, c1))
        assertEquals(
            listOf("A1", "A2", "A3", "B1", "B2", "A4", "C1", "C2", "C3"),
            ranked.map { it.title }
        )
    }

    @Test
    fun classifiesArtistReleasesIntoAlbumEpSingleAndCompilation() {
        assertEquals(
            DetailArtistReleaseCategory.SINGLE,
            MediaDetailRepository.classifyReleaseCategory("爱很简单 - Single")
        )
        assertEquals(
            DetailArtistReleaseCategory.SINGLE,
            MediaDetailRepository.classifyReleaseCategory("Melody (Single)")
        )
        assertEquals(
            DetailArtistReleaseCategory.EP,
            MediaDetailRepository.classifyReleaseCategory("Soul Power - EP")
        )
        assertEquals(
            DetailArtistReleaseCategory.COMPILATION,
            MediaDetailRepository.classifyReleaseCategory("乐之路 新歌+精选")
        )
        assertEquals(
            DetailArtistReleaseCategory.COMPILATION,
            MediaDetailRepository.classifyReleaseCategory("Greatest Hits 1997-2003")
        )
        assertEquals(
            DetailArtistReleaseCategory.COMPILATION,
            MediaDetailRepository.classifyReleaseCategory("华语金曲夜", albumArtistName = "Various Artists")
        )
        assertEquals(
            DetailArtistReleaseCategory.COMPILATION,
            MediaDetailRepository.classifyReleaseCategory("年度热歌", isVariousArtists = true)
        )
        assertEquals(
            DetailArtistReleaseCategory.ALBUM,
            MediaDetailRepository.classifyReleaseCategory("黑色柳丁", albumArtistName = "陶喆")
        )
    }

    @Test
    fun halcyonPaletteKeepsMonochromeCoversNeutralEvenWithSmallColoredText() {
        // Simulated London Calling: ~82% B&W grey photo, ~9% green CALLING, ~7% pink LONDON, ~2% black
        val london = HalcyonPalette.analyzePixels(36, 36) { x, y ->
            when {
                y >= 33 -> 0xFF2E8B57.toInt() // green bottom text (~8.3%)
                x <= 2 && y < 30 -> 0xFFE57399.toInt() // pink left text (~6.9%)
                y == 0 && x < 24 -> 0xFF101010.toInt() // dark shadow
                else -> 0xFF7A7A7A.toInt() // B&W photo
            }
        }!!
        assertTrue(london.mostlyMonochrome)
        val lR = (london.color ushr 16) and 0xFF
        val lG = (london.color ushr 8) and 0xFF
        val lB = london.color and 0xFF
        assertTrue("Expected neutral charcoal, got RGB($lR,$lG,$lB)", kotlin.math.abs(lG - lR) <= 4 && kotlin.math.abs(lB - lR) <= 6)

        // Simulated neon-on-black cover: 70% pure black, 30% vivid blue -> stays chromatic blue
        val neon = HalcyonPalette.analyzePixels(36, 36) { _, y ->
            if (y < 11) 0xFF1E78FF.toInt() else 0xFF050505.toInt()
        }!!
        assertFalse(neon.mostlyMonochrome)
        val nB = neon.color and 0xFF
        val nR = (neon.color ushr 16) and 0xFF
        assertTrue("Expected blue to dominate, got R=$nR B=$nB", nB > nR + 100)
    }

    @Test
    fun pinsFavoritedArtistsToTopSortedAToZPreservingRestOrder() {
        fun artistRow(name: String) = LibraryBrowseItem(
            isGroup = true,
            title = name,
            subtitle = "",
            browsePath = "TOP:1,ITR:0,POS:0|PGUID:1;PTYPE:4;",
            containerType = 4
        )
        val raw = listOf(
            artistRow("The Clash"),
            artistRow("Radiohead"),
            artistRow("Adele"),
            artistRow("Coldplay"),
            artistRow("周杰伦"),
            artistRow("陶喆")
        )
        val favs = setOf(
            FavoriteArtistStore.normalizeKey("The Clash"),
            FavoriteArtistStore.normalizeKey("Adele"),
            FavoriteArtistStore.normalizeKey("周杰伦")
        )
        val pinned = FavoriteArtistStore.pinFavoritesToTop(raw, favs)
        assertEquals(
            listOf("Adele", "The Clash", "周杰伦", "Radiohead", "Coldplay", "陶喆"),
            pinned.map { it.title }
        )
    }

    private fun sampleTrack(
        guid: Long,
        title: String,
        artist: String = "Artist",
        album: String = "Album",
        albumGuid: Long = 10L,
        trackNr: Int = 1,
        discNr: Int = 1,
        durationMs: Long = 180_000L,
        fileTime: Long = 0L,
        playCount: Int = 0
    ) = DetailTrack(
        guid = guid,
        title = title,
        artist = artist,
        album = album,
        albumGuid = albumGuid,
        artistGuid = 20L,
        filePath = "/music/$title.flac",
        coverPath = null,
        durationMs = durationMs,
        trackNr = trackNr,
        discNr = discNr,
        fileTime = fileTime,
        genre = "Pop",
        formatUid = "FMT<flac>",
        format = "0 2 16 44100 3",
        playMediaId = "PGUID:10;PTYPE:5;EGUID:$guid!",
        containerType = 5,
        containerGuid = 10L,
        playCount = playCount
    )
}
