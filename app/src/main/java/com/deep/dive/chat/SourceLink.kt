package com.deep.dive.chat

import kotlinx.serialization.Serializable

/** A web page a reply cites. */
@Serializable
data class SourceLink(val title: String, val url: String) {
    /** The host of an http(s) [url] ("m.example.com"), without "www."; null for anything else. */
    val domain: String?
        get() = HOST.find(url.trim())?.groupValues?.get(1)?.lowercase()?.removePrefix("www.")?.takeIf(HOST_CHARS::matches)
}

private val HOST = Regex("""^[a-z][a-z0-9+.-]*://([^/?#:@\s]+)""", RegexOption.IGNORE_CASE)
private val HOST_CHARS = Regex("[a-z0-9.-]{1,80}")
