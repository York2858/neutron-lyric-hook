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
    val isLossless: Boolean = false,
    val hasAiTranslation: Boolean = false,
    /** Sidecar lyric file that produced these lines (null for embedded / DB / provider lyrics). */
    val sourcePath: String? = null,
    /** Audio file that owns these lyrics (used for embedded-tag writes). */
    val audioPath: String? = null
) {
    val hasWordTiming: Boolean
        get() = lines.any { it.hasExplicitWordTiming || it.words.size > 1 || (it.words.size == 1 && it.words[0].endMs > it.words[0].beginMs) }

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
    ARTISTS("艺术家"),
    GENRES("流派"),
    ALBUMS("专辑")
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
    val isHistory: Boolean = false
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
    val isCurrent: Boolean = false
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
    val scrollTop: Int = 0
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

    fun estimatedPositionMs(nowRealtimeMs: Long): Long {
        if (!isPlaying || positionUpdatedRealtimeMs <= 0L) return positionMs.coerceAtLeast(0L)
        val elapsed = (nowRealtimeMs - positionUpdatedRealtimeMs).coerceAtLeast(0L)
        val raw = positionMs + elapsed
        return if (durationMs > 0L) raw.coerceAtMost(durationMs) else raw
    }
}
