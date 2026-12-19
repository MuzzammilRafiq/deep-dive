package com.phoneuse.agent

import com.phoneuse.live.LiveToolCall
import com.phoneuse.live.executeDirect
import com.phoneuse.live.toExecutorCall
import com.phoneuse.model.InputItem
import com.phoneuse.risk.RiskCategory
import com.phoneuse.screen.Bounds
import com.phoneuse.screen.PictureTiles
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
import com.phoneuse.service.IdleWaiter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SpeedOptimizationTest {
    private fun node(text: String, y: Int = 100) = UiNode(
        windowId = 1, path = listOf(0), className = "android.widget.Button", text = text,
        contentDescription = null, hint = null, viewId = null,
        bounds = Bounds(10, y, 200, y + 60), clickable = true,
    )

    private fun snap(pkg: String = "com.app", vararg texts: String) =
        ScreenSnapshot(pkg, 1080, 2400, texts.mapIndexed { i, t -> node(t, 100 + i * 100) })

    @Test fun concurrentCaptureStartsBeforeSnapshotAndReceivesMarks() = runTest {
        val inner = FakeDeviceController(listOf(snap("com.app", "Play")))
        val events = mutableListOf<String>()
        var cancelled = false
        val device = object : DeviceController by inner {
            override suspend fun snapshot(): ScreenSnapshot {
                events += "snapshot"
                return inner.snapshot()
            }

            override fun beginCapture(): DeviceController.PendingCapture {
                events += "beginCapture"
                return object : DeviceController.PendingCapture {
                    override suspend fun finish(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage {
                        events += "finish:${marks?.size}"
                        return ScreenImage(byteArrayOf(7, 8), 99L)
                    }

                    override fun cancel() {
                        cancelled = true
                        events += "cancel"
                    }
                }
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true)
        val observed = executor.observe()
        assertFalse(cancelled)
        assertArrayEquals(byteArrayOf(7, 8), observed.screenshot)
        assertEquals(listOf("beginCapture", "snapshot", "finish:1"), events)
    }

    @Test fun pendingCaptureIsCancelledForKnownProtectedApp() = runTest {
        val inner = FakeDeviceController(listOf(snap("com.bank", "Transfer")))
        inner.screenshotResult = null
        var cancels = 0
        val device = object : DeviceController by inner {
            override fun beginCapture(): DeviceController.PendingCapture = object : DeviceController.PendingCapture {
                override suspend fun finish(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? = null
                override fun cancel() {
                    cancels++
                }
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true)
        // First observe fails twice (protected retry) and marks com.bank as protected.
        val first = executor.observe()
        assertTrue(first.screen!!.captureBlocked)
        cancels = 0
        // Second observe immediately cancels the concurrent capture before calling finish.
        val second = executor.observe()
        assertTrue(second.screen!!.captureBlocked)
        assertEquals(1, cancels)
    }

    @Test fun visualOnlyCaptureAvoidsJpegEncodingOnPreActionAndLivePointChecks() = runTest {
        val inner = FakeDeviceController(listOf(snap("com.app", "Go"), snap("com.app", "Go", "Extra")))
        val tiles = PictureTiles(IntArray(PictureTiles.SIDE * PictureTiles.SIDE))
        var visualChecks = 0
        var fullEncodes = 0
        var revision = 0L
        val device = object : DeviceController by inner, VisualOnlyCapture {
            override fun screenRevision(): Long = revision

            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage {
                fullEncodes++
                return ScreenImage(byteArrayOf(1), 42L, tiles)
            }

            override suspend fun screenVisual(width: Int, height: Int): ScreenImage {
                visualChecks++
                return ScreenImage(ByteArray(0), 42L, tiles)
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        assertEquals(1, fullEncodes)
        assertEquals(0, visualChecks)

        // Screen revision advances while the model thinks; Live Direct point tap checks pixels via screenVisual.
        revision++
        val call = InputItem.FunctionCall("c1", "tap", """{"x":100,"y":55}""")
        val res = executeDirect(executor, call, seen)
        assertTrue(res.output, res.output.startsWith("OK"))
        assertTrue("expected lightweight visual check without JPEG", visualChecks >= 1)
        // Only the initial observe + post-tap screen should encode a full JPEG.
        assertEquals(2, fullEncodes)
    }

    @Test fun fastTreeFingerprintAndNormalizePreserveExactSemantics() {
        val dirty = snap("com.app", "  Hello   \"World\"\t\n  12:34  ", "CleanLabel")
        val compressed = TreeCompressor.compress(dirty)
        assertTrue(compressed.text, compressed.text.contains("\"Hello 'World' 12:34\""))
        assertTrue(compressed.text, compressed.text.contains("\"CleanLabel\""))
        val expectedHash = (compressed.packageName + "\n" + compressed.text.replace(Regex("[0-9]"), "")).hashCode()
        assertEquals(expectedHash, ScreenJournal.treeFingerprint(compressed))
    }

    @Test fun volatileRevisionTickDuringCaptureKeepsValidMarkedScreenshot() = runTest {
        val frame1 = snap("com.yt", "Play", "00:12")
        val frame2 = snap("com.yt", "Play", "00:13")
        var snapCount = 0
        val inner = FakeDeviceController(listOf(frame1))
        inner.snapshotHook = { if (snapCount++ == 0) frame1 else frame2 }
        var revision = 0L
        var captures = 0
        val device = object : DeviceController by inner {
            override fun screenRevision(): Long = revision
            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? {
                captures++
                revision++ // Video timer ticks during capture without changing any control bounds.
                return inner.screenImage(marks, width, height)
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true)
        val observed = executor.observe()
        assertFalse(observed.screen!!.captureBlocked)
        assertEquals("should keep initial valid capture instead of resyncing", 1, captures)
        assertTrue(
            "should not waitForIdle after keeping valid capture",
            "waitForIdle()" !in inner.calls.dropWhile { it != "screenshot()" },
        )
    }

    @Test fun preActionVisualCheckIsSkippedWhenVerifiedScreenFingerprintMatches() = runTest {
        val frame1 = snap("com.yt", "Play", "00:12")
        val frame2 = snap("com.yt", "Play", "00:13")
        val afterTap = snap("com.yt", "Pause", "00:14")
        var tapped = false
        var reads = 0
        val inner = FakeDeviceController(listOf(frame1))
        inner.snapshotHook = {
            when {
                tapped -> afterTap
                reads++ == 0 -> frame1
                else -> frame2
            }
        }
        val tiles = PictureTiles(IntArray(PictureTiles.SIDE * PictureTiles.SIDE))
        var revision = 0L
        var visualChecks = 0
        var fullEncodes = 0
        val device = object : DeviceController by inner, VisualOnlyCapture {
            override fun screenRevision(): Long = revision
            override suspend fun click(node: UiNode, long: Boolean): Boolean {
                tapped = true
                return inner.click(node, long)
            }
            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage {
                fullEncodes++
                return ScreenImage(byteArrayOf(1), 42L, tiles)
            }
            override suspend fun screenVisual(width: Int, height: Int): ScreenImage {
                visualChecks++
                return ScreenImage(ByteArray(0), 42L, tiles)
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        assertEquals(1, fullEncodes)
        revision++ // Video ticks before tap(index=1).
        val res = executor.execute(InputItem.FunctionCall("c1", "tap", """{"index":1}"""), seen)
        assertTrue(res.output, res.output.startsWith("OK"))
        assertEquals("same verified screen should skip redundant pre-tap capture", 0, visualChecks)
        assertEquals("only observe + post-tap capture should encode", 2, fullEncodes)
    }

    @Test fun newPageInsideSameAppWindowStillRequiresPreActionCaptureCheck() = runTest {
        val home = snap("com.bank", "Accounts")
        val pin = snap("com.bank", "Enter PIN")
        var switched = false
        val inner = FakeDeviceController(listOf(home))
        inner.snapshotHook = { if (switched) pin else home }
        val tiles = PictureTiles(IntArray(PictureTiles.SIDE * PictureTiles.SIDE))
        var revision = 0L
        var visualChecks = 0
        val device = object : DeviceController by inner, VisualOnlyCapture {
            override fun screenRevision(): Long = revision
            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage =
                ScreenImage(byteArrayOf(1), 42L, tiles)
            override suspend fun screenVisual(width: Int, height: Int): ScreenImage? {
                visualChecks++
                return null // Simulate secure PIN screen rejecting capture.
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        switched = true
        revision++
        val res = executor.execute(InputItem.FunctionCall("c1", "tap", """{"index":1}"""), seen)
        assertTrue("secure replacement view must be re-checked via capture", visualChecks >= 1)
        assertTrue("tapping on a protected replacement view must be withheld", res.screen!!.captureBlocked)
    }

    @Test fun liveDirectTapAndTypeCompletesInOneTurnAndWaitsForFocusedField() = runTest {
        val searchBtn = UiNode(
            windowId = 1, path = listOf(0), className = "android.widget.ImageView", text = null,
            contentDescription = "Search", hint = null, viewId = "search_btn",
            bounds = Bounds(900, 100, 1020, 200), clickable = true,
        )
        val searchBox = UiNode(
            windowId = 1, path = listOf(1), className = "android.widget.EditText", text = null,
            contentDescription = null, hint = "Search YouTube", viewId = "search_edit_text",
            bounds = Bounds(80, 100, 960, 200), clickable = true, editable = true, focused = true,
        )
        val homeSnap = ScreenSnapshot("com.yt", 1080, 2400, listOf(searchBtn))
        val animatingSnap = ScreenSnapshot("com.yt", 1080, 2400, listOf(searchBox.copy(focused = false)))
        val focusedSnap = ScreenSnapshot("com.yt", 1080, 2400, listOf(searchBox))
        val resultsSnap = snap("com.yt", "Minecraft Official Trailer")

        var stage = 0
        var postTapReads = 0
        val device = FakeDeviceController(listOf(homeSnap)).apply { clickWorks = true }
        device.snapshotHook = {
            when (stage) {
                0 -> homeSnap
                1 -> if (postTapReads++ == 0) animatingSnap else focusedSnap
                else -> resultsSnap
            }
        }
        val wrapped = object : DeviceController by device {
            override suspend fun click(node: UiNode, long: Boolean): Boolean {
                stage = 1
                return device.click(node, long)
            }
            override suspend fun imeEnter(node: UiNode): Boolean {
                stage = 2
                return device.imeEnter(node)
            }
        }
        val executor = ToolExecutor(wrapped, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        val mapped = toExecutorCall(
            LiveToolCall(
                "c1",
                "tap_and_type",
                buildJsonObject {
                    put("index", 1)
                    put("text", "Minecraft")
                    put("submit", true)
                },
            ),
        )!!
        val res = executeDirect(executor, mapped, seen)
        assertTrue(res.output, res.output.contains("1. tap: OK"))
        assertTrue(res.output, res.output.contains("2. type_text: OK"))
        assertTrue(res.output, res.output.contains("Minecraft Official Trailer"))
        assertTrue(device.calls.any { it.startsWith("setText(") && "Minecraft" in it })
        assertTrue(device.calls.any { it.startsWith("imeEnter(") })
    }

    @Test fun liveDirectTapAndTypeRespectsStaleTargets() = runTest {
        val device = FakeDeviceController(listOf(snap("com.yt", "Search")))
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        val mapped = toExecutorCall(
            LiveToolCall(
                "c2",
                "tap_and_type",
                buildJsonObject {
                    put("index", 1)
                    put("text", "Minecraft")
                },
            ),
        )!!
        val stopped = executeDirect(executor, mapped, seen, staleTargets = true)
        assertTrue(stopped.output, stopped.output.startsWith("STOPPED"))
        assertTrue(device.calls.none { it.startsWith("click(") || it.startsWith("tap(") || it.startsWith("setText(") })
    }

    @Test fun treeCompressorDeduplicatesRedundantChildLabelsWithoutCollapsingScrollables() {
        val dupChild = UiNode(
            windowId = 1, path = listOf(0, 0), className = "android.widget.TextView", text = "Minecraft",
            contentDescription = null, hint = null, viewId = null, bounds = Bounds(10, 100, 200, 160),
        )
        val diffChild = UiNode(
            windowId = 1, path = listOf(1, 0), className = "android.widget.TextView", text = "10:24",
            contentDescription = null, hint = null, viewId = null, bounds = Bounds(10, 200, 200, 260),
        )
        val scrollChild = UiNode(
            windowId = 1, path = listOf(2, 0), className = "android.widget.TextView", text = "Home",
            contentDescription = null, hint = null, viewId = null, bounds = Bounds(10, 300, 200, 360),
        )
        val tabButton = UiNode(
            windowId = 1, path = listOf(0), className = "android.widget.Button", text = null,
            contentDescription = "Minecraft", hint = null, viewId = null, bounds = Bounds(10, 100, 200, 160),
            clickable = true, children = listOf(dupChild),
        )
        val videoButton = UiNode(
            windowId = 1, path = listOf(1), className = "android.widget.Button", text = null,
            contentDescription = "Play", hint = null, viewId = null, bounds = Bounds(10, 200, 200, 260),
            clickable = true, children = listOf(diffChild),
        )
        val scroller = UiNode(
            windowId = 1, path = listOf(2), className = "android.widget.ScrollView", text = null,
            contentDescription = "Home", hint = null, viewId = null, bounds = Bounds(0, 280, 1080, 1000),
            scrollable = true, children = listOf(scrollChild),
        )
        val compressed = TreeCompressor.compress(ScreenSnapshot("com.yt", 1080, 2400, listOf(tabButton, videoButton, scroller)))
        assertEquals(listOf("Minecraft", "Play", "10:24", "Home", "Home"), compressed.labels.values.toList())
    }

    @Test fun eventDrivenScreenWatchWakesImmediatelyOnRevisionChange() = runTest {
        val waiter = IdleWaiter { currentTime }
        val baseRev = waiter.revision
        assertFalse("quiet screen should time out cleanly", waiter.awaitRevisionChange(baseRev, 100L))
        assertEquals(100L, currentTime)

        launch {
            delay(25L)
            waiter.onEvent("com.app", IdleWaiter.TYPE_WINDOW_CONTENT_CHANGED, 1, "TextView")
        }
        val start = currentTime
        assertTrue("should wake immediately when revision increments", waiter.awaitRevisionChange(baseRev, 500L))
        assertEquals("should wake at exact event time without waiting full timeout", 25L, currentTime - start)
    }

    @Test fun tapAndTypeRefusesToSubmitIntoPreFocusedComposerWhenTapIsIgnored() = runTest {
        val searchBtn = UiNode(
            windowId = 1, path = listOf(0), className = "android.widget.ImageView", text = null,
            contentDescription = "Search", hint = null, viewId = "search_btn",
            bounds = Bounds(900, 100, 1020, 200), clickable = true,
        )
        val composer = UiNode(
            windowId = 1, path = listOf(1), className = "android.widget.EditText", text = null,
            contentDescription = null, hint = "Message", viewId = "msg_composer",
            bounds = Bounds(40, 2100, 900, 2240), clickable = true, editable = true, focused = true,
        )
        val chatSnap = ScreenSnapshot("com.chat", 1080, 2400, listOf(searchBtn, composer))
        val device = FakeDeviceController(listOf(chatSnap)).apply { clickWorks = true }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        val mapped = toExecutorCall(
            LiveToolCall(
                "c3",
                "tap_and_type",
                buildJsonObject {
                    put("index", 1)
                    put("text", "Bob")
                    put("submit", true)
                },
            ),
        )!!
        val res = executeDirect(executor, mapped, seen)
        assertTrue(res.output, res.output.contains("tapped element did not open a new editable field"))
        assertTrue("must never type into unchanged pre-focused composer", device.calls.none { it.startsWith("setText(") })
        assertTrue("must never submit into unchanged pre-focused composer", device.calls.none { it.startsWith("imeEnter(") })
    }

    @Test fun tapAndTypeRefusesToTypeWhenTapSwitchesToDifferentApp() = runTest {
        val searchBtn = UiNode(
            windowId = 1, path = listOf(0), className = "android.widget.Button", text = "Search",
            contentDescription = null, hint = null, viewId = "search_btn",
            bounds = Bounds(100, 100, 300, 200), clickable = true,
        )
        val otherEditor = UiNode(
            windowId = 2, path = listOf(0), className = "android.widget.EditText", text = null,
            contentDescription = null, hint = "Notes", viewId = "other_editor",
            bounds = Bounds(40, 200, 900, 340), clickable = true, editable = true, focused = true,
        )
        val app1 = ScreenSnapshot("com.app1", 1080, 2400, listOf(searchBtn))
        val app2 = ScreenSnapshot("com.app2", 1080, 2400, listOf(otherEditor))
        var clicked = false
        val device = FakeDeviceController(listOf(app1)).apply { clickWorks = true }
        device.snapshotHook = { if (clicked) app2 else app1 }
        val wrapped = object : DeviceController by device {
            override suspend fun click(node: UiNode, long: Boolean): Boolean {
                clicked = true
                return device.click(node, long)
            }
        }
        val executor = ToolExecutor(wrapped, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        val mapped = toExecutorCall(
            LiveToolCall(
                "c4",
                "tap_and_type",
                buildJsonObject {
                    put("index", 1)
                    put("text", "Secret")
                    put("submit", true)
                },
            ),
        )!!
        val res = executeDirect(executor, mapped, seen)
        assertTrue(res.output, res.output.contains("STOPPED"))
        assertTrue("must never type into a different app after tap", device.calls.none { it.startsWith("setText(") })
    }

    @Test fun tapAndTypeMalformedArgsNeverBypassStaleTargetsOrRunTapBeforeValidation() = runTest {
        val device = FakeDeviceController(listOf(snap("com.yt", "Search"))).apply { clickWorks = true }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!

        // Malformed coordinate alongside index must not bypass staleTargets.
        val badCoord = toExecutorCall(
            LiveToolCall(
                "c5",
                "tap_and_type",
                buildJsonObject {
                    put("index", 1)
                    put("x", "bad")
                    put("text", "test")
                },
            ),
        )!!
        val stopped = executeDirect(executor, badCoord, seen, staleTargets = true)
        assertTrue(stopped.output, stopped.output.startsWith("STOPPED"))
        assertTrue(device.calls.none { it.startsWith("click(") || it.startsWith("tap(") })

        // Missing text must reject upfront before running the tap step.
        val missingText = toExecutorCall(
            LiveToolCall(
                "c6",
                "tap_and_type",
                buildJsonObject { put("index", 1) },
            ),
        )!!
        val err = executeDirect(executor, missingText, seen)
        assertTrue(err.output, err.output.startsWith("ERROR"))
        assertTrue("tap must not run when type_text args are invalid", device.calls.none { it.startsWith("click(") || it.startsWith("tap(") })
    }

    @Test fun tapAndTypeDetectsVoiceInterruptionDuringFocusPoll() = runTest {
        val searchBtn = UiNode(
            windowId = 1, path = listOf(0), className = "android.widget.Button", text = "Search",
            contentDescription = null, hint = null, viewId = "search_btn",
            bounds = Bounds(100, 100, 300, 200), clickable = true,
        )
        val focusedBox = UiNode(
            windowId = 1, path = listOf(1), className = "android.widget.EditText", text = null,
            contentDescription = null, hint = "Search", viewId = "search_edit",
            bounds = Bounds(40, 200, 900, 340), clickable = true, editable = true, focused = true,
        )
        val beforeSnap = ScreenSnapshot("com.yt", 1080, 2400, listOf(searchBtn))
        val afterSnap = ScreenSnapshot("com.yt", 1080, 2400, listOf(focusedBox))
        var clicked = false
        var postReads = 0
        var interruptions = 0
        val device = FakeDeviceController(listOf(beforeSnap)).apply { clickWorks = true }
        device.snapshotHook = {
            if (!clicked) beforeSnap else if (postReads++ == 0) beforeSnap else afterSnap
        }
        val wrapped = object : DeviceController by device {
            override fun interruptions(): Int = interruptions
            override suspend fun click(node: UiNode, long: Boolean): Boolean {
                clicked = true
                return device.click(node, long)
            }
        }
        val executor = ToolExecutor(wrapped, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        launch {
            delay(40L)
            interruptions++
        }
        val mapped = toExecutorCall(
            LiveToolCall(
                "c7",
                "tap_and_type",
                buildJsonObject {
                    put("index", 1)
                    put("text", "Minecraft")
                },
            ),
        )!!
        val res = executeDirect(executor, mapped, seen)
        assertTrue(res.output, res.output.contains("STOPPED"))
        assertTrue("voice interruption during focus poll must abort setText", device.calls.none { it.startsWith("setText(") })
    }

    @Test fun clickableDialogCardWithNestedOkButtonPreservesDeleteRiskContext() = runTest {
        val warningText = UiNode(
            windowId = 1, path = listOf(0, 0), className = "android.widget.TextView",
            text = "Delete this photo permanently?", contentDescription = null, hint = null, viewId = null,
            bounds = Bounds(40, 800, 1000, 900),
        )
        val okButton = UiNode(
            windowId = 1, path = listOf(0, 1), className = "android.widget.Button",
            text = "OK", contentDescription = null, hint = null, viewId = null,
            bounds = Bounds(600, 1000, 960, 1120), clickable = true,
        )
        val dialogCard = UiNode(
            windowId = 1, path = listOf(0), className = "android.widget.LinearLayout",
            text = null, contentDescription = "Delete this photo permanently?", hint = null, viewId = null,
            bounds = Bounds(20, 750, 1040, 1180), clickable = true,
            children = listOf(warningText, okButton),
        )
        val snap = ScreenSnapshot("com.gallery", 1080, 2400, listOf(dialogCard))
        val compressed = TreeCompressor.compress(snap)
        val okIndex = compressed.labels.entries.single { it.value == "OK" }.key
        assertTrue(
            "warning TextView inside dialog card must remain visible as non-actionable risk context",
            compressed.elements.values.any { !it.isActionable && it.text == "Delete this photo permanently?" },
        )

        val device = FakeDeviceController(listOf(snap))
        val gate = FakeUserGate().apply { confirmResult = false }
        val executor = ToolExecutor(device, gate, confirmSend = true)
        val seen = executor.observe().screen!!
        val res = executor.execute(InputItem.FunctionCall("c8", "tap", """{"index":$okIndex}"""), seen)
        assertEquals(listOf(RiskCategory.DELETE), gate.confirms.map { it.first })
        assertTrue(res.output, res.output.startsWith("CANCELLED"))
    }

    @Test fun tapAndTypeRevalidatesFocusedEditorAfterRequireVisibleResync() = runTest {
        val searchBtn = UiNode(
            windowId = 1, path = listOf(0), className = "android.widget.ImageView", text = null,
            contentDescription = "Search", hint = null, viewId = "search_btn",
            bounds = Bounds(900, 100, 1020, 200), clickable = true,
        )
        val oldComposer = UiNode(
            windowId = 1, path = listOf(1), className = "android.widget.EditText", text = null,
            contentDescription = null, hint = "Message", viewId = "msg_composer",
            bounds = Bounds(40, 2100, 900, 2240), clickable = true, editable = true, focused = true,
        )
        val searchEditor = UiNode(
            windowId = 1, path = listOf(2), className = "android.widget.EditText", text = null,
            contentDescription = null, hint = "Search", viewId = "search_edit",
            bounds = Bounds(40, 100, 900, 200), clickable = true, editable = true, focused = true,
        )
        val chatSnap = ScreenSnapshot("com.chat", 1080, 2400, listOf(searchBtn, oldComposer))
        val transientSearch = ScreenSnapshot("com.chat", 1080, 2400, listOf(searchEditor))
        var stage = 0
        var revision = 0L
        val inner = FakeDeviceController(listOf(chatSnap)).apply { clickWorks = true }
        inner.snapshotHook = {
            when (stage) {
                0 -> chatSnap
                1 -> transientSearch
                else -> chatSnap // Reverted back to oldComposer during requireVisible resync!
            }
        }
        val wrapped = object : DeviceController by inner {
            override fun screenRevision(): Long = revision
            override suspend fun click(node: UiNode, long: Boolean): Boolean {
                stage = 1
                revision++
                return inner.click(node, long)
            }
            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? {
                val img = inner.screenImage(marks, width, height)
                if (stage == 1) {
                    stage = 2
                    revision++ // Trigger resync during requireVisible() back to oldComposer.
                }
                return img
            }
        }
        val executor = ToolExecutor(wrapped, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        val mapped = toExecutorCall(
            LiveToolCall(
                "c9",
                "tap_and_type",
                buildJsonObject {
                    put("index", 1)
                    put("text", "Bob")
                    put("submit", true)
                },
            ),
        )!!
        val res = executeDirect(executor, mapped, seen)
        assertTrue(res.output, res.output.contains("tapped element did not open a new editable field"))
        assertTrue("must never type after requireVisible resynced back to old composer", inner.calls.none { it.startsWith("setText(") })
    }

    @Test fun malformedIndexedScrollStillRespectsStaleTargets() = runTest {
        val device = FakeDeviceController(listOf(snap("com.yt", "Feed")))
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        val badScroll = InputItem.FunctionCall("c10", "scroll", """{"index":1,"direction":"down","x":"bad"}""")
        val res = executeDirect(executor, badScroll, seen, staleTargets = true)
        assertTrue(res.output, res.output.startsWith("STOPPED"))
        assertTrue(device.calls.none { it.startsWith("scroll(") })
    }

    @Test fun wholeScreenScrollProbeDoesNotResyncLoopDuringActiveFling() = runTest {
        val frames = listOf(
            snap("com.yt", "Alpha", "Bravo"),
            snap("com.yt", "Charlie", "Delta"),
            snap("com.yt", "Echo", "Foxtrot"),
            snap("com.yt", "Golf", "Hotel"),
        )
        assertTrue(
            "test fixture must change non-numeric treeFingerprint across fling frames",
            ScreenJournal.treeFingerprint(TreeCompressor.compress(frames[0])) !=
                ScreenJournal.treeFingerprint(TreeCompressor.compress(frames[1])),
        )
        var step = 0
        var revision = 0L
        var probes = 0
        val inner = FakeDeviceController(listOf(frames[0]))
        inner.snapshotHook = { frames[(step++).coerceAtMost(frames.lastIndex)] }
        val device = object : DeviceController by inner {
            override fun screenRevision(): Long = revision
            override suspend fun canCaptureScreen(): Boolean {
                probes++
                revision++ // Simulate RecyclerView fling ticking revision during the capture probe.
                return true
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        inner.calls.clear()
        val res = executeDirect(executor, InputItem.FunctionCall("c11", "scroll", """{"direction":"down"}"""), seen)
        assertTrue(res.output, res.screenPending)
        assertEquals("scroll probe during fling should not trigger a second probe", 1, probes)
        assertTrue("scroll probe should not waitForIdle resync", "waitForIdle()" !in inner.calls)
        assertEquals(1, inner.calls.count { it == "scroll(screen,down)" })
    }

    @Test fun sharedNavBarProtectedPageStillRequiresCaptureCheck() = runTest {
        val homePage = snap("com.bank", "Home", "Cards", "Transfer", "Profile", "Balance", "Recent")
        // Retains 4/6 shared bottom-nav buttons (66.7% overlap) on a protected sub-page with no password field.
        val protectedSubPage = snap("com.bank", "Home", "Cards", "Transfer", "Profile", "Secret Code", "Reveal")
        var currentSnap = homePage
        var revision = 0L
        var visualChecks = 0
        val tiles = PictureTiles(IntArray(PictureTiles.SIDE * PictureTiles.SIDE))
        val inner = FakeDeviceController(listOf(homePage)).apply { clickWorks = true }
        inner.snapshotHook = { currentSnap }
        val device = object : DeviceController by inner, VisualOnlyCapture {
            override fun screenRevision(): Long = revision
            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage =
                ScreenImage(byteArrayOf(1), 42L, tiles)
            override suspend fun screenVisual(width: Int, height: Int): ScreenImage? {
                visualChecks++
                return if (currentSnap === protectedSubPage) null else ScreenImage(ByteArray(0), 42L, tiles)
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!

        currentSnap = protectedSubPage
        revision++
        val blocked = executor.execute(InputItem.FunctionCall("c12", "tap", """{"index":1}"""), seen)
        assertTrue("protected sub-page sharing nav bar must still trigger capture check", visualChecks >= 1)
        assertTrue("protected sub-page must be withheld", blocked.screen!!.captureBlocked)
        assertTrue("tap must not execute on protected sub-page", inner.calls.none { it.startsWith("click(") || it.startsWith("tap(") })
    }

    @Test fun textOnlyTapDoesNotUseMovingScrollProbeShortcut() = runTest {
        val pageA = snap("com.bank", "Open", "Cancel")
        val pageB = snap("com.bank", "Confirm PIN", "Cancel")
        var currentSnap = pageA
        var revision = 0L
        var probes = 0
        val inner = FakeDeviceController(listOf(pageA)).apply { clickWorks = true }
        inner.snapshotHook = { currentSnap }
        val device = object : DeviceController by inner {
            override fun screenRevision(): Long = revision
            override suspend fun canCaptureScreen(): Boolean {
                probes++
                if (probes == 2) {
                    // During the pre-tap probe on pageA, app transitions to secure pageB.
                    currentSnap = pageB
                    revision++
                    return true
                }
                return currentSnap === pageA
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = false)
        val seen = executor.observe().screen!!
        revision++
        val res = executor.execute(InputItem.FunctionCall("c13", "tap", """{"index":1}"""), seen)
        assertTrue("text-only tap must re-probe when page changes during probe", probes >= 3)
        assertTrue("transition to protected page during probe must block tap", res.screen!!.captureBlocked)
        assertTrue(inner.calls.none { it.startsWith("click(") || it.startsWith("tap(") })
    }
}
