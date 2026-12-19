package com.phoneuse.live

import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveClientTest {
    private val client = GeminiLiveClient(OkHttpClient())

    private val schema = buildJsonObject { put("type", "object") }
    private val tools = listOf(
        LiveToolDeclaration("run_agent", "Runs a task", schema, nonBlocking = true),
        LiveToolDeclaration("hang_up", "Ends the call", JsonObject(emptyMap())),
    )

    private fun config(model: String = "gemini-3.8-live", level: String? = null, handle: String? = null) =
        LiveSetupConfig(model, "Kore", "Be brief.", tools, level, handle)

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    /** Walks object keys and array indexes; null when something on the way is missing. */
    private fun JsonElement?.at(vararg path: Any): JsonElement? = path.fold(this) { element, step ->
        if (step is Int) (element as? JsonArray)?.getOrNull(step) else (element as? JsonObject)?.get(step as String)
    }

    private fun setup(config: LiveSetupConfig) = json(client.buildSetupJson(config)).at("setup")

    private fun parse(text: String) = client.parseServerMessage(text)

    // ---- setup -----------------------------------------------------------------------------------

    @Test
    fun setupForAnOrdinaryModel() {
        val setup = setup(config())
        assertEquals(JsonPrimitive("models/gemini-3.8-live"), setup.at("model"))
        assertEquals(json("""["AUDIO"]"""), setup.at("generationConfig", "responseModalities"))
        assertEquals(
            JsonPrimitive("Kore"),
            setup.at("generationConfig", "speechConfig", "voiceConfig", "prebuiltVoiceConfig", "voiceName"),
        )
        assertNull(setup.at("generationConfig", "thinkingConfig"))
        assertEquals(JsonPrimitive("Be brief."), setup.at("systemInstruction", "parts", 0, "text"))
        assertEquals(
            json(
                """[{"functionDeclarations":[
                {"name":"run_agent","description":"Runs a task","parametersJsonSchema":{"type":"object"},"behavior":"NON_BLOCKING"},
                {"name":"hang_up","description":"Ends the call"}]}]""",
            ),
            setup.at("tools"),
        )
        assertEquals(json("{}"), setup.at("inputAudioTranscription"))
        assertEquals(json("{}"), setup.at("outputAudioTranscription"))
        assertEquals(json("""{"triggerTokens":"60000","slidingWindow":{"targetTokens":"30000"}}"""), setup.at("contextWindowCompression"))
        assertEquals(json("{}"), setup.at("sessionResumption"))
    }

    @Test
    fun thinkingModelThinksAndHasNoAsyncTools() {
        val byName = setup(config(model = "gemini-3.8-live-extended-thinking"))
        assertEquals(json("""{"thinkingLevel":"LOW","includeThoughts":true}"""), byName.at("generationConfig", "thinkingConfig"))
        assertNull(byName.at("tools", 0, "functionDeclarations", 0, "behavior"))

        val byLevel = setup(config(level = "HIGH"))
        assertEquals(JsonPrimitive("HIGH"), byLevel.at("generationConfig", "thinkingConfig", "thinkingLevel"))
        assertNull(byLevel.at("tools", 0, "functionDeclarations", 0, "behavior"))
    }

    @Test
    fun setupLeavesOutWhatIsEmptyAndKeepsAModelPath() {
        val setup = setup(LiveSetupConfig("models/x", "Puck", " "))
        assertEquals(JsonPrimitive("models/x"), setup.at("model"))
        assertNull(setup.at("systemInstruction"))
        assertNull(setup.at("tools"))
    }

    @Test
    fun setupResumesASession() {
        assertEquals(json("""{"handle":"h1"}"""), setup(config(handle = "h1")).at("sessionResumption"))
    }

    @Test
    fun setupIncludesVadAndCustomCompressionWhenConfigured() {
        val cfg = LiveSetupConfig(
            model = "gemini-3.8-live",
            voiceName = "Kore",
            systemInstruction = "Be brief.",
            endOfSpeechSilenceMs = 350,
            compressTriggerTokens = "28000",
            compressTargetTokens = "14000",
        )
        val s = setup(cfg)
        assertEquals(
            json(
                """{"automaticActivityDetection":{
                "disabled":false,
                "startOfSpeechSensitivity":"START_SENSITIVITY_HIGH",
                "endOfSpeechSensitivity":"END_SENSITIVITY_HIGH",
                "prefixPaddingMs":120,
                "silenceDurationMs":350}}""",
            ),
            s.at("realtimeInputConfig"),
        )
        assertEquals(json("""{"triggerTokens":"28000","slidingWindow":{"targetTokens":"14000"}}"""), s.at("contextWindowCompression"))
    }

    @Test
    fun mutedClientSkipsAudioBase64DecodingWhileStillSignalingAudioDelta() {
        val muted = GeminiLiveClient(OkHttpClient(), decodeAudio = false)
        // Non-Base64 payload proves Base64.decode() is not invoked when decodeAudio = false.
        val events = muted.parseServerMessage(
            """{"serverContent":{"modelTurn":{"parts":[
            {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"not-decoded-payload!"}}]},
            "outputTranscription":{"text":"Done"}}}""",
        )
        assertEquals(2, events.size)
        val audio = events[0] as LiveServerEvent.AudioDelta
        assertEquals(0, audio.pcm24kMono.size)
        assertEquals(LiveServerEvent.OutputTranscript("Done"), events[1])
    }

    // ---- outbound --------------------------------------------------------------------------------

    @Test
    fun outboundMessages() {
        assertEquals(
            json("""{"realtimeInput":{"audio":{"mimeType":"audio/pcm;rate=16000","data":"AQI="}}}"""),
            json(client.mediaJson("audio", "audio/pcm;rate=16000", byteArrayOf(1, 2))),
        )
        assertEquals(
            json("""{"clientContent":{"turns":[{"role":"user","parts":[{"text":"hi"}]}],"turnComplete":false}}"""),
            json(client.clientTextJson("hi", turnComplete = false)),
        )
        assertEquals(
            json("""{"toolResponse":{"functionResponses":[{"id":"1","name":"t","response":{"type":"object"}}]}}"""),
            json(client.toolResponseJson(LiveToolResponse("1", "t", schema))),
        )
        assertEquals(
            json(
                """{"toolResponse":{"functionResponses":[{"id":"1","name":"t","response":{"type":"object"},
                "willContinue":true,"scheduling":"WHEN_IDLE"}]}}""",
            ),
            json(client.toolResponseJson(LiveToolResponse("1", "t", schema, true, LiveToolScheduling.WHEN_IDLE))),
        )
    }

    // ---- inbound ---------------------------------------------------------------------------------

    @Test
    fun setupComplete() {
        assertEquals(listOf(LiveServerEvent.SetupComplete), parse("""{"setupComplete":{}}"""))
    }

    @Test
    fun thoughtsAreKeptApartFromAudioAndSpeech() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val data = Base64.getEncoder().encodeToString(pcm)
        assertEquals(
            listOf(
                LiveServerEvent.ThoughtDelta("hmm"),
                LiveServerEvent.AudioDelta(pcm),
                LiveServerEvent.OutputTranscript(" Hello"),
            ),
            parse(
                """{"serverContent":{"modelTurn":{"parts":[
                {"text":"hmm","thought":true},
                {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$data"}},
                {"text":"Hello"}]},"outputTranscription":{"text":" Hello"}}}""",
            ),
        )
    }

    @Test
    fun textWithoutATranscriptionIsWhatWasSaid() {
        assertEquals(
            listOf(LiveServerEvent.OutputTranscript("Hello")),
            parse("""{"serverContent":{"modelTurn":{"parts":[{"text":"Hello"}]}}}"""),
        )
    }

    @Test
    fun inputTranscriptInterruptionAndTurnEnd() {
        assertEquals(
            listOf(LiveServerEvent.InputTranscript("stop")),
            parse("""{"serverContent":{"inputTranscription":{"text":"stop"}}}"""),
        )
        assertEquals(listOf(LiveServerEvent.Interrupted), parse("""{"serverContent":{"interrupted":true}}"""))
        assertEquals(listOf(LiveServerEvent.TurnComplete), parse("""{"serverContent":{"turnComplete":true}}"""))
        assertTrue(parse("""{"serverContent":{"turnComplete":false,"generationComplete":true}}""").isEmpty())
    }

    @Test
    fun theUsersVoice() {
        assertEquals(listOf(LiveServerEvent.UserVoice(true)), parse("""{"voiceActivity":{"type":"ACTIVITY_START","audioOffset":"0.760s"}}"""))
        assertEquals(listOf(LiveServerEvent.UserVoice(false)), parse("""{"voiceActivity":{"type":"ACTIVITY_END","audioOffset":"2.360s"}}"""))
        assertTrue(parse("""{"voiceActivity":{"type":"TYPE_UNSPECIFIED"}}""").isEmpty())
    }

    @Test
    fun toolCallsAndCancellation() {
        assertEquals(
            listOf(
                LiveServerEvent.ToolCalls(
                    listOf(LiveToolCall("1", "run_agent", schema), LiveToolCall("2", "hang_up", JsonObject(emptyMap()))),
                ),
            ),
            parse(
                """{"toolCall":{"functionCalls":[{"id":"1","name":"run_agent","args":{"type":"object"}},
                {"id":"2","name":"hang_up"}]}}""",
            ),
        )
        assertEquals(
            listOf(LiveServerEvent.ToolCallCancellation(listOf("1", "2"))),
            parse("""{"toolCallCancellation":{"ids":["1","2"]}}"""),
        )
    }

    @Test
    fun goAwayAndResumption() {
        assertEquals(listOf(LiveServerEvent.GoAway("10s")), parse("""{"goAway":{"timeLeft":"10s"}}"""))
        assertEquals(
            listOf(LiveServerEvent.SessionResumptionUpdate("h2", true)),
            parse("""{"sessionResumptionUpdate":{"newHandle":"h2","resumable":true}}"""),
        )
        assertEquals(
            listOf(LiveServerEvent.SessionResumptionUpdate(null, false)),
            parse("""{"sessionResumptionUpdate":{}}"""),
        )
    }

    @Test
    fun unreadableMessagesAreSkipped() {
        for (raw in listOf("", "not json", "[]", """{"usageMetadata":{}}""", """{"serverContent":{"modelTurn":null}}""")) {
            assertTrue(raw, parse(raw).isEmpty())
        }
        val badAudio = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm","data":"*"}}]}}}"""
        assertTrue(parse(badAudio).isEmpty())
    }

    // ---- close -----------------------------------------------------------------------------------

    @Test
    fun closeExplanations() {
        fun explain(code: Int, reason: String = "", connected: Boolean = true) =
            GeminiLiveClient.explainClose(code, reason, connected)
        assertTrue("quota" in explain(1011, "You exceeded your current quota"))
        assertTrue("rate limit" in explain(1008, "HTTP 429 Too Many Requests"))
        assertTrue("API key" in explain(1007, "API key not valid. Please pass a valid API key."))
        // "bidiGenerateContent" isn't about a rate limit.
        assertTrue(
            "model isn't available" in
                explain(1008, "models/x is not found for API version v1beta, or is not supported for bidiGenerateContent"),
        )
        assertTrue("time limit" in explain(1000))
        assertTrue("dropped" in explain(1006))
        assertTrue("Couldn't reach" in explain(1006, connected = false))
        assertTrue("setup" in explain(1007))
        assertTrue("refused" in explain(1008))
        assertTrue("mid-call" in explain(1011, "Internal error encountered."))
        assertTrue("setting up" in explain(1011, "Internal error encountered.", connected = false))
        assertEquals("Gemini closed the connection (4000: odd).", explain(4000, "odd"))
    }

    // ---- over a socket ---------------------------------------------------------------------------

    /** Runs [block] with a client dialing [response], its events and what the server received. */
    private fun withServer(
        response: MockResponse,
        block: suspend (GeminiLiveClient, LinkedBlockingQueue<LiveServerEvent>, MockWebServer) -> Unit,
    ) {
        val server = MockWebServer()
        server.enqueue(response)
        server.start()
        val http = OkHttpClient()
        val live = GeminiLiveClient(http, server.url("/live").toString())
        val events = LinkedBlockingQueue<LiveServerEvent>()
        val scope = CoroutineScope(Dispatchers.Default)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { live.events.collect { events.add(it) } }
        try {
            runBlocking { block(live, events, server) }
        } finally {
            live.close()
            scope.cancel()
            http.dispatcher.executorService.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun aSessionOverBinaryFrames() {
        val received = LinkedBlockingQueue<String>()
        val gemini = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                received.add(text)
                if ("\"setup\"" in text) webSocket.send("""{"setupComplete":{}}""".encodeUtf8())
                if ("clientContent" in text) webSocket.close(1011, "Internal error encountered.")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = Unit
        }
        withServer(MockResponse().withWebSocketUpgrade(gemini)) { live, events, server ->
            live.sendClientText("too early")
            live.connect("a+b/c", config())
            assertEquals("/live?key=a%2Bb%2Fc", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            assertEquals(LiveServerEvent.SetupComplete, events.poll(5, TimeUnit.SECONDS))
            assertTrue(live.isOpen)
            assertEquals(json(client.buildSetupJson(config())), json(received.poll(5, TimeUnit.SECONDS)!!))

            live.sendAudioPcm16(byteArrayOf(1, 2))
            assertTrue("audio/pcm;rate=16000" in received.poll(5, TimeUnit.SECONDS)!!)

            live.sendClientText("hi")
            val closed = events.poll(5, TimeUnit.SECONDS) as LiveServerEvent.Closed
            assertEquals(1011, closed.code)
            assertTrue("mid-call" in closed.explanation)
            assertFalse(live.isOpen)
            assertNull("closed only once", events.poll(200, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun aRefusedHandshakeCloses() {
        withServer(MockResponse().setResponseCode(429)) { live, events, _ ->
            live.connect("key", config())
            val closed = events.poll(5, TimeUnit.SECONDS) as LiveServerEvent.Closed
            assertTrue("quota" in closed.explanation)
        }
    }

    @Test
    fun hangingUpEmitsNothing() {
        val gemini = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                webSocket.send("""{"setupComplete":{}}""")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }
        withServer(MockResponse().withWebSocketUpgrade(gemini)) { live, events, _ ->
            live.connect("key", config())
            assertEquals(LiveServerEvent.SetupComplete, events.poll(5, TimeUnit.SECONDS))
            live.close()
            assertFalse(live.isOpen)
            assertNull(events.poll(300, TimeUnit.MILLISECONDS))
        }
    }
}
