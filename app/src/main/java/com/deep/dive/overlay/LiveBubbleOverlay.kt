package com.deep.dive.overlay

import com.deep.dive.BuildConfig.APP_NAME
import com.deep.dive.ui.live.CardShape
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import com.deep.dive.log.TapLogged
import com.deep.dive.log.AppLog
import com.deep.dive.log.Log
import android.view.Display
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.deep.dive.app.AppGraph
import com.deep.dive.i18n.tr
import com.deep.dive.live.DelegateApproval
import com.deep.dive.live.LiveStatus
import com.deep.dive.live.LiveTranscriptLine
import com.deep.dive.live.LiveUiState
import com.deep.dive.service.PhoneUseAccessibilityService
import com.deep.dive.ui.MainActivity
import com.deep.dive.ui.live.AskCard
import com.deep.dive.ui.live.callStatus
import com.deep.dive.ui.theme.IconBtn
import com.deep.dive.ui.theme.PhoneUseTheme
import com.deep.dive.ui.theme.PlexSans
import com.deep.dive.ui.theme.PuIcons
import com.deep.dive.ui.theme.pu
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

/**
 * Single compact circular floating Live bubble hosted on the AccessibilityService.
 * Normally a tiny circle; becomes a readable panel for each reply, and opens Stop / Mute / Open / End controls when
 * tapped, then goes back to the circle.
 * What waits for the user's answer takes the circle's place until it is answered.
 */
class LiveBubbleOverlay(private val service: PhoneUseAccessibilityService) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val displays = service.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val main = Handler(Looper.getMainLooper())
    private val retryShow = Runnable { show() }
    private val owner = OverlayLifecycleOwner()
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.END
        title = "PhoneUse live bubble"
        fitInsetsTypes = 0
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    @Volatile
    internal var view: ComposeView? = null
        private set
    private var closed = false
    private var captureHidden by mutableStateOf(false)
    private var controlsOpen by mutableStateOf(false)
    private var peekText by mutableStateOf<String?>(null)
    private var lastSeenReplyId: String? = null
    private var anchorRight by mutableStateOf(true)
    private val area = Rect()
    private var displayWidth = 0
    private var anchorX = -1
    private var anchorY = -1

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val prevW = displayWidth
            val prevArea = Rect(area)
            readBounds()
            if (displayWidth != prevW || area != prevArea) {
                position(anchorX, anchorY)
            }
        }
    }

    fun show(): Unit = onMain {
        if (closed || view != null) return@onMain
        main.removeCallbacks(retryShow)
        readBounds()
        // Seed lastSeenReplyId with whatever reply already exists so minimizing never peeks an old reply.
        lastSeenReplyId = AppGraph.live.state.value.transcript.lastOrNull {
            it.role == LiveTranscriptLine.Role.ASSISTANT && it.text.isNotBlank()
        }?.id
        owner.resume()
        val bubble = ComposeView(service).apply {
            // Not on detach: bringToFront() takes the window down and puts it up again.
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(owner))
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            alpha = if (captureHidden) 0f else 1f
            setContent {
                // Dark over every app, so that it never looks like a part of the one below.
                val sliceFlow = remember {
                    AppGraph.live.state.map { it.toBubbleSlice() }.distinctUntilChanged()
                }
                val firstSlice = remember { AppGraph.live.state.value.toBubbleSlice() }
                val slice by sliceFlow.collectAsState(initial = firstSlice)
                PhoneUseTheme(dark = true) { TapLogged("call bubble") { SingleBubble(slice) } }
            }
        }
        try {
            service.idleWaiter.ownWindowsChanged()
            wm.addView(bubble, params)
        } catch (e: RuntimeException) {
            owner.pause()
            letGo(bubble)
            Log.w("PhoneUse", "Could not attach Live bubble", e)
            if (e is WindowManager.BadTokenException && service.isConnectionLive()) {
                main.postDelayed(retryShow, 1000L)
            }
            return@onMain
        }
        view = bubble
        AppLog.d("overlay") { "the call bubble is up" }
        displays.registerDisplayListener(displayListener, main)
    }

    fun hide() = onMain {
        main.removeCallbacks(retryShow)
        controlsOpen = false
        peekText = null
        val bubble = view ?: return@onMain
        AppLog.d("overlay") { "the call bubble is taken down" }
        view = null
        displays.unregisterDisplayListener(displayListener)
        service.idleWaiter.ownWindowsChanged()
        runCatching { wm.removeViewImmediate(bubble) }
        letGo(bubble)
        owner.pause()
    }

    /** [owner] lives as long as the service: a view still bound to it would never be freed, one more after each call. */
    private fun letGo(bubble: ComposeView) {
        bubble.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        bubble.disposeComposition()
    }

    internal fun bringToFront() = onMain {
        val bubble = view ?: return@onMain
        if (closed) return@onMain
        // Re-insert the existing ComposeView so Z-order rises above the blocker without rebuilding Compose.
        service.idleWaiter.ownWindowsChanged()
        try {
            wm.removeViewImmediate(bubble)
            wm.addView(bubble, params)
        } catch (e: RuntimeException) {
            Log.w("PhoneUse", "Could not raise Live bubble; recreating", e)
            hide()
            show()
        }
    }

    fun destroy() = onMain {
        closed = true
        hide()
        owner.destroy()
    }

    fun setHiddenForCapture(hidden: Boolean) = onMain {
        setHiddenForCaptureNow(hidden)
    }

    /** Main thread only. Returns true if the attached bubble view's alpha actually changed. */
    internal fun setHiddenForCaptureNow(hidden: Boolean): Boolean {
        captureHidden = hidden
        val bubble = view ?: return false
        val next = if (hidden) 0f else 1f
        if (bubble.alpha == next) return false
        bubble.alpha = next
        return true
    }

    /** Keep the bubble visible while a device gesture starts underneath it. Returns true if flags changed. */
    internal fun setPassThrough(enabled: Boolean): Boolean {
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if ((params.flags and flag != 0) == enabled) return false
        params.flags = if (enabled) params.flags or flag else params.flags and flag.inv()
        val bubble = view ?: return false
        update(bubble)
        return true
    }

    /** Main thread. True if any gesture contact intersects the bubble (X+Y bounds when collapsed; full band when expanded). */
    internal fun mayIntersect(starts: List<Pair<Int, Int>>): Boolean {
        val bubble = view ?: return false
        if (starts.isEmpty()) return true
        val loc = IntArray(2)
        bubble.getLocationOnScreen(loc)
        val density = service.resources.displayMetrics.density
        val margin = (24 * density).roundToInt()
        val minOrb = (ORB_WINDOW_DP * density).roundToInt()
        val expanded = controlsOpen || peekText != null || AppGraph.live.state.value.pendingApproval != null
        return bubbleMayIntersect(
            starts = starts,
            left = loc[0],
            top = loc[1],
            width = bubble.width,
            height = bubble.height,
            minOrbPx = minOrb,
            marginPx = margin,
            expanded = expanded,
        )
    }

    private fun readBounds() {
        val metrics = wm.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        displayWidth = metrics.bounds.width()
        area.set(insets.left, insets.top, displayWidth - insets.right, metrics.bounds.height() - insets.bottom)
        val orbPx = (ORB_WINDOW_DP * service.resources.displayMetrics.density).roundToInt()
        if (anchorY < 0) {
            anchorX = (area.right - orbPx).coerceAtLeast(area.left)
            anchorY = area.top + (area.height() * 0.16f).roundToInt()
            anchorRight = true
            applyAnchorToParams(orbPx)
        }
    }

    private fun applyAnchorToParams(orbPx: Int): Boolean {
        val nextGravity = if (anchorRight) Gravity.TOP or Gravity.END else Gravity.TOP or Gravity.START
        val nextX = if (anchorRight) {
            (displayWidth - (anchorX + orbPx)).coerceIn(displayWidth - area.right, (displayWidth - area.left - orbPx).coerceAtLeast(0))
        } else {
            anchorX.coerceIn(area.left, (area.right - orbPx).coerceAtLeast(area.left))
        }
        val nextY = anchorY.coerceIn(area.top, (area.bottom - orbPx).coerceAtLeast(area.top))
        if (params.gravity == nextGravity && params.x == nextX && params.y == nextY) return false
        params.gravity = nextGravity
        params.x = nextX
        params.y = nextY
        return true
    }

    private fun position(x: Int, y: Int) {
        val bubble = view ?: return
        val orbPx = (ORB_WINDOW_DP * service.resources.displayMetrics.density).roundToInt()
        anchorX = x.coerceIn(area.left, (area.right - orbPx).coerceAtLeast(area.left))
        anchorY = y.coerceIn(area.top, (area.bottom - orbPx).coerceAtLeast(area.top))
        anchorRight = anchorX + orbPx / 2 > area.centerX()
        if (applyAnchorToParams(orbPx)) update(bubble)
    }

    private fun update(bubble: ComposeView) {
        service.idleWaiter.ownWindowsChanged()
        try {
            wm.updateViewLayout(bubble, params)
        } catch (e: RuntimeException) {
            Log.w("PhoneUse", "Could not move Live bubble", e)
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private data class BubbleUiSlice(
        val status: LiveStatus,
        val muted: Boolean,
        val activity: String?,
        val latestReplyId: String?,
        val latestReplyText: String?,
        val statusText: String,
        val working: Boolean,
        val question: String?,
        val questionKind: DelegateApproval.Kind,
        val options: List<String>,
    )

    private fun LiveUiState.toBubbleSlice(): BubbleUiSlice {
        val reply = transcript.lastOrNull {
            it.role == LiveTranscriptLine.Role.ASSISTANT && it.text.isNotBlank()
        }
        return BubbleUiSlice(
            status = status,
            muted = muted,
            activity = activity,
            latestReplyId = reply?.id,
            latestReplyText = reply?.text,
            statusText = callStatus() + if (queue.isEmpty()) "" else tr(" · ${queue.size} next", " · 다음 ${queue.size}개"),
            working = working,
            question = pendingApproval,
            questionKind = approvalKind,
            options = approvalOptions,
        )
    }

    @Composable
    private fun SingleBubble(state: BubbleUiSlice) {
        val c = pu

        // Shows each new reply for as long as it takes to read, then goes back to the circle.
        LaunchedEffect(state.latestReplyId, state.latestReplyText) {
            val id = state.latestReplyId ?: return@LaunchedEffect
            val text = state.latestReplyText?.trim() ?: return@LaunchedEffect
            if (id != lastSeenReplyId || peekText != null) {
                lastSeenReplyId = id
                // The question itself is on screen then; its spoken version adds nothing.
                peekText = text.takeIf { state.question == null }
                delay(replyShownMs(text))
                if (lastSeenReplyId == id) peekText = null
            }
        }

        // Auto-collapse expanded controls after a short idle pause so the bubble stays minimal.
        LaunchedEffect(controlsOpen, state.muted) {
            if (!controlsOpen) return@LaunchedEffect
            delay(CONTROLS_IDLE_MS)
            controlsOpen = false
        }

        val question = state.question
        val reply = peekText
        when {
            // The panel at the bottom is hidden during a call: this is the only place over another app to answer.
            question != null -> AskCard(
                question, state.questionKind, state.options,
                onAnswer = { AppGraph.live.answerApproval(it) }, onOption = { AppGraph.live.answerQuestion(it) },
                modifier = Modifier.padding(6.dp).shadow(4.dp, CardShape).draggable().width(ASK_WIDTH_DP.dp),
                scrolls = false,
            )
            reply != null && !controlsOpen -> Reply(reply)
            else -> Pill(state)
        }
    }

    /** What the assistant said, in full where it fits. A tap closes it, or opens deep-dive for the rest of a long one. */
    @Composable
    private fun Reply(text: String) {
        val c = pu
        var cut by remember(text) { mutableStateOf(false) }
        Text(
            text = text,
            modifier = Modifier
                .padding(6.dp)
                .shadow(4.dp, CardShape)
                .clip(CardShape)
                .background(c.surface)
                .draggable()
                .clickable(role = Role.Button, onClickLabel = if (cut) tr("Open $APP_NAME", "$APP_NAME 열기") else tr("Close", "닫기")) {
                    peekText = null
                    if (cut) service.startActivity(MainActivity.openLiveIntent(service))
                }
                .widthIn(max = REPLY_WIDTH_DP.dp)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            fontFamily = PlexSans,
            fontSize = 16.sp,
            lineHeight = 22.sp,
            color = c.text,
            maxLines = REPLY_LINES,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { cut = it.hasVisualOverflow },
        )
    }

    /** The circle, and with a tap the status and buttons beside it. */
    @Composable
    private fun Pill(state: BubbleUiSlice) {
        val c = pu
        val shape = if (controlsOpen) CardShape else CircleShape
        Row(
            Modifier.padding(6.dp).shadow(4.dp, shape).clip(shape).background(c.surface).draggable(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!anchorRight) OrbButton(state)
            AnimatedVisibility(
                visible = controlsOpen,
                enter = fadeIn(tween(150)) + expandHorizontally(tween(180)),
                exit = fadeOut(tween(120)) + shrinkHorizontally(tween(160)),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!anchorRight) Controls(state.working)
                    Text(
                        text = state.statusText,
                        modifier = Modifier
                            .clickable(role = Role.Button, onClickLabel = tr("Open $APP_NAME", "$APP_NAME 열기")) {
                                controlsOpen = false
                                peekText = null
                                service.startActivity(MainActivity.openLiveIntent(service))
                            }
                            .padding(start = if (anchorRight) 12.dp else 4.dp, end = if (anchorRight) 4.dp else 12.dp)
                            .widthIn(max = 150.dp),
                        fontFamily = PlexSans,
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                        color = c.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (anchorRight) Controls(state.working)
                }
            }
            if (anchorRight) OrbButton(state)
        }
    }

    private fun Modifier.draggable(): Modifier = pointerInput(Unit) {
        detectDragGestures { change, delta ->
            change.consume()
            position(anchorX + delta.x.roundToInt(), anchorY + delta.y.roundToInt())
        }
    }

    /** Plain glyphs beside the mic: Stop while something runs, and End. */
    @Composable
    private fun Controls(working: Boolean) {
        val c = pu
        if (working) {
            Box(
                Modifier.size(width = 36.dp, height = ORB_DP.dp)
                    .clickable(role = Role.Button) {
                        controlsOpen = false
                        AppGraph.live.stopTask()
                    }
                    .semantics { contentDescription = tr("Stop tasks", "작업 중단") },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(12.dp).background(c.text, RoundedCornerShape(2.dp)))
            }
        }
        IconBtn(
            PuIcons.Close, tr("End call", "통화 종료"),
            {
                controlsOpen = false
                peekText = null
                AppGraph.live.stop()
            },
            Modifier.width(36.dp), tint = c.danger, iconSize = 19.dp,
        )
    }

    /** The bubble itself: opens the controls, and mutes while they are open. */
    @Composable
    private fun OrbButton(state: BubbleUiSlice) {
        val c = pu
        val animate = !captureHidden
        val listening = animate && state.status == LiveStatus.LISTENING && !state.muted
        val busy = animate && (state.status == LiveStatus.CONNECTING || state.status == LiveStatus.SPEAKING || state.working)
        // Read only while drawing: the bubble must not recompose with every piece of sound. One step per piece (25 a
        // second), not a spring, which would draw at 120 Hz over the app in front for as long as anything is heard.
        val level = remember { mutableFloatStateOf(0f) }
        LaunchedEffect(listening) {
            if (listening) {
                AppGraph.live.micLevel.collectLatest { raw ->
                    val clamped = raw.coerceIn(0f, 1f)
                    val target = if (clamped < 0.02f) 0f else clamped
                    while (level.floatValue != target) {
                        level.floatValue = nextLevel(level.floatValue, target)
                        delay(PULSE_STEP_MS)
                    }
                }
            } else {
                level.floatValue = 0f
            }
        }
        val pulse = rememberSteppedPulse(busy, PULSE_HALF_STEPS, rest = 0f)
        val tint = when {
            state.muted -> c.textSub
            busy -> c.accent
            else -> c.text
        }
        Box(
            Modifier
                .size(ORB_DP.dp)
                .clip(CircleShape)
                .clickable(
                    role = Role.Button,
                    onClickLabel = if (controlsOpen) {
                        if (state.muted) tr("Unmute", "음소거 해제") else tr("Mute", "음소거")
                    } else tr("Show call controls", "통화 버튼 보기"),
                ) {
                    if (controlsOpen) {
                        AppGraph.live.toggleMute()
                    } else {
                        peekText = null
                        controlsOpen = true
                    }
                }
                .semantics { contentDescription = state.statusText },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(ORB_DP.dp)) {
                val amount = if (busy) pulse.floatValue else level.floatValue
                if (amount > 0f) drawCircle(tint.copy(alpha = 0.18f * amount), radius = (13f + 7f * amount).dp.toPx())
            }
            Icon(
                imageVector = PuIcons.Mic,
                contentDescription = null,
                tint = tint,
                modifier = Modifier
                    .size(20.dp)
                    .drawWithContent {
                        drawContent()
                        if (state.muted) {
                            val slash = Offset(7.dp.toPx(), 7.dp.toPx())
                            drawLine(tint, center - slash, center + slash, 2.dp.toPx(), StrokeCap.Round)
                        }
                    },
            )
        }
    }

    internal companion object {
        const val ORB_DP = 44
        const val ORB_WINDOW_DP = ORB_DP + 12
        const val ASK_WIDTH_DP = 264
        const val REPLY_WIDTH_DP = 300
        const val REPLY_LINES = 8

        /** Time to notice a reply and read it, at an easy 18 letters a second. */
        fun replyShownMs(text: String): Long = (2_500L + text.length * 55L).coerceIn(4_000L, 15_000L)
        const val PULSE_HALF_STEPS = 11
        const val CONTROLS_IDLE_MS = 5_000L

        /**
         * Pure intersection test for [LiveBubbleOverlay.mayIntersect]. When collapsed, checks both X and Y bounds
         * (so taps on the opposite side of the screen skip WM pass-through IPC); when expanded/peeking, checks the
         * full horizontal band to stay safe across horizontal expand/collapse animations.
         */
        internal fun bubbleMayIntersect(
            starts: List<Pair<Int, Int>>,
            left: Int,
            top: Int,
            width: Int,
            height: Int,
            minOrbPx: Int,
            marginPx: Int,
            expanded: Boolean,
        ): Boolean {
            if (starts.isEmpty()) return true
            val bandTop = top - marginPx
            val bandBottom = top + maxOf(height, minOrbPx) + marginPx
            if (expanded) {
                return starts.any { (_, y) -> y in bandTop..bandBottom }
            }
            val boxLeft = left - marginPx
            val boxRight = left + maxOf(width, minOrbPx) + marginPx
            return starts.any { (x, y) -> x in boxLeft..boxRight && y in bandTop..bandBottom }
        }
    }
}
