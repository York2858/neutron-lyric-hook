package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.system.Os
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.util.concurrent.ConcurrentHashMap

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

    fun invalidate() {
        synchronized(dbLookupLock) {
            cachedLookupTables = null
            trackDetailCache.clear()
        }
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
        // Use the (guid, plist) index and keep each statement below Android's bind limit.
        val guids = tracks.mapNotNull { it.guid.takeIf { guid -> guid != 0L } }.distinct()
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

    fun findAudioFilePathByGuid(context: Context?, guid: Long): String? = findTrackPathInDb(context, guid)

    private fun findTrackPathInDb(context: Context?, guid: Long): String? {
        if (guid == 0L) return null
        val dbFile = resolveDbFile(context) ?: return null
        return try {
            LibrarySnapshot.open(dbFile).use { db ->
                db.rawQuery(
                    """
                    SELECT d.path, m.filename
                    FROM plist_music_details m
                    JOIN plist_directory d ON m.loc = d.guid
                    WHERE m.guid = ?
                    LIMIT 1
                    """.trimIndent(),
                    arrayOf(guid.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        val dir = cursor.getString(0) ?: return null
                        val name = cursor.getString(1) ?: return null
                        File(dir, name).absolutePath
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
        if (trackDetailCache.size > MAX_TRACK_DETAIL_CACHE) {
            trackDetailCache.clear()
        }
        trackDetailCache[item.guid] = if (!item.isCurrent && !item.isHistory) {
            item
        } else {
            item.copy(isCurrent = false, isHistory = false)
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

        if (missing.size > 20_000) {
            val lookup = getOrLoadLookupTables(db)
            val missingSet = missing.toHashSet()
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

    fun buildTrackMediaId(
        containerGuid: Long?,
        containerType: Int,
        guid: Long,
        rowLoc: Long
    ): String? {
        return when {
            containerGuid != null && containerType > 0 && guid != 0L && (containerGuid != 0L || containerType in setOf(6, 19, 20, 27)) -> {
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
        val artist = lookup.artists[artistId].orEmpty()
        val album = lookup.albums[albumId].orEmpty()
        val dir = lookup.dirs[locId]
        val artFile = lookup.arts[locId]
        val filePath = if (!dir.isNullOrBlank() && !filename.isNullOrBlank()) {
            File(dir, filename).absolutePath
        } else null
        val coverPath = if (!dir.isNullOrBlank() && !artFile.isNullOrBlank()) {
            File(dir, artFile).absolutePath
        } else null
        val mediaId = buildTrackMediaId(containerGuid, containerType, guid, locId)
        return QueueTrackItem(
            guid = guid,
            title = title.ifBlank { filename ?: "Unknown Track" },
            artist = artist.ifBlank { album.ifBlank { "Unknown Artist" } },
            album = album,
            filePath = filePath,
            coverPath = coverPath,
            mediaId = mediaId,
            isCurrent = (guid != 0L && guid == currentGuid),
            isHistory = isHistory,
            durationSec = durationSec,
            trackNr = trackNr,
            discNr = discNr,
            fileTime = fileTime,
            hasSortMeta = hasSortMeta
        )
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
