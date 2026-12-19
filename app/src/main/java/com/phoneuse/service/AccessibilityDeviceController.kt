package com.phoneuse.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import com.phoneuse.agent.QuickSettle
import com.phoneuse.agent.AppInfo
import com.phoneuse.agent.DeviceController
import com.phoneuse.agent.GlobalAction
import com.phoneuse.agent.ScreenImage
import com.phoneuse.agent.ScreenMark
import com.phoneuse.agent.SwipePath
import com.phoneuse.agent.TwoFingerGesture
import com.phoneuse.agent.ServiceUnavailableException
import com.phoneuse.overlay.HandoffControls
import com.phoneuse.overlay.HandoffWindows
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.ScreenBusy
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.agent.SettleKind
import android.os.SystemClock
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asExecutor
import com.phoneuse.screen.Bounds
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.net.URISyntaxException

import kotlin.coroutines.resume

/**
 * @param service accepted for API symmetry only; the live instance is read from
 * [PhoneUseAccessibilityService.instance] on every call so a killed service surfaces as
 * [ServiceUnavailableException].
 */
class AccessibilityDeviceController(
    @Suppress("unused") service: PhoneUseAccessibilityService? = null,
) : DeviceController {

    @Volatile
    var overlay: OverlayHooks? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun service(): PhoneUseAccessibilityService =
        PhoneUseAccessibilityService.instance ?: throw ServiceUnavailableException()

    private suspend fun <T> passThrough(x: Int, y: Int, block: suspend () -> T): T =
        passThrough(listOf(x to y), block)

    private suspend fun <T> passThrough(starts: List<Pair<Int, Int>>, block: suspend () -> T): T =
        overlay.let { o -> if (o != null) o.passThrough(starts, block) else block() }

    private fun displayBounds(s: PhoneUseAccessibilityService): Rect =
        (s.getSystemService(Context.WINDOW_SERVICE) as WindowManager).currentWindowMetrics.bounds

    /**
     * A screen read: when it started and finished (uptime ms) and what it saw ([snap] may be truncated); its
     * hashes are computed when first needed.
     */
    private class Read(val startedAt: Long, val doneAt: Long, val snap: ScreenSnapshot) {
        /** The hash of the text the model is shown for it (what ToolExecutor and ScreenWatch compare). */
        val textHash: Int by lazy { TreeCompressor.compress(snap).text.hashCode() }
        val stability: Int by lazy { TreeCompressor.stabilityHash(snap) }
    }

    /** A tree read running in the background; callers wait for it only as long as they can. */
    private class InFlight(val startedAt: Long, val budget: ReadBudget, val result: Deferred<Read>)

    private val readScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val readLock = Any()
    private var inFlight: InFlight? = null

    /** The newest settle read, only for deciding whether an app window has appeared. */
    @Volatile
    private var settledSample: Read? = null

    /** Reads that started before this (the start of the current settle) show the screen before the action. */
    @Volatile
    private var minStart = Long.MIN_VALUE

    /** The last few reads handed out by [snapshot], newest first: the screens the model was shown. */
    private val shown = ArrayDeque<Read>()

    /** Place the handoff using the last screen we already showed, without reading the app during private input. */
    internal fun lastShownControls(windows: HandoffWindows, width: Int, height: Int): HandoffControls {
        val screen = synchronized(shown) { shown.firstOrNull()?.snap } ?: return HandoffControls()
        return windows.controlsFrom(screen, width, height)
    }

    override suspend fun snapshot(): ScreenSnapshot {
        val s = service()
        // A settle sample can predate rendering (even NO_CHANGE on a canvas).
        val read = read(s, notBefore = SystemClock.uptimeMillis(), whole = true)
        synchronized(shown) {
            shown.addFirst(read)
            while (shown.size > SHOWN_KEPT) shown.removeLast()
        }
        return read.snap
    }

    override fun screenRevision(): Long {
        val s = service()
        // Include rotation/fold changes even if Android coalesces a windows-changed event with our overlay.
        val bounds = displayBounds(s)
        return (s.idleWaiter.revision shl 32) or (bounds.width().toLong() shl 16) or bounds.height().toLong()
    }

    /** The structural hash of a screen the model was shown with text hash [textHash], if it is still known. */
    private fun shownStability(textHash: Int): Int? =
        synchronized(shown) { shown.firstOrNull { it.textHash == textHash } }?.stability

    /**
     * A tree read, waited for until [deadline] (uptime ms); a truncated empty read when it did not finish by
     * then. Reads run one at a time in the background: one already running that started at or after
     * [notBefore] is joined (its own deadline extended), an older one is stopped. A read nobody waits for any
     * more still finishes and is kept (see [settledSample]): each binder call into a busy app (a video starting)
     * can take a second, so a read is never thrown away half done to start over. With [whole] the caller waits
     * for the read to end however late (it stops descending at the deadline, so it ends after at most one more
     * binder call) and gets what it saw, truncated or not.
     */
    private suspend fun read(
        s: PhoneUseAccessibilityService,
        deadline: Long = SystemClock.uptimeMillis() + READ_BUDGET_MS,
        notBefore: Long = Long.MIN_VALUE,
        whole: Boolean = false,
    ): Read {
        val f = synchronized(readLock) {
            val cur = inFlight
            if (cur != null && cur.result.isActive && cur.startedAt >= notBefore) {
                cur
            } else {
                if (cur != null && cur.result.isActive) cur.budget.stop()
                startRead(s).also { inFlight = it }
            }
        }
        f.budget.extendTo(deadline)
        if (whole) return f.result.await()
        val wait = deadline - SystemClock.uptimeMillis()
        val done = if (wait > 0) withTimeoutOrNull(wait) { f.result.await() } else null
        if (done != null) return done
        val now = SystemClock.uptimeMillis()
        return Read(now, now, ScreenSnapshot(null, 0, 0, emptyList(), truncated = true))
    }

    private fun startRead(s: PhoneUseAccessibilityService): InFlight {
        val start = SystemClock.uptimeMillis()
        val budget = ReadBudget(start + READ_BUDGET_MS)
        val result = readScope.async {
            val bounds = displayBounds(s)
            val snap = AccessibilityTreeReader(s).snapshot(
                bounds.width(), bounds.height(), s.resources.displayMetrics.density, budget,
            )
            val r = Read(start, SystemClock.uptimeMillis(), snap)
            if (!snap.truncated && start >= minStart) {
                val prev = settledSample
                if (prev == null || prev.startedAt <= start) settledSample = r
            }
            r
        }
        return InFlight(start, budget, result)
    }

    override suspend fun screenshot(): ByteArray? = markedScreenshot(emptyList())

    override suspend fun canCaptureScreen(): Boolean = capture(copyPixels = false) == ShotResult.Allowed

    override suspend fun markedScreenshot(marks: List<ScreenMark>): ByteArray? {
        val display = displayBounds(service())
        return screenImage(marks, display.width(), display.height())?.jpeg
    }

    override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? {
        val bitmap = (capture(copyPixels = true) as? ShotResult.Ok)?.bitmap ?: return null
        try {
            val longest = maxOf(bitmap.width, bitmap.height)
            val scaled = if (longest <= MAX_EDGE) bitmap else {
                val f = MAX_EDGE.toFloat() / longest
                Bitmap.createScaledBitmap(bitmap, (bitmap.width * f).toInt().coerceAtLeast(1),
                    (bitmap.height * f).toInt().coerceAtLeast(1), true)
            }
            try {
                val hash = visualHash(scaled)
                if (!marks.isNullOrEmpty()) MarkPainter.paint(scaled, marks, width, height)
                val out = ByteArrayOutputStream()
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)) return null
                return ScreenImage(out.toByteArray(), hash)
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun visualHash(bitmap: Bitmap): Long {
        val size = VisualHash.SIZE
        val tiny = Bitmap.createScaledBitmap(bitmap, size, size, true)
        val pixels = IntArray(size * size)
        tiny.getPixels(pixels, 0, size, 0, 0, size, size)
        if (tiny !== bitmap) tiny.recycle()
        return VisualHash.of(pixels)
    }

    private sealed interface ShotResult {
        class Ok(val bitmap: Bitmap) : ShotResult
        data object Allowed : ShotResult
        class Error(val code: Int) : ShotResult
    }

    private suspend fun capture(copyPixels: Boolean): ShotResult {
        val s = service()
        val run: suspend () -> ShotResult = {
            val first = takeScreenshotOnce(s, copyPixels)
            if (first is ShotResult.Error && first.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                delay(350)
                takeScreenshotOnce(s, copyPixels)
            } else first
        }
        val o = overlay
        return try {
            if (o != null) o.hiddenForCapture(run) else run()
        } catch (_: OverlayTimeoutException) {
            ShotResult.Error(-2)
        }
    }

    /** The GPU readback and copy run off the main thread, so the overlay and event delivery do not stall. */
    private suspend fun takeScreenshotOnce(s: PhoneUseAccessibilityService, copyPixels: Boolean): ShotResult =
        withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) { takeScreenshotUnbounded(s, copyPixels) } ?: ShotResult.Error(-2)

    private suspend fun takeScreenshotUnbounded(s: PhoneUseAccessibilityService, copyPixels: Boolean): ShotResult =
        suspendCancellableCoroutine { cont ->
            s.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                SHOT_EXECUTOR,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        if (!copyPixels) {
                            buffer.close()
                            if (cont.isActive) cont.resume(ShotResult.Allowed)
                            return
                        }
                        val r: ShotResult = try {
                            val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            val copy = hw?.copy(Bitmap.Config.ARGB_8888, true)
                            hw?.recycle()
                            if (copy != null) ShotResult.Ok(copy) else ShotResult.Error(-1)
                        } catch (_: Throwable) {
                            ShotResult.Error(-1)
                        } finally {
                            buffer.close()
                        }
                        if (cont.isActive) cont.resume(r) else (r as? ShotResult.Ok)?.bitmap?.recycle()
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(ShotResult.Error(errorCode))
                    }
                },
            )
        }

    override suspend fun tap(x: Int, y: Int): Boolean {
        overlay?.showTouch(x, y)
        return passThrough(x, y) { dispatch(point(x, y, TAP_MS), TAP_MS) }
    }

    override suspend fun longPress(x: Int, y: Int): Boolean {
        overlay?.showTouch(x, y, long = true)
        return passThrough(x, y) { dispatch(point(x, y, LONG_PRESS_MS), LONG_PRESS_MS) }
    }

    override suspend fun click(node: UiNode, long: Boolean): Boolean {
        val live = AccessibilityTreeReader(service()).resolve(node) ?: return false
        val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var cur: AccessibilityNodeInfo? = live
        for (depth in 0..CLICK_PARENT_DEPTH) {
            val n = cur ?: return false
            if (n.isEnabled && (if (long) n.isLongClickable else n.isClickable)) {
                if (!n.isVisibleToUser) return false
                overlay?.showTouch(node.bounds.centerX, node.bounds.centerY, long = long)
                return n.performAction(action)
            }
            cur = n.parent
        }
        return false
    }

    override fun planSwipe(x1: Int, y1: Int, x2: Int, y2: Int): SwipePath {
        val stroke = keepOffEdges(service(), EdgeGuard.Stroke(x1, y1, x2, y2))
        return SwipePath(stroke.x1, stroke.y1, stroke.x2, stroke.y2)
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val g = keepOffEdges(service(), EdgeGuard.Stroke(x1, y1, x2, y2))
        overlay?.showTouch(g.x1, g.y1, g.x2, g.y2)
        return passThrough(g.x1, g.y1) { dispatch(line(g.x1, g.y1, g.x2, g.y2, durationMs), durationMs) }
    }

    override suspend fun pinch(x: Int, y: Int, zoomIn: Boolean, durationMs: Long): Boolean {
        val e = edges(service())
        val (a, b) = EdgeGuard.pinch(x, y, zoomIn, e.width, e.height, e.side, e.top, e.bottom)
        overlay?.showTouch(a.x1, a.y1, a.x2, a.y2)
        overlay?.showTouch(b.x1, b.y1, b.x2, b.y2)
        return dispatchPair(path(a), path(b), listOf(a.x1 to a.y1, b.x1 to b.y1), durationMs)
    }

    override fun planRotate(x: Int, y: Int, degrees: Int, spreadPx: Int?) = edges(service()).rotate(x, y, degrees, spreadPx)

    override fun planTwoFingerSwipe(x1: Int, y1: Int, x2: Int, y2: Int) = edges(service()).twoFingerSwipe(x1, y1, x2, y2)

    override suspend fun executeTwoFinger(plan: TwoFingerGesture, durationMs: Long): Boolean {
        // Refuse a plan if the display changed during confirmation and would now move either contact.
        val paths = when (plan) {
            is TwoFingerGesture.Rotation -> {
                if (planRotate(plan.cx, plan.cy, plan.degrees, 2 * plan.radius) != plan) return false
                fun arc(startAngle: Float) = Path().apply {
                    addArc(
                        (plan.cx - plan.radius).toFloat(), (plan.cy - plan.radius).toFloat(),
                        (plan.cx + plan.radius).toFloat(), (plan.cy + plan.radius).toFloat(),
                        startAngle, plan.degrees.toFloat(),
                    )
                }
                arc(180f) to arc(0f)
            }
            is TwoFingerGesture.Swipe -> {
                if (planTwoFingerSwipe(plan.x1, plan.y1, plan.x2, plan.y2) != plan) return false
                fun track(offset: Int) = path(EdgeGuard.Stroke(plan.x1 + offset, plan.y1, plan.x2 + offset, plan.y2))
                track(-plan.halfSpacing) to track(plan.halfSpacing)
            }
        }
        for ((x, y) in plan.starts) overlay?.showTouch(x, y)
        return dispatchPair(paths.first, paths.second, plan.starts, durationMs)
    }

    private suspend fun dispatchPair(first: Path, second: Path, starts: List<Pair<Int, Int>>, durationMs: Long): Boolean {
        val ms = durationMs.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(first, 0, ms))
            .addStroke(GestureDescription.StrokeDescription(second, 0, ms))
            .build()
        return passThrough(starts) { dispatch(gesture, ms) }
    }

    /** The screen and its system gesture strips, at least [EDGE_SIDE_DP] / [EDGE_TOP_DP] / [EDGE_BOTTOM_DP] wide. */
    private fun edges(s: PhoneUseAccessibilityService): EdgeGuard.Edges {
        val metrics = (s.getSystemService(Context.WINDOW_SERVICE) as WindowManager).currentWindowMetrics
        val gestures = metrics.windowInsets.getInsets(WindowInsets.Type.systemGestures())
        val density = s.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        return EdgeGuard.Edges(
            metrics.bounds.width(),
            metrics.bounds.height(),
            side = maxOf(gestures.left, gestures.right, dp(EDGE_SIDE_DP)),
            top = maxOf(gestures.top, dp(EDGE_TOP_DP)),
            bottom = maxOf(gestures.bottom, dp(EDGE_BOTTOM_DP)),
        )
    }

    private fun keepOffEdges(s: PhoneUseAccessibilityService, stroke: EdgeGuard.Stroke): EdgeGuard.Stroke {
        val e = edges(s)
        return EdgeGuard.keepOff(stroke, e.width, e.height, e.side, e.top, e.bottom)
    }

    private fun path(s: EdgeGuard.Stroke) = Path().apply {
        moveTo(s.x1.toFloat(), s.y1.toFloat())
        lineTo(s.x2.toFloat(), s.y2.toFloat())
    }

    private fun point(x: Int, y: Int, ms: Long): GestureDescription {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS)))
            .build()
    }

    private fun line(x1: Int, y1: Int, x2: Int, y2: Int, ms: Long): GestureDescription {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS)))
            .build()
    }

    /**
     * Dispatches [gesture] ([ms] long) and waits for its result, at most [ms] + [GESTURE_SLACK_MS]: a callback
     * that never comes (service disconnected, screen turned off) counts as failure instead of hanging the run
     * with the blocker letting touches through.
     */
    private suspend fun dispatch(gesture: GestureDescription, ms: Long): Boolean {
        val s = service()
        val limit = ms.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS) + GESTURE_SLACK_MS
        return withTimeoutOrNull(limit) { dispatchUnbounded(s, gesture) } ?: false
    }

    private suspend fun dispatchUnbounded(s: PhoneUseAccessibilityService, gesture: GestureDescription): Boolean {
        return suspendCancellableCoroutine { cont ->
            val accepted = s.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                mainHandler,
            )
            if (!accepted && cont.isActive) cont.resume(false)
        }
    }

    override suspend fun setText(node: UiNode, text: String): Boolean {
        val s = service()
        val reader = AccessibilityTreeReader(s)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val live = reader.resolve(node)
        if (live != null) {
            if (!live.isEditable || live.isPassword || !live.isEnabled || !live.isVisibleToUser) return false
            if (live.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        }
        // Fallback: tap the field and type into whatever took input focus, if it is safe to.
        val d = displayBounds(s)
        val b = (node.uncovered ?: node.bounds).clippedTo(d.width(), d.height())
        if (!tap(b.centerX, b.centerY)) return false
        delay(200)
        val focused = s.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val ownWindow = focused.packageName?.toString() == AccessibilityTreeReader.OWN_PACKAGE
        if (focused.isPassword || !focused.isEditable || ownWindow || !focused.isVisibleToUser ||
            focused.windowId != node.windowId || (node.viewId != null && node.viewId != focused.viewIdResourceName)
        ) return false
        // Only the field that was tapped: a missed tap leaves focus where it was, and that field's text must not
        // be replaced.
        val fr = Rect()
        focused.getBoundsInScreen(fr)
        if (!Bounds(fr.left, fr.top, fr.right, fr.bottom).intersects(node.bounds)) return false
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    override suspend fun imeEnter(node: UiNode): Boolean {
        // The field's text has just changed, so match by class, window, id and position.
        val live = AccessibilityTreeReader(service()).resolve(node.copy(text = null)) ?: return false
        if (live.isPassword || !live.isEditable || !live.isVisibleToUser) return false
        return live.performAction(AccessibilityAction.ACTION_IME_ENTER.id)
    }

    override suspend fun scroll(node: UiNode?, direction: String): Boolean {
        val s = service()
        if (direction !in DIRECTIONS) return false
        if (node != null) {
            val live = AccessibilityTreeReader(s).resolve(node)
            if (live != null) {
                val directional = when (direction) {
                    "up" -> AccessibilityAction.ACTION_SCROLL_UP
                    "down" -> AccessibilityAction.ACTION_SCROLL_DOWN
                    "left" -> AccessibilityAction.ACTION_SCROLL_LEFT
                    else -> AccessibilityAction.ACTION_SCROLL_RIGHT
                }
                val done = if (live.actionList.contains(directional)) {
                    live.performAction(directional.id)
                } else {
                    val generic = if (direction == "down" || direction == "right") {
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    } else {
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    }
                    live.performAction(generic)
                }
                if (done) return true
            }
            val b = node.uncovered ?: node.bounds
            val d = displayBounds(s)
            val l = maxOf(b.left, 0)
            val t = maxOf(b.top, 0)
            val r = minOf(b.right, d.width())
            val bt = minOf(b.bottom, d.height())
            if (r <= l || bt <= t) return false
            return swipeInside(l, t, r, bt, direction)
        }
        val m = displayBounds(s)
        return swipeInside(0, 0, m.width(), m.height(), direction)
    }

    /** "down" reveals content further down, so the finger moves up. Uses the middle 60% of the box. */
    private suspend fun swipeInside(l: Int, t: Int, r: Int, b: Int, direction: String): Boolean {
        val cx = (l + r) / 2
        val cy = (t + b) / 2
        val dx = ((r - l) * 0.3f).toInt()
        val dy = ((b - t) * 0.3f).toInt()
        return when (direction) {
            "down" -> swipe(cx, cy + dy, cx, cy - dy)
            "up" -> swipe(cx, cy - dy, cx, cy + dy)
            "right" -> swipe(cx + dx, cy, cx - dx, cy)
            "left" -> swipe(cx - dx, cy, cx + dx, cy)
            else -> false
        }
    }

    override suspend fun globalAction(action: GlobalAction): Boolean {
        val code = when (action) {
            GlobalAction.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            GlobalAction.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            GlobalAction.RECENTS -> AccessibilityService.GLOBAL_ACTION_RECENTS
            GlobalAction.NOTIFICATIONS -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            GlobalAction.QUICK_SETTINGS -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
        }
        val s = service()
        // BACK and friends must reach the app, not a focused dock text field.
        overlay?.releaseInputFocus()
        return s.performGlobalAction(code)
    }

    override fun playingOrInCall(): Boolean {
        val audio = PhoneUseAccessibilityService.instance?.getSystemService(AudioManager::class.java) ?: return false
        return audio.isMusicActive || audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION
    }

    override suspend fun launchApp(packageName: String, fresh: Boolean): Boolean {
        val s = service()
        val intent = s.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Clears the app's back stack, so a finished booking or an old search from last time is not the first screen.
        if (fresh) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        return start(s, intent)
    }

    /**
     * Supports intent: URIs, bare Settings actions (android.settings.X) and anything ACTION_VIEW opens. Never our
     * own screens or files ([OpenUriPolicy]); an intent: URI loses its selector, clip data and launch flags (no
     * FLAG_GRANT_* that would hand our files to another app).
     */
    override suspend fun openUri(uri: String): Boolean {
        val s = service()
        if (OpenUriPolicy.refusal(uri, s.packageName) != null) return false
        val intent = try {
            when {
                uri.startsWith("intent:") -> Intent.parseUri(uri, Intent.URI_INTENT_SCHEME).apply {
                    selector = null
                    clipData = null
                }
                SETTINGS_ACTION.matches(uri) -> Intent(uri)
                else -> Intent(Intent.ACTION_VIEW, Uri.parse(uri))
            }
        } catch (_: URISyntaxException) {
            return false
        }
        // Checked again on the parsed intent, whatever spelling the URI used.
        if (intent.component?.packageName == s.packageName || intent.`package` == s.packageName) return false
        if (intent.data?.authority?.startsWith(s.packageName) == true) return false
        intent.flags = OpenUriPolicy.launchFlags(intent.action)
        return start(s, intent)
    }

    private fun start(s: PhoneUseAccessibilityService, intent: Intent): Boolean =
        try {
            s.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }

    override suspend fun installedApps(): List<AppInfo> {
        val pm = service().packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return withContext(Dispatchers.Default) {
            pm.queryIntentActivities(intent, 0)
                .distinctBy { it.activityInfo.packageName }
                .map { AppInfo(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
        }
    }

    /** A plain screen read: a short quiet (or a stable tree, not while loading), capped by [timeoutMs]. */
    override suspend fun waitForIdle(timeoutMs: Long) {
        val scaled = SETTLE.scaled(SettleSpeed.scale)
        val cap = minOf(scaled.capMs, timeoutMs)
        val policy = scaled.copy(capMs = cap, busyCapMs = minOf(timeoutMs, scaled.busyCapMs))
        settledSample = null
        minStart = SystemClock.uptimeMillis()
        service().idleWaiter.settle(policy, waitForChange = false, sample = ::sample)
    }

    override suspend fun settleAfterAction(baseline: String?, kind: SettleKind): String {
        val (policy, _) = policies(kind, quick = false)
        return settle(policy.scaled(SettleSpeed.scale), baseline) + awaitAppWindow()
    }

    override suspend fun settleQuick(baseline: String?, kind: SettleKind): QuickSettle {
        val start = SystemClock.uptimeMillis()
        val (quick, full) = policies(kind, quick = true)
        val scale = SettleSpeed.scale
        val how = settle(quick.scaled(scale), baseline) + awaitAppWindow()
        val elapsed = SystemClock.uptimeMillis() - start
        // Keep watching while the LLM thinks so a screen that finishes loading 1-4s later restarts immediately.
        val remaining = (full.scaled(scale).busyCapMs - elapsed).coerceAtLeast(MIN_WATCH_WINDOW_MS)
        return QuickSettle(how, remaining)
    }

    /** The policy for [kind] (quick or full) and the full one. */
    private fun policies(kind: SettleKind, quick: Boolean): Pair<SettlePolicy, SettlePolicy> {
        val full = when (kind) {
            SettleKind.ACTION -> SETTLE
            SettleKind.APP -> APP_SETTLE
            SettleKind.LINK -> LINK_SETTLE
        }
        if (!quick) return full to full
        return when (kind) {
            SettleKind.ACTION -> QUICK_SETTLE
            SettleKind.APP -> QUICK_APP_SETTLE
            SettleKind.LINK -> QUICK_LINK_SETTLE
        } to full
    }

    /** One settle after an action; [baseline] is the model text of the screen it acted on. */
    private suspend fun settle(policy: SettlePolicy, baseline: String?): String {
        val waiter = service().idleWaiter
        settledSample = null
        minStart = SystemClock.uptimeMillis()
        // The samples hash structure, not text: find the baseline's structural hash among the screens shown.
        val base = baseline?.let { shownStability(it.hashCode()) }
        val how = waiter.settle(policy, waitForChange = true, baseline = base, sample = ::sample)
        return how.name.lowercase()
    }

    /**
     * Waits (up to [APP_WINDOW_WAIT_MS]) while no app window is up: one activity handing over to the next, or an
     * app still starting after the settle gave up on events. Reading then would show only the status bar. Returns
     * "" when there was an app window right away, else "+window" with the wait, for the step timings. A window
     * with nothing in it yet (a new page not laid out) counts as none. The read is the one the settle left
     * running, if any, and snapshot always reads afresh.
     */
    private suspend fun awaitAppWindow(): String {
        val kept = settledSample
        val s = service()
        if (kept != null && kept.startedAt > s.idleWaiter.lastEventAt && !kept.snap.truncated && hasWindow(kept.snap)) return ""
        val start = SystemClock.uptimeMillis()
        var polls = 0
        while (true) {
            val snap = read(s, notBefore = minStart, whole = true).snap
            val waited = SystemClock.uptimeMillis() - start
            if (hasWindow(snap)) return if (polls == 0) "" else "+window${waited}ms"
            if (waited >= APP_WINDOW_WAIT_MS) return "+nowindow"
            // A window that stays empty may be a game or camera view: wait for it only briefly.
            if (snap.packageName != null && waited >= BLANK_WAIT_MS) return "+blank"
            polls++
            delay(APP_WINDOW_POLL_MS)
            // The next poll must read the screen anew.
            minStart = SystemClock.uptimeMillis()
        }
    }

    private fun hasWindow(snap: ScreenSnapshot) = snap.ownAppInFront || (snap.packageName != null && !ScreenBusy.isBlank(snap))

    /**
     * The hash of the screen text the model would see now, for the speculation watch (see ScreenWatch): while
     * the screen is structurally the one last handed out (only animations, coordinates or clock digits moved),
     * that read's text hash, so an animating map or player does not count as a change. Null when the read could
     * not finish in time (the watch then stops).
     */
    override suspend fun screenHash(): Int? {
        val s = service()
        val live = read(s, SystemClock.uptimeMillis() + SCREEN_HASH_BUDGET_MS)
        if (live.snap.truncated) return null
        val last = synchronized(shown) { shown.firstOrNull() }
        return if (last != null && last.stability == live.stability) last.textHash else live.textHash
    }

    /** A settle sample, read by [deadline]: the structural hash of the app windows and whether it is loading. */
    private suspend fun sample(deadline: Long): ScreenSample {
        val s = service()
        val r = read(s, deadline, notBefore = minStart)
        val snap = r.snap
        return ScreenSample(if (snap.truncated) 0 else r.stability, ScreenBusy.isBusy(snap), snap.truncated)
    }

    private companion object {
        /** How far up from the named element a clickable parent is looked for (a label inside a list row). */
        const val CLICK_PARENT_DEPTH = 3
        const val TAP_MS = 50L
        const val APP_WINDOW_WAIT_MS = 2000L
        const val APP_WINDOW_POLL_MS = 100L

        /** How long a window with nothing in it is waited for (a page not laid out yet). */
        const val BLANK_WAIT_MS = 1000L
        const val LONG_PRESS_MS = 600L
        const val MAX_EDGE = 1280
        const val MIN_GESTURE_MS = 1L
        const val MAX_GESTURE_MS = 10_000L
        /** A swipe starting this close to an edge reads as 뒤로가기 / 알림창 / 홈 (Samsung's back strip can be wide). */
        const val EDGE_SIDE_DP = 40
        const val EDGE_TOP_DP = 48
        const val EDGE_BOTTOM_DP = 56
        val DIRECTIONS = setOf("up", "down", "left", "right")
        val SETTINGS_ACTION = Regex("""^android\.settings\.[A-Z_]+$""")
        val SETTLE = SettlePolicy(busyCapMs = 4000)

        /**
         * Opening an app: a cold start can sit on a quiet splash screen, so a stable screen counts only after
         * [SettlePolicy.firstEventMs]; before that only quiet ends the wait.
         */
        val APP_SETTLE = SettlePolicy(
            firstEventMs = 1500, quietMs = 300, capMs = 3000, animatedCapMs = 2000, sampleFromMs = 1500, busyCapMs = 6000,
        )

        /** Opening a link or intent: like an app, but a link that changes nothing gives up after 800 ms. */
        val LINK_SETTLE = SettlePolicy(
            firstEventMs = 800, quietMs = 300, capMs = 3000, animatedCapMs = 1500, sampleFromMs = 800, busyCapMs = 6000,
        )

        /** Minimum time ScreenWatch keeps checking for late screen loads while the LLM is thinking. */
        const val MIN_WATCH_WINDOW_MS = 3500L

        /**
         * Quick settles for speculative steps (see [Speculation]): they end at the first quiet point or a short
         * cap, and the agent loop watches the screen for the rest of the full settle while the model thinks.
         */
        val QUICK_SETTLE = SettlePolicy(firstEventMs = 250, quietMs = 150, capMs = 600, animatedCapMs = 400)
        val QUICK_APP_SETTLE = SettlePolicy(firstEventMs = 600, quietMs = 300, capMs = 1200, animatedCapMs = 900, sampleFromMs = 600)
        val QUICK_LINK_SETTLE = SettlePolicy(firstEventMs = 400, quietMs = 300, capMs = 1200, animatedCapMs = 800, sampleFromMs = 400)

        /** The longest a model read may take; it is cut short (marked truncated) after that. */
        const val READ_BUDGET_MS = 4000L

        /** The speculation watch's reads give up sooner: an unfinished one just stops the watch. */
        const val SCREEN_HASH_BUDGET_MS = 400L

        /** The screens handed out recently, to find a settle baseline's structural hash. */
        const val SHOWN_KEPT = 4

        const val GESTURE_SLACK_MS = 2000L
        const val SCREENSHOT_TIMEOUT_MS = 3000L
        val SHOT_EXECUTOR: java.util.concurrent.Executor = Dispatchers.Default.asExecutor()
    }
}
