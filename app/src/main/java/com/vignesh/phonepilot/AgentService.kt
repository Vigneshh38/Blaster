package com.vignesh.phonepilot

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The always-running part of PhonePilot.
 * Android's Accessibility Service lets it read any screen and tap/type/scroll for you.
 */
class AgentService : AccessibilityService() {

    companion object {
        @Volatile var instance: AgentService? = null
            private set
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    lateinit var overlay: Overlay
        private set
    lateinit var voice: Voice
        private set
    /** Link to Claude Code running in Termux. */
    val bridge by lazy { Bridge(this) }
    @Volatile var lastEventAt = 0L
        private set
    /** The command being worked on right now (shown in the chat screen). */
    @Volatile var currentCommand: String? = null
    /** Latest status line ("Step 3: tapping item 7"), shown live in the chat screen. */
    @Volatile var liveStatus: String = ""
    /** A question Claude is waiting for you to answer (shown in the chat screen too). */
    @Volatile var pendingQuestion: String? = null
    private var job: Job? = null

    val isRunning get() = job?.isActive == true

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        overlay = Overlay(this)
        voice = Voice(this)
        overlay.show()
        bridge.start()
        Schedules.rescheduleAll(this)
        overlay.status(
            bridge.lastError?.let { "PhonePilot: $it" }
                ?: "PhonePilot ready. Type blaster in Termux, then long-press 🎙 to speak."
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventAt = SystemClock.uptimeMillis()
    }

    override fun onInterrupt() {}

    // ------------------------------------------------------------------ Plus Key

    /** When true, the next key press is saved as "the Plus Key". */
    @Volatile var learnKey = false

    private val ignoredKeys = setOf(
        android.view.KeyEvent.KEYCODE_VOLUME_UP, android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
        android.view.KeyEvent.KEYCODE_POWER, android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent.KEYCODE_HOME,
    )

    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        val code = event.keyCode
        if (code in ignoredKeys) return false
        if (learnKey) {
            if (event.action == android.view.KeyEvent.ACTION_UP) {
                learnKey = false
                Prefs.prefs(this).edit().putInt("plus_key", code).apply()
                android.widget.Toast.makeText(this, "Plus Key linked to PhonePilot ✓", android.widget.Toast.LENGTH_LONG).show()
            }
            return true
        }
        val saved = Prefs.prefs(this).getInt("plus_key", -1)
        if (saved != -1 && code == saved) {
            if (event.action == android.view.KeyEvent.ACTION_UP) openAssistant()
            return true
        }
        return false
    }

    /** Opens the full-screen wave assistant. */
    fun openAssistant() {
        if (isRunning) { stopCommand(); return }
        startActivity(
            android.content.Intent(this, AssistantActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION)
        )
    }

    override fun onDestroy() {
        instance = null
        job?.cancel()
        runCatching { bridge.stop() }
        runCatching { overlay.hide() }
        runCatching { voice.shutdown() }
        scope.cancel()
        super.onDestroy()
    }

    /** Starts a command. Returns false if another command is still running. */
    fun runCommand(text: String, source: String = "voice"): Boolean {
        if (isRunning) { overlay.status("Busy. Tap ■ to stop the current task."); return false }
        job = scope.launch { Agent(this@AgentService, source).run(text) }
        return true
    }

    fun stopCommand() {
        job?.cancel()
        overlay.status("Stopped.")
        overlay.setRunning(false)
    }

    fun listenAndRun() {
        scope.launch {
            overlay.status("Listening…")
            val heard = voice.listen()
            if (heard.isNullOrBlank()) overlay.speechProblem()
            else { overlay.status("You said: \"$heard\""); runCommand(heard) }
        }
    }
}
