package io.github.neutronlyrichook

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.time.YearMonth
import java.util.ArrayDeque
import java.util.concurrent.Executors
import kotlin.random.Random

internal sealed class MediaDetailRoute {
    data class Memories(
        val month: YearMonth = YearMonth.now(),
        val category: MemoryCategory? = null,
    ) : MediaDetailRoute()

    data class Album(
        val albumGuid: Long,
        val albumName: String,
        val artistName: String,
        val currentTrackGuid: Long = 0L
    ) : MediaDetailRoute()

    data class Artist(
        val artistGuid: Long,
        val artistName: String,
        val currentTrackGuid: Long = 0L
    ) : MediaDetailRoute()

    data class ArtistRanking(
        val artistGuid: Long,
        val artistName: String
    ) : MediaDetailRoute()

    data class ArtistReleaseGrid(
        val artistGuid: Long,
        val artistName: String,
        val category: DetailArtistReleaseCategory
    ) : MediaDetailRoute()
}

/**
 * Lyrico-style immersive full-screen Album & Artist detail sheet for Neutron Music Player.
 *
 * Features:
 * - Cover-toned adaptive backdrop & single-source ink palette (white/dark ink from artwork luminance)
 * - Full-bleed hero artwork with bottom erase mask, smooth gradient scrim, scroll parallax & progressive blur
 * - Dual Apple Music / Lyrico player action pills ("播放全部" & "随机播放")
 * - Album tracklist without row covers (centered track numbers + optional Disc headers)
 * - Artist detail with 专辑 / 歌曲 segmented tabs & sorting
 * - Mutual Album <-> Artist back-stack navigation & player-focused "更多操作" menu
 */
internal class MediaDetailSheet(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    private val hostRoot: FrameLayout,
    initialRoute: MediaDetailRoute,
    private val verticalInsets: () -> Pair<Int, Int>,
    private val fallbackCoverBitmap: () -> Bitmap?,
    private val onArtistFavoriteChanged: () -> Unit = {},
    private val onDismissed: () -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "NLH-MediaDetail").apply { isDaemon = true }
    }

    private val routeStack = ArrayDeque<MediaDetailRoute>()
    private val memoryCoverExecutor = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "NLH-MemoryCover").apply { isDaemon = true }
    }

    private val memoryArtistCovers = object : android.util.LruCache<Pair<String, Int>, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: Pair<String, Int>, value: Bitmap): Int = value.byteCount
    }

    @Volatile private var released = false
    @Volatile private var loadGeneration = 0L
    private var memoryList: LinearLayout? = null

    private var palette = MediaDetailPalette.Default
    private var currentAlbumData: AlbumDetailData? = null
    private var currentArtistData: ArtistDetailData? = null
    private var currentHeroBitmap: Bitmap? = null
    private var cachedArtistData: ArtistDetailData? = null
    private var cachedArtistHeroBitmap: Bitmap? = null
    private var cachedArtistPalette: HalcyonPalette? = null

    private var choicePopup: LibraryChoicePopup? = null
    private var memoryYearMenu: View? = null
    private var bottomSheetOverlay: FrameLayout? = null
    private val trackRowBinders = ArrayList<() -> Unit>()

    private val root: FrameLayout
    private val actionSheet: AppleActionSheet
    private val backdropView: HalcyonFlowBackdropView
    private val scrollView: ScrollView
    private val scrollContent: LinearLayout
    private val heroFrame: FrameLayout
    private val heroCoverView: ImmersiveHeroCoverView
    private val heroTextBox: LinearLayout
    private val heroTitleView: TextView
    private val heroSubtitleView: TextView
    private val heroMetaView: TextView
    private val heroMetaRow: LinearLayout
    private val actionBarRow: LinearLayout
    private val bodyContainer: LinearLayout

    private val topBar: LinearLayout
    private val topBarBackBtn: FrameLayout
    private val topBarBackIcon: HalcyonVectorIconView
    private val topBarTitleView: TextView
    private val topBarRightBtn: FrameLayout
    private val topBarRightIcon: HalcyonVectorIconView

    private val heroHeightPx: Int
        get() {
            val dm = activity.resources.displayMetrics
            return when (routeStack.peek()) {
                is MediaDetailRoute.Album -> if (dm.widthPixels > dm.heightPixels) dp(224) else dp(360)
                is MediaDetailRoute.Artist -> if (dm.widthPixels > dm.heightPixels) {
                    dp(240)
                } else {
                    dm.widthPixels.coerceIn(dp(280), dp(440))
                }
                else -> 0
            }
        }

    init {
        routeStack.push(initialRoute)

        root = FrameLayout(activity).apply {
            isClickable = true
            isFocusable = true
            setBackgroundColor(HalcyonPalette.Default.middle)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            alpha = 0f
            translationY = dpF(28f)
        }

        actionSheet = AppleActionSheet(root, assets, { verticalInsets().second }, executor)

        val displaySettings = runCatching { LyricSettingsStore(activity).load() }.getOrNull()
        backdropView = HalcyonFlowBackdropView(activity).apply {
            if (displaySettings != null) {
                applySettings(
                    mode = displaySettings.backgroundMode,
                    flow = displaySettings.flowEnabled,
                    appleSpeed = displaySettings.appleFlowSpeed,
                    appleBlur = displaySettings.appleFlowBlur,
                    bSpeed = displaySettings.beautifulSpeed,
                    bBlur = displaySettings.beautifulBlur,
                    bBrightness = displaySettings.beautifulBrightness
                )
            }
        }
        root.addView(
            backdropView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        heroCoverView = ImmersiveHeroCoverView(activity)

        heroTitleView = TextView(activity).apply {
            typeface = assets.getSystemTypefaceForWeight(800)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        heroSubtitleView = TextView(activity).apply {
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(5), 0, 0)
        }
        heroMetaView = TextView(activity).apply {
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        heroMetaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        heroTextBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(14))
            addView(heroTitleView)
            addView(heroSubtitleView)
            addView(heroMetaView)
            addView(heroMetaRow)
        }

        heroFrame = FrameLayout(activity).apply {
            clipChildren = true
            clipToPadding = true
            addView(
                heroCoverView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            addView(
                heroTextBox,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START
                )
            )
        }

        actionBarRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(14))
        }

        bodyContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        scrollContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(heroFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heroHeightPx))
            addView(actionBarRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(bodyContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        scrollView = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            addView(
                scrollContent,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            setOnScrollChangeListener { _, _, scrollY, _, _ ->
                updateScrollCollapse(scrollY)
            }
        }
        root.addView(
            scrollView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // Floating transparent top bar (back pill + scroll-revealed title + right action pill)
        topBarBackIcon = HalcyonVectorIconView(activity, assets, "ic_am_back", 20f, 20f)
        topBarBackBtn = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x44000000)
                setStroke(dp(1).coerceAtLeast(1), 0x22FFFFFF)
            }
            addView(topBarBackIcon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { handleBack() }
        }
        topBarTitleView = TextView(activity).apply {
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            alpha = 0f
            setPadding(dp(12), 0, dp(12), 0)
        }
        topBarRightIcon = HalcyonVectorIconView(activity, assets, "ic_am_more_vert", 22f, 22f)
        topBarRightBtn = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x44000000)
                setStroke(dp(1).coerceAtLeast(1), 0x22FFFFFF)
            }
            addView(topBarRightIcon, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        }

        topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val (insetTop, _) = verticalInsets()
            setPadding(dp(16), insetTop + dp(8), dp(16), dp(8))
            addView(topBarBackBtn, LinearLayout.LayoutParams(dp(38), dp(38)))
            addView(topBarTitleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(topBarRightBtn, LinearLayout.LayoutParams(dp(38), dp(38)))
        }
        root.addView(
            topBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )

        val (_, insetBottom) = verticalInsets()
        scrollView.setPadding(0, 0, 0, insetBottom + dp(28))

        applyPalette(palette)
        backdropView.setPlaybackActive(active = true, playing = PlaybackStateStore.snapshot.isPlaying)
        hostRoot.addView(root)
        root.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        loadCurrentRoute()
    }

    fun handleBack(): Boolean {
        if (memoryYearMenu != null) {
            dismissMemoryYearMenu()
            return true
        }
        if (actionSheet.dismiss()) return true
        if (bottomSheetOverlay != null) {
            dismissBottomSheet()
            return true
        }
        if (choicePopup != null) {
            choicePopup?.dismiss()
            choicePopup = null
            return true
        }
        if (routeStack.size > 1) {
            routeStack.pop()
            loadCurrentRoute()
            return true
        }
        dismiss()
        return true
    }

    fun onPlaybackChanged() {
        if (released) return
        backdropView.setPlaybackActive(active = true, playing = PlaybackStateStore.snapshot.isPlaying)
        for (binder in trackRowBinders) binder()
    }

    fun applyBackdropSettings(settings: LyricDisplaySettings) {
        if (released) return
        backdropView.applySettings(
            mode = settings.backgroundMode,
            flow = settings.flowEnabled,
            appleSpeed = settings.appleFlowSpeed,
            appleBlur = settings.appleFlowBlur,
            bSpeed = settings.beautifulSpeed,
            bBlur = settings.beautifulBlur,
            bBrightness = settings.beautifulBrightness
        )
    }

    fun dismiss() {
        if (released) return
        released = true
        loadGeneration++
        dismissMemoryYearMenu()
        dismissBottomSheet(animate = false)
        choicePopup?.dismiss(animate = false)
        choicePopup = null
        backdropView.setPlaybackActive(active = false, playing = false)
        backdropView.release()
        executor.shutdownNow()
        memoryCoverExecutor.shutdownNow()
        root.animate().cancel()
        root.animate()
            .alpha(0f)
            .translationY(dpF(24f))
            .setDuration(180L)
            .withEndAction {
                hostRoot.removeView(root)
                onDismissed()
            }
            .start()
    }

    fun dismissImmediate() {
        if (released) return
        released = true
        loadGeneration++
        dismissMemoryYearMenu()
        dismissBottomSheet(animate = false)
        choicePopup?.dismiss(animate = false)
        choicePopup = null
        backdropView.setPlaybackActive(active = false, playing = false)
        backdropView.release()
        executor.shutdownNow()
        memoryCoverExecutor.shutdownNow()
        root.animate().cancel()
        hostRoot.removeView(root)
    }

    private fun pushRoute(route: MediaDetailRoute) {
        if (released) return
        val top = routeStack.peek()
        if (top == route) return
        routeStack.push(route)
        loadCurrentRoute()
    }

    private fun loadCurrentRoute() {
        val route = routeStack.peek() ?: return
        val gen = ++loadGeneration
        bodyContainer.setPadding(0, 0, 0, 0)
        dismissMemoryYearMenu()
        dismissBottomSheet(animate = false)
        currentAlbumData = null
        currentArtistData = null
        currentHeroBitmap = null
        trackRowBinders.clear()
        memoryList?.let(root::removeView)
        memoryList = null
        scrollView.visibility = View.VISIBLE
        scrollView.scrollTo(0, 0)
        updateScrollCollapse(0)

        val hasHero = route is MediaDetailRoute.Album || route is MediaDetailRoute.Artist
        heroFrame.visibility = if (hasHero) View.VISIBLE else View.GONE
        actionBarRow.visibility = if (hasHero) View.VISIBLE else View.GONE
        if (hasHero) {
            heroFrame.layoutParams = (heroFrame.layoutParams as LinearLayout.LayoutParams).apply {
                height = heroHeightPx
            }
        }
        when (route) {
            is MediaDetailRoute.Memories -> {
                backdropView.setContent(null, HalcyonPalette.Default, resetFlowFrames = false)
                applyPalette(MediaDetailPalette.Default)
                updateScrollCollapse(0)
                topBarTitleView.text = route.category?.label ?: "音乐回忆"
                topBarRightBtn.visibility = View.INVISIBLE
                topBarRightBtn.setOnClickListener(null)
            }
            is MediaDetailRoute.Album -> {
                heroTextBox.gravity = Gravity.CENTER_HORIZONTAL
                heroTextBox.setPadding(dp(24), dp(12), dp(24), dp(12))
                heroTitleView.gravity = Gravity.CENTER_HORIZONTAL
                heroTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
                heroTitleView.text = route.albumName.ifBlank { "未知专辑" }
                heroSubtitleView.gravity = Gravity.CENTER_HORIZONTAL
                heroSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                heroSubtitleView.text = route.artistName
                heroSubtitleView.visibility = if (route.artistName.isNotBlank()) View.VISIBLE else View.GONE
                heroMetaView.visibility = View.GONE
                heroMetaRow.removeAllViews()
                heroMetaRow.visibility = View.GONE
                topBarTitleView.text = route.albumName
                topBarRightIcon.setDrawable("ic_am_more_vert", 22f, 22f)
                topBarRightIcon.layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                topBarRightBtn.visibility = View.VISIBLE
                topBarRightBtn.setOnClickListener { currentAlbumData?.let(::showAlbumMoreMenu) }
                fallbackCoverBitmap()?.takeIf { route.currentTrackGuid != 0L }?.let { bmp ->
                    applyHeroBitmap(bmp)
                } ?: heroCoverView.setCover(null)
            }
            is MediaDetailRoute.Artist -> {
                heroTextBox.gravity = Gravity.CENTER_HORIZONTAL
                heroTextBox.setPadding(dp(24), dp(12), dp(24), dp(17))
                heroTitleView.gravity = Gravity.CENTER_HORIZONTAL
                heroTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                heroTitleView.text = route.artistName.ifBlank { "未知歌手" }
                heroSubtitleView.visibility = View.GONE
                heroMetaRow.visibility = View.GONE
                heroMetaView.visibility = View.GONE
                topBarTitleView.text = route.artistName
                topBarRightIcon.setDrawable("ic_am_more_vert", 22f, 22f)
                topBarRightIcon.layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                topBarRightBtn.visibility = View.VISIBLE
                topBarRightBtn.setOnClickListener { currentArtistData?.let(::showArtistMoreMenu) }
                heroCoverView.setCover(null)
            }
            is MediaDetailRoute.ArtistRanking -> {
                topBarTitleView.text = "歌曲排行"
                topBarRightIcon.setDrawable("ic_am_more_vert", 22f, 22f)
                topBarRightIcon.layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                topBarRightBtn.visibility = View.VISIBLE
                topBarRightBtn.setOnClickListener { currentArtistData?.let(::showArtistMoreMenu) }
            }
            is MediaDetailRoute.ArtistReleaseGrid -> {
                topBarTitleView.text = route.category.label
                topBarRightBtn.visibility = View.INVISIBLE
                topBarRightBtn.setOnClickListener(null)
            }
        }
        actionBarRow.removeAllViews()
        bodyContainer.removeAllViews()

        if (route is MediaDetailRoute.ArtistRanking || route is MediaDetailRoute.ArtistReleaseGrid) {
            val targetGuid = when (route) {
                is MediaDetailRoute.ArtistRanking -> route.artistGuid
                is MediaDetailRoute.ArtistReleaseGrid -> route.artistGuid
            }
            val targetName = when (route) {
                is MediaDetailRoute.ArtistRanking -> route.artistName
                is MediaDetailRoute.ArtistReleaseGrid -> route.artistName
            }
            val cached = cachedArtistData?.takeIf {
                (targetGuid != 0L && it.artistGuid == targetGuid) ||
                    (targetName.isNotBlank() && it.artistName.equals(targetName, ignoreCase = true))
            }
            if (cached != null) {
                currentArtistData = cached
                currentHeroBitmap = cachedArtistHeroBitmap
                val hp = cachedArtistPalette ?: HalcyonPalette.fromCoverBackground(cachedArtistHeroBitmap)
                backdropView.setContent(cachedArtistHeroBitmap, hp, resetFlowFrames = false)
                applyPalette(MediaDetailPalette.fromHalcyonPalette(hp))
                when (route) {
                    is MediaDetailRoute.ArtistRanking -> renderArtistRankingPage(route, cached)
                    is MediaDetailRoute.ArtistReleaseGrid -> renderArtistReleaseGridPage(route, cached)
                }
                return
            }
        }

        if (route is MediaDetailRoute.Memories) {
            bodyContainer.setPadding(0, verticalInsets().first + dp(54), 0, 0)
        }
        bodyContainer.addView(makeStatusText("正在读取曲库..."))

        executor.execute {
            when (route) {
                is MediaDetailRoute.Memories -> {
                    val data = runCatching { MusicMemories.load(activity, route.month) }
                    handler.post {
                        if (released || gen != loadGeneration) return@post
                        bodyContainer.removeAllViews()
                        bodyContainer.setPadding(0, 0, 0, 0)
                        data.onSuccess { renderMemories(route, it) }.onFailure {
                            bodyContainer.setPadding(0, verticalInsets().first + dp(54), 0, 0)
                            bodyContainer.addView(makeStatusText("暂时无法读取播放记录"))
                        }
                    }
                }
                is MediaDetailRoute.Album -> {
                    val data = MediaDetailRepository.loadAlbumDetail(
                        activity, route.albumGuid, route.albumName, route.artistName, route.currentTrackGuid
                    )
                    val coverBmp = data?.tracks?.firstOrNull()?.let(::loadHighResTrackCover)
                        ?: fallbackCoverBitmap()?.takeIf { route.currentTrackGuid != 0L }
                    val halcyonPalette = HalcyonPalette.fromCoverBackground(coverBmp)
                    val computedPalette = MediaDetailPalette.fromHalcyonPalette(halcyonPalette)
                    handler.post {
                        if (released || gen != loadGeneration) return@post
                        currentAlbumData = data
                        currentHeroBitmap = coverBmp
                        backdropView.setContent(coverBmp, halcyonPalette, resetFlowFrames = true)
                        applyPalette(computedPalette)
                        heroCoverView.setCover(coverBmp)
                        renderAlbumPage(route, data)
                        if (data != null && data.comment.isNullOrBlank() &&
                            data.tracks.any { isPan115SourcePath(it.filePath) }
                        ) {
                            executor.execute {
                                val remoteComment = MediaDetailRepository.fetchAlbumCommentRemote(data.albumGuid, data.tracks)
                                if (!remoteComment.isNullOrBlank()) {
                                    handler.post {
                                        if (released || gen != loadGeneration) return@post
                                        val updated = data.copy(comment = remoteComment)
                                        currentAlbumData = updated
                                        renderAlbumPage(route, updated)
                                    }
                                }
                            }
                        }
                    }
                }
                is MediaDetailRoute.Artist -> {
                    val data = MediaDetailRepository.loadArtistDetail(
                        activity, route.artistGuid, route.artistName, route.currentTrackGuid
                    )
                    val artistPhotoPath = ArtistCoverIndex.findCoverPath(data?.artistName ?: route.artistName)
                    val coverBmp = artistPhotoPath?.let { QueueCoverRepository.decodeSampledFile(it, 900) }
                        ?: data?.albums?.firstOrNull()?.let { alb ->
                            loadHighResCoverByFields(alb.coverTrackGuid, alb.coverFilePath, alb.coverArtPath)
                        }
                        ?: data?.rankedTracks?.firstOrNull()?.let(::loadHighResTrackCover)
                    val halcyonPalette = HalcyonPalette.fromCoverBackground(coverBmp)
                    val computedPalette = MediaDetailPalette.fromHalcyonPalette(halcyonPalette)
                    handler.post {
                        if (released || gen != loadGeneration) return@post
                        currentArtistData = data
                        currentHeroBitmap = coverBmp
                        cachedArtistData = data
                        cachedArtistHeroBitmap = coverBmp
                        cachedArtistPalette = halcyonPalette
                        backdropView.setContent(coverBmp, halcyonPalette, resetFlowFrames = true)
                        applyPalette(computedPalette)
                        heroCoverView.setCover(coverBmp)
                        renderArtistPage(route, data)
                    }
                }
                is MediaDetailRoute.ArtistRanking -> {
                    val data = MediaDetailRepository.loadArtistDetail(activity, route.artistGuid, route.artistName)
                    val artistPhotoPath = ArtistCoverIndex.findCoverPath(data?.artistName ?: route.artistName)
                    val coverBmp = artistPhotoPath?.let { QueueCoverRepository.decodeSampledFile(it, 900) }
                        ?: data?.albums?.firstOrNull()?.let { alb ->
                            loadHighResCoverByFields(alb.coverTrackGuid, alb.coverFilePath, alb.coverArtPath)
                        }
                    val halcyonPalette = HalcyonPalette.fromCoverBackground(coverBmp)
                    handler.post {
                        if (released || gen != loadGeneration) return@post
                        currentArtistData = data
                        currentHeroBitmap = coverBmp
                        cachedArtistData = data
                        cachedArtistHeroBitmap = coverBmp
                        cachedArtistPalette = halcyonPalette
                        backdropView.setContent(coverBmp, halcyonPalette, resetFlowFrames = false)
                        applyPalette(MediaDetailPalette.fromHalcyonPalette(halcyonPalette))
                        renderArtistRankingPage(route, data)
                    }
                }
                is MediaDetailRoute.ArtistReleaseGrid -> {
                    val data = MediaDetailRepository.loadArtistDetail(activity, route.artistGuid, route.artistName)
                    val artistPhotoPath = ArtistCoverIndex.findCoverPath(data?.artistName ?: route.artistName)
                    val coverBmp = artistPhotoPath?.let { QueueCoverRepository.decodeSampledFile(it, 900) }
                        ?: data?.albums?.firstOrNull()?.let { alb ->
                            loadHighResCoverByFields(alb.coverTrackGuid, alb.coverFilePath, alb.coverArtPath)
                        }
                    val halcyonPalette = HalcyonPalette.fromCoverBackground(coverBmp)
                    handler.post {
                        if (released || gen != loadGeneration) return@post
                        currentArtistData = data
                        currentHeroBitmap = coverBmp
                        cachedArtistData = data
                        cachedArtistHeroBitmap = coverBmp
                        cachedArtistPalette = halcyonPalette
                        backdropView.setContent(coverBmp, halcyonPalette, resetFlowFrames = false)
                        applyPalette(MediaDetailPalette.fromHalcyonPalette(halcyonPalette))
                        renderArtistReleaseGridPage(route, data)
                    }
                }
            }
        }
    }

    private fun applyHeroBitmap(bmp: Bitmap) {
        currentHeroBitmap = bmp
        val hp = HalcyonPalette.fromCoverBackground(bmp)
        backdropView.setContent(bmp, hp, resetFlowFrames = true)
        applyPalette(MediaDetailPalette.fromHalcyonPalette(hp))
        heroCoverView.setCover(bmp)
    }

    private fun applyPalette(p: MediaDetailPalette) {
        palette = p
        root.setBackgroundColor(p.background)
        heroCoverView.setFadeBackgroundColor(p.background)
        heroTitleView.setTextColor(p.primaryInk)
        heroSubtitleView.setTextColor(HalcyonPalette.withAlpha(p.primaryInk, 0.90f))
        heroMetaView.setTextColor(p.secondaryInk)
        topBarTitleView.setTextColor(p.primaryInk)
        val topBtnBg = 0x52000000
        val topBtnStroke = 0x24FFFFFF
        (topBarBackBtn.background as? GradientDrawable)?.apply {
            setColor(topBtnBg)
            setStroke(dp(1).coerceAtLeast(1), topBtnStroke)
        }
        (topBarRightBtn.background as? GradientDrawable)?.apply {
            setColor(topBtnBg)
            setStroke(dp(1).coerceAtLeast(1), topBtnStroke)
        }
        topBarBackIcon.setTint(Color.WHITE, 0.94f)
        topBarRightIcon.setTint(Color.WHITE, 0.94f)
    }

    private fun updateScrollCollapse(scrollY: Int) {
        topBarTitleView.alpha = 0f
        topBar.setBackgroundColor(Color.TRANSPARENT)
        val route = routeStack.peek()
        if (route is MediaDetailRoute.Memories) {
            topBarTitleView.alpha = 1f
            if (scrollY > 0) {
                val opacity = (scrollY / dp(48).toFloat()).coerceIn(0f, 1f) * 0.92f
                topBar.setBackgroundColor(HalcyonPalette.withAlpha(palette.background, opacity))
            }
            return
        }
        if (route is MediaDetailRoute.ArtistRanking || route is MediaDetailRoute.ArtistReleaseGrid) {
            return
        }
        val maxH = heroHeightPx.toFloat().coerceAtLeast(1f)
        val minH = dp(88).toFloat()
        val range = (maxH - minH).coerceAtLeast(1f)
        val progress = (scrollY / range).coerceIn(0f, 1f)

        // Internal parallax keeps the bottom fade mask pinned to heroFrame.bottom with zero hard clip
        heroCoverView.setParallaxOffset(scrollY * 0.42f)
        heroTextBox.alpha = 1f

        val blurProgress = ((progress - 0.72f) / 0.28f).coerceIn(0f, 1f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val blurPx = blurProgress * dpF(16f)
            heroCoverView.setRenderEffect(
                if (blurPx > 0.6f) RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP) else null
            )
        }
    }

    // -------------------------------------------------------------------------
    // Album Detail Page
    // -------------------------------------------------------------------------

    private fun renderAlbumPage(route: MediaDetailRoute.Album, data: AlbumDetailData?) {
        actionBarRow.removeAllViews()
        bodyContainer.removeAllViews()
        trackRowBinders.clear()

        if (data == null || data.tracks.isEmpty()) {
            heroTitleView.text = route.albumName.ifBlank { "未知专辑" }
            heroSubtitleView.text = route.artistName
            heroSubtitleView.visibility = if (route.artistName.isNotBlank()) View.VISIBLE else View.GONE
            heroMetaView.text = "曲库中未找到该专辑曲目"
            bodyContainer.addView(makeStatusText("未在曲库中找到此专辑的歌曲"))
            return
        }

        heroTitleView.text = data.albumName
        topBarTitleView.text = data.albumName
        if (data.artistName.isNotBlank()) {
            heroSubtitleView.text = data.artistName
            heroSubtitleView.visibility = View.VISIBLE
            heroSubtitleView.setOnClickListener { openArtistFromName(data.artistName, data.tracks.firstOrNull()?.guid ?: 0L) }
        } else {
            heroSubtitleView.visibility = View.GONE
        }

        // Apple Music centered inline meta row: Genre · Year · [Lossless icon] Quality
        heroMetaView.visibility = View.GONE
        heroMetaRow.removeAllViews()
        val textParts = ArrayList<String>(2).apply {
            data.genre?.takeIf(String::isNotBlank)?.let(::add)
            MediaDetailRepository.formatAlbumHeaderYear(data.year)?.let(::add)
        }
        val qualityLabel = data.qualityLabel?.takeIf(String::isNotBlank)
        if (textParts.isNotEmpty() || qualityLabel != null) {
            if (textParts.isNotEmpty()) {
                val prefixText = if (qualityLabel != null) "${textParts.joinToString(" · ")} · " else textParts.joinToString(" · ")
                heroMetaRow.addView(makeAlbumMetaText(prefixText))
            }
            if (qualityLabel != null) {
                if (data.isLosslessBadge) {
                    val losslessIcon = HalcyonVectorIconView(activity, assets, "ic_am_header_lossless", 15f, 13f).apply {
                        setTint(palette.secondaryInk, 0.95f)
                    }
                    heroMetaRow.addView(
                        losslessIcon,
                        LinearLayout.LayoutParams(dp(15), dp(13)).apply {
                            marginEnd = dp(4)
                            gravity = Gravity.CENTER_VERTICAL
                        }
                    )
                }
                heroMetaRow.addView(makeAlbumMetaText(qualityLabel))
            }
            heroMetaRow.visibility = View.VISIBLE
        } else {
            heroMetaRow.visibility = View.GONE
        }

        buildAlbumApplePlayBar(
            onPlayAll = { playTracksOrdered(data.tracks, startIndex = 0) },
            onShufflePlay = { playTracksShuffled(data.tracks) },
            onQuickMore = { showAlbumMoreMenu(data) }
        )

        // Optional Apple Music 2-line description preview -> full bottom sheet
        data.comment?.takeIf(String::isNotBlank)?.let { note ->
            bodyContainer.addView(makeAlbumDescriptionPreview(data.albumName, note))
        }

        // Apple Music single-line album track list: [•] trackNo + title + duration + ⋮
        val tracks = data.tracks
        val distinctDiscs = tracks.map { it.discNr }.filter { it > 0 }.distinct()
        val multiDisc = distinctDiscs.size > 1
        var lastDisc = -1

        tracks.forEachIndexed { index, track ->
            if (multiDisc && track.discNr != lastDisc) {
                lastDisc = track.discNr
                bodyContainer.addView(makeSectionSubheader("Disc ${if (track.discNr > 0) track.discNr else 1}"))
            }
            bodyContainer.addView(
                makeAlbumTrackRow(
                    track = track,
                    index = index,
                    isFavorited = track.guid in data.favoritedTrackGuids,
                    showDivider = true,
                    onPlay = { playTracksOrdered(tracks, startIndex = index) },
                    onMore = { showTrackMoreMenu(track, tracks, index, inAlbumPage = true) }
                )
            )
        }

        // Apple Music clean bottom footer (Release date + Track count & duration)
        addAlbumInfoFooter(data)
    }

    private fun makeAlbumMetaText(content: String): TextView {
        return TextView(activity).apply {
            text = content
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(palette.secondaryInk)
            maxLines = 1
            includeFontPadding = false
        }
    }

    private fun makeAlbumDescriptionPreview(albumName: String, note: String): View {
        val compactPreview = note.replace(Regex("""\s*\n+\s*"""), " ").trim()
        val container = FrameLayout(activity).apply {
            setPadding(dp(20), dp(2), dp(20), dp(14))
            setOnClickListener { showAlbumDescriptionSheet(albumName, note) }
        }
        val moreTv = TextView(activity).apply {
            text = "更多"
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.primaryInk)
            includeFontPadding = false
            // Keep INVISIBLE (not GONE) so FrameLayout always measures & lays out "更多" on the first pass.
            visibility = View.INVISIBLE
        }
        val moreReservePx = (moreTv.paint.measureText("更多") + dpF(8f)).coerceAtLeast(dpF(38f))
        val previewTv = FadingTwoLineTextView(activity, moreReservePx, dpF(38f)).apply {
            text = compactPreview
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(HalcyonPalette.withAlpha(palette.primaryInk, 0.78f))
            maxLines = 2
            setLineSpacing(dpF(3f), 1f)
            includeFontPadding = false
            onOverflowChanged = { hasMore ->
                moreTv.visibility = if (hasMore) View.VISIBLE else View.INVISIBLE
            }
        }
        container.addView(
            previewTv,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        container.addView(
            moreTv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            )
        )
        return container
    }

    private fun makeAlbumTrackRow(
        track: DetailTrack,
        index: Int,
        isFavorited: Boolean,
        showDivider: Boolean,
        onPlay: () -> Unit,
        onMore: () -> Unit
    ): View {
        val wrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(6), dp(10), dp(6), dp(10))
            setOnClickListener { onPlay() }
            setOnLongClickListener {
                onMore()
                true
            }
        }

        // Far-left Apple Music favorite indicator dot (tracks with 4-5 star Neutron rating)
        val dotSlot = FrameLayout(activity)
        if (isFavorited) {
            val dot = View(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette.secondaryInk)
                }
            }
            dotSlot.addView(dot, FrameLayout.LayoutParams(dp(4), dp(4), Gravity.CENTER))
        }
        row.addView(dotSlot, LinearLayout.LayoutParams(dp(14), dp(14)))

        val numView = TextView(activity).apply {
            text = MediaDetailRepository.resolveTrackNumberLabel(track, index)
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            gravity = Gravity.CENTER
            maxLines = 1
        }
        row.addView(
            numView,
            LinearLayout.LayoutParams(dp(26), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
        )

        val titleTv = TextView(activity).apply {
            text = track.title
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(
            titleTv,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        )

        val durationText = MediaDetailRepository.formatTrackDuration(track.durationMs)
        val durationTv = TextView(activity).apply {
            text = durationText
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.secondaryInk)
            maxLines = 1
            visibility = if (durationText.isNotEmpty()) View.VISIBLE else View.GONE
        }
        row.addView(
            durationTv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(2)
            }
        )

        val moreIcon = HalcyonVectorIconView(activity, assets, "ic_am_more_vert", 20f, 20f).apply {
            setTint(palette.secondaryInk, 0.90f)
        }
        val moreBtn = FrameLayout(activity).apply {
            addView(moreIcon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { onMore() }
        }
        row.addView(moreBtn, LinearLayout.LayoutParams(dp(38), dp(38)))

        val bindPlayingState: () -> Unit = {
            val isCurrent = PlaybackStateStore.snapshot.guid == track.guid && track.guid != 0L
            numView.text = if (isCurrent) "▶" else MediaDetailRepository.resolveTrackNumberLabel(track, index)
            numView.setTextColor(if (isCurrent) palette.primaryInk else palette.secondaryInk)
            titleTv.typeface = if (isCurrent) assets.sfSemibold else assets.sfRegular
            titleTv.setTextColor(palette.primaryInk)
            durationTv.setTextColor(if (isCurrent) HalcyonPalette.withAlpha(palette.primaryInk, 0.85f) else palette.secondaryInk)
            row.setBackgroundColor(if (isCurrent) palette.surfaceTint else Color.TRANSPARENT)
        }
        bindPlayingState()
        trackRowBinders.add(bindPlayingState)

        wrapper.addView(row)
        if (showDivider) {
            wrapper.addView(makeHairlineDivider(marginStartDp = 52, marginEndDp = 16))
        }
        return wrapper
    }

    private fun addAlbumInfoFooter(data: AlbumDetailData) {
        val footerLines = ArrayList<String>(2)
        MediaDetailRepository.formatAlbumFooterDate(data.year)?.let(footerLines::add)
        val duration = MediaDetailRepository.formatTotalDuration(data.totalDurationMs)
        val countLine = if (duration.isNotBlank()) {
            "${data.tracks.size} 首歌曲, $duration"
        } else {
            "${data.tracks.size} 首歌曲"
        }
        footerLines.add(countLine)

        val footerTv = TextView(activity).apply {
            text = footerLines.joinToString("\n")
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.secondaryInk)
            setLineSpacing(dpF(4f), 1f)
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }
        bodyContainer.addView(footerTv)
    }

    // -------------------------------------------------------------------------
    // Artist Detail Page (Lyrico Online / Apple Music Style)
    // -------------------------------------------------------------------------

    private fun renderArtistPage(route: MediaDetailRoute.Artist, data: ArtistDetailData?) {
        actionBarRow.removeAllViews()
        bodyContainer.removeAllViews()
        trackRowBinders.clear()

        if (data == null || (data.albums.isEmpty() && data.tracks.isEmpty())) {
            heroTitleView.text = route.artistName.ifBlank { "未知歌手" }
            bodyContainer.addView(makeStatusText("未在曲库中找到此歌手的歌曲或专辑"))
            return
        }

        heroTitleView.text = data.artistName
        topBarTitleView.text = data.artistName
        heroSubtitleView.visibility = View.GONE
        heroMetaView.visibility = View.GONE
        heroMetaRow.visibility = View.GONE

        val ranked = data.rankedTracks
        buildArtistOnlinePlayBar(
            artistName = data.artistName,
            onPlayAll = { playTracksOrdered(ranked.ifEmpty { data.tracks }, startIndex = 0) },
            onShufflePlay = { playTracksShuffled(data.tracks) }
        )

        // 1. 歌曲排行 (Top 5 preview, tap header › to open full ranked list)
        if (ranked.isNotEmpty()) {
            val preview = ranked.take(5)
            bodyContainer.addView(
                makeCatalogSectionHeader(
                    title = "歌曲排行",
                    showChevron = ranked.size > preview.size,
                    onClick = if (ranked.size > preview.size) {
                        { pushRoute(MediaDetailRoute.ArtistRanking(data.artistGuid, data.artistName)) }
                    } else null
                )
            )
            preview.forEachIndexed { index, track ->
                bodyContainer.addView(
                    makeArtistRankedSongRow(
                        track = track,
                        showDivider = index < preview.lastIndex,
                        onPlay = { playTracksOrdered(ranked, startIndex = index) },
                        onMore = { showTrackMoreMenu(track, ranked, index, inAlbumPage = false) }
                    )
                )
            }
        }

        // 2-5. 专辑 / EP / 单曲 / 合集 (horizontal release shelves matching Lyrico online)
        val categories = listOf(
            DetailArtistReleaseCategory.ALBUM,
            DetailArtistReleaseCategory.EP,
            DetailArtistReleaseCategory.SINGLE,
            DetailArtistReleaseCategory.COMPILATION
        )
        for (category in categories) {
            val items = data.albums.filter { it.releaseCategory == category }
            if (items.isEmpty()) continue
            val showAll = items.size > 2
            bodyContainer.addView(
                makeCatalogSectionHeader(
                    title = category.label,
                    showChevron = showAll,
                    onClick = if (showAll) {
                        { pushRoute(MediaDetailRoute.ArtistReleaseGrid(data.artistGuid, data.artistName, category)) }
                    } else null
                )
            )
            bodyContainer.addView(makeArtistReleaseShelf(items, data.artistName))
        }

        bodyContainer.addView(View(activity), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16)))
    }

    private fun renderArtistRankingPage(route: MediaDetailRoute.ArtistRanking, data: ArtistDetailData?) {
        actionBarRow.removeAllViews()
        bodyContainer.removeAllViews()
        trackRowBinders.clear()

        val (insetTop, _) = verticalInsets()
        bodyContainer.addView(makeSubPageLargeHeader("歌曲排行", route.artistName, insetTop))

        val ranked = data?.rankedTracks.orEmpty()
        if (ranked.isEmpty()) {
            bodyContainer.addView(makeStatusText("暂无歌曲"))
            return
        }
        ranked.forEachIndexed { index, track ->
            bodyContainer.addView(
                makeArtistRankedSongRow(
                    track = track,
                    showDivider = index < ranked.lastIndex,
                    onPlay = { playTracksOrdered(ranked, startIndex = index) },
                    onMore = { showTrackMoreMenu(track, ranked, index, inAlbumPage = false) }
                )
            )
        }
    }

    private fun renderArtistReleaseGridPage(route: MediaDetailRoute.ArtistReleaseGrid, data: ArtistDetailData?) {
        actionBarRow.removeAllViews()
        bodyContainer.removeAllViews()
        trackRowBinders.clear()

        val (insetTop, _) = verticalInsets()
        bodyContainer.addView(makeSubPageLargeHeader(route.category.label, route.artistName, insetTop))

        val releases = data?.albums.orEmpty().filter { it.releaseCategory == route.category }
        if (releases.isEmpty()) {
            bodyContainer.addView(makeStatusText("暂无${route.category.label}"))
            return
        }

        val dm = activity.resources.displayMetrics
        val cols = if (dm.widthPixels > dm.heightPixels) 3 else 2
        val horizontalPad = dp(20)
        val colGap = dp(12)
        val cardWidth = ((dm.widthPixels - horizontalPad * 2 - colGap * (cols - 1)) / cols).coerceAtLeast(dp(120))
        val artistDisplay = data?.artistName?.ifBlank { route.artistName } ?: route.artistName

        val grid = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(horizontalPad, dp(6), horizontalPad, dp(24))
        }
        var i = 0
        while (i < releases.size) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (c in 0 until cols) {
                val item = releases.getOrNull(i + c)
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (c > 0) marginStart = colGap
                }
                if (item != null) {
                    row.addView(
                        makeArtistReleaseCard(
                            album = item,
                            cardSizePx = cardWidth,
                            onClick = {
                                pushRoute(
                                    MediaDetailRoute.Album(
                                        albumGuid = item.albumGuid,
                                        albumName = item.albumName,
                                        artistName = artistDisplay,
                                        currentTrackGuid = item.coverTrackGuid
                                    )
                                )
                            },
                            onLongClick = { showArtistAlbumMoreMenu(item, artistDisplay) }
                        ),
                        lp
                    )
                } else {
                    row.addView(View(activity), lp)
                }
            }
            grid.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) topMargin = dp(16)
                }
            )
            i += cols
        }
        bodyContainer.addView(grid)
    }

    private fun makeSubPageLargeHeader(title: String, subtitle: String, insetTop: Int): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), insetTop + dp(62), dp(20), dp(10))
            addView(TextView(activity).apply {
                text = title
                typeface = assets.getSystemTypefaceForWeight(800)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                setTextColor(palette.primaryInk)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (subtitle.isNotBlank()) {
                addView(TextView(activity).apply {
                    text = subtitle
                    typeface = assets.sfRegular
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTextColor(palette.secondaryInk)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                })
            }
        }
    }

    private fun makeCatalogSectionHeader(
        title: String,
        showChevron: Boolean,
        onClick: (() -> Unit)?
    ): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(10))
            if (onClick != null) {
                setOnClickListener { onClick() }
            }
            addView(TextView(activity).apply {
                text = title
                typeface = assets.getSystemTypefaceForWeight(700)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                setTextColor(palette.primaryInk)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (showChevron) {
                val chevron = HalcyonVectorIconView(activity, assets, "ic_am_chevron_right", 16f, 16f).apply {
                    setTint(palette.primaryInk, 0.84f)
                }
                addView(
                    chevron,
                    LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                        marginStart = dp(5)
                        topMargin = dp(1)
                    }
                )
            }
        }
    }

    private fun makeArtistReleaseShelf(albums: List<DetailAlbumSummary>, artistName: String): View =
        makeReleaseShelf(albums) { album, cardWidth ->
            makeArtistReleaseCard(
                album = album,
                cardSizePx = cardWidth,
                onClick = {
                    pushRoute(
                        MediaDetailRoute.Album(
                            albumGuid = album.albumGuid,
                            albumName = album.albumName,
                            artistName = artistName,
                            currentTrackGuid = album.coverTrackGuid
                        )
                    )
                },
                onLongClick = { showArtistAlbumMoreMenu(album, artistName) }
            )
        }

    private fun <T> makeReleaseShelf(items: List<T>, makeCard: (T, Int) -> View): View =
        makeHorizontalShelf(items, dp(148), dp(12), makeCard)

    private fun <T> makeHorizontalShelf(
        items: List<T>,
        itemWidth: Int,
        gap: Int,
        makeItem: (T, Int) -> View,
    ): HorizontalScrollView {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), 0, dp(20), dp(4))
        }
        items.forEachIndexed { index, item ->
            val child = makeItem(item, itemWidth)
            val height = child.layoutParams?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT
            row.addView(
                child,
                LinearLayout.LayoutParams(itemWidth, height).apply {
                    if (index > 0) marginStart = gap
                }
            )
        }
        return HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun renderMemories(route: MediaDetailRoute.Memories, data: MusicMemoryMonth) {
        val insetTop = verticalInsets().first
        val category = route.category
        if (category != null) {
            renderMemoryList(route.month, category, data.rankings.getValue(category))
            return
        }
        val now = YearMonth.now()
        var shown = route
        var monthData = data
        var request = 0L
        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, insetTop + dp(58), 0, 0)
        }
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val year = memoryText("", 16f, true).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(44)
        }
        controls.addView(year, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply {
            gravity = Gravity.END
            marginEnd = dp(20)
        })
        var months: HorizontalScrollView? = null
        var monthsYear: Int? = null
        lateinit var updateMonths: () -> Unit

        fun select(month: YearMonth) {
            val requestId = ++request
            if (month == shown.month) return
            val generation = loadGeneration
            executor.execute {
                val result = runCatching { MusicMemories.load(activity, month) }
                handler.post {
                    if (released || generation != loadGeneration || requestId != request ||
                        routeStack.peek() != shown || content.parent != bodyContainer
                    ) return@post
                    result.onSuccess { fresh ->
                        val yearChanged = month.year != shown.month.year
                        shown = shown.copy(month = month)
                        monthData = fresh
                        routeStack.pop()
                        routeStack.push(shown)
                        loadGeneration++
                        year.text = "${shown.month.year} 年 ▾"
                        if (yearChanged) {
                            // Rebuild only the month strip when the available months change.
                            monthsYear = null
                        }
                        updateMonths()
                        renderMemoryRankings(content, shown, fresh)
                    }.onFailure {
                        Toast.makeText(activity, "暂时无法读取播放记录", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        fun selectCurrentYear(anchor: View) {
            val years = now.year downTo minOf(monthData.firstMonth.year, now.year)
            val entries = years.map { candidate ->
                BrowseSortPopup.Entry("$candidate 年", selected = candidate == shown.month.year) {
                    dismissMemoryYearMenu()
                    val lastMonth = if (candidate == now.year) now.monthValue else 12
                    select(YearMonth.of(candidate, minOf(shown.month.monthValue, lastMonth)))
                }
            }
            val (top, bottom) = verticalInsets()
            memoryYearMenu = BrowseSortPopup.show(
                activity, assets, root, anchor, top, bottom, entries,
                PathInterpolator(0.32f, 0.68f, 0.20f, 1.0f), ::dismissMemoryYearMenu,
                backgroundColor = PopupColors.BACKGROUND or 0xFF000000.toInt()
            )
        }

        updateMonths = {
            val month = shown.month
            if (monthsYear != month.year) {
                months?.let(controls::removeView)
                val monthCount = if (month.year == now.year) now.monthValue else 12
                val strip = makeHorizontalShelf((1..monthCount).toList(), dp(57), dp(5)) { number, _ ->
                    memoryText("$number 月", 15f).apply {
                        gravity = Gravity.CENTER
                        minimumHeight = dp(44)
                        setOnClickListener { select(YearMonth.of(month.year, number)) }
                    }
                }
                months = strip
                monthsYear = month.year
                controls.addView(strip)
                strip.post { strip.scrollTo(dp(62) * (month.monthValue - 4).coerceAtLeast(0), 0) }
            }
            val row = months?.getChildAt(0) as? LinearLayout
            if (row != null) {
                for (index in 0 until row.childCount) {
                    val item = row.getChildAt(index) as TextView
                    val selected = index + 1 == month.monthValue
                    item.isSelected = selected
                    item.typeface = if (selected) assets.sfSemibold else assets.sfRegular
                    item.background = if (selected) GradientDrawable().apply {
                        cornerRadius = dpF(14f)
                        setColor(palette.surfaceTintStrong)
                    } else null
                }
            }
        }
        year.text = "${shown.month.year} 年 ▾"
        year.setOnClickListener(::selectCurrentYear)
        updateMonths()
        bodyContainer.addView(controls)
        bodyContainer.addView(content)
        renderMemoryRankings(content, shown, data)
    }

    private fun renderMemoryRankings(
        content: LinearLayout,
        route: MediaDetailRoute.Memories,
        data: MusicMemoryMonth,
    ) {
        content.removeAllViews()
        content.addView(memoryText("${route.month.monthValue} 月累计听歌时长", 15f).apply {
            setTextColor(palette.secondaryInk)
            setPadding(dp(20), dp(25), dp(20), dp(5))
        })
        content.addView(memoryText(memoryDuration(data.total), 32f, true).apply {
            setPadding(dp(20), 0, dp(20), dp(16))
        })
        if (data.total == 0L) {
            content.addView(makeStatusText("这个月还没有听歌记录"))
            return
        }
        MemoryCategory.entries.forEach { section ->
            val ranks = data.rankings.getValue(section)
            if (ranks.isEmpty()) return@forEach
            content.addView(makeCatalogSectionHeader(section.label, showChevron = true) {
                pushRoute(route.copy(category = section))
            })
            val top = ranks.take(10).mapIndexed { index, rank -> index + 1 to rank }
            val shelf = if (section == MemoryCategory.SONG) {
                val width = (activity.resources.displayMetrics.widthPixels - dp(52)).coerceIn(dp(210), dp(418))
                makeHorizontalShelf(top.chunked(3), width, dp(14)) { column, _ ->
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        column.forEach { (index, rank) -> addView(makeMemoryRow(section, rank, index)) }
                    }
                }
            } else {
                makeReleaseShelf(top) { (index, rank), side -> makeMemoryCard(section, rank, index, side) }
            }
            content.addView(shelf)
        }
    }

    private fun dismissMemoryYearMenu() {
        memoryYearMenu?.let(root::removeView)
        memoryYearMenu = null
    }

    fun refreshMemoryLayout() {
        if (routeStack.peek() is MediaDetailRoute.Memories) loadCurrentRoute()
    }

    private class MemoryCell(val bind: (MemoryRank, Int) -> Unit)
    private class MemoryCoverRequest {
        @Volatile var superseded = false
    }

    private fun renderMemoryList(month: YearMonth, category: MemoryCategory, ranks: List<MemoryRank>) {
        scrollView.visibility = View.GONE
        val (insetTop, insetBottom) = verticalInsets()
        val dm = activity.resources.displayMetrics
        val columns = if (dm.widthPixels > dm.heightPixels) 3 else 2
        val side = (dm.widthPixels - dp(40) - dp(12) * (columns - 1)) / columns
        val rankAdapter = object : BaseAdapter() {
            override fun getCount() = ranks.size
            override fun getItem(position: Int) = ranks[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: if (category == MemoryCategory.SONG) {
                    createMemoryRow(category)
                } else {
                    createMemoryCard(category, side)
                }
                (view.tag as MemoryCell).bind(getItem(position), position + 1)
                return view.apply {
                    layoutParams = android.widget.AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        if (category == MemoryCategory.SONG) dp(63) else side
                    )
                }
            }
        }
        val ranksView = if (category == MemoryCategory.SONG) {
            ListView(activity).apply {
                divider = null
                adapter = rankAdapter
            }
        } else {
            GridView(activity).apply {
                numColumns = columns
                horizontalSpacing = dp(12)
                verticalSpacing = dp(12)
                adapter = rankAdapter
            }
        }
        ranksView.clipToPadding = false
        ranksView.overScrollMode = View.OVER_SCROLL_NEVER
        ranksView.isVerticalScrollBarEnabled = false
        ranksView.setPadding(dp(20), 0, dp(20), insetBottom + dp(18))
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(memoryText("${month.year} 年 ${month.monthValue} 月", 15f).apply {
                setPadding(dp(20), dp(12), dp(20), dp(8))
            })
            if (ranks.isEmpty()) {
                addView(makeStatusText("这个月还没有听歌记录"))
            } else {
                addView(ranksView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        memoryList = panel
        root.addView(panel, root.indexOfChild(topBar), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ).apply { topMargin = insetTop + dp(54) })
    }

    private fun makeMemoryCard(category: MemoryCategory, rank: MemoryRank, index: Int, side: Int): View =
        createMemoryCard(category, side).apply { (tag as MemoryCell).bind(rank, index) }

    private fun createMemoryCard(category: MemoryCategory, side: Int): FrameLayout {
        val (frame, image, badge) = createMemoryCover(side)
        val name = memoryCaption("", 14f, true)
        val subtitle = memoryCaption("", 12f)
        val duration = memoryCaption("", 12f)
        frame.addView(View(activity).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, 0xED000000.toInt())
            )
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (side * 0.52f).toInt(), Gravity.BOTTOM))
        frame.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = (side * 0.4f).toInt()
            setPadding(dp(8), dp(6), dp(8), dp(6))
            addView(name)
            addView(subtitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) })
            addView(duration, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) })
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        frame.tag = MemoryCell { rank, index ->
            name.text = rank.name
            subtitle.text = rank.subtitle
            subtitle.visibility = if (rank.subtitle.isBlank()) View.GONE else View.VISIBLE
            duration.text = memoryDuration(rank.duration)
            badge.text = index.toString()
            bindMemoryCover(image, category, rank, side)
            frame.setOnClickListener { openMemoryEntry(category, rank) }
        }
        return frame
    }

    private fun createMemoryCover(side: Int): Triple<FrameLayout, ImageView, TextView> {
        val frame = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(palette.surfaceTintStrong)
            }
            clipToOutline = true
            minimumHeight = side
            layoutParams = LinearLayout.LayoutParams(side, side)
        }
        val image = makeRoundedThumb(side, dpF(8f))
        frame.addView(image, FrameLayout.LayoutParams(-1, -1))
        val badge = memoryText("", 17f, true).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(29)
            minimumHeight = minWidth
            setTextColor(Color.WHITE)
            setPadding(dp(4), dp(1), dp(4), dp(1))
            background = GradientDrawable().apply {
                cornerRadius = dpF(20f)
                setColor(0xB7000000.toInt())
            }
        }
        frame.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT).apply {
            topMargin = dp(8)
            leftMargin = topMargin
        })
        return Triple(frame, image, badge)
    }

    private fun bindMemoryCover(image: ImageView, category: MemoryCategory, rank: MemoryRank, side: Int) {
        (image.tag as? MemoryCoverRequest)?.superseded = true
        if (released) return
        val gen = loadGeneration
        val request = MemoryCoverRequest()
        image.tag = request
        val track = rank.track
        val cached = if (track.guid != 0L) QueueCoverRepository.getCachedCoverThumbnail(track.guid) else null
        val artistKey = rank.name to side
        val known = if (category == MemoryCategory.ARTIST) memoryArtistCovers.get(artistKey) else cached
        image.setImageBitmap(known)
        if (known != null) return
        memoryCoverExecutor.execute {
            if (released || gen != loadGeneration || request.superseded) return@execute
            val photo = if (category == MemoryCategory.ARTIST) ArtistCoverIndex.findCoverPath(rank.name) else null
            val bitmap = photo?.let { QueueCoverRepository.decodeSampledFile(it, side) }
                ?: cached ?: QueueCoverRepository.loadCoverThumbnail(track, side)
            if (bitmap != null && category == MemoryCategory.ARTIST) memoryArtistCovers.put(artistKey, bitmap)
            handler.post {
                if (!released && gen == loadGeneration && !request.superseded) image.setImageBitmap(bitmap)
            }
        }
    }

    private fun makeMemoryRow(category: MemoryCategory, rank: MemoryRank, index: Int): View =
        createMemoryRow(category).apply { (tag as MemoryCell).bind(rank, index) }

    private fun createMemoryRow(category: MemoryCategory): View = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(63)
        val number = memoryText("", 12f).apply { gravity = Gravity.CENTER }
        val side = dp(46)
        addView(number, LinearLayout.LayoutParams(dp(28), side))
        val image = makeRoundedThumb(side, dpF(8f))
        addView(image)
        val name = memoryText("", 15f, true)
        val subtitle = memoryText("", 12f).apply { setTextColor(palette.secondaryInk) }
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
            addView(name)
            addView(subtitle)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val duration = memoryText("", 12f).apply { setTextColor(palette.secondaryInk) }
        addView(duration)
        tag = MemoryCell { rank, index ->
            number.text = index.toString()
            name.text = rank.name
            subtitle.text = rank.subtitle
            subtitle.visibility = if (rank.subtitle.isBlank()) View.GONE else View.VISIBLE
            duration.text = memoryDuration(rank.duration)
            bindMemoryCover(image, category, rank, side)
            setOnClickListener { openMemoryEntry(category, rank) }
        }
    }

    private fun openMemoryEntry(category: MemoryCategory, rank: MemoryRank) {
        when (category) {
            MemoryCategory.ARTIST -> openArtistFromName(rank.name, rank.track.guid)
            MemoryCategory.ALBUM -> pushRoute(MediaDetailRoute.Album(rank.albumGuid, rank.name, rank.subtitle, rank.track.guid))
            MemoryCategory.SONG -> {
                val track = rank.track
                val mediaId = track.mediaId ?: if (rank.inLibrary) TrackCatalog.buildTrackMediaId(0L, 6, track.guid, 0L) else null
                if (mediaId == null) {
                    Toast.makeText(activity, "这首歌已不在当前曲库", Toast.LENGTH_SHORT).show()
                    return
                }
                PlaybackStateStore.playLibraryTrack(
                    LibraryBrowseItem(false, track.title, playMediaId = mediaId, guid = track.guid, filePath = track.filePath),
                    null
                )
            }
        }
    }

    private fun memoryText(value: String, size: Float, bold: Boolean = false): TextView = TextView(activity).apply {
        text = value
        gravity = Gravity.CENTER_VERTICAL
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(palette.primaryInk)
        typeface = if (bold) assets.sfSemibold else assets.sfRegular
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun memoryCaption(value: String, size: Float, bold: Boolean = false): TextView =
        memoryText(value, size, bold).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(Color.WHITE)
        }

    private fun memoryDuration(duration: Long): String {
        val seconds = duration / 1_000
        val minutes = seconds / 60
        return when {
            minutes >= 60 -> "${minutes / 60} 小时 ${minutes % 60} 分 ${seconds % 60} 秒"
            minutes > 0 -> "$minutes 分 ${seconds % 60} 秒"
            seconds == 0L && duration > 0L -> "不到 1 秒"
            else -> "$seconds 秒"
        }
    }

    private fun makeArtistReleaseCard(
        album: DetailAlbumSummary,
        cardSizePx: Int,
        onClick: () -> Unit,
        onLongClick: () -> Unit
    ): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setOnClickListener { onClick() }
            setOnLongClickListener {
                onLongClick()
                true
            }
            val cover = makeRoundedThumb(cardSizePx, dpF(8f))
            loadThumbAsync(cover, album.coverTrackGuid, album.coverFilePath, album.coverArtPath, cardSizePx)
            addView(cover, LinearLayout.LayoutParams(cardSizePx, cardSizePx))

            addView(TextView(activity).apply {
                text = album.albumName
                typeface = assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(palette.primaryInk)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(6), 0, 0)
            })

            val sub = MediaDetailRepository.formatAlbumHeaderYear(album.year)
                ?: "${album.trackCount} 首歌曲"
            if (sub.isNotBlank()) {
                addView(TextView(activity).apply {
                    text = sub
                    typeface = assets.sfRegular
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(palette.secondaryInk)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                })
            }
        }
    }

    private fun makeArtistRankedSongRow(
        track: DetailTrack,
        showDivider: Boolean,
        onPlay: () -> Unit,
        onMore: () -> Unit
    ): View {
        val wrapper = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            setPadding(dp(20), dp(6), dp(10), dp(6))
            setOnClickListener { onPlay() }
            setOnLongClickListener {
                onMore()
                true
            }
        }

        val cover = makeRoundedThumb(dp(48), dpF(8f))
        loadThumbAsync(cover, track.guid, track.filePath, track.coverPath, dp(48))
        row.addView(cover, LinearLayout.LayoutParams(dp(48), dp(48)))

        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        val titleTv = TextView(activity).apply {
            text = track.title
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subParts = ArrayList<String>(2).apply {
            track.album.takeIf(String::isNotBlank)?.let(::add)
            MediaDetailRepository.formatAlbumHeaderYear(track.albumYear)?.let(::add)
        }
        val subTv = TextView(activity).apply {
            text = subParts.joinToString(" · ")
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
            visibility = if (subParts.isNotEmpty()) View.VISIBLE else View.GONE
        }
        textCol.addView(titleTv)
        textCol.addView(subTv)
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val playCountTv = TextView(activity).apply {
            text = "${track.playCount} 次"
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(palette.secondaryInk)
            maxLines = 1
            setPadding(dp(6), 0, dp(2), 0)
        }
        row.addView(playCountTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val moreIcon = HalcyonVectorIconView(activity, assets, "ic_am_more_vert", 20f, 20f).apply {
            setTint(palette.secondaryInk, 0.90f)
        }
        val moreBtn = FrameLayout(activity).apply {
            addView(moreIcon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { onMore() }
        }
        row.addView(moreBtn, LinearLayout.LayoutParams(dp(36), dp(40)))

        val bindPlayingState: () -> Unit = {
            val isCurrent = PlaybackStateStore.snapshot.guid == track.guid && track.guid != 0L
            titleTv.typeface = if (isCurrent) assets.sfSemibold else assets.sfMedium
            titleTv.setTextColor(palette.primaryInk)
            subTv.setTextColor(palette.secondaryInk)
            playCountTv.setTextColor(if (isCurrent) HalcyonPalette.withAlpha(palette.primaryInk, 0.85f) else palette.secondaryInk)
            row.setBackgroundColor(if (isCurrent) palette.surfaceTint else Color.TRANSPARENT)
        }
        bindPlayingState()
        trackRowBinders.add(bindPlayingState)

        wrapper.addView(row)
        if (showDivider) wrapper.addView(makeHairlineDivider(marginStartDp = 80, marginEndDp = 20))
        return wrapper
    }

    // -------------------------------------------------------------------------
    // Apple Music Album 3-Control Playback Bar ([Shuffle] [▶ 播放] [+])
    // -------------------------------------------------------------------------

    private fun buildAlbumApplePlayBar(
        onPlayAll: () -> Unit,
        onShufflePlay: () -> Unit,
        onQuickMore: () -> Unit
    ) {
        actionBarRow.removeAllViews()
        actionBarRow.gravity = Gravity.CENTER
        actionBarRow.setPadding(dp(20), dp(4), dp(20), dp(18))

        val circleFill = if (palette.isDark) 0x26FFFFFF else 0x16000000
        val circleBorder = if (palette.isDark) 0x22FFFFFF else 0x18000000

        val shuffleCircle = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(circleFill)
                setStroke(dp(1).coerceAtLeast(1), circleBorder)
            }
            val icon = HalcyonVectorIconView(activity, assets, "ic_am_shuffle", 20f, 20f).apply {
                setTint(palette.primaryInk, 0.94f)
            }
            addView(icon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { onShufflePlay() }
        }

        val pillFill = if (palette.isDark) Color.WHITE else palette.primaryInk
        val pillContentTint = if (palette.isDark) 0xFF111111.toInt() else Color.WHITE
        val playPill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(24f)
                setColor(pillFill)
            }
            val icon = HalcyonVectorIconView(activity, assets, "ic_am_play_solid", 19f, 19f).apply {
                setTint(pillContentTint, 1f)
            }
            val tv = TextView(activity).apply {
                text = "播放"
                typeface = assets.sfSemibold
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(pillContentTint)
                maxLines = 1
            }
            addView(icon, LinearLayout.LayoutParams(dp(19), dp(19)).apply { marginEnd = dp(6) })
            addView(tv)
            setOnClickListener { onPlayAll() }
        }

        val plusCircle = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(circleFill)
                setStroke(dp(1).coerceAtLeast(1), circleBorder)
            }
            val icon = HalcyonVectorIconView(activity, assets, "ic_am_add", 17f, 17f).apply {
                setTint(palette.primaryInk, 0.94f)
            }
            addView(icon, FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER))
            setOnClickListener { onQuickMore() }
        }

        actionBarRow.addView(shuffleCircle, LinearLayout.LayoutParams(dp(48), dp(48)))
        actionBarRow.addView(
            playPill,
            LinearLayout.LayoutParams(dp(182), dp(48)).apply {
                marginStart = dp(14)
                marginEnd = dp(14)
            }
        )
        actionBarRow.addView(plusCircle, LinearLayout.LayoutParams(dp(48), dp(48)))
    }

    // -------------------------------------------------------------------------
    // Lyrico Online Artist Centered Action Bar ([Shuffle] [▶ Play] [★ Favorite])
    // -------------------------------------------------------------------------

    private fun buildArtistOnlinePlayBar(
        artistName: String,
        onPlayAll: () -> Unit,
        onShufflePlay: () -> Unit
    ) {
        actionBarRow.removeAllViews()
        actionBarRow.gravity = Gravity.CENTER
        actionBarRow.setPadding(dp(20), dp(2), dp(20), dp(18))

        val sideFill = if (palette.isDark) 0x26FFFFFF else 0x16000000
        val sideActiveFill = if (palette.isDark) 0x3DFFFFFF else 0x22000000
        val sideBorder = if (palette.isDark) 0x24FFFFFF else 0x18000000

        // Left: Shuffle (48dp frosted circle)
        val shuffleCircle = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(sideFill)
                setStroke(dp(1).coerceAtLeast(1), sideBorder)
            }
            val icon = HalcyonVectorIconView(activity, assets, "ic_am_shuffle", 21f, 21f).apply {
                setTint(palette.primaryInk, 0.94f)
            }
            addView(icon, FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER))
            setOnClickListener { onShufflePlay() }
        }

        // Center: Big Play (66dp solid white circle)
        val playFill = if (palette.isDark) Color.WHITE else palette.primaryInk
        val playTint = if (palette.isDark) 0xFF111111.toInt() else Color.WHITE
        val playCircle = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(playFill)
            }
            val icon = HalcyonVectorIconView(activity, assets, "ic_am_play_solid", 30f, 30f).apply {
                setTint(playTint, 1f)
            }
            addView(
                icon,
                FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER).apply {
                    marginStart = dp(2)
                }
            )
            setOnClickListener { onPlayAll() }
        }

        // Right: Favorite / Star (48dp frosted circle)
        var favorited = FavoriteArtistStore.isFavorited(activity, artistName)
        val favBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (favorited) sideActiveFill else sideFill)
            setStroke(dp(1).coerceAtLeast(1), sideBorder)
        }
        val favIcon = HalcyonVectorIconView(
            activity,
            assets,
            if (favorited) "ic_am_star_filled" else "ic_am_sheet_favorite",
            22f,
            22f
        ).apply {
            setTint(palette.primaryInk, if (favorited) 1f else 0.94f)
        }
        val favCircle = FrameLayout(activity).apply {
            background = favBg
            addView(favIcon, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            setOnClickListener {
                favorited = FavoriteArtistStore.toggle(activity, artistName)
                favBg.setColor(if (favorited) sideActiveFill else sideFill)
                favIcon.setDrawable(if (favorited) "ic_am_star_filled" else "ic_am_sheet_favorite", 22f, 22f)
                favIcon.setTint(palette.primaryInk, if (favorited) 1f else 0.94f)
                onArtistFavoriteChanged()
                Toast.makeText(activity, if (favorited) "已收藏歌手并置顶" else "已取消收藏", Toast.LENGTH_SHORT).show()
            }
        }

        actionBarRow.addView(shuffleCircle, LinearLayout.LayoutParams(dp(48), dp(48)))
        actionBarRow.addView(
            playCircle,
            LinearLayout.LayoutParams(dp(66), dp(66)).apply {
                marginStart = dp(22)
                marginEnd = dp(22)
            }
        )
        actionBarRow.addView(favCircle, LinearLayout.LayoutParams(dp(48), dp(48)))
    }

    // -------------------------------------------------------------------------
    // Playback Actions & Player-Focused "更多操作" Menus
    // -------------------------------------------------------------------------

    private fun playTracksOrdered(tracks: List<DetailTrack>, startIndex: Int) {
        if (tracks.isEmpty()) return
        val idx = startIndex.coerceIn(tracks.indices)
        val browseItems = tracks.map(DetailTrack::toBrowseItem)
        val target = browseItems[idx]
        if (PlaybackStateStore.snapshot.shuffleEnabled) {
            PlaybackStateStore.setShuffleEnabled(false)
        }
        val plan = BrowseQueueOrderPlanner.buildBrowsePlayOrderPlan(
            browseItems, target, BrowseSortMode.NEUTRON_DEFAULT
        )
        PlaybackStateStore.playLibraryTrack(target, plan)
    }

    private fun playTracksShuffled(tracks: List<DetailTrack>) {
        if (tracks.isEmpty()) return
        val browseItems = tracks.map(DetailTrack::toBrowseItem)
        val pick = browseItems[Random.nextInt(browseItems.size)]
        PlaybackStateStore.setShuffleEnabled(true)
        PlaybackStateStore.playLibraryTrack(pick, null)
    }

    private fun dismissBottomSheet(animate: Boolean = true) {
        actionSheet.dismiss(animate)
        val overlay = bottomSheetOverlay ?: return
        bottomSheetOverlay = null
        if (!animate || overlay.childCount == 0) {
            root.removeView(overlay)
            return
        }
        val panel = overlay.getChildAt(0)
        overlay.animate().cancel()
        panel.animate().cancel()
        overlay.animate().alpha(0f).setDuration(150L).start()
        panel.animate()
            .translationY(dpF(90f))
            .setDuration(150L)
            .withEndAction { root.removeView(overlay) }
            .start()
    }

    private fun showAppleActionSheet(
        title: String,
        subtitle: String,
        tertiary: String,
        coverBitmap: Bitmap?,
        coverTrackGuid: Long = 0L,
        coverFilePath: String? = null,
        coverArtPath: String? = null,
        actions: List<AppleSheetAction>
    ) {
        if (released) return
        dismissBottomSheet(animate = false)
        actionSheet.show(
            title,
            subtitle,
            tertiary,
            coverBitmap,
            cover = QueueTrackItem(
                coverTrackGuid, title, subtitle, "",
                filePath = coverFilePath, coverPath = coverArtPath
            ),
            actions = actions
        )
    }

    private fun showAlbumDescriptionSheet(albumName: String, note: String) {
        if (released) return
        dismissBottomSheet(animate = false)

        val overlay = FrameLayout(activity).apply {
            setBackgroundColor(0xB2000000.toInt())
            isClickable = true
            isFocusable = true
            alpha = 0f
            setOnClickListener { dismissBottomSheet() }
        }
        val (_, insetBottom) = verticalInsets()
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    dpF(22f), dpF(22f),
                    dpF(22f), dpF(22f),
                    0f, 0f,
                    0f, 0f
                )
                setColor(0xFF060608.toInt())
            }
            setPadding(dp(22), dp(22), dp(22), insetBottom + dp(26))
        }
        panel.addView(TextView(activity).apply {
            text = albumName
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, dp(18))
        })
        val maxBodyH = (activity.resources.displayMetrics.heightPixels * 0.68f).toInt()
        val bodyScroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedSpec = MeasureSpec.makeMeasureSpec(maxBodyH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedSpec)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(TextView(activity).apply {
                text = note
                typeface = assets.sfRegular
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(0xFFF4F4F8.toInt())
                setLineSpacing(dpF(6f), 1f)
            })
        }
        panel.addView(
            bodyScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        overlay.addView(
            panel,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
        root.addView(
            overlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        bottomSheetOverlay = overlay
        panel.translationY = dpF(110f)
        overlay.animate().alpha(1f).setDuration(180L).start()
        panel.animate()
            .translationY(0f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun showTrackMoreMenu(
        track: DetailTrack,
        pool: List<DetailTrack>,
        index: Int,
        inAlbumPage: Boolean
    ) {
        val snap = PlaybackStateStore.snapshot
        val isCurrent = snap.guid == track.guid && track.guid != 0L

        val actions = ArrayList<AppleSheetAction>(8).apply {
            add(AppleSheetAction("ic_am_sheet_play", "立即播放") {
                playTracksOrdered(pool, index)
            })
            add(AppleSheetAction("ic_am_sheet_playnext", "加入稍后播放", viewId = R.id.action_queue_play_later) {
                PlaybackStateStore.addToActiveQueue(activity, playLater = true) { listOf(track.guid) }
            })
            if (isCurrent) {
                val favLabel = if (snap.isFavorited) "取消喜爱" else "喜爱"
                add(AppleSheetAction("ic_am_sheet_favorite", favLabel) {
                    PlaybackStateStore.toggleFavoriteRating()
                })
            }
            if (inAlbumPage && track.artist.isNotBlank()) {
                add(AppleSheetAction("ic_am_sheet_artist", "前往歌手") {
                    openArtistFromName(track.artist, track.guid)
                })
            } else if (!inAlbumPage) {
                add(AppleSheetAction("ic_am_sheet_shuffle", "随机播放") {
                    playTracksShuffled(pool)
                })
                if (track.album.isNotBlank()) {
                    add(AppleSheetAction("ic_am_sheet_album", "前往专辑") {
                        pushRoute(MediaDetailRoute.Album(track.albumGuid, track.album, track.artist, track.guid))
                    })
                }
            }
            add(AppleSheetAction("ic_am_sheet_edit", "编辑标签与歌词") {
                LyricoLauncher.openSongTags(activity, track.toPlaybackSnapshot())
            })
            add(AppleSheetAction("ic_am_sheet_bpm", "分析 BPM") {
                BpmAnalysis.start(activity, track.guid)
            })
            add(AppleSheetAction("ic_am_sheet_gain", "计算增益") {
                BpmAnalysis.start(activity, track.guid, gain = true)
            })
            add(AppleSheetAction("ic_am_sheet_info", "曲目信息") {
                handler.post { showTrackInfoSheet(track) }
            })
        }
        val tertiary = track.album.ifBlank { track.genre }
        showAppleActionSheet(
            title = track.title,
            subtitle = track.artist,
            tertiary = tertiary,
            coverBitmap = if (inAlbumPage) currentHeroBitmap else null,
            coverTrackGuid = track.guid,
            coverFilePath = track.filePath,
            coverArtPath = track.coverPath,
            actions = actions
        )
    }

    private fun showTrackInfoSheet(track: DetailTrack) {
        val ext = track.filePath?.let { path ->
            val name = if (isRemoteTrackPath(path)) pan115DisplayName(path) else File(path).name
            name.substringAfterLast('.', "")
        }
        val parsed = AudioQualityClassifier.parseNeutronFormat(track.formatUid, track.format)
        val codec = AudioQualityClassifier.normalizeCodec(parsed.codec, ext)
        val quality = AudioQualityClassifier.classify(codec, parsed.bits, parsed.sampleRate)
        val qualityLine = when {
            quality.detail.isNotBlank() && quality.detail != quality.label -> "${quality.label}（${quality.detail}）"
            quality.label.isNotBlank() -> quality.label
            else -> "未知"
        }
        val sourceLine = when {
            track.filePath.isNullOrBlank() -> "未知"
            isPan115SourcePath(track.filePath) -> "115 网盘 · ${pan115DisplayName(track.filePath)}"
            else -> track.filePath
        }
        val actions = ArrayList<AppleSheetAction>(5).apply {
            if (track.trackNr > 0) {
                val discPrefix = if (track.discNr > 0) "Disc ${track.discNr} · " else ""
                add(AppleSheetAction("ic_ui_disc_3_24dp", "音轨号", "$discPrefix#${track.trackNr}") {})
            }
            MediaDetailRepository.formatTrackDuration(track.durationMs).takeIf(String::isNotBlank)?.let {
                add(AppleSheetAction("ic_am_sheet_clock", "时长", it) {})
            }
            add(AppleSheetAction("ic_am_sheet_play", "播放次数", "${track.playCount} 次") {})
            add(AppleSheetAction("ic_am_sheet_bpm", "音质规格", qualityLine) {})
            add(AppleSheetAction("ic_playlist_all_folders", "来源路径", sourceLine) {
                LyricoLauncher.openAudioWithChooser(
                    activity,
                    track.filePath,
                    track.title,
                    track.artist,
                    track.album,
                    track.durationMs
                )
            })
        }
        val inAlbumPage = routeStack.peek() is MediaDetailRoute.Album
        showAppleActionSheet(
            title = track.title,
            subtitle = track.artist,
            tertiary = track.album.ifBlank { track.genre },
            coverBitmap = if (inAlbumPage) currentHeroBitmap else null,
            coverTrackGuid = track.guid,
            coverFilePath = track.filePath,
            coverArtPath = track.coverPath,
            actions = actions
        )
    }

    private fun showAlbumMoreMenu(data: AlbumDetailData) {
        val actions = ArrayList<AppleSheetAction>(6).apply {
            add(AppleSheetAction("ic_am_sheet_play", "播放全部") {
                playTracksOrdered(data.tracks, 0)
            })
            add(AppleSheetAction("ic_am_sheet_shuffle", "随机播放") {
                playTracksShuffled(data.tracks)
            })
            add(AppleSheetAction("ic_am_sheet_playnext", "整张专辑加入稍后播放", viewId = R.id.action_queue_play_album_later) {
                PlaybackStateStore.addToActiveQueue(activity, playLater = true) { data.tracks.map { it.guid } }
            })
            add(AppleSheetAction("ic_am_sheet_playnext", "加入队列", viewId = R.id.action_queue_append_album) {
                PlaybackStateStore.addToActiveQueue(activity, playLater = false) { data.tracks.map { it.guid } }
            })
            if (data.artistName.isNotBlank()) {
                add(AppleSheetAction("ic_am_sheet_artist", "前往歌手") {
                    openArtistFromName(data.artistName, data.tracks.firstOrNull()?.guid ?: 0L)
                })
            }
            if (data.albumGuid != 0L) {
                add(AppleSheetAction("ic_am_sheet_bpm", "分析专辑 BPM") {
                    BpmAnalysis.start(activity, null, gain = false, album = data.albumGuid)
                })
                add(AppleSheetAction("ic_am_sheet_gain", "专辑增益分析") {
                    BpmAnalysis.start(activity, null, gain = true, album = data.albumGuid)
                })
            }
            add(AppleSheetAction("ic_am_sheet_edit", "在 Lyrico 中查看专辑") {
                LyricoLauncher.openAlbumPage(
                    activity,
                    PlaybackSnapshot(
                        guid = data.tracks.firstOrNull()?.guid ?: 0L,
                        title = data.tracks.firstOrNull()?.title.orEmpty(),
                        artist = data.artistName,
                        album = data.albumName
                    )
                )
            })
        }
        val tertiary = listOfNotNull(
            data.genre?.takeIf(String::isNotBlank),
            MediaDetailRepository.formatAlbumHeaderYear(data.year)
        ).joinToString(" · ")
        showAppleActionSheet(
            title = data.albumName,
            subtitle = data.artistName,
            tertiary = tertiary,
            coverBitmap = currentHeroBitmap,
            coverTrackGuid = data.tracks.firstOrNull()?.guid ?: 0L,
            coverFilePath = data.tracks.firstOrNull()?.filePath,
            coverArtPath = data.tracks.firstOrNull()?.coverPath,
            actions = actions
        )
    }

    private fun showArtistAlbumMoreMenu(album: DetailAlbumSummary, artistName: String) {
        val loadAlbumGuids = {
            MediaDetailRepository.loadAlbumDetail(activity, album.albumGuid, album.albumName, artistName)
                ?.tracks.orEmpty().map { it.guid }
        }
        val actions = ArrayList<AppleSheetAction>(6).apply {
            add(AppleSheetAction("ic_am_sheet_play", "播放此专辑") {
                loadAndPlayAlbum(album.albumGuid, album.albumName, artistName, shuffle = false)
            })
            add(AppleSheetAction("ic_am_sheet_shuffle", "随机播放此专辑") {
                loadAndPlayAlbum(album.albumGuid, album.albumName, artistName, shuffle = true)
            })
            add(AppleSheetAction("ic_am_sheet_playnext", "整张专辑加入稍后播放", viewId = R.id.action_queue_play_album_later) {
                PlaybackStateStore.addToActiveQueue(activity, playLater = true, loadGuids = loadAlbumGuids)
            })
            add(AppleSheetAction("ic_am_sheet_playnext", "加入队列", viewId = R.id.action_queue_append_album) {
                PlaybackStateStore.addToActiveQueue(activity, playLater = false, loadGuids = loadAlbumGuids)
            })
            add(AppleSheetAction("ic_am_sheet_album", "查看专辑详情") {
                pushRoute(MediaDetailRoute.Album(album.albumGuid, album.albumName, artistName, album.coverTrackGuid))
            })
            if (album.albumGuid != 0L) {
                add(AppleSheetAction("ic_am_sheet_bpm", "分析专辑 BPM") {
                    BpmAnalysis.start(activity, null, gain = false, album = album.albumGuid)
                })
                add(AppleSheetAction("ic_am_sheet_gain", "专辑增益分析") {
                    BpmAnalysis.start(activity, null, gain = true, album = album.albumGuid)
                })
            }
            add(AppleSheetAction("ic_am_sheet_edit", "在 Lyrico 中打开专辑") {
                LyricoLauncher.openAlbumPage(
                    activity,
                    PlaybackSnapshot(artist = artistName, album = album.albumName)
                )
            })
        }
        showAppleActionSheet(
            title = album.albumName,
            subtitle = artistName,
            tertiary = "${album.trackCount} 首歌曲",
            coverBitmap = null,
            coverTrackGuid = album.coverTrackGuid,
            coverFilePath = album.coverFilePath,
            coverArtPath = album.coverArtPath,
            actions = actions
        )
    }

    private fun loadAndPlayAlbum(albumGuid: Long, albumName: String, artistName: String, shuffle: Boolean) {
        executor.execute {
            val loaded = MediaDetailRepository.loadAlbumDetail(activity, albumGuid, albumName, artistName)
            handler.post {
                if (released) return@post
                val tracks = loaded?.tracks.orEmpty()
                if (tracks.isEmpty()) {
                    Toast.makeText(activity, "未找到该专辑曲目", Toast.LENGTH_SHORT).show()
                    return@post
                }
                if (shuffle) playTracksShuffled(tracks) else playTracksOrdered(tracks, 0)
            }
        }
    }

    private fun showArtistMoreMenu(data: ArtistDetailData) {
        val actions = ArrayList<AppleSheetAction>(4).apply {
            add(AppleSheetAction("ic_am_sheet_play", "按排行播放全部") {
                playTracksOrdered(data.rankedTracks.ifEmpty { data.tracks }, 0)
            })
            add(AppleSheetAction("ic_am_sheet_shuffle", "随机播放全部") {
                playTracksShuffled(data.tracks)
            })
            add(AppleSheetAction("ic_am_sheet_artist", "在 Lyrico 中查看歌手") {
                LyricoLauncher.openArtistPage(
                    activity,
                    PlaybackSnapshot(
                        guid = data.rankedTracks.firstOrNull()?.guid ?: 0L,
                        title = data.rankedTracks.firstOrNull()?.title.orEmpty(),
                        artist = data.artistName,
                        album = data.rankedTracks.firstOrNull()?.album.orEmpty()
                    )
                )
            })
        }
        showAppleActionSheet(
            title = data.artistName,
            subtitle = "${data.tracks.size} 首歌曲 · ${data.albums.size} 张作品",
            tertiary = "",
            coverBitmap = currentHeroBitmap,
            actions = actions
        )
    }

    private fun openArtistFromName(rawArtist: String, trackGuid: Long) {
        val names = MediaDetailRepository.splitArtistNames(rawArtist)
        if (names.size <= 1) {
            pushRoute(MediaDetailRoute.Artist(0L, names.firstOrNull() ?: rawArtist, trackGuid))
            return
        }
        showChoiceSheet("选择歌手") {
            for (name in names) {
                addRow(name, showChevron = true) {
                    pushRoute(MediaDetailRoute.Artist(0L, name, trackGuid))
                }
            }
            addRow("取消") {}
        }
    }

    private fun showChoiceSheet(title: String, build: LibraryChoicePopup.() -> Unit) {
        if (released || !hostRoot.isAttachedToWindow) return
        choicePopup?.dismiss(animate = false)
        val popup = LibraryChoicePopup(hostRoot, assets, title) { choicePopup = null }
        popup.build()
        choicePopup = popup
        popup.show()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun compactTrackQualityTag(track: DetailTrack): String? {
        val ext = track.filePath?.let { path ->
            val name = if (isRemoteTrackPath(path)) pan115DisplayName(path) else File(path).name
            name.substringAfterLast('.', "")
        }
        val parsed = AudioQualityClassifier.parseNeutronFormat(track.formatUid, track.format)
        val codec = AudioQualityClassifier.normalizeCodec(parsed.codec, ext)
        val info = AudioQualityClassifier.classify(codec, parsed.bits, parsed.sampleRate)
        return when {
            info.label == "高解析度无损" -> "Hi-Res"
            info.label.isNotBlank() -> info.label
            else -> null
        }
    }

    private fun loadHighResTrackCover(track: DetailTrack): Bitmap? =
        loadHighResCoverByFields(track.guid, track.filePath, track.coverPath)

    private fun loadHighResCoverByFields(guid: Long, filePath: String?, coverPath: String?): Bitmap? {
        if (guid != 0L && isPan115SourcePath(filePath)) {
            Pan115Runtime.getCachedCoverFile(guid)?.takeIf { it.exists() }?.let { file ->
                QueueCoverRepository.decodeSampledFile(file.absolutePath, 900)?.let { return it }
            }
        }
        if (!coverPath.isNullOrBlank()) {
            QueueCoverRepository.decodeSampledFile(coverPath, 900)?.let { return it }
        }
        return QueueCoverRepository.loadCoverThumbnail(
            QueueTrackItem(guid = guid, title = "", artist = "", album = "", filePath = filePath, coverPath = coverPath),
            targetPx = 720
        )
    }

    private fun loadThumbAsync(
        target: ImageView,
        guid: Long,
        filePath: String?,
        coverPath: String?,
        sizePx: Int
    ) {
        val gen = loadGeneration
        val cached = if (guid != 0L) QueueCoverRepository.getCachedCoverThumbnail(guid) else null
        if (cached != null) {
            target.setImageBitmap(cached)
            return
        }
        executor.execute {
            val bmp = QueueCoverRepository.loadCoverThumbnail(
                QueueTrackItem(guid = guid, title = "", artist = "", album = "", filePath = filePath, coverPath = coverPath),
                targetPx = sizePx
            )
            if (bmp != null) {
                handler.post {
                    if (!released && gen == loadGeneration) target.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun makeRoundedThumb(sizePx: Int, radiusPx: Float): ImageView {
        return ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(palette.surfaceTintStrong)
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
        }
    }

    private fun makeSectionSubheader(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(palette.secondaryInk)
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
    }

    private fun makeHairlineDivider(marginStartDp: Int, marginEndDp: Int): View {
        return View(activity).apply {
            setBackgroundColor(palette.divider)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                marginStart = dp(marginStartDp)
                marginEnd = dp(marginEndDp)
            }
        }
    }

    private fun makeStatusText(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(palette.secondaryInk)
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(48), dp(24), dp(48))
        }
    }

    /**
     * Apple Music 2-line album note preview that smoothly erases the trailing end of line 2
     * via DST_OUT so "更多" sits cleanly on top of any live dynamic backdrop without a solid box.
     */
    private class FadingTwoLineTextView(
        context: Context,
        private val moreReservePx: Float,
        private val fadeWidthPx: Float
    ) : TextView(context) {
        var onOverflowChanged: ((Boolean) -> Unit)? = null
        private var lastOverflow: Boolean? = null
        private val fadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }
        private var cachedWidth = -1

        private fun checkOverflow(): Boolean {
            val l = layout ?: return false
            if (l.lineCount < 2) return false
            if (l.lineCount > 2) return true
            val line2End = l.getLineEnd(1)
            val truncated = line2End < text.length
            val line2Width = l.getLineWidth(1)
            val overlapsMore = width > 0 && line2Width > width - moreReservePx - fadeWidthPx * 0.5f
            return truncated || overlapsMore
        }

        private fun syncOverflow(overflow: Boolean) {
            if (overflow != lastOverflow) {
                lastOverflow = overflow
                onOverflowChanged?.invoke(overflow)
            }
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            syncOverflow(checkOverflow())
        }

        override fun onDraw(canvas: Canvas) {
            val overflow = checkOverflow()
            syncOverflow(overflow)
            val l = layout
            if (!overflow || l == null || l.lineCount < 2 || width <= 0 || height <= 0) {
                super.onDraw(canvas)
                return
            }
            val w = width.toFloat()
            val h = height.toFloat()
            if (cachedWidth != width) {
                cachedWidth = width
                val fadeStart = (w - moreReservePx - fadeWidthPx).coerceAtLeast(0f)
                val fadeEnd = (w - moreReservePx).coerceAtLeast(fadeStart + 1f)
                fadePaint.shader = LinearGradient(
                    fadeStart, 0f, w, 0f,
                    intArrayOf(Color.TRANSPARENT, Color.BLACK, Color.BLACK),
                    floatArrayOf(0f, ((fadeEnd - fadeStart) / (w - fadeStart).coerceAtLeast(1f)).coerceIn(0f, 1f), 1f),
                    Shader.TileMode.CLAMP
                )
            }
            val save = canvas.saveLayer(0f, 0f, w, h, null)
            super.onDraw(canvas)
            val line2Top = (l.getLineTop(1) + totalPaddingTop).toFloat().coerceIn(0f, h)
            val fadeStart = (w - moreReservePx - fadeWidthPx).coerceAtLeast(0f)
            canvas.drawRect(fadeStart, line2Top, w, h, fadePaint)
            canvas.restoreToCount(save)
        }
    }

    /**
     * Full-bleed hero artwork with a C2-smooth cos^3 bottom alpha erase mask (0.18..0.98 -> transparent)
     * pinned to the view bounds (internal parallax only) so the live [HalcyonFlowBackdropView] shines
     * through with zero Mach band, zero seam, and zero scroll hard-clip.
     */
    private class ImmersiveHeroCoverView(context: Context) : View(context) {
        private var bitmap: Bitmap? = null
        private var fadeBgColor: Int = HalcyonPalette.Default.middle
        private var parallaxOffsetPx: Float = 0f
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val erasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        private val topScrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val srcRect = Rect()
        private val dstRect = RectF()
        private var cachedH = -1

        fun setCover(bmp: Bitmap?) {
            bitmap = bmp
            invalidate()
        }

        fun setFadeBackgroundColor(color: Int) {
            if (fadeBgColor != color) {
                fadeBgColor = color
                invalidate()
            }
        }

        fun setParallaxOffset(offsetPx: Float) {
            if (parallaxOffsetPx != offsetPx) {
                parallaxOffsetPx = offsetPx
                invalidate()
            }
        }

        private fun ensureShaders(h: Int) {
            if (h <= 0 || cachedH == h) return
            cachedH = h
            val steps = 16
            val colors = IntArray(steps + 2)
            val positions = FloatArray(steps + 2)
            colors[0] = Color.BLACK
            positions[0] = 0f
            for (i in 0 until steps) {
                val u = i.toFloat() / (steps - 1).toFloat()
                val pos = 0.18f + u * 0.80f
                val c = kotlin.math.cos(u * Math.PI * 0.5).toFloat().coerceIn(0f, 1f)
                val alpha = (c * c * c).coerceIn(0f, 1f)
                val aInt = (alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
                colors[i + 1] = aInt shl 24
                positions[i + 1] = pos
            }
            colors[steps + 1] = Color.TRANSPARENT
            positions[steps + 1] = 1f

            erasePaint.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                colors,
                positions,
                Shader.TileMode.CLAMP
            )
            // Gentle top-only status bar / back-button protection; zero dark band at bottom
            topScrimPaint.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(0x36000000, 0x1A000000, 0x05000000, Color.TRANSPARENT),
                floatArrayOf(0f, 0.08f, 0.16f, 0.24f),
                Shader.TileMode.CLAMP
            )
        }

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w <= 0 || h <= 0) return
            ensureShaders(h)

            val bmp = bitmap
            if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                val save = canvas.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null)
                val bw = bmp.width.toFloat()
                val bh = bmp.height.toFloat()
                val scale = maxOf(w / bw, h / bh)
                val drawW = bw * scale
                val drawH = bh * scale
                val left = (w - drawW) * 0.5f
                val top = (h - drawH) * 0.35f + parallaxOffsetPx
                srcRect.set(0, 0, bmp.width, bmp.height)
                dstRect.set(left, top, left + drawW, top + drawH)
                canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
                canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), erasePaint)
                canvas.restoreToCount(save)
            }
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), topScrimPaint)
        }
    }
}
