package com.phoneuse.ui.chat

import com.phoneuse.chat.ChatMessage
import com.phoneuse.chat.MessageRole
import org.junit.Assert.*
import org.junit.Test

class MessageRowsTest {
    private fun message(id: Long, role: MessageRole) = ChatMessage(id, 1, role, "same text", emptyList(), id)

    @Test fun savedAnswersKeepTheLiveKeyAndANewRequestHasItsOwnKey() {
        val request = message(1, MessageRole.USER)
        val answer = message(2, MessageRole.ASSISTANT)
        val pending = messageRows(listOf(request), live = true).first()
        assertNull(pending.message)
        // StateFlow delivery can briefly leave live=true after the answer was read.
        val saved = messageRows(listOf(request, answer), live = true)
        assertEquals(listOf(answer, request), saved.map { it.message })
        assertEquals(pending.key, saved.first().key)
        assertEquals(saved, messageRows(listOf(request, answer), live = false))

        val next = messageRows(listOf(request, answer, message(3, MessageRole.USER)), live = true)
        assertNotEquals(pending.key, next.first().key)
        assertEquals(pending.key, next[2].key)
    }

    @Test fun historicalAnswersWithoutAPairedRequestGetIndependentKeys() {
        val history = listOf(message(1, MessageRole.ASSISTANT), message(2, MessageRole.USER),
            message(3, MessageRole.ASSISTANT), message(4, MessageRole.ASSISTANT))
        val rows = messageRows(history, live = false)
        assertEquals(history.asReversed(), rows.map { it.message })
        assertEquals(history.size, rows.map { it.key }.distinct().size)
        assertEquals(messageRows(history.take(2), live = true).first().key, rows[1].key)
    }
}
