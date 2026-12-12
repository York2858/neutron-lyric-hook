package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryScanSourceTest {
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
