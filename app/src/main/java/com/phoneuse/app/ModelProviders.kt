package com.phoneuse.app

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.phoneuse.i18n.tr
import com.phoneuse.model.ChatCompletionsClient

/** What each [AuthMode] (the model provider) brings: where its key and chosen model are kept, its model ids. */
object ModelProviders {
    const val KEY_GEMINI = "gemini_api_key"

    /** The fallback until the user picks from Gemini's own list. */
    const val GEMINI_DEFAULT = "gemini-flash-latest"

    const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai/"

    /** The Chat Completions backend of Gemini; null for the ChatGPT plan. */
    fun endpoint(mode: AuthMode): ChatCompletionsClient.Endpoint? = when (mode) {
        AuthMode.GEMINI -> ChatCompletionsClient.Endpoint(GEMINI_BASE_URL, tr("Check your Gemini API key", "Gemini API 키를 확인해 주세요"))
        AuthMode.CHATGPT -> null
    }

    /** The encrypted secret that holds this provider's API key; null for the ChatGPT sign-in. */
    fun secretName(mode: AuthMode): String? = when (mode) {
        AuthMode.CHATGPT -> null
        AuthMode.GEMINI -> KEY_GEMINI
    }

    /** Each provider keeps its own chosen model. */
    fun modelPref(mode: AuthMode): Preferences.Key<String> = when (mode) {
        AuthMode.CHATGPT -> MODEL_OPENAI
        AuthMode.GEMINI -> MODEL_GEMINI
    }

    fun defaultModel(mode: AuthMode): String = when (mode) {
        AuthMode.CHATGPT -> SettingsStore.DEFAULT_MODEL
        AuthMode.GEMINI -> GEMINI_DEFAULT
    }

    /** [defaultModel], or the newer one of its family the provider's own list showed last (see [ModelUpgrade]). */
    fun defaultModel(prefs: Preferences, mode: AuthMode): String =
        prefs[autoPref(mode)]?.takeIf { upgradesFrom(defaultModel(mode), it) } ?: defaultModel(mode)

    /** The quick model for the helper, routines and side calls; null = the chosen model (no reliable light id). */
    fun lightModel(mode: AuthMode): String? = when (mode) {
        AuthMode.CHATGPT -> SettingsStore.ROUTINE_LIGHT_MODEL
        AuthMode.GEMINI -> null
    }

    /** [lightModel], or the newer one of its family the provider's own list showed last. */
    fun lightModel(prefs: Preferences, mode: AuthMode): String? =
        lightModel(mode)?.let { base -> prefs[autoLightPref(mode)]?.takeIf { upgradesFrom(base, it) } ?: base }

    /**
     * A saved upgrade counts only while it is a newer model of [base]'s family: when a new version moves the default
     * to another family (Terra to Sol), an upgrade an older version saved for the old one is left behind.
     */
    private fun upgradesFrom(base: String, saved: String): Boolean =
        saved.isNotBlank() && ModelUpgrade.newest(base, listOf(saved)) == saved

    /** The newest default and light model [listed] holds for [mode]; null where nothing is newer than the built-in. */
    fun upgrades(mode: AuthMode, listed: List<String>): Pair<String?, String?> =
        ModelUpgrade.newest(defaultModel(mode), listed) to lightModel(mode)?.let { ModelUpgrade.newest(it, listed) }

    /** Ids offered before (and beside) the provider's own list. */
    fun presets(mode: AuthMode): List<String> = when (mode) {
        AuthMode.CHATGPT -> MODEL_PRESETS
        AuthMode.GEMINI -> emptyList()
    }

    /** Fast mode is OpenAI's priority tier: the ChatGPT plan can ask for it, Gemini has none. */
    fun supportsFast(mode: AuthMode): Boolean = mode == AuthMode.CHATGPT

    /** Hosted web search is OpenAI's. */
    fun supportsWebSearch(mode: AuthMode): Boolean = mode == AuthMode.CHATGPT

    fun chosenModel(prefs: Preferences, mode: AuthMode): String =
        prefs[modelPref(mode)]?.takeIf { it.isNotBlank() } ?: defaultModel(prefs, mode)

    fun routineModel(prefs: Preferences, mode: AuthMode, light: Boolean): String =
        if (light) lightModel(prefs, mode) ?: chosenModel(prefs, mode) else chosenModel(prefs, mode)

    /** What the Gemini key field shows while empty: the start every key has. */
    const val GEMINI_KEY_HINT = "AIza…"

    fun label(mode: AuthMode): String = when (mode) {
        AuthMode.CHATGPT -> tr("ChatGPT subscription", "ChatGPT 구독")
        AuthMode.GEMINI -> "Gemini"
    }

    /**
     * The model ids [mode]'s own models endpoint lists for [apiKey], chat models only. Throws on a bad key or a
     * network error.
     */
    suspend fun listModels(mode: AuthMode, apiKey: String, http: okhttp3.OkHttpClient): List<String> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            when (mode) {
                AuthMode.GEMINI -> ChatCompletionsClient.listModels(endpoint(mode)!!, apiKey, http).filter(::chatCapable)
                // [apiKey] is the plan sign-in's access token: the account's own catalog, in the server's order.
                AuthMode.CHATGPT -> com.phoneuse.auth.PlanModels.list(http, apiKey)
            }
        }

    /** Model ids a provider's list holds that cannot drive the agent (embeddings, image and speech models). */
    fun chatCapable(id: String): Boolean {
        val lower = id.lowercase()
        return NOT_CHAT.none { it in lower }
    }

    private val NOT_CHAT = listOf("embedding", "imagen", "-image", "veo", "tts", "aqa", "audio", "live", "lyria", "robotics")

    private val MODEL_OPENAI = stringPreferencesKey("model")
    private val MODEL_GEMINI = stringPreferencesKey("model_gemini")

    /** Where the newer default and light model found in [mode]'s own list are kept. */
    fun autoPref(mode: AuthMode): Preferences.Key<String> = stringPreferencesKey("auto_model_" + mode.name.lowercase())
    fun autoLightPref(mode: AuthMode): Preferences.Key<String> = stringPreferencesKey("auto_light_model_" + mode.name.lowercase())
}
