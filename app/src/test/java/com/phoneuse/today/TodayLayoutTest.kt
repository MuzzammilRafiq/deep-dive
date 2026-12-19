package com.phoneuse.today

import com.phoneuse.today.TodayKind.ALARM
import com.phoneuse.today.TodayKind.EVENTS
import com.phoneuse.today.TodayKind.NOTIFICATIONS
import com.phoneuse.today.TodayKind.PARCELS
import com.phoneuse.today.TodayKind.SPENDING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TodayLayoutTest {
    private val pair = TodayLayout(listOf(TodaySlot(ALARM, 0, 0, 2), TodaySlot(EVENTS, 0, 2, 2)))

    @Test fun theDefaultGridPlacesAllFiveKindsOnPhoneAndWideHomes() {
        val firstRows = listOf(TodaySlot(PARCELS, 0, 0, 4), TodaySlot(ALARM, 1, 0, 2), TodaySlot(NOTIFICATIONS, 1, 2, 2))
        assertEquals(firstRows + listOf(TodaySlot(EVENTS, 2, 0, 4), TodaySlot(SPENDING, 3, 0, 4)), TodayLayout.default(false).slots)
        assertEquals(firstRows + listOf(TodaySlot(EVENTS, 2, 0, 2), TodaySlot(SPENDING, 2, 2, 2)), TodayLayout.default(true).slots)
    }

    @Test fun aCornerResizeSavesTheDisplacedNeighborAndPreservesIndependentChanges() {
        val parcels = TodaySlot(PARCELS, 3, 0, 2)
        val before = TodayLayout(pair.slots + parcels)
        val (alarm, events) = pair.slots
        val grown = alarm.resized(TodayCorner.BOTTOM_RIGHT, 1, 1)
        val preview = requireNotNull(before.previewPlacement(alarm, grown))
        val concurrent = before.move(PARCELS, 3, 2)
        assertEquals(listOf(grown, events.copy(row = 2), parcels.copy(col = 2)),
            concurrent.applyPlacement(before, preview).slots)

        for (stale in listOf(before.remove(EVENTS), before.move(EVENTS, 4, 2), before.move(ALARM, 2, 0))) {
            assertSame(stale, stale.applyPlacement(before, preview))
        }
    }

    @Test fun anotherTileCanClaimTheDestinationBeforeTheGestureSaves() {
        val alarm = pair.slots.first()
        val preview = requireNotNull(pair.previewPlacement(alarm, alarm.copy(row = 2)))
        val occupied = pair.move(EVENTS, 2, 0)
        assertSame(occupied, occupied.applyPlacement(pair, preview))
    }

    @Test fun moveLeavesGapsAndCanOverlapItsOldPosition() {
        val layout = pair.move(ALARM, 3, 1)
        assertEquals(listOf(TodaySlot(EVENTS, 0, 2, 2), TodaySlot(ALARM, 3, 1, 2)), layout.slots)
        assertTrue(layout.canPlace(ALARM, 3, 0, 2))
        assertFalse(layout.canPlace(ALARM, 0, 1, 2))
        assertEquals(layout, layout.move(ALARM, 0, 1))
        assertEquals(layout, layout.move(ALARM, 7, 0))
        assertEquals(layout, layout.move(ALARM, 0, Int.MAX_VALUE))
        assertEquals(TodaySlot(ALARM, 3, 0, 2), layout.move(ALARM, 3, 0).slots.last())
    }

    @Test fun resizingTheRightCardAnchorsItInTheSameRowAndRehomesOnlyItsNeighbor() {
        val withLowerCard = pair.put(PARCELS, 4).move(PARCELS, 2, 0)
        val resized = withLowerCard.resize(EVENTS, 4)
        assertEquals(
            listOf(TodaySlot(EVENTS, 0, 0, 4), TodaySlot(ALARM, 1, 0, 2), TodaySlot(PARCELS, 2, 0, 4)),
            resized.slots,
        )
        assertEquals(resized, resized.put(EVENTS, 4))
        assertEquals(TodaySlot(EVENTS, 0, 0, 3), resized.resize(EVENTS, 3).slots.first())
        assertEquals(TodaySlot(EVENTS, 0, 0, 2), resized.resize(EVENTS, 2).slots.first())
    }

    @Test fun growingOnTheLastRowUsesTheFirstFreeSpaceAbove() {
        val last = TodayLayout.MAX_ROWS - 1
        val layout = pair.move(ALARM, last, 0).move(EVENTS, last, 2).resize(ALARM, 4)
        assertEquals(listOf(TodaySlot(EVENTS, 0, 0, 2), TodaySlot(ALARM, last, 0, 4)), layout.slots)
    }

    @Test fun draggingEachCornerKeepsItsOppositeCornerFixed() {
        val slot = TodaySlot(ALARM, 2, 1, 2, 2)
        assertEquals(TodaySlot(ALARM, 1, 0, 3, 3), slot.resized(TodayCorner.TOP_LEFT, -1, -1))
        assertEquals(TodaySlot(ALARM, 1, 1, 3, 3), slot.resized(TodayCorner.TOP_RIGHT, 1, -1))
        assertEquals(TodaySlot(ALARM, 2, 0, 3, 3), slot.resized(TodayCorner.BOTTOM_LEFT, -1, 1))
        assertEquals(TodaySlot(ALARM, 2, 1, 3, 3), slot.resized(TodayCorner.BOTTOM_RIGHT, 1, 1))
    }

    @Test fun resizingClampsEachAxisIndependentlyAtTheEdgesAndMinimumSize() {
        val slot = TodaySlot(ALARM, 2, 1, 2, 2)
        assertEquals(TodaySlot(ALARM, 0, 0, 3, 4), slot.resized(TodayCorner.TOP_LEFT, Int.MIN_VALUE, Int.MIN_VALUE))
        assertEquals(TodaySlot(ALARM, 3, 1, 2, 1), slot.resized(TodayCorner.TOP_LEFT, Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(TodaySlot(ALARM, 2, 1, 3, 1), slot.resized(TodayCorner.BOTTOM_RIGHT, Int.MAX_VALUE, Int.MIN_VALUE))
        assertEquals(TodaySlot(ALARM, 2, 1, 2, TodayLayout.MAX_ROWS - 2), slot.resized(TodayCorner.BOTTOM_RIGHT, Int.MIN_VALUE, Int.MAX_VALUE))
    }

    @Test fun movingAndResizingUseTheWholeRectangleAndKeepOtherTilesInPlace() {
        val alarm = TodaySlot(ALARM, 0, 0, 2, 2)
        val events = TodaySlot(EVENTS, 2, 2, 2, 2)
        val layout = TodayLayout(listOf(alarm, events))
        val expanded = alarm.resized(TodayCorner.BOTTOM_RIGHT, 1, 1)
        assertFalse(layout.canPlace(expanded))
        assertEquals(layout, layout.place(alarm, expanded))
        assertFalse(layout.canPlace(ALARM, 1, 1, 2))
        assertEquals(layout, layout.move(ALARM, 1, 1))
        val shifted = alarm.copy(row = 1)
        assertEquals(listOf(shifted, events), layout.move(ALARM, 1, 0).slots)
        val wide = alarm.resized(TodayCorner.BOTTOM_RIGHT, 1, 0)
        val resized = layout.place(alarm, wide)
        assertEquals(listOf(wide, events), resized.slots)
        assertEquals(resized, resized.place(alarm, shifted))
        assertEquals(resized.remove(ALARM), resized.remove(ALARM).place(alarm, shifted))
        assertEquals(TodaySlot(SPENDING, 2, 0, 2), resized.put(SPENDING, 2).slots[1])
    }

    @Test fun oldSlotsDefaultToOneRowAndTallSlotsSurviveReopening() {
        val saved = """{"known":["PARCELS","ALARM","EVENTS","SPENDING","NOTIFICATIONS"],"slots":[
            {"kind":"ALARM","row":3,"col":1,"width":2}]}"""
        val old = TodaySlot(ALARM, 3, 1, 2)
        val layout = TodayLayout.decode(saved)
        assertEquals(listOf(old), layout.slots)
        val updated = layout.place(old.resized(TodayCorner.TOP_LEFT, -1, -2))
        assertEquals(listOf(TodaySlot(ALARM, 1, 0, 3, 3)), TodayLayout.decode(updated.encode()).slots)
    }

    @Test fun addingFillsTheFirstFittingHoleAndRemovingAllStaysEmpty() {
        val withGap = pair.move(ALARM, 3, 0)
        assertEquals(TodaySlot(NOTIFICATIONS, 0, 0, 2), withGap.put(NOTIFICATIONS, 2).slots.first())
        val empty = pair.remove(ALARM).remove(EVENTS)
        assertTrue(empty.slots.isEmpty())
        assertEquals(empty, TodayLayout.decode(empty.encode()))
        assertEquals(listOf(TodaySlot(SPENDING, 0, 0, 4)), empty.put(SPENDING, 4).slots)
        assertEquals(withGap, TodayLayout.decode(withGap.encode()))
    }

    @Test fun upgradeAddsOnlyNewKindsAndLeavesAnExistingGapAndHiddenKindsAlone() {
        // The previous release knew everything except Notifications. Its user hid both Spending and Parcels.
        val saved = """{"known":["PARCELS","ALARM","EVENTS","SPENDING","OLD_KIND"],"slots":[
            {"kind":"OLD_KIND","row":0,"col":0,"width":2},
            {"kind":"ALARM","row":0,"col":2,"width":2},
            {"kind":"EVENTS","row":3,"col":0,"width":4,"height":2}]}"""
        val layout = TodayLayout.decode(saved)
        assertEquals(
            listOf(TodaySlot(ALARM, 0, 2, 2), TodaySlot(EVENTS, 3, 0, 4, 2), TodaySlot(NOTIFICATIONS, 5, 0, 4)),
            layout.slots,
        )
        assertEquals(layout, TodayLayout.decode(layout.encode()))
    }

    @Test fun aLayoutFromANewerVersionKeepsKnownTilesThroughTheSeventhRow() {
        val saved = """{"known":["PARCELS","ALARM","NOTIFICATIONS","EVENTS","SPENDING","FUTURE_KIND"],"slots":[
            {"kind":"FUTURE_KIND","row":0,"col":0,"width":2},
            {"kind":"EVENTS","row":0,"col":2,"width":2,"height":6},
            {"kind":"ALARM","row":6,"col":0,"width":4}]}"""
        val layout = TodayLayout.decode(saved)
        assertEquals(listOf(TodaySlot(EVENTS, 0, 2, 2, 6), TodaySlot(ALARM, 6, 0, 4)), layout.slots)
        assertEquals(layout, layout.move(ALARM, 7, 0))
        assertEquals(layout, TodayLayout.decode(layout.encode()))
    }

    @Test fun upgradeLeavesNewTilesInThePickerWhenAllSevenRowsAreFull() {
        val saved = """{"known":["PARCELS","ALARM","EVENTS","SPENDING"],"slots":[
            {"kind":"EVENTS","row":0,"col":0,"width":4,"height":7}]}"""
        val layout = TodayLayout.decode(saved)
        val events = TodaySlot(EVENTS, 0, 0, 4, 7)
        assertEquals(listOf(events), layout.slots)
        assertEquals(layout, layout.put(NOTIFICATIONS, 2))

        val smaller = events.copy(height = 6)
        val updated = layout.place(smaller).put(NOTIFICATIONS, 4)
        assertEquals(listOf(smaller, TodaySlot(NOTIFICATIONS, 6, 0, 4)), updated.slots)
    }

    @Test fun invalidSavedSlotsCannotOverlapOrPushCardsOutsideTheBoard() {
        val saved = """{"known":["PARCELS","ALARM","NOTIFICATIONS","EVENTS","SPENDING"],"slots":[
            {"kind":"ALARM","row":0,"col":0,"width":2,"height":2},
            {"kind":"ALARM","row":1,"col":0,"width":2},
            {"kind":"EVENTS","row":1,"col":1,"width":2},
            {"kind":"NOTIFICATIONS","row":2,"col":0,"width":2,"height":2147483647},
            {"kind":"SPENDING","row":0,"col":2147483647,"width":4},
            {"kind":"PARCELS","row":-1,"col":0,"width":4}]}"""
        assertEquals(listOf(TodaySlot(ALARM, 0, 0, 2, 2)), TodayLayout.decode(saved).slots)
        assertTrue(TodayLayout.decode("truncated").slots.isEmpty())
        assertTrue(TodayLayout.decode("""{"known":[],"slots":[]}""").slots.isEmpty())
        assertTrue(TodayLayout.decode("""{"known":["GARBLED"],"slots":[]}""").slots.isEmpty())
    }
}
