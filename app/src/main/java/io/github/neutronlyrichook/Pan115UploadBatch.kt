package io.github.neutronlyrichook

import java.io.Closeable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference

internal fun Pan115Exception.stopsPan115Upload() = when (problem) {
    Pan115Problem.CANCELLED, Pan115Problem.EXPIRED, Pan115Problem.ACCOUNT_MISMATCH,
    Pan115Problem.RATE_LIMITED, Pan115Problem.VERIFICATION -> true
    else -> false
}

// Only the producer touches directory listings, reservations and completion callbacks.
// It may hash one more file while all transfer slots are occupied.
internal class Pan115UploadBatch(
    private val limit: Int, private val cancel: Pan115Cancellation
) : Closeable {
    private val pool = Executors.newFixedThreadPool(limit) {
        Thread(it, "Pan115 transfer").apply { isDaemon = true }
    }
    private val finished = ExecutorCompletionService<() -> Unit>(pool)
    private val pending = mutableMapOf<Pair<String, String>, Future<() -> Unit>>()
    private val fatal = AtomicReference<Pan115Exception?>()

    fun drainReady() {
        while (true) collect(finished.poll() ?: break)
        checkActive()
    }

    fun awaitName(key: Pair<String, String>) {
        while (key in pending) collect()
        checkActive()
    }

    fun stop(error: Pan115Exception) {
        if (fatal.compareAndSet(null, error)) cancel.cancel()
    }

    fun checkActive() {
        fatal.get()?.let { throw Pan115Exception(it.problem, it.code, it.stage) }
        cancel.check()
    }

    fun submit(key: Pair<String, String>, send: () -> Boolean, complete: (Result<Boolean>) -> Unit) {
        while (pending.size >= limit) collect()
        checkActive()
        check(key !in pending)
        pending[key] = finished.submit {
            val result = try {
                cancel.check()
                Result.success(send())
            } catch (e: Exception) {
                if (e is Pan115Exception && e.stopsPan115Upload()) stop(e)
                Result.failure(e)
            }
            val commit: () -> Unit = { complete(result) }
            commit
        }
    }

    private fun collect(task: Future<() -> Unit> = finished.take()) {
        pending.values.remove(task)
        task.get().invoke()
    }

    override fun close() {
        pool.shutdown()
        var failure: Exception? = null
        while (pending.isNotEmpty()) {
            try {
                collect()
            } catch (e: Exception) {
                if (failure == null) failure = e
                cancel.cancel()
            }
        }
        failure?.let { throw it }
        checkActive()
    }
}

// Record writes independently of UI refreshes. At most 31 buckets are retained.
internal class Pan115UploadMeter(
    private val slots: Int, private val totalBytes: Long, private val clock: () -> Long = System::nanoTime
) {
    private class Bucket(val time: Long, var bytes: Long)
    private class FileStatus(val item: Pan115UploadItem) {
        var slot = -1
        var phase = Pan115UploadStage.HASH
        var position = 0L
        var highWater = 0L
        var displayed = 0L
        var lastFrame: Long? = null

        fun display(now: Long): Long {
            val elapsed = lastFrame?.let { (now - it).coerceAtLeast(0L) } ?: 0L
            lastFrame = now
            val gap = highWater - displayed
            if (gap > 0 && elapsed > 0) {
                // Ease toward bytes already written. Never extrapolate through a network stall.
                val step = 1.0 - kotlin.math.exp(-elapsed / 320_000_000.0)
                displayed += if (gap < 1024) gap else kotlin.math.ceil(gap * step).toLong().coerceAtMost(gap)
            }
            return displayed
        }
    }

    private val files = linkedMapOf<Long, FileStatus>()
    private val samples = java.util.ArrayDeque<Bucket>()
    private var started: Long? = null
    private var completed = 0
    private var processedBytes = 0L
    private var instant = 0
    private var skipped = 0
    private var failed = 0

    private fun expire(now: Long) {
        while (samples.isNotEmpty() && now - samples.first.time >= 3_000_000_000L) samples.removeFirst()
    }

    @Synchronized fun begin(item: Pan115UploadItem) {
        files[item.id] = FileStatus(item)
    }

    @Synchronized fun phase(id: Long, stage: Pan115UploadStage) {
        val file = files.getValue(id)
        file.phase = stage
        // The producer can hash one extra song while all network slots are occupied.
        if (file.slot < 0 && stage != Pan115UploadStage.HASH && stage != Pan115UploadStage.WAITING) {
            file.slot = (0 until slots).first { slot -> files.values.none { it.slot == slot } }
        }
    }

    @Synchronized fun sent(id: Long, position: Long) {
        val file = files.getValue(id)
        val now = clock()
        if (started == null) started = now
        if (file.lastFrame == null) file.lastFrame = now
        val delta = position - file.position
        file.position = position
        // Count retransmitted bytes for bandwidth, but only once for task progress.
        file.highWater = maxOf(file.highWater, position.coerceAtMost(file.item.size))
        if (delta <= 0) return
        expire(now)
        val last = samples.peekLast()
        if (last != null && now - last.time < 100_000_000L) last.bytes += delta
        else samples.addLast(Bucket(now, delta))
    }

    @Synchronized fun finish(item: Pan115UploadItem, state: Pan115UploadState, fast: Boolean = false) {
        files.remove(item.id)
        completed++
        processedBytes += item.size
        if (fast) instant++
        if (state == Pan115UploadState.SKIPPED) skipped++
        if (state == Pan115UploadState.FAILED) failed++
    }

    @Synchronized fun snapshot(total: Int): Pan115UploadProgress {
        val now = clock()
        expire(now)
        val window = (now - (started ?: now)).coerceIn(500_000_000L, 3_000_000_000L)
        val rate = if (completed >= total) 0L else (samples.sumOf { it.bytes } * 1e9 / window).toLong()
        val rows = files.values.filter { it.slot >= 0 }.map {
            Pan115FileProgress(it.slot, it.item.name, it.phase, it.display(now), it.item.size)
        }
        // This is work processed, including skips and failures, not bytes confirmed by OSS.
        val fraction = (processedBytes + rows.sumOf { it.bytes }).toDouble() / totalBytes.coerceAtLeast(1)
        val summary = buildList {
            files.values.firstOrNull { it.slot < 0 }?.let { add(it.phase.label) }
            if (instant > 0) add("秒传 $instant")
            if (skipped > 0) add("跳过 $skipped")
            if (failed > 0) add("失败 $failed")
        }.joinToString(" · ")
        return Pan115UploadProgress(completed, total, summary, rate, fraction.coerceIn(0.0, 1.0), slots, rows)
    }
}
