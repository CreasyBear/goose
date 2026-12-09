package com.noop.ui.strain

import androidx.compose.foundation.layout.size
import com.noop.ui.goose.EpochWindow
import com.noop.ui.GooseLogic
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.HrZoneSlice
import com.noop.ui.goose.TimedDatum
import com.noop.ui.designsystem.*

import com.noop.analytics.EffortScore
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import java.time.Instant
import java.time.ZoneId

internal fun workoutMinutes(workouts: List<WorkoutRow>): Double = workouts.sumOf { w ->
    (w.durationS ?: (w.endTs - w.startTs).toDouble()).coerceAtLeast(0.0) / 60.0
}

internal fun workoutDistanceKm(workouts: List<WorkoutRow>): Double? =
    workouts.mapNotNull { it.distanceM?.takeIf { m -> m.isFinite() && m > 0.0 } }
        .takeIf { it.isNotEmpty() }?.sum()?.div(1000.0)

internal fun peakWorkoutEffort(workouts: List<WorkoutRow>): Double? =
    workouts.mapNotNull { it.strain?.takeIf(Double::isFinite) }.maxOrNull()

internal fun strainActiveMinutes(effort: EffortScore.EffortResult?, zoneMinutes: Double): Double? =
    effort?.creditedMinutes?.takeIf { it.isFinite() && it > 0.0 } ?: zoneMinutes.takeIf { it.isFinite() && it > 0.0 }

internal fun strainDayZones(
    effort: EffortScore.EffortResult?, window: EpochWindow, zoneModel: GooseWorkoutHrMath.ZoneModel,
    workouts: List<WorkoutRow> = emptyList(), hrPoints: () -> List<CoreRead.HeartPoint>,
): List<HrZoneSlice> {
    val minutes = effort?.zoneMinutes
    if (minutes != null && minutes.size == 5) return WorkoutZoneMath.slicesFromAuthoritativeMinutes(minutes, zoneModel)
    val measured = WorkoutZoneMath.computeActiveZoneSlicesFromSamples(
        samples = hrPoints().map { TimedDatum(it.ts, it.bpm) }, activeWindow = window, zoneModel = zoneModel, maxJoinGapS = 600L,
    )
    if (measured.any { it.minutes > 0.0 }) return measured
    // No heart rate that day (an import): the day's sessions carry their own stored zones.
    val stored = workouts.mapNotNull { GooseWorkoutHrMath.storedZoneMinutes(it.zonesJSON, workoutMinutes(listOf(it))) }
    if (stored.isEmpty()) return measured
    return WorkoutZoneMath.slicesFromAuthoritativeMinutes(List(5) { z -> stored.sumOf { it[z] } }, zoneModel)
}

internal fun workoutHistory(
    metric: GooseMetricKey, workouts: List<WorkoutRow>, recordedDays: List<String>, from: String, to: String, zone: ZoneId,
): List<CoreRead.Point> {
    val byDay = workouts.groupBy { Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate().toString() }
    val days = if (metric == GooseMetricKey.WorkoutMinutes) byDay.keys + recordedDays else byDay.keys
    return days.filter { it in from..to }.sorted().mapNotNull { day ->
        val sessions = byDay[day].orEmpty()
        val value = when (metric) {
            GooseMetricKey.Distance -> workoutDistanceKm(sessions)
            GooseMetricKey.WorkoutMinutes -> workoutMinutes(sessions)
            GooseMetricKey.PeakStrain -> GooseLogic.effortToWhoopStrain(peakWorkoutEffort(sessions))
            else -> error("Expected a workout metric, got $metric")
        }
        value?.let { CoreRead.Point(day, it) }
    }
}
