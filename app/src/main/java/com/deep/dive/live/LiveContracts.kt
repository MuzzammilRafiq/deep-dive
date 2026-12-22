package com.deep.dive.live

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject

/**
 * How Gemini Live executes phone tasks when the user asks it to act on the device:
 * - [DIRECT]: Gemini Live calls phone/screen tools itself and talks directly to the user.
 * - [DELEGATE]: Gemini Live stays the fast voice interface and hands multi-step phone tasks to
 *   the configured backend ([com.deep.dive.app.AgentRunner] on ChatGPT subscription or Gemini).
 */
enum class LiveTaskMode { DIRECT, DELEGATE }

enum class LiveStatus { IDLE, CONNECTING, LISTENING, SPEAKING, ERROR }

data class LiveTranscriptLine(
    val id: String,
    val role: Role,
    val text: String,
    val timestampMs: Long,
) {
    enum class Role { USER, ASSISTANT, TOOL, SYSTEM }
}

/** A task waiting for the one before it; [number] is what it is called by for the rest of the call. */
data class QueuedTask(val number: Int, val task: String)

data class LiveUiState(
    val status: LiveStatus = LiveStatus.IDLE,
    val taskMode: LiveTaskMode = LiveTaskMode.DELEGATE,
    val backendLabel: String = "",
    val liveModel: String = DEFAULT_LIVE_MODEL,
    val liveVoice: String = DEFAULT_LIVE_VOICE,
    val muted: Boolean = false,
    val activity: String? = null,
    /** Gemini is in the middle of a request in Direct mode, also between two steps, when [activity] is null. */
    val acting: Boolean = false,
    val pendingApproval: String? = null,
    /** What kind of answer [pendingApproval] wants. */
    val approvalKind: DelegateApproval.Kind = DelegateApproval.Kind.CONFIRM,
    /** The answers a question offers; empty when any will do. */
    val approvalOptions: List<String> = emptyList(),
    /** Delegate mode: the tasks that start one after the other once the running one is done. */
    val queue: List<QueuedTask> = emptyList(),
    val transcript: List<LiveTranscriptLine> = emptyList(),
    val error: String? = null,
    val elapsedSeconds: Int = 0,
    /** Wall-clock ms when the current call first connected (0 while disconnected); drives leaf clock without 1 Hz state ticks. */
    val connectedAtMs: Long = 0L,
    val connected: Boolean = false,
) {
    val active: Boolean
        get() = status == LiveStatus.CONNECTING || status == LiveStatus.LISTENING || status == LiveStatus.SPEAKING

    /** Something runs on the phone that [LiveSessionController.stopTask] can stop. */
    val working: Boolean get() = active && (acting || activity != null || queue.isNotEmpty())
}

interface LiveSessionController {
    val state: StateFlow<LiveUiState>

    /** Loudness of the mic, 0..1. Apart from [state], as it moves many times a second and [state] redraws whole screens. */
    val micLevel: StateFlow<Float>
    fun start(conversationId: Long? = null)
    fun stop()
    fun setMuted(muted: Boolean)
    fun toggleMute()
    fun interrupt()
    fun sendText(text: String)
    fun answerApproval(approved: Boolean)

    /** The user's own words, or one of [LiveUiState.approvalOptions], for a question. */
    fun answerQuestion(text: String)

    /** Stops what Gemini or the agent is doing on the phone, and what waits behind it; the call goes on. */
    fun stopTask()

    /** Takes one waiting task out of [LiveUiState.queue]. */
    fun removeQueued(number: Int)
    fun setTaskMode(mode: LiveTaskMode)
}

object NoOpLiveSessionController : LiveSessionController {
    override val state: StateFlow<LiveUiState> = MutableStateFlow(LiveUiState())
    override val micLevel: StateFlow<Float> = MutableStateFlow(0f)
    override fun start(conversationId: Long?) = Unit
    override fun stop() = Unit
    override fun setMuted(muted: Boolean) = Unit
    override fun toggleMute() = Unit
    override fun interrupt() = Unit
    override fun sendText(text: String) = Unit
    override fun answerApproval(approved: Boolean) = Unit
    override fun answerQuestion(text: String) = Unit
    override fun stopTask() = Unit
    override fun removeQueued(number: Int) = Unit
    override fun setTaskMode(mode: LiveTaskMode) = Unit
}

data class LiveToolDeclaration(
    val name: String,
    val description: String,
    val parametersSchema: JsonObject,
    val nonBlocking: Boolean = false,
    /** The model waits for the result. Has to be said: current Live models go on without it by default. */
    val blocking: Boolean = false,
)

data class LiveSetupConfig(
    val model: String,
    val voiceName: String,
    val systemInstruction: String,
    val tools: List<LiveToolDeclaration> = emptyList(),
    val thinkingLevel: String? = null,
    val resumptionHandle: String? = null,
    /** Optional server-side end-of-speech silence duration (ms) for faster VAD; null uses Gemini's default. */
    val endOfSpeechSilenceMs: Int? = null,
    /** Sliding-window context compression trigger and target token budgets (64-bit strings per wire schema). */
    val compressTriggerTokens: String = "60000",
    val compressTargetTokens: String = "30000",
)

data class LiveToolCall(
    val id: String,
    val name: String,
    val args: JsonObject,
)

enum class LiveToolScheduling { SILENT, WHEN_IDLE, INTERRUPT }

data class LiveToolResponse(
    val id: String,
    val name: String,
    val response: JsonObject,
    val willContinue: Boolean? = null,
    val scheduling: LiveToolScheduling? = null,
)

sealed interface LiveServerEvent {
    data object SetupComplete : LiveServerEvent
    data class AudioDelta(val pcm24kMono: ByteArray) : LiveServerEvent {
        override fun equals(other: Any?): Boolean = other is AudioDelta && pcm24kMono.contentEquals(other.pcm24kMono)
        override fun hashCode(): Int = pcm24kMono.contentHashCode()
    }
    data class InputTranscript(val text: String) : LiveServerEvent

    /** Gemini hears the user begin ([speaking]) or finish; not every model says so. The transcript comes at the end. */
    data class UserVoice(val speaking: Boolean) : LiveServerEvent
    data class OutputTranscript(val text: String) : LiveServerEvent
    data class ThoughtDelta(val text: String) : LiveServerEvent
    data object TurnComplete : LiveServerEvent
    data object Interrupted : LiveServerEvent
    data class ToolCalls(val calls: List<LiveToolCall>) : LiveServerEvent
    data class ToolCallCancellation(val ids: List<String>) : LiveServerEvent
    data class GoAway(val timeLeft: String?) : LiveServerEvent
    data class SessionResumptionUpdate(val newHandle: String?, val resumable: Boolean) : LiveServerEvent
    /** What Gemini counted for its last answer; [promptTokens] is everything it read for it, older turns included. */
    data class Usage(val promptTokens: Int, val responseTokens: Int, val totalTokens: Int) : LiveServerEvent
    data class Closed(val code: Int, val reason: String, val explanation: String) : LiveServerEvent
}

interface LiveTransport {
    val events: Flow<LiveServerEvent>
    val isOpen: Boolean
    suspend fun connect(apiKey: String, config: LiveSetupConfig)
    fun sendAudioPcm16(pcm16kMono: ByteArray)
    fun sendAudioPcm16(pcm16kMono: ByteArray, length: Int) =
        sendAudioPcm16(if (length == pcm16kMono.size) pcm16kMono else pcm16kMono.copyOf(length))

    /** The mic pauses: Gemini takes what it has heard as finished. */
    fun sendAudioStreamEnd()

    /** These are false when the connection did not take it; true is no proof that it arrived. */
    fun sendImageJpeg(jpeg: ByteArray): Boolean
    fun sendClientText(text: String, turnComplete: Boolean = true): Boolean
    fun sendToolResponse(response: LiveToolResponse): Boolean
    fun close()
}

interface LiveAudioIO {
    fun start(onMicPcm16k: (pcm: ByteArray, level: Float) -> Unit)

    /** Starts audio capture with an error callback fired if the microphone dies permanently mid-call. */
    fun start(onMicPcm16k: (pcm: ByteArray, level: Float) -> Unit, onAudioError: (String) -> Unit) = start(onMicPcm16k)
    fun playPcm24k(pcm24kMono: ByteArray)
    fun flushPlayback()
    fun setMuted(muted: Boolean)
    val isSpeaking: Boolean
    val speakerLevel: Float
    val remainingPlaybackMs: Long
    fun stop()
}

interface LiveForegroundHost {
    fun start(onHangUp: () -> Unit)
    fun updateStatus(text: String)
    /** Toggles Wi-Fi low-latency lock; default no-op for test doubles. */
    fun setLowLatency(active: Boolean) = Unit
    fun stop()
}

const val DEFAULT_LIVE_MODEL = "gemini-3.8-live"
const val DEFAULT_LIVE_VOICE = "Kore"

val LIVE_MODEL_PRESETS = listOf(
    "gemini-3.8-live",
    "gemini-4-live",
    "gemini-3.8-live-extended-thinking",
    "gemini-2.5-flash-native-audio-latest",
)

val LIVE_VOICE_PRESETS = listOf(
    "Kore",
    "Puck",
    "Charon",
    "Fenrir",
    "Aoede",
    "Zephyr",
)
