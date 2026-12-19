package com.phoneuse.ui.chat

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TodayDragGestureTest {
    private val down = Offset(80f, 780f)
    private val finger = Offset(96f, 360f)
    private val gesture = TodayDragGesture(down, finger, touchSlop = 8f)

    @Test fun holdingAndReleasingOnRowSevenDoesNotDropOnRowFiveWhenTheEditorClampsScroll() {
        val afterClamp = down - Offset(0f, 240f)
        assertNull(gesture.delta(afterClamp, finger))
        val jitter = Offset(3f, 4f)
        assertNull(gesture.delta(afterClamp + jitter, finger + jitter))
        assertNull(gesture.delta(afterClamp, finger))
    }

    @Test fun theSameHoldCanStartADragAndFollowScrollingEvenWhenTheFingerReturnsToItsStart() {
        val afterClamp = down - Offset(0f, 240f)
        assertNull(gesture.delta(afterClamp, finger))
        val move = Offset(0f, -120f)
        assertEquals(Offset(0f, -360f), gesture.delta(afterClamp + move, finger + move))
        assertEquals(Offset(0f, -480f), gesture.delta(afterClamp + move * 2f, finger + move))
        assertEquals(Offset(0f, -360f), gesture.delta(afterClamp + move, finger))
    }

    @Test fun aSelectedTileOrCornerUsesTheFullDisplacementAfterCrossingTouchSlop() {
        val threshold = Offset(8f, 0f)
        assertNull(gesture.delta(down + threshold, finger + threshold))
        val move = Offset(90f, 120f)
        assertEquals(move, gesture.delta(down + move, finger + move))
    }
}
