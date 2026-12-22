package com.deep.dive.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * `messages.cards_json`: an array with at most one `{"kind":"reply_extras",…}` element that holds [ReplyExtras]. Older
 * replies also have result cards in it, which are skipped.
 */
object CardsColumn {
    const val EXTRAS_KIND = "reply_extras"

    @Serializable
    private data class Stored(
        // No default: defaults are not encoded, and the kind must be written.
        val kind: String,
        val searches: Int = 0,
        val sources: List<SourceLink> = emptyList(),
        val notice: String? = null,
        val usedMemories: List<MemoryRef> = emptyList(),
        val remembered: List<MemoryRef> = emptyList(),
        val forgotten: List<ForgottenMemory> = emptyList(),
        val planUsageLimit: Boolean = false,
        val searchDetails: List<SearchDetail> = emptyList(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** Null when there is nothing to store, so the column stays NULL. */
    fun encode(extras: ReplyExtras): String? {
        if (extras.isEmpty) return null
        return buildJsonArray {
            add(
                json.encodeToJsonElement(
                    Stored.serializer(),
                    Stored(
                        EXTRAS_KIND,
                        searches = extras.webSearches,
                        sources = extras.sources,
                        notice = extras.notice,
                        usedMemories = extras.usedMemories,
                        remembered = extras.remembered,
                        forgotten = extras.forgotten,
                        planUsageLimit = extras.planUsageLimit,
                        searchDetails = extras.searchDetails,
                    ),
                ),
            )
        }.toString()
    }

    fun decode(raw: String?): ReplyExtras {
        if (raw.isNullOrEmpty() || !raw.contains(EXTRAS_KIND)) return ReplyExtras.NONE
        val array = try {
            json.parseToJsonElement(raw) as? JsonArray
        } catch (e: Exception) {
            null
        } ?: return ReplyExtras.NONE
        val element = array.lastOrNull { ((it as? JsonObject)?.get("kind") as? JsonPrimitive)?.contentOrNull == EXTRAS_KIND }
            ?: return ReplyExtras.NONE
        val stored = try {
            json.decodeFromJsonElement(Stored.serializer(), element.jsonObject)
        } catch (e: Exception) {
            return ReplyExtras.NONE
        }
        return ReplyExtras(
            webSearches = stored.searches,
            sources = stored.sources,
            notice = stored.notice,
            usedMemories = stored.usedMemories,
            remembered = stored.remembered,
            forgotten = stored.forgotten,
            planUsageLimit = stored.planUsageLimit,
            searchDetails = stored.searchDetails,
        )
    }
}
