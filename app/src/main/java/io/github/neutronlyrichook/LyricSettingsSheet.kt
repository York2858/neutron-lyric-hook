package io.github.neutronlyrichook

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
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
    private val onDismissRequest: () -> Unit,
    initialPage: String = PAGE_MAIN,
    private val onTriggerAiTranslate: () -> Unit = {}
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private var settings: LyricDisplaySettings = initialSettings
    private var offsetMs: Int = initialOffsetMs.coerceIn(-5000, 5000)
    private var currentPage: String = initialPage
    private val aiConfigStore = AiTranslationConfigStore(activity)
    private var aiConfig: AiTranslationConfig = aiConfigStore.load()
    private val aiIoExecutor = Executors.newSingleThreadExecutor()
    private var modalOverlay: FrameLayout? = null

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
        if (modalOverlay != null) {
            dismissModal()
            return true
        }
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
            PAGE_AI_TRANSLATE -> "AI 翻译"
            else -> "歌词显示"
        }

        when (currentPage) {
            PAGE_MAIN -> buildMainPage()
            PAGE_STYLE -> buildStylePage()
            PAGE_BACKGROUND -> buildBackgroundPage()
            PAGE_AI_TRANSLATE -> buildAiTranslatePage()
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
        addToggle(card1, "动态视频封面", settings.videoCover) { checked ->
            updateSettings { it.copy(videoCover = checked) }
        }
        addToggle(card1, "延音动效", settings.sustainMotion) { checked ->
            updateSettings { it.copy(sustainMotion = checked) }
        }
        addToggle(card1, "透视效果", settings.perspective) { checked ->
            updateSettings { it.copy(perspective = checked) }
        }
        addArrow(card1, "歌词样式") { switchPage(PAGE_STYLE) }
        addArrow(card1, "歌词背景") { switchPage(PAGE_BACKGROUND) }
        addArrow(card1, "AI 翻译", showDivider = false) { switchPage(PAGE_AI_TRANSLATE) }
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
        val analysis = addActionRow(card3, "分析全部 BPM", 0xF0FFFFFF.toInt()) {
            showAnalysisActions(gain = false)
        }
        val gainRow = addActionRow(card3, "全库增益计算", 0xF0FFFFFF.toInt()) {
            showAnalysisActions(gain = true)
        }
        BpmAnalysis.observe(analysis) { message ->
            val isGain = BpmAnalysis.isGain
            analysis.text = if (message.isEmpty() || isGain) "分析全部 BPM" else "分析全部 BPM\n$message"
            gainRow.text = if (message.isEmpty() || !isGain) "全库增益计算" else "全库增益计算\n$message"
        }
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
    ): TextView {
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
        return tv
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

    private fun updateAiConfig(refreshPage: Boolean = true, transform: (AiTranslationConfig) -> AiTranslationConfig) {
        val next = transform(aiConfig)
        if (next == aiConfig) return
        aiConfig = next
        aiConfigStore.save(next)
        if (refreshPage) {
            val savedY = scrollView.scrollY
            renderPage(resetScroll = false)
            scrollView.post { scrollView.scrollTo(0, savedY) }
        }
    }

    private fun maskApiKey(key: String): String {
        val t = key.trim()
        if (t.isEmpty()) return "未配置"
        if (t.length <= 8) return "****"
        return "${t.take(5)}****${t.takeLast(4)}"
    }

    private fun buildAiTranslatePage() {
        val card1 = createCard()
        addArrow(
            parent = card1,
            title = "Base URL",
            summary = aiConfig.baseUrl.ifBlank { LyricAiTranslator.DEFAULT_OPENAI_BASE_URL }
        ) {
            showEditModal(
                title = "OpenAI 兼容接口地址",
                initialValue = aiConfig.baseUrl,
                hint = "支持 http:// 或 https://，如 ${LyricAiTranslator.DEFAULT_OPENAI_BASE_URL}",
                defaultResetValue = LyricAiTranslator.DEFAULT_OPENAI_BASE_URL
            ) { v ->
                updateAiConfig { it.copy(baseUrl = v.trim().ifBlank { LyricAiTranslator.DEFAULT_OPENAI_BASE_URL }) }
            }
        }
        addArrow(
            parent = card1,
            title = "API Key",
            summary = maskApiKey(aiConfig.apiKey)
        ) {
            showEditModal(
                title = "API Key",
                initialValue = aiConfig.apiKey,
                hint = "sk-...（本地 HTTP 接口可留空）",
                isSecret = true
            ) { v ->
                updateAiConfig { it.copy(apiKey = v.trim()) }
            }
        }
        addArrow(
            parent = card1,
            title = "模型名称",
            summary = aiConfig.model.ifBlank { "未填写" }
        ) {
            showEditModal(
                title = "模型名称",
                initialValue = aiConfig.model,
                hint = "例如 gpt-4o-mini / deepseek-chat / gemini-2.5-flash"
            ) { v ->
                updateAiConfig { it.copy(model = v.trim()) }
            }
        }
        addActionRow(
            parent = card1,
            title = "拉取可用模型列表",
            textColor = 0xFF66A6FF.toInt(),
            showDivider = false
        ) {
            if (aiConfig.baseUrl.isBlank()) {
                Toast.makeText(activity, "请先填写 Base URL", Toast.LENGTH_SHORT).show()
                return@addActionRow
            }
            Toast.makeText(activity, "正在获取模型列表...", Toast.LENGTH_SHORT).show()
            val url = aiConfig.baseUrl
            val key = aiConfig.apiKey
            aiIoExecutor.execute {
                val res = LyricAiTranslator.fetchAvailableModels(url, key)
                view.post {
                    res.onSuccess { list ->
                        if (list.isEmpty()) {
                            Toast.makeText(activity, "接口未返回可用模型", Toast.LENGTH_SHORT).show()
                        } else {
                            showChoiceModal("选择模型（${list.size}）", list, aiConfig.model) { picked ->
                                updateAiConfig { it.copy(model = picked) }
                            }
                        }
                    }.onFailure { err ->
                        val msg = LyricAiTranslator.redactSecret(err.message ?: "获取失败", key)
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        addCard(card1)

        val card2 = createCard()
        val langPresets = listOf("简体中文", "繁體中文", "English", "日本語", "한국어", "自定义...")
        addArrow(
            parent = card2,
            title = "目标语言",
            summary = aiConfig.targetLanguage
        ) {
            showChoiceModal("选择目标语言", langPresets, aiConfig.targetLanguage) { picked ->
                if (picked == "自定义...") {
                    showEditModal(
                        title = "自定义目标语言",
                        initialValue = aiConfig.targetLanguage,
                        hint = "简体中文 / English / ja ..."
                    ) { custom ->
                        if (custom.isNotBlank()) {
                            updateAiConfig { it.copy(targetLanguage = custom.trim()) }
                        }
                    }
                } else {
                    updateAiConfig { it.copy(targetLanguage = picked) }
                }
            }
        }
        addArrow(
            parent = card2,
            title = "翻译风格提示词",
            summary = aiConfig.stylePrompt.replace('\n', ' ').take(42)
        ) {
            showEditModal(
                title = "翻译风格提示词（Lyricon 协议风格）",
                initialValue = aiConfig.stylePrompt,
                hint = "留空则使用默认歌词风格",
                multiline = true,
                defaultResetValue = LyricAiTranslator.DEFAULT_STYLE_PROMPT
            ) { v ->
                updateAiConfig {
                    it.copy(stylePrompt = v.ifBlank { LyricAiTranslator.DEFAULT_STYLE_PROMPT })
                }
            }
        }
        addToggle(card2, "自动忽略纯中文歌曲", aiConfig.ignoreChinese) { checked ->
            updateAiConfig(refreshPage = false) { it.copy(ignoreChinese = checked) }
        }
        addToggle(card2, "切歌自动 AI 翻译", aiConfig.autoTranslate) { checked ->
            updateAiConfig(refreshPage = false) { it.copy(autoTranslate = checked) }
        }
        addSlider(
            parent = card2,
            title = "Temperature（×10，默认 7 = 0.7）",
            value = (aiConfig.temperature * 10f).roundToInt(),
            min = 0,
            max = 20,
            step = 1
        ) { v ->
            updateAiConfig(refreshPage = false) { it.copy(temperature = v / 10f) }
        }
        addSlider(
            parent = card2,
            title = "Top P（×10，默认 10 = 1.0）",
            value = (aiConfig.topP * 10f).roundToInt(),
            min = 0,
            max = 10,
            step = 1,
            showDivider = false
        ) { v ->
            updateAiConfig(refreshPage = false) { it.copy(topP = v / 10f) }
        }
        addCard(card2)

        val card3 = createCard()
        addToggle(card3, "Google 翻译兜底（10s 超时/失败时启用）", aiConfig.googleFallback) { checked ->
            updateAiConfig(refreshPage = false) { it.copy(googleFallback = checked) }
        }
        addArrow(
            parent = card3,
            title = "Google 翻译地址",
            summary = aiConfig.googleBaseUrl
        ) {
            showEditModal(
                title = "Google 翻译地址",
                initialValue = aiConfig.googleBaseUrl,
                hint = LyricAiTranslator.DEFAULT_GOOGLE_URL,
                defaultResetValue = LyricAiTranslator.DEFAULT_GOOGLE_URL
            ) { v ->
                updateAiConfig { it.copy(googleBaseUrl = v.trim().ifBlank { LyricAiTranslator.DEFAULT_GOOGLE_URL }) }
            }
        }
        addToggle(card3, "Bing 翻译兜底（国内直连备用）", aiConfig.bingFallback) { checked ->
            updateAiConfig(refreshPage = false) { it.copy(bingFallback = checked) }
        }
        addArrow(
            parent = card3,
            title = "Bing 翻译地址",
            summary = aiConfig.bingBaseUrl,
            showDivider = false
        ) {
            showEditModal(
                title = "Bing 翻译地址",
                initialValue = aiConfig.bingBaseUrl,
                hint = LyricAiTranslator.DEFAULT_BING_URL,
                defaultResetValue = LyricAiTranslator.DEFAULT_BING_URL
            ) { v ->
                updateAiConfig { it.copy(bingBaseUrl = v.trim().ifBlank { LyricAiTranslator.DEFAULT_BING_URL }) }
            }
        }
        addCard(card3)

        val cacheCount = LyricAiTranslator.getCacheCount(activity)
        val card4 = createCard()
        addActionRow(card4, "立即 AI 翻译当前歌曲", 0xF0FFFFFF.toInt()) {
            onTriggerAiTranslate()
        }
        addActionRow(card4, "清空 AI 翻译缓存（当前 $cacheCount 条）", 0xFFFF6B6B.toInt(), showDivider = false) {
            LyricAiTranslator.clearCache(activity)
            Toast.makeText(activity, "已清空 AI 翻译缓存", Toast.LENGTH_SHORT).show()
            renderPage(resetScroll = false)
        }
        addCard(card4)
    }

    private fun dismissModal() {
        val m = modalOverlay ?: return
        modalOverlay = null
        view.removeView(m)
    }

    private fun showEditModal(
        title: String,
        initialValue: String,
        hint: String,
        multiline: Boolean = false,
        isSecret: Boolean = false,
        defaultResetValue: String? = null,
        onConfirm: (String) -> Unit
    ) {
        dismissModal()
        val overlay = FrameLayout(activity).apply {
            setBackgroundColor(0xA6000000.toInt())
            isClickable = true
            setOnClickListener { dismissModal() }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(18f)
                setColor(0xFA1E222A.toInt())
                setStroke(dp(1), 0x24FFFFFF)
            }
        }
        val titleTv = TextView(activity).apply {
            text = title
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(12))
        }
        card.addView(titleTv)

        val editText = EditText(activity).apply {
            setText(initialValue)
            this.hint = hint
            setTextColor(Color.WHITE)
            setHintTextColor(0x66FFFFFF)
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(10f)
                setColor(0x1EFFFFFF)
            }
            if (multiline) {
                isSingleLine = false
                minLines = 4
                maxLines = 8
                gravity = Gravity.TOP or Gravity.START
            } else {
                isSingleLine = true
                inputType = if (isSecret) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
            }
            setSelection(text?.length ?: 0)
        }
        card.addView(editText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        if (defaultResetValue != null) {
            val resetBtn = TextView(activity).apply {
                text = "恢复默认"
                typeface = assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(0x99FFFFFF.toInt())
                setPadding(dp(8), dp(8), dp(12), dp(8))
                setOnClickListener { editText.setText(defaultResetValue) }
            }
            btnRow.addView(resetBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val cancelBtn = TextView(activity).apply {
            text = "取消"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(0xAAFFFFFF.toInt())
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { dismissModal() }
        }
        val saveBtn = TextView(activity).apply {
            text = "保存"
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(Color.WHITE)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(10f)
                setColor(COLOR_ACTIVE_BLUE)
            }
            setOnClickListener {
                val value = editText.text?.toString().orEmpty()
                dismissModal()
                onConfirm(value)
            }
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(saveBtn)
        card.addView(btnRow)

        val modalW = if (isLandscape) dp(420) else ViewGroup.LayoutParams.MATCH_PARENT
        overlay.addView(
            card,
            FrameLayout.LayoutParams(modalW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                leftMargin = dp(24)
                rightMargin = dp(24)
            }
        )
        modalOverlay = overlay
        view.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun showAnalysisActions(gain: Boolean) {
        if (BpmAnalysis.isRunning) {
            showChoiceModal("停止分析？", listOf("停止添加", "取消"),
                message = "当前歌曲会继续在中子曲库中分析，停止后不再写入新文件。") {
                if (it == "停止添加") BpmAnalysis.stopAdding()
            }
            return
        }
        val action = if (gain) "增益计算" else "分析 BPM"
        val detail = if (gain) "按中子设置（${BpmAnalysis.gainLabel()}）重新计算，按专辑写入曲目与专辑的增益、峰值和参考响度，保留 BPM。"
            else "重新分析每首歌的 BPM，覆盖 BPM 标签，保留音量标签。"
        showChoiceModal("写入全库歌曲文件？", listOf(action, "取消"),
            message = "$detail\n\n结果将写入中子曲库和本地歌曲文件。支持 M4A、MP3、FLAC 等格式，建议先备份。") {
            if (it == action) BpmAnalysis.start(activity, null, gain)
        }
    }

    private fun showChoiceModal(
        title: String,
        options: List<String>,
        currentValue: String? = null,
        message: String? = null,
        onSelect: (String) -> Unit
    ) {
        dismissModal()
        val overlay = FrameLayout(activity).apply {
            setBackgroundColor(0xA6000000.toInt())
            isClickable = true
            setOnClickListener { dismissModal() }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(12))
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(18f)
                setColor(0xFA1E222A.toInt())
                setStroke(dp(1), 0x24FFFFFF)
            }
        }
        val titleTv = TextView(activity).apply {
            text = title
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(Color.WHITE)
            setPadding(dp(6), 0, dp(6), dp(10))
        }
        card.addView(titleTv)

        val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        if (message != null) {
            listCol.addView(TextView(activity).apply {
                text = message
                typeface = assets.sfRegular
                textSize = 14f
                setTextColor(0xBBFFFFFF.toInt())
                setLineSpacing(dpF(3f), 1f)
                setPadding(dp(6), 0, dp(6), dp(10))
            })
        }
        for (opt in options) {
            val active = opt.equals(currentValue, ignoreCase = true)
            val row = TextView(activity).apply {
                text = if (active) "✓  $opt" else opt
                typeface = if (active) assets.sfSemibold else assets.sfRegular
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(if (active) 0xFF66A6FF.toInt() else 0xF0FFFFFF.toInt())
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(10f)
                    setColor(if (active) 0x24267FF3 else 0x00000000)
                }
                setOnClickListener {
                    dismissModal()
                    onSelect(opt)
                }
            }
            listCol.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val maxListH = (activity.resources.displayMetrics.heightPixels * 0.52f).roundToInt()
        val scroll = ScrollView(activity).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(listCol)
        }
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (options.size > 8) height = maxListH
        })

        val modalW = if (isLandscape) dp(420) else ViewGroup.LayoutParams.MATCH_PARENT
        overlay.addView(
            card,
            FrameLayout.LayoutParams(modalW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                leftMargin = dp(24)
                rightMargin = dp(24)
            }
        )
        modalOverlay = overlay
        view.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    companion object {
        private const val PAGE_MAIN = "main"
        private const val PAGE_STYLE = "style"
        private const val PAGE_BACKGROUND = "background"
        const val PAGE_AI_TRANSLATE = "ai_translate"
        private const val COLOR_ACTIVE_BLUE = 0xFF267FF3.toInt()
        private const val COLOR_INACTIVE_TRACK = 0xFF515151.toInt()
    }
}
