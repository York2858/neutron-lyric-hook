package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class QueueRepositoryTest {
    @Test
    fun liveQueueStartsWithTheCurrentTrackAndKeepsTheNextTracksInOrder() {
        val guids = (1L..10_000L).toList()
        val live = LiveActiveQueue(23L, 9, false, 9_999L, 9_998, guids)

        val ordered = QueueRepository.orderLiveQueueGuids(live, live.currentGuid)

        assertEquals(listOf(9_999L, 10_000L) + (1L..9_998L).toList(), ordered)
    }

    @Test
    fun liveQueueUsesThePlayingGuidWhenTheNativeCursorLags() {
        val guids = listOf(10L, 20L, 30L, 40L)
        val live = LiveActiveQueue(23L, 9, true, 20L, 1, guids)

        assertEquals(listOf(30L, 40L, 10L, 20L), QueueRepository.orderLiveQueueGuids(live, 30L))
        assertSame(guids, QueueRepository.orderLiveQueueGuids(live, 99L))
    }

    @Test
    fun fallbackQueueStartsWithTheCurrentTrack() {
        val tracks = (1L..4L).map { QueueTrackItem(it, "Track $it", "Artist", "Album") }

        val ordered = QueueRepository.orderQueueItems(tracks, 2L, shuffleEnabled = false, shuffleSeed = 0L)

        assertEquals(listOf(2L, 3L, 4L, 1L), ordered.map { it.guid })
    }

    @Test
    fun shuffledFallbackKeepsTheGeneratedOrderAroundTheCurrentTrack() {
        val tracks = (1L..5L).map { QueueTrackItem(it, "Track $it", "Artist", "Album") }
        val shuffled = QueueRepository.orderQueueItems(tracks, 0L, shuffleEnabled = true, shuffleSeed = 17L)
        val current = shuffled.last().guid

        val ordered = QueueRepository.orderQueueItems(tracks, current, shuffleEnabled = true, shuffleSeed = 17L)

        assertEquals(listOf(shuffled.last()) + shuffled.dropLast(1), ordered)
    }
}
