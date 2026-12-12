package io.github.neutronlyrichook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSnapshotTest {
    @Test
    fun onlyClockChangesCanSkipRebinding() {
        val original = PlaybackSnapshot(guid = 1, title = "song", durationMs = 15_000)
        assertTrue(original.hasSamePresentationAs(original.copy(positionMs = 3_000, positionUpdatedRealtimeMs = 24_000)))
        for (updated in listOf(
            original.copy(guid = 2), original.copy(title = "new title"),
            original.copy(artist = "artist"), original.copy(album = "album"),
            original.copy(isPlaying = true), original.copy(rating = 5),
            original.copy(shuffleEnabled = true), original.copy(repeatMode = RepeatMode.ONE),
            original.copy(durationMs = 20_000), original.copy(lyrics = original.lyrics.copy())
        )) {
            assertFalse(original.hasSamePresentationAs(updated))
        }
    }
}
