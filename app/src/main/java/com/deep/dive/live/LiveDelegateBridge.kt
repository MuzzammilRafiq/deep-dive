package com.deep.dive.live

import com.deep.dive.log.AppLog
import com.deep.dive.agent.bool
import com.deep.dive.agent.str
import com.deep.dive.app.AgentRunner
import com.deep.dive.app.ChatCard
import com.deep.dive.app.ChatUserGate
import com.deep.dive.app.RunEnd
import com.deep.dive.app.RunOutcome
import com.deep.dive.chat.ChatRepository
import com.deep.dive.chat.MessageRole
import com.deep.dive.overlay.DockCard
import com.deep.dive.overlay.OverlayUserGate
import com.deep.dive.overlay.approvalQuestion
import com.deep.dive.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Something the backend agent is waiting for; [key] tells one request from the next. */
data class DelegateApproval(
    val key: String,
    val question: String,
    val kind: Kind = Kind.CONFIRM,
    /** The answers a question offers; [question] names them too, for the voice. */
    val options: List<String> = emptyList(),
) {
    enum class Kind { CONFIRM, QUESTION, HAND_OFF }
}

/** How a delegated task ended: [text] is the agent's reply or, when [failed], what went wrong. */
data class DelegateResult(
    val text: String?,
    val failed: Boolean = false,
    /** Stopped, by the call or on the phone. */
    val stopped: Boolean = false,
    val conversationId: Long? = null,
)

/** A task still in line when the call lost its connection, with what was said before it. */
data class LeftTask(val task: String, val context: String?, val resultCount: Int? = null)

/** What [LiveDelegateBridge] needs from the agent that does the work; [AgentRunnerPort] is the real one. */
interface DelegateRunnerPort {
    /** Whether the task last accepted by [send] is still running. */
    val running: Boolean

    /** The run's step lines so far, in order; empty once it ended. */
    val steps: List<String>

    /** Steps added since [fromIndex]; defaults to slicing [steps]. */
    fun stepsFrom(fromIndex: Int): List<String> = steps.drop(fromIndex)

    /** Optional push listener fired on run completion, steps, or approval changes; null for poll-only ports. */
    fun observeChanges(scope: CoroutineScope, onChange: () -> Unit): Job? = null

    val approval: DelegateApproval?

    /** Starts [task]; false when another run is going. [context] is what was said before it, for the agent only. */
    fun send(conversationId: Long?, task: String, context: String? = null, resultCount: Int? = null): Boolean

    /** Passes [text] to the running task; false while it can't take it (still starting, or finishing). */
    fun steer(text: String): Boolean

    /** Read-only answer from this run's backend. Never an instruction or an approval. */
    fun ask(question: String): Deferred<String?>? = null
    fun stop()

    /** Nobody follows the task any more; it carries on by itself, and [rest] after it. */
    fun leave(rest: List<LeftTask> = emptyList())

    /** False when [approval] is no longer the one waiting. [text] answers a question in the user's words. */
    fun answer(approval: DelegateApproval, approved: Boolean, text: String? = null): Boolean

    /** How the last task ended; call it once [running] is false. */
    suspend fun result(): DelegateResult
}

/** [AgentRunner] as a [DelegateRunnerPort]. */
class AgentRunnerPort(
    private val runner: AgentRunner,
    private val chats: ChatRepository,
    private val now: () -> Long = System::currentTimeMillis,
) : DelegateRunnerPort {
    /** One task sent; [end] comes from the runner itself, so a run that takes the slot next is never mistaken for it. */
    private class Sent(val startedAt: Long) {
        @Volatile var end: RunEnd? = null
    }

    @Volatile private var sent: Sent? = null
    @Volatile private var onChangeCallback: (() -> Unit)? = null

    override val running: Boolean get() = sent.let { it != null && it.end == null }
    override val steps: List<String> get() = if (running) runner.liveSteps.value.map { it.text } else emptyList()

    override fun stepsFrom(fromIndex: Int): List<String> {
        if (!running) return emptyList()
        val live = runner.liveSteps.value
        if (fromIndex >= live.size) return emptyList()
        return List(live.size - fromIndex) { live[fromIndex + it].text }
    }

    override fun observeChanges(scope: CoroutineScope, onChange: () -> Unit): Job {
        onChangeCallback = onChange
        return scope.launch {
            launch { runner.liveSteps.drop(1).collect { onChange() } }
            launch { runner.chatGate.card.drop(1).collect { onChange() } }
        }.also { job ->
            job.invokeOnCompletion { if (onChangeCallback === onChange) onChangeCallback = null }
        }
    }

    /** The run asks in the chat until it first touches the device, and on the overlay's dock from then on. */
    override val approval: DelegateApproval?
        get() {
            if (!running) return null
            runner.chatGate.card.value?.let { card ->
                val key = "chat-${card.id}"
                return when (card) {
                    is ChatCard.Confirm -> DelegateApproval(key, approvalQuestion(card.category, card.summary))
                    is ChatCard.Ask -> question(key, card.question, card.options)
                    is ChatCard.HandOff -> DelegateApproval(key, card.reason, DelegateApproval.Kind.HAND_OFF)
                }
            }
            return when (val card = PhoneUseAccessibilityService.instance?.overlay?.state?.value?.card) {
                null -> null
                is DockCard.Confirm -> DelegateApproval("dock-${card.id}", approvalQuestion(card.category, card.summary))
                is DockCard.Ask -> question("dock-${card.id}", card.question, card.options)
                is DockCard.HandOff -> DelegateApproval("dock-${card.id}", card.reason, DelegateApproval.Kind.HAND_OFF)
            }
        }

    private fun question(key: String, question: String, options: List<String>) = DelegateApproval(
        key, if (options.isEmpty()) question else "$question (${options.joinToString(" / ")})", DelegateApproval.Kind.QUESTION, options,
    )

    override fun send(conversationId: Long?, task: String, context: String?, resultCount: Int?): Boolean {
        val next = Sent(now())
        val started = runner.send(conversationId, task, liveContext = context, resultCount = resultCount, onEnd = {
            next.end = it
            onChangeCallback?.invoke()
        })
        if (started) sent = next
        return started
    }

    // Only our own run: a run that took the slot since is not this port's to steer or stop.
    override fun steer(text: String): Boolean = running && runner.steer(text)

    override fun ask(question: String): Deferred<String?>? =
        if (running) runner.ask(question)?.also { it.invokeOnCompletion { onChangeCallback?.invoke() } } else null

    override fun stop() {
        if (running) runner.stop()
    }

    override fun leave(rest: List<LeftTask>) {
        if (running || rest.isNotEmpty()) runner.stopFollowingFromLive(rest)
    }

    override fun answer(approval: DelegateApproval, approved: Boolean, text: String?): Boolean {
        if (this.approval?.key != approval.key) return false
        if (approval.kind == DelegateApproval.Kind.HAND_OFF && !approved) {
            runner.stop()
            return true
        }
        val id = approval.key.substringAfter('-').toLong()
        val chat = approval.key.startsWith("chat-")
        val result = when (approval.kind) {
            DelegateApproval.Kind.CONFIRM -> when {
                chat -> if (approved) ChatUserGate.CONFIRM_YES else ChatUserGate.CONFIRM_NO
                else -> if (approved) OverlayUserGate.CONFIRM_YES else OverlayUserGate.CONFIRM_NO
            }
            DelegateApproval.Kind.QUESTION -> text?.takeIf { it.isNotBlank() } ?: if (approved) "Yes" else "No"
            DelegateApproval.Kind.HAND_OFF -> if (chat) ChatUserGate.HAND_OFF_DONE else OverlayUserGate.HAND_OFF_DONE
        }
        return if (chat) {
            runner.chatGate.answer(id, result)
        } else {
            PhoneUseAccessibilityService.instance?.overlay?.onCardResult?.invoke(id, result) == true
        }
    }

    override suspend fun result(): DelegateResult {
        val sent = sent
        val end = sent?.end ?: return DelegateResult(null, failed = true)
        // The runner's own text; the chat only fills in for a run that ended without one (offloaded to IO).
        val text = end.reply ?: end.conversationId?.let { id ->
            withContext(Dispatchers.IO) {
                chats.messages(id).catch { emit(emptyList()) }.first()
            }.lastOrNull { it.role == MessageRole.ASSISTANT && it.createdAt >= sent.startedAt }?.text
        }
        return DelegateResult(
            text,
            failed = end.outcome == RunOutcome.FAILED || end.outcome == RunOutcome.SERVICE_LOST,
            stopped = end.outcome == RunOutcome.CANCELLED,
            conversationId = end.conversationId,
        )
    }
}

/**
 * Lets a Live call hand phone tasks to deep-dive's backend agent, which does them one after the other. The voice model replies to what the agent
 * needs from the user and to its result; the steps in between stay here, for check_phone_task and the activity line.
 * With [asyncTools] a run_phone_task call gets exactly two responses, "started" and the result; approval requests go
 * as text notes ([tell]), as does everything for thinking models, whose calls close at once.
 *
 * Not thread-safe: the owner calls everything from one thread, and [tick] a few times a second.
 */
class LiveDelegateBridge(
    private val runner: DelegateRunnerPort,
    /** The chat the tasks go to; null starts one with the first task. */
    private var conversationId: Long?,
    private val asyncTools: Boolean,
    private val respond: (LiveToolResponse) -> Unit,
    /** Sends text the voice model should answer. */
    private val tell: (String) -> Unit,
    /** True when nobody is talking, so an update cuts no one off. */
    private val isIdle: () -> Boolean,
    /** When the user last spoke or typed, on [now]'s clock. */
    private val lastHeardAt: () -> Long,
    private val onActivity: (String?) -> Unit = {},
    private val onApprovalChanged: (String?) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    /** The backend's short name, such as ChatGPT; read when a task starts, as the run keeps its backend. */
    private val backendName: () -> String = { "" },
    /** What was said in the call since the last task; asked once for each task that starts. */
    private val recentContext: () -> String? = { null },
    /** The chat a finished task left its answer in. */
    private val onConversation: (Long) -> Unit = {},
    /** One line with the outcome of a task the user did not stop, for the transcript. */
    private val onResult: (String) -> Unit = {},
    /** Fallible send hooks returning false when the socket rejects; keeps notes queued across disconnects. */
    private val tryRespond: (LiveToolResponse) -> Boolean = { respond(it); true },
    private val tryTell: (String) -> Boolean = { tell(it); true },
    /** The tasks in line changed. */
    private val onQueue: (List<QueuedTask>) -> Unit = {},
    /** One of several tasks ended (task, outcome): the user may be looking elsewhere by then. */
    private val onOneOfMany: (QueuedTask, String) -> Unit = { _, _ -> },
) {
    /** A task, first in line ([queue]) and then running ([run]). */
    private class Run(
        val callId: String, val number: Int, val task: String, val context: String?, val resultCount: Int? = null,
    ) {
        var startedAt = 0L
        var agent = "Agent"
        val steps = mutableListOf<String>()
        /** The call is gone, with its session or cancelled by Gemini; the result is told as text. */
        var detached = false
        var approval: DelegateApproval? = null
        /** When the voice model was asked to get the user's answer; 0 until then. */
        var askedAt = 0L
        var lastUpdate: String? = null
        var stopped = false
        val questions = mutableMapOf<String, Deferred<String?>>()
        var lastQuestion: String? = null
        var questionedAt = 0L
    }

    /** Only a final result carries [data] that closes the open run call. */
    private class Note(val run: Run, val text: String, val data: JsonObject? = null, val approval: Boolean = false)

    private var run: Run? = null

    /** Tasks that wait for [run] to end, in order. */
    private val queue = ArrayDeque<Run>()
    private var lastNumber = 0

    /** A task is running or in line, or something about one is still to be told. */
    val busy: Boolean get() = run != null || queue.isNotEmpty() || notes.isNotEmpty()

    /** Updates the run could not take yet; those it never takes become the next task. */
    private val updates = mutableListOf<String>()

    /** What the current run was asked so far, and when that last grew: see [repeats]. */
    private val handed = mutableListOf<String>()
    private var handedAt = 0L

    /** Approval requests and results, waiting until nobody is talking. */
    private val notes = ArrayDeque<Note>()
    private var lastToldAt = 0L
    private var activity: String? = null
    private var observerJob: Job? = null

    /** True when the underlying runner pushes completion/step/approval notifications directly. */
    val isPushObserved: Boolean get() = observerJob?.isActive == true

    /** Attaches push change notifications from [runner] if supported; returns true when push-backed. */
    fun attachObserver(scope: CoroutineScope, onChange: () -> Unit): Boolean {
        observerJob?.cancel()
        observerJob = runner.observeChanges(scope, onChange)
        return observerJob != null
    }

    /** Remaining ms before the next queued note may flush, or null if no notes are queued. */
    fun nextFlushDelayMs(): Long? {
        if (notes.isEmpty()) return null
        return (NOTE_GAP_MS - (now() - lastToldAt)).coerceAtLeast(0L)
    }

    /** Answers one function call from the voice model. */
    fun handle(call: LiveToolCall) {
        AppLog.i("live") { "Gemini calls ${call.name} ${call.args} (${call.id})" }
        // The voice model answers the function's result aloud, so a note now would talk over it.
        lastToldAt = now()
        // Speech used for a question, update or separate task cannot also approve a pending action.
        // A steer can itself answer a free-form question, so preserve that case.
        run?.let {
            if (it.askedAt != 0L && call.name != ANSWER_TASK_APPROVAL &&
                !(call.name == STEER_PHONE_TASK && it.approval?.kind == DelegateApproval.Kind.QUESTION)
            ) it.askedAt = maxOf(it.askedAt, lastHeardAt())
        }
        if (repeats(call)) return respondToRepeat(call)
        val response = try {
            when (call.name) {
                RUN_PHONE_TASK -> return start(call)
                STEER_PHONE_TASK -> steer(call.args.str("instruction")?.trim().orEmpty())
                CHECK_PHONE_TASK -> progress(call.args.str("question")?.trim().orEmpty())
                ANSWER_TASK_APPROVAL -> answer(call.args.bool("approved"), call.args.str("answer"))
                STOP_PHONE_TASK -> stopTask((call.args["number"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt())
                else -> error("There is no function called ${call.name}.")
            }
        } catch (e: IllegalArgumentException) {
            error("Invalid arguments: ${e.message}")
        }
        respond(LiveToolResponse(call.id, call.name, response))
    }

    /**
     * Whether [call] only asks again for what the running task was already asked. Every answer to a call makes the voice
     * model speak once more, and at times it calls again instead: one "again" from the user became 13 hand-overs. So what
     * says nothing new counts only when the user has spoken since.
     */
    fun repeats(call: LiveToolCall): Boolean {
        val text = when (call.name) {
            RUN_PHONE_TASK -> call.args["task"]
            STEER_PHONE_TASK -> call.args["instruction"]
            else -> return false
        }.let { (it as? JsonPrimitive)?.content.orEmpty() }
        if (run == null && queue.isEmpty() || lastHeardAt() > handedAt) return false
        val said = wordsOf(text)
        return said.isNotEmpty() && handed.any { wordsOf(it).containsAll(said) }
    }

    private fun respondToRepeat(call: LiveToolCall) {
        AppLog.w("live") { "not passed on: the task was already asked this, and the user has said nothing since" }
        val silent = asyncTools && call.name == RUN_PHONE_TASK
        respond(
            LiveToolResponse(
                call.id, call.name, data("status", "It already has this; nothing was sent again. Stay quiet until the result arrives."),
                willContinue = if (silent) false else null,
                // Silent, or this answer would set off the next repeat.
                scheduling = if (silent) LiveToolScheduling.SILENT else null,
            ),
        )
    }

    private fun wordsOf(text: String): Set<String> = WORD.findAll(text.lowercase()).map { it.value }.toSet()

    /** Approve or Deny tapped on screen: the tap itself is the user's answer, so no guard applies. */
    fun answerApprovalFromUi(approved: Boolean, text: String? = null): Boolean {
        val run = run ?: return false
        val approval = run.approval ?: return false
        if (!runner.answer(approval, approved, text)) return false
        answered(run)
        return true
    }

    /** What the running task waits for, if anything. */
    val approval: DelegateApproval? get() = run?.approval

    /** Stop pressed during the call. False when no task runs. */
    fun stopFromUi(): Boolean {
        if (run == null && queue.isEmpty()) return false
        stopTask(null)
        return true
    }

    /** One waiting task taken out on the screen. */
    fun removeQueued(number: Int): Boolean {
        val gone = queue.find { it.number == number } ?: return false
        queue -= gone
        drop(gone)
        queueChanged()
        return true
    }

    /** Follows the run and passes on what is due. */
    suspend fun tick() {
        run?.let { update(it) }
        // Also when the phone was taken by something else before.
        startNext()
        report()
        flush()
    }

    /** The Live session was replaced by a fresh one: what is left of the run is told as text. */
    fun onSessionReplaced() {
        run?.detached = true
        queue.forEach { it.detached = true }
        notes.forEach { it.run.detached = true }
    }

    /** Gemini dropped these calls (the user spoke over them): their task goes on, but a response would be ignored. */
    fun onCallsCancelled(ids: List<String>) {
        (listOfNotNull(run) + queue + notes.map { it.run }).forEach { if (it.callId in ids) it.detached = true }
    }

    /**
     * The bridge's part is over: the connection was lost, or the call controls the phone itself now. A task still running
     * carries on by itself, then those in line, and each answers in a notification; hanging up stops it ([AgentRunner.stopFromLive]).
     */
    fun dispose() {
        observerJob?.cancel()
        observerJob = null
        run?.let(::cancelQuestions)
        runner.leave(queue.map { LeftTask(it.task, it.context, it.resultCount) })
        queue.clear()
        queueChanged()
        run = null
        updates.clear()
        notes.clear()
        onApprovalChanged(null)
        report()
    }

    // A later utterance is a follow-up unless explicitly marked independent. Calls issued
    // together in one utterance keep their separate slots. Never infer intent from app names.
    internal fun followsUp(call: LiveToolCall): Boolean =
        call.name == RUN_PHONE_TASK && run?.stopped == false && runner.running &&
            lastHeardAt() > handedAt && (call.args["queue"] as? JsonPrimitive)?.content != "true"

    private fun start(call: LiveToolCall) {
        // An async call stays open for the result, so any other answer has to close it.
        fun close(response: JsonObject) = respond(
            LiveToolResponse(
                call.id, call.name, response,
                willContinue = if (asyncTools) false else null,
                scheduling = if (asyncTools) LiveToolScheduling.WHEN_IDLE else null,
            ),
        )
        val task = (call.args["task"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (task.isEmpty()) return close(error("Say what the phone agent should do."))
        if (followsUp(call)) {
            // Close this call only. The original call still owns the run and its final result.
            AppLog.i("live") { "forwarding follow-up to active task ${run?.number}" }
            return close(steer(task, mayAnswer = false))
        }
        if (queue.size >= MAX_QUEUE) return close(error("$MAX_QUEUE tasks are already in line. Ask again when some are done."))
        // Only a typed hint from this tool call may narrow the run. Never parse the transcript or a screen.
        val count = (call.args["result_count"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.intOrNull?.takeIf { it > 0 }
        val next = Run(call.id, lastNumber + 1, task, recentContext(), count)
        val status = if (run != null || queue.isNotEmpty()) {
            queue += next
            noteHanded(task)
            queueChanged()
            "In line as task ${next.number}, after ${queue.size - 1 + if (run != null) 1 else 0} other. It starts by itself; don't call again."
        } else {
            if (!begin(next)) return close(error("The phone agent is busy with something else. Try again when it's done."))
            "${next.agent} started on it. It isn't done yet."
        }
        lastNumber = next.number
        respond(
            LiveToolResponse(
                call.id, call.name, data("status", status),
                // Answered, so the user sees "on it" right away.
                willContinue = if (asyncTools) true else null,
                scheduling = if (asyncTools) LiveToolScheduling.WHEN_IDLE else null,
            ),
        )
    }

    /** False when the agent is taken by a run that isn't the call's. */
    private fun begin(next: Run): Boolean {
        next.startedAt = now()
        next.agent = backendName().ifBlank { "Agent" }
        if (!runner.send(conversationId, next.task, next.context, next.resultCount)) return false
        run = next
        // Those in line were handed over too: asked for again, they are still repeats.
        handed.clear()
        handed += queue.map { it.task }
        noteHanded(next.task)
        report()
        return true
    }

    private fun startNext() {
        if (run != null) return
        val next = queue.firstOrNull() ?: return
        queue.removeFirst()
        if (begin(next)) queueChanged() else queue.addFirst(next)
    }

    private fun queueChanged() = onQueue(queue.map { QueuedTask(it.number, it.task) })

    /** A task that never ran: only its open call is closed. */
    private fun drop(gone: Run) {
        if (asyncTools && !gone.detached) closeCall(gone, data("status", "cancelled"), LiveToolScheduling.SILENT)
    }

    private fun noteHanded(text: String) {
        handed += text
        handedAt = now()
    }

    private fun steer(text: String, mayAnswer: Boolean = true): JsonObject {
        if (text.isEmpty()) return error("Say what to change.")
        val run = run ?: return error("The phone agent isn't working on anything. Use $RUN_PHONE_TASK.")
        noteHanded(text)
        if (run.stopped) {
            updates += text
            return data("status", "The phone agent starts on it in a moment.")
        }
        // A run waiting on a question reads nothing else until it is answered.
        val asked = run.approval?.takeIf { it.kind == DelegateApproval.Kind.QUESTION }
        if (mayAnswer && asked != null && heardSinceAsked(run) && runner.answer(asked, true, text)) {
            answered(run)
        } else {
            run.lastUpdate = clip(text, STEP_CHARS)
            if (updates.isNotEmpty() || !runner.steer(text)) {
                updates += text
                return data("status", "Update pending for the current task. Do not send it again.")
            }
        }
        return data("status", "Sent your update to the running phone agent.")
    }

    private fun ask(run: Run, question: String): String {
        if (question in run.questions || (question == run.lastQuestion && lastHeardAt() <= run.questionedAt)) {
            return "Already asked. Do not send again."
        }
        if (run.questions.size >= MAX_QUESTIONS) return "Question limit reached. Use the recent steps."
        val answer = runner.ask(question) ?: return "No answer available yet. Use the recent steps."
        run.questions[question] = answer
        run.lastQuestion = question
        run.questionedAt = now()
        return "Asked the agent. Wait for [agent answer] without repeating the question."
    }

    private suspend fun collectAnswers(run: Run) {
        val pending = run.questions.iterator()
        while (pending.hasNext()) {
            val (question, answer) = pending.next()
            if (!answer.isCompleted) continue
            pending.remove()
            // Only completed requests reach here. A failed question cannot end the call.
            val text = if (answer.isCancelled) null else answer.await()?.let(::speakable)
            val summary = text?.takeIf { it.isNotBlank() }
                ?: "Couldn't get a detailed answer. Latest step: ${run.steps.lastOrNull() ?: "starting"}"
            notes += Note(run, "[agent answer] Task ${run.number}, still in progress. " +
                "Question: ${clip(question, STEP_CHARS)}\nAnswer: $summary")
        }
    }

    private fun cancelQuestions(run: Run) {
        run.questions.values.forEach { it.cancel() }
        run.questions.clear()
        notes.removeAll { it.run === run && it.data == null && !it.approval }
    }

    private fun progress(question: String): JsonObject {
        val run = run
        val waiting = JsonArray(queue.map { JsonPrimitive("${it.number}: ${clip(it.task, STEP_CHARS)}") })
        if (run == null) {
            if (queue.isEmpty()) return data("status", "The phone agent isn't working on anything.")
            return buildJsonObject {
                put("status", "about to start")
                put("inLine", waiting)
            }
        }
        return buildJsonObject {
            put("number", run.number)
            if (question.isNotBlank() && !run.stopped) put("questionStatus", ask(run, question))
            put("status", if (run.approval != null) "waiting for the user's answer" else "working")
            put("task", run.task)
            run.lastUpdate?.let { put("latestInstruction", it) }
            put("secondsSoFar", (now() - run.startedAt) / 1000)
            put("steps", JsonArray(run.steps.takeLast(RECENT_STEPS).map(::JsonPrimitive)))
            run.approval?.let { put("needsApproval", it.question) }
            if (queue.isNotEmpty()) put("inLine", waiting)
        }
    }

    /** The model has been seen approving on its own; only the user's own words count. */
    private fun heardSinceAsked(run: Run): Boolean = run.askedAt != 0L && lastHeardAt() > run.askedAt

    private fun answer(approved: Boolean?, text: String?): JsonObject {
        val run = run
        val approval = run?.approval ?: return error("Nothing is waiting for approval.")
        if (approved == null) return error("Say whether the user approved.")
        if (!heardSinceAsked(run)) return error("The user hasn't answered yet. Ask them, and wait for their answer.")
        if (!runner.answer(approval, approved, text)) return error("That was already answered.")
        answered(run)
        return data(
            "status",
            when {
                approval.kind == DelegateApproval.Kind.QUESTION -> "Passed on; the agent carries on."
                approved -> "Approved; the agent carries on."
                else -> "Refused; the agent won't do it."
            },
        )
    }

    private fun answered(run: Run) {
        // The runner may still show the card for a moment; update() clears the approval once it is gone.
        notes.removeAll { it.approval }
        run.askedAt = 0
        onApprovalChanged(null)
    }

    /** Stops task [number], or without one the running task and all in line. */
    private fun stopTask(number: Int?): JsonObject {
        val run = run
        if (number != null && number != run?.number) {
            return if (removeQueued(number)) data("status", "Taken out of the line.") else error("There is no task $number in line.")
        }
        if (run == null && queue.isEmpty()) return error("The phone agent isn't working on anything.")
        if (number == null) clearQueue()
        updates.clear()
        handed.clear() // The same may be wanted after all.
        handed += queue.map { it.task }
        if (run != null) {
            run.stopped = true
            cancelQuestions(run)
            runner.stop()
        }
        return data("status", if (queue.isEmpty()) "Stopped." else "Stopped. The next one in line starts now.")
    }

    private fun clearQueue() {
        if (queue.isEmpty()) return
        val gone = queue.toList()
        queue.clear()
        gone.forEach(::drop)
        queueChanged()
    }

    private suspend fun update(run: Run) {
        // Read before the rest: a run that ends meanwhile is picked up on the next tick, with its last steps seen.
        val running = runner.running
        runner.stepsFrom(run.steps.size).forEach { run.steps += clip(it, STEP_CHARS) }
        if (running && !run.stopped) while (updates.isNotEmpty() && runner.steer(updates.first())) updates.removeAt(0)

        val approval = if (running) runner.approval else null
        if (approval?.key != run.approval?.key) {
            run.approval = approval
            run.askedAt = 0
            // Also when it was answered on the dock or in the chat instead.
            notes.removeAll { it.approval }
            onApprovalChanged(approval?.question)
            if (approval != null) {
                val ask = when (approval.kind) {
                    DelegateApproval.Kind.CONFIRM -> "It wants the user's OK for this: "
                    DelegateApproval.Kind.QUESTION -> "It asks the user: "
                    DelegateApproval.Kind.HAND_OFF -> "It needs the user to do this on the phone themselves, then say they're done: "
                } + clip(approval.question, APPROVAL_CHARS)
                notes += Note(run, "[agent needs approval] $ask\nAsk the user, then call $ANSWER_TASK_APPROVAL.", approval = true)
            }
        }
        if (running) {
            collectAnswers(run)
            return
        }
        cancelQuestions(run)

        val end = runner.result()
        this.run = null
        end.conversationId?.let {
            conversationId = it
            onConversation(it)
        }
        if (run.stopped) {
            // The user asked for this and stop_phone_task already answered; just close the call.
            if (asyncTools && !run.detached) closeCall(run, data("status", "stopped"), LiveToolScheduling.SILENT)
        } else {
            finish(run, end)
            // Stopped on the phone: the user wants nothing more of it.
            if (end.stopped) {
                updates.clear()
                clearQueue()
            }
        }
        startLeftOver()
        startNext()
    }

    private fun finish(run: Run, end: DelegateResult) {
        AppLog.i("live") { "the handed-over task ended: failed=${end.failed} stopped=${end.stopped}\n${end.text}" }
        val text = end.text?.let(::speakable)?.ifEmpty { null }
        val bad = end.failed || end.stopped
        val result = text ?: if (bad) "The task failed without saying why." else "Done, without an answer."
        onResult("${run.agent}: ${clip(result, RESULT_LINE_CHARS)}")
        val oneOfMany = queue.isNotEmpty() || run.number > 1
        if (oneOfMany) onOneOfMany(QueuedTask(run.number, run.task), result)
        val which = if (oneOfMany) " task ${run.number} (${clip(run.task, ACTIVITY_CHARS)})" else ""
        notes += if (bad) {
            Note(run, "[agent failed]$which $result\n\nTell the user in 3 to 10 words.", error(result))
        } else {
            Note(
                run,
                "[agent finished]$which Its answer:\n$result\n\nTell the user the outcome in one tiny phrase, or the answer if they asked for one.",
                data("result", result),
            )
        }
    }

    /** Updates that came too late for the run that just ended are the next task; its call is long closed. */
    private fun startLeftOver() {
        if (updates.isEmpty()) return
        val task = updates.joinToString("\n")
        updates.clear()
        val next = Run("", ++lastNumber, task, recentContext()).apply { detached = true }
        if (!begin(next)) tell("[agent failed] The phone agent is busy, so it didn't get this: $task")
    }

    /** Passes on one approval request or result, only when nobody is talking; keeps it queued if sending fails. */
    private fun flush() {
        if (now() - lastToldAt < NOTE_GAP_MS || !isIdle()) return
        val note = notes.firstOrNull() ?: return
        val sent = if (note.data == null || !asyncTools || note.run.detached) {
            tryTell(note.text)
        } else {
            closeCall(note.run, note.data, LiveToolScheduling.WHEN_IDLE)
        }
        if (!sent) return
        notes.removeFirst()
        lastToldAt = now()
        if (note.approval) note.run.askedAt = now()
    }

    private fun closeCall(run: Run, data: JsonObject, scheduling: LiveToolScheduling): Boolean =
        tryRespond(LiveToolResponse(run.callId, RUN_PHONE_TASK, data, willContinue = false, scheduling = scheduling))

    private fun report() {
        val run = run
        val next = when {
            run == null -> null
            run.approval != null -> "${run.agent} needs your approval"
            else -> "${run.agent} · ${run.steps.lastOrNull()?.let { clip(it, ACTIVITY_CHARS) } ?: "Starting…"}"
        }
        if (next == activity) return
        activity = next
        onActivity(next)
    }

    private fun data(key: String, value: String) = buildJsonObject { put(key, value) }
    private fun error(reason: String) = data("error", reason)

    private companion object {
        /** Leaves the voice model a moment to start answering one thing before the next. */
        const val NOTE_GAP_MS = 250L
        const val RECENT_STEPS = 10
        const val MAX_QUESTIONS = 3
        const val MAX_QUEUE = 10
        const val STEP_CHARS = 200
        const val APPROVAL_CHARS = 300
        const val ACTIVITY_CHARS = 60
        const val RESULT_LINE_CHARS = 200
    }
}

private const val CONTEXT_TURNS = 4
private const val CONTEXT_CHARS = 200

/** The last few turns of [lines] as a note for the backend agent, which hears nothing of the call; null without any. */
internal fun liveContext(lines: List<LiveTranscriptLine>): String? {
    val turns = lines.mapNotNull { line ->
        val who = when (line.role) {
            LiveTranscriptLine.Role.USER -> "User"
            LiveTranscriptLine.Role.ASSISTANT -> "Voice assistant"
            LiveTranscriptLine.Role.TOOL, LiveTranscriptLine.Role.SYSTEM -> return@mapNotNull null
        }
        if (line.text.isBlank()) null else "$who: ${clip(line.text, CONTEXT_CHARS)}"
    }.takeLast(CONTEXT_TURNS)
    if (turns.isEmpty()) return null
    return "[Recent Live context] Just said in the user's voice call, only to make sense of the next message, which is the task:\n" +
        turns.joinToString("\n")
}

private const val MAX_SPOKEN_CHARS = 1200
private val CODE_BLOCK = Regex("```[\\s\\S]*?(```|$)")
private val INLINE_CODE = Regex("`([^`\\n]+)`")
private val MARKDOWN_LINK = Regex("!?\\[([^\\]]*)]\\([^)]*\\)")
private val BARE_LINK = Regex("https?://\\S+")
private val TABLE_RULE = Regex("^[ \\t]*\\|[ \\t|:-]*\\|[ \\t]*$", RegexOption.MULTILINE)
private val TABLE_ROW = Regex("^[ \\t]*\\|(.*)\\|[ \\t]*$", RegexOption.MULTILINE)
private val BULLET = Regex("^[ \\t]*[-+][ \\t]+", RegexOption.MULTILINE)
private val MARKS = Regex("[*_#>]+")
private val SPACES = Regex("\\s+")
private val WORD = Regex("[\\p{L}\\p{M}\\p{N}]+")

/**
 * A reply as the voice model gets it: no markdown, code or links, and at most about [MAX_SPOKEN_CHARS] characters.
 * Live keeps everything it is sent, and long text tempts it to read it out, and the rest is left out.
 */
fun speakable(text: String): String {
    val plain = text
        .replace(CODE_BLOCK, " [code] ")
        .replace(INLINE_CODE, "$1")
        .replace(MARKDOWN_LINK, "$1")
        .replace(BARE_LINK, "[link]")
        .replace(TABLE_RULE, "")
        .replace(TABLE_ROW) { row -> row.groupValues[1].split("|").joinToString(", ") { it.trim() } + "." }
        .replace(BULLET, "")
        .replace(MARKS, "")
    val line = oneLine(plain)
    if (line.length <= MAX_SPOKEN_CHARS) return line
    // End on a sentence where possible, and say how much was left out.
    val cut = line.take(MAX_SPOKEN_CHARS)
    val sentence = cut.lastIndexOf(". ")
    val kept = if (sentence > 0) cut.take(sentence + 1) else cut
    return "$kept … (${line.length - kept.length} more characters left out)"
}

private fun oneLine(text: String) = text.replace(SPACES, " ").trim()

internal fun clip(text: String, max: Int): String = oneLine(text).let { if (it.length > max) it.take(max - 1) + "…" else it }

/** 0:42, 12:05: elapsed time for the screen. */
private fun clock(ms: Long): String = "${ms / 60_000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"
