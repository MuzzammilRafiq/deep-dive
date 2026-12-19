package com.phoneuse.model

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class ChatCompletionsClientTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { server.shutdown() }

    private fun endpoint() = ChatCompletionsClient.Endpoint(server.url("/v1/").toString(), "check the key")
    private fun client(model: String = "grok-test") =
        ChatCompletionsClient(endpoint(), "test-key", ModelOptions(model, fast = false, effort = "low"), http)

    /** A client told what [OpenCodeGateway] would pass it for a server on opencode.ai. */
    private fun openCodeClient(session: String) =
        ChatCompletionsClient(endpoint(), "test-key", ModelOptions("deepseek-v4.1-flash", fast = false, effort = "low"), http, session = session)

    private val tool = ToolSpec("tap", "Tap a node", buildJsonObject { put("type", "object") })

    private fun sse(vararg chunks: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n")

    private fun bodyOf(req: okhttp3.mockwebserver.RecordedRequest) = Json.parseToJsonElement(req.body.readUtf8()).jsonObject

    @Test fun geminiAndCompatibleBackendsForwardTheirOwnKeyToChatPosts() = runBlocking {
        for (mode in listOf(com.phoneuse.app.AuthMode.GEMINI, com.phoneuse.app.AuthMode.COMPATIBLE)) {
            val key = "sample-" + mode.name
            val backend = com.phoneuse.app.ModelBackend.Chat(mode, endpoint(), key)
            val model = backend.client(ModelOptions("gemini-test", fast = false, effort = "low"), http)
            server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))
            model.next("be helpful", listOf(InputItem.UserText("hello")), listOf(tool)) {}
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/v1/chat/completions", request.path)
            assertEquals("Bearer $key", request.getHeader("Authorization"))
            assertFalse(request.body.readUtf8().contains(key))
        }
    }

    @Test fun sendsChatCompletionsShapeWithKeyInHeaderOnly() = runBlocking {
        server.enqueue(sse("""{"choices":[{"delta":{"content":"hi"},"finish_reason":"stop"}]}"""))
        client().next("be helpful", listOf(InputItem.UserText("hello")), listOf(tool)) {}
        val req = server.takeRequest()
        assertEquals("/v1/chat/completions", req.path)
        assertEquals("Bearer test-key", req.getHeader("Authorization"))
        assertFalse(req.requestUrl.toString().contains("test-key"))
        val body = bodyOf(req)
        assertEquals("grok-test", body["model"]!!.jsonPrimitive.content)
        assertEquals("true", body["stream"]!!.jsonPrimitive.content)
        assertEquals("low", body["reasoning_effort"]!!.jsonPrimitive.content)
        val messages = body["messages"]!!.jsonArray
        assertEquals("system", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("be helpful", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
        val fn = body["tools"]!!.jsonArray[0].jsonObject
        assertEquals("function", fn["type"]!!.jsonPrimitive.content)
        assertEquals("tap", fn["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test fun sendsOpenCodeSessionHeaderOnEveryCallOfTheConversation() = runBlocking {
        server.enqueue(sse("""{"choices":[{"delta":{"content":"hi"},"finish_reason":"stop"}]}"""))
        server.enqueue(sse("""{"choices":[{"delta":{"content":"again"},"finish_reason":"stop"}]}"""))
        val openCode = openCodeClient("phoneuse-conversation-7")
        openCode.next("be helpful", listOf(InputItem.UserText("hello")), listOf(tool)) {}
        openCode.next("be helpful", listOf(InputItem.UserText("hello again")), listOf(tool)) {}
        assertEquals("phoneuse-conversation-7", server.takeRequest().getHeader("x-opencode-session"))
        assertEquals("phoneuse-conversation-7", server.takeRequest().getHeader("x-opencode-session"))
    }

    @Test fun sendsNoOpenCodeSessionHeaderToOtherServers() = runBlocking {
        server.enqueue(sse("""{"choices":[{"delta":{"content":"hi"},"finish_reason":"stop"}]}"""))
        client().next("be helpful", listOf(InputItem.UserText("hello")), listOf(tool)) {}
        assertNull(server.takeRequest().getHeader("x-opencode-session"))
    }

    @Test fun streamsTextAndAccumulatesToolCallsByIndexWithUsage() = runBlocking {
        server.enqueue(
            sse(
                """{"choices":[{"delta":{"content":"Hel"}}]}""",
                """{"choices":[{"delta":{"content":"lo"}}]}""",
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"tap","arguments":"{\"in"}}]}}]}""",
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"dex\":3}"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":100,"completion_tokens":20,"prompt_tokens_details":{"cached_tokens":64}}}""",
            ),
        )
        val deltas = ArrayList<String>()
        val turn = client().next("i", listOf(InputItem.UserText("go")), listOf(tool)) { deltas += it }
        assertEquals(listOf("Hel", "lo"), deltas)
        assertEquals("Hello", turn.text)
        assertEquals(InputItem.FunctionCall("c1", "tap", """{"index":3}"""), turn.calls.single())
        assertEquals(Usage(100, 20, 64), turn.usage)
    }

    @Test fun aTurnGoesBackAsOneAssistantMessageThenToolMessagesThenTheScreenshot() = runBlocking {
        server.enqueue(
            sse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"tap","arguments":"{}"}},{"index":1,"id":"b","function":{"name":"tap","arguments":"{}"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            ),
        )
        val c = client()
        val first = c.next("i", listOf(InputItem.UserText("go")), listOf(tool)) {}
        server.takeRequest()
        server.enqueue(sse("""{"choices":[{"delta":{"content":"done"},"finish_reason":"stop"}]}"""))
        // The agent loop's order: call, output, image, call, output.
        val input = listOf(
            InputItem.UserText("go"),
            first.calls[0], InputItem.FunctionOutput("a", "OK 1"), InputItem.UserImage("SU1H", "image/jpeg"),
            first.calls[1], InputItem.FunctionOutput("b", "OK 2"),
        )
        c.next("i", input, listOf(tool)) {}
        val messages = bodyOf(server.takeRequest())["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("system", "user", "assistant", "tool", "tool", "user"), messages.map { it["role"]!!.jsonPrimitive.content })
        assertEquals(2, messages[2]["tool_calls"]!!.jsonArray.size)
        val image = messages[5]["content"]!!.jsonArray[0].jsonObject
        assertEquals("image_url", image["type"]!!.jsonPrimitive.content)
        assertTrue(image["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content.startsWith("data:image/jpeg;base64,SU1H"))
    }

    @Test fun geminiThoughtSignaturesComeBackWithTheirCall() = runBlocking {
        server.enqueue(
            sse(
                """{"choices":[{"delta":{"tool_calls":[{"id":"g1","type":"function","function":{"name":"tap","arguments":"{}"},"extra_content":{"google":{"thought_signature":"SIG"}}}]},"finish_reason":"tool_calls"}]}""",
            ),
        )
        val c = client("gemini-test")
        val call = c.next("i", listOf(InputItem.UserText("go")), listOf(tool)) {}.calls.single()
        assertEquals("SIG", call.extra!!["google"]!!.jsonObject["thought_signature"]!!.jsonPrimitive.content)
        server.takeRequest()
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))
        c.next("i", listOf(InputItem.UserText("go"), call, InputItem.FunctionOutput("g1", "OK")), listOf(tool)) {}
        val sent = bodyOf(server.takeRequest())["messages"]!!.jsonArray[2].jsonObject["tool_calls"]!!.jsonArray[0].jsonObject
        assertEquals("SIG", sent["extra_content"]!!.jsonObject["google"]!!.jsonObject["thought_signature"]!!.jsonPrimitive.content)
    }

    // Kimi, MiniMax and DeepSeek's thinking modes refuse a tool round trip whose assistant message lacks its reasoning.
    @Test fun reasoningContentGoesBackWithItsToolCalls() = runBlocking {
        server.enqueue(
            sse(
                """{"choices":[{"delta":{"reasoning_content":"Look for "}}]}""",
                """{"choices":[{"delta":{"reasoning_content":"the button."}}]}""",
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"k1","function":{"name":"tap","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
            ),
        )
        val c = client("kimi-test")
        val call = c.next("i", listOf(InputItem.UserText("go")), listOf(tool)) {}.calls.single()
        server.takeRequest()
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))
        c.next("i", listOf(InputItem.UserText("go"), call, InputItem.FunctionOutput("k1", "OK")), listOf(tool)) {}
        val assistant = bodyOf(server.takeRequest())["messages"]!!.jsonArray[2].jsonObject
        assertEquals("Look for the button.", assistant["reasoning_content"]!!.jsonPrimitive.content)
    }

    @Test fun aProviderWithoutReasoningContentGetsNone() = runBlocking {
        server.enqueue(sse("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"p1","function":{"name":"tap","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""))
        val c = client()
        val call = c.next("i", listOf(InputItem.UserText("go")), listOf(tool)) {}.calls.single()
        server.takeRequest()
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))
        c.next("i", listOf(InputItem.UserText("go"), call, InputItem.FunctionOutput("p1", "OK")), listOf(tool)) {}
        assertFalse(bodyOf(server.takeRequest())["messages"]!!.jsonArray[2].jsonObject.containsKey("reasoning_content"))
    }

    // CLOVA Studio takes no stream_options, and SambaNova answers 400 to a parameter it does not know.
    @Test fun aServerThatRejectsStreamOptionsIsAskedAgainWithoutThem() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Unsupported parameter: 'stream_options'"}}"""))
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))
        server.enqueue(sse("""{"choices":[{"delta":{"content":"again"},"finish_reason":"stop"}]}"""))
        val c = client("no-usage-model")
        assertEquals("ok", c.next("i", listOf(InputItem.UserText("go")), emptyList()) {}.text)
        assertTrue(bodyOf(server.takeRequest()).containsKey("stream_options"))
        assertFalse(bodyOf(server.takeRequest()).containsKey("stream_options"))
        // The server is remembered: the next request leaves them out from the start.
        assertEquals("again", c.next("i", listOf(InputItem.UserText("go")), emptyList()) {}.text)
        assertFalse(bodyOf(server.takeRequest()).containsKey("stream_options"))
    }

    @Test fun aRefusalThatNamesBothDropsBoth() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Unknown fields: stream_options, reasoning_effort"}}"""))
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))
        assertEquals("ok", client("strict-model").next("i", listOf(InputItem.UserText("go")), emptyList()) {}.text)
        server.takeRequest()
        val retried = bodyOf(server.takeRequest())
        assertFalse(retried.containsKey("stream_options"))
        assertFalse(retried.containsKey("reasoning_effort"))
    }

    @Test fun aBadRequestForAnotherReasonIsNotRetried() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"messages: too long"}}"""))
        try {
            client("plain-model").next("i", listOf(InputItem.UserText("go")), emptyList()) {}
            fail("expected ModelException")
        } catch (e: ModelException) {
            assertEquals(400, e.status)
        }
        assertEquals(1, server.requestCount)
    }

    @Test fun aModelThatRejectsReasoningEffortIsAskedAgainWithoutIt() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Unknown parameter: reasoning_effort"}}"""))
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))
        val turn = client("no-effort-model").next("i", listOf(InputItem.UserText("go")), emptyList()) {}
        assertEquals("ok", turn.text)
        assertTrue(bodyOf(server.takeRequest()).containsKey("reasoning_effort"))
        assertFalse(bodyOf(server.takeRequest()).containsKey("reasoning_effort"))
    }

    @Test fun anOllamaModelThatDoesNotSupportThinkingIsAskedAgainWithoutReasoningEffort() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"\"qwen3-coder\" does not support thinking"}}"""),
        )
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))

        val turn = client("qwen3-coder-no-thinking-test")
            .next("i", listOf(InputItem.UserText("go")), emptyList()) {}

        assertEquals("ok", turn.text)
        assertTrue(bodyOf(server.takeRequest()).containsKey("reasoning_effort"))
        assertFalse(bodyOf(server.takeRequest()).containsKey("reasoning_effort"))
    }

    @Test fun aBadKeyIsReportedAsTheProvidersKeyMessage() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"bad key"}"""))
        try {
            client().next("i", listOf(InputItem.UserText("go")), emptyList()) {}
            fail("expected ModelException")
        } catch (e: ModelException) {
            assertEquals(401, e.status)
            assertEquals("check the key (HTTP 401: bad key)", e.message)
        }
    }

    // #45: the provider's own reason tells a rejected key from a missing one, and never repeats the key.

    @Test fun aRejectedKeyShowsTheProvidersReasonWithoutTheKey() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":{"message":"Key test-key is disabled"}}"""))
        try {
            client().next("i", listOf(InputItem.UserText("go")), emptyList()) {}
            fail("expected ModelException")
        } catch (e: ModelException) {
            assertEquals(403, e.status)
            assertEquals("check the key (HTTP 403: Key *** is disabled)", e.message)
        }
    }

    @Test fun aMissingKeyIsNamedAndSendsNoHeader() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"No auth credentials found"}"""))
        try {
            ChatCompletionsClient(endpoint(), " ", ModelOptions("m", fast = false, effort = "low"), http)
                .next("i", listOf(InputItem.UserText("go")), emptyList()) {}
            fail("expected ModelException")
        } catch (e: ModelException) {
            assertEquals(401, e.status)
            assertTrue(e.message, e.message!!.startsWith("check the key (HTTP 401, "))
            assertTrue(e.message, e.message!!.contains("No auth credentials found"))
            assertNull(server.takeRequest().getHeader("Authorization"))
        }
    }

    @Test fun aStreamThatEndsUnfinishedIsMarkedAsEndedEarly() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("""data: {"choices":[{"delta":{"content":"x"}}]}""" + "\n\n"))
        try {
            client().next("i", listOf(InputItem.UserText("go")), emptyList()) {}
            fail("expected ModelException")
        } catch (e: ModelException) {
            assertEquals(ModelFailure.STREAM_ENDED, e.failure)
        }
    }

    @Test fun listsModelsWithoutThePrefix() {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"models/gemini-x"},{"id":"grok-y"}]}"""))
        assertEquals(listOf("gemini-x", "grok-y"), ChatCompletionsClient.listModels(endpoint(), "test-key", http))
        assertEquals("/v1/models", server.takeRequest().path)
    }

    @Test fun otherProvidersReasoningIsNotSent() = runBlocking {
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))
        val openAi = InputItem.Reasoning(buildJsonObject { put("type", "reasoning"); put("encrypted_content", "x") })
        client().next("i", listOf(InputItem.UserText("go"), openAi), emptyList()) {}
        val text = server.takeRequest().body.readUtf8()
        assertFalse(text, text.contains("encrypted_content"))
        assertNull((Json.parseToJsonElement(text) as JsonObject)["reasoning"])
    }
}
