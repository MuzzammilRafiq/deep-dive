package com.deep.dive.agent

import com.deep.dive.model.InputItem
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteRecorderTest {
    private fun screen(vararg labels: String, editable: Set<String> = emptySet()) = TreeCompressor.compress(
        ScreenSnapshot(
            "com.news", 1080, 2400,
            labels.mapIndexed { i, t ->
                UiNode(
                    windowId = 0, path = listOf(i), className = if (t in editable) "android.widget.EditText" else "android.widget.Button",
                    text = if (t in editable) null else t, contentDescription = null, hint = if (t in editable) t else null,
                    viewId = null, bounds = Bounds(0, 100 + i * 120, 600, 180 + i * 120), clickable = true, editable = t in editable,
                )
            },
        ),
    )

    private var n = 0
    private fun call(name: String, args: String) = InputItem.FunctionCall("c${n++}", name, args)
    private fun indexOf(s: com.deep.dive.screen.CompressedScreen, label: String) = s.fullLabels.entries.first { it.value == label }.key

    private val home = screen("홈", "검색", "메뉴")
    private val search = screen("기사 검색", "취소", editable = setOf("기사 검색"))
    private val results = screen("결과 1", "결과 2")

    private fun searchRun(r: RouteRecorder) {
        r.step(call("open_app", """{"name":"뉴스","fresh":true}"""), null, "OK\n\n# Screen\n…")
        r.step(call("tap", """{"index":${indexOf(home, "검색")}}"""), home, "OK\n\n# Screen\n…")
        r.step(call("type_text", """{"index":${indexOf(search, "기사 검색")},"text":"반도체","submit":true}"""), search, "OK\n\n# Screen\n…")
    }

    private fun steps(r: RouteRecorder) = r.route()!!.actions.map { it.jsonObject }

    @Test fun aSearchBecomesStepsByLabelWithTheTypedTextAsASlot() {
        val r = RouteRecorder()
        searchRun(r)
        val route = r.route()!!
        assertEquals(1, route.slots)
        val s = steps(r)
        assertEquals(listOf("open_app", "tap", "type_text"), s.map { it["tool"]!!.jsonPrimitive.content })
        assertEquals("검색", (s[1]["args"] as JsonObject)["target"]!!.jsonPrimitive.content)
        val typed = s[2]["args"] as JsonObject
        assertEquals("기사 검색", typed["target"]!!.jsonPrimitive.content)
        assertEquals("{{1}}", typed["text"]!!.jsonPrimitive.content)
        assertEquals("true", typed["submit"]!!.jsonPrimitive.content)
        assertTrue(route.toString().contains("반도체").not())
        assertEquals("open_app 뉴스 → tap 검색 → type_text 기사 검색 {{1}}", route.outline)
    }

    @Test fun stepsThatFailedOrChangedNothingAreLeftOut() {
        val r = RouteRecorder()
        r.step(call("open_app", """{"name":"뉴스"}"""), null, "OK")
        r.step(call("tap", """{"index":${indexOf(home, "메뉴")}}"""), home, "OK (no visible change)\n\n# Screen")
        r.step(call("tap", """{"index":99}"""), home, "ERROR: no element 99")
        r.step(call("tap", """{"index":${indexOf(home, "검색")}}"""), home, "OK")
        assertEquals(listOf("open_app", "tap"), steps(r).map { it["tool"]!!.jsonPrimitive.content })
    }

    @Test fun aRiskyStepMeansNoRoute() {
        val r = RouteRecorder()
        searchRun(r)
        r.step(call("tap", """{"index":${indexOf(results, "결과 1")},"risk":"send","effect":"보냄"}"""), results, "OK")
        assertNull(r.route())
    }

    @Test fun anAuthorizedSendMeansNoRoute() {
        val r = RouteRecorder()
        searchRun(r)
        r.step(call("tap", """{"index":${indexOf(results, "결과 1")},"user_authorized":true}"""), results, "OK")
        assertNull(r.route())
    }

    @Test fun aTapByPointOrOnARepeatedLabelMeansNoRoute() {
        val point = RouteRecorder()
        searchRun(point)
        point.step(call("tap", """{"x":300,"y":500}"""), results, "OK")
        assertNull(point.route())

        val twice = screen("열기", "열기")
        val repeated = RouteRecorder()
        searchRun(repeated)
        repeated.step(call("tap", """{"index":${twice.fullLabels.keys.first()}}"""), twice, "OK")
        assertNull(repeated.route())
    }

    @Test fun helperWorkALoopOrAUsedRouteMeansNoRoute() {
        val helper = RouteRecorder()
        searchRun(helper)
        helper.step(call("delegate", """{"task":"모아"}"""), results, "done")
        assertNull(helper.route())

        val looped = RouteRecorder()
        searchRun(looped)
        looped.loopSeen()
        assertNull(looped.route())

        val replayed = RouteRecorder()
        replayed.step(call("run_route", """{"id":1,"texts":["x"]}"""), home, "OK")
        searchRun(replayed)
        assertNull(replayed.route())
    }

    @Test fun tooShortOrOnlyOpeningAnAppIsNoRoute() {
        val r = RouteRecorder()
        r.step(call("open_app", """{"name":"뉴스"}"""), null, "OK")
        assertNull(r.route())
    }

    // A link can carry a number, an address or a search: none is kept.
    @Test fun aLinkMeansNoRoute() {
        val r = RouteRecorder()
        r.step(call("open_uri", """{"uri":"https://news.example/"}"""), null, "OK")
        r.step(call("tap", """{"index":${indexOf(home, "검색")}}"""), home, "OK")
        assertNull(r.route())
    }

    @Test fun aRouteThatStartsInsideAnAppOpensThatAppFirst() {
        val r = RouteRecorder()
        r.step(call("tap", """{"index":${indexOf(home, "검색")}}"""), home, "OK")
        r.step(call("type_text", """{"index":${indexOf(search, "기사 검색")},"text":"반도체"}"""), search, "OK")
        val s = steps(r)
        assertEquals("open_app", s[0]["tool"]!!.jsonPrimitive.content)
        assertEquals("com.news", (s[0]["args"] as JsonObject)["package"]!!.jsonPrimitive.content)
        assertEquals("open_app com.news → tap 검색 → type_text 기사 검색 {{1}}", r.route()!!.outline)
    }

    // Labels with digits are counts, times, prices or numbers: they change, and some are personal.
    // Replay finds a label ignoring case and spaces, so a label is only kept when no other matches it that way (#63).
    @Test fun aLabelThatMatchesAnotherIgnoringCaseAndSpacesMeansNoRoute() {
        val names = screen("Ann A", "Anna")
        val r = RouteRecorder()
        searchRun(r)
        r.step(call("tap", """{"index":${indexOf(names, "Anna")}}"""), names, "OK")
        assertNull(r.route())
    }

    @Test fun aLabelWithDigitsMeansNoRoute() {
        val counted = screen("알림 3", "검색")
        val r = RouteRecorder()
        searchRun(r)
        r.step(call("tap", """{"index":${indexOf(counted, "알림 3")}}"""), counted, "OK")
        assertNull(r.route())
    }

    // A suggestion or a chat preview holding what was typed would keep the user's words.
    @Test fun aLabelHoldingTypedTextMeansNoRoute() {
        val suggestions = screen("반도체 수출 전망", "닫기")
        val r = RouteRecorder()
        searchRun(r)
        r.step(call("tap", """{"index":${indexOf(suggestions, "반도체 수출 전망")}}"""), suggestions, "OK")
        assertNull(r.route())
    }

    @Test fun aFieldIsNamedByItsHintNeverByWhatIsInIt() {
        val filled = TreeCompressor.compress(
            ScreenSnapshot(
                "com.news", 1080, 2400,
                listOf(
                    UiNode(
                        windowId = 0, path = listOf(0), className = "android.widget.EditText", text = "지난번 검색어",
                        contentDescription = null, hint = null, viewId = null, bounds = Bounds(0, 100, 600, 180),
                        clickable = true, editable = true,
                    ),
                ),
            ),
        )
        val r = RouteRecorder()
        r.step(call("open_app", """{"name":"뉴스"}"""), null, "OK")
        r.step(call("type_text", """{"index":${filled.fullLabels.keys.first()},"text":"반도체"}"""), filled, "OK")
        assertNull(r.route())
    }

    @Test fun aChoiceTheUserMadeMeansNoRoute() {
        val r = RouteRecorder()
        searchRun(r)
        r.step(call("ask_user", """{"question":"어느 쪽?"}"""), results, "왼쪽")
        assertNull(r.route())
    }

    @Test fun dataToolsDoNotBreakARoute() {
        val r = RouteRecorder()
        r.step(call("find_contact", """{"name":"엄마"}"""), null, "엄마: …")
        searchRun(r)
        assertEquals(3, steps(r).size)
    }

    @Test fun laterBatchStepsAreNamedFromTheScreenTheBatchStartedOn() {
        val r = RouteRecorder()
        r.step(call("open_app", """{"name":"뉴스"}"""), null, "OK")
        r.step(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":${indexOf(home, "메뉴")}}},{"tool":"tap","args":{"index":${indexOf(home, "검색")}}}]}"""),
            home, "1. tap: OK\n2. tap: OK\n\n# Screen",
        )
        assertEquals(listOf("메뉴", "검색"), steps(r).drop(1).map { (it["args"] as JsonObject)["target"]!!.jsonPrimitive.content })
    }

    @Test fun aBatchThatStoppedKeepsTheStepsThatRan() {
        val r = RouteRecorder()
        r.step(call("open_app", """{"name":"뉴스"}"""), null, "OK")
        r.step(
            call("batch", """{"actions":[{"tool":"tap","args":{"target":"검색"}},{"tool":"tap","args":{"target":"없음"}}]}"""),
            home, "1. tap: OK\n2. tap: STOPPED: timed out waiting for \"없음\"\n\n# Screen",
        )
        assertEquals(listOf("open_app", "tap"), steps(r).map { it["tool"]!!.jsonPrimitive.content })
    }

    @Test fun aBatchWithLabelsIsKeptAndItsTextBecomesASlot() {
        val r = RouteRecorder()
        r.step(call("open_app", """{"name":"뉴스"}"""), null, "OK")
        r.step(
            call("batch", """{"actions":[{"tool":"tap","args":{"target":"검색"}},{"tool":"type_text","args":{"target":"기사 검색","text":"반도체","submit":true}}]}"""),
            home, "1. tap: OK\n2. type_text: OK\n\n# Screen",
        )
        val s = steps(r)
        assertEquals(3, s.size)
        assertEquals("{{1}}", (s[2]["args"] as JsonObject)["text"]!!.jsonPrimitive.content)
    }

    @Test fun aBatchThatStoppedIsLeftOut() {
        val r = RouteRecorder()
        searchRun(r)
        r.step(call("batch", """{"actions":[{"tool":"tap","args":{"target":"없음"}}]}"""), results, "1. tap: STOPPED: timed out waiting for \"없음\"")
        assertEquals(3, steps(r).size)
    }

    @Test fun slotsFillInOrderAndMissingTextIsRefused() {
        val r = RouteRecorder()
        searchRun(r)
        val actions = r.route()!!.actions
        val filled = RouteRecorder.fill(actions, listOf("배터리"))!!
        assertEquals("배터리", (filled[2].jsonObject["args"] as JsonObject)["text"]!!.jsonPrimitive.content)
        assertNull(RouteRecorder.fill(actions, emptyList()))
        assertEquals(3, RouteRecorder.fill(actions, listOf("a", "b"))!!.jsonArray.size)
    }
}
