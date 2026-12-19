package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartSortTest {
    @Test
    fun folderChartsRankOnlyFoldersByArtistAndKeepSongMatches() {
        val chart = ChartSortData.parse("chart", "3. A - Hit\n1. The B - Other\n2. A - Another\n4. B - Last")
        val a = LibraryBrowseItem(false, "Hit", "A")
        val b = LibraryBrowseItem(false, "Unlisted", "B")
        val b2 = LibraryBrowseItem(false, "Second", "B")
        val other = LibraryBrowseItem(false, "Other", "Unknown")
        val folderA = LibraryBrowseItem(true, "A")
        val folderB = LibraryBrowseItem(true, "B")
        val index = BrowseIndex(listOf(folderA, other, a, b, folderB, b2))
        val sort = BrowseIndex.Sort(BrowseSortMode.CHART_ASC, chart, chartByArtist = true)
        assertEquals(listOf(folderB, folderA, other, a, b, b2), index.ordered(sort))
        assertEquals(listOf(folderA, folderB, a, other, b, b2), index.ordered(sort.copy(mode = BrowseSortMode.CHART_DESC)))
        val songs = BrowseIndex(listOf(a, b, other, b2))
        assertEquals(songs.ordered(sort.copy(chartByArtist = false)), songs.ordered(sort))
        assertEquals(songs.items, songs.ordered(sort.copy(chart = ChartSortData.parse("artists", "1. B\n2. A"))))
    }

    @Test
    fun numberedArtistListRanksSubfoldersOnlyInFolderScope() {
        val a = LibraryBrowseItem(true, "甲")
        val b = LibraryBrowseItem(true, "乙")
        val level = BrowseLevel("目录", "TOP:8,ITR:0,POS:0|TYPE:9,GUID:5", listOf(a,b))
        assertTrue(ChartBindingScope.isFolder(QueueTab.PLAYLISTS, level))
        assertTrue(!ChartBindingScope.isFolder(QueueTab.RATINGS, level))
        assertTrue(!ChartBindingScope.isFolder(QueueTab.PLAYLISTS, BrowseLevel("歌单", "TYPE:2,GUID:5")))
        val chart = ChartSortData.parse("artists", "1. 乙\n2、甲")
        assertEquals(listOf(b, a), BrowseIndex(level.items).ordered(
            BrowseIndex.Sort(BrowseSortMode.CHART_ASC, chart, chartByArtist = true)))
    }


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

    @Test
    fun canonicalScopeUsesSignedGuidAndStableContainerIdentity() {
        val tab = QueueTab.PLAYLISTS
        val path = "TYPE:4,GUID:11|TYPE:2,GUID:4294967295,POS:7"
        val group = LibraryBrowseItem(true, "A", browsePath = path, containerType = 2, containerGuid = -1)
        assertEquals(2 to 4294967295L, ChartBindingScope.parseTypeGuidFromPath(path))
        assertEquals("container:2:-1", ChartBindingScope.forGroup(tab, group))
        assertEquals(ChartBindingScope.forGroup(tab, group), ChartBindingScope.forLevel(tab, BrowseLevel("A", path)))
        assertEquals("bpm:$path", ChartBindingScope.forGroup(QueueTab.BPM, group))
        for (type in listOf(6, 19, 20, 27)) {
            assertEquals("container:$type:0", ChartBindingScope.canonicalScopeKey(tab, path, type, 123))
        }
        assertEquals("path:A|TYPE:2,GUID:0", ChartBindingScope.canonicalScopeKey(tab, "A,POS:1|TYPE:2,GUID:0,POS:2"))
        assertEquals("global", ChartBindingScope.forLevel(tab, BrowseLevel("root", null, listOf(group))))
    }

    @Test
    fun mixedChartAcceptsBomRatingsTabsAndReversedSongs() {
        val chart = ChartSortData.parse("mixed", "\uFEFF1. Lady Gaga - Poker Face ★4.5\r\n" +
            "2、晴天 - 周杰伦\r\n3.14 stray - line\n4. 说明行\n5) A\tB\n6. X – Y (2001)")
        assertEquals(listOf(1, 2, 5, 6), chart.entries.map { it.rank })
        assertEquals(listOf(0, 0, 0, 2001), chart.entries.map { it.year })
        assertEquals("Poker Face", chart.entries.first().album)
        assertEquals(2, chart.rankForTrack("周杰伦", "晴天"))
        assertEquals(5, chart.rankForTrack("A", "B"))
        assertTrue(chart.hasYearlessEntries)
    }

    @Test
    fun exactSongWinsOverReversedAndStrippedMatchesAndAmbiguousTitlesAreIgnored() {
        val chart = ChartSortData.parse("songs", "1. Song - Singer\n2. Singer - Song\n" +
            "3. Singer - Song (Live)\n4. Other - Song\n5. Artist - Title [Remix]")
        assertEquals(2, chart.rankForTrack("Singer", "Song"))
        assertEquals(3, chart.rankForTrack("Singer", "Song (Live)"))
        assertEquals(5, chart.rankForTrack("Artist", "Title (feat. Guest) [2020]"))
        assertEquals(null, chart.rankForTrack("Unknown", "Song"))
        assertEquals(5, chart.rankForTrack("Unknown", "Title [Remix]"))
    }

    @Test
    fun songChartNeverPromotesUnlistedAlbumMates() {
        val chart = ChartSortData.parse("hits", "1. Michael Jackson - Thriller (1982)\n2. Gaga - Poker Face")
        val billie = track("Billie Jean", "Michael Jackson", "Thriller", 1)
        val thriller = track("Thriller", "Michael Jackson", "Thriller", 2)
        val poker = track("Poker Face", "Gaga", "The Fame")
        val items = listOf(billie, poker, thriller)
        assertEquals(listOf(thriller, poker, billie), sortBrowseItemsByChart(items, chart, false, items))
        assertEquals(listOf(poker, thriller, billie), sortBrowseItemsByChart(items, chart, true, items))
        val album = ChartSortData.parse("album", "1. Michael Jackson - Thriller (1982)")
        assertEquals(listOf(billie, thriller, poker), sortBrowseItemsByChart(items, album, false, items.reversed()))
    }

    private fun withCharts(test: (java.io.File, ChartRepository) -> Unit) {
        val dir = java.nio.file.Files.createTempDirectory("chart-test").toFile()
        try {
            test(dir, ChartRepository(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun repositoryRestartsDeduplicatesAndDeletesAllReferences() = withCharts { dir, repo ->
        val key = "A\"\\\n\r\t\u0001"
        val a = repo.importAndBind(key, key, "1. Artist - Title", 1)!!.first
        val b = repo.importAndBind("B", "B", "1. X - Y", 2)!!.first
        val copy = repo.importAndBind("C", key, "1. Artist - Title", 3)!!.first
        assertEquals(a.id, copy.id)
        assertEquals(64, copy.contentHash.length)
        assertEquals(2, repo.peekSnapshot().charts.size)
        val restarted = ChartRepository(dir)
        assertEquals(repo.peekSnapshot(), restarted.loadIndex())
        assertEquals(1, restarted.loadChartData(a.id)?.rankForTrack("Artist", "Title"))
        assertTrue(restarted.unbind(key))
        assertEquals(b.id, restarted.peekSnapshot().bindings["B"])
        assertTrue(dir.resolve("chart_" + a.id + ".txt").isFile)
        assertEquals(copy, restarted.bindExisting("D", a.id))
        assertEquals(2, restarted.peekSnapshot().bindingCount(a.id))
        assertTrue(restarted.deleteChart(a.id))
        assertEquals(null, restarted.peekParsedChart(a.id))
        assertTrue(!dir.resolve("chart_" + a.id + ".txt").exists())
        assertEquals(mapOf("B" to b.id), ChartRepository(dir).loadIndex().bindings)
        assertTrue(dir.listFiles()!!.none { ".tmp." in it.name })
    }

    @Test
    fun invalidIndexAndFailedIndexWriteDoNotPublishBindings() = withCharts { dir, repo ->
        val file = dir.resolve("index.json")
        file.writeText("""{"version":1,"charts":[],"bindings":{"missing":"bad"}}""")
        assertTrue(repo.loadIndex().bindings.isEmpty())
        file.writeText("{broken")
        assertEquals(ChartIndexSnapshot(), repo.loadIndex())
        assertTrue(file.delete() && file.mkdir())
        file.resolve("block").writeText("keep")
        assertTrue(runCatching { repo.importAndBind("A", "A", "1. X - Y") }.isFailure)
        assertEquals(ChartIndexSnapshot(), repo.peekSnapshot())
        assertTrue(dir.listFiles()!!.none { ".tmp." in it.name })
    }

    @Test
    fun stackInheritanceStopsBeforeGlobalAndChildOverridesParent() = withCharts { _, repo ->
        val tab = QueueTab.PLAYLISTS
        val root = BrowseLevel("root", null)
        val parent = BrowseLevel("Folder", "A")
        val child = BrowseLevel("List", "B")
        val global = repo.importAndBind("global", "G", "1. G - X")!!.first
        fun resolve(vararg levels: BrowseLevel) = repo.resolveBindingForStack(tab, levels.toList())
        assertEquals(global, resolve()?.record)
        assertEquals(global, resolve(root)?.record)
        assertEquals(null, resolve(root, parent))
        val own = repo.importAndBind("path:A", "A", "1. A - X")!!.first
        assertEquals(ResolvedChartBinding(own, "path:A", true, "Folder"), resolve(root, parent, child))
        repo.bindExisting("path:B", global.id)
        assertEquals(ResolvedChartBinding(global, "path:B", false), resolve(root, parent, child))
        assertEquals(own, resolve(root, parent)?.record)
    }

    @Test
    fun scopeModesRoundTripResolveAndEvictLeastRecentlyUpdated() {
        val key = "path:A|:,=\n+%目录"
        val codec = ScopeSortModeCodec
        val modes = codec.decode(codec.encode(linkedMapOf(key to BrowseSortMode.CHART_ASC, "B" to BrowseSortMode.CHART_DESC)))
        fun effective(scope: String, bound: Boolean, tracks: Boolean = true) = codec.resolveEffectiveMode(
            QueueTab.PLAYLISTS, scope, modes[scope], BrowseSortMode.CHART_DESC, BrowseSortMode.TITLE_ASC, bound, tracks
        )
        assertEquals(BrowseSortMode.CHART_ASC, effective(key, true))
        assertEquals(BrowseSortMode.CHART_DESC, effective("B", true))
        assertEquals(BrowseSortMode.TITLE_ASC, effective("C", false))
        assertEquals(BrowseSortMode.NEUTRON_DEFAULT, effective(key, true, false))
        codec.putBounded(modes, key, BrowseSortMode.CHART_ASC)
        repeat(199) { codec.putBounded(modes, it.toString(), BrowseSortMode.TITLE_DESC) }
        assertEquals(200, modes.size)
        assertTrue(key in modes && "B" !in modes)
    }

    @Test
    fun artistNameDoesNotFalseMatchUnrelatedTrackTitle() {
        val chart = ChartSortData.parse("tracks", "1. Uru - Kamihitoe\n2、晴天 - 周杰伦")
        assertEquals(1, chart.rankForTrack("Uru", "Kamihitoe"))
        assertEquals(2, chart.rankForTrack("周杰伦", "晴天"))
        // An unrelated song whose title happens to equal another chart entry's artist name must NOT match.
        assertEquals(null, chart.rankForTrack("Amanati", "Uru"))
        assertEquals(null, chart.rankForTrack("Other Artist", "晴天"))
    }

    @Test
    fun nestedSemicolonPathUsesLeafSegmentGuid() {
        val nested = "TOP:8,ITR:0,POS:0|TYPE:9,GUID:111;TYPE:9,GUID:222"
        assertEquals(9 to 222L, ChartBindingScope.parseTypeGuidFromPath(nested))
        assertEquals(
            "container:9:222",
            ChartBindingScope.canonicalScopeKey(QueueTab.PLAYLISTS, nested)
        )
    }
}
