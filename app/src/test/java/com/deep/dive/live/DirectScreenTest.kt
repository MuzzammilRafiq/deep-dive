package com.deep.dive.live

import com.deep.dive.agent.DeviceController
import com.deep.dive.agent.FakeDeviceController
import com.deep.dive.agent.FakeUserGate
import com.deep.dive.agent.ScreenEventWaiter
import com.deep.dive.agent.ScreenImage
import com.deep.dive.agent.ScreenMark
import com.deep.dive.agent.ToolExecutor
import com.deep.dive.model.InputItem
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.PictureTiles
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class DirectScreenTest {
    private val tap = LiveToolCall("t", "tap", buildJsonObject { put("x", 500); put("y", 500) })

    @Test fun changedCanvasStopsAnOldCommandAndReturnsTheNewImage() = runTest {
        val device = FakeDeviceController(listOf(ScreenSnapshot("map", 1440, 3120, emptyList())))
        val executor = ToolExecutor(device, FakeUserGate())
        val before = executor.observe().screen
        device.screenshotResult = byteArrayOf(9)
        val command = toExecutorCall(tap)!!
        val updated = executeDirect(executor, command, before)
        assertTrue(updated.output, updated.output.startsWith("STOPPED"))
        assertArrayEquals(byteArrayOf(9), updated.screenshot)
        assertFalse(device.calls.any { it.startsWith("tap(") })
        executeDirect(executor, command, updated.screen)
        assertEquals(1, device.calls.count { it == "tap(720,1560)" })
    }

    @Test fun boundedWatchCanSeeLateContentWithoutRepeatingIdenticalFrames() = runTest {
        val device = FakeDeviceController(listOf(ScreenSnapshot("map", 1080, 2400, emptyList())))
        val executor = ToolExecutor(device, FakeUserGate())
        var last = executor.observe().screen!!
        var sent = 0
        var attempts = 0
        watchDirectScreen {
            if (++attempts == 2) device.screenshotResult = byteArrayOf(55)
            val next = executor.observe().screen!!
            if (lateChange(last, next) != LateChange.NONE) sent++
            last = next
        }
        assertEquals(3, attempts)
        assertEquals(1, sent)
    }

    @Test fun imageBypassesMicrophoneBackpressureAndChecksSocketRejection() {
        val client = GeminiLiveClient(OkHttpClient())
        var accepted = true
        var sent = ""
        val socket = Proxy.newProxyInstance(WebSocket::class.java.classLoader, arrayOf(WebSocket::class.java)) { _, m, args ->
            when (m.name) {
                "queueSize" -> 700_000L
                "send" -> { sent = args[0] as String; accepted }
                else -> error(m.name)
            }
        } as WebSocket
        assertTrue(client.enqueueImage(socket, byteArrayOf(42)))
        assertTrue(sent.contains("image/jpeg"))
        accepted = false
        assertFalse(client.enqueueImage(socket, byteArrayOf(42)))
    }

    @Test fun toolResponseFollowsImageAndNeverIncludesATreeIfTheSocketRefusedItsImage() {
        val sent = mutableListOf<String>()
        var accepted = true
        val transport = object : LiveTransport {
            override val events = emptyFlow<LiveServerEvent>()
            override val isOpen = true
            override suspend fun connect(apiKey: String, config: LiveSetupConfig) = Unit
            override fun sendAudioPcm16(pcm16kMono: ByteArray) = Unit
            override fun sendImageJpeg(jpeg: ByteArray): Boolean { sent.add("image"); return accepted }
            override fun sendAudioStreamEnd() = Unit
            override fun sendClientText(text: String, turnComplete: Boolean) = true
            override fun sendToolResponse(response: LiveToolResponse) = sent.add(response.response.keys.single())
            override fun close() = Unit
        }
        val outcome = DirectToolOutcome(buildJsonObject { put("screen", "current") }, byteArrayOf(1))
        assertTrue(transport.sendDirectResult(tap, outcome))
        accepted = false
        assertFalse(transport.sendDirectResult(tap, outcome))
        assertEquals(listOf("image", "screen", "image", "error"), sent)
    }

    // ---- screens that never rest (an ad, a video, a game) ------------------------------------------------------

    private fun node(label: String, top: Int, path: Int = top, window: Int = 1, type: String = "Button") = UiNode(
        windowId = window, path = listOf(path), className = type, text = label, contentDescription = null, hint = null,
        viewId = null, bounds = Bounds(0, top, 1080, top + 100), clickable = true,
    )

    private fun video(caption: String, second: Int) = ScreenSnapshot(
        "youtube", 1080, 2340,
        listOf(node("1 minute $second seconds of 35 minutes", 700), node(caption, 500), node("Search", 100)),
    )

    private fun step(tool: String, args: String) = InputItem.FunctionCall("id", tool, args)

    /** Each read finds the video a second on, and each screenshot another picture. */
    private fun playing(): FakeDeviceController {
        var second = 0
        val device = FakeDeviceController(listOf(video("", 0)))
        device.snapshotHook = {
            second++
            device.screenshotResult = byteArrayOf(second.toByte())
            video("caption number ${"x".repeat(second)}", second)
        }
        return device
    }

    @Test fun liveActionsUseQuickSettleAndStillReturnCheckedScreens() = runTest {
        val field = node("Search", 100, type = "EditText").copy(editable = true, focused = true)
        val form = video("feed", 1).copy(roots = listOf(field))
        for (call in listOf(
            step("tap", """{"index":1}"""),
            step("long_press", """{"index":1}"""),
            step("type_text", """{"index":1,"text":"cats","submit":true}"""),
            step("swipe", """{"x1":500,"y1":700,"x2":500,"y2":300}"""),
            step("scroll", """{"index":1,"direction":"down"}"""),
            step("press_key", """{"key":"back"}"""),
            step("press_key", """{"key":"home"}"""),
            step("open_app", """{"package":"youtube"}"""),
        )) {
            val device = FakeDeviceController(listOf(form)).apply { quickWindowMs = 3000 }
            val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
            val seen = executor.observe().screen!!
            device.calls.clear()
            val result = executeDirect(executor, call, seen)
            val trace = "${call.name}: ${device.calls} ${result.output}"
            assertEquals(trace, 1, device.calls.count { it == "settleQuick()" })
            assertTrue(trace, device.calls.lastIndexOf("waitForIdle()") < device.calls.indexOf("settleQuick()"))
            assertNotNull(trace, result.screen)
            assertNotNull(trace, result.screenshot)
            assertFalse(trace, result.screenPending)
            assertNull(trace, executor.takeWatch())
        }
    }

    @Test fun delayedLiveClickGetsAFullRecheckBeforeAnyFallbackTouch() = runTest {
        val old = video("feed", 1)
        val device = FakeDeviceController(listOf(old, old, old, video("new page", 2))).apply {
            clickWorks = true
            quickWindowMs = 3000
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        device.calls.clear()
        val result = executeDirect(executor, step("tap", """{"index":3}"""), seen)
        assertTrue(result.output, "new page" in result.output)
        assertEquals(1, device.calls.count { it.startsWith("click(") })
        assertTrue(device.calls.none { it.startsWith("tap(") })
        assertTrue(device.calls.indexOf("settleQuick()") in 0 until device.calls.indexOf("waitForIdle()"))
    }

    @Test fun slowLiveLaunchWaitsForTheRequestedAppWithoutLaunchingTwice() = runTest {
        val old = video("feed", 1)
        val device = FakeDeviceController(listOf(old, old, old.copy(packageName = "new.app")))
        device.quickWindowMs = 3000
        val executor = ToolExecutor(device, FakeUserGate(), speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        device.calls.clear()
        val result = executeDirect(executor, step("open_app", """{"package":"new.app"}"""), seen)
        assertEquals("new.app", result.screen?.packageName)
        assertEquals(1, device.calls.count { it.startsWith("launchApp(") })
        assertTrue(device.calls.indexOf("settleQuick()") in 0 until device.calls.indexOf("waitForIdle()"))
    }

    @Test fun repeatedLiveScrollFinishesAtGestureAndStillChecksTheForegroundApp() = runTest {
        val device = FakeDeviceController(listOf(video("feed", 1)))
        val executor = ToolExecutor(device, FakeUserGate(), speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        val scroll = step("scroll", """{"direction":"down"}""")
        repeat(2) {
            device.calls.clear()
            val result = executeDirect(executor, scroll, seen, staleTargets = it > 0)
            assertTrue(result.output, result.screenPending)
            assertNull(result.screen)
            assertNull(result.screenshot)
            assertEquals("scroll(screen,down)", device.calls.last())
            assertEquals(1, device.calls.count { it.startsWith("scroll(") })
            assertTrue(DirectToolOutcome(directResponse(result.output), screenPending = true).changesScreen)
        }
        device.snapshotHook = { it.copy(packageName = "other") }
        device.calls.clear()
        val stopped = executeDirect(executor, scroll, seen, staleTargets = true)
        assertTrue(stopped.output, stopped.output.startsWith("STOPPED"))
        assertFalse(stopped.screenPending)
        assertTrue(device.calls.none { it.startsWith("scroll(") })
    }

    @Test fun wholeScreenScrollChecksCapturePermissionWithoutEncodingAnImage() = runTest {
        val fake = FakeDeviceController(listOf(video("feed", 1)))
        var allowed = true
        var probes = 0
        val device = object : DeviceController by fake {
            override suspend fun canCaptureScreen(): Boolean {
                probes++
                return allowed
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        val scroll = step("scroll", """{"direction":"down"}""")
        fake.calls.clear()
        fake.snapshotHook = { video("moving", 2) }
        assertTrue(executeDirect(executor, scroll, seen).screenPending)
        assertEquals(1, probes)
        assertFalse("screenshot()" in fake.calls)
        allowed = false
        fake.snapshotHook = { video("protected", 3) }
        val result = executeDirect(executor, scroll, seen, staleTargets = true)
        assertFalse(result.screenPending)
        assertTrue(result.screen?.captureBlocked == true)
        assertEquals(1, fake.calls.count { it.startsWith("scroll(") })
    }

    @Test fun recycledTargetsCannotBeUsedUntilTheNewScreenIsSeen() = runTest {
        val device = FakeDeviceController(listOf(video("feed", 1)))
        val executor = ToolExecutor(device, FakeUserGate(), speculate = false, liveDirect = true)
        val seen = executor.observe().screen!!
        for (call in listOf(
            step("tap", """{"index":3}"""),
            step("tap", """{"x":500,"y":500}"""),
            step("scroll", """{"index":3,"direction":"down"}"""),
        )) {
            val stopped = executeDirect(executor, call, seen, staleTargets = true)
            assertTrue(stopped.output, stopped.output.startsWith("STOPPED"))
            assertNotNull(stopped.screen)
        }
        assertTrue(device.calls.none { it.startsWith("tap(") || it.startsWith("scroll(") })
        val fresh = executeDirect(executor, step("get_screen", "{}"), seen).screen!!
        executeDirect(executor, step("tap", """{"index":3}"""), fresh)
        assertTrue(device.calls.any { it.startsWith("tap(") })
    }

    @Test fun indexedAndOrdinaryScrollStillReturnTheScreen() = runTest {
        for (indexed in listOf(false, true)) {
            val device = FakeDeviceController(listOf(video("feed", 1)))
            val executor = ToolExecutor(device, FakeUserGate(), speculate = false, liveDirect = indexed)
            val seen = executor.observe().screen!!
            val args = if (indexed) """{"index":3,"direction":"down"}""" else """{"direction":"down"}"""
            val result = executeDirect(executor, step("scroll", args), seen)
            assertFalse(result.screenPending)
            assertNotNull(result.screen)
            assertTrue(device.calls.any { it.startsWith("scroll(") })
        }
    }

    @Test fun aPlayingVideoStopsNeitherATapOnAButtonNorAScrollNorBack() = runTest {
        for ((call, done) in listOf(
            step("tap", """{"index":3}""") to "tap(540,150)",
            step("scroll", """{"direction":"down"}""") to "scroll(screen,down)",
            step("press_key", """{"key":"back"}""") to "globalAction(BACK)",
        )) {
            val device = playing()
            val executor = ToolExecutor(device, FakeUserGate())
            val seen = executor.observe().screen
            val result = executeDirect(executor, call, seen)
            assertTrue(result.output, result.output.startsWith("OK"))
            assertEquals(1, device.calls.count { it == done })
        }
    }

    @Test fun aButtonThatIsGoneStopsTheTapAndComesBackWithTheNewScreen() = runTest {
        val device = FakeDeviceController(listOf(video("a", 1), video("a", 1).copy(roots = listOf(node("Retry", 100)))))
        val executor = ToolExecutor(device, FakeUserGate())
        val seen = executor.observe().screen
        val result = executeDirect(executor, step("tap", """{"index":3}"""), seen)
        assertTrue(result.output, result.output.startsWith("STOPPED"))
        assertTrue(result.output, "\"Retry\"" in result.output)
        assertTrue(device.calls.none { it.startsWith("tap(") })
    }

    @Test fun scrollAndBackStopOnceAnotherAppIsInFrontButHomeDoesNot() = runTest {
        for ((call, runs) in listOf(
            step("scroll", """{"direction":"down"}""") to false,
            step("press_key", """{"key":"back"}""") to false,
            step("press_key", """{"key":"home"}""") to true,
        )) {
            val device = FakeDeviceController(listOf(video("a", 1), ScreenSnapshot("bank", 1080, 2340, listOf(node("Pay", 100)))))
            val executor = ToolExecutor(device, FakeUserGate())
            val seen = executor.observe().screen
            val result = executeDirect(executor, call, seen)
            assertEquals(result.output, !runs, result.output.startsWith("STOPPED: another app"))
            assertEquals(runs, device.calls.any { it.startsWith("scroll(") || it.startsWith("globalAction(") })
        }
    }

    @Test fun aNumberChosenBeforeAnUpdateArrivedIsNotUsedOnTheRenumberedList() = runTest {
        val old = TreeCompressor.compress(ScreenSnapshot("app", 1080, 2340, listOf(node("Cancel", 100), node("Delete all", 300))))
        val grown = ScreenSnapshot("app", 1080, 2340, listOf(node("Back", 0), node("Cancel", 100), node("Delete all", 300)))
        val device = FakeDeviceController(listOf(grown))
        val executor = ToolExecutor(device, FakeUserGate())
        val seen = executor.observe().screen
        val refused = executeDirect(executor, step("tap", """{"index":2}"""), seen, earlier = old)
        assertTrue(refused.output, refused.output.startsWith("STOPPED: the list was renumbered"))
        assertTrue(device.calls.none { it.startsWith("tap(") })
        // Only the new list has a third entry, and nothing is in doubt once the update is old.
        assertTrue(executeDirect(executor, step("tap", """{"index":3}"""), seen, earlier = old).output.startsWith("OK"))
        assertTrue(executeDirect(executor, step("tap", """{"index":2}"""), seen).output.startsWith("OK"))
    }

    @Test fun aGameThatNeverHoldsStillStopsOnePointAndThenIsPlayable() = runTest {
        val device = FakeDeviceController(listOf(ScreenSnapshot("game", 1440, 3120, emptyList())))
        var frame = 0
        device.snapshotHook = { tree -> device.screenshotResult = byteArrayOf((++frame).toByte()); tree }
        val executor = ToolExecutor(device, FakeUserGate())
        val spots = MovingSpots()
        var seen = executor.observe().screen
        val command = toExecutorCall(tap)!!
        val outputs = List(4) { executeDirect(executor, command, seen, spots = spots).also { seen = it.screen }.output.substringBefore('\n') }
        assertTrue(outputs[0], outputs[0].startsWith("STOPPED: the picture changed"))
        assertEquals(listOf("OK", "OK", "OK"), outputs.drop(1))
        assertEquals(3, device.calls.count { it == "tap(720,1560)" })
        // Another app starts over.
        assertFalse(spots.restless(seen!!.copy(packageName = "maps")))
    }

    @Test fun onlyThePictureAroundThePointCounts() = runTest {
        val still = IntArray(PictureTiles.SIDE * PictureTiles.SIDE)
        fun withChangeAt(row: Int) = still.copyOf().also { tiles -> for (c in 14..18) tiles[row * PictureTiles.SIDE + c] = 31 shl 10 }
        for ((row, stops) in listOf(2 to false, 16 to true)) {
            val inner = FakeDeviceController(listOf(ScreenSnapshot("map", 1440, 3120, emptyList())))
            var shots = 0
            val device = object : DeviceController by inner {
                override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage {
                    val tiles = if (shots++ == 0) still else withChangeAt(row)
                    return ScreenImage(byteArrayOf(shots.toByte()), shots.toLong(), PictureTiles(tiles))
                }
            }
            val executor = ToolExecutor(device, FakeUserGate())
            val seen = executor.observe().screen
            val result = executeDirect(executor, toExecutorCall(tap)!!, seen)
            assertEquals(result.output, stops, result.output.startsWith("STOPPED"))
            assertEquals(!stops, inner.calls.any { it.startsWith("tap(") })
        }
    }

    @Test fun aPointOnAListedButtonNeedsNoPictureButThatSameButton() = runTest {
        suspend fun tapAt(y: Int, now: ScreenSnapshot): Pair<String, FakeDeviceController> {
            val device = FakeDeviceController(listOf(video("a", 1), now))
            // Every picture is another one, as under a playing video: one that is compared stops the tap.
            var frame = 0
            device.snapshotHook = { tree -> device.screenshotResult = byteArrayOf((++frame).toByte()); tree }
            val executor = ToolExecutor(device, FakeUserGate())
            val seen = executor.observe().screen
            return executeDirect(executor, step("tap", """{"x":500,"y":$y}"""), seen).output to device
        }
        val (done, device) = tapAt(64, video("a", 1))
        assertTrue(done, done.startsWith("OK"))
        assertEquals(1, device.calls.count { it.startsWith("tap(") })
        val (off, _) = tapAt(900, video("a", 1))
        assertTrue("nothing listed there: $off", off.startsWith("STOPPED: the picture changed"))
        val (gone, other) = tapAt(64, video("a", 1).copy(roots = listOf(node("Delete", 100))))
        assertFalse(gone, gone.startsWith("OK"))
        assertTrue(other.calls.none { it.startsWith("tap(") })
    }

    @Test fun tightTokenBudgetTrimsDirectScreenResponse() {
        val longList = (1..200).joinToString("\n") { "[$it] Button number $it with extra text padding here" }
        val full = directResponse("OK\n\n# Screen\n$longList")["screen"].toString()
        val tight = directResponse("OK\n\n# Screen\n$longList", TIGHT_TREE_CHARS)["screen"].toString()
        assertTrue("tight ($tight) should be shorter than full ($full)", tight.length < full.length)
        assertTrue(tight.length <= TIGHT_TREE_CHARS + 120)
        assertTrue("cut here" in tight)
    }

    @Test fun badArgumentsAreNamedAsSuch() = runTest {
        val executor = ToolExecutor(FakeDeviceController(listOf(video("a", 1))), FakeUserGate())
        val seen = executor.observe().screen
        val result = executeDirect(executor, step("tap", """{"index":"third"}"""), seen)
        assertTrue(result.output, result.output.startsWith("ERROR: invalid arguments"))
    }

    @Test fun onlyWhatGeminiNeedsToKnowIsALateChange() {
        val base = video("first line", 1)
        fun change(now: ScreenSnapshot, hash: Long? = 2) =
            lateChange(TreeCompressor.compress(base).copy(visualHash = 1), TreeCompressor.compress(now).copy(visualHash = hash))
        assertEquals("the picture and the time moved", LateChange.NONE, change(video("first line", 2)))
        assertEquals(LateChange.SMALL, change(video("second line", 2)))
        assertEquals(LateChange.NEW, change(base.copy(roots = base.roots + node("Play", 900))))
        assertEquals(LateChange.NEW, change(base.copy(roots = base.roots.dropLast(1) + node("Search", 100, window = 2))))
        assertEquals(LateChange.NEW, change(base.copy(packageName = "other")))
        assertEquals(LateChange.NEW, change(base.copy(displayWidth = 2340, displayHeight = 1080)))
    }

    @Test fun theUsersOwnStepsAreShownWhenTheyTalkAgain() {
        val side = PictureTiles.SIDE
        fun picture(colourOf: (Int) -> Int) = PictureTiles(IntArray(side * side) { colourOf(it / side) })
        fun photo(colour: Int) = picture { row -> if (row in 10..19) colour else 0 }
        fun viewer(number: Int) = ScreenSnapshot("gallery", 1080, 2340, listOf(node("Filmstrip $number of 1572", 100)))
        val seen = TreeCompressor.compress(viewer(152)).copy(picture = photo(5))
        fun another(now: ScreenSnapshot, picture: PictureTiles) = anotherScreen(seen, TreeCompressor.compress(now).copy(picture = picture))
        assertTrue("a picture opened from the grid", another(video("a", 1), photo(5)))
        assertTrue("swiped to the next photo", another(viewer(153), photo(25)))
        assertFalse("only a counter moved", another(viewer(153), photo(5)))
        assertFalse("a small ad beside the counter", another(viewer(153), picture { row -> if (row in 10..12) 25 else if (row in 13..19) 5 else 0 }))
        assertFalse("a video plays under the same list", another(viewer(152), photo(25)))
    }

    @Test fun aReplyThatOnlyAnnouncesAStepIsRecognized() {
        for (reply in listOf(
            "Searching OpenAI.", "Typing OpenAI again.", "Typing OpenAI.", "Playing the video.", "Switching to latest tweets.", // From real calls.
            "On it", "Okay, opening YouTube", "I’m looking for it now", "Let me look.", "I'll search for that", "Now scrolling down…",
        )) assertTrue(reply, announcesStep(reply))
        for (reply in listOf(
            "Done", "Opened YouTube.", "Refreshed feed.", "Searched for OpenAI.", "Hello. How can I help you?", "Nothing is playing.",
            "This is the gallery app showing your photos.", "Settings is open.", "A cat wearing a tie.", "I can't find it.",
            "The video is playing.", "Painting of a cat.", "Meeting at 5 PM.", "", "ٹھیک ہے",
        )) assertFalse(reply, announcesStep(reply))
    }

    @Test fun directModeLeavesOutTheStatusBarButNotAnOpenShade() = runTest {
        val clock = node("3:25", 0, window = 9, type = "TextView")
        val page = video("a", 1).let { it.copy(roots = it.roots + clock, systemWindowIds = setOf(9)) }
        suspend fun text(snapshot: ScreenSnapshot, bars: Boolean) =
            ToolExecutor(FakeDeviceController(listOf(snapshot)), FakeUserGate(), systemBars = bars).observe().output
        assertFalse("3:25" in text(page, bars = false))
        assertTrue("\"Search\"" in text(page, bars = false))
        assertTrue("3:25" in text(page, bars = true))
        assertTrue("3:25" in text(page.copy(activeIsSystem = true), bars = false))
    }

    @Test fun announcesStepIgnoresFailurePhrases() {
        assertFalse(announcesStep("I failed to tap that."))
        assertFalse(announcesStep("Sorry, I couldn't find it."))
        assertFalse(announcesStep("Unable to open settings."))
        assertTrue(announcesStep("Opening settings now…"))
    }

    @Test fun isBusyScreenDetectsSpinnersAndLoadingLabelsWithoutFalsePositives() {
        val normal = TreeCompressor.compress(video("feed", 1))
        assertFalse(isBusyScreen(normal))

        val spinner = TreeCompressor.compress(
            ScreenSnapshot("app", 1080, 2340, listOf(node("", 100, type = "android.widget.ProgressBar"))),
        )
        assertTrue(isBusyScreen(spinner))

        val seekBar = TreeCompressor.compress(
            ScreenSnapshot("app", 1080, 2340, listOf(node("Seek", 100, type = "android.widget.ProgressBar").copy(hasRange = true))),
        )
        assertFalse(isBusyScreen(seekBar))

        val loadingLabel = TreeCompressor.compress(
            ScreenSnapshot("app", 1080, 2340, listOf(node("Loading…", 100, type = "android.widget.TextView"))),
        )
        assertTrue(isBusyScreen(loadingLabel))
    }

    @Test fun awaitScrollSettleDoesNotExitEarlyOnHighFrequencyFlingEvents() = runTest {
        val fake = FakeDeviceController(listOf(video("feed", 1)))
        var rev = 0L
        var clockMs = 0L
        var checks = 0
        val timeouts = mutableListOf<Long>()
        val device = object : DeviceController by fake, ScreenEventWaiter {
            override fun screenRevision(): Long = rev
            override suspend fun awaitScreenChange(afterRevision: Long, timeoutMs: Long): Boolean {
                timeouts += timeoutMs
                checks++
                return if (checks <= 20) {
                    // Simulate 120 Hz fling: 20 rapid scroll events 10 ms apart (200 ms total, well under 1,200 ms cap).
                    clockMs += 10L
                    rev++
                    true
                } else {
                    clockMs += timeoutMs
                    false
                }
            }
        }
        val executor = ToolExecutor(device, FakeUserGate(), liveDirect = true)
        awaitScrollSettle(executor, isPending = { true }, nowNs = { clockMs * 1_000_000L })
        assertEquals("must wait through all 20 rapid fling events plus quiet check", 21, checks)
        assertTrue(timeouts.all { it <= LiveDirectExecutor.SCROLL_QUIET_MS })
    }
}
