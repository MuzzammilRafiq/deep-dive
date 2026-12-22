package com.deep.dive.agent

import com.deep.dive.model.ModelOptions

/** An ordered read from any app, requested through Live. Never infer the scope from screen text or conversation history. */
internal class ScreenLookup(private val count: Int) {
    private var blockedMoves = 0
    val reportOnly: Boolean get() = blockedMoves >= 2

    /** Give the planner a chance to continue toward new rows. A second refusal with no progress
     * calls for a report of verified results, not another round of gesture requests. */
    fun blocked() { blockedMoves++ }
    fun moved() { blockedMoves = 0 }

    fun prompt(base: String): String =
        base.replace(AgentPrompt.WEB_SEARCH_SECTION, "") +
            "\n\nRead $count matching items directly from the requested app. Preserve its order unless the user specifies another. " +
            "Batch predictable steps. Use the requested filters and order before scrolling. " +
            "Read the current and earlier screen labels together. Skip ads and overlapping rows. " +
            "Once $count are verified, call finish immediately with the results in order, even with more-below. " +
            "Do not scroll back for information already recorded or spend a separate turn planning." +
            if (reportOnly) "\nScrolling is repeating. Call finish now with verified items in order. " +
                "If any are missing, report the partial result with success=false." else ""

    companion object {
        // Keep the user's model, fast tier, verbosity and explicit high effort choice.
        fun options(base: ModelOptions): ModelOptions =
            base.copy(effort = if (base.effort == "medium") "low" else base.effort, webSearch = false)
    }
}
