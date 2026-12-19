package com.phoneuse.chat

import org.junit.Assert.*
import org.junit.Test

class RunDiagnosticsTest {
    @Test fun exportIsScopedAndMasked() {
        val step = StepLog("typed secret", "result secret", diagnostic = toolSummary("type_text", """{"index":3,"text":"secret"}"""))
        val request = ChatMessage(2, 3, MessageRole.USER, "request secret", emptyList(), 1)
        val reply = ChatMessage(3, 3, MessageRole.ASSISTANT, "answer secret", listOf(step), 2,
            extras = ReplyExtras(webSearches = 1, searchDetails = listOf(SearchDetail(listOf("query secret")))))
        val all = listOf(request.copy(id = 1, text = "unrelated"), request, reply)
        val masked = runReport(all, reply, false)
        assertFalse(masked.contains("secret"))
        assertTrue(masked.contains("type_text(index=3, text=***)"))
        val full = runReport(all, reply, true)
        assertTrue(full.contains("1. typed secret"))
        assertTrue(full.contains("query secret"))
        assertFalse(full.contains("unrelated"))
        assertFalse(runReport(listOf(request.copy(conversationId = 55), reply), reply, true).contains("request secret"))
        assertEquals(listOf(step), StepsCodec.decode(StepsCodec.encode(listOf(step))))
    }
}
