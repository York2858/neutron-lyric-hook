package io.github.neutronlyrichook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import kotlin.math.ceil

internal const val SONG_MARQUEE_PAUSE_MS = 5000L

internal fun songMarqueeOffset(cycle: Float, distance: Float): Float =
    if (cycle <= 0f || distance >= cycle) 0f else -distance.coerceAtLeast(0f)

internal fun songMarqueeDurationMs(distance: Float, pixelsPerSecond: Float): Long =
    ceil(distance.coerceAtLeast(0f) / pixelsPerSecond.coerceAtLeast(1f) * 1000.0).toLong().coerceAtLeast(1L)

/**
 * Pure Android View port of `lyricon-source`'s `SynchronizedSongHeader.kt`:
 * synchronized linear marquee across Title / Album / Artist at `30dp/s` with `32dp` gap,
 * seamless trailing wrap copy, crisp bounds clipping, and `5000ms` end-of-cycle pause.
 */
class SynchronizedSongHeaderView(
    context: Context,
    artistBeforeAlbum: Boolean = false,
    private val centered: Boolean = false
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private val gapPx = 32f * density
    private val speedPxPerSec = 30f * density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    private val titleLine = MarqueeLineView(context).apply {
        setPadding(0, dp(1), 0, dp(1))
    }
    private val albumLine = MarqueeLineView(context).apply {
        setPadding(0, dp(1), 0, dp(1))
    }
    private val artistLine = MarqueeLineView(context).apply {
        setPadding(0, dp(1), 0, dp(1))
    }

    private var currentTitle: String = ""
    private var currentAlbum: String = ""
    private var currentArtist: String = ""
    private var currentTitleSp: Int = -1
    private var currentAlbumSp: Int = -1
    private var currentArtistSp: Int = -1
    private var currentTitleTf: Typeface? = null
    private var currentSecondaryTf: Typeface? = null

    private var isMarqueeActive: Boolean = false
    private var currentDistance: Float = 0f
    private var longestCycle: Float = 0f
    private var viewportRightTrimPx: Float = 0f
    private var lastMarqueeViewportPx: Float = -1f
    private var animator: ValueAnimator? = null
    private var attached: Boolean = false

    private val pauseRunnable = Runnable {
        if (attached && isMarqueeActive && longestCycle > 0f) {
            currentDistance = 0f
            applyDistanceToLines()
            startScrollAnimator(longestCycle)
        }
    }

    init {
        orientation = VERTICAL
        addView(titleLine, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (artistBeforeAlbum) {
            addView(artistLine, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(albumLine, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        } else {
            addView(albumLine, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(artistLine, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
    }

    fun setOnLineClickListeners(
        onTitle: () -> Unit,
        onAlbum: () -> Unit,
        onArtist: () -> Unit
    ) {
        titleLine.setOnClickListener { onTitle() }
        albumLine.setOnClickListener { onAlbum() }
        artistLine.setOnClickListener { onArtist() }
    }

    fun setContent(title: String, album: String, artist: String) {
        if (currentTitle == title && currentAlbum == album && currentArtist == artist) return
        currentTitle = title
        currentAlbum = album
        currentArtist = artist

        titleLine.setTextValue(title)
        if (album.isNotBlank()) {
            albumLine.visibility = View.VISIBLE
            albumLine.setTextValue(album)
        } else {
            albumLine.visibility = View.GONE
            albumLine.setTextValue("")
        }
        artistLine.setTextValue(artist)
        restartMarqueeIfNeeded(forceReset = true)
    }

    fun setTypography(
        titleSp: Int,
        albumSp: Int,
        artistSp: Int,
        titleTf: Typeface,
        secondaryTf: Typeface
    ) {
        if (currentTitleSp == titleSp &&
            currentAlbumSp == albumSp &&
            currentArtistSp == artistSp &&
            currentTitleTf === titleTf &&
            currentSecondaryTf === secondaryTf
        ) {
            return
        }
        currentTitleSp = titleSp
        currentAlbumSp = albumSp
        currentArtistSp = artistSp
        currentTitleTf = titleTf
        currentSecondaryTf = secondaryTf

        titleLine.setStyle(titleSp.toFloat(), titleTf)
        albumLine.setStyle(albumSp.toFloat(), secondaryTf)
        artistLine.setStyle(artistSp.toFloat(), secondaryTf)
        restartMarqueeIfNeeded(forceReset = true)
    }

    fun setContentColor(onBg: Int, albumAlpha: Float = 0.66f) {
        titleLine.setTextColor(HalcyonPalette.withAlpha(onBg, 0.96f))
        albumLine.setTextColor(HalcyonPalette.withAlpha(onBg, albumAlpha))
        artistLine.setTextColor(HalcyonPalette.withAlpha(onBg, 0.72f))
    }

    fun setMarqueeActive(active: Boolean) {
        if (isMarqueeActive == active) return
        isMarqueeActive = active
        if (active) {
            restartMarqueeIfNeeded(forceReset = true)
        } else {
            stopMarqueeAndReset()
        }
    }

    fun setViewportRightTrimPx(trimPx: Float, refreshMarquee: Boolean = false) {
        val clamped = trimPx.coerceAtLeast(0f)
        if (kotlin.math.abs(clamped - viewportRightTrimPx) > 0.25f) {
            viewportRightTrimPx = clamped
            titleLine.invalidate()
            albumLine.invalidate()
            artistLine.invalidate()
        }
        if (refreshMarquee) {
            val viewport = (width - paddingLeft - paddingRight - viewportRightTrimPx).coerceAtLeast(0f)
            if (viewport > 0f && kotlin.math.abs(viewport - lastMarqueeViewportPx) > 1f) {
                restartMarqueeIfNeeded(forceReset = true)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        if (isMarqueeActive) {
            restartMarqueeIfNeeded(forceReset = true)
        }
    }

    override fun onDetachedFromWindow() {
        attached = false
        stopMarqueeAndReset()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) {
            post { restartMarqueeIfNeeded(forceReset = true) }
        }
    }

    private fun stopMarqueeAndReset() {
        removeCallbacks(pauseRunnable)
        animator?.cancel()
        animator = null
        currentDistance = 0f
        applyDistanceToLines()
    }

    private fun restartMarqueeIfNeeded(forceReset: Boolean) {
        val viewport = (width - paddingLeft - paddingRight - viewportRightTrimPx).coerceAtLeast(0f)
        if (viewport <= 0f) {
            lastMarqueeViewportPx = -1f
            if (forceReset) {
                stopMarqueeAndReset()
            }
            return
        }
        lastMarqueeViewportPx = viewport

        val titleCycle = if (titleLine.measuredTextWidth > viewport + 1f) {
            titleLine.measuredTextWidth + gapPx
        } else 0f
        val albumCycle = if (albumLine.visibility == View.VISIBLE && albumLine.measuredTextWidth > viewport + 1f) {
            albumLine.measuredTextWidth + gapPx
        } else 0f
        val artistCycle = if (artistLine.measuredTextWidth > viewport + 1f) {
            artistLine.measuredTextWidth + gapPx
        } else 0f

        titleLine.cycleWidth = titleCycle
        albumLine.cycleWidth = albumCycle
        artistLine.cycleWidth = artistCycle

        val newLongest = maxOf(titleCycle, albumCycle, artistCycle)
        if (!forceReset && newLongest == longestCycle && (animator?.isRunning == true)) {
            return
        }

        longestCycle = newLongest
        stopMarqueeAndReset()

        if (attached && isMarqueeActive && newLongest > 0f) {
            startScrollAnimator(newLongest)
        }
    }

    private fun startScrollAnimator(targetDistance: Float) {
        removeCallbacks(pauseRunnable)
        animator?.cancel()
        val durationMs = songMarqueeDurationMs(targetDistance, speedPxPerSec)
        animator = ValueAnimator.ofFloat(0f, targetDistance).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            var cancelled = false
            addUpdateListener { anim ->
                currentDistance = anim.animatedValue as Float
                applyDistanceToLines()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled && attached && isMarqueeActive && longestCycle > 0f) {
                        currentDistance = longestCycle
                        applyDistanceToLines()
                        postDelayed(pauseRunnable, SONG_MARQUEE_PAUSE_MS)
                    }
                }
            })
            start()
        }
    }

    private fun applyDistanceToLines() {
        titleLine.updateDistance(currentDistance)
        albumLine.updateDistance(currentDistance)
        artistLine.updateDistance(currentDistance)
    }

    private inner class MarqueeLineView(context: Context) : View(context) {
        private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            letterSpacing = 0f
        }
        private var textValue: String = ""
        private var baselineOffset: Float = 0f
        var measuredTextWidth: Float = 0f
            private set
        var cycleWidth: Float = 0f
        private var distancePx: Float = 0f

        init {
            isClickable = true
        }

        fun setTextValue(text: String) {
            if (textValue == text) return
            textValue = text
            recomputeWidth()
            requestLayout()
            invalidate()
        }

        fun setStyle(sizeSp: Float, tf: Typeface) {
            val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, resources.displayMetrics)
            if (paint.textSize == px && paint.typeface === tf) return
            paint.textSize = px
            paint.typeface = tf
            recomputeWidth()
            requestLayout()
            invalidate()
        }

        fun setTextColor(color: Int) {
            if (paint.color != color) {
                paint.color = color
                invalidate()
            }
        }

        fun updateDistance(dist: Float) {
            if (distancePx != dist) {
                distancePx = dist
                if (cycleWidth > 0f || dist == 0f) {
                    invalidate()
                }
            }
        }

        private fun recomputeWidth() {
            measuredTextWidth = if (textValue.isEmpty()) 0f else paint.measureText(textValue)
            baselineOffset = -paint.fontMetrics.ascent
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val fm = paint.fontMetrics
            baselineOffset = -fm.ascent
            val textH = ceil((fm.descent - fm.ascent).toDouble()).toInt().coerceAtLeast(1)
            val desiredH = paddingTop + textH + paddingBottom
            val w = MeasureSpec.getSize(widthMeasureSpec)
            setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (textValue.isEmpty()) return

            val clipLeft = paddingLeft
            val clipRight = (width - paddingRight - viewportRightTrimPx).toInt().coerceAtLeast(clipLeft)
            if (clipRight <= clipLeft) return

            canvas.save()
            canvas.clipRect(clipLeft, 0, clipRight, height)
            val baselineY = paddingTop + baselineOffset
            val cycle = cycleWidth
            if (cycle <= 0f) {
                val availW = (clipRight - clipLeft).toFloat()
                val startX = if (centered) {
                    clipLeft + ((availW - measuredTextWidth) * 0.5f).coerceAtLeast(0f)
                } else {
                    clipLeft.toFloat()
                }
                canvas.drawText(textValue, startX, baselineY, paint)
            } else {
                val primaryX = clipLeft + songMarqueeOffset(cycle, distancePx)
                canvas.drawText(textValue, primaryX, baselineY, paint)
                if (distancePx < cycle) {
                    val wrapX = clipLeft + (cycle - distancePx.coerceIn(0f, cycle))
                    canvas.drawText(textValue, wrapX, baselineY, paint)
                }
            }
            canvas.restore()
        }
    }
}
