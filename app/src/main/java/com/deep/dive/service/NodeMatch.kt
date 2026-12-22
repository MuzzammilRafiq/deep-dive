package com.deep.dive.service

import com.deep.dive.screen.Bounds
import com.deep.dive.screen.UiNode
import kotlin.math.abs

/**
 * Whether a live node is the element the model was shown ([UiNode]), for [AccessibilityTreeReader.resolve]. Pure, so
 * the rules are tested without a device.
 */
internal object NodeMatch {
    /** How far a re-found element's size may differ (px) and still be the same element. */
    const val SIZE_SLACK = 8

    /**
     * The node at the element's child path: the same class, and either the same bounds or (it moved: a keyboard
     * resize, an animated sheet) the same id and text.
     */
    fun atPath(expected: UiNode, cls: String?, viewId: String?, text: String?, desc: String?, b: Bounds): Boolean {
        if (expected.className != null && cls != expected.className) return false
        if (expected.viewId != null && viewId != null && expected.viewId != viewId) return false
        if (b == expected.bounds) {
            // Even at identical bounds, reject a recycled/swapped button whose visible label explicitly changed.
            if (expected.text != null && text != null && expected.text != text) return false
            if (expected.contentDescription != null && desc != null && expected.contentDescription != desc) return false
            return true
        }
        val keys = listOf(expected.viewId to viewId, expected.text to text, expected.contentDescription to desc)
        if (keys.all { it.first == null }) return false
        return keys.all { (want, got) -> want == null || want == got }
    }

    /** Cheap integer-only bounds check so [AccessibilityTreeReader.findByPosition] skips string allocations on containers. */
    fun boundsNear(expected: Bounds, actual: Bounds): Boolean =
        abs(actual.centerX - expected.centerX) <= SIZE_SLACK &&
            abs(actual.centerY - expected.centerY) <= SIZE_SLACK &&
            abs((actual.right - actual.left) - (expected.right - expected.left)) <= SIZE_SLACK &&
            abs((actual.bottom - actual.top) - (expected.bottom - expected.top)) <= SIZE_SLACK

    /**
     * A node found by position instead: the same class, the same centre (within [SIZE_SLACK]) and about the same
     * size, so a larger card or list row that happens to share the centre is never taken for it.
     */
    fun byPosition(
        expected: UiNode,
        cls: String?,
        b: Bounds,
        text: String? = null,
        desc: String? = null,
    ): Boolean {
        if (!boundsNear(expected.bounds, b)) return false
        if (expected.className != null && cls != expected.className) return false
        if (expected.text != null && text != null && expected.text != text) return false
        if (expected.contentDescription != null && desc != null && expected.contentDescription != desc) return false
        return true
    }
}
