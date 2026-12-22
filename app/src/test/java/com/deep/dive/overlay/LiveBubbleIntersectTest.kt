package com.deep.dive.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveBubbleIntersectTest {
    @Test fun collapsedBubbleChecksBothXAndYBounds() {
        // Right-edge 180px orb at x=1260..1440, y=500..680 with 72px margin.
        val left = 1260
        val top = 500
        val size = 180
        val margin = 72

        // Opposite-side (top-left) tap at the exact same Y band does not intersect the collapsed orb.
        assertFalse(
            LiveBubbleOverlay.bubbleMayIntersect(
                starts = listOf(100 to 560),
                left = left, top = top, width = size, height = size, minOrbPx = size, marginPx = margin, expanded = false,
            ),
        )
        // Tap inside the orb or its margin intersects.
        assertTrue(
            LiveBubbleOverlay.bubbleMayIntersect(
                starts = listOf(1200 to 560),
                left = left, top = top, width = size, height = size, minOrbPx = size, marginPx = margin, expanded = false,
            ),
        )
        // Tap directly below outside Y margin does not intersect.
        assertFalse(
            LiveBubbleOverlay.bubbleMayIntersect(
                starts = listOf(1300 to 800),
                left = left, top = top, width = size, height = size, minOrbPx = size, marginPx = margin, expanded = false,
            ),
        )
    }

    @Test fun expandedBubbleChecksFullHorizontalBandAndEmptyStartsAlwaysIntersect() {
        assertTrue(
            LiveBubbleOverlay.bubbleMayIntersect(
                starts = listOf(100 to 560),
                left = 1260, top = 500, width = 180, height = 180, minOrbPx = 180, marginPx = 72, expanded = true,
            ),
        )
        assertFalse(
            LiveBubbleOverlay.bubbleMayIntersect(
                starts = listOf(100 to 900),
                left = 1260, top = 500, width = 180, height = 180, minOrbPx = 180, marginPx = 72, expanded = true,
            ),
        )
        assertTrue(
            LiveBubbleOverlay.bubbleMayIntersect(
                starts = emptyList(),
                left = 1260, top = 500, width = 180, height = 180, minOrbPx = 180, marginPx = 72, expanded = false,
            ),
        )
    }
}
