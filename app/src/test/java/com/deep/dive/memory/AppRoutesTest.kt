package com.deep.dive.memory

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRoutesTest {
    @Test fun theSameTaskReplacesTheOlderRoute() = runTest {
        val s = InMemoryAppRouteStore()
        s.addRoute("뉴스 앱에서 기사 검색", "[1]", 1, "open_app 뉴스")
        val id = s.addRoute("뉴스 앱에서 기사 검색", "[2]", 1, "open_app 뉴스 → tap 검색")
        assertEquals(listOf(id), s.topRoutes("기사 검색").map { it.id })
        assertEquals("[2]", s.route(id)!!.actions)
    }

    @Test fun onlyRoutesThatShareATermAreOfferedBestFirst() = runTest {
        val s = InMemoryAppRouteStore()
        val news = s.addRoute("뉴스 앱에서 기사 검색", "[]", 1, "open_app 뉴스 → tap 검색 → type_text 기사 검색 {{1}}")
        s.addRoute("유튜브에서 영상 검색", "[]", 1, "open_app YouTube → tap 검색")
        s.addRoute("알람 앱 열기", "[]", 0, "open_app 시계")
        assertEquals(news, s.topRoutes("반도체 관련 기사 검색해줘").first().id)
        assertTrue(s.topRoutes("날씨 알려줘").isEmpty())
    }

    @Test fun twoFailedReplaysInARowDeleteARouteAndASuccessResetsTheCount() = runTest {
        val s = InMemoryAppRouteStore()
        val id = s.addRoute("기사 검색", "[]", 1, "o")
        s.routeResult(id, ok = false)
        s.routeResult(id, ok = true)
        s.routeResult(id, ok = false)
        assertEquals(1, s.route(id)!!.fails)
        assertEquals(1, s.route(id)!!.uses)
        s.routeResult(id, ok = false)
        assertNull(s.route(id))
    }

    @Test fun theNoteNamesIdTaskSlotsAndOutline() {
        val note = AppRoutes.note(listOf(AppRoute(7, "뉴스 앱에서 기사 검색", "[]", 1, "open_app 뉴스 → tap 검색", 3, 0, 1)))!!
        assertTrue(note, note.contains("- id 7: 뉴스 앱에서 기사 검색 (1 text) · open_app 뉴스 → tap 검색"))
        assertNull(AppRoutes.note(emptyList()))
    }
}
