package com.noop.ui.goose.twin

import android.content.Context
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.loadTwinState
import com.noop.biohack.saveTwinState
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.ArchiveDayRecord
import com.noop.biohack.twin.ArchiveWorkoutInput
import com.noop.biohack.twin.GooseQuipCompiler
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.PiezoCueId
import com.noop.biohack.twin.QuipPortal
import com.noop.biohack.twin.SchmittHysteresisResolver
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinMachineStep
import com.noop.biohack.twin.TwinModality
import com.noop.biohack.twin.TwinQuip
import com.noop.biohack.twin.TwinRecoveryTier
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinStateId
import com.noop.biohack.twin.TwinTrialContext
import com.noop.biohack.twin.TwinWearStatus
import com.noop.biohack.twin.WorkoutProvenanceVerifier
import com.noop.core.CoreCoach
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.ui.AppViewModel
import com.noop.ui.CoachBriefScheduler
import com.noop.ui.CoachBriefSettings
import com.noop.ui.CoachTodayPrefs
import com.noop.ui.goose.GooseColors
import com.noop.ui.goose.GooseEditorialDial
import com.noop.ui.goose.GooseLandscapeBlocker
import com.noop.ui.goose.GooseLogic
import com.noop.ui.goose.GooseRestMode
import com.noop.ui.goose.GooseShapes
import com.noop.ui.goose.GooseTheme
import com.noop.ui.goose.GooseTodaySnapshot
import com.noop.ui.goose.GooseType
import com.noop.ui.goose.RecoveryTier
import com.noop.ui.goose.RecoveryUiState
import com.noop.ui.goose.UnscoredRecoveryReason
import com.noop.ui.goose.isTodayCoachStripVisible
import com.noop.ui.goose.rememberAskCoachAllowed
import com.noop.ui.goose.RegisterGooseLandscapeBlocker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val QUIP_AUTO_DISMISS_MS: Long = 4_200L
internal const val HONK_SETTLE_DELAY_MS: Long = SchmittHysteresisResolver.HONK_DURATION_MS + 16L

private data class LoadedTwinSidecar(
    val persisted: GooseTwinPersistedState = GooseTwinPersistedState(),
    val activeTrial: TwinTrialContext? = null,
    val latestFalsifiedTrialId: String? = null,
    val hasUnseenCoachCue: Boolean = false,
    val coachBriefHeadline: String? = null,
    val caffeineActiveNowMg: Double = 0.0,
)

internal class TwinMachineHolder {
    private var memory: TwinMachineMemory = TwinMachineMemory()
    private var lastSnapshot: GooseTwinSignalSnapshot? = null
    private var lastStep: TwinMachineStep? = null

    fun advance(snapshot: GooseTwinSignalSnapshot): TwinMachineStep {
        val cached = lastStep
        if (cached != null && snapshot == lastSnapshot) return cached
        val step = GooseTwinStateMachine.evaluate(memory, snapshot)
        memory = step.memory
        lastSnapshot = snapshot
        lastStep = step
        return step
    }
}

/**
 * Pure Today Coach cue visibility gate matching [isTodayCoachStripVisible] (`coachEnabled &&
 * CoachTodayPrefs.shown && CoachTodayPrefs.banner`) so the `[···]` bubble and brief headline
 * never surface when the user hid Today Coach banners.
 */
internal fun shouldSurfaceTwinCoachCue(
    coachEnabled: Boolean,
    uiShown: Boolean,
    bannerEnabled: Boolean,
): Boolean = isTodayCoachStripVisible(
    coachEnabled = coachEnabled,
    uiShown = uiShown,
    bannerEnabled = bannerEnabled,
)

/**
 * Pure off-Main helper evaluating true circulating central-compartment caffeine `A_central(now)`
 * via [Pharmacokinetics.assessCaffeineAtBedtimeBateman] over recent doses (returns `0.0` when
 * unavailable, never substituting bedtime residual).
 */
internal fun evaluateActiveCaffeineNowMg(
    store: BiohackStore,
    nowEpochSec: Long,
): Double = try {
    val overrideHalfLife = store.getCompoundOverride(PkCompoundCatalog.CAFFEINE.id)?.overrideHalfLifeHours
    val halfLife = overrideHalfLife ?: Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS
    val lookbackSec = ceil(6.0 * halfLife * 3_600.0).toLong().coerceAtLeast(24L * 3_600L)
    val startSec = (nowEpochSec - lookbackSec).coerceAtLeast(0L)
    val doses = store.dosesForWindow(startSec, nowEpochSec)
    val caffeineDoses = doses.filter {
        it.compoundId.equals(PkCompoundCatalog.CAFFEINE.id, ignoreCase = true) &&
            it.takenAtEpochSec <= nowEpochSec
    }
    if (caffeineDoses.isEmpty()) {
        0.0
    } else {
        val assessed = Pharmacokinetics.assessCaffeineAtBedtimeBateman(
            doses = caffeineDoses,
            bedtimeEpochSec = nowEpochSec,
            overrideHalfLifeHours = overrideHalfLife,
        )
        assessed.base.residualMgAtBedtime.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    }
} catch (_: Throwable) {
    0.0
}

/**
 * Pure compact tier label displayed in the `90°` dial throat beneath the `22sp` Charge `%`.
 */
internal fun compactDialThroatLabel(recoveryState: RecoveryUiState): String = when (recoveryState) {
    is RecoveryUiState.Scored -> when (recoveryState.tier) {
        RecoveryTier.High -> "PRIMED"
        RecoveryTier.Medium -> "STEADY"
        RecoveryTier.Low -> "LOW"
        RecoveryTier.Calibrating -> "CALIBRATING"
    }
    is RecoveryUiState.Unscored -> when (recoveryState.reason) {
        UnscoredRecoveryReason.OFF_WRIST -> "OFF WRIST"
        UnscoredRecoveryReason.MISSING_SLEEP -> "NO SLEEP"
        UnscoredRecoveryReason.LOW_COVERAGE -> "LOW COV"
        else -> "UNSCORED"
    }
    is RecoveryUiState.Settling -> "SETTLING"
    is RecoveryUiState.WarmingUp -> "WARMUP"
    RecoveryUiState.Loading -> "LOADING"
}

/**
 * Pure helper assembling [GooseTwinSignalSnapshot] strictly from already-loaded Today state
 * (`0` DB queries, `0` BLE reads, `0` network calls).
 */
internal fun assembleGooseTwinSignalSnapshot(
    selectedDate: LocalDate,
    matchedSnapshot: GooseTodaySnapshot?,
    day: CoreRead.Day?,
    recoveryState: RecoveryUiState,
    dayWorkouts: List<WorkoutRow>,
    liveBpm: Int?,
    activeWorkoutSportName: String?,
    activeWorkoutZone: Int?,
    restModeActive: Boolean,
    persisted: GooseTwinPersistedState,
    activeTrial: TwinTrialContext?,
    latestFalsifiedTrialId: String?,
    hasUnseenCoachCue: Boolean,
    caffeineActiveNowMg: Double = 0.0,
    plannedBedtimeMinutes: Int,
    habitualMidsleepMinutes: Int?,
    z4ThresholdBpm: Int,
    honkTapImpulseId: Long,
    monotonicElapsedMs: Long,
    wallEpochSec: Long,
    localMinuteOfDay: Int,
): GooseTwinSignalSnapshot {
    val wearStatus = when (recoveryState) {
        is RecoveryUiState.Scored -> TwinWearStatus.SCORED
        is RecoveryUiState.Settling -> TwinWearStatus.SETTLING
        is RecoveryUiState.WarmingUp -> TwinWearStatus.WARMING_UP
        is RecoveryUiState.Unscored -> when (recoveryState.reason) {
            UnscoredRecoveryReason.OFF_WRIST -> TwinWearStatus.OFF_WRIST
            else -> TwinWearStatus.UNSCORED_OTHER
        }
        RecoveryUiState.Loading -> TwinWearStatus.SETTLING
    }
    val dialScore = (recoveryState as? RecoveryUiState.Scored)?.score
    val tier = (recoveryState as? RecoveryUiState.Scored)?.tier?.let {
        when (it) {
            RecoveryTier.High -> TwinRecoveryTier.HIGH
            RecoveryTier.Medium -> TwinRecoveryTier.MEDIUM
            RecoveryTier.Low -> TwinRecoveryTier.LOW
            RecoveryTier.Calibrating -> TwinRecoveryTier.CALIBRATING
        }
    }
    val feverFlagged = (recoveryState as? RecoveryUiState.Scored)?.feverFlagged == true
    val archiveWorkouts = dayWorkouts.map { it.toArchiveWorkoutInput() }
    val verifiedModalities = WorkoutProvenanceVerifier.resolveDayModalities(archiveWorkouts, dialScore)
    val activeModality = activeWorkoutSportName?.let(WorkoutProvenanceVerifier::classifyModality)
    val latestMeal = matchedSnapshot?.nutritionSummary?.meals?.maxByOrNull { it.epochSec }
    val activeCaffMg = caffeineActiveNowMg.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    val bedtimeCaffMg = (matchedSnapshot?.caffeineResidualMg ?: 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

    return GooseTwinSignalSnapshot(
        monotonicElapsedMs = monotonicElapsedMs,
        wallEpochSec = wallEpochSec,
        civilDateIso = selectedDate.toString(),
        localMinuteOfDay = localMinuteOfDay.coerceIn(0, 1439),
        plannedBedtimeMinuteOfDay = plannedBedtimeMinutes.coerceIn(0, 1439),
        habitualMidsleepMinuteOfDay = habitualMidsleepMinutes?.coerceIn(0, 1439),
        wearStatus = wearStatus,
        chargePct = dialScore,
        recoveryTier = tier,
        hrvRmssdMs = day?.hrv,
        hrvBaseline7dMs = matchedSnapshot?.baselines?.get(CoreRead.Metric.Hrv),
        restingHrBpm = day?.restingHr,
        rhrBaseline7dBpm = matchedSnapshot?.baselines?.get(CoreRead.Metric.RestingHr),
        sleepPerfPct = day?.rest,
        sleepMinutes = day?.sleepMinutes,
        dayStrain = day?.effort,
        feverFlagged = feverFlagged,
        liveBpm = liveBpm,
        z4ThresholdBpm = z4ThresholdBpm.coerceIn(90, 220),
        activeWorkoutModality = activeModality,
        activeWorkoutZone = activeWorkoutZone,
        caffeineActiveNowMg = activeCaffMg,
        caffeineAtBedtimeMg = bedtimeCaffMg,
        lastMealEpochSec = matchedSnapshot?.nutritionSummary?.latestMealEpochSec,
        lastMealKcal = latestMeal?.kcal?.roundToInt(),
        restModeActive = restModeActive,
        sailingActiveNow = activeModality == TwinModality.SAILING,
        verifiedTodayModalities = verifiedModalities,
        activeTrial = activeTrial,
        latestFalsifiedTrialId = latestFalsifiedTrialId,
        hasUnseenCoachCue = hasUnseenCoachCue,
        voiceRegister = persisted.voiceRegister,
        honkTapImpulseId = honkTapImpulseId,
        activeLineage = persisted.activeLineage,
        activeStage = persisted.activeStage,
        chimeraSecondary = persisted.chimeraSecondary,
        cosmetics = persisted.toEquippedCosmetics(),
    )
}

private fun WorkoutRow.toArchiveWorkoutInput(): ArchiveWorkoutInput {
    val dur = durationS ?: (endTs - startTs).coerceAtLeast(0L).toDouble()
    return ArchiveWorkoutInput(
        sport = sport,
        source = source,
        startEpochSec = startTs,
        endEpochSec = endTs,
        durationSec = dur,
        avgHr = avgHr,
        maxHr = maxHr,
        strain = strain,
        distanceMeters = distanceM,
        hasZonesJson = !zonesJSON.isNullOrBlank(),
        hasRoutePolyline = !routePolyline.isNullOrBlank(),
    )
}

internal fun resolveHonkPiezoCue(planState: TwinStateId, transitionCue: PiezoCueId?): PiezoCueId =
    transitionCue ?: when (planState) {
        TwinStateId.OFF_WRIST -> PiezoCueId.OFF_WRIST_SAD_HONK
        TwinStateId.CAFFEINE_PEAK,
        TwinStateId.BATEMAN_WIRED_EYE,
        -> PiezoCueId.ESPRESSO_DOUBLE_HONK
        TwinStateId.SLEEP_LOAF -> PiezoCueId.SLEEPY_LOAF_MURMUR
        else -> PiezoCueId.CLASSIC_HONK
    }

/**
 * Pure post-tap evaluation helper: updates timestamps + `honkTapImpulseId`, runs [TwinMachineHolder]
 * synchronously, and returns the post-tap [TwinMachineStep], [PiezoCueId], and [TwinQuip].
 */
internal data class HonkTapOutcome(
    val snapshot: GooseTwinSignalSnapshot,
    val step: TwinMachineStep,
    val cue: PiezoCueId,
    val quip: TwinQuip,
)

internal fun evaluateHonkTapOutcome(
    holder: TwinMachineHolder,
    baseSnapshot: GooseTwinSignalSnapshot,
    nextImpulseId: Long,
    monotonicElapsedMs: Long,
    wallEpochSec: Long,
    localMinuteOfDay: Int,
): HonkTapOutcome {
    val tappedSnap = baseSnapshot.copy(
        honkTapImpulseId = nextImpulseId,
        monotonicElapsedMs = monotonicElapsedMs,
        wallEpochSec = wallEpochSec,
        localMinuteOfDay = localMinuteOfDay.coerceIn(0, 1439),
    )
    val tappedStep = holder.advance(tappedSnap)
    val cue = resolveHonkPiezoCue(tappedStep.plan.state, tappedStep.plan.piezoCueOnTransition)
    val quip = GooseQuipCompiler.compile(tappedSnap, tappedStep.plan)
    return HonkTapOutcome(
        snapshot = tappedSnap,
        step = tappedStep,
        cue = cue,
        quip = quip,
    )
}

/**
 * Isolated leaf host inside `TodayHeroSection` (`0` new locals in `GooseTodayScreen`).
 * When `NoopPrefs.KEY_GOOSE_TWIN_ENABLED == false` (fresh-install default), renders verbatim
 * production `GooseEditorialDial` + unwrapped readiness `Text` with `0` atlas decode, `0` IO,
 * `0` tickers, and `0.0dp` shift.
 */
@Composable
internal fun TodayHeroTwinHost(
    viewModel: AppViewModel,
    listState: LazyListState,
    selectedDate: LocalDate,
    matchedSnapshot: GooseTodaySnapshot?,
    day: CoreRead.Day?,
    recoveryState: RecoveryUiState,
    recoveryTierLabel: String,
    dayWorkouts: List<WorkoutRow>,
    isToday: Boolean,
    symbioteCoachOpen: Boolean,
    onToggleSymbioteCoach: () -> Unit,
    onCloseSymbioteCoach: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenCoach: () -> Unit,
) {
    val context = LocalContext.current
    val initialTwinEnabled = remember(context) { NoopPrefs.gooseTwinEnabled(context) }
    val twinEnabled by remember(context) {
        NoopPrefs.gooseTwinEnabledFlow(context)
    }.collectAsStateWithLifecycle(initialValue = initialTwinEnabled)

    LaunchedEffect(twinEnabled) {
        if (!twinEnabled && symbioteCoachOpen) {
            onCloseSymbioteCoach()
        }
    }

    val readinessNote = if (matchedSnapshot == null) "—" else GooseLogic.calmReadinessNote(day)
    val dialScore = (recoveryState as? RecoveryUiState.Scored)?.score

    if (!twinEnabled) {
        GooseEditorialDial(
            valueText = GooseLogic.formatPercent(dialScore),
            kicker = "CHARGE",
            statusLine = recoveryTierLabel,
            fraction = dialScore?.let { (it / 100.0).toFloat() },
            accent = GooseColors.forRecovery(dialScore),
            diameter = TWIN_DIAL_OUTER_DP.dp,
            strokeWidth = 3.5.dp,
            semanticLabel = "CHARGE ${GooseLogic.formatPercent(dialScore)}",
            onClick = onOpenRecovery,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = readinessNote,
            style = GooseType.Body.copy(color = GooseColors.Muted),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp),
        )
        return
    }

    ActiveGooseTwinHero(
        viewModel = viewModel,
        listState = listState,
        selectedDate = selectedDate,
        matchedSnapshot = matchedSnapshot,
        day = day,
        recoveryState = recoveryState,
        dayWorkouts = dayWorkouts,
        isToday = isToday,
        readinessNote = readinessNote,
        symbioteCoachOpen = symbioteCoachOpen,
        onToggleSymbioteCoach = onToggleSymbioteCoach,
        onCloseSymbioteCoach = onCloseSymbioteCoach,
        onOpenRecovery = onOpenRecovery,
        onOpenCoach = onOpenCoach,
    )
}

internal const val TWIN_OPTICAL_LOCK_SENTINEL_BPM: Int = 1

/**
 * Quantizes live HR emissions inside [ActiveGooseTwinHero] so normal resting HR fluctuations
 * never trigger 1 Hz recompositions while preserving:
 * - Full live HR resolution during active workouts or Z4/Z5 sprint approach (`>= z4Bpm - 5`).
 * - A constant non-null resting optical-lock sentinel (`1`, strictly below any Z4 threshold) on
 *   unscored days so [GooseTwinStateMachine] detects `OFF_WRIST -> on-wrist` optical relock with
 *   zero idle resting-HR recomposition churn (`distinctUntilChanged` emits once on lock/unlock).
 */
internal fun filterRelevantTwinLiveBpm(
    heartRate: Int?,
    isToday: Boolean,
    isScored: Boolean,
    hasActiveWorkout: Boolean,
    z4Bpm: Int,
): Int? {
    if (!isToday || heartRate == null) return null
    if (hasActiveWorkout || heartRate >= z4Bpm - 5) return heartRate
    return if (!isScored) TWIN_OPTICAL_LOCK_SENTINEL_BPM else null
}

@Composable
private fun ActiveGooseTwinHero(
    viewModel: AppViewModel,
    listState: LazyListState,
    selectedDate: LocalDate,
    matchedSnapshot: GooseTodaySnapshot?,
    day: CoreRead.Day?,
    recoveryState: RecoveryUiState,
    dayWorkouts: List<WorkoutRow>,
    isToday: Boolean,
    readinessNote: String,
    symbioteCoachOpen: Boolean,
    onToggleSymbioteCoach: () -> Unit,
    onCloseSymbioteCoach: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenCoach: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val initialMono1Bit = remember(context) { NoopPrefs.gooseTwinMono1Bit(context) }
    val monoLeica1Bit by remember(context) {
        NoopPrefs.gooseTwinMono1BitFlow(context)
    }.collectAsStateWithLifecycle(initialValue = initialMono1Bit)
    val z4Bpm = remember(context) {
        (ProfileStore.from(context).hrMax * 0.80).roundToInt().coerceIn(90, 220)
    }
    val activeWorkout by viewModel.activeWorkout.collectAsStateWithLifecycle()
    val isScored = recoveryState is RecoveryUiState.Scored
    val hasActiveWorkout = activeWorkout != null
    val relevantLiveBpm by remember(viewModel, z4Bpm, isToday, isScored, hasActiveWorkout) {
        viewModel.live.map { st ->
            filterRelevantTwinLiveBpm(
                heartRate = st.heartRate,
                isToday = isToday,
                isScored = isScored,
                hasActiveWorkout = hasActiveWorkout,
                z4Bpm = z4Bpm,
            )
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    val coachPrefsRev = CoachTodayPrefs.version

    var sidecar by remember(selectedDate) { mutableStateOf(LoadedTwinSidecar()) }
    var honkSeq by remember { mutableIntStateOf(0) }
    var honkSettleTick by remember { mutableIntStateOf(0) }
    var relockSettleTick by remember { mutableIntStateOf(0) }
    var honkBurstActive by remember { mutableStateOf(false) }
    var pondWorldOpen by remember { mutableStateOf(false) }
    var activeQuip by remember { mutableStateOf<TwinQuip?>(null) }
    val machineHolder = remember { TwinMachineHolder() }

    val dayKey = selectedDate.toString()
    val dialScore = (recoveryState as? RecoveryUiState.Scored)?.score
    val pkCount = matchedSnapshot?.todayPkActivities?.size ?: 0

    LaunchedEffect(dayKey, dayWorkouts.size, dialScore, coachPrefsRev, pkCount, isToday) {
        val store = BiohackStoreProvider.get(context)
        val loaded = loadAndSyncTwinSidecarIo(
            context = context,
            store = store,
            dayKey = dayKey,
            day = day,
            dialScore = dialScore,
            dayWorkouts = dayWorkouts,
            isToday = isToday,
        )
        sidecar = loaded
    }

    LaunchedEffect(honkSeq) {
        if (honkSeq > 0) {
            delay(HONK_SETTLE_DELAY_MS)
            honkBurstActive = false
            honkSettleTick++
            val remainingQuipMs = (QUIP_AUTO_DISMISS_MS - HONK_SETTLE_DELAY_MS).coerceAtLeast(0L)
            delay(remainingQuipMs)
            activeQuip = null
        }
    }

    val restModeActive = remember(context, isToday, dayKey) {
        if (!isToday) false
        else GooseRestMode(NoopPrefs.of(context)).read()?.active(System.currentTimeMillis()) == true
    }
    val plannedBedMin = remember(context) { NoopPrefs.caffeineBedtimeMinutes(context) }
    val midsleepMin = remember(context) { NoopPrefs.habitualMidsleepMinutes(context) }

    val snapshot = remember(
        selectedDate,
        matchedSnapshot,
        day,
        recoveryState,
        dayWorkouts,
        relevantLiveBpm,
        activeWorkout,
        restModeActive,
        sidecar,
        honkSeq,
        honkSettleTick,
        relockSettleTick,
    ) {
        val nowWallSec = System.currentTimeMillis() / 1000L
        val localTime = Instant.ofEpochSecond(nowWallSec).atZone(ZoneId.systemDefault()).toLocalTime()
        assembleGooseTwinSignalSnapshot(
            selectedDate = selectedDate,
            matchedSnapshot = matchedSnapshot,
            day = day,
            recoveryState = recoveryState,
            dayWorkouts = dayWorkouts,
            liveBpm = relevantLiveBpm,
            activeWorkoutSportName = if (isToday) activeWorkout?.sport?.name else null,
            activeWorkoutZone = if (isToday) activeWorkout?.targetZone else null,
            restModeActive = restModeActive,
            persisted = sidecar.persisted,
            activeTrial = sidecar.activeTrial,
            latestFalsifiedTrialId = sidecar.latestFalsifiedTrialId,
            hasUnseenCoachCue = sidecar.hasUnseenCoachCue,
            caffeineActiveNowMg = sidecar.caffeineActiveNowMg,
            plannedBedtimeMinutes = plannedBedMin,
            habitualMidsleepMinutes = midsleepMin,
            z4ThresholdBpm = z4Bpm,
            honkTapImpulseId = honkSeq.toLong(),
            monotonicElapsedMs = SystemClock.elapsedRealtime(),
            wallEpochSec = nowWallSec,
            localMinuteOfDay = localTime.hour * 60 + localTime.minute,
        )
    }
    val step = remember(snapshot) { machineHolder.advance(snapshot) }
    val plan = step.plan
    val awaitingOpticalRelock = isToday &&
        plan.state == TwinStateId.OFF_WRIST &&
        relevantLiveBpm != null &&
        snapshot.wearStatus != TwinWearStatus.OFF_WRIST
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(awaitingOpticalRelock, lifecycleOwner) {
        if (!awaitingOpticalRelock) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            delay(SchmittHysteresisResolver.OPTICAL_RELOCK_MS + 100L)
            relockSettleTick++
        }
    }
    val showCoachBubble = sidecar.hasUnseenCoachCue || plan.hasConfounderStack || symbioteCoachOpen

    GooseTwinDialOverlayShell(
        dialScore = dialScore,
        recoveryState = recoveryState,
        plan = plan,
        monoLeica1Bit = monoLeica1Bit,
        honkSeq = honkSeq,
        honkBurstActive = honkBurstActive,
        isModalOccluded = pondWorldOpen,
        showCoachBubble = showCoachBubble,
        symbioteCoachOpen = symbioteCoachOpen,
        listState = listState,
        onOpenRecovery = onOpenRecovery,
        onToggleSymbioteCoach = onToggleSymbioteCoach,
        onOpenPond = {
            GoosePiezoSynth.play(context = context, patch = GoosePiezoPatch.CRANK_CLICK, view = view)
            pondWorldOpen = true
        },
        onHonkTap = {
            val nextSeq = honkSeq + 1
            val freshWallSec = System.currentTimeMillis() / 1000L
            val freshLocal = Instant.ofEpochSecond(freshWallSec).atZone(ZoneId.systemDefault()).toLocalTime()
            val outcome = evaluateHonkTapOutcome(
                holder = machineHolder,
                baseSnapshot = snapshot,
                nextImpulseId = nextSeq.toLong(),
                monotonicElapsedMs = SystemClock.elapsedRealtime(),
                wallEpochSec = freshWallSec,
                localMinuteOfDay = freshLocal.hour * 60 + freshLocal.minute,
            )
            honkBurstActive = outcome.step.plan.honkBurstActive
            honkSeq = nextSeq
            GoosePiezoSynth.playCue(context = context, cueId = outcome.cue, view = view)
            activeQuip = outcome.quip
        },
    )

    if (pondWorldOpen) {
        RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
        GoosePondWorldModalHost(
            viewModel = viewModel,
            selectedDate = selectedDate,
            snapshot = snapshot,
            plan = plan,
            vaultSeedHex = sidecar.persisted.vaultSeedHex,
            monoLeica1Bit = monoLeica1Bit,
            onOpenRecovery = onOpenRecovery,
            onOpenCoach = onOpenCoach,
            onOpenSymbioteSlab = {
                if (!symbioteCoachOpen) onToggleSymbioteCoach()
            },
            onDismiss = { pondWorldOpen = false },
        )
    }

    Spacer(Modifier.height(10.dp))
    TodayReadinessOrQuipSlot(
        readinessNote = readinessNote,
        activeQuip = activeQuip,
    )

    AnimatedVisibility(visible = symbioteCoachOpen) {
        Column {
            Spacer(Modifier.height(12.dp))
            GooseSymbioteCoachSlab(
                dayKey = dayKey,
                plan = plan,
                quip = activeQuip ?: GooseQuipCompiler.compile(snapshot, plan),
                activeTrial = sidecar.activeTrial,
                coachBriefHeadline = sidecar.coachBriefHeadline,
                monoLeica1Bit = monoLeica1Bit,
                onConfounderFlagged = { conf ->
                    val trial = sidecar.activeTrial
                    if (trial != null) {
                        sidecar = sidecar.copy(
                            activeTrial = trial.copy(
                                loggedConfoundersToday = trial.loggedConfoundersToday + conf,
                            ),
                        )
                    }
                },
                onOpenCoach = onOpenCoach,
                onDismiss = onCloseSymbioteCoach,
            )
        }
    }
}

/**
 * Unclipped `196.dp × 196.dp` overlay shell hosting `GooseEditorialDial` and the `[···]` Coach
 * bubble pill outside `CircleShape` so the pill is never clipped and clears the sweep arc cleanly
 * with `0.0dp` vertical shift.
 */
@Composable
private fun GooseTwinDialOverlayShell(
    dialScore: Double?,
    recoveryState: RecoveryUiState,
    plan: TwinRenderPlan,
    monoLeica1Bit: Boolean,
    honkSeq: Int,
    honkBurstActive: Boolean,
    isModalOccluded: Boolean,
    showCoachBubble: Boolean,
    symbioteCoachOpen: Boolean,
    listState: LazyListState,
    onOpenRecovery: () -> Unit,
    onToggleSymbioteCoach: () -> Unit,
    onOpenPond: () -> Unit,
    onHonkTap: () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(TWIN_DIAL_OUTER_DP.dp),
            contentAlignment = Alignment.Center,
        ) {
            GooseEditorialDial(
                valueText = GooseLogic.formatPercent(dialScore),
                kicker = "CHARGE",
                statusLine = null,
                fraction = dialScore?.let { (it / 100.0).toFloat() },
                accent = GooseColors.forRecovery(dialScore),
                diameter = TWIN_DIAL_OUTER_DP.dp,
                strokeWidth = 3.5.dp,
                semanticLabel = "CHARGE ${GooseLogic.formatPercent(dialScore)}",
                onClick = onOpenRecovery,
                centerContent = {
                    GooseTwinDialAperture(
                        plan = plan,
                        kicker = "CHARGE",
                        valueText = GooseLogic.formatPercent(dialScore),
                        compactTierText = compactDialThroatLabel(recoveryState),
                        monoLeica1Bit = monoLeica1Bit,
                        honkSeq = honkSeq,
                        honkBurstActive = honkBurstActive,
                        listState = listState,
                        onHonkTap = onHonkTap,
                        onScoreTap = onOpenRecovery,
                        isModalOccluded = isModalOccluded,
                        onOpenPond = onOpenPond,
                    )
                },
            )
            if (showCoachBubble) {
                GooseTwinCoachBubblePill(
                    expanded = symbioteCoachOpen,
                    hasConfounderAlert = plan.hasConfounderStack,
                    onClick = onToggleSymbioteCoach,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(
                            top = TWIN_COACH_PILL_TOP_PADDING_DP.dp,
                            end = TWIN_COACH_PILL_END_PADDING_DP.dp,
                        ),
                )
            }
        }
    }
}

internal fun dispatchPondPortalNavigation(
    portal: QuipPortal,
    onDismissPond: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenCoach: () -> Unit,
    onOpenSymbioteSlab: () -> Unit,
    askCoachAllowed: Boolean = true,
) {
    onDismissPond()
    when (portal) {
        QuipPortal.NONE -> Unit
        QuipPortal.RECOVERY_DETAIL -> onOpenRecovery()
        QuipPortal.PRIVATE_COACH -> if (askCoachAllowed) onOpenCoach()
        QuipPortal.FLAG_TRIAL_CONFOUNDER -> onOpenSymbioteSlab()
        QuipPortal.SLEEP_DETAIL,
        QuipPortal.STRAIN_DETAIL,
        QuipPortal.PK_BODY_LOAD,
        QuipPortal.FOOD_ENERGY,
        QuipPortal.NOF1_LAB,
        QuipPortal.SAILING_TELEMETRY,
        -> TwinPortalNavBus.request(portal)
    }
}

@Composable
private fun GoosePondWorldModalHost(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    snapshot: GooseTwinSignalSnapshot,
    plan: TwinRenderPlan,
    vaultSeedHex: String,
    monoLeica1Bit: Boolean,
    onOpenRecovery: () -> Unit,
    onOpenCoach: () -> Unit,
    onOpenSymbioteSlab: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val askCoachAllowed = rememberAskCoachAllowed()

    GoosePondWorldOverlay(
        selectedDate = selectedDate,
        snapshot = snapshot,
        plan = plan,
        vaultSeedHex = vaultSeedHex,
        workouts = workouts,
        monoLeica1Bit = monoLeica1Bit,
        onToggleMono1Bit = {
            NoopPrefs.setGooseTwinMono1Bit(context, !monoLeica1Bit)
        },
        onNavigatePortal = { portal ->
            dispatchPondPortalNavigation(
                portal = portal,
                onDismissPond = onDismiss,
                onOpenRecovery = onOpenRecovery,
                onOpenCoach = onOpenCoach,
                onOpenSymbioteSlab = onOpenSymbioteSlab,
                askCoachAllowed = askCoachAllowed,
            )
        },
        onDismiss = onDismiss,
    )
}

/**
 * Accessibility-safe `heightIn(min = 40.dp)` container preventing vertical clipping at high
 * `fontScale` while keeping readiness notes and `HONK!` quips cleanly centered.
 */
@Composable
internal fun TodayReadinessOrQuipSlot(
    readinessNote: String,
    activeQuip: TwinQuip?,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (activeQuip != null) {
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Pill)
                    .background(tokens.surfaceInstrument)
                    .border(width = 1.dp, color = tokens.borderHairline, shape = GooseShapes.Pill)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = activeQuip.text,
                    style = GooseType.Caption.copy(color = tokens.contentPrimary),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Text(
                text = readinessNote,
                style = GooseType.Body.copy(color = GooseColors.Muted),
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private suspend fun loadAndSyncTwinSidecarIo(
    context: Context,
    store: BiohackStore,
    dayKey: String,
    day: CoreRead.Day?,
    dialScore: Double?,
    dayWorkouts: List<WorkoutRow>,
    isToday: Boolean,
): LoadedTwinSidecar {
    val persisted = store.loadTwinState() ?: GooseTwinPersistedState()
    val updatedPersisted = evaluateAndPersistTodayGear(
        store = store,
        persisted = persisted,
        dayKey = dayKey,
        day = day,
        dialScore = dialScore,
        dayWorkouts = dayWorkouts,
    )
    return withContext(Dispatchers.IO) {
        readNonTwinSidecarBlocking(context, store, dayKey, updatedPersisted, isToday)
    }
}

private suspend fun evaluateAndPersistTodayGear(
    store: BiohackStore,
    persisted: GooseTwinPersistedState,
    dayKey: String,
    day: CoreRead.Day?,
    dialScore: Double?,
    dayWorkouts: List<WorkoutRow>,
): GooseTwinPersistedState {
    val record = ArchiveDayRecord(
        civilDateIso = dayKey,
        wristValid = dialScore != null || day != null,
        chargePct = dialScore,
        hrvRmssdMs = day?.hrv,
        restingHrBpm = day?.restingHr,
        sleepMinutes = day?.sleepMinutes,
        dayStrain = day?.effort ?: 0.0,
        workouts = dayWorkouts.map { it.toArchiveWorkoutInput() },
    )
    val eval = ActivityUnlockLedger.evaluate(listOf(record))
    val mergedMask = persisted.unlockedGearMask or eval.unlockedGearMask
    if (mergedMask == persisted.unlockedGearMask && persisted.lastEvaluatedDayIso == dayKey) {
        return persisted
    }
    val next = persisted.copy(
        unlockedGearMask = mergedMask,
        lastEvaluatedDayIso = dayKey,
        updatedEpochSec = System.currentTimeMillis() / 1000L,
    )
    store.saveTwinState(next)
    return next
}

private fun readNonTwinSidecarBlocking(
    context: Context,
    store: BiohackStore,
    dayKey: String,
    persisted: GooseTwinPersistedState,
    isToday: Boolean,
): LoadedTwinSidecar {
    val trial = try {
        store.activeTrial()?.let { rec ->
            val confounders = store.metabolicLog(dayKey)?.confounders.orEmpty()
            val activeDay = (rec.activeObservations.size + 1).coerceAtLeast(1)
            TwinTrialContext(
                trialId = rec.protocol.trialId,
                compoundName = rec.protocol.compound,
                state = rec.state,
                activeDayNumber = activeDay,
                loggedConfoundersToday = confounders,
            )
        }
    } catch (_: Throwable) {
        null
    }
    val falsifiedId = try {
        store.listEvidence().firstOrNull { it.isPreservedNegative }?.trialId
    } catch (_: Throwable) {
        null
    }
    val activeCaffeineNowMg = if (isToday) {
        evaluateActiveCaffeineNowMg(store = store, nowEpochSec = System.currentTimeMillis() / 1000L)
    } else {
        0.0
    }
    var unseenCoach = false
    var briefHeadline: String? = null
    if (shouldSurfaceTwinCoachCue(
            coachEnabled = NoopPrefs.coachEnabled(context),
            uiShown = CoachTodayPrefs.shown(context),
            bannerEnabled = CoachTodayPrefs.banner(context),
        )
    ) {
        try {
            CoreRead.open(context)
            unseenCoach = CoreCoach.unseen()
            val note = CoreCoach.notes(days = 1).firstOrNull()
            val stored = CoachBriefSettings.from(context).storedBrief
            briefHeadline = note?.headline?.trim()?.takeIf { it.isNotEmpty() }
                ?: stored?.takeIf { it.isNotBlank() }?.let { CoachBriefScheduler.oneLineSummary(it, 110) }
        } catch (_: Throwable) {
            unseenCoach = false
        }
    }
    return LoadedTwinSidecar(
        persisted = persisted,
        activeTrial = trial,
        latestFalsifiedTrialId = falsifiedId,
        hasUnseenCoachCue = unseenCoach,
        coachBriefHeadline = briefHeadline,
        caffeineActiveNowMg = activeCaffeineNowMg,
    )
}
