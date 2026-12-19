package com.phoneuse.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.log.logTaps
import com.phoneuse.cards.CardAction
import com.phoneuse.cards.CardSpec
import com.phoneuse.cards.ResultsCard
import com.phoneuse.cards.SourceLink
import com.phoneuse.chat.ReplyExtras
import com.phoneuse.i18n.tr
import com.phoneuse.model.Citation
import com.phoneuse.model.citationUrlKey
import com.phoneuse.model.indexByUrl
import com.phoneuse.ui.cards.footerSources
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A query heading and the cited pages found by searches with those queries in that order. */
internal data class SearchGroup(val queries: List<String>, val pages: List<SourceLink>)

/**
 * A cited page can appear in several search [groups]. [sourceCount] counts its address once across the reply.
 * [cited] holds pages without a query group, and [otherQueries] holds the remaining search phrases.
 */
internal data class SearchSummary(
    val count: Int,
    val sourceCount: Int,
    val groups: List<SearchGroup>,
    val cited: List<SourceLink>,
    val otherQueries: List<String>,
) {
    /** The reply's total includes pages already shown in a results card's footer. */
    val hasPages: Boolean get() = groups.isNotEmpty() || cited.isNotEmpty()
    val hasDetails: Boolean get() = hasPages || otherQueries.isNotEmpty()

    val searchLabel: String get() = tr(if (count == 1) "1 web search" else "$count web searches", "웹 검색 ${count}회")

    /** The queries alone when all cited pages are on cards or there are no citations. */
    val sheetTitle: String
        get() = when {
            !hasPages -> tr("Searched for", "검색어")
            groups.isEmpty() -> tr("Sources cited", "인용한 출처")
            else -> tr("Sources", "출처")
        }

    val buttonLabel: String
        get() {
            if (!hasPages) return searchLabel
            if (count == 0) return tr("Sources · $sourceCount", "출처 ${sourceCount}개")
            val sources = tr(if (sourceCount == 1) "1 source cited" else "$sourceCount sources cited", "출처 ${sourceCount}개")
            return "$searchLabel · $sources"
        }
}

internal fun searchSummary(extras: ReplyExtras, cards: List<CardSpec> = emptyList()): SearchSummary {
    // A results card may list only some of the reply's citations. Keep every other page and all queries.
    val cited = extras.sources.map { Citation(it.title, it.url) }.indexByUrl()
    val pages = cited.mapValuesTo(linkedMapOf()) { (_, page) -> SourceLink(page.title, page.url) }
    for (card in cards) {
        if (card !is ResultsCard) continue
        for (source in card.footerSources()) pages.remove(source.url.citationUrlKey())
    }
    val groupedUrls = mutableSetOf<String>()
    val shownQueries = mutableSetOf<String>()
    val urlsByQueries = linkedMapOf<List<String>, MutableSet<String>>()
    val searchesWithoutPages = mutableListOf<List<String>>()
    for (search in extras.searchDetails) {
        val queries = search.queries.map(String::trim).filter(String::isNotEmpty).distinct()
        val found = search.sources.map { it.url.citationUrlKey() }.filter(pages::containsKey)
        if (queries.isEmpty() || found.isEmpty()) {
            searchesWithoutPages += queries
            continue
        }
        groupedUrls += found
        shownQueries += queries
        urlsByQueries.getOrPut(queries) { linkedSetOf() }.addAll(found)
    }
    return SearchSummary(
        count = maxOf(extras.webSearches, extras.searchDetails.size),
        sourceCount = cited.size,
        groups = urlsByQueries.map { (queries, urls) -> SearchGroup(queries, urls.map(pages::getValue)) },
        cited = pages.filterKeys { it !in groupedUrls }.values.toList(),
        otherQueries = searchesWithoutPages.flatten().distinct().filterNot { it in shownQueries },
    )
}

/** "1 web search": above the answer while a run is live, and under a saved answer that has nothing to list. */
@Composable
internal fun SearchLine(summary: SearchSummary) {
    Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        Icon(PuIcons.Search, null, tint = pu.textSub, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(summary.searchLabel, fontSize = 13.5.sp, color = pu.textSub)
    }
}

/** Opens the cited pages and reported queries for a saved answer. */
@Composable
internal fun SourcesButton(summary: SearchSummary, onCardAction: (CardAction) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val clickLabel = if (summary.hasPages) tr("Show sources", "출처 보기") else tr("Show search queries", "검색어 보기")
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClickLabel = clickLabel) { open = true }
            .padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(PuIcons.Search, null, tint = pu.textSub, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(summary.buttonLabel, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = pu.text2)
    }
    if (open) SourcesSheet(summary, onCardAction) { open = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourcesSheet(summary: SearchSummary, onCardAction: (CardAction) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(
        modifier = Modifier.logTaps("sheet"),
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = pu.surface,
        scrimColor = pu.scrim,
        dragHandle = {
            Box(Modifier.padding(top = 10.dp, bottom = 10.dp).size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(pu.inputBorder))
        },
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 28.dp).verticalScroll(rememberScrollState())) {
            SheetTitle(summary.sheetTitle)
            if (summary.hasPages) {
                for (group in summary.groups) {
                    QueryHeading(group.queries)
                    for (page in group.pages) SourceRow(page, onCardAction)
                }
                if (summary.cited.isNotEmpty()) {
                    // Pages no search is known to have found; the sheet's title names them when that holds for all.
                    if (summary.groups.isNotEmpty()) SectionHeading(tr("Sources cited", "인용한 출처"))
                    for (page in summary.cited) SourceRow(page, onCardAction)
                }
                if (summary.otherQueries.isNotEmpty()) {
                    SectionHeading(if (summary.groups.isEmpty()) tr("Searched for", "검색어") else tr("Other searches", "다른 검색어"))
                }
            }
            for (query in summary.otherQueries) {
                Text(query, Modifier.padding(horizontal = 4.dp, vertical = 4.dp), fontSize = 13.5.sp, lineHeight = 19.sp, color = pu.text2)
            }
        }
    }
}

@Composable
private fun SheetTitle(text: String) {
    Text(text, Modifier.semantics { heading() }.padding(start = 4.dp, bottom = 6.dp), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = pu.text)
}

@Composable
private fun SectionHeading(text: String) {
    Text(text, Modifier.semantics { heading() }.padding(start = 4.dp, top = 14.dp, bottom = 4.dp), fontSize = 12.5.sp, color = pu.textSub)
}

/** The queries above a group of cited pages, read as one heading. */
@Composable
private fun QueryHeading(queries: List<String>) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { heading() }.padding(start = 4.dp, top = 14.dp, bottom = 4.dp),
    ) {
        Icon(PuIcons.Search, null, tint = pu.textSub, modifier = Modifier.padding(top = 2.dp).size(14.dp))
        Spacer(Modifier.width(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            for (query in queries) Text(query, fontSize = 12.5.sp, lineHeight = 17.sp, color = pu.textSub)
        }
    }
}

/** One cited page: the site, then the page title in bold. The whole row opens the page. */
@Composable
private fun SourceRow(source: SourceLink, onCardAction: (CardAction) -> Unit) {
    val url = remember(source.url) { source.url.toHttpUrlOrNull() }
    val site = url?.host.orEmpty().removePrefix("www.")
    // Providers sometimes return just the URL or domain in place of a page title.
    val title = source.title.takeUnless { it.isBlank() || it == source.url || it.removePrefix("www.").equals(site, ignoreCase = true) }
    val link = if (url == null) Modifier else Modifier.clickable(
        role = Role.Button,
        onClickLabel = tr("Open source", "출처 열기"),
    ) { onCardAction(CardAction.OpenUrl(url.toString())) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).then(link).heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        if (title != null && site.isNotEmpty()) Text(site, fontSize = 12.sp, color = pu.textSub)
        Text(title ?: site.ifEmpty { source.url }, fontSize = 14.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, color = pu.text)
    }
}
