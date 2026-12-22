package com.deep.dive.agent

import com.deep.dive.model.InputItem
import com.deep.dive.screen.CompressedScreen
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Detect repeated launches without work inside either app. The window's labels survive
 * transition animations and system clock changes. Never use this comparison for targeting. */
internal class AppSwitches {
    private data class Page(val pkg: String, val labels: List<String>)
    private data class Switch(val from: Page, val target: String, val pkg: String)
    private val recent = ArrayDeque<Switch>()

    fun reset() = recent.clear()

    private fun page(screen: CompressedScreen?): Page? {
        val pkg = screen?.packageName ?: return null
        if (screen.captureBlocked) return null
        val window = screen.elements.values.firstOrNull()?.windowId ?: return null
        val labels = screen.labels.filter { (i, text) ->
            screen.elements[i]?.windowId == window && text.isNotBlank()
        }.values.toList()
        return if (labels.isEmpty()) null else Page(pkg, labels)
    }

    // An open followed only by waits is still just a launch. Leave batches doing real work alone.
    private fun target(call: InputItem.FunctionCall): String? {
        if (call.name != "open_app" && call.name != "batch") return null
        val args = try {
            Json.parseToJsonElement(call.argumentsJson) as? JsonObject ?: return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val launch = if (call.name == "batch") {
            val steps = args["actions"] as? JsonArray ?: return null
            val first = steps.firstOrNull() as? JsonObject ?: return null
            if ((first["tool"] as? JsonPrimitive)?.content != "open_app" ||
                steps.drop(1).any { ((it as? JsonObject)?.get("tool") as? JsonPrimitive)?.content != "wait" }
            ) return null
            first["args"] as? JsonObject ?: return null
        } else args
        return ((launch["package"] ?: launch["name"]) as? JsonPrimitive)?.content?.trim()?.lowercase()
    }

    fun record(call: InputItem.FunctionCall, before: CompressedScreen?, result: ToolResult) {
        if (call.name !in AgentLoop.TIP_ACTIONS && call.name != "delegate" && call.name != RouteReplay.TOOL) return
        val target = target(call) ?: return reset()
        val from = page(before) ?: return reset()
        val pkg = result.screen?.packageName ?: return reset()
        if (from.pkg == pkg) return reset()
        when (val fact = result.fact) {
            ActionFact.AppVisible -> Unit
            is ActionFact.Batch -> if (fact.sent != fact.total) return reset()
            else -> return reset()
        }
        if (recent.lastOrNull()?.pkg != from.pkg) reset()
        if (recent.size == 3) recent.removeFirst()
        recent.addLast(Switch(from, target, pkg))
    }

    fun refusal(call: InputItem.FunctionCall, current: CompressedScreen?): String? {
        if (recent.size < 3) return null
        val target = target(call) ?: return null
        val (a, b, c) = recent
        if (a.from != c.from || a.pkg != c.pkg || page(current) != b.from ||
            target != b.target && target != b.pkg.lowercase()) return null
        return "NOT RUN: loop. You switched between the same two apps without working in either. " +
            "Use the earlier results. Stay here and take the next action. If a tip covers controls, " +
            "dismiss it safely and inspect the new screen. Report any specific missing information."
    }
}
