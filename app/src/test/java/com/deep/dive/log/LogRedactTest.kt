package com.deep.dive.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LogRedactTest {
    @Test fun masksCredentialsByShape() {
        for (secret in listOf(
            "AIzaSyA1234567890abcdefghijklmnopqrstu", "sk-proj-abcdefghijklmnop1234", "ya29.a0AfH6SMBabcdefghijkl",
            "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3In0.c2lnbmF0dXJl",
            "AQ.Abcdefghijklmnopqrstuvwxyz1234", "github_pat_1234567890abcdef1234",
        )) {
            val out = LogRedact.clean("a $secret b")
            assertEquals("a *** b", out)
        }
    }

    @Test fun keepsWhatTheSecretBelongsTo() {
        assertEquals(
            "wss://host/ws?key=*** and https://h/cb?x=1&code=***&state=***",
            LogRedact.clean("wss://host/ws?key=abc123 and https://h/cb?x=1&code=4/0Ab&state=zz"),
        )
        assertEquals("Authorization: Bearer ***", LogRedact.clean("Authorization: Bearer abcdefghijkl"))
        assertEquals("""{"refresh_token": "***","code":"rate_limited"}""", LogRedact.clean("""{"refresh_token": "a\"b","code":"rate_limited"}"""))
    }

    @Test fun masksEachValueOfASealedBundle() {
        LogRedact.hide("""{"access":"opaque-access-value-1","refresh":"opaque-refresh-value-2","n":1}""")
        val out = LogRedact.clean("sent opaque-access-value-1, kept opaque-refresh-value-2")
        assertEquals("sent ***, kept ***", out)
    }

    @Test fun leavesOrdinaryTextAlone() {
        val text = "[3] Button \"Search\" clickable (540,212)\nkey: back, code: 404, monkey=banana, sk-short"
        assertEquals(text, LogRedact.clean(text))
        LogRedact.hide("short")
        assertFalse(LogRedact.clean("a short one").contains("***"))
    }
}
