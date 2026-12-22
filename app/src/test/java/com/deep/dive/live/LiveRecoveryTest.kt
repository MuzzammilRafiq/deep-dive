package com.deep.dive.live

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveRecoveryTest {
    @Test fun onlyABrokenConnectionIsDialedAgain() {
        for ((code, reason) in listOf(
            1006 to "Software caused connection abort", 1011 to "Internal error encountered.", 1000 to "",
            1008 to "Session closed due to client inactivity.", 1008 to "HTTP 503 Service Unavailable",
        )) {
            assertTrue("$code $reason", GeminiLiveClient.isTemporary(code, reason))
            assertFalse("$code $reason", GeminiLiveClient.isFatal(code, reason))
        }
        for ((code, reason) in listOf(
            1011 to "You exceeded your current quota", 1008 to "HTTP 429 Too Many Requests", 1008 to "HTTP 403 Forbidden",
            1008 to "HTTP 401 Unauthorized", 1006 to "API key not valid", 1008 to "models/x is not found",
        )) {
            assertFalse("$code $reason", GeminiLiveClient.isTemporary(code, reason))
            assertTrue("$code $reason", GeminiLiveClient.isFatal(code, reason))
        }
        assertFalse(GeminiLiveClient.isTemporary(1007, "Request contains an invalid argument."))
    }

    @Test fun anUnreachableServerDoesNotSpoilTheHandle() {
        assertTrue(GeminiLiveClient.isUnreachable(1006, "timeout"))
        assertTrue(GeminiLiveClient.isUnreachable(1008, "HTTP 502 Bad Gateway"))
        assertFalse(GeminiLiveClient.isUnreachable(1008, "invalid handle"))
    }

    @Test fun waitsGrowAndEndUnlessTheConnectionHeld() {
        val retries = RetrySchedule(listOf(1, 2, 3))
        retries.connected(1_000)
        assertEquals(1L, retries.next(60_000))
        assertEquals(2L, retries.next(60_100))
        // Up for a moment only: no fresh start, or a server that drops everyone is dialed forever.
        retries.connected(60_200)
        assertEquals(3L, retries.next(60_300))
        assertNull(retries.next(60_400))
        retries.connected(70_000)
        assertEquals(1L, retries.next(70_000 + RetrySchedule.STABLE_MS))
    }

    @Test fun aNewConnectionHearsWhatWasAskedAndDone() {
        val request = OpenRequest()
        assertNull(request.note(0, direct = true))
        request.heard("send hi", 1_000)
        request.heard(" to Anna", 1_100)
        request.did("tap {\"index\":3} → OK", 2_000)
        val note = request.note(3_000, direct = true)!!
        for (part in listOf("[app]", "\"send hi to Anna\"", "do not repeat: tap {\"index\":3} → OK", "get_screen")) assertTrue(part, part in note)
        assertFalse("get_screen" in request.note(3_000, direct = false)!!)
        assertNull("the user has moved on", request.note(2_001 + OpenRequest.MAX_AGE_MS, direct = true))
        request.done()
        assertNull(request.note(3_000, direct = true))
    }

    @Test fun completedStepsSurviveEvenWithoutUserTranscript() {
        val request = OpenRequest()
        request.did("tap {\"index\":3} → OK", 2_000)
        val note = request.note(3_000, direct = true)!!
        assertTrue(note, "Already done on the phone for it, do not repeat: tap {\"index\":3} → OK" in note)
        assertFalse(note, "not answered yet:" in note)
        assertNull(request.note(2_001 + OpenRequest.MAX_AGE_MS, direct = true))
    }

    @Test fun onlyStepsThatActuallyRanAreNoted() {
        val ok = DirectToolOutcome(buildJsonObject { put("result", "OK"); put("screen", "[1] Send") })
        val note = stepNote(LiveToolCall("1", "tap", buildJsonObject { put("index", 1) }), ok)
        assertEquals("tap {\"index\":1} → OK", note)
        assertNull(stepNote(LiveToolCall("2", "get_screen", buildJsonObject { }), ok))
        assertNull(stepNote(LiveToolCall("3", "tap", buildJsonObject { put("index", 1) }), DirectToolOutcome(buildJsonObject { put("error", "not found") })))
        assertNull(stepNote(LiveToolCall("4", "tap", buildJsonObject { put("index", 1) }), DirectToolOutcome(buildJsonObject { put("result", "STOPPED: the picture changed") })))
        assertNull(stepNote(LiveToolCall("5", "tap", buildJsonObject { put("index", 1) }), DirectToolOutcome(buildJsonObject { put("result", "CANCELLED by user") })))
        assertNull(stepNote(LiveToolCall("6", "tap", buildJsonObject { put("index", 1) }), DirectToolOutcome(buildJsonObject { put("status", "needs_approval") })))
    }

    @Test fun tokensAreCountedOverAMinute() {
        val minute = TokenMinute()
        assertEquals(0, minute.recent(0))
        assertEquals(10, minute.add(0, 10))
        assertEquals(30, minute.add(59_999, 20))
        assertEquals(25, minute.add(60_000, 5))
        assertEquals(25, minute.recent(60_000))
        assertEquals(5, minute.recent(119_999))
        assertEquals(0, minute.recent(120_000))
    }
}
