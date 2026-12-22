package com.deep.dive.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A hosted web tool call. [sources] are results for the whole search, separate from the answer's citations. */
data class WebSearchCall(
    val id: String?,
    val queries: List<String>,
    val sources: List<Citation> = emptyList(),
    /** Opening a known page or finding text within it uses the web tool without running another search. */
    val isSearch: Boolean = true,
) {
    /** Later events for the same item can fill in the query, the action type, or the result URLs. */
    internal fun updatedBy(update: WebSearchCall) = update.copy(
        queries = (queries + update.queries).distinct(),
        sources = (update.sources + sources).withUniqueUrls(),
        isSearch = isSearch && update.isSearch,
    )
}

/** A provider-supplied page title and web URL. */
data class Citation(val title: String, val url: String)

/** Ignore the tag OpenAI adds to cited URLs when matching cited pages. Keep the original URL for opening. */
internal fun String.citationUrlKey(): String {
    val url = toHttpUrlOrNull() ?: return this
    val parameters = url.encodedQuery?.split('&') ?: return url.toString()
    val remaining = parameters.filterNot { it == "utm_source=openai" }
    if (remaining.size == parameters.size) return url.toString()
    val query = if (remaining.isEmpty()) null else remaining.joinToString("&")
    return url.newBuilder().encodedQuery(query).build().toString()
}

/** Providers sometimes return just the URL or domain in place of a page title. */
private fun Citation.hasPageTitle(): Boolean {
    if (title.isBlank() || title == url) return false
    val target = url.toHttpUrlOrNull() ?: return true
    if (title.toHttpUrlOrNull() == target) return false
    val host = target.host
    return !title.equals(host, ignoreCase = true) && !title.equals(host.removePrefix("www."), ignoreCase = true)
}

internal fun Citation.withTitleFrom(other: Citation): Citation =
    if (!hasPageTitle() && other.hasPageTitle()) copy(title = other.title) else this

/** Keep link order and the first available page title for each URL. */
internal fun Iterable<Citation>.indexByUrl(): Map<String, Citation> {
    val pages = linkedMapOf<String, Citation>()
    for (page in this) {
        val key = page.url.citationUrlKey()
        pages[key] = pages[key]?.withTitleFrom(page) ?: page
    }
    return pages
}

internal fun Iterable<Citation>.withUniqueUrls(): List<Citation> = indexByUrl().values.toList()

/** The model-hosted web search tool and the parts of a response it adds. */
object WebSearch {
    /** Added to the request's `tools` when web search is on. */
    val TOOL: JsonObject = buildJsonObject {
        put("type", "web_search")
        put("external_web_access", true)
    }

    /** A `web_search_call` output item, or null for any other item. Reads `action.queries`, else `action.query`. */
    fun parseCall(item: JsonObject): WebSearchCall? {
        if (item.string("type") != "web_search_call") return null
        val action = item["action"] as? JsonObject
        val type = action?.string("type")
        if (type != null && type != "search") return WebSearchCall(item.string("id"), emptyList(), isSearch = false)
        val many = (action?.get("queries") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .orEmpty()
        val queries = many.ifEmpty { listOfNotNull(action?.string("query")?.trim()?.takeIf(String::isNotEmpty)) }
        val sources = (action?.get("sources") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(::link) }.withUniqueUrls()
        return WebSearchCall(item.string("id"), queries, sources)
    }

    /** The `url_citation`s of the response's message items, first occurrence of each URL, http(s) only. */
    fun citations(output: JsonArray): List<Citation> {
        val cited = mutableListOf<Citation>()
        for (item in output) {
            val obj = item as? JsonObject ?: continue
            if (obj.string("type") != "message") continue
            for (part in obj["content"] as? JsonArray ?: continue) {
                for (a in (part as? JsonObject)?.get("annotations") as? JsonArray ?: continue) {
                    val ann = a as? JsonObject ?: continue
                    if (ann.string("type") != "url_citation") continue
                    link(ann)?.let(cited::add)
                }
            }
        }
        return cited.withUniqueUrls()
    }

    /**
     * The hosted search's inline citation marks removed from [text]: "\uE200cite\uE202turn0search1\uE201" and any
     * stray private-use character of that range. A mark still open at the end (mid-stream) is dropped too.
     * Where a mark, or marks in a row, had spaces or tabs on both sides, only the ones before them stay, or all of
     * them at the start of a line. None stay before a line feed or at the end of the text.
     */
    fun stripMarks(text: String): String {
        if (text.none { it in '\uE200'..'\uE2FF' }) return text
        // Each mark becomes one \uE200, so that MARK_RUN can take a run of marks and the spaces or tabs around and
        // between them in one match. Only the first stretch of those stays, whole: a mark between two sentences
        // usually has a space on each side, and keeping both would leave two. It is the first because, while an
        // answer streams, the spaces before its first mark are already part of the streamed text. At the start of
        // a line, all of them stay: there they are indentation, which sets a bullet's level.
        val marked = MARK.replace(text, "\uE200")
        return MARK_RUN.replace(marked) { run ->
            val stretches = run.value.split('\uE200')
            val lineStart = run.range.first == 0 || marked[run.range.first - 1] == '\n'
            if (lineStart) stretches.joinToString("") else stretches.firstOrNull(String::isNotEmpty).orEmpty()
        }
            .replace(TRAILING_SPACES, "\n")
            .replace(EXCESS_NEWLINES, "\n\n")
            .trimEnd()
    }

    private val MARK = Regex("\uE200[^\uE200\uE201]*(?:\uE201|$)|[\uE200-\uE2FF]")
    /**
     * Marks in a row, each already one \uE200, with the spaces or tabs before, between and after them. The
     * lookbehind stops a match from starting inside a stretch of spaces or tabs, so that a long stretch with no
     * mark after it is read once rather than once from each of its spaces.
     */
    private val MARK_RUN = Regex("""(?<![ \t])[ \t]*\uE200[ \t\uE200]*""")
    private val TRAILING_SPACES = Regex("""[ \t]+\n""")
    private val EXCESS_NEWLINES = Regex("""\n{3,}""")

    private val WHITESPACE = Regex("""\s+""")

    internal fun link(page: JsonObject): Citation? {
        val url = page.string("url")?.trim() ?: return null
        if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return null
        val host = url.toHttpUrlOrNull()?.host ?: return null
        // A provider's title for a PDF can be a piece of the page's text, line breaks included: keep it on one line.
        val title = page.string("title")?.replace(WHITESPACE, " ")?.trim()?.takeIf(String::isNotEmpty) ?: host.removePrefix("www.")
        return Citation(title, url)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
