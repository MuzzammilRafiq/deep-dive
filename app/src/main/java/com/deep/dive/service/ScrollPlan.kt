package com.deep.dive.service

import com.deep.dive.screen.Bounds
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import kotlin.math.abs

/**
 * Pure geometry and container selection for controlled, zero-fling vertical scrolling.
 *
 * Vertical scrolls drag a predictable share of the visible scrollable viewport and hold briefly at the end
 * so Android's VelocityTracker sees zero release velocity—eliminating runaway multi-page flings, tiny
 * toolbar-only accessibility scrolls, and long fling-deceleration settle waits.
 */
internal object ScrollPlan {
    /** Target finger travel as a share of the effective visible viewport (~72% content advance after touchSlop). */
    const val CONTAINER_TRAVEL_FRACTION = 0.75f

    /** Padding from a container's top/bottom edges so touch starts avoid sticky headers, handles, and borders. */
    const val CONTAINER_EDGE_PAD_FRACTION = 0.08f
    const val MIN_EDGE_PAD_PX = 16
    const val MAX_EDGE_PAD_PX = 96

    /** Safe vertical band when no scrollable container is known (avoids status/app bar and bottom nav bar). */
    const val DISPLAY_TOP_FRACTION = 0.20f
    const val DISPLAY_BOTTOM_FRACTION = 0.82f

    /**
     * Edge-to-edge lists (RecyclerView / LazyColumn with clipToPadding=false) often draw behind floating
     * top app bars and bottom navigation bars. Keep touch starts clear of those bars and size travel to the
     * visible content band between them.
     */
    const val EDGE_TO_EDGE_TOP_FRACTION = 0.18f
    const val EDGE_TO_EDGE_BOTTOM_FRACTION = 0.84f
    const val EDGE_TO_EDGE_VISIBLE_TOP_FRACTION = 0.14f
    const val EDGE_TO_EDGE_VISIBLE_BOTTOM_FRACTION = 0.90f
    const val FLUSH_EDGE_SLOP_PX = 24

    /** Containers shorter than this prefer accessibility scroll first because touchSlop consumes too much of a drag. */
    const val MIN_DRAG_CONTAINER_HEIGHT_PX = 180

    /** Minimum vertical drag travel (px) worth dispatching. */
    const val MIN_DRAG_TRAVEL_PX = 48

    data class VerticalDrag(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

    /**
     * Plans a controlled vertical drag inside [box] for [direction] ("up" or "down"), keeping touch starts
     * outside [edges]'s system gesture strips (and floating app/nav bars on full-bleed containers).
     * Returns null when [box] is too small or constrained for a clean drag.
     */
    fun verticalDrag(
        box: Bounds,
        direction: String,
        edges: EdgeGuard.Edges,
        fromFullDisplay: Boolean,
    ): VerticalDrag? {
        if (direction != "up" && direction != "down") return null
        if (edges.width <= 0 || edges.height <= 0) return null
        val clipped = box.clippedTo(edges.width, edges.height)
        val boxW = clipped.right - clipped.left
        val boxH = clipped.bottom - clipped.top
        if (boxW <= 0 || boxH <= 0) return null

        val maxX = edges.width - 1
        val maxY = edges.height - 1
        val safeLeft = edges.side.coerceIn(0, maxX)
        val safeRight = (maxX - edges.side).coerceAtLeast(safeLeft)
        val safeTop = edges.top.coerceIn(0, maxY)
        val safeBottom = (maxY - edges.bottom).coerceAtLeast(safeTop)
        val cx = clipped.centerX.coerceIn(safeLeft, safeRight)

        val y1: Int
        val y2: Int
        if (fromFullDisplay) {
            val topY = maxOf(safeTop, (edges.height * DISPLAY_TOP_FRACTION).toInt()).coerceAtMost(safeBottom)
            val botY = minOf(safeBottom, (edges.height * DISPLAY_BOTTOM_FRACTION).toInt()).coerceAtLeast(safeTop)
            if (direction == "down") {
                y1 = botY
                y2 = topY
            } else {
                y1 = topY
                y2 = botY
            }
        } else {
            if (boxH < MIN_DRAG_CONTAINER_HEIGHT_PX) return null
            val pad = (boxH * CONTAINER_EDGE_PAD_FRACTION).toInt()
                .coerceIn(MIN_EDGE_PAD_PX, MAX_EDGE_PAD_PX)
                .coerceAtMost(boxH / 6)
            val endPad = pad / 2
            val isTall = boxH >= edges.height / 2
            val flushTop = isTall && clipped.top <= safeTop + FLUSH_EDGE_SLOP_PX
            val flushBottom = isTall && clipped.bottom >= safeBottom - FLUSH_EDGE_SLOP_PX

            val startMin = maxOf(
                clipped.top + pad,
                safeTop,
                if (flushTop) (edges.height * EDGE_TO_EDGE_TOP_FRACTION).toInt() else 0,
            )
            val startMax = minOf(
                clipped.bottom - pad,
                safeBottom,
                if (flushBottom) (edges.height * EDGE_TO_EDGE_BOTTOM_FRACTION).toInt() else maxY,
            )
            if (startMax < startMin) return null

            val effectiveTop = if (flushTop) {
                maxOf(clipped.top, (edges.height * EDGE_TO_EDGE_VISIBLE_TOP_FRACTION).toInt())
            } else {
                clipped.top
            }
            val effectiveBottom = if (flushBottom) {
                minOf(clipped.bottom, (edges.height * EDGE_TO_EDGE_VISIBLE_BOTTOM_FRACTION).toInt())
            } else {
                clipped.bottom
            }
            val effectiveH = (effectiveBottom - effectiveTop).coerceAtLeast(startMax - startMin)
            val targetTravel = (effectiveH * CONTAINER_TRAVEL_FRACTION).toInt()
            if (direction == "down") {
                y1 = startMax
                // End point never triggers the top notification-shade gesture.
                val endMin = (effectiveTop + endPad).coerceIn(0, y1)
                y2 = (y1 - targetTravel).coerceAtLeast(endMin)
            } else {
                y1 = startMin
                // End point never triggers the bottom home gesture.
                val endMax = (effectiveBottom - endPad).coerceIn(y1, maxY)
                y2 = (y1 + targetTravel).coerceAtMost(endMax)
            }
        }
        if (abs(y2 - y1) < MIN_DRAG_TRAVEL_PX) return null
        return VerticalDrag(cx, y1, cx, y2)
    }

    /**
     * Finds the visible uncovered bounds of the primary vertical scrollable container in [snap] for [direction].
     * Searches windows top-to-bottom so a foreground dialog/sheet wins over an obscured background app, and
     * prefers containers that can still scroll in [direction] (excluding horizontal carousels, sliders, and tiny boxes).
     */
    fun findVerticalScrollBounds(snap: ScreenSnapshot, direction: String): Bounds? {
        if (direction != "up" && direction != "down") return null
        if (snap.ownAppInFront || snap.displayWidth <= 0 || snap.displayHeight <= 0) return null
        val roots = if (snap.activeIsSystem) snap.roots else snap.appRoots
        val minH = maxOf(MIN_DRAG_CONTAINER_HEIGHT_PX, snap.displayHeight / 5)
        val minW = snap.displayWidth / 3
        for (root in roots) {
            var bestRect: Bounds? = null
            var bestTier = -1
            var bestArea = 0L
            fun visit(n: UiNode) {
                if (n.visibleToUser && !n.covered && n.enabled && n.scrollable && !n.horizontal &&
                    !n.hasRange && !TreeCompressor.isSeekControl(n) &&
                    n.className?.endsWith("HorizontalScrollView") != true
                ) {
                    val rect = (n.uncovered ?: n.bounds).clippedTo(snap.displayWidth, snap.displayHeight)
                    val w = rect.right - rect.left
                    val h = rect.bottom - rect.top
                    if (w >= minW && h >= minH) {
                        val area = w.toLong() * h.toLong()
                        val canScrollRequested = if (direction == "down") n.moreAfter else n.moreBefore
                        val tier = when {
                            canScrollRequested -> 2
                            n.moreAfter || n.moreBefore -> 1
                            else -> 0
                        }
                        if (tier > bestTier || (tier == bestTier && area > bestArea)) {
                            bestTier = tier
                            bestArea = area
                            bestRect = rect
                        }
                    }
                }
                for (child in n.children) visit(child)
            }
            visit(root)
            if (bestRect != null) return bestRect
        }
        return null
    }

    /**
     * Whether generic ACTION_SCROLL_FORWARD/BACKWARD may be tried when the directional action for [direction]
     * is absent. Only allowed for legacy views that declare neither axis's directional actions—preventing
     * cross-axis scrolling (scrolling a horizontal carousel sideways on "down") and redundant calls at list ends.
     */
    fun allowGenericAccessibilityScroll(
        hasVertical: Boolean,
        hasHorizontal: Boolean,
    ): Boolean = !hasVertical && !hasHorizontal
}
