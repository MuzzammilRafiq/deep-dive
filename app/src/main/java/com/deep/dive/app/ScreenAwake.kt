package com.deep.dive.app

import android.content.Context
import android.os.PowerManager

/**
 * Keeps the screen on while a run operates the device: with a short screen timeout the screen would otherwise turn
 * off while the model thinks, and a dark screen reads empty and takes no taps. (The overlay cannot do it itself: an
 * accessibility overlay with FLAG_KEEP_SCREEN_ON fails with BadTokenException.) Held from the run's first device
 * use, never for a chat-only run; released when the run ends. The lock lapses on its own after [LIMIT_MS] should a
 * run never end.
 */
class ScreenAwake(context: Context) {
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    @Suppress("DEPRECATION")
    private val waking by lazy {
        power.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "VD:run",
        ).apply { setReferenceCounted(false) }
    }

    /** Turns the screen on when it is off, and holds it on. */
    fun hold() {
        runCatching { waking.acquire(LIMIT_MS) }
    }

    fun release() {
        runCatching { if (waking.isHeld) waking.release() }
    }

    private companion object {
        const val LIMIT_MS = 2 * 60 * 60 * 1000L
    }
}
