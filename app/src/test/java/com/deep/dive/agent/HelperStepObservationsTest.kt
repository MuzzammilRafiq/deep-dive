package com.deep.dive.agent

import com.deep.dive.model.InputItem
import com.deep.dive.model.ModelClient
import com.deep.dive.model.ModelTurn
import com.deep.dive.model.ToolSpec
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.UiNode
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HelperStepObservationsTest {
    private enum class End { STEP_LIMIT, REPORT, OWN_NOTE }

    /** One request as a model received it. */
    private data class Request(val instructions: String, val input: List<InputItem>, val tools: List<ToolSpec>)

    /** Read the reference actually delivered to this model. Neither side can see the other's request. */
    private class Script(val answer: (Int, String?) -> ModelTurn) : ModelClient {
        val refs = mutableListOf<String?>()
        val reminders = mutableListOf<String?>()
        val requests = mutableListOf<Request>()
        override suspend fun next(
            instructions: String, input: List<InputItem>, tools: List<ToolSpec>, onTextDelta: (String) -> Unit,
        ): ModelTurn {
            requests += Request(instructions, input.toList(), tools.toList())
            val reminder = input.filterIsInstance<InputItem.DeveloperText>().lastOrNull()?.text
            reminders += reminder
            val ref = reminder?.lineSequence()?.last()
                ?.takeIf { it.startsWith("Previous action observation ref: ") }?.substringAfterLast(' ')
            refs += ref
            return answer(refs.size, ref)
        }
    }

    private fun call(id: String, name: String, args: JsonObjectBuilder.() -> Unit) =
        InputItem.FunctionCall(id, name, buildJsonObject(args).toString())

    private fun turn(vararg calls: InputItem.FunctionCall) = ModelTurn(null, calls.toList(), null)

    private fun note(ref: String, text: String) = call("note", StepNoteModule.NAME) {
        put("ref", ref)
        put("text", text)
    }

    /** The main model's turn: its sentence about the previous action first, when it was given a reference. */
    private fun noted(ref: String?, text: String, next: InputItem.FunctionCall) =
        if (ref == null) turn(next) else turn(note(ref, text), next)

    private fun screen(label: String) = ScreenSnapshot("com.fixture", 1080, 2400, listOf(
        UiNode(0, listOf(0), "android.widget.Button", label, null, null, null, Bounds(100, 100, 300, 160), clickable = true),
    ))

    private data class Run(
        val events: List<AgentEvent>, val mainRefs: List<String?>, val helper: List<Request>, val helperRefs: List<String?>,
        val device: List<String>,
    )

    @Test fun aGenericDelegationIdentifiesItsLastControlOnlyInTheReturnedToolOutput() = runTest {
        suspend fun handoff(target: UiNode, lastTool: String, enabled: Boolean): String {
            val pages = listOf(screen("Menu"), screen("").copy(roots = listOf(target)), screen("Results"))
            val device = FakeDeviceController(pages)
            device.snapshotHook = { pages[device.calls.count { it.startsWith("tap(") || it.startsWith("longPress(") }] }
            val main = Script { turn, ref -> when (turn) {
                1 -> turn(call("delegate", "delegate") { put("task", "Browse the menu"); put("max_steps", 2) })
                2 -> noted(ref, "Results appeared.", call("finish", "finish") { put("summary", "Done") })
                else -> error("Unexpected main request")
            } }
            val helper = Script { turn, _ -> when (turn) {
                1 -> turn(call("menu", "tap") { put("index", 1) })
                2 -> turn(call("target", lastTool) { put("index", 1) })
                else -> error("Unexpected helper request")
            } }
            val loop = AgentLoop(main, ToolExecutor(device, FakeUserGate()), SteeringQueue(), helperModel = helper,
                describePreviousStep = enabled)
            val events = loop.run(emptyList(), "Browse the menu", observeFirst = false).toList()
            assertTrue(events.toString(), events.last() is AgentEvent.Finished)
            assertEquals(2, main.requests.size)
            assertEquals(2, helper.requests.size)
            assertEquals(enabled, main.refs.last() != null)
            assertTrue(main.reminders.none { it?.contains(target.text!!) == true })
            return main.requests.last().input.filterIsInstance<InputItem.FunctionOutput>().single().output
        }
        val search = screen("Search").roots.single()
        for (tool in listOf("tap", "long_press")) {
            assertTrue(handoff(search, tool, true).contains("Last helper control label: \"Search\""))
        }
        assertFalse(handoff(search, "tap", false).contains("Search"))
        val privateField = search.copy(text = "Private draft", editable = true)
        assertFalse(handoff(privateField, "tap", true).contains("Private draft"))
    }

    private suspend fun run(end: End, enabled: Boolean): Run {
        val pages = listOf(screen("Start"), screen("Search"), screen("Results"))
        val device = FakeDeviceController(pages)
        device.snapshotHook = { pages[device.calls.count { it.startsWith("tap(") }] }
        val main = Script { turn, ref ->
            when (turn) {
                1 -> turn(call("main-tap", "tap") { put("index", 1) })
                2 -> noted(ref, "Search is open.", call("delegate", "delegate") {
                    put("task", "Tap Search")
                    put("max_steps", if (end == End.STEP_LIMIT) 1 else 2)
                })
                3 -> noted(ref, "Results are visible.", call("finish", "finish") { put("summary", "Done") })
                else -> error("Unexpected main request $turn")
            }
        }
        val helper = Script { turn, _ ->
            val report = call("report", "report") { put("result", "Done") }
            when (turn) {
                1 -> turn(call("helper-tap", "tap") { put("index", 1) })
                // The helper is offered no note tool and is given no reference. Nothing is read from a note it sends anyway.
                2 -> if (end == End.OWN_NOTE) turn(note("made-up", "The helper wrote this."), report) else turn(report)
                else -> error("Unexpected helper request $turn")
            }
        }
        val loop = AgentLoop(main, ToolExecutor(device, FakeUserGate()), SteeringQueue(), helperModel = helper,
            describePreviousStep = enabled)
        val events = loop.run(emptyList(), "Open Search and use the helper to see results", observeFirst = true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        // Only a helper that stopped right after its action leaves that action for the main model to describe.
        assertEquals(enabled && end == End.STEP_LIMIT, main.reminders.last().orEmpty().contains("after the helper's tap call"))
        return Run(events, main.refs, helper.requests, helper.refs, device.calls)
    }

    @Test fun theHelperIsAskedNothingAndOnlyTheMainModelCanDescribeItsLastAction() = runTest {
        for (end in End.entries) {
            val baseline = run(end, false)
            val enabled = run(end, true)
            // Step notes add nothing to what the helper is sent: its prompt, input and tools are the same on and off.
            assertEquals(end.name, baseline.helper, enabled.helper)
            assertEquals(if (end == End.STEP_LIMIT) 1 else 2, enabled.helper.size)
            assertTrue(enabled.helper.all { request ->
                request.instructions == Helper.INSTRUCTIONS && request.tools.none { it.name == StepNoteModule.NAME }
            })
            assertTrue(enabled.helperRefs.all { it == null })
            assertEquals(3, enabled.mainRefs.size)
            assertEquals(baseline.mainRefs.size, enabled.mainRefs.size)
            assertEquals(baseline.device, enabled.device)
            assertEquals(2, enabled.device.count { it.startsWith("tap(") })
            assertTrue(baseline.mainRefs.all { it == null })
            assertTrue(baseline.events.none { it is AgentEvent.StepObserved })
            assertTrue(enabled.mainRefs[1] != null)
            assertEquals(end == End.STEP_LIMIT, enabled.mainRefs[2] != null)
            assertFalse(enabled.mainRefs[1] == enabled.mainRefs[2])
            val actions = enabled.events.filterIsInstance<AgentEvent.Acting>()
            assertEquals(3, actions.size) // main tap, delegate header, helper tap
            val expected = buildList {
                add(AgentEvent.StepObserved(actions.first().stepId!!, "Search is open."))
                // The helper's own turn after its tap (a report, or a note it was never offered) spends the reference.
                if (end == End.STEP_LIMIT) add(AgentEvent.StepObserved(actions.last().stepId!!, "Results are visible."))
            }
            assertEquals(end.name, expected, enabled.events.filterIsInstance<AgentEvent.StepObserved>())
            assertTrue(enabled.events.filterIsInstance<AgentEvent.StepDetail>()
                .last { it.stepId == actions.last().stepId }.uncertain != null)
        }
    }
}
