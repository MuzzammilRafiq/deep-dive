package com.deep.dive.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaMuteTest {
    private class FakePhone(var volume: Int = 5, override var private: Boolean = false, override var owed: Boolean = false) : MediaMute.Phone {
        var muted = false
        var changes = 0
        override val audible get() = !muted && volume > 0
        override fun mute(muted: Boolean) {
            this.muted = muted
            changes++
        }
    }

    @Test fun mediaIsSilentOnlyWhileTheMicListens() {
        val phone = FakePhone()
        val mute = MediaMute(phone)
        mute.update(listening = true)
        mute.update(listening = true)
        assertTrue(phone.muted && phone.owed)
        assertEquals(1, phone.changes)
        mute.update(listening = false) // The user muted the mic, or the call ended.
        assertFalse(phone.muted || phone.owed)
        mute.update(listening = true)
        assertTrue(phone.muted)
    }

    @Test fun headphonesKeepTheirSoundAndUnpluggingThemMutesTheSpeaker() {
        val phone = FakePhone(private = true)
        val mute = MediaMute(phone)
        mute.update(listening = true)
        assertEquals(0, phone.changes)
        phone.private = false
        mute.update(listening = true)
        assertTrue(phone.muted)
        phone.private = true
        mute.update(listening = true)
        assertFalse(phone.muted)
    }

    @Test fun soundTheUserHadOffStaysOffAfterTheCall() {
        for (phone in listOf(FakePhone().apply { muted = true }, FakePhone(volume = 0))) {
            val before = phone.muted
            val mute = MediaMute(phone)
            mute.update(listening = true)
            mute.update(listening = false)
            assertEquals(0, phone.changes)
            assertEquals(before, phone.muted)
            assertFalse(phone.owed)
        }
    }

    @Test fun theNextStartUndoesTheMuteOfACallTheAppDiedIn() {
        val phone = FakePhone()
        MediaMute(phone).update(listening = true)
        MediaMute(phone).giveBack()
        assertFalse(phone.muted || phone.owed)
        MediaMute(phone).giveBack()
        assertEquals(2, phone.changes)
    }

    @Test fun startingTheAppDoesNotUndoTheMuteOfARunningCall() {
        val phone = FakePhone()
        val mute = MediaMute(phone)
        mute.update(listening = true)
        mute.giveBack()
        assertTrue(phone.muted)
    }
}
