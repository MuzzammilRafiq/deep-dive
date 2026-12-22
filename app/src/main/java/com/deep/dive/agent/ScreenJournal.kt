package com.deep.dive.agent

import com.deep.dive.screen.CompressedScreen

/**
 * Where the run has been. Only the newest screen is sent in full, so without this a step cannot tell that it has
 * seen a screen before. An older screen keeps a one-line [digest] instead of vanishing, and a screen that looks
 * like an earlier one says so ([revisit]).
 *
 * One rule: a loop. The same step taken on the same screen, landing on the same screen, gets named the second time
 * ([revisit]); after two such rounds the step is not run again ([loopRefusal]). Opening different items of one
 * list, or leaving a screen the same way from different places, is never a loop: the step or the screen differs.
 *
 * Screens are compared without digits, so a live price or clock does not make a revisited screen look new.
 */
class ScreenJournal {
    /** [screen] ignores digits (a revisit); [exact] and [from] keep them, so a counter going up is never a loop. */
    private class Visit(val screen: Int, val step: Int, val action: String, val exact: Int, val from: Int?)

    private val visits = ArrayList<Visit>()

    /**
     * Records that [action] at [step] led to [screen]. Returns a note when that screen was seen before, naming
     * the earlier steps and actions; null for a new screen.
     */
    fun revisit(step: Int, action: String, screen: CompressedScreen, from: CompressedScreen? = null): String? {
        val print = fingerprint(screen)
        val exact = exactPrint(screen)
        val fromPrint = from?.let(::exactPrint)
        val before = visits.filter { it.screen == print }
        val same = if (fromPrint == null) emptyList() else visits.filter { it.from == fromPrint && it.action == action && it.exact == exact }
        visits += Visit(print, step, action, exact, fromPrint)
        if (before.isEmpty()) return null
        val shown = before.takeLast(MAX_NAMED).joinToString(", ") { "step ${it.step} (${it.action})" }
        val more = if (before.size > MAX_NAMED) " and ${before.size - MAX_NAMED} more" else ""
        val seen = "Seen before: this screen looks the same as after $shown$more (${before.size + 1} visits)."
        // A -> B -> A -> B again, even when the agent used a different button or batch.
        // Don't block a user who deliberately switches tabs. Give the planner a chance to stay on B.
        if (same.isEmpty() && fromPrint != null && fromPrint != exact) {
            val last = visits.takeLast(3)
            if (last.size == 3 && last[0].from == fromPrint && last[0].exact == exact &&
                last[1].from == exact && last[1].exact == fromPrint) {
                return "$seen\nRepeated round trip: you reopened this exact screen by another route. " +
                    "Use the information here. If the recipient is unclear, ask_user rather than reopening the conversation."
            }
        }
        if (same.isEmpty()) return seen
        return "$seen\nLoop: step ${same.last().step} did the same thing on the same screen and ended here too. " +
            "Doing it again will not get further. Decide from this screen, try a different way (for example swipe " +
            "instead of tapping a page indicator), or ask_user if you cannot tell what is right."
    }

    /**
     * The result to give instead of running [action] on [from]: non-null once that step, taken on this same screen,
     * has twice ended on the same screen. Running it a third time only goes round again.
     */
    fun loopRefusal(action: String, from: CompressedScreen?): String? {
        val fromPrint = from?.let(::exactPrint) ?: return null
        val same = visits.filter { it.from == fromPrint && it.action == action }
        if (same.size < LOOP_ROUNDS) return null
        // Check the recent suffix so one earlier distinct outcome never permanently disables loop refusal.
        val recent = same.takeLast(LOOP_ROUNDS)
        if (recent.map { it.exact }.distinct().size != 1) return null
        return "NOT RUN: loop. $action was already done ${recent.size} times on this same screen " +
            "(steps ${recent.joinToString(", ") { it.step.toString() }}) and each time led to the same screen. " +
            "Do not repeat it. Use what this screen shows, take a genuinely different action, ask_user, " +
            "or finish and say what is left."
    }

    companion object {
        private const val MAX_NAMED = 4
        /** Identical rounds (same step, same screen before and after) after which the step is refused. */
        private const val LOOP_ROUNDS = 2
        private const val DIGEST_LABELS = 12
        private const val DIGEST_CHARS = 480

        /** The screen as it is, digits included: what a step changed, however small. */
        fun exactPrint(screen: CompressedScreen): Int =
            31 * (screen.packageName + "\n" + screen.text).hashCode() + frameHash(screen)

        fun fingerprint(screen: CompressedScreen): Int =
            31 * treeFingerprint(screen) + frameHash(screen)

        private fun frameHash(screen: CompressedScreen): Int =
            31 * (31 * screen.displayWidth + screen.displayHeight) + (screen.visualHash?.hashCode() ?: -1)

        /** Speculation polls only accessibility, so compare tree to tree there. */
        fun treeFingerprint(screen: CompressedScreen): Int {
            var h = 0
            val pkg = screen.packageName ?: "null"
            for (i in pkg.indices) h = 31 * h + pkg[i].code
            h = 31 * h + '\n'.code
            val text = screen.text
            for (i in text.indices) {
                val c = text[i]
                if (c !in '0'..'9') h = 31 * h + c.code
            }
            return h
        }

        /** [output] (a tool result) with [note] just before its screen tree, or at the end when it has none. */
        fun withNote(output: String, note: String): String {
            val at = output.lastIndexOf(SCREEN_HEADER)
            return if (at < 0) "$output\n$note" else output.substring(0, at) + note + "\n\n" + output.substring(at)
        }

        private const val SCREEN_HEADER = "# Screen"

        private val link = Regex("""(?i)https?://|[?&]\w+=|%[0-9a-f]{2}%[0-9a-f]{2}""")
        private val quantity = Regex("""\p{Sc}\s*\d|\d[.,]\d|\d\s*[%\p{Sc}]""")

        /** Keep result text ahead of repeated toolbars, then put the selected labels back in reading order.
         * Only use labels already shown to the model, never the unabridged risk-gate text. */
        fun digest(screen: CompressedScreen): String {
            val list = screen.mainList()
            val candidates = screen.labels.entries.filter { (index, label) ->
                val node = screen.elements[index]
                !screen.captureBlocked && label.isNotBlank() && node?.password != true && node?.editable != true
            }.distinctBy { it.value }.groupBy { (index, label) ->
                val node = screen.elements[index]
                val row = node != null && list?.contains(index, node) == true
                // Long tracking links and toolbars used to crowd out the values beside result titles.
                when {
                    link.containsMatchIn(label) -> -1
                    else -> (if (row) 3 else 0) + (if (label.length >= 16) 1 else 0) +
                        (if (quantity.containsMatchIn(label)) 2 else 0)
                }
            }.toSortedMap(reverseOrder())
            var remaining = DIGEST_CHARS
            val chosen = sortedMapOf<Int, String>()
            for ((index, text) in candidates.values.flatten()) {
                if (chosen.size == DIGEST_LABELS) break
                if (text.length > remaining) continue
                chosen[index] = text
                remaining -= text.length + 3
            }
            val labels = chosen.values.joinToString(" | ")
            return "[earlier screen: ${screen.packageName} · $labels]"
        }
    }
}
