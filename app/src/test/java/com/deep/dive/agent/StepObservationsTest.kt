package com.deep.dive.agent

import com.deep.dive.model.InputItem.FunctionCall
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.CompressedScreen
import com.deep.dive.screen.UiNode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StepObservationsTest {
    private val owner = StepObservations(enabled = true)
    private fun screen(text: String = "Results page", blocked: Boolean = false, withNode: Boolean = true): CompressedScreen {
        val nodes = if (withNode) mapOf(1 to UiNode(
            0, listOf(0), "View", text, null, null, null, Bounds(0, 0, 100, 100),
        )) else emptyMap()
        return CompressedScreen(text, nodes, emptyMap(), "com.example", emptyMap(), 200, 200, captureBlocked = blocked)
    }

    private fun note(ref: String, text: String) = buildJsonObject {
        put("ref", ref)
        put("text", text)
    }

    /** The note as the model sends it: a call of its own, next to the turn's action. */
    private fun call(args: JsonObject) = FunctionCall("provider-call", StepNoteModule.NAME, args.toString())
    private val tap = FunctionCall("c", "tap", """{"index":1}""")
    private val finish = FunctionCall("f", "finish", """{"summary":"Done"}""")

    @Test fun acceptedObservationIsBoundToOneActionsNextOrdinaryTurn() {
        val ref = owner.open(7, "tap", screen())!!
        assertTrue(owner.reminder!!.contains(ref))
        assertTrue(owner.reminder!!.contains("${StepNoteModule.NAME} with your next call, never alone"))
        val skipped = call(note(ref, "The results opened."))
        assertNull(owner.accept(listOf(tap)))
        assertNull(owner.accept(listOf(skipped, tap)))

        val next = owner.open(12, "tap", screen())!!
        assertNotEquals(ref, next)
        val seen = call(note(next, "The results opened."))
        assertEquals(12 to "The results opened.", owner.accept(listOf(seen, seen, finish)))
        assertNull(owner.reminder)
        assertNull(owner.accept(listOf(seen, finish)))
    }

    @Test fun conflictingOrMalformedObservationsLeaveTheDirectDetailAlone() {
        val ref = owner.open(1, "tap", screen())!!
        assertNull(owner.accept(listOf(call(note(ref, "Changed.")), call(note(ref, "Unchanged.")), tap)))
        for (bad in listOf("", "   ", "a".repeat(241), "a\nb", "a\u2028b", "a\u202Eb")) {
            val fresh = owner.open(2, "tap", screen())!!
            assertNull(owner.accept(listOf(call(note(fresh, bad)), tap)))
        }
        val fresh = owner.open(3, "tap", screen())!!
        assertNull(owner.accept(listOf(call(buildJsonObject { put("ref", fresh); put("text", 123) }), tap)))
        owner.open(4, "tap", screen())
        assertNull(owner.accept(listOf(call(note(ref, "Stale.")), tap)))
        val extra = owner.open(5, "tap", screen())!!
        assertNull(owner.accept(listOf(call(buildJsonObject { put("ref", extra); put("text", "Opened."); put("index", 1) }), tap)))
        owner.open(6, "tap", screen())
        assertNull(owner.accept(listOf(FunctionCall("c", StepNoteModule.NAME, "{"), tap)))
    }

    @Test fun onlyACallToTheNoteToolIsRead() {
        // The same two fields on another tool, on a connector's tool or nested in a batch are that tool's own arguments.
        for (name in listOf("tap", "finish", "mcp__server__${StepNoteModule.NAME}")) {
            val ref = owner.open(1, "tap", screen())!!
            assertNull(owner.accept(listOf(FunctionCall("c", name, note(ref, "The results opened.").toString()))))
        }
        val ref = owner.open(2, "tap", screen())!!
        val nested = """{"actions":[{"tool":"${StepNoteModule.NAME}","args":${note(ref, "The results opened.")}}]}"""
        assertNull(owner.accept(listOf(FunctionCall("c", "batch", nested))))
    }

    @Test fun onlyAReadableScreenGetsAReference() {
        assertNull(owner.open(1, "untrusted tool name", screen()))
        assertNull(owner.reminder)
        assertNull(StepObservations(enabled = false).open(1, "tap", screen()))
        assertNull(owner.open(2, "tap", screen(blocked = true)))
        val old = owner.open(3, "tap", screen())!!
        owner.refresh(screen("New screen"))
        assertFalse(owner.reminder!!.contains(old))
        assertTrue(owner.reminder!!.contains("Ignore images from earlier screens"))
        assertNull(owner.accept(listOf(call(note(old, "From the discarded screen.")), tap)))
        owner.open(4, "tap", screen())
        owner.refresh(null)
        assertNull(owner.reminder)
        owner.open(5, "tap", screen())
        owner.refresh(screen(blocked = true))
        assertNull(owner.reminder)
        owner.open(6, "tap", screen())
        owner.refresh(screen(withNode = false))
        assertNull(owner.reminder)
    }

    @Test fun helperTransfersOnlyItsUnconsumedMatchingScreenAndRevokesItsReference() {
        val helper = StepObservations(enabled = true, fromHelper = true)
        val atEnd = screen()
        val old = helper.open(19, "tap", atEnd)!!
        assertTrue(helper.transferTo(owner, atEnd))
        assertNull(helper.reminder)
        val fresh = owner.reminder!!.substringAfterLast(' ')
        assertNotEquals(fresh, old)
        assertEquals(19 to "The results opened.", owner.accept(listOf(call(note(fresh, "The results opened.")), finish)))
        helper.open(20, "tap", atEnd)
        assertFalse(helper.transferTo(owner, screen("Other screen")))
        assertNull(owner.reminder)
        assertNull(helper.reminder)
        // A separate capture may have the same tree but different pixels.
        helper.open(20, "tap", atEnd)
        assertFalse(helper.transferTo(owner, screen()))
        val imageOnly = screen(withNode = false)
        helper.open(20, "tap", imageOnly)
        assertFalse(helper.transferTo(owner, imageOnly))

        val previous = owner.open(21, "tap", atEnd)!!
        helper.open(22, "tap", atEnd)
        assertFalse(helper.transferTo(owner, atEnd))
        assertTrue(owner.reminder!!.contains(previous))
        assertNull(helper.reminder)
    }

    @Test fun aNoteSentInAResponseOfItsOwnIsReadOnceAndNoMoreAreAskedFor() {
        val ref = owner.open(1, "tap", screen())!!
        assertEquals(1 to "The results opened.", owner.accept(listOf(call(note(ref, "The results opened.")))))
        assertNull(owner.open(2, "tap", screen()))
        assertNull(owner.reminder)
        // A second one is not read, with the old reference or any other.
        assertNull(owner.accept(listOf(call(note(ref, "Sent alone again.")))))
        assertNull(owner.open(3, "tap", screen()))

        // The same when nothing was asked for, and for an action a helper hands over afterwards.
        val unasked = StepObservations(enabled = true)
        assertNull(unasked.accept(listOf(call(note("made-up", "Nothing was asked.")))))
        assertNull(unasked.open(3, "tap", screen()))
        val helper = StepObservations(enabled = true, fromHelper = true)
        val atEnd = screen()
        helper.open(4, "tap", atEnd)
        assertFalse(helper.transferTo(unasked, atEnd))
        assertNull(unasked.reminder)
    }

    @Test fun aNoteBesideTextIsReadAndTheNextActionIsStillAskedAbout() {
        val ref = owner.open(1, "tap", screen())!!
        val update = "The results opened. I'll tap the first result next."
        assertEquals(1 to "The results opened.", owner.accept(listOf(call(note(ref, "The results opened."))), update))
        val next = owner.open(2, "tap", screen())!!
        assertNotEquals(ref, next)
        // Blank text says nothing to the user: that response held the note alone.
        assertEquals(2 to "The first result opened.", owner.accept(listOf(call(note(next, "The first result opened."))), " \n"))
        assertNull(owner.open(3, "tap", screen()))
    }
}
