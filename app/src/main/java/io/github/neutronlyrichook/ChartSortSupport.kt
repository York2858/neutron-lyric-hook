package io.github.neutronlyrichook

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.nio.charset.Charset
import java.util.IdentityHashMap
import java.util.Locale

internal object ChartBindingScope {
    const val GLOBAL_KEY = "global"
    private val VIRTUAL_SINGLETON_TYPES = setOf(6, 19, 20, 27)
    private val TYPE_REGEX = Regex("""(?:^|,)TYPE:(-?\d+)""")
    private val GUID_REGEX = Regex("""(?:^|,)GUID:(-?\d+)""")
    private val POS_SEGMENT_REGEX = Regex(""",POS:\d+""")

    fun normalizeGuid(guid: Long): Long =
        if (guid in 0x8000_0000L..0xFFFF_FFFFL) guid.toInt().toLong() else guid

    fun parseTypeGuidFromPath(path: String?): Pair<Int, Long>? {
        if (path.isNullOrBlank()) return null
        val tail = path.substringAfterLast('|').substringAfterLast(';')
        val type = TYPE_REGEX.find(tail)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val guid = GUID_REGEX.find(tail)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return type to guid
    }

    fun canonicalScopeKey(
        tab: QueueTab,
        path: String?,
        containerType: Int = 0,
        containerGuid: Long = 0L
    ): String {
        if (path.isNullOrBlank()) return GLOBAL_KEY
        if (tab == QueueTab.BPM) return "bpm:${path.trim()}"

        val resolved = if (containerType > 0) {
            containerType to containerGuid
        } else {
            parseTypeGuidFromPath(path)
        }
        if (resolved != null) {
            val (type, rawGuid) = resolved
            if (type in VIRTUAL_SINGLETON_TYPES) return "container:$type:0"
            if (type > 0 && rawGuid != 0L) return "container:$type:${normalizeGuid(rawGuid)}"
        }
        val stablePath = path.trim().replace(POS_SEGMENT_REGEX, "")
        return "path:$stablePath"
    }

    fun forLevel(tab: QueueTab, level: BrowseLevel?): String =
        if (level == null) GLOBAL_KEY
        else canonicalScopeKey(tab, level.path, level.containerType, level.containerGuid)

    fun isFolder(tab: QueueTab, level: BrowseLevel?): Boolean {
        if (tab != QueueTab.PLAYLISTS || level?.path == null) return false
        return level.containerType == 9 || level.containerType == 18 ||
            level.path.startsWith("TOP:8,") || parseTypeGuidFromPath(level.path)?.first == 9 ||
            (level.containerType == 0 && level.items.firstOrNull { !it.isGroup }?.containerType == 9)
    }

    fun forGroup(tab: QueueTab, group: LibraryBrowseItem): String =
        canonicalScopeKey(tab, group.browsePath, group.containerType, group.containerGuid)
}

/** The right column holds an album or song title. */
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

private val TRACK_QUALIFIER = Regex(
    """\b(feat|ft|featuring|remaster(ed)?|remix|live|radio edit|deluxe|explicit|bonus|version|edit)\b""",
    RegexOption.IGNORE_CASE
)

internal fun stripTrackQualifiers(raw: String): String {
    var title = raw.trim()
    while (true) {
        val match = TRAILING_GROUP.find(title) ?: return title
        val suffix = match.groupValues[1].trim()
        if (!YEAR_ONLY.matches(suffix) && !TRACK_QUALIFIER.containsMatchIn(suffix)) return title
        title = title.take(match.range.first).trimEnd()
    }
}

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

    val hasYearlessEntries = entries.any { it.year == 0 }
    private val exactTracks = HashMap<String, Int>()
    private val strippedTracks = HashMap<String, Int>()
    private val uniqueTitles = HashMap<String, Int?>()
    private val artistRanks = HashMap<String, Int>()

    fun rankForArtist(artist: String): Int? = artistRanks[normalizeChartArtist(artist)]

    init {
        // Entries are sorted by rank. Keep the best rank for duplicate pairs.
        fun index(artist: String, title: String, rank: Int, indexUniqueTitle: Boolean) {
            val a = normalizeChartArtist(artist)
            val t = normalizeChartText(title)
            if (t.isEmpty()) return
            if (indexUniqueTitle) {
                uniqueTitles[t] = if (uniqueTitles.containsKey(t)) null else rank
            }
            if (a.isEmpty()) return
            exactTracks.putIfAbsent("$a|$t", rank)
            val stripped = normalizeChartText(stripTrackQualifiers(title))
            if (stripped.isNotEmpty()) strippedTracks.putIfAbsent("$a|$stripped", rank)
        }
        // Forward matches take precedence over reversed rows, regardless of rank.
        // Only the right-hand title column feeds uniqueTitles so an artist name (e.g. "1. Uru - Kamihitoe")
        // never false-matches an unrelated song titled "Uru".
        for (entry in entries) {
            val artist = normalizeChartArtist(entry.artist)
            if (artist.isNotEmpty()) artistRanks.putIfAbsent(artist, entry.rank)
            index(entry.artist, entry.album, entry.rank, indexUniqueTitle = true)
        }
        for (entry in entries) index(entry.album, entry.artist, entry.rank, indexUniqueTitle = false)
    }

    fun rankForTrack(artist: String, title: String): Int? {
        val a = normalizeChartArtist(artist)
        val t = normalizeChartText(title)
        return exactTracks["$a|$t"]
            ?: strippedTracks["$a|${normalizeChartText(stripTrackQualifiers(title))}"]
            ?: uniqueTitles[t]
    }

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

        private val TRACK_LINE_REGEX = Regex("""^\s*(\d{1,5})(?:\s*[、）]\s*|\s*[.)]\s+)(.+?)\s*$""")
        private val TRAILING_RATING_REGEX = Regex("""\s+[★☆]\s*[\d.]+.*$""")
        private val TRACK_SEPARATOR = Regex("""\s+[–—]\s+|\t+""")
        private val HYPHEN = Regex("""\s+-\s+""")

        val EMPTY = ChartSortData("", emptyList(), emptyMap(), emptyMap())

        fun parse(name: String, text: String): ChartSortData {
            val parsed = ArrayList<ChartAlbumRank>(64)
            val artists = ArrayList<ChartAlbumRank>()
            for (raw in text.removePrefix("\uFEFF").lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("http", ignoreCase = true)) continue
                val dated = LINE_REGEX.find(line)
                val match = dated ?: TRACK_LINE_REGEX.matchEntire(line) ?: continue
                val rank = match.groupValues[1].toInt()
                val head = match.groupValues[2].trim()
                val year = dated?.groupValues?.get(3)?.toInt() ?: 0
                val parts = if (dated != null) {
                    SEPARATOR_REGEX.split(head, limit = 2)
                } else {
                    val body = head.replace(TRAILING_RATING_REGEX, "")
                    val columns = TRACK_SEPARATOR.split(body, limit = 2)
                    if (columns.size == 2) columns else HYPHEN.split(body, limit = 2)
                }.map { it.trim() }
                if (parts.size != 2) {
                    if (dated == null && normalizeChartArtist(parts[0]).isNotEmpty())
                        artists.add(ChartAlbumRank(rank, parts[0], "", rawLine = line))
                    continue
                }
                val artist = parts[0]
                val album = parts[1]
                if (artist.isEmpty() || album.isEmpty()) continue
                parsed.add(ChartAlbumRank(rank, artist, album, year, line))
            }
            // A numbered artist list has no title column. Ignore stray headings in two-column charts.
            if (parsed.isEmpty()) return ChartSortData(name, artists.sortedBy { it.rank }, emptyMap(), emptyMap())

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

internal fun sortBrowseItemsByChart(
    items: List<LibraryBrowseItem>,
    chart: ChartSortData,
    descending: Boolean,
    fallbackSorted: List<LibraryBrowseItem>,
    rankFoldersByArtist: Boolean = false
): List<LibraryBrowseItem> {
    if (items.size <= 1) return items
    if (chart.isEmpty) return fallbackSorted

    val fallbackIndex = IdentityHashMap<LibraryBrowseItem, Int>(fallbackSorted.size)
    fallbackSorted.forEachIndexed { index, item ->
        if (!fallbackIndex.containsKey(item)) fallbackIndex[item] = index
    }
    fun fallbackOf(item: LibraryBrowseItem): Int =
        fallbackIndex[item] ?: Int.MAX_VALUE

    val tracks = IdentityHashMap<LibraryBrowseItem, Int>()
    val albums = IdentityHashMap<LibraryBrowseItem, Int>(items.size)
    val albumRankCache = HashMap<Pair<String, String>, Int>()
    for (item in items) {
        if (item.isGroup) continue
        val rank = albumRankCache.getOrPut(item.subtitle to item.album) {
            chart.rankFor(item.subtitle, item.album) ?: Int.MAX_VALUE
        }
        if (rank != Int.MAX_VALUE) albums[item] = rank
        chart.rankForTrack(item.subtitle, item.title)?.let { tracks[item] = it }
    }
    val trackMode = tracks.values.toSet().size > albums.values.toSet().size
    val ranks = if (trackMode) tracks else albums
    if (!trackMode && chart.hasYearlessEntries) {
        tracks.forEach { (item, rank) -> albums.putIfAbsent(item, rank) }
    }
    // Folder ranks must not influence the track vs album match count.
    if (rankFoldersByArtist) {
        for (item in items) {
            if (item.isGroup) chart.rankForArtist(item.title)?.let { ranks[item] = it }
        }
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
                if (!a.isGroup && !trackMode && c == 0) c = compareDiscTrack(a, b)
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

data class ChartRecord(
    val id: String,
    val name: String,
    val entryCount: Int,
    val updatedAt: Long,
    val contentHash: String
)

data class ChartIndexSnapshot(
    val charts: List<ChartRecord> = emptyList(),
    val bindings: Map<String, String> = emptyMap() // scopeKey -> chartId
) {
    fun chartById(id: String): ChartRecord? = charts.firstOrNull { it.id == id }
    fun bindingCount(chartId: String): Int = bindings.values.count { it == chartId }
    fun boundScopeKeysFor(chartId: String): Set<String> =
        bindings.filterValues { it == chartId }.keys
}

data class ResolvedChartBinding(
    val record: ChartRecord,
    val boundScopeKey: String,
    val isInherited: Boolean,
    val inheritedFromTitle: String? = null
)

data class ChartImportTarget(
    val scopeKey: String,
    val scopeLabel: String,
    val autoApplyMode: BrowseSortMode? = null
)

/** Version 1 uses a fixed field order, with arbitrary escaped strings as binding keys. */
private object ChartIndexJson {
    private fun quote(value: String) = buildString {
        append('"')
        for (c in value) when (c) {
            '"', '\\' -> append('\\').append(c)
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u").append(c.code.toString(16).padStart(4, '0')) else append(c)
        }
        append('"')
    }

    fun encode(snapshot: ChartIndexSnapshot): String = buildString {
        append("""{"version":1,"charts":[""")
        snapshot.charts.joinTo(this, ",") { c ->
            """{"id":${quote(c.id)},"name":${quote(c.name)},"entryCount":${c.entryCount},"updatedAt":${c.updatedAt},"contentHash":${quote(c.contentHash)}}"""
        }
        append("""],"bindings":{""")
        snapshot.bindings.entries.joinTo(this, ",") { (key, id) -> quote(key) + ":" + quote(id) }
        append("}}")
    }

    class Reader(private val raw: String) {
        private var pos = 0

        private fun consume(c: Char): Boolean {
            while (raw.getOrNull(pos)?.isWhitespace() == true) pos++
            if (raw.getOrNull(pos) != c) return false
            pos++
            return true
        }

        private fun string(): String = buildString {
            require(consume('"'))
            while (true) {
                val c = raw[pos++]
                if (c == '"') break
                require(c >= ' ')
                if (c != '\\') append(c) else append(when (val escaped = raw[pos++]) {
                    '\\', '/', '"' -> escaped
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    'b' -> '\b'
                    'f' -> '\u000c'
                    'u' -> raw.substring(pos, pos + 4).toInt(16).toChar().also { pos += 4 }
                    else -> error("Invalid JSON escape")
                })
            }
        }

        private fun field(name: String) {
            require(string() == name && consume(':'))
        }

        private fun number(): Long {
            consume('-')
            val start = if (raw.getOrNull(pos - 1) == '-') pos - 1 else pos
            while (raw.getOrNull(pos)?.isDigit() == true) pos++
            return raw.substring(start, pos).toLong()
        }

        fun read(): ChartIndexSnapshot {
            require(consume('{'))
            field("version")
            require(number() == 1L && consume(','))
            field("charts")
            require(consume('['))
            val charts = mutableListOf<ChartRecord>()
            val ids = hashSetOf<String>()
            if (!consume(']')) {
                do {
                    require(consume('{'))
                    field("id")
                    val id = string()
                    require(id.matches(Regex("[a-zA-Z0-9_-]+")) && ids.add(id) && consume(','))
                    field("name")
                    val name = string()
                    require(consume(','))
                    field("entryCount")
                    val count = number()
                    require(count in 1..Int.MAX_VALUE.toLong() && consume(','))
                    field("updatedAt")
                    val updated = number()
                    require(consume(','))
                    field("contentHash")
                    charts.add(ChartRecord(id, name, count.toInt(), updated, string()))
                    require(consume('}'))
                } while (consume(','))
                require(consume(']'))
            }
            require(consume(','))
            field("bindings")
            require(consume('{'))
            val bindings = linkedMapOf<String, String>()
            if (!consume('}')) {
                do {
                    val key = string()
                    require(consume(':'))
                    val id = string()
                    if (id in ids) bindings[key] = id
                } while (consume(','))
                require(consume('}'))
            }
            require(consume('}') && raw.substring(pos).isBlank())
            return ChartIndexSnapshot(charts, bindings)
        }
    }
}

internal class ChartRepository(private val baseDir: File) {
    companion object {
        const val MAX_CHART_FILE_BYTES = 4 * 1024 * 1024
        private const val INDEX_FILE = "index.json"
    }

    private val lock = Any()
    @Volatile private var snapshotCache: ChartIndexSnapshot? = null
    private val parsedCache = HashMap<String, ChartSortData>()
    private val index = File(baseDir, INDEX_FILE)
    private fun chartFile(id: String) = File(baseDir, "chart_$id.txt")

    private fun writeFileAtomically(target: File, content: String) {
        baseDir.mkdirs()
        val tmp = File(baseDir, target.name + ".tmp." + System.nanoTime())
        try {
            FileOutputStream(tmp).use {
                it.write(content.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            tmp.delete()
        }
    }

    fun indexFileExists() = index.isFile
    fun peekSnapshot() = snapshotCache ?: ChartIndexSnapshot()
    fun peekParsedChart(chartId: String) = synchronized(lock) { parsedCache[chartId] }

    fun loadIndex(): ChartIndexSnapshot = synchronized(lock) {
        val snapshot = runCatching { ChartIndexJson.Reader(index.readText()).read() }
            .getOrDefault(ChartIndexSnapshot())
        parsedCache.clear()
        snapshotCache = snapshot
        snapshot
    }

    private fun current() = snapshotCache ?: loadIndex()

    private fun save(snapshot: ChartIndexSnapshot) {
        writeFileAtomically(index, ChartIndexJson.encode(snapshot))
        snapshotCache = snapshot
    }

    fun importAndBind(
        scopeKey: String, displayName: String, rawText: String, nowMs: Long = System.currentTimeMillis()
    ): Pair<ChartRecord, ChartSortData>? {
        val parsed = ChartSortData.parse(displayName, rawText)
        if (parsed.isEmpty) return null
        val hash = MessageDigest.getInstance("SHA-256").digest(rawText.toByteArray())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        return synchronized(lock) {
            val snap = current()
            val existing = snap.charts.find { it.contentHash == hash }
            val id = existing?.id ?: "c_${nowMs}_${hash.take(8)}"
            check(existing != null || snap.chartById(id) == null)
            val record = ChartRecord(id, displayName, parsed.entries.size, nowMs, hash)
            val file = chartFile(id)
            if (existing == null || !file.isFile) writeFileAtomically(file, rawText)
            val charts = snap.charts.filterNot { it.id == id } + record
            save(ChartIndexSnapshot(charts, snap.bindings + (scopeKey to id)))
            parsedCache[id] = parsed
            record to parsed
        }
    }

    fun bindExisting(scopeKey: String, chartId: String): ChartRecord? = synchronized(lock) {
        val snap = current()
        val record = snap.chartById(chartId) ?: return null
        save(snap.copy(bindings = snap.bindings + (scopeKey to chartId)))
        record
    }

    fun unbind(scopeKey: String): Boolean = synchronized(lock) {
        val snap = current()
        if (scopeKey !in snap.bindings) return false
        save(snap.copy(bindings = snap.bindings - scopeKey))
        true
    }

    fun deleteChart(chartId: String): Boolean = synchronized(lock) {
        val snap = current()
        val record = snap.chartById(chartId) ?: return false
        save(ChartIndexSnapshot(snap.charts - record, snap.bindings.filterValues { it != chartId }))
        chartFile(chartId).delete()
        parsedCache.remove(chartId)
        true
    }

    fun loadChartData(chartId: String): ChartSortData? = synchronized(lock) {
        parsedCache[chartId]?.let { return it }
        val record = current().chartById(chartId) ?: return null
        val text = runCatching { chartFile(chartId).readText() }.getOrNull() ?: return null
        ChartSortData.parse(record.name, text).takeUnless { it.isEmpty }?.also { parsedCache[chartId] = it }
    }

    fun resolveBindingForStack(tab: QueueTab, levelsBottomToTop: List<BrowseLevel>): ResolvedChartBinding? {
        val snap = peekSnapshot()
        fun record(key: String) = snap.bindings[key]?.let(snap::chartById)
        val global = ChartBindingScope.GLOBAL_KEY
        if (levelsBottomToTop.isEmpty()) return record(global)?.let { ResolvedChartBinding(it, global, false) }
        for (i in levelsBottomToTop.indices.reversed()) {
            val level = levelsBottomToTop[i]
            val inherited = i != levelsBottomToTop.lastIndex
            if (inherited && level.path.isNullOrBlank()) break
            val key = ChartBindingScope.forLevel(tab, level)
            val bound = record(key) ?: continue
            return ResolvedChartBinding(bound, key, inherited, level.title.takeIf { inherited })
        }
        return null
    }
}

class ChartRankStore(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val repo = ChartRepository(File(appContext.noBackupFilesDir ?: appContext.filesDir, "nlh-charts"))

    fun ensureMigratedAndLoad(): ChartIndexSnapshot {
        if (repo.indexFileExists()) return repo.loadIndex()
        val prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("migrated_v1", false)) {
            val text = prefs.getString(KEY_TEXT, null)
            val name = prefs.getString(KEY_NAME, null).orEmpty().ifBlank { "已导入榜单" }
            if (!text.isNullOrBlank() && repo.importAndBind(ChartBindingScope.GLOBAL_KEY, name, text) != null) {
                prefs.edit().remove(KEY_TEXT).remove(KEY_NAME).putBoolean("migrated_v1", true).apply()
            }
        }
        return repo.loadIndex()
    }

    fun peekSnapshot() = repo.peekSnapshot()
    fun peekParsedChart(id: String) = repo.peekParsedChart(id)
    fun loadIndex() = repo.loadIndex()
    fun importAndBind(scopeKey: String, displayName: String, rawText: String, nowMs: Long = System.currentTimeMillis()) =
        repo.importAndBind(scopeKey, displayName, rawText, nowMs)
    fun bindExisting(scopeKey: String, chartId: String) = repo.bindExisting(scopeKey, chartId)
    fun unbind(scopeKey: String) = repo.unbind(scopeKey)
    fun deleteChart(chartId: String) = repo.deleteChart(chartId)
    fun loadChartData(chartId: String) = repo.loadChartData(chartId)
    fun resolveBindingForStack(tab: QueueTab, levelsBottomToTop: List<BrowseLevel>) =
        repo.resolveBindingForStack(tab, levelsBottomToTop)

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
