package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoSeamColorTest {
    @Test
    fun averagesOnlyTheBottomCenterStripAndBlendsWithThePalette() {
        val color = VideoSeamColor.extract(20, 20, 0xFF282C30.toInt(), cropScaleY = 1f) { x, y ->
            when {
                x !in 3..16 || y < 16 -> 0xFFFFFFFF.toInt()
                x % 2 == 0 -> 0xFF5A4632.toInt()
                else -> 0xFF46321E.toInt()
            }
        }

        assertEquals(0xFF46382A.toInt(), color)
    }

    @Test
    fun mapsTheVisibleStripToTheSourceAfterCenterCrop() {
        val target = 0xFF344C44.toInt()
        val color = VideoSeamColor.extract(40, 40, target, cropScaleY = 2f, cropScaleX = 2f) { x, y ->
            if (x in 13..26 && y in 26..29) target else 0xFFFFFFFF.toInt()
        }

        assertEquals(target, color)
    }

    @Test
    fun ignoresTransparentPixelsAndReturnsNullForAnEmptyReadback() {
        val target = 0xFF344C44.toInt()
        assertEquals(target, VideoSeamColor.extract(10, 10, target, cropScaleY = 1f) { x, y ->
            if (x == 4 && y == 8) target else 0x18FFFFFF
        })
        assertNull(VideoSeamColor.extract(10, 10, target, cropScaleY = 1f) { _, _ -> 0 })
    }

    @Test
    fun limitsDarkBrightAndSaturatedColors() {
        assertEquals(0xFF1F1F1F.toInt(), VideoSeamColor.limit(0xFF000000.toInt()))
        assertEquals(0xFF5B5B5B.toInt(), VideoSeamColor.limit(0xFFFFFFFF.toInt()))
        assertEquals(0xFF5B2323.toInt(), VideoSeamColor.limit(0xFFFF0000.toInt()))
        assertEquals(0xFF200D0D.toInt(), VideoSeamColor.limit(0xFF200000.toInt()))
        assertTrue(VideoSeamColor.relativeLuminance(VideoSeamColor.limit(-1)) <= 0.14)
    }

    @Test
    fun computesLinearSrgbLuminance() {
        assertEquals(0.0, VideoSeamColor.relativeLuminance(0xFF000000.toInt()), 1e-9)
        assertEquals(1.0, VideoSeamColor.relativeLuminance(0xFFFFFFFF.toInt()), 1e-9)
        assertEquals(0.2126, VideoSeamColor.relativeLuminance(0xFFFF0000.toInt()), 1e-9)
        assertEquals(0.2158605, VideoSeamColor.relativeLuminance(0xFF808080.toInt()), 1e-7)
    }

    @Test
    fun requiresAtLeastTwelveUnitsOfRgbDistance() {
        val current = 0xFF303030.toInt()
        assertFalse(VideoSeamColor.hasVisibleChange(current, 0xFF383833.toInt()))
        assertTrue(VideoSeamColor.hasVisibleChange(current, 0xFF383834.toInt()))
    }
}
