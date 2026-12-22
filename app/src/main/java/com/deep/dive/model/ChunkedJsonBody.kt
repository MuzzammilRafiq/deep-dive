package com.deep.dive.model

import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink

/** One piece of a JSON HTTP body, written sequentially to Okio's [BufferedSink] without full-body copies. */
internal sealed interface JsonChunk {
    val byteLength: Int
    fun writeTo(sink: BufferedSink)

    class Bytes(val bytes: ByteArray) : JsonChunk {
        override val byteLength: Int get() = bytes.size
        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }

    /** Pure safe 7-bit ASCII string (no quotes, backslashes, or control chars); streamed with zero allocation. */
    class RawAscii(val value: String) : JsonChunk {
        override val byteLength: Int get() = value.length
        override fun writeTo(sink: BufferedSink) {
            sink.writeUtf8(value)
        }
    }
}

/**
 * Streaming JSON [RequestBody] with exact UTF-8 [contentLength] built from pre-serialized static/cached chunks
 * and zero-copy Base64 segments (avoiding multi-hundred-KB UTF-16 String and UTF-8 ByteArray spikes per turn).
 */
internal class ChunkedJsonBody(
    private val chunks: List<JsonChunk>,
    private val mediaType: MediaType = JSON_MEDIA_TYPE,
) : RequestBody() {
    private val totalBytes: Long = chunks.sumOf { it.byteLength.toLong() }

    override fun contentType(): MediaType = mediaType

    override fun contentLength(): Long = totalBytes

    override fun writeTo(sink: BufferedSink) {
        for (chunk in chunks) chunk.writeTo(sink)
    }

    /** Materializes the UTF-8 JSON text (for diagnostics/tests). */
    fun toUtf8String(): String {
        val buf = Buffer()
        writeTo(buf)
        return buf.readUtf8()
    }

    companion object {
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        val COMMA = JsonChunk.Bytes(",".toByteArray(Charsets.UTF_8))
        val CLOSE_ARRAY = JsonChunk.Bytes("]".toByteArray(Charsets.UTF_8))
        val CLOSE_OBJECT = JsonChunk.Bytes("}".toByteArray(Charsets.UTF_8))
        val QUOTE = JsonChunk.Bytes("\"".toByteArray(Charsets.UTF_8))
        val DATA_PREFIX = JsonChunk.Bytes("data:".toByteArray(Charsets.UTF_8))
        val BASE64_SEP = JsonChunk.Bytes(";base64,".toByteArray(Charsets.UTF_8))
        val JPEG_MIME = JsonChunk.Bytes("image/jpeg".toByteArray(Charsets.UTF_8))

        fun bytes(s: String): JsonChunk.Bytes = JsonChunk.Bytes(s.toByteArray(Charsets.UTF_8))

        fun jsonStringBytes(s: String): ByteArray =
            Json.encodeToString(String.serializer(), s).toByteArray(Charsets.UTF_8)

        fun isSafeAscii(s: String): Boolean {
            for (i in s.indices) {
                val c = s[i]
                if (c.code < 0x20 || c.code > 0x7E || c == '"' || c == '\\') return false
            }
            return true
        }

        /** Appends `"data:<mime>;base64,<base64>"` as zero-copy chunks when safe ASCII, else JSON-escaped. */
        fun MutableList<JsonChunk>.addDataUrlJson(mime: String, base64: String) {
            if (isSafeAscii(mime) && isSafeAscii(base64)) {
                add(QUOTE)
                add(DATA_PREFIX)
                add(if (mime == "image/jpeg") JPEG_MIME else JsonChunk.RawAscii(mime))
                add(BASE64_SEP)
                add(JsonChunk.RawAscii(base64))
                add(QUOTE)
            } else {
                add(JsonChunk.Bytes(jsonStringBytes("data:$mime;base64,$base64")))
            }
        }
    }
}
