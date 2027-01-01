package com.noop.ui.sleep

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.noop.biohack.format.lengthRange
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.bed
import com.noop.biohack.format.count
import com.noop.biohack.format.defaultNeed
import com.noop.biohack.format.endsOn
import com.noop.biohack.format.ofWhatYouNeeded
import com.noop.biohack.format.since
import com.noop.biohack.logicalDayNow
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseAnalysisPage
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseChoice
import com.noop.ui.designsystem.components.GooseChoiceLayout
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseGuide
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseLibraryGroup
import com.noop.ui.designsystem.components.GooseLibraryPage
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMonth
import com.noop.ui.designsystem.components.GooseNight
import com.noop.ui.designsystem.components.GooseNightColour
import com.noop.ui.designsystem.components.GooseNightPlot
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.recovery.RecoveryRead
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The nights that stand on the page. The row under them opens the rest. */
private const val LISTED_NIGHTS = 7

/**
 * The nights up to one day: how long each was, what they came to, when the user sleeps, and each night by itself. The last day is the
 * page's own, so it stands as it was when the user comes back from a night. "All nights" is a page over this one, which back closes.
 */
@Composable
internal fun GooseSleepHistoryScreen(
    anchor: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenPlanner: () -> Unit,
    onOpenTrends: () -> Unit,
    onOpenNight: (LocalDate) -> Unit,
) {
    val context = LocalContext.current
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val journal by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    var tries by remember { mutableIntStateOf(0) }
    val zone = remember(resumes) { ZoneId.systemDefault() }
    val today = remember(resumes, revision) { logicalDayNow() }
    var lastDay by rememberSaveable(anchor) { mutableLongStateOf(anchor.toEpochDay()) }
    val day = LocalDate.ofEpochDay(lastDay)
    var range by rememberSaveable { mutableIntStateOf(SleepHistoryRead.RANGES.first()) }
    var showsAll by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()

    if (showsAll) {
        BackHandler { showsAll = false }
        SleepAllNightsPage(day, today, revision, back = { showsAll = false }, open = onOpenNight)
        return
    }
    var read by remember(day) { mutableStateOf<RecoveryRead<SleepHistoryRead>>(RecoveryRead.Loading) }
    LaunchedEffect(day, revision, zone, tries) {
        if (read is RecoveryRead.NotLoaded) read = RecoveryRead.Loading
        read = RecoveryRead.of { SleepHistoryRead.read(context, day, viewModel.activeStrapId, zone) }
    }
    var bed by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(today, revision, journal, zone) {
        bed = withContext(Dispatchers.IO) { GooseFormatter.bed(tonightsBedtime(context, today, zone).epochSec, zone) }
    }
    SleepHistoryPage(
        page = SleepHistoryPageData(day, today, zone, read, range, bed),
        actions = SleepHistoryActions(
            back = onBack, chooseRange = { range = it }, chooseLast = { lastDay = it.toEpochDay() }, retry = { tries++ },
            openNight = onOpenNight, openAll = { showsAll = true }, openPlanner = onOpenPlanner, openTrends = onOpenTrends,
        ),
        listState = listState,
    )
}

/** Everything the page shows. */
internal class SleepHistoryPageData(
    val day: LocalDate,
    val today: LocalDate,
    val zone: ZoneId,
    val read: RecoveryRead<SleepHistoryRead>,
    val range: Int = SleepHistoryRead.RANGES.first(),
    /** `Bed 23:00` */
    val bed: String? = null,
) {
    val hasFailed: Boolean get() = read is RecoveryRead.NotLoaded

    /** A value of the read, or why it is not there. */
    fun shown(value: (SleepHistoryRead) -> GooseShown): GooseShown = when (val read = read) {
        RecoveryRead.Loading -> GooseShown.Loading
        RecoveryRead.NotLoaded -> GooseShown.Missing(GooseMissing.NotLoaded)
        is RecoveryRead.Done -> value(read.value)
    }
}

internal class SleepHistoryActions(
    val back: () -> Unit = {},
    val chooseRange: (Int) -> Unit = {},
    val chooseLast: (LocalDate) -> Unit = {},
    val retry: () -> Unit = {},
    val openNight: (LocalDate) -> Unit = {},
    val openAll: () -> Unit = {},
    val openPlanner: () -> Unit = {},
    val openTrends: () -> Unit = {},
)

internal const val SLEEP_HISTORY_TAG = "screen.sleepHistory"

/** The page itself, on what it is given. */
@Composable
internal fun SleepHistoryPage(
    page: SleepHistoryPageData,
    actions: SleepHistoryActions,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
) {
    var picks by remember { mutableStateOf(false) }
    GooseAnalysisPage(
        header = GooseHeader(
            title = "Sleep history", titleShrinks = true, back = GooseAction("Back", run = actions.back),
            trailing = GooseHeaderTrailing.Action(
                GooseAction(GooseFormatter.endsOn(page.day, page.today), spoken = "Last day, ${GooseFormatter.longDate(page.day)}") { picks = true },
                icon = GooseIcon.Down,
            ),
        ),
        plots = { Plot(page, actions.openNight) },
        modifier = modifier.testTag(SLEEP_HISTORY_TAG), listState = listState,
        range = {
            GooseChoice(
                options = SleepHistoryRead.RANGES.map { GooseChoiceOption(it.toString(), GooseFormatter.counted(it, "night")) },
                selected = page.range.toString(), select = { id -> id.toIntOrNull()?.let(actions.chooseRange) }, layout = GooseChoiceLayout.Range,
            )
        },
        card = if (page.hasFailed) ({ NotLoadedCard(actions.retry) }) else null,
        findings = listOf(averages(page), timeInBed(page), nights(page, actions)),
        related = listOf(
            GooseSection(title = "Related") {
                GooseListRow(title = "Sleep planner", kind = GooseRowKind.Link(page.bed), open = actions.openPlanner)
                GooseListRow(title = "Trends", kind = GooseRowKind.Link("21 or 90 days"), open = actions.openTrends)
            },
        ),
    )
    if (picks) LastDaySheet(page.day, page.today, actions.chooseLast) { picks = false }
}

@Composable
private fun NotLoadedCard(retry: () -> Unit) = GooseCard(
    title = "The nights did not load", lines = listOf("Goose could not read them from the phone. They are still there."),
    buttons = listOf(GooseSheetButton(GooseAction("Try again", run = retry), GooseButtonKind.Main)),
)

/** The last day of the page, chosen in a month. Only this page turns to it: the day of Today stays where it is. */
@Composable
private fun LastDaySheet(day: LocalDate, today: LocalDate, choose: (LocalDate) -> Unit, close: () -> Unit) {
    var month by remember { mutableStateOf(day.withDayOfMonth(1)) }
    fun go(chosen: LocalDate) {
        choose(chosen)
        close()
    }
    GooseSheet(
        title = "Choose the last day", dismiss = close,
        footer = {
            if (day.isBefore(today)) GooseButton("Go to today", GooseButtonKind.Secondary, Modifier.fillMaxWidth()) { go(today) }
        },
    ) { GooseMonth(month = month, today = today, choose = ::go, turn = { month = it }, chosen = day, latest = today) }
}

@Composable
private fun Plot(page: SleepHistoryPageData, open: (LocalDate) -> Unit) {
    val read = page.read.answer
    val (nights, guides) = remember(page.read, page.day, page.range) {
        read?.let { SleepWords.columns(it, page.range) } ?: ((page.range - 1 downTo 0).map {
            GooseNight(page.day.minusDays(it.toLong()), if (page.hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading, height = 0.0)
        } to emptyList<GooseGuide>())
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        edgeToEdge {
            GooseNightPlot(
                nights, GooseNightColour.Domain(GooseTheme.tokens.sleep), chosen = page.day, today = page.today, open = open, guides = guides,
                spoken = "Time asleep",
            )
        }
        val lines = when {
            page.hasFailed -> listOf(GooseMissing.NotLoaded.text)
            read == null -> emptyList()
            else -> SleepWords.summary(read.spans.getValue(page.range).asleep)
        }
        if (lines.isNotEmpty()) Column { for (line in lines) GooseText(line, GooseType.Detail) }
    }
}

// The averages

private fun averages(page: SleepHistoryPageData) = GooseSection(title = "Average of these nights") {
    val ranges = page.read.answer?.ranges
    for (kind in SleepWords.LISTED) {
        GooseListRow(
            title = kind.text,
            detail = ranges?.stages?.get(kind)?.let { GooseFormatter.usual(GooseFormatter.lengthRange(it.low, it.high), null) },
            kind = GooseRowKind.Reading(page.shown { SleepWords.average(it.spans.getValue(page.range).stages.getValue(kind), GooseFormatter::duration) }),
        )
    }
    GooseListRow(
        title = "Sleep performance",
        detail = ranges?.performance?.let { GooseFormatter.usual(GooseFormatter.range(it.low, minOf(100.0, it.high), "%"), null) },
        kind = GooseRowKind.Reading(page.shown { SleepWords.average(it.spans.getValue(page.range).performance, GooseFormatter::percent) }),
    )
    val read = page.read.answer
    val owed = read?.let { SleepWords.debt(it.debt) }
    if (read != null && owed == null) {
        GooseListRow(title = "Sleep debt", kind = GooseRowKind.NotYet(read.debt.headline))
    } else {
        GooseListRow(
            title = "Sleep debt", kind = GooseRowKind.Reading(owed ?: page.shown { GooseShown.Loading }),
            detail = read?.debt?.ledger?.let { GooseFormatter.counted(it.nightCount, "night") },
            // The core takes the user's own need from as many nights as an average of 90 days rests on.
            note = read?.takeIf { it.debt.needIsDefault }?.let { history ->
                val ownAfter = history.spans.getValue(SleepHistoryRead.DAYS).asleep.mean.needed
                history.needed?.takeIf { ownAfter > 0 }?.let { GooseFormatter.defaultNeed(it, ownAfter) }
            },
        )
    }
}

// The times

private fun timeInBed(page: SleepHistoryPageData): GooseSection {
    val read = page.read.answer
    return GooseSection(title = "Time in bed") {
        val title = if (page.day == page.today) "Last night" else "The night before"
        val last = read?.last?.takeIf { it.settled }
        if (last != null) {
            GooseListRow(
                title = title, detail = GooseFormatter.shortDate(page.day, page.today),
                kind = GooseRowKind.Fact(GooseFormatter.timeRange(last.startTs, last.endTs, page.zone)),
            )
        } else {
            GooseListRow(
                title = title,
                kind = GooseRowKind.Reading(
                    page.shown {
                        GooseShown.Missing(
                            when {
                                it.last != null -> GooseMissing.Settling
                                it.nights.last().asleep == null -> GooseMissing.NoSleep
                                else -> GooseMissing.NotRecorded
                            },
                        )
                    },
                ),
            )
        }
        Clock("Usual time to bed", page) { it.usualBed }
        Clock("Usual time up", page) { it.usualUp }
    }
}

/** A usual time on the clock, from the last nights whose hours are known. */
@Composable
private fun Clock(title: String, page: SleepHistoryPageData, minute: (SleepHistoryRead) -> Int?) {
    val at = page.read.answer?.let(minute)
    if (at != null) {
        GooseListRow(title = title, detail = "The middle of your last nights", kind = GooseRowKind.Fact(GooseFormatter.time(at)))
    } else {
        GooseListRow(
            title = title,
            kind = GooseRowKind.Reading(
                page.shown {
                    GooseShown.Missing(if (it.nightsForUsual > 0) GooseMissing.TooFewNights(it.nightsWithHours, it.nightsForUsual) else GooseMissing.NotLoaded)
                },
            ),
        )
    }
}

// The nights

private fun nights(page: SleepHistoryPageData, actions: SleepHistoryActions) = GooseSection(title = "Nights") {
    val read = page.read.answer
    when {
        read != null -> {
            for (night in read.nights.takeLast(LISTED_NIGHTS).asReversed()) NightRow(night, page.today) { actions.openNight(night.day) }
            GooseListRow(
                title = "All nights", detail = read.firstNight?.let { GooseFormatter.since(it, page.today) },
                kind = GooseRowKind.Link(GooseFormatter.count(read.recorded)), open = actions.openAll.takeIf { read.recorded > 0 },
            )
        }
        page.hasFailed -> GooseListRow(title = "All nights", kind = GooseRowKind.NotYet(GooseMissing.NotLoaded.text))
        else -> {
            for (back in 0L until LISTED_NIGHTS) {
                GooseListRow(title = GooseFormatter.shortDate(page.day.minusDays(back), page.today), kind = GooseRowKind.Reading(GooseShown.Loading))
            }
        }
    }
}

/**
 * One night of a list: its date, how much it was of what was needed, and how long. A day without a night says so and opens it too,
 * because a night can be missing there and a nap not.
 */
@Composable
private fun NightRow(night: SleepHistoryRead.Night, today: LocalDate, open: () -> Unit) = GooseListRow(
    title = GooseFormatter.shortDate(night.day, today),
    detail = night.performance?.takeIf { !night.isOpen && night.asleep != null }?.let { GooseFormatter.ofWhatYouNeeded(it) },
    kind = GooseRowKind.Value(SleepWords.shown(night)), open = open,
)

/** Every night of the store up to one day, by month, the newest first. Only a day with a night has a row here. */
@Composable
private fun SleepAllNightsPage(through: LocalDate, today: LocalDate, revision: Any?, back: () -> Unit, open: (LocalDate) -> Unit) {
    val context = LocalContext.current
    var tries by remember { mutableIntStateOf(0) }
    var all by remember(through) { mutableStateOf<RecoveryRead<List<SleepHistoryRead.Night>>>(RecoveryRead.Loading) }
    LaunchedEffect(through, revision, tries) { all = RecoveryRead.of { SleepHistoryRead.all(context, through) } }
    // A long list is in months, each with its year.
    val months = remember(all) { all.answer.orEmpty().groupBy { YearMonth.from(it.day) } }
    GooseLibraryPage(
        header = GooseHeader(title = "All nights", back = GooseAction("Back", run = back)),
        groups = months.entries.sortedByDescending { it.key }.map { (month, nights) ->
            GooseLibraryGroup(title = GooseFormatter.month(month.year, month.monthValue), count = nights.size, items = nights)
        },
        key = { it.day }, modifier = Modifier.testTag("screen.sleepAllNights"),
        card = if (all is RecoveryRead.NotLoaded) ({ NotLoadedCard { tries++ } }) else null,
        empty = if (all is RecoveryRead.Done) ({ GooseEmptyState("No nights yet", "Wear the strap while you sleep. Each night stands here.") }) else null,
    ) { night -> NightRow(night, today) { open(night.day) } }
}
