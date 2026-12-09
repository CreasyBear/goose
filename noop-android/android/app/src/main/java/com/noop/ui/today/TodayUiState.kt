package com.noop.ui.today

import android.content.Context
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
import com.noop.BuildConfig
import com.noop.analytics.ChargeProvenance
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.pk.PkDoseInput
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreSleepDebt
import com.noop.core.CoreSleepProvenance
import com.noop.core.CoreStress
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.ui.AppViewModel
import com.noop.ui.goose.DatasetKey
import com.noop.ui.trends.GooseBaselines
import com.noop.ui.recovery.GooseChargeProvenanceText
import com.noop.ui.GooseDayProvenance
import com.noop.ui.GooseLogic
import com.noop.ui.biohack.GoosePkActivityRowModel
import com.noop.ui.GooseScreenSnapshotCache
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.nutrition.NutritionDaySummary
import com.noop.ui.RecoveryStateReducer
import com.noop.ui.RecoveryUiState
import com.noop.ui.TodayCachedState
import com.noop.ui.biohack.buildPkActivityRowModelsFromSnapshot
import com.noop.ui.canCacheBiohackLoad
import com.noop.ui.nutrition.extractNutritionDaySummary
import com.noop.ui.biohack.formatActiveCarryoverSummary
import com.noop.ui.matchesCurrentToday
import com.noop.ui.putToday
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.readMergedJournal
import com.noop.ui.sleep.NightActions
import com.noop.ui.sleep.loadNightActions
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val TODAY_BASELINE_METRICS: List<CoreRead.Metric> = listOf(
    CoreRead.Metric.Charge, CoreRead.Metric.Rest, CoreRead.Metric.Effort,
    CoreRead.Metric.Hrv, CoreRead.Metric.RestingHr, CoreRead.Metric.RespRate,
)
internal val todayIoDispatcher: CoroutineDispatcher = Dispatchers.IO
private const val TODAY_SECONDARY_REFRESH_COALESCE_MS: Long = 250L
internal const val TODAY_UNSETTLED_POLL_INTERVAL_MS: Long = CoreRead.TIME_SENSITIVE_DAY_TTL_MS + 1_000L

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
    val datasetKey: DatasetKey, val date: LocalDate, val day: CoreRead.Day?,
    val baselines: Map<CoreRead.Metric, Double>, val hrPoints: List<CoreRead.HeartPoint>,
    val journalCount: Int, val provenance: GooseDayProvenance?, val chargeProvenance: ChargeProvenance?,
    val daytimeStressMean: Double? = null, val caffeineResidualMg: Double? = null,
    val nutritionSummary: NutritionDaySummary? = null, val bedtimeEpochSec: Long? = null,
    val todayPkActivities: List<GoosePkActivityRowModel> = emptyList(),
    val pendingSchedules: List<PkPendingScheduleItem> = emptyList(),
    val activeCarryoverSummary: String? = null, val yesterdayCharge: Double? = null,
    val dayProfile: DayTimelineSnapshot? = null, val wakeGroup: NightActions? = null,
    val sleepNeedMinutes: Double? = null,
    val dayPkDoses: List<PkDoseInput> = emptyList(),
    val historyPkDoses: List<PkDoseInput> = emptyList(),
    val dayMealEpochsSec: List<Long> = emptyList(),
    val taggedLatencyNightsCount: Int = 0,
)

internal data class TodayHeroLoadResult(
    val day: CoreRead.Day?, val baselines: Map<CoreRead.Metric, Double>,
    val provenance: GooseDayProvenance?, val chargeProvenance: ChargeProvenance?, val yesterdayCharge: Double? = null,
    val sleepNeedMinutes: Double? = null,
)

internal data class TodaySecondaryLoadResult(
    val hrPoints: List<CoreRead.HeartPoint>? = null, val journalCount: Int = 0,
    val daytimeStressMean: Double? = null, val caffeineResidualMg: Double? = null,
    val nutritionSummary: NutritionDaySummary? = null, val bedtimeEpochSec: Long? = null,
    val todayPkActivities: List<GoosePkActivityRowModel> = emptyList(),
    val pendingSchedules: List<PkPendingScheduleItem> = emptyList(),
    val activeCarryoverSummary: String? = null, val dayProfile: DayTimelineSnapshot? = null,
    val wakeGroup: NightActions? = null,
    val dayPkDoses: List<PkDoseInput> = emptyList(),
    val historyPkDoses: List<PkDoseInput> = emptyList(),
    val dayMealEpochsSec: List<Long> = emptyList(),
    val taggedLatencyNightsCount: Int = 0,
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
        activeCarryoverSummary = carry?.activeCarryoverSummary, yesterdayCharge = hero.yesterdayCharge,
        dayProfile = carry?.dayProfile, wakeGroup = carry?.wakeGroup,
        sleepNeedMinutes = hero.sleepNeedMinutes ?: carry?.sleepNeedMinutes,
        dayPkDoses = carry?.dayPkDoses.orEmpty(),
        historyPkDoses = carry?.historyPkDoses.orEmpty(),
        dayMealEpochsSec = carry?.dayMealEpochsSec.orEmpty(),
        taggedLatencyNightsCount = carry?.taggedLatencyNightsCount ?: 0,
    )
}

internal fun holdTodaySnapshot(mounted: GooseTodaySnapshot?, cached: TodayCachedState): GooseTodaySnapshot =
    if (cached.secondaryComplete) cached.snapshot else with(cached.snapshot) {
        mergeTodayHeroSnapshot(mounted, datasetKey, date, TodayHeroLoadResult(day, baselines, provenance, chargeProvenance, yesterdayCharge, sleepNeedMinutes))
    }

internal fun mergeTodaySecondarySnapshot(current: GooseTodaySnapshot?, selectedDate: LocalDate, expectedKey: DatasetKey, secondary: TodaySecondaryLoadResult): GooseTodaySnapshot? {
    val base = current?.takeIf { isSameTodaySnapshotContext(it, selectedDate, expectedKey) } ?: return current
    return base.copy(
        hrPoints = secondary.hrPoints ?: base.hrPoints, journalCount = secondary.journalCount,
        daytimeStressMean = secondary.daytimeStressMean, caffeineResidualMg = secondary.caffeineResidualMg,
        nutritionSummary = secondary.nutritionSummary, bedtimeEpochSec = secondary.bedtimeEpochSec,
        todayPkActivities = secondary.todayPkActivities, pendingSchedules = secondary.pendingSchedules,
        activeCarryoverSummary = secondary.activeCarryoverSummary, dayProfile = secondary.dayProfile, wakeGroup = secondary.wakeGroup,
        dayPkDoses = secondary.dayPkDoses, historyPkDoses = secondary.historyPkDoses,
        dayMealEpochsSec = secondary.dayMealEpochsSec, taggedLatencyNightsCount = secondary.taggedLatencyNightsCount,
    )
}

internal fun resolveTodayHeroRecoveryState(matchedSnapshot: GooseTodaySnapshot?, temp: TemperatureUnit): RecoveryUiState =
    RecoveryStateReducer.reduce(loading = matchedSnapshot == null, day = matchedSnapshot?.day, provenance = matchedSnapshot?.chargeProvenance, temp = temp)

private suspend fun loadTodayHeroCore(context: Context, viewModel: AppViewModel, selectedDate: LocalDate, dayKey: String): TodayHeroLoadResult {
    CoreRead.open(context)
    coroutineContext.ensureActive()
    val to = selectedDate.minusDays(1).toString()
    val rawDay = runCatchingCancellable { CoreRead.day(dayKey) }.getOrNull()
    coroutineContext.ensureActive()
    val night = runCatchingCancellable {
        com.noop.data.readWakeDateNights(selectedDate, ZoneId.systemDefault()).maxByOrNull { it.endTs - it.startTs }
    }.getOrNull()
    val day = GooseLogic.withReconciledSleep(rawDay, night)
    coroutineContext.ensureActive()
    val chargeProvenance = runCatchingCancellable { GooseChargeProvenanceText.forHeadline(CoreChargeProvenance.forDay(dayKey), day) }.getOrNull()
    val baselines = TODAY_BASELINE_METRICS.mapNotNull { m ->
        coroutineContext.ensureActive()
        GooseBaselines.sevenDayBaseline(m, selectedDate)?.let { m to it }
    }.toMap()
    coroutineContext.ensureActive()
    val yesterdayCharge = runCatchingCancellable { CoreRead.series(CoreRead.Metric.Charge, to, to) }.getOrNull()?.firstOrNull()?.value
    coroutineContext.ensureActive()
    val provenance = runCatchingCancellable { viewModel.resolveDayProvenance(dayKey, day?.heroSource.orEmpty()) }.getOrNull()
    val sleepNeedMinutes = runCatchingCancellable { CoreSleepDebt.read(from = selectedDate)?.asOf(selectedDate)?.needMin }.getOrNull()
    return TodayHeroLoadResult(day, baselines, provenance, chargeProvenance, yesterdayCharge, sleepNeedMinutes)
}

private suspend fun loadTodaySecondaryEnrichments(
    context: Context, viewModel: AppViewModel, selectedDate: LocalDate, dayKey: String,
    activeStrapId: String, zone: ZoneId, baseDay: CoreRead.Day?, isToday: Boolean, includeHeartRateTrace: Boolean,
): TodaySecondaryLoadResult {
    val (startSec, endSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    coroutineContext.ensureActive()
    val hr = if (includeHeartRateTrace) runCatchingCancellable { CoreRead.heartRate(startSec, endSec) }.getOrNull() else null
    coroutineContext.ensureActive()
    val journal = runCatchingCancellable { readMergedJournal(viewModel.repo, activeStrapId, dayKey, dayKey) }.getOrDefault(emptyList())
    coroutineContext.ensureActive()
    val pkLoader = PkSnapshotLoader.create(context)
    val pk24hSnap = runCatchingCancellable {
        val store = BiohackStoreProvider.get(context)
        if (BuildConfig.ENABLE_DEMO) BiohackStoreProvider.seedSyntheticDemoIfEmpty(store, selectedDate)
        pkLoader.load24hSnapshot(selectedDate, zone)
    }.getOrNull()
    coroutineContext.ensureActive()
    val nowEpochSec = Instant.now().epochSecond
    val caffeineResidualMg = pk24hSnap?.caffeineBedtime?.base?.residualMgAtBedtime
    val todayPkActivities = pk24hSnap?.let { buildPkActivityRowModelsFromSnapshot(it, nowEpochSec = nowEpochSec, zone = zone) }.orEmpty()
    val activeCarryoverSummary = pk24hSnap?.let { formatActiveCarryoverSummary(it, nowEpochSec = nowEpochSec) }
    coroutineContext.ensureActive()
    val dayProfile = runCatchingCancellable { loadDayTimelineSnapshot(context, viewModel, selectedDate, zone, light = true, preloadedPk = pk24hSnap) }.getOrNull()
    val wakeGroup = if (isToday && baseDay?.sleepSettled == false) {
        runCatchingCancellable {
            val epochs = CoreSleepProvenance.epochsForDay(dayKey)
            loadNightActions(selectedDate, zone, epochs?.takeIf { it.day == dayKey }?.nights?.map { it.startTs to it.endTs }, baseDay.wakeTarget)
                .firstOrNull { it.containsWakeCandidate }
        }.getOrNull()
    } else null
    val pendingSchedules = if (isToday) runCatchingCancellable { pkLoader.loadPendingTodaySchedules(selectedDate, zone) }.getOrDefault(emptyList()) else emptyList()
    coroutineContext.ensureActive()
    val stressMean = if (CoreReaderState.coreAvailable) {
        runCatchingCancellable { CoreStress.day(dayKey, personalBaseline = NoopPrefs.stressPersonalBaseline(context))?.result?.dayMean }.getOrNull()?.takeIf { it.isFinite() }
    } else null
    coroutineContext.ensureActive()
    val nutritionSummary = if (CoreReaderState.coreAvailable) runCatchingCancellable { extractNutritionDaySummary(CoreFood.day(dayKey), dayKey, zone) }.getOrNull() else null
    coroutineContext.ensureActive()
    val dayPkDoses = pk24hSnap?.todayDoses?.map { it.toPkDoseInput() }.orEmpty()
    val historyPkDoses = pk24hSnap?.doseInputsByCompoundId?.values?.flatten().orEmpty()
    val dayMealEpochsSec = pk24hSnap?.mealEpochsSec.orEmpty()
    val taggedLatencyNightsCount = runCatchingCancellable {
        TodayTimeStreamEngine.countTaggedSleepLatencyNights(BiohackStoreProvider.get(context).listTrials())
    }.getOrDefault(0)
    return TodaySecondaryLoadResult(
        hrPoints = hr, journalCount = journal.count { !isDailyNoteQuestion(it.question) },
        daytimeStressMean = stressMean, caffeineResidualMg = caffeineResidualMg,
        nutritionSummary = nutritionSummary, bedtimeEpochSec = pk24hSnap?.plannedBedtimeEpochSec,
        todayPkActivities = todayPkActivities, pendingSchedules = pendingSchedules,
        activeCarryoverSummary = activeCarryoverSummary, dayProfile = dayProfile, wakeGroup = wakeGroup,
        dayPkDoses = dayPkDoses, historyPkDoses = historyPkDoses,
        dayMealEpochsSec = dayMealEpochsSec, taggedLatencyNightsCount = taggedLatencyNightsCount,
    )
}

internal data class TodayQuietMeterDeltas(
    val sleepBaselineLabel: String?, val sleepDelta7d: String?, val strainBaselineLabel: String?, val strainDelta7d: String?,
)

internal fun isTodayNoStrapData(day: CoreRead.Day?, dayWorkoutsCount: Int = 0): Boolean =
    day == null || (
        day.charge == null &&
            day.rest == null &&
            day.sleepMinutes == null &&
            day.hrv == null &&
            day.restingHr == null &&
            ((day.effort ?: 0.0) <= 0.0 && dayWorkoutsCount == 0)
        )

internal fun formatTodayQuietMeterDeltas(
    day: CoreRead.Day?,
    baselines: Map<CoreRead.Metric, Double>,
    dayWorkoutsCount: Int = 0,
): TodayQuietMeterDeltas {
    val noStrapData = isTodayNoStrapData(day, dayWorkoutsCount)
    val effectiveEffort = if (noStrapData) null else day?.effort
    val restBase = baselines[CoreRead.Metric.Rest]?.takeIf { it.isFinite() }
    val effortBase = baselines[CoreRead.Metric.Effort]?.takeIf { it.isFinite() }
    val sleepDelta = GooseLogic.formatSignedDelta(day?.rest, restBase, 0, "%")?.let { "$it ${GooseBaselines.SEVEN_DAY_LABEL}" }
    val strainDelta = GooseLogic.formatSignedDelta(GooseLogic.effortToWhoopStrain(effectiveEffort), effortBase, 1, "")?.let { "$it ${GooseBaselines.SEVEN_DAY_LABEL}" }
    return TodayQuietMeterDeltas(restBase?.let { "7d ${GooseLogic.formatPercent(it)}" }, sleepDelta, effortBase?.let { "7d ${GooseLogic.formatStrain(it)}" }, strainDelta)
}

@Composable
internal fun rememberTodayZone(coreRevision: Long): ZoneId = remember(coreRevision) { ZoneId.systemDefault() }

@Composable
internal fun rememberTodaySnapshot(
    viewModel: AppViewModel, selectedDate: LocalDate, today: LocalDate, isToday: Boolean, zone: ZoneId,
    activeStrapId: String, isLandscape: Boolean, key: GooseScreenSnapshotCache.Key, expectedKey: DatasetKey,
): Pair<GooseTodaySnapshot?, Boolean> {
    val context = LocalContext.current
    val cache = viewModel.gooseSnapshots
    var refreshTick by remember { mutableIntStateOf(0) }
    var settledPollTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val initialHit = remember(cache, key) { cache.peek<TodayCachedState>(key) }
    val heldKey = remember(key) { key.copy(route = "today_held", isToday = false, coreRevision = 0, biohackGeneration = 0, foodRevision = 0, localEpoch = 0) }
    val heldSeed = remember(cache, selectedDate) { if (initialHit != null) null else cache.peek<TodayCachedState>(heldKey)?.value?.snapshot }
    var snapshot by remember(cache, selectedDate) { mutableStateOf(initialHit?.value?.snapshot ?: heldSeed) }
    var seededFromHeld by remember(cache, selectedDate) { mutableStateOf(heldSeed != null) }
    LaunchedEffect(snapshot) { snapshot?.let { cache.putToday(heldKey, it, null, null) } }
    var heroCommitToken by remember { mutableStateOf(initialHit?.takeIf { it.fresh }?.value?.heroCommitToken?.copy(refreshTick = 0)) }
    var lastSecondaryCommitToken by remember { mutableStateOf(initialHit?.takeIf { it.fresh }?.value?.lastSecondaryCommitToken?.copy(refreshTick = 0)) }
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
        val hero = withContext(todayIoDispatcher) { loadTodayHeroCore(context, viewModel, selectedDate, selectedDate.toString()) }
        if (!key.matchesCurrentToday(cache)) return@LaunchedEffect
        val nextCommitToken = TodayHeroCommitToken(expectedKey, refreshTick, hero.day?.sleepSettled, key)
        val secondaryComplete = lastSecondaryCommitToken == nextCommitToken
        snapshot = mergeTodayHeroSnapshot(snapshot, expectedKey, selectedDate, hero)
        heroCommitToken = nextCommitToken; seededFromHeld = false
        val cacheSnapshot = if (secondaryComplete) snapshot else mergeTodayHeroSnapshot(null, expectedKey, selectedDate, hero)
        cache.putToday(key, cacheSnapshot, nextCommitToken, nextCommitToken.takeIf { secondaryComplete })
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
        val secondary = withContext(todayIoDispatcher) {
            loadTodaySecondaryEnrichments(context, viewModel, selectedDate, selectedDate.toString(), activeStrapId, zone, baseDay, isToday, false)
        }
        if (!key.matchesCurrentToday(cache)) return@LaunchedEffect
        snapshot = mergeTodaySecondarySnapshot(snapshot, selectedDate, expectedKey, secondary)
        lastSecondaryCommitToken = committed
        if (key.canCacheBiohackLoad(startGeneration)) cache.putToday(key, snapshot, heroCommitToken, committed)
    }

    // Lifecycle-gated foreground TTL poll
    val unsettledToday = !isLandscape && isToday && matchedSnapshot?.day?.sleepSettled == false
    LaunchedEffect(lifecycleOwner, selectedDate, unsettledToday) {
        if (!unsettledToday) return@LaunchedEffect
        var firstStart = true
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!firstStart) settledPollTick++
            firstStart = false
            while (true) { delay(TODAY_UNSETTLED_POLL_INTERVAL_MS); settledPollTick++ }
        }
    }
    return snapshot to seededFromHeld
}
