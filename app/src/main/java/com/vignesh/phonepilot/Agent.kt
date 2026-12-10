package com.vignesh.phonepilot

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Runs one command:
 *  1. Simple commands ("set an alarm for 6", "flashlight on") are done instantly, no AI needed.
 *  2. Everything else goes to Claude (Claude Code in Termux) through the [Bridge], together with
 *     your memory, the last few commands (for follow-ups) and the time.
 *
 * source = "voice" (bubble / wake word / assistant), "chat" (chat screen) or "routine" (scheduled).
 */
class Agent(private val svc: AgentService, private val source: String) {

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
            "read_notifications" -> "checking your notifications"
            "calendar_events" -> "checking your calendar"
            "remember" -> "remembering that"
            "set_reminder" -> "setting a reminder"
            "add_routine" -> "saving the routine"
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
        svc.currentCommand = command
        try {
            commandText = command
            log("Command ($source): $commandText")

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
                done("Claude is not connected. Open Termux and type blaster.")
                return
            }
            ui.status("Thinking about: $command")
            val text = if (prior != null) "$command\n\n($prior)" else command
            val answer = bridge.submit(text, source) { ui.status(it) }
            done(answer)
        } catch (c: CancellationException) {
            log("Stopped by user")
            ui.status("Stopped.")
            Personal.addHistory(svc, commandText, "(stopped)", source)
            throw c
        } catch (t: Throwable) {
            log("ERROR: ${t.message}")
            done("Sorry, something went wrong: ${t.message?.take(100)}")
        } finally {
            Prefs.prefs(svc).edit().putString("last_log", runLog.joinToString("\n")).apply()
            svc.currentCommand = null
            ui.setRunning(false)
        }
    }

    private fun done(text: String) {
        log("DONE: $text")
        svc.overlay.status("✓ $text")
        svc.voice.speak(text)
        Personal.addHistory(svc, commandText, text, source)
        // Routines can run while you are not looking, so the answer also goes to a notification.
        if (source == "routine") Notifier.show(svc, "Blaster: $commandText", text)
    }
}
