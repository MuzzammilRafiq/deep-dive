package com.deep.dive.app

import com.deep.dive.chat.ConversationSearch
import com.deep.dive.memory.InMemoryMemoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunMemoryPolicyTest {
    private val store = InMemoryMemoryStore()
    private val search = ConversationSearch { _, _, _ -> emptyList() }

    @Test fun memoryOffTurnsEverythingOff() {
        val p = RunMemoryPolicy.of(memoryOn = false, autoRemember = true)
        assertEquals(RunMemoryPolicy(inject = false, remember = false, forget = false, searchConversations = false, appTips = false), p)
        val a = p.access(store, search, 1, "t")
        assertNull(a.store)
        assertNull(a.search)
        assertFalse(a.allowRemember)
        assertFalse(a.allowForget)
    }

    @Test fun memoryOnFollowsAutoRemember() {
        val on = RunMemoryPolicy.of(memoryOn = true, autoRemember = true)
        assertTrue(on.remember && on.forget && on.searchConversations && on.appTips && on.inject)
        val a = on.access(store, search, 7, "제목")
        assertNotNull(a.search)
        assertEquals(7L, a.conversationId)
        assertEquals("제목", a.origin)
        val noAuto = RunMemoryPolicy.of(memoryOn = true, autoRemember = false)
        assertFalse(noAuto.remember)
        assertTrue(noAuto.forget)
    }
}
