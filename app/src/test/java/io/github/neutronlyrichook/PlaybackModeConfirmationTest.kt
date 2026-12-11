package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackModeConfirmationTest {
    @Test
    fun rapidShuffleTapsKeepTheNewestConfirmationDeadline() {
        val confirmation = PlaybackModeConfirmation()
        confirmation.expectShuffle(now = 100)
        confirmation.expectShuffle(now = 400)

        assertTrue(confirmation.isShufflePending(now = 600))
        assertEquals(900L, confirmation.nextCheckAt(now = 600))
        assertFalse(confirmation.isShufflePending(now = 900))
        assertNull(confirmation.nextCheckAt(now = 900))
    }

    @Test
    fun shuffleAndRepeatConfirmIndependently() {
        val confirmation = PlaybackModeConfirmation()
        confirmation.expectShuffle(now = 100)
        confirmation.expectRepeat(now = 250)

        assertEquals(600L, confirmation.nextCheckAt(now = 300))
        assertFalse(confirmation.isShufflePending(now = 600))
        assertTrue(confirmation.isRepeatPending(now = 600))
        assertEquals(750L, confirmation.nextCheckAt(now = 600))
        assertNull(confirmation.nextCheckAt(now = 750))
    }

    @Test
    fun serviceReplacementClearsBothPendingModes() {
        val confirmation = PlaybackModeConfirmation()
        confirmation.expectShuffle(now = 100)
        confirmation.expectRepeat(now = 100)
        confirmation.clear()

        assertNull(confirmation.nextCheckAt(now = 101))
    }
}
