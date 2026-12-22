package com.deep.dive.agent

import com.deep.dive.model.ToolSpec
import kotlinx.serialization.json.JsonObject

/** finish: what the user hears or reads at the end of a run. */
internal class ReplyModule : ToolModule {
    override val specs: List<ToolSpec> get() = SPECS

    /** The model's own reply, not text from outside. */
    override val userText: Set<String> get() = USER_TEXT

    override suspend fun run(name: String, args: JsonObject, context: ToolContext): ToolResult = when (name) {
        "finish" -> ToolResult("OK", null, null, args.requireStr("summary"), finishedOk = args.bool("success") != false)
        else -> ToolResult("ERROR: unknown tool $name", null, null, null)
    }

    private companion object {
        private val USER_TEXT = setOf("finish")

        val SPECS: List<ToolSpec> = listOf(
            ToolSpec(
                "finish",
                "End the task. The summary is the reply the user reads, so it must be a complete answer, not just 'done'.",
                schema(
                    required = listOf("summary"),
                    props = mapOf(
                        "summary" to prop(
                            "string",
                            "The reply to the user, in their language, in concise plain text (no Markdown tables, " +
                                "headings, or formatting; keep under ~1,000 chars for the voice assistant): lead with " +
                                "the result and key values, then only concrete details, what changed, or next steps. " +
                                "No list of screens visited, no generic advice or filler. If it failed, why and what " +
                                "they can do instead.",
                        ),
                        "success" to prop("boolean", "False when the task could not be done (default true)."),
                    ),
                ),
            ),
        )
    }
}
