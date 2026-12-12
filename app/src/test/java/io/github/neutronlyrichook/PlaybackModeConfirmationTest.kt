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
        confirmation.expectRepeat(now = 250, target = RepeatMode.ONE)

        assertEquals(600L, confirmation.nextCheckAt(now = 300))
        assertFalse(confirmation.isShufflePending(now = 600))
        assertTrue(confirmation.isRepeatSettling(now = 600))
        assertEquals(750L, confirmation.nextCheckAt(now = 600))
        assertEquals(RepeatMode.ONE, confirmation.resolveRepeat(750, RepeatMode.ONE))
        assertNull(confirmation.nextCheckAt(now = 750))
    }

    @Test
    fun staleReadAtFirstCheckDoesNotFlashOffBeforeTheHostConfirms() {
        val confirmation = PlaybackModeConfirmation()
        confirmation.expectRepeat(0, RepeatMode.ALL)

        assertEquals(RepeatMode.ALL, confirmation.resolveRepeat(519, RepeatMode.OFF))
        assertEquals(2_000L, confirmation.nextCheckAt(519))
        assertEquals(RepeatMode.ALL, confirmation.resolveRepeat(572, RepeatMode.ALL))
        assertNull(confirmation.nextCheckAt(572))
        assertEquals(RepeatMode.OFF, confirmation.resolveRepeat(600, RepeatMode.OFF))
    }

    @Test
    fun rapidRepeatTapsIgnoreIntermediateModesAndReplaceTheDeadline() {
        val confirmation = PlaybackModeConfirmation()
        confirmation.expectRepeat(0, RepeatMode.ALL)
        confirmation.expectRepeat(350, RepeatMode.ONE)
        assertEquals(RepeatMode.ONE, confirmation.resolveRepeat(400, RepeatMode.ONE))
        assertEquals(RepeatMode.ONE, confirmation.resolveRepeat(500, RepeatMode.OFF))
        assertEquals(850L, confirmation.nextCheckAt(500))
        assertEquals(RepeatMode.ONE, confirmation.resolveRepeat(850, RepeatMode.ALL))
        assertEquals(2_350L, confirmation.nextCheckAt(850))
        assertEquals(RepeatMode.ONE, confirmation.resolveRepeat(900, RepeatMode.ONE))
        assertNull(confirmation.nextCheckAt(900))
    }

    @Test
    fun rejectedRepeatChangeFallsBackToHostEvenWithoutACallback() {
        val confirmation = PlaybackModeConfirmation()
        confirmation.expectRepeat(0, RepeatMode.OFF)
        confirmation.expectShuffle(400)
        assertEquals(RepeatMode.OFF, confirmation.resolveRepeat(500, RepeatMode.ONE))
        assertEquals(900L, confirmation.nextCheckAt(500))
        assertEquals(RepeatMode.OFF, confirmation.resolveRepeat(900, RepeatMode.ONE))
        assertEquals(2_000L, confirmation.nextCheckAt(900))
        assertEquals(RepeatMode.ONE, confirmation.resolveRepeat(2_000, RepeatMode.ONE))
        assertNull(confirmation.nextCheckAt(2_000))
    }

    @Test
    fun serviceReplacementClearsBothPendingModes() {
        val confirmation = PlaybackModeConfirmation()
        confirmation.expectShuffle(now = 100)
        confirmation.expectRepeat(now = 100, target = RepeatMode.ONE)
        confirmation.clear()

        assertNull(confirmation.nextCheckAt(now = 101))
        assertEquals(RepeatMode.OFF, confirmation.resolveRepeat(101, RepeatMode.OFF))
    }
}
