package com.deep.dive.overlay

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.deep.dive.i18n.tr
import com.deep.dive.ui.theme.ButtonKind
import com.deep.dive.ui.theme.PuButton
import com.deep.dive.ui.theme.PuIcons
import com.deep.dive.ui.theme.StopCircle
import com.deep.dive.ui.theme.pu

/** Two 48dp rows (the reason, then the actions) and the bar's padding. Placement reserves this much. */
internal const val HANDOFF_BAR_COLLAPSED_DP = 104

/** Shows the handoff reason in one line until the user expands it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HandoffBar(
    card: DockCard.HandOff,
    availableSize: IntSize?,
    onMove: () -> Unit,
    onDone: () -> Unit,
    onStop: () -> Unit,
) {
    val c = pu
    val shape = RoundedCornerShape(12.dp)
    var expanded by remember(card.id) { mutableStateOf(false) }
    // TalkBack repeats a live region whenever it changes, so the reason stops being one once the user opens it.
    var opened by remember(card.id) { mutableStateOf(false) }
    val panelScroll = key(card.id) { rememberScrollState() }
    var actionsHeight by remember { mutableIntStateOf(0) }
    var reasonHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    // Keep one action reachable even when the IME occupies the entire display.
    val maxWidth = with(density) { availableSize?.width?.toDp()?.coerceIn(56.dp, 400.dp) ?: 400.dp }
    val maxHeight = with(density) { availableSize?.height?.toDp()?.coerceAtLeast(56.dp) ?: 400.dp }
    val reasonRoom = with(density) { maxHeight - actionsHeight.toDp() - 8.dp }
    // Both rows stay in view while collapsed, so Stop and Done are never cut off where the bar is given less room.
    val collapsedHeight = with(density) { (reasonHeight + actionsHeight).toDp() } + 8.dp

    Column(
        Modifier
            .widthIn(max = maxWidth)
            .heightIn(max = maxOf(maxHeight, collapsedHeight))
            .clip(shape)
            .background(c.surface)
            .border(1.dp, c.line, shape)
            .padding(4.dp)
            .verticalScroll(panelScroll),
    ) {
        key(card.id) {
            // Only the reason is live, and only until the user first opens it. Moving the bar does not repeat it.
            val toggleLabel = if (expanded) tr("Hide handoff instructions", "직접 조작 안내 접기")
                else tr("Show handoff instructions", "직접 조작 안내 펼치기")
            Row(
                Modifier
                    .onSizeChanged { if (!expanded) reasonHeight = it.height }
                    .heightIn(min = 48.dp)
                    .clip(shape)
                    .clickable(role = Role.Button, onClickLabel = toggleLabel) {
                        opened = true
                        expanded = !expanded
                    }
                    .semantics {
                        contentDescription = card.reason
                        if (!opened) liveRegion = LiveRegionMode.Polite
                    }
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(PuIcons.Lock, null, Modifier.size(20.dp), tint = c.secure)
                // Where both rows fit, only the reason scrolls. Otherwise the whole bar can scroll.
                val instructions = if (expanded && reasonRoom >= 48.dp) {
                    Modifier.heightIn(max = minOf(reasonRoom, 144.dp)).verticalScroll(rememberScrollState())
                } else Modifier
                Text(
                    card.reason,
                    Modifier.weight(1f, fill = false).then(instructions).clearAndSetSemantics {},
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                    color = c.text2, fontSize = 14.sp, lineHeight = 20.sp,
                )
                Icon(if (expanded) PuIcons.ChevronUp else PuIcons.ChevronDown, null, Modifier.size(14.dp), tint = c.textSub)
            }
        }
        FlowRow(
            modifier = Modifier.onSizeChanged { actionsHeight = it.height },
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PuButton(
                tr("Move", "이동"),
                onClick = {
                    expanded = false
                    onMove()
                },
                modifier = Modifier.semantics {
                    onClick(label = tr("Move panel to the opposite edge", "패널을 반대쪽 가장자리로 이동"), action = null)
                },
                kind = ButtonKind.OUTLINE, fontSize = 14,
            )
            PuButton(tr("Done, continue", "완료, 이어서 해줘"), onDone, fontSize = 14, maxLines = Int.MAX_VALUE)
            StopCircle(onStop, Modifier.size(48.dp))
        }
    }
}
