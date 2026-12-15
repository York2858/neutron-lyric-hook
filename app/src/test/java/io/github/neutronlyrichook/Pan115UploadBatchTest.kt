package io.github.neutronlyrichook

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class Pan115UploadBatchTest {
    @Test(timeout = 5000) fun threeTransfersOverlapAndCommitOnProducerBeforeSameName() {
        val owner = Thread.currentThread()
        val started = CountDownLatch(3)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val done = mutableSetOf<Int>()
        Pan115UploadBatch(3, Pan115Cancellation()).use { batch ->
            repeat(8) { i ->
                batch.submit("42" to "$i.flac", {
                    val count = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, count) }
                    started.countDown()
                    check(started.await(2, TimeUnit.SECONDS))
                    active.decrementAndGet()
                    i == 0
                }) {
                    assertSame(owner, Thread.currentThread())
                    assertEquals(i == 0, it.getOrThrow())
                    assertTrue(done.add(i))
                }
            }
            batch.awaitName("42" to "7.flac")
            assertTrue(7 in done)
        }
        assertEquals(3, peak.get())
        assertEquals(8, done.size)
    }

    @Test(timeout = 5000) fun cancelDisconnectsEveryActiveTransferAndRejectsNewOnes() {
        val cancel = Pan115Cancellation()
        val started = CountDownLatch(3)
        val calls = AtomicInteger()
        val ended = AtomicInteger()
        val failure = runCatching {
            Pan115UploadBatch(3, cancel).use { batch ->
                repeat(3) { i ->
                    batch.submit("42" to "$i", {
                        val stop = CountDownLatch(1)
                        cancel.withDisconnect({ calls.incrementAndGet(); stop.countDown() }) {
                            started.countDown()
                            check(stop.await(2, TimeUnit.SECONDS))
                            cancel.check()
                            false
                        }
                    }) {
                        assertEquals(Pan115Problem.CANCELLED, (it.exceptionOrNull() as Pan115Exception).problem)
                        ended.incrementAndGet()
                    }
                }
                assertTrue(started.await(2, TimeUnit.SECONDS))
                cancel.cancel()
                cancel.cancel()
            }
        }.exceptionOrNull()
        assertEquals(Pan115Problem.CANCELLED, (failure as Pan115Exception).problem)
        assertEquals(3, calls.get())
        assertEquals(3, ended.get())
        assertTrue(runCatching { cancel.withDisconnect({}) { fail() } }.exceptionOrNull() is Pan115Exception)
    }

    @Test(timeout = 5000) fun ordinaryFailureAllowsRetryButThrottleStopsBatch() {
        val outcomes = mutableListOf<Boolean>()
        val error = runCatching {
            Pan115UploadBatch(1, Pan115Cancellation()).use { batch ->
                val key = "42" to "same.flac"
                batch.submit(key, { throw Pan115Exception(Pan115Problem.NETWORK) }) { outcomes += it.isSuccess }
                batch.awaitName(key)
                batch.submit(key, { true }) { outcomes += it.isSuccess }
                batch.awaitName(key)
                batch.submit(key, { throw Pan115Exception(Pan115Problem.RATE_LIMITED) }) { outcomes += it.isSuccess }
            }
        }.exceptionOrNull()
        assertEquals(Pan115Problem.RATE_LIMITED, (error as Pan115Exception).problem)
        assertEquals(listOf(false, true, false), outcomes)
    }

    @Test(timeout = 5000) fun producerThrottleAbortsTransferAndPreservesOriginalError() {
        val cancel = Pan115Cancellation()
        val started = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        var committed = false
        val error = runCatching {
            Pan115UploadBatch(1, cancel).use { batch ->
                batch.submit("42" to "song", {
                    cancel.withDisconnect(disconnected::countDown) {
                        started.countDown()
                        check(disconnected.await(2, TimeUnit.SECONDS))
                        cancel.check()
                        false
                    }
                }) { committed = it.isFailure }
                assertTrue(started.await(2, TimeUnit.SECONDS))
                batch.stop(Pan115Exception(Pan115Problem.RATE_LIMITED, 429))
            }
        }.exceptionOrNull()
        assertTrue(committed)
        assertEquals(429, (error as Pan115Exception).code)
    }

    @Test fun speedExcludesHashTimeAndCountsConcurrentWritesAndRetries() {
        var now = 0L
        val meter = Pan115UploadMeter(2, 10000) { now }
        val items = (1L..2L).map { Pan115UploadItem(it, "7", "42", "", "$it", emptyList(), 5000, true) }
        items.forEach(meter::begin)
        now += 10_000_000_000L
        assertEquals(0L, meter.snapshot(2).bytesPerSecond)
        for (id in 1L..2L) {
            meter.phase(id, Pan115UploadStage.SEND)
            meter.sent(id, 0)
        }
        now += 500_000_000
        meter.sent(1, 300)
        meter.sent(2, 200)
        assertEquals(1000L, meter.snapshot(2).bytesPerSecond)
        meter.sent(1, 0)
        meter.sent(1, 300)
        now += 500_000_000
        val retried = meter.snapshot(2)
        assertEquals(800L, retried.bytesPerSecond)
        assertEquals(0.05, retried.fraction, 0.0001)
        now += 500_000_000L
        assertTrue(meter.snapshot(2).bytesPerSecond > 0L)
        now += 3_000_000_000L
        assertEquals(0L, meter.snapshot(2).bytesPerSecond)
        items.forEach { meter.finish(it, Pan115UploadState.DONE) }
        assertEquals(0L, meter.snapshot(2).bytesPerSecond)
        assertEquals(2, meter.snapshot(2).done)
    }

    @Test fun burstIsSmoothedWithoutInventingProgressAndSlotsStayStable() {
        var now = 0L
        val meter = Pan115UploadMeter(2, 3_000_000L) { now }
        val items = (1L..3L).map { Pan115UploadItem(it, "7", "42", "", "$it", emptyList(), 1_000_000, true) }
        items.forEach(meter::begin)
        for (id in 1L..2L) {
            meter.phase(id, Pan115UploadStage.SEND)
            meter.sent(id, 0L)
        }
        meter.sent(2, 500_000L)
        var previous = 0L
        repeat(6) {
            now += 100_000_000L
            val progress = meter.snapshot(3)
            assertEquals(2, progress.files.size)
            val second = progress.files.single { it.slot == 1 }
            assertTrue(second.bytes > previous && second.bytes <= 500_000L)
            previous = second.bytes
        }
        meter.finish(items[0], Pan115UploadState.DONE)
        meter.phase(3, Pan115UploadStage.INITIALIZE)
        val replaced = meter.snapshot(3)
        assertEquals("2", replaced.files.single { it.slot == 1 }.name)
        assertEquals("3", replaced.files.single { it.slot == 0 }.name)
        assertTrue(replaced.fraction in 0.33..0.5)
        meter.finish(items[1], Pan115UploadState.FAILED)
        meter.finish(items[2], Pan115UploadState.SKIPPED)
        val result = meter.snapshot(3)
        assertEquals(1.0, result.fraction, 0.0)
        assertTrue(result.message.contains("跳过 1") && result.message.contains("失败 1"))
    }
}
