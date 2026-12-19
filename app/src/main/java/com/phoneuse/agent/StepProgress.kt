package com.phoneuse.agent

import com.phoneuse.i18n.tr
import com.phoneuse.model.InputItem

/** Main and helper actions share row IDs. Only the main model is sent a reference. */
internal class StepProgress(private val emit: suspend (AgentEvent) -> Unit) {
    private var nextId = 1
    private var previousTap: Any? = null

    suspend fun start(description: String, call: InputItem.FunctionCall? = null): Int {
        val id = nextId++
        emit(AgentEvent.Acting(description, id, call?.let { com.phoneuse.chat.toolSummary(it.name, it.argumentsJson) }))
        return id
    }

    /** Publish what is already known while a tool may still be waiting for a screen or a readback. */
    suspend fun recordFact(id: Int?, fact: ActionFact) {
        if (id != null) emit(detail(id, fact))
    }

    suspend fun complete(id: Int?, toolName: String, result: ToolResult, observations: StepObservations, imageSent: Boolean = result.screenshot != null) {
        val fact = result.fact
        if (id != null) emit(detail(id, fact))
        if (result.screen != null || result.deviceTool) {
            observations.clear()
            if (fact !== ActionFact.Read && fact !== ActionFact.Waited) previousTap = fact.repeatKey
        }
        val screen = result.screen
        if (id != null && fact.canObserve && screen != null) {
            observations.open(id, toolName, screen, treeOnly = !imageSent,
                targetLabel = (fact as? ActionFact.Dispatched)?.helperTargetLabel)
        }
    }

    private fun detail(id: Int, fact: ActionFact): AgentEvent.StepDetail {
        val direct = if (fact.repeatKey != null && fact.repeatKey == previousTap) fact.detail() + " " + tr(
            "OpenPhoneUse tried the same control again.", "OpenPhoneUse가 같은 항목을 다시 조작했어요.",
        ) else fact.detail()
        return AgentEvent.StepDetail(id, direct, fact.uncertain)
    }

    /** [said] is the text of the response the [calls] came in. */
    suspend fun accept(observations: StepObservations, calls: List<InputItem.FunctionCall>, said: String?) {
        observations.accept(calls, said)?.let { (id, text) -> emit(AgentEvent.StepObserved(id, text)) }
    }
}

/** Keep the one-turn reference out of later model inputs and ordinary chat messages. */
internal fun StepObservations.requestInput(input: List<InputItem>): List<InputItem> =
    reminder?.let { input + InputItem.DeveloperText(it) } ?: input
