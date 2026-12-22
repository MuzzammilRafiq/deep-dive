package com.deep.dive.model

import com.deep.dive.log.AppLog
import com.deep.dive.log.msSince
import kotlinx.coroutines.CancellationException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * [inner] with every call in the verbose log: what the model was sent, what it answered, how long it took, how it
 * failed. A run sends its whole history each step, so only the items the last call did not have are written out.
 */
class LoggedModelClient(private val inner: ModelClient, private val options: ModelOptions) : ModelClient {
    private val stateLock = Any()
    private var seen: Set<InputItem> = emptySet()
    /** Track heavy image-carrying items by identity hash so old base64 screenshots are never pinned in RAM. */
    private var seenImageHashes: Set<Int> = emptySet()
    private var instructionsSeen: String? = null

    private fun hasImages(item: InputItem): Boolean =
        item is InputItem.UserImage || (item is InputItem.UserText && item.images.isNotEmpty())

    override suspend fun next(
        instructions: String, input: List<InputItem>, tools: List<ToolSpec>, onTextDelta: (String) -> Unit,
    ): ModelTurn = next(instructions, input, tools, onTextDelta) {}

    override suspend fun next(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit,
        onSearch: (WebSearchCall) -> Unit,
    ): ModelTurn {
        if (!AppLog.on) return inner.next(instructions, input, tools, onTextDelta, onSearch)
        val id = calls.incrementAndGet()
        logRequest(id, instructions, input, tools)
        val start = System.nanoTime()
        try {
            val turn = inner.next(instructions, input, tools, onTextDelta) { search ->
                AppLog.d(TAG) { "#$id searches the web: ${search.queries.joinToString(" / ")}" }
                onSearch(search)
            }
            AppLog.i(TAG) { answer(id, turn, msSince(start)) }
            return turn
        } catch (e: CancellationException) {
            AppLog.i(TAG) { "#$id was cancelled after ${msSince(start)} ms" }
            throw e
        } catch (e: ModelException) {
            AppLog.e(TAG, e) {
                "#$id failed after ${msSince(start)} ms: ${e.message}\nstatus=${e.status} code=${e.code} failure=${e.failure} retryable=${e.retryable} retryAfterMs=${e.retryAfterMs} afterOutput=${e.afterOutput}"
            }
            throw e
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "#$id failed after ${msSince(start)} ms: $e" }
            throw e
        }
    }

    private fun logRequest(id: Int, instructions: String, input: List<InputItem>, tools: List<ToolSpec>) {
        val (fresh, newInstructions) = synchronized(stateLock) {
            val before = seen
            val beforeImages = seenImageHashes
            val nextSeen = Collections.newSetFromMap(IdentityHashMap<InputItem, Boolean>())
            val nextImages = HashSet<Int>()
            val newlyAdded = ArrayList<InputItem>()
            for (item in input) {
                if (hasImages(item)) {
                    val h = System.identityHashCode(item)
                    nextImages += h
                    if (h !in beforeImages) newlyAdded += item
                } else {
                    nextSeen += item
                    if (item !in before) newlyAdded += item
                }
            }
            seen = nextSeen
            seenImageHashes = nextImages
            val ins = instructions.takeIf { it != instructionsSeen }
            instructionsSeen = instructions
            newlyAdded to ins
        }
        AppLog.i(TAG) {
            buildString {
                append("#").append(id).append(" → ").append(options.model).append(": ").append(input.size).append(" items (").append(fresh.size).append(" new), ")
                append(input.count { it is InputItem.UserImage }).append(" screenshots, ").append(tools.size).append(" tools\n")
                append("effort=").append(options.effort).append(" fast=").append(options.fast).append(" webSearch=").append(options.webSearch).append(" verbosity=").append(options.verbosity)
                append("\ntools: ").append(tools.joinToString { it.name })
                newInstructions?.let { append("\n\n== instructions ==\n").append(it) }
                for (item in fresh) append("\n\n").append(describe(item))
            }
        }
    }

    private fun answer(id: Int, turn: ModelTurn, ms: Long): String = buildString {
        append("#").append(id).append(" ← ")
        val does = turn.calls.joinToString { "${it.name} ${it.argumentsJson}" }
        append(listOfNotNull(turn.text?.lineSequence()?.first()?.let { "“$it”" }, does.ifEmpty { null }).joinToString(" + ").ifEmpty { "nothing at all" })
        append(" (").append(ms).append(" ms)\n")
        append("first byte ").append(turn.firstByteMs).append(" ms, first output ").append(turn.firstOutputMs).append(" ms, ")
        append("tokens in ").append(turn.usage?.inputTokens).append(" (cached ").append(turn.usage?.cachedTokens).append(") out ").append(turn.usage?.outputTokens)
        append(", reasoning items ").append(turn.reasoning.size)
        turn.text?.let { append("\n\n== text ==\n").append(it) }
        for (c in turn.calls) append("\n\n== call ").append(c.name).append(" ").append(c.callId).append(" ==\n").append(c.argumentsJson)
        if (turn.citations.isNotEmpty()) append("\n\n== sources ==\n").append(turn.citations.joinToString("\n"))
    }

    private fun describe(item: InputItem): String = when (item) {
        is InputItem.UserText -> "== user" + (if (item.images.isEmpty()) "" else " + ${item.images.size} photos") + " ==\n" + item.text
        is InputItem.UserImage -> "== screenshot == ${item.mime}, ${item.base64.length * 3 / 4 / 1024} KB"
        is InputItem.AssistantText -> "== assistant ==\n" + item.text
        is InputItem.DeveloperText -> "== app context ==\n" + item.text
        is InputItem.FunctionCall -> "== call ${item.name} ${item.callId} ==\n" + item.argumentsJson
        is InputItem.FunctionOutput -> "== result of ${item.callId} ==\n" + item.output
        is InputItem.Reasoning -> "== reasoning (encrypted) =="
    }

    private companion object {
        const val TAG = "model"
        val calls = AtomicInteger()
    }
}
