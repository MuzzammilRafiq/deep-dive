package com.deep.dive.model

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
    private fun client(model: String = "gemini-flash-test") =
        ChatCompletionsClient(endpoint(), "test-key", ModelOptions(model, fast = false, effort = "low"), http)

    private val tool = ToolSpec("tap", "Tap a node", buildJsonObject { put("type", "object") })

    private fun sse(vararg chunks: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n")

    private fun bodyOf(req: okhttp3.mockwebserver.RecordedRequest) = Json.parseToJsonElement(req.body.readUtf8()).jsonObject

    @Test fun theGeminiBackendSendsItsKeyToChatPosts() = runBlocking {
        val backend = com.deep.dive.app.ModelBackend.Chat(endpoint(), "sample-key")
        val model = backend.client(ModelOptions("gemini-test", fast = true, effort = "low", webSearch = true), http)
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))
        model.next("be helpful", listOf(InputItem.UserText("hello")), listOf(tool)) {}
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/chat/completions", request.path)
        assertEquals("Bearer sample-key", request.getHeader("Authorization"))
        val body = request.body.readUtf8()
        assertFalse(body.contains("sample-key"))
        assertFalse(body.contains("service_tier"))
        assertFalse(body.contains("web_search"))
    }

    @Test fun sendsChatCompletionsShapeWithKeyInHeaderOnly() = runBlocking {
        server.enqueue(sse("""{"choices":[{"delta":{"content":"hi"},"finish_reason":"stop"}]}"""))
        client().next("be helpful", listOf(InputItem.UserText("hello")), listOf(tool)) {}
        val req = server.takeRequest()
        assertEquals("/v1/chat/completions", req.path)
        assertEquals("Bearer test-key", req.getHeader("Authorization"))
        assertFalse(req.requestUrl.toString().contains("test-key"))
        val body = bodyOf(req)
        assertEquals("gemini-flash-test", body["model"]!!.jsonPrimitive.content)
        assertEquals("true", body["stream"]!!.jsonPrimitive.content)
        assertEquals("true", body["stream_options"]!!.jsonObject["include_usage"]!!.jsonPrimitive.content)
        assertEquals("low", body["reasoning_effort"]!!.jsonPrimitive.content)
        val messages = body["messages"]!!.jsonArray
        assertEquals("system", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("be helpful", messages[0].jsonObject["content"]!!.jsonPrimitive.content)
        val fn = body["tools"]!!.jsonArray[0].jsonObject
        assertEquals("function", fn["type"]!!.jsonPrimitive.content)
        assertEquals("tap", fn["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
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

    @Test fun aModelThatDoesNotSupportThinkingIsAskedAgainWithoutReasoningEffort() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"This model does not support thinking"}}"""),
        )
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))

        val turn = client("no-thinking-model")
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

    // #45: the provider's own reason is shown, and never repeats the key.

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
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"models/gemini-x"},{"id":"gemini-y"}]}"""))
        assertEquals(listOf("gemini-x", "gemini-y"), ChatCompletionsClient.listModels(endpoint(), "test-key", http))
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

    @Test fun contentFilterFinishReasonThrowsNonRetryableStoppedEarly() = runBlocking {
        server.enqueue(sse("""{"choices":[{"delta":{"content":"partial"},"finish_reason":"content_filter"}]}"""))
        try {
            client().next("i", listOf(InputItem.UserText("go")), emptyList()) {}
            fail("expected ModelException")
        } catch (e: ModelException) {
            assertEquals(ModelFailure.STOPPED_EARLY, e.failure)
            assertFalse(e.retryable)
            assertTrue(e.afterOutput)
            assertEquals("incomplete:content_filter", e.code)
        }
    }

    @Test fun multipleIndexlessIdlessToolCallsDoNotOverwriteEachOther() = runBlocking {
        server.enqueue(
            sse(
                """{"choices":[{"delta":{"tool_calls":[{"function":{"name":"tap","arguments":"{\"x\":1}"}},{"function":{"name":"scroll","arguments":"{\"direction\":\"down\"}"}}]},"finish_reason":"tool_calls"}]}""",
            ),
        )
        val turn = client().next("i", listOf(InputItem.UserText("go")), listOf(tool)) {}
        assertEquals(listOf("tap", "scroll"), turn.calls.map { it.name })
    }

    @Test fun listModelsThrowsBadResponseOnNonJsonHtml() {
        server.enqueue(MockResponse().setBody("<html>captive portal</html>"))
        try {
            ChatCompletionsClient.listModels(endpoint(), "test-key", http)
            fail("expected ModelException")
        } catch (e: ModelException) {
            assertEquals(ModelFailure.BAD_RESPONSE, e.failure)
        }
    }

    @Test fun chunkedRequestSetsExactContentLengthAndSeparatesIdenticalStringsAcrossRoles() = runBlocking {
        server.enqueue(sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""))
        val shared = "same-literal"
        client().next(
            "한글 system",
            listOf(
                InputItem.DeveloperText(shared),
                InputItem.UserText(shared),
                InputItem.AssistantText(shared),
                InputItem.UserImage("QUJD", "image/jpeg"),
            ),
            listOf(tool),
        ) {}
        val req = server.takeRequest()
        val raw = req.body.readByteArray()
        assertEquals(raw.size.toString(), req.getHeader("Content-Length"))
        val messages = Json.parseToJsonElement(raw.decodeToString()).jsonObject["messages"]!!.jsonArray
        val firstUserParts = messages[1].jsonObject["content"]!!.jsonArray
        assertEquals("<app_context>\nsame-literal\n</app_context>", firstUserParts[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("same-literal", firstUserParts[1].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("same-literal", messages[2].jsonObject["content"]!!.jsonPrimitive.content)
        val imgPart = messages[3].jsonObject["content"]!!.jsonArray[0].jsonObject
        assertEquals("data:image/jpeg;base64,QUJD", imgPart["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
    }
}
