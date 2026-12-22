package com.deep.dive.ui.live

import com.deep.dive.overlay.LiveBubbleOverlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AskAndReplyTest {
    @Test fun twoShortAnswersShareARow() = assertTrue(answersFitOneRow(listOf("Sara Khan", "Sara from work")))

    @Test fun moreOrLongerAnswersGetALineEach() {
        assertFalse(answersFitOneRow(listOf("One", "Two", "Three")))
        assertFalse(answersFitOneRow(listOf("Yes", "Sara Ahmed, Lahore office")))
    }

    @Test fun anOpenQuestionHasNoRow() = assertFalse(answersFitOneRow(emptyList()))

    @Test fun aReplyStaysAsLongAsItTakesToRead() {
        assertEquals(4_000L, LiveBubbleOverlay.replyShownMs("Done"))
        assertEquals(8_000L, LiveBubbleOverlay.replyShownMs("a".repeat(100)))
        assertEquals(15_000L, LiveBubbleOverlay.replyShownMs("a".repeat(2_000)))
    }
}
