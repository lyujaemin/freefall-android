package com.freefall.android.macro.engine

/**
 * Sliding-window Circuit Breaker for popup resolution failures.
 * Trips when `maxConsecutiveFailures` (default 3) consecutive failures happen within
 * `windowMs` (default 10 minutes), halting automation to prevent runaway loops or API spend.
 */
class CircuitBreaker(
    val maxConsecutiveFailures: Int = DEFAULT_MAX_FAILURES,
    val windowMs: Long = DEFAULT_WINDOW_MS
) {
    private val failureTimestamps = ArrayDeque<Long>()

    @Synchronized
    fun recordFailure(nowMs: Long = System.currentTimeMillis()): Boolean {
        pruneExpired(nowMs)
        failureTimestamps.addLast(nowMs)
        return failureTimestamps.size >= maxConsecutiveFailures
    }

    @Synchronized
    fun recordSuccess() {
        failureTimestamps.clear()
    }

    @Synchronized
    fun reset() {
        failureTimestamps.clear()
    }

    @Synchronized
    fun recentFailureCount(nowMs: Long = System.currentTimeMillis()): Int {
        pruneExpired(nowMs)
        return failureTimestamps.size
    }

    @Synchronized
    fun isTripped(nowMs: Long = System.currentTimeMillis()): Boolean {
        pruneExpired(nowMs)
        return failureTimestamps.size >= maxConsecutiveFailures
    }

    private fun pruneExpired(nowMs: Long) {
        while (failureTimestamps.isNotEmpty() && (nowMs - failureTimestamps.first()) > windowMs) {
            failureTimestamps.removeFirst()
        }
    }

    companion object {
        const val DEFAULT_MAX_FAILURES = 3
        const val DEFAULT_WINDOW_MS = 10L * 60L * 1000L // 10 minutes
    }
}
