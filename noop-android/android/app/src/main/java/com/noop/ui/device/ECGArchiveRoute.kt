package com.noop.ui.device

import com.noop.domain.GooseSessionClocks
import com.noop.ui.ECGRead
import com.noop.ui.ECGArchivePage
import com.noop.ui.ECGArchivePageIntent
import com.noop.core.runCatchingCancellable

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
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
import com.noop.core.CoreEcg
import com.noop.data.mg.ClaspEcgArchive
import com.noop.mgcore.EcgHonestyContract
import com.noop.ui.AppViewModel
import com.noop.ui.biohack.LossQuestion
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseConfirmModal
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreStatusRow
import com.noop.ui.designsystem.GooseCoreSwitchRow
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseUtilityScreen
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.Tier
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Alignment

@Composable
private fun ECGReadOnlyArchive(onBack: () -> Unit, sample: Boolean) {
    GooseUtilityScreen(title = "ECG recordings", subtitle = "One lead", onBack = onBack) {
        item { ECGArchivePage(ECGRead(sample = sample, count = 0, refusal = "Connect a supported strap")) {} }
    }
}

@Composable
fun ECGArchiveRoute(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenLocalBackup: () -> Unit = {},
    initialReadings: List<CoreEcg.Reading>? = null,
) {
    // An explicitly empty archive is resolved. Only a null seed requests a live archive load.
    val sample = ecgInSample()
    if (sample || initialReadings?.isEmpty() == true) {
        ECGReadOnlyArchive(onBack, sample = sample)
        return
    }
    val context = LocalContext.current
    var captureOpen by remember { mutableStateOf(false) }
    if (captureOpen) GooseEcgCaptureSheet(viewModel.ble) { captureOpen = false }
    val scope = rememberCoroutineScope()
    val dates = rememberGooseDateFormats()
    var readings by remember(initialReadings) { mutableStateOf<List<CoreEcg.Reading>?>(initialReadings) }
    var selectedReading by remember { mutableStateOf<CoreEcg.Reading?>(null) }
    var pendingDelete by remember { mutableStateOf<CoreEcg.Reading?>(null) }
    var compareMode by rememberSaveable { mutableStateOf(false) }
    var pinnedBaselineId by remember { mutableStateOf(readPinnedEcgBaselineId(context)) }
    val archive = viewModel.ble.claspEcg.archive
    val tombstonedIds by archive.tombstonedIds.collectAsStateWithLifecycle(initialValue = emptySet())

    var unreadable by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    LaunchedEffect(viewModel.ble, initialReadings) {
        if (initialReadings == null) viewModel.ble.claspEcg.recoverOnOpen()
    }
    // Only the sheet observes capture progress. The archive reads again when
    // it closes, including after the controller finishes persisting a strip.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, archive, captureOpen, refresh, initialReadings) {
        if (captureOpen || initialReadings != null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.ble.claspEcg.state.map { it.phase }.distinctUntilChanged().collectLatest {
                while (!ecgSampleActive(context)) {
                    val result = runCatchingCancellable { viewModel.ble.claspEcg.readings() }.getOrNull()
                    unreadable = result == null
                    if (result != null) { readings = result; break }
                    delay(ECG_ARCHIVE_RETRY_MS)
                }
            }
        }
    }

    val list = remember(readings, tombstonedIds, archive) { readings?.let { archive.visibleReadings(it, tombstonedIds) } }
    val contextById = rememberEcgStripContextById(viewModel = viewModel, readings = list, pinnedBaselineId = pinnedBaselineId)

    fun whenTaken(ts: Long) = dates.dayTime(Instant.ofEpochSecond(ts), GooseSessionClocks.current().zone)
    fun recordingDescription(r: CoreEcg.Reading) =
        EcgHonestyContract.wearerRecordingDescription(whenTaken(r.startTs), r.seconds, r.averageHr)

    pendingDelete?.takeIf { pending -> list?.any { it.id == pending.id } == true }?.let { target ->
        ECGDeleteQuestion(
            recording = recordingDescription(target),
            onConfirm = {
                pendingDelete = null
                if (!ecgSampleActive(context) && list?.any { it.id == target.id } == true) {
                    scope.launch {
                        viewModel.ble.claspEcg.delete(target.id)
                        refresh++
                    }
                }
            },
            onDismiss = { pendingDelete = null },
        )
    }

    val current = selectedReading?.let { selected -> list?.firstOrNull { it.id == selected.id } }
    LaunchedEffect(current?.id, tombstonedIds) {
        if (current == null && selectedReading != null) selectedReading = null
        if (pendingDelete?.id?.let { it in tombstonedIds } == true) pendingDelete = null
    }
    BackHandler(enabled = current != null) { selectedReading = null }
    if (current != null) {
        GooseEcgViewerScreen(reading = current, archive = archive, onBack = { selectedReading = null },
            contextTags = contextById[current.id].orEmpty(), onDelete = { pendingDelete = current })
        return
    }

    GooseUtilityScreen(title = "ECG recordings", subtitle = "One lead", onBack = onBack) {
        item(key = "archive") {
            ECGArchivePage(ECGRead(sample = false, count = list?.size, unreadable = unreadable)) { intent ->
                if (!ecgSampleActive(context)) when (intent) {
                    ECGArchivePageIntent.Record -> captureOpen = true
                    ECGArchivePageIntent.Backup -> onOpenLocalBackup()
                }
            }
        }
        if (!list.isNullOrEmpty()) item(key = "ecg_compare", contentType = "compare") {
            GooseSurface(Tier.Slab, if (compareMode) Wash.Active(Signal.Recovery) else Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText("Compare", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                GooseCoreSwitchRow(
                    title = "Compare two strips",
                    subtitle = "Beat shape and rhythm against a baseline",
                    checked = compareMode,
                    onCheckedChange = { compareMode = it },
                )
                if (compareMode) {
                    EcgStripComparisonDetails(readings = list, pinnedBaselineId = pinnedBaselineId, archive = archive)
                }
            }}
        }
        if (!list.isNullOrEmpty()) {
                itemsIndexed(items = list, key = { _, r -> "ecg_${r.id}" }, contentType = { _, _ -> "ecg_strip" }) { _, r ->
                    val isPinned = pinnedBaselineId == r.id
                    val tags = contextById[r.id].orEmpty().filter { it != "Baseline" }
                    val hasAlertTag = tags.any { t -> t.startsWith("Temp +") || t == "Unwell" }
                    val description = recordingDescription(r)
                    GooseSurface(tier = Tier.Slab, wash = when {
                            isPinned -> Wash.Active(Signal.Recovery)
                            hasAlertTag -> Wash.Active(Signal.Warning)
                            else -> Wash.None
                        }, cornerMark = false, modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                        ) {
                            if (isPinned) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                                    horizontalArrangement = Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CoreText("Baseline", role = GooseType.Caption, color = GooseTheme.colors.coreMeta)
                                }
                            }
                        GooseCoreNavRow(
                            title = description,
                            subtitle = tags.takeIf { it.isNotEmpty() }?.joinToString(" · "),
                            chevron = true,
                            onClick = { selectedReading = r },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            GooseCoreActionPill(
                                label = if (isPinned) "Baseline pinned · unpin" else "Pin as baseline",
                                onClick = {
                                    val next = if (isPinned) null else r.id
                                    if (writePinnedEcgBaselineId(context, next)) pinnedBaselineId = next
                                },
                            )
                            GooseCoreActionPill(
                                label = "Delete strip",
                                destructive = true,
                                modifier = Modifier.semantics { contentDescription = "Delete $description" },
                                onClick = { pendingDelete = r },
                            )
                        }
                    }}
                }
        }
    }
}

@Composable
internal fun ECGDeleteQuestion(recording: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    GooseConfirmModal(
        title = "Delete ECG strip?",
        message = "$recording. ${LossQuestion.CANNOT_UNDO}",
        confirmLabel = LossQuestion.DELETE,
        dismissLabel = LossQuestion.KEEP,
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

/**
 * Two strips side by side: pick the baseline and the candidate (a tap steps to the next saved strip), then the
 * differences in heart rate and rhythm, how closely the median beats match, and ten seconds of each waveform.
 */
@Composable
private fun EcgStripComparisonDetails(readings: List<CoreEcg.Reading>, pinnedBaselineId: String?, archive: ClaspEcgArchive) {
    val colors = GooseTheme.colors
    val dates = rememberGooseDateFormats()
    if (readings.size < 2) {
        GooseCoreStatusRow(title = "Record or import a second strip to compare", detail = "Compares beat shape and rhythm against your baseline")
        return
    }
    val defaultCandidate = readings.first()
    val defaultBaseline = readings.firstOrNull { it.id == pinnedBaselineId && it.id != defaultCandidate.id } ?: readings.getOrNull(1) ?: readings.last()
    var baselineId by remember(pinnedBaselineId, readings.size) { mutableStateOf(defaultBaseline.id) }
    var candidateId by remember(readings.first().id) { mutableStateOf(defaultCandidate.id) }
    val snapshotCache = remember(archive) { EcgStripSnapshotCache() }
    var loadedState by remember { mutableStateOf<LoadedCompareState?>(null) }
    val baseline = readings.firstOrNull { it.id == baselineId } ?: defaultBaseline
    val candidate = readings.firstOrNull { it.id == candidateId } ?: defaultCandidate
    LaunchedEffect(baselineId, candidateId, readings, dates) {
        compareCachedStripsOffMain(
            cache = snapshotCache,
            baselineReading = baseline,
            candidateReading = candidate,
            validIds = readings.mapTo(HashSet(readings.size)) { it.id },
            loader = { read -> loadStripSnapshot(archive, read, dates) },
        )?.let { loadedState = it }
    }
    fun next(id: String): String = readings[(readings.indexOfFirst { it.id == id }.coerceAtLeast(0) + 1) % readings.size].id
    fun label(id: String): String = readings.firstOrNull { it.id == id }?.let { ecgStripLabel(it.startTs, dates) } ?: "—"

    GooseCoreNavRow(title = "Baseline", valueText = label(baselineId), onClick = {
        baselineId = next(baselineId)
        if (candidateId == baselineId) candidateId = readings.firstOrNull { it.id != baselineId }?.id ?: candidateId
    })
    GooseCoreNavRow(title = "Candidate", valueText = label(candidateId), onClick = {
        candidateId = next(candidateId)
        if (baselineId == candidateId) baselineId = readings.firstOrNull { it.id != candidateId }?.id ?: baselineId
    })
    // Only the figures of the two strips named above; those of the pair before go as soon as one is stepped.
    val cmp = loadedState?.takeIf { it.baselineReading.id == baseline.id && it.candidateReading.id == candidate.id }?.comparison
    if (cmp == null) {
        GooseCoreStatusRow(title = "Aligning the two strips", detail = "Matching median beats and rhythm")
        return
    }
    GooseCoreNavRow(title = "Heart rate", valueText = formatSignedDelta(cmp.hrDeltaBpm, "bpm"))
    GooseCoreNavRow(title = "R-R interval", valueText = formatSignedDelta(cmp.meanRrDeltaMs, "ms"))
    GooseCoreNavRow(title = "RMSSD", valueText = formatSignedDelta(cmp.rmssdDeltaMs, "ms"))
    GooseCoreNavRow(title = "SDNN", valueText = formatSignedDelta(cmp.sdnnDeltaMs, "ms"))
    GooseCoreNavRow(title = "Beat shape match", valueText = cmp.templateCorrelationR?.let { String.format(Locale.US, "%.2f", it) } ?: "—")
    EcgTraceLine("Median beat · baseline ${cmp.baselineLabel}", cmp.alignedBaselineTemplate, Signal.Neutral)
    EcgTraceLine("Median beat · candidate ${cmp.candidateLabel}", cmp.alignedCandidateTemplate, Signal.Recovery)
    EcgTraceLine("10 s baseline waveform", cmp.baselinePreview10s.map { it?.toDouble() }, Signal.Neutral)
    EcgTraceLine("10 s candidate waveform", cmp.candidatePreview10s.map { it?.toDouble() }, Signal.Recovery)
    CoreText(
        cmp.summaryTakeaway,
        size = 12,
        color = colors.contentSecondary,
        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    )
}

/** One line over the strip's own time: a sample the strap never sent stays an empty place, drawn as a gap. */
@Composable
private fun EcgTraceLine(label: String, samples: List<Double?>, signal: Signal) {
    CoreText(
        label,
        size = 12,
        color = GooseTheme.colors.contentSecondary,
        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    )
    val measured = samples.filterNotNull()
    if (measured.size >= 2) {
        val lo = measured.min()
        val hi = measured.max().let { if (it > lo) it else lo + 1.0 }
        Core21GraphWell(
            modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
            recessed = true,
        ) {
            GooseMeter(
                model = MeterSpec(
                    mode = MeterSpec.Mode.Spark,
                    samples = samples,
                    domain = lo..hi,
                    signal = signal,
                    spoken = label,
                    height = GooseSpacing.S32,
                ),
                modifier = Modifier.padding(GooseSpacing.S8),
            )
        }
    }
}

private const val ECG_ARCHIVE_RETRY_MS = 5_000L
