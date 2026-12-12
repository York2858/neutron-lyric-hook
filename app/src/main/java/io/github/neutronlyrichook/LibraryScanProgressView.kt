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
        fraction = if (value != null && !value.checkingTags && value.totalSources > 0) {
            value.completedSources.toFloat() / value.totalSources
        } else 0f
        val count = value?.scannedFiles
        text = when {
            value?.waiting == true -> "!"
            value?.checkingTags == true -> "标签"
            value?.incremental == true && value.finished && value.needsRetry -> "重试"
            value?.incremental == true && value.finished ->
                if (value.hasChanges) "完成" else "无变化"
            value?.singleSource == true && count != null -> "${count}首"
            value?.singleSource == true && !value.finished -> "…"
            else -> value?.percent?.let { "$it%" } ?: "…"
        }
        val status = value?.status
        contentDescription = status?.let {
            val scanned = count?.let { files -> "，已扫描 $files 首" }.orEmpty()
            "$it$scanned。查看详情"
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
        val color = scanProgressColor(value.finished)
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
        label.textSize = 8.5f * density
        val maxLabelWidth = bounds.width() - 4f * density
        val labelWidth = label.measureText(text)
        if (labelWidth > maxLabelWidth && maxLabelWidth > 0f) {
            label.textSize *= maxLabelWidth / labelWidth
        }
        val centerY = bounds.centerY() - (label.ascent() + label.descent()) / 2f
        canvas.drawText(text, bounds.centerX(), centerY, label)
    }
}

internal fun scanProgressColor(finished: Boolean): Int =
    if (finished) 0xFF63D99B.toInt() else 0xFFFF6267.toInt()
