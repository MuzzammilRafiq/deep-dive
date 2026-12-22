package com.deep.dive.agent

import com.deep.dive.model.ToolSpec
import kotlinx.serialization.json.JsonObject

/**
 * note_outcome: the one place the model can say what it saw after an action whose outcome the app could not
 * confirm. The loop reads the sentence from the call itself ([StepObservations.accept]) and the chat shows it as
 * the model's own. Running the call does nothing, so it cannot change what happens on the phone.
 */
internal class StepNoteModule : ToolModule {
    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            NAME,
            "Optional note for the user on what the previous action did. Use it only when the app gives a " +
                "previous action observation ref and the returned screen clearly shows the outcome: one short plain " +
                "sentence in the user's language, stating only what is visible. No private values, typed text or " +
                "quoted screen content. Send it only with your next tool call, before it in the same response " +
                "(both run). With no other call to make, skip it.",
            schema(
                listOf("ref", "text"),
                mapOf("ref" to str("The ref the app gave this turn."), "text" to str()),
            ),
        ),
    )

    /** The answer is the app's own fixed text. */
    override val userText: Set<String> = setOf(NAME)

    override suspend fun run(name: String, args: JsonObject, context: ToolContext): ToolResult =
        ToolResult("OK", null, null, null)

    companion object {
        const val NAME = "note_outcome"
    }
}
