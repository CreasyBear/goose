package com.noop.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import com.noop.R
import com.noop.domain.appLaunchIntent
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample

/** Posts the scheduled wake notification using the sound and DND settings of the phone wake channel. */
class SmartAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_DISMISS -> {
                runCatching {
                    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    mgr.cancel(NOTIF_ID)
                }
                return
            }
            SmartAlarmScheduler.ACTION_FIRE -> Unit
            else -> return
        }
        val smart = intent.getBooleanExtra(SmartAlarmScheduler.EXTRA_SMART, false)

        val store = SmartAlarmStore.from(context)
        val now = System.currentTimeMillis()
        val deadlineMs = store.scheduledDeadlineMs
        val verdict = SmartWake.fireVerdict(now, store.scheduledWindowStartMs, deadlineMs, store.lastFiredDeadlineMs)
        if (verdict != SmartWake.FireVerdict.RING) return
        if (deadlineMs > 0L) {
            store.lastFiredDeadlineMs = deadlineMs
            // The read-back is a record, never a reason not to ring.
            runCatching {
                val device = store.watchDeviceFor(deadlineMs) ?: (context.applicationContext as? com.noop.NoopApplication)?.activeDeviceId
                if (device != null) store.saveReadback(device, store.readbackFor(deadlineMs, now, smart))
            }
        }
        store.scheduledDeadlineMs = 0L
        store.scheduledWindowStartMs = 0L
        runCatching { if (store.enabled) SmartAlarmScheduler.arm(context, store, afterFire = true) }

        wakeChannel(context)
        runCatching {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(NOTIF_ID, buildNotification(context, smart))
        }
    }

    private fun buildNotification(context: Context, smart: Boolean): Notification {
        val fullScreen = PendingIntent.getActivity(
            context,
            0,
            appLaunchIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val dismissIntent = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, SmartAlarmReceiver::class.java).setAction(ACTION_DISMISS),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = "Good morning"
        val body = if (smart) {
            "You're in a lighter sleep phase. Time to wake up."
        } else {
            "Your wake window has ended. Time to get up."
        }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_goose)
            .setColor(com.noop.notif.gooseNotifAccentColor(context))
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(fullScreen)
            .setFullScreenIntent(fullScreen, true)
            .addAction(0, context.getString(R.string.smart_alarm_dismiss), dismissIntent)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "noop_smart_alarm_wake"
        const val ACTION_DISMISS = "com.noop.alarm.DISMISS"
        private const val NOTIF_ID = 4307

        private fun wakeChannel(context: Context): NotificationChannel {
            val mgr = context.getSystemService(NotificationManager::class.java)
            mgr.getNotificationChannel(CHANNEL_ID)?.let { return it }
            val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.smart_alarm_wake_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "The phone wake alarm goose fires inside your chosen wake window."
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 600, 400, 600, 400, 600)
                if (mgr.isNotificationPolicyAccessGranted) setBypassDnd(true)
                if (alarmSound != null) {
                    setSound(
                        alarmSound,
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                }
            }
            mgr.createNotificationChannel(channel)
            return mgr.getNotificationChannel(CHANNEL_ID)
        }

        internal fun soundStatus(context: Context): String {
            if (inSample()) return NOT_IN_SAMPLE
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = wakeChannel(context)
            return when {
                !manager.areNotificationsEnabled() || channel.importance == NotificationManager.IMPORTANCE_NONE ->
                    "Phone alarm notifications are blocked."
                channel.importance < NotificationManager.IMPORTANCE_DEFAULT || channel.sound == null ->
                    "The phone alarm channel is silent."
                manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE ->
                    "Do Not Disturb is set to total silence."
                channel.canBypassDnd() -> "The phone alarm channel allows Do Not Disturb bypass."
                else -> "Alarm sound follows your Do Not Disturb settings for alarms."
            }
        }
    }
}
