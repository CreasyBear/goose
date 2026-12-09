package com.noop.ui.sleep

import android.os.Build
import java.util.Calendar
import android.content.Context
import com.noop.ui.designsystem.GooseDateFormats
import android.content.Intent
import androidx.lifecycle.Lifecycle
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt
import android.provider.Settings
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import android.net.Uri
import com.noop.alarm.WindDownPlan
import com.noop.alarm.WindDownScheduler
import com.noop.alarm.WindDownStore
import com.noop.core.CoreSleepDebt
import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle

internal data class GooseNextWakeWindow(
    val startMinutes: Int,
    val deadlineMinutes: Int,
    val countdownLabel: String?,
    val dayLabel: String?,
)

/** One bed-by target: go to bed at [minuteOfDay] to sleep [percent]% of need before the wake; [dayShift] -1 = evening before. */
internal data class GooseBedByTier(val percent: Int, val minuteOfDay: Int, val dayShift: Int)

/** The core ledger's need in minutes, part by part. Only the ledger's own numbers: strain and nap credit are not in it. */
internal data class GooseSleepNeedBreakdown(
    val needMinutes: Int,
    val debtMinutes: Int,
    val nights: Int,
    /** Need plus debt owed: the minutes the bed-by tiers are a share of. */
    val tonightMinutes: Int,
)

/**
 * Pure schedule, weekday, countdown, and wind-down arithmetic for [GooseSleepPlannerScreen].
 *
 * Uses [SmartAlarmScheduler.nextWindowStartMinutes], [SmartAlarmScheduler.nextDeadline] and [WindDownPlan] directly so
 * the UI cannot drift from the OS AlarmManager schedule or from the wind-down nudge.
 */
internal object GooseSleepPlannerLogic {
    /** Calendar.DAY_OF_WEEK laid out Monday-first (Mon..Sun -> 2,3,4,5,6,7,1). */
    val WEEKDAY_ORDER = intArrayOf(2, 3, 4, 5, 6, 7, 1)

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

    /** A minute of the day on the phone's clock, through the one time formatter. */
    fun formatClockMinutes(minutes: Int, use24Hour: Boolean): String {
        val m = ((minutes % SmartAlarmStore.MINUTES_PER_DAY) + SmartAlarmStore.MINUTES_PER_DAY) %
            SmartAlarmStore.MINUTES_PER_DAY
        return GooseDateFormats(is24Hour = use24Hour).time(LocalTime.of(m / 60, m % 60))
    }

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
        dates: GooseDateFormats = GooseDateFormats(is24Hour = true),
    ): GooseNextWakeWindow {
        val now = Calendar.getInstance().apply { timeInMillis = nowMs }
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

    /**
     * Bed-by times `wake − need × tier` ([WindDownPlan.bedBy]) on the real timeline, so a DST night still gives exactly
     * that much sleep; each keeps the calendar day it falls on relative to the wake. B12: the wake is the next time the
     * clock reads the earliest-wake minute ([nextWakeAt]); a later weekday's override across a clock change is not
     * followed, which moves a tier by at most that night's hour.
     */
    fun bedByTiers(wake: ZonedDateTime, needMinutes: Int): List<GooseBedByTier> = WindDownPlan.TIERS.map { pct ->
        val bed = WindDownPlan.bedBy(wake, needMinutes, pct)
        GooseBedByTier(
            pct,
            bed.hour * 60 + bed.minute,
            ChronoUnit.DAYS.between(wake.toLocalDate(), bed.toLocalDate()).toInt(),
        )
    }

    /** The next time the clock reads [minuteOfDay] after [nowMs] in [zone]: the morning the bed-by tiers plan for. */
    fun nextWakeAt(nowMs: Long, minuteOfDay: Int, zone: ZoneId): ZonedDateTime {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val today = now.toLocalDate().atTime(minuteOfDay / 60, minuteOfDay % 60).atZone(zone)
        return if (today.isAfter(now)) today else today.plusDays(1)
    }

    /**
     * R5-02 B2: the one writer of [WindDownStore.ledgerTonightMinutes]: tonight's minutes from [ledger] (null without
     * one), so the nudge leads the bed-by Today and the planner show. A change reschedules the nudge while it is on.
     * True when the stored value moved.
     */
    fun syncLedgerTonight(context: Context, ledger: CoreSleepDebt.Ledger?): Boolean {
        val store = WindDownStore.from(context)
        val tonight = sleepNeedBreakdown(ledger)?.tonightMinutes
        if (store.ledgerTonightMinutes == tonight) return false
        store.ledgerTonightMinutes = tonight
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
    fun tonight(context: Context, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Tonight {
        val alarm = SmartAlarmStore.from(context)
        val wind = WindDownStore.from(context)
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val targetFor: (Int) -> Int = { alarm.targetOverrides[it] ?: alarm.targetMinutes }
        val start = (if (alarm.enabled) openWindowStart(now, alarm.windowMinutes, alarm.weekdays, targetFor) else null)
            ?.takeUnless { rang(it, alarm.windowMinutes, alarm.lastFiredDeadlineMs) }
            ?: nextWakeAt(nowMs, resolveNextWindow(nowMs, false, alarm.weekdays, alarm.targetMinutes, alarm.windowMinutes, alarm.targetOverrides).startMinutes, zone)
        return Tonight(
            bedBy = WindDownPlan.bedBy(start, wind.tonightMinutes, wind.tierPercent),
            deadline = start.plusMinutes(alarm.windowMinutes.toLong()),
            phoneAlarmOn = alarm.enabled,
        )
    }

    /** Null when there is no ledger or it carries no need, so the screen shows no invented number. */
    fun sleepNeedBreakdown(ledger: CoreSleepDebt.Ledger?): GooseSleepNeedBreakdown? {
        if (ledger == null || ledger.needMin <= 0.0) return null
        val owed = if (ledger.isDebt && !ledger.onTarget) -ledger.balanceMin else 0.0
        return GooseSleepNeedBreakdown(
            needMinutes = ledger.needMin.roundToInt(),
            debtMinutes = owed.roundToInt(),
            nights = ledger.nightCount,
            tonightMinutes = (ledger.needMin + owed).roundToInt(),
        )
    }

    fun stepWindowMinutes(current: Int, delta: Int): Int =
        (current + delta).coerceIn(SmartAlarmStore.WINDOW_MIN, SmartAlarmStore.WINDOW_MAX)

    fun stepSleepNeedMinutes(current: Int, delta: Int): Int =
        (current + delta).coerceIn(WindDownStore.SLEEP_MIN, WindDownStore.SLEEP_MAX)

    fun tierName(percent: Int): String = when (percent) {
        100 -> "Full"
        85 -> "Maintain"
        else -> "Minimum"
    }

    /** A duration that never breaks across a line: "9h 20m", "8h 00m", "45m". */
    fun hm(minutes: Int): String {
        val m = minutes.coerceAtLeast(0)
        return if (m < 60) "${m}m" else "${m / 60}h$NB${(m % 60).toString().padStart(2, '0')}m"
    }

    /** "in 43 min" up to an hour, then "in 1h 05m"; the number never leaves its unit. */
    private fun inMinutes(minutes: Long): String = if (minutes < 60) "in $minutes${NB}min" else "in ${hm(minutes.toInt())}"

    /**
     * The major's context line: what the chosen tier gives. Full states tonight's sum; the other tiers state their
     * share of it (the sum then moves to [plannerSource]).
     */
    fun plannerContext(tierPercent: Int, need: GooseSleepNeedBreakdown?, plannerNeedMinutes: Int, ledgerLoaded: Boolean): String {
        if (!ledgerLoaded) return "Reading your sleep ledger…"
        val tonight = WindDownPlan.tonightMinutes(need?.tonightMinutes, plannerNeedMinutes)
        val slept = hm(WindDownPlan.sleepMinutes(tonight, tierPercent))
        return when {
            tierPercent == WindDownPlan.FULL && need != null -> tonightSum(need)
            tierPercent == WindDownPlan.FULL -> "No sleep ledger yet · ${hm(plannerNeedMinutes)} planner need"
            need != null -> "$slept in bed · $tierPercent%${NB}of tonight's ${hm(tonight)}"
            else -> "$slept in bed · $tierPercent%${NB}of your ${hm(plannerNeedMinutes)} planner need"
        }
    }

    private fun tonightSum(need: GooseSleepNeedBreakdown): String =
        "Tonight ${hm(need.tonightMinutes)} = ${hm(need.needMinutes)} need" +
            if (need.debtMinutes > 0) " + ${hm(need.debtMinutes)} debt" else ", no debt"

    /** The major's source line: where the minutes came from. Null while the ledger is still being read. */
    fun plannerSource(tierPercent: Int, need: GooseSleepNeedBreakdown?, ledgerLoaded: Boolean): String? = when {
        !ledgerLoaded -> null
        need == null -> "Planner need · the ledger takes over after your first scored night"
        tierPercent == WindDownPlan.FULL ->
            "Need and debt from your sleep ledger · ${need.nights}$NB${if (need.nights == 1) "night" else "nights"}"
        else -> "${tonightSum(need)} · from your sleep ledger"
    }

    /** A clocks-change night between the axis ends: when it happens and the wall clock before and after. */
    data class ClockChange(val at: ZonedDateTime, val before: LocalTime, val after: LocalTime) {
        val back: Boolean get() = after.isBefore(before)
    }

    fun clockChangeBetween(start: ZonedDateTime, end: ZonedDateTime): ClockChange? {
        val t = start.zone.rules.nextTransition(start.toInstant()) ?: return null
        if (!t.instant.isBefore(end.toInstant())) return null
        return ClockChange(t.instant.atZone(start.zone), t.dateTimeBefore.toLocalTime(), t.dateTimeAfter.toLocalTime())
    }

    /**
     * The major's readout row, one case at a time: no phone alarm, no exact-alarm permission, inside the window, a
     * clocks-change night, then the evening countdown.
     */
    fun plannerReadout(
        now: ZonedDateTime,
        windowStart: ZonedDateTime,
        deadline: ZonedDateTime,
        windDown: ZonedDateTime,
        bed: ZonedDateTime,
        sleepMinutes: Int,
        phoneOn: Boolean,
        exactAllowed: Boolean,
        clockChange: ClockChange?,
        clock: (LocalTime) -> String,
    ): String {
        val ringBy = "by$NB${clock(deadline.toLocalTime())}"
        return when {
            !phoneOn -> "Phone alarm off · bed-by uses earliest wake$NB${clock(windowStart.toLocalTime())}"
            !exactAllowed -> "Window set · phone can't ring yet · allow exact alarms below"
            !now.isBefore(windowStart) && now.isBefore(deadline) -> "Wake window open · rings $ringBy"
            clockChange != null && clockChange.back ->
                "Clocks go back tonight · ${hm(sleepMinutes)} in bed includes the extra hour"
            clockChange != null -> "Clocks go forward tonight · ${hm(sleepMinutes)} in bed allows for the lost hour"
            now.isBefore(windDown) ->
                "Now ${clock(now.toLocalTime())} · wind-down ${inMinutes(ChronoUnit.MINUTES.between(now, windDown))} · alarm $ringBy"
            now.isBefore(bed) -> "Now ${clock(now.toLocalTime())} · bed ${inMinutes(ChronoUnit.MINUTES.between(now, bed))} · alarm $ringBy"
            else -> "Now ${clock(now.toLocalTime())} · past bed-by$NB${clock(bed.toLocalTime())} · alarm $ringBy"
        }
    }

    /** The `Buzz the strap at earliest wake` subtitle: it never promises a phone alarm that cannot ring (`01h`, `01i`). */
    fun strapBuzzSubtitle(strapName: String, earliest: String, deadline: String, phoneOn: Boolean, exactAllowed: Boolean): String = when {
        phoneOn && exactAllowed -> "$strapName buzzes at$NB$earliest · the phone rings by$NB$deadline"
        phoneOn -> "$strapName buzzes at$NB$earliest · phone can't ring yet"
        else -> "$strapName buzzes at$NB$earliest · no phone alarm"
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

    /** One tier's row on the night ruler, as fractions of the axis. [windDown] is set on the chosen row only. */
    data class RulerTier(
        val percent: Int,
        val windDown: Float?,
        val bed: Float,
        val wake: Float,
        val callout: String,
    )

    /** Everything the night ruler draws, as fractions of its axis; no colour and no pixel in it. */
    data class NightRuler(
        val tiers: List<RulerTier>,
        val now: Float?,
        val nowLabel: String,
        /** The smart window, null with no phone alarm. */
        val window: ClosedFloatingPointRange<Float>?,
        val clockChange: Float?,
        val hours: List<Pair<Float, String>>,
        val caption: String,
    )

    /**
     * The ruler for the next wake: axis 18:00 → 09:00 around it, widened an hour at a time until every bed-by, the
     * chosen wind-down and the deadline fit; one row per tier.
     */
    fun nightRuler(
        now: ZonedDateTime,
        windowStart: ZonedDateTime,
        deadline: ZonedDateTime,
        tonightMinutes: Int,
        tierPercent: Int,
        leadMinutes: Int,
        phoneOn: Boolean,
        clock: (LocalTime) -> String,
    ): NightRuler {
        val zone = windowStart.zone
        val day = windowStart.toLocalDate()
        val beds = WindDownPlan.TIERS.associateWith { WindDownPlan.bedBy(windowStart, tonightMinutes, it) }
        val windDown = WindDownPlan.windDownAt(windowStart, tonightMinutes, tierPercent, leadMinutes)
        val earliest = (beds.values + windDown).minOf { it.toInstant() }
        var start = day.minusDays(1).atTime(18, 0).atZone(zone)
        while (start.toInstant().isAfter(earliest)) start = start.minusHours(1)
        var end = day.atTime(9, 0).atZone(zone)
        while (end.isBefore(deadline)) end = end.plusHours(1)
        val span = ChronoUnit.SECONDS.between(start, end).toFloat()
        fun f(t: ZonedDateTime) = (ChronoUnit.SECONDS.between(start, t) / span).coerceIn(0f, 1f)
        val change = clockChangeBetween(start, end)
        val window = "window ${clock(windowStart.toLocalTime())}–$WJ${clock(deadline.toLocalTime())}"
        val caption = when {
            !phoneOn -> "phone alarm off"
            change != null -> "clocks ${if (change.back) "back" else "forward"} " +
                "${clock(change.before)} → ${clock(change.after)} · $window"
            else -> window
        }
        return NightRuler(
            tiers = WindDownPlan.TIERS.map { pct ->
                val bed = beds.getValue(pct)
                RulerTier(
                    percent = pct,
                    windDown = if (pct == tierPercent) f(windDown) else null,
                    bed = f(bed),
                    wake = f(windowStart),
                    callout = if (pct == tierPercent) "wind-down ${clock(windDown.toLocalTime())} · bed ${clock(bed.toLocalTime())}" else "$pct% · bed ${clock(bed.toLocalTime())}",
                )
            },
            now = now.takeIf { !it.isBefore(start) && !it.isAfter(end) }?.let(::f),
            nowLabel = "now ${clock(now.toLocalTime())}",
            window = if (phoneOn) f(windowStart)..f(deadline) else null,
            clockChange = change?.let { f(it.at) },
            hours = generateSequence(start.withMinute(0)) { it.plusHours(3) }.takeWhile { !it.isAfter(end) }
                .map { f(it) to clock(it.toLocalTime()) }.toList(),
            caption = caption,
        )
    }

    fun stepLeadMinutes(current: Int, delta: Int): Int =
        (current + delta).coerceIn(WindDownStore.LEAD_MIN, WindDownStore.LEAD_MAX)

    fun formatDurationHoursMinutes(minutes: Int): String {
        val h = minutes / 60
        val m = minutes % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }
}

/** No-break space: keeps a number with its unit and a time with its word. */
internal const val NB = '\u00A0'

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
