package com.deep.dive.app

import com.deep.dive.chat.SourceLink
import com.deep.dive.chat.ReplyExtras
import com.deep.dive.chat.SearchDetail
import com.deep.dive.model.Citation
import com.deep.dive.model.WebSearchCall
import com.deep.dive.model.citationUrlKey
import com.deep.dive.model.withTitleFrom

/** Collected by one run's event consumer. A retry discards only the current model turn's searches. */
internal class RunWebSearch {
    private val previous = mutableListOf<WebSearchCall>()
    private val current = mutableListOf<WebSearchCall>()
    private val cited = linkedMapOf<String, Citation>()

    val usedWebTool: Boolean get() = previous.isNotEmpty() || current.isNotEmpty()

    fun nextTurn() {
        previous += current
        current.clear()
    }

    fun retry() = current.clear()

    fun searching(call: WebSearchCall) {
        val index = if (call.id == null) -1 else current.indexOfFirst { it.id == call.id }
        if (index < 0) current += call else current[index] = current[index].updatedBy(call)
    }

    fun completed(searches: List<WebSearchCall>, citations: List<Citation>) {
        if (searches.isNotEmpty()) {
            // Completed items add result URLs to the streamed ones by ID and supply any the stream missed.
            // An ID-less call is counted once, from the completed output; matching by query would conflate repeats.
            if (searches.any { it.id == null }) current.removeAll { it.id == null }
            for (call in searches) searching(call)
        }
        for (source in citations) {
            val key = source.url.citationUrlKey()
            cited[key] = cited[key]?.withTitleFrom(source) ?: source
        }
    }

    fun snapshot(): ReplyExtras {
        val calls = (previous + current).filter { it.isSearch }
        val pages = cited.toMutableMap()
        // Some providers give a title on the search result and only a URL or hostname on the citation.
        for (call in calls) for (result in call.sources) {
            val key = result.url.citationUrlKey()
            val citation = pages[key] ?: continue
            pages[key] = citation.withTitleFrom(result)
        }
        val links = pages.mapValues { (_, c) -> SourceLink(c.title, c.url) }
        return ReplyExtras(
            webSearches = calls.size,
            sources = links.values.toList(),
            searchDetails = calls.map { call ->
                SearchDetail(call.queries, call.sources.mapNotNull { links[it.url.citationUrlKey()] }.distinct())
            },
        )
    }
}
