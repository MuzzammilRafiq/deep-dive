package com.phoneuse.live

import com.phoneuse.log.AppLog
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/**
 * Gemini Live over a WebSocket. [connect] only starts dialing: the session is usable from
 * [LiveServerEvent.SetupComplete] on, and whatever is sent before that is dropped, since Gemini closes a session that
 * gets anything ahead of its setup. A connection that fails or is ended by Gemini emits one [LiveServerEvent.Closed];
 * our own [close] emits nothing.
 */
class GeminiLiveClient internal constructor(
    private val http: OkHttpClient,
    private val endpoint: String,
    private val decodeAudio: Boolean = true,
) : LiveTransport {
    constructor(http: OkHttpClient, decodeAudio: Boolean = true) : this(http, ENDPOINT, decodeAudio)

    // The buffer grows on demand. A reply arrives faster than it plays, and losing a tool call or a turn's end to a
    // burst of audio would leave the call stuck, so nothing is ever dropped.
    private val _events = MutableSharedFlow<LiveServerEvent>(extraBufferCapacity = Int.MAX_VALUE)
    override val events: SharedFlow<LiveServerEvent> = _events.asSharedFlow()

    private val current = AtomicReference<Connection?>(null)

    /** The session is set up and takes audio, text and tool responses. */
    override val isOpen: Boolean get() = current.get()?.ready == true

    override suspend fun connect(apiKey: String, config: LiveSetupConfig) {
        close()
        val connection = Connection(buildSetupJson(config))
        AppLog.i(LOG) { "dialing Gemini Live: ${config.model}, voice ${config.voiceName}, thinking ${config.thinkingLevel ?: "default"}, resuming: ${config.resumptionHandle != null}\ntools: ${config.tools.joinToString { it.name }}\n\n${config.systemInstruction}" }
        current.set(connection)
        val client = http.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url("$endpoint?key=${URLEncoder.encode(apiKey.trim(), "UTF-8")}").build()
        val socket = client.newWebSocket(request, connection)
        connection.socket = socket
        // Hung up (or dialed again) in the meantime.
        if (current.get() !== connection) socket.cancel()
    }

    override fun sendAudioPcm16(pcm16kMono: ByteArray) {
        if (pcm16kMono.isEmpty()) return
        val socket = current.get()?.takeIf { it.ready }?.socket ?: return
        // Drop late microphone samples, never a tool's matching image.
        val sent = socket.queueSize() <= MAX_QUEUED_AUDIO_BYTES && socket.send(mediaJson("audio", "audio/pcm;rate=16000", pcm16kMono))
        countMic(pcm16kMono.size, sent)
    }

    // The mic thread's own counts: its pieces come ten or more a second, so they are logged summed up.
    private var micBytes = 0L
    private var micLost = 0L
    private var micLoggedAt = 0L

    private fun countMic(bytes: Int, sent: Boolean) {
        if (!AppLog.on) return
        if (sent) micBytes += bytes else micLost += bytes
        val now = System.nanoTime()
        if (micLoggedAt == 0L) micLoggedAt = now
        if (now - micLoggedAt < MIC_LOG_NS) return
        val lost = micLost
        val text = "mic: ${micBytes / 1024} KB sent" + (if (lost > 0) ", ${lost / 1024} KB DROPPED (the connection is too slow)" else "") + " in the last ${(now - micLoggedAt) / 1_000_000_000} s"
        micLoggedAt = now
        micBytes = 0
        micLost = 0
        if (lost > 0) AppLog.w(LOG) { text } else AppLog.v(LOG) { text }
    }

    override fun sendImageJpeg(jpeg: ByteArray): Boolean =
        current.get()?.takeIf { it.ready }?.socket?.let { enqueueImage(it, jpeg) } ?: false

    internal fun enqueueImage(socket: WebSocket, jpeg: ByteArray): Boolean {
        if (jpeg.isEmpty()) return false
        val frame = mediaJson("video", "image/jpeg", jpeg)
        // Base64 JSON is ASCII. Leave headroom for the response below OkHttp's 16 MiB hard limit.
        if (socket.queueSize() + frame.length > 15L * 1024 * 1024) {
            AppLog.w(LOG) { "picture not sent: ${socket.queueSize() / 1024} KB still wait on the connection" }
            return false
        }
        return socket.send(frame).also { AppLog.d(LOG) { "→ picture ${jpeg.size / 1024} KB, accepted=$it" } }
    }

    override fun sendClientText(text: String, turnComplete: Boolean) {
        send(clientTextJson(text, turnComplete))
    }

    override fun sendToolResponse(response: LiveToolResponse) {
        send(toolResponseJson(response))
    }

    override fun close() {
        val connection = current.getAndSet(null) ?: return
        connection.ready = false
        connection.socket?.let { if (!it.close(1000, null)) it.cancel() }
    }

    private fun send(json: String) {
        val sent = current.get()?.takeIf { it.ready }?.socket?.send(json) == true
        if (sent) AppLog.d(LOG) { "→ $json" } else AppLog.w(LOG) { "not sent, the session is not open: $json" }
    }

    private inner class Connection(private val setup: String) : WebSocketListener() {
        @Volatile var socket: WebSocket? = null
        @Volatile var ready = false

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
            AppLog.d(LOG) { "connected (HTTP ${response.code}); sending the setup\n$setup" }
            if (current.get() === this) webSocket.send(setup) else webSocket.cancel()
        }

        override fun onMessage(webSocket: WebSocket, text: String) = receive(text)

        // Gemini sends its JSON in binary frames.
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = receive(bytes.utf8())

        private var audioPieces = 0

        private fun receive(raw: String) {
            val events = parseServerMessage(raw)
            logReceived(raw, events)
            for (event in events) {
                if (current.get() !== this) return
                if (event is LiveServerEvent.SetupComplete) ready = true
                _events.tryEmit(event)
            }
        }

        /** Everything but the voice itself, which comes in many large pieces and is only counted. */
        private fun logReceived(raw: String, events: List<LiveServerEvent>) {
            if (!AppLog.on) return
            if (events.any { it is LiveServerEvent.AudioDelta }) {
                audioPieces++
                val rest = events.filter { it !is LiveServerEvent.AudioDelta }
                if (rest.isNotEmpty()) AppLog.d(LOG) { "← voice, and ${rest.joinToString()}" }
                return
            }
            val pieces = audioPieces
            audioPieces = 0
            AppLog.d(LOG) { "← " + (if (pieces > 0) "(after $pieces pieces of voice) " else "") + raw.trim() }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            AppLog.d(LOG) { "Gemini is closing the connection: $code $reason" }
            webSocket.close(1000, null)
            finish(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = finish(code, reason)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            // Our own hang-up cancels the socket, which also ends here.
            if (current.get() === this) AppLog.e(LOG, t) { "the connection to Gemini failed: $t, HTTP ${response?.code}" }
            else AppLog.d(LOG) { "an old connection ended: $t" }
            // A refused handshake has no close code of its own.
            val refused = response != null && response.code != 101
            finish(
                code = if (refused) 1008 else 1006,
                reason = if (refused) "HTTP ${response.code} ${response.message}".trim() else t.message.orEmpty(),
            )
        }

        private fun finish(code: Int, reason: String) {
            val connected = ready
            ready = false
            if (!current.compareAndSet(this, null)) return
            _events.tryEmit(LiveServerEvent.Closed(code, reason, explainClose(code, reason, connected)))
        }
    }

    internal fun buildSetupJson(config: LiveSetupConfig): String {
        val thinking = config.thinkingLevel != null || config.model.contains("thinking", ignoreCase = true)
        return buildJsonObject {
            putJsonObject("setup") {
                put("model", if (config.model.startsWith("models/")) config.model else "models/${config.model}")
                putJsonObject("generationConfig") {
                    putJsonArray("responseModalities") { add("AUDIO") }
                    putJsonObject("speechConfig") {
                        putJsonObject("voiceConfig") {
                            putJsonObject("prebuiltVoiceConfig") { put("voiceName", config.voiceName) }
                        }
                    }
                    if (thinking) {
                        putJsonObject("thinkingConfig") {
                            put("thinkingLevel", config.thinkingLevel ?: "LOW")
                            put("includeThoughts", true)
                        }
                    }
                }
                if (config.systemInstruction.isNotBlank()) {
                    putJsonObject("systemInstruction") {
                        putJsonArray("parts") { addJsonObject { put("text", config.systemInstruction) } }
                    }
                }
                if (config.tools.isNotEmpty()) {
                    putJsonArray("tools") {
                        addJsonObject {
                            putJsonArray("functionDeclarations") {
                                for (tool in config.tools) addJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    if (tool.parametersSchema.isNotEmpty()) put("parametersJsonSchema", tool.parametersSchema)
                                    // Thinking models reject async functions.
                                    if (tool.nonBlocking && !thinking) put("behavior", "NON_BLOCKING")
                                }
                            }
                        }
                    }
                }
                putJsonObject("inputAudioTranscription") {}
                putJsonObject("outputAudioTranscription") {}
                config.endOfSpeechSilenceMs?.let { silenceMs ->
                    putJsonObject("realtimeInputConfig") {
                        putJsonObject("automaticActivityDetection") {
                            put("disabled", false)
                            put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                            put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                            put("prefixPaddingMs", VAD_PREFIX_PADDING_MS)
                            put("silenceDurationMs", silenceMs)
                        }
                    }
                }
                // Without it a long call outgrows the context window and the free tier's tokens per minute.
                // Its own default waits for 80% of the window: each step resends everything before it, screens included.
                putJsonObject("contextWindowCompression") {
                    put("triggerTokens", config.compressTriggerTokens)
                    putJsonObject("slidingWindow") { put("targetTokens", config.compressTargetTokens) }
                }
                putJsonObject("sessionResumption") { config.resumptionHandle?.let { put("handle", it) } }
            }
        }.toString()
    }

    /** Zero-JsonObject framing for high-frequency mic PCM chunks and JPEG frames. */
    internal fun mediaJson(field: String, mimeType: String, data: ByteArray): String {
        val encoded = Base64.getEncoder().encodeToString(data)
        return StringBuilder(48 + field.length + mimeType.length + encoded.length)
            .append("{\"realtimeInput\":{\"")
            .append(field)
            .append("\":{\"mimeType\":\"")
            .append(mimeType)
            .append("\",\"data\":\"")
            .append(encoded)
            .append("\"}}}")
            .toString()
    }

    internal fun clientTextJson(text: String, turnComplete: Boolean): String = buildJsonObject {
        putJsonObject("clientContent") {
            putJsonArray("turns") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("parts") { addJsonObject { put("text", text) } }
                }
            }
            put("turnComplete", turnComplete)
        }
    }.toString()

    internal fun toolResponseJson(response: LiveToolResponse): String = buildJsonObject {
        putJsonObject("toolResponse") {
            putJsonArray("functionResponses") {
                addJsonObject {
                    put("id", response.id)
                    put("name", response.name)
                    put("response", response.response)
                    response.willContinue?.let { put("willContinue", it) }
                    response.scheduling?.let { put("scheduling", it.name) }
                }
            }
        }
    }.toString()

    /** One message can carry several events; one that isn't readable carries none. */
    internal fun parseServerMessage(rawJson: String): List<LiveServerEvent> {
        val root = try {
            Json.parseToJsonElement(rawJson) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return emptyList()
        return buildList {
            if (root["setupComplete"] is JsonObject) add(LiveServerEvent.SetupComplete)
            when (root.obj("voiceActivity")?.text("type")) {
                "ACTIVITY_START" -> add(LiveServerEvent.UserVoice(speaking = true))
                "ACTIVITY_END" -> add(LiveServerEvent.UserVoice(speaking = false))
            }
            root.obj("serverContent")?.let { addContent(it) }
            root.obj("toolCall")?.objects("functionCalls")
                ?.mapNotNull { call ->
                    val name = call.text("name") ?: return@mapNotNull null
                    LiveToolCall(call.text("id").orEmpty(), name, call.obj("args") ?: JsonObject(emptyMap()))
                }
                ?.takeIf { it.isNotEmpty() }
                ?.let { add(LiveServerEvent.ToolCalls(it)) }
            (root.obj("toolCallCancellation")?.get("ids") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.takeIf { it.isNotEmpty() }
                ?.let { add(LiveServerEvent.ToolCallCancellation(it)) }
            root.obj("goAway")?.let { add(LiveServerEvent.GoAway(it.text("timeLeft"))) }
            root.obj("sessionResumptionUpdate")?.let {
                add(LiveServerEvent.SessionResumptionUpdate(it.text("newHandle"), it.flag("resumable")))
            }
        }
    }

    private fun MutableList<LiveServerEvent>.addContent(content: JsonObject) {
        content.obj("inputTranscription")?.text("text")?.takeIf { it.isNotEmpty() }
            ?.let { add(LiveServerEvent.InputTranscript(it)) }
        val spoken = content.obj("outputTranscription")?.text("text")?.takeIf { it.isNotEmpty() }
        for (part in content.obj("modelTurn")?.objects("parts").orEmpty()) {
            val text = part.text("text").orEmpty()
            if (part.flag("thought")) {
                if (text.isNotEmpty()) add(LiveServerEvent.ThoughtDelta(text))
                continue
            }
            audioOf(part)?.let { add(LiveServerEvent.AudioDelta(it)) }
            // The transcription says the same as the text part.
            if (text.isNotEmpty() && spoken == null) add(LiveServerEvent.OutputTranscript(text))
        }
        spoken?.let { add(LiveServerEvent.OutputTranscript(it)) }
        // After the audio, so that what the user just talked over is flushed too.
        if (content.flag("interrupted")) add(LiveServerEvent.Interrupted)
        if (content.flag("turnComplete")) add(LiveServerEvent.TurnComplete)
    }

    private fun audioOf(part: JsonObject): ByteArray? {
        val inline = part.obj("inlineData") ?: return null
        if (inline.text("mimeType")?.startsWith("audio/pcm", ignoreCase = true) != true) return null
        val data = inline.text("data").orEmpty()
        if (data.isEmpty()) return null
        // When speaker playback is muted, skip Base64 decoding MBs of discarded PCM while keeping AudioDelta signaling.
        if (!decodeAudio) return EMPTY_AUDIO
        return try {
            Base64.getDecoder().decode(data).takeIf { it.isNotEmpty() }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
    private fun JsonObject.objects(key: String): List<JsonObject>? = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>()
    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.flag(key: String): Boolean = (get(key) as? JsonPrimitive)?.booleanOrNull == true

    companion object {
        private const val LOG = "gemini"
        private const val MIC_LOG_NS = 10_000_000_000L
        private const val ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val MAX_QUEUED_AUDIO_BYTES = 512 * 1024L
        private const val VAD_PREFIX_PADDING_MS = 120
        private val EMPTY_AUDIO = ByteArray(0)

        // Whole words: "rate" is also in "bidiGenerateContent", which Gemini names when it doesn't know a model.
        private val QUOTA = Regex("""quota|\brate\b|exhausted|\b429\b""", RegexOption.IGNORE_CASE)
        private val BAD_KEY = Regex("""api[ _]key|\b401\b|unauthenticated""", RegexOption.IGNORE_CASE)
        private val NO_MODEL = Regex("""models?/\S+ (is )?not (found|supported)""", RegexOption.IGNORE_CASE)

        /** What a close code means in practice; Gemini's own reason is often just "Internal error encountered.". */
        internal fun explainClose(code: Int, reason: String, connected: Boolean): String = when {
            QUOTA.containsMatchIn(reason) -> "Gemini rate limit or quota reached. Wait a minute and call again."
            BAD_KEY.containsMatchIn(reason) -> "Gemini rejected the API key. Check it in Settings."
            NO_MODEL.containsMatchIn(reason) -> "This Gemini Live model isn't available to your API key. Pick another in Settings."
            code == 1000 -> "Gemini ended the session (time limit?)."
            code == 1006 && connected -> "The connection to Gemini dropped. Check your network and call again."
            code == 1006 -> "Couldn't reach Gemini. Check your internet connection and try again."
            code == 1007 -> "Gemini rejected the call's setup (model, tools or instructions)."
            code == 1008 -> "Gemini refused the call (API key, model access or quota)."
            code == 1011 && connected -> "Gemini failed on its side mid-call. This is usually temporary; call again."
            code == 1011 -> "Gemini failed while setting up the call. If it keeps happening, check the model and tools."
            reason.isNotBlank() -> "Gemini closed the connection ($code: $reason)."
            else -> "Gemini closed the connection ($code)."
        }
    }
}
