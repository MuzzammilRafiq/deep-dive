package com.deep.dive.agent

import com.deep.dive.screen.CompressedScreen
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode

/** Use the tree when available. Some accessibility providers expose a flat list of controls. */
internal class ListContent(private val index: Int, val container: UiNode) {
    fun contains(i: Int, node: UiNode): Boolean {
        if (i <= index || node.windowId != container.windowId || !container.bounds.intersects(node.bounds)) return false
        if (container.children.isEmpty()) return true
        val path = container.path
        return node.path.size > path.size && node.path.subList(0, path.size) == path
    }

    fun containsOrIs(i: Int, node: UiNode): Boolean = i == index || contains(i, node)

    /** An independent layer over a list can expose a range control and changing captions.
     * Never remove descendants of the list, form controls, another window or a toolbar. */
    fun overlayIndices(screen: CompressedScreen): Set<Int> {
        val groups = screen.elements.entries.filter { (i, node) ->
            node.windowId == container.windowId && i != index && !contains(i, node) &&
                container.bounds.contains(node.bounds) && !node.scrollable && !node.checkable &&
                !node.editable && !node.password && !node.focused && !node.longClickable && node.enabled
        }.groupBy { it.value.path.dropLast(1) }
        return groups.values.filter { group ->
            group.any { (_, node) -> node.hasRange || TreeCompressor.isSeekControl(node) }
        }.flatten().mapTo(HashSet()) { it.key }
    }
}

internal fun CompressedScreen.mainList(horizontal: Boolean? = null): ListContent? =
    elements.entries.asSequence()
        .filter { (_, node) -> node.scrollable && (horizontal == null || node.horizontal == horizontal) }
        .maxByOrNull { (_, node) -> with(node.bounds) { (bottom - top).toLong() * (right - left) } }
        ?.let { ListContent(it.key, it.value) }

/** A comparison of the visible accessibility state, independent of element numbering.
 * For speculation only. Capture and gesture validation always use the unmodified tree. */
internal data class ListReading(
    val app: String, val width: Int, val height: Int, val header: String, val nodes: List<UiNode>,
)

internal fun CompressedScreen.listReading(): ListReading? {
    if (captureBlocked || packageName == null) return null
    val list = mainList() ?: return null
    val overlay = list.overlayIndices(this)
    var readable = false
    val nodes = ArrayList<UiNode>(elements.size)
    for ((i, node) in elements) {
        if (i in overlay) continue
        val label = labels[i]
        if (list.contains(i, node) && !node.password && !node.editable && !node.scrollable &&
            !node.hasRange && !label.isNullOrBlank()) readable = true
        // Only compare what was shown. Paths can shift as a separate layer comes and goes.
        nodes += node.copy(path = emptyList(), children = emptyList(), text = label,
            hint = null, contentDescription = null)
    }
    // A canvas or an unreadable list offers no evidence that the results stayed the same.
    if (!readable) return null
    return ListReading(packageName, displayWidth, displayHeight, text.substringBefore('\n'), nodes)
}
