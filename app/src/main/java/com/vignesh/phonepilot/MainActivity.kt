package com.vignesh.phonepilot

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray

/** Setup screen: permissions, turn on the service, connect Claude (Termux), test commands. */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusText: TextView
    private lateinit var historyText: TextView
    private lateinit var lastLogText: TextView
    private lateinit var commandBox: EditText

    private val permissions = arrayOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CALL_PHONE,
        Manifest.permission.SEND_SMS,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val refresher = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(40))
            setBackgroundColor(0xFF101010.toInt())
        }
        fun title(t: String, size: Float = 15f) = TextView(this).apply {
            text = t; textSize = size; setTextColor(Color.WHITE); setPadding(0, dp(14), 0, dp(6))
            if (size > 16) typeface = Typeface.DEFAULT_BOLD
        }
        fun btn(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t; isAllCaps = false; setTextColor(Color.WHITE); gravity = Gravity.START or Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(0xFF263238.toInt()) }
            setPadding(dp(16), 0, dp(16), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(8) }
            setOnClickListener { onClick() }
        }

        root.addView(title("PhonePilot", 26f))
        root.addView(TextView(this).apply {
            text = "Claude controls your phone. Brain: Claude Code running in Termux on this phone. Hands: Blaster."
            setTextColor(0xFFB0BEC5.toInt())
        })

        statusText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(0xFF1B2631.toInt()) }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) }
        }
        root.addView(statusText)

        root.addView(title("Setup (do these once, in order)", 17f))
        root.addView(btn("1. Give permissions (mic, calls, SMS, contacts)") { requestPermissions(permissions, 1) })
        root.addView(btn("2. Allow restricted settings (needed once on Android 13+)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            toast("Tap ⋮ (top right) → Allow restricted settings")
        })
        root.addView(btn("3. Turn on PhonePilot in Accessibility") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            toast("Installed apps → PhonePilot → turn ON")
        })

        root.addView(btn("4. Connect Claude: copy the Termux setup command") { copySetupCommand() })
        root.addView(btn("   How to set up Termux + Claude Code (read once)") { termuxHelp() })
        root.addView(btn("   Make a new secret token (if you shared it by mistake)") {
            Bridge.resetToken(this)
            toast("New token made. Copy the setup command again and run it in Termux.")
        })

        root.addView(btn("5. Link the Plus Key (tap, then press the Plus Key)") {
            val svc = AgentService.instance ?: return@btn toast("Turn on PhonePilot in Accessibility first.")
            svc.learnKey = true
            toast("Now press the Plus Key on the side of your phone")
            handler.postDelayed({
                if (svc.learnKey) { svc.learnKey = false; plusKeyHelp() }
            }, 10_000)
        })
        root.addView(btn("✨ Open the assistant now") {
            AgentService.instance?.openAssistant() ?: toast("Turn on PhonePilot in Accessibility first.")
        })

        root.addView(Switch(this).apply {
            text = "Ask me before sending, paying, deleting or calling"
            setTextColor(Color.WHITE)
            isChecked = Prefs.askBeforeSensitive(this@MainActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setAskBeforeSensitive(this@MainActivity, v) }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        })

        root.addView(title("Try a command", 17f))
        commandBox = EditText(this).apply {
            hint = "e.g. set an alarm for 6:30 am"
            setTextColor(Color.WHITE); setHintTextColor(0xFF78909C.toInt())
        }
        root.addView(commandBox)
        root.addView(btn("▶ Run typed command (goes to home screen first)") {
            val svc = AgentService.instance ?: return@btn toast("Turn on PhonePilot in Accessibility first.")
            val cmd = commandBox.text.toString().trim()
            if (cmd.isEmpty()) return@btn
            moveTaskToBack(true)
            handler.postDelayed({ svc.runCommand(cmd) }, 700)
        })

        root.addView(TextView(this).apply {
            text = "Anywhere on the phone: long-press the blue 🎙 bubble and speak, or tap it to type. " +
                "While it works the bubble turns red ■ — tap it to stop."
            setTextColor(0xFFB0BEC5.toInt()); setPadding(0, dp(14), 0, 0)
        })

        root.addView(title("Recent commands", 17f))
        historyText = TextView(this).apply { setTextColor(0xFFCFD8DC.toInt()) }
        root.addView(historyText)
        root.addView(title("Last run details (step timings)", 17f))
        lastLogText = TextView(this).apply { setTextColor(0xFF90A4AE.toInt()); textSize = 12f; setTextIsSelectable(true) }
        root.addView(lastLogText)

        setContentView(ScrollView(this).apply { setBackgroundColor(0xFF101010.toInt()); addView(root) })
    }

    override fun onResume() { super.onResume(); handler.post(refresher) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresher) }

    private fun refresh() {
        val svc = AgentService.instance
        val service = if (svc != null) "✅ On" else "❌ Off"
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        val perms = if (missing.isEmpty()) "✅ All given" else "❌ Missing ${missing.size}"
        val claude = when {
            svc == null -> "– Turn on Accessibility first"
            svc.bridge.lastError != null -> "❌ ${svc.bridge.lastError}"
            svc.bridge.isConnected -> "✅ Connected (Termux bridge running)"
            else -> "❌ Not connected. In Termux run:  blaster-bridge"
        }
        val plusKey = if (Prefs.prefs(this).getInt("plus_key", -1) != -1) "✅ Linked" else "– Not linked"
        val speech = if (svc?.voice?.hasRecognizer() == true) "✅ Available" else "–"
        statusText.text = "Accessibility: $service\nPermissions: $perms\nClaude: $claude\nSpeech: $speech\nPlus Key: $plusKey"

        lastLogText.text = Prefs.prefs(this).getString("last_log", "No runs yet.")
        val arr = runCatching { JSONArray(Prefs.prefs(this).getString("history", "[]")) }.getOrElse { JSONArray() }
        historyText.text = if (arr.length() == 0) "None yet." else buildString {
            for (i in arr.length() - 1 downTo maxOf(0, arr.length() - 8)) {
                val o = arr.getJSONObject(i)
                append("• ").append(o.optString("c")).append("\n   → ").append(o.optString("r")).append("\n")
            }
        }
    }

    /** The one line to paste in Termux (inside Ubuntu). It saves the secret token for the bridge. */
    private fun copySetupCommand() {
        val token = Bridge.token(this)
        val cmd = "mkdir -p ~/.blaster && echo $token > ~/.blaster/token && chmod 600 ~/.blaster/token && echo Blaster token saved"
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Blaster setup", cmd))
        toast("Copied. Paste it in Termux (inside Ubuntu) and press Enter.")
    }

    private fun termuxHelp() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Connect Claude (one-time setup)")
            .setMessage(
                "Claude Code runs in Termux and controls the phone through Blaster.\n\n" +
                "1) Install Termux from F-Droid (not the Play Store).\n\n" +
                "2) In Termux:\n   pkg update && pkg install proot-distro git\n   proot-distro install ubuntu\n   proot-distro login ubuntu\n\n" +
                "3) Inside Ubuntu:\n   apt update && apt install -y nodejs npm git\n   npm install -g @anthropic-ai/claude-code\n   claude   (log in once, then type /exit)\n\n" +
                "4) Get the bridge:\n   git clone https://github.com/Vigneshh38/Blaster\n   bash Blaster/termux-bridge/setup.sh\n\n" +
                "5) Tap \"Connect Claude: copy the Termux setup command\" here, paste it in Ubuntu, press Enter.\n\n" +
                "6) Start it:  blaster-bridge\n   Keep Termux open in the background. Set Termux battery to \"Unrestricted\"."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun plusKeyHelp() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Plus Key not detected")
            .setMessage(
                "OnePlus does not send the Plus Key to other apps. Other ways to open PhonePilot fast:\n\n" +
                "1) Quick Settings tile (easiest): swipe down twice → tap ✏️ edit → drag \"PhonePilot\" into your tiles.\n\n" +
                "2) Plus Key with Tasker + Shizuku (no root):\n" +
                "  • Install Shizuku and start it with wireless debugging.\n" +
                "  • Tasker → Profile → Event → Logcat Entry → record a Plus Key press (component KEYLOG_OplusKeyEventUtil).\n" +
                "  • Task → Send Intent → Action: com.vignesh.phonepilot.LISTEN, Target: Activity.\n\n" +
                "3) Tap or long-press the floating 🎙 bubble."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
