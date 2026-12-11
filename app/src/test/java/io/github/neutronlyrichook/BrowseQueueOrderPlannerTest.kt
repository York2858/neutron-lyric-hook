package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BrowseQueueOrderPlannerTest {
    private val planner = BrowseQueueOrderPlanner

    @Test
    fun resolvesContainerFromMediaIdAndFallsBackForMissingFields() {
        val item = track(1L, type = 2, containerGuid = 14L)
        assertEquals(11 to 0L, planner.resolveContainerIdentity(item.copy(playMediaId = "PGUID:0;PTYPE:11;EGUID:1;EPRGR:0!")))
        assertEquals(9 to 14L, planner.resolveContainerIdentity(item.copy(playMediaId = "PTYPE:9;EGUID:1")))
        assertEquals(2 to -21L, planner.resolveContainerIdentity(item.copy(playMediaId = "PGUID:-21;EGUID:1")))
        assertEquals(2 to 14L, planner.resolveContainerIdentity(item))
    }

    @Test
    fun validatesContainersAndMatchesAlbumAliases() {
        for (pType in listOf(6, 11, 19, 20, 27)) {
            assertTrue(planner.isValidContainer(pType, 0L))
        }
        assertTrue(planner.isValidContainer(2, -25L))
        assertFalse(planner.isValidContainer(2, 0L))
        assertFalse(planner.isValidContainer(0, 25L))
        assertTrue(planner.containersMatch(11, 0L, 11, 0L))
        assertTrue(planner.containersMatch(9, 25L, 10, 25L))
        assertTrue(planner.containersMatch(10, 25L, 9, 25L))
        assertFalse(planner.containersMatch(9, 25L, 10, 26L))
        assertFalse(planner.containersMatch(9, 25L, 11, 25L))
    }

    @Test
    fun buildsPlanInDisplayOrderForTracksInClickedContainer() {
        val albumGuid = 25L
        val clicked = track(2L, type = 9, containerGuid = albumGuid)
        val displayed = listOf(
            track(3L, type = 10, containerGuid = albumGuid),
            track(4L, type = 9, containerGuid = albumGuid).copy(isGroup = true),
            track(0L, type = 9, containerGuid = albumGuid),
            track(5L, type = 9, containerGuid = 999L),
            clicked,
            track(6L, type = 9, containerGuid = albumGuid).copy(playMediaId = "PTYPE:11;PGUID:0"),
            track(1L, type = 9, containerGuid = albumGuid)
        )

        val plan = planner.buildBrowsePlayOrderPlan(displayed, clicked, BrowseSortMode.TITLE_ASC)
        assertEquals(BrowsePlayOrderPlan(9, albumGuid, 2L, listOf(3L, 2L, 1L), BrowseSortMode.TITLE_ASC), plan)
        assertEquals("9:$albumGuid", plan?.containerKey)
    }

    @Test
    fun skipsInvalidClicksAndIncompletePlans() {
        val clicked = track(1L)
        val other = track(2L)
        val sort = BrowseSortMode.NEUTRON_DEFAULT

        assertNull(planner.buildBrowsePlayOrderPlan(listOf(clicked, other), track(3L), sort))
        assertNull(planner.buildBrowsePlayOrderPlan(listOf(clicked), clicked, sort))
        assertNull(planner.buildBrowsePlayOrderPlan(listOf(clicked, other), clicked.copy(isGroup = true), sort))
        assertNull(planner.buildBrowsePlayOrderPlan(listOf(clicked, other), clicked.copy(guid = 0L), sort))
        val invalidContainer = clicked.copy(containerType = 2, containerGuid = 0L)
        assertNull(planner.buildBrowsePlayOrderPlan(listOf(invalidContainer, other), invalidContainer, sort))
    }

    @Test
    fun plansZeroOneAndNMinusOneMovesForTypicalOrders() {
        val current = (1L..5L).toList()
        assertTrue(planner.planMinimalMovesLis(current, current).isEmpty())
        assertTrue(planner.planMinimalMovesLis(listOf(1L), listOf(1L)).isEmpty())
        val movedToFront = listOf(5L, 1L, 2L, 3L, 4L)
        assertEquals(listOf(QueueMoveOp(5L, 1L, placeAfter = false)), planner.planMinimalMovesLis(current, movedToFront))
        val movedInMiddle = listOf(1L, 3L, 4L, 2L, 5L)
        assertEquals(listOf(QueueMoveOp(2L, 4L, placeAfter = true)), planner.planMinimalMovesLis(current, movedInMiddle))
        assertEquals(current.size - 1, planner.planMinimalMovesLis(current, current.reversed()).size)
    }

    @Test
    fun lisMovesProduceExactOrderInSingleSubgroup() {
        val current = (1L..12L).toList()
        val desired = listOf(8L, 11L, 2L, 9L, 1L, 4L, 7L, 12L, 5L, 6L, 3L, 10L)
        val queue = FakeSubgroupQueue(listOf(current))
        for (move in planner.planMinimalMovesLis(current, desired)) {
            assertTrue(queue.move(move.fromGuid, move.toGuid, move.placeAfter))
        }
        assertEquals(desired, queue.guids)
    }

    @Test
    fun sequentialFallbackRepairsSingletonSubgroupCounterexample() {
        val queue = FakeSubgroupQueue(listOf(listOf(1L, 2L), listOf(3L)))
        val desired = listOf(1L, 3L, 2L)

        assertEquals(LinearReorderOutcome.REORDERED_SEQUENTIAL_FALLBACK, applyOrder(queue, desired))
        assertEquals(desired, queue.guids)
    }

    @Test
    fun reachesExactOrderAcrossFiftyDeterministicSubgroupLayouts() {
        val random = Random(42)
        repeat(50) { iteration ->
            val current = (1L..(9L + iteration % 12)).shuffled(random)
            val desired = current.shuffled(random)
            val groups = mutableListOf<List<Long>>()
            var start = 0
            while (start < current.size) {
                val end = (start + random.nextInt(1, 5)).coerceAtMost(current.size)
                groups.add(current.subList(start, end))
                start = end
            }
            val queue = FakeSubgroupQueue(groups)

            val outcome = applyOrder(queue, desired)
            assertTrue(
                "iteration $iteration, groups $groups, desired $desired, outcome $outcome",
                outcome == LinearReorderOutcome.REORDERED_LIS ||
                    outcome == LinearReorderOutcome.REORDERED_SEQUENTIAL_FALLBACK
            )
            assertEquals("iteration $iteration", desired, queue.guids)
        }
    }

    @Test
    fun skipsSmallLargeDuplicateAndDifferentGuidSetsWithoutMoving() {
        val queue = FakeSubgroupQueue(listOf(listOf(1L, 2L, 3L)))
        val unexpectedMove = { _: Long, _: Long, _: Boolean -> error("Unexpected native move") }

        assertEquals(LinearReorderOutcome.SKIPPED_EMPTY_OR_SINGLE, applyOrder(queue, emptyList(), moveTrack = unexpectedMove))
        assertEquals(LinearReorderOutcome.SKIPPED_EMPTY_OR_SINGLE, applyOrder(queue, listOf(1L), moveTrack = unexpectedMove))
        assertEquals(LinearReorderOutcome.SKIPPED_TOO_LARGE, applyOrder(queue, listOf(1L, 2L, 3L), unexpectedMove, maxTracks = 2))
        assertEquals(LinearReorderOutcome.SKIPPED_DUPLICATE_GUIDS, applyOrder(queue, listOf(1L, 2L, 2L), unexpectedMove))
        assertEquals(LinearReorderOutcome.SKIPPED_SET_MISMATCH, applyOrder(queue, listOf(1L, 2L, 4L), unexpectedMove))
        assertEquals(LinearReorderOutcome.ALREADY_ORDERED, applyOrder(queue, queue.guids, unexpectedMove))

        val duplicateQueue = FakeSubgroupQueue(listOf(listOf(1L, 2L), listOf(2L)))
        assertEquals(LinearReorderOutcome.SKIPPED_DUPLICATE_GUIDS, applyOrder(duplicateQueue, listOf(1L, 2L, 3L), unexpectedMove))
        assertFalse(planner.sameUniqueGuidSet(listOf(1L, 1L), listOf(1L, 1L)))
    }

    @Test
    fun abortsOnCancellationBetweenMoves() {
        val queue = FakeSubgroupQueue(listOf(listOf(1L, 2L, 3L, 4L)))
        var moves = 0
        val outcome = applyOrder(
            queue,
            queue.guids.reversed(),
            moveTrack = { from, to, after ->
                moves++
                queue.move(from, to, after)
            },
            isCancelled = { moves > 0 }
        )
        assertEquals(LinearReorderOutcome.ABORTED_CANCELLED, outcome)
        assertEquals(1, moves)
    }

    @Test
    fun stopsAtContainerCheckpointWhenNativeEntersShuffle() {
        val queue = FakeSubgroupQueue(listOf((1L..66L).toList()))
        var moves = 0
        val outcome = applyOrder(
            queue,
            queue.guids.reversed(),
            moveTrack = { from, to, after ->
                moves++
                queue.move(from, to, after)
            },
            containerCheck = { Triple(CONTAINER_GUID, CONTAINER_TYPE, moves >= 32) }
        )
        assertEquals(LinearReorderOutcome.ABORTED_CANCELLED, outcome)
        assertEquals(32, moves)
    }

    @Test
    fun abortsOnMissingQueueAndNativeMoveFailure() {
        val empty = FakeSubgroupQueue(emptyList())
        val queue = FakeSubgroupQueue(listOf(listOf(1L, 2L)))
        val desired = listOf(2L, 1L)
        assertEquals(LinearReorderOutcome.ABORTED_MOVE_FAILED, applyOrder(empty, desired))
        assertEquals(
            LinearReorderOutcome.ABORTED_MOVE_FAILED,
            applyOrder(queue, desired, moveTrack = { _, _, _ -> false })
        )
    }

    @Test
    fun reportsVerificationFailureWhenMovesCannotChangeReadback() {
        val queue = FakeSubgroupQueue(listOf(listOf(1L, 2L, 3L)))
        assertEquals(
            LinearReorderOutcome.FAILED_VERIFY_MISMATCH,
            applyOrder(queue, listOf(2L, 1L, 3L), moveTrack = { _, _, _ -> true })
        )
    }

    private fun track(guid: Long, type: Int = CONTAINER_TYPE, containerGuid: Long = CONTAINER_GUID) =
        LibraryBrowseItem(isGroup = false, title = "Track $guid", guid = guid, containerType = type, containerGuid = containerGuid)

    private fun applyOrder(
        queue: FakeSubgroupQueue,
        desired: List<Long>,
        moveTrack: (Long, Long, Boolean) -> Boolean = queue::move,
        isCancelled: () -> Boolean = { false },
        containerCheck: () -> Triple<Long, Int, Boolean> = { Triple(CONTAINER_GUID, CONTAINER_TYPE, false) },
        maxTracks: Int = 1500
    ): LinearReorderOutcome = planner.applyLinearOrder(
        desiredGuids = desired,
        expectedType = CONTAINER_TYPE,
        expectedGuid = CONTAINER_GUID,
        currentQueueProvider = queue::read,
        moveTrack = moveTrack,
        containerCheck = containerCheck,
        isCancelled = isCancelled,
        maxTracks = maxTracks
    )

    private class FakeSubgroupQueue(groups: List<List<Long>>) {
        private val subgroups = groups.map { it.toMutableList() }.toMutableList()
        val guids: List<Long> get() = subgroups.flatten()

        fun read(): LiveActiveQueue? = guids.takeIf { it.isNotEmpty() }?.let {
            LiveActiveQueue(CONTAINER_GUID, CONTAINER_TYPE, false, it.first(), 0, it)
        }

        fun move(fromGuid: Long, toGuid: Long, placeAfter: Boolean): Boolean {
            val source = subgroups.firstOrNull { fromGuid in it } ?: return false
            val target = subgroups.firstOrNull { toGuid in it } ?: return false
            if (fromGuid == toGuid) return false
            val offset = if (placeAfter) 1 else 0
            // 和原生线性队列一致，跨组移动最后一首时保留子组节点，将整组挪到目标组旁边。
            if (source !== target && source.size == 1) {
                subgroups.remove(source)
                subgroups.add(subgroups.indexOf(target) + offset, source)
            } else {
                source.remove(fromGuid)
                target.add(target.indexOf(toGuid) + offset, fromGuid)
            }
            return true
        }
    }

    private companion object {
        const val CONTAINER_TYPE = 11
        const val CONTAINER_GUID = 0L
    }
}
