package com.deep.dive.live

import com.deep.dive.agent.ToolExecutor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveToolSchemasTest {
    private fun List<LiveToolDeclaration>.named(name: String) = single { it.name == name }
    private val LiveToolDeclaration.properties: Set<String> get() = parametersSchema.getValue("properties").jsonObject.keys
    private val LiveToolDeclaration.required: List<String>
        get() = (parametersSchema["required"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()

    @Test
    fun tellsThinkingModelsApart() {
        assertTrue(isThinkingLiveModel("gemini-3.8-live-extended-thinking"))
        assertTrue(isThinkingLiveModel("Gemini-Live-THINKING"))
        assertFalse(isThinkingLiveModel("gemini-3.8-live"))
    }

    @Test
    fun onlyTheHandoverIsNonBlocking() {
        val async = delegateToolDeclarations(nonBlocking = true)
        assertEquals(listOf("run_phone_task", "steer_phone_task", "check_phone_task", "answer_task_approval", "stop_phone_task"), async.map { it.name })
        assertEquals(listOf("run_phone_task"), async.filter { it.nonBlocking }.map { it.name })
        assertTrue(delegateToolDeclarations(nonBlocking = false).none { it.nonBlocking })
        assertEquals(listOf("task"), async.named("run_phone_task").required)
        assertEquals(setOf("task", "queue", "result_count"), async.named("run_phone_task").properties)
        assertEquals(listOf("instruction"), async.named("steer_phone_task").required)
        assertEquals(listOf("approved"), async.named("answer_task_approval").required)
        assertEquals(setOf("question"), async.named("check_phone_task").properties)
        assertTrue(async.named("check_phone_task").required.isEmpty())
    }

    @Test
    fun directModeOffersTheLeanScreenTools() {
        val tools = directToolDeclarations()
        assertEquals(
            listOf(
                "get_screen", "tap", "long_press", "type_text", "tap_and_type", "scroll", "swipe", "drag", "press_back", "press_home", "open_app", "list_apps", "wait",
            ),
            tools.map { it.name },
        )
        assertEquals(setOf("index", "x", "y"), tools.named("tap").properties)
        assertEquals(emptyList<String>(), tools.named("tap").required)
        assertEquals(listOf("text"), tools.named("type_text").required)
        assertEquals(setOf("index", "text", "submit"), tools.named("type_text").properties)
        assertEquals(listOf("text"), tools.named("tap_and_type").required)
        assertEquals(setOf("index", "x", "y", "text", "submit"), tools.named("tap_and_type").properties)
        assertEquals(listOf("direction"), tools.named("scroll").required)
        assertEquals(listOf("x1", "y1", "x2", "y2"), tools.named("swipe").required)
        assertEquals(listOf("x1", "y1", "x2", "y2"), tools.named("drag").required)
        assertEquals(setOf("x1", "y1", "x2", "y2", "hold_ms", "duration_ms"), tools.named("drag").properties)
        assertEquals(listOf("name"), tools.named("open_app").required)
        assertTrue(tools.all { it.parametersSchema.getValue("type").jsonPrimitive.content == "object" && !it.nonBlocking })
        assertTrue("too long for Live", tools.sumOf { it.description.length + it.parametersSchema.toString().length } < 3_600)
    }

    @Test
    fun everyDirectToolReachesOneOfTheExecutors() {
        for (tool in directToolDeclarations()) {
            val mapped = toExecutorCall(LiveToolCall("1", tool.name, JsonObject(emptyMap())))
            assertTrue(tool.name, mapped != null && (mapped.name in ToolExecutor.DEVICE_TOOLS || mapped.name == "list_apps"))
        }
        assertNull(toExecutorCall(LiveToolCall("1", "open_uri", JsonObject(emptyMap()))))
        val wait = toExecutorCall(LiveToolCall("1", "wait", buildJsonObject { put("seconds", 60) }))!!
        assertEquals("""{"ms":5000}""", wait.argumentsJson)
        assertEquals("""{"key":"back"}""", toExecutorCall(LiveToolCall("1", "press_back", JsonObject(emptyMap())))!!.argumentsJson)
    }

    @Test
    fun splitsAndTrimsTheScreen() {
        val short = directResponse("OK\n\n# Screen\n[1] Send")
        assertEquals("OK", short.getValue("result").jsonPrimitive.content)
        assertEquals("[1] Send", short.getValue("screen").jsonPrimitive.content)
        val long = directResponse("# Screen\n" + (1..2_000).joinToString("\n") { "[$it] Row" }).getValue("screen").jsonPrimitive.content
        assertTrue(long.length < 5_200)
        assertTrue(long.contains("did not fit"))
        assertEquals(JsonPrimitive("app not found: X"), directResponse("ERROR: app not found: X")["error"])
    }

    @Test
    fun instructionsCarryTheirMode() {
        val delegate = buildDelegateInstructions("ChatGPT subscription · gpt", "Monday, 9:00 AM", "User: hi")
        for (part in listOf("run_phone_task", "steer_phone_task", "stop_phone_task", "check_phone_task", "answer_task_approval", "Never say a task is done", "On it", "ChatGPT subscription · gpt", "Monday, 9:00 AM", "User: hi", "not spoken aloud", "always speaks English", "always answer in English", "3 to 10 words")) {
            assertTrue(part, part in delegate)
        }
        val direct = buildDirectInstructions("Monday, 9:00 AM", "")
        for (part in listOf("get_screen", "without asking for confirmation", "not spoken aloud", "always speaks English", "always answer in English", "3 to 10 words", "Monday, 9:00 AM", "Never announce a step", "start with [app]", "The user uses the phone too")) assertTrue(part, part in direct)
        assertTrue("all requested names or titles in order" in delegate)
        assertTrue("answer as soon as you have N" in direct)
        assertFalse("run_phone_task" in direct)
        assertFalse("conversation so far" in direct)
        assertFalse("Ask the user before" in direct)
        assertFalse("Set risk" in direct)
    }

    @Test
    fun speakableDropsWhatIsNotSpoken() {
        assertEquals(
            "Done Sent bold to Anna, see the site or [link] [code] first second",
            speakable("# Done\nSent **bold** to `Anna`, see [the site](https://a.b) or https://c.d/e\n```kotlin\nval a = 1\n```\n- first\n- second"),
        )
        assertEquals("Name, Price. Tea, 3.", speakable("| Name | Price |\n|---|---|\n| Tea | 3 |"))
        assertEquals("", speakable(" \n "))
    }

    @Test
    fun speakableEndsOnASentenceAndSaysWhatIsLeft() {
        val spoken = speakable("This is a sentence. ".repeat(200))
        assertTrue(spoken.length < 1_300)
        assertTrue(spoken.contains("sentence. … ("))
        assertTrue(spoken.endsWith("more characters left out)"))
    }

    @Test
    fun onlyAPlainYesApproves() {
        for (yes in listOf("Yes.", " yeah, go ahead", "Sure, send it please", "No problem, do it", "네", "نعم")) {
            assertEquals(yes, true, LiveVoiceUserGate.spokenAnswer(yes))
        }
        for (no in listOf("No", "yes, but not now", "wait", "Don’t send it", "아니요", "لا")) {
            assertEquals(no, false, LiveVoiceUserGate.spokenAnswer(no))
        }
        for (unclear in listOf("what does it say?", "is that ok?", "yes, to Anna", "hmm", "")) {
            assertNull(unclear, LiveVoiceUserGate.spokenAnswer(unclear))
        }
    }
}
