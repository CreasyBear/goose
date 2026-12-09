package com.noop.ui.today

import android.content.Context
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreStress
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.ui.AppViewModel
import com.noop.ui.GooseDayProvenance
import com.noop.ui.GooseSleepSummary
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.goose.TimedDatum
import com.noop.ui.readMergedJournal
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class IntradayCardiacSummary(
    val sleepHrBpm: Int?,
    val dayHrBpm: Int?,
    val peakBpm: Int?,
    val rhrBpm: Int?,
    val isSplitBySleep: Boolean = false,
) {
    val secondaryHrLabel: String
        get() = if (isSplitBySleep) "Day HR" else "Average HR"
}

internal fun computeIntradayCardiacSummary(
    hrPoints: List<CoreRead.HeartPoint>,
    night: CoreRead.Night?,
    restingHr: Int?,
): IntradayCardiacSummary {
    val valid = hrPoints.filter { it.bpm.isFinite() && it.bpm > 0.0 }
    val hasNightWindow = night != null && night.endTs > night.startTs
    val sleepSamples = if (hasNightWindow) valid.filter { it.ts in night!!.startTs..night.endTs } else emptyList()
    val daySamples = if (hasNightWindow) valid.filter { it.ts !in night!!.startTs..night.endTs } else valid
    return IntradayCardiacSummary(
        sleepHrBpm = sleepSamples.takeIf { it.isNotEmpty() }?.map { it.bpm }?.average()?.roundToInt(),
        dayHrBpm = daySamples.takeIf { it.isNotEmpty() }?.map { it.bpm }?.average()?.roundToInt(),
        peakBpm = valid.maxOfOrNull { it.bpm }?.roundToInt(),
        rhrBpm = restingHr ?: night?.restingHr,
        isSplitBySleep = hasNightWindow,
    )
}

internal data class DayTimelineSnapshot(
    val hrSamples: List<TimedDatum>,
    val hrGrainTag: String,
    val restingHr: Int?,
    val stressDay: CoreStress.Day?,
    val mainNight: CoreRead.Night?,
    val naps: List<CoreRead.Nap>,
    val meals: List<CoreFood.Meal> = emptyList(),
    val burnPoints: List<CoreEnergyDetail.Point> = emptyList(),
    val journalCount: Int,
    val provenance: GooseDayProvenance?,
    val heroSource: String? = null,
    val pk24hSnap: Pk24hSnapshot? = null,
)

internal suspend fun loadDayTimelineSnapshot(
    context: Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    zone: ZoneId,
    light: Boolean = false,
    preloadedPk: Pk24hSnapshot? = null,
): DayTimelineSnapshot = withContext(Dispatchers.IO) {
    val (dayStart, dayEnd) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    CoreRead.open(context)
    val nightFrom = selectedDate.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
    val mainNight = CoreRead.nights(nightFrom, dayEnd).maxByOrNull { it.endTs - it.startTs }
    val naps = CoreRead.naps(dayStart, dayEnd)
    val dayKey = selectedDate.toString()
    val day = CoreRead.day(dayKey)
    val fineBuckets = runCatchingCancellable {
        viewModel.repo.hrBucketsUnion(viewModel.activeStrapId, dayStart, dayEnd, 60L)
    }.getOrNull().orEmpty()
    val (hrData, grainTag) = if (fineBuckets.isNotEmpty()) {
        fineBuckets.map { TimedDatum(it.bucket, it.avgBpm) } to "60s HR"
    } else {
        CoreRead.heartRate(dayStart, dayEnd).map { TimedDatum(it.ts, it.bpm) } to "5 min mean"
    }
    val stressDay = if (!light && CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            CoreStress.day(dayKey, personalBaseline = NoopPrefs.stressPersonalBaseline(context))
        }.getOrNull()
    } else null
    val journal = if (light) emptyList() else runCatchingCancellable {
        readMergedJournal(viewModel.repo, viewModel.activeStrapId, dayKey, dayKey)
    }.getOrDefault(emptyList())
    val pk24h = preloadedPk ?: runCatchingCancellable {
        PkSnapshotLoader.create(context).load24hSnapshot(selectedDate, zone)
    }.getOrNull()
    val meals = if (light) emptyList() else runCatchingCancellable {
        CoreFood.day(dayKey)?.meals.orEmpty()
    }.getOrDefault(emptyList())
    val burnPoints = if (light) emptyList() else runCatchingCancellable {
        CoreEnergyDetail.read(context, dayKey, "seven_day", dismissedTrainingWorkouts(context))?.points.orEmpty()
    }.getOrDefault(emptyList())
    DayTimelineSnapshot(
        hrSamples = hrData,
        hrGrainTag = grainTag,
        restingHr = day?.restingHr,
        stressDay = stressDay,
        mainNight = mainNight,
        naps = naps,
        meals = meals,
        burnPoints = burnPoints,
        journalCount = journal.size,
        provenance = if (light) null else viewModel.resolveDayProvenance(dayKey, day?.heroSource.orEmpty()),
        heroSource = day?.heroSource?.joinToString(", "),
        pk24hSnap = pk24h,
    )
}

internal fun overnightAsleepMinutes(night: CoreRead.Night): Double {
    val asleep = GooseSleepSummary.of(night).asleepMin
    return if (asleep > 0.0) asleep else ((night.endTs - night.startTs).coerceAtLeast(0L)) / 60.0
}
