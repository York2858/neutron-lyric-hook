package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryScanSourceTest {
    @Test
    fun waitingOnlyAppliesWhileCountsHaveNotChanged() {
        val reading = PlaybackStateStore.LibraryScanProgress(0, 1, 12L)
        val waiting = reading.copy(idleSeconds = 30)
        assertTrue(!reading.copy(idleSeconds = 29).waiting)
        assertTrue(waiting.waiting)
        assertTrue(waiting.sameCounts(reading))
        assertTrue(!waiting.sameCounts(reading.copy(scannedFiles = 13L)))
        val done = waiting.copy(completedSources = 1)
        assertTrue(done.finished && !done.waiting && !waiting.sameCounts(done))
    }

    @Test
    fun scanDefersOnlyLatestOrderForEachPlaylist() {
        val saved = mutableListOf<Int>()
        LibrarySnapshot.beginScan()
        try {
            LibrarySnapshot.persistOrder(2, 7) { saved.add(1) }
            LibrarySnapshot.persistOrder(2, 7) { saved.add(2) }
            LibrarySnapshot.persistOrder(7, 7) { saved.add(3) }
            assertTrue(saved.isEmpty())
        } finally {
            LibrarySnapshot.endScan()
        }
        LibrarySnapshot.persistOrder(2, 7) { saved.add(4) }
        assertEquals(listOf(2, 3, 4), saved)
    }

    @Test
    fun tagRefreshUsesCatalogSecondsThenTracksBothSizeAndSubsecondTime() {
        val before = TrackStamp(1_000L, 20_540L)
        assertTrue(!before.needsReload(null, 20L))
        assertTrue(before.needsReload(null, 19L))
        assertTrue(before.needsReload(null, 21L))
        assertTrue(!before.needsReload(before, 19L))
        assertTrue(before.copy(size = 1_001).needsReload(before, 20L))
        assertTrue(before.copy(modified = 20_730).needsReload(before, 20L))
    }

    @Test
    fun tagCheckKeepsRefreshBusyAndReportsTagOnlyChangesAndFailures() {
        val checking = PlaybackStateStore.LibraryScanProgress(1, 1, incremental = true, checkingTags = true)
        assertTrue(!checking.finished)
        assertEquals(null, checking.percent)
        assertTrue(!checking.sameCounts(checking.copy(checkedFiles = 512)))
        val finished = checking.copy(checkingTags = false, checkedFiles = 100, updatedTags = 1)
        assertTrue(finished.hasChanges)
        assertEquals("刷新完成", finished.status)
        assertEquals("部分标签未能刷新", finished.copy(failedTags = 1).status)
        assertTrue(finished.copy(incomplete = true).needsRetry)
    }

    @Test
    fun refreshWithoutChangesIsNotAnErrorOrAZeroFileScan() {
        val progress = PlaybackStateStore.LibraryScanProgress(0, 1, incremental = true)
        assertEquals("正在增量刷新", progress.status)
        val finished = progress.copy(completedSources = 1)
        assertTrue(finished.finished)
        assertEquals("未检测到变化", finished.status)
        assertEquals("刷新完成", finished.copy(changedSources = 1).status)
        assertEquals("扫描完成", finished.copy(incremental = false).status)
    }

    private val first = LibraryScanSource(1L, "First", listOf(LibraryScanSource.Root(11L, "/music/first")))
    private val second = LibraryScanSource(2L, "Second", listOf(LibraryScanSource.Root(22L, "/music/second")))
    private val sources = listOf(first, second)

    private fun track(guid: Long, path: String? = null) =
        LibraryBrowseItem(isGroup = false, title = "Track $guid", guid = guid, filePath = path)

    @Test
    fun mergesSourcesAcrossThePlaylistAndUsesRegisteredMembership() {
        val tracks = listOf(track(90L), track(91L, "/music/first/nested/track.flac"), track(90L))
        val membership = mapOf(90L to setOf(second.guid))

        assertEquals(sources, matchPlaylistScanSources(sources, tracks, membership))
        assertEquals(listOf(second), matchPlaylistScanSources(sources, listOf(tracks.first()), membership))
    }

    @Test
    fun fallsBackToTheChooserWhenAFileHasNoUnambiguousSource() {
        val registered = track(90L)
        val membership = mapOf(90L to setOf(second.guid))
        assertTrue(matchPlaylistScanSources(
            sources, listOf(registered, track(91L, "/music/first-backup/track.flac")), membership
        ).isEmpty())

        val overlapping = second.copy(roots = listOf(LibraryScanSource.Root(22L, "/music/first/nested/")))
        assertTrue(matchPlaylistScanSources(
            listOf(first, overlapping), listOf(track(91L, "/music/first/nested/track.flac")), emptyMap()
        ).isEmpty())
    }
}
