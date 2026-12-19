package com.phoneuse.log

import android.util.Log as AndroidLog

/** android.util.Log with the same calls, which also writes to the verbose log ([AppLog]). Use it in place of the platform's. */
object Log {
    fun v(tag: String, msg: String): Int = AndroidLog.v(tag, msg).also { AppLog.fromLogcat('V', tag, msg, null) }
    fun d(tag: String, msg: String): Int = AndroidLog.d(tag, msg).also { AppLog.fromLogcat('D', tag, msg, null) }
    fun i(tag: String, msg: String): Int = AndroidLog.i(tag, msg).also { AppLog.fromLogcat('I', tag, msg, null) }

    fun w(tag: String, msg: String, e: Throwable? = null): Int {
        AppLog.fromLogcat('W', tag, msg, e)
        return if (e == null) AndroidLog.w(tag, msg) else AndroidLog.w(tag, msg, e)
    }

    fun e(tag: String, msg: String, e: Throwable? = null): Int {
        AppLog.fromLogcat('E', tag, msg, e)
        return if (e == null) AndroidLog.e(tag, msg) else AndroidLog.e(tag, msg, e)
    }
}
