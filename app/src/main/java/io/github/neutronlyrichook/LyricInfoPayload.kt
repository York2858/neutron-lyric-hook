package io.github.neutronlyrichook

import java.util.Locale

/**
 * Builds the `lyricInfo` JSON published on the player's own MediaSession metadata.
 *
 * Contract (ColorOS Live Lyrics Bridge, PLAYER_INTEGRATION.md):
 * - `lyric`: line-by-line LRC with absolute playback timestamps, required for the
 *   native ColorOS lock-screen lyric list.
 * - `rawLyric`: enhanced LRC for karaoke. Word times use absolute `<mm:ss.mmm>`
 *   tags and lines without word timing keep their plain LRC text.
 * - `translationLyric`: line-by-line LRC using each main line's absolute start time.
 * - `noLyric`: true when no timed lyric exists, so a previous track's payload is cleared.
 *
 * All timestamps are shifted by the user's per-track lyric offset, matching what the
 * in-app overlay displays. Payloads are plain JSON built by hand so they stay testable
 * on the JVM and stable for equality-based de-duplication.
 */
internal object LyricInfoPayload {
    const val PROVIDER = "io.github.neutronlyrichook"
    const val SOURCE = "neutron-lyric-hook"

    fun build(
        snapshot: PlaybackSnapshot,
        offsetMs: Int,
        generation: Int,
        mediaId: String? = null,
        includeRawLyric: Boolean = true,
        forceNoLyric: Boolean = false
    ): String {
        val lyrics = snapshot.lyrics
        val timedLines = if (forceNoLyric) {
            emptyList()
        } else {
            lyrics.lines.filter { it.timeMs >= 0L && it.text.isNotBlank() }.sortedBy { it.timeMs }
        }

        val sb = StringBuilder(2048)
        sb.append('{')
        var first = true
        fun name(key: String, value: String) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(key).append("\":\"")
            escapeJsonInto(sb, value)
            sb.append('"')
        }
        fun number(key: String, value: Int) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(key).append("\":").append(value)
        }
        fun bool(key: String, value: Boolean) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(key).append("\":").append(value)
        }

        name("songName", snapshot.title)
        name("artist", snapshot.artist)
        if (snapshot.album.isNotBlank()) name("album", snapshot.album)
        (mediaId ?: snapshot.guid.takeIf { it != 0L }?.toString())?.let { name("songId", it) }
        number("lyricType", 0)
        name("provider", PROVIDER)
        name("source", SOURCE)
        name("trackKey", trackKey(snapshot))
        number("sessionGeneration", generation)

        if (timedLines.isEmpty()) {
            bool("noLyric", true)
            sb.append('}')
            return sb.toString()
        }

        bool("noLyric", false)
        name("lyric", buildLineLrc(timedLines, offsetMs))
        if (includeRawLyric) {
            buildRawLrc(timedLines, offsetMs)?.let { name("rawLyric", it) }
        }
        buildTranslationLrc(timedLines, offsetMs)?.let { name("translationLyric", it) }
        sb.append('}')
        return sb.toString()
    }

    /**
     * Stable identity used for `trackKey` / `sessionGeneration`. The host GUID is the
     * strongest key; without it fall back to title + artist (+ duration disambiguator).
     * Late metadata refinements of the same track must not change it.
     */
    fun trackKey(snapshot: PlaybackSnapshot): String {
        if (snapshot.guid != 0L) return "g${snapshot.guid}"
        return "t|${snapshot.title}|${snapshot.artist}|${snapshot.durationMs}"
    }

    /** Line lane: `[mm:ss.mmm]text` per non-empty timed line, shifted by [offsetMs]. */
    internal fun buildLineLrc(lines: List<LyricLine>, offsetMs: Int): String {
        val sb = StringBuilder(lines.size * 24)
        for (line in lines) {
            if (line.text.isBlank()) continue
            val t = shift(line.timeMs, offsetMs)
            sb.append('[').appendTimestamp(t).append(']')
            appendSingleLineText(sb, line.text)
            sb.append('\n')
        }
        return sb.toString()
    }

    /**
     * Word lane: `[lineStart]<wordTime>word...<endTime>`. At least one row must carry
     * real word timing. Other rows retain their original line timing.
     */
    internal fun buildRawLrc(lines: List<LyricLine>, offsetMs: Int): String? {
        if (lines.none { it.words.isNotEmpty() }) return null
        val sb = StringBuilder(lines.size * 48)
        var hasWordTiming = false
        for (line in lines) {
            if (line.text.isBlank()) continue
            val lineStart = shift(line.timeMs, offsetMs)
            sb.append('[').appendTimestamp(lineStart).append(']')
            val last = lastTimedWord(line)
            if (last == null) {
                appendSingleLineText(sb, line.text)
                sb.append('\n')
                continue
            }
            hasWordTiming = true
            for (word in line.words) {
                if (word.text.isEmpty()) continue
                sb.append('<').appendTimestamp(shift(word.beginMs, offsetMs)).append('>')
                appendSingleLineText(sb, word.text)
            }
            val end = last.endMs.takeIf { it > last.beginMs } ?: line.endTimeMs
            val endTime = shift(end, offsetMs)
            if (endTime > shift(last.beginMs, offsetMs)) {
                sb.append('<').appendTimestamp(endTime).append('>')
            }
            sb.append('\n')
        }
        return if (hasWordTiming) sb.toString() else null
    }

    // Validate before emitting any tags so malformed timing falls back to a plain line.
    private fun lastTimedWord(line: LyricLine): LyricWordSpan? {
        var previous = line.timeMs
        var last: LyricWordSpan? = null
        var timed = false
        for (word in line.words) {
            if (word.text.isEmpty()) continue
            if (word.beginMs < previous) return null
            if (word.endMs > word.beginMs && word.text.isNotBlank()) timed = true
            previous = word.beginMs
            last = word
        }
        return if (timed) last else null
    }

    /** Translation lane: one entry per main line, aligned by its absolute start time. */
    internal fun buildTranslationLrc(lines: List<LyricLine>, offsetMs: Int): String? {
        val sb = StringBuilder(lines.size * 24)
        val seenTimes = HashSet<Long>(lines.size)
        var emitted = 0
        for (line in lines) {
            val translation = line.translation?.trim().orEmpty()
            if (translation.isEmpty() || translation == line.text.trim()) continue
            val t = shift(line.timeMs, offsetMs)
            if (!seenTimes.add(t)) continue
            sb.append('[').appendTimestamp(t).append(']')
            appendSingleLineText(sb, translation)
            sb.append('\n')
            emitted++
        }
        return if (emitted == 0) null else sb.toString()
    }

    private fun StringBuilder.appendTimestamp(ms: Long): StringBuilder {
        val clamped = ms.coerceAtLeast(0L)
        val minutes = clamped / 60_000L
        val seconds = (clamped % 60_000L) / 1000L
        val millis = clamped % 1000L
        if (minutes < 10L) append('0')
        append(minutes).append(':')
        if (seconds < 10L) append('0')
        append(seconds).append('.')
        if (millis < 100L) append('0')
        if (millis < 10L) append('0')
        return append(millis)
    }

    private fun shift(timeMs: Long, offsetMs: Int): Long =
        (timeMs + offsetMs.toLong()).coerceAtLeast(0L)

    private fun appendSingleLineText(sb: StringBuilder, raw: String) {
        for (ch in raw) {
            when (ch) {
                '\r', '\n', '\t' -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
    }

    private fun escapeJsonInto(sb: StringBuilder, raw: String) {
        for (ch in raw) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (ch < ' ') {
                        sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
    }
}
