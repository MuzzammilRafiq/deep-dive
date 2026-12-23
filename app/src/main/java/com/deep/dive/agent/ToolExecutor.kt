package com.deep.dive.agent

import com.deep.dive.i18n.tr
import com.deep.dive.chat.ForgottenMemory
import com.deep.dive.chat.MemoryRef
import com.deep.dive.chat.PlanRevision
import com.deep.dive.files.FileTools
import com.deep.dive.log.AppLog
import com.deep.dive.log.msSince
import com.deep.dive.model.InputItem
import com.deep.dive.model.ToolSpec
import com.deep.dive.phone.ContactAdder
import com.deep.dive.phone.SmsTool
import com.deep.dive.risk.RiskCategory
import com.deep.dive.risk.RiskGuard
import com.deep.dive.risk.RiskMatch
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.CompressedScreen
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.hypot

data class ToolResult(
    val output: String,
    val screen: CompressedScreen?,
    val screenshot: ByteArray?,
    val finishedSummary: String?,
    /** True when the tool acted on or read the phone screen (not a file, ask_user, finish or list_apps call). */
    val deviceTool: Boolean = false,
    /** finish's success (default true); false when the model reported the task could not be done. */
    val finishedOk: Boolean = true,
    /** A memory remember saved; the reply shows "기억했어요 · <text> [취소]" for it. */
    val remembered: MemoryRef? = null,
    /** A memory forget removed; the reply shows "잊었어요 · <text> [되돌리기]" for it. */
    val forgotten: ForgottenMemory? = null,
    val fact: ActionFact = ActionFact.Unknown,
    val plan: PlanRevision? = null,
    val screenPending: Boolean = false,
)

/** Malformed or missing arguments; reported as "ERROR: invalid arguments: ...". */

/** A step that could not be carried out; reported as "ERROR: ...". */
private class StepFail(message: String, val fact: ActionFact = ActionFact.Failed) : Exception(message)

/** A downstream progress collector failed. Carry its exception through the device-error handlers, then rethrow it. */
private class ProgressDeliveryFailed(val original: Exception) : CancellationException()

/** Preserve a dispatched action across a failed readback, and propagate a failure delivering its progress. */
internal suspend fun withActionFacts(
    onFact: suspend (ActionFact) -> Unit,
    run: suspend (suspend (ActionFact) -> Unit) -> ToolResult,
): ToolResult {
    var lastFact: ActionFact? = null
    val result = try {
        run { fact ->
            if (fact === ActionFact.Interrupted && lastFact != null) return@run
            lastFact = fact
            try {
                onFact(fact)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ProgressDeliveryFailed(e)
            }
        }
    } catch (e: ProgressDeliveryFailed) {
        throw e.original
    }
    return when (result.fact) {
        ActionFact.Failed, ActionFact.Interrupted -> lastFact?.let { result.copy(fact = it) } ?: result
        else -> result
    }
}

/** The element the model chose is no longer on the live screen [fresh]; nothing was done. */
private class StaleTarget(val fresh: CompressedScreen, val fact: ActionFact = ActionFact.TargetChanged) : Exception("screen changed: $fact")

/** [screen] may not be shown: it could not be captured, or with [moving] it was captured but kept changing meanwhile. */
private class WithheldScreen(val screen: CompressedScreen, val moving: Boolean = false) :
    Exception(if (moving) "the screen kept changing" else "screen capture failed")

/**
 * [trustUserAuthorized] false (a run started from a card button, whose text the user did not write) makes
 * every SEND ask for confirmation even when the model sets user_authorized.
 */
class ToolExecutor(
    private val device: DeviceController,
    gate: UserGate,
    files: FileTools? = null,
    private val trustUserAuthorized: Boolean = true,
    memory: MemoryAccess? = null,
    phone: PhoneAccess? = null,
    /** Notification and text-message tools (see [MessagingAccess]); null = none. */
    messaging: MessagingAccess? = null,
    /**
     * Settings "메시지 보내기 전 확인" (see [ConfirmPolicy]): false lets SEND and CHANGE go without a card. It applies
     * only where the user wrote the request ([trustUserAuthorized]); send_sms, MONEY and SECURITY always ask, and
     * DELETE asks unless the user asked for that deletion ([deleteSkips]).
     */
    confirmSend: Boolean = true,
    /** Settings "모델에 보내는 화면 내용: 글자만": false keeps screenshots out of the run (the screen tree still goes). */
    private val screenshots: Boolean = true,
    /**
     * An earlier run of this conversation read third-party text (ChatRepository.thirdPartySeen): its
     * history may carry that text, so remember only guesses, user_authorized is ignored, the confirm setting
     * does not skip cards.
     */
    private val historyTainted: Boolean = false,
    /** The app context, for modules that read the phone themselves (see [ToolDeps.context]); null in unit tests. */
    appContext: android.content.Context? = null,
    /** Settings "AI 안전 검사": the acting model's inline risk declaration counts (see [RiskJudge]); false = keywords only. */
    private val inlineRisk: Boolean = false,
    /** Use quick-settle + ScreenWatch speculation (true in AgentLoop; false when caller has no ScreenWatch). */
    private val speculate: Boolean = true,
    /** List the status and navigation bar too. False leaves them out while an app is in front (a small context). */
    private val systemBars: Boolean = true,
    /** Live Direct has its own bounded late-screen refresh instead of AgentLoop’s speculative watch. */
    private val liveDirect: Boolean = false,
    /** A correction ends a running sequence at the next safe boundary. */
    private val steering: SteeringQueue? = null,
    /** Builds the run's tool modules; tests may add one (see [ToolRegistry] for adding a module for real). */
    registry: (ToolDeps) -> List<ToolModule> = ToolRegistry::modules,
) {
    private class PromptSuperseded : Exception()

    // A correction dismisses an obsolete card. A manual hand-off still requires the user
    // to give control back, and a read-only status question never signals the queue.
    private val promptGate = if (steering == null) gate else object : UserGate by gate {
        private suspend fun <T : Any> awaitPrompt(block: suspend () -> T): T {
            val result = steering.whileCurrent(block)
            if (result == null || steering.pending()) throw PromptSuperseded()
            return result
        }

        override suspend fun confirm(category: RiskCategory, summary: String) =
            awaitPrompt { gate.confirm(category, summary) }

        override suspend fun ask(question: String, options: List<String>) =
            awaitPrompt { gate.ask(question, options) }
    }

    /**
     * The gate for every confirmation the setting may skip; send_sms keeps [gate] (it always asks). Decided at each
     * confirmation: a card is skipped only while the switch is off, the user wrote the request, the history is clean
     * and this run has not read third-party text so far (a screen, a notification, a mail).
     */
    private val confirming: UserGate = ConfirmPolicyGate(promptGate) {
        confirmSend || !trustUserAuthorized || historyTainted || runThirdParty
    }
    /** Third-party text entered this run itself (history aside). */
    @Volatile private var runThirdParty = false

    /** True once text the user did not write entered the run, here or in an earlier run (see [markThirdParty]). */
    val thirdPartySeen: Boolean get() = historyTainted || runThirdParty

    /**
     * Records that text the user did not write entered the run (e.g. a hosted web search, reported by the loop);
     * from then on remember only stores guesses. Tool outputs and screens mark it by themselves.
     */
    fun markThirdParty() {
        runThirdParty = true
    }

    /** What the user wrote in this run (the message and any instruction sent while it works), normalized. */
    private val userWords = StringBuilder()

    /**
     * Records [text] as the user's own words for this run. Once the run has read third-party text, user_authorized
     * only counts for a send whose text appears in them verbatim (see [userAuthorized]).
     */
    fun userSaid(text: String) {
        userWords.append(' ').append(norm(text))
    }

    /**
     * Whether the user's own words in this run fix both [to] and exactly [body]: the text appears verbatim and the
     * recipient's number or name does too, as a number or a word of its own ([saysNumber], [saysName]). Such a send
     * was decided by the user, so it needs no card whatever the run read since. Never in an untrusted
     * run, and never for the helper.
     */
    fun userFixedSend(to: String, body: String): Boolean {
        if (!trustUserAuthorized || helperCall) return false
        val words = userWords.toString()
        val text = norm(body)
        if (text.isEmpty() || !words.contains(text)) return false
        return if (to.none(Char::isLetter)) saysNumber(words, to) else saysName(words, to)
    }

    /**
     * Whether the user's own words in this run ask for a deletion (a delete verb in [userWords]). Deterministic: what
     * the run read on screens never counts. Never in an untrusted run, and never for the helper.
     */
    fun userAskedDelete(): Boolean {
        if (!trustUserAuthorized || helperCall) return false
        val words = userWords.toString()
        return DELETE_VERBS_CJK.any { it in words } || DELETE_VERBS_EN.containsMatchIn(words)
    }

    /**
     * Whether the user's own words in this run ask to call this recipient: a call word, and either [number] as a
     * number of its own or one of [names] as a word of its own ([saysNumber], [saysName]). Asking about a phone
     * number or the call log, or not to call, is not asking to call. Deterministic like [userAskedDelete].
     */
    fun userAskedCall(names: List<String>, number: String): Boolean {
        if (!trustUserAuthorized || helperCall) return false
        var words = userWords.toString()
        NOT_A_CALL.forEach { words = words.replace(it, " ") }
        words = NOT_A_CALL_EN.replace(words, " ")
        if (CALL_WORDS_CJK.none { it in words } && !CALL_WORDS_EN.containsMatchIn(words)) return false
        return saysNumber(words, number) || names.any { saysName(words, it) }
    }

    /**
     * Whether the user's own words in this run ask for a new alarm; asking to stop, remove or look at one does not
     * count. The time and the label are the model's, so this holds only while the run has read nothing third-party
     * that could have chosen them. Deterministic like [userAskedDelete].
     */
    fun userAskedAlarm(): Boolean {
        if (!trustUserAuthorized || helperCall || runThirdParty) return false
        val words = NOT_AN_ALARM.fold(userWords.toString()) { left, phrase -> phrase.replace(left, " ") }
        return ALARM_WORDS_CJK.any { it in words } || ALARM_WORDS_EN.containsMatchIn(words)
    }

    /** Whether the user's own words in this run ask to start a timer; as [userAskedAlarm]. */
    fun userAskedTimer(): Boolean {
        if (!trustUserAuthorized || helperCall || runThirdParty) return false
        val words = NOT_A_TIMER.fold(userWords.toString()) { left, phrase -> phrase.replace(left, " ") }
        return TIMER_WORDS_CJK.any { it in words } || TIMER_WORDS_EN.containsMatchIn(words)
    }

    /**
     * Whether the user's own words in this run give this contact: [number] (6+ digits) as a number of its own, the
     * [name], and the [email] when there is one. A name or an address the model chose still gets the card.
     */
    fun userGaveContact(name: String, number: String, email: String?): Boolean {
        if (!trustUserAuthorized || helperCall) return false
        val words = userWords.toString()
        return number.count(Char::isDigit) >= 6 && saysNumber(words, number) && saysName(words, name) &&
            (email == null || norm(email).let { it.isNotEmpty() && it in words })
    }

    /**
     * A DELETE that may go without a card: the user asked for a deletion ([userAskedDelete]) and the model declares
     * this one is what they named, a single item (or exactly those named) and recoverable, and no permanent or bulk
     * word ([RiskGuard.irreversible]) is on the control or its dialog. No judgment (off, slow, failed): the card.
     */
    private fun deleteSkips(judgment: RiskJudge.Judgment?, vararg texts: String?): Boolean =
        judgment != null && judgment.category == RiskCategory.DELETE && judgment.requested && !judgment.bulk &&
            !judgment.irreversible && userAskedDelete() && !userAskedBulkDelete() &&
            !RiskGuard.irreversible(*texts, judgment.effect)

    /**
     * Whether the user's words ask to delete everything or many items ("전부 삭제", "delete all"). Such a request is
     * carried out one item at a time, and each single delete may look requested and not bulk to the model, so it keeps
     * the card on every step.
     */
    private fun userAskedBulkDelete(): Boolean {
        val words = norm(userWords.toString())
        return BULK_WORDS_CJK.any { it in words } || BULK_WORDS_EN.containsMatchIn(words)
    }

    /** True while the delegate helper's call runs: the helper never saw the user's words (see [userAuthorized]). */
    private var helperCall = false

    /** This run's tool modules, from [ToolRegistry] unless a test passes its own list. */
    private val modules: List<ToolModule> = registry(
        ToolDeps(
            device, promptGate, confirming, files, memory, phone, messaging,
            runTainted = { runThirdParty }, historyTainted = historyTainted, screen = ScreenModule(), context = appContext,
            userFixedSend = ::userFixedSend, userAskedDelete = ::userAskedDelete,
            userAskedCall = ::userAskedCall, userAskedAlarm = ::userAskedAlarm, userAskedTimer = ::userAskedTimer,
            userGaveContact = ::userGaveContact,
        ),
    )

    /** Tools whose output is the user's own words or data (see [ToolModule.userText]). */
    private val userText: Set<String> = modules.flatMapTo(HashSet()) { it.userText }

    /** Every module's offered tools, in registry order (the model prompt; see ToolSpecsPinTest). */
    val specs: List<ToolSpec> = modules.flatMap { m -> m.offered.let { offered -> m.specs.filter { it.name in offered } } }

    /** Reuse registered screen, user and completion tools for app reads, without a second tool catalog. */
    internal val lookupSpecs: List<ToolSpec> by lazy {
        val readers = modules.filter { it is ScreenModule || it is UserModule || it is ReplyModule }
        specs.filter { spec -> spec.name != "delegate" && readers.any { it.handles(spec.name) } }
    }

    /** [DeviceController.interruptions] when the screen was last read; a newer count makes indices stale. */
    private var seenInterruptions: Int? = null
    // A later re-read can belong to the user who took over the screen, even if it shows the same app.
    private var actionSession: Int? = null

    /** The app the last open_app / open_route opened; its settle is short when that app was already in front. */
    private var launchedPackage: String? = null

    /** Settle and screen-read time of the calls since the loop last reset it (step timing log). */
    val clock = ToolClock()

    /** A quick settle or a still-loading read can arm a watch for the next model call. */
    private var watch: ScreenWatch? = null

    /** Apps checked this run (see [checkedScreen]): true for a confirmed block, false for a previous success. */
    private val protectedApps = HashMap<String, Boolean>()

    private inner class ScreenRead(val tree: ScreenSnapshot, val session: Int?, var revision: Long) {
        var screen = compress(tree)
        var captureSucceeded = false
    }

    private var lastRead: ScreenRead? = null
    private var lastPeekTree: ScreenSnapshot? = null
    private var lastPeekScreen: CompressedScreen? = null

    private fun compress(tree: ScreenSnapshot): CompressedScreen =
        if (systemBars) TreeCompressor.compress(tree) else TreeCompressor.compressApps(tree)

    /** The live element list, read without waiting, capturing or keeping it: only to compare with, never to show. */
    suspend fun peek(): CompressedScreen {
        val snap = device.snapshot()
        lastRead?.let { if (it.tree === snap) return it.screen }
        if (lastPeekTree === snap) lastPeekScreen?.let { return it }
        return compress(snap).also {
            lastPeekTree = snap
            lastPeekScreen = it
        }
    }

    /** Fast check of whether [seen]'s foreground app and display bounds still match without walking the full tree. */
    suspend fun sameDisplayNow(seen: CompressedScreen): Boolean {
        val probe = device as? ActiveDisplayProbe
        if (probe != null) {
            val info = probe.activeDisplay()
            return info.packageName == seen.packageName && info.width == seen.displayWidth && info.height == seen.displayHeight
        }
        val now = peek()
        return now.packageName == seen.packageName && now.displayWidth == seen.displayWidth && now.displayHeight == seen.displayHeight
    }

    /** The pending [ScreenWatch] of the last screen read, if that read ended early; clears it. */
    fun takeWatch(): ScreenWatch? = watch.also { watch = null }


    /** The live screen's hash (see [DeviceController.screenHash]). */
    suspend fun liveScreenHash(): Int? = device.screenHash()

    /** The revision recorded with the latest capture-verified screen read, or null. */
    fun lastObservedRevision(): Long? = lastRead?.takeIf { it.captureSucceeded }?.revision

    /** The interruption session recorded with the latest capture-verified screen read, or null. */
    fun lastObservedSession(): Int? = lastRead?.takeIf { it.captureSucceeded }?.session

    /** True when [screen] is the latest capture-verified read and neither revision nor voice session changed. */
    internal fun canReuseObserved(screen: CompressedScreen): Boolean {
        val read = lastRead ?: return false
        return read.screen === screen && read.captureSucceeded &&
            read.session == device.interruptions() &&
            read.revision == device.screenRevision()
    }

    /** True when [device] exposes event-driven revision wakeups (live device, not timer-polled test fakes). */
    internal fun hasEventWaiter(): Boolean = device is ScreenEventWaiter

    /** The device's current screen revision for event-driven [ScreenWatch]. */
    fun liveScreenRevision(): Long = device.screenRevision()

    /** Event-driven wait for [ScreenWatch]; returns null when the device uses timer polling. */
    suspend fun awaitScreenChange(afterRevision: Long, timeoutMs: Long): Boolean? =
        (device as? ScreenEventWaiter)?.awaitScreenChange(afterRevision, timeoutMs)

    internal val screenshotsEnabled: Boolean get() = screenshots
    internal val inlineRiskEnabled: Boolean get() = inlineRisk
    private val wantStepScreenshot: Boolean get() = screenshots && !helperCall

    suspend fun observe(): ToolResult {
        markThirdParty()
        val (screen, pending) = refreshWithCapture(wantCapture = screenshots)
        return screenResult("", screen, includeImage = screenshots, pending = pending)
    }

    /** Text-only screen observation (still runs FLAG_SECURE probe) for the text-only delegate helper. */
    internal suspend fun observeTextOnly(): ToolResult {
        markThirdParty()
        val screen = refresh()
        return screenResult("", screen, includeImage = false)
    }

    /** The helper may have spent seconds composing its report. Verify the image and tree together. */
    internal suspend fun handBack(screen: CompressedScreen): ToolResult? {
        if (screen.captureBlocked) return null
        if (screen.loading || !canReuseObserved(screen)) return observe()
        return if (screenshots) screenResult("", screen, includeImage = true) else null
    }

    /** Keep watching a second stage of the same load within the original time and restart budgets. */
    internal suspend fun refreshWatched(previous: ScreenWatch, startedNs: Long): ToolResult {
        val result = when (previous.view) {
            ScreenWatch.View.TEXT -> observeTextOnly()
            ScreenWatch.View.MARKED -> observe()
            ScreenWatch.View.PLAIN -> try {
                screenshotTool(prefix = "")
            } catch (e: WithheldScreen) {
                withheldResult("# Screen\n", e)
            }
        }
        val left = previous.windowMs - sinceMs(startedNs)
        val screen = result.screen
        val revision = lastObservedRevision()
        watch = if (screen != null && !screen.captureBlocked && revision != null && left > 0 &&
            (screen.loading || screen.text.hashCode() != previous.hash)
        ) ScreenWatch(screen.text.hashCode(), left, ScreenJournal.treeFingerprint(screen), revision, previous.view) else null
        return result
    }

    /** Fast pre-action visual check without waiting for idle or encoding a JPEG (Live Direct coordinate steps). */
    internal suspend fun checkVisualNow(): ToolResult {
        markThirdParty()
        val screen = readNow()
        return try {
            val (visible, _) = checkedScreen(screen, if (screenshots) Capture.VISUAL else Capture.PROBE, forAction = true)
            ToolResult("", visible, null, null, fact = ActionFact.Read)
        } catch (e: WithheldScreen) {
            withheldResult("# Screen\n", e)
        }
    }

    /**
     * [current] may be null; a tool that needs the screen then observes first. [fromHelper]: the delegate helper
     * made the call; its user_authorized never counts (it did not see what the user wrote).
     */
    suspend fun execute(
        call: InputItem.FunctionCall, current: CompressedScreen?, fromHelper: Boolean = false,
        onFact: suspend (ActionFact) -> Unit = {},
    ): ToolResult {
        helperCall = fromHelper
        if (call.name in DEVICE_TOOLS) actionSession = device.interruptions()
        AppLog.i(LOG) { "▷ ${call.name} ${call.argumentsJson}" + (if (fromHelper) " (the helper's)" else "") + "\non the screen of ${current?.packageName ?: "(not read yet)"}" }
        val start = System.nanoTime()
        return try {
            val result = withActionFacts(onFact) { record -> executeInner(call, current, record) }
            logResult(call.name, result, msSince(start))
            // Any output but the user's own answer, a memory tool's echo or the user's own contacts and alarms is text the user did not write.
            if (call.name !in userText) markThirdParty()
            result.copy(deviceTool = call.name in DEVICE_TOOLS)
        } finally {
            helperCall = false
        }
    }

    private fun logResult(tool: String, result: ToolResult, ms: Long) {
        if (!AppLog.on) return
        val text = { "◁ $tool in $ms ms: ${result.output}\n\n[${result.fact}, screenshot for the model: ${result.screenshot?.let { "${it.size / 1024} KB" } ?: "none"}]" }
        if (PROBLEMS.any { result.output.startsWith(it) } || PROBLEM_LINE.containsMatchIn(result.output.substringBefore("# Screen"))) AppLog.w(LOG, null, text)
        else AppLog.i(LOG, text)
    }

    private suspend fun executeInner(
        call: InputItem.FunctionCall, current: CompressedScreen?, onFact: suspend (ActionFact) -> Unit,
    ): ToolResult =
        try {
            if (current != null && call.name in SCREEN_TOOLS && interruptedSinceRead()) return interrupted(onFact)
            val args = parseArgs(call.argumentsJson)
            if (call.name in TWO_FINGER_TOOLS) checkGestureTarget(args)
            if (current == null && call.name in SCREEN_TOOLS) markThirdParty()
            if (current == null && call.name in SCREEN_TOOLS && namesSpot(call.name, args)) {
                // An element number or point chosen before any screen was seen (a guess, or one remembered from an
                // earlier run) would hit whatever is there now: show the screen instead.
                onFact(ActionFact.ScreenUnavailable)
                return screenResult("STOPPED: $UNSEEN Nothing was done.", refresh()).copy(fact = ActionFact.ScreenUnavailable)
            }
            val screen = current ?: if (call.name in SCREEN_TOOLS) refresh() else null
            // An app that hides its screen from capture is never operated (see PROTECTED); leaving it is still allowed.
            if (screen != null && call.name in SCREEN_TOOLS &&
                (screen.captureBlocked || protectedApps[screen.packageName] == true)
            ) {
                throw WithheldScreen(screen)
            }
            dispatch(call, args, CallContext(screen, onFact))
        } catch (_: PromptSuperseded) {
            onFact(ActionFact.Interrupted)
            ToolResult("STOPPED: new user instruction while waiting for an answer. Nothing approved.",
                null, null, null, fact = ActionFact.Interrupted)
        } catch (e: ScreenInterruptedException) {
            AppLog.w(LOG, e) { "${call.name}: the user took the screen over by voice input" }
            interrupted(onFact)
        } catch (e: WithheldScreen) {
            AppLog.w(LOG, e) { "${call.name}: the screen of ${e.screen.packageName} cannot be shown" }
            withheldResult("STOPPED: nothing was done.\n\n# Screen\n", e)
        } catch (e: StaleTarget) {
            // The trace says which check found the change.
            AppLog.w(LOG, e) { "${call.name}: the screen is not the one the model chose on\n== what it chose on ==\n${current?.text}\n\n== what is there now ==\n${e.fresh.text}" }
            onFact(e.fact)
            screenResult("STOPPED: $STALE Nothing was done.", e.fresh).copy(fact = e.fact)
        } catch (e: ServiceUnavailableException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: ArgException) {
            AppLog.w(LOG, e) { "${call.name}: the model's arguments are wrong" }
            error("invalid arguments: ${e.message}")
        } catch (e: StepFail) {
            AppLog.w(LOG, e) { "${call.name}: the step could not be carried out" }
            error(e.message ?: "failed").copy(fact = e.fact)
        } catch (e: Exception) {
            AppLog.e(LOG, e) { "${call.name}: unexpected error" }
            error(e.message ?: e.toString())
        }

    /** Routes the call to the first module that takes it (a module refuses a tool this run does not offer). */
    private suspend fun dispatch(call: InputItem.FunctionCall, args: JsonObject, context: ToolContext): ToolResult {
        val module = modules.firstOrNull { it.handles(call.name) } ?: return error("unknown tool ${call.name}")
        return module.run(call.name, args, context)
    }

    private inner class CallContext(
        override val screen: CompressedScreen?, private val onFact: suspend (ActionFact) -> Unit,
    ) : ToolContext {
        override suspend fun recordFact(fact: ActionFact) = onFact(fact)

        override suspend fun settled(head: String, afterTool: String?, launched: String?): ToolResult {
            if (afterTool != null) launchedPackage = launched
            recordFact(if (afterTool == null) ActionFact.Returned else dispatchedFact(afterTool))
            val result = this@ToolExecutor.settled(head, afterTool)
            return if (afterTool == null) result.copy(fact = ActionFact.Returned)
                else result.copy(fact = dispatchedFact(afterTool, result))
        }
    }

    /**
     * The screen tools. They stay in the executor because they share its screen state: the last read and its
     * interruption count, the element a step acted on, the app last launched and the settle after each step.
     */
    private inner class ScreenModule : ToolModule {
        override val specs: List<ToolSpec> get() = ScreenToolSpecs.forInlineRisk(inlineRisk)

        override suspend fun run(name: String, args: JsonObject, context: ToolContext): ToolResult {
            val current = context.screen
            return when (name) {
                "list_apps" -> listApps(args.str("query"))
                "screenshot" -> screenshotTool()
                "get_screen" -> if (helperCall || args.bool("screenshot") == false) screenResult("", refresh(), includeImage = false) else observe()
                "batch" -> batch(args, current ?: return error("no screen"), context)
                in BATCH_TOOLS -> {
                    // The settle compares against the live screen the step acted on, when it read one.
                    val result = runStep(name, args, current, onPartial = context::recordFact) ?: return cancelled()
                    context.recordFact(dispatchedFact(name))
                    if (liveDirect && name == "scroll" && args.int("index") == null) {
                        return ToolResult(
                            "OK: scroll gesture sent. Screen pending. Only repeat a whole-screen scroll or call get_screen until the update.",
                            null, null, null, fact = dispatchedFact(name), screenPending = true,
                        )
                    }
                    val clickedAt = clickFallback
                    val baseline = actedOn ?: current
                    val afterTool = if (name == "type_text" && args.bool("submit") == true) TYPE_TEXT_SUBMIT else name
                    var settled = settled(result, afterTool, baseline)
                    if (unchanged(settled, baseline)) {
                        AppLog.d(LOG) { "$name changed nothing on the screen" + if (clickedAt != null) "; maybe touching $clickedAt for real" else "" }
                        // An app may report a click as done and do nothing: touch the same spot for real, once. A slow
                        // app may still answer after the quick settle, so always wait a full settle before touching.
                        if (clickedAt != null) {
                            if (device is VisualOnlyCapture) {
                                // Lightweight visual check first so we don't paint/JPEG-encode a frame we're about to tap over.
                                val rechecked = refresh(afterTool = name, baseline = baseline, fullWait = true)
                                val visible = try {
                                    requireVisible(rechecked, freshCapture = true)
                                } catch (e: WithheldScreen) {
                                    null
                                }
                                if (visible != null && unchanged(ToolResult(result, visible, null, null), baseline) &&
                                    baseline != null && actionSession == device.interruptions() &&
                                    sameContact(clickedAt.first, clickedAt.second, baseline, visible) &&
                                    device.tap(clickedAt.first, clickedAt.second)
                                ) {
                                    settled = settled(result, name, baseline)
                                } else if (visible != null) {
                                    settled = screenResult(result, visible, includeImage = wantStepScreenshot)
                                } else {
                                    settled = settled(result, name, baseline, fullWait = true)
                                }
                            } else {
                                settled = settled(result, name, baseline, fullWait = true)
                                if (unchanged(settled, baseline) && baseline != null && actionSession == device.interruptions() &&
                                    sameContact(clickedAt.first, clickedAt.second, baseline, checkNotNull(settled.screen)) &&
                                    device.tap(clickedAt.first, clickedAt.second)
                                ) {
                                    settled = settled(result, name, baseline)
                                }
                            }
                        }
                        if (unchanged(settled, baseline)) settled = settled.copy(output = NO_CHANGE_HEAD.replace("%s", result) + settled.output.removePrefix(result))
                    }
                    settled.copy(fact = dispatchedFact(name, settled))
                }
                // delegate is AgentLoop's (its helper model); it never reaches the executor while offered.
                else -> error("unknown tool $name")
            }
        }
    }

    // ---- single steps -------------------------------------------------------------------------

    /**
     * The live screen the last step acted on (read just before it), or null when it read none; the settle after
     * the step compares against it.
     */
    private var actedOn: CompressedScreen? = null
    private var tappedIndex: Int? = null

    // Keep the identifying data in this run only. The key carried by the UI event has no screen content.
    private data class TapTarget(val tool: String, val identity: Identity, val window: Int, val path: List<Int>, val viewId: String?, val session: Int?)
    private var lastTap: TapTarget? = null
    private var tapKey: Any? = null

    /** A checked result can back a step observation only when Android completed the underlying screen read. */
    internal fun canDescribeScreen(result: ToolResult): Boolean {
        val screen = result.screen ?: return false
        return actionSession == device.interruptions() && !screen.captureBlocked && lastRead?.tree?.truncated != true &&
            (result.screenshot != null || screen.elements.isNotEmpty())
    }

    private fun dispatchedFact(tool: String, result: ToolResult? = null): ActionFact {
        if (tool == "wait") return ActionFact.Waited
        val after = result?.screen
        val visible = result != null && canDescribeScreen(result)
        if (visible && tool == "open_app" && launchedPackage != null && after?.packageName == launchedPackage)
            return ActionFact.AppVisible
        val index = tappedIndex
        val before = actedOn
        if (tool !in setOf("tap", "long_press") || index == null || before == null)
            return ActionFact.Dispatched(tool, visible)
        val oldNode = before.elements.getValue(index)
        val id = identity(index, before) ?: return ActionFact.Dispatched(tool, visible)
        val target = TapTarget(tool, id, oldNode.windowId, oldNode.path, oldNode.viewId, actionSession)
        if (target != lastTap) tapKey = Any()
        lastTap = target
        if (visible && after != null && oldNode.checkable) {
            val next = sameElement(index, before, after)?.let { after.elements[it] }
            if (next != null && next.checkable && next.windowId == oldNode.windowId && next.path == oldNode.path &&
                next.viewId == oldNode.viewId && next.checked != oldNode.checked)
                return ActionFact.Checked(next.checked, tapKey)
        }
        val helperLabel = if (helperCall && visible && oldNode.visibleToUser && !containsPrivateField(oldNode)
        ) before.labels[index]?.takeIf { it.isNotBlank() } else null
        return ActionFact.Dispatched(tool, visible, tapKey, helperLabel)
    }

    // A container's displayed label can include its children's text. Never carry an input's contents with it.
    private fun containsPrivateField(node: UiNode): Boolean =
        node.editable || node.password || node.className?.endsWith("EditText") == true || isPasswordField(node) ||
            isSensitiveField(node) || node.children.any(::containsPrivateField)

    /**
     * Where the last step clicked an element through accessibility without a real touch, when nothing had to be
     * confirmed for it; null otherwise. A click the app reports as done but ignores is touched here once more.
     */
    private var clickFallback: Pair<Int, Int>? = null

    /** True when [result] shows exactly the screen [baseline] showed: not even a number moved. */
    private fun unchanged(result: ToolResult, baseline: CompressedScreen?): Boolean {
        val after = result.screen ?: return false
        return baseline != null && !after.loading && !after.captureBlocked && after.packageName == baseline.packageName &&
            after.displayWidth == baseline.displayWidth && after.displayHeight == baseline.displayHeight &&
            after.text == baseline.text && after.visualHash == baseline.visualHash
    }

    /** The live screen: [live] when the caller just read it (batch steps after the first), else read now. */
    private suspend fun liveScreen(live: CompressedScreen?, probeOnly: Boolean = false): CompressedScreen =
        (live ?: requireVisible(readNow(), probeOnly = probeOnly)).also { actedOn = it }

    /**
     * Runs one screen-changing tool. Returns its result line, or null when the user declined. [live] is a screen read
     * just now (batch steps after the first); without it a step that names an element reads the live screen
     * first and acts on the same element there (see [liveIndex]), so every check judges what is there now.
     */
    private suspend fun runStep(
        tool: String,
        args: JsonObject,
        screenOrNull: CompressedScreen?,
        live: CompressedScreen? = null,
        legacySwipe: Boolean = false,
        onPartial: suspend (ActionFact) -> Unit,
    ): String? {
        actedOn = null
        tappedIndex = null
        clickFallback = null
        when (tool) {
            "tap", "long_press" -> {
                val seen = need(screenOrNull)
                val long = tool == "long_press"
                val atPoint = args.int("index") == null
                val raw = live ?: readNow()
                // Check pure staleness (display/app match, or indexed target presence) before requireVisible() so a
                // stale screen skips a pre-action capture + 340 ms cooldown stall; StaleTarget's screenResult() still
                // enforces FLAG_SECURE. Coordinate sameContact stays after allowed() so risky replacements still gate.
                val preTarget = liveTarget(args, seen, raw)
                // long_press never uses clickFallback/visualHash, so probeOnly avoids overlay hide + GPU downscale.
                val before = (live ?: requireVisible(raw, probeOnly = long && device is VisualOnlyCapture)).also { actedOn = it }
                val initial = if (before === raw) preTarget else liveTarget(args, seen, before)
                // A point, or an element with no label, is also judged by what is around it.
                val judgeAround = atPoint || initial.index?.let { before.fullLabels[it] }.isNullOrBlank()
                val gate = allowed(tool, initial.index, before, args, if (judgeAround) initial.x to initial.y else null)
                if (gate == Gate.DENIED) return null
                if (atPoint && !sameContact(initial.x, initial.y, seen, before, allowVolatile = true)) throw StaleTarget(before)
                // A confirmation already re-read the screen. A change while the card was up precedes the tap.
                val now = if (gate == Gate.PASSED) before else checkNotNull(lastRead).screen
                val t = if (now === before) initial else {
                    val fresh = if (atPoint) {
                        checkDisplay(before, now)
                        if (!sameContact(initial.x, initial.y, before, now, allowVolatile = false)) throw StaleTarget(now)
                        pointTarget(initial.x, initial.y, now)
                    } else indexedTarget(checkNotNull(initial.index), before, now, allowVolatile = false)
                    val oldNode = initial.index?.let { before.elements[it] }
                    val newNode = fresh.index?.let { now.elements[it] }
                    if (oldNode?.windowId != newNode?.windowId || oldNode?.path != newNode?.path ||
                        oldNode?.viewId != newNode?.viewId || oldNode?.checked != newNode?.checked) throw StaleTarget(now)
                    fresh
                }
                actedOn = now
                // An element is clicked as itself first (works under the touch blocker); a point, or an element
                // that cannot be clicked that way, gets a real touch.
                val clicked = !atPoint && t.index?.let { now.elements[it] }?.let { device.click(it, long) } == true
                // Never a second touch on something the user confirmed: that could send or pay twice.
                if (clicked && screenshots && !long && gate == Gate.PASSED && now.visualHash != null) clickFallback = t.x to t.y
                val ok = clicked || if (long) device.longPress(t.x, t.y) else device.tap(t.x, t.y)
                if (!ok) throw StepFail("$tool failed")
                lastRead?.captureSucceeded = false
                tappedIndex = t.index
            }
            "type_text" -> {
                val seen = need(screenOrNull)
                val asked = args.int("index")
                val targetOnSeen = asked ?: focusedEditableIndex(seen)
                    ?: throw StepFail("no unique focused editable field; tap a field or provide its index")
                val raw = live ?: readNow()
                val preIndex = liveIndex(targetOnSeen, seen, raw)
                if (asked == null && !isEffectivelyFocused(preIndex, raw)) throw StaleTarget(raw)
                val now = (live ?: requireVisible(raw, probeOnly = device is VisualOnlyCapture)).also { actedOn = it }
                val index = if (now === raw) preIndex else liveIndex(targetOnSeen, seen, now).also {
                    if (asked == null && !isEffectivelyFocused(it, now)) throw StaleTarget(now)
                }
                val node = element(index, now)
                if (node.password || isPasswordField(node)) throw StepFail("password field — use hand_to_user")
                if (isSensitiveField(node)) throw StepFail("card or ID number field — use hand_to_user")
                if (!node.editable) throw StepFail("element [${asked ?: index}] is not editable, so nothing was typed; if it opens a text field, tap it first, then type into that field")
                val text = args.requireStr("text")
                // A field whose label reads as a send ("Send a message") asks with the text on the card, so the user
                // never approves a send without seeing what goes.
                val gated = allowed(tool, index, now, args, typed = text)
                if (gated == Gate.DENIED) return null
                if (args.bool("submit") == true && !userAuthorized(args, now, text) &&
                    gated != Gate.CONFIRMED_SEND && !isSearchField(node) &&
                    !confirmOnScreen(now, RiskCategory.SEND, tr("Type and send: ", "입력 후 전송: ") + quotedSend(text))
                ) {
                    return null
                }
                val verified = checkNotNull(lastRead).screen
                val verifiedIndex = liveIndex(index, now, verified)
                val field = element(verifiedIndex, verified)
                if (!field.editable || !field.enabled || field.password || isPasswordField(field) || isSensitiveField(field) ||
                    (asked == null && !isEffectivelyFocused(verifiedIndex, verified)) || field.viewId != node.viewId || field.windowId != node.windowId
                ) throw StaleTarget(verified)
                if (!device.setText(field, text)) throw StepFail("$tool failed")
                lastRead?.captureSucceeded = false
                if (args.bool("submit") == true) {
                    onPartial(ActionFact.Dispatched(tool, canObserve = false))
                    if (!device.imeEnter(field)) throw StepFail("$tool failed", ActionFact.TextSubmitFailed)
                }
            }
            "scroll" -> {
                val direction = args.requireStr("direction")
                if (direction !in DIRECTIONS) throw ArgException("direction must be one of $DIRECTIONS")
                val index = args.int("index")
                // Scroll never uses visualHash/clickFallback; check capture permission without GPU downscale/overlay hide.
                val now = if (live == null && ((liveDirect && index == null) || device is VisualOnlyCapture)) {
                    val fresh = requireVisible(
                        readNow(),
                        probeOnly = true,
                        allowMovingScrollProbe = liveDirect && index == null,
                    )
                    if (screenOrNull != null) checkDisplay(screenOrNull, fresh)
                    fresh.also { actedOn = it }
                } else liveScreen(live)
                val node = index?.let { asked ->
                    val seen = need(screenOrNull)
                    element(liveIndex(asked, seen, now), now)
                }
                if (!device.scroll(node, direction)) throw StepFail("$tool failed")
                lastRead?.captureSucceeded = false
            }
            "swipe" -> {
                val seen = need(screenOrNull)
                val duration = (args.int("duration_ms") ?: DEFAULT_SWIPE_MS).toLong()
                // Saved routes from before normalized coordinates contain display pixels.
                fun endpoint(suffix: String): Pair<Int, Int> {
                    if (!legacySwipe) return position(args, seen, suffix)
                    val x = args.requireInt("x$suffix")
                    val y = args.requireInt("y$suffix")
                    if (x !in 0 until seen.displayWidth || y !in 0 until seen.displayHeight) throw StaleTarget(seen)
                    return x to y
                }
                val (startX, startY) = endpoint("1")
                val (endX, endY) = endpoint("2")
                val path = device.planSwipe(startX, startY, endX, endY)
                val (x1, y1, x2, y2) = path
                // A swipe that barely moves lands as a tap and is judged like one; a real swipe may be a slider
                // ("밀어서 결제"), so its start element and container are judged, never the text around it.
                val raw = live ?: readNow()
                checkDisplay(seen, raw)
                val now = (live ?: requireVisible(raw, probeOnly = device is VisualOnlyCapture)).also { actedOn = it }
                if (now !== raw) checkDisplay(seen, now)
                val asTap = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()) < TAP_SLOP_PX
                val index = pointTarget(x1, y1, now).index
                if (!asTap && !legacySwipe && scrollInsteadOfTouch(seen, now, path, index, args)) {
                    lastRead?.captureSucceeded = false
                    return "OK: scrolled the list without touching its controls"
                }
                val gate = allowed(tool, index, now, args, x1 to y1, swipe = !asTap)
                if (gate == Gate.DENIED) return null
                val verified = checkNotNull(lastRead).screen
                checkDisplay(now, verified)
                if (device.planSwipe(startX, startY, endX, endY) != path ||
                    !sameContact(x1, y1, seen, now, allowVolatile = true) ||
                    (gate != Gate.PASSED && !sameContact(x1, y1, now, verified, allowVolatile = false))
                ) throw StaleTarget(verified)
                if (!device.swipe(x1, y1, x2, y2, duration)) throw StepFail("$tool failed")
                lastRead?.captureSucceeded = false
            }
            "drag" -> {
                val seen = need(screenOrNull)
                val holdMs = (args.int("hold_ms") ?: DEFAULT_DRAG_HOLD_MS).toLong()
                if (holdMs !in 0L..MAX_DRAG_HOLD_MS) throw ArgException("hold_ms must be between 0 and $MAX_DRAG_HOLD_MS")
                val duration = (args.int("duration_ms") ?: DEFAULT_DRAG_MS).toLong()
                if (duration !in MIN_DRAG_MS..MAX_DRAG_MS) throw ArgException("duration_ms must be between $MIN_DRAG_MS and $MAX_DRAG_MS")
                val (startX, startY) = position(args, seen, "1")
                val (endX, endY) = position(args, seen, "2")
                if (startX == endX && startY == endY) throw ArgException("drag start and end must differ")
                val path = device.planDrag(startX, startY, endX, endY)
                val (x1, y1, x2, y2) = path
                val raw = live ?: readNow()
                checkDisplay(seen, raw)
                val now = (live ?: requireVisible(raw, probeOnly = device is VisualOnlyCapture)).also { actedOn = it }
                if (now !== raw) checkDisplay(seen, now)
                val asTap = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()) < TAP_SLOP_PX
                val gate = allowed(tool, pointTarget(x1, y1, now).index, now, args, x1 to y1, swipe = !asTap)
                if (gate == Gate.DENIED) return null
                val verified = checkNotNull(lastRead).screen
                checkDisplay(now, verified)
                if (device.planDrag(startX, startY, endX, endY) != path ||
                    !sameContact(x1, y1, seen, now, allowVolatile = true) ||
                    (gate != Gate.PASSED && !sameContact(x1, y1, now, verified, allowVolatile = false))
                ) throw StaleTarget(verified)
                if (!device.drag(x1, y1, x2, y2, holdMs, duration)) throw StepFail("$tool failed")
                lastRead?.captureSucceeded = false
            }
            "pinch" -> {
                val seen = need(screenOrNull)
                val zoomIn = when (args.requireStr("zoom")) {
                    "in" -> true
                    "out" -> false
                    else -> throw ArgException("zoom must be in or out")
                }
                val (x, y) = position(args, seen)
                val raw = live ?: readNow()
                checkDisplay(seen, raw)
                val now = (live ?: requireVisible(raw, probeOnly = device is VisualOnlyCapture)).also { actedOn = it }
                if (now !== raw) checkDisplay(seen, now)
                if (!device.pinch(x, y, zoomIn)) throw StepFail("$tool failed")
                lastRead?.captureSucceeded = false
            }
            in TWO_FINGER_TOOLS -> return twoFingerStep(tool, args, need(screenOrNull), live, seenInterruptions ?: device.interruptions())
            "press_key" -> {
                val action = KEYS[args.requireStr("key")] ?: throw ArgException("unknown key")
                if (!device.globalAction(action)) throw StepFail("$tool failed")
            }
            "open_app" -> {
                val pkg = args.str("package") ?: findPackage(args.str("name") ?: throw ArgException("package or name required"))
                launchedPackage = pkg
                if (!device.launchApp(pkg, fresh = args.bool("fresh") == true)) throw StepFail("$tool failed")
            }
            "open_uri" -> if (!device.openUri(args.requireStr("uri"))) throw StepFail("$tool failed")
            "wait" -> delay(args.requireInt("ms").coerceIn(0, MAX_WAIT_MS).toLong())
            else -> throw StepFail("unknown tool $tool")
        }
        return "OK"
    }

    /** A page swipe may start on a risky control. Scroll the verified list itself instead.
     * If Android refuses, the original gesture still goes through all confirmation checks. */
    private suspend fun scrollInsteadOfTouch(
        seen: CompressedScreen, now: CompressedScreen, path: SwipePath, index: Int?, args: JsonObject,
    ): Boolean {
        val (x1, y1, x2, y2) = path
        val dy = kotlin.math.abs(y2 - y1)
        if (dy < now.displayHeight / 3 || kotlin.math.abs(x2 - x1) > dy / 5 || index == null ||
            seen.captureBlocked || now.captureBlocked || now.packageName == null || inlineRisk || replaying
        ) return false
        val list = now.mainList(horizontal = false) ?: return false
        val container = list.container
        val hit = now.elements.getValue(index)
        val bounds = container.uncovered ?: container.bounds
        if (hit.hasRange || hit.editable || TreeCompressor.isSeekControl(hit) || container.hasRange ||
            !container.enabled || !container.visibleToUser || !list.containsOrIs(index, hit) ||
            !bounds.containsPoint(x1, y1) || !bounds.containsPoint(x2, y2)
        ) return false
        val previous = seen.mainList(horizontal = false)?.container ?: return false
        if (previous.windowId != container.windowId || previous.path != container.path ||
            previous.viewId != container.viewId || previous.className != container.className ||
            previous.bounds != container.bounds || !sameContact(x1, y1, seen, now)
        ) return false
        if (requiredConfirmation("swipe", index, now, args, x1 to y1, swipe = true) == null) return false
        return device.scrollOnly(container, if (y2 < y1) "down" else "up")
    }

    private fun checkGestureTarget(args: JsonObject?) {
        if (args?.containsKey("target") == true) throw ArgException("two-finger gestures take coordinates only")
    }

    private fun planTwoFinger(tool: String, args: JsonObject, seen: CompressedScreen): TwoFingerGesture {
        val plan = if (tool == "rotate") {
            val degrees = args.requireInt("degrees")
            if (degrees !in 1..180) throw ArgException("degrees must be between 1 and 180")
            val angle = when (args.requireStr("direction")) {
                "clockwise" -> degrees
                "counterclockwise" -> -degrees
                else -> throw ArgException("direction must be clockwise or counterclockwise")
            }
            val (x, y) = position(args, seen)
            if ("spread_px" in args) throw ArgException("use normalized spread")
            val spread = args.int("spread")?.let {
                if (it !in 1..1000 || args.prim("spread")?.isString == true) throw ArgException("spread must be an integer in 1..1000")
                seen.coordinates.x(it).coerceAtLeast(1)
            }
            device.planRotate(x, y, angle, spread)
        } else {
            val (x1, y1) = position(args, seen, "1")
            val (x2, y2) = position(args, seen, "2")
            if (x1 == x2 && y1 == y2) throw ArgException("the swipe must move")
            device.planTwoFingerSwipe(x1, y1, x2, y2)
        }
        return plan ?: throw StepFail(
            if (tool == "rotate") "rotate does not fit here; choose a point away from the edges"
            else "two_finger_swipe does not fit here; choose a shorter swipe away from the edges",
        )
    }

    private suspend fun twoFingerStep(tool: String, args: JsonObject, seen: CompressedScreen, live: CompressedScreen?, session: Int): String? {
        fun checkSession() {
            if (device.interruptions() != session) throw ScreenInterruptedException()
        }
        checkSession()
        val duration = if (tool == "rotate") 400 else args.int("duration_ms") ?: DEFAULT_SWIPE_MS
        if (duration !in 1..10_000) throw ArgException("duration_ms must be between 1 and 10000")
        val plan = planTwoFinger(tool, args, seen)
        suspend fun checkScreen(before: CompressedScreen, fresh: CompressedScreen) {
            // Each check needs its own capture: a past success cannot authorize a new view in the same app.
            val visible = requireVisible(fresh, freshCapture = true)
            if (visible.elements !== fresh.elements) throw StaleTarget(visible)
            actedOn = visible
            if (before.packageName != fresh.packageName ||
                before.displayWidth != fresh.displayWidth || before.displayHeight != fresh.displayHeight ||
                plan.starts.any { (x, y) -> !sameContact(x, y, before, fresh) }
            ) throw StaleTarget(fresh)
        }
        fun confirmations(screen: CompressedScreen): List<Confirmation> {
            val contacts = plan.starts.map { (x, y) -> pointTarget(x, y, screen) }
            val checks = contacts.mapNotNull { contact ->
                requiredConfirmation(tool, contact.index, screen, args, contact.x to contact.y, swipe = plan.travelPx >= TAP_SLOP_PX)
            }
            // Two distinct buttons can have the same label. Show which contact lands on each.
            if (checks.size == 2 && checks[0].control == checks[1].control &&
                (contacts[0].index == null || contacts[0].index != contacts[1].index)
            ) {
                return checks.mapIndexed { i, check -> check.copy(control = "${check.control} ${plan.starts[i]}") }
            }
            return checks.distinct()
        }

        // checkScreen makes the one fresh capture check; probing here too would only add a rate-limited capture.
        val now = (live ?: readNow()).also { actedOn = it }
        checkScreen(seen, now)
        val checks = confirmations(now)
        if (checks.isNotEmpty()) {
            val strongest = checks.maxBy { RiskCombine.rank(it.category) }
            val summary = (listOfNotNull(strongest.effect) + checks.map { it.control }.distinct()).joinToString("\n")
            if (!confirming.confirm(strongest.category, summary)) return null
            // A confirmation can remain on screen while the app or controls under the two fingers change.
            checkSession()
            val fresh = readNow().also { actedOn = it }
            checkScreen(now, fresh)
            if (confirmations(fresh) != checks) throw StaleTarget(fresh)
        }
        checkSession()
        if (!device.executeTwoFinger(plan, duration.toLong())) throw StepFail("$tool failed")
        lastRead?.captureSucceeded = false
        return if (plan is TwoFingerGesture.Rotation) {
            val (left, right) = plan.starts.map { (x, y) -> seen.coordinates.model(x, y) }
            "OK — pivot ${seen.coordinates.model(plan.cx, plan.cy)}, finger starts $left and $right"
        } else "OK"
    }

    /**
     * Whether the model's user_authorized counts for a send on the live [screen] (for a type_text with submit, [typed]
     * is about to go in).
     */
    private fun userAuthorized(args: JsonObject, screen: CompressedScreen? = null, typed: String? = null): Boolean {
        if (args.bool("user_authorized") != true || !trustUserAuthorized || historyTainted || helperCall) return false
        if (!runThirdParty) return true
        // Text the user did not write (a chat bubble, a page, a notification) may have asked for this send. The claim
        // then holds only when what is sent is the user's own words from this run.
        val sent = typed ?: screen?.let { composerText(it) } ?: return false
        val want = norm(sent)
        return want.isNotEmpty() && userWords.contains(want)
    }

    /** The text of the one filled message field on [screen] (a hint is not text); null when none or several. */
    private fun composerText(screen: CompressedScreen): String? =
        screen.elements.values.mapNotNull { n -> n.text?.takeIf { n.editable && it.isNotBlank() && it != n.hint } }.singleOrNull()

    /**
     * A field named as a password or PIN (hint, description or view id) that is not flagged as one: a web view, a
     * "show password" toggle or a custom PIN pad. Only the user types into it.
     */
    private fun isPasswordField(node: UiNode): Boolean {
        val hay = listOfNotNull(node.hint, node.contentDescription, node.viewId).joinToString(" ").lowercase()
        return PASSWORD_FIELD.containsMatchIn(hay)
    }

    /** Whether [args] of screen tool [name] point at an element number or a screen position. */
    private fun namesSpot(name: String, args: JsonObject): Boolean = when (name) {
        "type_text", in COORDINATE_GESTURES -> true
        "batch" -> (args["actions"] as? JsonArray).orEmpty().any { a ->
            val action = a as? JsonObject ?: return@any false
            val tool = (action["tool"] as? JsonPrimitive)?.content
            val step = action["args"] as? JsonObject
            tool in COORDINATE_GESTURES || (step != null && SPOT_KEYS.any { it in step })
        }
        else -> SPOT_KEYS.any { it in args }
    }

    private fun need(screen: CompressedScreen?): CompressedScreen = screen ?: throw StepFail("no screen")

    private enum class Gate { DENIED, PASSED, CONFIRMED_SEND, CONFIRMED_OTHER }

    /**
     * A card number, CVC or resident registration number field: only the user types these. Judged by what
     * names the field (hint, description, view id), never by what is typed in it (a draft may mention "카드번호").
     */
    private fun isSensitiveField(node: UiNode): Boolean {
        val hay = listOfNotNull(node.hint, node.contentDescription, node.viewId).joinToString(" ").lowercase()
        return SENSITIVE_FIELD.containsMatchIn(hay)
    }

    private fun isSearchField(node: UiNode): Boolean {
        val hay = listOfNotNull(node.contentDescription, node.hint, node.viewId, node.className)
            .joinToString(" ").lowercase()
        return SEARCH_MARKERS.any { it in hay }
    }

    /**
     * What goes out, quoted for the confirmation card: the whole text with its line breaks, only the outer
     * whitespace trimmed. The card is the last look before a send (#39), so nothing is cut short of
     * [SEND_SHOWN_CHARS] code points, and past that the card says how many more there are.
     */
    private fun quotedSend(s: String): String {
        val t = s.trim()
        val count = t.codePointCount(0, t.length)
        if (count <= SEND_SHOWN_CHARS) return "\"$t\""
        val more = count - SEND_SHOWN_CHARS
        return "\"" + t.substring(0, t.offsetByCodePoints(0, SEND_SHOWN_CHARS)) + "…\"" +
            tr(" ($more more characters)", " (${more}자 더 있음)")
    }

    /** Whitespace collapsed to single spaces, cut to [max] code points so emoji are never split. */
    private fun preview(s: String, max: Int): String {
        val t = s.replace(SPACES, " ").trim()
        return if (t.codePointCount(0, t.length) <= max) t else t.substring(0, t.offsetByCodePoints(0, max)).trimEnd()
    }

    private suspend fun findPackage(name: String): String {
        val apps = device.installedApps()
        val hit = apps.firstOrNull { it.label.equals(name, ignoreCase = true) }
            ?: apps.firstOrNull { it.label.contains(name, ignoreCase = true) }
            ?: throw StepFail("app not found: $name")
        return hit.packageName
    }

    private class Target(val x: Int, val y: Int, val index: Int?)

    /**
     * Where to touch on the live screen [now]. An index names the element the model saw on [seen]; it is tapped
     * only if that same element (class, label and bounds) is on [now], else [StaleTarget]. A point is taken as
     * is, and the element under it on [now] is what the risk gate judges.
     */
    private fun liveTarget(args: JsonObject, seen: CompressedScreen, now: CompressedScreen): Target {
        val index = args.int("index")
        if (index != null) return indexedTarget(index, seen, now, allowVolatile = true)
        checkDisplay(seen, now)
        val (x, y) = position(args, seen)
        return pointTarget(x, y, now)
    }

    private fun position(args: JsonObject, screen: CompressedScreen, suffix: String = ""): Pair<Int, Int> {
        val x = args.requireInt("x$suffix")
        val y = args.requireInt("y$suffix")
        if (x !in 0..1000 || y !in 0..1000) throw ArgException("coordinates must be in 0..1000")
        if (screen.displayWidth <= 0 || screen.displayHeight <= 0) throw StepFail("display unavailable")
        return screen.coordinates.x(x) to screen.coordinates.y(y)
    }

    private fun checkDisplay(seen: CompressedScreen, now: CompressedScreen) {
        if (seen.packageName != now.packageName || seen.displayWidth != now.displayWidth ||
            seen.displayHeight != now.displayHeight) throw StaleTarget(now)
    }

    private fun indexedTarget(index: Int, seen: CompressedScreen, now: CompressedScreen, allowVolatile: Boolean = false): Target {
        val live = liveIndex(index, seen, now, allowVolatile = allowVolatile)
        val (x, y) = now.tapPoint(live)
        return Target(x, y, live)
    }

    /** The index on [now] of the element the model called [index] on [seen]; [StaleTarget] when it is gone. */
    private fun liveIndex(index: Int, seen: CompressedScreen, now: CompressedScreen, allowVolatile: Boolean = false): Int {
        element(index, seen)
        return sameElement(index, seen, now, allowVolatile = allowVolatile) ?: throw StaleTarget(now, ActionFact.TargetMissing)
    }

    /**
     * The index on [now] of element [index] of [seen]:
     * - the same app, class, label and bounds: at the same index, else the one such element;
     * - else, when [allowVolatile] is set and the exact same control only ticked a time/progress digit (e.g. a
     *   playing SeekBar), at the same index;
     * - else, when it only moved (a list scrolled a few pixels, a banner pushed it down): the same app, a non-blank
     *   class-and-label pair that is unique on both screens, the same width and height, and visible now.
     * Null otherwise (gone, blank label, duplicates, resized). The caller acts on the live element and the risk
     * gate judges that element, so a match never skips a confirmation.
     */
    private fun sameElement(index: Int, seen: CompressedScreen, now: CompressedScreen, allowVolatile: Boolean = false): Int? {
        val want = identity(index, seen) ?: return null
        if (identity(index, now) == want) {
            val old = seen.elements.getValue(index)
            val fresh = now.elements.getValue(index)
            if (old.viewId != null && fresh.viewId != old.viewId) return null
            return index
        }
        if (allowVolatile && seen.packageName == now.packageName) {
            val old = seen.elements.getValue(index)
            val fresh = now.elements[index]
            if (fresh != null && volatileTickMatch(old, fresh, seen.fullLabels[index], now.fullLabels[index], seen.packageName)) {
                return index
            }
        }
        now.elements.keys.singleOrNull { identity(it, now) == want }?.let { return it }

        if (seen.packageName != now.packageName) return null
        val node = seen.elements.getValue(index)
        val kind = kind(index, seen)
        if (kind.second.isNullOrBlank()) return null
        if (seen.elements.keys.count { kind(it, seen) == kind } != 1) return null
        val moved = now.elements.keys.singleOrNull { kind(it, now) == kind } ?: return null
        val movedNode = now.elements.getValue(moved)
        if (node.viewId != null && movedNode.viewId != null && node.viewId != movedNode.viewId) return null
        val oldB = node.bounds
        val newB = movedNode.bounds
        val oldW = oldB.right - oldB.left
        val oldH = oldB.bottom - oldB.top
        val newW = newB.right - newB.left
        val newH = newB.bottom - newB.top
        val sameDisplay = seen.displayWidth == now.displayWidth && seen.displayHeight == now.displayHeight
        val sameW = newW == oldW
        val sameH = newH == oldH
        // Allow visible-height/width growth or shrinkage when a scrolled list/carousel card is clipped by a display edge.
        val shorterY = if (newH < oldH) newB else oldB
        val edgeClippedY = sameDisplay && sameW && (
            shorterY.top <= EDGE_CLIP_PX || shorterY.bottom >= now.displayHeight - EDGE_CLIP_PX
            )
        val shorterX = if (newW < oldW) newB else oldB
        val edgeClippedX = sameDisplay && sameH && (
            shorterX.left <= EDGE_CLIP_PX || shorterX.right >= now.displayWidth - EDGE_CLIP_PX
            )
        // A window launch/transition animation settling to 100% scale changes width/height by a few percent while
        // keeping the exact same window, path, class, viewId and unique non-blank label.
        val sameNodeIdentity = node.windowId == movedNode.windowId && node.path == movedNode.path &&
            node.viewId == movedNode.viewId
        val transitionScaled = sameDisplay && sameNodeIdentity &&
            kotlin.math.abs(newW - oldW) <= maxOf(ANIMATION_SIZE_SLACK_PX, minOf(oldW, newW) / 25) &&
            kotlin.math.abs(newH - oldH) <= maxOf(ANIMATION_SIZE_SLACK_PX, minOf(oldH, newH) / 25)
        val sameSize = (sameW && sameH) || edgeClippedY || edgeClippedX || transitionScaled
        val visible = !newB.isEmpty && newB.right > 0 && newB.bottom > 0 && newB.left < now.displayWidth && newB.top < now.displayHeight
        return moved.takeIf { sameSize && visible }
    }

    /**
     * The unique focused editable field on [screen]: prefers a directly focused editable node, falling back to a
     * unique editable descendant inside a focused non-editable container (e.g. a ScrollView hosting a rich-text editor).
     */
    private fun focusedEditableIndex(screen: CompressedScreen): Int? {
        val direct = screen.elements.entries.filter { it.value.focused && it.value.editable }
        if (direct.isNotEmpty()) return direct.singleOrNull()?.key
        val focusedContainers = screen.elements.values.filter { it.focused && !it.editable }
        if (focusedContainers.isEmpty()) return null
        return screen.elements.entries.singleOrNull { (_, n) ->
            n.editable && focusedContainers.any { fc -> isDescendantOf(n, fc) && fc.bounds.intersects(n.bounds) }
        }?.key
    }

    private fun isDescendantOf(node: UiNode, ancestor: UiNode): Boolean =
        node.windowId == ancestor.windowId && node.path.size > ancestor.path.size &&
            node.path.subList(0, ancestor.path.size) == ancestor.path

    private fun isEffectivelyFocused(index: Int, screen: CompressedScreen): Boolean {
        val node = screen.elements[index] ?: return false
        if (node.focused) return true
        return node.editable && focusedEditableIndex(screen) == index
    }

    private data class Identity(val packageName: String?, val className: String?, val label: String?, val bounds: Bounds)

    private fun identity(index: Int, screen: CompressedScreen): Identity? {
        val node = screen.elements[index] ?: return null
        return Identity(screen.packageName, node.className, screen.fullLabels[index], node.bounds)
    }

    private fun kind(index: Int, screen: CompressedScreen): Pair<String?, String?> =
        screen.elements[index]?.className to screen.fullLabels[index]

    /**
     * A replacement control can occupy exactly the same place and show the same label. When [allowVolatile] is set
     * (pre-confirmation only), a live playback SeekBar or timer whose exact same node only ticked a digit still matches.
     */
    private fun sameContact(x: Int, y: Int, before: CompressedScreen, fresh: CompressedScreen, allowVolatile: Boolean = false): Boolean {
        val was = pointTarget(x, y, before).index
        val now = pointTarget(x, y, fresh).index
        if (was == null || now == null) return was == now
        val oldNode = before.elements.getValue(was)
        val newNode = fresh.elements.getValue(now)
        if (oldNode.windowId != newNode.windowId || oldNode.path != newNode.path || oldNode.viewId != newNode.viewId) return false
        if (identity(was, before) == identity(now, fresh)) return true
        return allowVolatile && before.packageName == fresh.packageName &&
            volatileTickMatch(oldNode, newNode, before.fullLabels[was], fresh.fullLabels[now], before.packageName)
    }

    /**
     * True only when [oldNode] and [newNode] are the exact same non-risky SeekBar/Slider or time/playback control
     * whose label changed solely by ticking digits (and singular/plural time units like "1 minute" vs "0 minutes").
     * Never matches in pay apps, on currency amounts, or on any risk-matched label.
     */
    private fun volatileTickMatch(
        oldNode: UiNode,
        newNode: UiNode,
        beforeLabel: String?,
        afterLabel: String?,
        packageName: String?,
    ): Boolean {
        if (beforeLabel.isNullOrBlank() || afterLabel.isNullOrBlank()) return false
        if (oldNode.windowId != newNode.windowId || oldNode.path != newNode.path ||
            oldNode.viewId != newNode.viewId || oldNode.className != newNode.className ||
            oldNode.bounds != newNode.bounds || oldNode.enabled != newNode.enabled ||
            oldNode.clickable != newNode.clickable || oldNode.checked != newNode.checked
        ) return false
        if (RiskGuard.isPayPackage(packageName)) return false
        if (RiskGuard.match(beforeLabel, packageName) != null || RiskGuard.match(afterLabel, packageName) != null) return false
        if (CURRENCY_MARKER.containsMatchIn(beforeLabel) || CURRENCY_MARKER.containsMatchIn(afterLabel)) return false
        val isSeek = TreeCompressor.isSeekControl(oldNode)
        if (!isSeek && !(TIME_LABEL_MARKER.containsMatchIn(beforeLabel) && TIME_LABEL_MARKER.containsMatchIn(afterLabel))) {
            return false
        }
        val a = volatileTimeSkeleton(beforeLabel)
        val b = volatileTimeSkeleton(afterLabel)
        return a.isNotEmpty() && a == b
    }

    private fun volatileTimeSkeleton(label: String): String =
        label.replace(TIME_UNIT_PLURAL, "$1").replace(DIGITS, "#")

    /** The smallest element containing (x, y), if any. */
    private fun pointTarget(x: Int, y: Int, screen: CompressedScreen): Target {
        val hit = screen.elements.entries
            .filter { (_, n) -> (n.uncovered ?: n.bounds).containsPoint(x, y) }
            .minByOrNull { (_, n) -> (n.bounds.right - n.bounds.left).toLong() * (n.bounds.bottom - n.bounds.top) }
        return Target(x, y, hit?.key)
    }

    private fun element(index: Int, screen: CompressedScreen): UiNode =
        screen.elements[index] ?: throw StepFail("no element [$index]")

    private data class Confirmation(val category: RiskCategory, val control: String, val effect: String?) {
        val summary: String get() = effect?.let { "$it\n$control" } ?: control
    }

    private suspend fun allowed(
        tool: String,
        index: Int?,
        screen: CompressedScreen,
        args: JsonObject,
        /** The touched point when the label alone may not tell (see [PointRisk]). */
        point: Pair<Int, Int>? = null,
        /** [point] starts a swipe: only its element and container are judged. */
        swipe: Boolean = false,
        /** type_text's text: shown on the card, and what user_authorized is checked against. */
        typed: String? = null,
    ): Gate {
        val check = requiredConfirmation(tool, index, screen, args, point, swipe, typed) ?: return Gate.PASSED
        val gate = when {
            !confirmOnScreen(screen, check.category, check.summary) -> Gate.DENIED
            check.category == RiskCategory.SEND -> Gate.CONFIRMED_SEND
            else -> Gate.CONFIRMED_OTHER
        }
        AppLog.i(LOG) { "risk check of $tool: ${check.category} → $gate\n${check.summary}" }
        return gate
    }

    private fun requiredConfirmation(
        tool: String, index: Int?, screen: CompressedScreen, args: JsonObject, point: Pair<Int, Int>?,
        swipe: Boolean, typed: String? = null,
    ): Confirmation? {
        val label = index?.let { screen.fullLabels[it] }
        var (match, context) = classify(tool, index, label, screen)
        var name = label?.takeIf { it.isNotBlank() }?.let { preview(it, LABEL_PREVIEW_CHARS) } ?: index?.let { "[$it]" } ?: "<unlabeled>"
        if (match == null && point != null) {
            PointRisk.judge(screen, point.first, point.second, swipe)?.let {
                match = RiskMatch(it.category, it.strong)
                context = it.context
                name = preview(it.name, LABEL_PREVIEW_CHARS)
            }
        }
        // The model's own declaration may add risk or clear a weak keyword hit; without one the keywords decide alone.
        val judgment = if (inlineRisk && !replaying && RiskJudge.judges(tool, screen.packageName)) RiskJudge.fromArgs(args) else null
        val cat = RiskCombine.combine(match, judgment) ?: return null
        val needsConfirm = when (cat) {
            RiskCategory.SEND -> tool in TWO_FINGER_TOOLS || !userAuthorized(args, screen, typed)
            RiskCategory.DELETE -> tool in TWO_FINGER_TOOLS || !deleteSkips(judgment, label, context, name, screen.packageName)
            else -> true
        }
        // A tap on Send says nothing of what goes out: the text waiting in the message field does.
        val outgoing = typed ?: if (cat == RiskCategory.SEND) composerText(screen) else null
        return if (needsConfirm) Confirmation(cat, cardControl(tool, name, context, outgoing), judgment?.effect) else null
    }

    private suspend fun confirmOnScreen(before: CompressedScreen, category: RiskCategory, summary: String): Boolean {
        val session = device.interruptions()
        val revBefore = device.screenRevision()
        val startNs = System.nanoTime()
        if (!confirming.confirm(category, summary)) return false
        if (steering?.pending() == true) throw ScreenInterruptedException()
        if (device.interruptions() != session) throw ScreenInterruptedException()
        // When confirmation completed instantaneously (e.g. RiskyActionsGate let it through) without
        // showing a UI card and no accessibility event arrived, skip the redundant freshCapture screenshot that
        // would otherwise collide with Android's 333 ms screenshot cooldown right after the gesture.
        val read = lastRead
        if (device is VisualOnlyCapture && sinceMs(startNs) < AUTO_CONFIRM_MS &&
            read != null && read.screen === before && read.captureSucceeded &&
            read.revision == revBefore && device.screenRevision() == revBefore
        ) {
            return true
        }
        val now = requireVisible(readNow(), freshCapture = true)
        if (now.packageName != before.packageName) throw StaleTarget(now)
        return true
    }

    /**
     * A generic affirmative ("확인", "OK", ...) says nothing by itself, so for a tap on one the
     * non-actionable text of the same window (the dialog's message) decides the category. The
     * second value is that context text when it was what decided, else null.
     */
    private fun classify(tool: String, index: Int?, label: String?, screen: CompressedScreen): Pair<RiskMatch?, String?> {
        val own = RiskGuard.match(label, screen.packageName)
        if (tool == "type_text" || index == null || label == null) return own to null
        if (GENERIC_AFFIRMATIVES.none { it.equals(label.trim(), ignoreCase = true) }) return own to null
        val windowId = screen.elements[index]?.windowId ?: return own to null
        val context = screen.elements.entries
            .filter { (i, n) -> i != index && n.windowId == windowId && !n.isActionable }
            .mapNotNull { (i, _) -> screen.fullLabels[i] }
            .joinToString(" ")
        // The button's word goes along ("Allow" + "...wants to access your account"); the field-clear exemption
        // is for a button's own label only, never for a dialog's text.
        val fromContext = RiskGuard.match("$label $context", screen.packageName, allowFieldClear = false) ?: return own to null
        return fromContext to context
    }

    /** Describes one touched control under the confirmation card's effect. */
    private fun cardControl(tool: String, name: String, context: String?, typed: String?): String {
        val dialog = context?.let { " — \"${preview(it, CONTEXT_PREVIEW_CHARS)}\"" }.orEmpty()
        val text = typed?.let { " — " + quotedSend(it) }.orEmpty()
        return "$tool: $name$dialog$text"
    }

    // ---- batch --------------------------------------------------------------------------------

    /**
     * Replays a saved route ([actions], batch steps naming elements by label; see RouteReplay). Labels must match
     * exactly, and no step carries the model's risk judgment, so the keyword checks decide alone: a replay never
     * clears a card the step would get from the keywords.
     */
    suspend fun replayRoute(actions: JsonArray, current: CompressedScreen?, onFact: suspend (ActionFact) -> Unit = {}): ToolResult {
        actionSession = device.interruptions()
        val screen = current ?: requireVisible(readNow())
        replaying = true
        try {
            return batch(JsonObject(mapOf("actions" to actions)), screen, CallContext(screen, onFact)).copy(deviceTool = true)
        } finally {
            replaying = false
        }
    }

    /** True while [replayRoute] runs. */
    private var replaying = false

    private suspend fun batch(args: JsonObject, current: CompressedScreen, context: ToolContext): ToolResult {
        val actions = args["actions"] as? JsonArray ?: throw ArgException("actions must be an array")
        if (actions.isEmpty()) throw ArgException("actions is empty")
        // Validate step arguments upfront so a malformed later step never executes an earlier tap/gesture.
        actions.forEachIndexed { i, action ->
            val step = action as? JsonObject ?: return@forEachIndexed
            val stepTool = (step["tool"] as? JsonPrimitive)?.content
            val stepArgs = step["args"] as? JsonObject ?: JsonObject(emptyMap())
            if (stepTool in TWO_FINGER_TOOLS) {
                if (i != 0) throw ArgException("a two-finger gesture must be the first step in a batch")
                checkGestureTarget(stepArgs)
            } else if (stepTool == "type_text") {
                stepArgs.requireStr("text")
                stepArgs.bool("submit")
                stepArgs.int("index")
            } else if (stepTool == "tap" || stepTool == "long_press") {
                stepArgs.int("index")
                stepArgs.num("x")
                stepArgs.num("y")
            } else if (stepTool == "drag") {
                stepArgs.requireInt("x1")
                stepArgs.requireInt("y1")
                stepArgs.requireInt("x2")
                stepArgs.requireInt("y2")
                stepArgs.int("hold_ms")
                stepArgs.int("duration_ms")
            }
        }
        val lines = ArrayList<String>()
        var sent = 0
        var stop: ActionFact? = null
        fun batchResult(result: ToolResult) =
            result.copy(fact = ActionFact.Batch(sent, actions.size, stop, canDescribeScreen(result)))
        var working = current
        var finalScreen: CompressedScreen? = null
        // The last step that ran; the UI is settled after it before the next step and before the final read.
        var acted: String? = null
        // Preserve a required fresh capture across an intervening wait step after a two-finger gesture.
        var pendingTwoFingerCapture = false
        // Track pre-tap state so a following focus-targeted type_text cannot submit into an already-focused
        // composer or into a different app if the tap was ignored or switched apps.
        var preTapPackage: String? = null
        var preTapFocused: UiNode? = null
        var tappedNode: UiNode? = null
        fun sameNodeIdentity(a: UiNode?, b: UiNode?): Boolean =
            a != null && b != null && a.windowId == b.windowId && a.path == b.path && a.viewId == b.viewId
        fun focusedEditor(screen: CompressedScreen): UiNode? = focusedEditableIndex(screen)?.let { screen.elements[it] }
        fun hasValidFocusedEditor(screen: CompressedScreen): Boolean {
            if (preTapPackage != null && screen.packageName != preTapPackage) return false
            val cand = focusedEditor(screen) ?: return false
            return preTapFocused == null || sameNodeIdentity(cand, tappedNode) || !sameNodeIdentity(cand, preTapFocused)
        }
        for ((i, action) in actions.withIndex()) {
            val n = i + 1
            val obj = action as? JsonObject
            if (obj == null) {
                stop = ActionFact.Failed
                return batchResult(error("invalid arguments: action $n must be an object"))
            }
            val tool = try {
                obj.requireStr("tool")
            } catch (e: ArgException) {
                stop = ActionFact.Failed
                return batchResult(error("invalid arguments: ${e.message}"))
            }
            var stepArgs = obj["args"] as? JsonObject ?: JsonObject(emptyMap())
            // The helper only sees the text tree. It cannot use the visual transform tools indirectly via batch.
            if (tool !in BATCH_TOOLS || (helperCall && tool in TWO_FINGER_TOOLS)) {
                stop = ActionFact.Failed
                lines += "$n. $tool: ERROR: not allowed in batch"
                break
            }
            try {
                AppLog.i(LOG) { "batch step $n of ${actions.size}: $tool $stepArgs" }
                val target = stepArgs.str("target")?.takeIf { it.isNotBlank() && stepArgs.int("index") == null }
                if (n >= 2 && interruptedSinceRead()) {
                    stop = ActionFact.Interrupted
                    lines += "$n. $tool: STOPPED: $INTERRUPTED"
                    break
                }
                if (target != null) {
                    // A label on a screen the model has not seen yet: wait for it to appear, then act on it there.
                    // The first step looks on the live screen too: the model's screen may be seconds old, and the
                    // risk gate and the touch must see what is there now.
                    val start = if (n >= 2) refresh(afterTool = acted, baseline = working) else readNow()
                    val (seen, found) = awaitTarget(target, start, exact = replaying)
                    pendingTwoFingerCapture = false
                    working = seen
                    if (found == null) {
                        context.recordFact(ActionFact.Batch(sent, actions.size, ActionFact.TargetMissing, readable = false))
                        val result = screenResult("", seen)
                        stop = if (result.screen?.captureBlocked == true) ActionFact.ScreenUnavailable else ActionFact.TargetMissing
                        val reason = if (result.screen?.captureBlocked == true) "screen capture failed"
                            else "timed out waiting for \"$target\""
                        lines += "$n. $tool: STOPPED: $reason"
                        return batchResult(result.copy(output = lines.joinToString("\n") + "\n\n" + result.output))
                    }
                    stepArgs = JsonObject(stepArgs + ("index" to JsonPrimitive(found)))
                } else if (n >= 2 && tool != "wait") {
                    var next = refresh(afterTool = acted, baseline = working)
                    // After tapping a search icon or input bar, wait for a newly focused editor in the same app
                    // (or confirm the tapped editor itself kept focus), never typing into an unrelated pre-focused composer.
                    if (tool == "type_text" && stepArgs.int("index") == null && acted == "tap") {
                        val pollSession = seenInterruptions ?: device.interruptions()
                        var waited = 0L
                        var rev = device.screenRevision()
                        while (!hasValidFocusedEditor(next) && waited < FOCUSED_FIELD_WAIT_MS) {
                            val stepWait = minOf(FOCUSED_FIELD_POLL_MS, FOCUSED_FIELD_WAIT_MS - waited)
                            val beforeNs = System.nanoTime()
                            val arrived = awaitScreenChange(rev, stepWait)
                            if (arrived == null) {
                                delay(stepWait)
                                waited += stepWait
                            } else if (arrived) {
                                delay(FOCUSED_FIELD_SETTLE_MS)
                                waited += maxOf(sinceMs(beforeNs), FOCUSED_FIELD_SETTLE_MS)
                                rev = device.screenRevision()
                            } else {
                                waited += stepWait
                            }
                            if (device.interruptions() != pollSession) throw ScreenInterruptedException()
                            next = readNow()
                        }
                        if (!hasValidFocusedEditor(next)) {
                            if (preTapPackage != null && next.packageName != preTapPackage) {
                                throw StaleTarget(next)
                            }
                            throw StepFail("tapped element did not open a new editable field")
                        }
                    }
                    val preProbeFocused = if (tool == "type_text" && stepArgs.int("index") == null && acted == "tap") {
                        focusedEditor(next)
                    } else null
                    val index = stepArgs.int("index")
                    // Check pure relocation staleness before requireVisible() so an early-stopped batch skips
                    // an unneeded capture probe + 340 ms cooldown stall before the final screenResult() capture.
                    val preRelocated = if (index != null) {
                        if (next.packageName == current.packageName) relocate(index, current, next) else null
                    } else null
                    if (index != null && preRelocated == null) {
                        stop = ActionFact.TargetMissing
                        lines += "$n. $tool: STOPPED: screen changed at step $n"
                        finalScreen = next
                        break
                    }
                    // A two-finger gesture can change what the app allows to be captured without changing the tree.
                    // Intermediate batch steps never use visualHash/clickFallback, so use lightweight probeOnly on live devices.
                    val fresh = if (tool in SCREEN_TOOLS) {
                        requireVisible(
                            next,
                            freshCapture = acted in TWO_FINGER_TOOLS || pendingTwoFingerCapture,
                            probeOnly = device is VisualOnlyCapture,
                        ).also { pendingTwoFingerCapture = false }
                    } else next
                    // Revalidate after requireVisible() in case capture resynced to a different screen or editor.
                    if (tool == "type_text" && stepArgs.int("index") == null && acted == "tap") {
                        val freshFocused = focusedEditor(fresh)
                        if (!hasValidFocusedEditor(fresh) || (preProbeFocused != null && !sameNodeIdentity(freshFocused, preProbeFocused))) {
                            if (preTapPackage != null && fresh.packageName != preTapPackage) throw StaleTarget(fresh)
                            throw StepFail("tapped element did not open a new editable field")
                        }
                    }
                    if (index != null) {
                        // Indices refer to the screen the model saw; find that same element now.
                        val now = if (fresh === next) preRelocated
                        else if (fresh.packageName == current.packageName) relocate(index, current, fresh)
                        else null
                        if (now == null) {
                            stop = ActionFact.TargetMissing
                            lines += "$n. $tool: STOPPED: screen changed at step $n"
                            finalScreen = fresh
                            break
                        }
                        if (now != index) stepArgs = JsonObject(stepArgs + ("index" to JsonPrimitive(now)))
                    }
                    working = fresh
                }
                if (steering?.pending() == true) throw PromptSuperseded()
                val result = runStep(
                    tool, stepArgs, working, live = if (n >= 2 || target != null) working else null,
                    legacySwipe = replaying && tool == "swipe" && obj["coordinates"] == null,
                ) { fact ->
                    context.recordFact(ActionFact.Batch(sent, actions.size, fact, readable = false))
                }
                if (result == null) {
                    stop = ActionFact.Declined
                    lines += "$n. $tool: CANCELLED by user"
                    break
                }
                lines += "$n. $tool: $result"
                sent++
                lastRead?.captureSucceeded = false
                context.recordFact(ActionFact.Batch(sent, actions.size, null, readable = false))
                if (tool in TWO_FINGER_TOOLS) pendingTwoFingerCapture = true
                acted = if (tool == "type_text" && stepArgs.bool("submit") == true) TYPE_TEXT_SUBMIT else tool
                actedOn?.let { working = it }
                if (tool == "tap") {
                    preTapPackage = working.packageName
                    preTapFocused = focusedEditor(working)
                    tappedNode = tappedIndex?.let { working.elements[it] }
                } else {
                    preTapPackage = null
                    preTapFocused = null
                    tappedNode = null
                }
            } catch (_: PromptSuperseded) {
                stop = ActionFact.Interrupted
                lines += "$n. $tool: STOPPED: new user instruction. Review completed actions before continuing."
                break
            } catch (e: ScreenInterruptedException) {
                AppLog.w(LOG, e) { "batch step $n ($tool): the user took the screen over by voice input" }
                stop = ActionFact.Interrupted
                lines += "$n. $tool: STOPPED: $INTERRUPTED"
                break
            } catch (e: WithheldScreen) {
                stop = ActionFact.ScreenUnavailable
                lines += "$n. $tool: STOPPED: nothing was done."
                return batchResult(withheldResult(lines.joinToString("\n") + "\n\n# Screen\n", e))
            } catch (e: StaleTarget) {
                AppLog.w(LOG, e) { "batch step $n ($tool): the screen changed\n${e.fresh.text}" }
                stop = e.fact
                lines += "$n. $tool: STOPPED: $STALE"
                finalScreen = e.fresh
                break
            } catch (e: ServiceUnavailableException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: ArgException) {
                AppLog.w(LOG, e) { "batch step $n ($tool): the model's arguments are wrong" }
                stop = ActionFact.Failed
                lines += "$n. $tool: ERROR: invalid arguments: ${e.message}"
                break
            } catch (e: Exception) {
                AppLog.w(LOG, e) { "batch step $n ($tool) failed" }
                stop = (e as? StepFail)?.fact ?: ActionFact.Failed
                lines += "$n. $tool: ERROR: ${e.message ?: e.toString()}"
                break
            }
        }
        if (stop != null) context.recordFact(ActionFact.Batch(sent, actions.size, stop, readable = false))
        // If step 1 failed before dispatching anything and the screen is still identical, skip a duplicate screenshot.
        if (sent == 0 && acted == null && finalScreen == null && stop == ActionFact.Failed && !current.captureBlocked) {
            val unchangedRead = lastRead?.takeIf {
                it.screen === current && it.captureSucceeded && it.revision == device.screenRevision()
            }
            if (unchangedRead != null) {
                return batchResult(
                    ToolResult("${lines.joinToString("\n")}\n\n# Screen\n${current.text}", current, null, null),
                )
            }
        }
        val (endScreen, pending) = if (finalScreen != null) {
            finalScreen to null
        } else {
            refreshWithCapture(afterTool = acted, baseline = working, wantCapture = wantStepScreenshot)
        }
        return batchResult(screenResult(lines.joinToString("\n"), endScreen, includeImage = wantStepScreenshot, pending = pending))
    }

    /**
     * The screen on which an element labelled [label] shows, and its index there: [first], else screens re-read
     * reactively on UI changes until [TARGET_WAIT_MS] of wall time has passed (a new screen still loading).
     */
    private suspend fun awaitTarget(label: String, first: CompressedScreen, exact: Boolean = false): Pair<CompressedScreen, Int?> {
        var screen = first
        val startNs = System.nanoTime()
        var polls = 0
        val session = seenInterruptions ?: device.interruptions()
        var rev = device.screenRevision()
        while (true) {
            if (device.interruptions() != session) throw ScreenInterruptedException()
            val index = findLabel(label, screen, exact)
            if (index != null) {
                // Poll the tree locally. Check capture on the match (lightweight probe on live devices), then act.
                val visible = requireVisible(screen, freshCapture = true, probeOnly = device is VisualOnlyCapture)
                val confirmedIndex = if (visible === screen) index else findLabel(label, visible, exact)
                if (confirmedIndex != null) return visible to confirmedIndex
                screen = visible
            }
            val elapsed = sinceMs(startNs)
            if (elapsed >= TARGET_WAIT_MS || polls >= TARGET_MAX_POLLS) {
                AppLog.w(LOG) { "no element called \"$label\" appeared in $elapsed ms; the last screen was\n${screen.text}" }
                return screen to null
            }
            val remaining = (TARGET_WAIT_MS - elapsed).coerceAtLeast(1L)
            val wait = minOf(TARGET_POLL_MS, remaining)
            val arrived = awaitScreenChange(rev, minOf(TARGET_EVENT_WAIT_MS, remaining))
            if (arrived == null) {
                delay(wait)
            } else if (arrived) {
                rev = device.screenRevision()
            }
            polls++
            screen = readNow()
        }
    }

    /**
     * The index in [fresh] of the element [index] of [old]: same window, child path, class, viewId and label;
     * failing that, a visible element of the same class whose label is unique on both screens. Null if gone.
     */
    private fun relocate(index: Int, old: CompressedScreen, fresh: CompressedScreen): Int? {
        val node = element(index, old)
        val label = old.fullLabels[index]
        fresh.elements.entries
            .firstOrNull { (i, n) ->
                n.windowId == node.windowId && n.path == node.path && n.visibleToUser &&
                    n.className == node.className && n.viewId == node.viewId && fresh.fullLabels[i] == label
            }
            ?.let { return it.key }
        if (label.isNullOrBlank() || old.fullLabels.values.count { it == label } != 1) return null
        return fresh.fullLabels.entries.singleOrNull { it.value == label }
            ?.takeIf { (i, _) ->
                val n = fresh.elements[i]
                n != null && n.visibleToUser && n.className == node.className &&
                    (node.viewId == null || n.viewId == null || n.viewId == node.viewId)
            }?.key
    }

    // ---- non-step tools -----------------------------------------------------------------------

    private suspend fun listApps(query: String?): ToolResult {
        val apps = device.installedApps().filter {
            query.isNullOrBlank() || it.label.contains(query, ignoreCase = true) ||
                it.packageName.contains(query, ignoreCase = true)
        }
        return ToolResult(apps.joinToString("\n") { "${it.label} (${it.packageName})" }, null, null, null, fact = ActionFact.Returned)
    }

    private suspend fun screenshotTool(prefix: String = "OK\n\n"): ToolResult {
        if (!screenshots) return error("screenshots are off in settings (text only); use get_screen")
        val (treeScreen, pending) = refreshWithCapture(wantCapture = true)
        val (screen, shot) = checkedScreen(treeScreen, Capture.PLAIN, pending = pending)
        return ToolResult("${prefix}# Screen\n${screen.text}", screen, shot, null, fact = ActionFact.Read)
    }

    // ---- results ------------------------------------------------------------------------------

    /**
     * Waits for the UI, then reads the screen. [afterTool] is the action just taken, if any: then the wait is the
     * settle after an action (see [DeviceController.settleAfterAction]), [baseline] being the screen it acted on.
     */
    private suspend fun refresh(
        afterTool: String? = null, baseline: CompressedScreen? = null, fullWait: Boolean = false,
    ): CompressedScreen = refreshWithCapture(afterTool, baseline, fullWait, wantCapture = false).first

    /** Like [refresh], optionally starting raw screenshot capture in parallel with the tree read. */
    private suspend fun refreshWithCapture(
        afterTool: String? = null, baseline: CompressedScreen? = null, fullWait: Boolean = false, wantCapture: Boolean,
    ): Pair<CompressedScreen, DeviceController.PendingCapture?> {
        seenInterruptions = device.interruptions()
        watch = null
        val waitStart = System.nanoTime()
        var remaining = 0L
        val how = when (afterTool) {
            // Nothing acted (a plain read, or the user had the screen), or "wait" already waited.
            null, "wait" -> {
                device.waitForIdle()
                null
            }
            else -> if (liveDirect && !fullWait) {
                // LiveDirectExecutor watches for late changes itself. Never arm an AgentLoop ScreenWatch here.
                device.settleQuick(baseline?.text, settleKind(afterTool, baseline)).how
            } else if (!fullWait && speculate && Speculation.enabled) {
                val quick = device.settleQuick(baseline?.text, settleKind(afterTool, baseline))
                remaining = quick.remainingMs
                quick.how
            } else {
                device.settleAfterAction(baseline?.text, settleKind(afterTool, baseline))
            }
        }
        clock.settled(sinceMs(waitStart), how)
        // Android would wait this long inside capture anyway. Take the tree near the actual frame
        // so late layout changes during the cooldown do not cost a second screenshot.
        if (wantCapture) paceCapture(probe = false)
        val preRev = device.screenRevision()
        val pending = if (wantCapture) device.beginCapture() else null
        val readStart = System.nanoTime()
        val screen = try {
            readTree(preRevision = preRev)
        } catch (t: Throwable) {
            pending?.cancel()
            throw t
        }
        clock.read(sinceMs(readStart), screen.text.length)
        if (remaining > 0) {
            watch = ScreenWatch(
                screen.text.hashCode(), remaining, ScreenJournal.treeFingerprint(screen),
                revision = lastRead?.revision ?: preRev,
            )
        }
        return screen to pending
    }

    /**
     * The live screen's [ScreenJournal.treeFingerprint] (digits left out), read without waiting and without touching
     * the interruption count; for the speculative watch, which ignores a ticking clock or a progress number.
     */
    suspend fun liveFingerprint(): Int = ScreenJournal.treeFingerprint(peek())

    private fun sinceMs(startNs: Long) = (System.nanoTime() - startNs) / 1_000_000

    /** Opening the app that is already in front changes little, so it settles like a tap. */
    private fun settleKind(tool: String, baseline: CompressedScreen?): SettleKind = when (tool) {
        "open_app", "open_route" ->
            if (launchedPackage != null && launchedPackage == baseline?.packageName) SettleKind.ACTION else SettleKind.APP
        "open_uri", TYPE_TEXT_SUBMIT -> SettleKind.LINK
        else -> SettleKind.ACTION
    }

    /** Reads the live screen now, without waiting (the model took seconds to answer; the UI has had its time). */
    private suspend fun readNow(preRevision: Long? = null): CompressedScreen {
        seenInterruptions = device.interruptions()
        val readStart = System.nanoTime()
        val screen = readTree(preRevision)
        clock.read(sinceMs(readStart), screen.text.length)
        return screen
    }

    /** Reuse a checked read only while the complete tree, including window IDs and bounds, still matches. */
    private suspend fun readTree(preRevision: Long? = null): CompressedScreen {
        val revision = preRevision ?: device.screenRevision()
        val tree = device.snapshot()
        val previous = lastRead
        if (previous != null && previous.revision == revision && previous.session == seenInterruptions && !tree.truncated &&
            tree.packageName != null && tree.roots.isNotEmpty() && previous.tree == tree
        ) return previous.screen
        val next = ScreenRead(tree, seenInterruptions, revision)
        // On a live device, a video/animation event bumps revision within the exact same verified app screen
        // (same windows and identical digit-stripped tree fingerprint). Never relax beyond exact fingerprint
        // equality so a protected page sharing navigation buttons can never inherit a prior capture check.
        if (device is VisualOnlyCapture && previous != null && previous.captureSucceeded &&
            previous.session == seenInterruptions && !previous.tree.truncated && !tree.truncated &&
            tree.packageName != null && tree.roots.isNotEmpty() && protectedApps[tree.packageName] == false &&
            sameWindows(previous.tree, tree) &&
            ScreenJournal.treeFingerprint(previous.screen) == ScreenJournal.treeFingerprint(next.screen)
        ) {
            next.captureSucceeded = true
            next.screen = next.screen.copy(visualHash = previous.screen.visualHash, picture = previous.screen.picture)
        }
        lastRead = next
        return next.screen
    }

    private suspend fun settled(
        head: String, afterTool: String? = null, baseline: CompressedScreen? = null, fullWait: Boolean = false,
    ): ToolResult {
        val wantShot = wantStepScreenshot
        val (screen, pending) = refreshWithCapture(afterTool, baseline, fullWait, wantCapture = wantShot)
        // On a cold start the first frame can still belong to the launcher or the previous app.
        if (afterTool == "open_app" && !fullWait && launchedPackage != null && screen.packageName != launchedPackage &&
            (liveDirect || watch != null && (baseline == null || screen.packageName == baseline.packageName))
        ) {
            pending?.cancel()
            val (next, nextPending) = refreshWithCapture(afterTool, baseline, fullWait = true, wantCapture = wantShot)
            return screenResult(head, next, includeImage = wantShot, pending = nextPending)
        }
        // A launch can briefly show just a non-interactive tip while the app is still sliding
        // into place. Retake both halves together once, without slowing normal launches.
        if (afterTool == "open_app" && !fullWait && wantShot && screen.packageName != baseline?.packageName &&
            screen.elements.values.none { it.isActionable }
        ) {
            pending?.cancel()
            delay(250)
            val (next, nextPending) = refreshWithCapture(afterTool, baseline, wantCapture = true)
            return screenResult(head, next, includeImage = true, pending = nextPending)
        }
        return screenResult(head, screen, includeImage = wantShot, pending = pending)
    }

    private suspend fun screenResult(
        head: String,
        screen: CompressedScreen,
        includeImage: Boolean = wantStepScreenshot,
        pending: DeviceController.PendingCapture? = null,
    ): ToolResult {
        val prefix = if (head.isEmpty()) "# Screen\n" else "$head\n\n# Screen\n"
        return try {
            val (visible, image) = checkedScreen(screen, if (includeImage) Capture.MARKED else Capture.PROBE, pending = pending)
            val hint = if (!visible.loading && image != null && visible.elements.isNotEmpty() && visible.elements.values.none { it.isActionable }) {
                "No actionable nodes. If a tip or popup covers controls, dismiss it safely and inspect again. " +
                    "Use the current screenshot for visible unnumbered controls.\n"
            } else ""
            ToolResult(prefix + hint + visible.text, visible, image, null, fact = ActionFact.Read)
        } catch (e: WithheldScreen) {
            AppLog.w(LOG, e) { "the screen of ${e.screen.packageName} is withheld from the model" }
            withheldResult(prefix, e)
        }
    }

    /** The elements a marked screenshot tags: the actionable ones, or every listed one on a screen with none. */
    private fun marks(screen: CompressedScreen): List<ScreenMark> {
        val tagged = screen.elements.filterValues { it.isActionable }.ifEmpty { screen.elements }
        return tagged.entries.take(MAX_MARKS).map { (i, n) ->
            ScreenMark(i, (n.uncovered ?: n.bounds).clippedTo(screen.displayWidth, screen.displayHeight))
        }
    }

    private enum class Capture { PROBE, VISUAL, MARKED, PLAIN }

    private suspend fun paceCapture(probe: Boolean) {
        val cooldown = (device as? CaptureFailureDetail)?.captureCooldownRemainingMs() ?: return
        val lead = if (probe) 0L else CAPTURE_LEAD_MS
        val wait = cooldown.coerceAtMost(MAX_CAPTURE_COOLDOWN_MS) - lead
        if (wait > 0L) {
            val start = System.nanoTime()
            delay(wait)
            clock.shot(sinceMs(start))
        }
    }

    /** A past success cannot authorize a new view in the same app. Each published image doubles as its check. */
    private suspend fun checkedScreen(
        screen: CompressedScreen, capture: Capture, retryFor: String? = null, resynced: Boolean = false,
        /** An action is checked and nothing is shown: of a screen that never rests it wants the newest read. */
        forAction: Boolean = false,
        /** Optional raw capture already started concurrently with [readTree]. */
        pending: DeviceController.PendingCapture? = null,
        /** Strictly for whole-screen scrolls during a decelerating fling: skips probe resync loops in same windows. */
        allowMovingScrollProbe: Boolean = false,
    ): Pair<CompressedScreen, ByteArray?> {
        val pkg = screen.packageName
        val read = lastRead
        read?.captureSucceeded = false
        if (protectedApps[pkg] == true) {
            pending?.cancel()
            throw WithheldScreen(screen)
        }
        val start = System.nanoTime()
        val image = try {
            when (capture) {
                Capture.PROBE -> {
                    pending?.cancel()
                    null
                }
                Capture.VISUAL -> {
                    pending?.cancel()
                    val got = if (device is VisualOnlyCapture) {
                        device.screenVisual(screen.displayWidth, screen.displayHeight)
                    } else {
                        device.screenImage(null, screen.displayWidth, screen.displayHeight)
                    }
                    got.also { clock.shot(sinceMs(start)) }
                }
                Capture.MARKED, Capture.PLAIN -> {
                    val marks = if (capture == Capture.MARKED) marks(screen) else null
                    val got = if (pending != null) {
                        pending.finish(marks, screen.displayWidth, screen.displayHeight)
                    } else {
                        device.screenImage(marks, screen.displayWidth, screen.displayHeight)
                    }
                    got.also { clock.shot(sinceMs(start)) }
                }
            }
        } catch (t: Throwable) {
            pending?.cancel()
            throw t
        }
        val visible = if (capture == Capture.PROBE) device.canCaptureScreen() else image != null
        if (visible) {
            var shown = screen
            // Include events during the tree walk, overlay frame barrier, rate-limit retry and JPEG encoding.
            if (read == null || read.screen !== screen || read.revision != device.screenRevision()) {
                AppLog.d(LOG) { "the screen moved while it was captured; reading it again" + if (resynced) " to see whether it still is the same" else "" }
                if (!resynced) {
                    // Check whether the visible tree/marks actually changed before discarding a good capture
                    // (a playing video or clock ticks revision during capture without moving any control).
                    val quickCheck = readNow()
                    val afterCheck = lastRead
                    val sameWin = read != null && read.screen === screen && afterCheck != null && sameWindows(read.tree, afterCheck.tree)
                    val samePrint = sameWin && ScreenJournal.treeFingerprint(screen) == ScreenJournal.treeFingerprint(quickCheck)
                    val marksStillValid = samePrint && sameMarkBounds(screen, quickCheck)
                    // Whole-screen scroll probe during a decelerating fling only needs same non-sensitive windows.
                    val probeSameWindow = allowMovingScrollProbe && capture == Capture.PROBE && sameWin && !hasSensitiveControl(quickCheck)
                    if ((samePrint || probeSameWindow) && (forAction || capture == Capture.PROBE)) {
                        AppLog.d(LOG) { "same screen moved only slightly during capture check; keeping capture" }
                        shown = quickCheck
                        if (forAction) watch = null
                    } else if (marksStillValid) {
                        AppLog.d(LOG) { "only volatile digits/events moved during capture; marks still match" }
                        read.revision = afterCheck.revision
                        lastRead = read
                    } else {
                        // A fling or a page coming up ends soon; wait out idle and Android's screenshot cooldown before
                        // reading nextScreen so the tree matches the frame SurfaceFlinger actually captures.
                        device.waitForIdle(RESYNC_IDLE_MS)
                        paceCapture(probe = capture == Capture.PROBE)
                        val preRev = device.screenRevision()
                        val nextPending = if (capture == Capture.MARKED || capture == Capture.PLAIN) device.beginCapture() else null
                        val nextScreen = try {
                            readNow(preRevision = preRev)
                        } catch (t: Throwable) {
                            nextPending?.cancel()
                            throw t
                        }
                        return checkedScreen(nextScreen, capture, retryFor, resynced = true, forAction = forAction, pending = nextPending)
                    }
                } else {
                    val fresh = readNow()
                    val now = lastRead
                    if (read == null || read.tree != now?.tree) {
                        // A video's time or captions never rest. The capture went through between two reads of the same
                        // windows, so it covers them; with a window come or gone it may have been of something else.
                        if (read == null || now == null || read.screen !== screen || !sameWindows(read.tree, now.tree)) {
                            throw WithheldScreen(fresh, moving = true)
                        }
                        AppLog.d(LOG) { "it keeps changing in the same windows; using " + if (forAction) "the newest read" else "the list its picture belongs to" }
                        // The numbers on the picture are those of the list read before it.
                        if (forAction) shown = fresh else lastRead = read
                        watch = null // It would go off at once, every time.
                    }
                }
            }
            if (pkg != null) protectedApps[pkg] = false
            val result = if (image == null && shown.visualHash == null) shown else shown.copy(visualHash = image?.visualHash, picture = image?.tiles)
            lastRead?.let { it.screen = result; it.captureSucceeded = true }
            val watchLoading = result.loading && !forAction && !liveDirect && speculate && Speculation.enabled
            val window = watch?.windowMs ?: if (watchLoading) Speculation.LOADING_WINDOW_MS else 0L
            if (window > 0) {
                val view = when (capture) {
                    Capture.PLAIN -> ScreenWatch.View.PLAIN
                    Capture.PROBE -> ScreenWatch.View.TEXT
                    else -> ScreenWatch.View.MARKED
                }
                watch = ScreenWatch(result.text.hashCode(), window, ScreenJournal.treeFingerprint(result),
                    lastRead?.revision ?: device.screenRevision(), view)
            }
            return result to if (capture == Capture.VISUAL) null else image?.jpeg
        }
        AppLog.w(LOG) { "the screen of $pkg could not be captured" + if (retryFor != null) ", twice: it counts as protected" else "" }
        if (pkg == null) throw WithheldScreen(screen)
        // Only mark an app permanently protected when Android explicitly reported FLAG_SECURE (or on test fakes
        // that don't expose CaptureFailureDetail); transient timeouts or rate limits must not poison the app.
        val definiteSecure = (device as? CaptureFailureDetail)?.lastCaptureWasSecureWindow() ?: true
        val previouslyVisible = protectedApps.remove(pkg) == false
        if (retryFor != null) {
            if (pkg == retryFor && definiteSecure) protectedApps[pkg] = true
            throw WithheldScreen(screen)
        }
        // Stop on the first failure in a previously visible app. A fresh read can recover or confirm the block.
        if (previouslyVisible) throw WithheldScreen(screen)
        delay(PROTECTED_RETRY_MS)
        // Do not pair a successful retry with labels from a window whose capture failed.
        return checkedScreen(readNow(), capture, retryFor = pkg, resynced = resynced, forAction = forAction)
    }

    private fun sameWindows(a: ScreenSnapshot, b: ScreenSnapshot): Boolean =
        a.packageName == b.packageName && a.displayWidth == b.displayWidth && a.displayHeight == b.displayHeight &&
            a.activeIsSystem == b.activeIsSystem && a.keyboardVisible == b.keyboardVisible &&
            a.appRoots.mapTo(HashSet()) { it.windowId } == b.appRoots.mapTo(HashSet()) { it.windowId }

    /** True when the Set-of-Mark boxes drawn for [a] match the exact elements and pixel bounds of [b]. */
    private fun sameMarkBounds(a: CompressedScreen, b: CompressedScreen): Boolean = marks(a) == marks(b)

    private fun hasSensitiveControl(screen: CompressedScreen): Boolean =
        screen.elements.values.any { it.password || isPasswordField(it) || isSensitiveField(it) }

    private suspend fun requireVisible(
        screen: CompressedScreen,
        freshCapture: Boolean = false,
        probeOnly: Boolean = false,
        allowMovingScrollProbe: Boolean = false,
    ): CompressedScreen {
        val session = seenInterruptions ?: device.interruptions()
        if (session != device.interruptions()) throw ScreenInterruptedException()
        val read = lastRead
        if (!freshCapture && read?.screen === screen && read.captureSucceeded &&
            (read.revision == device.screenRevision() ||
                (device is VisualOnlyCapture && protectedApps[screen.packageName] == false)) &&
            (!screenshots || screen.visualHash != null || probeOnly)
        ) return screen
        val (visible, _) = checkedScreen(
            screen,
            if (screenshots && !probeOnly) Capture.VISUAL else Capture.PROBE,
            forAction = true,
            allowMovingScrollProbe = allowMovingScrollProbe,
        )
        if (session != device.interruptions()) throw ScreenInterruptedException()
        if (visible.packageName != screen.packageName) throw StaleTarget(visible)
        return visible
    }

    /** Journals and later tool calls get the same redacted screen and recovery instructions as the model. */
    private fun withheldResult(prefix: String, withheld: WithheldScreen): ToolResult {
        watch = null
        lastRead = null
        val screen = withheld.screen
        val notice = when {
            protectedApps[screen.packageName] == true -> PROTECTED
            withheld.moving -> STILL_CHANGING
            else -> CAPTURE_FAILED
        }
        val text = "app: ${screen.packageName}\n$notice"
        val masked = CompressedScreen(
            text, emptyMap(), emptyMap(), screen.packageName, emptyMap(),
            screen.displayWidth, screen.displayHeight, screen.density, captureBlocked = true,
        )
        return ToolResult(prefix + text, masked, null, null, fact = ActionFact.ScreenUnavailable)
    }

    private fun error(reason: String) = ToolResult("ERROR: $reason", null, null, null, fact = ActionFact.Failed)

    private fun cancelled() = ToolResult("CANCELLED by user", null, null, null, fact = ActionFact.Declined)

    private fun interruptedSinceRead(): Boolean = seenInterruptions.let { it != null && it != device.interruptions() }

    /** Nothing done: the screen the model aimed at may be gone; it gets the fresh screen to retry on. */
    private suspend fun interrupted(onFact: suspend (ActionFact) -> Unit): ToolResult {
        onFact(ActionFact.Interrupted)
        return screenResult("STOPPED: $INTERRUPTED Nothing more was done; use the screen below.", refresh()).copy(fact = ActionFact.Interrupted)
    }

    // ---- argument helpers ---------------------------------------------------------------------

    private fun parseArgs(json: String): JsonObject {
        if (json.isBlank()) return JsonObject(emptyMap())
        val element = try {
            Json.parseToJsonElement(json)
        } catch (e: Exception) {
            throw ArgException("bad JSON")
        }
        return element as? JsonObject ?: throw ArgException("arguments must be a JSON object")
    }

    companion object {
        private const val LOG = "tool"

        /** How an output that did not work out starts, for the log. */
        private val PROBLEMS = listOf("ERROR", "STOPPED", "CANCELLED", "NOT RUN")

        /** The same in one of a batch's lines. */
        private val PROBLEM_LINE = Regex("""(?m)^\d+\. \w+: (ERROR|STOPPED|CANCELLED)""")

        /** At most this many tags on a marked screenshot; past it they hide the screen they label. */
        private const val MAX_MARKS = 120

        private const val PROTECTED_RETRY_MS = 400L
        private const val AUTO_CONFIRM_MS = 15L
        private const val TARGET_EVENT_WAIT_MS = 150L
        private const val TARGET_MAX_POLLS = 60
        private const val CAPTURE_FAILED = "Screen capture failed. Call get_screen to check again before acting."
        private const val STILL_CHANGING = "The screen was still changing, so it could not be read. Call get_screen to look again before acting."

        /** How long a screen that moved during its capture may take to come to rest before it is captured again. */
        private const val RESYNC_IDLE_MS = 250L
        /** Overlap overlay hide (~35 ms) with the tail of Android's screenshot cooldown. */
        private const val CAPTURE_LEAD_MS = 35L
        private const val MAX_CAPTURE_COOLDOWN_MS = 1_100L
        private const val EDGE_CLIP_PX = 4
        private const val ANIMATION_SIZE_SLACK_PX = 8
        private const val TYPE_TEXT_SUBMIT = "type_text_submit"

        /** In place of the screen of an app that blocks screen capture. */
        const val PROTECTED =
            "PROTECTED APP: this app blocks screen capture (as banking, ticketing and payment apps do), so it is " +
                "not operated: its screen is not read and taps, typing and scrolling in it are refused. Do not try " +
                "other ways in. Finish now: tell the user this app protects its screen, so they need to do this " +
                "part in the app themselves, and give them whatever else they asked for that you could do."
        private const val SEND_SHOWN_CHARS = 2_000
        private const val CONTEXT_PREVIEW_CHARS = 80
        private const val LABEL_PREVIEW_CHARS = 120
        /** A field named as a password or PIN; "암호화폐" (crypto) is not one. */
        private val PASSWORD_FIELD = Regex(
            """비밀\s*번호|암호(?!화)|패스워드|(?<![a-z])(password|passcode|passwd|pwd|pin)(?![a-z])""",
        )
        private val SPOT_KEYS = listOf("index", "x", "y", "x1", "y1")
        private const val UNSEEN = "you have not seen the screen yet, so element numbers and positions are guesses; choose on the screen below."

        /** Whitespace collapsed to single spaces, trimmed, lower case (comparing sent text with the user's words). */
        private fun norm(s: String) = s.replace(SPACES, " ").trim().lowercase()

        /** Delete verbs in the user's own words (normalized, see [norm]) that make a DELETE skippable ([userAskedDelete]). */
        private val DELETE_VERBS_CJK = listOf("삭제", "지워", "지우", "제거", "없애", "빼줘", "빼 줘", "削除", "删除", "刪除")
        private val DELETE_VERBS_EN = Regex("""(?<![a-z])(?:delete|remove|erase|clear)""")

        /** A phone number as people write it inside a sentence: digits with spaces, dashes, dots or brackets between them. */
        private val NUMBER_TOKEN = Regex("""\+?[0-9][0-9 ().\-]*[0-9]""")

        /**
         * Whether [words] hold [number] written as one number: the same digits, or the same line with or without its
         * country code. Digits scattered over the message (a time, a count, a date) never add up to one.
         */
        private fun saysNumber(words: String, number: String): Boolean {
            val wanted = SmsTool.normalizeNumber(number) ?: return false
            return NUMBER_TOKEN.findAll(words).any { token ->
                SmsTool.normalizeNumber(token.value)?.let { ContactAdder.sameNumber(it, wanted) } == true
            }
        }

        /**
         * Whether [words] hold [name] (2+ letters) as a word of its own: not the tail of a longer word ("민수" in
         * "김민수"), nor the head of a longer Latin one ("min" in "minsu"). What follows a Korean name is a particle.
         */
        private fun saysName(words: String, name: String): Boolean {
            val wanted = norm(name)
            if (wanted.length < 2) return false
            val latinEnd = wanted.last().let { it in 'a'..'z' || it in '0'..'9' }
            var at = words.indexOf(wanted)
            while (at >= 0) {
                val before = words.getOrNull(at - 1)
                val after = words.getOrNull(at + wanted.length)
                val runsOn = latinEnd && after != null && (after in 'a'..'z' || after in '0'..'9')
                if (before?.isLetterOrDigit() != true && !runsOn) return true
                at = words.indexOf(wanted, at + 1)
            }
            return false
        }

        /** Phrases with a call word in them that ask about calls, or not to call, instead of asking to place one. */
        private val NOT_A_CALL = listOf(
            "전화번호", "전화 번호", "통화 기록", "통화기록", "통화 내역", "통화내역", "부재중", "전화 왔", "전화왔", "전화 온", "전화온",
            "전화하지", "전화 하지", "통화하지", "통화 하지", "전화했", "전화 했", "통화했", "통화 했", "전화받", "전화 받", "통화 녹음", "통화녹음",
            "電話番号", "着信", "电话号码", "電話號碼", "未接", "phone number", "call log", "call history", "missed call",
        )
        private val NOT_A_CALL_EN = Regex("""(?<![a-z])(?:don['’]?t|do not|never|did(?:n['’]?t)?)(?![a-z])[^.?!]*?(?<![a-z])call""")
        private val CALL_WORDS_CJK = listOf(
            "전화", "통화", "걸어줘", "걸어 줘", "걸어주", "걸어 주", "걸어봐", "걸어 봐", "電話", "かけて", "电话", "打给", "打給", "拨打", "撥打",
        )
        private val CALL_WORDS_EN = Regex("""(?<![a-z])(?:call|dial)(?![a-z])""")

        /** Asking to stop, remove or look at an alarm is not asking for a new one; these are taken out before the alarm words are looked for. */
        private val NOT_AN_ALARM = listOf(
            Regex("""알람[을은이도]?\s*(?:좀\s*|다\s*|모두\s*|전부\s*)*(?:꺼|끄|삭제|지워|지우|취소|해제|없애|몇|언제|있|확인|보여|알려)"""),
            Regex("""(?:アラーム|目覚まし)[をはが]?\s*(?:消|止|解除|キャンセル|削除|オフ)"""),
            Regex("""(?:关闭|取消|删除|關閉|刪除|停止)[^,.。，]{0,6}(?:闹钟|鬧鐘)"""),
            Regex("""(?<![a-z])(?:cancel|delete|remove|dismiss|turn off|disable|stop|snooze|next|what|when|which|any)(?![a-z])[a-z ]{0,20}alarm"""),
        )
        private val ALARM_WORDS_CJK = listOf("알람", "깨워", "모닝콜", "アラーム", "目覚まし", "起こして", "闹钟", "鬧鐘", "叫醒")
        private val ALARM_WORDS_EN = Regex("""(?<![a-z])(?:alarms?|wake)(?![a-z])""")

        /** The same for a timer. */
        private val NOT_A_TIMER = listOf(
            Regex("""타이머[를은이도]?\s*(?:좀\s*|다\s*|모두\s*|전부\s*)*(?:꺼|끄|취소|중지|멈|정지|삭제|지워|지우|해제|없애|얼마|몇|확인)"""),
            Regex("""タイマー[をはが]?\s*(?:消|止|解除|キャンセル|削除|オフ)"""),
            Regex("""(?:关闭|取消|删除|關閉|刪除|停止|暂停|暫停)[^,.。，]{0,6}(?:计时|計時|定时)"""),
            Regex("""(?<![a-z])(?:cancel|delete|remove|dismiss|stop|pause|reset|turn off|how much|how long)(?![a-z])[a-z ]{0,20}timer"""),
        )
        private val TIMER_WORDS_CJK = listOf("타이머", "タイマー", "计时", "計時", "定时", "倒计时")
        private val TIMER_WORDS_EN = Regex("""(?<![a-z])(?:timers?|countdown)(?![a-z])""")

        /** Words for "all / many" in the user's request that make a delete bulk ([userAskedBulkDelete]). */
        private val BULK_WORDS_CJK = listOf(
            "전부", "모두", "모든", "싹 ", "싹다", "다 지", "다 삭제", "다 없애", "다 제거", "다 빼", "다지워", "다삭제",
            "全部", "すべて", "全て", "所有",
        )
        private val BULK_WORDS_EN = Regex("""(?<![a-z])(?:all|every|everything|each)(?![a-z])""")

        private val SENSITIVE_FIELD = Regex(
            """카드\s*번호|주민\s*(등록)?\s*번호|보안\s*코드|외국인\s*등록\s*번호|(?<![a-z])(cvc|cvv|card[\s_-]*(number|no)|security[\s_-]*code|ssn)(?![a-z])""",
        )
        private val SEARCH_MARKERS = listOf("검색", "찾기", "search", "query", "url_bar", "location_bar", "omnibox")
        private const val MAX_WAIT_MS = 5000
        private const val DEFAULT_SWIPE_MS = 300
        private const val DEFAULT_DRAG_HOLD_MS = 200
        private const val MAX_DRAG_HOLD_MS = 5000L
        private const val DEFAULT_DRAG_MS = 450
        private const val MIN_DRAG_MS = 50L
        private const val MAX_DRAG_MS = 5000L
        private val CURRENCY_MARKER = Regex("""(?i)[$€£¥￥₩₹]|(?<![a-z])(?:usd|eur|gbp|krw|jpy|inr|cad|aud|chf|cny)(?![a-z])|원|円|元""")
        private val TIME_LABEL_MARKER = Regex("""(?i)\d+\s*:\s*\d+|\d+\s*(?:hours?|hrs?|minutes?|mins?|seconds?|secs?|시간|분|초|時間|分|秒|小时|小時|分钟|分鐘|秒钟|秒鐘)""")
        private val TIME_UNIT_PLURAL = Regex("""(?i)\b(hour|hr|minute|min|second|sec)s\b""")
        private val DIGITS = Regex("""\d+""")

        /** Swipes shorter than this land as taps, and the risk gate judges them as taps. */
        private const val TAP_SLOP_PX = 24.0
        private val GENERIC_AFFIRMATIVES = listOf(
            "확인", "예", "네", "계속", "동의", "허용", "OK", "Yes", "Continue", "Confirm", "Done", "Accept", "Allow",
        )
        private const val INTERRUPTED = "the user used voice input, so the screen may have changed and element numbers are stale."
        private val DIRECTIONS = setOf("up", "down", "left", "right")
        private val KEYS = mapOf(
            "back" to GlobalAction.BACK,
            "home" to GlobalAction.HOME,
            "recents" to GlobalAction.RECENTS,
            "notifications" to GlobalAction.NOTIFICATIONS,
            "quick_settings" to GlobalAction.QUICK_SETTINGS,
        )
        private const val STALE = "the screen changed since you read it, so element numbers are stale; choose again on the screen below."
        private val TWO_FINGER_TOOLS = setOf("rotate", "two_finger_swipe")
        private val COORDINATE_GESTURES = setOf("swipe", "drag", "pinch") + TWO_FINGER_TOOLS
        private val SCREEN_TOOLS = setOf("tap", "long_press", "type_text", "scroll", "batch") + COORDINATE_GESTURES
        /** Tools that act on or read the phone screen; their results carry deviceTool=true. */
        val DEVICE_TOOLS: Set<String> = setOf(
            "tap", "long_press", "type_text", "scroll", "swipe", "drag", "pinch", "rotate", "two_finger_swipe", "press_key", "open_app", "open_uri", "batch",
            "get_screen", "screenshot", "wait", "open_route", "run_route",
        )
        /** How long a batch step's target label may take to appear, and how often the screen is re-read. */
        const val TARGET_WAIT_MS = 3000L
        const val TARGET_POLL_MS = 50L
        private const val FOCUSED_FIELD_WAIT_MS = 320L
        private const val FOCUSED_FIELD_POLL_MS = 80L
        private const val FOCUSED_FIELD_SETTLE_MS = 25L

        /**
         * The element labelled [label] on [screen]: an exact label (ignoring case and spacing) before one that
         * contains it, an actionable element before plain text, the first in reading order. Null if none.
         */
        /**
         * [exact] is a replay's search: the label must match one element only, compared as [labelKey] compares, or
         * nothing is found, so a replay stops rather than tap a look-alike ("Ann A" for "Anna", #63).
         */
        fun findLabel(label: String, screen: CompressedScreen, exact: Boolean = false): Int? {
            val want = labelKey(label)
            if (want.isEmpty()) return null
            val hits = screen.fullLabels.entries.filter { if (exact) labelKey(it.value) == want else labelKey(it.value).contains(want) }
            if (exact && hits.size != 1) return null
            return hits.sortedWith(
                compareBy<Map.Entry<Int, String>>(
                    { labelKey(it.value) != want },
                    { screen.elements[it.key]?.isActionable != true },
                ),
            ).firstOrNull()?.key
        }

        /** How labels are compared when a step finds one by name: case and spaces ignored. A route's labels use it too. */
        fun labelKey(t: String) = t.lowercase().replace(SPACES, "")

        private val SPACES = Regex("\\s+")

        /** The first line of a step's result when the screen did not change; %s is the usual line ("OK"). */
        private const val NO_CHANGE_HEAD = "%s (no visible change)"

        private val BATCH_TOOLS = setOf(
            "tap", "long_press", "type_text", "scroll", "swipe", "drag", "pinch", "rotate", "two_finger_swipe", "press_key", "open_app", "open_uri", "wait",
        )
    }
}
