package com.deep.dive.live

import com.deep.dive.log.AppLog
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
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
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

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
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(10, TimeUnit.SECONDS) // A dead connection shows after two of these at most.
            .build()
        val request = Request.Builder().url("$endpoint?key=${URLEncoder.encode(apiKey.trim(), "UTF-8")}").build()
        val socket = client.newWebSocket(request, connection)
        connection.socket = socket
        // Hung up (or dialed again) in the meantime.
        if (current.get() !== connection) socket.cancel()
    }

    override fun sendAudioPcm16(pcm16kMono: ByteArray) = sendAudioPcm16(pcm16kMono, pcm16kMono.size)

    override fun sendAudioPcm16(pcm16kMono: ByteArray, length: Int) {
        if (length <= 0) return
        val socket = current.get()?.takeIf { it.ready }?.socket ?: return
        // Drop late microphone samples, never a tool's matching image.
        val sent = enqueueAudio(socket, pcm16kMono, length)
        countMic(length, sent)
    }

    internal fun enqueueAudio(socket: WebSocket, pcm16kMono: ByteArray, length: Int = pcm16kMono.size): Boolean =
        socket.queueSize() <= MAX_QUEUED_AUDIO_BYTES &&
            socket.send(mediaJson("audio", "audio/pcm;rate=16000", pcm16kMono, length))

    // Guarded by micCountLock: updated from both vd-live-mic and keepAlive on the controller dispatcher.
    private val micCountLock = Any()
    private var micBytes = 0L
    private var micLost = 0L
    private var micLoggedAt = 0L

    private fun countMic(bytes: Int, sent: Boolean) {
        if (!AppLog.on) return
        val logLine: Pair<Boolean, String>? = synchronized(micCountLock) {
            if (sent) micBytes += bytes else micLost += bytes
            val now = System.nanoTime()
            if (micLoggedAt == 0L) micLoggedAt = now
            if (now - micLoggedAt < MIC_LOG_NS) {
                null
            } else {
                val lost = micLost
                val text = "mic: ${micBytes / 1024} KB sent" +
                    (if (lost > 0) ", ${lost / 1024} KB DROPPED (the connection is too slow)" else "") +
                    " in the last ${(now - micLoggedAt) / 1_000_000_000} s"
                micLoggedAt = now
                micBytes = 0
                micLost = 0
                (lost > 0) to text
            }
        }
        if (logLine != null) {
            if (logLine.first) AppLog.w(LOG) { logLine.second } else AppLog.v(LOG) { logLine.second }
        }
    }

    override fun sendAudioStreamEnd() {
        send(AUDIO_STREAM_END)
    }

    override fun sendImageJpeg(jpeg: ByteArray): Boolean =
        current.get()?.takeIf { it.ready }?.socket?.let { enqueueImage(it, jpeg) } ?: false

    internal fun enqueueImage(socket: WebSocket, jpeg: ByteArray): Boolean {
        if (jpeg.isEmpty()) return false
        val frame = mediaJson("video", "image/jpeg", jpeg)
        // Cap queued images well below OkHttp's 16 MiB limit so stale screenshots never pile up and starve mic audio.
        if (socket.queueSize() + frame.length > MAX_QUEUED_IMAGE_BYTES) {
            AppLog.w(LOG) { "picture not sent: ${socket.queueSize() / 1024} KB still wait on the connection" }
            return false
        }
        return socket.send(frame).also { AppLog.d(LOG) { "→ picture ${jpeg.size / 1024} KB, accepted=$it" } }
    }

    override fun sendClientText(text: String, turnComplete: Boolean): Boolean = send(clientTextJson(text, turnComplete))

    override fun sendToolResponse(response: LiveToolResponse): Boolean = send(toolResponseJson(response))

    override fun close() {
        val connection = current.getAndSet(null) ?: return
        val wasReady = connection.ready
        connection.ready = false
        // Cancel immediately if the handshake never finished or socket is dead so reader threads don't hang 10-20s.
        connection.socket?.let { if (!wasReady || !it.close(1000, null)) it.cancel() }
    }

    private fun send(json: String): Boolean {
        val socket = current.get()?.takeIf { it.ready }?.socket
        val sent = if (socket != null && socket.queueSize() + json.length <= MAX_QUEUED_CONTROL_BYTES) {
            socket.send(json)
        } else {
            false
        }
        if (sent) AppLog.d(LOG) { "→ $json" } else AppLog.w(LOG) { "not sent, the session is not open or queue full: $json" }
        return sent
    }

    private inner class Connection(private val setup: String) : WebSocketListener() {
        @Volatile var socket: WebSocket? = null
        @Volatile var ready = false
        private var audioNotifiedInTurn = false

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
            AppLog.d(LOG) { "connected (HTTP ${response.code}); sending the setup\n$setup" }
            if (current.get() === this) webSocket.send(setup) else webSocket.cancel()
        }

        override fun onMessage(webSocket: WebSocket, text: String) = receive(text)

        // Gemini sends its JSON in binary frames. When speaker audio is discarded (!decodeAudio), strip massive
        // base64 PCM payloads on the raw ByteString before UTF-8 decoding and JSON DOM parsing, and fast-path
        // subsequent pure-audio frames without allocating a JSON DOM.
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!decodeAudio) {
                val stripped = stripMutedAudioPayloads(bytes)
                if (stripped != null) {
                    if (audioNotifiedInTurn && isMutedAudioOnlyFrame(stripped)) {
                        if (AppLog.on) audioPieces++
                        return
                    }
                    receive(stripped)
                    return
                }
            }
            receive(bytes.utf8())
        }

        private var audioPieces = 0

        private fun receive(raw: String) {
            val events = parseServerMessage(raw)
            logReceived(raw, events)
            for (event in events) {
                if (current.get() !== this) return
                when (event) {
                    LiveServerEvent.SetupComplete -> ready = true
                    is LiveServerEvent.AudioDelta -> {
                        // When audio PCM is discarded, emit only the first AudioDelta per reply burst to avoid
                        // 50+ redundant coroutine wakeups and state updates on every reply.
                        if (!decodeAudio) {
                            if (audioNotifiedInTurn) continue
                            audioNotifiedInTurn = true
                        }
                    }
                    LiveServerEvent.TurnComplete,
                    LiveServerEvent.Interrupted,
                    is LiveServerEvent.ToolCalls,
                    is LiveServerEvent.UserVoice,
                    -> audioNotifiedInTurn = false
                    else -> Unit
                }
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
                                    // Thinking models reject explicit tool behavior overrides.
                                    if (!thinking) {
                                        if (tool.nonBlocking) put("behavior", "NON_BLOCKING")
                                        else if (tool.blocking) put("behavior", "BLOCKING")
                                    }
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

    /** Single-buffer ASCII framing with direct RFC 4648 Base64 encoding for high-frequency mic PCM and JPEG frames. */
    internal fun mediaJson(field: String, mimeType: String, data: ByteArray, length: Int = data.size): String {
        val len = length.coerceIn(0, data.size)
        val prefix = when {
            field == "audio" && mimeType == "audio/pcm;rate=16000" -> AUDIO_FRAME_PREFIX
            field == "video" && mimeType == "image/jpeg" -> VIDEO_FRAME_PREFIX
            else -> """{"realtimeInput":{"$field":{"mimeType":"$mimeType","data":"""".toByteArray(StandardCharsets.US_ASCII)
        }
        val b64Len = ((len + 2) / 3) * 4
        val out = ByteArray(prefix.size + b64Len + MEDIA_FRAME_SUFFIX.size)
        System.arraycopy(prefix, 0, out, 0, prefix.size)
        encodeBase64Into(data, len, out, prefix.size)
        System.arraycopy(MEDIA_FRAME_SUFFIX, 0, out, prefix.size + b64Len, MEDIA_FRAME_SUFFIX.size)
        return String(out, StandardCharsets.US_ASCII)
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
            root.obj("usageMetadata")?.let {
                val prompt = it.count("promptTokenCount")
                val response = it.count("responseTokenCount")
                val total = it.count("totalTokenCount").takeIf { n -> n > 0 } ?: (prompt + response)
                if (total > 0) add(LiveServerEvent.Usage(prompt, response, total))
            }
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
    private fun JsonObject.count(key: String): Int = text(key)?.toIntOrNull() ?: 0
    private fun JsonObject.flag(key: String): Boolean = (get(key) as? JsonPrimitive)?.booleanOrNull == true

    companion object {
        private const val LOG = "gemini"
        private const val MIC_LOG_NS = 10_000_000_000L
        private const val ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        internal const val MAX_QUEUED_AUDIO_BYTES = 192 * 1024L
        internal const val MAX_QUEUED_IMAGE_BYTES = 2L * 1024 * 1024
        private const val MAX_QUEUED_CONTROL_BYTES = 15L * 1024 * 1024
        private const val VAD_PREFIX_PADDING_MS = 120
        internal const val AUDIO_STREAM_END = """{"realtimeInput":{"audioStreamEnd":true}}"""
        private val EMPTY_AUDIO = ByteArray(0)

        private val INLINE_DATA_KEY = "\"inlineData\"".encodeUtf8()
        private val AUDIO_MIME_PREFIX = "\"audio/pcm".encodeUtf8()
        private val DATA_KEY = "\"data\"".encodeUtf8()
        private val AUDIO_FRAME_PREFIX = """{"realtimeInput":{"audio":{"mimeType":"audio/pcm;rate=16000","data":"""".toByteArray(StandardCharsets.US_ASCII)
        private val VIDEO_FRAME_PREFIX = """{"realtimeInput":{"video":{"mimeType":"image/jpeg","data":"""".toByteArray(StandardCharsets.US_ASCII)
        private val MEDIA_FRAME_SUFFIX = "\"}}}".toByteArray(StandardCharsets.US_ASCII)
        private val BASE64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toByteArray(StandardCharsets.US_ASCII)

        private val NON_AUDIO_EVENT_KEYS = arrayOf(
            "\"setupComplete\"",
            "\"voiceActivity\"",
            "\"toolCall\"",
            "\"toolCallCancellation\"",
            "\"usageMetadata\"",
            "\"goAway\"",
            "\"sessionResumptionUpdate\"",
            "\"inputTranscription\"",
            "\"outputTranscription\"",
            "\"interrupted\"",
            "\"turnComplete\"",
            "\"text\"",
            "\"thought\"",
        )

        /** Writes standard RFC 4648 Base64 directly into [dst] at [dstOffset] without intermediate copies. */
        internal fun encodeBase64Into(src: ByteArray, length: Int, dst: ByteArray, dstOffset: Int) {
            val table = BASE64_ALPHABET
            var s = 0
            var d = dstOffset
            val limit = length - 2
            while (s < limit) {
                val n = ((src[s].toInt() and 0xFF) shl 16) or
                    ((src[s + 1].toInt() and 0xFF) shl 8) or
                    (src[s + 2].toInt() and 0xFF)
                dst[d] = table[(n ushr 18) and 0x3F]
                dst[d + 1] = table[(n ushr 12) and 0x3F]
                dst[d + 2] = table[(n ushr 6) and 0x3F]
                dst[d + 3] = table[n and 0x3F]
                s += 3
                d += 4
            }
            when (length - s) {
                1 -> {
                    val b0 = src[s].toInt() and 0xFF
                    dst[d] = table[b0 ushr 2]
                    dst[d + 1] = table[(b0 shl 4) and 0x3F]
                    dst[d + 2] = '='.code.toByte()
                    dst[d + 3] = '='.code.toByte()
                }
                2 -> {
                    val b0 = src[s].toInt() and 0xFF
                    val b1 = src[s + 1].toInt() and 0xFF
                    dst[d] = table[b0 ushr 2]
                    dst[d + 1] = table[((b0 shl 4) and 0x30) or (b1 ushr 4)]
                    dst[d + 2] = table[(b1 shl 2) and 0x3C]
                    dst[d + 3] = '='.code.toByte()
                }
            }
        }

        /**
         * True when a stripped muted-audio frame carries no other LiveServerEvent fields (transcript, turnComplete,
         * interrupted, toolCall, usageMetadata, etc.) and can be skipped without full JSON DOM parsing once the
         * turn's first AudioDelta has been signaled.
         */
        internal fun isMutedAudioOnlyFrame(stripped: String): Boolean {
            for (key in NON_AUDIO_EVENT_KEYS) {
                if (stripped.indexOf(key) >= 0) return false
            }
            return true
        }

        /**
         * Single-pass scan that replaces large base64 PCM payloads inside `"inlineData"` objects with `"*"`
         * directly on the raw UTF-8 [ByteString], visiting every base64 byte only once.
         * Returns null when the frame has no audio `inlineData` (caller falls back to `bytes.utf8()`).
         */
        internal fun stripMutedAudioPayloads(bytes: ByteString): String? {
            if (bytes.size < 256) return null
            var inlineAt = bytes.indexOf(INLINE_DATA_KEY, 0)
            if (inlineAt < 0) return null
            var out: Buffer? = null
            var cursor = 0
            val len = bytes.size
            while (inlineAt >= 0) {
                val objOpen = bytes.indexOf(BYTE_OPEN_BRACE, inlineAt + INLINE_DATA_KEY.size)
                if (objOpen < 0) break
                // Single pass over the inlineData JSON object: record audio mimeType and data value span.
                var depth = 0
                var i = objOpen
                var objClose = -1
                var hasAudioMime = false
                var dataValOpen = -1
                var dataValClose = -1
                var awaitingValueForKey = 0 // 0=none, 1=mimeType, 2=data
                while (i < len) {
                    val b = bytes[i]
                    when {
                        b == BYTE_QUOTE -> {
                            val strEnd = findStringClose(bytes, i + 1, len)
                            if (strEnd < 0) {
                                objClose = -1
                                break
                            }
                            if (depth == 1) {
                                if (awaitingValueForKey == 1) {
                                    if (matchesPrefixIgnoreCase(bytes, i + 1, strEnd, AUDIO_MIME_TEXT)) hasAudioMime = true
                                    awaitingValueForKey = 0
                                } else if (awaitingValueForKey == 2) {
                                    dataValOpen = i
                                    dataValClose = strEnd
                                    awaitingValueForKey = 0
                                } else {
                                    awaitingValueForKey = when {
                                        matchesExact(bytes, i + 1, strEnd, MIME_TYPE_KEY_TEXT) -> 1
                                        matchesExact(bytes, i + 1, strEnd, DATA_KEY_TEXT) -> 2
                                        else -> 0
                                    }
                                }
                            }
                            i = strEnd + 1
                            continue
                        }
                        b == BYTE_OPEN_BRACE -> {
                            depth++
                            if (depth > 1) awaitingValueForKey = 0
                        }
                        b == BYTE_CLOSE_BRACE -> {
                            if (--depth == 0) {
                                objClose = i
                                break
                            }
                        }
                        b == BYTE_COMMA && depth == 1 -> awaitingValueForKey = 0
                    }
                    i++
                }
                if (objClose < 0) break
                if (hasAudioMime && dataValOpen >= 0 && dataValClose > dataValOpen + 1) {
                    val buf = out ?: Buffer().also { out = it }
                    buf.write(bytes, cursor, (dataValOpen + 1) - cursor)
                    buf.writeByte('*'.code)
                    cursor = dataValClose
                }
                inlineAt = bytes.indexOf(INLINE_DATA_KEY, objClose + 1)
            }
            val buf = out ?: return null
            buf.write(bytes, cursor, bytes.size - cursor)
            return buf.readUtf8()
        }

        private val MIME_TYPE_KEY_TEXT = "mimeType".toByteArray(StandardCharsets.US_ASCII)
        private val DATA_KEY_TEXT = "data".toByteArray(StandardCharsets.US_ASCII)
        private val AUDIO_MIME_TEXT = "audio/pcm".toByteArray(StandardCharsets.US_ASCII)

        private const val BYTE_OPEN_BRACE = '{'.code.toByte()
        private const val BYTE_CLOSE_BRACE = '}'.code.toByte()
        private const val BYTE_COMMA = ','.code.toByte()
        private const val BYTE_QUOTE = '"'.code.toByte()
        private const val BYTE_BACKSLASH = '\\'.code.toByte()

        private fun matchesExact(bytes: ByteString, start: Int, end: Int, expected: ByteArray): Boolean {
            if (end - start != expected.size) return false
            for (k in expected.indices) if (bytes[start + k] != expected[k]) return false
            return true
        }

        private fun matchesPrefixIgnoreCase(bytes: ByteString, start: Int, end: Int, expectedLower: ByteArray): Boolean {
            if (end - start < expectedLower.size) return false
            for (k in expectedLower.indices) {
                var c = bytes[start + k].toInt()
                if (c in 'A'.code..'Z'.code) c += 32
                if (c != expectedLower[k].toInt()) return false
            }
            return true
        }

        private fun ByteString.indexOf(b: Byte, fromIndex: Int): Int {
            for (i in fromIndex until size) if (this[i] == b) return i
            return -1
        }

        private fun findStringClose(bytes: ByteString, start: Int, limit: Int): Int {
            var i = start
            while (i < limit) {
                val b = bytes[i]
                if (b == BYTE_QUOTE) return i
                if (b == BYTE_BACKSLASH) {
                    i += 2
                    continue
                }
                i++
            }
            return -1
        }

        // Whole words: "rate" is also in "bidiGenerateContent", which Gemini names when it doesn't know a model.
        private val QUOTA = Regex("""quota|\brate\b|exhausted|\b429\b""", RegexOption.IGNORE_CASE)
        private val BAD_KEY = Regex("""api[ _]key|\b401\b|unauthenticated""", RegexOption.IGNORE_CASE)
        private val NO_MODEL = Regex("""models?/\S+ (is )?not (found|supported)""", RegexOption.IGNORE_CASE)

        private val IDLE = Regex("inactivity", RegexOption.IGNORE_CASE)
        private val SERVER_DOWN = Regex("^HTTP 5")
        private val FATAL_HTTP = Regex("""^HTTP 4(?:0[0134]|29)\b""")

        /** Retrying the same call or dropping the session handle won't fix these. */
        internal fun isFatal(code: Int, reason: String): Boolean =
            QUOTA.containsMatchIn(reason) || BAD_KEY.containsMatchIn(reason) ||
                NO_MODEL.containsMatchIn(reason) || FATAL_HTTP.containsMatchIn(reason)

        /** The connection broke, or Gemini did: the same call may go on over another connection. */
        internal fun isTemporary(code: Int, reason: String): Boolean = when {
            isFatal(code, reason) -> false
            code == 1008 -> IDLE.containsMatchIn(reason) || SERVER_DOWN.containsMatchIn(reason)
            else -> code in TEMPORARY
        }

        /** Gemini was never asked, so this says nothing about the session that was to be resumed. */
        internal fun isUnreachable(code: Int, reason: String): Boolean = code == 1006 || SERVER_DOWN.containsMatchIn(reason)

        private val TEMPORARY = setOf(1000, 1001, 1005, 1006, 1011, 1012, 1013, 1014)

        /** What a close code means in practice; Gemini's own reason is often just "Internal error encountered.". */
        internal fun explainClose(code: Int, reason: String, connected: Boolean): String = when {
            QUOTA.containsMatchIn(reason) -> "Gemini rate limit or quota reached. Wait a minute and call again."
            BAD_KEY.containsMatchIn(reason) -> "Gemini rejected the API key. Check it in Settings."
            NO_MODEL.containsMatchIn(reason) -> "This Gemini Live model isn't available to your API key. Pick another in Settings."
            SERVER_DOWN.containsMatchIn(reason) -> "Gemini's server is temporarily unavailable ($reason). Try again."
            code == 1000 -> "Gemini ended the session (time limit?)."
            code == 1006 && connected -> "The connection to Gemini dropped. Check your network and call again."
            code == 1006 -> "Couldn't reach Gemini. Check your internet connection and try again."
            code == 1007 -> "Gemini rejected the call's setup (model, tools or instructions)."
            code == 1008 && IDLE.containsMatchIn(reason) -> "Gemini ended the call because nothing was sent for a while. Call again."
            code == 1008 -> "Gemini refused the call (API key, model access or quota)."
            code == 1011 && connected -> "Gemini failed on its side mid-call. This is usually temporary; call again."
            code == 1011 -> "Gemini failed while setting up the call. If it keeps happening, check the model and tools."
            reason.isNotBlank() -> "Gemini closed the connection ($code: $reason)."
            else -> "Gemini closed the connection ($code)."
        }
    }
}
