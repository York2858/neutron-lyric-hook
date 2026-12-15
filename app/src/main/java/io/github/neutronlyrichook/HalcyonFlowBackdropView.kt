package io.github.neutronlyrichook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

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
    private var sourceMostlyMonochrome: Boolean = false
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

    // Worker-only scratch space. Published frames may still be in use by RenderThread.
    private var flowBuffer: Bitmap? = null
    private val flowCanvas = Canvas()
    private val flowMatrix = Matrix()
    private val flowBlur = BlurBuffer()

    private class BlurBuffer {
        var pixels = IntArray(0)
        var temp = IntArray(0)
    }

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
    private var beautifulShaderW = -1f
    private var beautifulShaderH = -1f
    private var beautifulShaderBrightness = -1
    private var beautifulShaderColorsRef: IntArray? = null
    private val beautifulBlobShaders = arrayOfNulls<android.graphics.RadialGradient>(4)
    private val beautifulBlobMatrix = Matrix()
    private val beautifulCx = FloatArray(4)
    private val beautifulCy = FloatArray(4)
    private val beautifulAlphas = FloatArray(4)
    private val beautifulRads = floatArrayOf(0.70f, 0.62f, 0.58f, 0.72f)

    private val vividArtFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(2.5f) })
    private val monoArtFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0.18f) })

    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = true
        colorFilter = vividArtFilter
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
        // BeautifulLyrics already has its own frame scheduler.
        playbackPosMs = posMs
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
        sourceMostlyMonochrome = HalcyonPalette.isMostlyMonochrome(sourceCover)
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

    fun release() {
        mainHandler.removeCallbacks(frameScheduler)
        pendingRender = false
        contentGeneration++
        worker.shutdownNow()
    }

    fun setPlaybackActive(active: Boolean, playing: Boolean) {
        if (worker.isShutdown) return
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
        if (worker.isShutdown || backgroundMode != 0 || width <= 0 || height <= 0 || cover.isRecycled) return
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
        val monochrome = sourceMostlyMonochrome

        worker.execute {
            val bmp = runCatching {
                createAppleFlowFrameBitmap(cover, vw, vh, scaledTimeMs, blurR, washPrimary, washSecondary, monochrome)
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
        washSecondaryArgb: Int,
        monochrome: Boolean
    ): Bitmap {
        artPaint.colorFilter = if (monochrome) monoArtFilter else vividArtFilter
        val downsample = if (densityDpi >= 420) 24f else 16f
        val w = ((viewportW * 1.3f) / downsample).roundToInt().coerceAtLeast(4)
        val h = ((viewportH * 1.3f) / downsample).roundToInt().coerceAtLeast(4)
        val frame = flowBuffer?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                flowBuffer = it
                flowCanvas.setBitmap(it)
            }
        frame.eraseColor(Color.TRANSPARENT)
        val canvas = flowCanvas

        val diagonal = (max(w, h) * 1.3f).roundToInt().coerceAtLeast(1).toFloat()
        val coverScale = diagonal / max(cover.height, 1)
        val translateX = -(diagonal - w) / 2f
        val translateY = -(diagonal - h) / 2f
        val rotatePivot = diagonal / 2f
        val centerX = w / 2f
        val centerY = h / 2f

        val matrix = flowMatrix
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

        val cropW = (w / 1.3f).roundToInt().coerceIn(1, w)
        val cropH = (h / 1.3f).roundToInt().coerceIn(1, h)
        return blurBitmapFast(frame, blurRadius, flowBlur, cropW, cropH)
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

    private fun blurBitmapFast(
        bitmap: Bitmap,
        radius: Int,
        buffer: BlurBuffer,
        cropWidth: Int = bitmap.width,
        cropHeight: Int = bitmap.height
    ): Bitmap {
        val r = radius.coerceIn(1, 25)
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 1 || height <= 1) return bitmap
        val count = width * height
        if (buffer.pixels.size < count) buffer.pixels = IntArray(count)
        if (buffer.temp.size < count) buffer.temp = IntArray(count)
        val pixels = buffer.pixels
        val temp = buffer.temp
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

        // Copy just the visible center from the blurred pixels, retaining the full blur margin.
        val offset = ((height - cropHeight) / 2) * width + (width - cropWidth) / 2
        val result = Bitmap.createBitmap(cropWidth, cropHeight, Bitmap.Config.ARGB_8888)
        result.setPixels(pixels, offset, width, 0, 0, cropWidth, cropHeight)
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
                    // A previous flow render can still be using its buffers during a mode switch.
                    staticBlurCover = blurBitmapFast(small, 12, BlurBuffer())
                    if (small !== cover && staticBlurCover !== small) small.recycle()
                }
                staticBlurCover ?: cover
            }
            val scale = max(w / toDraw.width, h / toDraw.height) * 2.9f
            val dw = toDraw.width * scale
            val dh = toDraw.height * scale
            dstRect.set((w - dw) * 0.5f, (h - dh) * 0.5f, (w + dw) * 0.5f, (h + dh) * 0.5f)
            framePaint.alpha = (0.78f * 255f).roundToInt()
            framePaint.colorFilter = if (sourceMostlyMonochrome) monoArtFilter else null
            canvas.drawBitmap(toDraw, null, dstRect, framePaint)
            framePaint.colorFilter = null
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
        val brightnessKey = beautifulBrightness.coerceIn(30, 120)
        if (beautifulShaderW != w || beautifulShaderH != h ||
            beautifulShaderBrightness != brightnessKey || beautifulShaderColorsRef !== sc
        ) {
            beautifulShaderW = w
            beautifulShaderH = h
            beautifulShaderBrightness = brightnessKey
            beautifulShaderColorsRef = sc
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
            beautifulOverlayPaint.shader = LinearGradient(
                0f, h * 0.68f, 0f, h,
                Color.TRANSPARENT, 0x24000000, Shader.TileMode.CLAMP
            )
            for (i in 0 until 4) {
                beautifulBlobShaders[i] = android.graphics.RadialGradient(
                    0f, 0f, 1f,
                    sc[3 + i] or (0xFF shl 24), Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
            }
        }

        canvas.save()
        canvas.scale(1.08f, 1.08f, w * 0.5f, h * 0.5f)
        canvas.drawColor(palette.middle)
        canvas.drawRect(0f, 0f, w, h, beautifulGradPaint)

        val t = drift * kotlin.math.PI.toFloat() * 2f
        beautifulCx[0] = 0.12f + 0.42f * kotlin.math.sin(t)
        beautifulCx[1] = 0.86f + 0.36f * kotlin.math.cos(t * 2f + 0.35f)
        beautifulCx[2] = 0.44f + 0.46f * kotlin.math.sin(t * 2f + 1.4f)
        beautifulCx[3] = 0.72f + 0.42f * kotlin.math.cos(t + 2.1f)
        beautifulCy[0] = 0.18f + 0.34f * kotlin.math.cos(t)
        beautifulCy[1] = 0.26f + 0.36f * kotlin.math.sin(t + 0.8f)
        beautifulCy[2] = 0.58f + 0.32f * kotlin.math.cos(t * 3f + 0.25f)
        beautifulCy[3] = 0.84f + 0.28f * kotlin.math.sin(t * 2f + 1.1f)
        beautifulAlphas[0] = ((0.70f + pulse * 0.18f) * brightness).coerceIn(0f, 1f)
        beautifulAlphas[1] = (0.66f * brightness).coerceIn(0f, 1f)
        beautifulAlphas[2] = (0.58f * brightness).coerceIn(0f, 1f)
        beautifulAlphas[3] = (0.72f * brightness).coerceIn(0f, 1f)
        val maxDim = max(w, h)
        for (i in 0 until 4) {
            val bx = beautifulCx[i] * w
            val by = beautifulCy[i] * h
            val r = (maxDim * beautifulRads[i]).coerceAtLeast(1f)
            val shader = beautifulBlobShaders[i] ?: continue
            beautifulBlobMatrix.setScale(r, r)
            beautifulBlobMatrix.postTranslate(bx, by)
            shader.setLocalMatrix(beautifulBlobMatrix)
            beautifulBlobPaint.shader = shader
            beautifulBlobPaint.alpha = (beautifulAlphas[i] * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(bx, by, r, beautifulBlobPaint)
        }
        canvas.restore()

        canvas.drawRect(0f, h * 0.68f, w, h, beautifulOverlayPaint)
    }

    private fun sampleBeautifulLyricsColors(bmp: Bitmap?, p: HalcyonPalette): IntArray {
        if (bmp == null || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) {
            return intArrayOf(p.top, p.accent, p.bottom, p.accent, p.top, Color.WHITE, p.bottom)
        }
        if (sourceMostlyMonochrome) {
            val midHighlight = HalcyonPalette.lightenColor(p.top, 0.22f)
            val softSilver = HalcyonPalette.lightenColor(p.top, 0.38f)
            return intArrayOf(p.top, p.middle, p.bottom, midHighlight, p.top, softSilver, p.bottom)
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
