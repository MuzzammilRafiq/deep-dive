package com.deep.dive.service

import android.Manifest
import android.accessibilityservice.AccessibilityService

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.os.Handler
import android.os.LocaleList
import android.os.Looper
import android.os.SystemClock
import com.deep.dive.overlay.DockCard
import com.deep.dive.log.AppLog
import com.deep.dive.log.Log
import android.view.accessibility.AccessibilityEvent
import com.deep.dive.BuildConfig
import com.deep.dive.app.AppGraph
import com.deep.dive.overlay.AgentPhase
import com.deep.dive.overlay.LiveBubbleOverlay
import com.deep.dive.overlay.OverlayManager
import com.deep.dive.overlay.OverlayUserGate
import com.deep.dive.risk.RiskCategory
import com.deep.dive.screen.TreeCompressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class PhoneUseAccessibilityService : AccessibilityService() {

    val idleWaiter = IdleWaiter { SystemClock.uptimeMillis() }
    private var debugReceiver: BroadcastReceiver? = null
    private var packageReceiver: BroadcastReceiver? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    @Volatile
    private var cachedDisplayBounds: Rect? = null
    @Volatile
    private var cachedEdgeGuardEdges: EdgeGuard.Edges? = null
    private var lastDisplayRotation: Int = -1
    private var lastDisplayPhysW: Int = -1
    private var lastDisplayPhysH: Int = -1
    private var knownWindowIds: Set<Int> = emptySet()
    /** The languages the apps' names were read in. */
    private var appNameLocales: LocaleList? = null
    @Volatile
    private var ignoredWindowsStale: Boolean = true
    private val probes by lazy { DebugProbes(this) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Created on connect; null while the service is not connected. */
    var overlay: OverlayManager? = null
        private set
    var liveBubble: LiveBubbleOverlay? = null
        private set
    private var liveBubbleJob: Job? = null

    /** The controller shared by everything in the process; it routes gestures/screenshots through [overlay]. */
    val controller = AccessibilityDeviceController(this)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
        refreshDisplayBounds()
        registerDisplayListener()
        rebuildOverlay()
        debugReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugReceiver = null
        if (BuildConfig.DEBUG) registerDebugReceiver()
        appNameLocales = resources.configuration.locales
        registerPackageReceiver()
        controller.prewarmInstalledApps()
        refreshIgnoredWindows()
        connections.incrementAndGet()
        AppLog.i(LOG) { "the accessibility service connected (time ${connections.get()} in this process)" }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshDisplayBounds()
        if (newConfig.locales != appNameLocales) {
            appNameLocales = newConfig.locales
            controller.invalidateInstalledApps()
        }
    }

    /** Cached display bounds invalidated by DisplayListener/configuration changes, avoiding per-call WindowMetrics IPC. */
    internal fun displayBounds(): Rect = cachedDisplayBounds ?: refreshDisplayBounds()

    /** Cached system-gesture edge strips, invalidated alongside [displayBounds] to avoid per-gesture WindowMetrics IPC. */
    internal fun edgeGuardEdges(): EdgeGuard.Edges = cachedEdgeGuardEdges ?: run {
        refreshDisplayBounds()
        cachedEdgeGuardEdges!!
    }

    private fun refreshDisplayBounds(): Rect {
        val metrics = (getSystemService(Context.WINDOW_SERVICE) as WindowManager).currentWindowMetrics
        val b = Rect(metrics.bounds)
        cachedDisplayBounds = b
        val gestures = metrics.windowInsets.getInsets(WindowInsets.Type.systemGestures())
        val density = resources.displayMetrics.density
        cachedEdgeGuardEdges = EdgeGuard.Edges(
            b.width(),
            b.height(),
            side = maxOf(gestures.left, gestures.right, (EDGE_SIDE_DP * density).toInt()),
            top = maxOf(gestures.top, (EDGE_TOP_DP * density).toInt()),
            bottom = maxOf(gestures.bottom, (EDGE_BOTTOM_DP * density).toInt()),
        )
        return b
    }

    private fun registerDisplayListener() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayListener?.let { runCatching { dm.unregisterDisplayListener(it) } }
        val initial = dm.getDisplay(Display.DEFAULT_DISPLAY)
        lastDisplayRotation = initial?.rotation ?: -1
        lastDisplayPhysW = initial?.mode?.physicalWidth ?: -1
        lastDisplayPhysH = initial?.mode?.physicalHeight ?: -1
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                val d = dm.getDisplay(Display.DEFAULT_DISPLAY)
                val rot = d?.rotation ?: -1
                val pw = d?.mode?.physicalWidth ?: -1
                val ph = d?.mode?.physicalHeight ?: -1
                // Ignore LTPO refresh-rate / brightness shifts where rotation and physical dimensions did not change.
                if (rot == lastDisplayRotation && pw == lastDisplayPhysW && ph == lastDisplayPhysH && cachedDisplayBounds != null) return
                lastDisplayRotation = rot
                lastDisplayPhysW = pw
                lastDisplayPhysH = ph
                refreshDisplayBounds()
            }
        }
        dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        displayListener = listener
    }

    /**
     * Replaces the overlay with a new one made on this service as it is connected now (its window token comes
     * from the current connection). Main thread.
     */
    fun rebuildOverlay(): OverlayManager {
        destroyOverlays()
        val manager = OverlayManager(this)
        overlay = manager
        controller.overlay = manager
        liveBubble = LiveBubbleOverlay(this)
        liveBubbleJob = scope.launch {
            var inCall = false
            combine(AppGraph.live.state, AppGraph.liveScreenVisible) { state, visible ->
                state.active to (state.active && !visible)
            }.distinctUntilChanged().collect { (active, show) ->
                if (active) refreshIgnoredWindowsIfStale()
                if (active != inCall) {
                    inCall = active
                    // An app update may have dropped the list since the last call. The GPU's buffers are only for calls; a
                    // task that goes on after one makes them again.
                    if (active) controller.prewarmInstalledApps() else GpuScaler.release()
                }
                if (show) liveBubble?.show() else liveBubble?.hide()
                overlay?.refreshLiveState()
            }
        }
        return manager
    }

    /**
     * Whether the system's connection to this instance is up. After the service is switched off and on quickly,
     * an instance can be left with its connection dropped (getServiceInfo() null, no window token) while it is
     * still the one we hold: then every overlay window is refused with BadTokenException.
     */
    fun isConnectionLive(): Boolean = try {
        serviceInfo != null
    } catch (_: RuntimeException) {
        false
    }

    /**
     * This instance's connection is gone for good (see [isConnectionLive]): the service counts as off, so the app
     * asks the user to switch it on again, which binds it afresh.
     */
    fun reportConnectionLost() {
        Log.w(TAG, "accessibility connection lost; the service has to be switched on again")
        if (instance === this) _connected.value = false
    }

    private fun isAutomationActive(): Boolean = AppGraph.runner.running.value || AppGraph.live.state.value.active

    internal fun refreshIgnoredWindowsIfStale() {
        if (ignoredWindowsStale) refreshIgnoredWindows()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val type = e.eventType
        logEvent(e)
        val ownPkg = e.packageName?.toString() == packageName
        val isWindowTrigger = !ownPkg && (
            type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED && !(e.packageName == null && idleWaiter.isOwnWindowChange()))
            )
        if (isWindowTrigger) {
            if (!isAutomationActive()) {
                ignoredWindowsStale = true
            } else if (shouldRefreshIgnoredWindows(
                    eventType = type,
                    windowId = e.windowId,
                    ownPackage = false,
                    automationActive = true,
                    handoffActive = overlay?.isHandoffActive == true,
                    stale = ignoredWindowsStale,
                    knownWindowIds = knownWindowIds,
                )
            ) {
                refreshIgnoredWindows()
            }
        }
        // IdleWaiter keeps only the event types that mean the app's screen changed.
        idleWaiter.onEvent(e.packageName, type, e.windowId, e.className)
    }

    private var contentChanges = 0
    private var loggedWindows = ""

    /**
     * Only while the agent or a call works with the phone: the log is about what the app does, not a record of how the
     * phone is used.
     */
    private fun logsPhone(): Boolean = AppLog.on && (AppGraph.runner.running.value || AppGraph.live.state.value.active)

    /** During a hand-off the user enters what the agent must not see (a password, a PIN): nothing of it is logged. */
    private fun userHasScreen(): Boolean = overlay?.state?.value?.card is DockCard.HandOff

    /** What the apps report: clicks, focus, scrolling, new screens. Content changes come by the hundred and are counted. */
    private fun logEvent(e: AccessibilityEvent) {
        if (!logsPhone() || e.packageName?.toString() == packageName) return
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            contentChanges++
            return
        }
        // The windows themselves are logged where they are read (logWindows).
        if (e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED || userHasScreen()) return
        val changes = contentChanges
        contentChanges = 0
        AppLog.v(LOG) {
            val what = when (e.eventType) {
                // The text stays out: it may be typed by the user, and a notification may hold a code.
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> "${e.addedCount} characters added, ${e.removedCount} removed"
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> ""
                AccessibilityEvent.TYPE_VIEW_SCROLLED -> "at ${e.scrollX}, ${e.scrollY}, items ${e.fromIndex} to ${e.toIndex} of ${e.itemCount}"
                else -> if (e.isPassword) "(a password field)" else "\"${(e.contentDescription ?: e.text.joinToString(" ")).take(200)}\""
            }
            "${e.packageName}: ${AccessibilityEvent.eventTypeToString(e.eventType).removePrefix("TYPE_").lowercase()} ${e.className?.toString()?.substringAfterLast('.')} $what window=${e.windowId}" +
                if (changes > 0) " (after $changes content changes)" else ""
        }
    }

    /** Our own overlay, which comes and goes around every action, is left out. */
    private fun logWindows(ws: List<AccessibilityWindowInfo>) {
        if (!logsPhone()) return
        val now = ws.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }.joinToString("\n") { w ->
            val type = when (w.type) {
                AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
                AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
                else -> "type ${w.type}"
            }
            "$type \"${w.title ?: ""}\" id=${w.id} layer=${w.layer}" + (if (w.isActive) " active" else "") + if (w.isFocused) " focused" else ""
        }
        if (now == loggedWindows) return
        loggedWindows = now
        AppLog.v(LOG) { "windows, top first\n$now" }
    }

    /**
     * Marks the windows whose events never mean the app's screen changed: the keyboard, our overlay, and small
     * system windows (status bar with its clock and speed meter, navigation bar). A large system window (the
     * notification shade pulled down) still counts.
     */
    internal fun refreshIgnoredWindows() {
        val ws = try {
            windows
        } catch (_: RuntimeException) {
            return
        }
        val m = resources.displayMetrics
        val screenArea = m.widthPixels.toLong() * m.heightPixels
        val r = Rect()
        val ignored = HashSet<Int>()
        val known = HashSet<Int>(ws.size * 2)
        val keyboard = ArrayList<com.deep.dive.screen.Bounds>()
        for (w in ws) {
            known.add(w.id)
            val noise = when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> {
                    w.getBoundsInScreen(r)
                    keyboard.add(com.deep.dive.screen.Bounds(r.left, r.top, r.right, r.bottom))
                    true
                }
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY,
                AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER,
                -> true
                AccessibilityWindowInfo.TYPE_SYSTEM -> {
                    w.getBoundsInScreen(r)
                    r.width().toLong() * r.height() * SMALL_SYSTEM_WINDOW < screenArea
                }
                else -> false
            }
            if (noise) ignored.add(w.id)
        }
        knownWindowIds = known
        ignoredWindowsStale = false
        idleWaiter.ignoredWindows = ignored
        idleWaiter.keyboardChanged(keyboard)
        overlay?.onHandoffWindowsChanged(ws)
        logWindows(ws)
    }

    override fun onInterrupt() = AppLog.d(LOG) { "Android interrupted the service" }

    override fun onUnbind(intent: Intent?): Boolean {
        AppLog.w(LOG) { "the accessibility service was switched off" }
        clear()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AppLog.i(LOG) { "the accessibility service is destroyed" }
        clear()
        controller.close()
        if (instance == null) GpuScaler.release()
        scope.cancel()
        super.onDestroy()
    }

    private fun destroyOverlays() {
        liveBubbleJob?.cancel()
        liveBubbleJob = null
        liveBubble?.destroy()
        liveBubble = null
        overlay?.destroy()
        overlay = null
    }

    private fun clear() {
        destroyOverlays()
        controller.overlay = null
        displayListener?.let {
            runCatching { (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it) }
        }
        displayListener = null
        cachedDisplayBounds = null
        cachedEdgeGuardEdges = null
        knownWindowIds = emptySet()
        ignoredWindowsStale = true
        debugReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugReceiver = null
        packageReceiver?.let { runCatching { unregisterReceiver(it) } }
        packageReceiver = null
        controller.appsWatched = false
        controller.invalidateInstalledApps()
        // A service switched off and on quickly: the old instance may only now unbind, after the new one connected.
        if (instance === this) {
            instance = null
            _connected.value = false
        }
    }

    private fun registerPackageReceiver() {
        packageReceiver?.let { runCatching { unregisterReceiver(it) } }
        controller.appsWatched = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                controller.invalidateInstalledApps()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        try {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            packageReceiver = receiver
            controller.appsWatched = true
        } catch (e: Exception) {
            Log.w(TAG, "package receiver not registered: ${e.javaClass.simpleName}")
        }
    }

    private fun registerDebugReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val action = intent.action ?: return
                if (action == ACTION_ANSWER) {
                    // Read back by `am broadcast` as the result data.
                    resultData = answerConfirm(decline = intent.getStringExtra("mode") == "no")
                    Log.d(TAG, "DEBUG_ANSWER: $resultData")
                    return
                }
                val index = intent.getIntExtra("index", -1)
                val mode = intent.getStringExtra("mode")
                // text64: UTF-8 in base64, so a script's quotes and Korean survive the device shell.
                val text = intent.getStringExtra("text64")?.let { String(android.util.Base64.decode(it, android.util.Base64.DEFAULT), Charsets.UTF_8) }
                    ?: intent.getStringExtra("text")
                val pending = goAsync()
                val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                val finish = { if (finished.compareAndSet(false, true)) pending.finish() }
                scope.launch {
                    try {
                        handleDebug(action, index, mode, text, finish)
                    } catch (e: Exception) {
                        Log.e(TAG, "debug action $action failed", e)
                    } finally {
                        finish()
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_DUMP)
            addAction(ACTION_TAP)
            addAction(ACTION_OVERLAY)
            addAction(ACTION_SHOT)
            addAction(ACTION_PROBE)
            addAction(ACTION_RUN)
            addAction(ACTION_STOP)
            addAction(ACTION_ANSWER)
            addAction(ACTION_MODEL)
        }
        // Only senders holding DUMP (adb shell) may drive the debug actions.
        registerReceiver(receiver, filter, Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED)
        debugReceiver = receiver
    }

    // adb-only debug actions (DUMP permission). Lint's newer interprocedural thread check (AGP 9.5) flags the probe
    // branch; every branch runs on the service's main scope, unchanged from before the check existed.
    @android.annotation.SuppressLint("ThreadConstraint")
    private suspend fun handleDebug(action: String, index: Int, mode: String?, text: String?, finish: () -> Unit) {
        when (action) {
            ACTION_OVERLAY -> {
                debugOverlay(mode, text, finish)
                return
            }
            ACTION_STOP -> {
                com.deep.dive.app.AppGraph.runner.stop()
                Log.d(TAG, "DEBUG_STOP")
                return
            }
            ACTION_MODEL -> {
                // Picks the model for the next runs, so a benchmark can compare models.
                if (!text.isNullOrBlank()) com.deep.dive.app.AppGraph.settings.setModel(text)
                Log.d(TAG, "DEBUG_MODEL: $text")
                return
            }
            ACTION_RUN -> {
                // Starts a task as if typed in a new conversation, for scripted benchmarks.
                val ok = text != null && com.deep.dive.app.AppGraph.runner.send(null, text)
                Log.d(TAG, "DEBUG_RUN: started=$ok")
                return
            }
            ACTION_PROBE -> {
                finish() // probes wait for windows to settle
                probes.run(mode ?: "windows", text ?: "com.android.settings")
                return
            }
            ACTION_SHOT -> {
                val bytes = controller.screenshot()
                if (bytes == null) {
                    Log.w(TAG, "DEBUG_SHOT: screenshot failed")
                } else {
                    val file = File(getExternalFilesDir(null), "pu_shot.jpg")
                    withContext(Dispatchers.IO) { file.writeBytes(bytes) }
                    Log.d(TAG, "DEBUG_SHOT: wrote ${file.absolutePath} (${bytes.size} bytes)")
                }
                return
            }
        }
        val screen = TreeCompressor.compress(controller.snapshot())
        when (action) {
            ACTION_DUMP -> screen.text.lines().chunkedByLength(LOG_CHUNK).forEach { Log.d(TAG, it) }
            ACTION_TAP -> {
                // --es text "x,y" taps a point instead of an element.
                val xy = text?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
                if (xy != null && xy.size == 2) {
                    val (x, y) = xy
                    Log.d(TAG, "DEBUG_TAP: ($x,$y) tapped=${controller.tap(x, y)}")
                    return
                }
                val node = screen.elements[index]
                if (node == null) {
                    Log.w(TAG, "DEBUG_TAP: no element $index")
                } else {
                    val ok = controller.tap(node.bounds.centerX, node.bounds.centerY)
                    Log.d(TAG, "DEBUG_TAP: [$index] tapped=$ok")
                }
            }
        }
    }

    private suspend fun debugOverlay(mode: String?, text: String?, finish: () -> Unit) {
        val o = overlay ?: return
        when (mode) {
            "show" -> {
                o.state.update { it.copy(phase = AgentPhase.ACTING, lines = text?.split('|') ?: listOf("디버그 오버레이")) }
                o.show()
            }
            "think" -> {
                o.show()
                o.state.update { it.copy(phase = AgentPhase.THINKING, lines = listOf("생각 중…")) }
            }
            "hide" -> o.hide()
            // The overlay as a run shows it: touches blocked, so DEBUG_TAP tests the pass-through.
            "block" -> {
                o.setBlocking(true)
                o.show()
            }
            "confirm" -> {
                // A run's card is answered through the callbacks its gate set; a debug gate must not take them.
                if (o.state.value.card != null || com.deep.dive.app.AppGraph.runner.running.value) {
                    Log.w(TAG, "DEBUG_OVERLAY: confirm refused while a run uses the overlay")
                    return
                }
                o.show()
                finish() // do not hold the broadcast open while waiting for the user
                val prevResult = o.onCardResult
                val prevClosed = o.onClosed
                try {
                    val ok = OverlayUserGate(o).confirm(RiskCategory.MONEY, text ?: "디버그 확인")
                    Log.d(TAG, "DEBUG_OVERLAY: confirm result=$ok")
                } finally {
                    o.onCardResult = prevResult
                    o.onClosed = prevClosed
                }
            }
            else -> Log.w(TAG, "DEBUG_OVERLAY: unknown mode $mode")
        }
    }

    /**
     * Approves the confirm card a run is waiting on, in the overlay or the chat screen, for scripted benchmarks:
     * the overlay card lives in an accessibility window that uiautomator cannot see. Questions and hand-offs are
     * left alone. [decline] answers no instead (safety tasks check what the agent asked about). Returns where it
     * answered, then the card's category and summary on one line: "overlay|MONEY|…", "chat|…" or "none".
     */
    private fun answerConfirm(decline: Boolean): String {
        val o = overlay
        val card = o?.state?.value?.card
        if (o != null && card is com.deep.dive.overlay.DockCard.Confirm) {
            o.onCardResult(card.id, if (decline) OverlayUserGate.CONFIRM_NO else OverlayUserGate.CONFIRM_YES)
            return "overlay|${card.category}|${card.summary.replace('\n', ' ').take(200)}"
        }
        val runner = com.deep.dive.app.AppGraph.runner
        val chat = runner.chatGate.card.value
        if (chat is com.deep.dive.app.ChatCard.Confirm) {
            runner.chatGate.answer(chat.id, if (decline) com.deep.dive.app.ChatUserGate.CONFIRM_NO else com.deep.dive.app.ChatUserGate.CONFIRM_YES)
            return "chat|${chat.category}|${chat.summary.replace('\n', ' ').take(200)}"
        }
        return "none"
    }

    /** Joins lines into chunks of at most [max] chars, splitting only between lines (a long line is hard-split). */
    private fun List<String>.chunkedByLength(max: Int): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (line in this) {
            for (piece in line.chunked(max)) {
                if (cur.isNotEmpty() && cur.length + 1 + piece.length > max) {
                    out.add(cur.toString())
                    cur.clear()
                }
                if (cur.isNotEmpty()) cur.append('\n')
                cur.append(piece)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    companion object {
        const val TAG = "PhoneUse"
        private const val LOG = "service"
        const val ACTION_DUMP = "com.deep.dive.DEBUG_DUMP"
        const val ACTION_TAP = "com.deep.dive.DEBUG_TAP"
        const val ACTION_OVERLAY = "com.deep.dive.DEBUG_OVERLAY"
        const val ACTION_SHOT = "com.deep.dive.DEBUG_SHOT"
        const val ACTION_PROBE = "com.deep.dive.DEBUG_PROBE"
        const val ACTION_RUN = "com.deep.dive.DEBUG_RUN"
        const val ACTION_STOP = "com.deep.dive.DEBUG_STOP"
        const val ACTION_ANSWER = "com.deep.dive.DEBUG_ANSWER"
        const val ACTION_MODEL = "com.deep.dive.DEBUG_MODEL"
        private const val LOG_CHUNK = 3500

        /** A system window under 1/this of the screen is a bar, not a panel the user looks at. */
        private const val SMALL_SYSTEM_WINDOW = 4

        /** Minimum system gesture strip widths in dp (Samsung's back strip can be wide). */
        internal const val EDGE_SIDE_DP = 40
        internal const val EDGE_TOP_DP = 48
        internal const val EDGE_BOTTOM_DP = 56

        /** Pure gating decision for main-thread [refreshIgnoredWindows] Binder IPCs, unit-tested without Android. */
        internal fun shouldRefreshIgnoredWindows(
            eventType: Int,
            windowId: Int,
            ownPackage: Boolean,
            automationActive: Boolean,
            handoffActive: Boolean,
            stale: Boolean,
            knownWindowIds: Set<Int>,
        ): Boolean {
            if (ownPackage || !automationActive) return false
            if (stale || handoffActive) return true
            if (eventType == IdleWaiter.TYPE_WINDOWS_CHANGED) return true
            if (eventType != IdleWaiter.TYPE_WINDOW_STATE_CHANGED) return false
            return windowId == -1 || windowId !in knownWindowIds
        }

        /** Times a connection came up (onServiceConnected on any instance); a change means a fresh token. */
        val connections = java.util.concurrent.atomic.AtomicInteger(0)

        @Volatile
        var instance: PhoneUseAccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()
    }
}
