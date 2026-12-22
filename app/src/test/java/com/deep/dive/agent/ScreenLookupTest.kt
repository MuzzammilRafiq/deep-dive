package com.deep.dive.agent

import com.deep.dive.model.InputItem
import com.deep.dive.model.ModelOptions
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenLookupTest {
    private val title = "Top 5 Android 17 Features: I Swear It's New!"
    private val second = "Android 17 - Every Single Feature Explained!"
    private val third = "Android 17 Is the Biggest Upgrade in Years"

    private fun page(vararg titles: String, preview: String? = null, frame: Long = 0L) =
        TreeCompressor.compress(results(titles.toList(), preview)).copy(visualHash = frame)

    @Test fun keepingTitlesAcrossPagesDoesNotKeepPlaybackOrHiddenTextInstead() {
        val screen = page(title, preview = "Speech from a preview")
        val digest = ScreenJournal.digest(screen.copy(fullLabels = mapOf(1 to "private untruncated label")))
        assertTrue(digest, title in digest)
        assertFalse("private untruncated label" in digest)
        assertFalse(title in ScreenJournal.digest(screen.copy(captureBlocked = true)))
        val rows = page(second, third)
        val next = ScreenJournal.digest(rows)
        assertTrue(next, next.indexOf(second) >= 0 && next.indexOf(third) > next.indexOf(second))
        assertTrue(ScreenJournal.digest(page(*Array(45) { "Item $it " + "a".repeat(80) })).length < 550)
    }

    @Test fun smallReadsUseTheChosenModelWithNoHostedSearchAndRestoreNormalTasks() {
        val lookup = ScreenLookup(35)
        val options = ModelOptions("chosen", fast = true, effort = "medium", webSearch = true)
        assertEquals(options.copy(effort = "low", webSearch = false), ScreenLookup.options(options))
        assertEquals("high", ScreenLookup.options(options.copy(effort = "high")).effort)
        val prompt = lookup.prompt(AgentPrompt.build(Personalization(), true, true))
        assertFalse(AgentPrompt.WEB_SEARCH_HINT in prompt)
        assertTrue("Once 35 are verified" in prompt)
    }

    @Test fun anyAppCanChangePlaybackWithoutDiscardingMatchingResults() {
        for (app in listOf("org.example.catalog", "dev.reader", "com.google.android.youtube")) {
            val base = page(second, third).copy(packageName = app)
            val animated = page(second, third, preview = "次の項目", frame = 123).copy(packageName = app)
            assertNotEquals(ScreenJournal.exactPrint(base), ScreenJournal.exactPrint(animated))
            val key = base.listReading()
            assertTrue(key != null)
            assertEquals(key, animated.listReading())
            assertNotEquals(key, page(second, "Another video", preview = "caption").copy(packageName = app).listReading())
            assertNull(animated.copy(captureBlocked = true).listReading())
            assertNotEquals(key, animated.copy(packageName = "other").listReading())
        }
    }

    @Test fun itemValuesWindowChangesAndFormFieldsAreNeverPlayback() {
        val snap = results(listOf("€120", "€130"), preview = "moving")
        val before = TreeCompressor.compress(snap).listReading()
        assertTrue(before != null)
        fun changed(i: Int, edit: (UiNode) -> UiNode) = TreeCompressor.compress(
            snap.copy(roots = snap.roots.mapIndexed { index, node -> if (index == i) edit(node) else node }),
        ).listReading()
        assertNotEquals(before, changed(snap.roots.lastIndex) { it.copy(text = "€131") })
        assertNotEquals(before, changed(1) { it.copy(editable = true) })
        assertNotEquals(before, changed(1) { it.copy(windowId = 2) })
        assertNotEquals(before, changed(1) { it.copy(checkable = true) })
        assertNotEquals(before, changed(snap.roots.lastIndex) { it.copy(selected = true) })
        assertNull(page(preview = "only playback").listReading())
    }

    @Test fun nestedRowsAreStillContentEvenWhenTheyIncludeSliders() {
        val snap = results(listOf("Total 15", "Quantity"))
        val list = snap.roots.single { it.scrollable }
        val rows = snap.roots.takeLast(2).mapIndexed { i, node -> node.copy(path = list.path + i) }
        fun reading(value: String) = TreeCompressor.compress(snap.copy(roots = listOf(
            list.copy(children = listOf(rows.first(), rows.last().copy(className = "Slider", text = value))),
        ))).listReading()
        val original = reading("15")
        assertTrue(original != null)
        assertNotEquals(original, reading("16"))
    }

    @Test fun differentControlNamesAndLayerPositionDoNotMatter() {
        val base = results(listOf("Ticket 34"))
        val items = base.roots.toMutableList()
        val listIndex = items.indexOfFirst { it.scrollable }
        val control = items.last().copy(bounds = Bounds(0, 500, 1050, 540), hasRange = true,
            path = listOf(3, 0), className = "custom.Widget", text = "経過")
        items.add(listIndex, control)
        items.add(listIndex, control.copy(hasRange = false, path = listOf(3, 1), text = "字幕"))
        assertEquals(TreeCompressor.compress(base).listReading(),
            TreeCompressor.compress(base.copy(roots = items)).listReading())
    }

    private val down = InputItem.FunctionCall("d", "scroll", """{"direction":"down","index":12}""")
    private val up = InputItem.FunctionCall("u", "scroll", """{"direction":"up","index":17}""")
    private val back = InputItem.FunctionCall("s", "swipe", """{"x1":500,"x2":500,"y1":250,"y2":800}""")
    private val batch = InputItem.FunctionCall("b", "batch",
        """{"actions":[{"tool":"scroll","args":{"direction":"up"}},{"tool":"wait","args":{"ms":350}}]}""")

    private fun moved(screen: com.deep.dive.screen.CompressedScreen) =
        ToolResult("OK", screen, null, null, fact = ActionFact.Dispatched("scroll", true))

    @Test fun repeatedListsAreBlockedAcrossChangingFramesIndicesAndGestureTypes() {
        val a = page(title)
        val b = page(second, third)
        val nav = ListNavigation()
        nav.record(down, a, moved(b))
        nav.record(up, page(second, third, preview = "Hello"), moved(page(title, frame = 15)))
        assertNull(nav.refusal(down, a))
        nav.record(down, a, moved(page(second, third, frame = 16)))
        nav.record(back, b, ToolResult("STOPPED", b, null, null, fact = ActionFact.TargetChanged))
        for (call in listOf(up, back, batch)) {
            assertTrue(nav.refusal(call, page(second, third, preview = "Next caption"))!!.startsWith("NOT RUN: loop"))
        }
        assertNull(nav.refusal(down, b))
        assertNull(nav.refusal(back, page(second, "Video 4")))
        assertNull(nav.refusal(back, b.copy(packageName = "other")))
        assertNull(nav.refusal(up, b.copy(captureBlocked = true)))
        nav.reset()
        assertNull(nav.refusal(up, b))
    }

    @Test fun horizontalCarouselRecognizesRoundTripsOnlyOnTheSameAxis() {
        fun carousel(label: String) = TreeCompressor.compress(results(listOf(label)).let { snap ->
            snap.copy(roots = snap.roots.map { if (it.scrollable) it.copy(horizontal = true) else it })
        })
        val left = InputItem.FunctionCall("l", "scroll", """{"direction":"left"}""")
        val right = InputItem.FunctionCall("r", "scroll", """{"direction":"right"}""")
        val fingerRight = InputItem.FunctionCall("s", "swipe", """{"x1":100,"x2":800,"y1":500,"y2":500}""")
        val a = carousel("Folio 1")
        val b = carousel("Folio 2")
        val nav = ListNavigation()
        nav.record(right, a, moved(b))
        nav.record(left, b, moved(a))
        nav.record(right, a, moved(b))
        assertTrue(nav.refusal(fingerRight, b) != null)
        assertNull(nav.refusal(up, b))
        assertNull(nav.refusal(right, b))
        assertNull(nav.refusal(left, carousel("Folio 3")))
    }

    @Test fun forwardProgressAndNewNumbersArePreserved() {
        val nav = ListNavigation()
        for (i in 1..8) {
            val from = page("Episode $i")
            assertNull(nav.refusal(down, from))
            nav.record(down, from, moved(page("Episode ${i + 1}")))
        }
    }

    companion object {
        fun results(titles: List<String>, preview: String? = null): ScreenSnapshot {
            val nodes = mutableListOf<UiNode>()
            fun node(label: String, y: Int, cls: String = "Button", list: Boolean = false) {
                nodes += UiNode(1, listOf(nodes.size), cls, label, null, null, null,
                    Bounds(0, y, 1080, if (list) 2380 else y + 40),
                    clickable = !list, scrollable = list, moreAfter = list)
            }
            if (preview != null) {
                node("音量", 450)
                node(preview, 550)
                node("00:02", 600, "SeekBar")
                node("字幕", 500)
            }
            listOf("Buscar", "Novedades", "Opciones", "Favoritos", "Más", "A", "B", "C", "D", "E", "F")
                .forEachIndexed { i, label -> node(label, 10 + i * 24) }
            node("", 320, "RecyclerView", list = true)
            titles.forEachIndexed { i, label -> node(label, 350 + i * 45) }
            return ScreenSnapshot("org.example.catalog", 1080, 2400, nodes)
        }
    }
}
