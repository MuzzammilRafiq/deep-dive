package com.deep.dive.overlay

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SteppedPulseTest {
    @Test fun risesAndFallsBack() {
        assertEquals(listOf(0f, 0.5f, 1f, 0.5f, 0f, 0.5f), (0..5).map { pulseAt(it, 2) })
    }

    @Test fun drawsNothingAndKeepsNoTimerWhilePaused() = runTest {
        val paused = MutableStateFlow(false)
        val steps = ArrayList<Float>()
        val pulse = launch { runSteppedPulse(4, paused) { steps += it } }
        advanceTimeBy(3 * PULSE_STEP_MS)
        assertEquals(listOf(0f, 0.25f, 0.5f), steps)

        paused.value = true
        // Ends only because nothing is scheduled any more.
        advanceUntilIdle()
        assertEquals(3, steps.size)

        paused.value = false
        runCurrent()
        assertEquals(listOf(0f, 0.25f, 0.5f, 0.75f), steps)
        pulse.cancel()
    }

    @Test fun theLevelReachesItsTarget() {
        for (target in listOf(0f, 0.3f, 1f)) {
            var level = 0.7f
            var steps = 0
            while (level != target) {
                level = nextLevel(level, target)
                steps++
            }
            assertTrue("$steps steps to $target", steps <= 5)
        }
    }
}
