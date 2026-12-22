package com.deep.dive.agent

import com.deep.dive.log.AppLog
import com.deep.dive.model.InputItem
import com.deep.dive.model.ModelClient
import com.deep.dive.model.ModelTurn
import com.deep.dive.model.ToolSpec
import com.deep.dive.model.WebSearchCall

/**
 * Hosted search runs inside a model response. After several turns with overlapping
 * queries, temporarily omit it from subsequent requests. All phone tools stay available.
 * One instance per run, used serially by the main planner only.
 */
internal class SearchGuard(
    private val normal: ModelClient,
    private val withoutSearch: ModelClient,
) : ModelClient {
    private val recent = ArrayDeque<List<Set<String>>>()
    private var remaining = 0
    private var pauseSteps = 4

    override suspend fun next(
        instructions: String, input: List<InputItem>, tools: List<ToolSpec>, onTextDelta: (String) -> Unit,
    ) = next(instructions, input, tools, onTextDelta) {}

    override suspend fun next(
        instructions: String, input: List<InputItem>, tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit, onSearch: (WebSearchCall) -> Unit,
    ): ModelTurn {
        if (remaining > 0) {
            val prompt = instructions.replace(AgentPrompt.WEB_SEARCH_SECTION, "") +
                "\n\nWeb searches repeated. Search is paused. Use verified results already collected. " +
                "Follow the latest instruction and do the remaining phone actions now. " +
                "Mark missing facts as unverified. Do not repeat the research in a browser or wait."
            return withoutSearch.next(prompt, input, tools, onTextDelta, onSearch).also { remaining-- }
        }
        val turn = normal.next(instructions, input, tools, onTextDelta, onSearch)
        val queries = turn.searches.asSequence().filter { it.isSearch }.flatMap { it.queries }
            .take(12).map { query -> WORD.findAll(query.lowercase()).take(48).map { it.value }.toSet() }
            .filter { it.isNotEmpty() }.toList()
        // Count distinct model turns, not multiple queries or page reads within one response.
        val repeated = queries.any { query ->
            recent.count { turnQueries -> turnQueries.any { similar(query, it) } } >= 2
        }
        if (recent.size == 5) recent.removeFirst()
        recent.addLast(queries)
        if (repeated) {
            remaining = pauseSteps
            pauseSteps = (pauseSteps * 2).coerceAtMost(16)
            AppLog.i("agent") { "repeated web queries: pausing hosted search for $remaining steps" }
        } else if (recent.all { it.isEmpty() }) {
            pauseSteps = 4
        }
        return turn
    }

    private fun similar(a: Set<String>, b: Set<String>): Boolean {
        if (a == b) return true
        val shared = a.count { it in b }
        return shared >= 3 && shared * 3 >= 2 * maxOf(a.size, b.size)
    }

    private companion object {
        val WORD = Regex("""[\p{L}\p{M}\p{N}]+""")
    }
}
