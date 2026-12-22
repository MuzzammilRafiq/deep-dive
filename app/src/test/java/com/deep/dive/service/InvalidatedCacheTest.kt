package com.deep.dive.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InvalidatedCacheTest {
    private var now = 0L
    private var maxAge = Long.MAX_VALUE
    private var loads = 0
    private var gate: CompletableDeferred<Unit>? = null
    private val cache = InvalidatedCache({ now }, { maxAge }) {
        val n = ++loads
        gate?.await()
        "list $n"
    }

    @Test fun keepsTheValueUntilItIsInvalidated() = runTest {
        assertEquals("list 1", cache.get())
        now += 24 * 60 * 60_000L
        assertEquals("list 1", cache.get())
        cache.invalidate()
        assertEquals("list 2", cache.get())
    }

    @Test fun loadsAgainOnceTooOld() = runTest {
        maxAge = 60
        cache.get()
        now = 59
        assertEquals("list 1", cache.get())
        now = 60
        assertEquals("list 2", cache.get())
    }

    @Test fun callersDuringALoadShareIt() = runTest {
        gate = CompletableDeferred()
        val first = async { cache.get() }
        val second = async { cache.get() }
        runCurrent()
        gate!!.complete(Unit)
        assertEquals("list 1", first.await())
        assertEquals("list 1", second.await())
        assertEquals(1, loads)
    }

    @Test fun aChangeDuringALoadIsNotLost() = runTest {
        gate = CompletableDeferred()
        val first = async { cache.get() }
        runCurrent()
        cache.invalidate()
        gate!!.complete(Unit)
        first.await()
        assertEquals("list 2", cache.get())
    }

    @Test fun aCancelledLoadLeavesTheNextCallerToLoad() = runTest {
        gate = CompletableDeferred()
        val first = async { cache.get() }
        runCurrent()
        first.cancelAndJoin()
        gate = null
        assertEquals("list 2", cache.get())
    }
}
