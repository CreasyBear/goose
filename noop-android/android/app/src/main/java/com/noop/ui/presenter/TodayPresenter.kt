package com.noop.ui.presenter

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.CrashCapture
import com.noop.biohack.BiologicalDayWindow
import com.noop.domain.logicalDay
import com.noop.ble.BackgroundHealth
import com.noop.concierge.ConciergeNavTarget
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.core.takesSite
import com.noop.data.CoreDay
import com.noop.data.GooseScreenSnapshotCache
import com.noop.data.InventoryLotDto
import com.noop.data.WorkoutRow
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseSessionClocks
import com.noop.domain.StressNudgeCenter
import com.noop.domain.WorkoutEditing
import com.noop.prefs.BiofeedbackPrefs
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.LocalGooseLandscapeFullScreenActive
import com.noop.ui.RecoveryUiState
import com.noop.ui.StrapStatusChrome
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.device.exitGooseSafeMode
import com.noop.ui.device.openOsReadinessFix
import com.noop.ui.capture.FoodCaptureEntryMode
import com.noop.ui.recovery.GooseDeviationRadarMath
import com.noop.ui.recovery.rememberTodayDeviationRadarModel
import com.noop.ui.today.GooseDueChoices
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.ui.today.TodayCoreStream
import com.noop.ui.today.TodayDueLayout
import com.noop.ui.today.TodayRead
import com.noop.ui.today.TodayReads
import com.noop.ui.today.TodayTimeStreamEngine
import com.noop.ui.today.TodayTimeStreamProjection
import com.noop.ui.today.rememberTodaySnapshot
import com.noop.ui.today.rememberTodayZone
import com.noop.ui.today.resolveMatchedTodaySnapshot
import com.noop.ui.today.resolveTodayHeroRecoveryState
import com.noop.ui.today.todayIoDispatcher
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.twin.rememberTodayClockEpochSec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** What Today is drawn from. The page puts it in its slots, `TodayScreen.kt`. */
@Immutable
internal data class TodayUiModel(
    val selectedDate: LocalDate,
    val today: LocalDate,
    val isSample: Boolean,
    val zone: ZoneId,
    /** The present, also on a past day. It moves on each minute. */
    val nowEpochSec: Long,
    /** The day as it was read. Null while it loads. */
    val snapshot: GooseTodaySnapshot?,
    val day: CoreDay?,
    val recoveryState: RecoveryUiState,
    val dayWorkouts: List<WorkoutRow>,
    /** How many days have a stored row. */
    val daysCount: Int,
    val reads: TodayReads = TodayReads(),
    /** Every vial as the core counts it, for the name of one that has expired. */
    val lots: List<InventoryLotDto> = emptyList(),
    val vitalsModel: GooseDeviationRadarMath.DeviationRadarUiModel,
    val strapChrome: StrapStatusChrome,
    val hasPairedStrap: Boolean = false,
    val batteryRestricted: Boolean = false,
    val safeModeActive: Boolean = false,
    val activeWorkoutSportName: String? = null,
    val stressNudge: StressNudgeCenter.Nudge? = null,
    val stressCheckInEnabled: Boolean = false,
    val conciergeComposerEnabled: Boolean = false,
    val conciergeDisabledReason: String? = null,
    val symbioteCoachOpen: Boolean = false,
    val isLandscapeFullScreen: Boolean = false,
    /** The day's levels as the goose looks at them. */
    val activeProjection: TodayTimeStreamProjection? = null,
) {
    val isToday: Boolean get() = !selectedDate.isBefore(today)
}

internal sealed interface TodayEvent {
    data object OpenSleep : TodayEvent
    data object OpenRecovery : TodayEvent
    data object OpenStrain : TodayEvent
    data object OpenHrvHistory : TodayEvent
    data object OpenTimeline36h : TodayEvent
    data object ChooseDate : TodayEvent
    data class SelectDay(val date: LocalDate) : TodayEvent
    data object OpenPond : TodayEvent
    data object OpenBehaviours : TodayEvent
    data object OpenHealthMonitor : TodayEvent

    /** The sleep planner, where a bedtime is set. */
    data object OpenBedtime : TodayEvent
    data object OpenLiveWorkout : TodayEvent
    data object OpenStrapHub : TodayEvent
    data object OpenPairing : TodayEvent
    data object OpenDataSources : TodayEvent
    data object OpenFoodEnergy : TodayEvent
    data object OpenStress : TodayEvent
    data object OpenDoses : TodayEvent
    /** The list of the schedules, as the row "Schedule" of Journal opens it. */
    data object OpenSchedule : TodayEvent
    data class OpenDoseDetail(val doseId: String) : TodayEvent
    data class OpenCompound(val compoundId: String) : TodayEvent
    /** A due dose on the Log sheet, where its site, its amount and its time can be set. */
    data class LogDose(val compoundId: String) : TodayEvent
    data object OpenBreathe : TodayEvent
    data class OpenConciergeNav(val target: ConciergeNavTarget) : TodayEvent
    data class OpenFoodCapture(val mode: FoodCaptureEntryMode = FoodCaptureEntryMode.Main) : TodayEvent
    data object ToggleSymbioteCoach : TodayEvent
    data object CloseSymbioteCoach : TodayEvent
    /** Reads the day again. */
    data object TryAgain : TodayEvent
    data object ExitSafeMode : TodayEvent
    data object OpenLocalBackup : TodayEvent
    data object SyncNow : TodayEvent
    data object AllowBackground : TodayEvent
    data object DismissStressNudge : TodayEvent
    data object NoteLocalMutation : TodayEvent
}

@Stable
internal class TodayStore(context: Context) {
    var symbioteCoachOpen by mutableStateOf(false)
    var safeModeActive by mutableStateOf(CrashCapture.isSafeMode(context))
}

/** A late read can only target the state created for its own snapshot.
 * A source change must clear even a same-day result before the next effect starts. */
@Composable
internal fun rememberTodayReads(
    key: GooseScreenSnapshotCache.Key,
    doseRead: TodayRead?,
    dayCount: Int,
    load: suspend () -> TodayReads,
): TodayReads {
    var result by remember(key) { mutableStateOf(TodayReads()) }
    LaunchedEffect(key, doseRead, dayCount) {
        if (doseRead == null || doseRead == TodayRead.Loading) return@LaunchedEffect
        val next = load()
        currentCoroutineContext().ensureActive()
        result = next
    }
    return result
}

@Composable
internal fun rememberTodayPresenter(
    selectedDate: LocalDate,
    today: LocalDate,
    viewModel: AppViewModel,
    isSample: Boolean,
    router: GooseRouter,
    choices: GooseDueChoices?,
    push: (GooseRoute) -> Unit,
    openDoses: () -> Unit,
    openFood: () -> Unit,
    openConcierge: (ConciergeNavTarget) -> Unit,
): Pair<TodayUiModel, (TodayEvent) -> Unit> {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val store = remember(context) { TodayStore(context) }
    LaunchedEffect(selectedDate) { store.symbioteCoachOpen = false }

    val conciergeComposerPrefEnabled by remember(context) {
        NoopPrefs.conciergeComposerEnabledFlow(context)
    }.collectAsStateWithLifecycle(initialValue = false)
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val activeStrapId by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()
    val strapChrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val activeWorkout by viewModel.activeWorkout.collectAsStateWithLifecycle()
    val stressNudge by StressNudgeCenter.pending.collectAsStateWithLifecycle()

    val zone = rememberTodayZone(coreRevision)
    val isToday = !selectedDate.isBefore(today)
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isLandscapeFullScreen = LocalGooseLandscapeFullScreenActive.current
    val key = rememberTodaySnapshotKey(viewModel, selectedDate, today, zone, activeStrapId)
    val expectedKey = remember(selectedDate, zone.id, key.coreRevision, key.readerScope, activeStrapId) {
        resolveTodayExpectedDatasetKey(activeStrapId, selectedDate, zone, key)
    }
    val (held, _) = rememberTodaySnapshot(viewModel, selectedDate, today, isToday, zone, activeStrapId, isLandscape, key, expectedKey)
    val snapshot = resolveMatchedTodaySnapshot(held, selectedDate, expectedKey)

    // Sessions that two sources both have are one, so Today and Strain count the same.
    val dayWorkouts = remember(workouts, selectedDate, zone) {
        WorkoutEditing.dedupCrossSource(workouts.filter { logicalDay(Instant.ofEpochSecond(it.startTs).atZone(zone)) == selectedDate })
            .sortedByDescending { it.startTs }
    }

    val day = snapshot?.day
    var temp by remember { mutableStateOf(TemperatureUnit.CELSIUS) }
    var batteryRestricted by remember { mutableStateOf(false) }
    var stressCheckInEnabled by remember { mutableStateOf(false) }
    LaunchedEffect(context, coreRevision, strapChrome.connected, strapChrome.paired, stressNudge, isSample) {
        withContext(todayIoDispatcher) {
            temp = UnitPrefs.temperature(context)
            batteryRestricted = !isSample && !inSample() &&
                runCatching { BackgroundHealth.restrictions(context).needsAttention }.getOrDefault(false)
            stressCheckInEnabled = !isSample && BiofeedbackPrefs.checkInEnabled(context)
        }
    }
    val recoveryState = remember(snapshot, day, temp) { resolveTodayHeroRecoveryState(snapshot, temp) }
    val (vitalsModel, _) = rememberTodayDeviationRadarModel(
        viewModel = viewModel, selectedDate = selectedDate, recoveryState = recoveryState, isToday = isToday, skinTempDevOverride = day?.skinTempDev,
    )

    com.noop.ui.today.AskAgainAt(snapshot?.dueCounts?.wakeAtEpochSec) { com.noop.data.TrendsAndPhysiologyStore.noteDataChanged() }

    val nowEpochSec = rememberTodayClockEpochSec()

    // What the page shows and the day's own read does not carry. It follows the doses, which come last.
    val reads = rememberTodayReads(key, snapshot?.doseRead, days.size) {
        val reading = GooseSessionClocks.current().capture(zone)
        val next = TodayReads.read(
            context, viewModel, selectedDate, isToday, reading, days, snapshot?.dayProfile?.pk24hSnap?.todayDoses.orEmpty(),
        )
        if (key.matchesCurrentToday(viewModel.gooseSnapshots, context)) next else TodayReads()
    }
    var lots by remember { mutableStateOf(emptyList<InventoryLotDto>()) }
    LaunchedEffect(isToday, snapshot?.doseRead, snapshot?.pendingSchedules) {
        val read = snapshot?.takeIf { isToday && it.doseRead == TodayRead.Done } ?: return@LaunchedEffect
        choices?.wasRead(read.pendingSchedules.map { it.slotKey }.toSet())
        // Only a dose with no vial at all has to say why.
        if (read.pendingSchedules.any { it.usableVials.isEmpty() && it.route.takesSite }) {
            lots = runCatchingCancellable { TodayDueLayout.lots(context, zone) }.getOrDefault(emptyList())
        }
    }

    var projection by remember(selectedDate, tokens) { mutableStateOf<TodayTimeStreamProjection?>(null) }
    LaunchedEffect(tokens, snapshot, nowEpochSec, GooseCompoundColors.places) {
        val core = TodayCoreStream.accepted(snapshot?.todayCore, selectedDate) ?: return@LaunchedEffect
        projection = withContext(kotlinx.coroutines.Dispatchers.Default) {
            val profile = snapshot?.dayProfile
            TodayCoreStream.project(
                base = core, nowEpochSec = nowEpochSec,
                measuredHr = TodayTimeStreamEngine.buildMeasuredHrNormalized(
                    TodayTimeStreamEngine.dialHeartRate(profile?.hrSamples.orEmpty(), snapshot?.circadian36h), TodayCoreStream.windowOf(core.core),
                ),
                mainNight = profile?.mainNight, nadirBpm = null, tokens = tokens,
            )
        }
    }

    val (composerEnabled, composerDisabledReason) = resolveQuickNoteEntryAvailability(
        isSample = isSample || inSample(),
        prefEnabled = conciergeComposerPrefEnabled,
    )
    val model = TodayUiModel(
        selectedDate = selectedDate, today = today, isSample = isSample, zone = zone, nowEpochSec = nowEpochSec, snapshot = snapshot, day = day,
        recoveryState = recoveryState, dayWorkouts = dayWorkouts, daysCount = days.size,
        // Another day's answers never stand.
        reads = if (reads.date == selectedDate) reads else TodayReads(),
        lots = lots, vitalsModel = vitalsModel, strapChrome = strapChrome, hasPairedStrap = !isSample && strapChrome.paired,
        batteryRestricted = batteryRestricted, safeModeActive = !isSample && store.safeModeActive,
        activeWorkoutSportName = if (isSample) null else activeWorkout?.sport?.name,
        stressNudge = if (isSample) null else stressNudge, stressCheckInEnabled = stressCheckInEnabled,
        conciergeComposerEnabled = composerEnabled, conciergeDisabledReason = composerDisabledReason,
        symbioteCoachOpen = store.symbioteCoachOpen,
        isLandscapeFullScreen = isLandscapeFullScreen, activeProjection = projection,
    )

    val epochDay = selectedDate.toEpochDay()
    val onEvent: (TodayEvent) -> Unit = { event ->
        when (event) {
            TodayEvent.OpenSleep -> push(GooseRoute.SleepNight(epochDay))
            TodayEvent.OpenRecovery -> push(GooseRoute.RecoveryDetail())
            TodayEvent.OpenStrain -> push(GooseRoute.StrainDetail(epochDay))
            TodayEvent.OpenHrvHistory -> push(GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D30, epochDay))
            TodayEvent.OpenTimeline36h -> push(GooseRoute.Timeline36h(epochDay))
            TodayEvent.ChooseDate -> router.openModal(GooseModal.DatePicker(DateScope.Shared))
            is TodayEvent.SelectDay -> if (!event.date.isAfter(today)) router.selectDate(event.date)
            TodayEvent.OpenPond -> router.openModal(GooseModal.PocketPond)
            TodayEvent.OpenBehaviours -> push(GooseRoute.Journal)
            TodayEvent.OpenHealthMonitor -> push(GooseRoute.Health)
            TodayEvent.OpenBedtime -> push(GooseRoute.SleepPlanner)
            TodayEvent.OpenLiveWorkout -> push(GooseRoute.LiveWorkout)
            TodayEvent.OpenStrapHub -> push(GooseRoute.StrapHub)
            TodayEvent.OpenPairing -> push(GooseRoute.Devices)
            TodayEvent.OpenDataSources -> push(GooseRoute.DataSources)
            TodayEvent.OpenFoodEnergy -> openFood()
            TodayEvent.OpenStress -> push(GooseRoute.Stress)
            TodayEvent.OpenDoses -> openDoses()
            TodayEvent.OpenSchedule -> push(GooseRoute.BodyLoadPk(GoosePkTab.LEDGER_SCHEDULES, epochDay))
            is TodayEvent.OpenDoseDetail -> push(GooseRoute.DoseDetail(event.doseId, epochDay))
            is TodayEvent.OpenCompound -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, epochDay, event.compoundId))
            is TodayEvent.LogDose -> router.openCapture(CaptureMode.Dose, epochDay, compoundId = event.compoundId)
            TodayEvent.OpenBreathe -> push(GooseRoute.Breathe)
            is TodayEvent.OpenConciergeNav -> openConcierge(event.target)
            is TodayEvent.OpenFoodCapture -> router.openCapture(CaptureMode.Food, epochDay, initialFoodMode = event.mode)
            TodayEvent.ToggleSymbioteCoach -> store.symbioteCoachOpen = !store.symbioteCoachOpen
            TodayEvent.CloseSymbioteCoach -> store.symbioteCoachOpen = false
            TodayEvent.TryAgain -> com.noop.data.TrendsAndPhysiologyStore.noteDataChanged()
            TodayEvent.ExitSafeMode -> if (!isSample) {
                exitGooseSafeMode(context)
                store.safeModeActive = false
            }
            TodayEvent.OpenLocalBackup -> push(GooseRoute.LocalBackupExport)
            TodayEvent.SyncNow -> if (!isSample) viewModel.syncNow()
            TodayEvent.AllowBackground -> openOsReadinessFix(context)
            TodayEvent.DismissStressNudge -> if (!isSample) StressNudgeCenter.dismiss()
            TodayEvent.NoteLocalMutation -> viewModel.gooseSnapshots.noteLocalMutation()
        }
    }

    return model to onEvent
}

/**
 * Shared preference and Sample-Mode availability policy for Quick Note / Concierge entry points (`DC-P3FBW-065`).
 * Retains an explicit disabled reason whenever entry is off or blocked in Sample Mode.
 */
internal fun resolveQuickNoteEntryAvailability(
    isSample: Boolean,
    prefEnabled: Boolean,
): Pair<Boolean, String?> = when {
    isSample -> false to "Unavailable in Sample Mode"
    !prefEnabled -> false to "Quick note is turned off in Settings"
    else -> true to null
}

internal fun resolveTodayHeroScrubFocus(
    scrubbedSecondOfDay: Int?,
    window: BiologicalDayWindow,
    zone: ZoneId,
    milestones: List<PkFieldMilestone> = emptyList(),
): Pair<Long?, FieldFocusState> {
    if (scrubbedSecondOfDay == null) {
        return null to FieldFocusState()
    }
    val clampedSecond = scrubbedSecondOfDay.coerceIn(0, 86_399)
    val scrubbedEpoch = window.epochOfClock(clampedSecond, zone)
    val frac = window.fractionOf(scrubbedEpoch)
    val snapped = milestones
        .minByOrNull { kotlin.math.abs(it.xFraction - frac) }
        ?.takeIf { kotlin.math.abs(it.xFraction - frac) <= 0.025f }
    return scrubbedEpoch to FieldFocusState(
        active = true,
        xFraction = frac,
        strength = 1f,
        snappedMilestone = snapped,
    )
}
