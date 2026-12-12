package com.vignesh.phonepilot

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Main screen: chat with Blaster. Type or tap 🎙, see answers and live steps, and open
 * 🧠 Memory (what Blaster knows about you), ⏰ Reminders & routines, ⚙ Setup.
 */
class ChatActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var banner: TextView
    private lateinit var dot: TextView
    private var shownSignature = ""

    private val refresher = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 600) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E1116.toInt())
            setPadding(0, dp(28), 0, 0)
        }

        // ---- header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(8), dp(8))
        }
        header.addView(TextView(this).apply {
            text = "Blaster"; textSize = 22f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        })
        dot = TextView(this).apply { text = "●"; textSize = 14f; setPadding(dp(8), 0, 0, 0) }
        header.addView(dot)
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(iconButton("🧠") { memoryDialog() })
        header.addView(iconButton("⏰") { schedulesDialog() })
        header.addView(iconButton("⚙") { startActivity(Intent(this, MainActivity::class.java)) })
        root.addView(header)

        banner = TextView(this).apply {
            setTextColor(0xFF0E1116.toInt()); textSize = 13f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(0xFFFFCA28.toInt()) }
            setOnClickListener { startActivity(Intent(this@ChatActivity, MainActivity::class.java)) }
            visibility = View.GONE
        }
        root.addView(banner, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), 0, dp(12), dp(6)) })

        // ---- messages
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(4), dp(12), dp(12)) }
        scroll = ScrollView(this).apply { addView(list); isFillViewport = true }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // ---- input row
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(14))
            setBackgroundColor(0xFF161B22.toInt())
        }
        input = EditText(this).apply {
            hint = "Ask or tell Blaster… (English / தமிழ் / Tanglish)"
            setTextColor(Color.WHITE); setHintTextColor(0xFF6E7781.toInt()); textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(0xFF21262D.toInt()) }
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
        }
        row.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(roundButton("🎙", 0xFF1E88E5.toInt()) { listen() })
        row.addView(roundButton("➤", 0xFF2E7D32.toInt()) { send() })
        root.addView(row)

        setContentView(root)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    override fun onResume() {
        super.onResume()
        shownSignature = ""
        handler.post(refresher)
        // The wake word needs an open app screen to (re)start, so do it here.
        if (WakeWordService.enabled(this) && !WakeWordService.isRunning) WakeWordService.start(this)
        if (KeepAliveService.enabled(this)) KeepAliveService.start(this)
    }

    override fun onPause() { super.onPause(); handler.removeCallbacks(refresher) }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    // ------------------------------------------------------------------ actions

    private fun send() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        val svc = AgentService.instance ?: return toast("Turn on PhonePilot in Accessibility first (⚙ Setup).")
        if (svc.pendingQuestion != null) {
            // Claude asked something: this text is the answer.
            svc.overlay.answer(text)
        } else if (!svc.runCommand(text, "chat")) return toast("Busy with another command. Tap the red ■ bubble to stop it.")
        input.setText("")
        (getSystemService(InputMethodManager::class.java)).hideSoftInputFromWindow(input.windowToken, 0)
        refresh()
    }

    private fun listen() {
        val svc = AgentService.instance ?: return toast("Turn on PhonePilot in Accessibility first (⚙ Setup).")
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return toast("Allow the microphone in ⚙ Setup.")
        input.hint = "Listening…"
        scope.launch {
            val heard = svc.voice.listen(onPartial = { input.setText(it); input.setSelection(it.length) })
            input.hint = "Ask or tell Blaster… (English / தமிழ் / Tanglish)"
            if (!heard.isNullOrBlank()) { input.setText(heard); send() }
            else toast("Didn't catch that. Try again or type.")
        }
    }

    // ------------------------------------------------------------------ chat list

    private fun refresh() {
        val svc = AgentService.instance
        val connected = svc?.bridge?.isConnected == true
        dot.setTextColor(if (connected) 0xFF3FB950.toInt() else 0xFFF85149.toInt())
        banner.visibility = View.VISIBLE
        banner.text = when {
            svc == null -> "⚠ PhonePilot is off in Accessibility. Tap to open setup."
            !connected -> "⚠ Claude is not connected. Open Termux and type:  blaster"
            !NotifListener.isEnabled(this) -> "Tip: allow notification access so I can read your messages. Tap to open setup."
            else -> { banner.visibility = View.GONE; "" }
        }

        val turns = Personal.history(this).takeLast(60)
        val running = svc?.currentCommand
        val question = svc?.pendingQuestion
        input.hint = if (question != null) "Type your answer…" else "Ask or tell Blaster… (English / தமிழ் / Tanglish)"
        val sig = "${turns.size}|${turns.lastOrNull()?.time}|$running|${if (running != null) svc?.liveStatus else ""}|$question"
        if (sig == shownSignature) return
        val atBottom = !scroll.canScrollVertically(1)
        shownSignature = sig
        list.removeAllViews()
        if (turns.isEmpty() && running == null) {
            list.addView(TextView(this).apply {
                text = "Hi! Try:\n• \"What did Jeeva say on WhatsApp?\"\n• \"Remember that Amma is my mom's contact\"\n" +
                    "• \"Remind me at 6 pm to go to the gym\"\n• \"Every day at 7 am tell me the weather and my calendar\"\n" +
                    "• \"YouTube-la lo-fi music podu\"\n• \"Chennai weather enna?\""
                setTextColor(0xFF8B949E.toInt()); textSize = 14f; setPadding(dp(8), dp(24), dp(8), dp(8))
            })
        }
        val tf = SimpleDateFormat("d MMM, h:mm a", Locale.ENGLISH)
        for (t in turns) {
            list.addView(bubble(t.command, user = true, meta = (if (t.source == "routine") "⏰ routine · " else "") + tf.format(Date(t.time))))
            list.addView(bubble(t.answer, user = false, meta = null))
        }
        if (running != null && turns.lastOrNull()?.command != running) {
            list.addView(bubble(running, user = true, meta = "now"))
            if (question != null) list.addView(bubble("❓ $question\n(type your answer below)", user = false, meta = null))
            else list.addView(bubble("… ${svc?.liveStatus.orEmpty().ifBlank { "Thinking" }}", user = false, meta = null, live = true))
        }
        if (atBottom || running != null) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bubble(text: String, user: Boolean, meta: String?, live: Boolean = false): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (user) Gravity.END else Gravity.START
            setPadding(0, dp(4), 0, dp(4))
        }
        if (meta != null) box.addView(TextView(this).apply {
            this.text = meta; textSize = 11f; setTextColor(0xFF6E7781.toInt()); setPadding(dp(6), 0, dp(6), dp(2))
        })
        box.addView(TextView(this).apply {
            this.text = text; textSize = 15f
            setTextColor(if (live) 0xFF8B949E.toInt() else Color.WHITE)
            if (live) setTypeface(null, Typeface.ITALIC)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = (resources.displayMetrics.widthPixels * 0.8).toInt()
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(if (user) 0xFF1F6FEB.toInt() else 0xFF21262D.toInt())
            }
            setTextIsSelectable(!live)
            setOnLongClickListener {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Blaster", text))
                toast("Copied"); true
            }
        }, LinearLayout.LayoutParams(-2, -2))
        return box
    }

    // ------------------------------------------------------------------ dialogs

    private fun memoryDialog() {
        val edit = EditText(this).apply {
            setText(Personal.facts(this@ChatActivity).joinToString("\n"))
            hint = "One fact per line, e.g.\nAmma = contact 'Amma Jio'\nI go to the gym at 6 pm\nMy college is Crescent, Vandalur"
            minLines = 6; gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val wrap = LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(edit, LinearLayout.LayoutParams(-1, -2)) }
        AlertDialog.Builder(this)
            .setTitle("🧠 What Blaster knows about you")
            .setMessage("Claude reads this before every command. You can also say \"remember that…\" or \"forget…\".")
            .setView(wrap)
            .setPositiveButton("Save") { _, _ ->
                Personal.setFacts(this, edit.text.toString().lines())
                toast("Saved")
            }
            .setNeutralButton("Clear chat history") { _, _ ->
                AlertDialog.Builder(this).setMessage("Delete all past chat messages? (Memory stays.)")
                    .setPositiveButton("Delete") { _, _ -> Personal.clearHistory(this); shownSignature = ""; refresh() }
                    .setNegativeButton("Cancel", null).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun schedulesDialog() {
        val rem = Schedules.reminders(this)
        val rou = Schedules.routines(this)
        val items = rem.map { "⏰ " + Schedules.describe(it) } + rou.map { "🔁 " + Schedules.describe(it) }
        val b = AlertDialog.Builder(this).setTitle("Reminders & routines")
        if (items.isEmpty()) {
            b.setMessage("Nothing yet. Just ask, e.g.\n\"Remind me in 20 minutes to take out the clothes\"\n" +
                "\"Every weekday at 7:30 tell me today's calendar and the weather\"")
        } else {
            b.setItems(items.toTypedArray()) { _, i ->
                val isReminder = i < rem.size
                AlertDialog.Builder(this).setMessage("Delete this?\n\n${items[i]}")
                    .setPositiveButton("Delete") { _, _ ->
                        toast(if (isReminder) Schedules.cancelReminder(this, rem[i].id) else Schedules.deleteRoutine(this, rou[i - rem.size].id))
                    }
                    .setNegativeButton("Keep", null).show()
            }
        }
        b.setPositiveButton("Close", null).show()
    }

    // ------------------------------------------------------------------ small UI helpers

    private fun iconButton(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 20f; gravity = Gravity.CENTER
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { onClick() }
    }

    private fun roundButton(label: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply { leftMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
