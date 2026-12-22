package com.deep.dive.live

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.edit
import com.deep.dive.log.AppLog
import com.deep.dive.log.Log

/**
 * Keeps what the phone plays out of a call. The open mic hears the phone's own speaker, so Gemini took a video's
 * narrator for the user. Echo cancelling is no answer: it works in call mode only, differs by phone and lets speech
 * through. So the media sound is muted while the mic listens, unless it goes to headphones, where the mic can't hear it.
 *
 * The mute is the phone's, not ours: Android keeps it when the app dies. [Phone.owed] remembers it, for [giveBack].
 */
internal class MediaMute(private val phone: Phone) {
    interface Phone {
        /** Media can be heard now: neither muted nor at volume 0. */
        val audible: Boolean

        /** Media plays into headphones. */
        val private: Boolean

        /** The phone is muted because of us. Kept over the end of the process. */
        var owed: Boolean
        fun mute(muted: Boolean)
    }

    private var held = false

    /** Follows the call: [listening] while its mic is open. Sound that was off already stays the user's business. */
    @Synchronized
    fun update(listening: Boolean) {
        val quiet = listening && !phone.private
        if (quiet == held || (quiet && !phone.audible)) return
        if (quiet) {
            // Mute first so a SecurityException (e.g. DND restriction) never persists owed = true without muting.
            phone.mute(true)
            phone.owed = true
        } else {
            release()
        }
        held = quiet
    }

    /** At the app's start: undoes the mute of a call that the process did not live to end. */
    @Synchronized
    fun giveBack() {
        if (held || !phone.owed) return
        try {
            release()
        } catch (e: SecurityException) {
            // Do Not Disturb can forbid it. Still owed, so the next start tries again.
            Log.w("MediaMute", "could not give the media sound back", e)
        }
    }

    private fun release() {
        phone.mute(false)
        phone.owed = false
    }
}

internal class AndroidMediaSound(context: Context) : MediaMute.Phone {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val prefs = context.getSharedPreferences("local_controls", Context.MODE_PRIVATE)

    override val audible: Boolean
        get() = !audio.isVolumeFixed && !audio.isStreamMute(AudioManager.STREAM_MUSIC) && audio.getStreamVolume(AudioManager.STREAM_MUSIC) > 0

    override val private: Boolean
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            audio.getAudioDevicesForAttributes(MEDIA).let { to -> to.isNotEmpty() && to.all { it.type in HEADPHONES } }
        } else {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in HEADPHONES }
        }

    override var owed: Boolean
        get() = prefs.getBoolean(OWED, false)
        // Async apply avoids synchronous disk fsync on Main (headphone callback) or the Live controller dispatcher.
        set(value) = prefs.edit(commit = false) { putBoolean(OWED, value) }

    override fun mute(muted: Boolean) {
        AppLog.i("audio") { if (muted) "muting the phone's media sound, so that the call does not hear it" else "the phone's media sound is back" }
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
    }

    private companion object {
        const val OWED = "live_media_muted"
        val MEDIA: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()

        /** A2DP may also be a loudspeaker in the room; Android does not tell which, and earbuds are far more common. */
        val HEADPHONES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_HEARING_AID,
        )
    }
}
