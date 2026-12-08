package io.github.neutronlyrichook

import java.util.Locale

/**
 * Merges AI-generated line translations into a lyric document while keeping the original
 * formatting. LRC gets additional same-timestamp lines (the dialect this resolver already
 * merges into `LyricLine.translation`); TTML gets a `songPart="Translation"` paragraph per
 * translated line, which `LyricResolver.parseTtml` merges by timestamp.
 *
 * Word-level-only containers (YRC / QRC / KRC / LYS) have no portable translation slot, so
 * they are left untouched here.
 */
object LyricTranslationWriter {
    private val BODY_CLOSE = Regex("""</(?:\w+:)?body\s*>""", RegexOption.IGNORE_CASE)
    private val NEWLINE = Regex("""[\r\n]+""")
    private val OFFSET_TAG = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)

    fun apply(raw: String, lyrics: ParsedLyrics, extensionHint: String? = null): String {
        if (raw.isBlank() || !lyrics.hasAiTranslation) return raw
        val translated = lyrics.lines.filter {
            it.timeMs >= 0L && !it.translation.isNullOrBlank() && it.text.isNotBlank()
        }
        if (translated.isEmpty()) return raw

        val hint = extensionHint.orEmpty().lowercase(Locale.US)
        return when {
            hint == "ttml" || LyricTimelineShifter.isTtml(raw) -> applyTtml(raw, translated)
            hint == "yrc" || hint == "qrc" || hint == "krc" || hint == "lys" -> raw
            else -> applyLrc(raw, translated)
        }
    }

    private fun applyLrc(raw: String, lines: List<LyricLine>): String {
        val newline = if (raw.contains("\r\n")) "\r\n" else "\n"
        // LyricLine.timeMs is already offset-adjusted by the parser; translate it back to the raw tag time.
        val existingOffset = OFFSET_TAG.findAll(raw).lastOrNull()
            ?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val out = StringBuilder(raw)
        if (!out.endsWith("\n")) out.append(newline)
        for (line in lines) {
            val translation = line.translation?.replace(NEWLINE, " ")?.trim().orEmpty()
            if (translation.isEmpty() || translation == line.text.trim()) continue
            val rawTime = (line.timeMs + existingOffset).coerceAtLeast(0L)
            // U+200B is invisible in normal lyric viewers but lets our parser mark this as an
            // explicit translation line instead of guessing it as a pronunciation line.
            val candidate = LyricTimelineShifter.formatLrcTimestamp(rawTime) + "\u200B" + translation
            if (raw.contains(candidate)) continue
            out.append(candidate).append(newline)
        }
        return out.toString()
    }

    private fun applyTtml(raw: String, lines: List<LyricLine>): String {
        val bodyClose = BODY_CLOSE.findAll(raw).lastOrNull() ?: return raw
        val newline = if (raw.contains("\r\n")) "\r\n" else "\n"
        val block = StringBuilder("<div>").append(newline)
        var appended = false
        for (line in lines) {
            val translation = escapeXml(line.translation?.replace(NEWLINE, " ")?.trim().orEmpty())
            if (translation.isEmpty()) continue
            if (raw.contains(">$translation<")) continue
            val start = LyricTimelineShifter.formatTtmlClock(line.timeMs)
            val endMs = if (line.endTimeMs > line.timeMs) line.endTimeMs else line.timeMs + 3000L
            val end = LyricTimelineShifter.formatTtmlClock(endMs)
            block.append("""<p begin="$start" end="$end" songPart="Translation">""")
                .append(translation)
                .append("</p>").append(newline)
            appended = true
        }
        block.append("</div>").append(newline)
        if (!appended) return raw
        return raw.substring(0, bodyClose.range.first) + block + raw.substring(bodyClose.range.first)
    }

    private fun escapeXml(text: String): String {
        val out = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '"' -> out.append("&quot;")
                '\'' -> out.append("&apos;")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }
}
