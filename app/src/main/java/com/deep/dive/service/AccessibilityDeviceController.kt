package com.deep.dive.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.text.InputType
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import com.deep.dive.agent.ActiveDisplayProbe
import com.deep.dive.agent.CaptureFailureDetail
import com.deep.dive.agent.DisplayInfo
import com.deep.dive.agent.QuickSettle
import com.deep.dive.agent.AppInfo
import com.deep.dive.agent.DeviceController
import com.deep.dive.agent.GlobalAction
import com.deep.dive.agent.ScreenEventWaiter
import com.deep.dive.agent.ScreenImage
import com.deep.dive.agent.ScreenMark
import com.deep.dive.agent.SwipePath
import com.deep.dive.agent.TwoFingerGesture
import com.deep.dive.agent.VisualOnlyCapture
import com.deep.dive.agent.ServiceUnavailableException
import com.deep.dive.log.AppLog
import com.deep.dive.log.LogTouch
import com.deep.dive.log.msSince
import com.deep.dive.overlay.HandoffControls
import com.deep.dive.overlay.HandoffWindows
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.ScreenBusy
import com.deep.dive.screen.PictureTiles
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.agent.SettleKind
import com.deep.dive.app.AppGraph
import com.deep.dive.live.LiveTaskMode
import android.os.SystemClock
import com.deep.dive.screen.UiNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.deep.dive.screen.Bounds
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.net.URISyntaxException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import kotlin.coroutines.resume

/**
 * @param service accepted for API symmetry only; the live instance is read from
 * [PhoneUseAccessibilityService.instance] on every call so a killed service surfaces as
 * [ServiceUnavailableException].
 */
class AccessibilityDeviceController(
    @Suppress("unused") service: PhoneUseAccessibilityService? = null,
) : DeviceController, VisualOnlyCapture, ScreenEventWaiter, CaptureFailureDetail, ActiveDisplayProbe {

    @Volatile
    var overlay: OverlayHooks? = null

    private fun service(): PhoneUseAccessibilityService =
        PhoneUseAccessibilityService.instance ?: throw ServiceUnavailableException()

    // ---- the verbose log ----------------------------------------------------------------------------

    /** Runs one action on the phone and logs what was asked, where it lands ([touch]), how it ended and how long it took. */
    private inline fun <T> logged(what: () -> String, touch: () -> LogTouch? = { null }, block: () -> T): T {
        if (!AppLog.on) return block()
        val name = what()
        val mark = touch()
        if (mark != null) AppLog.touch(TAG, mark) { name } else AppLog.d(TAG) { name }
        val start = System.nanoTime()
        return try {
            block().also { result ->
                if (result == false) AppLog.w(TAG) { "$name → FAILED (${msSince(start)} ms)" }
                else AppLog.d(TAG) { "$name → $result (${msSince(start)} ms)" }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) AppLog.d(TAG) { "$name → cancelled (${msSince(start)} ms)" }
            else AppLog.e(TAG, e) { "$name → $e (${msSince(start)} ms)" }
            throw e
        }
    }

    /** Why an action is refused or given up, for the log; always false. */
    private fun refused(why: () -> String): Boolean {
        AppLog.w(TAG, null, why)
        return false
    }

    private fun mark(x: Int, y: Int, x2: Int? = null, y2: Int? = null): LogTouch? {
        val d = displayBounds(PhoneUseAccessibilityService.instance ?: return null)
        return LogTouch(x, y, x2, y2, d.width(), d.height())
    }

    /** An element by its name. What is typed in a field stays out: an editable one shows its hint and id only. */
    private fun describe(n: UiNode): String {
        val label = name(n)?.replace('\n', ' ')?.take(80)
        return "${n.className?.substringAfterLast('.')} \"${label.orEmpty()}\" id=${n.viewId?.substringAfterLast('/')} at ${n.bounds} window=${n.windowId}"
    }

    /** A row has no text of its own: the first in it names it. */
    private fun name(n: UiNode): String? =
        if (n.editable || n.password) n.hint
        else (n.text ?: n.contentDescription)?.takeIf { it.isNotBlank() } ?: n.children.firstNotNullOfOrNull(::name)

    private fun count(n: UiNode): Int = 1 + n.children.sumOf(::count)

    private suspend fun <T> passThrough(x: Int, y: Int, block: suspend () -> T): T =
        passThrough(listOf(x to y), block)

    private suspend fun <T> passThrough(starts: List<Pair<Int, Int>>, block: suspend () -> T): T =
        overlay.let { o -> if (o != null) o.passThrough(starts, block) else block() }

    private fun displayBounds(s: PhoneUseAccessibilityService): Rect = s.displayBounds()

    /**
     * A screen read: when it started and finished (uptime ms), the event revision before it started, and what it saw
     * ([snap] may be truncated); its hashes are computed when first needed.
     */
    private class Read(
        val startedAt: Long,
        val doneAt: Long,
        val eventRev: Long,
        val anyEventRev: Long,
        val hasSystemWindows: Boolean,
        val snap: ScreenSnapshot,
    ) {
        /** The hash of the text the model is shown for it (what ToolExecutor and ScreenWatch compare). */
        val textHash: Int by lazy(LazyThreadSafetyMode.PUBLICATION) { TreeCompressor.compress(snap).text.hashCode() }

        /** The same for a model that is shown no system bars (Live's Direct mode). */
        val appTextHash: Int by lazy(LazyThreadSafetyMode.PUBLICATION) {
            if (snap.systemWindowIds.isEmpty() || snap.activeIsSystem) textHash
            else TreeCompressor.compressApps(snap).text.hashCode()
        }
        val stability: Int by lazy(LazyThreadSafetyMode.PUBLICATION) { TreeCompressor.stabilityHash(snap) }
        val busy: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) { ScreenBusy.isBusy(snap) }
    }

    /** Execution metadata updated when an [InFlight] read begins on [readScope]. */
    private class InFlightMeta(
        val queuedAt: Long,
        @Volatile var startedAt: Long,
        @Volatile var startedRev: Long,
        @Volatile var startedAnyRev: Long,
    )

    /** A tree read running in the background; callers wait for it only as long as they can. */
    private class InFlight(
        val meta: InFlightMeta,
        val includeSystem: Boolean,
        val budget: ReadBudget,
        val result: Deferred<Read>,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private val readScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val shotScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val readLock = Any()
    private var inFlight: InFlight? = null

    /** The newest non-truncated read, reusable as long as no accessibility event arrived since it started. */
    @Volatile
    private var latestRead: Read? = null

    /** The newest settle read, only for deciding whether an app window has appeared. */
    @Volatile
    private var settledSample: Read? = null

    /** Reads that started before this (the start of the current settle) show the screen before the action. */
    @Volatile
    private var minStart = Long.MIN_VALUE

    /** Start and end uptime ms of the latest mutating action, so settle sees events fired during the action. */
    @Volatile
    private var lastActionAt = Long.MIN_VALUE

    @Volatile
    private var lastActionDoneAt = Long.MIN_VALUE

    /** Uptime ms when Android had taken the latest successful screenshot request, for minimal rate-limit pacing. */
    @Volatile
    private var lastShotAt = 0L

    @Volatile
    private var lastCaptureErrorCode = 0

    /** Whether the service hears of installed, removed and changed apps, so that the list below is known to be right. */
    @Volatile
    internal var appsWatched = false

    /** The launcher's apps. Reading their names opens the resources of every one of them. */
    private val apps = InvalidatedCache(
        clock = SystemClock::uptimeMillis,
        maxAgeMs = { if (appsWatched) APPS_WATCHED_MAX_AGE_MS else APPS_UNWATCHED_MAX_AGE_MS },
        load = ::loadApps,
    )

    /** The last few reads handed out by [snapshot], newest first: the screens the model was shown. */
    private val shown = ArrayDeque<Read>()

    internal fun close() {
        synchronized(readLock) {
            inFlight?.budget?.stop()
            inFlight = null
        }
        readScope.cancel()
        shotScope.cancel()
    }

    override fun lastCaptureWasSecureWindow(): Boolean =
        lastCaptureErrorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW

    override fun captureCooldownRemainingMs(): Long {
        val last = lastShotAt
        if (last <= 0L) return 0L
        val elapsed = SystemClock.uptimeMillis() - last
        return (shotMinIntervalMs() - elapsed).coerceAtLeast(0L)
    }

    override suspend fun activeDisplay(): DisplayInfo {
        val s = service()
        val bounds = displayBounds(s)
        val cached = latestRead
        val rev = screenRevision()
        val pkg = if (cached != null && !cached.snap.truncated && cached.eventRev == rev &&
            cached.startedAt >= lastActionDoneAt && cached.snap.packageName != null
        ) {
            cached.snap.packageName
        } else {
            withContext(Dispatchers.IO) { AccessibilityTreeReader(s).activePackageName(includeSystemWindows()) }
        }
        return DisplayInfo(pkg, bounds.width(), bounds.height())
    }

    private inline fun <T> mutatingAction(block: () -> T): T {
        lastActionAt = SystemClock.uptimeMillis()
        latestRead = null
        return try {
            block()
        } finally {
            lastActionDoneAt = SystemClock.uptimeMillis()
            latestRead = null
        }
    }

    /** Place the handoff using the last screen we already showed, without reading the app during private input. */
    internal fun lastShownControls(windows: HandoffWindows, width: Int, height: Int): HandoffControls {
        val screen = synchronized(shown) { shown.firstOrNull()?.snap } ?: return HandoffControls()
        return windows.controlsFrom(screen, width, height)
    }

    private fun includeSystemWindows(): Boolean =
        !(AppGraph.live.state.value.active && AppGraph.live.state.value.taskMode == LiveTaskMode.DIRECT)

    override suspend fun snapshot(): ScreenSnapshot {
        val s = service()
        val wantSystem = includeSystemWindows()
        val rev = screenRevision()
        val anyRev = s.idleWaiter.anyEventRevision
        val now = SystemClock.uptimeMillis()
        val cached = latestRead
        // Reuse cached read when quiet, or briefly (<ANIM_REUSE_MS) during continuous animation handoff from settle,
        // without serving stale cached trees indefinitely when an animation streak suppresses idleWaiter.revision.
        val read = if (cached != null && !cached.snap.truncated && cached.eventRev == rev &&
            (cached.anyEventRev == anyRev || now - cached.doneAt < ANIM_REUSE_MS) &&
            cached.hasSystemWindows == wantSystem &&
            cached.startedAt >= lastActionDoneAt && cached.snap.packageName != null && cached.snap.roots.isNotEmpty()
        ) {
            cached
        } else {
            val minValidAt = maxOf(lastActionDoneAt, s.idleWaiter.lastEventAt)
            read(s, notBefore = minValidAt, whole = true, includeSystem = wantSystem, requiredRev = rev)
        }
        AppLog.v(TAG) {
            val snap = read.snap
            val suffix = if (read === cached) " (reused)" else " in ${read.doneAt - read.startedAt} ms"
            "read the screen of ${snap.packageName}$suffix: ${snap.roots.sumOf(::count)} nodes in ${snap.roots.size} windows" +
                (if (snap.keyboardVisible) ", keyboard up" else "") + (if (snap.ownAppInFront) ", our own app in front" else "") +
                if (snap.truncated) ", CUT SHORT (too slow or too large)" else ""
        }
        synchronized(shown) {
            if (shown.firstOrNull() !== read) {
                shown.addFirst(read)
                while (shown.size > SHOWN_KEPT) shown.removeLast()
            }
        }
        return read.snap
    }

    override fun screenRevision(): Long {
        val s = service()
        // Include rotation/fold changes even if Android coalesces a windows-changed event with our overlay.
        val bounds = displayBounds(s)
        return (s.idleWaiter.revision shl 32) or (bounds.width().toLong() shl 16) or bounds.height().toLong()
    }

    override suspend fun awaitScreenChange(afterRevision: Long, timeoutMs: Long): Boolean {
        val s = service()
        if (screenRevision() != afterRevision) return true
        val revOnly = afterRevision ushr 32
        return s.idleWaiter.awaitRevisionChange(revOnly, timeoutMs) || screenRevision() != afterRevision
    }

    /** The structural hash of a screen the model was shown with text hash [textHash], if it is still known. */
    private fun shownStability(textHash: Int): Int? {
        val candidates = synchronized(shown) { shown.toList() }
        return candidates.firstOrNull { r ->
            if (r.hasSystemWindows) r.textHash == textHash || r.appTextHash == textHash
            else r.appTextHash == textHash || r.textHash == textHash
        }?.stability
    }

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
        includeSystem: Boolean = includeSystemWindows(),
        requiredRev: Long? = null,
    ): Read {
        val f = synchronized(readLock) {
            val cur = inFlight
            val nowMs = SystemClock.uptimeMillis()
            val canJoin = cur != null && cur.result.isActive && !cur.budget.truncated &&
                cur.includeSystem == includeSystem &&
                cur.meta.startedAt >= notBefore &&
                (requiredRev == null || (
                    cur.meta.startedRev == requiredRev &&
                        (cur.meta.startedAnyRev == s.idleWaiter.anyEventRevision || nowMs - cur.meta.startedAt < ANIM_REUSE_MS)
                    ))
            if (canJoin) {
                cur.budget.extendTo(deadline)
                cur
            } else {
                if (cur != null && cur.result.isActive) cur.budget.stop()
                startRead(s, includeSystem, deadline).also { inFlight = it }
            }
        }
        if (whole) return f.result.await()
        val wait = deadline - SystemClock.uptimeMillis()
        val done = if (wait > 0) withTimeoutOrNull(wait) { f.result.await() } else null
        if (done != null) return done
        val now = SystemClock.uptimeMillis()
        return Read(now, now, -1L, -1L, includeSystem, ScreenSnapshot(null, 0, 0, emptyList(), truncated = true))
    }

    private fun startRead(s: PhoneUseAccessibilityService, includeSystem: Boolean, initialDeadline: Long): InFlight {
        val queuedAt = SystemClock.uptimeMillis()
        val budget = ReadBudget(minOf(initialDeadline, queuedAt + READ_BUDGET_MS))
        val meta = InFlightMeta(queuedAt, queuedAt, screenRevision(), s.idleWaiter.anyEventRevision)
        val result = readScope.async {
            // Capture start time and event revisions when execution actually begins on readScope, not when queued.
            val start = SystemClock.uptimeMillis()
            val eventRev = screenRevision()
            val anyEventRev = s.idleWaiter.anyEventRevision
            meta.startedAt = start
            meta.startedRev = eventRev
            meta.startedAnyRev = anyEventRev
            val bounds = displayBounds(s)
            val snap = AccessibilityTreeReader(s).snapshot(
                bounds.width(), bounds.height(), s.resources.displayMetrics.density, budget,
                includeSystemWindows = includeSystem,
            )
            val r = Read(start, SystemClock.uptimeMillis(), eventRev, anyEventRev, includeSystem, snap)
            if (!snap.truncated) {
                if (start >= lastActionDoneAt) {
                    val prevLatest = latestRead
                    if (prevLatest == null || prevLatest.startedAt <= start) latestRead = r
                }
                if (start >= minStart) {
                    val prev = settledSample
                    if (prev == null || prev.startedAt <= start) settledSample = r
                }
            }
            r
        }
        return InFlight(meta, includeSystem, budget, result)
    }

    override suspend fun screenshot(): ByteArray? = markedScreenshot(emptyList())

    override suspend fun canCaptureScreen(): Boolean =
        (capture(copyPixels = false) == ShotResult.Allowed).also { AppLog.v(TAG) { "may the screen be captured: $it" } }

    override suspend fun markedScreenshot(marks: List<ScreenMark>): ByteArray? {
        val display = displayBounds(service())
        return screenImage(marks, display.width(), display.height())?.jpeg
    }

    override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? {
        val scaled = captureScaled() ?: return null
        return finishScaled(scaled, marks, width, height)
    }

    override suspend fun screenVisual(width: Int, height: Int): ScreenImage? {
        val start = System.nanoTime()
        val shot = capture(copyPixels = true, exactSquare = VisualHash.SIZE)
        val bitmap = (shot as? ShotResult.Ok)?.bitmap
        if (bitmap == null) {
            AppLog.w(TAG) { "no visual check after ${msSince(start)} ms: ${shotError((shot as? ShotResult.Error)?.code)}" }
            return null
        }
        return try {
            val tiles = tiles(bitmap)
            AppLog.v(TAG) { "visual check in ${msSince(start)} ms" }
            ScreenImage(EMPTY_BYTES, VisualHash.ofTiles(tiles), PictureTiles(tiles))
        } finally {
            GpuScaler.releaseBitmap(bitmap)
        }
    }

    private class ScaledShot(val bitmap: Bitmap, val tiles: IntArray, val startedNs: Long)

    override fun beginCapture(): DeviceController.PendingCapture? {
        if (PhoneUseAccessibilityService.instance == null) return null
        val cancelled = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        val completed = AtomicReference<ScaledShot?>(null)
        val job = shotScope.async {
            val shot = captureScaled() ?: return@async null
            if (cancelled.get()) {
                GpuScaler.releaseBitmap(shot.bitmap)
                return@async null
            }
            completed.set(shot)
            if (cancelled.get() && completed.compareAndSet(shot, null)) {
                GpuScaler.releaseBitmap(shot.bitmap)
                return@async null
            }
            shot
        }
        return object : DeviceController.PendingCapture {
            override suspend fun finish(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? {
                if (!finished.compareAndSet(false, true) || cancelled.get()) return null
                val scaled = try {
                    job.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancel()
                    throw e
                }
                val owned = if (scaled != null && completed.compareAndSet(scaled, null)) scaled else null
                return owned?.let { finishScaled(it, marks, width, height) }
            }

            override fun cancel() {
                if (cancelled.compareAndSet(false, true)) {
                    job.cancel()
                    completed.getAndSet(null)?.bitmap?.let(GpuScaler::releaseBitmap)
                }
            }
        }
    }

    private suspend fun captureScaled(): ScaledShot? {
        val start = System.nanoTime()
        val maxEdge = if (!includeSystemWindows()) LIVE_MAX_EDGE else MAX_EDGE
        val shot = capture(copyPixels = true, targetMaxEdge = maxEdge)
        val bitmap = (shot as? ShotResult.Ok)?.bitmap
        if (bitmap == null) {
            AppLog.w(TAG) { "no screenshot after ${msSince(start)} ms: ${shotError((shot as? ShotResult.Error)?.code)}" }
            return null
        }
        return try {
            val longest = maxOf(bitmap.width, bitmap.height)
            val scaled = if (longest <= maxEdge) {
                if (bitmap.isMutable) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, true)
            } else {
                val f = maxEdge.toFloat() / longest
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * f).toInt().coerceAtLeast(1),
                    (bitmap.height * f).toInt().coerceAtLeast(1),
                    true,
                )
            }
            if (scaled !== bitmap) bitmap.recycle()
            if (scaled == null) return null
            val tiles = try {
                tiles(scaled)
            } catch (t: Throwable) {
                GpuScaler.releaseBitmap(scaled)
                throw t
            }
            ScaledShot(scaled, tiles, start)
        } catch (t: Throwable) {
            if (!bitmap.isRecycled) GpuScaler.releaseBitmap(bitmap)
            throw t
        }
    }

    private fun finishScaled(scaled: ScaledShot, marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? {
        val bitmap = scaled.bitmap
        try {
            if (!marks.isNullOrEmpty()) MarkPainter.paint(bitmap, marks, width, height)
            val out = ByteArrayOutputStream(JPEG_INITIAL_BYTES)
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                AppLog.w(TAG) { "the screenshot could not be encoded" }
                return null
            }
            val jpeg = out.toByteArray()
            AppLog.shot(TAG, jpeg) {
                "screenshot ${bitmap.width}x${bitmap.height}, ${jpeg.size / 1024} KB, " +
                    (if (marks.isNullOrEmpty()) "plain" else "with ${marks.size} numbered marks") + ", in ${msSince(scaled.startedNs)} ms"
            }
            return ScreenImage(jpeg, VisualHash.ofTiles(scaled.tiles), PictureTiles(scaled.tiles))
        } finally {
            GpuScaler.releaseBitmap(bitmap)
        }
    }

    private class TileScratch {
        val tiny: Bitmap = Bitmap.createBitmap(VisualHash.SIZE, VisualHash.SIZE, Bitmap.Config.ARGB_8888)
        val canvas: Canvas = Canvas(tiny)
        val dstRect: Rect = Rect(0, 0, VisualHash.SIZE, VisualHash.SIZE)
        val pixels: IntArray = IntArray(VisualHash.SIZE * VisualHash.SIZE)
    }

    private val tileScratch = ThreadLocal.withInitial(::TileScratch)

    private fun tiles(bitmap: Bitmap): IntArray {
        val size = VisualHash.SIZE
        val scratch = tileScratch.get()!!
        if (bitmap.width == size && bitmap.height == size) {
            bitmap.getPixels(scratch.pixels, 0, size, 0, 0, size, size)
        } else {
            scratch.canvas.drawBitmap(bitmap, null, scratch.dstRect, null)
            scratch.tiny.getPixels(scratch.pixels, 0, size, 0, 0, size, size)
        }
        return VisualHash.tiles(scratch.pixels)
    }

    private sealed interface ShotResult {
        class Ok(val bitmap: Bitmap) : ShotResult
        data object Allowed : ShotResult
        class Error(val code: Int) : ShotResult
    }

    private sealed interface RawShot {
        class Frame(val hw: Bitmap, val buffer: android.hardware.HardwareBuffer) : RawShot {
            fun close() {
                try { hw.recycle() } catch (_: Throwable) { }
                try { buffer.close() } catch (_: Throwable) { }
            }
        }
        data object Allowed : RawShot
        class Error(val code: Int) : RawShot
    }

    private fun shotMinIntervalMs(): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) SHOT_MIN_INTERVAL_MS else SHOT_MIN_INTERVAL_LEGACY_MS

    private suspend fun capture(copyPixels: Boolean, targetMaxEdge: Int = 0, exactSquare: Int = 0): ShotResult {
        val s = service()
        val o = if (copyPixels) overlay else null
        val minInterval = shotMinIntervalMs()
        // If we are inside Android's screenshot cooldown window, pace BEFORE hiding overlays so we avoid a wasted
        // overlay-hide -> rate-limit-error -> overlay-show cycle and never hold overlays hidden during the sleep.
        if (lastShotAt > 0L) {
            val elapsed = SystemClock.uptimeMillis() - lastShotAt
            val hideLead = if (o != null) 35L else 0L
            val preWait = minInterval - elapsed - hideLead
            if (preWait in 10L..minInterval) delay(preWait)
        }

        suspend fun snapOnce(): RawShot {
            return if (o != null) {
                try {
                    o.hiddenForCapture { takeRawScreenshotOnce(s, copyPixels) }
                } catch (_: OverlayTimeoutException) {
                    AppLog.w(TAG) { "the overlay did not hide in time for the screenshot" }
                    RawShot.Error(-2)
                }
            } else {
                takeRawScreenshotOnce(s, copyPixels)
            }
        }

        var raw = snapOnce()
        if (raw is RawShot.Error && raw.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            val elapsed = SystemClock.uptimeMillis() - lastShotAt
            val waitMs = (minInterval - elapsed).coerceIn(40L, minInterval + 20L)
            AppLog.v(TAG) { "Android allows no screenshot this soon after the last; trying again in $waitMs ms" }
            delay(waitMs)
            raw = snapOnce()
            if (raw is RawShot.Error && raw.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                delay(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) 220L else 500L)
                raw = snapOnce()
            }
        }

        // Overlay visibility is already restored; run GPU downscale / CPU readback concurrently.
        val result: ShotResult = when (raw) {
            RawShot.Allowed -> ShotResult.Allowed
            is RawShot.Error -> ShotResult.Error(raw.code)
            is RawShot.Frame -> gpuDownscaleOrCopy(raw.hw, raw.buffer, targetMaxEdge, exactSquare)
        }
        lastCaptureErrorCode = (result as? ShotResult.Error)?.code ?: 0
        return result
    }

    private fun shotError(code: Int?): String = when (code) {
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "Android's internal error"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "no accessibility access"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "too soon after the last one"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "invalid display"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "invalid window"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "the app protects its screen (secure window)"
        -1 -> "the picture could not be copied"
        -2 -> "timed out"
        else -> "error $code"
    }

    /** Captures the raw hardware frame off the main thread; GPU downscale runs after overlays restore. */
    private suspend fun takeRawScreenshotOnce(
        s: PhoneUseAccessibilityService,
        copyPixels: Boolean,
    ): RawShot =
        withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) { takeRawScreenshotUnbounded(s, copyPixels) }
            ?: RawShot.Error(-2)

    private suspend fun takeRawScreenshotUnbounded(
        s: PhoneUseAccessibilityService,
        copyPixels: Boolean,
    ): RawShot {
        val pendingFrame = AtomicReference<RawShot.Frame?>(null)
        // Android spaces screenshots from request to request, and has noted this one by the time takeScreenshot returns.
        // Counting from the callback instead would add the whole capture to every wait.
        val requestedAt = AtomicLong(0L)
        val raw = suspendCancellableCoroutine<RawShot> { cont ->
            cont.invokeOnCancellation { pendingFrame.getAndSet(null)?.close() }
            s.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                SHOT_EXECUTOR,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        lastShotAt = requestedAt.get().takeIf { it > 0L } ?: SystemClock.uptimeMillis()
                        val buffer = screenshot.hardwareBuffer
                        if (!cont.isActive) {
                            try { buffer.close() } catch (_: Throwable) { }
                            return
                        }
                        if (!copyPixels) {
                            try { buffer.close() } catch (_: Throwable) { }
                            if (cont.isActive) cont.resume(RawShot.Allowed)
                            return
                        }
                        val hw = try {
                            Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        } catch (_: Throwable) {
                            null
                        }
                        if (hw == null) {
                            try { buffer.close() } catch (_: Throwable) { }
                            if (cont.isActive) cont.resume(RawShot.Error(-1))
                            return
                        }
                        val frame = RawShot.Frame(hw, buffer)
                        pendingFrame.set(frame)
                        if (cont.isActive) {
                            cont.resume(frame)
                        } else if (pendingFrame.compareAndSet(frame, null)) {
                            frame.close()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(RawShot.Error(errorCode))
                    }
                },
            )
            requestedAt.set(SystemClock.uptimeMillis())
        }
        if (raw is RawShot.Frame) {
            return pendingFrame.getAndSet(null) ?: RawShot.Error(-2)
        }
        return raw
    }

    /** Aligns width to 64 px (256 B RGBA_8888) so GPU ImageReader rowStride == rowBytes hits the zero-copy path. */
    private fun alignedWidth(rawW: Int, maxEdge: Int): Int {
        if (rawW < 64) return rawW.coerceAtLeast(1)
        return (((rawW + 32) / 64) * 64).coerceIn(64, maxEdge)
    }

    /**
     * Downscales [hw] on the GPU before CPU readback when possible, falling back cleanly to a software copy.
     * Uses a 2-ref counter so [hw] and [buffer] are recycled/closed only after BOTH the caller and the GPU worker
     * have finished with them—preventing native use-after-free even if the GPU worker times out.
     */
    private fun gpuDownscaleOrCopy(
        hw: Bitmap,
        buffer: android.hardware.HardwareBuffer,
        targetMaxEdge: Int,
        exactSquare: Int,
    ): ShotResult {
        val dstW: Int
        val dstH: Int
        if (exactSquare > 0) {
            dstW = exactSquare
            dstH = exactSquare
        } else if (targetMaxEdge > 0) {
            val longest = maxOf(hw.width, hw.height)
            val rawW = if (longest <= targetMaxEdge) hw.width else (hw.width * (targetMaxEdge.toFloat() / longest)).toInt().coerceAtLeast(1)
            dstW = if (longest <= targetMaxEdge) rawW else alignedWidth(rawW, targetMaxEdge)
            dstH = if (longest <= targetMaxEdge) hw.height else (hw.height * (targetMaxEdge.toFloat() / longest)).toInt().coerceAtLeast(1)
        } else {
            return try {
                val copy = hw.copy(Bitmap.Config.ARGB_8888, true)
                if (copy != null) ShotResult.Ok(copy) else ShotResult.Error(-1)
            } catch (_: Throwable) {
                ShotResult.Error(-1)
            } finally {
                try { hw.recycle() } catch (_: Throwable) { }
                try { buffer.close() } catch (_: Throwable) { }
            }
        }
        val refs = AtomicInteger(2)
        val release = {
            if (refs.decrementAndGet() == 0) {
                try { hw.recycle() } catch (_: Throwable) { }
                try { buffer.close() } catch (_: Throwable) { }
            }
        }
        return try {
            when (val scaled = GpuScaler.scaleToSoftware(hw, dstW, dstH, release)) {
                is GpuScaler.ScaleResult.Ok -> ShotResult.Ok(scaled.bitmap)
                GpuScaler.ScaleResult.TimedOut -> ShotResult.Error(-2)
                GpuScaler.ScaleResult.Fallback -> {
                    val copy = hw.copy(Bitmap.Config.ARGB_8888, true)
                    if (copy != null) ShotResult.Ok(copy) else ShotResult.Error(-1)
                }
            }
        } catch (_: Throwable) {
            ShotResult.Error(-1)
        } finally {
            release()
        }
    }

    override suspend fun tap(x: Int, y: Int): Boolean {
        val d = displayBounds(service())
        val cx = x.coerceIn(0, maxOf(0, d.width() - 1))
        val cy = y.coerceIn(0, maxOf(0, d.height() - 1))
        return logged({ "tap at ($cx, $cy)" }, { mark(cx, cy) }) {
            mutatingAction {
                overlay?.showTouch(cx, cy)
                passThrough(cx, cy) { dispatch(point(cx, cy, TAP_MS), TAP_MS) }
            }
        }
    }

    override suspend fun longPress(x: Int, y: Int): Boolean {
        val d = displayBounds(service())
        val cx = x.coerceIn(0, maxOf(0, d.width() - 1))
        val cy = y.coerceIn(0, maxOf(0, d.height() - 1))
        return logged({ "long press at ($cx, $cy)" }, { mark(cx, cy) }) {
            mutatingAction {
                overlay?.showTouch(cx, cy, long = true)
                passThrough(cx, cy) { dispatch(point(cx, cy, LONG_PRESS_MS), LONG_PRESS_MS) }
            }
        }
    }

    override suspend fun click(node: UiNode, long: Boolean): Boolean =
        logged({ "${if (long) "long click" else "click"} ${describe(node)}" }, { mark(node.bounds.centerX, node.bounds.centerY) }) {
            mutatingAction {
                overlay?.releaseInputFocus()
                clickNode(node, long)
            }
        }

    private fun clickNode(node: UiNode, long: Boolean): Boolean {
        val live = AccessibilityTreeReader(service()).resolve(node) ?: return refused { "the element is not on the live screen any more" }
        val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var cur: AccessibilityNodeInfo? = live
        for (depth in 0..CLICK_PARENT_DEPTH) {
            val n = cur ?: return refused { "neither the element nor a parent can be clicked" }
            val wantsClick = if (long) n.isLongClickable else n.isClickable
            if (wantsClick) {
                if (!n.isEnabled) {
                    // Never climb to an enclosing clickable row/card when the targeted button itself is disabled.
                    if (depth == 0) return refused { "the element is disabled" }
                } else {
                    if (!n.isVisibleToUser) return refused { "the clickable element is not visible" }
                    overlay?.showTouch(node.bounds.centerX, node.bounds.centerY, long = long)
                    if (depth > 0) AppLog.v(TAG) { "clicking its parent $depth up: ${n.className} id=${n.viewIdResourceName}" }
                    return n.performAction(action) || refused { "the app refused the click" }
                }
            }
            cur = n.parent
        }
        return refused { "neither the element nor its parents ($CLICK_PARENT_DEPTH up) can be clicked: disabled or not clickable" }
    }

    override fun planSwipe(x1: Int, y1: Int, x2: Int, y2: Int): SwipePath {
        val stroke = keepOffEdges(service(), EdgeGuard.Stroke(x1, y1, x2, y2))
        return SwipePath(stroke.x1, stroke.y1, stroke.x2, stroke.y2)
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val g = keepOffEdges(service(), EdgeGuard.Stroke(x1, y1, x2, y2))
        val asked = if (g == EdgeGuard.Stroke(x1, y1, x2, y2)) "" else ", moved off the edge from ($x1, $y1) → ($x2, $y2)"
        return logged({ "swipe (${g.x1}, ${g.y1}) → (${g.x2}, ${g.y2}) in $durationMs ms$asked" }, { mark(g.x1, g.y1, g.x2, g.y2) }) {
            mutatingAction {
                overlay?.showTouch(g.x1, g.y1, g.x2, g.y2)
                passThrough(g.x1, g.y1) { dispatch(line(g.x1, g.y1, g.x2, g.y2, durationMs), durationMs) }
            }
        }
    }

    override fun planDrag(x1: Int, y1: Int, x2: Int, y2: Int): SwipePath {
        val stroke = keepStartOffEdges(service(), EdgeGuard.Stroke(x1, y1, x2, y2))
        return SwipePath(stroke.x1, stroke.y1, stroke.x2, stroke.y2)
    }

    override suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, durationMs: Long): Boolean {
        val g = keepStartOffEdges(service(), EdgeGuard.Stroke(x1, y1, x2, y2))
        val hold = holdMs.coerceIn(0L, MAX_DRAG_HOLD_MS)
        val move = durationMs.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS)
        val asked = if (g == EdgeGuard.Stroke(x1, y1, x2, y2)) "" else ", start moved off the edge from ($x1, $y1)"
        return logged(
            { "drag (${g.x1}, ${g.y1}) → (${g.x2}, ${g.y2}) hold $hold ms + $move ms$asked" },
            { mark(g.x1, g.y1, g.x2, g.y2) },
        ) {
            mutatingAction {
                overlay?.showTouch(g.x1, g.y1, g.x2, g.y2)
                passThrough(listOf(g.x1 to g.y1, g.x2 to g.y2)) {
                    dispatchDrag(g.x1, g.y1, g.x2, g.y2, hold, move)
                }
            }
        }
    }

    override suspend fun pinch(x: Int, y: Int, zoomIn: Boolean, durationMs: Long): Boolean {
        val e = edges(service())
        val (a, b) = EdgeGuard.pinch(x, y, zoomIn, e.width, e.height, e.side, e.top, e.bottom)
        return logged({ "pinch ${if (zoomIn) "in" else "out"} at ($x, $y): $a and $b" }, { mark(a.x1, a.y1, b.x1, b.y1) }) {
            mutatingAction {
                overlay?.showTouch(a.x1, a.y1, a.x2, a.y2)
                overlay?.showTouch(b.x1, b.y1, b.x2, b.y2)
                dispatchPair(path(a), path(b), listOf(a.x1 to a.y1, b.x1 to b.y1), durationMs)
            }
        }
    }

    override fun planRotate(x: Int, y: Int, degrees: Int, spreadPx: Int?) = edges(service()).rotate(x, y, degrees, spreadPx)

    override fun planTwoFingerSwipe(x1: Int, y1: Int, x2: Int, y2: Int) = edges(service()).twoFingerSwipe(x1, y1, x2, y2)

    override suspend fun executeTwoFinger(plan: TwoFingerGesture, durationMs: Long): Boolean =
        logged({ "two fingers: $plan in $durationMs ms" }, { plan.starts.let { (a, b) -> mark(a.first, a.second, b.first, b.second) } }) {
            mutatingAction { runTwoFinger(plan, durationMs) }
        }

    private suspend fun runTwoFinger(plan: TwoFingerGesture, durationMs: Long): Boolean {
        // Refuse a plan if the display changed during confirmation and would now move either contact.
        val paths = when (plan) {
            is TwoFingerGesture.Rotation -> {
                if (planRotate(plan.cx, plan.cy, plan.degrees, 2 * plan.radius) != plan) return refused { "the display changed, so the gesture no longer fits" }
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
                if (planTwoFingerSwipe(plan.x1, plan.y1, plan.x2, plan.y2) != plan) return refused { "the display changed, so the gesture no longer fits" }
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

    /** Cached display and system gesture strips from [PhoneUseAccessibilityService]. */
    private fun edges(s: PhoneUseAccessibilityService): EdgeGuard.Edges = s.edgeGuardEdges()

    private fun keepOffEdges(s: PhoneUseAccessibilityService, stroke: EdgeGuard.Stroke): EdgeGuard.Stroke {
        val e = edges(s)
        return EdgeGuard.keepOff(stroke, e.width, e.height, e.side, e.top, e.bottom)
    }

    private fun keepStartOffEdges(s: PhoneUseAccessibilityService, stroke: EdgeGuard.Stroke): EdgeGuard.Stroke {
        val e = edges(s)
        return EdgeGuard.keepStartOff(stroke, e.width, e.height, e.side, e.top, e.bottom)
    }

    private fun path(s: EdgeGuard.Stroke) = Path().apply {
        moveTo(s.x1.toFloat(), s.y1.toFloat())
        lineTo(s.x2.toFloat(), s.y2.toFloat())
    }

    private fun pointPath(x: Int, y: Int) = Path().apply { moveTo(x.toFloat(), y.toFloat()) }

    private fun linePath(x1: Int, y1: Int, x2: Int, y2: Int) = Path().apply {
        moveTo(x1.toFloat(), y1.toFloat())
        lineTo(x2.toFloat(), y2.toFloat())
    }

    private fun point(x: Int, y: Int, ms: Long): GestureDescription {
        val path = pointPath(x, y)
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS)))
            .build()
    }

    private fun line(x1: Int, y1: Int, x2: Int, y2: Int, ms: Long): GestureDescription {
        val path = linePath(x1, y1, x2, y2)
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS)))
            .build()
    }

    private class DragSegment(val path: Path, val durationMs: Long, val endX: Int, val endY: Int)

    /**
     * Dispatches a single continuous finger gesture: optional stationary hold at (x1, y1), smooth drag to (x2, y2),
     * and a brief settle pause at (x2, y2) so release velocity is zero (no accidental fling on sliders/scrolls).
     */
    private suspend fun dispatchDrag(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        holdMs: Long,
        moveMs: Long,
        settleMs: Long = DRAG_SETTLE_MS,
    ): Boolean {
        val s = service()
        if (x1 == x2 && y1 == y2) {
            val total = (holdMs + moveMs).coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS)
            return dispatch(point(x1, y1, total), total)
        }
        val segments = buildList {
            if (holdMs > 0L) add(DragSegment(pointPath(x1, y1), holdMs, x1, y1))
            add(DragSegment(linePath(x1, y1, x2, y2), moveMs, x2, y2))
            if (settleMs > 0L) add(DragSegment(pointPath(x2, y2), settleMs, x2, y2))
        }
        val limit = segments.sumOf { it.durationMs } + GESTURE_SLACK_MS
        return withTimeoutOrNull(limit) { dispatchStrokeChain(s, segments) }
            ?: refused { "Android never said how the drag ended ($limit ms)" }
    }

    private suspend fun dispatchStrokeChain(s: PhoneUseAccessibilityService, segments: List<DragSegment>): Boolean {
        return suspendCancellableCoroutine { cont ->
            val cancelled = AtomicBoolean(false)
            cont.invokeOnCancellation { cancelled.set(true) }

            fun releaseHeld(stroke: GestureDescription.StrokeDescription, x: Int, y: Int) {
                try {
                    val lift = stroke.continueStroke(pointPath(x, y), 0L, MIN_GESTURE_MS, false)
                    s.dispatchGesture(GestureDescription.Builder().addStroke(lift).build(), null, GESTURE_HANDLER)
                } catch (_: Throwable) {
                }
            }

            fun send(index: Int, previous: GestureDescription.StrokeDescription?) {
                val seg = segments[index]
                val willContinue = index < segments.lastIndex
                try {
                    val stroke = if (previous == null) {
                        GestureDescription.StrokeDescription(seg.path, 0L, seg.durationMs, willContinue)
                    } else {
                        previous.continueStroke(seg.path, 0L, seg.durationMs, willContinue)
                    }
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    val accepted = s.dispatchGesture(
                        gesture,
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (!willContinue) {
                                    if (cont.isActive) cont.resume(true)
                                    return
                                }
                                if (cancelled.get() || !cont.isActive) {
                                    releaseHeld(stroke, seg.endX, seg.endY)
                                    return
                                }
                                send(index + 1, stroke)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                AppLog.w(TAG) { "Android cancelled the drag at step ${index + 1}/${segments.size} (a touch of the user's, or another gesture)" }
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        GESTURE_HANDLER,
                    )
                    if (!accepted) {
                        AppLog.w(TAG) { "Android did not accept drag step ${index + 1}/${segments.size}" }
                        if (previous != null) {
                            val prevSeg = segments[index - 1]
                            releaseHeld(previous, prevSeg.endX, prevSeg.endY)
                        }
                        if (cont.isActive) cont.resume(false)
                    }
                } catch (t: Throwable) {
                    AppLog.w(TAG, t) { "drag step ${index + 1}/${segments.size} failed to dispatch" }
                    if (previous != null) {
                        val prevSeg = segments[index - 1]
                        releaseHeld(previous, prevSeg.endX, prevSeg.endY)
                    }
                    if (cont.isActive) cont.resume(false)
                }
            }

            // Serialize start and continuations on GESTURE_HANDLER so inter-segment gaps stay sub-millisecond.
            if (!GESTURE_HANDLER.post {
                    if (cancelled.get() || !cont.isActive) return@post
                    send(0, null)
                }
            ) {
                if (cont.isActive) cont.resume(false)
            }
        }
    }

    /**
     * Dispatches [gesture] ([ms] long) and waits for its result, at most [ms] + [GESTURE_SLACK_MS]: a callback
     * that never comes (service disconnected, screen turned off) counts as failure instead of hanging the run
     * with the blocker letting touches through.
     */
    private suspend fun dispatch(gesture: GestureDescription, ms: Long): Boolean {
        val s = service()
        val limit = ms.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS) + GESTURE_SLACK_MS
        return withTimeoutOrNull(limit) { dispatchUnbounded(s, gesture) } ?: refused { "Android never said how the gesture ended ($limit ms)" }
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
                        AppLog.w(TAG) { "Android cancelled the gesture (a touch of the user's, or another gesture)" }
                        if (cont.isActive) cont.resume(false)
                    }
                },
                GESTURE_HANDLER,
            )
            if (!accepted) AppLog.w(TAG) { "Android did not accept the gesture" }
            if (!accepted && cont.isActive) cont.resume(false)
        }
    }

    override suspend fun setText(node: UiNode, text: String): Boolean =
        logged({ "type ${text.length} characters into ${describe(node)}" }, { mark(node.bounds.centerX, node.bounds.centerY) }) {
            mutatingAction {
                overlay?.releaseInputFocus()
                typeInto(node, text)
            }
        }

    private fun focusMatchesField(focused: AccessibilityNodeInfo, fr: Rect, node: UiNode): Boolean {
        if (focused.windowId != node.windowId) return false
        val fb = Bounds(fr.left, fr.top, fr.right, fr.bottom)
        if (fb.intersects(node.bounds)) return true
        // When tapping a bottom input opens the IME (ADJUST_RESIZE/ADJUST_PAN), the field shifts upward.
        if (node.viewId != null && node.viewId == focused.viewIdResourceName) return true
        val sameClass = node.className == null || node.className == focused.className?.toString()
        val horizontalOverlap = fr.left < node.bounds.right && node.bounds.left < fr.right
        val shiftedUp = fr.bottom <= node.bounds.bottom + 60
        return sameClass && horizontalOverlap && shiftedUp &&
            (node.hint == null || focused.hintText?.toString() == node.hint)
    }

    private enum class ImeCommitResult { COMMITTED, NOT_READY, REJECTED }

    private suspend fun typeInto(node: UiNode, text: String): Boolean {
        val s = service()
        val reader = AccessibilityTreeReader(s)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val live = reader.resolve(node)
        if (live != null) {
            if (!live.isEditable || live.isPassword || !live.isEnabled || !live.isVisibleToUser) {
                return refused { "the field takes no text: editable=${live.isEditable} password=${live.isPassword} enabled=${live.isEnabled} visible=${live.isVisibleToUser}" }
            }
            if (live.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        }
        AppLog.d(TAG) { (if (live == null) "the field was not found" else "the field refused the text") + "; tapping it and typing into what gets the focus" }
        // Fallback: tap the field and poll until input focus lands on it (usually 25-50 ms instead of a flat 200 ms sleep).
        val d = displayBounds(s)
        val b = (node.uncovered ?: node.bounds).clippedTo(d.width(), d.height())
        if (!tap(b.centerX, b.centerY)) return false
        var focused: AccessibilityNodeInfo? = null
        val fr = Rect()
        val deadline = SystemClock.uptimeMillis() + FOCUS_WAIT_MS
        while (true) {
            val revBefore = s.idleWaiter.revision
            val candidate = s.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (candidate != null) {
                focused = candidate
                candidate.getBoundsInScreen(fr)
                // Only exit early once an editable node matching [node] holds focus; if focus currently sits on a
                // non-editable wrapper (e.g. a ScrollView in a rich editor), wait in case an inner field takes it.
                if (candidate.isEditable && focusMatchesField(candidate, fr, node)) break
            }
            val remaining = deadline - SystemClock.uptimeMillis()
            if (remaining <= 0L) break
            s.idleWaiter.awaitRevisionChange(revBefore, minOf(FOCUS_POLL_MS, remaining))
        }
        if (focused == null) return refused { "nothing got the input focus" }
        val ownWindow = focused.packageName?.toString() == AccessibilityTreeReader.OWN_PACKAGE
        if (focused.isPassword || ownWindow || !focused.isVisibleToUser || focused.windowId != node.windowId) {
            return refused { "another field has the focus: ${focused.packageName} ${focused.className} id=${focused.viewIdResourceName} window=${focused.windowId} password=${focused.isPassword} editable=${focused.isEditable}" }
        }
        // Only the field that was tapped (or shifted upward by IME): a missed tap leaves focus elsewhere.
        focused.getBoundsInScreen(fr)
        if (focused.isEditable) {
            if (node.viewId != null && node.viewId != focused.viewIdResourceName) {
                return refused { "another field has the focus: ${focused.packageName} ${focused.className} id=${focused.viewIdResourceName} window=${focused.windowId} password=${focused.isPassword} editable=${focused.isEditable}" }
            }
            if (!focusMatchesField(focused, fr, node)) return refused { "the field with the focus is elsewhere, at $fr" }
            if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
            if (fallbackTypeText(s, target = focused, host = null, text = text)) return true
            return refused { "the focused field refused setText and fallback input: actions=${actionIds(focused)}" }
        }
        // Composite/rich-text editors often keep FOCUS_INPUT on a non-editable host container (e.g. ScrollView or
        // custom document canvas) while exposing an overlapping editable child node. Re-verify the editable target
        // is still live in the same window and overlaps the focused host (even after IME resize/pan).
        val target = reader.resolve(node)
            ?.takeIf { it.isEditable && !it.isPassword && it.isEnabled && it.isVisibleToUser && it.windowId == node.windowId }
            ?: return refused { "another field has the focus: ${focused.packageName} ${focused.className} id=${focused.viewIdResourceName} window=${focused.windowId} password=${focused.isPassword} editable=${focused.isEditable}" }
        val tr = Rect()
        target.getBoundsInScreen(tr)
        val fb = Bounds(fr.left, fr.top, fr.right, fr.bottom)
        val tb = Bounds(tr.left, tr.top, tr.right, tr.bottom)
        if (!fb.intersects(tb) && !focusMatchesField(focused, fr, node)) {
            return refused { "the field with the focus is elsewhere, at $fr" }
        }
        if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        if (fallbackTypeText(s, target = target, host = focused, text = text)) return true
        return refused { "composite editor refused setText and fallback input: targetActions=${actionIds(target)} hostActions=${actionIds(focused)}" }
    }

    private suspend fun fallbackTypeText(
        s: PhoneUseAccessibilityService,
        target: AccessibilityNodeInfo,
        host: AccessibilityNodeInfo?,
        text: String,
    ): Boolean {
        if (target.isPassword || host?.isPassword == true) return false
        val expectedPkg = target.packageName?.toString()
            ?: host?.packageName?.toString()
            ?: return false
        if (expectedPkg == AccessibilityTreeReader.OWN_PACKAGE) return false
        val existingLen = existingEditableLength(target)
        if (commitViaInputMethod(s, expectedPkg, text, replaceExisting = existingLen > 0)) {
            AppLog.d(TAG) { "typed via AccessibilityInputConnection" }
            return true
        }
        if (pasteInto(s, target, host, text, existingLen)) {
            AppLog.d(TAG) { "typed via clipboard paste" }
            return true
        }
        return false
    }

    private suspend fun commitViaInputMethod(
        s: PhoneUseAccessibilityService,
        expectedPackage: String,
        text: String,
        replaceExisting: Boolean,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val deadline = SystemClock.uptimeMillis() + IME_WAIT_MS
        while (true) {
            val outcome = withContext(Dispatchers.Main.immediate) {
                tryCommitViaInputMethod(s, expectedPackage, text, replaceExisting)
            }
            when (outcome) {
                ImeCommitResult.COMMITTED -> return true
                ImeCommitResult.REJECTED -> return false
                ImeCommitResult.NOT_READY -> {
                    val remaining = deadline - SystemClock.uptimeMillis()
                    if (remaining <= 0L) return false
                    delay(minOf(FOCUS_POLL_MS, remaining))
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun tryCommitViaInputMethod(
        s: PhoneUseAccessibilityService,
        expectedPackage: String,
        text: String,
        replaceExisting: Boolean,
    ): ImeCommitResult {
        val im = s.inputMethod ?: return ImeCommitResult.REJECTED
        if (!im.currentInputStarted) return ImeCommitResult.NOT_READY
        val info = im.currentInputEditorInfo ?: return ImeCommitResult.NOT_READY
        val ic = im.currentInputConnection ?: return ImeCommitResult.NOT_READY
        if (info.packageName != expectedPackage) return ImeCommitResult.NOT_READY
        if (isPasswordInputType(info.inputType)) {
            AppLog.w(TAG) { "refusing AccessibilityInputConnection on password inputType=${info.inputType}" }
            return ImeCommitResult.REJECTED
        }
        val hasExisting = replaceExisting ||
            runCatching { ic.getSurroundingText(8, 8, 0)?.text?.any { !it.isWhitespace() } == true }.getOrDefault(false)
        if (hasExisting) {
            ic.performContextMenuAction(android.R.id.selectAll)
        }
        ic.commitText(text, 1, null)
        return ImeCommitResult.COMMITTED
    }

    private suspend fun pasteInto(
        s: PhoneUseAccessibilityService,
        target: AccessibilityNodeInfo,
        host: AccessibilityNodeInfo?,
        text: String,
        existingLen: Int,
    ): Boolean {
        if (text.isEmpty()) return existingLen == 0
        val cm = runCatching { s.getSystemService(ClipboardManager::class.java) }.getOrNull() ?: return false
        val previous = runCatching { cm.primaryClip }.getOrNull()
        val wrote = runCatching {
            cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
            true
        }.getOrDefault(false)
        if (!wrote) return false
        if (existingLen > 0) selectAllOnNode(target, existingLen)
        var pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (!pasted) {
            delay(PASTE_SETTLE_MS)
            target.refresh()
            if (target.isEditable && !target.isPassword && target.isEnabled && target.isVisibleToUser) {
                val refreshedLen = existingEditableLength(target)
                if (refreshedLen > 0) selectAllOnNode(target, refreshedLen)
                pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
        }
        if (!pasted && host != null && !host.isPassword && host.isVisibleToUser) {
            host.refresh()
            if (!host.isPassword && host.isVisibleToUser) {
                pasted = host.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
        }
        if (previous != null) {
            if (pasted) delay(CLIPBOARD_RESTORE_MS)
            try {
                cm.setPrimaryClip(previous)
            } catch (_: Throwable) {
            }
        }
        return pasted
    }

    private fun existingEditableLength(node: AccessibilityNodeInfo): Int {
        if (node.isShowingHintText) return 0
        val text = node.text ?: return 0
        val hint = node.hintText
        if (hint != null && text.toString() == hint.toString()) return 0
        return text.length
    }

    private fun selectAllOnNode(node: AccessibilityNodeInfo, len: Int) {
        if (len <= 0) return
        val sel = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
    }

    private fun actionIds(node: AccessibilityNodeInfo): List<Int> =
        runCatching { node.actionList.map { it.id } }.getOrDefault(emptyList())

    override suspend fun imeEnter(node: UiNode): Boolean = logged({ "press enter in ${describe(node)}" }) {
        mutatingAction {
            overlay?.releaseInputFocus()
            enter(node)
        }
    }

    private suspend fun enter(node: UiNode): Boolean {
        val s = service()
        // The field's text has just changed, so match by class, window, id and position; fall back to FOCUS_INPUT
        // if typing grew the editor (multiline) or the IME shifted its bounds.
        val live = AccessibilityTreeReader(s).resolve(node.copy(text = null))
            ?: s.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf {
                it.windowId == node.windowId && it.isEditable && !it.isPassword && it.isVisibleToUser &&
                    (node.viewId == null || it.viewIdResourceName == node.viewId)
            }
            ?: return refused { "the field is not on the live screen any more" }
        if (live.isPassword || !live.isEditable || !live.isVisibleToUser) return refused { "the field takes no enter: password=${live.isPassword} editable=${live.isEditable} visible=${live.isVisibleToUser}" }
        if (live.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) return true
        val pkg = live.packageName?.toString()?.takeIf { it != AccessibilityTreeReader.OWN_PACKAGE } ?: return false
        if (submitViaInputMethod(s, pkg)) {
            AppLog.d(TAG) { "pressed enter via AccessibilityInputConnection" }
            return true
        }
        return false
    }

    private suspend fun submitViaInputMethod(s: PhoneUseAccessibilityService, expectedPackage: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return withContext(Dispatchers.Main.immediate) {
            val im = s.inputMethod ?: return@withContext false
            if (!im.currentInputStarted) return@withContext false
            val info = im.currentInputEditorInfo ?: return@withContext false
            val ic = im.currentInputConnection ?: return@withContext false
            if (info.packageName != expectedPackage || isPasswordInputType(info.inputType)) return@withContext false
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                ic.performEditorAction(action)
            } else {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
            true
        }
    }

    override suspend fun scroll(node: UiNode?, direction: String): Boolean =
        logged({ "scroll $direction in ${node?.let(::describe) ?: "the middle of the screen"}" }) {
            // Capture the latest screen snapshot before mutatingAction invalidates latestRead,
            // so whole-screen vertical scrolls can target the primary scrollable list and avoid toolbars/keyboards/players.
            val contextSnap = if (node == null && (direction == "up" || direction == "down")) {
                latestRead?.snap ?: synchronized(shown) { shown.firstOrNull()?.snap }
            } else {
                null
            }
            mutatingAction {
                overlay?.releaseInputFocus()
                scrollIn(node, direction, allowSwipe = true, contextSnap = contextSnap)
            }
        }

    override suspend fun scrollOnly(node: UiNode, direction: String): Boolean =
        logged({ "accessibility scroll $direction in ${describe(node)}" }) {
            mutatingAction { scrollIn(node, direction, allowSwipe = false, contextSnap = null) }
        }

    private fun performAccessibilityScroll(live: AccessibilityNodeInfo, direction: String): Boolean {
        val actions = live.actionList
        val directional = when (direction) {
            "up" -> AccessibilityAction.ACTION_SCROLL_UP
            "down" -> AccessibilityAction.ACTION_SCROLL_DOWN
            "left" -> AccessibilityAction.ACTION_SCROLL_LEFT
            else -> AccessibilityAction.ACTION_SCROLL_RIGHT
        }
        if (actions.contains(directional)) return live.performAction(directional.id)
        val hasVertical = actions.contains(AccessibilityAction.ACTION_SCROLL_UP) ||
            actions.contains(AccessibilityAction.ACTION_SCROLL_DOWN)
        val hasHorizontal = actions.contains(AccessibilityAction.ACTION_SCROLL_LEFT) ||
            actions.contains(AccessibilityAction.ACTION_SCROLL_RIGHT)
        if (!ScrollPlan.allowGenericAccessibilityScroll(hasVertical, hasHorizontal)) return false
        val generic = if (direction == "down" || direction == "right") {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return live.performAction(generic)
    }

    private suspend fun scrollIn(
        node: UiNode?,
        direction: String,
        allowSwipe: Boolean = true,
        contextSnap: ScreenSnapshot? = null,
    ): Boolean {
        val s = service()
        if (direction !in DIRECTIONS) return false
        val vertical = direction == "up" || direction == "down"
        if (vertical && allowSwipe) {
            return scrollVertical(s, node, direction, contextSnap)
        }
        if (node != null) {
            val live = AccessibilityTreeReader(s).resolve(node)
            if (live != null) {
                if (!allowSwipe && (!live.isScrollable || !live.isVisibleToUser || live.rangeInfo != null)) return false
                if (performAccessibilityScroll(live, direction)) return true
            }
            if (!allowSwipe) return false
            AppLog.d(TAG) { (if (live == null) "the list was not found" else "the list refused to scroll") + "; swiping over it instead" }
            val b = node.uncovered ?: node.bounds
            val d = displayBounds(s)
            val l = maxOf(b.left, 0)
            val t = maxOf(b.top, 0)
            val r = minOf(b.right, d.width())
            val bt = minOf(b.bottom, d.height())
            if (r <= l || bt <= t) return refused { "the list is off the screen" }
            return swipeInside(l, t, r, bt, direction, targeted = true)
        }
        if (!allowSwipe) return false
        val m = displayBounds(s)
        return swipeInside(0, 0, m.width(), m.height(), direction, targeted = false)
    }

    /**
     * Controlled zero-fling vertical scroll: drags a predictable ~72% of the visible scrollable viewport and
     * holds briefly at the end so VelocityTracker sees zero release velocity and the screen settles immediately.
     */
    private suspend fun scrollVertical(
        s: PhoneUseAccessibilityService,
        node: UiNode?,
        direction: String,
        contextSnap: ScreenSnapshot?,
    ): Boolean {
        val d = displayBounds(s)
        val e = edges(s)
        if (node != null) {
            val visible = (node.uncovered ?: node.bounds).clippedTo(d.width(), d.height())
            if (!node.hasRange && !TreeCompressor.isSeekControl(node) && !visible.isEmpty) {
                ScrollPlan.verticalDrag(visible, direction, e, fromFullDisplay = false)?.let { plan ->
                    return verticalScrollDrag(plan)
                }
            }
            val live = AccessibilityTreeReader(s).resolve(node)
            if (live != null && performAccessibilityScroll(live, direction)) return true
            if (visible.isEmpty) return refused { "the list is off the screen" }
            AppLog.d(TAG) { "small vertical list refused accessibility scroll; dragging inside $visible" }
            val cx = visible.centerX.coerceIn(e.side, maxOf(e.side, e.width - 1 - e.side))
            val cy = visible.centerY
            val dy = ((visible.bottom - visible.top) * 0.3f).toInt()
            if (dy < MIN_SCROLL_SPAN_PX) return refused { "the container is too short to scroll $direction" }
            val raw = if (direction == "down") {
                EdgeGuard.Stroke(cx, cy + dy, cx, cy - dy)
            } else {
                EdgeGuard.Stroke(cx, cy - dy, cx, cy + dy)
            }
            val safe = EdgeGuard.keepOff(raw, e.width, e.height, e.side, e.top, e.bottom)
            val signedDelta = safe.y2 - safe.y1
            val rightDirection = if (direction == "down") signedDelta <= -MIN_SCROLL_SPAN_PX else signedDelta >= MIN_SCROLL_SPAN_PX
            if (!rightDirection) {
                return refused { "the container is too short to scroll $direction" }
            }
            return verticalScrollDrag(ScrollPlan.VerticalDrag(safe.x1, safe.y1, safe.x2, safe.y2))
        }
        val detected = contextSnap
            ?.takeIf { it.displayWidth == d.width() && it.displayHeight == d.height() }
            ?.let { ScrollPlan.findVerticalScrollBounds(it, direction) }
        val plan = detected?.let { ScrollPlan.verticalDrag(it, direction, e, fromFullDisplay = false) }
            ?: ScrollPlan.verticalDrag(Bounds(0, 0, d.width(), d.height()), direction, e, fromFullDisplay = true)
            ?: return refused { "the screen is too short to scroll $direction" }
        if (detected != null) AppLog.v(TAG) { "vertical scroll $direction targeting detected list $detected" }
        return verticalScrollDrag(plan)
    }

    private suspend fun verticalScrollDrag(plan: ScrollPlan.VerticalDrag): Boolean =
        logged(
            { "vertical scroll drag (${plan.x1}, ${plan.y1}) → (${plan.x2}, ${plan.y2}) in $SCROLL_MOVE_MS+${SCROLL_SETTLE_HOLD_MS} ms" },
            { mark(plan.x1, plan.y1, plan.x2, plan.y2) },
        ) {
            overlay?.showTouch(plan.x1, plan.y1, plan.x2, plan.y2)
            passThrough(plan.x1, plan.y1) {
                dispatchDrag(
                    plan.x1, plan.y1, plan.x2, plan.y2,
                    holdMs = 0L,
                    moveMs = SCROLL_MOVE_MS,
                    settleMs = SCROLL_SETTLE_HOLD_MS,
                )
            }
        }

    /** "down" reveals content further down, so the finger moves up. Uses the middle 60% of the box. */
    private suspend fun swipeInside(l: Int, t: Int, r: Int, b: Int, direction: String, targeted: Boolean): Boolean {
        val cx = (l + r) / 2
        val cy = (t + b) / 2
        val dx = ((r - l) * 0.3f).toInt()
        val dy = ((b - t) * 0.3f).toInt()
        val horizontal = direction == "left" || direction == "right"
        if (horizontal && dx < MIN_SCROLL_SPAN_PX) return refused { "the container is too narrow to scroll $direction" }
        if (!horizontal && dy < MIN_SCROLL_SPAN_PX) return refused { "the container is too short to scroll $direction" }
        if (targeted && horizontal) {
            // Keep horizontal swipes inside a top/bottom carousel without EdgeGuard pushing y out of the carousel.
            val e = edges(service())
            val rawX1 = if (direction == "right") cx + dx else cx - dx
            val rawX2 = if (direction == "right") cx - dx else cx + dx
            val x1 = rawX1.coerceIn(e.side, maxOf(e.side, e.width - 1 - e.side))
            val x2 = (rawX2 + (x1 - rawX1)).coerceIn(0, maxOf(0, e.width - 1))
            val y = cy.coerceIn(0, maxOf(0, e.height - 1))
            return logged({ "swipe ($x1, $y) → ($x2, $y) in $SCROLL_SWIPE_MS ms" }, { mark(x1, y, x2, y) }) {
                overlay?.showTouch(x1, y, x2, y)
                passThrough(x1, y) { dispatch(line(x1, y, x2, y, SCROLL_SWIPE_MS), SCROLL_SWIPE_MS) }
            }
        }
        return when (direction) {
            "down" -> swipe(cx, cy + dy, cx, cy - dy, SCROLL_SWIPE_MS)
            "up" -> swipe(cx, cy - dy, cx, cy + dy, SCROLL_SWIPE_MS)
            "right" -> swipe(cx + dx, cy, cx - dx, cy, SCROLL_SWIPE_MS)
            "left" -> swipe(cx - dx, cy, cx + dx, cy, SCROLL_SWIPE_MS)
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
        return logged({ "press ${action.name}" }) {
            mutatingAction {
                // BACK and friends must reach the app, not a focused dock text field.
                overlay?.releaseInputFocus()
                s.performGlobalAction(code)
            }
        }
    }

    override suspend fun launchApp(packageName: String, fresh: Boolean): Boolean =
        logged({ "open app $packageName${if (fresh) " from its start screen" else ""}" }) {
            mutatingAction { launch(packageName, fresh) }
        }

    private fun launch(packageName: String, fresh: Boolean): Boolean {
        val s = service()
        val intent = s.packageManager.getLaunchIntentForPackage(packageName) ?: return refused { "$packageName is not installed or has no screen to open" }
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
    override suspend fun openUri(uri: String): Boolean = logged({ "open link $uri" }) {
        mutatingAction { open(uri) }
    }

    private fun open(uri: String): Boolean {
        val s = service()
        OpenUriPolicy.refusal(uri, s.packageName)?.let { why -> return refused { "not allowed: $why" } }
        val intent = try {
            when {
                uri.startsWith("intent:") -> Intent.parseUri(uri, Intent.URI_INTENT_SCHEME).apply {
                    selector = null
                    clipData = null
                }
                SETTINGS_ACTION.matches(uri) -> Intent(uri)
                else -> Intent(Intent.ACTION_VIEW, Uri.parse(uri))
            }
        } catch (e: URISyntaxException) {
            return refused { "not a valid link: $e" }
        }
        // Checked again on the parsed intent, whatever spelling the URI used.
        if (intent.component?.packageName == s.packageName || intent.`package` == s.packageName ||
            intent.data?.authority?.startsWith(s.packageName, ignoreCase = true) == true
        ) return refused { "not allowed: it opens this app itself" }
        intent.flags = OpenUriPolicy.launchFlags(intent.action)
        return start(s, intent)
    }

    private fun start(s: PhoneUseAccessibilityService, intent: Intent): Boolean =
        try {
            s.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            refused { "no app opens it: $e" }
        } catch (e: SecurityException) {
            refused { "Android does not allow it: $e" }
        } catch (e: IllegalArgumentException) {
            refused { "a malformed intent: $e" }
        }

    internal fun invalidateInstalledApps() = apps.invalidate()

    /** Loads the list in the background unless it is there, so that opening an app does not wait for it. */
    internal fun prewarmInstalledApps() {
        readScope.launch {
            try {
                installedApps()
            } catch (_: Exception) {
                // Service may not be ready yet; next call populates the cache.
            }
        }
    }

    override suspend fun installedApps(): List<AppInfo> = apps.get()

    private suspend fun loadApps(): List<AppInfo> {
        val start = System.nanoTime()
        val pm = service().packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return withContext(Dispatchers.Default) {
            pm.queryIntentActivities(intent, 0)
                .distinctBy { it.activityInfo.packageName }
                .map { AppInfo(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
                .also { AppLog.d(TAG) { "read the names of ${it.size} apps in ${msSince(start)} ms" } }
        }
    }

    /** A plain screen read: returns right away once the screen has been quiet, capped by [timeoutMs]. */
    override suspend fun waitForIdle(timeoutMs: Long) {
        val s = service()
        val waiter = s.idleWaiter
        val scaled = READ_IDLE.scaled(SettleSpeed.scale)
        val now = SystemClock.uptimeMillis()
        val rev = screenRevision()
        val cached = latestRead
        // Fast path: if we already hold a non-busy, non-truncated read at the current revision and the UI is quiet,
        // avoid discarding latestRead or paying a redundant Binder tree walk.
        val quietAlready = waiter.lastEventAt == Long.MIN_VALUE || now - waiter.lastEventAt >= scaled.quietMs
        if (quietAlready && cached != null && !cached.snap.truncated && !cached.busy &&
            cached.eventRev == rev && cached.anyEventRev == waiter.anyEventRevision &&
            cached.startedAt >= lastActionDoneAt && cached.snap.packageName != null && cached.snap.roots.isNotEmpty()
        ) {
            return
        }
        val cap = minOf(scaled.capMs, timeoutMs)
        val policy = scaled.copy(capMs = cap, busyCapMs = minOf(timeoutMs, scaled.busyCapMs))
        minStart = now
        settledSample = null
        // If no UI event occurred recently, let settle verify non-busy with a single sample without sleeping quietMs.
        val since = waiter.lastEventAt.takeIf { it != Long.MIN_VALUE } ?: Long.MIN_VALUE
        val start = System.nanoTime()
        val how = waiter.settle(policy, waitForChange = false, since = since, sample = ::sample)
        AppLog.v(TAG) { "waited ${msSince(start)} ms for the screen to settle: ${how.name.lowercase()}" }
    }

    override suspend fun settleAfterAction(baseline: String?, kind: SettleKind): String {
        val (policy, _) = policies(kind, quick = false)
        val start = System.nanoTime()
        return (settle(policy.scaled(SettleSpeed.scale), baseline) + awaitAppWindow())
            .also { how -> AppLog.v(TAG) { "the screen settled after the $kind in ${msSince(start)} ms: $how" } }
    }

    override suspend fun settleQuick(baseline: String?, kind: SettleKind): QuickSettle {
        val start = SystemClock.uptimeMillis()
        val (quick, full) = policies(kind, quick = true)
        val scale = SettleSpeed.scale
        val how = settle(quick.scaled(scale), baseline) + awaitAppWindow()
        val elapsed = SystemClock.uptimeMillis() - start
        // Keep watching while the LLM thinks so a screen that finishes loading 1-4s later restarts immediately.
        val remaining = (full.scaled(scale).busyCapMs - elapsed).coerceAtLeast(MIN_WATCH_WINDOW_MS)
        AppLog.v(TAG) { "quick look after the $kind in $elapsed ms: $how; watching for later changes for $remaining ms" }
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
        minStart = SystemClock.uptimeMillis()
        settledSample = null
        // The samples hash structure, not text: find the baseline's structural hash among the screens shown.
        val base = baseline?.let { shownStability(it.hashCode()) }
        val how = waiter.settle(policy, waitForChange = true, baseline = base, since = lastActionAt, sample = ::sample)
        return how.name.lowercase()
    }

    /**
     * Waits (up to [APP_WINDOW_WAIT_MS]) while no app window is up: one activity handing over to the next, or an
     * app still starting after the settle gave up on events. Reading then would show only the status bar. Returns
     * "" when there was an app window right away, else "+window" with the wait, for the step timings. A window
     * with nothing in it yet (a new page not laid out) counts as none. The read is the one the settle left
     * running, if any, and snapshot reuses it when no events arrived since.
     */
    private suspend fun awaitAppWindow(): String {
        val kept = settledSample
        val s = service()
        val switchAt = s.idleWaiter.lastWindowSwitchAt
        if (kept != null && kept.startedAt >= switchAt && !kept.snap.truncated && hasWindow(kept.snap)) return ""
        val start = SystemClock.uptimeMillis()
        var floor = maxOf(minStart, switchAt)
        var polls = 0
        while (true) {
            val revBefore = s.idleWaiter.revision
            val snap = read(s, notBefore = floor, whole = true).snap
            val waited = SystemClock.uptimeMillis() - start
            if (hasWindow(snap)) return if (polls == 0) "" else "+window${waited}ms"
            if (waited >= APP_WINDOW_WAIT_MS) return "+nowindow"
            // A window that stays empty may be a game or camera view: wait for it only briefly.
            if (snap.packageName != null && waited >= BLANK_WAIT_MS) return "+blank"
            polls++
            val remaining = (if (snap.packageName != null) BLANK_WAIT_MS else APP_WINDOW_WAIT_MS) - waited
            s.idleWaiter.awaitRevisionChange(revBefore, minOf(APP_WINDOW_WAKE_MS, remaining.coerceAtLeast(1L)))
            // The next check must read the screen anew.
            floor = SystemClock.uptimeMillis()
            minStart = floor
        }
    }

    private fun hasWindow(snap: ScreenSnapshot) = snap.ownAppInFront || (snap.packageName != null && !ScreenBusy.isBlank(snap))

    /**
     * The hash of the screen text the model would see now, for the speculation watch (see ScreenWatch): while
     * no accessibility event has arrived since the screen was shown, returns immediately without Binder IPC;
     * otherwise while the screen is structurally the one last handed out (only animations, coordinates or clock
     * digits moved), returns that read's text hash. Null when the read could not finish in time.
     */
    override suspend fun screenHash(): Int? {
        val s = service()
        val rev = screenRevision()
        val last = synchronized(shown) { shown.firstOrNull() }
        if (last != null && !last.snap.truncated && last.eventRev == rev) return last.textHash
        val live = read(s, SystemClock.uptimeMillis() + SCREEN_HASH_BUDGET_MS)
        if (live.snap.truncated) {
            AppLog.d(TAG) { "the screen could not be read in time, so it is not watched any more while the model thinks" }
            return null
        }
        return if (last != null && last.stability == live.stability) last.textHash else live.textHash
    }

    /** A settle sample, read by [deadline]: the structural hash of the app windows and whether it is loading. */
    private suspend fun sample(deadline: Long): ScreenSample {
        val s = service()
        val r = read(s, deadline, notBefore = minStart)
        val snap = r.snap
        return ScreenSample(if (snap.truncated) 0 else r.stability, r.busy, snap.truncated)
    }

    private companion object {
        const val TAG = "phone"

        /** How far up from the named element a clickable parent is looked for (a label inside a list row). */
        const val CLICK_PARENT_DEPTH = 3
        const val TAP_MS = 20L
        const val SCROLL_SWIPE_MS = 220L
        /** Smooth drag duration for vertical scrolling (180 ms gives ~22 touch frames at 120 Hz, ~11 at 60 Hz). */
        const val SCROLL_MOVE_MS = 180L
        /** Stationary hold at drag end (> Android's 100 ms VelocityTracker horizon) to guarantee zero fling velocity. */
        const val SCROLL_SETTLE_HOLD_MS = 120L
        const val MIN_SCROLL_SPAN_PX = 8
        const val FOCUS_POLL_MS = 25L
        const val FOCUS_WAIT_MS = 200L
        const val IME_WAIT_MS = 150L
        const val PASTE_SETTLE_MS = 80L
        const val CLIPBOARD_RESTORE_MS = 150L
        const val CLIP_LABEL = "deep-dive"
        const val APP_WINDOW_WAIT_MS = 2000L
        const val APP_WINDOW_WAKE_MS = 120L
        const val ANIM_REUSE_MS = 120L

        /** How long a window with nothing in it is waited for (a page not laid out yet). */
        const val BLANK_WAIT_MS = 800L
        const val LONG_PRESS_MS = 550L
        const val MAX_EDGE = 1280
        /** Gemini Live tokenizes frames into a fixed tile budget; 960 px cuts pixel/upload cost ~40% with sharp marks. */
        const val LIVE_MAX_EDGE = 960
        const val JPEG_QUALITY = 62
        const val JPEG_INITIAL_BYTES = 96 * 1024
        const val SHOT_MIN_INTERVAL_MS = 340L
        const val SHOT_MIN_INTERVAL_LEGACY_MS = 1010L
        const val APPS_UNWATCHED_MAX_AGE_MS = 60_000L
        const val APPS_WATCHED_MAX_AGE_MS = 6 * 60 * 60_000L
        val EMPTY_BYTES = ByteArray(0)
        const val MIN_GESTURE_MS = 1L
        const val MAX_GESTURE_MS = 10_000L
        const val MAX_DRAG_HOLD_MS = 5_000L
        /** Brief pause at drag end so VelocityTracker sees zero release velocity instead of flinging past the target. */
        const val DRAG_SETTLE_MS = 60L
        val DIRECTIONS = setOf("up", "down", "left", "right")
        val SETTINGS_ACTION = Regex("""^android\.settings\.[A-Z_]+$""")
        val SETTLE = SettlePolicy(
            firstEventMs = 300, quietMs = 80, capMs = 800, stableGapMs = 70, animatedCapMs = 350, busyCapMs = 2500,
        )
        val READ_IDLE = SettlePolicy(
            firstEventMs = 150, quietMs = 45, capMs = 500, stableGapMs = 60, animatedCapMs = 250, busyCapMs = 2500,
        )

        /**
         * Opening an app: a cold start can sit on a quiet splash screen, so a stable screen counts only after
         * [SettlePolicy.sampleFromMs]; before that only quiet ends the wait.
         */
        val APP_SETTLE = SettlePolicy(
            firstEventMs = 700, quietMs = 140, capMs = 1500, stableGapMs = 100, animatedCapMs = 750, sampleFromMs = 450, busyCapMs = 4000,
        )

        /** Opening a link or intent: like an app, but a link that changes nothing gives up sooner. */
        val LINK_SETTLE = SettlePolicy(
            firstEventMs = 450, quietMs = 140, capMs = 1400, stableGapMs = 100, animatedCapMs = 700, sampleFromMs = 350, busyCapMs = 4000,
        )

        /** Minimum time ScreenWatch keeps checking for late screen loads while the LLM is thinking. */
        const val MIN_WATCH_WINDOW_MS = 3500L

        /**
         * Quick settles for speculative steps (see [Speculation]): they end at the first quiet point or a short
         * cap, and the agent loop watches the screen for the rest of the full settle while the model thinks.
         */
        val QUICK_SETTLE = SettlePolicy(
            firstEventMs = 90, quietMs = 45, capMs = 200, stableGapMs = 45, animatedCapMs = 150, busyCapMs = 1500,
        )
        val QUICK_APP_SETTLE = SettlePolicy(
            firstEventMs = 450, quietMs = 100, capMs = 750, stableGapMs = 60, animatedCapMs = 350, sampleFromMs = 200, busyCapMs = 2500,
        )
        val QUICK_LINK_SETTLE = SettlePolicy(
            firstEventMs = 300, quietMs = 90, capMs = 650, stableGapMs = 60, animatedCapMs = 350, sampleFromMs = 150, busyCapMs = 2000,
        )

        /** The longest a model read may take; it is cut short (marked truncated) after that. */
        const val READ_BUDGET_MS = 4000L

        /** The speculation watch's reads give up sooner: an unfinished one just stops the watch. */
        const val SCREEN_HASH_BUDGET_MS = 400L

        /** The screens handed out recently, to find a settle baseline's structural hash. */
        const val SHOWN_KEPT = 4

        const val GESTURE_SLACK_MS = 2000L
        const val SCREENSHOT_TIMEOUT_MS = 3000L
        val SHOT_EXECUTOR: java.util.concurrent.Executor = Dispatchers.Default.asExecutor()
        val GESTURE_HANDLER: Handler by lazy {
            Handler(HandlerThread("vd-gesture", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }.looper)
        }
    }
}

internal fun isPasswordInputType(inputType: Int): Boolean {
    val cls = inputType and InputType.TYPE_MASK_CLASS
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    return when (cls) {
        InputType.TYPE_CLASS_TEXT ->
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        InputType.TYPE_CLASS_NUMBER ->
            variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}
