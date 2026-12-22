package com.deep.dive.app

import com.deep.dive.agent.UserGate
import com.deep.dive.risk.RiskCategory

/** Sends each request to the overlay while it is up, and to [ChatUserGate] otherwise. */
class RoutingUserGate(
    private val overlay: UserGate,
    private val chat: UserGate,
    private val overlayActive: () -> Boolean,
    private val activeOverlayGate: (() -> UserGate?)?,
) : UserGate {
    constructor(overlay: UserGate, chat: UserGate, overlayActive: () -> Boolean) :
        this(overlay, chat, overlayActive, null)
    private fun target(): UserGate = activeOverlayGate?.invoke() ?: if (overlayActive()) overlay else chat

    override suspend fun confirm(category: RiskCategory, summary: String): Boolean = target().confirm(category, summary)

    override suspend fun ask(question: String, options: List<String>): String = target().ask(question, options)

    override suspend fun handToUser(reason: String) = target().handToUser(reason)
}
