package io.github.neutronlyrichook

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Apple Music-consistent global "全部歌曲" search page mounted inside the Now Playing overlay.
 * Reuses [BrowseIndex] relevance-ranked filtering and [QueueAdapter] rows without disturbing
 * [QueuePageController]'s active browse stack or tab selection.
 */
internal class AllSongsSearchController(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    private val handler: Handler,
    private val rootView: FrameLayout,
    private val isActive: () -> Boolean,
    private val contentColor: () -> Int,
    private val coverAccent: () -> Int,
    private val bottomInset: () -> Int,
    private val observeTouch: (MotionEvent) -> Unit,
    private val dismissOtherPopup: () -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    val view: LinearLayout
    val listView: ListView
    val feather: EdgeFeatherFrameLayout

    private val titleView: TextView
    private val countView: TextView
    private val searchBar: LinearLayout
    private val searchLeadingIcon: HalcyonVectorIconView
    private val searchInput: EditText
    private val searchClearBtn: TextView
    private val emptyView: TextView
    private val adapter: QueueAdapter

    private var released = false
    private var libraryRevision = 0L
    private var loadedRevision = -1L
    private var isLoading = false
    private var allItems: List<LibraryBrowseItem> = emptyList()
    private var searchQuery = ""
    private var suppressInputEvents = false
    private var playRequest = 0L

    private val searchWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NLH-AllSongsSearch").apply { isDaemon = true }
    }
    private val actionSheet = AppleActionSheet(rootView, assets, bottomInset, searchWorker)
    private var browseIndex: BrowseIndex? = null // Accessed only on searchWorker.
    private var filterFuture: Future<*>? = null
    private var filterRequest = 0L
    private val runSearch = Runnable { renderResults(scrollToTop = true) }

    val hasActiveQuery: Boolean
        get() = searchQuery.isNotBlank()

    init {
        view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(0, dp(4), 0, 0)
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(32), dp(6), dp(32), dp(10))
        }
        titleView = TextView(activity).apply {
            text = "搜索全部歌曲"
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTextColor(0xF0FFFFFF.toInt())
            maxLines = 1
        }
        countView = TextView(activity).apply {
            text = ""
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(0x7AFFFFFF)
            maxLines = 1
        }
        headerRow.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(countView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        view.addView(headerRow)

        searchLeadingIcon = HalcyonVectorIconView(activity, assets, "ic_browse_search", 16f, 16f).apply {
            setTint(Color.WHITE, 0.58f)
        }
        searchInput = EditText(activity).apply {
            hint = "搜索歌曲、歌手、专辑..."
            setHintTextColor(0x66FFFFFF)
            setTextColor(0xF2FFFFFF.toInt())
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            setPadding(0, 0, dp(4), 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (suppressInputEvents) return
                    searchQuery = s?.toString().orEmpty()
                    searchClearBtn.visibility = if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                    if (isActive()) {
                        cancelFilter()
                        handler.postDelayed(runSearch, 100L)
                    }
                }
            })
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboard()
                    true
                } else {
                    false
                }
            }
        }
        searchClearBtn = TextView(activity).apply {
            text = "✕"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0x99FFFFFF.toInt())
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                clearQuery(focusInput = true)
            }
        }
        searchBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), 0, dp(8), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(12f)
                setColor(0x2C000000)
                setStroke(dp(1).coerceAtLeast(1), 0x26FFFFFF)
            }
            addView(searchLeadingIcon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(9) })
            addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(searchClearBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        view.addView(
            searchBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                marginStart = dp(32)
                marginEnd = dp(32)
                bottomMargin = dp(10)
            }
        )

        feather = EdgeFeatherFrameLayout(activity, topEdgeDp = 6f, bottomEdgeDp = 16f).apply {
            onTouchObserver = { ev -> observeTouch(ev) }
        }
        adapter = QueueAdapter(activity, assets, handler, coverAccent) { -1 }
        listView = ListView(activity).apply {
            divider = null
            dividerHeight = 0
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, 0, 0, dp(14))
            setSelector(android.R.color.transparent)
            this.adapter = this@AllSongsSearchController.adapter
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) {
                        hideKeyboard()
                    }
                }

                override fun onScroll(
                    view: AbsListView?,
                    firstVisibleItem: Int,
                    visibleItemCount: Int,
                    totalItemCount: Int
                ) = Unit
            })
            setOnItemClickListener { _, rowView, position, _ ->
                val row = this@AllSongsSearchController.adapter.boundRow(rowView)
                    ?: this@AllSongsSearchController.adapter.getRow(position)
                if (row is QueueDisplayRow.TrackRow) {
                    val item = row.browseItem ?: return@setOnItemClickListener
                    playTrack(item)
                }
            }
            setOnItemLongClickListener { _, rowView, position, _ ->
                val row = this@AllSongsSearchController.adapter.boundRow(rowView)
                    ?: this@AllSongsSearchController.adapter.getRow(position)
                val track = (row as? QueueDisplayRow.TrackRow)?.item ?: return@setOnItemLongClickListener false
                if (track.guid == 0L) return@setOnItemLongClickListener false
                showTrackActions(track)
                true
            }
        }
        emptyView = TextView(activity).apply {
            text = "加载中..."
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(0x73FFFFFF)
            gravity = Gravity.CENTER
            isClickable = true
            visibility = View.GONE
            setOnClickListener { hideKeyboard() }
        }
        feather.addView(
            listView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        feather.addView(
            emptyView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        view.addView(feather, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun release() {
        released = true
        cancelFilter()
        actionSheet.dismiss(animate = false)
        hideKeyboard()
        searchWorker.shutdownNow()
        adapter.release()
    }

    fun onPageShown(autoFocusInput: Boolean) {
        ensureLoaded()
        if (autoFocusInput) {
            focusInputAndShowKeyboard()
        }
    }

    fun onPageHidden() {
        cancelFilter()
        actionSheet.dismiss(animate = false)
        hideKeyboard()
    }

    fun clearQuery(focusInput: Boolean = false) {
        searchQuery = ""
        if (searchInput.text?.isNotEmpty() == true) {
            suppressInputEvents = true
            searchInput.setText("")
            suppressInputEvents = false
        }
        searchClearBtn.visibility = View.GONE
        if (isActive()) {
            renderResults(scrollToTop = true)
            if (focusInput) focusInputAndShowKeyboard()
        }
    }

    fun onLibraryInvalidated() {
        handler.post {
            if (released) return@post
            libraryRevision++
            if (isActive()) ensureLoaded()
        }
    }

    fun onPlaybackChanged() {
        if (isActive()) adapter.notifyDataSetChanged()
    }

    fun applyPalette(p: HalcyonPalette) {
        val onBg = p.onBackground
        val lightSurface = Color.red(onBg) < 128
        titleView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.94f))
        countView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.48f))
        searchLeadingIcon.setTint(onBg, 0.58f)
        searchInput.setTextColor(HalcyonPalette.withAlpha(onBg, 0.94f))
        searchInput.setHintTextColor(HalcyonPalette.withAlpha(onBg, 0.44f))
        searchClearBtn.setTextColor(HalcyonPalette.withAlpha(onBg, 0.62f))
        (searchBar.background as? GradientDrawable)?.apply {
            setColor(if (lightSurface) 0x18000000 else 0x2C000000)
            setStroke(dp(1).coerceAtLeast(1), HalcyonPalette.withAlpha(onBg, 0.16f))
        }
        emptyView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        adapter.setContentColor(onBg)
    }

    fun updateListInsets(isLandscapeMode: Boolean, portraitControlsBodyHeightPx: Int) {
        val bottomPad = if (!isLandscapeMode && isActive()) {
            val base = portraitControlsBodyHeightPx.takeIf { it > 0 } ?: dp(248)
            (base + dp(12)).coerceAtLeast(dp(180))
        } else {
            dp(14)
        }
        listView.setPadding(0, 0, 0, bottomPad)
    }

    private fun ensureLoaded() {
        if (released) return
        if (loadedRevision == libraryRevision && !isLoading) {
            renderResults(scrollToTop = false)
            return
        }
        if (isLoading) return
        isLoading = true
        val requestedRevision = libraryRevision
        if (allItems.isEmpty()) {
            countView.text = "加载中..."
            emptyView.text = "正在加载全部歌曲..."
            emptyView.visibility = View.VISIBLE
            listView.visibility = View.INVISIBLE
        }
        PlaybackStateStore.browseLibraryAsync(QueueTab.PLAYLISTS, PlaylistRoot.ALL) { loaded ->
            handler.post {
                if (released) return@post
                isLoading = false
                allItems = loaded
                loadedRevision = requestedRevision
                if (requestedRevision != libraryRevision && isActive()) {
                    ensureLoaded()
                } else if (isActive()) {
                    renderResults(scrollToTop = true)
                }
            }
        }
    }

    private fun renderResults(scrollToTop: Boolean) {
        cancelFilter()
        if (released || isLoading) return
        val items = allItems
        val query = searchQuery
        val request = filterRequest
        filterFuture = searchWorker.submit {
            val index = browseIndex?.takeIf { it.items === items }
                ?: BrowseIndex(items).also { browseIndex = it }
            val shown = index.filter(items, query)
            handler.post {
                if (released || request != filterRequest || !isActive()) return@post
                countView.text = if (query.isNotBlank()) "${shown.size}/${items.size} 首" else "${items.size} 首"
                adapter.submitBrowse(shown, showDrag = false)
                emptyView.text = if (query.isNotBlank()) "未找到匹配歌曲" else "暂无歌曲"
                emptyView.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
                listView.visibility = if (shown.isEmpty()) View.INVISIBLE else View.VISIBLE
                if (scrollToTop && shown.isNotEmpty()) {
                    listView.setSelectionFromTop(0, 0)
                }
            }
        }
    }

    private fun playTrack(item: LibraryBrowseItem) {
        hideKeyboard()
        val request = ++playRequest
        val items = allItems
        searchWorker.execute {
            val plan = BrowseQueueOrderPlanner.buildBrowsePlayOrderPlan(
                items, item, BrowseSortMode.NEUTRON_DEFAULT
            )
            handler.post {
                if (released || request != playRequest) return@post
                val previousGuid = PlaybackStateStore.snapshot.guid
                PlaybackStateStore.playLibraryTrack(item, plan)
                retryPan115PlayAfterReload(item, plan, request, previousGuid)
            }
        }
    }

    private fun retryPan115PlayAfterReload(
        item: LibraryBrowseItem,
        plan: BrowsePlayOrderPlan?,
        request: Long,
        previousGuid: Long
    ) {
        if (item.guid == 0L || item.guid == previousGuid ||
            (!isPan115SourcePath(item.filePath) && Pan115Runtime.loaded()?.isPan115Track(item.guid) != true)
        ) return
        val reloadAt = PlaybackStateStore.lastHostReloadRequestedAtMs
        if (reloadAt <= 0L || SystemClock.elapsedRealtime() - reloadAt >= 2500L) return
        val playId = PlaybackStateStore.libraryPlayRequestId()
        fun isPending() = !released && request == playRequest &&
            playId == PlaybackStateStore.libraryPlayRequestId() &&
            PlaybackStateStore.snapshot.guid == previousGuid
        handler.postDelayed({
            if (isPending()) {
                val elapsed = SystemClock.elapsedRealtime() - PlaybackStateStore.lastHostReloadRequestedAtMs
                handler.postDelayed(
                    { if (isPending()) PlaybackStateStore.playLibraryTrack(item, plan) },
                    maxOf(300L, 2250L - elapsed)
                )
            }
        }, 600L)
    }

    fun dismissActionSheet(): Boolean = actionSheet.dismiss()

    private fun showTrackActions(track: QueueTrackItem) {
        if (released || !isActive() || !rootView.isAttachedToWindow || actionSheet.isShowing) return
        hideKeyboard()
        dismissOtherPopup()
        val cloud = isPan115SourcePath(track.filePath) || Pan115Runtime.loaded()?.isPan115Track(track.guid) == true
        val cloudDesc = "115 曲目会先写入本地索引，再由中子刷新曲库"
        val bpmDetail = if (cloud) cloudDesc else "写入中子曲库和歌曲 BPM 标签"
        val gainDetail = if (cloud) cloudDesc else "写入曲库及文件"
        val actions = buildList {
            add(AppleSheetAction("ic_am_sheet_playnext", "加入稍后播放", viewId = R.id.action_queue_play_later) {
                PlaybackStateStore.addToActiveQueue(activity, playLater = true) { listOf(track.guid) }
            })
            add(AppleSheetAction("ic_am_sheet_bpm", "分析 BPM", bpmDetail) {
                BpmAnalysis.start(activity, track.guid)
            })
            add(AppleSheetAction("ic_am_sheet_gain", "增益计算", "${BpmAnalysis.gainLabel()} · $gainDetail") {
                BpmAnalysis.start(activity, track.guid, gain = true)
            })
            if (BpmAnalysis.isRunning) {
                val detail = BpmAnalysis.currentStatus.ifBlank { "停止添加新的分析任务" }
                add(AppleSheetAction("ic_am_sheet_stop", "停止当前分析", detail) {
                    BpmAnalysis.stopAdding()
                    Toast.makeText(activity, "已请求停止分析", Toast.LENGTH_SHORT).show()
                })
            }
        }
        actionSheet.show(track.title, track.artist, track.album, cover = track, actions = actions)
    }

    private fun cancelFilter() {
        handler.removeCallbacks(runSearch)
        filterRequest++
        filterFuture?.cancel(false)
        filterFuture = null
    }

    private fun focusInputAndShowKeyboard() {
        searchInput.requestFocus()
        searchInput.setSelection(searchInput.text?.length ?: 0)
        searchInput.post {
            if (released || !isActive()) return@post
            runCatching {
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun hideKeyboard() {
        runCatching {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        }
        searchInput.clearFocus()
    }
}
