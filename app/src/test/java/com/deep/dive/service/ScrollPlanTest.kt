package com.deep.dive.service

import com.deep.dive.screen.Bounds
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ScrollPlanTest {
    // Typical Samsung Galaxy S24 Ultra portrait geometry (FHD+ default).
    private val portrait = EdgeGuard.Edges(width = 1080, height = 2340, side = 90, top = 110, bottom = 140)
    private val landscape = EdgeGuard.Edges(width = 2340, height = 1080, side = 100, top = 80, bottom = 100)

    private fun node(
        bounds: Bounds,
        scrollable: Boolean = false,
        horizontal: Boolean = false,
        moreAfter: Boolean = false,
        moreBefore: Boolean = false,
        uncovered: Bounds? = null,
        covered: Boolean = false,
        enabled: Boolean = true,
        visible: Boolean = true,
        hasRange: Boolean = false,
        className: String = "androidx.recyclerview.widget.RecyclerView",
        windowId: Int = 1,
        children: List<UiNode> = emptyList(),
    ) = UiNode(
        windowId = windowId,
        path = emptyList(),
        className = className,
        text = null,
        contentDescription = null,
        hint = null,
        viewId = null,
        bounds = bounds,
        scrollable = scrollable,
        moreAfter = moreAfter,
        moreBefore = moreBefore,
        horizontal = horizontal,
        enabled = enabled,
        visibleToUser = visible,
        hasRange = hasRange,
        uncovered = uncovered,
        covered = covered,
        children = children,
    )

    @Test fun edgeToEdgeFullScreenListAvoidsFloatingBarsAndAdvancesConsistently() {
        val fullBleed = Bounds(0, 0, 1080, 2340)
        val down = ScrollPlan.verticalDrag(fullBleed, "down", portrait, fromFullDisplay = false)!!
        val up = ScrollPlan.verticalDrag(fullBleed, "up", portrait, fromFullDisplay = false)!!

        // Touch starts stay clear of floating top app bar (<18%) and bottom nav bar (>84%).
        assertEquals(540, down.x1)
        assertEquals(540, down.x2)
        assertTrue("down start ${down.y1} should stay above bottom nav bar", down.y1 <= (portrait.height * 0.85f).toInt())
        assertTrue("down must move upward", down.y2 < down.y1)
        assertTrue("up start ${up.y1} should stay below top app bar", up.y1 >= (portrait.height * 0.17f).toInt())
        assertTrue("up must move downward", up.y2 > up.y1)

        // Travel is deterministic, ~57% of full screen (>50% so vertical ViewPager2 snaps cleanly, <75% so rows overlap).
        val downTravel = down.y1 - down.y2
        val upTravel = up.y2 - up.y1
        assertEquals(downTravel, upTravel)
        assertTrue("travel $downTravel should exceed half display for snap pagers", downTravel > portrait.height / 2)
        assertTrue("travel $downTravel should stay under 70% of full display", downTravel < (portrait.height * 0.70f).toInt())
    }

    @Test fun framedListDragsPredictableSeventyFivePercentOfContainer() {
        val list = Bounds(0, 280, 1080, 2100) // height = 1820
        val down = ScrollPlan.verticalDrag(list, "down", portrait, fromFullDisplay = false)!!
        val up = ScrollPlan.verticalDrag(list, "up", portrait, fromFullDisplay = false)!!

        assertEquals(1365, down.y1 - down.y2)
        assertEquals(1365, up.y2 - up.y1)
        assertTrue(down.y1 < list.bottom && down.y2 > list.top)
        assertTrue(up.y1 > list.top && up.y2 < list.bottom)
    }

    @Test fun listBelowVideoPlayerNeverTouchesTopPlayerInEitherDirection() {
        val comments = Bounds(0, 780, 1080, 2340)
        val down = ScrollPlan.verticalDrag(comments, "down", portrait, fromFullDisplay = false)!!
        val up = ScrollPlan.verticalDrag(comments, "up", portrait, fromFullDisplay = false)!!

        assertTrue("down start ${down.y1} inside comments", down.y1 in comments.top..comments.bottom)
        assertTrue("down end ${down.y2} stays below player", down.y2 > comments.top)
        assertTrue("up start ${up.y1} stays well below player", up.y1 > comments.top + 50)
        assertTrue("up end ${up.y2} stays inside comments", up.y2 < comments.bottom)
    }

    @Test fun listAboveKeyboardUsesUncoveredBoundsOnly() {
        val listAboveIme = Bounds(0, 240, 1080, 1340)
        val down = ScrollPlan.verticalDrag(listAboveIme, "down", portrait, fromFullDisplay = false)!!
        val up = ScrollPlan.verticalDrag(listAboveIme, "up", portrait, fromFullDisplay = false)!!

        assertTrue("down must start above keyboard", down.y1 < listAboveIme.bottom)
        assertTrue("down must stay inside list", down.y2 > listAboveIme.top)
        assertTrue("up must stay above keyboard", up.y2 < listAboveIme.bottom)
        assertEquals(825, down.y1 - down.y2)
        assertEquals(825, up.y2 - up.y1)
    }

    @Test fun shortBottomSheetAndLandscapeStayInsideSafeBounds() {
        val sheet = Bounds(0, 1400, 1080, 2240)
        val sheetDown = ScrollPlan.verticalDrag(sheet, "down", portrait, fromFullDisplay = false)!!
        assertTrue(sheetDown.y1 <= portrait.height - 1 - portrait.bottom)
        assertTrue(sheetDown.y2 >= sheet.top)
        assertEquals(630, sheetDown.y1 - sheetDown.y2)

        val landList = Bounds(0, 150, 2340, 1020) // flush with bottom gesture bar -> trims bottom edge-to-edge band
        val landDown = ScrollPlan.verticalDrag(landList, "down", landscape, fromFullDisplay = false)!!
        assertEquals(1170, landDown.x1)
        assertTrue(landDown.y1 <= (landscape.height * ScrollPlan.EDGE_TO_EDGE_BOTTOM_FRACTION).toInt())
        assertTrue(landDown.y2 > landList.top)
        assertEquals(616, landDown.y1 - landDown.y2)

        val framedLand = Bounds(0, 150, 2340, 920) // height = 770, clear of both bars
        val framedDown = ScrollPlan.verticalDrag(framedLand, "down", landscape, fromFullDisplay = false)!!
        assertEquals(577, framedDown.y1 - framedDown.y2)
    }

    @Test fun fullDisplayFallbackUsesSafeMiddleBand() {
        val display = Bounds(0, 0, 1080, 2340)
        val down = ScrollPlan.verticalDrag(display, "down", portrait, fromFullDisplay = true)!!
        val up = ScrollPlan.verticalDrag(display, "up", portrait, fromFullDisplay = true)!!

        assertEquals(up.y2, down.y1)
        assertEquals(up.y1, down.y2)
        assertTrue(down.y1 <= portrait.height - 1 - portrait.bottom)
        assertTrue(up.y1 >= portrait.top)
        val travel = abs(down.y2 - down.y1)
        assertTrue("fallback travel $travel should be ~62% of display", travel in 1350..1550)
    }

    @Test fun tinyOrInvalidContainersReturnNullForAccessibilityFallback() {
        assertNull(ScrollPlan.verticalDrag(Bounds(0, 500, 1080, 620), "down", portrait, fromFullDisplay = false))
        assertNull(ScrollPlan.verticalDrag(Bounds(0, 0, 1080, 2340), "left", portrait, fromFullDisplay = false))
        assertNull(ScrollPlan.verticalDrag(Bounds(0, 0, 0, 0), "down", portrait, fromFullDisplay = false))
    }

    @Test fun findVerticalScrollBoundsSkipsCarouselsSeekBarsAndRespectsUncoveredAndTopWindow() {
        val carousel = node(Bounds(0, 300, 1080, 900), scrollable = true, horizontal = true, moreAfter = true)
        val hScrollView = node(
            Bounds(0, 300, 1080, 1000),
            scrollable = true,
            moreAfter = true,
            className = "android.widget.HorizontalScrollView",
        )
        val seekBar = node(
            Bounds(0, 300, 1080, 900),
            scrollable = true,
            hasRange = true,
            className = "android.widget.SeekBar",
        )
        val mainList = node(
            Bounds(0, 240, 1080, 2340),
            uncovered = Bounds(0, 240, 1080, 1400),
            scrollable = true,
            moreAfter = true,
        )
        val root = node(Bounds(0, 0, 1080, 2340), children = listOf(carousel, hScrollView, seekBar, mainList))
        val snap = ScreenSnapshot("com.app", 1080, 2340, listOf(root), keyboardVisible = true)

        assertEquals(Bounds(0, 240, 1080, 1400), ScrollPlan.findVerticalScrollBounds(snap, "down"))
    }

    @Test fun findVerticalScrollBoundsPrefersTopWindowDialogAndRequestedDirection() {
        val dialogList = node(Bounds(80, 500, 1000, 1900), scrollable = true, moreAfter = true, windowId = 2)
        val bgList = node(Bounds(0, 200, 1080, 2200), scrollable = true, moreAfter = true, windowId = 1)
        val snapDialog = ScreenSnapshot("com.app", 1080, 2340, listOf(dialogList, bgList))
        assertEquals(Bounds(80, 500, 1000, 1900), ScrollPlan.findVerticalScrollBounds(snapDialog, "down"))

        val inertWrapper = node(Bounds(0, 100, 1080, 2200), scrollable = true, moreAfter = false, moreBefore = false)
        val activeFeed = node(Bounds(0, 400, 1080, 2100), scrollable = true, moreAfter = true, moreBefore = false)
        val snapWrapper = ScreenSnapshot("com.app", 1080, 2340, listOf(inertWrapper.copy(children = listOf(activeFeed))))
        assertEquals(Bounds(0, 400, 1080, 2100), ScrollPlan.findVerticalScrollBounds(snapWrapper, "down"))
        // On "up" neither has moreBefore, so activeFeed (tier 1: has moreAfter) still beats inertWrapper (tier 0).
        assertEquals(Bounds(0, 400, 1080, 2100), ScrollPlan.findVerticalScrollBounds(snapWrapper, "up"))
    }

    @Test fun allowGenericAccessibilityScrollOnlyWhenNoDirectionalActionsDeclared() {
        assertTrue(ScrollPlan.allowGenericAccessibilityScroll(hasVertical = false, hasHorizontal = false))
        assertFalse(ScrollPlan.allowGenericAccessibilityScroll(hasVertical = true, hasHorizontal = false))
        assertFalse(ScrollPlan.allowGenericAccessibilityScroll(hasVertical = false, hasHorizontal = true))
        assertFalse(ScrollPlan.allowGenericAccessibilityScroll(hasVertical = true, hasHorizontal = true))
        assertNotNull(ScrollPlan.verticalDrag(Bounds(0, 200, 1080, 2100), "down", portrait, fromFullDisplay = false))
    }
}
