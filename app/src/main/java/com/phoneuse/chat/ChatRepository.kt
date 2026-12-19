package com.phoneuse.chat

import com.phoneuse.cards.CardSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put

/** Stored conversations. Flows re-emit after every write; [conversations] is newest-updated first. */
interface ChatRepository {
    fun conversations(): Flow<List<Conversation>>
    fun messages(conversationId: Long): Flow<List<ChatMessage>>
    suspend fun createConversation(title: String): Long
    /**
     * Returns the new message id, or [NO_MESSAGE] (nothing stored) when the conversation does not exist (e.g.
     * deleted). [thirdParty]: the message carries (or came from a run that read) text the user did not write; the
     * conversation's [thirdPartySeen] flag is then written in the same write, before the message.
     */
    suspend fun addMessage(
        conversationId: Long,
        role: MessageRole,
        text: String,
        steps: List<StepLog> = emptyList(),
        cards: List<CardSpec> = emptyList(),
        extras: ReplyExtras = ReplyExtras.NONE,
        attachments: List<Attachment> = emptyList(),
        thirdParty: Boolean = false,
    ): Long

    suspend fun rename(conversationId: Long, title: String)
    /** Removes the conversation together with all of its messages and their attachment files. */
    suspend fun delete(conversationId: Long)

    /**
     * Whether a run of this conversation ever read text the user did not write: its history may carry
     * that text, so later runs start history-tainted. False for an unknown conversation.
     */
    suspend fun thirdPartySeen(conversationId: Long): Boolean

    /** Records [thirdPartySeen] for the conversation; it is never cleared. */
    suspend fun markThirdPartySeen(conversationId: Long)

    companion object {
        const val NO_MESSAGE = -1L
    }
}

/** Summary-only rows keep their original string format. Richer rows share the same steps_json column. */
object StepsCodec {
    fun encode(steps: List<StepLog>): String = buildJsonArray {
        for (step in steps) {
            if (step.detail == null && step.diagnostic == null) add(step.text)
            else addJsonObject {
                put("text", step.text)
                step.detail?.let { put("detail", it) }
                step.diagnostic?.let { put("diagnostic", it) }
                step.observation?.let { put("observation", it) }
            }
        }
    }.toString()

    fun decode(raw: String?): List<StepLog> {
        if (raw.isNullOrEmpty()) return emptyList()
        val entries = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return emptyList()
        return entries.mapNotNull { entry ->
            if (entry is JsonObject) {
                val detail = entry["detail"].stringValue()?.takeIf(String::isNotBlank)
                val observation = if (detail != null) entry["observation"].stringValue()?.takeIf(String::isNotBlank) else null
                entry["text"].stringValue()?.let { StepLog(it, detail, observation, entry["diagnostic"].stringValue()) }
            } else {
                entry.stringValue()?.let { StepLog(it) }
            }
        }
    }

    private fun JsonElement?.stringValue() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
}
