package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BpmTest {
    @Test fun bpmSortIsOnlyOfferedOnTheBpmTab() {
        for (tab in QueueTab.entries) {
            assertEquals(tab == QueueTab.BPM, BrowseSortMode.BPM_ASC.availableIn(tab))
            assertEquals(tab == QueueTab.BPM, BrowseSortMode.BPM_DESC.availableIn(tab))
            assertEquals(true, BrowseSortMode.TITLE_ASC.availableIn(tab))
        }
    }

    private val songs = listOf(0, 128, 90, 120, 128).mapIndexed { index, bpm ->
        LibraryBrowseItem(false, "Song $index", guid = -(index + 1L), bpm = bpm)
    }

    @Test fun ordersNumericallyAndLeavesUnknownLastInBothDirections() {
        val index = BrowseIndex(songs)
        fun order(mode: BrowseSortMode) = index.ordered(BrowseIndex.Sort(mode)).map { it.guid }
        assertEquals(listOf(-3L, -4L, -2L, -5L, -1L), order(BrowseSortMode.BPM_ASC))
        assertEquals(listOf(-2L, -5L, -4L, -3L, -1L), order(BrowseSortMode.BPM_DESC))
    }

    @Test fun filtersInclusivelyAndCombinesWithSearch() {
        val index = BrowseIndex(songs)
        val ordered = index.ordered(BrowseIndex.Sort(BrowseSortMode.BPM_ASC))
        assertEquals(listOf(90, 120), ordered.filter(BpmFilter(90, 120)::matches).map { it.bpm })
        assertEquals(-5L, index.filter(ordered, "Song 4").single(BpmFilter(128, 128)::matches).guid)
        assertFalse(BpmFilter(1, 255).matches(songs.first()))
        assertFalse(BpmFilter(1, 255).matches(songs.last().copy(isGroup = true)))
    }

    @Test fun groupsShowOnlySceneNamesAndCountsWithUnknownLast() {
        val groups = BpmCatalog.groups(songs.groupingBy { it.bpm }.eachCount())
        assertEquals(groups.size, groups.distinctBy { it.browsePath }.size)
        assertEquals(listOf("全部歌曲", "睡觉", "学习", "运动", "工作", "骑车", "未分析"), groups.map { it.title })
        val regular = groups.filter { BpmCatalog.scene(it.browsePath) == null }
        assertEquals(listOf("bpm:all", "bpm:0"), regular.map { it.browsePath })
        assertEquals(listOf("5 首", "1 首"), regular.map { it.subtitle })
        assertEquals("未分析", BpmCatalog.groups(mapOf(0 to 23)).last().title)
        assertEquals("BPM", QueueTab.entries[QueueTab.GENRES.ordinal + 1].label)
    }

    @Test fun scenesIncludeBothEndpointsAndCountOverlappingSongsIndependently() {
        val tempos = listOf(0, 1, 59, 60, 70, 71, 90, 100, 101, 120, 120, 150, 151, 180, 181)
        val ids = tempos.indices.map { it.toLong() + 1 }
        val bpms = ids.zip(tempos).toMap().filterValues { it > 0 }
        val groups = BpmCatalog.groups(tempos.groupingBy { it }.eachCount()).associateBy { it.title }
        fun check(title: String, expected: List<Int>) {
            val group = groups.getValue(title)
            assertEquals("${expected.size} 首", group.subtitle)
            val tracks = BpmCatalog.tracksFor(group.browsePath, ids, bpms)
            assertEquals(expected, tracks.map { bpms[it] })
        }
        check("睡觉", listOf(1, 59, 60, 70))
        check("学习", listOf(60, 70, 71, 90, 100))
        check("运动", listOf(120, 120, 150, 151, 180))
        check("工作", listOf(90, 100, 101, 120, 120))
        check("骑车", listOf(100, 101, 120, 120, 150))
        assertEquals(ids, BpmCatalog.tracksFor(BpmCatalog.ALL, ids, bpms))
        assertEquals(listOf(1L), BpmCatalog.tracksFor("bpm:0", ids, bpms))
        assertEquals(listOf(10L, 11L), BpmCatalog.tracksFor("bpm:120", ids, bpms))
    }

    @Test fun emptyScenesStaySearchableWithoutIncludingUnanalyzedSongs() {
        val groups = BpmCatalog.groups(mapOf(0 to 2))
        val work = BrowseIndex(groups).filter(groups, "工作").single()
        assertEquals("0 首", work.subtitle)
        assertEquals(emptyList<Long>(), BpmCatalog.tracksFor(work.browsePath, listOf(1L, 2L), emptyMap()))
    }
}
