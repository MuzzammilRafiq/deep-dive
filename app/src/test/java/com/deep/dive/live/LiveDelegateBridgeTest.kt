package com.deep.dive.live

import com.deep.dive.risk.RiskCategory
import kotlinx.coroutines.CompletableDeferred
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
        val questions = mutableListOf<Pair<String, CompletableDeferred<String?>>>()
        override fun ask(question: String) = CompletableDeferred<String?>().also { questions += question to it }
        var stops = 0
        var left = 0
        val sent = mutableListOf<Pair<Long?, String>>()
        val contexts = mutableListOf<String?>()
        val counts = mutableListOf<Int?>()
        val steered = mutableListOf<String>()
        val answers = mutableListOf<Triple<String, Boolean, String?>>()

        override fun send(conversationId: Long?, task: String, context: String?, resultCount: Int?): Boolean {
            if (!accepts) return false
            sent += conversationId to task
            contexts += context
            counts += resultCount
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

        var rest = emptyList<LeftTask>()
        override fun leave(rest: List<LeftTask>) {
            left++
            this.rest = rest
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
        fun ask(question: String) = call("check_phone_task", args = buildJsonObject { put("question", question) })!!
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

    @Test fun questionReturnsWhileRunContinuesAndDoesNotCloseOrSteerIt() = runTest {
        for (async in listOf(true, false)) {
            val rig = Rig(async)
            rig.run("Compare the options")
            rig.call("check_phone_task")
            assertTrue(rig.runner.questions.isEmpty())
            val query = "Which one costs less?"
            assertTrue(rig.ask(query).text("questionStatus")!!.contains("Asked"))
            rig.ask(query)
            val (sent, answer) = rig.runner.questions.single()
            assertEquals(query, sent)
            assertTrue(rig.runner.steered.isEmpty())
            rig.idle = false
            rig.tickAfter(500)
            rig.steer("Only the smaller sizes")
            assertEquals(listOf("Only the smaller sizes"), rig.runner.steered)
            answer.complete("The second costs **less**.")
            rig.tickAfter(500)
            assertTrue(rig.told.isEmpty())
            rig.idle = true
            rig.tickAfter(500)
            assertTrue(rig.told.single().contains("[agent answer]"))
            assertTrue(rig.told.single().contains("The second costs less."))
            assertTrue(rig.runner.running)
            assertEquals(1, rig.runner.sent.size)
            assertEquals(1, rig.responses.count { it.name == "run_phone_task" })
            rig.runner.finish("Compared")
            rig.tickAfter(500)
            if (async) assertEquals("Compared", rig.responses.last().text("result"))
            else assertTrue(rig.told.last().contains("[agent finished]"))
        }
    }

    @Test fun aQuestionCannotApproveOrLeakToAnotherTask() = runTest {
        val rig = Rig(true)
        rig.run()
        rig.runner.approval = sendCard
        rig.tickAfter(500)
        rig.heardAt = ++rig.now
        rig.ask("What will be sent?")
        assertTrue(rig.approve(true).text("error")!!.contains("hasn't answered"))
        rig.tickAfter(500)
        assertTrue(rig.runner.answers.isEmpty())
        assertEquals(sendCard, rig.bridge.approval)
        val answer = rig.runner.questions.single().second
        rig.bridge.stopFromUi()
        assertTrue(answer.isCancelled)
        rig.tickAfter(500)
        assertTrue(rig.told.none { "[agent answer]" in it })
        assertEquals(1, rig.runner.sent.size)
    }

    @Test fun finishingDiscardsUnsentProgressAnswers() = runTest {
        val rig = Rig(true)
        rig.run()
        rig.ask("Are you stuck?")
        rig.idle = false
        rig.runner.questions.single().second.complete("Still looking")
        rig.tickAfter(500)
        rig.runner.finish("Finished")
        rig.idle = true
        rig.tickAfter(500)
        assertTrue(rig.told.isEmpty())
        assertEquals("Finished", rig.responses.last().text("result"))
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
    fun steeringChangesTheRunningTaskAndASecondTaskDoesNot() = runTest {
        for (async in listOf(true, false)) {
            val rig = Rig(async)
            rig.run(id = "first")
            assertEquals("Sent your update to the running phone agent.", rig.steer("Add a smiley").text("status"))
            val second = rig.run("Open Maps", id = "second")
            assertEquals(if (async) true else null, second.willContinue)
            assertEquals(listOf("Add a smiley"), rig.runner.steered)
            assertEquals(1, rig.runner.sent.size)
            assertEquals("the first call is still the open one", 0, rig.runner.stops)
        }
        assertTrue(Rig(true).steer("Faster").text("error")!!.contains("run_phone_task"))
    }

    @Test fun laterUtteranceUpdatesTheRunEvenIfLiveChoosesTheStartTool() = runTest {
        for (async in listOf(false, true)) {
            val rig = Rig(async)
            rig.run("Compare flights and save the best itinerary", "original")
            rig.heardAt = ++rig.now
            val follow = rig.run("Open the destination app now", "follow")
            assertEquals(listOf("Open the destination app now"), rig.runner.steered)
            assertEquals(if (async) false else null, follow.willContinue)
            val status = rig.call("check_phone_task")!!
            assertEquals("Open the destination app now", status.text("latestInstruction"))
            assertFalse("inLine" in status.response)
            rig.run("Open the destination app now", "repeat")
            assertEquals(1, rig.runner.steered.size)
            rig.heardAt = ++rig.now
            rig.call("run_phone_task", "later", buildJsonObject {
                put("task", "Check tomorrow's weather")
                put("queue", true)
            })
            assertEquals(1, rig.runner.steered.size)
            rig.runner.finish("Saved")
            rig.tickAfter(500)
            assertEquals("Check tomorrow's weather", rig.runner.sent[1].second)
            if (async) assertEquals("original", rig.responses.last().id)
        }
    }

    @Test fun reroutedFollowUpCannotAnswerAnApproval() = runTest {
        val rig = Rig(true)
        rig.run()
        rig.runner.approval = sendCard
        rig.tickAfter(500)
        rig.heardAt = ++rig.now
        rig.run("Change the recipient", "update")
        assertTrue(rig.approve(true).text("error")!!.contains("hasn't answered"))
        assertTrue(rig.runner.answers.isEmpty())
        assertEquals(sendCard, rig.bridge.approval)
        assertEquals(listOf("Change the recipient"), rig.runner.steered)
    }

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

    @Test fun listScopeFollowsEachTaskThroughQueueAndDisconnect() = runTest {
        for (async in listOf(true, false)) {
            val rig = Rig(asyncTools = async)
            fun read(task: String, count: Int) = rig.call("run_phone_task", task, buildJsonObject {
                put("task", task)
                put("result_count", count)
            })
            read("Mostrar las próximas entradas", 28)
            read("읽지 않은 항목", 14)
            rig.run("Unrelated action", id = "ordinary")
            read("Read the next page", 42)
            assertEquals(listOf(28), rig.runner.counts)
            rig.runner.finish("Results")
            rig.tickAfter(1_000)
            assertEquals(listOf(28, 14), rig.runner.counts)
            rig.bridge.dispose()
            assertEquals(listOf(null, 42), rig.runner.rest.map { it.resultCount })
        }
    }

    @Test fun missingOrInvalidScopeAlwaysKeepsFullTools() {
        val bad = listOf(null, "0", "-3", "1.5", "true", "{}", "[]", "null", "\"3\"", "9999999999999")
        for (value in bad) {
            val rig = Rig(asyncTools = true)
            rig.call("run_phone_task", args = buildJsonObject {
                put("task", "Read the first 3 YouTube video titles")
                if (value != null) put("result_count", kotlinx.serialization.json.Json.parseToJsonElement(value))
            })
            assertNull("input $value", rig.runner.counts.single())
        }
    }

    @Test fun tasksRunOneAfterTheOtherAndEachClosesItsOwnCall() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run("Text Anna", id = "a")
        val second = rig.run("Set an alarm", id = "b")
        assertTrue(second.text("status")!!.contains("task 2"))
        assertEquals("open until it is done", true, second.willContinue)
        assertEquals("not mixed into the first", emptyList<String>(), rig.runner.steered)
        assertEquals(1, rig.runner.sent.size)
        assertEquals("[\"2: Set an alarm\"]", rig.call("check_phone_task")!!.response["inLine"].toString())

        rig.responses.clear()
        rig.runner.finish("Sent")
        rig.tickAfter(1_000)
        assertEquals(listOf("Text Anna", "Set an alarm"), rig.runner.sent.map { it.second })
        assertEquals("a", rig.responses.single().id)
        rig.runner.finish("Alarm set")
        rig.tickAfter(1_000)
        assertEquals(listOf("a", "b"), rig.responses.map { it.id })
        assertEquals(listOf(false, false), rig.responses.map { it.willContinue })
    }

    @Test fun oneTaskCanBeCancelledWhileTheOthersGoOn() = runTest {
        val rig = Rig(asyncTools = true)
        fun stop(number: Int) = rig.call("stop_phone_task", args = buildJsonObject { put("number", number) })!!
        rig.run("Text Anna", id = "a")
        rig.run("Set an alarm", id = "b")
        rig.run("Order tea", id = "c")
        assertTrue(stop(7).text("error")!!.contains("no task 7"))

        rig.responses.clear()
        stop(2)
        val closed = rig.responses.first()
        assertEquals("b", closed.id)
        assertEquals(LiveToolScheduling.SILENT, closed.scheduling)
        assertEquals(0, rig.runner.stops)

        stop(1)
        rig.tickAfter(1_000)
        assertEquals(1, rig.runner.stops)
        assertEquals(listOf("Text Anna", "Order tea"), rig.runner.sent.map { it.second })
    }

    @Test fun stopWithoutANumberEndsEverything() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run("Text Anna", id = "a")
        rig.run("Set an alarm", id = "b")
        rig.responses.clear()
        rig.call("stop_phone_task")
        assertEquals(listOf("b" to "cancelled", "c-stop_phone_task" to "Stopped."), rig.responses.map { it.id to it.text("status") })
        rig.tickAfter(1_000)
        assertEquals(1, rig.runner.sent.size)
        assertFalse(rig.bridge.busy)
    }

    @Test fun theLineHasAnEnd() = runTest {
        val rig = Rig(asyncTools = true)
        repeat(11) { rig.run("Task number $it", id = "t$it") }
        assertTrue(rig.run("One more thing", id = "x").text("error")!!.contains("already in line"))
    }

    @Test fun aTaskInLineIsNotTakenTwiceUntilTheUserSpeaksAgain() = runTest {
        val rig = Rig(asyncTools = true)
        rig.run("Text Anna", id = "a")
        rig.run("Set an alarm", id = "b")
        assertTrue(rig.run("Set an alarm", id = "c").text("status")!!.contains("already has this"))
        rig.runner.finish("Sent")
        rig.tickAfter(1_000)
        rig.runner.finish("Alarm set")
        rig.tickAfter(1_000)
        assertEquals(2, rig.runner.sent.size)
    }
}
