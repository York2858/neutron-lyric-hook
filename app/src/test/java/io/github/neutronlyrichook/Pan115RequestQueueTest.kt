package io.github.neutronlyrichook

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Pan115RequestQueueTest {
    @Test fun twoSlotsPrioritizePlaybackAndPreserveFifoAtSamePriority() {
        val queue = Pan115RequestQueue(normalSpacing = 0)
        val gateA = CountDownLatch(1)
        val gateB = CountDownLatch(1)
        val started = CountDownLatch(2)
        val order = CopyOnWriteArrayList<String>()
        val a = work { queue.run(Pan115Priority.BACKGROUND) { started.countDown(); gateA.await() } }
        val b = work { queue.run(Pan115Priority.BACKGROUND) { started.countDown(); gateB.await() } }
        val waiting = mutableListOf<Thread>()
        try {
            assertTrue(started.await(3, SECONDS))
            fun enqueue(name: String, priority: Pan115Priority) {
                val t = work { queue.run(priority) { order.add(name) } }
                waiting.add(t)
                awaitWaiting(t)
            }
            enqueue("scan1", Pan115Priority.BACKGROUND)
            enqueue("scan2", Pan115Priority.BACKGROUND)
            enqueue("browser", Pan115Priority.INTERACTIVE)
            enqueue("playback", Pan115Priority.PLAYBACK)
            assertTrue(order.isEmpty())
            gateA.countDown()
            waiting.forEach { it.join(3000); assertFalse(it.isAlive) }
            assertEquals(listOf("playback", "browser", "scan1", "scan2"), order)
        } finally {
            gateA.countDown()
            gateB.countDown()
            (waiting + a + b).forEach { it.join(3000) }
        }
    }

    @Test fun rateLimitRejectsWaitingAndNewWritesWithoutReplay() {
        val queue = Pan115RequestQueue(normalSpacing = 0)
        val gate = CountDownLatch(1)
        val started = CountDownLatch(2)
        val blockers = (1..2).map {
            work { queue.run(Pan115Priority.INTERACTIVE) { started.countDown(); gate.await() } }
        }
        val failure = AtomicReference<Exception>()
        var awaiting: Thread? = null
        try {
            assertTrue(started.await(3, SECONDS))
            val waiting = work {
                try {
                    queue.run(Pan115Priority.INTERACTIVE, Pan115Write.MUTATION) { error("Waiting write was replayed") }
                } catch (error: Exception) {
                    failure.set(error)
                }
            }
            awaiting = waiting
            awaitWaiting(waiting)
            val throttled = Pan115Exception(Pan115Problem.RATE_LIMITED, 429)
            queue.backOff(10_000, throttled)
            waiting.join(3000)
            assertSame(throttled, failure.get())
            val immediate = assertThrows(Pan115Exception::class.java) {
                queue.run(Pan115Priority.PLAYBACK) { error("Blocked read ran") }
            }
            assertSame(throttled, immediate)
        } finally {
            gate.countDown()
            blockers.forEach { it.join(3000) }
            awaiting?.join(3000)
        }
    }

    private fun work(action: () -> Unit) = Thread(action).apply { isDaemon = true; start() }

    private fun awaitWaiting(thread: Thread) {
        val stop = System.nanoTime() + 3_000_000_000L
        while (thread.state != Thread.State.WAITING && System.nanoTime() < stop) Thread.yield()
        assertEquals(Thread.State.WAITING, thread.state)
    }
}
