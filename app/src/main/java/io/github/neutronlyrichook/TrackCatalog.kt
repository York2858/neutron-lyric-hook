package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.system.Os
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal object TrackCatalog {
    private const val TAG = "NeutronLyricHook"

    private const val NEUTRON_DB_PATH = "/storage/emulated/0/NeutronMP/neutronmp.db"

    private class DbLookupTables(
        val loadedAtMs: Long,
        val artists: HashMap<Long, String>,
        val albums: HashMap<Long, String>,
        val dirs: HashMap<Long, String>,
        val arts: HashMap<Long, String>
    )

    private const val LOOKUP_CACHE_TTL_MS = 5 * 60_000L
    private const val MAX_TRACK_DETAIL_CACHE = 120_000

    private val dbLookupLock = Any()
    @Volatile
    private var cachedLookupTables: DbLookupTables? = null
    val trackDetailCache = ConcurrentHashMap<Long, QueueTrackItem>()
    private val trackDetailCount = AtomicInteger(0)

    fun invalidate() {
        synchronized(dbLookupLock) {
            cachedLookupTables = null
            trackDetailCache.clear()
            trackDetailCount.set(0)
        }
        ArtistCoverIndex.invalidate()
    }

    @Volatile private var openDatabaseHandle: Pair<String, File>? = null

    private fun activeDatabase(): File? {
        fun databaseAt(fd: String): File? {
            val path = runCatching { Os.readlink(fd) }.getOrNull() ?: return null
            if (!path.endsWith("/NeutronMP/neutronmp.db")) return null
            return File(path)
        }
        openDatabaseHandle?.let { (fd, file) -> if (databaseAt(fd) == file) return file }
        val handles = File("/proc/self/fd").listFiles() ?: return null
        for (fd in handles) {
            val file = databaseAt(fd.path) ?: continue
            openDatabaseHandle = fd.path to file
            return file
        }
        return null
    }

    fun resolveDbFile(context: Context?): File? {
        val candidates = ArrayList<File>(3)
        if (context != null) {
            candidates.add(File(context.filesDir, "NeutronMP/neutronmp.db"))
        }
        candidates.add(File("/data/data/com.neutroncode.mp/files/NeutronMP/neutronmp.db"))
        candidates.add(File(NEUTRON_DB_PATH))
        // After moving the library both copies may exist, even with identical
        // sizes. Follow the database the host has opened, not the stale backup.
        if (candidates.last().isFile && candidates.dropLast(1).any { it.isFile }) {
            activeDatabase()?.let { return it }
        }
        return candidates.firstOrNull { it.isFile }
    }

    fun readLibraryScanScope(
        context: Context?,
        sourceRootPath: String?,
        tracks: List<LibraryBrowseItem>
    ): LibraryScanScope? {
        val dbFile = resolveDbFile(context) ?: return null
        return runCatching {
            LibrarySnapshot.open(dbFile).use { db ->
                // Only music sources have a registered top-level path in the library.
                val sql = """
                    SELECT p.guid, p.name, root.guid, root.path
                    FROM plist p JOIN plist_directory_top_level root ON root.plist = p.guid
                    WHERE p.guid BETWEEN 1 AND 4294967295
                    ORDER BY p.guid, root.path
                """.trimIndent()
                val sources = db.rawQuery(sql, null).use { cursor ->
                    val sources = LinkedHashMap<Long, LibraryScanSource>()
                    while (cursor.moveToNext()) {
                        val guid = cursor.getLong(0)
                        val name = cursor.getString(1).orEmpty()
                        val root = LibraryScanSource.Root(cursor.getLong(2), cursor.getString(3).orEmpty())
                        val current = sources[guid]
                        if (current == null) {
                            sources[guid] = LibraryScanSource(guid, name, listOf(root))
                        } else {
                            sources[guid] = current.copy(roots = current.roots + root)
                        }
                    }
                    sources.values.toList()
                }
                val current = currentScanSource(sources, sourceRootPath)
                if (current != null) return@use LibraryScanScope(sources, listOf(current))
                if (sources.isEmpty() || tracks.isEmpty()) return@use LibraryScanScope(sources)
                val membership = readTrackSourceMembership(db, tracks, sources)
                LibraryScanScope(sources, matchPlaylistScanSources(sources, tracks, membership))
            }
        }.onFailure {
            XposedBridge.log("$TAG: reading music sources failed: ${it.message}")
        }.getOrNull()
    }

    private fun readTrackSourceMembership(
        db: SQLiteDatabase,
        tracks: List<LibraryBrowseItem>,
        sources: List<LibraryScanSource>
    ): Map<Long, Set<Long>> {
        val sourceIds = sources.mapTo(HashSet()) { it.guid }
        val membership = HashMap<Long, MutableSet<Long>>()
        // Use a single table scan when matching thousands of tracks, otherwise chunked IN queries.
        val guids = tracks.mapNotNull { it.guid.takeIf { guid -> guid != 0L } }.distinct()
        if (guids.size > 2_000) {
            val wanted = HashSet<Long>(guids.size * 2).apply { addAll(guids) }
            val sourcePlaceholders = sourceIds.joinToString(",")
            db.rawQuery("SELECT guid, plist FROM plist_music WHERE plist IN ($sourcePlaceholders)", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val g = cursor.getLong(0)
                    if (wanted.contains(g)) {
                        membership.getOrPut(g) { mutableSetOf() }.add(cursor.getLong(1))
                    }
                }
            }
            return membership
        }
        for (batch in guids.chunked(500)) {
            val placeholders = batch.joinToString(",") { "?" }
            val args = batch.map(Long::toString).toTypedArray()
            db.rawQuery("SELECT guid, plist FROM plist_music WHERE guid IN ($placeholders)", args).use { cursor ->
                while (cursor.moveToNext()) {
                    val source = cursor.getLong(1)
                    if (source in sourceIds) membership.getOrPut(cursor.getLong(0)) { mutableSetOf() }.add(source)
                }
            }
        }
        return membership
    }

    internal data class TrackAudioInfo(
        val filePath: String?,
        val formatUid: String? = null,
        val format: String? = null
    )

    fun findAudioFilePathByGuid(context: Context?, guid: Long): String? {
        if (guid != 0L) {
            trackDetailCache[guid]?.filePath?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return findTrackAudioInfoByGuid(context, guid)?.filePath
    }

    internal fun findTrackAudioInfoByGuid(context: Context?, guid: Long): TrackAudioInfo? {
        if (guid == 0L) return null
        val dbFile = resolveDbFile(context) ?: return null
        return try {
            LibrarySnapshot.open(dbFile).use { db ->
                db.rawQuery(
                    """
                    SELECT d.path, m.filename, m.format_uid, m.format
                    FROM plist_music_details m
                    JOIN plist_directory d ON m.loc = d.guid
                    WHERE m.guid = ?
                    LIMIT 1
                    """.trimIndent(),
                    arrayOf(guid.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        val dir = cursor.getString(0)
                        val name = cursor.getString(1)
                        val path = if (dir != null && name != null) joinNormalizedPath(dir, name) else null
                        val formatUid = cursor.getString(2)
                        val format = cursor.getString(3)
                        TrackAudioInfo(path, formatUid, format)
                    } else null
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: DB track lookup failed for guid=$guid: ${t.message}")
            null
        }
    }

    fun findDbLyrics(context: Context?, guid: Long): String? {
        if (guid == 0L) return null
        val dbFile = resolveDbFile(context) ?: return null
        return try {
            LibrarySnapshot.open(dbFile).use { db ->
                db.rawQuery(
                    "SELECT data FROM plist_lyrics WHERE guid = ? LIMIT 1",
                    arrayOf(guid.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    internal fun isPlaceholderTrackMeta(
        title: String?,
        artist: String? = null,
        filePath: String? = null
    ): Boolean {
        val t = title?.trim().orEmpty()
        if (t.isEmpty()) return filePath.isNullOrBlank()
        val lower = t.lowercase()
        if (lower == "-/-" || lower == "..." || lower == "…" || lower == "loading" || lower == "loading...") return true
        if (lower.startsWith("服务正在加载") ||
            lower.startsWith("服務正在載入") ||
            lower.startsWith("正在加载") ||
            lower.startsWith("正在載入") ||
            lower.startsWith("加载中") ||
            lower.startsWith("载入中") ||
            lower.startsWith("service is loading") ||
            lower.startsWith("service loading") ||
            lower.startsWith("starting service") ||
            lower.startsWith("initializing")
        ) return true
        val a = artist?.trim()?.lowercase().orEmpty()
        if (a.startsWith("服务正在加载") || a.startsWith("service is loading")) return true
        return false
    }

    private fun getOrLoadLookupTables(db: SQLiteDatabase, forceRefresh: Boolean = false): DbLookupTables {
        val now = SystemClock.elapsedRealtime()
        val existing = cachedLookupTables
        if (!forceRefresh && existing != null && (now - existing.loadedAtMs) < LOOKUP_CACHE_TTL_MS) {
            return existing
        }
        synchronized(dbLookupLock) {
            val recheck = cachedLookupTables
            val recheckNow = SystemClock.elapsedRealtime()
            if (!forceRefresh && recheck != null && (recheckNow - recheck.loadedAtMs) < LOOKUP_CACHE_TTL_MS) {
                return recheck
            }
            val artists = HashMap<Long, String>(9216)
            db.rawQuery("SELECT guid, name FROM plist_artist", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1)
                    if (!name.isNullOrBlank()) artists[c.getLong(0)] = name
                }
            }
            val albums = HashMap<Long, String>(20480)
            db.rawQuery("SELECT guid, name FROM plist_album", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1)
                    if (!name.isNullOrBlank()) albums[c.getLong(0)] = name
                }
            }
            val dirs = HashMap<Long, String>(16384)
            db.rawQuery("SELECT guid, path FROM plist_directory", null).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(1)
                    if (!path.isNullOrBlank()) dirs[c.getLong(0)] = path
                }
            }
            val arts = HashMap<Long, String>(16384)
            db.rawQuery("SELECT loc, path FROM plist_art", null).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(1)
                    if (!path.isNullOrBlank()) {
                        arts.putIfAbsent(c.getLong(0), path)
                    }
                }
            }
            return DbLookupTables(recheckNow, artists, albums, dirs, arts).also {
                cachedLookupTables = it
            }
        }
    }

    private fun cacheTrackDetail(item: QueueTrackItem) {
        if (item.guid == 0L) return
        val normalized = if (!item.isCurrent && !item.isHistory) {
            item
        } else {
            item.copy(isCurrent = false, isHistory = false)
        }
        if (trackDetailCache.put(item.guid, normalized) == null) {
            if (trackDetailCount.incrementAndGet() > MAX_TRACK_DETAIL_CACHE) {
                trackDetailCache.clear()
                trackDetailCount.set(0)
                if (trackDetailCache.put(item.guid, normalized) == null) {
                    trackDetailCount.incrementAndGet()
                }
            }
        }
    }

    fun enrichTrackDetailsFromDb(db: SQLiteDatabase, guids: List<Long>): Map<Long, QueueTrackItem> {
        val clean = guids.filter { it != 0L }.distinct()
        if (clean.isEmpty()) return emptyMap()
        val map = HashMap<Long, QueueTrackItem>(clean.size)
        val missing = ArrayList<Long>()
        for (g in clean) {
            val cached = trackDetailCache[g]
            if (cached != null && cached.hasSortMeta) {
                map[g] = cached
            } else {
                missing.add(g)
            }
        }
        if (missing.isEmpty()) return map

        if (missing.size > 2_500) {
            val lookup = getOrLoadLookupTables(db)
            val missingSet = HashSet<Long>(missing.size * 2).apply { addAll(missing) }
            db.rawQuery(
                "SELECT guid, title, artist, album, loc, filename, COALESCE(duration, 0), COALESCE(track_nr, 0), COALESCE(disc_nr, 0), COALESCE(filetime, 0) FROM plist_music_details",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val guid = c.getLong(0)
                    if (!missingSet.contains(guid)) continue
                    val item = buildTrackItemFromRow(
                        lookup = lookup,
                        guid = guid,
                        rawTitle = c.getString(1),
                        artistId = c.getLong(2),
                        albumId = c.getLong(3),
                        locId = c.getLong(4),
                        filename = c.getString(5),
                        currentGuid = 0L,
                        containerGuid = null,
                        containerType = 0,
                        isHistory = false,
                        durationSec = c.getLong(6),
                        trackNr = c.getInt(7),
                        discNr = c.getInt(8),
                        fileTime = c.getLong(9),
                        hasSortMeta = true
                    )
                    cacheTrackDetail(item)
                    map[guid] = item
                }
            }
            return map
        }

        for (chunk in missing.chunked(900)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = Array(chunk.size) { i -> chunk[i].toString() }
            val list = queryTrackRowsFast(
                db,
                """
                SELECT guid, title, artist, album, loc, filename, COALESCE(duration, 0), COALESCE(track_nr, 0), COALESCE(disc_nr, 0), COALESCE(filetime, 0)
                FROM plist_music_details
                WHERE guid IN ($placeholders)
                """.trimIndent(),
                args,
                0L,
                null,
                0
            )
            for (item in list) {
                if (item.guid != 0L) map[item.guid] = item
            }
        }
        return map
    }

    internal data class AlbumCoverSource(
        val trackGuid: Long,
        val filePath: String?,
        val coverPath: String?
    )

    fun findAlbumCoverSources(db: SQLiteDatabase, albumGuids: List<Long>): Map<Long, AlbumCoverSource> {
        val clean = albumGuids.filter { it != 0L }.distinct()
        if (clean.isEmpty()) return emptyMap()
        val lookup = getOrLoadLookupTables(db)
        val wanted = HashSet<Long>(clean.size * 2).apply { addAll(clean) }
        val result = HashMap<Long, AlbumCoverSource>(clean.size)
        val bestScore = HashMap<Long, Int>(clean.size)

        fun considerRow(albumId: Long, trackGuid: Long, locId: Long, filename: String?) {
            if (albumId == 0L || albumId !in wanted) return
            val prevScore = bestScore[albumId] ?: 0
            if (prevScore >= 3) return
            val dir = lookup.dirs[locId]
            val artFile = lookup.arts[locId]
            val filePath = joinNormalizedPath(dir, filename)
            val coverPath = joinNormalizedPath(dir, artFile)
            val remote = isRemoteTrackPath(filePath)
            val score = when {
                !remote && (!filePath.isNullOrBlank() || !coverPath.isNullOrBlank()) -> 3
                remote && trackGuid != 0L && Pan115Runtime.getCachedCoverFile(trackGuid) != null -> 2
                !filePath.isNullOrBlank() || !coverPath.isNullOrBlank() -> 1
                else -> 0
            }
            if (score > prevScore) {
                bestScore[albumId] = score
                result[albumId] = AlbumCoverSource(trackGuid, filePath, coverPath)
            }
        }

        if (clean.size > 1_500) {
            db.rawQuery("SELECT album, guid, loc, filename FROM plist_music_details WHERE album <> 0", null).use { c ->
                while (c.moveToNext()) {
                    considerRow(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3))
                }
            }
            return result
        }

        for (chunk in clean.chunked(900)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = Array(chunk.size) { i -> chunk[i].toString() }
            db.rawQuery(
                "SELECT album, guid, loc, filename FROM plist_music_details WHERE album IN ($placeholders)",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    considerRow(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3))
                }
            }
        }
        return result
    }

    data class ArtistStats(
        val albumCount: Int,
        val trackCount: Int
    )

    fun findArtistStats(db: SQLiteDatabase, artistGuids: List<Long>): Map<Long, ArtistStats> {
        val clean = artistGuids.filter { it != 0L }.distinct()
        if (clean.isEmpty()) return emptyMap()
        val wanted = HashSet<Long>(clean.size * 2).apply { addAll(clean) }
        val result = HashMap<Long, ArtistStats>(clean.size)
        runCatching {
            db.rawQuery(
                """
                SELECT artist,
                       COUNT(DISTINCT CASE WHEN album IS NOT NULL AND album <> 0 THEN album END),
                       COUNT(*)
                FROM plist_music_details
                WHERE artist <> 0
                GROUP BY artist
                """.trimIndent(),
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val artistId = c.getLong(0)
                    if (artistId in wanted) {
                        result[artistId] = ArtistStats(
                            albumCount = c.getInt(1).coerceAtLeast(0),
                            trackCount = c.getInt(2).coerceAtLeast(0)
                        )
                    }
                }
            }
        }
        return result
    }

    fun buildTrackMediaId(
        containerGuid: Long?,
        containerType: Int,
        guid: Long,
        rowLoc: Long
    ): String? {
        val allowsZeroContainer = containerType == 6 || containerType == 19 || containerType == 20 || containerType == 27
        return when {
            containerGuid != null && containerType > 0 && guid != 0L && (containerGuid != 0L || allowsZeroContainer) -> {
                if (containerType == 2 || containerType == 10) {
                    "PGUID:$containerGuid;PTYPE:$containerType;EGUID:$guid;EPRGR:0!TOP:0,ITR:0,POS:0|TYPE:$containerType,GUID:$containerGuid"
                } else {
                    "PGUID:$containerGuid;PTYPE:$containerType;EGUID:$guid;EPRGR:0!"
                }
            }
            guid != 0L && rowLoc != 0L -> {
                "PGUID:$rowLoc;PTYPE:9;EGUID:$guid;EPRGR:0!"
            }
            else -> null
        }
    }

    private fun buildTrackItemFromRow(
        lookup: DbLookupTables,
        guid: Long,
        rawTitle: String?,
        artistId: Long,
        albumId: Long,
        locId: Long,
        filename: String?,
        currentGuid: Long,
        containerGuid: Long?,
        containerType: Int,
        isHistory: Boolean,
        durationSec: Long = 0L,
        trackNr: Int = 0,
        discNr: Int = 0,
        fileTime: Long = 0L,
        hasSortMeta: Boolean = false
    ): QueueTrackItem {
        val title = rawTitle.orEmpty()
        val artist = lookup.artists[artistId].orEmpty().takeUnless(::isRemoteTrackPath).orEmpty()
        val album = lookup.albums[albumId].orEmpty().takeUnless(::isRemoteTrackPath).orEmpty()
        val dir = lookup.dirs[locId]
        val artFile = lookup.arts[locId]
        val filePath = joinNormalizedPath(dir, filename)
        val coverPath = joinNormalizedPath(dir, artFile)
        val mediaId = buildTrackMediaId(containerGuid, containerType, guid, locId)
        val displayFilename = filename?.let { if (isRemoteTrackPath(dir)) pan115DisplayName(it) else it }
        val cloud = isPan115SourcePath(dir)
        val cached = if (cloud) Pan115Runtime.loaded()?.cachedMetadata(guid, loadIfMissing = false) else null
        val displayTitle = if (cloud) pan115PlaybackField(title, cached?.title, cached?.enrichState, isTitle = true)
            else title
        val fallbackTitle = if (cloud) pan115PlaybackField(filename.orEmpty(), null, null, isTitle = true)
            else displayFilename.orEmpty()
        return QueueTrackItem(
            guid = guid,
            title = displayTitle.ifBlank { fallbackTitle.ifBlank { "Unknown Track" } },
            artist = if (cloud) pan115PlaybackField(artist, cached?.artist, cached?.enrichState)
                else artist.ifBlank { album.ifBlank { "Unknown Artist" } },
            album = if (cloud) pan115PlaybackField(album, cached?.album, cached?.enrichState) else album,
            filePath = filePath,
            coverPath = coverPath,
            mediaId = mediaId,
            isCurrent = (guid != 0L && guid == currentGuid),
            isHistory = isHistory,
            durationSec = cached?.durationMs?.takeIf { it > 0 }?.div(1000) ?: durationSec,
            trackNr = trackNr,
            discNr = discNr,
            fileTime = fileTime,
            hasSortMeta = hasSortMeta
        )
    }

    internal fun joinNormalizedPath(dir: String?, name: String?): String? {
        if (dir.isNullOrBlank() || name.isNullOrBlank()) return null
        if (isRemoteTrackPath(dir)) return joinTrackPath(dir, name)
        if (dir.startsWith('/')) {
            return if (dir.endsWith('/')) "$dir$name" else "$dir/$name"
        }
        return File(dir, name).absolutePath
    }

    fun queryTrackRowsFast(
        db: SQLiteDatabase,
        sql: String,
        args: Array<String>?,
        currentGuid: Long,
        containerGuid: Long?,
        containerType: Int,
        isHistory: Boolean = false
    ): List<QueueTrackItem> {
        val lookup = getOrLoadLookupTables(db)
        val result = ArrayList<QueueTrackItem>()
        db.rawQuery(sql, args).use { c ->
            val hasSortCols = c.columnCount >= 10
            while (c.moveToNext()) {
                val item = buildTrackItemFromRow(
                    lookup = lookup,
                    guid = c.getLong(0),
                    rawTitle = c.getString(1),
                    artistId = c.getLong(2),
                    albumId = c.getLong(3),
                    locId = c.getLong(4),
                    filename = c.getString(5),
                    currentGuid = currentGuid,
                    containerGuid = containerGuid,
                    containerType = containerType,
                    isHistory = isHistory,
                    durationSec = if (hasSortCols) c.getLong(6) else 0L,
                    trackNr = if (hasSortCols) c.getInt(7) else 0,
                    discNr = if (hasSortCols) c.getInt(8) else 0,
                    fileTime = if (hasSortCols) c.getLong(9) else 0L,
                    hasSortMeta = hasSortCols
                )
                cacheTrackDetail(item)
                result.add(item)
            }
        }
        return result
    }
}
