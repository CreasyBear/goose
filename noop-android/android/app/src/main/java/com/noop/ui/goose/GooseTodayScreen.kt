package com.noop.ui.goose

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.BuildConfig
import com.noop.CrashCapture
import com.noop.analytics.ChargeProvenance
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.PkSnapshotLoader
import com.noop.ble.BackgroundHealth
import com.noop.concierge.ConciergeNavTarget
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreFood
import com.noop.core.CoreLiveEffort
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreStress
import com.noop.core.runCatchingCancellable
import com.noop.data.WorkoutRow
import com.noop.ui.AppViewModel
import com.noop.prefs.NoopPrefs
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.ui.STARTER_JOURNAL_QUESTIONS
import com.noop.prefs.UnitPrefs
import com.noop.ui.VitalDirection
import com.noop.ui.goose.twin.TodayHeroTwinHost
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.latestVitals
import com.noop.ui.logicalDayNow
import com.noop.ui.readMergedJournal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

private val todayMealTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
private val TODAY_BASELINE_METRICS: List<CoreRead.Metric> = listOf(
    CoreRead.Metric.Charge,
    CoreRead.Metric.Rest,
    CoreRead.Metric.Effort,
    CoreRead.Metric.Hrv,
    CoreRead.Metric.RestingHr,
    CoreRead.Metric.RespRate,
)
private const val TODAY_SECONDARY_REFRESH_COALESCE_MS: Long = 250L
internal const val TODAY_UNSETTLED_POLL_INTERVAL_MS: Long = CoreRead.TIME_SENSITIVE_DAY_TTL_MS + 1_000L

internal data class TodayHeroCommitToken(
    val datasetKey: DatasetKey,
    val refreshTick: Int,
    val sleepSettled: Boolean?,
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
    val datasetKey: DatasetKey,
    val date: LocalDate,
    val day: CoreRead.Day?,
    val baselines: Map<CoreRead.Metric, Double>,
    val hrPoints: List<CoreRead.HeartPoint>,
    val journalCount: Int,
    val provenance: GooseDayProvenance?,
    val chargeProvenance: ChargeProvenance?,
    val daytimeStressMean: Double? = null,
    val caffeineResidualMg: Double? = null,
    val nutritionSummary: NutritionDaySummary? = null,
    val mgBurnKcal: Double? = null,
    val todayPkActivities: List<GoosePkActivityRowModel> = emptyList(),
    val pendingSchedules: List<PkPendingScheduleItem> = emptyList(),
    val activeCarryoverSummary: String? = null,
)

internal data class TodayHeroLoadResult(
    val day: CoreRead.Day?,
    val baselines: Map<CoreRead.Metric, Double>,
    val provenance: GooseDayProvenance?,
    val chargeProvenance: ChargeProvenance?,
)

internal data class TodaySecondaryLoadResult(
    val liveEffort: Double? = null,
    val hrPoints: List<CoreRead.HeartPoint>? = null,
    val journalCount: Int = 0,
    val daytimeStressMean: Double? = null,
    val caffeineResidualMg: Double? = null,
    val nutritionSummary: NutritionDaySummary? = null,
    val mgBurnKcal: Double? = null,
    val todayPkActivities: List<GoosePkActivityRowModel> = emptyList(),
    val pendingSchedules: List<PkPendingScheduleItem> = emptyList(),
    val activeCarryoverSummary: String? = null,
)

internal fun isSameTodaySnapshotContext(
    snapshot: GooseTodaySnapshot,
    selectedDate: LocalDate,
    expectedKey: DatasetKey,
): Boolean = snapshot.date == selectedDate &&
    snapshot.datasetKey.sourceIdentity == expectedKey.sourceIdentity &&
    snapshot.datasetKey.metricKey == expectedKey.metricKey &&
    snapshot.datasetKey.windowKey == expectedKey.windowKey &&
    snapshot.datasetKey.zoneId == expectedKey.zoneId

/**
 * Gates Today rendering and portal actions on an exact date, strap source, and timezone match
 * (`P2 #8`), preventing stale Day A / Strap A / TZ A metrics from flashing under Day B's header
 * while IO is pending, while preserving same-day stale-while-revalidate across `coreRevision`
 * bumps so active sync/backfill never blanks Charge/Recovery back to `"Loading"`.
 */
internal fun resolveMatchedTodaySnapshot(
    snapshot: GooseTodaySnapshot?,
    selectedDate: LocalDate,
    expectedKey: DatasetKey,
): GooseTodaySnapshot? = snapshot?.takeIf {
    isSameTodaySnapshotContext(it, selectedDate, expectedKey)
}

internal fun mergeTodayHeroSnapshot(
    previous: GooseTodaySnapshot?,
    datasetKey: DatasetKey,
    date: LocalDate,
    hero: TodayHeroLoadResult,
    preserveLiveEffort: Boolean = false,
): GooseTodaySnapshot {
    val carry = previous?.takeIf { isSameTodaySnapshotContext(it, date, datasetKey) }
    val resolvedDay = if (
        preserveLiveEffort &&
        hero.day != null &&
        carry?.day != null &&
        carry.day.day == hero.day.day &&
        carry.day.effort != null &&
        (hero.day.effort == null || carry.day.effort > hero.day.effort)
    ) {
        hero.day.copy(effort = carry.day.effort)
    } else {
        hero.day
    }
    return GooseTodaySnapshot(
        datasetKey = datasetKey,
        date = date,
        day = resolvedDay,
        baselines = hero.baselines,
        hrPoints = carry?.hrPoints.orEmpty(),
        journalCount = carry?.journalCount ?: 0,
        provenance = hero.provenance,
        chargeProvenance = hero.chargeProvenance,
        daytimeStressMean = carry?.daytimeStressMean,
        caffeineResidualMg = carry?.caffeineResidualMg,
        nutritionSummary = carry?.nutritionSummary,
        mgBurnKcal = carry?.mgBurnKcal,
        todayPkActivities = carry?.todayPkActivities.orEmpty(),
        pendingSchedules = carry?.pendingSchedules.orEmpty(),
        activeCarryoverSummary = carry?.activeCarryoverSummary,
    )
}

internal fun mergeTodaySecondarySnapshot(
    current: GooseTodaySnapshot?,
    selectedDate: LocalDate,
    expectedKey: DatasetKey,
    secondary: TodaySecondaryLoadResult,
): GooseTodaySnapshot? {
    val base = current?.takeIf { isSameTodaySnapshotContext(it, selectedDate, expectedKey) } ?: return current
    val updatedDay = if (base.day != null && secondary.liveEffort != null) {
        base.day.copy(effort = secondary.liveEffort)
    } else {
        base.day
    }
    return base.copy(
        day = updatedDay,
        hrPoints = secondary.hrPoints ?: base.hrPoints,
        journalCount = secondary.journalCount,
        daytimeStressMean = secondary.daytimeStressMean,
        caffeineResidualMg = secondary.caffeineResidualMg,
        nutritionSummary = secondary.nutritionSummary,
        mgBurnKcal = secondary.mgBurnKcal,
        todayPkActivities = secondary.todayPkActivities,
        pendingSchedules = secondary.pendingSchedules,
        activeCarryoverSummary = secondary.activeCarryoverSummary,
    )
}

internal fun resolveTodayHeroRecoveryState(
    matchedSnapshot: GooseTodaySnapshot?,
): RecoveryUiState = RecoveryStateReducer.reduce(
    loading = matchedSnapshot == null,
    day = matchedSnapshot?.day,
    provenance = matchedSnapshot?.chargeProvenance,
)

private suspend fun loadTodayHeroCore(
    context: Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    dayKey: String,
): TodayHeroLoadResult {
    CoreRead.open(context)
    coroutineContext.ensureActive()
    val from = selectedDate.minusDays(7).toString()
    val to = selectedDate.minusDays(1).toString()
    val day = runCatchingCancellable { CoreRead.day(dayKey) }.getOrNull()
    coroutineContext.ensureActive()
    val chargeProvenance = runCatchingCancellable {
        GooseChargeProvenanceText.forHeadline(CoreChargeProvenance.forDay(dayKey), day)
    }.getOrNull()
    val baselines = TODAY_BASELINE_METRICS.mapNotNull { m ->
        coroutineContext.ensureActive()
        runCatchingCancellable { CoreRead.series(m, from, to) }
            .getOrNull()
            ?.map { it.value }
            ?.takeIf { it.isNotEmpty() }
            ?.let { m to it.average() }
    }.toMap()
    coroutineContext.ensureActive()
    val provenance = runCatchingCancellable {
        viewModel.resolveDayProvenance(dayKey, day?.heroSource.orEmpty())
    }.getOrNull()
    return TodayHeroLoadResult(
        day = day,
        baselines = baselines,
        provenance = provenance,
        chargeProvenance = chargeProvenance,
    )
}

private suspend fun loadTodaySecondaryEnrichments(
    context: Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    dayKey: String,
    activeStrapId: String,
    zone: ZoneId,
    baseDay: CoreRead.Day?,
    isToday: Boolean,
    includeHeartRateTrace: Boolean,
): TodaySecondaryLoadResult {
    val (startSec, endSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    coroutineContext.ensureActive()
    val liveEffort = if (baseDay != null && isToday) {
        runCatchingCancellable {
            CoreLiveEffort.today(context, baseDay.restingHr, baseDay.effort)
        }.getOrNull()
    } else null
    coroutineContext.ensureActive()
    val hr = if (includeHeartRateTrace) {
        runCatchingCancellable { CoreRead.heartRate(startSec, endSec) }.getOrNull()
    } else null
    coroutineContext.ensureActive()
    val journal = runCatchingCancellable {
        readMergedJournal(viewModel.repo, activeStrapId, dayKey, dayKey)
    }.getOrDefault(emptyList())
    coroutineContext.ensureActive()
    val pkLoader = PkSnapshotLoader.create(context)
    val pk24hSnap = runCatchingCancellable {
        val store = BiohackStoreProvider.get(context)
        if (BuildConfig.ENABLE_DEMO) {
            BiohackStoreProvider.seedSyntheticDemoIfEmpty(store, selectedDate)
        }
        pkLoader.load24hSnapshot(selectedDate, zone)
    }.getOrNull()
    coroutineContext.ensureActive()
    val nowEpochSec = Instant.now().epochSecond
    val caffeineResidualMg = pk24hSnap?.caffeineBedtime?.base?.residualMgAtBedtime
    val todayPkActivities = pk24hSnap?.let { snap ->
        buildPkActivityRowModelsFromSnapshot(snap, nowEpochSec = nowEpochSec, zone = zone)
    }.orEmpty()
    val activeCarryoverSummary = pk24hSnap?.let { snap ->
        formatActiveCarryoverSummary(snap, nowEpochSec = nowEpochSec)
    }
    val pendingSchedules = if (isToday) {
        runCatchingCancellable {
            pkLoader.loadPendingTodaySchedules(selectedDate, zone)
        }.getOrDefault(emptyList())
    } else emptyList()
    coroutineContext.ensureActive()
    val stressMean = if (CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            CoreStress.day(dayKey, personalBaseline = NoopPrefs.stressPersonalBaseline(context))?.result?.dayMean
        }.getOrNull()?.takeIf { it.isFinite() }
    } else null
    coroutineContext.ensureActive()
    val nutritionSummary = if (CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            extractNutritionDaySummary(CoreFood.day(dayKey), dayKey, zone)
        }.getOrNull()
    } else null
    coroutineContext.ensureActive()
    val mgBurnKcal = if (CoreReaderState.coreAvailable && isToday) {
        runCatchingCancellable {
            CoreEnergyDetail.today(context, dismissedTrainingWorkouts(context))?.total
        }.getOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    } else null
    return TodaySecondaryLoadResult(
        liveEffort = liveEffort,
        hrPoints = hr,
        journalCount = journal.count { !isDailyNoteQuestion(it.question) },
        daytimeStressMean = stressMean,
        caffeineResidualMg = caffeineResidualMg,
        nutritionSummary = nutritionSummary,
        mgBurnKcal = mgBurnKcal,
        todayPkActivities = todayPkActivities,
        pendingSchedules = pendingSchedules,
        activeCarryoverSummary = activeCarryoverSummary,
    )
}

internal data class TodayQuietMeterDeltas(
    val sleepBaselineLabel: String?,
    val sleepDelta7d: String?,
    val strainBaselineLabel: String?,
    val strainDelta7d: String?,
)

internal fun formatTodayQuietMeterDeltas(
    day: CoreRead.Day?,
    baselines: Map<CoreRead.Metric, Double>,
): TodayQuietMeterDeltas {
    val restBase = baselines[CoreRead.Metric.Rest]?.takeIf { it.isFinite() }
    val effortBase = baselines[CoreRead.Metric.Effort]?.takeIf { it.isFinite() }
    val sleepDelta = GooseLogic.formatSignedDelta(day?.rest, restBase, 0, "%")
        ?.let { "$it vs 7d" }
    val strainDelta = GooseLogic.formatSignedDelta(
        GooseLogic.effortToWhoopStrain(day?.effort),
        GooseLogic.effortToWhoopStrain(effortBase),
        1,
        "",
    )?.let { "$it vs 7d" }
    return TodayQuietMeterDeltas(
        sleepBaselineLabel = restBase?.let { "7D ${GooseLogic.formatPercent(it)}" },
        sleepDelta7d = sleepDelta,
        strainBaselineLabel = effortBase?.let { "7D ${GooseLogic.formatStrainFromEffort(it)}" },
        strainDelta7d = strainDelta,
    )
}

/**
 * Goose Today screen — Layer C (Editorial Dawn) shell with embedded Layer A (Obsidian Athletic)
 * summary, 24-hour contextual rhythm slot, unified behavioral banner matrix, zero-flicker date
 * stepping, and consistent 1-tap drill-down into Layer B (Braun / Leica Telemetry Grid).
 */
@Composable
fun GooseTodayScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    listState: LazyListState = rememberLazyListState(),
    onOpenSleep: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenStrain: () -> Unit,
    onOpenTimeline: () -> Unit,
    onOpenTelemetryGrid: () -> Unit,
    onOpenJournal: () -> Unit,
    onOpenHealthMonitor: () -> Unit,
    onOpenLiveWorkout: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit = {},
    onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit = {},
    onOpenStrapHub: () -> Unit,
    onOpenLocalBackup: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit = { _, _ -> },
    onOpenStress: () -> Unit = {},
    onOpenFoodEnergy: () -> Unit = {},
    onOpenCoach: () -> Unit = {},
    onOpenConciergeNav: (ConciergeNavTarget) -> Unit = {},
    onOpenFoodCapture: (FoodCaptureSubView) -> Unit = {},
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var safeModeActive by remember { mutableStateOf(CrashCapture.isSafeMode(context)) }
    var crashLogDialogText by remember { mutableStateOf<String?>(null) }
    val conciergeComposerEnabled by remember(context) {
        NoopPrefs.conciergeComposerEnabledFlow(context)
    }.collectAsStateWithLifecycle(initialValue = false)
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val spo2CandidateByDay by viewModel.spo2CandidateByDay.collectAsStateWithLifecycle()
    val hrvOverCountByDay by viewModel.hrvOverCountByDay.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val activeStrapId by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()

    var refreshTick by remember { mutableIntStateOf(0) }
    var settledPollTick by remember { mutableIntStateOf(0) }
    var dismissedScheduleSlots by remember(selectedDate) { mutableStateOf<Set<String>>(emptySet()) }
    var symbioteCoachOpen by remember { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    val zone = remember(coreRevision) { ZoneId.systemDefault() }
    val today = logicalDayNow()
    val isToday = selectedDate == today
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val cache = viewModel.gooseSnapshots
    val key = rememberTodaySnapshotKey(viewModel, selectedDate, today, zone, activeStrapId)
    val expectedKey = remember(selectedDate, zone.id, key.coreRevision, activeStrapId) {
        DatasetKey(activeStrapId.ifBlank { "core" }, "today", selectedDate.toString(), zone.id, key.coreRevision)
    }
    val initialHit = remember(cache, key.readerScope) { cache.peek<TodayCachedState>(key) }
    var snapshot by remember(cache, key.readerScope) { mutableStateOf(initialHit?.value?.snapshot) }
    var heroCommitToken by remember {
        mutableStateOf(initialHit?.takeIf { it.fresh }?.value?.heroCommitToken?.copy(refreshTick = 0))
    }
    var lastSecondaryCommitToken by remember {
        mutableStateOf(initialHit?.takeIf { it.fresh }?.value?.lastSecondaryCommitToken?.copy(refreshTick = 0))
    }
    var lastSeenKey by remember { mutableStateOf(key) }
    LaunchedEffect(key) {
        if (key != lastSeenKey) {
            lastSeenKey = key
            refreshTick++
        }
    }
    val matchedSnapshot = resolveMatchedTodaySnapshot(snapshot, selectedDate, expectedKey)
    val snapshotReady = matchedSnapshot != null
    val isLoadingNewDate = snapshot != null && !snapshotReady

    // Stage 1 (fast critical path): load core day, Charge/Recovery provenance, and 7d baselines
    // matching GooseRecoveryDetailScreen so heavy @MainActor stress/energy reads never block or
    // starve the Today hero dial. `settledPollTick` triggers Stage 1 only.
    LaunchedEffect(refreshTick, settledPollTick, isLandscape) {
        if (isLandscape) return@LaunchedEffect
        if (settledPollTick == 0) {
            cache.peek<TodayCachedState>(key)?.takeIf { it.fresh }?.value?.let { cached ->
                snapshot = cached.snapshot
                heroCommitToken = cached.heroCommitToken?.copy(refreshTick = refreshTick)
                if (cached.secondaryComplete) {
                    lastSecondaryCommitToken = cached.lastSecondaryCommitToken?.copy(refreshTick = refreshTick)
                }
                return@LaunchedEffect
            }
        }
        val hero = withContext(Dispatchers.IO) {
            loadTodayHeroCore(
                context = context,
                viewModel = viewModel,
                selectedDate = selectedDate,
                dayKey = selectedDate.toString(),
            )
        }
        val nextCommitToken = TodayHeroCommitToken(
            datasetKey = expectedKey,
            refreshTick = refreshTick,
            sleepSettled = hero.day?.sleepSettled,
        )
        val secondaryComplete = lastSecondaryCommitToken == nextCommitToken
        snapshot = mergeTodayHeroSnapshot(
            previous = snapshot,
            datasetKey = expectedKey,
            date = selectedDate,
            hero = hero,
            preserveLiveEffort = secondaryComplete,
        )
        heroCommitToken = nextCommitToken
        // Only the mounted screen carries prior enrichments while Stage 2 reloads.
        val cacheSnapshot = if (secondaryComplete) snapshot else mergeTodayHeroSnapshot(null, expectedKey, selectedDate, hero)
        cache.putToday(key, cacheSnapshot, nextCommitToken, nextCommitToken.takeIf { secondaryComplete })
    }

    // Stage 2 (decoupled secondary enrichments): live effort, journal, caffeine PK, daytime
    // stress, food summary, and energy burn. Strictly ordered after Stage 1 commits
    // `(expectedKey, refreshTick)` and isolated from `settledPollTick` so 60s settledness
    // polling never re-runs heavy @MainActor scans unless `sleepSettled` actually transitions.
    // Landscape tilt routes directly to `GooseDayTimelineScreen`, which loads its own HR trace.
    LaunchedEffect(refreshTick, isLandscape, heroCommitToken) {
        if (isLandscape) return@LaunchedEffect
        if (cache.peek<TodayCachedState>(key)?.let { it.fresh && it.value.secondaryComplete } == true) {
            return@LaunchedEffect
        }
        val committed = heroCommitToken
        if (!shouldRunTodaySecondaryStage(
                committed = committed,
                expectedKey = expectedKey,
                expectedRefreshTick = refreshTick,
                lastSecondaryRun = lastSecondaryCommitToken,
                needsLandscapeHr = false,
                isLandscape = isLandscape,
            )
        ) {
            return@LaunchedEffect
        }
        val alreadyHydratedForContext = lastSecondaryCommitToken?.datasetKey?.let { prev ->
            prev.sourceIdentity == expectedKey.sourceIdentity &&
                prev.metricKey == expectedKey.metricKey &&
                prev.windowKey == expectedKey.windowKey &&
                prev.zoneId == expectedKey.zoneId
        } == true
        if (alreadyHydratedForContext) {
            delay(TODAY_SECONDARY_REFRESH_COALESCE_MS)
        }
        val baseDay = snapshot?.takeIf { isSameTodaySnapshotContext(it, selectedDate, expectedKey) }?.day
        val startGeneration = BiohackMutationSignal.generation.value
        val secondary = withContext(Dispatchers.IO) {
            loadTodaySecondaryEnrichments(
                context = context,
                viewModel = viewModel,
                selectedDate = selectedDate,
                dayKey = selectedDate.toString(),
                activeStrapId = activeStrapId,
                zone = zone,
                baseDay = baseDay,
                isToday = isToday,
                includeHeartRateTrace = false,
            )
        }
        snapshot = mergeTodaySecondarySnapshot(
            current = snapshot,
            selectedDate = selectedDate,
            expectedKey = expectedKey,
            secondary = secondary,
        )
        lastSecondaryCommitToken = committed
        if (key.canCacheBiohackLoad(startGeneration)) {
            cache.putToday(key, snapshot, heroCommitToken, committed)
        }
    }

    // Lifecycle-gated foreground TTL poll while overnight sleep is still settling: pauses
    // immediately in ON_STOP (zero background battery burn), ticks Stage 1 only via
    // `settledPollTick`, and adds +1s margin past CoreReadCache's 60s expiry.
    val unsettledToday = !isLandscape && isToday && matchedSnapshot?.day?.sleepSettled == false
    LaunchedEffect(lifecycleOwner, selectedDate, unsettledToday) {
        if (!unsettledToday) return@LaunchedEffect
        var firstStart = true
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!firstStart) {
                settledPollTick++
            }
            firstStart = false
            while (true) {
                delay(TODAY_UNSETTLED_POLL_INTERVAL_MS)
                settledPollTick++
            }
        }
    }

    if (crashLogDialogText != null || symbioteCoachOpen) {
        RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    }
    if (LocalGooseLandscapeFullScreenActive.current) {
        return
    }

    val vitalsCounts = rememberTodayVitalsCounts(
        context = context,
        viewModel = viewModel,
        days = days,
        selectedDate = selectedDate,
        spo2CandidateByDay = spo2CandidateByDay,
        hrvOverCountByDay = hrvOverCountByDay,
    )

    val dayWorkouts = remember(workouts, selectedDate, zone) {
        workouts.filter {
            Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate() == selectedDate
        }.sortedByDescending { it.startTs }
    }

    // Gate both data-dependent rendering and interactive callbacks on the date & DatasetKey-matched
    // snapshot (`F12`, `P2 #8`) so Day A's metrics never flash under Day B's header while IO loads.
    fun gated(action: () -> Unit): () -> Unit = {
        if (snapshotReady) action()
    }
    val spineAlphaState = animateFloatAsState(
        targetValue = if (isLoadingNewDate) 0.78f else 1f,
        animationSpec = tween(140, easing = FastOutSlowInEasing),
        label = "today_date_alpha",
    )

    val day = matchedSnapshot?.day
    val baselines = matchedSnapshot?.baselines.orEmpty()
    val recoveryAccent = GooseColors.forRecovery(day?.charge)

    // 24-Hour User Rhythm contextual prompt (shown only on Today; hidden on historical days or when in optimal band)
    val currentHour = remember(selectedDate, coreRevision) { LocalTime.now().hour }
    val rhythmPrompt = remember(
        currentHour,
        isToday,
        matchedSnapshot,
        day,
    ) {
        if (matchedSnapshot == null) {
            null
        } else {
            GooseDailyRhythm.resolve(
                hourOfDay = currentHour,
                day = day,
                journalCount = matchedSnapshot.journalCount,
                isToday = isToday,
            )
        }
    }

    val targetBand = remember(day?.charge) { GooseLogic.strainTargetBand(day?.charge) }
    val meterDeltas = remember(day, baselines) { formatTodayQuietMeterDeltas(day, baselines) }
    val autonomicColumns = remember(day, baselines, snapshotReady, onOpenMetric) {
        listOf(
            AutonomicColumn(
                label = "HRV",
                value = GooseLogic.formatHrvMs(day?.hrv),
                delta = GooseLogic.formatSignedDelta(day?.hrv, baselines[CoreRead.Metric.Hrv], 0, "ms")
                    ?.let { "$it vs 7d" },
                onClick = { if (snapshotReady) onOpenMetric(GooseMetricKey.Hrv, GooseChartRange.D30) },
            ),
            AutonomicColumn(
                label = "RHR",
                value = GooseLogic.formatBpm(day?.restingHr),
                delta = GooseLogic.formatSignedDelta(
                    day?.restingHr?.toDouble(),
                    baselines[CoreRead.Metric.RestingHr],
                    0,
                    "bpm",
                )?.let { "$it vs 7d" },
                onClick = { if (snapshotReady) onOpenMetric(GooseMetricKey.RestingHr, GooseChartRange.D30) },
            ),
            AutonomicColumn(
                label = "Resp",
                value = GooseLogic.formatRespRate(day?.respRate),
                delta = GooseLogic.formatSignedDelta(day?.respRate, baselines[CoreRead.Metric.RespRate], 1, "rpm")
                    ?.let { "$it vs 7d" },
                onClick = { if (snapshotReady) onOpenMetric(GooseMetricKey.RespRate, GooseChartRange.D30) },
            ),
        )
    }
    val foodEnergyLine = remember(matchedSnapshot, selectedDate, zone, isToday, currentHour) {
        val latestMealSec = matchedSnapshot?.nutritionSummary?.latestMealEpochSec
        val plannedBedSec = selectedDate.atTime(23, 0).atZone(zone).toEpochSecond()
        val latestMealLabel = latestMealSec?.let {
            Instant.ofEpochSecond(it).atZone(zone).format(todayMealTimeFmt)
        }
        val hoursPreBed = latestMealSec?.let {
            ((plannedBedSec - it).toDouble() / 3600.0).takeIf { h -> h.isFinite() && h >= 0.0 }
        }
        GooseFoodEnergyModels.formatFoodEnergySummaryLine(
            summary = matchedSnapshot?.nutritionSummary,
            targetKcal = null,
            mgBurnKcal = matchedSnapshot?.mgBurnKcal,
            latestMealTimeLabel = latestMealLabel,
            hoursPreBed = hoursPreBed,
            isEvening = isToday && currentHour >= 19,
        )
    }
    val daySectionTitle = remember(selectedDate, today) {
        GooseLogic.formatDaySectionTitle(selectedDate, today)
    }
    val stressValText = remember(matchedSnapshot?.daytimeStressMean) {
        matchedSnapshot?.daytimeStressMean?.let {
            String.format(Locale.US, "%.1f / 3.0", it)
        } ?: "—"
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(GooseColors.Canvas),
    ) {
        // Layer C subtle recovery-tinted atmospheric wash flowing behind hero
        GooseAtmosphericWash(
            accent = recoveryAccent,
            height = 320.dp,
            intensity = 0.14f,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = 8.dp, start = 20.dp, end = 20.dp, bottom = 112.dp),
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = spineAlphaState.value },
        ) {
            item(key = "active_capture", contentType = "capture_banner") {
                GooseActiveCaptureBanner(viewModel.ble)
            }

            item(key = "behavioral_banner", contentType = "status_strip") {
                TodayBehavioralBannerItem(
                    viewModel = viewModel,
                    daysCount = days.size,
                    coreRevision = coreRevision,
                    safeModeActive = safeModeActive,
                    onExitSafeMode = { safeModeActive = false },
                    onViewCrashLog = {
                        scope.launch {
                            crashLogDialogText = withContext(Dispatchers.IO) {
                                CrashCapture.lastCrash(context) ?: "No crash trace recorded."
                            }
                        }
                    },
                    onOpenLocalBackup = onOpenLocalBackup,
                    onOpenSettings = onOpenSettings,
                    onOpenStrapHub = onOpenStrapHub,
                )
            }

            item(key = "active_workout", contentType = "live_slab") {
                TodayActiveWorkoutItem(
                    viewModel = viewModel,
                    onOpenLiveWorkout = onOpenLiveWorkout,
                )
            }

            item(key = "hero_dial", contentType = "hero") {
                TodayHeroSection(
                    viewModel = viewModel,
                    listState = listState,
                    selectedDate = selectedDate,
                    matchedSnapshot = matchedSnapshot,
                    day = day,
                    dayWorkouts = dayWorkouts,
                    isToday = isToday,
                    symbioteCoachOpen = symbioteCoachOpen,
                    hcSpo2ByDay = vitalsCounts.hcSpo2ByDay,
                    onToggleSymbioteCoach = { symbioteCoachOpen = !symbioteCoachOpen },
                    onCloseSymbioteCoach = { symbioteCoachOpen = false },
                    onOpenRecovery = gated(onOpenRecovery),
                    onOpenCoach = onOpenCoach,
                )
            }

            item(key = "meters_slab", contentType = "slab") {
                TodayMetersSlabSection(
                    matchedSnapshot = matchedSnapshot,
                    day = day,
                    targetBand = targetBand,
                    meterDeltas = meterDeltas,
                    onOpenSleep = gated(onOpenSleep),
                    onOpenStrain = gated(onOpenStrain),
                )
            }

            item(key = "autonomic_strip", contentType = "autonomic_strip") {
                GooseAutonomicStrip(columns = autonomicColumns)
            }

            if (rhythmPrompt != null) {
                item(key = "rhythm", contentType = "status_strip") {
                    val rhythmActionClick: (() -> Unit)? = when (rhythmPrompt.action) {
                        GooseRhythmAction.OpenJournal -> gated(onOpenJournal)
                        GooseRhythmAction.LogActivity -> onStartActivity
                        GooseRhythmAction.OpenSleep -> gated(onOpenSleep)
                        null -> null
                    }
                    Column {
                        GooseStatusStrip(
                            title = rhythmPrompt.title,
                            detail = rhythmPrompt.detail,
                            dotColor = GooseColors.Muted,
                            actionLabel = rhythmPrompt.actionLabel,
                            onAction = rhythmActionClick,
                        )
                        GooseHairlineDivider()
                    }
                }
            }

            if (!symbioteCoachOpen) {
                item(key = "coach_strip", contentType = "coach_strip") {
                    GooseTodayCoachStrip(onOpenCoach = onOpenCoach)
                }
            }

            if (conciergeComposerEnabled) {
                item(key = "concierge", contentType = "composer") {
                    Column {
                        Spacer(Modifier.height(14.dp))
                        GooseConciergeComposerSection(
                            selectedDate = selectedDate,
                            todaySnapshot = matchedSnapshot,
                            repo = viewModel.repo,
                            onNavigate = onOpenConciergeNav,
                            onOpenFoodCapture = onOpenFoodCapture,
                            onDataMutated = { cache.noteLocalMutation() },
                        )
                    }
                }
            }

            item(key = "day_header", contentType = "section_header") {
                Column {
                    Spacer(Modifier.height(18.dp))
                    GooseSectionHeader(
                        title = daySectionTitle,
                        trailing = "+ Activity",
                        onTrailingClick = if (isToday) onStartActivity else onAddPastActivity,
                    )
                    Spacer(Modifier.height(4.dp))
                    if (isToday) GooseActivityConfirmation(viewModel, selectedDate, "today")
                }
            }

            renderTodayDayActivities(
                isToday = isToday,
                dayWorkouts = dayWorkouts,
                todayPkActivities = matchedSnapshot?.todayPkActivities.orEmpty(),
                pendingSchedules = matchedSnapshot?.pendingSchedules.orEmpty()
                    .filter { it.slotKey !in dismissedScheduleSlots },
                activeCarryoverSummary = matchedSnapshot?.activeCarryoverSummary,
                onStartActivity = onStartActivity,
                onAddPastActivity = onAddPastActivity,
                onOpenWorkout = onOpenWorkout,
                onOpenBodyLoadPk = gated(onOpenBodyLoadPk),
                onConfirmScheduleItem = { item ->
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            try {
                                BiohackStoreProvider.get(context).confirmScheduledDose(
                                    scheduleId = item.scheduleId,
                                    slotKey = item.slotKey,
                                    doseEvent = item.toConfirmDoseEvent(Instant.now().epochSecond),
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                Unit
                            }
                        }
                    }
                },
                onConfirmScheduleStack = { items ->
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            try {
                                val nowSec = Instant.now().epochSecond
                                BiohackStoreProvider.get(context).confirmScheduledStack(
                                    items.map { it.toConfirmation(nowSec) },
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                Unit
                            }
                        }
                    }
                },
                onDismissScheduleItem = { item ->
                    dismissedScheduleSlots = dismissedScheduleSlots + item.slotKey
                },
            )

            item(key = "row_journal", contentType = "hairline_row") {
                val totalCatalog = STARTER_JOURNAL_QUESTIONS.size
                val logged = matchedSnapshot?.journalCount ?: 0
                Column {
                    GooseHairlineRow(
                        icon = Icons.Rounded.EditNote,
                        iconTint = GooseColors.Muted,
                        title = "Daily Journal",
                        subtitle = if (matchedSnapshot != null && logged > 0) "$logged of $totalCatalog logged" else "Behavior check-in",
                        trailingText = if (matchedSnapshot == null) "—" else if (logged > 0) "$logged/$totalCatalog" else "Log",
                        trailingColor = if (matchedSnapshot == null || logged > 0) GooseColors.Muted else GooseColors.Bone,
                        onClick = gated(onOpenJournal),
                    )
                    GooseHairlineDivider()
                }
            }

            item(key = "row_food", contentType = "hairline_row") {
                Column {
                    GooseHairlineRow(
                        icon = Icons.Rounded.Restaurant,
                        iconTint = GooseTheme.tokens.contentSecondary,
                        title = "Food & Energy",
                        subtitle = foodEnergyLine.subtitle,
                        trailingText = if (matchedSnapshot == null) "—" else foodEnergyLine.trailing,
                        trailingColor = if (matchedSnapshot != null && foodEnergyLine.emphasizeTrailing) {
                            GooseTheme.tokens.contentPrimary
                        } else {
                            GooseTheme.tokens.contentSecondary
                        },
                        onClick = gated(onOpenFoodEnergy),
                    )
                    GooseHairlineDivider()
                }
            }

            item(key = "row_health", contentType = "hairline_row") {
                val outCount = vitalsCounts.outOfRangeCount
                val scoredEmpty = vitalsCounts.scoredCount == 0
                val healthColor = if (outCount > 0) GooseColors.Warning else GooseColors.Muted
                Column {
                    GooseHairlineRow(
                        icon = Icons.Rounded.MonitorHeart,
                        iconTint = GooseColors.Muted,
                        title = "Health Monitor",
                        subtitle = when {
                            scoredEmpty -> "Calibrating overnight baselines"
                            outCount == 0 -> "All ${vitalsCounts.inRangeCount} vitals within personal range"
                            outCount == 1 -> "1 vital outside personal range"
                            else -> "$outCount vitals outside personal range"
                        },
                        trailingText = if (scoredEmpty) null else if (outCount == 0) "OK" else "$outCount!",
                        trailingColor = healthColor,
                        onClick = gated(onOpenHealthMonitor),
                    )
                    GooseHairlineDivider()
                }
            }

            item(key = "row_stress", contentType = "hairline_row") {
                Column {
                    GooseHairlineRow(
                        icon = Icons.Rounded.GraphicEq,
                        iconTint = GooseTheme.tokens.contentSecondary,
                        title = "Daytime Stress",
                        subtitle = "Waking autonomic load",
                        trailingText = stressValText,
                        trailingColor = GooseTheme.tokens.contentSecondary,
                        onClick = gated(onOpenStress),
                    )
                    GooseHairlineDivider()
                }
            }

            item(key = "row_grid", contentType = "hairline_row") {
                Column {
                    GooseHairlineRow(
                        icon = Icons.Rounded.GridView,
                        iconTint = GooseColors.Muted,
                        title = "Telemetry Grid",
                        subtitle = "24h cardiac trace",
                        onClick = gated(onOpenTelemetryGrid),
                    )
                    GooseHairlineDivider()
                }
            }

            item(key = "provenance", contentType = "provenance") {
                Column {
                    Spacer(Modifier.height(14.dp))
                    GooseProvenanceCaption(
                        provenance = matchedSnapshot?.provenance,
                        onClick = gated(onOpenTimeline),
                    )
                }
            }

            item(key = "nav_spacer", contentType = "spacer") {
                Spacer(Modifier.navigationBarsPadding())
            }
        }
    }

    crashLogDialogText?.let { rawCrash ->
        GooseCrashLogDialog(
            rawCrashText = rawCrash,
            onDismiss = { crashLogDialogText = null },
        )
    }
}

internal data class TodayPkSummaryRowModel(
    val title: String,
    val subtitle: String,
    val trailingText: String?,
)

internal fun buildTodayPkSummaryRow(
    todayPkActivities: List<GoosePkActivityRowModel>,
    activeCarryoverSummary: String?,
): TodayPkSummaryRowModel? {
    val carryover = activeCarryoverSummary?.trim()?.takeIf { it.isNotEmpty() }
    if (todayPkActivities.isEmpty() && carryover == null) return null
    val subtitle = when {
        todayPkActivities.isNotEmpty() && carryover != null ->
            "${todayPkActivities.size} logged · $carryover"
        todayPkActivities.isNotEmpty() -> {
            val names = todayPkActivities.map { it.title }.distinct().take(2).joinToString(", ")
            "${todayPkActivities.size} logged · $names"
        }
        else -> "Active carryover · $carryover"
    }
    val trailing = if (todayPkActivities.isNotEmpty()) "${todayPkActivities.size}" else "24H LOAD"
    return TodayPkSummaryRowModel(
        title = "Body Load",
        subtitle = subtitle,
        trailingText = trailing,
    )
}

private fun LazyListScope.renderTodayDayActivities(
    isToday: Boolean,
    dayWorkouts: List<WorkoutRow>,
    todayPkActivities: List<GoosePkActivityRowModel>,
    pendingSchedules: List<PkPendingScheduleItem>,
    activeCarryoverSummary: String?,
    onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit,
    onOpenBodyLoadPk: () -> Unit,
    onConfirmScheduleItem: (PkPendingScheduleItem) -> Unit,
    onConfirmScheduleStack: (List<PkPendingScheduleItem>) -> Unit,
    onDismissScheduleItem: (PkPendingScheduleItem) -> Unit,
) {
    if (isToday && pendingSchedules.isNotEmpty()) {
        item(key = "pk_pending_schedules", contentType = "pk_pending") {
            Column {
                PkPendingScheduleStrip(
                    pendingItems = pendingSchedules,
                    onConfirmItem = onConfirmScheduleItem,
                    onConfirmAll = onConfirmScheduleStack,
                    onDismissItem = onDismissScheduleItem,
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    val pkSummary = buildTodayPkSummaryRow(todayPkActivities, activeCarryoverSummary)
    if (dayWorkouts.isEmpty() && pkSummary == null) {
        item(key = "empty_workouts", contentType = "empty_state") {
            Column {
                GooseEmptyState(
                    title = "No activities logged",
                    reason = null,
                    actionLabel = if (isToday) "START" else "Log",
                    onAction = if (isToday) onStartActivity else onAddPastActivity,
                )
                GooseHairlineDivider()
            }
        }
    } else {
        itemsIndexed(
            items = dayWorkouts,
            key = { idx, w -> "workout_${w.deviceId}_${w.source}_${w.sport}_${w.startTs}_${w.endTs}_$idx" },
            contentType = { _, _ -> "activity_row" },
        ) { _, w ->
            Column {
                GooseActivityRow(workout = w, onClick = { onOpenWorkout(w) })
                GooseHairlineDivider()
            }
        }
        if (pkSummary != null) {
            item(key = "pk_body_load_summary", contentType = "hairline_row") {
                Column {
                    GooseHairlineRow(
                        leadingDotColor = GooseTheme.tokens.signalLabActive,
                        title = pkSummary.title,
                        subtitle = pkSummary.subtitle,
                        trailingText = pkSummary.trailingText,
                        trailingColor = GooseTheme.tokens.contentSecondary,
                        onClick = onOpenBodyLoadPk,
                    )
                    GooseHairlineDivider()
                }
            }
        }
    }
}

/**
 * Isolated leaf composable collecting strap chrome & operational truth so backfill ticks and
 * BLE status updates never recompose the Today hero, meters, or row list.
 */
@Composable
private fun TodayBehavioralBannerItem(
    viewModel: AppViewModel,
    daysCount: Int,
    coreRevision: Long,
    safeModeActive: Boolean,
    onExitSafeMode: () -> Unit,
    onViewCrashLog: () -> Unit,
    onOpenLocalBackup: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenStrapHub: () -> Unit,
) {
    val context = LocalContext.current
    val strapChrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val truth by viewModel.strapOperationalTruth.collectAsStateWithLifecycle()
    val bluetoothOff = remember(strapChrome.connected, strapChrome.scanning, strapChrome.statusNote) {
        val adapter = runCatching {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        }.getOrNull()
        adapter != null && !adapter.isEnabled
    }
    val hasPairedStrap = remember(strapChrome.connected, strapChrome.advertisingName, coreRevision) {
        strapChrome.connected || !strapChrome.advertisingName.isNullOrBlank() || NoopPrefs.lastDevice(context) != null
    }
    val batteryRestricted = remember(coreRevision) {
        !runCatching { BackgroundHealth.isBatteryExempt(context) }.getOrDefault(true)
    }
    val behavioralBanner = remember(
        safeModeActive,
        daysCount,
        hasPairedStrap,
        bluetoothOff,
        strapChrome.syncAtForStatus,
        batteryRestricted,
    ) {
        GooseBehavioralBannerResolver.resolve(
            GooseBannerInputs(
                safeModeActive = safeModeActive,
                storedDayCount = daysCount,
                hasPairedStrap = hasPairedStrap,
                isDemo = BuildConfig.ENABLE_DEMO,
                bluetoothOff = bluetoothOff,
                lastSyncSec = strapChrome.syncAtForStatus,
                nowSec = System.currentTimeMillis() / 1000L,
                batteryRestricted = batteryRestricted,
            ),
        )
    }

    if (hasPairedStrap && !BuildConfig.ENABLE_DEMO && truth.action != null &&
        behavioralBanner != GooseBehavioralBanner.SafeModeActive && behavioralBanner != GooseBehavioralBanner.DayZeroEmpty
    ) {
        Column {
            GooseStatusStrip(
                title = truth.badge,
                detail = truth.reason,
                dotColor = GooseTheme.tokens.signalWarning,
                actionLabel = truth.action?.label.orEmpty(),
                onAction = { truth.action?.let(viewModel::performOperationalAction) },
            )
            GooseHairlineDivider()
            Spacer(Modifier.height(8.dp))
        }
    } else {
        when (val b = behavioralBanner) {
            GooseBehavioralBanner.SafeModeActive -> Column {
                GooseSafeModeBanner(
                    onOpenBackup = onOpenLocalBackup,
                    onViewCrashLog = onViewCrashLog,
                    onExitSafeMode = {
                        exitGooseSafeMode(context)
                        onExitSafeMode()
                    },
                )
                Spacer(Modifier.height(14.dp))
            }
            GooseBehavioralBanner.DayZeroEmpty -> Column {
                GooseEmptyState(
                    title = "Welcome to goose",
                    reason = "Import your WHOOP export locally or pair your WHOOP MG strap to start building baselines.",
                    actionLabel = "Import WHOOP Export",
                    onAction = onOpenSettings,
                    secondaryActionLabel = "Pair WHOOP MG",
                    onSecondaryAction = onOpenStrapHub,
                )
                Spacer(Modifier.height(14.dp))
            }
            GooseBehavioralBanner.BluetoothOff -> Column {
                GooseStatusStrip(
                    title = "Bluetooth is off",
                    detail = "Strap link paused · Showing local history",
                    dotColor = GooseColors.Warning,
                    actionLabel = "STRAP HUB",
                    onAction = onOpenStrapHub,
                )
                GooseHairlineDivider()
                Spacer(Modifier.height(8.dp))
            }
            is GooseBehavioralBanner.StaleSync -> Column {
                GooseStatusStrip(
                    title = "Last synced ${b.hoursAgo}h ago",
                    detail = "Pull overnight sleep & HRV from your strap",
                    dotColor = GooseColors.RecoveryMed,
                    actionLabel = "SYNC NOW",
                    onAction = { viewModel.syncNow() },
                )
                GooseHairlineDivider()
                Spacer(Modifier.height(8.dp))
            }
            GooseBehavioralBanner.BatteryRestricted -> Column {
                GooseStatusStrip(
                    title = "Background sync restricted",
                    detail = "Android battery optimization may pause your strap",
                    dotColor = GooseColors.Warning,
                    actionLabel = "ALLOW",
                    onAction = {
                        val target = BackgroundHealth.batteryExemptionIntent(context)
                        runCatching { context.startActivity(target) }.onFailure {
                            runCatching { context.startActivity(BackgroundHealth.appBatterySettingsIntent(context)) }
                        }
                    },
                )
                GooseHairlineDivider()
                Spacer(Modifier.height(8.dp))
            }
            GooseBehavioralBanner.Healthy -> {
                if (strapChrome.backfilling || strapChrome.analyzingHistory) {
                    Column {
                        GooseStatusStrip(
                            title = when {
                                strapChrome.backfilling && strapChrome.peekingHistory -> "Peeking at strap history"
                                strapChrome.backfilling -> "Syncing strap history"
                                else -> "Scoring overnight recovery"
                            },
                            detail = if (strapChrome.backfilling) {
                                GooseBacklogText.syncStripDetail(strapChrome.syncChunksThisSession, strapChrome.backlogAtConnect)
                            } else {
                                "Updating HRV, RHR & sleep baselines"
                            },
                            dotColor = GooseColors.Strain,
                            detailMaxLines = if (strapChrome.backfilling && strapChrome.backlogAtConnect != null) Int.MAX_VALUE else 1,
                            actionLabel = "STRAP",
                            onAction = onOpenStrapHub,
                        )
                        GooseHairlineDivider()
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun TodayActiveWorkoutItem(
    viewModel: AppViewModel,
    onOpenLiveWorkout: () -> Unit,
) {
    val activeWorkout by viewModel.activeWorkout.collectAsStateWithLifecycle()
    val workout = activeWorkout ?: return
    Column {
        GooseQuietSlab(onClick = onOpenLiveWorkout) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(GooseColors.LabActive),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("LIVE SESSION", style = GooseType.MonoLabel.copy(color = GooseColors.LabActive))
                        Text(
                            workout.sport.name,
                            style = GooseType.CardTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text("OPEN ›", style = GooseType.MonoLabel.copy(color = GooseColors.Bone))
            }
        }
        Spacer(Modifier.height(14.dp))
    }
}

private data class TodayVitalsCounts(
    val hcSpo2ByDay: Map<String, Double>,
    val scoredCount: Int,
    val outOfRangeCount: Int,
    val inRangeCount: Int,
)

@Composable
private fun rememberTodayVitalsCounts(
    context: Context,
    viewModel: AppViewModel,
    days: List<com.noop.data.DailyMetric>,
    selectedDate: LocalDate,
    spo2CandidateByDay: Map<String, Double>,
    hrvOverCountByDay: Map<String, Double>,
): TodayVitalsCounts {
    val tempUnit = remember { UnitPrefs.temperature(context) }
    val spo2Toggle = remember { NoopPrefs.spo2CandidateDisplay(context) }
    val hcSpo2ByDay = rememberHealthConnectSpo2ByDay(viewModel = viewModel, anchorDate = selectedDate)
    return remember(days, selectedDate, spo2CandidateByDay, hrvOverCountByDay, tempUnit, spo2Toggle, hcSpo2ByDay) {
        val vitals = latestVitals(
            days = days,
            tempUnit = tempUnit,
            spo2CandidateByDay = spo2CandidateByDay,
            spo2ToggleOn = spo2Toggle,
            hrvOverCountByDay = hrvOverCountByDay,
            asOfDay = selectedDate.toString(),
            hcSpo2ByDay = hcSpo2ByDay,
        ).filter { it.key != "spo2raw" }
        val scored = vitals.filter { it.direction != VitalDirection.NO_DATA }
        val outOfRange = scored.count { it.direction == VitalDirection.ADVERSE }
        val inRange = scored.count {
            it.direction == VitalDirection.IN_RANGE || it.direction == VitalDirection.FAVORABLE
        }
        TodayVitalsCounts(
            hcSpo2ByDay = hcSpo2ByDay,
            scoredCount = scored.size,
            outOfRangeCount = outOfRange,
            inRangeCount = inRange,
        )
    }
}

@Composable
private fun TodayHeroSection(
    viewModel: AppViewModel,
    listState: LazyListState,
    selectedDate: LocalDate,
    matchedSnapshot: GooseTodaySnapshot?,
    day: CoreRead.Day?,
    dayWorkouts: List<WorkoutRow>,
    isToday: Boolean,
    symbioteCoachOpen: Boolean,
    hcSpo2ByDay: Map<String, Double> = emptyMap(),
    onToggleSymbioteCoach: () -> Unit,
    onCloseSymbioteCoach: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenCoach: () -> Unit,
) {
    val recoveryState = remember(matchedSnapshot, day) {
        resolveTodayHeroRecoveryState(matchedSnapshot)
    }
    val recoveryTierLabel = when (recoveryState) {
        is RecoveryUiState.Settling -> recoveryState.message
        is RecoveryUiState.WarmingUp -> "Calibrating · Baseline ${recoveryState.validNights}/${recoveryState.target}"
        is RecoveryUiState.Scored -> {
            val base = when (recoveryState.tier) {
                RecoveryTier.High -> "Recovery · Primed"
                RecoveryTier.Medium -> "Recovery · Steady"
                RecoveryTier.Low -> "Recovery · Low"
                RecoveryTier.Calibrating -> "Calibrating · Baseline warming up"
            }
            recoveryState.confidenceSuffix?.let { "$base $it" } ?: base
        }
        is RecoveryUiState.Unscored -> when (recoveryState.reason) {
            UnscoredRecoveryReason.MISSING_SLEEP -> "No overnight sleep"
            UnscoredRecoveryReason.LOW_COVERAGE -> "Low overnight coverage"
            UnscoredRecoveryReason.OFF_WRIST -> "Strap off wrist"
            UnscoredRecoveryReason.HRV_MISSING -> "HRV unavailable"
            UnscoredRecoveryReason.HRV_REFUSED_OVERCOUNT -> "HRV refused · over-count"
            UnscoredRecoveryReason.RHR_MISSING -> "Resting HR unavailable"
            UnscoredRecoveryReason.INVALID_INPUT -> "Input out of range"
            UnscoredRecoveryReason.REFUSED_OTHER -> "Charge unavailable"
        }
        RecoveryUiState.Loading -> "Loading"
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(6.dp))
        TodayHeroTwinHost(
            viewModel = viewModel,
            listState = listState,
            selectedDate = selectedDate,
            matchedSnapshot = matchedSnapshot,
            day = day,
            recoveryState = recoveryState,
            recoveryTierLabel = recoveryTierLabel,
            dayWorkouts = dayWorkouts,
            isToday = isToday,
            symbioteCoachOpen = symbioteCoachOpen,
            onToggleSymbioteCoach = onToggleSymbioteCoach,
            onCloseSymbioteCoach = onCloseSymbioteCoach,
            onOpenRecovery = onOpenRecovery,
            onOpenCoach = onOpenCoach,
        )

        // Anomaly & Protective Rest Rule (`SM-17` + multi-signal radar): NEVER blanks Recovery
        GooseTodayAnomalySection(
            viewModel = viewModel,
            selectedDate = selectedDate,
            recoveryState = recoveryState,
            isToday = isToday,
            onOpenRecovery = onOpenRecovery,
            preloadedHcSpo2ByDay = hcSpo2ByDay,
        )

        Spacer(Modifier.height(26.dp))
    }
}

@Composable
private fun TodayMetersSlabSection(
    matchedSnapshot: GooseTodaySnapshot?,
    day: CoreRead.Day?,
    targetBand: StrainTargetBand,
    meterDeltas: TodayQuietMeterDeltas,
    onOpenSleep: () -> Unit,
    onOpenStrain: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        GooseQuietSlab {
            GooseQuietMeter(
                label = "Sleep Performance",
                valueText = GooseLogic.formatPercent(day?.rest),
                secondaryText = day?.sleepMinutes?.let { "· ${GooseLogic.formatDurationMinutes(it)}" },
                fraction = day?.rest?.let { (it / 100.0).toFloat() },
                accent = GooseColors.Sleep,
                onClick = onOpenSleep,
            )
            if (meterDeltas.sleepDelta7d != null) {
                QuietMeterDeltaMicroRow(
                    leftLabel = meterDeltas.sleepBaselineLabel,
                    deltaText = meterDeltas.sleepDelta7d,
                )
            }
            Spacer(Modifier.height(12.dp))
            GooseQuietMeter(
                label = "Day Strain",
                valueText = GooseLogic.formatStrainFromEffort(day?.effort),
                secondaryText = "of 21",
                fraction = day?.effort?.let { (it / 100.0).toFloat() },
                accent = GooseColors.Strain,
                targetBand = if (matchedSnapshot != null) {
                    (targetBand.min.toFloat() / 21f)..(targetBand.max.toFloat() / 21f)
                } else null,
                onClick = onOpenStrain,
            )
            if (matchedSnapshot != null && (meterDeltas.strainDelta7d != null || day?.effort != null)) {
                val leftParts = remember(targetBand, meterDeltas.strainBaselineLabel) {
                    listOfNotNull(
                        "TGT ${GooseLogic.formatStrain(targetBand.min)}–${GooseLogic.formatStrain(targetBand.max)}",
                        meterDeltas.strainBaselineLabel,
                    ).joinToString(" · ")
                }
                QuietMeterDeltaMicroRow(
                    leftLabel = leftParts,
                    deltaText = meterDeltas.strainDelta7d,
                )
            }
        }
        Spacer(Modifier.height(22.dp))
    }
}

@Composable
private fun QuietMeterDeltaMicroRow(
    leftLabel: String?,
    deltaText: String?,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 1.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.weight(1f, fill = false),
        ) {
            Box(
                modifier = Modifier
                    .width(8.dp)
                    .height(1.dp)
                    .background(tokens.borderGridRule),
            )
            if (!leftLabel.isNullOrBlank()) {
                Text(
                    text = leftLabel,
                    style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!deltaText.isNullOrBlank()) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = deltaText,
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentSecondary),
                maxLines = 1,
            )
        }
    }
}
