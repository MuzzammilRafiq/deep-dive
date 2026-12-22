package com.deep.dive.live

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import com.deep.dive.log.AppLog
import com.deep.dive.log.Log
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The call's microphone and, with [playAudio], its speaker. Without it (the default) replies are read on screen: only
 * the mic opens, it never closes by itself, and the phone's audio mode, focus and route are left alone.
 *
 * Either way other apps' sound is muted while the mic listens ([MediaMute]), or Gemini would take it for the user.
 *
 * With [playAudio] it is half duplex: while Gemini's voice plays, and [ECHO_TAIL_MS] after, the mic is
 * closed, or the phone's speaker feeds it back and Gemini interrupts itself. [flushPlayback] opens it at once.
 *
 * When the mic closes (or is muted) the callback gets a second of silence at level 0 and then nothing, so that Gemini
 * hears the user's last sentence end.
 */
class LiveAudioEngine(
    private val context: Context,
    private val playAudio: Boolean = false,
) : LiveAudioIO {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val media = MediaMute(AndroidMediaSound(context))
    private val lock = Any()
    @Volatile private var session: Session? = null // Written under lock.
    @Volatile private var muted = false

    /** Throws [IllegalStateException] with a message for the user when the microphone or speaker can't be opened. */
    override fun start(onMicPcm16k: (pcm: ByteArray, level: Float) -> Unit) = start(onMicPcm16k) {}

    override fun start(onMicPcm16k: (pcm: ByteArray, level: Float) -> Unit, onAudioError: (String) -> Unit) = synchronized(lock) {
        stop()
        val created = Session(onMicPcm16k, onAudioError)
        try {
            created.open()
        } catch (e: Exception) {
            created.close()
            Log.w(TAG, "opening the call's audio failed", e)
            throw e as? IllegalStateException ?: IllegalStateException("Couldn't open the microphone for the call.", e)
        }
        session = created
        AppLog.d("audio") { "the mic is open, muted=$muted, plays the voice: $playAudio" }
    }

    override fun playPcm24k(pcm24kMono: ByteArray) {
        if (playAudio) session?.play(pcm24kMono)
    }

    override fun flushPlayback() {
        session?.flush()
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        session?.muteMedia()
    }

    override val isSpeaking: Boolean get() = remainingPlaybackMs > 0
    override val speakerLevel: Float get() = session?.level() ?: 0f
    override val remainingPlaybackMs: Long get() = session?.remainingMs() ?: 0L

    override fun stop() = synchronized(lock) {
        if (session != null) AppLog.d("audio") { "closing the mic" }
        session?.close()
        session = null
    }

    private class Chunk(val pcm: ByteArray, val generation: Int)

    /** One start-to-stop stretch. Its threads release the recorder and the track themselves, as they leave. */
    private inner class Session(
        private val onMic: (ByteArray, Float) -> Unit,
        private val onAudioError: (String) -> Unit,
    ) {
        @Volatile private var running = true
        @Volatile private var record: AudioRecord? = null
        private var track: AudioTrack? = null
        private var micThread: Thread? = null
        private var speakerThread: Thread? = null
        private var focus: AudioFocusRequest? = null
        private var deviceCallback: AudioDeviceCallback? = null

        /** Headphones put on or taken off mid-call. */
        private val mediaRoute = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = muteMedia()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = muteMedia()
        }
        @Suppress("DEPRECATION")
        private val speakerphoneBefore = quietly("speakerphone state") { audio.isSpeakerphoneOn } ?: false

        private val queue = LinkedBlockingQueue<Chunk>(MAX_PLAYBACK_CHUNKS)
        private val playback = Any()
        private val micLock = Any()
        private val trackLock = Any()
        // Guarded by playback. A flush starts a new generation, so the writer drops what it still holds of the old one.
        private var generation = 0
        private var queuedBytes = 0L
        private var playsUntil = 0L
        private var micClosedUntil = 0L
        private var writtenLevel = 0f

        fun open() {
            if (playAudio) takeAudio()
            val mic = openMic()
            record = mic
            val speaker = if (playAudio) openSpeaker() else null
            track = speaker
            speaker?.play()
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Another app is using the microphone." }
            if (speaker != null) speakerThread = thread(name = "vd-live-speaker", isDaemon = true) { writeLoop(speaker) }
            muteMedia() // Before the first sound is read.
            quietly("watching for headphones") { audio.registerAudioDeviceCallback(mediaRoute, Handler(Looper.getMainLooper())) }
            micThread = thread(name = "vd-live-mic", isDaemon = true) { readLoop(mic) }
        }

        fun muteMedia() {
            quietly("muting the media sound") { media.update(listening = running && !muted) }
        }

        fun close() {
            running = false
            quietly("unwatching headphones") { audio.unregisterAudioDeviceCallback(mediaRoute) }
            muteMedia()
            synchronized(playback) { resetPlayback() }
            // Stopping also ends a blocking read or write. Guard with micLock so readLoop cannot release first.
            synchronized(micLock) {
                val rec = record
                if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED &&
                    rec.recordingState == AudioRecord.RECORDSTATE_RECORDING
                ) {
                    quietly("stopping the mic") { rec.stop() }
                }
            }
            synchronized(trackLock) {
                quietly("stopping the speaker") {
                    track?.pause()
                    track?.flush()
                }
            }
            val mt = micThread
            val st = speakerThread
            if (mt != null) mt.interrupt() else synchronized(micLock) { quietly("releasing the mic") { record?.release(); record = null } }
            if (st != null) st.interrupt() else synchronized(trackLock) { quietly("releasing the speaker") { track?.release(); track = null } }
            // Wait briefly so AudioRecord/AudioTrack release before a rapid reconnect tries to re-acquire the mic.
            if (mt != null && mt !== Thread.currentThread()) runCatching { mt.join(CLOSE_JOIN_MS) }
            if (st != null && st !== Thread.currentThread()) runCatching { st.join(CLOSE_JOIN_MS) }
            if (playAudio) giveAudioBack()
        }

        // ---- microphone --------------------------------------------------------------------------

        @SuppressLint("MissingPermission") // Asked for before the call; without it the recorder isn't initialized.
        private fun openMic(): AudioRecord {
            val minimum = AudioRecord.getMinBufferSize(MIC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val mic = AudioRecord(
                // The communication source cancels the speaker's echo; with nothing playing, the plain one is cleaner.
                if (playAudio) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MIC_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minimum, MIC_CHUNK_BYTES * 8),
            )
            if (mic.state != AudioRecord.STATE_INITIALIZED) {
                mic.release()
                error("Couldn't open the microphone. Allow microphone access and try again.")
            }
            return mic
        }

        private fun attachEffects(mic: AudioRecord): List<AudioEffect> = if (!playAudio) {
            emptyList()
        } else {
            listOfNotNull(
                effect("echo canceler") { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(mic.audioSessionId) else null },
                effect("noise suppressor") { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(mic.audioSessionId) else null },
            )
        }

        private fun readLoop(initialMic: AudioRecord) {
            quietly("raising the mic thread's priority") { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            var mic = initialMic
            var effects = attachEffects(mic)
            val buffer = ByteArray(MIC_CHUNK_BYTES)
            val zeroChunk = ByteArray(MIC_CHUNK_BYTES)
            var silenceLeft = 0
            var failures = 0
            var recovered = false
            var fatalError = false
            try {
                while (running) {
                    val read = mic.read(buffer, 0, buffer.size)
                    if (!running) break
                    if (read <= 0) {
                        val dead = read == AudioRecord.ERROR_DEAD_OBJECT || read == AudioRecord.ERROR_INVALID_OPERATION
                        if (dead || ++failures >= MAX_MIC_FAILURES) {
                            if (!recovered && running) {
                                recovered = true
                                failures = 0
                                Log.w(TAG, "the mic stopped delivering audio ($read); trying to reopen once")
                                effects.forEach { quietly("releasing an audio effect") { it.release() } }
                                effects = emptyList()
                                synchronized(micLock) {
                                    quietly("releasing the mic") { mic.release() }
                                    if (record === mic) record = null
                                }
                                Thread.sleep(250)
                                if (!running) break
                                val reopened = quietly("reopening the mic") {
                                    openMic().also {
                                        it.startRecording()
                                        check(it.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                                    }
                                }
                                if (reopened != null) {
                                    val accepted = synchronized(micLock) {
                                        if (!running) {
                                            quietly("releasing the mic") { reopened.release() }
                                            false
                                        } else {
                                            mic = reopened
                                            record = reopened
                                            true
                                        }
                                    }
                                    if (!accepted) break
                                    effects = attachEffects(reopened)
                                    continue
                                }
                            }
                            Log.w(TAG, "the mic stopped delivering audio permanently ($read)")
                            fatalError = true
                            break
                        }
                        Thread.sleep(20)
                        continue
                    }
                    failures = 0
                    if (muted || (playAudio && micClosed())) {
                        if (silenceLeft > 0) {
                            silenceLeft -= read
                            onMic(if (read == zeroChunk.size) zeroChunk else ByteArray(read), 0f)
                        }
                    } else {
                        silenceLeft = SILENCE_TAIL_BYTES
                        // onMic consumes the PCM buffer synchronously, so reuse buffer when a full chunk was read.
                        val pcm = if (read == buffer.size) buffer else buffer.copyOf(read)
                        onMic(pcm, pcm16Level(pcm, 0, read))
                    }
                }
            } catch (_: InterruptedException) {
                // Stopped.
            } finally {
                effects.forEach { quietly("releasing an audio effect") { it.release() } }
                synchronized(micLock) {
                    quietly("releasing the mic") { mic.release() }
                    if (record === mic) record = null
                }
                if (fatalError && running) {
                    running = false
                    muteMedia()
                    onAudioError("The microphone stopped delivering audio. Tap Retry to reconnect.")
                }
            }
        }

        private fun effect(name: String, create: () -> AudioEffect?): AudioEffect? =
            quietly("the $name") { create()?.also { it.enabled = true } }

        private fun micClosed(): Boolean = synchronized(playback) {
            val now = SystemClock.elapsedRealtime()
            if (remainingMs() > 0) micClosedUntil = now + ECHO_TAIL_MS
            now < micClosedUntil
        }

        // ---- speaker -----------------------------------------------------------------------------

        private fun openSpeaker(): AudioTrack {
            val minimum = AudioTrack.getMinBufferSize(SPEAKER_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val speaker = AudioTrack.Builder()
                .setAudioAttributes(VOICE)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SPEAKER_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(max(minimum, SPEAKER_SLICE_BYTES * 10))
                .build()
            if (speaker.state != AudioTrack.STATE_INITIALIZED) {
                speaker.release()
                error("Couldn't open the speaker for the call.")
            }
            // By default a track waits for a full buffer, so a reply shorter than that would never be heard.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                quietly("the speaker's start threshold") { speaker.setStartThresholdInFrames(SPEAKER_RATE / 25) }
            }
            return speaker
        }

        fun play(pcm: ByteArray) {
            val whole = if (pcm.size % 2 == 0) pcm else pcm.copyOf(pcm.size - 1)
            if (whole.isEmpty()) return
            synchronized(playback) {
                if (!running) return
                val now = SystemClock.elapsedRealtime()
                val startsAt = if (playsUntil > now) playsUntil else now + OUTPUT_LATENCY_MS
                playsUntil = startsAt + playMs(whole.size.toLong())
                val chunk = Chunk(whole, generation)
                while (!queue.offer(chunk)) {
                    val dropped = queue.poll() ?: break
                    if (dropped.generation == generation) queuedBytes = (queuedBytes - dropped.pcm.size).coerceAtLeast(0L)
                }
                queuedBytes += whole.size
            }
        }

        fun flush() {
            synchronized(playback) {
                if (!running) return
                resetPlayback()
            }
            synchronized(trackLock) {
                if (!running) return
                quietly("flushing the speaker") {
                    track?.pause()
                    track?.flush()
                    track?.play()
                }
            }
        }

        private fun resetPlayback() {
            generation++
            queue.clear()
            queuedBytes = 0
            playsUntil = 0
            micClosedUntil = 0
            writtenLevel = 0f
        }

        /** By the clock, or by what's still queued if the speaker stalled (a route change) and fell behind it. */
        fun remainingMs(): Long = synchronized(playback) {
            max(playsUntil - SystemClock.elapsedRealtime(), playMs(queuedBytes)).coerceAtLeast(0)
        }

        fun level(): Float = synchronized(playback) { if (remainingMs() > 0) writtenLevel else 0f }

        private fun writeLoop(speaker: AudioTrack) {
            quietly("raising the speaker thread's priority") { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            try {
                while (running) write(speaker, queue.take())
            } catch (_: InterruptedException) {
                // Stopped.
            } finally {
                synchronized(trackLock) {
                    quietly("releasing the speaker") { speaker.release() }
                    if (track === speaker) track = null
                }
            }
        }

        private fun write(speaker: AudioTrack, chunk: Chunk) {
            var offset = 0
            // In short slices, so that a flush cuts in and the level follows the voice.
            while (offset < chunk.pcm.size) {
                val size = minOf(SPEAKER_SLICE_BYTES, chunk.pcm.size - offset)
                val level = pcm16Level(chunk.pcm, offset, size)
                synchronized(playback) {
                    if (!running || chunk.generation != generation) return
                    writtenLevel = level
                }
                val written = speaker.write(chunk.pcm, offset, size)
                if (written < 0) Log.w(TAG, "the speaker refused audio ($written)")
                if (written == 0) Thread.sleep(5) // Paused by a flush right now.
                // What it refuses is skipped: waiting for it would keep the mic closed.
                val done = if (written < 0) chunk.pcm.size - offset else written
                offset += done
                synchronized(playback) { if (chunk.generation == generation) queuedBytes -= done }
            }
        }

        // ---- call mode, focus and route ------------------------------------------------------------

        private fun takeAudio() {
            quietly("requesting audio focus") {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(VOICE).build()
                focus = request
                audio.requestAudioFocus(request)
            }
            quietly("entering call mode") { audio.mode = AudioManager.MODE_IN_COMMUNICATION }
            route()
            // A headset put on or taken off mid-call; otherwise the voice would fall back to the earpiece.
            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = route()
                override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = route()
            }
            quietly("watching for headsets") {
                audio.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
                deviceCallback = callback
            }
        }

        /** To a connected headset, or else the loudspeaker. */
        private fun route() {
            if (!running) return
            quietly("routing the call") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val devices = audio.availableCommunicationDevices
                    val device = HEADSETS.firstNotNullOfOrNull { type -> devices.firstOrNull { it.type == type } }
                        ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (device != null && device.id != audio.communicationDevice?.id) audio.setCommunicationDevice(device)
                } else {
                    @Suppress("DEPRECATION")
                    audio.isSpeakerphoneOn = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type in HEADSETS }
                }
            }
        }

        private fun giveAudioBack() {
            deviceCallback?.let { quietly("unwatching headsets") { audio.unregisterAudioDeviceCallback(it) } }
            deviceCallback = null
            quietly("restoring the route") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audio.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION")
                    audio.isSpeakerphoneOn = speakerphoneBefore
                }
            }
            // Normal withdraws our request only. Setting back a mode that another app's call had would claim it for us.
            quietly("leaving call mode") { audio.mode = AudioManager.MODE_NORMAL }
            focus?.let { quietly("giving up audio focus") { audio.abandonAudioFocusRequest(it) } }
            focus = null
        }
    }

    companion object {
        private const val TAG = "LiveAudioEngine"
        private const val MIC_RATE = 16_000
        private const val SPEAKER_RATE = 24_000
        private const val MIC_CHUNK_BYTES = 1280 // 40 ms
        private const val SPEAKER_SLICE_BYTES = 960 // 20 ms
        private const val SILENCE_TAIL_BYTES = (MIC_RATE * 2 * 600) / 1000 // 600 ms (> 480 ms VAD silence)
        private const val MAX_MIC_FAILURES = 50
        private const val MAX_PLAYBACK_CHUNKS = 250
        private const val CLOSE_JOIN_MS = 200L

        /** The mic stays closed this long after the voice ends, so its last syllable doesn't echo back in. */
        private const val ECHO_TAIL_MS = 300L

        /** Roughly from handing over a reply's first audio to hearing it. */
        private const val OUTPUT_LATENCY_MS = 100L

        private val VOICE: AudioAttributes by lazy {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }

        /** In order of preference. */
        @SuppressLint("InlinedApi")
        private val HEADSETS = listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_HEARING_AID,
        )

        private fun playMs(bytes: Long): Long = bytes * 1000 / (SPEAKER_RATE * 2)

        /** Loudness (RMS) of little-endian 16-bit PCM, 0..1. */
        internal fun pcm16Level(pcm: ByteArray, offset: Int = 0, size: Int = pcm.size - offset): Float {
            val samples = size / 2
            if (samples == 0) return 0f
            var sum = 0L
            var at = offset
            val end = offset + samples * 2
            while (at < end) {
                val sample = (pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)
                sum += sample.toLong() * sample
                at += 2
            }
            return (sqrt(sum.toDouble() / samples) / 32768.0).toFloat().coerceIn(0f, 1f)
        }

        /** Audio calls fail in device-specific ways, and none of these is worth ending the call for. */
        private inline fun <T> quietly(what: String, block: () -> T): T? = try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "$what failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }
}
