package com.ridechat.voice

/** Waits 1, 2 and 4 seconds, then 5 seconds each time. */
internal class RetryDelays {
    private var attempt = 0

    fun next(): Long = DELAYS_MS[attempt.coerceAtMost(DELAYS_MS.lastIndex)].also { attempt++ }

    fun reset() {
        attempt = 0
    }

    private companion object {
        val DELAYS_MS = longArrayOf(1_000, 2_000, 4_000, 5_000)
    }
}
