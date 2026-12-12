package io.github.neutronlyrichook

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** Fade and soften only the top and bottom edges of the scrolling content. */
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
    private val edgeShader = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { RuntimeShader(EDGE_SHADER) }.getOrNull()
    } else null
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setRenderEffect(createEdgeRenderEffect(h, topFrac, botFadeStart, botFadeEnd, 2.8f * density))
            return
        }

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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && edgeShader != null) {
            edgeShader.setFloatUniform("edges", topFrac * height, botFadeStart * height, botFadeEnd * height)
            edgeShader.setFloatUniform("stepPx", radius * 1.414214f)
            return RenderEffect.createRuntimeShaderEffect(edgeShader, "content")
        }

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

    private companion object {
        // Match the two mask weights in one pass. The center needs only one texture read.
        // Approximate the Gaussian inside the narrow fades with a 3x3 binomial kernel.
        const val EDGE_SHADER = """
            uniform shader content;
            uniform float3 edges;
            uniform float stepPx;

            half4 main(float2 p) {
                if (p.y >= edges.z) return half4(0);
                half4 center = content.eval(p);
                if (p.y >= edges.x && p.y <= edges.y) return center;
                float a = smoothstep(0.0, edges.x, p.y) * (1.0 - smoothstep(edges.y, edges.z, p.y));
                float2 dx = float2(stepPx, 0.0);
                float2 dy = float2(0.0, stepPx);
                half4 sides = content.eval(p - dx) + content.eval(p + dx)
                            + content.eval(p - dy) + content.eval(p + dy);
                half4 corners = content.eval(p - dx - dy) + content.eval(p + dx - dy)
                              + content.eval(p - dx + dy) + content.eval(p + dx + dy);
                half4 soft = center * 0.25 + sides * 0.125 + corners * 0.0625;
                return mix(soft, center, a) * a;
            }
        """
    }
}
