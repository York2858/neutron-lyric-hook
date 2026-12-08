package io.github.neutronlyrichook

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * `lyricon-source` (`AppleMusicKaraokeText.kt`) aligned word-by-word and line-sweep renderer:
 * - Dim factor `0.36f`, feathered progressive reveal mask (`30dp` in sustainMotion mode, `0.15` fallback)
 * - Apple Reference word lift (`2dp` damped spring) or Cone lift (`6%` / `>= 5px`)
 * - Flamingo per-letter `sin^2` swell wave & Apple Reference sustain glow (`alpha` + HDR linear-sRGB halo)
 * - Full-line 7-stop ROYGBIV rainbow sweep & HDR highlight boost
 * - Line-timed fallback sweep (`BreakIterator`) when synced LRC has no explicit word spans
 * - Optional word-level tap-to-seek (`word_seek`) & Left/Center/Right + duet alignment
 */
class LyricWordLineView(context: Context) : View(context) {

    private data class RenderUnit(
        val beginMs: Long,
        val endMs: Long,
        val sustainEndMs: Long?,
        val text: String,
        val isCjkPhrase: Boolean,
        val charWidths: FloatArray,
        val charTexts: Array<String>
    ) {
        val sustainDurationMs: Long get() = (sustainEndMs ?: endMs) - beginMs
    }

    private data class VisualUnit(
        val text: String,
        val x0: Float,
        val x1: Float,
        val beginMs: Long,
        val endMs: Long,
        val sustainEndMs: Long?,
        val charWidths: FloatArray,
        val charTexts: Array<String>
    ) {
        val durationMs: Long get() = (endMs - beginMs).coerceAtLeast(1L)
        val sustainDurationMs: Long get() = ((sustainEndMs ?: endMs) - beginMs).coerceAtLeast(1L)
    }

    private data class VisualRow(
        val units: List<VisualUnit>,
        val width: Float,
        var offsetX: Float = 0f,
        var baselineY: Float = 0f
    )

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val bgPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        letterSpacing = 0f
    }
    private val hlPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        letterSpacing = 0f
    }
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val haloPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        letterSpacing = 0f
    }

    private var boundWords: List<LyricWordSpan> = emptyList()
    private var boundText: String = ""
    private var boundSynced: Boolean = true
    private var preparedUnits: List<RenderUnit> = emptyList()
    private var visualRows: List<VisualRow> = emptyList()
    private var lastLayoutWidth = -1

    private var contentColor: Int = Color.WHITE
    private var textSizeSp: Float = 32f
    private var alignMode: Int = 0
    private var isActiveLine: Boolean = false
    private var isLineSynced: Boolean = true
    private var currentTimeMs: Long = 0L
    private var lineStartMs: Long = 0L
    private var lineEndMs: Long = 0L

    private var wordLiftEnabled: Boolean = true
    private var sustainMotion: Boolean = true
    private var sustainThresholdMs: Int = 1200
    private var rainbowEnabled: Boolean = false
    private var hdrHighlightEnabled: Boolean = false
    private var hdrGain: Float = 1f
    private var hdrRatio: Float = 2.0f
    private var wordSeekEnabled: Boolean = false
    var onWordClick: ((Long) -> Unit)? = null

    private var topPaddingPx = 0f
    private var rowHeightPx = 0f
    private var rowStepPx = 0f
    private var ascentPx = 0f
    private var cachedBlurKey = -1

    private var downX = 0f
    private var downY = 0f
    private var tapCandidateUnit: VisualUnit? = null

    init {
        isFocusable = false
        isClickable = false
        setLayerType(LAYER_TYPE_NONE, null)
        updateMetrics(32f, Color.WHITE, null, 0)
    }

    fun updateMetrics(
        sizeSp: Float,
        color: Int,
        typeface: Typeface?,
        align: Int
    ) {
        val textPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            sizeSp,
            resources.displayMetrics
        )
        val sizeChanged = abs(bgPaint.textSize - textPx) > 0.25f || bgPaint.typeface !== typeface
        val alignChanged = alignMode != align
        val colorChanged = contentColor != color
        textSizeSp = sizeSp
        contentColor = color
        alignMode = align.coerceIn(0, 2)

        bgPaint.textSize = textPx
        hlPaint.textSize = textPx
        haloPaint.textSize = textPx
        if (typeface != null) {
            bgPaint.typeface = typeface
            hlPaint.typeface = typeface
            haloPaint.typeface = typeface
        }

        val fm = bgPaint.fontMetrics
        ascentPx = -fm.ascent
        val lineNatural = ceil((fm.descent - fm.ascent).toDouble()).toFloat()
        topPaddingPx = ceil((textPx * 0.16f).toDouble()).toFloat()
        rowHeightPx = lineNatural + topPaddingPx + ceil((textPx * 0.08f).toDouble()).toFloat()
        rowStepPx = lineNatural * 1.14f

        if (sizeChanged && boundText.isNotEmpty()) {
            rebuildRenderUnits()
            lastLayoutWidth = -1
            requestLayout()
            invalidate()
        } else if (alignChanged) {
            relayoutRows(width)
            invalidate()
        } else if (colorChanged) {
            invalidate()
        }
    }

    fun bind(
        text: String,
        words: List<LyricWordSpan>,
        startMs: Long,
        endMs: Long,
        active: Boolean,
        synced: Boolean,
        timeMs: Long,
        sizeSp: Float,
        color: Int,
        typeface: Typeface?,
        align: Int,
        wordLift: Boolean,
        sustainMotionEnabled: Boolean,
        sustainThreshold: Int,
        rainbow: Boolean,
        hdrHighlight: Boolean,
        windowHdrGain: Float,
        windowHdrRatio: Float,
        wordSeek: Boolean
    ) {
        val thresholdChanged = sustainThresholdMs != sustainThreshold
        val styleChanged = wordLiftEnabled != wordLift ||
            sustainMotion != sustainMotionEnabled ||
            rainbowEnabled != rainbow ||
            hdrHighlightEnabled != hdrHighlight ||
            abs(hdrGain - windowHdrGain) > 0.01f ||
            abs(hdrRatio - windowHdrRatio) > 0.01f ||
            wordSeekEnabled != wordSeek

        wordLiftEnabled = wordLift
        sustainMotion = sustainMotionEnabled
        sustainThresholdMs = sustainThreshold.coerceIn(300, 3000)
        rainbowEnabled = rainbow
        hdrHighlightEnabled = hdrHighlight
        hdrGain = windowHdrGain.coerceAtLeast(1f)
        hdrRatio = windowHdrRatio.coerceIn(1.5f, 2.5f)
        wordSeekEnabled = wordSeek

        updateMetrics(sizeSp, color, typeface, align)

        val dataChanged = boundText != text ||
            boundWords.size != words.size ||
            boundSynced != synced ||
            lineStartMs != startMs ||
            lineEndMs != endMs ||
            thresholdChanged ||
            (boundWords.isNotEmpty() && words.isNotEmpty() && boundWords[0] != words[0])

        isActiveLine = active
        isLineSynced = synced
        currentTimeMs = timeMs
        lineStartMs = startMs
        lineEndMs = endMs

        if (dataChanged) {
            boundText = text
            boundWords = words
            boundSynced = synced
            rebuildRenderUnits()
            lastLayoutWidth = -1
            requestLayout()
        } else if (styleChanged) {
            invalidate()
        }
        invalidate()
    }

    fun updatePlaybackTime(timeMs: Long, active: Boolean) {
        isActiveLine = active
        if (currentTimeMs != timeMs) {
            currentTimeMs = timeMs
            invalidate()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val clickCb = onWordClick
        if (!wordSeekEnabled || !isLineSynced || boundWords.isEmpty() || clickCb == null) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                tapCandidateUnit = findUnitAt(event.x, event.y)
                return tapCandidateUnit != null
            }
            MotionEvent.ACTION_MOVE -> {
                if (tapCandidateUnit != null &&
                    (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)
                ) {
                    tapCandidateUnit = null
                    return false
                }
                return tapCandidateUnit != null
            }
            MotionEvent.ACTION_UP -> {
                val unit = tapCandidateUnit
                tapCandidateUnit = null
                if (unit != null) {
                    clickCb(unit.beginMs)
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                tapCandidateUnit = null
            }
        }
        return false
    }

    private fun findUnitAt(x: Float, y: Float): VisualUnit? {
        for (row in visualRows) {
            val rowTop = row.baselineY - ascentPx - topPaddingPx * 0.5f
            val rowBot = row.baselineY + bgPaint.fontMetrics.descent + rowStepPx * 0.25f
            if (y < rowTop || y > rowBot) continue
            for (u in row.units) {
                val ux0 = row.offsetX + u.x0
                val ux1 = row.offsetX + u.x1
                if (x >= ux0 - 4f && x <= ux1 + 4f) {
                    return u
                }
            }
        }
        return null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availWidth = MeasureSpec.getSize(widthMeasureSpec)
        val contentWidth = (availWidth - paddingLeft - paddingRight).coerceAtLeast(1)
        if (contentWidth != lastLayoutWidth || visualRows.isEmpty()) {
            rebuildVisualRows(contentWidth)
        }
        val rows = visualRows.size.coerceAtLeast(1)
        val totalHeight = paddingTop + paddingBottom +
            ceil((topPaddingPx + (rows - 1) * rowStepPx + (rowHeightPx - topPaddingPx)).toDouble()).toInt()
        setMeasuredDimension(availWidth, resolveSize(totalHeight, heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val contentWidth = (w - paddingLeft - paddingRight).coerceAtLeast(1)
        if (contentWidth != lastLayoutWidth) {
            rebuildVisualRows(contentWidth)
        }
    }

    private fun rebuildRenderUnits() {
        val rawWords: List<LyricWordSpan> = when {
            boundWords.isNotEmpty() -> moveLeadingSpacesToPrevious(boundWords)
            isLineSynced && boundText.isNotBlank() && lineEndMs > lineStartMs ->
                synthesizeLineSweepWords(boundText, lineStartMs, lineEndMs)
            else -> emptyList()
        }
        if (rawWords.isEmpty()) {
            preparedUnits = emptyList()
            return
        }

        val threshold = sustainThresholdMs.toLong()
        val hasExplicitWords = boundWords.isNotEmpty()
        val out = ArrayList<RenderUnit>(rawWords.size)
        for (w in rawWords) {
            val txt = w.text
            if (txt.isEmpty()) continue
            val dur = (w.endMs - w.beginMs).coerceAtLeast(1L)
            val splitCjk = hasExplicitWords && dur >= threshold && txt.length > 1 &&
                txt.none { it.isLatinLetter() } && txt.any { isCjkChar(it) }
            val sustainEnd = if (hasExplicitWords && dur >= threshold) w.endMs else null

            if (splitCjk) {
                val chars = txt.toCharArray()
                val segDur = dur / chars.size
                chars.forEachIndexed { idx, ch ->
                    val sb = w.beginMs + segDur * idx
                    val se = if (idx == chars.lastIndex) w.endMs else max(sb + 1L, sb + segDur)
                    out.add(buildRenderUnit(ch.toString(), sb, se, sustainEnd))
                }
            } else if (hasExplicitWords && txt.any { it.isLatinLetter() } && txt.any { it.isWhitespace() }) {
                val segs = Regex("\\S+\\s*").findAll(txt).map { it.value }.toList()
                if (segs.size < 2) {
                    out.add(buildRenderUnit(txt, w.beginMs, w.endMs, sustainEnd))
                } else {
                    val totalW = segs.sumOf { s -> s.count { it.isLetterOrDigit() }.coerceAtLeast(1) }.coerceAtLeast(1)
                    var elapsedW = 0L
                    segs.forEachIndexed { idx, seg ->
                        val weight = seg.count { it.isLetterOrDigit() }.coerceAtLeast(1)
                        val sb = w.beginMs + dur * elapsedW / totalW
                        val se = if (idx == segs.lastIndex) {
                            w.endMs
                        } else {
                            (w.beginMs + dur * (elapsedW + weight) / totalW).coerceAtLeast(sb + 1L)
                        }
                        elapsedW += weight
                        out.add(buildRenderUnit(seg, sb, se, if (idx == segs.lastIndex) sustainEnd else null))
                    }
                }
            } else {
                out.add(buildRenderUnit(txt, w.beginMs, w.endMs, sustainEnd))
            }
        }
        preparedUnits = out
    }

    private fun buildRenderUnit(text: String, beginMs: Long, endMs: Long, sustainEndMs: Long?): RenderUnit {
        val chars = text.toCharArray()
        val widths = FloatArray(chars.size)
        bgPaint.getTextWidths(chars, 0, chars.size, widths)
        val charStrs = Array(chars.size) { idx -> chars[idx].toString() }
        val isCjk = text.any { isCjkChar(it) }
        return RenderUnit(
            beginMs = beginMs,
            endMs = max(endMs, beginMs + 1L),
            sustainEndMs = sustainEndMs,
            text = text,
            isCjkPhrase = isCjk,
            charWidths = widths,
            charTexts = charStrs
        )
    }

    private fun moveLeadingSpacesToPrevious(words: List<LyricWordSpan>): List<LyricWordSpan> {
        val result = ArrayList<LyricWordSpan>(words.size)
        for (w in words) {
            val leading = w.text.takeWhile { it.isWhitespace() }
            if (leading.isNotEmpty() && result.isNotEmpty()) {
                val prev = result.removeAt(result.lastIndex)
                result.add(prev.copy(text = prev.text + leading))
            }
            val vis = w.text.drop(leading.length)
            if (vis.isNotEmpty()) result.add(w.copy(text = vis))
        }
        return result
    }

    private fun synthesizeLineSweepWords(text: String, startMs: Long, endMs: Long): List<LyricWordSpan> {
        val clean = text.trim()
        val dur = endMs - startMs
        if (clean.isEmpty() || dur <= 0L) return emptyList()
        val breaker = BreakIterator.getLineInstance(Locale.ROOT).apply { setText(clean) }
        val parts = ArrayList<String>()
        var from = breaker.first()
        var end = breaker.next()
        while (end != BreakIterator.DONE) {
            parts.add(clean.substring(from, end))
            from = end
            end = breaker.next()
        }
        if (parts.isEmpty()) return emptyList()
        val weights = parts.map { part -> part.count { !it.isWhitespace() }.coerceAtLeast(1) }
        val total = weights.sum().coerceAtLeast(1)
        var passed = 0L
        return parts.mapIndexed { idx, part ->
            val sb = startMs + dur * passed / total
            passed += weights[idx]
            val se = startMs + dur * passed / total
            LyricWordSpan(sb, max(sb + 1L, se), part)
        }
    }

    private fun rebuildVisualRows(availWidth: Int) {
        lastLayoutWidth = availWidth
        if (preparedUnits.isEmpty()) {
            visualRows = emptyList()
            return
        }

        val rows = ArrayList<VisualRow>()
        var currentUnits = ArrayList<VisualUnit>()
        var cursorX = 0f

        fun flushRow() {
            if (currentUnits.isEmpty()) return
            var rowWidth = cursorX
            if (currentUnits.last().text.isBlank()) {
                rowWidth = currentUnits.last().x0
            } else {
                val last = currentUnits.last()
                var trailingWs = 0f
                for (c in last.charTexts.indices.reversed()) {
                    if (last.charTexts[c][0].isWhitespace()) {
                        trailingWs += last.charWidths[c]
                    } else {
                        break
                    }
                }
                if (trailingWs > 0f) {
                    rowWidth = (rowWidth - trailingWs).coerceAtLeast(last.x0)
                }
            }
            val startOffset = computeRowStartOffset(availWidth, rowWidth)
            rows.add(
                VisualRow(
                    units = currentUnits,
                    width = rowWidth,
                    offsetX = paddingLeft + startOffset,
                    baselineY = paddingTop + topPaddingPx + ascentPx + rows.size * rowStepPx
                )
            )
            currentUnits = ArrayList()
            cursorX = 0f
        }

        for (u in preparedUnits) {
            val unitWidth = u.charWidths.sum()
            if (u.isCjkPhrase && u.charTexts.size > 1) {
                val charCount = u.charTexts.size
                val wordDur = (u.endMs - u.beginMs).coerceAtLeast(1L)
                for (c in u.charTexts.indices) {
                    val cw = u.charWidths[c]
                    val ch = u.charTexts[c]
                    val isSpace = ch[0].isWhitespace()
                    if (cursorX > 0f && cursorX + cw > availWidth && !isSpace) flushRow()
                    if (cursorX == 0f && isSpace) continue
                    val cb = u.beginMs + (wordDur * c) / charCount
                    val ce = u.beginMs + (wordDur * (c + 1)) / charCount
                    currentUnits.add(
                        VisualUnit(
                            text = ch,
                            x0 = cursorX,
                            x1 = cursorX + cw,
                            beginMs = cb,
                            endMs = max(ce, cb + 1L),
                            sustainEndMs = u.sustainEndMs,
                            charWidths = floatArrayOf(cw),
                            charTexts = arrayOf(ch)
                        )
                    )
                    cursorX += cw
                }
            } else {
                val pureSpace = u.text.isBlank()
                if (!pureSpace && cursorX > 0f && cursorX + unitWidth > availWidth) flushRow()
                if (cursorX == 0f && pureSpace) continue
                currentUnits.add(
                    VisualUnit(
                        text = u.text,
                        x0 = cursorX,
                        x1 = cursorX + unitWidth,
                        beginMs = u.beginMs,
                        endMs = u.endMs,
                        sustainEndMs = u.sustainEndMs,
                        charWidths = u.charWidths,
                        charTexts = u.charTexts
                    )
                )
                cursorX += unitWidth
            }
        }
        flushRow()
        visualRows = rows
    }

    private fun computeRowStartOffset(availWidth: Int, rowWidth: Float): Float = when (alignMode) {
        2 -> (availWidth - rowWidth).coerceAtLeast(0f)
        1 -> ((availWidth - rowWidth) * 0.5f).coerceAtLeast(0f)
        else -> 0f
    }

    private fun relayoutRows(viewWidth: Int) {
        val availWidth = (viewWidth - paddingLeft - paddingRight).coerceAtLeast(1)
        for (idx in visualRows.indices) {
            val r = visualRows[idx]
            r.offsetX = paddingLeft + computeRowStartOffset(availWidth, r.width)
            r.baselineY = paddingTop + topPaddingPx + ascentPx + idx * rowStepPx
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (visualRows.isEmpty()) return

        val textSize = bgPaint.textSize
        val baseRgb = contentColor and 0x00FFFFFF

        if (!isActiveLine) {
            bgPaint.color = (0xFF shl 24) or baseRgb
            bgPaint.alpha = 255
            bgPaint.shader = null
            bgPaint.clearShadowLayer()
            for (row in visualRows) {
                for (u in row.units) {
                    canvas.drawText(u.text, row.offsetX + u.x0, row.baselineY, bgPaint)
                }
            }
            return
        }

        val clock = currentTimeMs
        val dimColor = ((255 * DEFAULT_KARAOKE_DIM_ALPHA).roundToInt() shl 24) or baseRgb
        val fillColor = if (rainbowEnabled) {
            boostColorHdr(Color.HSVToColor(floatArrayOf(150f, 0.88f, 1f)))
        } else {
            boostColorHdr((0xFF shl 24) or baseRgb)
        }

        for (row in visualRows) {
            val rowLeft = row.offsetX
            val rowWidth = row.width.coerceAtLeast(1f)
            val rainbowShader = if (rainbowEnabled) {
                buildRowRainbowShader(rowLeft, rowLeft + rowWidth)
            } else null

            for (i in row.units.indices) {
                val u = row.units[i]
                val progress = if (u.endMs == u.beginMs) {
                    if (clock >= u.beginMs) 1f else 0f
                } else {
                    ((clock - u.beginMs).toFloat() / u.durationMs).coerceIn(0f, 1f)
                }

                val ux0 = row.offsetX + u.x0
                val ux1 = row.offsetX + u.x1
                val uw = (ux1 - ux0).coerceAtLeast(1f)
                val leftRoom = u.x0.coerceAtLeast(0f)
                val rightRoom = (row.width - u.x1).coerceAtLeast(0f)

                val dyLift = if (!wordLiftEnabled) {
                    0f
                } else if (sustainMotion) {
                    -2f * density * LyricEmphasisMath.appleReferenceWordLift((clock - u.beginMs).coerceAtLeast(0L))
                } else {
                    -max(textSize * 0.06f, 5f) * progress
                }

                val letterCount = u.text.length
                val sustainEnd = u.sustainEndMs
                val flamingoEligible = sustainMotion && sustainEnd != null &&
                    u.sustainDurationMs >= 1000L && letterCount in 2..10
                val flamingoActive = flamingoEligible && clock > u.beginMs && clock < sustainEnd

                val sustainEnvelope = if (u.sustainEndMs != null) {
                    if (sustainMotion) {
                        LyricEmphasisMath.appleReferenceEmphasis(clock - u.beginMs, u.sustainDurationMs)
                    } else {
                        LyricEmphasisMath.coneSustainGlowAlpha(clock - u.beginMs, u.sustainDurationMs)
                    }
                } else 0f

                var wordScale = 1f
                var clampShiftX = 0f
                if (sustainMotion && u.sustainEndMs != null && !flamingoEligible) {
                    val amount = ((u.sustainDurationMs / 1000f).coerceIn(1f, 2f) - 1f) * 0.03f
                    val rawScale = 1f + amount * sustainEnvelope
                    val maxScale = 1f + (leftRoom + rightRoom) / uw
                    wordScale = rawScale.coerceAtMost(maxScale)
                    val overflow = uw * (wordScale - 1f) * 0.5f
                    clampShiftX = (overflow - leftRoom).coerceAtLeast(0f) - (overflow - rightRoom).coerceAtLeast(0f)
                }

                val soft = if (sustainMotion) {
                    (30f * density / uw).coerceIn(DEFAULT_KARAOKE_FEATHER, 1f)
                } else {
                    DEFAULT_KARAOKE_FEATHER
                }

                fun paintUnitPass(
                    subText: String,
                    subX: Float,
                    subWidth: Float,
                    relXStart: Float,
                    subScale: Float,
                    subPivotX: Float,
                    subDy: Float
                ) {
                    canvas.save()
                    canvas.translate(clampShiftX, subDy)
                    if (abs(subScale - 1f) > 0.001f) {
                        canvas.scale(subScale, subScale, subPivotX, row.baselineY)
                    }

                    // Glow halo (masked to revealed range)
                    val glowStrength = sustainEnvelope.coerceIn(0f, if (hdrHighlightEnabled) 2.2f else 1.5f)
                    if (glowStrength > 0.02f && progress > 0f) {
                        drawHalo(
                            canvas = canvas,
                            text = subText,
                            x = subX,
                            baselineY = row.baselineY,
                            ux0 = ux0,
                            uw = uw,
                            progress = progress,
                            soft = soft,
                            glow = glowStrength,
                            sustainDur = u.sustainDurationMs
                        )
                    }

                    // Dim + Feathered Bright Fill
                    val glowShadow = glowStrength.takeIf { it > 0.05f }?.let { ga ->
                        val sb = boostColorHdr((0xFF shl 24) or baseRgb)
                        (6f * ga) to ((0.24f * ga).coerceIn(0f, 1f) to sb)
                    }

                    when {
                        progress <= 0f -> {
                            bgPaint.color = dimColor
                            bgPaint.shader = null
                            bgPaint.clearShadowLayer()
                            canvas.drawText(subText, subX, row.baselineY, bgPaint)
                        }
                        progress >= 1f -> {
                            hlPaint.shader = rainbowShader
                            hlPaint.color = fillColor
                            if (glowShadow != null) {
                                val (r, pair) = glowShadow
                                val (a, col) = pair
                                val aByte = (a * 255f).roundToInt().coerceIn(0, 255)
                                hlPaint.setShadowLayer(r, 0f, 0f, (aByte shl 24) or (col and 0x00FFFFFF))
                            } else {
                                hlPaint.clearShadowLayer()
                            }
                            canvas.drawText(subText, subX, row.baselineY, hlPaint)
                            hlPaint.clearShadowLayer()
                            hlPaint.shader = null
                        }
                        else -> {
                            bgPaint.color = dimColor
                            bgPaint.shader = null
                            bgPaint.clearShadowLayer()
                            canvas.drawText(subText, subX, row.baselineY, bgPaint)

                            val pad = textSize * 0.25f
                            val sc = canvas.saveLayer(
                                subX - pad,
                                row.baselineY - ascentPx - pad,
                                subX + subWidth + pad,
                                row.baselineY + bgPaint.fontMetrics.descent + pad,
                                null
                            )
                            hlPaint.shader = rainbowShader
                            hlPaint.color = fillColor
                            canvas.drawText(subText, subX, row.baselineY, hlPaint)
                            hlPaint.shader = null

                            val edge = progress * (1f + soft)
                            val solidFrac = (edge - soft).coerceIn(0f, 1f)
                            val clearFrac = edge.coerceIn(0f, 1f)
                            val maskStartX = ux0 + solidFrac * uw
                            val maskEndX = ux0 + max(solidFrac + 0.0005f, clearFrac) * uw
                            maskPaint.shader = LinearGradient(
                                maskStartX, 0f, maskEndX, 0f,
                                Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP
                            )
                            canvas.drawRect(
                                subX - pad,
                                row.baselineY - ascentPx - pad,
                                subX + subWidth + pad,
                                row.baselineY + bgPaint.fontMetrics.descent + pad,
                                maskPaint
                            )
                            maskPaint.shader = null
                            canvas.restoreToCount(sc)
                        }
                    }
                    canvas.restore()
                }

                if (!flamingoActive) {
                    paintUnitPass(
                        subText = u.text,
                        subX = ux0,
                        subWidth = uw,
                        relXStart = 0f,
                        subScale = wordScale,
                        subPivotX = (ux0 + ux1) * 0.5f,
                        subDy = dyLift
                    )
                } else {
                    val dur = u.sustainDurationMs
                    val elapsed = clock - u.beginMs
                    val strength = LyricEmphasisMath.flamingoWaveStrength(dur)
                    val liftPx = 1f * density
                    var cx = ux0
                    for (idx in u.charTexts.indices) {
                        val cw = u.charWidths.getOrNull(idx) ?: 0f
                        val ch = u.charTexts[idx]
                        val bell = LyricEmphasisMath.flamingoLetterEmphasis(elapsed, dur, idx, letterCount)
                        val cScale = 1f + (0.06f + 0.06f * strength) * bell * strength.coerceAtLeast(0.35f)
                        val cDy = dyLift - liftPx * bell * strength
                        canvas.save()
                        val clipL = if (idx == 0) ux0 - textSize * 0.3f else cx - 1f
                        val clipR = if (idx == letterCount - 1) ux1 + textSize * 0.3f else cx + cw + 1f
                        canvas.clipRect(clipL, 0f, clipR, height.toFloat())
                        paintUnitPass(
                            subText = ch,
                            subX = cx,
                            subWidth = cw.coerceAtLeast(1f),
                            relXStart = cx - ux0,
                            subScale = cScale,
                            subPivotX = cx + cw * 0.5f,
                            subDy = cDy
                        )
                        canvas.restore()
                        cx += cw
                    }
                }
            }
        }
    }

    private fun drawHalo(
        canvas: Canvas,
        text: String,
        x: Float,
        baselineY: Float,
        ux0: Float,
        uw: Float,
        progress: Float,
        soft: Float,
        glow: Float,
        sustainDur: Long
    ) {
        val durationScale = ((sustainDur - 600L).coerceAtLeast(0L) / 2400f).coerceIn(0f, 1f)
        val blurRadius = (8f + durationScale * 6f) * glow * (density * 0.45f)
        val haloAlpha = ((0.32f + durationScale * 0.14f) * glow).coerceIn(0f, 1f)
        if (haloAlpha <= 0.01f || blurRadius < 0.5f) return

        val pad = blurRadius * 2f + 16f * density
        val sc = canvas.saveLayer(
            ux0 - pad,
            baselineY - ascentPx - pad,
            ux0 + uw + pad,
            baselineY + bgPaint.fontMetrics.descent + pad,
            null
        )
        val key = (blurRadius * 2f).roundToInt()
        if (key != cachedBlurKey) {
            cachedBlurKey = key
            haloPaint.maskFilter = BlurMaskFilter(blurRadius.coerceAtLeast(0.5f), BlurMaskFilter.Blur.NORMAL)
        }
        val useRealHdr = hdrHighlightEnabled && hdrGain > 1.01f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        if (useRealHdr) {
            haloPaint.setColor(LyricHdrWindowHelper.extendedColor(contentColor, haloAlpha, hdrGain))
        } else {
            val boosted = boostColorHdr((0xFF shl 24) or (contentColor and 0x00FFFFFF))
            val aByte = (haloAlpha * 255f).roundToInt().coerceIn(0, 255)
            haloPaint.color = (aByte shl 24) or (boosted and 0x00FFFFFF)
        }
        canvas.drawText(text, x, baselineY, haloPaint)

        if (progress < 1f) {
            val edge = progress * (1f + soft)
            val solidFrac = (edge - soft).coerceIn(0f, 1f)
            val clearFrac = edge.coerceIn(0f, 1f)
            val maskStartX = ux0 + solidFrac * uw
            val maskEndX = ux0 + max(solidFrac + 0.0005f, clearFrac) * uw
            maskPaint.shader = LinearGradient(
                maskStartX, 0f, maskEndX, 0f,
                Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            canvas.drawRect(
                ux0 - pad,
                baselineY - ascentPx - pad,
                ux0 + uw + pad,
                baselineY + bgPaint.fontMetrics.descent + pad,
                maskPaint
            )
            maskPaint.shader = null
        }
        canvas.restoreToCount(sc)
    }

    private fun buildRowRainbowShader(startX: Float, endX: Float): LinearGradient {
        val count = RAINBOW_COLORS.size
        val cols = IntArray(count) { i -> boostColorHdr(RAINBOW_COLORS[i]) }
        return LinearGradient(startX, 0f, max(startX + 1f, endX), 0f, cols, null, Shader.TileMode.CLAMP)
    }

    private fun boostColorHdr(argb: Int): Int =
        LyricHdrWindowHelper.withHdrHighlightBoost(argb, hdrHighlightEnabled, hdrRatio)

    companion object {
        private const val DEFAULT_KARAOKE_DIM_ALPHA = 0.36f
        private const val DEFAULT_KARAOKE_FEATHER = 0.15f

        private val RAINBOW_COLORS = intArrayOf(
            0xFFFF3B30.toInt(),
            0xFFFF9500.toInt(),
            0xFFFFCC00.toInt(),
            0xFF34C759.toInt(),
            0xFF5AC8FA.toInt(),
            0xFF007AFF.toInt(),
            0xFFAF52DE.toInt()
        )

        private fun Char.isLatinLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

        private fun isCjkChar(c: Char): Boolean {
            val block = Character.UnicodeBlock.of(c)
            return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B ||
                block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
                block == Character.UnicodeBlock.HIRAGANA ||
                block == Character.UnicodeBlock.KATAKANA ||
                block == Character.UnicodeBlock.KATAKANA_PHONETIC_EXTENSIONS ||
                block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
                block == Character.UnicodeBlock.HANGUL_JAMO ||
                block == Character.UnicodeBlock.HANGUL_COMPATIBILITY_JAMO
        }
    }
}
