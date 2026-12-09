package com.noop.ui.designsystem

import com.noop.analytics.HrvArtefacts
import com.noop.biohack.DoseEvent
import com.noop.biohack.BiohackMutationSignal
import com.noop.core.CoreFood
import com.noop.core.CoreReaderState
import com.noop.core.CoreRead
import com.noop.data.NamedWeekRange
import com.noop.data.WorkoutRow
import com.noop.ui.GooseLogic
import com.noop.ui.GooseSnapshotKeyInputs
import java.time.Instant
import java.time.LocalDate

internal fun GooseSnapshotKeyInputs.weekReadIsCurrent(): Boolean =
    coreRevision == CoreReaderState.dataRevision.value &&
        biohackGeneration == BiohackMutationSignal.generation.value &&
        foodRevision == CoreFood.writeRevision

internal data class NamedWeekDay(
    val date: LocalDate,
    val strain: Double?,
    val workouts: List<WorkoutRow>,
    val doses: List<DoseEvent>,
    val nightRhr: Int?,
)

internal data class NamedWeekSummary(
    val monday: LocalDate,
    val averageStrain: Double?,
    val measuredDays: Int,
    val doses: Int,
    val loggedDays: Int,
    val meanRhr: Double?,
    val nights: Int,
)

internal data class WeekNightComparison(
    val loggedMean: Double?, val loggedNights: Int,
    val otherMean: Double?, val otherNights: Int, val coLoggedNights: Int,
)

internal data class NamedWeek(
    val days: List<NamedWeekDay>,
    val history: List<NamedWeekSummary>,
    val reference: ClosedFloatingPointRange<Double>?,
    val referenceCount: Int,
    val dosesReadable: Boolean,
    val followingNightRhr: Int?,
    val nightComparisons: Map<String, WeekNightComparison>,
)

internal fun buildNamedWeek(
    range: NamedWeekRange,
    today: LocalDate,
    effort: List<CoreRead.Point>,
    workouts: List<WorkoutRow>,
    doses: List<DoseEvent>?,
    nights: List<CoreRead.Night>,
): NamedWeek {
    fun dateAt(epoch: Long) = Instant.ofEpochSecond(epoch).atZone(range.zone).toLocalDate()
    val strainByDay = effort.associate { LocalDate.parse(it.day) to GooseLogic.effortToWhoopStrain(it.value) }
    val workoutsByDay = workouts.groupBy { dateAt(it.startTs) }
    val dosesByDay = doses.orEmpty().groupBy { dateAt(it.takenAtEpochSec) }
    val rhrByWake = nights.groupBy { dateAt(it.endTs) }.mapValues { (_, values) ->
        values.maxBy { it.endTs - it.startTs }.restingHr
    }
    val days = (0..62).map { offset ->
        val date = range.historyStart.plusDays(offset.toLong())
        if (date > today) NamedWeekDay(date, null, emptyList(), emptyList(), null)
        else NamedWeekDay(date, strainByDay[date], workoutsByDay[date].orEmpty().sortedByDescending { it.startTs },
            dosesByDay[date].orEmpty(), rhrByWake[date])
    }
    val reference = days.dropLast(7).mapNotNull { it.strain }
    val history = days.drop(7).chunked(7).map { week ->
        val measured = week.mapNotNull { it.strain }
        val rhr = week.mapNotNull { it.nightRhr }
        NamedWeekSummary(week.first().date, measured.takeIf { it.isNotEmpty() }?.average(), measured.size,
            week.sumOf { it.doses.size }, week.count { it.doses.isNotEmpty() },
            rhr.takeIf { it.isNotEmpty() }?.average(), rhr.size)
    }
    // Count measured wake dates once, including when several entries share the preceding date.
    val priorNights = days.dropLast(7).mapNotNull { day ->
        rhrByWake[day.date.plusDays(1)]?.let { day.doses.map { dose -> dose.compoundId }.toSet() to it }
    }
    val compounds = days.takeLast(7).flatMap { day -> day.doses.map { it.compoundId } }.distinct()
    val comparisons = compounds.associateWith { id ->
        val (logged, other) = priorNights.partition { id in it.first }
        WeekNightComparison(logged.takeIf { it.isNotEmpty() }?.map { it.second }?.average(), logged.size,
            other.takeIf { it.isNotEmpty() }?.map { it.second }?.average(), other.size, logged.count { it.first.size > 1 })
    }
    val nextMonday = range.monday.plusWeeks(1)
    return NamedWeek(days.takeLast(7), history, reference.takeIf { it.isNotEmpty() }?.let {
        HrvArtefacts.linearQuantile(it, 0.25)..HrvArtefacts.linearQuantile(it, 0.75)
    }, reference.size, doses != null, rhrByWake[nextMonday].takeIf { nextMonday <= today }, comparisons)
}
