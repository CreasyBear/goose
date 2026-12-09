package com.noop.ui

import androidx.annotation.StringRes
import com.noop.R
import com.noop.analytics.ProfileWeightSync
import com.noop.data.AppleDaily
import com.noop.data.WorkoutRow

/**
 * The Today heart-rate card's visible window. TODAY means "the whole selected calendar day" (every
 * loaded day since the logical midnight) - the unchanged default. The rest are rolling "last N hours"
 * ending now. VIEW-ONLY, the #829 zoom rule: a window only narrows which of the already-loaded 5-minute
 * buckets render - it never re-queries the DB and never changes the bucket resolution. (PR #985 proposed
 * re-reading shorter windows at finer buckets; that adds a DB round-trip per tap and a second read path
 * for detail that already has a home, the Deep Timeline re-reads down to raw seconds as you zoom.)
 * Because the loaded extent starts at midnight, a window clips to the day: early in the morning the wider
 * windows coincide with Today, which reads fine - both mean "everything so far". Only offered on the
 * CURRENT day: a past day has no "now", so it always shows the full calendar day, exactly as before.
 */
internal enum class HrWindow(@StringRes val labelRes: Int, val hours: Int) {
    // Declaration order IS the pill order: Today (the whole loaded day) anchors the wide end, then
    // strictly most -> least hours. TODAY stays ordinal 0 so the rememberSaveable default is the full day.
    TODAY(R.string.today_hr_window_today, 0),
    H24(R.string.today_hr_window_24h, 24), H12(R.string.today_hr_window_12h, 12),
    H6(R.string.today_hr_window_6h, 6), H3(R.string.today_hr_window_3h, 3),
    H1(R.string.today_hr_window_1h, 1);

    /** Earliest bucket timestamp (unix seconds) this window renders, anchored at `now`. TODAY = no
     *  narrowing. Anchoring at the wall clock (not the newest banked bucket) keeps the card honest: a
     *  strap that hasn't offloaded for two hours shows "no heart rate in the last 1h", never a silently
     *  re-anchored older hour - and the empty state keeps the pills, so it's not a dead end. */
    fun cutoff(now: Long): Long = if (this == TODAY) Long.MIN_VALUE else now - hours * 3600L
}

/** The pure narrowing seam (locked by HrWindowTest): does a loaded bucket survive the window's cut?
 *  The filter only ever drops OLD buckets, so the newest bucket always survives a non-empty cut and the
 *  card's trailing "latest bpm" read-out is window-invariant. */
internal fun hrWindowKeeps(bucketTs: Long, window: HrWindow, now: Long): Boolean =
    bucketTs >= window.cutoff(now)

/** Today footer state cached by the ViewModel across remounts. */
data class TodayFooterState(
    val recentWorkouts: List<WorkoutRow> = emptyList(),
    val whoopDays: Int? = null,
    val whoopWorkouts: Int? = null,
    val appleDays: Int? = null,
    val appleWorkouts: Int? = null,
    val hcDays: Int? = null,
    val hcWorkouts: Int? = null,
)

/** The Today "Last Workouts" contract: cross-source dedup, newest first, at most four. */
internal fun lastWorkoutsFeed(rows: List<WorkoutRow>): List<WorkoutRow> =
    WorkoutEditing.dedupCrossSource(rows)
        .sortedByDescending { it.startTs }
        .take(4)

/**
 * The newest body weight across the two Apple-side sources (apple-health + health-connect), or null
 * when neither carries one. Days are ISO `yyyy-MM-dd`, which sorts chronologically, so the lexically
 * greatest day with a non-null `weightKg` is the most recent, no date parsing needed. (#107)
 *
 * With "Use weight from Health Connect" ON, [healthConnectOnly] drops the Apple Health rows: the profile
 * then holds the newest Health Connect weight, and a newer Apple Health file must not let the tile name
 * a different weight than the one the analytics use. Both go through [ProfileWeightSync.newest].
 */
internal fun latestWeightKg(
    apple: List<AppleDaily>,
    healthConnect: List<AppleDaily>,
    healthConnectOnly: Boolean = false,
): Double? {
    val rows = if (healthConnectOnly) healthConnect else apple + healthConnect
    return ProfileWeightSync.newest(HealthConnectWeightSync.weightReadings(rows))?.kg
}
