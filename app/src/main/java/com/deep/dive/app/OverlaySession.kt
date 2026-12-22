package com.deep.dive.app

import com.deep.dive.log.Log
import com.deep.dive.agent.AgentEvent
import com.deep.dive.agent.AppInfo
import com.deep.dive.agent.ActiveDisplayProbe
import com.deep.dive.agent.CaptureFailureDetail
import com.deep.dive.agent.DisplayInfo
import com.deep.dive.agent.DeviceController
import com.deep.dive.agent.GlobalAction
import com.deep.dive.agent.QuickSettle
import com.deep.dive.agent.ScreenEventWaiter
import com.deep.dive.agent.ScreenImage
import com.deep.dive.agent.ScreenMark
import com.deep.dive.agent.ServiceUnavailableException
import com.deep.dive.agent.SettleKind
import com.deep.dive.agent.TwoFingerGesture
import com.deep.dive.agent.UserGate
import com.deep.dive.agent.VisualOnlyCapture
import com.deep.dive.overlay.AgentPhase
import com.deep.dive.overlay.AgentUiState
import com.deep.dive.overlay.OverlayManager
import com.deep.dive.overlay.OverlayUserGate
import com.deep.dive.risk.RiskCategory
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.UiNode
import com.deep.dive.service.PhoneUseAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * The overlay side of one run. Nothing is shown and no touches are blocked until [engage]; once engaged,
 * [release] always gives touches back and hides the overlay, whatever happened.
 */
internal class OverlaySession(private val onStop: () -> Unit, private val onSteer: (String) -> Boolean) {
    @Volatile
    private var overlay: OverlayManager? = null

    @Volatile
    private var standbyOverlay: OverlayManager? = null

    @Volatile
    private var overlayGate: OverlayUserGate? = null

    @Volatile
    private var sessionToken: Long = 0L

    val active: Boolean get() = overlay != null

    /** Routes cards here while engaged; [RoutingUserGate] only calls it then. */
    val gate: UserGate = object : UserGate {
        private fun target() = overlayGate ?: throw ServiceUnavailableException()
        override suspend fun confirm(category: RiskCategory, summary: String) = target().confirm(category, summary)
        override suspend fun ask(question: String, options: List<String>) = target().ask(question, options)
        override suspend fun handToUser(reason: String) = target().handToUser(reason)
    }

    /** Atomically snapshots the active gate so callers avoid TOCTOU races during overlay teardown. */
    fun activeGateOrNull(): UserGate? = overlayGate

    /**
     * Shows the overlay and blocks touches. Returns false when the accessibility service is not available.
     * Runs on the main thread, so both are applied (not just posted) by the time it returns. Never throws.
     *
     * A window the system refuses (BadTokenException: "token null is not valid") means the service instance we
     * hold has lost its connection. Seen after the service was switched off and on within a second: the system
     * drops the old connection on the same instance after the new one came up, which clears its connection id
     * and window token without any callback. Each attempt waits for a live connected instance (a new one may
     * still connect) and builds a fresh overlay on it. If the connection stays dead, the service is reported
     * as off, so the app asks the user to switch it on again; nothing in the app can rebind it (switching our
     * own component off and on makes Android drop the service from the enabled list).
     */
    suspend fun engage(conversationId: Long, firstLine: String): Boolean = withContext(Dispatchers.Main.immediate) {
        if (overlay != null) return@withContext true
        for (attempt in 0 until ENGAGE_TRIES) {
            val service = awaitLiveService(if (attempt == 0) 0 else ENGAGE_WAIT_MS)
            if (service == null) {
                Log.w("PhoneUse", "accessibility connection lost (attempt ${attempt + 1})")
                continue
            }
            // A retry builds the overlay anew on the instance connected now.
            val manager = service.overlay?.takeUnless { it.isClosed || attempt > 0 } ?: service.rebuildOverlay()
            if (tryShow(manager, conversationId, firstLine, attempt)) return@withContext true
            delay(ENGAGE_RETRY_MS)
        }
        PhoneUseAccessibilityService.instance?.let { if (!it.isConnectionLive()) it.reportConnectionLost() }
        false
    }

    private fun tryShow(manager: OverlayManager, conversationId: Long, firstLine: String, attempt: Int): Boolean {
        val token = manager.claimSession()
        sessionToken = token
        overlay = manager // recorded first so release() undoes even a half-finished engage
        standbyOverlay = null
        overlayGate = OverlayUserGate(manager)
        manager.onStop = onStop
        manager.onSteer = onSteer
        manager.state.value = AgentUiState(AgentPhase.THINKING, listOf(firstLine), null)
        manager.setBlocking(true, token)
        return try {
            manager.show(conversationId)
            true
        } catch (e: RuntimeException) {
            Log.w("PhoneUse", "overlay refused (attempt ${attempt + 1})", e)
            releaseNow()
            false
        }
    }

    /** The connected service instance whose connection is live, waiting up to [waitMs] for one. */
    private suspend fun awaitLiveService(waitMs: Long): PhoneUseAccessibilityService? {
        val until = android.os.SystemClock.uptimeMillis() + waitMs
        while (true) {
            val s = PhoneUseAccessibilityService.instance
            if (s != null && s.isConnectionLive()) return s
            if (android.os.SystemClock.uptimeMillis() >= until) return null
            delay(ENGAGE_POLL_MS)
        }
    }

    fun update(event: AgentEvent) {
        overlay?.state?.update { reduce(it, event) }
    }

    fun addLine(line: String) {
        overlay?.state?.update { withLine(it, line) }
    }

    /**
     * Releases touches right away, leaves the last line up for [lingerMs], then hides the overlay.
     * Returns the last line shown, or null when the overlay was never engaged. Never throws.
     */
    suspend fun release(lingerMs: Long): String? {
        val manager = overlay ?: return null
        val last = manager.state.value.lines.lastOrNull()
        releaseTouches()
        if (lingerMs > 0) delay(lingerMs)
        releaseNow()
        return last
    }

    /** Gives touches back without hiding the overlay; never throws. */
    fun releaseTouches() {
        val manager = overlay ?: return
        val token = sessionToken
        guarded("setBlocking") { manager.setBlocking(false, token) }
    }

    /** Releases touches and puts the overlay in low-latency standby during a Live call; never throws. */
    fun standby() {
        val manager = overlay ?: return
        val token = sessionToken
        overlay = null
        overlayGate = null
        standbyOverlay = manager
        guarded("setBlocking") { manager.setBlocking(false, token) }
        guarded("standby") { manager.standby(token) }
    }

    /** Releases without lingering; safe from any thread and safe to call twice. */
    fun releaseNow() {
        val manager = overlay ?: standbyOverlay ?: return
        val token = sessionToken
        overlay = null
        standbyOverlay = null
        overlayGate = null
        guarded("setBlocking") { manager.setBlocking(false, token) }
        guarded("hide") { manager.hide(token) }
    }

    private companion object {
        const val ENGAGE_TRIES = 3
        const val ENGAGE_RETRY_MS = 300L

        /** How long a retry waits for a live connection (a toggled service reconnects within about 2 s). */
        const val ENGAGE_WAIT_MS = 2000L
        const val ENGAGE_POLL_MS = 100L
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e("PhoneUse", "cleanup step failed: $what", e)
        }
    }

}

/**
 * Forwards to the live accessibility service's controller, which may connect after the run started.
 */
internal object LiveDeviceController : DeviceController, VisualOnlyCapture, ScreenEventWaiter, CaptureFailureDetail, ActiveDisplayProbe {
    private fun device(): DeviceController =
        PhoneUseAccessibilityService.instance?.controller ?: throw ServiceUnavailableException()

    override fun lastCaptureWasSecureWindow(): Boolean =
        PhoneUseAccessibilityService.instance?.controller?.lastCaptureWasSecureWindow() == true

    override fun captureCooldownRemainingMs(): Long =
        PhoneUseAccessibilityService.instance?.controller?.captureCooldownRemainingMs() ?: 0L

    override suspend fun activeDisplay(): DisplayInfo =
        (PhoneUseAccessibilityService.instance?.controller ?: throw ServiceUnavailableException()).activeDisplay()

    override suspend fun snapshot(): ScreenSnapshot = device().snapshot()
    override suspend fun screenshot(): ByteArray? = device().screenshot()
    override suspend fun canCaptureScreen(): Boolean = device().canCaptureScreen()
    override suspend fun markedScreenshot(marks: List<ScreenMark>): ByteArray? = device().markedScreenshot(marks)
    override fun screenRevision() = device().screenRevision()
    override suspend fun awaitScreenChange(afterRevision: Long, timeoutMs: Long): Boolean {
        val d = device()
        if (d is ScreenEventWaiter) return d.awaitScreenChange(afterRevision, timeoutMs)
        delay(minOf(timeoutMs, com.deep.dive.agent.Speculation.POLL_MS).coerceAtLeast(1L))
        return true
    }
    override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int) =
        device().screenImage(marks, width, height)
    override suspend fun screenVisual(width: Int, height: Int): ScreenImage? {
        val d = device()
        return if (d is VisualOnlyCapture) d.screenVisual(width, height) else d.screenImage(null, width, height)
    }
    override fun beginCapture(): DeviceController.PendingCapture? =
        PhoneUseAccessibilityService.instance?.controller?.beginCapture()
    override suspend fun click(node: UiNode, long: Boolean) = device().click(node, long)
    override suspend fun tap(x: Int, y: Int): Boolean = device().tap(x, y)
    override suspend fun longPress(x: Int, y: Int): Boolean = device().longPress(x, y)
    override fun planSwipe(x1: Int, y1: Int, x2: Int, y2: Int) = device().planSwipe(x1, y1, x2, y2)
    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
        device().swipe(x1, y1, x2, y2, durationMs)
    override fun planDrag(x1: Int, y1: Int, x2: Int, y2: Int) = device().planDrag(x1, y1, x2, y2)
    override suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, durationMs: Long): Boolean =
        device().drag(x1, y1, x2, y2, holdMs, durationMs)
    override suspend fun pinch(x: Int, y: Int, zoomIn: Boolean, durationMs: Long): Boolean =
        device().pinch(x, y, zoomIn, durationMs)
    override fun planRotate(x: Int, y: Int, degrees: Int, spreadPx: Int?) = device().planRotate(x, y, degrees, spreadPx)
    override fun planTwoFingerSwipe(x1: Int, y1: Int, x2: Int, y2: Int) = device().planTwoFingerSwipe(x1, y1, x2, y2)
    override suspend fun executeTwoFinger(plan: TwoFingerGesture, durationMs: Long) =
        device().executeTwoFinger(plan, durationMs)
    override suspend fun setText(node: UiNode, text: String): Boolean = device().setText(node, text)
    override suspend fun imeEnter(node: UiNode): Boolean = device().imeEnter(node)
    override suspend fun scroll(node: UiNode?, direction: String): Boolean = device().scroll(node, direction)
    override suspend fun scrollOnly(node: UiNode, direction: String): Boolean = device().scrollOnly(node, direction)
    override suspend fun globalAction(action: GlobalAction): Boolean = device().globalAction(action)
    override suspend fun launchApp(packageName: String, fresh: Boolean): Boolean = device().launchApp(packageName, fresh)
    override suspend fun openUri(uri: String): Boolean = device().openUri(uri)
    override suspend fun installedApps(): List<AppInfo> = device().installedApps()
    override suspend fun waitForIdle(timeoutMs: Long) = device().waitForIdle(timeoutMs)
    override suspend fun settleAfterAction(baseline: String?, kind: SettleKind): String =
        device().settleAfterAction(baseline, kind)
    override suspend fun settleQuick(baseline: String?, kind: SettleKind): QuickSettle =
        device().settleQuick(baseline, kind)

    override suspend fun screenHash(): Int? = device().screenHash()
}
