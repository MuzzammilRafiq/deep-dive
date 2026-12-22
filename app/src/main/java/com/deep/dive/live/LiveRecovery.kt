package com.deep.dive.live

import kotlinx.serialization.json.JsonPrimitive

/**
 * When to dial again after a call's connection broke. A phone that goes from Wi-Fi to mobile data needs a moment, so
 * the waits grow; a connection that held for [STABLE_MS] starts them over, one that breaks at once does not.
 */
internal class RetrySchedule(private val waits: List<Long> = listOf(300, 1_000, 2_500, 5_000, 8_000)) {
    private var tries = 0
    private var upSince = 0L

    fun connected(now: Long) {
        upSince = now
    }

    /** How long to wait before the next attempt; null when it is time to give up. */
    fun next(now: Long): Long? {
        if (upSince > 0 && now - upSince >= STABLE_MS) tries = 0
        upSince = 0
        return waits.getOrNull(tries++)
    }

    companion object {
        const val STABLE_MS = 10_000L
    }
}

/**
 * What the user asked for and what was done for it, until Gemini has answered. A connection that breaks in between
 * takes both with it: a resumed session is older than the request, and a tap whose result never arrived would be
 * made twice.
 */
internal class OpenRequest {
    private var words = ""
    private val steps = ArrayDeque<String>()
    private var at = 0L

    /** A piece of what the user says; pieces come with their own spaces. */
    fun heard(text: String, now: Long) {
        words = (words + text).takeLast(MAX_WORDS)
        at = now
    }

    fun did(step: String, now: Long) {
        steps += step
        if (steps.size > MAX_STEPS) steps.removeFirst()
        at = now
    }

    fun done() {
        words = ""
        steps.clear()
    }

    /** For a session that missed it; null when nothing is open, or it is so old that the user has moved on. */
    fun note(now: Long, direct: Boolean): String? {
        if ((words.isBlank() && steps.isEmpty()) || now - at > MAX_AGE_MS) return null
        return buildString {
            append("[app] The connection broke and is back; you may have missed this.")
            if (words.isNotBlank()) {
                append(" The user's request, not answered yet: \"").append(words.trim()).append("\".")
            }
            if (steps.isNotEmpty()) {
                append(" Already done on the phone for it, do not repeat: ").append(steps.joinToString("; ")).append('.')
            }
            append(if (direct) " Call get_screen, then do only what is left. If nothing is, say what was done." else " Take care of it now.")
        }
    }

    companion object {
        const val MAX_AGE_MS = 60_000L
        private const val MAX_WORDS = 600
        private const val MAX_STEPS = 12
    }
}

/**
 * One completed step for [OpenRequest]: what Gemini called and how it went.
 * Null for read-only calls or outcomes where nothing actually ran on the phone (error, stopped, cancelled, pending approval).
 */
internal fun stepNote(call: LiveToolCall, outcome: DirectToolOutcome): String? {
    if (call.name in LOOKS) return null
    if ("error" in outcome.responseJson) return null
    val status = (outcome.responseJson["status"] as? JsonPrimitive)?.content
    if (status == "needs_approval" || status == "still waiting for approval") return null
    val result = (outcome.responseJson["result"] as? JsonPrimitive)?.content
    if (result != null && (result.startsWith("STOPPED") || result.startsWith("CANCELLED"))) return null
    return "${call.name} ${clip(call.args.toString(), 160)} → ${clip(result ?: status ?: "sent", 100)}"
}

private val LOOKS = setOf("get_screen", "list_apps", "wait")

/** Tokens Gemini reported over the last minute, against the free tier's limit of 65K a minute. */
internal class TokenMinute {
    private val spent = ArrayDeque<Pair<Long, Int>>()

    fun add(now: Long, tokens: Int): Int {
        if (tokens > 0) spent += now to tokens
        return recent(now)
    }

    fun recent(now: Long): Int {
        while (spent.isNotEmpty() && now - spent.first().first >= 60_000) spent.removeFirst()
        return spent.sumOf { it.second }
    }
}
