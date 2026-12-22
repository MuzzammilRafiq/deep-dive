package com.deep.dive.agent

import com.deep.dive.model.InputItem
import com.deep.dive.screen.CompressedScreen
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlin.math.abs

/** Supplement exact screen matching only for repeated list navigation. Never validates a target. */
internal class ListNavigation {
    private data class Page(val app: String, val window: Int, val labels: List<String>)
    private data class Direction(val horizontal: Boolean, val forward: Boolean)
    private data class Move(val from: Page, val direction: Direction, val to: Page)
    private val moves = ArrayDeque<Move>()

    fun reset() = moves.clear()

    private fun page(screen: CompressedScreen?, direction: Direction): Page? {
        if (screen == null || screen.captureBlocked || screen.packageName == null) return null
        val list = screen.mainList(direction.horizontal) ?: return null
        // Use ordered content, not changing element numbers, playback pixels or the positions of rows.
        val labels = screen.labels.mapNotNull { (i, text) ->
            val node = screen.elements[i] ?: return@mapNotNull null
            if (!list.contains(i, node) || node.password || node.editable ||
                node.scrollable || node.hasRange || text.isBlank()
            ) return@mapNotNull null
            text
        }
        if (labels.isEmpty()) return null
        // Animated ads can expose the same label twice while fading between layers.
        val rows = labels.filterIndexed { index, label -> index == 0 || label != labels[index - 1] }
        return Page(screen.packageName, list.container.windowId, rows)
    }

    /** A → B → A → B. Block another return to A, but allow moving forward to C. */
    fun refusal(call: InputItem.FunctionCall, screen: CompressedScreen?): String? {
        if (moves.size < 3) return null
        val (a, b, c) = moves
        if (a != c || a.from != b.to || a.to != b.from || a.direction.horizontal != b.direction.horizontal ||
            a.direction.forward == b.direction.forward) return null
        if (direction(call) != b.direction || page(screen, b.direction) != b.from) return null
        return "NOT RUN: loop. Scrolling back would revisit the same two groups of results. " +
            "Use the earlier screen labels and current screen. Finish now if the request is satisfied. " +
            "Otherwise move toward unseen rows or report exactly what is missing."
    }

    fun record(call: InputItem.FunctionCall, before: CompressedScreen?, result: ToolResult) {
        val direction = direction(call)
        if (direction == null) {
            if (call.name in AgentLoop.TIP_ACTIONS || call.name == "delegate") reset()
            return
        }
        // A rejected stale gesture never moved the list. Keep the preceding successful moves.
        when (val fact = result.fact) {
            is ActionFact.Dispatched -> Unit
            is ActionFact.Batch -> if (fact.sent != fact.total) return
            else -> return
        }
        val from = page(before, direction) ?: return reset()
        val to = page(result.screen, direction) ?: return reset()
        if (from.app != to.app || from.window != to.window || from == to) return reset()
        if (moves.lastOrNull()?.to != from) reset()
        if (moves.size == 3) moves.removeFirst()
        moves.addLast(Move(from, direction, to))
    }

    private fun direction(call: InputItem.FunctionCall): Direction? {
        if (call.name != "scroll" && call.name != "swipe" && call.name != "batch") return null
        val args = try {
            Json.parseToJsonElement(call.argumentsJson) as? JsonObject ?: return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (call.name != "batch") return direction(call.name, args)
        val steps = args["actions"] as? JsonArray ?: return null
        val first = steps.firstOrNull() as? JsonObject ?: return null
        if (steps.drop(1).any { ((it as? JsonObject)?.get("tool") as? JsonPrimitive)?.content != "wait" }) return null
        return direction((first["tool"] as? JsonPrimitive)?.content, first["args"] as? JsonObject ?: return null)
    }

    private fun direction(tool: String?, args: JsonObject): Direction? {
        if (tool == "scroll") return when ((args["direction"] as? JsonPrimitive)?.content) {
            "down" -> Direction(horizontal = false, forward = true)
            "up" -> Direction(horizontal = false, forward = false)
            "right" -> Direction(horizontal = true, forward = true)
            "left" -> Direction(horizontal = true, forward = false)
            else -> null
        }
        if (tool != "swipe") return null
        fun coord(key: String) = (args[key] as? JsonPrimitive)?.intOrNull?.takeIf { it in 0..1000 }
        val dx = (coord("x2") ?: return null) - (coord("x1") ?: return null)
        val dy = (coord("y2") ?: return null) - (coord("y1") ?: return null)
        return when {
            abs(dy) > abs(dx) -> Direction(horizontal = false, forward = dy < 0)
            abs(dx) > abs(dy) -> Direction(horizontal = true, forward = dx < 0)
            else -> null
        }
    }
}
