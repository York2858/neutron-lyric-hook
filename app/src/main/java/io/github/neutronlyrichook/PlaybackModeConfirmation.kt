package io.github.neutronlyrichook

/** Keeps each requested mode visible until the host has had time to apply it. */
internal class PlaybackModeConfirmation(private val delayMs: Long = 500L) {
    private var shuffleUntil = 0L
    private var repeatUntil = 0L

    fun expectShuffle(now: Long) {
        shuffleUntil = now + delayMs
    }

    fun expectRepeat(now: Long) {
        repeatUntil = now + delayMs
    }

    fun isShufflePending(now: Long): Boolean = now < shuffleUntil
    fun isRepeatPending(now: Long): Boolean = now < repeatUntil

    fun nextCheckAt(now: Long): Long? = when {
        isShufflePending(now) && isRepeatPending(now) -> minOf(shuffleUntil, repeatUntil)
        isShufflePending(now) -> shuffleUntil
        isRepeatPending(now) -> repeatUntil
        else -> null
    }

    fun clear() {
        shuffleUntil = 0L
        repeatUntil = 0L
    }
}
