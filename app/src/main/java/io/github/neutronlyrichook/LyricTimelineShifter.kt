package io.github.neutronlyrichook

import java.util.Locale
import kotlin.math.max

/**
 * Shifts every absolute timestamp inside a lyric document by [offsetMs].
 *
 * Supported dialects:
 *  - TTML (`begin` / `end` attributes; `dur` is relative and deliberately untouched)
 *  - Standard / enhanced LRC (`[mm:ss.xxx]`, `<mm:ss.xxx>`, `[offset:]`)
 *  - YRC (`[start,dur](wordStart,wordDur,flag)`)
 *  - QRC / Lyricify (`.lys`) (`[start,dur]` + `(wordStart,wordDur)`)
 *  - KRC (`[start,dur]` + relative `<wordOffset,wordDur,flag>`)
 */
object LyricTimelineShifter {

    // ---------------------------------------------------------------- TTML

    private val TTML_TIME_ATTR = Regex(
        """(?<![-\w])(begin|end)(\s*=\s*)(["'])([^"']*)\3""",
        RegexOption.IGNORE_CASE
    )

    // ---------------------------------------------------------------- LRC

    private val LRC_BRACKET_TAG = Regex("""\[(\d{1,3}):(\d{2})(?:([.:])(\d{1,3}))?]""")
    private val LRC_ANGLE_TAG = Regex("""<(\d{1,3}):(\d{2})(?:([.:])(\d{1,3}))?>""")
    private val OFFSET_TAG = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private val OFFSET_LINE = Regex("""(?m)^[ \t]*\[offset:\s*[+-]?\d+\s*][ \t]*(?:\r?\n|$)""", RegexOption.IGNORE_CASE)

    // ------------------------------------------------------- YRC / QRC / KRC

    private val NUMERIC_LINE_HEADER = Regex("""(?m)^\[(\d+),(\d+)]""")
    private val YRC_WORD = Regex("""\((\d+),(\d+),(\d+)\)""")
    private val QRC_WORD = Regex("""\((\d+),(\d+)\)""")
    private val KRC_WORD = Regex("""<(\d+),(\d+),(\d+)>""")

    fun shift(raw: String, offsetMs: Int, extensionHint: String? = null): String {
        if (offsetMs == 0 || raw.isEmpty()) return raw
        val withoutBom = raw.removePrefix("\uFEFF")
        val bom = if (withoutBom.length != raw.length) "\uFEFF" else ""
        val hint = extensionHint.orEmpty().lowercase(Locale.US)
        val shifted = when {
            hint == "ttml" -> shiftTtml(withoutBom, offsetMs)
            hint == "yrc" -> shiftYrc(withoutBom, offsetMs)
            hint == "qrc" || hint == "lys" -> shiftQrc(withoutBom, offsetMs)
            hint == "krc" -> shiftKrc(withoutBom, offsetMs)
            looksLikeTtml(withoutBom) -> shiftTtml(withoutBom, offsetMs)
            looksLikeKrc(withoutBom) -> shiftKrc(withoutBom, offsetMs)
            looksLikeYrc(withoutBom) -> shiftYrc(withoutBom, offsetMs)
            looksLikeQrc(withoutBom) -> shiftQrc(withoutBom, offsetMs)
            else -> shiftLrc(withoutBom, offsetMs)
        }
        return bom + shifted
    }

    fun isTtml(raw: String): Boolean = looksLikeTtml(raw.removePrefix("\uFEFF"))

    fun formatLrcTimestamp(timeMs: Long): String {
        val safe = timeMs.coerceAtLeast(0L)
        val totalSeconds = safe / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        val millis = safe % 1000L
        return String.format(Locale.US, "[%02d:%02d.%03d]", minutes, seconds, millis)
    }

    fun formatTtmlClock(timeMs: Long): String = formatClock(timeMs.coerceAtLeast(0L), "00:00:00")

    private fun looksLikeTtml(text: String): Boolean {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith("<")) return false
        return trimmed.contains("<tt", ignoreCase = true) ||
            (trimmed.contains("<p", ignoreCase = true) && trimmed.contains("begin=", ignoreCase = true))
    }

    private fun looksLikeKrc(text: String): Boolean =
        NUMERIC_LINE_HEADER.containsMatchIn(text) && KRC_WORD.containsMatchIn(text)

    private fun looksLikeYrc(text: String): Boolean =
        NUMERIC_LINE_HEADER.containsMatchIn(text) && YRC_WORD.containsMatchIn(text)

    private fun looksLikeQrc(text: String): Boolean =
        NUMERIC_LINE_HEADER.containsMatchIn(text) && QRC_WORD.containsMatchIn(text)

    // ---------------------------------------------------------------- TTML

    private fun shiftTtml(raw: String, offsetMs: Int): String {
        return TTML_TIME_ATTR.replace(raw) { match ->
            val name = match.groupValues[1]
            val eq = match.groupValues[2]
            val quote = match.groupValues[3]
            val rawValue = match.groupValues[4]
            val ms = parseTtmlTimestamp(rawValue) ?: return@replace match.value
            val shifted = (ms + offsetMs).coerceAtLeast(0L)
            "$name$eq$quote${formatTtmlTimestamp(rawValue, shifted)}$quote"
        }
    }

    private fun parseTtmlTimestamp(raw: String): Long? {
        val v = raw.trim().takeIf { it.isNotEmpty() } ?: return null
        return when {
            v.endsWith("ms", ignoreCase = true) -> v.dropLast(2).trim().toDoubleOrNull()?.toLong()
            v.endsWith("s", ignoreCase = true) -> v.dropLast(1).trim().toDoubleOrNull()?.times(1000.0)?.toLong()
            v.endsWith("m", ignoreCase = true) -> v.dropLast(1).trim().toDoubleOrNull()?.times(60_000.0)?.toLong()
            v.endsWith("h", ignoreCase = true) -> v.dropLast(1).trim().toDoubleOrNull()?.times(3_600_000.0)?.toLong()
            v.contains(":") -> {
                val parts = v.split(":")
                val sec = parts.lastOrNull()?.toDoubleOrNull() ?: return null
                val min = if (parts.size >= 2) parts[parts.size - 2].toDoubleOrNull() ?: 0.0 else 0.0
                val hr = if (parts.size >= 3) parts[parts.size - 3].toDoubleOrNull() ?: 0.0 else 0.0
                ((hr * 3600.0 + min * 60.0 + sec) * 1000.0).toLong()
            }
            else -> v.toDoubleOrNull()?.times(1000.0)?.toLong()
        }
    }

    private fun formatTtmlTimestamp(original: String, shiftedMs: Long): String {
        val trimmed = original.trim()
        val lower = trimmed.lowercase(Locale.US)
        return when {
            lower.endsWith("ms") -> {
                val space = if (trimmed.endsWith(" ms", ignoreCase = true)) " " else ""
                "$shiftedMs${space}ms"
            }
            lower.endsWith("s") -> "${formatDecimal(shiftedMs / 1000.0, 3)}s"
            lower.endsWith("m") -> "${formatDecimal(shiftedMs / 60_000.0, 4)}m"
            lower.endsWith("h") -> "${formatDecimal(shiftedMs / 3_600_000.0, 6)}h"
            trimmed.contains(":") -> formatClock(shiftedMs, trimmed)
            else -> formatDecimal(shiftedMs / 1000.0, 3)
        }
    }

    private fun formatClock(shiftedMs: Long, original: String): String {
        val totalSeconds = shiftedMs / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        val millis = shiftedMs % 1000L
        return if (original.count { it == ':' } >= 2) {
            String.format(
                Locale.US,
                "%02d:%02d:%02d.%03d",
                hours,
                minutes,
                seconds,
                millis
            )
        } else {
            String.format(Locale.US, "%02d:%02d.%03d", minutes, seconds, millis)
        }
    }

    private fun formatDecimal(value: Double, maxFractionDigits: Int): String {
        var text = String.format(Locale.US, "%.${maxFractionDigits}f", value)
        if (text.contains('.')) {
            text = text.trimEnd('0').trimEnd('.')
        }
        return text
    }

    // ----------------------------------------------------------------- LRC

    private fun shiftLrc(raw: String, offsetMs: Int): String {
        // The parser subtracts an existing [offset:] value from all timestamps, so fold it in first.
        val existingOffset = OFFSET_TAG.findAll(raw).lastOrNull()
            ?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val delta = offsetMs.toLong() - existingOffset
        var out = LRC_BRACKET_TAG.replace(raw) { match -> formatLrcTag(match, delta, '[') }
        out = LRC_ANGLE_TAG.replace(out) { match -> formatLrcTag(match, delta, '<') }
        out = OFFSET_LINE.replace(out, "")
        out = OFFSET_TAG.replace(out, "")
        return out
    }

    private fun formatLrcTag(match: MatchResult, delta: Long, open: Char): String {
        val minute = match.groupValues[1].toLongOrNull() ?: return match.value
        val second = match.groupValues[2].toLongOrNull() ?: return match.value
        val separator = match.groupValues[3]
        val fraction = match.groupValues[4]
        val originalMs = minute * 60_000L + second * 1_000L + fractionToMs(fraction)
        val shifted = (originalMs + delta).coerceAtLeast(0L)
        val totalSeconds = shifted / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        val millis = shifted % 1000L
        val minuteWidth = max(2, match.groupValues[1].length)
        val out = StringBuilder()
        out.append(open)
        out.append(minutes.toString().padStart(minuteWidth, '0'))
        out.append(':')
        out.append(seconds.toString().padStart(2, '0'))
        if (fraction.isNotEmpty()) {
            out.append(separator.ifEmpty { '.' })
            when (fraction.length) {
                1 -> out.append((millis / 100L).toString().padStart(1, '0'))
                2 -> out.append((millis / 10L).toString().padStart(2, '0'))
                else -> out.append(millis.toString().padStart(3, '0'))
            }
        } else if (millis != 0L) {
            out.append('.').append(millis.toString().padStart(3, '0'))
        }
        out.append(if (open == '[') ']' else '>')
        return out.toString()
    }

    private fun fractionToMs(fraction: String): Long {
        if (fraction.isEmpty()) return 0L
        return when (fraction.length) {
            1 -> (fraction.toLongOrNull() ?: 0L) * 100L
            2 -> (fraction.toLongOrNull() ?: 0L) * 10L
            else -> fraction.substring(0, 3).toLongOrNull() ?: 0L
        }
    }

    // ------------------------------------------------------ YRC / QRC / KRC

    private fun shiftYrc(raw: String, offsetMs: Int): String {
        var out = shiftNumericLineHeaders(raw, offsetMs)
        out = YRC_WORD.replace(out) { match ->
            val start = match.groupValues[1].toLongOrNull() ?: return@replace match.value
            val duration = match.groupValues[2]
            val flag = match.groupValues[3]
            "(${(start + offsetMs).coerceAtLeast(0L)},$duration,$flag)"
        }
        return out
    }

    private fun shiftQrc(raw: String, offsetMs: Int): String {
        var out = shiftNumericLineHeaders(raw, offsetMs)
        out = QRC_WORD.replace(out) { match ->
            val start = match.groupValues[1].toLongOrNull() ?: return@replace match.value
            val duration = match.groupValues[2]
            "(${(start + offsetMs).coerceAtLeast(0L)},$duration)"
        }
        return out
    }

    private fun shiftKrc(raw: String, offsetMs: Int): String {
        // KRC word offsets are relative to the line start, only the line header is absolute.
        return shiftNumericLineHeaders(raw, offsetMs)
    }

    private fun shiftNumericLineHeaders(raw: String, offsetMs: Int): String {
        return NUMERIC_LINE_HEADER.replace(raw) { match ->
            val start = match.groupValues[1].toLongOrNull() ?: return@replace match.value
            val duration = match.groupValues[2]
            "[${(start + offsetMs).coerceAtLeast(0L)},$duration]"
        }
    }
}
