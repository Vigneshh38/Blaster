package com.vignesh.phonepilot

import android.content.Context

/** Small saved settings (history, Plus Key, bridge token, "ask before sensitive actions"). */
object Prefs {
    private const val PREFS = "phonepilot"

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun askBeforeSensitive(ctx: Context) = prefs(ctx).getBoolean("confirm_sensitive", true)
    fun setAskBeforeSensitive(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean("confirm_sensitive", v).apply()
}
