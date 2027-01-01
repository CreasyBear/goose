package com.noop.ui.strain

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.GooseValueSource
import com.noop.biohack.format.deleteSession
import com.noop.biohack.format.distance
import com.noop.biohack.format.highestHeartRate
import com.noop.biohack.format.outOf10
import com.noop.biohack.format.pace
import com.noop.biohack.format.session
import com.noop.biohack.format.sessionHours
import com.noop.biohack.format.since
import com.noop.biohack.format.split
import com.noop.biohack.format.strainOf21
import com.noop.biohack.format.zone
import com.noop.core.CoreRecord
import com.noop.core.runCatchingCancellable
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.WorkoutRow
import com.noop.domain.GooseSessionClocks
import com.noop.domain.GooseLogic
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.GooseStrapNow
import com.noop.ui.LocalGooseNotices
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseColorRole
import com.noop.ui.designsystem.components.GooseDayLine
import com.noop.ui.designsystem.components.GooseDayLineHeight
import com.noop.ui.designsystem.components.GooseDayLineSeries
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GoosePlaceholder
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.recovery.RecoveryRead
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

/**
 * One session: its strain, its heart rate, the zones, what the user said about it. The twin of `WorkoutScreen.swift`.
 *
 * It works nothing out. Every value is of [workout], whatever day the other pages show. The arrows of the date line leave the session
 * for the strain of that day, and so does the calendar, whose day comes as [chosenDay]. A way out that nobody listens to has no
 * chevron.
 */
@Composable
fun WorkoutDetailScreen(
    workout: WorkoutRow,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onPreviousSessions: ((WorkoutRow) -> Unit)? = null,
    onOpenStrain: ((LocalDate) -> Unit)? = null,
    onOpenCalendar: () -> Unit = {},
    onOpenProfile: (() -> Unit)? = null,
    chosenDay: LocalDate? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // A day chosen in the calendar leads to its strain, as the arrows do.
    val dayBefore = remember { chosenDay }
    LaunchedEffect(chosenDay) { if (chosenDay != null && chosenDay != dayBefore) onOpenStrain?.invoke(chosenDay) }
    val shown = workout
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val stored by viewModel.workouts.collectAsStateWithLifecycle()
    val trackedStop by viewModel.trackedRecoveryStop.collectAsStateWithLifecycle()
    val wasEndedHere = GooseLogic.matchesTrackedStop(shown, trackedStop)
    val unit = rememberDistanceUnitSystem()
    var tries by remember { mutableIntStateOf(0) }

    val reading = remember(shown, revision, tries) { GooseSessionClocks.current().capture() }
    val zone = reading.zone
    val day = strainDayOf(shown.startTs, zone)
    val strapId by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()
    var read by remember(shown, revision, strapId, wasEndedHere, unit) { mutableStateOf<RecoveryRead<WorkoutRead>>(RecoveryRead.Loading) }
    LaunchedEffect(shown, revision, strapId, wasEndedHere, unit, tries) {
        if (read is RecoveryRead.NotLoaded) read = RecoveryRead.Loading
        read = RecoveryRead.at(reading, revision) {
            WorkoutRead.read(context, shown, day, wasEndedHere, unit, viewModel.repo, strapId)
        }
    }

    val notices = LocalGooseNotices.current
    var isDeleting by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val all = remember(stored) { strainDayWorkouts(stored) }
    val today = reading.logicalDay
    WorkoutContent(
        page = WorkoutPage(
            row = shown, day = day, today = today, now = reading.epochSec, zone = zone, read = read, strap = LocalGooseStrapNow.current,
            miles = unit == UnitSystem.IMPERIAL, count = all.size, first = all.minOfOrNull { it.startTs },
            isDeleting = isDeleting, problem = problem,
        ),
        actions = WorkoutActions(
            back = onBack, retry = { tries++ }, openStrain = onOpenStrain, openCalendar = onOpenCalendar, openProfile = onOpenProfile,
            openAll = onPreviousSessions?.let { open -> { open(shown) } }, edit = onEdit,
            delete = {
                if (!isDeleting) {
                    isDeleting = true
                    problem = null
                    scope.launch {
                        val why = runCatchingCancellable { removeSession(context.applicationContext, viewModel, notices, shown) }.exceptionOrNull()
                        isDeleting = false
                        if (why == null) onBack() else problem = CoreRecord.sentence(CoreRecord.Kind.WORKOUT, why)
                    }
                }
            },
        ),
    )
}

/** Everything the page shows. */
internal class WorkoutPage(
    val row: WorkoutRow,
    val day: LocalDate,
    val today: LocalDate,
    val now: Long,
    val zone: ZoneId,
    val read: RecoveryRead<WorkoutRead>,
    val strap: GooseStrapNow? = null,
    val miles: Boolean = false,
    /** How many sessions there are, and when the first one was. */
    val count: Int = 0,
    val first: Long? = null,
    val isDeleting: Boolean = false,
    /** Why the last Delete did nothing. */
    val problem: String? = null,
) {
    /** What the list knew already stands at once. The rest follows. */
    val session: GooseSession get() = read.answer?.session ?: GooseSession(row, null)
    val waiting: GooseShown
        get() = if (read is RecoveryRead.NotLoaded) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading
}

/** A way out that is null has no chevron. */
internal class WorkoutActions(
    val back: () -> Unit = {},
    val retry: () -> Unit = {},
    val openStrain: ((LocalDate) -> Unit)? = null,
    val openCalendar: () -> Unit = {},
    val openProfile: (() -> Unit)? = null,
    val openAll: (() -> Unit)? = null,
    val edit: () -> Unit = {},
    val delete: () -> Unit = {},
)

internal const val WORKOUT_PAGE_TAG = "screen.workout"

/** The page itself, on what it is given. */
@Composable
internal fun WorkoutContent(page: WorkoutPage, actions: WorkoutActions) {
    var showsSplits by rememberSaveable { mutableStateOf(false) }
    var showsSource by rememberSaveable { mutableStateOf(false) }
    val strain = GooseLogic.effortToWhoopStrain(page.row.strain?.takeIf(Double::isFinite))
    // At once: the notice has the Undo, and "Can be undone" has it for 15 minutes.
    val delete: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            GooseButton(
                label = GooseFormatter.deleteSession(page.session.name, page.row.startTs, page.zone, page.today), kind = GooseButtonKind.Destructive,
                enabled = !page.isDeleting, modifier = Modifier.fillMaxWidth(), press = actions.delete,
            )
            page.problem?.let { GooseProblemLine(it) }
        }
    }
    val failed: @Composable () -> Unit = {
        GooseCard(
            title = "This session did not load", lines = listOf("Goose could not read it from the phone."),
            buttons = listOf(GooseSheetButton(GooseAction("Try again", run = actions.retry), GooseButtonKind.Main)),
        )
    }
    GooseDetailPage(
        header = GooseHeader(
            title = page.session.name, back = GooseAction("Back", run = actions.back),
            trailing = GooseHeaderTrailing.Strap(page.strap?.state ?: GooseStrapState.NonePaired, open = page.strap?.open),
            day = GooseHeaderDay.of(
                page.day, page.today, syncedAt = page.strap?.syncedAt, now = page.now, zone = page.zone,
                select = { actions.openStrain?.invoke(it) ?: actions.back() }, openCalendar = actions.openCalendar,
            ),
        ),
        modifier = Modifier.testTag(WORKOUT_PAGE_TAG),
        card = failed.takeIf { page.read is RecoveryRead.NotLoaded },
        figure = {
            GooseFigure(
                shown = strain?.let { GooseShown.Value(GooseFormatter.strainOf21(it)) } ?: GooseShown.Missing(GooseMissing.NotEnoughHeartRate),
                size = GooseFigureSize.Medium, label = "Strain",
                status = GooseFormatter.sessionHours(page.row.startTs, page.row.endTs, page.session.minutes, page.zone) to GooseTone.None,
                supporting = energy(page),
            )
        },
        stateLine = stateLine(page),
        history = { HeartRate(page) },
        parts = listOf(zones(page), about(page, actions) { showsSplits = true }),
        related = listOf(related(page, actions) { showsSource = true }),
        last = delete.takeIf { page.session.canBeChanged },
    )
    page.read.answer?.splits?.takeIf { showsSplits }?.let { SplitsSheet(it, page.miles) { showsSplits = false } }
    page.read.answer?.takeIf { showsSource }?.let { WorkoutSourceSheet(it, page) { showsSource = false } }
}

/** The energy, and whose figure it is when it came with the session. Kept whole so `GooseFigure` drops it cleanly onto its own line rather than splitting `Imported from / WHOOP`. */
private fun energy(page: WorkoutPage): GooseSupporting {
    val energy = page.read.answer?.session?.energy
    return GooseSupporting.Reading(
        "Energy",
        when {
            energy != null -> GooseShown.Value(energy.readout)
            page.read.answer == null -> page.waiting
            else -> GooseShown.Missing(GooseMissing.NotMeasured)
        },
        line = GooseFormatter.source(GooseValueSource.WhoopImport).replace(' ', '\u00A0').takeIf { page.session.hasImportedEnergy },
    )
}

/** Why there is no average, or what the strain rests on when that is unusual. */
private fun stateLine(page: WorkoutPage): (@Composable () -> Unit)? {
    val words = page.read.answer?.heartRateNote ?: return null
    return { GooseText(words, GooseType.Body) }
}

/** Two readings further apart than this are not joined. */
private const val LONGEST_SILENCE = 300L

@Composable
private fun HeartRate(page: WorkoutPage) {
    val read = page.read.answer
    val beats = read?.beats.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        edgeToEdge {
            GooseDayLine(
                lines = listOf(GooseDayLineSeries(name = null, readings = beats, colour = GooseColorRole.Strain)),
                unit = GooseFormatter.heartRate(0.0).parts.first().unit.orEmpty(), start = page.row.startTs,
                end = maxOf(page.row.endTs, page.row.startTs + 60), zone = page.zone,
                guide = { GooseFormatter.heartRate(it).parts.first().number }, read = { nearest(it, beats, read?.zones, LONGEST_SILENCE) },
                emptyReason = if (page.read is RecoveryRead.NotLoaded) GooseMissing.NotLoaded else GooseMissing.NotEnoughHeartRate,
                longestSilence = LONGEST_SILENCE, height = GooseDayLineHeight.Large, loading = page.read is RecoveryRead.Loading,
            )
        }
        val words = read?.heartRateCaption(page.zone)
        if (words != null) GooseText(words, GooseType.Detail)
    }
}

private fun zones(page: WorkoutPage): GooseSection {
    val title = "Time in zones"
    val read = page.read.answer ?: return GooseSection(title, above = {
        if (page.read is RecoveryRead.NotLoaded) GooseText(GooseMissing.NotLoaded.text, GooseType.Body) else GoosePlaceholder(width = 104.dp)
    }) {}
    val rows = read.zoneRows
    if (rows.isEmpty()) return GooseSection(title, above = { GooseText(GooseMissing.NotEnoughHeartRate.text, GooseType.Body) }) {}
    return GooseSection(title) { for (row in rows) GooseZoneTime(row) }
}

private fun about(page: WorkoutPage, actions: WorkoutActions, openSplits: () -> Unit): GooseSection {
    val read = page.read.answer
    val canChange = page.session.canBeChanged && !page.isDeleting
    val note = page.row.notes?.trim().orEmpty()
    val change: @Composable () -> Unit = { GooseButton(label = "Edit session", kind = GooseButtonKind.Secondary, modifier = Modifier.fillMaxWidth(), press = actions.edit) }
    return GooseSection("About this session", below = change.takeIf { canChange }) {
        val metres = read?.splits?.totalDistanceM ?: page.row.distanceM
        if (metres != null && metres > 0) {
            GooseListRow(title = "Distance", kind = GooseRowKind.Reading(GooseShown.Value(GooseFormatter.distance(metres, page.miles))))
        }
        if (read?.splits != null) {
            GooseListRow(title = "Splits", kind = GooseRowKind.Link(), detail = "The pace and the heart rate of each stretch", open = openSplits)
        }
        read?.recoveryBpm?.let {
            GooseListRow(
                title = "Fall in the minute after", kind = GooseRowKind.Reading(GooseShown.Value(GooseFormatter.heartRate(it))),
                detail = "Heart rate, from the end of the session",
            )
        }
        if (read == null) {
            GooseListRow(title = "How hard it felt", kind = GooseRowKind.Reading(page.waiting))
        } else {
            val felt = read.rating?.let { GooseFormatter.outOf10(it) } ?: GooseMissing.NotRecorded.text
            GooseListRow(
                title = "How hard it felt", kind = if (canChange) GooseRowKind.Link(felt) else GooseRowKind.Fact(felt),
                open = actions.edit.takeIf { canChange },
            )
        }
        GooseListRow(
            title = "Note", kind = GooseRowKind.Fact(if (note.isEmpty()) GooseMissing.NotRecorded.text else ""), detail = note.takeIf { it.isNotEmpty() },
        )
    }
}

private fun related(page: WorkoutPage, actions: WorkoutActions, openSource: () -> Unit): GooseSection {
    val read = page.read.answer
    return GooseSection("Related") {
        GooseListRow(
            title = "Strain", kind = GooseRowKind.Link(readout = read?.dayStrain?.let(GooseFormatter::strain)),
            detail = GooseFormatter.shortDate(page.day, page.today), open = actions.openStrain?.let { open -> { open(page.day) } },
        )
        GooseListRow(
            title = "All sessions", kind = GooseRowKind.Link(page.count.takeIf { it > 0 }?.toString()),
            detail = page.first?.let { GooseFormatter.since(strainDayOf(it, page.zone), page.today) }, open = actions.openAll,
        )
        GooseListRow(
            title = "Heart rate zones", kind = GooseRowKind.Link(),
            detail = read?.zones?.let { GooseFormatter.highestHeartRate(it.maxHr) } ?: "Set your age in Profile", open = actions.openProfile,
        )
        if (read != null) {
            GooseListRow(
                title = "Where this came from", kind = GooseRowKind.Link(), detail = read.session.origin(read.hasReadings),
                open = openSource,
            )
        }
    }
}

@Composable
private fun WorkoutSourceSheet(read: WorkoutRead, page: WorkoutPage, close: () -> Unit) {
    val hasReadings = read.hasReadings
    GooseSheet(title = "Where this came from", dismiss = close, footer = {}) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S40)) {
            GooseRows(inSheet = true) {
                GooseListRow(
                    title = read.session.name,
                    detail = GooseFormatter.session(page.row.startTs, read.session.minutes, energy = null, zone = page.zone, today = page.today),
                    kind = GooseRowKind.Fact(), inSheet = true,
                )
                GooseListRow(
                    title = GooseFormatter.shortDate(page.day, page.today), detail = read.session.origin(hasReadings),
                    kind = GooseRowKind.Fact(), inSheet = true,
                )
                if (hasReadings) {
                    GooseListRow(
                        title = "Heart rate on this phone",
                        kind = GooseRowKind.Reading(GooseShown.Value(GooseFormatter.percent(read.heartRate.percent.toDouble()))),
                        inSheet = true,
                    )
                }
            }
            read.noReadingsNote?.let { GooseText(it, GooseType.Body) }
        }
    }
}

/** A sheet that only reads: each stretch of the route with its pace and its heart rate. */
@Composable
private fun SplitsSheet(splits: WorkoutSplitMath.Result, miles: Boolean, close: () -> Unit) {
    GooseSheet(title = "Splits", dismiss = close, footer = {}) {
        GooseRows(inSheet = true) {
            for (split in shownSplits(splits)) {
                GooseListRow(
                    title = GooseFormatter.split(split.index, metres = split.distanceM, isWhole = split.full, miles = miles), inSheet = true,
                    detail = split.paceSecPerKm?.let { GooseFormatter.pace(it, miles) },
                    kind = GooseRowKind.Reading(
                        split.avgHr?.let { GooseShown.Value(GooseFormatter.heartRate(it)) } ?: GooseShown.Missing(GooseMissing.NotEnoughHeartRate),
                    ),
                )
            }
            splits.decoupling?.percent?.let {
                GooseListRow(
                    title = "Speed for each heartbeat", detail = "The second half against the first", inSheet = true,
                    kind = GooseRowKind.Reading(GooseShown.Value(GooseFormatter.percent(-it))),
                )
            }
        }
    }
}
