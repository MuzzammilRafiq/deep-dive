package com.phoneuse.live

import com.phoneuse.risk.RiskCategory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveDelegateBridgeTest {
    private class FakeRunner : DelegateRunnerPort {
        override var running = false
        override var steps = emptyList<String>()
        override var approval: DelegateApproval? = null
        var conversation: Long? = null
        var accepts = true
        var steerable = true
        var end = DelegateResult(null)
        var stops = 0
        var left = 0
        val sent = mutableListOf<Pair<Long?, String>>()
        val contexts = mutableListOf<String?>()
        val steered = mutableListOf<String>()
        val answers = mutableListOf<Triple<String, Boolean, String?>>()

        override fun send(conversationId: Long?, task: String, context: String?): Boolean {
            if (!accepts) return false
            sent += conversationId to task
            contexts += context
            running = true
            return true
        }

        override fun steer(text: String): Boolean {
            if (!running || !steerable) return false
            steered += text
            return true
        }

        override fun stop() {
            stops++
            end = DelegateResult("Stopped", stopped = true, conversationId = conversation)
            running = false
        }

        override fun leave() {
            left++
        }

        override fun answer(approval: DelegateApproval, approved: Boolean, text: String?): Boolean {
            if (this.approval?.key != approval.key) return false
            answers += Triple(approval.key, approved, text)
            this.approval = null
            return true
        }

        override suspend fun result() = end

        fun finish(reply: String?, failed: Boolean = false, stopped: Boolean = false) {
            end = DelegateResult(reply, failed, stopped, conversation)
            steps = emptyList()
            running = false
        }
    }

    private class Rig(asyncTools: Boolean, conversationId: Long? = 7) {
        val runner = FakeRunner()
        val responses = mutableListOf<LiveToolResponse>()
        val told = mutableListOf<String>()
        var now = 1_000_000L
        var heardAt = 0L
        var idle = true
        var activity: String? = null
        var question: String? = null
        var context: String? = null
        var conversation: Long? = null
        val lines = mutableListOf<String>()
        val bridge = LiveDelegateBridge(
            runner, conversationId, asyncTools,
            respond = { responses += it }, tell = { told += it }, isIdle = { idle }, lastHeardAt = { heardAt },
            onActivity = { activity = it }, onApprovalChanged = { question = it }, now = { now },
            backendName = { "ChatGPT" }, recentContext = { context }, onConversation = { conversation = it }, onResult = { lines += it },
        )

        fun call(name: String, id: String = "c-$name", args: JsonObject = JsonObject(emptyMap())): LiveToolResponse? {
            val before = responses.size
            bridge.handle(LiveToolCall(id, name, args))
            return responses.getOrNull(before)
        }

        fun run(task: String = "Text Anna", id: String = "run") = call("run_phone_task", id, buildJsonObject { put("task", task) })!!
        fun steer(text: String) = call("steer_phone_task", args = buildJsonObject { put("instruction", text) })!!
        fun approve(approved: Boolean) = call("answer_task_approval", args = buildJsonObject { put("approved", approved) })!!

        suspend fun tickAfter(ms: Long) {
            now += ms
            bridge.tick()
        }
    }

    private fun LiveToolResponse.text(key: String) = response[key]?.jsonPrimitive?.content

    private val sendCard = DelegateApproval("chat-1", "Send: Hello to Anna")

    @Test
    fun asyncRunStaysOpenUntilItsResult() = runTest {
        val rig = Rig(asyncTools = true)
        val started = rig.run()
        assertEquals(listOf(7L to "Text Anna"), rig.runner.sent)
        assertEquals(true, started.willContinue)
        assertEquals(LiveToolScheduling.WHEN_IDLE, started.scheduling)
        assertEquals("ChatGPT · Starting…", rig.activity)

        // Activity stays static while waiting for the first step (no 1 Hz timer recomposition/notification churn).
        var activityChanges = 0
        val rig2 = Rig(asyncTools = true)
        rig2.run()
        val initialActivity = rig2.activity
        repeat(5) {
            rig2.tickAfter(1_000)
            if (rig2.activity != initialActivity) activityChanges++
        }
        assertEquals("ChatGPT · Starting…", initialActivity)
        assertEquals(0, activityChanges)

        rig.responses.clear()
        rig.runner.steps = listOf("Open Messages", "Tap Anna")
        rig.tickAfter(1_000)
        assertTrue("steps stay here", rig.responses.isEmpty() && rig.told.isEmpty())
        assertEquals("ChatGPT · Tap Anna", rig.activity)

        rig.responses.clear()
        rig.runner.finish("**Sent** to Anna.")
        rig.tickAfter(250)
        val result = rig.responses.single()
        assertEquals("Sent to Anna.", result.text("result"))
        assertEquals("run", result.id)
        assertEquals(false, result.willContinue)
        assertEquals(LiveToolScheduling.WHEN_IDLE, result.scheduling)
        assertNull(rig.activity)
        assertEquals(listOf("ChatGPT: Sent to Anna."), rig.lines)
        assertTrue(rig.told.isEmpty())
    }

    @Test
    fun thinkingModelGetsTextNotes() = runTest {
        val rig = Rig(asyncTools = false)
        val started = rig.run()
        assertNull(started.willContinue)
        assertNull(started.scheduling)

        rig.runner.steps = listOf("Open Messages")
        rig.tickAfter(1_000)
        assertTrue("steps are not told one by one", rig.told.isEmpty())
        rig.tickAfter(15_000)
        assertTrue("no progress chatter", rig.told.isEmpty())

        rig.runner.approval = sendCard
        rig.tickAfter(4_000)
        assertTrue(rig.told.last().startsWith("[agent needs approval]"))
        rig.heardAt = rig.now + 500
        rig.now += 1_000
        assertEquals("Approved; the agent carries on.", rig.approve(true).text("status"))

        rig.runner.finish("Sent.")
        rig.tickAfter(4_000)
        assertTrue(rig.told.last().startsWith("[agent finished] Its answer:\nSent."))
        assertEquals("only the two calls were answered", 2, rig.responses.size)
    }

    @Test
    fun aLongTaskIsNotNarrated() = runTest {
        for (async in listOf(true, false)) {
            val rig = Rig(async)
            rig.run()
            rig.responses.clear()
            rig.runner.steps = listOf("Open Messages")
            repeat(10) { rig.tickAfter(16_000) }
            assertTrue(rig.told.isEmpty())
            assertTrue(rig.responses.isEmpty())
            assertEquals("160", rig.call("check_phone_task")!!.text("secondsSoFar"))
        }
    }

    @Test
    fun theModelCannotApproveForTheUser() = runTest {
        for (async in listOf(true, false)) {
            val rig = Rig(async)
            rig.run()
            rig.heardAt = rig.now // "Text Anna", before anything was asked
            rig.runner.approval = sendCard
            rig.idle = false
            rig.tickAfter(4_000)
            assertEquals("Send: Hello to Anna", rig.question)
            assertTrue("not asked yet", rig.approve(true).text("error")!!.contains("hasn't answered"))

            rig.idle = true
            rig.tickAfter(4_000)
            assertTrue("asked, not answered", rig.approve(true).text("error")!!.contains("hasn't answered"))
            assertTrue(rig.runner.answers.isEmpty())

            rig.now += 2_000
            rig.heardAt = rig.now
            assertEquals("Refused; the agent won't do it.", rig.approve(false).text("status"))
            assertEquals(listOf(Triple("chat-1", false, null)), rig.runner.answers)
            assertNull(rig.question)
            rig.tickAfter(200)
            assertEquals("Nothing is waiting for approval.", rig.approve(true).text("error"))
        }
    }

    @Test
    fun aTapOnScreenNeedsNoVoice() = runTest {
        for (async in listOf(true, false)) {
            val rig = Rig(async)
            assertFalse(rig.bridge.answerApprovalFromUi(true))
            rig.run()
            rig.runner.approval = sendCard
            rig.tickAfter(200)
            rig.responses.clear()
            assertTrue(rig.bridge.answerApprovalFromUi(true))
            assertEquals(listOf(Triple("chat-1", true, null)), rig.runner.answers)
            assertNull(rig.question)
            rig.tickAfter(4_000)
            assertTrue("the question is no longer asked", rig.responses.isEmpty() && rig.told.isEmpty())
        }
    }

    @Test
    fun aCardAnsweredElsewhereIsForgottenAndANewOneAskedAgain() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.runner.approval = sendCard
        rig.tickAfter(4_000)
        rig.heardAt = rig.now + 1
        rig.runner.approval = DelegateApproval("chat-2", "Payment: 10")
        rig.tickAfter(200)
        assertEquals("Payment: 10", rig.question)
        assertTrue("the old answer does not count for it", rig.approve(true).text("error")!!.contains("hasn't answered"))
        rig.runner.approval = null
        rig.tickAfter(200)
        assertNull(rig.question)
    }

    @Test
    fun aQuestionGetsTheUsersWords() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.runner.approval = DelegateApproval("chat-1", "Which Anna?", DelegateApproval.Kind.QUESTION)
        rig.tickAfter(4_000)
        rig.heardAt = rig.now + 1
        rig.call("answer_task_approval", args = buildJsonObject { put("approved", true); put("answer", "Anna Kim") })
        assertEquals(listOf(Triple("chat-1", true, "Anna Kim")), rig.runner.answers)
    }

    @Test
    fun stoppingClosesTheCallQuietly() = runTest {
        for (async in listOf(true, false)) {
            val rig = Rig(async)
            rig.run()
            assertEquals("Stopped.", rig.call("stop_phone_task")!!.text("status"))
            assertEquals(1, rig.runner.stops)
            rig.responses.clear()
            rig.tickAfter(5_000)
            rig.tickAfter(5_000)
            assertTrue(rig.told.isEmpty())
            if (async) {
                assertEquals(LiveToolScheduling.SILENT, rig.responses.single().scheduling)
                assertEquals(false, rig.responses.single().willContinue)
            } else {
                assertTrue(rig.responses.isEmpty())
            }
            assertTrue(rig.call("stop_phone_task")!!.text("error")!!.contains("isn't working"))
        }
    }

    @Test
    fun checkSaysWhatWasDone() = runTest {
        val rig = Rig(asyncTools = true)
        assertEquals("The phone agent isn't working on anything.", rig.call("check_phone_task")!!.text("status"))
        rig.run()
        rig.runner.steps = listOf("Open Messages")
        rig.tickAfter(12_000)
        val status = rig.call("check_phone_task")!!
        assertEquals("working", status.text("status"))
        assertEquals("Text Anna", status.text("task"))
        assertEquals("12", status.text("secondsSoFar"))
        assertEquals("Open Messages", status.response.getValue("steps").jsonArray.single().jsonPrimitive.content)
    }

    @Test
    fun refusalsCloseTheCall() = runTest {
        val rig = Rig(asyncTools = true)
        assertEquals(false, rig.run(task = "  ").willContinue)
        rig.runner.accepts = false
        assertTrue(rig.run().text("error")!!.contains("busy"))
        rig.runner.accepts = true
        rig.run(id = "first")
        assertTrue(rig.call("launch_rocket")!!.text("error")!!.contains("no function"))
    }

    @Test
    fun aSecondTaskSteersTheRunningOne() = runTest {
        for (async in listOf(true, false)) {
            val rig = Rig(async)
            rig.run(id = "first")
            val second = rig.run("The second Anna", id = "second")
            assertEquals("Sent your update to the running phone agent.", second.text("status"))
            assertEquals(if (async) false else null, second.willContinue)
            assertEquals("Sent your update to the running phone agent.", rig.steer("Add a smiley").text("status"))
            assertEquals(listOf("The second Anna", "Add a smiley"), rig.runner.steered)
            assertEquals(1, rig.runner.sent.size)
            assertEquals("the first call is still the open one", 0, rig.runner.stops)
        }
        assertTrue(Rig(true).steer("Faster").text("error")!!.contains("run_phone_task"))
    }

    /** From a real call: the user said "again" once, and every answer made Gemini hand it over once more. */
    @Test
    fun whatTheUserSaidOnceIsHandedOverOnce() = runTest {
        for (async in listOf(true, false)) {
            val rig = Rig(async)
            rig.heardAt = rig.now
            rig.now += 250
            rig.run("Scroll down again on the current screen in X app")
            repeat(6) {
                rig.now += 400
                val repeated = rig.run("Scroll down again on the current screen in X app", id = "r$it")
                assertTrue(repeated.text("status")!!.contains("nothing was sent again"))
                assertEquals("or its answer sets off the next one", if (async) LiveToolScheduling.SILENT else null, repeated.scheduling)
                assertEquals(if (async) false else null, repeated.willContinue)
                assertTrue(rig.steer("Scroll down again.").text("status")!!.contains("nothing was sent again"))
            }
            assertEquals(1, rig.runner.sent.size)
            assertTrue(rig.runner.steered.isEmpty())

            rig.now += 1_000
            rig.heardAt = rig.now
            rig.now += 10
            rig.steer("Scroll down again")
            assertEquals("said once more, so done once more", listOf("Scroll down again"), rig.runner.steered)
            rig.steer("Scroll down again")
            rig.steer("Scroll down again, then like the second post")
            assertEquals("new words count without waiting", listOf("Scroll down again", "Scroll down again, then like the second post"), rig.runner.steered)

            rig.runner.finish("Scrolled.")
            rig.tickAfter(1_000)
            rig.run("Scroll down again")
            assertEquals("a new task starts over", 2, rig.runner.sent.size)
        }
    }

    @Test
    fun theSameTaskCanStartAgainAfterAStop() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run("Open Maps", id = "first")
        rig.call("stop_phone_task")
        rig.run("Open Maps", id = "second")
        rig.tickAfter(200)
        assertEquals(listOf("Open Maps", "Open Maps"), rig.runner.sent.map { it.second })
    }

    @Test
    fun anUpdateWaitsForAStartingRun() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.runner.steerable = false
        rig.steer("One")
        rig.runner.steerable = true
        rig.steer("Two")
        assertTrue("in order", rig.runner.steered.isEmpty())
        rig.tickAfter(200)
        assertEquals(listOf("One", "Two"), rig.runner.steered)
        rig.runner.finish("Done.")
        rig.tickAfter(1_000)
        assertEquals("nothing is left over", 1, rig.runner.sent.size)
    }

    @Test
    fun anUpdateThatCameTooLateIsTheNextTask() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.runner.steerable = false
        rig.steer("Also text Ben")
        rig.runner.finish("Sent.")
        rig.tickAfter(1_000)
        assertEquals(listOf("Text Anna", "Also text Ben"), rig.runner.sent.map { it.second })
        assertEquals("Sent.", rig.responses.last().text("result"))
        val answered = rig.responses.size
        rig.runner.finish("Sent to Ben.")
        rig.tickAfter(1_000)
        assertEquals("its own call was closed", answered, rig.responses.size)
        assertTrue(rig.told.single().contains("Sent to Ben."))
    }

    @Test
    fun aNewTaskRightAfterStopStarts() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.steer("Never mind Anna")
        rig.call("stop_phone_task")
        rig.run("Open Maps", id = "second")
        rig.tickAfter(200)
        assertEquals(listOf("Text Anna", "Open Maps"), rig.runner.sent.map { it.second })
    }

    @Test
    fun stoppedOnThePhoneDropsWaitingUpdates() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.runner.steerable = false
        rig.steer("Also Ben")
        rig.runner.finish("Stopped", stopped = true)
        rig.tickAfter(1_000)
        assertEquals(1, rig.runner.sent.size)
        assertEquals("Stopped", rig.responses.last().text("error"))
    }

    @Test
    fun steeringAnswersTheQuestionTheUserHeard() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.runner.approval = DelegateApproval("chat-1", "Which Anna?", DelegateApproval.Kind.QUESTION)
        rig.tickAfter(1_000)
        rig.heardAt = rig.now + 1
        rig.steer("Anna Kim")
        assertEquals(listOf(Triple("chat-1", true, "Anna Kim")), rig.runner.answers)
        assertTrue(rig.runner.steered.isEmpty())
    }

    @Test
    fun aFailureSaysWhy() = runTest {
        for (async in listOf(true, false)) {
            val rig = Rig(async)
            rig.run()
            rig.runner.finish("Sign in first", failed = true)
            rig.tickAfter(300)
            if (async) {
                assertEquals("Sign in first", rig.responses.last().text("error"))
                assertEquals(false, rig.responses.last().willContinue)
            } else {
                assertTrue(rig.told.single().startsWith("[agent failed] Sign in first"))
            }
            assertEquals(listOf("ChatGPT: Sign in first"), rig.lines)
        }
    }

    @Test
    fun approvalsGoAsTextAndTheCallStaysOpen() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.responses.clear()
        rig.runner.approval = sendCard
        rig.tickAfter(1_000)
        assertTrue(rig.told.single().startsWith("[agent needs approval]"))
        assertTrue(rig.responses.isEmpty())
        assertEquals("ChatGPT needs your approval", rig.activity)
    }

    @Test
    fun aCancelledCallGetsItsResultAsText() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.bridge.onCallsCancelled(listOf("run"))
        rig.responses.clear()
        rig.runner.finish("Sent.")
        rig.tickAfter(1_000)
        assertTrue(rig.responses.isEmpty())
        assertTrue(rig.told.single().startsWith("[agent finished]"))
    }

    @Test
    fun aLostCallLeavesTheTaskRunning() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.bridge.dispose()
        assertEquals(1, rig.runner.left)
        assertEquals(0, rig.runner.stops)
        assertNull(rig.activity)
    }

    @Test
    fun theTaskTakesTheRecentTurnsAlong() = runTest {
        val rig = Rig(asyncTools = true)
        rig.context = "User: the link"
        rig.run()
        assertEquals(listOf<String?>("User: the link"), rig.runner.contexts)

        fun line(role: LiveTranscriptLine.Role, text: String) = LiveTranscriptLine("x", role, text, 0)
        assertNull(liveContext(listOf(line(LiveTranscriptLine.Role.TOOL, "Handing over"), line(LiveTranscriptLine.Role.USER, " "))))
        val note = liveContext(
            (1..5).map { line(LiveTranscriptLine.Role.USER, "turn $it") } + line(LiveTranscriptLine.Role.ASSISTANT, "a".repeat(500)),
        )!!
        assertTrue(note.startsWith("[Recent Live context]"))
        assertFalse("turn 2" in note)
        assertTrue("User: turn 3\nUser: turn 4\nUser: turn 5\nVoice assistant: aaa" in note)
        assertTrue(note.length < 600)
    }

    @Test
    fun theNextTaskStaysInTheConversationTheFirstOneMade() = runTest {
        val rig = Rig(asyncTools = true, conversationId = null)
        rig.run()
        rig.runner.conversation = 42
        rig.runner.finish("Done.")
        rig.tickAfter(1_000)
        assertEquals(42L, rig.conversation)
        rig.run("And Ben")
        assertEquals(listOf(null to "Text Anna", 42L to "And Ben"), rig.runner.sent)
    }

    @Test
    fun aFreshSessionHearsTheResultAsText() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.bridge.onSessionReplaced()
        rig.responses.clear()
        rig.runner.finish("Sent.")
        rig.tickAfter(5_000)
        assertTrue(rig.responses.isEmpty())
        assertTrue(rig.told.single().startsWith("[agent finished]"))
    }

    // ---- Direct mode's gate -----------------------------------------------------------------------

    @Test
    fun aSpokenYesCountsOnlyOnceAsked() = runTest {
        var question: String? = null
        var unclear = 0
        val gate = LiveVoiceUserGate(backgroundScope, { question = it }, onUnclear = { unclear++ })
        val confirmed = async { gate.confirm(RiskCategory.SEND, "Hello") }
        runCurrent()
        assertTrue(question!!.endsWith("Hello"))
        gate.hear("yes")
        advanceTimeBy(5_000)
        assertFalse("said before the question", confirmed.isCompleted)

        gate.assistantSpoke()
        gate.hear("what does it say?")
        advanceTimeBy(5_000)
        assertFalse(confirmed.isCompleted)
        assertEquals(1, unclear)

        gate.hear("yes")
        advanceTimeBy(500)
        gate.hear(", go ahead")
        advanceTimeBy(5_000)
        assertTrue(confirmed.await())
        assertNull(question)
    }

    @Test
    fun autoApproveConfirmsWithoutAsking() = runTest {
        val questions = mutableListOf<String?>()
        val gate = LiveVoiceUserGate(backgroundScope, { questions += it }, autoApproveConfirm = true)
        for (category in RiskCategory.entries) assertTrue(gate.confirm(category, "Hello"))
        assertTrue(questions.isEmpty())
        val asked = async { gate.ask("Which Anna?", emptyList()) }
        runCurrent()
        assertEquals("Which Anna?", gate.question)
        gate.hear("Anna Kim", typed = true)
        assertEquals("Anna Kim", asked.await())
    }

    @Test
    fun aTapAnswersTheGateAndSecondThoughtsRefuse() = runTest {
        val gate = LiveVoiceUserGate(backgroundScope, {})
        val tapped = async { gate.confirm(RiskCategory.SEND, "Hello") }
        runCurrent()
        assertTrue(gate.answerApproval(true))
        assertTrue(tapped.await())
        assertFalse(gate.answerApproval(true))

        val spoken = async { gate.confirm(RiskCategory.SEND, "Hello") }
        runCurrent()
        gate.assistantSpoke()
        gate.hear("yes")
        gate.hear(" but change the time")
        assertFalse(spoken.await())
    }

    @Test fun anOptionTappedOnTheScreenIsPassedOnInItsOwnWords() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run()
        rig.runner.approval = DelegateApproval("chat-1", "Which Anna? (Anna A / Anna B)", DelegateApproval.Kind.QUESTION, listOf("Anna A", "Anna B"))
        rig.tickAfter(1_000)
        assertEquals(listOf("Anna A", "Anna B"), rig.bridge.approval?.options)
        assertTrue(rig.bridge.answerApprovalFromUi(approved = true, text = "Anna B"))
        assertEquals(listOf<Triple<String, Boolean, String?>>(Triple("chat-1", true, "Anna B")), rig.runner.answers)
    }

    @Test fun stopOnTheScreenStopsOnlyARunningTask() = runTest {
        val rig = Rig(asyncTools = true)
        assertFalse(rig.bridge.stopFromUi())
        rig.run()
        assertTrue(rig.bridge.stopFromUi())
        assertEquals(1, rig.runner.stops)
    }
}
