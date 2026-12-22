package com.deep.dive.app

import com.deep.dive.auth.SettingsPlanStore
import com.deep.dive.model.ChatCompletionsClient
import com.deep.dive.model.LoggedModelClient
import com.deep.dive.model.ModelAuth
import com.deep.dive.model.ModelClient
import com.deep.dive.model.ModelOptions
import com.deep.dive.model.OpenAiResponsesClient
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient

/** Where a run's model calls go, as the settings say (see [AgentRunner.resolveBackend]); [client] builds one. */
sealed interface ModelBackend {
    val mode: AuthMode

    /** A client for [options]. */
    fun client(options: ModelOptions, http: OkHttpClient): ModelClient

    /** The quick model for side calls (helper, suggestions, briefs); null = this provider has none, use the chosen one. */
    val lightModel: String?

    /** The ChatGPT plan, through the Responses API. */
    class OpenAi(
        val auth: ModelAuth,
        override val lightModel: String? = ModelProviders.lightModel(AuthMode.CHATGPT),
    ) : ModelBackend {
        override val mode get() = AuthMode.CHATGPT

        override fun client(options: ModelOptions, http: OkHttpClient): ModelClient =
            LoggedModelClient(OpenAiResponsesClient(auth, options, http), options)
    }

    /** Gemini, through its Chat Completions endpoint. */
    class Chat(private val endpoint: ChatCompletionsClient.Endpoint, private val apiKey: String) : ModelBackend {
        override val mode get() = AuthMode.GEMINI
        override val lightModel: String? get() = null

        // Fast mode and hosted web search are OpenAI's.
        override fun client(options: ModelOptions, http: OkHttpClient): ModelClient =
            options.copy(fast = false, webSearch = false).let { LoggedModelClient(ChatCompletionsClient(endpoint, apiKey, it, http), it) }
    }
}

/**
 * The provider and sign-in these settings choose, or null when it has nothing configured (signed out, no key).
 * [planAuth] is the caller's one plan sign-in.
 */
internal suspend fun SettingsStore.chosenBackend(planAuth: ModelAuth): ModelBackend? = when (val mode = authMode.first()) {
    AuthMode.CHATGPT -> if (SettingsPlanStore(this).load() != null) ModelBackend.OpenAi(planAuth, lightModel.first()) else null
    AuthMode.GEMINI -> providerKey(mode).first().takeIf { it.isNotBlank() }?.let { key ->
        ModelBackend.Chat(ModelProviders.endpoint(mode)!!, key)
    }
}
