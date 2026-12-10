package com.vignesh.phonepilot

import android.app.Notification
import android.app.Person
import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the last ~200 notifications (WhatsApp, SMS, mail, apps) in memory on the phone, so Claude can
 * answer "what did Jeeva say?" or "any important messages?". Nothing is saved to disk.
 * One-time codes (OTPs, PINs) are hidden before anything is given to Claude.
 * The user must allow it once: Settings → Notification access → PhonePilot.
 */
class NotifListener : NotificationListenerService() {

    data class Item(val key: String, val time: Long, val pkg: String, val app: String, val title: String, val text: String)

    companion object {
        private const val MAX = 200
        private val items = ArrayList<Item>()
        @Volatile var connected = false
            private set

        private val secret = Regex("\\b(otp|one[- ]time|verification|security code|passcode|password|pin|cvv|login code|auth)\\b", RegexOption.IGNORE_CASE)
        private val digits = Regex("\\b\\d{4,8}\\b")

        fun isEnabled(ctx: Context): Boolean =
            Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")?.contains(ctx.packageName) == true

        private fun mask(text: String) = if (secret.containsMatchIn(text)) digits.replace(text, "••••") else text

        /** Newest first. app/contains filter by words (case-insensitive). */
        fun query(ctx: Context, app: String?, contains: String?, limit: Int, hours: Int): String {
            if (!isEnabled(ctx)) return "ERROR: Notification access is off. Tell the user to open the PhonePilot app and tap 'Allow notification access'."
            val since = System.currentTimeMillis() - hours.coerceIn(1, 72) * 3_600_000L
            val list = synchronized(items) { items.toList() }
                .filter { it.time >= since }
                .filter { app.isNullOrBlank() || it.app.contains(app, true) || it.pkg.contains(app, true) }
                .filter { contains.isNullOrBlank() || it.title.contains(contains, true) || it.text.contains(contains, true) }
                .sortedByDescending { it.time }
                .take(limit.coerceIn(1, 40))
            if (list.isEmpty()) {
                return if (!connected) "No notifications yet (the listener is still starting; it only sees notifications that arrive after it starts)."
                else "No matching notifications in the last $hours hours."
            }
            val f = SimpleDateFormat("EEE h:mm a", Locale.ENGLISH)
            return list.joinToString("\n") { "[${f.format(Date(it.time))}] ${it.app} — ${it.title}: ${mask(it.text)}" }.take(6000)
        }
    }

    override fun onListenerConnected() {
        connected = true
        runCatching { activeNotifications?.forEach { add(it) } }
    }

    override fun onListenerDisconnected() { connected = false }

    override fun onNotificationPosted(sbn: StatusBarNotification) { add(sbn) }

    private fun add(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (sbn.isOngoing) return            // music players, downloads, "running" notices
        val ex = n.extras ?: return
        val title = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            ?: ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = messagesText(ex)
            ?: (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val app = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName)
        val item = Item(sbn.key, sbn.postTime, sbn.packageName, app, title.trim(), text.trim().take(1500))
        synchronized(items) {
            items.removeAll { it.key == item.key }   // chats update the same notification with new messages
            items += item
            while (items.size > MAX) items.removeAt(0)
        }
    }

    /** Chat apps (WhatsApp, Telegram, Messages) put the last few messages with sender names here. */
    @Suppress("DEPRECATION")
    private fun messagesText(ex: Bundle): String? {
        val arr = ex.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        val lines = arr.mapNotNull { p ->
            val b = p as? Bundle ?: return@mapNotNull null
            val text = b.getCharSequence("text")?.toString() ?: return@mapNotNull null
            val sender = b.getCharSequence("sender")?.toString()
                ?: b.getParcelable<Person>("sender_person")?.name?.toString()
            if (sender.isNullOrBlank()) text else "$sender: $text"
        }
        return lines.takeLast(8).joinToString(" | ").ifBlank { null }
    }
}
