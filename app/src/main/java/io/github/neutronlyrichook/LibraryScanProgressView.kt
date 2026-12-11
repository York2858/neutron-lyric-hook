package io.github.neutronlyrichook

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

internal class LibraryScanProgressView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.25f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
        textSize = 8.5f * density
    }
    private val bounds = RectF()
    private var progress: PlaybackStateStore.LibraryScanProgress? = null
    private var fraction = 0f
    private var text = ""

    init {
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun bind(value: PlaybackStateStore.LibraryScanProgress?) {
        if (progress == value) return
        progress = value
        fraction = if (value != null && value.totalSources > 0) {
            value.completedSources.toFloat() / value.totalSources
        } else 0f
        text = if (value == null || value.totalSources == 0) "…" else "${(fraction * 100).toInt()}%"
        contentDescription = when {
            value == null -> null
            value.finished -> "扫描完成，已处理 ${value.totalSources} 个音乐源"
            value.totalSources == 0 -> "正在准备扫描"
            else -> "正在扫描，已完成 ${value.completedSources}/${value.totalSources} 个音乐源"
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val radius = minOf(w, h) / 2f - 3f * density
        val cx = w / 2f
        val cy = h / 2f
        bounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
    }

    override fun onDraw(canvas: Canvas) {
        val value = progress ?: return
        val color = if (value.finished) 0xFF63D99B.toInt() else 0xFFFF6267.toInt()
        ring.color = color
        ring.alpha = 65
        canvas.drawOval(bounds, ring)
        ring.alpha = 255
        if (fraction == 0f) {
            canvas.drawPoint(bounds.centerX(), bounds.top, ring)
        } else {
            canvas.drawArc(bounds, -90f, fraction * 360f, false, ring)
        }
        label.color = color
        val centerY = bounds.centerY() - (label.ascent() + label.descent()) / 2f
        canvas.drawText(text, bounds.centerX(), centerY, label)
    }
}
