package com.deep.dive.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Thread-safe mailbox for mid-task user instructions. */
class SteeringQueue {
    private val queue = ArrayList<String>()
    private var closed = false
    private val changed = MutableStateFlow(false)

    @Synchronized fun post(text: String): Boolean {
        if (closed) return false
        queue.add(text)
        changed.value = true
        return true
    }

    @Synchronized fun drain(): List<String> = queue.toList().also {
        queue.clear()
        changed.value = false
    }

    /** A finish and an explicit send race here: either the run continues with the text or the sender keeps it. */
    @Synchronized fun closeIfEmpty(): Boolean {
        if (queue.isNotEmpty()) return false
        closed = true
        return true
    }

    @Synchronized fun close() { closed = true }

    /** Only for inference and waiting on a prompt. Never wrap dispatched actions.
     * A real Stop or a request failure still propagates to the caller. */
    internal suspend fun <T : Any> whileCurrent(block: suspend () -> T): T? = coroutineScope {
        if (pending()) return@coroutineScope null
        val request = async { block() }
        val listener = launch {
            changed.first { it }
            request.cancel(Superseded())
        }
        try {
            request.await()
        } catch (_: Superseded) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            listener.cancel()
        }
    }

    private class Superseded : CancellationException("New task instruction")

    /** Whether an instruction is waiting (it stays queued). */
    @Synchronized fun pending(): Boolean = queue.isNotEmpty()
}
