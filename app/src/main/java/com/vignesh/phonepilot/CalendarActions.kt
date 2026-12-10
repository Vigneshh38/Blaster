package com.vignesh.phonepilot

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Reads and adds events in the phone's calendar (Google Calendar and others synced to the phone). */
class CalendarActions(private val ctx: Context) {

    /** Events from now until [days] days ahead, optionally only those whose title contains [search]. */
    fun events(days: Int, search: String?): String {
        val begin = System.currentTimeMillis() - 60 * 60_000L   // include events that started in the last hour
        val end = System.currentTimeMillis() + days.coerceIn(1, 60) * 86_400_000L
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, begin); ContentUris.appendId(it, end)
        }.build()
        val cols = arrayOf(
            CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
        )
        val day = SimpleDateFormat("EEE d MMM", Locale.ENGLISH)
        val time = SimpleDateFormat("h:mm a", Locale.ENGLISH)
        val dayUtc = SimpleDateFormat("EEE d MMM", Locale.ENGLISH).apply { timeZone = TimeZone.getTimeZone("UTC") } // all-day events are stored in UTC
        val out = ArrayList<String>()
        ctx.contentResolver.query(uri, cols, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext() && out.size < 40) {
                val title = c.getString(0) ?: "(no title)"
                if (!search.isNullOrBlank() && !title.contains(search, true)) continue
                val b = c.getLong(1); val e = c.getLong(2)
                val allDay = c.getInt(3) == 1
                val loc = c.getString(4)?.takeIf { it.isNotBlank() }?.let { " @ $it" } ?: ""
                val whenText = if (allDay) "${dayUtc.format(Date(b))} (all day)"
                    else "${day.format(Date(b))}, ${time.format(Date(b))}–${time.format(Date(e))}"
                out += "$whenText: $title$loc"
            }
        }
        return if (out.isEmpty()) "No events in the next $days day(s)${if (search.isNullOrBlank()) "" else " matching \"$search\""}."
        else out.joinToString("\n")
    }

    /** Adds an event to the main calendar, with a 10-minute reminder. */
    fun addEvent(title: String, start: Long, durationMin: Int, location: String?): String {
        val calId = primaryCalendarId() ?: return "ERROR: No calendar on this phone that I can write to."
        val v = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, start)
            put(CalendarContract.Events.DTEND, start + durationMin.coerceIn(5, 24 * 60) * 60_000L)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            if (!location.isNullOrBlank()) put(CalendarContract.Events.EVENT_LOCATION, location)
            put(CalendarContract.Events.HAS_ALARM, 1)
        }
        val uri = ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v) ?: return "ERROR: Could not add the event."
        val eventId = ContentUris.parseId(uri)
        runCatching {
            ctx.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, eventId)
                put(CalendarContract.Reminders.MINUTES, 10)
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            })
        }
        return "Added \"$title\" on ${Schedules.fmt(start)} for $durationMin minutes."
    }

    private fun primaryCalendarId(): Long? {
        val cols = arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY)
        val sel = "${CalendarContract.Calendars.VISIBLE} = 1 AND ${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}"
        var first: Long? = null
        ctx.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, cols, sel, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                if (first == null) first = id
                if (c.getInt(1) == 1) return id
            }
        }
        return first
    }
}
