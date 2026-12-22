package com.deep.dive.app

import com.deep.dive.agent.AgentEvent
import com.deep.dive.i18n.Lang
import com.deep.dive.model.WebSearchCall
import com.deep.dive.overlay.AgentPhase
import com.deep.dive.overlay.AgentUiState
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentEventReducerTest {
    private val start = AgentUiState(AgentPhase.IDLE, listOf("시작"), null)

    @Test fun thinkingSetsPhase() {
        assertEquals(AgentPhase.THINKING, reduce(start, AgentEvent.Thinking).phase)
    }

    @Test fun actingAddsLine() {
        val s = reduce(start, AgentEvent.Acting("탭: 설정"))
        assertEquals(AgentPhase.ACTING, s.phase)
        assertEquals(listOf("시작", "탭: 설정"), s.lines)
    }

    @Test fun logAddsLineKeepingPhase() {
        val s = reduce(start.copy(phase = AgentPhase.ACTING), AgentEvent.Log("hi"))
        assertEquals(AgentPhase.ACTING, s.phase)
        assertEquals(listOf("시작", "hi"), s.lines)
    }

    @Test fun usageLeavesStateUnchanged() {
        assertEquals(start, reduce(start, AgentEvent.Usage(1, 2, 3, 4)))
    }

    @Test fun chatDetailsDoNotAddOverlayLines() {
        val acting = reduce(start, AgentEvent.Acting("탭", 1))
        assertEquals(acting, reduce(acting, AgentEvent.StepDetail(1, "결과", null)))
        assertEquals(acting, reduce(acting, AgentEvent.StepObserved(1, "화면이 바뀌었어요.")))
    }

    @Test fun finishedAndFailedGoIdleWithLine() {
        val f = reduce(start, AgentEvent.Finished("끝"))
        assertEquals(AgentPhase.IDLE, f.phase)
        assertEquals("완료: 끝", f.lines.last())
        val x = reduce(start, AgentEvent.Failed("앗"))
        assertEquals(AgentPhase.IDLE, x.phase)
        assertEquals("실패: 앗", x.lines.last())
    }

    @Test fun keepsOnlyLastThreeLines() {
        val s = withLine(withLine(withLine(start, "a"), "b"), "c")
        assertEquals(listOf("a", "b", "c"), s.lines)
    }

    @Test fun terminalEventClearsCard() {
        val s = reduce(start.copy(card = com.deep.dive.overlay.DockCard.HandOff("x", 1)), AgentEvent.Finished("k"))
        assertEquals(null, s.card)
    }

    @Test fun aSearchShowsItsQueryAndAPageOpenIsNotCalledASearch() {
        val search = AgentEvent.Searching(WebSearchCall("ws_1", listOf("Old Faithful", "geyser")))
        val bare = AgentEvent.Searching(WebSearchCall("ws_2", emptyList()))
        val opened = AgentEvent.Searching(WebSearchCall("ws_3", emptyList(), isSearch = false))
        val korean = Lang.korean
        try {
            Lang.korean = false
            assertEquals("Web search: Old Faithful", reduce(start, search).lines.last())
            assertEquals("Web search", reduce(start, bare).lines.last())
            assertEquals("Read a web page", reduce(start, opened).lines.last())
            Lang.korean = true
            assertEquals("웹 검색: Old Faithful", reduce(start, search).lines.last())
            assertEquals("웹 검색", reduce(start, bare).lines.last())
            assertEquals("웹 페이지 확인", reduce(start, opened).lines.last())
        } finally {
            Lang.korean = korean
        }
    }

    @Test fun cancelledGoesIdleWithStoppedLine() {
        val s = reduce(start.copy(phase = AgentPhase.ACTING), AgentEvent.Cancelled)
        assertEquals(AgentPhase.IDLE, s.phase)
        assertEquals("중단됨", s.lines.last())
    }
}
