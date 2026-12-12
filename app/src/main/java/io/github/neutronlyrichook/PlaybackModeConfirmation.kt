package io.github.neutronlyrichook

/** Keeps each requested mode visible until the host has had time to apply it. */
internal class PlaybackModeConfirmation(private val delayMs: Long = 500L) {
    private var shuffleUntil = 0L
    private var requestedRepeat: RepeatMode? = null
    private var repeatCheckAt = 0L
    private var repeatDeadline = 0L

    fun expectShuffle(now: Long) {
        shuffleUntil = now + delayMs
    }

    fun expectRepeat(now: Long, target: RepeatMode) {
        requestedRepeat = target
        repeatCheckAt = now + delayMs
        repeatDeadline = now + 2_000L
    }

    fun isShufflePending(now: Long): Boolean = now < shuffleUntil
    fun isRepeatSettling(now: Long): Boolean = requestedRepeat != null && now < repeatCheckAt

    fun resolveRepeat(now: Long, host: RepeatMode): RepeatMode {
        val target = requestedRepeat ?: return host
        // Loop and LoopMode can still describe the previous tap at the first check.
        // Wait for a matching callback, but recover if the player rejected the change.
        if (now < repeatDeadline && (now < repeatCheckAt || host != target)) return target
        requestedRepeat = null
        return host
    }

    fun nextCheckAt(now: Long): Long? {
        val repeatAt = when {
            isRepeatSettling(now) -> repeatCheckAt
            requestedRepeat != null && now < repeatDeadline -> repeatDeadline
            else -> return shuffleUntil.takeIf { isShufflePending(now) }
        }
        return if (isShufflePending(now)) minOf(shuffleUntil, repeatAt) else repeatAt
    }

    fun clear() {
        shuffleUntil = 0L
        requestedRepeat = null
    }
}
