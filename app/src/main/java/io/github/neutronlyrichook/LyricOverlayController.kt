package io.github.neutronlyrichook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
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
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private const val RECENTER_DELAY_MS = 2000L
private const val LAUNCH_AUTO_OPEN_WAIT_MS = 3000L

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
    private val contentHost: FrameLayout
    private val lyricContainer: EdgeFeatherFrameLayout
    private val lyricListView: ListView
    private val emptyStateView: TextView
    private val adapter = LyricAdapter(activity, assets, displaySettings, ::clearManualScrollLock) { trackOffsetMs }

    // Apple Music Queue & Library Browser page + Global All-Songs Search page + Comments page
    private val queuePage: QueuePageController
    private val queueContainer: LinearLayout get() = queuePage.view
    private val searchPage: AllSongsSearchController
    private val searchContainer: LinearLayout get() = searchPage.view
    private val commentsPage: SongCommentsController
    private val commentsContainer: LinearLayout get() = commentsPage.view
    private var currentPage: NowPlayingPage = NowPlayingPage.LYRICS
    private val isQueuePage: Boolean get() = currentPage == NowPlayingPage.QUEUE
    private val isSearchPage: Boolean get() = currentPage == NowPlayingPage.SEARCH
    private val isCommentsPage: Boolean get() = currentPage == NowPlayingPage.COMMENTS
    private val isLyricsPage: Boolean get() = currentPage == NowPlayingPage.LYRICS
    private var portraitControlsBodyHeightPx = 0
    private var portraitCompactCoverPx = 0
    private var lastHeroPlayingScale: Boolean? = null

    private val appleMorphInterpolator = PathInterpolator(0.32f, 0.68f, 0.20f, 1.0f)
    private var heroVideoHeight = 0
    private var portraitMorphProgress: Float = 1f
    private var portraitMorphAnimator: ValueAnimator? = null
    private var portraitMorphListView: View? = null
    private var portraitMorphUsesCorner: Boolean = false
    private var portraitMorphOpening: Boolean = true
    private var currentHeroPlayScale: Float = 1.0f
    private var heroPlayScaleAnimator: ValueAnimator? = null

    private var activeShell: OverlayShellViews? = null

    private var currentSnapshot: PlaybackSnapshot = PlaybackSnapshot()
    private var hasBoundSnapshot = false
    private val snapshotPending = AtomicBoolean(false)
    private val applyLatestSnapshot = Runnable {
        snapshotPending.set(false)
        applySnapshot(PlaybackStateStore.snapshot, forceScroll = false)
        maybeAutoOpenLyricsOnLaunch()
    }
    private var albumPalette: HalcyonPalette = HalcyonPalette.Default
    private val activePalette: HalcyonPalette
        get() = videoCover.visibleAppearance?.palette ?: albumPalette
    private var backdropUsesVideo = false
    private var lastArtRef: Bitmap? = null
    private var activeLineIndex = -1
    private var activeFocusAdapterPos = -1
    private var userScrollingUntilMs = 0L
    private var isManualScrolling = false
    private var manualFocusUntilRecenter = false
    private var scrollFocusAdapterPos = -1
    private var previewSeekFraction: Float? = null
    private var isResumed = false
    private var bypassedForCurrentOpen = false
    private var isLandscapeMode = false
    private var launchAutoOpenPending = true
    private var launchAutoOpenTimeoutStarted = false
    private val launchAutoOpenTimeoutRunnable = Runnable {
        launchAutoOpenPending = false
    }

    private var qualityChipMode = AudioQualityClassifier.MODE_TIER
    private var translatePopup: FrameLayout? = null
    private var mediaDetailSheet: MediaDetailSheet? = null
    private var artistPickerPopup: LibraryChoicePopup? = null

    private val applyScrollFocusRunnable = Runnable {
        adapter.setScrollFocus(scrollFocusAdapterPos, true)
    }

    private val recenterRunnable = Runnable {
        clearManualScrollFocus()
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
        if (!lyricOffsetSeekMode && !isLandscapeMode && (isLyricsPage || isCommentsPage) && dialog.isShowing &&
            settingsSheet == null && translatePopup == null && previewSeekFraction == null &&
            !(isCommentsPage && commentsPage.isSheetShowing)
        ) {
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
                (isQueue && queuePage.listView.draggingPosition != AdapterView.INVALID_POSITION)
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
                            } else if (isLyricsPage || isCommentsPage) {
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
    private val searchChromeSwipeTracker = PortraitChromeSwipeTracker(isQueue = false)
    private val commentsChromeSwipeTracker = PortraitChromeSwipeTracker(isQueue = false)
    private val queueChromeSwipeTracker = PortraitChromeSwipeTracker(isQueue = true)

    private var insetLeft = 0
    private var insetTop = 0
    private var insetRight = 0
    private var insetBottom = 0

    private val shellLayout = OverlayShellLayout(activity, assets, object : OverlayShellLayout.Actions {
        override val snapshot: PlaybackSnapshot get() = currentSnapshot
        override val settings: LyricDisplaySettings get() = displaySettings
        override val currentPage: NowPlayingPage get() = this@LyricOverlayController.currentPage
        override val compactCoverPx: Int get() = portraitCompactCoverPx
        override val controlsBodyHeightPx: Int get() = portraitControlsBodyHeightPx

        override fun onPortraitControlsHeightChanged(height: Int) {
            portraitControlsBodyHeightPx = height
            updateQueueListInsets()
            updateBottomFeatherForChrome(animate = false)
            applyPortraitMorphFrame(refreshMarquee = false)
        }

        override fun onPortraitLayout(height: Int) {
            if (height > 0) portraitControlsBodyHeightPx = height
            applyPortraitMorphFrame(refreshMarquee = portraitMorphAnimator?.isRunning != true)
        }

        override fun openPage(page: NowPlayingPage) = setActivePage(page, animate = true)
        override fun openMenu() {
            if (!isLandscapeMode) revealPortraitChrome()
            showMenuSheet()
        }

        override fun openAlbumDetail(album: String, artist: String) {
            if (!isLandscapeMode) revealPortraitChrome()
            showAlbumDetailSheet(album, artist)
        }

        override fun openArtistDetail(artist: String) {
            if (!isLandscapeMode) revealPortraitChrome()
            showArtistDetailSheet(artist)
        }

        override fun revealPortraitChrome() = this@LyricOverlayController.revealPortraitChrome()
        override fun openSystemMediaOutput() = this@LyricOverlayController.openSystemMediaOutput()
        override fun closeNeutronLyricsAndDismiss() = this@LyricOverlayController.closeNeutronLyricsAndDismiss()

        override fun toggleQualitySource() {
            if (!isLandscapeMode) revealPortraitChrome()
            qualityChipMode = AudioQualityClassifier.nextChipMode(currentSnapshot.lyrics, qualityChipMode)
            updateQualityChipText()
        }

        override fun resetLyricOffset() {
            if (!isLandscapeMode) revealPortraitChrome()
            if (trackOffsetMs != 0) applyTrackOffsetMs(0, persist = true, allowScroll = false)
        }

        override fun wireSeekBar(bar: HalcyonGlowSeekBar, current: TextView, total: TextView, isPortrait: Boolean) =
            this@LyricOverlayController.wireSeekBar(bar, current, total, isPortrait)

        override fun makeCornerTranslateButton() = this@LyricOverlayController.makeCornerTranslateButton()
        override fun makeCornerVocalButton() = this@LyricOverlayController.makeCornerVocalButton()
    })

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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val back = android.window.OnBackInvokedCallback { handleOverlayBack() }
                setOnShowListener {
                    configureDialogWindow()
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, back
                    )
                }
                setOnDismissListener { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back) }
            } else {
                setOnShowListener { configureDialogWindow() }
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    handleOverlayBack()
                    true
                } else {
                    false
                }
            }
        }

        rootView = object : FrameLayout(activity) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) postOnAnimation { alignLyricsOnOpen() }
            }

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

        videoBackdropView = VideoBackdropView(activity, ::onCoverVideoAlphaChanged)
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
                        handler.removeCallbacks(recenterRunnable)
                        waveAnimator.cancelAndReset(lyricListView)
                        isManualScrolling = true
                        manualFocusUntilRecenter = true
                        userScrollingUntilMs = SystemClock.uptimeMillis() + 3000L
                    } else if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                        if (isManualScrolling) {
                            isManualScrolling = false
                            userScrollingUntilMs = SystemClock.uptimeMillis() + RECENTER_DELAY_MS
                            handler.removeCallbacks(recenterRunnable)
                            handler.postDelayed(recenterRunnable, RECENTER_DELAY_MS)
                        }
                    }
                }

                override fun onScroll(
                    view: AbsListView?,
                    firstVisibleItem: Int,
                    visibleItemCount: Int,
                    totalItemCount: Int
                ) {
                    if (view == null || (!isManualScrolling && !manualFocusUntilRecenter)) return
                    val anchorY = view.paddingTop
                    var closestPos = -1
                    var closestDistance = Int.MAX_VALUE
                    for (index in 0 until visibleItemCount) {
                        val child = view.getChildAt(index) ?: continue
                        val distance = abs(child.top - anchorY)
                        if (distance < closestDistance) {
                            closestDistance = distance
                            closestPos = firstVisibleItem + index
                        }
                    }
                    if (closestPos in 0 until totalItemCount && closestPos != scrollFocusAdapterPos) {
                        scrollFocusAdapterPos = closestPos
                        // ListView can dispatch onScroll while layout requests are blocked.
                        handler.removeCallbacks(applyScrollFocusRunnable)
                        handler.post(applyScrollFocusRunnable)
                    }
                }
            })
            addOnLayoutChangeListener { _, _, t, _, b, _, oldT, _, oldB ->
                val newH = b - t
                val oldH = oldB - oldT
                if (newH > 0 && newH != oldH) {
                    applyLyricViewportPadding(newH)
                    post {
                        val focusPos = currentTargetFocusAdapterPos()
                        if (dialog.isShowing && focusPos >= 0 && !isManualScrolling &&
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
            setOnClickListener {
                LyricoLauncher.openLyricsSearchEditor(activity, currentSnapshot)
            }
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

        queuePage = QueuePageController(
            activity, assets, rootView, handler, appleMorphInterpolator,
            isActive = { isQueuePage && dialog.isShowing },
            playerPalette = { activePalette },
            coverAccent = { albumPalette.accent },
            verticalInsets = { insetTop to insetBottom },
            dismissOtherPopup = ::dismissTranslatePopup,
            openMusicMemories = ::openMusicMemories,
            openAllSongsSearch = { setActivePage(NowPlayingPage.SEARCH, animate = true) },
            observeTouch = queueChromeSwipeTracker::onTouch
        )
        searchPage = AllSongsSearchController(
            activity = activity,
            assets = assets,
            handler = handler,
            rootView = rootView,
            isActive = { isSearchPage && dialog.isShowing },
            contentColor = { activePalette.onBackground },
            coverAccent = { albumPalette.accent },
            bottomInset = { insetBottom },
            observeTouch = searchChromeSwipeTracker::onTouch,
            dismissOtherPopup = ::dismissTranslatePopup
        )
        commentsPage = SongCommentsController(
            activity = activity,
            assets = assets,
            handler = handler,
            rootView = rootView,
            snapshotProvider = { currentSnapshot },
            isActive = { isCommentsPage && dialog.isShowing },
            contentColor = { activePalette.onBackground },
            bottomInset = { insetBottom },
            observeTouch = commentsChromeSwipeTracker::onTouch,
            dismissOtherPopup = ::dismissTranslatePopup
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
            addView(searchContainer)
            addView(commentsContainer)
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
        mediaDetailSheet?.refreshMemoryLayout()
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

        val shell = if (landscape) shellLayout.buildLandscapeShell() else shellLayout.buildPortraitShell()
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
        setActivePage(currentPage, animate = false, fromOrientationChange = true)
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
                setColor(PopupColors.BACKGROUND)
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
                setTint(PopupColors.PRIMARY, if (enabled) 1.0f else 0.42f)
            }
            val labelTv = TextView(activity).apply {
                text = label
                typeface = assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(if (enabled) PopupColors.ACTION else PopupColors.SECONDARY)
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
                val div = View(activity).apply { setBackgroundColor(PopupColors.DIVIDER) }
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

    private fun updateHeaderFavoriteState(shell: OverlayShellViews, onBg: Int) {
        val favorited = currentSnapshot.isFavorited
        val iconName = if (favorited) "ic_nowplaying_favorited" else "ic_nowplaying_favorite"
        val tintAlpha = if (favorited) 1.0f else 0.92f
        shell.headerFavoriteBtn.setDrawable(iconName, 28f, 28f)
        shell.headerFavoriteBtn.setTint(onBg, tintAlpha)
    }

    private fun updateOffsetViews(shell: OverlayShellViews) {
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
                    timeCurrentView.showTime(previewMs)
                    timeRemainingView.showTime(remMs, remaining = true)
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
            PlaybackStateStore.mediaSession.updateActiveLyricOffset(currentTrackOffsetKey, clamped)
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
        if (!lyricOffsetSeekMode && !isLandscapeMode && (isLyricsPage || isCommentsPage) && dialog.isShowing &&
            settingsSheet == null && translatePopup == null && previewSeekFraction == null &&
            !(isCommentsPage && commentsPage.isSheetShowing)
        ) {
            handler.postDelayed(chromeAutoHideRunnable, 4200L)
        }
    }

    private fun updateBottomFeatherForChrome(animate: Boolean) {
        if (isLandscapeMode) {
            lyricContainer.setBottomClearZone(0f, 16f, false)
            searchPage.feather.setBottomClearZone(0f, 16f, false)
            commentsPage.feather.setBottomClearZone(0f, 16f, false)
            queuePage.feather.setBottomClearZone(0f, 16f, false)
            return
        }
        val baseControlsH = portraitControlsBodyHeightPx.takeIf { it > 0 } ?: dp(248)
        val clearPx = if (portraitChromeVisible) (baseControlsH - dp(4)).coerceAtLeast(dp(180)).toFloat() else 0f
        lyricContainer.setBottomClearZone(
            clearPx = clearPx,
            featherDp = if (portraitChromeVisible) 42f else 16f,
            animate = animate
        )
        searchPage.feather.setBottomClearZone(
            clearPx = clearPx,
            featherDp = if (portraitChromeVisible) 34f else 16f,
            animate = animate
        )
        commentsPage.feather.setBottomClearZone(
            clearPx = clearPx,
            featherDp = if (portraitChromeVisible) 34f else 16f,
            animate = animate
        )
        queuePage.feather.setBottomClearZone(
            clearPx = clearPx,
            featherDp = if (portraitChromeVisible) 6f else 16f,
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

    private fun handleOverlayBack() {
        val sheet = settingsSheet
        val detail = mediaDetailSheet
        if (artistPickerPopup != null) {
            artistPickerPopup?.dismiss()
            artistPickerPopup = null
        } else if (detail != null) {
            detail.handleBack()
        } else if (isSearchPage && searchPage.dismissActionSheet()) {
            return
        } else if (isCommentsPage && commentsPage.dismissOverlay()) {
            return
        } else if (isQueuePage && queuePage.dismissPopupOverlay()) {
            return
        } else if (translatePopup != null) {
            dismissTranslatePopup()
        } else if (queuePage.isSortPopupOpen) {
            queuePage.dismissBrowseSortPopup()
        } else if (sheet != null) {
            if (!sheet.handleBack()) {
                dismissMenuSheet()
            }
        } else if (isSearchPage && searchPage.hasActiveQuery) {
            searchPage.clearQuery(focusInput = false)
        } else if (isSearchPage) {
            setActivePage(NowPlayingPage.COVER, animate = true)
        } else if (isCommentsPage) {
            setActivePage(NowPlayingPage.COVER, animate = true)
        } else if (isQueuePage && queuePage.browseSearchVisible) {
            queuePage.closeBrowseSearch(clearQuery = true)
        } else if (isQueuePage && queuePage.popBrowseLevelIfPossible()) {
            // Returned to previous folder/category level inside Queue panel
        } else if (isQueuePage) {
            setActivePage(NowPlayingPage.COVER, animate = true)
        } else {
            closeNeutronLyricsAndDismiss()
        }
    }

    private fun openMusicMemories() {
        dismissTranslatePopup()
        dismissMenuSheet()
        artistPickerPopup?.dismiss(animate = false)
        artistPickerPopup = null
        handler.removeCallbacks(chromeAutoHideRunnable)
        mediaDetailSheet?.dismissImmediate()
        mediaDetailSheet = MediaDetailSheet(
            activity = activity,
            assets = assets,
            hostRoot = rootView,
            initialRoute = MediaDetailRoute.Memories(),
            verticalInsets = { insetTop to insetBottom },
            fallbackCoverBitmap = { null },
            onArtistFavoriteChanged = { queuePage.refreshFavoriteArtists() },
            onDismissed = {
                mediaDetailSheet = null
                if (!isLandscapeMode && isLyricsPage) scheduleChromeAutoHide()
            }
        )
    }

    private fun showAlbumDetailSheet(album: String, artist: String) {
        val cleanAlbum = album.trim()
        if (cleanAlbum.isEmpty()) return
        dismissTranslatePopup()
        dismissMenuSheet()
        artistPickerPopup?.dismiss(animate = false)
        artistPickerPopup = null
        mediaDetailSheet?.dismissImmediate()
        mediaDetailSheet = null
        handler.removeCallbacks(chromeAutoHideRunnable)
        mediaDetailSheet = MediaDetailSheet(
            activity = activity,
            assets = assets,
            hostRoot = rootView,
            initialRoute = MediaDetailRoute.Album(
                albumGuid = 0L,
                albumName = cleanAlbum,
                artistName = artist.trim(),
                currentTrackGuid = currentSnapshot.guid
            ),
            verticalInsets = { insetTop to insetBottom },
            fallbackCoverBitmap = { currentSnapshot.albumArt },
            onArtistFavoriteChanged = { queuePage.refreshFavoriteArtists() },
            onDismissed = {
                mediaDetailSheet = null
                if (!isLandscapeMode && isLyricsPage) scheduleChromeAutoHide()
            }
        )
    }

    private fun showArtistDetailSheet(artist: String) {
        val cleanArtist = artist.trim()
        if (cleanArtist.isEmpty()) return
        dismissTranslatePopup()
        dismissMenuSheet()
        artistPickerPopup?.dismiss(animate = false)
        artistPickerPopup = null
        val names = MediaDetailRepository.splitArtistNames(cleanArtist)
        if (names.size > 1) {
            val popup = LibraryChoicePopup(rootView, assets, "选择歌手") { artistPickerPopup = null }
            for (name in names) {
                popup.addRow(name, showChevron = true) {
                    openSingleArtistDetailSheet(name)
                }
            }
            popup.addRow("取消") {}
            artistPickerPopup = popup
            popup.show()
            return
        }
        openSingleArtistDetailSheet(names.firstOrNull() ?: cleanArtist)
    }

    private fun openSingleArtistDetailSheet(artistName: String) {
        mediaDetailSheet?.dismissImmediate()
        mediaDetailSheet = null
        handler.removeCallbacks(chromeAutoHideRunnable)
        mediaDetailSheet = MediaDetailSheet(
            activity = activity,
            assets = assets,
            hostRoot = rootView,
            initialRoute = MediaDetailRoute.Artist(
                artistGuid = 0L,
                artistName = artistName,
                currentTrackGuid = currentSnapshot.guid
            ),
            verticalInsets = { insetTop to insetBottom },
            fallbackCoverBitmap = { currentSnapshot.albumArt },
            onArtistFavoriteChanged = { queuePage.refreshFavoriteArtists() },
            onDismissed = {
                mediaDetailSheet = null
                if (!isLandscapeMode && isLyricsPage) scheduleChromeAutoHide()
            }
        )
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
            offsetEnabled = offsetKey.isNotBlank() && currentSnapshot.lyrics.lines.isNotEmpty(),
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

    private fun clearManualScrollFocus() {
        handler.removeCallbacks(applyScrollFocusRunnable)
        manualFocusUntilRecenter = false
        scrollFocusAdapterPos = -1
        adapter.setScrollFocus(-1, false)
    }

    private fun clearManualScrollLock() {
        handler.removeCallbacks(recenterRunnable)
        isManualScrolling = false
        userScrollingUntilMs = 0L
        clearManualScrollFocus()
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

    private fun updatePortraitHeaderMetrics(shell: OverlayShellViews) {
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
        mediaDetailSheet?.applyBackdropSettings(displaySettings)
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
        PlaybackStateStore.refreshLyricsAfterExternalEditIfNeeded()
        maybeAutoOpenLyricsOnLaunch()
        syncDialogVisibility(PlaybackStateStore.isLyricsUiVisible)
        applyFullscreenFlag()
        applyHdrWindow()
        updateSongHeaderMarqueeStates()
    }

    private fun maybeAutoOpenLyricsOnLaunch() {
        if (!launchAutoOpenPending) return
        if (!isResumed || activity.isFinishing || activity.isDestroyed) return
        if (!displaySettings.autoOpenLyricsOnLaunch) {
            clearLaunchAutoOpen()
            return
        }
        if (dialog.isShowing || PlaybackStateStore.isLyricsUiVisible) {
            clearLaunchAutoOpen()
            return
        }
        if (!launchAutoOpenTimeoutStarted) {
            launchAutoOpenTimeoutStarted = true
            handler.postDelayed(launchAutoOpenTimeoutRunnable, LAUNCH_AUTO_OPEN_WAIT_MS)
        }
        val snap = PlaybackStateStore.snapshot
        if (snap.guid == 0L && snap.title.isBlank()) return
        clearLaunchAutoOpen()
        PlaybackStateStore.setOverlaySessionActive(true)
    }

    private fun clearLaunchAutoOpen() {
        launchAutoOpenPending = false
        handler.removeCallbacks(launchAutoOpenTimeoutRunnable)
    }

    fun onPause() {
        isResumed = false
        updateCoverVideoActivity()
        handler.removeCallbacks(tickerRunnable)
        handler.removeCallbacks(chromeAutoHideRunnable)
        clearManualScrollLock()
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
        handler.removeCallbacks(launchAutoOpenTimeoutRunnable)
        waveAnimator.cancelAndReset(lyricListView)
        PlaybackStateStore.removeListener(this)
        handler.removeCallbacks(applyLatestSnapshot)
        hdrHelper.release(dialog.window)
        videoCover.release()
        dismissDialogOnly()
        backdropView.release()
        searchPage.release()
        commentsPage.release()
        queuePage.release()
    }

    override fun onSnapshotChanged(snapshot: PlaybackSnapshot) {
        if (snapshotPending.compareAndSet(false, true)) handler.post(applyLatestSnapshot)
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
        handler.post { queuePage.onQueueInvalidated() }
    }

    override fun onLibraryInvalidated() {
        searchPage.onLibraryInvalidated()
        queuePage.onLibraryInvalidated()
    }

    override fun onLibraryScanProgressChanged() {
        queuePage.onLibraryScanProgressChanged()
    }

    private fun syncDialogVisibility(nativeOpen: Boolean) {
        if (!isResumed || activity.isFinishing || activity.isDestroyed) return
        if (nativeOpen && launchAutoOpenPending) clearLaunchAutoOpen()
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

    // The first window focus change can reset ListView's initial selection. Check after
    // touch mode and insets have settled, even when playback is paused and no tick follows.
    private fun alignLyricsOnOpen() {
        if (!dialog.isShowing || !lyricListView.isShown || isManualScrolling ||
            SystemClock.uptimeMillis() < userScrollingUntilMs
        ) return
        val target = activeFocusAdapterPos
        if (target !in 0 until adapter.count) return
        val row = lyricListView.getChildAt(target - lyricListView.firstVisiblePosition)
        if (row == null || row.bottom <= 0 || row.top >= lyricListView.height) {
            scrollToLineAnchored(target, smooth = false)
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
        clearManualScrollLock()
        waveAnimator.cancelAndReset(lyricListView)
        dismissTranslatePopup()
        queuePage.dismissBrowseSortPopup()
        queuePage.suspendBrowsePage()
        searchPage.onPageHidden()
        commentsPage.onPageHidden()
        artistPickerPopup?.dismiss()
        artistPickerPopup = null
        mediaDetailSheet?.dismissImmediate()
        mediaDetailSheet = null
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
        if (landscape) heroVideoHeight = 0
        videoBackdropView.setRegionHeight(heroVideoHeight)
        videoCover.setPlaybackRequested(
            requested = heroVideoHeight > 0 && videoBackdropView.height > 0 &&
                isResumed && dialog.isShowing,
            playing = currentSnapshot.isPlaying,
            onCover = currentPage == NowPlayingPage.COVER,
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
            applyPaletteToShell(shell, palette)
        }
    }

    private fun syncCoverOpacity(shell: OverlayShellViews) {
        val cover = shell.coverView
        cover.alpha = 1f - videoBackdropView.alpha
        cover.visibility = if (cover.alpha == 0f) View.INVISIBLE else View.VISIBLE
    }

    private fun onCoverVideoAlphaChanged(visibilityChanged: Boolean) {
        activeShell?.let { shell ->
            if (visibilityChanged && videoBackdropView.isVideoVisible) shell.coverView.animate().cancel()
            syncCoverOpacity(shell)
        }
        if (visibilityChanged) {
            videoCover.updateSeamSampling()
            applyCoverAppearance()
        }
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

        val metaMorph = computePortraitMetaMorph(t, portraitMorphOpening)
        val metaTargetY = if (metaMorph.atCompactTop) compactMetaY else heroMetaY
        val metaShiftX = if (metaMorph.atCompactTop) compactShiftX else 0f
        metaRow.translationY = metaTargetY
        metaRow.alpha = metaMorph.alpha
        // Size the texture for the final cover, never for the moving compact header.
        val height = (layoutHost.y + stage.y + metaRow.top + heroMetaY).toInt().coerceIn(0, rootView.height)
        if (heroVideoHeight != height) {
            heroVideoHeight = height
            updateCoverVideoActivity()
        }
        videoBackdropView.setMorphProgress(t)
        shell.songHeader.translationX = metaShiftX
        shell.songHeader.setViewportRightTrimPx(metaShiftX, refreshMarquee = refreshMarquee)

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

    private fun pageContentView(page: NowPlayingPage): View? = when (page) {
        NowPlayingPage.COVER -> null
        NowPlayingPage.LYRICS -> lyricContainer
        NowPlayingPage.SEARCH -> searchContainer
        NowPlayingPage.COMMENTS -> commentsContainer
        NowPlayingPage.QUEUE -> queueContainer
    }

    private fun setActivePage(
        page: NowPlayingPage,
        animate: Boolean,
        fromOrientationChange: Boolean = false
    ) {
        dismissTranslatePopup()
        queuePage.dismissBrowseSortPopup()
        if (page != NowPlayingPage.QUEUE) {
            queuePage.suspendBrowsePage()
        }
        if (page != NowPlayingPage.SEARCH) {
            searchPage.onPageHidden()
        }
        if (page != NowPlayingPage.COMMENTS) {
            commentsPage.onPageHidden()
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
                    NowPlayingPage.COVER, NowPlayingPage.SEARCH, NowPlayingPage.QUEUE -> {
                        handler.removeCallbacks(chromeAutoHideRunnable)
                        setPortraitChromeVisible(true, animate = stateChanged && animate)
                    }
                    NowPlayingPage.LYRICS, NowPlayingPage.COMMENTS -> {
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

        updateQueueListInsets()
        if (page == NowPlayingPage.QUEUE) {
            queuePage.onPageShown(autoFocus = !fromOrientationChange)
            queuePage.updateQueueModeButtons()
        } else if (page == NowPlayingPage.SEARCH) {
            searchPage.onPageShown(autoFocusInput = !fromOrientationChange)
        } else if (page == NowPlayingPage.COMMENTS) {
            commentsPage.onPageShown()
        }

        if (page == NowPlayingPage.COVER && !isLandscapeMode) {
            updateHeroCoverPlayScale(currentSnapshot.isPlaying, animate = false)
        }
        updateSongHeaderMarqueeStates()

        val allPages = listOf(lyricContainer, searchContainer, commentsContainer, queueContainer)
        val targetView = pageContentView(page)

        if (!isLandscapeMode) {
            for (v in allPages) v.animate().cancel()
            shell?.portraitCornerActions?.animate()?.cancel()

            if (!animate || !stateChanged || !dialog.isShowing) {
                portraitMorphAnimator?.cancel()
                portraitMorphAnimator = null
                portraitMorphListView = null
                portraitMorphUsesCorner = false
                portraitMorphProgress = if (page == NowPlayingPage.COVER) 0f else 1f

                for (v in allPages) {
                    v.visibility = if (v === targetView) View.VISIBLE else View.GONE
                    v.alpha = 1f
                    v.translationY = 0f
                }

                shell?.portraitCornerActions?.let { c ->
                    c.visibility = if (page == NowPlayingPage.LYRICS) View.VISIBLE else View.GONE
                    c.alpha = 1f
                    c.translationY = 0f
                }
                applyPortraitMorphFrame(refreshMarquee = true)
                return
            }

            if (page == NowPlayingPage.COVER) {
                // LYRICS / SEARCH / QUEUE -> COVER: shrink list out smoothly as cover expands into center
                portraitMorphAnimator?.cancel()
                val outgoingList = pageContentView(prevPage) ?: lyricContainer
                for (v in allPages) {
                    if (v !== outgoingList) {
                        v.visibility = View.GONE
                        v.alpha = 1f
                        v.translationY = 0f
                    }
                }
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
                // COVER -> LYRICS / SEARCH / QUEUE: shrink cover cleanly into top header as list glides in
                portraitMorphAnimator?.cancel()
                val targetList = targetView ?: lyricContainer
                for (v in allPages) {
                    if (v !== targetList) {
                        v.visibility = View.GONE
                        v.alpha = 1f
                        v.translationY = 0f
                    }
                }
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
                // LYRICS <-> SEARCH <-> QUEUE at settled top header
                portraitMorphProgress = 1f
                portraitMorphListView = null
                portraitMorphUsesCorner = false
                applyPortraitMorphFrame(refreshMarquee = false)

                val incoming = targetView ?: lyricContainer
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

                for (outgoing in allPages) {
                    if (outgoing === incoming) continue
                    if (outgoing.visibility == View.VISIBLE) {
                        outgoing.animate()
                            .alpha(0f)
                            .translationY(-dpF(14f))
                            .setDuration(200L)
                            .setInterpolator(appleMorphInterpolator)
                            .withEndAction {
                                if (outgoing !== pageContentView(currentPage)) {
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

        // Landscape mode transitions (Left column always holds Cover/Meta/Controls; right slot swaps Lyrics/Search/Queue)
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
                        if (v !== pageContentView(currentPage)) {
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

    private fun updateFooterPageIcons(shell: OverlayShellViews, onBg: Int) {
        when (currentPage) {
            NowPlayingPage.COVER -> {
                shell.footerLyricsBtn.setDrawable("ic_nowplaying_lyrics", 28f, 28f)
                shell.footerLyricsBtn.setTint(onBg, 0.65f)
                shell.footerCommentsBtn.setTint(onBg, 0.65f)
                shell.footerQueueBtn.setDrawable("ic_nowplaying_queue", 28f, 28f)
                shell.footerQueueBtn.setTint(onBg, 0.65f)
            }
            NowPlayingPage.SEARCH -> {
                // Search-all-songs is opened from the queue pill; no footer button maps to it.
                shell.footerLyricsBtn.setDrawable("ic_nowplaying_lyrics", 28f, 28f)
                shell.footerLyricsBtn.setTint(onBg, 0.72f)
                shell.footerCommentsBtn.setTint(onBg, 0.72f)
                shell.footerQueueBtn.setDrawable("ic_nowplaying_queue", 28f, 28f)
                shell.footerQueueBtn.setTint(onBg, 0.72f)
            }
            NowPlayingPage.COMMENTS -> {
                shell.footerLyricsBtn.setDrawable("ic_nowplaying_lyrics", 28f, 28f)
                shell.footerLyricsBtn.setTint(onBg, 0.72f)
                shell.footerCommentsBtn.setTint(onBg, 0.94f)
                shell.footerQueueBtn.setDrawable("ic_nowplaying_queue", 28f, 28f)
                shell.footerQueueBtn.setTint(onBg, 0.72f)
            }
            NowPlayingPage.QUEUE -> {
                shell.footerLyricsBtn.setDrawable("ic_nowplaying_lyrics", 28f, 28f)
                shell.footerLyricsBtn.setTint(onBg, 0.72f)
                shell.footerCommentsBtn.setTint(onBg, 0.72f)
                shell.footerQueueBtn.setDrawable("ic_nowplaying_queueon", 28f, 28f)
                shell.footerQueueBtn.setTint(onBg, 0.94f)
            }
            NowPlayingPage.LYRICS -> {
                shell.footerLyricsBtn.setDrawable("ic_nowplaying_lyricson", 28f, 28f)
                shell.footerLyricsBtn.setTint(onBg, 0.94f)
                shell.footerCommentsBtn.setTint(onBg, 0.72f)
                shell.footerQueueBtn.setDrawable("ic_nowplaying_queue", 28f, 28f)
                shell.footerQueueBtn.setTint(onBg, 0.72f)
            }
        }
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (!Pan115SettingsViews.onActivityResult(activity, requestCode, resultCode, data)) {
            queuePage.onActivityResult(requestCode, resultCode, data)
        }
    }

    private fun updateQueueListInsets() {
        searchPage.updateListInsets(isLandscapeMode, portraitControlsBodyHeightPx)
        commentsPage.updateListInsets(isLandscapeMode, portraitControlsBodyHeightPx)
        queuePage.updateQueueListInsets(isLandscapeMode, portraitControlsBodyHeightPx)
    }

    private fun applyPaletteToShell(shell: OverlayShellViews, p: HalcyonPalette) {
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
        searchPage.applyPalette(p)
        commentsPage.applyPalette(p)
        queuePage.applyPalette(p)

        emptyStateView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        adapter.setContentColor(onBg)
        applyOffsetSeekModeToShell()
    }

    private fun updateQualityChipText() {
        val shell = activeShell ?: return
        val display = AudioQualityClassifier.resolveChipDisplay(currentSnapshot.lyrics, qualityChipMode)
        shell.qualityChipText.text = display.text
        shell.qualityChipIcon.visibility = if (display.showLosslessIcon) View.VISIBLE else View.GONE
        shell.qualityChipContainer.visibility = View.VISIBLE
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
        // Progress callbacks and seeks move the clock without changing the rest of the UI.
        if (!forceScroll && hasBoundSnapshot && snapshot.hasSamePresentationAs(currentSnapshot)) {
            currentSnapshot = snapshot
            if (isResumed && dialog.isShowing) updateLiveProgressAndHighlight(allowScroll = false)
            return
        }
        hasBoundSnapshot = true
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
            PlaybackStateStore.mediaSession.updateActiveLyricOffset(offsetKey, trackOffsetMs)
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
        updateQualityChipText()
        updateCornerActionStates()
        updateHeaderFavoriteState(shell, activePalette.onBackground)
        queuePage.updateQueueModeButtons()
        commentsPage.onPlaybackChanged()

        if (trackChanged || shuffleChanged) {
            queuePage.onPlaybackChanged(trackChanged, shuffleChanged)
            if (trackChanged) {
                searchPage.onPlaybackChanged()
                mediaDetailSheet?.onPlaybackChanged()
            }
        }

        if (coverChanged && !backdropUsesVideo) applyCoverAppearance()
        shell.coverView.setCoverBitmap(snapshot.albumArt, albumPalette.accent)
        updateCoverVideoActivity()

        if (trackChanged || lyricsChanged || forceScroll) {
            clearManualScrollLock()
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
            shell.timeCurrentView.showTime(posMs)
            shell.timeTotalView.showTime(remMs, remaining = true)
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
        val (visualLineIdx, activeIndices, targetInterlude, focusAdapterPos) = adapter.highlightAt(lyricPosMs)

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
            val holder = tag as? LyricRowHolder ?: continue
            if (holder.boundLineIndex in activeIndices) {
                if (holder.romaTopWordView.visibility == View.VISIBLE) {
                    holder.romaTopWordView.updatePlaybackTime(posMs, active = true)
                }
                if (holder.wordView.visibility == View.VISIBLE) {
                    holder.wordView.updatePlaybackTime(posMs, active = true)
                }
                if (holder.romaBottomWordView.visibility == View.VISIBLE) {
                    holder.romaBottomWordView.updatePlaybackTime(posMs, active = true)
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

    private fun TextView.showTime(ms: Long, remaining: Boolean = false) {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        // Each label has a fixed role and owns its cache across previews and orientation changes.
        if ((tag as? Long) == totalSec) return
        tag = totalSec
        val sec = totalSec % 60L
        val sign = if (remaining) "-" else ""
        text = "$sign${totalSec / 60L}:${sec / 10L}${sec % 10L}"
    }
}

internal data class PortraitMetaMorphState(
    val atCompactTop: Boolean,
    val alpha: Float
)

internal fun computePortraitMetaMorph(progress: Float, opening: Boolean): PortraitMetaMorphState {
    val t = progress.coerceIn(0f, 1f)
    if (t <= 0f) return PortraitMetaMorphState(atCompactTop = false, alpha = 1f)
    if (t >= 1f) return PortraitMetaMorphState(atCompactTop = true, alpha = 1f)
    fun smooth(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }
    return if (opening) {
        when {
            t < 0.34f -> PortraitMetaMorphState(atCompactTop = false, alpha = smooth(1f - t / 0.34f))
            t < 0.56f -> PortraitMetaMorphState(atCompactTop = true, alpha = 0f)
            else -> PortraitMetaMorphState(atCompactTop = true, alpha = smooth((t - 0.56f) / 0.40f))
        }
    } else {
        when {
            t > 0.66f -> PortraitMetaMorphState(atCompactTop = true, alpha = smooth((t - 0.66f) / 0.34f))
            t > 0.44f -> PortraitMetaMorphState(atCompactTop = false, alpha = 0f)
            else -> PortraitMetaMorphState(atCompactTop = false, alpha = smooth((0.44f - t) / 0.40f))
        }
    }
}
