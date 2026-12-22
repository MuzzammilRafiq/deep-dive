package com.deep.dive.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardsColumnTest {
    private val extras = ReplyExtras(3, listOf(SourceLink("A", "https://a.example")), "빠른 모드를 껐어요")

    @Test fun roundTripsExtras() {
        val raw = CardsColumn.encode(extras)!!
        assertEquals(extras, CardsColumn.decode(raw))
    }

    @Test fun savedSearchesKeepTheirQueriesAndOnlyTheirOwnCitations() {
        val grouped = SourceLink("Opening hours", "https://museum.example/hours")
        val answerOnly = SourceLink("Holiday dates", "https://city.example/holidays")
        val searched = ReplyExtras(
            webSearches = 2,
            sources = listOf(grouped, answerOnly),
            searchDetails = listOf(
                SearchDetail(listOf("museum opening hours"), listOf(grouped)),
                SearchDetail(listOf("city holidays", "holiday dates")),
            ),
        )
        val raw = CardsColumn.encode(searched)
        assertEquals(searched, CardsColumn.decode(raw))
    }

    @Test fun olderSavedSearchesKeepTheirCountAndAnswerLevelSources() {
        val raw = """[{"kind":"reply_extras","searches":2,"sources":[{"title":"Guide","url":"https://city.example"}]}]"""
        val reply = CardsColumn.decode(raw)
        assertEquals(ReplyExtras(2, listOf(SourceLink("Guide", "https://city.example"))), reply)
        assertTrue(reply.searchDetails.isEmpty())
    }

    @Test fun nothingStoresNullAndOldValuesReadWithoutExtras() {
        assertNull(CardsColumn.encode(ReplyExtras.NONE))
        // Results cards of an older version are skipped, with or without extras next to them.
        val old = """[{"kind":"results","title":"전시","items":[{"title":"시립 미술관"}]}]"""
        assertEquals(ReplyExtras.NONE, CardsColumn.decode(old))
        assertEquals(extras, CardsColumn.decode(old.dropLast(1) + "," + CardsColumn.encode(extras)!!.drop(1)))
        assertTrue(CardsColumn.decode("garbage reply_extras").isEmpty)
    }

    @Test fun roundTripsUsedAndRememberedMemories() {
        val withMemory = ReplyExtras(
            usedMemories = listOf(MemoryRef(4, "엄마 · 요즘 등산 시작"), MemoryRef(9, "선물 예산 10만 원 안쪽")),
            remembered = listOf(MemoryRef(12, "엄마 생신 11.20")),
        )
        assertTrue(!withMemory.isEmpty)
        val raw = CardsColumn.encode(withMemory)!!
        assertEquals(withMemory, CardsColumn.decode(raw))
        // Search counts and sources still come back next to them.
        val all = extras.copy(usedMemories = withMemory.usedMemories, remembered = withMemory.remembered)
        assertEquals(all, CardsColumn.decode(CardsColumn.encode(all)))
    }

    @Test fun roundTripsThePlanUsageLimitOnAReplyWithNothingElse() {
        val limit = ReplyExtras(planUsageLimit = true)
        assertTrue(!limit.isEmpty)
        assertEquals(limit, CardsColumn.decode(CardsColumn.encode(limit)!!))
    }

    @Test fun roundTripsForgottenMemories() {
        val f = ForgottenMemory(12, "엄마 생신 11.20", kind = "PERSON", confidence = "SURE", date = "11월 20일", conversationId = 3, origin = "선물")
        val withForgot = ReplyExtras(forgotten = listOf(f))
        assertTrue(!withForgot.isEmpty)
        assertEquals(withForgot, CardsColumn.decode(CardsColumn.encode(withForgot)!!))
    }
}
