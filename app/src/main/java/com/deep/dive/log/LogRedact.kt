package com.deep.dive.log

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
    private val NAMED_AUTH = Regex("""(?i)(\b(?:bearer|basic)\s+)[A-Za-z0-9._~+/=-]{8,}""")
    private val NAMED_QUERY = Regex("""(?i)([?&](?:key|api_key|access_token|refresh_token|id_token|id_token_hint|login_hint|token|client_secret|code|code_verifier|code_challenge|state|nonce)=)[^&\s"'<>]+""")
    private val NAMED_JSON = Regex("""(?i)("(?:access_token|accessToken|refresh_token|refreshToken|id_token|idToken|client_secret|clientSecret|api_key|apikey|authorization|password|passwd|code_verifier|encrypted_content|thought_signature|thoughtSignature)"\s*:\s*")[^"\\]*(?:\\.[^"\\]*)*""")

    /** Combined credential-shape detector (single pass instead of 5 separate regex scans). */
    private val SHAPES = Regex(
        """\b(?:eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]*|(?:sk|rk|pk|gsk|xai|hf|ghp|github_pat)[-_][A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|AQ\.[0-9A-Za-z_-]{20,}|ya29\.[0-9A-Za-z._-]{16,})""",
    )
    private const val MIN_AUTH_LEN = 14
    private const val MIN_SHAPE_LEN = 19

    fun hide(secret: String) {
        val value = secret.trim()
        if (value.startsWith("{") || value.startsWith("[")) {
            QUOTED.findAll(value).forEach { match ->
                val v = match.groupValues[1]
                if (!v.startsWith("http://") && !v.startsWith("https://")) secrets += v
            }
        } else if (value.length >= MIN_SECRET) {
            secrets += value
        }
    }

    /** Clears remembered in-memory secrets after sign-out or full wipe. */
    fun clear() {
        secrets.clear()
    }

    fun clean(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        if (secrets.isNotEmpty()) {
            for (secret in secrets) if (secret in out) out = out.replace(secret, MASK)
        }
        if (out.length >= MIN_AUTH_LEN && (out.contains("bearer", ignoreCase = true) || out.contains("basic", ignoreCase = true))) {
            out = NAMED_AUTH.replace(out) { it.groupValues[1] + MASK }
        }
        if ('=' in out && ('?' in out || '&' in out)) {
            out = NAMED_QUERY.replace(out) { it.groupValues[1] + MASK }
        }
        if (':' in out && '"' in out) {
            out = NAMED_JSON.replace(out) { it.groupValues[1] + MASK }
        }
        if (out.length >= MIN_SHAPE_LEN) {
            out = SHAPES.replace(out, MASK)
        }
        return out
    }
}
