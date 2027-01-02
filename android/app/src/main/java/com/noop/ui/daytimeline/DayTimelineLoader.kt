package com.noop.ui.daytimeline

import com.noop.biohack.pk.GooseSeriesStats
import com.noop.data.CoreEnergyPoint
import com.noop.data.CoreFoodMeal
import com.noop.data.CoreHeartPoint
import com.noop.data.CoreNap
import com.noop.data.CoreNight
import com.noop.data.CoreStressDay
import com.noop.data.GooseStoreGateway

import com.noop.domain.GooseDayProvenance
import com.noop.domain.GooseSleepSummary
import com.noop.domain.TimedDatum

import android.content.Context
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.ui.AppViewModel
import com.noop.ui.GooseTelemetryMath
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.SamplePkTelemetrySource
import com.noop.ui.today.toCoreNight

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
    hrPoints: List<CoreHeartPoint>,
    night: CoreNight?,
    restingHr: Int?,
): IntradayCardiacSummary {
    val valid = hrPoints.filter { it.bpm.isFinite() && it.bpm > 0.0 }
    val hasNightWindow = night != null && night.endTs > night.startTs
    val sleepSamples = if (hasNightWindow) valid.filter { it.ts in night!!.startTs..night.endTs } else emptyList()
    val daySamples = if (hasNightWindow) valid.filter { it.ts !in night!!.startTs..night.endTs } else valid
    return IntradayCardiacSummary(
        sleepHrBpm = GooseSeriesStats.mean(sleepSamples.map { it.bpm })?.roundToInt(),
        dayHrBpm = GooseSeriesStats.mean(daySamples.map { it.bpm })?.roundToInt(),
        peakBpm = valid.maxOfOrNull { it.bpm }?.roundToInt(),
        rhrBpm = restingHr ?: night?.restingHr,
        isSplitBySleep = hasNightWindow,
    )
}

internal data class DayTimelineSnapshot(
    val hrSamples: List<TimedDatum>,
    val hrGrainTag: String,
    val restingHr: Int?,
    val stressDay: CoreStressDay?,
    val mainNight: CoreNight?,
    val naps: List<CoreNap>,
    val meals: List<CoreFoodMeal> = emptyList(),
    val burnPoints: List<CoreEnergyPoint> = emptyList(),
    val journalCount: Int,
    val provenance: GooseDayProvenance?,
    val heroSource: String? = null,
    val pk24hSnap: Pk24hSnapshot? = null,
    /** The lowest heart rate of [mainNight] while asleep, as the core gives it. */
    val lowest: com.noop.core.CoreRead.LowestHeartRate? = null,
)

internal suspend fun loadDayTimelineSnapshot(
    context: Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    zone: ZoneId,
    light: Boolean = false,
    preloadedPk: Pk24hSnapshot? = null,
): DayTimelineSnapshot = withContext(Dispatchers.IO) {
    if (GooseSampleSandbox.isSampleActive(context)) {
        val fixture = GooseSampleSandbox.fixtureFor(context, selectedDate, zone)
        val (dayStart, dayEnd) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
        val rec = fixture.dayFor(selectedDate)
        val pkLoader = PkSnapshotLoader(fixture.biohackStore, SamplePkTelemetrySource(fixture), Dispatchers.IO)
        val pk24h = preloadedPk ?: runCatchingCancellable {
            pkLoader.load24hSnapshot(selectedDate, zone)
        }.getOrNull()
        val hrData = fixture.heartRateInRange(dayStart, dayEnd).map { TimedDatum(it.first, it.second) }
        return@withContext DayTimelineSnapshot(
            hrSamples = hrData,
            hrGrainTag = "5 min mean",
            restingHr = rec?.restingHr,
            stressDay = null,
            mainNight = rec?.toCoreNight(),
            naps = emptyList(),
            meals = if (light) emptyList() else rec?.foodDay?.meals.orEmpty(),
            burnPoints = emptyList(),
            journalCount = if (light) 0 else rec?.journalCount ?: 0,
            provenance = null,
            heroSource = "sample-goose-01",
            pk24hSnap = pk24h,
        )
    }
    val (dayStart, dayEnd) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    GooseStoreGateway.openCoreReadBlocking(context)
    val naps = GooseStoreGateway.readNapsBlocking(dayStart, dayEnd)
    val dayKey = selectedDate.toString()
    // Which night is the day's, and its lowest heart rate, are the core's.
    val ofDay = GooseStoreGateway.readNightOfDayBlocking(dayKey)
    val mainNight = ofDay?.night
    val day = GooseStoreGateway.readDayBlocking(dayKey)
    val fineBuckets = runCatchingCancellable {
        GooseStoreGateway.readRepoHrBucketsUnion(viewModel.repoHandle, viewModel.activeStrapId, dayStart, dayEnd, 60L)
    }.getOrNull().orEmpty()
    val (hrData, grainTag) = if (fineBuckets.isNotEmpty()) {
        fineBuckets.map { TimedDatum(it.bucket, it.avgBpm) } to "60s HR"
    } else {
        GooseStoreGateway.readHeartRateBlocking(dayStart, dayEnd).map { TimedDatum(it.ts, it.bpm) } to "5 min mean"
    }
    val stressDay = if (!light && CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            GooseStoreGateway.readStressDayBlocking(context, dayKey)
        }.getOrNull()
    } else null
    val journal = if (light) emptyList() else runCatchingCancellable {
        GooseStoreGateway.readMergedJournalFromRepo(viewModel.repoHandle, viewModel.activeStrapId, dayKey, dayKey)
    }.getOrDefault(emptyList())
    val pk24h = preloadedPk ?: runCatchingCancellable {
        PkSnapshotLoader.create(context)?.load24hSnapshot(selectedDate, zone)
    }.getOrNull()
    val meals = if (light) emptyList() else runCatchingCancellable {
        GooseStoreGateway.readFoodDayMealsBlocking(dayKey)
    }.getOrDefault(emptyList())
    val burnPoints = if (light) emptyList() else runCatchingCancellable {
        val dismissed = com.noop.prefs.dismissedTrainingWorkouts(context)
        GooseStoreGateway.readEnergyDetailPointsBlocking(context, dayKey, dismissed)
    }.getOrDefault(emptyList())
    DayTimelineSnapshot(
        hrSamples = hrData,
        hrGrainTag = grainTag,
        restingHr = day?.restingHr,
        stressDay = stressDay,
        mainNight = mainNight,
        lowest = ofDay?.lowest,
        naps = naps,
        meals = meals,
        burnPoints = burnPoints,
        journalCount = journal.size,
        provenance = if (light) null else viewModel.resolveDayProvenance(dayKey, day?.heroSource.orEmpty()),
        heroSource = day?.heroSource?.joinToString(", "),
        pk24hSnap = pk24h,
    )
}

internal fun overnightAsleepMinutes(night: CoreNight): Double {
    val asleep = GooseSleepSummary.of(night).asleepMin
    return if (asleep > 0.0) asleep else ((night.endTs - night.startTs).coerceAtLeast(0L)) / 60.0
}
