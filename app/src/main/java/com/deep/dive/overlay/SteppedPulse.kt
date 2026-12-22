package com.deep.dive.overlay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.MotionDurationScale
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * The overlays pulse in steps (~15 Hz) instead of with an infinite transition: one that asks for every frame keeps
 * the panel at 120 Hz over whatever app is in front, for as long as a task runs.
 */
internal const val PULSE_STEP_MS = 66L

private val NEVER: StateFlow<Boolean> = MutableStateFlow(false)

/** Step [step] of a pulse that rises from 0 to 1 in [halfSteps] steps and falls back in as many. */
internal fun pulseAt(step: Int, halfSteps: Int): Float {
    val at = step % (halfSteps * 2)
    return (if (at <= halfSteps) at else halfSteps * 2 - at).toFloat() / halfSteps
}

/**
 * Pulses until cancelled, and sleeps without a timer while [paused]. Stopping the overlay's lifecycle is not enough
 * for that: it stops Compose's frame clock, never a delay.
 */
internal suspend fun runSteppedPulse(halfSteps: Int, paused: StateFlow<Boolean>, onStep: (Float) -> Unit) {
    var step = 0
    while (true) {
        if (paused.value) paused.first { !it }
        onStep(pulseAt(step, halfSteps))
        step = (step + 1) % (halfSteps * 2)
        delay(PULSE_STEP_MS)
    }
}

/** A pulse between 0 and 1 to read while drawing; [rest] when not [running], or when the user turned animations off. */
@Composable
internal fun rememberSteppedPulse(
    running: Boolean,
    halfSteps: Int,
    rest: Float,
    paused: StateFlow<Boolean> = NEVER,
): FloatState {
    val value = remember { mutableFloatStateOf(rest) }
    LaunchedEffect(running, halfSteps, paused) {
        if (!running || coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
            value.floatValue = rest
        } else {
            runSteppedPulse(halfSteps, paused) { value.floatValue = it }
        }
    }
    return value
}

/** The next shown level on the way from [current] to [target]: most of the way, and all of it once it is close. */
internal fun nextLevel(current: Float, target: Float): Float {
    val next = current + (target - current) * 0.6f
    return if (abs(target - next) < 0.02f) target else next
}
