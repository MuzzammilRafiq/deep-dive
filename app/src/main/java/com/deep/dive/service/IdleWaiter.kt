package com.deep.dive.service

import com.deep.dive.screen.TreeCompressor
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How a settle wait ended (logged with the step timings). ANIMATED: the app keeps animating (a map, a player)
 * but nothing is loading, so the shorter [SettlePolicy.animatedCapMs] ended the wait.
 */
enum class Settled { NO_CHANGE, QUIET, STABLE, ANIMATED, CAP }

/**
 * When the UI counts as settled. Animated or live-updating apps never go quiet, so waiting for silence alone
 * would burn the whole cap on every step; the wait ends as soon as one of these holds:
 * - after an action, no UI event came within [firstEventMs]: the action had no visible effect;
 * - no UI event for [quietMs] since the latest one;
 * - two screen samples [stableGapMs] apart are identical (see [IdleWaiter.settle]);
 * - the events are a running animation, the screen is not loading and [animatedCapMs] passed;
 * - [capMs] passed.
 * [sampleFromMs]: samples start only this long into the wait (opening an app: a splash screen holds still too,
 * so it must not count as stable early).
 */
data class SettlePolicy(
    val firstEventMs: Long = 600,
    val quietMs: Long = 150,
    val capMs: Long = 1500,
    val stableGapMs: Long = 120,
    val animatedCapMs: Long = 700,
    val sampleFromMs: Long = 0,
    /** Extended cap once a complete sample shows loading, including the final layout after it clears. */
    val busyCapMs: Long = capMs,
) {
    /**
     * The decision at [now] for a wait that began at [start] (one clock, ms); null = keep waiting. [lastEvent] is
     * the latest UI event at or after [start], or null when none came. With [waitForChange] (after an action) a
     * wait without events lasts [firstEventMs]; without it (a plain screen read) the start counts as an event.
     */
    fun decide(start: Long, now: Long, lastEvent: Long?, waitForChange: Boolean): Settled? {
        val elapsed = now - start
        if (elapsed >= capMs) return Settled.CAP
        if (lastEvent == null) {
            return when {
                waitForChange -> if (elapsed >= firstEventMs) Settled.NO_CHANGE else null
                else -> if (elapsed >= quietMs) Settled.QUIET else null
            }
        }
        return if (now - lastEvent >= quietMs) Settled.QUIET else null
    }

    /** This policy scaled for Settings "조작 속도" (0.7, 1 or 1.4): caps by [scale], settle gaps only when slower. */
    fun scaled(scale: Double): SettlePolicy {
        if (scale == 1.0) return this
        fun ms(v: Long, s: Double) = Math.round(v * s)
        // "빠르게" only gives up sooner; the quiet and stable gaps that decide "the screen has settled" never
        // shrink, so a fast setting cannot read a screen that is still moving. "느리게" stretches every wait.
        val gaps = maxOf(scale, 1.0)
        return SettlePolicy(
            ms(firstEventMs, scale), ms(quietMs, gaps), ms(capMs, scale), ms(stableGapMs, gaps),
            ms(animatedCapMs, scale), ms(sampleFromMs, scale), ms(busyCapMs, scale),
        )
    }
}

/** Settings "조작 속도", kept in step with the setting by AppGraph; read on every settle. */
object SettleSpeed {
    @Volatile
    var scale: Double = 1.0
}

/**
 * One screen sample taken while settling: a structural hash of the app windows (see
 * [TreeCompressor.stabilityHash]), whether it shows loading, and whether the read ran out of time ([truncated]:
 * then it proves nothing).
 */
data class ScreenSample(val hash: Int, val busy: Boolean, val truncated: Boolean = false)

/**
 * Tracks UI activity (accessibility events) and waits for the UI to settle.
 *
 * Not every event counts. Ignored: our own app and overlay (it toggles its window flags around every gesture),
 * windows the service marks as noise ([ignoredWindows]: status bar, navigation bar, keyboard), views that draw
 * continuously (map, video and camera surfaces), and content changes from any source that has fired without a
 * break for [ANIMATION_STREAK_MS] (a map camera, a player's clock, a banner): it is animating, not loading.
 */
class IdleWaiter(private val clock: () -> Long) {
    @Volatile
    private var lastEvent = Long.MIN_VALUE

    /** Separate from the clock so two updates in one millisecond still invalidate a capture. */
    @Volatile
    var revision = 0L
        private set

    /** Incremented on every non-own accessibility event from a non-ignored window (including animations and clicks). */
    @Volatile
    var anyEventRevision = 0L
        private set

    /** Event-driven wakeup for [settle] so it reacts immediately instead of polling on a fixed timer. */
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    /** Separate event-driven wakeup for [awaitRevisionChange] (used by ScreenWatch) so it never steals [settle] wakeups. */
    private val watchSignal = Channel<Unit>(Channel.CONFLATED)

    /** When the latest counted UI event came (clock ms), or [Long.MIN_VALUE] when none has. */
    val lastEventAt: Long get() = lastEvent

    /** When the latest window-transition event (window state or window list change) came (clock ms). */
    @Volatile
    var lastWindowEventAt: Long = Long.MIN_VALUE
        private set

    /**
     * When the app window itself actually changed (a different package, a different windowId, or TYPE_WINDOWS_CHANGED),
     * excluding in-app ViewGroup/DrawerLayout window_state_changed events within the same window.
     */
    @Volatile
    var lastWindowSwitchAt: Long = Long.MIN_VALUE
        private set

    private val windowSwitchLock = Any()
    private var lastWindowPkg: String? = null
    private var lastWindowId: Int = -1

    /** Smoothed tree-sample cost (ms) so settles do not start a read that will overrun [SettlePolicy.capMs]. */
    @Volatile
    private var recentSampleCostMs: Long = 0L

    /** Keyboard appearance changes occlusion, even if its keystrokes do not affect settling. */
    private var keyboardBounds: List<com.deep.dive.screen.Bounds> = emptyList()

    fun keyboardChanged(bounds: List<com.deep.dive.screen.Bounds>) {
        if (keyboardBounds == bounds) return
        keyboardBounds = bounds
        revision++
        anyEventRevision++
        watchSignal.trySend(Unit)
    }

    /** Window ids whose events never count (system bars, keyboard, our overlay); kept up to date by the service. */
    @Volatile
    var ignoredWindows: Set<Int> = emptySet()

    @Volatile
    private var ownChangeAt = Long.MIN_VALUE

    /** Our overlay just changed its windows; the "windows changed" events right after are ours, not the app's. */
    fun ownWindowsChanged() {
        ownChangeAt = clock()
    }

    /** True right after our overlay changed its own windows, so its echo events can be skipped. */
    fun isOwnWindowChange(): Boolean {
        val own = ownChangeAt
        return own != Long.MIN_VALUE && clock() - own in 0..OWN_CHANGE_MS
    }

    private class Streak(val start: Long, var last: Long)

    /** Per event source (window, class, type): since when it has fired without a gap. Guarded by itself. */
    private val streaks = HashMap<Triple<Int, String?, Int>, Streak>()

    @Volatile
    private var lastAnimated = Long.MIN_VALUE

    /**
     * Records UI activity of [eventType] from [packageName], window [windowId] (-1 = unknown), source class
     * [className]. Only changes of content, window state, windows or scroll position count: a click, focus or
     * selection event fires as soon as a view is touched, before anything changes, so it would end the wait on
     * the old screen. See the class comment for the sources that are ignored.
     */
    fun onEvent(
        packageName: CharSequence? = null,
        eventType: Int = TYPE_WINDOW_CONTENT_CHANGED,
        windowId: Int = -1,
        className: CharSequence? = null,
    ) {
        if (packageName?.toString() == OWN_PACKAGE) return
        if (windowId != -1 && windowId in ignoredWindows) return
        val now = clock()
        val own = ownChangeAt
        if (eventType == TYPE_WINDOWS_CHANGED && packageName == null &&
            own != Long.MIN_VALUE && now - own in 0..OWN_CHANGE_MS
        ) return
        anyEventRevision++
        // Focus can change the tree during capture without counting as a settled page.
        if (eventType == TYPE_VIEW_FOCUSED) {
            revision++
            watchSignal.trySend(Unit)
            return
        }
        if (eventType and CHANGE_TYPES == 0) return
        // A new window, page, scroll, or typed text always counts (a fling ends, and the list must have stopped
        // before it is read); content changes may be an animation.
        if (eventType != TYPE_WINDOW_CONTENT_CHANGED) {
            lastEvent = now
            if (eventType == TYPE_WINDOW_STATE_CHANGED || eventType == TYPE_WINDOWS_CHANGED) {
                lastWindowEventAt = now
                recordWindowSwitch(eventType, packageName?.toString(), windowId, now)
            }
            revision++
            wakeSignal.trySend(Unit)
            watchSignal.trySend(Unit)
            return
        }
        val cls = className?.toString()
        if (TreeCompressor.isSurface(cls) || animating(windowId, cls, eventType, now)) {
            lastAnimated = now
            return
        }
        lastEvent = now
        revision++
        wakeSignal.trySend(Unit)
        watchSignal.trySend(Unit)
    }

    private fun recordWindowSwitch(eventType: Int, pkg: String?, windowId: Int, now: Long) = synchronized(windowSwitchLock) {
        if (eventType == TYPE_WINDOWS_CHANGED) {
            lastWindowSwitchAt = now
            // Window list changed ambiguously: reset remembered identity so the next window-state event counts.
            lastWindowPkg = null
            lastWindowId = -1
            return@synchronized
        }
        val sameKnownWindow = pkg != null && lastWindowPkg == pkg &&
            windowId != -1 && lastWindowId != -1 && windowId == lastWindowId
        if (!sameKnownWindow) lastWindowSwitchAt = now
        lastWindowPkg = pkg
        lastWindowId = windowId
    }

    /** Updates the streak of this source; true once it has fired with no gap over [STREAK_GAP_MS] for long. */
    private fun animating(windowId: Int, cls: String?, type: Int, now: Long): Boolean = synchronized(streaks) {
        val key = Triple(windowId, cls, type)
        val s = streaks[key]
        if (s == null || now - s.last > STREAK_GAP_MS) {
            if (streaks.size >= MAX_STREAKS) streaks.entries.removeAll { now - it.value.last > STREAK_GAP_MS }
            streaks[key] = Streak(now, now)
            return false
        }
        s.last = now
        now - s.start >= ANIMATION_STREAK_MS
    }

    /**
     * Waits per [policy]. Once a UI event came, [sample] is taken about every [SettlePolicy.stableGapMs], and a
     * QUIET, STABLE or ANIMATED end needs the newest sample to agree:
     * - it must not show loading (a spinner or "로딩"/"loading" text); then the wait goes on to the cap;
     * - before [SettlePolicy.firstEventMs] it must differ from [baseline] (the hash of the screen the action was
     *   aimed at): an unchanged screen that soon more likely means the change has not shown yet;
     * - it must be complete (not cut short by its deadline).
     * STABLE = two samples in a row with the same hash.
     *
     * The cap is a deadline: [sample] is given it and must return by then (a read stops early, marked
     * truncated), and no sample starts when the previous one took longer than the time left.
     */
    suspend fun settle(
        policy: SettlePolicy,
        waitForChange: Boolean,
        baseline: Int? = null,
        since: Long = Long.MIN_VALUE,
        sample: (suspend (deadline: Long) -> ScreenSample)? = null,
    ): Settled {
        val start = clock()
        val eventFloor = if (since == Long.MIN_VALUE) start else minOf(since, start)
        var activePolicy = policy
        var sawLoading = false
        var last: ScreenSample? = null
        var previous: ScreenSample? = null
        var lastSampleStart = Long.MIN_VALUE
        var lastSampleEnd = Long.MIN_VALUE
        var firstEventAt = Long.MIN_VALUE
        var cost = recentSampleCostMs
        while (true) {
            // Drain before reading lastEvent so any event arriving after this point wakes the wait below.
            while (wakeSignal.tryReceive().isSuccess) { }
            val now = clock()
            val event = lastEvent.takeIf { it != Long.MIN_VALUE && it >= eventFloor }
            if (event != null && firstEventAt == Long.MIN_VALUE) firstEventAt = event
            // A missing event after a spinner does not mean the action did nothing. Keep sampling
            // through incomplete reads, then give the first real page its usual quiet/stability check.
            val decision = activePolicy.decide(start, now, event, waitForChange && !sawLoading)
            val activeDeadline = start + activePolicy.capMs
            val fitsBudget = if (last == null) {
                now + minOf(cost, policy.capMs / 2) < activeDeadline
            } else {
                now + cost < activeDeadline
            }
            if (decision == Settled.NO_CHANGE && (sample == null || last?.truncated == false || !fitsBudget)) {
                return decision
            }
            if (decision == Settled.CAP) return decision
            val firstSampleAt = if (waitForChange && last == null && firstEventAt != Long.MIN_VALUE && decision == null) {
                firstEventAt + minOf(FIRST_SAMPLE_COALESCE_MS, policy.quietMs)
            } else {
                Long.MIN_VALUE
            }
            if (sample == null || (event == null && decision == null && !sawLoading) || now - start < policy.sampleFromMs) {
                if (sample == null && decision != null) return decision
                awaitNext(nextWaitMs(now, start, event, activeDeadline, lastSampleEnd, firstSampleAt, sample != null, policy, waitForChange, baseline, last))
                continue
            }
            // Coalesce rapid multi-event layout bursts (~18 ms) before starting the first post-action tree read,
            // while immediately sampling if the screen is already QUIET or past the coalesce window.
            val coalescingFirst = firstSampleAt != Long.MIN_VALUE && now < firstSampleAt
            // A sample is due every stableGapMs, and a QUIET end needs one started at or after the latest event.
            val due = !coalescingFirst && (
                lastSampleStart == Long.MIN_VALUE || now - lastSampleEnd >= policy.stableGapMs ||
                    (decision == Settled.QUIET && event != null && lastSampleStart < event)
                )
            if (due && fitsBudget) {
                previous = last
                val t0 = clock()
                last = sample(activeDeadline)
                if (!sawLoading && last.busy && !last.truncated) {
                    sawLoading = true
                    if (policy.busyCapMs > policy.capMs) activePolicy = policy.copy(capMs = policy.busyCapMs)
                }
                val t1 = clock()
                lastSampleStart = t0
                lastSampleEnd = t1
                val measured = (t1 - t0).coerceAtLeast(0L)
                cost = measured
                if (measured > 0L) {
                    val prev = recentSampleCostMs
                    recentSampleCostMs = (if (prev == 0L) measured else (prev * 3 + measured) / 4)
                        .coerceAtMost(MAX_TRACKED_SAMPLE_COST_MS)
                }
                continue
            }
            val s = last
            if (s != null && !s.busy && !s.truncated) {
                val tooEarly = baseline != null && s.hash == baseline && lastSampleEnd - start < policy.firstEventMs
                if (!tooEarly) {
                    if (decision == Settled.QUIET && (event == null || lastSampleStart >= event)) return Settled.QUIET
                    val p = previous
                    if (p != null && !p.busy && !p.truncated && p.hash == s.hash) return Settled.STABLE
                    if (now - start >= policy.animatedCapMs && animatingSince(now - ANIMATED_RECENT_MS)) {
                        return Settled.ANIMATED
                    }
                }
            }
            awaitNext(nextWaitMs(now, start, event, activeDeadline, lastSampleEnd, firstSampleAt, true, policy, waitForChange, baseline, last))
        }
    }

    /** Suspends until [revision] differs from [afterRevision], or returns false after [timeoutMs]. */
    suspend fun awaitRevisionChange(afterRevision: Long, timeoutMs: Long): Boolean {
        if (revision != afterRevision) return true
        if (timeoutMs <= 0L) return false
        val deadline = clock() + timeoutMs
        while (true) {
            while (watchSignal.tryReceive().isSuccess) { }
            if (revision != afterRevision) return true
            val left = deadline - clock()
            if (left <= 0L) return false
            if (withTimeoutOrNull(left) { watchSignal.receive() } == null) return revision != afterRevision
        }
    }

    private suspend fun awaitNext(waitMs: Long) {
        withTimeoutOrNull(waitMs.coerceAtLeast(1L)) { wakeSignal.receive() }
    }

    private fun nextWaitMs(
        now: Long,
        start: Long,
        event: Long?,
        activeDeadline: Long,
        lastAt: Long,
        firstSampleAt: Long,
        hasSampler: Boolean,
        policy: SettlePolicy,
        waitForChange: Boolean,
        baseline: Int?,
        last: ScreenSample?,
    ): Long {
        var nextAt = activeDeadline
        val decisionAt = if (event == null) {
            start + if (waitForChange) policy.firstEventMs else policy.quietMs
        } else {
            event + policy.quietMs
        }
        if (decisionAt > now) nextAt = minOf(nextAt, decisionAt)
        if (hasSampler) {
            val sampleFromAt = start + policy.sampleFromMs
            if (sampleFromAt > now) {
                nextAt = minOf(nextAt, sampleFromAt)
            } else if (firstSampleAt != Long.MIN_VALUE && firstSampleAt > now) {
                nextAt = minOf(nextAt, firstSampleAt)
            } else if (lastAt != Long.MIN_VALUE) {
                val sampleAt = lastAt + policy.stableGapMs
                if (sampleAt > now) nextAt = minOf(nextAt, sampleAt)
            }
            if (baseline != null && last?.hash == baseline) {
                val firstAt = start + policy.firstEventMs
                if (firstAt > now) nextAt = minOf(nextAt, firstAt)
            }
            val animAt = start + policy.animatedCapMs
            if (animAt > now) nextAt = minOf(nextAt, animAt)
        }
        return (nextAt - now).coerceAtLeast(1L)
    }

    private fun animatingSince(t: Long): Boolean = lastAnimated.let { it != Long.MIN_VALUE && it >= t }

    companion object {
        private const val OWN_PACKAGE = com.deep.dive.BuildConfig.APPLICATION_ID

        /** Our overlay's own window changes arrive this soon after it made them. */
        const val OWN_CHANGE_MS = 150L

        /** A source that fires with gaps of at most [STREAK_GAP_MS] for this long is animating. */
        const val ANIMATION_STREAK_MS = 800L
        const val STREAK_GAP_MS = 250L

        /** "Still animating" = an animating source fired this recently. */
        private const val ANIMATED_RECENT_MS = 300L
        private const val MAX_STREAKS = 64
        private const val MAX_TRACKED_SAMPLE_COST_MS = 250L
        /** Brief burst-coalesce window (~1 frame) so multi-event layout transitions settle into one tree read. */
        const val FIRST_SAMPLE_COALESCE_MS = 18L

        // AccessibilityEvent types (the values are part of the platform API).
        const val TYPE_VIEW_CLICKED = 0x1
        const val TYPE_VIEW_FOCUSED = 0x8
        const val TYPE_WINDOW_STATE_CHANGED = 0x20
        const val TYPE_VIEW_TEXT_CHANGED = 0x10
        const val TYPE_WINDOW_CONTENT_CHANGED = 0x800
        const val TYPE_VIEW_SCROLLED = 0x1000
        const val TYPE_WINDOWS_CHANGED = 0x400000
        private const val CHANGE_TYPES =
            TYPE_WINDOW_STATE_CHANGED or TYPE_WINDOW_CONTENT_CHANGED or TYPE_VIEW_SCROLLED or
                TYPE_WINDOWS_CHANGED or TYPE_VIEW_TEXT_CHANGED
    }
}
