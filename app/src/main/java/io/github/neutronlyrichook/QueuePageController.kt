package io.github.neutronlyrichook

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.Future
import de.robv.android.xposed.XposedBridge

@SuppressLint("ClickableViewAccessibility")
internal class QueuePageController(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    private val rootView: FrameLayout,
    private val handler: Handler,
    private val interpolator: PathInterpolator,
    private val isActive: () -> Boolean,
    private val playerPalette: () -> HalcyonPalette,
    private val coverAccent: () -> Int,
    private val verticalInsets: () -> Pair<Int, Int>,
    private val dismissOtherPopup: () -> Unit,
    private val openMusicMemories: () -> Unit,
    private val openAllSongsSearch: () -> Unit,
    private val observeTouch: (MotionEvent) -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density
    private fun contentColor(): Int = playerPalette().onBackground
    private val cloudAnalysisDescription = "115 曲目通过流式分析，结果仅保存到中子本地曲库，不修改云端文件"

    fun onPageShown(autoFocus: Boolean = true) {
        val locating = autoFocus && activeQueueTab == QueueTab.PLAYLISTS && startPlaylistAutoLocate()
        if (!locating) {
            focusCurrentTrackOnOpen = activeQueueTab != QueueTab.HISTORY
            updateDisplayedQueueList()
        }
        queueNeedsRefresh = true
        historyNeedsRefresh = true
        onLibraryScanProgressChanged()
        loadQueueIfVisible()
    }

    fun onQueueInvalidated() {
        queueNeedsRefresh = true
        loadQueueIfVisible()
    }

    fun onLibraryInvalidated() {
        if (released) return
        libraryRevision++
        historyNeedsRefresh = true
        onQueueInvalidated()
        if (isActive() && isBrowseToolTab(activeQueueTab) && playlistLocateInFlight == 0L) {
            renderCurrentBrowseLevel(restoreScroll = true)
        }
    }

    fun onLibraryScanProgressChanged() {
        if (released) return
        val current = PlaybackStateStore.libraryScanProgress
        val popup = scanProgressPopup
        if (current != null) {
            popup?.bind(current)
        } else if (popup?.displayedProgress?.finished == false) {
            popup.dismiss()
        }
        val progress = current ?: scanProgressPopup?.displayedProgress
        val scanning = progress?.finished == false
        queueScanProgressView.bind(progress)
        queueScanProgressView.visibility =
            if (queueRescanBtn.visibility == View.VISIBLE && progress != null) View.VISIBLE else View.GONE
        queueRescanBtn.isEnabled = !scanning
        queueRescanIcon.setTint(contentColor(), if (scanning) 0.45f else 0.88f)
    }

    fun onPlaybackChanged(trackChanged: Boolean, shuffleChanged: Boolean) {
        if (trackChanged) {
            historyNeedsRefresh = true
            val deferredLocate = playlistLocateDeferred &&
                activeQueueTab == QueueTab.PLAYLISTS &&
                PlaybackStateStore.snapshot.guid != 0L &&
                PlaybackStateStore.isOverlaySessionActive
            if (deferredLocate) {
                startPlaylistAutoLocate()
            } else if (isActive() && isBrowseToolTab(activeQueueTab)) {
                if (focusCurrentTrackOnOpen && renderedBrowse != null) {
                    renderCurrentBrowseLevel(restoreScroll = true)
                } else if (playlistLocateInFlight == 0L) {
                    updateVisibleBrowseTrack()
                }
            }
        }
        if (trackChanged || (shuffleChanged && !PlaybackStateStore.isShuffleTransitionInProgress())) {
            onQueueInvalidated()
        }
    }

    fun applyPalette(palette: HalcyonPalette) {
        val onBg = palette.onBackground
        updateQueueModeButtons()
        updateQueueHeaderTabStyles()
        queueEmptyView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        queueAdapter.setContentColor(onBg)
    }

    fun release() {
        released = true
        cancelPlaylistAutoLocate()
        clearManualFocus()
        actionSheet.dismiss(animate = false)
        choicePopup?.dismiss(animate = false)
        scanProgressPopup?.dismiss(animate = false)
        cancelBrowseRender()
        browseWorker.shutdownNow()
        queueAdapter.release()
    }

    val view: LinearLayout
    val feather: EdgeFeatherFrameLayout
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
    private val queueRescanBtn: FrameLayout
    private val queueRescanIcon: HalcyonVectorIconView
    private val queueScanProgressView: LibraryScanProgressView
    private val queueSearchBtn: FrameLayout
    private val queueSearchBtnIcon: HalcyonVectorIconView
    private val queueSortBtn: FrameLayout
    private val queueSortBtnIcon: HalcyonVectorIconView
    private val queueBreadcrumbCount: TextView
    private val queueSearchBar: LinearLayout
    private val queueSearchInput: EditText
    val listView: QueueDragReorderListView
    private val queueEmptyView: TextView
    private val queueAdapter: QueueAdapter
    private var activeQueueTab: QueueTab = QueueTab.UP_NEXT
    private var focusCurrentTrackOnOpen = false
    private var manualFocusGuid = 0L
    private var playlistLocateSeq = 0L
    private var playlistLocateInFlight = 0L
    private var playlistLocateDeferred = false
    private var libraryRevision = 0L
    private var rawQueueItems: List<QueueTrackItem> = emptyList()
    private var queueNeedsRefresh = true
    private var historyNeedsRefresh = true
    private var queueLoadInProgress = false
    private var rawHistoryItems: List<QueueTrackItem> = emptyList()
    private val browseStacks = LinkedHashMap<QueueTab, ArrayDeque<BrowseLevel>>()
    private val browseSortPreferences = BrowseSortPreferences(activity)
    private val chartStore = ChartRankStore(activity)
    private var pendingChartTarget: ChartImportTarget? = null
    private var browseSortPopup: View? = null
    private var choicePopup: LibraryChoicePopup? = null
    private var scanSourceRequest = 0
    private var scanProgressPopup: LibraryScanProgressPopup? = null
    val isSortPopupOpen: Boolean get() = browseSortPopup != null
    var browseSearchVisible = false
        private set
    private var browseSearchQuery = ""
    private var bpmFilter: BpmFilter? = null
    private var suppressBrowseSearchEvents = false
    private val browseWorker = Executors.newSingleThreadExecutor()
    private val actionSheet = AppleActionSheet(rootView, assets, { verticalInsets().second }, browseWorker)
    private var browseIndex: BrowseIndex? = null // Accessed only on browseWorker.
    private var browseFuture: Future<*>? = null
    private var browseRenderRequest = 0L
    private var playRequest = 0L
    private var released = false
    private var renderedBrowse: BrowsePresentation? = null
    private val runSearch = Runnable { renderCurrentBrowseLevel(restoreScroll = false) }

    private data class BrowsePresentation(
        val levelItems: List<LibraryBrowseItem>,
        val ordered: List<LibraryBrowseItem>,
        val shown: List<LibraryBrowseItem>,
        val sort: BrowseSortMode,
        val isFiltered: Boolean,
        val canDrag: Boolean
    )

    private fun cancelBrowseRender() {
        ++browseRenderRequest
        handler.removeCallbacks(runSearch)
        browseFuture?.cancel(false)
        browseFuture = null
    }

    fun suspendBrowsePage() {
        focusCurrentTrackOnOpen = false
        cancelPlaylistAutoLocate()
        clearManualFocus()
        ++scanSourceRequest
        actionSheet.dismiss(animate = false)
        choicePopup?.dismiss(animate = false)
        scanProgressPopup?.dismiss(animate = false)
        cancelBrowseRender()
        closeBrowseSearch(clearQuery = true, render = false)
    }

    init {
        view = LinearLayout(activity).apply {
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
        // Third pill keeps the `nowplaying_autoplay` icon but now opens the global all-songs search page.
        val (autoPlayPill, autoPlayIcon) = makeModePill("nowplaying_autoplay") {
            openAllSongsSearch()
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
        view.addView(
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
        view.addView(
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
        queueRescanIcon = HalcyonVectorIconView(activity, assets, "ic_browse_rescan", 16f, 16f)
        queueScanProgressView = LibraryScanProgressView(activity).apply {
            setOnClickListener { showScanProgressPopup() }
        }
        queueRescanBtn = FrameLayout(activity).apply {
            visibility = View.GONE
            contentDescription = "增量刷新音乐源，长按全量重扫"
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(14f)
                setColor(0x22FFFFFF)
            }
            addView(queueRescanIcon, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
            setOnClickListener { scanCurrentSources(incremental = true) }
            setOnLongClickListener {
                scanCurrentSources(incremental = false)
                true
            }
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
            queueScanProgressView,
            LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(6) }
        )
        queueBreadcrumbBar.addView(
            queueRescanBtn,
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(8) }
        )
        queueBreadcrumbBar.addView(
            queueSearchBtn,
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(8) }
        )
        queueBreadcrumbBar.addView(
            queueSortBtn,
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) }
        )
        queueBreadcrumbBar.addView(queueBreadcrumbCount)
        view.addView(queueBreadcrumbBar)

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
                    if (isActive() && isBrowseToolTab(activeQueueTab)) {
                        cancelBrowseRender()
                        handler.postDelayed(runSearch, 120L)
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
        view.addView(
            queueSearchBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                marginStart = dp(32)
                marginEnd = dp(32)
                bottomMargin = dp(8)
            }
        )

        feather = EdgeFeatherFrameLayout(activity, topEdgeDp = 6f, bottomEdgeDp = 16f).apply {
            onTouchObserver = { ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    focusCurrentTrackOnOpen = false
                    cancelPlaylistAutoLocate()
                    clearManualFocus()
                }
                observeTouch(ev)
            }
        }
        listView = QueueDragReorderListView(activity)
        queueAdapter = QueueAdapter(activity, assets, handler, coverAccent) { listView.draggingPosition }
        listView.apply {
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
            onDragFinished = { _, finalPos -> handleQueueDragFinished(finalPos) }
            adapter = queueAdapter
            setOnItemLongClickListener { _, view, position, _ ->
                val row = queueAdapter.boundRow(view) ?: queueAdapter.getRow(position)
                when (row) {
                    is QueueDisplayRow.GroupRow -> showGroupActions(row.item)
                    is QueueDisplayRow.TrackRow -> {
                        if (row.item.guid == 0L) return@setOnItemLongClickListener false
                        showTrackActions(row.item)
                        true
                    }
                    else -> false
                }
            }
            setOnItemClickListener { _, view, position, _ ->
                val row = queueAdapter.boundRow(view)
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
        feather.addView(
            listView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        feather.addView(
            queueEmptyView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        view.addView(
            feather,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        browseWorker.execute {
            runCatching { chartStore.ensureMigratedAndLoad() }
            handler.post {
                if (!released && isBrowseToolTab(activeQueueTab)) {
                    renderCurrentBrowseLevel(restoreScroll = true)
                    updateBrowseActionButtons()
                }
            }
        }
    }

    private fun currentLevelsBottomToTop(tab: QueueTab) = browseStacks[tab]?.toList()?.asReversed().orEmpty()

    private fun currentScopeKey(tab: QueueTab, level: BrowseLevel?) = ChartBindingScope.forLevel(tab, level)

    private fun currentChartBinding(tab: QueueTab) =
        chartStore.resolveBindingForStack(tab, currentLevelsBottomToTop(tab))

    private fun isBrowseToolTab(tab: QueueTab): Boolean =
        tab != QueueTab.UP_NEXT && tab != QueueTab.HISTORY

    private fun effectiveSortModeForLevel(tab: QueueTab, level: BrowseLevel?): BrowseSortMode {
        if (tab == QueueTab.BPM && level?.path == null) return BrowseSortMode.NEUTRON_DEFAULT
        val scope = currentScopeKey(tab, level)
        if (level?.path == PlaylistRoot.CHART && browseSortPreferences.selectedForScope(scope) == null) {
            return BrowseSortMode.NEUTRON_DEFAULT
        }
        val hasTracks = level?.hasTracks == true
        val mode = browseSortPreferences.effectiveMode(
            tab, scope, currentChartBinding(tab) != null, hasTracks || ChartBindingScope.isFolder(tab, level)
        )
        return if (!hasTracks && mode.trackOnly && !mode.isChart) BrowseSortMode.NEUTRON_DEFAULT else mode
    }

    /** Tracks absent from the chart keep the last non-chart sort the user picked. */
    private fun fallbackSortModeFor(tab: QueueTab): BrowseSortMode {
        return browseSortPreferences.fallback(tab)
    }

    private fun applyBrowseSortMode(tab: QueueTab, level: BrowseLevel?, mode: BrowseSortMode) {
        val key = currentScopeKey(tab, level)
        if (key != ChartBindingScope.GLOBAL_KEY) browseSortPreferences.setSelectedForScope(key, mode)
        if (key == ChartBindingScope.GLOBAL_KEY || !mode.isChart) browseSortPreferences.select(tab, mode)
        focusCurrentTrackOnOpen = false
        cancelPlaylistAutoLocate()
        clearManualFocus()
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
            focusCurrentTrackOnOpen = false
            cancelPlaylistAutoLocate()
            clearManualFocus()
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

    fun closeBrowseSearch(clearQuery: Boolean, render: Boolean = true) {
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
            if (render && hadQuery && isActive() && isBrowseToolTab(activeQueueTab)) {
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

    fun dismissBrowseSortPopup() {
        val p = browseSortPopup ?: return
        browseSortPopup = null
        rootView.removeView(p)
    }

    fun dismissActionSheet(): Boolean = actionSheet.dismiss()

    fun dismissPopupOverlay(): Boolean {
        val progress = scanProgressPopup
        if (progress != null) {
            progress.dismiss()
            return true
        }
        val choice = choicePopup
        if (choice != null) {
            choice.dismiss()
            return true
        }
        return actionSheet.dismiss()
    }

    private fun showGroupActions(group: LibraryBrowseItem): Boolean {
        if (group.browsePath == PlaylistRoot.MEMORIES) return false
        val key = ChartBindingScope.forGroup(activeQueueTab, group).takeIf {
            isBrowseToolTab(activeQueueTab) && activeQueueTab != QueueTab.MOST_PLAYED &&
                it != ChartBindingScope.GLOBAL_KEY
        }
        // Neutron's Albums tab is TOP:3 but an album container is TYPE:5.
        val isAlbum = group.containerType == 5 && group.containerGuid != 0L
        val canAnalyze = isAlbum || BpmAnalysis.isAnalyzablePlaylistGroup(activeQueueTab, group)
        if (key == null && !canAnalyze) return false

        val actions = buildList {
            if (key != null) add(chartBindingAction(group, key))
            if (isAlbum) {
                val loadAlbumGuids = {
                    MediaDetailRepository.loadAlbumDetail(activity, group.containerGuid, group.title, group.subtitle)
                        ?.tracks.orEmpty().map { it.guid }
                }
                add(AppleSheetAction("ic_am_sheet_playnext", "整张专辑加入稍后播放", viewId = R.id.action_queue_play_album_later) {
                    PlaybackStateStore.addToActiveQueue(activity, playLater = true, loadGuids = loadAlbumGuids)
                })
                add(AppleSheetAction("ic_am_sheet_playnext", "加入队列", viewId = R.id.action_queue_append_album) {
                    PlaybackStateStore.addToActiveQueue(activity, playLater = false, loadGuids = loadAlbumGuids)
                })
            }
            if (canAnalyze) {
                val bpmLabel = if (isAlbum) "分析专辑 BPM" else "分析 BPM"
                add(AppleSheetAction("ic_am_sheet_bpm", bpmLabel, "本地曲目写入曲库和标签。$cloudAnalysisDescription") {
                    BpmAnalysis.startForContainer(activity, group, gain = false)
                })
                if (isAlbum) {
                    add(AppleSheetAction("ic_am_sheet_gain", "专辑增益分析", "本地文件写入曲目和专辑增益标签。$cloudAnalysisDescription") {
                        BpmAnalysis.start(activity, null, gain = true, album = group.containerGuid)
                    })
                } else {
                    add(AppleSheetAction("ic_am_sheet_gain", "计算增益", "${BpmAnalysis.gainLabel()} · $cloudAnalysisDescription") {
                        BpmAnalysis.startForContainer(activity, group, gain = true)
                    })
                }
                if (BpmAnalysis.isRunning) {
                    val detail = BpmAnalysis.currentStatus.ifBlank { "停止添加新的分析任务" }
                    add(AppleSheetAction("ic_am_sheet_stop", "停止当前分析", detail) {
                        BpmAnalysis.stopAdding()
                        Toast.makeText(activity, "已请求停止分析", Toast.LENGTH_SHORT).show()
                    })
                }
            }
        }
        val cover = QueueTrackItem(
            group.coverTrackGuid, group.title, group.subtitle, group.album,
            filePath = group.filePath,
            coverPath = group.coverPath ?: group.iconPath?.takeIf { it.startsWith("/") }
        )
        val fallbackIcon = if (isAlbum) "ic_am_sheet_album" else "ic_playlist_all_folders"
        if (prepareActionSheet()) {
            actionSheet.show(group.title, group.subtitle, cover = cover, coverFallbackIcon = fallbackIcon, actions = actions)
        }
        return true
    }

    private fun showTrackActions(track: QueueTrackItem) {
        if (!prepareActionSheet()) return
        val cloud = isPan115SourcePath(track.filePath) || Pan115Runtime.loaded()?.isPan115Track(track.guid) == true
        val bpmDetail = if (cloud) cloudAnalysisDescription else "写入中子曲库和歌曲 BPM 标签"
        val gainDetail = if (cloud) cloudAnalysisDescription else "写入曲库及文件"
        val actions = listOf(
            AppleSheetAction("ic_am_sheet_playnext", "加入稍后播放", viewId = R.id.action_queue_play_later) {
                PlaybackStateStore.addToActiveQueue(activity, playLater = true) { listOf(track.guid) }
            },
            AppleSheetAction("ic_am_sheet_bpm", "分析 BPM", bpmDetail) {
                BpmAnalysis.start(activity, track.guid)
            },
            AppleSheetAction("ic_am_sheet_gain", "增益计算", "${BpmAnalysis.gainLabel()} · $gainDetail") {
                BpmAnalysis.start(activity, track.guid, gain = true)
            }
        )
        actionSheet.show(track.title, track.artist, track.album, cover = track, actions = actions)
    }

    private fun prepareActionSheet(): Boolean {
        if (released || !isActive() || !rootView.isAttachedToWindow || choicePopup != null || actionSheet.isShowing) return false
        ++scanSourceRequest
        dismissOtherPopup()
        dismissBrowseSortPopup()
        hideKeyboardFrom(queueSearchInput)
        return true
    }

    private fun showLibraryChoices(title: String, content: LibraryChoicePopup.() -> Unit) {
        if (released || !rootView.isAttachedToWindow || choicePopup != null || actionSheet.isShowing) return
        ++scanSourceRequest
        dismissOtherPopup()
        dismissBrowseSortPopup()
        val popup = LibraryChoicePopup(rootView, assets, title) { choicePopup = null }
        popup.content()
        choicePopup = popup
        popup.show()
    }

    private fun showBpmFilter() {
        showLibraryChoices("筛选 BPM") {
            addBpmRange(bpmFilter) { range ->
                bpmFilter = range
                cancelPlaylistAutoLocate()
                clearManualFocus()
                renderCurrentBrowseLevel(restoreScroll = false)
            }
        }
    }

    private fun showBrowseSortPopup(anchor: View) {
        dismissOtherPopup()
        dismissBrowseSortPopup()
        if (!isBrowseToolTab(activeQueueTab)) return

        val tab = activeQueueTab
        val level = browseStacks[tab]?.peek()
        val hasTracks = level == null || level.items.isEmpty() || level.hasTracks
        val scopeKey = currentScopeKey(tab, level)
        val scopeLabel = level?.title?.takeIf { !level.path.isNullOrBlank() } ?: "全局"
        val resolved = currentChartBinding(tab)
        val activeSort = effectiveSortModeForLevel(tab, level)
        val folder = ChartBindingScope.isFolder(tab, level) && level?.items?.any { it.isGroup } == true
        val modes = BrowseSortMode.entries.filter { it.availableIn(tab) && (hasTracks || !it.trackOnly || (folder && it.isChart)) }

        val entries = buildList<BrowseSortPopup.Entry?> {
            if (tab == QueueTab.BPM && hasTracks) {
                add(BrowseSortPopup.Entry(bpmFilter?.let { "筛选：${it.label}" } ?: "筛选 BPM…",
                    selected = bpmFilter != null, onClick = {
                        dismissBrowseSortPopup()
                        showBpmFilter()
                    }))
                add(null)
            }
            modes.forEachIndexed { idx, mode ->
                val modeLabel = if (folder && !hasTracks && mode.isChart) "歌手" + mode.label else mode.labelFor(tab, hasTracks)
                add(BrowseSortPopup.Entry(modeLabel, selected = mode == activeSort, onClick = action@{
                    if (mode.isChart && resolved == null) {
                        dismissBrowseSortPopup()
                        Toast.makeText(activity, "请先为此歌单绑定榜单 TXT", Toast.LENGTH_SHORT).show()
                        openChartBindingChooser(scopeKey, scopeLabel, mode)
                        return@action
                    }
                    dismissBrowseSortPopup()
                    applyBrowseSortMode(tab, level, mode)
                    renderCurrentBrowseLevel(restoreScroll = false)
                }))
                if (idx < modes.lastIndex) add(null)
            }

            add(null)
            if (resolved == null) {
                add(BrowseSortPopup.Entry("当前歌单未绑定榜单 TXT", dim = true))
            } else {
                val r = resolved.record
                val prefix = if (resolved.isInherited) "继承自「${resolved.inheritedFromTitle ?: "父目录"}」" else "当前歌单榜单"
                add(BrowseSortPopup.Entry("$prefix：${r.name}（${r.entryCount} 项）", dim = true))
                val fallbackLabel = fallbackSortModeFor(tab).labelFor(tab, true)
                val subject = if (folder && !hasTracks) "歌手" else "歌曲"
                add(BrowseSortPopup.Entry("未收录${subject}按「$fallbackLabel」排在末尾", dim = true))
            }
            val label = if (resolved?.isInherited == true) "为此目录单独绑定榜单 TXT…" else "导入 / 绑定榜单 TXT…"
            add(BrowseSortPopup.Entry(label, onClick = {
                dismissBrowseSortPopup()
                val applyMode = if (folder && !activeSort.isChart) BrowseSortMode.CHART_ASC else null
                openChartBindingChooser(scopeKey, scopeLabel, applyMode)
            }))
            if (resolved != null && !resolved.isInherited) {
                add(BrowseSortPopup.Entry("解除当前歌单榜单绑定", onClick = {
                    dismissBrowseSortPopup()
                    unbindChartForScope(scopeKey, scopeLabel)
                }))
            }
        }
        val (insetTop, insetBottom) = verticalInsets()
        browseSortPopup = BrowseSortPopup.show(
            activity, assets, rootView, anchor, insetTop, insetBottom, entries, interpolator, ::dismissBrowseSortPopup
        )
    }

    // --- Imported chart (TXT) sorting -------------------------------------

    private fun chartBindingAction(group: LibraryBrowseItem, key: String): AppleSheetAction {
        val snap = chartStore.peekSnapshot()
        val bound = snap.bindings[key]?.let(snap::chartById)
        val label = if (bound == null) "绑定榜单 TXT…" else "更换 / 管理榜单 TXT"
        val detail = if (bound == null) "为此歌单指定专属 TXT 排序榜单"
            else "当前已绑定：${bound.name}（${bound.entryCount} 项）"
        return AppleSheetAction("ic_playlist_chart", label, detail) {
            val mode = if (browseSortPreferences.selectedForScope(key)?.isChart == true) null else BrowseSortMode.CHART_ASC
            handler.post { openChartBindingChooser(key, group.title, mode) }
        }
    }

    private fun openChartBindingChooser(scopeKey: String, scopeLabel: String, autoApplyMode: BrowseSortMode?) {
        if (released) return
        val target = ChartImportTarget(scopeKey, scopeLabel, autoApplyMode)
        val snap = chartStore.peekSnapshot()
        if (snap.charts.isEmpty()) return launchChartImport(target)
        val direct = snap.bindings[scopeKey]
        showLibraryChoices("榜单 TXT · $scopeLabel") {
            addRow("导入新的 TXT 文件…", "从手机存储选择榜单 TXT", accent = true, showChevron = true) { launchChartImport(target) }
            for (chart in snap.charts) {
                val isBound = chart.id == direct
                val suffix = if (isBound) " · 当前已绑定" else ""
                addRow(chart.name, "${chart.entryCount} 项$suffix", selected = isBound) {
                    runChartOperation({ checkNotNull(chartStore.bindExisting(scopeKey, chart.id)) }) {
                        onChartBound(target, it)
                    }
                }
            }
            if (direct != null) {
                addRow("解除此歌单的榜单绑定", "恢复常规排序，不删除榜单文件", danger = true) {
                    unbindChartForScope(scopeKey, scopeLabel)
                }
            }
            addRow("管理 / 删除已导入榜单…", "共 ${snap.charts.size} 份榜单", showChevron = true) {
                handler.post { openChartLibraryManager() }
            }
            addRow("取消") {}
        }
    }

    private fun openChartLibraryManager() {
        val snap = chartStore.peekSnapshot()
        showLibraryChoices("管理 / 删除已导入榜单") {
            for (chart in snap.charts) {
                addRow(chart.name, "${chart.entryCount} 项 · 已绑定 ${snap.bindingCount(chart.id)} 个歌单 · 点击删除", danger = true) {
                    runChartOperation({
                        val scopes = chartStore.peekSnapshot().boundScopeKeysFor(chart.id)
                        check(chartStore.deleteChart(chart.id))
                        scopes
                    }) { scopes ->
                        browseSortPreferences.clearChartModesForScopes(scopes)
                        chartToast("已删除榜单：${chart.name}")
                        if (isBrowseToolTab(activeQueueTab)) refreshChartView()
                    }
                }
            }
            addRow("取消") {}
        }
    }

    private fun <T> runChartOperation(work: () -> T, complete: (T) -> Unit) {
        browseWorker.execute {
            val result = runCatching(work)
            handler.post {
                if (!released && !activity.isFinishing && !activity.isDestroyed) {
                    result.fold(complete) { chartToast("读取或保存榜单失败") }
                }
            }
        }
    }

    private fun chartToast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    private fun isCurrentViewAffectedByScope(key: String): Boolean {
        val tab = activeQueueTab
        if (!isBrowseToolTab(tab)) return false
        if (key == ChartBindingScope.GLOBAL_KEY) return currentScopeKey(tab, browseStacks[tab]?.peek()) == key
        return currentLevelsBottomToTop(tab).any { currentScopeKey(tab, it) == key }
    }

    private fun refreshChartView() {
        focusCurrentTrackOnOpen = false
        clearManualFocus()
        renderCurrentBrowseLevel(restoreScroll = false)
        updateBrowseActionButtons()
    }

    private fun onChartBound(target: ChartImportTarget, record: ChartRecord) {
        target.autoApplyMode?.let { mode ->
            if (target.scopeKey == ChartBindingScope.GLOBAL_KEY) browseSortPreferences.select(activeQueueTab, mode)
            else browseSortPreferences.setSelectedForScope(target.scopeKey, mode)
        }
        chartToast("已为「${target.scopeLabel}」绑定榜单：${record.name}（${record.entryCount} 项）")
        if (isCurrentViewAffectedByScope(target.scopeKey)) refreshChartView()
    }

    private fun unbindChartForScope(scopeKey: String, scopeLabel: String) {
        runChartOperation({ check(chartStore.unbind(scopeKey)) }) {
            browseSortPreferences.clearChartModesForScopes(setOf(scopeKey))
            chartToast("已解除「$scopeLabel」的榜单绑定")
            if (isCurrentViewAffectedByScope(scopeKey)) refreshChartView()
        }
    }

    private fun launchChartImport(target: ChartImportTarget) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        pendingChartTarget = target
        runCatching {
            activity.startActivityForResult(
                Intent.createChooser(intent, "选择榜单 TXT 文件"),
                REQ_CHART_IMPORT
            )
        }.onFailure {
            pendingChartTarget = null
            Toast.makeText(activity, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_CHART_IMPORT) return
        val target = pendingChartTarget
        pendingChartTarget = null
        if (target == null || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        runChartOperation({
            val limit = ChartRepository.MAX_CHART_FILE_BYTES
            val bytes = requireNotNull(activity.contentResolver.openInputStream(uri)).use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (output.size() <= limit) {
                    val n = input.read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
                    if (n < 0) break
                    output.write(buffer, 0, n)
                }
                output.toByteArray()
            }
            if (bytes.size > limit) return@runChartOperation "榜单文件过大（上限 4 MB）" to null
            val record = chartStore.importAndBind(
                target.scopeKey, queryChartDisplayName(uri), ChartRankStore.decodeText(bytes)
            )?.first
            "未识别到有效榜单条目" to record
        }) { (error, record) ->
            if (record == null) chartToast(error) else onChartBound(target, record)
        }
    }

    private fun queryChartDisplayName(uri: Uri): String {
        return runCatching {
            activity.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "榜单.txt"
    }

    private fun updateBrowseActionButtons() {
        val onBg = contentColor()
        val searchActive = browseSearchVisible || browseSearchQuery.isNotBlank()
        (queueSearchBtn.background as? GradientDrawable)?.setColor(
            if (searchActive) 0xE8FFFFFF.toInt() else 0x22FFFFFF
        )
        queueSearchBtnIcon.setTint(
            if (searchActive) 0xFF1A1A1A.toInt() else onBg,
            if (searchActive) 1.0f else 0.88f
        )

        val level = browseStacks[activeQueueTab]?.peek()
        val sortActive = bpmFilter != null || (isBrowseToolTab(activeQueueTab) &&
            effectiveSortModeForLevel(activeQueueTab, level) != BrowseSortMode.NEUTRON_DEFAULT)
        (queueSortBtn.background as? GradientDrawable)?.setColor(
            if (sortActive) 0xE8FFFFFF.toInt() else 0x22FFFFFF
        )
        queueSortBtnIcon.setTint(
            if (sortActive) 0xFF1A1A1A.toInt() else onBg,
            if (sortActive) 1.0f else 0.88f
        )
    }

    private fun scanCurrentSources(incremental: Boolean) {
        if (choicePopup != null || actionSheet.isShowing || PlaybackStateStore.libraryScanProgress?.finished == false) return
        dismissBrowseSortPopup()
        dismissOtherPopup()
        hideKeyboardFrom(queueSearchInput)
        val request = ++scanSourceRequest
        val stack = browseStacks[QueueTab.PLAYLISTS]
        val level = stack?.peek()
        val currentPath = level?.path
        val tracks = level?.takeIf {
            !it.isLoading && it.libraryRevision == libraryRevision && it.allTracks
        }?.items.orEmpty()
        val rootPath = stack?.descendingIterator()?.let {
            if (it.hasNext()) it.next()
            if (it.hasNext()) it.next().path else null
        }
        PlaybackStateStore.loadLibraryScanScope(rootPath, tracks) { scope ->
            if (released || request != scanSourceRequest || !isActive() || activeQueueTab != QueueTab.PLAYLISTS ||
                currentPath != browseStacks[QueueTab.PLAYLISTS]?.peek()?.path || !rootView.isAttachedToWindow ||
                scanProgressPopup != null || PlaybackStateStore.libraryScanProgress?.finished == false
            ) return@loadLibraryScanScope

            if (scope == null || scope.sources.isEmpty()) {
                val message = if (scope == null) "暂时无法读取中子音乐源" else "请先在中子播放器中添加音乐源"
                Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                return@loadLibraryScanScope
            }

            dismissBrowseSortPopup()
            val action = if (incremental) "增强型增量刷新" else "全量重扫"
            val matched = scope.matched.isNotEmpty() &&
                (tracks.isEmpty() || level?.libraryRevision == libraryRevision)
            if (matched && (incremental || scope.matched.singleOrNull()?.isPan115 == true)) {
                requestLibraryUpdate(scope.matched, incremental)
                return@loadLibraryScanScope
            }
            showLibraryChoices("$action · 选择音乐源") {
                addSources(if (matched) scope.matched else scope.sources, action) {
                    requestLibraryUpdate(it, incremental)
                }
            }
        }
    }

    private fun requestLibraryUpdate(sources: List<LibraryScanSource>, incremental: Boolean) {
        val (cloud, local) = sources.partition { it.isPan115 }
        if (cloud.isNotEmpty()) {
            val state = Pan115Runtime.loaded()
            if (state == null) {
                Toast.makeText(activity, "115 网盘服务尚未就绪", Toast.LENGTH_SHORT).show()
            } else {
                val ids = cloud.map { it.guid.toInt() }
                if (state.sync.requestMany(ids, full = !incremental) { message ->
                        if (!released && isActive()) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                    }) {
                    Pan115SettingsViews.showScanProgress(activity, state.sync, assets)
                }
            }
        }
        PlaybackStateStore.requestLibraryUpdate(local, incremental) {
            if (!released && isActive()) {
                val action = if (incremental) "增量刷新" else "全量重扫"
                Toast.makeText(activity, "当前中子版本或状态暂不支持$action", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showScanProgressPopup() {
        val progress = PlaybackStateStore.libraryScanProgress ?: return
        if (scanProgressPopup != null || !isActive() || !rootView.isAttachedToWindow) return
        dismissBrowseSortPopup()
        dismissOtherPopup()
        val popup = LibraryScanProgressPopup(rootView, assets, progress) {
            scanProgressPopup = null
            onLibraryScanProgressChanged()
        }
        scanProgressPopup = popup
        popup.show()
    }

    private fun selectQueueTab(tab: QueueTab) {
        val tabChanged = activeQueueTab != tab
        if (tabChanged) {
            cancelPlaylistAutoLocate()
            clearManualFocus()
            bpmFilter = null
            dismissBrowseSortPopup()
            cancelBrowseRender()
            closeBrowseSearch(clearQuery = true, render = false)
            renderedBrowse = null
            activeQueueTab = tab
            focusCurrentTrackOnOpen = tab != QueueTab.HISTORY
            if (tab == QueueTab.UP_NEXT) queueNeedsRefresh = true
            updateQueueHeaderTabStyles()
        }
        when (tab) {
            QueueTab.MOST_PLAYED -> loadMostPlayed()
            QueueTab.UP_NEXT, QueueTab.HISTORY -> {
                updateQueueBreadcrumbBar()
                updateDisplayedQueueList()
                loadQueueIfVisible()
            }
            QueueTab.PLAYLISTS -> {
                if (tabChanged && startPlaylistAutoLocate()) {
                    updateQueueBreadcrumbBar()
                } else {
                    openBrowseTab(tab)
                }
            }
            QueueTab.RATINGS, QueueTab.ARTISTS, QueueTab.GENRES, QueueTab.BPM, QueueTab.ALBUMS -> {
                openBrowseTab(tab)
            }
        }
    }

    private fun openBrowseTab(tab: QueueTab) {
        val stack = browseStacks.getOrPut(tab) { ArrayDeque() }
        if (stack.isEmpty()) {
            val rootLevel = BrowseLevel(tab.label, null, isLoading = true)
            stack.push(rootLevel)
            loadBrowseLevel(tab, rootLevel)
        } else {
            renderCurrentBrowseLevel(restoreScroll = true)
        }
    }

    fun popBrowseLevelIfPossible(): Boolean {
        val tab = activeQueueTab
        if (tab == QueueTab.UP_NEXT || tab == QueueTab.HISTORY) return false
        val stack = browseStacks[tab] ?: return false
        if (stack.size <= 1) return false
        bpmFilter = null
        dismissBrowseSortPopup()
        cancelBrowseRender()
        closeBrowseSearch(clearQuery = true, render = false)
        focusCurrentTrackOnOpen = false
        cancelPlaylistAutoLocate()
        clearManualFocus()
        stack.pop()
        renderCurrentBrowseLevel(restoreScroll = true)
        return true
    }

    private fun loadMostPlayed() {
        focusCurrentTrackOnOpen = false
        cancelPlaylistAutoLocate()
        clearManualFocus()
        val tab = QueueTab.MOST_PLAYED
        val root = BrowseLevel(tab.label, null, isLoading = true)
        browseStacks[tab] = ArrayDeque<BrowseLevel>().apply { push(root) }
        loadBrowseLevel(tab, root)
    }

    private fun loadBrowseLevel(
        tab: QueueTab,
        level: BrowseLevel,
        restoreScroll: Boolean = false,
        allowRecheck: Boolean = true,
        focusGroup: LibraryBrowseItem? = null
    ) {
        cancelBrowseRender()
        showLoadingLevel()
        updateQueueBreadcrumbBar()

        val requestedRevision = libraryRevision
        PlaybackStateStore.browseLibraryAsync(tab, level.path) { loaded ->
            val manualGuid = if (focusGroup != null && tab != QueueTab.BPM) {
                resolveManualFocusGuid(focusGroup, loaded)
            } else 0L
            val finished = level.copy(
                items = loaded,
                hasTracks = loaded.any { !it.isGroup },
                allTracks = if (loaded.isEmpty()) tab == QueueTab.BPM && level.path != null else loaded.none { it.isGroup },
                isLoading = false,
                libraryRevision = requestedRevision
            )
            handler.post {
                if (released) return@post
                val stack = browseStacks[tab] ?: return@post
                if (stack.peek() !== level) return@post
                stack.pop()
                stack.push(finished)
                if (focusGroup != null && focusCurrentTrackOnOpen) {
                    manualFocusGuid = manualGuid
                }
                val update = PlaybackStateStore.libraryScanProgress
                if (allowRecheck && tab == QueueTab.PLAYLISTS && level.path != null &&
                    update?.finished == true && update.incremental && update.changedSources > 0 &&
                    loaded.size == level.items.size && loaded.indices.all { loaded[it].guid == level.items[it].guid }
                ) {
                    // The host can publish DB_UPDATED before its cached folder contents change.
                    // Re-read the same visible level once, without submitting another refresh.
                    handler.postDelayed({
                        if (!released && isActive() && activeQueueTab == tab &&
                            stack.peek() === finished && libraryRevision == requestedRevision &&
                            PlaybackStateStore.libraryScanProgress?.finished != false
                        ) {
                            val retry = finished.copy(
                                scrollIndex = listView.firstVisiblePosition,
                                scrollTop = listView.getChildAt(0)?.top ?: 0,
                                isLoading = true
                            )
                            stack.pop()
                            stack.push(retry)
                            loadBrowseLevel(tab, retry, restoreScroll = true, allowRecheck = false)
                        }
                    }, 2_200L)
                }
                if (activeQueueTab == tab && isActive()) renderCurrentBrowseLevel(restoreScroll)
            }
        }
    }

    private fun showLoadingLevel() {
        renderedBrowse = null
        listView.dragEnabled = false
        queueAdapter.submit(emptyList(), showDrag = false)
        queueEmptyView.text = "加载中..."
        queueEmptyView.visibility = View.VISIBLE
        listView.visibility = View.INVISIBLE
    }

    fun refreshFavoriteArtists() {
        if (released) return
        val level = browseStacks[QueueTab.ARTISTS]?.peek() ?: return
        if (activeQueueTab == QueueTab.ARTISTS && level.path == null && !level.isLoading) {
            renderCurrentBrowseLevel(restoreScroll = true)
        }
    }

    private fun renderCurrentBrowseLevel(restoreScroll: Boolean) {
        cancelBrowseRender()
        if (released) return
        val request = browseRenderRequest
        val tab = activeQueueTab
        val level = browseStacks[tab]?.peek() ?: return
        updateBrowseActionButtons()
        if (level.isLoading) {
            showLoadingLevel()
            updateQueueBreadcrumbBar()
            return
        }
        if (level.libraryRevision != libraryRevision) {
            val stack = browseStacks.getValue(tab)
            val keepVisiblePosition = restoreScroll && renderedBrowse?.levelItems === level.items
            val loadingLevel = if (keepVisiblePosition) {
                level.copy(
                    scrollIndex = listView.firstVisiblePosition,
                    scrollTop = listView.getChildAt(0)?.top ?: 0,
                    isLoading = true
                )
            } else {
                level.copy(isLoading = true)
            }
            stack.pop()
            stack.push(loadingLevel)
            loadBrowseLevel(tab, loadingLevel, restoreScroll)
            return
        }
        if (renderedBrowse?.levelItems !== level.items) showLoadingLevel()

        val query = browseSearchQuery
        val range = bpmFilter
        val mode = effectiveSortModeForLevel(tab, level)
        val resolvedBinding = currentChartBinding(tab)
        val fallback = fallbackSortModeFor(tab)
        val locateTrack = focusCurrentTrackOnOpen && !browseSearchVisible
        val manualGuid = if (locateTrack) manualFocusGuid else 0L
        browseFuture = browseWorker.submit {
            val startTime = SystemClock.elapsedRealtime()
            val chartForSort = if (mode.isChart && resolvedBinding != null) {
                chartStore.loadChartData(resolvedBinding.record.id)
            } else null
            val sort = BrowseIndex.Sort(mode, chartForSort, fallback, ChartBindingScope.isFolder(tab, level))
            val pinned = if (tab == QueueTab.PLAYLISTS && level.path == null) PlaylistRoot.PINNED else 0
            val index = browseIndex?.takeIf { it.items === level.items }
                ?: BrowseIndex(level.items, pinned) {
                    NeutronLibraryBrowser.loadJoinOrder(activity, tab, level.items)
                }.also { browseIndex = it }
            val favArtists = if (tab == QueueTab.ARTISTS && level.path == null) {
                FavoriteArtistStore.getFavoriteKeys(activity)
            } else {
                emptySet()
            }
            val baseOrdered = index.ordered(sort)
            val ordered = if (favArtists.isNotEmpty()) {
                FavoriteArtistStore.pinFavoritesToTop(baseOrdered, favArtists)
            } else {
                baseOrdered
            }
            val matches = index.filter(ordered, query)
            val shown = if (range == null) matches else matches.filter(range::matches)
            val filtered = query.isNotBlank() || range != null
            val first = ordered.firstOrNull()
            val canDrag = tab != QueueTab.MOST_PLAYED && tab != QueueTab.BPM && !filtered && mode == BrowseSortMode.NEUTRON_DEFAULT && level.allTracks &&
                first != null && (first.containerType == 2 || HookEntry.getLiveActiveContainer()?.let {
                    BrowseQueueOrderPlanner.containersMatch(it.second, it.first, first.containerType, first.containerGuid)
                } == true)
            if (level.items.size >= 10_000) {
                val elapsed = SystemClock.elapsedRealtime() - startTime
                XposedBridge.log(
                    "NeutronLyricHook: browseList count=" + level.items.size +
                        " shown=" + shown.size + " sort=$mode took $elapsed ms"
                )
            }
            val result = BrowsePresentation(level.items, ordered, shown, mode, filtered, canDrag)
            val playingGuid = PlaybackStateStore.snapshot.guid
            val focus = if (locateTrack) PlaylistRoot.focus(level.path, shown, manualGuid, playingGuid) else null
            handler.post {
                if (released || request != browseRenderRequest || activeQueueTab != tab) return@post
                queueAdapter.setFavoriteArtistKeys(favArtists)
                applyBrowsePresentation(result, level, restoreScroll)
                if (focus == null || !focusCurrentTrackOnOpen) return@post
                if ((!focus.saved || level.path == PlaylistRoot.ALL) && playingGuid != PlaybackStateStore.snapshot.guid) {
                    renderCurrentBrowseLevel(restoreScroll = true)
                } else {
                    focusCurrentTrack(focus.guid, focus.position)
                }
            }
        }
    }

    private fun focusCurrentTrack(guid: Long, position: Int) {
        if (!focusCurrentTrackOnOpen || guid == 0L) return
        if (guid != PlaybackStateStore.snapshot.guid && guid != manualFocusGuid) return
        focusCurrentTrackOnOpen = false
        val manual = guid != PlaybackStateStore.snapshot.guid
        manualFocusGuid = 0L
        if (position < 0) return
        queueAdapter.setFocusedTrack(if (manual) guid else 0L)
        listView.setSelectionFromTop(position, 0)
        if (!listView.isLaidOut) {
            // 队列页刚从 GONE 切到 VISIBLE 时，首次布局可能覆盖掉上面的定位。
            listView.post {
                if (!released && position < queueAdapter.count) {
                    listView.setSelectionFromTop(position, 0)
                }
            }
        }
    }

    private fun clearManualFocus() {
        manualFocusGuid = 0L
        queueAdapter.setFocusedTrack(0L)
    }

    /**
     * 手动点进歌单/文件夹时决定滚动目标。
     * “所有歌曲”和当前播放来源优先跟随实时正在播放的歌曲；
     * 否则使用中子为该容器保存的上次播放曲目。
     */
    private fun resolveManualFocusGuid(
        group: LibraryBrowseItem,
        loaded: List<LibraryBrowseItem>
    ): Long {
        val playingGuid = PlaybackStateStore.snapshot.guid
        if (playingGuid != 0L && loaded.any { !it.isGroup && it.guid == playingGuid }) {
            // 0 表示由渲染阶段按最新播放 GUID 在排序后的列表中定位。
            if (group.browsePath == PlaylistRoot.ALL) return 0L
            val live = HookEntry.getLiveActiveContainer()
            val liveType = live?.second?.takeIf { it > 0 } ?: 0
            val liveGuid = live?.first ?: 0L
            if (liveType > 0) {
                val leaf = loaded.firstOrNull { !it.isGroup && it.guid != 0L }
                val matchesGroup = BrowseQueueOrderPlanner.containersMatch(
                    liveType, liveGuid, group.containerType, group.containerGuid
                )
                val matchesLeaf = leaf != null && BrowseQueueOrderPlanner.containersMatch(
                    liveType, liveGuid, leaf.containerType, leaf.containerGuid
                )
                if (matchesGroup || matchesLeaf) return 0L
            }
        }
        return NeutronLibraryBrowser.readContainerLastPlayedGuid(
            activity, group.containerType, group.containerGuid, loaded
        )
    }

    /**
     * 打开“歌单”标签时自动进入正在播放歌曲所在的文件夹/歌单，并在该层滚动到歌曲行。
     * 找不到时安静回退到根层。
     */
    private fun startPlaylistAutoLocate(): Boolean {
        if (released || !isActive() || activeQueueTab != QueueTab.PLAYLISTS || browseSearchVisible) {
            return false
        }
        clearManualFocus()
        val targetGuid = PlaybackStateStore.snapshot.guid
        if (targetGuid == 0L) {
            playlistLocateDeferred = true
            return false
        }
        playlistLocateDeferred = false
        val requestId = ++playlistLocateSeq
        playlistLocateInFlight = requestId
        focusCurrentTrackOnOpen = false
        cancelBrowseRender()
        showLoadingLevel()
        updateQueueBreadcrumbBar()
        val cachedRoot = browseStacks[QueueTab.PLAYLISTS]?.peekLast()
            ?.takeIf { !it.isLoading && it.path == null && it.libraryRevision == libraryRevision }
        PlaybackStateStore.locatePlaylistTrackAsync(
            targetGuid = targetGuid,
            cachedRootItems = cachedRoot?.items,
            isCancelled = {
                released || requestId != playlistLocateSeq ||
                    activeQueueTab != QueueTab.PLAYLISTS || browseSearchVisible
            }
        ) { result ->
            handler.post {
                if (released || requestId != playlistLocateSeq ||
                    activeQueueTab != QueueTab.PLAYLISTS || !isActive() || browseSearchVisible
                ) return@post
                playlistLocateInFlight = 0L
                if (PlaybackStateStore.snapshot.guid != targetGuid) {
                    // 定位期间切歌：按新歌曲重新定位。
                    startPlaylistAutoLocate()
                    return@post
                }
                applyPlaylistLocateResult(result)
            }
        }
        return true
    }

    private fun cancelPlaylistAutoLocate() {
        playlistLocateSeq++
        playlistLocateInFlight = 0L
        playlistLocateDeferred = false
    }

    private fun applyPlaylistLocateResult(result: PlaylistLocateResult) {
        val stack = browseStacks.getOrPut(QueueTab.PLAYLISTS) { ArrayDeque() }
        renderedBrowse = null
        if (result.found && result.levels.isNotEmpty()) {
            stack.clear()
            for (level in result.levels) {
                val parsed = if (level.containerType > 0) null else ChartBindingScope.parseTypeGuidFromPath(level.path)
                stack.push(level.copy(
                    libraryRevision = libraryRevision,
                    containerType = parsed?.first ?: level.containerType,
                    containerGuid = parsed?.second ?: level.containerGuid
                ))
            }
            focusCurrentTrackOnOpen = true
            renderCurrentBrowseLevel(restoreScroll = false)
        } else {
            stack.clear()
            val root = result.rootLevel ?: BrowseLevel(QueueTab.PLAYLISTS.label, null)
            stack.push(root.copy(libraryRevision = libraryRevision))
            focusCurrentTrackOnOpen = false
            renderCurrentBrowseLevel(restoreScroll = true)
        }
    }

    private fun applyBrowsePresentation(result: BrowsePresentation, level: BrowseLevel, restoreScroll: Boolean) {
        queueAdapter.setFocusedTrack(0L)
        renderedBrowse = result
        updateQueueBreadcrumbBar(displayedCount = result.shown.size)
        listView.dragEnabled = result.canDrag
        queueAdapter.submitBrowse(result.shown, result.canDrag)
        val scene = BpmCatalog.scene(level.path)
        queueEmptyView.text = when {
            result.isFiltered -> "未找到匹配项"
            scene != null -> "暂无符合「${scene.title}」节奏的歌曲"
            activeQueueTab == QueueTab.MOST_PLAYED -> "暂无播放次数记录"
            else -> "暂无内容"
        }
        queueEmptyView.visibility = if (result.shown.isEmpty()) View.VISIBLE else View.GONE
        listView.visibility = if (result.shown.isEmpty()) View.INVISIBLE else View.VISIBLE
        if (result.shown.isEmpty()) return
        if (!restoreScroll) {
            listView.setSelectionFromTop(0, 0)
        } else if (level.scrollIndex > 0 || level.scrollTop != 0) {
            listView.setSelectionFromTop(level.scrollIndex.coerceIn(result.shown.indices), level.scrollTop)
        }
    }

    private fun updateVisibleBrowseTrack() {
        queueAdapter.notifyDataSetChanged()
        if (activeQueueTab == QueueTab.MOST_PLAYED || activeQueueTab == QueueTab.BPM) return
        val result = renderedBrowse ?: return
        val first = result.ordered.firstOrNull() ?: return
        if (first.containerType == 2 || result.isFiltered || result.sort != BrowseSortMode.NEUTRON_DEFAULT ||
            browseStacks[activeQueueTab]?.peek()?.allTracks != true
        ) return
        val current = PlaybackStateStore.snapshot.guid
        val request = browseRenderRequest
        browseWorker.execute {
            val canDrag = HookEntry.getLiveActiveContainer()?.let {
                BrowseQueueOrderPlanner.containersMatch(it.second, it.first, first.containerType, first.containerGuid)
            } == true
            if (canDrag == result.canDrag) return@execute
            handler.post {
                if (released || request != browseRenderRequest || renderedBrowse !== result ||
                    PlaybackStateStore.snapshot.guid != current
                ) return@post
                renderedBrowse = result.copy(canDrag = canDrag)
                listView.dragEnabled = canDrag
                queueAdapter.setDragHandleVisible(canDrag)
            }
        }
    }

    private fun updateQueueBreadcrumbBar(
        displayedCount: Int? = null
    ) {
        val stack = browseStacks[activeQueueTab]
        val isToolTab = isBrowseToolTab(activeQueueTab)
        if (activeQueueTab == QueueTab.UP_NEXT || activeQueueTab == QueueTab.HISTORY || stack == null || stack.isEmpty()) {
            queueBreadcrumbBar.visibility = View.GONE
            queueRescanBtn.visibility = View.GONE
            queueScanProgressView.visibility = View.GONE
            queueSearchBtn.visibility = View.GONE
            queueSortBtn.visibility = View.GONE
            if (!isToolTab && browseSearchVisible) {
                closeBrowseSearch(clearQuery = true)
            }
            return
        }
        if (!isToolTab && stack.size <= 1) {
            queueBreadcrumbBar.visibility = View.GONE
            queueRescanBtn.visibility = View.GONE
            queueScanProgressView.visibility = View.GONE
            queueSearchBtn.visibility = View.GONE
            queueSortBtn.visibility = View.GONE
            return
        }
        val showBack = stack.size > 1
        queueBreadcrumbBack.visibility = if (showBack) View.VISIBLE else View.GONE
        val levels = stack.toList().asReversed()
        queueBreadcrumbPath.text = if (showBack) levels.joinToString(" / ") { it.title } else ""

        val topLevel = stack.peek()
        val total = topLevel?.items?.size ?: 0
        val shown = displayedCount ?: renderedBrowse?.takeIf { it.levelItems === topLevel?.items }?.shown?.size
        val suffix = if (topLevel?.allTracks == true) "首" else "项"
        queueBreadcrumbCount.text = if (isToolTab && (browseSearchQuery.isNotBlank() || bpmFilter != null) && shown != null) {
            "$shown/$total $suffix"
        } else {
            "$total $suffix"
        }
        queueRescanBtn.visibility = if (activeQueueTab == QueueTab.PLAYLISTS) View.VISIBLE else View.GONE
        onLibraryScanProgressChanged()
        queueSearchBtn.visibility = if (isToolTab) View.VISIBLE else View.GONE
        val bpmRoot = activeQueueTab == QueueTab.BPM && topLevel?.path == null
        queueSortBtn.visibility = if (isToolTab && !bpmRoot && activeQueueTab != QueueTab.MOST_PLAYED) View.VISIBLE else View.GONE
        queueBreadcrumbBar.visibility = View.VISIBLE
        if (isToolTab) {
            updateBrowseActionButtons()
        }
    }

    private fun handleQueueRowClick(row: QueueDisplayRow) {
        cancelPlaylistAutoLocate()
        clearManualFocus()
        when (row) {
            is QueueDisplayRow.GroupRow -> {
                if (row.item.browsePath == PlaylistRoot.MEMORIES) {
                    dismissBrowseSortPopup()
                    closeBrowseSearch(clearQuery = true, render = true)
                    openMusicMemories()
                    return
                }
                bpmFilter = null
                dismissBrowseSortPopup()
                closeBrowseSearch(clearQuery = true, render = false)
                val tab = activeQueueTab
                val stack = browseStacks.getOrPut(tab) { ArrayDeque() }
                if (!stack.isEmpty()) {
                    val top = stack.pop()
                    val firstIdx = listView.firstVisiblePosition
                    val firstTop = listView.getChildAt(0)?.top ?: 0
                    stack.push(top.copy(scrollIndex = firstIdx, scrollTop = firstTop))
                }
                focusCurrentTrackOnOpen = true
                manualFocusGuid = 0L
                val group = row.item
                val nextLevel = BrowseLevel(
                    group.title, group.browsePath, isLoading = true,
                    containerType = group.containerType, containerGuid = group.containerGuid
                )
                stack.push(nextLevel)
                loadBrowseLevel(tab, nextLevel, focusGroup = group)
            }
            is QueueDisplayRow.TrackRow -> {
                val bItem = row.browseItem
                val request = ++playRequest
                if (bItem == null) {
                    val pool = if (activeQueueTab == QueueTab.HISTORY) rawHistoryItems else rawQueueItems
                    val previousGuid = PlaybackStateStore.snapshot.guid
                    PlaybackStateStore.playQueueTrack(row.item, pool)
                    val track = row.item
                    track.mediaId?.takeIf { it.isNotBlank() }?.let { mediaId ->
                        val item = LibraryBrowseItem(false, track.title, playMediaId = mediaId, guid = track.guid,
                            filePath = track.filePath)
                        retryPan115PlayAfterReload(item, null, request, previousGuid)
                    }
                    return
                }
                val visibleOrder = renderedBrowse ?: return
                browseWorker.execute {
                    val plan = if (bItem.browsePath.startsWith("bpm:") && bItem.browsePath != BpmCatalog.ALL) null
                    else BrowseQueueOrderPlanner.buildBrowsePlayOrderPlan(
                        visibleOrder.ordered, bItem, visibleOrder.sort
                    )
                    handler.post {
                        if (released || request != playRequest) return@post
                        if (plan != null && plan.sortMode != BrowseSortMode.NEUTRON_DEFAULT &&
                            PlaybackStateStore.snapshot.shuffleEnabled
                        ) {
                            Toast.makeText(activity, "随机播放已开启，关闭随机后将按当前排序播放", Toast.LENGTH_SHORT).show()
                        }
                        val previousGuid = PlaybackStateStore.snapshot.guid
                        PlaybackStateStore.playLibraryTrack(bItem, plan)
                        retryPan115PlayAfterReload(bItem, plan, request, previousGuid)
                    }
                }
            }
        }
    }

    private fun retryPan115PlayAfterReload(
        item: LibraryBrowseItem, plan: BrowsePlayOrderPlan?, request: Long, previousGuid: Long
    ) {
        if (item.guid == 0L || item.guid == previousGuid || (!isPan115SourcePath(item.filePath) &&
                Pan115Runtime.loaded()?.isPan115Track(item.guid) != true)) return
        val reloadAt = PlaybackStateStore.lastHostReloadRequestedAtMs
        if (reloadAt <= 0L || SystemClock.elapsedRealtime() - reloadAt >= 2500L) return
        val playId = PlaybackStateStore.libraryPlayRequestId()
        fun isPending() = !released && request == playRequest && playId == PlaybackStateStore.libraryPlayRequestId() &&
            PlaybackStateStore.snapshot.guid == previousGuid
        handler.postDelayed({
            if (isPending()) {
                val elapsed = SystemClock.elapsedRealtime() - PlaybackStateStore.lastHostReloadRequestedAtMs
                handler.postDelayed({ if (isPending()) PlaybackStateStore.playLibraryTrack(item, plan) },
                    maxOf(300L, 2250L - elapsed))
            }
        }, 600L)
    }

    private fun handleQueueDragFinished(finalPos: Int) {
        cancelPlaylistAutoLocate()
        clearManualFocus()
        val currentRows = queueAdapter.currentRows()
        val movedRow = currentRows.getOrNull(finalPos) as? QueueDisplayRow.TrackRow ?: return
        val trackRows = currentRows.mapNotNull { (it as? QueueDisplayRow.TrackRow)?.item }
        if (trackRows.size < 2) return

        val nextRow = (currentRows.getOrNull(finalPos + 1) as? QueueDisplayRow.TrackRow)?.item
        val prevRow = (currentRows.getOrNull(finalPos - 1) as? QueueDisplayRow.TrackRow)?.item
        val anchor = when {
            prevRow != null -> prevRow.guid to true
            nextRow != null -> nextRow.guid to false
            else -> null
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
                    renderedBrowse = renderedBrowse?.copy(
                        levelItems = reorderedBrowse, ordered = reorderedBrowse, shown = reorderedBrowse
                    )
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

    fun updateQueueHeaderTabStyles() {
        val onBg = contentColor()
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
        onLibraryScanProgressChanged()
        updateBrowseActionButtons()
    }

    fun updateQueueListInsets(isLandscapeMode: Boolean, portraitControlsBodyHeightPx: Int) {
        val bottomPad = if (!isLandscapeMode && isActive()) {
            val base = portraitControlsBodyHeightPx.takeIf { it > 0 } ?: dp(248)
            (base + dp(12)).coerceAtLeast(dp(180))
        } else {
            dp(14)
        }
        listView.setPadding(0, 0, 0, bottomPad)
    }

    fun updateQueueModeButtons() {
        val snapshot = PlaybackStateStore.snapshot
        val onBg = contentColor()
        val repeatActive = snapshot.repeatMode != RepeatMode.OFF
        queueRepeatIcon.setDrawable(
            if (snapshot.repeatMode == RepeatMode.ONE) "nowplaying_repeatone" else "nowplaying_repeat"
        )
        updateModePill(queueShufflePill, queueShuffleIcon, snapshot.shuffleEnabled, onBg)
        updateModePill(queueRepeatPill, queueRepeatIcon, repeatActive, onBg)
        updateModePill(queueAutoPlayPill, queueAutoPlayIcon, false, onBg)
    }

    private fun updateModePill(pill: FrameLayout, icon: HalcyonVectorIconView, active: Boolean, onBg: Int) {
        val fill = if (active) HalcyonPalette.withAlpha(onBg, 0.94f) else 0x28FFFFFF
        val background = pill.background as GradientDrawable
        if (background.color?.defaultColor != fill) background.setColor(fill)
        icon.setTint(if (active) 0xFF1A1A1A.toInt() else onBg, if (active) 1f else 0.94f)
    }

    private fun loadQueueIfVisible() {
        if (released || queueLoadInProgress || !isActive() || isBrowseToolTab(activeQueueTab)) return
        val includeHistory = activeQueueTab == QueueTab.HISTORY && historyNeedsRefresh
        if (!queueNeedsRefresh && !includeHistory) return

        queueLoadInProgress = true
        queueNeedsRefresh = false
        if (includeHistory) historyNeedsRefresh = false
        val focusGuid = if (focusCurrentTrackOnOpen && activeQueueTab == QueueTab.UP_NEXT) {
            PlaybackStateStore.snapshot.guid
        } else 0L
        PlaybackStateStore.loadQueueAndHistoryAsync(includeHistory = includeHistory) { loadedQueue, loadedHistory ->
            val currentPosition = if (focusGuid != 0L && loadedQueue.firstOrNull()?.guid == focusGuid) 0 else -1
            handler.post {
                if (released) return@post
                queueLoadInProgress = false
                if (!queueNeedsRefresh) rawQueueItems = loadedQueue
                if (loadedHistory != null && !historyNeedsRefresh) rawHistoryItems = loadedHistory
                if (isActive() && !isBrowseToolTab(activeQueueTab)) {
                    updateDisplayedQueueList()
                    if (activeQueueTab == QueueTab.UP_NEXT && !queueNeedsRefresh) {
                        focusCurrentTrack(focusGuid, currentPosition)
                    }
                    loadQueueIfVisible()
                }
            }
        }
    }

    private fun updateDisplayedQueueList() {
        if (activeQueueTab == QueueTab.PLAYLISTS && playlistLocateInFlight != 0L) return
        when (activeQueueTab) {
            QueueTab.MOST_PLAYED -> loadMostPlayed()
            QueueTab.HISTORY -> {
                listView.dragEnabled = false
                val hist = rawHistoryItems.filterNot {
                    TrackCatalog.isPlaceholderTrackMeta(it.title, it.artist, it.filePath)
                }
                queueAdapter.submitQueue(hist, showDrag = false)
                queueEmptyView.text = "暂无播放历史"
                queueEmptyView.visibility = if (hist.isEmpty()) View.VISIBLE else View.GONE
                listView.visibility = if (hist.isEmpty()) View.INVISIBLE else View.VISIBLE
            }
            QueueTab.UP_NEXT -> {
                val ordered = rawQueueItems
                var nonCur = 0
                for (item in ordered) {
                    if (!item.isCurrent && ++nonCur >= 2) break
                }
                val canDrag = nonCur >= 2
                listView.dragEnabled = canDrag
                queueAdapter.submitQueue(ordered, showDrag = canDrag)
                queueEmptyView.text = "待播清单为空"
                queueEmptyView.visibility = if (ordered.isEmpty()) View.VISIBLE else View.GONE
                listView.visibility = if (ordered.isEmpty()) View.INVISIBLE else View.VISIBLE
            }
            else -> renderCurrentBrowseLevel(restoreScroll = true)
        }
    }

    private companion object {
        const val REQ_CHART_IMPORT = 0x4348
    }
}
