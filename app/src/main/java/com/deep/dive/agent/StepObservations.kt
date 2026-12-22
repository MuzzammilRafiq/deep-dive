package com.deep.dive.agent

import com.deep.dive.model.InputItem.FunctionCall
import com.deep.dive.screen.CompressedScreen
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One model's opportunity to describe the screen returned by a specific action in this run. */
internal class StepObservations(private var enabled: Boolean, private val fromHelper: Boolean = false) {
    private data class Pending(
        val id: Int, val source: String, val screen: CompressedScreen, val ref: String, val treeOnly: Boolean,
        val targetLabel: String?,
    )
    private var pending: Pending? = null
    val targetLabel: String? get() = pending?.targetLabel

    val reminder: String?
        get() = pending?.let {
            val basis = if (it.treeOnly) "Use only the latest screen text. Ignore images from earlier screens.\n" else ""
            // The pairing is said here as well as in the tool's description: a note sent alone costs a model call.
            "You may send ${StepNoteModule.NAME} with your next call, never alone, about the screen after " +
                "${it.source} call.\n" + basis + "Previous action observation ref: ${it.ref}"
        }

    /** Only the executor's eligible action results should open an observation. */
    fun open(stepId: Int, toolName: String, screen: CompressedScreen, treeOnly: Boolean = false, targetLabel: String? = null): String? {
        // Only fixed tool names belong in app instructions. The screen, arguments and provider call IDs are data.
        if (toolName !in ToolExecutor.DEVICE_TOOLS) {
            clear()
            return null
        }
        val source = if (fromHelper) "the helper's $toolName" else "your $toolName"
        return issue(stepId, source, screen, treeOnly, targetLabel)
    }

    private fun issue(stepId: Int, source: String, screen: CompressedScreen, treeOnly: Boolean, targetLabel: String?): String? {
        pending = if (!enabled || screen.captureBlocked || (treeOnly && screen.elements.values.none { it.visibleToUser })) {
            null
        } else {
            Pending(stepId, source, screen, UUID.randomUUID().toString(), treeOnly, targetLabel)
        }
        return pending?.ref
    }

    fun clear() {
        pending = null
    }

    /** A speculative turn was discarded. Only the new screen may now be described. */
    fun refresh(screen: CompressedScreen?, treeOnly: Boolean = true) {
        val last = pending ?: return
        if (screen == null) clear() else issue(last.id, last.source, screen, treeOnly = treeOnly, targetLabel = last.targetLabel)
    }

    /** Relinquish this owner's reference when returning control. A different screen cannot speak for it. */
    fun transferTo(other: StepObservations, screen: CompressedScreen?): Boolean {
        val last = pending ?: return false
        clear()
        if (other.pending != null || last.screen !== screen) return false
        return other.issue(last.id, last.source, last.screen, treeOnly = true, targetLabel = last.targetLabel) != null
    }

    /**
     * Examine just the calls the loop accepted from the next ordinary turn, once per accepted turn. [text] is what
     * that response said beside its calls.
     */
    fun accept(calls: List<FunctionCall>, text: String? = null): Pair<Int, String>? {
        // A response holding the note and nothing else was spent on it and cost a model call, so this run stops
        // asking for one. A note beside text is not that: the response also spoke to the user.
        if (text.isNullOrBlank() && calls.isNotEmpty() && calls.all { it.name == StepNoteModule.NAME }) enabled = false
        val last = pending ?: return null
        clear()
        var observation: String? = null
        for (call in calls) {
            if (call.name != StepNoteModule.NAME) continue
            val args = arguments(call) ?: return null
            if (args.keys != observationFields || args.string("ref") != last.ref) return null
            val text = args.string("text") ?: return null
            if (text.isBlank() || text.length > MAX_LENGTH) return null
            if (text.any { it.isISOControl() || it.category in forbiddenCategories }) return null
            val sentence = text.trim()
            if (observation != null && observation != sentence) return null
            observation = sentence
        }
        return observation?.let { last.id to it }
    }

    companion object {
        private const val MAX_LENGTH = 240
        private val observationFields = setOf("ref", "text")
        private val forbiddenCategories = setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)

        private fun arguments(call: FunctionCall): JsonObject? = try {
            Json.parseToJsonElement(call.argumentsJson) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
