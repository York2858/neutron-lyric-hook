package io.github.neutronlyrichook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.PaintDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.util.ArrayDeque
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

internal fun fractionToLyricOffsetMs(fraction: Float): Int {
    val raw = ((fraction.coerceIn(0f, 1f) - 0.5f) * 10000f).roundToInt()
    if (abs(raw) <= 45) return 0
    return ((raw / 50f).roundToInt() * 50).coerceIn(-5000, 5000)
}

internal fun lyricOffsetMsToFraction(offsetMs: Int): Float {
    return ((offsetMs.coerceIn(-5000, 5000) + 5000f) / 10000f).coerceIn(0f, 1f)
}

internal fun formatLyricOffsetMs(offsetMs: Int): String = when {
    offsetMs > 0 -> "+${offsetMs}ms"
    offsetMs < 0 -> "${offsetMs}ms"
    else -> "0ms"
}

/** Request code used when the user picks a ranking TXT via SAF. */
private const val REQ_CHART_IMPORT = 0x4348

/**
 * Full-screen in-app Lyrics Window replacing Neutron's native OpenGL `LYRICS-WDG`,
 * replicating Halcyon's Apple Music Portrait (`AppleMusicLyricsSessionPage`) and
 * Landscape (`AppleMusicWideLyricsSplit`) interfaces including MiSans typography,
 * AGSL glow seekbar, Apple cover flow backdrop, auto-hiding portrait chrome,
 * corner quick actions, and lyrics menu sheet.
 */
@SuppressLint("ClickableViewAccessibility")
class LyricOverlayController(private val activity: Activity) : PlaybackStateStore.Listener {

    private val handler = Handler(Looper.getMainLooper())
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private val assets = HalcyonModuleAssets(activity)
    private val settingsStore = LyricSettingsStore(activity)
    private var displaySettings: LyricDisplaySettings = settingsStore.load()
    private var trackOffsetMs: Int = 0
    private var currentTrackOffsetKey: String = ""
    private var lyricOffsetSeekMode: Boolean = false
    private var shownOffsetModeHint: Boolean = false
    private val waveAnimator = LyricRowWaveAnimator()
    private val hdrHelper = LyricHdrWindowHelper()

    private val dialog: Dialog
    private val rootView: FrameLayout
    private val backdropView: HalcyonFlowBackdropView
    private val videoBackdropView: VideoBackdropView
    private val videoCover: CoverVideoController
    private val layoutHost: FrameLayout
    private var settingsSheet: LyricSettingsSheet? = null

    // Shared viewport seamlessly hosting Cover, Lyrics & Apple Music Queue pages
    private enum class NowPlayingPage { COVER, LYRICS, QUEUE }

    private val contentHost: FrameLayout
    private val lyricContainer: EdgeFeatherFrameLayout
    private val lyricListView: ListView
    private val emptyStateView: TextView
    private val adapter = LyricAdapter()

    // Apple Music Queue & Library Browser page
    private val queueContainer: LinearLayout
    private val queueFeatherWrap: EdgeFeatherFrameLayout
    private val queueShufflePill: FrameLayout
    private val queueShuffleIcon: HalcyonVectorIconView
    private val queueRepeatPill: FrameLayout
    private val queueRepeatIcon: HalcyonVectorIconView
    private val queueAutoPlayPill: FrameLayout
    private val queueAutoPlayIcon: HalcyonVectorIconView
    private val queueTabsScroll: HorizontalScrollView
    private val queueTabViews = LinkedHashMap<QueueTab, TextView>()
    private val queueBreadcrumbBar: LinearLayout
    private val queueBreadcrumbBack: TextView
    private val queueBreadcrumbPath: TextView
    private val queueSearchBtn: FrameLayout
    private val queueSearchBtnIcon: HalcyonVectorIconView
    private val queueSortBtn: FrameLayout
    private val queueSortBtnIcon: HalcyonVectorIconView
    private val queueBreadcrumbCount: TextView
    private val queueSearchBar: LinearLayout
    private val queueSearchInput: EditText
    private val queueListView: QueueDragReorderListView
    private val queueEmptyView: TextView
    private val queueAdapter = QueueAdapter()
    private val queueCoverExecutor = Executors.newFixedThreadPool(2)
    private var currentPage: NowPlayingPage = NowPlayingPage.LYRICS
    private val isQueuePage: Boolean get() = currentPage == NowPlayingPage.QUEUE
    private val isLyricsPage: Boolean get() = currentPage == NowPlayingPage.LYRICS
    private var activeQueueTab: QueueTab = QueueTab.UP_NEXT
    private var rawQueueItems: List<QueueTrackItem> = emptyList()
    private var rawHistoryItems: List<QueueTrackItem> = emptyList()
    private val browseStacks = LinkedHashMap<QueueTab, ArrayDeque<BrowseLevel>>()
    private val browseSortModes = LinkedHashMap<QueueTab, BrowseSortMode>()
    /** Sort used for tracks missing from the imported chart (last non-chart choice). */
    private val browseFallbackSortModes = LinkedHashMap<QueueTab, BrowseSortMode>()
    private val chartStore = ChartRankStore(activity)
    private var chartData: ChartSortData? = null
    private var chartLoaded = false
    private var pendingChartImport = false
    private var browseSortPopup: View? = null
    private var browseSearchVisible = false
    private var browseSearchQuery = ""
    private var suppressBrowseSearchEvents = false
    private var queueLoadGen: Long = 0L
    private var browseLoadGen: Long = 0L
    private var portraitChromeHeightPx = 0
    private var portraitControlsBodyHeightPx = 0
    private var portraitCompactCoverPx = 0
    private var lastHeroPlayingScale: Boolean? = null

    private val appleMorphInterpolator = PathInterpolator(0.32f, 0.68f, 0.20f, 1.0f)
    private var portraitMorphProgress: Float = 1f
    private var portraitMorphAnimator: ValueAnimator? = null
    private var portraitMorphListView: View? = null
    private var portraitMorphUsesCorner: Boolean = false
    private var portraitMorphOpening: Boolean = true
    private var currentHeroPlayScale: Float = 1.0f
    private var heroPlayScaleAnimator: ValueAnimator? = null

    private var activeShell: ShellRefs? = null

    private var currentSnapshot: PlaybackSnapshot = PlaybackSnapshot()
    private var albumPalette: HalcyonPalette = HalcyonPalette.Default
    private val activePalette: HalcyonPalette
        get() = videoCover.visibleAppearance?.palette ?: albumPalette
    private var backdropUsesVideo = false
    private var lastArtRef: Bitmap? = null
    private var activeLineIndex = -1
    private var activeFocusAdapterPos = -1
    private var userScrollingUntilMs = 0L
    private var isManualScrolling = false
    private var keepLinesSharp = false
    private var previewSeekFraction: Float? = null
    private var isResumed = false
    private var bypassedForCurrentOpen = false
    private var isLandscapeMode = false

    private var chipShowSource = false
    private var translatePopup: FrameLayout? = null

    private val blurResumeRunnable = Runnable {
        keepLinesSharp = false
        adapter.setKeepLinesSharp(false)
    }

    private val recenterRunnable = Runnable {
        if (dialog.isShowing && !isManualScrolling && currentSnapshot.lyrics.synced) {
            userScrollingUntilMs = 0L
            val targetPos = currentTargetFocusAdapterPos()
            if (targetPos >= 0) {
                scrollToLineAnchored(targetPos, smooth = true)
            }
        }
    }

    // Portrait bottom chrome visibility (hidden on physical swipe UP >= 48dp, revealed on physical swipe DOWN >= 10dp)
    private var portraitChromeVisible = true
    private var portraitChromeGeneration = 0
    private val chromeAutoHideRunnable = Runnable {
        if (!lyricOffsetSeekMode && !isLandscapeMode && isLyricsPage && dialog.isShowing && settingsSheet == null && translatePopup == null && previewSeekFraction == null) {
            setPortraitChromeVisible(false, animate = true)
        }
    }

    private inner class PortraitChromeSwipeTracker(private val isQueue: Boolean) {
        private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
        private val hideUpThresholdPx = dpF(48f)
        private val showDownThresholdPx = dpF(10f)

        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var downX = 0f
        private var downY = 0f
        private var lastY = 0f
        private var downAccumPx = 0f
        private var upAccumPx = 0f
        private var horizontalDominant = false
        private var verticalEngaged = false

        fun reset() {
            activePointerId = MotionEvent.INVALID_POINTER_ID
            downAccumPx = 0f
            upAccumPx = 0f
            horizontalDominant = false
            verticalEngaged = false
        }

        fun onTouch(ev: MotionEvent) {
            if (isLandscapeMode ||
                !dialog.isShowing ||
                settingsSheet != null ||
                previewSeekFraction != null ||
                (isQueue && queueListView.draggingPosition != AdapterView.INVALID_POSITION)
            ) {
                reset()
                return
            }

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = ev.getPointerId(0)
                    downX = ev.x
                    downY = ev.y
                    lastY = ev.y
                    downAccumPx = 0f
                    upAccumPx = 0f
                    horizontalDominant = false
                    verticalEngaged = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activePointerId == MotionEvent.INVALID_POINTER_ID) return
                    val idx = ev.findPointerIndex(activePointerId)
                    if (idx < 0) return
                    val curX = ev.getX(idx)
                    val curY = ev.getY(idx)
                    val dy = curY - lastY
                    lastY = curY

                    if (!verticalEngaged) {
                        val totalDx = abs(curX - downX)
                        val totalDy = abs(curY - downY)
                        if (totalDx > touchSlop && totalDx > totalDy * 1.2f) {
                            horizontalDominant = true
                        } else if (totalDy > touchSlop * 0.5f) {
                            verticalEngaged = true
                        }
                    }
                    if (horizontalDominant) return

                    if (dy < 0f) {
                        // Finger sliding physically UP: hide bottom controls after threshold
                        upAccumPx += -dy
                        downAccumPx = 0f
                        if (upAccumPx >= hideUpThresholdPx) {
                            upAccumPx = 0f
                            if (portraitChromeVisible) {
                                handler.removeCallbacks(chromeAutoHideRunnable)
                                setPortraitChromeVisible(false, animate = true)
                            }
                        }
                    } else if (dy > 0f) {
                        // Finger sliding physically DOWN: show bottom controls immediately
                        downAccumPx += dy
                        upAccumPx = 0f
                        if (downAccumPx >= showDownThresholdPx) {
                            downAccumPx = 0f
                            if (!portraitChromeVisible) {
                                revealPortraitChrome()
                            } else if (isLyricsPage) {
                                scheduleChromeAutoHide()
                            }
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val upIdx = ev.actionIndex
                    if (ev.getPointerId(upIdx) == activePointerId) {
                        val nextIdx = if (upIdx == 0) 1 else 0
                        if (nextIdx < ev.pointerCount) {
                            activePointerId = ev.getPointerId(nextIdx)
                            lastY = ev.getY(nextIdx)
                            downX = ev.getX(nextIdx)
                            downY = ev.getY(nextIdx)
                        } else {
                            reset()
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> reset()
            }
        }
    }

    private val lyricChromeSwipeTracker = PortraitChromeSwipeTracker(isQueue = false)
    private val queueChromeSwipeTracker = PortraitChromeSwipeTracker(isQueue = true)

    private var insetLeft = 0
    private var insetTop = 0
    private var insetRight = 0
    private var insetBottom = 0

    private class ShellRefs(
        val root: View,
        val insetTarget: View,
        val lyricSlot: FrameLayout,
        val portraitStage: FrameLayout?,
        val portraitMetaRow: View?,
        val portraitControlsBody: View?,
        val landscapeLeftCol: View?,
        val landscapeRightBox: View?,
        val portraitChromeContainer: View?,
        val portraitCornerActions: View?,
        val landscapeCornerActions: View?,
        val coverView: RoundedCoverView,
        val songHeader: SynchronizedSongHeaderView,
        val headerFavoriteBtn: HalcyonVectorIconView,
        val headerMoreBtn: HalcyonVectorIconView,
        val cornerTranslateBtn: HalcyonVectorIconView,
        val cornerVocalBtn: HalcyonVectorIconView,
        val seekBar: HalcyonGlowSeekBar,
        val timeCurrentView: TextView,
        val timeOffsetView: TextView,
        val timeTotalView: TextView,
        val qualityChipContainer: LinearLayout,
        val qualityChipIcon: HalcyonVectorIconView,
        val qualityChipText: TextView,
        val btnPrev: HalcyonVectorIconView,
        val btnPlayPause: HalcyonVectorIconView,
        val btnNext: HalcyonVectorIconView,
        val footerLyricsBtn: HalcyonVectorIconView,
        val footerAirplayBtn: HalcyonVectorIconView,
        val footerQueueBtn: HalcyonVectorIconView
    )

    private val tickerRunnable = object : Runnable {
        override fun run() {
            if (!isResumed || !dialog.isShowing) return
            updateLiveProgressAndHighlight(allowScroll = false)
            if (currentSnapshot.isPlaying) {
                val interval = if (currentSnapshot.lyrics.synced &&
                    (activeLineIndex >= 0 || adapter.getActiveLineIndices().isNotEmpty() || adapter.hasActiveInterlude())
                ) 16L else 80L
                handler.postDelayed(this, interval)
            }
        }
    }

    init {
        dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(false)
            setOnShowListener { configureDialogWindow() }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    val sheet = settingsSheet
                    if (translatePopup != null) {
                        dismissTranslatePopup()
                    } else if (browseSortPopup != null) {
                        dismissBrowseSortPopup()
                    } else if (sheet != null) {
                        if (!sheet.handleBack()) {
                            dismissMenuSheet()
                        }
                    } else if (isQueuePage && browseSearchVisible) {
                        closeBrowseSearch(clearQuery = true)
                    } else if (isQueuePage && popBrowseLevelIfPossible()) {
                        // Returned to previous folder/category level inside Queue panel
                    } else if (isQueuePage) {
                        setActivePage(NowPlayingPage.COVER, animate = true)
                    } else {
                        closeNeutronLyricsAndDismiss()
                    }
                    true
                } else {
                    false
                }
            }
        }

        rootView = object : FrameLayout(activity) {
            override fun onConfigurationChanged(newConfig: Configuration) {
                super.onConfigurationChanged(newConfig)
                val land = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
                switchOrientationIfNeeded(land)
            }

            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                updateCoverVideoActivity()
            }
        }.apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(HalcyonPalette.Default.middle)
            addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                val w = r - l
                val h = b - t
                if (w > 0 && h > 0) {
                    val land = w > h
                    if (land != isLandscapeMode) {
                        post { switchOrientationIfNeeded(land) }
                    }
                }
            }
        }

        backdropView = HalcyonFlowBackdropView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootView.addView(backdropView)

        videoBackdropView = VideoBackdropView(activity, ::onCoverVideoVisibilityChanged)
        rootView.addView(
            videoBackdropView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        videoCover = CoverVideoController(handler, videoBackdropView) { albumPalette.middle }
        applyBackdropSettings()

        layoutHost = FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootView.addView(layoutHost)

        lyricContainer = EdgeFeatherFrameLayout(activity, topEdgeDp = 16f, bottomEdgeDp = 16f).apply {
            clipChildren = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onTouchObserver = { ev -> lyricChromeSwipeTracker.onTouch(ev) }
            addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
                val w = r - l
                val h = b - t
                if (w != (oldR - oldL) || h != (oldB - oldT)) {
                    applyPerspectiveTransform()
                    if (h > 0 && h != (oldB - oldT)) {
                        applyLyricViewportPadding(h)
                    }
                }
            }
        }

        lyricListView = ListView(activity).apply {
            divider = null
            dividerHeight = 0
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            clipChildren = false
            setSelector(android.R.color.transparent)
            adapter = this@LyricOverlayController.adapter
            setOnItemClickListener { _, _, position, _ ->
                if (this@LyricOverlayController.adapter.isInterludePosition(position)) {
                    val gap = this@LyricOverlayController.adapter.getInterludeAt(position)
                    if (gap != null && displaySettings.clickSeek) {
                        clearManualScrollLock()
                        val targetMs = (gap.startMs + (gap.endMs - gap.startMs) / 2L).coerceAtMost(gap.endMs - 1L)
                        PlaybackStateStore.seekAndPlay((targetMs + trackOffsetMs).coerceAtLeast(0L))
                    }
                    return@setOnItemClickListener
                }
                if (!displaySettings.clickSeek) {
                    return@setOnItemClickListener
                }
                val line = this@LyricOverlayController.adapter.getLineAtAdapterPos(position) ?: return@setOnItemClickListener
                if (line.timeMs >= 0L) {
                    clearManualScrollLock()
                    PlaybackStateStore.seekAndPlay((line.timeMs + trackOffsetMs).coerceAtLeast(0L))
                }
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL ||
                        scrollState == AbsListView.OnScrollListener.SCROLL_STATE_FLING
                    ) {
                        handler.removeCallbacks(blurResumeRunnable)
                        handler.removeCallbacks(recenterRunnable)
                        waveAnimator.cancelAndReset(lyricListView)
                        isManualScrolling = true
                        userScrollingUntilMs = SystemClock.uptimeMillis() + 3000L
                        if (!keepLinesSharp) {
                            keepLinesSharp = true
                            this@LyricOverlayController.adapter.setKeepLinesSharp(true)
                        }
                    } else if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                        if (isManualScrolling) {
                            isManualScrolling = false
                            handler.removeCallbacks(recenterRunnable)
                            handler.removeCallbacks(blurResumeRunnable)
                            handler.postDelayed(recenterRunnable, 2000L)
                            handler.postDelayed(blurResumeRunnable, 3000L)
                        }
                    }
                }

                override fun onScroll(
                    view: AbsListView?,
                    firstVisibleItem: Int,
                    visibleItemCount: Int,
                    totalItemCount: Int
                ) {
                }
            })
            addOnLayoutChangeListener { _, _, t, _, b, _, oldT, _, oldB ->
                val newH = b - t
                val oldH = oldB - oldT
                if (newH > 0 && newH != oldH) {
                    applyLyricViewportPadding(newH)
                    post {
                        val focusPos = currentTargetFocusAdapterPos()
                        if (dialog.isShowing && focusPos >= 0 && !isManualScrolling && !keepLinesSharp &&
                            SystemClock.uptimeMillis() >= userScrollingUntilMs
                        ) {
                            scrollToLineAnchored(focusPos, smooth = false)
                        }
                    }
                }
            }
        }

        emptyStateView = TextView(activity).apply {
            text = "此歌暂无歌词"
            typeface = assets.getSystemTypefaceForWeight(displaySettings.fontWeight)
            val initSp = (displaySettings.primarySizeSp * displaySettings.fontScalePercent / 100f).coerceIn(10f, 90f)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, initSp)
            setTextColor(0x88FFFFFF.toInt())
            includeFontPadding = true
            letterSpacing = 0f
            setLineSpacing(0f, 1.0f)
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(32), dp(12), dp(32), dp(18))
            isClickable = true
            visibility = View.GONE
        }

        lyricContainer.addView(
            lyricListView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        lyricContainer.addView(
            emptyStateView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // Build Apple Music Queue Page matching `apple_music_queue_live.png`
        queueContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val queuePillsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(32), dp(10), dp(32), dp(14))
        }

        fun makeModePill(iconName: String, onClick: () -> Unit): Pair<FrameLayout, HalcyonVectorIconView> {
            val icon = HalcyonVectorIconView(activity, assets, iconName, 38f, 38f)
            val pill = FrameLayout(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(19f)
                    setColor(0x28FFFFFF)
                }
                addView(icon, FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER))
                setOnClickListener { onClick() }
            }
            return pill to icon
        }

        val (shufflePill, shuffleIcon) = makeModePill("nowplaying_shuffle") {
            PlaybackStateStore.toggleShuffle()
        }
        val (repeatPill, repeatIcon) = makeModePill("nowplaying_repeat") {
            PlaybackStateStore.cycleRepeatMode()
        }
        val (autoPlayPill, autoPlayIcon) = makeModePill("nowplaying_autoplay") {
            PlaybackStateStore.cycleRepeatMode()
        }
        queueShufflePill = shufflePill
        queueShuffleIcon = shuffleIcon
        queueRepeatPill = repeatPill
        queueRepeatIcon = repeatIcon
        queueAutoPlayPill = autoPlayPill
        queueAutoPlayIcon = autoPlayIcon

        queuePillsRow.addView(shufflePill, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(12) })
        queuePillsRow.addView(repeatPill, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(12) })
        queuePillsRow.addView(autoPlayPill, LinearLayout.LayoutParams(0, dp(38), 1f))
        queueContainer.addView(
            queuePillsRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val tabsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (tab in QueueTab.values()) {
            val tv = TextView(activity).apply {
                text = tab.label
                typeface = if (tab == activeQueueTab) assets.sfSemibold else assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (tab == activeQueueTab) 16.5f else 15f)
                letterSpacing = 0f
                maxLines = 1
                setTextColor(if (tab == activeQueueTab) 0xF0FFFFFF.toInt() else 0x73FFFFFF)
                setPadding(if (tab == QueueTab.UP_NEXT) 0 else dp(8), dp(4), dp(8), dp(4))
                setOnClickListener { selectQueueTab(tab) }
            }
            queueTabViews[tab] = tv
            tabsRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
        }

        queueTabsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalFadingEdgeEnabled = false
            clipToPadding = false
            setPadding(dp(32), dp(2), dp(32), dp(10))
            addView(tabsRow, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        queueContainer.addView(
            queueTabsScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        queueBreadcrumbBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(32), dp(2), dp(32), dp(8))
        }
        queueBreadcrumbBack = TextView(activity).apply {
            text = "‹ 返回"
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(0xF0FFFFFF.toInt())
            setPadding(dp(10), dp(4), dp(12), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(12f)
                setColor(0x24FFFFFF)
            }
            setOnClickListener { popBrowseLevelIfPossible() }
        }
        queueBreadcrumbPath = TextView(activity).apply {
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(0xAAFFFFFF.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setPadding(dp(10), 0, dp(8), 0)
        }
        queueSearchBtnIcon = HalcyonVectorIconView(activity, assets, "ic_browse_search", 16f, 16f).apply {
            setTint(0xF0FFFFFF.toInt(), 0.88f)
        }
        queueSearchBtn = FrameLayout(activity).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(14f)
                setColor(0x22FFFFFF)
            }
            addView(queueSearchBtnIcon, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
            setOnClickListener { toggleBrowseSearch() }
        }
        queueSortBtnIcon = HalcyonVectorIconView(activity, assets, "ic_browse_sort", 16f, 16f).apply {
            setTint(0xF0FFFFFF.toInt(), 0.88f)
        }
        queueSortBtn = FrameLayout(activity).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(14f)
                setColor(0x22FFFFFF)
            }
            addView(queueSortBtnIcon, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
            setOnClickListener { btn -> toggleBrowseSortPopup(btn) }
        }
        queueBreadcrumbCount = TextView(activity).apply {
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(0x73FFFFFF)
            maxLines = 1
        }
        queueBreadcrumbBar.addView(queueBreadcrumbBack)
        queueBreadcrumbBar.addView(queueBreadcrumbPath, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        queueBreadcrumbBar.addView(
            queueSearchBtn,
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(8) }
        )
        queueBreadcrumbBar.addView(
            queueSortBtn,
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) }
        )
        queueBreadcrumbBar.addView(queueBreadcrumbCount)
        queueContainer.addView(queueBreadcrumbBar)

        val searchLeadingIcon = HalcyonVectorIconView(activity, assets, "ic_browse_search", 15f, 15f).apply {
            setTint(0xFFFFFFFF.toInt(), 0.55f)
        }
        queueSearchInput = EditText(activity).apply {
            hint = "搜索当前列表..."
            setHintTextColor(0x66FFFFFF)
            setTextColor(0xF2FFFFFF.toInt())
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            setPadding(0, 0, dp(4), 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (suppressBrowseSearchEvents) return
                    browseSearchQuery = s?.toString().orEmpty()
                    if (isQueuePage && isBrowseToolTab(activeQueueTab)) {
                        renderCurrentBrowseLevel(restoreScroll = false)
                    }
                }
            })
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboardFrom(v)
                    true
                } else {
                    false
                }
            }
        }
        val searchClearBtn = TextView(activity).apply {
            text = "✕"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0x99FFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                if (queueSearchInput.text?.isNotEmpty() == true) {
                    queueSearchInput.setText("")
                } else {
                    closeBrowseSearch(clearQuery = true)
                }
            }
        }
        queueSearchBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), 0, dp(8), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(10f)
                setColor(0x2C000000)
                setStroke(dp(1).coerceAtLeast(1), 0x22FFFFFF)
            }
            addView(searchLeadingIcon, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(8) })
            addView(queueSearchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(searchClearBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        queueContainer.addView(
            queueSearchBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                marginStart = dp(32)
                marginEnd = dp(32)
                bottomMargin = dp(8)
            }
        )

        queueFeatherWrap = EdgeFeatherFrameLayout(activity, topEdgeDp = 6f, bottomEdgeDp = 16f).apply {
            onTouchObserver = { ev -> queueChromeSwipeTracker.onTouch(ev) }
        }
        queueListView = QueueDragReorderListView(activity).apply {
            divider = null
            dividerHeight = 0
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, 0, 0, dp(14))
            setSelector(android.R.color.transparent)
            dragHandleWidthPx = dp(64)
            canDragPosition = { pos -> queueAdapter.isPositionDraggable(pos) }
            onDragStepMove = { from, to -> queueAdapter.swapRows(from, to) }
            onDragFinished = { startPos, finalPos -> handleQueueDragFinished(startPos, finalPos) }
            adapter = queueAdapter
            setOnItemClickListener { _, view, position, _ ->
                val row = (view?.tag as? QueueRowHolder)?.boundRow
                    ?: queueAdapter.getRow(position)
                    ?: return@setOnItemClickListener
                handleQueueRowClick(row)
            }
        }
        queueEmptyView = TextView(activity).apply {
            text = "待播清单为空"
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(0x73FFFFFF)
            gravity = Gravity.CENTER
            isClickable = true
            visibility = View.GONE
        }
        queueFeatherWrap.addView(
            queueListView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        queueFeatherWrap.addView(
            queueEmptyView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        queueContainer.addView(
            queueFeatherWrap,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        portraitCompactCoverPx = dp(60)
        contentHost = FrameLayout(activity).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(lyricContainer)
            addView(queueContainer)
        }

        isLandscapeMode = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        mountOrientationShell(isLandscapeMode)

        dialog.setContentView(rootView)
        configureDialogWindow()

        rootView.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bar = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                insetLeft = bar.left
                insetTop = bar.top
                insetRight = bar.right
                insetBottom = bar.bottom
            } else {
                @Suppress("DEPRECATION")
                insetLeft = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                insetTop = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                insetRight = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                insetBottom = insets.systemWindowInsetBottom
            }
            applyInsetsToActiveShell()
            insets
        }
    }

    private fun switchOrientationIfNeeded(landscape: Boolean) {
        if (landscape == isLandscapeMode) return
        isLandscapeMode = landscape
        updateCoverVideoActivity()
        dismissMenuSheet()
        mountOrientationShell(landscape)
        applySnapshot(currentSnapshot, forceScroll = true)
    }

    private fun mountOrientationShell(landscape: Boolean) {
        portraitMorphAnimator?.cancel()
        portraitMorphAnimator = null
        heroPlayScaleAnimator?.cancel()
        heroPlayScaleAnimator = null
        portraitMorphListView = null
        portraitMorphUsesCorner = false

        (contentHost.parent as? ViewGroup)?.removeView(contentHost)
        layoutHost.removeAllViews()

        val shell = if (landscape) buildLandscapeShell() else buildPortraitShell()
        activeShell = shell
        adapter.setCompactLandscape(landscape)

        shell.lyricSlot.addView(
            contentHost,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        layoutHost.addView(
            shell.root,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        applyInsetsToActiveShell()
        applySettingsToUi()
        setActivePage(currentPage, animate = false)
        applyCoverAppearance()
    }

    private fun applyInsetsToActiveShell() {
        val shell = activeShell ?: return
        if (isLandscapeMode) {
            shell.insetTarget.setPadding(
                insetLeft + dp(20),
                insetTop,
                insetRight + dp(20),
                insetBottom
            )
        } else {
            val maxHeaderTop = (activity.resources.displayMetrics.heightPixels * 0.25f).toInt()
            val headerTopPx = dp(displaySettings.headerTopDp).coerceAtMost(maxHeaderTop)
            shell.insetTarget.setPadding(
                insetLeft,
                insetTop + headerTopPx,
                insetRight,
                insetBottom
            )
        }
        updateCoverVideoActivity()
    }

    private fun applyLyricViewportPadding(viewportH: Int) {
        val topRatio = displaySettings.focusRatio(isLandscapeMode)
        val bottomRatio = if (isLandscapeMode) 0.65f else 0.56f
        val focusTop = (viewportH * topRatio).toInt().coerceAtLeast(dp(12))
        val focusBottom = (viewportH * bottomRatio).toInt().coerceAtLeast(dp(180))
        lyricListView.setPadding(0, focusTop, 0, focusBottom)
        val padH = if (isLandscapeMode) dp(4) else dp(32)
        val padTop = if (isLandscapeMode) dp(10) else dp(12)
        emptyStateView.setPadding(padH, focusTop + padTop, padH, dp(18))
    }

    private fun applyEmptyStateStyle() {
        val primarySp = (displaySettings.primarySizeSp * displaySettings.fontScalePercent / 100f).coerceIn(10f, 90f)
        emptyStateView.typeface = assets.getSystemTypefaceForWeight(displaySettings.fontWeight)
        emptyStateView.setTextSize(TypedValue.COMPLEX_UNIT_SP, primarySp)
        val hAlign = when (displaySettings.lyricAlign.coerceIn(0, 2)) {
            2 -> Gravity.END
            1 -> Gravity.CENTER_HORIZONTAL
            else -> Gravity.START
        }
        emptyStateView.gravity = Gravity.TOP or hAlign
    }

    /**
     * Unified Portrait stage with a single shared-element Cover & SongHeader (`t = 0` Cover Page
     * smoothly expanding/collapsing into `t = 1` Compact Header for Lyrics / Queue pages).
     */
    private fun buildPortraitShell(): ShellRefs {
        val compactInitPx = portraitCompactCoverPx.takeIf { it > 0 } ?: dp(60)
        val lyricSlot = FrameLayout(activity).apply {
            clipChildren = false
            clipToPadding = false
        }

        // Apple Music Portrait Bottom Chrome (translucent over shared blurred backdrop)
        val chromeBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(10), 0, 0)
            isClickable = false
        }
        chromeBox.addOnLayoutChangeListener { _, _, t, _, b, _, oldT, _, oldB ->
            val ch = b - t
            if (ch > 0 && ch != (oldB - oldT)) {
                portraitChromeHeightPx = ch
                updateQueueListInsets()
            }
        }

        // Corner actions row above seekbar (`translations_button` start 32dp, `vocal_ctrl` end 32dp)
        val cornerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, 0, 0, dp(8))
        }
        val btnCornerTrans = makeCornerTranslateButton().apply {
            setPadding(dp(32), dp(10), dp(10), 0)
        }
        val cornerSpacer = View(activity)
        val btnCornerVocal = makeCornerVocalButton().apply {
            setPadding(dp(10), dp(10), dp(32), 0)
        }
        cornerRow.addView(btnCornerTrans, LinearLayout.LayoutParams(dp(78), dp(46)))
        cornerRow.addView(cornerSpacer, LinearLayout.LayoutParams(0, dp(46), 1f))
        cornerRow.addView(btnCornerVocal, LinearLayout.LayoutParams(dp(78), dp(46)))
        chromeBox.addView(cornerRow)

        val controlsBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            isClickable = true
        }
        controlsBody.addOnLayoutChangeListener { _, _, t, _, b, _, oldT, _, oldB ->
            val bh = b - t
            if (bh > 0 && bh != (oldB - oldT)) {
                portraitControlsBodyHeightPx = bh
                updateQueueListInsets()
                updateBottomFeatherForChrome(animate = false)
                applyPortraitMorphFrame(refreshMarquee = false)
            }
        }

        // Comfortable Apple Music / Halcyon 40dp hit-height SeekBar (`paddingHorizontal 32dp`)
        val seekWrap = FrameLayout(activity).apply {
            setPadding(dp(32), 0, dp(32), 0)
            clipChildren = false
            clipToPadding = false
        }
        val seekBar = HalcyonGlowSeekBar(activity)
        seekWrap.addView(
            seekBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40), Gravity.CENTER_VERTICAL)
        )
        controlsBody.addView(
            seekWrap,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40))
        )

        val timeRow = FrameLayout(activity).apply {
            setPadding(dp(32), 0, dp(32), 0)
        }
        val curTv = makeTimeTextView(Gravity.START)
        val offsetTv = makeOffsetTextView()
        val (chipBox, chipIcon, chipText) = makeQualityInfoChip()
        val totTv = makeTimeTextView(Gravity.END)
        val timeLeft = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        timeLeft.addView(curTv)
        timeLeft.addView(
            offsetTv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            }
        )
        timeRow.addView(timeLeft, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
        timeRow.addView(chipBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        timeRow.addView(totTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))
        controlsBody.addView(timeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)))

        // Transport Controls (`constraint_player_media_controls`: `play_pause 66x66dp` p=11dp, `rewind/ff 68x61dp` p=11dp, gap=40dp)
        val transportRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(18))
        }
        val btnPrev = makeIconButton("ic_nowplaying_rewind", 46f, 39f) {
            revealPortraitChrome()
            PlaybackStateStore.skipPrevious()
        }.apply {
            setPadding(dp(11), dp(11), dp(11), dp(11))
        }
        val btnPlayPause = makeIconButton("ic_nowplaying_play", 44f, 44f) {
            revealPortraitChrome()
            PlaybackStateStore.togglePlayPause()
        }.apply {
            setPadding(dp(11), dp(11), dp(11), dp(11))
        }
        val btnNext = makeIconButton("ic_nowplaying_fforward", 46f, 39f) {
            revealPortraitChrome()
            PlaybackStateStore.skipNext()
        }.apply {
            setPadding(dp(11), dp(11), dp(11), dp(11))
        }
        transportRow.addView(btnPrev, LinearLayout.LayoutParams(dp(68), dp(61)).apply { marginEnd = dp(40) })
        transportRow.addView(btnPlayPause, LinearLayout.LayoutParams(dp(66), dp(66)))
        transportRow.addView(btnNext, LinearLayout.LayoutParams(dp(68), dp(61)).apply { marginStart = dp(40) })
        controlsBody.addView(transportRow)

        // Footer Actions (`constraint_player_media_controls`: padding 16dp, marginBottom 14dp, gap 40dp around center)
        val footerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        }
        val btnFooterLyrics = makeIconButton("ic_nowplaying_lyricson", 28f, 28f) {
            if (isLyricsPage) {
                setActivePage(NowPlayingPage.COVER, animate = true)
            } else {
                setActivePage(NowPlayingPage.LYRICS, animate = true)
            }
        }.apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val btnFooterCast = makeIconButton("ic_nowplaying_fullscreen_cast", 28f, 28f) {
            revealPortraitChrome()
            openSystemMediaOutput()
        }.apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val btnFooterQueue = makeIconButton("ic_nowplaying_queue", 28f, 28f) {
            if (isQueuePage) {
                setActivePage(NowPlayingPage.COVER, animate = true)
            } else {
                setActivePage(NowPlayingPage.QUEUE, animate = true)
            }
        }.apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        footerRow.addView(btnFooterLyrics, LinearLayout.LayoutParams(dp(60), dp(60)).apply { marginEnd = dp(43) })
        footerRow.addView(btnFooterCast, LinearLayout.LayoutParams(dp(60), dp(60)))
        footerRow.addView(btnFooterQueue, LinearLayout.LayoutParams(dp(60), dp(60)).apply { marginStart = dp(43) })
        controlsBody.addView(footerRow)
        chromeBox.addView(controlsBody)

        val sharedMetaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(32), 0, dp(16), 0)
        }
        val songHeader = SynchronizedSongHeaderView(activity, artistBeforeAlbum = false, centered = false).apply {
            setPadding(0, 0, 0, 0)
            setTypography(
                titleSp = displaySettings.titleSizeSp,
                albumSp = displaySettings.albumSizeSp,
                artistSp = displaySettings.artistSizeSp,
                titleTf = assets.getSystemTypefaceForWeight(800),
                secondaryTf = assets.getSystemTypefaceForWeight(700)
            )
            setOnLineClickListeners(
                onTitle = { LyricoLauncher.openSongTags(activity, currentSnapshot) },
                onAlbum = {
                    if (currentSnapshot.album.isNotBlank()) {
                        LyricoLauncher.openAlbumPage(activity, currentSnapshot)
                    }
                },
                onArtist = {
                    if (currentSnapshot.artist.isNotBlank()) {
                        LyricoLauncher.openArtistPage(activity, currentSnapshot)
                    }
                }
            )
        }
        val headerFavBtn = makeHeaderFavoriteButton().apply {
            setPadding(dp(16), dp(14), dp(8), dp(14))
        }
        val headerMoreBtn = makeHeaderMoreButton().apply {
            setPadding(0, dp(14), dp(16), dp(14))
        }
        sharedMetaRow.addView(
            songHeader,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        sharedMetaRow.addView(headerFavBtn, LinearLayout.LayoutParams(dp(52), dp(56)))
        sharedMetaRow.addView(headerMoreBtn, LinearLayout.LayoutParams(dp(44), dp(56)))

        val sharedCoverView = RoundedCoverView(activity, cornerRadiusDp = 12f, elevationDp = 18f, strokeWidthDp = 1.5f).apply {
            pivotX = 0f
            pivotY = 0f
            setOnClickListener { closeNeutronLyricsAndDismiss() }
        }

        val portraitStage = object : FrameLayout(activity) {
            init {
                clipChildren = false
                clipToPadding = false
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                val innerW = (measuredWidth - paddingLeft - paddingRight).coerceAtLeast(0)
                val innerH = (measuredHeight - paddingTop - paddingBottom).coerceAtLeast(0)
                if (innerW > 0 && innerH > 0) {
                    val bodyH = controlsBody.measuredHeight.takeIf { it > 0 }
                        ?: portraitControlsBodyHeightPx.takeIf { it > 0 }
                        ?: dp(248)
                    val metaH = sharedMetaRow.measuredHeight.takeIf { it > 0 } ?: dp(68)
                    val heroRegionH = (innerH - bodyH - metaH - dp(28)).coerceAtLeast(dp(120))
                    val targetFullSide = min(innerW - dp(64), (heroRegionH * 0.90f).toInt()).coerceAtLeast(dp(120))
                    val coverLp = sharedCoverView.layoutParams as FrameLayout.LayoutParams
                    if (coverLp.width != targetFullSide || coverLp.height != targetFullSide ||
                        sharedCoverView.measuredWidth != targetFullSide || sharedCoverView.measuredHeight != targetFullSide
                    ) {
                        coverLp.width = targetFullSide
                        coverLp.height = targetFullSide
                        val spec = MeasureSpec.makeMeasureSpec(targetFullSide, MeasureSpec.EXACTLY)
                        sharedCoverView.measure(spec, spec)
                    }

                    val compactPx = portraitCompactCoverPx.takeIf { it > 0 } ?: dp(60)
                    val compactHeaderH = maxOf(compactPx, metaH)
                    val desiredTopMargin = compactHeaderH + dp(4)
                    val slotLp = lyricSlot.layoutParams as FrameLayout.LayoutParams
                    if (slotLp.topMargin != desiredTopMargin) {
                        slotLp.topMargin = desiredTopMargin
                        val slotWSpec = MeasureSpec.makeMeasureSpec(innerW, MeasureSpec.EXACTLY)
                        val slotHSpec = MeasureSpec.makeMeasureSpec((innerH - desiredTopMargin).coerceAtLeast(1), MeasureSpec.EXACTLY)
                        lyricSlot.measure(slotWSpec, slotHSpec)
                    }
                }
            }

            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                if (controlsBody.height > 0) {
                    portraitControlsBodyHeightPx = controlsBody.height
                }
                applyPortraitMorphFrame(refreshMarquee = portraitMorphAnimator?.isRunning != true)
            }
        }

        // Strict Z-order: content list behind header/controls -> bottom controls -> meta row -> shared cover on top
        portraitStage.addView(
            lyricSlot,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                topMargin = compactInitPx + dp(4)
            }
        )
        portraitStage.addView(
            chromeBox,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
        portraitStage.addView(
            sharedMetaRow,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )
        portraitStage.addView(
            sharedCoverView,
            FrameLayout.LayoutParams(dp(280), dp(280), Gravity.TOP or Gravity.START)
        )

        wireSeekBar(seekBar, curTv, totTv, isPortrait = true)

        return ShellRefs(
            root = portraitStage,
            insetTarget = portraitStage,
            lyricSlot = lyricSlot,
            portraitStage = portraitStage,
            portraitMetaRow = sharedMetaRow,
            portraitControlsBody = controlsBody,
            landscapeLeftCol = null,
            landscapeRightBox = null,
            portraitChromeContainer = chromeBox,
            portraitCornerActions = cornerRow,
            landscapeCornerActions = null,
            coverView = sharedCoverView,
            songHeader = songHeader,
            headerFavoriteBtn = headerFavBtn,
            headerMoreBtn = headerMoreBtn,
            cornerTranslateBtn = btnCornerTrans,
            cornerVocalBtn = btnCornerVocal,
            seekBar = seekBar,
            timeCurrentView = curTv,
            timeOffsetView = offsetTv,
            timeTotalView = totTv,
            qualityChipContainer = chipBox,
            qualityChipIcon = chipIcon,
            qualityChipText = chipText,
            btnPrev = btnPrev,
            btnPlayPause = btnPlayPause,
            btnNext = btnNext,
            footerLyricsBtn = btnFooterLyrics,
            footerAirplayBtn = btnFooterCast,
            footerQueueBtn = btnFooterQueue
        )
    }

    /**
     * Exact Halcyon Landscape Wide Lyrics Layout (`AppleMusicWideLyricsSplit` in `PlayerCoverPage.kt`):
     * Left 40%: Cover + Title/Artist/Actions + GlowSeekBar + Times/QualityChip + Transport + Footer Actions
     * Right 60%: Edge-feathered Apple Music focus lyrics + floating bottom-right corner actions.
     */
    private fun buildLandscapeShell(): ShellRefs {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Left 40% Now-Playing Column
        val leftCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
        }

        val coverView = RoundedCoverView(activity, cornerRadiusDp = 10f, elevationDp = 15f, strokeWidthDp = 2f).apply {
            setOnClickListener { closeNeutronLyricsAndDismiss() }
        }
        val minCoverPx = dp(48)
        val coverSlot = object : FrameLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val availW = MeasureSpec.getSize(widthMeasureSpec)
                val availH = MeasureSpec.getSize(heightMeasureSpec)
                val side = min((availW * 0.86f).toInt(), availH).coerceAtLeast(minCoverPx)
                val spec = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY)
                coverView.measure(spec, spec)
                setMeasuredDimension(availW, availH)
            }

            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                val side = coverView.measuredWidth
                val cx = ((r - l) - side) / 2
                val cy = ((b - t) - side) / 2
                coverView.layout(cx, cy, cx + side, cy + side)
            }
        }
        coverSlot.addView(coverView)
        leftCol.addView(
            coverSlot,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val metaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(8))
        }
        val songHeader = SynchronizedSongHeaderView(activity, artistBeforeAlbum = true, centered = false).apply {
            setTypography(
                titleSp = displaySettings.titleSizeSp,
                albumSp = displaySettings.albumSizeSp,
                artistSp = displaySettings.artistSizeSp,
                titleTf = assets.getSystemTypefaceForWeight(800),
                secondaryTf = assets.getSystemTypefaceForWeight(700)
            )
            setOnLineClickListeners(
                onTitle = { LyricoLauncher.openSongTags(activity, currentSnapshot) },
                onAlbum = {
                    if (currentSnapshot.album.isNotBlank()) {
                        LyricoLauncher.openAlbumPage(activity, currentSnapshot)
                    }
                },
                onArtist = {
                    if (currentSnapshot.artist.isNotBlank()) {
                        LyricoLauncher.openArtistPage(activity, currentSnapshot)
                    }
                }
            )
        }

        val headerFavBtn = makeHeaderFavoriteButton().apply {
            setPadding(dp(8), dp(12), dp(8), dp(12))
        }
        val headerMoreBtn = makeHeaderMoreButton().apply {
            setPadding(0, dp(12), dp(8), dp(12))
        }

        metaRow.addView(
            songHeader,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        )
        metaRow.addView(headerFavBtn, LinearLayout.LayoutParams(dp(44), dp(52)))
        metaRow.addView(headerMoreBtn, LinearLayout.LayoutParams(dp(36), dp(52)))
        leftCol.addView(metaRow)

        val seekBar = HalcyonGlowSeekBar(activity)
        leftCol.addView(
            seekBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40))
        )

        val timeRow = FrameLayout(activity)
        val curTv = makeTimeTextView(Gravity.START)
        val offsetTv = makeOffsetTextView()
        val (chipBox, chipIcon, chipText) = makeQualityInfoChip()
        val totTv = makeTimeTextView(Gravity.END)
        val timeLeft = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        timeLeft.addView(curTv)
        timeLeft.addView(
            offsetTv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            }
        )
        timeRow.addView(timeLeft, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
        timeRow.addView(chipBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        timeRow.addView(totTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))
        leftCol.addView(timeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)))

        val transportRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(2))
        }
        val btnPrev = makeIconButton("ic_nowplaying_rewind", 46f, 39f) {
            PlaybackStateStore.skipPrevious()
        }.apply {
            setPadding(dp(11), dp(11), dp(11), dp(11))
        }
        val btnPlayPause = makeIconButton("ic_nowplaying_play", 44f, 44f) {
            PlaybackStateStore.togglePlayPause()
        }.apply {
            setPadding(dp(11), dp(11), dp(11), dp(11))
        }
        val btnNext = makeIconButton("ic_nowplaying_fforward", 46f, 39f) {
            PlaybackStateStore.skipNext()
        }.apply {
            setPadding(dp(11), dp(11), dp(11), dp(11))
        }
        transportRow.addView(btnPrev, LinearLayout.LayoutParams(0, dp(68), 1f))
        transportRow.addView(btnPlayPause, LinearLayout.LayoutParams(0, dp(68), 1f))
        transportRow.addView(btnNext, LinearLayout.LayoutParams(0, dp(68), 1f))
        leftCol.addView(transportRow)

        val footerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnFooterLyrics = makeIconButton("ic_nowplaying_lyricson", 28f, 28f) {
            if (isLyricsPage) {
                setActivePage(NowPlayingPage.COVER, animate = true)
            } else {
                setActivePage(NowPlayingPage.LYRICS, animate = true)
            }
        }
        val btnFooterCast = makeIconButton("ic_nowplaying_fullscreen_cast", 28f, 28f) {
            openSystemMediaOutput()
        }
        val btnFooterQueue = makeIconButton("ic_nowplaying_queue", 28f, 28f) {
            if (isQueuePage) {
                setActivePage(NowPlayingPage.COVER, animate = true)
            } else {
                setActivePage(NowPlayingPage.QUEUE, animate = true)
            }
        }
        footerRow.addView(btnFooterLyrics, LinearLayout.LayoutParams(0, dp(58), 1f))
        footerRow.addView(btnFooterCast, LinearLayout.LayoutParams(0, dp(58), 1f))
        footerRow.addView(btnFooterQueue, LinearLayout.LayoutParams(0, dp(58), 1f))
        leftCol.addView(footerRow)

        // Right 60% Lyrics Column
        val rightBox = FrameLayout(activity).apply {
            setPadding(dp(20), dp(8), 0, 0)
        }
        val cornerFloat = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, dp(4), dp(12))
        }
        val btnCornerTrans = makeCornerTranslateButton()
        val btnCornerVocal = makeCornerVocalButton()
        cornerFloat.addView(btnCornerTrans, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(10) })
        cornerFloat.addView(btnCornerVocal, LinearLayout.LayoutParams(dp(44), dp(44)))

        rightBox.addView(
            cornerFloat,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
        )

        row.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.40f))
        row.addView(rightBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.60f))

        wireSeekBar(seekBar, curTv, totTv, isPortrait = false)

        return ShellRefs(
            root = row,
            insetTarget = row,
            lyricSlot = rightBox,
            portraitStage = null,
            portraitMetaRow = null,
            portraitControlsBody = null,
            landscapeLeftCol = leftCol,
            landscapeRightBox = rightBox,
            portraitChromeContainer = null,
            portraitCornerActions = null,
            landscapeCornerActions = cornerFloat,
            coverView = coverView,
            songHeader = songHeader,
            headerFavoriteBtn = headerFavBtn,
            headerMoreBtn = headerMoreBtn,
            cornerTranslateBtn = btnCornerTrans,
            cornerVocalBtn = btnCornerVocal,
            seekBar = seekBar,
            timeCurrentView = curTv,
            timeOffsetView = offsetTv,
            timeTotalView = totTv,
            qualityChipContainer = chipBox,
            qualityChipIcon = chipIcon,
            qualityChipText = chipText,
            btnPrev = btnPrev,
            btnPlayPause = btnPlayPause,
            btnNext = btnNext,
            footerLyricsBtn = btnFooterLyrics,
            footerAirplayBtn = btnFooterCast,
            footerQueueBtn = btnFooterQueue
        )
    }

    private fun makeHeaderFavoriteButton(): HalcyonVectorIconView {
        val initial = if (currentSnapshot.isFavorited) "ic_nowplaying_favorited" else "ic_nowplaying_favorite"
        return HalcyonVectorIconView(activity, assets, initial, 28f, 28f).apply {
            setOnClickListener {
                PlaybackStateStore.toggleFavoriteRating()
            }
        }
    }

    private fun makeHeaderMoreButton(): HalcyonVectorIconView {
        return HalcyonVectorIconView(activity, assets, "ic_nowplaying_more", 28f, 28f).apply {
            setOnClickListener {
                if (!isLandscapeMode) revealPortraitChrome()
                showMenuSheet()
            }
        }
    }

    private fun isTranslateBadgeLit(): Boolean {
        val lrc = currentSnapshot.lyrics
        return (lrc.hasTranslation && displaySettings.showTranslation) ||
            (lrc.hasPronunciation && displaySettings.showRoma)
    }

    private fun makeCornerTranslateButton(): HalcyonVectorIconView {
        val initial = if (isTranslateBadgeLit()) {
            "ic_nowplaying_translateon"
        } else {
            "ic_nowplaying_translate"
        }
        return HalcyonVectorIconView(activity, assets, initial, 36f, 36f).apply {
            setOnClickListener { btn ->
                if (!isLandscapeMode) revealPortraitChrome()
                toggleTranslatePopup(btn)
            }
        }
    }

    private fun makeCornerVocalButton(): HalcyonVectorIconView {
        val initial = if (lyricOffsetSeekMode) "ic_nowplaying_vocalon" else "ic_nowplaying_vocal"
        return HalcyonVectorIconView(activity, assets, initial, 36f, 36f).apply {
            setOnClickListener {
                if (!isLandscapeMode) revealPortraitChrome()
                if (!lyricOffsetSeekMode && currentTrackOffsetKey.isBlank()) {
                    Toast.makeText(activity, "当前未播放歌曲", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                lyricOffsetSeekMode = !lyricOffsetSeekMode
                previewSeekFraction = null
                if (lyricOffsetSeekMode) {
                    handler.removeCallbacks(chromeAutoHideRunnable)
                    if (!shownOffsetModeHint) {
                        shownOffsetModeHint = true
                        Toast.makeText(
                            activity,
                            "歌词偏移模式：左滑提前 / 右滑延后（点击毫秒数可归零）",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    if (!isLandscapeMode) scheduleChromeAutoHide()
                }
                applyOffsetSeekModeToShell()
                updateCornerActionStates()
                updateLiveProgressAndHighlight(allowScroll = false)
            }
        }
    }

    private fun updateCornerActionStates() {
        val shell = activeShell ?: return
        shell.cornerTranslateBtn.setDrawable(
            if (isTranslateBadgeLit()) {
                "ic_nowplaying_translateon"
            } else {
                "ic_nowplaying_translate"
            },
            36f,
            36f
        )
        shell.cornerVocalBtn.setDrawable(
            if (lyricOffsetSeekMode) "ic_nowplaying_vocalon" else "ic_nowplaying_vocal",
            36f,
            36f
        )
    }

    private fun toggleTranslatePopup(anchor: View) {
        if (translatePopup != null) {
            dismissTranslatePopup()
        } else {
            showTranslatePopup(anchor)
        }
    }

    private fun dismissTranslatePopup() {
        val p = translatePopup ?: return
        translatePopup = null
        rootView.removeView(p)
        if (!isLandscapeMode) scheduleChromeAutoHide()
    }

    private fun showTranslatePopup(anchor: View) {
        dismissTranslatePopup()
        handler.removeCallbacks(chromeAutoHideRunnable)

        val backdrop = FrameLayout(activity).apply {
            isClickable = true
            setOnClickListener { dismissTranslatePopup() }
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dpF(12f)
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(12f)
                setColor(0xD4000000.toInt())
            }
        }

        val rows = ArrayList<LinearLayout>()
        val labelViews = ArrayList<TextView>()
        val dividers = ArrayList<View>()

        fun addPopupOption(
            label: String,
            iconName: String,
            enabled: Boolean = true,
            showDivider: Boolean = true,
            onLongClick: (() -> Unit)? = null,
            onClick: () -> Unit
        ) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(13), dp(16), dp(13))
                isEnabled = enabled
                isClickable = enabled
                if (enabled) {
                    setOnClickListener {
                        dismissTranslatePopup()
                        onClick()
                    }
                    if (onLongClick != null) {
                        setOnLongClickListener {
                            dismissTranslatePopup()
                            onLongClick()
                            true
                        }
                    }
                }
            }
            val iconView = HalcyonVectorIconView(activity, assets, iconName, 22f, 22f).apply {
                setTint(0xFFFFFFFF.toInt(), if (enabled) 1.0f else 0.42f)
            }
            val labelTv = TextView(activity).apply {
                text = label
                typeface = assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(if (enabled) 0xFFFFFFFF.toInt() else 0x6BFFFFFF.toInt())
                maxLines = 1
                includeFontPadding = false
            }
            row.addView(
                labelTv,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(20)
                }
            )
            row.addView(iconView, LinearLayout.LayoutParams(dp(22), dp(22)))
            card.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            rows.add(row)
            labelViews.add(labelTv)
            if (showDivider) {
                val divH = (activity.resources.displayMetrics.density * 0.5f).roundToInt().coerceAtLeast(1)
                val div = View(activity).apply { setBackgroundColor(0x28FFFFFF) }
                card.addView(div, LinearLayout.LayoutParams(1, divH))
                dividers.add(div)
            }
        }

        val lrc = currentSnapshot.lyrics
        val hasRoma = lrc.hasPronunciation
        val romaActive = hasRoma && displaySettings.showRoma
        addPopupOption(
            label = if (romaActive) "隐藏发音" else "显示发音",
            iconName = if (romaActive) "ic_hide_pronunciation" else "ic_pronunciation",
            enabled = hasRoma
        ) {
            updateDisplaySettings(displaySettings.copy(showRoma = !displaySettings.showRoma))
        }

        val hasTrans = lrc.hasTranslation
        val transActive = hasTrans && displaySettings.showTranslation
        addPopupOption(
            label = if (transActive) "隐藏翻译" else "显示翻译",
            iconName = if (transActive) "ic_hide_translation" else "ic_translation",
            enabled = hasTrans
        ) {
            updateDisplaySettings(displaySettings.copy(showTranslation = !displaySettings.showTranslation))
        }

        val translating = PlaybackStateStore.isAiTranslatingCurrentTrack()
        val hasAi = lrc.hasAiTranslation
        val aiEnabled = lrc.lines.isNotEmpty() || translating
        addPopupOption(
            label = when {
                translating -> "取消 AI 翻译"
                hasAi -> "重新 AI 翻译"
                else -> "AI 翻译"
            },
            iconName = "ic_ai_translate",
            enabled = aiEnabled,
            showDivider = false,
            onLongClick = { showMenuSheet(LyricSettingsSheet.PAGE_AI_TRANSLATE) }
        ) {
            triggerAiTranslationFromUi()
        }

        val cardLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        )
        backdrop.addView(card, cardLp)

        val anchorLoc = IntArray(2)
        val rootLoc = IntArray(2)
        anchor.getLocationInWindow(anchorLoc)
        rootView.getLocationInWindow(rootLoc)
        val anchorLeft = anchorLoc[0] - rootLoc[0]
        val anchorTop = anchorLoc[1] - rootLoc[1]
        val rootW = rootView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
        val rootH = rootView.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels

        card.measure(
            View.MeasureSpec.makeMeasureSpec((rootW - dp(64)).coerceAtLeast(dp(140)), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(rootH, View.MeasureSpec.AT_MOST)
        )
        val compactW = card.measuredWidth.coerceIn(dp(144), dp(196))

        cardLp.width = compactW
        for (r in rows) {
            r.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        for (tv in labelViews) {
            tv.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(20)
            }
        }
        for (div in dividers) {
            div.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, div.layoutParams.height)
        }

        card.measure(
            View.MeasureSpec.makeMeasureSpec(compactW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(rootH, View.MeasureSpec.AT_MOST)
        )
        val cardH = card.measuredHeight

        val visualLeft = anchorLeft + anchor.paddingLeft
        val visualTop = anchorTop + anchor.paddingTop
        val visualBottom = anchorTop + anchor.height - anchor.paddingBottom
        val visualCenterX = visualLeft + (anchor.width - anchor.paddingLeft - anchor.paddingRight) * 0.5f
        val leftPx = visualLeft.coerceIn(dp(16), (rootW - compactW - dp(16)).coerceAtLeast(dp(16)))
        val openBelow = visualBottom + dp(4) + cardH <= rootH - insetBottom - dp(16)
        val topPx = if (openBelow) visualBottom + dp(4) else (visualTop - cardH - dp(8)).coerceAtLeast(insetTop + dp(12))
        cardLp.leftMargin = leftPx
        cardLp.topMargin = topPx
        card.pivotX = (visualCenterX - leftPx).coerceIn(0f, compactW.toFloat())
        card.pivotY = if (openBelow) 0f else cardH.toFloat()
        card.alpha = 0f
        card.scaleX = 0.88f
        card.scaleY = 0.88f

        translatePopup = backdrop
        rootView.addView(backdrop, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(appleMorphInterpolator)
            .start()
    }

    private fun triggerAiTranslationFromUi() {
        if (PlaybackStateStore.isAiTranslatingCurrentTrack()) {
            PlaybackStateStore.cancelAiTranslation()
            Toast.makeText(activity, "已取消 AI 翻译", Toast.LENGTH_SHORT).show()
            return
        }
        val lyrics = currentSnapshot.lyrics
        if (lyrics.lines.isEmpty()) {
            Toast.makeText(activity, "当前歌曲暂无歌词", Toast.LENGTH_SHORT).show()
            return
        }
        val aiCfg = AiTranslationConfigStore(activity).load()
        if (!aiCfg.hasAnyEngine) {
            Toast.makeText(activity, "请先配置 AI 接口或启用备用翻译引擎", Toast.LENGTH_SHORT).show()
            showMenuSheet(LyricSettingsSheet.PAGE_AI_TRANSLATE)
            return
        }
        if (!displaySettings.showTranslation) {
            updateDisplaySettings(displaySettings.copy(showTranslation = true))
        }
        val force = lyrics.hasAiTranslation
        Toast.makeText(activity, "正在翻译歌词...", Toast.LENGTH_SHORT).show()
        PlaybackStateStore.triggerAiTranslation(activity, forceRefresh = force) { msg ->
            if (dialog.isShowing) {
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateHeaderFavoriteState(shell: ShellRefs, onBg: Int) {
        val favorited = currentSnapshot.isFavorited
        val iconName = if (favorited) "ic_nowplaying_favorited" else "ic_nowplaying_favorite"
        val tintAlpha = if (favorited) 1.0f else 0.92f
        shell.headerFavoriteBtn.setDrawable(iconName, 28f, 28f)
        shell.headerFavoriteBtn.setTint(onBg, tintAlpha)
    }

    private fun makeQualityInfoChip(): Triple<LinearLayout, HalcyonVectorIconView, TextView> {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(5f)
                setColor(0x1EFFFFFF)
            }
            setOnClickListener {
                if (!isLandscapeMode) revealPortraitChrome()
                chipShowSource = !chipShowSource
                updateQualityChipText()
            }
        }
        val icon = HalcyonVectorIconView(activity, assets, "ic_nowplaying_lossless", 14f, 9f)
        val tv = TextView(activity).apply {
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0f
            includeFontPadding = false
            maxLines = 1
        }
        box.addView(
            icon,
            LinearLayout.LayoutParams(dp(14), dp(9)).apply { marginEnd = dp(5) }
        )
        box.addView(tv)
        return Triple(box, icon, tv)
    }

    private fun makeTimeTextView(gravityFlags: Int): TextView {
        return TextView(activity).apply {
            text = "0:00"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            letterSpacing = 0f
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            gravity = gravityFlags
        }
    }

    private fun makeOffsetTextView(): TextView {
        return TextView(activity).apply {
            text = "0ms"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0f
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            maxLines = 1
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(5f)
            }
            visibility = View.GONE
            setOnClickListener {
                if (!isLandscapeMode) revealPortraitChrome()
                if (trackOffsetMs != 0) {
                    applyTrackOffsetMs(0, persist = true, allowScroll = false)
                }
            }
        }
    }

    private fun updateOffsetViews(shell: ShellRefs) {
        val show = lyricOffsetSeekMode || trackOffsetMs != 0
        shell.timeOffsetView.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            shell.timeOffsetView.text = formatLyricOffsetMs(trackOffsetMs)
            val palette = activePalette
            val onBg = palette.onBackground
            shell.timeOffsetView.setTextColor(
                HalcyonPalette.withAlpha(
                    onBg,
                    when {
                        lyricOffsetSeekMode && trackOffsetMs != 0 -> 0.96f
                        lyricOffsetSeekMode -> 0.85f
                        else -> 0.68f
                    }
                )
            )
            (shell.timeOffsetView.background as? GradientDrawable)?.setColor(
                when {
                    lyricOffsetSeekMode && trackOffsetMs != 0 -> HalcyonPalette.withAlpha(palette.accent, 0.34f)
                    lyricOffsetSeekMode -> 0x26FFFFFF
                    else -> 0x1AFFFFFF
                }
            )
        }
    }

    private fun makeIconButton(
        drawableName: String,
        wDp: Float,
        hDp: Float,
        onClick: () -> Unit
    ): HalcyonVectorIconView {
        return HalcyonVectorIconView(activity, assets, drawableName, wDp, hDp).apply {
            setOnClickListener { onClick() }
        }
    }

    private fun wireSeekBar(
        bar: HalcyonGlowSeekBar,
        timeCurrentView: TextView,
        timeRemainingView: TextView,
        isPortrait: Boolean
    ) {
        bar.onTouchActivity = {
            if (isPortrait) revealPortraitChrome()
        }
        bar.onSeekPreview = { fraction ->
            previewSeekFraction = fraction
            if (fraction != null) {
                if (lyricOffsetSeekMode) {
                    clearManualScrollLock()
                    applyTrackOffsetMs(
                        fractionToLyricOffsetMs(fraction),
                        persist = false,
                        allowScroll = false
                    )
                } else {
                    val previewMs = (currentSnapshot.durationMs * fraction).toLong()
                    val remMs = (currentSnapshot.durationMs - previewMs).coerceAtLeast(0L)
                    timeCurrentView.text = formatTime(previewMs)
                    timeRemainingView.text = "-${formatTime(remMs)}"
                }
            } else {
                if (lyricOffsetSeekMode) {
                    activeShell?.seekBar?.setProgressFraction(lyricOffsetMsToFraction(trackOffsetMs))
                }
            }
        }
        bar.onSeekCommit = { fraction ->
            previewSeekFraction = null
            if (lyricOffsetSeekMode) {
                clearManualScrollLock()
                applyTrackOffsetMs(
                    fractionToLyricOffsetMs(fraction),
                    persist = true,
                    allowScroll = false
                )
            } else {
                clearManualScrollLock()
                PlaybackStateStore.seekTo(
                    (currentSnapshot.durationMs * fraction).toLong().coerceAtLeast(0L)
                )
            }
            if (isPortrait) scheduleChromeAutoHide()
        }
    }

    private fun applyOffsetSeekModeToShell() {
        val shell = activeShell ?: return
        shell.seekBar.setOffsetMode(lyricOffsetSeekMode)
        updateOffsetViews(shell)
        if (lyricOffsetSeekMode) {
            shell.seekBar.setProgressFraction(lyricOffsetMsToFraction(trackOffsetMs))
        } else {
            val durMs = currentSnapshot.durationMs
            val posMs = currentSnapshot.estimatedPositionMs(SystemClock.elapsedRealtime())
            val fraction = if (durMs > 0L) {
                (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            shell.seekBar.setProgressFraction(fraction)
        }
    }

    private fun applyTrackOffsetMs(newOffsetMs: Int, persist: Boolean, allowScroll: Boolean) {
        val clamped = newOffsetMs.coerceIn(-5000, 5000)
        val changed = trackOffsetMs != clamped
        trackOffsetMs = clamped
        if (persist && currentTrackOffsetKey.isNotBlank()) {
            settingsStore.setTrackOffsetMs(currentTrackOffsetKey, clamped)
        }
        if (currentTrackOffsetKey.isNotBlank()) {
            // Mirror the offset into the ColorOS lyricInfo timeline in real time.
            PlaybackStateStore.updateActiveLyricOffset(currentTrackOffsetKey, clamped)
        }
        activeShell?.let { shell ->
            updateOffsetViews(shell)
            if (lyricOffsetSeekMode) {
                shell.seekBar.setProgressFraction(lyricOffsetMsToFraction(clamped))
            }
        }
        if (changed) {
            updateLiveProgressAndHighlight(allowScroll = allowScroll)
        }
    }

    private fun revealPortraitChrome() {
        if (isLandscapeMode) return
        portraitChromeGeneration++
        setPortraitChromeVisible(true, animate = true)
        scheduleChromeAutoHide()
    }

    private fun scheduleChromeAutoHide() {
        handler.removeCallbacks(chromeAutoHideRunnable)
        if (!lyricOffsetSeekMode && !isLandscapeMode && isLyricsPage && dialog.isShowing && settingsSheet == null && translatePopup == null && previewSeekFraction == null) {
            handler.postDelayed(chromeAutoHideRunnable, 4200L)
        }
    }

    private fun updateBottomFeatherForChrome(animate: Boolean) {
        if (isLandscapeMode) {
            lyricContainer.setBottomClearZone(0f, 16f, false)
            queueFeatherWrap.setBottomClearZone(0f, 16f, false)
            return
        }
        val baseControlsH = portraitControlsBodyHeightPx.takeIf { it > 0 } ?: dp(248)
        val clearPx = if (portraitChromeVisible) (baseControlsH - dp(4)).coerceAtLeast(dp(180)).toFloat() else 0f
        lyricContainer.setBottomClearZone(
            clearPx = clearPx,
            featherDp = if (portraitChromeVisible) 42f else 16f,
            animate = animate
        )
        queueFeatherWrap.setBottomClearZone(
            clearPx = clearPx,
            featherDp = if (portraitChromeVisible) 34f else 16f,
            animate = animate
        )
    }

    private fun setPortraitChromeVisible(visible: Boolean, animate: Boolean) {
        portraitChromeVisible = visible
        val shell = activeShell ?: return
        val chrome = shell.portraitChromeContainer ?: return

        updateBottomFeatherForChrome(animate)

        chrome.animate().cancel()
        val slideOffset = dpF(36f)
        if (visible) {
            if (chrome.visibility != View.VISIBLE) {
                chrome.alpha = if (animate) 0f else 1f
                chrome.translationY = if (animate) slideOffset else 0f
                chrome.visibility = View.VISIBLE
            }
            if (animate) {
                chrome.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(220L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            } else {
                chrome.alpha = 1f
                chrome.translationY = 0f
            }
        } else {
            if (animate && chrome.visibility == View.VISIBLE) {
                chrome.animate()
                    .alpha(0f)
                    .translationY(slideOffset)
                    .setDuration(220L)
                    .setInterpolator(DecelerateInterpolator())
                    .withEndAction {
                        if (!portraitChromeVisible) {
                            chrome.visibility = View.GONE
                            chrome.translationY = 0f
                        }
                    }
                    .start()
            } else {
                chrome.alpha = 0f
                chrome.translationY = 0f
                chrome.visibility = View.GONE
            }
        }
    }

    private fun showMenuSheet(initialPage: String = "main") {
        dismissTranslatePopup()
        if (settingsSheet != null) return
        handler.removeCallbacks(chromeAutoHideRunnable)

        val offsetKey = currentTrackOffsetKey
        val sheet = LyricSettingsSheet(
            activity = activity,
            assets = assets,
            initialSettings = displaySettings,
            initialOffsetMs = trackOffsetMs,
            offsetEnabled = offsetKey.isNotBlank(),
            accentColor = albumPalette.accent,
            bottomInsetPx = insetBottom,
            isLandscape = isLandscapeMode,
            onSettingsChanged = { next ->
                updateDisplaySettings(next)
            },
            onOffsetChanged = { newOffset ->
                applyTrackOffsetMs(newOffset, persist = true, allowScroll = true)
            },
            onResetDefaults = {
                val reset = settingsStore.resetDefaults()
                displaySettings = reset
                applySettingsToUi(scrollAnchorChanged = true)
                reset
            },
            onSwitchToOriginalNeutron = {
                dismissMenuSheet()
                switchToOriginalNeutronLyrics()
            },
            onExitLyrics = {
                dismissMenuSheet()
                closeNeutronLyricsAndDismiss()
            },
            onDismissRequest = { dismissMenuSheet() },
            initialPage = initialPage,
            onTriggerAiTranslate = {
                dismissMenuSheet()
                triggerAiTranslationFromUi()
            }
        )
        settingsSheet = sheet
        rootView.addView(
            sheet.view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    private fun dismissMenuSheet() {
        val sheet = settingsSheet ?: return
        settingsSheet = null
        rootView.removeView(sheet.view)
        if (!isLandscapeMode) scheduleChromeAutoHide()
    }

    private fun clearManualScrollLock() {
        handler.removeCallbacks(blurResumeRunnable)
        handler.removeCallbacks(recenterRunnable)
        isManualScrolling = false
        userScrollingUntilMs = 0L
        if (keepLinesSharp) {
            keepLinesSharp = false
            adapter.setKeepLinesSharp(false)
        }
    }

    private fun currentTargetFocusAdapterPos(): Int {
        val interlude = adapter.currentInterlude()
        if (interlude != null) return interlude.nextLineIndex
        return activeLineIndex
    }

    private fun updateDisplaySettings(next: LyricDisplaySettings) {
        val prev = displaySettings
        if (prev == next) return
        displaySettings = next
        settingsStore.save(next)
        val anchorChanged = prev.portraitLyricPosition != next.portraitLyricPosition ||
            prev.landscapeLyricPosition != next.landscapeLyricPosition ||
            prev.headerTopDp != next.headerTopDp
        applySettingsToUi(scrollAnchorChanged = anchorChanged)
    }

    private fun applySettingsToUi(scrollAnchorChanged: Boolean = false) {
        videoCover.setEnabled(displaySettings.videoCover)
        val shell = activeShell
        val titleTf = assets.getSystemTypefaceForWeight(800)
        val secondaryTf = assets.getSystemTypefaceForWeight(700)
        if (shell != null) {
            shell.songHeader.setTypography(
                titleSp = displaySettings.titleSizeSp,
                albumSp = displaySettings.albumSizeSp,
                artistSp = displaySettings.artistSizeSp,
                titleTf = titleTf,
                secondaryTf = secondaryTf
            )
            updatePortraitHeaderMetrics(shell)
        }
        applyInsetsToActiveShell()
        applyEmptyStateStyle()
        val vh = lyricListView.height.takeIf { it > 0 } ?: lyricContainer.height
        if (vh > 0) {
            applyLyricViewportPadding(vh)
        }
        applyPerspectiveTransform()
        applyKeepScreenOnFlag()
        applyFullscreenFlag()
        applyHdrWindow()
        applyBackdropSettings()
        updateCornerActionStates()
        adapter.updateDisplaySettings(displaySettings, hdrHelper.gain)
        if (scrollAnchorChanged && dialog.isShowing && !isManualScrolling) {
            lyricListView.post {
                val pos = currentTargetFocusAdapterPos()
                if (pos >= 0 && dialog.isShowing && !isManualScrolling) {
                    scrollToLineAnchored(pos, smooth = false)
                }
            }
        }
    }

    private fun updatePortraitHeaderMetrics(shell: ShellRefs) {
        if (isLandscapeMode) return
        val hasAlbum = currentSnapshot.album.isNotBlank()
        val spScale = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, activity.resources.displayMetrics)
        val targetCoverPx = (
            (
                displaySettings.titleSizeSp * 1.2f +
                    (if (hasAlbum) displaySettings.albumSizeSp * 1.3f else 0f) +
                    displaySettings.artistSizeSp * 1.3f
                ) * spScale + dp(8)
            ).roundToInt().coerceIn(dp(60), dp(112))
        if (portraitCompactCoverPx != targetCoverPx) {
            portraitCompactCoverPx = targetCoverPx
            shell.portraitStage?.requestLayout()
            applyPortraitMorphFrame(refreshMarquee = portraitMorphAnimator?.isRunning != true)
        }
    }

    private fun applyBackdropSettings() {
        val mode = displaySettings.backgroundMode
        backdropView.applySettings(
            mode = mode,
            flow = displaySettings.flowEnabled,
            appleSpeed = displaySettings.appleFlowSpeed,
            appleBlur = displaySettings.appleFlowBlur,
            bSpeed = displaySettings.beautifulSpeed,
            bBlur = displaySettings.beautifulBlur,
            bBrightness = displaySettings.beautifulBrightness
        )
        videoBackdropView.setLowerBackdropAlpha(if (mode == 0 || mode == 1) 0.86f else 1f)
    }

    private fun applyPerspectiveTransform() {
        val target = lyricContainer
        if (displaySettings.perspective) {
            val w = target.width.toFloat()
            val h = target.height.toFloat()
            if (w > 0f && h > 0f) {
                target.pivotX = w * 0.5f
                target.pivotY = h * 0.5f
            }
            target.cameraDistance = 8000f * density
            target.rotationX = displaySettings.perspectiveAngle.toFloat()
            target.scaleX = 0.94f
            target.scaleY = 0.94f
        } else {
            target.rotationX = 0f
            target.scaleX = 1f
            target.scaleY = 1f
        }
    }

    private fun openSystemMediaOutput() {
        runCatching {
            val intent = Intent("com.android.settings.panel.action.MEDIA_OUTPUT").apply {
                putExtra("com.android.settings.panel.extra.PACKAGE_NAME", activity.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        }.onFailure {
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_SOUND_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    private fun switchToOriginalNeutronLyrics() {
        bypassedForCurrentOpen = true
        PlaybackStateStore.setOverlaySessionActive(false)
        dismissDialogOnly()
    }

    private fun applyKeepScreenOnFlag() {
        val w = dialog.window ?: return
        if (displaySettings.keepScreenOn) {
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    @Suppress("DEPRECATION")
    private fun applyFullscreenFlag() {
        val w = dialog.window ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val ctrl = w.insetsController ?: return
                if (displaySettings.fullscreen && isResumed && dialog.isShowing) {
                    ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    ctrl.hide(WindowInsets.Type.statusBars())
                } else {
                    ctrl.show(WindowInsets.Type.statusBars())
                }
            }
        } else {
            if (displaySettings.fullscreen && isResumed && dialog.isShowing) {
                w.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            } else {
                w.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            }
        }
    }

    private fun applyHdrWindow() {
        val enabled = isResumed && dialog.isShowing && displaySettings.hdr
        hdrHelper.apply(
            window = dialog.window,
            activity = activity,
            enabled = enabled,
            ratio = displaySettings.hdrBrightnessPercent / 100f
        )
        adapter.setHdrWindowGain(hdrHelper.gain)
    }

    @Suppress("DEPRECATION")
    private fun configureDialogWindow() {
        val w = dialog.window ?: return
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        w.setBackgroundDrawable(ColorDrawable(albumPalette.middle))
        w.setDimAmount(0f)
        w.clearFlags(
            WindowManager.LayoutParams.FLAG_DIM_BEHIND
                or WindowManager.LayoutParams.FLAG_FULLSCREEN
                or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        )
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        w.statusBarColor = Color.TRANSPARENT
        w.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.setDecorFitsSystemWindows(false)
            runCatching {
                w.insetsController?.setSystemBarsAppearance(
                    0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            }
        } else {
            w.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = w.attributes
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            w.attributes = lp
        }
        applyKeepScreenOnFlag()
        applyFullscreenFlag()
        applyHdrWindow()
        w.setWindowAnimations(0)
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        val land = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        handler.post { switchOrientationIfNeeded(land) }
    }

    fun onResume() {
        isResumed = true
        PlaybackStateStore.addListener(this)
        PlaybackStateStore.syncFromService()
        syncDialogVisibility(PlaybackStateStore.isLyricsUiVisible)
        applyFullscreenFlag()
        applyHdrWindow()
        updateSongHeaderMarqueeStates()
    }

    fun onPause() {
        isResumed = false
        updateCoverVideoActivity()
        handler.removeCallbacks(tickerRunnable)
        handler.removeCallbacks(chromeAutoHideRunnable)
        handler.removeCallbacks(blurResumeRunnable)
        handler.removeCallbacks(recenterRunnable)
        waveAnimator.cancelAndReset(lyricListView)
        hdrHelper.release(dialog.window)
        backdropView.setPlaybackActive(active = false, playing = currentSnapshot.isPlaying)
        updateSongHeaderMarqueeStates()
    }

    fun onDestroy() {
        isResumed = false
        portraitMorphAnimator?.cancel()
        portraitMorphAnimator = null
        heroPlayScaleAnimator?.cancel()
        heroPlayScaleAnimator = null
        handler.removeCallbacks(tickerRunnable)
        handler.removeCallbacks(chromeAutoHideRunnable)
        handler.removeCallbacks(blurResumeRunnable)
        handler.removeCallbacks(recenterRunnable)
        waveAnimator.cancelAndReset(lyricListView)
        PlaybackStateStore.removeListener(this)
        hdrHelper.release(dialog.window)
        backdropView.setPlaybackActive(active = false, playing = false)
        videoCover.release()
        dismissDialogOnly()
    }

    override fun onSnapshotChanged(snapshot: PlaybackSnapshot) {
        handler.post {
            applySnapshot(snapshot, forceScroll = false)
        }
    }

    override fun onLyricsScreenStateChanged(open: Boolean) {
        handler.post {
            if (!open) {
                bypassedForCurrentOpen = false
            }
            syncDialogVisibility(open)
        }
    }

    override fun onQueueInvalidated() {
        handler.post {
            if (isQueuePage && activeQueueTab == QueueTab.UP_NEXT) {
                refreshQueueTracks(reloadHistory = false)
            }
        }
    }

    private fun syncDialogVisibility(nativeOpen: Boolean) {
        if (!isResumed || activity.isFinishing || activity.isDestroyed) return
        if (nativeOpen && !bypassedForCurrentOpen) {
            val land = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            switchOrientationIfNeeded(land)
            if (!dialog.isShowing) {
                dialog.show()
                rootView.requestApplyInsets()
                clearManualScrollLock()
                if (!land) {
                    setPortraitChromeVisible(true, animate = false)
                    scheduleChromeAutoHide()
                }
                applySettingsToUi(scrollAnchorChanged = false)
                setActivePage(currentPage, animate = false)
                updateHeroCoverPlayScale(currentSnapshot.isPlaying, animate = false)
                updateLiveProgressAndHighlight(allowScroll = true)
                lyricListView.post {
                    if (dialog.isShowing) {
                        if (lyricListView.height > 0) {
                            applyLyricViewportPadding(lyricListView.height)
                        }
                        applyPerspectiveTransform()
                        updateLiveProgressAndHighlight(allowScroll = true)
                    }
                }
            }
            backdropView.setPlaybackActive(active = true, playing = currentSnapshot.isPlaying)
            updateCoverVideoActivity()
            applyHdrWindow()
            applyFullscreenFlag()
            updateSongHeaderMarqueeStates()
            restartTickerIfNeeded()
        } else {
            dismissDialogOnly()
        }
    }

    private fun dismissDialogOnly() {
        videoCover.setPlaybackRequested(false, playing = false)
        portraitMorphAnimator?.cancel()
        portraitMorphAnimator = null
        heroPlayScaleAnimator?.cancel()
        heroPlayScaleAnimator = null
        portraitMorphListView = null
        portraitMorphUsesCorner = false
        handler.removeCallbacks(tickerRunnable)
        handler.removeCallbacks(chromeAutoHideRunnable)
        handler.removeCallbacks(blurResumeRunnable)
        handler.removeCallbacks(recenterRunnable)
        waveAnimator.cancelAndReset(lyricListView)
        dismissTranslatePopup()
        dismissBrowseSortPopup()
        closeBrowseSearch(clearQuery = true)
        dismissMenuSheet()
        hdrHelper.release(dialog.window)
        backdropView.setPlaybackActive(active = false, playing = currentSnapshot.isPlaying)
        if (dialog.isShowing) {
            runCatching { dialog.dismiss() }
        }
        updateSongHeaderMarqueeStates()
    }

    private fun updateSongHeaderMarqueeStates() {
        activeShell?.songHeader?.setMarqueeActive(isResumed && dialog.isShowing)
    }

    private fun updateCoverVideoActivity() {
        val landscape = isLandscapeMode || rootView.width > rootView.height
        val shell = activeShell
        val stage = shell?.portraitStage
        val metaRow = shell?.portraitMetaRow
        val regionHeight = if (!landscape && currentPage == NowPlayingPage.COVER &&
            portraitMorphProgress == 0f && stage != null && metaRow != null &&
            stage.height > stage.paddingTop + stage.paddingBottom && metaRow.height > 0
        ) {
            // 标题行的位置已含 stage 留白与形变位移，视频本身从全屏 root 顶边起铺。
            (layoutHost.y + stage.y + metaRow.y).toInt().coerceIn(0, rootView.height)
        } else {
            0
        }
        if (regionHeight > 0 || landscape) {
            videoBackdropView.setRegionHeight(regionHeight)
        }
        videoCover.setPlaybackRequested(
            requested = regionHeight > 0 && videoBackdropView.height > 0 &&
                isResumed && dialog.isShowing,
            playing = currentSnapshot.isPlaying,
            releaseImmediately = landscape
        )
    }

    private fun applyCoverAppearance() {
        val video = videoCover.visibleAppearance
        val palette = video?.palette ?: albumPalette
        val usesVideo = video != null
        backdropView.setContent(
            video?.bitmap ?: currentSnapshot.albumArt,
            palette,
            resetFlowFrames = backdropUsesVideo && !usesVideo
        )
        backdropUsesVideo = usesVideo
        activeShell?.let { shell ->
            shell.coverView.visibility = if (videoBackdropView.isVideoVisible) View.INVISIBLE else View.VISIBLE
            applyPaletteToShell(shell, palette)
        }
    }

    private fun onCoverVideoVisibilityChanged() {
        videoCover.updateSeamSampling()
        applyCoverAppearance()
    }

    private fun closeNeutronLyricsAndDismiss() {
        val nativeOpen = HookEntry.isNativeLyricsWidgetOpen() || PlaybackStateStore.isNativeLyricsOpen
        lyricOffsetSeekMode = false
        activeShell?.let { shell ->
            shell.seekBar.setOffsetMode(false)
            updateOffsetViews(shell)
        }
        bypassedForCurrentOpen = false
        PlaybackStateStore.forceCloseOverlay()
        dismissDialogOnly()
        setActivePage(NowPlayingPage.LYRICS, animate = false)
        if (nativeOpen) {
            PlaybackStateStore.closeNativeLyricsIfOpen(activity)
        }
    }

    private fun morphLerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun applyPortraitMorphFrame(refreshMarquee: Boolean) {
        if (isLandscapeMode) return
        val shell = activeShell ?: return
        val stage = shell.portraitStage ?: return
        val metaRow = shell.portraitMetaRow ?: return
        val innerW = stage.width - stage.paddingLeft - stage.paddingRight
        val innerH = stage.height - stage.paddingTop - stage.paddingBottom
        val cover = shell.coverView
        val heroFullSide = cover.width.toFloat()
        if (innerW <= 0 || innerH <= 0 || heroFullSide <= 0f) return

        val t = portraitMorphProgress.coerceIn(0f, 1f)
        val bodyH = (shell.portraitControlsBody?.height?.takeIf { it > 0 }
            ?: portraitControlsBodyHeightPx.takeIf { it > 0 }
            ?: dp(248)).toFloat()
        val metaH = (metaRow.height.takeIf { it > 0 } ?: dp(68)).toFloat()
        val compactSide = portraitCompactCoverPx.toFloat().coerceAtLeast(dpF(60f))
        val compactHeaderH = maxOf(compactSide, metaH)

        // Hero Cover Page geometry (`t = 0f`)
        val heroSide = heroFullSide * currentHeroPlayScale
        val heroMetaY = (innerH - bodyH - metaH - dpF(8f)).coerceAtLeast(compactHeaderH + dpF(8f))
        val heroRegionTop = dpF(8f)
        val heroRegionH = (heroMetaY - dpF(12f) - heroRegionTop).coerceAtLeast(heroSide)
        val heroX = (innerW - heroSide) * 0.5f
        val heroY = heroRegionTop + (heroRegionH - heroSide) * 0.5f

        // Compact Top Header geometry (`t = 1f`)
        val compactX = dpF(32f)
        val compactY = ((compactHeaderH - compactSide) * 0.5f).coerceAtLeast(0f)
        val compactMetaY = ((compactHeaderH - metaH) * 0.5f).coerceAtLeast(0f)
        val compactShiftX = compactSide + dpF(10f)

        val curSide = morphLerp(heroSide, compactSide, t)
        val scale = (curSide / heroFullSide).coerceAtLeast(0.05f)
        cover.pivotX = 0f
        cover.pivotY = 0f
        cover.scaleX = scale
        cover.scaleY = scale
        cover.translationX = morphLerp(heroX, compactX, t)
        cover.translationY = morphLerp(heroY, compactY, t)
        cover.elevation = morphLerp(dpF(18f), dpF(2f), t)
        cover.setCornerRadiusDp(morphLerp(12f, 5f, t) / scale)

        metaRow.translationY = morphLerp(heroMetaY, compactMetaY, t)
        if (t == 0f) updateCoverVideoActivity()
        val curShiftX = compactShiftX * t
        shell.songHeader.translationX = curShiftX
        shell.songHeader.setViewportRightTrimPx(curShiftX, refreshMarquee = refreshMarquee)

        val listView = portraitMorphListView
        if (listView != null) {
            if (portraitMorphOpening) {
                listView.alpha = ((t - 0.16f) / 0.84f).coerceIn(0f, 1f)
                listView.translationY = (1f - t) * dpF(42f)
            } else {
                listView.alpha = ((t - 0.35f) / 0.65f).coerceIn(0f, 1f)
                listView.translationY = (1f - t) * dpF(28f)
            }
        }
        if (portraitMorphUsesCorner) {
            val corner = shell.portraitCornerActions
            if (corner != null) {
                if (portraitMorphOpening) {
                    corner.alpha = ((t - 0.32f) / 0.68f).coerceIn(0f, 1f)
                    corner.translationY = (1f - t) * dpF(14f)
                } else {
                    corner.alpha = ((t - 0.45f) / 0.55f).coerceIn(0f, 1f)
                    corner.translationY = (1f - t) * dpF(12f)
                }
            }
        }
    }

    private fun setActivePage(page: NowPlayingPage, animate: Boolean) {
        dismissTranslatePopup()
        dismissBrowseSortPopup()
        if (page != NowPlayingPage.QUEUE) {
            closeBrowseSearch(clearQuery = true)
        }
        val prevPage = currentPage
        val stateChanged = prevPage != page
        currentPage = page
        updateCoverVideoActivity()
        val shell = activeShell
        if (shell != null) {
            updateFooterPageIcons(shell, activePalette.onBackground)
            shell.landscapeCornerActions?.visibility = if (page == NowPlayingPage.LYRICS) View.VISIBLE else View.GONE

            if (!isLandscapeMode) {
                when (page) {
                    NowPlayingPage.COVER -> {
                        handler.removeCallbacks(chromeAutoHideRunnable)
                        setPortraitChromeVisible(true, animate = stateChanged && animate)
                    }
                    NowPlayingPage.QUEUE -> {
                        handler.removeCallbacks(chromeAutoHideRunnable)
                        setPortraitChromeVisible(true, animate = stateChanged && animate)
                    }
                    NowPlayingPage.LYRICS -> {
                        setPortraitChromeVisible(true, animate = stateChanged && animate)
                        scheduleChromeAutoHide()
                    }
                }
            } else {
                val rootRow = shell.root as? LinearLayout
                val leftCol = shell.landscapeLeftCol
                val rightBox = shell.landscapeRightBox
                if (page == NowPlayingPage.COVER) {
                    rightBox?.visibility = View.GONE
                    rootRow?.gravity = Gravity.CENTER
                    if (leftCol != null) {
                        val availW = rootView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
                        val targetW = (availW * 0.55f).toInt().coerceIn(dp(340), dp(480))
                        leftCol.layoutParams = LinearLayout.LayoutParams(targetW, ViewGroup.LayoutParams.MATCH_PARENT)
                    }
                } else {
                    rightBox?.visibility = View.VISIBLE
                    rootRow?.gravity = Gravity.CENTER_VERTICAL
                    leftCol?.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.40f)
                }
            }
        }

        if (page == NowPlayingPage.QUEUE) {
            updateQueueListInsets()
            refreshQueueTracks()
            updateQueueModeButtons()
        } else {
            updateQueueListInsets()
        }

        if (page == NowPlayingPage.COVER && !isLandscapeMode) {
            updateHeroCoverPlayScale(currentSnapshot.isPlaying, animate = false)
        }
        updateSongHeaderMarqueeStates()

        if (!isLandscapeMode) {
            lyricContainer.animate().cancel()
            queueContainer.animate().cancel()
            shell?.portraitCornerActions?.animate()?.cancel()

            if (!animate || !stateChanged || !dialog.isShowing) {
                portraitMorphAnimator?.cancel()
                portraitMorphAnimator = null
                portraitMorphListView = null
                portraitMorphUsesCorner = false
                portraitMorphProgress = if (page == NowPlayingPage.COVER) 0f else 1f

                lyricContainer.visibility = if (page == NowPlayingPage.LYRICS) View.VISIBLE else View.GONE
                lyricContainer.alpha = 1f
                lyricContainer.translationY = 0f

                queueContainer.visibility = if (page == NowPlayingPage.QUEUE) View.VISIBLE else View.GONE
                queueContainer.alpha = 1f
                queueContainer.translationY = 0f

                shell?.portraitCornerActions?.let { c ->
                    c.visibility = if (page == NowPlayingPage.LYRICS) View.VISIBLE else View.GONE
                    c.alpha = 1f
                    c.translationY = 0f
                }
                applyPortraitMorphFrame(refreshMarquee = true)
                return
            }

            if (page == NowPlayingPage.COVER) {
                // LYRICS / QUEUE -> COVER: shrink list out smoothly as cover expands into center
                portraitMorphAnimator?.cancel()
                val outgoingList = if (prevPage == NowPlayingPage.QUEUE) queueContainer else lyricContainer
                val otherList = if (prevPage == NowPlayingPage.QUEUE) lyricContainer else queueContainer
                otherList.visibility = View.GONE
                otherList.alpha = 1f
                otherList.translationY = 0f
                outgoingList.visibility = View.VISIBLE
                val hadCorner = prevPage == NowPlayingPage.LYRICS
                shell?.portraitCornerActions?.let { c ->
                    if (!hadCorner) {
                        c.visibility = View.GONE
                        c.alpha = 1f
                        c.translationY = 0f
                    }
                }
                portraitMorphListView = outgoingList
                portraitMorphUsesCorner = hadCorner
                portraitMorphOpening = false

                val start = portraitMorphProgress
                portraitMorphAnimator = ValueAnimator.ofFloat(start, 0f).apply {
                    duration = (500L * start).toLong().coerceIn(200L, 500L)
                    interpolator = appleMorphInterpolator
                    var cancelled = false
                    addUpdateListener { anim ->
                        portraitMorphProgress = anim.animatedValue as Float
                        applyPortraitMorphFrame(refreshMarquee = false)
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (!cancelled) {
                                portraitMorphAnimator = null
                                portraitMorphProgress = 0f
                                portraitMorphListView = null
                                portraitMorphUsesCorner = false
                                outgoingList.visibility = View.GONE
                                outgoingList.alpha = 1f
                                outgoingList.translationY = 0f
                                shell?.portraitCornerActions?.let { c ->
                                    c.visibility = View.GONE
                                    c.alpha = 1f
                                    c.translationY = 0f
                                }
                                applyPortraitMorphFrame(refreshMarquee = true)
                            }
                        }
                    })
                    start()
                }
            } else if (portraitMorphProgress < 0.999f) {
                // COVER -> LYRICS / QUEUE: shrink cover cleanly into top header as list glides in
                portraitMorphAnimator?.cancel()
                val targetList = if (page == NowPlayingPage.QUEUE) queueContainer else lyricContainer
                val otherList = if (page == NowPlayingPage.QUEUE) lyricContainer else queueContainer
                otherList.visibility = View.GONE
                otherList.alpha = 1f
                otherList.translationY = 0f
                targetList.visibility = View.VISIBLE
                val showCorner = page == NowPlayingPage.LYRICS
                shell?.portraitCornerActions?.let { c ->
                    c.visibility = if (showCorner) View.VISIBLE else View.GONE
                    c.alpha = if (showCorner) 0f else 1f
                    c.translationY = 0f
                }
                if (page == NowPlayingPage.LYRICS && !isManualScrolling) {
                    val focusPos = currentTargetFocusAdapterPos()
                    if (focusPos >= 0 && lyricListView.height > 0) {
                        scrollToLineAnchored(focusPos, smooth = false)
                    }
                }
                portraitMorphListView = targetList
                portraitMorphUsesCorner = showCorner
                portraitMorphOpening = true
                applyPortraitMorphFrame(refreshMarquee = false)

                val start = portraitMorphProgress
                portraitMorphAnimator = ValueAnimator.ofFloat(start, 1f).apply {
                    duration = (500L * (1f - start)).toLong().coerceIn(200L, 500L)
                    interpolator = appleMorphInterpolator
                    var cancelled = false
                    addUpdateListener { anim ->
                        portraitMorphProgress = anim.animatedValue as Float
                        applyPortraitMorphFrame(refreshMarquee = false)
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (!cancelled) {
                                portraitMorphAnimator = null
                                portraitMorphProgress = 1f
                                portraitMorphListView = null
                                portraitMorphUsesCorner = false
                                targetList.alpha = 1f
                                targetList.translationY = 0f
                                shell?.portraitCornerActions?.let { c ->
                                    c.alpha = 1f
                                    c.translationY = 0f
                                }
                                applyPortraitMorphFrame(refreshMarquee = true)
                            }
                        }
                    })
                    start()
                }
            } else {
                // LYRICS <-> QUEUE at settled top header
                portraitMorphProgress = 1f
                portraitMorphListView = null
                portraitMorphUsesCorner = false
                applyPortraitMorphFrame(refreshMarquee = false)

                val incoming = if (page == NowPlayingPage.QUEUE) queueContainer else lyricContainer
                val outgoing = if (page == NowPlayingPage.QUEUE) lyricContainer else queueContainer
                val shiftPx = dpF(18f)

                if (page == NowPlayingPage.LYRICS && !isManualScrolling) {
                    val focusPos = currentTargetFocusAdapterPos()
                    if (focusPos >= 0 && lyricListView.height > 0) {
                        scrollToLineAnchored(focusPos, smooth = false)
                    }
                }

                incoming.visibility = View.VISIBLE
                incoming.alpha = 0f
                incoming.translationY = shiftPx
                incoming.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(260L)
                    .setInterpolator(appleMorphInterpolator)
                    .start()

                if (outgoing.visibility == View.VISIBLE) {
                    outgoing.animate()
                        .alpha(0f)
                        .translationY(-dpF(14f))
                        .setDuration(200L)
                        .setInterpolator(appleMorphInterpolator)
                        .withEndAction {
                            val expected = if (currentPage == NowPlayingPage.QUEUE) queueContainer else lyricContainer
                            if (outgoing !== expected || currentPage == NowPlayingPage.COVER) {
                                outgoing.visibility = View.GONE
                                outgoing.alpha = 1f
                                outgoing.translationY = 0f
                            }
                        }
                        .start()
                } else {
                    outgoing.visibility = View.GONE
                    outgoing.alpha = 1f
                    outgoing.translationY = 0f
                }

                shell?.portraitCornerActions?.let { c ->
                    if (page == NowPlayingPage.LYRICS) {
                        c.visibility = View.VISIBLE
                        c.alpha = 0f
                        c.translationY = dpF(8f)
                        c.animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(200L)
                            .setInterpolator(appleMorphInterpolator)
                            .start()
                    } else if (c.visibility == View.VISIBLE) {
                        c.animate()
                            .alpha(0f)
                            .setDuration(150L)
                            .setInterpolator(appleMorphInterpolator)
                            .withEndAction {
                                if (currentPage != NowPlayingPage.LYRICS) {
                                    c.visibility = View.GONE
                                    c.alpha = 1f
                                    c.translationY = 0f
                                }
                            }
                            .start()
                    } else {
                        c.visibility = View.GONE
                    }
                }
            }
            return
        }

        // Landscape mode transitions (Left column always holds Cover/Meta/Controls; right slot swaps Lyrics/Queue)
        val targetView: View? = when (page) {
            NowPlayingPage.COVER -> null
            NowPlayingPage.QUEUE -> queueContainer
            NowPlayingPage.LYRICS -> lyricContainer
        }
        val allPages = listOf(lyricContainer, queueContainer)
        for (v in allPages) {
            v.animate().cancel()
        }
        if (!animate || !stateChanged || !dialog.isShowing) {
            for (v in allPages) {
                if (v === targetView) {
                    v.visibility = View.VISIBLE
                    v.alpha = 1f
                    v.translationY = 0f
                } else {
                    v.visibility = View.GONE
                    v.alpha = 1f
                    v.translationY = 0f
                }
            }
            return
        }

        val shiftPx = dpF(16f)
        for (v in allPages) {
            if (v === targetView) {
                v.visibility = View.VISIBLE
                v.alpha = 0f
                v.translationY = shiftPx
                v.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(260L)
                    .setInterpolator(appleMorphInterpolator)
                    .start()
            } else if (v.visibility == View.VISIBLE) {
                v.animate()
                    .alpha(0f)
                    .translationY(-shiftPx)
                    .setDuration(180L)
                    .setInterpolator(appleMorphInterpolator)
                    .withEndAction {
                        val activeTarget: View? = when (currentPage) {
                            NowPlayingPage.COVER -> null
                            NowPlayingPage.QUEUE -> queueContainer
                            NowPlayingPage.LYRICS -> lyricContainer
                        }
                        if (v !== activeTarget) {
                            v.visibility = View.GONE
                            v.alpha = 1f
                            v.translationY = 0f
                        }
                    }
                    .start()
            } else {
                v.visibility = View.GONE
                v.alpha = 1f
                v.translationY = 0f
            }
        }
    }

    private fun updateFooterPageIcons(shell: ShellRefs, onBg: Int) {
        when (currentPage) {
            NowPlayingPage.COVER -> {
                shell.footerLyricsBtn.setDrawable("ic_nowplaying_lyrics", 28f, 28f)
                shell.footerLyricsBtn.setTint(onBg, 0.65f)
                shell.footerQueueBtn.setDrawable("ic_nowplaying_queue", 28f, 28f)
                shell.footerQueueBtn.setTint(onBg, 0.65f)
            }
            NowPlayingPage.QUEUE -> {
                shell.footerLyricsBtn.setDrawable("ic_nowplaying_lyrics", 28f, 28f)
                shell.footerLyricsBtn.setTint(onBg, 0.72f)
                shell.footerQueueBtn.setDrawable("ic_nowplaying_queueon", 28f, 28f)
                shell.footerQueueBtn.setTint(onBg, 0.94f)
            }
            NowPlayingPage.LYRICS -> {
                shell.footerLyricsBtn.setDrawable("ic_nowplaying_lyricson", 28f, 28f)
                shell.footerLyricsBtn.setTint(onBg, 0.94f)
                shell.footerQueueBtn.setDrawable("ic_nowplaying_queue", 28f, 28f)
                shell.footerQueueBtn.setTint(onBg, 0.72f)
            }
        }
        shell.footerAirplayBtn.setTint(onBg, 0.72f)
    }

    private fun isBrowseToolTab(tab: QueueTab): Boolean =
        tab == QueueTab.PLAYLISTS ||
            tab == QueueTab.RATINGS ||
            tab == QueueTab.ARTISTS ||
            tab == QueueTab.GENRES ||
            tab == QueueTab.ALBUMS

    private fun effectiveSortModeForLevel(tab: QueueTab, items: List<LibraryBrowseItem>): BrowseSortMode {
        val chosen = browseSortModes[tab] ?: BrowseSortMode.NEUTRON_DEFAULT
        val hasTracks = items.any { !it.isGroup }
        return if (!hasTracks && chosen.trackOnly) BrowseSortMode.NEUTRON_DEFAULT else chosen
    }

    /** Lazily loads the user-imported chart so the prefs are only touched once. */
    private fun chartDataForTab(): ChartSortData {
        if (!chartLoaded) {
            chartLoaded = true
            chartData = runCatching { chartStore.load() }.getOrNull()
        }
        return chartData ?: ChartSortData.EMPTY
    }

    /** Tracks absent from the chart keep the last non-chart sort the user picked. */
    private fun fallbackSortModeFor(tab: QueueTab): BrowseSortMode {
        val stored = browseFallbackSortModes[tab]
        return if (stored == null || stored.isChart) BrowseSortMode.NEUTRON_DEFAULT else stored
    }

    private fun applyBrowseSortMode(tab: QueueTab, mode: BrowseSortMode) {
        if (!mode.isChart) {
            browseFallbackSortModes[tab] = mode
        }
        browseSortModes[tab] = mode
    }

    private fun hideKeyboardFrom(view: View) {
        runCatching {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    private fun toggleBrowseSearch() {
        dismissBrowseSortPopup()
        if (!isBrowseToolTab(activeQueueTab)) return
        if (browseSearchVisible) {
            closeBrowseSearch(clearQuery = true)
        } else {
            browseSearchVisible = true
            queueSearchBar.visibility = View.VISIBLE
            updateBrowseActionButtons()
            queueSearchInput.requestFocus()
            queueSearchInput.post {
                runCatching {
                    val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(queueSearchInput, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }

    private fun closeBrowseSearch(clearQuery: Boolean) {
        val wasVisible = browseSearchVisible
        val hadQuery = browseSearchQuery.isNotEmpty()
        browseSearchVisible = false
        queueSearchBar.visibility = View.GONE
        hideKeyboardFrom(queueSearchInput)
        if (clearQuery) {
            browseSearchQuery = ""
            if (queueSearchInput.text?.isNotEmpty() == true) {
                suppressBrowseSearchEvents = true
                queueSearchInput.setText("")
                suppressBrowseSearchEvents = false
            }
        }
        if (wasVisible || (clearQuery && hadQuery)) {
            updateBrowseActionButtons()
            if (isQueuePage && isBrowseToolTab(activeQueueTab)) {
                renderCurrentBrowseLevel(restoreScroll = false)
            }
        }
    }

    private fun toggleBrowseSortPopup(anchor: View) {
        if (browseSortPopup != null) {
            dismissBrowseSortPopup()
        } else {
            showBrowseSortPopup(anchor)
        }
    }

    private fun dismissBrowseSortPopup() {
        val p = browseSortPopup ?: return
        browseSortPopup = null
        rootView.removeView(p)
    }

    private fun showBrowseSortPopup(anchor: View) {
        dismissTranslatePopup()
        dismissBrowseSortPopup()
        if (!isBrowseToolTab(activeQueueTab)) return

        val tab = activeQueueTab
        val levelItems = browseStacks[tab]?.peek()?.items.orEmpty()
        val hasTracks = levelItems.isEmpty() || levelItems.any { !it.isGroup }
        val activeSort = effectiveSortModeForLevel(tab, levelItems)
        val modes = BrowseSortMode.values().filter { hasTracks || !it.trackOnly }

        val backdrop = FrameLayout(activity).apply {
            isClickable = true
            setOnClickListener { dismissBrowseSortPopup() }
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dpF(12f)
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(12f)
                setColor(0xD4000000.toInt())
            }
        }
        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        val rows = ArrayList<LinearLayout>(modes.size + 4)
        val labelViews = ArrayList<TextView>(modes.size + 4)
        val dividers = ArrayList<View>(modes.size + 4)
        val divH = (activity.resources.displayMetrics.density * 0.5f).roundToInt().coerceAtLeast(1)

        fun addDivider() {
            val div = View(activity).apply { setBackgroundColor(0x28FFFFFF) }
            listCol.addView(div, LinearLayout.LayoutParams(1, divH))
            dividers.add(div)
        }

        fun addRow(
            label: String,
            selected: Boolean = false,
            dim: Boolean = false,
            clickable: Boolean = true,
            onClick: () -> Unit = {}
        ) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                isClickable = clickable
                if (clickable) setOnClickListener { onClick() }
            }
            val labelTv = TextView(activity).apply {
                text = label
                typeface = if (selected) assets.sfSemibold else assets.sfRegular
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (dim) 13f else 15f)
                setTextColor(
                    when {
                        selected -> 0xFFFFFFFF.toInt()
                        dim -> 0x8CFFFFFF.toInt()
                        else -> 0xFF8FC7FF.toInt()
                    }
                )
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            row.addView(
                labelTv,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            listCol.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            rows.add(row)
            labelViews.add(labelTv)
        }

        modes.forEachIndexed { idx, mode ->
            addRow(mode.labelFor(hasTracks), selected = mode == activeSort) {
                if (mode.isChart && chartDataForTab().isEmpty) {
                    dismissBrowseSortPopup()
                    Toast.makeText(activity, "请先导入榜单 TXT 文件", Toast.LENGTH_SHORT).show()
                    launchChartImport()
                    return@addRow
                }
                dismissBrowseSortPopup()
                applyBrowseSortMode(tab, mode)
                renderCurrentBrowseLevel(restoreScroll = false)
            }
            if (idx < modes.lastIndex) addDivider()
        }

        val chart = chartDataForTab()
        addDivider()
        if (!chart.isEmpty) {
            val chartName = chart.name.ifBlank { "已导入榜单" }
            addRow(
                "榜单：$chartName（${chart.entries.size} 张专辑）",
                dim = true,
                clickable = false
            )
            val fallbackLabel = fallbackSortModeFor(tab).labelFor(true)
            addRow("未收录歌曲按「$fallbackLabel」排在末尾", dim = true, clickable = false)
        }
        addRow(if (chart.isEmpty) "导入榜单 TXT…" else "更换榜单 TXT…") {
            dismissBrowseSortPopup()
            launchChartImport()
        }
        if (!chart.isEmpty) {
            addRow("清除榜单数据") {
                dismissBrowseSortPopup()
                clearImportedChart(tab)
            }
        }

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(
                listCol,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        card.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val cardLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        )
        backdrop.addView(card, cardLp)

        val anchorLoc = IntArray(2)
        val rootLoc = IntArray(2)
        anchor.getLocationInWindow(anchorLoc)
        rootView.getLocationInWindow(rootLoc)
        val anchorLeft = anchorLoc[0] - rootLoc[0]
        val anchorTop = anchorLoc[1] - rootLoc[1]
        val anchorRight = anchorLeft + anchor.width
        val anchorBottom = anchorTop + anchor.height
        val rootW = rootView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
        val rootH = rootView.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels

        card.measure(
            View.MeasureSpec.makeMeasureSpec((rootW - dp(48)).coerceAtLeast(dp(150)), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec((rootH * 0.52f).toInt().coerceAtLeast(dp(180)), View.MeasureSpec.AT_MOST)
        )
        val compactW = card.measuredWidth.coerceIn(dp(168), dp(240))

        cardLp.width = compactW
        (scroll.layoutParams as LinearLayout.LayoutParams).width = ViewGroup.LayoutParams.MATCH_PARENT
        (listCol.layoutParams as FrameLayout.LayoutParams).width = ViewGroup.LayoutParams.MATCH_PARENT
        for (r in rows) {
            r.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        for (tv in labelViews) {
            tv.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(18)
            }
        }
        for (div in dividers) {
            div.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, divH)
        }

        val maxCardH = (rootH * 0.52f).toInt().coerceAtLeast(dp(180))
        card.measure(
            View.MeasureSpec.makeMeasureSpec(compactW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxCardH, View.MeasureSpec.AT_MOST)
        )
        val cardH = card.measuredHeight.coerceAtMost(maxCardH)
        cardLp.height = cardH

        val leftPx = (anchorRight - compactW).coerceIn(dp(16), (rootW - compactW - dp(16)).coerceAtLeast(dp(16)))
        val openBelow = anchorBottom + dp(6) + cardH <= rootH - insetBottom - dp(16)
        val topPx = if (openBelow) {
            anchorBottom + dp(6)
        } else {
            (anchorTop - cardH - dp(8)).coerceAtLeast(insetTop + dp(12))
        }
        cardLp.leftMargin = leftPx
        cardLp.topMargin = topPx
        card.pivotX = (anchorLeft + anchor.width * 0.5f - leftPx).coerceIn(0f, compactW.toFloat())
        card.pivotY = if (openBelow) 0f else cardH.toFloat()
        card.alpha = 0f
        card.scaleX = 0.88f
        card.scaleY = 0.88f

        browseSortPopup = backdrop
        rootView.addView(
            backdrop,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(appleMorphInterpolator)
            .start()
    }

    // --- Imported chart (TXT) sorting -------------------------------------

    private fun launchChartImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        pendingChartImport = true
        runCatching {
            activity.startActivityForResult(
                Intent.createChooser(intent, "选择榜单 TXT 文件"),
                REQ_CHART_IMPORT
            )
        }.onFailure {
            pendingChartImport = false
            Toast.makeText(activity, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearImportedChart(tab: QueueTab) {
        runCatching { chartStore.clear() }
        chartData = ChartSortData.EMPTY
        chartLoaded = true
        browseSortModes[tab] = fallbackSortModeFor(tab)
        Toast.makeText(activity, "已清除榜单数据", Toast.LENGTH_SHORT).show()
        renderCurrentBrowseLevel(restoreScroll = false)
        updateBrowseActionButtons()
    }

    /** Dispatched from the Activity.onActivityResult hook installed by [HookEntry]. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_CHART_IMPORT || !pendingChartImport) return
        pendingChartImport = false
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        val displayName = queryChartDisplayName(uri)
        Thread {
            val bytes = runCatching {
                activity.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            handler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                handleImportedChart(displayName, bytes)
            }
        }.start()
    }

    private fun queryChartDisplayName(uri: Uri): String {
        return runCatching {
            activity.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "榜单.txt"
    }

    private fun handleImportedChart(name: String, bytes: ByteArray?) {
        if (bytes == null || bytes.isEmpty()) {
            Toast.makeText(activity, "读取文件失败", Toast.LENGTH_SHORT).show()
            return
        }
        val text = ChartRankStore.decodeText(bytes)
        val parsed = ChartSortData.parse(name, text)
        if (parsed.isEmpty) {
            Toast.makeText(
                activity,
                "未识别到榜单条目，请使用「1. 歌手 – 专辑 (年份)」格式",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        runCatching { chartStore.save(name, text) }
        chartData = parsed
        chartLoaded = true
        Toast.makeText(activity, "已导入 ${parsed.entries.size} 张专辑", Toast.LENGTH_SHORT).show()
        if (isQueuePage && isBrowseToolTab(activeQueueTab)) {
            renderCurrentBrowseLevel(restoreScroll = false)
            updateBrowseActionButtons()
        }
    }

    private fun updateBrowseActionButtons() {
        val onBg = activePalette.onBackground
        val searchActive = browseSearchVisible || browseSearchQuery.isNotBlank()
        (queueSearchBtn.background as? GradientDrawable)?.setColor(
            if (searchActive) 0xE8FFFFFF.toInt() else 0x22FFFFFF
        )
        queueSearchBtnIcon.setTint(
            if (searchActive) 0xFF1A1A1A.toInt() else onBg,
            if (searchActive) 1.0f else 0.88f
        )

        val levelItems = browseStacks[activeQueueTab]?.peek()?.items.orEmpty()
        val sortActive = isBrowseToolTab(activeQueueTab) &&
            effectiveSortModeForLevel(activeQueueTab, levelItems) != BrowseSortMode.NEUTRON_DEFAULT
        (queueSortBtn.background as? GradientDrawable)?.setColor(
            if (sortActive) 0xE8FFFFFF.toInt() else 0x22FFFFFF
        )
        queueSortBtnIcon.setTint(
            if (sortActive) 0xFF1A1A1A.toInt() else onBg,
            if (sortActive) 1.0f else 0.88f
        )
    }

    private fun selectQueueTab(tab: QueueTab) {
        val tabChanged = activeQueueTab != tab
        if (tabChanged) {
            dismissBrowseSortPopup()
            closeBrowseSearch(clearQuery = true)
            activeQueueTab = tab
            updateQueueHeaderTabStyles()
        }
        when (tab) {
            QueueTab.UP_NEXT, QueueTab.HISTORY -> {
                updateQueueBreadcrumbBar()
                updateDisplayedQueueList()
                if (tab == QueueTab.UP_NEXT && rawQueueItems.isEmpty()) {
                    refreshQueueTracks()
                }
            }
            QueueTab.PLAYLISTS, QueueTab.RATINGS, QueueTab.ARTISTS, QueueTab.GENRES, QueueTab.ALBUMS -> {
                val stack = browseStacks.getOrPut(tab) { ArrayDeque() }
                if (stack.isEmpty()) {
                    val rootLevel = BrowseLevel(tab.label, null)
                    stack.push(rootLevel)
                    loadBrowseLevel(tab, rootLevel)
                } else {
                    renderCurrentBrowseLevel(restoreScroll = true)
                }
            }
        }
    }

    private fun popBrowseLevelIfPossible(): Boolean {
        val tab = activeQueueTab
        if (tab == QueueTab.UP_NEXT || tab == QueueTab.HISTORY) return false
        val stack = browseStacks[tab] ?: return false
        if (stack.size <= 1) return false
        dismissBrowseSortPopup()
        closeBrowseSearch(clearQuery = true)
        stack.pop()
        renderCurrentBrowseLevel(restoreScroll = true)
        return true
    }

    private fun loadBrowseLevel(tab: QueueTab, level: BrowseLevel) {
        val gen = ++browseLoadGen
        queueListView.dragEnabled = false
        queueAdapter.setShowDragHandle(false)
        queueEmptyView.text = "加载中..."
        queueEmptyView.visibility = View.VISIBLE
        queueListView.visibility = View.INVISIBLE
        updateQueueBreadcrumbBar()

        PlaybackStateStore.browseLibraryAsync(tab, level.path) { loaded ->
            handler.post {
                if (gen != browseLoadGen) return@post
                val stack = browseStacks.getOrPut(tab) { ArrayDeque() }
                if (!stack.isEmpty() && stack.peek()?.path == level.path) {
                    val top = stack.pop()
                    stack.push(top.copy(items = loaded))
                }
                if (activeQueueTab == tab) {
                    renderCurrentBrowseLevel(restoreScroll = false)
                }
            }
        }
    }

    private fun renderCurrentBrowseLevel(restoreScroll: Boolean) {
        val stack = browseStacks[activeQueueTab]
        val level = stack?.peek()
        if (level == null) {
            updateQueueBreadcrumbBar()
            queueListView.dragEnabled = false
            queueAdapter.setShowDragHandle(false)
            queueAdapter.submit(emptyList())
            queueEmptyView.text = "暂无内容"
            queueEmptyView.visibility = View.VISIBLE
            queueListView.visibility = View.INVISIBLE
            return
        }
        val useTools = isBrowseToolTab(activeQueueTab)
        val effectiveSort = if (useTools) {
            effectiveSortModeForLevel(activeQueueTab, level.items)
        } else {
            BrowseSortMode.NEUTRON_DEFAULT
        }
        val displayedItems = if (useTools) {
            val chart = if (effectiveSort.isChart) chartDataForTab() else null
            LyricResolver.filterAndSortBrowseItems(
                level.items,
                browseSearchQuery,
                effectiveSort,
                chart,
                fallbackSortModeFor(activeQueueTab)
            )
        } else {
            level.items
        }
        updateQueueBreadcrumbBar(displayedCount = displayedItems.size, totalCount = level.items.size)

        val curGuid = currentSnapshot.guid
        val rows = displayedItems.map { item ->
            if (item.isGroup) {
                QueueDisplayRow.GroupRow(item)
            } else {
                QueueDisplayRow.TrackRow(
                    QueueTrackItem(
                        guid = item.guid,
                        title = item.title,
                        artist = item.subtitle.ifBlank { "Unknown Artist" },
                        album = item.album,
                        filePath = item.filePath,
                        coverPath = item.coverPath,
                        mediaId = item.playMediaId,
                        isCurrent = (item.guid != 0L && item.guid == curGuid),
                        durationSec = item.durationSec,
                        trackNr = item.trackNr,
                        discNr = item.discNr,
                        fileTime = item.fileTime,
                        hasSortMeta = true
                    ),
                    browseItem = item
                )
            }
        }
        val firstLeaf = displayedItems.firstOrNull { !it.isGroup }
        val isLeafSongList = rows.isNotEmpty() && displayedItems.all { !it.isGroup }
        val liveActive = HookEntry.getLiveActiveContainer()
        val matchesActive = firstLeaf != null && liveActive != null &&
            firstLeaf.containerType > 0 &&
            firstLeaf.containerType == liveActive.second &&
            firstLeaf.containerGuid == liveActive.first
        val isFilteredOrSorted = useTools &&
            (browseSearchQuery.isNotBlank() || effectiveSort != BrowseSortMode.NEUTRON_DEFAULT)
        val allowDrag = !isFilteredOrSorted &&
            isLeafSongList &&
            (matchesActive || firstLeaf?.containerType == 2)
        queueListView.dragEnabled = allowDrag
        queueAdapter.setShowDragHandle(allowDrag)
        queueAdapter.submit(rows)
        queueEmptyView.text = if (rows.isEmpty() && useTools && browseSearchQuery.isNotBlank()) {
            "未找到匹配项"
        } else {
            "暂无内容"
        }
        queueEmptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        queueListView.visibility = if (rows.isEmpty()) View.INVISIBLE else View.VISIBLE
        if (restoreScroll && level.scrollIndex > 0) {
            queueListView.post {
                queueListView.setSelectionFromTop(level.scrollIndex, level.scrollTop)
            }
        } else if (!restoreScroll) {
            queueListView.post { queueListView.setSelection(0) }
        }
    }

    private fun updateQueueBreadcrumbBar(
        displayedCount: Int? = null,
        totalCount: Int? = null
    ) {
        val stack = browseStacks[activeQueueTab]
        val isToolTab = isBrowseToolTab(activeQueueTab)
        if (activeQueueTab == QueueTab.UP_NEXT || activeQueueTab == QueueTab.HISTORY || stack == null || stack.isEmpty()) {
            queueBreadcrumbBar.visibility = View.GONE
            queueSearchBtn.visibility = View.GONE
            queueSortBtn.visibility = View.GONE
            if (!isToolTab && browseSearchVisible) {
                closeBrowseSearch(clearQuery = true)
            }
            return
        }
        if (!isToolTab && stack.size <= 1) {
            queueBreadcrumbBar.visibility = View.GONE
            queueSearchBtn.visibility = View.GONE
            queueSortBtn.visibility = View.GONE
            return
        }
        val showBack = stack.size > 1
        queueBreadcrumbBack.visibility = if (showBack) View.VISIBLE else View.GONE
        val levels = stack.toList().asReversed()
        queueBreadcrumbPath.text = if (showBack) levels.joinToString(" / ") { it.title } else ""

        val topItems = stack.peek()?.items.orEmpty()
        val total = totalCount ?: topItems.size
        val shown = displayedCount ?: if (isToolTab && browseSearchQuery.isNotBlank()) {
            LyricResolver.filterAndSortBrowseItems(topItems, browseSearchQuery, BrowseSortMode.NEUTRON_DEFAULT).size
        } else {
            total
        }
        val suffix = if (topItems.isNotEmpty() && topItems.all { !it.isGroup }) "首" else "项"
        queueBreadcrumbCount.text = if (isToolTab && browseSearchQuery.isNotBlank()) {
            "$shown/$total $suffix"
        } else {
            "$total $suffix"
        }
        queueSearchBtn.visibility = if (isToolTab) View.VISIBLE else View.GONE
        queueSortBtn.visibility = if (isToolTab) View.VISIBLE else View.GONE
        queueBreadcrumbBar.visibility = View.VISIBLE
        if (isToolTab) {
            updateBrowseActionButtons()
        }
    }

    private fun handleQueueRowClick(row: QueueDisplayRow) {
        when (row) {
            is QueueDisplayRow.GroupRow -> {
                dismissBrowseSortPopup()
                closeBrowseSearch(clearQuery = true)
                val stack = browseStacks.getOrPut(activeQueueTab) { ArrayDeque() }
                if (!stack.isEmpty()) {
                    val top = stack.pop()
                    val firstIdx = queueListView.firstVisiblePosition
                    val firstTop = queueListView.getChildAt(0)?.top ?: 0
                    stack.push(top.copy(scrollIndex = firstIdx, scrollTop = firstTop))
                }
                val nextLevel = BrowseLevel(row.item.title, row.item.browsePath)
                stack.push(nextLevel)
                loadBrowseLevel(activeQueueTab, nextLevel)
            }
            is QueueDisplayRow.TrackRow -> {
                val bItem = row.browseItem
                if (bItem != null) {
                    PlaybackStateStore.playLibraryTrack(bItem)
                } else {
                    val pool = if (activeQueueTab == QueueTab.HISTORY) rawHistoryItems else rawQueueItems
                    PlaybackStateStore.playQueueTrack(row.item, pool)
                }
            }
        }
    }

    private fun handleQueueDragFinished(startPos: Int, finalPos: Int) {
        val currentRows = queueAdapter.currentRows()
        val movedRow = currentRows.getOrNull(finalPos) as? QueueDisplayRow.TrackRow ?: return
        val trackRows = currentRows.mapNotNull { (it as? QueueDisplayRow.TrackRow)?.item }
        if (trackRows.size < 2) return

        val nextRow = (currentRows.getOrNull(finalPos + 1) as? QueueDisplayRow.TrackRow)?.item
        val prevRow = (currentRows.getOrNull(finalPos - 1) as? QueueDisplayRow.TrackRow)?.item
        val anchor: Pair<Long, Boolean>? = if (activeQueueTab == QueueTab.UP_NEXT) {
            when {
                finalPos == 0 && currentSnapshot.guid != 0L -> currentSnapshot.guid to true
                prevRow != null -> prevRow.guid to true
                nextRow != null -> nextRow.guid to false
                else -> null
            }
        } else {
            when {
                finalPos == 0 && nextRow != null -> nextRow.guid to false
                prevRow != null -> prevRow.guid to true
                nextRow != null -> nextRow.guid to false
                else -> null
            }
        }

        if (activeQueueTab == QueueTab.UP_NEXT) {
            rawQueueItems = trackRows
        } else {
            val stack = browseStacks[activeQueueTab]
            val top = stack?.peek()
            if (stack != null && top != null) {
                val reorderedBrowse = currentRows.mapNotNull { (it as? QueueDisplayRow.TrackRow)?.browseItem }
                if (reorderedBrowse.size == top.items.size) {
                    stack.pop()
                    stack.push(top.copy(items = reorderedBrowse))
                }
            }
        }

        val firstBrowse = movedRow.browseItem
        if (anchor != null) {
            PlaybackStateStore.reorderActiveQueueTrack(
                fromGuid = movedRow.item.guid,
                toGuid = anchor.first,
                placeAfter = anchor.second,
                updatedDisplayOrderGuids = trackRows.map { it.guid },
                pTypeOverride = firstBrowse?.containerType ?: 0,
                pGuidOverride = firstBrowse?.containerGuid ?: 0L
            )
        }
    }

    private fun updateQueueHeaderTabStyles() {
        val onBg = activePalette.onBackground
        for ((tab, tv) in queueTabViews) {
            val active = tab == activeQueueTab
            tv.typeface = if (active) assets.sfSemibold else assets.sfMedium
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (active) 16.5f else 15f)
            tv.setTextColor(HalcyonPalette.withAlpha(onBg, if (active) 0.94f else 0.45f))
            if (active) {
                queueTabsScroll.post {
                    val targetX = (tv.left - (queueTabsScroll.width - tv.width) / 2).coerceAtLeast(0)
                    queueTabsScroll.smoothScrollTo(targetX, 0)
                }
            }
        }
        queueBreadcrumbBack.setTextColor(HalcyonPalette.withAlpha(onBg, 0.92f))
        queueBreadcrumbPath.setTextColor(HalcyonPalette.withAlpha(onBg, 0.70f))
        queueBreadcrumbCount.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        updateBrowseActionButtons()
    }

    private fun updateQueueListInsets() {
        val bottomPad = if (!isLandscapeMode && isQueuePage) {
            val base = portraitControlsBodyHeightPx.takeIf { it > 0 } ?: dp(248)
            (base + dp(12)).coerceAtLeast(dp(180))
        } else {
            dp(14)
        }
        queueListView.setPadding(0, 0, 0, bottomPad)
    }

    private fun updateQueueModeButtons() {
        val shuffleOn = currentSnapshot.shuffleEnabled
        val onBg = activePalette.onBackground
        val activeFill = HalcyonPalette.withAlpha(onBg, 0.94f)
        queueShuffleIcon.setDrawable("nowplaying_shuffle", 38f, 38f)
        (queueShufflePill.background as? GradientDrawable)?.setColor(
            if (shuffleOn) activeFill else 0x28FFFFFF
        )
        queueShuffleIcon.setTint(if (shuffleOn) 0xFF1A1A1A.toInt() else onBg, if (shuffleOn) 1f else 0.94f)

        val repeatMode = currentSnapshot.repeatMode
        val repeatActive = repeatMode != RepeatMode.OFF
        queueRepeatIcon.setDrawable(
            when (repeatMode) {
                RepeatMode.ONE -> "nowplaying_repeatone"
                RepeatMode.ALL, RepeatMode.OFF -> "nowplaying_repeat"
            },
            38f,
            38f
        )
        (queueRepeatPill.background as? GradientDrawable)?.setColor(
            if (repeatActive) activeFill else 0x28FFFFFF
        )
        queueRepeatIcon.setTint(if (repeatActive) 0xFF1A1A1A.toInt() else onBg, if (repeatActive) 1f else 0.94f)

        queueAutoPlayIcon.setDrawable("nowplaying_autoplay", 38f, 38f)
        (queueAutoPlayPill.background as? GradientDrawable)?.setColor(
            if (repeatActive) activeFill else 0x28FFFFFF
        )
        queueAutoPlayIcon.setTint(
            if (repeatActive) 0xFF1A1A1A.toInt() else onBg,
            if (repeatActive) 1f else 0.94f
        )
    }

    private fun refreshQueueTracks(reloadHistory: Boolean = true) {
        val gen = ++queueLoadGen
        PlaybackStateStore.loadQueueAndHistoryAsync(includeHistory = reloadHistory) { loadedQueue, loadedHistory ->
            handler.post {
                if (gen != queueLoadGen) return@post
                rawQueueItems = loadedQueue
                if (loadedHistory != null) {
                    rawHistoryItems = loadedHistory
                }
                when (activeQueueTab) {
                    QueueTab.UP_NEXT, QueueTab.HISTORY -> updateDisplayedQueueList()
                    else -> renderCurrentBrowseLevel(restoreScroll = true)
                }
            }
        }
    }

    private fun updateDisplayedQueueList() {
        when (activeQueueTab) {
            QueueTab.HISTORY -> {
                queueListView.dragEnabled = false
                val hist = rawHistoryItems.filterNot {
                    LyricResolver.isPlaceholderTrackMeta(it.title, it.artist, it.filePath)
                }
                queueAdapter.submit(hist.map { QueueDisplayRow.TrackRow(it) }, showDrag = false)
                queueEmptyView.text = "暂无播放历史"
                queueEmptyView.visibility = if (hist.isEmpty()) View.VISIBLE else View.GONE
                queueListView.visibility = if (hist.isEmpty()) View.INVISIBLE else View.VISIBLE
            }
            QueueTab.UP_NEXT -> {
                val ordered = rawQueueItems
                var nonCur = 0
                for (item in ordered) {
                    if (!item.isCurrent && ++nonCur >= 2) break
                }
                val canDrag = nonCur >= 2
                queueListView.dragEnabled = canDrag
                queueAdapter.submit(ordered.map { QueueDisplayRow.TrackRow(it) }, showDrag = canDrag)
                queueEmptyView.text = "待播清单为空"
                queueEmptyView.visibility = if (ordered.isEmpty()) View.VISIBLE else View.GONE
                queueListView.visibility = if (ordered.isEmpty()) View.INVISIBLE else View.VISIBLE
            }
            else -> renderCurrentBrowseLevel(restoreScroll = true)
        }
    }

    private fun applyPaletteToShell(shell: ShellRefs, p: HalcyonPalette) {
        rootView.setBackgroundColor(p.middle)
        shell.portraitChromeContainer?.background = null
        val onBg = p.onBackground
        shell.songHeader.setContentColor(onBg, albumAlpha = 0.66f)
        shell.timeCurrentView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        shell.timeTotalView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        shell.qualityChipText.setTextColor(HalcyonPalette.withAlpha(onBg, 0.72f))
        shell.qualityChipIcon.setTint(onBg, 0.72f)
        shell.seekBar.setContentColor(onBg)

        updateHeaderFavoriteState(shell, onBg)
        shell.headerMoreBtn.setTint(onBg, 0.94f)
        shell.cornerTranslateBtn.setTint(onBg, 1f)
        shell.cornerVocalBtn.setTint(onBg, 1f)

        shell.btnPrev.setTint(onBg, 0.94f)
        shell.btnPlayPause.setTint(onBg, 0.94f)
        shell.btnNext.setTint(onBg, 0.94f)
        updateFooterPageIcons(shell, onBg)
        updateQueueModeButtons()
        updateQueueHeaderTabStyles()

        emptyStateView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        queueEmptyView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        adapter.setContentColor(onBg)
        queueAdapter.setContentColor(onBg)
        applyOffsetSeekModeToShell()
    }

    private fun updateQualityChipText() {
        val shell = activeShell ?: return
        val lrc = currentSnapshot.lyrics
        val showQuality = !chipShowSource && lrc.qualityLabel.isNotBlank()
        if (showQuality) {
            shell.qualityChipText.text = lrc.qualityLabel
            shell.qualityChipIcon.visibility = if (lrc.isLossless) View.VISIBLE else View.GONE
            shell.qualityChipContainer.visibility = View.VISIBLE
        } else {
            shell.qualityChipText.text = lrc.source
            shell.qualityChipIcon.visibility = View.GONE
            shell.qualityChipContainer.visibility = View.VISIBLE
        }
    }

    private fun updateHeroCoverPlayScale(playing: Boolean, animate: Boolean) {
        val target = if (playing) 1.0f else 0.85f
        val changed = lastHeroPlayingScale != playing
        if (!changed && !animate) return
        lastHeroPlayingScale = playing
        heroPlayScaleAnimator?.cancel()
        heroPlayScaleAnimator = null
        val shouldAnimate = animate && changed && dialog.isShowing && !isLandscapeMode && portraitMorphProgress < 0.99f
        if (shouldAnimate) {
            val start = currentHeroPlayScale
            heroPlayScaleAnimator = ValueAnimator.ofFloat(start, target).apply {
                duration = 360L
                interpolator = appleMorphInterpolator
                var cancelled = false
                addUpdateListener { anim ->
                    currentHeroPlayScale = anim.animatedValue as Float
                    applyPortraitMorphFrame(refreshMarquee = false)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (!cancelled) {
                            heroPlayScaleAnimator = null
                            currentHeroPlayScale = target
                            applyPortraitMorphFrame(refreshMarquee = false)
                        }
                    }
                })
                start()
            }
        } else {
            currentHeroPlayScale = target
            applyPortraitMorphFrame(refreshMarquee = false)
        }
    }

    private fun applySnapshot(snapshot: PlaybackSnapshot, forceScroll: Boolean) {
        val shell = activeShell ?: return
        val trackChanged = snapshot.guid != currentSnapshot.guid || snapshot.title != currentSnapshot.title
        val shuffleChanged = snapshot.shuffleEnabled != currentSnapshot.shuffleEnabled
        val lyricsChanged = snapshot.lyrics !== currentSnapshot.lyrics
        currentSnapshot = snapshot
        val coverChanged = snapshot.albumArt !== lastArtRef || forceScroll
        if (coverChanged) {
            lastArtRef = snapshot.albumArt
            albumPalette = HalcyonPalette.fromCoverBackground(snapshot.albumArt)
        }
        // 先更新静态回退内容，再让旧视频的隐藏回调恢复新曲目的外观。
        videoCover.onTrack(snapshot.guid, snapshot.album, snapshot.artist, snapshot.title)

        val titleDisplay = snapshot.title.ifBlank { "未播放歌曲" }
        val artistDisplay = snapshot.artist.ifBlank { "Neutron Music Player" }
        shell.songHeader.setContent(titleDisplay, snapshot.album, artistDisplay)
        updatePortraitHeaderMetrics(shell)
        updateHeroCoverPlayScale(
            snapshot.isPlaying,
            animate = dialog.isShowing && !isLandscapeMode && portraitMorphProgress < 0.99f
        )
        if (trackChanged) {
            val offsetKey = LyricSettingsStore.trackOffsetKey(snapshot.guid, snapshot.title, snapshot.artist)
            currentTrackOffsetKey = offsetKey
            trackOffsetMs = settingsStore.getTrackOffsetMs(offsetKey)
            PlaybackStateStore.updateActiveLyricOffset(offsetKey, trackOffsetMs)
            updateOffsetViews(shell)
        }
        if (trackChanged && dialog.isShowing) {
            val headerViews = listOf(shell.coverView, shell.songHeader)
            for (v in headerViews) {
                v.animate().cancel()
                v.alpha = 0.40f
                if (isLandscapeMode) {
                    v.scaleX = 0.96f
                    v.scaleY = 0.96f
                    v.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(240L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                } else {
                    v.animate()
                        .alpha(1f)
                        .setDuration(240L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
            }
        }
        shell.btnPlayPause.setDrawable(
            if (snapshot.isPlaying) "ic_nowplaying_pause" else "ic_nowplaying_play",
            44f,
            44f
        )
        val remInitMs = (snapshot.durationMs - snapshot.positionMs).coerceAtLeast(0L)
        shell.timeTotalView.text = "-${formatTime(remInitMs)}"
        updateQualityChipText()
        updateCornerActionStates()
        updateHeaderFavoriteState(shell, activePalette.onBackground)
        updateQueueModeButtons()

        if ((trackChanged || shuffleChanged) && isQueuePage) {
            if (trackChanged) {
                refreshQueueTracks(reloadHistory = true)
            } else if (!PlaybackStateStore.isShuffleTransitionInProgress()) {
                refreshQueueTracks(reloadHistory = false)
            }
        }

        if (coverChanged && !backdropUsesVideo) applyCoverAppearance()
        shell.coverView.setCoverBitmap(snapshot.albumArt, albumPalette.accent)
        updateCoverVideoActivity()

        if (trackChanged || lyricsChanged || forceScroll) {
            if (trackChanged || lyricsChanged) {
                activeLineIndex = -1
                activeFocusAdapterPos = -1
            }
            adapter.submit(
                newItems = snapshot.lyrics.lines,
                active = activeLineIndex,
                playing = snapshot.isPlaying,
                synced = snapshot.lyrics.synced
            )
            emptyStateView.visibility = if (snapshot.lyrics.lines.isEmpty()) View.VISIBLE else View.GONE
            lyricListView.visibility = if (snapshot.lyrics.lines.isEmpty()) View.INVISIBLE else View.VISIBLE
        } else {
            adapter.setPlayingState(snapshot.isPlaying)
        }

        if (isResumed && dialog.isShowing) {
            backdropView.setPlaybackActive(active = true, playing = snapshot.isPlaying)
        }

        updateLiveProgressAndHighlight(allowScroll = trackChanged || lyricsChanged || forceScroll)
        restartTickerIfNeeded()
    }

    private fun restartTickerIfNeeded() {
        handler.removeCallbacks(tickerRunnable)
        if (isResumed && dialog.isShowing && currentSnapshot.isPlaying) {
            val interval = if (currentSnapshot.lyrics.synced &&
                (activeLineIndex >= 0 || adapter.getActiveLineIndices().isNotEmpty() || adapter.hasActiveInterlude())
            ) 16L else 80L
            handler.postDelayed(tickerRunnable, interval)
        }
    }

    private fun updateLiveProgressAndHighlight(allowScroll: Boolean) {
        val shell = activeShell ?: return
        val now = SystemClock.elapsedRealtime()
        val posMs = currentSnapshot.estimatedPositionMs(now)
        val durMs = currentSnapshot.durationMs

        backdropView.updatePlaybackPosition(posMs)

        if (lyricOffsetSeekMode || previewSeekFraction == null) {
            val remMs = (durMs - posMs).coerceAtLeast(0L)
            shell.timeCurrentView.text = formatTime(posMs)
            shell.timeTotalView.text = "-${formatTime(remMs)}"
        }

        if (previewSeekFraction == null) {
            val fraction = if (lyricOffsetSeekMode) {
                lyricOffsetMsToFraction(trackOffsetMs)
            } else if (durMs > 0L) {
                (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            shell.seekBar.setProgressFraction(fraction)
        }

        val lines = currentSnapshot.lyrics.lines
        if (lines.isEmpty() || !currentSnapshot.lyrics.synced) return

        val lyricPosMs = (posMs - trackOffsetMs).coerceAtLeast(0L)
        val endTimes = adapter.getEndTimesMs()
        val targetInterlude = adapter.findActiveInterlude(lyricPosMs)
        val rawLineIdx = PlaybackStateStore.findActiveLineIndex(lines, lyricPosMs, endTimes)
        val visualLineIdx = if (targetInterlude != null) -1 else rawLineIdx
        val activeIndices = computeActiveLineIndices(lines, endTimes, visualLineIdx, lyricPosMs, targetInterlude != null)
        val focusAdapterPos = if (targetInterlude != null) {
            targetInterlude.nextLineIndex
        } else if (rawLineIdx >= 0) {
            var earliestSameTs = rawLineIdx
            while (earliestSameTs > 0 && lines[earliestSameTs - 1].timeMs == lines[rawLineIdx].timeMs) {
                earliestSameTs--
            }
            earliestSameTs
        } else {
            -1
        }

        val focusChanged = focusAdapterPos != activeFocusAdapterPos || adapter.currentInterlude() != targetInterlude
        val activeSetChanged = activeIndices != adapter.getActiveLineIndices()
        activeLineIndex = visualLineIdx
        activeFocusAdapterPos = focusAdapterPos
        adapter.updatePlaybackState(lyricPosMs, visualLineIdx, activeIndices, targetInterlude)

        val shouldAutoScroll = !isManualScrolling && SystemClock.uptimeMillis() >= userScrollingUntilMs
        if (focusChanged) {
            if (dialog.isShowing && focusAdapterPos >= 0 && (allowScroll || shouldAutoScroll)) {
                scrollToLineAnchored(focusAdapterPos, smooth = !allowScroll)
            }
        } else {
            if (!activeSetChanged) {
                dispatchVisibleWordProgress(lyricPosMs, activeIndices, targetInterlude)
            }
            if (allowScroll && dialog.isShowing && focusAdapterPos >= 0 && shouldAutoScroll) {
                scrollToLineAnchored(focusAdapterPos, smooth = false)
            }
        }
    }

    private fun dispatchVisibleWordProgress(posMs: Long, activeIndices: Set<Int>, interlude: LyricInterlude?) {
        val count = lyricListView.childCount
        for (i in 0 until count) {
            val child = lyricListView.getChildAt(i) ?: continue
            val tag = child.tag
            if (tag is InterludeDotsView && interlude != null) {
                tag.updateTime(posMs)
                continue
            }
            val holder = tag as? RowHolder ?: continue
            if (holder.boundLineIndex in activeIndices) {
                if (holder.wordView.visibility == View.VISIBLE) {
                    holder.wordView.updatePlaybackTime(posMs, active = true)
                }
                if (holder.bgWordView.visibility == View.VISIBLE) {
                    holder.bgWordView.updatePlaybackTime(posMs, active = true)
                }
            }
        }
    }

    private fun scrollToLineAnchored(idx: Int, smooth: Boolean) {
        if (idx < 0 || !dialog.isShowing) return
        if (lyricListView.height <= 0) {
            lyricListView.post {
                if (!dialog.isShowing || lyricListView.height <= 0) return@post
                applyLyricViewportPadding(lyricListView.height)
                val target = currentTargetFocusAdapterPos()
                if (target >= 0) {
                    lyricListView.setSelectionFromTop(target, 0)
                }
            }
            return
        }
        if (smooth) {
            val fallbackDelta = if (idx > lyricListView.firstVisiblePosition) dpF(64f) else -dpF(64f)
            waveAnimator.captureBeforeJump(lyricListView)
            lyricListView.setSelectionFromTop(idx, 0)
            waveAnimator.startWaveAfterJump(
                listView = lyricListView,
                activeAdapterPos = idx,
                fallbackJumpDeltaPx = fallbackDelta,
                enabled = true
            )
        } else {
            waveAnimator.cancelAndReset(lyricListView)
            lyricListView.setSelectionFromTop(idx, 0)
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", min, sec)
    }

    /**
     * `lyricon-source`-aligned lyrics adapter supporting word-by-word karaoke, line sweep,
     * Flame/Cone sustain emphasis, roma/pronunciation, backing vocals, duet alignment,
     * breathing 3-dot interludes, progressive non-current DECAL blur, and tap ripple.
     */
    private inner class LyricAdapter : BaseAdapter() {
        private var items: List<LyricLine> = emptyList()
        private var endTimesMs: LongArray = LongArray(0)
        private var interludes: List<LyricInterlude> = emptyList()
        private var activeInterlude: LyricInterlude? = null
        private var activeLineIdx: Int = -1
        private var activeLineIndices: Set<Int> = emptySet()
        private var isSyncedLyrics: Boolean = true
        private var contentColor: Int = Color.WHITE
        private var isPlaying: Boolean = false
        private var sharpLines: Boolean = false
        private var settings: LyricDisplaySettings = displaySettings
        private var hdrWindowGain: Float = 1f
        private var compactLandscape: Boolean = false
        private var currentPosMs: Long = 0L

        fun getEndTimesMs(): LongArray = endTimesMs
        fun getActiveLineIndices(): Set<Int> = activeLineIndices
        fun currentInterlude(): LyricInterlude? = activeInterlude
        fun hasActiveInterlude(): Boolean = activeInterlude != null
        fun findActiveInterlude(posMs: Long): LyricInterlude? = interludes.firstOrNull { it.isActiveAt(posMs) }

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
            items = newItems
            isSyncedLyrics = synced
            endTimesMs = computeLineEndTimes(newItems)
            interludes = if (synced && newItems.isNotEmpty()) computeLyricInterludes(newItems) else emptyList()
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

        fun setKeepLinesSharp(sharp: Boolean) {
            if (sharpLines != sharp) {
                sharpLines = sharp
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
                            PlaybackStateStore.seekAndPlay((targetMs + trackOffsetMs).coerceAtLeast(0L))
                        }
                    }
                }
                return dotsView
            }

            val lineIdx = lineIndexForAdapterPos(position) ?: 0
            val holder: RowHolder
            val root: LyricTouchRippleLayout
            if (convertView is LyricTouchRippleLayout && convertView.tag is RowHolder) {
                root = convertView
                holder = root.tag as RowHolder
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
                root.addView(mainTv, LinearLayout.LayoutParams(matchWrap))
                root.addView(wordView, LinearLayout.LayoutParams(matchWrap))
                root.addView(romaBottomTv, LinearLayout.LayoutParams(matchWrap))
                root.addView(transTv, LinearLayout.LayoutParams(matchWrap))
                root.addView(bgWordView, LinearLayout.LayoutParams(matchWrap))
                root.addView(bgStaticTv, LinearLayout.LayoutParams(matchWrap))
                root.addView(bgTransTv, LinearLayout.LayoutParams(matchWrap))

                holder = RowHolder(
                    romaTop = romaTopTv,
                    main = mainTv,
                    wordView = wordView,
                    romaBottom = romaBottomTv,
                    trans = transTv,
                    bgWordView = bgWordView,
                    bgStatic = bgStaticTv,
                    bgTrans = bgTransTv,
                    boundLineIndex = -1
                )
                root.tag = holder
                root.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
                    val h = v.tag as? RowHolder ?: return@addOnLayoutChangeListener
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
            val endMs = endTimesMs.getOrElse(lineIdx) { line.timeMs + 4000L }
            val isActive = lineIdx in activeLineIndices
            val anchor = anchorAdapterPos()
            val dist = when {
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
                        PlaybackStateStore.seekAndPlay((wordBeginMs + trackOffsetMs).coerceAtLeast(0L))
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

            // Roma / Pronunciation (above or below primary)
            val romaText = line.pronunciation?.takeIf { settings.showRoma && it.isNotBlank() }
            val romaColor = HalcyonPalette.withAlpha(contentColor, if (isActive) 0.78f else 0.62f)
            if (romaText != null && !settings.pronunciationBelow) {
                holder.romaTop.visibility = View.VISIBLE
                holder.romaTop.text = romaText
                holder.romaTop.typeface = secondaryTf
                holder.romaTop.setTextSize(TypedValue.COMPLEX_UNIT_SP, (secondarySp * 0.90f).coerceIn(8f, 44f))
                holder.romaTop.setTextColor(romaColor)
            } else {
                holder.romaTop.visibility = View.GONE
            }
            if (romaText != null && settings.pronunciationBelow) {
                holder.romaBottom.visibility = View.VISIBLE
                holder.romaBottom.text = romaText
                holder.romaBottom.typeface = secondaryTf
                holder.romaBottom.setTextSize(TypedValue.COMPLEX_UNIT_SP, (secondarySp * 0.90f).coerceIn(8f, 44f))
                holder.romaBottom.setTextColor(romaColor)
            } else {
                holder.romaBottom.visibility = View.GONE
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
                sharpLines -> 0.62f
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

            // Exact `lyricon-source` progressive non-current DECAL blur (unblurred on pause & manual scroll)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val shouldBlur = !isActive &&
                    isPlaying &&
                    !sharpLines &&
                    settings.nonCurrentBlurPercent > 0 &&
                    dist >= 2
                if (shouldBlur) {
                    val blurPx = (2 + dist.coerceAtMost(4)) * (settings.nonCurrentBlurPercent / 100f) * density
                    if (blurPx > 0.5f) {
                        root.setRenderEffect(
                            RenderEffect.createBlurEffect(
                                blurPx,
                                blurPx,
                                Shader.TileMode.DECAL
                            )
                        )
                    } else {
                        root.setRenderEffect(null)
                    }
                } else {
                    root.setRenderEffect(null)
                }
            }

            return root
        }
    }

    companion object {
        private const val VIEW_TYPE_LINE = 0
        private const val VIEW_TYPE_INTERLUDE = 1
    }

    private class RowHolder(
        val romaTop: TextView,
        val main: TextView,
        val wordView: LyricWordLineView,
        val romaBottom: TextView,
        val trans: TextView,
        val bgWordView: LyricWordLineView,
        val bgStatic: TextView,
        val bgTrans: TextView,
        var boundLineIndex: Int,
        var pivotMode: Int = 0,
        var lastTargetScale: Float = -1f,
        var lastTargetAlpha: Float = -1f
    )

    private sealed class QueueDisplayRow {
        data class TrackRow(
            val item: QueueTrackItem,
            val browseItem: LibraryBrowseItem? = null
        ) : QueueDisplayRow()

        data class GroupRow(val item: LibraryBrowseItem) : QueueDisplayRow()
    }

    private inner class QueueAdapter : BaseAdapter() {
        private var items: MutableList<QueueDisplayRow> = mutableListOf()
        private var contentColor: Int = Color.WHITE
        private var showDragHandle: Boolean = true

        fun submit(newItems: List<QueueDisplayRow>, showDrag: Boolean = showDragHandle) {
            items = newItems.toMutableList()
            showDragHandle = showDrag
            notifyDataSetChanged()
        }

        fun currentRows(): List<QueueDisplayRow> = items.toList()

        fun setShowDragHandle(show: Boolean) {
            if (showDragHandle != show) {
                showDragHandle = show
                notifyDataSetChanged()
            }
        }

        fun setContentColor(color: Int) {
            if (contentColor != color) {
                contentColor = color
                notifyDataSetChanged()
            }
        }

        fun getRow(position: Int): QueueDisplayRow? = items.getOrNull(position)

        fun isPositionDraggable(position: Int): Boolean {
            val row = items.getOrNull(position) as? QueueDisplayRow.TrackRow ?: return false
            return showDragHandle && !row.item.isCurrent
        }

        fun swapRows(fromPos: Int, toPos: Int) {
            if (fromPos !in items.indices || toPos !in items.indices || fromPos == toPos) return
            Collections.swap(items, fromPos, toPos)
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long {
            return when (val r = items[position]) {
                is QueueDisplayRow.TrackRow -> r.item.guid
                is QueueDisplayRow.GroupRow -> r.item.browsePath.hashCode().toLong()
            }
        }

        private fun groupGlyph(item: LibraryBrowseItem): String {
            return when (item.containerType) {
                2, 19, 20, 27 -> "♫"
                9, 10, 18 -> "📁"
                11 -> "★"
                4 -> "🎤"
                3 -> "◈"
                5 -> "◉"
                else -> "▸"
            }
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: QueueRowHolder
            val rowView: LinearLayout
            if (convertView == null) {
                rowView = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(62)
                    setPadding(dp(32), dp(7), dp(32), dp(7))
                }
                val cover = RoundedCoverView(activity, cornerRadiusDp = 5f, elevationDp = 2f, strokeWidthDp = 1f)
                val groupBadge = TextView(activity).apply {
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dpF(8f)
                        setColor(0x22FFFFFF)
                    }
                    visibility = View.GONE
                }
                val thumbBox = FrameLayout(activity).apply {
                    addView(cover, FrameLayout.LayoutParams(dp(48), dp(48)))
                    addView(groupBadge, FrameLayout.LayoutParams(dp(48), dp(48)))
                }
                val textCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val titleTv = TextView(activity).apply {
                    typeface = assets.sfMedium
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    letterSpacing = 0f
                    includeFontPadding = false
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val artistTv = TextView(activity).apply {
                    typeface = assets.sfRegular
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    letterSpacing = 0f
                    includeFontPadding = false
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }
                textCol.addView(titleTv)
                textCol.addView(artistTv)
                val dragHandle = HalcyonVectorIconView(activity, assets, "ic_nowplaying_drag_handle", 22f, 22f)
                val chevron = TextView(activity).apply {
                    text = "›"
                    typeface = assets.sfRegular
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                    gravity = Gravity.CENTER
                    visibility = View.GONE
                }

                rowView.addView(thumbBox, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) })
                rowView.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
                rowView.addView(dragHandle, LinearLayout.LayoutParams(dp(24), dp(24)))
                rowView.addView(chevron, LinearLayout.LayoutParams(dp(24), dp(24)))

                holder = QueueRowHolder(cover, groupBadge, titleTv, artistTv, dragHandle, chevron, 0L, null)
                rowView.tag = holder
            } else {
                rowView = convertView as LinearLayout
                holder = rowView.tag as QueueRowHolder
            }

            rowView.visibility = if (position == queueListView.draggingPosition) View.INVISIBLE else View.VISIBLE

            val displayRow = items[position]
            holder.boundRow = displayRow

            when (displayRow) {
                is QueueDisplayRow.GroupRow -> {
                    val gItem = displayRow.item
                    holder.boundGuid = gItem.containerGuid
                    val artFile = gItem.iconPath?.takeIf { it.startsWith("/") && File(it).isFile }
                    if (artFile != null) {
                        holder.cover.visibility = View.VISIBLE
                        holder.groupBadge.visibility = View.GONE
                        val thumbKey = gItem.browsePath.hashCode().toLong()
                        holder.boundGuid = thumbKey
                        val cached = LyricResolver.getCachedCoverThumbnail(thumbKey)
                        if (cached != null) {
                            holder.cover.setCoverBitmap(cached, albumPalette.accent)
                        } else {
                            holder.cover.setCoverBitmap(null, albumPalette.accent)
                            val targetPx = dp(48)
                            queueCoverExecutor.execute {
                                if (holder.boundGuid != thumbKey) return@execute
                                val dummy = QueueTrackItem(thumbKey, gItem.title, gItem.subtitle, "", coverPath = artFile)
                                val bmp = LyricResolver.loadCoverThumbnail(dummy, targetPx)
                                if (bmp != null) {
                                    handler.post {
                                        if (holder.boundGuid == thumbKey) {
                                            holder.cover.setCoverBitmap(bmp, albumPalette.accent)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        holder.cover.visibility = View.GONE
                        holder.groupBadge.visibility = View.VISIBLE
                        holder.groupBadge.text = groupGlyph(gItem)
                        holder.groupBadge.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.88f))
                    }

                    holder.title.text = gItem.title
                    holder.title.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.94f))
                    if (gItem.subtitle.isNotBlank()) {
                        holder.artist.visibility = View.VISIBLE
                        holder.artist.text = gItem.subtitle
                        holder.artist.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.45f))
                    } else {
                        holder.artist.visibility = View.GONE
                    }
                    holder.dragHandle.visibility = View.GONE
                    holder.chevron.visibility = View.VISIBLE
                    holder.chevron.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.45f))
                    rowView.setBackgroundColor(Color.TRANSPARENT)
                }
                is QueueDisplayRow.TrackRow -> {
                    val item = displayRow.item
                    holder.boundGuid = item.guid
                    holder.cover.visibility = View.VISIBLE
                    holder.groupBadge.visibility = View.GONE
                    holder.title.text = item.title
                    holder.artist.visibility = View.VISIBLE
                    holder.artist.text = LyricResolver.formatTrackSubtitle(item.artist, item.album)
                    holder.title.setTextColor(
                        HalcyonPalette.withAlpha(contentColor, if (item.isCurrent) 1.0f else 0.94f)
                    )
                    holder.artist.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.45f))
                    holder.chevron.visibility = View.GONE

                    val canDragThis = showDragHandle && !item.isCurrent
                    holder.dragHandle.visibility = if (canDragThis) View.VISIBLE else View.GONE
                    if (canDragThis) {
                        holder.dragHandle.setTint(contentColor, 0.32f)
                    }

                    rowView.setBackgroundColor(if (item.isCurrent) 0x16FFFFFF else Color.TRANSPARENT)

                    val cached = LyricResolver.getCachedCoverThumbnail(item.guid)
                    if (cached != null) {
                        holder.cover.setCoverBitmap(cached, albumPalette.accent)
                    } else {
                        holder.cover.setCoverBitmap(null, albumPalette.accent)
                        if (!item.coverPath.isNullOrBlank() || !item.filePath.isNullOrBlank()) {
                            val targetGuid = item.guid
                            val targetPx = dp(48)
                            queueCoverExecutor.execute {
                                if (holder.boundGuid != targetGuid) return@execute
                                val bmp = LyricResolver.loadCoverThumbnail(item, targetPx)
                                if (bmp != null) {
                                    handler.post {
                                        if (holder.boundGuid == targetGuid) {
                                            holder.cover.setCoverBitmap(bmp, albumPalette.accent)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return rowView
        }
    }

    private class QueueRowHolder(
        val cover: RoundedCoverView,
        val groupBadge: TextView,
        val title: TextView,
        val artist: TextView,
        val dragHandle: HalcyonVectorIconView,
        val chevron: TextView,
        var boundGuid: Long,
        var boundRow: QueueDisplayRow?
    )
}
