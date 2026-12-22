package com.deep.dive.agent

import com.deep.dive.log.msSince
import com.deep.dive.log.AppLog
import com.deep.dive.risk.RiskCategory

interface UserGate {
    suspend fun confirm(category: RiskCategory, summary: String): Boolean
    suspend fun ask(question: String, options: List<String>): String

    /** Returns once the user presses the done button. */
    suspend fun handToUser(reason: String)
}

/** [inner] with every card in the verbose log: what it asked, what came back and how long that took. */
class LoggedUserGate(private val inner: UserGate) : UserGate {
    private suspend fun <T> logged(what: String, block: suspend () -> T): T {
        AppLog.i("ask") { what }
        val start = System.nanoTime()
        return try {
            block().also { AppLog.i("ask") { "answered after ${msSince(start)} ms: ${if (it == Unit) "done" else it.toString()}" } }
        } catch (e: Exception) {
            AppLog.w("ask") { "no answer after ${msSince(start)} ms: $e" }
            throw e
        }
    }

    override suspend fun confirm(category: RiskCategory, summary: String): Boolean =
        logged("may I ($category): $summary") { inner.confirm(category, summary) }

    override suspend fun ask(question: String, options: List<String>): String =
        logged("question: $question" + if (options.isEmpty()) "" else "\n" + options.joinToString("\n")) { inner.ask(question, options) }

    override suspend fun handToUser(reason: String) = logged("over to the user: $reason") { inner.handToUser(reason) }
}
