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
    val words: List<LyricWordSpan> = emptyList()
)

data class ParsedLyrics(
    val lines: List<LyricLine>,
    val synced: Boolean,
    val source: String,
    val qualityLabel: String = "",
    val isLossless: Boolean = false
) {
    val hasWordTiming: Boolean
        get() = lines.any { it.words.isNotEmpty() }

    companion object {
        val EMPTY = ParsedLyrics(emptyList(), synced = false, source = "无歌词")
    }
}

enum class RepeatMode {
    OFF,
    ALL,
    ONE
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
