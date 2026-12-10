package com.vignesh.phonepilot

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Ears and mouth.
 *  - listen(): speech-to-text. English (India) uses the phone's on-device recognizer;
 *    Tamil uses Google's recognizer (online), because on-device Tamil is rarely installed.
 *  - speak(): text-to-speech. Tamil letters are spoken with a Tamil voice if the phone has one.
 */
class Voice(private val ctx: Context) : TextToSpeech.OnInitListener {

    private val tts = TextToSpeech(ctx, this)
    private var ttsReady = false
    private val main = Handler(Looper.getMainLooper())

    /** Last listen() error, so callers can tell "no speech" apart from "no recognizer". */
    @Volatile var lastError: Int = 0

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) tts.language = Locale("en", "IN")
    }

    private val tamil = Locale("ta", "IN")
    private val english = Locale("en", "IN")

    fun speak(text: String) {
        if (!ttsReady) return
        // Tamil script (U+0B80..U+0BFF) → Tamil voice, if installed; Tanglish/English → Indian English voice.
        val hasTamil = text.any { it in '\u0B80'..'\u0BFF' }
        val want = if (hasTamil && tts.isLanguageAvailable(tamil) >= TextToSpeech.LANG_AVAILABLE) tamil else english
        if (tts.voice?.locale?.language != want.language) tts.language = want
        tts.speak(text.take(600), TextToSpeech.QUEUE_FLUSH, null, "phonepilot")
    }

    fun stopSpeaking() { if (ttsReady) tts.stop() }

    fun shutdown() {
        tts.stop(); tts.shutdown()
    }

    fun hasRecognizer(): Boolean =
        SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) || SpeechRecognizer.isRecognitionAvailable(ctx)

    /** Listens once and returns what the user said, or null. Fully offline when on-device recognition exists. */
    suspend fun listen(onRms: ((Float) -> Unit)? = null, onPartial: ((String) -> Unit)? = null): String? = withContext(Dispatchers.Main) {
        WakeWordService.pause()          // free the microphone for the real recognizer
        try { listenOnce(onRms, onPartial) } finally { WakeWordService.resumeSoon() }
    }

    private suspend fun listenOnce(onRms: ((Float) -> Unit)?, onPartial: ((String) -> Unit)?): String? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            lastError = 0
            stopSpeaking()
            val lang = Personal.voiceLanguage(ctx)
            val englishOnDevice = lang == "en-IN" && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
            val rec = when {
                englishOnDevice -> SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
                SpeechRecognizer.isRecognitionAvailable(ctx) -> SpeechRecognizer.createSpeechRecognizer(ctx)
                else -> null
            }
            if (rec == null) {
                lastError = -1
                cont.resume(null)
                return@suspendCancellableCoroutine
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, englishOnDevice)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, onPartial != null)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            }
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    rec.destroy()
                    if (cont.isActive) cont.resume(text)
                }
                override fun onError(error: Int) {
                    lastError = error
                    rec.destroy()
                    if (cont.isActive) cont.resume(null)
                }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) { onRms?.invoke(rmsdB) }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {
                    partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        ?.takeIf { it.isNotBlank() }?.let { onPartial?.invoke(it) }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            rec.startListening(intent)
            cont.invokeOnCancellation { main.post { runCatching { rec.destroy() } } }
        }
    }
}
