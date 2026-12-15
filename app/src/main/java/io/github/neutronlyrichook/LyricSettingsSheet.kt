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
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Settings for the lyric overlay and its library integrations. */
class LyricSettingsSheet(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    initialSettings: LyricDisplaySettings,
    initialOffsetMs: Int,
    private val offsetEnabled: Boolean,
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
            setBackgroundColor(PopupColors.BOTTOM_SHEET_SCRIM)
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
                setColor(PopupColors.BOTTOM_SHEET_BACKGROUND)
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
            text = "‹ 返回设置"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(PopupColors.ACTION)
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
            setTextColor(PopupColors.PRIMARY)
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
        if (preserveScroll) refreshPage()
    }

    private fun refreshPage() {
        val savedY = scrollView.scrollY
        renderPage(resetScroll = false)
        scrollView.post { scrollView.scrollTo(0, savedY) }
    }

    private fun renderPage(resetScroll: Boolean) {
        contentColumn.removeAllViews()
        backButton.visibility = if (currentPage == PAGE_MAIN) View.GONE else View.VISIBLE
        pageTitleView.text = when (currentPage) {
            PAGE_STYLE -> "排版与字号"
            PAGE_EFFECTS -> "动效与特效"
            PAGE_BACKGROUND -> "封面与背景"
            PAGE_INTERACTION -> "屏幕与交互"
            PAGE_AI_TRANSLATE -> "AI 歌词翻译"
            PAGE_PAN115 -> "115 网盘曲库"
            PAGE_AUDIO_ANALYSIS -> "曲库音频分析"
            else -> "设置"
        }

        when (currentPage) {
            PAGE_MAIN -> buildMainPage()
            PAGE_STYLE -> buildStylePage()
            PAGE_EFFECTS -> buildEffectsPage()
            PAGE_BACKGROUND -> buildBackgroundPage()
            PAGE_INTERACTION -> buildInteractionPage()
            PAGE_AI_TRANSLATE -> buildAiTranslatePage()
            PAGE_PAN115 -> Pan115SettingsViews.mount(activity, contentColumn, assets)
            PAGE_AUDIO_ANALYSIS -> buildAudioAnalysisPage()
        }

        if (resetScroll) {
            scrollView.scrollTo(0, 0)
            scrollView.post { scrollView.scrollTo(0, 0) }
        }
    }

    private fun buildMainPage() {
        val lyrics = createCard()
        addToggle(lyrics, "罗马音 / 注音", settings.showRoma) { checked ->
            updateSettings(preserveScroll = true) { it.copy(showRoma = checked) }
        }
        if (settings.showRoma) {
            addToggle(lyrics, "注音显示在原文下方", settings.pronunciationBelow, indented = true) { checked ->
                updateSettings { it.copy(pronunciationBelow = checked) }
            }
        }
        addToggle(lyrics, "歌词翻译", settings.showTranslation) { checked ->
            updateSettings { it.copy(showTranslation = checked) }
        }
        addToggle(lyrics, "背景人声", settings.showBackingVocals, "显示和声与伴唱歌词") { checked ->
            updateSettings { it.copy(showBackingVocals = checked) }
        }
        addSlider(
            lyrics, "歌词时间偏移", offsetMs, -5000, 5000, step = 50,
            enabled = offsetEnabled,
            summary = if (offsetEnabled) "按当前歌曲独立保存" else "请先播放有歌词的歌曲",
            valueFormatter = { if (it > 0) "+$it ms" else "$it ms" },
            offsetControls = true
        ) { v ->
            offsetMs = v
            onOffsetChanged(v)
        }
        addCard(lyrics, "歌词内容与同步")

        val display = createCard()
        val alignment = lyricAlignments[settings.lyricAlign.coerceIn(0, lyricAlignments.lastIndex)]
        addArrow(display, "排版与字号", "$alignment · ${settings.primarySizeSp} sp") { switchPage(PAGE_STYLE) }
        val effects = summarizeEnabled(
            "已关闭",
            settings.wordLift to "逐字上浮", settings.sustainMotion to "延音波动",
            settings.rainbow to "彩虹", settings.hdr to "HDR", settings.perspective to "3D 透视"
        )
        addArrow(display, "动效与特效", effects) { switchPage(PAGE_EFFECTS) }
        val background = when (settings.backgroundMode) {
            0 -> "Apple Music 流光"
            else -> backgroundStyles[settings.backgroundMode.coerceIn(0, backgroundStyles.lastIndex)]
        }
        addArrow(display, "封面与背景", background + if (settings.videoCover) " · 动态封面" else "") {
            switchPage(PAGE_BACKGROUND)
        }
        val interaction = summarizeEnabled(
            "默认",
            settings.keepScreenOn to "屏幕常亮", settings.fullscreen to "隐藏状态栏",
            settings.clickSeek to "点击跳播", settings.touchFeedback to "触摸反馈"
        )
        addArrow(display, "屏幕与交互", interaction) { switchPage(PAGE_INTERACTION) }
        addCard(display, "显示与体验")

        val library = createCard()
        val aiSummary = when {
            (aiConfig.baseUrl.isNotBlank() && aiConfig.model.isNotBlank()) || aiConfig.hasAnyEngine ->
                if (aiConfig.autoTranslate) "已配置 · 自动翻译" else "已配置"
            else -> "未配置"
        }
        addArrow(library, "AI 歌词翻译", aiSummary) { switchPage(PAGE_AI_TRANSLATE) }
        val pan115Summary = if (Pan115Runtime.loaded()?.client?.account() != null) "已登录" else "未登录"
        addArrow(library, "115 网盘曲库", pan115Summary) { switchPage(PAGE_PAN115) }

        val idleSummary = "BPM 节拍与响度增益"
        val analysisSummary = addArrow(library, "曲库音频分析", idleSummary) { switchPage(PAGE_AUDIO_ANALYSIS) }
        BpmAnalysis.observe(analysisSummary) { message ->
            analysisSummary.text = message.ifEmpty { idleSummary }
        }
        addToggle(
            library, "最近添加自动移出已听", RecentlyAddedPruner.isEnabled(activity),
            "只要播放过，按返回键退出、划掉或重启重开后移出该歌单，不删原曲"
        ) { enabled ->
            RecentlyAddedPruner.setEnabled(activity, enabled)
            val message = if (enabled) "已开启，下次重新打开 Neutron 时更新「最近添加」"
                else "已关闭，不再自动移出「最近添加」中的已听歌曲"
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        }
        addCard(library, "智能与曲库")

        val actions = createCard()
        addActionRow(actions, "切换回 Neutron 原版歌词", subtitle = "临时查看播放器自带歌词") {
            onSwitchToOriginalNeutron()
        }
        addActionRow(actions, "退出歌词页", subtitle = "返回播放器界面") {
            onExitLyrics()
        }
        addActionRow(actions, "恢复默认设置", COLOR_WARNING) {
            showChoiceModal(
                "恢复默认设置？", listOf("恢复默认", "取消"),
                message = "将把歌词显示、排版、动效、背景及当前歌曲时间偏移恢复为默认值，不会清除 AI 接口配置、115 登录态与「最近添加」设置。"
            ) { choice ->
                if (choice == "恢复默认") {
                    settings = onResetDefaults()
                    offsetMs = 0
                    onOffsetChanged(0)
                    renderPage(resetScroll = true)
                }
            }
        }
        addCard(actions, "切换与重置")
    }

    private fun summarizeEnabled(fallback: String, vararg items: Pair<Boolean, String>): String =
        items.filter { it.first }.take(2).joinToString(" · ") { it.second }.ifEmpty { fallback }

    private fun buildStylePage() {
        val typography = createCard()
        addSegmentedChoice(typography, "歌词对齐", lyricAlignments, settings.lyricAlign) { v ->
            updateSettings { it.copy(lyricAlign = v) }
        }
        addSlider(typography, "主歌词字号", settings.primarySizeSp, 16, 60, valueFormatter = ::formatSp) { v ->
            updateSettings { it.copy(primarySizeSp = v) }
        }
        addSlider(
            typography, "主歌词整体缩放", settings.fontScalePercent, 50, 150,
            summary = "在基础字号上按比例缩放", valueFormatter = ::formatPercent
        ) { v -> updateSettings { it.copy(fontScalePercent = v) } }
        addSlider(
            typography, "副行字号", settings.secondarySizeSp, 10, 36,
            summary = "罗马音与翻译的基础字号", valueFormatter = ::formatSp
        ) { v -> updateSettings { it.copy(secondarySizeSp = v) } }
        addSlider(
            typography, "副行缩放", settings.secondaryScalePercent, 50, 150,
            summary = "在副行字号上按比例缩放", valueFormatter = ::formatPercent
        ) { v -> updateSettings { it.copy(secondaryScalePercent = v) } }
        addSlider(
            typography, "歌词字重", settings.fontWeight, 100, 900, step = 100,
            valueFormatter = { "$it（${fontWeightNames[(it / 100 - 1).coerceIn(0, fontWeightNames.lastIndex)]}）" }
        ) { v -> updateSettings { it.copy(fontWeight = v) } }
        addCard(typography, "歌词字号与对齐")

        val position = createCard()
        addSlider(
            position, "竖屏当前行位置", settings.portraitLyricPosition, 5, 60,
            summary = "距歌词区顶部比例，越小越靠上", valueFormatter = ::formatPercent
        ) { v -> updateSettings { it.copy(portraitLyricPosition = v) } }
        addSlider(
            position, "横屏当前行位置", settings.landscapeLyricPosition, 5, 60,
            summary = "横屏时当前句距顶部比例", valueFormatter = ::formatPercent
        ) { v -> updateSettings { it.copy(landscapeLyricPosition = v) } }
        addCard(position, "歌词位置")

        val header = createCard()
        addSlider(
            header, "封面行顶部边距", settings.headerTopDp, 0, 160,
            summary = "数值越大越靠下，歌词可用空间越小", valueFormatter = { "$it dp" }
        ) { v -> updateSettings { it.copy(headerTopDp = v) } }
        addSlider(header, "歌名字号", settings.titleSizeSp, 12, 36, valueFormatter = ::formatSp) { v ->
            updateSettings { it.copy(titleSizeSp = v) }
        }
        addSlider(header, "歌手字号", settings.artistSizeSp, 10, 28, valueFormatter = ::formatSp) { v ->
            updateSettings { it.copy(artistSizeSp = v) }
        }
        addSlider(header, "专辑字号", settings.albumSizeSp, 10, 28, valueFormatter = ::formatSp) { v ->
            updateSettings { it.copy(albumSizeSp = v) }
        }
        addCard(header, "顶部曲目信息")
    }

    private fun buildEffectsPage() {
        val motion = createCard()
        addToggle(motion, "逐字上浮", settings.wordLift, "唱到当前字时轻微浮起") { checked ->
            updateSettings { it.copy(wordLift = checked) }
        }
        addToggle(motion, "延音波动", settings.sustainMotion, "长音字词触发波动动效") { checked ->
            updateSettings(preserveScroll = true) { it.copy(sustainMotion = checked) }
        }
        if (settings.sustainMotion) {
            addSlider(
                motion, "延音触发时长", settings.sustainThresholdMs, 300, 3000, step = 50,
                indented = true, valueFormatter = { "$it ms" }
            ) { v -> updateSettings { it.copy(sustainThresholdMs = v) } }
        }
        addCard(motion, "逐字与节奏动效")

        val highlights = createCard()
        addToggle(highlights, "彩虹歌词", settings.rainbow, "当前歌词启用彩色渐变高亮") { checked ->
            updateSettings { it.copy(rainbow = checked) }
        }
        addToggle(highlights, "HDR 歌词高亮", settings.hdr, "提高当前句高亮峰值亮度") { checked ->
            updateSettings(preserveScroll = true) { it.copy(hdr = checked) }
        }
        if (settings.hdr) {
            addSlider(
                highlights, "HDR 高亮亮度", settings.hdrBrightnessPercent, 150, 250,
                indented = true, valueFormatter = ::formatPercent
            ) { v -> updateSettings { it.copy(hdrBrightnessPercent = v) } }
        }
        addToggle(highlights, "3D 透视效果", settings.perspective, "滚动时呈现歌词景深倾斜") { checked ->
            updateSettings(preserveScroll = true) { it.copy(perspective = checked) }
        }
        if (settings.perspective) {
            addSlider(
                highlights, "透视角度", settings.perspectiveAngle, 0, 45,
                indented = true, valueFormatter = { "$it°" }
            ) { v -> updateSettings { it.copy(perspectiveAngle = v) } }
        }
        addSlider(
            highlights, "非当前行模糊", settings.nonCurrentBlurPercent, 0, 100,
            valueFormatter = ::formatPercent
        ) { v -> updateSettings { it.copy(nonCurrentBlurPercent = v) } }
        addToggle(highlights, "暂停时仅高亮当前句", settings.pauseCurrentOnly, "暂停播放时弱化其余歌词") { checked ->
            updateSettings { it.copy(pauseCurrentOnly = checked) }
        }
        addCard(highlights, "高亮与景深效果")
    }

    private fun buildBackgroundPage() {
        val cover = createCard()
        addToggle(cover, "动态视频封面", settings.videoCover, "有动态封面时自动播放，否则显示静态封面") { checked ->
            updateSettings { it.copy(videoCover = checked) }
        }
        addCard(cover, "专辑封面")

        val background = createCard()
        val mode = settings.backgroundMode.coerceIn(0, backgroundStyles.lastIndex)
        addVerticalChoiceList(background, "背景样式", backgroundStyles, mode) { v ->
            updateSettings(preserveScroll = true) { it.copy(backgroundMode = v) }
        }
        when (mode) {
            0 -> {
                addToggle(background, "背景流动", settings.flowEnabled) { checked ->
                    updateSettings(preserveScroll = true) { it.copy(flowEnabled = checked) }
                }
                if (settings.flowEnabled) {
                    addSlider(
                        background, "流动速度", settings.appleFlowSpeed, 5, 60,
                        summary = "数值越大流光移动越快", indented = true
                    ) { v -> updateSettings { it.copy(appleFlowSpeed = v) } }
                }
                addSlider(background, "模糊程度", settings.appleFlowBlur, 30, 100, valueFormatter = ::formatPercent) { v ->
                    updateSettings { it.copy(appleFlowBlur = v) }
                }
            }
            1 -> {
                addSlider(background, "动画速度", settings.beautifulSpeed, 5, 60) { v ->
                    updateSettings { it.copy(beautifulSpeed = v) }
                }
                addSlider(background, "模糊程度", settings.beautifulBlur, 0, 80, valueFormatter = ::formatPercent) { v ->
                    updateSettings { it.copy(beautifulBlur = v) }
                }
                addSlider(background, "背景亮度", settings.beautifulBrightness, 30, 120, valueFormatter = ::formatPercent) { v ->
                    updateSettings { it.copy(beautifulBrightness = v) }
                }
            }
        }
        addCard(background, "动态背景")
    }

    private fun buildInteractionPage() {
        val screen = createCard()
        addToggle(screen, "屏幕常亮", settings.keepScreenOn, "停留在歌词页时不自动息屏") { checked ->
            updateSettings { it.copy(keepScreenOn = checked) }
        }
        addToggle(screen, "隐藏状态栏", settings.fullscreen, "全屏沉浸显示歌词界面") { checked ->
            updateSettings { it.copy(fullscreen = checked) }
        }
        addCard(screen, "屏幕显示")

        val controls = createCard()
        addToggle(controls, "点击歌词跳转播放", settings.clickSeek, "点按任意歌词行立即定位播放") { checked ->
            updateSettings(preserveScroll = true) { it.copy(clickSeek = checked) }
        }
        if (settings.clickSeek) {
            addToggle(controls, "逐字精确跳转", settings.wordSeek, "按字级时间精准跳转", indented = true) { checked ->
                updateSettings { it.copy(wordSeek = checked) }
            }
        }
        addToggle(controls, "歌词触摸反馈", settings.touchFeedback, "点按歌词时提供触感与视觉反馈") { checked ->
            updateSettings { it.copy(touchFeedback = checked) }
        }
        addCard(controls, "歌词操控")
    }

    private fun buildAudioAnalysisPage() {
        val card = createCard()
        addAnalysisAction(card, "全库 BPM 节拍分析", "批量检测歌曲节拍速度", gain = false)
        addAnalysisAction(card, "全库响度增益计算", "批量计算音频响度增益，均衡切歌音量", gain = true)
        addToggle(
            card, "批量分析跳过已有结果", BpmAnalysis.skipsExistingResults(activity),
            "按中子曲库中的 BPM 或增益结果跳过曲目，适用于全库、专辑和歌单"
        ) { enabled -> BpmAnalysis.setSkipExistingResults(activity, enabled) }
        addCard(card, "全库音频扫描")
    }

    private fun addAnalysisAction(card: LinearLayout, title: String, subtitle: String, gain: Boolean) {
        val summary = addActionRow(card, title, PopupColors.ACTION, subtitle) { showAnalysisActions(gain) }
        if (summary != null) {
            BpmAnalysis.observe(summary) { message ->
                summary.text = if (message.isNotEmpty() && BpmAnalysis.isGain == gain) message else subtitle
            }
        }
    }

    private fun formatSp(value: Int): String = "$value sp"

    private fun formatPercent(value: Int): String = "$value%"

    private fun formatTenths(value: Int): String = String.format(Locale.US, "%.1f", value / 10f)

    private fun createCard(): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(18f)
                setColor(0x12FFFFFF)
            }
        }
    }

    private fun addSectionHeader(title: String, first: Boolean = false) {
        contentColumn.addView(settingsSectionHeader(activity, assets, title, first))
    }

    private fun addCard(card: LinearLayout, title: String) {
        addSectionHeader(title, first = contentColumn.childCount == 0)
        contentColumn.addView(
            card,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
    }

    private fun addCardRow(card: LinearLayout, row: View) {
        if (card.childCount > 0) {
            val divider = View(activity).apply { setBackgroundColor(0x18FFFFFF) }
            card.addView(
                divider,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
                    marginStart = dp(18)
                    marginEnd = dp(18)
                }
            )
        }
        card.addView(row)
    }

    private fun rowPadding(indented: Boolean): Int = dp(18) + if (indented) dp(14) else 0

    private fun rowLabel(label: String, color: Int = PopupColors.PRIMARY) = TextView(activity).apply {
        text = label
        typeface = assets.sfRegular
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        setTextColor(color)
    }

    private fun summaryLabel(summary: String) = TextView(activity).apply {
        text = summary
        typeface = assets.sfRegular
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(PopupColors.SECONDARY)
        setPadding(0, dp(2), 0, 0)
    }

    private fun addToggle(
        parent: LinearLayout,
        title: String,
        initial: Boolean,
        subtitle: String? = null,
        indented: Boolean = false,
        onToggle: (Boolean) -> Unit
    ) {
        var checked = initial
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(rowPadding(indented), dp(12), dp(18), dp(12))
        }
        val labels = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(rowLabel(title))
            if (subtitle != null) addView(summaryLabel(subtitle))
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
            labels,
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

        addCardRow(parent, row)
    }

    private fun addArrow(
        parent: LinearLayout,
        title: String,
        summary: String,
        indented: Boolean = false,
        onClick: () -> Unit
    ): TextView {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(rowPadding(indented), dp(14), dp(18), dp(14))
            setOnClickListener { onClick() }
        }
        val sumTv = summaryLabel(summary)
        val labels = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(rowLabel(title))
            addView(sumTv)
        }
        val arrow = TextView(activity).apply {
            text = "›"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(PopupColors.SECONDARY)
        }
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(12)
        })
        row.addView(arrow)
        addCardRow(parent, row)
        return sumTv
    }

    private fun addActionRow(
        parent: LinearLayout,
        title: String,
        textColor: Int = PopupColors.ACTION,
        subtitle: String? = null,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): TextView? {
        val summary = subtitle?.let(::summaryLabel)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            alpha = if (enabled) 1f else 0.45f
            isEnabled = enabled
            addView(rowLabel(title, textColor).apply { typeface = assets.sfMedium })
            if (summary != null) addView(summary)
            if (enabled) setOnClickListener { onClick() }
        }
        addCardRow(parent, row)
        return summary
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
        indented: Boolean = false,
        valueFormatter: (Int) -> String = { it.toString() },
        offsetControls: Boolean = false,
        onChange: (Int) -> Unit
    ) {
        var current = value.coerceIn(min, max)
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(rowPadding(indented), dp(12), dp(18), dp(10))
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val valueTv = TextView(activity).apply {
            text = valueFormatter(current)
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(PopupColors.PRIMARY)
            fontFeatureSettings = "tnum"
        }
        header.addView(rowLabel(title), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        header.addView(valueTv)
        col.addView(header)
        if (summary != null) col.addView(summaryLabel(summary))

        val totalSteps = (max - min) / step
        fun progressFor(v: Int): Int = ((v - min).toFloat() / step).roundToInt().coerceIn(0, totalSteps)

        var resetButton: TextView? = null
        fun report(next: Int) {
            current = next
            valueTv.text = valueFormatter(next)
            resetButton?.apply {
                isEnabled = enabled && next != 0
                alpha = if (enabled && next == 0) 0.35f else 1f
            }
            onChange(next)
        }

        val seekBar = SeekBar(activity).apply {
            isEnabled = enabled
            this.max = totalSteps
            progress = progressFor(current)
            progressTintList = ColorStateList.valueOf(COLOR_ACTIVE_BLUE)
            progressBackgroundTintList = ColorStateList.valueOf(0x38FFFFFF)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(4), dp(8), dp(4), dp(4))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val mapped = min + p * step
                    if (fromUser && mapped != current) report(mapped)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        col.addView(seekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (offsetControls) {
            fun adjust(value: Int) {
                val next = value.coerceIn(min, max)
                seekBar.progress = progressFor(next)
                report(next)
            }
            val minus = offsetPill("-50 ms", enabled) { adjust(current - step) }
            val zero = offsetPill("归零", enabled && current != 0) { adjust(0) }.apply {
                if (enabled && current == 0) alpha = 0.35f
            }
            val plus = offsetPill("+50 ms", enabled) { adjust(current + step) }
            resetButton = zero
            val controls = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(4), 0, dp(2))
            }
            listOf(minus, zero, plus).forEachIndexed { index, button ->
                controls.addView(button, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (index != 0) marginStart = dp(8) })
            }
            col.addView(controls)
        }
        addCardRow(parent, col)
    }

    private fun offsetPill(label: String, enabled: Boolean, onClick: () -> Unit) = TextView(activity).apply {
        text = label
        typeface = assets.sfMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(PopupColors.PRIMARY)
        gravity = Gravity.CENTER
        minHeight = dp(32)
        setPadding(dp(12), dp(4), dp(12), dp(4))
        background = GradientDrawable().apply {
            cornerRadius = dpF(14f)
            setColor(0x1FFFFFFF)
        }
        isEnabled = enabled
        setOnClickListener { if (isEnabled) onClick() }
    }

    private fun addSegmentedChoice(
        parent: LinearLayout,
        title: String,
        options: List<String>,
        selectedIndex: Int,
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
            setTextColor(PopupColors.ACTION)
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
                tv.setTextColor(if (active) Color.WHITE else PopupColors.ACTION)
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
        addCardRow(parent, col)
    }

    private fun addVerticalChoiceList(
        parent: LinearLayout,
        title: String,
        options: List<String>,
        selectedIndex: Int,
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
            setTextColor(PopupColors.ACTION)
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
                setTextColor(PopupColors.ACTION)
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
        addCardRow(parent, col)
    }

    private fun updateAiConfig(refreshPage: Boolean = true, transform: (AiTranslationConfig) -> AiTranslationConfig) {
        val next = transform(aiConfig)
        if (next == aiConfig) return
        aiConfig = next
        aiConfigStore.save(next)
        if (refreshPage) refreshPage()
    }

    private fun maskApiKey(key: String): String {
        val t = key.trim()
        if (t.isEmpty()) return "未填写"
        if (t.length <= 8) return "****"
        return "${t.take(5)}****${t.takeLast(4)}"
    }

    private fun buildAiTranslatePage() {
        val card1 = createCard()
        addArrow(
            parent = card1,
            title = "接口地址（Base URL）",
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
            title = "API 密钥（API Key）",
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
            textColor = PopupColors.ACTION,
            subtitle = "从当前接口自动获取可选模型"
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
        addCard(card1, "模型接口")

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
            summary = if (aiConfig.stylePrompt == LyricAiTranslator.DEFAULT_STYLE_PROMPT) "默认风格"
                else aiConfig.stylePrompt.replace('\n', ' ').take(42)
        ) {
            showEditModal(
                title = "翻译风格提示词",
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
        addToggle(card2, "自动跳过纯中文歌曲", aiConfig.ignoreChinese, "歌词主要为中文时不触发翻译") { checked ->
            updateAiConfig(refreshPage = false) { it.copy(ignoreChinese = checked) }
        }
        addToggle(card2, "切歌时自动翻译", aiConfig.autoTranslate, "播放新曲目时自动请求翻译") { checked ->
            updateAiConfig(refreshPage = false) { it.copy(autoTranslate = checked) }
        }
        addSlider(
            parent = card2,
            title = "译文自由度（Temperature）",
            value = (aiConfig.temperature * 10f).roundToInt(),
            min = 0,
            max = 20,
            summary = "越低越直译稳定，越高越灵活（默认 0.7）",
            valueFormatter = ::formatTenths
        ) { v ->
            updateAiConfig(refreshPage = false) { it.copy(temperature = v / 10f) }
        }
        addSlider(
            parent = card2,
            title = "采样范围（Top P）",
            value = (aiConfig.topP * 10f).roundToInt(),
            min = 0,
            max = 10,
            summary = "控制候选词范围，一般保持 1.0",
            valueFormatter = ::formatTenths
        ) { v ->
            updateAiConfig(refreshPage = false) { it.copy(topP = v / 10f) }
        }
        addCard(card2, "翻译偏好")

        val card3 = createCard()
        addToggle(card3, "Google 翻译备用", aiConfig.googleFallback, "AI 超过 10 秒无响应或失败时启用") { checked ->
            updateAiConfig(refreshPage = true) { it.copy(googleFallback = checked) }
        }
        if (aiConfig.googleFallback) {
            val defaultUrl = LyricAiTranslator.DEFAULT_GOOGLE_URL
            addArrow(card3, "Google 翻译接口地址", aiConfig.googleBaseUrl, indented = true) {
                showEditModal(
                    "Google 翻译接口地址", aiConfig.googleBaseUrl, defaultUrl, defaultResetValue = defaultUrl
                ) { v ->
                    updateAiConfig { it.copy(googleBaseUrl = v.trim().ifBlank { defaultUrl }) }
                }
            }
        }
        addToggle(card3, "Bing 翻译备用", aiConfig.bingFallback, "国内网络直连备用") { checked ->
            updateAiConfig(refreshPage = true) { it.copy(bingFallback = checked) }
        }
        if (aiConfig.bingFallback) {
            val defaultUrl = LyricAiTranslator.DEFAULT_BING_URL
            addArrow(card3, "Bing 翻译接口地址", aiConfig.bingBaseUrl, indented = true) {
                showEditModal(
                    "Bing 翻译接口地址", aiConfig.bingBaseUrl, defaultUrl, defaultResetValue = defaultUrl
                ) { v ->
                    updateAiConfig { it.copy(bingBaseUrl = v.trim().ifBlank { defaultUrl }) }
                }
            }
        }
        addCard(card3, "备用翻译引擎")

        val cacheCount = LyricAiTranslator.getCacheCount(activity)
        val card4 = createCard()
        addActionRow(card4, "立即翻译当前歌曲", subtitle = "忽略缓存，重新翻译当前歌词") {
            onTriggerAiTranslate()
        }
        addActionRow(
            card4, "清空翻译缓存", COLOR_WARNING, "当前已缓存 $cacheCount 首", enabled = cacheCount > 0
        ) {
            showChoiceModal(
                "清空翻译缓存？", listOf("清空", "取消"),
                message = "将删除已缓存的 $cacheCount 首 AI 歌词翻译，后续播放时需重新翻译。"
            ) { choice ->
                if (choice == "清空") {
                    LyricAiTranslator.clearCache(activity)
                    Toast.makeText(activity, "已清空 AI 翻译缓存", Toast.LENGTH_SHORT).show()
                    refreshPage()
                }
            }
        }
        addCard(card4, "执行与缓存")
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
                setColor(PopupColors.BACKGROUND)
                setStroke(dp(1), 0x24FFFFFF)
            }
        }
        val titleTv = TextView(activity).apply {
            text = title
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(PopupColors.PRIMARY)
            setPadding(0, 0, 0, dp(12))
        }
        card.addView(titleTv)

        val editText = EditText(activity).apply {
            setText(initialValue)
            this.hint = hint
            setTextColor(PopupColors.PRIMARY)
            setHintTextColor(PopupColors.SECONDARY)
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
                setTextColor(PopupColors.SECONDARY)
                setPadding(dp(8), dp(8), dp(12), dp(8))
                setOnClickListener { editText.setText(defaultResetValue) }
            }
            btnRow.addView(resetBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val cancelBtn = TextView(activity).apply {
            text = "取消"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(PopupColors.ACTION)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { dismissModal() }
        }
        val saveBtn = TextView(activity).apply {
            text = "保存"
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(PopupColors.PRIMARY)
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
        val detail = if (gain) "按中子设置（${BpmAnalysis.gainLabel()}）计算曲目增益，整张专辑取得本批结果时同时写入专辑增益。"
            else "分析并更新曲目的 BPM 标签。"
        val skip = if (BpmAnalysis.skipsExistingResults(activity)) "\n\n本次将跳过中子曲库中已有对应结果的曲目。" else ""
        showChoiceModal("写入全库歌曲文件？", listOf(action, "取消"),
            message = "$detail$skip\n\n结果将写入中子曲库和本地歌曲文件。支持 M4A、MP3、FLAC 等格式，建议先备份。") {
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
                setColor(PopupColors.BACKGROUND)
                setStroke(dp(1), 0x24FFFFFF)
            }
        }
        val titleTv = TextView(activity).apply {
            text = title
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(PopupColors.PRIMARY)
            setPadding(dp(6), 0, dp(6), dp(10))
        }
        card.addView(titleTv)

        val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        if (message != null) {
            listCol.addView(TextView(activity).apply {
                text = message
                typeface = assets.sfRegular
                textSize = 14f
                setTextColor(PopupColors.SECONDARY)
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
                setTextColor(if (active) PopupColors.PRIMARY else PopupColors.ACTION)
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
        private const val PAGE_EFFECTS = "effects"
        private const val PAGE_BACKGROUND = "background"
        private const val PAGE_INTERACTION = "interaction"
        const val PAGE_AI_TRANSLATE = "ai_translate"
        const val PAGE_PAN115 = "pan115"
        private const val PAGE_AUDIO_ANALYSIS = "audio_analysis"
        private const val COLOR_ACTIVE_BLUE = 0xFF267FF3.toInt()
        private const val COLOR_INACTIVE_TRACK = 0xFF515151.toInt()
        private const val COLOR_WARNING = 0xFFFF6B6B.toInt()
        private val lyricAlignments = listOf("左对齐", "居中", "右对齐")
        private val backgroundStyles = listOf("Apple Music 封面流光", "Beautiful Lyrics", "封面模糊", "封面渐变")
        private val fontWeightNames = listOf("极细", "特细", "细体", "常规", "中等", "半粗", "粗体", "特粗", "黑体")
    }
}

internal fun settingsSectionHeader(
    activity: Activity,
    assets: HalcyonModuleAssets,
    title: String,
    first: Boolean
): TextView {
    val density = activity.resources.displayMetrics.density
    fun dp(value: Int) = (value * density + 0.5f).toInt()
    return TextView(activity).apply {
        text = title
        typeface = assets.sfSemibold
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(0x99FFFFFF.toInt())
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = if (first) dp(4) else dp(14)
            bottomMargin = dp(6)
            marginStart = dp(14)
        }
    }
}
