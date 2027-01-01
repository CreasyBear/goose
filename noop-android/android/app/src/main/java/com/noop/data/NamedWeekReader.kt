package com.noop.data

import android.content.Context
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkActiveWindowSnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreRead
import com.noop.core.MetricSeries
import com.noop.core.StorePort
import com.noop.core.CoreStoreError
import com.noop.core.ReadResult
import com.noop.core.Result
import com.noop.core.WeekBaselinesReply
import com.noop.corebridge.WakeReading
import com.noop.domain.GooseSessionClocks
import com.noop.domain.LogicalDay
import com.noop.domain.ReadContext
import com.noop.core.WeekBaselinesRequest
import com.noop.core.runCatchingCancellable
import com.noop.readmodel.MetricId
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class NamedWeekRange private constructor(val monday: LocalDate, val zone: ZoneId) {
    companion object {
        fun containing(date: LocalDate, zone: ZoneId) = NamedWeekRange(date.with(DayOfWeek.MONDAY), zone)
    }
    val startSec = monday.atStartOfDay(zone).toEpochSecond()
    val endExclusiveSec = monday.plusWeeks(1).atStartOfDay(zone).toEpochSecond()
    val historyStart = monday.minusWeeks(8)

    // The capture offset is stored on each event. Bound the read across all legal offsets,
    // then assign membership by that event's own wall clock, including the Monday 00–04 tail.
    fun doseWindow(through: LocalDate, nowSec: Long): LongRange {
        val start = LogicalDay.start(historyStart, ZoneOffset.MAX)
        val end = LogicalDay.start(minOf(through, monday.plusDays(6)).plusDays(1), ZoneOffset.MIN)
        return start..minOf(nowSec, end - 1)
    }
}

internal fun Result<WeekBaselinesReply, CoreStoreError>.asWeekRead(): ReadResult<WeekBaselinesReply> =
    when (this) {
        is Result.Ok -> ReadResult.Ready(value)
        is Result.Err -> ReadResult.Failed(error, op = "read.weekBaselines")
    }

internal data class NamedWeekSources(
    val reading: ReadContext,
    val effortRead: ReadResult<List<CoreRead.Point>>,
    val doses: List<DoseEvent>?,
    val nightsRead: ReadResult<List<CoreRead.Night>>,
) {
    val effort get() = effortRead.valueOrNull().orEmpty()
    val nights get() = nightsRead.valueOrNull().orEmpty()
}

internal suspend fun readNamedWeekSources(
    context: Context,
    range: NamedWeekRange,
    today: LocalDate,
    substances: Boolean,
    reading: ReadContext = GooseSessionClocks.current().capture(range.zone),
): NamedWeekSources = withContext(Dispatchers.IO + reading.element()) {
    require(reading.zone == range.zone)
    CoreRead.open(context)
    val zone = range.zone
    val historyStart = range.historyStart
    val end = minOf(range.monday.plusDays(6), today)
    val effort = CoreRead.seriesResult(CoreRead.Metric.Effort, historyStart.toString(), end.toString())
    val bounds = range.doseWindow(end, reading.epochSec)
    val doses: List<DoseEvent>? = if (bounds.isEmpty()) emptyList() else runCatchingCancellable {
        BiohackStoreProvider.openOrNull(context, "the week")?.dosesForWindow(bounds.first, bounds.last)
    }.getOrNull()
    // Include the night crossing either Monday; membership follows its wake date.
    val nights = if (substances) CoreRead.nightsResult(
        historyStart.minusDays(1).atStartOfDay(zone).toEpochSecond(),
        minOf(end.plusDays(2), today.plusDays(1)).atStartOfDay(zone).toEpochSecond() - 1,
    ) else ReadResult.Missing
    // A range may include split nights. Only the core can select the principal one.
    val selected = if (nights is ReadResult.Ready) {
        val byWake = nights.value.groupBy { it.wakeDate(zone) }
        val rows = mutableListOf<CoreRead.Night>()
        for ((date, candidates) in byWake) {
            // A range read can outlive the settling interval. The individual night read
            // expires on today's clock, even with no intervening store write.
            val single = candidates.singleOrNull()
            if (single != null && single.settled) rows += single
            else when (val answer = CoreRead.nightOfDayResult(date.toString())) {
                is ReadResult.Ready -> answer.value.night?.let { rows += it }
                ReadResult.Missing -> Unit
                is ReadResult.Failed -> return@withContext NamedWeekSources(reading, effort, doses, answer)
            }
        }
        ReadResult.Ready(rows.toList())
    } else nights
    NamedWeekSources(reading, effort, doses?.toList(), selected)
}

internal suspend fun readWeekLevels(context: Context, start: Long, end: Long, monday: LocalDate, zone: ZoneId): PkActiveWindowSnapshot? =
    withContext(Dispatchers.IO) {
        runCatchingCancellable {
            PkSnapshotLoader.create(context)?.loadActiveAtWindow(start, end, monday, zone, stepSec = 900L)
        }.getOrNull()
    }

internal fun weekReadIsCurrent(
    coreRevision: Long,
    biohackGeneration: Long,
    foodRevision: Long,
): Boolean =
    coreRevision == com.noop.core.CoreReaderState.dataRevision.value &&
        biohackGeneration == com.noop.biohack.BiohackMutationSignal.generation.value &&
        foodRevision == com.noop.core.CoreFood.writeRevision

internal fun GooseSnapshotKeyInputs.weekReadIsCurrent(): Boolean =
    weekReadIsCurrent(coreRevision, biohackGeneration, foodRevision)

internal data class NamedWeekDay(
    val date: LocalDate,
    val strain: Double?,
    val workouts: List<WorkoutRow>,
    val doses: List<DoseEvent>,
    val nightRhr: Int?,
)

internal data class NamedWeekSummary(
    val monday: LocalDate,
    val measuredDays: Int,
    val doses: Int,
    val loggedDays: Int,
    val nights: Int,
    /** The week's values by day, which the core takes the means of. */
    val strainByDay: List<Pair<LocalDate, Double>> = emptyList(),
    val rhrByDay: List<Pair<LocalDate, Double>> = emptyList(),
    /** Set by [withCoreMeans]: null on a week with too few days. */
    val averageStrain: Double? = null,
    val meanRhr: Double? = null,
    val baselineRead: ReadResult<WeekBaselinesReply> = ReadResult.Missing,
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
    val rangeZone: ZoneId = GooseSessionClocks.current().zone,
    val reading: ReadContext? = null,
    val effortFailure: ReadResult.Failed? = null,
    val nightsFailure: ReadResult.Failed? = null,
    val dosesByDay: Map<LocalDate, List<DoseEvent>> = emptyMap(),
    val morningsByWake: Map<LocalDate, WakeReading> = emptyMap(),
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
    val strainByDay = effort.associate { LocalDate.parse(it.day) to com.noop.domain.GooseLogic.effortToWhoopStrain(it.value) }
    val workoutsByDay = workouts.groupBy { dateAt(it.startTs) }
    val lastDoseDay = minOf(today, range.monday.plusDays(6))
    val dosesByDay = doses.orEmpty().groupBy {
        LogicalDay.of(Instant.ofEpochSecond(it.takenAtEpochSec), it.captureZoneOr(range.zone))
    }.filterKeys { it in range.historyStart..lastDoseDay }
    val mornings = nights.groupBy { it.wakeDate(range.zone) }
        .filterKeys { it in range.historyStart..minOf(today, lastDoseDay.plusDays(1)) }
        .mapValues { (_, candidates) ->
            val night = candidates.singleOrNull()
            WakeReading(night?.settled == true, night?.restingHr?.toDouble())
        }
    fun pulse(wake: LocalDate) = mornings[wake]?.restingHrBpm?.toInt()
    val days = (0..62).map { offset ->
        val date = range.historyStart.plusDays(offset.toLong())
        if (date > today) NamedWeekDay(date, null, emptyList(), emptyList(), null)
        else NamedWeekDay(date, strainByDay[date], workoutsByDay[date].orEmpty().sortedByDescending { it.startTs },
            dosesByDay[date].orEmpty(), pulse(date))
    }
    val reference = days.dropLast(7).mapNotNull { it.strain }
    val history = days.drop(7).chunked(7).map { week ->
        val measured = week.mapNotNull { day -> day.strain?.let { day.date to it } }
        val rhr = week.mapNotNull { day -> day.nightRhr?.let { day.date to it.toDouble() } }
        NamedWeekSummary(week.first().date, measured.size, week.sumOf { it.doses.size }, week.count { it.doses.isNotEmpty() },
            rhr.size, measured, rhr)
    }
    val priorNights = days.dropLast(7).mapNotNull { day ->
        pulse(day.date.plusDays(1))?.let { day.doses.map { dose -> dose.compoundId }.toSet() to it }
    }
    val compounds = days.takeLast(7).flatMap { day -> day.doses.map { it.compoundId } }.distinct()
    val comparisons = compounds.associateWith { id ->
        val (logged, other) = priorNights.partition { id in it.first }
        WeekNightComparison(logged.takeIf { it.isNotEmpty() }?.map { it.second }?.average(), logged.size,
            other.takeIf { it.isNotEmpty() }?.map { it.second }?.average(), other.size, logged.count { it.first.size > 1 })
    }
    val nextMonday = range.monday.plusWeeks(1)
    return NamedWeek(days.takeLast(7), history, reference.takeIf { it.isNotEmpty() }?.let {
        com.noop.analytics.HrvArtefacts.linearQuantile(it, 0.25)..com.noop.analytics.HrvArtefacts.linearQuantile(it, 0.75)
    }, reference.size, doses != null, pulse(nextMonday), comparisons,
        rangeZone = range.zone, dosesByDay = dosesByDay, morningsByWake = mornings)
}

/** Carry the same request through history and baseline publication, including failed reads. */
internal fun NamedWeekSources.week(range: NamedWeekRange, workouts: List<WorkoutRow>): NamedWeek {
    require(range.zone == reading.zone)
    return buildNamedWeek(range, reading.logicalDay, effort, workouts, doses, nights).copy(
        reading = reading,
        effortFailure = effortRead as? ReadResult.Failed,
        nightsFailure = nightsRead as? ReadResult.Failed,
    )
}

/** The week's average strain and night resting heart rate, which are the core's: no average on too few days. */
internal suspend fun NamedWeek.withCoreMeans(
    zone: ZoneId = rangeZone,
    baselinePort: StorePort = StorePort,
): NamedWeek = copy(
    history = history.map { week ->
        val reply = baselinePort.weekBaselines(
            WeekBaselinesRequest(
                shownDay = week.monday.plusDays(7),
                zone = zone,
                series = listOf(
                    MetricSeries.fromPairs(MetricId.Strain, week.strainByDay),
                    MetricSeries.fromPairs(MetricId.RestingHr, week.rhrByDay),
                ),
            ),
        ).asWeekRead()
        week.copy(
            baselineRead = reply,
            averageStrain = reply.valueOrNull()?.mean(MetricId.Strain),
            meanRhr = reply.valueOrNull()?.mean(MetricId.RestingHr),
        )
    },
    rangeZone = zone,
)
