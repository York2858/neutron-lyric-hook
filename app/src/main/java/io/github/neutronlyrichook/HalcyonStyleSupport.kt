package io.github.neutronlyrichook

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.SparseArray
import android.util.TypedValue
import android.view.View
import android.view.ViewOutlineProvider
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Resolves system typography weights (`Typeface.DEFAULT`) and exact vector drawables
 * (`ic_nowplaying_*`) from our Xposed module package inside the target app process.
 */
class HalcyonModuleAssets(hostContext: Context) {
    val moduleContext: Context? = runCatching {
        hostContext.createPackageContext(MODULE_PKG, Context.CONTEXT_IGNORE_SECURITY)
    }.getOrNull()

    private fun buildSystemTypeface(weight: Int, fallback: Typeface): Typeface {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val built = runCatching {
                Typeface.create(Typeface.DEFAULT, weight, false)
            }.getOrNull()
            if (built != null) return built
        }
        return fallback
    }

    val sfRegular: Typeface = Typeface.DEFAULT
    val sfMedium: Typeface = buildSystemTypeface(
        500,
        Typeface.create("sans-serif-medium", Typeface.NORMAL)
    )
    val sfSemibold: Typeface = buildSystemTypeface(600, sfMedium)
    val sfBold: Typeface = buildSystemTypeface(700, Typeface.DEFAULT_BOLD)
    val miSansBold: Typeface get() = sfBold

    private val weightCache = SparseArray<Typeface>()

    fun getSystemTypefaceForWeight(weight: Int): Typeface {
        val snapped = ((weight.coerceIn(100, 900) + 25) / 50 * 50).coerceIn(100, 900)
        weightCache.get(snapped)?.let { return it }
        val built = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { Typeface.create(Typeface.DEFAULT, snapped, false) }.getOrNull() ?: sfBold
        } else {
            if (snapped >= 600) sfBold else if (snapped >= 500) sfMedium else sfRegular
        }
        weightCache.put(snapped, built)
        return built
    }

    private val drawableIdCache = HashMap<String, Int>()
    private val drawableStateCache = HashMap<String, Drawable.ConstantState>()

    @SuppressLint("DiscouragedApi")
    fun getTintedDrawable(name: String, tintColor: Int): Drawable? {
        val ctx = moduleContext ?: return null
        val res: Resources = ctx.resources
        val cachedState = synchronized(drawableStateCache) { drawableStateCache[name] }
        val base = if (cachedState != null) {
            cachedState.newDrawable(res, ctx.theme)
        } else {
            val id = synchronized(drawableIdCache) {
                drawableIdCache.getOrPut(name) {
                    res.getIdentifier(name, "drawable", MODULE_PKG)
                }
            }
            if (id == 0) return null
            val loaded = loadModuleDrawableUncached(res, ctx.theme, id) ?: return null
            loaded.constantState?.let { state ->
                synchronized(drawableStateCache) { drawableStateCache[name] = state }
            }
            loaded
        }
        val drawable = base.mutate()
        drawable.colorFilter = PorterDuffColorFilter(tintColor, PorterDuff.Mode.SRC_IN)
        return drawable
    }

    /**
     * Inflates module drawables directly from [res] XML/stream rather than [Resources.getDrawable],
     * avoiding HyperOS/MIUI `MiuiResources` cross-package drawable cache collisions when a module
     * resource shares the same `(assetCookie, stringPoolIndex)` key as a host app drawable.
     */
    private fun loadModuleDrawableUncached(res: Resources, theme: Resources.Theme?, id: Int): Drawable? {
        val tv = TypedValue()
        runCatching { res.getValue(id, tv, true) }.onFailure { return null }
        val path = tv.string?.toString().orEmpty()
        if (path.endsWith(".xml", ignoreCase = true)) {
            val inflated = runCatching {
                val parser = res.getXml(id)
                try {
                    Drawable.createFromXml(res, parser, theme)
                } finally {
                    parser.close()
                }
            }.getOrNull()
            if (inflated != null) return inflated
        } else if (path.isNotEmpty()) {
            val decoded = runCatching {
                res.openRawResource(id, tv).use { stream ->
                    Drawable.createFromResourceStream(res, tv, stream, path)
                }
            }.getOrNull()
            if (decoded != null) return decoded
        }
        return runCatching { res.getDrawable(id, theme) }.getOrNull()
    }

    companion object {
        private const val MODULE_PKG = "io.github.neutronlyrichook"
    }
}

data class HalcyonPalette(
    val top: Int,
    val middle: Int,
    val bottom: Int,
    val accent: Int,
    val onBackground: Int
) {
    companion object {
        val Default = HalcyonPalette(
            top = 0xFF263F55.toInt(),
            middle = 0xFF182A3B.toInt(),
            bottom = 0xFF0D1823.toInt(),
            accent = 0xFF90CAF9.toInt(),
            onBackground = Color.WHITE
        )

        internal data class CoverColorSample(
            val color: Int,
            val mostlyMonochrome: Boolean
        )

        fun fromCoverBackground(bitmap: Bitmap?): HalcyonPalette {
            val sample = analyzeCoverBitmap(bitmap) ?: return Default
            return fromAccent(
                toPlayerAccent(sample.color, preserveNeutral = true, forceNeutral = sample.mostlyMonochrome),
                Color.WHITE
            )
        }

        fun fromVideoFrame(bitmap: Bitmap): HalcyonPalette {
            val sample = analyzeCoverBitmap(bitmap) ?: return Default
            val accent = toPlayerAccent(sample.color, preserveNeutral = true, forceNeutral = sample.mostlyMonochrome)
            return fromAccent(accent, lightenColor(accent, 0.88f))
        }

        fun isMostlyMonochrome(bitmap: Bitmap?): Boolean =
            analyzeCoverBitmap(bitmap)?.mostlyMonochrome == true

        fun extractEdgeSeamColor(
            bitmap: Bitmap,
            fallbackMiddle: Int,
            cropScaleY: Float,
            cropScaleX: Float = 1f
        ): Int? = VideoSeamColor.extract(bitmap.width, bitmap.height, fallbackMiddle, cropScaleY, cropScaleX) { x, y ->
            bitmap.getPixel(x, y)
        }

        private fun fromAccent(accent: Int, onBackground: Int) = HalcyonPalette(
            top = darkenColor(accent, 0.40f),
            middle = darkenColor(accent, 0.66f),
            bottom = darkenColor(accent, 0.86f),
            accent = accent,
            onBackground = onBackground
        )

        private fun analyzeCoverBitmap(source: Bitmap?): CoverColorSample? {
            if (source == null || source.isRecycled || source.width <= 0 || source.height <= 0) return null
            val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && source.config == Bitmap.Config.HARDWARE) {
                source.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            } else {
                source
            }
            return try {
                analyzePixels(bitmap.width, bitmap.height) { x, y -> bitmap.getPixel(x, y) }
            } finally {
                if (bitmap !== source) bitmap.recycle()
            }
        }

        internal fun analyzePixels(
            width: Int,
            height: Int,
            pixelAt: (Int, Int) -> Int
        ): CoverColorSample? {
            if (width <= 0 || height <= 0) return null
            val sampleStep = (min(width, height) / 36).coerceAtLeast(1)
            val buckets = LinkedHashMap<Int, LongArray>()
            val fallback = LongArray(4)
            var sampled = 0
            var nonBlack = 0
            var chromatic = 0
            var brightNeutral = 0
            var eligible = 0

            var y = 0
            while (y < height) {
                var x = 0
                while (x < width) {
                    val pixel = pixelAt(x, y)
                    val alpha = (pixel ushr 24) and 0xFF
                    if (alpha > 24) {
                        val r = (pixel ushr 16) and 0xFF
                        val g = (pixel ushr 8) and 0xFF
                        val b = pixel and 0xFF
                        val maxC = maxOf(r, g, b)
                        val minC = minOf(r, g, b)
                        val value = maxC / 255f
                        val saturation = if (maxC == 0) 0f else (maxC - minC).toFloat() / maxC.toFloat()

                        sampled++
                        fallback[0]++
                        fallback[1] += r.toLong()
                        fallback[2] += g.toLong()
                        fallback[3] += b.toLong()
                        if (value >= 0.10f) {
                            nonBlack++
                            if (saturation >= 0.20f) chromatic++
                        }
                        if (value > 0.78f && saturation < 0.18f) brightNeutral++

                        if (value > 0.08f && !(value > 0.94f && saturation < 0.20f)) {
                            eligible++
                            val key = ((r ushr 4) shl 8) or ((g ushr 4) shl 4) or (b ushr 4)
                            val bucket = buckets.getOrPut(key) { LongArray(4) }
                            bucket[0]++
                            bucket[1] += r.toLong()
                            bucket[2] += g.toLong()
                            bucket[3] += b.toLong()
                        }
                    }
                    x += sampleStep
                }
                y += sampleStep
            }

            if (fallback[0] == 0L) return null
            val mostlyMonochrome = sampled > 0 && (
                chromatic.toFloat() / sampled.toFloat() < 0.08f ||
                    (nonBlack > 0 && chromatic.toFloat() / nonBlack.toFloat() < 0.25f)
                )

            if (mostlyMonochrome) {
                val c = fallback[0].coerceAtLeast(1L)
                val avgR = (fallback[1] / c).toInt()
                val avgG = (fallback[2] / c).toInt()
                val avgB = (fallback[3] / c).toInt()
                val lum = ((0.2126f * avgR + 0.7152f * avgG + 0.0722f * avgB) / 255f).coerceIn(0f, 1f)
                // Sleek dark graphite/charcoal tone proportional to overall cover brightness
                val gray = (96f + lum * 36f).roundToInt().coerceIn(88, 136)
                return CoverColorSample(packRgb(gray, gray, (gray + 3).coerceAtMost(255)), mostlyMonochrome = true)
            }

            if (
                sampled > 0 &&
                brightNeutral.toFloat() / sampled.toFloat() > 0.56f &&
                eligible.toFloat() / sampled.toFloat() < 0.24f
            ) {
                val c = fallback[0].coerceAtLeast(1L)
                return CoverColorSample(
                    packRgb((fallback[1] / c).toInt(), (fallback[2] / c).toInt(), (fallback[3] / c).toInt()),
                    mostlyMonochrome = false
                )
            }

            val best = buckets.values.maxByOrNull { bucket ->
                val count = bucket[0].coerceAtLeast(1L)
                val r = (bucket[1] / count).toInt()
                val g = (bucket[2] / count).toInt()
                val b = (bucket[3] / count).toInt()
                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val sat = if (maxC == 0) 0f else (maxC - minC).toFloat() / maxC.toFloat()
                val lum = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
                val balance = 1f - abs(lum - 0.50f).coerceIn(0f, 0.50f) * 1.25f
                count.toFloat() * (0.72f + sat * 0.95f) * (0.78f + balance * 0.48f)
            } ?: fallback

            val count = best[0].coerceAtLeast(1L)
            return CoverColorSample(
                packRgb(
                    (best[1] / count).toInt().coerceIn(0, 255),
                    (best[2] / count).toInt().coerceIn(0, 255),
                    (best[3] / count).toInt().coerceIn(0, 255)
                ),
                mostlyMonochrome = false
            )
        }

        private fun packRgb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        private fun toPlayerAccent(
            color: Int,
            preserveNeutral: Boolean = true,
            forceNeutral: Boolean = false
        ): Int {
            val hsv = FloatArray(3)
            Color.colorToHSV(color, hsv)
            if (forceNeutral || hsv[1] < 0.12f) {
                if (!preserveNeutral && !forceNeutral) return 0xFF4D72B8.toInt()
                hsv[1] = 0f
                hsv[2] = hsv[2].coerceIn(0.36f, 0.54f)
            } else {
                hsv[1] = hsv[1].coerceIn(0.20f, 0.78f)
                hsv[2] = hsv[2].coerceIn(0.44f, 0.86f)
            }
            return Color.HSVToColor(hsv)
        }

        private fun boostColor(color: Int): Int {
            val r = Color.red(color) / 255f
            val g = Color.green(color) / 255f
            val b = Color.blue(color) / 255f
            val maxC = maxOf(r, g, b).coerceAtLeast(0.01f)
            val scale = (0.86f / maxC).coerceIn(1f, 2.4f)
            return Color.rgb(
                ((r * scale).coerceAtMost(1f) * 255f).roundToInt(),
                ((g * scale).coerceAtMost(1f) * 255f).roundToInt(),
                ((b * scale).coerceAtMost(1f) * 255f).roundToInt()
            )
        }

        fun darkenColor(color: Int, amount: Float): Int {
            val factor = (1f - amount).coerceIn(0f, 1f)
            return Color.rgb(
                (Color.red(color) * factor).roundToInt().coerceIn(0, 255),
                (Color.green(color) * factor).roundToInt().coerceIn(0, 255),
                (Color.blue(color) * factor).roundToInt().coerceIn(0, 255)
            )
        }

        fun lightenColor(color: Int, amount: Float): Int {
            val a = amount.coerceIn(0f, 1f)
            val r = Color.red(color) + ((255 - Color.red(color)) * a).roundToInt()
            val g = Color.green(color) + ((255 - Color.green(color)) * a).roundToInt()
            val b = Color.blue(color) + ((255 - Color.blue(color)) * a).roundToInt()
            return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
        }

        fun blendColors(a: Int, b: Int, t: Float): Int {
            val s = t.coerceIn(0f, 1f)
            return Color.argb(
                (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * s).roundToInt().coerceIn(0, 255),
                (Color.red(a) + (Color.red(b) - Color.red(a)) * s).roundToInt().coerceIn(0, 255),
                (Color.green(a) + (Color.green(b) - Color.green(a)) * s).roundToInt().coerceIn(0, 255),
                (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * s).roundToInt().coerceIn(0, 255)
            )
        }

        fun withAlpha(color: Int, alphaFraction: Float): Int {
            val a = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            return (color and 0x00FFFFFF) or (a shl 24)
        }
    }
}

/**
 * Exact Halcyon `RoundedCoverView` (`12dp` header / `18dp` wide cover).
 */
class RoundedCoverView(
    context: Context,
    private var cornerRadiusDp: Float,
    private val elevationDp: Float = 2f,
    private val strokeWidthDp: Float = 2f,
    private val strokeColor: Int = 0x1A000000
) : View(context) {
    private var bitmap: Bitmap? = null
    private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFFFFF }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = strokeColor
    }
    private val rect = RectF()
    private val density = resources.displayMetrics.density

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusDp * density)
            }
        }
        clipToOutline = true
        elevation = elevationDp * density
    }

    fun setCoverBitmap(bmp: Bitmap?, accentColor: Int) {
        bitmap = bmp?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        bgPaint.color = HalcyonPalette.darkenColor(accentColor, 0.52f)
        invalidate()
    }

    fun setCornerRadiusDp(radiusDp: Float) {
        val clamped = radiusDp.coerceAtLeast(0f)
        if (abs(clamped - cornerRadiusDp) > 0.05f) {
            cornerRadiusDp = clamped
            invalidateOutline()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            val scale = max(w / bmp.width, h / bmp.height)
            val drawW = bmp.width * scale
            val drawH = bmp.height * scale
            val left = (w - drawW) * 0.5f
            val top = (h - drawH) * 0.5f
            rect.set(left, top, left + drawW, top + drawH)
            canvas.drawBitmap(bmp, null, rect, imgPaint)
        } else {
            canvas.drawColor(bgPaint.color)
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = min(w, h) * 0.14f
            canvas.drawCircle(cx - r * 0.35f, cy + r * 0.9f, r * 0.58f, notePaint)
            notePaint.strokeWidth = r * 0.28f
            notePaint.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(cx + r * 0.1f, cy + r * 0.9f, cx + r * 0.1f, cy - r * 1.1f, notePaint)
            canvas.drawLine(cx + r * 0.1f, cy - r * 1.1f, cx + r * 1.05f, cy - r * 0.75f, notePaint)
        }
        if (strokeWidthDp > 0f) {
            val sw = strokeWidthDp * density
            val half = sw * 0.5f
            val r = (cornerRadiusDp * density - half).coerceAtLeast(0f)
            strokePaint.strokeWidth = sw
            rect.set(half, half, w - half, h - half)
            canvas.drawRoundRect(rect, r, r, strokePaint)
        }
    }
}

/**
 * Renders any Halcyon vector drawable centered at exact `iconSizeDp` inside a view, tinted with
 * `SRC_IN` so black and white source vectors adopt `onBackground` uniformly while retaining path alphas.
 */
class HalcyonVectorIconView(
    context: Context,
    private val assets: HalcyonModuleAssets,
    private var drawableName: String,
    private var iconWidthDp: Float,
    private var iconHeightDp: Float = iconWidthDp
) : View(context) {
    private val density = resources.displayMetrics.density
    private var cachedDrawable: Drawable? = null
    private var tintColor: Int = Color.WHITE
    private var tintAlpha: Float = 1f

    fun setDrawable(name: String, widthDp: Float = iconWidthDp, heightDp: Float = iconHeightDp) {
        if (drawableName != name || iconWidthDp != widthDp || iconHeightDp != heightDp) {
            drawableName = name
            iconWidthDp = widthDp
            iconHeightDp = heightDp
            cachedDrawable = null
            invalidate()
        }
    }

    fun setTint(color: Int, alphaFraction: Float = 1f) {
        val merged = HalcyonPalette.withAlpha(color, alphaFraction)
        if (tintColor != merged || cachedDrawable == null) {
            tintColor = merged
            tintAlpha = alphaFraction
            cachedDrawable = assets.getTintedDrawable(drawableName, merged)
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val d = cachedDrawable ?: assets.getTintedDrawable(drawableName, tintColor)?.also {
            cachedDrawable = it
        } ?: return
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val cw = (w - paddingLeft - paddingRight).coerceAtLeast(1)
        val ch = (h - paddingTop - paddingBottom).coerceAtLeast(1)
        val iw = (iconWidthDp * density).roundToInt().coerceAtMost(cw)
        val ih = (iconHeightDp * density).roundToInt().coerceAtMost(ch)
        val left = paddingLeft + (cw - iw) / 2
        val top = paddingTop + (ch - ih) / 2
        d.setBounds(left, top, left + iw, top + ih)
        d.draw(canvas)
    }
}
