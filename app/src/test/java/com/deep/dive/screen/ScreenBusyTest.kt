package com.deep.dive.screen

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenBusyTest {
    private fun node(cls: String, text: String? = null, bounds: Bounds = Bounds(0, 0, 100, 100), children: List<UiNode> = emptyList()) =
        UiNode(0, listOf(0), cls, text, null, null, null, bounds, children = children)

    private fun screen(vararg roots: UiNode) = ScreenSnapshot("com.app", 1080, 2400, roots.toList())

    @Test fun progressBarIsBusy() {
        assertTrue(ScreenBusy.isBusy(screen(node("android.widget.FrameLayout", children = listOf(node("android.widget.ProgressBar"))))))
    }

    @Test fun aScreenBetweenTwoAppsIsBusy() {
        // Only the status bar is left while one activity hands over to the next.
        assertTrue(ScreenBusy.isBusy(ScreenSnapshot(null, 1080, 2400, listOf(node("android.widget.TextView", "8:33")))))
    }

    @Test fun loadingTextIsBusy() {
        assertTrue(ScreenBusy.isBusy(screen(node("android.widget.TextView", "불러오는 중…"))))
        assertTrue(ScreenBusy.isBusy(screen(node("android.widget.TextView", "Loading"))))
    }

    @Test fun longTextThatMentionsLoadingIsNotBusy() {
        assertFalse(ScreenBusy.isBusy(screen(node("android.widget.TextView", "어제 앱 loading 속도가 느리다고 했던 거 기억나?"))))
    }

    @Test fun seekBarAndOffscreenSpinnerAreNotBusy() {
        assertFalse(ScreenBusy.isBusy(screen(node("android.widget.SeekBar"), node("android.widget.TextView", "결과 3건"))))
        assertFalse(ScreenBusy.isBusy(screen(node("android.widget.ProgressBar", bounds = Bounds(0, 3000, 100, 3100)))))
        assertFalse(ScreenBusy.isBusy(screen(node("android.widget.ProgressBar", bounds = Bounds(0, 0, 0, 0)))))
    }

    @Test fun coveredContainerDoesNotBlindUncoveredChildren() {
        val childContent = node("android.widget.TextView", "Results ready", Bounds(10, 1800, 400, 1900))
        val coveredRoot = node(
            "android.widget.FrameLayout",
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(childContent),
        ).copy(covered = true)
        assertFalse("uncovered child text must still count as content", ScreenBusy.isBusy(screen(coveredRoot)))

        val childSpinner = node("android.widget.ProgressBar", bounds = Bounds(10, 1800, 100, 1900))
        val coveredBusyRoot = node(
            "android.widget.FrameLayout",
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(childSpinner),
        ).copy(covered = true)
        assertTrue("uncovered spinner inside covered container must still be detected", ScreenBusy.isBusy(screen(coveredBusyRoot)))
    }

    @Test fun statusLabelsExcludeActionsErrorsAndEnteredText() {
        for (label in listOf("Loading failed", "Stop loading", "Downloading", "My loading time", "Connecting dots")) {
            assertFalse(label, ScreenBusy.isBusy(screen(node("TextView", label))))
        }
        assertFalse(ScreenBusy.isBusy(screen(node("EditText", "loading").copy(editable = true))))
        for (status in listOf("Loading results…", "Loading more", "Fetching data", "Refreshing...", "Please wait", "로딩 중…")) {
            assertTrue(status, ScreenBusy.isBusy(screen(node("TextView", status))))
        }
    }

    @Test fun unlabeledSpinnerIsPreservedEvenWhenNoElementsFit() {
        val page = screen(node("ProgressBar"))
        val busy = TreeCompressor.compress(page, maxElements = 0)
        assertTrue(busy.loading)
        assertTrue("still loading" in busy.text)
        val ready = TreeCompressor.compress(page.copy(roots = emptyList()), maxElements = 0)
        assertFalse(ready.loading)
        assertFalse("still loading" in ready.text)
    }
}
