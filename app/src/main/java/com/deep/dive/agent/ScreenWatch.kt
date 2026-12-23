package com.deep.dive.agent

/**
 * How a quick settle ended ([how], for the step timing log) and how many more ms the full settle could have
 * waited ([remainingMs]). Within that window a late change of the screen restarts the model call.
 */
data class QuickSettle(val how: String, val remainingMs: Long)

/**
 * The screen the model was just shown ([hash] of its text) and for how much longer ([windowMs]) the screen may
 * still change because of the last action. While it holds, the loop compares the live screen with [hash]: on a
 * change the model call is cancelled and sent again with the new screen. So the model starts thinking as soon as
 * the screen looks settled, and still never acts on a screen older than a full settle would have given it.
 *
 * [print] is the shown screen's [ScreenJournal.treeFingerprint] (digits left out) for ordinary steps.
 * During a list lookup, [listReading] retains numeric results and ignores separate playback controls.
 * Null compares [hash] alone.
 */
data class ScreenWatch(
    val hash: Int, val windowMs: Long, val print: Int? = null, val revision: Long = 0L,
    val view: View = View.MARKED,
) {
    /** A refresh must respect an explicit clean screenshot or text-only read. */
    enum class View { MARKED, PLAIN, TEXT }
}

/** Whether steps start the model before the screen has fully settled (a debug broadcast can switch it off to compare). */
object Speculation {
    @Volatile
    var enabled: Boolean = true

    /** Live screen checks while the model thinks, at most this often (fallback when device lacks event wakeup). */
    const val POLL_MS = 120L

    /** Short coalesce pause after an event-driven wakeup so burst layout updates settle before reading the tree. */
    const val EVENT_COALESCE_MS = 35L

    /** A plain read can reach the settle cap with a spinner still visible. */
    const val LOADING_WINDOW_MS = 3_500L

    /** Backstop for animation events suppressed by the accessibility service. */
    const val LOADING_POLL_MS = 350L

    /** After this many restarts, let the next inference finish. */
    const val MAX_RESTARTS = 2
}
