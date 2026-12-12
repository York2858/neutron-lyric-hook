package io.github.neutronlyrichook

/** Owned by one adapter. Word animation still receives the exact position on every tick. */
internal class LyricTimeline(private val lines: List<LyricLine>, synced: Boolean) {
    val endTimes = computeLineEndTimes(lines)
    private val gaps = if (synced) computeLyricInterludes(lines, endTimes) else emptyList()

    data class Highlight(
        val primary: Int,
        val active: Set<Int>,
        val interlude: LyricInterlude?,
        val focus: Int
    )

    private var cached = Highlight(-1, emptySet(), null, -1)
    private var validFrom = 0L
    private var validUntil = 0L

    fun highlightAt(posMs: Long): Highlight {
        if (posMs >= validFrom && posMs < validUntil) return cached

        // Only a start or end can change the result. Bound both sides for backward seeks.
        // An intro starts at zero. All other gap boundaries are already line boundaries.
        validFrom = if (posMs >= 0L) 0L else Long.MIN_VALUE
        validUntil = if (posMs >= 0L) Long.MAX_VALUE else 0L
        val gap = gaps.firstOrNull { it.isActiveAt(posMs) }
        if (gap != null) {
            validFrom = gap.startMs
            validUntil = gap.endMs
            return Highlight(-1, emptySet(), gap, gap.nextLineIndex).also { cached = it }
        }

        val active = LinkedHashSet<Int>(4)
        var primary = -1
        var fallback = -1
        val timed = lines.isNotEmpty() && lines.first().timeMs >= 0L
        for (i in lines.indices) {
            val line = lines[i]
            val start = line.timeMs
            if (start > posMs) {
                validUntil = minOf(validUntil, start)
                continue
            }
            validFrom = maxOf(validFrom, start)
            val end = endTimes[i]
            val visible = timed && (line.text.isNotBlank() || !line.backgroundText.isNullOrBlank() ||
                !line.translation.isNullOrBlank() || !line.pronunciation.isNullOrBlank())
            if (visible) fallback = i
            if (end <= posMs) {
                validFrom = maxOf(validFrom, end)
                continue
            }
            validUntil = minOf(validUntil, end)
            if (visible) primary = i
            if (line.isTtml || line.isDuetLine || line.words.isNotEmpty() ||
                (i > 0 && lines[i - 1].timeMs == start) ||
                (i < lines.lastIndex && lines[i + 1].timeMs == start)
            ) active.add(i)
        }
        if (primary < 0) primary = fallback
        if (primary >= 0) active.add(primary)
        var focus = primary
        while (focus > 0 && lines[focus - 1].timeMs == lines[primary].timeMs) focus--
        cached = Highlight(primary, active, null, focus)
        return cached
    }
}
