package com.phoneuse.log

import java.util.concurrent.ConcurrentHashMap

/**
 * Masks credentials in the verbose log: every secret the app has opened or sealed in this process ([hide], called by
 * the Keystore box), plus anything shaped like a token or a key. It cannot know what is private on a screen, so a log
 * still has to be looked through before it is shared.
 */
object LogRedact {
    const val MASK = "***"
    private const val MIN_SECRET = 8

    /** A secret may be a JSON bundle (a sign-in): its long values are secrets of their own. */
    private val QUOTED = Regex("\"([^\"\\s]{16,})\"")

    private val secrets: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Values to leave whole groups of: the first group stays, the rest is masked. */
    private val NAMED = listOf(
        Regex("""(?i)(\b(?:bearer|basic)\s+)[A-Za-z0-9._~+/=-]{8,}"""),
        Regex("""(?i)([?&](?:key|api_key|access_token|refresh_token|id_token|token|client_secret|code|code_verifier|state)=)[^&\s"'<>]+"""),
        Regex("""(?i)("(?:access_token|refresh_token|id_token|client_secret|api_key|apikey|authorization|password|passwd|code_verifier|encrypted_content|thought_signature)"\s*:\s*")(?:[^"\\]|\\.)*"""),
    )
    private val SHAPES = listOf(
        Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]*"""),
        Regex("""\b(?:sk|rk|pk|gsk|xai|hf|ghp|github_pat)[-_][A-Za-z0-9_-]{16,}"""),
        Regex("""\bAIza[0-9A-Za-z_-]{20,}"""),
        Regex("""\bAQ\.[0-9A-Za-z_-]{20,}"""),
        Regex("""\bya29\.[0-9A-Za-z._-]{16,}"""),
    )

    fun hide(secret: String) {
        val value = secret.trim()
        if (value.startsWith("{") || value.startsWith("[")) {
            QUOTED.findAll(value).forEach { secrets += it.groupValues[1] }
        } else if (value.length >= MIN_SECRET) {
            secrets += value
        }
    }

    fun clean(text: String): String {
        var out = text
        for (secret in secrets) if (secret in out) out = out.replace(secret, MASK)
        for (r in NAMED) out = r.replace(out) { it.groupValues[1] + MASK }
        for (r in SHAPES) out = r.replace(out, MASK)
        return out
    }
}
