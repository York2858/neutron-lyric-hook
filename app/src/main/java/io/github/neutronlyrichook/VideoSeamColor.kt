package io.github.neutronlyrichook

import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt

internal object VideoSeamColor {
    private const val MIN_VALUE = 0.12
    private const val MAX_VALUE = 0.36
    private const val MAX_SATURATION = 0.62
    private const val MAX_LUMINANCE = 0.14

    inline fun extract(
        width: Int,
        height: Int,
        fallbackMiddle: Int,
        cropScaleY: Float,
        cropScaleX: Float = 1f,
        pixelAt: (Int, Int) -> Int
    ): Int? {
        if (width <= 0 || height <= 0) return null

        // Map the visible window back to the uncropped, center-aligned texture.
        val halfWidth = 0.35 / cropScaleX.coerceAtLeast(1f)
        val visibleBottomHalf = 0.50 / cropScaleY.coerceAtLeast(1f)
        val left = (width * (0.5 - halfWidth)).roundToInt().coerceAtMost(width - 1)
        val right = (width * (0.5 + halfWidth)).roundToInt().coerceAtLeast(left + 1)
        val top = (height * (0.5 + visibleBottomHalf * 0.6)).roundToInt().coerceAtMost(height - 1)
        val bottom = (height * (0.5 + visibleBottomHalf)).roundToInt().coerceAtLeast(top + 1)
        val step = (maxOf(width, height) / 48).coerceAtLeast(1)

        var count = 0
        var red = 0
        var green = 0
        var blue = 0
        for (y in top until bottom step step) {
            for (x in left until right step step) {
                val pixel = pixelAt(x, y)
                if (pixel ushr 24 <= 24) continue
                count++
                red += (pixel ushr 16) and 255
                green += (pixel ushr 8) and 255
                blue += pixel and 255
            }
        }
        if (count == 0) return null
        return limit(
            0.75 * red / count + 0.25 * ((fallbackMiddle ushr 16) and 255),
            0.75 * green / count + 0.25 * ((fallbackMiddle ushr 8) and 255),
            0.75 * blue / count + 0.25 * (fallbackMiddle and 255)
        )
    }

    fun limit(color: Int): Int = limit(
        ((color ushr 16) and 255).toDouble(),
        ((color ushr 8) and 255).toDouble(),
        (color and 255).toDouble()
    )

    internal fun limit(red: Double, green: Double, blue: Double): Int {
        val brightest = maxOf(red, green, blue)
        val chroma = brightest - minOf(red, green, blue)
        val saturation = if (brightest > 0.0) chroma / brightest else 0.0
        val value = brightest.roundToInt().coerceIn(ceil(MIN_VALUE * 255).toInt(), (MAX_VALUE * 255).toInt())
        val scale = if (chroma > 0.0) value * saturation.coerceAtMost(MAX_SATURATION) / chroma else 0.0
        val r = value - (brightest - red) * scale
        val g = value - (brightest - green) * scale
        val b = value - (brightest - blue) * scale
        val limited = rgb(r, g, b, value)
        if (relativeLuminance(limited) <= MAX_LUMINANCE) return limited

        // A neutral gray at this channel level meets the ceiling, so scaling to it also bounds RGB colors.
        val maxChannel = ((1.055 * MAX_LUMINANCE.pow(1.0 / 2.4) - 0.055) * 255).toInt()
        val luminanceScale = maxChannel.toDouble() / value
        return rgb(r * luminanceScale, g * luminanceScale, b * luminanceScale, maxChannel)
    }

    fun relativeLuminance(color: Int): Double =
        0.2126 * linearChannel((color ushr 16) and 255) +
            0.7152 * linearChannel((color ushr 8) and 255) +
            0.0722 * linearChannel(color and 255)

    fun hasVisibleChange(from: Int, to: Int): Boolean {
        val red = ((from ushr 16) and 255) - ((to ushr 16) and 255)
        val green = ((from ushr 8) and 255) - ((to ushr 8) and 255)
        val blue = (from and 255) - (to and 255)
        return red * red + green * green + blue * blue >= 12 * 12
    }

    private fun linearChannel(value: Int): Double {
        val srgb = value / 255.0
        return if (srgb <= 0.04045) srgb / 12.92 else ((srgb + 0.055) / 1.055).pow(2.4)
    }

    private fun rgb(red: Double, green: Double, blue: Double, value: Int): Int {
        val minChannel = ceil(value * (1 - MAX_SATURATION)).toInt()
        val r = red.roundToInt().coerceAtLeast(minChannel)
        val g = green.roundToInt().coerceAtLeast(minChannel)
        val b = blue.roundToInt().coerceAtLeast(minChannel)
        return (255 shl 24) or (r shl 16) or (g shl 8) or b
    }
}
