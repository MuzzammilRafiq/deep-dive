package com.deep.dive.agent

import com.deep.dive.BuildConfig
import com.deep.dive.chat.HistoryBuilder
import com.deep.dive.i18n.tr
import com.deep.dive.i18n.Lang
import com.deep.dive.log.AppLog
import com.deep.dive.chat.ForgottenMemory
import com.deep.dive.chat.MemoryRef
import com.deep.dive.chat.PlanRevision
import com.deep.dive.model.Citation
import com.deep.dive.model.InputItem
import com.deep.dive.model.ModelClient
import com.deep.dive.model.ModelException
import com.deep.dive.model.ModelTurn
import com.deep.dive.model.WebSearchCall
import com.deep.dive.screen.CompressedScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.net.URISyntaxException
import java.util.Base64
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

sealed interface AgentEvent {
    data object Thinking : AgentEvent
    data class Acting(val description: String, val stepId: Int? = null) : AgentEvent
    data class PlanUpdated(val plan: PlanRevision) : AgentEvent
    data class StepDetail(val stepId: Int, val direct: String, val uncertain: String? = null) : AgentEvent
    data class StepObserved(val stepId: Int, val observation: String) : AgentEvent
    /**
     * The text of a turn that also made tool calls. That text has already been streamed as [TextDelta]s, so
     * consumers must not render both.
     */
    data class Log(val text: String) : AgentEvent

    /**
     * A streamed fragment of the model's reply text. When a turn has both text and tool calls, the text arrives
     * as deltas AND again as [Log]; consumers must not render both.
     */
    data class TextDelta(val text: String) : AgentEvent

    /**
     * The model call is being retried: discard the [TextDelta]s and [Searching]s received since the last
     * [Thinking] or reset.
     */
    data object TextReset : AgentEvent

    /** Sent once per run, just before the first tool that acts on or reads the phone screen. */
    data object DeviceUse : AgentEvent

    /** A streamed hosted web tool call (search, open page, or find in page), with its provider ID when available. */
    data class Searching(val call: WebSearchCall) : AgentEvent

    /** The accepted turn's answer citations and completed search records. */
    data class Sources(
        val sources: List<Citation>,
        val searches: List<WebSearchCall> = emptyList(),
    ) : AgentEvent

    /** remember saved a memory; the reply shows it with an undo button. */
    data class Remembered(val memory: MemoryRef) : AgentEvent

    /** forget removed a memory; the reply shows it with a button that puts it back. */
    data class Forgot(val memory: ForgottenMemory) : AgentEvent

    /**
     * Sent just before [Finished] when a device task ended with a successful finish, only in runs that keep app
     * tips (an [AgentLoop] with appTips): the app it mostly worked in, the steps taken there (never typed text)
     * and finish's [summary].
     */
    data class DeviceTaskDone(
        val packageName: String,
        val actions: List<String>,
        val summary: String = "",
        /** This run's route to replay next time, when it can be (see RouteRecorder); null otherwise. */
        val route: RouteRecorder.Recorded? = null,
    ) : AgentEvent
    data class Usage(val step: Int, val inputTokens: Int, val outputTokens: Int, val millis: Long, val cachedTokens: Int = 0) : AgentEvent
    data class Finished(val summary: String) : AgentEvent
    /** [code]: the model error's code, when a model call is what failed. */
    data class Failed(val message: String, val code: String? = null) : AgentEvent
    data object Cancelled : AgentEvent
}

/**
 * [instructions] is this run's system prompt (personalization included, see [AgentPrompt.build]); it and the tools
 * stay stable until a user correction changes the lookup scope. Per-message context goes in [run]'s note.
 * [appTips] returns a note of earlier successful ways to work in an app, or null; it is asked once per app, the
 * first time the run sees that app's screen, and the note is added to the input right after.
 */
class AgentLoop(
    private val model: ModelClient,
    private val executor: ToolExecutor,
    private val steering: SteeringQueue,
    private val maxSteps: Int = 150,
    private val instructions: String = AgentPrompt.INSTRUCTIONS,
    private val appTips: (suspend (packageName: String) -> String?)? = null,
    /** Receives each step's [StepTimings] (logged to logcat by the app); null = not measured. */
    private val onTimings: ((StepTimings) -> Unit)? = null,
    /** The fast helper model behind `delegate`; null = the tool is not offered and the main model does everything. */
    helperModel: ModelClient? = null,
    /**
     * Input size (characters of text and reasoning) above which older parts of the run are cut down (see
     * [compact]); about a third to half of the model's window, so a long task never reaches the limit.
     */
    private val inputBudgetChars: Int = INPUT_BUDGET_CHARS,
    /** Jitter for retry waits (tests pass a seeded one). */
    private val random: kotlin.random.Random = kotlin.random.Random.Default,
    /** Lets the model note what it saw after an action, on a model call the run already makes. */
    private val describePreviousStep: Boolean = true,
    /**
     * Saved routes (flows that worked, replayed in one step with run_route); null = none are offered or learned. A
     * run that finishes well hands its own route to the runner with [AgentEvent.DeviceTaskDone].
     */
    private val routes: com.deep.dive.memory.AppRouteStore? = null,
    /** Preloaded matching routes for this request (loaded in parallel with run setup); null falls back to querying [routes]. */
    private val preloadedRoutes: List<com.deep.dive.memory.AppRoute>? = null,
    /** Same backend with lower overhead for a small, explicitly ordered list read. */
    private val lookupModel: ModelClient? = null,
    /** Bounded observations for read-only questions about this run. */
    private val onEvidence: ((String) -> Unit)? = null,
) {
    private val helper = helperModel?.let { Helper(it, executor) }

    /**
     * The tools offered to the main model: delegate whenever there is a helper, the step note unless step notes
     * are off, and run_route when routes are kept. Small list reads have their own stable subset. Steering
     * can expand the task, so the next call after a correction always has the full set again.
     */
    private val tools = executor.specs
        .filter { (it.name != "delegate" || helper != null) && (it.name != StepNoteModule.NAME || describePreviousStep) } +
        listOfNotNull(RouteReplay.SPEC.takeIf { routes != null })

    /**
     * Runs one user [message] on top of the earlier conversation [history]. With [observeFirst] the current
     * screen is added up front (side-button sheet); otherwise the model starts without one and the screen is
     * only read when a tool needs it. [images] are the photos attached to [message]; they go with the first
     * model call only. [attached] says the message carries attachments (photos or file text): content the user
     * did not write, so the run is marked as having seen third-party text (remember then saves only a guess).
     * [note] is per-message app context (the matching memories), sent as a developer message just before
     * [message] so the instructions stay the same and the prompt cache hits.
     *
     * Events are emitted synchronously: the collector has handled one (e.g. [AgentEvent.DeviceUse]) before the
     * loop moves on. Cancelling the collector cancels any in-flight model call or tool; the flow ends with
     * CancellationException.
     */
    fun run(
        history: List<InputItem>,
        message: String,
        observeFirst: Boolean,
        images: List<InputItem.UserImage> = emptyList(),
        attached: Boolean = images.isNotEmpty(),
        note: String? = null,
        resultCount: Int? = null,
    ): Flow<AgentEvent> = flow {
        AppLog.i(LOG) {
            "the agent starts: ${message.lineSequence().first()}\n$message\n\nup to $maxSteps steps, ${history.size} earlier items, ${images.size} photos, " +
                "looks at the screen first: $observeFirst, helper: ${helper != null}, third-party text so far: ${executor.thirdPartySeen}\n\nnote: ${note ?: "none"}"
        }
        val failure = try {
            if (attached) executor.markThirdParty()
            // The user's own words, which a send's user_authorized is checked against once the run read other text.
            // A message with attachments may carry file text the user did not write, so it does not count.
            if (!attached) executor.userSaid(message)
            loop(history, message, observeFirst, images, note, resultCount)
            return@flow
        } catch (e: CancellationException) {
            AppLog.i(LOG) { "the agent was cancelled: $e" }
            throw e
        } catch (e: ServiceUnavailableException) {
            AppLog.e(LOG, e) { "the accessibility service went away" }
            AgentEvent.Failed(tr("Accessibility service was turned off", "접근성 서비스가 꺼졌어요"))
        } catch (e: Fail) {
            AppLog.e(LOG, e) { "the agent failed: ${e.message} (code ${e.code})" }
            AgentEvent.Failed(e.message, e.code)
        } catch (e: Exception) {
            AppLog.e(LOG, e) { "the agent failed on an unexpected error" }
            AgentEvent.Failed(tr("Error: ${e.message}", "오류: ${e.message}"))
        } finally {
            steering.close()
        }
        emit(failure)
    }.onEach(::logEvent)

    // Outside loop(): that method is large enough that more code in it is a risk on the device (see AgentRunner.run).

    /** What the run tells the app. Streamed text is left out: the model's log has each answer whole. */
    private fun logEvent(event: AgentEvent) {
        when (event) {
            is AgentEvent.TextDelta, is AgentEvent.Usage, AgentEvent.Thinking -> Unit
            is AgentEvent.Failed -> AppLog.e(LOG) { "told the app: $event" }
            else -> AppLog.d(LOG) { "told the app: ${event.toString().take(LOG_EVENT_CHARS)}" }
        }
    }

    private fun logStep(step: Int, input: List<InputItem>) =
        AppLog.i(LOG) { "── step $step ── ${input.size} items, ${inputSize(input)} characters so far" }

    private fun logRestart(times: Int) =
        AppLog.d(LOG) { "the screen changed while the model was thinking (time $times): its answer is dropped and it is shown the new screen" }

    private fun logNotRun(call: InputItem.FunctionCall, why: String) = AppLog.w(LOG) { "${call.name} ${call.argumentsJson}\n$why" }

    private fun logOverflow(error: ModelException, again: Boolean) =
        AppLog.w(LOG) { "the input is too long for the model (${error.message})" + if (again) "; still too long after cutting it down" else "; cutting it down and trying again" }

    private class Fail(override val message: String, val code: String? = null) : Exception(message)

    private suspend fun FlowCollector<AgentEvent>.loop(
        history: List<InputItem>,
        message: String,
        observeFirst: Boolean,
        images: List<InputItem.UserImage>,
        note: String?,
        resultCount: Int?,
    ) {
        val input = ArrayList<InputItem>(history)
        val progress = StepProgress { emit(it) }
        val observations = StepObservations(describePreviousStep)
        note?.takeIf { it.isNotBlank() }?.let { input += InputItem.DeveloperText(it) }
        // Routes that match the request, listed once before it.
        routes?.let { r ->
            val offered = preloadedRoutes ?: runCatching { r.topRoutes(message, ROUTES_OFFERED) }.getOrDefault(emptyList())
            // Its labels come from apps' screens: the user role, like app tips, never the developer's.
            com.deep.dive.memory.AppRoutes.note(offered)?.let { input += InputItem.UserText(it) }
        }
        input += InputItem.UserText(message, images)
        // Where the newest full screen tree is in the input and that screen; older ones are cut to a one-line digest.
        // Only results that carry a screen (ToolResult.screen) count, never text that merely looks like one.
        var screenAt = -1
        var shownScreen: CompressedScreen? = null
        fun addOutput(item: InputItem, screen: CompressedScreen?) {
            if (screen != null) {
                // A redacted or tree-only observation must also retire the preceding screenshot.
                for (i in input.indices) {
                    if (input[i] is InputItem.UserImage) input[i] = InputItem.UserText(OMITTED_SCREENSHOT)
                }
                shownScreen?.let { if (screenAt >= 0) input[screenAt] = elideScreen(input[screenAt], it) }
                screenAt = input.size
                shownScreen = screen
            }
            input += item
            onEvidence?.let { record ->
                val observed = if (screen == null) item else elideScreen(item, screen)
                screenText(observed)?.let(record)
            }
        }
        // Where the run has been: a revisited screen says so, and the same step going round in a loop is named,
        // then refused (see ScreenJournal).
        val journal = ScreenJournal()
        val navigation = ListNavigation()
        val switches = AppSwitches()
        var lookup = resultCount?.takeIf { it > 0 }?.let(::ScreenLookup)
        // This run's steps as a route to replay next time (see RouteRecorder).
        val recorder = RouteRecorder()
        fun annotate(output: String, step: Int, action: String, screen: CompressedScreen?, from: CompressedScreen? = null): String {
            val seen = screen?.let { journal.revisit(step, action, it, from) } ?: return output
            if ("\nLoop: " in seen) recorder.loopSeen()
            return ScreenJournal.withNote(output, seen)
        }
        // The latest screen the model has seen; null until it has seen one.
        var current: CompressedScreen? = null
        var deviceUsed = false
        // The run worked inside an app, instead of only opening one (see stayHonoured).
        var worked = false
        // Apps whose tips were already looked up, and the device actions taken in each app (for a new tip).
        val tipped = HashSet<String>()
        val actions = LinkedHashMap<String, MutableList<String>>()
        if (observeFirst) {
            emit(AgentEvent.DeviceUse)
            deviceUsed = true
            val observed = executor.observe()
            current = observed.screen ?: throw Fail(tr("Error: couldn't read the screen", "오류: 화면을 읽지 못했어요"))
            journal.revisit(0, "start", observed.screen)
            addOutput(InputItem.UserText(observed.output), observed.screen)
            observed.screenshot?.let { addImage(input, it) }
            addTips(input, observed.screen, tipped)
        }

        // Where each step's items start in the input (for compaction: the last few steps are kept whole).
        val stepStarts = ArrayList<Int>()

        /**
         * Cuts down everything before the last [keepSteps] steps: the model's older reasoning is dropped, and older
         * tool results other than screens and the latest plan are cut to their first lines. It runs rarely and in
         * one large cut (only when the input passed the budget, down to well below it), so the cached prompt
         * prefix stays the same between cuts. Returns whether anything changed.
         */
        fun compact(keepSteps: Int): Boolean {
            val keepFrom = stepStarts.getOrNull(stepStarts.size - keepSteps) ?: return false
            val names = input.filterIsInstance<InputItem.FunctionCall>().associate { it.callId to it.name }
            val lastPlan = input.indexOfLast { it is InputItem.FunctionOutput && names[it.callId] == PlanModule.NAME }
            val out = ArrayList<InputItem>(input.size)
            val moved = IntArray(input.size + 1)
            var changed = false
            for ((i, item) in input.withIndex()) {
                moved[i] = out.size
                if (i >= keepFrom || i == lastPlan || i == screenAt || item is InputItem.UserImage) {
                    out += item
                    continue
                }
                when {
                    item is InputItem.Reasoning -> changed = true
                    item is InputItem.FunctionOutput && item.output.length > TRIM_HEAD_CHARS + TRIMMED.length -> {
                        out += item.copy(output = head(item.output, TRIM_HEAD_CHARS) + TRIMMED)
                        changed = true
                    }
                    else -> out += item
                }
            }
            moved[input.size] = out.size
            if (!changed) return false
            if (screenAt >= 0) screenAt = moved[screenAt]
            for (k in stepStarts.indices) stepStarts[k] = moved[stepStarts[k]]
            input.clear()
            input.addAll(out)
            return true
        }

        /** When the input passed the budget: compacts it to well below, keeping as many recent steps as that allows. */
        fun trimToBudget() {
            if (inputSize(input) <= inputBudgetChars) return
            var keep = KEEP_STEPS
            while (true) {
                compact(keep)
                if (inputSize(input) <= inputBudgetChars * TRIM_TARGET || keep <= MIN_KEEP_STEPS) return
                keep = maxOf(MIN_KEEP_STEPS, keep / 2)
            }
        }

        var step = 0
        // The screen of the last step may still change (see Speculation); the next model call watches it.
        var watch = executor.takeWatch()
        steps@ while (true) {
            if (addSteering(input)) {
                navigation.reset()
                switches.reset()
                lookup = null
            }
            if (step >= maxSteps) throw Fail(tr("Step limit exceeded", "단계 한도 초과"))
            step++
            logStep(step, input)
            emit(AgentEvent.Thinking)
            trimToBudget()

            val started = System.nanoTime()
            var restarts = 0
            var overflowRetried = false
            var turn: ModelTurn
            val acceptedInputChars: Int
            while (true) {
                val request = observations.requestInput(input)
                val attemptStarted = System.nanoTime()
                val next = try {
                    streamTurn(request, watch.takeIf { restarts < Speculation.MAX_RESTARTS }, lookup, current)
                } catch (_: Steered) {
                    AppLog.i(LOG) { "new instruction interrupted inference; replanning before the next action" }
                    step--
                    continue@steps
                } catch (e: Overflow) {
                    logOverflow(e.error, overflowRetried)
                    // Too long for the model after all: cut down to the last couple of steps and try once more.
                    if (overflowRetried || !compact(MIN_KEEP_STEPS)) throw Fail(ModelRetry.message(e.error))
                    overflowRetried = true
                    emit(AgentEvent.TextReset)
                    continue
                }
                if (next != null) {
                    turn = next
                    acceptedInputChars = (lookup?.prompt(instructions) ?: instructions).length + textSize(request)
                    break
                }
                // The screen changed after the model was sent it: show the new one and ask again.
                restarts++
                logRestart(restarts)
                val observed = executor.refreshWatched(checkNotNull(watch), attemptStarted)
                observations.refresh(if (executor.canDescribeScreen(observed)) observed.screen else null, treeOnly = observed.screenshot == null)
                observed.screen?.let { current = it }
                addOutput(InputItem.UserText(SCREEN_CHANGED + observed.output.removePrefix("# Screen\n")), observed.screen)
                observed.screenshot?.let { addImage(input, it) }
                watch = executor.takeWatch()
                if (steering.pending()) {
                    step--
                    continue@steps
                }
            }
            watch = null
            val runs = runnable(turn.calls)
            // A call after finish won't run, including when steering supersedes that finish.
            val finishAt = runs.indexOfFirst { it.name == "finish" }
            progress.accept(observations, if (finishAt < 0) runs else runs.take(finishAt + 1), turn.text)
            // Attached photos go with the first model call only; later steps carry the model's own reading of them.
            if (step == 1) dropAttachedImages(input)
            val millis = (System.nanoTime() - started) / 1_000_000
            turn.usage?.let { emit(AgentEvent.Usage(step, it.inputTokens, it.outputTokens, millis, it.cachedTokens)) }
            val timing = StepTimings(
                step, millis, turn.firstByteMs, turn.firstOutputMs, turn.usage?.inputTokens,
                acceptedInputChars, restarts = restarts,
            )
            executor.clock.reset()
            val toolsStarted = System.nanoTime()
            val toolNames = ArrayList<String>()
            fun reportTimings() {
                val report = onTimings ?: return
                val c = executor.clock
                report(
                    timing.copy(
                        tools = toolNames, toolMs = (System.nanoTime() - toolsStarted) / 1_000_000,
                        settleMs = c.settleMs, settle = c.settle, readMs = c.readMs, shotMs = c.shotMs,
                        screenChars = c.screenChars,
                    ),
                )
            }
            if (turn.citations.isNotEmpty() || turn.searches.isNotEmpty()) {
                executor.markThirdParty()
                emit(AgentEvent.Sources(turn.citations, turn.searches))
            }

            stepStarts += input.size
            if (turn.calls.isEmpty()) {
                reportTimings()
                // An empty reply is a fault (a response we failed to read), never a silent success.
                val text = turn.text ?: throw Fail(tr("Error: the model's reply was empty. Please try again", "오류: 모델 답이 비어 있어요. 다시 시도해 주세요"))
                // The user wrote while this answer was being written: it goes on with the new instruction.
                if (!steering.closeIfEmpty()) {
                    input += turn.reasoning
                    emit(AgentEvent.Log(text))
                    input += InputItem.AssistantText(text)
                    continue
                }
                emit(AgentEvent.Finished(text))
                return
            }
            // The model's own reasoning goes back in, so the next step remembers its plan and what it tried.
            input += turn.reasoning
            if (turn.text != null) {
                emit(AgentEvent.Log(turn.text))
                input += InputItem.AssistantText(turn.text)
            }
            var ended = false
            var finishedTurn = false
            var blockParallelFinish = false
            // Fan out independent read-only data tool calls concurrently when a turn asks for several lookups at once.
            val parallelReads = runs.filter { it.name in PARALLEL_READ_TOOLS }
            val prefetched: IdentityHashMap<InputItem.FunctionCall, Pair<Int?, Deferred<ToolResult>>>? =
                if (parallelReads.size >= 2) {
                    IdentityHashMap<InputItem.FunctionCall, Pair<Int?, Deferred<ToolResult>>>(parallelReads.size)
                } else null
            coroutineScope {
                if (prefetched != null) {
                    for (readCall in parallelReads) {
                        val desc = describe(readCall, current)
                        val id = if (readCall.name !in QUIET_TOOLS) progress.start(desc) else null
                        val deferred = async {
                            executor.execute(readCall, current, onFact = { progress.recordFact(id, it) })
                        }
                        prefetched[readCall] = id to deferred
                    }
                }
                for (call in turn.calls) {
                    // Parallel calls exist so a plan update or data lookups can ride along with the action; any other
                    // screen action after the first is sent back unrun, since it was chosen on a screen that is gone.
                    // After a finish that the user's new instruction overrode, the rest of the turn is not run either.
                    if (ended || runs.none { it === call }) {
                        input += call
                        logNotRun(call, if (ended) AFTER_FINISH else ONE_ACTION)
                        addOutput(InputItem.FunctionOutput(call.callId, if (ended) AFTER_FINISH else ONE_ACTION), null)
                        continue
                    }
                    // A correction can arrive during inference. Don't dispatch a now-stale phone action
                    // before the model has seen it. Already dispatched actions are never replayed.
                    if (steering.pending() && call.name in SUPERSEDED_BY_STEERING) {
                        input += call
                        addOutput(InputItem.FunctionOutput(call.callId, AFTER_FINISH), null)
                        continue
                    }
                    // Never execute finish blindly in the same turn as a failed or unverified mutating tool call.
                    if (call.name == "finish" && blockParallelFinish) {
                        input += call
                        logNotRun(call, REVIEW_BEFORE_FINISH)
                        addOutput(InputItem.FunctionOutput(call.callId, REVIEW_BEFORE_FINISH), null)
                        continue
                    }
                    if (!deviceUsed && (call.name in ToolExecutor.DEVICE_TOOLS || call.name == "delegate")) {
                        // Before the helper's first look as well: the touch blocker and the service check come first.
                        emit(AgentEvent.DeviceUse)
                        deviceUsed = true
                    }
                    if (call.name in WORK_TOOLS) worked = true
                    // finish is reported once, by the Finished event below; a card shows itself.
                    val description = describe(call, current)
                    val tipDescription = if (Lang.korean) description else describe(call, current, korean = true)
                    // The same step on the same screen that already went round twice is not run a third time.
                    // Disambiguate unlabeled or duplicate-label indices in journalAction so distinct buttons never collide.
                    val journalAction = when {
                        call.name == "open_uri" -> describe(call, current, chatLabel = false)
                        call.name in LOOP_GUARDED -> journalActionFor(call, current, description)
                        else -> description
                    }
                    val refusal = switches.refusal(call, current) ?: navigation.refusal(call, current)
                        ?: if (call.name in LOOP_GUARDED) journal.loopRefusal(journalAction, current) else null
                    if (refusal != null) {
                        if (call.name in LIST_MOVES) lookup?.blocked()
                        recorder.loopSeen()
                        logNotRun(call, refusal)
                        input += call
                        addOutput(InputItem.FunctionOutput(call.callId, refusal), null)
                        continue
                    }
                    val pre = prefetched?.get(call)
                    // A refused call did nothing, so it gets no row.
                    val actionId = if (pre != null) pre.first else if (call.name !in QUIET_TOOLS) progress.start(description) else null

                    val screenBefore = current
                    val before = current?.packageName
                    toolNames += call.name
                    if (call.name == "delegate" && helper != null) {
                        navigation.reset()
                        switches.reset()
                        input += call
                        if (!helper.available) {
                            addOutput(InputItem.FunctionOutput(call.callId, HELPER_DOWN), null)
                            continue
                        }
                        val r = runHelper(helper, call, step, progress, observations, current)
                        recorder.step(call, screenBefore, Helper.output(r))
                        addOutput(InputItem.FunctionOutput(call.callId, annotate(Helper.output(r), step, description, r.screen)), r.screen)
                        r.screenshot?.let { addImage(input, it) }
                        r.screen?.let { current = it }
                        continue
                    }
                    val onFact: suspend (ActionFact) -> Unit = { progress.recordFact(actionId, it) }
                    val result = when {
                        pre != null -> pre.second.await().also { recorder.step(call, screenBefore, it.output) }
                        call.name == RouteReplay.TOOL && routes != null ->
                            withActionFacts(onFact) { record -> RouteReplay.run(call, current, routes, executor, recorder, record) }
                        else ->
                            executor.execute(call, current, onFact = onFact)
                                .also { recorder.step(call, screenBefore, it.output) }
                    }
                    if (call.name != "finish" && call.name != "update_plan" && call.name !in QUIET_TOOLS) {
                        val failedOrBlocked = result.output.startsWith("ERROR") || result.output.startsWith("CANCELLED") ||
                            result.output.startsWith("DECLINED") || result.output.startsWith("STOPPED") ||
                            result.fact == ActionFact.Failed || result.fact == ActionFact.Permission ||
                            result.fact == ActionFact.Declined
                        if (failedOrBlocked || call.name in MUTATING_NON_SINGLE_TOOLS) {
                            blockParallelFinish = true
                        }
                    }
                    progress.complete(actionId, call.name, result, observations)
                    result.plan?.let { emit(AgentEvent.PlanUpdated(it)) }
                    // Debug builds only: arguments and outputs carry typed text, messages and screen contents.
                    if (BuildConfig.DEBUG) {
                        TRACE.info("step=$step call=${call.name} args=${call.argumentsJson.take(300)} -> ${result.output.take(1500).replace('\n', '|')}")
                    }
                    // The user wrote while the run was finishing: it goes on with the new instruction instead.
                    val overridden = result.finishedSummary != null && !steering.closeIfEmpty()
                    val output = if (overridden) NOT_FINISHED else result.output
                    input += call
                    if (call.name in TIP_ACTIONS && result.fact.canObserve) lookup?.moved()
                    navigation.record(call, screenBefore, result)
                    switches.record(call, screenBefore, result)
                    val from = screenBefore.takeIf { call.name in LOOP_GUARDED }
                    addOutput(InputItem.FunctionOutput(call.callId, annotate(output, step, journalAction, result.screen, from)), result.screen)
                    result.screenshot?.let { addImage(input, it) }
                    result.screen?.let { current = it }
                    result.remembered?.let { emit(AgentEvent.Remembered(it)) }
                    result.forgotten?.let { emit(AgentEvent.Forgot(it)) }
                    if (appTips != null && call.name in TIP_ACTIONS &&
                        !result.output.startsWith("ERROR") && !result.output.startsWith("CANCELLED")
                    ) {
                        // Opening an app (or a batch that opened an app) counts for the app it opened; others for before.
                        val pkg = when {
                            call.name == "open_app" || call.name == "open_uri" -> current?.packageName
                            call.name == "batch" && (before == null || "\"open_app\"" in call.argumentsJson) -> current?.packageName ?: before
                            else -> before
                        }
                        val stepText = tipStep(call, screenBefore, tipDescription)
                        if (pkg != null && pkg !in NO_TIP_PACKAGES && stepText != null) actions.getOrPut(pkg) { ArrayList() } += stepText
                    }
                    addTips(input, result.screen, tipped)
                    if (appTips != null && result.finishedSummary != null && result.finishedOk && !overridden) {
                        // The app with the most actions; the later one on a tie.
                        actions.entries.toList().asReversed().maxWithOrNull(compareBy { it.value.size })
                            ?.let { (pkg, list) ->
                                emit(AgentEvent.DeviceTaskDone(pkg, list.toList(), result.finishedSummary, route = recorder.route().takeIf { routes != null }))
                            }
                    }
                    if (result.finishedSummary != null) {
                        if (overridden) {
                            ended = true
                            continue
                        }
                        reportTimings()
                        emit(AgentEvent.Finished(result.finishedSummary))
                        finishedTurn = true
                        break
                    }
                }
            }
            if (finishedTurn) return
            watch = executor.takeWatch()
            reportTimings()
        }
    }

    /** Adds the user's instructions sent while the run works, as user messages; they count as the user's words. */
    private fun addSteering(input: MutableList<InputItem>): Boolean {
        val pending = steering.drain()
        for (text in pending) {
            executor.userSaid(text)
            input += InputItem.UserText(STEERING_PREFIX + text)
        }
        return pending.isNotEmpty()
    }

    /** Characters of text and reasoning in [input] (images not counted), for the trim budget. */
    private fun inputSize(input: List<InputItem>): Int = textSize(input) + input.sumOf {
        if (it is InputItem.Reasoning) ((it.raw["encrypted_content"] as? JsonPrimitive)?.content?.length ?: it.raw.toString().length) else 0
    }

    /** The first [max] characters of [s], never ending in half of a surrogate pair. */
    private fun head(s: String, max: Int): String {
        val cut = s.take(max)
        return if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut.dropLast(1) else cut
    }

    /** Runs [call] (a delegate) on [helper], showing each helper action as a progress line. */
    private suspend fun FlowCollector<AgentEvent>.runHelper(
        helper: Helper, call: InputItem.FunctionCall, step: Int, progress: StepProgress, observations: StepObservations,
        current: CompressedScreen?,
    ): Helper.Result {
        val args = try {
            Json.parseToJsonElement(call.argumentsJson) as? JsonObject
        } catch (e: Exception) {
            null
        }
        val task = (args?.get("task") as? JsonPrimitive)?.content
        if (task.isNullOrBlank()) return Helper.Result(false, "ERROR: task required", null, 0, 0)
        val doneWhen = (args["done_when"] as? JsonPrimitive)?.content
        val steps = ((args["max_steps"] as? JsonPrimitive)?.content?.toIntOrNull() ?: Helper.DEFAULT_STEPS)
            .coerceIn(1, Helper.MAX_STEPS)
        val parent = progress.start(tr("Quick helper: ${task.take(60)}", "빠른 도우미: ${task.take(60)}"))
        // The helper is asked nothing, so its requests carry no extra text. Its last action can still be described,
        // by the main model, when the helper stopped right after it (the hand-over below).
        val helperObservations = StepObservations(describePreviousStep, fromHelper = true)
        val result = helper.run(
            task, doneWhen, steps,
            onAction = { c, screen -> progress.start("⚡ " + describe(c, screen)) },
            progress = progress, observations = helperObservations,
            onUsage = { u -> emit(AgentEvent.Usage(step, u.inputTokens, u.outputTokens, 0, u.cachedTokens)) },
            steering = steering,
            random = random,
            initialScreen = current,
        )
        val handedOff = helperObservations.transferTo(observations, result.screen)
        emit(AgentEvent.StepDetail(parent, if (result.ok) tr("The helper handed the task back to the main assistant.", "도우미가 메인 AI에 작업을 다시 넘겼어요.")
            else tr("The helper stopped before finishing its part.", "도우미가 맡은 작업을 마치기 전에 멈췄어요.")))
        val label = if (handedOff) observations.targetLabel else null
        return if (label == null) result else result.copy(report = result.report + "\nLast helper control label: " + JsonPrimitive(label))
    }

    /** The text of an item that can carry a screen tree (a tool result or the first observation). */
    private fun screenText(item: InputItem): String? = when (item) {
        is InputItem.FunctionOutput -> item.output
        is InputItem.UserText -> item.text
        else -> null
    }

    /** [item] with [screen]'s tree replaced by its one-line digest; the result line before it stays. */
    private fun elideScreen(item: InputItem, screen: CompressedScreen): InputItem {
        val text = screenText(item) ?: return item
        val tree = screen.text
        if (tree.isEmpty() || !text.endsWith(tree)) return item
        val cut = text.dropLast(tree.length) + ScreenJournal.digest(screen)
        return when (item) {
            is InputItem.FunctionOutput -> item.copy(output = cut)
            is InputItem.UserText -> item.copy(text = cut)
            else -> item
        }
    }

    /** Characters of text in [input] (images not counted), for the timing log. */
    private fun textSize(input: List<InputItem>): Int = input.sumOf {
        when (it) {
            is InputItem.UserText -> it.text.length
            is InputItem.AssistantText -> it.text.length
            is InputItem.DeveloperText -> it.text.length
            is InputItem.FunctionCall -> it.argumentsJson.length
            is InputItem.FunctionOutput -> it.output.length
            is InputItem.UserImage -> 0
            is InputItem.Reasoning -> 0
        }
    }

    /**
     * Calls the model while forwarding its text deltas as [AgentEvent.TextDelta]. The callback may run on another
     * thread and cannot emit, so deltas (and [AgentEvent.Searching]) go through a channel that this coroutine
     * drains; all of a turn's deltas are emitted before the turn is returned. A retry after deltas were sent
     * emits [AgentEvent.TextReset], in order.
     */
    /**
     * One model call, streaming its text and searches as events. With [watch], the live screen is compared with the
     * one the model was sent for [ScreenWatch.windowMs]; if it changes within that time, the call is cancelled and this
     * returns null (the caller shows the new screen and asks again).
     */
    private suspend fun FlowCollector<AgentEvent>.streamTurn(
        input: List<InputItem>, watch: ScreenWatch?, lookup: ScreenLookup?, shown: CompressedScreen?,
    ): ModelTurn? = coroutineScope {
        val events = Channel<AgentEvent>(Channel.UNLIMITED)
        val streamed = AtomicBoolean(false)
        val changed = AtomicBoolean(false)
        val watching = AtomicBoolean(watch != null)
        val turn = async {
            try {
                callModel(
                    input, lookup,
                    onTextDelta = {
                        streamed.set(true)
                        events.trySend(AgentEvent.TextDelta(it))
                    },
                    onSearch = {
                        // Search results are text the user did not write (see ToolExecutor.markThirdParty).
                        executor.markThirdParty()
                        streamed.set(true)
                        events.trySend(AgentEvent.Searching(it))
                    },
                    onRetry = { if (streamed.getAndSet(false)) events.trySend(AgentEvent.TextReset) },
                )
            } finally {
                events.close()
            }
        }
        // The live text's hash last found to match the shown screen apart from digits (a ticking clock).
        val same = AtomicReference(watch?.hash)
        val results by lazy { if (lookup != null) shown?.listReading() else null }
        val eventDriven = executor.hasEventWaiter()
        val loading = shown?.loading == true
        val lastCheckedRev = AtomicLong(if (eventDriven && watch != null) watch.revision else Long.MIN_VALUE)
        /** List reads retain numeric values. Elsewhere the usual watch ignores ticking digits. */
        suspend fun differs(w: ScreenWatch): Boolean? {
            val live = executor.liveScreenHash() ?: return null
            if (live == w.hash || live == same.get()) return false
            val print = w.print ?: return true
            val screen = executor.peek()
            val compressedHash = screen.text.hashCode()
            val prior = results
            if (prior != null) {
                if (prior != screen.listReading()) return true
            } else if (ScreenJournal.treeFingerprint(screen) != print) return true
            same.set(live)
            if (compressedHash != live) same.set(compressedHash)
            return false
        }
        val watcher = watch?.let { w ->
            launch {
                var rev = w.revision
                val deadlineNs = System.nanoTime() + w.windowMs * 1_000_000L
                var lastCheckNs = 0L
                withTimeoutOrNull(w.windowMs) {
                    while (true) {
                        val leftMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)
                        // A spinner's last update can be filtered as animation. Sample only the tree
                        // while it is visible, even when the app sends no further accessibility event.
                        val waitMs = if (loading) minOf(leftMs, Speculation.LOADING_POLL_MS) else leftMs
                        val eventArrived = executor.awaitScreenChange(rev, waitMs)
                        if (eventArrived == true) {
                            // First event wakes after a short coalesce; subsequent events on noisy pages stay
                            // throttled to POLL_MS so carousels don't hammer tree reads.
                            val sinceLastMs = if (lastCheckNs == 0L) Speculation.POLL_MS else (System.nanoTime() - lastCheckNs) / 1_000_000L
                            val pauseMs = maxOf(Speculation.EVENT_COALESCE_MS, Speculation.POLL_MS - sinceLastMs)
                            delay(pauseMs)
                            rev = executor.liveScreenRevision()
                        } else if (eventArrived == null) {
                            delay(Speculation.POLL_MS)
                        } else if (waitMs == leftMs) break
                        lastCheckNs = System.nanoTime()
                        val different = differs(w)
                        if (different == null) {
                            if (loading) continue
                            break
                        }
                        if (different) {
                            changed.set(true)
                            turn.cancel()
                            break
                        }
                        if (eventDriven) lastCheckedRev.set(rev)
                    }
                }
                watching.set(false)
            }
        }
        for (event in events) emit(event)
        val result = try {
            turn.await()
        } catch (e: CancellationException) {
            // Only the watcher's own cancel is absorbed; a Stop that lands at the same moment still stops the run.
            if (!changed.get() || !isActive) throw e
            null
        } finally {
            watcher?.cancelAndJoin()
        }
        // Still inside the window: one last look before acting on what the model decided.
        if (result != null && watch != null && watching.get()) {
            val alreadyVerified = !loading && eventDriven && executor.liveScreenRevision() == lastCheckedRev.get()
            if (!alreadyVerified && differs(watch) == true) changed.set(true)
        }
        if (changed.get() || result == null) {
            if (streamed.get()) emit(AgentEvent.TextReset)
            if (!changed.get()) throw Steered()
            null
        } else {
            result
        }
    }


    private class Steered : Exception()

    private suspend fun callModel(
        input: List<InputItem>,
        lookup: ScreenLookup?,
        onTextDelta: (String) -> Unit,
        onSearch: (WebSearchCall) -> Unit,
        onRetry: () -> Unit,
    ): ModelTurn? = try {
        val client = if (lookup != null && lookupModel != null) lookupModel else model
        val offered = when {
            lookup == null -> tools
            lookup.reportOnly -> executor.lookupSpecs.filter { it.name == "finish" }
            else -> executor.lookupSpecs
        }
        val prompt = lookup?.prompt(instructions) ?: instructions
        steering.whileCurrent {
            ModelRetry.call(onRetry, random) { client.next(prompt, input, offered, onTextDelta, onSearch) }
        }
    } catch (e: ModelException) {
        val status = e.status
        when {
            status == 401 || status == 403 -> throw Fail(e.message ?: tr("Authentication failed", "인증에 실패했어요"), e.code)
            ModelRetry.contextOverflow(e) -> throw Overflow(e)
            else -> throw Fail(ModelRetry.message(e), e.code)
        }
    }

    /** The input no longer fits the model's window; the loop compacts it and tries once more. */
    private class Overflow(val error: ModelException) : Exception(error.message)

    /** Adds the tip note for [screen]'s app the first time the run sees that app. */
    private suspend fun addTips(input: MutableList<InputItem>, screen: CompressedScreen?, tipped: MutableSet<String>) {
        val lookup = appTips ?: return
        val pkg = screen?.packageName ?: return
        if (pkg in NO_TIP_PACKAGES || !tipped.add(pkg)) return
        val note = try {
            lookup(pkg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return
        input += InputItem.UserText(note)
    }

    /** Replaces the image parts of user messages with one "[photo]" mark each, keeping the text. */
    private fun dropAttachedImages(input: MutableList<InputItem>) {
        for (i in input.indices) {
            val item = input[i]
            if (item is InputItem.UserText && item.images.isNotEmpty()) {
                val marks = List(item.images.size) { PHOTO_MARK }.joinToString(" ")
                input[i] = InputItem.UserText(if (item.text.isEmpty()) marks else "$marks ${item.text}")
            }
        }
    }

    private fun addImage(input: MutableList<InputItem>, bytes: ByteArray) {
        input += InputItem.UserImage(Base64.getEncoder().encodeToString(bytes), "image/jpeg")
    }

    /**
     * How an action is kept in an app tip. Typed text never is: type_text becomes "입력" plus the field's hint or
     * name, and a field that looks like a code or secret (OTP, PIN, 인증번호, ...) is left out. A link keeps only
     * its scheme and host. Null = leave the step out.
     */
    private fun tipStep(call: InputItem.FunctionCall, screen: CompressedScreen?, description: String): String? {
        val args = try {
            Json.parseToJsonElement(call.argumentsJson) as? JsonObject
        } catch (e: Exception) {
            null
        }
        return when (call.name) {
            "type_text" -> {
                val node = (args?.get("index") as? JsonPrimitive)?.intOrNull?.let { screen?.elements?.get(it) }
                val hay = listOfNotNull(node?.hint, node?.contentDescription, node?.viewId).joinToString(" ")
                if (node?.password == true || SECRET_FIELD.containsMatchIn(hay)) return null
                val label = listOfNotNull(node?.hint, node?.contentDescription).firstOrNull { it.isNotBlank() }
                    ?: node?.viewId?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                if (label != null) "입력: ${label.trim().take(30)}" else "입력"
            }
            "open_uri" -> {
                val uri = (args?.get("uri") as? JsonPrimitive)?.content.orEmpty()
                val head = Regex("^[A-Za-z][A-Za-z0-9+.-]*:(//[^/?#]*)?").find(uri)?.value
                if (head != null) "링크 열기: $head" else "링크 열기"
            }
            // A batch may type; keep only that it was one.
            "batch" -> VERBS["batch"]?.second
            else -> description
        }
    }

    /** The optional label is presentation text. The URI goes to the device even if its label is unusable. */
    private fun openLinkLabel(args: JsonObject?): String? {
        val label = (args?.get("label") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: return null
        if (label.codePointCount(0, label.length) > MAX_LINK_LABEL_LENGTH || !label.codePoints().anyMatch(Character::isLetter)) return null
        if (label.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return null
        val uri = (args["uri"] as? JsonPrimitive)?.content?.trim()
        if (!uri.isNullOrEmpty() && label.contains(uri, ignoreCase = true)) return null
        return label.takeUnless { LINK_IN_LABEL.containsMatchIn(it) }
    }

    /** Web links identify a host. App links may instead put a command or a recipient in their authority. */
    private fun openLinkHost(raw: String): String? {
        val uri = try {
            URI(raw)
        } catch (_: URISyntaxException) {
            // URI rejects spaces and "|", which browsers accept in web links.
            return raw.toHttpUrlOrNull()?.host
        }
        if (uri.rawAuthority == null) return null
        return when (uri.scheme?.lowercase()) {
            "http", "https" -> raw.toHttpUrlOrNull()?.host
            null, "tel", "sms", "smsto", "mms", "mmsto", "mailto", "sip", "sips", "geo", "file", "content" -> null
            else -> uri.host?.lowercase()?.takeIf { '.' in it && it.any(Char::isLetter) }
        }
    }

    /** [chatLabel] false names a link by its URI, as the model wrote it, instead of by the row's label and host. */
    private fun describe(
        call: InputItem.FunctionCall, current: CompressedScreen?, korean: Boolean = Lang.korean, chatLabel: Boolean = true,
    ): String {
        val verb = VERBS[call.name]?.let { if (korean) it.second else it.first } ?: call.name
        val args = try {
            Json.parseToJsonElement(call.argumentsJson) as? JsonObject
        } catch (e: Exception) {
            null
        }
        if (call.name == "open_uri" && chatLabel) {
            val label = openLinkLabel(args) ?: verb
            val uri = (args?.get("uri") as? JsonPrimitive)?.content.orEmpty()
            return openLinkHost(uri)?.let { "$label · $it" } ?: label
        }
        if (call.name == "set_volume") return ControlsModule.volumeLabel(args, korean)
        if (args != null && call.name in LOOP_GUARDED) {
            fun number(key: String) = (args[key] as? JsonPrimitive)?.content?.toDoubleOrNull()
                ?.takeIf { it.isFinite() }?.let { Math.round(it) }
            fun point(suffix: String) = "(${number("x$suffix")},${number("y$suffix")})"
            val detail = when (call.name) {
                "scroll" -> listOfNotNull(number("index")?.let { "[$it]" }, (args["direction"] as? JsonPrimitive)?.content).joinToString(" ")
                "swipe", "drag", "two_finger_swipe" -> "${point("1")} → ${point("2")}"
                "pinch" -> "${point("")} ${(args["zoom"] as? JsonPrimitive)?.content}"
                "rotate" -> "${point("")} ${(args["direction"] as? JsonPrimitive)?.content} ${number("degrees")}° ${number("spread") ?: ""}".trim()
                "tap", "long_press" -> if (number("index") == null && number("x") != null) point("") else null
                "type_text" -> if (number("index") == null) {
                    current?.elements?.entries?.singleOrNull { it.value.focused && it.value.editable }?.let { "[${it.key}]" } ?: return verb
                } else null
                else -> null
            }
            if (!detail.isNullOrBlank()) return "$verb: $detail"
        }
        val target = args?.let { a ->
            (a["index"] as? JsonPrimitive)?.intOrNull?.let { current?.labels?.get(it) }
                ?: TARGET_KEYS.firstNotNullOfOrNull { k -> (a[k] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } }
        }
        return if (target != null) "$verb: ${target.removePrefix("/storage/emulated/0/")}" else verb
    }

    /** Disambiguates unlabeled or duplicate-label indices so distinct buttons never collide in loop detection. */
    private fun journalActionFor(call: InputItem.FunctionCall, current: CompressedScreen?, description: String): String {
        if (current == null || call.name !in setOf("tap", "long_press", "type_text")) return description
        val args = try {
            Json.parseToJsonElement(call.argumentsJson) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return description
        val idx = (args["index"] as? JsonPrimitive)?.intOrNull ?: return description
        val label = current.labels[idx]
        val ambiguous = label.isNullOrBlank() || current.labels.values.count { it == label } > 1
        return if (ambiguous) "$description [$idx]" else description
    }

    internal companion object {
        private const val LOG = "agent"
        private const val LOG_EVENT_CHARS = 4_000
        private val LINK_IN_LABEL = Regex("""(?i)(?:^[a-z][a-z\d+.-]*:\S*$|\b[a-z][a-z\d+.-]*://|\bandroid\.settings\.)""")

        const val ONE_ACTION = "NOT RUN: one phone action per turn (update_plan and data tools may go along with it). Call it again if it is still needed on the screen above."
        const val AFTER_FINISH = "NOT RUN: the user sent a new instruction before the task finished."
        const val REVIEW_BEFORE_FINISH = "NOT RUN: review the tool result above before calling finish."
        const val NOT_FINISHED = "NOT FINISHED: the user sent a new instruction (below) while you were finishing. Follow it, then finish again."
        const val HELPER_DOWN = "ERROR: the helper is unavailable for the rest of this task; do this yourself."

        /** Independent read-only data tools safe to fan out in parallel within a single turn. */
        private val PARALLEL_READ_TOOLS = setOf(
            "recall", "search_conversations", "get_location", "geocode", "find_contact",
            "calendar_list", "next_alarm", "photos_find", "device_status", "recent_calls",
            "notifications_recent", "sms_recent", "sms_search", "list_dir", "search_files",
            "file_info", "list_apps",
        )

        /** Non-SINGLE tools that mutate phone/file state: never let a parallel finish claim success before seeing their result. */
        private val MUTATING_NON_SINGLE_TOOLS = setOf(
            "send_sms", "call", "set_alarm", "set_timer", "calendar_add", "mkdir", "move_file",
            "move_files", "copy_file", "rename_file", "trash_files", "flashlight", "set_volume",
            "media_control", "add_contact", "dismiss_notifications", "photos_album", "set_wallpaper",
        )

        /**
         * Calls that act on the phone or end the turn's work: only the first of them in a turn runs, since the
         * others were chosen on a screen it may change (or after a question not yet answered).
         */
        private val SINGLE: Set<String> = ToolExecutor.DEVICE_TOOLS + setOf("delegate", "ask_user", "hand_to_user", "finish")

        private val SUPERSEDED_BY_STEERING = (SINGLE - "finish") + MUTATING_NON_SINGLE_TOOLS

        /**
         * The calls of a turn that run: every update_plan and data tool (in order), and the first call that acts on
         * the phone or ends the task ([SINGLE]).
         */
        fun runnable(calls: List<InputItem.FunctionCall>): List<InputItem.FunctionCall> {
            val action = calls.firstOrNull { it.name in SINGLE }
            return calls.filter { it.name !in SINGLE || it === action }
        }

        /** Default [inputBudgetChars]. */
        const val INPUT_BUDGET_CHARS = 300_000

        /** A trim goes down to this share of the budget, so the next one is many steps away. */
        const val TRIM_TARGET = 0.6

        /** Steps kept whole by a trim (halved while the input is still too big), and the least kept. */
        const val KEEP_STEPS = 12
        const val MIN_KEEP_STEPS = 2

        /** How much of an older tool result a trim keeps. */
        const val TRIM_HEAD_CHARS = 400
        const val TRIMMED = "\n[…trimmed]"

        /** Starts the note sent when the screen changed while the model was deciding (see [Speculation]). */
        const val SCREEN_CHANGED = "# Screen changed while you were deciding (act on this one)\n"

        val QUIET_TOOLS = setOf("finish", "remember", "forget", "delegate", PlanModule.NAME, StepNoteModule.NAME)

        /** Actions that make up an app tip: the ones that change the screen. */
        val TIP_ACTIONS = setOf("tap", "long_press", "type_text", "scroll", "swipe", "drag", "pinch", "rotate", "two_finger_swipe", "press_key", "open_app", "open_uri", "batch")

        /**
         * Steps the loop check covers: single phone actions. A batch's description says too little to tell two
         * batches apart, and waiting or reading the screen again may rightly repeat.
         */
        val LOOP_GUARDED = TIP_ACTIONS - "batch"
        private val LIST_MOVES = setOf("scroll", "swipe", "batch")

        /** How many saved routes are listed at the start of a run. */
        internal const val ROUTES_OFFERED = 3

        /** Actions that work inside an app, as opposed to only opening one. */
        val WORK_TOOLS = TIP_ACTIONS - setOf("open_app", "open_uri") + "delegate" + RouteReplay.TOOL

        /** Fields whose input must never be kept, even as a label. */
        val SECRET_FIELD = Regex("(?i)(?<![a-z])(otp|pin|passcode|password|passwd|cvc|cvv|code)(?![a-z])|인증|비밀번호|보안|코드")

        /** Never tipped: this app and the system UI. */
        val NO_TIP_PACKAGES = setOf(com.deep.dive.BuildConfig.APPLICATION_ID, "com.android.systemui")
        const val STEERING_PREFIX = "User instruction: "
        const val OMITTED_SCREENSHOT = "[earlier screenshot omitted]"
        const val PHOTO_MARK = HistoryBuilder.PHOTO_MARK
        val TARGET_KEYS = listOf("package", "name", "uri", "key", "text", "path", "to_dir", "from")
        /** English and Korean verb for each tool; the Korean one is also what app tips store. */
        /** Tool calls and results in logcat (tag PU_TRACE), for debugging runs; debug builds only. */
        private val TRACE: java.util.logging.Logger = java.util.logging.Logger.getLogger("PU_TRACE")

        val VERBS: Map<String, Pair<String, String>> = mapOf(
            "tap" to ("Tap" to "탭"), "long_press" to ("Long press" to "길게 누르기"), "type_text" to ("Type" to "입력"),
            "scroll" to ("Scroll" to "스크롤"), "swipe" to ("Swipe" to "스와이프"), "drag" to ("Drag" to "드래그"), "pinch" to ("Zoom" to "확대/축소"),
            "rotate" to ("Rotate" to "회전"), "two_finger_swipe" to ("Two-finger swipe" to "두 손가락 스와이프"), "press_key" to ("Key" to "키"),
            "open_app" to ("Open app" to "앱 열기"), "open_uri" to ("Open link" to "링크 열기"),
            "list_apps" to ("App list" to "앱 목록"), "screenshot" to ("Screenshot" to "스크린샷"), "wait" to ("Wait" to "대기"),
            "batch" to ("Action sequence" to "연속 동작"), "ask_user" to ("Question" to "질문"),
            "hand_to_user" to ("Hand over to you" to "사용자에게 넘김"), "finish" to ("Done" to "완료"),
            "remember" to ("Remember" to "기억"), "forget" to ("Forget" to "기억 지우기"), "recall" to ("Recall" to "기억 찾기"),
            "search_conversations" to ("Search past chats" to "지난 대화 찾기"),
            "get_location" to ("Check my location" to "내 위치 확인"), "geocode" to ("Find place" to "장소 찾기"),
            "open_route" to ("Open directions" to "길찾기 열기"),
            "list_dir" to ("Look in folder" to "폴더 보기"), "search_files" to ("Find files" to "파일 찾기"),
            "file_info" to ("File details" to "파일 정보"), "mkdir" to ("Make folder" to "폴더 만들기"),
            "move_file" to ("Move file" to "파일 옮기기"), "move_files" to ("Move files" to "파일 여러 개 옮기기"),
            "copy_file" to ("Copy file" to "파일 복사"), "rename_file" to ("Rename file" to "이름 바꾸기"),
            "trash_files" to ("Move to trash" to "휴지통으로 옮기기"),
            "call" to ("Call" to "전화 걸기"), "send_sms" to ("Send text" to "문자 보내기"),
            "set_alarm" to ("Set alarm" to "알람 설정"), "set_timer" to ("Set timer" to "타이머 설정"),
            "next_alarm" to ("Check alarm" to "알람 확인"), "calendar_list" to ("Check calendar" to "일정 확인"),
            "calendar_add" to ("Add event" to "일정 추가"), "find_contact" to ("Find contact" to "연락처 찾기"),
            "add_contact" to ("Add contact" to "연락처 추가"), "recent_calls" to ("Check call log" to "통화 기록 확인"),
            "flashlight" to ("Flashlight" to "손전등"), "media_control" to ("Media control" to "미디어 제어"),
            "device_status" to ("Device status" to "기기 상태"), "notifications_recent" to ("Check notifications" to "알림 확인"),
            "dismiss_notifications" to ("Dismiss notifications" to "알림 지우기"),
            "sms_recent" to ("Check texts" to "문자 확인"), "sms_search" to ("Search texts" to "문자 검색"),
            "photos_find" to ("Find photos" to "사진 찾기"), "photos_look" to ("Inspect photos" to "사진 보기"),
            "photos_album" to ("Create album" to "앨범 만들기"), "set_wallpaper" to ("Set wallpaper" to "배경화면 설정"),
            RouteReplay.TOOL to ("Saved route" to "저장된 경로"),
        )
    }
}
