package io.github.neutronlyrichook

import java.text.CollationKey
import java.text.Collator
import java.util.IdentityHashMap
import java.util.Locale

/** Owned by the browse worker. Searches reuse the complete order used for playback. */
internal class BrowseIndex(
    val items: List<LibraryBrowseItem>,
    private val pinnedCount: Int = 0,
    loadJoinOrder: () -> Map<Long, Long> = { emptyMap() }
) {
    private val sortable = if (pinnedCount > 0) BrowseIndex(items.drop(pinnedCount), 0, loadJoinOrder) else null
    private val joinOrder by lazy(LazyThreadSafetyMode.NONE, loadJoinOrder)

    private val searchEntries by lazy(LazyThreadSafetyMode.NONE) {
        IdentityHashMap<LibraryBrowseItem, SearchEntry>(items.size).apply {
            for (item in items) {
                val title = item.title.trim().lowercase(Locale.ROOT)
                val subtitle = item.subtitle.trim().lowercase(Locale.ROOT)
                val album = item.album.trim().lowercase(Locale.ROOT)
                val fileName = item.filePath?.substringAfterLast('/')?.substringAfterLast('\\')
                    .orEmpty().trim().lowercase(Locale.ROOT)
                val combined = buildString(title.length + subtitle.length + album.length + fileName.length + 3) {
                    append(title).append('\n')
                    append(subtitle).append('\n')
                    append(album).append('\n')
                    append(fileName)
                }
                put(item, SearchEntry(title, subtitle, album, fileName, combined))
            }
        }
    }

    private val collator by lazy(LazyThreadSafetyMode.NONE) {
        Collator.getInstance(Locale.CHINA).apply { strength = Collator.PRIMARY }
    }
    private val textKeys = HashMap<String, TextKey>(items.size.coerceAtMost(16384))
    private val recentOrders = object : LinkedHashMap<Sort, List<LibraryBrowseItem>>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Sort, List<LibraryBrowseItem>>?): Boolean =
            size > 3
    }

    data class Sort(
        val mode: BrowseSortMode,
        val chart: ChartSortData? = null,
        val fallback: BrowseSortMode = BrowseSortMode.NEUTRON_DEFAULT,
        val chartByArtist: Boolean = false
    )

    fun ordered(sort: Sort): List<LibraryBrowseItem> = recentOrders.getOrPut(sort) { sortItems(sort) }

    fun filter(ordered: List<LibraryBrowseItem>, query: String): List<LibraryBrowseItem> {
        if (query.isBlank()) return ordered
        val tokens = tokenizeWhitespace(query.lowercase(Locale.ROOT))
        if (tokens.isEmpty()) return ordered
        val phrase = if (tokens.size == 1) tokens[0] else tokens.joinToString(" ")
        val indexed = searchEntries
        val matched = ArrayList<RankedMatch>(ordered.size.coerceAtMost(256))
        var alreadySorted = true
        var prevRank = Long.MIN_VALUE
        if (tokens.size == 1) {
            val single = tokens[0]
            for (item in ordered) {
                val entry = indexed.getValue(item)
                if (entry.combined.contains(single)) {
                    val rank = scoreMatch(entry, phrase, tokens)
                    if (rank < prevRank) alreadySorted = false
                    prevRank = rank
                    matched.add(RankedMatch(item, rank))
                }
            }
        } else {
            for (item in ordered) {
                val entry = indexed.getValue(item)
                val text = entry.combined
                var allMatch = true
                for (i in tokens.indices) {
                    if (!text.contains(tokens[i])) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) {
                    val rank = scoreMatch(entry, phrase, tokens)
                    if (rank < prevRank) alreadySorted = false
                    prevRank = rank
                    matched.add(RankedMatch(item, rank))
                }
            }
        }
        if (matched.size > 1 && !alreadySorted) {
            matched.sortWith { a, b -> a.rank.compareTo(b.rank) }
        }
        val out = ArrayList<LibraryBrowseItem>(matched.size)
        for (i in matched.indices) out.add(matched[i].item)
        return out
    }

    private fun scoreMatch(entry: SearchEntry, phrase: String, tokens: List<String>): Long {
        val title = entry.title
        if (title == phrase) return packRank(0)
        if (title.startsWith(phrase)) return packRank(1, title.length)
        val titlePhrasePos = title.indexOf(phrase)
        if (titlePhrasePos >= 0) return packRank(2, title.length, titlePhrasePos)

        if (tokens.size > 1) {
            if (containsAllTokens(title, tokens)) return packRank(3, title.length)
            var titleTokenTier = Int.MAX_VALUE
            var allInMeta = true
            for (i in tokens.indices) {
                val token = tokens[i]
                if (title == token) {
                    if (4 < titleTokenTier) titleTokenTier = 4
                } else if (title.startsWith(token)) {
                    if (5 < titleTokenTier) titleTokenTier = 5
                } else if (title.contains(token)) {
                    if (6 < titleTokenTier) titleTokenTier = 6
                } else if (!entry.subtitle.contains(token) && !entry.album.contains(token)) {
                    allInMeta = false
                }
            }
            if (titleTokenTier != Int.MAX_VALUE && allInMeta) {
                return packRank(titleTokenTier, title.length)
            }
        }

        val subtitle = entry.subtitle
        if (subtitle == phrase) return packRank(7)
        if (subtitle.startsWith(phrase)) return packRank(8, subtitle.length)
        val subtitlePos = subtitle.indexOf(phrase)
        if (subtitlePos >= 0) return packRank(9, subtitle.length, subtitlePos)

        val album = entry.album
        if (album == phrase) return packRank(10)
        if (album.startsWith(phrase)) return packRank(11, album.length)
        val albumPos = album.indexOf(phrase)
        if (albumPos >= 0) return packRank(12, album.length, albumPos)

        if (tokens.size > 1) {
            var allInSubOrAlbum = true
            var anyInTitle = false
            for (i in tokens.indices) {
                val token = tokens[i]
                if (title.contains(token)) anyInTitle = true
                if (!subtitle.contains(token) && !album.contains(token)) {
                    allInSubOrAlbum = false
                }
            }
            if (allInSubOrAlbum) return packRank(13, subtitle.length + album.length)
            if (anyInTitle) return packRank(14, title.length)
        }

        val fileName = entry.fileName
        if (fileName.startsWith(phrase)) return packRank(15, fileName.length)
        val filePos = fileName.indexOf(phrase)
        if (filePos >= 0) return packRank(16, fileName.length, filePos)
        return packRank(17, fileName.length)
    }

    private fun containsAllTokens(text: String, tokens: List<String>): Boolean {
        for (i in tokens.indices) {
            if (!text.contains(tokens[i])) return false
        }
        return true
    }

    private fun packRank(tier: Int, length: Int = 0, pos: Int = 0): Long =
        (tier.toLong() shl 40) or
            (length.coerceIn(0, 0xFFFFF).toLong() shl 20) or
            pos.coerceIn(0, 0xFFFFF).toLong()

    private fun tokenizeWhitespace(lower: String): List<String> {
        val len = lower.length
        val tokens = ArrayList<String>(4)
        var i = 0
        while (i < len) {
            while (i < len && lower[i].isWhitespace()) i++
            val start = i
            while (i < len && !lower[i].isWhitespace()) i++
            if (i > start) tokens.add(lower.substring(start, i))
        }
        return tokens
    }

    private fun sortItems(sort: Sort): List<LibraryBrowseItem> {
        if (items.size < 2) return items
        if (sortable != null) return items.take(pinnedCount) + sortable.ordered(sort)
        return when (sort.mode) {
            BrowseSortMode.NEUTRON_DEFAULT -> items
            BrowseSortMode.NEUTRON_REVERSE -> items.asReversed()
            BrowseSortMode.JOINED_ASC, BrowseSortMode.JOINED_DESC -> {
                val order = joinOrder
                val newest = sort.mode == BrowseSortMode.JOINED_DESC
                // Stable ties preserve Neutron's order for batches and missing records.
                items.sortedWith(compareBy<LibraryBrowseItem> { !it.isGroup }.thenBy { item ->
                    val key = if (item.isGroup) null else order[item.guid]
                    if (key == null || key <= 0L) Long.MAX_VALUE else if (newest) -key else key
                })
            }
            BrowseSortMode.CHART_ASC, BrowseSortMode.CHART_DESC -> {
                val fallback = sort.fallback.takeUnless { it.isChart } ?: BrowseSortMode.NEUTRON_DEFAULT
                val fallbackOrder = ordered(Sort(fallback))
                val chart = sort.chart
                if (chart == null || chart.isEmpty) fallbackOrder else sortBrowseItemsByChart(
                    items, chart, sort.mode == BrowseSortMode.CHART_DESC, fallbackOrder, sort.chartByArtist
                )
            }
            else -> sortByMetadata(sort.mode)
        }
    }

    private fun sortByMetadata(mode: BrowseSortMode): List<LibraryBrowseItem> {
        fun key(raw: String): TextKey = textKeys.getOrPut(raw) {
            val trimmed = raw.trim()
            TextKey(trimmed, trimmed.takeIf(String::isNotEmpty)?.let(collator::getCollationKey))
        }
        // Keep direct key access for text comparisons. Numeric sorts only need titles for ties.
        val textSort = mode == BrowseSortMode.TITLE_ASC || mode == BrowseSortMode.TITLE_DESC ||
            mode == BrowseSortMode.ARTIST_ASC || mode == BrowseSortMode.ALBUM_ASC
        val rows = items.mapTo(ArrayList(items.size)) { item ->
            SortRow(
                item,
                if (textSort) key(item.title) else null,
                when (mode) {
                    BrowseSortMode.ARTIST_ASC -> key(item.subtitle)
                    BrowseSortMode.ALBUM_ASC -> key(item.album)
                    else -> null
                }
            )
        }
        rows.sortWith { a, b ->
            if (a.item.isGroup != b.item.isGroup) return@sortWith if (a.item.isGroup) -1 else 1
            val first = a.item
            val second = b.item
            val comparison = when (mode) {
                BrowseSortMode.TITLE_DESC -> return@sortWith b.title!!.compareTo(a.title!!)
                BrowseSortMode.ARTIST_ASC -> a.secondary!!.compareTo(b.secondary!!)
                BrowseSortMode.ALBUM_ASC ->
                    a.secondary!!.compareTo(b.secondary!!).takeIf { it != 0 } ?: compareDiscTrack(first, second)
                BrowseSortMode.DATE_DESC -> second.fileTime.compareTo(first.fileTime)
                BrowseSortMode.DATE_ASC -> knownLast(first.fileTime).compareTo(knownLast(second.fileTime))
                BrowseSortMode.TRACK_ASC -> compareDiscTrack(first, second)
                BrowseSortMode.DURATION_ASC -> knownLast(first.durationSec).compareTo(knownLast(second.durationSec))
                BrowseSortMode.DURATION_DESC -> second.durationSec.compareTo(first.durationSec)
                BrowseSortMode.BPM_ASC -> knownLast(first.bpm.toLong()).compareTo(knownLast(second.bpm.toLong()))
                BrowseSortMode.BPM_DESC -> second.bpm.compareTo(first.bpm)
                else -> 0
            }
            if (comparison != 0) comparison
            else (a.title ?: key(first.title)).compareTo(b.title ?: key(second.title))
        }
        return rows.map(SortRow::item)
    }

    private fun knownLast(value: Long): Long = if (value > 0L) value else Long.MAX_VALUE

    private class SearchEntry(
        val title: String,
        val subtitle: String,
        val album: String,
        val fileName: String,
        val combined: String
    )

    private class RankedMatch(val item: LibraryBrowseItem, val rank: Long)

    private data class SortRow(val item: LibraryBrowseItem, val title: TextKey?, val secondary: TextKey?)

    private data class TextKey(val text: String, val key: CollationKey?) : Comparable<TextKey> {
        override fun compareTo(other: TextKey): Int {
            if (this === other) return 0
            val first = key ?: return if (other.key == null) 0 else 1
            val second = other.key ?: return -1
            val difference = first.compareTo(second)
            return if (difference != 0) difference else text.compareTo(other.text, ignoreCase = true)
        }
    }

    private companion object {
        val WHITESPACE = Regex("""\s+""")
    }
}
