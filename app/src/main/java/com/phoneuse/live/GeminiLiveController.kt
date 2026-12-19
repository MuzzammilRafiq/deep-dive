package com.phoneuse.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.phoneuse.log.LogSetup
import com.phoneuse.log.AppLog
import com.phoneuse.log.Log
import com.phoneuse.app.AgentRunner
import com.phoneuse.app.AuthMode
import com.phoneuse.app.ModelProviders
import com.phoneuse.app.SettingsStore
import com.phoneuse.chat.ChatRepository
import com.phoneuse.chat.MessageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import java.net.InetAddress
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale

/**
 * One Gemini Live voice call at a time. The user talks, Gemini answers in text on the screen (Live only generates
 * audio, so its voice is dropped and the transcript shown), and either operates the phone itself
 * ([LiveTaskMode.DIRECT], [LiveDirectExecutor]) or hands tasks to [AgentRunner] ([LiveTaskMode.DELEGATE],
 * [LiveDelegateBridge]).
 *
 * All call state belongs to [scope], whose dispatcher runs one thing at a time; the public functions only post to it.
 */
class GeminiLiveController(
    context: Context,
    private val settings: SettingsStore,
    private val runner: AgentRunner,
    private val chats: ChatRepository,
    private val transportFactory: () -> LiveTransport,
    private val audioFactory: () -> LiveAudioIO,
    private val foregroundHost: LiveForegroundHost,
) : LiveSessionController {
    private val context = context.applicationContext

    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default.limitedParallelism(1) +
            CoroutineExceptionHandler { _, e ->
                Log.e(TAG, "uncaught error in the call", e)
                call?.let { fail(it, "Something went wrong in the call. Try again.") }
            },
    )

    private val _state = MutableStateFlow(LiveUiState())
    override val state: StateFlow<LiveUiState> = _state.asStateFlow()

    @Volatile private var call: Call? = null

    /** The backend agent's short name, for what it is doing. */
    @Volatile private var backendName = ""

    init {
        scope.launch {
            combine(
                settings.liveTaskMode, settings.liveModel, settings.liveVoice, settings.authMode, settings.model,
            ) { mode, liveModel, voice, auth, model ->
                // The subscription's full label is too long for the activity line.
                backendName = if (auth == AuthMode.CHATGPT) "ChatGPT" else ModelProviders.label(auth)
                Choices(mode, liveModel, voice, "${ModelProviders.label(auth)} · $model")
            }.catch { Log.w(TAG, "reading the live settings failed", it) }.collect { c ->
                _state.update { it.copy(taskMode = c.mode, backendLabel = c.backend, liveModel = c.model, liveVoice = c.voice) }
                call?.let { switchMode(it, c.mode) }
            }
        }
    }

    private class Choices(val mode: LiveTaskMode, val model: String, val voice: String, val backend: String)

    /** One call, from dialing to hanging up; it may go through several connections. */
    private inner class Call(
        /** The chat the call belongs to; a call without one gets the first delegated task's. */
        @Volatile var conversationId: Long?,
    ) {
        val job = SupervisorJob(this@GeminiLiveController.scope.coroutineContext.job)
        val scope = CoroutineScope(this@GeminiLiveController.scope.coroutineContext + job)
        var apiKey = ""

        /** Chosen when the call starts: a reconnect must not change how the model takes a task's updates. */
        var model = DEFAULT_LIVE_MODEL

        /** Counts connection attempts; one that finds a newer one started gives up. */
        var attempt = 0
        var mode: LiveTaskMode? = null
        var audio: LiveAudioIO? = null
        @Volatile var transport: LiveTransport? = null
        var bridge: LiveDelegateBridge? = null
        var direct: LiveDirectExecutor? = null

        /** The coroutines of the current connection. */
        var connection: Job? = null
        var connected = false
        var everConnected = false
        var connectedAt = 0L
        var handle: String? = null

        /** When Gemini will end this session; it is replaced before that. 0: not announced. */
        var replaceBy = 0L

        /** True when the current connection's setup included explicit VAD tuning (for automatic 1007 fallback). */
        var sentVadConfig = false

        /** True while retrying without VAD tuning after a 1007 close; cached only once the retry connects. */
        var vadFallbackTried = false

        /** Opener message preserved across an automatic setup retry (e.g. stale handle or VAD fallback). */
        var pendingOpener: String? = null

        /** Monotonic counter incremented on speech/turn/tool transitions to gate stale screen prefetches. */
        var speechGeneration = 0L

        /** The session is set up: until then the mic is closed, so nobody talks into a dead line. */
        @Volatile var greeted = false

        /** A reply is arriving: from its first audio, which is not played, to the end of the turn. */
        var replying = false

        /** The user cut the turn off here; the rest of it, still arriving, is not shown. */
        var dropTurn = false
        var lastHeardAt = 0L

        /** Transcript lines still growing. */
        var userLine: String? = null
        var assistantLine: String? = null

        /** Gemini called a function in this turn: it is not done yet, whatever it says beside it. */
        var acting = false

        /** The user is talking, as far as Gemini tells. */
        var speaking = false

        /** How often Gemini was told, since the user last spoke, that it announced a step without taking it. */
        var reminders = 0

        /** The newest transcript line when a task was last handed over; what came before is in its chat or context. */
        var sharedLine: String? = null

        /** Results of steps the user approved, waiting until nobody is talking. */
        val lateResults = ArrayDeque<DirectToolOutcome>()

        val talking: Boolean get() = replying || (audio?.let { it.isSpeaking || it.remainingPlaybackMs > 0 } == true)
        val idle: Boolean get() = connected && greeted && !talking && now() - lastHeardAt > SPEECH_TAIL_MS
    }

    // ---- LiveSessionController --------------------------------------------------------------------

    override fun start(conversationId: Long?) {
        scope.launch {
            if (call != null) return@launch
            AppLog.section(LOG) { "☎ Live call, conversation ${conversationId ?: "none"}\n${LogSetup.phoneState(context)}" }
            val c = Call(conversationId)
            call = c
            _state.update {
                it.copy(
                    status = LiveStatus.CONNECTING, error = null, transcript = emptyList(), activity = null,
                    pendingApproval = null, elapsedSeconds = 0, micLevel = 0f, speakerLevel = 0f, connected = false,
                )
            }
            c.scope.launch { dial(c) }
        }
    }

    override fun stop() {
        AppLog.i(LOG) { "hanging up" }
        scope.launch {
            call?.let {
                // Also a task handed over before the call switched to Direct mode. One whose connection drops goes on.
                runner.stopFromLive()
                hangUp(it)
            }
            _state.update { it.copy(status = LiveStatus.IDLE, error = null) }
        }
    }

    override fun setMuted(muted: Boolean) {
        AppLog.i(LOG) { "muted=$muted" }
        _state.update { it.copy(muted = muted, micLevel = if (muted) 0f else it.micLevel) }
        scope.launch { call?.audio?.setMuted(_state.value.muted) }
    }

    override fun toggleMute() = setMuted(!_state.value.muted)

    override fun interrupt() {
        AppLog.i(LOG) { "the user interrupts the answer" }
        scope.launch {
            val c = call ?: return@launch
            // Only a turn still arriving has a rest to drop; otherwise this would swallow the next one.
            c.dropTurn = c.replying
            c.replying = false
            c.assistantLine = null
            c.audio?.flushPlayback()
            refresh(c)
        }
    }

    override fun sendText(text: String) {
        val said = text.trim()
        if (said.isEmpty()) return
        scope.launch {
            val c = call?.takeIf { it.connected } ?: return@launch
            c.speechGeneration++
            c.direct?.cancelRefresh()
            c.userLine = null
            addLine(LiveTranscriptLine.Role.USER, said)
            c.lastHeardAt = now()
            c.reminders = 0
            c.direct?.gate?.hear(said, typed = true)
            c.transport?.sendClientText(said, turnComplete = true)
        }
    }

    override fun answerApproval(approved: Boolean) {
        AppLog.i(LOG) { "answered on the screen: approved=$approved" }
        scope.launch {
            val c = call ?: return@launch
            if (c.direct?.gate?.answerApproval(approved) != true) c.bridge?.answerApprovalFromUi(approved)
        }
    }

    /** Saved as the user's choice; a call in progress follows it through the settings flow. */
    override fun setTaskMode(mode: LiveTaskMode) {
        scope.launch {
            try {
                settings.setLiveTaskMode(mode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "saving the task mode failed", e)
            }
        }
    }

    // ---- connecting -------------------------------------------------------------------------------

    private suspend fun dial(c: Call) {
        try {
            // Warm DNS for Gemini Live while settings and audio initialize in parallel.
            c.scope.launch(Dispatchers.IO) {
                try { InetAddress.getAllByName(LIVE_HOST) } catch (_: Exception) { }
            }
            val (apiKey, model) = coroutineScope {
                val keyJob = async(Dispatchers.IO) { settings.providerKey(AuthMode.GEMINI).first().trim() }
                val modelJob = async { settings.liveModel.first() }
                keyJob.await() to modelJob.await()
            }
            c.apiKey = apiKey
            if (c.apiKey.isEmpty()) return fail(c, "Add your Gemini API key in Settings to use Gemini Live.")
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return fail(c, "Allow microphone access to talk with Gemini Live.")
            }
            c.model = model
            foregroundHost.start(onHangUp = { stop() })
            foregroundHost.updateStatus("Connecting…")
            val audio = audioFactory()
            c.audio = audio
            audio.setMuted(_state.value.muted)
            audio.start { pcm, level -> onMic(c, pcm, level) }
            // Read the latest task mode right before connecting so a toggle during slow key/audio init is never lost.
            connect(c, settings.liveTaskMode.first(), opener = null)
            c.scope.launch { tick(c) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "starting the call failed", e)
            fail(c, e.message ?: "Couldn't start the call.")
        }
    }

    /** Opens a (new) connection for [mode]. [opener] is sent once it is up, for Gemini to answer. */
    private suspend fun connect(c: Call, mode: LiveTaskMode, opener: String?) {
        val attempt = ++c.attempt
        AppLog.i(LOG) { "connecting, attempt $attempt, mode $mode" }
        c.mode = mode
        c.connection?.cancel()
        c.direct?.invalidateScreen()
        c.transport?.close()
        c.connected = false
        c.replying = false
        c.dropTurn = false
        c.speaking = false
        c.replaceBy = 0
        c.sentVadConfig = false
        c.pendingOpener = opener
        // Nothing may reach the old one during the reads below.
        c.transport = null
        refresh(c)

        val (voice, history) = coroutineScope {
            val voiceJob = async { settings.liveVoice.first() }
            val historyJob = async { history(c) }
            voiceJob.await() to historyJob.await()
        }
        // From here to the dialing nothing suspends, so an attempt that is still the newest stays it.
        if (c.attempt != attempt || call !== c) return
        val thinking = isThinkingLiveModel(c.model)
        prepareTools(c, mode, asyncTools = !thinking)
        val now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy, h:mm a", Locale.US))
        val vadSilenceMs = if (c.vadFallbackTried || c.model in vadRejectedModels) null else LIVE_VAD_SILENCE_MS
        c.sentVadConfig = vadSilenceMs != null
        val config = LiveSetupConfig(
            model = c.model,
            voiceName = voice,
            systemInstruction = when (mode) {
                LiveTaskMode.DELEGATE -> buildDelegateInstructions(_state.value.backendLabel, now, history)
                LiveTaskMode.DIRECT -> buildDirectInstructions(now, history)
            },
            tools = when (mode) {
                LiveTaskMode.DELEGATE -> delegateToolDeclarations(nonBlocking = !thinking)
                LiveTaskMode.DIRECT -> directToolDeclarations()
            },
            thinkingLevel = if (thinking) "LOW" else null,
            resumptionHandle = c.handle,
            endOfSpeechSilenceMs = vadSilenceMs,
            compressTriggerTokens = LIVE_COMPRESS_TRIGGER_TOKENS,
            compressTargetTokens = LIVE_COMPRESS_TARGET_TOKENS,
        )
        val transport = transportFactory()
        c.transport = transport
        val connection = SupervisorJob(c.job)
        c.connection = connection
        val connectionScope = CoroutineScope(c.scope.coroutineContext + connection)
        // Undispatched, so that it listens before the first event can come.
        connectionScope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.events.collect { event -> if (c.transport === transport) onEvent(c, event, opener) }
        }
        connectionScope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (!c.connected) fail(c, "Couldn't connect the call; the connection is too slow or down. Try again.")
        }
        transport.connect(c.apiKey, config)
    }

    /** Runs [connect] outside the connection that asks for it, which it ends. */
    private fun reconnect(c: Call, mode: LiveTaskMode, opener: String?) {
        // At once, so that a Closed or another request right behind this one does not start a second connection.
        c.connection?.cancel()
        c.connected = false
        c.scope.launch {
            try {
                connect(c, mode, opener)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "reconnecting failed", e)
                fail(c, e.message ?: "Couldn't reconnect the call.")
            }
        }
    }

    private fun switchMode(c: Call, mode: LiveTaskMode) {
        val old = c.mode ?: return // Still dialing: it reads the setting itself.
        if (old == mode) return
        Log.i(TAG, "switching the call to $mode")
        // Other tools and instructions: a fresh session, told what was said so far.
        c.handle = null
        c.audio?.flushPlayback()
        reconnect(
            c, mode,
            when (mode) {
                LiveTaskMode.DIRECT -> "[mode changed] You now control the phone yourself. Reply only: Direct mode."
                LiveTaskMode.DELEGATE -> "[mode changed] You now hand phone tasks to the phone agent. Reply only: Agent mode."
            },
        )
    }

    /** Sets up the mode's side of the call; a reconnect in the same mode keeps it, with the work it is doing. */
    private fun prepareTools(c: Call, mode: LiveTaskMode, asyncTools: Boolean) {
        val kept = if (mode == LiveTaskMode.DELEGATE) c.bridge != null else c.direct != null
        if (kept) {
            if (c.handle == null) c.bridge?.onSessionReplaced()
            return
        }
        closeTools(c)
        when (mode) {
            LiveTaskMode.DELEGATE -> c.bridge = LiveDelegateBridge(
                AgentRunnerPort(runner, chats, ::now),
                c.conversationId,
                asyncTools,
                respond = { c.transport?.sendToolResponse(it) },
                tell = { c.transport?.sendClientText(it) },
                isIdle = { c.idle },
                lastHeardAt = { c.lastHeardAt },
                onActivity = { activity -> showActivity(c, activity) },
                onApprovalChanged = { question -> showApproval(c, question) },
                backendName = { backendName },
                recentContext = { recentContext(c) },
                onConversation = { c.conversationId = it },
                onResult = { line -> if (call === c) addLine(LiveTranscriptLine.Role.TOOL, line) },
            )
            LiveTaskMode.DIRECT -> c.direct = LiveDirectExecutor(
                context, settings, c.scope, c.conversationId,
                phoneBusy = { runner.running.value },
                onApprovalChanged = { question -> showApproval(c, question) },
                onActivity = { activity -> showActivity(c, activity) },
                onLateResult = { c.lateResults += it },
                onStop = { stop() },
                onSteer = { text ->
                    sendText(text)
                    true
                },
            )
        }
    }

    private fun closeTools(c: Call) {
        c.bridge?.dispose()
        c.bridge = null
        c.direct?.close()
        c.direct = null
        c.lateResults.clear()
    }

    // ---- what Gemini sends --------------------------------------------------------------------------

    private fun onEvent(c: Call, event: LiveServerEvent, opener: String?) {
        when (event) {
            LiveServerEvent.SetupComplete -> onConnected(c, opener)
            is LiveServerEvent.AudioDelta -> {
                if (c.dropTurn) return
                c.greeted = true
                c.replying = true
                c.direct?.gate?.assistantSpoke()
                refresh(c)
            }
            is LiveServerEvent.UserVoice -> {
                c.speaking = event.speaking
                c.speechGeneration++
                if (event.speaking) showScreenAsItIs(c) else c.direct?.cancelRefresh()
            }
            is LiveServerEvent.InputTranscript -> {
                c.lastHeardAt = now()
                c.reminders = 0
                c.direct?.gate?.hear(event.text)
                c.userLine = grow(c.userLine, LiveTranscriptLine.Role.USER, event.text)
            }
            is LiveServerEvent.OutputTranscript ->
                if (!c.dropTurn) c.assistantLine = grow(c.assistantLine, LiveTranscriptLine.Role.ASSISTANT, event.text)
            is LiveServerEvent.ThoughtDelta -> Unit
            LiveServerEvent.Interrupted -> {
                c.audio?.flushPlayback()
                endTurn(c)
            }
            LiveServerEvent.TurnComplete -> {
                val answer = if (c.acting) null else lineText(c.assistantLine)
                endTurn(c)
                if (answer != null && !remindOfStep(c, answer)) c.direct?.handBack()
            }
            is LiveServerEvent.ToolCalls -> onToolCalls(c, event.calls)
            is LiveServerEvent.ToolCallCancellation -> {
                c.direct?.cancelCalls(event.ids)
                c.bridge?.onCallsCancelled(event.ids)
            }
            is LiveServerEvent.SessionResumptionUpdate ->
                if (event.resumable && !event.newHandle.isNullOrEmpty()) c.handle = event.newHandle
            is LiveServerEvent.GoAway -> {
                Log.i(TAG, "Gemini ends this session in ${event.timeLeft}")
                val left = event.timeLeft?.removeSuffix("s")?.toDoubleOrNull() ?: DEFAULT_GO_AWAY_SECONDS
                c.replaceBy = now() + ((left * 1000).toLong() - GO_AWAY_MARGIN_MS).coerceAtLeast(0)
            }
            is LiveServerEvent.Closed -> onClosed(c, event)
        }
    }

    private fun onConnected(c: Call, opener: String?) {
        AppLog.i(LOG) { "the session is set up; the user can talk" }
        c.connected = true
        c.everConnected = true
        c.greeted = true // No greeting: the user can talk at once.
        c.pendingOpener = null
        // Cache VAD rejection only after a retry without VAD actually succeeded on this model.
        if (c.vadFallbackTried && !c.sentVadConfig) vadRejectedModels.add(c.model)
        if (c.connectedAt == 0L) c.connectedAt = now()
        refresh(c)
        if (opener != null) c.transport?.sendClientText(opener, turnComplete = true)
    }

    private fun onClosed(c: Call, event: LiveServerEvent.Closed) {
        Log.w(TAG, "Gemini Live closed (${event.code} ${event.reason})")
        val mode = c.mode
        val opener = c.pendingOpener
        val announced = c.connected && c.replaceBy > 0
        // Handle a stale resumption handle BEFORE blaming VAD tuning.
        val staleHandle = !c.connected && c.everConnected && c.handle != null
        if (mode != null && (announced || staleHandle)) {
            if (staleHandle) c.handle = null
            return reconnect(c, mode, opener)
        }
        // If a Live model rejects explicit VAD setup with 1007 (not an API-key error), retry once without VAD
        // and only blacklist the model if that fallback connection succeeds.
        val looksLikeKeyError = event.reason.contains("api", ignoreCase = true) || event.reason.contains("key", ignoreCase = true)
        if (mode != null && !c.connected && event.code == 1007 && c.sentVadConfig && !c.vadFallbackTried && !looksLikeKeyError) {
            Log.i(TAG, "Model ${c.model} rejected setup with 1007 while VAD tuning was active; retrying once with server defaults")
            c.vadFallbackTried = true
            return reconnect(c, mode, opener)
        }
        fail(c, event.explanation.ifBlank { event.reason }.ifBlank { "Gemini closed the connection (${event.code})." })
    }

    private fun endTurn(c: Call) {
        c.speechGeneration++
        c.replying = false
        c.dropTurn = false
        c.userLine = null
        c.assistantLine = null
        c.acting = false
        refresh(c)
    }

    private fun onToolCalls(c: Call, calls: List<LiveToolCall>) {
        val transport = c.transport ?: return
        c.speechGeneration++
        val reuseInFlightScreen = calls.size == 1 && calls[0].name == "get_screen" && c.direct?.isObservingInFlight() == true
        if (!reuseInFlightScreen) c.direct?.cancelRefresh()
        c.acting = true
        for (call in calls) {
            // One by one: whether a call repeats another depends on what became of that one.
            if (c.bridge?.repeats(call) != true) addLine(
                LiveTranscriptLine.Role.TOOL,
                if (call.name == STEER_PHONE_TASK) "Updating the task: ${clip((call.args["instruction"] as? JsonPrimitive)?.content.orEmpty(), 200)}" else describe(call),
            )
            c.bridge?.handle(call)
        }
        val direct = c.direct ?: return
        c.scope.launch {
            var readScreen = false
            for (call in calls) {
                if (c.transport !== transport || !c.connected) return@launch
                // All arguments in this message were chosen on the same frame. A second action
                // cannot automatically inherit indices returned by the first.
                if (readScreen && call.name != "list_apps") {
                    transport.sendToolResponse(LiveToolResponse(call.id, call.name, kotlinx.serialization.json.buildJsonObject {
                        put("error", JsonPrimitive("Nothing done. Choose again after reviewing the latest screen."))
                    }))
                    continue
                }
                val outcome = direct.execute(call) ?: continue
                readScreen = readScreen || outcome.changesScreen
                // A session replaced meanwhile does not know this call; its model looks at the screen again.
                if (c.transport !== transport) return@launch
                // The picture first: the response is what makes the model go on.
                if (!transport.sendDirectResult(call, outcome)) {
                    direct.invalidateScreen()
                } else if (outcome.changesScreen) {
                    direct.watchScreen(idle = { c.mayUpdate(transport) }) { sendScreenUpdate(transport, it) }
                }
            }
        }
    }

    private fun Call.mayUpdate(to: LiveTransport): Boolean = transport === to && idle && lateResults.isEmpty()

    /** Adds the new screen to what Gemini knows; it does not answer that. */
    private fun sendScreenUpdate(transport: LiveTransport, update: DirectToolOutcome): Boolean {
        if (update.screenshotJpeg != null && !transport.sendImageJpeg(update.screenshotJpeg)) return false
        transport.sendClientText("[screen update] ${update.responseJson}", turnComplete = false)
        return true
    }

    /** The user starts to talk, and may have used the phone since Gemini last saw it. */
    private fun showScreenAsItIs(c: Call) {
        val transport = c.transport ?: return
        val gen = c.speechGeneration
        // Only publish while this exact speech burst is still active and Gemini is neither replying nor acting.
        c.direct?.showIfChanged(
            idle = {
                c.transport === transport && c.connected && c.greeted && c.speaking &&
                    c.speechGeneration == gen && !c.talking && !c.acting && c.lateResults.isEmpty()
            },
        ) { sendScreenUpdate(transport, it) }
    }

    /**
     * Gemini ended its work in Direct mode with a mere announcement ("Typing OpenAI."): it is told that nothing was done,
     * and goes on. True when it was. Only a few times per request, and not while the user is talking: they come first.
     */
    private fun remindOfStep(c: Call, answer: String): Boolean {
        val transport = c.transport ?: return false
        if (c.direct == null || c.speaking || c.reminders >= MAX_REMINDERS || !announcesStep(answer)) return false
        c.reminders++
        Log.w(TAG, "Gemini said \"$answer\" but called nothing; reminding it (${c.reminders})")
        transport.sendClientText(
            "[app] You said \"$answer\" but called no tool, so nothing happened on the phone after the last tool result. If the " +
                "request is not finished, make the next tool call now. If it is, say what was done.",
        )
        awaitReply(c)
        return true
    }

    // ---- while the call runs ------------------------------------------------------------------------

    private fun onMic(c: Call, pcm: ByteArray, level: Float) {
        val open = c.greeted && !_state.value.muted
        if (open) c.transport?.takeIf { it.isOpen }?.sendAudioPcm16(pcm)
        val shown = if (open && !_state.value.muted) level else 0f
        if (call === c && kotlin.math.abs(_state.value.micLevel - shown) >= MIC_LEVEL_EPSILON) {
            _state.update { if (call === c) it.copy(micLevel = shown) else it }
        }
    }

    private suspend fun tick(c: Call) {
        while (c.scope.isActive) {
            c.bridge?.tick()
            c.direct?.releaseIfIdle()
            if (c.idle) c.lateResults.removeFirstOrNull()?.let { tellLateResult(c, it) }
            val mode = c.mode
            if (mode != null && c.connected && c.replaceBy > 0) {
                val quiet = c.idle && c.direct?.busy != true
                if (quiet || now() >= c.replaceBy) reconnect(c, mode, null)
            }
            refresh(c)
            delay(TICK_MS)
        }
    }

    private fun tellLateResult(c: Call, outcome: DirectToolOutcome) {
        val transport = c.transport ?: return
        val result = if (outcome.screenshotJpeg != null && !transport.sendImageJpeg(outcome.screenshotJpeg)) {
            c.direct?.invalidateScreen()
            IMAGE_FAILED
        } else outcome.responseJson
        transport.sendClientText("[action result] $result")
        awaitReply(c)
    }

    /** Gemini was told something it answers: it counts as replying already, so that nothing else is told into the gap. */
    private fun awaitReply(c: Call) {
        c.replying = true
        c.scope.launch {
            delay(REPLY_WAIT_MS)
            if (c.audio?.isSpeaking != true && c.assistantLine == null) c.replying = false
        }
    }

    /** Re-derives what the screen shows from the call's state. */
    private fun refresh(c: Call) {
        if (call !== c) return
        val status = when {
            !c.connected || !c.greeted -> LiveStatus.CONNECTING
            c.talking -> LiveStatus.SPEAKING
            else -> LiveStatus.LISTENING
        }
        val before = _state.value.status
        _state.update {
            it.copy(
                status = status,
                connected = c.connected,
                speakerLevel = c.audio?.speakerLevel ?: 0f,
                elapsedSeconds = if (c.connectedAt == 0L) 0 else ((now() - c.connectedAt) / 1000).toInt(),
            )
        }
        if (status != before) {
            AppLog.d(LOG) { "$before → $status" }
            showNotification(_state.value)
        }
    }

    private fun showActivity(c: Call, activity: String?) {
        if (call !== c) return
        _state.update { it.copy(activity = activity) }
        showNotification(_state.value)
    }

    private fun showApproval(c: Call, question: String?) {
        if (call !== c) return
        _state.update { it.copy(pendingApproval = question) }
        showNotification(_state.value)
    }

    private fun showNotification(state: LiveUiState) = foregroundHost.updateStatus(
        when {
            state.pendingApproval != null -> "Needs your approval"
            state.activity != null -> state.activity
            state.status == LiveStatus.CONNECTING -> "Connecting…"
            state.status == LiveStatus.SPEAKING -> "Speaking"
            else -> "Listening"
        },
    )

    // ---- the end ------------------------------------------------------------------------------------

    private fun fail(c: Call, message: String) {
        if (call !== c) return
        Log.w(TAG, "call failed: $message")
        hangUp(c)
        _state.update { it.copy(status = LiveStatus.ERROR, error = message) }
    }

    /** Ends the call and frees everything it held; the transcript stays on screen until the next one. */
    private fun hangUp(c: Call) {
        if (call !== c) return
        AppLog.i(LOG) { "the call is over after ${if (c.connectedAt == 0L) 0 else (now() - c.connectedAt) / 1000} s, ${c.attempt} connections" }
        call = null
        quietly("the tools") { closeTools(c) }
        val transport = c.transport
        c.transport = null
        quietly("the connection") { transport?.close() }
        quietly("the audio") { c.audio?.stop() }
        quietly("the call service") { foregroundHost.stop() }
        c.job.cancel()
        _state.update {
            it.copy(activity = null, pendingApproval = null, micLevel = 0f, speakerLevel = 0f, connected = false, elapsedSeconds = 0)
        }
    }

    private inline fun quietly(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "closing $what failed", e)
        }
    }

    // ---- transcript ---------------------------------------------------------------------------------

    private fun addLine(role: LiveTranscriptLine.Role, text: String): String {
        val line = LiveTranscriptLine("live-${++lineCount}", role, text, now())
        _state.update { it.copy(transcript = (it.transcript + line).takeLast(MAX_LINES)) }
        return line.id
    }

    private fun lineText(id: String?): String? = _state.value.transcript.find { it.id == id }?.text

    private var lineCount = 0L

    /** Adds [piece] to the line [id], or starts one; returns its id. Pieces come with their own spaces. */
    private fun grow(id: String?, role: LiveTranscriptLine.Role, piece: String): String? {
        if (id == null || _state.value.transcript.none { it.id == id }) {
            return if (piece.isBlank()) null else addLine(role, piece.trimStart())
        }
        _state.update { s -> s.copy(transcript = s.transcript.map { if (it.id == id) it.copy(text = it.text + piece) else it }) }
        return id
    }

    /** What was said since the last hand-over, for the next delegated task; null when nothing was. */
    private fun recentContext(c: Call): String? {
        val lines = _state.value.transcript
        val fresh = lines.drop(lines.indexOfFirst { it.id == c.sharedLine } + 1)
        c.sharedLine = lines.lastOrNull()?.id
        return liveContext(fresh)
    }

    /** The chat so far and, after a reconnect, what was said in this call. */
    private suspend fun history(c: Call): String {
        val chat = try {
            c.conversationId?.let { id -> withContext(Dispatchers.IO) { chats.messages(id).first() } }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "reading the chat failed", e)
            emptyList()
        }
        val written = chat.takeLast(MAX_HISTORY).map { (if (it.role == MessageRole.USER) "User" else "Agent") to it.text }
        val spoken = _state.value.transcript.takeLast(MAX_HISTORY).mapNotNull { line ->
            when (line.role) {
                LiveTranscriptLine.Role.USER -> "User" to line.text
                LiveTranscriptLine.Role.ASSISTANT -> "You" to line.text
                LiveTranscriptLine.Role.TOOL, LiveTranscriptLine.Role.SYSTEM -> null
            }
        }
        return (written + spoken).filter { it.second.isNotBlank() }.joinToString("\n") { (who, text) -> "$who: ${clip(text, HISTORY_CHARS)}" }
    }

    private companion object {
        const val TAG = "GeminiLive"
        const val LOG = "live"
        const val TICK_MS = 50L
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val MIC_LEVEL_EPSILON = 0.015f

        /** The user counts as still talking this long after the last piece of their transcript. */
        const val SPEECH_TAIL_MS = 250L

        /** How long Gemini gets to start its answer to a late result before something else is told. */
        const val REPLY_WAIT_MS = 1_500L

        /** More than this and Gemini is not going to take the step; the user had better hear nothing more of it. */
        const val MAX_REMINDERS = 2
        const val DEFAULT_GO_AWAY_SECONDS = 5.0
        const val GO_AWAY_MARGIN_MS = 2_000L
        const val MAX_LINES = 200
        const val MAX_HISTORY = 20
        const val HISTORY_CHARS = 400
        const val LIVE_HOST = "generativelanguage.googleapis.com"
        /** Shorter server-side silence boundary (~480 ms) so Gemini begins tool calls sooner without cutting off pauses. */
        const val LIVE_VAD_SILENCE_MS = 480
        /** Sliding-window compression keeps TTFT fast while retaining ~13-15 steps and the active user request. */
        const val LIVE_COMPRESS_TRIGGER_TOKENS = "40000"
        const val LIVE_COMPRESS_TARGET_TOKENS = "20000"
        private val vadRejectedModels = Collections.synchronizedSet(HashSet<String>())

        fun now(): Long = System.currentTimeMillis()
    }
}

private val IMAGE_FAILED = kotlinx.serialization.json.buildJsonObject {
    put("error", JsonPrimitive("Image delivery failed. The action may have run. Call get_screen before continuing."))
}

/** Only release the matching tree to Gemini after the WebSocket has accepted the picture. */
internal fun LiveTransport.sendDirectResult(call: LiveToolCall, outcome: DirectToolOutcome): Boolean {
    val sent = outcome.screenshotJpeg == null || sendImageJpeg(outcome.screenshotJpeg)
    sendToolResponse(LiveToolResponse(call.id, call.name, if (sent) outcome.responseJson else IMAGE_FAILED))
    return sent
}
