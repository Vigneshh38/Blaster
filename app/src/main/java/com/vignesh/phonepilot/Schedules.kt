package com.vignesh.phonepilot

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Reminders ("remind me at 5 to call Amma") and routines ("every day at 7 AM give me a briefing").
 * Both use Android's AlarmManager, so they fire on time even when the screen is off.
 * A routine runs its command through Claude like a normal command; the answer is spoken and shown
 * as a notification.
 */
object Schedules {

    data class Reminder(val id: Int, val text: String, val at: Long)
    data class Routine(val id: Int, val name: String, val hour: Int, val minute: Int, val days: Set<Int>, val command: String)

    const val ACTION_REMINDER = "com.vignesh.phonepilot.REMINDER"
    const val ACTION_ROUTINE = "com.vignesh.phonepilot.ROUTINE"

    private val dayNames = mapOf(
        "sun" to Calendar.SUNDAY, "mon" to Calendar.MONDAY, "tue" to Calendar.TUESDAY, "wed" to Calendar.WEDNESDAY,
        "thu" to Calendar.THURSDAY, "fri" to Calendar.FRIDAY, "sat" to Calendar.SATURDAY,
    )
    private val allDays = (1..7).toSet()

    // ------------------------------------------------------------------ time helpers

    /** "2026-12-10 17:30" → millis (phone's time zone), or null. */
    fun parseTime(s: String): Long? {
        val t = s.trim().replace('T', ' ')
        for (f in listOf("yyyy-MM-dd HH:mm", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd")) {
            runCatching { SimpleDateFormat(f, Locale.ENGLISH).apply { isLenient = false }.parse(t) }.getOrNull()?.let { return it.time }
        }
        return null
    }

    fun fmt(t: Long): String = SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH).format(Date(t))

    /** "daily", "weekdays", "weekends", or "mon,wed,fri". */
    fun parseDays(s: String): Set<Int>? {
        val t = s.trim().lowercase()
        return when (t) {
            "", "daily", "every day", "everyday" -> allDays
            "weekdays" -> setOf(2, 3, 4, 5, 6)
            "weekends" -> setOf(1, 7)
            else -> t.split(',', ' ', ';').filter { it.isNotBlank() }
                .map { dayNames[it.take(3)] ?: return null }.toSet().ifEmpty { null }
        }
    }

    private fun daysText(d: Set<Int>): String = when (d) {
        allDays -> "daily"
        setOf(2, 3, 4, 5, 6) -> "weekdays"
        setOf(1, 7) -> "weekends"
        else -> d.sorted().joinToString(",") { n -> dayNames.entries.first { it.value == n }.key }
    }

    fun describe(r: Routine) = "#${r.id} ${r.name}: %02d:%02d %s → \"${r.command}\"".format(r.hour, r.minute, daysText(r.days))
    fun describe(r: Reminder) = "#${r.id} ${fmt(r.at)}: ${r.text}"

    fun nextRun(r: Routine, from: Long = System.currentTimeMillis()): Long {
        val c = Calendar.getInstance().apply {
            timeInMillis = from
            set(Calendar.HOUR_OF_DAY, r.hour); set(Calendar.MINUTE, r.minute); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        repeat(8) {
            if (c.timeInMillis > from + 30_000 && c.get(Calendar.DAY_OF_WEEK) in r.days) return c.timeInMillis
            c.add(Calendar.DAY_OF_YEAR, 1)
        }
        return c.timeInMillis
    }

    // ------------------------------------------------------------------ storage

    private fun nextId(ctx: Context): Int {
        val p = Prefs.prefs(ctx)
        val id = p.getInt("sched_next_id", 1)
        p.edit().putInt("sched_next_id", id + 1).apply()
        return id
    }

    fun reminders(ctx: Context): List<Reminder> {
        val arr = runCatching { JSONArray(Prefs.prefs(ctx).getString("reminders", "[]")) }.getOrElse { JSONArray() }
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { Reminder(it.getInt("id"), it.optString("text"), it.getLong("at")) }
        }.sortedBy { it.at }
    }

    private fun saveReminders(ctx: Context, list: List<Reminder>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("text", it.text).put("at", it.at)) }
        Prefs.prefs(ctx).edit().putString("reminders", arr.toString()).apply()
    }

    fun routines(ctx: Context): List<Routine> {
        val arr = runCatching { JSONArray(Prefs.prefs(ctx).getString("routines", "[]")) }.getOrElse { JSONArray() }
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o ->
                val days = o.optJSONArray("days")?.let { d -> (0 until d.length()).map { d.getInt(it) }.toSet() } ?: allDays
                Routine(o.getInt("id"), o.optString("name"), o.getInt("h"), o.getInt("m"), days, o.optString("cmd"))
            }
        }
    }

    private fun saveRoutines(ctx: Context, list: List<Routine>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("h", it.hour).put("m", it.minute)
                .put("days", JSONArray(it.days.sorted())).put("cmd", it.command))
        }
        Prefs.prefs(ctx).edit().putString("routines", arr.toString()).apply()
    }

    // ------------------------------------------------------------------ public API (used by tools and the app)

    fun addReminder(ctx: Context, text: String, at: Long): String {
        if (at < System.currentTimeMillis() + 5_000) return "That time is in the past. Pick a future time."
        val r = Reminder(nextId(ctx), text.trim(), at)
        saveReminders(ctx, reminders(ctx) + r)
        schedule(ctx, ACTION_REMINDER, r.id, at)
        return "Reminder set for ${fmt(at)}: ${r.text}"
    }

    fun cancelReminder(ctx: Context, id: Int): String {
        val list = reminders(ctx)
        val r = list.firstOrNull { it.id == id } ?: return "No reminder #$id."
        saveReminders(ctx, list - r)
        cancel(ctx, ACTION_REMINDER, id)
        return "Cancelled reminder: ${r.text}"
    }

    fun addRoutine(ctx: Context, name: String, hour: Int, minute: Int, days: Set<Int>, command: String): String {
        if (hour !in 0..23 || minute !in 0..59) return "Time must be HH:MM in 24-hour format."
        if (command.isBlank()) return "The routine needs a command to run."
        val r = Routine(nextId(ctx), name.ifBlank { command.take(30) }, hour, minute, days, command.trim())
        saveRoutines(ctx, routines(ctx) + r)
        val next = nextRun(r)
        schedule(ctx, ACTION_ROUTINE, r.id, next)
        return "Routine saved: ${describe(r)}. Next run: ${fmt(next)}."
    }

    fun deleteRoutine(ctx: Context, id: Int): String {
        val list = routines(ctx)
        val r = list.firstOrNull { it.id == id } ?: return "No routine #$id."
        saveRoutines(ctx, list - r)
        cancel(ctx, ACTION_ROUTINE, id)
        return "Deleted routine: ${r.name}"
    }

    fun listAll(ctx: Context): String {
        val rem = reminders(ctx); val rou = routines(ctx)
        return buildString {
            append("Reminders: ").append(if (rem.isEmpty()) "none" else rem.joinToString("; ") { describe(it) })
            append("\nRoutines: ").append(if (rou.isEmpty()) "none" else rou.joinToString("; ") { describe(it) })
        }
    }

    /** After a reboot or app update every alarm must be set again. */
    fun rescheduleAll(ctx: Context) {
        val now = System.currentTimeMillis()
        val (past, future) = reminders(ctx).partition { it.at <= now }
        past.forEach { Notifier.show(ctx, "⏰ Missed reminder (${fmt(it.at)})", it.text) }
        if (past.isNotEmpty()) saveReminders(ctx, future)
        future.forEach { schedule(ctx, ACTION_REMINDER, it.id, it.at) }
        routines(ctx).forEach { schedule(ctx, ACTION_ROUTINE, it.id, nextRun(it)) }
    }

    // ------------------------------------------------------------------ firing

    fun fire(ctx: Context, action: String, id: Int) {
        when (action) {
            ACTION_REMINDER -> {
                val r = reminders(ctx).firstOrNull { it.id == id } ?: return
                saveReminders(ctx, reminders(ctx).filter { it.id != id })
                Notifier.show(ctx, "⏰ Reminder", r.text)
                AgentService.instance?.voice?.speak("Reminder: ${r.text}")
            }
            ACTION_ROUTINE -> {
                val r = routines(ctx).firstOrNull { it.id == id } ?: return
                schedule(ctx, ACTION_ROUTINE, r.id, nextRun(r))   // next time
                val svc = AgentService.instance
                when {
                    svc == null -> Notifier.show(ctx, "Routine \"${r.name}\" skipped", "Turn on PhonePilot in Accessibility so routines can run.")
                    !svc.runCommand(r.command, "routine") ->
                        // Busy with another command: try once more in 2 minutes.
                        scheduleOnce(ctx, ACTION_ROUTINE, r.id, System.currentTimeMillis() + 120_000)
                }
            }
        }
    }

    // ------------------------------------------------------------------ AlarmManager

    private fun pending(ctx: Context, action: String, id: Int, retry: Boolean = false): PendingIntent {
        val i = Intent(ctx, ScheduleReceiver::class.java).setAction(action).putExtra("id", id)
        val code = (if (action == ACTION_REMINDER) 100_000 else 200_000) + id + (if (retry) 50_000 else 0)
        return PendingIntent.getBroadcast(ctx, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun schedule(ctx: Context, action: String, id: Int, at: Long) = setAlarm(ctx, at, pending(ctx, action, id))
    private fun scheduleOnce(ctx: Context, action: String, id: Int, at: Long) = setAlarm(ctx, at, pending(ctx, action, id, retry = true))

    private fun setAlarm(ctx: Context, at: Long, pi: PendingIntent) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        try {
            if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    private fun cancel(ctx: Context, action: String, id: Int) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        am.cancel(pending(ctx, action, id))
        am.cancel(pending(ctx, action, id, retry = true))
    }
}

/** Receives the alarms above, and re-sets them after a reboot or app update. */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Schedules.rescheduleAll(ctx)
            Schedules.ACTION_REMINDER, Schedules.ACTION_ROUTINE -> Schedules.fire(ctx, intent.action!!, intent.getIntExtra("id", -1))
        }
    }
}

/** Shows Blaster's own notifications (reminders, routine answers). */
object Notifier {
    private const val CHANNEL = "blaster"

    fun show(ctx: Context, title: String, text: String) {
        if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Reminders and routines", NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, ChatActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify((System.currentTimeMillis() % 1_000_000).toInt(), n)
    }
}
