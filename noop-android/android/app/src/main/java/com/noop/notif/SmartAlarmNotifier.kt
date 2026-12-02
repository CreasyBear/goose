package com.noop.notif

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.noop.R
import com.noop.ui.NotifPrefs
import com.noop.ui.appLaunchIntent

/** Mirrors the strap alarm without inheriting audio from the legacy shared channel. */
object SmartAlarmNotifier {
    private const val CHANNEL_ID = "goose_wrist_alarm_mirror"
    private const val NOTIF_ID = 4204 // 4201 = connection, 4202 = illness, 4203 = inactivity

    @SuppressLint("MissingPermission")
    fun onFired(context: Context) {
        if (!NotifPrefs.getBool(context, NotifPrefs.MASTER, false)) return
        runCatching {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
            if (mirrorChannel(context).importance == NotificationManager.IMPORTANCE_NONE) return
            val openApp = PendingIntent.getActivity(
                context,
                6,
                appLaunchIntent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_goose)
                .setColor(com.noop.notif.gooseNotifAccentColor(context))
                .setContentTitle(context.getString(R.string.smart_alarm_title))
                .setContentText(context.getString(R.string.smart_alarm_body))
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            NotificationManagerCompat.from(context).notify(NOTIF_ID, n)
        }
    }

    private fun mirrorChannel(context: Context): NotificationChannel {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.getNotificationChannel(CHANNEL_ID)?.let { return it }
        val legacy = manager.getNotificationChannel("noop_smart_alarm")
        val importance = minOf(NotificationManager.IMPORTANCE_LOW, legacy?.importance ?: NotificationManager.IMPORTANCE_LOW)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Smart alarm (strap)", importance).apply {
            description = "Your wake-up smart alarm went off on the strap."
            setSound(null, null)
            enableVibration(false)
        })
        return manager.getNotificationChannel(CHANNEL_ID)
    }
}
