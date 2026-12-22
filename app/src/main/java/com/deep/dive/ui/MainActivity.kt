package com.deep.dive.ui

import com.deep.dive.log.TapLogged
import com.deep.dive.log.LogSetup
import com.deep.dive.log.AppLog
import com.deep.dive.i18n.tr
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.deep.dive.app.AppGraph
import com.deep.dive.app.AuthMode
import com.deep.dive.live.LiveStatus
import com.deep.dive.ui.live.LiveVoiceScreen
import com.deep.dive.app.ModelProviders
import com.deep.dive.app.ReasoningEffort
import com.deep.dive.app.SettingsStore
import com.deep.dive.app.ThemeMode
import com.deep.dive.ui.settings.ModelChoices
import com.deep.dive.ui.settings.ModelSheet
import com.deep.dive.ui.settings.PermissionKey
import com.deep.dive.ui.settings.Permissions
import com.deep.dive.service.PhoneUseAccessibilityService
import com.deep.dive.ui.settings.AccountInfo
import com.deep.dive.ui.settings.SettingsScreen
import com.deep.dive.ui.settings.MemorySettings
import com.deep.dive.ui.memory.MemoryScreen
import androidx.compose.ui.platform.LocalContext
import com.deep.dive.agent.Personalization
import com.deep.dive.ui.usage.UsageScreen
import com.deep.dive.ui.theme.PhoneUseTheme
import com.deep.dive.ui.theme.isDark
import com.deep.dive.ui.theme.pu
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class Screen { LIVE, SETTINGS, USAGE, MEMORY }

/** Width from which the settings list stays beside the memory pane (tablets). */
private val WIDE = 600.dp

class MainActivity : ComponentActivity() {
    /** Bumped on every resume so screens re-read state changed in system settings. */
    private var resumeTick by mutableIntStateOf(0)

    /** The app was opened again (a notification, the launcher): show the call. */
    private var liveRequested by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // The theme is read off the main thread (AppGraph); hold the first frame until it is known, so the
        // screen never flashes the other theme. The window background (values/values-night) shows meanwhile.
        val content = findViewById<View>(android.R.id.content)
        content.viewTreeObserver.addOnPreDrawListener(
            object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (AppGraph.themeMode.value == null || AppGraph.fontSize.value == null) return false
                    content.viewTreeObserver.removeOnPreDrawListener(this)
                    return true
                }
            },
        )
        setContent {
            val loaded by AppGraph.themeMode.collectAsState()
            val theme = loaded ?: return@setContent
            val dark = isDark(theme)
            val fontSizeLoaded by AppGraph.fontSize.collectAsState()
            val fontSize = fontSizeLoaded ?: com.deep.dive.app.FontSize.DEFAULT
            DisposableEffect(dark) {
                val style = if (dark) {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                onDispose { }
            }
            PhoneUseTheme(dark, fontSize.scale) {
                TapLogged("app") {
                    AppRoot(theme, resumeTick, liveRequested, { liveRequested = false }, onMinimize = { moveTaskToBack(true) })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        AppLog.d("activity") { "MainActivity got a new intent: ${LogSetup.describe(intent)}" }
        setIntent(intent)
        // Tapping the launcher icon resumes the app where it was; our own notifications and bubble show the call.
        if (intent.action != Intent.ACTION_MAIN) liveRequested = true
    }

    override fun onStart() {
        super.onStart()
        AppGraph.uiVisible.value = true
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
    }

    override fun onStop() {
        AppGraph.uiVisible.value = false
        AppGraph.liveScreenVisible.value = false
        super.onStop()
    }

    companion object {
        /** Opens the app on the Live screen: the bubble, the call's notification and every other notification. */
        fun openLiveIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}

internal suspend fun loadAccount(settings: SettingsStore): AccountInfo {
    val plan = com.deep.dive.auth.SettingsPlanStore(settings).load()
    val mode = settings.authMode.first()
    return AccountInfo(
        mode = mode,
        chatGptSignedIn = plan != null,
        email = plan?.email,
        hasApiKey = settings.providerKey(mode).first().isNotBlank(),
        planEnabled = plan?.canUsePlan == true,
    )
}

@Composable
private fun AppRoot(
    theme: ThemeMode,
    resumeTick: Int,
    liveRequested: Boolean,
    onLiveHandled: () -> Unit,
    onMinimize: () -> Unit,
) {
    val c = pu
    val settings = AppGraph.settings
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var screen by rememberSaveable { mutableStateOf(Screen.LIVE) }
    LaunchedEffect(screen) { AppLog.i("touch") { "the app shows ${screen.name}" } }
    var sheetOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(liveRequested) {
        if (liveRequested) {
            sheetOpen = false
            screen = Screen.LIVE
            onLiveHandled()
        }
    }
    var accountVersion by remember { mutableIntStateOf(0) }

    val authMode by settings.authMode.collectAsState(null)
    var settingsOpened by rememberSaveable { mutableStateOf(false) }
    if (screen != Screen.LIVE || sheetOpen) settingsOpened = true
    // Defer network model catalog fetch until Settings or ModelSheet is first opened; latch so revisiting Settings never refetches.
    val modelChoices by produceState(ModelChoices(), authMode, accountVersion, settingsOpened) {
        val mode = authMode ?: return@produceState
        val base = ModelChoices(
            presets = ModelProviders.presets(mode), defaultModel = ModelProviders.defaultModel(mode),
            fastSupported = ModelProviders.supportsFast(mode),
        )
        value = base
        if (!settingsOpened) return@produceState
        // The plan sign-in lists the account's own models.
        val key = if (mode == com.deep.dive.app.AuthMode.CHATGPT) {
            val plan = com.deep.dive.auth.SettingsPlanStore(settings).load() ?: return@produceState
            value = value.copy(planUsage = plan.canUsePlan)
            try {
                com.deep.dive.auth.PlanAuth(com.deep.dive.auth.SettingsPlanStore(settings), com.deep.dive.auth.PlanTokenClient(AppGraph.http))
                    .headers().getValue("Authorization").removePrefix("Bearer ")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                plan.accessToken
            }
        } else {
            settings.providerKey(mode).first()
        }
        if (key.isBlank()) return@produceState
        val shown = value
        value = try {
            val listed = ModelProviders.listModels(mode, key, AppGraph.http)
            // A newer model of the default's family becomes the default, unless one was picked.
            settings.rememberListedModels(mode, listed)
            shown.copy(listed = listed, defaultModel = ModelProviders.upgrades(mode, listed).first ?: shown.defaultModel)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            shown.copy(listError = tr("Couldn't load the model list: ", "모델 목록을 불러오지 못했어요: ") + (e.message ?: e.javaClass.simpleName).take(120))
        }
    }
    val account by produceState(AccountInfo(), accountVersion, resumeTick, authMode, settingsOpened) {
        if (!settingsOpened) return@produceState
        // Off the main thread: reading the sign-in decrypts with the Keystore.
        value = runCatching { withContext(Dispatchers.Default) { loadAccount(settings) } }.getOrDefault(value)
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !settings.notificationsAsked.first()) {
            settings.markNotificationsAsked()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    BackHandler(enabled = screen == Screen.SETTINGS) { screen = Screen.LIVE }
    BackHandler(enabled = screen == Screen.USAGE || screen == Screen.MEMORY) { screen = Screen.SETTINGS }

    val topInsets = WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)

    when (screen) {
        Screen.LIVE -> LiveHost(
            settings = settings,
            authMode = authMode,
            onOpenSettings = { screen = Screen.SETTINGS },
            onMinimize = onMinimize,
        )
        Screen.SETTINGS, Screen.MEMORY -> SettingsMemoryHost(
            settings = settings,
            theme = theme,
            resumeTick = resumeTick,
            screen = screen,
            topInsets = topInsets,
            account = account,
            modelChoices = modelChoices,
            sheetOpen = sheetOpen,
            onAccountChanged = { accountVersion++ },
            onOpenModelSheet = { sheetOpen = true },
            onDismissModelSheet = { sheetOpen = false },
            onNavigate = { screen = it },
        )
        Screen.USAGE -> Box(Modifier.fillMaxSize().background(c.bg).windowInsetsPadding(topInsets), contentAlignment = Alignment.TopCenter) {
            UsageScreen(
                settings = settings,
                usage = AppGraph.usage,
                onBack = { screen = Screen.SETTINGS },
                modifier = Modifier.widthIn(max = 640.dp),
            )
        }
    }
}

/** Isolates high-frequency Live state updates so transcript deltas never recompose AppRoot or Settings. */
@Composable
private fun LiveHost(
    settings: SettingsStore,
    authMode: AuthMode?,
    onOpenSettings: () -> Unit,
    onMinimize: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        AppGraph.uiVisible.collect { AppGraph.liveScreenVisible.value = it }
    }
    DisposableEffect(Unit) {
        onDispose { AppGraph.liveScreenVisible.value = false }
    }
    val liveState by AppGraph.live.state.collectAsState()
    // Null until it is read, so the missing-key notice does not flash at every start.
    val geminiKey by remember(settings) {
        settings.providerKey(AuthMode.GEMINI).map<String, Boolean?> { it.isNotBlank() }.flowOn(Dispatchers.IO)
    }.collectAsState(null)
    val hasGeminiKey = geminiKey != false
    val serviceOn by PhoneUseAccessibilityService.connected.collectAsState()
    val visible by AppGraph.uiVisible.collectAsState()
    // Also asked of the system: right after a start the service is on but not connected yet.
    val phoneControl by produceState(true, serviceOn, visible) {
        value = serviceOn || withContext(Dispatchers.IO) { Permissions.status(context, PermissionKey.ACCESSIBILITY).granted }
    }
    var micDenied by rememberSaveable { mutableStateOf(false) }
    // A call without a conversation: the first delegated task starts one.
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micDenied = !granted
        if (granted && !liveState.active) AppGraph.live.start(null)
    }
    fun launchLiveWithPermission() {
        if (liveState.active) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            micDenied = false
            AppGraph.live.start(null)
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    fun startLive() {
        if (liveState.active) return
        when (geminiKey) {
            true -> launchLiveWithPermission()
            false -> return
            null -> scope.launch {
                val hasKey = withContext(Dispatchers.IO) { settings.providerKey(AuthMode.GEMINI).first().isNotBlank() }
                if (hasKey) launchLiveWithPermission()
            }
        }
    }

    val call = if (liveState.backendLabel.isBlank()) {
        liveState.copy(backendLabel = if (authMode == AuthMode.GEMINI) "Gemini" else "ChatGPT")
    } else liveState
    val display = if (micDenied && !call.active) {
        call.copy(
            status = LiveStatus.ERROR,
            error = tr(
                "Allow microphone access for Live. If no prompt appears, enable it in Android app permissions.",
                "Live에 마이크 권한을 허용하세요. 요청이 표시되지 않으면 Android 앱 권한에서 허용하세요.",
            ),
        )
    } else call
    Box(Modifier.fillMaxSize().background(pu.bg)) {
        LiveVoiceScreen(
            state = display,
            micLevel = AppGraph.live.micLevel,
            hasGeminiKey = hasGeminiKey,
            onStart = { startLive() },
            onStop = { AppGraph.live.stop() },
            onToggleMute = { AppGraph.live.toggleMute() },
            onInterrupt = { AppGraph.live.interrupt() },
            onSendText = { AppGraph.live.sendText(it) },
            onAnswerApproval = { AppGraph.live.answerApproval(it) },
            onSelectTaskMode = { AppGraph.live.setTaskMode(it) },
            onOpenSettings = onOpenSettings,
            onMinimize = onMinimize,
            onAnswerQuestion = { AppGraph.live.answerQuestion(it) },
            onStopTask = { AppGraph.live.stopTask() },
            onRemoveQueued = { AppGraph.live.removeQueued(it) },
            phoneControl = phoneControl,
            onTurnOnPhoneControl = { Permissions.open(context, PermissionKey.ACCESSIBILITY) },
        )
    }
}

/** Collects Settings/Memory DataStore flows only while Settings or Memory is open, never on the Live home screen. */
@Composable
private fun SettingsMemoryHost(
    settings: SettingsStore,
    theme: ThemeMode,
    resumeTick: Int,
    screen: Screen,
    topInsets: WindowInsets,
    account: AccountInfo,
    modelChoices: ModelChoices,
    sheetOpen: Boolean,
    onAccountChanged: () -> Unit,
    onOpenModelSheet: () -> Unit,
    onDismissModelSheet: () -> Unit,
    onNavigate: (Screen) -> Unit,
) {
    val c = pu
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val model by settings.model.collectAsState(SettingsStore.DEFAULT_MODEL)
    val modelAuto by settings.modelAuto.collectAsState(true)
    val fast by settings.fastMode.collectAsState(SettingsStore.DEFAULT_FAST_MODE)
    val effort by settings.reasoningEffort.collectAsState(ReasoningEffort.MEDIUM)
    val webSearch by settings.webSearch.collectAsState(true)
    val memoryOn by settings.memoryEnabled.collectAsState(true)
    val autoRemember by settings.autoRemember.collectAsState(true)
    val personalization by settings.personalization.collectAsState(Personalization())
    val memories by produceState<List<com.deep.dive.memory.Memory>?>(null) {
        AppGraph.memories.observe().collect { value = it }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(c.bg)) {
        val wide = maxWidth >= WIDE

        @Composable
        fun settingsPane(modifier: Modifier) = SettingsScreen(
            settings = settings,
            http = AppGraph.http,
            account = account,
            model = model,
            fast = fast,
            effort = effort,
            theme = theme,
            resumeTick = resumeTick,
            webSearch = webSearch,
            memory = MemorySettings(memoryOn, autoRemember, memories?.size ?: 0, personalization),
            onAccountChanged = onAccountChanged,
            onOpenModelSheet = onOpenModelSheet,
            onOpenUsage = { onNavigate(Screen.USAGE) },
            onOpenMemory = { onNavigate(Screen.MEMORY) },
            // The run is stopped and waited for first, and the wipe runs in the process scope (AppGraph.wipeAll).
            onDeleteAll = { com.deep.dive.app.FullWipe.resultText(AppGraph.wipeAll(context)) },
            onBack = { onNavigate(Screen.LIVE) },
            modifier = modifier,
            onExport = { com.deep.dive.chat.ChatExport.saveToDownloads(context, AppGraph.chats) },
            countExpired = { days -> AppGraph.expiredConversations(days) },
        )

        when (screen) {
            Screen.SETTINGS -> Box(Modifier.fillMaxSize().windowInsetsPadding(topInsets), contentAlignment = Alignment.TopCenter) {
                settingsPane(Modifier.widthIn(max = 640.dp))
            }
            // Wide screens keep the settings list beside the memory pane.
            Screen.MEMORY -> if (wide) {
                Row(Modifier.fillMaxSize().windowInsetsPadding(topInsets)) {
                    Box(Modifier.width(360.dp).fillMaxHeight()) { settingsPane(Modifier.fillMaxWidth()) }
                    Box(Modifier.width(1.dp).fillMaxHeight().background(c.line))
                    MemoryScreen(
                        store = AppGraph.memories,
                        memoryOn = memoryOn,
                        onMemoryOn = { v -> scope.launch { settings.setMemoryEnabled(v) } },
                        onBack = null,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        wide = true,
                    )
                }
            } else {
                Box(Modifier.fillMaxSize().windowInsetsPadding(topInsets), contentAlignment = Alignment.TopCenter) {
                    MemoryScreen(
                        store = AppGraph.memories,
                        memoryOn = memoryOn,
                        onMemoryOn = { v -> scope.launch { settings.setMemoryEnabled(v) } },
                        onBack = { onNavigate(Screen.SETTINGS) },
                        modifier = Modifier.widthIn(max = 640.dp),
                    )
                }
            }
            else -> Unit
        }
    }

    if (sheetOpen) {
        ModelSheet(
            model = model,
            fast = fast,
            effort = effort,
            onModel = { scope.launch { settings.setModel(it) } },
            auto = modelAuto,
            onAuto = { scope.launch { settings.setModelAuto() } },
            onFast = { scope.launch { settings.setFastMode(it) } },
            onEffort = { scope.launch { settings.setReasoningEffort(it) } },
            onDismiss = onDismissModelSheet,
            choices = modelChoices,
        )
    }
}
