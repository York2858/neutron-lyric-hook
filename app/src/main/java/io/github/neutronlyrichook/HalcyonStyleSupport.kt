package io.github.neutronlyrichook

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.SparseArray
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import java.util.concurrent.Executors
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

    @SuppressLint("DiscouragedApi")
    fun getTintedDrawable(name: String, tintColor: Int): Drawable? {
        val ctx = moduleContext ?: return null
        val res: Resources = ctx.resources
        val id = drawableIdCache.getOrPut(name) {
            res.getIdentifier(name, "drawable", MODULE_PKG)
        }
        if (id == 0) return null
        val drawable = runCatching { res.getDrawable(id, ctx.theme) }.getOrNull()?.mutate() ?: return null
        drawable.colorFilter = PorterDuffColorFilter(tintColor, PorterDuff.Mode.SRC_IN)
        return drawable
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

        fun fromCoverBackground(bitmap: Bitmap?): HalcyonPalette {
            val rep = representativeAccent(bitmap) ?: return Default
            return fromAccent(toPlayerAccent(rep), Color.WHITE)
        }

        fun fromVideoFrame(bitmap: Bitmap): HalcyonPalette {
            val rep = representativeAccent(bitmap) ?: return Default
            val accent = toPlayerAccent(rep, preserveNeutral = true)
            return fromAccent(accent, lightenColor(accent, 0.88f))
        }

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

        private fun representativeAccent(source: Bitmap?): Int? {
            if (source == null || source.isRecycled || source.width <= 0 || source.height <= 0) return null
            val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && source.config == Bitmap.Config.HARDWARE) {
                source.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            } else {
                source
            }
            val sampleStep = (min(bitmap.width, bitmap.height) / 36).coerceAtLeast(1)
            val buckets = LinkedHashMap<Int, LongArray>()
            val fallback = LongArray(4)
            val hsv = FloatArray(3)
            var sampled = 0
            var brightNeutral = 0
            var eligible = 0

            var y = 0
            while (y < bitmap.height) {
                var x = 0
                while (x < bitmap.width) {
                    val pixel = bitmap.getPixel(x, y)
                    val alpha = Color.alpha(pixel)
                    if (alpha > 24) {
                        val r = Color.red(pixel)
                        val g = Color.green(pixel)
                        val b = Color.blue(pixel)
                        Color.RGBToHSV(r, g, b, hsv)
                        val saturation = hsv[1]
                        val value = hsv[2]

                        sampled++
                        fallback[0]++
                        fallback[1] += r.toLong()
                        fallback[2] += g.toLong()
                        fallback[3] += b.toLong()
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
            if (
                sampled > 0 &&
                brightNeutral.toFloat() / sampled.toFloat() > 0.56f &&
                eligible.toFloat() / sampled.toFloat() < 0.24f
            ) {
                val c = fallback[0].coerceAtLeast(1L)
                return Color.rgb((fallback[1] / c).toInt(), (fallback[2] / c).toInt(), (fallback[3] / c).toInt())
            }

            val best = buckets.values.maxByOrNull { bucket ->
                val count = bucket[0].coerceAtLeast(1L)
                val r = (bucket[1] / count).toInt()
                val g = (bucket[2] / count).toInt()
                val b = (bucket[3] / count).toInt()
                Color.RGBToHSV(r, g, b, hsv)
                val lum = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
                val balance = 1f - abs(lum - 0.50f).coerceIn(0f, 0.50f) * 1.25f
                count.toFloat() * (0.55f + hsv[1] * 1.65f) * (0.75f + balance * 0.55f)
            } ?: fallback

            val count = best[0].coerceAtLeast(1L)
            return Color.rgb(
                (best[1] / count).toInt().coerceIn(0, 255),
                (best[2] / count).toInt().coerceIn(0, 255),
                (best[3] / count).toInt().coerceIn(0, 255)
            )
        }

        private fun toPlayerAccent(color: Int, preserveNeutral: Boolean = false): Int {
            val hsv = FloatArray(3)
            Color.colorToHSV(color, hsv)
            if (hsv[1] < 0.12f) {
                if (!preserveNeutral) return 0xFF4D72B8.toInt()
                hsv[1] = 0f
            } else {
                hsv[1] = hsv[1].coerceAtLeast(0.34f)
            }
            hsv[2] = hsv[2].coerceIn(0.46f, 0.88f)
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
 * Verbatim port of Halcyon's `AppleCoverFlowBackground`: renders three counter-rotating,
 * 2.5x saturated cover layers on a tiny 1/24-scale offscreen canvas + two-pass CPU box blur
 * on a worker thread, producing Halcyon's signature multi-hue aurora canvas.
 */
class HalcyonFlowBackdropView(context: Context) : View(context) {
    private companion object {
        const val FLOW_CROSSFADE_MS = 220L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val densityDpi = resources.displayMetrics.densityDpi

    private var contentBitmap: Bitmap? = null
    private var sourceCover: Bitmap? = null
    private var palette: HalcyonPalette = HalcyonPalette.Default
    private var frameBitmap: Bitmap? = null
    private var prevFrameBitmap: Bitmap? = null
    private var isPlaying = false
    private var isActive = false
    private var phaseStartMs = SystemClock.uptimeMillis()
    private var pausedPhaseMs = 0L
    private var renderInFlight = false
    private var pendingRender = false
    private var contentGeneration = 0L
    private var frameGeneration = 0L
    private var crossfadingContent = false
    private var crossfadeStartMs = 0L

    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val scrimPaint = Paint()
    private val dstRect = RectF()
    private var scrimHeight = -1

    private var dynPixels = IntArray(0)
    private var dynTemp = IntArray(0)

    // Backdrop mode & settings aligned with lyricon-source
    private var backgroundMode: Int = 0 // 0=AppleFlow, 1=BeautifulLyrics, 2=CoverBlur, 3=CoverGradient
    private var flowEnabled: Boolean = true
    private var appleFlowSpeed: Int = 10
    private var appleFlowBlur: Int = 60
    private var beautifulSpeed: Int = 25
    private var beautifulBlur: Int = 32
    private var beautifulBrightness: Int = 70
    private var playbackPosMs: Long = 0L
    private var beautifulColors: IntArray = intArrayOf()
    private var beautifulColorsDirty: Boolean = true
    private var staticBlurCover: Bitmap? = null
    private var staticBlurSourceRef: Bitmap? = null
    private var gradCacheH: Int = -1
    private var gradCacheMode: Int = -1
    private var gradCachePalette: HalcyonPalette? = null
    private val beautifulGradPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val beautifulBlobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val beautifulOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = true
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(2.5f) })
    }

    private val frameScheduler = object : Runnable {
        override fun run() {
            if (!isActive || !isPlaying) return
            when (backgroundMode) {
                0 -> if (flowEnabled) requestFrameRender() else return
                1 -> invalidate()
                else -> return
            }
            mainHandler.postDelayed(this, 32L)
        }
    }

    fun applySettings(
        mode: Int,
        flow: Boolean,
        appleSpeed: Int,
        appleBlur: Int,
        bSpeed: Int,
        bBlur: Int,
        bBrightness: Int
    ) {
        val m = mode.coerceIn(0, 3)
        val aSpd = appleSpeed.coerceIn(5, 60)
        val aBlr = appleBlur.coerceIn(30, 100)
        val bSpd = bSpeed.coerceIn(5, 60)
        val bBlr = bBlur.coerceIn(0, 80)
        val bBrt = bBrightness.coerceIn(30, 120)
        val changed = backgroundMode != m || flowEnabled != flow ||
            appleFlowSpeed != aSpd || appleFlowBlur != aBlr ||
            beautifulSpeed != bSpd || beautifulBlur != bBlr || beautifulBrightness != bBrt
        backgroundMode = m
        flowEnabled = flow
        appleFlowSpeed = aSpd
        appleFlowBlur = aBlr
        beautifulSpeed = bSpd
        beautifulBlur = bBlr
        beautifulBrightness = bBrt
        if (!changed) return

        gradCacheH = -1
        updateBackdropRenderEffect()
        mainHandler.removeCallbacks(frameScheduler)
        if (isActive) {
            if (backgroundMode == 0) {
                requestFrameRender()
                if (isPlaying && flowEnabled) mainHandler.postDelayed(frameScheduler, 32L)
            } else if (backgroundMode == 1) {
                invalidate()
                if (isPlaying) mainHandler.postDelayed(frameScheduler, 32L)
            } else {
                invalidate()
            }
        } else {
            invalidate()
        }
    }

    fun updatePlaybackPosition(posMs: Long) {
        if (playbackPosMs != posMs) {
            playbackPosMs = posMs
            if (backgroundMode == 1 && isActive && isPlaying) {
                invalidate()
            }
        }
    }

    private fun updateBackdropRenderEffect() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val blurDp = when (backgroundMode) {
                1 -> beautifulBlur.coerceIn(0, 80).toFloat()
                2 -> 48f
                else -> 0f
            }
            if (blurDp > 0.5f) {
                val rPx = blurDp * resources.displayMetrics.density
                setRenderEffect(RenderEffect.createBlurEffect(rPx, rPx, Shader.TileMode.CLAMP))
            } else {
                setRenderEffect(null)
            }
        }
    }

    fun setContent(bitmap: Bitmap?, newPalette: HalcyonPalette, resetFlowFrames: Boolean = false) {
        val validBitmap = bitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        if (!resetFlowFrames && contentBitmap === validBitmap && palette == newPalette) return
        contentBitmap = validBitmap
        contentGeneration++
        palette = newPalette
        sourceCover = validBitmap?.let { src ->
            val software = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && src.config == Bitmap.Config.HARDWARE) {
                src.copy(Bitmap.Config.ARGB_8888, false) ?: src
            } else {
                src
            }
            val longest = max(software.width, software.height)
            if (longest <= 256) {
                software
            } else {
                val scale = 256f / longest.toFloat()
                Bitmap.createScaledBitmap(
                    software,
                    (software.width * scale).roundToInt().coerceAtLeast(1),
                    (software.height * scale).roundToInt().coerceAtLeast(1),
                    true
                )
            }
        }
        beautifulColorsDirty = true
        staticBlurSourceRef = null
        staticBlurCover = null
        gradCacheH = -1
        if (resetFlowFrames || sourceCover == null) {
            // 恢复静态封面时，旧的视频背景不得继续参与渐变。
            frameBitmap = null
            prevFrameBitmap = null
        }
        if (backgroundMode == 0) {
            requestFrameRender()
        }
        invalidate()
    }

    fun setPlaybackActive(active: Boolean, playing: Boolean) {
        val wasAnimating = isActive && isPlaying
        if (wasAnimating && !(active && playing)) {
            pausedPhaseMs += SystemClock.uptimeMillis() - phaseStartMs
        } else if (!wasAnimating && active && playing) {
            phaseStartMs = SystemClock.uptimeMillis()
        }
        isActive = active
        isPlaying = playing
        mainHandler.removeCallbacks(frameScheduler)
        if (isActive) {
            when (backgroundMode) {
                0 -> {
                    requestFrameRender()
                    if (isPlaying && flowEnabled) mainHandler.postDelayed(frameScheduler, 32L)
                }
                1 -> {
                    invalidate()
                    if (isPlaying) mainHandler.postDelayed(frameScheduler, 32L)
                }
                else -> invalidate()
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scrimHeight = -1
        gradCacheH = -1
        if (w > 0 && h > 0 && backgroundMode == 0) requestFrameRender()
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(frameScheduler)
        super.onDetachedFromWindow()
    }

    private fun requestFrameRender() {
        val cover = sourceCover ?: return
        if (backgroundMode != 0 || width <= 0 || height <= 0 || cover.isRecycled) return
        if (renderInFlight) {
            pendingRender = true
            return
        }
        renderInFlight = true
        val vw = width
        val vh = height
        val bg = palette.middle
        val generation = contentGeneration
        val elapsedMs = if (isActive && isPlaying && flowEnabled) {
            pausedPhaseMs + (SystemClock.uptimeMillis() - phaseStartMs)
        } else {
            pausedPhaseMs
        }
        val scaledTimeMs = elapsedMs.coerceAtLeast(0L) * appleFlowSpeed.coerceIn(5, 60).toLong() / 10L
        val blurR = (((appleFlowBlur.coerceIn(30, 100) - 30f) / 70f) * 17f + 8f).roundToInt().coerceIn(8, 25)
        val washPrimary = HalcyonPalette.withAlpha(HalcyonPalette.blendColors(bg, Color.BLACK, 0.28f), 0.34f)
        val washSecondary = 0x2E000000

        worker.execute {
            val bmp = runCatching {
                createAppleFlowFrameBitmap(cover, vw, vh, scaledTimeMs, blurR, washPrimary, washSecondary)
            }.getOrNull()
            mainHandler.post {
                renderInFlight = false
                if (bmp != null && generation == contentGeneration) {
                    val now = SystemClock.uptimeMillis()
                    val sourceChanged = frameGeneration != generation
                    if (sourceChanged || !crossfadingContent || now - crossfadeStartMs >= FLOW_CROSSFADE_MS) {
                        prevFrameBitmap = frameBitmap
                        crossfadeStartMs = now
                        crossfadingContent = sourceChanged && prevFrameBitmap != null
                    }
                    frameBitmap = bmp
                    frameGeneration = generation
                    invalidate()
                } else {
                    bmp?.recycle()
                }
                if (pendingRender) {
                    pendingRender = false
                    requestFrameRender()
                }
            }
        }
    }

    private fun createAppleFlowFrameBitmap(
        cover: Bitmap,
        viewportW: Int,
        viewportH: Int,
        timeMs: Long,
        blurRadius: Int,
        washPrimaryArgb: Int,
        washSecondaryArgb: Int
    ): Bitmap {
        val downsample = if (densityDpi >= 420) 24f else 16f
        val w = ((viewportW * 1.3f) / downsample).roundToInt().coerceAtLeast(4)
        val h = ((viewportH * 1.3f) / downsample).roundToInt().coerceAtLeast(4)
        val frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frame)

        val diagonal = (max(w, h) * 1.3f).roundToInt().coerceAtLeast(1).toFloat()
        val coverScale = diagonal / max(cover.height, 1)
        val translateX = -(diagonal - w) / 2f
        val translateY = -(diagonal - h) / 2f
        val rotatePivot = diagonal / 2f
        val centerX = w / 2f
        val centerY = h / 2f

        val matrix = Matrix()
        val rot = (timeMs % 70_000L) / 70_000f * 360f
        drawFlowLayer(
            canvas, cover, matrix, coverScale, rotatePivot, translateX, translateY,
            w.toFloat(), h.toFloat(), centerX, centerY,
            rotation = (timeMs % 120_000L) / 120_000f * -360f, offsetXFactor = 0f, offsetYFactor = 0f, extraRotation = null
        )
        drawFlowLayer(
            canvas, cover, matrix, coverScale, rotatePivot, translateX, translateY,
            w.toFloat(), h.toFloat(), centerX, centerY,
            rotation = (timeMs % 90_000L) / 90_000f * 360f, offsetXFactor = -0.95f, offsetYFactor = -0.7f, extraRotation = null
        )
        drawFlowLayer(
            canvas, cover, matrix, coverScale, rotatePivot, translateX, translateY,
            w.toFloat(), h.toFloat(), centerX, centerY,
            rotation = rot, offsetXFactor = -0.5f, offsetYFactor = 0.7f, extraRotation = rot
        )

        canvas.drawColor(washPrimaryArgb)
        canvas.drawColor(washSecondaryArgb)

        val blurred = blurBitmapFast(frame, blurRadius)
        val cropW = (blurred.width / 1.3f).roundToInt().coerceIn(1, blurred.width)
        val cropH = (blurred.height / 1.3f).roundToInt().coerceIn(1, blurred.height)
        val result = Bitmap.createBitmap(
            blurred,
            ((blurred.width - cropW) / 2).coerceAtLeast(0),
            ((blurred.height - cropH) / 2).coerceAtLeast(0),
            cropW,
            cropH
        )
        if (result !== blurred) blurred.recycle()
        if (frame !== blurred && frame !== result) frame.recycle()
        return result
    }

    private fun drawFlowLayer(
        canvas: Canvas,
        cover: Bitmap,
        matrix: Matrix,
        scale: Float,
        rotatePivot: Float,
        translateX: Float,
        translateY: Float,
        viewW: Float,
        viewH: Float,
        centerX: Float,
        centerY: Float,
        rotation: Float,
        offsetXFactor: Float,
        offsetYFactor: Float,
        extraRotation: Float?
    ) {
        matrix.reset()
        matrix.setScale(scale, scale)
        matrix.postRotate(rotation, rotatePivot, rotatePivot)
        matrix.postTranslate(translateX, translateY)
        if (offsetXFactor != 0f || offsetYFactor != 0f) {
            matrix.postTranslate(viewW * offsetXFactor, viewH * offsetYFactor)
        }
        if (extraRotation != null) {
            matrix.postRotate(extraRotation, centerX, centerY)
        }
        canvas.drawBitmap(cover, matrix, artPaint)
    }

    private fun blurBitmapFast(bitmap: Bitmap, radius: Int): Bitmap {
        val r = radius.coerceIn(1, 25)
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 1 || height <= 1) return bitmap
        val count = width * height
        if (dynPixels.size < count) dynPixels = IntArray(count)
        if (dynTemp.size < count) dynTemp = IntArray(count)
        val pixels = dynPixels
        val temp = dynTemp
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val window = r * 2 + 1

        for (y in 0 until height) {
            val rowStart = y * width
            var a = 0; var red = 0; var green = 0; var blue = 0
            for (k in -r..r) {
                val p = pixels[rowStart + k.coerceIn(0, width - 1)]
                a += (p ushr 24) and 0xff
                red += (p ushr 16) and 0xff
                green += (p ushr 8) and 0xff
                blue += p and 0xff
            }
            for (x in 0 until width) {
                temp[rowStart + x] = ((a / window) shl 24) or ((red / window) shl 16) or ((green / window) shl 8) or (blue / window)
                val outIdx = rowStart + (x - r).coerceIn(0, width - 1)
                val inIdx = rowStart + (x + r + 1).coerceIn(0, width - 1)
                val pOut = pixels[outIdx]
                val pIn = pixels[inIdx]
                a += ((pIn ushr 24) and 0xff) - ((pOut ushr 24) and 0xff)
                red += ((pIn ushr 16) and 0xff) - ((pOut ushr 16) and 0xff)
                green += ((pIn ushr 8) and 0xff) - ((pOut ushr 8) and 0xff)
                blue += (pIn and 0xff) - (pOut and 0xff)
            }
        }

        for (x in 0 until width) {
            var a = 0; var red = 0; var green = 0; var blue = 0
            for (k in -r..r) {
                val p = temp[k.coerceIn(0, height - 1) * width + x]
                a += (p ushr 24) and 0xff
                red += (p ushr 16) and 0xff
                green += (p ushr 8) and 0xff
                blue += p and 0xff
            }
            for (y in 0 until height) {
                pixels[y * width + x] = ((a / window) shl 24) or ((red / window) shl 16) or ((green / window) shl 8) or (blue / window)
                val outIdx = (y - r).coerceIn(0, height - 1) * width + x
                val inIdx = (y + r + 1).coerceIn(0, height - 1) * width + x
                val pOut = temp[outIdx]
                val pIn = temp[inIdx]
                a += ((pIn ushr 24) and 0xff) - ((pOut ushr 24) and 0xff)
                red += ((pIn ushr 16) and 0xff) - ((pOut ushr 16) and 0xff)
                green += ((pIn ushr 8) and 0xff) - ((pOut ushr 8) and 0xff)
                blue += (pIn and 0xff) - (pOut and 0xff)
            }
        }

        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        result.setPixels(pixels, 0, width, 0, 0, width, height)
        return result
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        when (backgroundMode) {
            1 -> {
                drawBeautifulLyricsMode(canvas, w, h)
                return
            }
            2 -> {
                drawCoverBlurMode(canvas, w, h)
                return
            }
            3 -> {
                drawCoverGradientMode(canvas, w, h)
                return
            }
        }

        canvas.drawColor(palette.middle)
        dstRect.set(0f, 0f, w, h)

        val ready = frameBitmap
        val prev = prevFrameBitmap
        if (ready != null && !ready.isRecycled) {
            val swapProgress =
                ((SystemClock.uptimeMillis() - crossfadeStartMs).toFloat() / FLOW_CROSSFADE_MS).coerceIn(0f, 1f)
            if (prev != null && !prev.isRecycled && swapProgress < 1f) {
                framePaint.alpha = 255
                canvas.drawBitmap(prev, null, dstRect, framePaint)
                framePaint.alpha = (swapProgress * 255f).roundToInt()
                canvas.drawBitmap(ready, null, dstRect, framePaint)
                postInvalidateOnAnimation()
            } else {
                framePaint.alpha = 255
                canvas.drawBitmap(ready, null, dstRect, framePaint)
            }
        }

        if (scrimHeight != height) {
            scrimHeight = height
            scrimPaint.shader = LinearGradient(
                0f,
                0f,
                0f,
                h,
                intArrayOf(0x2E000000, Color.TRANSPARENT, 0x4D000000),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w, h, scrimPaint)
    }

    private fun drawCoverGradientMode(canvas: Canvas, w: Float, h: Float) {
        if (gradCacheH != height || gradCacheMode != 3 || gradCachePalette != palette) {
            gradCacheH = height
            gradCacheMode = 3
            gradCachePalette = palette
            beautifulGradPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(palette.top, palette.middle, palette.bottom),
                null,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w, h, beautifulGradPaint)
    }

    private fun drawCoverBlurMode(canvas: Canvas, w: Float, h: Float) {
        canvas.drawColor(palette.middle)
        val cover = sourceCover
        if (cover != null && !cover.isRecycled) {
            val toDraw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                cover
            } else {
                if (staticBlurSourceRef !== cover || staticBlurCover == null) {
                    staticBlurSourceRef = cover
                    val small = Bitmap.createScaledBitmap(cover, 64, 64, true)
                    staticBlurCover = blurBitmapFast(small, 12)
                    if (staticBlurCover !== small) small.recycle()
                }
                staticBlurCover ?: cover
            }
            val scale = max(w / toDraw.width, h / toDraw.height) * 2.9f
            val dw = toDraw.width * scale
            val dh = toDraw.height * scale
            dstRect.set((w - dw) * 0.5f, (h - dh) * 0.5f, (w + dw) * 0.5f, (h + dh) * 0.5f)
            framePaint.alpha = (0.78f * 255f).roundToInt()
            canvas.drawBitmap(toDraw, null, dstRect, framePaint)
            framePaint.alpha = 255
        }
        if (gradCacheH != height || gradCacheMode != 2 || gradCachePalette != palette) {
            gradCacheH = height
            gradCacheMode = 2
            gradCachePalette = palette
            beautifulGradPaint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(
                    HalcyonPalette.withAlpha(palette.accent, 0.28f),
                    HalcyonPalette.withAlpha(palette.top, 0.42f),
                    HalcyonPalette.withAlpha(Color.BLACK, 0.34f)
                ),
                null,
                Shader.TileMode.CLAMP
            )
            beautifulOverlayPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0x0FFFFFFF, Color.TRANSPARENT, 0x52000000),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w, h, beautifulGradPaint)
        canvas.drawRect(0f, 0f, w, h, beautifulOverlayPaint)
    }

    private fun drawBeautifulLyricsMode(canvas: Canvas, w: Float, h: Float) {
        if (beautifulColorsDirty || beautifulColors.size < 7) {
            beautifulColorsDirty = false
            beautifulColors = sampleBeautifulLyricsColors(sourceCover, palette)
        }
        val durationMs = (960_000L / beautifulSpeed.coerceIn(5, 60)).coerceIn(16_000L, 192_000L)
        val elapsedMs = if (isActive && isPlaying) {
            pausedPhaseMs + (SystemClock.uptimeMillis() - phaseStartMs)
        } else {
            pausedPhaseMs
        }
        val drift = if (isActive && isPlaying) {
            ((elapsedMs % durationMs).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0.42f
        }
        val pulse = if (isPlaying) {
            0.5f + 0.5f * kotlin.math.sin(playbackPosMs / 760.0).toFloat()
        } else {
            0.36f
        }
        val brightness = (beautifulBrightness.coerceIn(30, 120) / 100f).coerceIn(0.3f, 1.2f)
        val sc = beautifulColors

        canvas.save()
        canvas.scale(1.08f, 1.08f, w * 0.5f, h * 0.5f)
        canvas.drawColor(palette.middle)

        beautifulGradPaint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(
                sc[0],
                HalcyonPalette.withAlpha(sc[1], (0.92f * brightness).coerceIn(0.55f, 1f)),
                sc[2]
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, beautifulGradPaint)

        val t = drift * kotlin.math.PI.toFloat() * 2f
        val cx = floatArrayOf(
            0.12f + 0.42f * kotlin.math.sin(t),
            0.86f + 0.36f * kotlin.math.cos(t * 2f + 0.35f),
            0.44f + 0.46f * kotlin.math.sin(t * 2f + 1.4f),
            0.72f + 0.42f * kotlin.math.cos(t + 2.1f)
        )
        val cy = floatArrayOf(
            0.18f + 0.34f * kotlin.math.cos(t),
            0.26f + 0.36f * kotlin.math.sin(t + 0.8f),
            0.58f + 0.32f * kotlin.math.cos(t * 3f + 0.25f),
            0.84f + 0.28f * kotlin.math.sin(t * 2f + 1.1f)
        )
        val alphas = floatArrayOf(
            ((0.70f + pulse * 0.18f) * brightness).coerceIn(0f, 1f),
            (0.66f * brightness).coerceIn(0f, 1f),
            (0.58f * brightness).coerceIn(0f, 1f),
            (0.72f * brightness).coerceIn(0f, 1f)
        )
        val rads = floatArrayOf(0.70f, 0.62f, 0.58f, 0.72f)
        val maxDim = max(w, h)
        for (i in 0 until 4) {
            val bx = cx[i] * w
            val by = cy[i] * h
            val r = (maxDim * rads[i]).coerceAtLeast(1f)
            val blobColor = HalcyonPalette.withAlpha(sc[3 + i], alphas[i])
            beautifulBlobPaint.shader = android.graphics.RadialGradient(
                bx, by, r,
                blobColor, Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            canvas.drawCircle(bx, by, r, beautifulBlobPaint)
        }
        canvas.restore()

        beautifulOverlayPaint.shader = LinearGradient(
            0f, h * 0.68f, 0f, h,
            Color.TRANSPARENT, 0x24000000, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, h * 0.68f, w, h, beautifulOverlayPaint)
    }

    private fun sampleBeautifulLyricsColors(bmp: Bitmap?, p: HalcyonPalette): IntArray {
        if (bmp == null || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) {
            return intArrayOf(p.top, p.accent, p.bottom, p.accent, p.top, Color.WHITE, p.bottom)
        }
        val coords = arrayOf(
            0.18f to 0.18f,
            0.78f to 0.20f,
            0.52f to 0.50f,
            0.22f to 0.78f,
            0.82f to 0.72f,
            0.50f to 0.28f,
            0.64f to 0.88f
        )
        val hsv = FloatArray(3)
        return IntArray(coords.size) { idx ->
            val (fx, fy) = coords[idx]
            val px = (bmp.width * fx).toInt().coerceIn(0, bmp.width - 1)
            val py = (bmp.height * fy).toInt().coerceIn(0, bmp.height - 1)
            val c = bmp.getPixel(px, py)
            Color.colorToHSV(c, hsv)
            if (hsv[1] < 0.08f) {
                c
            } else {
                hsv[1] = (hsv[1] * 1.55f).coerceIn(0.42f, 1f)
                hsv[2] = (hsv[2] * 1.18f).coerceIn(0.50f, 1f)
                Color.HSVToColor(hsv)
            }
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

internal class VideoBackdropView(
    context: Context,
    private val onVideoVisibilityChanged: () -> Unit
) : FrameLayout(context) {
    private companion object {
        const val FADE_IN_MS = 180L
        const val SEAM_TRANSITION_MS = 1_000L
        const val SEAM_FADE_START = 0.62f
    }

    private val seamPaint = Paint()
    private var seamFadeTop = 0f
    private var bottomColor = Color.TRANSPARENT
    private var lowerBackdropAlpha = 1f
    private var seamAnimator: ValueAnimator? = null
    var seamColor: Int? = null
        private set
    private val cropMatrix = Matrix()
    private var requestedRegionHeight = 0
    private var textureView: TextureView? = null
    private var videoWidth = 0
    private var videoHeight = 0
    var cropScaleY = 1f
        private set
    var cropScaleX = 1f
        private set
    val isVideoVisible: Boolean get() = alpha > 0f

    private val fadeIn = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = FADE_IN_MS
        addUpdateListener { animator ->
            val wasVisible = isVideoVisible
            alpha = animator.animatedValue as Float
            if (!wasVisible && isVideoVisible) onVideoVisibilityChanged()
        }
    }

    init {
        // 保持 VISIBLE，让 TextureView 在淡入前也能创建 Surface 和接收首帧。
        alpha = 0f
        clipChildren = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean = false

    fun setRegionHeight(height: Int) {
        requestedRegionHeight = height
        val texture = textureView ?: return
        val params = texture.layoutParams
        if (params.height == height) return
        if (isInLayout) {
            post {
                if (requestedRegionHeight == height) setRegionHeight(height)
            }
            return
        }
        params.height = height
        texture.layoutParams = params
    }

    fun attachVideoSurface(listener: TextureView.SurfaceTextureListener) {
        if (textureView != null) return
        val view = TextureView(context).apply {
            surfaceTextureListener = listener
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateVideoCrop()
                updateSeamGradient()
            }
        }
        textureView = view
        addView(view, LayoutParams(LayoutParams.MATCH_PARENT, requestedRegionHeight, Gravity.TOP))
    }

    fun detachVideo() {
        val view = textureView ?: return
        textureView = null
        videoWidth = 0
        videoHeight = 0
        cropScaleX = 1f
        cropScaleY = 1f
        removeView(view)
        view.surfaceTextureListener = null
    }

    fun showVideo() {
        if (textureView != null && !isVideoVisible && !fadeIn.isStarted) {
            fadeIn.start()
        }
    }

    fun hideVideo() {
        fadeIn.cancel()
        stopSeamAnimation()
        seamColor = null
        bottomColor = Color.TRANSPARENT
        seamPaint.shader = null
        if (isVideoVisible) {
            alpha = 0f
            onVideoVisibilityChanged()
        }
    }

    fun setSeamColors(seam: Int, bottom: Int, animate: Boolean) {
        stopSeamAnimation()
        val currentSeam = seamColor
        if (!animate || currentSeam == null) {
            applySeamColors(seam, bottom)
            return
        }
        val currentBottom = bottomColor
        seamAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SEAM_TRANSITION_MS
            addUpdateListener { animator ->
                val fraction = animator.animatedFraction
                applySeamColors(
                    HalcyonPalette.blendColors(currentSeam, seam, fraction),
                    HalcyonPalette.blendColors(currentBottom, bottom, fraction)
                )
            }
            start()
        }
    }

    fun stopSeamAnimation() {
        seamAnimator?.cancel()
        seamAnimator = null
    }

    fun setLowerBackdropAlpha(alpha: Float) {
        val clamped = alpha.coerceIn(0f, 1f)
        if (lowerBackdropAlpha == clamped) return
        lowerBackdropAlpha = clamped
        updateSeamGradient()
    }

    private fun applySeamColors(seam: Int, bottom: Int) {
        if (seamColor == seam && bottomColor == bottom) return
        seamColor = seam
        bottomColor = bottom
        updateSeamGradient()
    }

    /**
     * 取当前已渲染画面的缩略图，用于从视频首帧生成调色板和歌词区背景。
     * 保持画面宽高比，长边最多 [maxSize] 像素；必须在主线程调用。
     */
    fun captureFrameSample(maxSize: Int = 256): Bitmap? {
        val view = textureView ?: return null
        if (!view.isAvailable || view.width <= 0 || view.height <= 0) return null
        val scale = min(1f, maxSize.toFloat() / max(view.width, view.height))
        val width = (view.width * scale).roundToInt().coerceAtLeast(1)
        val height = (view.height * scale).roundToInt().coerceAtLeast(1)
        return runCatching { view.getBitmap(width, height) }.getOrNull()
    }

    fun readSeamSample(bitmap: Bitmap): Long? {
        val view = textureView ?: return null
        if (!view.isAvailable || view.width <= 0 || view.height <= 0) return null
        // A failed copy can leave the destination unchanged.
        bitmap.eraseColor(Color.TRANSPARENT)
        val startNs = System.nanoTime()
        runCatching { view.getBitmap(bitmap) }
        return System.nanoTime() - startNs
    }

    fun setVideoContentSize(width: Int, height: Int, rotation: Int) {
        // MediaCodec 已经旋转 Surface 输出，这里只交换宽高用于居中裁剪。
        val swap = rotation % 180 != 0
        videoWidth = if (swap) height else width
        videoHeight = if (swap) width else height
        updateVideoCrop()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateSeamGradient()
    }

    private fun updateSeamGradient() {
        val seam = seamColor
        val videoH = (textureView?.height ?: 0).coerceAtMost(height).toFloat()
        if (seam == null || videoH <= 0f) {
            seamPaint.shader = null
            invalidate()
            return
        }

        seamFadeTop = videoH * SEAM_FADE_START
        val seamStop = (videoH - seamFadeTop) / (height - seamFadeTop)
        val colors = intArrayOf(
            HalcyonPalette.withAlpha(seam, 0f),
            HalcyonPalette.withAlpha(seam, 0.18f),
            HalcyonPalette.withAlpha(seam, 0.58f),
            HalcyonPalette.withAlpha(seam, 0.90f),
            seam,
            HalcyonPalette.withAlpha(bottomColor, lowerBackdropAlpha)
        )
        val stops = floatArrayOf(0f, 0.35f * seamStop, 0.68f * seamStop, 0.88f * seamStop, seamStop, 1f)
        // When the video fills the view, keep the last stop fully opaque at its bottom edge.
        if (videoH == height.toFloat()) colors[colors.lastIndex] = seam
        seamPaint.shader = LinearGradient(0f, seamFadeTop, 0f, height.toFloat(), colors, stops, Shader.TileMode.CLAMP)
        invalidate()
    }

    private fun updateVideoCrop() {
        val texture = textureView ?: return
        val width = texture.width
        val height = texture.height
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val viewAspect = width.toFloat() / height
        val videoAspect = videoWidth.toFloat() / videoHeight
        cropScaleX = max(1f, videoAspect / viewAspect)
        cropScaleY = max(1f, viewAspect / videoAspect)
        cropMatrix.setScale(cropScaleX, cropScaleY, width * 0.5f, height * 0.5f)
        texture.setTransform(cropMatrix)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (seamPaint.shader != null) {
            canvas.drawRect(0f, seamFadeTop, width.toFloat(), height.toFloat(), seamPaint)
        }
    }
}

/**
 * Exact Halcyon `MiniLyricsEdgeFeather` matching `miniLyricsEdgeFeather(16.dp, 16.dp)`.
 */
class EdgeFeatherFrameLayout(
    context: Context,
    private val topEdgeDp: Float = 16f,
    private val bottomEdgeDp: Float = 16f
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private var cachedHeight = -1
    private var currentBottomFeatherDp: Float = bottomEdgeDp
    private var currentBottomClearPx: Float = 0f
    private var clearZoneAnimator: ValueAnimator? = null
    var onTouchObserver: ((MotionEvent) -> Unit)? = null

    init {
        setWillNotDraw(false)
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun setBottomClearZone(clearPx: Float, featherDp: Float = bottomEdgeDp, animate: Boolean = true) {
        val targetClear = clearPx.coerceAtLeast(0f)
        val targetFeather = featherDp.coerceAtLeast(4f)
        clearZoneAnimator?.cancel()
        clearZoneAnimator = null

        if (abs(currentBottomClearPx - targetClear) < 0.5f && abs(currentBottomFeatherDp - targetFeather) < 0.2f) {
            return
        }

        if (!animate || height <= 0) {
            currentBottomClearPx = targetClear
            currentBottomFeatherDp = targetFeather
            rebuildMaskAndEffect()
            invalidate()
            return
        }

        val startClear = currentBottomClearPx
        val startFeather = currentBottomFeatherDp
        clearZoneAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                currentBottomClearPx = startClear + (targetClear - startClear) * f
                currentBottomFeatherDp = startFeather + (targetFeather - startFeather) * f
                rebuildMaskAndEffect()
                invalidate()
            }
            start()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(ev)
        val observer = onTouchObserver
        if (observer != null) {
            observer.invoke(ev)
            return true
        }
        return handled
    }

    override fun onDetachedFromWindow() {
        clearZoneAnimator?.cancel()
        clearZoneAnimator = null
        super.onDetachedFromWindow()
    }

    private fun rebuildMaskAndEffect() {
        val h = height.toFloat()
        if (h <= 2f || width <= 0) return

        val topPx = topEdgeDp * density
        val bottomFeatherPx = currentBottomFeatherDp * density
        val topFrac = (topPx / h).coerceIn(0.005f, 0.22f)
        val clearFrac = (currentBottomClearPx / h).coerceIn(0f, 0.58f)
        val botFadeEnd = (1f - clearFrac).coerceIn(topFrac + 0.04f, 1f)
        val maxFeatherFrac = (botFadeEnd - topFrac - 0.02f).coerceAtLeast(0.01f)
        val botFrac = (bottomFeatherPx / h).coerceIn(0.005f, min(0.24f, maxFeatherFrac))
        val botFadeStart = (botFadeEnd - botFrac).coerceAtLeast(topFrac + 0.01f)

        val shaderPositions = if (botFadeEnd < 0.999f) {
            floatArrayOf(0f, topFrac, botFadeStart, botFadeEnd, 1f)
        } else {
            floatArrayOf(0f, topFrac, botFadeStart, 1f)
        }
        val shaderColors = if (botFadeEnd < 0.999f) {
            intArrayOf(Color.TRANSPARENT, Color.WHITE, Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT)
        } else {
            intArrayOf(Color.TRANSPARENT, Color.WHITE, Color.WHITE, Color.TRANSPARENT)
        }
        maskPaint.shader = LinearGradient(0f, 0f, 0f, h, shaderColors, shaderPositions, Shader.TileMode.CLAMP)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setRenderEffect(
                createEdgeRenderEffect(
                    height = h,
                    topFrac = topFrac,
                    botFadeStart = botFadeStart,
                    botFadeEnd = botFadeEnd,
                    radius = 2.8f * density
                )
            )
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val h = height.toFloat()
        val w = width.toFloat()
        if (h <= 2f || w <= 0f) return

        if (cachedHeight != height) {
            cachedHeight = height
            rebuildMaskAndEffect()
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            canvas.drawRect(0f, 0f, w, h, maskPaint)
        }
    }

    private fun createEdgeRenderEffect(
        height: Float,
        topFrac: Float,
        botFadeStart: Float,
        botFadeEnd: Float,
        radius: Float
    ): RenderEffect {
        fun buildMask(soft: Boolean): RenderEffect {
            val positions = ArrayList<Float>(20)
            val colors = ArrayList<Int>(20)
            fun alpha(t: Float): Float {
                val fade = t * t * (3f - 2f * t)
                return if (soft) fade * (1f - fade) else fade * fade
            }
            for (step in 0..8) {
                val t = step / 8f
                positions.add(topFrac * t)
                colors.add(Color.argb((alpha(t) * 255f).roundToInt(), 255, 255, 255))
            }
            val span = (botFadeEnd - botFadeStart).coerceAtLeast(0.005f)
            for (step in 0..8) {
                val frac = step / 8f
                val t = 1f - frac
                positions.add(botFadeStart + span * frac)
                colors.add(Color.argb((alpha(t) * 255f).roundToInt(), 255, 255, 255))
            }
            if (botFadeEnd < 0.999f) {
                positions.add(1f)
                colors.add(Color.TRANSPARENT)
            }
            val shader = LinearGradient(
                0f, 0f, 0f, height,
                colors.toIntArray(),
                positions.toFloatArray(),
                Shader.TileMode.CLAMP
            )
            return RenderEffect.createShaderEffect(shader)
        }

        val input = RenderEffect.createOffsetEffect(0f, 0f)
        val blurred = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL)
        val crispEdges = RenderEffect.createBlendModeEffect(input, buildMask(false), BlendMode.DST_IN)
        val blurredEdges = RenderEffect.createBlendModeEffect(blurred, buildMask(true), BlendMode.DST_IN)
        return RenderEffect.createBlendModeEffect(crispEdges, blurredEdges, BlendMode.PLUS)
    }
}

/**
 * Exact Halcyon `GlowGlowProgressBar` using Halcyon's AGSL `RuntimeShader` and luminous
 * head sprite (`API 33+`), expanding smoothly from `4.5dp` to `9.5dp` while scrubbing.
 */
class HalcyonGlowSeekBar(context: Context) : View(context) {
    var onSeekPreview: ((Float?) -> Unit)? = null
    var onSeekCommit: ((Float) -> Unit)? = null
    var onTouchActivity: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var progressFraction: Float = 0f
    private var draggingFraction: Float? = null
    private var baseColor: Int = Color.WHITE
    private var currentTrackHeightPx: Float = 4.5f * density
    private var currentGlowAlpha: Float = 0.78f
    private var heightAnimator: ValueAnimator? = null
    private var offsetMode: Boolean = false
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var hasDragged: Boolean = false

    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var runtimeShader: RuntimeShader? = null
    private var headBitmapShader: BitmapShader? = null
    private var headWidth = 75f
    private var headHeight = 38f

    init {
        configureShader()
    }

    fun setContentColor(color: Int) {
        if (baseColor != color) {
            baseColor = color
            invalidate()
        }
    }

    fun setProgressFraction(fraction: Float) {
        if (draggingFraction != null) return
        val clamped = fraction.coerceIn(0f, 1f)
        if (abs(clamped - progressFraction) > 0.0006f) {
            progressFraction = clamped
            invalidate()
        }
    }

    fun setOffsetMode(enabled: Boolean) {
        if (offsetMode != enabled) {
            offsetMode = enabled
            draggingFraction = null
            invalidate()
        }
    }

    private fun animateTrackHeight(expanded: Boolean) {
        val targetH = (if (expanded) 9.5f else 4.5f) * density
        val startH = currentTrackHeightPx
        val targetAlpha = if (expanded) 1.0f else 0.78f
        val startAlpha = currentGlowAlpha
        heightAnimator?.cancel()
        heightAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (expanded) 180L else 220L
            interpolator = if (expanded) OvershootInterpolator(1.15f) else DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                currentTrackHeightPx = startH + (targetH - startH) * t
                currentGlowAlpha = startAlpha + (targetAlpha - startAlpha) * t
                invalidate()
            }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val usableW = width.toFloat().coerceAtLeast(1f)
        val fraction = if (offsetMode) {
            val thumbR = 5.5f * density
            val minX = thumbR
            val maxX = (usableW - thumbR).coerceAtLeast(minX)
            ((event.x - minX) / (maxX - minX).coerceAtLeast(1f)).coerceIn(0f, 1f)
        } else {
            (event.x / usableW).coerceIn(0f, 1f)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                onTouchActivity?.invoke()
                downX = event.x
                downY = event.y
                hasDragged = false
                draggingFraction = fraction
                animateTrackHeight(true)
                onSeekPreview?.invoke(fraction)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (!hasDragged && dx > touchSlop) {
                    hasDragged = true
                } else if (!hasDragged && dy > touchSlop * 1.4f && dx < touchSlop * 0.5f) {
                    return false
                }
                onTouchActivity?.invoke()
                draggingFraction = fraction
                onSeekPreview?.invoke(fraction)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                onTouchActivity?.invoke()
                draggingFraction = null
                progressFraction = fraction
                animateTrackHeight(false)
                onSeekPreview?.invoke(null)
                onSeekCommit?.invoke(fraction)
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                draggingFraction = null
                animateTrackHeight(false)
                onSeekPreview?.invoke(null)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize((260f * density).roundToInt(), widthMeasureSpec),
            resolveSize((40f * density).roundToInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val shown = draggingFraction ?: progressFraction

        if (offsetMode) {
            val cy = h * 0.5f
            val th = currentTrackHeightPx.coerceAtMost(h)
            val r = th * 0.5f
            val top = cy - r
            fallbackPaint.color = HalcyonPalette.withAlpha(baseColor, 0.22f)
            canvas.drawRoundRect(0f, top, w, top + th, r, r, fallbackPaint)

            val cx = w * 0.5f
            val tickW = 2f * density
            val tickH = (th + 6f * density).coerceAtMost(h - 4f * density)
            fallbackPaint.color = HalcyonPalette.withAlpha(baseColor, 0.48f)
            canvas.drawRoundRect(
                cx - tickW * 0.5f, cy - tickH * 0.5f,
                cx + tickW * 0.5f, cy + tickH * 0.5f,
                tickW * 0.5f, tickW * 0.5f, fallbackPaint
            )

            val thumbR = (if (draggingFraction != null) 6.5f else 5.0f) * density
            val minX = thumbR
            val maxX = (w - thumbR).coerceAtLeast(minX)
            val tx = minX + (maxX - minX) * shown
            val fillLeft = min(cx, tx)
            val fillRight = max(cx, tx)
            if (fillRight > fillLeft) {
                fallbackPaint.color = HalcyonPalette.withAlpha(
                    baseColor,
                    if (draggingFraction != null) 0.90f else 0.74f
                )
                canvas.drawRoundRect(fillLeft, top, fillRight, top + th, r, r, fallbackPaint)
            }
            if (draggingFraction != null) {
                fallbackPaint.color = HalcyonPalette.withAlpha(baseColor, 0.24f)
                canvas.drawCircle(tx, cy, 11f * density, fallbackPaint)
            }
            fallbackPaint.color = HalcyonPalette.withAlpha(baseColor, 0.98f)
            canvas.drawCircle(tx, cy, thumbR, fallbackPaint)
            return
        }

        val shader = runtimeShader
        if (shader == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val th = currentTrackHeightPx.coerceAtMost(h)
            val top = (h - th) * 0.5f
            val r = th * 0.5f
            fallbackPaint.color = HalcyonPalette.withAlpha(baseColor, 0.22f)
            canvas.drawRoundRect(0f, top, w, top + th, r, r, fallbackPaint)
            if (shown > 0f) {
                fallbackPaint.color = HalcyonPalette.withAlpha(baseColor, if (draggingFraction != null) 0.96f else 0.85f)
                canvas.drawRoundRect(0f, top, w * shown, top + th, r, r, fallbackPaint)
            }
            return
        }

        val trackHeight = currentTrackHeightPx.coerceAtMost(h)
        shader.setFloatUniform("uResolution", floatArrayOf(w, h))
        shader.setFloatUniform("uTrackCanvasSize", floatArrayOf(w, h))
        shader.setFloatUniform("uTrackPosition", floatArrayOf(0f, h / 2f))
        shader.setFloatUniform("uTrackSize", floatArrayOf(w, trackHeight))
        shader.setFloatUniform("uHeadSize", floatArrayOf(headWidth, headHeight))
        shader.setFloatUniform("uTrackProgress", shown)
        shader.setFloatUniform("uHeadGlowAlpha", currentGlowAlpha)
        shader.setFloatUniform("uHdrBoost", 1f)
        shader.setFloatUniform("uHdrGain", 1f)
        shader.setIntUniform("uIsRtl", if (layoutDirection == LAYOUT_DIRECTION_RTL) 1 else 0)
        shader.setFloatUniform(
            "uContentColor",
            Color.red(baseColor) / 255f,
            Color.green(baseColor) / 255f,
            Color.blue(baseColor) / 255f
        )
        canvas.drawRect(0f, 0f, w, h, shaderPaint)
    }

    private fun configureShader() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        runCatching {
            val shader = RuntimeShader(HIGH_END_SHADER)
            val inputShader = headBitmapShader ?: createHeadBitmapShader().also { headBitmapShader = it }
            shader.setInputShader("uTex", inputShader)
            runtimeShader = shader
            shaderPaint.shader = shader
        }
    }

    private fun createHeadBitmapShader(): BitmapShader {
        val bytes = Base64.decode(HEAD_PNG_BASE64, Base64.DEFAULT)
        val original = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        val w = original.width
        val h = original.height
        val clean = original.copy(Bitmap.Config.ARGB_8888, true)
        val pixels = IntArray(w * h)
        clean.getPixels(pixels, 0, w, 0, 0, w, h)
        for (y in 0 until h) {
            for (x in 0 until 3) pixels[y * w + x] = 0
            pixels[y * w + (w - 1)] = 0
        }
        for (x in 0 until w) {
            pixels[x] = 0
            pixels[(h - 1) * w + x] = 0
        }
        clean.setPixels(pixels, 0, w, 0, 0, w, h)
        headWidth = w.toFloat()
        headHeight = h.toFloat()
        return BitmapShader(clean, Shader.TileMode.DECAL, Shader.TileMode.DECAL)
    }

    companion object {
        private const val HEAD_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAEsAAAAmCAQAAAAmLa7lAAAD9UlEQVRYw+2YvY7dNhBGz1CU7rpNkyJd3v8l7JcIkARxkSBO5WKdhe31ipOCI2r4p12nCBDAurgSRVHi0TfD4VDwbfuPNpW+XB9VfI2Kv+Nqk38PcvFMrY59A81PEv0KLBXRy+4F0HJn7jzXjV9TG0A9kWdg8gIlZPoaHm3eSu1/nKmHHYPJBKo/azUSe7BUeDQq4vZaALW6NkCLF/qcGkj51wAygJHOkKmYMaEFCQ82BFAZIM330p0diNJA1jplqFRqnGatXnGoEhcI/b8vhWLcZEDZARKJUOmlY72i02qmTVv2GL5WuutKAJREAhJiaI0Bh75VhYORMnNNapizlNU6/UkIBhYA2MtzFAG9MKJMwKQpn2gey/9CFd8CyUwpCLtBK8mekUZmjJXD9+NMOnPVMBSUFu70noSS2FGUgAKB3bS0ENzqFQfu3YLkt/JqBDsPpRxYSimwNIgZ7JEPPPCZZEYV03Lg9lG9DocaR2dL6Th3u1jNSrSajZWFhciNyMLCSuSOaPdEghlTeeB3fuJPPpVxKsX9OyOK63KxR8XSxVbOVzY7rtxYWdiI3NjK8Y7VSq9YWVkJBKKNQeUjv/Ga1/xhY1K7GaEy4kJkJbKxWrcrWzluhpQBcruboRzl3G6zFhlwYyMgxaOEL3zPzjvec1+0Or2sU0uKIrE8+EBaXWd1/Vp0OtocLxaLsRcLFHm78R0/8gN3fCjjfWLE4JKPNvWQKharywRSGbWhuRMLoPl6KnMik1xDxxlftMEr5poHQiKx80Qi8cTGbjUbSmIDdvZm+lWHFoAFWFyu8MR73vKOjxVUmmHtQGLns8l/7LPHLY3Db9xKKRsze9idtX9lnhe5YytYAeFvfuUNv/DJAqzOU5soqgk1vagiUg4QUoa62HEpNZsLChsLwUZibnNjNZcXFoR73vIzf/HFQeWYJiqjcKrWIE8OMgioZ1ANLqjm7gJi0MECjQCL+a2apyUeueeBR8snzrwCXpAGamV5sf05saZqPsRhSjM5qfPUw1t3K2mXdeEVi91i4Myz68UDnaNKidPB2oaCSYnt5xDK++Rqq0Dqzeiz0+cyTumm8HkWcQSDFmw3rL261rl8nTT3YEwzriPm9flWndhkJIpax1maQ5VU5tkM9Tpvl2HCSAm9HuwEPf1rrNY052Ky3JJhukiVy3u1ai9TB+uWsd7lx+tEmayDdIpWZ+/iBk+9RtQSHs4sS6dGHK6qZbh+brG1Wyd6z6KDa5awz6yqLxb8Mvz4IdU6+/wcQjXF+2vJxibXK+qLLzYZ7/iy0qyOZh9Jrr4AHZFe6rj+gk8jX/cxqQVtzqvUzl/LIO0cOKv7tv2Pt38A9nPaiTc6xcoAAAAASUVORK5CYII="

        private val HIGH_END_SHADER = """
            uniform vec2 uResolution;
            uniform shader uTex;
            uniform float uTrackProgress;
            uniform vec2 uTrackSize;
            uniform vec2 uTrackPosition;
            uniform vec2 uTrackCanvasSize;
            uniform vec2 uHeadSize;
            uniform float uHeadGlowAlpha;
            uniform float uHdrBoost;
            uniform float uHdrGain;
            uniform int uIsRtl;
            uniform vec3 uContentColor;

            vec4 alphaBlend(vec4 src, vec4 dst) {
                vec3 color = src.rgb + (1.0 - src.a) * dst.rgb;
                float alpha = src.a + dst.a * (1.0 - src.a);
                return vec4(color, alpha);
            }

            float rbx(in vec2 p, in vec2 b, in vec4 r) {
                r.xy = (p.x > 0.0) ? r.xy : r.zw;
                r.x = (p.y > 0.0) ? r.x : r.y;
                vec2 q = abs(p) - b + r.x;
                return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r.x;
            }

            float capsule(in vec2 uv, in vec2 pos, in vec2 size) {
                vec2 p = uv - vec2(0.5);
                p.x *= uResolution.x / uResolution.y;
                vec2 b = size / uResolution.y / 2.0;
                p.y += (uResolution.y / 2.0 - pos.y - size.y / 2.0) / uResolution.y;
                p.x -= pos.x / uResolution.y + b.x - uResolution.x / uResolution.y / 2.0;
                vec4 r = vec4(min(size.x, size.y) / uResolution.y / 2.0);
                return rbx(p, b, r);
            }

            vec4 draw_track(in vec2 uv) {
                float d = capsule(uv, vec2(uTrackPosition.x, uResolution.y - uTrackPosition.y - uTrackSize.y / 2.0), uTrackSize);
                float a = smoothstep(1.0 / uResolution.y, -1.0 / uResolution.y, d);
                return vec4(0.2 * a);
            }

            vec4 draw_track_progress(in vec2 uv, in float progress) {
                float m = min(uTrackSize.x, uTrackSize.y);
                vec2 size = uTrackSize;
                size.x = mix(m, uTrackSize.x, progress);
                float d = capsule(uv, vec2(uTrackPosition.x, uResolution.y - uTrackPosition.y - uTrackSize.y / 2.0), size);
                float fillGain = clamp(uHdrBoost, 1.0, 1.65);
                float a = smoothstep(1.0 / uResolution.y, -1.0 / uResolution.y, d) * 0.6 * fillGain;

                vec2 hsize = vec2(75.0, 38.0) * 2.7551020408;
                float thight = 6.0 * 2.7551020408;
                float xoffset = 52.0 * 2.7551020408;
                vec2 st = uv;
                st.x = (st.x - uTrackPosition.x / uResolution.x) / (uTrackSize.x / uResolution.x);
                st.y -= (uResolution.y - uTrackPosition.y - uTrackSize.y / 2.0) / uResolution.y;
                st.y *= uResolution.y / uTrackSize.y;
                float startFade = smoothstep(0.0, uTrackSize.y / uTrackSize.x * (hsize.x / hsize.y) * 1.5, st.x);
                st.x -= mix(uTrackSize.y / 2.0, uTrackSize.x - uTrackSize.y / 2.0, progress) / uTrackSize.x;
                st.y -= 0.5;
                float headScale = clamp(uTrackSize.y / thight, 0.75, 1.15);
                st.x /= headScale * (hsize.x / uTrackSize.x);
                st.y /= headScale * (hsize.y / uTrackSize.y);
                st.y += 0.5;
                st.x -= -xoffset / hsize.x;
                vec2 clampedSt = clamp(st, 0.0, 1.0);
                float inBounds = step(0.0, st.x) * step(st.x, 1.0) * step(0.0, st.y) * step(st.y, 1.0);
                vec4 head = uTex.eval(clampedSt * uHeadSize) * (startFade * uHeadGlowAlpha * inBounds * fillGain);
                vec4 blended = alphaBlend(head, vec4(a));
                float t = clamp(1.0 - 1.0 / max(uHdrBoost, 1.0), 0.0, 1.0);
                blended.rgb = mix(blended.rgb, vec3(1.0) * blended.a + blended.rgb * (1.0 - blended.a), t);
                blended.rgb = min(blended.rgb, vec3(1.0));
                blended.a = min(blended.a, 1.0);
                blended.rgb *= max(uHdrGain, 1.0);
                return blended;
            }

            vec4 main(vec2 fragCoord) {
                vec2 vUv = fragCoord / uResolution;
                if (uIsRtl == 1) {
                    vUv.x = 1.0 - vUv.x;
                }
                vec4 color = vec4(0.0);
                color = alphaBlend(draw_track(vUv), color);
                color = alphaBlend(draw_track_progress(vUv, uTrackProgress), color);
                return vec4(color.rgb * uContentColor, color.a);
            }
        """.trimIndent()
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
