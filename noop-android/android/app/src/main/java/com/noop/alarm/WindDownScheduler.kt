package com.noop.alarm

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.noop.NoopApplication
import com.noop.R
import com.noop.domain.appLaunchIntent
import com.noop.domain.GooseSessionClocks
import com.noop.sample.inSample
import java.security.MessageDigest
import java.util.Calendar
import java.util.UUID

/**
 * The wind-down nudge (#207) — a gentle, NON-safety-critical evening local notification.
 *
 * Deliberately INEXACT: a missed wind-down nudge costs nothing, so we use a single inexact
 * alarm (no exact-alarm permission needed) rather than the privileged primitive the wake alarm uses.
 * The nudge minute is derived from the user's earliest wake time via [WindDownStore.nudgeAt], the same
 * [WindDownPlan] formula the sleep planner shows.
 *
 * The fired notification is low-key (default importance, no full-screen, no DND bypass) — it's a
 * suggestion, not an alarm.
 */
object WindDownScheduler {

    private const val REQUEST_CODE = 7311
    const val ACTION_NUDGE = "com.noop.alarm.action.WIND_DOWN_NUDGE"
    const val CHANNEL_ID = "noop_wind_down"
    private const val NOTIF_ID = 4311

    private data class Plan(
        val need: Int, val tier: Int, val lead: Int, val wake: Int, val overrides: Map<Int, Int>,
        val zone: String, val generation: Long,
    ) {
        fun fingerprint(): String {
            val fields = listOf(need, tier, lead, wake, zone, generation) + (1..7).map { overrides[it] }
            val bytes = MessageDigest.getInstance("SHA-256").digest(fields.joinToString("|").toByteArray())
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }

    private fun capture(context: Context, wind: WindDownStore, wake: Int, overrides: Map<Int, Int>) = Plan(
        wind.tonightMinutes, wind.tierPercent, wind.leadMinutes, wake, overrides.toSortedMap(),
        GooseSessionClocks.current().zone.id, NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 0L,
    )

    private fun currentPlan(context: Context, wind: WindDownStore): Plan {
        val alarm = SmartAlarmStore.from(context)
        return capture(context, wind, alarm.targetMinutes, alarm.targetOverrides)
    }

    /**
     * Schedule (or reschedule) the daily nudge at the minute derived from [wakeMinutes]. Cancels any
     * prior schedule first so a settings change doesn't stack two nudges. No-op'd by the caller when
     * the nudge is disabled (it calls [cancel] instead). The sample arms none: an alarm is the whole app's.
     */
    @Synchronized
    fun schedule(
        context: Context,
        store: WindDownStore,
        wakeMinutes: Int,
        perDayWake: Map<Int, Int> = emptyMap(),
    ) {
        if (inSample()) return
        val read = GooseSessionClocks.current().capture()
        if (read.isSample) return
        val plan = capture(context, store, wakeMinutes, perDayWake)
        val revision = UUID.randomUUID().toString()
        val alarm = context.getSystemService(AlarmManager::class.java)
        // Resolve against the actual wake date, including the offset change that night.
        val nudges = mutableMapOf<Int, Long>()
        for (offset in 0L..9L) {
            val day = read.civilDate.plusDays(offset)
            val weekday = day.dayOfWeek.value % 7 + Calendar.SUNDAY
            val pin = if (plan.overrides.isEmpty()) 0 else weekday
            val minute = plan.overrides[weekday] ?: plan.wake
            if (minute !in 0 until 1_440) continue
            val wake = day.atTime(minute / 60, minute % 60).atZone(read.zone)
            val bed = WindDownPlan.bedBy(wake, plan.need, plan.tier)
            val at = WindDownPlan.reminder(bed, plan.lead).toInstant()
            if (at > read.instant) nudges.putIfAbsent(pin, at.toEpochMilli())
        }
        if (inSample() || plan != capture(context, store, wakeMinutes, perDayWake)) return
        cancel(context)
        if (!receipts(context).edit().putString("scheduled", revision).putString("plan", plan.fingerprint()).commit()) return
        for ((pin, at) in nudges) {
            if (inSample()) return
            alarm.set(AlarmManager.RTC, at, nudgePendingIntent(context, pin, revision, at))
        }
    }

    private fun receipts(context: Context) = context.getSharedPreferences("wind_down_delivery", Context.MODE_PRIVATE)

    /** A callback consumes only this registration. Re-arming invalidates every old broadcast. */
    @Synchronized
    internal fun receive(context: Context, intent: Intent) {
        if (inSample() || GooseSessionClocks.current().capture().isSample) return
        val wind = WindDownStore.from(context)
        if (!wind.enabled) return
        val revision = intent.getStringExtra("revision")
        val saved = receipts(context)
        if (revision == null) {
            // Upgrade from a repeating alarm without a receipt.
            reschedule(context)
            return
        }
        if (revision != saved.getString("scheduled", null)) return
        val at = intent.getLongExtra("at", -1L)
        val now = GooseSessionClocks.current().nowMs()
        if (at <= 0 || at > now || !saved.edit().remove("scheduled").commit()) return
        try {
            val plan = currentPlan(context, wind)
            if (saved.getString("plan", null) == plan.fingerprint() && now - at < maxOf(1, plan.lead) * 60_000L) {
                fireNotification(context)
            }
        } finally {
            reschedule(context)
        }
    }

    /**
     * Re-arm the nudge from the stored wake times while it is on: after a reboot, after the ledger moves tonight's
     * need, and after every fire, so a clocks-change night's wall-clock offset never outlives that night (R5-02 B1).
     */
    fun reschedule(context: Context) {
        if (inSample()) return
        val wind = WindDownStore.from(context)
        if (!wind.enabled) return
        // #1858: the per-day overrides ride along, or seven weekday nudges collapse to one on the default wake time.
        val alarm = SmartAlarmStore.from(context)
        schedule(context, wind, alarm.targetMinutes, alarm.targetOverrides)
    }

    /** Cancel every shape the nudge can be scheduled in — the single daily one AND all seven weekday
     *  pins. Unconditional on purpose: the caller does not always know which shape is live, and a
     *  cancel that misses one leaves a reminder firing at a time the user has already changed. Never from the
     *  sample: what it would cancel is the user's own nudge. */
    @Synchronized
    fun cancel(context: Context) {
        if (inSample()) return
        receipts(context).edit().remove("scheduled").remove("plan").commit()
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(nudgePendingIntent(context))
        for (weekday in 1..7) am.cancel(nudgePendingIntent(context, weekday))
    }

    /** Raise the low-key nudge notification. Called from [WindDownReceiver]. */
    internal fun fireNotification(context: Context) {
        if (inSample() || !WindDownStore.from(context).enabled) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        ensureChannel(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return
        runCatching {
            val open = PendingIntent.getActivity(
                context, 0, appLaunchIntent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_goose)
                .setColor(com.noop.notif.gooseNotifAccentColor(context))
                .setContentTitle("Time to wind down")
                .setContentText("Your planned bedtime is approaching.")
                .setContentIntent(open)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .build()
            if (!inSample() && WindDownStore.from(context).enabled && manager.areNotificationsEnabled()) manager.notify(NOTIF_ID, n)
        }
    }

    /** [weekday] null = the single daily nudge; 1..7 = that weekday's own pin, on its own request code
     *  so the seven do not collide with each other or with the daily one. */
    private fun nudgePendingIntent(context: Context, weekday: Int? = null, revision: String? = null, at: Long = 0): PendingIntent {
        val intent = Intent(context, WindDownReceiver::class.java).setAction(ACTION_NUDGE)
            .putExtra("revision", revision).putExtra("at", at)
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE + (weekday ?: 0), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Wind-down nudge", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "An optional evening reminder to start winding down before bed."
                    setShowBadge(false)
                },
            )
        }
    }

    /**
     * Move a `Calendar.DAY_OF_WEEK` by [shift] days, wrapping through the week end (1=Sun…7=Sat).
     *
     * [shift] is normally 0 or -1 — an early wake puts its wind-down on the previous evening — but the
     * arithmetic is general so a long sleep-need plus lead cannot produce an out-of-range weekday.
     */
    internal fun shiftWeekday(weekday: Int, shift: Int): Int =
        Math.floorMod(weekday - 1 + shift, 7) + 1

    /**
     * The next time [minuteOfDay] falls on [weekday] (Calendar 1=Sun…7=Sat) — the anchor for a weekly
     * repeat. Walks forward at most seven days, so today counts only if the minute is still ahead.
     *
     * `internal` so the day/time arithmetic is unit-testable without an AlarmManager, which is the whole
     * of what could go wrong here.
     */
    internal fun nextWeeklyOccurrence(
        minuteOfDay: Int,
        weekday: Int,
        now: Calendar = Calendar.getInstance(),
    ): Calendar {
        val cal = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
            set(Calendar.MINUTE, minuteOfDay % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        var guard = 0
        while ((cal.get(Calendar.DAY_OF_WEEK) != weekday || cal.timeInMillis <= now.timeInMillis) &&
            guard < 8
        ) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
            guard++
        }
        return cal
    }

}

/** Receives the wind-down nudge alarm, raises the reminder notification and re-arms the next one from the wall
 *  clock (R5-02 B1). [SmartAlarmBootReceiver] re-arms after a reboot. Not exported. */
class WindDownReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != WindDownScheduler.ACTION_NUDGE) return
        WindDownScheduler.receive(context, intent)
    }
}
