package io.github.neutronlyrichook

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Collections

import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal sealed class QueueDisplayRow {
    data class TrackRow(
        val item: QueueTrackItem,
        val browseItem: LibraryBrowseItem? = null
    ) : QueueDisplayRow()

    data class GroupRow(val item: LibraryBrowseItem) : QueueDisplayRow()
}

internal class QueueAdapter(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    private val handler: Handler,
    private val coverAccent: () -> Int,
    private val draggingPosition: () -> Int
) : BaseAdapter() {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density
    private val queueCoverExecutor = ThreadPoolExecutor(
        2, 2, 0L, TimeUnit.MILLISECONDS, LinkedBlockingDeque(32),
        ThreadPoolExecutor.DiscardOldestPolicy()
    )

    fun boundRow(view: View?): QueueDisplayRow? = (view?.tag as? QueueRowHolder)?.boundRow

    private var released = false

    fun release() {
        released = true
        queueCoverExecutor.shutdownNow()
    }

    private var items: List<QueueDisplayRow> = emptyList()
    private var dragRows: MutableList<QueueDisplayRow>? = null
    private val rows: List<QueueDisplayRow> get() = dragRows ?: items
    private var contentColor: Int = Color.WHITE
    private var showDragHandle: Boolean = true
    private var favoriteArtistKeys: Set<String> = emptySet()

    fun setFavoriteArtistKeys(keys: Set<String>) {
        if (favoriteArtistKeys != keys) {
            favoriteArtistKeys = keys
            notifyDataSetChanged()
        }
    }
    private var focusedGuid: Long = 0L

    fun submit(newItems: List<QueueDisplayRow>, showDrag: Boolean = showDragHandle) {
        items = newItems
        dragRows = null
        showDragHandle = showDrag
        notifyDataSetChanged()
    }

    fun submitQueue(tracks: List<QueueTrackItem>, showDrag: Boolean) {
        // Host moves address tracks by GUID. A repeated GUID makes a drag anchor ambiguous.
        val seen = HashSet<Long>()
        val uniqueTracks = !showDrag || tracks.all { seen.add(it.guid) }
        submit(object : AbstractList<QueueDisplayRow>() {
            override val size: Int get() = tracks.size
            override fun get(index: Int): QueueDisplayRow = QueueDisplayRow.TrackRow(tracks[index])
        }, showDrag && uniqueTracks)
    }

    fun submitBrowse(browseItems: List<LibraryBrowseItem>, showDrag: Boolean) {
        val rowCache = android.util.LruCache<Int, QueueDisplayRow>(128)
        submit(object : AbstractList<QueueDisplayRow>() {
            override val size: Int get() = browseItems.size
            override fun get(index: Int): QueueDisplayRow {
                rowCache.get(index)?.let { return it }
                val item = browseItems[index]
                val built = if (item.isGroup) {
                    QueueDisplayRow.GroupRow(item)
                } else {
                    QueueDisplayRow.TrackRow(
                        QueueTrackItem(
                            guid = item.guid,
                            title = item.title,
                            artist = if (isPan115SourcePath(item.filePath)) item.subtitle else item.subtitle.ifBlank { "Unknown Artist" },
                            album = item.album,
                            filePath = item.filePath,
                            coverPath = item.coverPath,
                            mediaId = item.playMediaId,
                            durationSec = item.durationSec,
                            trackNr = item.trackNr,
                            discNr = item.discNr,
                            fileTime = item.fileTime,
                            hasSortMeta = true
                        ),
                        browseItem = item
                    )
                }
                rowCache.put(index, built)
                return built
            }
        }, showDrag)
    }

    fun currentRows(): List<QueueDisplayRow> = rows

    /** 手动跳转目标行，用与正在播放行相同的底色突出显示。 */
    fun setFocusedTrack(guid: Long) {
        if (focusedGuid == guid) return
        focusedGuid = guid
        notifyDataSetChanged()
    }

    private fun QueueDisplayRow.TrackRow.isFocusedTarget(): Boolean =
        browseItem != null && item.guid != 0L && item.guid == focusedGuid

    fun setDragHandleVisible(visible: Boolean) {
        if (showDragHandle == visible) return
        showDragHandle = visible
        notifyDataSetChanged()
    }

    private fun QueueDisplayRow.TrackRow.isCurrent(): Boolean = if (browseItem != null) {
        item.guid != 0L && item.guid == PlaybackStateStore.snapshot.guid
    } else {
        item.isCurrent
    }

    fun setContentColor(color: Int) {
        if (contentColor != color) {
            contentColor = color
            notifyDataSetChanged()
        }
    }

    fun getRow(position: Int): QueueDisplayRow? = rows.getOrNull(position)

    fun isPositionDraggable(position: Int): Boolean {
        val row = rows.getOrNull(position) as? QueueDisplayRow.TrackRow ?: return false
        return showDragHandle && !row.isCurrent()
    }

    fun swapRows(fromPos: Int, toPos: Int) {
        if (fromPos !in rows.indices || toPos !in rows.indices || fromPos == toPos) return
        val draggable = dragRows ?: items.toMutableList().also { dragRows = it }
        Collections.swap(draggable, fromPos, toPos)
        notifyDataSetChanged()
    }

    override fun getCount(): Int = rows.size
    override fun getItem(position: Int): Any = rows[position]
    override fun getItemId(position: Int): Long {
        return when (val r = rows[position]) {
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
                foregroundGravity = Gravity.CENTER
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
            val playCount = TextView(activity).apply {
                typeface = assets.sfMedium
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                maxLines = 1
            }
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
            rowView.addView(playCount, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            rowView.addView(dragHandle, LinearLayout.LayoutParams(dp(24), dp(24)))
            rowView.addView(chevron, LinearLayout.LayoutParams(dp(24), dp(24)))

            holder = QueueRowHolder(cover, groupBadge, titleTv, artistTv, playCount, dragHandle, chevron, 0L, null)
            rowView.tag = holder
        } else {
            rowView = convertView as LinearLayout
            holder = rowView.tag as QueueRowHolder
        }

        rowView.visibility = if (position == draggingPosition()) View.INVISIBLE else View.VISIBLE

        val displayRow = rows[position]
        holder.boundRow = displayRow
        holder.pendingCoverTask?.let(queueCoverExecutor::remove)
        holder.pendingCoverTask = null
        holder.coverGeneration++
        val count = (displayRow as? QueueDisplayRow.TrackRow)?.browseItem?.playCount
        holder.playCount.visibility = if (count == null) View.GONE else View.VISIBLE
        if (count != null) {
            holder.playCount.text = "$count 次"
            holder.playCount.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.65f))
        }

        when (displayRow) {
            is QueueDisplayRow.GroupRow -> {
                val gItem = displayRow.item
                holder.cover.visibility = View.GONE
                holder.groupBadge.visibility = View.VISIBLE
                val tint = HalcyonPalette.withAlpha(contentColor, 0.88f)
                val iconName = PlaylistRoot.iconName(gItem)
                    ?: BpmCatalog.scene(gItem.browsePath)?.let { "ic_bpm_${it.id}" }
                val icon = iconName?.let { assets.getTintedDrawable(it, tint) }
                holder.groupBadge.foreground = icon
                holder.groupBadge.text = if (icon == null) groupGlyph(gItem) else ""
                holder.groupBadge.setTextColor(tint)
                val isArtist = gItem.containerType == 4 ||
                    (gItem.browsePath.startsWith("TOP:1,") && !gItem.browsePath.contains(';'))
                (holder.groupBadge.background as? GradientDrawable)?.cornerRadius =
                    dpF(if (isArtist) 24f else 8f)
                if (iconName == null) {
                    val artFile = gItem.coverPath?.takeIf { it.startsWith("/") }
                        ?: gItem.iconPath?.takeIf { it.startsWith("/") }
                    val audioFile = gItem.filePath?.takeIf { it.isNotBlank() }
                    if (artFile != null || audioFile != null) {
                        holder.cover.setCornerRadiusDp(if (isArtist) 24f else 5f)
                        val thumbKey = gItem.coverTrackGuid.takeIf { it != 0L }
                            ?: gItem.browsePath.hashCode().toLong().takeIf { it != 0L }
                            ?: 1L
                        val coverSource = QueueTrackItem(
                            thumbKey, gItem.title, gItem.subtitle, "",
                            filePath = audioFile, coverPath = artFile
                        )
                        bindCover(holder, coverSource, isGroup = true)
                    }
                }
                val isPinnedFavArtist = isArtist &&
                    FavoriteArtistStore.normalizeKey(gItem.title) in favoriteArtistKeys
                if (isPinnedFavArtist) {
                    holder.playCount.visibility = View.VISIBLE
                    holder.playCount.text = "★"
                    holder.playCount.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.72f))
                }

                val folderGuid = gItem.containerGuid.takeIf { gItem.browsePath.startsWith("TOP:8,") }
                holder.title.text = Pan115Runtime.loaded()?.resolveDisplayDirName(folderGuid, gItem.title) ?: gItem.title
                holder.title.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.94f))
                if (gItem.subtitle.isNotBlank()) {
                    holder.artist.visibility = View.VISIBLE
                    holder.artist.text = gItem.subtitle
                    holder.artist.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.45f))
                } else {
                    holder.artist.visibility = View.GONE
                }
                holder.dragHandle.visibility = View.GONE
                holder.chevron.visibility = if (isArtist) View.GONE else View.VISIBLE
                if (!isArtist) {
                    holder.chevron.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.45f))
                }
                rowView.setBackgroundColor(Color.TRANSPARENT)
            }
            is QueueDisplayRow.TrackRow -> {
                val item = displayRow.item
                holder.cover.setCornerRadiusDp(5f)
                holder.cover.visibility = View.VISIBLE
                holder.groupBadge.visibility = View.GONE
                holder.title.text = item.title
                holder.artist.visibility = View.VISIBLE
                holder.artist.text = NeutronLibraryBrowser.formatTrackSubtitle(item.artist, item.album)
                val isCurrent = displayRow.isCurrent()
                val highlighted = isCurrent || displayRow.isFocusedTarget()
                holder.title.setTextColor(HalcyonPalette.withAlpha(contentColor, if (highlighted) 1f else 0.94f))
                holder.artist.setTextColor(HalcyonPalette.withAlpha(contentColor, 0.45f))
                holder.chevron.visibility = View.GONE

                val canDragThis = showDragHandle && !isCurrent
                holder.dragHandle.visibility = if (canDragThis) View.VISIBLE else View.GONE
                if (canDragThis) {
                    holder.dragHandle.setTint(contentColor, 0.32f)
                }

                rowView.setBackgroundColor(if (highlighted) 0x16FFFFFF else Color.TRANSPARENT)

                bindCover(holder, item, isGroup = false)
            }
        }
        return rowView
    }
    private fun bindCover(holder: QueueRowHolder, item: QueueTrackItem, isGroup: Boolean) {
        fun display(bitmap: Bitmap) {
            if (isGroup) {
                holder.cover.visibility = View.VISIBLE
                holder.groupBadge.visibility = View.GONE
            }
            holder.cover.setCoverBitmap(bitmap, coverAccent())
        }
        val cached = QueueCoverRepository.getCachedCoverThumbnail(item.guid)
        if (cached != null) {
            display(cached)
            return
        }
        holder.cover.setCoverBitmap(null, coverAccent())
        if (released || QueueCoverRepository.isKnownMissing(item.guid) ||
            (item.coverPath.isNullOrBlank() && item.filePath.isNullOrBlank())
        ) return

        val generation = holder.coverGeneration
        val task = Runnable {
            if (holder.coverGeneration != generation) return@Runnable
            val bitmap = QueueCoverRepository.loadCoverThumbnail(item, dp(48)) ?: return@Runnable
            handler.post {
                if (!released && holder.coverGeneration == generation) display(bitmap)
            }
        }
        holder.pendingCoverTask = task
        queueCoverExecutor.execute(task)
    }

}

private class QueueRowHolder(
    val cover: RoundedCoverView,
    val groupBadge: TextView,
    val title: TextView,
    val artist: TextView,
    val playCount: TextView,
    val dragHandle: HalcyonVectorIconView,
    val chevron: TextView,
    @Volatile var coverGeneration: Long,
    var boundRow: QueueDisplayRow?,
    var pendingCoverTask: Runnable? = null
)
