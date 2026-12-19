package com.phoneuse.ui.chat

import com.phoneuse.cards.ResultItem
import com.phoneuse.cards.ResultsCard
import com.phoneuse.cards.SourceLink
import com.phoneuse.chat.CardsColumn
import com.phoneuse.chat.ReplyExtras
import com.phoneuse.chat.SearchDetail
import com.phoneuse.i18n.Lang
import com.phoneuse.ui.cards.footerSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchSummaryTest {
    private val forecast = SourceLink("River forecast", "https://example.org/forecast")
    private val gauge = SourceLink("Gauge readings", "https://example.org/gauge")
    private val news = SourceLink("Local news", "https://news.example.org/")

    private fun reopened(extras: ReplyExtras, vararg cards: ResultsCard): SearchSummary {
        val (savedCards, savedExtras) = CardsColumn.decode(CardsColumn.encode(cards.toList(), extras))
        return searchSummary(savedExtras, savedCards)
    }

    private fun results(vararg pages: SourceLink) = ResultsCard("River conditions", listOf(ResultItem("River")), pages.toList())

    @Test fun theOnlyLinkLeftOnTheCardOpensWithItsOriginalQueryAndFragment() {
        val page = forecast.copy(url = "HTTPS://example.org/forecast?day=1&utm_source=openai#level")
        val card = results(page)
        val summary = reopened(ReplyExtras(sources = listOf(page)), card)
        assertFalse(summary.hasDetails)
        assertEquals("https://example.org/forecast?day=1&utm_source=openai#level", card.footerSources().single().url)
    }

    @Test fun aBlankCardSourceTitleStillIdentifiesTheSite() {
        val card = results(forecast.copy(title = " "), gauge)
        assertEquals(listOf(forecast.copy(title = "example.org"), gauge), card.footerSources())
    }

    @Test fun unusableFooterLinksDoNotHideAWorkingCitation() {
        val card = results(
            forecast.copy(url = "https:example.org/forecast"),
            forecast.copy(url = "file:///forecast"),
            forecast.copy(url = "https://"),
        )
        assertTrue(card.footerSources().isEmpty())
        assertEquals(listOf(forecast), reopened(ReplyExtras(sources = listOf(forecast)), card).cited)
    }

    @Test fun aReplyWithAllItsCitationsOnResultsCardsStillOpensTheQueries() {
        val extras = ReplyExtras(
            sources = listOf(forecast, gauge),
            searchDetails = listOf(
                SearchDetail(listOf("river forecast"), listOf(forecast)),
                SearchDetail(listOf("river forecast"), listOf(forecast)),
                SearchDetail(listOf("river level"), listOf(gauge)),
            ),
        )
        val summary = reopened(extras, results(forecast), results(gauge))
        assertEquals(3, summary.count)
        assertEquals(2, summary.sourceCount)
        assertTrue(summary.hasDetails)
        assertTrue(summary.groups.isEmpty())
        assertTrue(summary.cited.isEmpty())
        assertEquals(listOf("river forecast", "river level"), summary.otherQueries)
        assertEquals("웹 검색 3회", summary.buttonLabel)
        assertEquals("검색어", summary.sheetTitle)
    }

    @Test fun aCardWithItsOwnSourcesLeavesTheOtherCitationsInTheSheet() {
        val tomorrow = forecast.copy(url = forecast.url + "#tomorrow")
        val extras = ReplyExtras(
            sources = listOf(forecast, tomorrow, gauge),
            searchDetails = listOf(
                SearchDetail(listOf("today"), listOf(forecast)),
                SearchDetail(listOf("tomorrow"), listOf(forecast, tomorrow)),
            ),
        )
        val card = results(forecast.copy(title = "Forecast", url = forecast.url + "?utm_source=openai"), news)
        val summary = reopened(extras, card)
        assertEquals(3, summary.sourceCount)
        assertEquals(listOf(SearchGroup(listOf("tomorrow"), listOf(tomorrow))), summary.groups)
        assertEquals(listOf(gauge), summary.cited)
        assertEquals(listOf("today"), summary.otherQueries)
        assertEquals(reopened(extras), reopened(extras, results(news)))
    }

    @Test fun aCardWithAllTheSourcesAndNoReportedQueriesDoesNotOpenAnEmptySheet() {
        val extras = ReplyExtras(sources = listOf(forecast))
        val onlyCard = reopened(extras, results(forecast))
        assertFalse(onlyCard.hasDetails)
        assertEquals(0, onlyCard.count)
        val countOnly = reopened(extras.copy(webSearches = 2), results(forecast))
        assertFalse(countOnly.hasDetails)
        assertEquals(2, countOnly.count)
    }

    @Test fun pagesSitUnderTheSearchThatFoundThemAndTheRestUnderSourcesCited() {
        // The shape of a reply saved on the phone (2026-12-09): one search with three queries found the NASA page,
        // a second search found the geyser page, and the PDF was cited with no search listing it.
        val nasa = SourceLink("Perseverance Rover Location Map - NASA Science", "https://science.nasa.gov/mission/mars-2020-perseverance/location-map/")
        val geyser = SourceLink("Old Faithful Geyser (U.S. National Park Service)", "https://www.nps.gov/places/old-faithful-geyser.htm")
        val pdf = SourceLink("Resources & Issues 2023 Front", "https://www.nps.gov/yell/learn/upload/0_RI_2026_front.pdf")
        val first = listOf("site:nasa.gov Perseverance landed Jezero Crater", "site:nps.gov Old Faithful interval", "site:usgs.gov Old Faithful")
        val second = listOf("Old Faithful average 90 minutes site:nps.gov")
        val summary = reopened(ReplyExtras(
            webSearches = 2, sources = listOf(nasa, geyser, pdf),
            searchDetails = listOf(SearchDetail(first, listOf(nasa)), SearchDetail(second, listOf(geyser))),
        ))
        assertEquals(listOf(SearchGroup(first, listOf(nasa)), SearchGroup(second, listOf(geyser))), summary.groups)
        assertEquals(listOf(pdf), summary.cited)
        assertTrue(summary.otherQueries.isEmpty())
        assertEquals(3, summary.sourceCount)
    }

    @Test fun aSharedCitationAppearsInEachMatchingSearchAndCountsOnceInTheSavedSummary() {
        val tagged = forecast.copy(url = forecast.url + "?utm_source=openai")
        val summary = reopened(ReplyExtras(
            webSearches = 4, sources = listOf(forecast, tagged, gauge),
            searchDetails = listOf(
                SearchDetail(listOf("river forecast"), listOf(forecast)),
                SearchDetail(listOf("river level", "river forecast"), listOf(tagged, forecast)),
                SearchDetail(listOf(" ", "gauge"), listOf(news, gauge, forecast)),
                SearchDetail(listOf("river level", "flood warnings", "flood warnings"), emptyList()),
            ),
        ))
        assertEquals(
            listOf(
                SearchGroup(listOf("river forecast"), listOf(forecast)),
                SearchGroup(listOf("river level", "river forecast"), listOf(forecast)),
                SearchGroup(listOf("gauge"), listOf(gauge, forecast)),
            ),
            summary.groups,
        )
        assertTrue(summary.cited.isEmpty())
        assertEquals(listOf("flood warnings"), summary.otherQueries)
        assertEquals(4, summary.count)
        assertEquals(2, summary.sourceCount)
    }

    @Test fun repeatedQueriesShareOneHeadingAndKeepPagesFromBothSearches() {
        val geyser = SourceLink("Old Faithful", "https://www.nps.gov/places/old-faithful-geyser.htm")
        val mission = SourceLink("Perseverance", "https://science.nasa.gov/mission/mars-2020-perseverance/")
        val referral = mission.copy(url = mission.url + "?ICID=ref_fark")
        val oldFaithful = listOf("Yellowstone Old Faithful average interval between eruptions minutes")
        val perseverance = listOf("Perseverance rover Mars landing date Jezero Crater")
        val interval = listOf("Old Faithful average interval between eruptions Yellowstone")
        val summary = reopened(ReplyExtras(
            webSearches = 4, sources = listOf(geyser, referral, mission),
            searchDetails = listOf(
                SearchDetail(oldFaithful, listOf(geyser)),
                SearchDetail(perseverance, listOf(mission)),
                SearchDetail(interval, listOf(geyser)),
                SearchDetail(perseverance, listOf(mission.copy(url = mission.url + "?utm_source=openai"), referral)),
            ),
        ))
        assertEquals(
            listOf(
                SearchGroup(oldFaithful, listOf(geyser)),
                SearchGroup(perseverance, listOf(mission, referral)),
                SearchGroup(interval, listOf(geyser)),
            ),
            summary.groups,
        )
        assertEquals(4, summary.count)
        assertEquals(3, summary.sourceCount)
    }

    @Test fun aSearchWithNoQueryTextLeavesItsPagesUnderSourcesCited() {
        val summary = searchSummary(ReplyExtras(
            webSearches = 1, sources = listOf(forecast), searchDetails = listOf(SearchDetail(emptyList(), listOf(forecast))),
        ))
        assertTrue(summary.groups.isEmpty())
        assertEquals(listOf(forecast), summary.cited)
    }

    @Test fun sameTitledLinksToOnePageKeepTheirOwnRowsUnlessTheyDifferOnlyByTheOpenAiTag() {
        val url = "https://science.nasa.gov/mission/mars-2020-perseverance/"
        val first = SourceLink("Mars 2020: Perseverance Rover - NASA Science", url + "?utm_source=openai")
        val referral = first.copy(url = url + "?ICID=ref_fark&utm_source=openai")
        val untagged = first.copy(url = url)
        val catalog = SourceLink("Library catalog", "https://lib.example/catalog")
        val pageTwo = catalog.copy(url = "https://lib.example/catalog?page=2")
        val stationA = SourceLink("Forecast", "https://example.org/forecast?station=A&utm_source=openai")
        val stationB = stationA.copy(url = "https://example.org/forecast?station=B&utm_source=openai")
        val summary = reopened(ReplyExtras(webSearches = 1, sources = listOf(first, referral, untagged, catalog, pageTwo, stationA, stationB)))
        // Only the tag OpenAI adds is ignored: a parameter that may select content keeps the link's own row.
        assertEquals(listOf(first, referral, catalog, pageTwo, stationA, stationB), summary.cited)
        assertEquals(6, summary.sourceCount)
    }

    @Test fun aSearchThatCitedNoPageStillOpensItsQueries() {
        val summary = searchSummary(ReplyExtras(webSearches = 1, searchDetails = listOf(SearchDetail(listOf("weather"), listOf(forecast)))))
        assertEquals(0, summary.sourceCount)
        assertEquals(listOf("weather"), summary.otherQueries)
        assertTrue(summary.hasDetails)
        assertEquals("웹 검색 1회", summary.buttonLabel)
    }

    @Test fun theSheetIsTitledSourcesCitedWhenNoCitedPageHasASearch() {
        val grouped = searchSummary(ReplyExtras(
            webSearches = 1, sources = listOf(forecast, gauge),
            searchDetails = listOf(SearchDetail(listOf("river"), listOf(forecast))),
        ))
        // No search listed result URLs (as when the provider refuses to send them), so every citation is the answer's.
        val answerLevel = searchSummary(ReplyExtras(
            webSearches = 2, sources = listOf(forecast, gauge),
            searchDetails = listOf(SearchDetail(listOf("river"), emptyList()), SearchDetail(listOf("gauge"), emptyList())),
        ))
        val queriesOnly = searchSummary(ReplyExtras(webSearches = 1, searchDetails = listOf(SearchDetail(listOf("river"), emptyList()))))
        assertEquals(listOf(forecast, gauge), answerLevel.cited)
        assertEquals(listOf("river", "gauge"), answerLevel.otherQueries)
        val korean = Lang.korean
        try {
            Lang.korean = false
            assertEquals("Sources", grouped.sheetTitle)
            assertEquals("Sources cited", answerLevel.sheetTitle)
            assertEquals("Searched for", queriesOnly.sheetTitle)
            Lang.korean = true
            assertEquals("출처", grouped.sheetTitle)
            assertEquals("인용한 출처", answerLevel.sheetTitle)
            assertEquals("검색어", queriesOnly.sheetTitle)
        } finally {
            Lang.korean = korean
        }
    }

    @Test fun equivalentUrlsFromSavedRepliesAreOneRowAndDistinctFragmentsStaySeparate() {
        val first = SourceLink("example.org", "https://EXAMPLE.org:443/forecast#today")
        val titled = SourceLink("River forecast", "https://example.org/forecast#today")
        val tomorrow = SourceLink("Tomorrow", "https://example.org/forecast#tomorrow")
        val summary = reopened(ReplyExtras(
            webSearches = 1, sources = listOf(first, titled, tomorrow),
            searchDetails = listOf(SearchDetail(listOf("river"), listOf(titled))),
        ))
        assertEquals(listOf(SearchGroup(listOf("river"), listOf(first.copy(title = titled.title)))), summary.groups)
        assertEquals(listOf(tomorrow), summary.cited)
    }

    @Test fun legacyRepliesCanHaveJustACountOrJustCitations() {
        val countOnly = searchSummary(ReplyExtras(webSearches = 3))
        assertEquals(3, countOnly.count)
        assertFalse(countOnly.hasDetails)
        assertEquals("웹 검색 3회", countOnly.searchLabel)
        val citationsOnly = searchSummary(ReplyExtras(sources = listOf(forecast)))
        assertEquals(0, citationsOnly.count)
        assertTrue(citationsOnly.groups.isEmpty())
        assertEquals(listOf(forecast), citationsOnly.cited)
        assertTrue(citationsOnly.otherQueries.isEmpty())
        assertEquals("출처 1개", citationsOnly.buttonLabel)
    }

    @Test fun savedSummaryLabelsGiveBothCountsInEnglishAndKorean() {
        val one = searchSummary(ReplyExtras(webSearches = 1, sources = listOf(forecast)))
        val many = searchSummary(ReplyExtras(webSearches = 2, sources = listOf(forecast, gauge, news)))
        val oneSource = searchSummary(ReplyExtras(webSearches = 2, sources = listOf(forecast)))
        val countOnly = searchSummary(ReplyExtras(webSearches = 2))
        val citationsOnly = searchSummary(ReplyExtras(sources = listOf(forecast)))
        val korean = Lang.korean
        try {
            Lang.korean = false
            assertEquals("1 web search · 1 source cited", one.buttonLabel)
            assertEquals("2 web searches · 3 sources cited", many.buttonLabel)
            assertEquals("2 web searches · 1 source cited", oneSource.buttonLabel)
            assertEquals("2 web searches", countOnly.buttonLabel)
            assertEquals("Sources · 1", citationsOnly.buttonLabel)
            Lang.korean = true
            assertEquals("웹 검색 1회 · 출처 1개", one.buttonLabel)
            assertEquals("웹 검색 2회 · 출처 3개", many.buttonLabel)
            assertEquals("웹 검색 2회", countOnly.buttonLabel)
            assertEquals("출처 1개", citationsOnly.buttonLabel)
        } finally {
            Lang.korean = korean
        }
    }

    @Test fun reopenedSearchMatchesTheOpenAiTagAndPreservesOtherQueryParametersAndFragments() {
        val url = "https://example.org/forecast?station=a%26b&day=Sat&day=Sun"
        val result = SourceLink("Forecast", "$url#details")
        val citation = SourceLink("Weekend forecast", "$url&utm_source=openai#details")
        val otherCitations = listOf(
            result.copy(url = "$url&utm_source=newsletter#details"),
            result.copy(url = "$url&utm_source=openai-labs#details"),
            result.copy(url = "$url&utm_campaign=openai#details"),
            result.copy(url = "$url&utm_source=openai#outlook"),
            result.copy(url = "https://example.org/forecast?station=a%26b&day=Sun&utm_source=openai#details"),
        )
        // The untagged address and its OpenAI-tagged form are one page: the first link and title are kept.
        val summary = reopened(ReplyExtras(
            webSearches = 1,
            sources = listOf(result, citation) + otherCitations,
            searchDetails = listOf(SearchDetail(listOf("Saturday and Sunday"), listOf(result))),
        ))
        assertEquals(listOf(SearchGroup(listOf("Saturday and Sunday"), listOf(result))), summary.groups)
        assertEquals(otherCitations, summary.cited)
    }
}
