package com.phoneuse.app

import android.content.Context
import com.phoneuse.chat.ChatRepository
import com.phoneuse.chat.Retention
import com.phoneuse.service.SettleSpeed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import com.phoneuse.chat.SqliteChatRepository
import com.phoneuse.chat.SqliteConversationSearch
import com.phoneuse.connectors.ConnectorStore
import com.phoneuse.connectors.Connectors
import com.phoneuse.files.AttachmentStore
import com.phoneuse.live.AndroidMediaSound
import com.phoneuse.live.AndroidLiveForegroundHost
import com.phoneuse.live.GeminiLiveClient
import com.phoneuse.live.GeminiLiveController
import com.phoneuse.live.LiveAudioEngine
import com.phoneuse.live.LiveSessionController
import com.phoneuse.live.NoOpLiveSessionController
import com.phoneuse.live.MediaMute
import com.phoneuse.log.AppLog
import com.phoneuse.log.HttpLog
import com.phoneuse.log.Log
import com.phoneuse.memory.SqliteMemoryStore
import com.phoneuse.usage.UsageStore
import com.phoneuse.ui.chat.ConversationDrafts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Process-wide singletons, initialised once from PhoneUseApp.onCreate. */
object AppGraph {
    lateinit var settings: SettingsStore
        private set
    lateinit var http: OkHttpClient
        private set
    lateinit var chats: ChatRepository
        private set
    lateinit var runner: AgentRunner
        private set
    var live: LiveSessionController = NoOpLiveSessionController
        private set
    lateinit var usage: UsageStore
        private set

    /** MCP servers and the Google connector; settings sealed in SettingsStore's encrypted secrets. */
    lateinit var connectors: Connectors
        private set

    /** User memories and app tips, in chat.db. */
    lateinit var memories: SqliteMemoryStore
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * The chosen theme, read off the main thread at process start; null until the first read finishes.
     * The activity holds its first frame until it is known, and the overlay draws with it from the start.
     */
    lateinit var themeMode: StateFlow<ThemeMode?>
        private set

    /** The chosen text size, read like [themeMode]: null until known, so the first frame never jumps size. */
    lateinit var fontSize: StateFlow<FontSize?>
        private set

    /** True while MainActivity is started; the runner only posts its result notification when false. */
    val uiVisible = MutableStateFlow(false)

    /** True while the full-screen LiveVoiceScreen is visible in foreground; hides the floating bubble there. */
    val liveScreenVisible = MutableStateFlow(false)

    fun init(context: Context) {
        val app = context.applicationContext
        settings = SettingsStore(app)
        scope.launch { logSettings() }
        // Runs at every start and does nothing once they are gone; a failure just tries again next start.
        scope.launch { runCatching { settings.dropRetiredSecrets() } }
        scope.launch { runCatching { settings.dropRetiredPrefs() } }
        // A failed read falls back to the system theme, and so does a read that takes too long: the activity holds
        // its first frame until this is known, so it must never stay null.
        val theme = MutableStateFlow<ThemeMode?>(null)
        themeMode = theme
        scope.launch {
            settings.themeMode
                .catch { e ->
                    Log.w("AppGraph", "reading the theme failed", e)
                    emit(ThemeMode.SYSTEM)
                }
                .collect { theme.value = it }
        }
        val size = MutableStateFlow<FontSize?>(null)
        fontSize = size
        scope.launch {
            settings.fontSize.catch { emit(FontSize.DEFAULT) }.collect { size.value = it }
        }
        scope.launch {
            delay(THEME_WAIT_MS)
            theme.compareAndSet(null, ThemeMode.SYSTEM)
            size.compareAndSet(null, FontSize.DEFAULT)
        }
        voiceLanguage = settings.voiceLanguage.catch { emit(SettingsStore.DEFAULT_VOICE_LANGUAGE) }
            .stateIn(scope, SharingStarted.Eagerly, null)
        // Settings "조작 속도": every settle of the agent reads it.
        scope.launch {
            settings.controlSpeed.catch { emit(ControlSpeed.NORMAL) }.collect { SettleSpeed.scale = it.waitScale }
        }
        http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            .addInterceptor(HttpLog.interceptor)
            .eventListenerFactory(HttpLog.events)
            .build()
        val sqliteChats = SqliteChatRepository(app)
        chats = sqliteChats
        // Attachment images no message refers to (lost drafts, failed starts) are removed once a day old.
        scope.launch {
            try {
                AttachmentStore(app).sweep(sqliteChats.attachmentFiles())
            } catch (e: Exception) {
                Log.w("AppGraph", "attachment sweep failed", e)
            }
        }
        // Notification history past its 7 days goes even when no notification arrives (access revoked).
        scope.launch {
            try {
                com.phoneuse.phone.NotificationStore.get(app).prune()
            } catch (e: Exception) {
                Log.w("AppGraph", "notification prune failed", e)
            }
        }
        usage = UsageStore(app)
        memories = SqliteMemoryStore(app)
        connectors = Connectors(
            http,
            ConnectorStore(read = { settings.readSecret(it) }, write = { k, v -> settings.writeSecret(k, v) }),
            log = { Log.w("Connectors", it) },
        )
        runner = AgentRunner(app, settings, http, chats, uiVisible, usage, memories, memories, SqliteConversationSearch(app), connectors, routes = memories)
        live = GeminiLiveController(
            context = app,
            settings = settings,
            runner = runner,
            chats = chats,
            // Speaker playback defaults to off (silent text-only replies), so skip Base64-decoding incoming audio PCM.
            transportFactory = { GeminiLiveClient(http, decodeAudio = false) },
            audioFactory = { LiveAudioEngine(app) },
            foregroundHost = AndroidLiveForegroundHost(app),
        )
        // Offload non-UI-critical subsystem initialization from Application.onCreate() so first frame is immediate.
        scope.launch {
            try { MediaMute(AndroidMediaSound(app)).giveBack() } catch (e: Exception) { Log.w("AppGraph", "media mute restore failed", e) }
            try { com.phoneuse.routine.RoutineSystem.get(app) } catch (e: Exception) { Log.w("AppGraph", "routine init failed", e) }
            try { com.phoneuse.widget.WidgetSync.start(app) } catch (e: Exception) { Log.w("AppGraph", "widget sync failed", e) }
            try { com.phoneuse.proactive.ProactiveSystem.get(app) } catch (e: Exception) { Log.w("AppGraph", "proactive init failed", e) }
            try { com.phoneuse.understand.UnderstandScheduler.ensureSweep(app) } catch (e: Exception) { Log.w("AppGraph", "understand sweep failed", e) }
        }
        // A run the previous process died in left its question unanswered: say so in that conversation.
        val startedAt = System.currentTimeMillis()
        scope.launch {
            try {
                ConversationStart.markInterrupted(
                    sqliteChats, startedAt,
                    com.phoneuse.i18n.tr(
                        "This request was interrupted (the app stopped) and may not have finished.",
                        "앱이 멈춰서 이 요청이 중간에 끊겼어요. 끝나지 않았을 수 있어요.",
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AppGraph", "marking interrupted runs failed", e)
            }
        }
        // Settings "대화 기록 보관": prune now and then once a day while the process lives, and again on a change.
        scope.launch {
            settings.retentionDays.catch { emit(0) }.distinctUntilChanged().collectLatest { days ->
                while (true) {
                    pruneConversations(app, days)
                    delay(DAY_MS)
                }
            }
        }
        // Settings "오늘 요약 받기": (re)set the daily alarm at every start and on every change.
        scope.launch {
            settings.summaryMinute.catch { emit(-1) }.distinctUntilChanged().collect { minute ->
                try {
                    DailySummary.schedule(app, minute)
                } catch (e: Exception) {
                    Log.w("AppGraph", "scheduling the daily summary failed", e)
                }
            }
        }
    }

    /** The settings in the verbose log: all of them once, then each change. Never the secrets or what the user wrote about themselves. */
    private suspend fun logSettings() {
        var before: Map<String, String>? = null
        settings.forLog.catch { Log.w("AppGraph", "reading the settings for the log failed", it) }.collect { now ->
            val old = before
            before = now
            if (old == null) {
                AppLog.i("settings") { "settings at start\n" + now.entries.joinToString("\n") { (k, v) -> "$k = $v" } }
            } else {
                for (key in old.keys + now.keys) if (old[key] != now[key]) AppLog.i("settings") { "$key: ${old[key]} → ${now[key]}" }
            }
        }
    }

    /** Settings "음성으로 말하기", read at once by the voice input buttons; null until the settings first load. */
    lateinit var voiceLanguage: StateFlow<VoiceLanguage?>
        private set

    private const val THEME_WAIT_MS = 1_500L
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    /** The conversation the chat screen shows (null: none); retention never deletes it from under the user. */
    @Volatile var shownConversation: Long? = null

    private fun keptConversations(): Set<Long> =
        setOfNotNull(runner.activeConversation.value.takeIf { runner.running.value }, shownConversation)

    /**
     * Settings "모든 데이터 지우기": stops any run and waits for it to end (so it cannot write memories, routines or
     * usage after the wipe), then wipes. Runs in this process scope, so leaving the screen never cuts it short.
     */
    suspend fun wipeAll(context: Context): List<String> {
        val app = context.applicationContext
        return scope.async {
            live.stop()
            runner.stopAndWait()
            withContext(Dispatchers.Main.immediate) { ConversationDrafts.clear() }
            FullWipe.run(app)
        }.await()
    }

    /** How many conversations a retention of [days] would delete now (Settings confirms a shorter period). */
    suspend fun expiredConversations(days: Int): Int =
        Retention.expired(chats, days, System.currentTimeMillis(), keptConversations()).size

    /** Deletes conversations past the retention, never the one a run is using. */
    private suspend fun pruneConversations(app: Context, days: Int) {
        try {
            val pruned = Retention.prune(chats, days, System.currentTimeMillis(), keptConversations())
            if (pruned.isNotEmpty()) {
                withContext(Dispatchers.Main.immediate) { ConversationDrafts.forget(pruned) }
                com.phoneuse.proactive.ProactiveSystem.get(app).conversationsGone(pruned)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AppGraph", "pruning conversations failed", e)
        }
    }
}

/** The dictation language right now: the loaded choice, else the saved one read, else the device language. */
suspend fun AppGraph.voiceLanguageNow(): VoiceLanguage =
    com.phoneuse.voice.voiceLanguageNow(voiceLanguage.value, read = { settings.voiceLanguage.first() })

/** The dictation wait right now, in seconds: the saved choice, else the default when it cannot be read in time. */
suspend fun AppGraph.dictationWaitNow(): Int =
    com.phoneuse.voice.dictationWaitNow(read = { settings.dictationWaitSeconds.first() })
