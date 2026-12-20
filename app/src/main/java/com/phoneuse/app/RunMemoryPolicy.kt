package com.phoneuse.app

import com.phoneuse.agent.MemoryAccess
import com.phoneuse.chat.ConversationSearch
import com.phoneuse.memory.MemoryStore

/**
 * What one run may do with memory, from the settings. Kept pure so the rules
 * are tested: memory off turns everything off (prompt block, every memory tool, conversation search, app tips).
 */
data class RunMemoryPolicy(
    val inject: Boolean,
    val remember: Boolean,
    val forget: Boolean,
    val searchConversations: Boolean,
    val appTips: Boolean,
) {
    fun access(
        store: MemoryStore,
        search: ConversationSearch,
        conversationId: Long?,
        origin: String?,
    ): MemoryAccess = MemoryAccess(
        store = store.takeIf { inject },
        search = search.takeIf { searchConversations },
        allowRemember = remember,
        conversationId = conversationId,
        origin = origin,
        allowForget = forget,
    )

    companion object {
        fun of(memoryOn: Boolean, autoRemember: Boolean) = RunMemoryPolicy(
            inject = memoryOn,
            remember = memoryOn && autoRemember,
            forget = memoryOn,
            searchConversations = memoryOn,
            appTips = memoryOn,
        )
    }
}
