package com.deep.dive.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchTokenTest {
    /** Seals by reversing and tagging; opens only its own output (stands in for the Keystore box). */
    private class FakeBox : com.deep.dive.security.SecretBox {
        override fun seal(plain: String) = "sealed:" + plain.reversed()
        override fun open(sealed: String) = sealed.removePrefix("sealed:").takeIf { sealed.startsWith("sealed:") }?.reversed()
    }

    @Test fun theKeyIsStoredSealedAndReused() {
        // The HMAC key is a secret, so only its sealed form is stored.
        val box = FakeBox()
        val (key, stored) = LaunchToken.loadKey(null, box) { ByteArray(32) { 5 } }
        assertTrue(stored!!.startsWith("sealed:"))
        assertFalse(stored.contains(java.util.Base64.getEncoder().encodeToString(key)))
        val (again, toStore) = LaunchToken.loadKey(stored, box) { error("must reuse the stored key") }
        assertTrue(again.contentEquals(key))
        assertEquals(null, toStore)
        // A value that no longer opens (Keystore reset, an old plain key): a new key, stored sealed.
        val (fresh, replaced) = LaunchToken.loadKey("AAAA", box) { ByteArray(32) { 9 } }
        assertTrue(fresh.contentEquals(ByteArray(32) { 9 }))
        assertTrue(replaced!!.startsWith("sealed:"))
    }

    @Test fun tokensProveTheIntentCameFromUs() {
        val ours = LaunchToken(ByteArray(32) { it.toByte() })
        val theirs = LaunchToken(ByteArray(32) { 7 })
        val approve = LaunchToken.notifyAction("approve", "4-ab")
        val token = ours.sign(approve)
        assertTrue(ours.verify(approve, token))
        assertFalse(ours.verify(LaunchToken.notifyAction("deny", "4-ab"), token))
        assertFalse(ours.verify(LaunchToken.notifyAction("approve", "5-ab"), token))
        assertFalse(ours.verify(approve, theirs.sign(approve)))
        assertFalse(ours.verify(approve, null))
    }
}
