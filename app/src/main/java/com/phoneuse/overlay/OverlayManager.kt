package com.phoneuse.overlay

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import com.phoneuse.log.AppLog
import com.phoneuse.log.Log
import com.phoneuse.log.TapLogged
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.phoneuse.app.AppGraph
import com.phoneuse.app.ThemeMode
import com.phoneuse.assist.AssistVoiceActivity
import com.phoneuse.assist.VoiceBridge
import com.phoneuse.screen.Bounds
import com.phoneuse.service.OverlayHooks
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.chat.PanelDraft
import com.phoneuse.ui.theme.PhoneUseTheme
import com.phoneuse.ui.theme.isDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Three accessibility-overlay windows, bottom to top: touch blocker, border glow, steering dock.
 * All window mutations happen on the main thread.
 */
class OverlayManager(private val service: PhoneUseAccessibilityService) : OverlayHooks, CardSink {

    override val state = MutableStateFlow(AgentUiState())

    /** Bumped to ask the dock to drop text-field focus; the dock clears focus on every change. */
    private val focusClears = MutableStateFlow(0)

    var onStop: () -> Unit = {}
    var onSteer: (String) -> Boolean = { false }
    override var onCardResult: (id: Long, result: String) -> Boolean = { _, _ -> false }
    override var onClosed: () -> Unit = {}

    @Volatile
    override var isClosed = false
        private set

    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val displayManager = service.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val main = Handler(Looper.getMainLooper())
    private val owner = OverlayLifecycleOwner()

    private var blocker: View? = null
    private var border: ComposeView? = null
    private var dock: ComposeView? = null
    private var blockerParams: WindowManager.LayoutParams? = null
    private var borderParams: WindowManager.LayoutParams? = null
    private var dockParams: WindowManager.LayoutParams? = null
    private var dockFitInsets = 0

    @Volatile
    private var shown = false

    @Volatile
    private var standby = false
    val inStandby: Boolean get() = standby
    private var blocking = true
    private var inputFocusable = false
    private var handoffId: Long? = null
    private var handoffAtBottom = false
    private var movedFrom: Bounds? = null
    private var handoffWindows = HandoffWindows()
    private var handoffSize by mutableStateOf<IntSize?>(null)

    /** The dock folded to one line (#18); kept across runs until the app process ends. */
    private var dockCollapsed by mutableStateOf(false)
    private var dockAtTop by mutableStateOf(false)
    private val dockGravity get() = if (dockAtTop) Gravity.TOP else Gravity.BOTTOM
    private var passDepth = 0
    private var dockHideDepth = 0
    private var captureDepth = 0
    private var passCommitted = false
    private var captureCommitted = false

    /** While the voice sheet is up for the dock's 🎤: the dock hides and touches pass to it. */
    private var voiceRequest: Int? = null
    private val listening: Boolean get() = voiceRequest != null
    private var closing = false

    /** The conversation [show] was called for. */
    private var shownFor: Long? = null
    private var panelDraft: PanelDraft? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (shown) relayout()
        }
    }

    /**
     * Adds the overlay's windows. Throws when the system refuses them (BadTokenException while the service is
     * between connections); then nothing stays added and a later show() tries again.
     */
    fun show(conversationId: Long? = null) = onMain {
        if (isClosed) return@onMain
        if (shown && standby) {
            if (blocker?.isAttachedToWindow == true && border?.isAttachedToWindow == true) {
                standby = false
                closing = false
                shownFor = conversationId
                owner.resume()
                if (!AppGraph.live.state.value.active && dock == null) {
                    try {
                        addDock(conversationId)
                    } catch (e: RuntimeException) {
                        hide()
                        throw e
                    }
                }
                AppLog.d(LOG) { "waking the overlay from standby for conversation $conversationId" }
                applyState()
                return@onMain
            }
            hide()
        }
        if (shown) return@onMain
        shown = true
        standby = false
        closing = false
        shownFor = conversationId
        owner.resume()
        AppLog.d(LOG) { "showing the overlay for conversation $conversationId" }
        try {
            addWindows(conversationId)
        } catch (e: RuntimeException) {
            hide()
            throw e
        }
    }

    /**
     * Keeps the touch-blocker and border windows attached in an invisible, pass-through state during a Live call
     * so the next voice command wakes in ~1 ms instead of tearing down and re-inflating Compose windows (~140 ms).
     * Falls back to full [hide] if a dock is attached or Live is no longer active.
     */
    fun standby() = onMain {
        if (!shown) return@onMain
        if (dock != null || !AppGraph.live.state.value.active) {
            hide()
            return@onMain
        }
        if (standby) return@onMain
        AppLog.d(LOG) { "putting the overlay in standby" }
        standby = true
        blocking = false
        touches.value = emptyList()
        applyState()
        owner.pause()
    }

    private fun addWindows(conversationId: Long?) {
        val bp = fullScreenParams(touchable = true)
        @Suppress("ClickableViewAccessibility") // It only swallows touches.
        val blockerView = View(service).apply {
            setOnTouchListener { _, e ->
                if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) AppLog.i("touch") { "the user touched the phone at (${e.rawX.toInt()}, ${e.rawY.toInt()}) while the agent has it: blocked" }
                true
            }
        }
        wm.addView(blockerView, bp)
        blocker = blockerView
        blockerParams = bp

        val gp = fullScreenParams(touchable = false)
        val borderView = composeView {
            val s by state.collectAsState()
            val marks by touches.collectAsState()
            BorderGlow(s.phase)
            TouchMarks(marks)
        }
        wm.addView(borderView, gp)
        border = borderView
        borderParams = gp

        // During a Gemini Live session the always-on floating Live bubble replaces the bottom dock modal.
        if (!AppGraph.live.state.value.active) addDock(conversationId)

        // Keep the Live controls above the new full-screen touch blocker.
        service.liveBubble?.bringToFront()
        displayManager.registerDisplayListener(displayListener, main)
        applyState()
    }

    private fun addDock(conversationId: Long?) {
        val dp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            DOCK_BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = dockGravity
            @Suppress("DEPRECATION") // the replacement (setFitInsetsTypes) does not cover IME resizing on API 30
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            title = "PhoneUse dock"
        }
        val draft = PanelDraft(conversationId)
        panelDraft = draft
        val dockView = composeView {
            val s by state.collectAsState()
            val clears by focusClears.collectAsState()
            val handoff = s.card as? DockCard.HandOff
            SideEffect { setHandoff(handoff?.id) }
            DockContent(
                state = s,
                draft = draft.value,
                onDraftChange = { draft.value = it },
                focusClears = clears,
                onStop = {
                    AppLog.i(LOG) { "Stop pressed on the panel" }
                    onStop()
                },
                onSubmit = { card ->
                    shown && !closing && card == state.value.card && draft.submit { text ->
                        submitDockText(card, text, onCardResult, onSteer)
                    }
                },
                onCardResult = { id, result -> onCardResult(id, result) },
                onInputFocus = { setInputFocusable(it) },
                onVoice = { startVoice(draft::appendSpeech) },
                onMoveHandoff = {
                    if (handoff != null && state.value.card == handoff) moveHandoff()
                },
                handoffSize = handoffSize,
                collapsed = dockCollapsed,
                onCollapse = { dockCollapsed = it },
                atTop = dockAtTop,
                onMovePanel = {
                    if (shown && !closing && state.value.card !is DockCard.HandOff && handoffId == null) {
                        dockAtTop = !dockAtTop
                        dp.gravity = dockGravity
                        dock?.let { update(it, dp) }
                        applyState()
                    }
                },
            )
        }
        wm.addView(dockView, dp)
        dock = dockView
        dockParams = dp
        dockFitInsets = dp.fitInsetsTypes
        dockView.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) positionHandoff()
        }
    }

    fun hide() = onMain {
        if (!shown) return@onMain
        AppLog.d(LOG) { "hiding the overlay" }
        shown = false
        standby = false
        displayManager.unregisterDisplayListener(displayListener)
        for (v in listOfNotNull(dock, border, blocker)) runCatching { wm.removeView(v) }
        dock = null
        border = null
        blocker = null
        blockerParams = null
        borderParams = null
        dockParams = null
        inputFocusable = false
        voiceRequest?.let(VoiceBridge::interrupt)
        voiceRequest = null
        panelDraft?.close()
        panelDraft = null
        handoffId = null
        handoffWindows = HandoffWindows()
        handoffSize = null
        owner.pause()
    }

    /** On a normal return to chat let the current phrase finish before taking its microphone away. */
    suspend fun finishInput(runJob: Job) {
        closing = true
        voiceRequest?.let { VoiceBridge.finishForRun(it, runJob) }
    }

    private fun startVoice(append: (String) -> Unit) = onMain {
        if (!shown || closing || listening) return@onMain
        dropInputFocus()
        val id = VoiceBridge.request { text ->
            onMain {
                if (voiceRequest != VoiceBridge.activeSession.value) {
                    voiceRequest = null
                    applyState()
                }
                if (!text.isNullOrBlank()) append(text)
            }
        }
        voiceRequest = id
        applyState()
        try {
            service.startActivity(
                Intent(service, AssistVoiceActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    .putExtra(AssistVoiceActivity.EXTRA_BRIDGE_SESSION, id),
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "voice input could not start", e)
            VoiceBridge.deliver(id, null)
        }
    }

    /** Final teardown: fails any open card request, hides the windows and ends the lifecycle for good. */
    fun destroy() {
        if (!isClosed) {
            isClosed = true
            onClosed()
        }
        onMain {
            hide()
            owner.destroy()
        }
    }


    /** False while the user drives the phone themselves (hand-off). */
    override fun setBlocking(enabled: Boolean) = onMain {
        if (blocking != enabled) AppLog.d(LOG) { if (enabled) "the user's touches are blocked" else "the user's touches go through again" }
        blocking = enabled
        applyState()
    }

    override suspend fun <T> passThrough(starts: List<Pair<Int, Int>>, block: suspend () -> T): T {
        var hidesDock = false
        var entered = false
        try {
            // Not cancellable: the increment and the finally below must stay balanced.
            val waitViews = withContext(NonCancellableMain) {
                dropInputFocus()
                hidesDock = starts.any { (x, y) -> contains(dock, x, y) }
                // The bubble can move, expand, or attach between hit testing and dispatch.
                // Make every gesture pass through it, including the second contact.
                passDepth++
                if (hidesDock) dockHideDepth++
                entered = true
                val changed = applyState()
                if (changed.isNotEmpty()) {
                    passCommitted = false
                    changed
                } else if (!passCommitted) {
                    listOfNotNull(blocker.takeUnless { standby }, dock.takeIf { hidesDock }, service.liveBubble?.view)
                } else {
                    emptyList()
                }
            }
            if (entered && waitViews.isNotEmpty()) {
                awaitBlockerApplied(waitViews)
                withContext(NonCancellableMain) { if (passDepth > 0) passCommitted = true }
            }
            return block()
        } finally {
            if (entered) {
                withContext(NonCancellableMain) {
                    passDepth = (passDepth - 1).coerceAtLeast(0)
                    if (hidesDock) dockHideDepth = (dockHideDepth - 1).coerceAtLeast(0)
                    if (passDepth == 0) passCommitted = false
                    applyState()
                }
            }
        }
    }

    override suspend fun <T> hiddenForCapture(block: suspend () -> T): T {
        var entered = false
        try {
            val waitViews = withContext(NonCancellableMain) {
                captureDepth++
                entered = true
                val changed = applyState()
                // Only wait for visible layers (dock, border, live bubble) that actually changed or haven't committed yet.
                val visibleLayers = listOfNotNull(dock, border.takeUnless { standby }, service.liveBubble?.view)
                val visibleChanged = changed.filter { it in visibleLayers }
                if (visibleChanged.isNotEmpty()) {
                    captureCommitted = false
                    visibleChanged
                } else if (!captureCommitted) {
                    visibleLayers
                } else {
                    emptyList()
                }
            }
            // Live can capture the screen without ever opening the agent dock.
            if (waitViews.isNotEmpty()) {
                awaitFramesCommitted(waitViews)
                delay(frameDelayMs())
                withContext(NonCancellableMain) { if (captureDepth > 0) captureCommitted = true }
            }
            return block()
        } finally {
            if (entered) {
                withContext(NonCancellableMain) {
                    captureDepth = (captureDepth - 1).coerceAtLeast(0)
                    if (captureDepth == 0) captureCommitted = false
                    applyState()
                }
            }
        }
    }

    /**
     * Waits until the changed overlay windows' new flags reached the screen: their next frame is committed
     * (the window was relaid out with them), then enough time for SurfaceFlinger/InputFlinger to latch
     * touchability so our own blocker never swallows the first ACTION_DOWN of a dispatched gesture.
     */
    private suspend fun awaitBlockerApplied(views: List<View>) {
        awaitFramesCommitted(views)
        delay(maxOf(frameDelayMs() * 2, INPUT_LATCH_DELAY_MS))
    }

    /** One display frame in ms (e.g. ~9 ms on a 120 Hz screen, ~17 ms on 60 Hz), for input/compositor latch. */
    private fun frameDelayMs(): Long {
        val hz = runCatching { displayManager.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate }.getOrNull() ?: 60f
        if (hz < 30f || hz > 240f) return DEFAULT_FRAME_DELAY_MS
        return ceil(1000.0 / hz).toLong().coerceIn(MIN_FRAME_DELAY_MS, MAX_FRAME_DELAY_MS)
    }

    /** Waits (at most [APPLIED_TIMEOUT_MS]) until each of [views] committed its next frame. */
    private suspend fun awaitFramesCommitted(views: List<View>) {
        if (views.isEmpty()) return
        // Register together on Main. A slow or detached dock must not skip the bubble's barrier.
        val applied = withTimeoutOrNull(APPLIED_TIMEOUT_MS) {
            withContext(Dispatchers.Main.immediate) {
                for (v in views) launch {
                    if (!v.isAttachedToWindow) return@launch
                    suspendCancellableCoroutine<Unit> { cont ->
                        val done = Runnable { if (cont.isActive) cont.resume(Unit) }
                        if (v.isHardwareAccelerated) v.viewTreeObserver.registerFrameCommitCallback(done)
                        else v.postOnAnimation { v.postOnAnimation(done) }
                        v.invalidate()
                    }
                }
            }
            true
        }
        if (applied != true) {
            AppLog.w(LOG) { "${views.size} overlay windows were not redrawn within $APPLIED_TIMEOUT_MS ms, so the action under them is not safe to do" }
            throw com.phoneuse.service.OverlayTimeoutException()
        }
    }

    /** Touch marks the border layer draws (see [TouchMarks]); each removes itself after [TOUCH_MARK_MS]. */
    val touches = MutableStateFlow<List<TouchMark>>(emptyList())
    private var touchIds = 0L

    override fun showTouch(x: Int, y: Int, x2: Int?, y2: Int?, long: Boolean) {
        onMain {
            if (!shown || standby) return@onMain
            val mark = TouchMark(++touchIds, x, y, x2, y2, long)
            touches.value = touches.value + mark
            main.postDelayed({ touches.value = touches.value - mark }, TOUCH_MARK_MS + if (long) 300 else 0)
        }
    }

    override suspend fun releaseInputFocus() {
        if (!shown) return
        val changed = withContext(NonCancellableMain) { dropInputFocus() }
        if (changed) delay(frameDelayMs())
    }

    /** Main thread. Makes the dock non-focusable again and clears its text-field focus. True if it was focusable. */
    private fun dropInputFocus(): Boolean {
        focusClears.value++
        if (!inputFocusable) return false
        inputFocusable = false
        applyState()
        return true
    }

    private fun contains(d: View?, x: Int, y: Int): Boolean {
        if (d == null || d.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        d.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + d.width, loc[1] + d.height).contains(x, y)
    }

    private fun setInputFocusable(focusable: Boolean) {
        if (focusable && state.value.card is DockCard.HandOff) return
        if (inputFocusable == focusable) return
        inputFocusable = focusable
        applyState()
    }

    private fun setHandoff(id: Long?) {
        if (!shown || handoffId == id) return
        val params = dockParams ?: return
        handoffId = id
        handoffAtBottom = false
        movedFrom = null
        handoffWindows = HandoffWindows()
        handoffSize = null
        params.y = 0
        params.x = 0
        params.width = if (id == null) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT
        params.gravity = if (id == null) dockGravity else Gravity.TOP or Gravity.CENTER_HORIZONTAL
        // Handoff positions use display coordinates. Apply the safe insets once, in positionHandoff.
        params.flags = withFlag(params.flags, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, id != null)
        params.fitInsetsTypes = if (id == null) dockFitInsets else 0
        params.layoutInDisplayCutoutMode = if (id == null) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
        } else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        if (id != null) {
            inputFocusable = false
            service.refreshIgnoredWindows()
            positionHandoff()
        }
        dock?.let { update(it, params) }
        applyState()
    }

    /** Window metadata, without reading nodes from a dialog or keyboard that opens during handoff. */
    internal fun onHandoffWindowsChanged(windows: List<AccessibilityWindowInfo>) {
        if (handoffId == null) return
        val next = HandoffWindows.from(windows.map { HandoffWindow(it.id, it.type, it.layer, it.frame()) })
        if (next == handoffWindows) return
        // A dialog or keyboard can replace the controls the user had moved the bar away from.
        if (next.appIds != handoffWindows.appIds || (next.keyboard == null) != (handoffWindows.keyboard == null)) {
            movedFrom = null
            handoffAtBottom = false
        }
        handoffWindows = next
        positionHandoff()
    }

    private fun AccessibilityWindowInfo.frame(): Bounds {
        val r = Rect()
        getBoundsInScreen(r)
        return Bounds(r.left, r.top, r.right, r.bottom)
    }

    private fun moveHandoff() {
        val v = dock ?: return
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        // Even a control absent from the tree can be reached by vacating the current touch region.
        positionHandoff(moveFrom = Bounds(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height))
    }

    private fun positionHandoff(moveFrom: Bounds? = null) {
        if (handoffId == null) return
        val v = dock ?: return
        val p = dockParams ?: return
        val metrics = wm.currentWindowMetrics
        val display = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val area = Bounds(
            display.left + insets.left, display.top + insets.top,
            display.right - insets.right, display.bottom - insets.bottom,
        )
        val ime = handoffWindows.keyboard
        val density = service.resources.displayMetrics.density
        val minHeight = (HANDOFF_BAR_COLLAPSED_DP * density).roundToInt()
        if (moveFrom != null) movedFrom = moveFrom
        val usable = handoffArea(area, ime, minHeight, movedFrom)
        // Bound the expanded instructions as well. Move needs room to uncover the previous footprint.
        handoffSize = IntSize(
            (usable.right - usable.left).coerceAtLeast(0),
            handoffBarMaxHeight(usable.bottom - usable.top, minHeight),
        )
        if (moveFrom != null) {
            handoffAtBottom = moveFrom.centerY <= usable.centerY
        }
        val controls = service.controller.lastShownControls(handoffWindows, display.width(), display.height())
        val dialog = handoffWindows.dialog?.takeUnless { it.contains(usable) }
        val avoid = controls.targets + listOfNotNull(dialog, movedFrom)
        val containers = controls.containers + listOfNotNull(ime?.takeUnless { it.contains(usable) })
        val y = handoffBarTop(
            usable, v.width, v.height, avoid, handoffAtBottom, containers, clearance = (8 * density).roundToInt(),
        ) - display.top
        val x = usable.centerX - display.centerX()
        if (p.x != x || p.y != y) {
            p.x = x
            p.y = y
            update(v, p)
        }
    }

    /**
     * Re-evaluates dock visibility when Gemini Live starts or ends. A task that started during the call has no dock yet,
     * and with the call's bubble gone nothing else on screen can stop it while touches are blocked.
     */
    fun refreshLiveState() = onMain {
        if (standby && !AppGraph.live.state.value.active) {
            hide()
            return@onMain
        }
        if (shown && !standby && !closing && !isClosed && dock == null && !AppGraph.live.state.value.active) {
            try {
                addDock(shownFor)
            } catch (e: RuntimeException) {
                Log.w(TAG, "the panel could not be added after the call", e)
            }
        }
        applyState()
    }

    /**
     * Recomputes flags and visibility of all windows from the current counters, skipping WindowManager updates
     * for windows whose flags/alpha did not change. Returns the views that actually mutated. Main thread only.
     */
    private fun applyState(): List<View> {
        if (isClosed) return emptyList()
        val changed = ArrayList<View>(4)
        val liveActive = AppGraph.live.state.value.active
        val bubble = service.liveBubble
        if (bubble != null) {
            val hidChanged = bubble.setHiddenForCaptureNow(captureDepth > 0)
            // Screenshots only need alpha = 0f; avoid WindowManager relayout + TYPE_WINDOWS_CHANGED during capture.
            val passChanged = bubble.setPassThrough(passDepth > 0)
            if (hidChanged || passChanged) bubble.view?.let { changed.add(it) }
        }
        if (!shown) return changed
        blocker?.let { v ->
            val p = blockerParams ?: return@let
            val touchable = !standby && blocking && passDepth == 0 && !listening
            val nextFlags = withFlag(p.flags, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, !touchable)
            if (nextFlags != p.flags) {
                p.flags = nextFlags
                update(v, p)
                changed.add(v)
            }
        }
        // Hidden for a capture by alpha, not visibility: the view keeps drawing (an empty frame), so the frame
        // commit that awaitFramesCommitted waits for comes promptly.
        border?.let { v ->
            val nextAlpha = if (captureDepth > 0 || standby) 0f else 1f
            if (v.alpha != nextAlpha) {
                v.alpha = nextAlpha
                changed.add(v)
            }
        }
        dock?.let { v ->
            val p = dockParams ?: return@let
            var nextFlags = withFlag(p.flags, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, !inputFocusable)
            val dockUntouchable = dockHideDepth > 0 || listening || liveActive
            val dockInvisible = captureDepth > 0 || dockUntouchable
            nextFlags = withFlag(nextFlags, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, dockUntouchable)
            val nextAlpha = if (dockInvisible) 0f else 1f
            val flagsChanged = nextFlags != p.flags
            val alphaChanged = v.alpha != nextAlpha
            if (alphaChanged) v.alpha = nextAlpha
            if (flagsChanged) {
                p.flags = nextFlags
                update(v, p)
            }
            if (flagsChanged || alphaChanged) changed.add(v)
        }
        return changed
    }

    private fun update(v: View, p: WindowManager.LayoutParams) {
        // The "windows changed" event this causes is ours, not the app's (see IdleWaiter.ownWindowsChanged).
        service.idleWaiter.ownWindowsChanged()
        try {
            wm.updateViewLayout(v, p)
        } catch (e: RuntimeException) {
            Log.w(TAG, "updateViewLayout failed", e)
        }
    }

    /** Re-applies layout params after a display change (fold/unfold, rotation). */
    private fun relayout() {
        positionHandoff()
        blocker?.let { v -> blockerParams?.let { update(v, it) } }
        border?.let { v -> borderParams?.let { update(v, it) } }
        dock?.let { v -> dockParams?.let { update(v, it) } }
    }

    private fun fullScreenParams(touchable: Boolean): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = if (touchable) "PhoneUse blocker" else "PhoneUse border"
        }

    private fun composeView(content: @androidx.compose.runtime.Composable () -> Unit): ComposeView =
        ComposeView(service).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setContent {
                // Loaded at process start, long before an overlay can come up; SYSTEM only covers a cold read.
                val mode by AppGraph.themeMode.collectAsState()
                PhoneUseTheme(isDark(mode ?: ThemeMode.SYSTEM)) { TapLogged("panel", content) }
            }
        }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun withFlag(flags: Int, flag: Int, on: Boolean): Int = if (on) flags or flag else flags and flag.inv()

    private companion object {
        /** A run never holds the screen on longer than this, even if the overlay is never hidden. */
        const val TAG = "PhoneUse"
        const val LOG = "overlay"
        const val MIN_FRAME_DELAY_MS = 8L
        const val DEFAULT_FRAME_DELAY_MS = 17L
        const val MAX_FRAME_DELAY_MS = 20L
        /** InputFlinger latches FLAG_NOT_TOUCHABLE after SurfaceFlinger commits; 28 ms prevents self-blocked taps/swipes on 120 Hz. */
        const val INPUT_LATCH_DELAY_MS = 28L
        /** The longest a gesture waits for the blocker to stop taking touches (a frame that never comes). */
        const val APPLIED_TIMEOUT_MS = 400L
        /** How long a touch mark stays on screen. */
        const val TOUCH_MARK_MS = 700L
        const val DOCK_BASE_FLAGS = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        val NonCancellableMain = Dispatchers.Main + kotlinx.coroutines.NonCancellable
    }
}
