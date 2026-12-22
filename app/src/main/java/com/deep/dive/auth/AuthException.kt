package com.deep.dive.auth

/**
 * Login or token failure. [status] is the HTTP code from the token endpoint, or null (network, parsing).
 * [code] is the token endpoint's error code when it gave one (e.g. invalid_grant). [network] is true when the request
 * never got an answer, so it may be sent again.
 */
class AuthException(message: String, val status: Int? = null, val code: String? = null, val network: Boolean = false) : Exception(message)
