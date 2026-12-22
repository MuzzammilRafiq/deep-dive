package com.deep.dive.model

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.deep.dive.i18n.tr
import com.deep.dive.model.ChunkedJsonBody.Companion.addDataUrlJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit

class OpenAiResponsesClient(
    private val auth: ModelAuth,
    private val options: ModelOptions,
    private val http: OkHttpClient,
) : ModelClient {

    private val json = Json { ignoreUnknownKeys = true }

    private class CachedTools(val tools: List<ToolSpec>, val namespaced: Boolean, val webSearch: Boolean, val bytes: ByteArray)
    @Volatile private var cachedTools: CachedTools? = null
    @Volatile private var cachedInstructions: Pair<String, ByteArray>? = null
    private val itemBytesCache = IdentityHashMap<InputItem, ByteArray>()

    @Serializable
    private class CompletedEvent(val response: CompletedResponse? = null)

    @Serializable
    private class CompletedResponse(
        val output: JsonArray? = null,
        val usage: CompletedUsage? = null,
        @SerialName("incomplete_details") val incompleteDetails: IncompleteDetails? = null,
    )

    @Serializable
    private class CompletedUsage(
        @SerialName("input_tokens") val inputTokens: Int? = null,
        @SerialName("output_tokens") val outputTokens: Int? = null,
        @SerialName("input_tokens_details") val inputTokensDetails: InputTokensDetails? = null,
    )

    @Serializable
    private class InputTokensDetails(
        @SerialName("cached_tokens") val cachedTokens: Int? = null,
    )

    @Serializable
    private class IncompleteDetails(
        val reason: String? = null,
    )

    /**
     * The same client (and connection pool) without a total call timeout: a long research turn may stream for
     * minutes, so only the read timeout (idle time between bytes, reset by every SSE event) limits a call.
     */
    private val streamHttp: OkHttpClient = http.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).build()

    override suspend fun next(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit,
    ): ModelTurn = next(instructions, input, tools, onTextDelta) {}

    override suspend fun next(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit,
        onSearch: (WebSearchCall) -> Unit,
    ): ModelTurn {
        var verbosity = options.verbosity?.takeIf { verbosityKey() !in noVerbosity }
        var carry = verbosityKey() !in noReasoningCarry && !off("include")
        var searchSources = options.webSearch && !off("include") && !off(SEARCH_SOURCES)
        // The include value left out last; see the success branch.
        var dropped: String? = null
        while (true) {
            try {
                val turn = send(body(instructions, input, tools, verbosity, carry, searchSources), onTextDelta, onSearch)
                // Remembered only once the request without it went through: a 400 that merely mentioned it (and
                // fails anyway) must not turn reasoning carry off for every later run. When both values had to go,
                // only the last one is known to matter; a wrongly blamed first one is tried again next call.
                when (dropped) {
                    ENCRYPTED_REASONING -> noReasoningCarry += verbosityKey()
                    SEARCH_SOURCES -> rejected += verbosityKey() + "|" + SEARCH_SOURCES
                }
                return turn
            } catch (e: ModelException) {
                if (e.status != 400) throw e
                // A backend can accept encrypted reasoning and reject search sources, or vice versa.
                val include = rejectedInclude(e, carry, searchSources)
                if (include != null) {
                    if (include == SEARCH_SOURCES) searchSources = false else carry = false
                    dropped = include
                    continue
                }
                val param = errorField(e.message.orEmpty(), "param")
                // The ChatGPT plan route names a field it does not take (error.param): leave it out from now on.
                // Rejected tools are sent again grouped in a namespace, the form that route documents.
                if (e.code == UNSUPPORTED_CAPABILITY) {
                    val field = droppable(param)
                    if (field != null && rejected.add(verbosityKey() + "|" + field)) {
                        if (field == "text") verbosity = null
                        if (field == "include") carry = false
                        continue
                    }
                    throw ModelException(400, PLAN_UNSUPPORTED, code = e.code, retryable = false)
                }
                when {
                    verbosity != null && rejectsVerbosity(e.message) -> {
                        noVerbosity += verbosityKey()
                        verbosity = null
                    }
                    else -> throw e
                }
            }
        }
    }

    /**
     * The request. [instructions] and [tools] must stay byte-identical across the steps of a conversation, and
     * prompt_cache_key names the conversation, so each step reuses the cached prefix. Within a run they are fixed;
     * across messages they change only with settings (memory, auto-remember, web search) or a connector that
     * failed to load, which costs that one message its cache hit.
     */
    private fun body(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        verbosity: String?,
        carryReasoning: Boolean,
        searchSources: Boolean,
    ): RequestBody {
        val chunks = ArrayList<JsonChunk>(input.size * 2 + 24)
        chunks += FIELD_MODEL
        chunks += JsonChunk.Bytes(ChunkedJsonBody.jsonStringBytes(options.model))
        chunks += FIELD_INSTRUCTIONS
        chunks += JsonChunk.Bytes(instructionsBytes(instructions))
        chunks += FIELD_INPUT_OPEN
        var firstItem = true
        for (item in input) {
            if (item is InputItem.Reasoning && !(carryReasoning && item.raw.isOpenAiReasoning())) continue
            if (!firstItem) chunks += ChunkedJsonBody.COMMA
            firstItem = false
            appendItemChunks(chunks, item)
        }
        chunks += ChunkedJsonBody.CLOSE_ARRAY
        if (!off("include") && (carryReasoning || searchSources)) {
            chunks += when {
                carryReasoning && searchSources -> FIELD_INCLUDE_BOTH
                carryReasoning -> FIELD_INCLUDE_REASONING
                else -> FIELD_INCLUDE_SOURCES
            }
        }
        chunks += FIELD_TOOLS
        chunks += JsonChunk.Bytes(toolsBytes(tools))
        chunks += FIELD_STORE_STREAM
        // Lets update_plan and data lookups go along with an action; the agent loop runs at most one phone action per turn.
        if (!off("parallel_tool_calls")) chunks += FIELD_PARALLEL_TOOLS
        if (!off("reasoning")) {
            chunks += FIELD_REASONING_OPEN
            chunks += JsonChunk.Bytes(ChunkedJsonBody.jsonStringBytes(options.effort))
            chunks += ChunkedJsonBody.CLOSE_OBJECT
        }
        if (!off("prompt_cache_key")) {
            options.promptCacheKey?.let {
                chunks += FIELD_PROMPT_CACHE_KEY
                chunks += JsonChunk.Bytes(ChunkedJsonBody.jsonStringBytes(it))
            }
        }
        if (!off("text")) {
            verbosity?.let { v ->
                chunks += FIELD_TEXT_VERBOSITY_OPEN
                chunks += JsonChunk.Bytes(ChunkedJsonBody.jsonStringBytes(v))
                chunks += ChunkedJsonBody.CLOSE_OBJECT
            }
        }
        if (options.fast && !off("service_tier")) chunks += FIELD_SERVICE_TIER_PRIORITY
        chunks += ChunkedJsonBody.CLOSE_OBJECT
        return ChunkedJsonBody(chunks, JSON_MEDIA_TYPE)
    }

    private fun instructionsBytes(instructions: String): ByteArray {
        cachedInstructions?.let { (cached, bytes) ->
            if (cached === instructions || cached == instructions) return bytes
        }
        val encoded = ChunkedJsonBody.jsonStringBytes(instructions)
        cachedInstructions = instructions to encoded
        return encoded
    }

    private fun toolsBytes(tools: List<ToolSpec>): ByteArray {
        val namespaced = off("tools")
        val webSearch = options.webSearch
        val cached = cachedTools
        if (cached != null && cached.tools === tools && cached.namespaced == namespaced && cached.webSearch == webSearch) {
            return cached.bytes
        }
        val out = ByteArrayOutputStream(if (tools.isEmpty()) 64 else tools.size * 384)
        out.write('['.code)
        var first = true
        if (namespaced) {
            if (tools.isNotEmpty()) {
                out.write(NAMESPACE_PREFIX)
                for (i in tools.indices) {
                    if (i > 0) out.write(','.code)
                    out.write(cachedToolSpecBytes(tools[i]))
                }
                out.write(NAMESPACE_SUFFIX)
                first = false
            }
        } else {
            for (spec in tools) {
                if (!first) out.write(','.code)
                first = false
                out.write(cachedToolSpecBytes(spec))
            }
        }
        if (webSearch) {
            if (!first) out.write(','.code)
            out.write(WEB_SEARCH_TOOL_BYTES)
        }
        out.write(']'.code)
        val built = out.toByteArray()
        cachedTools = CachedTools(tools, namespaced, webSearch, built)
        return built
    }

    private fun verbosityKey() = auth.baseUrl + "|" + options.model

    /** [field] was rejected by this backend and model (see [rejected]). */
    private fun off(field: String) = (verbosityKey() + "|" + field) in rejected

    /** The request field an unsupported-capability error's param names, when it is one this client can leave out. */
    private fun droppable(param: String?): String? {
        val p = param?.trim()?.lowercase() ?: return null
        if ("service" in p && "tier" in p) return "service_tier"
        return p.substringBefore('.').substringBefore('[').takeIf { it in DROPPABLE }
    }

    /**
     * The include value a 400 rejects, among those sent, or null when it is not about one. An index in error.param
     * names it; otherwise a value the message names. A bare "include" (a model without encrypted reasoning) or a
     * message naming both (a list of allowed values) blames reasoning first, as before search sources were sent;
     * the plan route's bare "include" is its unsupported-field error, handled by the caller.
     */
    private fun rejectedInclude(e: ModelException, carry: Boolean, searchSources: Boolean): String? {
        val sent = listOfNotNull(ENCRYPTED_REASONING.takeIf { carry }, SEARCH_SOURCES.takeIf { searchSources })
        val message = e.message.orEmpty()
        val param = errorField(message, "param")
        val named = sent.filter { message.contains(it, ignoreCase = true) }
        return when {
            param != null && param.startsWith("include[") ->
                param.removePrefix("include[").substringBefore(']').toIntOrNull()?.let(sent::getOrNull)
            named.size == 1 -> named.single()
            named.size > 1 -> sent.first()
            param == "include" && e.code != UNSUPPORTED_CAPABILITY -> sent.firstOrNull()
            else -> null
        }
    }

    /** Only an error that names verbosity: other 400s that mention some "text" field are real errors. */
    private fun rejectsVerbosity(message: String?): Boolean = message?.contains("verbosity", ignoreCase = true) == true

    /** [field] of the error object in a JSON error body (`{"error":{...}}` or the root), or null. */
    private fun errorField(body: String, field: String): String? = try {
        val root = json.parseToJsonElement(body).jsonObject
        val err = root["error"] as? JsonObject ?: root
        (err[field] as? JsonPrimitive)?.contentOrNull
    } catch (e: Exception) {
        null
    }

    private suspend fun send(
        body: RequestBody,
        onTextDelta: (String) -> Unit,
        onSearch: (WebSearchCall) -> Unit,
    ): ModelTurn {
        var refreshed = false
        while (true) {
            val builder = Request.Builder()
                .url(auth.baseUrl + "responses")
                .post(body)
            val sent = auth.headers()
            sent.forEach { (k, v) -> builder.header(k, v) }
            try {
                return withContext(Dispatchers.IO) { cancellable(builder.build(), Listener(onTextDelta, onSearch)) }
            } catch (e: ModelException) {
                if (auth.planUsage) planFailure(e)?.let {
                    if (it.code == ModelException.PLAN_USAGE_LIMIT) auth.onUsageLimit()
                    throw it
                }
                if (e.status == 403) throw ModelException(403, auth.unauthorizedMessage)
                if (e.status != 401) throw e
                if (refreshed || !auth.onUnauthorized(sent)) throw ModelException(401, auth.unauthorizedMessage)
                refreshed = true
            }
        }
    }

    /** Per-request callbacks; reports each `web_search_call` item once. Also notes when output first came. */
    private class Listener(val onTextDelta: (String) -> Unit, private val onSearch: (WebSearchCall) -> Unit) {
        private val reported = HashSet<String>()
        /** Items from `output_item.done`, in order: a stream may complete with an empty `output`. */
        val doneItems = ArrayList<JsonElement>()
        /** Pages from `output_text.annotation.added` events, in order. */
        val cited = ArrayList<Citation>()
        val startedNs = System.nanoTime()
        var firstByteNs = 0L
        var firstOutputNs = 0L

        fun output() {
            if (firstOutputNs == 0L) firstOutputNs = System.nanoTime()
        }

        fun ms(ns: Long): Long? = if (ns == 0L) null else (ns - startedNs) / 1_000_000

        /** [done] is true for `output_item.done`: an item that still has no queries is reported then. */
        fun search(call: WebSearchCall, done: Boolean) {
            val id = call.id
            // Without an id the added and done events cannot be matched, so only done reports it.
            if (id == null && !done) return
            if (call.queries.isEmpty() && !done) return
            if (id != null && !reported.add(id)) return
            onSearch(call)
        }
    }

    private suspend fun cancellable(request: Request, listener: Listener): ModelTurn = coroutineScope {
        val call = streamHttp.newCall(request)
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            stream(call, listener)
        } finally {
            watcher.cancel()
        }
    }

    /** Blocking; run on an IO dispatcher. Cancelling the coroutine cancels the HTTP call. */
    private suspend fun stream(call: Call, listener: Listener): ModelTurn {
        try {
            call.execute().use { response ->
                listener.firstByteNs = System.nanoTime()
                if (!response.isSuccessful) {
                    val text = try { readBoundedUtf8(response.body.source()) } catch (_: IOException) { "" }
                    val code = errorField(text, "type")?.takeIf { it in KNOWN_CODES } ?: errorField(text, "code") ?: errorField(text, "type")
                    throw ModelException(
                        response.code, text.take(ERROR_BODY_LIMIT),
                        retryAfterMs = retryAfterMs { response.header(it) }, code = code,
                    )
                }
                val source = response.body.source()
                val parser = SseParser()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = source.readUtf8Line() ?: break
                    val event = parser.feed(line) ?: continue
                    handleEvent(event, listener)?.let { return timed(it, listener) }
                }
                parser.feed("")?.let { handleEvent(it, listener)?.let { turn -> return timed(turn, listener) } }
                throw ModelException(null, "stream ended early", afterOutput = listener.firstOutputNs != 0L, failure = ModelFailure.STREAM_ENDED)
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive() // a cancelled call surfaces as IOException
            throw ModelException(null, "Network error: ${e.message}", afterOutput = listener.firstOutputNs != 0L, failure = ModelFailure.NETWORK)
        }
    }

    private fun timed(turn: ModelTurn, listener: Listener) =
        turn.copy(firstByteMs = listener.ms(listener.firstByteNs), firstOutputMs = listener.ms(listener.firstOutputNs))

    /** Returns the final turn on `response.completed`, throws on failure events, else null. */
    private fun handleEvent(event: SseEvent, listener: Listener): ModelTurn? {
        var parsed: JsonObject? = null
        fun payload(): JsonObject? = parsed ?: runCatching {
            json.parseToJsonElement(event.data).jsonObject
        }.getOrNull().also { parsed = it }

        val type = event.event ?: payload()?.get("type")?.jsonPrimitive?.contentOrNull
        when (type) {
            "response.output_text.delta" -> {
                val delta = payload()?.get("delta")?.jsonPrimitive?.contentOrNull
                listener.output()
                if (!delta.isNullOrEmpty()) listener.onTextDelta(delta)
            }
            "response.output_item.added", "response.output_item.done" -> {
                listener.output()
                val item = payload()?.get("item") as? JsonObject
                item?.let(WebSearch::parseCall)?.let { listener.search(it, done = type == "response.output_item.done") }
                if (item != null && type == "response.output_item.done") listener.doneItems += item
            }
            // A citation the model writes in a function call's arguments (the answer it passes to finish) is reported
            // only by this event: the call's item has no annotations.
            "response.output_text.annotation.added" -> (payload()?.get("annotation") as? JsonObject)
                ?.takeIf { (it["type"] as? JsonPrimitive)?.contentOrNull == "url_citation" }
                ?.let(WebSearch::link)?.let { listener.cited += it }
            "response.completed" -> return parse(event.data, listener.doneItems, listener.cited, parsed)
            "response.incomplete" -> return incomplete(event.data, listener.doneItems, listener.cited, parsed)
            "response.failed", "error" -> {
                val err = failureError(event.data, parsed)
                val message = (err?.get("message") as? JsonPrimitive)?.contentOrNull ?: event.data.take(ERROR_BODY_LIMIT)
                val code = (err?.get("code") as? JsonPrimitive)?.contentOrNull ?: (err?.get("type") as? JsonPrimitive)?.contentOrNull
                throw ModelException(null, message, code = code, afterOutput = listener.firstOutputNs != 0L)
            }
        }
        return null
    }

    private fun failureError(data: String, parsed: JsonObject? = null): JsonObject? = try {
        val root = parsed ?: json.parseToJsonElement(data).jsonObject
        (root["response"] as? JsonObject)?.get("error") as? JsonObject ?: root["error"] as? JsonObject ?: root
    } catch (e: Exception) {
        null
    }

    /**
     * A response that stopped early (`response.incomplete`). Cut at max_output_tokens, what it finished is returned;
     * any other reason (a content filter, ...) or nothing usable is a final error: the same request would stop the
     * same way, so it is not retried.
     */
    private fun incomplete(data: String, streamed: List<JsonElement>, cited: List<Citation>, parsed: JsonObject? = null): ModelTurn {
        val response = try {
            decodeCompleted(data, parsed)?.response
        } catch (_: Exception) {
            null
        }
        val reason = response?.incompleteDetails?.reason ?: "unknown"
        if (reason == "max_output_tokens" && response != null) {
            val turn = try { parseResponse(response, streamed, cited) } catch (e: ModelException) { null }
            if (turn != null && (turn.text != null || turn.calls.isNotEmpty())) return turn
        }
        throw ModelException(200, "The model stopped early ($reason)", code = "incomplete:$reason", retryable = false, failure = ModelFailure.STOPPED_EARLY)
    }

    /** Decodes only `output`, `usage`, and `incomplete_details` so echoed `tools`/`instructions` are skipped by the lexer. */
    private fun decodeCompleted(data: String, parsed: JsonObject?): CompletedEvent? =
        if (parsed != null) json.decodeFromJsonElement(CompletedEvent.serializer(), parsed)
        else json.decodeFromString(CompletedEvent.serializer(), data)

    /**
     * [data] is the `response.completed` event payload; [streamed] stands in when its `output` is empty. [cited] are
     * the pages the stream's annotation events named.
     */
    private fun parse(data: String, streamed: List<JsonElement>, cited: List<Citation>, parsed: JsonObject? = null): ModelTurn {
        val response = try {
            decodeCompleted(data, parsed)?.response ?: error("missing response")
        } catch (e: Exception) {
            throw ModelException(200, "Failed to parse response: ${e.message}", failure = ModelFailure.BAD_RESPONSE)
        }
        return parseResponse(response, streamed, cited)
    }

    private fun parseResponse(root: CompletedResponse, streamed: List<JsonElement>, cited: List<Citation>): ModelTurn {
        try {
            val text = StringBuilder()
            var hasText = false
            val calls = mutableListOf<InputItem.FunctionCall>()
            val reasoning = mutableListOf<InputItem.Reasoning>()
            val output = root.output?.takeIf { it.isNotEmpty() } ?: JsonArray(streamed)
            for (item in output) {
                val obj = item.jsonObject
                when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                    "message" -> for (part in obj["content"]?.jsonArray.orEmpty()) {
                        val p = part.jsonObject
                        if (p["type"]?.jsonPrimitive?.contentOrNull == "output_text") {
                            p["text"]?.jsonPrimitive?.contentOrNull?.let { text.append(it); hasText = true }
                        }
                    }
                    // Kept (without the id, which names nothing on an unstored response) only when encrypted.
                    "reasoning" -> if (obj["encrypted_content"] != null) reasoning += InputItem.Reasoning(JsonObject(obj - "id" - "status"))
                    "function_call" -> calls += InputItem.FunctionCall(
                        callId = obj.getValue("call_id").jsonPrimitive.content,
                        name = obj.getValue("name").jsonPrimitive.content,
                        argumentsJson = obj["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}",
                        // A call from a namespace goes back with it, or the next request does not match it.
                        extra = (obj["namespace"] as? JsonPrimitive)?.contentOrNull?.let { ns -> buildJsonObject { put("namespace", ns) } },
                    )
                }
            }
            val usage = root.usage?.let { u ->
                val inTok = u.inputTokens
                val outTok = u.outputTokens
                val cached = u.inputTokensDetails?.cachedTokens ?: 0
                if (inTok != null && outTok != null) Usage(inTok, outTok, cached) else null
            }
            // Each search item carries its result URLs when the request asked for them (SEARCH_SOURCES).
            val searches = output.mapNotNull { (it as? JsonObject)?.let(WebSearch::parseCall) }.toMutableList()
            // URLs a completed stream item listed are kept when the final output leaves its search out or lists it
            // without them. The run joins searches by ID, so an item without one is left as the final output has it.
            for (item in streamed) {
                val call = (item as? JsonObject)?.let(WebSearch::parseCall) ?: continue
                if (call.id == null || call.sources.isEmpty()) continue
                val index = searches.indexOfFirst { it.id == call.id }
                if (index < 0) {
                    searches += call
                } else {
                    val final = searches[index]
                    searches[index] = final.copy(sources = (final.sources + call.sources).withUniqueUrls())
                }
            }
            // A citation on a completed stream item is kept even when the final output leaves it out.
            val citations = (WebSearch.citations(JsonArray(streamed + output)) + cited).withUniqueUrls()
            return ModelTurn(if (hasText) text.toString() else null, calls, usage, citations, reasoning = reasoning, searches = searches)
        } catch (e: Exception) {
            throw ModelException(200, "Failed to parse response: ${e.message}", failure = ModelFailure.BAD_RESPONSE)
        }
    }

    private fun appendItemChunks(chunks: MutableList<JsonChunk>, item: InputItem) {
        // Never retain large base64 screenshots in the per-run cache after AgentLoop drops old images.
        when (item) {
            is InputItem.UserImage -> {
                chunks += ITEM_USER_IMAGE_PREFIX
                chunks.addDataUrlJson(item.mime, item.base64)
                chunks += ITEM_CONTENT_SUFFIX
                return
            }
            is InputItem.UserText if item.images.isNotEmpty() -> {
                chunks += ITEM_USER_CONTENT_OPEN
                var first = true
                if (item.text.isNotEmpty()) {
                    chunks += PART_INPUT_TEXT_OPEN
                    chunks += JsonChunk.Bytes(ChunkedJsonBody.jsonStringBytes(item.text))
                    chunks += ChunkedJsonBody.CLOSE_OBJECT
                    first = false
                }
                for (image in item.images) {
                    if (!first) chunks += ChunkedJsonBody.COMMA
                    first = false
                    chunks += PART_INPUT_IMAGE_OPEN
                    chunks.addDataUrlJson(image.mime, image.base64)
                    chunks += ChunkedJsonBody.CLOSE_OBJECT
                }
                chunks += ITEM_ARRAY_CLOSE
                return
            }
            else -> Unit
        }
        val bytes = synchronized(itemBytesCache) {
            itemBytesCache[item]?.let { return@synchronized it }
            if (itemBytesCache.size >= MAX_CACHED_ITEMS) itemBytesCache.clear()
            item.toJsonBytes().also { itemBytesCache[item] = it }
        }
        chunks += JsonChunk.Bytes(bytes)
    }

    private fun InputItem.toJsonBytes(): ByteArray = when (this) {
        is InputItem.UserText -> message("user", "input_text", "text", text).toString().toByteArray(Charsets.UTF_8)
        is InputItem.AssistantText -> message("assistant", "output_text", "text", text).toString().toByteArray(Charsets.UTF_8)
        is InputItem.DeveloperText -> message("developer", "input_text", "text", text).toString().toByteArray(Charsets.UTF_8)
        is InputItem.FunctionCall -> buildJsonObject {
            put("type", "function_call")
            put("call_id", callId)
            put("name", name)
            (extra?.get("namespace") as? JsonPrimitive)?.let { put("namespace", it) }
            put("arguments", argumentsJson)
        }.toString().toByteArray(Charsets.UTF_8)
        is InputItem.Reasoning -> raw.toString().toByteArray(Charsets.UTF_8)
        is InputItem.FunctionOutput -> buildJsonObject {
            put("type", "function_call_output")
            put("call_id", callId)
            put("output", output)
        }.toString().toByteArray(Charsets.UTF_8)
        is InputItem.UserImage -> error("UserImage streams directly")
    }

    private fun message(role: String, partType: String, field: String, value: String) = buildJsonObject {
        put("role", role)
        put("content", JsonArray(listOf(buildJsonObject {
            put("type", partType)
            put(field, value)
        })))
    }

    private fun JsonObject.isOpenAiReasoning() = (this["type"] as? JsonPrimitive)?.contentOrNull == "reasoning"

    internal companion object {
        val JSON_MEDIA_TYPE = ChunkedJsonBody.JSON_MEDIA_TYPE
        private const val ENCRYPTED_REASONING = "reasoning.encrypted_content"
        private const val SEARCH_SOURCES = "web_search_call.action.sources"

        private val FIELD_MODEL = ChunkedJsonBody.bytes("""{"model":""")
        private val FIELD_INSTRUCTIONS = ChunkedJsonBody.bytes(""","instructions":""")
        private val FIELD_INPUT_OPEN = ChunkedJsonBody.bytes(""","input":[""")
        private val FIELD_INCLUDE_BOTH = ChunkedJsonBody.bytes(""","include":["$ENCRYPTED_REASONING","$SEARCH_SOURCES"]""")
        private val FIELD_INCLUDE_REASONING = ChunkedJsonBody.bytes(""","include":["$ENCRYPTED_REASONING"]""")
        private val FIELD_INCLUDE_SOURCES = ChunkedJsonBody.bytes(""","include":["$SEARCH_SOURCES"]""")
        private val FIELD_TOOLS = ChunkedJsonBody.bytes(""","tools":""")
        private val FIELD_STORE_STREAM = ChunkedJsonBody.bytes(""","store":false,"stream":true""")
        private val FIELD_PARALLEL_TOOLS = ChunkedJsonBody.bytes(""","parallel_tool_calls":true""")
        private val FIELD_REASONING_OPEN = ChunkedJsonBody.bytes(""","reasoning":{"effort":""")
        private val FIELD_PROMPT_CACHE_KEY = ChunkedJsonBody.bytes(""","prompt_cache_key":""")
        private val FIELD_TEXT_VERBOSITY_OPEN = ChunkedJsonBody.bytes(""","text":{"verbosity":""")
        private val FIELD_SERVICE_TIER_PRIORITY = ChunkedJsonBody.bytes(""","service_tier":"priority"""")
        private val ITEM_USER_IMAGE_PREFIX = ChunkedJsonBody.bytes("""{"role":"user","content":[{"type":"input_image","image_url":""")
        private val ITEM_CONTENT_SUFFIX = ChunkedJsonBody.bytes("""}]}""")
        private val ITEM_USER_CONTENT_OPEN = ChunkedJsonBody.bytes("""{"role":"user","content":[""")
        private val PART_INPUT_TEXT_OPEN = ChunkedJsonBody.bytes("""{"type":"input_text","text":""")
        private val PART_INPUT_IMAGE_OPEN = ChunkedJsonBody.bytes("""{"type":"input_image","image_url":""")
        private val ITEM_ARRAY_CLOSE = ChunkedJsonBody.bytes("""]}""")
        private val WEB_SEARCH_TOOL_BYTES = WebSearch.TOOL.toString().toByteArray(Charsets.UTF_8)
        private const val MAX_CACHED_TOOL_SPECS = 256
        private val toolSpecBytesCache = IdentityHashMap<ToolSpec, ByteArray>()

        private fun cachedToolSpecBytes(spec: ToolSpec): ByteArray = synchronized(toolSpecBytesCache) {
            toolSpecBytesCache[spec]?.let { return it }
            if (toolSpecBytesCache.size >= MAX_CACHED_TOOL_SPECS) toolSpecBytesCache.clear()
            buildJsonObject {
                put("type", "function")
                put("name", spec.name)
                put("description", spec.description)
                put("parameters", spec.parameters)
                // Our schemas are not strict-mode compatible (optional properties, free-form batch args).
                put("strict", false)
            }.toString().toByteArray(Charsets.UTF_8).also { toolSpecBytesCache[spec] = it }
        }

        private val NAMESPACE_PREFIX = """{"type":"namespace","name":"phone","description":"The assistant's tools.","tools":[""".toByteArray(Charsets.UTF_8)
        private val NAMESPACE_SUFFIX = "]}".toByteArray(Charsets.UTF_8)

        /** Error types that name the case better than the code beside them. */
        private val KNOWN_CODES = setOf("usage_limit_reached", "usage_not_included", "insufficient_quota")

        /**
         * The wait a 429 or 5xx asks for, in ms: retry-after-ms, Retry-After (seconds or an HTTP date), else the
         * longer of the x-ratelimit-reset-* headers ("1s", "6m0s", "250ms"). Null when none is given.
         */
        fun retryAfterMs(header: (String) -> String?): Long? {
            header("retry-after-ms")?.trim()?.toDoubleOrNull()?.let { return it.toLong().coerceAtLeast(0) }
            header("retry-after")?.trim()?.let { v ->
                v.toDoubleOrNull()?.let { return (it * 1000).toLong().coerceAtLeast(0) }
                try {
                    val at = java.time.ZonedDateTime.parse(v, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    return (at.toInstant().toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(0)
                } catch (e: Exception) {
                    // neither seconds nor a date
                }
            }
            return listOfNotNull(header("x-ratelimit-reset-requests"), header("x-ratelimit-reset-tokens"))
                .mapNotNull { duration(it) }.maxOrNull()
        }

        private val DURATION_PART = Regex("([0-9]+(?:\\.[0-9]+)?)(ms|h|m|s)")

        /** "6m0s", "1.5s", "250ms" or plain seconds, in ms; null when it is not such a duration. */
        fun duration(text: String): Long? {
            val t = text.trim()
            if (t.isEmpty()) return null
            t.toDoubleOrNull()?.let { return (it * 1000).toLong() }
            val parts = DURATION_PART.findAll(t).toList()
            if (parts.isEmpty() || parts.joinToString("") { it.value } != t) return null
            return parts.sumOf { m ->
                val n = m.groupValues[1].toDouble()
                when (m.groupValues[2]) {
                    "h" -> n * 3_600_000
                    "m" -> n * 60_000
                    "s" -> n * 1000
                    else -> n
                }
            }.toLong()
        }
        const val ERROR_BODY_LIMIT = 500
        private const val MAX_CACHED_ITEMS = 512

        const val UNSUPPORTED_CAPABILITY = "subscription_sharing_unsupported_capability"

        /** The namespace the tools go in when a backend takes no top-level function tools (the ChatGPT plan route). */
        const val NAMESPACE = "phone"

        /** Request fields that may be left out when a backend rejects them. */
        private val DROPPABLE = setOf("prompt_cache_key", "service_tier", "parallel_tool_calls", "include", "text", "tools", "reasoning")

        /** baseUrl|model|field entries a backend rejected as unsupported; not sent to it again this session. */
        val rejected: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        private val PLAN_UNSUPPORTED get() = tr(
            "This request isn't supported on the ChatGPT plan. Try another model or Gemini",
            "ChatGPT 요금제로는 이 요청을 쓸 수 없어요. 다른 모델이나 Gemini로 시도해 주세요",
        )

        /**
         * A ChatGPT plan error said in words the user can act on (errors-and-recovery page), or null to handle [e] as
         * usual. Plan limits and eligibility are not retried: the same request would fail the same way.
         */
        fun planFailure(e: ModelException): ModelException? {
            val manage = "chatgpt.com/settings/usage"
            return when (e.code) {
                ModelException.PLAN_USAGE_LIMIT -> ModelException(
                    // The limit may be the plan's or just this app's, so neither is claimed; no reset time is known.
                    429, tr("Usage limit reached for your ChatGPT plan or this app. See $manage", "ChatGPT 요금제 또는 이 앱의 사용량 한도에 도달했어요. $manage 에서 확인해 주세요"),
                    code = e.code, retryable = false,
                )
                "subscription_sharing_user_not_eligible" -> ModelException(
                    403, tr("This ChatGPT account or workspace can't use its plan in apps", "이 ChatGPT 계정이나 워크스페이스는 앱에서 요금제를 쓸 수 없어요"),
                    code = e.code, retryable = false,
                )
                "subscription_sharing_route_not_supported", "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context" -> ModelException(
                    403, tr("The ChatGPT plan sign-in isn't set up right (${e.code}). Please sign in again", "ChatGPT 요금제 로그인 설정에 문제가 있어요 (${e.code}). 다시 로그인해 주세요"),
                    code = e.code, retryable = false,
                )
                "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable" -> ModelException(
                    503, tr("ChatGPT plan usage is unavailable right now. Try again shortly", "지금은 ChatGPT 요금제 사용이 잠시 안 돼요. 잠시 후 다시 시도해 주세요"),
                    code = e.code,
                )
                else -> if (e.status == 403 && e.code == null) ModelException(
                    403, tr("The ChatGPT plan can't be used for this request (account, region or policy)", "이 요청에는 ChatGPT 요금제를 쓸 수 없어요 (계정·지역·정책)"),
                    retryable = false,
                ) else null
            }
        }

        /** baseUrl|model pairs whose backend rejected text.verbosity; it is not sent to them again this session. */
        val noVerbosity: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** baseUrl|model pairs whose backend rejected encrypted reasoning; this session runs those without it. */
        val noReasoningCarry: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    }
}
