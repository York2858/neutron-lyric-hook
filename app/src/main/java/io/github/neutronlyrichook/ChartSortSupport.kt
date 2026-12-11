package io.github.neutronlyrichook

import android.content.Context
import java.nio.charset.Charset
import java.util.IdentityHashMap
import java.util.Locale

/**
 * One album row parsed from an imported ranking TXT, e.g. RateYourMusic exports:
 *
 * ```
 * 1. Talking Heads – Remain in Light (1980) ★4.25 73000 人评分
 *    https://rateyourmusic.com/release/album/talking-heads/remain-in-light/
 * ```
 *
 * The chart itself only ranks albums; tracks that belong to an album inherit the
 * album rank and keep their own disc/track order inside the album.
 */
data class ChartAlbumRank(
    val rank: Int,
    val artist: String,
    val album: String,
    val year: Int = 0,
    val rawLine: String = ""
)

/** Normalizes free-form text for fuzzy artist/album comparison. */
internal fun normalizeChartText(raw: String): String {
    val replaced = raw
        .replace("&", " and ")
        .replace("＆", " and ")
        .replace('’', '\'')
        .replace('‘', '\'')
    val sb = StringBuilder(replaced.length)
    var pendingSpace = false
    for (ch in replaced.lowercase(Locale.ROOT)) {
        if (ch.isLetterOrDigit()) {
            if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
            pendingSpace = false
            sb.append(ch)
        } else {
            pendingSpace = true
        }
    }
    return sb.toString()
}

private val LEADING_ARTICLE = Regex("""^the\s+""")
private val TRAILING_GROUP = Regex("""\s*[\(\[]([^)\]]*)[\)\]]\s*$""")
private val EDITION_KEYWORDS = Regex(
    """\b(deluxe|remaster(ed)?|edition|version|anniversary|bonus|expanded|reissue|mono|stereo|explicit|special)\b""",
    RegexOption.IGNORE_CASE
)
private val YEAR_ONLY = Regex("""^\d{4}$""")

/** Drops trailing "(Deluxe Edition)" / "(2011 Remaster)" style suffixes. */
internal fun stripChartAlbumEdition(raw: String): String {
    var s = raw.trim()
    while (true) {
        val m = TRAILING_GROUP.find(s) ?: break
        val inner = m.groupValues[1].trim()
        if (EDITION_KEYWORDS.containsMatchIn(inner) || YEAR_ONLY.matches(inner)) {
            s = s.substring(0, m.range.first).trim()
        } else {
            break
        }
    }
    return s
}

internal fun normalizeChartArtist(raw: String): String =
    normalizeChartText(raw).replace(LEADING_ARTICLE, "")

internal fun normalizeChartAlbum(raw: String): String =
    normalizeChartText(stripChartAlbumEdition(raw))

internal fun chartAlbumKey(artist: String, album: String): String =
    "${normalizeChartArtist(artist)}|${normalizeChartAlbum(album)}"

/**
 * Parsed + indexed ranking chart. Lookups prefer an exact artist+album key and
 * fall back to album title alone when that album appears only once in the chart.
 */
class ChartSortData private constructor(
    val name: String,
    val entries: List<ChartAlbumRank>,
    private val keyRanks: Map<String, Int>,
    private val albumRanks: Map<String, Int>
) {
    val isEmpty: Boolean get() = entries.isEmpty()

    fun rankFor(artist: String, album: String): Int? {
        if (entries.isEmpty()) return null
        val albumKey = normalizeChartAlbum(album)
        keyRanks["${normalizeChartArtist(artist)}|$albumKey"]?.let { return it }
        if (albumKey.isEmpty()) return null
        return albumRanks[albumKey]
    }

    companion object {
        private val LINE_REGEX =
            Regex("""^\s*(\d{1,5})\s*[.、]\s*(.+?)\s*[（(]\s*(\d{4})\s*[）)]""")
        private val SEPARATOR_REGEX = Regex("""\s+[–—]\s+|\s+-\s+""")

        val EMPTY = ChartSortData("", emptyList(), emptyMap(), emptyMap())

        fun parse(name: String, text: String): ChartSortData {
            val parsed = ArrayList<ChartAlbumRank>(64)
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("http", ignoreCase = true)) continue
                val match = LINE_REGEX.find(line) ?: continue
                val rank = match.groupValues[1].toIntOrNull() ?: continue
                val head = match.groupValues[2].trim()
                val year = match.groupValues[3].toIntOrNull() ?: 0
                val parts = SEPARATOR_REGEX.split(head, limit = 2).map { it.trim() }
                if (parts.size != 2) continue
                val artist = parts[0]
                val album = parts[1]
                if (artist.isEmpty() || album.isEmpty()) continue
                parsed.add(ChartAlbumRank(rank, artist, album, year, line))
            }
            if (parsed.isEmpty()) return ChartSortData(name, emptyList(), emptyMap(), emptyMap())

            val sorted = parsed.sortedBy { it.rank }
            val keyRanks = LinkedHashMap<String, Int>(sorted.size)
            for (entry in sorted) {
                val key = chartAlbumKey(entry.artist, entry.album)
                if (!keyRanks.containsKey(key)) keyRanks[key] = entry.rank
            }
            val albumRanks = LinkedHashMap<String, Int>()
            for ((albumKey, group) in sorted.groupBy { normalizeChartAlbum(it.album) }) {
                if (albumKey.isEmpty()) continue
                // Only trust album-only matching when the title is unambiguous in the chart.
                if (group.map { chartAlbumKey(it.artist, it.album) }.distinct().size == 1) {
                    albumRanks[albumKey] = group.minOf { it.rank }
                }
            }
            return ChartSortData(name, sorted, keyRanks, albumRanks)
        }
    }
}

internal fun compareDiscTrack(a: LibraryBrowseItem, b: LibraryBrowseItem): Int {
    val da = if (a.discNr > 0) a.discNr else Int.MAX_VALUE
    val db = if (b.discNr > 0) b.discNr else Int.MAX_VALUE
    if (da != db) return da.compareTo(db)
    val ta = if (a.trackNr > 0) a.trackNr else Int.MAX_VALUE
    val tb = if (b.trackNr > 0) b.trackNr else Int.MAX_VALUE
    return ta.compareTo(tb)
}

/**
 * Orders tracks by an imported chart: charted albums first (ascending or
 * descending by album rank), tracks inside an album always by disc/track number,
 * and everything missing from the chart after them in the caller-provided
 * fallback order.
 */
internal fun sortBrowseItemsByChart(
    items: List<LibraryBrowseItem>,
    chart: ChartSortData,
    descending: Boolean,
    fallbackSorted: List<LibraryBrowseItem>
): List<LibraryBrowseItem> {
    if (items.size <= 1) return items
    if (chart.isEmpty) return fallbackSorted

    val fallbackIndex = IdentityHashMap<LibraryBrowseItem, Int>(fallbackSorted.size)
    fallbackSorted.forEachIndexed { index, item ->
        if (!fallbackIndex.containsKey(item)) fallbackIndex[item] = index
    }
    fun fallbackOf(item: LibraryBrowseItem): Int =
        fallbackIndex[item] ?: Int.MAX_VALUE

    val ranks = IdentityHashMap<LibraryBrowseItem, Int>(items.size)
    val albumRankCache = HashMap<Pair<String, String>, Int>()
    for (item in items) {
        if (item.isGroup) continue
        val rank = albumRankCache.getOrPut(item.subtitle to item.album) {
            chart.rankFor(item.subtitle, item.album) ?: Int.MAX_VALUE
        }
        if (rank != Int.MAX_VALUE) ranks[item] = rank
    }

    return items.sortedWith { a, b ->
        if (a.isGroup != b.isGroup) {
            return@sortedWith if (a.isGroup) -1 else 1
        }
        val ra = ranks[a]
        val rb = ranks[b]
        val cmp = when {
            ra != null && rb != null -> {
                var c = if (descending) rb.compareTo(ra) else ra.compareTo(rb)
                if (c == 0) c = compareDiscTrack(a, b)
                if (c == 0) c = fallbackOf(a).compareTo(fallbackOf(b))
                c
            }
            ra != null -> -1
            rb != null -> 1
            else -> fallbackOf(a).compareTo(fallbackOf(b))
        }
        if (cmp != 0) cmp else a.title.compareTo(b.title, ignoreCase = true)
    }
}

/** Persists the last imported ranking TXT inside the host app's SharedPreferences. */
class ChartRankStore(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun load(): ChartSortData? {
        val text = prefs.getString(KEY_TEXT, null) ?: return null
        if (text.isBlank()) return null
        val name = prefs.getString(KEY_NAME, "") ?: ""
        val data = ChartSortData.parse(name, text)
        return data.takeUnless { it.isEmpty }
    }

    fun save(name: String, text: String) {
        prefs.edit()
            .putString(KEY_NAME, name)
            .putString(KEY_TEXT, text)
            .apply()
    }

    fun clear() {
        prefs.edit()
            .remove(KEY_NAME)
            .remove(KEY_TEXT)
            .apply()
    }

    companion object {
        private const val PREF_NAME = "neutron_chart_sort_prefs"
        private const val KEY_NAME = "chart_name"
        private const val KEY_TEXT = "chart_text"

        /** Decodes TXT bytes, tolerating UTF-8 BOM / GB18030 exports. */
        fun decodeText(bytes: ByteArray): String {
            var offset = 0
            if (bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            ) {
                offset = 3
            }
            val utf8 = String(bytes, offset, bytes.size - offset, Charsets.UTF_8)
            if ('�' !in utf8) return utf8
            return runCatching {
                String(bytes, offset, bytes.size - offset, Charset.forName("GB18030"))
            }.getOrDefault(utf8)
        }
    }
}
