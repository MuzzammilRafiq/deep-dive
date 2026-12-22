package com.deep.dive.ui.live

import com.deep.dive.live.LiveTranscriptLine
import com.deep.dive.live.LiveTranscriptLine.Role
import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptBlocksTest {
    private fun line(id: String, role: Role) = LiveTranscriptLine(id, role, id, 0)

    private fun shape(vararg lines: LiveTranscriptLine) = transcriptBlocks(lines.toList()).map {
        when (it) {
            is TranscriptBlock.Said -> it.line.id
            is TranscriptBlock.Steps -> it.lines.joinToString("+") { l -> l.id }
        }
    }

    @Test fun stepsInARowAreOneBlock() = assertEquals(
        listOf("ask", "s1+s2", "answer", "s3"),
        shape(line("ask", Role.USER), line("s1", Role.TOOL), line("s2", Role.TOOL), line("answer", Role.ASSISTANT), line("s3", Role.TOOL)),
    )

    @Test fun aBlockKeepsItsIdWhileItGrows() {
        val first = transcriptBlocks(listOf(line("s1", Role.TOOL)))
        val later = transcriptBlocks(listOf(line("s1", Role.TOOL), line("s2", Role.TOOL)))
        assertEquals(first.single().id, later.single().id)
    }

    @Test fun nothingSaidIsNoBlocks() = assertEquals(emptyList<String>(), shape())
}
