package com.noop.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Re-arms the guaranteed wake alarm after a device reboot (#207).
 *
 * AlarmManager schedules are cleared by a restart, so without this a phone that reboots overnight
 * would silently drop the alarm — exactly the failure the safety guarantee exists to prevent. On
 * LOCKED_BOOT_COMPLETED (before the first unlock, once the manifest marks this receiver directBootAware),
 * BOOT_COMPLETED and the OEM "quick boot" variant we re-schedule the SAME persisted hard deadline via
 * [SmartAlarmScheduler.rearmPersisted], which no-ops if the alarm is disabled or already past.
 */
class SmartAlarmBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            // A9: before the first unlock only the alarm, which lives in device-protected storage, can re-arm.
            // Re-arming again on BOOT_COMPLETED replaces the same PendingIntent, so the alarm is never doubled.
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> runCatching { rearm(context) }
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                runCatching { rearm(context) }
                // Re-schedule the (non-critical) wind-down nudge too — inexact repeating alarms are
                // cleared by a reboot on many OEMs, so re-arm from the user's earliest wake time.
                runCatching { WindDownScheduler.reschedule(context) }
            }
        }
    }

    /** The stored alarm first, which needs nothing worked out, and then the one by the settings if they say another. */
    private fun rearm(context: Context) {
        val store = SmartAlarmStore.from(context)
        SmartAlarmScheduler.rearmPersisted(context, store)
        if (SmartAlarmScheduler.followSettings(context, store)) store.markRearmedAfterBoot(store.scheduledDeadlineMs)
    }
}
