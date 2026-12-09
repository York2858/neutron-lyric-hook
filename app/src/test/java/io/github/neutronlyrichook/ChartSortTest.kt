package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartSortTest {

    private val sampleChart = """
        1. Talking Heads – Remain in Light (1980) ★4.25 73000 人评分
           https://rateyourmusic.com/release/album/talking-heads/remain-in-light/
        2. The Cure – Disintegration (1989) ★4.26 63000 人评分
           https://rateyourmusic.com/release/album/the-cure/disintegration/
        3. Joy Division – Unknown Pleasures (1979) ★4.10 71000 人评分
    """.trimIndent()

    private fun track(
        title: String,
        artist: String,
        album: String,
        trackNr: Int = 0,
        discNr: Int = 0,
        guid: Long = 0L
    ) = LibraryBrowseItem(
        isGroup = false,
        title = title,
        subtitle = artist,
        album = album,
        guid = guid,
        trackNr = trackNr,
        discNr = discNr
    )

    @Test
    fun parsesAlbumRowsAndIgnoresUrls() {
        val chart = ChartSortData.parse("rym.txt", sampleChart)
        assertEquals(3, chart.entries.size)
        assertEquals(1, chart.entries[0].rank)
        assertEquals("Talking Heads", chart.entries[0].artist)
        assertEquals("Remain in Light", chart.entries[0].album)
        assertEquals(1980, chart.entries[0].year)
        assertEquals(2, chart.entries[1].rank)
    }

    @Test
    fun parsesHyphenSeparatorAndOrdinalMarker() {
        val chart = ChartSortData.parse("x.txt", "12、Björk - Homogenic (1997) ★4.2")
        assertEquals(1, chart.entries.size)
        assertEquals(12, chart.entries[0].rank)
        assertEquals("Björk", chart.entries[0].artist)
        assertEquals("Homogenic", chart.entries[0].album)
    }

    @Test
    fun emptyTextYieldsEmptyChart() {
        assertTrue(ChartSortData.parse("x", "no chart here").isEmpty)
        assertTrue(ChartSortData.parse("x", "").isEmpty)
    }

    @Test
    fun matchesIgnoringCasePunctuationAndAmpersand() {
        val chart = ChartSortData.parse(
            "x",
            "1. Siouxsie & The Banshees – Juju (1981) ★4.0"
        )
        assertEquals(1, chart.rankFor("siouxsie and the banshees", "Juju"))
        assertEquals(1, chart.rankFor("Siouxsie & the Banshees", "JUJU"))

        // Direct key equivalence: ampersand, case, punctuation and leading "The".
        assertEquals(
            chartAlbumKey("Siouxsie & The Banshees", "Juju"),
            chartAlbumKey("SIOUXSIE AND THE BANSHEES", "Juju")
        )
        assertEquals(
            chartAlbumKey("The Cure", "Pornography"),
            chartAlbumKey("Cure", "Pornography")
        )
    }

    @Test
    fun stripsEditionSuffixWhenMatchingAlbum() {
        val chart = ChartSortData.parse("x", "1. The Cure – Disintegration (1989)")
        assertEquals(1, chart.rankFor("The Cure", "Disintegration (Deluxe Edition)"))
        assertEquals(1, chart.rankFor("The Cure", "Disintegration [2010 Remaster]"))
    }

    @Test
    fun fallsBackToUniqueAlbumTitle() {
        val chart = ChartSortData.parse(
            "x",
            "1. Talking Heads – Remain in Light (1980)\n2. The Cure – Disintegration (1989)"
        )
        assertEquals(1, chart.rankFor("Talking Heads Tribute Band", "Remain in Light"))
        // Duplicated album titles are ambiguous and must not be matched by title alone.
        val duplicated = ChartSortData.parse(
            "x",
            "1. Artist A – Same Title (2001)\n2. Artist B – Same Title (2002)"
        )
        assertEquals(null, duplicated.rankFor("Artist C", "Same Title"))
    }

    @Test
    fun chartAscendingOrdersAlbumsByRankThenTrackNumber() {
        val chart = ChartSortData.parse("x", "1. Artist B – Second (2000)\n2. Artist A – First (1999)")
        val items = listOf(
            track("B2", "Artist B", "Second", trackNr = 2),
            track("A2", "Artist A", "First", trackNr = 2),
            track("B1", "Artist B", "Second", trackNr = 1),
            track("A1", "Artist A", "First", trackNr = 1)
        )
        val sorted = sortBrowseItemsByChart(items, chart, descending = false, fallbackSorted = items)
        assertEquals(listOf("B1", "B2", "A1", "A2"), sorted.map { it.title })
    }

    @Test
    fun chartDescendingReversesAlbumsButKeepsTrackOrder() {
        val chart = ChartSortData.parse("x", "1. Artist B – Second (2000)\n2. Artist A – First (1999)")
        val items = listOf(
            track("B1", "Artist B", "Second", trackNr = 1),
            track("A2", "Artist A", "First", trackNr = 2),
            track("B2", "Artist B", "Second", trackNr = 2),
            track("A1", "Artist A", "First", trackNr = 1)
        )
        val sorted = sortBrowseItemsByChart(items, chart, descending = true, fallbackSorted = items)
        assertEquals(listOf("A1", "A2", "B1", "B2"), sorted.map { it.title })
    }

    @Test
    fun unmatchedTracksFollowFallbackOrderAtTheEnd() {
        val chart = ChartSortData.parse("x", "1. Artist A – First (1999)")
        val charted = track("A1", "Artist A", "First", trackNr = 1)
        val unknown1 = track("Z1", "Nobody", "Other", trackNr = 1)
        val unknown2 = track("Z0", "Nobody", "Other", trackNr = 0)
        val items = listOf(unknown1, charted, unknown2)
        val fallback = listOf(unknown2, unknown1, charted)
        val sorted = sortBrowseItemsByChart(items, chart, descending = false, fallbackSorted = fallback)
        assertEquals(listOf("A1", "Z0", "Z1"), sorted.map { it.title })
    }

    @Test
    fun filterAndSortBrowseItemsAppliesChartMode() {
        val chart = ChartSortData.parse("x", "1. Artist B – Second (2000)\n2. Artist A – First (1999)")
        val items = listOf(
            track("A1", "Artist A", "First", trackNr = 1),
            track("B1", "Artist B", "Second", trackNr = 1),
            track("U1", "Unknown", "Elsewhere", trackNr = 1)
        )
        val asc = sortBrowseItemsByChart(items, chart, descending = false, fallbackSorted = items)
        assertEquals(listOf("B1", "A1", "U1"), asc.map { it.title })

        val desc = sortBrowseItemsByChart(
            items,
            chart,
            descending = true,
            fallbackSorted = items.sortedBy { it.title }
        )
        assertEquals(listOf("A1", "B1", "U1"), desc.map { it.title })

        // Without an imported chart the resolver path degrades to the fallback sort.
        val noChart = sortBrowseItemsByChart(
            items,
            ChartSortData.EMPTY,
            descending = false,
            fallbackSorted = items.sortedBy { it.title }
        )
        assertEquals(listOf("A1", "B1", "U1"), noChart.map { it.title })
    }

    @Test
    fun decodeTextStripsUtf8Bom() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "1. A – B (2000)".toByteArray(Charsets.UTF_8)
        assertEquals("1. A – B (2000)", ChartRankStore.decodeText(bytes))
    }
}
