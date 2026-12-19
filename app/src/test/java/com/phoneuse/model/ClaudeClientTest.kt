package com.phoneuse.model

import com.phoneuse.app.RunWebSearch
import com.phoneuse.cards.SourceLink
import com.phoneuse.chat.SearchDetail
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Request building, response parsing and the SDK's streaming path against a local server. */
class ClaudeClientTest {
    private val client = ClaudeClient(ClaudeClient.build("test-key", "http://127.0.0.1:1/"), ModelOptions("claude-opus-5-5", fast = false, effort = "medium"))
    private val tool = ToolSpec("tap", "Tap a node", buildJsonObject { put("type", "object") })

    private fun roles(messages: List<JsonObject>) = messages.map { it["role"]!!.jsonPrimitive.content }
    private fun types(message: JsonObject) = message["content"]!!.jsonArray.map { it.jsonObject["type"]!!.jsonPrimitive.content }

    private fun turn(vararg blocks: JsonObject) = InputItem.Reasoning(buildJsonObject {
        put("type", ClaudeClient.TURN_TYPE)
        put("content", buildJsonArray { blocks.forEach { add(it) } })
    })

    private val thinking = buildJsonObject { put("type", "thinking"); put("thinking", "plan"); put("signature", "SIG") }
    private fun toolUse(id: String) = buildJsonObject { put("type", "tool_use"); put("id", id); put("name", "tap"); put("input", buildJsonObject {}) }

    @Test fun anUnreachableServerIsMarkedAsANetworkFailure() {
        try {
            kotlinx.coroutines.runBlocking { client.next("i", listOf(InputItem.UserText("go")), emptyList()) {} }
            org.junit.Assert.fail("expected ModelException")
        } catch (e: ModelException) {
            assertEquals(ModelFailure.NETWORK, e.failure)
        }
    }

    @Test fun aTurnGoesBackWholeWithItsThinkingAndAllResultsInOneUserMessage() {
        val input = listOf(
            InputItem.UserText("go"),
            turn(thinking, toolUse("a"), toolUse("b")),
            InputItem.FunctionCall("a", "tap", "{}"), InputItem.FunctionOutput("a", "OK 1"), InputItem.UserImage("SU1H", "image/jpeg"),
            InputItem.FunctionCall("b", "tap", "{}"), InputItem.FunctionOutput("b", "OK 2"),
        )
        val messages = client.messages(input)
        assertEquals(listOf("user", "assistant", "user"), roles(messages))
        // Thinking first and unchanged (signature kept), each call once.
        assertEquals(listOf("thinking", "tool_use", "tool_use"), types(messages[1]))
        assertEquals("SIG", messages[1]["content"]!!.jsonArray[0].jsonObject["signature"]!!.jsonPrimitive.content)
        // Every tool_result before the screenshot.
        assertEquals(listOf("tool_result", "tool_result", "image"), types(messages[2]))
        val source = messages[2]["content"]!!.jsonArray[2].jsonObject["source"]!!.jsonObject
        assertEquals("base64", source["type"]!!.jsonPrimitive.content)
        assertEquals("SU1H", source["data"]!!.jsonPrimitive.content)
    }

    @Test fun appContextBecomesATaggedUserTextAndOpenAiReasoningIsDropped() {
        val openAi = InputItem.Reasoning(buildJsonObject { put("type", "reasoning"); put("encrypted_content", "x") })
        val messages = client.messages(listOf(InputItem.DeveloperText("memory: likes tea"), InputItem.UserText("hi"), openAi, InputItem.AssistantText("hello")))
        assertEquals(listOf("user", "assistant"), roles(messages))
        val first = messages[0]["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(first, first.startsWith("<app_context>") && first.contains("likes tea"))
        assertFalse(messages.toString().contains("encrypted_content"))
    }

    @Test fun paramsCacheTheSystemAndLastToolAndUseAdaptiveThinkingWithEffort() {
        val params = client.params("be helpful", client.messages(listOf(InputItem.UserText("hi"))), listOf(tool, tool.copy(name = "swipe")))
        val body = Json.parseToJsonElement(com.anthropic.core.jsonMapper().writeValueAsString(params._body())).jsonObject
        assertEquals("claude-opus-5-5", body["model"]!!.jsonPrimitive.content)
        assertEquals("adaptive", body["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("medium", body["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertTrue(body["system"]!!.jsonArray[0].jsonObject.containsKey("cache_control"))
        val tools = body["tools"]!!.jsonArray.map { it.jsonObject }
        assertFalse(tools[0].containsKey("cache_control"))
        assertTrue(tools[1].containsKey("cache_control"))
        assertNull(body["temperature"])
    }

    @Test fun parsesTextCallsCitationsAndUsageCountingCachedInput() {
        val (turn, stop) = client.parse(
            Json.parseToJsonElement(
                """{"content":[
                  {"type":"thinking","thinking":"x","signature":"s"},
                  {"type":"text","text":"See ","citations":[{"type":"web_search_result_location","url":"https://a.example/x","title":"A"}]},
                  {"type":"tool_use","id":"t1","name":"tap","input":{"index":2}}],
                  "stop_reason":"tool_use",
                  "usage":{"input_tokens":10,"output_tokens":5,"cache_read_input_tokens":90,"cache_creation_input_tokens":0}}""",
            ).jsonObject,
        )
        assertEquals("tool_use", stop)
        assertEquals("See ", turn.text)
        assertEquals(InputItem.FunctionCall("t1", "tap", """{"index":2}"""), turn.calls.single())
        assertEquals(Usage(100, 5, 90), turn.usage)
        assertEquals("https://a.example/x", turn.citations.single().url)
    }

    @Test fun aRefusalRunsNoCalls() {
        val (turn, _) = client.parse(
            Json.parseToJsonElement("""{"content":[{"type":"tool_use","id":"t1","name":"tap","input":{}}],"stop_reason":"refusal"}""").jsonObject,
        )
        assertTrue(turn.calls.isEmpty())
        assertTrue(turn.text!!.isNotEmpty())
    }

    @Test fun searchResultsBelongToTheirToolUseEvenWhenReturnedAfterAnotherSearch() {
        val blocks = Json.parseToJsonElement("""[
            {"type":"server_tool_use","id":"one","name":"web_search","input":{"query":"first query"}},
            {"type":"server_tool_use","id":"two","name":"web_search","input":{"query":"second query"}},
            {"type":"web_search_tool_result","tool_use_id":"two","content":{"type":"web_search_tool_result_error"}},
            {"type":"web_search_tool_result","tool_use_id":"other","content":[{"type":"web_search_result","url":"https://unrelated.example/"}]},
            {"type":"web_search_tool_result","tool_use_id":"one","content":[
                {"type":"web_search_result","url":"https://a.example/x","title":"Page"},
                {"type":"web_search_result","url":"https://a.example/x","title":"Duplicate"},
                {"type":"web_search_result","url":"file:///unsafe"}]},
            {"type":"text","text":"Answer","citations":[{"type":"web_search_result_location","url":"https://unattributed.example/"}]}
        ]""").jsonArray
        assertEquals(listOf(
            WebSearchCall("one", listOf("first query"), listOf(Citation("Page", "https://a.example/x"))),
            WebSearchCall("two", listOf("second query")),
        ), client.webSearches(blocks).calls)
    }

    @Test fun aPausedSearchKeepsItsResultsAndTheResumedAnswersCitations() = runBlocking {
        val page = Citation("Museum hours", "https://museum.example/hours")
        val other = Citation("Visit the museum", "https://museum.example/visit")
        val search = WebSearchCall("srvtoolu_1", listOf("museum hours"))
        MockWebServer().use { server ->
            server.enqueue(stream("pause_turn",
                """{"type":"content_block_start","index":0,"content_block":{"type":"server_tool_use","id":"srvtoolu_1","name":"web_search","input":{}}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"query\":\"museum hours\"}"}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"content_block_start","index":1,"content_block":{"type":"web_search_tool_result","tool_use_id":"srvtoolu_1","content":[{"type":"web_search_result","url":"${page.url}","title":"${page.title}","encrypted_content":"opaque1"},{"type":"web_search_result","url":"${other.url}","title":"${other.title}","encrypted_content":"opaque2"}]}}""",
                """{"type":"content_block_stop","index":1}""",
            ))
            server.enqueue(stream("end_turn",
                """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Open today."}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"citations_delta","citation":{"type":"web_search_result_location","url":"${page.url}","title":"${page.title}","cited_text":"Open today","encrypted_index":"opaque"}}}""",
                """{"type":"content_block_stop","index":0}""",
            ))
            val sdk = ClaudeClient.build("test-key", server.url("/").toString())
            try {
                val streamed = mutableListOf<WebSearchCall>()
                val client = ClaudeClient(sdk, ModelOptions("claude-opus-5-5", false, "medium", webSearch = true))
                val answer = client.next("i", listOf(InputItem.UserText("Is it open?")), emptyList(), {}, streamed::add)
                assertEquals(2, server.requestCount)
                assertEquals(listOf(search), streamed)
                assertEquals(listOf(search.copy(sources = listOf(page, other))), answer.searches)
                assertEquals(listOf(page), answer.citations)
                assertEquals("Open today.", answer.text)
            } finally {
                sdk.close()
            }
        }
    }

    @Test fun delayedSearchResultAfterAClientToolStaysWithTheOriginalQuery() = runBlocking {
        val page = Citation("Museum hours", "https://museum.example/hours")
        MockWebServer().use { server ->
            server.enqueue(stream("tool_use",
                """{"type":"content_block_start","index":0,"content_block":{"type":"server_tool_use","id":"srvtoolu_1","name":"web_search","input":{}}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"query\":\"museum hours\"}"}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"tap","input":{}}}""",
                """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{}"}}""",
                """{"type":"content_block_stop","index":1}""",
            ))
            server.enqueue(stream("end_turn",
                """{"type":"content_block_start","index":0,"content_block":{"type":"web_search_tool_result","tool_use_id":"srvtoolu_1","content":[{"type":"web_search_result","url":"${page.url}","title":"${page.title}","encrypted_content":"opaque"}]}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
                """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Open today."}}""",
                """{"type":"content_block_delta","index":1,"delta":{"type":"citations_delta","citation":{"type":"web_search_result_location","url":"${page.url}","title":"${page.title}","cited_text":"Open today","encrypted_index":"opaque"}}}""",
                """{"type":"content_block_stop","index":1}""",
            ))
            val sdk = ClaudeClient.build("test-key", server.url("/").toString())
            try {
                val client = ClaudeClient(sdk, ModelOptions("claude-opus-5-5", false, "medium", webSearch = true))
                val run = RunWebSearch()
                val input = listOf(InputItem.UserText("Is the museum open?"))
                val first = client.next("i", input, listOf(tool), {}, run::searching)
                run.completed(first.searches, first.citations)
                run.nextTurn()
                val followUp = input + first.reasoning + first.calls + InputItem.FunctionOutput(first.calls.single().callId, "OK")
                val second = client.next("i", followUp, listOf(tool), {}, run::searching)
                run.completed(second.searches, second.citations, second.deferredSearchResults)
                assertEquals(emptyList<WebSearchCall>(), second.searches)
                assertEquals(listOf(page), second.citations)
                val saved = run.snapshot()
                assertEquals(1, saved.webSearches)
                assertEquals(listOf(SearchDetail(listOf("museum hours"), listOf(SourceLink(page.title, page.url)))), saved.searchDetails)
                val independentRun = RunWebSearch()
                independentRun.completed(second.searches, second.citations, second.deferredSearchResults)
                assertEquals(0, independentRun.snapshot().webSearches)
            } finally {
                sdk.close()
            }
        }
    }

    private fun stream(stopReason: String, vararg blocks: String): MockResponse {
        val start = """{"type":"message_start","message":{"id":"msg_test","type":"message","role":"assistant","model":"claude-opus-5-5","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":4,"output_tokens":1}}}"""
        val finish = """{"type":"message_delta","delta":{"stop_reason":"$stopReason","stop_sequence":null},"usage":{"output_tokens":8}}"""
        val body = (listOf(start) + blocks + finish + """{"type":"message_stop"}""").joinToString("") { data ->
            val type = Json.parseToJsonElement(data).jsonObject.getValue("type").jsonPrimitive.content
            "event: $type\ndata: $data\n\n"
        }
        return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
    }
}
