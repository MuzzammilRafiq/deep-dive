package com.deep.dive.agent

import com.deep.dive.memory.AppRouteStore
import com.deep.dive.model.InputItem
import com.deep.dive.model.ToolSpec
import com.deep.dive.screen.CompressedScreen
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * run_route: replays a saved route as one `batch` through the executor, so every risk check and confirmation works
 * as in a batch the model wrote. A replay that stops counts against the route (two in a row delete it), and the
 * part that ran goes to the run's [RouteRecorder], so the run that finishes the task by hand learns the route again.
 */
internal object RouteReplay {
    const val TOOL = "run_route"

    val SPEC = ToolSpec(
        TOOL,
        "Replay a saved route (listed under [Saved routes]) in one step instead of doing its steps one by one. " +
            "Give texts for its slots in order. It returns the screen where it ended; if it stopped partway, carry on " +
            "from there yourself.",
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("id") {
                    put("type", "integer")
                    put("description", "The route's id.")
                }
                putJsonObject("texts") {
                    put("type", "array")
                    put("description", "Text for each slot, {{1}} first (for example the search words).")
                    putJsonObject("items") { put("type", "string") }
                }
            }
            putJsonArray("required") { add(JsonPrimitive("id")) }
        },
    )

    private val USER_STOPS = listOf("CANCELLED by user", "the user used voice input")
    private val STEP_OK = Regex("""^\d+\. [a-z_]+: OK""")

    suspend fun run(
        call: InputItem.FunctionCall,
        current: CompressedScreen?,
        routes: AppRouteStore,
        executor: ToolExecutor,
        recorder: RouteRecorder,
        onFact: suspend (ActionFact) -> Unit,
    ): ToolResult {
        fun error(text: String) = ToolResult("ERROR: $text", null, null, null, fact = ActionFact.Failed)
        val args = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull() ?: return error("invalid arguments")
        val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return error("id required")
        val route = routes.route(id) ?: return error("no saved route $id")
        // A null stays in its place, so the texts after it still fill the right slots.
        val texts = (args["texts"] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }.orEmpty()
        val template = runCatching { Json.parseToJsonElement(route.actions).jsonArray }.getOrNull() ?: return error("route $id is unreadable")
        val actions = RouteRecorder.fill(template, texts)
            ?: return error("route $id needs ${route.slots} text${if (route.slots == 1) "" else "s"} in texts")
        val result = try {
            executor.replayRoute(actions, current, onFact)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ServiceUnavailableException) {
            throw e
        } catch (e: Exception) {
            return error(e.message ?: e.toString())
        }
        val lines = result.output.substringBefore("\n\n# Screen").lines()
        val done = lines.count { STEP_OK.containsMatchIn(it) }
        // Done only when every step ran; a result that stopped before the first step has no step lines at all.
        val ok = done == actions.size
        // A decline or the user taking the screen says nothing about the route.
        val userStopped = USER_STOPS.any { it in result.output }
        if (!userStopped) routes.routeResult(id, ok)
        if (ok) {
            // Replayed as it was: nothing new to learn from this run.
            recorder.step(call, current, "OK")
        } else if (done > 0) {
            // The part that ran, so the run that finishes by hand learns the whole way again.
            val ran = buildJsonObject { put("actions", actions) }
            recorder.step(InputItem.FunctionCall(call.callId, "batch", ran.toString()), current, result.output, fromReplay = true)
        }
        val head = if (ok) "Route $id done." else "Route $id stopped; carry on from this screen yourself."
        return result.copy(output = head + "\n" + result.output)
    }
}
