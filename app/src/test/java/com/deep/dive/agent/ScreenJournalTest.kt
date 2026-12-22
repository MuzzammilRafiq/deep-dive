package com.deep.dive.agent

import com.deep.dive.model.InputItem
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenJournalTest {
    private fun screen(vararg texts: String) = TreeCompressor.compress(
        ScreenSnapshot(
            "viva.republica.toss", 1080, 2400,
            texts.mapIndexed { i, t ->
                UiNode(
                    windowId = 0, path = listOf(i), className = "Button", text = t, contentDescription = null,
                    hint = null, viewId = null, bounds = Bounds(0, 100 + i * 100, 500, 160 + i * 100), clickable = true,
                )
            },
        ),
    )

    @Test fun tabsVisitedBackAndForthAreNamed() {
        val j = ScreenJournal()
        val assets = screen("자산", "수익", "총자산 1,234,000원")
        val profit = screen("자산", "수익", "수익률 +3.2%")
        assertNull(j.revisit(1, "탭: 수익", profit))
        assertNull(j.revisit(2, "탭: 자산", assets))
        assertEquals(
            "Seen before: this screen looks the same as after step 1 (탭: 수익) (2 visits).",
            j.revisit(3, "탭: 수익", profit),
        )
    }

    @Test fun livePricesDoNotMakeAScreenNew() {
        val j = ScreenJournal()
        j.revisit(1, "탭: 새로고침", screen("삼성전자", "70,100원"))
        assertEquals(
            "Seen before: this screen looks the same as after step 1 (탭: 새로고침) (2 visits).",
            j.revisit(2, "탭: 새로고침", screen("삼성전자", "70,300원")),
        )
    }

    @Test fun manyVisitsNameTheLatestFour() {
        val j = ScreenJournal()
        val s = screen("자산")
        for (i in 1..6) j.revisit(i, "탭 $i", s)
        assertEquals(
            "Seen before: this screen looks the same as after step 3 (탭 3), step 4 (탭 4), step 5 (탭 5), step 6 (탭 6) and 2 more (7 visits).",
            j.revisit(7, "탭 7", s),
        )
    }

    // The home-screen loop: tapping the page indicator flips between two pages, round after round.
    @Test fun theSameStepFromTheSameScreenToTheSameScreenIsCalledALoop() {
        val j = ScreenJournal()
        val p3 = screen("4 페이지 중 3 페이지입니다", "취업알바")
        val p4 = screen("4 페이지 중 4 페이지입니다", "게임")
        assertNull(j.revisit(1, "탭: 페이지 표시", p4, from = p3))
        assertNull(j.revisit(2, "탭: 페이지 표시", p3, from = p4).takeIf { it?.contains("Loop") == true })
        val third = j.revisit(3, "탭: 페이지 표시", p4, from = p3)!!
        assertTrue(third, third.contains("Loop: step 1 did the same"))
        assertNull(j.loopRefusal("탭: 페이지 표시", p4))
        j.revisit(4, "탭: 페이지 표시", p3, from = p4)
        val refusal = j.loopRefusal("탭: 페이지 표시", p3)!!
        assertTrue(refusal, refusal.startsWith("NOT RUN: loop."))
        assertNull(j.loopRefusal("스와이프: 왼쪽", p3))
    }

    @Test fun openingDifferentItemsFromOneListIsNotALoop() {
        val j = ScreenJournal()
        val list = screen("받은편지함", "메일 하나", "메일 둘", "메일 셋")
        for ((i, item) in listOf("메일 하나", "메일 둘", "메일 셋").withIndex()) {
            val detail = screen("본문", item)
            assertNull(j.revisit(i * 2 + 1, "탭: $item", detail, from = list))
            j.revisit(i * 2 + 2, "키: back", list, from = detail)
            assertNull(j.loopRefusal("탭: ${listOf("메일 하나", "메일 둘", "메일 셋").getOrElse(i + 1) { "x" }}", list))
        }
        // Going back to the list three times is the same step each time, but it leaves from a different screen.
        assertNull(j.loopRefusal("키: back", screen("본문", "메일 넷")))
    }

    @Test fun aScrollThatNoLongerMovesIsStoppedOnTheThirdTry() {
        val j = ScreenJournal()
        val end = screen("마지막 항목")
        j.revisit(1, "스크롤: 아래", end, from = end)
        assertNull(j.loopRefusal("스크롤: 아래", end))
        j.revisit(2, "스크롤: 아래", end, from = end)
        assertTrue(j.loopRefusal("스크롤: 아래", end)!!.startsWith("NOT RUN: loop."))
    }

    // Tapping "+" until the quantity reads 5 changes only a digit each time; that is progress, not a loop.
    @Test fun aCounterGoingUpIsNotALoop() {
        val j = ScreenJournal()
        for (n in 1..4) {
            assertNull(j.loopRefusal("탭: +", screen("수량", "$n", "+")))
            j.revisit(n, "탭: +", screen("수량", "${n + 1}", "+"), from = screen("수량", "$n", "+"))
        }
    }

    @Test fun alternateButtonsCanReopenTheSameChat() {
        val j = ScreenJournal()
        val list = screen("Chats", "Me")
        val chat = screen("Me", "Compose")
        j.revisit(1, "tap avatar", chat, list)
        j.revisit(2, "back", list, chat)
        assertTrue(j.revisit(3, "tap title", chat, list)!!.contains("Repeated round trip"))
        assertNull(j.loopRefusal("type", chat))
    }

    @Test fun digestRetainsQuantitiesAfterLongRepeatedChrome() {
        val chrome = Array(14) { "Long navigation control number $it" }
        val digest = ScreenJournal.digest(screen(*chrome, "Rated 4.2 out of five", "₹3,099", "12.5 kg"))
        assertTrue(digest, "4.2" in digest && "₹3,099" in digest && "12.5 kg" in digest)
    }

    @Test fun appSwitchLoopIgnoresAnimationButAllowsChangesAndRealWork() {
        val guard = AppSwitches()
        val a = screen("Item 1").copy(packageName = "app.source")
        val b = screen("Tip").copy(packageName = "app.destination")
        val source = InputItem.FunctionCall("a", "open_app", """{"name":"Source"}""")
        val destination = InputItem.FunctionCall("b", "open_app", """{"package":"app.destination"}""")
        val wait = InputItem.FunctionCall("c", "batch",
            """{"actions":[{"tool":"open_app","args":{"package":"app.source"}},{"tool":"wait","args":{"ms":300}}]}""")
        val toB = ToolResult("OK", b, null, null, fact = ActionFact.AppVisible)
        val toA = ToolResult("OK", a, null, null, fact = ActionFact.AppVisible)
        guard.record(destination, a, toB)
        guard.record(source, b, toA)
        assertNull(guard.refusal(destination, a))
        guard.record(destination, a.copy(visualHash = 12), toB)
        assertTrue(guard.refusal(wait, b.copy(visualHash = 15))!!.startsWith("NOT RUN: loop"))
        assertNull(guard.refusal(source, b.copy(labels = mapOf(1 to "New content"))))
        assertNull(guard.refusal(wait.copy(argumentsJson = wait.argumentsJson.replace("wait", "tap")), b))
        guard.record(InputItem.FunctionCall("d", "tap", "{}"), b, toB)
        assertNull(guard.refusal(source, b))
    }

    @Test fun digestKeepsTheAppAndFirstLabels() {
        assertEquals("[earlier screen: viva.republica.toss · 자산 | 수익]", ScreenJournal.digest(screen("자산", "수익")))
    }

    @Test fun loopRefusalChecksRecentSuffixEvenAfterEarlierProgress() {
        val j = ScreenJournal()
        val s1 = screen("Item 1")
        val s2 = screen("Item 2")
        // First scroll from s1 made progress to s2; later scrolls from s1 got stuck on s1 twice.
        j.revisit(1, "스크롤: 아래", s2, from = s1)
        j.revisit(2, "스크롤: 아래", s1, from = s1)
        j.revisit(3, "스크롤: 아래", s1, from = s1)
        val refusal = j.loopRefusal("스크롤: 아래", s1)
        assertTrue("recent stuck suffix must trigger loop refusal: $refusal", refusal?.startsWith("NOT RUN: loop.") == true)
    }
}
