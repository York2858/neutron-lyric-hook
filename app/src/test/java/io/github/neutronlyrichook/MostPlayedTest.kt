package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MostPlayedTest {
    @Test
    fun playlistRootPinsBuiltInsAndKeepsUserPlaylistsSortable() {
        val custom = LibraryBrowseItem(true, "榜单", browsePath = "custom", containerType = 2)
        val folder = LibraryBrowseItem(true, "所有文件夹", browsePath = "TOP:8,ITR:0,POS:0|TYPE:9,GUID:0")
        val recent = LibraryBrowseItem(true, "Recent", browsePath = "recent", containerType = 19)
        val a = custom.copy(title = "A", browsePath = "a")
        val b = custom.copy(title = "B", browsePath = "b")
        val root = PlaylistRoot.build(listOf(b, recent, custom, folder, a, recent.copy(containerType = 27)))
        val index = BrowseIndex(root, PlaylistRoot.PINNED)
        for (mode in BrowseSortMode.entries) {
            val ordered = index.ordered(BrowseIndex.Sort(mode))
            assertEquals(listOf("音乐回忆", "所有歌曲", "所有文件夹", "榜单", "最近添加"), ordered.take(PlaylistRoot.PINNED).map { it.title })
            assertEquals(listOf(PlaylistRoot.MEMORIES, PlaylistRoot.ALL, folder.browsePath, PlaylistRoot.CHART, recent.browsePath),
                ordered.take(PlaylistRoot.PINNED).map { it.browsePath })
            assertEquals(8, ordered.size)
            assertEquals(listOf(PlaylistRoot.CHART, "custom"), index.filter(ordered, "榜单").map { it.browsePath })
        }
        assertEquals(listOf(a, custom, b), index.ordered(BrowseIndex.Sort(BrowseSortMode.NEUTRON_REVERSE)).drop(PlaylistRoot.PINNED))
        assertEquals(PlaylistRoot.PINNED, PlaylistRoot.build(emptyList()).size)
    }

    @Test
    fun playCountTabFollowsRatings() {
        assertEquals(QueueTab.MOST_PLAYED, QueueTab.entries[QueueTab.RATINGS.ordinal + 1])
        assertEquals("榜单", QueueTab.MOST_PLAYED.label)
    }

    @Test
    fun keepsDatabaseRankingAndPlaysFromMostPlayedRatherThanCachedFolder() {
        val counts = linkedMapOf(42L to 123L, 7L to 10L, 8L to 10L)
        val details = listOf(7L, 8L, 42L).associateWith { guid ->
            QueueTrackItem(guid, "Song", "Artist $guid", "Album", mediaId = "PGUID:12;PTYPE:9;EGUID:$guid;EPRGR:0!")
        }

        val items = NeutronLibraryBrowser.mostPlayedItems(counts, details, currentGuid = 7L)

        assertEquals(listOf(42L, 7L, 8L), items.map { it.guid })
        assertEquals(listOf(123L, 10L, 10L), items.map { it.playCount })
        assertFalse(items.first().isCurrent)
        assertTrue(items[1].isCurrent)
        assertEquals("PGUID:0;PTYPE:27;EGUID:7;EPRGR:0!", items[1].playMediaId)
        val plan = BrowseQueueOrderPlanner.buildBrowsePlayOrderPlan(items, items[1], BrowseSortMode.NEUTRON_DEFAULT)
        assertEquals(listOf(42L, 7L, 8L), plan?.desiredGuids)
    }

    @Test
    fun skipsDeletedAndPlaceholderTracksAndRefreshesCountsWithCachedDetails() {
        val details = mapOf(
            2L to QueueTrackItem(2L, "加载中...", "", ""),
            3L to QueueTrackItem(3L, "Song", "Artist", "Album")
        )
        val counts = linkedMapOf(1L to 10L, 2L to 5L, 3L to 2L)
        val initial = NeutronLibraryBrowser.mostPlayedItems(counts, details, 0L)
        counts[3L] = 3L
        val refreshed = NeutronLibraryBrowser.mostPlayedItems(counts, details, 0L)

        assertEquals(2L, initial.single().playCount)
        assertEquals(3L, refreshed.single().playCount)
    }
}
