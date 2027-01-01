package com.noop.ui.today

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.alsoDue
import com.noop.biohack.format.dayDidNotLoad
import com.noop.biohack.format.journalNotRead
import com.noop.biohack.format.lastScore
import com.noop.biohack.format.levelAt
import com.noop.biohack.format.levelNow
import com.noop.biohack.format.loading
import com.noop.biohack.format.sessions
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.domain.JournalCatalogItem
import com.noop.domain.normJournalKey
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseDoorIsActive
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseDial
import com.noop.ui.designsystem.components.GooseDialBand
import com.noop.ui.designsystem.components.GooseDialClock
import com.noop.ui.designsystem.components.GooseDialCompound
import com.noop.ui.designsystem.components.GooseDialSize
import com.noop.ui.designsystem.components.GooseDialSpan
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseHomePage
import com.noop.ui.designsystem.components.GooseLevelMeasure
import com.noop.ui.designsystem.components.GooseLevelPlot
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMetricRow
import com.noop.ui.designsystem.components.GoosePondBand
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.journal.AssumedBedtimeLine
import com.noop.ui.presenter.TodayEvent
import com.noop.ui.presenter.TodayUiModel
import com.noop.ui.sleep.NightActions
import com.noop.core.SleepActions
import com.noop.ui.sleep.SleepControl
import com.noop.ui.sleep.controls
import com.noop.ui.twin.TWIN_PORTHOLE_DIAMETER_DP
import com.noop.ui.twin.TwinPageCoach
import com.noop.ui.twin.TwinPageExtras
import java.time.Instant
import kotlinx.coroutines.launch

/** What the shell puts into the page, because it needs the app's view model or its stores. */
@Immutable
internal data class TodayScreenSlots(
    /** An ECG or a raw recording that runs. It draws nothing when none does. */
    val activeCapture: (@Composable () -> Unit)? = null,
    /**
     * The goose's own view of the dial. It calls `dial` with the goose and with what it says, and draws the trial's panel under that while
     * it is open.
     */
    val goose: (@Composable (
        model: TodayUiModel,
        listState: LazyListState,
        onEvent: (TodayEvent) -> Unit,
        dial: @Composable (goose: @Composable () -> Unit, extras: TwinPageExtras) -> Unit,
    ) -> Unit)? = null,
    val twin: (@Composable (TodayUiModel) -> TodayTwin)? = null,
    val pond: (@Composable (model: TodayUiModel, twin: TodayTwin, alive: Boolean, near: TodayPondFocus) -> Unit)? = null,
    /** Asks about a session that Goose found by itself. */
    val activityConfirmation: (@Composable (TodayUiModel) -> Unit)? = null,
    val concierge: (@Composable (TodayUiModel, (TodayEvent) -> Unit) -> Unit)? = null,
    /** "Can be undone". It asks the journal by itself. */
    val undo: (@Composable (TodayUiModel) -> Unit)? = null,
)

/**
 * Today, page type 1. It puts the core's answers in the slots of [GooseHomePage] and works nothing out: the rows and the dial are in
 * `TodayPageModels.kt`, the due card is [TodayDueNow]. Loading, a day that failed and a past day are this same page. The twin of
 * `TodayScreen.swift`.
 */
@Composable
internal fun GooseTodayScreen(
    model: TodayUiModel,
    listState: LazyListState = rememberLazyListState(),
    onEvent: (TodayEvent) -> Unit,
    slots: TodayScreenSlots = TodayScreenSlots(),
    choices: GooseDueChoices? = LocalGooseDueChoices.current,
    modifier: Modifier = Modifier,
) {
    if (model.isLandscapeFullScreen) return
    val strap = LocalGooseStrapNow.current
    val snapshot = model.snapshot
    val base = TodayCoreStream.accepted(snapshot?.todayCore, model.selectedDate)
    val core = base?.core
    val levels = remember(base) { base?.let(::TodayLevels) }
    val facts = remember(snapshot, model.isToday, model.hasPairedStrap, model.daysCount, model.reads) {
        TodayFacts(
            snapshot, failed = snapshot?.let { it.dayReadFailed && it.doseRead == TodayRead.Failed } == true, isToday = model.isToday,
            isPaired = model.hasPairedStrap, storedDays = model.daysCount, reads = model.reads,
        )
    }
    // The compound the user put on the dial. A way of looking: it goes when the app closes or the day turns.
    var chosen by remember(model.today) { mutableStateOf<String?>(null) }
    var choosesCompound by remember(model.selectedDate) { mutableStateOf(false) }
    val compound = remember(levels, chosen, model.isToday, model.nowEpochSec) {
        if (levels == null || core == null) null else TodayDialModel.compound(levels, core, chosen, model.isToday, model.nowEpochSec)
    }
    val choice = rememberLevelChoice(base, compound?.first, model)
    val onBoard = remember(base, levels, choice, model.isToday, model.nowEpochSec) {
        if (levels == null || core == null) null else TodayOnBoard(core, levels, choice, model.isToday, model.nowEpochSec, model.zone)
    }
    val due = remember(snapshot, model.isToday, model.nowEpochSec, choices?.settled) {
        if (!model.isToday) emptyList() else TodayDueLayout.due(
            snapshot?.pendingSchedules.orEmpty(), snapshot?.snoozedUntil.orEmpty(), model.nowEpochSec, choices?.settled.orEmpty(),
        )
    }
    val twin = slots.twin?.invoke(model)
    var coach by remember { mutableStateOf<TwinPageCoach?>(null) }

    GooseHomePage(
        header = GooseHeader(
            title = GooseFormatter.dayTitle(model.selectedDate, model.today),
            trailing = GooseHeaderTrailing.Strap(strap?.state ?: GooseStrapState.NonePaired, strap?.open),
            day = GooseHeaderDay.of(
                model.selectedDate, model.today, syncedAt = strap?.syncedAt, now = model.nowEpochSec, zone = model.zone,
                select = { onEvent(TodayEvent.SelectDay(it)) }, openCalendar = { onEvent(TodayEvent.ChooseDate) },
            ),
        ),
        card = { TodayCard(model, due, levels, choices, slots, onEvent) },
        dial = {
            val dial: @Composable (@Composable () -> Unit, TwinPageExtras) -> Unit = { goose, extras ->
                LaunchedEffect(extras.coach?.expanded, extras.coach?.hasConfounderAlert) { coach = extras.coach }
                TodayDial(
                    model, facts, base, levels, compound, twin, extras, goose, onEvent,
                    chooseCompound = { choosesCompound = true }.takeIf { offersChoice(levels, onBoard, compound) },
                )
            }
            // Under the dial the goose's view draws the trial's panel, while it is open.
            Column {
                slots.goose?.invoke(model, listState, onEvent, dial)
                    ?: dial({ Box(Modifier.size(TWIN_PORTHOLE_DIAMETER_DP.dp)) }, TwinPageExtras.None)
            }
        },
        dialKey = { UnderTheDial(model, facts, core, onEvent) },
        metrics = {
            for (metric in TodayMetrics.rows(facts)) {
                GooseMetricRow(
                    name = metric.kind.label, shown = metric.shown, note = metric.note, noteTone = metric.noteTone, track = metric.track,
                    domain = when (metric.kind) {
                        TodayMetricKind.Sleep -> GooseTheme.tokens.sleep
                        TodayMetricKind.Strain -> GooseTheme.tokens.strain
                        TodayMetricKind.Hrv, TodayMetricKind.CaffeineAtBed -> null
                    },
                    compound = metric.compound,
                    modifier = Modifier.testTag("today.vital.${metric.kind.name.lowercase()}"),
                    open = { onEvent(metric.kind.opens) },
                )
            }
        },
        onBoard = onBoardSection(model, facts, core?.windowStartEpochSec, core?.windowEndEpochSec, core?.bedBeam, onBoard, onEvent),
        logged = loggedSection(model, facts, slots, onEvent),
        vitals = vitalsSection(model, facts, onEvent),
        undo = { slots.undo?.invoke(model) },
        pond = {
            val near = remember { TodayPondFocus() }
            if (twin != null) edgeToEdge {
                GoosePondBand(
                    timeOfDay = if (twin.isNight) "Night" else "Day", mood = TodayDialModel.mood(twin.plan.state),
                    open = { onEvent(TodayEvent.OpenPond) }, scene = { alive -> slots.pond?.invoke(model, twin, alive, near) },
                    modifier = Modifier.testTag("today.pond"), alive = LocalGooseDoorIsActive.current, focus = near::share,
                )
            }
        },
        pondRow = {
            // The one way to the panel that flags a day of a trial, until the Pond's own button saves it.
            coach?.let { GooseListRow(title = "Flag this day in your trial", kind = GooseRowKind.Link(), open = it.onToggle) }
        },
        modifier = modifier.testTag("screen.today"),
        listState = listState,
    )
    if (choosesCompound && levels != null && core != null) {
        TodayDialSheet(
            model, levels, onBoard, choice, compound?.first, core.bedtimeEpochSec,
            choose = {
                chosen = it
                choosesCompound = false
            },
            close = { choosesCompound = false },
        )
    }
}

private val TodayMetricKind.opens: TodayEvent
    get() = when (this) {
        TodayMetricKind.Sleep -> TodayEvent.OpenSleep
        TodayMetricKind.Strain -> TodayEvent.OpenStrain
        TodayMetricKind.Hrv -> TodayEvent.OpenHrvHistory
        TodayMetricKind.CaffeineAtBed -> TodayEvent.OpenCompound(ClinicalCatalog.CAFFEINE.id)
    }

/** The core's one choice of curves for this moment. Journal asks for the same figure, so both pages draw the same ones. */
@Composable
private fun rememberLevelChoice(base: TodayCoreBase?, figure: String?, model: TodayUiModel): CoreBiohack.LevelChoice? {
    var choice by remember(base) { mutableStateOf<CoreBiohack.LevelChoice?>(null) }
    LaunchedEffect(base, figure, model.isToday) {
        val core = base?.core ?: return@LaunchedEffect
        choice = runCatchingCancellable {
            CoreBiohack.levelChoice(
                core.channels.map { channel ->
                    CoreBiohack.LevelCurve(TodayLevels.canonical(channel.compoundId), channel.slot, FloatArray(channel.samples.size) { channel.samples[it] })
                },
                core.windowStartEpochSec, core.windowEndEpochSec, moment = model.nowEpochSec.takeIf { model.isToday },
                figure = figure ?: ClinicalCatalog.CAFFEINE.id,
            )
        }.getOrNull()
    }
    return choice
}

/** With two or more on board, and also with one that has no limit at bed, because the ring is then empty. */
private fun offersChoice(levels: TodayLevels?, onBoard: TodayOnBoard?, compound: Pair<String, GooseDialCompound>?): Boolean {
    val count = onBoard?.rows.orEmpty().count { levels?.get(it.id) != null }
    return count > 1 || count == 1 && compound == null
}

// ---- Card ----

/** One card at a time, the most important first: the day did not load, the first run, a dose is due, a sign of illness, the strap, stress. */
@Composable
private fun TodayCard(
    model: TodayUiModel, due: List<TodayDueLayout.Due>, levels: TodayLevels?, choices: GooseDueChoices?, slots: TodayScreenSlots,
    onEvent: (TodayEvent) -> Unit,
) {
    val snapshot = model.snapshot
    // No card hides a due dose: another one names it in its last line.
    val alsoDue = due.take(1).map { GooseFormatter.alsoDue(it.amount, it.name, it.item.scheduledEpochSec, model.zone) }
    val state = if (!model.isToday) TodayStatusState.Healthy else resolveTodayStatusState(
        safeModeActive = model.safeModeActive, storedDayCount = model.daysCount, hasPairedStrap = model.hasPairedStrap, isDemo = false,
        bluetoothOff = false, lastSyncSec = model.strapChrome.syncAtForStatus, nowSec = model.nowEpochSec, batteryRestricted = model.batteryRestricted,
    )
    val vitals = model.vitalsModel
    var stressHiddenOn by rememberSaveable { mutableStateOf<String?>(null) }
    val notRead = snapshot?.programsNotRead.takeIf { model.isToday } ?: 0
    slots.activeCapture?.invoke()
    when {
        snapshot != null && (snapshot.dayReadFailed || snapshot.doseRead == TodayRead.Failed) -> {
            val tryAgain = button("Try again", GooseButtonKind.Main) { onEvent(TodayEvent.TryAgain) }
            GooseCard(
                title = GooseFormatter.dayDidNotLoad(model.selectedDate, model.today),
                lines = listOf(if (snapshot.dayReadFailed) "Goose could not read this day from the phone." else GooseFormatter.journalNotRead) +
                    if (model.isToday) emptyList() else listOf("Other days still work."),
                buttons = if (model.isToday) listOf(tryAgain)
                else listOf(button("Go to today", GooseButtonKind.Secondary) { onEvent(TodayEvent.SelectDay(model.today)) }, tryAgain),
                saved = alsoDue,
            )
        }
        // The bar stands in every slot while the day loads. There is nothing to act on yet.
        !model.isToday || snapshot == null -> Unit
        state == TodayStatusState.SafeMode -> GooseCard(
            title = "Goose is in safe mode",
            lines = listOf("It closed by itself a few times, so the strap and background work are off.", SAFE_MODE_LOG),
            buttons = listOf(
                button("Open backup", GooseButtonKind.Secondary) { onEvent(TodayEvent.OpenLocalBackup) },
                button("Leave safe mode", GooseButtonKind.Main) { onEvent(TodayEvent.ExitSafeMode) },
            ),
            saved = alsoDue,
        )
        !model.isSample && state == TodayStatusState.DayZero && due.isEmpty() -> GooseCard(
            title = "Pair your strap", lines = listOf("Heart rate, sleep, strain and recovery come from your WHOOP strap. Doses work without one."),
            buttons = listOf(
                button("Import data", GooseButtonKind.Secondary) { onEvent(TodayEvent.OpenDataSources) },
                button("Pair strap", GooseButtonKind.Main) { onEvent(TodayEvent.OpenPairing) },
            ),
        )
        due.isNotEmpty() && choices != null -> TodayDueNow(
            due, choices, model.lots, model.nowEpochSec, model.today, model.zone,
            mark = { id -> levels?.mark(id) ?: TodayLevels.mark(id, (null as TodayCoreBase?).spec(id)) },
            open = { onEvent(TodayEvent.LogDose(it.compoundId)) }, openSaved = { onEvent(TodayEvent.OpenDoseDetail(it)) },
            programsNotRead = notRead,
        )
        model.day?.sleepSettled != false && !vitals.taggedSickToday && !vitals.restModeActive && (vitals.feverFlagged || vitals.shiftedCount >= 2) -> GooseCard(
            title = "Possible sign of illness",
            lines = if (vitals.feverFlagged) listOf("Skin temperature was well above usual in this night.") else emptyList(),
            buttons = listOf(button("Open Recovery", GooseButtonKind.Main) { onEvent(TodayEvent.OpenRecovery) }),
            // Which ones, each with its reading.
            rows = {
                GooseRows(inSheet = true) {
                    for (lane in vitals.lanes.filter { it.isOutsideBand }) {
                        GooseListRow(title = lane.label, kind = GooseRowKind.Fact(lane.currentText), inSheet = true)
                    }
                }
            },
        )
        state is TodayStatusState.StaleSync -> GooseCard(
            title = "No new data from the strap",
            lines = listOf(GooseFormatter.synced(model.strapChrome.syncAtForStatus, model.nowEpochSec, model.zone)),
            buttons = listOf(
                if (model.strapChrome.connected) button("Sync now", GooseButtonKind.Main) { onEvent(TodayEvent.SyncNow) }
                else button("Open Strap", GooseButtonKind.Main) { onEvent(TodayEvent.OpenStrapHub) },
            ),
        )
        state == TodayStatusState.BatteryRestricted -> GooseCard(
            title = "Android may stop the strap", lines = listOf("Its battery limits can pause Goose in the background, and then nothing syncs."),
            buttons = listOf(button("Allow", GooseButtonKind.Main) { onEvent(TodayEvent.AllowBackground) }),
        )
        stressHiddenOn != model.today.toString() && (model.reads.stress.value?.isHigh == true || model.hasNudge) -> {
            fun hide() {
                stressHiddenOn = model.today.toString()
                onEvent(TodayEvent.DismissStressNudge)
            }
            GooseCard(
                title = "Stress is high", lines = listOf("Daytime stress has stayed high."),
                buttons = listOf(
                    button("Not now", GooseButtonKind.Secondary) { hide() },
                    button("Breathe", GooseButtonKind.Main) {
                        hide()
                        onEvent(TodayEvent.OpenBreathe)
                    },
                ),
            )
        }
    }
    // The due card says it by itself.
    if (due.isEmpty() || choices == null || snapshot?.dayReadFailed == true || state == TodayStatusState.SafeMode) TodayProgramsNotRead(notRead, Modifier.padding(top = GooseSpacing.S8))
}

/** The strap saw the heart settle into stress within the last hour, and the user wants to hear of it. */
private val TodayUiModel.hasNudge: Boolean
    get() = stressCheckInEnabled && stressNudge?.let { nowEpochSec * 1_000 - it.firedAtMs <= 60L * 60_000L } == true

private const val SAFE_MODE_LOG = "The crash log is in Settings"

/** A slot that is there only sometimes, said so that the compiler knows it draws. */
private fun slot(content: @Composable () -> Unit): @Composable () -> Unit = content

private fun button(label: String, kind: GooseButtonKind, run: () -> Unit) = GooseSheetButton(GooseAction(label, run = run), kind)

// ---- The dial ----

@Composable
private fun TodayDial(
    model: TodayUiModel, facts: TodayFacts, base: TodayCoreBase?, levels: TodayLevels?, compound: Pair<String, GooseDialCompound>?, twin: TodayTwin?,
    extras: TwinPageExtras, goose: @Composable () -> Unit, onEvent: (TodayEvent) -> Unit, chooseCompound: (() -> Unit)?,
) {
    val snapshot = model.snapshot
    val core = base?.core
    val heart = remember(snapshot?.dayProfile, snapshot?.circadian36h) {
        TodayTimeStreamEngine.dialHeartRate(snapshot?.dayProfile?.hrSamples.orEmpty(), snapshot?.circadian36h).sortedBy { it.ts }
    }
    val stored = snapshot?.dayProfile?.pk24hSnap?.todayDoses.orEmpty()
    BoxWithConstraints(contentAlignment = Alignment.TopCenter) {
        GooseDial(
            zone = model.zone, dayStart = core?.windowStartEpochSec ?: dayStart(model), isToday = model.isToday, now = model.nowEpochSec,
            recovery = TodayMetrics.recovery(facts),
            read = { moment -> TodayDialModel.read(moment, heart, levels, compound?.first) },
            openTimeline = { onEvent(TodayEvent.OpenTimeline36h) }, openPond = { onEvent(TodayEvent.OpenPond) }, pond = goose,
            modifier = Modifier.testTag("today.dial"),
            // A night that still arrives has no end yet, so it is not on the ring.
            sleep = core?.sleepArc?.takeIf { !facts.isOpen && it.endEpochSec > it.startEpochSec }?.let { GooseDialSpan(it.startEpochSec, it.endEpochSec) },
            bedCompound = compound?.second,
            doses = remember(core, levels, stored, model.zone) {
                if (core == null || levels == null) emptyList() else TodayDialModel.doses(core, levels, stored, model.zone)
            },
            bed = core?.bedBeam,
            band = snapshot?.let(TodayMetrics::band)
                ?: GooseDialBand.Words(if (facts.failed) "Recovery" else GooseFormatter.loading(model.selectedDate, model.today)),
            comparison = TodayMetrics.comparison(facts), chooseCompound = chooseCompound,
            says = extras.whisper?.let { TodayDialModel.says(twin?.plan?.state, twin?.signal, extras.whisperIsCombo, model.isToday) },
        )
        // A tap on the figure or its words opens Recovery. GooseDial has no way of its own for that, so the door stands over them, at the
        // place its sizes give: under the goose, inside the inner ring.
        val radius = minOf(maxWidth, GooseDialSize.Widest) / 2
        val centre = GooseDialSize.centre(radius)
        Box(
            Modifier
                .offset(y = radius - centre + GooseDialSize.Headroom - GooseDialSize.GooseTop + GooseDialSize.WaterFoot)
                .size(centre, GooseDialSize.Tap * 2)
                .testTag("today.vital.recovery")
                .semantics { contentDescription = "Open Recovery" }
                .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button) { onEvent(TodayEvent.OpenRecovery) },
        )
    }
}

/** Where the beam for bed stands. A bedtime nobody set has none, because nobody goes to bed then. */
private val CoreGooseWire.CoreTodaySnapshot.bedBeam: Long? get() = bedtimeEpochSec.takeIf { bedtimeAssumed == null }

/** 04:00 of the day, before the core has said so. */
private fun dayStart(model: TodayUiModel): Long = com.noop.biohack.BiologicalDayWindow.of(model.selectedDate, model.zone).startEpochSec

/**
 * Under the dial's own key: where the bedtime is from or that nobody set one, the last score with its own date while a night arrives, and what to do when
 * that night was not processed.
 */
@Composable
private fun UnderTheDial(model: TodayUiModel, facts: TodayFacts, core: CoreGooseWire.CoreTodaySnapshot?, onEvent: (TodayEvent) -> Unit) {
    Column {
        val from = model.snapshot?.dayProfile?.pk24hSnap?.bedtimeFrom
        if (core?.bedtimeAssumed != null) {
            AssumedBedtimeLine(core.bedtimeEpochSec, model.zone, open = { onEvent(TodayEvent.OpenBedtime) }.takeIf { model.isToday })
        } else if (core != null && from != null) {
            GooseText(from, GooseType.Detail)
        }
        TodayMetrics.lastScore(facts)?.let { (day, score) ->
            GooseListRow(
                title = GooseFormatter.lastScore(day, model.today), kind = GooseRowKind.Value(GooseShown.Value(GooseFormatter.percent(score))),
                modifier = Modifier.testTag("today.lastScore"), open = { onEvent(TodayEvent.OpenRecovery) },
            )
        }
        model.snapshot?.wakeGroup?.takeIf { facts.isOpen }?.let { TodayNightToProcess(it) }
    }
}

/** Asks the core once to finish the night the user woke from. It speaks only when that did not work. */
@Composable
internal fun TodayNightToProcess(night: NightActions, actions: SleepActions = SleepActions.shared) {
    val target = night.wakeTarget ?: return
    val canProcess = remember(night, actions) { actions.readerIntegrated && SleepControl.Process in actions.controls(night, wakeSlot = true, settling = true) }
    var failed by rememberSaveable(target.id) { mutableStateOf(false) }
    var attempted by rememberSaveable(target.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun process() {
        scope.launch { failed = actions.confirm(target) is SleepActions.Result.Failure }
    }
    LaunchedEffect(target.id, canProcess) {
        if (canProcess && !attempted) {
            attempted = true
            process()
        }
    }
    if (canProcess && failed) GooseProblemLine("Last night is not processed", retry = GooseAction("Try again") { process() })
}

/** "On the dial": one row for each compound on board with a curve. A tap chooses and closes. */
@Composable
private fun TodayDialSheet(
    model: TodayUiModel, levels: TodayLevels, onBoard: TodayOnBoard?, choice: CoreBiohack.LevelChoice?, current: String?, bed: Long,
    choose: (String) -> Unit, close: () -> Unit,
) {
    val rows = onBoard?.rows.orEmpty().map { it.id }.ifEmpty { choice?.drawn.orEmpty() }.mapNotNull { levels[it] }
    GooseSheet(title = "On the dial", dismiss = close, footer = {}, modifier = Modifier.testTag("screen.onTheDial")) {
        GooseRows(inSheet = true) {
            for (level in rows) {
                val shown = levels.shown(level.id, if (model.isToday) model.nowEpochSec else bed)
                val limit = level.limit?.let { level.curve.measure.amount(it) }
                GooseListRow(
                    title = level.curve.name, kind = GooseRowKind.Pick(level.id == current), mark = level.curve.mark, inSheet = true,
                    detail = shown?.let { if (model.isToday) GooseFormatter.levelNow(it, limit) else GooseFormatter.levelAt(it, bed, model.zone) },
                    open = { choose(level.id) },
                )
            }
        }
    }
}

/** A limit, which is an amount and no level, so it has no `est.` */
private fun GooseLevelMeasure.amount(number: Double): GooseReadout = when (this) {
    is GooseLevelMeasure.Dose -> GooseFormatter.amount(number, unit)
    GooseLevelMeasure.BloodAlcohol -> GooseFormatter.bloodAlcohol(number, estimated = false)
}

// ---- On board ----

@Composable
private fun onBoardSection(
    model: TodayUiModel, facts: TodayFacts, start: Long?, end: Long?, bed: Long?, onBoard: TodayOnBoard?, onEvent: (TodayEvent) -> Unit,
): GooseSection {
    var showsAll by remember(model.selectedDate) { mutableStateOf(false) }
    val rows = onBoard?.rows.orEmpty()
    val shown = if (showsAll) rows else rows.take(TodayOnBoard.FIRST)
    val from = start ?: dayStart(model)
    val waits = facts.journalWaiting
    return GooseSection(
        title = "On board", count = rows.size.takeIf { it > 0 }, action = GooseAction("Schedule") { onEvent(TodayEvent.OpenSchedule) }, opensPage = true,
        note = onBoard?.almostGone?.let { slot { GooseText(it, GooseType.Detail) } },
        above = {
            edgeToEdge {
                GooseLevelPlot(
                    curves = onBoard?.curves.orEmpty(), others = onBoard?.others.orEmpty(), start = from,
                    end = end ?: GooseDialClock.dayEnd(from, model.zone), zone = model.zone, height = 138.dp,
                    now = model.nowEpochSec.takeIf { model.isToday }, bed = bed,
                    emptyReason = if (onBoard == null) GooseMissing.NotLoaded else GooseMissing.NotLogged,
                    loading = onBoard == null && waits == GooseShown.Loading, ownUnit = onBoard != null && onBoard.curves.size == 1 && onBoard.others.isEmpty(),
                )
            }
        },
        below = if (rows.size <= shown.size) null else slot {
            GooseButton(GooseFormatter.showMore(rows.size - shown.size), GooseButtonKind.Quiet) { showsAll = true }
        },
    ) {
        for (row in shown) {
            GooseListRow(
                title = row.name, kind = GooseRowKind.Value(row.shown), detail = row.detail, mark = row.mark,
                modifier = Modifier.testTag("today.onBoard.row.${row.id}"), open = { onEvent(TodayEvent.OpenCompound(row.id)) },
            )
        }
    }
}

// ---- Logged ----

@Composable
private fun loggedSection(model: TodayUiModel, facts: TodayFacts, slots: TodayScreenSlots, onEvent: (TodayEvent) -> Unit): GooseSection {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val iso = model.selectedDate.toString()
    // The question that was answered here. It keeps its row until the user leaves, so a second quick tap answers nothing unread.
    var asked by remember(iso) { mutableStateOf<JournalCatalogItem?>(null) }
    // What was tapped, until the day is read again. Null inside it is a tap that cleared.
    var tapped by remember(iso) { mutableStateOf<TappedAnswer?>(null) }
    var saving by remember(iso) { mutableStateOf(false) }
    var problem by remember(iso) { mutableStateOf<String?>(null) }
    val isActive = LocalGooseDoorIsActive.current
    LaunchedEffect(isActive) {
        if (!isActive) {
            asked = null
            tapped = null
            problem = null
        }
    }
    LaunchedEffect(model.reads) { tapped = null }

    val checkIn = model.reads.checkIn.value
    val time = Instant.ofEpochSecond(model.nowEpochSec).atZone(model.zone).toLocalTime()
    val projectedCheckIn = com.noop.projectTodayBehaviourCheckIn(
        checkIn = checkIn,
        asked = asked,
        hasOptimisticTap = tapped != null,
        optimisticAnswer = tapped?.answer,
        minuteOfDay = time.hour * 60 + time.minute,
    )

    fun give(item: JournalCatalogItem, answer: Boolean?) {
        if (saving) return
        asked = item
        tapped = TappedAnswer(answer)
        problem = null
        saving = true
        scope.launch {
            if (TodayReads.answer(context, iso, item.canonical, answer)) {
                // Every page reads the day again. From then on the stored answer stands in the row.
                CoreReaderState.noteDataChanged()
                onEvent(TodayEvent.NoteLocalMutation)
            } else {
                tapped = null
                problem = "Not saved. The answer is as it was."
            }
            saving = false
        }
    }

    return GooseSection(
        title = if (model.isToday) "Logged today" else "Logged that day",
        note = slots.activityConfirmation?.takeIf { model.isToday }?.let { slot { it(model) } },
        below = slots.concierge?.takeIf { model.conciergeComposerEnabled }?.let { slot { it(model, onEvent) } },
    ) {
        GooseListRow("Doses", doses(model, facts), Modifier.testTag("today.row.doses"), open = { onEvent(TodayEvent.OpenDoses) })
        GooseListRow(
            "Behaviours", behaviours(model, projectedCheckIn.answeredCount, projectedCheckIn.totalCount),
            Modifier.testTag("today.row.behaviours"), open = { onEvent(TodayEvent.OpenBehaviours) },
        )
        val next = projectedCheckIn.nextQuestion
        if (model.isToday && next != null) {
            GooseListRow(
                next.display, GooseRowKind.Answer(projectedCheckIn.nextCurrentAnswer) { give(next, it) },
                Modifier.testTag("today.question"), enabled = !saving, problem = problem,
            )
        }
        GooseListRow("Food and energy", food(facts), Modifier.testTag("today.row.food"), open = { onEvent(TodayEvent.OpenFoodEnergy) })
        // A session that runs is said here, and the row goes back to it.
        val running = model.activeWorkoutSportName?.takeIf { model.isToday }
        GooseListRow(
            "Activity",
            when {
                running != null -> GooseRowKind.Link(running)
                model.snapshot == null -> GooseRowKind.Value(facts.waiting)
                else -> GooseRowKind.Link(if (model.dayWorkouts.isEmpty()) "None" else GooseFormatter.sessions(model.dayWorkouts.size))
            },
            Modifier.testTag("today.row.activity"), detail = if (running != null) "In progress" else null,
            open = { onEvent(if (running != null) TodayEvent.OpenLiveWorkout else TodayEvent.OpenStrain) },
        )
    }
}

private class TappedAnswer(val answer: Boolean?)

private fun doses(model: TodayUiModel, facts: TodayFacts): GooseRowKind {
    val snapshot = model.snapshot ?: return GooseRowKind.Value(facts.waiting)
    val core = facts.core
    if (model.isToday) {
        return if (core == null) GooseRowKind.Value(facts.journalWaiting) else GooseRowKind.Link(TodayLogged.doses(snapshot, core, model.zone))
    }
    return when (val past = model.reads.pastDoses) {
        TodayAnswer.Loading -> GooseRowKind.Value(GooseShown.Loading)
        TodayAnswer.Failed -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.NotLoaded))
        is TodayAnswer.Known -> GooseRowKind.Link(past.found?.let(TodayLogged::doses) ?: "None")
    }
}

private fun behaviours(model: TodayUiModel, count: Int?, of: Int): GooseRowKind = when {
    model.reads.checkIn == TodayAnswer.Failed -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.NotLoaded))
    count == null -> GooseRowKind.Value(GooseShown.Loading)
    of == 0 || count == 0 && !model.isToday -> GooseRowKind.Link("None")
    else -> GooseRowKind.Link(GooseFormatter.answered(count, of))
}

private fun food(facts: TodayFacts): GooseRowKind {
    val snapshot = facts.snapshot ?: return GooseRowKind.Value(facts.waiting)
    if (snapshot.doseRead == TodayRead.Loading) return GooseRowKind.Value(GooseShown.Loading)
    val eaten = snapshot.nutritionSummary?.takeIf { it.hasLoggedMeals } ?: return GooseRowKind.Link(GooseMissing.NotLogged.text)
    return GooseRowKind.Link(GooseFormatter.eaten(eaten.totalKcal))
}

// ---- Vitals ----

private fun vitalsSection(model: TodayUiModel, facts: TodayFacts, onEvent: (TodayEvent) -> Unit) = GooseSection(title = "Vitals") {
    GooseListRow(
        "Health monitor", if (model.snapshot == null) GooseRowKind.Value(facts.waiting) else TodayVitals.row(facts),
        Modifier.testTag("today.row.health"), open = { onEvent(TodayEvent.OpenHealthMonitor) },
    )
    val stress = when (val read = model.reads.stress) {
        TodayAnswer.Loading -> facts.waiting
        TodayAnswer.Failed -> GooseShown.Missing(GooseMissing.NotLoaded)
        is TodayAnswer.Known -> read.found.mean?.let { GooseShown.Value(GooseFormatter.scaleEnd(it, unit = "", decimals = 1)) }
            ?: GooseShown.Missing(if (read.found.reason == "not_worn") GooseMissing.NotWorn else GooseMissing.NotEnoughHeartRate)
    }
    GooseListRow(
        "Stress", GooseRowKind.Value(stress), Modifier.testTag("today.row.stress"),
        detail = if (stress is GooseShown.Value) "Daytime stress, paced breathing" else null, open = { onEvent(TodayEvent.OpenStress) },
    )
}
