package com.deep.dive.agent

import com.deep.dive.chat.PlanItem
import com.deep.dive.chat.PlanRevision
import com.deep.dive.chat.PlanStatus
import com.deep.dive.model.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * update_plan: the agent's own checklist for a long task. The model writes the steps and marks them as it goes;
 * the plan stays in its context as a tool result (screens are cut to digests, this is not), so a 50-step task
 * keeps its goal and progress in view. The step being worked on shows in the progress lines.
 */
internal class PlanModule : ToolModule {
    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            NAME,
            "Write or update your plan for a task with several steps: the whole list each time, in order, each with " +
                "its status. Mark exactly one step in_progress while working and the finished ones done. Use it at the " +
                "start of a longer task and whenever a step is done or the plan changes. Call it in the same response " +
                "as your next action (both run), never in a response of its own; do not update it just to mark the last " +
                "step done before finish.",
            schema(
                listOf("steps"),
                mapOf(
                    "steps" to arr(
                        obj(
                            "text" to str("The step, short (what to do or check)."),
                            "status" to enumProp("Where the step stands.", PlanStatus.entries.map { it.wire }),
                            required = listOf("text", "status"),
                        ),
                    ),
                ),
            ),
        ),
    )

    /** The model's own words. */
    override val userText: Set<String> = setOf(NAME)

    override suspend fun run(name: String, args: JsonObject, context: ToolContext): ToolResult {
        val steps = items(args)
        if (steps.isEmpty()) return ToolResult("ERROR: steps required", null, null, null, fact = ActionFact.Failed)
        val done = steps.count { it.status == PlanStatus.DONE }
        val lines = steps.joinToString("\n") { "${it.status.mark} ${it.text}" }
        val revision = PlanRevision(steps.map { it.copy(text = it.text.lineSequence().joinToString(" ", transform = String::trim).trim()) })
        return ToolResult("OK: plan updated ($done/${steps.size} done)\n$lines", null, null, null,
            plan = revision)
    }

    companion object {
        const val NAME = "update_plan"

        private fun items(args: JsonObject): List<PlanItem> = (args["steps"] as? JsonArray)?.mapNotNull { entry ->
            val step = entry as? JsonObject ?: return@mapNotNull null
            val text = (step["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            val status = (step["status"] as? JsonPrimitive)?.content
            PlanItem(text, PlanStatus.entries.firstOrNull { it.wire == status } ?: PlanStatus.PENDING)
        }.orEmpty()
    }
}
