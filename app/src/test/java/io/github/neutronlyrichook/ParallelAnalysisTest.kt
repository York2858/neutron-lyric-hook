package io.github.neutronlyrichook

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParallelAnalysisTest {
    @Test fun albumMatchesSerialOrderAfterOutOfOrderWorkerCompletion() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            for (mode in listOf(AnalysisMode.PEAK, AnalysisMode.R128)) {
                val first = measurement(mode, 0.8, 0.7, 0.06, 0.0001)
                val second = measurement(mode, 0.5, 1.03, 0.037, 0.012, 0.051)
                val secondRecorded = CountDownLatch(1)
                val results = ParallelAlbumResults<String>()
                val firstWorker = pool.submit {
                    assertTrue(secondRecorded.await(5, TimeUnit.SECONDS))
                    results.record(1, first, "first")
                }
                val secondWorker = pool.submit {
                    results.record(2, second, "second")
                    secondRecorded.countDown()
                }
                firstWorker.get(5, TimeUnit.SECONDS)
                secondWorker.get(5, TimeUnit.SECONDS)

                val (gain, files) = results.finish(mode, listOf(1, 2))
                assertEquals(GainMeasurement.album(mode, listOf(first, second)), gain)
                assertEquals(listOf("first", "second"), files)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun incompleteAlbumKeepsSuccessfulLocalFilesForTrackTags() {
        val results = ParallelAlbumResults<String>()
        results.record(2, measurement(AnalysisMode.PEAK, 0.5, 0.9), "local")
        results.record(3, measurement(AnalysisMode.PEAK, 0.8, 0.7), null)

        val (gain, files) = results.finish(AnalysisMode.PEAK, listOf(1, 2, 3))
        assertNull(gain)
        assertEquals(listOf("local"), files)
    }

    @Test fun cancellationStopsSubmissionAndModeChangeRemainsFatal() {
        val calls = AtomicInteger()
        val control = ParallelAnalysisControl { calls.incrementAndGet() }
        assertFalse(control.handleStatus(-1))
        assertFalse(control.handleStatus(-4))
        assertFalse(control.halted)
        assertTrue(control.handleStatus(1))
        assertTrue(control.handleStatus(1))
        assertTrue(control.halted)
        assertNull(control.fatalError)
        assertEquals(1, calls.get())

        assertTrue(control.handleStatus(-2))
        assertTrue(control.handleStatus(-2))
        assertEquals("中子增益设置已改变，请重新开始", control.fatalError)
        assertEquals(2, calls.get())
    }

    @Test fun cloudDisconnectKeepsItsReasonWhenActiveWorkersCancel() {
        val calls = AtomicInteger()
        val control = ParallelAnalysisControl { calls.incrementAndGet() }
        control.interruptCloud()
        assertTrue(control.handleStatus(1))
        assertTrue(control.halted)
        assertEquals(" · 115 会话或流式代理已断开", control.interrupted)
        assertEquals(1, calls.get())
    }

    private fun measurement(mode: AnalysisMode, gain: Double, peak: Double, vararg blocks: Double) =
        checkNotNull(GainMeasurement.read(mode, doubleArrayOf(gain, peak, -18.0, *blocks)))
}
