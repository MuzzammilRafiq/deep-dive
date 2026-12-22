package com.deep.dive.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeCompressorTest {
    private val full = Bounds(0, 0, 1080, 2520)

    private fun node(
        text: String? = null,
        desc: String? = null,
        cls: String? = "android.view.View",
        b: Bounds = Bounds(0, 0, 100, 100),
        clickable: Boolean = false,
        editable: Boolean = false,
        checkable: Boolean = false,
        password: Boolean = false,
        children: List<UiNode> = emptyList(),
    ) = UiNode(
        windowId = 1, path = emptyList(), className = cls, text = text,
        contentDescription = desc, hint = null, viewId = null, bounds = b,
        clickable = clickable, editable = editable, checkable = checkable,
        password = password, children = children,
    )

    private fun root(vararg kids: UiNode) = node(b = full, children = kids.toList())
    private fun snap(vararg kids: UiNode) =
        ScreenSnapshot("com.android.settings", 1080, 2520, listOf(root(*kids)))

    @Test fun switchLine() {
        val sw = node(text = "다크 모드", cls = "android.widget.Switch", b = Bounds(0, 800, 1080, 824), clickable = true, checkable = true)
        val c = TreeCompressor.compress(ScreenSnapshot("com.android.settings", 1080, 2520, listOf(root(sw))))
        assertEquals("app: com.android.settings | screen 0..1000 x 0..1000", c.text.lines()[0])
        assertTrue(c.text.contains("""[1] Switch "다크 모드" clickable unchecked (500,322)"""))
        assertEquals(sw, c.elements[1])
        assertEquals("다크 모드", c.labels[1])
        assertEquals("com.android.settings", c.packageName)
    }

    @Test fun clickableParentAbsorbsChildText() {
        val child = node(text = "디스플레이", cls = "android.widget.TextView")
        val parent = node(cls = "android.widget.LinearLayout", clickable = true, children = listOf(child))
        val c = TreeCompressor.compress(snap(parent))
        assertEquals(2, c.text.lines().size)
        assertTrue(c.text.contains("""[1] LinearLayout "디스플레이" clickable"""))
        assertEquals(1, c.elements.size)
    }

    @Test fun hiddenControlsDoNotReceiveIndicesOrMakeAnEmptyScreenLookReady() {
        val page = snap(node("Hidden", clickable = true).copy(visibleToUser = false))
        assertTrue(TreeCompressor.compress(page).elements.isEmpty())
        assertTrue(ScreenBusy.isBlank(page))
    }

    @Test fun skipsEmptyAndOffscreenBounds() {
        val empty = node(text = "빈", b = Bounds(10, 10, 10, 50))
        val off = node(text = "밖", b = Bounds(0, 3000, 100, 3100))
        val ok = node(text = "안")
        val c = TreeCompressor.compress(snap(empty, off, ok))
        assertFalse(c.text.contains("빈"))
        assertFalse(c.text.contains("밖"))
        assertTrue(c.text.contains("안"))
        assertEquals(1, c.elements.size)
    }

    @Test fun truncatesLongLabel() {
        val c = TreeCompressor.compress(snap(node(text = "가".repeat(100))))
        assertEquals("가".repeat(77) + "...", c.labels[1])
        assertTrue(c.text.contains("\"" + "가".repeat(77) + "...\""))
    }

    @Test fun truncatesAtMaxElements() {
        val kids = (1..350).map { node(text = "t$it") }.toTypedArray()
        val c = TreeCompressor.compress(snap(*kids), maxElements = 300)
        assertEquals(300, c.elements.size)
        assertEquals("... (50 more elements omitted)", c.text.lines().last())
    }

    @Test fun passwordAndEditableFlags() {
        val e = node(cls = "android.widget.EditText", editable = true, password = true)
        val c = TreeCompressor.compress(snap(e))
        assertTrue(c.text.contains("""[1] EditText "" editable password (46,20)"""))
    }

    @Test fun keyboardHeaderAndMissingClassFallback() {
        val n = node(cls = null, b = Bounds(0, 0, 10, 10), clickable = true)
        val c = TreeCompressor.compress(ScreenSnapshot("p", 10, 20, listOf(n), keyboardVisible = true))
        assertEquals("app: p | screen 0..1000 x 0..1000 | keyboard open", c.text.lines()[0])
        assertTrue(c.text.contains("""[1] View "" clickable (500,250)"""))
    }

    @Test fun fullLabelsKeepUntruncatedText() {
        val long = "가".repeat(116) + "결제하기"
        val c = TreeCompressor.compress(snap(node(text = "  $long ", clickable = true)))
        assertEquals(long, c.fullLabels[1])
        assertEquals(80, c.labels[1]!!.length)
        assertFalse(c.text.contains("결제하기"))
    }

    @Test fun centerIsClippedToDisplay() {
        val c = TreeCompressor.compress(snap(node(text = "아래", b = Bounds(-100, 2400, 300, 2800))))
        assertTrue(c.text, c.text.contains("""[1] View "아래" (139,976)"""))
        assertEquals(150 to 2460, c.tapPoint(1))
    }

    @Test fun truncationNeverSplitsSurrogatePair() {
        val emoji = String(Character.toChars(0x1F600))
        val c = TreeCompressor.compress(snap(node(text = "a".repeat(76) + emoji.repeat(5))))
        val label = c.labels[1]!!
        assertEquals("a".repeat(76) + "...", label)
        assertFalse(label.any { it.isSurrogate() })
    }

    @Test fun aListThatGoesOnSaysSoInItsLineAndTheHeader() {
        val list = UiNode(
            windowId = 1, path = emptyList(), className = "androidx.recyclerview.widget.RecyclerView", text = null,
            contentDescription = "결과", hint = null, viewId = null, bounds = Bounds(0, 200, 1080, 2400),
            scrollable = true, moreAfter = true, moreBefore = true,
        )
        val c = TreeCompressor.compress(snap(list))
        assertTrue(c.text.lines()[0].endsWith(TreeCompressor.LIST_CONTINUES))
        assertTrue(c.text.contains("scrollable more-above more-below"))
        assertTrue(c.listContinues)
    }

    @Test fun aCarouselOrAFinishedListDoesNotSayTheListGoesOn() {
        fun list(more: Boolean, horizontal: Boolean) = UiNode(
            windowId = 1, path = emptyList(), className = "View", text = "목록", contentDescription = null,
            hint = null, viewId = null, bounds = Bounds(0, 200, 1080, 600), scrollable = true,
            moreAfter = more, horizontal = horizontal,
        )
        val carousel = TreeCompressor.compress(snap(list(more = true, horizontal = true)))
        assertFalse(carousel.listContinues)
        assertTrue(carousel.text.contains("more-right"))
        assertFalse(TreeCompressor.compress(snap(list(more = false, horizontal = false))).listContinues)
    }

    @Test fun unlabeledScrollContainerDoesNotAbsorbDescendantTextViews() {
        val longA = "First article paragraph about quarterly revenue growth and product milestones"
        val longB = "Second article paragraph with important details that must never be truncated"
        val childA = UiNode(
            windowId = 1, path = listOf(0, 0), className = "android.widget.TextView", text = longA,
            contentDescription = null, hint = null, viewId = null, bounds = Bounds(20, 100, 1060, 220),
        )
        val childB = UiNode(
            windowId = 1, path = listOf(0, 1), className = "android.widget.TextView", text = longB,
            contentDescription = null, hint = null, viewId = null, bounds = Bounds(20, 240, 1060, 360),
        )
        val scroller = UiNode(
            windowId = 1, path = listOf(0), className = "android.widget.ScrollView", text = null,
            contentDescription = null, hint = null, viewId = null, bounds = Bounds(0, 80, 1080, 2200),
            scrollable = true, moreAfter = true, children = listOf(childA, childB),
        )
        val c = TreeCompressor.compress(snap(scroller))
        assertTrue(c.text, c.text.contains("First article paragraph"))
        assertTrue(c.text, c.text.contains("Second article paragraph"))
        assertEquals("scroller + both child TextViews should be kept separately", 3, c.elements.size)
    }

    @Test fun occlusionRechecksEarlierRectsAfterShrinkingAndRejectsSlivers() {
        // Rect 1 covers top half (0..100); rect 2 covers bottom half (98..200). Together they leave only a <4px sliver.
        val target = Bounds(0, 0, 200, 200)
        val result = Occlusion.visiblePart(target, listOf(Bounds(0, 0, 200, 100), Bounds(0, 98, 200, 200)))
        assertEquals(null, result)
    }

    @Test fun emptyClickableWrapperSupersededByOverlappingActionableChildIsSkipped() {
        val innerBtn = node(text = "Subscribe", cls = "android.widget.Button", b = Bounds(100, 200, 500, 300), clickable = true)
        val wrapper = node(cls = "android.widget.FrameLayout", b = Bounds(96, 198, 504, 302), clickable = true, children = listOf(innerBtn))
        val leafIcon = node(cls = "android.widget.ImageView", b = Bounds(10, 10, 90, 90), clickable = true)
        val smallMenu = node(desc = "More", cls = "android.widget.ImageButton", b = Bounds(960, 420, 1040, 500), clickable = true)
        val largeCard = node(cls = "android.widget.LinearLayout", b = Bounds(20, 400, 1060, 700), clickable = true, children = listOf(smallMenu))
        val c = TreeCompressor.compress(snap(wrapper, leafIcon, largeCard))
        assertEquals(listOf("Subscribe", "", "", "More"), c.labels.values.toList())
        assertFalse("redundant empty wrapper must be dropped", c.elements.values.any { it === wrapper })
        assertTrue("unlabeled leaf icon button must be kept", c.elements.values.any { it === leafIcon })
        assertTrue("large clickable card with small corner button must be kept", c.elements.values.any { it === largeCard })
    }

    @Test fun compositeParentLabelAbsorbsBoundaryChildWithoutHidingPartialOrTruncatedText() {
        val dupWord = node(text = "Home", cls = "android.widget.TextView", b = Bounds(10, 100, 200, 160))
        val tab = node(
            desc = "Home, Tab 1 of 4", cls = "android.widget.LinearLayout", b = Bounds(10, 100, 200, 160),
            clickable = true, children = listOf(dupWord),
        )
        val partial = node(text = "Set", cls = "android.widget.TextView", b = Bounds(10, 200, 200, 260))
        val settingsBtn = node(
            desc = "Settings", cls = "android.widget.Button", b = Bounds(10, 200, 200, 260),
            clickable = true, children = listOf(partial),
        )
        val tailChild = node(text = "HiddenTail", cls = "android.widget.TextView", b = Bounds(10, 300, 200, 360))
        val truncatedParent = node(
            desc = "a".repeat(82) + " HiddenTail", cls = "android.widget.Button", b = Bounds(10, 300, 200, 360),
            clickable = true, children = listOf(tailChild),
        )
        val c = TreeCompressor.compress(snap(tab, settingsBtn, truncatedParent))
        assertFalse("child 'Home' already in composite parent should be absorbed", c.elements.values.any { it === dupWord })
        assertTrue("partial word 'Set' inside 'Settings' must not be absorbed", c.elements.values.any { it === partial })
        assertTrue("child text past 80-char truncation cutoff must remain visible", c.elements.values.any { it === tailChild })
    }

    @Test fun clippedToFastPathAndSnapshotCompressionCacheWorkWithoutChangingValues() {
        val inside = Bounds(10, 20, 300, 400)
        org.junit.Assert.assertSame(inside, inside.clippedTo(1080, 2520))
        val coords = ScreenCoordinates(1080, 2520)
        assertEquals(coords.model(540, 1260), coords.modelX(540) to coords.modelY(1260))

        val s = snap(node(text = "Play", clickable = true))
        val first = TreeCompressor.compress(s)
        val second = TreeCompressor.compress(s)
        val apps = TreeCompressor.compressApps(s)
        org.junit.Assert.assertSame(first, second)
        org.junit.Assert.assertSame(first, apps)
    }
}
