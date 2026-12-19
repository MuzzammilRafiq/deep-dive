package com.phoneuse.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeGatewayTest {
    private val go = "https://opencode.ai/inference/go/openai/v1/"
    private val zen = "https://opencode.ai/inference/openai/v1/"

    @Test fun openCodeGatewaysGetTheConversationsOwnId() {
        for (base in listOf(go, zen, "https://zen.opencode.ai/v1/")) {
            assertEquals(base, "phoneuse-conversation-7", OpenCodeGateway.sessionId(base, "phoneuse-conversation-7"))
        }
    }

    @Test fun aCallWithoutAConversationGetsAnIdOfItsOwn() {
        val first = OpenCodeGateway.sessionId(go, null)
        val second = OpenCodeGateway.sessionId(go, null)
        assertNotNull(first)
        assertNotNull(second)
        assertTrue(first!!.startsWith("phoneuse-"))
        assertNotEquals(first, second)
    }

    @Test fun otherServersGetNone() {
        for (base in listOf("https://api.groq.com/openai/v1/", "https://notopencode.ai/v1/", "http://localhost:11434/v1/", "not a url")) {
            assertNull(base, OpenCodeGateway.sessionId(base, "phoneuse-conversation-7"))
        }
    }
}
