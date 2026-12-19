package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Field
import java.util.Base64

import io.github.neutronlyrichook.TrackCatalog.enrichTrackDetailsFromDb
import io.github.neutronlyrichook.TrackCatalog.resolveDbFile

internal object NeutronLibraryBrowser {
    private const val TAG = "NeutronLyricHook"

    internal val PGUID_REGEX = Regex("""PGUID:(-?\d+)""")
    internal val PTYPE_REGEX = Regex("""PTYPE:(-?\d+)""")
    internal val EGUID_REGEX = Regex("""EGUID:(-?\d+)""")
    internal val TYPE_REGEX = Regex("""\bTYPE:(-?\d+)""")
    internal val GUID_REGEX = Regex("""\bGUID:(-?\d+)""")
    private val LEADING_TRACK_INDEX_REGEX = Regex("""^\s*\d+(?:\s*/\s*\d+)?\s*[-–—.]\s*""")
    private val SPACED_DASH_REGEX = Regex("""\s+[-–—]\s+""")

    private class LeafFieldCache(
        val cls: Class<*>,
        val groupField: Field?,
        val idField: Field?,
        val titleField: Field?,
        val subtitleField: Field?,
        val iconField: Field?
    )

    @Volatile
    private var leafFieldCache: LeafFieldCache? = null

    private fun fieldsFor(cls: Class<*>): LeafFieldCache {
        leafFieldCache?.let { if (it.cls === cls) return it }
        fun findField(name: String): Field? = runCatching {
            XposedHelpers.findField(cls, name)
        }.getOrNull()
        return LeafFieldCache(
            cls = cls,
            groupField = findField("group"),
            idField = findField("id"),
            titleField = findField("title"),
            subtitleField = findField("subtitle"),
            iconField = findField("icon")
        ).also { leafFieldCache = it }
    }

    internal fun parseTaggedLong(input: String, keyWithColon: String, requireWordBoundary: Boolean = false): Long? {
        val klen = keyWithColon.length
        var start = input.indexOf(keyWithColon)
        while (start >= 0) {
            val boundaryOk = !requireWordBoundary || start == 0 || !input[start - 1].let { it.isLetterOrDigit() || it == '_' }
            if (boundaryOk) {
                var i = start + klen
                val len = input.length
                if (i < len) {
                    var neg = false
                    if (input[i] == '-') {
                        neg = true
                        i++
                    }
                    val digitStart = i
                    var acc = 0L
                    while (i < len) {
                        val d = input[i] - '0'
                        if (d < 0 || d > 9) break
                        acc = acc * 10L - d
                        i++
                    }
                    if (i > digitStart) return if (neg) acc else -acc
                }
            }
            start = input.indexOf(keyWithColon, start + klen)
        }
        return null
    }

    internal fun parseTaggedInt(input: String, keyWithColon: String, requireWordBoundary: Boolean = false): Int? =
        parseTaggedLong(input, keyWithColon, requireWordBoundary)?.toInt()

    fun loadJoinOrder(context: Context, tab: QueueTab, items: List<LibraryBrowseItem>): Map<Long, Long> {
        val first = items.firstOrNull { !it.isGroup } ?: return emptyMap()
        val file = resolveDbFile(context) ?: return emptyMap()
        // plist_music has no timestamp. Its rowid follows insertion, unlike editable plorder.
        val query = when {
            tab == QueueTab.RATINGS -> "SELECT guid, auto FROM rating_music WHERE auto > 0"
            first.containerType == 19 -> "SELECT guid, timestamp FROM plist_recently_added"
            first.containerType in listOf(2, 10) ->
                "SELECT guid, rowid FROM plist_music WHERE plist = ?"
            // Folders and virtual lists have no membership of their own. Use first library insertion.
            else -> "SELECT guid, MIN(rowid) FROM plist_music GROUP BY guid"
        }
        val args = if ('?' in query) arrayOf(first.containerGuid.toString()) else null
        return runCatching {
            LibrarySnapshot.open(file).use { db ->
                db.rawQuery(query, args).use { cursor ->
                    buildMap<Long, Long> {
                        while (cursor.moveToNext()) put(cursor.getLong(0), cursor.getLong(1))
                    }
                }
            }
        }.onFailure { XposedBridge.log("$TAG: join order unavailable: $it") }.getOrDefault(emptyMap())
    }

    fun browseTabRoot(
        mpCls: Class<*>,
        context: Context?,
        tab: QueueTab,
        currentGuid: Long
    ): List<LibraryBrowseItem> {
        return when (tab) {
            QueueTab.MOST_PLAYED -> browseMostPlayed(context, currentGuid)
            QueueTab.PLAYLISTS -> {
                val folders = browseMlibPath(mpCls, context, "TOP:8,ITR:0,POS:0|", currentGuid)
                val playlists = browseMlibPath(mpCls, context, "TOP:0,ITR:0,POS:0|", currentGuid)
                    .filterNot { it.isGroup && it.containerType == 20 }
                val merged = LinkedHashMap<String, LibraryBrowseItem>(folders.size + playlists.size)
                for (item in folders) {
                    val key = if (item.isGroup) item.browsePath else item.playMediaId
                    if (key.isNotBlank()) merged[key] = item
                }
                for (item in playlists) {
                    val key = if (item.isGroup) item.browsePath else item.playMediaId
                    if (key.isNotBlank() && !merged.containsKey(key)) merged[key] = item
                }
                appendMissingPan115Sources(merged)
                val entries = if (merged.isNotEmpty()) {
                    merged.values.toList()
                } else {
                    browseMlibPath(mpCls, context, "TOP:13,ITR:0,POS:0|", currentGuid)
                }
                PlaylistRoot.build(entries)
            }
            QueueTab.RATINGS -> {
                browseMlibPath(mpCls, context, "TOP:10,ITR:0,POS:0|", currentGuid).map { item ->
                    if (item.isGroup && item.containerType == 11) {
                        val stars = item.containerGuid.toInt().coerceIn(0, 5)
                        val starLabel = if (stars in 1..5) {
                            "${"★".repeat(stars)}${"☆".repeat(5 - stars)} ($stars 星)"
                        } else if (item.title.isNotBlank()) {
                            item.title
                        } else {
                            "未评分"
                        }
                        item.copy(title = starLabel)
                    } else item
                }
            }
            QueueTab.ARTISTS -> browseMlibPath(mpCls, context, "TOP:1,ITR:0,POS:0|", currentGuid)
            QueueTab.GENRES -> browseMlibPath(mpCls, context, "TOP:4,ITR:0,POS:0|", currentGuid)
            QueueTab.ALBUMS -> browseMlibPath(mpCls, context, "TOP:3,ITR:0,POS:0|", currentGuid)
            else -> emptyList()
        }
    }

    private fun browseMostPlayed(context: Context?, currentGuid: Long): List<LibraryBrowseItem> {
        val dbFile = resolveDbFile(context) ?: return emptyList()
        return runCatching {
            LibrarySnapshot.open(dbFile).use { db ->
                val counts = linkedMapOf<Long, Long>()
                db.rawQuery(
                    "SELECT guid, times_play FROM plist_most_played WHERE times_play > 0 ORDER BY times_play DESC",
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        counts.putIfAbsent(cursor.getLong(0), cursor.getLong(1))
                    }
                }
                val details = enrichTrackDetailsFromDb(db, counts.keys.toList())
                mostPlayedItems(counts, details, currentGuid)
            }
        }.onFailure {
            XposedBridge.log("$TAG: browseMostPlayed failed: ${it.message}")
        }.getOrDefault(emptyList())
    }

    internal fun mostPlayedItems(
        counts: Map<Long, Long>,
        details: Map<Long, QueueTrackItem>,
        currentGuid: Long
    ): List<LibraryBrowseItem> = counts.mapNotNull { (guid, count) ->
        val track = details[guid] ?: return@mapNotNull null
        if (TrackCatalog.isPlaceholderTrackMeta(track.title, track.artist, track.filePath)) return@mapNotNull null
        val mediaId = TrackCatalog.buildTrackMediaId(0L, 27, guid, 0L) ?: return@mapNotNull null
        LibraryBrowseItem(
            isGroup = false,
            title = track.title,
            subtitle = track.artist,
            album = track.album,
            playCount = count,
            playMediaId = mediaId,
            guid = guid,
            containerType = 27,
            filePath = track.filePath,
            coverPath = track.coverPath,
            isCurrent = guid == currentGuid,
            durationSec = track.durationSec,
            trackNr = track.trackNr,
            discNr = track.discNr,
            fileTime = track.fileTime
        )
    }

    fun browseMlibPath(
        mpCls: Class<*>,
        context: Context?,
        parentPath: String,
        currentGuid: Long
    ): List<LibraryBrowseItem> {
        when (parentPath) {
            PlaylistRoot.ALL -> return BpmCatalog.browse(context, BpmCatalog.ALL, currentGuid)
            PlaylistRoot.CHART -> return browseMostPlayed(context, currentGuid)
        }
        parseVirtualAlbumPath(parentPath)?.let { (hostPath, artistKey) ->
            return browseMlibPath(mpCls, context, hostPath, currentGuid).filter { item ->
                !item.isGroup && browseAlbumArtistKey(item) == artistKey
            }
        }
        val rawArr = runCatching {
            XposedHelpers.callStaticMethod(mpCls, "APPMlibTreeLeaf", parentPath, "browse") as? Array<*>
        }.onFailure {
            XposedBridge.log("$TAG: APPMlibTreeLeaf browse($parentPath) failed: ${it.message}")
        }.getOrNull()
        if (rawArr == null || rawArr.isEmpty()) {
            val fallback = browsePan115DirectoryFallback(context, parentPath, currentGuid)
            if (fallback.isNotEmpty()) return fallback
            return emptyList()
        }

        val draft = ArrayList<LibraryBrowseItem>(rawArr.size)
        val leafGuids = ArrayList<Long>(rawArr.size)
        val albumGroupGuids = ArrayList<Long>()
        val artistGroupGuids = ArrayList<Long>()
        val isAlbumsRoot = parentPath.startsWith("TOP:3,") && parentPath.endsWith("|")
        val isArtistsRoot = parentPath.startsWith("TOP:1,") && parentPath.endsWith("|")
        val parentPType = parseTaggedInt(parentPath, "PTYPE:")
            ?: parseTaggedInt(parentPath, "TYPE:", requireWordBoundary = true) ?: 0
        val parentPGuid = parseTaggedLong(parentPath, "PGUID:")
            ?: parseTaggedLong(parentPath, "GUID:", requireWordBoundary = true) ?: 0L
        val pan115 = Pan115Runtime.loaded()
        val isFolderTree = parentPath.startsWith("TOP:8,")
        var cachedFields: LeafFieldCache? = null

        for (raw in rawArr) {
            if (raw == null) continue
            val fields = cachedFields?.takeIf { it.cls === raw.javaClass }
                ?: fieldsFor(raw.javaClass).also { cachedFields = it }
            val isGroup = runCatching { fields.groupField?.getBoolean(raw) ?: false }.getOrDefault(false)
            val id = runCatching { fields.idField?.get(raw) as? String }.getOrNull().orEmpty()
            val title = runCatching { fields.titleField?.get(raw) as? String }.getOrNull().orEmpty()
            val subtitle = runCatching { fields.subtitleField?.get(raw) as? String }.getOrNull().orEmpty()
            val icon = runCatching { fields.iconField?.get(raw) as? String }.getOrNull()
            if (id.isBlank()) continue

            if (isGroup) {
                val childPath = if (parentPath.endsWith("|")) "$parentPath$id" else "$parentPath;$id"
                val cType = parseTaggedInt(id, "TYPE:", requireWordBoundary = true)
                    ?: parseTaggedInt(id, "PTYPE:") ?: parentPType
                val cGuid = parseTaggedLong(id, "GUID:", requireWordBoundary = true)
                    ?: parseTaggedLong(id, "PGUID:") ?: 0L
                val remoteDir = (pan115?.resolveDisplayDirName(cGuid.takeIf { isFolderTree }, title)
                    ?: pan115?.resolveDisplayDirName(null, subtitle)
                    ?: cGuid.takeIf { isFolderTree && parentPath.endsWith('|') }?.let { pan115?.sourceDisplayName(it) })
                val isAlbumGroup = cGuid != 0L && (cType == 5 || (isAlbumsRoot && cType == 3))
                if (isAlbumGroup) albumGroupGuids.add(cGuid)
                val isArtistGroup = cGuid != 0L && (cType == 4 || isArtistsRoot)
                if (isArtistGroup) artistGroupGuids.add(cGuid)
                draft.add(
                    LibraryBrowseItem(
                        isGroup = true,
                        title = remoteDir ?: title.ifBlank { subtitle.ifBlank { id } },
                        subtitle = if (remoteDir != null && (subtitle == title || isPan115SourcePath(subtitle))) "" else subtitle,
                        browsePath = childPath,
                        containerType = cType,
                        containerGuid = cGuid,
                        iconPath = icon
                    )
                )
            } else {
                val eGuid = parseTaggedLong(id, "EGUID:") ?: 0L
                val pType = parseTaggedInt(id, "PTYPE:") ?: parentPType
                val pGuid = parseTaggedLong(id, "PGUID:") ?: parentPGuid
                val playId = "$id!$parentPath"
                if (eGuid != 0L) leafGuids.add(eGuid)
                draft.add(
                    LibraryBrowseItem(
                        isGroup = false,
                        title = title.ifBlank { "Unknown Track" },
                        subtitle = subtitle,
                        playMediaId = playId,
                        guid = eGuid,
                        containerType = pType,
                        containerGuid = pGuid,
                        iconPath = icon,
                        isCurrent = (eGuid != 0L && eGuid == currentGuid)
                    )
                )
            }
        }

        var detailMap: Map<Long, QueueTrackItem> = emptyMap()
        var albumCoverMap: Map<Long, TrackCatalog.AlbumCoverSource> = emptyMap()
        var artistStatsMap: Map<Long, TrackCatalog.ArtistStats> = emptyMap()
        if (leafGuids.isNotEmpty() || albumGroupGuids.isNotEmpty() || artistGroupGuids.isNotEmpty()) {
            val dbFile = resolveDbFile(context)
            if (dbFile != null) {
                runCatching {
                    LibrarySnapshot.open(dbFile).use { db ->
                        if (leafGuids.isNotEmpty()) detailMap = enrichTrackDetailsFromDb(db, leafGuids)
                        if (albumGroupGuids.isNotEmpty()) albumCoverMap = TrackCatalog.findAlbumCoverSources(db, albumGroupGuids)
                        if (artistGroupGuids.isNotEmpty()) artistStatsMap = TrackCatalog.findArtistStats(db, artistGroupGuids)
                    }
                }
            }
        }

        for (index in draft.indices) {
            val item = draft[index]
            if (item.isGroup) {
                val isArtistGroup = item.containerType == 4 || isArtistsRoot
                if (isArtistGroup) {
                    val artistCover = ArtistCoverIndex.findCoverPath(item.title)
                    val stats = artistStatsMap[item.containerGuid]
                    val subtitle = if (stats != null) {
                        "专辑数：${stats.albumCount}   歌曲数：${stats.trackCount}"
                    } else {
                        item.subtitle
                    }
                    if (artistCover != null || subtitle != item.subtitle) {
                        draft[index] = item.copy(
                            coverPath = artistCover ?: item.coverPath,
                            subtitle = subtitle
                        )
                    }
                } else {
                    val albumCover = albumCoverMap[item.containerGuid]
                    if (albumCover != null) {
                        draft[index] = item.copy(
                            coverTrackGuid = albumCover.trackGuid,
                            filePath = albumCover.filePath,
                            coverPath = albumCover.coverPath ?: item.iconPath?.takeIf { it.startsWith("/") }
                        )
                    }
                }
                continue
            }
            val details = detailMap[item.guid]
            if (details != null && isPan115SourcePath(details.filePath)) {
                draft[index] = item.copy(
                    title = details.title.ifBlank { "Unknown Track" }, subtitle = details.artist, album = details.album,
                    filePath = details.filePath, coverPath = details.coverPath, durationSec = details.durationSec,
                    trackNr = details.trackNr, discNr = details.discNr, fileTime = details.fileTime
                )
                continue
            }
            val artist = details?.artist?.takeIf {
                it.isNotBlank() && !it.equals("Unknown Artist", ignoreCase = true) && !isRemoteTrackPath(it)
            }
            val album = details?.album?.takeIf { it.isNotBlank() && !isRemoteTrackPath(it) }
            val rawSub = item.subtitle.takeUnless(::isRemoteTrackPath).orEmpty()
            val fallback = if (artist == null || album == null) sanitizeRawTrackSubtitle(rawSub) else null
            val fbArtist = fallback?.first.orEmpty().takeUnless(::isRemoteTrackPath).orEmpty()
            val fbAlbum = fallback?.second.orEmpty().takeUnless(::isRemoteTrackPath).orEmpty()
            draft[index] = if (details != null) {
                item.copy(
                    title = details.title.ifBlank { item.title },
                    subtitle = artist ?: fbArtist.ifBlank { details.artist.takeUnless(::isRemoteTrackPath).orEmpty() },
                    filePath = details.filePath,
                    coverPath = details.coverPath,
                    album = album ?: fbAlbum,
                    durationSec = details.durationSec,
                    trackNr = details.trackNr,
                    discNr = details.discNr,
                    fileTime = details.fileTime
                )
            } else {
                item.copy(subtitle = fbArtist, album = item.album.takeUnless(::isRemoteTrackPath).orEmpty().ifBlank { fbAlbum })
            }
        }
        return splitMixedAlbumGroups(context, draft, parentPath)
    }

    private const val VIRTUAL_ALBUM_MARKER = "\u0001NLHAA="

    private fun virtualAlbumPath(hostPath: String, artistKey: String): String {
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(artistKey.toByteArray(Charsets.UTF_8))
        return hostPath + VIRTUAL_ALBUM_MARKER + encoded
    }

    private fun parseVirtualAlbumPath(path: String): Pair<String, String>? {
        val index = path.lastIndexOf(VIRTUAL_ALBUM_MARKER)
        if (index < 0) return null
        val encoded = path.substring(index + VIRTUAL_ALBUM_MARKER.length)
        val artistKey = runCatching {
            String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
        }.getOrNull() ?: return null
        return path.substring(0, index) to artistKey
    }

    private fun browseAlbumArtistKey(item: LibraryBrowseItem): String {
        val info = AlbumIdentity.resolve(item.guid, item.filePath, item.subtitle)
        return AlbumIdentity.albumArtistKey(info.albumArtist, item.subtitle)
    }

    private data class AlbumPart(
        val artistKey: String,
        val artistName: String,
        val trackArtistKeys: Set<String>,
        val coverGuid: Long,
        val coverFilePath: String?,
        val coverPath: String?
    )

    /**
     * Neutron groups albums by title only, so one host album entry can contain several artists'
     * same-named albums. Split such entries by each track's ALBUMARTIST tag so the library browser
     * shows separate albums, and scope album pages opened from an artist to that artist's album.
     */
    private fun splitMixedAlbumGroups(
        context: Context?,
        items: List<LibraryBrowseItem>,
        parentPath: String
    ): List<LibraryBrowseItem> {
        if (items.none { it.isGroup && it.containerGuid != 0L }) return items
        val dbFile = resolveDbFile(context) ?: return items
        return runCatching {
            LibrarySnapshot.open(dbFile).use { db ->
                val wanted = items.asSequence().filter { it.isGroup && it.containerGuid != 0L }
                    .map { it.containerGuid }.distinct().toList()
                if (wanted.isEmpty()) return@use items
                val mixed = HashSet<Long>()
                for (chunk in wanted.chunked(400)) {
                    val placeholders = chunk.joinToString(",") { "?" }
                    val args = chunk.map(Long::toString).toTypedArray()
                    db.rawQuery(
                        "SELECT album, COUNT(DISTINCT artist) AS artist_count FROM plist_music_details " +
                            "WHERE guid <> 0 AND album IN ($placeholders) GROUP BY album HAVING artist_count > 1",
                        args
                    ).use { c -> while (c.moveToNext()) mixed.add(c.getLong(0)) }
                }
                if (mixed.isEmpty()) return@use items
                val mixedGuids = wanted.filter { it in mixed }
                val tracksByAlbum = HashMap<Long, MutableList<Long>>()
                for (chunk in mixedGuids.chunked(400)) {
                    val placeholders = chunk.joinToString(",") { "?" }
                    val args = chunk.map(Long::toString).toTypedArray()
                    db.rawQuery(
                        "SELECT guid, album FROM plist_music_details " +
                            "WHERE guid <> 0 AND album IN ($placeholders) " +
                            "ORDER BY album, COALESCE(disc_nr, 0), COALESCE(track_nr, 0), " +
                            "LOWER(COALESCE(NULLIF(title, ''), filename))",
                        args
                    ).use { c ->
                        while (c.moveToNext()) {
                            tracksByAlbum.getOrPut(c.getLong(1)) { ArrayList() }.add(c.getLong(0))
                        }
                    }
                }
                val detailMap = enrichTrackDetailsFromDb(db, tracksByAlbum.values.flatten())
                val parentArtistName = findParentArtistName(db, parentPath)
                val parentKeys = if (parentArtistName.isBlank()) emptySet()
                    else MediaDetailRepository.artistIdentityKeys(parentArtistName)
                val partsByAlbum = HashMap<Long, List<AlbumPart>>()
                for ((albumGuid, guids) in tracksByAlbum) {
                    val groups = LinkedHashMap<String, MutableList<QueueTrackItem>>()
                    for (guid in guids) {
                        val detail = detailMap[guid] ?: continue
                        val info = AlbumIdentity.resolve(guid, detail.filePath, detail.artist)
                        val key = AlbumIdentity.albumArtistKey(info.albumArtist, detail.artist)
                        groups.getOrPut(key) { ArrayList() }.add(detail)
                    }
                    if (groups.size <= 1) continue
                    var parts = groups.map { (key, list) ->
                        val first = list.first()
                        val displayRaw = AlbumIdentity.resolve(first.guid, first.filePath, first.artist).albumArtist
                        val trackArtistKeys = HashSet<String>()
                        for (t in list) MediaDetailRepository.artistIdentityKeys(t.artist).forEach(trackArtistKeys::add)
                        AlbumPart(
                            artistKey = key,
                            artistName = displayRaw.ifBlank { first.artist },
                            trackArtistKeys = trackArtistKeys,
                            coverGuid = first.guid,
                            coverFilePath = first.filePath,
                            coverPath = first.coverPath
                        )
                    }
                    if (parentKeys.isNotEmpty()) {
                        val matching = parts.filter { part ->
                            MediaDetailRepository.artistIdentityKeys(part.artistName).any { it in parentKeys } ||
                                part.trackArtistKeys.any { it in parentKeys }
                        }
                        if (matching.isNotEmpty()) parts = matching
                    }
                    partsByAlbum[albumGuid] = parts
                }
                if (partsByAlbum.isEmpty()) return@use items
                XposedBridge.log("$TAG: split mixed album rows=${partsByAlbum.size} parent=${parentPath.take(96)}")
                val output = ArrayList<LibraryBrowseItem>(items.size + partsByAlbum.size)
                for (item in items) {
                    val parts = if (item.isGroup) partsByAlbum[item.containerGuid] else null
                    if (parts.isNullOrEmpty()) {
                        output.add(item)
                        continue
                    }
                    for (part in parts) {
                        output.add(
                            item.copy(
                                subtitle = part.artistName.ifBlank { item.subtitle },
                                browsePath = virtualAlbumPath(item.browsePath, part.artistKey),
                                coverTrackGuid = part.coverGuid.takeIf { it != 0L } ?: item.coverTrackGuid,
                                filePath = part.coverFilePath ?: item.filePath,
                                coverPath = part.coverPath ?: item.coverPath
                            )
                        )
                    }
                }
                output
            }
        }.getOrDefault(items)
    }

    private fun findParentArtistName(db: SQLiteDatabase, parentPath: String): String {
        val segments = parentPath.split('|', ';').map { it.trim() }.filter { it.isNotEmpty() }
        for (segment in segments.asReversed()) {
            val type = parseTaggedInt(segment, "PTYPE:")
                ?: parseTaggedInt(segment, "TYPE:", requireWordBoundary = true) ?: continue
            if (type != 4) continue
            val guid = parseTaggedLong(segment, "PGUID:")
                ?: parseTaggedLong(segment, "GUID:", requireWordBoundary = true) ?: 0L
            if (guid == 0L) continue
            db.rawQuery("SELECT name FROM plist_artist WHERE guid = ? LIMIT 1", arrayOf(guid.toString())).use { c ->
                if (c.moveToFirst()) return c.getString(0).orEmpty()
            }
        }
        return ""
    }

    private fun appendMissingPan115Sources(merged: LinkedHashMap<String, LibraryBrowseItem>) {
        val state = Pan115Runtime.loaded() ?: return
        val sources = runCatching { state.db.sources() }.getOrNull().orEmpty()
        if (sources.isEmpty()) return
        val existingGuids = merged.values.filter { it.isGroup }.map { it.containerGuid }
        for (source in sources) {
            val rootDir = runCatching { state.db.dir(source.id, source.rootCid) }.getOrNull() ?: continue
            val present = existingGuids.any {
                containerGuidsMatch(it, source.id.toLong()) || containerGuidsMatch(it, rootDir.guid)
            }
            if (!present) {
                val path = "TOP:8,ITR:0,POS:0|TYPE:9,GUID:${rootDir.guid}"
                merged[path] = LibraryBrowseItem(
                    isGroup = true,
                    title = state.resolveDisplayDirName(rootDir.guid, rootDir.route) ?: source.name.ifBlank { "115 网盘" },
                    subtitle = "115 网盘",
                    browsePath = path,
                    containerType = 9,
                    containerGuid = rootDir.guid
                )
            }
        }
    }

    private fun browsePan115DirectoryFallback(
        context: Context?,
        parentPath: String,
        currentGuid: Long
    ): List<LibraryBrowseItem> {
        if (!parentPath.startsWith("TOP:8,")) return emptyList()
        val lastSeg = parentPath.substringAfter('|', "").substringAfterLast(';')
        val dirGuid = parseTaggedLong(lastSeg, "GUID:", requireWordBoundary = true) ?: return emptyList()
        if (dirGuid == 0L) return emptyList()
        val dbFile = resolveDbFile(context) ?: return emptyList()
        return runCatching {
            LibrarySnapshot.open(dbFile).use { db ->
                val isPan115Dir = db.rawQuery(
                    "SELECT path FROM plist_directory WHERE guid = ? LIMIT 1",
                    arrayOf(dirGuid.toString())
                ).use { c -> c.moveToFirst() && isPan115SourcePath(c.getString(0)) }
                if (!isPan115Dir) return@use emptyList()

                val items = ArrayList<LibraryBrowseItem>()
                db.rawQuery(
                    "SELECT guid, path FROM plist_directory WHERE parent = ? AND guid <> ? ORDER BY path",
                    arrayOf(dirGuid.toString(), dirGuid.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val childGuid = c.getLong(0)
                        val childPath = c.getString(1).orEmpty()
                        val name = Pan115Runtime.loaded()?.resolveDisplayDirName(childGuid, childPath)
                            ?: pan115DirectoryDisplayName(childPath) { null }
                        items.add(
                            LibraryBrowseItem(
                                isGroup = true,
                                title = name ?: "文件夹",
                                browsePath = "$parentPath;TYPE:9,GUID:$childGuid",
                                containerType = 9,
                                containerGuid = childGuid
                            )
                        )
                    }
                }
                val trackGuids = ArrayList<Long>()
                db.rawQuery(
                    "SELECT guid FROM plist_music_details WHERE loc = ? ORDER BY COALESCE(disc_nr, 0), COALESCE(track_nr, 0), filename",
                    arrayOf(dirGuid.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val g = c.getLong(0)
                        if (g != 0L) trackGuids.add(g)
                    }
                }
                if (trackGuids.isNotEmpty()) {
                    val details = enrichTrackDetailsFromDb(db, trackGuids)
                    for (g in trackGuids) {
                        val d = details[g] ?: continue
                        val playId = TrackCatalog.buildTrackMediaId(dirGuid, 9, g, dirGuid) ?: continue
                        items.add(
                            LibraryBrowseItem(
                                isGroup = false,
                                title = d.title,
                                subtitle = d.artist,
                                album = d.album,
                                playMediaId = playId,
                                guid = g,
                                containerType = 9,
                                containerGuid = dirGuid,
                                filePath = d.filePath,
                                coverPath = d.coverPath,
                                isCurrent = (g == currentGuid),
                                durationSec = d.durationSec,
                                trackNr = d.trackNr,
                                discNr = d.discNr,
                                fileTime = d.fileTime
                            )
                        )
                    }
                }
                items
            }
        }.getOrDefault(emptyList())
    }

    internal fun sanitizeRawTrackSubtitle(raw: String): Pair<String, String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "" to ""
        val hadLeadingIndex = LEADING_TRACK_INDEX_REGEX.containsMatchIn(trimmed)
        val cleaned = trimmed.replaceFirst(LEADING_TRACK_INDEX_REGEX, "").trim()
        if (cleaned.isEmpty()) return "" to ""

        val spacedParts = cleaned.split(SPACED_DASH_REGEX)
        if (spacedParts.size >= 2) {
            val artist = spacedParts[0].trim()
            val album = spacedParts.drop(1).joinToString(" - ").trim()
            return artist to album
        }
        if (hadLeadingIndex && cleaned.contains('-')) {
            val tightParts = cleaned.split('-', limit = 2)
            if (tightParts.size == 2) {
                return tightParts[0].trim() to tightParts[1].trim()
            }
        }
        return cleaned to ""
    }

    internal fun formatTrackSubtitle(artist: String, album: String): String {
        val cleanArtist = artist.trim().takeUnless { it.equals("Unknown Artist", ignoreCase = true) }.orEmpty()
        val cleanAlbum = album.trim()
        return when {
            cleanArtist.isNotEmpty() && cleanAlbum.isNotEmpty() && !cleanAlbum.equals(cleanArtist, ignoreCase = true) ->
                "$cleanArtist · $cleanAlbum"
            cleanArtist.isNotEmpty() -> cleanArtist
            cleanAlbum.isNotEmpty() -> cleanAlbum
            else -> "Unknown Artist"
        }
    }

    private val ZERO_GUID_CONTAINER_TYPES = setOf(6, 11, 19, 20, 27)
    private val SINGLETON_VIRTUAL_TYPES = setOf(6, 19, 20, 27)

    private fun guidSignVariants(guid: Long): List<Long> {
        if (guid == 0L) return listOf(0L)
        val alternate = when {
            guid in 0x8000_0000L..0xFFFF_FFFFL -> guid.toInt().toLong()
            guid in Int.MIN_VALUE.toLong()..-1L -> guid and 0xFFFF_FFFFL
            else -> null
        }
        return if (alternate != null && alternate != guid) listOf(guid, alternate) else listOf(guid)
    }

    /**
     * 中子为每个容器保存了上次播放记录（plist_progress.data 的 EGUID）。
     * 返回的 GUID 必须仍存在于 [loaded] 中，避免文件夹移动/歌曲删除后跳到失效条目。
     */
    internal fun readContainerLastPlayedGuid(
        context: Context?,
        containerType: Int,
        containerGuid: Long,
        loaded: List<LibraryBrowseItem>
    ): Long {
        val trackGuids = HashSet<Long>(loaded.size)
        var firstLeaf: LibraryBrowseItem? = null
        for (item in loaded) {
            if (!item.isGroup && item.guid != 0L) {
                trackGuids.add(item.guid)
                if (firstLeaf == null) firstLeaf = item
            }
        }
        if (trackGuids.isEmpty()) return 0L

        fun isValidKey(type: Int, guid: Long): Boolean =
            type > 0 && (guid != 0L || type in ZERO_GUID_CONTAINER_TYPES)

        val primaryKeys = ArrayList<Pair<Int, Long>>(2)
        firstLeaf?.let { leaf ->
            if (isValidKey(leaf.containerType, leaf.containerGuid)) {
                primaryKeys.add(leaf.containerType to leaf.containerGuid)
            }
        }
        if (isValidKey(containerType, containerGuid) &&
            primaryKeys.none { it.first == containerType && containerGuidsMatch(it.second, containerGuid) }
        ) {
            primaryKeys.add(containerType to containerGuid)
        }
        if (primaryKeys.isEmpty()) return 0L

        val dbFile = resolveDbFile(context) ?: return 0L
        return runCatching {
            LibrarySnapshot.open(dbFile).use { db ->
                fun queryByTypeAndGuids(type: Int, guids: List<Long>): Pair<Boolean, Long> {
                    val variants = guids.distinct().flatMap { guidSignVariants(it) }.distinct()
                    if (variants.isEmpty()) return false to 0L
                    val placeholders = variants.joinToString(",") { "?" }
                    val args = Array(variants.size + 1) { index ->
                        if (index == 0) type.toString() else variants[index - 1].toString()
                    }
                    var hadRow = false
                    db.rawQuery(
                        "SELECT data FROM plist_progress WHERE type = ? AND guid IN ($placeholders) " +
                            "ORDER BY rowid DESC",
                        args
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            hadRow = true
                            val lastGuid = parseTaggedLong(
                                cursor.getString(0).orEmpty(), "EGUID:", requireWordBoundary = true
                            ) ?: 0L
                            if (lastGuid != 0L && lastGuid in trackGuids) return true to lastGuid
                        }
                    }
                    return hadRow to 0L
                }

                var foundDirectRow = false
                // P1/P2：叶子或分组自身的容器记录。
                for ((type, guid) in primaryKeys) {
                    val (hadRow, matched) = queryByTypeAndGuids(type, listOf(guid))
                    if (matched != 0L) return@use matched
                    foundDirectRow = foundDirectRow || hadRow
                }
                // P3：type 9/10 可表示同一容器。
                for ((type, guid) in primaryKeys) {
                    if (type !in 9..10 || guid == 0L) continue
                    val peerType = if (type == 9) 10 else 9
                    if (primaryKeys.any { it.first == peerType && containerGuidsMatch(it.second, guid) }) continue
                    val (hadRow, matched) = queryByTypeAndGuids(peerType, listOf(guid))
                    if (matched != 0L) return@use matched
                    foundDirectRow = foundDirectRow || hadRow
                }
                // P4：最近添加/播放次数最多等虚拟列表的 GUID 可能为 0，按类型兜底（评分 11 除外）。
                for (type in primaryKeys.map { it.first }.distinct()) {
                    if (type !in SINGLETON_VIRTUAL_TYPES) continue
                    var virtualMatch = 0L
                    db.rawQuery(
                        "SELECT data FROM plist_progress WHERE type = ? ORDER BY rowid DESC",
                        arrayOf(type.toString())
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            foundDirectRow = true
                            val lastGuid = parseTaggedLong(
                                cursor.getString(0).orEmpty(), "EGUID:", requireWordBoundary = true
                            ) ?: 0L
                            if (lastGuid != 0L && lastGuid in trackGuids) {
                                virtualMatch = lastGuid
                                break
                            }
                        }
                    }
                    if (virtualMatch != 0L) return@use virtualMatch
                }
                // P5：仅当没有直接记录时，才在源目录与源歌单之间做一次映射。
                if (!foundDirectRow) {
                    for ((type, guid) in primaryKeys) {
                        if (type !in 9..10 || guid == 0L) continue
                        val variants = guidSignVariants(guid)
                        val placeholders = variants.joinToString(",") { "?" }
                        val args = variants.map { it.toString() }.toTypedArray()
                        val bridged = if (type == 10) {
                            val roots = ArrayList<Long>(2)
                            db.rawQuery(
                                "SELECT guid FROM plist_directory_top_level WHERE plist IN ($placeholders) LIMIT 2",
                                args
                            ).use { cursor -> while (cursor.moveToNext()) roots.add(cursor.getLong(0)) }
                            roots.singleOrNull()?.let { 9 to it }
                        } else {
                            val plist = db.rawQuery(
                                "SELECT plist FROM plist_directory_top_level WHERE guid IN ($placeholders) LIMIT 1",
                                args
                            ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }
                            if (plist != 0L) 10 to plist else null
                        }
                        if (bridged != null) {
                            val (_, matched) = queryByTypeAndGuids(bridged.first, listOf(bridged.second))
                            if (matched != 0L) return@use matched
                        }
                    }
                }
                0L
            }
        }.getOrDefault(0L)
    }

    // --- “歌单”页自动定位正在播放歌曲 ------------------------------------------------

    private const val MAX_PLAYLIST_DRILL_DEPTH = 8
    private const val MAX_PLAYLIST_BROWSE_CALLS = 10
    private const val MAX_PLAYLIST_CHILD_TRIES = 3
    private const val MAX_PLAYLIST_ROOT_TRIES = 3

    private class PlaylistLocateBudget {
        var browseCalls = 0
        val visitedPaths = HashSet<String>(16)
    }

    /** 中子新旧曲库副本可能以有符号/无符号 32 位形式保存同一个较小 GUID。 */
    internal fun containerGuidsMatch(a: Long, b: Long): Boolean {
        if (a == 0L || b == 0L) return false
        if (a == b) return true
        val aSmall = a in 1L..0xFFFF_FFFFL
        val bSmall = b in 1L..0xFFFF_FFFFL
        return (aSmall && a.toInt().toLong() == b) || (bSmall && b.toInt().toLong() == a)
    }

    internal fun resolvePlaylistTrackChain(
        mpCls: Class<*>,
        context: Context?,
        targetGuid: Long,
        liveActiveType: Int,
        liveActiveGuid: Long,
        cachedRootItems: List<LibraryBrowseItem>?,
        isCancelled: () -> Boolean
    ): PlaylistLocateResult {
        if (targetGuid == 0L) return PlaylistLocateResult(false, emptyList(), null)
        val budget = PlaylistLocateBudget()
        val rootItems = if (cachedRootItems != null) {
            cachedRootItems
        } else {
            budget.browseCalls++
            browseTabRoot(mpCls, context, QueueTab.PLAYLISTS, targetGuid)
        }
        val rootLevel = browseLevelOf(QueueTab.PLAYLISTS.label, null, rootItems)
        if (rootItems.isEmpty() || isCancelled()) {
            return PlaylistLocateResult(false, emptyList(), rootLevel)
        }
        if (rootItems.any { !it.isGroup && it.guid == targetGuid }) {
            return PlaylistLocateResult(true, listOf(rootLevel), rootLevel)
        }

        val hint = queryPlaylistLocateHint(context, targetGuid, liveActiveType, liveActiveGuid)
        val rootCandidates = rankRootCandidates(rootItems, hint)
        for (index in rootCandidates) {
            if (isCancelled() || budget.browseCalls >= MAX_PLAYLIST_BROWSE_CALLS) break
            val group = rootItems[index]
            if (group.browsePath.isBlank() || !budget.visitedPaths.add(group.browsePath)) continue
            val tail = drillPlaylistGroup(
                mpCls, context, group, hint, targetGuid, budget, 0, isCancelled
            ) ?: continue
            val levels = ArrayList<BrowseLevel>(tail.size + 1)
            levels.add(rootLevel.copy(scrollIndex = index))
            levels.addAll(tail)
            return PlaylistLocateResult(true, levels, rootLevel)
        }
        return PlaylistLocateResult(false, emptyList(), rootLevel)
    }

    private fun drillPlaylistGroup(
        mpCls: Class<*>,
        context: Context?,
        group: LibraryBrowseItem,
        hint: PlaylistLocateHint,
        targetGuid: Long,
        budget: PlaylistLocateBudget,
        depth: Int,
        isCancelled: () -> Boolean
    ): List<BrowseLevel>? {
        if (depth >= MAX_PLAYLIST_DRILL_DEPTH ||
            budget.browseCalls >= MAX_PLAYLIST_BROWSE_CALLS ||
            isCancelled()
        ) return null
        budget.browseCalls++
        val items = browseMlibPath(mpCls, context, group.browsePath, targetGuid)
        if (isCancelled()) return null
        val level = browseLevelOf(group.title, group.browsePath, items)
        if (items.any { !it.isGroup && it.guid == targetGuid }) return listOf(level)

        for (index in rankChildCandidates(items, hint)) {
            if (budget.browseCalls >= MAX_PLAYLIST_BROWSE_CALLS || isCancelled()) break
            val child = items[index]
            if (child.browsePath.isBlank() || !budget.visitedPaths.add(child.browsePath)) continue
            val tail = drillPlaylistGroup(
                mpCls, context, child, hint, targetGuid, budget, depth + 1, isCancelled
            ) ?: continue
            val levels = ArrayList<BrowseLevel>(tail.size + 1)
            levels.add(level.copy(scrollIndex = index))
            levels.addAll(tail)
            return levels
        }
        return null
    }

    private fun browseLevelOf(
        title: String,
        path: String?,
        items: List<LibraryBrowseItem>
    ): BrowseLevel = BrowseLevel(
        title = title,
        path = path,
        items = items,
        hasTracks = items.any { !it.isGroup },
        allTracks = items.isNotEmpty() && items.none { it.isGroup }
    )

    private fun rankRootCandidates(
        items: List<LibraryBrowseItem>,
        hint: PlaylistLocateHint
    ): List<Int> {
        val ranked = ArrayList<Pair<Int, Int>>(items.size)
        for ((index, item) in items.withIndex()) {
            if (!item.isGroup || item.browsePath.isBlank() || item.browsePath == PlaylistRoot.MEMORIES) continue
            val guid = item.containerGuid
            val typeMatch = hint.liveType > 0 && item.containerType == hint.liveType
            val exactLive = hint.liveGuid != 0L && containerGuidsMatch(guid, hint.liveGuid) &&
                (hint.liveType <= 0 || typeMatch)
            // “最近添加”等虚拟列表的 GUID 只表示列表本身，优先按类型命中活跃容器。
            val virtualLive = (hint.liveType in 19..27 || hint.liveType == 6) && typeMatch
            val score = when {
                exactLive || virtualLive -> 0
                guid != 0L && (hint.dirChainGuids.any { containerGuidsMatch(guid, it) } ||
                    hint.sourceRootGuids.any { containerGuidsMatch(guid, it) } ||
                    hint.sourcePlistGuids.any { containerGuidsMatch(guid, it) }) -> 1
                guid != 0L && hint.userPlaylistGuids.any { containerGuidsMatch(guid, it) } -> 2
                matchesAnyName(item.title, hint.sourceNames) -> 3
                matchesAnyName(item.title, hint.rootPathNames) -> 3
                else -> Int.MAX_VALUE
            }
            if (score != Int.MAX_VALUE) ranked.add(score to index)
        }
        ranked.sortWith(compareBy({ it.first }, { it.second }))
        return ranked.take(MAX_PLAYLIST_ROOT_TRIES).map { it.second }
    }

    private fun rankChildCandidates(
        items: List<LibraryBrowseItem>,
        hint: PlaylistLocateHint
    ): List<Int> {
        val ranked = ArrayList<Pair<Int, Int>>(items.size)
        for ((index, item) in items.withIndex()) {
            if (!item.isGroup || item.browsePath.isBlank()) continue
            val guid = item.containerGuid
            val score = when {
                guid != 0L && (hint.dirChainGuids.any { containerGuidsMatch(guid, it) } ||
                    hint.sourceRootGuids.any { containerGuidsMatch(guid, it) } ||
                    hint.sourcePlistGuids.any { containerGuidsMatch(guid, it) } ||
                    (hint.liveGuid != 0L && containerGuidsMatch(guid, hint.liveGuid))) -> 0
                hint.isCue && hint.cueStem.isNotBlank() &&
                    item.title.contains(hint.cueStem, ignoreCase = true) -> 1
                matchesAnyName(item.title, hint.dirChainNames) -> 1
                hint.liveType in 19..27 && item.containerType == hint.liveType -> 2
                guid != 0L -> 3
                else -> 4
            }
            ranked.add(score to index)
        }
        ranked.sortWith(compareBy({ it.first }, { it.second }))
        return ranked.take(MAX_PLAYLIST_CHILD_TRIES).map { it.second }
    }

    private fun matchesAnyName(title: String, names: List<String>): Boolean {
        val value = title.trim()
        if (value.length < 2) return false
        return names.any { name ->
            name.length >= 2 && (value.equals(name, ignoreCase = true) || value.contains(name, ignoreCase = true))
        }
    }

    private fun pathName(path: String): String {
        val trimmed = path.trim().trimEnd('/', '\\')
        if (trimmed.isEmpty()) return ""
        val index = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
        return if (index >= 0) trimmed.substring(index + 1) else trimmed
    }

    private fun queryPlaylistLocateHint(
        context: Context?,
        targetGuid: Long,
        liveType: Int,
        liveGuid: Long
    ): PlaylistLocateHint {
        val empty = PlaylistLocateHint(
            targetGuid = targetGuid,
            liveType = liveType,
            liveGuid = liveGuid,
            leafDirGuid = 0L,
            isCue = false,
            cueStem = "",
            dirChainGuids = emptyList(),
            dirChainNames = emptyList(),
            sourcePlistGuids = emptySet(),
            sourceRootGuids = emptySet(),
            sourceNames = emptyList(),
            rootPathNames = emptyList(),
            userPlaylistGuids = emptySet()
        )
        val dbFile = resolveDbFile(context) ?: return empty
        return runCatching {
            LibrarySnapshot.open(dbFile).use { db ->
                var loc = 0L
                var filename = ""
                var isCue = false
                db.rawQuery(
                    "SELECT loc, filename, COALESCE(cue, 0) FROM plist_music_details WHERE guid = ? LIMIT 1",
                    arrayOf(targetGuid.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        loc = cursor.getLong(0)
                        filename = cursor.getString(1).orEmpty()
                        isCue = cursor.getInt(2) != 0
                    }
                }

                val memberPlists = LinkedHashSet<Long>()
                db.rawQuery(
                    "SELECT plist FROM plist_music WHERE guid = ?",
                    arrayOf(targetGuid.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val plist = cursor.getLong(0)
                        if (plist != 0L) memberPlists.add(plist)
                    }
                }

                val pan115 = Pan115Runtime.loaded()
                val dirChainGuids = ArrayList<Long>()
                val dirChainNames = ArrayList<String>()
                var current = loc
                var guard = 0
                while (current != 0L && guard < 32) {
                    guard++
                    var parent = 0L
                    var path = ""
                    db.rawQuery(
                        "SELECT parent, path FROM plist_directory WHERE guid = ? LIMIT 1",
                        arrayOf(current.toString())
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            parent = cursor.getLong(0)
                            path = cursor.getString(1).orEmpty()
                        }
                    }
                    dirChainGuids.add(current)
                    val name = pan115?.resolveDisplayDirName(current, path)
                        ?: if (isPan115SourcePath(path)) pan115DirectoryDisplayName(path) { null }.orEmpty() else pathName(path)
                    if (name.isNotBlank()) dirChainNames.add(name)
                    if (parent == 0L || parent == current) break
                    current = parent
                }

                val sourcePlists = LinkedHashSet<Long>()
                val sourceRoots = LinkedHashSet<Long>()
                val sourceNames = ArrayList<String>()
                val rootPathNames = ArrayList<String>()
                val allSourcePlists = HashSet<Long>()
                db.rawQuery(
                    "SELECT p.guid, p.name, root.guid, root.path " +
                        "FROM plist p JOIN plist_directory_top_level root ON root.plist = p.guid",
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val plist = cursor.getLong(0)
                        val root = cursor.getLong(2)
                        allSourcePlists.add(plist)
                        if (plist !in memberPlists && dirChainGuids.none { containerGuidsMatch(it, root) }) continue
                        val path = cursor.getString(3).orEmpty()
                        val name = cursor.getString(1).orEmpty()
                        sourcePlists.add(plist)
                        sourceRoots.add(root)
                        sourceNames.add(name)
                        rootPathNames.add(pan115?.resolveDisplayDirName(root, path)
                            ?: if (isPan115SourcePath(path)) name else pathName(path))
                    }
                }

                PlaylistLocateHint(
                    targetGuid = targetGuid,
                    liveType = liveType,
                    liveGuid = liveGuid,
                    leafDirGuid = loc,
                    isCue = isCue,
                    cueStem = filename.substringBeforeLast('.').trim(),
                    dirChainGuids = dirChainGuids,
                    dirChainNames = dirChainNames,
                    sourcePlistGuids = sourcePlists,
                    sourceRootGuids = sourceRoots,
                    sourceNames = sourceNames.filter { it.isNotBlank() },
                    rootPathNames = rootPathNames.filter { it.isNotBlank() },
                    userPlaylistGuids = memberPlists.filterNot { allSourcePlists.contains(it) }.toSet()
                )
            }
        }.getOrDefault(empty)
    }
}

internal data class PlaylistLocateHint(
    val targetGuid: Long,
    val liveType: Int,
    val liveGuid: Long,
    val leafDirGuid: Long,
    val isCue: Boolean,
    val cueStem: String,
    val dirChainGuids: List<Long>,
    val dirChainNames: List<String>,
    val sourcePlistGuids: Set<Long>,
    val sourceRootGuids: Set<Long>,
    val sourceNames: List<String>,
    val rootPathNames: List<String>,
    val userPlaylistGuids: Set<Long>
)

internal data class PlaylistLocateResult(
    val found: Boolean,
    val levels: List<BrowseLevel>,
    val rootLevel: BrowseLevel?
)
