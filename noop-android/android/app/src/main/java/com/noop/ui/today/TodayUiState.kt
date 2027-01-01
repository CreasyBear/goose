package com.noop.ui.today

import com.noop.domain.GooseSessionClocks
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.analytics.ChargeProvenance
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.BiohackStore
import com.noop.biohack.DoseEvent
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkDaySummaryRaw
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.PkWorkoutSummaryRaw
import com.noop.biohack.SAMPLE_BODY
import com.noop.biohack.logicalDay
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCaffeineOnBoard
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.twin.TwinStateId
import com.noop.core.CoreBodyContext
import com.noop.core.CoreReaderState
import com.noop.corebridge.VitalsAdapter
import com.noop.core.runCatchingCancellable
import com.noop.data.BaselineHrvMs
import com.noop.data.BaselineMinutes
import com.noop.data.BaselinePercent
import com.noop.data.BaselineRespRateRpm
import com.noop.data.BaselineRestingHrBpm
import com.noop.data.BaselineStrain21
import com.noop.data.CORE_TIME_SENSITIVE_DAY_TTL_MS
import com.noop.data.CoreDay
import com.noop.data.CoreHeartPoint
import com.noop.data.CoreMetric
import com.noop.data.CoreNight
import com.noop.data.CoreNightStage
import com.noop.data.DueReads
import com.noop.data.GooseScreenSnapshotCache
import com.noop.data.GooseStoreGateway
import com.noop.data.RrTimedRow
import com.noop.data.SleepNeed
import com.noop.data.TODAY_GATEWAY_BASELINE_METRICS
import com.noop.data.TodayBaselines
import com.noop.domain.DatasetKey
import com.noop.domain.GooseDayProvenance
import com.noop.domain.GooseLogic
import com.noop.prefs.TemperatureUnit
import com.noop.ui.AppViewModel
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.RecoveryStateReducer
import com.noop.ui.RecoveryUiState
import com.noop.ui.biohack.GoosePkActivityRowModel
import com.noop.ui.biohack.buildPkActivityRowModelsFromSnapshot
import com.noop.ui.biohack.formatActiveCarryoverSummary
import com.noop.ui.daytimeline.DayTimelineSnapshot
import com.noop.ui.daytimeline.loadDayTimelineSnapshot
import com.noop.loadLiveFoodDayState
import com.noop.projectSampleFoodDay
import com.noop.readmodel.FoodDayState
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.presenter.TodayCachedState
import com.noop.ui.presenter.canCacheBiohackLoad
import com.noop.ui.presenter.matchesCurrentToday
import com.noop.ui.presenter.putToday
import com.noop.ui.recovery.GooseChargeProvenanceText
import com.noop.ui.resolveCalibrationStatusForDay
import com.noop.ui.sleep.NightActions
import com.noop.ui.sleep.loadNightActions
import com.noop.ui.today.TodayTimeStreamEngine
import com.noop.ui.trends.GooseBaselines
import com.noop.ui.twin.TwinStateReadout
import com.noop.ui.twin.todayTwinGearRecord
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val TODAY_BASELINE_METRICS: List<CoreMetric> = TODAY_GATEWAY_BASELINE_METRICS
internal val todayIoDispatcher: CoroutineDispatcher = Dispatchers.IO
private const val TODAY_SECONDARY_REFRESH_COALESCE_MS: Long = 250L
internal const val TODAY_UNSETTLED_POLL_INTERVAL_MS: Long = CORE_TIME_SENSITIVE_DAY_TTL_MS + 1_000L

internal data class TodayHeroCommitToken(
    val datasetKey: DatasetKey,
    val refreshTick: Int,
    val sleepSettled: Boolean?,
    val snapshotKey: GooseScreenSnapshotCache.Key? = null,
)

internal fun shouldRunTodaySecondaryStage(
    committed: TodayHeroCommitToken?,
    expectedKey: DatasetKey,
    expectedRefreshTick: Int,
    lastSecondaryRun: TodayHeroCommitToken?,
    needsLandscapeHr: Boolean,
    isLandscape: Boolean = false,
): Boolean {
    if (isLandscape && !needsLandscapeHr) return false
    if (committed == null) return false
    if (committed.datasetKey != expectedKey || committed.refreshTick != expectedRefreshTick) return false
    if (needsLandscapeHr) return true
    return lastSecondaryRun != committed
}

internal data class GooseTodaySnapshot(
    val datasetKey: DatasetKey, val date: LocalDate, val day: CoreDay?,
    val baselines: Map<CoreMetric, Double>, val hrPoints: List<CoreHeartPoint>,
    val journalCount: Int, val provenance: GooseDayProvenance?, val chargeProvenance: ChargeProvenance?,
    val daytimeStressMean: Double? = null, val caffeineResidualMg: Double? = null,
    val nutritionSummary: FoodDayState? = null, val bedtimeEpochSec: Long? = null,
    val todayPkActivities: List<GoosePkActivityRowModel> = emptyList(),
    val pendingSchedules: List<PkPendingScheduleItem> = emptyList(),
    val dueCounts: com.noop.data.DueCounts = com.noop.data.DueCounts(),
    val activeCarryoverSummary: String? = null, val yesterdayCharge: Double? = null,
    val dayProfile: DayTimelineSnapshot? = null, val wakeGroup: NightActions? = null,
    /** This day's own sleep need, or one carried from at most three nights before it; never an older snapshot's. */
    val sleepNeed: SleepNeed? = null,
    val dayPkDoses: List<PkDoseInput> = emptyList(),
    val historyPkDoses: List<PkDoseInput> = emptyList(),
    val dayMealEpochsSec: List<Long> = emptyList(),
    /** The wearer's own caffeine, half-life override applied; null until the PK snapshot is in. */
    val caffeineSpec: PkCompoundSpec? = null,
    val taggedLatencyNightsCount: Int = 0,
    /** Today's numbers from the Swift `goose.todayCore` snapshot; null keeps the Kotlin stream engine. */
    val todayCore: TodayCoreBase? = null,
    /** Wave 1 calibration stage & Twin readout bound to this displayed day (`R1-05` / `KS-10`). */
    val calibrationStatus: GooseCalibrationStatus? = null,
    val twinReadout: TwinStateReadout? = null,
    /** True 36h circadian query window `[T - 86,400, T + 43,200)` (`129,600s`, never clamped to 30h). */
    val circadian36h: Circadian36hWindow? = null,
    val typedBaselines: TodayBaselines = TodayBaselines.fromLegacyMap(baselines),
    /** The store was asked for this day and could not answer: the dashes are not an empty day. */
    val dayReadFailed: Boolean = false,
    val doseRead: TodayRead = TodayRead.Done,
    /** The latest scored day before this one and its Recovery: what stands in while last night settles. */
    val lastScored: Pair<LocalDate, Double>? = null,
    /** Goose's own scores of this day are still to come, also when the day has no row yet. */
    val scoresBeingWorkedOut: Boolean = false,
    /** The days "prior 7d" leaves out could not be read, so there is no comparison. */
    val sevenDayNotLoaded: Boolean = false,
    /** When the reminder comes again, by slot key, for each due dose that is snoozed. It is still due. */
    val snoozedUntil: Map<String, Long> = emptyMap(),
    /** Programs whose row is there and cannot be read. A dose of them may be due and is in no list. */
    val programsNotRead: Int = 0,
)

internal data class TodayHeroLoadResult(
    val day: CoreDay?, val baselines: Map<CoreMetric, Double>,
    val provenance: GooseDayProvenance?, val chargeProvenance: ChargeProvenance?, val yesterdayCharge: Double? = null,
    val sleepNeed: SleepNeed? = null,
    val calibrationStatus: GooseCalibrationStatus? = null,
    val twinReadout: TwinStateReadout? = null,
    val typedBaselines: TodayBaselines = TodayBaselines.fromLegacyMap(baselines),
    val dayReadFailed: Boolean = false,
    val lastScored: Pair<LocalDate, Double>? = null,
    val scoresBeingWorkedOut: Boolean = false,
    /** The days "prior 7d" leaves out could not be read, so there is no comparison. */
    val sevenDayNotLoaded: Boolean = false,
)

internal data class TodaySecondaryLoadResult(
    val hrPoints: List<CoreHeartPoint>? = null, val journalCount: Int = 0,
    val daytimeStressMean: Double? = null, val caffeineResidualMg: Double? = null,
    val nutritionSummary: FoodDayState? = null, val bedtimeEpochSec: Long? = null,
    val todayPkActivities: List<GoosePkActivityRowModel> = emptyList(),
    val pendingSchedules: List<PkPendingScheduleItem> = emptyList(),
    val dueCounts: com.noop.data.DueCounts = com.noop.data.DueCounts(),
    val activeCarryoverSummary: String? = null, val dayProfile: DayTimelineSnapshot? = null,
    val wakeGroup: NightActions? = null,
    val dayPkDoses: List<PkDoseInput> = emptyList(),
    val historyPkDoses: List<PkDoseInput> = emptyList(),
    val dayMealEpochsSec: List<Long> = emptyList(),
    /** The wearer's own caffeine, half-life override applied; null until the PK snapshot is in. */
    val caffeineSpec: PkCompoundSpec? = null,
    val taggedLatencyNightsCount: Int = 0,
    /** Today's numbers from the Swift `goose.todayCore` snapshot; null keeps the Kotlin stream engine. */
    val todayCore: TodayCoreBase? = null,
    val circadian36h: Circadian36hWindow? = null,
    val doseReadFailed: Boolean = false,
    val snoozedUntil: Map<String, Long> = emptyMap(),
    val programsNotRead: Int = 0,
)

internal fun isSameTodaySnapshotContext(snapshot: GooseTodaySnapshot, selectedDate: LocalDate, expectedKey: DatasetKey): Boolean =
    snapshot.date == selectedDate && snapshot.datasetKey.sourceIdentity == expectedKey.sourceIdentity &&
        snapshot.datasetKey.metricKey == expectedKey.metricKey && snapshot.datasetKey.windowKey == expectedKey.windowKey &&
        snapshot.datasetKey.zoneId == expectedKey.zoneId

internal fun resolveMatchedTodaySnapshot(snapshot: GooseTodaySnapshot?, selectedDate: LocalDate, expectedKey: DatasetKey): GooseTodaySnapshot? =
    snapshot?.takeIf { isSameTodaySnapshotContext(it, selectedDate, expectedKey) }

internal fun mergeTodayHeroSnapshot(previous: GooseTodaySnapshot?, datasetKey: DatasetKey, date: LocalDate, hero: TodayHeroLoadResult): GooseTodaySnapshot {
    val carry = previous?.takeIf { isSameTodaySnapshotContext(it, date, datasetKey) }
    return GooseTodaySnapshot(
        datasetKey = datasetKey, date = date, day = hero.day, baselines = hero.baselines,
        hrPoints = carry?.hrPoints.orEmpty(), journalCount = carry?.journalCount ?: 0,
        provenance = hero.provenance, chargeProvenance = hero.chargeProvenance,
        daytimeStressMean = carry?.daytimeStressMean, caffeineResidualMg = carry?.caffeineResidualMg,
        nutritionSummary = carry?.nutritionSummary, bedtimeEpochSec = carry?.bedtimeEpochSec,
        todayPkActivities = carry?.todayPkActivities.orEmpty(), pendingSchedules = carry?.pendingSchedules.orEmpty(),
        dueCounts = carry?.dueCounts ?: com.noop.data.DueCounts(),
        activeCarryoverSummary = carry?.activeCarryoverSummary, yesterdayCharge = hero.yesterdayCharge,
        dayProfile = carry?.dayProfile, wakeGroup = carry?.wakeGroup,
        sleepNeed = hero.sleepNeed,
        dayPkDoses = carry?.dayPkDoses.orEmpty(),
        historyPkDoses = carry?.historyPkDoses.orEmpty(),
        dayMealEpochsSec = carry?.dayMealEpochsSec.orEmpty(),
        caffeineSpec = carry?.caffeineSpec,
        taggedLatencyNightsCount = carry?.taggedLatencyNightsCount ?: 0,
        todayCore = carry?.todayCore,
        calibrationStatus = hero.calibrationStatus ?: carry?.calibrationStatus,
        twinReadout = hero.twinReadout ?: carry?.twinReadout,
        circadian36h = carry?.circadian36h,
        typedBaselines = hero.typedBaselines,
        dayReadFailed = hero.dayReadFailed, lastScored = hero.lastScored,
        scoresBeingWorkedOut = hero.scoresBeingWorkedOut,
        sevenDayNotLoaded = hero.sevenDayNotLoaded,
        doseRead = carry?.doseRead ?: TodayRead.Loading,
        snoozedUntil = carry?.snoozedUntil.orEmpty(),
        programsNotRead = carry?.programsNotRead ?: 0,
    )
}

internal fun holdTodaySnapshot(mounted: GooseTodaySnapshot?, cached: TodayCachedState): GooseTodaySnapshot =
    if (cached.secondaryComplete) cached.snapshot else with(cached.snapshot) {
        mergeTodayHeroSnapshot(mounted, datasetKey, date, TodayHeroLoadResult(day, baselines, provenance, chargeProvenance, yesterdayCharge, sleepNeed, calibrationStatus, twinReadout, dayReadFailed = dayReadFailed, lastScored = lastScored, scoresBeingWorkedOut = scoresBeingWorkedOut, sevenDayNotLoaded = sevenDayNotLoaded))
    }

internal fun mergeTodaySecondarySnapshot(current: GooseTodaySnapshot?, selectedDate: LocalDate, expectedKey: DatasetKey, secondary: TodaySecondaryLoadResult): GooseTodaySnapshot? {
    val base = current?.takeIf { isSameTodaySnapshotContext(it, selectedDate, expectedKey) } ?: return current
    return base.copy(
        hrPoints = secondary.hrPoints ?: base.hrPoints, journalCount = secondary.journalCount,
        daytimeStressMean = secondary.daytimeStressMean, caffeineResidualMg = secondary.caffeineResidualMg,
        nutritionSummary = secondary.nutritionSummary, bedtimeEpochSec = secondary.bedtimeEpochSec,
        todayPkActivities = secondary.todayPkActivities, pendingSchedules = secondary.pendingSchedules,
        dueCounts = secondary.dueCounts,
        activeCarryoverSummary = secondary.activeCarryoverSummary, dayProfile = secondary.dayProfile, wakeGroup = secondary.wakeGroup,
        dayPkDoses = secondary.dayPkDoses, historyPkDoses = secondary.historyPkDoses,
        dayMealEpochsSec = secondary.dayMealEpochsSec, caffeineSpec = secondary.caffeineSpec, taggedLatencyNightsCount = secondary.taggedLatencyNightsCount,
        todayCore = secondary.todayCore,
        circadian36h = secondary.circadian36h ?: base.circadian36h,
        doseRead = if (secondary.doseReadFailed) TodayRead.Failed else TodayRead.Done,
        snoozedUntil = secondary.snoozedUntil,
        programsNotRead = secondary.programsNotRead,
    )
}

internal fun resolveTodayHeroRecoveryState(matchedSnapshot: GooseTodaySnapshot?, temp: TemperatureUnit): RecoveryUiState {
    if (matchedSnapshot == null) {
        return RecoveryStateReducer.reduce(loading = true, day = null, provenance = null, temp = temp)
    }
    val day = matchedSnapshot.day
    return gatedRecoveryState(
        day = day,
        provenance = matchedSnapshot.chargeProvenance,
        calibration = matchedSnapshot.calibrationStatus
            ?: day?.chargeBaselineNights?.let { GooseCalibrationStatus(validNights = it, nightsSinceUpdate = 0) },
        temp = temp,
    )
}

/** What Recovery is on a day, for Today's tile and the Recovery page alike: a score only once the baseline can carry one. */
internal fun gatedRecoveryState(
    day: CoreDay?,
    provenance: ChargeProvenance?,
    calibration: GooseCalibrationStatus?,
    temp: TemperatureUnit,
    drivers: com.noop.core.CoreChargeDrivers.Output? = null,
): RecoveryUiState {
    val effectiveCalibration = calibration
    if (effectiveCalibration != null && !effectiveCalibration.canShowRecoveryPct) {
        val suppressedDay = day?.copy(
            charge = null,
            chargeBaselineNights = effectiveCalibration.validNights,
        )
        val suppressedProv = provenance?.copy(scoreRaw = null)
        return when (effectiveCalibration.stage) {
            GooseCalibrationStage.SEEDING -> {
                if (suppressedDay != null && !suppressedDay.sleepSettled) {
                    RecoveryUiState.Settling()
                } else {
                    RecoveryUiState.WarmingUp(
                        validNights = effectiveCalibration.validNights,
                        target = GooseCalibrationStage.SEED_NIGHTS,
                    )
                }
            }
            GooseCalibrationStage.STALE -> RecoveryUiState.Unscored(com.noop.ui.UnscoredRecoveryReason.LOW_COVERAGE)
            GooseCalibrationStage.DAY0_EMPTY -> RecoveryUiState.Unscored(com.noop.ui.UnscoredRecoveryReason.MISSING_SLEEP)
            else -> RecoveryStateReducer.reduce(loading = false, day = suppressedDay, provenance = suppressedProv, temp = temp)
        }
    }
    return RecoveryStateReducer.reduce(
        loading = false,
        day = day,
        drivers = drivers,
        provenance = provenance,
        temp = temp,
    )
}

/**
 * Merges a shared-core [CoreDay] with a per-metric merged [com.noop.data.DailyMetric] so
 * Health Connect-only days (where CoreDay returns null because no strap row exists) still
 * populate Today hero & Twin with honest sleep, RHR, RMSSD, normalized SpO2, and source identity,
 * while gating recovery strictly through [calibration] (`#8`).
 */
internal fun mergeCoreDayWithMergedMetrics(
    coreDay: CoreDay?,
    mergedMetric: com.noop.data.DailyMetric?,
    calibration: GooseCalibrationStatus,
): CoreDay? {
    if (coreDay == null && mergedMetric == null) return null
    if (coreDay == null) {
        val m = mergedMetric!!
        return CoreDay(
            day = m.day,
            charge = calibration.displayedRecoveryPct(m.recovery),
            effort = m.strain,
            rest = null,
            sleepMinutes = m.totalSleepMin,
            deepMinutes = m.deepMin,
            remMinutes = m.remMin,
            lightMinutes = m.lightMin,
            efficiency = m.efficiency,
            restingHr = m.restingHr,
            hrv = m.avgHrv,
            respRate = m.respRateBpm,
            spo2 = com.noop.core.CoreDailyRows.normalizeSpo2Pct(m.spo2Pct),
            skinTempDev = m.skinTempDevC,
            steps = m.steps,
            heroSource = listOf(m.deviceId),
            chargeBaselineNights = calibration.validNights,
            sleepSettled = m.totalSleepMin != null,
        )
    }
    val m = mergedMetric
    val filledSpo2 = com.noop.core.CoreDailyRows.normalizeSpo2Pct(coreDay.spo2)
        ?: com.noop.core.CoreDailyRows.normalizeSpo2Pct(m?.spo2Pct)
    val mergedSources = buildList {
        addAll(coreDay.heroSource)
        if (m != null && m.deviceId.isNotBlank() && m.deviceId !in this) {
            val contributed = (coreDay.sleepMinutes == null && m.totalSleepMin != null) ||
                (coreDay.restingHr == null && m.restingHr != null) ||
                (coreDay.hrv == null && m.avgHrv != null) ||
                (coreDay.spo2 == null && m.spo2Pct != null) ||
                (coreDay.respRate == null && m.respRateBpm != null)
            if (contributed) add(m.deviceId)
        }
    }
    return coreDay.copy(
        charge = calibration.displayedRecoveryPct(coreDay.charge),
        sleepMinutes = coreDay.sleepMinutes ?: m?.totalSleepMin,
        deepMinutes = coreDay.deepMinutes ?: m?.deepMin,
        remMinutes = coreDay.remMinutes ?: m?.remMin,
        lightMinutes = coreDay.lightMinutes ?: m?.lightMin,
        efficiency = coreDay.efficiency ?: m?.efficiency,
        restingHr = coreDay.restingHr ?: m?.restingHr,
        hrv = coreDay.hrv ?: m?.avgHrv,
        respRate = coreDay.respRate ?: m?.respRateBpm,
        spo2 = filledSpo2,
        skinTempDev = coreDay.skinTempDev ?: m?.skinTempDevC,
        steps = coreDay.steps ?: m?.steps,
        heroSource = mergedSources,
        chargeBaselineNights = calibration.validNights,
    )
}

/** Gates any comparison/prior-day recovery figure strictly by THAT date's own calibration status (`#8`). */
internal fun resolveComparisonRecoveryForDate(
    rawRecovery: Double?,
    dateCalibration: GooseCalibrationStatus,
): Double? = dateCalibration.displayedRecoveryPct(rawRecovery)

/** Pure hero assembly shared by [loadTodayHeroCore] and contract tests (`#8`). */
internal fun resolveTodayHeroFromInputs(
    coreDay: CoreDay?,
    mergedMetric: com.noop.data.DailyMetric?,
    selectedDateCalibration: GooseCalibrationStatus,
    yesterdayRawRecovery: Double?,
    yesterdayCalibration: GooseCalibrationStatus,
    isPastDay: Boolean,
): Triple<CoreDay?, Double?, TwinStateReadout> {
    val day = mergeCoreDayWithMergedMetrics(coreDay, mergedMetric, selectedDateCalibration)
    val yesterdayRecovery = resolveComparisonRecoveryForDate(yesterdayRawRecovery, yesterdayCalibration)
    val twinReadout = selectedDateCalibration.twinReadout(
        isPastDay = isPastDay,
        liveState = TwinStateId.IDLE_PERCH,
        signals = TwinStateReadout.Signals(
            restingHrBpm = day?.restingHr,
            sleepMinutes = day?.sleepMinutes,
        ),
    )
    return Triple(day, yesterdayRecovery, twinReadout)
}

private suspend fun loadTodayHeroCore(context: Context, viewModel: AppViewModel, selectedDate: LocalDate, dayKey: String, today: LocalDate): TodayHeroLoadResult {
    if (GooseSampleSandbox.isSampleActive(context)) {
        val sample = viewModel.sampleSandbox.state.value
        val fixture = viewModel.sampleSandbox.fixture(anchorDate = today)
        val record = fixture.dayFor(selectedDate)
        val yesterday = fixture.dayFor(selectedDate.minusDays(1))
        val day = record?.toCoreDay(sample.calibrationStatus)
        val isPast = selectedDate.isBefore(today)
        val twinReadout = sample.calibrationStatus.twinReadout(
            isPastDay = isPast,
            liveState = TwinStateId.IDLE_PERCH,
            signals = TwinStateReadout.Signals(
                heartRateBpm = 56,
                restingHrBpm = day?.restingHr,
                sleepMinutes = day?.sleepMinutes,
            ),
        )
        return TodayHeroLoadResult(
            day = day,
            baselines = sampleTodayBaselines(fixture).toLegacyMap(),
            provenance = null,
            chargeProvenance = null,
            yesterdayCharge = yesterday?.let { sample.calibrationStatus.displayedRecoveryPct(it.charge) },
            // The sample's need is its "today" night's only: an earlier sample day draws no Sleep bar.
            sleepNeed = if (isPast) null else SleepNeed(460.0, selectedDate, carried = false),
            calibrationStatus = sample.calibrationStatus,
            twinReadout = twinReadout,
            typedBaselines = sampleTodayBaselines(fixture),
        )
    }
    GooseStoreGateway.openCoreReadBlocking(context)
    coroutineContext.ensureActive()
    val yesterdayDate = selectedDate.minusDays(1)
    val to = yesterdayDate.toString()
    val dayRead = runCatchingCancellable { GooseStoreGateway.readDayBlocking(dayKey) }
    val rawDay = dayRead.getOrNull()
    coroutineContext.ensureActive()
    val night = runCatchingCancellable {
        GooseStoreGateway.readNightOfDayBlocking(dayKey)?.night
    }.getOrNull()
    val reconciledDay = GooseLogic.withReconciledSleep(rawDay, night)
    val cachedMerged = viewModel.recentDays.value.firstOrNull { it.day == dayKey }
    val mergedMetric = cachedMerged ?: runCatchingCancellable {
        val hc = GooseStoreGateway.readRepoDailyMetrics(viewModel.repoHandle, "health-connect", dayKey, dayKey)
        val apple = GooseStoreGateway.readRepoDailyMetrics(viewModel.repoHandle, "apple-health", dayKey, dayKey)
        com.noop.core.CoreShownScores.onto(com.noop.ui.mergeDailyMetricsWithSourcePolicy(hc + apple).first)
            .firstOrNull { it.day == dayKey }
    }.getOrNull()
    val calibration = viewModel.resolveCalibrationStatusForDay(selectedDate)
    val yesterdayCalibration = viewModel.resolveCalibrationStatusForDay(yesterdayDate)
    val rawYesterdayRecovery = runCatchingCancellable {
        GooseStoreGateway.readSeriesBlocking(CoreMetric.Charge, to, to)
    }.getOrNull()?.firstOrNull()?.value
        ?: viewModel.recentDays.value.firstOrNull { it.day == to }?.recovery
    val isPast = selectedDate.isBefore(today)
    val (day, yesterdayCharge, twinReadout) = resolveTodayHeroFromInputs(
        coreDay = reconciledDay,
        mergedMetric = mergedMetric,
        selectedDateCalibration = calibration,
        yesterdayRawRecovery = rawYesterdayRecovery,
        yesterdayCalibration = yesterdayCalibration,
        isPastDay = isPast,
    )
    val lastScored = if (day?.sleepSettled != false || !calibration.canShowRecoveryPct) null else runCatchingCancellable {
        GooseStoreGateway.readSeriesBlocking(CoreMetric.Charge, selectedDate.minusDays(30).toString(), to)
            .lastOrNull { it.value.isFinite() }?.let { LocalDate.parse(it.day) to it.value }
    }.getOrNull()
    coroutineContext.ensureActive()
    val rawChargeProvenance = runCatchingCancellable {
        GooseChargeProvenanceText.forHeadline(GooseStoreGateway.readChargeProvenanceForDay(dayKey), day)
    }.getOrNull()
    val chargeProvenance = if (calibration.canShowRecoveryPct) rawChargeProvenance else rawChargeProvenance?.copy(scoreRaw = null)
    val week = GooseBaselines.weekBefore(TODAY_BASELINE_METRICS, selectedDate)
    val baselineMap = week.means
    val typedBaselines = TodayBaselines.fromLegacyMap(baselineMap)
    coroutineContext.ensureActive()
    val provenance = runCatchingCancellable { viewModel.resolveDayProvenance(dayKey, day?.heroSource.orEmpty()) }.getOrNull()
    val sleepNeed = runCatchingCancellable { GooseStoreGateway.readSleepNeed(viewModel.repoHandle, viewModel.activeStrapId, selectedDate) }.getOrNull()
    return TodayHeroLoadResult(day, typedBaselines.toLegacyMap(), provenance, chargeProvenance, yesterdayCharge, sleepNeed, calibration, twinReadout, typedBaselines, dayReadFailed = dayRead.isFailure, lastScored = lastScored,
        scoresBeingWorkedOut = runCatchingCancellable { com.noop.core.CoreRead.isBeingWorkedOut(dayKey) }.getOrDefault(false),
        sevenDayNotLoaded = week.notLoaded)
}

/**
 * What Today sends `goose.todayCore`: [river] is every dose the snapshot read, 45 days or more, that draws the stream. A curve is a
 * share of the highest level of the last eight days, so a shorter list draws another curve than the iPhone's. [confirmations] is the rest of the store's schedule-confirmation evidence, so Swift's due check-ins see
 * every dose that settles one (review R6-02c-2 F-1): every dose from 48 h before the civil day to 48 h after it, plus any
 * dose whose `externalRefId` is one of the day's slot keys, whenever it was logged.
 */
internal class TodayCoreDoses(
    val river: List<PkDoseInput>,
    val externalRefIds: Map<String, String>,
    val confirmations: List<DoseEvent>,
)

/** Blocking store reads: call off main (the secondary IO loader). */
internal fun selectTodayCoreDoses(
    pk: Pk24hSnapshot,
    store: BiohackStore,
    day: LocalDate,
    zone: ZoneId,
    referenceEpochSec: Long? = null,
): TodayCoreDoses {
    // One malformed historical dose (a non-finite amount the store kept) is skipped, never the whole Swift call (D48-3).
    fun sendable(dose: DoseEvent): PkDoseInput? = runCatching { dose.toPkDoseInput() }
        .onFailure { Log.w("TodayCore", "skipping dose ${dose.id}: not a valid dose (${it.message})") }.getOrNull()
    val river = pk.lookbackDoses.distinctBy { it.id }.mapNotNull(::sendable)
    val dayStart = day.atStartOfDay(zone).toEpochSecond()
    val dayEnd = day.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
    val nearby = store.dosesForWindow(dayStart - 48L * 3_600L, dayEnd + 48L * 3_600L)
    // The names a dose of this day or the two before can be logged under: with days between doses, one is still open then.
    val now = referenceEpochSec ?: PkSnapshotLoader.defaultScheduleReferenceEpochSec(day, zone)
    val slotKeys = if (pk.activeSchedules.isEmpty()) emptyList() else runCatching {
        store.daySlotKeys(day.minusDays(2).toString(), day.toString(), now)
    }.onFailure { Log.w("TodayCore", "no slot names for $day (${it.message})") }.getOrDefault(emptyList())
    val keyed = slotKeys.mapNotNull { key ->
        runCatching { store.findDoseByExternalRef(key) }
            .onFailure { Log.w("TodayCore", "skipping slot key $key: its stored dose is unreadable (${it.message})") }
            .getOrNull()
    }
    val evidence = (nearby + keyed).distinctBy { it.id }
    val riverIds = river.mapTo(HashSet()) { it.id }
    val confirmations = evidence.filter { it.id !in riverIds && sendable(it) != null }
    return TodayCoreDoses(
        river = river,
        externalRefIds = (pk.lookbackDoses + evidence).mapNotNull { d -> d.externalRefId?.let { d.id to it } }.toMap(),
        confirmations = confirmations,
    )
}

private suspend fun loadTodaySecondaryEnrichments(
    context: Context, viewModel: AppViewModel, selectedDate: LocalDate, dayKey: String,
    activeStrapId: String, zone: ZoneId, baseDay: CoreDay?, isToday: Boolean, includeHeartRateTrace: Boolean,
    publishPk: suspend (TodaySecondaryLoadResult) -> Unit,
): TodaySecondaryLoadResult = coroutineScope {
    val reading = GooseSessionClocks.current().capture(zone)
    val nowEpochSec = reading.epochSec
    if (GooseSampleSandbox.isSampleActive(context)) {
        val fixture = GooseSampleSandbox.fixtureFor(context, reading.logicalDay, zone)
        val pkLoader = PkSnapshotLoader(fixture.biohackStore, SamplePkTelemetrySource(fixture), todayIoDispatcher)
        val pk24hSnap = runCatchingCancellable { pkLoader.load24hSnapshot(selectedDate, zone) }.getOrNull()
        val dayPkDoses = pk24hSnap?.todayDoses?.map { it.toPkDoseInput() }.orEmpty()
        val historyPkDoses = pk24hSnap?.doseInputsByCompoundId?.values?.flatten().orEmpty()
        val dayMealEpochsSec = pk24hSnap?.mealEpochsSec.orEmpty()
        val early = TodaySecondaryLoadResult(
            caffeineResidualMg = pk24hSnap?.caffeineBedtime?.base?.residualMgAtBedtime,
            bedtimeEpochSec = pk24hSnap?.plannedBedtimeEpochSec,
            todayPkActivities = pk24hSnap?.let { buildPkActivityRowModelsFromSnapshot(it, nowEpochSec = nowEpochSec, zone = zone) }.orEmpty(),
            activeCarryoverSummary = pk24hSnap?.let { formatActiveCarryoverSummary(it, nowEpochSec.takeIf { isToday }) },
            dayPkDoses = dayPkDoses,
            historyPkDoses = historyPkDoses,
            dayMealEpochsSec = dayMealEpochsSec,
            caffeineSpec = pk24hSnap?.let { PkCaffeineOnBoard.specIn(it.allCompounds) },
        )
        publishPk(early)
        val (startSec, endSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
        val sampleHr = if (includeHeartRateTrace) {
            fixture.heartRateInRange(startSec, endSec).map { (ts, bpm) -> CoreHeartPoint(ts, bpm) }
        } else null
        val sampleRecord = fixture.dayFor(selectedDate)
        val sampleDue = if (isToday && pk24hSnap != null) {
            runCatchingCancellable {
                DueRows.sample(fixture.biohackStore, pk24hSnap.allCompounds, nowEpochSec, zone)
            }.getOrNull()
        } else null
        val circadian = loadCircadian36hWindow(
            context = context,
            viewModel = viewModel,
            anchorEpochSec = if (isToday) nowEpochSec else endSec,
            isHistorical = !isToday,
            zone = zone,
            preloadedDoses = dayPkDoses + historyPkDoses,
            preloadedMealEpochsSec = dayMealEpochsSec,
            selectedDate = selectedDate,
        )
        val dayProfile = runCatchingCancellable {
            loadDayTimelineSnapshot(context, viewModel, selectedDate, zone, light = true, preloadedPk = pk24hSnap)
        }.getOrNull()
        val sampleStressMean = VitalsAdapter.stress(sampleRecord?.daytimeStressMean)
        return@coroutineScope early.copy(
            hrPoints = sampleHr,
            journalCount = sampleRecord?.journalCount ?: 0,
            daytimeStressMean = sampleStressMean,
            nutritionSummary = projectSampleFoodDay(sampleRecord?.foodDay, dayKey, zone),
            pendingSchedules = sampleDue?.items.orEmpty(),
            snoozedUntil = sampleDue?.snoozedUntil.orEmpty(),
            programsNotRead = sampleDue?.unreadable.orEmpty().size,
            dueCounts = sampleDue?.counts ?: com.noop.data.DueCounts(),
            dayProfile = dayProfile,
            circadian36h = circadian,
        )
    }
    val (startSec, endSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    val hr = async {
        coroutineContext.ensureActive()
        if (includeHeartRateTrace) runCatchingCancellable { GooseStoreGateway.readHeartRateBlocking(startSec, endSec) }.getOrNull() else null
    }
    val journal = async {
        coroutineContext.ensureActive()
        runCatchingCancellable { GooseStoreGateway.readMergedJournalFromRepo(viewModel.repoHandle, activeStrapId, dayKey, dayKey) }.getOrDefault(emptyList())
    }
    val pkLoader = PkSnapshotLoader.create(context)
    val pk = async {
        coroutineContext.ensureActive()
        runCatchingCancellable {
            pkLoader?.load24hSnapshot(selectedDate, zone)
        }.getOrNull()
    }
    val wakeGroup = async {
        coroutineContext.ensureActive()
        if (isToday && baseDay?.sleepSettled == false) runCatchingCancellable {
            val epochs = GooseStoreGateway.readSleepEpochsForDay(dayKey)
            loadNightActions(selectedDate, zone, epochs?.takeIf { it.day == dayKey }?.nights?.map { it.startTs to it.endTs }, baseDay.wakeTarget)
                .firstOrNull { it.containsWakeCandidate }
        }.getOrNull() else null
    }
    val stressMean = async {
        coroutineContext.ensureActive()
        if (CoreReaderState.coreAvailable) runCatchingCancellable {
            readTodayStress(context, dayKey).mean
        }.getOrNull() else null
    }
    val nutritionSummary = async {
        coroutineContext.ensureActive()
        if (CoreReaderState.coreAvailable) {
            loadLiveFoodDayState(context, dayKey, zone, nowEpochSec)
        } else {
            null
        }
    }
    val taggedLatencyNightsCount = async {
        coroutineContext.ensureActive()
        runCatchingCancellable {
            TodayTimeStreamEngine.countTaggedSleepLatencyNights(GooseStoreGateway.biohackStoreBlocking(context, "sleep latency")?.listTrials().orEmpty())
        }.getOrDefault(0)
    }
    val pk24hSnap = pk.await()
    val dayPkDoses = pk24hSnap?.todayDoses?.map { it.toPkDoseInput() }.orEmpty()
    val historyPkDoses = pk24hSnap?.doseInputsByCompoundId?.values?.flatten().orEmpty()
    val dayMealEpochsSec = pk24hSnap?.mealEpochsSec.orEmpty()
    val early = TodaySecondaryLoadResult(
        caffeineResidualMg = pk24hSnap?.caffeineBedtime?.base?.residualMgAtBedtime,
        bedtimeEpochSec = pk24hSnap?.plannedBedtimeEpochSec,
        todayPkActivities = pk24hSnap?.let { buildPkActivityRowModelsFromSnapshot(it, nowEpochSec = nowEpochSec, zone = zone) }.orEmpty(),
        activeCarryoverSummary = pk24hSnap?.let { formatActiveCarryoverSummary(it, nowEpochSec.takeIf { isToday }) },
        dayPkDoses = dayPkDoses, historyPkDoses = historyPkDoses, dayMealEpochsSec = dayMealEpochsSec,
        caffeineSpec = pk24hSnap?.let { PkCaffeineOnBoard.specIn(it.allCompounds) },
    )
    publishPk(early)
    val circadian36h = async {
        coroutineContext.ensureActive()
        runCatchingCancellable {
            loadCircadian36hWindow(
                context = context, viewModel = viewModel,
                anchorEpochSec = if (isToday) nowEpochSec else endSec,
                isHistorical = !isToday, zone = zone,
                preloadedDoses = dayPkDoses + historyPkDoses,
                preloadedMealEpochsSec = dayMealEpochsSec,
                selectedDate = selectedDate,
            )
        }.getOrNull()
    }
    val dayProfile = runCatchingCancellable {
        loadDayTimelineSnapshot(context, viewModel, selectedDate, zone, light = true, preloadedPk = pk24hSnap)
    }.getOrNull()
    val todayCore = pk24hSnap?.let { pk ->
        val nadir = pk.nocturnalNadir
        val nadirStart = nadir.sleepStartEpochSec
        val nadirOffset = nadir.rhrNadirOffsetHours
        runCatchingCancellable {
            val sent = selectTodayCoreDoses(
                pk = pk,
                store = GooseStoreGateway.biohackStoreBlocking(context, "today's doses") ?: return@runCatchingCancellable null,
                day = selectedDate,
                zone = zone,
                referenceEpochSec = if (isToday) nowEpochSec else null,
            )
            suspend fun core(at: Long) = TodayCoreStream.load(
                day = selectedDate,
                nowEpochSec = at,
                plannedBedtimeEpochSec = pk.plannedBedtimeEpochSec,
                doses = sent.river,
                externalRefIds = sent.externalRefIds,
                mealEpochsSec = dayMealEpochsSec,
                schedules = pk.activeSchedules,
                mainNight = dayProfile?.mainNight,
                nadirEpochSec = if (nadirStart != null && nadirOffset != null) nadirStart + (nadirOffset * 3_600.0).toLong() else null,
                zone = zone,
                // No per-day Momentum ledger on Android (CoreMomentum owns the feed), so none is sent.
                archive = listOf(TodayCoreStream.archiveDayOf(todayTwinGearRecord(dayKey, baseDay, null, emptyList()))),
                confirmations = sent.confirmations,
                compoundOverrides = pk.overrides.values.toList(),
                customCompounds = pk.allCompounds.filter { ClinicalCatalog.findByIdOrAlias(it.id) == null },
                // The same body the day's Kotlin curves were built on, so one drink has one BAC on one day.
                body = CoreBodyContext.Body.of(pk.bodyContext),
            )
            // What is on board on a day that is over is what was there at its bedtime. The core knows when that was.
            val now = core(nowEpochSec)
            if (isToday || now == null) now else core(now.core.bedtimeEpochSec)
        }.onFailure { Log.w("TodayCore", "Swift Today snapshot unavailable; Today keeps the Kotlin engine: ${it.message}") }.getOrNull()
    }
    // The due list is the core's. When it cannot be read Today says so, and offers nothing.
    val due = if (isToday && pk24hSnap != null) {
        runCatchingCancellable {
            DueReads.load(context, pk24hSnap.allCompounds, nowEpochSec, zone)
        }.onFailure { Log.w("TodayDue", "due list unreadable: ${it.message}") }
    } else null
    early.copy(
        hrPoints = hr.await(), journalCount = journal.await().count { !isDailyNoteQuestion(it.question) },
        daytimeStressMean = stressMean.await(), nutritionSummary = nutritionSummary.await(),
        pendingSchedules = due?.getOrNull()?.items.orEmpty(),
        dueCounts = due?.getOrNull()?.counts ?: com.noop.data.DueCounts(), dayProfile = dayProfile, wakeGroup = wakeGroup.await(),
        taggedLatencyNightsCount = taggedLatencyNightsCount.await(), todayCore = todayCore,
        circadian36h = circadian36h.await(),
        doseReadFailed = pk24hSnap == null || due?.isFailure == true,
        snoozedUntil = due?.getOrNull()?.snoozedUntil.orEmpty(),
        programsNotRead = due?.getOrNull()?.unreadable.orEmpty().size,
    )
}

// =================================================================================================
// True 36h Circadian Query ([T - 86,400, T + 43,200), length 129,600s) & Complete R-R Pagination
// =================================================================================================

internal const val CIRCADIAN_36H_LOOKBACK_SEC: Long = 86_400L
internal const val CIRCADIAN_36H_LOOKAHEAD_SEC: Long = 43_200L
internal const val CIRCADIAN_NIGHT_OVERLAP_LOOKBACK_SEC: Long = 18L * 3_600L
internal const val DEFAULT_HR_GRAIN_SEC: Long = 300L
internal const val DEFAULT_RR_PAGE_LIMIT: Int = 6_000
internal const val DEFAULT_RR_MAX_ROWS: Int = 60_000

internal fun inferHrGrainSec(hrGrainLabel: String): Long = when {
    hrGrainLabel.contains("60s", ignoreCase = true) -> 60L
    hrGrainLabel.contains("1s", ignoreCase = true) || hrGrainLabel.contains("raw", ignoreCase = true) -> 1L
    else -> DEFAULT_HR_GRAIN_SEC
}

/** Honest sleep stage classification for 36h circadian queries: unknown is never fabricated as Light. */
enum class CircadianSleepStage { DEEP, REM, LIGHT, AWAKE, UNKNOWN }

data class CircadianSleepSegment(
    val startEpochSec: Long,
    val endEpochSec: Long,
    val stage: CircadianSleepStage,
)

data class CircadianEvent(
    val id: String,
    val epochSec: Long,
    val kind: Kind,
    val label: String,
) {
    enum class Kind { MEAL, DOSE, WORKOUT }
}

/**
 * True `[T - 86,400, T + 43,200)` (`129,600s`) circadian query model (`R1-05` / `M1` #5):
 * - Separates measured cutoff from forward forecast horizon.
 * - Captures straddling nights starting prior to `startEpochSec` and clips every stage to its session & window.
 * - Preserves `UNKNOWN` sleep stages instead of fabricating `LIGHT`.
 * - Carries sample/bucket duration ([hrGrainSec]) as structured data.
 */
data class Circadian36hWindow(
    val anchorEpochSec: Long,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val measuredCutoffEpochSec: Long,
    val hrSamples: List<CoreHeartPoint>,
    val hrGrainLabel: String,
    val sleepSegments: List<CircadianSleepSegment>,
    val nights: List<CoreNight>,
    val sleepMinHrBpm: Double?,
    val sleepMinHrEpochSec: Long?,
    val events: List<CircadianEvent>,
    val isHistorical: Boolean,
    val hrGrainSec: Long = inferHrGrainSec(hrGrainLabel),
) {
    val spanSeconds: Long get() = endEpochSec - startEpochSec
}

internal fun mapCircadianSleepStage(raw: String?): CircadianSleepStage = when (raw?.trim()?.lowercase()) {
    "deep" -> CircadianSleepStage.DEEP
    "rem" -> CircadianSleepStage.REM
    "light" -> CircadianSleepStage.LIGHT
    "wake", "awake" -> CircadianSleepStage.AWAKE
    else -> CircadianSleepStage.UNKNOWN
}

/**
 * Pure builder for the true 36h circadian window `[T - 86,400, T + 43,200)` (`129,600s` exact).
 * Adapts inclusive store responses to strict half-open bounds `[startEpochSec, endEpochSec)`,
 * preserves unknown sleep stages, clips stages to their owning session bounds, and blocks next-day
 * leakage on historical views. [lowest] is the core's lowest heart rate of the selected day's night.
 */
internal fun buildCircadian36hWindow(
    anchorEpochSec: Long,
    rawHrPoints: List<CoreHeartPoint>,
    rawNights: List<CoreNight>,
    rawEvents: List<CircadianEvent> = emptyList(),
    hrGrainLabel: String = "5 min mean",
    isHistorical: Boolean = false,
    measuredCutoffEpochSec: Long = anchorEpochSec,
    hrGrainSec: Long = inferHrGrainSec(hrGrainLabel),
    lowest: com.noop.core.CoreRead.LowestHeartRate? = null,
): Circadian36hWindow {
    val startSec = anchorEpochSec - CIRCADIAN_36H_LOOKBACK_SEC
    val endSec = anchorEpochSec + CIRCADIAN_36H_LOOKAHEAD_SEC
    val effectiveMeasuredCutoff = measuredCutoffEpochSec.coerceIn(startSec, endSec)
    val effectiveGrainSec = hrGrainSec.coerceAtLeast(1L)

    // Strict half-open [startSec, endSec) + measured cutoff guard:
    // on historical views effectiveMeasuredCutoff is exclusive next-midnight so ts == nextMidnight
    // NEVER leaks from the following day.
    val filteredHr = rawHrPoints
        .asSequence()
        .filter { pt ->
            pt.ts >= startSec &&
                pt.ts < endSec &&
                (if (isHistorical) pt.ts < effectiveMeasuredCutoff else pt.ts <= effectiveMeasuredCutoff) &&
                pt.bpm.isFinite() &&
                pt.bpm in 25.0..240.0
        }
        .sortedBy { it.ts }
        .toList()

    // Retain all intersecting nights (including straddling nights that began before startSec).
    val intersectingNights = rawNights
        .filter { night -> night.endTs > startSec && night.startTs < effectiveMeasuredCutoff && night.endTs > night.startTs }
        .sortedBy { it.startTs }

    val windowUpper = minOf(effectiveMeasuredCutoff, endSec)
    val clippedSegments = buildList<CircadianSleepSegment> {
        for (night in intersectingNights) {
            // Clip every stage to BOTH its owning session bounds AND the active window!
            val sessionLo = maxOf(night.startTs, startSec)
            val sessionHi = minOf(night.endTs, windowUpper)
            if (sessionHi <= sessionLo) continue
            if (night.stages.isNotEmpty()) {
                for (st in night.stages) {
                    val s0 = maxOf(st.start, sessionLo)
                    val s1 = minOf(st.end, sessionHi)
                    if (s1 > s0) {
                        add(CircadianSleepSegment(s0, s1, mapCircadianSleepStage(st.stage)))
                    }
                }
            } else {
                // Never fabricate Light sleep when a night carries no stage breakdown.
                add(CircadianSleepSegment(sessionLo, sessionHi, CircadianSleepStage.UNKNOWN))
            }
        }
    }

    // The night's lowest heart rate is the core's; it is shown when it falls in this window.
    val shownLowest = lowest?.takeIf { it.at in startSec..windowUpper }

    val eventUpper = if (isHistorical) effectiveMeasuredCutoff else endSec
    val filteredEvents = rawEvents
        .filter { ev ->
            ev.epochSec >= startSec &&
                ev.epochSec < eventUpper
        }
        .sortedBy { it.epochSec }

    return Circadian36hWindow(
        anchorEpochSec = anchorEpochSec,
        startEpochSec = startSec,
        endEpochSec = endSec,
        measuredCutoffEpochSec = effectiveMeasuredCutoff,
        hrSamples = filteredHr,
        hrGrainLabel = hrGrainLabel,
        sleepSegments = clippedSegments,
        nights = intersectingNights,
        sleepMinHrBpm = shownLowest?.bpm,
        sleepMinHrEpochSec = shownLowest?.at,
        events = filteredEvents,
        isHistorical = isHistorical,
        hrGrainSec = effectiveGrainSec,
    )
}

internal fun buildSampleCircadian36hWindow(
    context: Context,
    anchorEpochSec: Long,
    isHistorical: Boolean = false,
    zone: ZoneId = GooseSessionClocks.current().zone,
    preloadedDoses: List<PkDoseInput> = emptyList(),
    preloadedMealEpochsSec: List<Long> = emptyList(),
    selectedDate: LocalDate = logicalDay(Instant.ofEpochSecond(anchorEpochSec).atZone(zone)),
): Circadian36hWindow {
    val startSec = anchorEpochSec - CIRCADIAN_36H_LOOKBACK_SEC
    val endSec = anchorEpochSec + CIRCADIAN_36H_LOOKAHEAD_SEC
    val measuredCutoff = anchorEpochSec.coerceIn(startSec, endSec)
    val fixture = GooseSampleSandbox.fixtureFor(context, selectedDate, zone)
    val nightQueryFrom = startSec - CIRCADIAN_NIGHT_OVERLAP_LOOKBACK_SEC
    val rawHr = fixture.heartRateInRange(startSec, measuredCutoff).map { (ts, bpm) -> CoreHeartPoint(ts, bpm) }
    val rawNights = fixture.days
        .filter { it.sleepEndSec >= nightQueryFrom && it.sleepStartSec <= measuredCutoff }
        .map { it.toCoreNight() }
    val events = buildList<CircadianEvent> {
        preloadedMealEpochsSec.forEachIndexed { idx, ts ->
            add(CircadianEvent("meal_$idx", ts, CircadianEvent.Kind.MEAL, "Meal"))
        }
        preloadedDoses.distinctBy { it.id }.forEach { dose ->
            add(CircadianEvent("dose_${dose.id}", dose.takenAtEpochSec, CircadianEvent.Kind.DOSE, dose.compoundId))
        }
        fixture.workoutsInRange(startSec, measuredCutoff).forEachIndexed { idx, w ->
            add(CircadianEvent("workout_$idx", w.startTs, CircadianEvent.Kind.WORKOUT, w.sport))
        }
    }
    return buildCircadian36hWindow(
        anchorEpochSec = anchorEpochSec,
        rawHrPoints = rawHr,
        rawNights = rawNights,
        rawEvents = events,
        hrGrainLabel = "5 min mean",
        isHistorical = isHistorical,
        measuredCutoffEpochSec = measuredCutoff,
        hrGrainSec = 300L,
    )
}

internal suspend fun loadCircadian36hWindow(
    context: Context,
    viewModel: AppViewModel,
    anchorEpochSec: Long,
    isHistorical: Boolean = false,
    zone: ZoneId = GooseSessionClocks.current().zone,
    preloadedDoses: List<PkDoseInput> = emptyList(),
    preloadedMealEpochsSec: List<Long> = emptyList(),
    selectedDate: LocalDate = logicalDay(Instant.ofEpochSecond(anchorEpochSec).atZone(zone)),
    isSample: Boolean = false,
): Circadian36hWindow {
    val startSec = anchorEpochSec - CIRCADIAN_36H_LOOKBACK_SEC
    val endSec = anchorEpochSec + CIRCADIAN_36H_LOOKAHEAD_SEC
    val measuredCutoff = anchorEpochSec.coerceIn(startSec, endSec)
    if (isSample || GooseSampleSandbox.isSampleActive(context)) {
        return buildSampleCircadian36hWindow(
            context = context,
            anchorEpochSec = anchorEpochSec,
            isHistorical = isHistorical,
            zone = zone,
            preloadedDoses = preloadedDoses,
            preloadedMealEpochsSec = preloadedMealEpochsSec,
            selectedDate = selectedDate,
        )
    }
    GooseStoreGateway.openCoreReadBlocking(context)
    val nightQueryFrom = startSec - CIRCADIAN_NIGHT_OVERLAP_LOOKBACK_SEC
    val rawNights = runCatchingCancellable { GooseStoreGateway.readNightsBlocking(nightQueryFrom, measuredCutoff) }.getOrDefault(emptyList())
    val fineBuckets = runCatchingCancellable {
        GooseStoreGateway.readRepoHrBucketsUnion(viewModel.repoHandle, viewModel.activeStrapId, startSec, measuredCutoff, 60L)
    }.getOrDefault(emptyList())
    val (rawHr, grainLabel, grainSec) = if (fineBuckets.isNotEmpty()) {
        Triple(fineBuckets.map { CoreHeartPoint(it.bucket, it.avgBpm) }, "60s HR", 60L)
    } else {
        Triple(runCatchingCancellable { GooseStoreGateway.readHeartRateBlocking(startSec, measuredCutoff) }.getOrDefault(emptyList()), "5 min mean", 300L)
    }
    val events = buildList<CircadianEvent> {
        preloadedMealEpochsSec.forEachIndexed { idx, ts ->
            add(CircadianEvent("meal_$idx", ts, CircadianEvent.Kind.MEAL, "Meal"))
        }
        preloadedDoses.distinctBy { it.id }.forEach { dose ->
            add(CircadianEvent("dose_${dose.id}", dose.takenAtEpochSec, CircadianEvent.Kind.DOSE, dose.compoundId))
        }
        val workouts = runCatchingCancellable {
            GooseStoreGateway.readRepoWorkouts(viewModel.repoHandle, viewModel.activeStrapId, startSec, measuredCutoff, limit = 64)
        }.getOrDefault(emptyList())
        workouts.forEachIndexed { idx, w ->
            add(CircadianEvent("workout_$idx", w.startTs, CircadianEvent.Kind.WORKOUT, w.sport))
        }
    }
    return buildCircadian36hWindow(
        anchorEpochSec = anchorEpochSec,
        rawHrPoints = rawHr,
        rawNights = rawNights,
        rawEvents = events,
        hrGrainLabel = grainLabel,
        isHistorical = isHistorical,
        measuredCutoffEpochSec = measuredCutoff,
        hrGrainSec = grainSec,
        lowest = runCatchingCancellable { GooseStoreGateway.readNightOfDayBlocking(selectedDate.toString())?.lowest }.getOrNull(),
    )
}

/**
 * Complete paginated R-R read result (`R1-05` / Round 2):
 * exposes explicit [truncated] and [pageCount] so high-rate hours (e.g., 7,200 beats at 120 bpm)
 * never silently clip the final minutes behind a 6,000-row single-page cap.
 */
data class PaginatedRrResult(
    val rows: List<RrTimedRow>,
    val truncated: Boolean,
    val pageCount: Int,
    val fromEpochSec: Long,
    val toEpochSec: Long,
    val hitMaxRowsCap: Boolean = false,
)

/**
 * Reads ALL R-R intervals in half-open `[fromEpochSec, toEpochSec)` by paginating whenever a page
 * saturates [pageLimit], advancing by the boundary second so equal-timestamp beats (e.g., 2 beats/s
 * at 120 bpm with identical 500 ms intervals) are NEVER dropped OR duplicated across page splits.
 */
internal suspend fun readRrTimedPaginated(
    fromEpochSec: Long,
    toEpochSec: Long,
    pageLimit: Int = DEFAULT_RR_PAGE_LIMIT,
    maxTotalRows: Int = DEFAULT_RR_MAX_ROWS,
    fetchPage: suspend (from: Long, to: Long, limit: Int) -> List<RrTimedRow>?,
): PaginatedRrResult {
    if (toEpochSec <= fromEpochSec || pageLimit <= 0 || maxTotalRows <= 0) {
        return PaginatedRrResult(
            rows = emptyList(),
            truncated = false,
            pageCount = 0,
            fromEpochSec = fromEpochSec,
            toEpochSec = toEpochSec,
        )
    }

    val accumulated = ArrayList<RrTimedRow>()
    val stack = ArrayDeque<Pair<Long, Long>>()
    stack.addLast(fromEpochSec to toEpochSec)
    var pageCount = 0
    var truncated = false
    var hitMaxCap = false

    while (stack.isNotEmpty()) {
        val (lo, hi) = stack.removeLast()
        if (hi <= lo) continue
        val page = fetchPage(lo, hi, pageLimit)
        if (page == null) {
            truncated = true
            break
        }
        pageCount++
        val inBounds = page.filter { it.ts in lo until hi }
        if (page.size < pageLimit) {
            val remaining = maxTotalRows - accumulated.size
            if (inBounds.size > remaining) {
                accumulated.addAll(inBounds.take(remaining))
                truncated = true
                hitMaxCap = true
                break
            }
            accumulated.addAll(inBounds)
            continue
        }

        // Page saturated at pageLimit.
        if (inBounds.isEmpty()) {
            truncated = true
            break
        }
        val firstTs = inBounds.first().ts
        val lastTs = inBounds.last().ts
        if (lastTs > firstTs) {
            // Every second strictly before lastTs is guaranteed complete (sorted ASC by ts).
            val confirmed = inBounds.filter { it.ts < lastTs }
            val remaining = maxTotalRows - accumulated.size
            if (confirmed.size >= remaining) {
                accumulated.addAll(confirmed.take(remaining))
                truncated = true
                hitMaxCap = true
                break
            }
            accumulated.addAll(confirmed)
            // Re-query [lastTs, hi) so ALL beats at the boundary second lastTs are fetched intact.
            stack.addLast(lastTs to hi)
        } else {
            // Single second [lastTs, lastTs + 1) alone saturated pageLimit: keep what arrived, mark truncated,
            // and continue reading subsequent seconds so later minutes are still recovered.
            truncated = true
            val remaining = maxTotalRows - accumulated.size
            if (inBounds.size >= remaining) {
                accumulated.addAll(inBounds.take(remaining))
                hitMaxCap = true
                break
            }
            accumulated.addAll(inBounds)
            if (lastTs + 1L < hi) {
                stack.addLast((lastTs + 1L) to hi)
            }
        }
    }

    return PaginatedRrResult(
        rows = accumulated,
        truncated = truncated,
        pageCount = pageCount,
        fromEpochSec = fromEpochSec,
        toEpochSec = toEpochSec,
        hitMaxRowsCap = hitMaxCap,
    )
}

internal fun isTodayNoStrapData(day: CoreDay?, dayWorkoutsCount: Int = 0): Boolean =
    day == null || (
        day.charge == null &&
            day.rest == null &&
            day.sleepMinutes == null &&
            day.hrv == null &&
            day.restingHr == null &&
            ((day.effort ?: 0.0) <= 0.0 && dayWorkoutsCount == 0)
        )

@Composable
internal fun rememberTodayZone(coreRevision: Long): ZoneId = remember(coreRevision) { GooseSessionClocks.current().zone }

@Composable
internal fun rememberTodaySnapshot(
    viewModel: AppViewModel, selectedDate: LocalDate, today: LocalDate, isToday: Boolean, zone: ZoneId,
    activeStrapId: String, isLandscape: Boolean, key: GooseScreenSnapshotCache.Key, expectedKey: DatasetKey,
): Pair<GooseTodaySnapshot?, Boolean> {
    val context = LocalContext.current
    val cache = viewModel.gooseSnapshots
    var refreshTick by remember { mutableIntStateOf(0) }
    var settledPollTick by remember { mutableIntStateOf(0) }
    val heroReadMark = remember { TodayHeroReadMark() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val initialHit = remember(cache, key) { cache.peek<TodayCachedState>(key) }
    val heldKey = remember(key) {
        key.copy(
            route = "today_held",
            isToday = false,
            coreRevision = 0,
            biohackGeneration = 0,
            foodRevision = 0,
            localEpoch = 0,
            variant = key.variant.substringBefore("|sm:"),
        )
    }
    val heldSeed = remember(cache, selectedDate, key.readerScope) {
        if (initialHit != null) null else cache.peek<TodayCachedState>(heldKey)?.value?.snapshot
    }
    var snapshot by remember(cache, selectedDate, key.readerScope) { mutableStateOf(initialHit?.value?.snapshot ?: heldSeed) }
    var seededFromHeld by remember(cache, selectedDate, key.readerScope) { mutableStateOf(heldSeed != null) }
    // A day that could not be read is never kept: the next visit reads it again.
    LaunchedEffect(snapshot) { snapshot?.takeUnless { it.dayReadFailed }?.let { cache.putToday(heldKey, it, null, null) } }
    var heroCommitToken by remember(cache, selectedDate, key.readerScope) {
        mutableStateOf(initialHit?.takeIf { it.fresh }?.value?.heroCommitToken?.copy(refreshTick = 0))
    }
    var lastSecondaryCommitToken by remember(cache, selectedDate, key.readerScope) {
        mutableStateOf(initialHit?.takeIf { it.fresh }?.value?.lastSecondaryCommitToken?.copy(refreshTick = 0))
    }
    var lastSeenKey by remember { mutableStateOf(key) }
    LaunchedEffect(key) { if (key != lastSeenKey) { lastSeenKey = key; refreshTick++ } }
    val matchedSnapshot = resolveMatchedTodaySnapshot(snapshot, selectedDate, expectedKey)

    // Stage 1 (fast critical path)
    LaunchedEffect(key, refreshTick, settledPollTick, isLandscape) {
        if (isLandscape) return@LaunchedEffect
        if (settledPollTick == 0) {
            cache.peek<TodayCachedState>(key)?.takeIf { it.fresh }?.value?.let { cached ->
                snapshot = holdTodaySnapshot(snapshot, cached); seededFromHeld = false
                heroCommitToken = cached.heroCommitToken?.copy(refreshTick = refreshTick)
                if (cached.secondaryComplete) lastSecondaryCommitToken = cached.lastSecondaryCommitToken?.copy(refreshTick = refreshTick)
                return@LaunchedEffect
            }
        }
        val reading = GooseSessionClocks.current().capture(zone)
        val hero = withContext(todayIoDispatcher + reading.element()) {
            loadTodayHeroCore(context, viewModel, selectedDate, selectedDate.toString(), reading.logicalDay)
        }
        heroReadMark.atMs = SystemClock.elapsedRealtime()
        if (!key.matchesCurrentToday(cache, context)) return@LaunchedEffect
        val nextCommitToken = TodayHeroCommitToken(expectedKey, refreshTick, hero.day?.sleepSettled, key)
        val secondaryComplete = lastSecondaryCommitToken == nextCommitToken
        snapshot = mergeTodayHeroSnapshot(snapshot, expectedKey, selectedDate, hero)
        heroCommitToken = nextCommitToken; seededFromHeld = false
        val cacheSnapshot = if (secondaryComplete) snapshot else mergeTodayHeroSnapshot(null, expectedKey, selectedDate, hero)
        if (!hero.dayReadFailed) cache.putToday(key, cacheSnapshot, nextCommitToken, nextCommitToken.takeIf { secondaryComplete })
    }

    // Stage 2 (decoupled secondary enrichments)
    LaunchedEffect(key, refreshTick, isLandscape, heroCommitToken) {
        if (isLandscape) return@LaunchedEffect
        if (cache.peek<TodayCachedState>(key)?.let { it.fresh && it.value.secondaryComplete } == true) return@LaunchedEffect
        val committed = heroCommitToken
        if (!shouldRunTodaySecondaryStage(committed, expectedKey, refreshTick, lastSecondaryCommitToken, needsLandscapeHr = false, isLandscape = isLandscape)) return@LaunchedEffect
        val alreadyHydrated = lastSecondaryCommitToken?.datasetKey?.let { prev ->
            prev.sourceIdentity == expectedKey.sourceIdentity && prev.metricKey == expectedKey.metricKey &&
                prev.windowKey == expectedKey.windowKey && prev.zoneId == expectedKey.zoneId
        } == true
        if (alreadyHydrated) delay(TODAY_SECONDARY_REFRESH_COALESCE_MS)
        val baseDay = snapshot?.takeIf { isSameTodaySnapshotContext(it, selectedDate, expectedKey) }?.day
        val startGeneration = BiohackMutationSignal.generation.value
        val reading = GooseSessionClocks.current().capture(zone)
        val secondary = withContext(todayIoDispatcher + reading.element()) {
            loadTodaySecondaryEnrichments(context, viewModel, selectedDate, selectedDate.toString(), activeStrapId, zone, baseDay, isToday, false) { pk ->
                withContext(Dispatchers.Main.immediate) {
                    if (key.matchesCurrentToday(cache, context)) {
                        snapshot = resolveMatchedTodaySnapshot(snapshot, selectedDate, expectedKey)?.copy(
                            caffeineResidualMg = pk.caffeineResidualMg, bedtimeEpochSec = pk.bedtimeEpochSec,
                            todayPkActivities = pk.todayPkActivities, activeCarryoverSummary = pk.activeCarryoverSummary,
                            dayPkDoses = pk.dayPkDoses, historyPkDoses = pk.historyPkDoses, dayMealEpochsSec = pk.dayMealEpochsSec,
                        ) ?: snapshot
                    }
                }
            }
        }
        if (!key.matchesCurrentToday(cache, context)) return@LaunchedEffect
        snapshot = mergeTodaySecondarySnapshot(snapshot, selectedDate, expectedKey, secondary)
        lastSecondaryCommitToken = committed
        if (!secondary.doseReadFailed && snapshot?.dayReadFailed != true && key.canCacheBiohackLoad(startGeneration)) cache.putToday(key, snapshot, heroCommitToken, committed)
    }

    // Lifecycle-gated foreground TTL poll
    // New data re-reads through the snapshot key's core revision. An unsettled day also re-reads once per return to
    // the foreground and, while STARTED, at most every 10 min after its last hero read (TodayUnsettledRefresh).
    val unsettledToday = !isLandscape && isToday && matchedSnapshot?.day?.sleepSettled == false
    LaunchedEffect(lifecycleOwner, selectedDate, unsettledToday) {
        if (!unsettledToday) return@LaunchedEffect
        var firstStart = true
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val wait = TodayUnsettledRefresh.rereadDelayMs(firstStart, heroReadMark.atMs, SystemClock.elapsedRealtime())
            firstStart = false
            if (wait != null) {
                delay(wait)
                settledPollTick++
                delay(TODAY_UNSETTLED_POLL_INTERVAL_MS)
            }
            while (true) {
                val due = TodayUnsettledRefresh.fallbackDelayMs(heroReadMark.atMs, SystemClock.elapsedRealtime())
                if (due > 0L) {
                    delay(due)
                } else {
                    settledPollTick++
                    // Let the read land (and outlast the core's read cache) before looking at the clock again.
                    delay(TODAY_UNSETTLED_POLL_INTERVAL_MS)
                }
            }
        }
    }
    return snapshot to seededFromHeld
}

internal fun SampleDayRecord.toCoreDay(
    calibration: GooseCalibrationStatus = GooseCalibrationStatus(validNights = 14, nightsSinceUpdate = 0),
): CoreDay = CoreDay(
    day = dayIso,
    charge = calibration.displayedRecoveryPct(charge),
    effort = GooseLogic.whoopStrainToStoredEffort(effort),
    rest = rest,
    sleepMinutes = sleepMinutes,
    deepMinutes = deepMinutes,
    remMinutes = remMinutes,
    lightMinutes = lightMinutes,
    efficiency = efficiency,
    restingHr = restingHr,
    hrv = hrv,
    respRate = respRate,
    spo2 = spo2,
    skinTempDev = skinTempDev,
    steps = steps,
    heroSource = listOf("sample-goose-01"),
    editedSleep = false,
    chargeConfidence = "solid",
    chargeBaselineNights = calibration.validNights,
    feverFlagged = false,
    sleepSettled = true,
)

internal fun SampleDayRecord.toCoreNight(): CoreNight = CoreNight(
    startTs = sleepStartSec,
    endTs = sleepEndSec,
    efficiency = efficiency,
    restingHr = restingHr,
    hrv = hrv,
    edited = false,
    stages = sleepStages.map { CoreNightStage(it.stage, it.startSec, it.endSec) },
    minutes = mapOf(
        "deep" to deepMinutes,
        "rem" to remMinutes,
        "light" to lightMinutes,
        "wake" to ((sleepEndSec - sleepStartSec) / 60.0 - sleepMinutes).coerceAtLeast(0.0),
    ),
)

internal fun sampleTodayBaselines(fixture: SampleDayFixture): TodayBaselines = TodayBaselines(
    chargePct = fixture.baselines["recovery"]?.takeIf { it.isFinite() }?.let(::BaselinePercent),
    sleepActualMin = fixture.baselines["sleepMinutes"]?.takeIf { it.isFinite() }?.let(::BaselineMinutes),
    strain21 = fixture.baselines["strain"]?.takeIf { it.isFinite() }?.let(::BaselineStrain21),
    hrvRmssdMs = fixture.baselines["hrv"]?.takeIf { it.isFinite() }?.let(::BaselineHrvMs),
    restingHrBpm = fixture.baselines["restingHr"]?.takeIf { it.isFinite() }?.let(::BaselineRestingHrBpm),
    respRateRpm = fixture.baselines["respRate"]?.takeIf { it.isFinite() }?.let(::BaselineRespRateRpm),
)

internal class SamplePkTelemetrySource(
    private val fixture: SampleDayFixture,
) : PkTelemetrySource {
    /** The sample persona's declared body, named once beside the fixture it belongs to. */
    override fun readBodyContext(): PkBodyContext = SAMPLE_BODY

    override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> =
        fixture.mealEpochsForDays(dayKeys)

    override fun readDailySeries(metric: CoreMetric, fromDayIso: String, toDayIso: String): Map<String, Double> =
        fixture.days
            .asSequence()
            .filter { it.dayIso in fromDayIso..toDayIso }
            .mapNotNull { rec ->
                val value = when (metric) {
                    CoreMetric.RestingHr -> rec.restingHr.toDouble()
                    CoreMetric.Hrv -> rec.hrv
                    CoreMetric.Charge -> rec.charge
                    CoreMetric.Rest -> rec.rest
                    CoreMetric.Effort -> GooseLogic.whoopStrainToStoredEffort(rec.effort)
                    CoreMetric.SleepMinutes -> rec.sleepMinutes
                    CoreMetric.RespRate -> rec.respRate
                    CoreMetric.Spo2 -> rec.spo2
                    CoreMetric.SkinTemp -> rec.skinTempDev
                    else -> null
                } ?: return@mapNotNull null
                rec.dayIso to value
            }
            .toMap()

    override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? {
        val rec = fixture.dayFor(day) ?: return null
        return PkNocturnalSleepRaw(
            sleepStartEpochSec = rec.sleepStartSec,
            sleepEndEpochSec = rec.sleepEndSec,
            hrPoints = fixture.heartRateInRange(rec.sleepStartSec, rec.sleepEndSec),
        )
    }


    override fun readDaySummary(dayIso: String): PkDaySummaryRaw? =
        fixture.dayForIso(dayIso)?.toPkSummary()

    override fun readDailySummaries(fromDayIso: String, toDayIso: String): Map<String, PkDaySummaryRaw> =
        fixture.days
            .filter { it.dayIso in fromDayIso..toDayIso }
            .associate { it.dayIso to it.toPkSummary() }

    override fun readWorkoutsInWindow(startEpochSec: Long, endEpochSec: Long): List<PkWorkoutSummaryRaw> =
        fixture.workoutsInRange(startEpochSec, endEpochSec).map { w ->
            PkWorkoutSummaryRaw(
                id = "${w.deviceId}_${w.startTs}_${w.sport}",
                sport = w.sport,
                startEpochSec = w.startTs,
                endEpochSec = w.endTs,
                strain = w.strain,
                avgHr = w.avgHr,
                maxHr = w.maxHr,
                record = w,
            )
        }

    override fun readHeartRateWindow(startEpochSec: Long, endEpochSec: Long): List<Pair<Long, Double>> =
        fixture.heartRateInRange(startEpochSec, endEpochSec)

    override fun readDaytimeStressMean(dayIso: String): Double? =
        VitalsAdapter.stress(fixture.dayForIso(dayIso)?.daytimeStressMean)

    private fun SampleDayRecord.toPkSummary(): PkDaySummaryRaw = PkDaySummaryRaw(
        dayIso = dayIso,
        sleepPerfPct = rest,
        asleepMinutes = sleepMinutes,
        deepMinutes = deepMinutes,
        remMinutes = remMinutes,
        restingHrBpm = restingHr.toDouble(),
        hrvMs = hrv,
        recoveryPct = charge,
        dayStrain = effort,
        feverFlagged = false,
    )
}
