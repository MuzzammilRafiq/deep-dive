package com.phoneuse.app

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.phoneuse.agent.AnswerLength
import com.phoneuse.agent.Personalization
import com.phoneuse.live.DEFAULT_LIVE_MODEL
import com.phoneuse.live.DEFAULT_LIVE_VOICE
import com.phoneuse.live.LiveTaskMode
import com.phoneuse.security.KeystoreSecretBox
import com.phoneuse.security.SecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.UUID

private val Context.dataStore by preferencesDataStore(name = "settings")

/** The model provider: the ChatGPT plan sign-in, or Gemini with an API key. */
enum class AuthMode { CHATGPT, GEMINI }

enum class ReasoningEffort { LOW, MEDIUM, HIGH }

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Settings "조작 속도": every settle wait of the agent is multiplied by [waitScale]. */
enum class ControlSpeed(val waitScale: Double) { FAST(0.7), NORMAL(1.0), SLOW(1.4) }

/** Settings "글자 크기": multiplies the system font scale inside the app. */
enum class FontSize(val scale: Float) { DEFAULT(1f), LARGE(1.15f), LARGEST(1.3f) }

/** Settings "모델에 보내는 화면 내용": the screen tree and screenshots, or the tree (text) only. */
enum class ScreenContent { ALL, TEXT_ONLY }

/**
 * Settings "방해하지 않는 시간": minutes of the day; the span may cross midnight (23:00–07:00).
 * While inside it, VD's own notifications arrive silently.
 */
data class QuietHours(val on: Boolean = true, val startMin: Int = 23 * 60, val endMin: Int = 7 * 60) {
    fun contains(minuteOfDay: Int): Boolean = when {
        !on || startMin == endMin -> false
        startMin < endMin -> minuteOfDay in startMin until endMin
        else -> minuteOfDay >= startMin || minuteOfDay < endMin
    }
}

val MODEL_PRESETS = listOf("gpt-6.2-sol", "gpt-6.1-terra", "gpt-6.1-sol", "gpt-6-astra", "gpt-6-luna", "gpt-5.6-terra")

/** Snapshot of all preferences needed to start a run, read in a single DataStore pass. */
internal data class RunSettings(
    val memoryEnabled: Boolean,
    val autoRemember: Boolean,
    val personalization: Personalization,
    val webSearch: Boolean,
    val model: String,
    val fastMode: Boolean,
    val reasoningEffort: ReasoningEffort,
    val helperModel: Boolean,
    val screenContent: ScreenContent,
)

class SettingsStore internal constructor(
    private val store: DataStore<Preferences>,
    private val secrets: SecretBox,
) {
    constructor(context: Context, secrets: SecretBox = KeystoreSecretBox()) : this(context.applicationContext.dataStore, secrets)

    /**
     * What is set, for the verbose log: name to value. Secrets say only that they are there, and so does what the user
     * wrote about themselves.
     */
    internal val forLog: Flow<Map<String, String>> = store.data.map { prefs ->
        if (!com.phoneuse.log.AppLog.on) return@map emptyMap()
        prefs.asMap().entries.associate { (key, value) ->
            val private = key.name.startsWith("secret_") || key == ABOUT_ME || key == CALL_NAME || key in RETIRED_SECRETS
            key.name to if (private) "(set, not logged)" else value.toString()
        }.toSortedMap()
    }.distinctUntilChanged()

    /** Theme and text size read together in one DataStore pass at startup. */
    internal val appearance: Flow<Pair<ThemeMode, FontSize>> = store.data.map { prefs ->
        val theme = prefs[THEME]?.let { s -> ThemeMode.entries.firstOrNull { it.name == s } } ?: ThemeMode.SYSTEM
        theme to enumOf(prefs[FONT_SIZE], FontSize.DEFAULT)
    }.distinctUntilChanged()

    val authMode: Flow<AuthMode> = store.data.map { modeOf(it) }.distinctUntilChanged()

    /** The chosen model of the chosen provider (each provider keeps its own, see [ModelProviders]). */
    val model: Flow<String> = store.data.map { ModelProviders.chosenModel(it, modeOf(it)) }.distinctUntilChanged()

    /** Gemini Live task execution: DIRECT (Live controls phone) or DELEGATE (hands off to active backend). */
    val liveTaskMode: Flow<LiveTaskMode> = store.data.map { enumOf(it[LIVE_TASK_MODE], LiveTaskMode.DELEGATE) }.distinctUntilChanged()

    /** Gemini Live WebSocket model id. */
    val liveModel: Flow<String> = store.data.map { it[LIVE_MODEL]?.takeIf { s -> s.isNotBlank() } ?: DEFAULT_LIVE_MODEL }.distinctUntilChanged()

    /** Gemini Live prebuilt speech voice name. */
    val liveVoice: Flow<String> = store.data.map { it[LIVE_VOICE]?.takeIf { s -> s.isNotBlank() } ?: DEFAULT_LIVE_VOICE }.distinctUntilChanged()
    /** Fast mode (priority tier); on until the user turns it off. */
    val fastMode: Flow<Boolean> = store.data.map { it[FAST_MODE] ?: DEFAULT_FAST_MODE }.distinctUntilChanged()
    val reasoningEffort: Flow<ReasoningEffort> = store.data.map { prefs ->
        prefs[REASONING]?.let { s -> ReasoningEffort.entries.firstOrNull { it.name == s } } ?: ReasoningEffort.MEDIUM
    }.distinctUntilChanged()

    /** The model-hosted web search tool; on by default. */
    val webSearch: Flow<Boolean> = store.data.map { it[WEB_SEARCH] ?: true }.distinctUntilChanged()

    /**
     * Board Usage "빠른 도우미": the main model may hand mechanical phone work (scrolling a list, collecting items)
     * to [HELPER_MODEL] while it keeps every decision; on by default.
     */
    val helperModel: Flow<Boolean> = store.data.map { it[HELPER] ?: true }.distinctUntilChanged()

    /** Reads all preferences needed for an agent run in a single DataStore snapshot. */
    internal suspend fun readRunSettings(): RunSettings {
        val prefs = store.data.first()
        val mode = modeOf(prefs)
        return RunSettings(
            memoryEnabled = prefs[MEMORY_ON] ?: true,
            autoRemember = prefs[AUTO_REMEMBER] ?: true,
            personalization = Personalization(
                callName = prefs[CALL_NAME] ?: "",
                polite = prefs[POLITE] ?: true,
                length = prefs[ANSWER_LENGTH]?.let { s -> AnswerLength.entries.firstOrNull { it.name == s } } ?: AnswerLength.NORMAL,
                about = prefs[ABOUT_ME] ?: "",
            ),
            webSearch = prefs[WEB_SEARCH] ?: true,
            model = ModelProviders.chosenModel(prefs, mode),
            fastMode = prefs[FAST_MODE] ?: DEFAULT_FAST_MODE,
            reasoningEffort = prefs[REASONING]?.let { s -> ReasoningEffort.entries.firstOrNull { it.name == s } } ?: ReasoningEffort.MEDIUM,
            helperModel = prefs[HELPER] ?: true,
            screenContent = enumOf(prefs[SCREEN_CONTENT], ScreenContent.ALL),
        )
    }

    /** The API key of [mode]; empty when none is saved or it takes none. */
    fun providerKey(mode: AuthMode): Flow<String> {
        val name = ModelProviders.secretName(mode) ?: return flowOf("")
        // Only decrypt on Dispatchers.IO when the sealed ciphertext actually changes, never on unrelated preference edits.
        return store.data
            .map { prefs -> prefs[secretKey(name)] }
            .distinctUntilChanged()
            .map { sealed -> sealed?.let { openSecret(it) } ?: "" }
    }

    suspend fun setProviderKey(mode: AuthMode, v: String) {
        val name = ModelProviders.secretName(mode) ?: return
        writeSecret(name, v.trim().ifEmpty { null })
    }

    /** Board Memory "기억 끄기": memories are neither put into the prompt nor saved; on by default. */
    val memoryEnabled: Flow<Boolean> = store.data.map { it[MEMORY_ON] ?: true }.distinctUntilChanged()

    /** Settings "대화에서 자동으로 기억": the prompt asks the model to remember new facts; on by default. */
    val autoRemember: Flow<Boolean> = store.data.map { it[AUTO_REMEMBER] ?: true }.distinctUntilChanged()

    /** Settings "말투와 호칭" and "나에 대해 알려주기". */
    val personalization: Flow<Personalization> = store.data.map { prefs ->
        Personalization(
            callName = prefs[CALL_NAME] ?: "",
            polite = prefs[POLITE] ?: true,
            length = prefs[ANSWER_LENGTH]?.let { s -> AnswerLength.entries.firstOrNull { it.name == s } } ?: AnswerLength.NORMAL,
            about = prefs[ABOUT_ME] ?: "",
        )
    }.distinctUntilChanged()

    val themeMode: Flow<ThemeMode> = store.data.map { prefs ->
        prefs[THEME]?.let { s -> ThemeMode.entries.firstOrNull { it.name == s } } ?: ThemeMode.SYSTEM
    }.distinctUntilChanged()

    /** Settings "대화 기록 보관": days to keep a conversation after its last message; 0 = forever (the default). */
    val retentionDays: Flow<Int> = store.data.map { prefs -> prefs[RETENTION]?.takeIf { it in RETENTION_OPTIONS } ?: 0 }.distinctUntilChanged()

    /**
     * Settings "메시지 보내기 전 확인": SEND (messages, mail, posts) and CHANGE (alarm, wallpaper) ask first; on by
     * default. MONEY, SECURITY and DELETE always ask, and send_sms always asks, whatever this says.
     */
    val confirmSend: Flow<Boolean> = store.data.map { it[CONFIRM_SEND] ?: true }.distinctUntilChanged()

    /**
     * Settings "AI 안전 검사": the acting model's own declaration of what a tap or typing will do counts on top of the
     * keyword checks (see agent/RiskJudge.kt); read at run start; on by default. Off = keywords only.
     */
    val riskJudge: Flow<Boolean> = store.data.map { it[RISK_JUDGE] ?: true }.distinctUntilChanged()

    val controlSpeed: Flow<ControlSpeed> = store.data.map { prefs -> enumOf(prefs[CONTROL_SPEED], ControlSpeed.NORMAL) }.distinctUntilChanged()

    val quietHours: Flow<QuietHours> = store.data.map { prefs ->
        QuietHours(
            on = prefs[QUIET_ON] ?: true,
            startMin = prefs[QUIET_START]?.takeIf { it in 0 until DAY_MINUTES } ?: QuietHours().startMin,
            endMin = prefs[QUIET_END]?.takeIf { it in 0 until DAY_MINUTES } ?: QuietHours().endMin,
        )
    }.distinctUntilChanged()

    val fontSize: Flow<FontSize> = store.data.map { prefs -> enumOf(prefs[FONT_SIZE], FontSize.DEFAULT) }.distinctUntilChanged()

    val screenContent: Flow<ScreenContent> = store.data.map { prefs -> enumOf(prefs[SCREEN_CONTENT], ScreenContent.ALL) }.distinctUntilChanged()

    val notificationsAsked: Flow<Boolean> = store.data.map { it[NOTIF_ASKED] ?: false }.distinctUntilChanged()

    suspend fun markNotificationsAsked() {
        store.edit { it[NOTIF_ASKED] = true }
    }

    /** True the first time only: the one-time "You're using your ChatGPT plan" confirmation is due. */
    suspend fun claimPlanWelcome(): Boolean {
        var first = false
        store.edit {
            first = it[PLAN_WELCOME] != true
            it[PLAN_WELCOME] = true
        }
        return first
    }

    /** When automatic requests on the ChatGPT plan may go again, in epoch ms; 0 when they aren't paused. See [PlanPause]. */
    val planPausedUntil: Flow<Long> = store.data.map { it[PLAN_PAUSED_UNTIL] ?: 0L }.distinctUntilChanged()

    suspend fun setPlanPausedUntil(v: Long) {
        store.edit { it[PLAN_PAUSED_UNTIL] = v }
    }

    internal suspend fun readRawSecret(key: String): String? = store.data.first()[secretKey(key)]

    suspend fun readSecret(key: String): String? {
        val sealed = store.data.first()[secretKey(key)] ?: return null
        return openSecret(sealed)
    }

    /**
     * The stored value can't be read now, and neither can one sealed this moment: the Keystore is in trouble for now and
     * the value isn't lost, so it shouldn't be replaced. An old value alone unreadable is gone for good (a key reset).
     */
    suspend fun secretInTrouble(key: String): Boolean {
        val sealed = store.data.first()[secretKey(key)] ?: return false
        if (openSecret(sealed) != null) return false
        // Random probe avoids polluting LogRedact with a common English word.
        return runCatching { openSecret(sealSecret("probe_${UUID.randomUUID()}")) }.getOrNull() == null
    }

    /** null deletes the stored value. */
    suspend fun writeSecret(key: String, value: String?) {
        if (value == null) {
            store.edit { it.remove(secretKey(key)) }
        } else {
            val sealed = sealSecret(value)
            store.edit { it[secretKey(key)] = sealed }
        }
    }

    /**
     * Deletes the stored values of sign-ins and API keys the app no longer has, so no unused credentials stay on the device. They
     * are removed without being opened: a value this install can't decrypt goes too, and nothing can reach a log.
     */
    suspend fun dropRetiredSecrets() {
        val current = store.data.first()
        if (RETIRED_SECRETS.none { it in current }) return
        store.edit { prefs -> RETIRED_SECRETS.forEach { prefs.remove(it) } }
    }

    /** Deletes the stored values of settings the app no longer has. */
    suspend fun dropRetiredPrefs() {
        val current = store.data.first()
        if (RETIRED_PREFS.none { it in current }) return
        store.edit { prefs -> RETIRED_PREFS.forEach { prefs.remove(it) } }
    }

    /**
     * Runs one-time post-trim cleanup (retired secrets, retired prefs, and [extra] such as retired files/usage kv)
     * once per [targetVersion]. Skips all I/O on subsequent cold starts once persisted.
     */
    internal suspend fun runRetiredCleanupOnce(
        targetVersion: Int = CURRENT_CLEANUP_VERSION,
        extra: suspend () -> Unit = {},
    ): Boolean {
        val current = store.data.first()
        if ((current[CLEANUP_VERSION] ?: 0) >= targetVersion) return false
        val hasSecrets = RETIRED_SECRETS.any { it in current }
        val hasPrefs = RETIRED_PREFS.any { it in current }
        if (hasSecrets || hasPrefs) {
            store.edit { prefs ->
                if (hasSecrets) RETIRED_SECRETS.forEach { prefs.remove(it) }
                if (hasPrefs) RETIRED_PREFS.forEach { prefs.remove(it) }
            }
        }
        extra()
        store.edit { it[CLEANUP_VERSION] = targetVersion }
        return true
    }

    suspend fun setAuthMode(v: AuthMode) {
        store.edit { it[AUTH_MODE] = v.name }
    }

    /** Keeps [v] as the chosen model, also when it is today's newest; empty = back to [setModelAuto]. */
    suspend fun setModel(v: String) {
        store.edit { prefs ->
            val key = ModelProviders.modelPref(modeOf(prefs))
            val id = v.trim()
            if (id.isEmpty()) prefs.remove(key) else prefs[key] = id
        }
    }

    /** "자동": no model is kept, so the newest of the default's family is used (see [ModelUpgrade]). */
    suspend fun setModelAuto() {
        store.edit { prefs -> prefs.remove(ModelProviders.modelPref(modeOf(prefs))) }
    }

    /** True while no model is chosen and the newest is followed. */
    val modelAuto: Flow<Boolean> = store.data.map { it[ModelProviders.modelPref(modeOf(it))].isNullOrBlank() }.distinctUntilChanged()

    /** Keeps the newest default and light model of [mode] that its own model list [listed] holds. */
    suspend fun rememberListedModels(mode: AuthMode, listed: List<String>) {
        if (listed.isEmpty()) return
        val (default, light) = ModelProviders.upgrades(mode, listed)
        store.edit { prefs ->
            if (default != null) prefs[ModelProviders.autoPref(mode)] = default else prefs.remove(ModelProviders.autoPref(mode))
            if (light != null) prefs[ModelProviders.autoLightPref(mode)] = light else prefs.remove(ModelProviders.autoLightPref(mode))
        }
    }

    /** The quick model of the chosen provider, following its newest; null = it has none. */
    val lightModel: Flow<String?> = store.data.map { ModelProviders.lightModel(it, modeOf(it)) }.distinctUntilChanged()

    /** A stored name the app does not (or no longer) know reads as the ChatGPT plan. */
    private fun modeOf(prefs: Preferences): AuthMode =
        prefs[AUTH_MODE]?.let { s -> AuthMode.entries.firstOrNull { it.name == s } } ?: AuthMode.CHATGPT

    suspend fun setFastMode(v: Boolean) {
        store.edit { it[FAST_MODE] = v }
    }

    suspend fun setReasoningEffort(v: ReasoningEffort) {
        store.edit { it[REASONING] = v.name }
    }

    suspend fun setWebSearch(v: Boolean) {
        store.edit { it[WEB_SEARCH] = v }
    }

    suspend fun setHelperModel(v: Boolean) {
        store.edit { it[HELPER] = v }
    }

    suspend fun setRiskJudge(v: Boolean) {
        store.edit { it[RISK_JUDGE] = v }
    }

    suspend fun setMemoryEnabled(v: Boolean) {
        store.edit { it[MEMORY_ON] = v }
    }

    suspend fun setAutoRemember(v: Boolean) {
        store.edit { it[AUTO_REMEMBER] = v }
    }

    suspend fun setPersonalization(v: Personalization) {
        store.edit {
            it[CALL_NAME] = v.callName.trim().take(30)
            it[POLITE] = v.polite
            it[ANSWER_LENGTH] = v.length.name
            it[ABOUT_ME] = v.about.trim().take(Personalization.ABOUT_MAX)
        }
    }

    suspend fun setThemeMode(v: ThemeMode) {
        store.edit { it[THEME] = v.name }
    }

    suspend fun setRetentionDays(v: Int) {
        require(v in RETENTION_OPTIONS)
        store.edit { it[RETENTION] = v }
    }

    suspend fun setConfirmSend(v: Boolean) {
        store.edit { it[CONFIRM_SEND] = v }
    }

    suspend fun setControlSpeed(v: ControlSpeed) {
        store.edit { it[CONTROL_SPEED] = v.name }
    }

    suspend fun setQuietHours(v: QuietHours) {
        store.edit {
            it[QUIET_ON] = v.on
            it[QUIET_START] = v.startMin.coerceIn(0, DAY_MINUTES - 1)
            it[QUIET_END] = v.endMin.coerceIn(0, DAY_MINUTES - 1)
        }
    }

    suspend fun setFontSize(v: FontSize) {
        store.edit { it[FONT_SIZE] = v.name }
    }

    suspend fun setScreenContent(v: ScreenContent) {
        store.edit { it[SCREEN_CONTENT] = v.name }
    }

    suspend fun setLiveTaskMode(v: LiveTaskMode) {
        store.edit { it[LIVE_TASK_MODE] = v.name }
    }

    suspend fun setLiveModel(v: String) {
        val cleaned = v.trim()
        if (cleaned.isNotEmpty()) store.edit { it[LIVE_MODEL] = cleaned }
    }

    suspend fun setLiveVoice(v: String) {
        val cleaned = v.trim()
        if (cleaned.isNotEmpty()) store.edit { it[LIVE_VOICE] = cleaned }
    }

    // Keystore AES-GCM is a Binder call (keystore2 / StrongBox): never on the caller's thread, which may be Main.
    private suspend fun openSecret(sealed: String): String? = withContext(Dispatchers.IO) { secrets.open(sealed) }

    private suspend fun sealSecret(plain: String): String = withContext(Dispatchers.IO) { secrets.seal(plain) }

    companion object {
        const val DEFAULT_MODEL = "gpt-6.2-sol"
        const val DEFAULT_FAST_MODE = true
        /** The quick model for the helper, with a large quota. */
        const val HELPER_MODEL = "gpt-6-luna"
        /** Sign in with ChatGPT plan usage: the sign-in, each account's registration and this install's host id. */
        const val KEY_PLAN_TOKENS = "chatgpt_plan_tokens"
        const val KEY_PLAN_REGISTRATIONS = "chatgpt_plan_registrations"
        /** The one client id per install of earlier builds; becomes a registration when next read. */
        const val KEY_PLAN_CLIENT = "chatgpt_plan_client"
        const val KEY_PLAN_HOST = "chatgpt_plan_host"

        /** The older ChatGPT sign-in's tokens and the removed providers' API keys and connectors; see [dropRetiredSecrets]. */
        private val RETIRED_SECRETS = listOf(
            stringPreferencesKey("secret_chatgpt_tokens"),
            // The OpenAI API key: in plaintext in the oldest versions, encrypted after.
            stringPreferencesKey("api_key"),
            secretKey("api_key"),
            secretKey("claude_api_key"),
            secretKey("xai_api_key"),
            secretKey("compatible_api_key"),
            secretKey("mcp_servers"),
            secretKey("google_connector"),
        )
        /** The usage limit's alert and fast-mode cut switches, the removed features' and providers' choices; see [dropRetiredPrefs]. */
        private val RETIRED_PREFS = listOf(
            booleanPreferencesKey("usage_alert_80"),
            booleanPreferencesKey("usage_auto_fast_off"),
            stringPreferencesKey("today_layout"),
            booleanPreferencesKey("routine_light_model"),
            booleanPreferencesKey("understand_notifications"),
            booleanPreferencesKey("understand_notice_shown"),
            stringPreferencesKey("assist_action"),
            intPreferencesKey("summary_minute"),
            stringPreferencesKey("unfolded_layout"),
            stringPreferencesKey("voice_language"),
            intPreferencesKey("dictation_wait_seconds"),
            booleanPreferencesKey("read_aloud"),
        ) + listOf(
            "compatible_base_url", "model_claude", "model_grok", "model_compatible",
            "auto_model_api_key", "auto_model_claude", "auto_model_grok", "auto_model_compatible",
            "auto_light_model_api_key", "auto_light_model_claude",
        ).map { stringPreferencesKey(it) }
        private val NOTIF_ASKED = booleanPreferencesKey("notifications_asked")
        private val PLAN_WELCOME = booleanPreferencesKey("plan_welcome_shown")
        private val PLAN_PAUSED_UNTIL = longPreferencesKey("plan_paused_until")
        private val AUTH_MODE = stringPreferencesKey("auth_mode")
        private val FAST_MODE = booleanPreferencesKey("fast_mode")
        private val REASONING = stringPreferencesKey("reasoning_effort")
        private val THEME = stringPreferencesKey("theme_mode")
        private val WEB_SEARCH = booleanPreferencesKey("web_search")
        private val HELPER = booleanPreferencesKey("helper_model")
        private val MEMORY_ON = booleanPreferencesKey("memory_enabled")
        private val AUTO_REMEMBER = booleanPreferencesKey("auto_remember")
        private val CALL_NAME = stringPreferencesKey("call_name")
        private val POLITE = booleanPreferencesKey("polite")
        private val ANSWER_LENGTH = stringPreferencesKey("answer_length")
        private val ABOUT_ME = stringPreferencesKey("about_me")

        /** "대화 기록 보관" choices in days; 0 = forever. */
        val RETENTION_OPTIONS = listOf(30, 90, 365, 0)

        const val DAY_MINUTES = 24 * 60

        private val RETENTION = intPreferencesKey("retention_days")
        private val CONFIRM_SEND = booleanPreferencesKey("confirm_send")
        private val RISK_JUDGE = booleanPreferencesKey("risk_judge")
        private val CONTROL_SPEED = stringPreferencesKey("control_speed")
        private val QUIET_ON = booleanPreferencesKey("quiet_on")
        private val QUIET_START = intPreferencesKey("quiet_start")
        private val QUIET_END = intPreferencesKey("quiet_end")
        private val FONT_SIZE = stringPreferencesKey("font_size")
        private val SCREEN_CONTENT = stringPreferencesKey("screen_content")
        const val CURRENT_CLEANUP_VERSION = 1

        private val CLEANUP_VERSION = intPreferencesKey("cleanup_version")
        private val LIVE_TASK_MODE = stringPreferencesKey("live_task_mode")
        private val LIVE_MODEL = stringPreferencesKey("live_model")
        private val LIVE_VOICE = stringPreferencesKey("live_voice")

        private inline fun <reified E : Enum<E>> enumOf(name: String?, default: E): E =
            name?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: default

        private fun secretKey(name: String) = stringPreferencesKey("secret_$name")
    }
}
