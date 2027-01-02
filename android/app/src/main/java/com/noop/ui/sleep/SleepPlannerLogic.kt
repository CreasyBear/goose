package com.noop.ui.sleep

import android.os.Build
import com.noop.core.TonightNeed
import com.noop.domain.GooseSessionClocks
import java.util.Calendar
import android.content.Context
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.biohack.format.GooseFormatter
import android.content.Intent
import androidx.lifecycle.Lifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import android.provider.Settings
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import android.net.Uri
import com.noop.alarm.WindDownPlan
import com.noop.alarm.WindDownScheduler
import com.noop.alarm.WindDownStore
import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle

internal data class GooseNextWakeWindow(
    val startMinutes: Int,
    val deadlineMinutes: Int,
    val countdownLabel: String?,
    val dayLabel: String?,
)

/**
 * Pure schedule, weekday, countdown, and wind-down arithmetic behind the planner and the wake alarm.
 *
 * Uses [SmartAlarmScheduler.nextWindowStartMinutes], [SmartAlarmScheduler.nextDeadline] and [WindDownPlan] directly so
 * the UI cannot drift from the OS AlarmManager schedule or from the wind-down nudge.
 */
internal object GooseSleepPlannerLogic {
    /** Calendar.DAY_OF_WEEK laid out Monday-first (Mon..Sun -> 2,3,4,5,6,7,1). */
    val WEEKDAY_ORDER = listOf(2, 3, 4, 5, 6, 7, 1)

    fun isWeekdaySelected(dow: Int, days: Set<Int>): Boolean =
        days.isEmpty() || dow in days

    /** Toggle one weekday while preserving empty-set == every day semantics. */
    fun toggleWeekday(dow: Int, days: Set<Int>): Set<Int> {
        if (dow !in 1..7) return days
        val next = when {
            days.isEmpty() -> (1..7).toMutableSet().also { it.remove(dow) }
            dow in days -> days.toMutableSet().also { it.remove(dow) }
            else -> days.toMutableSet().also { it.add(dow) }
        }
        return if (next.size == 7) emptySet() else next
    }

    fun weekdaySummary(days: Set<Int>): String = when {
        days.isEmpty() || days.size == 7 -> "Every day"
        days == setOf(2, 3, 4, 5, 6) -> "Weekdays"
        days == setOf(1, 7) -> "Weekends"
        else -> WEEKDAY_ORDER.filter { it in days }.joinToString(", ") { weekdayShortName(it) }
    }

    fun weekdayInitial(dow: Int): String = when (dow) {
        Calendar.SUNDAY -> "S"
        Calendar.MONDAY -> "M"
        Calendar.TUESDAY -> "T"
        Calendar.WEDNESDAY -> "W"
        Calendar.THURSDAY -> "T"
        Calendar.FRIDAY -> "F"
        Calendar.SATURDAY -> "S"
        else -> "?"
    }

    fun weekdayShortName(dow: Int): String = when (dow) {
        Calendar.SUNDAY -> "Sun"
        Calendar.MONDAY -> "Mon"
        Calendar.TUESDAY -> "Tue"
        Calendar.WEDNESDAY -> "Wed"
        Calendar.THURSDAY -> "Thu"
        Calendar.FRIDAY -> "Fri"
        Calendar.SATURDAY -> "Sat"
        else -> ""
    }

    fun deadlineMinutes(targetMinutes: Int, windowMinutes: Int): Int =
        ((targetMinutes + windowMinutes) % SmartAlarmStore.MINUTES_PER_DAY + SmartAlarmStore.MINUTES_PER_DAY) %
            SmartAlarmStore.MINUTES_PER_DAY

    /** A minute of the day, through the one time formatter. */
    fun formatClockMinutes(minutes: Int): String = GooseFormatter.time(minutesAfterMidnight = minutes)

    fun formatCountdown(deltaMs: Long): String {
        val totalMinutes = (deltaMs / 60_000L).toInt()
        if (totalMinutes < 1) return "In <1m"
        val days = totalMinutes / (24 * 60)
        val hours = (totalMinutes % (24 * 60)) / 60
        val mins = totalMinutes % 60
        val parts = buildList {
            if (days > 0) add("${days}d")
            if (hours > 0) add("${hours}h")
            if (mins > 0) add("${mins}m")
        }
        return if (parts.isEmpty()) "In <1m" else "In ${parts.joinToString(" ")}"
    }

    /**
     * Resolves the next wake window start, hard deadline, and countdown from ONE [nowMs] clock
     * instant. When [armed] is false (disabled or missing exact-alarm permission), countdown and
     * day stamp are null so the UI never promises an alarm the OS will not fire.
     */
    fun resolveNextWindow(
        nowMs: Long,
        armed: Boolean,
        weekdays: Set<Int>,
        targetMinutes: Int,
        windowMinutes: Int,
        overrides: Map<Int, Int>,
        dates: GooseDateFormats = GooseDateFormats(),
        zone: ZoneId = GooseSessionClocks.current().zone,
    ): GooseNextWakeWindow {
        val now = java.util.GregorianCalendar.from(Instant.ofEpochMilli(nowMs).atZone(zone))
        val targetForDay: (Int) -> Int = { dow -> overrides[dow] ?: targetMinutes }
        val startMin = SmartAlarmScheduler.nextWindowStartMinutes(
            now = now,
            weekdays = weekdays,
            windowMinutes = windowMinutes,
            defaultTarget = targetMinutes,
            targetForDay = targetForDay,
        )
        val deadlineMin = deadlineMinutes(startMin, windowMinutes)
        if (!armed) {
            return GooseNextWakeWindow(
                startMinutes = startMin,
                deadlineMinutes = deadlineMin,
                countdownLabel = null,
                dayLabel = null,
            )
        }
        val next = SmartAlarmScheduler.nextDeadline(
            now = now,
            weekdays = weekdays,
            windowMinutes = windowMinutes,
            afterFire = false,
            targetForDay = targetForDay,
        ) ?: return GooseNextWakeWindow(
            startMinutes = startMin,
            deadlineMinutes = deadlineMin,
            countdownLabel = null,
            dayLabel = null,
        )
        val dayStamp = dates.weekdayDayMonth(next.toInstant().atZone(next.timeZone.toZoneId()).toLocalDate())
        val countdown = formatCountdown(next.timeInMillis - nowMs)
        return GooseNextWakeWindow(
            startMinutes = startMin,
            deadlineMinutes = deadlineMin,
            countdownLabel = countdown,
            dayLabel = dayStamp,
        )
    }

    /** The next time the clock reads [minuteOfDay] after [nowMs] in [zone]: the morning the bed-by tiers plan for. */
    fun nextWakeAt(nowMs: Long, minuteOfDay: Int, zone: ZoneId): ZonedDateTime {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val today = now.toLocalDate().atTime(minuteOfDay / 60, minuteOfDay % 60).atZone(zone)
        return if (today.isAfter(now)) today else today.plusDays(1)
    }

    /**
     * The one writer of [WindDownStore.ledgerTonightMinutes]: tonight's minutes from the core, so the nudge leads the bed-by
     * Today and the planner show. A change reschedules the nudge while it is on. True when the stored value moved.
     */
    fun syncTonight(context: Context, need: TonightNeed): Boolean {
        if (isSamplePlannerMode(context)) return false
        val store = WindDownStore.from(context)
        store.updateInferredSleepNeed(need.baseMinutes.toDouble())
        if (store.ledgerTonightMinutes == need.totalMinutes) return false
        store.ledgerTonightMinutes = need.totalMinutes
        WindDownScheduler.reschedule(context)
        return true
    }

    /** Tonight as the planner plans it: the chosen tier's bed-by, the wake deadline, and whether the phone alarm is on. */
    data class Tonight(val bedBy: ZonedDateTime, val deadline: ZonedDateTime, val phoneAlarmOn: Boolean)

    /**
     * [Tonight] from the stored settings, the way the planner screen works it out (B10: one bed-by): the open wake window
     * or the next one, tonight's minutes from the ledger the app last read, and the chosen tier. Today's Sleep door and
     * More's planner row read this, so the three never disagree.
     */
    fun tonight(context: Context, nowMs: Long, zone: ZoneId = GooseSessionClocks.current().zone): Tonight {
        val alarm = SmartAlarmStore.from(context)
        val wind = WindDownStore.from(context)
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val targetFor: (Int) -> Int = { alarm.targetOverrides[it] ?: alarm.targetMinutes }
        val start = (if (alarm.enabled) openWindowStart(now, alarm.windowMinutes, alarm.weekdays, targetFor) else null)
            ?.takeUnless { rang(it, alarm.windowMinutes, alarm.lastFiredDeadlineMs) }
            ?: nextWakeAt(nowMs, resolveNextWindow(nowMs, false, alarm.weekdays, alarm.targetMinutes, alarm.windowMinutes, alarm.targetOverrides, zone = zone).startMinutes, zone)
        return Tonight(
            bedBy = WindDownPlan.bedBy(start, wind.tonightMinutes, wind.tierPercent),
            deadline = start.plusMinutes(alarm.windowMinutes.toLong()),
            phoneAlarmOn = alarm.enabled,
        )
    }

    /**
     * B3: the wake window open right now (`start <= now < deadline`), or null. Taken from
     * [SmartAlarmScheduler.nextDeadline] itself, so the weekday filter and the per-day time (#1858) are keyed on the
     * day the deadline falls on, exactly as the alarm is armed. The planner reads this window while it is open rather
     * than tomorrow's. Callers drop a window that already [rang].
     */
    fun openWindowStart(now: ZonedDateTime, windowMinutes: Int, weekdays: Set<Int>, targetFor: (Int) -> Int): ZonedDateTime? {
        val deadline = SmartAlarmScheduler.nextDeadline(java.util.GregorianCalendar.from(now), weekdays, windowMinutes, targetForDay = targetFor)
            ?: return null
        val start = Instant.ofEpochMilli(deadline.timeInMillis - windowMinutes * 60_000L).atZone(now.zone)
        return start.takeIf { !now.isBefore(it) }
    }

    /**
     * R5-02 Round 4: true when the window opening at [start] already rang ([SmartAlarmStore.lastFiredDeadlineMs], a smart
     * early fire), so the planner stops reading `Wake window open · rings by 07:00` and moves on to the next window.
     */
    fun rang(start: ZonedDateTime, windowMinutes: Int, lastFiredDeadlineMs: Long): Boolean =
        start.plusMinutes(windowMinutes.toLong()).toInstant().toEpochMilli() == lastFiredDeadlineMs
}

/** Word joiner after an en dash, so a range never breaks at its dash. */
internal const val WJ = '\u2060'

internal suspend fun runPeriodicClockWhenStarted(
    lifecycle: Lifecycle,
    intervalMs: Long = 60_000L,
    clockMs: () -> Long = System::currentTimeMillis,
    onTick: (Long) -> Unit,
) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        while (true) {
            onTick(clockMs())
            delay(intervalMs)
        }
    }
}

internal fun openExactAlarmPermissionSettings(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
