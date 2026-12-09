package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Test

class LyricOffsetSeekTest {
    @Test
    fun fractionEndpointsMapToFullRange() {
        assertEquals(-5000, fractionToLyricOffsetMs(0f))
        assertEquals(5000, fractionToLyricOffsetMs(1f))
    }

    @Test
    fun centerFractionIsZero() {
        assertEquals(0, fractionToLyricOffsetMs(0.5f))
    }

    @Test
    fun centerDetentSnapsSmallOffsetsToZero() {
        assertEquals(0, fractionToLyricOffsetMs(0.5f + 45f / 10000f))
        assertEquals(0, fractionToLyricOffsetMs(0.5f - 45f / 10000f))
        assertEquals(0, fractionToLyricOffsetMs(0.5f + 30f / 10000f))
    }

    @Test
    fun quantizesToFiftyMillisecondSteps() {
        assertEquals(50, fractionToLyricOffsetMs(0.5f + 50f / 10000f))
        assertEquals(50, fractionToLyricOffsetMs(0.5f + 73f / 10000f))
        assertEquals(100, fractionToLyricOffsetMs(0.5f + 120f / 10000f))
        assertEquals(-100, fractionToLyricOffsetMs(0.5f - 120f / 10000f))
    }

    @Test
    fun offsetFractionRoundTrips() {
        assertEquals(0f, lyricOffsetMsToFraction(-5000), 0.0001f)
        assertEquals(0.5f, lyricOffsetMsToFraction(0), 0.0001f)
        assertEquals(1f, lyricOffsetMsToFraction(5000), 0.0001f)
        assertEquals(0.55f, lyricOffsetMsToFraction(500), 0.0001f)
    }

    @Test
    fun offsetFractionClampsOutOfRange() {
        assertEquals(0f, lyricOffsetMsToFraction(-6000), 0.0001f)
        assertEquals(1f, lyricOffsetMsToFraction(6000), 0.0001f)
    }

    @Test
    fun formatsOffsetWithSign() {
        assertEquals("+250ms", formatLyricOffsetMs(250))
        assertEquals("-250ms", formatLyricOffsetMs(-250))
        assertEquals("0ms", formatLyricOffsetMs(0))
    }
}
