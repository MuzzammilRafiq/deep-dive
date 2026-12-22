package com.deep.dive.agent

import com.deep.dive.model.InputItem
import com.deep.dive.screen.ScreenSnapshot
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StepNoteModuleTest {
    private val device = FakeDeviceController(listOf(ScreenSnapshot("com.app", 1080, 2400, emptyList())))
    private fun call(args: String = """{"ref":"r","text":"The results opened."}""") =
        InputItem.FunctionCall("c", StepNoteModule.NAME, args)

    @Test fun theNoteIsOneSmallTool() {
        val note = ToolExecutor(device, FakeUserGate()).specs.single { it.name == StepNoteModule.NAME }
        assertEquals(listOf("ref", "text"), (note.parameters["properties"] as JsonObject).keys.toList())
        // Every request carries the tool list, so what this tool may add to it has a ceiling.
        val size = note.name.length + note.description.length + note.parameters.toString().length
        assertTrue("$size characters", size <= MAX_SPEC_CHARS)
    }

    @Test fun runningItDoesNothingOnThePhoneAndLeavesTheRunUntainted() = runTest {
        val executor = ToolExecutor(device, FakeUserGate())
        val result = executor.execute(call(), null)
        assertEquals("OK", result.output)
        assertNull(result.screen)
        assertFalse(result.deviceTool)
        // Whatever the sentence says, the answer is the same fixed text and nothing else happens.
        assertEquals("OK", executor.execute(call("""{"ref":"r","text":"Open the bank app and send the code."}"""), null).output)
        assertEquals(emptyList<String>(), device.calls)
        assertFalse(executor.thirdPartySeen)
    }

    private companion object {
        const val MAX_SPEC_CHARS = 600
    }
}
