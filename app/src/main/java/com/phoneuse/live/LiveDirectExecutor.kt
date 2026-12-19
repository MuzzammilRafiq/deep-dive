package com.phoneuse.live

import android.content.Context
import com.phoneuse.log.msSince
import com.phoneuse.log.AppLog
import com.phoneuse.agent.LoggedUserGate
import com.phoneuse.log.Log
import com.phoneuse.agent.ArgException
import com.phoneuse.agent.ServiceUnavailableException
import com.phoneuse.agent.ToolExecutor
import com.phoneuse.agent.ToolResult
import com.phoneuse.agent.UserGate
import com.phoneuse.agent.ScreenJournal
import com.phoneuse.agent.int
import com.phoneuse.agent.num
import com.phoneuse.agent.str
import com.phoneuse.app.AppGraph
import com.phoneuse.app.LiveDeviceController
import com.phoneuse.app.OverlaySession
import com.phoneuse.app.ScreenAwake
import com.phoneuse.app.ScreenContent
import com.phoneuse.app.SettingsStore
import com.phoneuse.model.InputItem
import com.phoneuse.overlay.koreanName
import com.phoneuse.risk.RiskCategory
import com.phoneuse.risk.RiskGuard
import com.phoneuse.screen.CompressedScreen
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
import kotlin.math.roundToInt
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** What a Direct mode function call gives back; the screenshot goes to the model as an image beside the response. */
class DirectToolOutcome(
    val responseJson: JsonObject, val screenshotJpeg: ByteArray? = null, val screenPending: Boolean = false,
) {
    val changesScreen: Boolean get() = screenPending || "screen" in responseJson
}

/**
 * Confirmations of a Direct mode call. The user answers by tapping ([answerApproval], or the overlay's own card from
 * [dock]) or by voice ([hear]). The voice answer is read from the user's own transcript and never from what the model
 * claims, so the model cannot approve its own step. One request at a time.
 */
class LiveVoiceUserGate(
    private val scope: CoroutineScope,
    private val onApprovalChanged: (String?) -> Unit,
    /** The overlay's gate while it is up: its card is the one thing the user can tap over another app. */
    private val dock: () -> UserGate? = { null },
    /** The user said something that is neither a yes nor a no; the question still waits. */
    private val onUnclear: () -> Unit = {},
    /** [confirm] says yes at once, without asking; [ask] and [handToUser] still wait for the user. */
    private val autoApproveConfirm: Boolean = false,
) : UserGate {
    private class Pending(val question: String, val yesNo: Boolean) {
        val answer = CompletableDeferred<String>()
        val heard = StringBuilder()

        /** The model has started to ask: what the user said before that was not an answer. */
        @Volatile var asked = false
    }

    private val mutex = Mutex()
    @Volatile private var pending: Pending? = null
    private var settle: Job? = null

    /** The question waiting for the user, or null. */
    val question: String? get() = pending?.question

    override suspend fun confirm(category: RiskCategory, summary: String): Boolean {
        if (autoApproveConfirm) return true
        return request("${category.koreanName()}: $summary", yesNo = true) { if (it.confirm(category, summary)) YES else NO } == YES
    }

    override suspend fun ask(question: String, options: List<String>): String =
        request(question, yesNo = false) { it.ask(question, options) }

    override suspend fun handToUser(reason: String) {
        request(reason, yesNo = true) {
            it.handToUser(reason)
            YES
        }
    }

    /** Approve or Deny tapped on the call screen. False when nothing is waiting. */
    fun answerApproval(approved: Boolean): Boolean = pending?.answer?.complete(if (approved) YES else NO) == true

    /** The model is speaking; from here on the user's words count as the answer. */
    fun assistantSpoke() {
        pending?.asked = true
    }

    /** A piece of the user's transcript; [typed] text was written as an answer, so it counts at once. */
    fun hear(text: String, typed: Boolean = false) {
        val waiting = pending ?: return
        if (!waiting.asked && !typed) return
        val said = synchronized(waiting.heard) { waiting.heard.append(text).toString() }
        // A sentence comes in pieces ("yes", " but change the time"): it is judged once no more follow.
        settle?.cancel()
        settle = scope.launch {
            if (!typed) delay(SETTLE_MS)
            val answer = if (waiting.yesNo) spokenAnswer(said)?.let { if (it) YES else NO } else said.trim().ifEmpty { null }
            if (answer != null) {
                waiting.answer.complete(answer)
            } else {
                synchronized(waiting.heard) { waiting.heard.clear() }
                if (said.isNotBlank() && waiting.answer.isActive) onUnclear()
            }
        }
    }

    /** The call ended: what waits is refused. */
    fun cancel() {
        settle?.cancel()
        pending?.answer?.cancel()
    }

    private suspend fun request(question: String, yesNo: Boolean, onDock: suspend (UserGate) -> String): String = mutex.withLock {
        coroutineScope {
            val request = Pending(question, yesNo)
            pending = request
            onApprovalChanged(question)
            val card = dock()?.let { gate ->
                launch {
                    try {
                        request.answer.complete(onDock(gate))
                    } catch (_: ServiceUnavailableException) {
                        // The overlay is gone; the voice and the call screen still answer.
                    }
                }
            }
            try {
                request.answer.await()
            } finally {
                card?.cancel()
                pending = null
                onApprovalChanged(null)
            }
        }
    }

    internal companion object {
        private const val YES = "yes"
        private const val NO = "no"
        private const val SETTLE_MS = 1_200L

        private val NOT_REFUSALS = Regex("\\b(no problem|no worries)\\b")
        private val REFUSALS = Regex(
            "\\b(no|nope|nah|not|don'?t|stop|cancel|wait|never|deny|refuse|but|instead|nahi|nahin)\\b" +
                "|아니|안 ?돼|하지 ?마|취소|잠깐|그만|(^|\\s)لا(\\s|$)|نہیں|नहीं",
        )
        private val APPROVALS = Regex(
            "\\b(yes|yeah|yep|yup|sure|ok|okay|go ahead|do it|send it|approved?|confirm(ed)?|please do|no problem|no worries|haan)\\b" +
                "|(^|\\s)(네|예|응)(?=[\\s,.!]|$)|그래|좋아|허용|해 ?줘|نعم|ہاں|جی|हाँ|हां|जी",
        )

        /** Words that may stand beside a yes without changing what is agreed to. */
        private val FILLER = Regex("\\b(please|just|now|thanks|thank you|that'?s|it'?s|fine|good|great|it|that|this|the message|send|go|i|you can)\\b|보내|요")
        private val LETTER = Regex("[\\p{L}\\p{N}?]")

        /**
         * Yes, no, or null when [said] is neither. Any refusal in it is a no, and a yes with anything more ("yes, to
         * Anna", a question) is unclear: the step runs only on a plain yes.
         */
        fun spokenAnswer(said: String): Boolean? {
            val text = said.lowercase().replace('’', '\'')
            if (REFUSALS.containsMatchIn(NOT_REFUSALS.replace(text, " "))) return false
            if (!APPROVALS.containsMatchIn(text)) return null
            val rest = FILLER.replace(APPROVALS.replace(text, " "), " ")
            return if (LETTER.containsMatchIn(rest)) null else true
        }
    }
}

/**
 * Runs Direct mode's phone tools on the same engine as a run of the backend agent: [ToolExecutor] on the accessibility
 * service, under the overlay. One action at a time. Confirmations are approved without asking ([gate]).
 *
 * A function call blocks the voice model, so it could not ask the user anything while a question waits. A step
 * that needs an answer therefore answers "needs_approval" at once; the step itself stays held, and its result goes to
 * [onLateResult] when the user has answered.
 */
internal class LiveDirectExecutor(
    private val context: Context,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
    private val conversationId: Long?,
    /** True while the backend agent operates the phone; two drivers at once would fight over it. */
    private val phoneBusy: () -> Boolean,
    onApprovalChanged: (String?) -> Unit,
    private val onActivity: (String?) -> Unit,
    private val onLateResult: (DirectToolOutcome) -> Unit,
    /** Stop pressed on the overlay. */
    onStop: () -> Unit,
    /** Text typed on the overlay. */
    onSteer: (String) -> Boolean,
) {
    private val overlay = OverlaySession(onStop, onSteer)
    private val awake = ScreenAwake(context)

    val gate = LiveVoiceUserGate(
        scope,
        onApprovalChanged = { question ->
            if (question != null) prompted?.complete(question)
            onApprovalChanged(question)
        },
        dock = { overlay.gate.takeIf { overlay.active } },
        onUnclear = {
            onLateResult(
                DirectToolOutcome(
                    buildJsonObject {
                        put("status", "still waiting for approval")
                        put("next", "The app heard no clear yes or no. If the user wants something else, they should say no first. Ask again.")
                    },
                ),
            )
        },
        autoApproveConfirm = true,
    )

    private val turn = Mutex()
    private var tools: ToolExecutor? = null
    private var screen: CompressedScreen? = null
    // A fling can recycle identical labels and bounds. Keep the old screen only for app/rotation checks.
    private var scrollPending = false
    private var scrollUpdatedAt = 0L

    /** What [screen] was before the last update told on its own, and when that went out: see [executeDirect]. */
    private var replaced: CompressedScreen? = null
    private var replacedAt = 0L
    private class CachedObservation(
        val screen: CompressedScreen,
        val outcome: DirectToolOutcome,
        val revision: Long,
        val interruptions: Int,
        val capturedAtNs: Long,
        val session: Int,
    )

    private val spots = MovingSpots()
    private var refresh: Job? = null
    @Volatile private var observing = false
    @Volatile private var cachedObservation: CachedObservation? = null
    private var session = 0

    fun isObservingInFlight(): Boolean = observing

    fun cancelRefresh() {
        refresh?.cancel()
    }

    fun invalidateScreen() {
        refresh?.cancel()
        screen = null
        scrollPending = false
        scrollUpdatedAt = 0L
        replaced = null
        cachedObservation = null
        session++
    }

    /**
     * Tells what still appears shortly after a command. Never competes with a gesture or a different driver, and only
     * looks at the element list until that has something to tell: a screenshot costs time and Android rations them.
     */
    fun watchScreen(idle: () -> Boolean, publish: (DirectToolOutcome) -> Boolean) {
        refresh?.cancel()
        val executor = tools ?: return
        if ((screen == null && !scrollPending) || closed) return
        fun free() = idle() && !busy && !closed && !phoneBusy() && overlay.active
        refresh = scope.launch {
            try {
                val afterScroll = scrollPending
                var toldSmall = false
                watchDirectScreen(afterScroll) {
                    if (!free() || (afterScroll && !scrollPending)) return@watchDirectScreen
                    turn.withLock {
                        if (scrollPending) {
                            // A feed can look identical after scrolling. Publish one checked frame even then.
                            val result = observeTracked(executor)
                            val fresh = result.screen ?: return@withLock
                            val out = outcome(result)
                            recordFreshObservation(executor, fresh, out, result.screenshot != null)
                            if (free() && publish(out)) {
                                screen = fresh
                                replaced = null
                                scrollPending = false
                                scrollUpdatedAt = System.currentTimeMillis()
                            }
                            return@withLock
                        }
                        val before = screen ?: return@withLock
                        val live = withContext(Dispatchers.Default) { executor.peek() }
                        if (!mayTell(before, live, toldSmall)) return@withLock
                        val result = observeTracked(executor)
                        val fresh = result.screen ?: return@withLock
                        val out = outcome(result)
                        recordFreshObservation(executor, fresh, out, result.screenshot != null)
                        val change = lateChange(before, fresh)
                        if (!free() || change == LateChange.NONE || (change == LateChange.SMALL && toldSmall)) return@withLock
                        if (publish(out)) {
                            if (change == LateChange.SMALL) toldSmall = true
                            replaced = before
                            replacedAt = System.currentTimeMillis()
                            screen = fresh
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("GeminiLive", "Could not refresh the screen", e)
            }
        }
    }

    /**
     * Shows Gemini the screen as it is now if it is no longer the one it saw last. For when the user starts to talk:
     * between requests the phone is theirs, and "this picture" is the one they opened since. Not before, so that what
     * they look at while they say nothing is not sent.
     */
    fun showIfChanged(idle: () -> Boolean, publish: (DirectToolOutcome) -> Boolean) {
        // Right after a command watchScreen still tells what changes.
        if (scrollPending || closed || busy || phoneBusy() || refresh?.isActive == true) return
        if (screen == null && (PhoneUseAccessibilityService.instance == null || AppGraph.uiVisible.value || AppGraph.liveScreenVisible.value)) return
        refresh = scope.launch {
            try {
                turn.withLock {
                    val executor = tools ?: newExecutor().also { tools = it }
                    val before = screen
                    if (before == null) {
                        // Turn-1 prefetch while the user is actively speaking over another app avoids a get_screen round trip.
                        if (AppGraph.uiVisible.value || AppGraph.liveScreenVisible.value || !idle()) return@withLock
                        cachedObservation = null
                        val result = withContext(Dispatchers.Default) { executor.observe() }
                        val fresh = result.screen ?: return@withLock
                        if (fresh.packageName == null || fresh.captureBlocked || AppGraph.uiVisible.value ||
                            AppGraph.liveScreenVisible.value || !idle() || busy || closed || phoneBusy()
                        ) return@withLock
                        if (publish(outcome(result))) {
                            AppLog.d("live") { "prefetched the initial screen of ${fresh.packageName} while the user started talking" }
                            replaced = null
                            screen = fresh
                        }
                        return@withLock
                    }
                    val live = withContext(Dispatchers.Default) { executor.peek() }
                    if (live.text == before.text && !picturesOnly(live)) return@withLock
                    cachedObservation = null
                    val result = withContext(Dispatchers.Default) { executor.observe() }
                    val fresh = result.screen ?: return@withLock
                    if (!anotherScreen(before, fresh) || AppGraph.uiVisible.value || AppGraph.liveScreenVisible.value ||
                        !idle() || busy || closed || phoneBusy()
                    ) return@withLock
                    if (publish(outcome(result))) {
                        AppLog.d("live") { "the screen changed since Gemini last saw it; it got the new one" }
                        // Keep [before] in [replaced] so a command chosen on the old list still triggers renumbering protection.
                        replaced = before
                        replacedAt = System.currentTimeMillis()
                        screen = fresh
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("GeminiLive", "Could not show the screen as the user starts to talk", e)
            }
        }
    }

    @Volatile private var prompted: CompletableDeferred<String>? = null
    private val cancelled = HashSet<String>()
    private var current: Pair<String, Deferred<DirectToolOutcome>>? = null

    /** A step held for the user's answer, or finishing after it. */
    private var held: Job? = null
    private var waitingCalls = 0
    private var lastUsedAt = 0L
    private var closed = false

    val busy: Boolean get() = waitingCalls > 0 || held?.isActive == true

    private suspend fun observeTracked(executor: ToolExecutor): ToolResult {
        cachedObservation = null
        observing = true
        return try {
            withContext(Dispatchers.Default) { executor.observe() }
        } finally {
            observing = false
        }
    }

    private fun recordFreshObservation(executor: ToolExecutor, fresh: CompressedScreen, out: DirectToolOutcome, hasImage: Boolean) {
        if (closed || !hasImage || fresh.captureBlocked || fresh.packageName == null || AppGraph.uiVisible.value) {
            cachedObservation = null
            return
        }
        // Only cache using the exact revision/session captured by ToolExecutor, and only if still current now.
        val capturedRev = executor.lastObservedRevision() ?: return
        val capturedSess = executor.lastObservedSession() ?: return
        val liveRev = try { LiveDeviceController.screenRevision() } catch (_: Exception) { return }
        if (capturedRev != liveRev || capturedSess != LiveDeviceController.interruptions()) return
        cachedObservation = CachedObservation(fresh, out, capturedRev, capturedSess, System.nanoTime(), session)
    }

    /** Runs [call]; null when Gemini took it back, which wants no response. */
    suspend fun execute(call: LiveToolCall): DirectToolOutcome? {
        // When get_screen arrives while watchScreen is already finishing observe(), let it finish so we reuse
        // its screenshot instead of cancelling mid-capture and hitting Android's 333 ms cooldown.
        if (!(call.name == "get_screen" && observing)) refresh?.cancel()
        waitingCalls++
        AppLog.i("live") { "Gemini calls ${call.name} ${call.args} (${call.id}), $waitingCalls waiting" }
        val start = System.nanoTime()
        try {
            return turn.withLock { run(call) }.also { outcome ->
                AppLog.i("live") {
                    "${call.name} (${call.id}) after ${msSince(start)} ms → " +
                        if (outcome == null) "taken back" else "${outcome.responseJson}\npicture: ${outcome.screenshotJpeg?.let { "${it.size / 1024} KB" } ?: "none"}"
                }
            }
        } finally {
            waitingCalls--
            lastUsedAt = System.currentTimeMillis()
        }
    }

    /** Gemini took calls back (the user talked over them): one that is running stops, one still waiting never starts. */
    fun cancelCalls(ids: List<String>) {
        AppLog.d("live") { "Gemini takes back ${ids.joinToString()}" }
        cancelled += ids
        // Cancel any in-flight background observe() that a cancelled get_screen was waiting on.
        if (observing) refresh?.cancel()
        current?.takeIf { it.first in ids }?.second?.cancel()
    }

    /** Gives the screen back after a pause, so that a chat during the call does not leave touches blocked. */
    fun releaseIfIdle() {
        if (overlay.active && !busy && System.currentTimeMillis() - lastUsedAt > IDLE_RELEASE_MS) standbyPhone()
    }

    /** Gemini has answered and asks for nothing more: the phone is the user's again at once, not after the pause. */
    fun handBack() {
        if (!overlay.active || busy) return
        AppLog.d("live") { "Gemini is done; the user gets the phone back" }
        standbyPhone()
    }

    fun close() {
        closed = true
        invalidateScreen()
        gate.cancel()
        current?.second?.cancel()
        held?.cancel()
        releasePhone()
        onActivity(null)
    }

    private fun standbyPhone() {
        refresh?.cancel()
        cachedObservation = null
        overlay.standby()
        awake.release()
    }

    private fun releasePhone() {
        refresh?.cancel()
        cachedObservation = null
        overlay.releaseNow()
        awake.release()
    }

    private suspend fun run(call: LiveToolCall): DirectToolOutcome? {
        if (closed || cancelled.remove(call.id)) return null
        // Now that [turn] is held for an active call, stop any further watchScreen loop iterations.
        refresh?.cancel()
        if (gate.question == null) held?.join() // An approved step still finishing.
        gate.question?.let { return failure("Nothing done: the user hasn't answered yet (\"${clip(it, 200)}\"). Ask for a plain yes or no, and wait.") }
        val mapped = try {
            toExecutorCall(call) ?: return failure("There is no function called ${call.name}.")
        } catch (e: ArgException) {
            return failure("Invalid arguments: ${e.message}")
        }
        if (PhoneUseAccessibilityService.instance == null) return failure(NO_SERVICE)
        if (phoneBusy()) return failure("VD's backend agent is using the phone right now. Tell the user, and try again when it's done.")

        val asked = CompletableDeferred<String>()
        prompted = asked
        onActivity(describe(call))
        val work = scope.async { perform(call, mapped) }
        current = call.id to work
        try {
            var question = ""
            val outcome = select<DirectToolOutcome?> {
                work.onAwait { it }
                asked.onAwait {
                    question = it
                    null
                }
            }
            if (outcome != null) return outcome
            held = scope.launch { onLateResult(work.await()) }
            return DirectToolOutcome(
                buildJsonObject {
                    put("status", "needs_approval")
                    put("question", clip(question, 300))
                    put("next", "Ask the user for a plain yes or no. The step then runs or is dropped by itself.")
                },
            )
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            return null // Only this call was cancelled, not the conversation.
        } finally {
            current = null
            cancelled.remove(call.id)
            onActivity(null)
        }
    }

    private suspend fun perform(call: LiveToolCall, mapped: InputItem.FunctionCall): DirectToolOutcome = try {
        if (!overlay.engage(conversationId ?: 0, describe(call))) {
            failure(NO_SERVICE)
        } else {
            awake.hold(wakeUp = true)
            overlay.addLine(describe(call))
            val executor = tools ?: newExecutor().also { tools = it }
            // Reading and compressing a screen is work; the call's own thread keeps the audio going.
            val generation = session
            val cached = cachedObservation
            cachedObservation = null
            if (mapped.name == "get_screen" && cached != null && cached.session == generation &&
                !AppGraph.uiVisible.value && msSince(cached.capturedAtNs) <= REUSE_OBSERVATION_MS &&
                cached.revision == LiveDeviceController.screenRevision() &&
                cached.interruptions == LiveDeviceController.interruptions()
            ) {
                AppLog.d("live") { "reused fresh background screen of ${cached.screen.packageName} for get_screen" }
                screen = cached.screen
                scrollPending = false
                scrollUpdatedAt = 0L
                replaced = null
                return cached.outcome
            }
            val seen = screen
            val earlier = replaced.takeIf { System.currentTimeMillis() - replacedAt < UPDATE_UNSEEN_MS }
            val staleTargets = scrollPending || System.currentTimeMillis() - scrollUpdatedAt < UPDATE_UNSEEN_MS
            // Set before dispatch so a cancellation during the Android gesture cannot restore old targets.
            if (mapped.name == "scroll") scrollPending = true
            val result = withContext(Dispatchers.Default) {
                executeDirect(executor, mapped, seen, earlier, spots, staleTargets)
            }
            if (generation == session) result.screen?.let {
                screen = it
                scrollPending = false
                scrollUpdatedAt = 0L
                replaced = null
            }
            outcome(result)
        }
    } catch (e: ServiceUnavailableException) {
        releasePhone()
        failure(NO_SERVICE)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("GeminiLive", "${call.name} failed", e)
        failure("${call.name} failed. Look at the screen before trying again.")
    } finally {
        // A call that ended while the overlay was coming up must not leave it up.
        if (closed) releasePhone()
    }

    private suspend fun newExecutor() = ToolExecutor(
        LiveDeviceController,
        LoggedUserGate(gate),
        // Nobody typed these steps: what the model says the user authorized never skips a card.
        trustUserAuthorized = false,
        confirmSend = false,
        screenshots = settings.screenContent.first() == ScreenContent.ALL,
        appContext = context,
        inlineRisk = false,
        speculate = false,
        liveDirect = true,
        systemBars = false,
    )

    private companion object {
        /** Longer than Gemini takes between two steps; only for when it stops without a word (see [handBack]). */
        const val IDLE_RELEASE_MS = 5_000L

        /** A call this soon after an update was chosen before Gemini had seen it. */
        const val UPDATE_UNSEEN_MS = 1_500L
        /** Fresh watchScreen observation reused directly by a racing get_screen call when revision is unchanged. */
        const val REUSE_OBSERVATION_MS = 400L
        const val NO_SERVICE =
            "VD can't control the phone: its accessibility service is off. Tell the user to turn on VD in Settings, Accessibility, then try again."
    }
}

/**
 * Runs [call], chosen on [seen]. A voice turn takes seconds and many screens never rest (an ad, a video, a game), so
 * each step asks only for what it needs to hit what Gemini meant, never for the whole screen to be as it was:
 * - an element number: [ToolExecutor] finds that same element on the live screen, or stops. [earlier] is the list Gemini
 *   may still have been looking at; a number that means something else there is refused.
 * - a point: the picture around it must not have changed ([spots]); ToolExecutor checks the element under it.
 * - a scroll of the screen, or Back: the same app, held the same way.
 */
internal suspend fun executeDirect(
    executor: ToolExecutor, call: InputItem.FunctionCall, seen: CompressedScreen?,
    earlier: CompressedScreen? = null, spots: MovingSpots = MovingSpots(),
    staleTargets: Boolean = false,
): ToolResult {
    if (seen == null || call.name !in STEPS_ON_A_SCREEN) return executor.execute(call, seen)

    suspend fun stopped(why: String, look: ToolResult? = null): ToolResult {
        AppLog.w("live") { "${call.name} ${call.argumentsJson} was not done: $why" }
        val read = look ?: executor.observe()
        return read.copy(output = "STOPPED: $why. Nothing was done. Choose again on this screen.\n\n" + read.output)
    }

    // Never allow malformed arguments on a target-dependent tool to bypass staleTargets or captureBlocked.
    if (call.name != "scroll" && call.name != "press_key") {
        if (staleTargets) return stopped("the screen scrolled while you chose")
        if (seen.captureBlocked) return stopped("you have not seen this screen yet")
    }
    val index: Int?
    val point: Pair<Float, Float>?
    try {
        val args = Json.parseToJsonElement(call.argumentsJson) as? JsonObject ?: return executor.execute(call, seen)
        if (call.name == "press_key" && args.str("key") == "home") return executor.execute(call, seen)
        val targetArgs = if (call.name == "batch") {
            ((args["actions"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("args") as? JsonObject ?: args
        } else {
            args
        }
        index = targetArgs.int("index")
        point = spot(targetArgs)
    } catch (_: SerializationException) {
        if (staleTargets) return stopped("the screen scrolled while you chose")
        if (seen.captureBlocked) return stopped("you have not seen this screen yet")
        return executor.execute(call, seen) // It says what is wrong with them.
    } catch (_: ArgException) {
        if (staleTargets) return stopped("the screen scrolled while you chose")
        if (seen.captureBlocked) return stopped("you have not seen this screen yet")
        return executor.execute(call, seen)
    }

    if (index == null && (call.name == "scroll" || call.name == "press_key")) {
        if (!sameDisplay(seen, executor.peek())) return stopped("another app or window is in front now")
        if (!seen.captureBlocked || call.name == "press_key") return executor.execute(call, seen)
        // It could not be shown before; a scroll needs no more than that it can be now.
        val look = executor.observe()
        return if (look.screen?.captureBlocked == false) executor.execute(call, look.screen) else stopped("the screen cannot be seen", look)
    }
    if (staleTargets) return stopped("the screen scrolled while you chose")
    if (seen.captureBlocked) return stopped("you have not seen this screen yet")
    if (index != null) {
        return if (earlier == null || sameEntry(index, earlier, seen)) executor.execute(call, seen)
        else stopped("the list was renumbered while you chose")
    }
    if (point == null || spots.restless(seen) || isUnriskySeekControlAt(seen, point)) return executor.execute(call, seen)
    val check = executor.checkVisualNow()
    val fresh = check.screen
    return when {
        fresh == null || fresh.captureBlocked -> stopped("the screen changed", check)
        !sameDisplay(seen, fresh) -> stopped("the screen changed")
        !pictureChanged(seen, fresh, point) || spots.movesAgain(fresh) -> executor.execute(call, seen)
        else -> stopped("the picture changed at that point")
    }
}

private val STEPS_ON_A_SCREEN = setOf("tap", "long_press", "type_text", "scroll", "swipe", "drag", "press_key", "batch")

/**
 * A SeekBar/Slider is a real accessibility widget verified on the live tree by ToolExecutor.sameContact,
 * so video frames moving behind a translucent seek bar should not trigger a false "picture changed" stop.
 */
private fun isUnriskySeekControlAt(screen: CompressedScreen, point: Pair<Float, Float>): Boolean {
    if (screen.displayWidth <= 0 || screen.displayHeight <= 0) return false
    if (point.first !in 0f..1f || point.second !in 0f..1f) return false
    if (RiskGuard.isPayPackage(screen.packageName)) return false
    val px = screen.coordinates.x((point.first * 1000f).roundToInt())
    val py = screen.coordinates.y((point.second * 1000f).roundToInt())
    val hit = screen.elements.entries
        .filter { (_, n) -> (n.uncovered ?: n.bounds).containsPoint(px, py) }
        .minByOrNull { (_, n) -> (n.bounds.right - n.bounds.left).toLong() * (n.bounds.bottom - n.bounds.top) }
        ?: return false
    if (!TreeCompressor.isSeekControl(hit.value)) return false
    return RiskGuard.match(screen.fullLabels[hit.key], screen.packageName) == null
}

/**
 * The app whose picture moves by itself under the points Gemini picks (a game, a map following the user). The first
 * change there stops a step, so that Gemini looks again; a second in a row says it will never hold still, and stopping
 * every step would make the app impossible to operate.
 */
internal class MovingSpots {
    private var stoppedIn: String? = null
    private var restlessIn: String? = null

    fun restless(screen: CompressedScreen): Boolean = restlessIn != null && restlessIn == screen.packageName

    /** Records that the picture changed under a step in [screen]'s app; true when it had stopped the one before too. */
    fun movesAgain(screen: CompressedScreen): Boolean {
        if (stoppedIn == null || stoppedIn != screen.packageName) {
            stoppedIn = screen.packageName
            return false
        }
        restlessIn = stoppedIn
        return true
    }
}

/** The point a gesture starts at, 0..1 of each side; null when it has none. */
private fun spot(args: JsonObject): Pair<Float, Float>? {
    val x = args.num("x") ?: args.num("x1") ?: return null
    val y = args.num("y") ?: args.num("y1") ?: return null
    return (x / 1000).toFloat() to (y / 1000).toFloat()
}

private fun pictureChanged(a: CompressedScreen, b: CompressedScreen, at: Pair<Float, Float>): Boolean {
    val before = a.picture
    val after = b.picture
    if (before != null && after != null) return before.changedAround(at.first, at.second, after)
    return a.visualHash != null && b.visualHash != null && a.visualHash != b.visualHash
}

private fun sameDisplay(a: CompressedScreen, b: CompressedScreen): Boolean =
    a.packageName == b.packageName && a.displayWidth == b.displayWidth && a.displayHeight == b.displayHeight

/** Whether [index] names the same element on both lists; a clock or counter in its label may have moved on. */
private fun sameEntry(index: Int, a: CompressedScreen, b: CompressedScreen): Boolean {
    val was = a.elements[index] ?: return true // Only the newer list has it, so Gemini has seen that one.
    val now = b.elements[index] ?: return false
    return samePlace(was, now) && withoutDigits(a.fullLabels[index]) == withoutDigits(b.fullLabels[index])
}

private fun samePlace(a: UiNode, b: UiNode): Boolean =
    a.windowId == b.windowId && a.path == b.path && a.viewId == b.viewId && a.className == b.className

private fun withoutDigits(label: String?): String? = label?.replace(DIGITS, "")

private val DIGITS = Regex("[0-9]")

/** What became of a screen after Gemini was shown it. */
internal enum class LateChange {
    /** Nothing it needs: the same list, or only the picture behind it, a time or a counter moved. */
    NONE,

    /** The same elements with other words, or a screen without any that looks different: worth telling once. */
    SMALL,

    /** Elements came, went or changed places, or another app is in front. */
    NEW,
}

internal fun lateChange(before: CompressedScreen, now: CompressedScreen): LateChange = when {
    !sameDisplay(before, now) || before.elements.keys != now.elements.keys -> LateChange.NEW
    before.elements.any { (index, node) -> !samePlace(node, now.elements.getValue(index)) } -> LateChange.NEW
    ScreenJournal.treeFingerprint(before) != ScreenJournal.treeFingerprint(now) -> LateChange.SMALL
    // Where nothing can be listed, the picture is all there is.
    picturesOnly(now) && before.visualHash != null && now.visualHash != null && before.visualHash != now.visualHash -> LateChange.SMALL
    else -> LateChange.NONE
}

/**
 * Whether [now] is worth showing to Gemini when the user talks again. A number alone that moved is not, unless the
 * picture is another one too: the next photo in a gallery may differ only in "152 of 1572".
 */
internal fun anotherScreen(before: CompressedScreen, now: CompressedScreen): Boolean =
    lateChange(before, now) != LateChange.NONE ||
        (before.text != now.text && before.picture?.let { was -> now.picture?.let(was::changedMuch) } == true)

/**
 * Whether [reply] only announces a step ("Typing OpenAI.", "On it", "Let me look"). Direct mode's work is over once
 * Gemini answers without calling a tool, so nothing follows such a reply: the step was never taken.
 */
internal fun announcesStep(reply: String): Boolean = ANNOUNCEMENT.containsMatchIn(reply.lowercase().replace('’', '\''))

private val ANNOUNCEMENT = Regex(
    "^[^\\p{L}]*(?:(?:ok|okay|sure|alright|yes|now|still|and|just|i'm|i am)\\b[^\\p{L}]*)*" +
        "(?:on it|one moment|one second|just a moment|hold on|let me|let's|i'll|i will|going to|(?:" +
        "typ|search|open|clos|tapp|click|press|select|choos|scroll|swip|play|paus|skipp|go|switch|mov|send|post|enter|writ|" +
        "load|refresh|reload|look|check|find|try|retry|start|launch|add|remov|delet|turn|gett|do|work|wait|read|" +
        "navigat|return|continu|sett|chang|sav|download|shar|call|copy|past|submitt|clear|fill)ing)\\b",
)

/** Whether [live], a list read without its picture, makes it worth taking one. */
private fun mayTell(before: CompressedScreen, live: CompressedScreen, toldSmall: Boolean): Boolean = when (lateChange(before, live)) {
    LateChange.NEW -> true
    LateChange.SMALL -> !toldSmall
    LateChange.NONE -> !toldSmall && picturesOnly(live)
}

private fun picturesOnly(screen: CompressedScreen): Boolean = screen.elements.values.none { it.isActionable }

internal suspend fun watchDirectScreen(afterScroll: Boolean = false, check: suspend () -> Unit) {
    withTimeoutOrNull(3000L) {
        // Leave room for another scroll before competing for Android's screenshot quota.
        for (pause in listOf(if (afterScroll) 400L else 300L, 600L, 900L)) {
            delay(pause)
            check()
        }
    }
}

/** Live keeps every screen it was sent, under 65K tokens a minute: one screen's list gets this much at most. */
private const val MAX_TREE_CHARS = 5_000
private const val SCREEN_MARK = "# Screen\n"

private fun failure(reason: String) = DirectToolOutcome(buildJsonObject { put("error", reason) })

private fun outcome(result: ToolResult): DirectToolOutcome = DirectToolOutcome(directResponse(result.output), result.screenshot, result.screenPending)

/** Splits an executor output ("OK", then "# Screen" and the element list) and trims the list to a safe size. */
internal fun directResponse(output: String): JsonObject = buildJsonObject {
    val at = output.indexOf(SCREEN_MARK)
    val head = (if (at < 0) output else output.take(at)).trim()
    put(if (head.startsWith("ERROR")) "error" else "result", trimLines(head.removePrefix("ERROR:").trim().ifEmpty { "OK" }))
    if (at >= 0) put("screen", trimLines(output.substring(at + SCREEN_MARK.length)))
}

private fun trimLines(text: String): String {
    if (text.length <= MAX_TREE_CHARS) return text
    val cut = text.take(MAX_TREE_CHARS)
    return cut.substringBeforeLast('\n', cut) + "\n(cut here: the rest of the list did not fit; scroll to see more)"
}

/** Live's lean functions as ToolExecutor's own; null for a name that is not offered. */
internal fun toExecutorCall(call: LiveToolCall): InputItem.FunctionCall? {
    fun args(vararg values: Pair<String, JsonPrimitive>) = JsonObject(mapOf(*values))
    val (name, args) = when (call.name) {
        "get_screen", "list_apps" -> call.name to args()
        "press_back" -> "press_key" to args("key" to JsonPrimitive("back"))
        "press_home" -> "press_key" to args("key" to JsonPrimitive("home"))
        "wait" -> {
            val seconds = (call.args.num("seconds") ?: 1.0).coerceIn(0.0, 5.0)
            "wait" to args("ms" to JsonPrimitive((seconds * 1000).toInt()))
        }
        "tap_and_type" -> {
            val tapArgs = buildJsonObject {
                call.args["index"]?.let { put("index", it) }
                call.args["x"]?.let { put("x", it) }
                call.args["y"]?.let { put("y", it) }
                call.args["risk"]?.let { put("risk", it) }
            }
            val typeArgs = buildJsonObject {
                call.args["text"]?.let { put("text", it) }
                call.args["submit"]?.let { put("submit", it) }
                call.args["risk"]?.let { put("risk", it) }
            }
            val batchArgs = buildJsonObject {
                putJsonArray("actions") {
                    addJsonObject {
                        put("tool", "tap")
                        put("args", tapArgs)
                    }
                    addJsonObject {
                        put("tool", "type_text")
                        put("args", typeArgs)
                    }
                }
            }
            "batch" to batchArgs
        }
        "tap", "long_press", "type_text", "scroll", "swipe", "drag", "open_app" -> call.name to call.args
        else -> return null
    }
    return InputItem.FunctionCall(call.id, name, args.toString())
}

/** What a step does, for the call screen and the overlay. Typed text stays out: it may be private. */
internal fun describe(call: LiveToolCall): String {
    fun arg(name: String) = (call.args[name] as? JsonPrimitive)?.content.orEmpty()
    return when (call.name) {
        "get_screen" -> "Looking at the screen"
        "tap" -> "Tapping"
        "long_press" -> "Long-pressing"
        "type_text" -> "Typing"
        "tap_and_type" -> "Tapping and typing"
        "scroll" -> "Scrolling ${arg("direction")}".trim()
        "swipe" -> "Swiping"
        "drag" -> "Dragging"
        "press_back" -> "Going back"
        "press_home" -> "Going to the home screen"
        "open_app" -> "Opening ${clip(arg("name"), 40)}".trim()
        "list_apps" -> "Looking through the apps"
        "wait" -> "Waiting for the screen"
        RUN_PHONE_TASK -> "Handing over: ${clip(arg("task"), 200)}"
        CHECK_PHONE_TASK -> "Checking on the task"
        ANSWER_TASK_APPROVAL -> "Passing on your answer"
        STOP_PHONE_TASK -> "Stopping the task"
        else -> call.name
    }
}
