package com.noop.ui.sleep

import androidx.compose.ui.Alignment
import com.noop.ui.AppViewModel
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.noop.core.CoreRead
import com.noop.data.DismissedSleep
import kotlinx.coroutines.Dispatchers
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.GooseLogic
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import java.time.Instant
import androidx.compose.foundation.lazy.LazyListState
import java.time.LocalDate
import androidx.compose.ui.Modifier
import com.noop.analytics.NapCandidate
import androidx.compose.foundation.layout.Row
import com.noop.analytics.SleepNapCandidate
import com.noop.data.SleepSession
import androidx.compose.material3.Text
import com.noop.ui.designsystem.WeekEntryPage
import java.time.ZoneId
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.noop.ui.designsystem.rememberGooseDateFormats
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/** The naps page: logged naps, suggested ones to accept or dismiss, and deleted sleep to bring back. */
@Composable
internal fun SleepNapsPage(
    selectedDate: LocalDate,
    matchedData: GooseSleepSnapshot?,
    records: List<SleepRecord>,
    viewModel: AppViewModel,
    listState: LazyListState,
    hasUndo: Boolean,
    onUndo: () -> Unit,
    onAddNap: () -> Unit,
    onOpenSection: (SleepNightSection) -> Unit,
    onDeleted: (List<SleepSession>) -> Unit,
    onCandidateSettled: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val dates = rememberGooseDateFormats()
    val zone = remember { ZoneId.systemDefault() }
    val cache = viewModel.gooseSnapshots
    val naps = matchedData?.naps.orEmpty()
    val candidates = matchedData?.napCandidates.orEmpty()
    var requestedTab by rememberSaveable(selectedDate) { mutableStateOf("Naps") }
    val tab = if (requestedTab == "Suggested" && candidates.isEmpty()) "Naps" else requestedTab
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge).padding(top = GooseSpacing.S12)) {
            GooseSectionLabel(title = "Naps", trailing = "Add nap ›", onTrailingClick = onAddNap)
            val napDetection by viewModel.napDetectionEnabled.collectAsStateWithLifecycle()
            GooseSwitchRow(
                title = "Auto nap detection",
                subtitle = "Suggests daytime naps from your heart rate for you to accept",
                checked = napDetection,
                onCheckedChange = viewModel::setNapDetectionEnabled,
            )
        }
        GooseUnderlineTabs(buildList {
            add("Naps" to "Naps")
            if (candidates.isNotEmpty()) add("Suggested" to "Suggested")
            add("Deleted" to "Deleted")
        }, tab, { requestedTab = it })
        var visibleNaps = emptyList<CoreRead.Nap>()
        var visibleCandidates = emptyList<SleepNapCandidate>()
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
            if (tab == "Naps") visibleNaps = WeekEntryPage(naps, selectedDate.toEpochDay(), "Naps")
            if (tab == "Suggested") visibleCandidates = WeekEntryPage(candidates, selectedDate.toEpochDay(), "Suggestions")
        }
        GoosePageShell(showHeader = false, reserveBottomDock = true, listState = listState) {
            item(key = "naps_links", contentType = "links") { SleepNapsPageLinks(matchedData, records, onOpenSection) }
            if (hasUndo) item { Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) { SleepDeletedUndo(onUndo) } }
            items(visibleCandidates, key = { "nap_cand_${it.id}" }, contentType = { "nap_candidate" }) { cand ->
                val asCandidate = NapCandidate(start = cand.start, end = cand.end, meanHr = cand.meanHr, confidence = cand.order)
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                    GooseRecordRow(
                        title = GooseSleepProvenanceText.napCandidateSummary(cand, dates.time(cand.start, zone), dates.time(cand.end, zone)),
                        subtitle = "Detected",
                        subtitleColor = GooseTheme.tokens.signalSleep,
                        showChevron = false,
                        belowContent = {
                            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                                GooseGhostButton(text = "Accept", modifier = Modifier.weight(1f), onClick = {
                                    scope.launch {
                                        if (viewModel.commitDetectedNap(asCandidate)) { cache.noteLocalMutation(); onCandidateSettled(cand.id) }
                                    }
                                })
                                GooseGhostButton(text = "Dismiss", modifier = Modifier.weight(1f), onClick = {
                                    viewModel.dismissDetectedNap(asCandidate)
                                    cache.noteLocalMutation()
                                    onCandidateSettled(cand.id)
                                })
                            }
                        },
                    )
                }
            }
            if (tab == "Naps" && matchedData != null && naps.isEmpty()) {
                item(key = "naps_empty", contentType = "naps_empty") {
                    Text("No naps logged for ${dates.weekdayDayMonth(selectedDate)}",
                        Modifier.padding(horizontal = GooseSpacing.PageEdge), style = GooseType.Caption)
                }
            }
            items(visibleNaps, key = { "nap_${it.startTs}_${it.endTs}" }, contentType = { "nap_row" }) { nap ->
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                    GooseRecordRow(
                        title = dates.timeRange(Instant.ofEpochSecond(nap.startTs), Instant.ofEpochSecond(nap.endTs), zone),
                        subtitle = GooseLogic.formatDurationMinutes(nap.asleepMinutes),
                        showChevron = false,
                        trailingContent = {
                            GooseTextDoor(text = "Delete", modifier = Modifier.semantics { contentDescription = "Delete nap" }, onClick = {
                                scope.launch(Dispatchers.IO) {
                                    // A manual or detected nap is stored under the computed id, which the imported
                                    // union never reads; searching only that left Delete with nothing to delete.
                                    val matching = runCatching {
                                        val id = viewModel.activeStrapId
                                        val from = nap.startTs - 3600L
                                        val to = nap.endTs + 3600L
                                        sleepSessionsMatching(
                                            viewModel.repo.sleepSessionsUnion(id, from, to) + viewModel.repo.computedSleepSessionsUnion(id, from, to),
                                            nap.startTs, nap.endTs,
                                        )
                                    }.getOrDefault(emptyList())
                                    matching.forEach { viewModel.deleteSleepSession(it) }
                                    if (matching.isNotEmpty()) {
                                        cache.noteLocalMutation()
                                        withContext(Dispatchers.Main) { onDeleted(matching) }
                                    }
                                }
                            })
                        },
                    )
                }
            }
            if (tab == "Deleted") item(key = "deleted_nights", contentType = "restore") {
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) { SleepDeletedWindows(viewModel) }
            }
        }
    }
}

/** Under the Naps page's tabs: the night's records and its source, each with its number. */
@Composable
internal fun SleepNapsPageLinks(matchedData: GooseSleepSnapshot?, records: List<SleepRecord>, onSection: (SleepNightSection) -> Unit) {
    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
        if (records.isNotEmpty()) {
            GooseRecordRow(title = SleepNightSection.RECORDS.title, trailingText = records.size.toString(),
                onClick = { onSection(SleepNightSection.RECORDS) })
        }
        if (matchedData?.provenance != null || matchedData?.sleepProvenance != null) {
            val cover = matchedData.sleepProvenance?.coverage?.let {
                "Heart rate ${GooseSleepProvenanceText.coveragePercentText(it.hrSeconds, it.expectedSeconds)}"
            }
            GooseRecordRow(title = SleepNightSection.SOURCE.title, trailingText = cover ?: "—",
                onClick = { onSection(SleepNightSection.SOURCE) })
        }
    }
}

/** Sleep the person deleted: each window can be scored again from the strap's data, or hidden for good. */
@Composable
private fun SleepDeletedWindows(viewModel: AppViewModel) {
    val dates = rememberGooseDateFormats()
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<DismissedSleep?>(null) }
    val windows by produceState(emptyList<DismissedSleep>(), revision) {
        value = withContext(Dispatchers.IO) {
            runCatching { viewModel.repo.dismissedSleepsUnion(viewModel.activeStrapId) }.getOrDefault(emptyList())
        }
    }
    if (windows.isEmpty()) {
        Text("No deleted sleep", Modifier.padding(vertical = GooseSpacing.S16), style = GooseType.Caption)
        return
    }
    val zone = remember { ZoneId.systemDefault() }
    GooseSectionLabel(title = "Deleted sleep")
    WeekEntryPage(windows, null, "Deleted sleep").forEach { w ->
        val from = dates.weekdayDayTime(Instant.ofEpochSecond(w.startTs), zone)
        val to = dates.weekdayDayTime(Instant.ofEpochSecond(w.endTs), zone)
        GooseRecordRow(
            title = "$from – $to",
            showChevron = false,
            belowContent = {
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12), verticalAlignment = Alignment.CenterVertically) {
                    GooseTextDoor(
                        text = if (busy == w) "Scoring again…" else "Score again",
                        onClick = if (busy == null) ({
                            busy = w
                            scope.launch {
                                viewModel.recomputeDeletedSleep(w)
                                busy = null
                                revision++
                            }
                        }) else null,
                    )
                    GooseTextDoor(
                        text = "Hide",
                        onClick = if (busy == null) ({
                            scope.launch {
                                viewModel.hideDeletedSleepWindow(w)
                                revision++
                            }
                        }) else null,
                    )
                }
            },
        )
    }
}
