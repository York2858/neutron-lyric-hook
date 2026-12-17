package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicMemoriesTest {
    @Test
    fun keepsOrdinaryCheckpointsAndBoundsUnobservedGaps() {
        assertEquals(0L, MusicMemories.observedPlaybackDuration(-1L))
        assertEquals(6_200L, MusicMemories.observedPlaybackDuration(6_200L))
        assertEquals(5_000L, MusicMemories.observedPlaybackDuration(3_600_000L))
    }

    @Test
    fun excludesBlankAndRemoteAlbumLabels() {
        assertNull(MusicMemories.usableLabel(" "))
        assertNull(MusicMemories.usableLabel("http://127.0.0.1:1234/track"))
        assertEquals("Album", MusicMemories.usableLabel(" Album "))
    }
}
