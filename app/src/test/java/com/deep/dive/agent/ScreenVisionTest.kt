package com.deep.dive.agent

import com.deep.dive.model.InputItem
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.ScreenCoordinates
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import com.deep.dive.service.VisualHash
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ScreenVisionTest {
    private val canvas = UiNode(1, listOf(0), "MapView", "Map", null, null, null, Bounds(0, 0, 1440, 3120), clickable = true)
    private val page = ScreenSnapshot("maps", 1440, 3120, listOf(canvas))
    private fun call(tool: String, args: String) = InputItem.FunctionCall("id", tool, args)

    @Test fun normalizedCoordinatesUseBothAxesAndClampOnlyTheLastPixel() {
        for ((width, height) in listOf(1440 to 3120, 1080 to 2400, 3120 to 1440)) {
            val coords = ScreenCoordinates(width, height)
            assertEquals(width / 4, coords.x(250))
            assertEquals(height * 3 / 4, coords.y(750))
            assertEquals(width - 1, coords.x(1000))
            assertEquals(height - 1, coords.y(1000))
            assertEquals(0, coords.x(0))
            val node = canvas.copy(bounds = Bounds(0, height / 2, width / 2, height))
            val screen = TreeCompressor.compress(ScreenSnapshot("maps", width, height, listOf(node)))
            assertTrue(screen.text, screen.text.endsWith("(250,750)"))
            assertEquals(coords.x(250) to coords.y(750), screen.tapPoint(1))
        }
    }

    @Test fun markerProjectionUsesActualImageSizeOnEachAxis() {
        val mark = ScreenMark(1, Bounds(360, 780, 1080, 2340))
        val tag = MarkLayout.place(listOf(mark), 590f / 1440, 590, 1280, 1280f / 3120) { 10f }.single()
        assertEquals(147.5f, tag.box.left, 0.001f)
        assertEquals(320f, tag.box.top, 0.001f)
        assertEquals(442.5f, tag.box.right, 0.001f)
        assertEquals(960f, tag.box.bottom, 0.001f)
    }

    @Test fun pointGesturesNeverBecomeContainerClicksOrRepeat() = runTest {
        val device = FakeDeviceController(listOf(page)).apply { clickWorks = true }
        val executor = ToolExecutor(device, FakeUserGate())
        val start = executor.observe()
        val args = """{"x":250,"y":750}"""
        val tap = executor.execute(call("tap", args), start.screen)
        executor.execute(call("long_press", args), tap.screen)
        val invalid = executor.execute(call("tap", """{"x":1001,"y":100}"""), tap.screen)
        assertTrue(invalid.output.startsWith("ERROR"))
        assertEquals(listOf("tap(360,2340)", "longPress(360,2340)"), device.calls.filter {
            it.startsWith("tap(") || it.startsWith("longPress(") || it.startsWith("click(")
        })
    }

    @Test fun swipeRiskFollowsTheStartMovedAwayFromTheSystemEdge() = runTest {
        val page = page.copy(roots = listOf(canvas.copy(text = "Pay", bounds = Bounds(125, 1450, 180, 1600))))
        val inner = FakeDeviceController(listOf(page))
        val device = object : DeviceController by inner {
            override fun planSwipe(x1: Int, y1: Int, x2: Int, y2: Int) = SwipePath(150, y1, x2, y2)
        }
        val gate = FakeUserGate().apply { confirmResult = false }
        val executor = ToolExecutor(device, gate)
        val result = executor.execute(call("swipe", """{"x1":0,"y1":500,"x2":900,"y2":500}"""), executor.observe().screen)
        assertEquals("CANCELLED by user", result.output)
        assertTrue(inner.calls.none { it.startsWith("swipe(") })
    }

    @Test fun aCanvasChangeCannotTriggerTheFallbackOrLoopGuard() = runTest {
        val device = FakeDeviceController(listOf(page)).apply {
            clickWorks = true
            snapshotHook = { tree ->
                if ("click(Map)" in calls) screenshotResult = byteArrayOf(7)
                tree
            }
        }
        val executor = ToolExecutor(device, FakeUserGate())
        val before = executor.observe().screen!!
        val after = executor.execute(call("tap", """{"index":1}"""), before)
        assertFalse(after.output, "no visible change" in after.output)
        assertEquals(1, device.calls.count { it == "click(Map)" })
        assertFalse(device.calls.any { it.startsWith("tap(") })
        assertNotEquals(before.visualHash, after.screen!!.visualHash)
        val journal = ScreenJournal()
        repeat(2) { journal.revisit(it, "tap", before, before) }
        assertNotNull(journal.loopRefusal("tap", before))
        assertNull(journal.loopRefusal("tap", after.screen))
        assertNull(journal.revisit(3, "tap", after.screen, before))
    }

    @Test fun hashDetectsColourAndLocalChangesOnFlatSurfaces() {
        val pixels = IntArray(VisualHash.SIZE * VisualHash.SIZE)
        val black = VisualHash.of(pixels)
        pixels.fill(0xff0000)
        val red = VisualHash.of(pixels)
        assertNotEquals(black, red)
        pixels.fill(0x00ff00, 0, 32)
        assertNotEquals(red, VisualHash.of(pixels))
    }

    @Test fun eventDuringCaptureRebuildsBothTheTreeAndMarksOnce() = runTest {
        val moved = page.copy(roots = listOf(canvas.copy(text = "Updated", bounds = Bounds(20, 40, 80, 160))))
        val inner = FakeDeviceController(listOf(page, moved))
        val device = object : DeviceController by inner {
            var revision = 0L
            override fun screenRevision() = revision
            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? {
                val image = inner.screenImage(marks, width, height)
                if (revision++ == 0L) inner.screenshotResult = byteArrayOf(42)
                return image
            }
        }
        val result = ToolExecutor(device, FakeUserGate()).observe()
        assertEquals(listOf(canvas.bounds, moved.roots.single().bounds), inner.marks.map { it.single().bounds })
        assertArrayEquals(byteArrayOf(42), result.screenshot)
        assertEquals("Updated", result.screen!!.labels[1])
        assertFalse(result.output.contains("\"Map\""))
    }

    /** Every capture is followed by an event, and every read finds the button [step] px further down. */
    private fun restless(step: Int, window: (Int) -> Int = { 1 }): Pair<FakeDeviceController, DeviceController> {
        var reads = 0
        val inner = FakeDeviceController(listOf(page))
        inner.snapshotHook = { tree ->
            val top = step * reads++
            tree.copy(roots = listOf(canvas.copy(className = "Button", text = "Play", windowId = window(reads), bounds = Bounds(0, top, 100, top + 100))))
        }
        return inner to object : DeviceController by inner {
            var revision = 0L
            override fun screenRevision() = revision
            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int) =
                inner.screenImage(marks, width, height).also { revision++ }
        }
    }

    @Test fun aScreenThatNeverRestsIsShownWithTheListItsMarksWereDrawnFrom() = runTest {
        val (inner, device) = restless(step = 10)
        val result = ToolExecutor(device, FakeUserGate()).observe()
        assertFalse(result.output, "could not be read" in result.output || "capture failed" in result.output)
        assertNotNull(result.screenshot)
        assertFalse(result.screen!!.captureBlocked)
        assertEquals(2, inner.marks.size)
        assertEquals(inner.marks.last().single().bounds, result.screen.elements.getValue(1).bounds)
        assertTrue("it may come to rest first", "waitForIdle()" in inner.calls.dropWhile { it != "screenshot()" })
    }

    @Test fun anActionOnAScreenThatNeverRestsUsesTheNewestRead() = runTest {
        val (inner, device) = restless(step = 10)
        val executor = ToolExecutor(device, FakeUserGate())
        val seen = executor.observe().screen
        val result = executor.execute(call("tap", """{"index":1}"""), seen)
        assertTrue(result.output, result.output.startsWith("OK"))
        val before = inner.calls.takeWhile { !it.startsWith("tap(") }
        val top = 10 * (before.count { it == "snapshot()" } - 1)
        assertEquals("tap(50,${top + 50})", inner.calls.single { it.startsWith("tap(") })
    }

    @Test fun aWindowThatComesUpDuringEveryCaptureIsWithheldAndNotCalledAFailedCapture() = runTest {
        val (_, device) = restless(step = 10, window = { it })
        val result = ToolExecutor(device, FakeUserGate()).observe()
        assertTrue(result.screen!!.captureBlocked)
        assertNull(result.screenshot)
        assertFalse(result.output, "Play" in result.output)
        assertTrue(result.output, "still changing" in result.output)
        assertFalse(result.output, "capture failed" in result.output)
    }

    @Test fun legacyAndNormalizedRouteSwipesKeepTheirOwnUnits() = runTest {
        val device = FakeDeviceController(listOf(page))
        val executor = ToolExecutor(device, FakeUserGate())
        val before = executor.observe().screen
        val args = """{"x1":500,"y1":750,"x2":500,"y2":250}"""
        val recorder = RouteRecorder()
        recorder.step(call("open_app", """{"package":"maps"}"""), null, "OK")
        recorder.step(call("swipe", args), before, "OK")
        val actions = recorder.route()!!.actions
        executor.replayRoute(actions, before)
        val old = kotlinx.serialization.json.Json.parseToJsonElement("""[{"tool":"swipe","args":$args}]""")
        executor.replayRoute(old as kotlinx.serialization.json.JsonArray, before)
        assertEquals(listOf("swipe(720,2340,720,780,300)", "swipe(500,750,500,250,300)"),
            device.calls.filter { it.startsWith("swipe(") })
    }

    @Test fun explicitTextOnlyReadDoesNotInheritAnEarlierImageHash() = runTest {
        val device = FakeDeviceController(listOf(page))
        val executor = ToolExecutor(device, FakeUserGate())
        val seen = executor.observe().screen
        val text = executor.execute(call("get_screen", """{"screenshot":false}"""), seen)
        assertNull(text.screenshot)
        assertNull(text.screen!!.visualHash)
        assertNotNull(seen!!.visualHash)
    }

    @Test fun rotatingWhileTheModelThinksInvalidatesCoordinates() = runTest {
        val device = FakeDeviceController(listOf(page, page.copy(displayWidth = 3120, displayHeight = 1440)))
        val executor = ToolExecutor(device, FakeUserGate())
        val result = executor.execute(call("tap", """{"x":250,"y":750}"""), executor.observe().screen)
        assertTrue(result.output.startsWith("STOPPED"))
        assertFalse(device.calls.any { it.startsWith("tap(") })
    }

    @Test fun focusedEditorIsKeptWhenTheTreeIsLongAndStillUsesSensitiveFieldChecks() = runTest {
        for (secret in listOf(false, true)) {
            val field = canvas.copy(className = "EditText", editable = true, focused = true, password = secret)
            val form = page.copy(roots = List(301) { canvas } + field)
            val device = FakeDeviceController(listOf(form))
            val executor = ToolExecutor(device, FakeUserGate())
            val result = executor.execute(call("type_text", """{"text":"hello"}"""), executor.observe().screen)
            assertEquals(!secret, result.output.startsWith("OK"))
            assertEquals(if (secret) emptyList() else listOf(field), device.setTextNodes)
        }
    }
}
