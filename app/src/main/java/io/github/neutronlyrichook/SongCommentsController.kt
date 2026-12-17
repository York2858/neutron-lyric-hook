package io.github.neutronlyrichook

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * "评论" page replacing the old All-Songs search entry in the Now Playing footer.
 * Ports the Lyrico SongCommentsScreen feature set (全部/网易云/QQ/酷狗, 歌曲/专辑, 热门/推荐/最新,
 * floor replies, 更换匹配) onto the neutron overlay's View-based Halcyon UI.
 */
internal class SongCommentsController(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    private val handler: Handler,
    private val rootView: FrameLayout,
    private val snapshotProvider: () -> PlaybackSnapshot,
    private val isActive: () -> Boolean,
    private val contentColor: () -> Int,
    private val bottomInset: () -> Int,
    private val observeTouch: (MotionEvent) -> Unit,
    private val dismissOtherPopup: () -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density
    private fun onBgAlpha(fraction: Float): Int = HalcyonPalette.withAlpha(contentColor(), fraction)

    private val repository = SongCommentsRepository()
    private val imageLoader = CommentsImageLoader(handler)
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NLH-SongComments").apply { isDaemon = true }
    }
    private val adapter = SongCommentsAdapter(activity, assets, imageLoader) { comment -> openReplies(comment) }
    private val repliesSheet = CommentRepliesSheet(
        activity = activity,
        assets = assets,
        host = rootView,
        bottomInset = bottomInset,
        onLoadMore = { loadMoreReplies() },
        onDismissRequest = { closeReplies() }
    )
    private val matchSheet = CommentMatchPickerSheet(
        activity = activity,
        assets = assets,
        host = rootView,
        bottomInset = bottomInset,
        imageLoader = imageLoader,
        onQueryChange = { updateMatchQuery(it) },
        onSearch = { searchMatch() },
        onSelect = { chooseMatch(it) },
        onUsePlaying = { matchPlayingSong() },
        onDismissRequest = { closeMatchPicker() }
    )

    val view: LinearLayout
    val feather: EdgeFeatherFrameLayout
    val isSheetShowing: Boolean get() = repliesSheet.isShowing || matchSheet.isShowing

    private val titleView: TextView
    private val changeMatchBtn: TextView
    private val scopeSongTab: TextView
    private val scopeAlbumTab: TextView
    private val sourceChipsRow: LinearLayout
    private val sourceChips = LinkedHashMap<String, TextView>()
    private val sortScroll: HorizontalScrollView
    private val sortChipsRow: LinearLayout
    private val sortChipViews = LinkedHashMap<CommentSort, TextView>()
    private val listView: ListView
    private val footerTextView: TextView
    private val emptyContainer: LinearLayout
    private val emptyMessage: TextView
    private val emptyAction: TextView

    private var released = false
    private var hasLoadedTrack = false
    private var trackKey = ""
    private var requestGeneration = 0L
    private var matchSearchSeq = 0L
    private var repliesRequestSeq = 0L

    private var songTitle = ""
    private var songArtist = ""
    private var songAlbum = ""
    private var songDurationMs = 0L

    private var source: CommentPlatform = CommentPlatform.NE
    private var allSources = true
    private var scope: CommentScope = CommentScope.SONG
    private var sort: CommentSort = CommentSort.HOT
    private var availableSorts: List<CommentSort> = listOf(CommentSort.HOT, CommentSort.LATEST)
    private var renderedSorts: List<CommentSort>? = null
    private var target: PlatformSong? = null
    private var allTargets: Map<CommentPlatform, PlatformSong> = emptyMap()
    private var comments: List<MusicComment> = emptyList()
    private var total = 0
    private var page = 0
    private var isLoading = false
    private var isLoadingMore = false
    private var hasMore = false
    private var error: String? = null
    private var noMatch = false
    private var repliesSupported = true

    private var matchTitle = ""
    private var matchArtist = ""
    private var matchAlbum = ""
    private var matchDurationMs = 0L
    private var matchQuery = ""
    private var matchCandidates: List<PlatformSong> = emptyList()
    private var isSearchingMatch = false
    private var hasSearchedMatch = false

    private data class RepliesRoute(
        val source: CommentPlatform,
        val scope: CommentScope,
        val target: PlatformSong
    )

    private var repliesState: CommentRepliesUiState? = null
    private var repliesRoute: RepliesRoute? = null

    init {
        titleView = TextView(activity).apply {
            text = "评论"
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            maxLines = 1
        }
        changeMatchBtn = TextView(activity).apply {
            text = "更换匹配"
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            includeFontPadding = false
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(14f)
                setColor(0x24FFFFFF)
            }
            setOnClickListener { openMatchPicker() }
        }

        scopeSongTab = makeScopeTab("歌曲") { selectScope(CommentScope.SONG) }
        scopeAlbumTab = makeScopeTab("专辑") { selectScope(CommentScope.ALBUM) }

        sourceChipsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sourceEntries = listOf(
            "ALL" to "全部",
            CommentPlatform.NE.name to CommentPlatform.NE.label,
            CommentPlatform.QM.name to CommentPlatform.QM.label,
            CommentPlatform.KG.name to CommentPlatform.KG.label
        )
        for ((key, label) in sourceEntries) {
            val chip = makePill(label, 13f, 30, 13)
            chip.setOnClickListener {
                if (key == "ALL") selectAllSources() else selectPlatform(CommentPlatform.valueOf(key))
            }
            sourceChips[key] = chip
            sourceChipsRow.addView(
                chip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(8) }
            )
        }

        sortChipsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sortScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalFadingEdgeEnabled = false
            clipToPadding = false
            setPadding(dp(32), 0, dp(32), 0)
            visibility = View.GONE
            addView(sortChipsRow, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        feather = EdgeFeatherFrameLayout(activity, topEdgeDp = 6f, bottomEdgeDp = 16f).apply {
            onTouchObserver = { ev -> observeTouch(ev) }
        }
        footerTextView = TextView(activity).apply {
            gravity = Gravity.CENTER
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
            setPadding(dp(32), dp(18), dp(32), dp(18))
        }
        listView = ListView(activity).apply {
            divider = null
            dividerHeight = 0
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            clipChildren = false
            setPadding(0, 0, 0, dp(14))
            setSelector(android.R.color.transparent)
            addFooterView(footerTextView, null, false)
            adapter = this@SongCommentsController.adapter
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) = Unit

                override fun onScroll(
                    view: AbsListView?,
                    firstVisibleItem: Int,
                    visibleItemCount: Int,
                    totalItemCount: Int
                ) {
                    if (comments.isNotEmpty() && !isLoading && !isLoadingMore && hasMore &&
                        totalItemCount > 0 && firstVisibleItem + visibleItemCount >= totalItemCount - 1
                    ) {
                        load(reset = false)
                    }
                }
            })
        }
        emptyMessage = TextView(activity).apply {
            gravity = Gravity.CENTER
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(dp(4).toFloat(), 1f)
            includeFontPadding = false
        }
        emptyAction = TextView(activity).apply {
            gravity = Gravity.CENTER
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(PopupColors.ACTION)
            includeFontPadding = false
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        emptyContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(24), dp(32), dp(24))
            visibility = View.GONE
            addView(emptyMessage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(emptyAction, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        feather.addView(listView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        feather.addView(emptyContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(32), dp(6), dp(32), dp(10))
            addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(changeMatchBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val scopeWrap = LinearLayout(activity).apply {
            setPadding(dp(32), dp(2), dp(32), dp(4))
        }
        val scopeTrack = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(12f)
                setColor(0x1CFFFFFF)
            }
            addView(scopeSongTab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            addView(scopeAlbumTab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        scopeWrap.addView(scopeTrack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)))
        val sourceScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalFadingEdgeEnabled = false
            clipToPadding = false
            setPadding(dp(32), 0, dp(32), 0)
            addView(sourceChipsRow, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(0, dp(4), 0, 0)
            addView(headerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(scopeWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                sourceScroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                }
            )
            addView(
                sortScroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4)
                }
            )
            addView(feather, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        renderAll()
    }

    private fun roundOutline(radiusDp: Float): ViewOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, dpF(radiusDp))
        }
    }

    private fun makeScopeTab(label: String, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            text = label
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            setOnClickListener { onClick() }
        }

    private fun makePill(text: String, textSizeSp: Float, heightDp: Int, horizontalPaddingDp: Int): TextView =
        TextView(activity).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            setPadding(dp(horizontalPaddingDp), 0, dp(horizontalPaddingDp), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(heightDp / 2f)
                setColor(0x22FFFFFF)
            }
        }

    fun onPageShown() {
        if (released) return
        val snapshot = snapshotProvider()
        val key = trackKeyOf(snapshot)
        if (!hasLoadedTrack || key != trackKey) {
            applyTrackChange(snapshot)
        } else {
            renderAll()
        }
    }

    fun onPageHidden() {
        closeReplies()
        closeMatchPicker()
        hideKeyboard()
    }

    fun onPlaybackChanged() {
        if (released || !isActive()) return
        val snapshot = snapshotProvider()
        val key = trackKeyOf(snapshot)
        if (key != trackKey) {
            applyTrackChange(snapshot)
        }
    }

    fun applyPalette(p: HalcyonPalette) {
        if (released) return
        adapter.setContentColor(p.onBackground)
        renderHeader()
        renderChips()
        renderList(resetScroll = false)
    }

    fun updateListInsets(isLandscapeMode: Boolean, portraitControlsBodyHeightPx: Int) {
        val bottomPad = if (!isLandscapeMode && isActive()) {
            val base = portraitControlsBodyHeightPx.takeIf { it > 0 } ?: dp(248)
            (base + dp(12)).coerceAtLeast(dp(180))
        } else {
            dp(14)
        }
        listView.setPadding(0, 0, 0, bottomPad)
        emptyContainer.setPadding(dp(32), dp(24), dp(32), dp(24) + bottomPad)
    }

    fun dismissOverlay(): Boolean {
        if (repliesSheet.isShowing) {
            closeReplies()
            return true
        }
        if (matchSheet.isShowing) {
            closeMatchPicker()
            return true
        }
        return false
    }

    fun release() {
        if (released) return
        released = true
        requestGeneration++
        matchSearchSeq++
        repliesRequestSeq++
        repliesState = null
        repliesRoute = null
        repliesSheet.dismiss(userInitiated = false)
        matchSheet.dismiss(userInitiated = false)
        hideKeyboard()
        worker.shutdownNow()
        repository.release()
        imageLoader.release()
    }

    private fun trackKeyOf(snapshot: PlaybackSnapshot): String =
        "${snapshot.guid}|${snapshot.title}|${snapshot.artist}|${snapshot.album}|${snapshot.durationMs}"

    /**
     * Track changed while the comments page is visible.
     * In album scope: a new track from the same album (same album title and artist) keeps the loaded
     * album comments untouched; a track from a different album or a different artist's same-named album
     * reloads album comments and never falls back to song scope.
     */
    private fun applyTrackChange(snapshot: PlaybackSnapshot) {
        if (scope == CommentScope.ALBUM && hasLoadedTrack) {
            if (CommentMatchUtils.isSameAlbum(songAlbum, songArtist, snapshot.album, snapshot.artist)) {
                adoptTrackWithoutReload(snapshot)
            } else {
                rebindTrackForAlbum(snapshot)
            }
            return
        }
        bindTrack(snapshot, resetState = true)
        load(reset = true)
    }

    private fun adoptTrackWithoutReload(snapshot: PlaybackSnapshot) {
        trackKey = trackKeyOf(snapshot)
        songTitle = snapshot.title
        songArtist = snapshot.artist
        songAlbum = snapshot.album
        songDurationMs = snapshot.durationMs
        matchTitle = songTitle
        matchArtist = songArtist
        matchAlbum = songAlbum
        matchDurationMs = songDurationMs
        matchQuery = CommentMatchUtils.buildQuery(matchTitle, matchArtist)
        matchCandidates = emptyList()
        isSearchingMatch = false
        hasSearchedMatch = false
    }

    private fun rebindTrackForAlbum(snapshot: PlaybackSnapshot) {
        trackKey = trackKeyOf(snapshot)
        hasLoadedTrack = true
        songTitle = snapshot.title
        songArtist = snapshot.artist
        songAlbum = snapshot.album
        songDurationMs = snapshot.durationMs
        matchTitle = songTitle
        matchArtist = songArtist
        matchAlbum = songAlbum
        matchDurationMs = songDurationMs
        matchQuery = CommentMatchUtils.buildQuery(matchTitle, matchArtist)
        matchCandidates = emptyList()
        isSearchingMatch = false
        hasSearchedMatch = false
        scope = CommentScope.ALBUM
        val sorts = if (allSources) repository.allSourcesSorts else repository.sortsFor(source, scope)
        if (sort !in sorts) sort = sorts.first()
        availableSorts = sorts
        repliesSupported = allSources || repository.supportsReplies(source, scope)
        target = null
        allTargets = emptyMap()
        comments = emptyList()
        total = 0
        page = 0
        isLoading = false
        isLoadingMore = false
        hasMore = false
        error = null
        noMatch = false
        closeReplies()
        closeMatchPicker()
        renderAll()
        load(reset = true)
    }

    private fun bindTrack(snapshot: PlaybackSnapshot, resetState: Boolean) {
        trackKey = trackKeyOf(snapshot)
        hasLoadedTrack = true
        songTitle = snapshot.title
        songArtist = snapshot.artist
        songAlbum = snapshot.album
        songDurationMs = snapshot.durationMs
        if (resetState) {
            source = CommentPlatform.NE
            allSources = true
            scope = CommentScope.SONG
            sort = CommentSort.HOT
            availableSorts = repository.allSourcesSorts
            target = null
            allTargets = emptyMap()
            comments = emptyList()
            total = 0
            page = 0
            isLoading = false
            isLoadingMore = false
            hasMore = false
            error = null
            noMatch = false
            repliesSupported = true
            matchTitle = songTitle
            matchArtist = songArtist
            matchAlbum = songAlbum
            matchDurationMs = songDurationMs
            matchQuery = CommentMatchUtils.buildQuery(matchTitle, matchArtist)
            matchCandidates = emptyList()
            isSearchingMatch = false
            hasSearchedMatch = false
            closeReplies()
            closeMatchPicker()
        }
        renderAll()
    }

    private fun renderAll() {
        renderHeader()
        renderChips()
        renderList(resetScroll = false)
    }

    private fun renderHeader() {
        val onBg = contentColor()
        titleView.text = if (total > 0) "评论（$total）" else "评论"
        titleView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.94f))
        changeMatchBtn.setTextColor(HalcyonPalette.withAlpha(onBg, 0.94f))
        (changeMatchBtn.background as? GradientDrawable)?.apply {
            setColor(0x24FFFFFF)
            setStroke(dp(1).coerceAtLeast(1), HalcyonPalette.withAlpha(onBg, 0.14f))
        }
    }

    private fun renderChips() {
        val onBg = contentColor()
        styleScopeTab(scopeSongTab, scope == CommentScope.SONG, onBg)
        styleScopeTab(scopeAlbumTab, scope == CommentScope.ALBUM, onBg)
        for ((key, chip) in sourceChips) {
            val selected = (key == "ALL" && allSources) ||
                (key != "ALL" && !allSources && key == source.name)
            stylePill(chip, selected, onBg)
        }
        if (renderedSorts != availableSorts) {
            renderedSorts = availableSorts
            sortChipsRow.removeAllViews()
            sortChipViews.clear()
            for (s in availableSorts) {
                val chip = makePill(s.label, 12.5f, 28, 12)
                chip.setOnClickListener { selectSort(s) }
                sortChipViews[s] = chip
                sortChipsRow.addView(
                    chip,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(8) }
                )
            }
        }
        sortScroll.visibility = if (availableSorts.size > 1) View.VISIBLE else View.GONE
        for ((s, chip) in sortChipViews) {
            val selected = s == sort
            chip.typeface = if (selected) assets.sfMedium else assets.sfRegular
            chip.setTextColor(if (selected) PopupColors.ACTION else HalcyonPalette.withAlpha(onBg, 0.60f))
            (chip.background as? GradientDrawable)?.setColor(
                if (selected) HalcyonPalette.withAlpha(PopupColors.ACTION, 0.20f) else 0x1AFFFFFF
            )
        }
    }

    private fun styleScopeTab(tab: TextView, selected: Boolean, onBg: Int) {
        tab.typeface = if (selected) assets.sfSemibold else assets.sfMedium
        tab.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (selected) 14f else 13.5f)
        tab.setTextColor(if (selected) 0xFF1A1A1A.toInt() else HalcyonPalette.withAlpha(onBg, 0.62f))
        tab.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(10f)
            setColor(if (selected) HalcyonPalette.withAlpha(onBg, 0.92f) else Color.TRANSPARENT)
        }
    }

    private fun stylePill(chip: TextView, selected: Boolean, onBg: Int) {
        chip.typeface = if (selected) assets.sfSemibold else assets.sfMedium
        chip.setTextColor(if (selected) 0xFF1A1A1A.toInt() else HalcyonPalette.withAlpha(onBg, 0.72f))
        (chip.background as? GradientDrawable)?.setColor(
            if (selected) HalcyonPalette.withAlpha(onBg, 0.94f) else 0x22FFFFFF
        )
    }

    private fun renderList(resetScroll: Boolean) {
        val onBg = contentColor()
        adapter.setContentColor(onBg)
        when {
            isLoading && comments.isEmpty() -> {
                listView.visibility = View.INVISIBLE
                showEmptyState("加载中…", null, onBg, null)
            }
            noMatch -> {
                listView.visibility = View.INVISIBLE
                showEmptyState("没找到这首歌，可点「更换匹配」指定", "更换匹配", onBg) { openMatchPicker() }
            }
            error != null && comments.isEmpty() -> {
                listView.visibility = View.INVISIBLE
                showEmptyState("评论加载失败", "重试", onBg) { retry() }
            }
            comments.isEmpty() -> {
                listView.visibility = View.INVISIBLE
                showEmptyState("暂无评论", null, onBg, null)
            }
            else -> {
                emptyContainer.visibility = View.GONE
                listView.visibility = View.VISIBLE
                adapter.submitComments(comments)
                renderFooter(onBg)
                if (resetScroll) {
                    listView.post { listView.setSelectionFromTop(0, 0) }
                }
            }
        }
    }

    private fun showEmptyState(message: String, action: String?, onBg: Int, onAction: (() -> Unit)?) {
        emptyContainer.visibility = View.VISIBLE
        emptyMessage.text = message
        emptyMessage.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        if (action != null && onAction != null) {
            emptyAction.visibility = View.VISIBLE
            emptyAction.text = action
            emptyAction.setOnClickListener { onAction() }
        } else {
            emptyAction.visibility = View.GONE
            emptyAction.setOnClickListener(null)
        }
    }

    private fun renderFooter(onBg: Int) {
        footerTextView.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        footerTextView.isClickable = false
        footerTextView.setOnClickListener(null)
        when {
            isLoadingMore || hasMore -> footerTextView.text = "加载中…"
            error != null -> {
                footerTextView.text = "评论加载失败 · 重试"
                footerTextView.setTextColor(PopupColors.ACTION)
                footerTextView.isClickable = true
                footerTextView.setOnClickListener { retry() }
            }
            else -> footerTextView.text = "没有更多了"
        }
    }

    private fun selectAllSources() {
        if (allSources) return
        val sorts = repository.allSourcesSorts
        allSources = true
        sort = if (sort in sorts) sort else sorts.first()
        availableSorts = sorts
        comments = emptyList()
        total = 0
        page = 0
        hasMore = false
        error = null
        noMatch = false
        closeReplies()
        load(reset = true)
    }

    private fun selectPlatform(platform: CommentPlatform) {
        if (!allSources && source == platform) return
        source = platform
        allSources = false
        target = allTargets[platform]
        comments = emptyList()
        total = 0
        page = 0
        hasMore = false
        error = null
        noMatch = false
        closeReplies()
        load(reset = true)
    }

    private fun selectScope(newScope: CommentScope) {
        if (scope == newScope) return
        scope = newScope
        val sorts = if (allSources) repository.allSourcesSorts else repository.sortsFor(source, newScope)
        sort = if (sort in sorts) sort else sorts.first()
        availableSorts = sorts
        repliesSupported = allSources || repository.supportsReplies(source, newScope)
        comments = emptyList()
        total = 0
        page = 0
        hasMore = false
        error = null
        noMatch = false
        closeReplies()
        closeMatchPicker()
        matchCandidates = emptyList()
        hasSearchedMatch = false
        load(reset = true)
    }

    private fun selectSort(newSort: CommentSort) {
        if (sort == newSort || newSort !in availableSorts) return
        sort = newSort
        comments = emptyList()
        total = 0
        page = 0
        hasMore = false
        error = null
        closeReplies()
        load(reset = true)
    }

    private fun retry() {
        load(reset = true)
    }

    private fun load(reset: Boolean) {
        if (released) return
        val currentSorts = if (allSources) repository.allSourcesSorts else repository.sortsFor(source, scope)
        val effectiveSort = if (sort in currentSorts) sort else currentSorts.first()
        sort = effectiveSort
        availableSorts = currentSorts
        if (reset) {
            requestGeneration++
            isLoading = true
            isLoadingMore = false
            error = null
            noMatch = false
            closeReplies()
        } else {
            if (isLoading || isLoadingMore || !hasMore) return
            isLoadingMore = true
            error = null
        }
        val gen = requestGeneration
        val sourceAtRequest = source
        val scopeAtRequest = scope
        val allSourcesAtRequest = allSources
        val sortAtRequest = sort
        val nextPage = if (reset) 1 else page + 1
        val matchTitleSnap = matchTitle
        val matchArtistSnap = matchArtist
        val matchAlbumSnap = matchAlbum
        val matchDurationSnap = matchDurationMs
        val allTargetsSnap = allTargets
        val targetSnap = target
        val pageSize = 20
        renderAll()

        worker.execute {
            if (allSourcesAtRequest) {
                val targets: Map<CommentPlatform, PlatformSong> = if (reset) {
                    val resolved = runCatching {
                        repository.resolveAllTargets(matchTitleSnap, matchArtistSnap, matchAlbumSnap, matchDurationSnap)
                    }.getOrDefault(emptyMap())
                    val merged = LinkedHashMap<CommentPlatform, PlatformSong>()
                    merged.putAll(resolved)
                    merged.putAll(allTargetsSnap)
                    merged
                } else {
                    allTargetsSnap
                }
                if (targets.isEmpty()) {
                    handler.post {
                        if (released || gen != requestGeneration) return@post
                        isLoading = false
                        isLoadingMore = false
                        noMatch = true
                        error = null
                        renderAll()
                    }
                    return@execute
                }
                handler.post {
                    if (released || gen != requestGeneration) return@post
                    if (scope != scopeAtRequest || allSources != allSourcesAtRequest) return@post
                    allTargets = targets
                    if (target == null) target = targets[sourceAtRequest] ?: targets.values.firstOrNull()
                    renderHeader()
                    renderList(resetScroll = false)
                }
                val result = repository.loadAllComments(targets, scopeAtRequest, nextPage, sortAtRequest, pageSize)
                handleLoadResult(result, gen, reset, sourceAtRequest, scopeAtRequest, allSourcesAtRequest, sortAtRequest)
            } else {
                var resolvedTarget = targetSnap?.takeIf { it.platform == sourceAtRequest }
                if (resolvedTarget == null) {
                    resolvedTarget = runCatching {
                        repository.resolveBestMatch(
                            matchTitleSnap, matchArtistSnap, matchAlbumSnap, matchDurationSnap, sourceAtRequest
                        )
                    }.getOrNull()
                }
                val matched = resolvedTarget
                if (matched == null) {
                    handler.post {
                        if (released || gen != requestGeneration) return@post
                        isLoading = false
                        isLoadingMore = false
                        noMatch = true
                        error = null
                        renderAll()
                    }
                    return@execute
                }
                handler.post {
                    if (released || gen != requestGeneration) return@post
                    if (scope != scopeAtRequest || allSources != allSourcesAtRequest || source != sourceAtRequest) return@post
                    target = matched
                    if (allTargets[sourceAtRequest]?.id != matched.id) {
                        allTargets = allTargets + (sourceAtRequest to matched)
                    } else if (!allTargets.containsKey(sourceAtRequest)) {
                        allTargets = allTargets + (sourceAtRequest to matched)
                    }
                    renderHeader()
                    renderList(resetScroll = false)
                }
                val result = repository.loadComments(sourceAtRequest, scopeAtRequest, matched, nextPage, sortAtRequest, pageSize)
                handleLoadResult(result, gen, reset, sourceAtRequest, scopeAtRequest, allSourcesAtRequest, sortAtRequest)
            }
        }
    }

    private fun handleLoadResult(
        result: Result<MusicCommentPage>,
        gen: Long,
        reset: Boolean,
        sourceAtRequest: CommentPlatform,
        scopeAtRequest: CommentScope,
        allSourcesAtRequest: Boolean,
        sortAtRequest: CommentSort
    ) {
        handler.post {
            if (released || gen != requestGeneration) return@post
            if (scope != scopeAtRequest || allSources != allSourcesAtRequest || sort != sortAtRequest ||
                (!allSourcesAtRequest && source != sourceAtRequest)
            ) return@post
            result.onSuccess { pageData ->
                val merged = if (reset) {
                    pageData.comments
                } else {
                    val existingKeys = comments.mapTo(HashSet()) { it.key }
                    comments + pageData.comments.filter { it.key !in existingKeys }
                }
                comments = merged
                total = pageData.total
                page = pageData.page
                hasMore = pageData.hasMore
                isLoading = false
                isLoadingMore = false
                error = null
                noMatch = false
                renderHeader()
                renderList(resetScroll = reset)
            }.onFailure { throwable ->
                isLoading = false
                isLoadingMore = false
                error = throwable.message ?: "unknown"
                renderList(resetScroll = false)
            }
        }
    }

    private fun openMatchPicker() {
        if (released || !rootView.isAttachedToWindow) return
        hideKeyboard()
        dismissOtherPopup()
        matchSheet.show(matchPickerState())
        if (matchCandidates.isEmpty()) searchMatch()
    }

    private fun matchPickerState(): CommentMatchPickerUiState = CommentMatchPickerUiState(
        query = matchQuery,
        candidates = matchCandidates,
        isSearching = isSearchingMatch,
        hasSearched = hasSearchedMatch,
        playingTitle = snapshotProvider().title.trim()
    )

    private fun bindMatchSheet() {
        if (matchSheet.isShowing) matchSheet.show(matchPickerState())
    }

    private fun updateMatchQuery(query: String) {
        matchQuery = query
    }

    private fun searchMatch() {
        if (released) return
        val keyword = matchQuery.trim()
        val seq = ++matchSearchSeq
        val all = allSources
        val src = source
        if (keyword.isEmpty()) {
            isSearchingMatch = false
            matchCandidates = emptyList()
            hasSearchedMatch = true
            bindMatchSheet()
            return
        }
        isSearchingMatch = true
        matchCandidates = emptyList()
        hasSearchedMatch = false
        bindMatchSheet()
        worker.execute {
            val candidates = if (all) {
                repository.searchAllCandidates(keyword)
            } else {
                repository.searchCandidates(keyword, src)
            }
            handler.post {
                if (released || seq != matchSearchSeq) return@post
                isSearchingMatch = false
                matchCandidates = candidates
                hasSearchedMatch = true
                bindMatchSheet()
            }
        }
    }

    private fun chooseMatch(song: PlatformSong) {
        repository.saveMatch(matchTitle, matchArtist, matchAlbum, song.platform, song)
        if (allSources) {
            if (target == null) target = song
        } else {
            target = song
        }
        allTargets = allTargets + (song.platform to song)
        closeMatchPicker()
        comments = emptyList()
        total = 0
        page = 0
        hasMore = false
        error = null
        noMatch = false
        load(reset = true)
    }

    private fun matchPlayingSong() {
        val snap = snapshotProvider()
        val newTitle = snap.title.trim()
        val newArtist = snap.artist.trim()
        if (newTitle.isBlank()) return
        if (newTitle == matchTitle && newArtist == matchArtist) {
            closeMatchPicker()
            return
        }
        matchTitle = newTitle
        matchArtist = newArtist
        matchAlbum = ""
        matchDurationMs = 0L
        matchQuery = CommentMatchUtils.buildQuery(newTitle, newArtist)
        closeMatchPicker()
        target = null
        allTargets = emptyMap()
        comments = emptyList()
        total = 0
        page = 0
        hasMore = false
        error = null
        noMatch = false
        matchCandidates = emptyList()
        hasSearchedMatch = false
        load(reset = true)
    }

    private fun closeMatchPicker() {
        matchSearchSeq++
        matchSheet.dismiss(userInitiated = false)
    }

    private fun openReplies(comment: MusicComment) {
        if (released || !rootView.isAttachedToWindow) return
        dismissOtherPopup()
        val replySource = if (allSources) comment.source else source
        val replyScope = scope
        val replyTarget = if (allSources) {
            replySource?.let { allTargets[it] }
        } else {
            target?.takeIf { it.platform == source }
        }
        val supported = replySource != null && replyTarget != null &&
            repository.supportsReplies(replySource, replyScope)
        repliesRequestSeq++
        if (!supported) {
            val inlineReplies = comment.replies.distinctBy { it.key }
            val state = CommentRepliesUiState(
                comment = comment,
                replies = inlineReplies,
                total = if (comment.replyNum > 0) comment.replyNum else inlineReplies.size,
                page = 1,
                isLoading = false,
                limited = true
            )
            repliesRoute = null
            repliesState = state
            repliesSheet.show(state)
            return
        }
        repliesRoute = RepliesRoute(replySource, replyScope, replyTarget)
        val state = CommentRepliesUiState(comment = comment, total = comment.replyNum)
        repliesState = state
        repliesSheet.show(state)
        loadReplyPage(1)
    }

    private fun loadMoreReplies() {
        val dialog = repliesState ?: return
        if (dialog.isLoading || dialog.isLoadingMore || !dialog.hasMore) return
        loadReplyPage(dialog.page + 1)
    }

    private fun loadReplyPage(page: Int) {
        val state = repliesState ?: return
        val route = repliesRoute ?: return
        val seq = repliesRequestSeq
        val comment = state.comment
        val uiScope = scope
        val nextState = state.copy(isLoading = page <= 1, isLoadingMore = page > 1)
        repliesState = nextState
        repliesSheet.bind(nextState)
        worker.execute {
            val loaded = repository.loadReplies(route.source, route.scope, route.target, comment, page, 20).getOrNull()
            handler.post {
                if (released || seq != repliesRequestSeq) return@post
                val current = repliesState ?: return@post
                if (scope != uiScope) return@post
                if (current.comment.key != comment.key) return@post
                val merged = if (page <= 1) {
                    loaded.orEmpty().distinctBy { it.key }
                } else {
                    (current.replies + loaded.orEmpty()).distinctBy { it.key }
                }
                val total = if (comment.replyNum > 0) comment.replyNum else merged.size
                val updated = current.copy(
                    replies = merged,
                    page = page,
                    total = total,
                    isLoading = false,
                    isLoadingMore = false,
                    hasMore = loaded != null && loaded.isNotEmpty() && merged.size < total
                )
                repliesState = updated
                repliesSheet.bind(updated)
            }
        }
    }

    private fun closeReplies() {
        repliesRequestSeq++
        repliesState = null
        repliesRoute = null
        repliesSheet.dismiss(userInitiated = false)
    }

    private fun hideKeyboard() {
        runCatching {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }
}
