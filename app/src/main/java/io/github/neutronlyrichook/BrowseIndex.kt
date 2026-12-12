package io.github.neutronlyrichook

import java.text.CollationKey
import java.text.Collator
import java.util.IdentityHashMap
import java.util.Locale

/** Owned by the browse worker. Searches reuse the complete order used for playback. */
internal class BrowseIndex(val items: List<LibraryBrowseItem>) {
    private val searchText by lazy(LazyThreadSafetyMode.NONE) {
        IdentityHashMap<LibraryBrowseItem, String>(items.size).apply {
            for (item in items) {
                val fileName = item.filePath?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
                val text = buildString(item.title.length + item.subtitle.length + item.album.length + fileName.length + 3) {
                    append(item.title).append('\n')
                    append(item.subtitle).append('\n')
                    append(item.album).append('\n')
                    append(fileName)
                }
                put(item, text.lowercase(Locale.ROOT))
            }
        }
    }

    private val collator by lazy(LazyThreadSafetyMode.NONE) {
        Collator.getInstance(Locale.CHINA).apply { strength = Collator.PRIMARY }
    }
    private val textKeys = HashMap<String, TextKey>()
    private val recentOrders = object : LinkedHashMap<Sort, List<LibraryBrowseItem>>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Sort, List<LibraryBrowseItem>>?): Boolean =
            size > 3
    }

    data class Sort(
        val mode: BrowseSortMode,
        val chart: ChartSortData? = null,
        val fallback: BrowseSortMode = BrowseSortMode.NEUTRON_DEFAULT
    )

    fun ordered(sort: Sort): List<LibraryBrowseItem> = recentOrders.getOrPut(sort) { sortItems(sort) }

    fun filter(ordered: List<LibraryBrowseItem>, query: String): List<LibraryBrowseItem> {
        if (query.isBlank()) return ordered
        val tokens = query.trim().lowercase(Locale.ROOT).split(WHITESPACE).filter(String::isNotEmpty)
        if (tokens.isEmpty()) return ordered
        val indexedText = searchText
        return ordered.filter { item ->
            val text = indexedText.getValue(item)
            tokens.all(text::contains)
        }
    }

    private fun sortItems(sort: Sort): List<LibraryBrowseItem> {
        if (items.size < 2) return items
        return when (sort.mode) {
            BrowseSortMode.NEUTRON_DEFAULT -> items
            BrowseSortMode.NEUTRON_REVERSE -> items.asReversed()
            BrowseSortMode.CHART_ASC, BrowseSortMode.CHART_DESC -> {
                val fallback = sort.fallback.takeUnless { it.isChart } ?: BrowseSortMode.NEUTRON_DEFAULT
                val fallbackOrder = ordered(Sort(fallback))
                val chart = sort.chart
                if (chart == null || chart.isEmpty) fallbackOrder else sortBrowseItemsByChart(
                    items, chart, sort.mode == BrowseSortMode.CHART_DESC, fallbackOrder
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
