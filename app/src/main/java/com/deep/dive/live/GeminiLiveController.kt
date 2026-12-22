package com.deep.dive.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.deep.dive.log.LogSetup
import com.deep.dive.log.AppLog
import com.deep.dive.log.Log
import com.deep.dive.app.AgentRunner
import com.deep.dive.app.AuthMode
import com.deep.dive.app.ModelProviders
import com.deep.dive.app.SettingsStore
import com.deep.dive.chat.ChatMessage
import com.deep.dive.chat.ChatRepository
import com.deep.dive.chat.MessageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import com.deep.dive.i18n.tr
import java.net.InetAddress
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale

/** Platform/settings dependencies of [GeminiLiveController], abstracted so controller flows run in JVM tests. */
internal interface LiveControllerEnv {
    val liveTaskMode: Flow<LiveTaskMode>
    val liveModel: Flow<String>
    val liveVoice: Flow<String>
    val authMode: Flow<AuthMode>
    val model: Flow<String>
    suspend fun geminiApiKey(): String
    suspend fun setLiveTaskMode(mode: LiveTaskMode)
    fun hasMicPermission(): Boolean
    fun stopFromLive()
    fun phoneStateSummary(): String
    suspend fun warmDns()
    suspend fun chatMessages(conversationId: Long): List<ChatMessage>
    fun createDelegatePort(): DelegateRunnerPort

    /** Tells the outcome of one of several tasks in a notification, unless the call is on screen. */
    fun announce(task: QueuedTask, outcome: String)
    fun createDirectDriver(
        scope: CoroutineScope,
        conversationId: Long?,
        onApprovalChanged: (String?) -> Unit,
        onActivity: (String?) -> Unit,
        onLateResult: (DirectToolOutcome, String?) -> Unit,
        onStop: () -> Unit,
        onSteer: (String) -> Boolean,
        tightBudget: () -> Boolean,
    ): LiveDirectDriver
}

private class AndroidLiveControllerEnv(
    context: Context,
    private val settings: SettingsStore,
    private val runner: AgentRunner,
    private val chats: ChatRepository,
    private val now: () -> Long,
) : LiveControllerEnv {
    private val appContext = context.applicationContext
    override val liveTaskMode: Flow<LiveTaskMode> get() = settings.liveTaskMode
    override val liveModel: Flow<String> get() = settings.liveModel
    override val liveVoice: Flow<String> get() = settings.liveVoice
    override val authMode: Flow<AuthMode> get() = settings.authMode
    override val model: Flow<String> get() = settings.model
    override suspend fun geminiApiKey(): String = settings.providerKey(AuthMode.GEMINI).first().trim()
    override suspend fun setLiveTaskMode(mode: LiveTaskMode) = settings.setLiveTaskMode(mode)
    override fun hasMicPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    override fun stopFromLive() = runner.stopFromLive()
    override fun phoneStateSummary(): String = LogSetup.phoneState(appContext)
    override suspend fun warmDns() {
        try { InetAddress.getAllByName(LIVE_HOST) } catch (_: Exception) { }
    }
    override suspend fun chatMessages(conversationId: Long): List<ChatMessage> = chats.messages(conversationId).first()
    override fun createDelegatePort(): DelegateRunnerPort = AgentRunnerPort(runner, chats, now)
    override fun announce(task: QueuedTask, outcome: String) {
        if (!com.deep.dive.app.AppGraph.liveScreenVisible.value) runner.announce(task.task, outcome)
    }
    override fun createDirectDriver(
        scope: CoroutineScope,
        conversationId: Long?,
        onApprovalChanged: (String?) -> Unit,
        onActivity: (String?) -> Unit,
        onLateResult: (DirectToolOutcome, String?) -> Unit,
        onStop: () -> Unit,
        onSteer: (String) -> Boolean,
        tightBudget: () -> Boolean,
    ): LiveDirectDriver = LiveDirectExecutor(
        appContext, settings, scope, conversationId,
        phoneBusy = { runner.running.value },
        onApprovalChanged = onApprovalChanged,
        onActivity = onActivity,
        onLateResult = onLateResult,
        onStop = onStop,
        onSteer = onSteer,
        tightBudget = tightBudget,
    )

    private companion object {
        const val LIVE_HOST = "generativelanguage.googleapis.com"
    }
}

/**
 * One Gemini Live voice call at a time. The user talks, Gemini answers in text on the screen (Live only generates
 * audio, so its voice is dropped and the transcript shown), and either operates the phone itself
 * ([LiveTaskMode.DIRECT], [LiveDirectExecutor]) or hands tasks to [AgentRunner] ([LiveTaskMode.DELEGATE],
 * [LiveDelegateBridge]).
 *
 * All call state belongs to [scope], whose dispatcher runs one thing at a time; the public functions only post to it.
 */
class GeminiLiveController internal constructor(
    private val env: LiveControllerEnv,
    private val transportFactory: () -> LiveTransport,
    private val audioFactory: () -> LiveAudioIO,
    private val foregroundHost: LiveForegroundHost,
    dispatcher: CoroutineDispatcher = defaultDispatcher(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
    private val vadRejectedModels: MutableSet<String> = sharedVadRejectedModels,
    private val blockingRejectedModels: MutableSet<String> = sharedBlockingRejectedModels,
) : LiveSessionController {
    constructor(
        context: Context,
        settings: SettingsStore,
        runner: AgentRunner,
        chats: ChatRepository,
        transportFactory: () -> LiveTransport,
        audioFactory: () -> LiveAudioIO,
        foregroundHost: LiveForegroundHost,
    ) : this(
        env = AndroidLiveControllerEnv(context, settings, runner, chats, System::currentTimeMillis),
        transportFactory = transportFactory,
        audioFactory = audioFactory,
        foregroundHost = foregroundHost,
    )

    private val scope = CoroutineScope(
        SupervisorJob() + dispatcher +
            CoroutineExceptionHandler { _, e ->
                Log.e(TAG, "uncaught error in the call", e)
                call?.let { fail(it, "Something went wrong in the call. Try again.") }
            },
    )

    private val _state = MutableStateFlow(LiveUiState())
    override val state: StateFlow<LiveUiState> = _state.asStateFlow()

    private val _micLevel = MutableStateFlow(0f)
    override val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    @Volatile private var call: Call? = null

    /** The backend agent's short name, for what it is doing. */
    @Volatile private var backendName = ""

    init {
        scope.launch {
            combine(
                env.liveTaskMode, env.liveModel, env.liveVoice, env.authMode, env.model,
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
        var direct: LiveDirectDriver? = null

        /** The coroutines of the current connection. */
        var connection: Job? = null
        var connected = false
        var everConnected = false
        var connectedAt = 0L
        var handle: String? = null

        /** When Gemini will end this session; it is replaced before that. 0: not announced. */
        var replaceBy = 0L

        /** When this connection was set up, and when the last audio went out over it. */
        var setUpAt = 0L
        @Volatile var lastAudioAt = 0L
        val retries = RetrySchedule()

        /** What the user wants that Gemini has not answered yet, for a session that did not hear it. */
        val request = OpenRequest()
        val tokens = TokenMinute()
        var lastPromptTokens = 0

        /** Event-driven wakeup signal for [tick] (replaces 50 ms / 200 ms perpetual polling). */
        val wakeups = Channel<Unit>(Channel.CONFLATED)
        var lowLatencyWifi = true
        var lowLatencyHoldUntil = 0L

        fun isTightBudget(nowMs: Long): Boolean {
            val minute = tokens.recent(nowMs)
            return minute >= TOKENS_TRIM || (minute > 0 && minute + lastPromptTokens >= TOKENS_PREDICTIVE_TRIM)
        }

        /** Tells Gemini that the mic is closed, once the silence after the last word is out. */
        var endOfStream: Job? = null

        /** Timeout clearing [replying] after a prompt sent by the app if Gemini stays silent. */
        var replyWait: Job? = null

        /** True once VAD tuning succeeded on this call, preventing 1007 BLOCKING rejections from blaming VAD. */
        var vadConfirmed = false

        /** True when the current connection's setup included explicit VAD tuning (for automatic 1007 fallback). */
        var sentVadConfig = false

        /** True while retrying without VAD tuning after a 1007 close; cached only once the retry connects. */
        var vadFallbackTried = false

        /** True when the current connection's setup declared Direct tools BLOCKING (for automatic 1007 fallback). */
        var sentBlockingTools = false

        /** True while retrying without BLOCKING after a 1007 close; cached only once the retry connects. */
        var blockingFallbackTried = false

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

        /** Functions called and not answered yet, and whether Gemini has spoken since the last answer. */
        var openCalls = 0
        var spokeSinceResult = false
        var turnEndedWhileActing = false

        /** The user pressed Stop: nothing more runs on the phone until they ask again, or Gemini has said it stopped. */
        var halted = false

        /** Counts presses of Stop, so that a step under way then knows it was meant. */
        var stops = 0

        /** The user is talking, as far as Gemini tells. */
        var speaking = false

        /** How often Gemini was told, since the user last spoke, that it announced a step without taking it. */
        var reminders = 0

        /** The newest transcript line when a task was last handed over; what came before is in its chat or context. */
        var sharedLine: String? = null

        /** Results of steps the user approved, waiting until nobody is talking. */
        val lateResults = ArrayDeque<DirectToolOutcome>()

        /** Something may change or be due any moment. */
        val working: Boolean
            get() = !connected || replying || acting || lateResults.isNotEmpty() || bridge?.busy == true || direct?.holdsPhone == true

        val talking: Boolean get() = replying || (audio?.let { it.isSpeaking || it.remainingPlaybackMs > 0 } == true)
        val idle: Boolean get() = connected && greeted && !talking && now() - lastHeardAt > SPEECH_TAIL_MS
    }

    // ---- LiveSessionController --------------------------------------------------------------------

    override fun start(conversationId: Long?) {
        scope.launch {
            if (call != null) return@launch
            AppLog.section(LOG) { "☎ Live call, conversation ${conversationId ?: "none"}\n${env.phoneStateSummary()}" }
            val c = Call(conversationId)
            call = c
            _state.update {
                it.copy(
                    status = LiveStatus.CONNECTING, error = null, transcript = emptyList(), activity = null,
                    pendingApproval = null, acting = false, queue = emptyList(), elapsedSeconds = 0, connectedAtMs = 0L, connected = false,
                )
            }
            _micLevel.value = 0f
            c.scope.launch { dial(c) }
        }
    }

    override fun stop() {
        AppLog.i(LOG) { "hanging up" }
        scope.launch {
            call?.let {
                it.bridge?.stopFromUi() // Hanging up also ends what waits in line.
                // Also a task handed over before the call switched to Direct mode. One whose connection drops goes on.
                env.stopFromLive()
                hangUp(it)
            }
            _state.update { it.copy(status = LiveStatus.IDLE, error = null) }
        }
    }

    override fun setMuted(muted: Boolean) {
        AppLog.i(LOG) { "muted=$muted" }
        val changed = _state.value.muted != muted
        _state.update { it.copy(muted = muted) }
        if (muted) _micLevel.value = 0f
        if (!changed) return
        scope.launch {
            val c = call ?: return@launch
            val nowMuted = _state.value.muted
            c.audio?.setMuted(nowMuted)
            c.endOfStream?.cancel()
            c.endOfStream = null
            if (nowMuted) {
                val transport = c.transport
                c.endOfStream = c.scope.launch {
                    delay(MUTE_TAIL_MS)
                    if (c.transport === transport && transport?.isOpen == true && _state.value.muted) {
                        transport.sendAudioStreamEnd()
                    }
                }
            }
            syncLowLatency(c)
            wake(c)
        }
    }

    override fun toggleMute() = setMuted(!_state.value.muted)

    override fun interrupt() {
        AppLog.i(LOG) { "the user interrupts the answer" }
        scope.launch {
            val c = call ?: return@launch
            // Only a turn still arriving has a rest to drop; otherwise this would swallow the next one.
            val wasReplying = c.replying
            c.dropTurn = wasReplying
            c.replying = false
            c.replyWait?.cancel()
            c.replyWait = null
            c.assistantLine = null
            if (wasReplying && c.openCalls == 0) {
                c.request.done()
                c.direct?.handBack()
            }
            c.audio?.flushPlayback()
            refresh(c)
            wake(c)
        }
    }

    override fun stopTask() {
        AppLog.i(LOG) { "the user stops the task" }
        scope.launch {
            val c = call ?: return@launch
            val direct = c.direct
            val directWorks = direct != null && (c.acting || c.openCalls > 0 || direct.busy)
            if (c.bridge?.stopFromUi() != true && !directWorks) return@launch
            // Nothing of it may come back after a reconnect.
            c.request.done()
            c.lateResults.clear()
            c.halted = true
            if (directWorks) {
                c.stops++
                // An open call gets its answer in onToolCalls, once the step has ended.
                val answersCall = c.openCalls > 0
                direct.stopNow()
                c.acting = false
                direct.handBack()
                if (!answersCall && c.transport?.sendClientText("[app] $STOPPED_BY_USER") == true) awaitReply(c)
            } else {
                // Not to be answered, so the user sees it here.
                c.transport?.sendClientText("[app] $STOPPED_BY_USER", turnComplete = false)
                addLine(LiveTranscriptLine.Role.SYSTEM, tr("Stopped", "중단했어요"))
            }
            c.assistantLine = null
            refresh(c)
            wake(c)
        }
    }

    override fun removeQueued(number: Int) {
        scope.launch {
            val c = call ?: return@launch
            if (c.bridge?.removeQueued(number) == true) wake(c)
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
            c.halted = false
            c.direct?.onUserHeard(said, typed = true)
            c.request.heard(" $said", now())
            c.lowLatencyHoldUntil = now() + REPLY_WAIT_MS
            syncLowLatency(c)
            c.transport?.sendClientText(said, turnComplete = true)
            wake(c)
        }
    }

    override fun answerApproval(approved: Boolean) {
        AppLog.i(LOG) { "answered on the screen: approved=$approved" }
        scope.launch {
            val c = call ?: return@launch
            if (c.direct?.answerApproval(approved) != true) c.bridge?.answerApprovalFromUi(approved)
        }
    }

    override fun answerQuestion(text: String) {
        scope.launch {
            AppLog.i(LOG) { "a question answered on the screen" }
            call?.bridge?.answerApprovalFromUi(approved = true, text = text)
        }
    }

    /** Saved as the user's choice; a call in progress follows it through the settings flow. */
    override fun setTaskMode(mode: LiveTaskMode) {
        scope.launch {
            try {
                env.setLiveTaskMode(mode)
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
            if (!env.hasMicPermission()) {
                return fail(c, "Allow microphone access to talk with Gemini Live.")
            }
            // Start the foreground mic service immediately while deep-dive is on screen (before async key/settings I/O)
            // so minimizing right after tapping Start never hits BackgroundServiceStartNotAllowedException.
            foregroundHost.start(onHangUp = { stop() })
            foregroundHost.updateStatus("Connecting…")
            // Warm DNS and fetch API key, model, mode, voice, and history in one parallel fan-out.
            c.scope.launch(ioDispatcher) { env.warmDns() }
            val (apiKey, model, initialMode, initialVoice, initialHistory) = coroutineScope {
                val keyJob = async(ioDispatcher) { env.geminiApiKey() }
                val modelJob = async { env.liveModel.first() }
                val modeJob = async { env.liveTaskMode.first() }
                val voiceJob = async { env.liveVoice.first() }
                val historyJob = async { history(c) }
                DialSetup(keyJob.await(), modelJob.await(), modeJob.await(), voiceJob.await(), historyJob.await())
            }
            c.apiKey = apiKey
            if (c.apiKey.isEmpty()) return fail(c, "Add your Gemini API key in Settings to use Gemini Live.")
            c.model = model
            val audio = audioFactory()
            c.audio = audio
            audio.setMuted(_state.value.muted)
            // Open AudioRecord concurrently on ioDispatcher while the TLS/WebSocket handshake dials Gemini Live.
            c.scope.launch(ioDispatcher) {
                try {
                    audio.start(
                        onMicPcm16k = { pcm, level -> onMic(c, pcm, level) },
                        onAudioError = { message -> scope.launch { if (call === c) fail(c, message) } },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "opening call audio failed", e)
                    scope.launch { if (call === c) fail(c, e.message ?: "Couldn't open the microphone for the call.") }
                }
            }
            // Re-check latest task mode in case user toggled while key loaded.
            val latestMode = env.liveTaskMode.first()
            connect(c, latestMode, opener = null, preloadedVoice = initialVoice, preloadedHistory = if (latestMode == initialMode) initialHistory else null)
            c.scope.launch { tick(c) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "starting the call failed", e)
            fail(c, e.message ?: "Couldn't start the call.")
        }
    }

    private data class DialSetup(
        val apiKey: String,
        val model: String,
        val mode: LiveTaskMode,
        val voice: String,
        val history: String,
    )

    /** Opens a (new) connection for [mode]. [opener] is sent once it is up, for Gemini to answer. */
    private suspend fun connect(
        c: Call,
        mode: LiveTaskMode,
        opener: String?,
        preloadedVoice: String? = null,
        preloadedHistory: String? = null,
    ) {
        val attempt = ++c.attempt
        AppLog.i(LOG) { "connecting, attempt $attempt, mode $mode" }
        c.mode = mode
        c.connection?.cancel()
        c.endOfStream?.cancel()
        c.endOfStream = null
        c.replyWait?.cancel()
        c.replyWait = null
        c.direct?.invalidateScreen()
        c.transport?.close()
        c.connected = false
        c.greeted = false
        c.replying = false
        c.dropTurn = false
        c.speaking = false
        c.openCalls = 0
        c.spokeSinceResult = false
        c.turnEndedWhileActing = false
        c.replaceBy = 0
        c.sentVadConfig = false
        c.sentBlockingTools = false
        c.pendingOpener = opener
        // Nothing may reach the old one during the reads below.
        c.transport = null
        refresh(c)

        val (voice, history) = if (preloadedVoice != null && preloadedHistory != null) {
            preloadedVoice to preloadedHistory
        } else {
            coroutineScope {
                val voiceJob = async { preloadedVoice ?: env.liveVoice.first() }
                // Resumed sessions keep context on Gemini; skip redundant chat.db history reads/tokens when resuming.
                val historyJob = async {
                    if (c.handle != null) "" else preloadedHistory ?: history(c)
                }
                voiceJob.await() to historyJob.await()
            }
        }
        // From here to the dialing nothing suspends, so an attempt that is still the newest stays it.
        if (c.attempt != attempt || call !== c) return
        val thinking = isThinkingLiveModel(c.model)
        prepareTools(c, mode, asyncTools = !thinking)
        val now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy, h:mm a", Locale.US))
        val vadSilenceMs = if (c.vadFallbackTried || c.model in vadRejectedModels) null else LIVE_VAD_SILENCE_MS
        val blockingTools = mode == LiveTaskMode.DIRECT && !thinking &&
            !c.blockingFallbackTried && c.model !in blockingRejectedModels
        c.sentVadConfig = vadSilenceMs != null
        c.sentBlockingTools = blockingTools
        val config = LiveSetupConfig(
            model = c.model,
            voiceName = voice,
            systemInstruction = when (mode) {
                LiveTaskMode.DELEGATE -> buildDelegateInstructions(_state.value.backendLabel, now, history)
                LiveTaskMode.DIRECT -> buildDirectInstructions(now, history)
            },
            tools = when (mode) {
                LiveTaskMode.DELEGATE -> delegateToolDeclarations(nonBlocking = !thinking)
                LiveTaskMode.DIRECT -> directToolDeclarations(blocking = blockingTools)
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
            delay(if (c.everConnected) RECONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS)
            if (c.connected) return@launch
            val slow = "Couldn't connect the call; the connection is too slow or down. Try again."
            if (c.everConnected) onClosed(c, LiveServerEvent.Closed(1006, "no answer", slow)) else fail(c, slow)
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
        // Close the old mode's bridge/driver immediately instead of leaving it active while the new session reads settings.
        closeTools(c)
        // Other tools and instructions: a fresh session, told what was said so far.
        c.handle = null
        c.request.done()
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
                env.createDelegatePort(),
                c.conversationId,
                asyncTools,
                respond = { c.transport?.sendToolResponse(it) },
                tell = { c.transport?.sendClientText(it) },
                isIdle = { c.idle },
                lastHeardAt = { c.lastHeardAt },
                onActivity = { activity -> showActivity(c, activity) },
                onApprovalChanged = { question -> showApproval(c, question) },
                now = now,
                backendName = { backendName },
                recentContext = { recentContext(c) },
                onConversation = { c.conversationId = it },
                onResult = { line -> if (call === c) addLine(LiveTranscriptLine.Role.TOOL, line) },
                onQueue = { waiting -> if (call === c) _state.update { it.copy(queue = waiting) } },
                onOneOfMany = { task, outcome -> env.announce(task, outcome) },
                tryRespond = { c.transport?.sendToolResponse(it) == true },
                tryTell = { text ->
                    val ok = c.transport?.sendClientText(text) == true
                    if (ok) awaitReply(c)
                    ok
                },
            ).also { bridge -> bridge.attachObserver(c.scope) { wake(c) } }
            LiveTaskMode.DIRECT -> c.direct = env.createDirectDriver(
                scope = c.scope,
                conversationId = c.conversationId,
                onApprovalChanged = { question -> showApproval(c, question) },
                onActivity = { activity -> showActivity(c, activity) },
                onLateResult = { outcome, note ->
                    note?.let { c.request.did(it, now()) }
                    c.lateResults += outcome
                    wake(c)
                },
                onStop = { stop() },
                onSteer = { text ->
                    sendText(text)
                    true
                },
                tightBudget = { c.isTightBudget(now()) },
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
                val wasReplying = c.replying
                val wasGreeted = c.greeted
                c.greeted = true
                c.replying = true
                c.speaking = false
                c.replyWait?.cancel()
                c.replyWait = null
                if (c.openCalls == 0) c.spokeSinceResult = true
                c.direct?.onAssistantSpoke()
                if (!wasReplying || !wasGreeted) {
                    refresh(c)
                    wake(c)
                }
            }
            is LiveServerEvent.UserVoice -> {
                c.speaking = event.speaking
                c.speechGeneration++
                if (event.speaking) {
                    c.halted = false
                    showScreenAsItIs(c)
                } else if (c.direct?.isObservingInFlight() != true) {
                    // Let an in-flight screenshot finish so get_screen can reuse it without hitting 333 ms cooldown.
                    c.direct?.cancelRefresh()
                }
            }
            is LiveServerEvent.InputTranscript -> {
                if (event.text.isNotBlank()) {
                    c.lastHeardAt = now()
                    c.halted = false
                }
                c.reminders = 0
                c.direct?.onUserHeard(event.text)
                c.request.heard(event.text, c.lastHeardAt)
                c.userLine = grow(c.userLine, LiveTranscriptLine.Role.USER, event.text)
            }
            is LiveServerEvent.OutputTranscript -> if (!c.dropTurn) {
                c.replyWait?.cancel()
                c.replyWait = null
                c.spokeSinceResult = true
                c.assistantLine = grow(c.assistantLine, LiveTranscriptLine.Role.ASSISTANT, event.text)
            }
            is LiveServerEvent.ThoughtDelta -> Unit
            LiveServerEvent.Interrupted -> {
                c.audio?.flushPlayback()
                val open = c.openCalls
                endTurn(c)
                if (open == 0) {
                    c.request.done()
                    c.direct?.handBack()
                }
            }
            LiveServerEvent.TurnComplete -> {
                val open = c.openCalls
                val spoke = c.spokeSinceResult
                val dropped = c.dropTurn
                val answer = lineText(c.assistantLine)
                val stopped = c.halted
                // It has answered the Stop; what it calls from here on is for something new.
                if (answer != null && c.direct != null) c.halted = false
                c.speaking = false
                endTurn(c)
                if (open == 0) {
                    when {
                        dropped -> {
                            c.request.done()
                            c.direct?.handBack()
                        }
                        answer != null -> if (stopped || !remindOfStep(c, answer)) {
                            c.request.done()
                            c.direct?.handBack()
                        }
                        spoke -> {
                            c.request.done()
                            c.direct?.handBack()
                        }
                    }
                } else {
                    c.turnEndedWhileActing = true
                }
            }
            is LiveServerEvent.Usage -> onUsage(c, event)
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
                wake(c)
            }
            is LiveServerEvent.Closed -> onClosed(c, event)
        }
    }

    private fun onConnected(c: Call, opener: String?) {
        AppLog.i(LOG) { "the session is set up; the user can talk" }
        c.connected = true
        c.everConnected = true
        c.setUpAt = now()
        c.lastAudioAt = c.setUpAt
        c.retries.connected(c.setUpAt)
        c.greeted = true // No greeting: the user can talk at once.
        c.pendingOpener = null
        // Cache setup rejections only after a fallback retry actually succeeded on this model.
        if (c.sentVadConfig) c.vadConfirmed = true
        if (c.vadFallbackTried && !c.sentVadConfig) vadRejectedModels.add(c.model)
        if (c.blockingFallbackTried && !c.sentBlockingTools) blockingRejectedModels.add(c.model)
        if (c.connectedAt == 0L) c.connectedAt = now()
        refresh(c)
        syncLowLatency(c)
        wake(c)
        if (opener != null) c.transport?.sendClientText(opener, turnComplete = true) else resumeRequest(c)
    }

    /** Tells a new connection what the user still waits for; see [OpenRequest]. */
    private fun resumeRequest(c: Call) {
        val transport = c.transport ?: return
        if (c.direct?.busy != true && c.request.note(now(), direct = c.direct != null) == null) return
        c.scope.launch {
            // A step that was under way when the connection broke belongs in the note.
            withTimeoutOrNull(STEP_WAIT_MS) { while (c.direct?.busy == true) delay(TICK_MS) }
            // A task already handed over goes on by itself, and its result is told when it comes.
            if (c.transport !== transport || !c.connected || c.bridge?.busy == true) return@launch
            val note = c.request.note(now(), direct = c.direct != null) ?: return@launch
            // Already captured in the recovery note; drop duplicate stale pre-reconnect lateResults.
            c.lateResults.clear()
            // The user talks again: Gemini gets to know it, but answers them.
            val spoken = c.speaking || c.talking || c.acting || c.lastHeardAt > c.setUpAt
            if (transport.sendClientText(note, turnComplete = !spoken) && !spoken) awaitReply(c)
        }
    }

    private fun onClosed(c: Call, event: LiveServerEvent.Closed) {
        Log.w(TAG, "Gemini Live closed (${event.code} ${event.reason})")
        val mode = c.mode
        val opener = c.pendingOpener
        val fatal = GeminiLiveClient.isFatal(event.code, event.reason)
        val announced = c.connected && c.replaceBy > 0 && !fatal
        // Handle a stale resumption handle BEFORE blaming VAD/blocking setup.
        val staleHandle = !c.connected && c.everConnected && c.handle != null &&
            !fatal && !GeminiLiveClient.isUnreachable(event.code, event.reason)
        if (mode != null && (announced || staleHandle)) {
            if (staleHandle) c.handle = null
            return reconnect(c, mode, opener)
        }
        // If a Live model rejects explicit VAD or BLOCKING setup with 1007 (not a fatal/key error),
        // retry once without each in turn and blacklist only what that fallback proved rejected.
        val looksLikeKeyError = event.reason.contains("api", ignoreCase = true) || event.reason.contains("key", ignoreCase = true)
        if (mode != null && !c.connected && event.code == 1007 && !fatal && !looksLikeKeyError) {
            val blamesBlocking = (event.reason.contains("blocking", ignoreCase = true) || event.reason.contains("behavior", ignoreCase = true)) &&
                !event.reason.contains("activity", ignoreCase = true) && !event.reason.contains("vad", ignoreCase = true)
            if (c.sentBlockingTools && !c.blockingFallbackTried && (c.vadConfirmed || blamesBlocking)) {
                Log.i(TAG, "Model ${c.model} rejected setup with 1007 while BLOCKING tools were active; retrying without BLOCKING")
                c.blockingFallbackTried = true
                return reconnect(c, mode, opener)
            }
            if (c.sentVadConfig && !c.vadFallbackTried) {
                Log.i(TAG, "Model ${c.model} rejected setup with 1007 while VAD tuning was active; retrying without VAD")
                c.vadFallbackTried = true
                return reconnect(c, mode, opener)
            }
            if (c.sentBlockingTools && !c.blockingFallbackTried) {
                Log.i(TAG, "Model ${c.model} rejected setup with 1007 while BLOCKING tools were active; retrying without BLOCKING")
                c.blockingFallbackTried = true
                return reconnect(c, mode, opener)
            }
        }
        if (mode != null && c.everConnected && GeminiLiveClient.isTemporary(event.code, event.reason)) {
            val wait = c.retries.next(now())
            if (wait != null) return retry(c, mode, opener, wait)
        }
        fail(c, event.explanation.ifBlank { event.reason }.ifBlank { "Gemini closed the connection (${event.code})." })
    }

    /** The connection broke under the call: the same session goes on over a new one in [wait] ms. */
    private fun retry(c: Call, mode: LiveTaskMode, opener: String?, wait: Long) {
        Log.i(TAG, "dialing again in $wait ms")
        val attempt = c.attempt
        val old = c.connection
        c.endOfStream?.cancel()
        c.endOfStream = null
        c.transport?.close()
        c.transport = null
        c.connected = false
        c.speaking = false
        c.openCalls = 0
        c.spokeSinceResult = false
        c.audio?.flushPlayback()
        endTurn(c)
        // The session that is resumed may be from before the call that started the task.
        c.bridge?.onSessionReplaced()
        c.scope.launch {
            delay(wait)
            // A mode switch may have dialed meanwhile.
            if (call === c && c.attempt == attempt) reconnect(c, mode, opener)
        }
        old?.cancel()
    }

    private fun onUsage(c: Call, usage: LiveServerEvent.Usage) {
        val nowMs = now()
        c.lastPromptTokens = usage.promptTokens
        val minute = c.tokens.add(nowMs, usage.totalTokens)
        val trim = if (c.isTightBudget(nowMs)) " (trimming screens)" else ""
        val text = { "tokens: ${usage.promptTokens} read, ${usage.responseTokens} written; $minute in the last minute$trim" }
        if (minute >= TOKENS_WARN) AppLog.w(LOG, text = text) else AppLog.d(LOG, text = text)
    }

    private fun endTurn(c: Call) {
        c.speechGeneration++
        c.replying = false
        c.replyWait?.cancel()
        c.replyWait = null
        c.dropTurn = false
        c.userLine = null
        c.assistantLine = null
        c.acting = false
        c.spokeSinceResult = false
        c.lowLatencyHoldUntil = 0L
        refresh(c)
        syncLowLatency(c)
        wake(c)
    }

    private fun onToolCalls(c: Call, calls: List<LiveToolCall>) {
        val transport = c.transport ?: return
        c.speechGeneration++
        val reuseInFlightScreen = calls.size == 1 && calls[0].name == "get_screen" && c.direct?.isObservingInFlight() == true
        if (!reuseInFlightScreen) c.direct?.cancelRefresh()
        c.acting = !c.halted
        c.turnEndedWhileActing = false
        syncLowLatency(c, forceActive = true)
        c.assistantLine = null
        c.openCalls += calls.size
        c.spokeSinceResult = false
        var allRepeated = calls.isNotEmpty()
        for (call in calls) {
            if (c.bridge != null && c.halted) {
                refuseStopped(c, transport, call)
                continue
            }
            // One by one: whether a call repeats another depends on what became of that one.
            val repeated = c.bridge?.repeats(call) == true
            if (!repeated) {
                allRepeated = false
                if (!c.halted) addLine(
                    LiveTranscriptLine.Role.TOOL,
                    if (call.name == STEER_PHONE_TASK || c.bridge?.followsUp(call) == true) {
                        val update = call.args[if (call.name == STEER_PHONE_TASK) "instruction" else "task"]
                        "Updating the task: ${clip((update as? JsonPrimitive)?.content.orEmpty(), 200)}"
                    } else describe(call),
                )
            }
            c.bridge?.handle(call)
        }
        val direct = c.direct
        if (direct == null) {
            c.openCalls = 0 // The bridge has answered.
            if (allRepeated) c.acting = false // SILENT repeat responses produce no TurnComplete.
            wake(c)
            return
        }
        refresh(c)
        val stopsBefore = c.stops
        val expectedScreenVersion = direct.currentScreenVersion()
        c.scope.launch {
            var readScreen = false
            for (call in calls) {
                if (c.transport !== transport || !c.connected) return@launch
                fun stopped() = c.halted || c.stops != stopsBefore
                if (stopped()) {
                    refuseStopped(c, transport, call)
                    continue
                }
                // All arguments in this message were chosen on the same frame. A second action
                // cannot automatically inherit indices returned by the first.
                if (readScreen && call.name != "list_apps") {
                    transport.sendToolResponse(LiveToolResponse(call.id, call.name, kotlinx.serialization.json.buildJsonObject {
                        put("error", JsonPrimitive("Nothing done. Choose again after reviewing the latest screen."))
                    }))
                    c.answeredCall(transport)
                    continue
                }
                val outcome = direct.execute(call, expectedScreenVersion)
                if (stopped()) {
                    refuseStopped(c, transport, call)
                    continue
                }
                if (outcome == null) {
                    c.answeredCall(transport)
                    continue
                }
                // Before the check below: a step whose result nobody takes any more was still done.
                stepNote(call, outcome)?.let { c.request.did(it, now()) }
                readScreen = readScreen || outcome.changesScreen
                // A session replaced meanwhile does not know this call; its model looks at the screen again.
                if (c.transport !== transport) return@launch
                c.answeredCall(transport)
                // The picture first: the response is what makes the model go on.
                if (!transport.sendDirectResult(call, outcome)) {
                    direct.invalidateScreen()
                } else if (outcome.changesScreen) {
                    direct.watchScreen(idle = { c.mayUpdate(transport) }, acting = { c.acting }) { sendScreenUpdate(transport, it) }
                }
                wake(c)
            }
        }
    }

    /** Gemini waits for an answer to every call, so a stopped one gets one too. */
    private fun refuseStopped(c: Call, transport: LiveTransport, call: LiveToolCall) {
        if (c.transport !== transport) return
        transport.sendToolResponse(LiveToolResponse(call.id, call.name, buildJsonObject { put("error", JsonPrimitive(STOPPED_BY_USER)) }))
        c.answeredCall(transport)
        c.direct?.invalidateScreen()
        c.direct?.handBack()
        wake(c)
    }

    private fun Call.answeredCall(over: LiveTransport) {
        if (transport !== over) return
        openCalls = (openCalls - 1).coerceAtLeast(0)
        spokeSinceResult = false
        assistantLine = null
        if (openCalls == 0 && turnEndedWhileActing) {
            turnEndedWhileActing = false
            request.done()
            direct?.handBack()
        }
    }

    private fun Call.mayUpdate(to: LiveTransport): Boolean = transport === to && idle && lateResults.isEmpty()

    /** Adds the new screen to what Gemini knows; it does not answer that. */
    private fun sendScreenUpdate(transport: LiveTransport, update: DirectToolOutcome): Boolean {
        if (update.screenshotJpeg != null && !transport.sendImageJpeg(update.screenshotJpeg)) return false
        return transport.sendClientText("[screen update] ${update.responseJson}", turnComplete = false)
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
        val sent = transport.sendClientText(
            "[app] You said \"$answer\" but called no tool, so nothing happened on the phone after the last tool result. If the " +
                "request is not finished, make the next tool call now. If it is, say what was done.",
        )
        if (!sent) return false
        awaitReply(c)
        return true
    }

    // ---- while the call runs ------------------------------------------------------------------------

    private fun onMic(c: Call, pcm: ByteArray, level: Float) {
        if (!c.greeted) return
        val muted = _state.value.muted
        c.transport?.takeIf { it.isOpen }?.let {
            // Once muted, nothing of the room goes out, only the silence that ends the last sentence.
            val out = when {
                !muted -> pcm
                pcm.size == ZERO_SILENCE.size -> ZERO_SILENCE
                else -> ByteArray(pcm.size)
            }
            it.sendAudioPcm16(out)
            c.lastAudioAt = now()
        }
        val shown = if (muted) 0f else level
        if (call === c && kotlin.math.abs(_micLevel.value - shown) >= MIC_LEVEL_EPSILON) _micLevel.value = shown
    }

    private fun wake(c: Call) {
        c.wakeups.trySend(Unit)
    }

    private fun syncLowLatency(c: Call, forceActive: Boolean = false) {
        val want = forceActive || !_state.value.muted || c.working || now() < c.lowLatencyHoldUntil
        if (want == c.lowLatencyWifi) return
        c.lowLatencyWifi = want
        foregroundHost.setLowLatency(want)
    }

    private suspend fun tick(c: Call) {
        while (c.scope.isActive) {
            c.bridge?.tick()
            c.direct?.releaseIfIdle()
            if (c.idle) {
                val late = c.lateResults.firstOrNull()
                if (late != null && tellLateResult(c, late)) c.lateResults.removeFirst()
            }
            val mode = c.mode
            if (mode != null && c.connected && c.replaceBy > 0) {
                val quiet = c.idle && c.direct?.busy != true
                if (quiet || now() >= c.replaceBy) reconnect(c, mode, null)
            }
            keepAlive(c)
            refresh(c)
            syncLowLatency(c)
            val waitMs = nextTickWaitMs(c)
            if (waitMs != null) {
                withTimeoutOrNull(waitMs) { c.wakeups.receive() }
            } else {
                c.wakeups.receive()
            }
        }
    }

    /** Computes the exact next deadline for [tick] so idle calls sleep until keepAlive instead of waking at 5 Hz. */
    private fun nextTickWaitMs(c: Call): Long? {
        val t = now()
        var minWait = Long.MAX_VALUE
        fun consider(ms: Long) {
            val d = ms.coerceAtLeast(1L)
            if (d < minWait) minWait = d
        }
        if (c.connected) consider(KEEP_ALIVE_MS - (t - c.lastAudioAt))
        if (c.lowLatencyHoldUntil > t) consider(c.lowLatencyHoldUntil - t)
        val remPlay = c.audio?.remainingPlaybackMs ?: 0L
        if (remPlay > 0L) consider(remPlay)
        c.direct?.idleReleaseRemainingMs(t)?.let { consider(it) }
        val hasGoAway = c.connected && c.replaceBy > 0
        if (hasGoAway) consider(c.replaceBy - t)
        if (c.lateResults.isNotEmpty() || hasGoAway) {
            if (c.connected && c.greeted && !c.talking) {
                val speechTail = SPEECH_TAIL_MS + 1L - (t - c.lastHeardAt)
                if (speechTail > 0L) consider(speechTail) else consider(TICK_MS)
            }
        }
        val bridge = c.bridge
        if (bridge != null && bridge.busy) {
            val flushDelay = bridge.nextFlushDelayMs()
            if (flushDelay != null) {
                val speechTail = SPEECH_TAIL_MS + 1L - (t - c.lastHeardAt)
                consider(maxOf(flushDelay, speechTail.coerceAtLeast(0L)))
            }
            consider(if (bridge.isPushObserved) DELEGATE_SAFETY_TICK_MS else TICK_MS)
        }
        return if (minWait == Long.MAX_VALUE) null else minWait
    }

    /** Gemini ends a session it hears nothing from for two minutes, as on a muted call: a moment of silence will do. */
    private fun keepAlive(c: Call) {
        if (!c.connected || now() - c.lastAudioAt < KEEP_ALIVE_MS) return
        val transport = c.transport?.takeIf { it.isOpen } ?: return
        c.lastAudioAt = now()
        transport.sendAudioPcm16(ZERO_SILENCE)
        if (_state.value.muted) transport.sendAudioStreamEnd()
    }

    private fun tellLateResult(c: Call, outcome: DirectToolOutcome): Boolean {
        val transport = c.transport ?: return false
        val result = if (outcome.screenshotJpeg != null && !transport.sendImageJpeg(outcome.screenshotJpeg)) {
            c.direct?.invalidateScreen()
            IMAGE_FAILED
        } else outcome.responseJson
        val sent = transport.sendClientText("[action result] $result")
        if (sent) awaitReply(c)
        return sent
    }

    /** Gemini was told something it answers: it counts as replying already, so that nothing else is told into the gap. */
    private fun awaitReply(c: Call) {
        c.replying = true
        c.replyWait?.cancel()
        c.replyWait = c.scope.launch {
            delay(REPLY_WAIT_MS)
            if (c.audio?.isSpeaking != true && c.assistantLine == null) {
                c.replying = false
                refresh(c)
                syncLowLatency(c)
                wake(c)
            }
        }
    }

    /** Re-derives what the screen shows from the call's state (no 1 Hz timer churn). */
    private fun refresh(c: Call) {
        if (call !== c) return
        val status = when {
            !c.connected || !c.greeted -> LiveStatus.CONNECTING
            c.talking -> LiveStatus.SPEAKING
            else -> LiveStatus.LISTENING
        }
        val cur = _state.value
        val acting = c.direct != null && c.acting
        if (cur.status == status && cur.connected == c.connected && cur.connectedAtMs == c.connectedAt && cur.acting == acting) return
        val before = cur.status
        _state.update {
            it.copy(
                status = status,
                connected = c.connected,
                connectedAtMs = c.connectedAt,
                acting = acting,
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
        val asked = c.bridge?.approval?.takeIf { question != null }
        _state.update {
            it.copy(
                pendingApproval = question,
                approvalKind = asked?.kind ?: DelegateApproval.Kind.CONFIRM,
                approvalOptions = asked?.options.orEmpty(),
            )
        }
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

    /** Stops any active call and cancels the controller's background collectors (for JVM tests). */
    internal fun shutdown() {
        call?.let { hangUp(it) }
        scope.cancel()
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
            it.copy(activity = null, acting = false, pendingApproval = null, queue = emptyList(), connected = false, elapsedSeconds = 0, connectedAtMs = 0L)
        }
        _micLevel.value = 0f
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
        if (id == null) return if (piece.isBlank()) null else addLine(role, piece.trimStart())
        val current = _state.value.transcript
        val exists = current.lastOrNull()?.id == id || current.indexOfLast { it.id == id } >= 0
        if (!exists) return if (piece.isBlank()) null else addLine(role, piece.trimStart())
        _state.update { s ->
            val list = s.transcript
            val at = if (list.lastOrNull()?.id == id) list.lastIndex else list.indexOfLast { it.id == id }
            if (at < 0) s else s.copy(
                transcript = list.toMutableList().apply { this[at] = this[at].copy(text = this[at].text + piece) },
            )
        }
        return id
    }

    /** What was said since the last hand-over, for the next delegated task; null when nothing was. */
    private fun recentContext(c: Call): String? {
        val lines = _state.value.transcript
        val fresh = lines.drop(lines.indexOfFirst { it.id == c.sharedLine } + 1)
        c.sharedLine = lines.lastOrNull()?.id
        return liveContext(fresh)
    }

    /** The chat so far and, after a reconnect, what was said in this call (deduplicated and capped for 65K TPM). */
    private suspend fun history(c: Call): String {
        val chat = try {
            c.conversationId?.let { id -> withContext(ioDispatcher) { env.chatMessages(id) } }.orEmpty()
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
        val formatted = ArrayList<String>(MAX_HISTORY)
        var prevClipped: String? = null
        for ((who, raw) in (written + spoken)) {
            if (raw.isBlank()) continue
            val clipped = clip(raw, HISTORY_CHARS)
            if (clipped == prevClipped) continue
            prevClipped = clipped
            formatted += "$who: $clipped"
        }
        val recent = formatted.takeLast(MAX_HISTORY)
        if (recent.isEmpty()) return ""
        val kept = ArrayDeque<String>(recent.size)
        var total = 0
        for (i in recent.lastIndex downTo 0) {
            val line = recent[i]
            val add = line.length + if (kept.isEmpty()) 0 else 1
            if (total + add > MAX_HISTORY_TOTAL_CHARS) {
                if (kept.isEmpty()) kept.addFirst(line.take(MAX_HISTORY_TOTAL_CHARS))
                break
            }
            kept.addFirst(line)
            total += add
        }
        return kept.joinToString("\n")
    }

    internal companion object {
        const val TAG = "GeminiLive"
        const val LOG = "live"
        const val TICK_MS = 50L
        /** Safety fallback poll for overlay dock approvals while a push-backed delegate run is active. */
        const val DELEGATE_SAFETY_TICK_MS = 400L

        /** While the call only listens: for the clock on screen, and a result that just came in. */
        const val IDLE_TICK_MS = 200L
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val RECONNECT_TIMEOUT_MS = 8_000L

        /** How long a step under way is waited for before a new connection is told what was done. */
        const val STEP_WAIT_MS = 10_000L

        /** A little over the silence tail the audio engine sends when muted (600 ms > 480 ms VAD silence). */
        const val MUTE_TAIL_MS = 700L

        /** Well within the 120 s after which Gemini closes a silent session. */
        const val KEEP_ALIVE_MS = 45_000L
        const val SILENCE_BYTES = 1_280
        private val ZERO_SILENCE = ByteArray(SILENCE_BYTES)

        /** What Gemini is told when the user presses Stop. */
        const val STOPPED_BY_USER =
            "The user pressed Stop. The request is cancelled: do nothing more for it and call no tool. Say \"Stopped\" and wait for the user."

        /** Of the free tier's 65K a minute: trim proactively before the next turn exceeds 45K or once minute hits 30K. */
        const val TOKENS_TRIM = 30_000
        const val TOKENS_PREDICTIVE_TRIM = 45_000
        const val TOKENS_WARN = 50_000
        const val MIC_LEVEL_EPSILON = 0.015f

        /** The user counts as still talking this long after the last piece of their transcript. */
        const val SPEECH_TAIL_MS = 250L

        /** How long Gemini gets to start its answer to a late result or prompt before another note/GoAway interrupts. */
        const val REPLY_WAIT_MS = 4_000L

        /** More than this and Gemini is not going to take the step; the user had better hear nothing more of it. */
        const val MAX_REMINDERS = 2
        const val DEFAULT_GO_AWAY_SECONDS = 5.0
        const val GO_AWAY_MARGIN_MS = 2_000L
        const val MAX_LINES = 200
        const val MAX_HISTORY = 8
        const val HISTORY_CHARS = 300
        const val MAX_HISTORY_TOTAL_CHARS = 2_000
        /** Shorter server-side silence boundary (~480 ms) so Gemini begins tool calls sooner without cutting off pauses. */
        const val LIVE_VAD_SILENCE_MS = 480
        /** Sliding-window compression keeps 4-6 turns/min safely under the 65K TPM ceiling and lowers TTFT. */
        const val LIVE_COMPRESS_TRIGGER_TOKENS = "22000"
        const val LIVE_COMPRESS_TARGET_TOKENS = "10000"
        private val sharedVadRejectedModels = Collections.synchronizedSet(HashSet<String>())
        private val sharedBlockingRejectedModels = Collections.synchronizedSet(HashSet<String>())

        @OptIn(ExperimentalCoroutinesApi::class)
        private fun defaultDispatcher(): CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)
    }
}

private val IMAGE_FAILED = kotlinx.serialization.json.buildJsonObject {
    put("error", JsonPrimitive("Image delivery failed. The action may have run. Call get_screen before continuing."))
}

/** Only release the matching tree to Gemini after the WebSocket has accepted the picture. */
internal fun LiveTransport.sendDirectResult(call: LiveToolCall, outcome: DirectToolOutcome): Boolean {
    val sent = outcome.screenshotJpeg == null || sendImageJpeg(outcome.screenshotJpeg)
    return sendToolResponse(LiveToolResponse(call.id, call.name, if (sent) outcome.responseJson else IMAGE_FAILED)) && sent
}
