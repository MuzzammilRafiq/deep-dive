package com.deep.dive.log

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Collections

class HttpLogTest {
    private val server = MockWebServer()
    private val seen = Collections.synchronizedList(ArrayList<LogEntry>())
    private val http = OkHttpClient.Builder().addInterceptor(HttpLog.interceptor).eventListenerFactory(HttpLog.events).build()

    @Before fun start() {
        server.start()
        AppLog.install(seen::add)
    }

    @After fun stop() {
        AppLog.install(null)
        server.shutdown()
    }

    private fun post() = Request.Builder().url(server.url("/v1/responses")).header("Authorization", "Bearer top-secret-token")
        .post("the request body".toRequestBody()).build()

    @Test fun logsWhereAndHowLongButNoCredentialsOrBody() {
        server.enqueue(MockResponse().setBody("the answer").setHeader("x-request-id", "req_1").setHeader("Set-Cookie", "session=1"))
        http.newCall(post()).execute().use { assertEquals("the answer", it.body.string()) }
        val log = seen.toList().joinToString("\n") { it.text }
        assertTrue(log, log.contains("POST http") && log.contains("/v1/responses") && log.contains("← 200") && log.contains("x-request-id: req_1"))
        for (secret in listOf("top-secret-token", "the request body", "session=1", "the answer")) assertFalse(secret, log.contains(secret))
    }

    @Test fun aRefusalIsAnErrorWithItsBodyWhichTheCallerStillReads() {
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"slow down"}"""))
        http.newCall(post()).execute().use { assertEquals("""{"error":"slow down"}""", it.body.string()) }
        val entry = seen.toList().single { it.level == 'E' }
        assertTrue(entry.text, entry.text.contains("429") && entry.text.contains("slow down"))
    }

    @Test fun aBrokenConnectionIsLoggedAndThrown() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val client = http.newBuilder().retryOnConnectionFailure(false).build()
        val thrown = runCatching { client.newCall(post()).execute() }.exceptionOrNull()
        assertTrue("$thrown", thrown is IOException)
        assertTrue(seen.toList().any { it.level == 'E' && it.error === thrown })
    }
}
