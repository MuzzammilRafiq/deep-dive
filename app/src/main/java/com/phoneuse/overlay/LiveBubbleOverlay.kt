package com.phoneuse.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import com.phoneuse.log.TapLogged
import com.phoneuse.log.AppLog
import com.phoneuse.log.Log
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.phoneuse.app.AppGraph
import com.phoneuse.app.ThemeMode
import com.phoneuse.i18n.tr
import com.phoneuse.live.LiveStatus
import com.phoneuse.live.LiveTranscriptLine
import com.phoneuse.live.LiveUiState
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.MainActivity
import com.phoneuse.ui.live.callStatus
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.PhoneUseTheme
import com.phoneuse.ui.theme.PlexSans
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.isDark
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Single compact circular floating Live bubble hosted on the AccessibilityService.
 * Normally stays a tiny 52dp circle; smoothly expands in-place for ~3.5s to peek short visible text replies
 * or when tapped for quick Mute / Open / End controls, then collapses back to the single circle.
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
        gravity = Gravity.TOP or Gravity.START
        title = "PhoneUse live bubble"
        fitInsetsTypes = 0
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    @Volatile
    internal var view: ComposeView? = null
        private set
    private var closed = false
    private var captureHidden = false
    private var controlsOpen by mutableStateOf(false)
    private var peekText by mutableStateOf<String?>(null)
    private var lastSeenReplyId: String? = null
    private var anchorRight by mutableStateOf(true)
    private val area = Rect()
    private var anchorX = -1
    private var anchorY = -1

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            readBounds()
            position(anchorX, anchorY)
        }
    }

    fun show(): Unit = onMain {
        if (closed || view != null) return@onMain
        main.removeCallbacks(retryShow)
        readBounds()
        owner.resume()
        val bubble = ComposeView(service).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            alpha = if (captureHidden) 0f else 1f
            setContent {
                val mode by AppGraph.themeMode.collectAsState()
                val state by AppGraph.live.state.collectAsState()
                PhoneUseTheme(isDark(mode ?: ThemeMode.SYSTEM)) { TapLogged("call bubble") { SingleBubble(state) } }
            }
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v === view) syncWindowPosition(v)
            }
        }
        try {
            service.idleWaiter.ownWindowsChanged()
            wm.addView(bubble, params)
        } catch (e: RuntimeException) {
            owner.pause()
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
        owner.pause()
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

    private fun readBounds() {
        val metrics = wm.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        area.set(insets.left, insets.top, metrics.bounds.width() - insets.right, metrics.bounds.height() - insets.bottom)
        val orbPx = (ORB_WINDOW_DP * service.resources.displayMetrics.density).roundToInt()
        if (anchorY < 0) {
            anchorX = (area.right - orbPx).coerceAtLeast(area.left)
            anchorY = area.top + (area.height() * 0.16f).roundToInt()
            anchorRight = true
            params.x = anchorX
            params.y = anchorY
        }
    }

    private fun position(x: Int, y: Int) {
        val bubble = view ?: return
        val orbPx = (ORB_WINDOW_DP * service.resources.displayMetrics.density).roundToInt()
        anchorX = x.coerceIn(area.left, (area.right - orbPx).coerceAtLeast(area.left))
        anchorY = y.coerceIn(area.top, (area.bottom - orbPx).coerceAtLeast(area.top))
        anchorRight = anchorX + orbPx / 2 > area.centerX()
        syncWindowPosition(bubble)
    }

    /** Anchors the circular orb in place as the single bubble expands/collapses horizontally. */
    private fun syncWindowPosition(bubble: ComposeView) {
        val w = bubble.width
        val h = bubble.height
        val orbPx = (ORB_WINDOW_DP * service.resources.displayMetrics.density).roundToInt()
        val desiredX = if (anchorRight) anchorX + orbPx - w else anchorX
        val nextX = desiredX.coerceIn(area.left, (area.right - w).coerceAtLeast(area.left))
        val nextY = anchorY.coerceIn(area.top, (area.bottom - h).coerceAtLeast(area.top))
        if (params.x == nextX && params.y == nextY) return
        params.x = nextX
        params.y = nextY
        update(bubble)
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

    @Composable
    private fun SingleBubble(state: LiveUiState) {
        val c = pu
        val latestReply = state.transcript.lastOrNull {
            (it.role == LiveTranscriptLine.Role.ASSISTANT || it.role == LiveTranscriptLine.Role.TOOL) &&
                it.text.isNotBlank()
        }

        // Briefly peek each new reply inside the same single bubble, then collapse back to the circle.
        LaunchedEffect(latestReply?.id, latestReply?.text) {
            val line = latestReply ?: return@LaunchedEffect
            if (line.id != lastSeenReplyId || peekText != null) {
                lastSeenReplyId = line.id
                peekText = line.text.trim()
                delay(PEEK_MS)
                if (lastSeenReplyId == line.id) peekText = null
            }
        }

        // Auto-collapse expanded controls after a short idle pause so the bubble stays minimal.
        LaunchedEffect(controlsOpen, state.muted) {
            if (!controlsOpen) return@LaunchedEffect
            delay(CONTROLS_IDLE_MS)
            controlsOpen = false
        }

        val expanded = controlsOpen || peekText != null
        val displayLine = peekText ?: state.activity?.takeIf { it.isNotBlank() } ?: state.callStatus()
        val accentColor = statusColor(state)

        Row(
            Modifier
                .padding(6.dp)
                .shadow(5.dp, CircleShape)
                .clip(CircleShape)
                .background(c.surface)
                .border(1.25.dp, if (expanded) c.inputBorder else accentColor.copy(alpha = 0.55f), CircleShape)
                .pointerInput(Unit) {
                    detectDragGestures { change, delta ->
                        change.consume()
                        position(anchorX + delta.x.roundToInt(), anchorY + delta.y.roundToInt())
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!anchorRight) OrbButton(state, accentColor)

            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(tween(150)) + expandHorizontally(tween(180)),
                exit = fadeOut(tween(120)) + shrinkHorizontally(tween(160)),
            ) {
                Row(
                    Modifier
                        .padding(
                            start = if (anchorRight) 14.dp else 4.dp,
                            end = if (anchorRight) 4.dp else 14.dp,
                            top = 4.dp,
                            bottom = 4.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = displayLine,
                        modifier = Modifier
                            .widthIn(min = 48.dp, max = 168.dp)
                            .clickable(role = Role.Button) {
                                controlsOpen = false
                                peekText = null
                                service.startActivity(MainActivity.openLiveIntent(service))
                            }
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                        fontFamily = PlexSans,
                        fontSize = 13.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (controlsOpen) {
                        IconBtn(
                            PuIcons.Mic,
                            if (state.muted) tr("Unmute", "음소거 해제") else tr("Mute", "음소거"),
                            { AppGraph.live.toggleMute() },
                            Modifier
                                .size(36.dp)
                                .background(if (state.muted) c.dangerSoft else c.chip, CircleShape)
                                .drawWithContent {
                                    drawContent()
                                    if (state.muted) {
                                        val slash = Offset(7.dp.toPx(), 7.dp.toPx())
                                        drawLine(c.danger, center - slash, center + slash, 2.dp.toPx(), StrokeCap.Round)
                                    }
                                },
                            tint = if (state.muted) c.danger else c.text,
                            iconSize = 18.dp,
                        )
                        IconBtn(
                            PuIcons.Close,
                            tr("End Call", "통화 종료"),
                            {
                                controlsOpen = false
                                peekText = null
                                AppGraph.live.stop()
                            },
                            Modifier.size(36.dp).background(c.dangerSoft, CircleShape),
                            tint = c.danger,
                            iconSize = 18.dp,
                        )
                    }
                }
            }

            if (anchorRight) OrbButton(state, accentColor)
        }
    }

    @Composable
    private fun OrbButton(state: LiveUiState, color: Color) {
        val listening = state.status == LiveStatus.LISTENING && !state.muted
        val busy = state.status == LiveStatus.CONNECTING || state.status == LiveStatus.SPEAKING || state.activity != null
        val level by animateFloatAsState(if (listening) state.micLevel.coerceIn(0f, 1f) else 0f, label = "Orb mic")
        val pulse = if (busy) {
            rememberInfiniteTransition(label = "Orb pulse").animateFloat(
                0f, 1f, infiniteRepeatable(tween(750), RepeatMode.Reverse), label = "Pulse",
            )
        } else null

        Box(
            Modifier
                .size(ORB_DP.dp)
                .clip(CircleShape)
                .clickable(
                    role = Role.Button,
                    onClickLabel = tr("Toggle Live controls", "Live 컨트롤 열기"),
                ) {
                    if (peekText != null && !controlsOpen) {
                        peekText = null
                        controlsOpen = true
                    } else {
                        controlsOpen = !controlsOpen
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(ORB_DP.dp)) {
                val amount = pulse?.value ?: level
                drawCircle(color.copy(alpha = 0.14f + 0.16f * amount), radius = (18f + 6f * amount).dp.toPx())
                drawCircle(color.copy(alpha = 0.22f + 0.14f * amount), radius = 15.dp.toPx())
            }
            val danger = pu.danger
            Icon(
                imageVector = PuIcons.Mic,
                contentDescription = null,
                tint = if (state.muted) danger else color,
                modifier = Modifier
                    .size(21.dp)
                    .drawWithContent {
                        drawContent()
                        if (state.muted) {
                            val slash = Offset(7.5.dp.toPx(), 7.5.dp.toPx())
                            drawLine(danger, center - slash, center + slash, 2.dp.toPx(), StrokeCap.Round)
                        }
                    },
            )
        }
    }

    @Composable
    private fun statusColor(state: LiveUiState): Color = when {
        state.muted -> pu.danger
        state.status == LiveStatus.CONNECTING -> Color(0xFFE29B24)
        state.status == LiveStatus.SPEAKING || state.activity != null -> pu.accent
        state.status == LiveStatus.LISTENING -> if (pu.dark) Color(0xFF45DB90) else Color(0xFF128351)
        else -> pu.radioOff
    }

    private companion object {
        const val ORB_DP = 50
        const val ORB_WINDOW_DP = ORB_DP + 12
        const val PEEK_MS = 3_500L
        const val CONTROLS_IDLE_MS = 5_000L
    }
}
