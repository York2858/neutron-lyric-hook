package io.github.neutronlyrichook

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
