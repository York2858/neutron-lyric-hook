package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedBrowseQueueOrderTest {
    private val saved = SavedBrowseQueueOrder(9, 123L, BrowseSortMode.TITLE_ASC, listOf(1L, 2L, 3L))
    private val live = LiveActiveQueue(123L, 10, false, 2L, 1, listOf(3L, 2L, 1L))

    @Test
    fun restoresTheOrderAroundTheCurrentTrack() {
        val plan = saved.restorePlan(live)
        assertEquals(2L, plan?.clickedGuid)
        assertEquals(saved.guids, plan?.desiredGuids)
    }

    @Test
    fun leavesOtherContainersShuffleAndChangedMembershipAlone() {
        assertNull(saved.restorePlan(live.copy(pGuid = 456L)))
        assertNull(saved.restorePlan(live.copy(isShuffled = true)))
        assertNull(saved.restorePlan(live.copy(guids = listOf(3L, 2L))))
        assertNull(saved.restorePlan(live.copy(guids = listOf(4L, 2L, 1L))))
        assertNull(saved.restorePlan(live.copy(currentIndex = -1)))
    }

    @Test
    fun confirmsTheContainerAndMembershipBeforeRestoringItsPlaybackMode() {
        val shuffled = live.copy(isShuffled = true)
        assertTrue(saved.matches(shuffled))
        assertFalse(saved.matches(shuffled.copy(pGuid = 456L)))
        assertFalse(saved.matches(shuffled.copy(guids = listOf(4L, 2L, 1L))))
    }
}
