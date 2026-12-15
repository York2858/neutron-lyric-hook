package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverVideoTransitionTest {
    @Test fun prepareOneFrameOffscreenAndResumeAtStartOfReturn() {
        fun decode(onCover: Boolean, frame: Boolean) =
            CoverVideoTransition.shouldDecode(true, true, onCover, frame)
        assertTrue(decode(false, false))
        assertFalse(decode(false, true))
        assertTrue(decode(true, true))
        assertTrue(decode(true, false))
        assertFalse(CoverVideoTransition.shouldDecode(false, true, true, true))
        assertFalse(CoverVideoTransition.shouldDecode(true, false, true, true))
        assertFalse(CoverVideoTransition.shouldDecode(true, false, false, false))
    }

    @Test fun videoBlendsDuringMorphAndReversesWithoutRestarting() {
        fun alpha(t: Float) = CoverVideoTransition.opacity(t, 1f)
        assertEquals(0f, alpha(1f), 0f)
        assertEquals(0.5f, alpha(0.325f), 0.001f)
        assertEquals(1f, alpha(0f), 0f)
        assertEquals(0f, CoverVideoTransition.opacity(0f, 0f), 0f)
        assertEquals(0.5f, CoverVideoTransition.opacity(0f, 0.5f), 0f)
        val frames = (0..100).map { alpha(it / 100f) }
        assertTrue(frames.zipWithNext().all { (a, b) -> a >= b && a - b < 0.025f })
    }
}
