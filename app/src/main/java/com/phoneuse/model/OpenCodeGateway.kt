package com.phoneuse.model

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/**
 * OpenCode's Go and Zen gateways answer `400 MissingSessionID` to a chat request that carries no
 * `x-opencode-session` header, so entering one of them as an OpenAI-compatible server failed on every message
 * (https://opencode.ai/docs/console/go/#where-can-i-use-it). The value only has to stay the same for a
 * conversation: the gateway routes that conversation's turns to one node and reuses their prompt cache.
 */
internal object OpenCodeGateway {
    /**
     * The `x-opencode-session` value for a request to [baseUrl], or null for every other server. [conversation] is
     * the run's conversation id, already one per conversation; a call of its own (a sub-call) gets an id of its own.
     */
    fun sessionId(baseUrl: String, conversation: String?): String? {
        val host = baseUrl.toHttpUrlOrNull()?.host ?: return null
        if (host != HOST && !host.endsWith(".$HOST")) return null
        return conversation ?: "phoneuse-" + UUID.randomUUID()
    }

    private const val HOST = "opencode.ai"
}
