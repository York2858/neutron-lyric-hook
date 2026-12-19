package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LargeLibraryTest {
    @Test
    fun joinOrderIsIndependentOfFileTimeAndKeepsMissingTracksLast() {
        val items = (1L..5L).map { LibraryBrowseItem(false, "Track $it", guid = it, fileTime = it) }
        var reads = 0
        val index = BrowseIndex(items) {
            reads++
            mapOf(1L to 20L, 2L to 10L, 3L to 20L, 4L to 0L)
        }
        fun order(mode: BrowseSortMode) = index.ordered(BrowseIndex.Sort(mode)).map { it.guid }
        assertEquals(listOf(5L, 4L, 3L, 2L, 1L), order(BrowseSortMode.DATE_DESC))
        assertEquals(0, reads)
        assertEquals(listOf(1L, 3L, 2L, 4L, 5L), order(BrowseSortMode.JOINED_DESC))
        assertEquals(listOf(2L, 1L, 3L, 4L, 5L), order(BrowseSortMode.JOINED_ASC))
        assertEquals(1, reads)
        for (tab in QueueTab.entries) {
            assertEquals(tab == QueueTab.PLAYLISTS || tab == QueueTab.RATINGS,
                BrowseSortMode.JOINED_DESC.availableIn(tab))
        }
    }

    @Test
    fun sortsAndSearchesTenThousandSongsWithoutLosingThePlaybackOrder() {
        val items = (1L..10_000L).map { guid ->
            LibraryBrowseItem(
                isGroup = false,
                title = "歌曲 ${guid.toString().padStart(5, '0')}",
                subtitle = if (guid % 10 == 0L) "The Cure" else "Artist",
                album = if (guid % 10 == 0L) "Disintegration" else "Album",
                filePath = "/music/track-$guid.flac",
                trackNr = guid.toInt(),
                playMediaId = "PGUID:19;PTYPE:19;EGUID:$guid!",
                guid = guid,
                containerType = 19,
                containerGuid = 19L
            )
        }.shuffled(Random(42))
        val index = BrowseIndex(items)
        val titleSort = BrowseIndex.Sort(BrowseSortMode.TITLE_ASC)

        val ordered = index.ordered(titleSort)
        assertEquals((1L..10_000L).toList(), ordered.map { it.guid })
        assertSame(ordered, index.ordered(titleSort))
        assertSame(ordered, index.filter(ordered, " "))
        val found = index.filter(ordered, "THE cure track-100")
        assertEquals(listOf(100L, 1000L, 10_000L), found.map { it.guid })
        assertTrue(index.filter(ordered, "missing").isEmpty())

        val plan = checkNotNull(BrowseQueueOrderPlanner.buildBrowsePlayOrderPlan(ordered, found.first(), titleSort.mode))
        assertEquals(100L, plan.clickedGuid)
        assertEquals(10_000, plan.desiredGuids.size)
        assertEquals(ordered.map { it.guid }, plan.desiredGuids)

        val chart = ChartSortData.parse("example.txt", "1. The Cure - Disintegration (1989)")
        val chartSort = BrowseIndex.Sort(BrowseSortMode.CHART_ASC, chart, BrowseSortMode.TITLE_ASC)
        val byChart = index.ordered(chartSort)
        assertEquals((10L..10_000L step 10).toList(), byChart.take(1_000).map { it.guid })
        assertEquals(1L, byChart[1_000].guid)
        assertEquals(byChart.filter { it.guid % 10 == 0L }.map { it.guid }, index.filter(byChart, "the cure").map { it.guid })
    }

    @Test
    fun sendsOneBatchForTenThousandSongsAndValidatesTheReadback() {
        val initial = (1L..10_000L).toList()
        val desired = initial.asReversed()
        var live = LiveActiveQueue(19L, 19, false, 100L, 99, initial)
        var batches = 0
        val outcome = BrowseQueueOrderPlanner.applyLinearOrder(
            desiredGuids = desired,
            expectedType = 19,
            expectedGuid = 19L,
            currentQueueProvider = { live },
            containerCheck = { Triple(19L, 19, false) },
            isCancelled = { false },
            moveBatch = { expected, moves ->
                batches++
                assertSame(live, expected)
                assertEquals(9_999, moves.size)
                assertTrue(moves.all { it.fromGuid != it.toGuid })
                live = expected.copy(currentIndex = 9_900, guids = desired)
                true
            }
        )

        assertEquals(LinearReorderOutcome.REORDERED_LIS, outcome)
        assertEquals(1, batches)
        assertEquals(desired, live.guids)
        assertEquals(100L, live.guids[live.currentIndex])
    }

    @Test
    fun numericSortsKeepGroupsFirstAndBreakTiesByTitle() {
        val items = listOf(
            LibraryBrowseItem(false, "B", fileTime = 123, durationSec = 30),
            LibraryBrowseItem(true, "Group"),
            LibraryBrowseItem(false, "A", fileTime = 123, durationSec = 30),
            LibraryBrowseItem(false, "Unknown"),
            LibraryBrowseItem(false, "C", fileTime = 100, durationSec = 20)
        )
        val index = BrowseIndex(items)
        for (mode in listOf(BrowseSortMode.DATE_ASC, BrowseSortMode.DURATION_ASC)) {
            val ordered = index.ordered(BrowseIndex.Sort(mode))
            assertEquals(listOf("Group", "C", "A", "B", "Unknown"), ordered.map { it.title })
        }
        for (mode in listOf(BrowseSortMode.DATE_DESC, BrowseSortMode.DURATION_DESC)) {
            val ordered = index.ordered(BrowseIndex.Sort(mode))
            assertEquals(listOf("Group", "A", "B", "C", "Unknown"), ordered.map { it.title })
        }
    }
}
