package com.deep.dive.service

/**
 * Decides when [GpuScaler] may use the GPU. After [maxFailures] failures in a row, or one timeout ([trip]), it stays off
 * for a while and is then tried again: the accessibility service's process lives for weeks, and one slow moment (a game
 * loading) must not leave every later screenshot on the slow path. The pause doubles while the GPU keeps failing.
 */
internal class GpuBreaker(
    private val clock: () -> Long,
    private val maxFailures: Int = 3,
    private val firstPauseMs: Long = 30_000L,
    private val maxPauseMs: Long = 10 * 60_000L,
) {
    private var failures = 0
    private var pauseMs = firstPauseMs
    private var openUntil = Long.MIN_VALUE

    /** The GPU is not to be used now. */
    val open: Boolean
        @Synchronized get() = clock() < openUntil

    @Synchronized
    fun success() {
        failures = 0
        pauseMs = firstPauseMs
    }

    /** Counts a failure; true when it was the one that switches the GPU off. */
    @Synchronized
    fun failure(): Boolean = ++failures >= maxFailures && trip()

    /** Switches the GPU off for the next pause; false when it already is. */
    @Synchronized
    fun trip(): Boolean {
        val now = clock()
        if (now < openUntil) return false
        openUntil = now + pauseMs
        pauseMs = minOf(pauseMs * 2, maxPauseMs)
        // The first try after the pause decides: one more failure switches it off again.
        failures = maxFailures - 1
        return true
    }
}
