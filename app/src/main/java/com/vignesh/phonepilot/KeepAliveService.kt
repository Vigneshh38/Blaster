package com.vignesh.phonepilot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/**
 * Keeps Blaster awake with a small silent "Blaster is ready" notification.
 * Without it, phones like OnePlus freeze the app in the background, and the Termux bridge sees
 * "Blaster did not answer". Android does not freeze apps that show an ongoing notification like this.
 */
class KeepAliveService : Service() {

    companion object {
        private const val NOTIF_ID = 7702
        private const val CHANNEL = "keepalive"

        fun enabled(ctx: Context) = Prefs.prefs(ctx).getBoolean("keep_alive", true)
        fun setEnabled(ctx: Context, v: Boolean) = Prefs.prefs(ctx).edit().putBoolean("keep_alive", v).apply()

        /** Call while an app screen is open (Android only lets apps start this from the foreground). */
        fun start(ctx: Context) {
            runCatching { ctx.startForegroundService(Intent(ctx, KeepAliveService::class.java)) }
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, KeepAliveService::class.java)) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: Exception) {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Keep Blaster awake", NotificationManager.IMPORTANCE_MIN))
        }
        val open = PendingIntent.getActivity(this, 2, Intent(this, ChatActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Blaster is ready")
            .setContentText("Keeps the link to Claude awake. Turn off in Blaster ⚙ setup.")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
