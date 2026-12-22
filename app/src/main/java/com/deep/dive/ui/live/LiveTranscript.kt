package com.deep.dive.ui.live

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.deep.dive.i18n.tr
import com.deep.dive.live.LiveTranscriptLine
import com.deep.dive.overlay.rememberSteppedPulse
import com.deep.dive.ui.theme.pu

/** What the transcript shows as one block: something said, or the steps taken in a row between two things said. */
internal sealed interface TranscriptBlock {
    val id: String

    data class Said(val line: LiveTranscriptLine) : TranscriptBlock {
        override val id get() = line.id
    }

    data class Steps(val lines: List<LiveTranscriptLine>) : TranscriptBlock {
        override val id get() = "steps-${lines.first().id}"
    }
}

internal fun transcriptBlocks(lines: List<LiveTranscriptLine>): List<TranscriptBlock> = buildList {
    var steps = mutableListOf<LiveTranscriptLine>()
    fun close() {
        if (steps.isNotEmpty()) add(TranscriptBlock.Steps(steps))
        steps = mutableListOf()
    }
    for (line in lines) {
        if (line.role == LiveTranscriptLine.Role.TOOL) {
            steps += line
        } else {
            close()
            add(TranscriptBlock.Said(line))
        }
    }
    close()
}

/** Steps kept in view when a block has many; the rest open with a tap. */
private const val STEPS_SHOWN = 3

/** [working]: the newest step is still under way. */
@Composable
internal fun Transcript(lines: List<LiveTranscriptLine>, working: Boolean, modifier: Modifier) {
    val listState = rememberLazyListState()
    val blocks = remember(lines) { transcriptBlocks(lines).asReversed() }
    // Keep pinned to newest speech on line additions without relaunching on every streaming word delta.
    LaunchedEffect(lines.size, lines.lastOrNull()?.id) {
        if (listState.firstVisibleItemIndex <= 1) listState.scrollToItem(0)
    }
    val newest = lines.lastOrNull()?.id
    LazyColumn(
        modifier.fillMaxWidth(), state = listState, reverseLayout = true,
        contentPadding = PaddingValues(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.Bottom),
    ) {
        items(blocks, key = { it.id }) { block ->
            when (block) {
                is TranscriptBlock.Said -> SaidLine(block.line)
                is TranscriptBlock.Steps -> StepLines(block.lines, runningId = newest.takeIf { working })
            }
        }
    }
}

@Composable
private fun SaidLine(line: LiveTranscriptLine) {
    val c = pu
    when (line.role) {
        LiveTranscriptLine.Role.USER -> Box(Modifier.fillMaxWidth().padding(start = 48.dp), contentAlignment = Alignment.CenterEnd) {
            Text(
                line.text,
                Modifier.background(c.bubble, CardShape).padding(horizontal = 12.dp, vertical = 8.dp),
                color = c.text, fontSize = 16.sp, lineHeight = 23.sp,
            )
        }
        LiveTranscriptLine.Role.SYSTEM -> Text(
            line.text, Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = c.textSub, fontSize = 13.sp, lineHeight = 18.sp,
        )
        else -> Text(line.text, Modifier.padding(end = 32.dp), color = c.text, fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun StepLines(lines: List<LiveTranscriptLine>, runningId: String?) {
    val c = pu
    var open by rememberSaveable(lines.first().id) { mutableStateOf(false) }
    // One hidden step would take the line its "show" needs.
    val hidden = if (open || lines.size <= STEPS_SHOWN + 1) 0 else lines.size - STEPS_SHOWN
    Column(Modifier.padding(end = 32.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (hidden > 0) {
            Box(
                Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { open = true }.heightIn(min = 40.dp)
                    .padding(end = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(tr("Show $hidden earlier steps", "이전 단계 ${hidden}개 보기"), Modifier.padding(start = 19.dp), fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, color = c.text2)
            }
        }
        for (line in lines.drop(hidden)) {
            val running = line.id == runningId
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StepDot(running, Modifier.alignBy { it.measuredHeight })
                Text(line.text, Modifier.alignByBaseline(), fontSize = 14.sp, lineHeight = 20.sp, color = if (running) c.text else c.textSub)
            }
        }
    }
}

@Composable
private fun StepDot(running: Boolean, modifier: Modifier) {
    val c = pu
    val pulse = rememberSteppedPulse(running, 10, rest = 1f)
    // Sits on the first line of its text, whatever the text size.
    Box(modifier.padding(bottom = 2.dp)) {
        Box(
            Modifier.size(7.dp).graphicsLayer { alpha = 0.35f + 0.65f * pulse.floatValue }
                .background(if (running) c.accent else c.inputBorder, CircleShape),
        )
    }
}
