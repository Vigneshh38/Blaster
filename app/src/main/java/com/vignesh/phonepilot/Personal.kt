package com.vignesh.phonepilot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * What makes Blaster "yours":
 *  - memory: facts about you ("Amma = contact 'Amma Jio'", "I wake up at 6:30") that Claude reads every time
 *  - history: past commands and answers (for the chat screen and for follow-ups like "send it to him too")
 *  - voice language: English (India) or Tamil
 * Everything stays in this app's private storage on the phone.
 */
object Personal {

    private const val MAX_FACTS = 200
    private const val MAX_HISTORY = 200
    /** Commands newer than this count as "the same conversation" for follow-ups. */
    private const val FOLLOW_UP_MS = 20 * 60_000L

    // ------------------------------------------------------------------ memory

    fun facts(ctx: Context): List<String> {
        val arr = runCatching { JSONArray(Prefs.prefs(ctx).getString("memory", "[]")) }.getOrElse { JSONArray() }
        return (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
    }

    fun setFacts(ctx: Context, list: List<String>) {
        val clean = list.map { it.trim() }.filter { it.isNotEmpty() }.distinct().takeLast(MAX_FACTS)
        Prefs.prefs(ctx).edit().putString("memory", JSONArray(clean).toString()).apply()
    }

    /** Adds a fact. If it says the same thing as an old fact (same start), the old one is replaced. */
    fun remember(ctx: Context, fact: String): String {
        val f = fact.trim().removePrefix("-").trim()
        if (f.isEmpty()) return "Nothing to remember."
        val list = facts(ctx).toMutableList()
        if (list.any { it.equals(f, ignoreCase = true) }) return "I already know that."
        list += f
        setFacts(ctx, list)
        return "Remembered: $f"
    }

    /** Removes every fact containing the given words. */
    fun forget(ctx: Context, words: String): String {
        val w = words.trim()
        if (w.isEmpty()) return "Say what to forget."
        val list = facts(ctx)
        val keep = list.filterNot { it.contains(w, ignoreCase = true) }
        if (keep.size == list.size) return "No saved fact contains \"$w\". Saved facts: ${list.joinToString(" | ").take(600)}"
        setFacts(ctx, keep)
        return "Forgot ${list.size - keep.size} fact(s) containing \"$w\"."
    }

    // ------------------------------------------------------------------ history

    data class Turn(val command: String, val answer: String, val time: Long, val source: String)

    fun history(ctx: Context): List<Turn> {
        val arr = runCatching { JSONArray(Prefs.prefs(ctx).getString("history", "[]")) }.getOrElse { JSONArray() }
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { Turn(it.optString("c"), it.optString("r"), it.optLong("t"), it.optString("s", "voice")) }
        }
    }

    fun addHistory(ctx: Context, command: String, answer: String, source: String) {
        val p = Prefs.prefs(ctx)
        val arr = runCatching { JSONArray(p.getString("history", "[]")) }.getOrElse { JSONArray() }
        arr.put(JSONObject().put("c", command).put("r", answer).put("t", System.currentTimeMillis()).put("s", source))
        while (arr.length() > MAX_HISTORY) arr.remove(0)
        p.edit().putString("history", arr.toString()).apply()
    }

    fun clearHistory(ctx: Context) = Prefs.prefs(ctx).edit().putString("history", "[]").apply()

    /** The last few turns of the current conversation (for "send it to him too"). */
    fun recentTurns(ctx: Context, max: Int = 6): List<Turn> {
        val now = System.currentTimeMillis()
        val all = history(ctx)
        // Walk back while turns are close together (a gap > FOLLOW_UP_MS starts a new conversation).
        val out = ArrayList<Turn>()
        var last = now
        for (t in all.asReversed()) {
            if (last - t.time > FOLLOW_UP_MS || out.size >= max) break
            out += t
            last = t.time
        }
        return out.asReversed()
    }

    // ------------------------------------------------------------------ language

    /** "en-IN" or "ta-IN". */
    fun voiceLanguage(ctx: Context): String = Prefs.prefs(ctx).getString("voice_lang", "en-IN") ?: "en-IN"
    fun setVoiceLanguage(ctx: Context, tag: String) = Prefs.prefs(ctx).edit().putString("voice_lang", tag).apply()

    // ------------------------------------------------------------------ context sent to Claude

    /** Everything Claude should know before doing a command. */
    fun context(ctx: Context, source: String): JSONObject {
        val tz = TimeZone.getDefault()
        val now = SimpleDateFormat("EEEE d MMMM yyyy, h:mm a", Locale.ENGLISH).format(Date())
        val recent = JSONArray()
        recentTurns(ctx).forEach { recent.put(JSONObject().put("user", it.command).put("you", it.answer)) }
        return JSONObject()
            .put("now", "$now (${tz.id})")
            .put("source", source)
            .put("voice_language", voiceLanguage(ctx))
            .put("memory", JSONArray(facts(ctx)))
            .put("recent", recent)
    }
}
