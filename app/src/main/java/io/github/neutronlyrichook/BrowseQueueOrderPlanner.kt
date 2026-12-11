package io.github.neutronlyrichook

data class QueueMoveOp(val fromGuid: Long, val toGuid: Long, val placeAfter: Boolean)

data class BrowsePlayOrderPlan(
    val containerType: Int,
    val containerGuid: Long,
    val clickedGuid: Long,
    val desiredGuids: List<Long>,
    val sortMode: BrowseSortMode
) {
    val containerKey: String get() = "$containerType:$containerGuid"
}

enum class LinearReorderOutcome {
    ALREADY_ORDERED,
    REORDERED_LIS,
    REORDERED_SEQUENTIAL_FALLBACK,
    SKIPPED_EMPTY_OR_SINGLE,
    SKIPPED_TOO_LARGE,
    SKIPPED_DUPLICATE_GUIDS,
    SKIPPED_SET_MISMATCH,
    ABORTED_CANCELLED,
    ABORTED_MOVE_FAILED,
    FAILED_VERIFY_MISMATCH
}

object BrowseQueueOrderPlanner {
    private val pTypeRegex = Regex("""PTYPE:(-?\d+)""")
    private val pGuidRegex = Regex("""PGUID:(-?\d+)""")
    private val zeroGuidContainerTypes = setOf(6, 11, 19, 20, 27)

    fun resolveContainerIdentity(item: LibraryBrowseItem): Pair<Int, Long> {
        val pType = pTypeRegex.find(item.playMediaId)?.groupValues?.get(1)?.toIntOrNull()
            ?: item.containerType
        val pGuid = pGuidRegex.find(item.playMediaId)?.groupValues?.get(1)?.toLongOrNull()
            ?: item.containerGuid
        return pType to pGuid
    }

    fun isValidContainer(pType: Int, pGuid: Long): Boolean =
        pType > 0 && (pGuid != 0L || pType in zeroGuidContainerTypes)

    fun containersMatch(liveType: Int, liveGuid: Long, expectedType: Int, expectedGuid: Long): Boolean =
        liveGuid == expectedGuid && (liveType == expectedType || (liveType in 9..10 && expectedType in 9..10))

    fun hasDuplicateGuids(guids: List<Long>): Boolean = guids.toSet().size != guids.size

    fun sameUniqueGuidSet(first: List<Long>, second: List<Long>): Boolean {
        if (first.size != second.size) return false
        val remaining = first.toHashSet()
        return remaining.size == first.size && second.all { remaining.remove(it) }
    }

    fun buildBrowsePlayOrderPlan(
        fullSortedItems: List<LibraryBrowseItem>,
        clickedItem: LibraryBrowseItem,
        sortMode: BrowseSortMode
    ): BrowsePlayOrderPlan? {
        if (clickedItem.isGroup || clickedItem.guid == 0L) return null
        val (pType, pGuid) = resolveContainerIdentity(clickedItem)
        if (!isValidContainer(pType, pGuid)) return null

        val desiredGuids = fullSortedItems.mapNotNull { item ->
            if (item.isGroup || item.guid == 0L) return@mapNotNull null
            val (itemType, itemGuid) = resolveContainerIdentity(item)
            item.guid.takeIf { containersMatch(itemType, itemGuid, pType, pGuid) }
        }
        if (desiredGuids.size < 2 || clickedItem.guid !in desiredGuids || hasDuplicateGuids(desiredGuids)) return null
        return BrowsePlayOrderPlan(pType, pGuid, clickedItem.guid, desiredGuids, sortMode)
    }

    fun planMinimalMovesLis(currentGuids: List<Long>, desiredGuids: List<Long>): List<QueueMoveOp> {
        if (desiredGuids.size < 2 || currentGuids == desiredGuids) return emptyList()
        if (!sameUniqueGuidSet(currentGuids, desiredGuids)) return emptyList()

        return planValidatedMoves(currentGuids, desiredGuids)
    }

    private fun planValidatedMoves(currentGuids: List<Long>, desiredGuids: List<Long>): List<QueueMoveOp> {
        val currentIndexes = HashMap<Long, Int>(currentGuids.size * 4 / 3 + 1)
        currentGuids.forEachIndexed { index, guid -> currentIndexes[guid] = index }
        val positions = IntArray(desiredGuids.size) { currentIndexes.getValue(desiredGuids[it]) }
        val tails = IntArray(positions.size)
        val previous = IntArray(positions.size) { -1 }
        var length = 0
        // 在目标顺序中找仍保持原队列相对顺序的最长子序列，留下这些节点可减少原生移动次数。
        for (index in positions.indices) {
            var low = 0
            var high = length
            while (low < high) {
                val mid = (low + high) / 2
                if (positions[tails[mid]] < positions[index]) low = mid + 1 else high = mid
            }
            if (low > 0) previous[index] = tails[low - 1]
            tails[low] = index
            if (low == length) length++
        }
        val kept = BooleanArray(positions.size)
        var index = tails[length - 1]
        while (index >= 0) {
            kept[index] = true
            index = previous[index]
        }
        val firstKept = kept.indexOfFirst { it }
        return buildList {
            for (i in desiredGuids.indices) {
                if (kept[i]) continue
                if (i == 0) {
                    add(QueueMoveOp(desiredGuids[i], desiredGuids[firstKept], placeAfter = false))
                } else {
                    add(QueueMoveOp(desiredGuids[i], desiredGuids[i - 1], placeAfter = true))
                }
            }
        }
    }

    fun planSequentialMoves(desiredGuids: List<Long>): List<QueueMoveOp> =
        (1 until desiredGuids.size).map { i ->
            QueueMoveOp(desiredGuids[i], desiredGuids[i - 1], placeAfter = true)
        }

    fun applyLinearOrder(
        desiredGuids: List<Long>,
        expectedType: Int,
        expectedGuid: Long,
        currentQueueProvider: () -> LiveActiveQueue?,
        moveTrack: ((fromGuid: Long, toGuid: Long, placeAfter: Boolean) -> Boolean)? = null,
        containerCheck: () -> Triple<Long, Int, Boolean>?,
        isCancelled: () -> Boolean,
        maxTracks: Int = Int.MAX_VALUE,
        moveBatch: ((LiveActiveQueue, List<QueueMoveOp>) -> Boolean)? = null,
        initialQueue: LiveActiveQueue? = null
    ): LinearReorderOutcome {
        if (desiredGuids.size < 2) return LinearReorderOutcome.SKIPPED_EMPTY_OR_SINGLE
        if (desiredGuids.size > maxTracks) return LinearReorderOutcome.SKIPPED_TOO_LARGE
        if (isCancelled()) return LinearReorderOutcome.ABORTED_CANCELLED
        val initial = (initialQueue ?: currentQueueProvider())?.takeIf { it.guids.isNotEmpty() }
            ?: return LinearReorderOutcome.ABORTED_MOVE_FAILED

        fun matches(pType: Int, pGuid: Long, shuffled: Boolean): Boolean =
            !shuffled && containersMatch(pType, pGuid, expectedType, expectedGuid)

        fun stillLinear(live: LiveActiveQueue? = null): Boolean {
            if (isCancelled() || (live != null && !matches(live.pType, live.pGuid, live.isShuffled))) return false
            val (pGuid, pType, shuffled) = containerCheck() ?: return false
            return matches(pType, pGuid, shuffled) && !isCancelled()
        }

        if (!stillLinear(initial)) return LinearReorderOutcome.ABORTED_CANCELLED
        // 原生查找只取同 GUID 的第一个节点，所以两边都必须没有重复项且歌曲集合相同。
        if (!sameUniqueGuidSet(initial.guids, desiredGuids)) {
            return if (hasDuplicateGuids(initial.guids) || hasDuplicateGuids(desiredGuids)) {
                LinearReorderOutcome.SKIPPED_DUPLICATE_GUIDS
            } else LinearReorderOutcome.SKIPPED_SET_MISMATCH
        }
        if (initial.guids == desiredGuids) return LinearReorderOutcome.ALREADY_ORDERED

        fun applyMoves(fromQueue: LiveActiveQueue, moves: List<QueueMoveOp>): LinearReorderOutcome? {
            if (moveBatch != null) {
                if (isCancelled()) return LinearReorderOutcome.ABORTED_CANCELLED
                return if (moveBatch(fromQueue, moves)) null else LinearReorderOutcome.ABORTED_MOVE_FAILED
            }
            if (moveTrack == null) return LinearReorderOutcome.ABORTED_MOVE_FAILED
            for ((i, move) in moves.withIndex()) {
                if (isCancelled() || (i % 32 == 0 && !stillLinear())) {
                    return LinearReorderOutcome.ABORTED_CANCELLED
                }
                if (!moveTrack(move.fromGuid, move.toGuid, move.placeAfter)) {
                    return LinearReorderOutcome.ABORTED_MOVE_FAILED
                }
            }
            return null
        }

        applyMoves(initial, planValidatedMoves(initial.guids, desiredGuids))?.let { return it }
        val afterLis = currentQueueProvider()
        if (!stillLinear(afterLis)) return LinearReorderOutcome.ABORTED_CANCELLED
        if (afterLis?.guids == desiredGuids) return LinearReorderOutcome.REORDERED_LIS
        if (afterLis == null || !sameUniqueGuidSet(afterLis.guids, desiredGuids)) {
            return LinearReorderOutcome.FAILED_VERIFY_MISMATCH
        }

        // 跨子组移动最后一首歌时，原生会移动整个子组。按目标顺序逐首接到前一首后面可补齐顺序。
        applyMoves(afterLis, planSequentialMoves(desiredGuids))?.let { return it }
        val afterFallback = currentQueueProvider()
        if (!stillLinear(afterFallback)) return LinearReorderOutcome.ABORTED_CANCELLED
        return if (afterFallback?.guids == desiredGuids) {
            LinearReorderOutcome.REORDERED_SEQUENTIAL_FALLBACK
        } else {
            LinearReorderOutcome.FAILED_VERIFY_MISMATCH
        }
    }
}
