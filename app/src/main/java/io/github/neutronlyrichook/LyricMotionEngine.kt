package io.github.neutronlyrichook

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.Window
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import java.util.function.Consumer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Reference lyric curves ported verbatim from `lyricon-source/ReferenceLyricMotion.kt`. */
object LyricMotionCurves {
    val referenceLyricEasing = PathInterpolator(0.4f, 0.1f, 0f, 1f)
    val fastOutSlowInEasing = PathInterpolator(0.4f, 0f, 0.2f, 1f)
    val appleEmphasisEasing = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
}

/**
 * Closed-form underdamped/critically damped spring preserving initial velocity across retargets,
 * matching `ReferenceLyricMotion.kt`.
 */
class ReferenceLyricSpring(
    private val start: Float,
    private val initialVelocity: Float,
    private val target: Float,
    mass: Float = 0.9f,
    damping: Float = 15f,
    stiffness: Float = 90f
) {
    private val omega = sqrt(stiffness / mass)
    private val decay = -damping / (2f * mass)
    private val frequency = sqrt(max(0f, stiffness / mass - decay * decay))
    private val delta = target - start

    fun position(seconds: Float): Float {
        if (seconds <= 0f) return start
        if (frequency < 0.0001f) {
            return target - (delta + (omega * delta - initialVelocity) * seconds) * exp(-omega * seconds)
        }
        val b = (-decay * delta - initialVelocity) / frequency
        return target - (delta * cos(frequency * seconds) + b * sin(frequency * seconds)) * exp(decay * seconds)
    }

    fun velocity(seconds: Float): Float {
        val t = seconds.coerceAtLeast(0f)
        if (frequency < 0.0001f) {
            val b = omega * delta - initialVelocity
            return (omega * (delta + b * t) - b) * exp(-omega * t)
        }
        val b = (-decay * delta - initialVelocity) / frequency
        val c = cos(frequency * t)
        val s = sin(frequency * t)
        return (delta * frequency * s - b * frequency * c - decay * (delta * c + b * s)) * exp(decay * t)
    }
}

object LyricEmphasisMath {
    private const val FLAMINGO_LETTER_WINDOW = 0.68f
    private const val FLAMINGO_LETTER_SPREAD = 1f - FLAMINGO_LETTER_WINDOW

    /** Apple Music `2dp` word lift spring (`dampingRatio = 0.93`, `stiffness = 25`). */
    fun appleReferenceWordLift(elapsedMs: Long): Float {
        if (elapsedMs <= 0L) return 0f
        val t = elapsedMs.coerceAtMost(10_000L) / 1000f
        return ReferenceLyricSpring(0f, 0f, 1f, 1f, 2f * 0.93f * 5f, 25f).position(t)
    }

    /** Duration-dependent attack + Flamingo 500ms trailing tail release. */
    fun appleReferenceEmphasis(elapsedMs: Long, durationMs: Long): Float {
        if (elapsedMs <= 0L || durationMs < 1000L) return 0f
        val attack = durationMs.coerceAtMost(3000L).toFloat()
        val releaseStart = durationMs.toFloat()
        return if (elapsedMs <= durationMs) {
            LyricMotionCurves.appleEmphasisEasing.getInterpolation((elapsedMs / attack).coerceIn(0f, 1f))
        } else {
            flamingoEmphasisTail((elapsedMs - releaseStart) / 500f)
        }
    }

    /** Staggered per-letter `sin^2` swell over 68% of the held word duration. */
    fun flamingoLetterEmphasis(elapsedMs: Long, durationMs: Long, index: Int, count: Int): Float {
        if (durationMs < 1000L || count <= 0) return 0f
        val window = durationMs * FLAMINGO_LETTER_WINDOW
        val stagger = if (count > 1) index.coerceIn(0, count - 1).toFloat() / (count - 1) else 0.5f
        val n = ((elapsedMs - stagger * durationMs * FLAMINGO_LETTER_SPREAD) / window).coerceIn(0f, 1f)
        val s = sin(PI.toFloat() * n)
        return s * s
    }

    fun flamingoEmphasisTail(progress: Float): Float {
        if (progress.isNaN() || progress >= 1f) return 0f
        if (progress <= 0f) return 1f
        val fall = FLAMINGO_LETTER_WINDOW / 2f
        val decay = fall / (fall + FLAMINGO_LETTER_SPREAD)
        val spread = 1f - decay
        fun area(v: Float): Float = when {
            v <= 0f -> v
            v >= 1f -> 0.5f
            else -> v / 2f + sin(PI.toFloat() * v) / (2f * PI.toFloat())
        }
        return (decay / spread * (area(progress / decay) - area((progress - spread) / decay))).coerceIn(0f, 1f)
    }

    fun flamingoWaveStrength(durationMs: Long): Float {
        val t = ((durationMs - 1000L) / 2000f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Fallback Cone sustain glow curve when `sustain_motion == false`. */
    fun coneSustainGlowAlpha(elapsedMs: Long, durationMs: Long): Float {
        if (durationMs <= 0L || elapsedMs < 0L || elapsedMs >= durationMs) return 0f
        val progress = (elapsedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        return if (progress < 0.7f) {
            sin((progress / 0.7f) * (PI.toFloat() / 2f))
        } else {
            cos(((progress - 0.7f) / 0.3f) * (PI.toFloat() / 2f))
        }.coerceIn(0f, 1f)
    }
}

/**
 * Per-row staggered spring wave animator replicating `ReferenceLyricMotion.kt` (`30ms * dist` stagger,
 * `mass = 0.9f, damping = 15f, stiffness = 90f`) on Android `ListView`.
 */
class LyricRowWaveAnimator : Choreographer.FrameCallback {
    private data class RowSpring(
        var position: Float,
        var velocity: Float,
        var delayNs: Long,
        var startNs: Long,
        var spring: ReferenceLyricSpring
    )

    private val oldVisualTops = HashMap<Int, Float>()
    private val oldVelocities = HashMap<Int, Float>()
    private val rowSprings = HashMap<Int, RowSpring>()
    private var attachedListView: ListView? = null
    private var running = false
    private var pendingPreDraw: ViewTreeObserver.OnPreDrawListener? = null

    fun captureBeforeJump(listView: ListView) {
        oldVisualTops.clear()
        oldVelocities.clear()
        val first = listView.firstVisiblePosition
        for (i in 0 until listView.childCount) {
            val child = listView.getChildAt(i) ?: continue
            val pos = first + i
            oldVisualTops[pos] = child.top.toFloat() + child.translationY
            oldVelocities[pos] = rowSprings[pos]?.velocity ?: 0f
        }
    }

    fun startWaveAfterJump(
        listView: ListView,
        activeAdapterPos: Int,
        fallbackJumpDeltaPx: Float,
        enabled: Boolean
    ) {
        attachedListView = listView
        clearPendingPreDraw(listView)
        if (!enabled) {
            cancelAndReset(listView)
            return
        }

        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                listView.viewTreeObserver.removeOnPreDrawListener(this)
                if (pendingPreDraw === this) pendingPreDraw = null
                scheduleSpringsFromSnapshot(listView, activeAdapterPos, fallbackJumpDeltaPx)
                return true
            }
        }
        pendingPreDraw = listener
        listView.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun scheduleSpringsFromSnapshot(
        listView: ListView,
        activeAdapterPos: Int,
        fallbackJumpDeltaPx: Float
    ) {
        val nowNs = System.nanoTime()
        val maxTravel = listView.height.toFloat().coerceAtLeast(300f)
        val first = listView.firstVisiblePosition
        val activeSet = HashSet<Int>()

        for (i in 0 until listView.childCount) {
            val child = listView.getChildAt(i) ?: continue
            val pos = first + i
            val oldTop = oldVisualTops[pos]
            val startOffset = if (oldTop != null) {
                oldTop - child.top.toFloat()
            } else {
                fallbackJumpDeltaPx
            }
            if (abs(startOffset) <= 0.5f || abs(startOffset) > maxTravel) {
                child.translationY = 0f
                rowSprings.remove(pos)
                continue
            }
            val dist = (pos - activeAdapterPos).coerceIn(0, 6)
            val delayNs = dist * 30_000_000L
            val initVel = oldVelocities[pos] ?: 0f
            val spring = ReferenceLyricSpring(startOffset, initVel, 0f)
            rowSprings[pos] = RowSpring(
                position = startOffset,
                velocity = initVel,
                delayNs = delayNs,
                startNs = nowNs,
                spring = spring
            )
            child.translationY = startOffset
            activeSet.add(pos)
        }

        val stale = rowSprings.keys.filter { it !in activeSet }
        for (k in stale) rowSprings.remove(k)
        oldVisualTops.clear()
        oldVelocities.clear()

        if (rowSprings.isNotEmpty() && !running) {
            running = true
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun cancelAndReset(listView: ListView?) {
        clearPendingPreDraw(listView)
        if (running) {
            Choreographer.getInstance().removeFrameCallback(this)
            running = false
        }
        rowSprings.clear()
        oldVisualTops.clear()
        oldVelocities.clear()
        if (listView != null) {
            for (i in 0 until listView.childCount) {
                listView.getChildAt(i)?.translationY = 0f
            }
        }
    }

    private fun clearPendingPreDraw(listView: ListView?) {
        val listener = pendingPreDraw ?: return
        pendingPreDraw = null
        listView?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
    }

    override fun doFrame(frameTimeNanos: Long) {
        val lv = attachedListView
        if (lv == null || !lv.isAttachedToWindow || rowSprings.isEmpty()) {
            running = false
            rowSprings.clear()
            return
        }

        val first = lv.firstVisiblePosition
        val last = first + lv.childCount - 1
        val toRemove = ArrayList<Int>()

        for ((pos, state) in rowSprings) {
            if (pos !in first..last) {
                toRemove.add(pos)
                continue
            }
            val child = lv.getChildAt(pos - first) ?: continue
            val elapsedNs = frameTimeNanos - state.startNs - state.delayNs
            if (elapsedNs <= 0L) {
                child.translationY = state.position
                continue
            }
            val sec = elapsedNs / 1_000_000_000f
            val p = state.spring.position(sec)
            val v = state.spring.velocity(sec)
            state.position = p
            state.velocity = v
            if (abs(p) <= 0.1f && abs(v) <= 0.1f) {
                child.translationY = 0f
                toRemove.add(pos)
            } else {
                child.translationY = p
            }
        }
        for (pos in toRemove) rowSprings.remove(pos)

        if (rowSprings.isNotEmpty()) {
            Choreographer.getInstance().postFrameCallback(this)
        } else {
            running = false
        }
    }
}

/**
 * Instrumental gap marker matching `AppleMusicInterludes.kt` (`>= 7000ms` gaps).
 */
data class LyricInterlude(
    val startMs: Long,
    val endMs: Long,
    val nextLineIndex: Int
) {
    fun isActiveAt(positionMs: Long): Boolean = positionMs in startMs until endMs
}

fun computeLyricInterludes(lines: List<LyricLine>): List<LyricInterlude> {
    if (lines.isEmpty()) return emptyList()
    val minGapMs = 7_000L
    val out = ArrayList<LyricInterlude>()
    val endTimes = computeLineEndTimes(lines)
    lines.first().takeIf { it.timeMs >= minGapMs }?.let { first ->
        out.add(LyricInterlude(startMs = 0L, endMs = first.timeMs, nextLineIndex = 0))
    }
    var coveredUntil = 0L
    for (i in 1 until lines.size) {
        val prevEnd = endTimes[i - 1]
        val next = lines[i]
        coveredUntil = max(coveredUntil, prevEnd)
        if (next.timeMs - coveredUntil >= minGapMs) {
            out.add(LyricInterlude(startMs = coveredUntil, endMs = next.timeMs, nextLineIndex = i))
        }
    }
    return out
}

fun resolvePrimaryLineEndMs(
    line: LyricLine,
    followingLine: LyricLine?,
    hasSameTimestampPartner: Boolean = false
): Long {
    val nextStart = followingLine?.timeMs?.takeIf { it > line.timeMs }
    val bgWordEnd = line.backgroundWords.maxOfOrNull { it.endMs }
    val bgTimedEnd = listOfNotNull(
        line.backgroundEndMs.takeIf { it > line.timeMs },
        bgWordEnd
    ).maxOrNull()

    if (line.text.isBlank() && !line.backgroundText.isNullOrBlank()) {
        val bgOnlyEnd = bgTimedEnd
            ?: line.endTimeMs.takeIf { it > line.timeMs }
            ?: nextStart
            ?: (line.timeMs + 4_000L)
        val cappedBgOnly = if (nextStart != null && bgOnlyEnd > nextStart) nextStart else bgOnlyEnd
        return cappedBgOnly.coerceAtLeast(line.timeMs + 1L)
    }

    val wordEnd = line.words.maxOfOrNull { it.endMs }
    val mainEnd = when {
        wordEnd != null && bgTimedEnd != null -> max(wordEnd, bgTimedEnd)
        wordEnd != null -> wordEnd
        bgTimedEnd != null -> bgTimedEnd
        line.endTimeMs > line.timeMs -> line.endTimeMs
        else -> null
    }
    val capped = when {
        nextStart == null -> mainEnd
        mainEnd == null -> nextStart
        mainEnd > nextStart &&
            !preservesPrimaryOverlapWith(line, followingLine, mainEnd, hasSameTimestampPartner) -> nextStart
        else -> mainEnd
    }
    return (capped ?: (line.timeMs + 4_000L)).coerceAtLeast(line.timeMs + 1L)
}

private fun preservesPrimaryOverlapWith(
    line: LyricLine,
    followingLine: LyricLine?,
    sungEndMs: Long,
    hasSameTimestampPartner: Boolean
): Boolean {
    val nextStart = followingLine?.timeMs ?: return false
    if (sungEndMs <= nextStart) return false
    if (line.isTtml) return true
    if (line.words.isNotEmpty() && followingLine.words.isNotEmpty()) return true
    if (!followingLine.isTtml && hasSameTimestampPartner) return true

    val curAgent = line.agent?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return false
    val nextAgent = followingLine.agent?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return false
    if (curAgent == nextAgent) return false
    val oppositeDuet = (curAgent == "v1" && nextAgent == "v2") || (curAgent == "v2" && nextAgent == "v1")
    if (!oppositeDuet) return false

    val curText = normalizedDuetText(line)
    val nextText = normalizedDuetText(followingLine)
    return curText.isNotBlank() && curText == nextText
}

private val DUET_WS_REGEX = Regex("""\s+""")

private fun normalizedDuetText(line: LyricLine): String = buildString {
    append(line.text)
    if (!line.backgroundText.isNullOrBlank()) append(line.backgroundText)
}.lowercase().replace(DUET_WS_REGEX, "")

fun computeLineEndTimes(lines: List<LyricLine>): LongArray {
    if (lines.isEmpty()) return LongArray(0)
    return LongArray(lines.size) { i ->
        val line = lines[i]
        var following: LyricLine? = null
        for (j in (i + 1) until lines.size) {
            if (lines[j].timeMs > line.timeMs) {
                following = lines[j]
                break
            }
        }
        val sameTs = (i > 0 && lines[i - 1].timeMs == line.timeMs) ||
            (i + 1 < lines.size && lines[i + 1].timeMs == line.timeMs)
        resolvePrimaryLineEndMs(line, following, sameTs)
    }
}

fun computeActiveLineIndices(
    lines: List<LyricLine>,
    endTimesMs: LongArray,
    primaryActiveIdx: Int,
    posMs: Long,
    hasActiveInterlude: Boolean
): Set<Int> {
    if (hasActiveInterlude || lines.isEmpty()) return emptySet()
    val result = LinkedHashSet<Int>(4)
    if (primaryActiveIdx in lines.indices) {
        result.add(primaryActiveIdx)
    }
    for (i in lines.indices) {
        val line = lines[i]
        val sameTs = (i > 0 && lines[i - 1].timeMs == line.timeMs) ||
            (i + 1 < lines.size && lines[i + 1].timeMs == line.timeMs)
        val simultaneous = !line.isTtml && (line.words.isNotEmpty() || sameTs)
        if ((line.isTtml || line.isDuetLine || simultaneous) &&
            posMs >= line.timeMs &&
            posMs < endTimesMs.getOrElse(i) { line.timeMs + 4_000L }
        ) {
            result.add(i)
        }
    }
    return result
}

/**
 * Exact Apple Music three-dot breathing interlude view (`4s` breath, `750ms` exit swell,
 * `250ms` shrink/fade, rightmost dot retires first, tap-to-seek proportionally across gap).
 */
@SuppressLint("ClickableViewAccessibility")
class InterludeDotsView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var interlude: LyricInterlude? = null
    private var positionMs: Long = 0L
    private var contentColor: Int = Color.WHITE
    private var alignMode: Int = 0
    var onSeekGap: ((Long) -> Unit)? = null

    private val dotCount = 3
    private val cellPx = 11f * density
    private val radiusPx = 3.5f * density
    private val breathInsetPx = 4f * density
    private val rowHeightPx = (48f * density).roundToInt()

    init {
        isClickable = true
        setOnClickListener {
            val item = interlude ?: return@setOnClickListener
            val mid = (item.startMs + item.endMs) / 2L
            onSeekGap?.invoke(item.startMs.coerceAtMost(mid))
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize(rowHeightPx, heightMeasureSpec))
    }

    fun bind(item: LyricInterlude, posMs: Long, color: Int, align: Int) {
        interlude = item
        positionMs = posMs
        contentColor = color
        alignMode = align
        invalidate()
    }

    fun updateTime(posMs: Long) {
        if (positionMs != posMs) {
            positionMs = posMs
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val item = interlude ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val totalWidth = dotCount * cellPx + breathInsetPx * 2f
        val leftX = when (alignMode) {
            2 -> (w - paddingRight - totalWidth).coerceAtLeast(paddingLeft.toFloat())
            1 -> ((w - paddingLeft - paddingRight - totalWidth) * 0.5f + paddingLeft).coerceAtLeast(paddingLeft.toFloat())
            else -> paddingLeft.toFloat()
        }
        val cy = h * 0.5f

        val remaining = (item.endMs - positionMs).coerceAtLeast(0L)
        val elapsed = (positionMs - item.startMs).coerceAtLeast(0L)
        val groupScale: Float
        val groupAlpha: Float
        if (remaining <= 250L) {
            val f = remaining.toFloat() / 250f
            groupScale = 0.5f + 0.7f * f
            groupAlpha = f.coerceIn(0f, 1f)
        } else if (remaining <= 1000L) {
            val f = ((1000L - remaining).toFloat() / 750f).coerceIn(0f, 1f)
            groupScale = 1f + 0.2f * f
            groupAlpha = 1f
        } else {
            val phase = (elapsed % 4000L).toFloat() / 4000f * 2f * PI.toFloat()
            groupScale = 1.1f - 0.1f * cos(phase)
            groupAlpha = 1f
        }

        val cx = leftX + totalWidth * 0.5f
        canvas.save()
        canvas.scale(groupScale, groupScale, cx, cy)
        val dur = (item.endMs - item.startMs).coerceAtLeast(1L).toFloat()
        val seg = (dur + 750f) / dotCount
        val rgb = contentColor and 0x00FFFFFF

        for (visualIndex in 0 until dotCount) {
            val timelineIdx = dotCount - 1 - visualIndex
            val segStart = timelineIdx * seg
            val segEnd = if (timelineIdx == dotCount - 1) dur else (timelineIdx + 1) * seg
            val dotAlpha = when {
                elapsed <= segStart -> 1f
                elapsed >= segEnd -> 0f
                else -> 1f - ((elapsed - segStart) / (segEnd - segStart).coerceAtLeast(1f))
            }
            val aByte = ((0.85f * dotAlpha * groupAlpha).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            paint.color = (aByte shl 24) or rgb
            val dotCx = leftX + breathInsetPx + (visualIndex + 0.5f) * cellPx
            canvas.drawCircle(dotCx, cy, radiusPx, paint)
        }
        canvas.restore()
    }
}

/**
 * Expanding tap ripple matching `AppleMusicLyricLine.kt`'s `appleMusicTouchRipple` (`420ms FastOutSlowIn`).
 */
class LyricTouchRippleLayout(context: Context) : LinearLayout(context) {
    var touchFeedbackEnabled: Boolean = false
    private var rippleColor: Int = Color.WHITE
    private var originX: Float = 0f
    private var originY: Float = 0f
    private var progress: Float = 1f
    private var animator: ValueAnimator? = null
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    init {
        setWillNotDraw(false)
    }

    fun setRippleColor(color: Int) {
        rippleColor = color
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (touchFeedbackEnabled) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && (abs(ev.x - downX) > touchSlop || abs(ev.y - downY) > touchSlop)) {
                        moved = true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        triggerRipple(ev.x, ev.y)
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun triggerRipple(x: Float, y: Float) {
        originX = x
        originY = y
        animator?.cancel()
        progress = 0f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            interpolator = LyricMotionCurves.fastOutSlowInEasing
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!touchFeedbackEnabled || progress >= 1f || width <= 0 || height <= 0) return
        val maxR = hypot(
            max(originX, width - originX),
            max(originY, height - originY)
        ) * progress
        val aByte = ((0.16f * (1f - progress)).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        ripplePaint.color = (aByte shl 24) or (rippleColor and 0x00FFFFFF)
        canvas.drawCircle(originX, originY, maxR, ripplePaint)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }
}

/**
 * Window HDR headroom manager matching `LyricHdrWindow.kt`.
 */
class LyricHdrWindowHelper {
    var gain: Float = 1f
        private set
    var userRatio: Float = 2.0f
        private set

    private var listener: Any? = null
    private var listenedDisplay: Display? = null

    fun apply(window: Window?, activity: Activity, enabled: Boolean, ratio: Float) {
        userRatio = ratio.coerceIn(1.5f, 2.5f)
        if (window == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            gain = 1f
            return
        }
        val display = activity.display
        val supported = display != null && display.isHdrSdrRatioAvailable
        if (!enabled || !supported) {
            release(window)
            return
        }
        window.colorMode = ActivityInfo.COLOR_MODE_HDR
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.desiredHdrHeadroom = userRatio
        }
        if (listenedDisplay !== display) {
            unregister()
            @Suppress("UNCHECKED_CAST")
            val cb = Consumer<Display> { updated -> gain = headroomOf(updated) }
            runCatching { display!!.registerHdrSdrRatioChangedListener(activity.mainExecutor, cb) }
            listener = cb
            listenedDisplay = display
        }
        gain = headroomOf(display!!)
    }

    fun release(window: Window?) {
        unregister()
        gain = 1f
        if (window != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            window.colorMode == ActivityInfo.COLOR_MODE_HDR
        ) {
            window.colorMode = ActivityInfo.COLOR_MODE_DEFAULT
        }
    }

    private fun unregister() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val d = listenedDisplay
            @Suppress("UNCHECKED_CAST")
            val cb = listener as? Consumer<Display>
            if (d != null && cb != null) {
                runCatching { d.unregisterHdrSdrRatioChangedListener(cb) }
            }
        }
        listener = null
        listenedDisplay = null
    }

    private fun headroomOf(display: Display): Float =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            display.hdrSdrRatio.takeIf { it.isFinite() }?.coerceIn(1f, userRatio) ?: 1f
        } else 1f

    companion object {
        private val linearExtended: ColorSpace by lazy {
            ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)
        }

        fun extendedColor(argb: Int, alpha: Float, gainFactor: Float): Long {
            fun linear(c: Float): Float =
                if (c <= 0.04045f) c / 12.92f else Math.pow(((c + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
            val r = Color.red(argb) / 255f
            val g = Color.green(argb) / 255f
            val b = Color.blue(argb) / 255f
            return Color.pack(
                linear(r) * gainFactor,
                linear(g) * gainFactor,
                linear(b) * gainFactor,
                alpha.coerceIn(0f, 1f),
                linearExtended
            )
        }

        fun withHdrHighlightBoost(argb: Int, enabled: Boolean, ratio: Float): Int {
            if (!enabled || ratio <= 1f) return argb
            val t = (1f - 1f / ratio).coerceIn(0f, 1f)
            val r = (Color.red(argb) + (255 - Color.red(argb)) * t).roundToInt().coerceIn(0, 255)
            val g = (Color.green(argb) + (255 - Color.green(argb)) * t).roundToInt().coerceIn(0, 255)
            val b = (Color.blue(argb) + (255 - Color.blue(argb)) * t).roundToInt().coerceIn(0, 255)
            return Color.argb(Color.alpha(argb), r, g, b)
        }
    }
}
