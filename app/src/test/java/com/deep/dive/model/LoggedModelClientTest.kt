package com.deep.dive.model

import com.deep.dive.log.AppLog
import com.deep.dive.log.LogEntry
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LoggedModelClientTest {
    private val seen = ArrayList<LogEntry>()
    private val options = ModelOptions("gpt-test", fast = false, effort = "low")

    @After fun off() = AppLog.install(null)

    private class Fake(private val answer: () -> ModelTurn) : ModelClient {
        override suspend fun next(instructions: String, input: List<InputItem>, tools: List<ToolSpec>, onTextDelta: (String) -> Unit): ModelTurn = answer()
    }

    @Test fun eachItemIsWrittenOnceAndPicturesOnlyBySize() = runTest {
        AppLog.install(seen::add)
        val turn = ModelTurn("Tapping it", listOf(InputItem.FunctionCall("c1", "tap", """{"index":5}""")), Usage(100, 7, 40))
        val client = LoggedModelClient(Fake { turn }, options)
        val first = listOf<InputItem>(InputItem.UserText("turn on the light"), InputItem.UserImage("QUJDREVG".repeat(500)))
        assertSame(turn, client.next("be useful", first, emptyList()))
        client.next("be useful", first + InputItem.FunctionOutput("c1", "OK, it is on"), emptyList())

        val (request, answer, second) = seen.map { it.text }
        assertTrue(request, "be useful" in request && "turn on the light" in request && "1 screenshots" in request)
        assertFalse("QUJDREVG" in request)
        assertTrue(answer, "“Tapping it” + tap {\"index\":5}" in answer && "tokens in 100 (cached 40) out 7" in answer)
        assertTrue(second, "3 items (1 new)" in second && "OK, it is on" in second)
        assertFalse(second, "turn on the light" in second || "be useful" in second)
    }

    @Test fun aFailureIsLoggedWithItsCodeAndPassedOn() = runTest {
        AppLog.install(seen::add)
        val error = ModelException(429, "slow down", retryAfterMs = 900, code = "rate_limit")
        val client = LoggedModelClient(Fake { throw error }, options)
        assertSame(error, runCatching { client.next("", emptyList(), emptyList()) }.exceptionOrNull())
        val entry = seen.single { it.level == 'E' }
        assertEquals(error, entry.error)
        assertTrue(entry.text, "status=429 code=rate_limit" in entry.text)
    }
}
