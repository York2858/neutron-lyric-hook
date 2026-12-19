package io.github.neutronlyrichook

import android.graphics.Bitmap

data class LyricWordSpan(
    val beginMs: Long,
    val endMs: Long,
    val text: String
)

data class LyricLine(
    val timeMs: Long,
    val text: String,
    val translation: String? = null,
    val endTimeMs: Long = -1L,
    val words: List<LyricWordSpan> = emptyList(),
    val pronunciation: String? = null,
    val pronunciationWords: List<LyricWordSpan> = emptyList(),
    val backgroundText: String? = null,
    val backgroundWords: List<LyricWordSpan> = emptyList(),
    val backgroundTranslation: String? = null,
    val backgroundStartMs: Long = -1L,
    val backgroundEndMs: Long = -1L,
    val isTtml: Boolean = false,
    val hasExplicitWordTiming: Boolean = words.size > 1,
    val agent: String? = null
) {
    val isDuetLine: Boolean
        get() = agent.equals("v1", ignoreCase = true) || agent.equals("v2", ignoreCase = true)
}

data class ParsedLyrics(
    val lines: List<LyricLine>,
    val synced: Boolean,
    val source: String,
    val qualityLabel: String = "",
    val qualityDetail: String = "",
    val isLossless: Boolean = false,
    val hasAiTranslation: Boolean = false,
    /** Sidecar lyric file that produced these lines (null for embedded / DB / provider lyrics). */
    val sourcePath: String? = null,
    /** Audio file that owns these lyrics (used for embedded-tag writes). */
    val audioPath: String? = null
) {
    val hasWordTiming: Boolean
        get() = lines.any {
            it.hasExplicitWordTiming ||
                it.words.size > 1 ||
                it.pronunciationWords.size > 1 ||
                (it.words.size == 1 && it.words[0].endMs > it.words[0].beginMs) ||
                (it.pronunciationWords.size == 1 && it.pronunciationWords[0].endMs > it.pronunciationWords[0].beginMs)
        }

    val hasDuet: Boolean
        get() = lines.any { it.agent.equals("v2", ignoreCase = true) }

    val hasPronunciation: Boolean
        get() = lines.any { !it.pronunciation.isNullOrBlank() }

    val hasTranslation: Boolean
        get() = lines.any { !it.translation.isNullOrBlank() || !it.backgroundTranslation.isNullOrBlank() }

    companion object {
        val EMPTY = ParsedLyrics(emptyList(), synced = false, source = "无歌词")
    }
}

enum class RepeatMode {
    OFF,
    ALL,
    ONE
}

enum class QueueTab(val label: String) {
    UP_NEXT("继续播放"),
    HISTORY("历史记录"),
    PLAYLISTS("歌单"),
    RATINGS("评分"),
    MOST_PLAYED("榜单"),
    ARTISTS("艺术家"),
    GENRES("流派"),
    BPM("BPM"),
    ALBUMS("专辑")
}

enum class BrowseSortMode(
    val label: String,
    val groupLabel: String? = null,
    val trackOnly: Boolean = false
) {
    NEUTRON_DEFAULT("默认（中子排序）", "默认（中子排序）", false),
    BPM_ASC("BPM 从低到高", null, true),
    BPM_DESC("BPM 从高到低", null, true),
    TITLE_ASC("标题 A → Z", "名称 A → Z", false),
    TITLE_DESC("标题 Z → A", "名称 Z → A", false),
    ARTIST_ASC("艺术家 A → Z", null, true),
    ALBUM_ASC("专辑 A → Z", null, true),
    DATE_DESC("最近添加", null, true),
    DATE_ASC("最早添加", null, true),
    JOINED_DESC("加入歌单时间（新 → 旧）", null, true),
    JOINED_ASC("加入歌单时间（旧 → 新）", null, true),
    TRACK_ASC("曲目编号", null, true),
    DURATION_ASC("时长（短 → 长）", null, true),
    DURATION_DESC("时长（长 → 短）", null, true),
    CHART_ASC("榜单顺序（TXT）", null, true),
    CHART_DESC("榜单倒序（TXT）", null, true),
    NEUTRON_REVERSE("默认倒序", "默认倒序", false);

    /** Sort that needs a user-imported ranking TXT file. */
    val isChart: Boolean
        get() = this == CHART_ASC || this == CHART_DESC

    fun availableIn(tab: QueueTab): Boolean = when (this) {
        BPM_ASC, BPM_DESC -> tab == QueueTab.BPM
        JOINED_ASC, JOINED_DESC -> tab == QueueTab.PLAYLISTS || tab == QueueTab.RATINGS
        else -> true
    }

    fun labelFor(tab: QueueTab, hasTracks: Boolean): String =
        if (tab == QueueTab.RATINGS && (this == JOINED_ASC || this == JOINED_DESC))
            label.replace("加入歌单时间", "评分时间")
        else labelFor(hasTracks)

    fun labelFor(hasTracks: Boolean): String = if (!hasTracks && groupLabel != null) groupLabel else label
}

data class QueueTrackItem(
    val guid: Long,
    val title: String,
    val artist: String,
    val album: String,
    val filePath: String? = null,
    val coverPath: String? = null,
    val mediaId: String? = null,
    val isCurrent: Boolean = false,
    val isHistory: Boolean = false,
    val durationSec: Long = 0L,
    val trackNr: Int = 0,
    val discNr: Int = 0,
    val fileTime: Long = 0L,
    val hasSortMeta: Boolean = false
)

data class LibraryBrowseItem(
    val isGroup: Boolean,
    val title: String,
    val subtitle: String = "",
    val browsePath: String = "",
    val playMediaId: String = "",
    val guid: Long = 0L,
    val containerType: Int = 0,
    val containerGuid: Long = 0L,
    val iconPath: String? = null,
    val filePath: String? = null,
    val coverPath: String? = null,
    val coverTrackGuid: Long = 0L,
    val isCurrent: Boolean = false,
    val album: String = "",
    val durationSec: Long = 0L,
    val trackNr: Int = 0,
    val discNr: Int = 0,
    val fileTime: Long = 0L,
    val playCount: Long? = null,
    val bpm: Int = 0
)

data class LiveActiveQueue(
    val pGuid: Long,
    val pType: Int,
    val isShuffled: Boolean,
    val currentGuid: Long,
    val currentIndex: Int,
    val guids: List<Long>
)

data class BrowseLevel(
    val title: String,
    val path: String?,
    val items: List<LibraryBrowseItem> = emptyList(),
    val scrollIndex: Int = 0,
    val scrollTop: Int = 0,
    val hasTracks: Boolean = false,
    val allTracks: Boolean = false,
    val isLoading: Boolean = false,
    val libraryRevision: Long = 0L,
    val containerType: Int = 0,
    val containerGuid: Long = 0L
)

data class PlaybackSnapshot(
    val guid: Long = 0L,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isPlaying: Boolean = false,
    val rating: Int = 0,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val positionUpdatedRealtimeMs: Long = 0L,
    val albumArt: Bitmap? = null,
    val lyrics: ParsedLyrics = ParsedLyrics.EMPTY
) {
    val isFavorited: Boolean
        get() = rating >= 5

    internal fun hasSamePresentationAs(other: PlaybackSnapshot): Boolean =
        guid == other.guid && title == other.title && artist == other.artist && album == other.album &&
            isPlaying == other.isPlaying && rating == other.rating && durationMs == other.durationMs &&
            shuffleEnabled == other.shuffleEnabled && repeatMode == other.repeatMode &&
            albumArt === other.albumArt && lyrics === other.lyrics

    fun estimatedPositionMs(nowRealtimeMs: Long): Long {
        if (!isPlaying || positionUpdatedRealtimeMs <= 0L) return positionMs.coerceAtLeast(0L)
        val elapsed = (nowRealtimeMs - positionUpdatedRealtimeMs).coerceAtLeast(0L)
        val raw = positionMs + elapsed
        return if (durationMs > 0L) raw.coerceAtMost(durationMs) else raw
    }
}
