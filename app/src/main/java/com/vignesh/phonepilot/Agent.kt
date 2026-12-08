package com.vignesh.phonepilot

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Runs one command:
 *  1. Simple commands ("set an alarm for 6", "flashlight on") are done instantly, no AI needed.
 *  2. Everything else goes to Claude (Claude Code in Termux) through the [Bridge].
 *     Claude reads the screen and calls Blaster's tools until the task is done.
 */
class Agent(private val svc: AgentService) {

    companion object {
        /** Short words for the status line, e.g. "tapping item 7". */
        fun describe(name: String, a: JSONObject): String = when (name) {
            "tap" -> "tapping item ${a.optInt("element_id")}"
            "type_text" -> "typing \"${a.optString("text")}\""
            "open_app" -> "opening ${a.optString("name")}"
            "phone_call" -> "calling ${a.optString("name_or_number")}"
            "scroll" -> "scrolling ${a.optString("direction")}"
            "look_at_screen" -> "looking at the screen"
            "read_screen" -> "reading the screen"
            else -> name.replace('_', ' ')
        }
    }

    private val runLog = mutableListOf<String>()
    private var commandText = ""
    private val t0 = android.os.SystemClock.elapsedRealtime()

    private fun log(line: String) {
        val secs = (android.os.SystemClock.elapsedRealtime() - t0) / 1000.0
        runLog += "[%.1fs] %s".format(secs, line)
    }

    suspend fun run(command: String) {
        val ui = svc.overlay
        ui.setRunning(true)
        try {
            commandText = command
            log("Command: $commandText")

            // 1) Instant path for simple commands (works even without internet).
            var prior: String? = null
            val fast = FastCommands.match(command)
            if (fast != null) {
                ui.status("Doing: ${describe(fast.first, fast.second)}")
                val o = Tools(svc).execute(fast.first, fast.second)
                log("FAST ${fast.first}(${fast.second}) -> ok=${o.ok}: ${o.result}")
                if (o.ok) { done(o.result); return }
                prior = "Note: I already tried ${fast.first}(${fast.second}) and it returned: ${o.result}"
            }

            // 2) Claude path.
            val bridge = svc.bridge
            if (!bridge.isConnected) {
                log("Bridge not connected")
                ui.status("Claude is not connected. Open Termux and run:  blaster-bridge")
                svc.voice.speak("Claude is not connected. Start the bridge in Termux.")
                return
            }
            ui.status("Sending to Claude: $command")
            val text = if (prior != null) "$command\n\n($prior)" else command
            val answer = bridge.submit(text) { ui.status(it) }
            done(answer)
        } catch (c: CancellationException) {
            log("Stopped by user")
            ui.status("Stopped.")
            throw c
        } catch (t: Throwable) {
            log("ERROR: ${t.message}")
            ui.status("Error: ${t.message?.take(120)}")
            svc.voice.speak("Sorry, something went wrong.")
        } finally {
            Prefs.prefs(svc).edit().putString("last_log", runLog.joinToString("\n")).apply()
            ui.setRunning(false)
        }
    }

    private fun done(text: String) {
        log("DONE: $text")
        svc.overlay.status("✓ $text")
        svc.voice.speak(text)
        svc.addHistory(commandText, text)
    }
}
