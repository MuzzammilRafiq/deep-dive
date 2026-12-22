package com.deep.dive.ui.live

import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.VerticalDivider
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.deep.dive.BuildConfig.APP_NAME
import com.deep.dive.i18n.tr
import com.deep.dive.live.DelegateApproval
import com.deep.dive.live.LiveStatus
import com.deep.dive.live.LiveTaskMode
import com.deep.dive.live.LiveUiState
import com.deep.dive.live.QueuedTask
import androidx.compose.foundation.layout.width
import com.deep.dive.ui.theme.ButtonKind
import com.deep.dive.ui.theme.IconBtn
import com.deep.dive.ui.theme.MonoStyle
import com.deep.dive.ui.theme.PlexSans
import com.deep.dive.ui.theme.PuButton
import com.deep.dive.ui.theme.PuIcons
import com.deep.dive.ui.theme.SendCircle
import com.deep.dive.ui.theme.pu
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

internal fun LiveUiState.callDuration(nowMs: Long = System.currentTimeMillis()): String {
    val sec = if (connectedAtMs > 0L) ((nowMs - connectedAtMs) / 1000L).coerceAtLeast(0L).toInt() else elapsedSeconds
    return "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
}

internal fun LiveUiState.callStatus() = when {
    status == LiveStatus.IDLE -> tr("Ready to talk", "대화 준비 완료")
    status == LiveStatus.CONNECTING -> tr("Connecting…", "연결 중…")
    status == LiveStatus.ERROR -> tr("The call ended", "통화가 끊겼어요")
    pendingApproval != null -> tr("Waiting for you", "답을 기다리고 있어요")
    working -> activity?.takeIf { it.isNotBlank() } ?: tr("Working…", "작업 중…")
    status == LiveStatus.SPEAKING -> tr("Replying", "답변 중")
    else -> if (muted) tr("Muted", "음소거됨") else tr("Listening", "듣고 있어요")
}

internal fun LiveTaskMode.shortName() = when (this) {
    LiveTaskMode.DIRECT -> tr("Direct", "직접")
    LiveTaskMode.DELEGATE -> tr("Delegate", "위임")
}

/** What the mode means for the user; [backend] is the full label ("ChatGPT subscription · gpt-6.2-sol"). */
internal fun LiveTaskMode.explained(backend: String): String {
    val agent = backend.substringBefore(' ').ifBlank { tr("The task AI", "작업 AI") }
    return when (this) {
        LiveTaskMode.DIRECT -> tr("Gemini works the screen itself. Quickest for short requests.", "Gemini가 직접 화면을 조작해요. 짧은 부탁에 가장 빨라요.")
        LiveTaskMode.DELEGATE -> tr("$agent does the task while you keep talking. Better for long ones.", "대화하는 동안 ${agent}가 작업해요. 긴 작업에 좋아요.")
    }
}

@Composable
fun LiveVoiceScreen(
    state: LiveUiState,
    micLevel: StateFlow<Float>,
    hasGeminiKey: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onToggleMute: () -> Unit,
    onInterrupt: () -> Unit,
    onSendText: (String) -> Unit,
    onAnswerApproval: (Boolean) -> Unit,
    onSelectTaskMode: (LiveTaskMode) -> Unit,
    onOpenSettings: () -> Unit,
    onMinimize: () -> Unit,
    onAnswerQuestion: (String) -> Unit = {},
    onStopTask: () -> Unit = {},
    onRemoveQueued: (Int) -> Unit = {},
    /** False while the accessibility service is off: deep-dive can talk, but not see or tap. */
    phoneControl: Boolean = true,
    onTurnOnPhoneControl: () -> Unit = {},
) {
    // A call goes on in the bubble; without one, Back leaves the app as usual.
    BackHandler(enabled = state.active) { onMinimize() }
    val c = pu
    var typing by remember(state.active, state.pendingApproval) { mutableStateOf(false) }
    var draft by remember(state.active) { mutableStateOf("") }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(c.bg).windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.TopCenter,
    ) {
        val shortWindow = maxHeight < 440.dp
        val showHeader = !typing || maxHeight >= 210.dp
        val approvalHeight = (maxHeight - if (shortWindow) 150.dp else 200.dp).coerceIn(96.dp, 320.dp)
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxSize().padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!state.active) {
                HomeHeader(onOpenSettings)
                if (!hasGeminiKey) {
                    MissingKey(onOpenSettings)
                    return@Column
                }
                Home(state, micLevel, phoneControl, shortWindow, onStart, onSelectTaskMode, onTurnOnPhoneControl)
                return@Column
            }

            if (showHeader) CallHeader(state, micLevel, onMinimize, onSelectTaskMode)
            if (state.transcript.isEmpty()) {
                Opening(state, micLevel, Modifier.weight(1f))
            } else {
                Transcript(state.transcript, state.working && state.pendingApproval == null, Modifier.weight(1f))
            }
            if (!phoneControl) PhoneControlOff(onTurnOnPhoneControl, Modifier.padding(bottom = 8.dp))
            state.pendingApproval?.let {
                AskCard(
                    it, state.approvalKind, state.approvalOptions, onAnswerApproval, onAnswerQuestion,
                    Modifier.fillMaxWidth().heightIn(max = approvalHeight),
                )
            }
            val mayType = state.pendingApproval == null || state.approvalKind == DelegateApproval.Kind.QUESTION
            val stop = when {
                state.pendingApproval != null -> null
                state.working -> onStopTask
                state.status == LiveStatus.SPEAKING -> onInterrupt
                else -> null
            }
            // Only the transcript gives way to it: the buttons below never move.
            if (state.queue.isNotEmpty() && state.pendingApproval == null) UpNext(state.queue, onRemoveQueued)
            if (stop != null) StopPill(all = state.queue.isNotEmpty(), stop)
            if (typing) {
                CallInput(draft, { draft = it }) {
                    if (draft.isNotBlank()) {
                        onSendText(draft.trim())
                        draft = ""
                    }
                }
            }
            CallDock(
                muted = state.muted, typing = typing, onMute = onToggleMute,
                onKeyboard = if (mayType) ({ typing = !typing }) else null, onEnd = onStop, labels = !shortWindow,
            )
        }
    }
}

@Composable
private fun HomeHeader(onOpenSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(APP_NAME, Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = pu.text)
        IconBtn(PuIcons.Gear, tr("Settings", "설정"), onOpenSettings, Modifier.offset(x = 10.dp))
    }
}

/** Between calls: one thing to tap, what stands in its way, and the last call if it left something to read. */
@Composable
private fun ColumnScope.Home(
    state: LiveUiState,
    micLevel: StateFlow<Float>,
    phoneControl: Boolean,
    shortWindow: Boolean,
    onStart: () -> Unit,
    onSelectTaskMode: (LiveTaskMode) -> Unit,
    onTurnOnPhoneControl: () -> Unit,
) {
    val c = pu
    val last = state.transcript.isNotEmpty()
    if (last) Transcript(state.transcript, working = false, Modifier.weight(1f))
    Column(
        if (last) Modifier.fillMaxWidth() else Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        VoiceOrb(LiveStatus.IDLE, muted = false, active = false, micLevel, if (last || shortWindow) 128.dp else 244.dp, onStart)
        Text(
            if (state.error != null) tr("Tap to try again", "눌러서 다시 시도") else tr("Tap to talk", "눌러서 말하기"),
            fontSize = if (last || shortWindow) 17.sp else 24.sp, lineHeight = if (last || shortWindow) 24.sp else 32.sp,
            color = c.text, fontWeight = FontWeight.SemiBold,
        )
        state.error?.let { error ->
            Text(
                error, Modifier.padding(top = 8.dp).widthIn(max = 320.dp).semantics { liveRegion = LiveRegionMode.Polite },
                color = c.danger, fontSize = 15.sp, lineHeight = 22.sp, textAlign = TextAlign.Center,
            )
        }
    }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!phoneControl) PhoneControlOff(onTurnOnPhoneControl)
        ModeMenu(state.taskMode, state.backendLabel, onSelectTaskMode)
    }
}

@Composable
private fun PhoneControlOff(onTurnOn: () -> Unit, modifier: Modifier = Modifier) {
    val c = pu
    Row(
        modifier.fillMaxWidth().background(c.moneySoft, CardShape).padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(tr("Phone control is off", "폰 조작이 꺼져 있어요"), fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, color = c.text)
            Text(tr("$APP_NAME can talk, but can't see or tap anything.", "대화는 되지만 화면을 보거나 누를 수 없어요."), fontSize = 13.sp, lineHeight = 18.sp, color = c.text2)
        }
        PuButton(tr("Turn on", "켜기"), onTurnOn, kind = ButtonKind.OUTLINE, height = 40.dp, radius = 8.dp)
    }
}

/** In a call: what is going on, for how long, and in which mode, without taking room from the transcript. */
@Composable
private fun CallHeader(state: LiveUiState, micLevel: StateFlow<Float>, onMinimize: () -> Unit, onSelectTaskMode: (LiveTaskMode) -> Unit) {
    val c = pu
    Row(Modifier.fillMaxWidth().heightIn(min = 68.dp), verticalAlignment = Alignment.CenterVertically) {
        IconBtn(PuIcons.ChevronDown, tr("Minimize call", "통화 최소화"), onMinimize, Modifier.offset(x = (-10).dp))
        if (state.transcript.isNotEmpty()) VoiceOrb(state.status, state.muted, true, micLevel, 52.dp) {}
        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            Text(
                state.callStatus(), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, maxLines = 2, overflow = TextOverflow.Ellipsis,
                fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold, color = c.text,
            )
            if (state.connected) CallClock(state.connectedAtMs, state.elapsedSeconds, c.textSub)
        }
        ModeMenu(state.taskMode, state.backendLabel, onSelectTaskMode)
    }
}

@Composable
private fun ModeMenu(mode: LiveTaskMode, backendLabel: String, onSelect: (LiveTaskMode) -> Unit) {
    val c = pu
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = tr("Change mode", "방식 바꾸기")) { open = true }
                .heightIn(min = 48.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(mode.shortName(), fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium, color = c.text2)
            Icon(PuIcons.ChevronDown, null, Modifier.padding(start = 4.dp).size(15.dp), tint = c.textSub)
        }
        DropdownMenu(open, { open = false }, shape = CardShape, containerColor = c.surface) {
            for (option in LiveTaskMode.entries) {
                DropdownMenuItem(
                    text = {
                        Column(Modifier.widthIn(max = 240.dp).padding(vertical = 6.dp)) {
                            Text(option.shortName(), fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, color = c.text)
                            Text(option.explained(backendLabel), fontSize = 13.sp, lineHeight = 18.sp, color = c.textSub)
                        }
                    },
                    trailingIcon = { if (option == mode) Icon(PuIcons.Check, tr("Selected", "선택됨"), Modifier.size(18.dp), tint = c.text) },
                    onClick = {
                        open = false
                        if (option != mode) onSelect(option)
                    },
                )
            }
        }
    }
}

/** A call in which nothing has been said yet. */
@Composable
private fun Opening(state: LiveUiState, micLevel: StateFlow<Float>, modifier: Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val orb = when {
            maxHeight >= 380.dp -> 244.dp
            maxHeight >= 200.dp -> 120.dp
            else -> null
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        ) {
            if (orb != null) VoiceOrb(state.status, state.muted, true, micLevel, orb) {}
            if (state.status == LiveStatus.LISTENING) {
                Text(
                    if (state.muted) tr("Unmute to talk", "음소거를 풀고 말하세요")
                    else tr("Say what you need", "필요한 걸 말하세요"),
                    Modifier.padding(top = 12.dp).widthIn(max = 280.dp), color = pu.textSub, textAlign = TextAlign.Center,
                    fontSize = 16.sp, lineHeight = 23.sp,
                )
            }
        }
    }
}

/** Isolated 1 Hz clock leaf so ticking elapsed time never recomposes the Live screen, orb, or floating bubble. */
@Composable
private fun CallClock(connectedAtMs: Long, fallbackSeconds: Int, color: Color) {
    var sec by remember(connectedAtMs, fallbackSeconds) {
        mutableStateOf(
            if (connectedAtMs > 0L) ((System.currentTimeMillis() - connectedAtMs) / 1000L).coerceAtLeast(0L).toInt()
            else fallbackSeconds,
        )
    }
    LaunchedEffect(connectedAtMs) {
        if (connectedAtMs <= 0L) return@LaunchedEffect
        while (true) {
            val elapsedMs = (System.currentTimeMillis() - connectedAtMs).coerceAtLeast(0L)
            sec = (elapsedMs / 1000L).toInt()
            delay((1000L - (elapsedMs % 1000L)).coerceAtLeast(50L))
        }
    }
    Text("${sec / 60}:${(sec % 60).toString().padStart(2, '0')}", style = MonoStyle, fontSize = 13.sp, color = color)
}

@Composable
private fun MissingKey(onOpenSettings: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(tr("One thing first", "먼저 하나만요"), fontSize = 24.sp, lineHeight = 32.sp, color = pu.text, fontWeight = FontWeight.SemiBold)
        Text(
            tr("Calls run on Gemini Live, which needs your Gemini API key.", "통화는 Gemini Live로 해요. Gemini API 키가 필요해요."),
            Modifier.widthIn(max = 300.dp), color = pu.textSub, fontSize = 16.sp, lineHeight = 23.sp, textAlign = TextAlign.Center,
        )
        PuButton(tr("Add key", "키 추가"), onOpenSettings, Modifier.padding(top = 12.dp).widthIn(min = 180.dp), height = 52.dp, radius = 26.dp)
    }
}

@Composable
private fun VoiceOrb(
    status: LiveStatus,
    muted: Boolean,
    active: Boolean,
    micLevel: StateFlow<Float>,
    diameter: Dp,
    onStart: () -> Unit,
) {
    val c = pu
    val replying = status == LiveStatus.SPEAKING
    val connecting = status == LiveStatus.CONNECTING
    val listening = status == LiveStatus.LISTENING && !muted
    val warning = status == LiveStatus.ERROR
    // Read only while drawing, so that a voice does not recompose the screen many times a second.
    val voice = remember { Animatable(0f) }
    var voiceActive by remember { mutableStateOf(false) }
    LaunchedEffect(listening, micLevel) {
        val soft = spring<Float>(dampingRatio = .82f, stiffness = 300f)
        if (listening) {
            micLevel.collectLatest { raw ->
                val clamped = raw.coerceIn(0f, 1f)
                if (clamped >= 0.02f) {
                    voiceActive = true
                    voice.animateTo(clamped, soft)
                } else {
                    voice.animateTo(0f, soft)
                    // Hold briefly across word gaps, then pause the 120 Hz infinite transition during silence.
                    if (voiceActive) {
                        delay(600L)
                        voiceActive = false
                    }
                }
            }
        } else {
            voiceActive = false
            voice.animateTo(0f, soft)
        }
    }
    val animateWave = active && (connecting || replying || (listening && voiceActive))
    val phase = if (animateWave) {
        rememberInfiniteTransition(label = "Voice orb").animateFloat(
            0f, 1f, infiniteRepeatable(tween(if (replying) 1500 else 3000, easing = LinearEasing)), label = "Wave",
        )
    } else null
    val tone = when {
        warning -> c.danger
        replying || connecting -> c.accent
        else -> c.primary
    }
    val base = if (warning || muted && !replying) c.textSub else tone
    val shine = lerp(base, if (c.dark && !replying) c.bg else Color.White, .32f)
    val coreColors = remember(shine, base) { listOf(shine, base) }
    val glowColors = remember(tone) { listOf(tone.copy(alpha = .18f), Color.Transparent) }
    val tap = if (!active) {
        Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onStart)
            .semantics { contentDescription = tr("Start Live Call", "Live 통화 시작") }
    } else Modifier
    Box(Modifier.size(diameter).then(tap), contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxSize().drawWithCache {
                val radius = size.minDimension / 2
                val baseCore = radius * .57f
                val drawCenter = Offset(size.width / 2f, size.height / 2f)
                val outerGlow = Brush.radialGradient(glowColors, radius = radius)
                // Pre-build the core gradient once at baseCore and scale in onDrawBehind (0 shader allocations/frame).
                val coreBrush = Brush.radialGradient(
                    coreColors, drawCenter + Offset(-.35f, -.55f) * baseCore, baseCore * 1.35f,
                )
                val strokeBasePx = 1.dp.toPx()
                val idleStroke = Stroke(1.5.dp.toPx())
                val waveStrokes = Array(11) { i -> Stroke(strokeBasePx * (1f + i * 0.1f)) }
                onDrawBehind {
                    val cycle = phase?.value ?: 0f
                    val amplitude = voice.value
                    val angle = cycle * 2f * PI.toFloat()
                    val core = radius * (.57f + .12f * amplitude + if (replying) .035f * sin(angle) else 0f)
                    drawCircle(outerGlow)
                    if (replying || (listening && voiceActive)) {
                        val stroke = waveStrokes[(amplitude * 10f).toInt().coerceIn(0, 10)]
                        repeat(3) { i ->
                            val progress = (cycle + i / 3f) % 1f
                            drawCircle(
                                tone.copy(alpha = (.22f + .28f * amplitude) * (1f - progress)),
                                core + (radius - core) * progress, style = stroke,
                            )
                        }
                    } else {
                        drawCircle(tone.copy(alpha = if (warning) .52f else .2f), radius * .78f, style = idleStroke)
                        if (connecting) drawCircle(tone, radius * .045f, center + Offset(cos(angle), sin(angle)) * (radius * .78f))
                    }
                    val coreScale = if (baseCore > 0f) core / baseCore else 1f
                    scale(coreScale, coreScale, pivot = center) {
                        drawCircle(coreBrush, baseCore)
                    }
                    if (replying) {
                        repeat(3) { i ->
                            val pulse = .5f + .5f * sin(angle - i * 1.2f)
                            drawCircle(
                                Color.White.copy(alpha = .6f + .4f * pulse), core * (.07f + .03f * pulse),
                                center + Offset((i - 1) * core * .3f, 0f),
                            )
                        }
                    } else if (listening) {
                        repeat(5) { i ->
                            val x = center.x + (i - 2) * core * .19f
                            val bar = core * (.07f + (.12f + amplitude * .3f) * (.5f + .5f * sin(angle * 2 + i * 1.7f)))
                            drawLine(
                                c.onPrimary, Offset(x, center.y - bar), Offset(x, center.y + bar),
                                strokeWidth = core * .085f, cap = StrokeCap.Round,
                            )
                        }
                    }
                }
            },
        )
        if (!listening && !replying && !connecting) {
            Icon(
                if (warning) PuIcons.Alert else PuIcons.Mic, null,
                Modifier.size(diameter * .2f), tint = c.onPrimary,
            )
        }
    }
}

/**
 * Something waits for the user: the question, and its answers as plain cells under a line, nothing else. Also what the
 * bubble turns into over other apps, so it covers as little as it can.
 */
@Composable
internal fun AskCard(
    question: String,
    kind: DelegateApproval.Kind,
    options: List<String>,
    onAnswer: (Boolean) -> Unit,
    onOption: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** Off in the bubble, where dragging the card moves it. */
    scrolls: Boolean = true,
) {
    val c = pu
    val answers: List<Pair<String, () -> Unit>> = when (kind) {
        DelegateApproval.Kind.CONFIRM -> listOf(tr("Deny", "거부") to { onAnswer(false) }, tr("Approve", "승인") to { onAnswer(true) })
        DelegateApproval.Kind.HAND_OFF -> listOf(tr("Stop task", "작업 중단") to { onAnswer(false) }, tr("Done", "했어요") to { onAnswer(true) })
        DelegateApproval.Kind.QUESTION -> options.map { it to { onOption(it) } }
    }
    val line = c.text.copy(alpha = .14f)
    Column(
        modifier.clip(CardShape).background(c.surface)
            .then(if (scrolls) Modifier.verticalScroll(rememberScrollState()) else Modifier)
            .semantics { liveRegion = LiveRegionMode.Assertive },
    ) {
        Text(
            // The voice hears the options with the question; here they are buttons.
            question.removeSuffix(" (${options.joinToString(" / ")})"),
            Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            fontSize = 15.sp, lineHeight = 20.sp, color = c.text,
            maxLines = if (scrolls) Int.MAX_VALUE else 8, overflow = TextOverflow.Ellipsis,
        )
        if (answersFitOneRow(answers.map { it.first })) {
            HorizontalDivider(color = line)
            Row(Modifier.height(IntrinsicSize.Min)) {
                answers.forEachIndexed { n, (text, act) ->
                    if (n > 0) VerticalDivider(color = line)
                    // The one that lets deep-dive go on stands out; the options of a question are all alike.
                    AnswerCell(text, Modifier.weight(1f).fillMaxHeight(), strong = kind == DelegateApproval.Kind.QUESTION || n == 1, act)
                }
            }
        } else {
            for ((text, act) in answers) {
                HorizontalDivider(color = line)
                AnswerCell(text, Modifier.fillMaxWidth(), strong = true, act)
            }
        }
    }
}

/** Two short answers share a row; more or longer ones get a line each. */
internal fun answersFitOneRow(answers: List<String>): Boolean = answers.size in 1..2 && answers.all { it.length <= 16 }

@Composable
private fun AnswerCell(text: String, modifier: Modifier, strong: Boolean, onClick: () -> Unit) {
    val c = pu
    Box(
        modifier.clickable(role = Role.Button, onClick = onClick).heightIn(min = 42.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, fontSize = 14.sp, lineHeight = 18.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal, color = if (strong) c.text else c.textSub,
        )
    }
}

/** Cards of a call, on its screen and over other apps. */
internal val CardShape = RoundedCornerShape(10.dp)

@Composable
private fun CallInput(value: String, onChange: (String) -> Unit, send: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    Row(
        Modifier.fillMaxWidth().background(pu.surface, RoundedCornerShape(28.dp))
            .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val hint = tr("Message Gemini", "Gemini에 메시지 보내기")
        BasicTextField(
            value, onValueChange = onChange,
            modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = hint },
            singleLine = true, textStyle = TextStyle(fontFamily = PlexSans, color = pu.text, fontSize = 15.sp),
            cursorBrush = SolidColor(pu.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) Text(hint, fontSize = 15.sp, color = pu.textSub)
                    field()
                }
            },
        )
        SendCircle(send, enabled = value.isNotBlank())
    }
}

private val keyboardIcon by lazy {
    ImageVector.Builder("keyboard", 24.dp, 24.dp, 24f, 24f).addPath(
        pathData = addPathNodes(
            "M4 5h16a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2Z" +
                "M6 9h.1M10 9h.1M14 9h.1M18 9h.1M6 12h.1M10 12h.1M14 12h.1M18 12h.1M8 15h8",
        ),
        stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round,
    ).build()
}

/** The tasks in line, one quiet row each; the rest of a long line is a number. */
@Composable
private fun UpNext(queue: List<QueuedTask>, onRemove: (Int) -> Unit) {
    val c = pu
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
        queue.take(QUEUE_SHOWN).forEachIndexed { n, next ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (n == 0) tr("Next", "다음") else "", Modifier.width(44.dp), fontSize = 13.sp, lineHeight = 18.sp, color = c.textSub)
                Text(
                    next.task, Modifier.weight(1f), fontSize = 14.sp, lineHeight = 20.sp, color = c.text2,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                IconBtn(
                    PuIcons.Close, tr("Remove: ${next.task}", "빼기: ${next.task}"), { onRemove(next.number) },
                    Modifier.offset(x = 12.dp), tint = c.textSub, iconSize = 16.dp,
                )
            }
        }
        if (queue.size > QUEUE_SHOWN) {
            val more = queue.size - QUEUE_SHOWN
            Text(tr("$more more after that", "그 뒤로 ${more}개 더"), Modifier.padding(start = 44.dp), fontSize = 13.sp, lineHeight = 18.sp, color = c.textSub)
        }
    }
}

private const val QUEUE_SHOWN = 2

@Composable
private fun StopPill(all: Boolean, onStop: () -> Unit) {
    val c = pu
    Row(
        Modifier.padding(bottom = 6.dp).clip(CircleShape).background(c.surface).border(1.dp, c.inputBorder, CircleShape)
            .clickable(role = Role.Button, onClick = onStop).heightIn(min = 48.dp).padding(horizontal = 22.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(12.dp).background(c.text, RoundedCornerShape(3.dp)))
        Text(if (all) tr("Stop all", "모두 중단") else tr("Stop", "중단"), fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, color = c.text)
    }
}

@Composable
private fun CallDock(
    muted: Boolean,
    typing: Boolean,
    onMute: () -> Unit,
    onKeyboard: (() -> Unit)?,
    onEnd: () -> Unit,
    labels: Boolean,
) {
    val c = pu
    Row(
        Modifier.fillMaxWidth().padding(vertical = if (labels) 14.dp else 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        DockButton(if (muted) tr("Unmute", "음소거 해제") else tr("Mute", "음소거"), labels, onMute, fill = if (muted) c.dangerSoft else c.surface) {
            val tint = if (muted) c.danger else c.text
            Icon(
                PuIcons.Mic, null,
                Modifier.size(24.dp).drawWithContent {
                    drawContent()
                    if (muted) {
                        val slash = Offset(9.dp.toPx(), 9.dp.toPx())
                        drawLine(tint, center - slash, center + slash, 2.dp.toPx(), StrokeCap.Round)
                    }
                },
                tint = tint,
            )
        }
        DockButton(tr("Type", "입력"), labels, onKeyboard, fill = if (typing) c.primary else c.surface) {
            Icon(keyboardIcon, null, Modifier.size(24.dp), tint = if (typing) c.onPrimary else if (onKeyboard == null) c.radioOff else c.text)
        }
        DockButton(tr("End", "종료"), labels, onEnd, fill = if (c.dark) Color(0xFFD92D45) else c.danger) {
            Icon(PuIcons.Close, null, Modifier.size(24.dp), tint = Color.White)
        }
    }
}

@Composable
private fun DockButton(label: String, showLabel: Boolean, onClick: (() -> Unit)?, fill: Color, icon: @Composable () -> Unit) {
    Column(
        Modifier.widthIn(min = 72.dp).clip(RoundedCornerShape(20.dp))
            .clickable(enabled = onClick != null, role = Role.Button) { onClick?.invoke() }
            .semantics(mergeDescendants = true) { contentDescription = label }
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(60.dp).background(fill, CircleShape), contentAlignment = Alignment.Center) { icon() }
        if (showLabel) {
            Text(
                label, Modifier.clearAndSetSemantics {}, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium,
                color = if (onClick != null) pu.text2 else pu.textSub,
            )
        }
    }
}
