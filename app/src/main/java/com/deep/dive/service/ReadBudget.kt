package com.deep.dive.service

import android.os.SystemClock

/**
 * One tree read's budget: it stops descending at [deadline] (uptime ms) or after [maxNodes] nodes, and is then
 * truncated. The deadline can be moved while the read runs (another caller joins it, or it is no longer wanted);
 * it is checked between binder calls, so a call already blocked in a busy app still finishes first.
 */
class ReadBudget(deadline: Long, private val maxNodes: Int = AccessibilityTreeReader.MAX_NODES) {
    @Volatile
    var deadline: Long = deadline
        private set

    @Volatile
    private var stopped = false

    @Volatile
    var nodes = 0
        private set

    @Volatile
    var truncated = false
        private set

    /** Lets the read run at least until [d], unless it has already been stopped. */
    @Synchronized
    fun extendTo(d: Long) {
        if (!stopped && d > deadline) deadline = d
    }

    /** Ends the read at its next node. */
    @Synchronized
    fun stop() {
        stopped = true
        deadline = Long.MIN_VALUE
    }

    fun spent(): Boolean {
        if (truncated) return true
        if (stopped) {
            truncated = true
            return true
        }
        val count = ++nodes
        val d = deadline
        if (count > maxNodes || d == Long.MIN_VALUE || ((count and 15) == 0 && SystemClock.uptimeMillis() > d)) {
            truncated = true
        }
        return truncated
    }
}
