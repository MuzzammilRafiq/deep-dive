package com.deep.dive.app

import android.content.Context
import com.deep.dive.chat.AttachmentFiles
import com.deep.dive.chat.ChatDb
import com.deep.dive.chat.ChatRepository
import com.deep.dive.chat.Retention
import com.deep.dive.chat.SqliteChatRepository
import com.deep.dive.chat.SqliteConversationSearch
import com.deep.dive.files.AttachmentStore
import com.deep.dive.live.AndroidLiveForegroundHost
import com.deep.dive.live.AndroidMediaSound
import com.deep.dive.live.GeminiLiveClient
import com.deep.dive.live.GeminiLiveController
import com.deep.dive.live.LiveAudioEngine
import com.deep.dive.live.LiveSessionController
import com.deep.dive.live.MediaMute
import com.deep.dive.live.NoOpLiveSessionController
import com.deep.dive.log.AppLog
import com.deep.dive.log.HttpLog
import com.deep.dive.log.Log
import com.deep.dive.memory.SqliteMemoryStore
import com.deep.dive.service.SettleSpeed
import com.deep.dive.usage.UsageStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/** Process-wide singletons, initialised once from PhoneUseApp.onCreate. */
object AppGraph {
    private lateinit var appContext: Context
    @Volatile private var initialized = false

    lateinit var settings: SettingsStore
        private set

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            .addInterceptor(HttpLog.interceptor)
            .eventListenerFactory(HttpLog.events)
            .build()
    }

    private val sqliteChats: SqliteChatRepository by lazy { SqliteChatRepository(appContext) }
    val chats: ChatRepository get() = sqliteChats

    val usage: UsageStore by lazy { UsageStore(appContext) }

    /** User memories and app tips, in chat.db. */
    val memories: SqliteMemoryStore by lazy { SqliteMemoryStore(appContext) }

    val runner: AgentRunner by lazy {
        AgentRunner(
            appContext,
            settings,
            http,
            chats,
            uiVisible,
            usage,
            memories,
            memories,
            SqliteConversationSearch(appContext),
            routes = memories,
        )
    }

    private val liveController: LiveSessionController by lazy {
        GeminiLiveController(
            context = appContext,
            settings = settings,
            runner = runner,
            chats = chats,
            // Speaker playback defaults to off (silent text-only replies), so skip Base64-decoding incoming audio PCM.
            transportFactory = { GeminiLiveClient(http, decodeAudio = false) },
            audioFactory = { LiveAudioEngine(appContext) },
            foregroundHost = AndroidLiveForegroundHost(appContext),
        )
    }

    val live: LiveSessionController
        get() = if (initialized) liveController else NoOpLiveSessionController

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
        appContext = app
        settings = SettingsStore(app)
        initialized = true
        // A failed read falls back to the system theme, and so does a read that takes too long: the activity holds
        // its first frame until this is known, so it must never stay null.
        val theme = MutableStateFlow<ThemeMode?>(null)
        val size = MutableStateFlow<FontSize?>(null)
        themeMode = theme
        fontSize = size
        // Single DataStore pass for both theme and text size off the main thread.
        scope.launch(Dispatchers.IO) {
            settings.appearance
                .catch { e ->
                    Log.w("AppGraph", "reading the appearance failed", e)
                    emit(ThemeMode.SYSTEM to FontSize.DEFAULT)
                }
                .collect { (t, s) ->
                    theme.value = t
                    size.value = s
                }
        }
        scope.launch {
            delay(THEME_WAIT_MS)
            theme.compareAndSet(null, ThemeMode.SYSTEM)
            size.compareAndSet(null, FontSize.DEFAULT)
        }
        // Settings "조작 속도": every settle of the agent reads it.
        scope.launch {
            settings.controlSpeed.catch { emit(ControlSpeed.NORMAL) }.collect { SettleSpeed.scale = it.waitScale }
        }
        // Pre-warm OkHttp, AgentRunner (which clears stale notifications), and Live controller off the main thread.
        scope.launch(Dispatchers.IO) {
            try { http } catch (e: Exception) { Log.w("AppGraph", "http init failed", e) }
            try { runner } catch (e: Exception) { Log.w("AppGraph", "runner init failed", e) }
            try { liveController } catch (e: Exception) { Log.w("AppGraph", "live init failed", e) }
            try { MediaMute(AndroidMediaSound(app)).giveBack() } catch (e: Exception) { Log.w("AppGraph", "media mute restore failed", e) }
        }
        val startedAt = System.currentTimeMillis()
        // Stagger non-UI-critical startup housekeeping so first-frame DataStore/Compose load has zero I/O contention.
        scope.launch(Dispatchers.IO) {
            delay(HOUSEKEEPING_DELAY_MS)
            try {
                settings.runRetiredCleanupOnce {
                    dropRetiredFiles(app)
                    usage.dropRetiredKv()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AppGraph", "retired cleanup failed", e)
            }
            val attachDir = File(app.filesDir, AttachmentFiles.DIR)
            if (attachDir.isDirectory && attachDir.list()?.isNotEmpty() == true) {
                try {
                    AttachmentStore(app).sweep(sqliteChats.attachmentFiles())
                } catch (e: Exception) {
                    Log.w("AppGraph", "attachment sweep failed", e)
                }
            }
            if (app.getDatabasePath(ChatDb.NAME).exists()) {
                try {
                    com.deep.dive.phone.NotificationStore.get(app).prune()
                } catch (e: Exception) {
                    Log.w("AppGraph", "notification prune failed", e)
                }
                try {
                    ConversationStart.markInterrupted(
                        sqliteChats, startedAt,
                        com.deep.dive.i18n.tr(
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
        }
        scope.launch { logSettings() }
        // Settings "대화 기록 보관": prune after startup delay and then once a day while the process lives, and on change.
        scope.launch {
            delay(HOUSEKEEPING_DELAY_MS)
            settings.retentionDays.catch { emit(0) }.distinctUntilChanged().collectLatest { days ->
                if (days <= 0) return@collectLatest
                while (true) {
                    if (app.getDatabasePath(ChatDb.NAME).exists()) pruneConversations(app, days)
                    delay(DAY_MS)
                }
            }
        }
    }

    /** What routines, nudges, widgets and the map kept on disk before those features were removed. */
    private fun dropRetiredFiles(app: Context) {
        for (name in listOf("routines.json", "nudges.json", "asks.json")) File(app.filesDir, name).delete()
        for (name in listOf("osmdroid", "camera")) File(app.cacheDir, name).deleteRecursively()
        for (name in listOf("nudges", "widget_brief", "widget_tiles", "alarm_voice")) app.deleteSharedPreferences(name)
    }

    /** The settings in the verbose log: all of them once, then each change. Never the secrets or what the user wrote about themselves. */
    private suspend fun logSettings() {
        var before: Map<String, String>? = null
        settings.forLog.catch { Log.w("AppGraph", "reading the settings for the log failed", it) }.collect { now ->
            if (!AppLog.on) {
                before = null
                return@collect
            }
            val old = before
            before = now
            if (old == null) {
                AppLog.i("settings") { "settings at start\n" + now.entries.joinToString("\n") { (k, v) -> "$k = $v" } }
            } else {
                for (key in old.keys + now.keys) if (old[key] != now[key]) AppLog.i("settings") { "$key: ${old[key]} → ${now[key]}" }
            }
        }
    }

    private const val THEME_WAIT_MS = 1_500L
    private const val HOUSEKEEPING_DELAY_MS = 400L
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    /** The running task's conversation; retention never deletes it from under the run. */
    private fun keptConversations(): Set<Long> =
        setOfNotNull(runner.activeConversation.value.takeIf { runner.running.value })

    /**
     * Settings "모든 데이터 지우기": stops any run and waits for it to end (so it cannot write memories or
     * usage after the wipe), then wipes. Runs in this process scope, so leaving the screen never cuts it short.
     */
    suspend fun wipeAll(context: Context): List<String> {
        val app = context.applicationContext
        return scope.async {
            live.stop()
            runner.stopAndWait()
            FullWipe.run(app)
        }.await()
    }

    /** How many conversations a retention of [days] would delete now (Settings confirms a shorter period). */
    suspend fun expiredConversations(days: Int): Int =
        Retention.expired(chats, days, System.currentTimeMillis(), keptConversations()).size

    /** Deletes conversations past the retention, never the one a run is using. */
    private suspend fun pruneConversations(app: Context, days: Int) {
        try {
            Retention.prune(chats, days, System.currentTimeMillis(), keptConversations())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AppGraph", "pruning conversations failed", e)
        }
    }
}
