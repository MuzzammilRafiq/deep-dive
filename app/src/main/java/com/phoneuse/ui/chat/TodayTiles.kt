package com.phoneuse.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.i18n.tr
import com.phoneuse.today.TodaySummary
import com.phoneuse.today.TodayTile
import com.phoneuse.ui.theme.MonoStyle
import com.phoneuse.ui.theme.pu
import com.phoneuse.understand.Money
import com.phoneuse.understand.ParcelStage
import java.time.Instant
import java.time.ZoneId

/** What tapping a tile does: the parcel question, the digest screen, or an event's card conversation. */
class TodayTileActions(
    val onParcel: () -> Unit = {},
    val onDigest: () -> Unit = {},
    val onEvent: (TodayTile.Events.Item) -> Unit = {},
)

internal val todayWidgetRowHeight: Dp
    @Composable get() = 112.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)

/** The picker and the board show the same content at the same grid size. */
@Composable
internal fun TodayTileFace(
    tile: TodayTile, actions: TodayTileActions?, width: Int, height: Int, modifier: Modifier = Modifier,
) {
    when (tile) {
        is TodayTile.Parcels -> ParcelTile(tile, height, actions?.onParcel, modifier)
        is TodayTile.Alarm -> AlarmTile(tile, height, modifier)
        is TodayTile.Notifications -> NotificationTile(tile, actions?.onDigest, modifier)
        is TodayTile.Events -> EventsTile(tile, width, height, actions?.onEvent, modifier)
        is TodayTile.Spending -> SpendingTile(tile, width, height, modifier)
    }
}

@Composable
private fun ParcelTile(t: TodayTile.Parcels, height: Int, onClick: (() -> Unit)?, modifier: Modifier) {
    val c = pu
    Tile(modifier, onClick, tr("Ask where my parcel is", "택배 어디쯤 왔는지 묻기")) {
        Row(Modifier.fillMaxWidth()) {
            TileLabel(tr("Parcels", "택배"), Modifier.weight(1f))
            Text(tr("${t.count}", "${t.count}개"), style = MonoStyle, fontSize = 12.5.sp, lineHeight = 16.sp, color = c.textSub)
        }
        Text(t.line, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, color = c.text,
            maxLines = if (height > 1) 3 else 2, overflow = TextOverflow.Ellipsis)
        val current = BAR_STAGES.indexOf(t.stage).takeIf { it >= 0 } ?: if (t.stage == ParcelStage.PICKUP_READY) BAR_STAGES.lastIndex else -1
        if (current >= 0) {
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                BAR_STAGES.indices.forEach { i ->
                    val color = when {
                        i < current -> c.primary
                        i == current -> if (i == BAR_STAGES.lastIndex) c.primary else c.accent
                        else -> c.line
                    }
                    Box(Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp)).background(color))
                }
            }
        }
    }
}

@Composable
private fun AlarmTile(t: TodayTile.Alarm, height: Int, modifier: Modifier) {
    Tile(modifier) {
        TileLabel(tr("Alarm", "알람"))
        BigNumber(t.time)
        Text(t.label, fontSize = 12.5.sp, lineHeight = 16.sp, color = pu.textSub,
            maxLines = if (height > 1) 2 else 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun NotificationTile(t: TodayTile.Notifications, onClick: (() -> Unit)?, modifier: Modifier) {
    val c = pu
    Tile(modifier, onClick, tr("Open notification summary", "알림 요약 열기")) {
        TileLabel(tr("Unread alerts", "안 읽은 알림"))
        BigNumber("${t.unread}")
        Text(
            if (t.reply > 0) tr("${t.reply} need${if (t.reply == 1) "s" else ""} reply →", "답장 필요 ${t.reply}개 →") else tr("View grouped →", "묶어서 보기 →"),
            fontSize = 12.5.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontWeight = if (t.reply > 0) FontWeight.SemiBold else FontWeight.Normal,
            color = if (t.reply > 0) c.accentText else c.textSub,
        )
    }
}

// A half-width tile is also the wide home's default. Keep both events independently tappable there.
internal fun TodayTile.Events.featuredEvent(width: Int, height: Int) =
    if (width == 2 && height == 1) items.singleOrNull() else null

@Composable
private fun EventsTile(
    t: TodayTile.Events, width: Int, height: Int, onEvent: ((TodayTile.Events.Item) -> Unit)?, modifier: Modifier,
) {
    val c = pu
    val next = t.featuredEvent(width, height)
    val openLabel = tr("View event", "일정 보기")
    if (next != null) {
        Tile(modifier, onEvent?.let { open -> { open(next) } }, openLabel) {
            TileLabel(tr("Next event", "다음 일정"))
            BigNumber(next.time)
            Text(next.title, fontSize = 14.sp, lineHeight = 18.sp, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        Tile(modifier, gap = 0) {
            TileLabel(tr("Upcoming", "남은 일정"), Modifier.padding(bottom = 4.dp))
            for (item in t.items) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(c.lineSoft))
                Row(
                    Modifier.fillMaxWidth()
                        .then(if (onEvent == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = openLabel) { onEvent(item) })
                        .padding(vertical = if (height > 1) 12.dp else 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(item.time, style = MonoStyle, fontSize = 14.sp, lineHeight = 18.sp, color = c.textSub, maxLines = 1)
                    Text(item.title, fontSize = 14.sp, lineHeight = 18.sp, color = c.text,
                        maxLines = if (height > 1) 3 else 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun SpendingTile(t: TodayTile.Spending, width: Int, height: Int, modifier: Modifier) {
    val c = pu
    Tile(modifier) {
        TileLabel(t.label, maxLines = 2)
        BigNumber(Money.format(t.total, t.currency), maxSize = if (width == 2) 24 else 30)
        val details = buildList {
            t.since?.let {
                val d = Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate()
                add(tr("Since %d/%d".format(d.monthValue, d.dayOfMonth), "%d월 %d일부터".format(d.monthValue, d.dayOfMonth)))
            }
            t.diff?.let {
                val change = TodaySummary.signed(it, t.currency)
                add(tr("$change vs last month", "지난달보다 $change"))
            }
            if (t.refunds > 0) add(tr("Refunds ${Money.format(t.refunds, t.currency)}", "환불 ${Money.format(t.refunds, t.currency)}"))
            if (t.pending > 0) add(tr("Sorting ${t.pending}", "${t.pending}개 정리 중"))
        }
        val visibleDetails = when {
            height > 1 -> details
            width > 2 && details.isNotEmpty() -> listOf(details.joinToString(" · "))
            else -> details.take(1)
        }
        for (detail in visibleDetails) {
            Text(detail, fontSize = 12.5.sp, lineHeight = 16.sp, color = c.textSub,
                maxLines = if (height > 1) 2 else 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private val BAR_STAGES = listOf(ParcelStage.RECEIVED, ParcelStage.IN_TRANSIT, ParcelStage.OUT_FOR_DELIVERY, ParcelStage.DELIVERED)

@Composable
private fun TileLabel(text: String, modifier: Modifier = Modifier, maxLines: Int = 1) {
    Text(text, modifier, fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis, color = pu.textSub)
}

@Composable
private fun BigNumber(text: String, maxSize: Int = 30) {
    BasicText(
        text, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
        style = MonoStyle.copy(color = pu.text, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.8).sp),
        autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = maxSize.sp, stepSize = 1.sp),
    )
}

@Composable
private fun Tile(
    modifier: Modifier, onClick: (() -> Unit)? = null, clickLabel: String? = null, gap: Int = 4,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = pu
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier.clip(shape).background(c.surface).border(1.dp, c.line, shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = clickLabel, onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(gap.dp),
        content = content,
    )
}
