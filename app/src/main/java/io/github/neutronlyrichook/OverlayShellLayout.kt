package io.github.neutronlyrichook

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min

internal enum class NowPlayingPage { COVER, LYRICS, SEARCH, COMMENTS, QUEUE }

internal class OverlayShellLayout(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    private val actions: Actions
) {
    interface Actions {
        val snapshot: PlaybackSnapshot
        val settings: LyricDisplaySettings
        val currentPage: NowPlayingPage
        val compactCoverPx: Int
        val controlsBodyHeightPx: Int
        fun onPortraitControlsHeightChanged(height: Int)
        fun onPortraitLayout(height: Int)
        fun openPage(page: NowPlayingPage)
        fun openMenu()
        fun openAlbumDetail(album: String, artist: String)
        fun openArtistDetail(artist: String)
        fun revealPortraitChrome()
        fun openSystemMediaOutput()
        fun closeNeutronLyricsAndDismiss()
        fun toggleQualitySource()
        fun resetLyricOffset()
        fun wireSeekBar(bar: HalcyonGlowSeekBar, current: TextView, total: TextView, isPortrait: Boolean)
        fun makeCornerTranslateButton(): HalcyonVectorIconView
        fun makeCornerVocalButton(): HalcyonVectorIconView
    }

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    fun buildPortraitShell(): OverlayShellViews {
        val compactInitPx = actions.compactCoverPx.takeIf { it > 0 } ?: dp(60)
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
        // Corner actions row above seekbar (`translations_button` start 32dp, `vocal_ctrl` end 32dp)
        val cornerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, 0, 0, dp(8))
        }
        val btnCornerTrans = actions.makeCornerTranslateButton().apply {
            setPadding(dp(32), dp(10), dp(10), 0)
        }
        val cornerSpacer = View(activity)
        val btnCornerVocal = actions.makeCornerVocalButton().apply {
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
                actions.onPortraitControlsHeightChanged(bh)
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
            actions.revealPortraitChrome()
            PlaybackStateStore.skipPrevious()
        }.apply {
            setPadding(dp(11), dp(11), dp(11), dp(11))
        }
        val btnPlayPause = makeIconButton("ic_nowplaying_play", 44f, 44f) {
            actions.revealPortraitChrome()
            PlaybackStateStore.togglePlayPause()
        }.apply {
            setPadding(dp(11), dp(11), dp(11), dp(11))
        }
        val btnNext = makeIconButton("ic_nowplaying_fforward", 46f, 39f) {
            actions.revealPortraitChrome()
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
            if (actions.currentPage == NowPlayingPage.LYRICS) {
                actions.openPage(NowPlayingPage.COVER)
            } else {
                actions.openPage(NowPlayingPage.LYRICS)
            }
        }.apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val btnFooterComments = makeIconButton("ic_nowplaying_comment", 28f, 28f) {
            if (actions.currentPage == NowPlayingPage.COMMENTS) {
                actions.openPage(NowPlayingPage.COVER)
            } else {
                actions.openPage(NowPlayingPage.COMMENTS)
            }
        }.apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val btnFooterQueue = makeIconButton("ic_nowplaying_queue", 28f, 28f) {
            if (actions.currentPage == NowPlayingPage.QUEUE) {
                actions.openPage(NowPlayingPage.COVER)
            } else {
                actions.openPage(NowPlayingPage.QUEUE)
            }
        }.apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        footerRow.addView(btnFooterLyrics, LinearLayout.LayoutParams(dp(60), dp(60)).apply { marginEnd = dp(43) })
        footerRow.addView(btnFooterComments, LinearLayout.LayoutParams(dp(60), dp(60)))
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
                titleSp = actions.settings.titleSizeSp,
                albumSp = actions.settings.albumSizeSp,
                artistSp = actions.settings.artistSizeSp,
                titleTf = assets.getSystemTypefaceForWeight(800),
                secondaryTf = assets.getSystemTypefaceForWeight(700)
            )
            setOnLineClickListeners(
                onTitle = { LyricoLauncher.openSongTags(activity, actions.snapshot) },
                onAlbum = {
                    if (actions.snapshot.album.isNotBlank()) {
                        actions.openAlbumDetail(actions.snapshot.album, actions.snapshot.artist)
                    }
                },
                onArtist = {
                    if (actions.snapshot.artist.isNotBlank()) {
                        actions.openArtistDetail(actions.snapshot.artist)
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
            wireCoverClicks(this)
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
                        ?: actions.controlsBodyHeightPx.takeIf { it > 0 }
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

                    val compactPx = actions.compactCoverPx.takeIf { it > 0 } ?: dp(60)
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
                actions.onPortraitLayout(controlsBody.height)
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

        actions.wireSeekBar(seekBar, curTv, totTv, isPortrait = true)

        return OverlayShellViews(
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
            footerCommentsBtn = btnFooterComments,
            footerQueueBtn = btnFooterQueue
        )
    }

    /**
     * Exact Halcyon Landscape Wide Lyrics Layout (`AppleMusicWideLyricsSplit` in `PlayerCoverPage.kt`):
     * Left 40%: Cover + Title/Artist/Actions + GlowSeekBar + Times/QualityChip + Transport + Footer Actions
     * Right 60%: Edge-feathered Apple Music focus lyrics + floating bottom-right corner actions.
     */
    fun buildLandscapeShell(): OverlayShellViews {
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
            wireCoverClicks(this)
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
                titleSp = actions.settings.titleSizeSp,
                albumSp = actions.settings.albumSizeSp,
                artistSp = actions.settings.artistSizeSp,
                titleTf = assets.getSystemTypefaceForWeight(800),
                secondaryTf = assets.getSystemTypefaceForWeight(700)
            )
            setOnLineClickListeners(
                onTitle = { LyricoLauncher.openSongTags(activity, actions.snapshot) },
                onAlbum = {
                    if (actions.snapshot.album.isNotBlank()) {
                        actions.openAlbumDetail(actions.snapshot.album, actions.snapshot.artist)
                    }
                },
                onArtist = {
                    if (actions.snapshot.artist.isNotBlank()) {
                        actions.openArtistDetail(actions.snapshot.artist)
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
            if (actions.currentPage == NowPlayingPage.LYRICS) {
                actions.openPage(NowPlayingPage.COVER)
            } else {
                actions.openPage(NowPlayingPage.LYRICS)
            }
        }
        val btnFooterComments = makeIconButton("ic_nowplaying_comment", 28f, 28f) {
            if (actions.currentPage == NowPlayingPage.COMMENTS) {
                actions.openPage(NowPlayingPage.COVER)
            } else {
                actions.openPage(NowPlayingPage.COMMENTS)
            }
        }
        val btnFooterQueue = makeIconButton("ic_nowplaying_queue", 28f, 28f) {
            if (actions.currentPage == NowPlayingPage.QUEUE) {
                actions.openPage(NowPlayingPage.COVER)
            } else {
                actions.openPage(NowPlayingPage.QUEUE)
            }
        }
        footerRow.addView(btnFooterLyrics, LinearLayout.LayoutParams(0, dp(58), 1f))
        footerRow.addView(btnFooterComments, LinearLayout.LayoutParams(0, dp(58), 1f))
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
        val btnCornerTrans = actions.makeCornerTranslateButton()
        val btnCornerVocal = actions.makeCornerVocalButton()
        cornerFloat.addView(btnCornerTrans, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(10) })
        cornerFloat.addView(btnCornerVocal, LinearLayout.LayoutParams(dp(44), dp(44)))

        rightBox.addView(
            cornerFloat,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
        )

        row.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.40f))
        row.addView(rightBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.60f))

        actions.wireSeekBar(seekBar, curTv, totTv, isPortrait = false)

        return OverlayShellViews(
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
            footerCommentsBtn = btnFooterComments,
            footerQueueBtn = btnFooterQueue
        )
    }

    private fun wireCoverClicks(view: RoundedCoverView) {
        view.setOnClickListener {
            if (actions.currentPage != NowPlayingPage.COVER) {
                actions.openPage(NowPlayingPage.COVER)
            }
        }
        view.setOnLongClickListener {
            actions.closeNeutronLyricsAndDismiss()
            true
        }
    }

    private fun makeHeaderFavoriteButton(): HalcyonVectorIconView {
        val initial = if (actions.snapshot.isFavorited) "ic_nowplaying_favorited" else "ic_nowplaying_favorite"
        return HalcyonVectorIconView(activity, assets, initial, 28f, 28f).apply {
            setOnClickListener {
                PlaybackStateStore.toggleFavoriteRating()
            }
        }
    }

    private fun makeHeaderMoreButton(): HalcyonVectorIconView {
        return HalcyonVectorIconView(activity, assets, "ic_nowplaying_more", 28f, 28f).apply {
            setOnClickListener {
                actions.openMenu()
            }
        }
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
                actions.toggleQualitySource()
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
                actions.resetLyricOffset()
            }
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
}

internal class OverlayShellViews(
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
    val footerCommentsBtn: HalcyonVectorIconView,
    val footerQueueBtn: HalcyonVectorIconView
)

