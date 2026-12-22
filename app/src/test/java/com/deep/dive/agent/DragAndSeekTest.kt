package com.deep.dive.agent

import com.deep.dive.live.LiveToolCall
import com.deep.dive.live.MovingSpots
import com.deep.dive.live.executeDirect
import com.deep.dive.live.toExecutorCall
import com.deep.dive.model.InputItem
import com.deep.dive.risk.RiskCategory
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.PictureTiles
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import com.deep.dive.service.EdgeGuard
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DragAndSeekTest {
    private fun call(tool: String, json: String) = InputItem.FunctionCall("c1", tool, json)

    private fun seekBarNode(
        desc: String,
        bounds: Bounds = Bounds(129, 830, 2211, 920),
        enabled: Boolean = true,
        className: String = "android.widget.SeekBar",
        viewId: String? = "com.google.android.youtube:id/time_bar",
        path: List<Int> = listOf(0, 1),
    ) = UiNode(
        windowId = 1,
        path = path,
        className = className,
        text = null,
        contentDescription = desc,
        hint = null,
        viewId = viewId,
        bounds = bounds,
        clickable = true,
        enabled = enabled,
    )

    private fun ytScreen(desc: String, width: Int = 2340, height: Int = 1080) = ScreenSnapshot(
        packageName = "com.google.android.youtube",
        displayWidth = width,
        displayHeight = height,
        roots = listOf(seekBarNode(desc)),
    )

    @Test
    fun treeCompressorShowsHorizontalAndVerticalSeekBarTrackBounds() {
        val landscape = TreeCompressor.compress(ytScreen("0 minutes 13 seconds of 24 minutes 25 seconds"))
        assertTrue(landscape.text, "x=55..945 (500,810)" in landscape.text)

        val vertical = TreeCompressor.compress(
            ScreenSnapshot(
                packageName = "com.android.systemui",
                displayWidth = 1080,
                displayHeight = 2340,
                roots = listOf(seekBarNode("Brightness 50%", bounds = Bounds(900, 468, 990, 1872))),
            ),
        )
        assertTrue(vertical.text, "y=200..800" in vertical.text)

        val disabled = TreeCompressor.compress(
            ScreenSnapshot(
                packageName = "com.google.android.youtube",
                displayWidth = 2340,
                displayHeight = 1080,
                roots = listOf(seekBarNode("0 minutes 26 seconds of 24 minutes 25 seconds", enabled = false)),
            ),
        )
        assertFalse(disabled.text, "x=" in disabled.text)
    }

    @Test
    fun dragOnTickingYouTubeSeekBarSucceedsEvenAcrossSecondAndMinuteRollover() = runTest {
        val dev = FakeDeviceController(
            listOf(
                ytScreen("0 minutes 59 seconds of 24 minutes 25 seconds"),
                ytScreen("1 minute 0 seconds of 24 minutes 25 seconds"),
                ytScreen("20 minutes 0 seconds of 24 minutes 25 seconds"),
            ),
        )
        val ex = ToolExecutor(dev, FakeUserGate())
        val seen = ex.observe().screen!!
        val result = ex.execute(call("drag", """{"x1":63,"y1":810,"x2":785,"y2":810}"""), seen)
        assertTrue(result.output, result.output.startsWith("OK"))
        val dragCall = dev.calls.single { it.startsWith("drag(") }
        assertTrue(dragCall, dragCall.endsWith(",200,450)"))
    }

    @Test
    fun dragPreservesDestinationWhenStartIsClampedOffEdgeStrip() = runTest {
        val portraitSeek = seekBarNode(
            "0 minutes 15 seconds of 1 hour 13 minutes 36 seconds",
            bounds = Bounds(0, 680, 1080, 740),
        )
        val snap1 = ScreenSnapshot("com.google.android.youtube", 1080, 2340, listOf(portraitSeek))
        val snap2 = ScreenSnapshot(
            "com.google.android.youtube",
            1080,
            2340,
            listOf(portraitSeek.copy(contentDescription = "0 minutes 17 seconds of 1 hour 13 minutes 36 seconds")),
        )
        val dev = FakeDeviceController(listOf(snap1, snap2, snap2))
        dev.gestureEdges = EdgeGuard.Edges(1080, 2340, side = 112, top = 120, bottom = 150)
        val ex = ToolExecutor(dev, FakeUserGate())
        val seen = ex.observe().screen!!
        val result = ex.execute(call("drag", """{"x1":5,"y1":300,"x2":815,"y2":300,"hold_ms":300,"duration_ms":500}"""), seen)
        assertTrue(result.output, result.output.startsWith("OK"))
        // Start x1 is clamped to 112 (off left edge), while x2 lands at exact 815/1000 * 1080 = 880 without overshoot.
        assertTrue(dev.calls.toString(), dev.calls.any { it == "drag(112,702,880,702,300,500)" })
    }

    @Test
    fun liveDirectDragOnPlayingVideoSeekBarSkipsFirstAttemptPictureChangedStop() = runTest {
        val still = IntArray(PictureTiles.SIDE * PictureTiles.SIDE) { 1 }
        val moved = IntArray(PictureTiles.SIDE * PictureTiles.SIDE) { 31 shl 10 }
        val inner = FakeDeviceController(
            listOf(
                ytScreen("0 minutes 13 seconds of 24 minutes 25 seconds"),
                ytScreen("0 minutes 15 seconds of 24 minutes 25 seconds"),
                ytScreen("20 minutes 0 seconds of 24 minutes 25 seconds"),
            ),
        )
        var shots = 0
        val dev = object : DeviceController by inner {
            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage {
                val tiles = if (shots++ == 0) still else moved
                return ScreenImage(byteArrayOf(shots.toByte()), shots.toLong(), PictureTiles(tiles))
            }
        }
        val ex = ToolExecutor(dev, FakeUserGate(), liveDirect = true)
        val seen = ex.observe().screen!!
        val liveCall = toExecutorCall(
            LiveToolCall(
                "call_drag_1",
                "drag",
                JsonObject(
                    mapOf(
                        "x1" to JsonPrimitive(63),
                        "y1" to JsonPrimitive(810),
                        "x2" to JsonPrimitive(785),
                        "y2" to JsonPrimitive(810),
                    ),
                ),
            ),
        )!!
        val result = executeDirect(ex, liveCall, seen, spots = MovingSpots())
        assertTrue(result.output, result.output.startsWith("OK"))
        assertEquals(1, inner.calls.count { it.startsWith("drag(") })
    }

    @Test
    fun dragOnPayAppSliderStillRequiresMoneyConfirmationAndRejectsAmountChange() = runTest {
        val paySlider = seekBarNode(
            desc = "",
            bounds = Bounds(80, 1800, 1000, 1940),
            viewId = "com.kakaopay.app:id/pay_slider",
        )
        val paySnap = ScreenSnapshot("com.kakaopay.app", 1080, 2340, listOf(paySlider))
        val gate = FakeUserGate().apply { confirmResult = false }
        val dev = FakeDeviceController(listOf(paySnap, paySnap))
        val ex = ToolExecutor(dev, gate)
        val seen = ex.observe().screen!!
        val result = ex.execute(call("drag", """{"x1":120,"y1":800,"x2":880,"y2":800}"""), seen)
        assertTrue(result.output, result.output.contains("CANCELLED"))
        assertEquals(RiskCategory.MONEY, gate.confirms.single().first)
        assertTrue(dev.calls.none { it.startsWith("drag(") })
    }

    @Test
    fun volatileTickCheckRejectsPriceOtpAndRiskChanges() = runTest {
        val cases = listOf(
            // Price change on a button
            UiNode(1, listOf(0), "android.widget.Button", "$10", null, null, "id/price", Bounds(100, 400, 500, 520), clickable = true) to
                UiNode(1, listOf(0), "android.widget.Button", "$500", null, null, "id/price", Bounds(100, 400, 500, 520), clickable = true),
            // Price change even on a SeekBar
            seekBarNode("Amount $10", bounds = Bounds(100, 400, 900, 520), viewId = "id/amt") to
                seekBarNode("Amount $500", bounds = Bounds(100, 400, 900, 520), viewId = "id/amt"),
            // OTP/PIN code change
            UiNode(1, listOf(0), "android.widget.Button", "Code 1234", null, null, "id/otp", Bounds(100, 400, 500, 520), clickable = true) to
                UiNode(1, listOf(0), "android.widget.Button", "Code 5678", null, null, "id/otp", Bounds(100, 400, 500, 520), clickable = true),
            // Risky send label change on a SeekBar
            seekBarNode("Send 1 message", bounds = Bounds(100, 400, 900, 520), viewId = "id/send") to
                seekBarNode("Send 9 messages", bounds = Bounds(100, 400, 900, 520), viewId = "id/send"),
        )
        for ((beforeNode, afterNode) in cases) {
            val s1 = ScreenSnapshot("com.example.app", 1080, 2340, listOf(beforeNode))
            val s2 = ScreenSnapshot("com.example.app", 1080, 2340, listOf(afterNode))
            val dev = FakeDeviceController(listOf(s1, s2, s2))
            val ex = ToolExecutor(dev, FakeUserGate())
            val seen = ex.observe().screen!!
            val res = ex.execute(call("tap", """{"x":250,"y":195}"""), seen)
            assertTrue("Expected STOPPED for ${beforeNode.text ?: beforeNode.contentDescription} -> ${afterNode.text ?: afterNode.contentDescription}, got: ${res.output}",
                res.output.startsWith("STOPPED"))
            assertTrue(dev.calls.none { it.startsWith("tap(") })
        }
    }

    @Test
    fun dragRejectsInvalidArgumentsAndBatchValidatesUpfront() = runTest {
        val dev = FakeDeviceController(listOf(ytScreen("0 minutes 13 seconds of 24 minutes 25 seconds")))
        val ex = ToolExecutor(dev, FakeUserGate())
        val seen = ex.observe().screen!!
        for (bad in listOf(
            """{"x1":500,"y1":810,"x2":500,"y2":810}""",
            """{"x1":100,"y1":810,"x2":800,"y2":810,"hold_ms":-1}""",
            """{"x1":100,"y1":810,"x2":800,"y2":810,"hold_ms":6000}""",
            """{"x1":100,"y1":810,"x2":800,"y2":810,"duration_ms":10}""",
            """{"x1":100,"y1":810,"x2":800,"y2":810,"duration_ms":9000}""",
        )) {
            val r = ex.execute(call("drag", bad), seen)
            assertTrue("Expected ERROR for $bad, got ${r.output}", r.output.startsWith("ERROR: invalid arguments"))
        }
        // Upfront batch validation prevents an earlier tap from running when a later drag is malformed.
        val batchRes = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"drag","args":{"x1":100,"y1":810,"x2":"bad","y2":810}}]}"""),
            seen,
        )
        assertTrue(batchRes.output, batchRes.output.startsWith("ERROR: invalid arguments"))
        assertTrue(dev.calls.none { it.startsWith("tap(") || it.startsWith("click(") || it.startsWith("drag(") })
    }

    @Test
    fun malformedDragRespectsStaleTargetsInLiveDirect() = runTest {
        val dev = FakeDeviceController(listOf(ytScreen("0 minutes 13 seconds of 24 minutes 25 seconds")))
        val ex = ToolExecutor(dev, FakeUserGate(), liveDirect = true)
        val seen = ex.observe().screen!!
        val result = executeDirect(
            ex,
            call("drag", """{"x1":100,"y1":"bad","x2":800,"y2":810}"""),
            seen,
            staleTargets = true,
        )
        assertTrue(result.output, result.output.startsWith("STOPPED: the screen scrolled while you chose"))
    }

    @Test
    fun dragPostConfirmationRequiresExactLabelMatch() = runTest {
        val beforeConfirm = seekBarNode(
            desc = "Delete 1 minute clip",
            bounds = Bounds(100, 400, 900, 520),
            viewId = "id/del_slider",
        )
        val afterConfirm = beforeConfirm.copy(contentDescription = "Delete 2 minutes clip")
        val s1 = ScreenSnapshot("com.example.app", 1080, 2340, listOf(beforeConfirm))
        val s2 = ScreenSnapshot("com.example.app", 1080, 2340, listOf(afterConfirm))
        val gate = FakeUserGate().apply { confirmResult = true }
        // observe -> s1; liveScreen -> s1; confirmOnScreen re-read -> s2
        val dev = FakeDeviceController(listOf(s1, s1, s2, s2))
        val ex = ToolExecutor(dev, gate)
        val seen = ex.observe().screen!!
        val res = ex.execute(call("drag", """{"x1":200,"y1":195,"x2":800,"y2":195}"""), seen)
        assertEquals(1, gate.confirms.size)
        assertTrue(res.output, res.output.startsWith("STOPPED"))
        assertTrue(dev.calls.none { it.startsWith("drag(") })
    }

    @Test
    fun dragInvalidatesCaptureAuthorizationForFollowingBatchStep() = runTest {
        val s1 = ytScreen("0 minutes 13 seconds of 24 minutes 25 seconds")
        val dev = FakeDeviceController(listOf(s1, s1, s1, s1))
        var dragged = false
        val secureAfterDrag = object : DeviceController by dev {
            override suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, durationMs: Long): Boolean {
                dragged = true
                return dev.drag(x1, y1, x2, y2, holdMs, durationMs)
            }
            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? =
                if (!dragged) dev.screenImage(marks, width, height) else null
            override suspend fun canCaptureScreen(): Boolean = !dragged
        }
        val ex = ToolExecutor(secureAfterDrag, FakeUserGate())
        val seen = ex.observe().screen!!
        val res = ex.execute(
            call(
                "batch",
                """{"actions":[{"tool":"drag","args":{"x1":63,"y1":810,"x2":785,"y2":810}},{"tool":"tap","args":{"index":1}}]}""",
            ),
            seen,
        )
        assertEquals(1, dev.calls.count { it.startsWith("drag(") })
        assertTrue(dev.calls.none { it.startsWith("tap(") || it.startsWith("click(") })
        assertTrue(res.output, res.output.contains("2. tap: STOPPED"))
    }
}
