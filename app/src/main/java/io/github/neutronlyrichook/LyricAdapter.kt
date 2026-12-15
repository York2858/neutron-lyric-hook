package io.github.neutronlyrichook

import android.app.Activity
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * `lyricon-source`-aligned lyrics adapter supporting word-by-word karaoke, line sweep,
 * Flame/Cone sustain emphasis, roma/pronunciation, backing vocals, duet alignment,
 * breathing 3-dot interludes, progressive non-current DECAL blur, and tap ripple.
 */
private const val VIEW_TYPE_LINE = 0
private const val VIEW_TYPE_INTERLUDE = 1

internal class LyricAdapter(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    initialSettings: LyricDisplaySettings,
    private val clearManualScrollLock: () -> Unit,
    private val lyricOffsetMs: () -> Int
) : BaseAdapter() {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    private var items: List<LyricLine> = emptyList()
    private var timeline = LyricTimeline(items, synced = false)
    private var activeInterlude: LyricInterlude? = null
    private var activeLineIdx: Int = -1
    private var activeLineIndices: Set<Int> = emptySet()
    private var isSyncedLyrics: Boolean = true
    private var contentColor: Int = Color.WHITE
    private var isPlaying: Boolean = false
    private var scrollFocusAdapterPos: Int = -1
    private var manualFocusActive: Boolean = false
    private var settings: LyricDisplaySettings = initialSettings
    private val blurEffects = mutableMapOf<Float, RenderEffect>()
    private var hdrWindowGain: Float = 1f
    private var compactLandscape: Boolean = false
    private var currentPosMs: Long = 0L

    fun highlightAt(posMs: Long) = timeline.highlightAt(posMs)
    fun getActiveLineIndices(): Set<Int> = activeLineIndices
    fun currentInterlude(): LyricInterlude? = activeInterlude
    fun hasActiveInterlude(): Boolean = activeInterlude != null

    fun isInterludePosition(adapterPos: Int): Boolean {
        val slot = activeInterlude?.nextLineIndex ?: return false
        return adapterPos == slot
    }

    fun getInterludeAt(adapterPos: Int): LyricInterlude? {
        return if (isInterludePosition(adapterPos)) activeInterlude else null
    }

    fun getLineAtAdapterPos(adapterPos: Int): LyricLine? {
        val lineIdx = lineIndexForAdapterPos(adapterPos) ?: return null
        return items.getOrNull(lineIdx)
    }

    private fun lineIndexForAdapterPos(adapterPos: Int): Int? {
        val slot = activeInterlude?.nextLineIndex
        return when {
            slot == null -> adapterPos
            adapterPos == slot -> null
            adapterPos < slot -> adapterPos
            else -> adapterPos - 1
        }
    }

    private fun anchorAdapterPos(): Int {
        val slot = activeInterlude?.nextLineIndex
        if (slot != null) return slot
        return activeLineIdx
    }

    fun submit(newItems: List<LyricLine>, active: Int, playing: Boolean, synced: Boolean) {
        if (items !== newItems || isSyncedLyrics != synced) {
            timeline = LyricTimeline(newItems, synced)
        }
        items = newItems
        isSyncedLyrics = synced
        activeInterlude = null
        activeLineIdx = active
        activeLineIndices = if (active in newItems.indices) setOf(active) else emptySet()
        isPlaying = playing
        notifyDataSetChanged()
    }

    fun updatePlaybackState(
        posMs: Long,
        activeLine: Int,
        activeIndices: Set<Int>,
        interlude: LyricInterlude?
    ) {
        currentPosMs = posMs
        val changed = activeLineIdx != activeLine ||
            activeLineIndices != activeIndices ||
            activeInterlude != interlude
        activeLineIdx = activeLine
        activeLineIndices = activeIndices
        activeInterlude = interlude
        if (changed) {
            notifyDataSetChanged()
        }
    }

    fun setContentColor(color: Int) {
        if (contentColor != color) {
            contentColor = color
            notifyDataSetChanged()
        }
    }

    fun setPlayingState(playing: Boolean) {
        if (isPlaying != playing) {
            isPlaying = playing
            notifyDataSetChanged()
        }
    }

    fun setScrollFocus(adapterPos: Int, active: Boolean) {
        if (scrollFocusAdapterPos != adapterPos || manualFocusActive != active) {
            scrollFocusAdapterPos = adapterPos
            manualFocusActive = active
            notifyDataSetChanged()
        }
    }

    fun setHdrWindowGain(gain: Float) {
        if (abs(hdrWindowGain - gain) > 0.01f) {
            hdrWindowGain = gain
            notifyDataSetChanged()
        }
    }

    fun updateDisplaySettings(newSettings: LyricDisplaySettings, gain: Float) {
        settings = newSettings
        hdrWindowGain = gain
        blurEffects.clear()
        notifyDataSetChanged()
    }

    fun setCompactLandscape(compact: Boolean) {
        if (compactLandscape != compact) {
            compactLandscape = compact
            notifyDataSetChanged()
        }
    }

    override fun getCount(): Int = items.size + (if (activeInterlude != null) 1 else 0)
    override fun getViewTypeCount(): Int = 2
    override fun getItemViewType(position: Int): Int = if (isInterludePosition(position)) VIEW_TYPE_INTERLUDE else VIEW_TYPE_LINE

    override fun getItem(position: Int): Any {
        return getInterludeAt(position) ?: getLineAtAdapterPos(position) ?: ""
    }

    override fun getItemId(position: Int): Long {
        val gap = getInterludeAt(position)
        if (gap != null) return -100000L - gap.nextLineIndex
        val lineIdx = lineIndexForAdapterPos(position) ?: position
        return lineIdx.toLong()
    }

    private fun resolveDuetAlign(agent: String?): Int = when {
        agent.equals("v2", ignoreCase = true) -> 2
        agent.equals("v1", ignoreCase = true) -> 0
        else -> settings.lyricAlign.coerceIn(0, 2)
    }

    private fun gravityForAlign(align: Int): Int = when (align) {
        2 -> Gravity.END
        1 -> Gravity.CENTER_HORIZONTAL
        else -> Gravity.START
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        if (getItemViewType(position) == VIEW_TYPE_INTERLUDE) {
            val dotsView = (convertView as? InterludeDotsView) ?: InterludeDotsView(activity).apply {
                tag = this
            }
            val padH = if (compactLandscape) dp(4) else dp(32)
            dotsView.setPadding(padH, dp(6), padH, dp(10))
            val gap = activeInterlude
            if (gap != null) {
                val interludeAlign = resolveDuetAlign(items.getOrNull(gap.nextLineIndex)?.agent)
                dotsView.bind(gap, currentPosMs, contentColor, interludeAlign)
                dotsView.onSeekGap = { targetMs ->
                    if (settings.clickSeek) {
                        clearManualScrollLock()
                        PlaybackStateStore.seekAndPlay((targetMs + lyricOffsetMs()).coerceAtLeast(0L))
                    }
                }
            }
            return dotsView
        }

        val lineIdx = lineIndexForAdapterPos(position) ?: 0
        val holder: LyricRowHolder
        val root: LyricTouchRippleLayout
        if (convertView is LyricTouchRippleLayout && convertView.tag is LyricRowHolder) {
            root = convertView
            holder = root.tag as LyricRowHolder
        } else {
            root = LyricTouchRippleLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
            }
            val romaTopTv = TextView(activity).apply {
                includeFontPadding = true
                letterSpacing = 0f
                setPadding(0, 0, 0, dp(3))
                setLineSpacing(0f, 1.0f)
            }
            val romaTopWordView = LyricWordLineView(activity).apply {
                setPadding(0, 0, 0, dp(3))
            }
            val mainTv = TextView(activity).apply {
                includeFontPadding = true
                letterSpacing = 0f
                setLineSpacing(0f, 1.0f)
            }
            val wordView = LyricWordLineView(activity)
            val romaBottomTv = TextView(activity).apply {
                includeFontPadding = true
                letterSpacing = 0f
                setPadding(0, dp(3), 0, 0)
                setLineSpacing(0f, 1.0f)
            }
            val romaBottomWordView = LyricWordLineView(activity).apply {
                setPadding(0, dp(3), 0, 0)
            }
            val transTv = TextView(activity).apply {
                includeFontPadding = true
                letterSpacing = 0f
                setPadding(0, dp(6), 0, 0)
                setLineSpacing(0f, 1.0f)
            }
            val bgWordView = LyricWordLineView(activity).apply {
                setPadding(0, dp(6), 0, 0)
            }
            val bgStaticTv = TextView(activity).apply {
                includeFontPadding = true
                letterSpacing = 0f
                setPadding(0, dp(6), 0, 0)
                setLineSpacing(0f, 1.0f)
            }
            val bgTransTv = TextView(activity).apply {
                includeFontPadding = true
                letterSpacing = 0f
                setPadding(0, dp(3), 0, 0)
                setLineSpacing(0f, 1.0f)
            }

            val matchWrap = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            root.addView(romaTopTv, LinearLayout.LayoutParams(matchWrap))
            root.addView(romaTopWordView, LinearLayout.LayoutParams(matchWrap))
            root.addView(mainTv, LinearLayout.LayoutParams(matchWrap))
            root.addView(wordView, LinearLayout.LayoutParams(matchWrap))
            root.addView(romaBottomTv, LinearLayout.LayoutParams(matchWrap))
            root.addView(romaBottomWordView, LinearLayout.LayoutParams(matchWrap))
            root.addView(transTv, LinearLayout.LayoutParams(matchWrap))
            root.addView(bgWordView, LinearLayout.LayoutParams(matchWrap))
            root.addView(bgStaticTv, LinearLayout.LayoutParams(matchWrap))
            root.addView(bgTransTv, LinearLayout.LayoutParams(matchWrap))

            holder = LyricRowHolder(
                romaTop = romaTopTv,
                romaTopWordView = romaTopWordView,
                main = mainTv,
                wordView = wordView,
                romaBottom = romaBottomTv,
                romaBottomWordView = romaBottomWordView,
                trans = transTv,
                bgWordView = bgWordView,
                bgStatic = bgStaticTv,
                bgTrans = bgTransTv,
                boundLineIndex = -1
            )
            root.tag = holder
            root.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
                val h = v.tag as? LyricRowHolder ?: return@addOnLayoutChangeListener
                v.pivotX = when (h.pivotMode) {
                    2 -> (r - l).toFloat()
                    1 -> (r - l) * 0.5f
                    else -> 0f
                }
                v.pivotY = (b - t) * 0.5f
            }
        }

        val sameLineRebind = holder.boundLineIndex == lineIdx
        holder.boundLineIndex = lineIdx

        val line = items[lineIdx]
        val endMs = timeline.endTimes.getOrElse(lineIdx) { line.timeMs + 4000L }
        val isActive = lineIdx in activeLineIndices
        val focusLineIdx = if (manualFocusActive && scrollFocusAdapterPos >= 0) {
            lineIndexForAdapterPos(scrollFocusAdapterPos)
        } else {
            null
        }
        val onFocus = isActive || lineIdx == focusLineIdx
        val anchor = anchorAdapterPos()
        val dist = when {
            focusLineIdx != null -> abs(lineIdx - focusLineIdx)
            isActive -> 0
            activeLineIndices.isNotEmpty() -> activeLineIndices.minOf { abs(lineIdx - it) }
            anchor >= 0 -> abs(position - anchor)
            else -> 1
        }

        val effectiveAlign = resolveDuetAlign(line.agent)
        val gravityMode = gravityForAlign(effectiveAlign)
        root.gravity = gravityMode
        holder.romaTop.gravity = gravityMode
        holder.main.gravity = gravityMode
        holder.romaBottom.gravity = gravityMode
        holder.trans.gravity = gravityMode
        holder.bgStatic.gravity = gravityMode
        holder.bgTrans.gravity = gravityMode
        root.touchFeedbackEnabled = settings.touchFeedback
        root.setRippleColor(contentColor)

        val padH = if (compactLandscape) dp(4) else dp(32)
        val padTop = if (compactLandscape) dp(10) else dp(12)
        val padBot = if (compactLandscape) dp(14) else dp(18)
        root.setPadding(padH, padTop, padH, padBot)

        val primarySp = (settings.primarySizeSp * settings.fontScalePercent / 100f).coerceIn(10f, 90f)
        val secondarySp = (settings.secondarySizeSp * settings.secondaryScalePercent / 100f).coerceIn(8f, 54f)
        val primaryTf = assets.getSystemTypefaceForWeight(settings.fontWeight)
        val secondaryTf = assets.getSystemTypefaceForWeight(
            if (settings.fontWeight >= 700) 600 else settings.fontWeight
        )

        // Primary lyric text / karaoke word sweep (hide cleanly for accompaniment-only x-bg lines)
        if (line.text.isBlank() && !line.backgroundText.isNullOrBlank()) {
            holder.main.visibility = View.GONE
            holder.wordView.visibility = View.GONE
        } else if (isSyncedLyrics) {
            holder.main.visibility = View.GONE
            holder.wordView.visibility = View.VISIBLE
            holder.wordView.onWordClick = { wordBeginMs ->
                if (settings.clickSeek && settings.wordSeek) {
                    clearManualScrollLock()
                    PlaybackStateStore.seekAndPlay((wordBeginMs + lyricOffsetMs()).coerceAtLeast(0L))
                }
            }
            holder.wordView.bind(
                text = line.text,
                words = line.words,
                startMs = line.timeMs,
                endMs = endMs,
                active = isActive,
                synced = true,
                timeMs = currentPosMs,
                sizeSp = primarySp,
                color = contentColor,
                typeface = primaryTf,
                align = effectiveAlign,
                wordLift = settings.wordLift,
                sustainMotionEnabled = settings.sustainMotion,
                sustainThreshold = settings.sustainThresholdMs,
                rainbow = settings.rainbow,
                hdrHighlight = settings.hdr,
                windowHdrGain = hdrWindowGain,
                windowHdrRatio = settings.hdrBrightnessPercent / 100f,
                wordSeek = settings.clickSeek && settings.wordSeek
            )
        } else {
            holder.wordView.visibility = View.GONE
            holder.main.visibility = View.VISIBLE
            holder.main.text = line.text
            holder.main.typeface = primaryTf
            holder.main.setTextSize(TypedValue.COMPLEX_UNIT_SP, primarySp)
            holder.main.setTextColor(contentColor)
        }

        // Roma / Pronunciation (above or below primary; word-by-word karaoke whenever word-timed)
        val romaText = line.pronunciation?.takeIf { settings.showRoma && it.isNotBlank() }
        val romaSizeSp = (secondarySp * 0.90f).coerceIn(8f, 44f)
        val hasTimedRoma = romaText != null && isSyncedLyrics && line.pronunciationWords.isNotEmpty()
        val romaColor = HalcyonPalette.withAlpha(contentColor, if (isActive) 0.78f else 0.62f)

        fun bindRomaWordView(view: LyricWordLineView) {
            val romaWords = line.pronunciationWords
            val romaStart = romaWords.first().beginMs
            val romaEnd = romaWords.maxOfOrNull { it.endMs } ?: endMs
            view.visibility = View.VISIBLE
            view.onWordClick = { wordBeginMs ->
                if (settings.clickSeek && settings.wordSeek) {
                    clearManualScrollLock()
                    PlaybackStateStore.seekAndPlay((wordBeginMs + lyricOffsetMs()).coerceAtLeast(0L))
                }
            }
            view.bind(
                text = romaText!!,
                words = romaWords,
                startMs = romaStart,
                endMs = romaEnd,
                active = isActive,
                synced = true,
                timeMs = currentPosMs,
                sizeSp = romaSizeSp,
                color = HalcyonPalette.withAlpha(contentColor, 0.85f),
                typeface = secondaryTf,
                align = effectiveAlign,
                wordLift = settings.wordLift,
                sustainMotionEnabled = settings.sustainMotion,
                sustainThreshold = settings.sustainThresholdMs,
                rainbow = settings.rainbow,
                hdrHighlight = settings.hdr,
                windowHdrGain = hdrWindowGain,
                windowHdrRatio = settings.hdrBrightnessPercent / 100f,
                wordSeek = settings.clickSeek && settings.wordSeek
            )
        }

        if (romaText != null && !settings.pronunciationBelow) {
            if (hasTimedRoma) {
                holder.romaTop.visibility = View.GONE
                bindRomaWordView(holder.romaTopWordView)
            } else {
                holder.romaTopWordView.visibility = View.GONE
                holder.romaTop.visibility = View.VISIBLE
                holder.romaTop.text = romaText
                holder.romaTop.typeface = secondaryTf
                holder.romaTop.setTextSize(TypedValue.COMPLEX_UNIT_SP, romaSizeSp)
                holder.romaTop.setTextColor(romaColor)
            }
        } else {
            holder.romaTop.visibility = View.GONE
            holder.romaTopWordView.visibility = View.GONE
        }

        if (romaText != null && settings.pronunciationBelow) {
            if (hasTimedRoma) {
                holder.romaBottom.visibility = View.GONE
                bindRomaWordView(holder.romaBottomWordView)
            } else {
                holder.romaBottomWordView.visibility = View.GONE
                holder.romaBottom.visibility = View.VISIBLE
                holder.romaBottom.text = romaText
                holder.romaBottom.typeface = secondaryTf
                holder.romaBottom.setTextSize(TypedValue.COMPLEX_UNIT_SP, romaSizeSp)
                holder.romaBottom.setTextColor(romaColor)
            }
        } else {
            holder.romaBottom.visibility = View.GONE
            holder.romaBottomWordView.visibility = View.GONE
        }

        // Translation
        if (settings.showTranslation && !line.translation.isNullOrBlank()) {
            holder.trans.visibility = View.VISIBLE
            holder.trans.text = line.translation
            holder.trans.typeface = secondaryTf
            holder.trans.setTextSize(TypedValue.COMPLEX_UNIT_SP, secondarySp)
            holder.trans.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.85f))
        } else {
            holder.trans.visibility = View.GONE
        }

        // Backing vocals (`x-bg`)
        val bgText = line.backgroundText?.takeIf { settings.showBackingVocals && it.isNotBlank() }
        if (bgText != null && isSyncedLyrics && line.backgroundWords.isNotEmpty()) {
            holder.bgStatic.visibility = View.GONE
            holder.bgWordView.visibility = View.VISIBLE
            val bgStart = line.backgroundStartMs.takeIf { it >= 0L } ?: line.backgroundWords.first().beginMs
            val bgEnd = line.backgroundEndMs.takeIf { it > bgStart }
                ?: line.backgroundWords.maxOfOrNull { it.endMs }
                ?: endMs
            holder.bgWordView.bind(
                text = bgText,
                words = line.backgroundWords,
                startMs = bgStart,
                endMs = bgEnd,
                active = isActive,
                synced = true,
                timeMs = currentPosMs,
                sizeSp = (secondarySp * 0.95f).coerceIn(9f, 48f),
                color = HalcyonPalette.withAlpha(contentColor, 0.82f),
                typeface = secondaryTf,
                align = effectiveAlign,
                wordLift = settings.wordLift,
                sustainMotionEnabled = settings.sustainMotion,
                sustainThreshold = settings.sustainThresholdMs,
                rainbow = settings.rainbow,
                hdrHighlight = settings.hdr,
                windowHdrGain = hdrWindowGain,
                windowHdrRatio = settings.hdrBrightnessPercent / 100f,
                wordSeek = false
            )
        } else if (bgText != null) {
            holder.bgWordView.visibility = View.GONE
            holder.bgStatic.visibility = View.VISIBLE
            holder.bgStatic.text = bgText
            holder.bgStatic.typeface = secondaryTf
            holder.bgStatic.setTextSize(TypedValue.COMPLEX_UNIT_SP, (secondarySp * 0.95f).coerceIn(9f, 48f))
            holder.bgStatic.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.72f))
        } else {
            holder.bgWordView.visibility = View.GONE
            holder.bgStatic.visibility = View.GONE
        }

        val bgTransText = line.backgroundTranslation?.takeIf {
            settings.showBackingVocals && settings.showTranslation && it.isNotBlank()
        }
        if (bgTransText != null) {
            holder.bgTrans.visibility = View.VISIBLE
            holder.bgTrans.text = bgTransText
            holder.bgTrans.typeface = secondaryTf
            holder.bgTrans.setTextSize(TypedValue.COMPLEX_UNIT_SP, (secondarySp * 0.88f).coerceIn(8f, 42f))
            holder.bgTrans.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.68f))
        } else {
            holder.bgTrans.visibility = View.GONE
        }

        // Pivot based on duet alignment (Start=0, Center=0.5, End=1.0)
        holder.pivotMode = effectiveAlign
        if (root.width > 0) {
            root.pivotX = when (effectiveAlign) {
                2 -> root.width.toFloat()
                1 -> root.width * 0.5f
                else -> 0f
            }
            root.pivotY = root.height * 0.5f
        }

        // Focus scale & alpha matching `AppleMusicLyricLine.kt`
        val inactiveScale = if (settings.sustainMotion) 0.98f else 0.91f
        val targetScale = if (isActive) 1.0f else inactiveScale
        val targetAlpha = when {
            isActive || (!isPlaying && !settings.pauseCurrentOnly) -> 1.0f
            else -> (0.24f - dist.coerceAtMost(4) * 0.025f).coerceAtLeast(0.13f)
        }

        if (sameLineRebind && (holder.lastTargetScale != targetScale || holder.lastTargetAlpha != targetAlpha)) {
            holder.lastTargetScale = targetScale
            holder.lastTargetAlpha = targetAlpha
            root.animate().cancel()
            val scaleDur = if (settings.sustainMotion) 450L else 140L
            val scaleInterp = if (settings.sustainMotion) {
                LyricMotionCurves.referenceLyricEasing
            } else {
                LyricMotionCurves.fastOutSlowInEasing
            }
            root.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .alpha(targetAlpha)
                .setDuration(scaleDur)
                .setInterpolator(scaleInterp)
                .start()
        } else if (!sameLineRebind) {
            holder.lastTargetScale = targetScale
            holder.lastTargetAlpha = targetAlpha
            root.animate().cancel()
            root.scaleX = targetScale
            root.scaleY = targetScale
            root.alpha = targetAlpha
        }

        // Exact `lyricon-source` progressive non-current DECAL blur (unblurred on pause)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val shouldBlur = !onFocus && !isActive &&
                isPlaying &&
                settings.nonCurrentBlurPercent > 0 &&
                dist >= 2
            val blurPx = if (shouldBlur) {
                val radius = (2 + dist.coerceAtMost(4)) * (settings.nonCurrentBlurPercent / 100f) * density
                if (radius > 0.5f) radius else 0f
            } else {
                0f
            }
            if (blurPx != holder.lastBlurPx) {
                val effect = if (blurPx > 0f) {
                    blurEffects.getOrPut(blurPx) {
                        RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.DECAL)
                    }
                } else {
                    null
                }
                root.setRenderEffect(effect)
                holder.lastBlurPx = blurPx
            }
        }

        return root
    }
}

internal class LyricRowHolder(
    val romaTop: TextView,
    val romaTopWordView: LyricWordLineView,
    val main: TextView,
    val wordView: LyricWordLineView,
    val romaBottom: TextView,
    val romaBottomWordView: LyricWordLineView,
    val trans: TextView,
    val bgWordView: LyricWordLineView,
    val bgStatic: TextView,
    val bgTrans: TextView,
    var boundLineIndex: Int,
    var pivotMode: Int = 0,
    var lastTargetScale: Float = -1f,
    var lastTargetAlpha: Float = -1f,
    var lastBlurPx: Float = -1f
)
