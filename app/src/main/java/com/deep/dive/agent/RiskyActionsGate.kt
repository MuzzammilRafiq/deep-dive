package com.deep.dive.agent

import com.deep.dive.risk.RiskCategory
import com.deep.dive.risk.RiskGuard

/**
 * [inner], asked only about what cannot be taken back: a payment, a deletion for good, and a message or post while
 * [askBeforeSending] (Settings) is on. Everything else a [ToolExecutor] wants confirmed goes ahead without a card.
 * The same for both ways of working in a call. Questions and hand-offs always reach the user.
 */
class RiskyActionsGate(
    private val inner: UserGate,
    /** Read at each confirmation, so that the switch counts at once. */
    private val askBeforeSending: suspend () -> Boolean,
) : UserGate {
    override suspend fun confirm(category: RiskCategory, summary: String): Boolean = when (category) {
        RiskCategory.MONEY -> inner.confirm(category, summary)
        // The app's own trash gives files back, whatever they are called.
        RiskCategory.DELETE ->
            FileModule.parseTrash(summary) != null || RiskGuard.recoverable(summary) || inner.confirm(category, summary)
        RiskCategory.SEND -> !askBeforeSending() || inner.confirm(category, summary)
        RiskCategory.SECURITY, RiskCategory.CHANGE -> true
    }

    override suspend fun ask(question: String, options: List<String>): String = inner.ask(question, options)

    override suspend fun handToUser(reason: String) = inner.handToUser(reason)
}
