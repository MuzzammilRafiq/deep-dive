package com.deep.dive.agent

import com.deep.dive.screen.Bounds
import com.deep.dive.screen.PictureTiles
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.UiNode

enum class GlobalAction { BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS }

/**
 * What the action before a settle was: [ACTION] a touch, key or text (short settle); [APP] an app was opened
 * (a cold start can sit on a quiet splash screen, so it waits longer); [LINK] a link or intent was opened (waits
 * like [APP], but gives up sooner when nothing happens).
 */
enum class SettleKind { ACTION, APP, LINK }

/** Element [index] of the screen list, drawn at [bounds] (display pixels) on a marked screenshot. */
data class ScreenMark(val index: Int, val bounds: Bounds)

data class SwipePath(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

/** Hash the pixels before adding marks, so plain and labelled reads can be compared. */
data class ScreenImage(val jpeg: ByteArray, val visualHash: Long, val tiles: PictureTiles? = null)

data class AppInfo(val packageName: String, val label: String)

class ServiceUnavailableException : Exception("accessibility service unavailable")

/** An action waited while the user used voice input, so the screen it was aimed at may be gone. */
class ScreenInterruptedException : Exception("screen changed during voice input")

interface DeviceController {
    suspend fun snapshot(): ScreenSnapshot
    suspend fun screenshot(): ByteArray? // JPEG. null on a secure screen
    /** Whether Android permits a capture now. A probe needs no copy of the image. */
    suspend fun canCaptureScreen(): Boolean = screenshot() != null

    /**
     * A screenshot with each of [marks] outlined and labelled with its element number (Set-of-Mark), so the model
     * can match what it sees to the numbered screen list. JPEG; null on a secure screen.
     */
    suspend fun markedScreenshot(marks: List<ScreenMark>): ByteArray? = screenshot()
    /** Monotonic UI change counter. Read before walking the tree and after encoding its image. */
    fun screenRevision(): Long = 0
    suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? {
        val jpeg = (if (marks == null) screenshot() else markedScreenshot(marks)) ?: return null
        return ScreenImage(jpeg, jpeg.contentHashCode().toLong())
    }

    /**
     * An in-flight raw screenshot started concurrently with tree reading. Call [finish] once marks are ready,
     * or [cancel] if the capture is no longer needed.
     */
    interface PendingCapture {
        suspend fun finish(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage?
        fun cancel()
    }

    /** Starts capturing raw pixels concurrently so tree reading and overlay hiding/capture overlap; null if unsupported. */
    fun beginCapture(): PendingCapture? = null

    suspend fun tap(x: Int, y: Int): Boolean
    suspend fun longPress(x: Int, y: Int): Boolean

    /**
     * Clicks [node] (or its nearest clickable parent) as an accessibility action, with no touch: it works under the
     * overlay that blocks the user's touches, so nothing has to be lifted. False when it cannot; tap instead.
     */
    suspend fun click(node: UiNode, long: Boolean = false): Boolean = false
    /** The actual path after avoiding Android's edge gesture zones. Risk checks use this start. */
    fun planSwipe(x1: Int, y1: Int, x2: Int, y2: Int) = SwipePath(x1, y1, x2, y2)
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 300): Boolean

    /** The actual drag path after keeping the start off system edge strips while preserving the destination. */
    fun planDrag(x1: Int, y1: Int, x2: Int, y2: Int) = planSwipe(x1, y1, x2, y2)

    /**
     * Press at ([x1], [y1]), hold for [holdMs] without lifting, drag smoothly to ([x2], [y2]) over [durationMs],
     * pause briefly so release velocity is zero, and lift. Used for seek bars, sliders, and drag-and-drop.
     */
    suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long = 200, durationMs: Long = 450): Boolean =
        swipe(x1, y1, x2, y2, durationMs)

    /** Two fingers around (x, y): spreading apart when [zoomIn] (a map or photo grows), closing in otherwise. */
    suspend fun pinch(x: Int, y: Int, zoomIn: Boolean, durationMs: Long = 400): Boolean = false
    /** Fit both contacts on the live display before their actual starting points are checked. */
    fun planRotate(x: Int, y: Int, degrees: Int, spreadPx: Int? = null): TwoFingerGesture? = null
    fun planTwoFingerSwipe(x1: Int, y1: Int, x2: Int, y2: Int): TwoFingerGesture? = null
    suspend fun executeTwoFinger(plan: TwoFingerGesture, durationMs: Long): Boolean = false
    suspend fun setText(node: UiNode, text: String): Boolean
    suspend fun imeEnter(node: UiNode): Boolean

    /** direction: "up"|"down"|"left"|"right". A null node swipes across the screen center. */
    suspend fun scroll(node: UiNode?, direction: String): Boolean
    /** Only an accessibility scroll on this container. Never synthesize a gesture on failure. */
    suspend fun scrollOnly(node: UiNode, direction: String): Boolean = false
    suspend fun globalAction(action: GlobalAction): Boolean
    /** [fresh] starts the app over at its start screen instead of resuming wherever it was last left. */
    suspend fun launchApp(packageName: String, fresh: Boolean = false): Boolean
    suspend fun openUri(uri: String): Boolean
    suspend fun installedApps(): List<AppInfo>
    suspend fun waitForIdle(timeoutMs: Long = 3000)

    /**
     * After an action: waits until the UI settles (first UI event, then a short quiet or a stable tree; capped).
     * [baseline] is the compressed text of the screen the action was aimed at, or null; [kind] what the action
     * was. Returns how the wait ended, for the step timing log.
     */
    suspend fun settleAfterAction(baseline: String?, kind: SettleKind = SettleKind.ACTION): String {
        waitForIdle()
        return "idle"
    }

    /**
     * A shorter settle for a speculative step: it returns at the first quiet point and reports how long the full
     * settle could still have lasted, so the loop can keep watching the screen while the model thinks (see
     * [ScreenWatch]). The default waits the full settle and leaves nothing to watch.
     */
    suspend fun settleQuick(baseline: String?, kind: SettleKind = SettleKind.ACTION): QuickSettle =
        QuickSettle(settleAfterAction(baseline, kind), 0)

    /** The hash of the screen text the model would see now, read without waiting; null when unknown. */
    suspend fun screenHash(): Int? = null

    /** Times the user took the screen over (dock voice input); a change means element indices are stale. */
    fun interruptions(): Int = 0
}

/**
 * Optional fast path for [DeviceController] implementations that can compute a visual hash and coarse tiles
 * without scaling to 1280 px, painting marks, or encoding a JPEG (kept off [DeviceController] so `by`-delegating
 * test doubles overriding `screenImage` are never bypassed).
 */
interface VisualOnlyCapture {
    suspend fun screenVisual(width: Int, height: Int): ScreenImage?
}

/**
 * Optional event-driven wakeup for [ScreenWatch] while the model thinks (zero idle polling; kept off
 * [DeviceController] so `by`-delegating test doubles keep deterministic timer behavior).
 */
interface ScreenEventWaiter {
    /** Suspends until [DeviceController.screenRevision] differs from [afterRevision], or returns false on timeout. */
    suspend fun awaitScreenChange(afterRevision: Long, timeoutMs: Long): Boolean
}

/**
 * Optional detail distinguishing an explicit Android FLAG_SECURE denial from transient screenshot timeouts or
 * rate-limit failures, so transient errors never poison an app as protected for the rest of the run.
 */
interface CaptureFailureDetail {
    fun lastCaptureWasSecureWindow(): Boolean
    /** Remaining ms before Android accepts another screenshot without rate-limiting; 0 when ready now. */
    fun captureCooldownRemainingMs(): Long = 0L
}

/** Lightweight foreground package + display bounds snapshot without walking the full accessibility tree. */
data class DisplayInfo(val packageName: String?, val width: Int, val height: Int)

/** Optional fast path for checking whether the same app and display orientation are still in front. */
interface ActiveDisplayProbe {
    suspend fun activeDisplay(): DisplayInfo
}
