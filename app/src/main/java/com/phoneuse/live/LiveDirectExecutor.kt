package com.phoneuse.live

import android.content.Context
import android.util.Log
import com.phoneuse.agent.ArgException
import com.phoneuse.agent.ServiceUnavailableException
import com.phoneuse.agent.ToolExecutor
import com.phoneuse.agent.ToolResult
import com.phoneuse.agent.UserGate
import com.phoneuse.agent.num
import com.phoneuse.app.LiveDeviceController
import com.phoneuse.app.OverlaySession
import com.phoneuse.app.ScreenAwake
import com.phoneuse.app.ScreenContent
import com.phoneuse.app.SettingsStore
import com.phoneuse.model.InputItem
import com.phoneuse.overlay.koreanName
import com.phoneuse.risk.RiskCategory
import com.phoneuse.screen.CompressedScreen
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What a Direct mode function call gives back; the screenshot goes to the model as an image beside the response. */
class DirectToolOutcome(val responseJson: JsonObject, val screenshotJpeg: ByteArray? = null)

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
    private var refresh: Job? = null
    private var session = 0

    fun invalidateScreen() {
        refresh?.cancel()
        screen = null
        session++
    }

    /** Only observe for a short tail after a command. Never compete with a gesture or a different driver. */
    fun watchScreen(idle: () -> Boolean, publish: (DirectToolOutcome) -> Boolean) {
        refresh?.cancel()
        val executor = tools ?: return
        if (screen == null || closed) return
        refresh = scope.launch {
            try {
                watchDirectScreen {
                    if (!idle() || busy || closed || phoneBusy() || !overlay.active) return@watchDirectScreen
                    turn.withLock {
                        val before = screen ?: return@withLock
                        val result = withContext(Dispatchers.Default) { executor.observe() }
                        val fresh = result.screen ?: return@withLock
                        if (!idle() || busy || closed || phoneBusy() || !overlay.active) return@withLock
                        if (!sameDirectScreen(before, fresh) && publish(outcome(result))) screen = fresh
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("GeminiLive", "Could not refresh the screen", e)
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

    /** Runs [call]; null when Gemini took it back, which wants no response. */
    suspend fun execute(call: LiveToolCall): DirectToolOutcome? {
        refresh?.cancel()
        waitingCalls++
        try {
            return turn.withLock { run(call) }
        } finally {
            waitingCalls--
            lastUsedAt = System.currentTimeMillis()
        }
    }

    /** Gemini took calls back (the user talked over them): one that is running stops, one still waiting never starts. */
    fun cancelCalls(ids: List<String>) {
        cancelled += ids
        current?.takeIf { it.first in ids }?.second?.cancel()
    }

    /** Gives the screen back after a pause, so that a chat during the call does not leave touches blocked. */
    fun releaseIfIdle() {
        if (overlay.active && !busy && System.currentTimeMillis() - lastUsedAt > IDLE_RELEASE_MS) releasePhone()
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

    private fun releasePhone() {
        refresh?.cancel()
        overlay.releaseNow()
        awake.release()
    }

    private suspend fun run(call: LiveToolCall): DirectToolOutcome? {
        if (closed || cancelled.remove(call.id)) return null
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
                    put("next", "Ask the user aloud for a plain yes or no. The step then runs or is dropped by itself.")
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
            val seen = screen
            val result = withContext(Dispatchers.Default) { executeDirect(executor, mapped, seen) }
            if (generation == session) result.screen?.let { screen = it }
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
        gate,
        // Nobody typed these steps: what the model says the user authorized never skips a card.
        trustUserAuthorized = false,
        confirmSend = false,
        screenshots = settings.screenContent.first() == ScreenContent.ALL,
        appContext = context,
        inlineRisk = false,
        speculate = false,
    )

    private companion object {
        const val IDLE_RELEASE_MS = 8_000L
        const val NO_SERVICE =
            "VD can't control the phone: its accessibility service is off. Tell the user to turn on VD in Settings, Accessibility, then try again."
    }
}

/** A voice turn may take seconds. Never reinterpret an old index or gesture on a different frame. */
internal suspend fun executeDirect(executor: ToolExecutor, call: InputItem.FunctionCall, seen: CompressedScreen?): ToolResult {
    if (call.name !in setOf("tap", "long_press", "type_text", "scroll", "swipe", "press_key")) {
        return executor.execute(call, seen)
    }
    val read = executor.observe()
    val fresh = read.screen
    if (seen == null || fresh == null || fresh.captureBlocked || !sameDirectScreen(seen, fresh)) {
        return read.copy(output = "STOPPED: screen changed or unseen. Nothing was done. Choose again.\n\n" + read.output)
    }
    return executor.execute(call, fresh)
}

internal fun sameDirectScreen(a: CompressedScreen, b: CompressedScreen): Boolean =
    a.displayWidth == b.displayWidth && a.displayHeight == b.displayHeight && a.packageName == b.packageName &&
        a.text == b.text && a.visualHash == b.visualHash && a.elements.keys == b.elements.keys &&
        a.elements.all { (index, node) ->
            val next = b.elements.getValue(index)
            node.windowId == next.windowId && node.viewId == next.viewId && node.path == next.path
        }

internal suspend fun watchDirectScreen(check: suspend () -> Unit) {
    withTimeoutOrNull(3500L) {
        for (pause in listOf(550L, 800L, 1000L)) {
            delay(pause)
            check()
        }
    }
}

/** Live keeps every screen it was sent, under 65K tokens a minute: one screen's list gets this much at most. */
private const val MAX_TREE_CHARS = 5_000
private const val SCREEN_MARK = "# Screen\n"

private fun failure(reason: String) = DirectToolOutcome(buildJsonObject { put("error", reason) })

private fun outcome(result: ToolResult): DirectToolOutcome = DirectToolOutcome(directResponse(result.output), result.screenshot)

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
        "tap", "long_press", "type_text", "scroll", "swipe", "open_app" -> call.name to call.args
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
        "scroll" -> "Scrolling ${arg("direction")}".trim()
        "swipe" -> "Swiping"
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
