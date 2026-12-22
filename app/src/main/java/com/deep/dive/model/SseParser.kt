package com.deep.dive.model

import okio.Buffer
import okio.BufferedSource

data class SseEvent(val event: String?, val data: String)

/** Reads at most [maxBytes] of UTF-8 from [source] so huge HTML error pages cannot OOM the process. */
internal fun readBoundedUtf8(source: BufferedSource, maxBytes: Int = 32 * 1024): String {
    val sink = Buffer()
    var remaining = maxBytes.toLong()
    while (remaining > 0L) {
        val read = source.read(sink, remaining)
        if (read < 0L) break
        remaining -= read
    }
    return sink.readUtf8()
}

/** Line-oriented Server-Sent Events parser. Feed lines without terminators; reuse across events. */
class SseParser {
    private var event: String? = null
    private val data = StringBuilder()
    private var hasData = false
    private var sawFirstLine = false

    /** Returns a completed event when [line] finishes one, else null. */
    fun feed(line: String): SseEvent? {
        var s = line
        if (!sawFirstLine) {
            sawFirstLine = true
            if (s.startsWith('\uFEFF')) s = s.substring(1)
        }
        val end = if (s.endsWith('\r')) s.length - 1 else s.length
        if (end == 0) return flush()
        if (s[0] == ':') return null
        val colon = s.indexOf(':')
        val fieldEnd = if (colon < 0 || colon >= end) end else colon
        val valStart = if (colon < 0 || colon >= end) {
            end
        } else {
            val after = colon + 1
            if (after < end && s[after] == ' ') after + 1 else after
        }
        return when {
            fieldEnd == 4 && s.regionMatches(0, "data", 0, 4) -> {
                if (hasData) data.append('\n')
                data.append(s, valStart, end)
                hasData = true
                null
            }
            fieldEnd == 5 && s.regionMatches(0, "event", 0, 5) -> {
                // A new event line without a preceding blank line closes the pending event.
                val done = if (event != null || hasData) flush() else null
                event = s.substring(valStart, end)
                done
            }
            else -> null
        }
    }

    fun reset() {
        clearPending()
        sawFirstLine = false
    }

    private fun clearPending() {
        event = null
        data.setLength(0)
        hasData = false
    }

    private fun flush(): SseEvent? {
        val out = if (hasData) SseEvent(event, data.toString()) else null
        clearPending()
        return out
    }
}
