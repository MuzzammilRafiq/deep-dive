package com.phoneuse.agent

import com.phoneuse.app.RunSteps
import com.phoneuse.chat.StepLog
import com.phoneuse.chat.StepsCodec
import com.phoneuse.i18n.Lang
import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelClient
import com.phoneuse.model.ModelTurn
import com.phoneuse.model.ToolSpec
import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class StepDescriptionLoopTest {
    private class Script(val reply: (Int, String?) -> ModelTurn) : ModelClient {
        val inputs = mutableListOf<List<InputItem>>()
        val offeredTools = mutableListOf<Set<String>>()
        override suspend fun next(
            instructions: String, input: List<InputItem>, tools: List<ToolSpec>, onTextDelta: (String) -> Unit,
        ): ModelTurn {
            inputs += input.toList()
            offeredTools += tools.map { it.name }.toSet()
            val ref = input.filterIsInstance<InputItem.DeveloperText>().lastOrNull()?.text?.substringAfterLast(' ')
            return reply(inputs.size, ref)
        }
    }

    private fun screen(label: String) = ScreenSnapshot("test.app", 1080, 2400, listOf(UiNode(
        0, listOf(0), "android.widget.Button", label, null, null, "test.app:id/button",
        Bounds(0, 80, 200, 180), clickable = true,
    )))

    private fun call(name: String) = InputItem.FunctionCall(name, name, buildJsonObject {
        when (name) {
            "tap" -> put("index", 1)
            "finish" -> put("summary", "Done")
        }
    }.toString())

    /** The model's sentence about the previous action: a call of its own, sent with the turn's action. */
    private fun note(ref: String, text: String = "A list of results appeared.") =
        InputItem.FunctionCall("note", StepNoteModule.NAME, buildJsonObject {
            put("ref", ref)
            put("text", text)
        }.toString())

    private fun turn(vararg calls: InputItem.FunctionCall) = ModelTurn(null, calls.toList(), null)
    private fun loop(model: Script, device: DeviceController, enabled: Boolean = true) =
        AgentLoop(model, ToolExecutor(device, FakeUserGate()), SteeringQueue(), describePreviousStep = enabled)

    @Test fun aLabeledLinkKeepsItsIntentSeparateFromItsObservedOutcomeInLiveAndSavedChat() = runTest {
        val uri = "https://user:pass@maps.example.org:8443/search?q=City%20Hall#private"
        val label = "Find City Hall on the map"
        val rowText = "$label · maps.example.org"
        val observed = "The map showed a City Hall result."
        val device = FakeDeviceController(listOf(screen("City Hall")))
        val model = Script { n, ref -> when (n) {
            1 -> turn(InputItem.FunctionCall("open", "open_uri", buildJsonObject {
                put("uri", uri)
                put("label", label)
            }.toString()))
            2 -> turn(note(requireNotNull(ref), observed), call("finish"))
            else -> error("Unexpected request")
        } }
        val live = mutableListOf<List<StepLog>>()
        val rows = RunSteps { live += it }
        loop(model, device).run(emptyList(), "Find City Hall", false).collect { event ->
            when (event) {
                is AgentEvent.Acting -> rows.append(event.description, event.stepId)
                is AgentEvent.StepDetail -> rows.result(event.stepId, event.direct, event.uncertain)
                is AgentEvent.StepObserved -> rows.observed(event.stepId, event.observation)
                is AgentEvent.Failed -> error(event.message)
                else -> Unit
            }
        }
        val fact = ActionFact.Dispatched("open_uri", true)
        val own = fact.detail() + " " + checkNotNull(fact.uncertain)
        val expected = listOf(StepLog(rowText, own, observed))
        assertEquals(rowText, live.first().single().text)
        assertEquals(expected, live.last())
        assertEquals(expected, StepsCodec.decode(StepsCodec.encode(rows.finish())))
        // What the expanded row reads: the app's own account first, then the model's sentence as the model's.
        assertEquals("$own\nAI가 본 내용: $observed", expected.single().detailText)
        assertEquals(listOf("openUri($uri)"), device.calls.filter { it.startsWith("openUri(") })
        assertEquals(2, model.inputs.size)
    }

    @Test fun absentOrUnusableLinkLabelsUseTheLocalizedFallbackAndStillOpenTheOriginalUri() = runTest {
        val uri = "https://example.org/private-query"
        val labels = listOf(
            null, JsonNull, JsonPrimitive(42), buildJsonObject { put("text", "Open") }, JsonPrimitive("   "),
            JsonPrimitive("Search\nResults"), JsonPrimitive("x".repeat(1000)), JsonPrimitive(uri),
            JsonPrimitive("Open $uri"), JsonPrimitive("geo:0,0?q=park"), JsonPrimitive("Open android.settings.DISPLAY_SETTINGS"),
        )
        val previousLanguage = Lang.korean
        try {
            for (korean in listOf(false, true)) {
                Lang.korean = korean
                // Each open lands on a new screen: the same link going nowhere would be a loop.
                val device = FakeDeviceController((1..40).map { screen("Results $it") })
                val model = Script { n, _ ->
                    if (n > labels.size) turn(call("finish"))
                    else turn(InputItem.FunctionCall("open$n", "open_uri", buildJsonObject {
                        put("uri", uri)
                        labels[n - 1]?.let { put("label", it) }
                    }.toString()))
                }
                val events = loop(model, device).run(emptyList(), "Open the link", false).toList()
                assertTrue(events.toString(), events.last() is AgentEvent.Finished)
                val fallback = if (korean) "링크 열기" else "Open link"
                assertEquals(List(labels.size) { "$fallback · example.org" }, events.filterIsInstance<AgentEvent.Acting>().map { it.description })
                assertEquals(List(labels.size) { "openUri($uri)" }, device.calls.filter { it.startsWith("openUri(") })
                assertEquals(labels.size + 1, model.inputs.size)
            }
        } finally {
            Lang.korean = previousLanguage
        }
    }

    @Test fun appLinksShowOnlyDestinationHostsAndLeavePrivateRoutesUnexpanded() = runTest {
        val fallback = "링크 열기"
        val cases = listOf(
            "myapp://links.example.org/private" to "$fallback · links.example.org",
            "intent://maps.example.org/stop#Intent;scheme=https;package=maps.app;end" to "$fallback · maps.example.org",
            "https://bücher.example/catalog" to "$fallback · xn--bcher-kva.example",
            "https://search.example.org/results?q=city hall seoul" to "$fallback · search.example.org",
            "https://routes.example.org/dir?stops=37.56,126.97|37.57,126.98" to "$fallback · routes.example.org",
            "android.settings.DISPLAY_SETTINGS" to fallback,
            "myapp://search/private" to fallback,
            "tel:+15555550123" to fallback,
            "smsto://555.555.0123/draft" to fallback,
            "mailto://contact.name@example.org" to fallback,
            "https:///no-host.example.org" to fallback,
        )
        val device = FakeDeviceController(listOf(screen("Home")))
        val model = Script { n, _ ->
            if (n > cases.size) turn(call("finish"))
            else turn(InputItem.FunctionCall("open$n", "open_uri", buildJsonObject { put("uri", cases[n - 1].first) }.toString()))
        }
        val events = loop(model, device).run(emptyList(), "Open links", false).toList()
        assertEquals(cases.map { it.second }, events.filterIsInstance<AgentEvent.Acting>().map { it.description })
        assertEquals(cases.map { "openUri(${it.first})" }, device.calls.filter { it.startsWith("openUri(") })
    }

    @Test fun aLinkLabelCannotTurnAFailedOpenIntoASuccessfulOutcome() = runTest {
        val device = FakeDeviceController(listOf(screen("Home"))).apply { failAll = true }
        val model = Script { n, ref ->
            assertNull(ref)
            if (n == 1) turn(InputItem.FunctionCall("open", "open_uri", """{"uri":"maps:bus","label":"Find bus stops"}"""))
            else turn(call("finish"))
        }
        val events = loop(model, device).run(emptyList(), "Find bus stops", false).toList()
        assertEquals("Find bus stops", events.filterIsInstance<AgentEvent.Acting>().single().description)
        assertEquals(ActionFact.Failed.detail(), events.filterIsInstance<AgentEvent.StepDetail>().single().direct)
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertEquals(2, model.inputs.size)
    }

    @Test fun searchObservationRidesTheNextTapWithoutAddingARequestOrDeviceRead() = runTest {
        suspend fun run(enabled: Boolean): List<String> {
            val device = FakeDeviceController(listOf(screen("Search")))
            device.snapshotHook = { if (device.calls.any { it.startsWith("tap(") }) screen("First result") else it }
            val model = Script { n, ref -> when (n) {
                1 -> turn(call("tap"), call("list_apps"))
                2 -> {
                    assertEquals(enabled, ref != null)
                    if (ref != null) turn(note(ref), call("tap")) else turn(call("tap"))
                }
                3 -> turn(call("finish"))
                else -> error("Unexpected follow-up call")
            } }
            val events = loop(model, device, enabled).run(emptyList(), "Open the first result", true).toList()
            // The note is one tool, offered only with the feature on. It adds no row of its own.
            assertTrue(model.offeredTools.all { (StepNoteModule.NAME in it) == enabled })
            val rows = events.filterIsInstance<AgentEvent.Acting>()
            assertEquals(3, rows.size)
            val seen = events.filterIsInstance<AgentEvent.StepObserved>()
            if (enabled) {
                assertEquals(AgentEvent.StepObserved(rows.first().stepId!!, "A list of results appeared."), seen.single())
                assertTrue(events.indexOf(seen.single()) > events.indexOf(rows[1]))
                assertTrue(events.indexOf(seen.single()) < events.indexOf(rows[2]))
                val request = model.inputs[1]
                assertEquals("list_apps", request.filterIsInstance<InputItem.FunctionOutput>().last().callId)
                assertTrue(request.filterIsInstance<InputItem.DeveloperText>().single().text.contains("after your tap call"))
            } else assertTrue(seen.isEmpty())
            assertTrue(events.last() is AgentEvent.Finished)
            assertEquals(3, model.inputs.size)
            assertEquals(2, device.calls.count { it.startsWith("tap(") })
            return device.calls
        }
        assertEquals(run(false), run(true))
    }

    @Test fun onlyTheAcceptedScreenCanDescribeTheTapAfterASpeculativeRestart() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        val model = Script { n, ref -> when (n) {
            1 -> turn(call("tap"))
            2 -> turn(note(requireNotNull(ref), "From the discarded response."), call("finish"))
            3 -> turn(note(requireNotNull(ref), "The results are visible."), call("finish"))
            else -> error("Unexpected follow-up call")
        } }
        device.quickWindowMs = 1000
        device.liveHash = { if (model.inputs.size == 2) 42 else null }
        device.snapshotHook = { if (model.inputs.size >= 2) screen("First result") else it }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        assertEquals(3, model.inputs.size)
        assertEquals("The results are visible.", events.filterIsInstance<AgentEvent.StepObserved>().single().observation)
        assertEquals(1, device.calls.count { it.startsWith("tap(") })
    }

    @Test fun aTruncatedSpeculativeReplacementRevokesThePreviousScreenReference() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        var oldRef: String? = null
        val model = Script { n, ref -> when (n) {
            1 -> turn(call("tap"))
            2 -> {
                oldRef = requireNotNull(ref)
                turn(note(ref, "From the discarded response."), call("finish"))
            }
            3 -> {
                assertNull(ref)
                turn(note(oldRef!!, "The results are visible."), call("finish"))
            }
            else -> error("Unexpected follow-up call")
        } }
        device.quickWindowMs = 1000
        device.liveHash = { if (model.inputs.size == 2) 42 else null }
        device.snapshotHook = { if (model.inputs.size >= 2) screen("First result").copy(truncated = true) else it }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        assertTrue(events.last() is AgentEvent.Finished)
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertNotNull(events.filterIsInstance<AgentEvent.StepDetail>().last().uncertain)
        assertEquals(3, model.inputs.size)
        assertEquals(1, device.calls.count { it.startsWith("tap(") })
    }

    @Test fun aVoiceTakeoverBeforeTheReplacementScreenRevokesThePreviousActionReference() = runTest {
        val inner = FakeDeviceController(listOf(screen("Search")))
        var sessions = 0
        val device = object : DeviceController by inner {
            override fun interruptions() = sessions
        }
        var oldRef: String? = null
        val model = Script { n, ref -> when (n) {
            1 -> turn(call("tap"))
            2 -> {
                oldRef = requireNotNull(ref)
                sessions++
                turn(note(ref, "From the discarded response."), call("finish"))
            }
            3 -> {
                assertNull(ref)
                turn(note(oldRef!!, "Calendar appeared."), call("finish"))
            }
            else -> error("Unexpected follow-up call")
        } }
        inner.quickWindowMs = 1000
        inner.liveHash = { if (model.inputs.size == 2) 42 else null }
        inner.snapshotHook = { if (sessions > 0) screen("Calendar") else it }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        assertEquals(3, model.inputs.size)
        assertTrue(model.inputs.last().filterIsInstance<InputItem.UserText>().last().text.contains("Calendar"))
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertNotNull(events.filterIsInstance<AgentEvent.StepDetail>().last().uncertain)
        assertEquals(1, inner.calls.count { it.startsWith("tap(") })
    }

    /**
     * Text beside a note may be the answer or a progress update, and nothing a provider sends tells the loop which.
     * So the run ends only on finish or on a response with no call at all; the tests below cover each case.
     */
    @Test fun aProgressUpdateSentWithANoteDoesNotFinishTheTask() = runTest {
        val update = "The results opened. I'll tap the first result next."
        val device = FakeDeviceController(listOf(screen("Search")))
        device.snapshotHook = { if (device.calls.any { it.startsWith("tap(") }) screen("First result") else it }
        val refs = mutableListOf<String?>()
        val model = Script { n, ref ->
            refs += ref
            when (n) {
                1 -> turn(call("tap"))
                2 -> ModelTurn(update, listOf(note(requireNotNull(ref))), null)
                3 -> turn(call("tap"))
                4 -> turn(call("finish"))
                else -> error("Unexpected request")
            }
        }
        val events = loop(model, device).run(emptyList(), "Open the first result", true).toList()

        val tapCalls = device.calls.count { it.startsWith("tap(") }
        val seen = "${model.inputs.size} requests, $tapCalls taps, ended with ${events.last()}"
        assertEquals(seen, 2, tapCalls)
        assertEquals(seen, 4, model.inputs.size)
        // Finished comes once, from the explicit finish, after the second tap's row.
        assertEquals(seen, AgentEvent.Finished("Done"), events.last())
        assertEquals(seen, 1, events.count { it is AgentEvent.Finished })
        val taps = events.filterIsInstance<AgentEvent.Acting>()
        assertEquals(seen, 2, taps.size)
        assertTrue(seen, events.indexOf(taps.last()) < events.lastIndex)
        // The update is shown as progress and the note beside it is still read, for the first tap.
        assertEquals(listOf(AgentEvent.Log(update)), events.filterIsInstance<AgentEvent.Log>())
        assertEquals(AgentEvent.StepObserved(taps.first().stepId!!, "A list of results appeared."),
            events.filterIsInstance<AgentEvent.StepObserved>().single())
        // The response was not spent on the note alone, so the second tap is asked about as well.
        assertNull(refs[2])
        assertNotNull(refs[3])
        assertNotEquals(refs[1], refs[3])
    }

    @Test fun anExplicitFinishWithANoteFinishesOnTheSameTurn() = runTest {
        checkFinishWithNote(maxSteps = 150)
    }

    @Test fun anExplicitFinishWithANoteFinishesOnTheLastAllowedTurn() = runTest {
        checkFinishWithNote(maxSteps = 2)
    }

    private suspend fun checkFinishWithNote(maxSteps: Int) {
        // With and without text beside the two calls: finish is what ends the run.
        for (text in listOf(null, "The results page is open.")) {
            val device = FakeDeviceController(listOf(screen("Search")))
            device.snapshotHook = { if (device.calls.any { it.startsWith("tap(") }) screen("Results") else it }
            val model = Script { n, ref -> when (n) {
                1 -> turn(call("tap"))
                2 -> ModelTurn(text, listOf(note(requireNotNull(ref)), call("finish")), null)
                else -> error("Unexpected request")
            } }
            val loop = AgentLoop(model, ToolExecutor(device, FakeUserGate()), SteeringQueue(), maxSteps = maxSteps)
            val events = loop.run(emptyList(), "Tap Search", true).toList()

            assertEquals(AgentEvent.Finished("Done"), events.last())
            assertEquals(2, model.inputs.size)
            assertEquals(1, device.calls.count { it.startsWith("tap(") })
            val step = events.filterIsInstance<AgentEvent.Acting>().single()
            assertEquals(AgentEvent.StepObserved(step.stepId!!, "A list of results appeared."),
                events.filterIsInstance<AgentEvent.StepObserved>().single())
        }
    }

    @Test fun anAnswerWithNoCallFinishesWithoutAnotherRequestEvenOnTheLastAllowedTurn() = runTest {
        val answer = "The results page is open."
        for (maxSteps in listOf(150, 2)) {
            val device = FakeDeviceController(listOf(screen("Search")))
            device.snapshotHook = { if (device.calls.any { it.startsWith("tap(") }) screen("Results") else it }
            val model = Script { n, ref -> when (n) {
                1 -> turn(call("tap"))
                2 -> {
                    // A note was offered. Leaving it out costs nothing.
                    assertNotNull(ref)
                    ModelTurn(answer, emptyList(), null)
                }
                else -> error("Unexpected request")
            } }
            val loop = AgentLoop(model, ToolExecutor(device, FakeUserGate()), SteeringQueue(), maxSteps = maxSteps)
            val events = loop.run(emptyList(), "Tap Search", true).toList()

            assertEquals(AgentEvent.Finished(answer), events.last())
            assertEquals(2, model.inputs.size)
            assertFalse(events.contains(AgentEvent.Log(answer)))
            assertEquals(1, device.calls.count { it.startsWith("tap(") })
            assertTrue(events.none { it is AgentEvent.StepObserved })
        }
    }

    @Test fun anAnswerSentWithOnlyANoteIsAskedAgainAtOneMoreRequest() = runTest {
        val first = "The results page is open."
        val again = "The results page is open now."
        suspend fun run(maxSteps: Int): Pair<Script, List<AgentEvent>> {
            val device = FakeDeviceController(listOf(screen("Search")))
            device.snapshotHook = { if (device.calls.any { it.startsWith("tap(") }) screen("Results") else it }
            val model = Script { n, ref -> when (n) {
                1 -> turn(call("tap"))
                2 -> ModelTurn(first, listOf(note(requireNotNull(ref))), null)
                3 -> {
                    // No action came in between, so there is nothing new to describe.
                    assertNull(ref)
                    ModelTurn(again, emptyList(), null)
                }
                else -> error("Unexpected request")
            } }
            val loop = AgentLoop(model, ToolExecutor(device, FakeUserGate()), SteeringQueue(), maxSteps = maxSteps)
            val events = loop.run(emptyList(), "Tap Search", true).toList()
            assertEquals(1, device.calls.count { it.startsWith("tap(") })
            val step = events.filterIsInstance<AgentEvent.Acting>().single()
            assertEquals(AgentEvent.StepObserved(step.stepId!!, "A list of results appeared."),
                events.filterIsInstance<AgentEvent.StepObserved>().single())
            return model to events
        }
        // The note's call is answered like any other, and the model's next response with no call is the answer.
        val (model, events) = run(maxSteps = 150)
        assertEquals(AgentEvent.Finished(again), events.last())
        assertEquals(3, model.inputs.size)
        assertEquals(listOf(AgentEvent.Log(first)), events.filterIsInstance<AgentEvent.Log>())
        val next = model.inputs.last()
        assertTrue(InputItem.AssistantText(first) in next)
        assertEquals(InputItem.FunctionOutput("note", "OK"), next.last())
        // With no turn left to ask again, the run stops at the limit: the loop does not take the text for the answer.
        val (limited, stopped) = run(maxSteps = 2)
        assertEquals(2, limited.inputs.size)
        assertEquals(AgentEvent.Failed("단계 한도 초과"), stopped.last())
    }

    private data class SteeredRun(val requests: Int, val taps: Int, val freshRefForSecondTap: Boolean, val secondTapNoteRead: Boolean)

    @Test fun aQueuedInstructionAfterAnAnswerKeepsTheTurnAndStillAsksAboutTheNextTap() = runTest {
        val firstAnswer = "The results page is open."
        val instruction = "Open the first result."
        val secondNote = "The first result opened."
        suspend fun run(withNote: Boolean): SteeredRun {
            val device = FakeDeviceController(listOf(screen("Search")))
            device.snapshotHook = { if (device.calls.any { it.startsWith("tap(") }) screen("First result") else it }
            val steering = SteeringQueue()
            val firstTap = InputItem.FunctionCall("tap-1", "tap", """{"index":1}""")
            val secondTap = InputItem.FunctionCall("tap-2", "tap", """{"index":1}""")
            var firstNote: InputItem.FunctionCall? = null
            val refs = mutableListOf<String?>()
            val model = Script { n, ref ->
                refs += ref
                when (n) {
                    1 -> turn(firstTap)
                    2 -> {
                        // The user writes while the answer is being written.
                        assertTrue(steering.post(instruction))
                        if (withNote) firstNote = note(requireNotNull(ref))
                        ModelTurn(firstAnswer, listOfNotNull(firstNote), null)
                    }
                    3 -> turn(secondTap)
                    4 -> if (ref != null) turn(note(ref, secondNote), call("finish")) else turn(call("finish"))
                    else -> error("Unexpected request")
                }
            }
            val events = AgentLoop(model, ToolExecutor(device, FakeUserGate()), steering)
                .run(emptyList(), "Tap Search", true).toList()

            assertEquals(AgentEvent.Finished("Done"), events.last())
            assertEquals(1, events.count { it is AgentEvent.Finished })
            assertEquals(listOf(AgentEvent.Log(firstAnswer)), events.filterIsInstance<AgentEvent.Log>())
            // The run went on with the instruction given once and the first turn kept whole: its call and that
            // call's result, the answer, and the note's call and result when there was one.
            val order = "User instruction: $instruction"
            assertTrue(model.inputs.take(2).none { request -> request.any { it is InputItem.UserText && it.text.contains(instruction) } })
            for (request in model.inputs.drop(2)) {
                assertEquals(1, request.count { it is InputItem.UserText && it.text.contains(instruction) })
                val tapAt = request.indexOf(firstTap)
                assertEquals("tap-1", (request[tapAt + 1] as InputItem.FunctionOutput).callId)
                val answerAt = request.indexOf(InputItem.AssistantText(firstAnswer))
                assertTrue(tapAt in 0 until answerAt)
                val afterAnswer = listOfNotNull(firstNote, firstNote?.let { InputItem.FunctionOutput(it.callId, "OK") })
                assertEquals(afterAnswer + InputItem.UserText(order), request.subList(answerAt + 1, answerAt + 2 + afterAnswer.size))
            }
            assertEquals(InputItem.UserText(order), model.inputs[2].last())
            // The first tap's reference was for the turn right after it. The second tap gets one of its own.
            assertNull(refs[2])
            val reminder = model.inputs[3].filterIsInstance<InputItem.DeveloperText>().singleOrNull()?.text
            val secondRef = reminder?.takeIf { "after your tap call" in it }?.substringAfterLast("Previous action observation ref: ", "")
            val rows = events.filterIsInstance<AgentEvent.Acting>()
            return SteeredRun(
                requests = model.inputs.size,
                taps = device.calls.count { it.startsWith("tap(") },
                freshRefForSecondTap = !secondRef.isNullOrEmpty() && secondRef != refs[1],
                secondTapNoteRead = AgentEvent.StepObserved(rows.last().stepId!!, secondNote) in events,
            )
        }
        val asked = SteeredRun(requests = 4, taps = 2, freshRefForSecondTap = true, secondTapNoteRead = true)
        assertEquals("without a note beside the first answer", asked, run(withNote = false))
        assertEquals("with a note beside the first answer", asked, run(withNote = true))
    }

    @Test fun aNoteSentInAResponseOfItsOwnCostsOneRequestAndTheRunStopsAsking() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        val model = Script { n, ref -> when (n) {
            1 -> turn(call("tap"))
            2 -> turn(note(requireNotNull(ref)))
            3 -> {
                assertNull(ref)
                turn(call("tap"))
            }
            4 -> {
                // The second tap is as uncertain as the first, but the run no longer asks about it.
                assertNull(ref)
                turn(note("made-up", "Sent alone again."))
            }
            5 -> turn(call("finish"))
            else -> error("Unexpected follow-up call")
        } }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        assertEquals(5, model.inputs.size)
        val taps = events.filterIsInstance<AgentEvent.Acting>()
        assertEquals(2, taps.size)
        assertEquals(AgentEvent.StepObserved(taps.first().stepId!!, "A list of results appeared."),
            events.filterIsInstance<AgentEvent.StepObserved>().single())
        assertNotNull(events.filterIsInstance<AgentEvent.StepDetail>().last().uncertain)
        assertTrue(model.inputs.drop(2).none { request -> request.any { it is InputItem.DeveloperText } })
        // A note nobody asked for is answered the same way and changes nothing.
        for (request in listOf(model.inputs[2], model.inputs[4])) {
            assertEquals("OK", request.filterIsInstance<InputItem.FunctionOutput>().last().output)
        }
    }

    @Test fun aNoteAfterTheNextActionInTheSameResponseIsStillRead() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        val model = Script { n, ref -> when (n) {
            1 -> turn(call("tap"))
            2 -> turn(call("tap"), note(requireNotNull(ref)))
            3 -> turn(call("finish"))
            else -> error("Unexpected follow-up call")
        } }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        assertEquals(3, model.inputs.size)
        val taps = events.filterIsInstance<AgentEvent.Acting>()
        assertEquals(2, taps.size)
        // The sentence is about the first tap: the model wrote it before the second one ran.
        val seen = events.filterIsInstance<AgentEvent.StepObserved>().single()
        assertEquals(AgentEvent.StepObserved(taps.first().stepId!!, "A list of results appeared."), seen)
        assertTrue(events.indexOf(seen) < events.indexOf(taps.last()))
        assertEquals(2, device.calls.count { it.startsWith("tap(") })
    }

    @Test fun aNoteAfterFinishInTheSameResponseIsNotRead() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        val model = Script { n, ref -> when (n) {
            1 -> turn(call("tap"))
            2 -> turn(call("finish"), note(requireNotNull(ref)))
            else -> error("Unexpected follow-up call")
        } }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        assertEquals(2, model.inputs.size)
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertNotNull(events.filterIsInstance<AgentEvent.StepDetail>().last().uncertain)
    }

    @Test fun aDeclinedTapCannotGainAConflictingObservation() = runTest {
        val device = FakeDeviceController(listOf(screen("Delete all files")))
        val model = Script { n, ref ->
            assertNull(ref)
            if (n == 1) turn(call("tap")) else turn(note("invented", "The files were deleted."), call("finish"))
        }
        val executor = ToolExecutor(device, FakeUserGate().apply { confirmResult = false })
        val events = AgentLoop(model, executor, SteeringQueue()).run(emptyList(), "Inspect files", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        assertEquals(ActionFact.Declined.detail(), events.filterIsInstance<AgentEvent.StepDetail>().single().direct)
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertFalse(device.calls.any { it.startsWith("tap(") })
    }

    @Test fun rereadingAnUnclearScreenKeepsTheFirstOutcomeAndIdentifiesTheActualSecondTap() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        val model = Script { n, _ -> when (n) {
            1, 3 -> turn(call("tap"))
            2 -> turn(call("get_screen"))
            else -> turn(call("finish"))
        } }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        val taps = events.filterIsInstance<AgentEvent.Acting>().filter { it.description.contains("Search") }
        val details = events.filterIsInstance<AgentEvent.StepDetail>()
        assertEquals(2, taps.size)
        val first = details.last { it.stepId == taps.first().stepId }
        assertNotNull(first.uncertain)
        assertEquals(ActionFact.Dispatched("tap", false).detail(), first.direct)
        val repeated = details.filter { it.stepId == taps.last().stepId }
        assertTrue(repeated.isNotEmpty() && repeated.all { it.direct.contains("다시") })
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertEquals(2, device.calls.count { it.startsWith("tap(") })
    }

    @Test fun stopAfterDispatchKeepsTheFactWithoutCallingTheModelAgain() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        val model = Script { n, _ -> check(n == 1); turn(call("tap")) }
        val detail = loop(model, device).run(emptyList(), "Search", true).first { it is AgentEvent.StepDetail } as AgentEvent.StepDetail
        assertEquals(ActionFact.Dispatched("tap", false).detail(), detail.direct)
        assertNotNull(detail.uncertain)
        assertEquals(1, device.calls.count { it.startsWith("tap(") })
        assertEquals(1, model.inputs.size)
    }

    @Test fun aReplayedRouteGetsOneRowWithTheReplaysOutcome() = runTest {
        val routes = com.phoneuse.memory.InMemoryAppRouteStore()
        val id = routes.addRoute("Open A then B", """[{"tool":"tap","args":{"target":"A"}},{"tool":"tap","args":{"target":"B"}}]""", 0, "tap A → tap B")
        fun button(label: String, top: Int) = UiNode(
            0, listOf(top), "android.widget.Button", label, null, null, null, Bounds(0, top, 200, top + 100), clickable = true,
        )
        // Every read shows a new screen, so each replayed tap is seen to change something.
        val pages = (1..40).map { n -> ScreenSnapshot("test.app", 1080, 2400, listOf(button("A", 100), button("B", 300), button("Page $n", 500))) }
        val device = FakeDeviceController(pages)
        val model = Script { n, _ ->
            if (n == 1) turn(InputItem.FunctionCall("route", RouteReplay.TOOL, buildJsonObject { put("id", id) }.toString())) else turn(call("finish"))
        }
        val events = AgentLoop(model, ToolExecutor(device, FakeUserGate()), SteeringQueue(), routes = routes)
            .run(emptyList(), "Open A then B", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        val row = events.filterIsInstance<AgentEvent.Acting>().single()
        assertEquals(if (Lang.korean) "저장된 경로" else "Saved route", row.description)
        val detail = events.filterIsInstance<AgentEvent.StepDetail>().last { it.stepId == row.stepId }
        assertEquals(ActionFact.Batch(2, 2, null, readable = true).detail(), detail.direct)
    }

    @Test fun losingTheServiceAfterTheFirstRouteActionKeepsItsCountOnTheRouteRow() = runTest {
        val routes = com.phoneuse.memory.InMemoryAppRouteStore()
        val actions = """[{"tool":"tap","args":{"target":"A"}},{"tool":"tap","args":{"target":"B"}}]"""
        val id = routes.addRoute("Open A then B", actions, 0, "tap A → tap B")
        val device = FakeDeviceController(listOf(screen("A")))
        device.snapshotHook = { snapshot ->
            if (device.calls.any { it.startsWith("tap(") }) throw ServiceUnavailableException()
            snapshot
        }
        val model = Script { _, _ ->
            turn(InputItem.FunctionCall("route", RouteReplay.TOOL, buildJsonObject { put("id", id) }.toString()))
        }
        val events = AgentLoop(model, ToolExecutor(device, FakeUserGate()), SteeringQueue(), routes = routes)
            .run(emptyList(), "Open A then B", true).toList()

        assertTrue(events.toString(), events.last() is AgentEvent.Failed)
        assertEquals(1, model.inputs.size)
        assertEquals(1, device.calls.count { it.startsWith("tap(") })
        val row = events.filterIsInstance<AgentEvent.Acting>().single()
        val detail = events.filterIsInstance<AgentEvent.StepDetail>().last()
        val partial = ActionFact.Batch(1, 2, null, readable = false)
        assertEquals(row.stepId, detail.stepId)
        assertEquals(partial.detail(), detail.direct)
        assertEquals(partial.uncertain, detail.uncertain)
    }

    @Test fun theLoopGuardKnowsALinkByItsUriNotByItsRowLabel() = runTest {
        val uri = "https://example.org/stuck"
        val device = FakeDeviceController(listOf(screen("Home")))
        val model = Script { n, _ ->
            if (n > 4) turn(call("finish"))
            else turn(InputItem.FunctionCall("open$n", "open_uri", buildJsonObject {
                put("uri", uri)
                put("label", "Attempt $n")
            }.toString()))
        }
        val events = loop(model, device).run(emptyList(), "Open the link", false).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        // The first open starts from no screen. Two rounds from the same screen follow, and the fourth is refused.
        assertEquals(3, device.calls.count { it.startsWith("openUri(") })
        val last = model.inputs.last().filterIsInstance<InputItem.FunctionOutput>().single { it.callId == "open4" }
        assertTrue(last.output, last.output.startsWith("NOT RUN: loop."))
    }

    @Test fun aCallTheLoopGuardRefusesGetsNoRowAndNoObservationRequest() = runTest {
        val device = FakeDeviceController(listOf(screen("Home")))
        val model = Script { n, _ -> if (n <= 3) turn(call("tap")) else turn(call("finish")) }
        val events = loop(model, device).run(emptyList(), "Tap it", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        val refused = model.inputs.last().filterIsInstance<InputItem.FunctionOutput>().last { it.callId == "tap" }
        assertTrue(refused.output, refused.output.startsWith("NOT RUN: loop."))
        val rows = events.filterIsInstance<AgentEvent.Acting>()
        assertEquals(2, rows.size)
        for (row in rows) assertTrue(events.filterIsInstance<AgentEvent.StepDetail>().any { it.stepId == row.stepId })
        // The refused call ran nothing, so the request after it asks for no note.
        assertFalse(model.inputs.last().last() is InputItem.DeveloperText)
    }
}
