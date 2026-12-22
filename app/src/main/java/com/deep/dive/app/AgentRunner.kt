package com.deep.dive.app

import com.deep.dive.log.msSince
import com.deep.dive.log.LogSetup
import com.deep.dive.log.AppLog
import com.deep.dive.agent.LoggedUserGate
import com.deep.dive.live.LeftTask
import com.deep.dive.agent.RiskyActionsGate
import com.deep.dive.i18n.tr
import android.content.Context
import android.os.Environment
import android.os.SystemClock
import com.deep.dive.log.Log
import com.deep.dive.agent.AgentEvent
import com.deep.dive.agent.AgentLoop
import com.deep.dive.agent.ScreenLookup
import com.deep.dive.agent.SearchGuard
import com.deep.dive.agent.SteeringQueue
import com.deep.dive.agent.TaskQuestions
import com.deep.dive.agent.ToolExecutor
import com.deep.dive.agent.UserGate
import com.deep.dive.agent.AgentPrompt
import com.deep.dive.chat.ConversationSearch
import com.deep.dive.chat.ForgottenMemory
import com.deep.dive.chat.MemoryRef
import com.deep.dive.memory.AppTipStore
import com.deep.dive.memory.AppTips
import com.deep.dive.memory.MemoryRanker
import com.deep.dive.memory.MemoryStore
import com.deep.dive.chat.ReplyExtras
import com.deep.dive.usage.RequestKind
import com.deep.dive.usage.UsageStore
import java.util.concurrent.atomic.AtomicInteger
import com.deep.dive.chat.Attachment
import com.deep.dive.chat.ChatRepository
import com.deep.dive.chat.HistoryBuilder
import com.deep.dive.chat.ImageBudget
import com.deep.dive.chat.MessageRole
import com.deep.dive.chat.StepLog
import com.deep.dive.files.AndroidExifReader
import com.deep.dive.files.AttachmentStore
import com.deep.dive.files.FileTools
import com.deep.dive.model.InputItem
import com.deep.dive.model.ModelClient
import com.deep.dive.model.ModelTurn
import com.deep.dive.model.ToolSpec
import com.deep.dive.model.WebSearch
import com.deep.dive.model.WebSearchCall
import com.deep.dive.model.ModelException
import com.deep.dive.phone.AndroidMessaging
import com.deep.dive.phone.AndroidPhone
import com.deep.dive.model.ModelOptions
import com.deep.dive.risk.RiskCategory
import com.deep.dive.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.cancelAndJoin
import com.deep.dive.notify.NeedsOk
import com.deep.dive.notify.Notifier
import com.deep.dive.notify.UpdateThrottle
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** How a run ended. */
enum class RunOutcome { FINISHED, FAILED, CANCELLED, SERVICE_LOST }

/** How a run ended, for whoever started it: [reply] is the stored reply or the failure's own text. */
data class RunEnd(val conversationId: Long?, val reply: String?, val outcome: RunOutcome)

/**
 * Runs one task a Gemini Live call handed over at a time and stores the user message plus one assistant reply.
 * The overlay (and touch blocking) only comes up once the agent is about to touch the device; once up, it is always
 * cleaned up. A run stays in the app it worked in: the call tells its result, or a notification once the call is over.
 * Only what cannot be taken back asks first ([RiskyActionsGate]).
 */
class AgentRunner(
    private val context: Context,
    private val settings: SettingsStore,
    private val http: OkHttpClient,
    private val chats: ChatRepository,
    private val uiVisible: StateFlow<Boolean>,
    private val usage: UsageStore,
    private val memories: MemoryStore,
    private val tips: AppTipStore,
    private val conversationSearch: ConversationSearch,
    /** Saved routes, kept and offered under the same switch as app tips; null = none. */
    private val routes: com.deep.dive.memory.AppRouteStore? = null,
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "uncaught runner error", e) },
    )
    private val runSlot = RunSlot()
    val running: StateFlow<Boolean> = runSlot.running

    private val _activeConversation = MutableStateFlow<Long?>(null)

    /** The conversation of the current run, or of the last run once it ended. */
    val activeConversation: StateFlow<Long?> = _activeConversation.asStateFlow()

    private val _streamingText = MutableStateFlow("")
    private val _streamingActive = MutableStateFlow(false)

    /** Kept for API compatibility; deep-dive has no chat UI, so per-delta text is no longer copied/stripped. */
    val streamingText: StateFlow<String> = _streamingText.asStateFlow()

    private val _liveSteps = MutableStateFlow<List<StepLog>>(emptyList())

    /** The current run's step lines so far; cleared together with [streamingText] once the reply is saved. */
    val liveSteps: StateFlow<List<StepLog>> = _liveSteps.asStateFlow()


    /** Settings "방해하지 않는 시간", kept current; result notifications inside it arrive silently. */
    @Volatile private var quietHours = QuietHours()

    private fun quietNow(): Boolean = quietHours.contains(java.time.LocalTime.now().let { it.hour * 60 + it.minute })

    /** Questions asked before the overlay comes up; the Live call and a notification show them. */
    val chatGate = ChatUserGate { _activeConversation.value }
    private val attachmentStore = AttachmentStore(context)

    /** Whether a Live call still follows its run; once it has hung up, the result comes as a notification again. */
    @Volatile internal var liveFollowing = false
        private set

    /** The screen-on lock of a run that uses the device. */
    private val awake = ScreenAwake(context)

    init {
        scope.launch {
            try {
                settings.quietHours.collect { quietHours = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "reading quiet hours failed", e)
            }
        }
        // A card left from a previous process can no longer be answered.
        guarded("needs-ok cleanup") { Notifier.cancelNeedsOk(context) }
        scope.launch { announceCards() }
        // The screen stays on from a run's first use of the device (engage) to the run's end; chat-only runs
        // never hold it.
        scope.launch { running.collect { if (!it) awake.release() } }
    }

    /**
     * A card waiting while the app is not in front becomes a "needs your OK" notification; it goes away once the card is answered or given up.
     */
    private suspend fun announceCards() {
        var shown: Long? = null
        combine(chatGate.card, uiVisible) { card, visible -> card to visible }.collect { (card, visible) ->
            try {
                if (card == null) {
                    if (shown != null) Notifier.cancelNeedsOk(context)
                    shown = null
                } else if (card.id != shown && !visible) {
                    val id = _activeConversation.value
                    val title = id?.let { c -> chats.conversations().first().firstOrNull { it.id == c }?.title }
                    if (Notifier.needsOk(context, card, title, quietNow())) shown = card.id
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "needs-ok notification failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * A "needs your OK" notification's button: answers the waiting card through the same [ChatUserGate.answer] as
     * the card's own buttons, only when it is still the card the notification showed and the button may answer it
     * ([NeedsOk.answer]). False when nothing was answered.
     */
    fun answerFromNotification(key: String, button: NeedsOk.Button): Boolean {
        val card = chatGate.card.value ?: return false
        val answer = NeedsOk.answer(card, key, button) ?: return false
        chatGate.answer(card.id, answer)
        return true
    }

    @Volatile private var job: Job? = null
    @Volatile private var finishing = false
    @Volatile private var questions: TaskQuestions? = null
    @Volatile private var steering: SteeringQueue? = null
    @Volatile private var session: OverlaySession? = null
    @Volatile private var steps: RunSteps? = null

    /**
     * Sends [text] to [conversationId], or to a new conversation titled with its first 30 characters when null.
     * Returns true only when a run was actually launched.
     */
    fun send(
        conversationId: Long?,
        text: String,
        /** What was said just before in the Live call: the model reads it ahead of [text]; it is not stored or shown. */
        liveContext: String? = null,
        /** Called once when the launched run is over and the slot is free, however it ended; on any thread. */
        onEnd: ((RunEnd) -> Unit)? = null,
        /** False for a task left over from a call that is gone: its result comes as a notification. */
        followed: Boolean = true,
        resultCount: Int? = null,
    ): Boolean {
        var overlay: OverlaySession? = null
        val st = RunState(RunSteps { _liveSteps.value = it }, liveContext, text, leftOver = !followed, resultCount = resultCount)
        // Atomic: the slot is taken and the job published together, and an older run's completion frees the slot
        // only for its own job, so it can never free (or reset) this run while it is starting.
        val launched = runSlot.claim {
            finishing = false
            liveFollowing = followed
            val o = OverlaySession(onStop = { stop() }, onSteer = { steer(it) })
            overlay = o
            session = o
            // Lazy: the job is published before it can run, so stop() can never miss it.
            scope.launch(start = CoroutineStart.LAZY) { run(st, conversationId, text, o) }
                .also { job = it }
        }
        if (launched == null) {
            AppLog.w(LOG) { "not started: another run is going on\n$text" }
            return false
        }
        val startedAt = System.nanoTime()
        AppLog.section(LOG) {
            "▶ ${text.lineSequence().first()}\n$text\n\nconversation ${conversationId ?: "new"}" +
                "\nsaid just before: ${liveContext ?: "nothing"}\n${LogSetup.phoneState(context)}"
        }
        val started = overlay!!
        // The run's end, or a job cancelled before its body ever ran: reset state, release the overlay, free the slot.
        launched.invokeOnCompletion { cause ->
            runSlot.release(launched) {
                if (!st.deferredOverlayRelease) started.releaseNow()
                _streamingActive.value = false
                _liveSteps.value = emptyList()
            }
            // A job cancelled before its body ran has no outcome of its own.
            val outcome = if (cause != null && st.outcome == RunOutcome.FAILED && st.reply == null) RunOutcome.CANCELLED else st.outcome
            val ended = {
                "■ the run ended: $outcome after ${msSince(startedAt)} ms, ${st.modelCalls.get()} model calls, device used: ${st.deviceUsed}, error code: ${st.failureCode}\n${st.reply}"
            }
            if (outcome == RunOutcome.FINISHED || outcome == RunOutcome.CANCELLED) AppLog.i(LOG, ended) else AppLog.e(LOG, cause, ended)
            onEnd?.let { guarded("run end") { it(RunEnd(st.conversation, st.reply, outcome)) } }
            // Without the accessibility service none of them could do anything.
            if (outcome == RunOutcome.CANCELLED || outcome == RunOutcome.SERVICE_LOST) dropLeftTasks() else startLeftTask()
        }
        launched.start()
        return true
    }

    /** Tasks that waited in line when their call lost its connection; they still get done, one after the other. */
    private val leftTasks = ArrayDeque<LeftTask>()

    private fun dropLeftTasks() = synchronized(leftTasks) { leftTasks.clear() }

    /** Under the lock from taking the task to starting it: a run that ends at once must not start the same one again. */
    private fun startLeftTask() {
        synchronized(leftTasks) {
            val next = leftTasks.removeFirstOrNull() ?: return
            // Taken by another run meanwhile: that one's end comes back here.
            val started = send(_activeConversation.value, next.task, liveContext = next.context,
                followed = false, resultCount = next.resultCount)
            if (!started) leftTasks.addFirst(next)
        }
    }

    /** The outcome of one of several tasks of a call, each in a notification of its own. */
    fun announce(task: String, outcome: String) {
        guarded("notify") {
            Notifier.result(context, null, task, outcome, quietNow(), id = RESULT_OF_MANY + (announced.getAndIncrement() % RESULTS_KEPT))
        }
    }

    private val announced = AtomicInteger(0)

    fun stop() {
        dropLeftTasks()
        AppLog.i(LOG) { "stop asked for, running=${running.value}" }
        job?.cancel()
    }

    /** Stops the run and waits until it has ended: its reply, memories and tips are written (or dropped) by then. */
    suspend fun stopAndWait() {
        dropLeftTasks()
        job?.cancelAndJoin()
    }

    /**
     * The user hung up, so the task the call started stops too. The phone is theirs at once, not only when the step under
     * way has ended.
     */
    fun stopFromLive() {
        val overlay = session
        dropLeftTasks()
        if (running.value) stop()
        // OverlaySession uses its own sessionToken so this cannot tear down a later run's overlay.
        overlay?.releaseNow()
    }

    /** The Live call that started the current run is over: the run's result is announced as any other run's. */
    fun stopFollowingFromLive(rest: List<LeftTask> = emptyList()) {
        liveFollowing = false
        synchronized(leftTasks) { leftTasks += rest }
        if (running.value) return
        session?.releaseNow()
        startLeftTask()
    }

    /** A separate request on the chosen backend. It cannot steer, approve or execute tools. */
    fun ask(question: String): Deferred<String?>? {
        val current = questions ?: return null
        if (finishing || job?.isActive != true) return null
        val progress = liveSteps.value
        return scope.async {
            try {
                current.answer(question, progress)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                AppLog.w(LOG) { "could not answer the in-progress task question" }
                null
            }
        }
    }

    private fun questionRecorder(st: RunState, model: ModelClient): (String) -> Unit {
        val current = TaskQuestions(model, st.task) {
            st.modelCalls.incrementAndGet()
            st.inputTokens.addAndGet(it.inputTokens)
            st.outputTokens.addAndGet(it.outputTokens)
        }
        questions = current
        return current::record
    }

    /** Passes [text] to the running agent; false when no run takes it (still starting, or already finishing). */
    fun steer(text: String): Boolean {
        val taken = !finishing && job?.isActive == true && steering?.post(text) == true
        AppLog.i(LOG) { (if (taken) "the user adds: " else "too late to add to the run: ") + text }
        if (!taken) return false
        steps?.append(tr("Me: $text", "나: $text"))
        session?.addLine(tr("Me: $text", "나: $text"))
        return true
    }

    private suspend fun run(
        st: RunState,
        conversationId: Long?,
        text: String,
        overlay: OverlaySession,
    ) {
        // The run's state lives in [RunState] and its body in [runBody]: the end below stays in a small method.
        // A Stop used to abort the process here (ART: 'divide by zero' with a pending JobCancellationException)
        // while this cleanup sat at the end of the very large body, so nothing was saved, the chat never came
        // back and the running-task notification stayed.
        try {
            runBody(st, conversationId, text, overlay)
        } finally {
            st.watcher?.cancel()
            val runJob = currentCoroutineContext().job
            withContext(NonCancellable) {
                // The run slot is freed by the job's completion (RunSlot, see send()), never here.
                endRun(
                    EndOfRun(
                        overlay, st.progress, st.conversation, st.reply, st.webSearch.snapshot(), st.webSearch.usedWebTool,
                        st.usedMemories, st.remembered.toList(), st.forgotten.toList(), st.runSteps.finish(),
                        st.runExecutor?.thirdPartySeen == true, st.cancelled, st.learned, st.tipsOn, st.modelCalls.get(),
                        st.inputTokens.get(), st.outputTokens.get(),
                        st.deviceUsed, st.outcome, st.runTitle, st.serviceLost.get(), st.failureCode, st,
                    ),
                    runJob,
                )
            }
        }
    }

    private fun userGate(overlay: OverlaySession): UserGate = LoggedUserGate(
        RiskyActionsGate(RoutingUserGate(overlay.gate, chatGate, { overlay.active }, { overlay.activeGateOrNull() })) {
            settings.confirmSend.first()
        },
    )

    private suspend fun runBody(
        st: RunState,
        conversationId: Long?,
        text: String,
        overlay: OverlaySession,
    ) {
        st.runJob = currentCoroutineContext()[Job]
        // Read once: getters in this very large method trip a D8 register bug (VerifyError on device).
        val msg = RunMessages()

        // Shows the overlay; from then on, losing the accessibility service cancels the run as a failure.
        suspend fun engage(): Boolean {
            if (overlay.active) return true
            val id = st.conversation ?: return false
            if (!overlay.engage(id, tr("Start: $text", "시작: $text"))) return false
            awake.hold()
            st.watcher = scope.launch {
                PhoneUseAccessibilityService.connected.first { !it }
                // Never overwrite an already-finished run with SERVICE_LOST while cleaning up.
                if (!finishing && st.outcome != RunOutcome.FINISHED) {
                    st.serviceLost.set(true)
                    st.runJob?.cancel()
                }
            }
            return true
        }

        try {
            val setup = prepareAndLoad(conversationId, text)
            val id = setup.conversationId
            st.conversation = id
            val history = setup.history
            val backend = setup.backend
            if (backend == null) {
                finishing = true
                st.reply = msg.notSignedIn
                overlay.update(AgentEvent.Failed(msg.notSignedIn))
                return
            }
            val cfg = setup.settings
            val policy = setup.policy
            st.tipsOn = policy.appTips
            st.usedMemories = setup.chosen.filter { it.score > 0 }.map { MemoryRef(it.memory.id, it.memory.text) }
            val personalization = cfg.personalization
            val instructions = AgentPrompt.build(personalization, policy.inject, policy.remember, cfg.webSearch, inlineRisk = false)
            val memoryNote = AgentPrompt.memoryNote(setup.chosen, policy.inject)
            val title = setup.title
            st.runTitle = title
            st.progress = watchProgress(title ?: text)
            val queue = SteeringQueue()
            val options = ModelOptions(
                cfg.model,
                cfg.fastMode,
                cfg.reasoningEffort.name.lowercase(),
                webSearch = cfg.webSearch,
                promptCacheKey = "phoneuse-conversation-$id",
                verbosity = personalization.length.verbosity,
            )
            val model = backend.client(options, http)
            // The fast helper (delegate): the provider's light model at low effort, unless the run already uses it
            // (a provider without a light model has no helper).
            val light = backend.lightModel
            val helperModel = if (cfg.helperModel && light != null && options.model != light) {
                backend.client(
                    options.copy(
                        model = light, effort = "low", webSearch = false,
                        promptCacheKey = options.promptCacheKey?.let { "$it-helper" }, verbosity = null,
                    ),
                    http,
                )
            } else {
                null
            }
            // Same model without hosted search, also used for photos and Live questions.
            val withoutSearch = lazyClient { backend.client(options.copy(webSearch = false, promptCacheKey = null), http) }
            val historyTainted = setup.historyTainted
            val loop = AgentLoop(
                if (options.webSearch) SearchGuard(model, withoutSearch) else model,
                ToolExecutor(
                    LiveDeviceController,
                    userGate(overlay),
                    if (Environment.isExternalStorageManager()) {
                        FileTools(Environment.getExternalStorageDirectory(), AndroidExifReader())
                    } else {
                        null
                    },
                    memory = policy.access(memories, conversationSearch, id, title),
                    phone = AndroidPhone.access(context, http, withoutSearch),
                    messaging = AndroidMessaging.access(context),
                    historyTainted = historyTainted,
                    // The voice model wrote the task, so its claim that the user worded a message skips no card.
                    trustUserAuthorized = false,
                    confirmSend = false,
                    screenshots = cfg.screenContent == ScreenContent.ALL,
                    appContext = context,
                    steering = queue,
                    inlineRisk = false,
                ).also { st.runExecutor = it },
                queue,
                instructions = instructions,
                onTimings = { Log.i(TAG, "timing ${it.format()}") },
                helperModel = helperModel,
                lookupModel = lazyClient { backend.client(ScreenLookup.options(options), http) },
                describePreviousStep = false,
                onEvidence = questionRecorder(st, withoutSearch),
                appTips = if (policy.appTips) {
                    { pkg -> AppTips.note(pkg, tips.top(pkg, text, TIPS_PER_APP)) }
                } else {
                    null
                },
                routes = routes.takeIf { policy.appTips },
                preloadedRoutes = setup.offeredRoutes,
            )
            steps = st.runSteps
            steering = queue
            loop.run(withLiveContext(history, st), text, observeFirst = looksFirst(), note = memoryNote,
                resultCount = st.resultCount).collect { event ->
                when (event) {
                    AgentEvent.Thinking -> {
                        st.modelCalls.incrementAndGet()
                        st.webSearch.nextTurn()
                        resetStream()
                    }
                    AgentEvent.TextReset -> {
                        st.webSearch.retry()
                        resetStream()
                    }
                    is AgentEvent.TextDelta -> appendStream(event.text)
                    // Handled before the loop touches the device, so touches are blocked in time.
                    AgentEvent.DeviceUse -> {
                        st.deviceUsed = true
                        if (!engage()) throw NoServiceException()
                    }
                    is AgentEvent.Acting -> st.runSteps.append(StepLog(event.description), event.stepId)
                    is AgentEvent.PlanUpdated -> st.runSteps.append(event.plan.asStep())
                    is AgentEvent.StepDetail -> st.runSteps.result(event.stepId, event.direct, event.uncertain)
                    is AgentEvent.StepObserved -> st.runSteps.observed(event.stepId, event.observation)
                    // This text was also streamed as deltas; it is kept once, as a step.
                    is AgentEvent.Log -> st.runSteps.append(event.text)
                    is AgentEvent.Remembered -> st.remembered += event.memory
                    is AgentEvent.Forgot -> st.forgotten += event.memory
                    is AgentEvent.DeviceTaskDone -> st.learned = event
                    is AgentEvent.Searching -> {
                        st.webSearch.searching(event.call)
                    }
                    is AgentEvent.Sources -> {
                        st.webSearch.completed(event.searches, event.sources)
                    }
                    is AgentEvent.Usage -> recordUsage(st, event)
                    is AgentEvent.Finished -> {
                        finishing = true
                        st.reply = WebSearch.stripMarks(event.summary)
                        st.outcome = RunOutcome.FINISHED
                    }
                    is AgentEvent.Failed -> {
                        finishing = true
                        st.reply = event.message
                        st.failureCode = event.code
                    }
                    AgentEvent.Cancelled -> Unit
                }
                overlay.update(event)
                flagThirdPartyEarly(st.runExecutor, st.conversation, st.flaggedThirdParty)
            }
        } catch (e: NoServiceException) {
            finishing = true
            st.reply = msg.noService
        } catch (e: CancellationException) {
            st.cancelled = true
            finishing = true
            val lost = st.serviceLost.get()
            st.reply = if (lost) msg.serviceLost else msg.cancelled
            st.outcome = if (lost) RunOutcome.SERVICE_LOST else RunOutcome.CANCELLED
            overlay.update(if (lost) AgentEvent.Failed(msg.serviceLost) else AgentEvent.Cancelled)
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "agent run failed", e)
            finishing = true
            st.reply = msg.error
            overlay.update(AgentEvent.Failed(msg.error))
        }
    }

    // Outside runBody, whose size is at the limit (see RunMessages).

    private class PreparedConversation(
        val conversationId: Long,
        val history: List<com.deep.dive.model.InputItem>,
        val knownTitle: String?,
        val freshConversation: Boolean,
    )

    private suspend fun prepareConversation(conversationId: Long?, text: String): PreparedConversation {
        val newTitle = Attachment.title(text, emptyList(), TITLE_CHARS)
        val fresh = conversationId == null
        val firstId = conversationId ?: chats.createConversation(newTitle)
        _activeConversation.value = firstId
        // Skip redundant SQLite history read on a brand-new conversation that is guaranteed empty.
        val history = if (fresh) {
            emptyList()
        } else {
            val budget = ImageBudget()
            withContext(Dispatchers.IO) {
                HistoryBuilder.build(chats.messages(firstId).first(), loadImage = budget.load(attachmentStore::loadImage))
            }
        }
        val id = storeUserMessage(firstId, text)
        return PreparedConversation(id, history, knownTitle = if (fresh || id != firstId) newTitle else null, freshConversation = fresh || id != firstId)
    }

    private fun resetStream() {
        _streamingActive.value = false
    }

    private fun appendStream(delta: String) {
        if (delta.isNotEmpty() && !_streamingActive.value) _streamingActive.value = true
    }

    private fun recordUsage(st: RunState, event: AgentEvent.Usage) {
        st.inputTokens.addAndGet(event.inputTokens)
        st.outputTokens.addAndGet(event.outputTokens)
        Log.i(TAG, "step=${event.step} in=${event.inputTokens} cached=${event.cachedTokens} out=${event.outputTokens} ms=${event.millis}")
    }

    private class RunSetup(
        val conversationId: Long,
        val history: List<InputItem>,
        val backend: ModelBackend?,
        val settings: RunSettings,
        val policy: RunMemoryPolicy,
        val chosen: List<MemoryRanker.Scored>,
        val title: String?,
        val historyTainted: Boolean,
        val offeredRoutes: List<com.deep.dive.memory.AppRoute>,
    )

    /** Runs conversation prep, settings/auth resolution, memory ranking, and route lookup concurrently before step 1. */
    private suspend fun prepareAndLoad(conversationId: Long?, text: String): RunSetup = coroutineScope {
        val prepDeferred = async(Dispatchers.IO) { prepareConversation(conversationId, text) }
        val cfgDeferred = async(Dispatchers.IO) { settings.readRunSettings() }
        val backendDeferred = async(Dispatchers.IO) { resolveBackend() }
        val cfg = cfgDeferred.await()
        val policy = RunMemoryPolicy.of(cfg.memoryEnabled, cfg.autoRemember)
        val chosenDeferred = async(Dispatchers.IO) {
            if (!policy.inject) emptyList()
            else try {
                MemoryRanker.top(text, memories.candidates(text).filter { com.deep.dive.memory.MemorySecrets.refusal(it.text) == null })
            } catch (e: Exception) {
                Log.e(TAG, "reading memories failed", e)
                emptyList()
            }
        }
        val routesDeferred = async(Dispatchers.IO) {
            val r = routes.takeIf { policy.appTips } ?: return@async emptyList()
            runCatching { r.topRoutes(text, AgentLoop.ROUTES_OFFERED) }.getOrDefault(emptyList())
        }
        val prep = prepDeferred.await()
        val id = prep.conversationId
        val titleDeferred = if (prep.knownTitle != null) null else async(Dispatchers.IO) {
            chats.conversations().first().firstOrNull { it.id == id }?.title
        }
        val taintedDeferred = if (prep.freshConversation) null else async(Dispatchers.IO) {
            try {
                chats.thirdPartySeen(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "reading the third-party flag failed", e)
                true
            }
        }
        RunSetup(
            conversationId = id,
            history = prep.history,
            backend = backendDeferred.await(),
            settings = cfg,
            policy = policy,
            chosen = chosenDeferred.await(),
            title = prep.knownTitle ?: titleDeferred?.await(),
            historyTainted = if (prep.freshConversation) false else (taintedDeferred?.await() ?: true),
            offeredRoutes = routesDeferred.await(),
        )
    }

    private fun lazyClient(factory: () -> ModelClient): ModelClient = LazyModelClient(factory)

    /**
     * Whether the model gets the current screen with the message. It does when another app is in front
     * ("tap the second one"); without the accessibility service it still runs, as it may only need the web.
     */
    private fun looksFirst(): Boolean = !uiVisible.value && PhoneUseAccessibilityService.connected.value

    /** Apart from the message, so that it never counts as the task's own words. */
    private fun withLiveContext(history: List<com.deep.dive.model.InputItem>, st: RunState): List<com.deep.dive.model.InputItem> =
        if (st.liveContext == null) history else history + com.deep.dive.model.InputItem.UserText(st.liveContext)

    /**
     * The conversation's third-party flag, written as soon as the run has read text the user did not write (not
     * only at the end): a process death mid-run must still leave the next run history-tainted.
     */
    private fun flagThirdPartyEarly(executor: ToolExecutor?, conversationId: Long?, done: AtomicBoolean) {
        if (conversationId == null || executor?.thirdPartySeen != true || !done.compareAndSet(false, true)) return
        scope.launch {
            try {
                chats.markThirdPartySeen(conversationId)
            } catch (e: Exception) {
                Log.e(TAG, "saving the third-party flag failed", e)
            }
        }
    }

    /** Stores the run's user message; a conversation gone meanwhile is replaced by a new one, which the run follows. */
    private suspend fun storeUserMessage(conversationId: Long, text: String): Long {
        val stored = ConversationStart.storeUserMessage(
            chats, conversationId, Attachment.title(text, emptyList(), TITLE_CHARS), text, emptyList(), false,
        )
        if (stored.movedToNew) {
            Log.w(TAG, "conversation gone; the run continues in a new one")
            _activeConversation.value = stored.conversationId
        }
        return stored.conversationId
    }

    /** One run's state, filled in by [runBody] and read by run()'s end; fields, not locals of the very large body. */
    private class RunState(
        val runSteps: RunSteps, val liveContext: String?, val task: String, val leftOver: Boolean, val resultCount: Int?,
    ) {
        @Volatile var cancelled = false
        @Volatile var conversation: Long? = null
        // The assistant reply stored when the run ends; null stores nothing.
        @Volatile var reply: String? = null
        val serviceLost = AtomicBoolean(false)
        val webSearch = RunWebSearch()
        val modelCalls = AtomicInteger(0)
        val inputTokens = AtomicInteger(0)
        val outputTokens = AtomicInteger(0)
        @Volatile var deferredOverlayRelease = false
        @Volatile var deviceUsed = false
        @Volatile var outcome = RunOutcome.FAILED
        @Volatile var failureCode: String? = null
        @Volatile var runJob: Job? = null
        @Volatile var watcher: Job? = null
        // The running-task notification, and the conversation's title for it and the result's.
        @Volatile var progress: Job? = null
        @Volatile var runTitle: String? = null
        // Memories the prompt matched (chips above the reply), memories saved, and a device task to keep as a tip.
        @Volatile var usedMemories: List<MemoryRef> = emptyList()
        val remembered: MutableList<MemoryRef> = Collections.synchronizedList(ArrayList())
        val forgotten: MutableList<ForgottenMemory> = Collections.synchronizedList(ArrayList())
        @Volatile var learned: AgentEvent.DeviceTaskDone? = null
        // This run's executor: whether it read third-party text decides the conversation's flag.
        @Volatile var runExecutor: ToolExecutor? = null
        val flaggedThirdParty = AtomicBoolean(false)
        @Volatile var tipsOn = false
    }

    /** What a run leaves for [endRun]; kept out of run() itself, whose size already trips the verifier on device. */
    private class EndOfRun(
        val overlay: OverlaySession,
        val progress: Job?,
        val conversation: Long?,
        val reply: String?,
        val webSearch: ReplyExtras,
        val usedWebTool: Boolean,
        val usedMemories: List<MemoryRef>,
        val remembered: List<MemoryRef>,
        val forgotten: List<ForgottenMemory>,
        val runSteps: List<StepLog>,
        val thirdPartySeen: Boolean,
        val cancelled: Boolean,
        val learned: AgentEvent.DeviceTaskDone?,
        val tipsOn: Boolean,
        val modelCalls: Int,
        val inputTokens: Int,
        val outputTokens: Int,
        val deviceUsed: Boolean,
        val outcome: RunOutcome,
        val runTitle: String?,
        val serviceLost: Boolean,
        val failureCode: String?,
        val runState: RunState,
    )

    /** The end of a run: touches back, the reply stored, usage and tips recorded, and the user told. */
    private suspend fun endRun(e: EndOfRun, runJob: Job) {
        steering = null
        questions = null
        steps = null
        // Touches come back first, before any storage work.
        e.overlay.releaseTouches()
        if (AppLog.on && e.deviceUsed && e.outcome != RunOutcome.FINISHED && !e.serviceLost) logLastScreen()
        val id = e.conversation
        val answer = e.reply
        // Not on the "Stopped" reply of a Stop that came just after the failure.
        val usageLimit = !e.cancelled && e.failureCode == ModelException.PLAN_USAGE_LIMIT
        coroutineScope {
            launch { endProgress(e.progress) }
            if (e.outcome == RunOutcome.FINISHED) launch(Dispatchers.IO) { liftPlanPause() }
            launch(Dispatchers.IO) { persistReplyAndTaint(e, id, answer, usageLimit) }
            launch(Dispatchers.IO) { persistLearned(e, answer) }
            launch(Dispatchers.IO) { persistUsage(e) }
        }
        _streamingActive.value = false
        _liveSteps.value = emptyList()
        // A Live call shows the result itself, and waits for this run's end to tell it.
        // Keep the overlay in standby between Delegate tasks during an active Live call (~1 ms wake vs ~140 ms rebuild);
        // stopFromLive() / stopFollowingFromLive() tears it down when the call ends.
        val shownLive = liveFollowing
        val last = when {
            shownLive && !e.cancelled -> {
                e.runState.deferredOverlayRelease = true
                e.overlay.standby()
                null
            }
            e.cancelled -> e.overlay.release(0)
            else -> {
                e.runState.deferredOverlayRelease = true
                e.overlay.releaseTouches()
                scope.launch {
                    delay(RESULT_LINGER_MS)
                    e.overlay.releaseNow()
                }
                null
            }
        }
        // The whole reply, not the overlay's last line: the notification shows its first line and expands.
        val summary = answer ?: last
        if (summary != null && !shownLive && !uiVisible.value && !(e.cancelled && !e.serviceLost)) {
            // Not after the user's own Stop: they know, and a "Stopped" notification is noise.
            if (e.runState.leftOver) announce(e.runState.task, summary) else notifyResult(id, e.runTitle, summary, usageLimit)
        }
    }

    private suspend fun persistReplyAndTaint(e: EndOfRun, id: Long?, answer: String?, usageLimit: Boolean) {
        var persistedTaint = false
        if (id != null && answer != null) {
            try {
                val extras = e.webSearch.copy(
                    usedMemories = e.usedMemories, remembered = e.remembered, forgotten = e.forgotten,
                    planUsageLimit = usageLimit,
                )
                // A run that read third-party text flags the conversation in the same write as its reply.
                chats.addMessage(
                    id, MessageRole.ASSISTANT, answer, e.runSteps, extras,
                    thirdParty = e.thirdPartySeen,
                )
                if (e.thirdPartySeen) persistedTaint = true
            } catch (x: Exception) {
                Log.e(TAG, "saving the reply failed", x)
            }
        }
        // Only write a separate markThirdPartySeen if addMessage didn't already persist it and flagThirdPartyEarly didn't.
        if (id != null && e.thirdPartySeen && !persistedTaint && !e.runState.flaggedThirdParty.get()) {
            try {
                chats.markThirdPartySeen(id)
            } catch (x: Exception) {
                Log.e(TAG, "saving the third-party flag failed", x)
            }
        }
    }

    private suspend fun persistLearned(e: EndOfRun, answer: String?) {
        // Only in runs that keep tips (memory on); the task is finish's summary, never the message.
        e.learned?.let { tip ->
            val task = AppTips.task(tip.summary)
            if (e.tipsOn && answer != null && !e.cancelled && task != null && tip.actions.isNotEmpty()) {
                guarded("app tip") { tips.add(tip.packageName, task, AppTips.steps(tip.actions)) }
                val route = tip.route
                if (routes != null && route != null) {
                    guarded("app route") { routes.addRoute(task, route.actions.toString(), route.slots, route.outline) }
                }
            }
        }
    }

    private suspend fun persistUsage(e: EndOfRun) {
        val calls = e.modelCalls
        if (calls > 0) {
            val kind = when {
                e.deviceUsed -> RequestKind.DEVICE
                e.usedWebTool -> RequestKind.SEARCH
                else -> RequestKind.CHAT
            }
            guarded("usage log") {
                usage.record(kind, count = calls, inputTokens = e.inputTokens, outputTokens = e.outputTokens)
            }
        }
    }

    /** How the screen looked when a run failed or was stopped, for the verbose log (the controller logs the picture). */
    private suspend fun logLastScreen() {
        AppLog.i(LOG) { "the screen as the run left it:" }
        try {
            withTimeoutOrNull(LAST_SCREEN_MS) { PhoneUseAccessibilityService.instance?.controller?.screenshot() }
        } catch (x: Exception) {
            AppLog.w(LOG, x) { "it could not be captured" }
        }
    }

    /** A run on the plan went through, so the limit isn't in the way: automatic requests may go again ([PlanPause]). */
    private suspend fun liftPlanPause() {
        guarded("plan pause") {
            if (settings.authMode.first() == AuthMode.CHATGPT && settings.planPausedUntil.first() != 0L) {
                settings.setPlanPausedUntil(0)
            }
        }
    }

    /**
     * The one ChatGPT sign-in of the process: every run refreshes through it, so a rotated refresh token is never spent twice.
     */
    private val planAuth by lazy {
        com.deep.dive.auth.PlanAuth(com.deep.dive.auth.SettingsPlanStore(settings), com.deep.dive.auth.PlanTokenClient(http), usageLimitHit = {
            settings.setPlanPausedUntil(PlanPause.until(System.currentTimeMillis()))
        })
    }

    /** The provider and sign-in the settings choose, or null when it has nothing configured (signed out, no key). */
    internal suspend fun resolveBackend(): ModelBackend? = settings.chosenBackend(planAuth)

    /** Ends collection when the device is needed but the accessibility service is off. */
    /** The run's user-facing failure texts, in the app language at the start of the run. */
    private class RunMessages(
        val serviceLost: String = SERVICE_LOST,
        val noService: String = NO_SERVICE,
        val notSignedIn: String = NOT_SIGNED_IN,
        val cancelled: String = CANCELLED,
        val error: String = ERROR,
    )

    private class NoServiceException : CancellationException("accessibility service not connected")

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "cleanup step failed: $what", e)
        }
    }

    /**
     * The running-task notification while the app is not in front: the latest progress line (the overlay's), the
     * step count and Stop. Throttled ([UpdateThrottle]): never for a quick answer, at most once per
     * [PROGRESS_EVERY_MS], and taken away while the app is in front; the run's end cancels it.
     */
    private fun watchProgress(title: String): Job = scope.launch {
        val throttle = UpdateThrottle(SystemClock.elapsedRealtime(), PROGRESS_FIRST_MS, PROGRESS_EVERY_MS)
        val startedAt = System.currentTimeMillis()
        combine(_liveSteps, _streamingActive, uiVisible) { steps, typing, visible ->
            if (visible) {
                null
            } else {
                val line = steps.lastOrNull()?.text ?: if (typing) tr("Writing the answer…", "답을 쓰는 중…") else tr("Thinking…", "생각하는 중…")
                ProgressLine(line, steps.size)
            }
        }.collectLatest { line ->
            try {
                if (line == null) {
                    Notifier.cancelProgress(context)
                    throttle.cleared()
                    return@collectLatest
                }
                val wait = throttle.waitFor(line, SystemClock.elapsedRealtime()) ?: return@collectLatest
                delay(wait)
                if (Notifier.progress(context, title, line.text, line.steps, startedAt)) {
                    throttle.posted(line, SystemClock.elapsedRealtime())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "progress notification failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private data class ProgressLine(val text: String, val steps: Int)

    // Kept out of run(): that method is at the size where more code trips D8 (see RunMessages).

    /** Stops the running-task notification's updates, then takes it away. */
    private suspend fun endProgress(progress: Job?) {
        progress?.cancelAndJoin()
        guarded("progress notification") { Notifier.cancelProgress(context) }
    }

    private fun notifyResult(conversationId: Long?, title: String?, answer: String, usageLimit: Boolean) {
        guarded("notify") { Notifier.result(context, conversationId, title, answer, quietNow(), planUsageLimit = usageLimit) }
    }

    private companion object {
        const val TAG = "PhoneUse"
        const val LOG = "run"
        const val LAST_SCREEN_MS = 2_000L

        /** Notification ids for [announce], away from the conversations' own. */
        const val RESULT_OF_MANY = 1_000_000
        const val RESULTS_KEPT = 20
        const val PROGRESS_FIRST_MS = 2_500L
        const val PROGRESS_EVERY_MS = 1_000L
        const val RESULT_LINGER_MS = 2000L
        const val TITLE_CHARS = 30
        const val TIPS_PER_APP = 3
        val SERVICE_LOST: String get() = tr("Accessibility service was turned off", "접근성 서비스가 꺼졌어요")
        val NO_SERVICE: String get() = tr("Please turn on the accessibility service", "접근성 서비스를 켜주세요")
        val NOT_SIGNED_IN: String get() = tr("Sign in or add a Gemini API key in Settings", "설정에서 로그인하거나 Gemini API 키를 넣어 주세요")
        val CANCELLED: String get() = tr("Stopped", "중단됨")
        val ERROR: String get() = tr("Something went wrong", "오류가 발생했어요")
    }
}

/** Defers constructing an optional [ModelClient] (and its derived streaming OkHttpClient) until first use. */
private class LazyModelClient(factory: () -> ModelClient) : ModelClient {
    private val delegate: ModelClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED, factory)

    override suspend fun next(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit,
    ): ModelTurn = delegate.next(instructions, input, tools, onTextDelta)

    override suspend fun next(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit,
        onSearch: (WebSearchCall) -> Unit,
    ): ModelTurn = delegate.next(instructions, input, tools, onTextDelta, onSearch)
}
