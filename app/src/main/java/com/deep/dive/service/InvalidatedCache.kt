package com.deep.dive.service

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A value that is slow to [load] and stays right until [invalidate], or for [maxAgeMs]. Callers that come while it loads
 * wait for that load instead of starting their own.
 */
internal class InvalidatedCache<T : Any>(
    private val clock: () -> Long,
    private val maxAgeMs: () -> Long,
    private val load: suspend () -> T,
) {
    private class Held<T>(val value: T, val generation: Int, val at: Long)

    private val generation = AtomicInteger()
    private val loading = Mutex()

    @Volatile private var held: Held<T>? = null

    fun invalidate() {
        generation.incrementAndGet()
        held = null
    }

    suspend fun get(): T = fresh() ?: loading.withLock {
        fresh() ?: run {
            // Taken before loading: a change in the meantime leaves this value stale from the start.
            val started = generation.get()
            load().also { held = Held(it, started, clock()) }
        }
    }

    private fun fresh(): T? =
        held?.takeIf { it.generation == generation.get() && clock() - it.at < maxAgeMs() }?.value
}
