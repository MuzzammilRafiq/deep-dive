package com.phoneuse.today

import com.phoneuse.today.TodayKind.ALARM
import com.phoneuse.today.TodayKind.EVENTS
import com.phoneuse.today.TodayKind.NOTIFICATIONS
import com.phoneuse.today.TodayKind.PARCELS
import com.phoneuse.today.TodayKind.SPENDING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class TodayReorderTest {
    private val left = TodaySlot(ALARM, 2, 0, 2)
    private val right = TodaySlot(EVENTS, 2, 2, 2)
    private val untouched = TodaySlot(SPENDING, 5, 1, 3)
    private val row = TodayLayout(listOf(left, right, untouched))

    @Test fun movingEitherWayAcrossAFullRowSwapsThePairAndPreservesGaps() {
        val swapped = TodayLayout(listOf(right.copy(col = 0), left.copy(col = 2), untouched))
        assertEquals(swapped, row.previewPlacement(left, left.copy(col = 2)))
        assertEquals(swapped, row.previewPlacement(right, right.copy(col = 0)))
        assertEquals(swapped, row.previewMove(left, rowStep = 0, colStep = 1))
        assertEquals(swapped, row.previewMove(right, rowStep = 0, colStep = -1))
        assertEquals(row, swapped.previewPlacement(left.copy(col = 2), left))
        assertEquals(swapped, TodayLayout.decode(swapped.encode()))
    }

    @Test fun aWideTileCanExchangeRowsWithTwoNeighborsWithoutChangingTheirOrder() {
        val wide = TodaySlot(PARCELS, 0, 0, 4)
        val saved = TodayLayout(listOf(wide, left, right, untouched))
        val expected = TodayLayout(listOf(left.copy(row = 0), right.copy(row = 0), wide.copy(row = 2), untouched))
        assertEquals(expected, saved.previewPlacement(wide, wide.copy(row = 2)))
    }

    @Test fun movingDownOrUpSwapsTwoFullWidthTilesThatFillTheBoard() {
        val upper = TodaySlot(ALARM, 0, 0, TodayLayout.COLUMNS, 3)
        val lower = TodaySlot(EVENTS, upper.height, 0, TodayLayout.COLUMNS, TodayLayout.MAX_ROWS - upper.height)
        val full = TodayLayout(listOf(upper, lower))
        val swapped = TodayLayout(listOf(lower.copy(row = 0), upper.copy(row = lower.height)))

        assertEquals(swapped, full.previewMove(upper, rowStep = 1, colStep = 0))
        assertEquals(swapped, full.previewMove(lower, rowStep = -1, colStep = 0))
        assertNull(full.previewMove(upper, rowStep = -1, colStep = 0))
        assertNull(full.previewMove(lower, rowStep = 1, colStep = 0))
    }

    @Test fun movingDownStopsAtTheFirstAvailableRow() {
        val expected = TodayLayout(listOf(right, left.copy(row = 3), untouched))
        assertEquals(expected, row.previewMove(left, rowStep = 1, colStep = 0))
    }

    @Test fun partialOverlapUsesNearbySpaceAndLeavesUnrelatedTilesAlone() {
        val drop = left.copy(col = 1)
        val preview = row.previewPlacement(left, drop)!!
        assertEquals(listOf(right.copy(row = 1), drop, untouched), preview.slots)
        assertEquals(preview, TodayLayout(row.slots.reversed()).previewPlacement(left, drop))
    }

    @Test fun fullBoardCanShiftATallNeighborAndOneMoreTileToMakeRoom() {
        val picked = TodaySlot(ALARM, 0, 0, 4)
        val tall = TodaySlot(PARCELS, 1, 0, 4, 3)
        val middle = TodaySlot(EVENTS, 4, 0, 4, 2)
        val last = TodaySlot(NOTIFICATIONS, 6, 0, 4)
        val drop = picked.copy(row = 2)
        val layout = TodayLayout(listOf(picked, tall, middle, last))
        assertEquals(listOf(middle.copy(row = 0), drop, tall.copy(row = 3), last), layout.previewPlacement(picked, drop)?.slots)
    }

    @Test fun anImpossibleMoveKeepsTheSavedLayoutIntact() {
        val picked = TodaySlot(ALARM, 0, 0, 4)
        val tall = TodaySlot(EVENTS, 1, 0, 4, 4)
        val layout = TodayLayout(listOf(picked, tall))
        assertNull(layout.previewPlacement(picked, picked.copy(row = 3)))
        assertEquals(listOf(picked, tall), layout.slots)
    }

    @Test fun eachCornerCanGrowDiagonallyAndPushAFacingTileOneRow() {
        val picked = TodaySlot(ALARM, 3, 1, 2)
        val fixed = TodaySlot(SPENDING, 6, 0, 3)
        for (corner in TodayCorner.entries) {
            val dy = if (corner.top) -1 else 1
            val dx = if (corner.left) -1 else 1
            val neighbor = TodaySlot(EVENTS, picked.row + dy, 0, 4)
            val original = TodayLayout(listOf(picked, neighbor, fixed))
            val grown = picked.resized(corner, dx, dy)
            val preview = requireNotNull(original.previewPlacement(picked, grown))
            assertEquals(corner.name, setOf(
                picked.copy(row = if (corner.top) 2 else 3, col = if (corner.left) 0 else 1, width = 3, height = 2),
                neighbor.copy(row = neighbor.row + dy), fixed,
            ), preview.slots.toSet())
            assertSame(original, original.previewPlacement(picked, picked))
            assertEquals(listOf(picked, neighbor, fixed), original.slots)
        }
    }

    @Test fun anEquallyNearHoleInTheDirectionOfGrowthTakesPriority() {
        val picked = TodaySlot(ALARM, 2, 0, 2)
        val neighbor = TodaySlot(EVENTS, 3, 1, 2)
        val original = TodayLayout(listOf(picked, neighbor))
        val grown = picked.resized(TodayCorner.BOTTOM_RIGHT, 0, 1)
        // Both one row down and one column right would clear the new footprint.
        assertEquals(listOf(grown, neighbor.copy(row = 4)), original.previewPlacement(picked, grown)?.slots)
    }

    @Test fun wideningEitherTileInAFullTopRowMovesItsPartnerDown() {
        val pair = listOf(left.copy(row = 0), right.copy(row = 0))
        val original = TodayLayout(pair + untouched)
        for ((picked, partner) in listOf(pair[0] to pair[1], pair[1] to pair[0])) {
            val grown = if (picked.col == 0) picked.resized(TodayCorner.BOTTOM_RIGHT, 1, 0)
                else picked.resized(TodayCorner.TOP_LEFT, -1, 0)
            assertEquals(listOf(grown, partner.copy(row = 1), untouched), original.previewPlacement(picked, grown)?.slots)
        }
    }

    @Test fun growingPastTheNextTileDoesNotPushASecondTileWhenAHoleIsAvailable() {
        val picked = TodaySlot(ALARM, 0, 0, 4)
        val neighbor = TodaySlot(EVENTS, 1, 0, 4)
        val fixed = TodaySlot(PARCELS, 2, 0, 4)
        val original = TodayLayout(listOf(picked, neighbor, fixed))
        val grown = picked.resized(TodayCorner.BOTTOM_LEFT, 0, 1)
        assertEquals(listOf(grown, fixed, neighbor.copy(row = 3)), original.previewPlacement(picked, grown)?.slots)
    }

    @Test fun aPackedBoardCannotGrowATileByDiscardingOrShrinkingANeighbor() {
        val picked = left.copy(row = 0)
        val neighbor = right.copy(row = 0)
        val rest = TodaySlot(PARCELS, 1, 0, 4, TodayLayout.MAX_ROWS - 1)
        val original = TodayLayout(listOf(picked, neighbor, rest))
        assertNull(original.previewPlacement(picked, picked.resized(TodayCorner.TOP_RIGHT, 1, 0)))
        assertEquals(listOf(picked, neighbor, rest), original.slots)
    }

    @Test fun validatesTheGestureOriginAndBoundsAndUsesOrdinaryPlacementForFreeSpace() {
        assertNull(row.previewPlacement(left.copy(row = 0), left))
        assertNull(row.previewPlacement(left, right))
        assertNull(row.previewPlacement(left, left.copy(row = Int.MAX_VALUE)))
        assertSame(row, row.previewPlacement(left, left))
        val free = left.copy(row = 3)
        assertEquals(row.place(left, free), row.previewPlacement(left, free))
        val grown = left.copy(height = 2)
        assertEquals(row.place(left, grown), row.previewPlacement(left, grown))
    }
}
