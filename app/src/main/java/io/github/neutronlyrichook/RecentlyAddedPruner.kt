package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.SystemClock
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal object RecentlyAddedPruneSql {
    const val MS_EPOCH_THRESHOLD = 100_000_000_000L

    val REQUIRED_TABLES = listOf(
        "plist_recently_added",
        "plist_most_played",
        "plist_recently_played_v2"
    )

    const val PLAYED_WHERE_CLAUSE = """
        EXISTS (
            SELECT 1 FROM plist_recently_played_v2 rp
            WHERE rp.guid = plist_recently_added.guid
              AND (
                  plist_recently_added.timestamp IS NULL
                  OR plist_recently_added.timestamp <= 0
                  OR rp.timestamp IS NULL
                  OR rp.timestamp <= 0
                  OR (CASE WHEN rp.timestamp > 100000000000 THEN rp.timestamp / 1000 ELSE rp.timestamp END)
                     >= (CASE WHEN plist_recently_added.timestamp > 100000000000 THEN plist_recently_added.timestamp / 1000 ELSE plist_recently_added.timestamp END)
              )
        )
        OR (
            NOT EXISTS (
                SELECT 1 FROM plist_recently_played_v2 rp2
                WHERE rp2.guid = plist_recently_added.guid
            )
            AND EXISTS (
                SELECT 1 FROM plist_most_played mp
                WHERE mp.guid = plist_recently_added.guid
                  AND mp.times_play > 0
            )
        )
    """

    const val SELECT_DB_PLAYED_GUIDS_SQL =
        "SELECT guid FROM plist_recently_added WHERE $PLAYED_WHERE_CLAUSE"

    const val SELECT_ALL_RECENTLY_ADDED_SQL =
        "SELECT guid, timestamp FROM plist_recently_added"

    const val COUNT_PLAYED_SQL =
        "SELECT COUNT(*) FROM plist_recently_added WHERE $PLAYED_WHERE_CLAUSE"

    const val DELETE_PLAYED_SQL =
        "DELETE FROM plist_recently_added WHERE $PLAYED_WHERE_CLAUSE"

    fun normalizeEpochSeconds(raw: Long): Long =
        if (raw > MS_EPOCH_THRESHOLD) raw / 1000L else raw

    fun isRecordedPlayedMatch(addedTimestamp: Long?, playedAtSec: Long): Boolean {
        if (addedTimestamp == null || addedTimestamp <= 0L || playedAtSec <= 0L) return true
        return normalizeEpochSeconds(playedAtSec) >= normalizeEpochSeconds(addedTimestamp)
    }

    fun buildDeleteStatements(hasDbPlayed: Boolean, extraRecordedGuids: List<Long>): List<String> = buildList {
        if (hasDbPlayed) add(DELETE_PLAYED_SQL)
        val distinct = extraRecordedGuids.distinct()
        var index = 0
        while (index < distinct.size) {
            val end = minOf(index + 200, distinct.size)
            val ids = distinct.subList(index, end).joinToString(",")
            add("DELETE FROM plist_recently_added WHERE guid IN ($ids)")
            index = end
        }
    }

    fun buildPan115InsertSql(guid: Long, timestamp: Long, preventPlayedBackflow: Boolean): String =
        if (!preventPlayedBackflow) {
            "INSERT OR IGNORE INTO plist_recently_added(guid,timestamp) VALUES ($guid,$timestamp)"
        } else {
            "INSERT OR IGNORE INTO plist_recently_added(guid,timestamp) " +
                "SELECT $guid,$timestamp WHERE NOT EXISTS (" +
                "SELECT 1 FROM plist_most_played mp WHERE mp.guid = $guid AND mp.times_play > 0" +
                ") AND NOT EXISTS (" +
                "SELECT 1 FROM plist_recently_played_v2 rp WHERE rp.guid = $guid)"
        }
}

internal object RecentlyAddedPlayedCodec {
    const val MAX_ENTRIES = 2000

    fun decode(raw: String?): LinkedHashMap<Long, Long> {
        val out = LinkedHashMap<Long, Long>()
        if (raw.isNullOrBlank()) return out
        for (token in raw.split(';')) {
            val sep = token.indexOf(':')
            if (sep <= 0 || sep >= token.lastIndex) continue
            val guid = token.substring(0, sep).toLongOrNull() ?: continue
            val ts = token.substring(sep + 1).toLongOrNull() ?: continue
            if (guid != 0L && ts > 0L) out[guid] = ts
        }
        trim(out)
        return out
    }

    fun encode(entries: Map<Long, Long>): String =
        entries.entries.joinToString(";") { "${it.key}:${it.value}" }

    fun record(entries: LinkedHashMap<Long, Long>, guid: Long, nowSec: Long, minRefreshSec: Long = 60L): Boolean {
        if (guid == 0L || nowSec <= 0L) return false
        val previous = entries[guid]
        if (previous != null && nowSec - previous < minRefreshSec) return false
        entries.remove(guid)
        entries[guid] = nowSec
        trim(entries)
        return true
    }

    private fun trim(entries: LinkedHashMap<Long, Long>) {
        while (entries.size > MAX_ENTRIES) {
            val eldest = entries.entries.iterator().next().key
            entries.remove(eldest)
        }
    }
}

internal sealed interface RecentlyAddedPruneQuery {
    data class Ready(
        val totalCount: Long,
        val hasDbPlayed: Boolean = totalCount > 0L,
        val extraRecordedGuids: List<Long> = emptyList()
    ) : RecentlyAddedPruneQuery

    data object RetryableError : RecentlyAddedPruneQuery
}

internal class RecentlyAddedPruneCoordinator(
    private val isEnabled: () -> Boolean,
    private val nowElapsedMs: () -> Long,
    private val schedule: (Long, () -> Unit) -> Unit,
    private val queryPending: () -> RecentlyAddedPruneQuery,
    private val execDeleteBatch: (List<String>) -> Boolean,
    private val onLocalCacheInvalidate: () -> Unit,
    private val reloadHostLibrary: () -> Boolean,
    private val log: (String) -> Unit,
    private val minLaunchCooldownMs: Long = 500L
) {
    private val armed = AtomicBoolean(true)
    private val sessionGeneration = AtomicInteger(0)
    private val lastConsumedAtMs = AtomicLong(Long.MIN_VALUE / 2)
    private val retryDelaysMs = listOf(800L, 600L, 1000L, 1500L, 2500L, 3500L)

    fun onCoreActivityDestroyed(isFinishing: Boolean, isChangingConfigurations: Boolean) {
        if (isFinishing && !isChangingConfigurations) rearm()
    }

    fun onCoreActivityMovedToBack() {
        rearm()
    }

    fun onServiceTaskRemoved() {
        rearm()
    }

    fun onCoreActivityCreated(hasSavedInstanceState: Boolean) {
        if (hasSavedInstanceState) armed.set(false)
    }

    fun onCoreActivityResumed(): Boolean = tryConsumeLaunch()

    private fun rearm() {
        armed.set(true)
        lastConsumedAtMs.set(Long.MIN_VALUE / 2)
    }

    private fun tryConsumeLaunch(): Boolean {
        if (!isEnabled()) return false
        val now = nowElapsedMs()
        if (now - lastConsumedAtMs.get() < minLaunchCooldownMs) return false
        if (!armed.compareAndSet(true, false)) return false

        lastConsumedAtMs.set(now)
        val token = sessionGeneration.incrementAndGet()
        scheduleAttempt(token, 0)
        return true
    }

    private fun scheduleAttempt(token: Int, attemptIndex: Int) {
        schedule(retryDelaysMs[attemptIndex]) { runAttempt(token, attemptIndex) }
    }

    private fun canAttempt(token: Int): Boolean =
        !armed.get() && token == sessionGeneration.get() && isEnabled()

    private fun runAttempt(token: Int, attemptIndex: Int) {
        if (!canAttempt(token)) return

        when (val result = queryPending()) {
            RecentlyAddedPruneQuery.RetryableError -> retry(token, attemptIndex)
            is RecentlyAddedPruneQuery.Ready -> {
                if (result.totalCount <= 0L || !canAttempt(token)) return
                val statements = RecentlyAddedPruneSql.buildDeleteStatements(
                    hasDbPlayed = result.hasDbPlayed,
                    extraRecordedGuids = result.extraRecordedGuids
                )
                if (statements.isEmpty()) return
                if (!execDeleteBatch(statements)) {
                    retry(token, attemptIndex)
                    return
                }
                onLocalCacheInvalidate()
                val reloaded = reloadHostLibrary()
                log("NeutronLyricHook: pruned ${result.totalCount} played tracks from recently added (reloaded=$reloaded)")
            }
        }
    }

    private fun retry(token: Int, attemptIndex: Int) {
        val next = attemptIndex + 1
        if (next < retryDelaysMs.size) {
            scheduleAttempt(token, next)
        } else {
            log("NeutronLyricHook: skipped recently-added prune: database unavailable after ${retryDelaysMs.size} attempts")
        }
    }
}

internal object RecentlyAddedPruner {
    private const val PREFERENCES = "neutron_recently_added"
    private const val ENABLED = "prune_played"
    private const val RECORDED_PLAYED = "recorded_played"
    const val DEFAULT_ENABLED = true

    @Volatile private var appContext: Context? = null
    private val playedLock = Any()
    private var playedLoaded = false
    private val recordedPlayed = LinkedHashMap<Long, Long>()

    private val executor by lazy {
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "Recently added prune").apply { isDaemon = true }
        }
    }

    private val coordinator = RecentlyAddedPruneCoordinator(
        isEnabled = { appContext?.let(::isEnabled) == true },
        nowElapsedMs = SystemClock::elapsedRealtime,
        schedule = { delay, task -> executor.schedule({ task() }, delay, TimeUnit.MILLISECONDS) },
        queryPending = { queryPending(appContext) },
        execDeleteBatch = { HookEntry.execHostSqlBatch(it) },
        onLocalCacheInvalidate = {
            LibrarySnapshot.invalidate()
            PlaybackStateStore.onLibraryDatabaseUpdated()
        },
        reloadHostLibrary = { HookEntry.reloadHostLibrary() },
        log = XposedBridge::log
    )

    fun isEnabled(context: Context): Boolean = preferences(context).getBoolean(ENABLED, DEFAULT_ENABLED)

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(ENABLED, enabled).apply()
    }

    fun onTrackPlayed(context: Context, guid: Long) {
        if (guid == 0L) return
        val app = context.applicationContext ?: context
        appContext = app
        val nowSec = System.currentTimeMillis() / 1000L
        val encoded = synchronized(playedLock) {
            ensureLoadedLocked(app)
            if (!RecentlyAddedPlayedCodec.record(recordedPlayed, guid, nowSec)) return
            RecentlyAddedPlayedCodec.encode(recordedPlayed)
        }
        preferences(app).edit().putString(RECORDED_PLAYED, encoded).apply()
    }

    fun isRecordedPlayed(context: Context, guid: Long): Boolean {
        if (guid == 0L) return false
        val app = context.applicationContext ?: context
        return synchronized(playedLock) {
            ensureLoadedLocked(app)
            recordedPlayed.containsKey(guid)
        }
    }

    fun onCoreActivityCreated(context: Context, hasSavedInstanceState: Boolean) {
        appContext = context.applicationContext ?: context
        coordinator.onCoreActivityCreated(hasSavedInstanceState)
    }

    fun onCoreActivityResumed(context: Context) {
        appContext = context.applicationContext ?: context
        coordinator.onCoreActivityResumed()
    }

    fun onCoreActivityMovedToBack() {
        coordinator.onCoreActivityMovedToBack()
    }

    fun onCoreActivityDestroyed(isFinishing: Boolean, isChangingConfigurations: Boolean) {
        coordinator.onCoreActivityDestroyed(isFinishing, isChangingConfigurations)
    }

    fun onServiceTaskRemoved() {
        coordinator.onServiceTaskRemoved()
    }

    private fun preferences(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private fun ensureLoadedLocked(context: Context) {
        if (playedLoaded) return
        playedLoaded = true
        recordedPlayed.putAll(RecentlyAddedPlayedCodec.decode(preferences(context).getString(RECORDED_PLAYED, null)))
    }

    private fun snapshotRecordedPlayed(context: Context): Map<Long, Long> = synchronized(playedLock) {
        ensureLoadedLocked(context)
        if (recordedPlayed.isEmpty()) emptyMap() else LinkedHashMap(recordedPlayed)
    }

    private fun queryPending(context: Context?): RecentlyAddedPruneQuery {
        val app = context ?: return RecentlyAddedPruneQuery.RetryableError
        val file = TrackCatalog.resolveDbFile(app) ?: return RecentlyAddedPruneQuery.RetryableError
        val flags = SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        val tables = RecentlyAddedPruneSql.REQUIRED_TABLES
        val placeholders = tables.joinToString(",") { "?" }
        val recorded = snapshotRecordedPlayed(app)

        return try {
            SQLiteDatabase.openDatabase(file.path, null, flags).use { db ->
                val hasRequiredTables = db.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ($placeholders)",
                    tables.toTypedArray()
                ).use { cursor -> cursor.moveToFirst() && cursor.getInt(0) == tables.size }
                if (!hasRequiredTables) return RecentlyAddedPruneQuery.RetryableError

                val dbPlayedGuids = HashSet<Long>()
                db.rawQuery(RecentlyAddedPruneSql.SELECT_DB_PLAYED_GUIDS_SQL, null).use { cursor ->
                    while (cursor.moveToNext()) dbPlayedGuids.add(cursor.getLong(0))
                }

                val extraRecorded = ArrayList<Long>()
                if (recorded.isNotEmpty()) {
                    db.rawQuery(RecentlyAddedPruneSql.SELECT_ALL_RECENTLY_ADDED_SQL, null).use { cursor ->
                        while (cursor.moveToNext()) {
                            val guid = cursor.getLong(0)
                            if (guid in dbPlayedGuids) continue
                            val playedAt = recorded[guid] ?: continue
                            val addedTs = if (cursor.isNull(1)) null else cursor.getLong(1)
                            if (RecentlyAddedPruneSql.isRecordedPlayedMatch(addedTs, playedAt)) {
                                extraRecorded.add(guid)
                            }
                        }
                    }
                }

                RecentlyAddedPruneQuery.Ready(
                    totalCount = (dbPlayedGuids.size + extraRecorded.size).toLong(),
                    hasDbPlayed = dbPlayedGuids.isNotEmpty(),
                    extraRecordedGuids = extraRecorded
                )
            }
        } catch (_: SQLiteException) {
            RecentlyAddedPruneQuery.RetryableError
        }
    }
}
