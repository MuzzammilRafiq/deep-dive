package com.deep.dive.app

import com.deep.dive.chat.SourceLink
import com.deep.dive.chat.SearchDetail
import com.deep.dive.model.Citation
import com.deep.dive.model.WebSearchCall
import org.junit.Assert.assertEquals
import org.junit.Test

class RunWebSearchTest {
    @Test fun citationsThatDifferInAnotherQueryValueAreSavedAsTheyCameEachUnderItsOwnSearch() {
        val web = RunWebSearch()
        val page = Citation("Mars 2020: Perseverance Rover - NASA Science", "https://science.nasa.gov/mission/mars-2020-perseverance/")
        val query = listOf("Perseverance rover Mars landing date Jezero Crater")
        val taggedResult = page.copy(url = page.url + "?ICID=ref_fark")
        val first = page.copy(url = taggedResult.url + "&utm_source=openai")
        val second = page.copy(url = page.url + "?utm_source=openai")

        web.completed(listOf(WebSearchCall("first", query, listOf(taggedResult))), listOf(first))
        web.nextTurn()
        web.completed(listOf(WebSearchCall("second", query, listOf(page))), listOf(second))

        val reply = web.snapshot()
        val tagged = SourceLink(page.title, first.url)
        val plain = SourceLink(page.title, second.url)
        assertEquals(listOf(tagged, plain), reply.sources)
        assertEquals(listOf(SearchDetail(query, listOf(tagged)), SearchDetail(query, listOf(plain))), reply.searchDetails)
    }

    @Test fun openAiTaggedCitationsStayWithTheirOwnSearchAcrossTurns() {
        val web = RunWebSearch()
        val nps = Citation("Old Faithful Geyser", "https://www.nps.gov/places/old-faithful-geyser.htm")
        val nasa = Citation("Mars 2020: Perseverance Rover", "https://science.nasa.gov/mission/mars-2020-perseverance/")
        val geyser = WebSearchCall("nps", listOf("Old Faithful eruption interval"), listOf(nps))
        val rover = WebSearchCall("nasa", listOf("Perseverance landing date"), listOf(nasa))
        val npsCitation = nps.copy(url = nps.url + "?utm_source=openai")
        val nasaCitation = nasa.copy(url = nasa.url + "?utm_source=openai")
        val npsLink = SourceLink(nps.title, npsCitation.url)
        val nasaLink = SourceLink(nasa.title, nasaCitation.url)

        web.completed(listOf(geyser), listOf(npsCitation))
        val first = SearchDetail(geyser.queries, listOf(npsLink))
        assertEquals(listOf(first), web.snapshot().searchDetails)
        web.nextTurn()
        web.completed(listOf(rover), listOf(nasaCitation))
        val reply = web.snapshot()
        assertEquals(listOf(npsLink, nasaLink), reply.sources)
        assertEquals(listOf(first, SearchDetail(rover.queries, listOf(nasaLink))), reply.searchDetails)
    }

    @Test fun completedItemsEnrichStreamedSearchesAndRecoverMissedCalls() {
        val web = RunWebSearch()
        val page = Citation("Exhibition hours", "https://museum.example/hours")
        val search = WebSearchCall("first", listOf("museum hours"))
        val anonymous = WebSearchCall(null, listOf("museum admission"))
        web.searching(search.copy(queries = emptyList()))
        web.searching(search)
        web.searching(anonymous)
        web.completed(
            listOf(search.copy(sources = listOf(page)), anonymous, anonymous),
            listOf(page),
        )
        val saved = web.snapshot()
        assertEquals(3, saved.webSearches)
        assertEquals(listOf("museum hours", "museum admission", "museum admission"), saved.searchDetails.flatMap { it.queries })
        assertEquals(listOf(SourceLink(page.title, page.url)), saved.searchDetails.first().sources)
    }

    @Test fun aStreamedSearchTheCompletedItemsLeaveOutIsStillCounted() {
        val web = RunWebSearch()
        val page = Citation("Exhibition hours", "https://museum.example/hours")
        web.searching(WebSearchCall("first", listOf("museum hours")))
        web.searching(WebSearchCall("second", listOf("museum reviews")))
        web.completed(listOf(WebSearchCall("first", listOf("museum hours"), listOf(page))), listOf(page))
        val saved = web.snapshot()
        assertEquals(2, saved.webSearches)
        assertEquals(
            listOf(SearchDetail(listOf("museum hours"), listOf(SourceLink(page.title, page.url))), SearchDetail(listOf("museum reviews"))),
            saved.searchDetails,
        )
    }

    @Test fun retryRemovesOnlyCurrentAttemptAndLaterCitationsCanMatchAnEarlierSearch() {
        val web = RunWebSearch()
        val page = Citation("Museum hours", "https://museum.example/hours")
        val uncited = Citation("Tickets", "https://museum.example/tickets")
        val answerOnly = Citation("City guide", "https://city.example/museums")
        val first = WebSearchCall("search", listOf("museum hours"), listOf(page, uncited))
        web.searching(first)
        web.completed(listOf(first), emptyList())
        assertEquals(emptyList<SourceLink>(), web.snapshot().searchDetails.single().sources)
        web.nextTurn()
        web.searching(WebSearchCall("search", listOf("retried query"), listOf(answerOnly)))
        web.retry()
        val next = WebSearchCall("search", listOf("admission", "memberships"))
        web.searching(next)
        web.completed(emptyList(), listOf(page.copy(title = page.url), answerOnly))
        val saved = web.snapshot()
        val link = SourceLink(page.title, page.url)
        assertEquals(listOf(link, SourceLink(answerOnly.title, answerOnly.url)), saved.sources)
        assertEquals(listOf(SearchDetail(first.queries, listOf(link)), SearchDetail(next.queries)), saved.searchDetails)
        assertEquals(2, saved.webSearches)
    }

    @Test fun aPageTitleOnTheResultReplacesTheProviderHostnameFallback() {
        val page = Citation("Museum hours", "https://www.museum.example/hours")
        for (fallback in listOf("www.museum.example", "museum.example")) {
            val web = RunWebSearch()
            val search = WebSearchCall("s", listOf("hours"), listOf(page))
            web.completed(listOf(search), listOf(page.copy(title = fallback)))
            val saved = web.snapshot()
            val link = SourceLink(page.title, page.url)
            assertEquals(listOf(link), saved.sources)
            assertEquals(listOf(link), saved.searchDetails.single().sources)
        }
    }

    @Test fun equivalentResultAndCitationUrlsGroupAcrossTurnsAndKeepTheFirstCitationTarget() {
        val web = RunWebSearch()
        val result = Citation("Museum hours", "https://MUSEUM.example/hours")
        val search = WebSearchCall("s", listOf("hours"), listOf(result))
        web.completed(listOf(search), emptyList())
        web.nextTurn()
        val first = Citation("museum.example", "https://museum.example:443/hours")
        web.completed(emptyList(), listOf(first))
        val link = SourceLink("Museum hours", first.url)
        assertEquals(listOf(link), web.snapshot().searchDetails.single().sources)
        web.nextTurn()
        web.completed(emptyList(), listOf(Citation("Official hours", "https://museum.example/hours")))
        val titled = link.copy(title = "Official hours")
        assertEquals(listOf(titled), web.snapshot().sources)
        assertEquals(listOf(titled), web.snapshot().searchDetails.single().sources)
    }

    @Test fun openingAPageKeepsWebUsageAndAnswerCitationsWithoutInflatingSearchCount() {
        val web = RunWebSearch()
        val page = Citation("Hours", "https://a.example/hours")
        web.searching(WebSearchCall("open", emptyList()))
        web.completed(listOf(WebSearchCall("open", emptyList(), isSearch = false)), listOf(page))
        assertEquals(true, web.usedWebTool)
        assertEquals(0, web.snapshot().webSearches)
        assertEquals(emptyList<SearchDetail>(), web.snapshot().searchDetails)
        assertEquals(listOf(SourceLink(page.title, page.url)), web.snapshot().sources)
        web.nextTurn()
        web.completed(listOf(WebSearchCall("search", emptyList())), emptyList())
        assertEquals(1, web.snapshot().webSearches)
    }
}
