package com.phoneuse.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.log.logTaps
import com.phoneuse.R
import com.phoneuse.i18n.tr
import com.phoneuse.today.TodayKind
import com.phoneuse.today.TodayLayout
import com.phoneuse.today.TodayTile
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.PuButton
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu
import com.phoneuse.understand.ParcelStage

internal fun TodayKind.displayName(): String = when (this) {
    TodayKind.EVENTS -> tr("Events", "일정")
    TodayKind.ALARM -> tr("Alarm", "알람")
    TodayKind.PARCELS -> tr("Parcels", "택배")
    TodayKind.NOTIFICATIONS -> tr("Notifications", "알림")
    TodayKind.SPENDING -> tr("Spending this month", "이번 달 지출")
}

private val pickerKinds = listOf(TodayKind.EVENTS, TodayKind.ALARM, TodayKind.NOTIFICATIONS, TodayKind.PARCELS, TodayKind.SPENDING)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TodayWidgetPicker(layout: TodayLayout, onDismiss: () -> Unit, onPick: (TodayKind, Int) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf<TodayKind?>(TodayKind.EVENTS) }
    val matches = pickerKinds.filter { kind ->
        val aliases = when (kind) {
            TodayKind.EVENTS -> tr("calendar agenda schedule", "달력 캘린더 약속")
            TodayKind.ALARM -> tr("clock wake", "시계 기상")
            TodayKind.NOTIFICATIONS -> tr("alerts unread replies", "읽지 않음 답장")
            TodayKind.PARCELS -> tr("delivery packages tracking", "배송 운송장")
            TodayKind.SPENDING -> tr("money budget expenses", "결제 소비 예산")
        }
        (kind.displayName() + " " + aliases).contains(query.trim(), ignoreCase = true)
    }
    ModalBottomSheet(
        modifier = Modifier.logTaps("sheet"),
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = pu.bg,
        scrimColor = pu.scrim,
    ) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr("Widgets", "위젯"), Modifier.weight(1f).semantics { heading() },
                    fontSize = 24.sp, fontWeight = FontWeight.Bold, color = pu.text,
                )
                IconBtn(PuIcons.Close, tr("Close widget picker", "위젯 선택 닫기"), onDismiss)
            }
            OutlinedTextField(
                value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(),
                label = { Text(tr("Search widgets", "위젯 검색")) },
                leadingIcon = { Icon(PuIcons.Search, null, Modifier.size(20.dp)) },
                singleLine = true, shape = RoundedCornerShape(24.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            )
            if (matches.isEmpty()) {
                Text(tr("No matching widgets.", "일치하는 위젯이 없어요."), color = pu.textSub)
            } else {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(pu.surface)) {
                    for ((index, kind) in matches.withIndex()) {
                        key(kind) {
                            if (index > 0) HorizontalDivider(color = pu.lineSoft)
                            val open = expanded == kind
                            KindRow(kind, open) {
                                expanded = if (open) null else kind
                                keyboard?.hide()
                            }
                            if (open) {
                                WidgetPreview(kind, layout) { width ->
                                    onPick(kind, width)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KindRow(kind: TodayKind, open: Boolean, onClick: () -> Unit) {
    val icon = when (kind) {
        TodayKind.EVENTS -> PuIcons.Calendar
        TodayKind.ALARM -> ImageVector.vectorResource(R.drawable.ic_widget_clock)
        TodayKind.PARCELS -> PuIcons.Route
        TodayKind.NOTIFICATIONS -> ImageVector.vectorResource(R.drawable.ic_widget_bell)
        TodayKind.SPENDING -> PuIcons.Card
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick)
            .semantics { stateDescription = if (open) tr("Expanded", "펼쳐짐") else tr("Collapsed", "접힘") }
            .padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(34.dp).background(pu.chip, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(20.dp), tint = pu.textSub)
        }
        Text(kind.displayName(), Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = pu.text)
        Icon(if (open) PuIcons.ChevronUp else PuIcons.ChevronDown, null, Modifier.size(16.dp), tint = pu.textSub)
    }
}

@Composable
private fun WidgetPreview(kind: TodayKind, layout: TodayLayout, onPick: (Int) -> Unit) {
    val placed = layout.slots.firstOrNull { it.kind == kind }
    val preferred = when (kind) {
        TodayKind.EVENTS, TodayKind.PARCELS, TodayKind.SPENDING -> 4
        else -> 2
    }
    val availableWidth = remember(kind, layout) {
        placed?.width ?: (preferred downTo 2).firstOrNull { layout.put(kind, it) != layout }
    }
    val width = availableWidth ?: preferred
    val label = when {
        placed != null -> tr("View on Today", "오늘에서 보기")
        availableWidth == null -> tr("No space", "공간 없음")
        else -> tr("Add to Today", "오늘에 추가")
    }
    Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(
            Modifier.fillMaxWidth().background(pu.sunken, RoundedCornerShape(14.dp)).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(tr("Sample · $width × 1", "예시 · $width × 1"), fontSize = 12.sp, color = pu.textSub)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                TodayTileFace(
                    sampleTile(kind), actions = null, width = width, height = 1,
                    modifier = Modifier.fillMaxWidth(width.toFloat() / TodayLayout.COLUMNS).height(todayWidgetRowHeight),
                )
            }
        }
        PuButton(label, { onPick(width) }, Modifier.fillMaxWidth(), enabled = availableWidth != null, fontSize = 14)
    }
}

/** Static examples keep the picker useful before a widget has data, including when permission is missing. */
private fun sampleTile(kind: TodayKind): TodayTile = when (kind) {
    TodayKind.ALARM -> TodayTile.Alarm(tr("Tomorrow morning", "내일 아침"), "07:00")
    TodayKind.PARCELS -> TodayTile.Parcels(1, tr("UPS · Out for delivery", "CJ대한통운 · 배송 출발"), ParcelStage.OUT_FOR_DELIVERY)
    TodayKind.NOTIFICATIONS -> TodayTile.Notifications(unread = 6, reply = 1)
    TodayKind.EVENTS -> TodayTile.Events(
        listOf(
            TodayTile.Events.Item("14:30", tr("Design review", "디자인 검토"), 0L),
            TodayTile.Events.Item("17:00", tr("Pick up groceries", "장보기"), 0L),
        ),
    )
    TodayKind.SPENDING -> TodayTile.Spending(kind.displayName(), total = 28450L, currency = "USD", diff = -1820L)
}
