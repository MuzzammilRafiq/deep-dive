package com.phoneuse.voice

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.os.*
import android.speech.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.phoneuse.i18n.Lang
import com.phoneuse.ui.chat.ConfirmCopy
import kotlinx.coroutines.*
import java.util.Locale

private fun Context.preferences() = getSharedPreferences("alarm_voice", Context.MODE_PRIVATE)
private fun Context.micAllowed() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

@Composable
internal fun AlarmVoiceSetting(row: @Composable (Boolean, (Boolean) -> Unit) -> Unit) {
    val context = LocalContext.current
    if (Build.VERSION.SDK_INT < 31 || Lang.arabic) return
    var enabled by remember { mutableStateOf(context.preferences().getBoolean("enabled", false) && context.micAllowed()) }
    fun update(value: Boolean) {
        enabled = value
        context.preferences().edit().putBoolean("enabled", value).apply()
        if (!value) AlarmTicket.interrupt()
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { update(it) }
    row(enabled) { value ->
        if (value && !context.micAllowed()) permission.launch(Manifest.permission.RECORD_AUDIO) else update(value)
    }
}

@Composable
internal fun AlarmVoiceEffect(ticket: AlarmTicket, copy: ConfirmCopy, overlay: Boolean = false, answer: (Boolean) -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val language = Lang.tag
    val deliver by rememberUpdatedState(answer)
    LaunchedEffect(ticket, language) {
        if (Build.VERSION.SDK_INT < 31 || language !in listOf("en", "ko") ||
            !context.preferences().getBoolean("enabled", false) || !context.micAllowed() || !ticket.begin()) return@LaunchedEffect
        val power = context.getSystemService(PowerManager::class.java) ?: return@LaunchedEffect
        val lock = context.getSystemService(KeyguardManager::class.java) ?: return@LaunchedEffect
        fun allowed() = ticket.current() && view.isShown && (overlay || view.hasWindowFocus()) && view.windowVisibility == android.view.View.VISIBLE && power.isInteractive && !lock.isDeviceLocked &&
            !lock.isKeyguardLocked && context.micAllowed() && Lang.tag == language
        val readback = (listOfNotNull(copy.kicker, copy.question) + copy.details).joinToString(". ")
        // A failed voice attempt leaves the original manual card intact.
        try {
            val text = withTimeoutOrNull(35000) { listen(context, language, readback, ::allowed) }
            if (allowed()) ticket.decide(text, language)?.let { deliver(it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Missing local engine, denied audio focus or unavailable microphone.
        }
    }
}

@RequiresApi(31)
private suspend fun listen(context: Context, language: String, readback: String, allowed: () -> Boolean): String? = coroutineScope {
    val audio = context.getSystemService(AudioManager::class.java) ?: return@coroutineScope null
    fun safeRoute() = audio.mode == AudioManager.MODE_NORMAL && audio.getStreamVolume(AudioManager.STREAM_MUSIC) > 0 &&
        audio.getDevices(AudioManager.GET_DEVICES_INPUTS).none { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET } &&
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type !in setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
        ) }
    if (!allowed() || !safeRoute() || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return@coroutineScope null
    val job = coroutineContext.job
    val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attrs).setOnAudioFocusChangeListener { if (it < 0) job.cancel() }.build()
    if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return@coroutineScope null
    var speaker: TextToSpeech? = null
    var mic: SpeechRecognizer? = null
    val monitor = launch {
        while (isActive) {
            if (!allowed() || !safeRoute()) { job.cancel(); break }
            delay(100)
        }
    }
    try {
        val initialized = CompletableDeferred<Int>()
        val tts = TextToSpeech(context) { initialized.complete(it) }
        speaker = tts
        if (initialized.await() != TextToSpeech.SUCCESS) return@coroutineScope null
        val local = tts.voices?.firstOrNull { it.locale.language == language && !it.isNetworkConnectionRequired &&
            "notInstalled" !in it.features.orEmpty() } ?: return@coroutineScope null
        if (tts.setVoice(local) != TextToSpeech.SUCCESS || tts.voice != local) return@coroutineScope null
        if (tts.setAudioAttributes(attrs) != TextToSpeech.SUCCESS) return@coroutineScope null
        val spoken = CompletableDeferred<Boolean>()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) { spoken.complete(id == "alarm") }
            @Deprecated("Platform callback")
            override fun onError(id: String?) { spoken.complete(false) }
        })
        if (!allowed() || !safeRoute() || tts.speak(readback, TextToSpeech.QUEUE_FLUSH, null, "alarm") != TextToSpeech.SUCCESS ||
            !spoken.await()) return@coroutineScope null
        val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 60)
        try {
            if (!tone.startTone(ToneGenerator.TONE_PROP_BEEP, 100)) return@coroutineScope null
            delay(320)
        } finally { tone.release() }
        if (!allowed() || !safeRoute()) return@coroutineScope null
        val result = CompletableDeferred<String?>()
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        mic = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onError(error: Int) { result.complete(null) }
            override fun onResults(results: Bundle?) {
                result.complete(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            }
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.forLanguageTag(language).toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        withTimeoutOrNull(5000) {
            recognizer.startListening(intent)
            result.await()?.takeIf { allowed() && safeRoute() }
        }
    } finally {
        monitor.cancel()
        runCatching { mic?.cancel() }
        runCatching { mic?.destroy() }
        runCatching { speaker?.stop() }
        runCatching { speaker?.shutdown() }
        audio.abandonAudioFocusRequest(focus)
    }
}
