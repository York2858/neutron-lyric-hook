package io.github.neutronlyrichook

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.PaintDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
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
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import de.robv.android.xposed.XposedHelpers
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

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

    private val dialog: Dialog
    private val rootView: FrameLayout
    private val backdropView: HalcyonFlowBackdropView
    private val layoutHost: FrameLayout
    private var menuSheetOverlay: FrameLayout? = null

    // Shared viewport seamlessly hosting Lyrics & Apple Music Queue pages
    private val contentHost: FrameLayout
    private val lyricContainer: EdgeFeatherFrameLayout
    private val lyricListView: ListView
    private val emptyStateView: TextView
    private val adapter = LyricAdapter()

    // Apple Music Queue page matching `apple_music_queue_live.png` & `am_motion.mp4`
    private val queueContainer: LinearLayout
    private val queueShufflePill: FrameLayout
    private val queueShuffleIcon: HalcyonVectorIconView
    private val queueRepeatPill: FrameLayout
    private val queueRepeatIcon: HalcyonVectorIconView
    private val queueAutoPlayPill: FrameLayout
    private val queueAutoPlayIcon: HalcyonVectorIconView
    private val queueHeaderTitle: TextView
    private val queueHistoryTab: TextView
    private val queueModeStatusBadge: TextView
    private val queueListView: ListView
    private val queueEmptyView: TextView
    private val queueAdapter = QueueAdapter()
    private val queueCoverExecutor = Executors.newFixedThreadPool(2)
    private var showQueuePage = false
    private var showHistoryTab = false
    private var rawQueueItems: List<QueueTrackItem> = emptyList()
    private var rawHistoryItems: List<QueueTrackItem> = emptyList()
    private var queueLoadGen: Long = 0L
    private var portraitChromeHeightPx = 0

    private var activeShell: ShellRefs? = null

    private var currentSnapshot: PlaybackSnapshot = PlaybackSnapshot()
    private var currentPalette: HalcyonPalette = HalcyonPalette.Default
    private var lastArtRef: Bitmap? = null
    private var activeLineIndex = -1
    private var userScrollingUntilMs = 0L
    private var previewSeekFraction: Float? = null
    private var isResumed = false
    private var bypassedForCurrentOpen = false
    private var isLandscapeMode = false

    // Halcyon Lyrics preferences state
    private var showTranslation = true
    private var keepScreenOn = false
    private var blurEnabled = true
    private var centerAlignLyrics = false
    private var primaryFontSizeSp = 34f
    private var chipShowSource = false

    // Auto-hiding Portrait bottom chrome matching Halcyon AppleMusicLyricsSessionPage
    private var portraitChromeVisible = true
    private var portraitChromeGeneration = 0
    private val chromeAutoHideRunnable = Runnable {
        if (!isLandscapeMode && !showQueuePage && dialog.isShowing && menuSheetOverlay == null && previewSeekFraction == null) {
            setPortraitChromeVisible(false, animate = true)
        }
    }

    private var insetLeft = 0
    private var insetTop = 0
    private var insetRight = 0
    private var insetBottom = 0

    private class ShellRefs(
        val root: View,
        val insetTarget: View,
        val lyricSlot: FrameLayout,
        val portraitBottomTapZone: View?,
        val portraitChromeContainer: View?,
        val portraitCornerActions: View?,
        val landscapeCornerActions: View?,
        val coverView: RoundedCoverView,
        val titleView: TextView,
        val artistView: TextView,
        val headerFavoriteBtn: HalcyonVectorIconView,
        val headerMoreBtn: HalcyonVectorIconView,
        val cornerTranslateBtn: HalcyonVectorIconView,
        val cornerVocalBtn: HalcyonVectorIconView,
        val seekBar: HalcyonGlowSeekBar,
        val timeCurrentView: TextView,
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
                val interval = if (currentSnapshot.lyrics.hasWordTiming && activeLineIndex >= 0) 16L else 80L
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
                    if (menuSheetOverlay != null) {
                        dismissMenuSheet()
                    } else if (showQueuePage) {
                        setQueuePageVisible(false, animate = true)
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
        }

        val lyricTapSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
        var lyricDownX = 0f
        var lyricDownY = 0f
        var lyricMoved = false
        var suppressNextItemClick = false

        lyricListView = ListView(activity).apply {
            divider = null
            dividerHeight = 0
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            clipChildren = false
            setSelector(android.R.color.transparent)
            adapter = this@LyricOverlayController.adapter
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        lyricDownX = ev.x
                        lyricDownY = ev.y
                        lyricMoved = false
                        suppressNextItemClick = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!lyricMoved && (abs(ev.x - lyricDownX) > lyricTapSlop || abs(ev.y - lyricDownY) > lyricTapSlop)) {
                            lyricMoved = true
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!lyricMoved && !isLandscapeMode && !showQueuePage) {
                            val hitPos = pointToPosition(ev.x.toInt(), ev.y.toInt())
                            if (!portraitChromeVisible) {
                                // Apple Music `tap_target_guideline = 0.425` (lower 57.5% or blank space toggles controls back ON)
                                if (ev.y >= height * 0.425f || hitPos == AdapterView.INVALID_POSITION) {
                                    suppressNextItemClick = true
                                    revealPortraitChrome()
                                }
                            } else if (hitPos == AdapterView.INVALID_POSITION) {
                                suppressNextItemClick = true
                                togglePortraitChrome()
                            }
                        }
                    }
                }
                false
            }
            setOnItemClickListener { _, _, position, _ ->
                if (suppressNextItemClick) {
                    suppressNextItemClick = false
                    return@setOnItemClickListener
                }
                val line = this@LyricOverlayController.adapter.getLine(position) ?: return@setOnItemClickListener
                if (line.timeMs >= 0L) {
                    userScrollingUntilMs = 0L
                    this@LyricOverlayController.adapter.setUserScrolling(false)
                    PlaybackStateStore.seekTo(line.timeMs)
                }
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL ||
                        scrollState == AbsListView.OnScrollListener.SCROLL_STATE_FLING
                    ) {
                        val wasScrolling = SystemClock.uptimeMillis() < userScrollingUntilMs
                        userScrollingUntilMs = SystemClock.uptimeMillis() + 2600L
                        if (!wasScrolling) {
                            this@LyricOverlayController.adapter.setUserScrolling(true)
                        }
                        if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL &&
                            !isLandscapeMode && !showQueuePage && portraitChromeVisible
                        ) {
                            handler.removeCallbacks(chromeAutoHideRunnable)
                            setPortraitChromeVisible(false, animate = true)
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
                        if (dialog.isShowing && activeLineIndex >= 0 &&
                            SystemClock.uptimeMillis() >= userScrollingUntilMs
                        ) {
                            scrollToLineAnchored(activeLineIndex, smooth = false)
                        }
                    }
                }
            }
        }

        emptyStateView = TextView(activity).apply {
            text = "此歌暂无歌词"
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            setTextColor(0x88FFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(32), 0, dp(32), 0)
            visibility = View.GONE
            setOnClickListener {
                if (!isLandscapeMode && !showQueuePage) {
                    togglePortraitChrome()
                }
            }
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
            val icon = HalcyonVectorIconView(activity, assets, iconName, 24f, 24f)
            val pill = FrameLayout(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(19f)
                    setColor(0x28FFFFFF)
                }
                addView(icon, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
                setOnClickListener { onClick() }
            }
            return pill to icon
        }

        val (shufflePill, shuffleIcon) = makeModePill("ic_nowplaying_shuffle") {
            PlaybackStateStore.toggleShuffle()
        }
        val (repeatPill, repeatIcon) = makeModePill("ic_nowplaying_repeat") {
            PlaybackStateStore.cycleRepeatMode()
        }
        val (autoPlayPill, autoPlayIcon) = makeModePill("ic_nowplaying_autoplay") {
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
        queueContainer.addView(queuePillsRow)

        val queueHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(32), dp(2), dp(32), dp(10))
        }
        queueHeaderTitle = TextView(activity).apply {
            text = "继续播放"
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            letterSpacing = 0f
            setTextColor(0xF0FFFFFF.toInt())
            setPadding(0, dp(4), dp(8), dp(4))
            setOnClickListener { setQueueHistoryTab(false) }
        }
        queueHistoryTab = TextView(activity).apply {
            text = "历史记录"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            letterSpacing = 0f
            setTextColor(0x73FFFFFF)
            setPadding(dp(10), dp(4), dp(8), dp(4))
            setOnClickListener { setQueueHistoryTab(true) }
        }
        queueModeStatusBadge = TextView(activity).apply {
            text = "顺序播放"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(0x99FFFFFF.toInt())
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(11f)
                setColor(0x1EFFFFFF)
            }
            setOnClickListener { PlaybackStateStore.cycleRepeatMode() }
        }
        queueHeaderRow.addView(queueHeaderTitle)
        queueHeaderRow.addView(queueHistoryTab)
        queueHeaderRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        queueHeaderRow.addView(queueModeStatusBadge)
        queueContainer.addView(queueHeaderRow)

        val queueFeatherWrap = EdgeFeatherFrameLayout(activity, topEdgeDp = 6f, bottomEdgeDp = 16f)
        queueListView = ListView(activity).apply {
            divider = null
            dividerHeight = 0
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, 0, 0, dp(14))
            setSelector(android.R.color.transparent)
            adapter = queueAdapter
            setOnItemClickListener { _, view, position, _ ->
                val item = (view?.tag as? QueueRowHolder)?.boundItem
                    ?: queueAdapter.getQueueItem(position)
                    ?: return@setOnItemClickListener
                val pool = if (showHistoryTab) rawHistoryItems else rawQueueItems
                PlaybackStateStore.playQueueTrack(item, pool)
            }
        }
        queueEmptyView = TextView(activity).apply {
            text = "待播清单为空"
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(0x73FFFFFF)
            gravity = Gravity.CENTER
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

        contentHost = FrameLayout(activity).apply {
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
        dismissMenuSheet()
        mountOrientationShell(landscape)
        applySnapshot(currentSnapshot, forceScroll = true)
    }

    private fun mountOrientationShell(landscape: Boolean) {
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
        applyPaletteToShell(shell, currentPalette)
        setQueuePageVisible(showQueuePage, animate = false)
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
            shell.insetTarget.setPadding(
                insetLeft,
                insetTop + dp(32),
                insetRight,
                insetBottom
            )
        }
    }

    private fun applyLyricViewportPadding(viewportH: Int) {
        val topRatio = if (isLandscapeMode) 0.30f else 0.22f
        val bottomRatio = if (isLandscapeMode) 0.65f else 0.52f
        val focusTop = (viewportH * topRatio).toInt().coerceAtLeast(dp(20))
        val focusBottom = (viewportH * bottomRatio).toInt().coerceAtLeast(dp(180))
        lyricListView.setPadding(0, focusTop, 0, focusBottom)
    }

    /**
     * Exact Halcyon Portrait Lyrics Layout (`AppleMusicLyricsSessionPage` + `LyricsPlayerHeader` +
     * overlaid auto-hiding `PlayerProgressBlock` / `LandscapeTransportControls` / `AppleMusicFooterActions`).
     * Overlaying `chromeBox` keeps `lyricSlot` height constant so lyrics never reflow/jump on toggle!
     */
    private fun buildPortraitShell(): ShellRefs {
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Apple Music `fragment_player_lyrics_sheet` header (`paddingStart 32dp, paddingEnd 16dp, 60dp cover r=5dp`)
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(32), 0, dp(16), dp(4))
        }

        val coverThumb = RoundedCoverView(activity, cornerRadiusDp = 5f, elevationDp = 2f, strokeWidthDp = 2f).apply {
            setOnClickListener { closeNeutronLyricsAndDismiss() }
        }

        val metaCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, 0, 0)
        }
        val titleTv = makeMarqueeText(17f, 0f, assets.sfMedium)
        val artistTv = makeMarqueeText(17f, 0f, assets.sfRegular)
        metaCol.addView(titleTv)
        metaCol.addView(artistTv)

        val headerFavBtn = makeHeaderFavoriteButton().apply {
            setPadding(dp(16), dp(16), dp(8), dp(16))
        }
        val headerMoreBtn = makeHeaderMoreButton().apply {
            setPadding(0, dp(16), dp(16), dp(16))
        }

        headerRow.addView(coverThumb, LinearLayout.LayoutParams(dp(60), dp(60)))
        headerRow.addView(
            metaCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        headerRow.addView(headerFavBtn, LinearLayout.LayoutParams(dp(52), dp(60)))
        headerRow.addView(headerMoreBtn, LinearLayout.LayoutParams(dp(44), dp(60)))
        col.addView(headerRow)

        // Overlay Stage: full-height `lyricSlot` + Apple Music `57.5%` bottom tap zone + bottom overlay `chromeBox`
        val stageHost = FrameLayout(activity).apply {
            clipChildren = false
            clipToPadding = false
        }
        val lyricSlot = FrameLayout(activity).apply {
            clipChildren = false
            clipToPadding = false
        }
        stageHost.addView(
            lyricSlot,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        val bottomTapZone = View(activity).apply {
            visibility = View.GONE
            isClickable = false
        }
        stageHost.addView(
            bottomTapZone,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240), Gravity.BOTTOM)
        )
        stageHost.addOnLayoutChangeListener { _, _, t, _, b, _, oldT, _, oldB ->
            val h = b - t
            val oldH = oldB - oldT
            if (h > 0 && h != oldH) {
                val targetTapH = (h * 0.575f).toInt().coerceAtLeast(dp(190))
                val lp = bottomTapZone.layoutParams as? FrameLayout.LayoutParams
                if (lp != null && lp.height != targetTapH) {
                    lp.height = targetTapH
                    bottomTapZone.layoutParams = lp
                }
            }
        }

        // Apple Music Portrait Bottom Chrome (`player_controls_height_percent ~34.5%` overlaid cleanly)
        val chromeBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(18), 0, 0)
            isClickable = true
        }
        chromeBox.addOnLayoutChangeListener { v, _, t, _, b, _, oldT, _, oldB ->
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
        val cornerSpacer = View(activity).apply {
            setOnClickListener {
                if (!showQueuePage) togglePortraitChrome()
            }
        }
        val btnCornerVocal = makeCornerVocalButton().apply {
            setPadding(dp(10), dp(10), dp(32), 0)
        }
        cornerRow.addView(btnCornerTrans, LinearLayout.LayoutParams(dp(78), dp(46)))
        cornerRow.addView(cornerSpacer, LinearLayout.LayoutParams(0, dp(46), 1f))
        cornerRow.addView(btnCornerVocal, LinearLayout.LayoutParams(dp(78), dp(46)))
        chromeBox.addView(cornerRow)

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
        chromeBox.addView(
            seekWrap,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40))
        )

        val timeRow = FrameLayout(activity).apply {
            setPadding(dp(32), 0, dp(32), 0)
        }
        val curTv = makeTimeTextView(Gravity.START)
        val (chipBox, chipIcon, chipText) = makeQualityInfoChip()
        val totTv = makeTimeTextView(Gravity.END)
        timeRow.addView(curTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
        timeRow.addView(chipBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        timeRow.addView(totTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))
        chromeBox.addView(timeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)))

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
        chromeBox.addView(transportRow)

        // Footer Actions (`constraint_player_media_controls`: padding 16dp, marginBottom 14dp, gap 40dp around center)
        val footerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        }
        val btnFooterLyrics = makeIconButton("ic_nowplaying_lyricson", 28f, 28f) {
            if (showQueuePage) {
                setQueuePageVisible(false, animate = true)
            } else {
                closeNeutronLyricsAndDismiss()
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
            revealPortraitChrome()
            setQueuePageVisible(!showQueuePage, animate = true)
        }.apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        footerRow.addView(btnFooterLyrics, LinearLayout.LayoutParams(dp(60), dp(60)).apply { marginEnd = dp(43) })
        footerRow.addView(btnFooterCast, LinearLayout.LayoutParams(dp(60), dp(60)))
        footerRow.addView(btnFooterQueue, LinearLayout.LayoutParams(dp(60), dp(60)).apply { marginStart = dp(43) })
        chromeBox.addView(footerRow)

        stageHost.addView(
            chromeBox,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
        col.addView(
            stageHost,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        wireSeekBar(seekBar, curTv, totTv, isPortrait = true)

        return ShellRefs(
            root = col,
            insetTarget = col,
            lyricSlot = lyricSlot,
            portraitBottomTapZone = bottomTapZone,
            portraitChromeContainer = chromeBox,
            portraitCornerActions = cornerRow,
            landscapeCornerActions = null,
            coverView = coverThumb,
            titleView = titleTv,
            artistView = artistTv,
            headerFavoriteBtn = headerFavBtn,
            headerMoreBtn = headerMoreBtn,
            cornerTranslateBtn = btnCornerTrans,
            cornerVocalBtn = btnCornerVocal,
            seekBar = seekBar,
            timeCurrentView = curTv,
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
        val metaCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleTv = makeMarqueeText(20f, 0f, assets.sfMedium)
        val artistTv = makeMarqueeText(20f, 0f, assets.sfRegular)
        metaCol.addView(titleTv)
        metaCol.addView(artistTv)

        val headerFavBtn = makeHeaderFavoriteButton().apply {
            setPadding(dp(8), dp(12), dp(8), dp(12))
        }
        val headerMoreBtn = makeHeaderMoreButton().apply {
            setPadding(0, dp(12), dp(8), dp(12))
        }

        metaRow.addView(
            metaCol,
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
        val (chipBox, chipIcon, chipText) = makeQualityInfoChip()
        val totTv = makeTimeTextView(Gravity.END)
        timeRow.addView(curTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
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
            if (showQueuePage) {
                setQueuePageVisible(false, animate = true)
            } else {
                closeNeutronLyricsAndDismiss()
            }
        }
        val btnFooterCast = makeIconButton("ic_nowplaying_fullscreen_cast", 28f, 28f) {
            openSystemMediaOutput()
        }
        val btnFooterQueue = makeIconButton("ic_nowplaying_queue", 28f, 28f) {
            setQueuePageVisible(!showQueuePage, animate = true)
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
            portraitBottomTapZone = null,
            portraitChromeContainer = null,
            portraitCornerActions = null,
            landscapeCornerActions = cornerFloat,
            coverView = coverView,
            titleView = titleTv,
            artistView = artistTv,
            headerFavoriteBtn = headerFavBtn,
            headerMoreBtn = headerMoreBtn,
            cornerTranslateBtn = btnCornerTrans,
            cornerVocalBtn = btnCornerVocal,
            seekBar = seekBar,
            timeCurrentView = curTv,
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

    private fun makeCornerTranslateButton(): HalcyonVectorIconView {
        val initial = if (showTranslation) "ic_nowplaying_translateon" else "ic_nowplaying_translate"
        return HalcyonVectorIconView(activity, assets, initial, 36f, 36f).apply {
            setOnClickListener {
                if (!isLandscapeMode) revealPortraitChrome()
                showTranslation = !showTranslation
                adapter.setShowTranslation(showTranslation)
                updateCornerActionStates()
            }
        }
    }

    private fun makeCornerVocalButton(): HalcyonVectorIconView {
        val initial = if (keepScreenOn) "ic_nowplaying_vocalon" else "ic_nowplaying_vocal"
        return HalcyonVectorIconView(activity, assets, initial, 36f, 36f).apply {
            setOnClickListener {
                if (!isLandscapeMode) revealPortraitChrome()
                keepScreenOn = !keepScreenOn
                applyKeepScreenOnFlag()
                updateCornerActionStates()
            }
        }
    }

    private fun updateCornerActionStates() {
        val shell = activeShell ?: return
        shell.cornerTranslateBtn.setDrawable(
            if (showTranslation) "ic_nowplaying_translateon" else "ic_nowplaying_translate",
            36f,
            36f
        )
        shell.cornerVocalBtn.setDrawable(
            if (keepScreenOn) "ic_nowplaying_vocalon" else "ic_nowplaying_vocal",
            36f,
            36f
        )
    }

    private fun updateHeaderFavoriteState(shell: ShellRefs, onBg: Int) {
        val favorited = currentSnapshot.isFavorited
        shell.headerFavoriteBtn.setDrawable(
            if (favorited) "ic_nowplaying_favorited" else "ic_nowplaying_favorite",
            28f,
            28f
        )
        shell.headerFavoriteBtn.setTint(onBg, if (favorited) 1.0f else 0.92f)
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

    private fun makeMarqueeText(sizeSp: Float, letterSpEm: Float, tf: Typeface = assets.sfMedium): TextView {
        return TextView(activity).apply {
            typeface = tf
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            letterSpacing = letterSpEm
            includeFontPadding = false
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(12))
            isSelected = true
            gravity = Gravity.START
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
                val previewMs = (currentSnapshot.durationMs * fraction).toLong()
                val remMs = (currentSnapshot.durationMs - previewMs).coerceAtLeast(0L)
                timeCurrentView.text = formatTime(previewMs)
                timeRemainingView.text = "-${formatTime(remMs)}"
            }
        }
        bar.onSeekCommit = { fraction ->
            previewSeekFraction = null
            val targetMs = (currentSnapshot.durationMs * fraction).toLong().coerceAtLeast(0L)
            userScrollingUntilMs = 0L
            adapter.setUserScrolling(false)
            PlaybackStateStore.seekTo(targetMs)
            if (isPortrait) scheduleChromeAutoHide()
        }
    }

    private fun revealPortraitChrome() {
        if (isLandscapeMode) return
        portraitChromeGeneration++
        setPortraitChromeVisible(true, animate = true)
        scheduleChromeAutoHide()
    }

    private fun togglePortraitChrome() {
        if (isLandscapeMode || showQueuePage) return
        if (portraitChromeVisible) {
            handler.removeCallbacks(chromeAutoHideRunnable)
            setPortraitChromeVisible(false, animate = true)
        } else {
            revealPortraitChrome()
        }
    }

    private fun scheduleChromeAutoHide() {
        handler.removeCallbacks(chromeAutoHideRunnable)
        if (!isLandscapeMode && !showQueuePage && dialog.isShowing && menuSheetOverlay == null && previewSeekFraction == null) {
            handler.postDelayed(chromeAutoHideRunnable, 4200L)
        }
    }

    private fun setPortraitChromeVisible(visible: Boolean, animate: Boolean) {
        portraitChromeVisible = visible
        val shell = activeShell ?: return
        val chrome = shell.portraitChromeContainer ?: return
        val tapZone = shell.portraitBottomTapZone
        tapZone?.visibility = View.GONE

        chrome.animate().cancel()
        val slideOffset = dpF(10f)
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

    /**
     * Halcyon `LyricsPlayerMenuSheet`: clean bottom drawer with Translation toggle,
     * Keep-Screen-On, Non-Current Blur, Alignment (Left/Center), Font Size, Raw Neutron View, and Exit.
     */
    private fun showMenuSheet() {
        if (menuSheetOverlay != null) return
        handler.removeCallbacks(chromeAutoHideRunnable)

        val backdrop = FrameLayout(activity).apply {
            setBackgroundColor(0x88000000.toInt())
            setOnClickListener { dismissMenuSheet() }
        }

        val sheet = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), insetBottom + dp(18))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    dpF(24f), dpF(24f),
                    dpF(24f), dpF(24f),
                    0f, 0f,
                    0f, 0f
                )
                setColor(0xF21A1D24.toInt())
            }
            isClickable = true
        }

        // Handle pill
        val handle = View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(2f)
                setColor(0x45FFFFFF)
            }
        }
        sheet.addView(
            handle,
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        )

        val sheetTitle = TextView(activity).apply {
            text = "歌词显示与控制"
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(4), dp(10))
        }
        sheet.addView(sheetTitle)

        fun addSheetOption(label: String, rightText: String? = null, onClick: (TextView) -> Unit) {
            val item = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(13), dp(14), dp(13))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(14f)
                    setColor(0x14FFFFFF)
                }
            }
            val labelTv = TextView(activity).apply {
                text = label
                typeface = assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(0xF0FFFFFF.toInt())
            }
            val valueTv = TextView(activity).apply {
                text = rightText.orEmpty()
                typeface = assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(HalcyonPalette.withAlpha(currentPalette.accent, 0.95f))
            }
            item.addView(labelTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (rightText != null) item.addView(valueTv)
            item.setOnClickListener { onClick(valueTv) }
            sheet.addView(
                item,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            )
        }

        addSheetOption("显示翻译 / 双语对照", if (showTranslation) "开启" else "关闭") { tv ->
            showTranslation = !showTranslation
            adapter.setShowTranslation(showTranslation)
            updateCornerActionStates()
            tv.text = if (showTranslation) "开启" else "关闭"
        }

        addSheetOption("保持屏幕常亮", if (keepScreenOn) "开启" else "关闭") { tv ->
            keepScreenOn = !keepScreenOn
            applyKeepScreenOnFlag()
            updateCornerActionStates()
            tv.text = if (keepScreenOn) "开启" else "关闭"
        }

        addSheetOption("非当前行渐进模糊", if (blurEnabled) "开启" else "关闭") { tv ->
            blurEnabled = !blurEnabled
            adapter.setBlurEnabled(blurEnabled)
            tv.text = if (blurEnabled) "开启" else "关闭"
        }

        addSheetOption("歌词对齐方式", if (centerAlignLyrics) "居中" else "左对齐") { tv ->
            centerAlignLyrics = !centerAlignLyrics
            adapter.setCenterAlign(centerAlignLyrics)
            tv.text = if (centerAlignLyrics) "居中" else "左对齐"
        }

        val sizeOptions = floatArrayOf(28f, 30f, 34f, 38f)
        addSheetOption("歌词字号", "${primaryFontSizeSp.toInt()}sp") { tv ->
            val curIdx = sizeOptions.indexOfFirst { abs(it - primaryFontSizeSp) < 0.5f }
            primaryFontSizeSp = sizeOptions[(curIdx + 1) % sizeOptions.size]
            adapter.setPrimaryFontSizeSp(primaryFontSizeSp)
            tv.text = "${primaryFontSizeSp.toInt()}sp"
        }

        addSheetOption("切换至 Neutron 原版歌词") {
            dismissMenuSheet()
            switchToOriginalNeutronLyrics()
        }

        addSheetOption("退出歌词返回播放器") {
            dismissMenuSheet()
            closeNeutronLyricsAndDismiss()
        }

        val sheetLp = FrameLayout.LayoutParams(
            if (isLandscapeMode) dp(420) else ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        backdrop.addView(sheet, sheetLp)
        menuSheetOverlay = backdrop
        rootView.addView(
            backdrop,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    private fun dismissMenuSheet() {
        val overlay = menuSheetOverlay ?: return
        menuSheetOverlay = null
        rootView.removeView(overlay)
        if (!isLandscapeMode) scheduleChromeAutoHide()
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
        if (keepScreenOn) {
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    @Suppress("DEPRECATION")
    private fun configureDialogWindow() {
        val w = dialog.window ?: return
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        w.setBackgroundDrawable(ColorDrawable(currentPalette.middle))
        w.setDimAmount(0f)
        w.clearFlags(
            WindowManager.LayoutParams.FLAG_DIM_BEHIND
                or WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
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
        syncDialogVisibility(PlaybackStateStore.isNativeLyricsOpen)
    }

    fun onPause() {
        isResumed = false
        handler.removeCallbacks(tickerRunnable)
        handler.removeCallbacks(chromeAutoHideRunnable)
        backdropView.setPlaybackActive(active = false, playing = currentSnapshot.isPlaying)
    }

    fun onDestroy() {
        isResumed = false
        handler.removeCallbacks(tickerRunnable)
        handler.removeCallbacks(chromeAutoHideRunnable)
        PlaybackStateStore.removeListener(this)
        backdropView.setPlaybackActive(active = false, playing = false)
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

    private fun syncDialogVisibility(nativeOpen: Boolean) {
        if (!isResumed || activity.isFinishing || activity.isDestroyed) return
        if (nativeOpen && !bypassedForCurrentOpen) {
            val land = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            switchOrientationIfNeeded(land)
            if (!dialog.isShowing) {
                dialog.show()
                rootView.requestApplyInsets()
                userScrollingUntilMs = 0L
                adapter.setUserScrolling(false)
                if (!land) {
                    setPortraitChromeVisible(true, animate = false)
                    scheduleChromeAutoHide()
                }
                updateLiveProgressAndHighlight(allowScroll = true)
                lyricListView.post {
                    if (dialog.isShowing) {
                        if (lyricListView.height > 0) {
                            applyLyricViewportPadding(lyricListView.height)
                        }
                        updateLiveProgressAndHighlight(allowScroll = true)
                    }
                }
            }
            backdropView.setPlaybackActive(active = true, playing = currentSnapshot.isPlaying)
            restartTickerIfNeeded()
        } else {
            dismissDialogOnly()
        }
    }

    private fun dismissDialogOnly() {
        handler.removeCallbacks(tickerRunnable)
        handler.removeCallbacks(chromeAutoHideRunnable)
        dismissMenuSheet()
        backdropView.setPlaybackActive(active = false, playing = currentSnapshot.isPlaying)
        if (dialog.isShowing) {
            runCatching { dialog.dismiss() }
        }
    }

    private fun closeNeutronLyricsAndDismiss() {
        bypassedForCurrentOpen = false
        setQueuePageVisible(false, animate = false)
        PlaybackStateStore.forceCloseOverlay()
        dismissDialogOnly()
        runCatching {
            val renderMgr = XposedHelpers.getObjectField(activity, "a")
            if (renderMgr != null) {
                XposedHelpers.callMethod(renderMgr, "l")
            }
        }
    }

    private fun setQueuePageVisible(visible: Boolean, animate: Boolean) {
        val stateChanged = showQueuePage != visible
        showQueuePage = visible
        val shell = activeShell
        if (shell != null) {
            updateFooterPageIcons(shell, currentPalette.onBackground)
            shell.portraitCornerActions?.visibility = if (visible) View.GONE else View.VISIBLE
            shell.landscapeCornerActions?.visibility = if (visible) View.GONE else View.VISIBLE
            if (!isLandscapeMode) {
                if (visible) {
                    handler.removeCallbacks(chromeAutoHideRunnable)
                    setPortraitChromeVisible(true, animate = true)
                } else {
                    scheduleChromeAutoHide()
                }
            }
        }

        if (visible) {
            updateQueueListInsets()
            refreshQueueTracks()
            updateQueueModeButtons()
        } else {
            updateQueueListInsets()
        }

        val incoming = if (visible) queueContainer else lyricContainer
        val outgoing = if (visible) lyricContainer else queueContainer

        incoming.animate().cancel()
        outgoing.animate().cancel()

        if (!animate || !stateChanged || !dialog.isShowing) {
            outgoing.visibility = View.GONE
            outgoing.alpha = 1f
            outgoing.translationY = 0f
            incoming.visibility = View.VISIBLE
            incoming.alpha = 1f
            incoming.translationY = 0f
            return
        }

        val shiftPx = dpF(16f)
        outgoing.animate()
            .alpha(0f)
            .translationY(if (visible) -shiftPx else shiftPx)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (showQueuePage == visible) {
                    outgoing.visibility = View.GONE
                    outgoing.alpha = 1f
                    outgoing.translationY = 0f
                }
            }
            .start()

        incoming.visibility = View.VISIBLE
        incoming.alpha = 0f
        incoming.translationY = if (visible) shiftPx else -shiftPx
        incoming.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun updateFooterPageIcons(shell: ShellRefs, onBg: Int) {
        if (showQueuePage) {
            shell.footerLyricsBtn.setDrawable("ic_nowplaying_lyrics", 28f, 28f)
            shell.footerLyricsBtn.setTint(onBg, 0.72f)
            shell.footerQueueBtn.setDrawable("ic_nowplaying_queueon", 28f, 28f)
            shell.footerQueueBtn.setTint(onBg, 0.94f)
        } else {
            shell.footerLyricsBtn.setDrawable("ic_nowplaying_lyricson", 28f, 28f)
            shell.footerLyricsBtn.setTint(onBg, 0.94f)
            shell.footerQueueBtn.setDrawable("ic_nowplaying_queue", 28f, 28f)
            shell.footerQueueBtn.setTint(onBg, 0.72f)
        }
        shell.footerAirplayBtn.setTint(onBg, 0.72f)
    }

    private fun setQueueHistoryTab(history: Boolean) {
        if (showHistoryTab == history) return
        showHistoryTab = history
        updateQueueHeaderTabStyles()
        updateDisplayedQueueList()
    }

    private fun updateQueueHeaderTabStyles() {
        val onBg = currentPalette.onBackground
        if (showHistoryTab) {
            queueHeaderTitle.typeface = assets.sfMedium
            queueHeaderTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            queueHeaderTitle.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
            queueHistoryTab.typeface = assets.sfSemibold
            queueHistoryTab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            queueHistoryTab.setTextColor(HalcyonPalette.withAlpha(onBg, 0.94f))
        } else {
            queueHeaderTitle.typeface = assets.sfSemibold
            queueHeaderTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            queueHeaderTitle.setTextColor(HalcyonPalette.withAlpha(onBg, 0.94f))
            queueHistoryTab.typeface = assets.sfMedium
            queueHistoryTab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            queueHistoryTab.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        }
    }

    private fun updateQueueListInsets() {
        val bottomPad = if (!isLandscapeMode && showQueuePage) {
            val cornerSubtract = activeShell?.portraitCornerActions?.height?.takeIf { it > 0 } ?: 0
            (portraitChromeHeightPx - cornerSubtract).coerceAtLeast(dp(180)) + dp(10)
        } else {
            dp(14)
        }
        queueListView.setPadding(0, 0, 0, bottomPad)
    }

    private fun updateQueueModeButtons() {
        val shuffleOn = currentSnapshot.shuffleEnabled
        (queueShufflePill.background as? GradientDrawable)?.setColor(
            if (shuffleOn) 0xF0FFFFFF.toInt() else 0x28FFFFFF
        )
        queueShuffleIcon.setTint(if (shuffleOn) 0xFF1A1A1A.toInt() else 0xF0FFFFFF.toInt(), 1.0f)

        val repeatMode = currentSnapshot.repeatMode
        val repeatActive = repeatMode != RepeatMode.OFF
        queueRepeatIcon.setDrawable(
            when (repeatMode) {
                RepeatMode.ONE -> "ic_nowplaying_repeatone"
                RepeatMode.ALL -> "ic_nowplaying_repeat"
                RepeatMode.OFF -> "ic_nowplaying_repeat"
            },
            24f,
            24f
        )
        (queueRepeatPill.background as? GradientDrawable)?.setColor(
            if (repeatActive) 0xF0FFFFFF.toInt() else 0x28FFFFFF
        )
        queueRepeatIcon.setTint(if (repeatActive) 0xFF1A1A1A.toInt() else 0xF0FFFFFF.toInt(), 1.0f)

        (queueAutoPlayPill.background as? GradientDrawable)?.setColor(
            if (repeatActive) 0x30FFFFFF else 0x1CFFFFFF
        )
        queueAutoPlayIcon.setDrawable(
            if (repeatActive) "ic_nowplaying_autoplay_on" else "ic_nowplaying_autoplay",
            24f,
            24f
        )
        queueAutoPlayIcon.setTint(
            if (repeatActive) 0xF0FFFFFF.toInt() else 0x80FFFFFF.toInt(),
            1.0f
        )
        queueModeStatusBadge.text = when (repeatMode) {
            RepeatMode.OFF -> "顺序播放"
            RepeatMode.ALL -> "列表循环"
            RepeatMode.ONE -> "单曲循环"
        }
    }

    private fun refreshQueueTracks() {
        val gen = ++queueLoadGen
        PlaybackStateStore.loadQueueAndHistoryAsync { loadedQueue, loadedHistory ->
            handler.post {
                if (gen != queueLoadGen) return@post
                rawQueueItems = loadedQueue
                rawHistoryItems = loadedHistory
                updateDisplayedQueueList()
            }
        }
    }

    private fun updateDisplayedQueueList() {
        if (showHistoryTab) {
            val hist = rawHistoryItems
            queueAdapter.submit(hist)
            queueEmptyView.text = "暂无播放历史"
            queueEmptyView.visibility = if (hist.isEmpty()) View.VISIBLE else View.GONE
            queueListView.visibility = if (hist.isEmpty()) View.INVISIBLE else View.VISIBLE
            return
        }
        val ordered = rawQueueItems
        queueAdapter.submit(ordered)
        queueEmptyView.text = "待播清单为空"
        queueEmptyView.visibility = if (ordered.isEmpty()) View.VISIBLE else View.GONE
        queueListView.visibility = if (ordered.isEmpty()) View.INVISIBLE else View.VISIBLE
    }

    private fun applyPaletteToShell(shell: ShellRefs, p: HalcyonPalette) {
        rootView.setBackgroundColor(p.middle)
        val scrimColor = p.bottom
        shell.portraitChromeContainer?.background = PaintDrawable().apply {
            shape = RectShape()
            shaderFactory = object : ShapeDrawable.ShaderFactory() {
                override fun resize(width: Int, height: Int): Shader {
                    return LinearGradient(
                        0f,
                        0f,
                        0f,
                        height.toFloat().coerceAtLeast(1f),
                        intArrayOf(
                            0x00000000,
                            HalcyonPalette.withAlpha(scrimColor, 0.56f),
                            HalcyonPalette.withAlpha(scrimColor, 0.92f),
                            HalcyonPalette.withAlpha(scrimColor, 0.98f),
                            HalcyonPalette.withAlpha(scrimColor, 1.00f)
                        ),
                        floatArrayOf(0f, 0.16f, 0.30f, 0.48f, 1.0f),
                        Shader.TileMode.CLAMP
                    )
                }
            }
        }
        val onBg = p.onBackground
        shell.titleView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.94f))
        shell.artistView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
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

        queueModeStatusBadge.setTextColor(HalcyonPalette.withAlpha(onBg, 0.80f))
        emptyStateView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        adapter.setContentColor(onBg)
        queueAdapter.setContentColor(onBg)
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

    private fun applySnapshot(snapshot: PlaybackSnapshot, forceScroll: Boolean) {
        val shell = activeShell ?: return
        val trackChanged = snapshot.guid != currentSnapshot.guid || snapshot.title != currentSnapshot.title
        val shuffleChanged = snapshot.shuffleEnabled != currentSnapshot.shuffleEnabled
        val lyricsChanged = snapshot.lyrics !== currentSnapshot.lyrics
        currentSnapshot = snapshot

        shell.titleView.text = snapshot.title.ifBlank { "未播放歌曲" }
        shell.artistView.text = snapshot.artist.ifBlank { "Neutron Music Player" }
        if (trackChanged && dialog.isShowing) {
            for (v in listOf(shell.coverView, shell.titleView, shell.artistView)) {
                v.animate().cancel()
                v.alpha = 0.40f
                v.scaleX = 0.96f
                v.scaleY = 0.96f
                v.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(240L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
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
        updateHeaderFavoriteState(shell, currentPalette.onBackground)
        updateQueueModeButtons()

        if ((trackChanged || shuffleChanged) && showQueuePage) {
            refreshQueueTracks()
        }

        if (snapshot.albumArt !== lastArtRef || forceScroll) {
            lastArtRef = snapshot.albumArt
            currentPalette = HalcyonPalette.fromCoverBackground(snapshot.albumArt)
            backdropView.setContent(snapshot.albumArt, currentPalette)
            applyPaletteToShell(shell, currentPalette)
            shell.coverView.setCoverBitmap(snapshot.albumArt, currentPalette.accent)
        } else {
            shell.coverView.setCoverBitmap(snapshot.albumArt, currentPalette.accent)
        }

        if (trackChanged || lyricsChanged || forceScroll) {
            if (trackChanged || lyricsChanged) activeLineIndex = -1
            adapter.submit(snapshot.lyrics.lines, activeLineIndex, snapshot.isPlaying)
            emptyStateView.visibility = if (snapshot.lyrics.lines.isEmpty()) View.VISIBLE else View.GONE
            lyricListView.visibility = if (snapshot.lyrics.lines.isEmpty()) View.INVISIBLE else View.VISIBLE
        } else {
            adapter.setPlayingState(snapshot.isPlaying)
        }

        if (dialog.isShowing) {
            backdropView.setPlaybackActive(active = true, playing = snapshot.isPlaying)
        }

        updateLiveProgressAndHighlight(allowScroll = trackChanged || lyricsChanged || forceScroll)
        restartTickerIfNeeded()
    }

    private fun restartTickerIfNeeded() {
        handler.removeCallbacks(tickerRunnable)
        if (isResumed && dialog.isShowing && currentSnapshot.isPlaying) {
            val interval = if (currentSnapshot.lyrics.hasWordTiming && activeLineIndex >= 0) 16L else 80L
            handler.postDelayed(tickerRunnable, interval)
        }
    }

    private fun updateLiveProgressAndHighlight(allowScroll: Boolean) {
        val shell = activeShell ?: return
        val now = SystemClock.elapsedRealtime()
        val posMs = currentSnapshot.estimatedPositionMs(now)
        val durMs = currentSnapshot.durationMs

        if (previewSeekFraction == null) {
            val remMs = (durMs - posMs).coerceAtLeast(0L)
            shell.timeCurrentView.text = formatTime(posMs)
            shell.timeTotalView.text = "-${formatTime(remMs)}"
            val fraction = if (durMs > 0L) (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else 0f
            shell.seekBar.setProgressFraction(fraction)
        }

        val scrollingNow = SystemClock.uptimeMillis() < userScrollingUntilMs
        adapter.setUserScrolling(scrollingNow)

        val lines = currentSnapshot.lyrics.lines
        if (lines.isEmpty() || !currentSnapshot.lyrics.synced) return

        val newIdx = PlaybackStateStore.findActiveLineIndex(lines, posMs)
        adapter.setCurrentPositionMs(posMs)
        if (newIdx != activeLineIndex) {
            activeLineIndex = newIdx
            adapter.setActiveIndex(newIdx)
            if (dialog.isShowing && newIdx >= 0 && (allowScroll || !scrollingNow)) {
                scrollToLineAnchored(newIdx, smooth = !allowScroll)
            }
        } else {
            if (newIdx >= 0 && currentSnapshot.lyrics.hasWordTiming) {
                dispatchVisibleWordProgress(posMs, newIdx)
            }
            if (allowScroll && dialog.isShowing && newIdx >= 0 && !scrollingNow) {
                scrollToLineAnchored(newIdx, smooth = false)
            }
        }
    }

    private fun dispatchVisibleWordProgress(posMs: Long, activeIdx: Int) {
        val count = lyricListView.childCount
        for (i in 0 until count) {
            val child = lyricListView.getChildAt(i) ?: continue
            val holder = child.tag as? RowHolder ?: continue
            if (holder.boundPosition == activeIdx && holder.wordView.visibility == View.VISIBLE) {
                holder.wordView.updatePlaybackTime(posMs, active = true)
            }
        }
    }

    private fun scrollToLineAnchored(idx: Int, smooth: Boolean) {
        if (idx < 0 || !dialog.isShowing) return
        if (lyricListView.height <= 0) {
            lyricListView.post {
                if (!dialog.isShowing || idx != activeLineIndex || lyricListView.height <= 0) return@post
                applyLyricViewportPadding(lyricListView.height)
                lyricListView.setSelectionFromTop(idx, 0)
            }
            return
        }
        if (smooth) {
            lyricListView.smoothScrollToPositionFromTop(idx, 0, 340)
        } else {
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
     * Exact Apple Music 7.0.3 Karaoke Lyrics Line metrics (`SPEC.md` §4 & §6):
     * - `sf_pro_android_ui.ttf` (`wght 400`, `opsz 17`)
     * - 34sp primary (`letterSpacing = 0f`, native metrics ~1.24x line height) + 20sp bold translation (`marginTop 10dp`)
     * - 32dp total left/right horizontal alignment matching header cover & seekbar
     */
    private inner class LyricAdapter : BaseAdapter() {
        private var items: List<LyricLine> = emptyList()
        private var activeIdx: Int = -1
        private var lastAnimatedActiveIdx: Int = -1
        private var contentColor: Int = Color.WHITE
        private var isPlaying: Boolean = false
        private var userScrolling: Boolean = false
        private var showTrans: Boolean = true
        private var blurLines: Boolean = true
        private var centerAlign: Boolean = false
        private var primarySp: Float = 34f
        private var compactLandscape: Boolean = false
        private var currentPosMs: Long = 0L

        fun setCurrentPositionMs(posMs: Long) {
            currentPosMs = posMs
        }

        fun submit(newItems: List<LyricLine>, active: Int, playing: Boolean) {
            items = newItems
            activeIdx = active
            isPlaying = playing
            notifyDataSetChanged()
        }

        fun setActiveIndex(active: Int) {
            if (activeIdx == active) return
            activeIdx = active
            notifyDataSetChanged()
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

        fun setUserScrolling(scrolling: Boolean) {
            if (userScrolling != scrolling) {
                userScrolling = scrolling
                notifyDataSetChanged()
            }
        }

        fun setShowTranslation(show: Boolean) {
            if (showTrans != show) {
                showTrans = show
                notifyDataSetChanged()
            }
        }

        fun setBlurEnabled(enabled: Boolean) {
            if (blurLines != enabled) {
                blurLines = enabled
                notifyDataSetChanged()
            }
        }

        fun setCenterAlign(center: Boolean) {
            if (centerAlign != center) {
                centerAlign = center
                notifyDataSetChanged()
            }
        }

        fun setPrimaryFontSizeSp(sp: Float) {
            if (primarySp != sp) {
                primarySp = sp
                notifyDataSetChanged()
            }
        }

        fun setCompactLandscape(compact: Boolean) {
            if (compactLandscape != compact) {
                compactLandscape = compact
                notifyDataSetChanged()
            }
        }

        fun getLine(position: Int): LyricLine? = items.getOrNull(position)

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: RowHolder
            val root: LinearLayout
            if (convertView == null) {
                root = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    clipChildren = false
                    clipToPadding = false
                    addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
                        v.pivotX = if (centerAlign) (r - l) * 0.5f else 0f
                        v.pivotY = (b - t) * 0.5f
                    }
                }
                val mainTv = TextView(activity).apply {
                    typeface = assets.sfRegular
                    includeFontPadding = true
                    letterSpacing = 0f
                    setLineSpacing(0f, 1.0f)
                }
                val wordView = LyricWordLineView(activity)
                val transTv = TextView(activity).apply {
                    typeface = assets.sfBold
                    includeFontPadding = true
                    letterSpacing = 0f
                    setPadding(0, dp(10), 0, 0)
                    setLineSpacing(0f, 1.0f)
                }
                root.addView(mainTv)
                root.addView(
                    wordView,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
                root.addView(transTv)
                holder = RowHolder(mainTv, wordView, transTv, position)
                root.tag = holder
            } else {
                root = convertView as LinearLayout
                holder = root.tag as RowHolder
            }
            holder.boundPosition = position

            val gravityMode = if (centerAlign) Gravity.CENTER_HORIZONTAL else Gravity.START
            root.gravity = gravityMode
            holder.main.gravity = gravityMode
            holder.trans.gravity = gravityMode

            val padH = if (compactLandscape) dp(4) else dp(32)
            val padTop = if (compactLandscape) dp(10) else dp(12)
            val padBot = if (compactLandscape) dp(14) else dp(18)
            root.setPadding(padH, padTop, padH, padBot)

            val line = items[position]
            val isActive = position == activeIdx
            val dist = if (activeIdx >= 0) abs(position - activeIdx) else 1

            val secSp = (primarySp * (20f / 34f)).coerceIn(13f, 22f)

            if (line.words.isNotEmpty()) {
                holder.main.visibility = View.GONE
                holder.wordView.visibility = View.VISIBLE
                holder.wordView.bind(
                    line = line,
                    active = isActive,
                    synced = currentSnapshot.lyrics.synced,
                    timeMs = currentPosMs,
                    sizeSp = primarySp,
                    color = contentColor,
                    typeface = assets.sfRegular,
                    center = centerAlign
                )
            } else {
                holder.wordView.visibility = View.GONE
                holder.main.visibility = View.VISIBLE
                holder.main.text = line.text
                holder.main.setTextSize(TypedValue.COMPLEX_UNIT_SP, primarySp)
                holder.main.setTextColor(contentColor)
                if (isActive) {
                    holder.main.setShadowLayer(dpF(5f), 0f, 0f, HalcyonPalette.withAlpha(contentColor, 0.36f))
                } else {
                    holder.main.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                }
            }

            // Halcyon referenceMotion inactive scale: 0.98f anchored cleanly
            val rowScale = if (isActive) 1.0f else 0.98f
            val rowAlpha = when {
                isActive -> 1.0f
                userScrolling -> 0.62f
                else -> (0.24f * (1f - dist * (0.025f / 0.24f))).coerceAtLeast(0.14f)
            }
            if (root.width > 0) {
                root.pivotX = if (centerAlign) root.width * 0.5f else 0f
                root.pivotY = root.height * 0.5f
            }
            root.animate().cancel()
            if (isActive && position != lastAnimatedActiveIdx) {
                lastAnimatedActiveIdx = position
                root.scaleX = 0.98f
                root.scaleY = 0.98f
                root.alpha = 0.45f
                root.animate()
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .alpha(1.0f)
                    .setDuration(240L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            } else {
                root.scaleX = rowScale
                root.scaleY = rowScale
                root.alpha = rowAlpha
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (!isActive && blurLines && !userScrolling && dist >= 2) {
                    val blurPx = ((2 + dist.coerceAtMost(5)) * 0.70f) * density
                    root.setRenderEffect(
                        android.graphics.RenderEffect.createBlurEffect(
                            blurPx,
                            blurPx,
                            android.graphics.Shader.TileMode.CLAMP
                        )
                    )
                } else {
                    root.setRenderEffect(null)
                }
            }

            if (showTrans && !line.translation.isNullOrBlank()) {
                holder.trans.visibility = View.VISIBLE
                holder.trans.text = line.translation
                holder.trans.setTextSize(TypedValue.COMPLEX_UNIT_SP, secSp)
                holder.trans.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.85f))
            } else {
                holder.trans.visibility = View.GONE
            }
            return root
        }
    }

    private class RowHolder(
        val main: TextView,
        val wordView: LyricWordLineView,
        val trans: TextView,
        var boundPosition: Int
    )

    private inner class QueueAdapter : BaseAdapter() {
        private var items: List<QueueTrackItem> = emptyList()
        private var contentColor: Int = Color.WHITE

        fun submit(newItems: List<QueueTrackItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        fun setContentColor(color: Int) {
            if (contentColor != color) {
                contentColor = color
                notifyDataSetChanged()
            }
        }

        fun getQueueItem(position: Int): QueueTrackItem? = items.getOrNull(position)

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = items[position].guid

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: QueueRowHolder
            val row: LinearLayout
            if (convertView == null) {
                row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(62)
                    setPadding(dp(32), dp(7), dp(32), dp(7))
                }
                val cover = RoundedCoverView(activity, cornerRadiusDp = 5f, elevationDp = 2f, strokeWidthDp = 1f)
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

                row.addView(cover, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) })
                row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
                row.addView(dragHandle, LinearLayout.LayoutParams(dp(24), dp(24)))

                holder = QueueRowHolder(cover, titleTv, artistTv, dragHandle, 0L, null)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as QueueRowHolder
            }

            val item = items[position]
            holder.boundGuid = item.guid
            holder.boundItem = item
            holder.title.text = item.title
            holder.artist.text = item.artist
            holder.title.setTextColor(
                HalcyonPalette.withAlpha(contentColor, if (item.isCurrent) 1.0f else 0.94f)
            )
            holder.artist.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.45f))
            holder.dragHandle.setTint(contentColor, 0.30f)

            row.setBackgroundColor(if (item.isCurrent) 0x16FFFFFF else Color.TRANSPARENT)

            val cached = LyricResolver.getCachedCoverThumbnail(item.guid)
            if (cached != null) {
                holder.cover.setCoverBitmap(cached, currentPalette.accent)
            } else {
                holder.cover.setCoverBitmap(null, currentPalette.accent)
                if (!item.coverPath.isNullOrBlank() || !item.filePath.isNullOrBlank()) {
                    val targetGuid = item.guid
                    val targetPx = dp(48)
                    queueCoverExecutor.execute {
                        if (holder.boundGuid != targetGuid) return@execute
                        val bmp = LyricResolver.loadCoverThumbnail(item, targetPx)
                        if (bmp != null) {
                            handler.post {
                                if (holder.boundGuid == targetGuid) {
                                    holder.cover.setCoverBitmap(bmp, currentPalette.accent)
                                }
                            }
                        }
                    }
                }
            }
            return row
        }
    }

    private class QueueRowHolder(
        val cover: RoundedCoverView,
        val title: TextView,
        val artist: TextView,
        val dragHandle: HalcyonVectorIconView,
        var boundGuid: Long,
        var boundItem: QueueTrackItem?
    )
}
