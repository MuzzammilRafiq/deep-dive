package com.phoneuse.today

import kotlin.math.abs

/** Move to the first reachable stop in a cardinal direction, skipping blocked cells on a packed board. */
internal fun TodayLayout.previewMove(slot: TodaySlot, rowStep: Int, colStep: Int): TodayLayout? {
    require(abs(rowStep) + abs(colStep) == 1)
    if (colStep != 0) {
        // Like a horizontal drag, swap a pair filling the row as a single step.
        val partner = rowPartner(slot)
        if (partner != null && (partner.col - slot.col) * colStep > 0) {
            return previewPlacement(slot, slot.copy(col = partner.col))
        }
    }
    var candidate = slot
    while (true) {
        candidate = candidate.copy(row = candidate.row + rowStep, col = candidate.col + colStep)
        if (!candidate.fitsGrid()) return null
        previewPlacement(slot, candidate)?.let { return it }
    }
}

internal fun TodayLayout.rowPartner(slot: TodaySlot): TodaySlot? {
    if (slot.width * 2 != TodayLayout.COLUMNS) return null
    return slots.firstOrNull {
        it.kind != slot.kind && it.row == slot.row && it.width == slot.width && it.height == slot.height
    }
}

/** Pin the dragged tile to its proposed rectangle and find room for the other tiles at their current sizes. */
internal fun TodayLayout.previewPlacement(original: TodaySlot, destination: TodaySlot): TodayLayout? {
    if (original !in slots || original.kind != destination.kind || !destination.fitsGrid()) return null
    if (original == destination) return this
    if (canPlace(destination)) return place(original, destination)

    val neighbors = slots.filter { it.kind != original.kind }
    val resizing = destination.width != original.width || destination.height != original.height
    if (resizing) {
        val cellsNeeded = destination.width * destination.height + neighbors.sumOf { it.width * it.height }
        if (cellsNeeded > TodayLayout.COLUMNS * TodayLayout.MAX_ROWS) return null
    } else {
        val (covered, untouched) = neighbors.partition { it.overlaps(destination) }
        // A move can swap a group into the footprint the picked tile vacated.
        val swapped = covered.map { neighbor ->
            neighbor.copy(row = neighbor.row + original.row - destination.row, col = neighbor.col + original.col - destination.col)
        }
        if (swapped.all { it.inside(original) && !it.overlaps(destination) }) {
            return orderedLayout(untouched + swapped + destination)
        }
    }

    // At most four neighbors on this board. Prefer leaving an extra tile in place over
    // any saving in travel distance. Among arrangements moving the same number, choose the shortest travel.
    val movePenalty = 1 + neighbors.size * (TodayLayout.COLUMNS + TodayLayout.MAX_ROWS)
    val pushRow = growthDirection(original.row, original.height, destination.row, destination.height)
    val pushCol = growthDirection(original.col, original.width, destination.col, destination.width)
    val choices = neighbors.sortedBy { it.kind }.map { neighbor ->
        buildList {
            for (row in 0..(TodayLayout.MAX_ROWS - neighbor.height)) {
                for (col in 0..(TodayLayout.COLUMNS - neighbor.width)) {
                    val slot = neighbor.copy(row = row, col = col)
                    if (!slot.overlaps(destination)) {
                        val cost = if (slot == neighbor) 0 else movePenalty + slot.distanceTo(neighbor)
                        add(Placement(slot, cost))
                    }
                }
            }
        }.sortedWith(compareBy<Placement> { it.cost }.thenBy {
            // For equally near positions, push along the growing edges. If a horizontal
            // expansion fills the row, try the row below before the one above.
            if (resizing) -((it.slot.row - neighbor.row) * pushRow + (it.slot.col - neighbor.col) * pushCol)
            else it.slot.distanceTo(original)
        }.thenBy { if (resizing && pushRow == 0) -it.slot.row else it.slot.row })
    }.sortedBy { it.size } // Place the most constrained rectangle first.
    if (choices.any { it.isEmpty() }) return null

    val minimumRemaining = IntArray(choices.size + 1)
    for (i in choices.indices.reversed()) minimumRemaining[i] = choices[i].first().cost + minimumRemaining[i + 1]
    val placed = mutableListOf(destination)
    var bestCost = Int.MAX_VALUE
    var best: List<TodaySlot>? = null

    fun search(index: Int, cost: Int) {
        if (index == choices.size) {
            bestCost = cost
            best = placed.toList()
            return
        }
        for ((slot, moveCost) in choices[index]) {
            val total = cost + moveCost
            if (total + minimumRemaining[index + 1] >= bestCost) break
            if (placed.any { it.overlaps(slot) }) continue
            placed.add(slot)
            search(index + 1, total)
            placed.removeAt(placed.lastIndex)
        }
    }

    search(0, 0)
    return best?.let(::orderedLayout)
}

private data class Placement(val slot: TodaySlot, val cost: Int)

private fun growthDirection(start: Int, size: Int, newStart: Int, newSize: Int) = when {
    newStart < start -> -1
    newStart + newSize > start + size -> 1
    else -> 0
}

private fun TodaySlot.inside(area: TodaySlot) = row >= area.row && col >= area.col &&
    row + height <= area.row + area.height && col + width <= area.col + area.width

private fun TodaySlot.distanceTo(other: TodaySlot) = abs(row - other.row) + abs(col - other.col)

private fun orderedLayout(slots: List<TodaySlot>) =
    TodayLayout(slots.sortedWith(compareBy<TodaySlot> { it.row }.thenBy { it.col }))
