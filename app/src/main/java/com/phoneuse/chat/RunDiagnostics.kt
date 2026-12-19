package com.phoneuse.chat

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

private fun prefs(context: Context) = context.getSharedPreferences("local_controls", Context.MODE_PRIVATE)
fun diagnosticsEnabled(context: Context) = prefs(context).getBoolean("diagnostics", false)
fun setDiagnostics(context: Context, enabled: Boolean) {
    prefs(context).edit().putBoolean("diagnostics", enabled).apply()
}

// Never persist raw tool arguments. Only bounded, non-text UI indices are useful without redaction.
internal fun toolSummary(name: String, json: String): String {
    val tool = name.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,63}")) } ?: "tool"
    val args = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return "$tool(?)"
    return args.entries.take(20).joinToString(", ", "$tool(", ")") { (key, value) ->
        val field = key.takeIf { it in setOf("index", "direction", "text", "url", "target", "actions", "query", "label", "x", "y") } ?: "arg"
        val index = (value as? JsonPrimitive)?.intOrNull?.takeIf { field == "index" && it in 0..9999 }
        field + "=" + (index?.toString() ?: "***")
    }
}

internal fun runReport(messages: List<ChatMessage>, reply: ChatMessage, includeText: Boolean): String {
    require(reply.role == MessageRole.ASSISTANT)
    val at = messages.indexOfFirst { it.id == reply.id && it.conversationId == reply.conversationId }
    require(at >= 0)
    val request = messages.getOrNull(at - 1)?.takeIf {
        it.role == MessageRole.USER && it.conversationId == reply.conversationId
    }
    fun visible(value: String) = if (includeText) value else "[hidden]"
    return buildString {
        appendLine("OpenPhoneUse / run #${reply.id}")
        if (request != null) appendLine("Request: " + visible(request.text))
        reply.steps.forEachIndexed { i, step ->
            appendLine("${i + 1}. " + visible(step.text))
            step.diagnostic?.let { appendLine("   $it") }
            step.detailText?.let { appendLine("   Result: " + visible(it)) }
        }
        appendLine("Web searches: ${reply.extras.webSearches}")
        reply.extras.searchDetails.forEachIndexed { i, search ->
            appendLine("Search ${i + 1}: " + visible(search.queries.joinToString(" / ")))
            search.sources.forEach { appendLine(visible(it.title + " " + it.url)) }
        }
        reply.sources.forEach { appendLine("Source: " + visible(it.title + " " + it.url)) }
        reply.extras.notice?.let { appendLine("Notice: " + visible(it)) }
        appendLine("Response: " + visible(reply.text))
    }
}
