package com.deep.dive.model

import com.deep.dive.i18n.tr
import com.deep.dive.model.ChunkedJsonBody.Companion.addDataUrlJson
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Google AI Studio (Gemini) through its OpenAI-compatible Chat Completions endpoint. Streams text, function tools and
 * images; no hosted web search ([ModelOptions.webSearch] and [ModelOptions.fast] are ignored). Gemini's thought
 * signatures ride on each call's [InputItem.FunctionCall.extra].
 */
class ChatCompletionsClient(
    private val endpoint: Endpoint,
    private val apiKey: String,
    private val options: ModelOptions,
    private val http: OkHttpClient,
) : ModelClient {

    /** [baseUrl] ends with a slash; `chat/completions` and `models` are relative to it. */
    data class Endpoint(val baseUrl: String, val unauthorizedMessage: String)

    private val json = Json { ignoreUnknownKeys = true }

    private class CachedTools(val tools: List<ToolSpec>, val bytes: ByteArray)
    @Volatile private var cachedTools: CachedTools? = null
    @Volatile private var cachedSystem: Pair<String, ByteArray>? = null
    private val itemBytesCache = IdentityHashMap<InputItem, ByteArray>()
    private val userTextPartCache = IdentityHashMap<String, ByteArray>()
    private val contextPartCache = IdentityHashMap<String, ByteArray>()
    private val assistantTextCache = IdentityHashMap<String, ByteArray>()

    /** Same pool without a total call timeout so long streaming turns are bounded only by read idle timeout. */
    private val streamHttp: OkHttpClient = http.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).build()

    /** Which response each call came from, so a turn's calls go back as one assistant message. */
    private val callTurn = ConcurrentHashMap<String, Int>()

    private val turns = AtomicInteger()

    override suspend fun next(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit,
    ): ModelTurn {
        var effort = options.effort.takeIf { effortKey() !in noEffort }
        while (true) {
            try {
                return send(buildBody(instructions, input, tools, effort), onTextDelta)
            } catch (e: ModelException) {
                // Some models take no reasoning_effort: leave it out for the rest of the session, try again.
                if (e.status != 400 || effort == null || !rejectsEffort(e.message)) throw e
                noEffort += effortKey()
                effort = null
            }
        }
    }

    internal fun body(instructions: String, input: List<InputItem>, tools: List<ToolSpec>, effort: String?): String =
        buildBody(instructions, input, tools, effort).toUtf8String()

    private fun buildBody(instructions: String, input: List<InputItem>, tools: List<ToolSpec>, effort: String?): ChunkedJsonBody {
        val chunks = ArrayList<JsonChunk>(input.size * 3 + 16)
        chunks += FIELD_MODEL
        chunks += JsonChunk.Bytes(ChunkedJsonBody.jsonStringBytes(options.model))
        chunks += FIELD_MESSAGES_OPEN
        chunks += JsonChunk.Bytes(systemMessageBytes(instructions))
        val grouped = Conversation.group(input) { turn, call ->
            val id = turn.calls.last().callId
            callTurn[id] != null && callTurn[id] == callTurn[call.callId]
        }
        for (message in grouped) {
            when (message) {
                is Conversation.Assistant -> {
                    chunks += ChunkedJsonBody.COMMA
                    appendAssistant(chunks, message)
                }
                is Conversation.User -> {
                    // Tool messages answer the calls first; images cannot go in them, so they follow as a user message.
                    for (r in message.results) {
                        chunks += ChunkedJsonBody.COMMA
                        chunks += JsonChunk.Bytes(cachedBytes(itemBytesCache, r) {
                            buildJsonObject {
                                put("role", "tool")
                                put("tool_call_id", r.callId)
                                put("content", r.output)
                            }.toString().toByteArray(Charsets.UTF_8)
                        })
                    }
                    if (message.parts.isNotEmpty()) {
                        chunks += ChunkedJsonBody.COMMA
                        appendUser(chunks, message.parts)
                    }
                }
            }
        }
        chunks += ChunkedJsonBody.CLOSE_ARRAY
        if (tools.isNotEmpty()) {
            chunks += FIELD_TOOLS
            chunks += JsonChunk.Bytes(toolsBytes(tools))
        }
        chunks += FIELD_STREAM_OPTIONS
        effort?.let {
            chunks += FIELD_REASONING_EFFORT
            chunks += JsonChunk.Bytes(ChunkedJsonBody.jsonStringBytes(it))
        }
        chunks += ChunkedJsonBody.CLOSE_OBJECT
        return ChunkedJsonBody(chunks, JSON_MEDIA_TYPE)
    }

    private fun systemMessageBytes(instructions: String): ByteArray {
        cachedSystem?.let { (cached, bytes) ->
            if (cached === instructions || cached == instructions) return bytes
        }
        val built = buildJsonObject {
            put("role", "system")
            put("content", instructions)
        }.toString().toByteArray(Charsets.UTF_8)
        cachedSystem = instructions to built
        return built
    }

    private fun toolsBytes(tools: List<ToolSpec>): ByteArray {
        val cached = cachedTools
        if (cached != null && cached.tools === tools) return cached.bytes
        val out = ByteArrayOutputStream(tools.size * 384)
        out.write('['.code)
        for (i in tools.indices) {
            if (i > 0) out.write(','.code)
            out.write(cachedToolSpecBytes(tools[i]))
        }
        out.write(']'.code)
        val built = out.toByteArray()
        cachedTools = CachedTools(tools, built)
        return built
    }

    private fun appendAssistant(chunks: MutableList<JsonChunk>, message: Conversation.Assistant) {
        chunks += ASSISTANT_OPEN
        if (message.texts.isEmpty()) {
            chunks += CONTENT_NULL
        } else {
            val text = if (message.texts.size == 1) message.texts[0] else message.texts.joinToString("\n\n")
            chunks += JsonChunk.Bytes(cachedBytes(assistantTextCache, text) { ChunkedJsonBody.jsonStringBytes(text) })
        }
        if (message.calls.isNotEmpty()) {
            chunks += FIELD_TOOL_CALLS_OPEN
            for (i in message.calls.indices) {
                if (i > 0) chunks += ChunkedJsonBody.COMMA
                val call = message.calls[i]
                chunks += JsonChunk.Bytes(cachedBytes(itemBytesCache, call) {
                    buildJsonObject {
                        put("id", call.callId)
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", call.name)
                            put("arguments", call.argumentsJson)
                        })
                        // Only Gemini's own data; another provider's (a Responses namespace) means nothing here.
                        call.extra?.takeIf { "google" in it }?.let { put("extra_content", it) }
                    }.toString().toByteArray(Charsets.UTF_8)
                })
            }
            chunks += ChunkedJsonBody.CLOSE_ARRAY
        }
        chunks += ChunkedJsonBody.CLOSE_OBJECT
    }

    private inline fun <K> cachedBytes(cache: IdentityHashMap<K, ByteArray>, key: K, build: () -> ByteArray): ByteArray =
        synchronized(cache) {
            cache[key]?.let { return it }
            if (cache.size >= MAX_CACHED_ITEMS) cache.clear()
            build().also { cache[key] = it }
        }

    private fun appendUser(chunks: MutableList<JsonChunk>, parts: List<Conversation.Part>) {
        chunks += USER_OPEN
        for (i in parts.indices) {
            if (i > 0) chunks += ChunkedJsonBody.COMMA
            when (val part = parts[i]) {
                is Conversation.Part.Text -> {
                    chunks += JsonChunk.Bytes(cachedBytes(userTextPartCache, part.text) {
                        buildJsonObject {
                            put("type", "text")
                            put("text", part.text)
                        }.toString().toByteArray(Charsets.UTF_8)
                    })
                }
                is Conversation.Part.Context -> {
                    chunks += JsonChunk.Bytes(cachedBytes(contextPartCache, part.text) {
                        buildJsonObject {
                            put("type", "text")
                            put("text", Conversation.context(part.text))
                        }.toString().toByteArray(Charsets.UTF_8)
                    })
                }
                is Conversation.Part.Image -> {
                    chunks += IMAGE_PART_OPEN
                    chunks.addDataUrlJson(part.image.mime, part.image.base64)
                    chunks += IMAGE_PART_CLOSE
                }
            }
        }
        chunks += USER_CLOSE
    }

    private fun effortKey() = endpoint.baseUrl + "|" + options.model

    /** Whether a 400 says the model takes no reasoning_effort, or no thinking at all. */
    private fun rejectsEffort(message: String?): Boolean =
        message != null && (
            message.contains("reasoning_effort", ignoreCase = true) ||
            message.contains("reasoning effort", ignoreCase = true) ||
            message.contains("reasoningEffort", ignoreCase = true) ||
            message.contains("does not support thinking", ignoreCase = true) ||
            message.contains("doesn't support thinking", ignoreCase = true) ||
            message.contains("unsupported thinking", ignoreCase = true)
        )

    private suspend fun send(body: RequestBody, onTextDelta: (String) -> Unit): ModelTurn {
        val request = Request.Builder()
            .url(endpoint.baseUrl + "chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
        try {
            return withContext(Dispatchers.IO) { cancellable(request, onTextDelta) }
        } catch (e: ModelException) {
            if (e.status == 401 || e.status == 403) throw ModelException(e.status, keyRefused(e.status, e.message))
            throw e
        }
    }

    /**
     * The key message with the provider's own reason, so what was wrong with the key can be told (#45). The key
     * itself is masked out of the reason.
     */
    private fun keyRefused(status: Int, reason: String?): String {
        val key = apiKey.trim()
        val said = reason?.let { if (key.length >= 4) it.replace(key, "***") else it }?.trim().orEmpty()
        return endpoint.unauthorizedMessage + " (HTTP $status" + (if (said.isNotEmpty()) ": $said" else "") + ")"
    }

    private suspend fun cancellable(request: Request, onTextDelta: (String) -> Unit): ModelTurn = coroutineScope {
        val call = streamHttp.newCall(request)
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            stream(call, Accumulator(onTextDelta))
        } finally {
            watcher.cancel()
        }
    }

    /** Blocking; run on an IO dispatcher. Cancelling the coroutine cancels the HTTP call. */
    private suspend fun stream(call: Call, acc: Accumulator): ModelTurn {
        try {
            call.execute().use { response ->
                acc.firstByteNs = System.nanoTime()
                if (!response.isSuccessful) {
                    val text = try { readBoundedUtf8(response.body.source()) } catch (_: IOException) { "" }
                    val (msg, code) = errorDetails(text)
                    throw ModelException(
                        response.code,
                        msg,
                        retryAfterMs = OpenAiResponsesClient.retryAfterMs { response.header(it) },
                        code = code,
                    )
                }
                val source = response.body.source()
                val parser = SseParser()
                var done = false
                while (!done) {
                    currentCoroutineContext().ensureActive()
                    val line = source.readUtf8Line()
                    val event = if (line == null) parser.feed("") else parser.feed(line)
                    if (event != null) done = acc.chunk(event.data)
                    if (line == null) break
                }
                if (!acc.finished) {
                    throw ModelException(
                        null,
                        "stream ended early",
                        afterOutput = acc.hasOutput,
                        failure = ModelFailure.STREAM_ENDED,
                    )
                }
                return acc.turn()
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive() // a cancelled call surfaces as IOException
            throw ModelException(
                null,
                "Network error: ${e.message}",
                afterOutput = acc.hasOutput,
                failure = ModelFailure.NETWORK,
            )
        }
    }

    private fun errorDetails(body: String): Pair<String, String?> {
        val parsed = runCatching { json.parseToJsonElement(body) }.getOrNull()
        // Google answers with a list of errors or with one object.
        val root = (parsed as? JsonArray)?.firstOrNull() as? JsonObject ?: parsed as? JsonObject
        val error = root?.get("error")
        val errObj = error as? JsonObject
        val message = errObj?.string("message") ?: (error as? JsonPrimitive)?.contentOrNull
        val code = errObj?.string("status") ?: errObj?.string("code") ?: errObj?.string("type")
        return (message ?: body).take(ERROR_BODY_LIMIT) to code
    }

    /** One streamed response: text, calls accumulated by index, usage, timings. */
    private inner class Accumulator(private val onTextDelta: (String) -> Unit) {
        private val text = StringBuilder()
        private var hasText = false
        private val calls = sortedMapOf<Int, PartialCall>()
        private var usage: Usage? = null
        val startedNs = System.nanoTime()
        var firstByteNs = 0L
        private var firstOutputNs = 0L
        val hasOutput: Boolean get() = firstOutputNs != 0L
        var finished = false
            private set

        /** Returns true on `[DONE]`. */
        fun chunk(data: String): Boolean {
            if (data.trim() == "[DONE]") {
                finished = true
                return true
            }
            val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return false
            (obj["error"] as? JsonObject)?.let { err ->
                val code = err.string("status") ?: err.string("code") ?: err.string("type")
                throw ModelException(
                    null,
                    err.string("message") ?: data.take(ERROR_BODY_LIMIT),
                    code = code,
                    afterOutput = hasOutput,
                )
            }
            (obj["usage"] as? JsonObject)?.let { u ->
                val inTok = u.int("prompt_tokens")
                val outTok = u.int("completion_tokens")
                val cached = (u["prompt_tokens_details"] as? JsonObject)?.int("cached_tokens") ?: 0
                if (inTok != null && outTok != null) usage = Usage(inTok, outTok, cached)
            }
            val choice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return false
            val delta = choice["delta"] as? JsonObject ?: choice["message"] as? JsonObject
            if (delta != null) {
                delta.string("content")?.takeIf { it.isNotEmpty() }?.let {
                    output()
                    text.append(it)
                    hasText = true
                    onTextDelta(it)
                }
                (delta["tool_calls"] as? JsonArray)?.forEachIndexed { position, element ->
                    output()
                    toolCall(element as? JsonObject ?: return@forEachIndexed, position)
                }
            }
            // Some backends end with finish_reason and usage but no [DONE].
            val finishReason = choice.string("finish_reason")
            if (finishReason != null) {
                if (finishReason == "content_filter" || finishReason == "safety" || finishReason == "recitation") {
                    throw ModelException(
                        200,
                        "The model stopped early ($finishReason)",
                        code = "incomplete:$finishReason",
                        retryable = false,
                        afterOutput = hasOutput,
                        failure = ModelFailure.STOPPED_EARLY,
                    )
                }
                finished = true
            }
            return false
        }

        private fun toolCall(c: JsonObject, position: Int) {
            val id = c.string("id")?.takeIf { it.isNotEmpty() }
            val fn = c["function"] as? JsonObject
            val fnName = fn?.string("name")?.takeIf { it.isNotEmpty() }
            // Gemini may send whole calls without an index; a new id or new function name then starts a new call.
            val index = c.int("index") ?: when {
                id != null -> calls.entries.firstOrNull { it.value.id == id }?.key ?: (calls.keys.maxOrNull()?.plus(1) ?: position)
                fnName != null -> calls.keys.maxOrNull()?.plus(1) ?: position
                else -> calls.keys.maxOrNull() ?: position
            }
            val partial = calls.getOrPut(index) { PartialCall() }
            if (id != null) partial.id = id
            if (fn != null) {
                if (fnName != null) partial.name = fnName
                fn.string("arguments")?.let { partial.arguments.append(it) }
            }
            (c["extra_content"] as? JsonObject)?.let { partial.extra = it }
        }

        private fun output() {
            if (firstOutputNs == 0L) firstOutputNs = System.nanoTime()
        }

        private fun ms(ns: Long): Long? = if (ns == 0L) null else (ns - startedNs) / 1_000_000

        fun turn(): ModelTurn {
            val turn = turns.incrementAndGet()
            val out = calls.values.filter { it.name != null }.map { p ->
                val id = p.id ?: "call_" + UUID.randomUUID().toString().replace("-", "").take(24)
                callTurn[id] = turn
                InputItem.FunctionCall(id, p.name!!, p.arguments.toString().ifBlank { "{}" }, p.extra)
            }
            return ModelTurn(
                if (hasText) text.toString() else null, out, usage,
                firstByteMs = ms(firstByteNs), firstOutputMs = ms(firstOutputNs),
            )
        }
    }

    private class PartialCall {
        var id: String? = null
        var name: String? = null
        val arguments = StringBuilder()
        var extra: JsonObject? = null
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        private val JSON_MEDIA_TYPE = ChunkedJsonBody.JSON_MEDIA_TYPE
        private const val ERROR_BODY_LIMIT = 500
        private const val MAX_CACHED_ITEMS = 512
        private const val MAX_CACHED_TOOL_SPECS = 256

        private val FIELD_MODEL = ChunkedJsonBody.bytes("""{"model":""")
        private val FIELD_MESSAGES_OPEN = ChunkedJsonBody.bytes(""","messages":[""")
        private val FIELD_TOOLS = ChunkedJsonBody.bytes(""","tools":""")
        private val FIELD_STREAM_OPTIONS = ChunkedJsonBody.bytes(""","stream":true,"stream_options":{"include_usage":true}""")
        private val FIELD_REASONING_EFFORT = ChunkedJsonBody.bytes(""","reasoning_effort":""")
        private val ASSISTANT_OPEN = ChunkedJsonBody.bytes("""{"role":"assistant","content":""")
        private val CONTENT_NULL = ChunkedJsonBody.bytes("null")
        private val FIELD_TOOL_CALLS_OPEN = ChunkedJsonBody.bytes(""","tool_calls":[""")
        private val USER_OPEN = ChunkedJsonBody.bytes("""{"role":"user","content":[""")
        private val USER_CLOSE = ChunkedJsonBody.bytes("""]}""")
        private val IMAGE_PART_OPEN = ChunkedJsonBody.bytes("""{"type":"image_url","image_url":{"url":""")
        private val IMAGE_PART_CLOSE = ChunkedJsonBody.bytes("""}}""")

        private val toolSpecBytesCache = IdentityHashMap<ToolSpec, ByteArray>()

        private fun cachedToolSpecBytes(spec: ToolSpec): ByteArray = synchronized(toolSpecBytesCache) {
            toolSpecBytesCache[spec]?.let { return it }
            if (toolSpecBytesCache.size >= MAX_CACHED_TOOL_SPECS) toolSpecBytesCache.clear()
            buildJsonObject {
                put("type", "function")
                put("function", buildJsonObject {
                    put("name", spec.name)
                    put("description", spec.description)
                    put("parameters", spec.parameters)
                })
            }.toString().toByteArray(Charsets.UTF_8).also { toolSpecBytesCache[spec] = it }
        }

        /** baseUrl|model pairs that rejected reasoning_effort; it is not sent to them again this session. */
        private val noEffort: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** The ids a [Endpoint] lists at `GET models`, "models/" prefix removed. Blocking. */
        fun listModels(endpoint: Endpoint, apiKey: String, http: OkHttpClient): List<String> {
            val request = Request.Builder()
                .url(endpoint.baseUrl + "models")
                .header("Authorization", "Bearer $apiKey")
                .get()
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val body = try { readBoundedUtf8(response.body.source()) } catch (_: IOException) { "" }
                        if (response.code == 401 || response.code == 403) throw ModelException(response.code, endpoint.unauthorizedMessage)
                        throw ModelException(response.code, body.take(ERROR_BODY_LIMIT))
                    }
                    val body = readBoundedUtf8(response.body.source(), maxBytes = 2 * 1024 * 1024)
                    val data = try {
                        Json.parseToJsonElement(body).jsonObject["data"] as? JsonArray
                    } catch (e: SerializationException) {
                        throw ModelException(response.code, "Failed to parse models: ${e.message}", failure = ModelFailure.BAD_RESPONSE)
                    } catch (e: IllegalArgumentException) {
                        throw ModelException(response.code, "Failed to parse models: ${e.message}", failure = ModelFailure.BAD_RESPONSE)
                    } ?: return emptyList()
                    return data.mapNotNull { (it as? JsonObject)?.get("id") as? JsonPrimitive }
                        .mapNotNull { it.contentOrNull?.removePrefix("models/")?.takeIf(String::isNotBlank) }
                        .distinct()
                }
            } catch (e: IOException) {
                throw ModelException(null, "Network error: ${e.message}", failure = ModelFailure.NETWORK)
            }
        }
    }
}
