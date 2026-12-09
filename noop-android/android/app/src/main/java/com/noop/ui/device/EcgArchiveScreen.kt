package com.noop.ui.device

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberGooseDateFormats
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.runtime.key
import androidx.compose.ui.unit.dp
import com.noop.mgcore.EcgHonestyContract
import com.noop.core.CoreEcg
import com.noop.data.mg.ClaspEcgArchive

/**
 * Saved clasp ECG strips: capture a new one, open a strip, pin one as the baseline, compare two, delete one.
 */
@Composable
fun GooseEcgScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenLocalBackup: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dates = rememberGooseDateFormats()
    val tokens = GooseTheme.tokens
    var readings by remember { mutableStateOf<List<CoreEcg.Reading>?>(null) }
    var selectedReading by remember { mutableStateOf<CoreEcg.Reading?>(null) }
    var pendingDelete by remember { mutableStateOf<CoreEcg.Reading?>(null) }
    var compareMode by rememberSaveable { mutableStateOf(false) }
    var pinnedBaselineId by remember { mutableStateOf(readPinnedEcgBaselineId(context)) }
    val archive = viewModel.ble.claspEcg.archive
    val tombstonedIds by archive.tombstonedIds.collectAsStateWithLifecycle(initialValue = emptySet())

    LaunchedEffect(viewModel.ble) { viewModel.ble.claspEcg.recoverOnOpen() }
    val capture by viewModel.ble.claspEcg.state.collectAsStateWithLifecycle()
    LaunchedEffect(capture.phase) { readings = viewModel.ble.claspEcg.readings().orEmpty() }

    val list = remember(readings, tombstonedIds, archive) { readings?.let { archive.visibleReadings(it, tombstonedIds) } }
    val contextById = rememberEcgStripContextById(viewModel = viewModel, readings = list, pinnedBaselineId = pinnedBaselineId)

    BackHandler(enabled = selectedReading != null) { selectedReading = null }
    selectedReading?.let { current ->
        GooseEcgViewerScreen(reading = current, archive = archive, onBack = { selectedReading = null }, contextTags = contextById[current.id].orEmpty())
        return
    }
    fun whenTaken(ts: Long) = dates.dayTime(Instant.ofEpochSecond(ts), ZoneId.systemDefault())

    GoosePageShell(title = EcgHonestyContract.CHANNEL, subtitle = "Saved readings", onBack = onBack) {
        item(key = "ecg_capture_entry", contentType = "capture_entry") {
            GooseSection(title = "New reading") { GooseEcgCaptureEntry(viewModel.ble) }
        }
        if (!list.isNullOrEmpty()) item(key = "ecg_compare", contentType = "compare") {
            GooseSection(title = "Compare") {
                GooseSwitchRow(title = "Compare two strips", subtitle = "Beat shape and rhythm against a baseline", checked = compareMode, onCheckedChange = { compareMode = it })
                if (compareMode) EcgStripComparisonDetails(readings = list, pinnedBaselineId = pinnedBaselineId, archive = archive)
            }
        }
        when {
            list == null -> item(key = "ecg_loading") { GooseStatusStrip(title = "Reading local archive", detail = "Checking stored strips") }
            list.isEmpty() -> item(key = "ecg_empty") {
                GooseEmptyState(
                    title = "No clasp strips recorded", reason = "Imported archives appear here",
                    actionLabel = "Local backup", onAction = onOpenLocalBackup,
                )
            }
            else -> {
                item(key = "ecg_count") { GooseSection(title = if (list.size == 1) "1 strip" else "${list.size} strips", showBottomRule = false) {} }
                itemsIndexed(items = list, key = { _, r -> "ecg_${r.id}" }, contentType = { _, _ -> "ecg_strip" }) { idx, r ->
                    val isPinned = pinnedBaselineId == r.id
                    val tags = contextById[r.id].orEmpty().filter { it != "Baseline" }
                    GooseSection(title = whenTaken(r.startTs), showBottomRule = idx < list.lastIndex) {
                        GooseRecordRow(
                            title = EcgHonestyContract.result(r.resultCode),
                            subtitle = (listOf("${r.seconds} s", "Code ${r.resultCode}", "100 Hz") + tags).joinToString(" · "),
                            subtitleMaxLines = 2,
                            subtitleColor = tokens.signalWarning.takeIf { tags.any { t -> t.startsWith("Temp +") || t == "Unwell" } },
                            trailingText = r.averageHr?.let { "$it bpm" } ?: "— bpm",
                            onClick = { selectedReading = r },
                        )
                        GooseTextDoor(
                            text = if (isPinned) "Baseline pinned · unpin" else "Pin as baseline",
                            onClick = {
                                val next = if (isPinned) null else r.id
                                pinnedBaselineId = next
                                writePinnedEcgBaselineId(context, next)
                            },
                        )
                        GooseTextDoor(
                            text = "Delete strip",
                            onClick = { pendingDelete = r },
                            modifier = Modifier.semantics { contentDescription = "Delete strip code ${r.resultCode}" },
                        )
                    }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        GooseConfirmDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete ECG strip?") },
            text = { Text("${EcgHonestyContract.result(target.resultCode)} · ${whenTaken(target.startTs)}") },
            confirmButton = {
                GooseTextDoor(text = "Delete", onClick = {
                    pendingDelete = null
                    scope.launch { viewModel.ble.claspEcg.delete(target.id) }
                })
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = { pendingDelete = null }) },
        )
    }
}

/**
 * Two strips side by side: pick the baseline and the candidate (a tap steps to the next saved strip), then the
 * differences in heart rate and rhythm, how closely the median beats match, and ten seconds of each waveform.
 */
@Composable
private fun EcgStripComparisonDetails(readings: List<CoreEcg.Reading>, pinnedBaselineId: String?, archive: ClaspEcgArchive) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    if (readings.size < 2) {
        GooseStatusStrip(title = "Record or import a second strip to compare", detail = "Compares beat shape and rhythm against your baseline", detailMaxLines = 2)
        return
    }
    val defaultCandidate = readings.first()
    val defaultBaseline = readings.firstOrNull { it.id == pinnedBaselineId && it.id != defaultCandidate.id } ?: readings.getOrNull(1) ?: readings.last()
    var baselineId by remember(pinnedBaselineId, readings.size) { mutableStateOf(defaultBaseline.id) }
    var candidateId by remember(readings.first().id) { mutableStateOf(defaultCandidate.id) }
    val snapshotCache = remember(archive) { EcgStripSnapshotCache() }
    var loadedState by remember { mutableStateOf<LoadedCompareState?>(null) }
    LaunchedEffect(baselineId, candidateId, readings, dates) {
        compareCachedStripsOffMain(
            cache = snapshotCache,
            baselineReading = readings.firstOrNull { it.id == baselineId } ?: defaultBaseline,
            candidateReading = readings.firstOrNull { it.id == candidateId } ?: defaultCandidate,
            validIds = readings.mapTo(HashSet(readings.size)) { it.id },
            loader = { read -> loadStripSnapshot(archive, read, dates) },
        )?.let { loadedState = it }
    }
    fun next(id: String): String = readings[(readings.indexOfFirst { it.id == id }.coerceAtLeast(0) + 1) % readings.size].id
    fun label(id: String): String = readings.firstOrNull { it.id == id }?.let { ecgStripLabel(it.startTs, dates) } ?: "—"

    GooseKeyValueRow(key = "Baseline", value = label(baselineId), onClick = {
        baselineId = next(baselineId)
        if (candidateId == baselineId) candidateId = readings.firstOrNull { it.id != baselineId }?.id ?: candidateId
    })
    GooseKeyValueRow(key = "Candidate", value = label(candidateId), onClick = {
        candidateId = next(candidateId)
        if (baselineId == candidateId) baselineId = readings.firstOrNull { it.id != candidateId }?.id ?: baselineId
    })
    val cmp = loadedState?.comparison
    if (cmp == null) {
        GooseStatusStrip(title = "Aligning the two strips", detail = "Matching median beats and rhythm")
        return
    }
    GooseKeyValueRow(key = "Heart rate", value = formatSignedDelta(cmp.hrDeltaBpm, "bpm"))
    GooseKeyValueRow(key = "R-R interval", value = formatSignedDelta(cmp.meanRrDeltaMs, "ms"))
    GooseKeyValueRow(key = "RMSSD", value = formatSignedDelta(cmp.rmssdDeltaMs, "ms"))
    GooseKeyValueRow(key = "SDNN", value = formatSignedDelta(cmp.sdnnDeltaMs, "ms"))
    GooseKeyValueRow(key = "Beat shape match", value = cmp.templateCorrelationR?.let { String.format(Locale.US, "%.2f", it) } ?: "—")
    Text("Median beat · baseline ${cmp.baselineLabel}", style = GooseType.Caption)
    GooseLiveWaveform(samples = cmp.alignedBaselineTemplate.map { it.toFloat() }, color = tokens.contentTertiary)
    Text("Median beat · candidate ${cmp.candidateLabel}", style = GooseType.Caption)
    GooseLiveWaveform(samples = cmp.alignedCandidateTemplate.map { it.toFloat() }, color = tokens.contentPrimary)
    GooseHairlineDivider()
    Text("10 s of waveform · baseline, then candidate", style = GooseType.Caption)
    GooseLiveWaveform(samples = cmp.baselinePreview10s.asTrace(), color = tokens.contentTertiary)
    GooseLiveWaveform(samples = cmp.candidatePreview10s.asTrace(), color = tokens.contentPrimary)
    Text(cmp.summaryTakeaway, style = GooseType.Caption.copy(color = tokens.contentSecondary))
}
