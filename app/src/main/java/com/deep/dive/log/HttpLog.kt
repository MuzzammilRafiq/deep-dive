package com.deep.dive.log

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicLong

/**
 * Every request of the app in the verbose log: where it went, the answer's status and headers, how long it took, and
 * the body of an answer that says no. Bodies that go out are never logged (a sign-in's carry tokens); what the model is
 * sent is logged by the model client itself.
 */
object HttpLog {
    private const val TAG = "http"
    private const val ERROR_BODY = 32L * 1024
    private val ids = AtomicLong()

    /** Names, not values: these carry credentials. */
    private val SECRET_HEADERS = setOf("authorization", "cookie", "set-cookie", "proxy-authorization", "x-api-key", "x-goog-api-key")

    val interceptor = Interceptor { chain ->
        val request = chain.request()
        if (!AppLog.on) return@Interceptor chain.proceed(request)
        val id = ids.incrementAndGet()
        AppLog.d(TAG) {
            "#$id → ${request.method} ${request.url}\nbody: ${request.body?.let { "${it.contentLength()} bytes, ${it.contentType()}" } ?: "none"}\n${headers(request.headers)}"
        }
        val start = System.nanoTime()
        try {
            chain.proceed(request).also { logAnswer(id, request, it, msSince(start)) }
        } catch (e: IOException) {
            if (chain.call().isCanceled()) AppLog.d(TAG) { "#$id canceled by the app after ${msSince(start)} ms" }
            else AppLog.e(TAG, e) { "#$id ${request.method} ${request.url.host} failed after ${msSince(start)} ms: $e" }
            throw e
        }
    }

    private fun logAnswer(id: Long, request: Request, response: Response, ms: Long) {
        val line = "#$id ← ${response.code} ${response.message} from ${request.url.host}${request.url.encodedPath} in $ms ms (${response.protocol})"
        // A WebSocket's 101 and a redirect are no failures.
        if (response.code < 400) return AppLog.d(TAG) { "$line\n${headers(response.headers)}" }
        val body = try {
            response.peekBody(ERROR_BODY).string()
        } catch (e: IOException) {
            "(unreadable: $e)"
        }
        AppLog.e(TAG) { "$line\n$body\n\n${headers(response.headers)}" }
    }

    private fun headers(h: Headers): String =
        h.joinToString("\n") { (name, value) -> "$name: ${if (name.lowercase() in SECRET_HEADERS) LogRedact.MASK else value}" }

    /** Name lookup, connecting and the end of each call: where a slow or broken connection loses its time. */
    val events = EventListener.Factory { if (AppLog.on) Events() else EventListener.NONE }

    private class Events : EventListener() {
        private val start = System.nanoTime()
        private fun log(call: Call, what: String) = AppLog.v(TAG) { "${call.request().url.host}: $what (+${msSince(start)} ms)" }

        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) =
            log(call, "found ${inetAddressList.size} addresses for $domainName")
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) =
            log(call, "connecting to $inetSocketAddress" + if (proxy.type() == Proxy.Type.DIRECT) "" else " through $proxy")
        override fun secureConnectEnd(call: Call, handshake: okhttp3.Handshake?) =
            log(call, "secured with ${handshake?.tlsVersion}")
        override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: okhttp3.Protocol?, ioe: IOException) =
            AppLog.w(TAG) { "${call.request().url.host}: connecting to $inetSocketAddress failed: $ioe (+${msSince(start)} ms)" }
        override fun responseBodyEnd(call: Call, byteCount: Long) = log(call, "read $byteCount bytes")
        override fun callEnd(call: Call) = log(call, "done")
        override fun callFailed(call: Call, ioe: IOException) =
            if (call.isCanceled()) log(call, "canceled") else AppLog.w(TAG) { "${call.request().url.host}: the call failed: $ioe (+${msSince(start)} ms)" }
    }
}
