package com.phoneuse.voice

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Created only by the native set_alarm operation. An untrusted summary alone cannot enable voice. */
class AlarmTicket internal constructor(val summary: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AlarmTicket> {
        private val generation = AtomicLong()
        fun interrupt() { generation.incrementAndGet() }
    }

    private val original = generation.get()
    private val started = AtomicBoolean()
    private val answered = AtomicBoolean()
    internal fun current() = generation.get() == original
    internal fun disable() { answered.set(true); started.set(true) }
    internal fun begin() = current() && started.compareAndSet(false, true)
    internal fun decide(text: String?, language: String): Boolean? {
        if (!started.get() || !current() || !answered.compareAndSet(false, true)) return null
        val words = text?.trim()?.lowercase() ?: return null
        return when (language to words) {
            "ko" to "알람 승인", "en" to "approve alarm" -> true
            "ko" to "취소", "en" to "cancel" -> false
            else -> null
        }
    }
}
