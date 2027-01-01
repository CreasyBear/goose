package com.noop.biohack

import com.noop.data.DailyMetric
import com.noop.domain.LogicalDay
import com.noop.domain.GooseSessionClocks
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.roundToInt

/**
 * The "logical day" key the dashboard treats as Today.
 *
 * A naive `LocalDate.now()` rolls the moment the clock passes midnight, so between 00:00 and the
 * morning the dashboard would look up a brand-new calendar day that has no banked row yet and blank
 * out — even though the user is still in the same wear/sleep cycle as the previous evening (#144).
 *
 * The logical day rolls at [rolloverHour] (04:00 LOCAL wall-clock) instead: when the local wall
 * clock hour is `< rolloverHour`, it resolves to the PRIOR calendar date; when `>= rolloverHour`,
 * it resolves to the current calendar date. Using local wall-clock hour rather than subtracting
 * elapsed seconds ensures spring-forward DST (`04:00` after a 23h transition) maps to the new
 * calendar day and fall-back DST (`03:30` during a 25h transition) stays on the prior logical day.
 * This is a PRESENTATION-layer remap only — used purely to pick which stored row is "Today" and to
 * anchor the Today HR-trend window. Stored row keys are never rewritten (they stay keyed on their
 * own true calendar date), so the blast radius is deliberately tiny. An explicit date label stays
 * visible under the header so the remap is always honest.
 *
 * Pure + injectable so [LogicalDayTest] can pin the boundaries:
 *  - 23:59 → same calendar day (still the evening's logical day)
 *  - 01:00 → previous calendar day (the night still belongs to yesterday)
 *  - 04:00 → the new calendar day (including on spring-forward DST mornings)
 */
internal fun logicalDay(
    now: ZonedDateTime,
    rolloverHour: Int = LogicalDay.DEFAULT_ROLLOVER_HOUR,
): LocalDate = com.noop.domain.logicalDay(now, rolloverHour)

internal typealias CivilDayInterval = com.noop.domain.CivilDayInterval

/** Calendar `[00:00, next 00:00)` interval for [date] in [zoneId] (23h/24h/25h/23.5h/24.5h aware). */
internal fun civilInterval(
    date: LocalDate,
    zoneId: ZoneId = GooseSessionClocks.current().zone,
): CivilDayInterval = com.noop.domain.civilInterval(date, zoneId)

/** Calendar `[00:00, next 00:00)` interval for ISO `yyyy-MM-dd` [isoDate] in [zoneId]. */
internal fun civilInterval(
    isoDate: String,
    zoneId: ZoneId = GooseSessionClocks.current().zone,
): CivilDayInterval = com.noop.domain.civilInterval(isoDate, zoneId)

/** Convenience overload for the live call sites: the logical day for the current instant in [zone]. */
internal fun logicalDayNow(
    zone: ZoneId = GooseSessionClocks.current().zone,
    rolloverHour: Int = LogicalDay.DEFAULT_ROLLOVER_HOUR,
): LocalDate = com.noop.domain.logicalDayNow(zone, rolloverHour)

/** ISO `yyyy-MM-dd` key for the current logical day — matches how [DailyMetric.day] is stored. */
internal fun logicalDayKeyNow(
    zone: ZoneId = GooseSessionClocks.current().zone,
    rolloverHour: Int = LogicalDay.DEFAULT_ROLLOVER_HOUR,
): String = com.noop.domain.logicalDayKeyNow(zone, rolloverHour)

/**
 * Pure resolver behind the dashboard's "today" row (#304), extracted so the boundary is testable
 * without a live clock. Prefer the LOCAL-calendar-day row when it differs from the logical day AND has a
 * banked night (totalSleepMin != null) — the non-UTC pre-04:00 case, where the just-finished night is
 * banked under the new local calendar day while [logicalKey] still points at yesterday. Otherwise fall
 * back to the logical-day row, preserving the #144 anti-blank guard (never blank when a night isn't
 * banked yet). [localKey] == [logicalKey] (the common daytime case) collapses to the plain logical
 * lookup. Mirrors Swift Repository.resolveToday.
 */
internal fun resolveTodayRow(days: List<DailyMetric>, logicalKey: String, localKey: String): DailyMetric? {
    if (localKey != logicalKey) {
        days.lastOrNull { it.day == localKey && it.totalSleepMin != null }?.let { return it }
    }
    return days.lastOrNull { it.day == logicalKey }
}

/**
 * The row the home-screen widget shows, for both of its producers (the view model and the strap service): the row of
 * the day Today is on, scored or not. An unscored day shows dashes there as it does on Today, never the day before's
 * numbers under today's name.
 */
internal fun widgetRow(days: List<DailyMetric>, logicalKey: String): DailyMetric? = days.lastOrNull { it.day == logicalKey }

/**
 * The freshest STRICTLY-PRIOR row that carries a real overnight VITAL (HRV / resting-HR / respiratory),
 * regardless of whether that night was recovery-scored. This is the carry-over the overnight-vitals
 * read-outs use, kept SEPARATE from [lastScoredRecoveryDay] (which are recovery-gated).
 *
 * HRV / resting-HR / respiratory exist independently of a recovery score: a post-update re-analysis can
 * null last night's recovery while PRESERVING its real avgHrv/restingHr. A recovery-gated whole-row carry
 * then skips that night and surfaces an OLDER scored day's numbers (or "No Data" if the older row lacks
 * the vital), which is wrong. Selecting the last row with ANY of the three vitals, bounded strictly before
 * [todayKey], keeps last night's OWN vitals in view. Pure + testable; days is oldest→newest. The
 * `it.day < todayKey` bound is the future-day guard, so a stray future-dated row (a
 * bad strap clock) can never surface. Mirrors Swift Repository.lastVitalsDay.
 */
internal fun lastVitalsRow(days: List<DailyMetric>, todayKey: String): DailyMetric? =
    days.lastOrNull { (it.avgHrv != null || it.restingHr != null || it.respRateBpm != null) && it.day < todayKey }

/**
 * PER-FIELD twin of [lastVitalsRow] for SpO₂: the freshest strictly-prior row with a non-null [DailyMetric.spo2Pct].
 * [lastVitalsRow]'s predicate only checks HRV/resting-HR/respiratory, so it can select a row whose spo2Pct is
 * null (the on-device engine writes spo2Pct = null; only imported rows carry it) while an OLDER imported row
 * has a real reading. Resolving SpO₂ per field keeps the Blood Oxygen card honest instead of "No Data".
 * Same `it.day < todayKey` future-clock guard. Mirrors Swift `DailyMetric.lastSpo2Day` / `lastSkinTempDay`.
 */
internal fun lastSpo2Row(days: List<DailyMetric>, todayKey: String): DailyMetric? =
    days.lastOrNull { it.spo2Pct != null && it.day < todayKey }

/**
 * The freshest strictly-prior row carrying EITHER skin-temp number (#1844), so a surface can lead with
 * the absolute and fall back to the deviation from ONE night rather than mixing two.
 *
 * The OR here is deliberate and is NOT the #1842 defect. That bug read field X off a row selected on
 * (X or Y), so a row holding only Y blanked X. This selects a row for a value that is "whichever of the
 * two this night has", and the caller reads both fields off THAT row and lets
 * [com.noop.analytics.SkinTempDisplay.leadReading] pick — so the chosen row always supplies the number
 * shown, and the absolute and its deviation note always describe the same night.
 *
 * Twin of the Swift `DailyMetric.lastSkinTempReadingDay`.
 */
internal fun lastSkinTempReadingRow(days: List<DailyMetric>, todayKey: String): DailyMetric? =
    days.lastOrNull { (it.skinTempC != null || it.skinTempDevC != null) && it.day < todayKey }

/** "6h 42m" from a minutes count, matching CoupledView.hoursMinutes. */
internal fun hoursMinutes(minutes: Double): String {
    val total = minutes.roundToInt().coerceAtLeast(0)
    return "${total / 60}h ${total % 60}m"
}

/** Pure recovery->optimal-strain band (low to high on 0-21 scale), or null when recovery is unknown. */
internal fun optimalStrainRange(recovery: Double?): Pair<Int, Int>? {
    val r = recovery ?: return null
    return when {
        r >= com.noop.biohack.twin.SchmittHysteresisResolver.GREEN_CHARGE_ENTER_PCT -> 14 to 18
        r >= com.noop.biohack.twin.SchmittHysteresisResolver.LOW_CHARGE_ENTER_PCT -> 10 to 14
        else -> 4 to 10
    }
}

/**
 * Whether a local minute-of-day falls before the `04:00` rollover, i.e. still belongs to the previous biological day.
 *
 * Screens label the early morning with this instead of comparing an hour to a literal 4 of their own (Gate 1 P0-1).
 */
internal fun isBeforeLogicalDayRollover(minuteOfDay: Int): Boolean =
    minuteOfDay < LogicalDay.rollover.toSecondOfDay() / 60

/**
 * The calendar date a local time belongs to inside a biological day: a time before the `04:00` rollover falls on the
 * *next* calendar date, because the biological day opened the previous morning.
 *
 * `CaptureTimeAndFoodModels` restated this comparison three times; the capture sheet now asks for it (Gate 1 P0-1).
 */
internal fun calendarDateForLogicalDay(day: LocalDate, localTime: LocalTime, logical: Boolean = true): LocalDate =
    if (logical) LogicalDay.civilDate(day, localTime) else day

/** The instant a capture at [time] on biological day [date] really happened. */
internal fun captureInstantSec(date: LocalDate, time: LocalTime, zone: ZoneId, logical: Boolean = true): Long =
    if (logical) LogicalDay.moment(date, time, zone) else date.atTime(time).atZone(zone).toEpochSecond()

/** The biological day's own window: local `04:00` through the second before the next `04:00`. */
internal fun captureWindowSec(date: LocalDate, zone: ZoneId, logical: Boolean = true): LongRange {
    if (!logical) return civilInterval(date, zone).inclusiveRange
    return LogicalDay.window(date, zone)
}
