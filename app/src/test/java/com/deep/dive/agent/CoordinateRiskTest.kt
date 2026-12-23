package com.deep.dive.agent

import com.deep.dive.model.InputItem
import com.deep.dive.risk.RiskCategory
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Coordinate taps and swipes are judged on the live node, its clickable container and nearby text. */
class CoordinateRiskTest {
    private fun node(
        path: List<Int>,
        bounds: Bounds,
        text: String? = null,
        desc: String? = null,
        className: String = "android.view.View",
        clickable: Boolean = false,
        children: List<UiNode> = emptyList(),
    ) = UiNode(
        windowId = 0, path = path, className = className, text = text, contentDescription = desc, hint = null,
        viewId = null, bounds = bounds, clickable = clickable, children = children,
    )

    private fun snap(pkg: String, vararg roots: UiNode) = ScreenSnapshot(pkg, 1080, 2400, roots.toList(), density = 2.75f)

    private fun call(name: String, args: String) = InputItem.FunctionCall("c1", name, args)

    private suspend fun run(s: ScreenSnapshot, name: String, args: String): Pair<FakeUserGate, FakeDeviceController> {
        val dev = FakeDeviceController(listOf(s))
        val gate = FakeUserGate().apply { confirmResult = false }
        ToolExecutor(dev, gate).execute(call(name, args), TreeCompressor.compress(s))
        return gate to dev
    }

    private val filler = listOf(
        node(listOf(0), Bounds(0, 0, 1080, 100), text = "상단", clickable = true),
        node(listOf(1), Bounds(0, 2200, 1080, 2300), text = "하단", clickable = true),
    )

    @Test fun unlabeledPointInAPayAppConfirmsAsMoney() = runTest {
        val s = snap("viva.republica.toss", *filler.toTypedArray())
        val (gate, dev) = run(s, "tap", """{"x":500,"y":500}""")
        assertEquals(RiskCategory.MONEY, gate.confirms.single().first)
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    @Test fun unlabeledButtonNextToPayTextConfirms() = runTest {
        val s = snap(
            "com.shop",
            *filler.toTypedArray(),
            node(listOf(2), Bounds(100, 1000, 300, 1100), className = "android.widget.ImageButton", clickable = true),
            node(listOf(3), Bounds(320, 1000, 900, 1100), text = "10,000원 결제하기"),
        )
        val (gate, dev) = run(s, "tap", """{"x":185,"y":438}""")
        assertEquals(RiskCategory.MONEY, gate.confirms.single().first)
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    @Test fun unlabeledIndexTapNextToDeleteTextConfirms() = runTest {
        val s = snap(
            "com.notes",
            *filler.toTypedArray(),
            node(listOf(2), Bounds(100, 1000, 300, 1100), className = "android.widget.ImageButton", clickable = true),
            node(listOf(3), Bounds(320, 1000, 900, 1100), text = "메모 영구 삭제"),
        )
        val screen = TreeCompressor.compress(s)
        val index = screen.elements.entries.first { it.value.className == "android.widget.ImageButton" }.key
        val (gate, _) = run(s, "tap", """{"index":$index}""")
        assertEquals(RiskCategory.DELETE, gate.confirms.single().first)
    }

    @Test fun inAWebViewOnlyATextlessNodeLooksAround() = runTest {
        // The deepest node and its container decide; the radius counts only when that node has no text.
        val web = node(
            listOf(2), Bounds(0, 200, 1080, 2100), className = "android.webkit.WebView",
            children = listOf(
                node(listOf(2, 0), Bounds(100, 1000, 500, 1100), text = "다음", clickable = true),
                node(listOf(2, 1), Bounds(600, 1000, 980, 1100), clickable = true),
                node(listOf(2, 2), Bounds(100, 1150, 980, 1250), text = "총 32,000원 결제"),
            ),
        )
        val s = snap("com.browser", *filler.toTypedArray(), web)
        val (labeled, _) = run(s, "tap", """{"x":278,"y":438}""")
        assertTrue(labeled.confirms.toString(), labeled.confirms.isEmpty())
        val (bare, _) = run(s, "tap", """{"x":741,"y":438}""")
        assertEquals(RiskCategory.MONEY, bare.confirms.single().first)
    }

    @Test fun anOrdinarySwipeIgnoresPayTextElsewhere() = runTest {
        // A swipe judges its start element and container only, never the text around it.
        val s = snap(
            "com.shop",
            *filler.toTypedArray(),
            node(listOf(2), Bounds(0, 300, 1080, 2100), className = "android.webkit.WebView"),
            node(listOf(3), Bounds(100, 1100, 900, 1160), text = "결제하기"),
        )
        val (gate, dev) = run(s, "swipe", """{"x1":500,"y1":417,"x2":500,"y2":167}""")
        assertTrue(gate.confirms.toString(), gate.confirms.isEmpty())
        assertTrue(dev.calls.any { it.startsWith("swipe") })
    }

    @Test fun theRadiusIsAPhysicalSize() {
        // 96dp at the display's density, not a share of the screen width (the unfolded Fold is wide).
        assertEquals(192.0, PointRisk.radiusPx(2f), 0.01)
        assertEquals(288.0, PointRisk.radiusPx(3f), 0.01)
    }

    @Test fun onTheUnfoldedFoldDistantTextDoesNotCount() = runTest {
        // About 300px away at density 2.3 is ~130dp: outside the radius, though the old width-based one reached it.
        val fold = ScreenSnapshot(
            "com.shop", 1812, 2176,
            listOf(
                node(listOf(0), Bounds(0, 0, 1812, 100), text = "상단", clickable = true),
                node(listOf(1), Bounds(100, 1000, 300, 1100), className = "android.widget.ImageButton", clickable = true),
                node(listOf(2), Bounds(600, 1000, 1200, 1100), text = "결제하기"),
            ),
            density = 2.3f,
        )
        val (gate, _) = run(fold, "tap", """{"x":110,"y":483}""")
        assertTrue(gate.confirms.toString(), gate.confirms.isEmpty())
    }

    @Test fun containerTextDecidesForAPointOnItsUnlabeledPart() = runTest {
        val row = node(
            listOf(2), Bounds(0, 1000, 1080, 1200), desc = "항목", clickable = true,
            children = listOf(node(listOf(2, 0), Bounds(600, 1000, 1080, 1200), text = "주문 취소")),
        )
        val s = snap("com.shop", *filler.toTypedArray(), row)
        val (gate, _) = run(s, "tap", """{"x":93,"y":458}""")
        assertEquals(RiskCategory.MONEY, gate.confirms.single().first)
    }

    @Test fun longSwipeFromSlideToPayConfirms() = runTest {
        val slider = node(
            listOf(2), Bounds(0, 1800, 1080, 1950), desc = "슬라이더", clickable = true,
            children = listOf(node(listOf(2, 0), Bounds(300, 1800, 800, 1950), text = "밀어서 결제")),
        )
        val s = snap("com.shop", *filler.toTypedArray(), slider)
        val (gate, dev) = run(s, "swipe", """{"x1":93,"y1":781,"x2":926,"y2":781}""")
        assertEquals(RiskCategory.MONEY, gate.confirms.single().first)
        assertTrue(dev.calls.none { it.startsWith("swipe") })
    }

    @Test fun harmlessUnlabeledPointAndLongSwipeGoThrough() = runTest {
        val s = snap(
            "com.news",
            *filler.toTypedArray(),
            node(listOf(2), Bounds(100, 1000, 300, 1100), className = "android.widget.ImageButton", clickable = true),
            node(listOf(3), Bounds(100, 1800, 900, 1900), text = "오늘의 뉴스"),
            // Risky text far away (> 150dp) from the point does not count.
            node(listOf(4), Bounds(100, 2120, 900, 2190), text = "구독 결제"),
        )
        val (gate, dev) = run(s, "tap", """{"x":185,"y":438}""")
        assertTrue(gate.confirms.toString(), gate.confirms.isEmpty())
        assertTrue(dev.calls.contains("tap(200,1051)"))
        val (gate2, dev2) = run(s, "swipe", """{"x1":463,"y1":771,"x2":463,"y2":250}""")
        assertTrue(gate2.confirms.isEmpty())
        assertTrue(dev2.calls.any { it.startsWith("swipe") })
    }

    @Test fun swipeOnLargeClickablePageWrapperIgnoresUnrelatedNestedBuyButtons() = runTest {
        val buyPromo = node(listOf(2, 0, 0), Bounds(420, 1500, 1040, 1650), text = "Buy for ₹2,949 with bank card", clickable = true)
        val addToCart = node(listOf(2, 0, 1), Bounds(420, 1900, 1040, 2020), text = "Add to cart", clickable = true)
        val wrapper = node(
            listOf(2, 0), Bounds(0, 300, 1080, 2100), desc = "Colour: Chocolate", clickable = true,
            children = listOf(buyPromo, addToCart),
        )
        val web = node(
            listOf(2), Bounds(0, 300, 1080, 2100), className = "android.webkit.WebView",
            children = listOf(wrapper),
        ).copy(scrollable = true)
        val s = snap("com.shop", *filler.toTypedArray(), web)

        // Swiping from empty space inside the full-page clickable wrapper must not sweep up distant Buy buttons.
        val (swipeGate, swipeDev) = run(s, "swipe", """{"x1":450,"y1":750,"x2":450,"y2":200}""")
        assertTrue(swipeGate.confirms.toString(), swipeGate.confirms.isEmpty())
        assertTrue(swipeDev.calls.any { it.startsWith("swipe") })

        // Directly touching the Buy button itself still confirms as MONEY.
        val (tapGate, tapDev) = run(s, "tap", """{"x":650,"y":656}""")
        assertEquals(RiskCategory.MONEY, tapGate.confirms.single().first)
        assertTrue(tapDev.calls.none { it.startsWith("tap") })
    }

    @Test fun tapOnCardTitleIgnoresSeparateNestedBuyButtonInsideCard() = runTest {
        val title = node(listOf(2, 0), Bounds(40, 420, 680, 520), text = "Wireless Earbuds")
        val buyBtn = node(listOf(2, 1), Bounds(700, 640, 1040, 740), text = "Buy now", clickable = true)
        val card = node(
            listOf(2), Bounds(20, 400, 1060, 780), clickable = true,
            children = listOf(title, buyBtn),
        )
        val s = snap("com.shop", *filler.toTypedArray(), card)

        val (openGate, openDev) = run(s, "tap", """{"x":200,"y":196}""")
        assertTrue(openGate.confirms.toString(), openGate.confirms.isEmpty())
        assertTrue(openDev.calls.any { it.startsWith("tap") })

        val (buyGate, buyDev) = run(s, "tap", """{"x":800,"y":288}""")
        assertEquals(RiskCategory.MONEY, buyGate.confirms.single().first)
        assertTrue(buyDev.calls.none { it.startsWith("tap") })
    }
}
