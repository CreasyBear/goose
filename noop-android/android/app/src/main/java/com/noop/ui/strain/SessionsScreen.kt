package com.noop.ui.strain

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.session
import com.noop.biohack.format.sessions
import com.noop.biohack.format.sessionsImported
import com.noop.biohack.format.strainToday
import com.noop.domain.GooseSessionClocks
import com.noop.core.CoreRead
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.GooseLogic
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseLibraryGroup
import com.noop.ui.designsystem.components.GooseLibraryPage
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GoosePlaceholder
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.workoutHistoryTarget
import com.noop.ui.recovery.RecoveryRead
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Every session there is, the newest first, by month. The twin of `SessionsScreen.swift`.
 *
 * The list stands as soon as it is read. The energy of each session is the core's and follows, so that a long history does not wait for
 * it. [target] is the session it was opened from: the list is the same from everywhere.
 */
@Composable
internal fun PreviousSessionsScreen(
    @Suppress("UNUSED_PARAMETER") target: GooseRoute.Workout,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpen: (GooseRoute) -> Unit,
    onAddSession: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val stored by viewModel.workouts.collectAsStateWithLifecycle()
    var tries by remember { mutableIntStateOf(0) }
    val reading = remember(revision, tries) { GooseSessionClocks.current().capture() }
    val today = reading.logicalDay
    val zone = reading.zone

    var listed by remember(revision, stored, tries) { mutableStateOf<RecoveryRead<List<GooseSession>>>(RecoveryRead.Loading) }
    var priced by remember(revision, stored, tries) { mutableStateOf<RecoveryRead<List<GooseSession>>>(RecoveryRead.Loading) }
    var strain by remember(revision, tries) { mutableStateOf<Double?>(null) }
    LaunchedEffect(revision, stored, tries) {
        val history = RecoveryRead.at(reading, revision) {
            strainDayWorkouts(viewModel.readWorkoutHistory()).sortedByDescending { it.startTs }.map { GooseSession(it, null) }
        }
        listed = history
        val rows = history.answer ?: return@LaunchedEffect
        priced = RecoveryRead.at(reading, revision) {
            CoreRead.open(context)
            rows.map { session ->
                session.copy(energy = CoreRead.workoutEnergyResult(session.row).optionalOrNotRead("read.workoutEnergy"))
            }
        }
        strain = RecoveryRead.at(reading, revision) {
            GooseLogic.effortToWhoopStrain(CoreRead.dayResult(today.toString()).optionalOrNotRead("read.day")?.effort)
        }.answer
    }
    SessionsContent(
        SessionsPage(listed, priced, today, zone, strain),
        SessionsActions(
            back = onBack, retry = { tries++ }, add = onAddSession, open = { onOpen(workoutHistoryTarget(it.row)) },
            openStrain = { onOpen(GooseRoute.StrainDetail(today.toEpochDay())) },
        ),
    )
}

/** [priced] are the same sessions with their energy. Until it is there a session stands without one. */
internal class SessionsPage(
    val listed: RecoveryRead<List<GooseSession>>,
    val priced: RecoveryRead<List<GooseSession>>,
    val today: LocalDate,
    val zone: ZoneId,
    /** Today's strain, 0 to 21. */
    val strain: Double? = null,
)

internal class SessionsActions(
    val back: () -> Unit = {},
    val retry: () -> Unit = {},
    val add: (() -> Unit)? = null,
    val open: (GooseSession) -> Unit = {},
    val openStrain: () -> Unit = {},
)

internal const val SESSIONS_PAGE_TAG = "screen.previousSessions"

@Composable
internal fun SessionsContent(page: SessionsPage, actions: SessionsActions) {
    val listed = page.listed.answer
    val sessions = page.priced.answer?.takeIf { it.size == listed?.size } ?: listed.orEmpty()
    val months = remember(sessions, page.zone) { sessions.groupBy { YearMonth.from(strainDayOf(it.row.startTs, page.zone)) }.toSortedMap(reverseOrder()) }
    val last = months.keys.lastOrNull()
    val card: (@Composable () -> Unit)? = when {
        page.listed is RecoveryRead.NotLoaded -> ({
            GooseCard(
                title = "The sessions did not load", lines = listOf("Goose could not read them from the phone. They are still there."),
                buttons = listOf(GooseSheetButton(GooseAction("Try again", run = actions.retry), GooseButtonKind.Main)),
            )
        })
        listed == null -> ({ GoosePlaceholder(width = 104.dp) })
        else -> null
    }
    val none: @Composable () -> Unit = { GooseEmptyState(title = "No sessions yet", sentence = "One you start, add or import shows here.") }
    GooseLibraryPage(
        header = GooseHeader(
            title = "All sessions", back = GooseAction("Back", run = actions.back),
            trailing = actions.add?.let { GooseHeaderTrailing.Action(GooseAction("Add session", enabled = listed != null, run = it), GooseIcon.Plus) }
                ?: GooseHeaderTrailing.None,
        ),
        modifier = Modifier.testTag(SESSIONS_PAGE_TAG),
        card = card,
        groups = months.map { (month, items) ->
            val note: @Composable () -> Unit = { Note(sessions) }
            GooseLibraryGroup(
                title = GooseFormatter.month(month.year, month.monthValue), count = items.size, items = items, note = note.takeIf { month == last },
            )
        },
        key = { "${it.row.deviceId}|${it.row.startTs}|${it.row.sport}|${it.row.source}" },
        row = { session ->
            GooseListRow(
                title = session.name, kind = GooseRowKind.Value(session.strain),
                detail = GooseFormatter.session(session.row.startTs, session.minutes, session.energy?.readout, page.zone, page.today),
                open = { actions.open(session) },
            )
        },
        empty = none.takeIf { listed?.isEmpty() == true },
        related = listOfNotNull(together(page, sessions).takeIf { sessions.isNotEmpty() }, related(page, actions)),
    )
}

/** What the number at the right is, and where the sessions are from. */
@Composable
private fun Note(sessions: List<GooseSession>) {
    val first = "The number at the right is strain, 0 to 21."
    val imported = GooseFormatter.sessionsImported(sessions.count { it.isFromWhoop }, sessions.size)
    GooseText(listOfNotNull(first, imported).joinToString(" "), GooseType.Detail)
}

private fun together(page: SessionsPage, sessions: List<GooseSession>): GooseSection {
    val minutes = GooseSessionSum.minutes(sessions)
    val energy = page.priced.answer?.let { GooseSessionSum.energy(it) }
    return GooseSection("Together") {
        GooseListRow(
            title = "Time", detail = minutes?.let { GooseFormatter.sessions(it.count) },
            kind = GooseRowKind.Reading(minutes?.let { GooseShown.Value(GooseFormatter.duration(it.value)) } ?: GooseShown.Missing(GooseMissing.NotLogged)),
        )
        GooseListRow(
            title = "Energy", detail = energy?.let { GooseFormatter.sessions(it.count) },
            kind = GooseRowKind.Reading(
                when {
                    energy != null -> GooseShown.Value(GooseFormatter.energy(energy.value, estimated = energy.isEstimated))
                    page.priced is RecoveryRead.Loading -> GooseShown.Loading
                    page.priced is RecoveryRead.NotLoaded -> GooseShown.Missing(GooseMissing.NotLoaded)
                    else -> GooseShown.Missing(GooseMissing.NotMeasured)
                },
            ),
        )
    }
}

private fun related(page: SessionsPage, actions: SessionsActions) = GooseSection("Related") {
    GooseListRow(title = "Strain", kind = GooseRowKind.Link(page.strain?.let { GooseFormatter.strainToday(it) }), open = actions.openStrain)
}
