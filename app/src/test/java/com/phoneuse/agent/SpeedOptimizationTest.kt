package com.phoneuse.agent

import com.phoneuse.live.executeDirect
import com.phoneuse.model.InputItem
import com.phoneuse.screen.Bounds
import com.phoneuse.screen.PictureTiles
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
