package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import de.robv.android.xposed.XposedBridge
import java.io.File

import io.github.neutronlyrichook.TrackCatalog.buildTrackMediaId
import io.github.neutronlyrichook.TrackCatalog.enrichTrackDetailsFromDb
import io.github.neutronlyrichook.TrackCatalog.isPlaceholderTrackMeta
import io.github.neutronlyrichook.TrackCatalog.queryTrackRowsFast
import io.github.neutronlyrichook.TrackCatalog.resolveDbFile
import io.github.neutronlyrichook.TrackCatalog.trackDetailCache
import io.github.neutronlyrichook.NeutronLibraryBrowser.PGUID_REGEX
import io.github.neutronlyrichook.NeutronLibraryBrowser.PTYPE_REGEX

internal object QueueRepository {
    private const val TAG = "NeutronLyricHook"
    private const val CONTAINER_CACHE_TTL_MS = 60_000L

    private val queueCacheLock = Any()
    private var cachedContainerKey: String = ""
    private var cachedContainerAtMs: Long = 0L
    private var cachedContainerTracks: List<QueueTrackItem> = emptyList()

    fun invalidateTrackCache() {
        synchronized(queueCacheLock) {
            cachedContainerKey = ""
            cachedContainerTracks = emptyList()
        }
    }

    fun findAudioFilePathByGuid(guid: Long): String? {
        if (guid == 0L) return null
        val dbFile = resolveDbFile(null) ?: return null
        return try {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery(
                    """
                    SELECT d.path, m.filename
                    FROM plist_music_details m
                    LEFT JOIN plist_directory d ON m.loc = d.guid
                    WHERE m.guid = ?
                    LIMIT 1
                    """.trimIndent(),
                    arrayOf(guid.toString())
                ).use { c ->
                    if (c.moveToFirst()) {
                        val dir = c.getString(0)
                        val name = c.getString(1)
                        if (!dir.isNullOrBlank() && !name.isNullOrBlank()) {
                            File(dir, name).absolutePath
                        } else null
                    } else null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun findQueueTracks(currentGuid: Long, plistPosRaw: String?): List<QueueTrackItem> {
        val dbFile = resolveDbFile(null) ?: return emptyList()
        return try {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val rawPos = plistPosRaw?.takeIf { it.isNotBlank() }
                    ?: db.rawQuery(
                        "SELECT data FROM settings WHERE name = 'SETTING__PLIST_POS' LIMIT 1",
                        null
                    ).use { c -> if (c.moveToFirst()) c.getString(0) else null }

                val pGuid = rawPos?.let { PGUID_REGEX.find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: 0L
                val pType = rawPos?.let { PTYPE_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 0

                // 1. Dynamic queue if non-empty and active
                val queued = queryTrackRowsFast(
                    db,
                    """
                    SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                    FROM plist_queue_music_v2 q
                    JOIN plist_music_details m ON q.music = m.guid
                    ORDER BY q.sorder, q.rowid
                    """.trimIndent(),
                    null,
                    currentGuid,
                    pGuid.takeIf { it != 0L },
                    pType
                )
                if (queued.isNotEmpty() && (currentGuid == 0L || queued.any { it.guid == currentGuid })) {
                    return queued
                }

                // 2. Playlist (PTYPE=10)
                if (pType == 10 && pGuid != 0L) {
                    val items = queryPlaylistTracks(db, pGuid, currentGuid)
                    if (items.isNotEmpty()) return items
                }

                // 3. Directory (PTYPE=9 / folder)
                if ((pType == 9 || pType == 1) && pGuid != 0L) {
                    val items = queryFolderTracks(db, pGuid, currentGuid)
                    if (items.isNotEmpty()) return items
                }

                // 4. Album (PTYPE=4) or Artist (PTYPE=2) container
                if (pType == 4 && pGuid != 0L) {
                    val items = queryTrackRowsFast(
                        db,
                        """
                        SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                        FROM plist_music_details m
                        WHERE m.album = ?
                        ORDER BY COALESCE(m.disc_nr, 0), COALESCE(m.track_nr, 0), m.filename
                        """.trimIndent(),
                        arrayOf(pGuid.toString()),
                        currentGuid,
                        pGuid,
                        4
                    )
                    if (items.isNotEmpty()) return items
                }
                if (pType == 2 && pGuid != 0L) {
                    val items = queryTrackRowsFast(
                        db,
                        """
                        SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                        FROM plist_music_details m
                        WHERE m.artist = ?
                        ORDER BY COALESCE(m.album, 0), COALESCE(m.disc_nr, 0), COALESCE(m.track_nr, 0), m.filename
                        """.trimIndent(),
                        arrayOf(pGuid.toString()),
                        currentGuid,
                        pGuid,
                        2
                    )
                    if (items.isNotEmpty()) return items
                }

                // 5. Fallback via currentGuid's playlist or directory
                if (currentGuid != 0L) {
                    val foundPlist = db.rawQuery(
                        "SELECT plist FROM plist_music WHERE guid = ? LIMIT 1",
                        arrayOf(currentGuid.toString())
                    ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
                    if (foundPlist != null) {
                        val items = queryPlaylistTracks(db, foundPlist, currentGuid)
                        if (items.isNotEmpty()) return items
                    }

                    val foundLoc = db.rawQuery(
                        "SELECT loc FROM plist_music_details WHERE guid = ? LIMIT 1",
                        arrayOf(currentGuid.toString())
                    ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
                    if (foundLoc != null) {
                        val items = queryFolderTracks(db, foundLoc, currentGuid)
                        if (items.isNotEmpty()) return items
                    }
                }

                // 6. Last resort: any populated playlist
                if (pGuid != 0L) {
                    val items = queryPlaylistTracks(db, pGuid, currentGuid)
                    if (items.isNotEmpty()) return items
                }
                emptyList()
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: findQueueTracks error: ${t.message}")
            emptyList()
        }
    }

    fun findHistoryTracks(currentGuid: Long, limit: Int = 30): List<QueueTrackItem> {
        val dbFile = resolveDbFile(null) ?: return emptyList()
        val capped = limit.coerceIn(1, 80)
        return try {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val guids = ArrayList<Long>(capped + 10)
                db.rawQuery(
                    "SELECT guid FROM plist_recently_played_v2 GROUP BY guid ORDER BY MAX(timestamp) DESC LIMIT ?",
                    arrayOf((capped + 10).toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val g = c.getLong(0)
                        if (g != 0L) guids.add(g)
                    }
                }
                if (guids.isEmpty()) return emptyList()
                val detailMap = enrichTrackDetailsFromDb(db, guids)
                val result = ArrayList<QueueTrackItem>(capped)
                for (g in guids) {
                    val item = detailMap[g] ?: continue
                    if (isPlaceholderTrackMeta(item.title, item.artist, item.filePath)) continue
                    result.add(item.copy(isCurrent = (g == currentGuid), isHistory = true))
                    if (result.size >= capped) break
                }
                result
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: findHistoryTracks error: ${t.message}")
            emptyList()
        }
    }

    fun enrichTrackDetails(guids: Collection<Long>): Map<Long, QueueTrackItem> {
        if (guids.isEmpty()) return emptyMap()
        val cleanGuids = guids.filter { it != 0L }.distinct()
        if (cleanGuids.isEmpty()) return emptyMap()
        val missing = cleanGuids.filter { !trackDetailCache.containsKey(it) }
        if (missing.isEmpty()) {
            val map = HashMap<Long, QueueTrackItem>(cleanGuids.size)
            for (g in cleanGuids) {
                trackDetailCache[g]?.let { map[g] = it }
            }
            return map
        }
        val dbFile = resolveDbFile(null) ?: return emptyMap()
        return runCatching {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                enrichTrackDetailsFromDb(db, cleanGuids)
            }
        }.getOrDefault(emptyMap())
    }

    private fun queryPlaylistTracks(
        db: SQLiteDatabase,
        plistGuid: Long,
        currentGuid: Long,
        containerType: Int = 2
    ): List<QueueTrackItem> {
        return queryTrackRowsFast(
            db,
            """
            SELECT pm.guid, m.title, m.artist, m.album, m.loc, m.filename
            FROM plist_music pm
            JOIN plist_music_details m ON pm.guid = m.guid
            WHERE pm.plist = ?
            GROUP BY pm.guid
            ORDER BY COALESCE(pm.plorder, pm.rowid), pm.rowid
            """.trimIndent(),
            arrayOf(plistGuid.toString()),
            currentGuid,
            plistGuid,
            containerType
        )
    }

    private fun queryFolderTracks(db: SQLiteDatabase, locGuid: Long, currentGuid: Long): List<QueueTrackItem> {
        return queryTrackRowsFast(
            db,
            """
            SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
            FROM plist_music_details m
            WHERE m.loc = ?
            ORDER BY COALESCE(m.disc_nr, 0), COALESCE(m.track_nr, 0), m.filename
            """.trimIndent(),
            arrayOf(locGuid.toString()),
            currentGuid,
            locGuid,
            9
        )
    }

    private fun queryContainerTracks(
        db: SQLiteDatabase,
        pType: Int,
        pGuid: Long,
        currentGuid: Long
    ): List<QueueTrackItem> {
        return when (pType) {
            2 -> queryPlaylistTracks(db, pGuid, currentGuid, 2)
            3 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_music_details m
                WHERE m.genre = ?
                ORDER BY LOWER(COALESCE(NULLIF(m.title, ''), m.filename)), m.filename
                """.trimIndent(),
                arrayOf(pGuid.toString()),
                currentGuid,
                pGuid,
                3
            )
            4 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_music_details m
                WHERE m.artist = ?
                ORDER BY COALESCE(m.album, 0), COALESCE(m.disc_nr, 0), COALESCE(m.track_nr, 0), m.filename
                """.trimIndent(),
                arrayOf(pGuid.toString()),
                currentGuid,
                pGuid,
                4
            ).sortedBy { it.album.lowercase() }
            5 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_music_details m
                WHERE m.album = ?
                ORDER BY COALESCE(m.disc_nr, 0), COALESCE(m.track_nr, 0), m.filename
                """.trimIndent(),
                arrayOf(pGuid.toString()),
                currentGuid,
                pGuid,
                5
            )
            6 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_music_details m
                ORDER BY LOWER(COALESCE(NULLIF(m.title, ''), m.filename)), m.filename
                """.trimIndent(),
                null,
                currentGuid,
                pGuid,
                6
            )
            7 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_queue_music_v2 q
                JOIN plist_music_details m ON q.music = m.guid
                WHERE q.queue = ?
                ORDER BY q.sorder ASC, q.rowid ASC
                """.trimIndent(),
                arrayOf(pGuid.toString()),
                currentGuid,
                pGuid,
                7
            )
            9 -> {
                val direct = queryFolderTracks(db, pGuid, currentGuid)
                if (direct.isNotEmpty()) direct else queryPlaylistTracks(db, pGuid, currentGuid, 9)
            }
            10 -> {
                val srcTracks = queryPlaylistTracks(db, pGuid, currentGuid, 10)
                if (srcTracks.isNotEmpty()) srcTracks else queryFolderTracks(db, pGuid, currentGuid)
            }
            11 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM rating_music r
                JOIN plist_music_details m ON r.guid = m.guid
                WHERE r.user = ?
                ORDER BY r.auto DESC, m.filename
                """.trimIndent(),
                arrayOf(pGuid.toString()),
                currentGuid,
                pGuid,
                11
            )
            19 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_recently_added ra
                JOIN plist_music_details m ON ra.guid = m.guid
                ORDER BY ra.timestamp DESC
                """.trimIndent(),
                null,
                currentGuid,
                pGuid,
                19
            )
            20 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_recently_played_v2 rp
                JOIN plist_music_details m ON rp.guid = m.guid
                ORDER BY rp.timestamp DESC
                """.trimIndent(),
                null,
                currentGuid,
                pGuid,
                20
            )
            27 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_most_played mp
                JOIN plist_music_details m ON mp.guid = m.guid
                ORDER BY mp.times_play DESC
                """.trimIndent(),
                null,
                currentGuid,
                pGuid,
                27
            )
            else -> emptyList()
        }
    }

    fun resolveQueueAndHistory(
        context: Context?,
        currentGuid: Long,
        livePType: Int,
        livePGuid: Long,
        plistPosRaw: String?,
        shuffleEnabled: Boolean,
        shuffleSeed: Long,
        memHistory: List<QueueTrackItem>,
        includeHistory: Boolean = true
    ): Pair<List<QueueTrackItem>, List<QueueTrackItem>?> {
        val dbFile = resolveDbFile(context)
            ?: return emptyList<QueueTrackItem>() to if (includeHistory) memHistory.take(30) else null
        val nowMs = SystemClock.elapsedRealtime()
        val expectedKey = if (livePType > 0 && (livePGuid != 0L || livePType in setOf(6, 19, 20, 27))) {
            "$livePType:$livePGuid"
        } else {
            ""
        }
        val cachedHit = synchronized(queueCacheLock) {
            if (expectedKey.isNotEmpty() &&
                cachedContainerKey == expectedKey &&
                (nowMs - cachedContainerAtMs) < CONTAINER_CACHE_TTL_MS &&
                cachedContainerTracks.isNotEmpty() &&
                (currentGuid == 0L || cachedContainerTracks.any { it.guid == currentGuid })
            ) {
                cachedContainerTracks
            } else null
        }

        var sharedDb: SQLiteDatabase? = null
        fun openDbOnce(): SQLiteDatabase {
            return sharedDb ?: SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY
            ).also { sharedDb = it }
        }

        return try {
            val baseTracks: List<QueueTrackItem> = runCatching {
                if (cachedHit != null) {
                    cachedHit.map { item ->
                        val isCur = (currentGuid != 0L && item.guid == currentGuid)
                        if (item.isCurrent == isCur) item else item.copy(isCurrent = isCur)
                    }
                } else {
                    loadBaseQueueWithDb(openDbOnce(), nowMs, currentGuid, livePType, livePGuid, plistPosRaw)
                }
            }.onFailure {
                XposedBridge.log("$TAG: resolveQueueAndHistory queue err: ${it.message}")
            }.getOrDefault(emptyList())

            val orderedQueue = orderQueueItems(baseTracks, currentGuid, shuffleEnabled, shuffleSeed)

            val historyItems: List<QueueTrackItem>? = if (!includeHistory) {
                null
            } else {
                runCatching {
                    buildMergedHistoryWithDb(openDbOnce(), currentGuid, memHistory)
                }.onFailure {
                    XposedBridge.log("$TAG: resolveQueueAndHistory history err: ${it.message}")
                }.getOrDefault(memHistory.take(30))
            }

            orderedQueue to historyItems
        } finally {
            runCatching { sharedDb?.close() }
        }
    }

    private fun loadBaseQueueWithDb(
        db: SQLiteDatabase,
        nowMs: Long,
        currentGuid: Long,
        livePType: Int,
        livePGuid: Long,
        plistPosRaw: String?
    ): List<QueueTrackItem> {
        fun tryCandidate(pType: Int, pGuid: Long): List<QueueTrackItem>? {
            if (pType <= 0 || (pGuid == 0L && pType !in setOf(6, 19, 20, 27))) return null
            val list = queryContainerTracks(db, pType, pGuid, currentGuid)
            if (list.isEmpty()) return null
            if (currentGuid != 0L && list.none { it.guid == currentGuid }) return null
            synchronized(queueCacheLock) {
                cachedContainerKey = "$pType:$pGuid"
                cachedContainerAtMs = nowMs
                cachedContainerTracks = list
            }
            return list
        }

        tryCandidate(livePType, livePGuid)?.let { return it }

        val posStr = plistPosRaw?.takeIf { it.isNotBlank() } ?: runCatching {
            db.rawQuery("SELECT data FROM settings WHERE name = 'SETTING__PLIST_POS' LIMIT 1", null)
                .use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()

        if (!posStr.isNullOrBlank()) {
            val sType = PTYPE_REGEX.find(posStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val sGuid = PGUID_REGEX.find(posStr)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            tryCandidate(sType, sGuid)?.let { return it }
        }

        if (currentGuid != 0L) {
            val loc = runCatching {
                db.rawQuery("SELECT loc FROM plist_music_details WHERE guid = ? LIMIT 1", arrayOf(currentGuid.toString()))
                    .use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L)
            if (loc != 0L) {
                tryCandidate(9, loc)?.let { return it }
            }
            val plist = runCatching {
                db.rawQuery("SELECT plist FROM plist_music WHERE guid = ? LIMIT 1", arrayOf(currentGuid.toString()))
                    .use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L)
            if (plist != 0L) {
                tryCandidate(2, plist)?.let { return it }
                tryCandidate(10, plist)?.let { return it }
            }
        }

        tryCandidate(6, 5L)?.let { return it }
        return emptyList()
    }

    fun queryHistoryMerged(
        context: Context?,
        currentGuid: Long,
        memHistory: List<QueueTrackItem>
    ): List<QueueTrackItem> {
        val dbFile = resolveDbFile(context) ?: return memHistory.take(30)
        return runCatching {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                buildMergedHistoryWithDb(db, currentGuid, memHistory)
            }
        }.getOrDefault(memHistory.take(30))
    }

    fun enrichOrderedGuids(
        context: Context?,
        guids: List<Long>,
        currentGuid: Long,
        pType: Int,
        pGuid: Long
    ): List<QueueTrackItem> {
        if (guids.isEmpty()) return emptyList()
        val detailsMap = HashMap<Long, QueueTrackItem>(guids.size)
        val missing = ArrayList<Long>()
        val missingSeen = HashSet<Long>()
        for (g in guids) {
            if (g == 0L) continue
            val cached = trackDetailCache[g]
            if (cached != null) {
                detailsMap[g] = cached
            } else if (missingSeen.add(g)) {
                missing.add(g)
            }
        }
        if (missing.isNotEmpty()) {
            val dbFile = resolveDbFile(context)
            if (dbFile != null) {
                val loaded = runCatching {
                    SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                        enrichTrackDetailsFromDb(db, missing)
                    }
                }.getOrDefault(emptyMap())
                detailsMap.putAll(loaded)
            }
        }

        return object : AbstractList<QueueTrackItem>(), RandomAccess {
            override val size: Int get() = guids.size

            override fun get(index: Int): QueueTrackItem {
                val g = guids[index]
                val details = detailsMap[g]
                val isCurrent = g != 0L && g == currentGuid
                val mediaId = if (pType > 0 && g != 0L) buildTrackMediaId(pGuid, pType, g, 0L) else details?.mediaId
                return details?.copy(mediaId = mediaId, isCurrent = isCurrent)
                    ?: QueueTrackItem(
                        guid = g,
                        title = "Track #$g",
                        artist = "Unknown Artist",
                        album = "",
                        mediaId = mediaId,
                        isCurrent = isCurrent
                    )
            }
        }
    }

    fun persistPlaylistTrackOrder(context: Context?, pType: Int, pGuid: Long, orderedGuids: List<Long>) {
        if ((pType != 2 && pType != 7) || pGuid == 0L || orderedGuids.isEmpty()) return
        val dbFile = resolveDbFile(context) ?: return
        runCatching {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.beginTransaction()
                try {
                    if (pType == 2) {
                        val stmt = db.compileStatement("UPDATE plist_music SET plorder = ? WHERE plist = ? AND guid = ?")
                        orderedGuids.forEachIndexed { idx, guid ->
                            stmt.clearBindings()
                            stmt.bindLong(1, idx.toLong())
                            stmt.bindLong(2, pGuid)
                            stmt.bindLong(3, guid)
                            stmt.executeUpdateDelete()
                        }
                        stmt.close()
                    } else {
                        val stmt = db.compileStatement("UPDATE plist_queue_music_v2 SET sorder = ? WHERE queue = ? AND music = ?")
                        orderedGuids.forEachIndexed { idx, guid ->
                            stmt.clearBindings()
                            stmt.bindLong(1, idx.toLong())
                            stmt.bindLong(2, pGuid)
                            stmt.bindLong(3, guid)
                            stmt.executeUpdateDelete()
                        }
                        stmt.close()
                    }
                    db.setTransactionSuccessful()
                    synchronized(queueCacheLock) {
                        cachedContainerKey = ""
                    }
                } finally {
                    db.endTransaction()
                }
            }
        }.onFailure {
            XposedBridge.log("$TAG: persistPlaylistTrackOrder(type=$pType guid=$pGuid) err: ${it.message}")
        }
    }

    private fun buildMergedHistoryWithDb(
        db: SQLiteDatabase,
        currentGuid: Long,
        memHistory: List<QueueTrackItem>
    ): List<QueueTrackItem> {
        val dbHistoryGuids = ArrayList<Long>(40)
        db.rawQuery(
            "SELECT guid FROM plist_recently_played_v2 GROUP BY guid ORDER BY MAX(timestamp) DESC LIMIT 40",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val g = c.getLong(0)
                if (g != 0L) dbHistoryGuids.add(g)
            }
        }
        val allGuids = ArrayList<Long>(memHistory.size + dbHistoryGuids.size)
        for (m in memHistory) {
            if (m.guid != 0L) allGuids.add(m.guid)
        }
        allGuids.addAll(dbHistoryGuids)
        val detailMap = if (allGuids.isNotEmpty()) enrichTrackDetailsFromDb(db, allGuids) else emptyMap()

        val merged = ArrayList<QueueTrackItem>(memHistory.size + dbHistoryGuids.size)
        val seen = HashSet<Long>()
        for (m in memHistory) {
            if (isPlaceholderTrackMeta(m.title, m.artist, m.filePath)) continue
            if (m.guid != 0L && !seen.add(m.guid)) continue
            val d = detailMap[m.guid]
            if (d != null && isPlaceholderTrackMeta(d.title, d.artist, d.filePath)) continue
            merged.add(
                if (d != null) {
                    d.copy(isCurrent = (m.guid != 0L && m.guid == currentGuid), isHistory = true)
                } else {
                    m.copy(isCurrent = (m.guid != 0L && m.guid == currentGuid), isHistory = true)
                }
            )
        }
        for (g in dbHistoryGuids) {
            if (!seen.add(g)) continue
            val d = detailMap[g] ?: continue
            if (isPlaceholderTrackMeta(d.title, d.artist, d.filePath)) continue
            merged.add(d.copy(isCurrent = (g == currentGuid), isHistory = true))
        }
        return merged.take(30)
    }

    fun orderLiveQueueGuids(live: LiveActiveQueue, currentGuid: Long): List<Long> {
        val guids = live.guids
        val currentIndex = live.currentIndex.takeIf { guids.getOrNull(it) == currentGuid }
            ?: if (currentGuid != 0L) guids.indexOf(currentGuid) else -1
        return startAtCurrentTrack(guids, currentIndex)
    }

    fun orderQueueItems(
        baseTracks: List<QueueTrackItem>,
        currentGuid: Long,
        shuffleEnabled: Boolean,
        shuffleSeed: Long
    ): List<QueueTrackItem> {
        if (baseTracks.size <= 1) return baseTracks
        val working: List<QueueTrackItem> = if (!shuffleEnabled) {
            baseTracks
        } else {
            val shuffled = ArrayList(baseTracks)
            val rng = java.util.Random(shuffleSeed)
            for (i in shuffled.size - 1 downTo 1) {
                val j = rng.nextInt(i + 1)
                val tmp = shuffled[i]
                shuffled[i] = shuffled[j]
                shuffled[j] = tmp
            }
            shuffled
        }
        val currentIndex = if (currentGuid != 0L) working.indexOfFirst { it.guid == currentGuid } else -1
        return startAtCurrentTrack(working, currentIndex)
    }

    private fun <T> startAtCurrentTrack(items: List<T>, currentIndex: Int): List<T> {
        if (currentIndex <= 0 || currentIndex >= items.size) return items
        return ArrayList<T>(items.size).apply {
            addAll(items.subList(currentIndex, items.size))
            addAll(items.subList(0, currentIndex))
        }
    }
}
