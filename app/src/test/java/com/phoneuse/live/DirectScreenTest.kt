package com.phoneuse.live

import com.phoneuse.agent.FakeDeviceController
import com.phoneuse.agent.FakeUserGate
import com.phoneuse.agent.ToolExecutor
import com.phoneuse.screen.ScreenSnapshot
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
            if (!sameDirectScreen(last, next)) sent++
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
            override fun sendClientText(text: String, turnComplete: Boolean) = Unit
            override fun sendToolResponse(response: LiveToolResponse) { sent.add(response.response.keys.single()) }
            override fun close() = Unit
        }
        val outcome = DirectToolOutcome(buildJsonObject { put("screen", "current") }, byteArrayOf(1))
        assertTrue(transport.sendDirectResult(tap, outcome))
        accepted = false
        assertFalse(transport.sendDirectResult(tap, outcome))
        assertEquals(listOf("image", "screen", "image", "error"), sent)
    }
}
