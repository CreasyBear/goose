package com.noop.ui.sleep

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.NapCandidate
import com.noop.analytics.SleepNapCandidate
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.deleteNapButton
import com.noop.biohack.format.possibleNap
import com.noop.core.CoreRead
import com.noop.core.CoreSleepProvenance
import com.noop.core.NightRef
import com.noop.core.ReadResult
import com.noop.data.DismissedSleep
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.GooseSessionClocks
import com.noop.ui.AppViewModel
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.components.Apart
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseLibraryGroup
import com.noop.ui.designsystem.components.GooseLibraryPage
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.recovery.RecoveryRead
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.launch

internal class SleepNapsActions(
    val back: () -> Unit = {},
    val select: (LocalDate) -> Unit = {},
    val openCalendar: () -> Unit = {},
    val retry: () -> Unit = {},
    /** Null once the nap is gone, else why it is not. */
    val delete: suspend (NightRef) -> String? = { null },
)

/** The naps of one day, what may have been one, and the sleep that the user deleted. */
internal data class SleepNapsRead(
    val naps: List<CoreRead.Nap> = emptyList(),
    val possible: List<SleepNapCandidate> = emptyList(),
    val deleted: List<DismissedSleep> = emptyList(),
)

private sealed interface NapsItem {
    data class Nap(val nap: CoreRead.Nap) : NapsItem
    data class Deleted(val sleep: DismissedSleep) : NapsItem
}

/**
 * The naps of one day, apart from its night, and what the strap took for one. The twin of `SleepNapsScreen.swift`.
 *
 * Which hours were a nap, how long the user slept in them and what may have been one is the core's to say. "Deleted sleep" is on this
 * phone alone: the iPhone has no call yet that scores it again.
 */
@Composable
internal fun SleepNapsPage(
    date: LocalDate, today: LocalDate, zone: ZoneId, revision: Long, viewModel: AppViewModel, listState: LazyListState, actions: SleepNapsActions,
    now: Long = GooseSessionClocks.current().capture(zone).epochSec,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val suggests by viewModel.napDetectionEnabled.collectAsStateWithLifecycle()
    var changes by remember { mutableIntStateOf(0) }
    var requestId by remember { mutableIntStateOf(0) }
    var read by remember(date) { mutableStateOf<RecoveryRead<SleepNapsRead>>(RecoveryRead.Loading) }
    LaunchedEffect(date, revision, suggests, zone, changes) {
        val currentRequest = ++requestId
        read = RecoveryRead.Loading
        val loaded = RecoveryRead.of {
            CoreRead.open(context)
            val naps = when (val napsRead = SleepNightBefore.napsResult(date, zone)) {
                is ReadResult.Ready -> napsRead.value
                ReadResult.Missing -> emptyList()
                is ReadResult.Failed -> throw IllegalStateException("The naps were not read: ${napsRead.wireCode ?: napsRead.error}")
            }
            val dismissed = viewModel.dismissedNapIds()
            val possible = if (suggests) {
                when (val candidatesRead = CoreSleepProvenance.napCandidatesForDayResult(date.toString(), dismissed.toList())) {
                    is ReadResult.Ready -> candidatesRead.value
                    ReadResult.Missing -> emptyList()
                    is ReadResult.Failed -> throw IllegalStateException("The nap suggestions were not read: ${candidatesRead.wireCode ?: candidatesRead.error}")
                }
            } else {
                emptyList()
            }
            SleepNapsRead(
                naps, possible.filter { it.state == SleepNapCandidate.State.PENDING && it.id !in dismissed },
                TrendsAndPhysiologyStore.readRepoDismissedSleepsUnion(viewModel.repo, viewModel.activeStrapId),
            )
        }
        if (currentRequest == requestId) {
            read = loaded
        }
    }

    var opened by remember { mutableStateOf<CoreRead.Nap?>(null) }
    var adds by remember { mutableStateOf(false) }
    var addProblem by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var problem by remember(date) { mutableStateOf<String?>(null) }

    /** One change at a time. */
    fun save(change: suspend () -> String?) {
        if (working) return
        working = true
        scope.launch {
            try {
                problem = change()
                viewModel.gooseSnapshots.noteLocalMutation()
                changes++
            } finally {
                working = false
            }
        }
    }

    val found = read.answer
    GooseLibraryPage(
        header = GooseHeader(
            title = "Naps", back = GooseAction("Back", run = actions.back),
            trailing = GooseHeaderTrailing.Action(GooseAction("Add nap", enabled = !working) { adds = true }, icon = GooseIcon.Plus),
            day = GooseHeaderDay.of(
                date, today, syncedAt = LocalGooseStrapNow.current?.syncedAt, now = now, zone = zone, select = actions.select,
                openCalendar = actions.openCalendar,
            ),
        ),
        modifier = Modifier.testTag("screen.sleepNaps"),
        listState = listState,
        card = card(read, zone, working, problem, actions.retry, leave = { nap ->
            viewModel.dismissDetectedNap(nap.asCandidate())
            changes++
        }, accept = { nap -> save { viewModel.commitDetectedNap(nap.asCandidate()) } }),
        groups = buildList<GooseLibraryGroup<NapsItem>> {
            add(GooseLibraryGroup(items = found?.naps.orEmpty().map(NapsItem::Nap)))
            val deleted = found?.deleted.orEmpty()
            if (deleted.isNotEmpty()) add(GooseLibraryGroup(title = "Deleted sleep", count = deleted.size, items = deleted.map(NapsItem::Deleted)))
        },
        key = { item ->
            when (item) {
                is NapsItem.Nap -> "nap|${item.nap.nightRef?.ownerId}|${item.nap.startTs}"
                is NapsItem.Deleted -> "deleted|${item.sleep.deviceId}|${item.sleep.startTs}"
            }
        },
        empty = if (found == null) null else ({ GooseEmptyState("No naps this day", "A nap you add stands here, apart from the night.") }),
        related = listOf(
            GooseSection(title = "Finding naps") {
                GooseListRow(
                    title = "Suggest naps", detail = "From your heart rate and movement. You say whether it was one",
                    kind = GooseRowKind.Toggle(suggests, viewModel::setNapDetectionEnabled),
                )
            },
        ),
    ) { item ->
        when (item) {
            is NapsItem.Nap -> GooseListRow(
                title = GooseFormatter.timeRange(item.nap.startTs, item.nap.endTs, zone), detail = "Asleep", kind = GooseRowKind.Value(asleep(item.nap)),
                open = { opened = item.nap },
            )
            is NapsItem.Deleted -> GooseListRow(
                title = GooseFormatter.dateTime(item.sleep.startTs, zone, today),
                detail = GooseFormatter.timeRange(item.sleep.startTs, item.sleep.endTs, zone), kind = GooseRowKind.Fact(),
                action = GooseAction("Score again", spoken = "Score again, ${GooseFormatter.dateTime(item.sleep.startTs, zone, today)}", enabled = !working) {
                    save { if (viewModel.recomputeDeletedSleep(item.sleep)) null else "It was not scored again." }
                },
            )
        }
    }
    opened?.let { nap -> NapSheet(nap, zone, actions.delete) { opened = null } }
    if (adds) {
        GooseAddNapSheet(
            selectedDate = date, error = addProblem,
            onSave = { start, end ->
                scope.launch {
                    addProblem = viewModel.addManualNap(start, end)
                    if (addProblem == null) {
                        adds = false
                        changes++
                        viewModel.gooseSnapshots.noteLocalMutation()
                    }
                }
            },
            onDismiss = {
                adds = false
                addProblem = null
            },
        )
    }
}

private fun SleepNapCandidate.asCandidate() = NapCandidate(start = start, end = end, meanHr = meanHr, confidence = order)

private fun card(
    read: RecoveryRead<SleepNapsRead>, zone: ZoneId, working: Boolean, problem: String?, retry: () -> Unit, leave: (SleepNapCandidate) -> Unit,
    accept: (SleepNapCandidate) -> Unit,
): (@Composable () -> Unit)? {
    if (read is RecoveryRead.NotLoaded) return {
        GooseCard(
            title = "The naps did not load", lines = listOf("Goose could not read them from the phone. They are still there."),
            buttons = listOf(GooseSheetButton(GooseAction("Try again", run = retry), GooseButtonKind.Main)),
        )
    }
    val nap = read.answer?.possible?.firstOrNull()
    if (nap == null) return problem?.let { why -> { GooseProblemLine(why) } }
    return {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseCard(
                title = GooseFormatter.possibleNap(nap.start, nap.end, zone),
                lines = listOf("The strap lay still and your heart rate fell. It counts as sleep only when you say so."),
                buttons = listOf(
                    GooseSheetButton(GooseAction("Not a nap", enabled = !working) { leave(nap) }, GooseButtonKind.Secondary),
                    GooseSheetButton(GooseAction("Add nap", enabled = !working) { accept(nap) }, GooseButtonKind.Main),
                ),
            )
            problem?.let { GooseProblemLine(it) }
        }
    }
}

/** The minutes asleep. The strap may have read nothing in them, which is not a nap of 0 minutes. */
private fun asleep(nap: CoreRead.Nap): GooseShown =
    if (nap.measured) GooseShown.Value(GooseFormatter.duration(nap.asleepMinutes)) else GooseShown.Missing(GooseMissing.NotMeasured)

/** One nap: its hours, how long the user slept, and Delete, which acts at once. The notice of the shell offers Undo. */
@Composable
private fun NapSheet(nap: CoreRead.Nap, zone: ZoneId, delete: suspend (NightRef) -> String?, dismiss: () -> Unit) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    GooseSheet(title = "Nap", dismiss = dismiss, footer = {}) {
        Apart(GooseSpacing.S40) {
            GooseRows(inSheet = true) {
                GooseListRow(title = "From", kind = GooseRowKind.Fact(GooseFormatter.time(nap.startTs, zone)), inSheet = true)
                GooseListRow(title = "To", kind = GooseRowKind.Fact(GooseFormatter.time(nap.endTs, zone)), inSheet = true)
                GooseListRow(title = "Asleep", kind = GooseRowKind.Reading(asleep(nap)), inSheet = true)
            }
            nap.displayedRef?.let { ref ->
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                    problem?.let { GooseProblemLine(it) }
                    GooseButton(
                        GooseAction(GooseFormatter.deleteNapButton(nap.startTs, nap.endTs, zone)) {
                            if (!working) {
                                working = true
                                scope.launch {
                                    problem = delete(ref)
                                    working = false
                                    if (problem == null) dismiss()
                                }
                            }
                        },
                        GooseButtonKind.Destructive, working = working,
                    )
                }
            }
        }
    }
}
