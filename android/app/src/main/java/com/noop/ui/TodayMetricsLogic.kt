package com.noop.ui

import com.noop.ingest.HealthConnectWeightSync
import com.noop.analytics.ProfileWeightSync
import com.noop.data.AppleDaily
import com.noop.data.WorkoutRow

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
