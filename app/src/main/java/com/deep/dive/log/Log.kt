package com.deep.dive.log

import android.util.Log as AndroidLog

/** android.util.Log with the same calls, which also writes to the verbose log ([AppLog]). Use it in place of the platform's. */
object Log {
    fun v(tag: String, msg: String): Int = call('V', tag, msg, null) { AndroidLog.v(tag, msg) }
    fun d(tag: String, msg: String): Int = call('D', tag, msg, null) { AndroidLog.d(tag, msg) }
    fun i(tag: String, msg: String): Int = call('I', tag, msg, null) { AndroidLog.i(tag, msg) }

    fun w(tag: String, msg: String, e: Throwable? = null): Int =
        call('W', tag, msg, e) { if (e == null) AndroidLog.w(tag, msg) else AndroidLog.w(tag, msg, e) }

    fun e(tag: String, msg: String, e: Throwable? = null): Int =
        call('E', tag, msg, e) { if (e == null) AndroidLog.e(tag, msg) else AndroidLog.e(tag, msg, e) }

    private inline fun call(level: Char, tag: String, msg: String, e: Throwable?, android: () -> Int): Int {
        AppLog.fromLogcat(level, tag, msg, e)
        return try {
            android()
        } catch (_: RuntimeException) {
            0 // JVM unit tests run with unmocked android.util.Log stubs.
        }
    }
}
