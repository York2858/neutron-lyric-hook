package io.github.neutronlyrichook

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.ListView
import kotlin.math.roundToInt

/**
 * Dependency-free ListView supporting smooth right-handle drag-to-reorder
 * with live row swapping, edge auto-scroll, and a translucent floating card.
 */
@SuppressLint("ClickableViewAccessibility")
class QueueDragReorderListView(context: Context) : ListView(context) {

    var dragEnabled: Boolean = false
    var dragHandleWidthPx: Int = 0
    var canDragPosition: ((Int) -> Boolean)? = null
    var onDragStepMove: ((fromPos: Int, toPos: Int) -> Unit)? = null
    var onDragFinished: ((startPos: Int, finalPos: Int) -> Unit)? = null

    var draggingPosition: Int = INVALID_POSITION
        private set

    private var dragStartPosition: Int = INVALID_POSITION
    private var dragBitmap: Bitmap? = null
    private var dragRowTop: Float = 0f
    private var dragRowWidth: Int = 0
    private var dragRowHeight: Int = 0
    private var grabOffsetY: Float = 0f
    private var lastTouchY: Float = 0f
    private var autoScrolling: Boolean = false

    private val density = context.resources.displayMetrics.density
    private val autoScrollZonePx = (56f * density).roundToInt()
    private val maxScrollStepPx = (14f * density).roundToInt().coerceAtLeast(4)
    private val cardRadiusPx = 14f * density
    private val cardInsetHPx = 18f * density

    private val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x38FFFFFF
        style = Paint.Style.FILL
    }
    private val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x45FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val cardRect = RectF()

    private val autoScrollRunnable = object : Runnable {
        override fun run() {
            if (draggingPosition == INVALID_POSITION) {
                autoScrolling = false
                return
            }
            val topBound = paddingTop + autoScrollZonePx
            val bottomBound = (height - paddingBottom) - autoScrollZonePx
            val delta = when {
                lastTouchY < topBound -> {
                    val ratio = ((topBound - lastTouchY) / autoScrollZonePx.toFloat()).coerceIn(0.15f, 1f)
                    -(maxScrollStepPx * ratio).roundToInt().coerceAtLeast(2)
                }
                lastTouchY > bottomBound && bottomBound > topBound -> {
                    val ratio = ((lastTouchY - bottomBound) / autoScrollZonePx.toFloat()).coerceIn(0.15f, 1f)
                    (maxScrollStepPx * ratio).roundToInt().coerceAtLeast(2)
                }
                else -> 0
            }
            if (delta != 0) {
                scrollListBy(delta)
                performStepSwaps()
                invalidate()
                postOnAnimation(this)
            } else {
                autoScrolling = false
            }
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && tryBeginDrag(ev)) {
            return true
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (draggingPosition != INVALID_POSITION) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    updateDragMove(ev)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishDrag()
                    return true
                }
            }
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && tryBeginDrag(ev)) {
            return true
        }
        return super.onTouchEvent(ev)
    }

    private fun tryBeginDrag(ev: MotionEvent): Boolean {
        if (!dragEnabled || dragHandleWidthPx <= 0) return false
        if (ev.x < (width - dragHandleWidthPx)) return false
        val pos = pointToPosition(ev.x.toInt(), ev.y.toInt())
        if (pos == INVALID_POSITION) return false
        if (canDragPosition?.invoke(pos) == false) return false

        val child = getChildAt(pos - firstVisiblePosition) ?: return false
        if (child.width <= 0 || child.height <= 0) return false

        val snap = runCatching {
            Bitmap.createBitmap(child.width, child.height, Bitmap.Config.ARGB_8888).also { bmp ->
                val c = Canvas(bmp)
                child.draw(c)
            }
        }.getOrNull() ?: return false

        dragBitmap?.recycle()
        dragBitmap = snap
        draggingPosition = pos
        dragStartPosition = pos
        dragRowWidth = child.width
        dragRowHeight = child.height
        dragRowTop = child.top.toFloat()
        grabOffsetY = ev.y - child.top
        lastTouchY = ev.y
        child.visibility = View.INVISIBLE

        parent?.requestDisallowInterceptTouchEvent(true)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate()
        return true
    }

    private fun updateDragMove(ev: MotionEvent) {
        lastTouchY = ev.y
        val minTop = paddingTop.toFloat()
        val maxTop = (height - paddingBottom - dragRowHeight).coerceAtLeast(paddingTop).toFloat()
        dragRowTop = (ev.y - grabOffsetY).coerceIn(minTop, maxTop)
        performStepSwaps()
        maybeStartAutoScroll()
        invalidate()
    }

    private fun performStepSwaps() {
        val centerY = (dragRowTop + dragRowHeight * 0.5f).toInt()
        for (stepPass in 0 until 4) {
            val hoverPos = findHoverPosition(centerY)
            if (hoverPos == INVALID_POSITION || hoverPos == draggingPosition) break
            val nextPos = if (hoverPos > draggingPosition) draggingPosition + 1 else draggingPosition - 1
            if (canDragPosition?.invoke(nextPos) == false) break
            onDragStepMove?.invoke(draggingPosition, nextPos)
            draggingPosition = nextPos
            syncHiddenDraggingChild()
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun findHoverPosition(yPx: Int): Int {
        val count = childCount
        for (i in 0 until count) {
            val child = getChildAt(i) ?: continue
            if (yPx >= child.top && yPx <= child.bottom) {
                return firstVisiblePosition + i
            }
        }
        return INVALID_POSITION
    }

    private fun syncHiddenDraggingChild() {
        val count = childCount
        for (i in 0 until count) {
            val child = getChildAt(i) ?: continue
            val pos = firstVisiblePosition + i
            child.visibility = if (pos == draggingPosition) View.INVISIBLE else View.VISIBLE
        }
    }

    private fun maybeStartAutoScroll() {
        val topBound = paddingTop + autoScrollZonePx
        val bottomBound = (height - paddingBottom) - autoScrollZonePx
        val needsScroll = (lastTouchY < topBound) || (lastTouchY > bottomBound && bottomBound > topBound)
        if (needsScroll && !autoScrolling) {
            autoScrolling = true
            postOnAnimation(autoScrollRunnable)
        }
    }

    private fun finishDrag() {
        removeCallbacks(autoScrollRunnable)
        autoScrolling = false
        val startPos = dragStartPosition
        val finalPos = draggingPosition
        draggingPosition = INVALID_POSITION
        dragStartPosition = INVALID_POSITION
        dragBitmap?.recycle()
        dragBitmap = null

        val count = childCount
        for (i in 0 until count) {
            getChildAt(i)?.visibility = View.VISIBLE
        }
        parent?.requestDisallowInterceptTouchEvent(false)
        if (startPos != INVALID_POSITION && finalPos != INVALID_POSITION && startPos != finalPos) {
            onDragFinished?.invoke(startPos, finalPos)
        }
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val bmp = dragBitmap ?: return
        if (bmp.isRecycled || draggingPosition == INVALID_POSITION) return

        canvas.save()
        val cx = width * 0.5f
        val cy = dragRowTop + dragRowHeight * 0.5f
        canvas.scale(1.02f, 1.02f, cx, cy)

        cardRect.set(
            cardInsetHPx,
            dragRowTop,
            width.toFloat() - cardInsetHPx,
            dragRowTop + dragRowHeight
        )
        canvas.drawRoundRect(cardRect, cardRadiusPx, cardRadiusPx, cardBgPaint)
        canvas.drawRoundRect(cardRect, cardRadiusPx, cardRadiusPx, cardStrokePaint)
        canvas.drawBitmap(bmp, 0f, dragRowTop, bitmapPaint)
        canvas.restore()
    }
}
