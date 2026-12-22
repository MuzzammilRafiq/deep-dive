package com.deep.dive.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuBreakerTest {
    private var now = 1_000L
    private val breaker = GpuBreaker({ now }, maxFailures = 3, firstPauseMs = 100, maxPauseMs = 300)

    @Test fun aFewFailuresInARowSwitchItOffAndASuccessStartsOver() {
        assertFalse(breaker.failure())
        assertFalse(breaker.failure())
        breaker.success()
        assertFalse(breaker.failure())
        assertFalse(breaker.failure())
        assertFalse(breaker.open)
        assertTrue(breaker.failure())
        assertTrue(breaker.open)
    }

    @Test fun oneTimeoutPausesItButNotForGood() {
        assertTrue(breaker.trip())
        assertTrue(breaker.open)
        now += 99
        assertTrue(breaker.open)
        now += 1
        assertFalse(breaker.open)
    }

    @Test fun theFirstFailureAfterAPauseSwitchesItOffForLonger() {
        breaker.trip()
        now += 100
        assertTrue(breaker.failure())
        now += 199
        assertTrue(breaker.open)
        now += 1
        assertFalse(breaker.open)
        // Doubled again, up to the longest pause.
        breaker.failure()
        now += 299
        assertTrue(breaker.open)
        now += 1
        assertFalse(breaker.open)
    }

    @Test fun aSuccessAfterAPauseForgetsTheFailures() {
        breaker.trip()
        now += 100
        breaker.success()
        assertFalse(breaker.failure())
        assertFalse(breaker.failure())
        assertTrue(breaker.failure())
        now += 100
        assertFalse(breaker.open)
    }

    @Test fun aLateFailureDoesNotLengthenThePauseItIsIn() {
        breaker.trip()
        assertFalse(breaker.trip())
        assertFalse(breaker.failure())
        now += 100
        assertFalse(breaker.open)
    }
}
