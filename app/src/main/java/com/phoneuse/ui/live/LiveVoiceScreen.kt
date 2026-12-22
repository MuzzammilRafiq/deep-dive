package com.phoneuse.ui.live

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.i18n.tr
import com.phoneuse.live.LiveStatus
import com.phoneuse.live.LiveTaskMode
import com.phoneuse.live.LiveTranscriptLine
import com.phoneuse.live.LiveUiState
import com.phoneuse.ui.theme.ButtonKind
import com.phoneuse.ui.theme.ButtonPair
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.MonoStyle
import com.phoneuse.ui.theme.PlexSans
import com.phoneuse.ui.theme.PuButton
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.Segmented
import com.phoneuse.ui.theme.SendCircle
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal fun LiveUiState.callDuration(nowMs: Long = System.currentTimeMillis()): String {
    val sec = if (connectedAtMs > 0L) ((nowMs - connectedAtMs) / 1000L).coerceAtLeast(0L).toInt() else elapsedSeconds
    return "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
}

internal fun LiveUiState.callStatus() = when (status) {
    LiveStatus.IDLE -> tr("Ready to talk", "대화 준비 완료")
    LiveStatus.CONNECTING -> tr("Connecting…", "연결 중…")
    LiveStatus.LISTENING -> if (muted) tr("Muted", "음소거됨") else tr("Listening", "듣고 있어요")
    LiveStatus.SPEAKING -> tr("Replying", "답변 중")
    LiveStatus.ERROR -> tr("Call unavailable", "통화할 수 없어요")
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
        val shortWindow = maxHeight < 380.dp
        val showHeader = !typing || maxHeight >= 210.dp
        val approvalHeight = (maxHeight - if (shortWindow) 140.dp else 190.dp).coerceIn(96.dp, 260.dp)
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxSize().padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (showHeader) {
                CallHeader(
                    active = state.active,
                    statusText = state.callStatus(),
                    connectedAtMs = state.connectedAtMs,
                    elapsedSeconds = state.elapsedSeconds,
                    taskMode = state.taskMode,
                    backendLabel = state.backendLabel,
                    showMode = !shortWindow,
                    onMinimize = onMinimize,
                    onOpenSettings = onOpenSettings,
                    onSelectTaskMode = onSelectTaskMode,
                )
            }
            if (!hasGeminiKey && !state.active) {
                MissingKey(onOpenSettings)
                return@Column
            }

            CallBody(state, micLevel, onStart, Modifier.weight(1f))

            state.error?.let { error ->
                Row(
                    Modifier.fillMaxWidth().background(c.dangerSoft, RoundedCornerShape(16.dp)).padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        error, Modifier.weight(1f).heightIn(max = 96.dp).verticalScroll(rememberScrollState()),
                        color = c.danger, fontSize = 14.sp, lineHeight = 20.sp,
                    )
                    PuButton(tr("Retry", "다시 시도"), onStart, kind = ButtonKind.OUTLINE, height = 44.dp)
                }
            }
            state.pendingApproval?.let {
                ApprovalCard(it, onAnswerApproval, Modifier.heightIn(max = approvalHeight))
            }
            if (state.active) {
                if (typing) {
                    CallInput(draft, { draft = it }) {
                        if (draft.isNotBlank()) {
                            onSendText(draft.trim())
                            draft = ""
                        }
                    }
                }
                CallDock(
                    state.muted, state.status == LiveStatus.SPEAKING, typing,
                    onToggleMute, onInterrupt, if (state.pendingApproval == null) ({ typing = !typing }) else null, onStop,
                )
            } else {
                PuButton(
                    tr("Start Live Call", "Live 통화 시작"), onStart,
                    Modifier.padding(vertical = 16.dp).widthIn(max = 360.dp).fillMaxWidth(), height = 56.dp, radius = 28.dp,
                )
            }
        }
    }
}

@Composable
private fun CallHeader(
    active: Boolean,
    statusText: String,
    connectedAtMs: Long,
    elapsedSeconds: Int,
    taskMode: LiveTaskMode,
    backendLabel: String,
    showMode: Boolean,
    onMinimize: () -> Unit,
    onOpenSettings: () -> Unit,
    onSelectTaskMode: (LiveTaskMode) -> Unit,
) {
    val c = pu
    Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        if (active) {
            IconBtn(PuIcons.ChevronDown, tr("Minimize call", "통화 최소화"), onMinimize)
        } else {
            Spacer(Modifier.width(44.dp))
        }
        Row(
            Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            if (active) Box(Modifier.size(7.dp).background(c.agentDot, CircleShape))
            Text(
                if (active && !showMode) statusText else "Gemini Live",
                Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.text,
            )
            CallClock(connectedAtMs, elapsedSeconds, c.textSub)
        }
        IconBtn(PuIcons.Gear, tr("Settings", "설정"), onOpenSettings)
    }
    if (!showMode) return
    val backend = backendLabel.ifBlank { tr("Backend", "선택한 AI") }
    val options = remember(backend) {
        listOf(
            LiveTaskMode.DIRECT to tr("Direct · Live", "직접 · Live"),
            LiveTaskMode.DELEGATE to tr("Delegate · $backend", "위임 · $backend"),
        )
    }
    Segmented(options, taskMode, onSelectTaskMode)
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
private fun CallBody(state: LiveUiState, micLevel: StateFlow<Float>, onStart: () -> Unit, modifier: Modifier) {
    val c = pu
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val constrained = maxHeight < 280.dp
        val showOrb = maxHeight >= 150.dp
        val compact = state.transcript.isNotEmpty() || maxHeight < 420.dp
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!constrained || state.transcript.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().then(if (state.transcript.isEmpty()) Modifier.weight(1f) else Modifier)
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (showOrb) VoiceOrb(state.status, state.muted, state.active, micLevel, compact, onStart)
                    Text(
                        state.callStatus(), fontSize = if (compact) 19.sp else 26.sp,
                        lineHeight = if (compact) 24.sp else 34.sp,
                        color = c.text, fontWeight = FontWeight.SemiBold,
                    )
                    if (state.status == LiveStatus.IDLE || state.status == LiveStatus.LISTENING) {
                        Text(
                            tr("Replies appear as text on screen", "답변은 화면에 텍스트로 표시돼요"),
                            Modifier.padding(top = 5.dp), color = c.textSub, textAlign = TextAlign.Center,
                            fontSize = 13.sp, lineHeight = 18.sp,
                        )
                    }
                    state.activity?.takeIf { it.isNotBlank() }?.let {
                        Text(
                            it, Modifier.padding(top = 8.dp).background(c.liveBg, RoundedCornerShape(14.dp))
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            fontSize = 13.sp, lineHeight = 18.sp, color = c.liveText,
                            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (state.transcript.isNotEmpty()) {
                Transcript(state.transcript, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun MissingKey(onOpenSettings: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Column(
            Modifier.fillMaxWidth().background(pu.surface, RoundedCornerShape(22.dp)).padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(PuIcons.Mic, null, Modifier.size(44.dp).background(pu.liveBg, CircleShape).padding(10.dp), tint = pu.liveText)
            Text(tr("Set up Gemini Live", "Gemini Live 설정"), fontSize = 20.sp, color = pu.text, fontWeight = FontWeight.SemiBold)
            Text(
                tr("Gemini Live needs a Gemini API key for voice calls, even when ChatGPT handles your phone tasks.",
                    "ChatGPT에 폰 작업을 맡겨도 Gemini Live 음성 통화에는 Gemini API 키가 필요해요."),
                color = pu.text2, fontSize = 15.sp, lineHeight = 22.sp,
            )
            PuButton(tr("Add Gemini API key in Settings", "설정에서 Gemini API 키 추가"), onOpenSettings, Modifier.fillMaxWidth(), maxLines = 2)
        }
    }
}

@Composable
private fun VoiceOrb(
    status: LiveStatus,
    muted: Boolean,
    active: Boolean,
    micLevel: StateFlow<Float>,
    compact: Boolean,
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
    Box(Modifier.size(if (compact) 108.dp else 244.dp).then(tap), contentAlignment = Alignment.Center) {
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
                Modifier.size(if (compact) 26.dp else 48.dp), tint = c.onPrimary,
            )
        }
    }
}

@Composable
private fun Transcript(lines: List<LiveTranscriptLine>, modifier: Modifier) {
    val listState = rememberLazyListState()
    val reversed = remember(lines) { lines.asReversed() }
    // Keep pinned to newest speech on line additions without relaunching on every streaming word delta.
    LaunchedEffect(lines.size, lines.lastOrNull()?.id) {
        if (listState.firstVisibleItemIndex <= 1) listState.scrollToItem(0)
    }
    LazyColumn(
        modifier.fillMaxWidth(), state = listState, reverseLayout = true,
        contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom),
    ) {
        items(reversed, key = { it.id }) { line ->
            when (line.role) {
                LiveTranscriptLine.Role.USER -> Box(Modifier.fillMaxWidth().padding(start = 36.dp), contentAlignment = Alignment.CenterEnd) {
                    Text(
                        line.text, Modifier.background(pu.bubble, RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        color = pu.text, fontSize = 15.sp, lineHeight = 22.sp,
                    )
                }
                LiveTranscriptLine.Role.ASSISTANT -> Column(Modifier.padding(end = 24.dp)) {
                    Text("Gemini", fontSize = 12.sp, lineHeight = 18.sp, color = pu.accentText, fontWeight = FontWeight.SemiBold)
                    Text(line.text, color = pu.text, fontSize = 16.sp, lineHeight = 23.sp)
                }
                LiveTranscriptLine.Role.TOOL -> Row(
                    Modifier.background(pu.surface, RoundedCornerShape(14.dp)).padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(PuIcons.Step, null, Modifier.size(14.dp), tint = pu.accentText)
                    Text(line.text, fontSize = 12.sp, lineHeight = 17.sp, color = pu.text2)
                }
                LiveTranscriptLine.Role.SYSTEM -> Text(
                    line.text, Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                    color = pu.textSub, fontSize = 13.sp, lineHeight = 18.sp,
                )
            }
        }
    }
}

@Composable
private fun ApprovalCard(question: String, onAnswer: (Boolean) -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).background(pu.liveBg, shape).border(1.dp, pu.liveBorder, shape)
            .padding(14.dp).semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            question,
            fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = pu.text,
        )
        Text(tr("Or say yes / no", "또는 예 / 아니요라고 말하세요"), color = pu.liveText, fontSize = 13.sp, lineHeight = 18.sp)
        ButtonPair {
            PuButton(tr("Deny", "거부"), { onAnswer(false) }, Modifier.weight(1f), kind = ButtonKind.OUTLINE)
            PuButton(tr("Approve", "승인"), { onAnswer(true) }, Modifier.weight(1f))
        }
    }
}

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

@Composable
private fun CallDock(
    muted: Boolean,
    replying: Boolean,
    typing: Boolean,
    onMute: () -> Unit,
    onInterrupt: () -> Unit,
    onKeyboard: (() -> Unit)?,
    onStop: () -> Unit,
) {
    val muteColor = pu.danger
    Row(
        Modifier.fillMaxWidth().padding(vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically,
    ) {
        IconBtn(
            PuIcons.Mic, if (muted) tr("Unmute", "음소거 해제") else tr("Mute", "음소거"), onMute,
            Modifier.size(52.dp).background(if (muted) pu.dangerSoft else pu.surface, CircleShape)
                .border(1.dp, if (muted) pu.danger else pu.line, CircleShape)
                .drawWithContent {
                    drawContent()
                    if (muted) {
                        val slash = Offset(10.dp.toPx(), 10.dp.toPx())
                        drawLine(muteColor, center - slash, center + slash, 2.dp.toPx(), StrokeCap.Round)
                    }
                },
            tint = if (muted) pu.danger else pu.text,
        )
        Box(
            Modifier.size(52.dp).clip(CircleShape).background(if (replying) pu.liveBg else pu.surface)
                .clickable(enabled = replying, role = Role.Button, onClick = onInterrupt)
                .semantics { contentDescription = tr("Stop reply", "답변 중지") },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(16.dp).background(if (replying) pu.liveText else pu.radioOff, RoundedCornerShape(4.dp)))
        }
        IconBtn(
            keyboardIcon, if (typing) tr("Hide keyboard", "키보드 숨기기") else tr("Keyboard", "키보드"), onKeyboard ?: {},
            Modifier.size(52.dp).background(if (typing) pu.primary else pu.surface, CircleShape),
            tint = if (typing) pu.onPrimary else if (onKeyboard == null) pu.radioOff else pu.text, enabled = onKeyboard != null,
        )
        PuButton(tr("End Call", "통화 종료"), onStop, kind = ButtonKind.DANGER, height = 52.dp, radius = 26.dp)
    }
}
