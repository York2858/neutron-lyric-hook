package io.github.neutronlyrichook

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal enum class Pan115Priority { PLAYBACK, INTERACTIVE, BACKGROUND }
internal enum class Pan115Write(val spacing: Long) { MUTATION(1000), METADATA(2000) }

internal class Pan115RequestQueue(
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val normalSpacing: Long = 500,
    private val slowSpacing: Long = 1000
) {
    private class Slot(val priority: Pan115Priority, val write: Pan115Write?) {
        val ready = CountDownLatch(1)
        var failure: Pan115Exception? = null
        var admitted = false
    }

    private val scheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "Pan115 request pacing").apply { isDaemon = true }
    }
    private val waiting = ArrayList<Slot>()
    private val nextWrite = HashMap<Pan115Write, Long>()
    private var timer: ScheduledFuture<*>? = null
    private var active = 0
    private var next = Long.MIN_VALUE
    private var blockedUntil = Long.MIN_VALUE
    private var slowUntil = Long.MIN_VALUE
    private var blockError = Pan115Exception(Pan115Problem.RATE_LIMITED)

    fun <T> run(priority: Pan115Priority, write: Pan115Write? = null, action: () -> T): T {
        val slot = Slot(priority, write)
        synchronized(this) {
            if (now() < blockedUntil) throw blockError
            waiting.add(slot)
            dispatch()
        }
        try {
            slot.ready.await()
            slot.failure?.let { throw it }
            return action()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw Pan115Exception(Pan115Problem.CANCELLED)
        } finally {
            synchronized(this) {
                if (slot.admitted) active-- else waiting.remove(slot)
                dispatch()
            }
        }
    }

    @Synchronized fun backOff(delayMs: Long, error: Pan115Exception) {
        blockedUntil = maxOf(blockedUntil, now() + delayMs)
        next = maxOf(next, blockedUntil)
        slowUntil = blockedUntil + TimeUnit.MINUTES.toMillis(5)
        blockError = error
        for (slot in waiting) {
            slot.failure = error
            slot.ready.countDown()
        }
        waiting.clear()
        dispatch()
    }

    @Synchronized private fun dispatch() {
        timer?.cancel(false)
        timer = null
        if (waiting.isEmpty() || active >= 2) return
        val time = now()
        fun starts(slot: Slot) = maxOf(next, nextWrite[slot.write] ?: Long.MIN_VALUE)
        val slot = waiting.filter { starts(it) <= time }.minByOrNull { it.priority.ordinal }
        if (slot == null) {
            timer = scheduler.schedule(::dispatch, waiting.minOf(::starts) - time, TimeUnit.MILLISECONDS)
            return
        }
        waiting.remove(slot)
        active++
        next = time + if (time < slowUntil) slowSpacing else normalSpacing
        slot.write?.let { nextWrite[it] = time + it.spacing }
        slot.admitted = true
        slot.ready.countDown()
        if (active < 2 && waiting.isNotEmpty()) dispatch()
    }
}
