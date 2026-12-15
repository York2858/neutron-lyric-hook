package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistFocusTest {
    private val tracks = listOf(
        LibraryBrowseItem(false, "B", guid = 11L),
        LibraryBrowseItem(false, "C", guid = 22L),
        LibraryBrowseItem(false, "A", guid = 33L)
    )

    @Test fun allSongsFollowsPlaybackInDisplayedOrderWhileOtherPlaylistsRemember() {
        val index = BrowseIndex(tracks)
        for (mode in BrowseSortMode.entries) {
            val shown = index.ordered(BrowseIndex.Sort(mode))
            for (playing in listOf(22L, 33L)) {
                val focus = PlaylistRoot.focus(PlaylistRoot.ALL, shown, 11L, playing)
                assertEquals(mode.name, playing, shown[focus.position].guid)
                assertEquals(PlaylistRoot.Focus(playing, shown.indexOfFirst { it.guid == playing }, false), focus)
                val saved = PlaylistRoot.focus("custom", shown, 11L, playing)
                assertEquals(PlaylistRoot.Focus(11L, shown.indexOf(tracks.first()), true), saved)
            }
        }
    }

    @Test fun missingTrackFallsBackToAvailablePosition() {
        for (playing in listOf(0L, 99L)) {
            assertEquals(PlaylistRoot.Focus(11L, 0, true), PlaylistRoot.focus(PlaylistRoot.ALL, tracks, 11L, playing))
        }
        assertEquals(PlaylistRoot.Focus(22L, 1, false), PlaylistRoot.focus("custom", tracks, 99L, 22L))
        assertEquals(-1, PlaylistRoot.focus(PlaylistRoot.ALL, emptyList(), 11L, 22L).position)
    }
}
