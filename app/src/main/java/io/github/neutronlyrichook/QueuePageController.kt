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
    private val observeTouch: (MotionEvent) -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density
    private fun contentColor(): Int = playerPalette().onBackground

    fun onPageShown() {
        focusCurrentTrackOnOpen = activeQueueTab != QueueTab.HISTORY
        queueNeedsRefresh = true
        historyNeedsRefresh = true
        updateDisplayedQueueList()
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
        if (isActive() && isBrowseToolTab(activeQueueTab)) {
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
            if (isActive() && isBrowseToolTab(activeQueueTab)) {
                if (focusCurrentTrackOnOpen && renderedBrowse != null) {
                    renderCurrentBrowseLevel(restoreScroll = true)
                } else {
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
        scanProgressPopup?.applyPalette(palette)
        choicePopup?.applyPalette(palette)
    }

    fun release() {
        released = true
        choicePopup?.dismiss()
        scanProgressPopup?.dismiss()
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
    private var libraryRevision = 0L
    private var rawQueueItems: List<QueueTrackItem> = emptyList()
    private var queueNeedsRefresh = true
    private var historyNeedsRefresh = true
    private var queueLoadInProgress = false
    private var rawHistoryItems: List<QueueTrackItem> = emptyList()
    private val browseStacks = LinkedHashMap<QueueTab, ArrayDeque<BrowseLevel>>()
    private val browseSortPreferences = BrowseSortPreferences(activity)
    private val chartStore = ChartRankStore(activity)
    private var chartData: ChartSortData? = null
    private var pendingChartImport = false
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
        ++scanSourceRequest
        choicePopup?.dismiss()
        scanProgressPopup?.dismiss()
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
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) focusCurrentTrackOnOpen = false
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
                if (row is QueueDisplayRow.GroupRow) {
                    val album = row.item
                    // Neutron's Albums tab is TOP:3 but an album container is TYPE:5.
                    if (album.containerType != 5 || album.containerGuid == 0L) return@setOnItemLongClickListener false
                    showLibraryChoices(album.title) {
                        addRow("专辑增益分析", "写入曲库及曲目、专辑增益和峰值、参考响度") {
                            BpmAnalysis.start(activity, null, gain = true, album = album.containerGuid)
                        }
                        addRow("取消") {}
                    }
                    return@setOnItemLongClickListener true
                }
                if (row !is QueueDisplayRow.TrackRow) return@setOnItemLongClickListener false
                val track = row.item
                if (track.guid == 0L) return@setOnItemLongClickListener false
                showLibraryChoices(track.title) {
                    addRow("分析 BPM", "写入中子曲库和歌曲 BPM 标签") {
                        BpmAnalysis.start(activity, track.guid)
                    }
                    addRow("增益计算", "${BpmAnalysis.gainLabel()} · 写入曲库及文件") {
                        BpmAnalysis.start(activity, track.guid, gain = true)
                    }
                    addRow("取消") {}
                }
                true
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
            val loadedChart = runCatching { chartStore.load() }.getOrNull()
            handler.post {
                if (!released && chartData == null && loadedChart != null) {
                    chartData = loadedChart
                    if (isActive() && browseSortPreferences.selected(activeQueueTab).isChart) {
                        renderCurrentBrowseLevel(restoreScroll = true)
                    }
                }
            }
        }
    }

    private fun isBrowseToolTab(tab: QueueTab): Boolean =
        tab != QueueTab.UP_NEXT && tab != QueueTab.HISTORY

    private fun effectiveSortModeForLevel(tab: QueueTab, level: BrowseLevel?): BrowseSortMode {
        if (tab == QueueTab.BPM && level?.path == null) return BrowseSortMode.NEUTRON_DEFAULT
        val stored = browseSortPreferences.selected(tab)
        val chosen = if (stored.isChart && chartDataForTab().isEmpty) fallbackSortModeFor(tab) else stored
        val hasTracks = level?.hasTracks == true
        return if (!hasTracks && chosen.trackOnly) BrowseSortMode.NEUTRON_DEFAULT else chosen
    }

    private fun chartDataForTab(): ChartSortData = chartData ?: ChartSortData.EMPTY

    /** Tracks absent from the chart keep the last non-chart sort the user picked. */
    private fun fallbackSortModeFor(tab: QueueTab): BrowseSortMode {
        return browseSortPreferences.fallback(tab)
    }

    private fun applyBrowseSortMode(tab: QueueTab, mode: BrowseSortMode) {
        browseSortPreferences.select(tab, mode)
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

    private fun showLibraryChoices(title: String, content: LibraryChoicePopup.() -> Unit) {
        if (released || !rootView.isAttachedToWindow || choicePopup != null) return
        ++scanSourceRequest
        dismissOtherPopup()
        dismissBrowseSortPopup()
        val popup = LibraryChoicePopup(rootView, assets, title) { choicePopup = null }
        popup.content()
        choicePopup = popup
        popup.show(playerPalette())
    }

    private fun showBpmFilter() {
        showLibraryChoices("筛选 BPM") {
            addBpmRange(bpmFilter) { range ->
                bpmFilter = range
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
        val activeSort = effectiveSortModeForLevel(tab, level)
        val modes = BrowseSortMode.entries.filter { it.availableIn(tab) && (hasTracks || !it.trackOnly) }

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
                add(BrowseSortPopup.Entry(mode.labelFor(hasTracks), selected = mode == activeSort, onClick = action@{
                    if (mode.isChart && chartDataForTab().isEmpty) {
                        dismissBrowseSortPopup()
                        Toast.makeText(activity, "请先导入榜单 TXT 文件", Toast.LENGTH_SHORT).show()
                        launchChartImport()
                        return@action
                    }
                    dismissBrowseSortPopup()
                    applyBrowseSortMode(tab, mode)
                    renderCurrentBrowseLevel(restoreScroll = false)
                }))
                if (idx < modes.lastIndex) add(null)
            }

            val chart = chartDataForTab()
            add(null)
            if (!chart.isEmpty) {
                val chartName = chart.name.ifBlank { "已导入榜单" }
                add(BrowseSortPopup.Entry(
                    "榜单：$chartName（${chart.entries.size} 张专辑）",
                    dim = true
                ))
                val fallbackLabel = fallbackSortModeFor(tab).labelFor(true)
                add(BrowseSortPopup.Entry("未收录歌曲按「$fallbackLabel」排在末尾", dim = true))
            }
            add(BrowseSortPopup.Entry(if (chart.isEmpty) "导入榜单 TXT…" else "更换榜单 TXT…", onClick = {
                dismissBrowseSortPopup()
                launchChartImport()
            }))
            if (!chart.isEmpty) {
                add(BrowseSortPopup.Entry("清除榜单数据", onClick = {
                    dismissBrowseSortPopup()
                    clearImportedChart(tab)
                }))
            }

        }
        val (insetTop, insetBottom) = verticalInsets()
        browseSortPopup = BrowseSortPopup.show(
            activity, assets, rootView, anchor, insetTop, insetBottom, entries, interpolator, ::dismissBrowseSortPopup
        )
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
        browseWorker.execute { runCatching { chartStore.clear() } }
        chartData = ChartSortData.EMPTY
        browseSortPreferences.select(tab, fallbackSortModeFor(tab))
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
        browseWorker.execute {
            val displayName = queryChartDisplayName(uri)
            val bytes = runCatching {
                activity.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            val text = bytes?.takeIf { it.isNotEmpty() }?.let(ChartRankStore::decodeText)
            val parsed = text?.let { ChartSortData.parse(displayName, it) }
            if (text != null && parsed != null && !parsed.isEmpty) {
                runCatching { chartStore.save(displayName, text) }
            }
            handler.post {
                if (!released && !activity.isFinishing && !activity.isDestroyed) handleImportedChart(parsed)
            }
        }
    }

    private fun queryChartDisplayName(uri: Uri): String {
        return runCatching {
            activity.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "榜单.txt"
    }

    private fun handleImportedChart(parsed: ChartSortData?) {
        if (parsed == null) {
            Toast.makeText(activity, "读取文件失败", Toast.LENGTH_SHORT).show()
            return
        }
        if (parsed.isEmpty) {
            Toast.makeText(
                activity,
                "未识别到榜单条目，请使用「1. 歌手 – 专辑 (年份)」格式",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        chartData = parsed
        Toast.makeText(activity, "已导入 ${parsed.entries.size} 张专辑", Toast.LENGTH_SHORT).show()
        if (isActive() && isBrowseToolTab(activeQueueTab)) {
            renderCurrentBrowseLevel(restoreScroll = false)
            updateBrowseActionButtons()
        }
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
        if (choicePopup != null || PlaybackStateStore.libraryScanProgress?.finished == false) return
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
            if (matched && incremental) {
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
        PlaybackStateStore.requestLibraryUpdate(sources, incremental) {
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
        val popup = LibraryScanProgressPopup(rootView, assets, progress, playerPalette()) {
            scanProgressPopup = null
            onLibraryScanProgressChanged()
        }
        scanProgressPopup = popup
        popup.show()
    }

    private fun selectQueueTab(tab: QueueTab) {
        val tabChanged = activeQueueTab != tab
        if (tabChanged) {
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
            QueueTab.PLAYLISTS, QueueTab.RATINGS, QueueTab.ARTISTS, QueueTab.GENRES, QueueTab.BPM, QueueTab.ALBUMS -> {
                val stack = browseStacks.getOrPut(tab) { ArrayDeque() }
                if (stack.isEmpty()) {
                    val rootLevel = BrowseLevel(tab.label, null, isLoading = true)
                    stack.push(rootLevel)
                    loadBrowseLevel(tab, rootLevel)
                } else {
                    renderCurrentBrowseLevel(restoreScroll = true)
                }
            }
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
        stack.pop()
        renderCurrentBrowseLevel(restoreScroll = true)
        return true
    }

    private fun loadMostPlayed() {
        focusCurrentTrackOnOpen = false
        val tab = QueueTab.MOST_PLAYED
        val root = BrowseLevel(tab.label, null, isLoading = true)
        browseStacks[tab] = ArrayDeque<BrowseLevel>().apply { push(root) }
        loadBrowseLevel(tab, root)
    }

    private fun loadBrowseLevel(
        tab: QueueTab,
        level: BrowseLevel,
        restoreScroll: Boolean = false,
        allowRecheck: Boolean = true
    ) {
        cancelBrowseRender()
        showLoadingLevel()
        updateQueueBreadcrumbBar()

        val requestedRevision = libraryRevision
        PlaybackStateStore.browseLibraryAsync(tab, level.path) { loaded ->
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
        val sort = BrowseIndex.Sort(mode, chartData.takeIf { mode.isChart }, fallbackSortModeFor(tab))
        val locateTrack = focusCurrentTrackOnOpen && !browseSearchVisible
        browseFuture = browseWorker.submit {
            val startTime = SystemClock.elapsedRealtime()
            val index = browseIndex?.takeIf { it.items === level.items }
                ?: BrowseIndex(level.items).also { browseIndex = it }
            val ordered = index.ordered(sort)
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
            val currentGuid = if (locateTrack) PlaybackStateStore.snapshot.guid else 0L
            val currentPosition = if (currentGuid != 0L) {
                shown.indexOfFirst { !it.isGroup && it.guid == currentGuid }
            } else -1
            handler.post {
                if (released || request != browseRenderRequest || activeQueueTab != tab) return@post
                applyBrowsePresentation(result, level, restoreScroll)
                if (locateTrack && focusCurrentTrackOnOpen && currentGuid != PlaybackStateStore.snapshot.guid) {
                    renderCurrentBrowseLevel(restoreScroll = true)
                } else {
                    focusCurrentTrack(currentGuid, currentPosition)
                }
            }
        }
    }

    private fun focusCurrentTrack(guid: Long, position: Int) {
        if (!focusCurrentTrackOnOpen || guid == 0L || guid != PlaybackStateStore.snapshot.guid) return
        focusCurrentTrackOnOpen = false
        if (position >= 0) listView.setSelectionFromTop(position, 0)
    }

    private fun applyBrowsePresentation(result: BrowsePresentation, level: BrowseLevel, restoreScroll: Boolean) {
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
            listView.setSelection(0)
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
        when (row) {
            is QueueDisplayRow.GroupRow -> {
                bpmFilter = null
                dismissBrowseSortPopup()
                closeBrowseSearch(clearQuery = true, render = false)
                val stack = browseStacks.getOrPut(activeQueueTab) { ArrayDeque() }
                if (!stack.isEmpty()) {
                    val top = stack.pop()
                    val firstIdx = listView.firstVisiblePosition
                    val firstTop = listView.getChildAt(0)?.top ?: 0
                    stack.push(top.copy(scrollIndex = firstIdx, scrollTop = firstTop))
                }
                val nextLevel = BrowseLevel(row.item.title, row.item.browsePath, isLoading = true)
                stack.push(nextLevel)
                focusCurrentTrackOnOpen = true
                loadBrowseLevel(activeQueueTab, nextLevel)
            }
            is QueueDisplayRow.TrackRow -> {
                val bItem = row.browseItem
                val request = ++playRequest
                if (bItem == null) {
                    val pool = if (activeQueueTab == QueueTab.HISTORY) rawHistoryItems else rawQueueItems
                    PlaybackStateStore.playQueueTrack(row.item, pool)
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
                        PlaybackStateStore.playLibraryTrack(bItem, plan)
                    }
                }
            }
        }
    }

    private fun handleQueueDragFinished(finalPos: Int) {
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
        updateModePill(queueAutoPlayPill, queueAutoPlayIcon, repeatActive, onBg)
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
