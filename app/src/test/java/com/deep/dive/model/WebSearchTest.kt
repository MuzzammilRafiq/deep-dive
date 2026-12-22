package com.deep.dive.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchTest {
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    @Test fun extractsQueriesFromWebSearchCall() {
        val single = WebSearch.parseCall(obj("""{"type":"web_search_call","id":"ws_1","status":"completed","action":{"type":"search","query":"주말 전시"}}"""))
        assertEquals(WebSearchCall("ws_1", listOf("주말 전시")), single)
        val many = WebSearch.parseCall(obj("""{"type":"web_search_call","id":"ws_2","action":{"type":"search","query":"a","queries":["a","b"]}}"""))
        assertEquals(listOf("a", "b"), many!!.queries)
        val pending = WebSearch.parseCall(obj("""{"type":"web_search_call","id":"ws_3","status":"in_progress"}"""))
        assertEquals(WebSearchCall("ws_3", emptyList()), pending)
        assertNull(WebSearch.parseCall(obj("""{"type":"message","id":"m"}""")))
    }

    @Test fun collectsUrlCitations() {
        val output = Json.parseToJsonElement(
            """[
              {"type":"web_search_call","id":"ws_1","action":{"type":"search","query":"x"}},
              {"type":"message","content":[{"type":"output_text","text":"…","annotations":[
                {"type":"url_citation","url":"https://museum.example/a","title":"시립 미술관","start_index":0,"end_index":3},
                {"type":"url_citation","url":"https://museum.example/a","title":"dup","start_index":5,"end_index":6},
                {"type":"file_citation","file_id":"f"},
                {"type":"url_citation","url":"https://blog.example.com/post","title":""},
                {"type":"url_citation","url":"https://WWW.PAPER.example:443/","title":"paper.example"},
                {"type":"url_citation","url":"https://www.paper.example/","title":"Publication"},
                {"type":"url_citation","url":"javascript:alert(1)","title":"bad"}
              ]}]}
            ]""",
        ).jsonArray
        assertEquals(
            listOf(Citation("시립 미술관", "https://museum.example/a"), Citation("blog.example.com", "https://blog.example.com/post"),
                Citation("Publication", "https://WWW.PAPER.example:443/")),
            WebSearch.citations(output),
        )
    }

    @Test fun aTitleWithLineBreaksIsKeptOnOneLine() {
        // What a provider sent as the title of a PDF: a piece of the page's text.
        val page = obj("""{"type":"url_citation","url":"https://example.org/55_Fujisan.pdf#page=7","title":"(55. Fujisan)\n\n- Eruption of 1707\n\nTable 55-1 "}""")
        assertEquals(Citation("(55. Fujisan) - Eruption of 1707 Table 55-1", "https://example.org/55_Fujisan.pdf#page=7"), WebSearch.link(page))
    }

    @Test fun equivalentSearchResultsKeepTheFirstUrlAndDistinctDestinationsStaySeparate() {
        val first = "http://Museum.example:80/Hours?day=Sat#entry"
        val equivalent = "http://museum.example/Hours?day=Sat#entry"
        val distinct = listOf(
            "http://museum.example/hours?day=Sat#entry",
            "http://museum.example/Hours?day=Sun#entry",
            "http://museum.example/Hours?day=Sat#exit",
            "http://museum.example:8080/Hours?day=Sat#entry",
            "https://museum.example/Hours?day=Sat#entry",
        )
        val urls = listOf(first, equivalent) + distinct
        val sources = urls.joinToString { url ->
            if (url == equivalent) """{"url":"$url","title":"Hours"}""" else """{"url":"$url"}"""
        }
        val call = WebSearch.parseCall(obj("""{"type":"web_search_call","action":{"query":"hours","sources":[$sources]}}"""))!!
        assertEquals(listOf(first) + distinct, call.sources.map { it.url })
        assertEquals("Hours", call.sources.first().title)
    }

    @Test fun openAiTagLeavesOtherReferralValuesAndEncodedQueryDataIntact() {
        val original = "https://example.org/page?utm_source=partner&tag=a%26b&empty=#part"
        val tagged = "https://example.org/page?utm_source=partner&utm_source=openai&tag=a%26b&empty=#part"
        assertEquals(original, tagged.citationUrlKey())
        val encodedValue = "https://example.org/page?tag=a%26utm_source=openai#part"
        assertEquals(encodedValue, encodedValue.citationUrlKey())
    }

    @Test fun readingAPageIsWebToolUseButDoesNotRunASearch() {
        for (action in listOf("open_page", "find_in_page")) {
            val call = WebSearch.parseCall(obj("""{"type":"web_search_call","id":"ws","action":{"type":"$action","url":"https://a.example","pattern":"hours"}}"""))
            assertEquals(WebSearchCall("ws", emptyList(), isSearch = false), call)
        }
        assertEquals(WebSearchCall("ws", emptyList()), WebSearch.parseCall(obj("""{"type":"web_search_call","id":"ws","action":{"type":"search"}}""")))
    }

    @Test fun stripsInlineCitationMarks() {
        val raw = "분산해도 손실을 막을 수는 없습니다.\n\uE200cite\uE202turn853051search1\uE202turn853051search4\uE201\n\n토스에서 확인했어요."
        assertEquals("분산해도 손실을 막을 수는 없습니다.\n\n토스에서 확인했어요.", WebSearch.stripMarks(raw))
        assertEquals("맑아요 12도.", WebSearch.stripMarks("맑아요 12도. \uE200cite\uE202turn0search0\uE201"))
        // Mid-stream, a mark not yet closed is hidden.
        assertEquals("맑아요", WebSearch.stripMarks("맑아요 \uE200cite\uE202tur"))
        assertEquals("그대로 둬요 (cite)", WebSearch.stripMarks("그대로 둬요 (cite)"))
    }

    @Test fun aRemovedMarkDoesNotJoinTheSpacesAroundIt() {
        // As in real answers: a mark after a sentence, with the next sentence on the same line.
        assertEquals(
            "후지산은 해발 3,776m예요. 마지막 분화는 1707년이에요.",
            WebSearch.stripMarks("후지산은 해발 3,776m예요. \uE200cite\uE202turn0search4\uE201 마지막 분화는 1707년이에요."),
        )
        // Inside a sentence, two marks in a row, and the end of a table cell.
        assertEquals("서울은 맑아요.", WebSearch.stripMarks("서울은 \uE200cite\uE202turn0search0\uE201 맑아요."))
        assertEquals(
            "맑아요. 내일은 비가 와요.",
            WebSearch.stripMarks("맑아요. \uE200cite\uE202turn0search0\uE201 \uE200cite\uE202turn0search1\uE201 내일은 비가 와요."),
        )
        assertEquals("| 무료 배송. |", WebSearch.stripMarks("| 무료 배송. \uE200cite\uE202turn0view0\uE201 |"))
        // A mark that touches no space leaves none; a space only between two marks still leaves one.
        assertEquals("맑아요", WebSearch.stripMarks("맑\uE200cite\uE202turn0search0\uE201아요"))
        assertEquals("맑아요 내일은", WebSearch.stripMarks("맑아요\uE200cite\uE202turn0search0\uE201 \uE200cite\uE202turn0search1\uE201내일은"))
        // Spaces on one side of a mark stay as written: indentation at the start of a line, and four after a mark.
        assertEquals("목록:\n  - 항목", WebSearch.stripMarks("목록:\n\uE200cite\uE202turn0search2\uE201  - 항목"))
        assertEquals("합계:    42", WebSearch.stripMarks("합계:\uE200cite\uE202turn0search0\uE201    42"))
        // With spaces or tabs on both sides, all of those before the mark stay and none after it: two spaces stay
        // two, and a tab stays a tab. A double space away from a mark stays too.
        assertEquals("맑아요.  내일은", WebSearch.stripMarks("맑아요.  \uE200cite\uE202turn0search0\uE201 내일은"))
        assertEquals("맑아요.\t내일은", WebSearch.stripMarks("맑아요.\t\uE200cite\uE202turn0search0\uE201 내일은"))
        assertEquals("두 칸  띄운 글 끝", WebSearch.stripMarks("두 칸  띄운 글 \uE200cite\uE202turn0search0\uE201 끝"))
        // At the start of a line all of them stay: they are indentation, and two spaces keep a bullet nested.
        assertEquals("- 과일\n  - 사과", WebSearch.stripMarks("- 과일\n \uE200cite\uE202turn0search0\uE201 - 사과"))
        // A stray opening character not closed before the next mark is removed on its own, so the spaces after it
        // still count.
        assertEquals("맑아요 내일은", WebSearch.stripMarks("맑아요\uE200 내일은 \uE200cite\uE202turn0search0\uE201"))
        assertEquals("목록:\n  - 항목", WebSearch.stripMarks("목록:\n\uE200  - 항목 \uE200cite\uE202turn0search0\uE201"))
    }

    @Test fun streamedTextIsTheStartOfTheFinalText() {
        // Like a real answer, and with two spaces before the mark, which the streamed text keeps at its end until
        // the mark arrives.
        val answers = listOf(
            "후지산은 해발 3,776m예요. \uE200cite\uE202turn0search4\uE201 마지막 분화는 1707년이에요.",
            "후지산은 해발 3,776m예요.  \uE200cite\uE202turn0search4\uE201 마지막 분화는 1707년이에요.",
        )
        for (raw in answers) {
            val whole = WebSearch.stripMarks(raw)
            for (end in 1..raw.length) {
                val shown = WebSearch.stripMarks(raw.substring(0, end))
                assertTrue("after $end characters: $shown", whole.startsWith(shown))
            }
        }
    }
}
