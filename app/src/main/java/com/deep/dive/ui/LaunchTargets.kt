package com.deep.dive.ui

import android.content.Context
import com.deep.dive.security.KeystoreSecretBox
import com.deep.dive.security.SecretBox
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Proves a notification button came from one of our own PendingIntents: another app cannot sign one. The key is random per install and stored sealed
 * with the Keystore (SecretBox), like every other secret of the app.
 */
class LaunchToken(key: ByteArray) {
    private val spec = SecretKeySpec(key, ALGORITHM)

    fun sign(payload: String): String {
        val mac = Mac.getInstance(ALGORITHM).apply { init(spec) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload.toByteArray()))
    }

    fun verify(payload: String, token: String?): Boolean =
        token != null && MessageDigest.isEqual(sign(payload).toByteArray(), token.toByteArray())

    companion object {
        private const val ALGORITHM = "HmacSHA256"
        private const val PREFS = "launch_token"
        private const val KEY = "sealed_key"
        private const val KEY_BYTES = 32
        private const val KEYSTORE_ALIAS = "phoneuse_launch_token"
        const val EXTRA = "com.deep.dive.extra.LAUNCH_TOKEN"

        /** A notification button handled by NotifyActionReceiver: the action and what it acts on. */
        fun notifyAction(action: String, key: String) = "notify:$action:$key"

        @Volatile private var instance: LaunchToken? = null

        /**
         * The key from its [stored] sealed form; when there is none or it no longer opens (Keystore reset, an old
         * plain value), a [fresh] one. The second value is what to store, or null when [stored] is still good.
         */
        fun loadKey(stored: String?, box: SecretBox, fresh: () -> ByteArray): Pair<ByteArray, String?> {
            val opened = stored?.let { box.open(it) }?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            if (opened != null && opened.size == KEY_BYTES) return opened to null
            val key = fresh()
            return key to box.seal(Base64.getEncoder().encodeToString(key))
        }

        /** This install's token signer (key created on first use, kept sealed in private preferences). */
        fun of(context: Context): LaunchToken = instance ?: synchronized(this) {
            instance ?: run {
                val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val (key, toStore) = loadKey(prefs.getString(KEY, null), KeystoreSecretBox(KEYSTORE_ALIAS)) {
                    ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
                }
                // Asynchronous: the key is already in memory for this process.
                if (toStore != null) prefs.edit().putString(KEY, toStore).apply()
                LaunchToken(key).also { instance = it }
            }
        }
    }
}
