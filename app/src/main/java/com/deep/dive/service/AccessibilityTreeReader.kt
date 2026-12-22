package com.deep.dive.service

import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.Occlusion
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.UiNode

/** Reads the accessibility windows into the pure [UiNode] model and re-resolves nodes for actions. */
class AccessibilityTreeReader(private val service: PhoneUseAccessibilityService) {

    private fun rootOf(w: AccessibilityWindowInfo): AccessibilityNodeInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            w.getRoot(AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST)
        } else {
            w.root
        }

    private fun childOf(n: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            n.getChild(index, AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST)
        } else {
            n.getChild(index)
        }

    /** Lightweight foreground package probe without walking the accessibility tree (~1-2 ms). */
    fun activePackageName(includeSystemWindows: Boolean = true): String? {
        val rawWindows = try {
            service.windows
        } catch (_: RuntimeException) {
            return null
        }
        val windows = rawWindows.filterNot {
            it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
        }
        var activePackage: String? = null
        var firstAppPackage: String? = null
        for (w in windows) {
            if (!includeSystemWindows && w.type != AccessibilityWindowInfo.TYPE_APPLICATION && !w.isActive) continue
            val root = rootOf(w) ?: continue
            val pkg = root.packageName?.toString()
            if (pkg == OWN_PACKAGE) continue
            if (w.isActive && activePackage == null) {
                activePackage = pkg
                if (activePackage != null) break
            }
            if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION && firstAppPackage == null) {
                firstAppPackage = pkg
            }
        }
        return activePackage ?: firstAppPackage
    }

    /**
     * Reads every window but the keyboard and our own. Stops early at [deadline] (uptime ms) or after
     * [maxNodes] nodes; the snapshot then says [ScreenSnapshot.truncated]. Each node notes whether a window
     * above covers it (see [Occlusion]).
     */
    fun snapshot(
        displayWidth: Int,
        displayHeight: Int,
        density: Float = ScreenSnapshot.DEFAULT_DENSITY,
        deadline: Long = Long.MAX_VALUE,
        maxNodes: Int = MAX_NODES,
        includeSystemWindows: Boolean = true,
    ): ScreenSnapshot = snapshot(displayWidth, displayHeight, density, ReadBudget(deadline, maxNodes), includeSystemWindows)

    /** As above, with a [budget] that another thread may extend or stop while the read runs. */
    fun snapshot(
        displayWidth: Int,
        displayHeight: Int,
        density: Float,
        budget: ReadBudget,
        includeSystemWindows: Boolean = true,
    ): ScreenSnapshot {
        // Exclude accessibility overlays before both traversal and occlusion, including during Live startup.
        val rawWindows = try {
            service.windows
        } catch (_: RuntimeException) {
            return ScreenSnapshot(
                packageName = null,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                roots = emptyList(),
                density = density,
                truncated = true,
            )
        }
        val windows = rawWindows.filterNot { it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
        // What each window covers, for the windows below it.
        val covers = windows.map { w -> w.layer to (if (coversBelow(w)) regionRects(w) else emptyList()) }
        val appRoots = ArrayList<UiNode>()
        val otherRoots = ArrayList<UiNode>()
        val systemIds = HashSet<Int>()
        var activePackage: String? = null
        var firstAppPackage: String? = null
        var ownApp = false
        var activeIsSystem = false
        var keyboard = false
        val rect = Rect()
        val path = ArrayList<Int>(16)
        for (idx in windows.indices) {
            if (budget.truncated) break
            val w = windows[idx]
            // The keyboard only matters as a flag; its keys would shift every element index.
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                keyboard = true
                continue
            }
            // When system bars are omitted (Live Direct), skip inactive system windows (status/nav bar) to avoid
            // cross-process SystemUI Binder IPC while keeping their occlusion rects in [covers].
            if (!includeSystemWindows && w.type != AccessibilityWindowInfo.TYPE_APPLICATION && !w.isActive) continue
            val above = covers.filter { it.first > w.layer }.flatMap { it.second }
            // Skip inactive background windows completely occluded by higher windows before issuing w.root Binder IPC.
            if (!w.isActive && above.isNotEmpty()) {
                val ownRects = covers[idx].second
                if (ownRects.isNotEmpty() && ownRects.all { r -> above.any { it.contains(r) } }) continue
            }
            val root = rootOf(w) ?: continue
            val pkg = root.packageName?.toString()
            val isApp = w.type == AccessibilityWindowInfo.TYPE_APPLICATION
            if (pkg == OWN_PACKAGE) {
                if (isApp) ownApp = true
                continue
            }
            if (w.isActive && activePackage == null) {
                activePackage = pkg
                activeIsSystem = w.type != AccessibilityWindowInfo.TYPE_APPLICATION
            }
            if (isApp && firstAppPackage == null) firstAppPackage = pkg
            path.clear()
            val node = convert(root, w.id, path, above, displayWidth, displayHeight, budget, rect, focusNode = false)
            // App windows first (keeping their order), then system windows such as the status bar.
            if (isApp) {
                appRoots.add(node)
            } else {
                otherRoots.add(node)
                systemIds.add(w.id)
            }
        }
        val packageName = activePackage ?: firstAppPackage
        // A virtual editor can have input focus without appearing under getChild(), or lie beyond the walk budget.
        // Only include a visible editor belonging to an app window we actually read.
        if (keyboard && !activeIsSystem && appRoots.none { it.hasFocusedEditor() }) {
            val focus = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            val window = windows.firstOrNull { it.id == focus?.windowId }
            if (focus != null && window != null && focus.isVisibleToUser && focus.isEditable &&
                focus.packageName?.toString() == packageName && appRoots.any { it.windowId == window.id }
            ) {
                val above = covers.filter { it.first > window.layer }.flatMap { it.second }
                appRoots.add(convert(focus, window.id, path, above, displayWidth, displayHeight, budget, rect, focusNode = true))
            }
        }
        return ScreenSnapshot(
            packageName = packageName,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            roots = appRoots + otherRoots,
            keyboardVisible = keyboard,
            density = density,
            systemWindowIds = systemIds,
            ownAppInFront = packageName == null && ownApp,
            activeIsSystem = activeIsSystem,
            truncated = budget.truncated,
        )
    }

    private fun UiNode.hasFocusedEditor(): Boolean =
        (editable && focused && visibleToUser) || children.any { it.hasFocusedEditor() }

    /** Windows that take the touches over the windows below them (not our overlay, which passes them through). */
    private fun coversBelow(w: AccessibilityWindowInfo): Boolean = when (w.type) {
        AccessibilityWindowInfo.TYPE_APPLICATION,
        AccessibilityWindowInfo.TYPE_INPUT_METHOD,
        AccessibilityWindowInfo.TYPE_SYSTEM,
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER,
        -> true
        else -> false
    }

    private fun regionRects(w: AccessibilityWindowInfo): List<Bounds> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val region = Region()
            w.getRegionInScreen(region)
            val out = ArrayList<Bounds>()
            val it = RegionIterator(region)
            val r = Rect()
            while (it.next(r)) out.add(Bounds(r.left, r.top, r.right, r.bottom))
            return out
        }
        val r = Rect()
        w.getBoundsInScreen(r)
        return listOf(Bounds(r.left, r.top, r.right, r.bottom))
    }

    @Suppress("DEPRECATION") // isChecked is deprecated only on API 36; minSdk is 30
    private fun convert(
        n: AccessibilityNodeInfo,
        windowId: Int,
        pathStack: ArrayList<Int>,
        above: List<Bounds>,
        width: Int,
        height: Int,
        budget: ReadBudget,
        r: Rect,
        focusNode: Boolean,
    ): UiNode {
        n.getBoundsInScreen(r)
        val bounds = Bounds(r.left, r.top, r.right, r.bottom)
        val visibleToUser = n.isVisibleToUser
        val offScreen = !bounds.isEmpty &&
            (bounds.right <= 0 || bounds.bottom <= 0 || bounds.left >= width || bounds.top >= height)
        val onScreen = visibleToUser && !offScreen
        var uncovered: Bounds? = null
        var covered = false
        if (onScreen && above.isNotEmpty() && !bounds.isEmpty) {
            val shown = bounds.clippedTo(width, height)
            val part = Occlusion.visiblePart(shown, above)
            if (part == null) covered = true else if (part != shown) uncovered = part
        }
        val kept = onScreen && !covered
        val childCount = if (!focusNode && !(offScreen && !visibleToUser) && !budget.spent()) n.childCount else 0
        val children: List<UiNode> = if (childCount <= 0) {
            emptyList()
        } else {
            val list = ArrayList<UiNode>(childCount)
            for (i in 0 until childCount) {
                if (budget.truncated) break
                val c = childOf(n, i) ?: continue
                pathStack.add(i)
                list.add(convert(c, windowId, pathStack, above, width, height, budget, r, focusNode = false))
                pathStack.removeAt(pathStack.lastIndex)
            }
            list
        }
        if (!kept) {
            // Retain className on non-leaf containers so TreeCompressor.isSurface() still suppresses surface subtrees,
            // and editable/focused booleans so hasFocusedEditor() stays accurate without allocating strings or path copies.
            return UiNode(
                windowId = windowId,
                path = if (focusNode) FOCUS_PATH else emptyList(),
                className = if (children.isNotEmpty()) n.className?.toString() else null,
                text = null,
                contentDescription = null,
                hint = null,
                viewId = null,
                bounds = bounds,
                editable = visibleToUser && n.isEditable,
                focused = visibleToUser && n.isFocused,
                visibleToUser = visibleToUser,
                uncovered = uncovered,
                covered = covered,
                children = children,
            )
        }
        val clickable = n.isClickable
        val longClickable = n.isLongClickable
        val editable = n.isEditable
        val scrollable = n.isScrollable
        val checkable = n.isCheckable
        val isActionable = clickable || longClickable || editable || scrollable || checkable
        val text = n.text?.toString()
        val contentDescription = n.contentDescription?.toString()
        val needsIdentity = isActionable || !text.isNullOrBlank() || !contentDescription.isNullOrBlank()
        val nodePath: List<Int> = when {
            focusNode -> FOCUS_PATH
            !needsIdentity || pathStack.isEmpty() -> emptyList()
            else -> ArrayList(pathStack)
        }
        // Lists offer forward / down only while there is more to see, so these say whether the list goes on.
        var down = false
        var up = false
        var right = false
        var left = false
        var forward = false
        var backward = false
        if (scrollable) {
            for (act in n.actionList) {
                when (act) {
                    AccessibilityAction.ACTION_SCROLL_DOWN -> down = true
                    AccessibilityAction.ACTION_SCROLL_UP -> up = true
                    AccessibilityAction.ACTION_SCROLL_RIGHT -> right = true
                    AccessibilityAction.ACTION_SCROLL_LEFT -> left = true
                    AccessibilityAction.ACTION_SCROLL_FORWARD -> forward = true
                    AccessibilityAction.ACTION_SCROLL_BACKWARD -> backward = true
                }
            }
        }
        val cls = n.className?.toString()
        val checkRange = cls != null && (cls.endsWith("ProgressBar") || cls.endsWith("ProgressIndicator"))
        return UiNode(
            windowId = windowId,
            path = nodePath,
            className = cls,
            text = text,
            contentDescription = contentDescription,
            hint = n.hintText?.toString(),
            viewId = if (needsIdentity) n.viewIdResourceName else null,
            bounds = bounds,
            clickable = clickable,
            longClickable = longClickable,
            editable = editable,
            scrollable = scrollable,
            checkable = checkable,
            checked = n.isChecked,
            enabled = n.isEnabled,
            focused = n.isFocused,
            selected = n.isSelected,
            password = n.isPassword,
            moreAfter = down || right || forward,
            moreBefore = up || left || backward,
            horizontal = (left || right) && !(up || down),
            visibleToUser = visibleToUser,
            hasRange = checkRange && n.rangeInfo != null,
            uncovered = uncovered,
            covered = covered,
            children = children,
        )
    }

    /**
     * Finds the live node for [node]: by window id + child path (the same element, even if it moved), else the
     * deepest node of the same class and about the same size at its position (see [NodeMatch]); null if none.
     */
    fun resolve(node: UiNode): AccessibilityNodeInfo? {
        val windows = try {
            service.windows
        } catch (_: RuntimeException) {
            return null
        }
        val window = windows.firstOrNull { it.id == node.windowId } ?: return null
        val rect = Rect()
        if (node.path == FOCUS_PATH) {
            return service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf {
                it.windowId == node.windowId && it.isVisibleToUser && it.isEditable && matchesAtPath(it, node, rect)
            }
        }
        val root = window.root ?: return null
        var cur: AccessibilityNodeInfo? = root
        for (i in node.path) {
            cur = cur?.getChild(i)
            if (cur == null) break
        }
        if (cur != null && matchesAtPath(cur, node, rect)) return cur
        if (node.viewId != null) {
            val byId = try {
                root.findAccessibilityNodeInfosByViewId(node.viewId)
            } catch (_: RuntimeException) {
                emptyList()
            }
            var bestById: AccessibilityNodeInfo? = null
            for (cand in byId) {
                if (!cand.isVisibleToUser) continue
                val b = boundsOf(cand, rect)
                if (NodeMatch.boundsNear(node.bounds, b) &&
                    NodeMatch.byPosition(node, cand.className?.toString(), b, cand.text?.toString(), cand.contentDescription?.toString())
                ) {
                    // findAccessibilityNodeInfosByViewId returns DFS preorder, so later matches are deeper.
                    bestById = cand
                }
            }
            if (bestById != null) return bestById
        }
        val budget = ReadBudget(SystemClock.uptimeMillis() + RESOLVE_BUDGET_MS, MAX_NODES)
        return findByPosition(root, node, 0, MAX_SEARCH_DEPTH, rect, budget)?.first
    }

    private fun boundsOf(n: AccessibilityNodeInfo, r: Rect): Bounds {
        n.getBoundsInScreen(r)
        return Bounds(r.left, r.top, r.right, r.bottom)
    }

    private fun matchesAtPath(live: AccessibilityNodeInfo, node: UiNode, r: Rect): Boolean =
        NodeMatch.atPath(
            node,
            live.className?.toString(),
            live.viewIdResourceName,
            live.text?.toString(),
            live.contentDescription?.toString(),
            boundsOf(live, r),
        )

    /** The deepest visible match under [n] and its depth; prunes subtrees outside the target centre + slack. */
    private fun findByPosition(
        n: AccessibilityNodeInfo,
        node: UiNode,
        depth: Int,
        maxDepth: Int,
        r: Rect,
        budget: ReadBudget,
    ): Pair<AccessibilityNodeInfo, Int>? {
        if (budget.spent()) return null
        if (!n.isVisibleToUser) return null
        val b = boundsOf(n, r)
        if (!b.isEmpty) {
            val slack = NodeMatch.SIZE_SLACK
            val cx = node.bounds.centerX
            val cy = node.bounds.centerY
            if (cx < b.left - slack || cx >= b.right + slack || cy < b.top - slack || cy >= b.bottom + slack) {
                return null
            }
        }
        var best: Pair<AccessibilityNodeInfo, Int>? =
            if (NodeMatch.boundsNear(node.bounds, b) &&
                NodeMatch.byPosition(node, n.className?.toString(), b, n.text?.toString(), n.contentDescription?.toString()) &&
                (node.viewId == null || n.viewIdResourceName == node.viewId)
            ) n to depth else null
        if (depth >= maxDepth) return best
        val count = n.childCount
        for (i in 0 until count) {
            if (budget.truncated) break
            val c = n.getChild(i) ?: continue
            val found = findByPosition(c, node, depth + 1, maxDepth, r, budget) ?: continue
            if (best == null || found.second > best.second) best = found
        }
        return best
    }

    companion object {
        const val OWN_PACKAGE = com.deep.dive.BuildConfig.APPLICATION_ID

        /** A read stops after this many nodes (the model is shown at most a few hundred elements). */
        const val MAX_NODES = 3000
        private val FOCUS_PATH = listOf(-1)
        private const val MAX_SEARCH_DEPTH = 60
        private const val RESOLVE_BUDGET_MS = 1000L
    }
}
