package io.github.neutronlyrichook

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * 词幕 (`io.github.proify.lyricon`) faithful word-by-word lyric renderer supporting:
 * - Multi-line wrapped TTML / enhanced LRC word spans
 * - Smooth progressive horizontal syllable fill with soft feather edge
 * - `WaveLiftEffect` (400ms pre-entry sine float-up + -0.05em sustained lift)
 * - `EmphasisGroup` + `EmphasizeGlowEffect` (cubic-bezier LUT staggered scale, spread, and white glow)
 */
class LyricWordLineView(context: Context) : View(context) {

    private data class EmphasisGroup(
        val beginMs: Long,
        val endMs: Long,
        val charCount: Int,
        val isLineTail: Boolean
    ) {
        val durationMs: Long = (endMs - beginMs).coerceAtLeast(1L)
        val totalDurationMs: Long = max(800L, durationMs)
        val riseDurationMs: Float = min(500f, totalDurationMs * 0.45f)
        val amount: Float
        val blur: Float
        val spread: Float
        val charStaggerMs: Float

        init {
            val baseAmount = min(1.2f, powerCurve(durationMs / 2000f) * 0.6f)
            val baseBlur = min(0.8f, powerCurve(durationMs / 3000f) * 0.5f)
            if (isLineTail) {
                amount = min(1.2f, baseAmount * 1.6f)
                blur = min(0.8f, baseBlur * 1.5f)
                spread = 1.2f
            } else {
                amount = baseAmount
                blur = baseBlur
                spread = 1.0f
            }
            charStaggerMs = durationMs.toFloat() / 2.5f / charCount.coerceAtLeast(1)
        }
    }

    private data class PreparedWord(
        val beginMs: Long,
        val endMs: Long,
        val text: String,
        val isCjk: Boolean,
        val charWidths: FloatArray,
        val charTexts: Array<String>,
        var emphasisGroup: EmphasisGroup? = null,
        var emphasisCharOffset: Int = 0
    )

    private data class VisualUnit(
        val text: String,
        val x0: Float,
        val x1: Float,
        val beginMs: Long,
        val endMs: Long,
        val isCjk: Boolean,
        val emphasisGroup: EmphasisGroup?,
        val emphasisCharIndex: Int
    )

    private data class VisualRow(
        val units: List<VisualUnit>,
        val width: Float,
        var offsetX: Float = 0f,
        var baselineY: Float = 0f
    )

    private val bgPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        letterSpacing = 0f
    }

    private val hlPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        letterSpacing = 0f
    }

    private var boundWords: List<LyricWordSpan> = emptyList()
    private var boundText: String = ""
    private var preparedWords: List<PreparedWord> = emptyList()
    private var visualRows: List<VisualRow> = emptyList()
    private var lastLayoutWidth = -1

    private var contentColor: Int = Color.WHITE
    private var textSizeSp: Float = 34f
    private var centerAlign: Boolean = false
    private var isActiveLine: Boolean = false
    private var isLineSynced: Boolean = true
    private var currentTimeMs: Long = 0L
    private var lineStartMs: Long = 0L
    private var lineEndMs: Long = 0L

    private var topPaddingPx = 0f
    private var rowHeightPx = 0f
    private var rowStepPx = 0f
    private var ascentPx = 0f
    private var featherWidthPx = 18f

    init {
        isFocusable = false
        isClickable = false
        // Allow glow & upward float to bleed cleanly outside view bounds when close to edge
        setLayerType(LAYER_TYPE_NONE, null)
        updateMetrics(34f, Color.WHITE, null, false)
    }

    fun updateMetrics(
        sizeSp: Float,
        color: Int,
        typeface: Typeface?,
        center: Boolean
    ) {
        val textPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            sizeSp,
            resources.displayMetrics
        )
        val sizeChanged = abs(bgPaint.textSize - textPx) > 0.25f || bgPaint.typeface !== typeface
        val alignChanged = centerAlign != center
        val colorChanged = contentColor != color
        textSizeSp = sizeSp
        contentColor = color
        centerAlign = center

        bgPaint.textSize = textPx
        hlPaint.textSize = textPx
        if (typeface != null) {
            bgPaint.typeface = typeface
            hlPaint.typeface = typeface
        }

        val fm = bgPaint.fontMetrics
        ascentPx = -fm.ascent
        val lineNatural = ceil((fm.descent - fm.ascent).toDouble()).toFloat()
        // Extra top space so WaveLift (-0.10em) + Emphasis lift/scale don't get clipped at row top
        topPaddingPx = ceil((textPx * 0.16f).toDouble()).toFloat()
        rowHeightPx = lineNatural + topPaddingPx + ceil((textPx * 0.08f).toDouble()).toFloat()
        rowStepPx = lineNatural * 1.14f
        featherWidthPx = (textPx * 0.38f).coerceAtLeast(10f)

        if (sizeChanged && boundWords.isNotEmpty()) {
            preparedWords = prepareWords(boundWords)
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
        line: LyricLine,
        active: Boolean,
        synced: Boolean,
        timeMs: Long,
        sizeSp: Float,
        color: Int,
        typeface: Typeface?,
        center: Boolean
    ) {
        updateMetrics(sizeSp, color, typeface, center)
        val dataChanged = boundText != line.text ||
            boundWords.size != line.words.size ||
            lineStartMs != line.timeMs ||
            lineEndMs != line.endTimeMs ||
            (boundWords.isNotEmpty() && line.words.isNotEmpty() && boundWords[0] != line.words[0])

        isActiveLine = active
        isLineSynced = synced
        currentTimeMs = timeMs
        lineStartMs = line.timeMs
        lineEndMs = line.endTimeMs

        if (dataChanged) {
            boundText = line.text
            boundWords = line.words
            preparedWords = prepareWords(line.words)
            lastLayoutWidth = -1
            requestLayout()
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

    private fun prepareWords(words: List<LyricWordSpan>): List<PreparedWord> {
        if (words.isEmpty()) return emptyList()
        val list = ArrayList<PreparedWord>(words.size)
        for (w in words) {
            val txt = w.text
            if (txt.isEmpty()) continue
            val chars = txt.toCharArray()
            val widths = FloatArray(chars.size)
            bgPaint.getTextWidths(chars, 0, chars.size, widths)
            val charStrs = Array(chars.size) { idx -> chars[idx].toString() }
            val isCjk = txt.any { isCjkChar(it) }
            list.add(
                PreparedWord(
                    beginMs = w.beginMs,
                    endMs = max(w.endMs, w.beginMs + 1L),
                    text = txt,
                    isCjk = isCjk,
                    charWidths = widths,
                    charTexts = charStrs
                )
            )
        }
        assignEmphasisGroups(list)
        return list
    }

    private fun assignEmphasisGroups(words: List<PreparedWord>) {
        if (words.isEmpty()) return
        val lastWordIdx = words.lastIndex
        var i = 0
        while (i < words.size) {
            val cur = words[i]
            val curDu = cur.endMs - cur.beginMs
            val isLast = i == lastWordIdx
            if (!shouldEmphasize(cur, isLast)) {
                i++
                continue
            }
            if (cur.isCjk) {
                val trimCount = cur.text.count { !it.isWhitespace() }.coerceAtLeast(1)
                cur.emphasisGroup = EmphasisGroup(cur.beginMs, cur.endMs, trimCount, isLast)
                cur.emphasisCharOffset = 0
                i++
            } else {
                // Merge consecutive emphasized non-CJK words separated by brief gaps
                var j = i
                var endMs = cur.endMs
                var groupTail = isLast
                var totalTrimChars = cur.text.count { !it.isWhitespace() }
                while (j + 1 < words.size) {
                    val nxt = words[j + 1]
                    if (nxt.isCjk || (nxt.beginMs - words[j].endMs) > 50L) break
                    val nxtIsLast = (j + 1) == lastWordIdx
                    if (!shouldEmphasize(nxt, nxtIsLast)) break
                    j++
                    endMs = nxt.endMs
                    if (nxtIsLast) groupTail = true
                    totalTrimChars += nxt.text.count { !it.isWhitespace() }
                }
                val group = EmphasisGroup(cur.beginMs, endMs, totalTrimChars.coerceAtLeast(1), groupTail)
                var offset = 0
                for (k in i..j) {
                    words[k].emphasisGroup = group
                    words[k].emphasisCharOffset = offset
                    offset += words[k].text.count { !it.isWhitespace() }
                }
                i = j + 1
            }
        }
    }

    private fun shouldEmphasize(word: PreparedWord, isLineTail: Boolean): Boolean {
        val du = word.endMs - word.beginMs
        if (du < 1000L) return false
        if (word.isCjk) return true
        val trimmedLen = word.text.trim().length
        return trimmedLen in 2..7 || (isLineTail && trimmedLen >= 1 && du >= 1200L)
    }

    private fun rebuildVisualRows(availWidth: Int) {
        lastLayoutWidth = availWidth
        if (preparedWords.isEmpty()) {
            visualRows = emptyList()
            return
        }

        // Convert PreparedWords into atomic tokens for greedy wrapping:
        // CJK words split per-character for clean line breaks and per-char float/glow,
        // non-CJK emphasized words split per-char but wrap together as a word token!
        val rows = ArrayList<VisualRow>()
        var currentUnits = ArrayList<VisualUnit>()
        var cursorX = 0f

        fun flushRow() {
            if (currentUnits.isEmpty()) return
            // Trim trailing pure whitespace widths at visual row end
            var rowWidth = cursorX
            if (currentUnits.last().text.isBlank()) {
                rowWidth = currentUnits.last().x0
            }
            val startOffset = if (centerAlign) ((availWidth - rowWidth) * 0.5f).coerceAtLeast(0f) else 0f
            val row = VisualRow(
                units = currentUnits,
                width = rowWidth,
                offsetX = paddingLeft + startOffset,
                baselineY = paddingTop + topPaddingPx + ascentPx + rows.size * rowStepPx
            )
            rows.add(row)
            currentUnits = ArrayList()
            cursorX = 0f
        }

        for (w in preparedWords) {
            val wordWidth = w.charWidths.sum()
            if (w.isCjk) {
                val charCount = w.charTexts.size
                val wordDur = (w.endMs - w.beginMs).coerceAtLeast(1L)
                var animIdx = 0
                for (c in w.charTexts.indices) {
                    val cw = w.charWidths[c]
                    val ch = w.charTexts[c]
                    val isSpace = ch[0].isWhitespace()
                    if (cursorX > 0f && cursorX + cw > availWidth && !isSpace) {
                        flushRow()
                    }
                    if (cursorX == 0f && isSpace) {
                        continue
                    }
                    val cBegin = w.beginMs + (wordDur * c) / charCount
                    val cEnd = w.beginMs + (wordDur * (c + 1)) / charCount
                    val cGroup = if (isSpace) null else w.emphasisGroup
                    val cIdx = if (isSpace) 0 else w.emphasisCharOffset + animIdx
                    if (!isSpace) animIdx++
                    currentUnits.add(
                        VisualUnit(
                            text = ch,
                            x0 = cursorX,
                            x1 = cursorX + cw,
                            beginMs = cBegin,
                            endMs = max(cEnd, cBegin + 1L),
                            isCjk = true,
                            emphasisGroup = cGroup,
                            emphasisCharIndex = cIdx
                        )
                    )
                    cursorX += cw
                }
            } else {
                // Keep Latin word intact on same line unless it's wider than the entire line
                val isPureSpace = w.text.isBlank()
                if (!isPureSpace && cursorX > 0f && cursorX + wordWidth > availWidth) {
                    flushRow()
                }
                if (cursorX == 0f && isPureSpace) {
                    continue
                }
                if (w.emphasisGroup != null) {
                    var animIdx = 0
                    for (c in w.charTexts.indices) {
                        val cw = w.charWidths[c]
                        val ch = w.charTexts[c]
                        val isSpace = ch[0].isWhitespace()
                        if (cursorX > 0f && cursorX + cw > availWidth && !isSpace) {
                            flushRow()
                        }
                        val cGroup = if (isSpace) null else w.emphasisGroup
                        val cIdx = if (isSpace) 0 else w.emphasisCharOffset + animIdx
                        if (!isSpace) animIdx++
                        currentUnits.add(
                            VisualUnit(
                                text = ch,
                                x0 = cursorX,
                                x1 = cursorX + cw,
                                beginMs = w.beginMs,
                                endMs = w.endMs,
                                isCjk = false,
                                emphasisGroup = cGroup,
                                emphasisCharIndex = cIdx
                            )
                        )
                        cursorX += cw
                    }
                } else {
                    currentUnits.add(
                        VisualUnit(
                            text = w.text,
                            x0 = cursorX,
                            x1 = cursorX + wordWidth,
                            beginMs = w.beginMs,
                            endMs = w.endMs,
                            isCjk = false,
                            emphasisGroup = null,
                            emphasisCharIndex = 0
                        )
                    )
                    cursorX += wordWidth
                }
            }
        }
        flushRow()
        visualRows = rows
    }

    private fun relayoutRows(viewWidth: Int) {
        val availWidth = (viewWidth - paddingLeft - paddingRight).coerceAtLeast(1)
        for (idx in visualRows.indices) {
            val r = visualRows[idx]
            val startOffset = if (centerAlign) ((availWidth - r.width) * 0.5f).coerceAtLeast(0f) else 0f
            r.offsetX = paddingLeft + startOffset
            r.baselineY = paddingTop + topPaddingPx + ascentPx + idx * rowStepPx
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (visualRows.isEmpty()) return

        val textSize = bgPaint.textSize
        val baseRgb = contentColor and 0x00FFFFFF

        if (!isActiveLine) {
            // Crisp uniform inactive line (parent Row alpha/scale handles distance attenuation)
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

        // Active word-by-word animated line:
        // Base layer is dim white (0.42) + glowing/lifted syllables, Highlight layer sweeps liquid white (1.0).
        bgPaint.color = baseRgb
        bgPaint.alpha = (255 * 0.42f).toInt()
        bgPaint.shader = null

        hlPaint.color = (0xFF shl 24) or baseRgb
        hlPaint.alpha = 255

        for (row in visualRows) {
            // Determine continuous highlight X across this visual row
            val rowHlX = computeRowHighlightX(row)

            // Pass 1: Background base glyphs with motion + glow halo
            for (u in row.units) {
                val (dx, dy, scale, glowRadius, glowAlpha) = computeTransform(u, textSize)
                drawTransformedUnit(
                    canvas = canvas,
                    paint = bgPaint,
                    text = u.text,
                    x0 = row.offsetX + u.x0,
                    x1 = row.offsetX + u.x1,
                    baselineY = row.baselineY,
                    dx = dx,
                    dy = dy,
                    scale = scale,
                    glowRadius = glowRadius,
                    glowAlpha = glowAlpha
                )
            }

            // Pass 2: Progressive Highlight fill from row left to rowHlX with soft feather edge
            if (rowHlX > 0.5f) {
                val absLeft = row.offsetX
                val absHlRight = row.offsetX + rowHlX
                val softEdge = min(featherWidthPx, rowHlX * 0.5f)
                val fullEnd = (absHlRight - softEdge).coerceAtLeast(absLeft)

                // Draw units cleanly clipped into [absLeft, absHlRight] with alpha-feathered edge on the boundary
                for (u in row.units) {
                    val ux0 = row.offsetX + u.x0
                    val ux1 = row.offsetX + u.x1
                    if (ux0 >= absHlRight) break

                    val (dx, dy, scale, _, _) = computeTransform(u, textSize)
                    val overflow = if (scale > 1f) (u.x1 - u.x0) * (scale - 1f) * 0.5f else 0f
                    val unitLeft = ux0 + dx - overflow
                    val unitRight = ux1 + dx + overflow

                    if (unitRight <= fullEnd) {
                        // Completely highlighted unit — direct draw!
                        hlPaint.shader = null
                        hlPaint.alpha = 255
                        drawTransformedUnit(canvas, hlPaint, u.text, ux0, ux1, row.baselineY, dx, dy, scale, 0f, 0f)
                    } else {
                        // Intersecting or tail unit under soft feather gradient
                        canvas.save()
                        canvas.clipRect(
                            min(ux0 - overflow, absLeft),
                            0f,
                            min(unitRight + featherWidthPx, absHlRight),
                            height.toFloat()
                        )
                        val gradStart = (absHlRight - softEdge).coerceAtLeast(absLeft)
                        hlPaint.shader = if (softEdge > 1f) {
                            LinearGradient(
                                gradStart, 0f, absHlRight, 0f,
                                (0xFF shl 24) or baseRgb,
                                baseRgb,
                                Shader.TileMode.CLAMP
                            )
                        } else {
                            null
                        }
                        hlPaint.alpha = 255
                        drawTransformedUnit(canvas, hlPaint, u.text, ux0, ux1, row.baselineY, dx, dy, scale, 0f, 0f)
                        hlPaint.shader = null
                        canvas.restore()
                    }
                }
            }
        }
    }

    private fun computeRowHighlightX(row: VisualRow): Float {
        if (row.units.isEmpty()) return 0f
        var hl = 0f
        for (u in row.units) {
            when {
                currentTimeMs >= u.endMs -> hl = u.x1
                currentTimeMs <= u.beginMs -> break
                else -> {
                    val dur = (u.endMs - u.beginMs).coerceAtLeast(1L).toFloat()
                    val frac = ((currentTimeMs - u.beginMs) / dur).coerceIn(0f, 1f)
                    hl = u.x0 + (u.x1 - u.x0) * frac
                    break
                }
            }
        }
        return hl
    }

    private data class UnitTransform(
        val dx: Float,
        val dy: Float,
        val scale: Float,
        val glowRadius: Float,
        val glowAlpha: Float
    )

    private fun computeTransform(u: VisualUnit, textSize: Float): UnitTransform {
        var dx = 0f
        var dy = 0f
        var scale = 1f
        var glowRadius = 0f
        var glowAlpha = 0f

        // 1. WaveLiftEffect (exact 词幕 formula: sustained -0.05em lift + 400ms pre-entry sine float-up)
        val unitDu = max(1000L, u.endMs - u.beginMs).toFloat()
        val floatDuration = unitDu * 1.4f
        val elapsed = (currentTimeMs - u.beginMs).toFloat()
        if (elapsed >= 0f) {
            dy -= textSize * 0.05f
        }
        val floatTime = elapsed + 400f
        if (floatTime > 0f && floatTime < floatDuration) {
            val x = floatTime / floatDuration
            dy -= textSize * 0.05f * sin(x * PI).toFloat()
        }

        // Subtle luminous syllable glow while actively being sung
        if (elapsed >= 0f && currentTimeMs <= u.endMs + 280L) {
            val unitSpan = max(120L, u.endMs - u.beginMs).toFloat()
            val normIn = (elapsed / min(220f, unitSpan * 0.5f)).coerceIn(0f, 1f)
            val afterEnd = (currentTimeMs - u.endMs).coerceAtLeast(0L).toFloat()
            val normOut = (1f - afterEnd / 280f).coerceIn(0f, 1f)
            val syllableGlow = normIn * normOut
            glowRadius = max(glowRadius, textSize * 0.20f)
            glowAlpha = max(glowAlpha, syllableGlow * 0.62f)
        }

        // 2. EmphasizeGlowEffect (exact 词幕 staggered cubic-bezier LUT scale, spread & glow)
        val group = u.emphasisGroup
        if (group != null) {
            val stagger = u.emphasisCharIndex * group.charStaggerMs
            val relTime = (currentTimeMs - group.beginMs) - stagger
            val totalDur = group.totalDurationMs.toFloat()
            if (relTime in 0f..totalDur) {
                val rise = group.riseDurationMs
                val eased = if (relTime < rise) {
                    EmpEasing.rise(relTime / rise)
                } else {
                    val fall = (totalDur - rise).coerceAtLeast(1f)
                    EmpEasing.fall((relTime - rise) / fall)
                }
                scale *= 1f + eased * 0.10f * group.amount
                dx += -eased * 0.03f * group.amount * group.spread * textSize
                dy += -eased * 0.025f * group.amount * textSize
                glowRadius = max(glowRadius, min(0.32f, group.blur * 0.34f) * textSize)
                glowAlpha = max(glowAlpha, min(1f, eased * group.blur * 1.25f))
            }
        }

        return UnitTransform(dx, dy, scale, glowRadius, glowAlpha)
    }

    private fun drawTransformedUnit(
        canvas: Canvas,
        paint: TextPaint,
        text: String,
        x0: Float,
        x1: Float,
        baselineY: Float,
        dx: Float,
        dy: Float,
        scale: Float,
        glowRadius: Float,
        glowAlpha: Float
    ) {
        val drawX = x0 + dx
        val drawY = baselineY + dy
        val hasScale = abs(scale - 1f) > 0.001f
        val hasGlow = glowRadius > 0.5f && glowAlpha > 0.01f

        if (hasScale) {
            canvas.save()
            val cx = (x0 + x1) * 0.5f + dx
            canvas.scale(scale, scale, cx, drawY)
        }
        if (hasGlow) {
            val gByte = (glowAlpha.coerceIn(0f, 1f) * 235f).toInt().coerceIn(0, 255)
            paint.setShadowLayer(glowRadius, 0f, 0f, Color.argb(gByte, 255, 255, 255))
        }
        canvas.drawText(text, drawX, drawY, paint)
        if (hasGlow) {
            paint.clearShadowLayer()
        }
        if (hasScale) {
            canvas.restore()
        }
    }

    private object EmpEasing {
        private const val TABLE_SIZE = 512
        private val riseLut = buildLut(0.2f, 0.4f, 0.58f, 1.0f, invert = false)
        private val fallLut = buildLut(0.3f, 0.0f, 0.58f, 1.0f, invert = true)

        fun rise(t: Float): Float = sample(riseLut, t)
        fun fall(t: Float): Float = sample(fallLut, t)

        private fun sample(lut: FloatArray, t: Float): Float {
            val c = t.coerceIn(0f, 1f) * TABLE_SIZE
            val i = c.toInt().coerceAtMost(TABLE_SIZE - 1)
            val f = c - i
            return lut[i] + (lut[i + 1] - lut[i]) * f
        }

        private fun buildLut(x1: Float, y1: Float, x2: Float, y2: Float, invert: Boolean): FloatArray {
            val lut = FloatArray(TABLE_SIZE + 1)
            for (i in 0..TABLE_SIZE) {
                val xTarget = i.toFloat() / TABLE_SIZE
                val y = solveCubicBezierY(x1, y1, x2, y2, xTarget)
                lut[i] = if (invert) 1f - y else y
            }
            return lut
        }

        private fun solveCubicBezierY(x1: Float, y1: Float, x2: Float, y2: Float, xTarget: Float): Float {
            var lo = 0f
            var hi = 1f
            for (iter in 0 until 14) {
                val mid = (lo + hi) * 0.5f
                val u = 1f - mid
                val x = 3f * u * u * mid * x1 + 3f * u * mid * mid * x2 + mid * mid * mid
                if (x < xTarget) lo = mid else hi = mid
            }
            val t = (lo + hi) * 0.5f
            val u = 1f - t
            return 3f * u * u * t * y1 + 3f * u * t * t * y2 + t * t * t
        }
    }

    companion object {
        private fun powerCurve(norm: Float): Float {
            val c = norm.coerceIn(0f, 1f)
            return c.pow(1f / 0.65f)
        }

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
