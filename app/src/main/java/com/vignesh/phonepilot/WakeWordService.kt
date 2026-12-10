package com.vignesh.phonepilot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * "Hey Blaster" wake word.
 * Runs Vosk (free, offline speech engine) with a tiny grammar that only knows "hey blaster", so it is
 * light and nothing you say is sent anywhere. When it hears the wake word it opens the assistant,
 * which then listens to your real command.
 * Android shows a small "Listening for Hey Blaster" notification while this runs (required for mic use).
 */
class WakeWordService : Service(), RecognitionListener {

    companion object {
        private const val NOTIF_ID = 7701
        private const val CHANNEL = "wakeword"
        const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
        private const val GRAMMAR = "[\"hey blaster\", \"blaster\", \"[unk]\"]"

        @Volatile private var instance: WakeWordService? = null
        val isRunning get() = instance != null
        /** -1 = not downloading, else 0..100. */
        @Volatile var downloadPercent = -1
            private set

        fun modelDir(ctx: Context) = File(ctx.filesDir, "vosk-model")
        fun modelReady(ctx: Context) = File(modelDir(ctx), "am").isDirectory && File(modelDir(ctx), "conf").isDirectory

        fun enabled(ctx: Context) = Prefs.prefs(ctx).getBoolean("wake_word", false)
        fun setEnabled(ctx: Context, v: Boolean) = Prefs.prefs(ctx).edit().putBoolean("wake_word", v).apply()

        /** Must be called while an app screen is open (Android rule for using the mic in the background). */
        fun start(ctx: Context): String? {
            if (!modelReady(ctx)) return "Wake word model not downloaded yet."
            if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                return "Allow the microphone first."
            return try { ctx.startForegroundService(Intent(ctx, WakeWordService::class.java)); null }
            catch (e: Exception) { "Could not start: ${e.message}" }
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, WakeWordService::class.java)) }

        /** Free the microphone (another recognizer is about to listen). */
        fun pause() { instance?.let { s -> s.main.post { s.pauseListening() } } }
        /** Start listening for the wake word again shortly. */
        fun resumeSoon() { instance?.let { s -> s.main.post { s.resumeLater(1500) } } }

        /** Opens a connection, following up to 5 redirects. */
        private fun open(start: URL): HttpURLConnection {
            var url = start
            repeat(5) {
                val c = url.openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false
                c.connectTimeout = 20_000; c.readTimeout = 30_000
                if (c.responseCode !in 300..399) return c
                url = URL(url, c.getHeaderField("Location")); c.disconnect()
            }
            return url.openConnection() as HttpURLConnection
        }

        /** Downloads and unpacks the ~36 MB model. Returns null on success, or an error message. */
        suspend fun downloadModel(ctx: Context): String? = withContext(Dispatchers.IO) {
            val zip = File(ctx.cacheDir, "vosk-model.zip")
            val tmp = File(ctx.filesDir, "vosk-model-tmp")
            try {
                downloadPercent = 0
                val conn = open(URL(MODEL_URL))
                if (conn.responseCode != 200) return@withContext "Download failed (HTTP ${conn.responseCode})."
                val total = conn.contentLengthLong.coerceAtLeast(1)
                conn.inputStream.use { input ->
                    zip.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024); var done = 0L
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            downloadPercent = ((done * 90) / total).toInt().coerceIn(0, 90)
                        }
                    }
                }
                // Unzip, dropping the top folder ("vosk-model-small-en-in-0.4/…").
                tmp.deleteRecursively(); tmp.mkdirs()
                ZipInputStream(zip.inputStream().buffered()).use { zin ->
                    while (true) {
                        val e = zin.nextEntry ?: break
                        val rel = e.name.substringAfter('/', "")
                        if (rel.isEmpty() || rel.contains("..")) continue
                        val f = File(tmp, rel)
                        if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { zin.copyTo(it) } }
                    }
                }
                downloadPercent = 98
                modelDir(ctx).deleteRecursively()
                if (!tmp.renameTo(modelDir(ctx))) return@withContext "Could not save the model."
                if (!modelReady(ctx)) return@withContext "The downloaded model looks broken. Try again."
                null
            } catch (e: Exception) {
                "Download failed: ${e.message}"
            } finally {
                zip.delete(); tmp.deleteRecursively()
                downloadPercent = -1
            }
        }
    }

    val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var speech: SpeechService? = null
    private var paused = false
    private val resumer = Runnable { paused = false; startListening() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        try {
            startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            stopSelf(); return
        }
        Thread {
            val m = runCatching { Model(modelDir(this).absolutePath) }.getOrNull()
            main.post {
                if (m == null) { stopSelf(); return@post }
                model = m
                startListening()
            }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        instance = null
        main.removeCallbacks(resumer)
        stopListening()
        runCatching { model?.close() }
        model = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ listening

    private fun startListening() {
        if (paused || speech != null) return
        val m = model ?: return
        try {
            val rec = Recognizer(m, 16000f, GRAMMAR)
            speech = SpeechService(rec, 16000f).also { it.startListening(this) }
        } catch (e: Exception) {
            speech = null
            resumeLater(5000)   // mic busy (a call, another app); try again later
        }
    }

    private fun stopListening() {
        runCatching { speech?.stop(); speech?.shutdown() }
        speech = null
    }

    fun pauseListening() {
        paused = true
        main.removeCallbacks(resumer)
        stopListening()
    }

    fun resumeLater(ms: Long) {
        main.removeCallbacks(resumer)
        main.postDelayed(resumer, ms)
    }

    private fun heard(text: String) {
        if (!text.contains("blaster")) return
        pauseListening()
        resumeLater(10_000)   // safety net in case the assistant never opens its own recognizer
        AgentService.instance?.openAssistant()
    }

    override fun onPartialResult(hypothesis: String?) {
        val p = runCatching { JSONObject(hypothesis ?: "").optString("partial") }.getOrDefault("")
        if (p.contains("hey blaster")) heard(p)
    }

    override fun onResult(hypothesis: String?) {
        heard(runCatching { JSONObject(hypothesis ?: "").optString("text") }.getOrDefault(""))
    }

    override fun onFinalResult(hypothesis: String?) { onResult(hypothesis) }

    override fun onError(exception: Exception?) { stopListening(); resumeLater(3000) }

    override fun onTimeout() { stopListening(); resumeLater(500) }

    // ------------------------------------------------------------------ notification

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Hey Blaster wake word", NotificationManager.IMPORTANCE_MIN))
        }
        val open = PendingIntent.getActivity(this, 1, Intent(this, ChatActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Listening for \"Hey Blaster\"")
            .setContentText("Offline. Nothing is sent anywhere. Turn off in the app.")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
