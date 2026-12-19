package com.phoneuse.ui.chat

import com.phoneuse.today.TodayKind
import com.phoneuse.today.TodayLayout
import com.phoneuse.today.TodayTile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TodayEventsTileTest {
    private val first = TodayTile.Events.Item("13:00", "Check-in", 1L)
    private val second = TodayTile.Events.Item("16:05", "Train", 2L)

    @Test fun bothDefaultLayoutsKeepSeparateRowsForTwoEvents() {
        val events = TodayTile.Events(listOf(first, second))
        for (wide in listOf(false, true)) {
            val slot = TodayLayout.default(wide).slots.single { it.kind == TodayKind.EVENTS }
            assertNull(events.featuredEvent(slot.width, slot.height))
        }
    }

    @Test fun onlyTheCompactTileHighlightsALoneEvent() {
        val events = TodayTile.Events(listOf(first))
        assertEquals(first, events.featuredEvent(2, 1))
        assertNull(events.featuredEvent(4, 1))
        assertNull(events.featuredEvent(2, 2))
    }
}
