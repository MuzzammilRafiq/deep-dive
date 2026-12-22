package com.deep.dive.live

import com.deep.dive.app.AuthMode
import com.deep.dive.chat.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GeminiLiveControllerTest {

    private class FakeTransport : LiveTransport {
        private val _events = MutableSharedFlow<LiveServerEvent>(extraBufferCapacity = 64)
        override val events: SharedFlow<LiveServerEvent> = _events.asSharedFlow()
        override var isOpen: Boolean = false
        var lastConfig: LiveSetupConfig? = null
        val audioSent = mutableListOf<ByteArray>()
        var audioStreamEnds = 0
        val textsSent = mutableListOf<Pair<String, Boolean>>()
        val toolResponses = mutableListOf<LiveToolResponse>()
        var closedByClient = 0

        override suspend fun connect(apiKey: String, config: LiveSetupConfig) {
            lastConfig = config
        }

        override fun sendAudioPcm16(pcm16kMono: ByteArray) {
            if (isOpen) audioSent += pcm16kMono.copyOf()
        }

        override fun sendAudioStreamEnd() {
            if (isOpen) audioStreamEnds++
        }

        override fun sendImageJpeg(jpeg: ByteArray): Boolean = isOpen

        override fun sendClientText(text: String, turnComplete: Boolean): Boolean {
            if (!isOpen) return false
            textsSent += text to turnComplete
            return true
        }

        override fun sendToolResponse(response: LiveToolResponse): Boolean {
            if (!isOpen) return false
            toolResponses += response
            return true
        }

        override fun close() {
            isOpen = false
            closedByClient++
        }

        fun emitSetupComplete() {
            isOpen = true
            _events.tryEmit(LiveServerEvent.SetupComplete)
        }

        fun emit(event: LiveServerEvent) {
            if (event is LiveServerEvent.Closed) isOpen = false
            _events.tryEmit(event)
        }
    }

    private class FakeAudio : LiveAudioIO {
        var onMic: ((ByteArray, Float) -> Unit)? = null
        var micMuted = false
        var flushes = 0
        var stopped = false

        override fun start(onMicPcm16k: (pcm: ByteArray, level: Float) -> Unit) {
            onMic = onMicPcm16k
        }

        override fun playPcm24k(pcm24kMono: ByteArray) = Unit
        override fun flushPlayback() { flushes++ }
        override fun setMuted(muted: Boolean) { micMuted = muted }
        override val isSpeaking: Boolean = false
        override val speakerLevel: Float = 0f
        override val remainingPlaybackMs: Long = 0L
        override fun stop() { stopped = true }
    }

    private class FakeForegroundHost : LiveForegroundHost {
        var started = 0
        var stopped = 0
        val statuses = mutableListOf<String>()
        val lowLatencyCalls = mutableListOf<Boolean>()
        override fun start(onHangUp: () -> Unit) { started++ }
        override fun updateStatus(text: String) { statuses += text }
        override fun setLowLatency(active: Boolean) { lowLatencyCalls += active }
        override fun stop() { stopped++ }
    }

    private class FakeDirectDriver(
        val onLateResult: (DirectToolOutcome, String?) -> Unit,
        val tightBudget: () -> Boolean,
    ) : LiveDirectDriver {
        override var holdsPhone = false
        override var busy = false
        private var running: Deferred<DirectToolOutcome?>? = null
        var handBacks = 0
        var invalidated = 0
        var executor: suspend (LiveToolCall) -> DirectToolOutcome? = {
            DirectToolOutcome(buildJsonObject { put("result", "OK"); put("screen", "[1] OK") })
        }

        override fun isObservingInFlight() = false
        override fun cancelRefresh() = Unit
        override fun invalidateScreen() { invalidated++ }
        override fun watchScreen(idle: () -> Boolean, publish: (DirectToolOutcome) -> Boolean) = Unit
        override fun showIfChanged(idle: () -> Boolean, publish: (DirectToolOutcome) -> Boolean) = Unit
        override suspend fun execute(call: LiveToolCall): DirectToolOutcome? {
            busy = true
            holdsPhone = true
            val step = CoroutineScope(currentCoroutineContext()).async(SupervisorJob()) { executor(call) }.also { running = it }
            return try {
                step.await()
            } catch (_: CancellationException) {
                null // As the real one: only the step was stopped.
            } finally {
                busy = false
            }
        }
        override fun cancelCalls(ids: List<String>) = Unit
        var stops = 0
        override fun stopNow() { stops++; running?.cancel() }
        override fun releaseIfIdle() = Unit
        override fun handBack() {
            handBacks++
            holdsPhone = false
        }
        override fun close() { holdsPhone = false; busy = false }
        override fun onAssistantSpoke() = Unit
        override fun onUserHeard(text: String, typed: Boolean) = Unit
        override fun answerApproval(approved: Boolean) = false
    }

    private class FakeDelegateRunner : DelegateRunnerPort {
        override var running = false
        override var steps = emptyList<String>()
        override var approval: DelegateApproval? = null
        var end = DelegateResult(null)
        val startedTasks = mutableListOf<String>()
        var left = 0

        override fun send(conversationId: Long?, task: String, context: String?, resultCount: Int?): Boolean {
            startedTasks += task
            running = true
            return true
        }
        override fun steer(text: String) = false
        override fun stop() { running = false }
        var rest = emptyList<LeftTask>()
        override fun leave(rest: List<LeftTask>) { left++; this.rest = rest }
        override fun answer(approval: DelegateApproval, approved: Boolean, text: String?) = false
        override suspend fun result() = end

        fun finish(text: String) {
            end = DelegateResult(text, conversationId = 1L)
            running = false
        }
    }

    private class Rig(
        private val testScope: TestScope,
        initialMode: LiveTaskMode = LiveTaskMode.DIRECT,
        initialModel: String = "gemini-3.8-live",
    ) {
        val mode = MutableStateFlow(initialMode)
        val liveModel = MutableStateFlow(initialModel)
        val liveVoice = MutableStateFlow("Kore")
        val authMode = MutableStateFlow(AuthMode.CHATGPT)
        val backendModel = MutableStateFlow("gpt-6.2-sol")
        val transports = mutableListOf<FakeTransport>()
        val audio = FakeAudio()
        val host = FakeForegroundHost()
        val delegateRunner = FakeDelegateRunner()
        val announced = mutableListOf<Pair<String, String>>()
        var directDriver: FakeDirectDriver? = null
        val vadRejected = mutableSetOf<String>()
        val blockingRejected = mutableSetOf<String>()

        private val env = object : LiveControllerEnv {
            override val liveTaskMode = mode
            override val liveModel = this@Rig.liveModel
            override val liveVoice = this@Rig.liveVoice
            override val authMode = this@Rig.authMode
            override val model = backendModel
            override suspend fun geminiApiKey() = "test-key"
            override suspend fun setLiveTaskMode(mode: LiveTaskMode) { this@Rig.mode.value = mode }
            override fun hasMicPermission() = true
            override fun stopFromLive() = Unit
            override fun phoneStateSummary() = "test"
            override suspend fun warmDns() = Unit
            override suspend fun chatMessages(conversationId: Long) = emptyList<ChatMessage>()
            override fun createDelegatePort() = delegateRunner
            override fun announce(task: QueuedTask, outcome: String) { announced += task.task to outcome }
            override fun createDirectDriver(
                scope: CoroutineScope,
                conversationId: Long?,
                onApprovalChanged: (String?) -> Unit,
                onActivity: (String?) -> Unit,
                onLateResult: (DirectToolOutcome, String?) -> Unit,
                onStop: () -> Unit,
                onSteer: (String) -> Boolean,
                tightBudget: () -> Boolean,
            ): LiveDirectDriver = FakeDirectDriver(onLateResult, tightBudget).also { directDriver = it }
        }

        private val dispatcher = StandardTestDispatcher(testScope.testScheduler)

        val controller = GeminiLiveController(
            env = env,
            transportFactory = { FakeTransport().also { transports += it } },
            audioFactory = { audio },
            foregroundHost = host,
            dispatcher = dispatcher,
            ioDispatcher = dispatcher,
            now = { testScope.testScheduler.currentTime },
            vadRejectedModels = vadRejected,
            blockingRejectedModels = blockingRejected,
        )

        val latestTransport: FakeTransport get() = transports.last()

        fun startAndConnect(): FakeTransport {
            controller.start()
            testScope.runCurrent()
            assertEquals(1, transports.size)
            transports[0].emitSetupComplete()
            testScope.runCurrent()
            assertEquals(LiveStatus.LISTENING, controller.state.value.status)
            return transports[0]
        }

        fun tearDown() {
            controller.shutdown()
            testScope.runCurrent()
        }
    }

    @Test fun droppedConnectionRedialsWithBackoffAndPreservesHandleWhileUnreachable() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            t1.emit(LiveServerEvent.SessionResumptionUpdate("h-1", resumable = true))
            runCurrent()

            t1.emit(LiveServerEvent.Closed(1006, "Software caused connection abort", "dropped"))
            runCurrent()
            assertEquals(LiveStatus.CONNECTING, rig.controller.state.value.status)
            assertEquals(1, rig.transports.size)

            advanceTimeBy(250)
            runCurrent()
            assertEquals("still waiting for 300ms backoff", 1, rig.transports.size)

            advanceTimeBy(50)
            runCurrent()
            assertEquals(2, rig.transports.size)
            assertEquals("h-1", rig.transports[1].lastConfig?.resumptionHandle)

            // Second attempt cannot reach Gemini: handle must be kept for the next retry after 1,000ms.
            rig.transports[1].emit(LiveServerEvent.Closed(1006, "timeout", "unreachable"))
            runCurrent()
            advanceTimeBy(999)
            runCurrent()
            assertEquals(2, rig.transports.size)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(3, rig.transports.size)
            assertEquals("h-1", rig.transports[2].lastConfig?.resumptionHandle)

            rig.transports[2].emitSetupComplete()
            runCurrent()
            assertEquals(LiveStatus.LISTENING, rig.controller.state.value.status)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun staleHandleClearsOnServerRejectionButNeverRetriesQuotaOrBadKey() = runTest {
        // Case 1: invalid handle clears handle and reconnects fresh.
        val rig1 = Rig(this)
        try {
            val t1 = rig1.startAndConnect()
            t1.emit(LiveServerEvent.SessionResumptionUpdate("stale-h", resumable = true))
            runCurrent()
            t1.emit(LiveServerEvent.Closed(1006, "reset", "dropped"))
            advanceTimeBy(300)
            runCurrent()
            assertEquals("stale-h", rig1.transports[1].lastConfig?.resumptionHandle)

            rig1.transports[1].emit(LiveServerEvent.Closed(1008, "Session resumption handle invalid", "refused"))
            runCurrent()
            assertEquals(3, rig1.transports.size)
            assertNull(rig1.transports[2].lastConfig?.resumptionHandle)
            rig1.transports[2].emitSetupComplete()
            runCurrent()
            assertEquals(LiveStatus.LISTENING, rig1.controller.state.value.status)
        } finally {
            rig1.tearDown()
        }

        // Case 2: 429 quota during resume fails immediately without dropping the handle to hammer Gemini.
        val rig2 = Rig(this)
        try {
            val t1 = rig2.startAndConnect()
            t1.emit(LiveServerEvent.SessionResumptionUpdate("h-2", resumable = true))
            runCurrent()
            t1.emit(LiveServerEvent.Closed(1006, "reset", "dropped"))
            advanceTimeBy(300)
            runCurrent()
            rig2.transports[1].emit(LiveServerEvent.Closed(1008, "HTTP 429 Too Many Requests", "Gemini rate limit or quota reached."))
            runCurrent()
            assertEquals(LiveStatus.ERROR, rig2.controller.state.value.status)
            assertEquals(2, rig2.transports.size)
        } finally {
            rig2.tearDown()
        }
    }

    @Test fun midStepDisconnectWaitsForStepAndReplaysCompletedActionWithoutRepeating() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            val gate = CompletableDeferred<DirectToolOutcome>()
            rig.directDriver!!.executor = { gate.await() }

            t1.emit(LiveServerEvent.InputTranscript("Send hi to Anna"))
            t1.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall("c1", "tap", buildJsonObject { put("index", 3) }))))
            runCurrent()
            assertTrue(rig.directDriver!!.busy)

            // Connection breaks while the tap is still executing on the phone.
            t1.emit(LiveServerEvent.Closed(1006, "abort", "dropped"))
            advanceTimeBy(300)
            runCurrent()
            val t2 = rig.transports[1]
            t2.emitSetupComplete()
            runCurrent()

            // Still waiting for the in-flight tap before telling Gemini what happened.
            assertTrue(t2.textsSent.isEmpty())

            gate.complete(DirectToolOutcome(buildJsonObject { put("result", "OK"); put("screen", "[1] Sent") }))
            advanceTimeBy(100)
            runCurrent()

            assertEquals(1, t2.textsSent.size)
            val (note, turnComplete) = t2.textsSent.single()
            assertTrue(turnComplete)
            assertTrue(note, "\"Send hi to Anna\"" in note)
            assertTrue(note, "Already done on the phone for it, do not repeat: tap {\"index\":3} → OK" in note)
            assertTrue(note, "Call get_screen" in note)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun longMuteKeepsSessionAlivePastTwoMinutesWithSilenceAndStreamEnd() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            rig.controller.setMuted(true)
            runCurrent()

            advanceTimeBy(GeminiLiveController.MUTE_TAIL_MS)
            runCurrent()
            assertEquals(1, t1.audioStreamEnds)
            assertEquals(0, t1.audioSent.size)

            // Advance 3 minutes while muted: keepAlive sends 40ms silence + audioStreamEnd every 45s.
            advanceTimeBy(180_000)
            runCurrent()
            assertEquals(LiveStatus.LISTENING, rig.controller.state.value.status)
            assertTrue(rig.controller.state.value.muted)
            assertEquals(4, t1.audioSent.size)
            assertTrue(t1.audioSent.all { chunk -> chunk.size == GeminiLiveController.SILENCE_BYTES && chunk.all { it == 0.toByte() } })
            assertEquals(5, t1.audioStreamEnds)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun mutingRightAfterSpeakingZerosRoomAudioAndScopesStreamEndToSameTransport() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            val speech = ByteArray(1_280) { 7 }
            rig.audio.onMic!!.invoke(speech, 0.4f)
            assertEquals(0.4f, rig.controller.micLevel.value, 0.001f)
            assertEquals(1, t1.audioSent.size)
            assertEquals(7.toByte(), t1.audioSent[0][0])

            // Mute immediately: any chunk racing before AudioRecord observes mute is zeroed, never room audio.
            rig.controller.setMuted(true)
            assertEquals(0f, rig.controller.micLevel.value, 0.001f)
            rig.audio.onMic!!.invoke(speech, 0.6f)
            assertEquals(2, t1.audioSent.size)
            assertTrue(t1.audioSent[1].all { it == 0.toByte() })

            // Unmuting before MUTE_TAIL_MS cancels audioStreamEnd.
            advanceTimeBy(500)
            runCurrent()
            rig.controller.setMuted(false)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(0, t1.audioStreamEnds)

            // Mute again, then reconnect before MUTE_TAIL_MS: stale timer must not fire on the new transport.
            rig.controller.setMuted(true)
            runCurrent()
            advanceTimeBy(200)
            t1.emit(LiveServerEvent.Closed(1006, "reset", "dropped"))
            advanceTimeBy(300)
            runCurrent()
            val t2 = rig.transports[1]
            t2.emitSetupComplete()
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(0, t2.audioStreamEnds)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun directBlockingTurnStillRemindsOnStepAnnouncementAndSplitsTranscriptBubbles() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            val config = t1.lastConfig!!
            assertEquals(GeminiLiveController.LIVE_VAD_SILENCE_MS, config.endOfSpeechSilenceMs)
            assertTrue(config.tools.isNotEmpty() && config.tools.all { it.blocking })

            t1.emit(LiveServerEvent.InputTranscript("Search OpenAI"))
            t1.emit(LiveServerEvent.OutputTranscript("Let me look."))
            t1.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall("c1", "get_screen", buildJsonObject {}))))
            runCurrent()
            assertEquals(1, t1.toolResponses.size)

            // After receiving the blocking tool result in the SAME turn, Gemini announces a step instead of acting.
            t1.emit(LiveServerEvent.OutputTranscript("Typing OpenAI."))
            t1.emit(LiveServerEvent.TurnComplete)
            runCurrent()

            // Post-tool speech must be a separate assistant bubble after the tool line, not merged into "Let me look.".
            val lines = rig.controller.state.value.transcript
            val assistantTexts = lines.filter { it.role == LiveTranscriptLine.Role.ASSISTANT }.map { it.text }
            assertEquals(listOf("Let me look.", "Typing OpenAI."), assistantTexts)

            // remindOfStep must fire and must not release the phone yet.
            assertEquals(1, t1.textsSent.size)
            assertTrue("called no tool" in t1.textsSent[0].first)
            assertEquals(0, rig.directDriver!!.handBacks)

            // Now Gemini actually executes tap and answers "Done.".
            t1.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall("c2", "tap", buildJsonObject { put("index", 1) }))))
            runCurrent()
            t1.emit(LiveServerEvent.OutputTranscript("Done."))
            t1.emit(LiveServerEvent.TurnComplete)
            runCurrent()

            assertEquals(1, t1.textsSent.size)
            assertEquals(1, rig.directDriver!!.handBacks)

            // Because the request completed, a later drop + reconnect sends no recovery note.
            t1.emit(LiveServerEvent.Closed(1006, "reset", "dropped"))
            advanceTimeBy(300)
            runCurrent()
            rig.transports[1].emitSetupComplete()
            advanceTimeBy(200)
            runCurrent()
            assertTrue(rig.transports[1].textsSent.isEmpty())
        } finally {
            rig.tearDown()
        }
    }

    @Test fun setup1007FallsBackSeparatelyForVadAndBlocking() = runTest {
        val rig = Rig(this, initialModel = "gemini-custom-live")
        try {
            rig.controller.start()
            runCurrent()
            assertEquals(1, rig.transports.size)
            assertNotNull(rig.transports[0].lastConfig?.endOfSpeechSilenceMs)
            assertTrue(rig.transports[0].lastConfig!!.tools.all { it.blocking })

            // First 1007 drops VAD only, preserving BLOCKING.
            rig.transports[0].emit(LiveServerEvent.Closed(1007, "invalid automaticActivityDetection", "setup"))
            runCurrent()
            assertEquals(2, rig.transports.size)
            assertNull(rig.transports[1].lastConfig?.endOfSpeechSilenceMs)
            assertTrue(rig.transports[1].lastConfig!!.tools.all { it.blocking })

            // Second 1007 drops BLOCKING too.
            rig.transports[1].emit(LiveServerEvent.Closed(1007, "invalid behavior BLOCKING", "setup"))
            runCurrent()
            assertEquals(3, rig.transports.size)
            assertNull(rig.transports[2].lastConfig?.endOfSpeechSilenceMs)
            assertTrue(rig.transports[2].lastConfig!!.tools.none { it.blocking })

            rig.transports[2].emitSetupComplete()
            runCurrent()
            assertTrue("gemini-custom-live" in rig.vadRejected)
            assertTrue("gemini-custom-live" in rig.blockingRejected)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun userInterruptClearsOpenRequestSoReconnectNeverReplaysCancelledTurn() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            t1.emit(LiveServerEvent.InputTranscript("Delete all drafts"))
            t1.emit(LiveServerEvent.AudioDelta(ByteArray(0)))
            runCurrent()

            rig.controller.interrupt()
            runCurrent()
            t1.emit(LiveServerEvent.TurnComplete)
            runCurrent()

            t1.emit(LiveServerEvent.Closed(1006, "reset", "dropped"))
            advanceTimeBy(300)
            runCurrent()
            rig.transports[1].emitSetupComplete()
            advanceTimeBy(200)
            runCurrent()
            assertTrue(rig.transports[1].textsSent.isEmpty())
        } finally {
            rig.tearDown()
        }
    }

    @Test fun stopEndsTheStepUnderWayAnswersGeminiAndRefusesTheRest() = runTest {
        val rig = Rig(this)
        try {
            val t = rig.startAndConnect()
            val direct = rig.directDriver!!
            var ran = 0
            direct.executor = { ran++; awaitCancellation() }
            t.emit(LiveServerEvent.InputTranscript("Clean up my inbox"))
            t.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall("a", "tap", buildJsonObject { }), LiveToolCall("b", "tap", buildJsonObject { }))))
            runCurrent()
            assertTrue(rig.controller.state.value.working)

            rig.controller.stopTask()
            runCurrent()
            assertEquals(1, direct.stops)
            assertEquals("the second step never starts", 1, ran)
            assertEquals(listOf("a", "b"), t.toolResponses.map { it.id })
            assertTrue(t.toolResponses.all { "pressed Stop" in it.response.toString() })
            assertFalse(rig.controller.state.value.working)
            assertTrue("the call goes on", rig.controller.state.value.active)
            assertFalse("the touchscreen is the user's again", direct.holdsPhone)

            // Gemini tries once more anyway.
            direct.executor = { ran++; DirectToolOutcome(buildJsonObject { put("result", "OK") }) }
            t.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall("c", "tap", buildJsonObject { }))))
            runCurrent()
            assertEquals(1, ran)
            assertFalse(rig.controller.state.value.working)

            // The next request works again.
            t.emit(LiveServerEvent.InputTranscript("Open Maps"))
            t.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall("d", "open_app", buildJsonObject { put("name", "Maps") }))))
            runCurrent()
            assertEquals(2, ran)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun stopBetweenTwoStepsTellsGeminiAndIsNotResumedAfterAReconnect() = runTest {
        val rig = Rig(this)
        try {
            val t = rig.startAndConnect()
            t.emit(LiveServerEvent.InputTranscript("Clean up my inbox"))
            t.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall("a", "tap", buildJsonObject { }))))
            runCurrent()
            assertTrue("still at it between two steps", rig.controller.state.value.working)

            rig.controller.stopTask()
            runCurrent()
            assertEquals(1, t.textsSent.size)
            assertTrue("pressed Stop" in t.textsSent[0].toString())

            t.emit(LiveServerEvent.Closed(1006, "reset", "dropped"))
            advanceTimeBy(300)
            runCurrent()
            rig.transports[1].emitSetupComplete()
            advanceTimeBy(200)
            runCurrent()
            assertTrue(rig.transports[1].textsSent.isEmpty())
        } finally {
            rig.tearDown()
        }
    }

    @Test fun stopWithNothingRunningDoesNothing() = runTest {
        val rig = Rig(this)
        try {
            val t = rig.startAndConnect()
            rig.controller.stopTask()
            runCurrent()
            assertTrue(t.textsSent.isEmpty())
            assertEquals(0, rig.directDriver!!.stops)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun stopEndsADelegatedTaskButNotTheCall() = runTest {
        val rig = Rig(this, initialMode = LiveTaskMode.DELEGATE)
        try {
            val t = rig.startAndConnect()
            t.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall("r", RUN_PHONE_TASK, buildJsonObject { put("task", "Text Anna") }))))
            runCurrent()
            assertTrue(rig.controller.state.value.working)

            rig.controller.stopTask()
            runCurrent()
            advanceTimeBy(1_000)
            assertFalse(rig.delegateRunner.running)
            assertFalse(rig.controller.state.value.working)
            assertTrue(rig.controller.state.value.active)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun stopRefusesLateDelegateCallsUntilTheUserSpeaksAgain() = runTest {
        val rig = Rig(this, initialMode = LiveTaskMode.DELEGATE)
        try {
            val t = rig.startAndConnect()
            fun task(id: String) = t.emit(LiveServerEvent.ToolCalls(listOf(
                LiveToolCall(id, RUN_PHONE_TASK, buildJsonObject { put("task", id) }))))
            task("original")
            runCurrent()
            rig.controller.stopTask()
            advanceTimeBy(1_000)
            t.emit(LiveServerEvent.OutputTranscript("Stopped"))
            t.emit(LiveServerEvent.TurnComplete)
            task("late")
            runCurrent()
            assertEquals(listOf("original"), rig.delegateRunner.startedTasks)
            assertTrue("error" in t.toolResponses.single { it.id == "late" }.response)
            t.emit(LiveServerEvent.InputTranscript("New task"))
            task("new")
            runCurrent()
            assertEquals(listOf("original", "new"), rig.delegateRunner.startedTasks)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun tasksWaitInLineAndStartByThemselves() = runTest {
        val rig = Rig(this, initialMode = LiveTaskMode.DELEGATE)
        try {
            val t = rig.startAndConnect()
            fun hand(id: String, task: String) = t.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall(id, RUN_PHONE_TASK, buildJsonObject { put("task", task) }))))
            hand("a", "Text Anna")
            hand("b", "Set an alarm")
            hand("c", "Order tea")
            runCurrent()
            assertEquals(listOf("Text Anna"), rig.delegateRunner.startedTasks)
            assertEquals(listOf("Set an alarm", "Order tea"), rig.controller.state.value.queue.map { it.task })

            rig.controller.removeQueued(3)
            runCurrent()
            assertEquals(listOf("Set an alarm"), rig.controller.state.value.queue.map { it.task })

            rig.delegateRunner.finish("Sent")
            advanceTimeBy(6_000)
            runCurrent()
            assertEquals(listOf("Text Anna", "Set an alarm"), rig.delegateRunner.startedTasks)
            assertTrue(rig.controller.state.value.queue.isEmpty())
            assertEquals(listOf("Text Anna" to "Sent"), rig.announced)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun hangingUpEndsTheLineButALostCallLeavesItToTheRunner() = runTest {
        for (hangUp in listOf(true, false)) {
            val rig = Rig(this, initialMode = LiveTaskMode.DELEGATE)
            try {
                val t = rig.startAndConnect()
                for (task in listOf("Text Anna", "Set an alarm")) {
                    t.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall(task, RUN_PHONE_TASK, buildJsonObject { put("task", task) }))))
                }
                runCurrent()
                if (hangUp) rig.controller.stop() else t.emit(LiveServerEvent.Closed(1008, "API key not valid", "bad key"))
                runCurrent()
                assertFalse(rig.controller.state.value.active)
                assertEquals(if (hangUp) emptyList() else listOf("Set an alarm"), rig.delegateRunner.rest.map { it.task })
                assertEquals(!hangUp, rig.delegateRunner.running)
                assertTrue(rig.controller.state.value.queue.isEmpty())
            } finally {
                rig.tearDown()
            }
        }
    }

    @Test fun tokenBudgetTrimmingActivatesNearLimitAndResetsAfterOneMinute() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            assertEquals("22000", t1.lastConfig?.compressTriggerTokens)
            assertEquals("10000", t1.lastConfig?.compressTargetTokens)
            assertFalse(rig.directDriver!!.tightBudget())

            // Moderate turn stays under both 30K rolling and 45K predictive (13K + 12K = 25K).
            t1.emit(LiveServerEvent.Usage(12_000, 1_000, 13_000))
            runCurrent()
            assertFalse(rig.directDriver!!.tightBudget())

            // Predictive threshold: next turn would push over 45K (27K + 20K = 47K >= 45K).
            t1.emit(LiveServerEvent.Usage(20_000, 1_000, 21_000))
            runCurrent()
            assertTrue(rig.directDriver!!.tightBudget())

            advanceTimeBy(60_000)
            runCurrent()
            assertFalse(rig.directDriver!!.tightBudget())
        } finally {
            rig.tearDown()
        }
    }

    @Test fun wifiLowLatencyDropsWhenMutedAndIdleAndRestoresOnUnmuteOrText() = runTest {
        val rig = Rig(this)
        try {
            rig.startAndConnect()
            assertTrue(rig.host.lowLatencyCalls.isEmpty())

            rig.controller.setMuted(true)
            runCurrent()
            assertEquals(listOf(false), rig.host.lowLatencyCalls)

            rig.controller.sendText("Open YouTube")
            runCurrent()
            assertEquals(listOf(false, true), rig.host.lowLatencyCalls)

            rig.controller.setMuted(false)
            runCurrent()
            assertTrue(rig.host.lowLatencyCalls.last())
        } finally {
            rig.tearDown()
        }
    }

    @Test fun reconnectHistoryDeduplicatesAndCapsTotalLength() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            // Populate 15 long user/assistant turns.
            repeat(15) { i ->
                t1.emit(LiveServerEvent.InputTranscript("User turn $i " + "x".repeat(350)))
                t1.emit(LiveServerEvent.OutputTranscript("Assistant turn $i " + "y".repeat(350)))
                t1.emit(LiveServerEvent.TurnComplete)
                runCurrent()
            }
            // Force a fresh-session reconnect (mode switch drops resumption handle and injects history).
            rig.mode.value = LiveTaskMode.DELEGATE
            runCurrent()
            val historySection = rig.transports[1].lastConfig!!.systemInstruction.substringAfter("The conversation so far, typed or spoken:\n", "")
            assertTrue("history should be non-empty", historySection.isNotEmpty())
            assertTrue("history should be capped at <= 2000 chars, was ${historySection.length}", historySection.length <= GeminiLiveController.MAX_HISTORY_TOTAL_CHARS)
            assertTrue("history should keep at most 8 turns", historySection.lines().size <= GeminiLiveController.MAX_HISTORY)
            assertTrue("most recent turn should be retained", "Assistant turn 14" in historySection)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun awaitReplyTimeoutWakesTickToFlushQueuedLateResultAndDropWifiLock() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            rig.controller.setMuted(true)
            runCurrent()
            assertEquals(false, rig.host.lowLatencyCalls.last())

            // Queue two late results so the first triggers awaitReply(c) and the second must wait for reply timeout.
            val first = DirectToolOutcome(buildJsonObject { put("result", "First done") })
            val second = DirectToolOutcome(buildJsonObject { put("result", "Second done") })
            rig.directDriver!!.onLateResult(first, null)
            rig.directDriver!!.onLateResult(second, null)
            advanceTimeBy(GeminiLiveController.SPEECH_TAIL_MS + 10)
            runCurrent()
            assertEquals(1, t1.textsSent.size)
            assertTrue("First done" in t1.textsSent[0].first)
            assertEquals(true, rig.host.lowLatencyCalls.last())

            // Gemini stays silent: at REPLY_WAIT_MS, awaitReply must wake tick() immediately (not wait 45s keepAlive).
            advanceTimeBy(GeminiLiveController.REPLY_WAIT_MS)
            runCurrent()
            assertEquals(2, t1.textsSent.size)
            assertTrue("Second done" in t1.textsSent[1].first)

            // Second awaitReply also expires cleanly and releases low-latency Wi-Fi while muted.
            advanceTimeBy(GeminiLiveController.REPLY_WAIT_MS)
            runCurrent()
            assertEquals(false, rig.host.lowLatencyCalls.last())
        } finally {
            rig.tearDown()
        }
    }

    @Test fun delegateModeReconnectKeepsTaskRunningAndDeliversResultAsText() = runTest {
        val rig = Rig(this, initialMode = LiveTaskMode.DELEGATE)
        try {
            val t1 = rig.startAndConnect()
            t1.emit(LiveServerEvent.InputTranscript("Open Maps"))
            t1.emit(LiveServerEvent.ToolCalls(listOf(LiveToolCall("d1", RUN_PHONE_TASK, buildJsonObject { put("task", "Open Maps") }))))
            runCurrent()
            assertEquals(listOf("Open Maps"), rig.delegateRunner.startedTasks)
            assertEquals(1, t1.toolResponses.size)

            // Connection drops mid-task and reconnects.
            t1.emit(LiveServerEvent.Closed(1006, "abort", "dropped"))
            advanceTimeBy(300)
            runCurrent()
            val t2 = rig.transports[1]
            t2.emitSetupComplete()
            advanceTimeBy(500)
            runCurrent()

            // Running delegate task is not duplicated by resumeRequest.
            assertTrue(t2.textsSent.isEmpty())

            // When the delegate task completes, the detached session receives the outcome as text, not an old toolResponse.
            rig.delegateRunner.finish("Opened Maps.")
            advanceTimeBy(500)
            runCurrent()
            assertTrue(t2.toolResponses.isEmpty())
            assertEquals(1, t2.textsSent.size)
            assertTrue("Opened Maps." in t2.textsSent.single().first)
        } finally {
            rig.tearDown()
        }
    }

    @Test fun approvedLateStepIsNotedInOpenRequestAcrossDisconnect() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            t1.emit(LiveServerEvent.InputTranscript("Send the email"))
            runCurrent()
            t1.emit(LiveServerEvent.Closed(1006, "abort", "dropped"))
            runCurrent()

            // Approved step finishes while disconnected.
            val call = LiveToolCall("a1", "tap", buildJsonObject { put("index", 9) })
            val outcome = DirectToolOutcome(buildJsonObject { put("result", "OK"); put("screen", "[1] Sent") })
            rig.directDriver!!.onLateResult(outcome, stepNote(call, outcome))

            advanceTimeBy(300)
            runCurrent()
            val t2 = rig.transports[1]
            t2.emitSetupComplete()
            advanceTimeBy(100)
            runCurrent()

            assertTrue(t2.textsSent.any { (text, _) -> "do not repeat: tap {\"index\":9} → OK" in text })
        } finally {
            rig.tearDown()
        }
    }

    @Test fun interruptedClearsOpenRequestSoReconnectDoesNotReplayCancelledAsk() = runTest {
        val rig = Rig(this)
        try {
            val t1 = rig.startAndConnect()
            t1.emit(LiveServerEvent.InputTranscript("Open YouTube"))
            runCurrent()
            t1.emit(LiveServerEvent.Interrupted)
            runCurrent()

            // Drop and reconnect right after barge-in interruption.
            t1.emit(LiveServerEvent.Closed(1006, "abort", "dropped"))
            advanceTimeBy(300)
            runCurrent()
            val t2 = rig.transports[1]
            t2.emitSetupComplete()
            advanceTimeBy(200)
            runCurrent()

            assertTrue("interrupted request must not be resumed on reconnect: ${t2.textsSent}", t2.textsSent.isEmpty())
        } finally {
            rig.tearDown()
        }
    }
}
