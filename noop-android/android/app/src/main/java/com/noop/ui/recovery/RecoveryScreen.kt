package com.noop.ui.recovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseNeeds
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.GooseTemperatureUnit
import com.noop.biohack.format.dayDidNotLoad
import com.noop.biohack.format.lastScore
import com.noop.biohack.format.loading
import com.noop.biohack.format.moreToFirstScore
import com.noop.biohack.format.needs
import com.noop.biohack.format.nightsSoFar
import com.noop.core.runCatchingCancellable
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseSessionClocks
import com.noop.prefs.TemperatureUnit
import com.noop.ui.AppViewModel
import com.noop.ui.GooseStrapNow
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseChoice
import com.noop.ui.designsystem.components.GooseChoiceLayout
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseNight
import com.noop.ui.designsystem.components.GooseNightColour
import com.noop.ui.designsystem.components.GooseNightPlot
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.designsystem.rememberStoredTemperatureUnit
import com.noop.ui.resolveCalibrationStatusForDay
import com.noop.ui.today.GooseCalibrationStage
import com.noop.ui.trends.GooseMetricKey
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

/**
 * Recovery for one day: the score, the nights before it, what moved it, the night it came from, what was on board, and the two switches
 * that keep a day out of the usual ranges. The twin of `RecoveryDetailScreen.swift`.
 *
 * It works nothing out. What it shows comes from the core ([RecoveryDay], [RecoveryScoring], [RecoveryBoard]), and which word stands for
 * what is missing from [RecoveryWords]. Each read belongs to one day, so nothing of another day ever stands under this date.
 *
 * It opens on 7 nights, as the iPhone's does. What the user chose stays for as long as the page is open.
 *
 * [onSelectDay] is told every day chosen here. The page shows that day at once, also when nobody listens.
 */
@Composable
fun RecoveryScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange, LocalDate) -> Unit = { _, _, _ -> },
    onRangeChanged: (GooseChartRange) -> Unit = {},
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
    onOpenHealthMonitor: () -> Unit = {},
    onOpenBreatheStress: () -> Unit = {},
    onSelectDay: (LocalDate) -> Unit = {},
    onOpenCalendar: () -> Unit = {},
    onOpenSleep: ((LocalDate) -> Unit)? = null,
    onOpenCompound: ((compoundId: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var epochDay by rememberSaveable(selectedDate) { mutableLongStateOf(selectedDate.toEpochDay()) }
    val day = LocalDate.ofEpochDay(epochDay)
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val journal by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val nights by viewModel.recentDays.collectAsStateWithLifecycle()
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    var tries by remember { mutableIntStateOf(0) }
    val reading = remember(resumes, revision, day, tries) { GooseSessionClocks.current().capture() }
    val zone = reading.zone
    val today = reading.logicalDay

    var read by remember(day, revision, zone) { mutableStateOf<RecoveryRead<RecoveryDay>>(RecoveryRead.Loading) }
    var scoring by remember(day, revision, zone) { mutableStateOf<RecoveryRead<RecoveryScoring>>(RecoveryRead.Loading) }
    LaunchedEffect(day, revision, nights, reading, tries) {
        if (read is RecoveryRead.NotLoaded) read = RecoveryRead.Loading
        read = RecoveryRead.at(reading, revision) { RecoveryDay.read(context, day, viewModel::resolveCalibrationStatusForDay) }
    }
    LaunchedEffect(day, revision, reading, tries) {
        scoring = RecoveryRead.at(reading, revision) { RecoveryScoring.read(context, day) }
    }
    // The day's hours are the window of the levels, so they are read once the day is there.
    val hours = read.answer?.hours(zone)
    var board by remember(day, revision, hours, journal, zone) { mutableStateOf<RecoveryRead<RecoveryBoard>>(RecoveryRead.Loading) }
    LaunchedEffect(day, revision, hours, journal, reading, tries) {
        if (hours != null) board = RecoveryRead.at(reading, revision) { RecoveryBoard.read(context, day, hours, zone) }
    }

    val rest = rememberRestMode()
    var sick by remember(day) { mutableStateOf<RadarJournalFlags?>(null) }
    var flip by remember(day) { mutableStateOf<SickFlip?>(null) }
    LaunchedEffect(day, revision) { sick = loadRadarJournalFlags(viewModel, day) }

    fun turnSick(on: Boolean, fromCard: Boolean) {
        val before = sick ?: return
        if (flip?.isSaving == true || before.sick == on) return
        flip = SickFlip(on, isSaving = true, isFromCard = fromCard)
        scope.launch {
            val pressed = runCatchingCancellable { pressStoredSickTag(viewModel, day, before) }.getOrNull()
            pressed?.let { sick = it.flags }
            flip = when (pressed?.note) {
                SICK_TAG_HELD_BY_ANOTHER_ANSWER ->
                    SickFlip(on, isFromCard = fromCard, problem = "Another answer of this day still says sick.", canRetry = false)
                null -> if (pressed != null) null else SickFlip(on, isFromCard = fromCard, problem = RecoveryWords.notSaved(isRest = false, wanted = on))
                else -> SickFlip(on, isFromCard = fromCard, problem = RecoveryWords.notSaved(isRest = false, wanted = on))
            }
        }
    }

    val isToday = !day.isBefore(today)
    val leftOut = read.answer?.leftOut
    val restSwitch = if (isToday) {
        RecoverySwitch(
            isOn = rest.saving ?: rest.isActive, enabled = rest.canChange,
            problem = rest.notSaved?.let { RecoveryWords.notSaved(isRest = true, wanted = it) }, retry = rest.notSaved, change = rest::turn,
            hasFailed = rest.isUnread,
        )
    } else {
        // The window on this phone is the newest one only. An older day that is left out, and is not a sick one, was in one before it.
        val inWindow = isRestModeActiveForDate(rest.window, day, today, reading.epochMs, zone)
        val isLeftOut = leftOut?.contains(day.toString())
        RecoverySwitch(
            isOn = when {
                inWindow -> true
                isLeftOut == false -> false
                isLeftOut == true && sick?.sick == false -> true
                else -> null
            },
            isRead = leftOut != null && sick != null, change = null,
        )
    }
    val shownFlip = flip?.takeIf { !it.isFromCard }
    val sickSwitch = RecoverySwitch(
        isOn = flip?.takeIf { it.isSaving }?.on ?: sick?.sick, isRead = sick != null, enabled = flip?.isSaving != true,
        problem = shownFlip?.problem, retry = shownFlip?.on?.takeIf { shownFlip.canRetry }, change = { turnSick(it, fromCard = false) },
    )
    RecoveryContent(
        page = RecoveryPage(
            day = day, today = today, now = reading.epochSec, zone = zone, read = read, scoring = scoring, board = board,
            rest = restSwitch, sick = sickSwitch, isMarkedUnwell = sick?.sick, cardProblem = flip?.takeIf { it.isFromCard }?.problem, strap = LocalGooseStrapNow.current,
            temperature = if (rememberStoredTemperatureUnit() == TemperatureUnit.FAHRENHEIT) GooseTemperatureUnit.Fahrenheit
            else GooseTemperatureUnit.Celsius,
        ),
        actions = RecoveryActions(
            back = onBack, openCalendar = onOpenCalendar, retry = { tries++ }, markSick = { turnSick(true, fromCard = true) },
            select = {
                epochDay = it.toEpochDay()
                onSelectDay(it)
            },
            openMetric = { onOpenMetric(it, GooseChartRange.D30, day) }, openSleep = onOpenSleep?.let { open -> { open(day) } },
            openHealthMonitor = onOpenHealthMonitor, openStress = onOpenBreatheStress,
            openCompound = { id -> if (onOpenCompound != null) onOpenCompound(id) else onOpenBodyLoadPk(day.toEpochDay()) },
        ),
        onRangeChanged = onRangeChanged,
    )
}

/** Where the user last put the sick switch. It is gone once the answer is stored. With a [problem] it was not saved. */
private data class SickFlip(
    val on: Boolean,
    val isSaving: Boolean = false,
    /** It was the button of the card, so what went wrong stands under that. */
    val isFromCard: Boolean = false,
    val problem: String? = null,
    val canRetry: Boolean = true,
)

/** One of the two switches. With no [change] the day only shows how it stands. */
internal class RecoverySwitch(
    /** Null when nobody can tell. */
    val isOn: Boolean?,
    val isRead: Boolean = true,
    /** It could not be read. */
    val hasFailed: Boolean = false,
    val enabled: Boolean = true,
    val problem: String? = null,
    /** What to try again, or null when another try would not help. */
    val retry: Boolean? = null,
    val change: ((Boolean) -> Unit)?,
)

/** Everything the page shows. */
internal class RecoveryPage(
    val day: LocalDate,
    val today: LocalDate,
    val now: Long,
    val zone: ZoneId,
    val read: RecoveryRead<RecoveryDay>,
    val scoring: RecoveryRead<RecoveryScoring>,
    val board: RecoveryRead<RecoveryBoard>,
    val rest: RecoverySwitch,
    val sick: RecoverySwitch,
    /** As it is stored, whatever the switch shows while it is being saved. Null while it is read. */
    val isMarkedUnwell: Boolean? = null,
    val cardProblem: String? = null,
    val strap: GooseStrapNow? = null,
    val temperature: GooseTemperatureUnit = GooseTemperatureUnit.Celsius,
) {
    val isToday: Boolean get() = !day.isBefore(today)
    val hasFailed: Boolean get() = read is RecoveryRead.NotLoaded
    val figure: GooseShown
        get() = when (val read = read) {
            RecoveryRead.Loading -> GooseShown.Loading
            RecoveryRead.NotLoaded -> GooseShown.Missing(GooseMissing.NotLoaded)
            is RecoveryRead.Done -> RecoveryWords.score(read.value)
        }
}

internal class RecoveryActions(
    val back: () -> Unit = {},
    val select: (LocalDate) -> Unit = {},
    val openCalendar: () -> Unit = {},
    val retry: () -> Unit = {},
    val markSick: () -> Unit = {},
    val openMetric: (GooseMetricKey) -> Unit = {},
    val openSleep: (() -> Unit)? = null,
    val openHealthMonitor: () -> Unit = {},
    val openStress: () -> Unit = {},
    val openCompound: (String) -> Unit = {},
)

internal const val RECOVERY_PAGE_TAG = "screen.recoveryDetail"

/** The page itself, on what it is given. */
@Composable
internal fun RecoveryContent(
    page: RecoveryPage,
    actions: RecoveryActions,
    onRangeChanged: (GooseChartRange) -> Unit = {},
) {
    var range by rememberSaveable { mutableIntStateOf(RecoveryDay.RANGES.first()) }
    var showsScoring by rememberSaveable(page.day) { mutableStateOf(false) }
    val day = page.read.answer
    GooseDetailPage(
        header = header(page, actions),
        modifier = Modifier.testTag(RECOVERY_PAGE_TAG),
        card = card(page, actions),
        figure = { GooseFigure(shown = page.figure, size = GooseFigureSize.Large, supporting = supporting(page)) },
        stateLine = stateLine(page),
        history = {
            History(page, range, actions.select) { count ->
                range = count
                GooseChartRange.entries.firstOrNull { it.days == count.toLong() }?.let(onRangeChanged)
            }
        },
        parts = listOf(recoveryContributors(page.read, page.scoring, page.temperature, page.isToday, actions.openMetric)),
        source = listOf(
            recoveryNight(page.read, page.isToday, page.zone),
            recoveryOnBoard(day, page.board, page.isToday, page.now, page.zone, page.hasFailed, actions.openCompound),
        ),
        switches = listOf(baselines(page)),
        related = listOf(related(page, actions) { showsScoring = true }),
    )
    if (showsScoring && day != null) RecoveryScoringSheet(day, page.scoring, page.temperature) { showsScoring = false }
}

private fun header(page: RecoveryPage, actions: RecoveryActions) = GooseHeader(
    title = "Recovery", back = GooseAction("Back", run = actions.back),
    trailing = GooseHeaderTrailing.Strap(page.strap?.state ?: GooseStrapState.NonePaired, open = page.strap?.open),
    day = GooseHeaderDay.of(
        page.day, page.today, syncedAt = page.strap?.syncedAt, now = page.now, zone = page.zone, select = actions.select,
        openCalendar = actions.openCalendar,
    ),
)

/** A day that did not load, or a sign of illness that the user has not answered yet. */
private fun card(page: RecoveryPage, actions: RecoveryActions): (@Composable () -> Unit)? {
    if (page.hasFailed) return {
        val again = GooseSheetButton(GooseAction("Try again", run = actions.retry), GooseButtonKind.Main)
        val back = GooseSheetButton(GooseAction("Go to today", run = { actions.select(page.today) }), GooseButtonKind.Secondary)
        GooseCard(
            title = GooseFormatter.dayDidNotLoad(page.day, page.today),
            lines = listOf("Goose could not read this day from the phone.") + if (page.isToday) emptyList() else listOf("Other days still work."),
            buttons = if (page.isToday) listOf(again) else listOf(back, again),
        )
    }
    val day = page.read.answer ?: return null
    val asks = day.isSettled && page.scoring.answer?.drivers?.feverFlagged == true && page.isMarkedUnwell == false
    if (!asks) return null
    return {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseCard(
                title = "Possible sign of illness",
                lines = listOfNotNull(
                    "Skin temperature was well above usual in this night.", "The score is unchanged.".takeIf { day.score != null },
                ),
                buttons = listOf(GooseSheetButton(GooseAction("Mark as sick", enabled = page.sick.enabled, run = actions.markSick), GooseButtonKind.Main)),
            )
            page.cardProblem?.let { GooseProblemLine(it) }
        }
    }
}

/** Beside a score its band and how it compares. Beside a missing one how far a new user is, or the last score under its own date. */
private fun supporting(page: RecoveryPage): GooseSupporting? {
    val day = page.read.answer ?: return null
    day.score?.let {
        val (band, tone) = RecoveryWords.band(day)
        return GooseSupporting.Reading(band, RecoveryWords.against7Days(it, day), line = "vs 7 days", tone = tone)
    }
    val calibration = day.calibration
    if (calibration != null && calibration.nightsUntilRecovery > 0) {
        return GooseSupporting.Reading(
            "Nights so far", GooseShown.Value(GooseFormatter.nightsSoFar(calibration.validNights, GooseCalibrationStage.SEED_NIGHTS)),
            line = GooseFormatter.moreToFirstScore(calibration.nightsUntilRecovery),
        )
    }
    val (night, score) = RecoveryWords.lastScore(day) ?: return null
    return GooseSupporting.Reading(
        GooseFormatter.lastScore(night, page.today), GooseShown.Value(GooseFormatter.percent(score)),
        line = if (page.isToday) "Not for last night" else "Not for that night",
    )
}

private fun stateLine(page: RecoveryPage): (@Composable () -> Unit)? {
    val day = page.read.answer ?: return null
    if (day.score == null) return (page.figure as? GooseShown.Missing)?.let { missingLine(it.reason, day, page.isToday) }
    // Nights whose stored scores are of an older build, the week before the day included.
    val rebuild = day.rebuild?.takeIf { it.waits(day.date.minusDays(6)) }
    val words = when {
        rebuild != null -> GooseMissing.Rebuilding(rebuild.daysDone, rebuild.daysTotal).text
        // The phone has nothing to work this score out from, so the page says whose it is.
        day.beats.isEmpty() -> RecoveryWords.source(day)
        else -> null
    }
    return if (words == null) null else ({ GooseText(words, GooseType.Body) })
}

private fun missingLine(reason: GooseMissing, day: RecoveryDay, isToday: Boolean): (@Composable () -> Unit)? {
    fun said(words: String): @Composable () -> Unit = { GooseText(words, GooseType.Body) }
    fun titled(title: String, words: String): @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            GooseText(title, GooseType.RowTitle)
            GooseText(words, GooseType.Body)
        }
    }
    return when (reason) {
        GooseMissing.Settling -> said("Last night is still settling")
        GooseMissing.NoSleep -> titled(if (isToday) "No sleep found last night" else "No sleep found that night", "There was no stretch of sleep to score.")
        GooseMissing.NotWorn -> titled(if (isToday) "Not worn last night" else "Not worn that night", "The strap was off, so there is nothing to score.")
        GooseMissing.WatchOnly -> titled(
            if (isToday) "Only a watch last night" else "Only a watch that night",
            "A watch measures another kind of HRV, so there is no Recovery from it.",
        )
        GooseMissing.NoNights -> said("Wear the strap while you sleep. A score compares a night with your own usual ones.")
        is GooseMissing.TooFewNights -> said("A score compares a night with your own usual ones.")
        GooseMissing.TooFewCleanBeats, GooseMissing.NotEnoughHeartRate ->
            said(GooseFormatter.needs(GooseNeeds.Recovery(has = day.row?.hrv != null, hasRestingHeartRate = day.row?.restingHr != null)))
        else -> null
    }
}

/** The nights, the range choice under them and the line that sums them up. */
@Composable
private fun History(page: RecoveryPage, range: Int, select: (LocalDate) -> Unit, choose: (Int) -> Unit) {
    val day = page.read.answer
    val nights = remember(page.read, page.day, range) {
        day?.let { RecoveryWords.nights(it, range) } ?: (range - 1 downTo 0).map {
            GooseNight(page.day.minusDays(it.toLong()), if (page.hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading, height = 0.0)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            edgeToEdge {
                GooseNightPlot(
                    nights, GooseNightColour.Bands, chosen = page.day, today = page.today, open = select, guides = RecoveryWords.guides, spoken = "Recovery",
                )
            }
            GooseChoice(
                options = RecoveryDay.RANGES.map { GooseChoiceOption(it.toString(), GooseFormatter.counted(it, "night")) },
                selected = range.toString(), select = { id -> id.toIntOrNull()?.let(choose) }, layout = GooseChoiceLayout.Range,
            )
        }
        Column {
            val lines = when {
                page.hasFailed -> listOf(GooseMissing.NotLoaded.text)
                day == null -> listOf(GooseFormatter.loading(page.day, page.today))
                else -> day.spans.getValue(range).lines()
            }
            for (line in lines) GooseText(line, GooseType.Detail)
        }
    }
}

private fun baselines(page: RecoveryPage) = GooseSection("Baselines") {
    SwitchRow(
        page, page.rest, "Rest mode", if (page.isToday) "Keeps today out of your usual ranges" else "Keeps this day out of your usual ranges",
    )
    SwitchRow(
        page, page.sick, if (page.isToday) "Sick today" else "Sick that day",
        "Keeps this night's heart rate and HRV out of your usual ranges. The score does not change",
    )
}

/** Off until the day is there, because a flip writes to that day. */
@Composable
private fun SwitchRow(page: RecoveryPage, switch: RecoverySwitch, title: String, detail: String) {
    val change = switch.change
    when {
        page.hasFailed || switch.hasFailed -> GooseListRow(title = title, kind = GooseRowKind.NotYet(GooseMissing.NotLoaded.text))
        page.read is RecoveryRead.Loading || !switch.isRead ->
            GooseListRow(title = title, kind = GooseRowKind.Reading(GooseShown.Loading), detail = detail)
        change != null -> GooseListRow(
            title = title, kind = GooseRowKind.Toggle(switch.isOn == true, change), detail = detail, enabled = switch.enabled, problem = switch.problem,
            retry = switch.retry?.let { wanted -> GooseAction("Try again", enabled = switch.enabled) { change(wanted) } },
        )
        else -> GooseListRow(
            title = title, detail = detail, note = "It is turned on and off on the day itself",
            kind = if (switch.isOn == null) GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotKnown))
            else GooseRowKind.Fact(if (switch.isOn) "On" else "Off"),
        )
    }
}

private fun related(page: RecoveryPage, actions: RecoveryActions, openScoring: () -> Unit): GooseSection {
    val day = page.read.answer
    val isOpen = day?.isSettled == false
    val scoring = page.scoring.answer
    val vitals = if (day == null || isOpen || scoring == null) null else RecoveryWords.vitalsInRange(day, scoring)
    return GooseSection("Related") {
        GooseListRow(
            title = "Sleep", detail = if (day != null && RecoveryWords.hasNoNight(day)) "Add or correct sleep times" else "Stages, times and naps",
            kind = GooseRowKind.Link(readout = day?.night?.figures?.asleepMinutes?.takeIf { !isOpen }?.let(GooseFormatter::duration)),
            open = actions.openSleep,
        )
        if (day?.score != null || isOpen) {
            GooseListRow(
                title = "How it was scored", kind = GooseRowKind.Link(),
                detail = if (isOpen) GooseMissing.Settling.text else recoveryHowSure(page.scoring), open = openScoring.takeIf { !isOpen },
            )
        }
        GooseListRow(
            title = "Health monitor", kind = GooseRowKind.Link(), detail = vitals ?: "Your vitals against their usual ranges", open = actions.openHealthMonitor,
        )
        GooseListRow(title = "Stress", kind = GooseRowKind.Link(), detail = "Daytime stress, paced breathing", open = actions.openStress)
        day?.let(RecoveryWords::source)?.let {
            GooseListRow(
                title = "Where this came from", kind = GooseRowKind.Fact(), detail = it,
                note = GooseMissing.BeingWorkedOut.text.takeIf { day?.isBeingWorkedOut == true },
            )
        }
    }
}
