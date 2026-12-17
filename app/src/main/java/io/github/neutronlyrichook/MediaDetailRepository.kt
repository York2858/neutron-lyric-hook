package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import java.io.File
import java.text.Collator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.pow

internal data class DetailTrack(
    val guid: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumGuid: Long,
    val artistGuid: Long,
    val filePath: String?,
    val coverPath: String?,
    val durationMs: Long,
    val trackNr: Int,
    val discNr: Int,
    val fileTime: Long,
    val genre: String,
    val formatUid: String?,
    val format: String?,
    val playMediaId: String,
    val containerType: Int,
    val containerGuid: Long,
    val playCount: Int = 0,
    val albumYear: String? = null,
    /** ALBUMARTIST tag resolved for tracks whose host album row mixes several artists. */
    val albumArtist: String = ""
) {
    fun toBrowseItem(): LibraryBrowseItem = LibraryBrowseItem(
        isGroup = false,
        title = title,
        subtitle = artist,
        browsePath = playMediaId,
        playMediaId = playMediaId,
        guid = guid,
        containerType = containerType,
        containerGuid = containerGuid,
        filePath = filePath,
        coverPath = coverPath,
        album = album,
        durationSec = durationMs / 1000L,
        trackNr = trackNr,
        discNr = discNr,
        fileTime = fileTime
    )

    fun toPlaybackSnapshot(): PlaybackSnapshot = PlaybackSnapshot(
        guid = guid,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs
    )
}

internal enum class DetailArtistReleaseCategory(val label: String) {
    ALBUM("专辑"),
    EP("EP"),
    SINGLE("单曲"),
    COMPILATION("合集")
}

internal data class DetailAlbumSummary(
    val albumGuid: Long,
    val albumName: String,
    val artistName: String,
    val trackCount: Int,
    val totalDurationMs: Long,
    val coverTrackGuid: Long,
    val coverFilePath: String?,
    val coverArtPath: String?,
    val latestFileTime: Long,
    val year: String? = null,
    val totalPlayCount: Int = 0,
    val releaseCategory: DetailArtistReleaseCategory = DetailArtistReleaseCategory.ALBUM
)

internal data class AlbumDetailData(
    val albumGuid: Long,
    val albumName: String,
    val artistName: String,
    val tracks: List<DetailTrack>,
    val relatedArtists: List<String>,
    val genre: String?,
    val year: String? = null,
    val totalDurationMs: Long,
    val qualitySummary: String?,
    val qualityLabel: String? = null,
    val isLosslessBadge: Boolean = false,
    val favoritedTrackGuids: Set<Long> = emptySet(),
    val comment: String? = null
)

internal data class ArtistDetailData(
    val artistGuid: Long,
    val artistName: String,
    val albums: List<DetailAlbumSummary>,
    val tracks: List<DetailTrack>,
    val rankedTracks: List<DetailTrack> = MediaDetailRepository.rankArtistTracks(tracks)
)

internal enum class DetailArtistAlbumSort(val label: String) {
    NAME("专辑"),
    TRACK_COUNT("歌曲数量"),
    RECENT("添加时间")
}

internal enum class DetailArtistSongSort(val label: String) {
    TITLE("歌曲标题"),
    ARTIST("艺术家"),
    ALBUM("专辑"),
    TRACK_NUMBER("音轨号"),
    RECENT("添加时间"),
    DURATION("时长")
}

internal data class MediaDetailPalette(
    val background: Int,
    val backgroundEnd: Int,
    val primaryInk: Int,
    val secondaryInk: Int,
    val accentInk: Int,
    val surfaceTint: Int,
    val surfaceTintStrong: Int,
    val divider: Int,
    val isDark: Boolean
) {
    companion object {
        val Default = fromHalcyonPalette(HalcyonPalette.Default)

        fun fromBitmap(bitmap: Bitmap?): MediaDetailPalette =
            fromHalcyonPalette(HalcyonPalette.fromCoverBackground(bitmap))

        fun fromHalcyonPalette(hp: HalcyonPalette): MediaDetailPalette {
            val primary = hp.onBackground
            return MediaDetailPalette(
                background = hp.middle,
                backgroundEnd = hp.bottom,
                primaryInk = primary,
                secondaryInk = withAlpha(primary, 0.70f),
                accentInk = hp.accent,
                surfaceTint = withAlpha(primary, 0.14f),
                surfaceTintStrong = withAlpha(primary, 0.22f),
                divider = withAlpha(primary, 0.14f),
                isDark = true
            )
        }

        fun fromBaseColor(bg: Int): MediaDetailPalette {
            val lum = relativeLuminance(bg)
            val isDark = lum < 0.34
            val primary = if (isDark) 0xFFFFFFFF.toInt() else 0xFF14161A.toInt()
            val secondary = withAlpha(primary, 0.70f)
            val accent = withAlpha(primary, 0.94f)
            val surfaceTint = withAlpha(primary, if (isDark) 0.14f else 0.09f)
            val surfaceTintStrong = withAlpha(primary, if (isDark) 0.22f else 0.14f)
            val divider = withAlpha(primary, 0.12f)
            val end = argb(
                255,
                (((bg ushr 16) and 0xFF) * 0.94f).toInt().coerceIn(0, 255),
                (((bg ushr 8) and 0xFF) * 0.94f).toInt().coerceIn(0, 255),
                ((bg and 0xFF) * 0.94f).toInt().coerceIn(0, 255)
            )
            return MediaDetailPalette(
                background = bg,
                backgroundEnd = end,
                primaryInk = primary,
                secondaryInk = secondary,
                accentInk = accent,
                surfaceTint = surfaceTint,
                surfaceTintStrong = surfaceTintStrong,
                divider = divider,
                isDark = isDark
            )
        }

        private fun withAlpha(color: Int, alpha: Float): Int {
            val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            return (a shl 24) or (color and 0x00FFFFFF)
        }

        private fun argb(a: Int, r: Int, g: Int, b: Int): Int =
            ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        internal fun relativeLuminance(color: Int): Double {
            fun linear(c: Int): Double {
                val s = c / 255.0
                return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * linear((color ushr 16) and 0xFF) +
                0.7152 * linear((color ushr 8) and 0xFF) +
                0.0722 * linear(color and 0xFF)
        }
    }
}

internal object MediaDetailRepository {
    private val albumCommentCache = ConcurrentHashMap<String, String>()
    private val ARTIST_SPLIT_REGEX = Regex(
        """\s*(?:,|;|/|&|、|\s+[xX×]\s+|\s+feat\.?\s+|\s+ft\.?\s+|\s+featuring\s+)\s*""",
        RegexOption.IGNORE_CASE
    )

    fun splitArtistNames(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val seen = LinkedHashSet<String>()
        val result = ArrayList<String>(4)
        for (part in raw.split(ARTIST_SPLIT_REGEX)) {
            val trimmed = part.trim()
            if (trimmed.isNotEmpty() && seen.add(trimmed.lowercase(Locale.ROOT))) {
                result.add(trimmed)
            }
        }
        return result
    }

    fun normalizeDurationMs(raw: Long): Long = when {
        raw <= 0L -> 0L
        raw < 3_600L -> raw * 1000L
        else -> raw
    }

    fun formatTotalDuration(totalMs: Long): String {
        val totalMinutes = (totalMs / 60_000L).coerceAtLeast(0L)
        if (totalMinutes <= 0L) return ""
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            hours > 0L && minutes > 0L -> "${hours} 小时 ${minutes} 分钟"
            hours > 0L -> "${hours} 小时"
            else -> "${minutes} 分钟"
        }
    }

    fun formatTrackDuration(durationMs: Long): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        if (totalSec <= 0L) return ""
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%d:%02d", mins, secs)
        }
    }

    fun resolveTrackNumberLabel(track: DetailTrack, index: Int): String =
        if (track.trackNr > 0) track.trackNr.toString() else (index + 1).toString()

    fun formatAlbumHeaderYear(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val match = Regex("""\b(19\d{2}|20\d{2})\b""").find(trimmed)
        return match?.groupValues?.get(1) ?: trimmed.takeIf { it.length <= 8 }
    }

    fun formatAlbumFooterDate(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val ymd = Regex("""^(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})""").find(trimmed)
        if (ymd != null) {
            val y = ymd.groupValues[1]
            val m = ymd.groupValues[2].toIntOrNull()
            val d = ymd.groupValues[3].toIntOrNull()
            if (m != null && d != null && m in 1..12 && d in 1..31) {
                return "${y}年${m}月${d}日"
            }
        }
        val year = formatAlbumHeaderYear(trimmed) ?: return null
        return "${year}年"
    }

    fun sortArtistAlbums(
        albums: List<DetailAlbumSummary>,
        mode: DetailArtistAlbumSort,
        ascending: Boolean
    ): List<DetailAlbumSummary> {
        val comparator = when (mode) {
            DetailArtistAlbumSort.NAME -> compareBy<DetailAlbumSummary> { it.albumName.lowercase(Locale.ROOT) }
            DetailArtistAlbumSort.TRACK_COUNT -> compareBy<DetailAlbumSummary> { it.trackCount }
                .thenBy { it.albumName.lowercase(Locale.ROOT) }
            DetailArtistAlbumSort.RECENT -> compareBy<DetailAlbumSummary> { it.latestFileTime }
                .thenBy { it.albumName.lowercase(Locale.ROOT) }
        }
        return if (ascending) albums.sortedWith(comparator) else albums.sortedWith(comparator.reversed())
    }

    fun sortArtistTracks(
        tracks: List<DetailTrack>,
        mode: DetailArtistSongSort,
        ascending: Boolean
    ): List<DetailTrack> {
        val comparator = when (mode) {
            DetailArtistSongSort.TITLE -> compareBy<DetailTrack> { it.title.lowercase(Locale.ROOT) }
            DetailArtistSongSort.ARTIST -> compareBy<DetailTrack> { it.artist.lowercase(Locale.ROOT) }
                .thenBy { it.title.lowercase(Locale.ROOT) }
            DetailArtistSongSort.ALBUM -> compareBy<DetailTrack> { it.album.lowercase(Locale.ROOT) }
                .thenBy { it.discNr }
                .thenBy { it.trackNr }
                .thenBy { it.title.lowercase(Locale.ROOT) }
            DetailArtistSongSort.TRACK_NUMBER -> compareBy<DetailTrack> { if (it.discNr > 0) it.discNr else Int.MAX_VALUE }
                .thenBy { if (it.trackNr > 0) it.trackNr else Int.MAX_VALUE }
                .thenBy { it.title.lowercase(Locale.ROOT) }
            DetailArtistSongSort.RECENT -> compareBy<DetailTrack> { it.fileTime }
                .thenBy { it.title.lowercase(Locale.ROOT) }
            DetailArtistSongSort.DURATION -> compareBy<DetailTrack> { it.durationMs }
                .thenBy { it.title.lowercase(Locale.ROOT) }
        }
        return if (ascending) tracks.sortedWith(comparator) else tracks.sortedWith(comparator.reversed())
    }

    fun rankArtistTracks(tracks: List<DetailTrack>): List<DetailTrack> {
        if (tracks.size <= 1) return tracks
        val albumTotals = HashMap<String, Int>()
        for (t in tracks) {
            val key = albumGroupKey(t)
            albumTotals[key] = (albumTotals[key] ?: 0) + t.playCount.coerceAtLeast(0)
        }
        return tracks.sortedWith(
            Comparator { a, b ->
                val playCmp = b.playCount.coerceAtLeast(0).compareTo(a.playCount.coerceAtLeast(0))
                if (playCmp != 0) return@Comparator playCmp

                val totalA = albumTotals[albumGroupKey(a)] ?: 0
                val totalB = albumTotals[albumGroupKey(b)] ?: 0
                val albumPlayCmp = totalB.compareTo(totalA)
                if (albumPlayCmp != 0) return@Comparator albumPlayCmp

                val yearCmp = parseReleaseYearNumber(b.albumYear).compareTo(parseReleaseYearNumber(a.albumYear))
                if (yearCmp != 0) return@Comparator yearCmp

                val albumNameCmp = a.album.lowercase(Locale.ROOT).compareTo(b.album.lowercase(Locale.ROOT))
                if (albumNameCmp != 0) return@Comparator albumNameCmp

                val albumGuidCmp = a.albumGuid.compareTo(b.albumGuid)
                if (albumGuidCmp != 0) return@Comparator albumGuidCmp

                val discA = if (a.discNr > 0) a.discNr else 1
                val discB = if (b.discNr > 0) b.discNr else 1
                val discCmp = discA.compareTo(discB)
                if (discCmp != 0) return@Comparator discCmp

                val trackA = if (a.trackNr > 0) a.trackNr else Int.MAX_VALUE
                val trackB = if (b.trackNr > 0) b.trackNr else Int.MAX_VALUE
                val trackCmp = trackA.compareTo(trackB)
                if (trackCmp != 0) return@Comparator trackCmp

                a.title.lowercase(Locale.ROOT).compareTo(b.title.lowercase(Locale.ROOT))
            }
        )
    }

    internal fun albumGroupKey(track: DetailTrack): String =
        AlbumIdentity.groupKey(track.albumGuid, track.album, track.albumArtist, track.artist)

    /**
     * Host album rows can mix several artists' same-named albums. For those rows only, read each
     * file's ALBUMARTIST tag so tracks can be split back into their real albums.
     */
    internal fun populateAlbumArtistIdentities(tracks: List<DetailTrack>): List<DetailTrack> {
        if (tracks.isEmpty()) return tracks
        val artistsByAlbum = HashMap<Long, HashSet<String>>()
        for (t in tracks) {
            if (t.albumGuid != 0L) {
                artistsByAlbum.getOrPut(t.albumGuid) { HashSet() }.add(AlbumIdentity.normalizeArtist(t.artist))
            }
        }
        val mixedAlbums = artistsByAlbum.filterValues { it.size > 1 }.keys
        if (mixedAlbums.isEmpty()) return tracks
        return tracks.map { t ->
            if (t.albumGuid !in mixedAlbums) return@map t
            val info = AlbumIdentity.resolve(t.guid, t.filePath, t.artist)
            t.copy(
                albumArtist = info.albumArtist,
                albumYear = if (info.year > 0) info.year.toString() else t.albumYear
            )
        }
    }

    /**
     * Narrows the tracks of one host album row to the album that belongs to [requestedArtist] or
     * [currentTrackGuid]. Returns every track when the row already is a single album.
     */
    internal fun pickAlbumTrackGroup(
        tracks: List<DetailTrack>,
        requestedArtist: String,
        currentTrackGuid: Long
    ): List<DetailTrack> {
        if (tracks.size <= 1) return tracks
        val groups = LinkedHashMap<String, MutableList<DetailTrack>>()
        for (t in tracks) {
            groups.getOrPut(albumGroupKey(t)) { ArrayList() }.add(t)
        }
        if (groups.size <= 1) return tracks
        if (currentTrackGuid != 0L) {
            groups.values.firstOrNull { list -> list.any { it.guid == currentTrackGuid } }?.let { return it }
        }
        val targetKeys = artistIdentityKeys(requestedArtist)
        if (targetKeys.isNotEmpty()) {
            val byAlbumArtist = groups.values.filter { list ->
                val albumArtist = list.first().albumArtist.trim().ifEmpty { list.first().artist }
                artistIdentityKeys(albumArtist).any { it in targetKeys }
            }
            if (byAlbumArtist.size == 1) return byAlbumArtist.first()
            val byTrackArtist = groups.values.filter { list ->
                list.any { t -> artistIdentityKeys(t.artist).any { it in targetKeys } }
            }
            if (byTrackArtist.size == 1) return byTrackArtist.first()
        }
        return tracks
    }

    internal fun parseReleaseYearNumber(raw: String?): Int {
        val header = formatAlbumHeaderYear(raw) ?: return 0
        return header.toIntOrNull() ?: 0
    }

    fun classifyReleaseCategory(
        albumName: String,
        albumArtistName: String = "",
        isVariousArtists: Boolean = false
    ): DetailArtistReleaseCategory {
        val normalized = albumName.trim().lowercase(Locale.US)
        val artistLower = albumArtistName.trim().lowercase(Locale.US)
        if (
            normalized.endsWith("- single") ||
            normalized.endsWith("– single") ||
            normalized.endsWith("(single)") ||
            normalized.endsWith("[single]") ||
            normalized.endsWith("（single）") ||
            normalized.endsWith(" single")
        ) {
            return DetailArtistReleaseCategory.SINGLE
        }
        if (
            normalized.endsWith("- ep") ||
            normalized.endsWith("– ep") ||
            normalized.endsWith("(ep)") ||
            normalized.endsWith("[ep]") ||
            normalized.endsWith("（ep）") ||
            normalized.endsWith(" ep")
        ) {
            return DetailArtistReleaseCategory.EP
        }
        val isVaArtist = isVariousArtists || artistLower in VARIOUS_ARTIST_NAMES
        if (isVaArtist || COMPILATION_KEYWORDS.any { it in normalized }) {
            return DetailArtistReleaseCategory.COMPILATION
        }
        return DetailArtistReleaseCategory.ALBUM
    }

    private val VARIOUS_ARTIST_NAMES = setOf(
        "various artists", "various", "v.a.", "va", "群星", "合辑", "合集"
    )

    private val COMPILATION_KEYWORDS = listOf(
        "精选", "精選", "合集", "合辑", "合輯", "金曲", "全记录", "全紀錄",
        "原声带", "原聲帶", "影视原声", "電影原聲",
        "greatest hits", "best of", "the best", "anthology", "compilation",
        "collection", "essential", "complete", "soundtrack", " ost", "(ost)", "（ost）"
    )

    fun loadAlbumDetail(
        context: Context,
        albumGuid: Long,
        albumName: String,
        artistName: String,
        currentTrackGuid: Long = 0L
    ): AlbumDetailData? {
        val dbFile = TrackCatalog.resolveDbFile(context) ?: return null
        return runCatching {
            LibrarySnapshot.open(dbFile).use { db ->
                val resolvedGuid = resolveAlbumGuid(db, albumGuid, albumName, artistName, currentTrackGuid)
                if (resolvedGuid == 0L) return@use null
                val artists = loadIdNameMap(db, "plist_artist")
                val albums = loadIdNameMap(db, "plist_album")
                val genres = loadIdNameMap(db, "plist_genre")
                val dirs = loadDirPathMap(db)
                val arts = loadLocArtMap(db)
                val playCounts = loadPlayCountMap(db)
                val albumMeta = loadAlbumMetaMap(db)

                val resolvedAlbumName = albums[resolvedGuid]?.takeIf { it.isNotBlank() } ?: albumName
                val meta = albumMeta[resolvedGuid]
                val albumArtistId = meta?.artistId ?: 0L
                val albumRawDate = meta?.rawDate

                val hostAlbumTracks = queryAlbumTracks(
                    db = db,
                    albumGuid = resolvedGuid,
                    containerType = 5,
                    containerGuid = resolvedGuid,
                    artists = artists,
                    albums = albums,
                    genres = genres,
                    dirs = dirs,
                    arts = arts,
                    playCounts = playCounts,
                    albumMeta = albumMeta
                )
                // Neutron keys albums by title only, so one host album row may contain several
                // artists' same-named albums. Keep only the album the requested track/artist belongs to.
                val tracks = pickAlbumTrackGroup(
                    populateAlbumArtistIdentities(hostAlbumTracks),
                    requestedArtist = artistName,
                    currentTrackGuid = currentTrackGuid
                )
                val resolvedArtistName = tracks.firstOrNull()?.albumArtist?.takeIf { it.isNotBlank() }
                    ?: artists[albumArtistId]?.takeIf { it.isNotBlank() }
                    ?: artistName.takeIf { it.isNotBlank() }
                    ?: tracks.firstOrNull { it.artist.isNotBlank() }?.artist.orEmpty()

                val related = LinkedHashSet<String>()
                for (name in splitArtistNames(resolvedArtistName)) related.add(name)
                for (t in tracks) {
                    for (name in splitArtistNames(t.artist)) related.add(name)
                }

                val topGenre = tracks.mapNotNull { it.genre.takeIf(String::isNotBlank) }
                    .groupingBy { it }
                    .eachCount()
                    .maxByOrNull { it.value }
                    ?.key

                val totalDuration = tracks.sumOf { it.durationMs }
                val qualityBadge = buildAlbumQualityBadge(tracks)
                val favoritedGuids = loadFavoritedTrackGuids(db, tracks)
                val comment = resolveAlbumCommentLocalOrCached(resolvedGuid, tracks)
                AlbumDetailData(
                    albumGuid = resolvedGuid,
                    albumName = resolvedAlbumName,
                    artistName = resolvedArtistName,
                    tracks = tracks,
                    relatedArtists = related.toList(),
                    genre = topGenre,
                    year = tracks.firstNotNullOfOrNull { it.albumYear?.takeIf(String::isNotBlank) }
                        ?: albumRawDate,
                    totalDurationMs = totalDuration,
                    qualitySummary = qualityBadge.summary,
                    qualityLabel = qualityBadge.label,
                    isLosslessBadge = qualityBadge.isLossless,
                    favoritedTrackGuids = favoritedGuids,
                    comment = comment
                )
            }
        }.getOrNull()
    }

    fun loadArtistDetail(
        context: Context,
        artistGuid: Long,
        artistName: String,
        currentTrackGuid: Long = 0L
    ): ArtistDetailData? {
        val dbFile = TrackCatalog.resolveDbFile(context) ?: return null
        return runCatching {
            LibrarySnapshot.open(dbFile).use { db ->
                val artists = loadIdNameMap(db, "plist_artist")
                val albums = loadIdNameMap(db, "plist_album")
                val genres = loadIdNameMap(db, "plist_genre")
                val dirs = loadDirPathMap(db)
                val arts = loadLocArtMap(db)
                val playCounts = loadPlayCountMap(db)
                val albumMeta = loadAlbumMetaMap(db)
                val vaArtistGuids = loadVaArtistGuids(db)

                val targetName = artistName.trim().ifBlank { artists[artistGuid].orEmpty().trim() }
                if (targetName.isBlank() && artistGuid == 0L) return@use null
                val targetLower = targetName.lowercase(Locale.ROOT)

                val matchedArtistIds = LinkedHashSet<Long>()
                var primaryArtistId = 0L
                if (artistGuid != 0L) {
                    matchedArtistIds.add(artistGuid)
                    primaryArtistId = artistGuid
                }
                if (targetLower.isNotEmpty()) {
                    for ((id, name) in artists) {
                        val trimmed = name.trim()
                        if (trimmed.equals(targetName, ignoreCase = true)) {
                            matchedArtistIds.add(id)
                            if (primaryArtistId == 0L) primaryArtistId = id
                        } else if (splitArtistNames(trimmed).any { it.equals(targetName, ignoreCase = true) }) {
                            matchedArtistIds.add(id)
                        }
                    }
                }
                if (matchedArtistIds.isEmpty() && currentTrackGuid != 0L) {
                    db.rawQuery(
                        "SELECT artist FROM plist_music_details WHERE guid = ? LIMIT 1",
                        arrayOf(currentTrackGuid.toString())
                    ).use { c ->
                        if (c.moveToFirst()) {
                            val id = c.getLong(0)
                            if (id != 0L) {
                                matchedArtistIds.add(id)
                                primaryArtistId = id
                            }
                        }
                    }
                }
                if (matchedArtistIds.isEmpty()) return@use null
                if (primaryArtistId == 0L) primaryArtistId = matchedArtistIds.first()

                val placeholders = matchedArtistIds.joinToString(",") { "?" }
                val args = matchedArtistIds.map { it.toString() }.toTypedArray()

                val albumIdsFromLink = HashSet<Long>()
                runCatching {
                    db.rawQuery(
                        "SELECT DISTINCT guid FROM plist_album_artist WHERE artist IN ($placeholders)",
                        args
                    ).use { c ->
                        while (c.moveToNext()) {
                            val id = c.getLong(0)
                            if (id != 0L) albumIdsFromLink.add(id)
                        }
                    }
                }
                runCatching {
                    db.rawQuery(
                        "SELECT guid FROM plist_album WHERE artist IN ($placeholders)",
                        args
                    ).use { c ->
                        while (c.moveToNext()) {
                            val id = c.getLong(0)
                            if (id != 0L) albumIdsFromLink.add(id)
                        }
                    }
                }

                val trackMap = LinkedHashMap<Long, DetailTrack>()
                val sql = buildString {
                    append(
                        """
                        SELECT guid, title, artist, album, loc, filename, COALESCE(duration, 0),
                               COALESCE(track_nr, 0), COALESCE(disc_nr, 0), COALESCE(filetime, 0),
                               COALESCE(genre, 0), format_uid, format
                        FROM plist_music_details
                        WHERE artist IN ($placeholders)
                        """.trimIndent()
                    )
                    if (albumIdsFromLink.isNotEmpty()) {
                        append(" OR album IN (${albumIdsFromLink.joinToString(",")})")
                    }
                    append(" ORDER BY COALESCE(album, 0), COALESCE(disc_nr, 0), COALESCE(track_nr, 0), LOWER(COALESCE(NULLIF(title, ''), filename))")
                }
                db.rawQuery(sql, args).use { c ->
                    while (c.moveToNext()) {
                        val guid = c.getLong(0)
                        if (guid == 0L || trackMap.containsKey(guid)) continue
                        val rowArtistId = c.getLong(2)
                        val rowAlbumId = c.getLong(3)
                        // If pulled in via album_artist on a compilation, verify either artist matches or album artist matches
                        if (rowArtistId !in matchedArtistIds && rowAlbumId !in albumIdsFromLink) continue
                        val track = readDetailTrackRow(
                            cursor = c,
                            containerType = 4,
                            containerGuid = primaryArtistId,
                            artists = artists,
                            albums = albums,
                            genres = genres,
                            dirs = dirs,
                            arts = arts,
                            playCounts = playCounts,
                            albumMeta = albumMeta
                        )
                        trackMap[guid] = track
                    }
                }
                val hostTracks = trackMap.values.toList()
                val identifiedTracks = populateAlbumArtistIdentities(hostTracks)
                val pageKeys = artistIdentityKeys(targetName)
                fun matchesPageArtist(t: DetailTrack): Boolean =
                    t.artistGuid in matchedArtistIds ||
                        artistIdentityKeys(t.artist).any { it in pageKeys }
                fun isPageAlbum(albTracks: List<DetailTrack>): Boolean {
                    if (albTracks.any(::matchesPageArtist)) return true
                    val first = albTracks.firstOrNull() ?: return false
                    val tagArtist = first.albumArtist.trim()
                    val albumArtist = tagArtist.ifEmpty {
                        artists[albumMeta[first.albumGuid]?.artistId ?: 0L].orEmpty()
                    }
                    return albumArtist.isNotBlank() && artistIdentityKeys(albumArtist).any { it in pageKeys }
                }
                // Split host album rows that mixed several artists' same-named albums, and keep
                // only the album groups that actually belong to the artist being viewed.
                val allGroups = LinkedHashMap<String, MutableList<DetailTrack>>()
                for (t in identifiedTracks) {
                    if (t.albumGuid == 0L || t.album.isBlank()) continue
                    allGroups.getOrPut(albumGroupKey(t)) { ArrayList() }.add(t)
                }
                val keptGroups = allGroups.filterValues(::isPageAlbum)
                val keptKeys = keptGroups.keys
                val tracks = identifiedTracks.filter { t ->
                    if (t.albumGuid == 0L || t.album.isBlank()) matchesPageArtist(t)
                    else albumGroupKey(t) in keptKeys
                }
                val rankedTracks = rankArtistTracks(tracks)
                val albumSummaries = keptGroups.map { (_, albTracks) ->
                    val albGuid = albTracks.first().albumGuid
                    val coverTrack = albTracks.firstOrNull { !isPan115SourcePath(it.filePath) }
                        ?: albTracks.firstOrNull { it.guid != 0L && Pan115Runtime.getCachedCoverFile(it.guid)?.exists() == true }
                        ?: albTracks.first()
                    val meta = albumMeta[albGuid]
                    val albArtistId = meta?.artistId ?: 0L
                    val resolvedAlbumArtist = albTracks.firstNotNullOfOrNull {
                        it.albumArtist.trim().takeIf(String::isNotEmpty)
                    } ?: artists[albArtistId].orEmpty()
                    val isVa = (albArtistId != 0L && albArtistId in vaArtistGuids) ||
                        resolvedAlbumArtist.lowercase(Locale.ROOT) in VARIOUS_ARTIST_NAMES
                    val albumName = albTracks.first().album
                    DetailAlbumSummary(
                        albumGuid = albGuid,
                        albumName = albumName,
                        artistName = targetName.ifBlank { albTracks.first().artist },
                        trackCount = albTracks.size,
                        totalDurationMs = albTracks.sumOf { it.durationMs },
                        coverTrackGuid = coverTrack.guid,
                        coverFilePath = coverTrack.filePath,
                        coverArtPath = coverTrack.coverPath,
                        latestFileTime = albTracks.maxOfOrNull { it.fileTime } ?: 0L,
                        year = albTracks.firstNotNullOfOrNull { it.albumYear?.takeIf(String::isNotBlank) }
                            ?: meta?.rawDate,
                        totalPlayCount = albTracks.sumOf { it.playCount.coerceAtLeast(0) },
                        releaseCategory = classifyReleaseCategory(albumName, resolvedAlbumArtist, isVa)
                    )
                }.sortedWith(
                    compareByDescending<DetailAlbumSummary> { parseReleaseYearNumber(it.year) }
                        .thenByDescending { it.latestFileTime }
                        .thenBy { it.albumName.lowercase(Locale.ROOT) }
                )

                ArtistDetailData(
                    artistGuid = primaryArtistId,
                    artistName = targetName.ifBlank { artists[primaryArtistId].orEmpty() },
                    albums = albumSummaries,
                    tracks = tracks,
                    rankedTracks = rankedTracks
                )
            }
        }.getOrNull()
    }

    private fun resolveAlbumGuid(
        db: SQLiteDatabase,
        albumGuid: Long,
        albumName: String,
        artistName: String,
        currentTrackGuid: Long
    ): Long {
        if (albumGuid != 0L) return albumGuid
        if (currentTrackGuid != 0L) {
            val fromTrack = db.rawQuery(
                "SELECT album FROM plist_music_details WHERE guid = ? LIMIT 1",
                arrayOf(currentTrackGuid.toString())
            ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            if (fromTrack != 0L) return fromTrack
        }
        val cleanAlbum = albumName.trim()
        if (cleanAlbum.isEmpty()) return 0L
        val cleanArtist = artistName.trim()
        val candidates = ArrayList<Pair<Long, String>>()
        db.rawQuery(
            """
            SELECT a.guid, COALESCE(ar.name, '')
            FROM plist_album a
            LEFT JOIN plist_artist ar ON a.artist = ar.guid
            WHERE LOWER(TRIM(a.name)) = LOWER(?)
            """.trimIndent(),
            arrayOf(cleanAlbum)
        ).use { c ->
            while (c.moveToNext()) {
                val guid = c.getLong(0)
                if (guid != 0L) candidates.add(guid to c.getString(1).orEmpty())
            }
        }
        if (candidates.isEmpty()) return 0L
        if (cleanArtist.isEmpty()) return candidates.singleOrNull()?.first ?: 0L
        val trackArtists = HashMap<Long, MutableList<String>>()
        for ((guid, _) in candidates) {
            db.rawQuery(
                """
                SELECT DISTINCT COALESCE(ar.name, '')
                FROM plist_music_details m
                LEFT JOIN plist_artist ar ON ar.guid = m.artist
                WHERE m.album = ?
                """.trimIndent(),
                arrayOf(guid.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0).orEmpty()
                    if (name.isNotBlank()) trackArtists.getOrPut(guid) { ArrayList() }.add(name)
                }
            }
        }
        return pickAlbumGuid(cleanArtist, candidates, trackArtists)
    }

    /**
     * Picks the album GUID for [artistName] among albums sharing one title.
     * Album titles repeat across artists, so a name-only fallback is only used when the title is
     * unambiguous; with several same-named albums an artist mismatch must not merge them.
     */
    internal fun pickAlbumGuid(
        artistName: String,
        candidates: List<Pair<Long, String>>,
        trackArtistsByAlbum: Map<Long, List<String>> = emptyMap()
    ): Long {
        if (candidates.isEmpty()) return 0L
        val targetKeys = artistIdentityKeys(artistName)
        if (targetKeys.isEmpty()) return candidates.singleOrNull()?.first ?: 0L
        fun matchesArtist(raw: String): Boolean = artistIdentityKeys(raw).any { it in targetKeys }
        val byAlbumArtist = candidates.filter { matchesArtist(it.second) }
        if (byAlbumArtist.size == 1) return byAlbumArtist.first().first
        if (byAlbumArtist.size > 1) {
            val narrowed = byAlbumArtist.filter { (guid, _) ->
                trackArtistsByAlbum[guid].orEmpty().any(::matchesArtist)
            }
            return narrowed.singleOrNull()?.first ?: 0L
        }
        val byTrackArtist = candidates.filter { (guid, _) ->
            trackArtistsByAlbum[guid].orEmpty().any(::matchesArtist)
        }
        if (byTrackArtist.size == 1) return byTrackArtist.first().first
        if (byTrackArtist.size > 1) return 0L
        // 同名专辑只有一张时仍可回退到专辑名；多张同名专辑不再猜测。
        return candidates.singleOrNull()?.first ?: 0L
    }

    internal fun artistIdentityKeys(raw: String): Set<String> {
        val keys = LinkedHashSet<String>()
        val full = raw.trim().lowercase(Locale.ROOT)
        if (full.isNotEmpty()) keys.add(full)
        for (part in splitArtistNames(raw)) {
            val key = part.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty()) keys.add(key)
        }
        return keys
    }

    private fun queryAlbumTracks(
        db: SQLiteDatabase,
        albumGuid: Long,
        containerType: Int,
        containerGuid: Long,
        artists: Map<Long, String>,
        albums: Map<Long, String>,
        genres: Map<Long, String>,
        dirs: Map<Long, String>,
        arts: Map<Long, String>,
        playCounts: Map<Long, Int>,
        albumMeta: Map<Long, AlbumMetaRow>
    ): List<DetailTrack> {
        val out = ArrayList<DetailTrack>()
        db.rawQuery(
            """
            SELECT guid, title, artist, album, loc, filename, COALESCE(duration, 0),
                   COALESCE(track_nr, 0), COALESCE(disc_nr, 0), COALESCE(filetime, 0),
                   COALESCE(genre, 0), format_uid, format
            FROM plist_music_details
            WHERE album = ?
            ORDER BY COALESCE(disc_nr, 0), COALESCE(track_nr, 0), LOWER(COALESCE(NULLIF(title, ''), filename)), filename
            """.trimIndent(),
            arrayOf(albumGuid.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(readDetailTrackRow(c, containerType, containerGuid, artists, albums, genres, dirs, arts, playCounts, albumMeta))
            }
        }
        return out
    }

    private fun readDetailTrackRow(
        cursor: android.database.Cursor,
        containerType: Int,
        containerGuid: Long,
        artists: Map<Long, String>,
        albums: Map<Long, String>,
        genres: Map<Long, String>,
        dirs: Map<Long, String>,
        arts: Map<Long, String>,
        playCounts: Map<Long, Int>,
        albumMeta: Map<Long, AlbumMetaRow>
    ): DetailTrack {
        val guid = cursor.getLong(0)
        val rawTitle = cursor.getString(1)
        val artistId = cursor.getLong(2)
        val albumId = cursor.getLong(3)
        val locId = cursor.getLong(4)
        val filename = cursor.getString(5)
        val rawDuration = cursor.getLong(6)
        val trackNr = cursor.getInt(7)
        val discNr = cursor.getInt(8)
        val fileTime = cursor.getLong(9)
        val genreId = cursor.getLong(10)
        val formatUid = cursor.getString(11)
        val format = cursor.getString(12)

        val dirPath = dirs[locId]
        val filePath = if (dirPath != null && filename != null) {
            TrackCatalog.joinNormalizedPath(dirPath, filename)
        } else {
            null
        }
        val title = rawTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: filename?.substringBeforeLast('.')?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Unknown Title"
        val artist = artists[artistId].orEmpty()
        val album = albums[albumId].orEmpty()
        val genre = genres[genreId].orEmpty()
        val coverPath = arts[locId]
        val mediaId = TrackCatalog.buildTrackMediaId(containerGuid, containerType, guid, locId).orEmpty()
        return DetailTrack(
            guid = guid,
            title = title,
            artist = artist,
            album = album,
            albumGuid = albumId,
            artistGuid = artistId,
            filePath = filePath,
            coverPath = coverPath,
            durationMs = normalizeDurationMs(rawDuration),
            trackNr = trackNr,
            discNr = discNr,
            fileTime = fileTime,
            genre = genre,
            formatUid = formatUid,
            format = format,
            playMediaId = mediaId,
            containerType = containerType,
            containerGuid = containerGuid,
            playCount = playCounts[guid] ?: 0,
            albumYear = albumMeta[albumId]?.rawDate
        )
    }

    private data class AlbumQualityBadge(
        val summary: String?,
        val label: String?,
        val isLossless: Boolean
    )

    private fun buildAlbumQualityBadge(tracks: List<DetailTrack>): AlbumQualityBadge {
        if (tracks.isEmpty()) return AlbumQualityBadge(null, null, false)
        val infos = tracks.mapNotNull { t ->
            val ext = t.filePath?.let { path ->
                val name = if (isRemoteTrackPath(path)) pan115DisplayName(path) else File(path).name
                name.substringAfterLast('.', "")
            }
            val parsed = AudioQualityClassifier.parseNeutronFormat(t.formatUid, t.format)
            val codec = AudioQualityClassifier.normalizeCodec(parsed.codec, ext)
            AudioQualityClassifier.classify(codec, parsed.bits, parsed.sampleRate).takeIf { it.label.isNotBlank() }
        }
        if (infos.isEmpty()) return AlbumQualityBadge(null, null, false)
        val topDetail = infos.mapNotNull { it.detail.takeIf(String::isNotBlank) }
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key
        val hasHiRes = infos.any { it.isHiRes }
        val hasLossless = infos.any { it.isLossless }
        val topLabel = when {
            infos.any { it.isHiRes && it.label == "DSD" } -> "DSD"
            hasHiRes -> "高解析度无损"
            hasLossless -> "无损"
            else -> infos.first().label
        }
        val summary = when {
            topDetail != null && topDetail != topLabel -> "$topLabel · $topDetail"
            else -> topLabel
        }
        return AlbumQualityBadge(
            summary = summary,
            label = topLabel,
            isLossless = hasHiRes || hasLossless
        )
    }

    private fun loadFavoritedTrackGuids(db: SQLiteDatabase, tracks: List<DetailTrack>): Set<Long> {
        if (tracks.isEmpty()) return emptySet()
        val guids = tracks.mapNotNull { it.guid.takeIf { id -> id != 0L } }
        if (guids.isEmpty()) return emptySet()
        val out = HashSet<Long>()
        runCatching {
            val placeholders = guids.joinToString(",") { "?" }
            val args = guids.map { it.toString() }.toTypedArray()
            db.rawQuery(
                "SELECT guid FROM rating_music WHERE user >= 4 AND guid IN ($placeholders)",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(c.getLong(0))
                }
            }
        }
        return out
    }

    private fun albumCommentCacheKey(albumGuid: Long, tracks: List<DetailTrack>): String {
        val identity = tracks.firstOrNull()?.let(::albumGroupKey).orEmpty()
        return "$albumGuid\u0000$identity"
    }

    fun resolveAlbumCommentLocalOrCached(albumGuid: Long, tracks: List<DetailTrack>): String? {
        val cacheKey = albumCommentCacheKey(albumGuid, tracks)
        albumCommentCache[cacheKey]?.let { cached ->
            if (cached.isNotEmpty()) return cached
        }
        var checkedLocal = 0
        for (t in tracks) {
            val path = t.filePath
            if (!path.isNullOrBlank() && !isRemoteTrackPath(path) && checkedLocal < 4) {
                checkedLocal++
                val file = File(path)
                val comment = EmbeddedLyricsReader.readEmbeddedComment(file)
                if (!comment.isNullOrBlank()) {
                    albumCommentCache[cacheKey] = comment
                    return comment
                }
            }
            if (t.guid != 0L && isPan115SourcePath(path)) {
                val cached115 = Pan115Runtime.getCachedComment(t.guid)
                if (!cached115.isNullOrBlank()) {
                    albumCommentCache[cacheKey] = cached115
                    return cached115
                }
            }
        }
        return null
    }

    fun fetchAlbumCommentRemote(albumGuid: Long, tracks: List<DetailTrack>): String? {
        val cacheKey = albumCommentCacheKey(albumGuid, tracks)
        albumCommentCache[cacheKey]?.takeIf { it.isNotEmpty() }?.let { return it }
        val candidates = tracks.filter { it.guid != 0L && isPan115SourcePath(it.filePath) }.take(2)
        for (track in candidates) {
            val fetched = Pan115Runtime.fetchComment(track.guid)?.takeIf { it.isNotBlank() }
            if (fetched != null) {
                albumCommentCache[cacheKey] = fetched
                return fetched
            }
        }
        return null
    }

    private fun loadIdNameMap(db: SQLiteDatabase, table: String): HashMap<Long, String> {
        val map = HashMap<Long, String>()
        runCatching {
            db.rawQuery("SELECT guid, name FROM $table", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1)?.trim()
                    if (!name.isNullOrEmpty()) map[c.getLong(0)] = name
                }
            }
        }
        return map
    }

    private fun loadDirPathMap(db: SQLiteDatabase): HashMap<Long, String> {
        val map = HashMap<Long, String>()
        runCatching {
            db.rawQuery("SELECT guid, path FROM plist_directory", null).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(1)
                    if (!path.isNullOrEmpty()) map[c.getLong(0)] = path
                }
            }
        }
        return map
    }

    private data class AlbumMetaRow(
        val artistId: Long,
        val rawDate: String?
    )

    private fun loadPlayCountMap(db: SQLiteDatabase): HashMap<Long, Int> {
        val map = HashMap<Long, Int>()
        runCatching {
            db.rawQuery("SELECT guid, COALESCE(times_play, 0) FROM plist_most_played", null).use { c ->
                while (c.moveToNext()) {
                    val count = c.getInt(1)
                    if (count > 0) map[c.getLong(0)] = count
                }
            }
        }
        return map
    }

    private fun loadAlbumMetaMap(db: SQLiteDatabase): HashMap<Long, AlbumMetaRow> {
        val map = HashMap<Long, AlbumMetaRow>()
        runCatching {
            db.rawQuery("SELECT guid, COALESCE(artist, 0), data FROM plist_album", null).use { c ->
                while (c.moveToNext()) {
                    val guid = c.getLong(0)
                    val artistId = c.getLong(1)
                    val date = c.getString(2)?.trim()?.takeIf { it.isNotEmpty() }
                    map[guid] = AlbumMetaRow(artistId, date)
                }
            }
        }
        return map
    }

    private fun loadVaArtistGuids(db: SQLiteDatabase): HashSet<Long> {
        val set = HashSet<Long>()
        runCatching {
            db.rawQuery("SELECT guid FROM plist_artist_va", null).use { c ->
                while (c.moveToNext()) {
                    val guid = c.getLong(0)
                    if (guid != 0L) set.add(guid)
                }
            }
        }
        return set
    }

    private fun loadLocArtMap(db: SQLiteDatabase): HashMap<Long, String> {
        val map = HashMap<Long, String>()
        runCatching {
            db.rawQuery("SELECT loc, path FROM plist_art", null).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(1)
                    if (!path.isNullOrEmpty()) map[c.getLong(0)] = path
                }
            }
        }
        return map
    }
}

internal object FavoriteArtistStore {
    private const val PREFS_NAME = "nlh_artist_favorites"
    private const val KEY_FAVORITES = "favorite_artists"

    fun normalizeKey(artistName: String): String =
        artistName.trim().lowercase(Locale.ROOT)

    fun getFavoriteKeys(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getStringSet(KEY_FAVORITES, null) ?: return emptySet()
        return raw.mapTo(HashSet(raw.size)) { normalizeKey(it) }.apply { remove("") }
    }

    fun isFavorited(context: Context, artistName: String): Boolean {
        val key = normalizeKey(artistName)
        return key.isNotEmpty() && key in getFavoriteKeys(context)
    }

    fun toggle(context: Context, artistName: String): Boolean {
        val key = normalizeKey(artistName)
        if (key.isEmpty()) return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = HashSet<String>(prefs.getStringSet(KEY_FAVORITES, emptySet()).orEmpty())
        val favorited = if (key in next) {
            next.remove(key)
            false
        } else {
            next.add(key)
            true
        }
        prefs.edit().putStringSet(KEY_FAVORITES, next).apply()
        return favorited
    }

    fun pinFavoritesToTop(
        items: List<LibraryBrowseItem>,
        favoriteKeys: Set<String>
    ): List<LibraryBrowseItem> {
        if (favoriteKeys.isEmpty() || items.size <= 1) return items
        val pinned = ArrayList<LibraryBrowseItem>()
        val rest = ArrayList<LibraryBrowseItem>(items.size)
        for (item in items) {
            if (item.isGroup && normalizeKey(item.title) in favoriteKeys) {
                pinned.add(item)
            } else {
                rest.add(item)
            }
        }
        if (pinned.isEmpty()) return items
        val collator = Collator.getInstance(Locale.CHINA).apply { strength = Collator.PRIMARY }
        pinned.sortWith { a, b ->
            val cmp = collator.compare(a.title.trim(), b.title.trim())
            if (cmp != 0) cmp else a.title.trim().compareTo(b.title.trim(), ignoreCase = true)
        }
        val out = ArrayList<LibraryBrowseItem>(items.size)
        out.addAll(pinned)
        out.addAll(rest)
        return out
    }
}
