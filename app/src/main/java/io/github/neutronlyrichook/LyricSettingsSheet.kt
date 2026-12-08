package io.github.neutronlyrichook

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Pure Android View bottom-sheet replicating `lyricon-source`'s `ImmersiveLyricsSettings.kt`
 * (`main`, `style`, and `background` pages, excluding custom `.ttf` font pickers).
 */
class LyricSettingsSheet(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    initialSettings: LyricDisplaySettings,
    initialOffsetMs: Int,
    private val offsetEnabled: Boolean,
    private val accentColor: Int,
    private val bottomInsetPx: Int,
    private val isLandscape: Boolean,
    private val onSettingsChanged: (LyricDisplaySettings) -> Unit,
    private val onOffsetChanged: (Int) -> Unit,
    private val onResetDefaults: () -> LyricDisplaySettings,
    private val onSwitchToOriginalNeutron: () -> Unit,
    private val onExitLyrics: () -> Unit,
    private val onDismissRequest: () -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private var settings: LyricDisplaySettings = initialSettings
    private var offsetMs: Int = initialOffsetMs.coerceIn(-5000, 5000)
    private var currentPage: String = PAGE_MAIN

    val view: FrameLayout
    private val sheetContainer: LinearLayout
    private val backButton: TextView
    private val pageTitleView: TextView
    private val scrollView: ScrollView
    private val contentColumn: LinearLayout

    init {
        view = FrameLayout(activity).apply {
            setBackgroundColor(0x88000000.toInt())
            isClickable = true
            setOnClickListener { onDismissRequest() }
        }

        val screenH = activity.resources.displayMetrics.heightPixels
        val maxSheetH = (screenH * 0.78f).roundToInt().coerceAtLeast(dp(360))

        sheetContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), bottomInsetPx + dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    dpF(24f), dpF(24f),
                    dpF(24f), dpF(24f),
                    0f, 0f,
                    0f, 0f
                )
                setColor(0xF41A1D24.toInt())
            }
            isClickable = true
        }

        // Top drag handle pill
        val handle = View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(2f)
                setColor(0x45FFFFFF)
            }
        }
        sheetContainer.addView(
            handle,
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(8)
            }
        )

        backButton = TextView(activity).apply {
            text = "‹ 返回歌词显示"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFF66A6FF.toInt())
            setPadding(dp(8), dp(6), dp(12), dp(6))
            visibility = View.GONE
            setOnClickListener {
                switchPage(PAGE_MAIN)
            }
        }
        sheetContainer.addView(
            backButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        pageTitleView = TextView(activity).apply {
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(12))
        }
        sheetContainer.addView(pageTitleView)

        contentColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }

        scrollView = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(
                contentColumn,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        sheetContainer.addView(
            scrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val sheetLp = FrameLayout.LayoutParams(
            if (isLandscape) dp(480) else ViewGroup.LayoutParams.MATCH_PARENT,
            maxSheetH,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        view.addView(sheetContainer, sheetLp)

        renderPage(resetScroll = true)
    }

    fun handleBack(): Boolean {
        if (currentPage != PAGE_MAIN) {
            switchPage(PAGE_MAIN)
            return true
        }
        return false
    }

    private fun switchPage(page: String) {
        if (currentPage == page) return
        currentPage = page
        renderPage(resetScroll = true)
    }

    private fun updateSettings(preserveScroll: Boolean = false, transform: (LyricDisplaySettings) -> LyricDisplaySettings) {
        val next = transform(settings)
        if (next == settings) return
        settings = next
        onSettingsChanged(next)
        if (preserveScroll) {
            val savedY = scrollView.scrollY
            renderPage(resetScroll = false)
            scrollView.post { scrollView.scrollTo(0, savedY) }
        }
    }

    private fun renderPage(resetScroll: Boolean) {
        contentColumn.removeAllViews()
        backButton.visibility = if (currentPage == PAGE_MAIN) View.GONE else View.VISIBLE
        pageTitleView.text = when (currentPage) {
            PAGE_STYLE -> "歌词样式"
            PAGE_BACKGROUND -> "歌词背景"
            else -> "歌词显示"
        }

        when (currentPage) {
            PAGE_MAIN -> buildMainPage()
            PAGE_STYLE -> buildStylePage()
            PAGE_BACKGROUND -> buildBackgroundPage()
        }

        if (resetScroll) {
            scrollView.post { scrollView.scrollTo(0, 0) }
        }
    }

    private fun buildMainPage() {
        val card1 = createCard()
        addToggle(card1, "显示罗马音 / 注音", settings.showRoma) { checked ->
            updateSettings(preserveScroll = true) { it.copy(showRoma = checked) }
        }
        if (settings.showRoma) {
            addToggle(card1, "注音显示在原文下方", settings.pronunciationBelow) { checked ->
                updateSettings { it.copy(pronunciationBelow = checked) }
            }
        }
        addToggle(card1, "显示翻译", settings.showTranslation) { checked ->
            updateSettings { it.copy(showTranslation = checked) }
        }
        addToggle(card1, "逐字上浮", settings.wordLift) { checked ->
            updateSettings { it.copy(wordLift = checked) }
        }
        addToggle(card1, "屏幕常亮", settings.keepScreenOn) { checked ->
            updateSettings { it.copy(keepScreenOn = checked) }
        }
        addToggle(card1, "全屏显示（隐藏状态栏）", settings.fullscreen) { checked ->
            updateSettings { it.copy(fullscreen = checked) }
        }
        addToggle(card1, "彩虹歌词", settings.rainbow) { checked ->
            updateSettings { it.copy(rainbow = checked) }
        }
        addToggle(card1, "HDR 歌词高亮", settings.hdr) { checked ->
            updateSettings { it.copy(hdr = checked) }
        }
        addToggle(card1, "延音动效", settings.sustainMotion) { checked ->
            updateSettings { it.copy(sustainMotion = checked) }
        }
        addToggle(card1, "透视效果", settings.perspective) { checked ->
            updateSettings { it.copy(perspective = checked) }
        }
        addArrow(card1, "歌词样式") { switchPage(PAGE_STYLE) }
        addArrow(card1, "歌词背景", showDivider = false) { switchPage(PAGE_BACKGROUND) }
        addCard(card1)

        val card2 = createCard()
        addSlider(
            parent = card2,
            title = "延音触发时长（毫秒）",
            value = settings.sustainThresholdMs,
            min = 300,
            max = 3000,
            step = 50
        ) { v ->
            updateSettings { it.copy(sustainThresholdMs = v) }
        }
        addToggle(card2, "显示背景人声", settings.showBackingVocals) { checked ->
            updateSettings { it.copy(showBackingVocals = checked) }
        }
        addToggle(card2, "暂停时仅高亮当前歌词", settings.pauseCurrentOnly) { checked ->
            updateSettings { it.copy(pauseCurrentOnly = checked) }
        }
        addToggle(card2, "点击歌词跳转并播放", settings.clickSeek) { checked ->
            updateSettings(preserveScroll = true) { it.copy(clickSeek = checked) }
        }
        if (settings.clickSeek) {
            addToggle(card2, "逐字精确跳转", settings.wordSeek) { checked ->
                updateSettings { it.copy(wordSeek = checked) }
            }
        }
        addToggle(card2, "歌词触摸反馈", settings.touchFeedback) { checked ->
            updateSettings { it.copy(touchFeedback = checked) }
        }
        addSlider(
            parent = card2,
            title = "歌词偏移（毫秒）",
            value = offsetMs,
            min = -5000,
            max = 5000,
            step = 50,
            enabled = offsetEnabled,
            summary = if (offsetEnabled) "按歌曲独立保存。" else "请先播放有歌词的歌曲。",
            showDivider = false
        ) { v ->
            offsetMs = v
            onOffsetChanged(v)
        }
        addCard(card2)

        val card3 = createCard()
        addActionRow(card3, "切换至 Neutron 原版歌词", 0xF0FFFFFF.toInt()) {
            onSwitchToOriginalNeutron()
        }
        addActionRow(card3, "退出歌词返回播放器", 0xF0FFFFFF.toInt()) {
            onExitLyrics()
        }
        addActionRow(card3, "恢复默认设置", 0xFFFF6B6B.toInt(), showDivider = false) {
            settings = onResetDefaults()
            offsetMs = 0
            onOffsetChanged(0)
            renderPage(resetScroll = false)
        }
        addCard(card3)
    }

    private fun buildStylePage() {
        val card = createCard()
        addSlider(
            parent = card,
            title = "竖屏当前歌词位置（%）",
            value = settings.portraitLyricPosition,
            min = 5,
            max = 60,
            summary = "以歌词区顶部为起点，数值越小，当前歌词越靠上。"
        ) { v ->
            updateSettings { it.copy(portraitLyricPosition = v) }
        }
        addSlider(card, "横屏当前歌词位置（%）", settings.landscapeLyricPosition, 5, 60) { v ->
            updateSettings { it.copy(landscapeLyricPosition = v) }
        }
        addSlider(
            parent = card,
            title = "封面行位置",
            value = settings.headerTopDp,
            min = 0,
            max = 160,
            summary = "数值越大，封面行越靠下，留给歌词的空间越少。"
        ) { v ->
            updateSettings { it.copy(headerTopDp = v) }
        }
        addSlider(card, "歌名字号", settings.titleSizeSp, 12, 36) { v ->
            updateSettings { it.copy(titleSizeSp = v) }
        }
        addSlider(card, "专辑字号", settings.albumSizeSp, 10, 28) { v ->
            updateSettings { it.copy(albumSizeSp = v) }
        }
        addSlider(card, "歌手字号", settings.artistSizeSp, 10, 28) { v ->
            updateSettings { it.copy(artistSizeSp = v) }
        }
        addSegmentedChoice(
            parent = card,
            title = "歌词对齐",
            options = listOf("左对齐", "居中", "右对齐"),
            selectedIndex = settings.lyricAlign.coerceIn(0, 2)
        ) { idx ->
            updateSettings { it.copy(lyricAlign = idx) }
        }
        if (settings.perspective) {
            addSlider(card, "透视角度", settings.perspectiveAngle, 0, 45) { v ->
                updateSettings { it.copy(perspectiveAngle = v) }
            }
        }
        addSlider(card, "非当前行模糊（%）", settings.nonCurrentBlurPercent, 0, 100) { v ->
            updateSettings { it.copy(nonCurrentBlurPercent = v) }
        }
        addSlider(card, "歌词缩放（%）", settings.fontScalePercent, 50, 150) { v ->
            updateSettings { it.copy(fontScalePercent = v) }
        }
        addSlider(card, "歌词字号", settings.primarySizeSp, 16, 60) { v ->
            updateSettings { it.copy(primarySizeSp = v) }
        }
        addSlider(card, "副行缩放（%）", settings.secondaryScalePercent, 50, 150) { v ->
            updateSettings { it.copy(secondaryScalePercent = v) }
        }
        addSlider(card, "副行字号", settings.secondarySizeSp, 10, 36) { v ->
            updateSettings { it.copy(secondarySizeSp = v) }
        }
        addSlider(
            parent = card,
            title = "字重",
            value = settings.fontWeight,
            min = 100,
            max = 900,
            step = 100,
            showDivider = settings.hdr
        ) { v ->
            updateSettings { it.copy(fontWeight = v) }
        }
        if (settings.hdr) {
            addSlider(
                parent = card,
                title = "HDR 高亮亮度（%）",
                value = settings.hdrBrightnessPercent,
                min = 150,
                max = 250,
                showDivider = false
            ) { v ->
                updateSettings { it.copy(hdrBrightnessPercent = v) }
            }
        }
        addCard(card)
    }

    private fun buildBackgroundPage() {
        val card = createCard()
        val mode = settings.backgroundMode.coerceIn(0, 3)
        addVerticalChoiceList(
            parent = card,
            title = "背景样式",
            options = listOf("Apple Music 封面流光", "Beautiful Lyrics", "封面模糊", "封面渐变"),
            selectedIndex = mode,
            showDivider = mode == 0 || mode == 1
        ) { idx ->
            updateSettings(preserveScroll = true) { it.copy(backgroundMode = idx) }
        }

        if (mode == 0) {
            addToggle(card, "背景流动", settings.flowEnabled) { checked ->
                updateSettings { it.copy(flowEnabled = checked) }
            }
            addSlider(card, "Apple Music 流光速度", settings.appleFlowSpeed, 5, 60) { v ->
                updateSettings { it.copy(appleFlowSpeed = v) }
            }
            addSlider(
                parent = card,
                title = "Apple Music 流光模糊",
                value = settings.appleFlowBlur,
                min = 30,
                max = 100,
                showDivider = false
            ) { v ->
                updateSettings { it.copy(appleFlowBlur = v) }
            }
        } else if (mode == 1) {
            addSlider(card, "Beautiful Lyrics 速度", settings.beautifulSpeed, 5, 60) { v ->
                updateSettings { it.copy(beautifulSpeed = v) }
            }
            addSlider(card, "Beautiful Lyrics 模糊", settings.beautifulBlur, 0, 80) { v ->
                updateSettings { it.copy(beautifulBlur = v) }
            }
            addSlider(
                parent = card,
                title = "Beautiful Lyrics 亮度",
                value = settings.beautifulBrightness,
                min = 30,
                max = 120,
                showDivider = false
            ) { v ->
                updateSettings { it.copy(beautifulBrightness = v) }
            }
        }
        addCard(card)
    }

    private fun createCard(): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(18f)
                setColor(0xFF24262C.toInt())
            }
        }
    }

    private fun addCard(card: LinearLayout) {
        contentColumn.addView(
            card,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        )
    }

    private fun addDivider(parent: LinearLayout) {
        val divider = View(activity).apply {
            setBackgroundColor(0x18FFFFFF)
        }
        parent.addView(
            divider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
                marginStart = dp(18)
                marginEnd = dp(18)
            }
        )
    }

    private fun addToggle(
        parent: LinearLayout,
        title: String,
        initial: Boolean,
        showDivider: Boolean = true,
        onToggle: (Boolean) -> Unit
    ) {
        var checked = initial
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        val titleTv = TextView(activity).apply {
            text = title
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(0xF2FFFFFF.toInt())
        }

        val trackW = dp(48)
        val trackH = dp(28)
        val thumbSize = dp(22)
        val thumbMargin = dp(3)
        val maxShift = (trackW - thumbSize - thumbMargin * 2).toFloat()

        val trackDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(14f)
            setColor(if (checked) COLOR_ACTIVE_BLUE else COLOR_INACTIVE_TRACK)
        }
        val thumbView = View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            translationX = if (checked) maxShift else 0f
        }
        val switchBox = FrameLayout(activity).apply {
            background = trackDrawable
            addView(
                thumbView,
                FrameLayout.LayoutParams(thumbSize, thumbSize, Gravity.START or Gravity.CENTER_VERTICAL).apply {
                    marginStart = thumbMargin
                }
            )
        }

        row.addView(
            titleTv,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        )
        row.addView(switchBox, LinearLayout.LayoutParams(trackW, trackH))

        row.setOnClickListener {
            checked = !checked
            trackDrawable.setColor(if (checked) COLOR_ACTIVE_BLUE else COLOR_INACTIVE_TRACK)
            thumbView.animate().cancel()
            thumbView.animate()
                .translationX(if (checked) maxShift else 0f)
                .setDuration(150L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            onToggle(checked)
        }

        parent.addView(row)
        if (showDivider) addDivider(parent)
    }

    private fun addArrow(
        parent: LinearLayout,
        title: String,
        summary: String? = null,
        showDivider: Boolean = true,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            setOnClickListener { onClick() }
        }
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleTv = TextView(activity).apply {
            text = title
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(0xF2FFFFFF.toInt())
        }
        col.addView(titleTv)
        if (!summary.isNullOrBlank()) {
            val sumTv = TextView(activity).apply {
                text = summary
                typeface = assets.sfRegular
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(0x88FFFFFF.toInt())
                setPadding(0, dp(2), 0, 0)
            }
            col.addView(sumTv)
        }
        val arrowTv = TextView(activity).apply {
            text = "›"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(0x78FFFFFF.toInt())
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(arrowTv)
        parent.addView(row)
        if (showDivider) addDivider(parent)
    }

    private fun addActionRow(
        parent: LinearLayout,
        title: String,
        textColor: Int,
        showDivider: Boolean = true,
        onClick: () -> Unit
    ) {
        val tv = TextView(activity).apply {
            text = title
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(textColor)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            setOnClickListener { onClick() }
        }
        parent.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (showDivider) addDivider(parent)
    }

    private fun addSlider(
        parent: LinearLayout,
        title: String,
        value: Int,
        min: Int,
        max: Int,
        step: Int = 1,
        enabled: Boolean = true,
        summary: String? = null,
        showDivider: Boolean = true,
        onChange: (Int) -> Unit
    ) {
        val clampedInit = value.coerceIn(min, max)
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(10))
            alpha = if (enabled) 1f else 0.45f
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(activity).apply {
            text = title
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(0xF2FFFFFF.toInt())
        }
        val valueTv = TextView(activity).apply {
            text = clampedInit.toString()
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(HalcyonPalette.withAlpha(accentColor.takeIf { it != 0 } ?: COLOR_ACTIVE_BLUE, 0.95f))
            fontFeatureSettings = "tnum"
        }
        header.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(valueTv)
        col.addView(header)

        if (!summary.isNullOrBlank()) {
            val sumTv = TextView(activity).apply {
                text = summary
                typeface = assets.sfRegular
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(0x88FFFFFF.toInt())
                setPadding(0, dp(3), 0, dp(2))
            }
            col.addView(sumTv)
        }

        val totalSteps = ((max - min) / step).coerceAtLeast(1)
        val seekBar = SeekBar(activity).apply {
            isEnabled = enabled
            this.max = totalSteps
            progress = ((clampedInit - min).toFloat() / step).roundToInt().coerceIn(0, totalSteps)
            progressTintList = ColorStateList.valueOf(COLOR_ACTIVE_BLUE)
            progressBackgroundTintList = ColorStateList.valueOf(0x38FFFFFF)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(4), dp(8), dp(4), dp(4))
            var lastReported = clampedInit
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val mapped = (min + p * step).coerceIn(min, max)
                    valueTv.text = mapped.toString()
                    if (fromUser && mapped != lastReported) {
                        lastReported = mapped
                        onChange(mapped)
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        col.addView(seekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        parent.addView(col)
        if (showDivider) addDivider(parent)
    }

    private fun addSegmentedChoice(
        parent: LinearLayout,
        title: String,
        options: List<String>,
        selectedIndex: Int,
        showDivider: Boolean = true,
        onSelected: (Int) -> Unit
    ) {
        var current = selectedIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0))
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        val titleTv = TextView(activity).apply {
            text = title
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(0xF2FFFFFF.toInt())
            setPadding(0, 0, 0, dp(10))
        }
        col.addView(titleTv)

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pillViews = ArrayList<TextView>(options.size)
        fun refreshPills() {
            for (i in pillViews.indices) {
                val active = i == current
                val tv = pillViews[i]
                tv.setTextColor(if (active) Color.WHITE else 0xAAFFFFFF.toInt())
                tv.typeface = if (active) assets.sfSemibold else assets.sfRegular
                (tv.background as? GradientDrawable)?.setColor(if (active) COLOR_ACTIVE_BLUE else 0x20FFFFFF)
            }
        }
        options.forEachIndexed { idx, label ->
            val pill = TextView(activity).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(10f)
                }
                setOnClickListener {
                    if (current != idx) {
                        current = idx
                        refreshPills()
                        onSelected(idx)
                    }
                }
            }
            pillViews.add(pill)
            row.addView(
                pill,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < options.lastIndex) marginEnd = dp(8)
                }
            )
        }
        refreshPills()
        col.addView(row)
        parent.addView(col)
        if (showDivider) addDivider(parent)
    }

    private fun addVerticalChoiceList(
        parent: LinearLayout,
        title: String,
        options: List<String>,
        selectedIndex: Int,
        showDivider: Boolean = true,
        onSelected: (Int) -> Unit
    ) {
        var current = selectedIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0))
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(10))
        }
        val titleTv = TextView(activity).apply {
            text = title
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(0xF2FFFFFF.toInt())
            setPadding(0, 0, 0, dp(8))
        }
        col.addView(titleTv)

        val rows = ArrayList<Pair<LinearLayout, TextView>>(options.size)
        fun refresh() {
            for (i in rows.indices) {
                val active = i == current
                val (box, check) = rows[i]
                (box.background as? GradientDrawable)?.setColor(if (active) 0x33267FF3 else 0x12FFFFFF)
                check.text = if (active) "●" else "○"
                check.setTextColor(if (active) COLOR_ACTIVE_BLUE else 0x66FFFFFF)
            }
        }

        options.forEachIndexed { idx, label ->
            val itemBox = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(12f)
                }
                setOnClickListener {
                    if (current != idx) {
                        current = idx
                        refresh()
                        onSelected(idx)
                    }
                }
            }
            val labelTv = TextView(activity).apply {
                text = label
                typeface = assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTextColor(0xF0FFFFFF.toInt())
            }
            val radioTv = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            }
            itemBox.addView(labelTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            itemBox.addView(radioTv)
            rows.add(itemBox to radioTv)
            col.addView(
                itemBox,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx < options.lastIndex) bottomMargin = dp(8)
                }
            )
        }
        refresh()
        parent.addView(col)
        if (showDivider) addDivider(parent)
    }

    companion object {
        private const val PAGE_MAIN = "main"
        private const val PAGE_STYLE = "style"
        private const val PAGE_BACKGROUND = "background"
        private const val COLOR_ACTIVE_BLUE = 0xFF267FF3.toInt()
        private const val COLOR_INACTIVE_TRACK = 0xFF515151.toInt()
    }
}
