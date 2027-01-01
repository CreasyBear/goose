package com.noop.ui.sleep

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.alarm.WindDownScheduler
import com.noop.alarm.WindDownStore
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.biohack.format.bedtimePassed
import com.noop.biohack.format.below
import com.noop.biohack.format.inBed
import com.noop.biohack.format.shareOfNeed
import com.noop.biohack.format.useMinuteButton
import com.noop.biohack.pk.DoseUnit
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.GooseSessionClocks
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseBeam
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseChartAxis
import com.noop.ui.designsystem.components.GooseCompoundMark
import com.noop.ui.designsystem.components.GooseDayLineHeight
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseEvent
import com.noop.ui.designsystem.components.GooseEventLine
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseLevelPlot
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMetricRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseStack
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.device.StrapAlarmShown
import com.noop.ui.device.alarmsLineNow
import com.noop.ui.device.rememberStrapAlarm
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.today.TodayMetricKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Unwraps [RecoveryRead.Done] directly so K2 + Compose IR never narrows smart-casts across [RecoveryRead] `<Nothing>` branches to `Void`. */
private fun <T : Any> RecoveryRead<T>.loadedOrNull(): T? = when (this) {
    is RecoveryRead.Done -> value
    RecoveryRead.Loading, RecoveryRead.NotLoaded -> null
}

private fun caffeineForBed(
    caffeineRead: RecoveryRead<SleepCaffeine>,
    loadedCaffeine: SleepCaffeine?,
    bedEpochSec: Long?,
): RecoveryRead<SleepCaffeine> {
    val loaded: SleepCaffeine = loadedCaffeine ?: return caffeineRead
    return if (loaded.bed != bedEpochSec) RecoveryRead.Loading else caffeineRead
}

private fun alarmForTonight(
    tonight: SleepTonight?,
    strap: StrapAlarmShown,
    alarmsLine: String,
    zone: ZoneId,
    today: LocalDate,
): SleepAlarmRow? {
    val loaded: SleepTonight = tonight ?: return null
    return SleepWords.alarm(loaded, strap, alarmsLine, zone, today)
}

private data class LivePlannerAlarm(
    val key: List<Any>,
    val row: SleepAlarmRow?,
)

private fun currentPlannerSampleMode(
    context: Context,
    viewModel: AppViewModel,
    observedSampleActive: Boolean = viewModel.sampleSandbox.isActive,
): Boolean = observedSampleActive || viewModel.sampleSandbox.isActive || isSamplePlannerMode(context)

/** SampleActivity owns one app view model per visit. The in-process sandbox can reuse it across visits. */
internal class SamplePlannerTarget {
    private var generation = 0L
    private var choice = mutableStateOf(SleepTarget.Peak)

    fun forSession(sessionGeneration: Long): MutableState<SleepTarget> {
        if (generation != sessionGeneration) {
            generation = sessionGeneration
            // A callback from the old session may still hold its state.
            choice = mutableStateOf(SleepTarget.Peak)
        }
        return choice
    }
}

private class ModeScopedPlannerState(
    val sample: Boolean,
    val tonight: MutableState<RecoveryRead<SleepTonight>> =
        mutableStateOf<RecoveryRead<SleepTonight>>(RecoveryRead.Loading),
    val caffeine: MutableState<RecoveryRead<SleepCaffeine>> =
        mutableStateOf<RecoveryRead<SleepCaffeine>>(RecoveryRead.Loading),
)

internal typealias ReadPlannerTonight = suspend (
    context: Context,
    sampleMode: Boolean,
    today: LocalDate,
    zone: ZoneId,
    now: Instant,
    sampleTarget: SleepTarget,
) -> SleepTonight

internal typealias ReadPlannerCaffeine = suspend (
    context: Context,
    sampleMode: Boolean,
    today: LocalDate,
    zone: ZoneId,
) -> SleepCaffeine

private val DefaultReadPlannerTonight: ReadPlannerTonight =
    { context, _, today, zone, now, sampleTarget ->
        SleepTonight.read(
            context = context,
            today = today,
            zone = zone,
            now = now,
            sampleTarget = sampleTarget,
        )
    }

private val DefaultReadPlannerCaffeine: ReadPlannerCaffeine =
    { context, _, today, zone ->
        SleepCaffeine.read(
            context = context,
            today = today,
            zone = zone,
        )
    }

@Composable
private fun rememberLivePlannerAlarm(
    viewModel: AppViewModel,
    loadedTonight: SleepTonight?,
    zone: ZoneId,
    today: LocalDate,
): LivePlannerAlarm {
    // Whatever sets the phone's alarm, Wrist alerts included, moves the live plan.
    val wakeMinutes by viewModel.phoneAlarmTargetMinutes.collectAsStateWithLifecycle()
    val ownTimes by viewModel.phoneAlarmDayOverrides.collectAsStateWithLifecycle()
    val alarmDays by viewModel.phoneAlarmWeekdays.collectAsStateWithLifecycle()
    val alarmWindow by viewModel.phoneAlarmWindowMinutes.collectAsStateWithLifecycle()
    val alarmIsOn by viewModel.phoneAlarmEnabled.collectAsStateWithLifecycle()
    val strap = rememberStrapAlarm(viewModel)
    val alarmsLine = alarmsLineNow(strap)
    return LivePlannerAlarm(
        key = listOf(wakeMinutes, ownTimes, alarmDays, alarmWindow, alarmIsOn),
        row = alarmForTonight(loadedTonight, strap, alarmsLine, zone, today),
    )
}

internal fun buildSleepPlannerActions(
    context: Context,
    viewModel: AppViewModel,
    tonightState: MutableState<RecoveryRead<SleepTonight>>,
    sampleTargetState: MutableState<SleepTarget>,
    onTriesChanged: () -> Unit,
    openedInSample: Boolean = currentPlannerSampleMode(context, viewModel),
    onBack: () -> Unit = {},
    onOpenSleep: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
    onOpenCaffeine: () -> Unit = {},
    onOpenAlarm: () -> Unit = {},
): SleepPlannerActions = buildSleepPlannerActions(
    context = context,
    // A delayed Sample action must never become a live settings change after exit.
    isSampleActive = { openedInSample || currentPlannerSampleMode(context, viewModel) },
    tonightState = tonightState,
    sampleTargetState = sampleTargetState,
    onTriesChanged = onTriesChanged,
    applyLiveWake = { wake, minute ->
        if (wake.hasOwnTime) {
            viewModel.setPhoneAlarmDayOverride(wake.weekday, minute)
        } else {
            viewModel.setPhoneAlarmTargetMinutes(minute)
        }
    },
    scheduleLiveWindDown = { store ->
        WindDownScheduler.schedule(
            context,
            store,
            viewModel.phoneAlarmTargetMinutes.value,
            viewModel.phoneAlarmDayOverrides.value,
        )
    },
    onBack = onBack,
    onOpenSleep = onOpenSleep,
    onOpenHistory = onOpenHistory,
    onOpenCaffeine = onOpenCaffeine,
    onOpenAlarm = onOpenAlarm,
)

internal fun buildSleepPlannerActions(
    context: Context,
    isSampleActive: () -> Boolean,
    tonightState: MutableState<RecoveryRead<SleepTonight>>,
    sampleTargetState: MutableState<SleepTarget>,
    onTriesChanged: () -> Unit,
    applyLiveWake: (SleepWake, Int) -> Unit,
    scheduleLiveWindDown: (WindDownStore) -> Unit,
    onBack: () -> Unit = {},
    onOpenSleep: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
    onOpenCaffeine: () -> Unit = {},
    onOpenAlarm: () -> Unit = {},
): SleepPlannerActions = SleepPlannerActions(
    back = onBack,
    retry = onTriesChanged,
    openSleep = onOpenSleep,
    openHistory = onOpenHistory,
    openCaffeine = onOpenCaffeine,
    openAlarm = {
        if (!isSampleActive()) onOpenAlarm()
    },
    setWake = setWake@{ minute ->
        if (isSampleActive()) return@setWake
        val wake: SleepWake = tonightState.value.loadedOrNull()?.wake ?: return@setWake
        if (isSampleActive()) return@setWake
        tonightState.value = RecoveryRead.Loading
        applyLiveWake(wake, minute)
        onTriesChanged()
    },
    setTarget = setTarget@{ target ->
        tonightState.value = RecoveryRead.Loading
        if (isSampleActive()) {
            sampleTargetState.value = target
            onTriesChanged()
            return@setTarget
        }
        val store = WindDownStore.from(context)
        store.tierPercent = target.percent
        // The reminder to wind down leads the bedtime.
        if (store.enabled && !isSampleActive()) {
            scheduleLiveWindDown(store)
        }
        onTriesChanged()
    },
)

/**
 * Tonight: when to be in bed for the wake time, what is left of the caffeine by then, and what tonight's need is made of.
 *
 * It always plans the coming night, whichever day the other pages show. The bedtime is the one that every page has, and the need is the
 * core's. Changing the wake time or the target asks for both again, and until they are there the page shows none, so an old bedtime
 * never stands beside a new wake time.
 */
@Composable
internal fun GooseSleepPlannerScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenSleep: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenCaffeine: () -> Unit,
    onOpenAlarm: () -> Unit,
) {
    GooseSleepPlannerHost(
        viewModel = viewModel,
        onBack = onBack,
        onOpenSleep = onOpenSleep,
        onOpenHistory = onOpenHistory,
        onOpenCaffeine = onOpenCaffeine,
        onOpenAlarm = onOpenAlarm,
    )
}

@Composable
internal fun GooseSleepPlannerHost(
    viewModel: AppViewModel,
    onBack: () -> Unit = {},
    onOpenSleep: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
    onOpenCaffeine: () -> Unit = {},
    onOpenAlarm: () -> Unit = {},
    readTonight: ReadPlannerTonight = DefaultReadPlannerTonight,
    readCaffeine: ReadPlannerCaffeine = DefaultReadPlannerCaffeine,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val journal by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val sampleSession by viewModel.sampleSandbox.state.collectAsStateWithLifecycle()
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    val sample = currentPlannerSampleMode(context, viewModel, sampleSession.active)
    val sampleGeneration = if (sample) sampleSession.sessionGeneration else null
    val read = key(lifecycle, sampleGeneration, resumes) {
        val clock = remember { GooseSessionClocks.current() }
        val initial = remember { clock.capture() }
        val tick by produceState(initial, lifecycle) {
            runPeriodicClockWhenStarted(lifecycle, clockMs = clock::nowMs) { millis ->
                value = initial.copy(instant = Instant.ofEpochMilli(millis))
            }
        }
        tick
    }
    val zone = read.zone
    val now = read.epochSec
    val today = read.logicalDay
    val latestObservedSample = rememberUpdatedState(sampleSession.active)

    // A new session starts with no answers from the previous session, even on the same day.
    val modeState: ModeScopedPlannerState = remember(viewModel, sampleGeneration) {
        ModeScopedPlannerState(sample = sample)
    }
    var tries by remember(modeState) { mutableIntStateOf(0) }
    val sampleTargetState = remember(modeState) {
        if (sampleGeneration != null) viewModel.samplePlannerTarget.forSession(sampleGeneration)
        else mutableStateOf(SleepTarget.Peak)
    }

    val tonightState: MutableState<RecoveryRead<SleepTonight>> = modeState.tonight
    val caffeineState: MutableState<RecoveryRead<SleepCaffeine>> = modeState.caffeine
    val currentTonight: RecoveryRead<SleepTonight> =
        if (modeState.sample == sample) tonightState.value else RecoveryRead.Loading
    val loadedTonight: SleepTonight? = currentTonight.loadedOrNull()
    val currentCaffeine: RecoveryRead<SleepCaffeine> =
        if (modeState.sample == sample) caffeineState.value else RecoveryRead.Loading
    val loadedCaffeine: SleepCaffeine? = currentCaffeine.loadedOrNull()

    val liveAlarm: LivePlannerAlarm? = if (sample) null else rememberLivePlannerAlarm(viewModel, loadedTonight, zone, today)
    val planKey: Any = if (sample) sampleTargetState.value else (liveAlarm?.key ?: emptyList<Any>())

    LaunchedEffect(today, zone, revision, journal, resumes, tries, modeState, planKey) {
        val activeModeState = modeState
        val activeSample = activeModeState.sample
        activeModeState.tonight.value = RecoveryRead.Loading
        val chosenSampleTarget = sampleTargetState.value
        val loaded = RecoveryRead.of {
            readTonight(
                context,
                activeSample,
                today,
                zone,
                read.instant,
                chosenSampleTarget,
            )
        }
        if (activeSample == currentPlannerSampleMode(context, viewModel, latestObservedSample.value)) {
            activeModeState.tonight.value = loaded
        }
    }
    val bed: Long? = loadedTonight?.bed?.epochSec
    LaunchedEffect(bed, today, zone, journal, tries, modeState) {
        val activeModeState = modeState
        val activeSample = activeModeState.sample
        if (bed == null) {
            activeModeState.caffeine.value = RecoveryRead.Loading
            return@LaunchedEffect
        }
        activeModeState.caffeine.value = RecoveryRead.Loading
        val loaded = RecoveryRead.of {
            readCaffeine(context, activeSample, today, zone)
        }
        if (activeSample == currentPlannerSampleMode(context, viewModel, latestObservedSample.value)) {
            activeModeState.caffeine.value = loaded
        }
    }

    SleepPlannerPage(
        page = SleepPlannerPageData(
            today = today,
            now = now,
            zone = zone,
            tonight = currentTonight,
            caffeine = caffeineForBed(currentCaffeine, loadedCaffeine, bed),
            alarm = if (sample) null else liveAlarm?.row,
            inSample = sample,
        ),
        actions = buildSleepPlannerActions(
            context = context,
            viewModel = viewModel,
            tonightState = tonightState,
            sampleTargetState = sampleTargetState,
            openedInSample = sample,
            onTriesChanged = { tries++ },
            onBack = onBack,
            onOpenSleep = onOpenSleep,
            onOpenHistory = onOpenHistory,
            onOpenCaffeine = onOpenCaffeine,
            onOpenAlarm = onOpenAlarm,
        ),
    )
}

/** Everything the page shows. */
internal class SleepPlannerPageData(
    val today: LocalDate,
    val now: Long,
    val zone: ZoneId,
    val tonight: RecoveryRead<SleepTonight>,
    val caffeine: RecoveryRead<SleepCaffeine> = RecoveryRead.Loading,
    val alarm: SleepAlarmRow? = null,
    val inSample: Boolean = false,
) {
    val hasFailed: Boolean get() = tonight is RecoveryRead.NotLoaded
    val waiting: GooseShown get() = if (hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading

    fun date(moment: Long): String = GooseFormatter.shortDate(Instant.ofEpochSecond(moment).atZone(zone).toLocalDate(), today)
}

internal class SleepPlannerActions(
    val back: () -> Unit = {},
    val retry: () -> Unit = {},
    val setWake: (Int) -> Unit = {},
    val setTarget: (SleepTarget) -> Unit = {},
    val openAlarm: () -> Unit = {},
    val openCaffeine: () -> Unit = {},
    val openSleep: () -> Unit = {},
    val openHistory: () -> Unit = {},
)

internal const val SLEEP_PLANNER_TAG = "screen.sleepPlanner"

/** The page itself, on what it is given. */
@Composable
internal fun SleepPlannerPage(
    page: SleepPlannerPageData,
    actions: SleepPlannerActions,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
) {
    val setsWakeState: MutableState<Boolean> = rememberSaveable(page.inSample) { mutableStateOf(false) }
    val setsTargetState: MutableState<Boolean> = rememberSaveable(page.inSample) { mutableStateOf(false) }
    val latestInSample = rememberUpdatedState(page.inSample)
    val openWakeSheet: () -> Unit = {
        if (!latestInSample.value) setsWakeState.value = true
    }
    val openAlarmPage: () -> Unit = {
        if (!latestInSample.value) actions.openAlarm()
    }
    val applyWakeChoice: (Int) -> Unit = { minute ->
        if (!latestInSample.value) actions.setWake(minute)
    }
    val loadedTonight: SleepTonight? = page.tonight.loadedOrNull()
    GooseDetailPage(
        header = GooseHeader(title = "Sleep planner", titleShrinks = true, back = GooseAction("Back", run = actions.back)),
        figure = { Figure(page, loadedTonight) },
        modifier = modifier.testTag(SLEEP_PLANNER_TAG),
        listState = listState,
        card = failedCardSlot(page, actions.retry),
        stateLine = stateLineSlot(page, loadedTonight),
        history = historySlot(page, loadedTonight),
        parts = listOf(
            plan(page, loadedTonight, openWakeSheet, { setsTargetState.value = true }, openAlarmPage),
            need(page, loadedTonight),
        ),
        source = listOf(atBedtime(page, actions.openCaffeine)),
        related = listOf(relatedSection(loadedTonight, actions)),
    )
    PlannerSheets(
        tonight = loadedTonight,
        setsWake = !page.inSample && setsWakeState.value,
        setsTarget = setsTargetState.value,
        setWake = applyWakeChoice,
        setTarget = actions.setTarget,
        closeWake = { setsWakeState.value = false },
        closeTarget = { setsTargetState.value = false },
    )
}

private fun failedCardSlot(page: SleepPlannerPageData, retry: () -> Unit): (@Composable () -> Unit)? {
    if (!page.hasFailed) return null
    return {
        GooseCard(
            title = "Tonight did not load",
            lines = listOf("Goose could not read it from the phone. Your wake time is still set."),
            buttons = listOf(GooseSheetButton(GooseAction("Try again", run = retry), GooseButtonKind.Main)),
        )
    }
}

private fun stateLineSlot(page: SleepPlannerPageData, tonight: SleepTonight?): (@Composable () -> Unit)? {
    val loaded: SleepTonight = tonight ?: return null
    return { StateLine(page, loaded) }
}

private fun historySlot(page: SleepPlannerPageData, tonight: SleepTonight?): (@Composable () -> Unit)? {
    val loaded: SleepTonight = tonight ?: return null
    return { Plot(page, loaded) }
}

private fun relatedSection(tonight: SleepTonight?, actions: SleepPlannerActions): GooseSection {
    val sleepReadout = tonight?.asleepMinutes?.let(GooseFormatter::duration)
    val nightsReadout = tonight?.nightsRecorded?.let { count -> GooseFormatter.counted(count, "night") }
    return GooseSection(title = "Related") {
        GooseListRow(
            title = "Sleep",
            kind = GooseRowKind.Link(readout = sleepReadout),
            open = actions.openSleep,
        )
        GooseListRow(
            title = "Sleep history",
            kind = GooseRowKind.Link(nightsReadout),
            open = actions.openHistory,
        )
    }
}

@Composable
private fun PlannerSheets(
    tonight: SleepTonight?,
    setsWake: Boolean,
    setsTarget: Boolean,
    setWake: (Int) -> Unit,
    setTarget: (SleepTarget) -> Unit,
    closeWake: () -> Unit,
    closeTarget: () -> Unit,
) {
    val loaded: SleepTonight = tonight ?: return
    if (setsWake) WakeSheet(loaded.wake, setWake, closeWake)
    if (setsTarget) TargetSheet(loaded.target, setTarget, closeTarget)
}

private fun clock(time: String): GooseShown = GooseShown.Value(GooseReadout(listOf(GooseReadoutPart(time))))

@Composable
private fun Figure(page: SleepPlannerPageData, tonight: SleepTonight?) {
    val loaded: SleepTonight = tonight ?: run {
        GooseFigure(shown = page.waiting, size = GooseFigureSize.Large, label = "Bedtime tonight")
        return
    }
    GooseFigure(
        shown = clock(GooseFormatter.time(loaded.bed.epochSec, page.zone)),
        size = GooseFigureSize.Large,
        label = "Bedtime tonight",
        status = GooseFormatter.inBed(loaded.inBedMinutes) to GooseTone.None,
        supporting = GooseSupporting.Reading(
            "Wake up",
            clock(GooseFormatter.time(minutesAfterMidnight = loaded.wake.minute)),
            line = page.date(loaded.wake.at),
        ),
    )
}

@Composable
private fun StateLine(page: SleepPlannerPageData, tonight: SleepTonight) = GooseText(
    if (page.now > tonight.bed.epochSec && page.now < tonight.wake.at) GooseFormatter.bedtimePassed((tonight.wake.at - page.now) / 60.0) else tonight.bed.words,
    GooseType.Body,
)

/** The evening and the night. */
@Composable
private fun Plot(page: SleepPlannerPageData, tonight: SleepTonight) {
    val bed = tonight.bed.epochSec
    val (start, end) = SleepCaffeine.plot(bed)
    val axis = remember(start, end, page.zone) { GooseChartAxis.Clock(start, end, page.zone) }
    val loadedCaffeine: SleepCaffeine? = page.caffeine.loadedOrNull()
    val curves = listOfNotNull(loadedCaffeine?.curve)
    val emptyReason = if (page.caffeine is RecoveryRead.NotLoaded) GooseMissing.NotLoaded else GooseMissing.NotLogged
    val isCaffeineLoading = page.caffeine is RecoveryRead.Loading
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        edgeToEdge {
            GooseStack(
                axis, beams = listOf(GooseBeam.now(page.now), GooseBeam.bed(bed, page.zone)), spoken = "Caffeine tonight", today = page.today,
                events = {
                    GooseEventLine(
                        events = listOf(GooseEvent(at = bed, kind = GooseEvent.Kind.PlannedSleep, until = tonight.wake.at)), start = start, end = end,
                        spoken = "Planned sleep, ${GooseFormatter.timeRange(bed, tonight.wake.at, page.zone)}",
                    )
                },
            ) {
                GooseLevelPlot(
                    curves = curves, start = start, end = end, zone = page.zone, height = GooseDayLineHeight.Plot.tall,
                    now = page.now, bed = bed, emptyReason = emptyReason,
                    loading = isCaffeineLoading, ownUnit = true, marksBed = true,
                )
            }
        }
        curves.singleOrNull()?.let { curve ->
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4), verticalAlignment = Alignment.CenterVertically) {
                GooseCompoundMark(curve.mark)
                GooseText(curve.name, GooseType.Detail)
            }
        }
    }
}

// The plan

private fun plan(
    page: SleepPlannerPageData,
    tonight: SleepTonight?,
    setWake: () -> Unit,
    setTarget: () -> Unit,
    openAlarm: () -> Unit,
): GooseSection {
    val loaded: SleepTonight = tonight ?: return GooseSection(title = "Your plan") {
        if (page.inSample) {
            GooseListRow(title = "Wake up", detail = NOT_IN_SAMPLE, kind = GooseRowKind.Reading(page.waiting))
            GooseListRow(title = "Target", kind = GooseRowKind.Reading(page.waiting))
            GooseListRow(title = "Wake alarm", kind = GooseRowKind.NotYet(NOT_IN_SAMPLE))
        } else {
            for (title in listOf("Wake up", "Target", "Wake alarm")) GooseListRow(title = title, kind = GooseRowKind.Reading(page.waiting))
        }
    }
    val wakeTime = GooseFormatter.time(minutesAfterMidnight = loaded.wake.minute)
    return GooseSection(title = "Your plan") {
        if (page.inSample) {
            // The one owner of the wake time is the real alarm, which the sample leaves alone.
            GooseListRow(title = "Wake up", detail = NOT_IN_SAMPLE, kind = GooseRowKind.Fact(wakeTime))
        } else {
            GooseListRow(
                title = "Wake up",
                detail = if (loaded.wake.hasOwnTime) "This weekday has its own time" else "Moves bedtime by the same amount",
                kind = GooseRowKind.Link(wakeTime),
                open = setWake,
            )
        }
        GooseListRow(
            title = "Target", detail = GooseFormatter.shareOfNeed(loaded.target.percent.toDouble()), kind = GooseRowKind.Link(loaded.target.text), open = setTarget,
        )
        if (page.inSample) {
            GooseListRow(title = "Wake alarm", kind = GooseRowKind.NotYet(NOT_IN_SAMPLE))
        } else {
            GooseListRow(
                title = "Wake alarm", detail = page.alarm?.detail, detailTone = page.alarm?.tone ?: GooseTone.None, kind = GooseRowKind.Link(page.alarm?.value),
                open = openAlarm,
            )
        }
    }
}

/** It only chooses, and the page behind it shows what that does. */
@Composable
private fun TargetSheet(chosen: SleepTarget, choose: (SleepTarget) -> Unit, close: () -> Unit) = GooseSheet(title = "Target", dismiss = close, footer = {}) {
    GooseRows(inSheet = true) {
        for (target in SleepTarget.entries) {
            GooseListRow(
                title = target.text, detail = GooseFormatter.shareOfNeed(target.percent.toDouble()), kind = GooseRowKind.Pick(target == chosen), inSheet = true,
                open = {
                    close()
                    if (target != chosen) choose(target)
                },
            )
        }
    }
}

/** The wake time on the phone's own picker, fixed to 24 hours. Nothing changes until the button is tapped. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WakeSheet(wake: SleepWake, use: (Int) -> Unit, close: () -> Unit) {
    val clock = rememberTimePickerState(initialHour = wake.minute / 60, initialMinute = wake.minute % 60, is24Hour = true)
    val minute = clock.hour * 60 + clock.minute
    val tokens = GooseTheme.tokens
    GooseSheet(
        title = "Wake up", dismiss = close,
        footer = {
            GooseSheetFooter(
                lines = emptyList(),
                buttons = listOf(
                    GooseSheetButton(
                        GooseAction(GooseFormatter.useMinuteButton(minute), enabled = minute != wake.minute) {
                            close()
                            use(minute)
                        },
                        GooseButtonKind.Main,
                    ),
                ),
            )
        },
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            TimePicker(
                state = clock,
                modifier = Modifier.align(Alignment.CenterHorizontally),
                colors = TimePickerDefaults.colors(
                    clockDialColor = tokens.raised, clockDialSelectedContentColor = tokens.textOnMain, clockDialUnselectedContentColor = tokens.textPrimary,
                    selectorColor = tokens.textPrimary, containerColor = tokens.sheet, timeSelectorSelectedContainerColor = tokens.textPrimary,
                    timeSelectorUnselectedContainerColor = tokens.raised, timeSelectorSelectedContentColor = tokens.textOnMain,
                    timeSelectorUnselectedContentColor = tokens.textPrimary,
                ),
            )
            GooseText(
                if (wake.hasOwnTime) "Only for this weekday, which has its own time. Bedtime moves by the same amount."
                else "Every day without a time of its own. Bedtime moves by the same amount.",
                GooseType.Body,
            )
        }
    }
}

// What tonight needs

private fun need(page: SleepPlannerPageData, tonight: SleepTonight?): GooseSection {
    val loaded: SleepTonight = tonight ?: return GooseSection(title = "What you need tonight") {
        GooseListRow(title = "Tonight's need", kind = GooseRowKind.Reading(page.waiting))
    }
    val tonightNeed = loaded.need ?: return GooseSection(title = "What you need tonight") {
        GooseListRow(title = "Tonight's need", kind = GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded)))
    }
    val parts = SleepWords.parts(tonightNeed, loaded.nightsForDebt, loaded.nightsForNeed)
    return GooseSection(title = "What you need tonight") {
        for (part in parts) {
            GooseListRow(title = part.title, detail = part.detail, kind = GooseRowKind.Reading(part.shown))
        }
    }
}

// At bedtime

private class ClearLimitRow(val title: String, val detail: String? = null, val kind: GooseRowKind)

private fun clearLimitRowOf(page: SleepPlannerPageData, caffeine: SleepCaffeine?): ClearLimitRow? {
    val loaded: SleepCaffeine = caffeine ?: return null
    val limit: Double = loaded.limit ?: return null
    val title = GooseFormatter.below(GooseFormatter.amount(limit, DoseUnit.MG))
    val clearAt: Long? = loaded.clearAt?.takeIf { it > page.now }
    return when {
        clearAt != null -> ClearLimitRow(
            title = title,
            detail = page.date(clearAt),
            kind = GooseRowKind.Fact(GooseFormatter.time(clearAt, page.zone)),
        )
        loaded.isOnBoard -> ClearLimitRow(title = title, kind = GooseRowKind.Fact("Now"))
        else -> ClearLimitRow(title = title, kind = GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLogged)))
    }
}

private fun atBedtime(page: SleepPlannerPageData, open: () -> Unit): GooseSection {
    val loadedCaffeine: SleepCaffeine? = page.caffeine.loadedOrNull()
    val waiting: GooseShown =
        if (page.caffeine is RecoveryRead.NotLoaded) GooseShown.Missing(GooseMissing.NotLoaded) else page.waiting
    val shown: GooseShown = loadedCaffeine?.atBed ?: waiting
    val note: String? = loadedCaffeine?.note
    val noteTone: GooseTone = loadedCaffeine?.noteTone ?: GooseTone.None
    val track = loadedCaffeine?.track
    val clearRow: ClearLimitRow? = clearLimitRowOf(page, loadedCaffeine)
    return GooseSection(title = "At bedtime") {
        GooseMetricRow(
            name = TodayMetricKind.CaffeineAtBed.label,
            shown = shown,
            note = note,
            noteTone = noteTone,
            track = track,
            open = open,
        )
        clearRow?.let { row ->
            GooseListRow(title = row.title, detail = row.detail, kind = row.kind)
        }
    }
}
