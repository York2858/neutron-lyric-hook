package io.github.neutronlyrichook

import io.github.neutronlyrichook.RecentlyAddedPruneQuery.Ready
import io.github.neutronlyrichook.RecentlyAddedPruneQuery.RetryableError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue

class RecentlyAddedPrunerTest {
    @Test fun coldLaunchPrunesAfterInitialDelayAndReloads() {
        val f = Fixture()
        f.query = { Ready(2) }
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(799)
        assertTrue(f.events.isEmpty())
        f.advanceBy(1)
        assertEquals(listOf("query", "delete", "invalidate", "reload"), f.events)
        assertEquals(listOf(listOf(RecentlyAddedPruneSql.DELETE_PLAYED_SQL)), f.writes)
        assertEquals(
            listOf("NeutronLyricHook: pruned 2 played tracks from recently added (reloaded=true)"),
            f.logs
        )
    }

    @Test fun noPlayedTracksMeansNoWriteOrReload() {
        val f = Fixture()
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(20_000)
        assertEquals(listOf("query"), f.events)
        assertTrue(f.tasks.isEmpty())
    }

    @Test fun recordedShortPlaysDeleteEvenWithoutDbHistoryRows() {
        val f = Fixture()
        f.query = { Ready(totalCount = 2, hasDbPlayed = false, extraRecordedGuids = listOf(-101L, 202L)) }
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(800)
        assertEquals(listOf("query", "delete", "invalidate", "reload"), f.events)
        assertEquals(
            listOf(listOf("DELETE FROM plist_recently_added WHERE guid IN (-101,202)")),
            f.writes
        )
    }

    @Test fun combinedDbPlayedAndRecordedShortPlaysDeleteInSingleBatch() {
        val f = Fixture()
        f.query = { Ready(totalCount = 3, hasDbPlayed = true, extraRecordedGuids = listOf(-99L)) }
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(800)
        assertEquals(
            listOf(
                listOf(
                    RecentlyAddedPruneSql.DELETE_PLAYED_SQL,
                    "DELETE FROM plist_recently_added WHERE guid IN (-99)"
                )
            ),
            f.writes
        )
    }

    @Test fun savedStateConfigurationChangesAndHomeResumeDoNotTriggerPrune() {
        val f = Fixture()
        // System state restore clears initial armed state before onResume.
        f.coordinator.onCoreActivityCreated(true)
        assertFalse(f.coordinator.onCoreActivityResumed())
        // Re-arm via finishing exit and consume normally.
        f.coordinator.onCoreActivityDestroyed(isFinishing = true, isChangingConfigurations = false)
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(3000)
        // Pressing Home only triggers onResume later without moveTaskToBack/onDestroy.
        assertFalse(f.coordinator.onCoreActivityResumed())
        // Rotation / system reclaim do not rearm.
        f.coordinator.onCoreActivityDestroyed(isFinishing = true, isChangingConfigurations = true)
        f.coordinator.onCoreActivityCreated(false)
        assertFalse(f.coordinator.onCoreActivityResumed())
        f.coordinator.onCoreActivityDestroyed(isFinishing = false, isChangingConfigurations = false)
        f.coordinator.onCoreActivityCreated(false)
        assertFalse(f.coordinator.onCoreActivityResumed())
        assertEquals(listOf("query"), f.events)
    }

    @Test fun moveTaskToBackAndResumePrunesImmediatelyWithoutWaiting() {
        val f = Fixture()
        f.query = { Ready(1) }
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(800)
        // User presses Back (Neutron calls moveTaskToBack) and reopens 200ms later.
        f.coordinator.onCoreActivityMovedToBack()
        f.advanceBy(200)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(800)
        assertEquals(2, f.writes.size)
    }

    @Test fun finishingRearmsAndImmediateReopenTriggersCleanly() {
        val f = Fixture()
        f.query = { Ready(1) }
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(800)
        f.coordinator.onCoreActivityDestroyed(isFinishing = true, isChangingConfigurations = false)
        f.advanceBy(100)
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(800)
        assertEquals(2, f.writes.size)
    }

    @Test fun lockscreenCreateWaitsForFirstRealResume() {
        val f = Fixture()
        f.query = { Ready(1) }
        // Created behind lockscreen (no onResume yet).
        f.coordinator.onCoreActivityCreated(false)
        f.advanceBy(10_000)
        assertTrue(f.events.isEmpty())
        // User unlocks and Activity resumes.
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(800)
        assertEquals(1, f.writes.size)
    }

    @Test fun taskRemovalRearmsAndOldRetryCannotRunInNewSession() {
        val f = Fixture()
        f.query = { RetryableError }
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(3000)
        assertEquals(listOf(800L, 1400L, 2400L), f.queryTimes)
        f.coordinator.onServiceTaskRemoved()
        f.query = { Ready(1) }
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(10_000)
        assertEquals(listOf(800L, 1400L, 2400L, 3800L), f.queryTimes)
        assertEquals(1, f.writes.size)
    }

    @Test fun finishingBeforeInitialDelayDiscardsAttemptUntilReopen() {
        val f = Fixture()
        f.query = { Ready(1) }
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.coordinator.onCoreActivityDestroyed(isFinishing = true, isChangingConfigurations = false)
        f.advanceBy(3000)
        assertTrue(f.events.isEmpty())
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(800)
        assertEquals(1, f.writes.size)
    }

    @Test fun mixedQueryAndDeleteFailuresExhaustSixAttemptsAtSpecifiedDelays() {
        val f = Fixture()
        f.query = { if (f.queryTimes.size % 2 == 1) RetryableError else Ready(4) }
        f.delete = { false }
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(20_000)
        assertEquals(listOf(800L, 1400L, 2400L, 3900L, 6400L, 9900L), f.queryTimes)
        assertEquals(3, f.writes.size)
        assertFalse("invalidate" in f.events)
        assertFalse("reload" in f.events)
        assertTrue(f.tasks.isEmpty())
        assertTrue(f.logs.single().contains("after 6 attempts"))
    }

    @Test fun successfulThirdAttemptEndsRetryChain() {
        val f = Fixture()
        f.query = { if (f.queryTimes.size == 1) RetryableError else Ready(4) }
        f.delete = { f.writes.size == 2 }
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.advanceBy(20_000)
        assertEquals(listOf(800L, 1400L, 2400L), f.queryTimes)
        assertEquals(listOf("query", "query", "delete", "query", "delete", "invalidate", "reload"), f.events)
        assertTrue(f.tasks.isEmpty())
    }

    @Test fun disabledLaunchSchedulesNothingAndDisablingDuringDelayCancelsWrite() {
        val f = Fixture()
        f.enabled = false
        f.coordinator.onCoreActivityCreated(false)
        assertFalse(f.coordinator.onCoreActivityResumed())
        f.advanceBy(10_000)
        f.enabled = true
        assertTrue(f.tasks.isEmpty())
        f.coordinator.onCoreActivityDestroyed(isFinishing = true, isChangingConfigurations = false)
        f.coordinator.onCoreActivityCreated(false)
        assertTrue(f.coordinator.onCoreActivityResumed())
        f.enabled = false
        f.advanceBy(800)
        assertTrue(f.events.isEmpty())
        assertTrue(f.tasks.isEmpty())
    }

    @Test fun playedCodecRoundTripsDeduplicatesAndBounds() {
        val map = LinkedHashMap<Long, Long>()
        assertTrue(RecentlyAddedPlayedCodec.record(map, -42L, 1700000100L))
        assertFalse(RecentlyAddedPlayedCodec.record(map, -42L, 1700000130L))
        assertTrue(RecentlyAddedPlayedCodec.record(map, -42L, 1700000200L))
        assertTrue(RecentlyAddedPlayedCodec.record(map, 99L, 1700000250L))
        val decoded = RecentlyAddedPlayedCodec.decode(RecentlyAddedPlayedCodec.encode(map))
        assertEquals(map, decoded)

        for (i in 1L..2050L) {
            RecentlyAddedPlayedCodec.record(map, i, 1700000300L + i)
        }
        assertEquals(RecentlyAddedPlayedCodec.MAX_ENTRIES, map.size)
        assertFalse(map.containsKey(-42L))
        assertTrue(map.containsKey(2050L))
    }

    @Test fun recordedPlayedTimestampNormalizesSecondsAndMillisAndProtectsReadds() {
        assertTrue(RecentlyAddedPruneSql.isRecordedPlayedMatch(null, 1700000100L))
        assertTrue(RecentlyAddedPruneSql.isRecordedPlayedMatch(0L, 1700000100L))
        assertTrue(RecentlyAddedPruneSql.isRecordedPlayedMatch(1700000000L, 1700000100L))
        assertTrue(RecentlyAddedPruneSql.isRecordedPlayedMatch(1700000000_000L, 1700000100L))
        assertFalse(RecentlyAddedPruneSql.isRecordedPlayedMatch(1700000500L, 1700000100L))
    }

    @Test fun pan115InsertKeepsLegacySqlAndGuardsBothHistoryTablesWhenEnabled() {
        assertEquals(
            "INSERT OR IGNORE INTO plist_recently_added(guid,timestamp) VALUES (-42,1700000000)",
            RecentlyAddedPruneSql.buildPan115InsertSql(-42, 1700000000, preventPlayedBackflow = false)
        )
        assertEquals(
            "INSERT OR IGNORE INTO plist_recently_added(guid,timestamp) " +
                "SELECT -42,1700000000 WHERE NOT EXISTS (" +
                "SELECT 1 FROM plist_most_played mp WHERE mp.guid = -42 AND mp.times_play > 0" +
                ") AND NOT EXISTS (" +
                "SELECT 1 FROM plist_recently_played_v2 rp WHERE rp.guid = -42)",
            RecentlyAddedPruneSql.buildPan115InsertSql(-42, 1700000000, preventPlayedBackflow = true)
        )
    }

    @Test fun countAndDeleteShareTimestampNormalizationAndReaddProtection() {
        val predicate = RecentlyAddedPruneSql.PLAYED_WHERE_CLAUSE
        assertEquals(
            "SELECT COUNT(*) FROM plist_recently_added WHERE $predicate",
            RecentlyAddedPruneSql.COUNT_PLAYED_SQL
        )
        assertEquals("DELETE FROM plist_recently_added WHERE $predicate", RecentlyAddedPruneSql.DELETE_PLAYED_SQL)
        for (timestamp in listOf("rp.timestamp", "plist_recently_added.timestamp")) {
            assertTrue(predicate.contains("$timestamp > 100000000000 THEN $timestamp / 1000"))
            assertTrue(predicate.contains("$timestamp IS NULL"))
            assertTrue(predicate.contains("$timestamp <= 0"))
        }
        assertTrue(predicate.contains(">= (CASE WHEN plist_recently_added.timestamp"))
        assertTrue(predicate.contains("NOT EXISTS (\n                SELECT 1 FROM plist_recently_played_v2 rp2"))
        assertTrue(predicate.contains("mp.times_play > 0"))
    }

    private class Fixture {
        data class Task(val at: Long, val run: () -> Unit)

        var enabled = true
        private var now = 0L
        val tasks = PriorityQueue(compareBy<Task> { it.at })
        val queryTimes = mutableListOf<Long>()
        val events = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val writes = mutableListOf<List<String>>()
        var query: () -> RecentlyAddedPruneQuery = { Ready(0) }
        var delete: () -> Boolean = { true }

        val coordinator = RecentlyAddedPruneCoordinator(
            isEnabled = { enabled },
            nowElapsedMs = { now },
            schedule = { delay, task -> tasks.add(Task(now + delay, task)) },
            queryPending = {
                events.add("query")
                queryTimes.add(now)
                query()
            },
            execDeleteBatch = { sqls ->
                events.add("delete")
                writes.add(sqls)
                delete()
            },
            onLocalCacheInvalidate = { events.add("invalidate") },
            reloadHostLibrary = {
                events.add("reload")
                true
            },
            log = { logs.add(it) }
        )

        fun advanceBy(duration: Long) {
            val target = now + duration
            while (true) {
                val next = tasks.peek()?.takeIf { it.at <= target } ?: break
                tasks.remove()
                now = next.at
                next.run()
            }
            now = target
        }
    }
}
