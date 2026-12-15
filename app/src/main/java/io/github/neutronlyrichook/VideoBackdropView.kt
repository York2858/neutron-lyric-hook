package io.github.neutronlyrichook

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.widget.FrameLayout
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal class VideoBackdropView(
    context: Context,
    private val onVideoAlphaChanged: (Boolean) -> Unit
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

    private var morph = 1f
    private var readyAlpha = 0f

    fun setMorphProgress(progress: Float) {
        morph = progress
        updateOpacity()
    }

    private fun updateOpacity() {
        val next = CoverVideoTransition.opacity(morph, readyAlpha)
        if (next == alpha) return
        val wasVisible = isVideoVisible
        alpha = next
        onVideoAlphaChanged(wasVisible != isVideoVisible)
    }

    private val fadeIn = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = FADE_IN_MS
        addUpdateListener { animator ->
            readyAlpha = animator.animatedValue as Float
            updateOpacity()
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
        if (textureView == null || readyAlpha == 1f || fadeIn.isStarted) return
        if (morph > 0f) {
            readyAlpha = 1f
            updateOpacity()
        } else {
            fadeIn.start()
        }
    }

    fun hideVideo() {
        fadeIn.cancel()
        stopSeamAnimation()
        seamColor = null
        bottomColor = Color.TRANSPARENT
        seamPaint.shader = null
        readyAlpha = 0f
        updateOpacity()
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
