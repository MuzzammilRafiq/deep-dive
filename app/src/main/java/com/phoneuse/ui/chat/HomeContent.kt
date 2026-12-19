package com.phoneuse.ui.chat

import androidx.activity.compose.BackHandler
import com.phoneuse.i18n.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.chat.Conversation
import com.phoneuse.proactive.NudgeAction
import com.phoneuse.proactive.NudgeLog
import com.phoneuse.proactive.SentNudge
import com.phoneuse.today.TodayTile
import com.phoneuse.today.TodayKind
import com.phoneuse.today.TodayLayout
import com.phoneuse.ui.home.NudgeCards
import com.phoneuse.ui.theme.MonoStyle
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.ButtonKind
import com.phoneuse.ui.theme.PuButton
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.delay
import java.time.ZoneId

/** A home quick action: tapping it puts [prompt] into the input. */
data class QuickAction(
    val label: String,
    val prompt: String,
    val icon: () -> ImageVector,
    val accent: Boolean = false,
    /** Board UnfoldedHome's one-row label. */
    val short: String = label,
)

val QUICK_ACTIONS get() = listOf(
    QuickAction(tr("Find nearby", "근처 찾기"), tr("Find a pharmacy that's open nearby", "근처에 문 연 약국 찾아줘"), { PuIcons.Pin }, accent = true, short = tr("Nearby", "근처")),
    QuickAction(tr("When to go?", "언제 나가?"), tr("I'm meeting at Gangnam Station at 7. When should I leave?", "7시에 강남역 약속인데 언제 나가야 돼?"), { PuIcons.Route }, short = tr("Directions", "길찾기")),
    QuickAction(tr("Find photos", "사진 찾기"), tr("Sort today's photos into folders by date", "오늘 찍은 사진 날짜별 폴더로 정리해줘"), { PuIcons.Photo }, short = tr("Photos", "사진")),
    QuickAction(tr("Sum up alerts", "알림 요약"), tr("Summarize my unread notifications", "안 읽은 알림 요약해줘"), { PuIcons.Lines }, short = tr("Alerts", "알림")),
    QuickAction(tr("Add event", "일정 넣기"), tr("Add a dentist appointment tomorrow at 3 PM", "내일 오후 3시 치과 일정 넣어줘"), { PuIcons.Calendar }, short = tr("Events", "일정")),
    QuickAction(tr("Tidy files", "파일 정리"), tr("Tidy up my Downloads folder", "다운로드 폴더 정리해줘"), { PuIcons.Folder }, short = tr("Files", "파일")),
)

/** From this width the home takes board UnfoldedHome's layout (the unfolded two-pane chat column). */
private val WIDE_HOME = 520.dp

/** A new chat, prompt suggestions and the editable Today board. */
@Composable
fun HomeContent(
    savedLayout: TodayLayout?,
    layoutReady: Boolean,
    onLayoutChange: (TodayLayout, (TodayLayout) -> TodayLayout) -> Unit,
    editing: Boolean,
    onEditingChange: (Boolean) -> Unit,
    latest: Conversation?,
    onQuickAction: (QuickAction) -> Unit,
    onContinue: (Long) -> Unit,
    modifier: Modifier = Modifier,
    /** Live content for the tiles in the layout. Placed tiles can also display an empty state. */
    tiles: List<TodayTile> = emptyList(),
    tileActions: TodayTileActions = TodayTileActions(),
    /** The nudge log ("알아서 챙기기"); the pending, unexpired ones show as cards above the tiles. */
    nudgeLog: List<SentNudge> = emptyList(),
    onNudgeAction: (SentNudge, NudgeAction) -> Unit = { _, _ -> },
    onNudgeClose: (SentNudge) -> Unit = {},
) {
    val c = pu
    val zone = remember { ZoneId.systemDefault() }
    var picker by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<TodayKind?>(null) }
    var revealKind by remember { mutableStateOf<TodayKind?>(null) }
    fun edit(kind: TodayKind?) {
        if (!layoutReady) return
        selected = kind
        onEditingChange(true)
    }
    fun done() {
        selected = null
        revealKind = null
        onEditingChange(false)
    }
    BackHandler(enabled = editing && !picker, onBack = ::done)
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(60_000L - value % 60_000L)
        }
    }
    BoxWithConstraints(modifier) {
        val wide = maxWidth >= WIDE_HOME
        val initial = remember(wide) { TodayLayout.default(wide) }
        val layout = savedLayout ?: initial
        val scroll = rememberScrollState()
        var expanded by rememberSaveable { mutableStateOf(wide) }
        if (picker && layoutReady) {
            TodayWidgetPicker(layout, onDismiss = { picker = false }) { kind, width ->
                picker = false
                if (layout.slots.none { it.kind == kind }) {
                    onLayoutChange(initial) { current ->
                        if (current.slots.any { it.kind == kind }) current else current.put(kind, width)
                    }
                }
                expanded = true
                edit(kind)
                revealKind = kind
            }
        }

        // Keep the same board and scroll container under the finger as a hold enters editing.
        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .weight(1f).fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(if (wide) 18.dp else 22.dp),
            ) content@{
                HomeGreeting(wide, enabled = !editing, onQuickAction = onQuickAction)
                val nudges = remember(nudgeLog, now) { NudgeLog.active(nudgeLog, now) }
                if (nudges.isNotEmpty()) NudgeCards(nudges, now, onNudgeAction, onNudgeClose)

                val date = homeDateLine(now, zone)
                if (expanded || editing) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            TodayHomeHeader(
                                date = date, editing = editing, ready = layoutReady,
                                onEdit = { edit(null) }, onAdd = { picker = true },
                            )
                        }
                        if (!editing) IconBtn(PuIcons.ChevronUp, tr("Collapse Today", "오늘 접기"), { expanded = false })
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                            .clickable(role = Role.Button, onClickLabel = tr("Expand Today", "오늘 펼치기")) { expanded = true }
                            .heightIn(min = 60.dp).padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(PuIcons.Calendar, null, tint = c.text2, modifier = Modifier.size(20.dp))
                        Text(tr("Today", "오늘 챙길 것"), fontWeight = FontWeight.SemiBold, color = c.text)
                        Text(date, Modifier.weight(1f), fontSize = 13.sp, color = c.textSub, textAlign = TextAlign.End)
                        Icon(PuIcons.ChevronDown, null, tint = c.textSub, modifier = Modifier.size(16.dp))
                    }
                }
                if (layoutReady && expanded && layout.slots.isEmpty() && !editing) {
                    PuButton(tr("Add your first widget", "첫 위젯 추가"), { picker = true }, Modifier.fillMaxWidth(), kind = ButtonKind.OUTLINE)
                } else if (layoutReady && (expanded || editing)) {
                    TodayWidgetBoard(
                        tiles = tiles, actions = tileActions, layout = layout, scrollState = scroll,
                        editing = editing, selected = selected,
                        onSelect = { selected = it }, onStartEditing = ::edit,
                        onPlace = { before, after ->
                            onLayoutChange(initial) { it.applyPlacement(before, after) }
                        },
                        revealKind = revealKind, onRevealed = { revealKind = null },
                    )
                }

                if (editing) return@content
                if (latest != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(c.surface)
                            .clickable(role = Role.Button) { onContinue(latest.id) }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            buildAnnotatedString {
                                withStyle(androidx.compose.ui.text.SpanStyle(color = c.textSub)) { append(tr("Continue · ", "이어서 · ")) }
                                append(latest.title.ifBlank { tr("New chat", "새 대화") })
                            },
                            Modifier.weight(1f).padding(end = 10.dp),
                            fontSize = 14.sp,
                            color = c.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(relativeDay(latest.updatedAt, now, zone), style = MonoStyle, fontSize = 12.5.sp, color = c.textSub)
                    }
                }
            }
            if (editing && layoutReady) {
                TodayEditorFooter(
                    selected = selected,
                    onRemove = { kind ->
                        onLayoutChange(initial) { it.remove(kind) }
                        selected = null
                    },
                    onAdd = { picker = true },
                    onDone = ::done,
                )
            }
        }
    }
}

@Composable
private fun HomeGreeting(wide: Boolean, enabled: Boolean, onQuickAction: (QuickAction) -> Unit) {
    val c = pu
    Column(
        Modifier.fillMaxWidth().padding(top = if (wide) 16.dp else 64.dp, bottom = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            VdBadge()
            Text(tr("Phone assistant", "휴대폰 도우미"), fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.textSub)
        }
        Text(
            tr("How can I help?", "무엇을 도와드릴까요?"),
            Modifier.padding(top = 16.dp, bottom = 26.dp),
            fontSize = 32.sp, lineHeight = 40.sp, letterSpacing = (-1).sp,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, color = c.text,
        )
        // Two rows share a scroll position so the final pair remains available on narrow screens.
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // At phone widths, reveal the next pair's icons as a scroll hint.
            val chipWidth = if (maxWidth >= 478.dp) (maxWidth - 16.dp) / 3
                else ((maxWidth - 54.dp) / 2).coerceAtLeast(154.dp)
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (pair in QUICK_ACTIONS.chunked(2)) {
                    Column(Modifier.width(chipWidth), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (qa in pair) {
                            Row(
                                Modifier.fillMaxWidth().clip(CircleShape).background(c.surface)
                                    .border(1.dp, c.line, CircleShape)
                                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = tr("Put an example in the input", "입력창에 예시 넣기")) {
                                        onQuickAction(qa)
                                    }
                                    .heightIn(min = 50.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(qa.icon(), null, tint = if (qa.accent) c.accent else c.text2, modifier = Modifier.size(18.dp))
                                Text(qa.label, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium, color = c.text)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun VdBadge() {
    Box(
        Modifier.clip(RoundedCornerShape(12.dp)).background(pu.primary)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("VD", fontSize = 17.sp, lineHeight = 21.sp, letterSpacing = (-0.7).sp, fontWeight = FontWeight.Bold, color = pu.onPrimary)
    }
}
