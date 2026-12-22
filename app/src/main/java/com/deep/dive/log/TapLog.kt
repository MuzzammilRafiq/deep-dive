package com.deep.dive.log

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.node.requireView
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntSize

/** Every touch in the app's own [window] goes to the verbose log, with the control it was on. */
@Composable
fun TapLogged(window: String, content: @Composable () -> Unit) {
    Box(Modifier.logTaps(window), propagateMinConstraints = true) { content() }
}

/** As [TapLogged], for a dialog or a sheet: each is a window of its own. Only watches; no touch is taken. */
fun Modifier.logTaps(window: String): Modifier = this then TapLogElement(window)

private data class TapLogElement(val window: String) : ModifierNodeElement<TapLogNode>() {
    override fun create() = TapLogNode(window)
    override fun update(node: TapLogNode) {
        node.window = window
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "logTaps"
    }
}

private class TapLogNode(var window: String) : Modifier.Node(), PointerInputModifierNode {
    private var down: Offset? = null
    private var downAt = 0L

    /** Read as the finger lands: by the time it lifts, the touch may have changed the screen. */
    private var target = ""

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Initial || !AppLog.on) return
        val change = pointerEvent.changes.firstOrNull() ?: return
        when (pointerEvent.type) {
            PointerEventType.Press -> if (down == null) {
                down = change.position
                downAt = change.uptimeMillis
                target = targetAt(change.position)
            }
            PointerEventType.Release -> if (pointerEvent.changes.none { it.pressed }) {
                val from = down ?: return
                down = null
                val ms = change.uptimeMillis - downAt
                val moved = change.position - from
                val what = when {
                    moved.getDistance() > SLOP_PX -> "drag by (${moved.x.toInt()}, ${moved.y.toInt()}) from"
                    ms >= LONG_MS -> "long press on"
                    else -> "tap on"
                }
                val at = "(${from.x.toInt()}, ${from.y.toInt()})"
                AppLog.i("touch") { "$window: $what $target at $at, $ms ms" }
            }
        }
    }

    override fun onCancelPointerInput() {
        if (down != null) AppLog.v("touch") { "$window: touch on $target was taken over" }
        down = null
    }

    private fun targetAt(position: Offset): String = try {
        val inRoot = requireLayoutCoordinates().localToRoot(position)
        val root = (requireView() as? RootForTest)?.semanticsOwner?.rootSemanticsNode
        root?.let { find(it, inRoot) }?.let(::describe) ?: "nothing that reacts"
    } catch (e: Exception) {
        "something unreadable ($e)"
    }

    /** The innermost control at [at]; of two that overlap, the one drawn last. */
    private fun find(node: SemanticsNode, at: Offset): SemanticsNode? {
        val bounds = node.boundsInRoot
        if (bounds.width > 0f && bounds.height > 0f && !bounds.contains(at)) return null
        for (child in node.children.asReversed()) find(child, at)?.let { return it }
        val c = node.config
        val reacts = SemanticsActions.OnClick in c || SemanticsActions.OnLongClick in c || SemanticsActions.SetText in c || SemanticsActions.SetProgress in c
        return node.takeIf { reacts && bounds.contains(at) }
    }

    /** A field's name, never what is typed in it: that may be an API key. */
    private fun describe(node: SemanticsNode): String {
        val c = node.config
        val words = c.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + c.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        val label = words.filter { it.isNotBlank() }.joinToString(" / ").take(LABEL_MAX).ifEmpty { "(no label)" }
        val state = listOfNotNull(
            c.getOrNull(SemanticsProperties.ToggleableState)?.toString(),
            c.getOrNull(SemanticsProperties.Selected)?.let { if (it) "selected" else "not selected" },
            c.getOrNull(SemanticsProperties.StateDescription),
            "disabled".takeIf { SemanticsProperties.Disabled in c },
        )
        val role = c.getOrNull(SemanticsProperties.Role)?.toString() ?: if (SemanticsActions.SetText in c) "text field" else "control"
        return "$role \"$label\"" + if (state.isEmpty()) "" else " [${state.joinToString()}]"
    }

    private companion object {
        const val SLOP_PX = 24f
        const val LONG_MS = 500L
        const val LABEL_MAX = 200
    }
}
