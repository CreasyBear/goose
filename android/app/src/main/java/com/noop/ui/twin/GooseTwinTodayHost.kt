package com.noop.ui.twin

import com.noop.domain.GooseSessionClocks
import com.noop.biohack.evaluateActiveCaffeineNowMg
import com.noop.data.CoreDay
import com.noop.data.CoreMetric
import com.noop.data.GooseStoreGateway

import com.noop.domain.GooseLogic
import com.noop.domain.RecoveryTier

import android.content.Context
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.coreUniformScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.biohack.BiohackStore
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.loadTwinState
import com.noop.biohack.saveTwinState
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
import com.noop.data.WorkoutRow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.ui.AppViewModel
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.recovery.GooseRestMode
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.PkFieldSeries
import com.noop.ui.today.Circadian36hWindow
import com.noop.ui.today.CircadianSleepStage
import com.noop.ui.today.GooseCalibrationStage
import com.noop.ui.today.GooseCalibrationStatus
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.ui.RecoveryUiState
import com.noop.ui.UnscoredRecoveryReason
import com.noop.ui.today.TodayCoreBase
import com.noop.ui.today.TodayCoreStream
import com.noop.ui.RegisterGooseLandscapeBlocker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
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

/** How often the readout under the dial may take a new live heart rate, so its digits never flicker. */
internal const val TWIN_READOUT_HR_SAMPLE_MS: Long = 5_000L

/** How long after the last measured sleep segment the wearer still counts as in their sleep window. */
internal const val TWIN_SLEEP_WINDOW_GRACE_SEC: Long = 600L

/** Milliseconds from [nowMs] to the next whole minute, so the Today clock turns over on the minute. */
internal fun millisUntilNextMinute(nowMs: Long): Long = (60_000L - Math.floorMod(nowMs, 60_000L)).coerceIn(1_000L, 60_000L)

/**
 * Today's wall clock in epoch seconds, re-read on every whole minute while [active] and the screen is started. The
 * dial's Now hand, the sync line and the twin all read this one value, so none of them is left showing the minute
 * the page was opened at.
 */
@Composable
internal fun rememberTodayClockEpochSec(
    active: Boolean = true,
    clockMs: () -> Long = GooseSessionClocks.current()::nowMs,
): Long {
    var epochSec by remember { mutableLongStateOf(clockMs() / 1000L) }
    val latestClock by rememberUpdatedState(clockMs)
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(active, lifecycleOwner) {
        if (!active) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                epochSec = latestClock() / 1000L
                delay(millisUntilNextMinute(latestClock()))
            }
        }
    }
    return epochSec
}

/**
 * True while the strap's own record says the wearer is asleep now: [nowEpochSec] falls inside a measured sleep
 * segment that is not `AWAKE`, or within [TWIN_SLEEP_WINDOW_GRACE_SEC] after the newest one. An unstaged night
 * counts, since it is still sleep; a planned bedtime never does.
 */
internal fun resolveTwinInSleepWindow(window: Circadian36hWindow?, nowEpochSec: Long): Boolean {
    val segments = window?.sleepSegments.orEmpty()
    if (segments.isEmpty()) return false
    val newestEnd = segments.maxOf { it.endEpochSec }
    if (nowEpochSec > newestEnd + TWIN_SLEEP_WINDOW_GRACE_SEC) return false
    return segments.any { segment ->
        segment.stage != CircadianSleepStage.AWAKE &&
            nowEpochSec >= segment.startEpochSec &&
            nowEpochSec <= segment.endEpochSec + TWIN_SLEEP_WINDOW_GRACE_SEC &&
            segment.endEpochSec == newestEnd
    }
}

/** Only a wrist event on the current link may say the strap is off the wrist; a dropped link says nothing. */
internal fun resolveTwinStrapOffWrist(connected: Boolean, wristThisLink: Boolean?): Boolean =
    connected && wristThisLink == false

/**
 * The line under the dial: a past day's own facts, the calibration state while Recovery is withheld, or the live
 * `SM-25` state in plain words. With no calibration to hand it is [fallback], else the live state.
 */
internal fun resolveLiveTwinReadout(
    calibration: GooseCalibrationStatus?,
    fallback: TwinStateReadout?,
    isToday: Boolean,
    planState: TwinStateId,
    signals: TwinStateReadout.Signals,
): TwinStateReadout = calibration?.twinReadout(isPastDay = !isToday, liveState = planState, signals = signals)
    ?: fallback
    ?: if (isToday) TwinStateReadout.live(planState, signals) else TwinStateReadout.pastDay(signals)

/**
 * The tier word set under the dial's Recovery figure, in the glossary's words.
 */
internal fun compactDialThroatLabel(recoveryState: RecoveryUiState): String = when (recoveryState) {
    is RecoveryUiState.Scored -> GooseGlossary.recoveryTierWord(recoveryState.score.roundToInt())
        ?.takeIf { recoveryState.tier != RecoveryTier.Calibrating } ?: "Calibrating"
    is RecoveryUiState.Unscored -> when (recoveryState.reason) {
        UnscoredRecoveryReason.OFF_WRIST -> "Off wrist"
        UnscoredRecoveryReason.MISSING_SLEEP -> "No sleep"
        UnscoredRecoveryReason.LOW_COVERAGE -> "Low coverage"
        else -> "No score"
    }
    is RecoveryUiState.Settling -> "Syncing"
    is RecoveryUiState.WarmingUp -> "Warming up"
    RecoveryUiState.Loading -> "Loading"
}

/**
 * Pure helper assembling [GooseTwinSignalSnapshot] strictly from already-loaded Today state
 * (`0` DB queries, `0` BLE reads, `0` network calls).
 */
internal fun assembleGooseTwinSignalSnapshot(
    selectedDate: LocalDate,
    matchedSnapshot: GooseTodaySnapshot?,
    day: CoreDay?,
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
    /** Zone 4's first beat from the core's zones, or null without zones. */
    z4ThresholdBpm: Int?,
    honkTapImpulseId: Long,
    monotonicElapsedMs: Long,
    wallEpochSec: Long,
    localMinuteOfDay: Int,
    /** Measured: the strap's record has the wearer asleep now ([resolveTwinInSleepWindow]). */
    inSleepWindow: Boolean = false,
    /** Measured: the strap reported off-wrist on the current link ([resolveTwinStrapOffWrist]). */
    strapOffWrist: Boolean = false,
    /** The day's baseline stage, so a twin with no score yet reads as calibrating instead of tierless. */
    calibrationStage: GooseCalibrationStage? = null,
): GooseTwinSignalSnapshot {
    val scoredWearStatus = when (recoveryState) {
        is RecoveryUiState.Scored -> TwinWearStatus.SCORED
        is RecoveryUiState.Settling -> TwinWearStatus.SETTLING
        is RecoveryUiState.WarmingUp -> TwinWearStatus.WARMING_UP
        is RecoveryUiState.Unscored -> when (recoveryState.reason) {
            UnscoredRecoveryReason.OFF_WRIST -> TwinWearStatus.OFF_WRIST
            else -> TwinWearStatus.UNSCORED_OTHER
        }
        RecoveryUiState.Loading -> TwinWearStatus.SETTLING
    }
    // The strap's own wrist event outranks anything inferred from last night's score.
    val wearStatus = if (strapOffWrist) TwinWearStatus.OFF_WRIST else scoredWearStatus
    val dialScore = (recoveryState as? RecoveryUiState.Scored)?.score
    val seeding = calibrationStage == GooseCalibrationStage.DAY0_EMPTY || calibrationStage == GooseCalibrationStage.SEEDING
    val tier = (recoveryState as? RecoveryUiState.Scored)?.tier?.let {
        when (it) {
            RecoveryTier.High -> TwinRecoveryTier.HIGH
            RecoveryTier.Medium -> TwinRecoveryTier.MEDIUM
            RecoveryTier.Low -> TwinRecoveryTier.LOW
            RecoveryTier.Calibrating -> TwinRecoveryTier.CALIBRATING
        }
    } ?: TwinRecoveryTier.CALIBRATING.takeIf { seeding }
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
        inSleepWindow = inSleepWindow,
        wearStatus = wearStatus,
        chargePct = dialScore,
        recoveryTier = tier,
        hrvRmssdMs = day?.hrv,
        hrvBaseline7dMs = matchedSnapshot?.typedBaselines?.hrvRmssdMs?.value,
        restingHrBpm = day?.restingHr,
        rhrBaseline7dBpm = matchedSnapshot?.typedBaselines?.restingHrBpm?.value,
        sleepPerfPct = day?.rest,
        sleepMinutes = day?.sleepMinutes,
        dayStrain = GooseLogic.effortToWhoopStrain(day?.effort),
        feverFlagged = feverFlagged,
        liveBpm = liveBpm,
        z4ThresholdBpm = z4ThresholdBpm,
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
        strain = GooseLogic.resolveSessionStrain21(this),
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
 * Isolated leaf host inside `TodayHeroSection` (`0` new locals in `TodayScreen`).
 * When `NoopPrefs.KEY_GOOSE_TWIN_ENABLED == false`, passes an empty borderless center slot to
 * [dialHost] with `0` atlas decode, `0` IO, and `0` tickers; defaults ON (`true`).
 */
@Composable
internal fun TodayHeroTwinHost(
    viewModel: AppViewModel,
    listState: LazyListState,
    selectedDate: LocalDate,
    matchedSnapshot: GooseTodaySnapshot?,
    day: CoreDay?,
    recoveryState: RecoveryUiState,
    @Suppress("UNUSED_PARAMETER") recoveryTierLabel: String,
    /** The night the app already holds, shown in the dial while the new one is processed; null when there is none. */
    dayWorkouts: List<WorkoutRow>,
    isToday: Boolean,
    symbioteCoachOpen: Boolean,
    onToggleSymbioteCoach: () -> Unit,
    onCloseSymbioteCoach: () -> Unit,
    onOpenRecovery: () -> Unit,
    fieldSeries: PkFieldSeries? = null,
    fieldFocus: FieldFocusState = FieldFocusState(),
    onOpenPondModal: (() -> Unit)? = null,
    /** Today's ticking wall clock ([rememberTodayClockEpochSec]); the twin re-reads its signals when the minute turns. */
    nowEpochSec: Long = GooseSessionClocks.current().nowSec(),
    /** Where the page sets the twin's one-line readout, directly under the dial. */
    readoutSlot: @Composable (TwinStateReadout) -> Unit = { TwinReadoutLine(it) },
    /**
     * Lets the page place the borderless centered goose and what goes with it. [quip] is the goose's honk line
     * while there is one, so the page can show it where it already has a line instead of making room. When
     * [externalHeadline] is true, the page renders the Recovery numeral and tier word outside the aperture. [extras]
     * is what the page draws for the twin when [pagePlacesWhisperAndCoach] is true, else [TwinPageExtras.None].
     */
    dialHost: @Composable (dial: @Composable () -> Unit, quip: String?, externalHeadline: Boolean, extras: TwinPageExtras) -> Unit = { dial, _, _, _ -> dial() },
    /**
     * True when the page draws the twin's whisper and its coach toggle itself (from [dialHost]'s `extras`): the twin
     * then times the whisper without drawing its foot line, and draws no coach toggle. False draws both as always.
     */
    pagePlacesWhisperAndCoach: Boolean = false,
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

    val readinessNote = when {
        matchedSnapshot == null -> ""
        recoveryState is RecoveryUiState.Settling -> "${GooseGlossary.RECOVERY} after sleep is processed"
        // A scored day already shows its tier on the dial and its strain target beside the meters; only the no-score hint is left.
        else -> if (day?.charge == null) {
            val hasBaseline = matchedSnapshot.baselines.isNotEmpty() || matchedSnapshot.yesterdayCharge != null
            GooseLogic.calmReadinessNote(day, hasBaseline = hasBaseline)
        } else ""
    }

    if (!twinEnabled) {
        dialHost({ Box(Modifier.size(TWIN_PORTHOLE_DIAMETER_DP.dp)) }, null, true, TwinPageExtras.None)
        // With the goose hidden the line still states the day: the snapshot's own readout, no live state machine.
        readoutSlot(
            resolveLiveTwinReadout(
                calibration = null,
                fallback = matchedSnapshot?.twinReadout,
                isToday = isToday,
                planState = TwinStateId.IDLE_PERCH,
                signals = TwinStateReadout.Signals(restingHrBpm = day?.restingHr, sleepMinutes = day?.sleepMinutes),
            ),
        )
        TodayReadinessSlot(readinessNote)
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
        fieldSeries = fieldSeries,
        fieldFocus = fieldFocus,
        onOpenPondModal = onOpenPondModal,
        nowEpochSec = nowEpochSec,
        readoutSlot = readoutSlot,
        dialHost = dialHost,
        pagePlacesWhisperAndCoach = pagePlacesWhisperAndCoach,
    )
}

@Composable
internal fun GoosePocketPondHost(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    onOpenRecovery: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sampleActive = com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)
    val initialMono1Bit = remember(context) { NoopPrefs.gooseTwinMono1Bit(context) }
    val prefMono1Bit by remember(context) {
        NoopPrefs.gooseTwinMono1BitFlow(context)
    }.collectAsStateWithLifecycle(initialValue = initialMono1Bit)
    var sampleMono1Bit by rememberSaveable(sampleActive) { mutableStateOf(initialMono1Bit) }
    val monoLeica1Bit = if (sampleActive) sampleMono1Bit else prefMono1Bit
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val activeWorkout by viewModel.activeWorkout.collectAsStateWithLifecycle()
    val zone = GooseSessionClocks.current().zone
    val dayKey = selectedDate.toString()
    val isToday = selectedDate == com.noop.biohack.logicalDayNow(zone)
    val dayMetric = remember(days, dayKey) { days.firstOrNull { it.day == dayKey } }
    val day = remember(dayMetric) {
        dayMetric?.let { m ->
            CoreDay(
                day = m.day,
                charge = m.recovery,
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
                spo2 = m.spo2Pct,
                skinTempDev = m.skinTempDevC,
                steps = m.steps,
            )
        }
    }
    val dayWorkouts = remember(workouts, selectedDate, zone) {
        workouts.filter { com.noop.biohack.logicalDay(Instant.ofEpochSecond(it.startTs).atZone(zone)) == selectedDate }
    }
    val tempUnit = remember(context) { com.noop.prefs.UnitPrefs.temperature(context) }
    val recoveryState = remember(day, tempUnit) {
        com.noop.ui.RecoveryStateReducer.reduce(loading = false, day = day, drivers = null, provenance = null, temp = tempUnit)
    }
    var sidecar by remember(selectedDate) { mutableStateOf(LoadedTwinSidecar()) }
    LaunchedEffect(dayKey, dayWorkouts.size, day?.charge, isToday) {
        sidecar = GooseStoreGateway.withBiohackStore(context, "the goose") { store ->
            loadAndSyncTwinSidecarIo(
                context = context,
                store = store,
                dayKey = dayKey,
                day = day,
                dialScore = day?.charge,
                dayWorkouts = dayWorkouts,
                isToday = isToday,
                todayCore = null,
            )
        }.orNull() ?: LoadedTwinSidecar()
    }
    val restModeActive = remember(context, isToday, sampleActive) {
        if (!isToday || sampleActive) false
        else GooseRestMode(NoopPrefs.of(context)).read()?.active(GooseSessionClocks.current().nowMs()) == true
    }
    val nowEpochSec = rememberTodayClockEpochSec(active = isToday)
    val localTime = Instant.ofEpochSecond(nowEpochSec).atZone(zone).toLocalTime()
    val snapshot = assembleGooseTwinSignalSnapshot(
        selectedDate = selectedDate,
        matchedSnapshot = null,
        day = day,
        recoveryState = recoveryState,
        dayWorkouts = dayWorkouts,
        liveBpm = null,
        activeWorkoutSportName = if (isToday) activeWorkout?.sport?.name else null,
        activeWorkoutZone = if (isToday) activeWorkout?.targetZone else null,
        restModeActive = restModeActive,
        persisted = sidecar.persisted,
        activeTrial = sidecar.activeTrial,
        latestFalsifiedTrialId = sidecar.latestFalsifiedTrialId,
        hasUnseenCoachCue = sidecar.hasUnseenCoachCue,
        caffeineActiveNowMg = sidecar.caffeineActiveNowMg,
        plannedBedtimeMinutes = NoopPrefs.caffeineBedtimeMinutes(context),
        habitualMidsleepMinutes = NoopPrefs.habitualMidsleepMinutes(context),
        z4ThresholdBpm = rememberCoreZone4Bpm(isToday, activeWorkout?.startMs, day?.restingHr),
        honkTapImpulseId = 0L,
        monotonicElapsedMs = SystemClock.elapsedRealtime(),
        wallEpochSec = nowEpochSec,
        localMinuteOfDay = localTime.hour * 60 + localTime.minute,
        inSleepWindow = false,
        strapOffWrist = false,
        calibrationStage = null,
    )
    val machineHolder = remember { TwinMachineHolder() }
    val plan = remember(snapshot) { machineHolder.advance(snapshot).plan }
    val tokens = GooseTheme.tokens
    GoosePondWorldModalHost(
        viewModel = viewModel,
        selectedDate = selectedDate,
        snapshot = snapshot,
        plan = plan,
        vaultSeedHex = sidecar.persisted.vaultSeedHex,
        monoLeica1Bit = monoLeica1Bit,
        activeRimColor = tokens.coreFocus,
        onToggleMono1Bit = {
            if (sampleActive) sampleMono1Bit = !sampleMono1Bit else NoopPrefs.setGooseTwinMono1Bit(context, !monoLeica1Bit)
        },
        onOpenRecovery = onOpenRecovery,
        onOpenSymbioteSlab = {},
        onDismiss = onDismiss,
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
    /** Where zone 4 starts, or null without zones: then no heart rate counts as a sprint. */
    z4Bpm: Int?,
): Int? {
    if (!isToday || heartRate == null) return null
    if (hasActiveWorkout || (z4Bpm != null && heartRate >= z4Bpm - 5)) return heartRate
    return if (!isScored) TWIN_OPTICAL_LOCK_SENTINEL_BPM else null
}

/**
 * Zone 4's first beat from the core's zones: the running workout's, else today's. Null when the core gives no zones, off
 * today and for sample data: the goose then makes no zone judgement, and nothing stands in for the limit.
 */
@Composable
private fun rememberCoreZone4Bpm(isToday: Boolean, workoutStartMs: Long?, restingHr: Int?): Int? {
    val context = LocalContext.current
    val sample = com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)
    // The zones move with the maximum and the resting heart rate, so a change of either asks again.
    val resolvedHrMax by ProfileStore.resolvedHrMax.collectAsStateWithLifecycle()
    var z4 by remember(isToday, sample) { mutableStateOf<Int?>(null) }
    LaunchedEffect(isToday, sample, workoutStartMs, restingHr, resolvedHrMax) {
        z4 = if (!isToday || sample) null else {
            val zones = if (workoutStartMs != null) {
                com.noop.data.TrendsAndPhysiologyStore.readWorkoutZones(context, workoutStartMs / 1000L)
            } else {
                com.noop.data.TrendsAndPhysiologyStore.readHeartZones(context, com.noop.biohack.logicalDayNow(GooseSessionClocks.current().zone))
            }
            zones?.zones?.firstOrNull { it.number == 4 }?.firstBpm
        }
    }
    return z4
}

@Composable
private fun ActiveGooseTwinHero(
    viewModel: AppViewModel,
    listState: LazyListState,
    selectedDate: LocalDate,
    matchedSnapshot: GooseTodaySnapshot?,
    day: CoreDay?,
    recoveryState: RecoveryUiState,
    dayWorkouts: List<WorkoutRow>,
    isToday: Boolean,
    readinessNote: String,
    symbioteCoachOpen: Boolean,
    onToggleSymbioteCoach: () -> Unit,
    onCloseSymbioteCoach: () -> Unit,
    onOpenRecovery: () -> Unit,
    fieldSeries: PkFieldSeries?,
    fieldFocus: FieldFocusState,
    onOpenPondModal: (() -> Unit)? = null,
    nowEpochSec: Long,
    readoutSlot: @Composable (TwinStateReadout) -> Unit,
    dialHost: @Composable (dial: @Composable () -> Unit, quip: String?, externalHeadline: Boolean, extras: TwinPageExtras) -> Unit = { dial, _, _, _ -> dial() },
    pagePlacesWhisperAndCoach: Boolean = false,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val sampleActive = com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)
    val initialMono1Bit = remember(context) { NoopPrefs.gooseTwinMono1Bit(context) }
    val prefMono1Bit by remember(context) {
        NoopPrefs.gooseTwinMono1BitFlow(context)
    }.collectAsStateWithLifecycle(initialValue = initialMono1Bit)
    var sampleMono1Bit by rememberSaveable(sampleActive) { mutableStateOf(initialMono1Bit) }
    val monoLeica1Bit = if (sampleActive) sampleMono1Bit else prefMono1Bit
    val activeWorkout by viewModel.activeWorkout.collectAsStateWithLifecycle()
    val z4Bpm = rememberCoreZone4Bpm(isToday, activeWorkout?.startMs, day?.restingHr)
    val isScored = recoveryState is RecoveryUiState.Scored
    val hasActiveWorkout = activeWorkout != null
    val relevantLiveBpm by remember(viewModel, z4Bpm, isToday, isScored, hasActiveWorkout) {
        viewModel.liveBpm.map { bpm ->
            filterRelevantTwinLiveBpm(
                heartRate = bpm,
                isToday = isToday,
                isScored = isScored,
                hasActiveWorkout = hasActiveWorkout,
                z4Bpm = z4Bpm,
            )
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    val strapOffWrist by remember(viewModel, isToday) {
        viewModel.live.map { st -> isToday && resolveTwinStrapOffWrist(st.connected, st.wristThisLink) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val calibration = matchedSnapshot?.calibrationStatus
    // Minute resolution is all the state machine reads from the clock, so the twin re-evaluates once a minute.
    val clockMinute = nowEpochSec / 60L
    val inSleepWindow = remember(matchedSnapshot?.circadian36h, clockMinute, isToday, fieldFocus.active) {
        (isToday || fieldFocus.active) && resolveTwinInSleepWindow(matchedSnapshot?.circadian36h, nowEpochSec)
    }

    var sidecar by remember(selectedDate) { mutableStateOf(LoadedTwinSidecar()) }
    var honkSeq by remember { mutableIntStateOf(0) }
    var honkSettleTick by remember { mutableIntStateOf(0) }
    var relockSettleTick by remember { mutableIntStateOf(0) }
    var honkBurstActive by remember { mutableStateOf(false) }
    var pondWorldOpen by remember { mutableStateOf(false) }
    var activeQuip by remember { mutableStateOf<TwinQuip?>(null) }
    var activeComboWhisper by remember { mutableStateOf<String?>(null) }
    var comboWhisperSeq by remember { mutableIntStateOf(0) }
    val machineHolder = remember { TwinMachineHolder() }

    val dayKey = selectedDate.toString()
    val dialScore = (recoveryState as? RecoveryUiState.Scored)?.score
    val pkCount = matchedSnapshot?.todayPkActivities?.size ?: 0

    val todayCore = matchedSnapshot?.todayCore
    LaunchedEffect(dayKey, dayWorkouts.size, dialScore, pkCount, isToday, todayCore?.archive) {
        val loaded = GooseStoreGateway.withBiohackStore(context) { store ->
            loadAndSyncTwinSidecarIo(
                context = context,
                store = store,
                dayKey = dayKey,
                day = day,
                dialScore = dialScore,
                dayWorkouts = dayWorkouts,
                isToday = isToday,
                todayCore = todayCore,
            )
        }
        sidecar = loaded.orNull() ?: LoadedTwinSidecar()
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

    LaunchedEffect(comboWhisperSeq) {
        if (comboWhisperSeq > 0) {
            delay(COMBO_WHISPER_DURATION_MS)
            activeComboWhisper = null
        }
    }

    val restModeActive = remember(context, isToday, dayKey) {
        if (!isToday) false
        else GooseRestMode(NoopPrefs.of(context)).read()?.active(GooseSessionClocks.current().nowMs()) == true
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
        z4Bpm,
        restModeActive,
        sidecar,
        honkSeq,
        honkSettleTick,
        relockSettleTick,
        clockMinute,
        inSleepWindow,
        strapOffWrist,
        fieldFocus,
        nowEpochSec,
    ) {
        val nowWallSec = if (fieldFocus.active || !isToday) nowEpochSec else maxOf(nowEpochSec, GooseSessionClocks.current().nowSec())
        val localTime = Instant.ofEpochSecond(nowWallSec).atZone(GooseSessionClocks.current().zone).toLocalTime()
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
            inSleepWindow = inSleepWindow,
            strapOffWrist = strapOffWrist,
            calibrationStage = calibration?.stage,
        )
    }
    val step = remember(snapshot) { machineHolder.advance(snapshot) }
    val plan = step.plan
    val tokens = GooseTheme.tokens
    val liveVisual = remember(
        snapshot,
        fieldSeries,
        fieldFocus,
        tokens,
        plan,
    ) {
        resolveTwinLiveVisualState(
            snapshot = snapshot,
            fieldSeries = fieldSeries,
            fieldFocus = fieldFocus,
            tokens = tokens,
            plan = plan,
        )
    }
    val effectivePlan = remember(plan, liveVisual, honkBurstActive) {
        applyLiveVisualToPlan(plan, liveVisual, honkBurstActive)
    }
    val activeRimColor = liveVisual.rimColor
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
    val showCoachBubble = sidecar.hasUnseenCoachCue || effectivePlan.hasConfounderStack || symbioteCoachOpen
    // The whisper the aperture reports when the page draws it (text, isCombo); null while none shows.
    var pageWhisper by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val reportPageWhisper: (String?, Boolean) -> Unit = remember {
        { text, isCombo -> pageWhisper = text?.takeIf { it.isNotBlank() }?.let { it to isCombo } }
    }
    val pageExtras = if (!pagePlacesWhisperAndCoach) TwinPageExtras.None else TwinPageExtras(
        whisper = pageWhisper?.first,
        whisperIsCombo = pageWhisper?.second == true,
        coach = if (showCoachBubble) TwinPageCoach(symbioteCoachOpen, effectivePlan.hasConfounderStack, onToggleSymbioteCoach) else null,
    )
    val gazeOffset = remember(fieldFocus, fieldSeries) {
        resolveTwinFocusGaze(fieldFocus = fieldFocus, fieldSeries = fieldSeries)
    }

    dialHost({ GooseTwinDialOverlay(
        plan = effectivePlan,
        rimColor = activeRimColor,
        monoLeica1Bit = monoLeica1Bit,
        honkSeq = honkSeq,
        honkBurstActive = honkBurstActive,
        isModalOccluded = pondWorldOpen,
        showCoachBubble = showCoachBubble && !pagePlacesWhisperAndCoach,
        symbioteCoachOpen = symbioteCoachOpen,
        listState = listState,
        onOpenRecovery = onOpenRecovery,
        onToggleSymbioteCoach = onToggleSymbioteCoach,
        onOpenPond = {
            GoosePiezoSynth.play(context = context, patch = GoosePiezoPatch.UNLOCK_CHIRP, view = view)
            if (onOpenPondModal != null) onOpenPondModal() else pondWorldOpen = true
        },
        onHonkTap = {
            val nextSeq = honkSeq + 1
            val freshWallSec = GooseSessionClocks.current().nowSec()
            val freshLocal = Instant.ofEpochSecond(freshWallSec).atZone(GooseSessionClocks.current().zone).toLocalTime()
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
            activeComboWhisper = null
            GoosePiezoSynth.playCue(context = context, cueId = outcome.cue, view = view)
            activeQuip = outcome.quip
        },
        gazeOffset = gazeOffset,
        onPetRub = {
            GoosePiezoSynth.play(context = context, patch = GoosePiezoPatch.HAPPY_COO, view = view)
        },
        onComboTap = {
            GoosePiezoSynth.play(context = context, patch = GoosePiezoPatch.UNLOCK_CHIRP, view = view)
            activeQuip = null
            activeComboWhisper = compileDeadpanComboWhisper(
                snapshot = snapshot,
                plan = effectivePlan,
                fieldFocus = fieldFocus,
            )
            comboWhisperSeq++
        },
        comboWhisperText = activeComboWhisper,
        showsWhisperLine = !pagePlacesWhisperAndCoach,
        onWhisper = reportPageWhisper.takeIf { pagePlacesWhisperAndCoach },
    ) }, activeQuip?.text, true, pageExtras)

    if (pondWorldOpen && onOpenPondModal == null) {
        RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
        GoosePondWorldModalHost(
            viewModel = viewModel,
            selectedDate = selectedDate,
            snapshot = snapshot,
            plan = effectivePlan,
            vaultSeedHex = sidecar.persisted.vaultSeedHex,
            monoLeica1Bit = monoLeica1Bit,
            activeRimColor = activeRimColor,
            onToggleMono1Bit = {
                if (sampleActive) {
                    sampleMono1Bit = !sampleMono1Bit
                } else {
                    NoopPrefs.setGooseTwinMono1Bit(context, !monoLeica1Bit)
                }
            },
            onOpenRecovery = onOpenRecovery,
            onOpenSymbioteSlab = {
                if (!symbioteCoachOpen) onToggleSymbioteCoach()
            },
            onDismiss = { pondWorldOpen = false },
        )
    }

    LiveTwinReadout(
        viewModel = viewModel,
        isToday = isToday,
        calibration = calibration,
        fallback = matchedSnapshot?.twinReadout,
        planState = effectivePlan.state,
        snapshot = snapshot,
        readoutSlot = readoutSlot,
    )

    TodayReadinessSlot(readinessNote)

    AnimatedVisibility(visible = symbioteCoachOpen) {
        Column {
            Spacer(Modifier.height(GooseSpacing.S12))
            GooseSymbioteCoach(
                dayKey = dayKey,
                plan = effectivePlan,
                quip = activeQuip ?: GooseQuipCompiler.compile(snapshot, effectivePlan),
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
                onDismiss = onCloseSymbioteCoach,
            )
        }
    }
}

/**
 * Borderless unclipped overlay shell hosting the centered 168.dp Silly Goose monolith and the
 * unpilled `[···]` Coach toggle without any outer ring or container chrome.
 */
@Composable
private fun GooseTwinDialOverlay(
    plan: TwinRenderPlan,
    rimColor: Color,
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
    gazeOffset: IntOffset = IntOffset.Zero,
    onPetRub: (() -> Unit)? = null,
    onComboTap: (() -> Unit)? = null,
    comboWhisperText: String? = null,
    showsWhisperLine: Boolean = true,
    onWhisper: ((text: String?, isCombo: Boolean) -> Unit)? = null,
) {
    BoxWithConstraints(
        contentAlignment = Alignment.Center,
    ) {
        val avail = minOf(maxWidth, maxHeight)
        val targetSide = if (avail.isSpecified && avail < TWIN_DIAL_OUTER_DP.dp) avail else TWIN_DIAL_OUTER_DP.dp
        val scale = (targetSide / TWIN_DIAL_OUTER_DP.dp).coerceIn(0.45f, 1f)
        Box(
            modifier = Modifier.size(targetSide),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .requiredSize(TWIN_DIAL_OUTER_DP.dp)
                    .coreUniformScale(scale),
                contentAlignment = Alignment.Center,
            ) {
                GooseTwinDialAperture(
                    plan = plan,
                    kicker = "",
                    valueText = "",
                    compactTierText = "",
                    monoLeica1Bit = monoLeica1Bit,
                    honkSeq = honkSeq,
                    honkBurstActive = honkBurstActive,
                    listState = listState,
                    onHonkTap = onHonkTap,
                    onScoreTap = onOpenRecovery,
                    isModalOccluded = isModalOccluded,
                    onOpenPond = onOpenPond,
                    rimColor = rimColor,
                    gazeOffset = gazeOffset,
                    onPetRub = onPetRub,
                    onComboTap = onComboTap,
                    comboWhisperText = comboWhisperText,
                    showsWhisperLine = showsWhisperLine,
                    onWhisper = onWhisper,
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
}

/**
 * The readout with its live heart rate. The rate is sampled here, in a leaf of its own, so a beat-by-beat stream
 * redraws one line of text every [TWIN_READOUT_HR_SAMPLE_MS] and never the twin above it.
 */
@OptIn(FlowPreview::class)
@Composable
private fun LiveTwinReadout(
    viewModel: AppViewModel,
    isToday: Boolean,
    calibration: GooseCalibrationStatus?,
    fallback: TwinStateReadout?,
    planState: TwinStateId,
    snapshot: GooseTwinSignalSnapshot,
    readoutSlot: @Composable (TwinStateReadout) -> Unit,
) {
    val sampledBpm by remember(viewModel, isToday) {
        viewModel.liveBpm.map { bpm -> bpm.takeIf { isToday } }.distinctUntilChanged().sample(TWIN_READOUT_HR_SAMPLE_MS)
    }.collectAsStateWithLifecycle(initialValue = null)
    val readout = remember(calibration, fallback, isToday, planState, snapshot, sampledBpm) {
        val base = TwinStateReadout.Signals(snapshot)
        resolveLiveTwinReadout(
            calibration = calibration,
            fallback = fallback,
            isToday = isToday,
            planState = planState,
            // The state machine's own rate is zone-bucketed (and may be the optical-lock sentinel); the line reads the real one.
            signals = base.copy(heartRateBpm = sampledBpm ?: base.heartRateBpm),
        )
    }
    readoutSlot(readout)
}

/** The twin's one-line readout under the dial: one calm sentence, with the same facts in full for TalkBack. */
@Composable
internal fun TwinReadoutLine(readout: TwinStateReadout, modifier: Modifier = Modifier) {
    Text(
        text = readout.text,
        style = GooseType.Body.copy(color = GooseTheme.tokens.contentPrimary, fontFeatureSettings = "tnum"),
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = GooseSpacing.PageEdge)
            .testTag(TWIN_READOUT_TAG)
            .semantics { contentDescription = readout.accessibilityLabel },
    )
}

internal const val TWIN_READOUT_TAG: String = "twin-state-readout"

internal fun dispatchPondPortalNavigation(
    portal: QuipPortal,
    onDismissPond: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenSymbioteSlab: () -> Unit,
) {
    onDismissPond()
    when (portal) {
        QuipPortal.NONE -> Unit
        QuipPortal.RECOVERY_DETAIL -> onOpenRecovery()
        QuipPortal.PRIVATE_COACH -> Unit
        QuipPortal.FLAG_TRIAL_CONFOUNDER -> onOpenSymbioteSlab()
        QuipPortal.SLEEP_DETAIL,
        QuipPortal.STRAIN_DETAIL,
        QuipPortal.PK_BODY_LOAD,
        QuipPortal.FOOD_ENERGY,
        QuipPortal.NOF1_LAB,
        QuipPortal.SAILING_TELEMETRY,
        -> TwinPortalNavBus.request(if (portal == QuipPortal.SAILING_TELEMETRY) QuipPortal.NOF1_LAB else portal)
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
    activeRimColor: Color,
    onToggleMono1Bit: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenSymbioteSlab: () -> Unit,
    onDismiss: () -> Unit,
) {
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()

    GoosePondWorldOverlay(
        selectedDate = selectedDate,
        snapshot = snapshot,
        plan = plan,
        vaultSeedHex = vaultSeedHex,
        workouts = workouts,
        monoLeica1Bit = monoLeica1Bit,
        onToggleMono1Bit = onToggleMono1Bit,
        onNavigatePortal = { portal ->
            dispatchPondPortalNavigation(
                portal = portal,
                onDismissPond = onDismiss,
                onOpenRecovery = onOpenRecovery,
                onOpenSymbioteSlab = onOpenSymbioteSlab,
            )
        },
        onDismiss = onDismiss,
        bioluminescentColor = activeRimColor,
    )
}

/**
 * The line under the dial for a day with no score to explain. Accessibility-safe `heightIn(min = 40.dp)` so it never
 * clips at a large font scale, and drawn only when there is something to say: an empty slot is a gap with nothing in it.
 */
@Composable
internal fun TodayReadinessSlot(readinessNote: String) {
    if (readinessNote.isEmpty()) return
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = readinessNote,
            style = GooseType.Body.copy(color = GooseTheme.tokens.contentSecondary),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private suspend fun loadAndSyncTwinSidecarIo(
    context: Context,
    store: BiohackStore,
    dayKey: String,
    day: CoreDay?,
    dialScore: Double?,
    dayWorkouts: List<WorkoutRow>,
    isToday: Boolean,
    todayCore: TodayCoreBase?,
): LoadedTwinSidecar {
    val persisted = store.loadTwinState() ?: GooseTwinPersistedState()
    val updatedPersisted = evaluateAndPersistTodayGear(
        store = store,
        persisted = persisted,
        dayKey = dayKey,
        day = day,
        dialScore = dialScore,
        dayWorkouts = dayWorkouts,
        todayCore = todayCore,
    )
    return withContext(Dispatchers.IO) {
        readNonTwinSidecarBlocking(context, store, dayKey, updatedPersisted, isToday)
    }
}

/** Today's one twin-ledger row: what the twin host evaluates, and (without workouts) what Today sends Swift. */
internal fun todayTwinGearRecord(dayKey: String, day: CoreDay?, dialScore: Double?, dayWorkouts: List<WorkoutRow>) =
    ArchiveDayRecord(
        civilDateIso = dayKey,
        wristValid = dialScore != null || day != null,
        chargePct = dialScore,
        hrvRmssdMs = day?.hrv,
        restingHrBpm = day?.restingHr,
        sleepMinutes = day?.sleepMinutes,
        dayStrain = GooseLogic.effortToWhoopStrain(day?.effort) ?: 0.0,
        workouts = dayWorkouts.map { it.toArchiveWorkoutInput() },
    )

private suspend fun evaluateAndPersistTodayGear(
    store: BiohackStore,
    persisted: GooseTwinPersistedState,
    dayKey: String,
    day: CoreDay?,
    dialScore: Double?,
    dayWorkouts: List<WorkoutRow>,
    todayCore: TodayCoreBase?,
): GooseTwinPersistedState {
    val dayMask = TodayCoreStream.todayGearMask(todayTwinGearRecord(dayKey, day, dialScore, dayWorkouts), todayCore)
    val mergedMask = persisted.unlockedGearMask or dayMask
    if (mergedMask == persisted.unlockedGearMask && persisted.lastEvaluatedDayIso == dayKey) {
        return persisted
    }
    val next = persisted.copy(
        unlockedGearMask = mergedMask,
        lastEvaluatedDayIso = dayKey,
        updatedEpochSec = GooseSessionClocks.current().nowSec(),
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
        evaluateActiveCaffeineNowMg(store = store, nowEpochSec = GooseSessionClocks.current().nowSec())
    } else {
        0.0
    }
    return LoadedTwinSidecar(
        persisted = persisted,
        activeTrial = trial,
        latestFalsifiedTrialId = falsifiedId,
        hasUnseenCoachCue = false,
        coachBriefHeadline = null,
        caffeineActiveNowMg = activeCaffeineNowMg,
    )
}
