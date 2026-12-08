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
 *  - listen(): offline speech-to-text using the phone's on-device recognizer.
 *  - speak(): offline text-to-speech.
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

    fun speak(text: String) {
        if (ttsReady) tts.speak(text.take(400), TextToSpeech.QUEUE_FLUSH, null, "phonepilot")
    }

    fun shutdown() {
        tts.stop(); tts.shutdown()
    }

    fun hasRecognizer(): Boolean =
        SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) || SpeechRecognizer.isRecognitionAvailable(ctx)

    /** Listens once and returns what the user said, or null. Fully offline when on-device recognition exists. */
    suspend fun listen(onRms: ((Float) -> Unit)? = null, onPartial: ((String) -> Unit)? = null): String? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            lastError = 0
            val rec = when {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) -> SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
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
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, onPartial != null)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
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
