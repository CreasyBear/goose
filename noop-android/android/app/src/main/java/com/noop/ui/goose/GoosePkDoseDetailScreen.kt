package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.NoopApplication
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.PkDoseNightContext
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkWorkoutSummaryRaw
import com.noop.biohack.pk.DoseNoteMood
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.PkOverlapNote
import com.noop.biohack.pk.PkSimilarDayMatch
import com.noop.core.CoreDailyRows
import com.noop.core.CoreRead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/** Trailing 7-day usual wearer baseline anchored above `THIS DAY` in `"Other Times Like This"` (Move 4). */
internal data class PkSevenDayUsualBaseline(
    val deepMinutes: Double? = null,
    val restingHrBpm: Double? = null,
    val hrvMs: Double? = null,
    val recoveryPct: Double? = null,
) {
    val hasAny: Boolean
        get() = deepMinutes != null || restingHrBpm != null || hrvMs != null || recoveryPct != null
}

/** Move 4 pure partition: clean unconfounded matches first, then matches with other day factors. */
internal fun partitionSimilarDaysCleanFirst(
    matches: List<PkSimilarDayMatch>,
): Pair<List<PkSimilarDayMatch>, List<PkSimilarDayMatch>> =
    matches.partition { it.outcome.confounders.isEmpty() }

/**
 * Maps `(value - baseline)` onto `[0.08f, 0.92f]` centered at `0.5f` for the `36dp` baseline micro-dot gauge.
 */
internal fun computeBaselineDotPosition(
    value: Double?,
    baseline: Double?,
    halfSpan: Double,
): Float? {
    if (value == null || baseline == null || !value.isFinite() || !baseline.isFinite() || halfSpan <= 0.0) {
        return null
    }
    val norm = 0.5 + (value - baseline) / (2.0 * halfSpan)
    return norm.toFloat().coerceIn(0.08f, 0.92f)
}

/** Formats the quiet `"7D USUAL"` reference summary bar directly above `THIS DAY`. */
internal fun formatSevenDayUsualLine(baseline: PkSevenDayUsualBaseline): String? {
    val parts = buildList {
        baseline.deepMinutes?.let { add("Deep ${it.roundToInt()}m") }
        baseline.restingHrBpm?.let { add("RHR ${it.roundToInt()}") }
        baseline.hrvMs?.let { add("HRV ${it.roundToInt()}") }
        baseline.recoveryPct?.let { add("Chg ${it.roundToInt()}%") }
    }
    return if (parts.isEmpty()) null else "Usual: ${parts.joinToString(" · ")}"
}

private data class DoseDetailLoadState(
    val loading: Boolean = true,
    val snapshot: PkDoseActivityDetailSnapshot? = null,
    val allCompounds: List<PkCompoundSpec> = emptyList(),
    val overrides: Map<String, PkCompoundOverride> = emptyMap(),
    val measuredSleepHrSeries: List<Pair<Long, Double>> = emptyList(),
    val rhrNadirEpochSec: Long? = null,
    val sevenDayBaseline: PkSevenDayUsualBaseline = PkSevenDayUsualBaseline(),
    val overlapNotes: List<PkOverlapNote> = emptyList(),
)

/** Returns true when overnight wearable sleep/HR/HRV/Recovery metrics have not been recorded yet. */
internal fun isDoseNightPending(night: PkDoseNightContext): Boolean =
    night.sleepPerfPct == null &&
        night.asleepMinutes == null &&
        night.deepMinutes == null &&
        night.remMinutes == null &&
        night.restingHrBpm == null &&
        night.hrvMs == null &&
        night.recoveryPct == null

/**
 * Layer B Activity-Grade Dose Detail screen (`GooseRoute.DoseDetail`).
 * Executes all `BiohackStore` and `Core*` reads/writes off-main on `Dispatchers.IO`.
 */
@Composable
fun GoosePkDoseDetailScreen(
    doseId: String,
    epochDay: Long,
    onBack: () -> Unit,
    onOpenWorkout: ((String) -> Unit)? = null,
    onOpenSleepNight: ((Long) -> Unit)? = null,
    onOpenRecoveryDetail: ((Long) -> Unit)? = null,
    onOpenMetricHistory: ((GooseMetricKey, Long) -> Unit)? = null,
    onOpenDoseDetail: ((String, Long) -> Unit)? = null,
    onOpenTrendsOverlay: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zone = remember { ZoneId.systemDefault() }
    val day = remember(epochDay) { LocalDate.ofEpochDay(epochDay) }

    var refreshTick by remember { mutableIntStateOf(0) }
    var loadState by remember(doseId, epochDay) { mutableStateOf(DoseDetailLoadState()) }
    var showAddNoteSheet by remember { mutableStateOf(false) }
    var sheetMode by remember { mutableStateOf<PkSheetMode?>(null) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var pinnedEpochRequest by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(doseId, epochDay, refreshTick) {
        loadState = loadDoseDetailOffMain(context, doseId, day, zone)
    }

    fun runIo(afterDeletePop: Boolean = false, block: () -> Unit) {
        scope.launch {
            withContext(Dispatchers.IO) {
                try {
                    block()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    Unit
                }
            }
            if (afterDeletePop) onBack() else refreshTick++
        }
    }

    val snapshot = loadState.snapshot
    GoosePkDoseDetailScaffold(
        loading = loadState.loading,
        snapshot = snapshot,
        measuredSleepHrSeries = loadState.measuredSleepHrSeries,
        rhrNadirEpochSec = loadState.rhrNadirEpochSec,
        sevenDayBaseline = loadState.sevenDayBaseline,
        overlapNotes = loadState.overlapNotes,
        zone = zone,
        pinnedEpochRequest = pinnedEpochRequest,
        onPinnedEpochConsumed = { pinnedEpochRequest = null },
        onBack = onBack,
        onEditDose = { sheetMode = PkSheetMode.LOG_DOSE },
        onOpenOverride = { sheetMode = PkSheetMode.HALF_LIFE_OVERRIDE },
        onOpenAddNote = { showAddNoteSheet = true },
        onTapNote = { note -> pinnedEpochRequest = note.recordedAtEpochSec },
        onDeleteNote = { noteId -> runIo { BiohackStoreProvider.get(context).deleteDoseNote(noteId) } },
        onRequestDeleteDose = { showDeleteConfirm = true },
        onOpenWorkout = onOpenWorkout,
        onOpenSleepNight = onOpenSleepNight,
        onOpenRecoveryDetail = onOpenRecoveryDetail,
        onOpenMetricHistory = onOpenMetricHistory,
        onOpenDoseDetail = onOpenDoseDetail,
        onOpenTrendsOverlay = onOpenTrendsOverlay,
    )

    if (showAddNoteSheet && snapshot != null) {
        PkDoseAddNoteSheet(
            doseTakenAtEpochSec = snapshot.dose.takenAtEpochSec,
            zone = zone,
            onDismiss = { showAddNoteSheet = false },
            onSave = { mood, intensity, text, recordedAt ->
                showAddNoteSheet = false
                val note = DoseSessionNote(
                    id = "note_${UUID.randomUUID().toString().take(8)}",
                    doseId = snapshot.dose.id,
                    recordedAtEpochSec = recordedAt,
                    mood = mood,
                    intensity = intensity,
                    text = text.trim(),
                )
                runIo { BiohackStoreProvider.get(context).insertDoseNote(note) }
            },
        )
    }

    val activeSheetMode = sheetMode
    if (activeSheetMode != null && snapshot != null) {
        GoosePkDoseSheet(
            selectedDate = day,
            zone = zone,
            allCompounds = loadState.allCompounds.ifEmpty { listOf(snapshot.compound) },
            overrides = loadState.overrides,
            scheduledSuggestions = emptyList(),
            initialMode = activeSheetMode,
            initialCompoundId = snapshot.compound.id,
            editingDose = if (activeSheetMode == PkSheetMode.LOG_DOSE) snapshot.dose else null,
            onDismiss = { sheetMode = null },
            onSaveDose = { updated ->
                sheetMode = null
                runIo { BiohackStoreProvider.get(context).updateDose(updated) }
            },
            onDeleteDose = { id ->
                sheetMode = null
                runIo(afterDeletePop = true) { BiohackStoreProvider.get(context).deleteDose(id) }
            },
            onSaveSchedule = { sched ->
                sheetMode = null
                runIo { BiohackStoreProvider.get(context).upsertSchedule(sched) }
            },
            onSaveCustomCompound = { spec ->
                sheetMode = null
                runIo { BiohackStoreProvider.get(context).upsertCustomCompound(spec) }
            },
            onSaveOverride = { ov ->
                sheetMode = null
                runIo { BiohackStoreProvider.get(context).upsertCompoundOverride(ov) }
            },
            onDeleteOverride = { cid ->
                sheetMode = null
                runIo { BiohackStoreProvider.get(context).deleteCompoundOverride(cid) }
            },
        )
    }

    if (showDeleteConfirm && snapshot != null) {
        PkDoseDeleteDialog(
            doseTitle = formatConsumerDoseTitle(snapshot.dose, snapshot.compound),
            isFoodDerived = snapshot.dose.sourceKind == DoseSourceKind.FOOD_LOG_MEASURED ||
                snapshot.dose.sourceKind == DoseSourceKind.FOOD_LOG_ESTIMATED,
            onDismiss = { showDeleteConfirm = false },
            onConfirmDelete = {
                showDeleteConfirm = false
                runIo(afterDeletePop = true) { BiohackStoreProvider.get(context).deleteDose(snapshot.dose.id) }
            },
        )
    }
}

private suspend fun loadDoseDetailOffMain(
    context: android.content.Context,
    doseId: String,
    day: LocalDate,
    zone: ZoneId,
): DoseDetailLoadState = withContext(Dispatchers.IO) {
    try {
        val store = BiohackStoreProvider.get(context)
        val loader = PkSnapshotLoader.create(context)
        val detail = loader.loadDoseActivityDetail(doseId = doseId, day = day, zone = zone)
        val catalog = loader.loadCatalogWithOverrides()
        val overrides = store.listCompoundOverrides().associateBy { it.compoundId.lowercase(Locale.US) }

        // Move 2: Load actual measured overnight HR inside the shaded Sleep span (off-main).
        var sleepHrSeries: List<Pair<Long, Double>> = emptyList()
        var nadirEpoch: Long? = null
        var baseline = PkSevenDayUsualBaseline()
        var overlapNotes: List<PkOverlapNote> = emptyList()

        if (detail != null) {
            val sStart = detail.thatNight.sleepStartEpochSec
            val sEnd = detail.thatNight.sleepEndEpochSec
            val doseDay = Instant.ofEpochSecond(detail.dose.takenAtEpochSec).atZone(zone).toLocalDate()
            try {
                overlapNotes = loader.loadSameDayOverlapNotes(
                    targetCompoundId = detail.compound.id,
                    day = doseDay,
                    catalog = catalog,
                    bedtimeEpochSec = sStart,
                    zone = zone,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                Unit
            }
            try {
                CoreRead.open(context.applicationContext)
                if (sStart != null && sEnd != null && sEnd > sStart) {
                    sleepHrSeries = CoreRead.heartRate(sStart, sEnd)
                        .asSequence()
                        .filter { it.bpm.isFinite() && it.bpm in 30.0..220.0 }
                        .map { it.ts to it.bpm }
                        .toList()
                    nadirEpoch = detail.thatNight.rhrNadirOffsetHours
                        ?.takeIf { it.isFinite() && it > 0.0 }
                        ?.let { sStart + (it * 3_600.0).toLong() }
                }
                val deviceId = (context.applicationContext as? NoopApplication)?.activeDeviceId.orEmpty()
                val trailingRows = CoreDailyRows.rows(
                    from = doseDay.minusDays(7).toString(),
                    to = doseDay.minusDays(1).toString(),
                    deviceId = deviceId,
                ).orEmpty()
                if (trailingRows.isNotEmpty()) {
                    baseline = PkSevenDayUsualBaseline(
                        deepMinutes = trailingRows.mapNotNull { it.deepMin?.takeIf(Double::isFinite) }.takeIf { it.isNotEmpty() }?.average(),
                        restingHrBpm = trailingRows.mapNotNull { it.restingHr?.toDouble()?.takeIf(Double::isFinite) }.takeIf { it.isNotEmpty() }?.average(),
                        hrvMs = trailingRows.mapNotNull { it.avgHrv?.takeIf(Double::isFinite) }.takeIf { it.isNotEmpty() }?.average(),
                        recoveryPct = trailingRows.mapNotNull { it.recovery?.takeIf(Double::isFinite) }.takeIf { it.isNotEmpty() }?.average(),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                Unit
            }
        }

        DoseDetailLoadState(
            loading = false,
            snapshot = detail,
            allCompounds = catalog,
            overrides = overrides,
            measuredSleepHrSeries = sleepHrSeries,
            rhrNadirEpochSec = nadirEpoch,
            sevenDayBaseline = baseline,
            overlapNotes = overlapNotes,
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        DoseDetailLoadState(loading = false)
    }
}

@Composable
private fun GoosePkDoseDetailScaffold(
    loading: Boolean,
    snapshot: PkDoseActivityDetailSnapshot?,
    measuredSleepHrSeries: List<Pair<Long, Double>>,
    rhrNadirEpochSec: Long?,
    sevenDayBaseline: PkSevenDayUsualBaseline,
    overlapNotes: List<PkOverlapNote>,
    zone: ZoneId,
    pinnedEpochRequest: Long?,
    onPinnedEpochConsumed: () -> Unit,
    onBack: () -> Unit,
    onEditDose: () -> Unit,
    onOpenOverride: () -> Unit,
    onOpenAddNote: () -> Unit,
    onTapNote: (DoseSessionNote) -> Unit,
    onDeleteNote: (String) -> Unit,
    onRequestDeleteDose: () -> Unit,
    onOpenWorkout: ((String) -> Unit)?,
    onOpenSleepNight: ((Long) -> Unit)?,
    onOpenRecoveryDetail: ((Long) -> Unit)?,
    onOpenMetricHistory: ((GooseMetricKey, Long) -> Unit)?,
    onOpenDoseDetail: ((String, Long) -> Unit)?,
    onOpenTrendsOverlay: ((String) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val listState = rememberLazyListState()
    val headerTitle = snapshot?.let { formatConsumerDoseTitle(it.dose, it.compound) } ?: "Dose Detail"
    val headerSub = snapshot?.let { s ->
        val dIso = Instant.ofEpochSecond(s.dose.takenAtEpochSec).atZone(zone).toLocalDate().toString()
        val hm = formatEpochHm(s.dose.takenAtEpochSec, zone)
        val src = formatDoseSourceBadge(s.dose.sourceKind, s.dose.userModified).uppercase(Locale.US)
        "$dIso · $hm · $src"
    }

    val hasSnapshot = snapshot != null

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = headerTitle,
            subtitle = headerSub,
            onBack = onBack,
            instrumentMode = true,
            trailing = if (hasSnapshot) {
                {
                    IconButton(onClick = onEditDose) {
                        Icon(
                            imageVector = Icons.Rounded.Edit,
                            contentDescription = "Edit dose",
                            tint = tokens.contentSecondary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            } else null,
        )

        when {
            loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Text(
                        text = "Loading dose activity…",
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    )
                }
            }
            snapshot == null -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Text(
                        text = "This dose entry is no longer available.",
                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                    )
                }
            }
            else -> {
                val waterfall = remember(snapshot, zone, measuredSleepHrSeries, rhrNadirEpochSec) {
                    GoosePkVerticalWaterfallMath.buildDoseDetailModel(snapshot, zone, measuredSleepHrSeries, rhrNadirEpochSec)
                }
                val detailHolder = remember(snapshot.dose.id) { PkWaterfallInteractionHolder() }
                var heroPinnedEpoch by remember(snapshot.dose.id) { mutableStateOf<Long?>(null) }
                LaunchedEffect(pinnedEpochRequest) {
                    if (pinnedEpochRequest != null) {
                        listState.animateScrollToItem(0)
                        heroPinnedEpoch = pinnedEpochRequest
                    }
                }
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(bottom = 40.dp),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    item(key = "dose_hero_${snapshot.dose.id}", contentType = "dose_hero") {
                        PkDoseHeroPanel(
                            snapshot = snapshot,
                            waterfall = waterfall,
                            holder = detailHolder,
                            zone = zone,
                            pinnedEpochRequest = heroPinnedEpoch,
                            onPinnedEpochConsumed = {
                                heroPinnedEpoch = null
                                onPinnedEpochConsumed()
                            },
                            onOpenTrendsOverlay = if (snapshot.isLongActingWeekly && onOpenTrendsOverlay != null) {
                                { onOpenTrendsOverlay(snapshot.compound.id) }
                            } else null,
                        )
                    }

                    if (overlapNotes.isNotEmpty()) {
                        item(key = "dose_overlap_${snapshot.dose.id}", contentType = "dose_overlap") {
                            Spacer(Modifier.height(10.dp))
                            GoosePkOverlapNotesStrip(
                                notes = overlapNotes,
                                zone = zone,
                            )
                        }
                    }

                    item(key = "dose_notes_${snapshot.dose.id}", contentType = "dose_notes") {
                        Spacer(Modifier.height(10.dp))
                        PkDoseSessionNotesPanel(
                            doseTakenAtEpochSec = snapshot.dose.takenAtEpochSec,
                            notes = snapshot.sessionNotes,
                            zone = zone,
                            onAddNote = onOpenAddNote,
                            onTapNote = onTapNote,
                            onDeleteNote = onDeleteNote,
                        )
                    }

                    item(key = "dose_body_ctx_${snapshot.dose.id}", contentType = "dose_body_ctx") {
                        Spacer(Modifier.height(10.dp))
                        PkDoseBodyContextPanel(
                            snapshot = snapshot,
                            zone = zone,
                            onOpenWorkout = onOpenWorkout,
                            onOpenSleepNight = onOpenSleepNight,
                            onOpenRecoveryDetail = onOpenRecoveryDetail,
                            onOpenMetricHistory = onOpenMetricHistory,
                        )
                    }

                    item(key = "dose_similar_${snapshot.dose.id}", contentType = "dose_similar") {
                        Spacer(Modifier.height(10.dp))
                        PkDoseSimilarDaysPanel(
                            snapshot = snapshot,
                            sevenDayBaseline = sevenDayBaseline,
                            zone = zone,
                            onOpenDoseDetail = onOpenDoseDetail,
                        )
                    }

                    item(key = "dose_footer_${snapshot.dose.id}", contentType = "dose_footer") {
                        Spacer(Modifier.height(12.dp))
                        PkDoseFooterActions(
                            canSetPersonalOverride = snapshot.compound.halfLifeHours != null && !snapshot.isLongActingWeekly,
                            isPersonalOverride = snapshot.compound.isUserOverride,
                            showTrendsButton = snapshot.isLongActingWeekly && onOpenTrendsOverlay != null,
                            onSetPersonalOverride = onOpenOverride,
                            onOpenTrendsOverlay = { onOpenTrendsOverlay?.invoke(snapshot.compound.id) },
                            onDelete = onRequestDeleteDose,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PkWeeklyDoseStrip(
    snapshot: PkDoseActivityDetailSnapshot, zone: ZoneId, restLine: String,
    pinnedEpochRequest: Long?, onPinnedEpochConsumed: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val start = snapshot.windowStartEpochSec
    val end = snapshot.windowEndEpochSec
    val strip = remember(snapshot) {
        val spec = snapshot.compound
        val dose = snapshot.dose
        val input = PkLaneCurveInput(spec.id, formatConsumerCompoundName(spec.id, spec.name), pkSeriesColorRoleFor(spec.id, 0),
            snapshot.curve, DoseQuantity(dose.doseAmount, dose.doseUnit).toCanonical(), null)
        GoosePkLuminanceMath.buildStrip(listOf(input), start, end, bedtimeEpochSec = null)
    }
    var pinnedEpoch by remember(snapshot.dose.id) { mutableStateOf<Long?>(null) }
    LaunchedEffect(pinnedEpochRequest) {
        if (pinnedEpochRequest != null) {
            pinnedEpoch = pinnedEpochRequest
            onPinnedEpochConsumed()
        }
    }
    if (strip != null) GoosePkLuminanceStrip(strip, crosshairEpochSec = pinnedEpoch)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        for (epoch in listOf(start, start + (end - start) / 2, end)) {
            Text(formatEpochHm(epoch, zone), style = GooseType.MonoCaption, color = tokens.contentTertiary)
        }
    }
    Text(restLine, style = GooseType.MonoLabel, color = tokens.contentSecondary)
}

@Composable
private fun PkDoseHeroPanel(
    snapshot: PkDoseActivityDetailSnapshot,
    waterfall: PkVerticalWaterfallModel,
    holder: PkWaterfallInteractionHolder,
    zone: ZoneId,
    pinnedEpochRequest: Long?,
    onPinnedEpochConsumed: () -> Unit,
    onOpenTrendsOverlay: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val title = formatConsumerCurveHeader(snapshot.curve)
    val trailingBadge = when {
        onOpenTrendsOverlay != null -> "30D–90D ›"
        snapshot.compound.isUserOverride -> "PERSONAL t½"
        snapshot.curve is PkCurveResult.PhaseEnvelopeCurve -> "CC0 PHASE"
        snapshot.curve is PkCurveResult.SaturationTimeline -> "SATURATION"
        snapshot.curve is PkCurveResult.NonKinetic -> "INTAKE"
        else -> "POP. EST."
    }

    GooseInstrumentPanel(
        title = title,
        trailing = trailingBadge,
        trailingColor = if (snapshot.compound.isUserOverride) tokens.signalWarning else tokens.contentSecondary,
        onTrailingClick = onOpenTrendsOverlay,
    ) {
        if (snapshot.dose.doseUnknown) {
            Text(
                text = "Dose amount unrecorded — excluded from summed mass and curve estimates.",
                style = GooseType.Body.copy(color = tokens.contentSecondary),
            )
            return@GooseInstrumentPanel
        }
        when (val curve = snapshot.curve) {
            is PkCurveResult.SystemicMassCurve,
            is PkCurveResult.EthanolBacCurve,
            is PkCurveResult.PhaseEnvelopeCurve,
            -> {
                if (snapshot.isLongActingWeekly) {
                    PkWeeklyDoseStrip(snapshot, zone, waterfall.restLine, pinnedEpochRequest, onPinnedEpochConsumed)
                } else {
                    GoosePkVerticalWaterfall(waterfall, zone, holder, pinnedEpochRequest = pinnedEpochRequest,
                        onPinnedEpochConsumed = onPinnedEpochConsumed)
                }
                PkWaterfallProvenanceFooter(waterfall.provenanceSummary, waterfall.provenanceCitation,
                    waterfall.disclaimer, curve is PkCurveResult.EthanolBacCurve)
            }
            is PkCurveResult.SaturationTimeline -> {
                val pct = curve.currentSaturationPct.roundToInt().coerceIn(0, 100)
                Text(
                    text = "$pct% estimated muscle saturation · Washout ~${curve.estimatedWashoutDays}d",
                    style = GooseType.MonoValue.copy(color = tokens.signalLabActive),
                )
                Spacer(Modifier.height(10.dp))
                GooseMicroTickBar(
                    fraction = (curve.currentSaturationPct / 100.0).toFloat().coerceIn(0f, 1f),
                    accent = tokens.signalLabActive,
                    segments = 20,
                    height = 12.dp,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Tracked as multi-week intramuscular saturation rather than acute plasma decay.",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            }
            is PkCurveResult.NonKinetic -> {
                val qty = DoseQuantity(snapshot.dose.doseAmount, snapshot.dose.doseUnit).formatCompact()
                Text(
                    text = "Logged intake: $qty at ${formatEpochHm(snapshot.dose.takenAtEpochSec, zone)}",
                    style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = curve.reason,
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            }
        }
    }
}

@Composable
private fun PkDoseSessionNotesPanel(
    doseTakenAtEpochSec: Long,
    notes: List<DoseSessionNote>,
    zone: ZoneId,
    onAddNote: () -> Unit,
    onTapNote: (DoseSessionNote) -> Unit,
    onDeleteNote: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    GooseInstrumentPanel(
        title = "SESSION NOTES",
        trailing = "+ NOTE",
        onTrailingClick = onAddNote,
    ) {
        if (notes.isEmpty()) {
            Text(
                text = "No session notes logged for this dose.",
                style = GooseType.Caption.copy(color = tokens.contentTertiary),
            )
            return@GooseInstrumentPanel
        }
        val sorted = remember(notes) { notes.sortedBy { it.recordedAtEpochSec } }
        sorted.forEachIndexed { idx, note ->
            PkSessionNoteRow(
                doseTakenAtEpochSec = doseTakenAtEpochSec,
                note = note,
                zone = zone,
                onClick = { onTapNote(note) },
                onDelete = { onDeleteNote(note.id) },
            )
            if (idx < sorted.lastIndex) {
                GooseHairlineDivider()
            }
        }
    }
}

@Composable
private fun PkSessionNoteRow(
    doseTakenAtEpochSec: Long,
    note: DoseSessionNote,
    zone: ZoneId,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val offsetLbl = formatRelativeOffsetLabel(doseTakenAtEpochSec, note.recordedAtEpochSec)
    val hm = formatEpochHm(note.recordedAtEpochSec, zone)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .goosePressable(pressedScale = 0.99f, role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = offsetLbl,
            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            modifier = Modifier.width(46.dp),
            maxLines = 1,
        )
        PkSessionNoteContentColumn(
            hm = hm,
            note = note,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(GooseShapes.Pill)
                .goosePressable(pressedScale = 0.94f, role = Role.Button, onClick = onDelete),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Delete note",
                tint = tokens.contentTertiary,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

@Composable
private fun PkSessionNoteContentColumn(
    hm: String,
    note: DoseSessionNote,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = hm,
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            )
            note.mood?.let { mood ->
                Box(
                    modifier = Modifier
                        .clip(GooseShapes.Subtle)
                        .background(tokens.surfaceElevated)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Subtle)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = mood.label,
                        style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                    )
                }
            }
            note.intensity?.let { lvl ->
                Text(
                    text = "$lvl/5",
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                )
            }
        }
        if (note.text.isNotBlank()) {
            Text(
                text = note.text,
                style = GooseType.Body.copy(color = tokens.contentPrimary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PkDoseBodyContextPanel(
    snapshot: PkDoseActivityDetailSnapshot,
    zone: ZoneId,
    onOpenWorkout: ((String) -> Unit)?,
    onOpenSleepNight: ((Long) -> Unit)?,
    onOpenRecoveryDetail: ((Long) -> Unit)?,
    onOpenMetricHistory: ((GooseMetricKey, Long) -> Unit)?,
) {
    val doseDay = Instant.ofEpochSecond(snapshot.dose.takenAtEpochSec).atZone(zone).toLocalDate()
    val nextEpochDay = doseDay.plusDays(1).toEpochDay()
    val hasActiveWindowTelemetry = snapshot.activeWorkouts.isNotEmpty() ||
        snapshot.activeWindowMeanHrBpm != null ||
        snapshot.daytimeStressMean != null

    GooseInstrumentPanel(
        title = "BODY CONTEXT",
        trailing = "THAT DAY & NIGHT",
    ) {
        if (hasActiveWindowTelemetry) {
            PkActiveWindowContextBlock(
                workouts = snapshot.activeWorkouts,
                meanHrBpm = snapshot.activeWindowMeanHrBpm,
                peakHrBpm = snapshot.activeWindowPeakHrBpm,
                stressMean = snapshot.daytimeStressMean,
                zone = zone,
                onOpenWorkout = onOpenWorkout,
            )
            Spacer(Modifier.height(10.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(10.dp))
        }
        PkThatNightContextBlock(
            snapshot = snapshot,
            nextEpochDay = nextEpochDay,
            zone = zone,
            onOpenSleepNight = onOpenSleepNight,
            onOpenRecoveryDetail = onOpenRecoveryDetail,
            onOpenMetricHistory = onOpenMetricHistory,
        )
    }
}

/** Formats stored 0–100 workout Effort into Borg `0–21` strain (`STR 7.5/21`) matching Today & Workout Detail. */
internal fun formatPkWorkoutBorgStrain(storedEffort: Double?): String =
    storedEffort?.takeIf { it.isFinite() }?.let { "STR ${GooseLogic.formatStrainFromEffort(it)}/21" } ?: "Session"

@Composable
private fun PkActiveWindowContextBlock(
    workouts: List<PkWorkoutSummaryRaw>,
    meanHrBpm: Double?,
    peakHrBpm: Double?,
    stressMean: Double?,
    zone: ZoneId,
    onOpenWorkout: ((String) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    Text(
        text = "DURING ACTIVE WINDOW",
        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
    )
    Spacer(Modifier.height(4.dp))
    workouts.forEach { w ->
        val timeSpan = "${formatEpochHm(w.startEpochSec, zone)}–${formatEpochHm(w.endEpochSec, zone)}"
        val strainVal = formatPkWorkoutBorgStrain(w.strain)
        val hrDelta = w.avgHr?.let { if (onOpenWorkout != null) "$it bpm ›" else "$it bpm" }
            ?: if (onOpenWorkout != null) "›" else null
        GooseInstrumentKvRow(
            key = "${w.sport.uppercase(Locale.US)} · $timeSpan",
            value = strainVal,
            delta = hrDelta,
            leadingDotColor = tokens.signalStrain,
            onClick = onOpenWorkout?.let { open -> { open(w.id) } },
        )
    }
    if (meanHrBpm != null || stressMean != null) {
        val valueStr = buildList {
            if (meanHrBpm != null) {
                val peakPart = peakHrBpm?.let { " (pk ${it.roundToInt()})" }.orEmpty()
                add("${meanHrBpm.roundToInt()} bpm avg$peakPart")
            }
            if (stressMean != null) {
                add("Stress ${String.format(Locale.US, "%.1f", stressMean)}")
            }
        }.joinToString(" · ")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "WINDOW HR · STRESS",
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = valueStr,
                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PkThatNightContextBlock(
    snapshot: PkDoseActivityDetailSnapshot,
    nextEpochDay: Long,
    zone: ZoneId,
    onOpenSleepNight: ((Long) -> Unit)?,
    onOpenRecoveryDetail: ((Long) -> Unit)?,
    onOpenMetricHistory: ((GooseMetricKey, Long) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val night = snapshot.thatNight
    val sStart = night.sleepStartEpochSec
    val sEnd = night.sleepEndEpochSec
    val nightSpan = if (sStart != null && sEnd != null) {
        "THAT NIGHT · ${formatEpochHm(sStart, zone)}–${formatEpochHm(sEnd, zone)}"
    } else {
        "THAT NIGHT"
    }
    Text(
        text = nightSpan,
        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
    )
    Spacer(Modifier.height(6.dp))
    PkConfounderBadgeRow(
        tags = night.contextTags,
        prefixLabel = "Also that day",
        showEmptyNote = true,
    )
    Spacer(Modifier.height(6.dp))

    val sleepOnsetText = formatSleepOnsetEstimate(snapshot, zone)
    if (sleepOnsetText != null) {
        GooseInstrumentKvRow(
            key = "EST. AT SLEEP ONSET",
            value = sleepOnsetText,
            valueColor = if (snapshot.curve is PkCurveResult.EthanolBacCurve) tokens.signalWarning else tokens.contentPrimary,
            showRule = !isDoseNightPending(night),
        )
    }

    if (isDoseNightPending(night)) {
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Night pending — sleep, RHR, HRV, and Charge will populate after tonight.",
            style = GooseType.Caption.copy(color = tokens.contentTertiary),
        )
        return
    }

    val sleepVal = buildString {
        night.asleepMinutes?.let { append(formatDurationHm(it)) } ?: append("—")
        val dStr = night.deepMinutes?.let { "${it.roundToInt()}m" }
        val rStr = night.remMinutes?.let { "${it.roundToInt()}m" }
        if (dStr != null || rStr != null) {
            append(" · ${dStr ?: "—"} / ${rStr ?: "—"}")
        }
    }
    val sleepDelta = night.sleepPerfPct?.let { "${it.roundToInt()}%" }
        ?.let { if (onOpenSleepNight != null) "$it ›" else it }
        ?: if (onOpenSleepNight != null) "›" else null
    GooseInstrumentKvRow(
        key = "SLEEP · DEEP / REM",
        value = sleepVal,
        delta = sleepDelta,
        onClick = onOpenSleepNight?.let { open -> { open(nextEpochDay) } },
    )

    val rhrVal = buildString {
        night.restingHrBpm?.let { append("${it.roundToInt()} bpm") } ?: append("—")
        night.rhrNadirOffsetHours?.let { append(" · +${String.format(Locale.US, "%.1f", it)}h") }
    }
    GooseInstrumentKvRow(
        key = "OVERNIGHT RHR · NADIR",
        value = rhrVal,
        delta = if (onOpenMetricHistory != null) "›" else null,
        onClick = onOpenMetricHistory?.let { open -> { open(GooseMetricKey.RestingHr, nextEpochDay) } },
    )

    val hrvPart = night.hrvMs?.let { "${it.roundToInt()} ms" } ?: "—"
    val chgPart = night.recoveryPct?.let { "${it.roundToInt()}%" } ?: "—"
    GooseInstrumentKvRow(
        key = "HRV · NEXT CHARGE",
        value = "$hrvPart · $chgPart",
        valueColor = night.recoveryPct?.let { tokens.forRecovery(it) } ?: tokens.contentPrimary,
        delta = if (onOpenRecoveryDetail != null) "›" else null,
        showRule = false,
        onClick = onOpenRecoveryDetail?.let { open -> { open(nextEpochDay) } },
    )
}

private fun formatSleepOnsetEstimate(snapshot: PkDoseActivityDetailSnapshot, zone: ZoneId): String? {
    val n = snapshot.thatNight
    val lo = n.estimatedAtSleepOnsetLow
    val nom = n.estimatedAtSleepOnsetNominal
    val hi = n.estimatedAtSleepOnsetHigh
    if (lo == null || nom == null || hi == null) return null
    return when (val curve = snapshot.curve) {
        is PkCurveResult.EthanolBacCurve -> {
            if (hi >= 0.005) {
                val range = formatBacRange2Dec(lo, nom, hi)
                val slow = n.ethanolClearedSlowEpochSec?.let { " · clears ~${formatEpochHm(it, zone)}" }.orEmpty()
                "$range$slow"
            } else {
                val slow = n.ethanolClearedSlowEpochSec?.let { "Cleared ~${formatEpochHm(it, zone)}" } ?: "Below 0.01 g/dL"
                slow
            }
        }
        is PkCurveResult.SystemicMassCurve -> {
            formatRangeForUnit(lo, nom, hi, curve.displayUnit, curve.isRibbonCollapsed)
        }
        is PkCurveResult.PhaseEnvelopeCurve -> {
            val loP = (lo * 100.0).roundToInt().coerceIn(0, 100)
            val hiP = (hi * 100.0).roundToInt().coerceIn(0, 100)
            if (loP == hiP) "$hiP% phase" else "$loP–$hiP% phase"
        }
        else -> null
    }
}

private fun formatDurationHm(minutes: Double): String {
    val total = minutes.roundToInt().coerceAtLeast(0)
    val h = total / 60
    val m = total % 60
    return if (h > 0) "${h}h ${m}m" else "${m}m"
}

@Composable
private fun PkDoseSimilarDaysPanel(
    snapshot: PkDoseActivityDetailSnapshot,
    sevenDayBaseline: PkSevenDayUsualBaseline,
    zone: ZoneId,
    onOpenDoseDetail: ((String, Long) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val matches = snapshot.similarDays.take(4)
    val (cleanMatches, confoundedMatches) = remember(matches) { partitionSimilarDaysCleanFirst(matches) }
    val seriesColor = resolvePkSeriesColor(pkSeriesColorRoleFor(snapshot.compound.id, 0), tokens)
    val tierCaption = matches.firstOrNull()?.matchTierLabel?.let { "$it · 180d lookback" }
        ?: "Similar dose (±35%) & timing (±90m) · 180d lookback"

    GooseInstrumentPanel(
        title = "OTHER TIMES LIKE THIS",
        trailing = "${matches.size} PAST DAYS",
    ) {
        Text(
            text = tierCaption,
            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
        )
        PkSevenDayUsualBar(baseline = sevenDayBaseline)
        Spacer(Modifier.height(10.dp))
        PkSimilarDaysHeaderRow()
        Spacer(Modifier.height(4.dp))
        GooseHairlineDivider()

        val thisTime = formatEpochHm(snapshot.dose.takenAtEpochSec, zone)
        val thisQty = if (snapshot.dose.doseUnknown) "—" else DoseQuantity(snapshot.dose.doseAmount, snapshot.dose.doseUnit).formatCompact()
        PkSimilarDayTableRow(
            label = "THIS DAY · $thisTime · $thisQty",
            outcome = snapshot.thisDayOutcome,
            sevenDayBaseline = sevenDayBaseline,
            isPinnedCurrent = true,
            dimmed = false,
            accentColor = seriesColor,
            onClick = null,
        )

        if (matches.isEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = "No similar past entries yet — past days with similar dose and timing will appear here side by side.",
                style = GooseType.Body.copy(color = tokens.contentSecondary),
            )
            return@GooseInstrumentPanel
        }

        cleanMatches.forEach { match ->
            GooseHairlineDivider()
            PkSimilarMatchEntryRow(
                match = match,
                sevenDayBaseline = sevenDayBaseline,
                dimmed = false,
                accentColor = seriesColor,
                zone = zone,
                onOpenDoseDetail = onOpenDoseDetail,
            )
        }

        if (confoundedMatches.isNotEmpty()) {
            PkWithOtherFactorsDivider()
            confoundedMatches.forEachIndexed { idx, match ->
                if (idx > 0) GooseHairlineDivider()
                PkSimilarMatchEntryRow(
                    match = match,
                    sevenDayBaseline = sevenDayBaseline,
                    dimmed = true,
                    accentColor = seriesColor,
                    zone = zone,
                    onOpenDoseDetail = onOpenDoseDetail,
                )
            }
        }
    }
}

@Composable
private fun PkSevenDayUsualBar(baseline: PkSevenDayUsualBaseline) {
    val line = formatSevenDayUsualLine(baseline) ?: return
    val tokens = GooseTheme.tokens
    Spacer(Modifier.height(8.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Subtle)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Subtle)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "7D USUAL",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
        Text(
            text = line.removePrefix("Usual: "),
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PkWithOtherFactorsDivider() {
    val tokens = GooseTheme.tokens
    Spacer(Modifier.height(8.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        GooseHairlineDivider(modifier = Modifier.weight(1f))
        Text(
            text = "WITH OTHER FACTORS",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
        GooseHairlineDivider(modifier = Modifier.weight(1f))
    }
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun PkSimilarMatchEntryRow(
    match: PkSimilarDayMatch,
    sevenDayBaseline: PkSevenDayUsualBaseline,
    dimmed: Boolean,
    accentColor: Color,
    zone: ZoneId,
    onOpenDoseDetail: ((String, Long) -> Unit)?,
) {
    val matchDate = try {
        LocalDate.parse(match.outcome.dayIso)
    } catch (_: Exception) {
        Instant.ofEpochSecond(match.referenceDose.takenAtEpochSec).atZone(zone).toLocalDate()
    }
    val matchHm = formatEpochHm(match.referenceDose.takenAtEpochSec, zone)
    val matchQty = DoseQuantity(match.referenceDose.doseAmount, match.referenceDose.doseUnit).formatCompact()
    PkSimilarDayTableRow(
        label = "${formatDayShort(match.outcome.dayIso)} · $matchHm · $matchQty",
        outcome = match.outcome,
        sevenDayBaseline = sevenDayBaseline,
        isPinnedCurrent = false,
        dimmed = dimmed,
        accentColor = accentColor,
        onClick = onOpenDoseDetail?.let { open ->
            { open(match.referenceDose.id, matchDate.toEpochDay()) }
        },
    )
}

@Composable
private fun PkSimilarDaysHeaderRow() {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 10.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "DAY / TIME",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            modifier = Modifier.weight(1.7f),
        )
        Text("DEEP", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), textAlign = TextAlign.End, modifier = Modifier.width(44.dp))
        Text("RHR", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), textAlign = TextAlign.End, modifier = Modifier.width(38.dp))
        Text("HRV", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), textAlign = TextAlign.End, modifier = Modifier.width(38.dp))
        Text("CHG", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), textAlign = TextAlign.End, modifier = Modifier.width(40.dp))
    }
}

@Composable
private fun PkSimilarDayTableRow(
    label: String,
    outcome: PkDayBodyOutcome,
    sevenDayBaseline: PkSevenDayUsualBaseline,
    isPinnedCurrent: Boolean,
    dimmed: Boolean,
    accentColor: Color,
    onClick: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val gaugePos = computeBaselineDotPosition(outcome.deepMinutes, sevenDayBaseline.deepMinutes, halfSpan = 40.0)
        ?: computeBaselineDotPosition(outcome.recoveryPct, sevenDayBaseline.recoveryPct, halfSpan = 30.0)
    val gaugeDotColor = outcome.recoveryPct?.let { tokens.forRecovery(it) } ?: accentColor

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .background(if (isPinnedCurrent) tokens.surfaceSlabWash else Color.Transparent)
            .then(
                if (onClick != null) Modifier.goosePressable(pressedScale = 0.99f, role = Role.Button, onClick = onClick)
                else Modifier,
            ),
    ) {
        if (isPinnedCurrent) {
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .fillMaxHeight()
                    .background(accentColor),
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 50.dp)
                .padding(
                    start = if (isPinnedCurrent) 8.dp else 10.dp,
                    end = 8.dp,
                    top = 8.dp,
                    bottom = 8.dp,
                ),
            verticalArrangement = Arrangement.Center,
        ) {
            PkSimilarDayMetricsRow(
                label = label,
                outcome = outcome,
                isPinnedCurrent = isPinnedCurrent,
                dimmed = dimmed,
            )
            if (gaugePos != null) {
                Spacer(Modifier.height(4.dp))
                PkBaselineMicroGauge(
                    dotPosition = gaugePos,
                    dotColor = gaugeDotColor.copy(alpha = if (dimmed) 0.55f else 0.95f),
                )
            }
            if (outcome.confounders.isNotEmpty()) {
                Spacer(Modifier.height(5.dp))
                PkConfounderBadgeRow(
                    tags = outcome.confounders,
                    prefixLabel = "Also that day",
                    showEmptyNote = false,
                )
            }
        }
    }
}

@Composable
private fun PkSimilarDayMetricsRow(
    label: String,
    outcome: PkDayBodyOutcome,
    isPinnedCurrent: Boolean,
    dimmed: Boolean,
) {
    val tokens = GooseTheme.tokens
    val alpha = if (dimmed) 0.55f else 1f
    val primaryInk = tokens.contentPrimary.copy(alpha = alpha)
    val labelInk = (if (isPinnedCurrent) tokens.contentPrimary else tokens.contentSecondary).copy(alpha = alpha)
    val deepTxt = outcome.deepMinutes?.let { "${it.roundToInt()}m" } ?: "—"
    val rhrTxt = outcome.restingHrBpm?.let { "${it.roundToInt()}" } ?: "—"
    val hrvTxt = outcome.hrvMs?.let { "${it.roundToInt()}" } ?: "—"
    val chgTxt = outcome.recoveryPct?.let { "${it.roundToInt()}%" } ?: "—"
    val chgColor = (outcome.recoveryPct?.let { tokens.forRecovery(it) } ?: tokens.contentTertiary).copy(alpha = alpha)

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(color = labelInk),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1.7f).padding(end = 4.dp),
        )
        Text(deepTxt, style = GooseType.MonoCaption.copy(color = primaryInk), textAlign = TextAlign.End, modifier = Modifier.width(44.dp))
        Text(rhrTxt, style = GooseType.MonoCaption.copy(color = primaryInk), textAlign = TextAlign.End, modifier = Modifier.width(38.dp))
        Text(hrvTxt, style = GooseType.MonoCaption.copy(color = primaryInk), textAlign = TextAlign.End, modifier = Modifier.width(38.dp))
        Text(chgTxt, style = GooseType.MonoCaption.copy(color = chgColor), textAlign = TextAlign.End, modifier = Modifier.width(40.dp))
    }
}

/**
 * Compact `36dp` micro-dot position gauge anchored to the center `7D USUAL` baseline tick (Move 4).
 */
@Composable
private fun PkBaselineMicroGauge(
    dotPosition: Float,
    dotColor: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val drawMod = remember(dotPosition, dotColor, tokens) {
        Modifier
            .width(36.dp)
            .height(10.dp)
            .drawWithCache {
                val midY = size.height / 2f
                val midX = size.width / 2f
                val dotX = dotPosition.coerceIn(0.08f, 0.92f) * size.width
                val trackW = 1.dp.toPx()
                val tickH = 4.dp.toPx()
                val dotR = 2.75.dp.toPx()
                onDrawBehind {
                    drawLine(
                        color = tokens.borderGridRule,
                        start = Offset(0f, midY),
                        end = Offset(size.width, midY),
                        strokeWidth = trackW,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = tokens.contentTertiary,
                        start = Offset(midX, midY - tickH),
                        end = Offset(midX, midY + tickH),
                        strokeWidth = trackW,
                        cap = StrokeCap.Round,
                    )
                    drawCircle(color = dotColor, radius = dotR, center = Offset(dotX, midY))
                }
            }
    }
    Box(modifier = modifier.then(drawMod))
}

@Composable
private fun PkDoseFooterActions(
    canSetPersonalOverride: Boolean,
    isPersonalOverride: Boolean,
    showTrendsButton: Boolean,
    onSetPersonalOverride: () -> Unit,
    onOpenTrendsOverlay: () -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showTrendsButton) {
            GooseGhostButton(
                text = "View 30d–90d Trend",
                onClick = onOpenTrendsOverlay,
                modifier = Modifier.weight(1f),
            )
        } else if (canSetPersonalOverride) {
            GooseGhostButton(
                text = if (isPersonalOverride) "Edit Personal t½" else "Set Personal t½",
                onClick = onSetPersonalOverride,
                modifier = Modifier.weight(1f),
            )
        }
        GooseGhostButton(
            text = "Delete",
            onClick = onDelete,
            accent = tokens.signalRecoveryLow,
            containerColor = tokens.surfaceSlab,
            borderColor = tokens.borderHairline,
            modifier = Modifier.weight(if (showTrendsButton || canSetPersonalOverride) 0.7f else 1f),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PkDoseAddNoteSheet(
    doseTakenAtEpochSec: Long,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onSave: (mood: DoseNoteMood?, intensity: Int?, text: String, recordedAtEpochSec: Long) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val nowSec = remember { Instant.now().epochSecond }
    val defaultOffsetSec = remember(doseTakenAtEpochSec, nowSec) {
        if (nowSec - doseTakenAtEpochSec in 0L..(12L * 3_600L)) nowSec else doseTakenAtEpochSec + 3_600L
    }
    var selectedEpoch by remember(defaultOffsetSec) { mutableStateOf(defaultOffsetSec) }
    var selectedMood by remember { mutableStateOf<DoseNoteMood?>(null) }
    var selectedIntensity by remember { mutableStateOf<Int?>(null) }
    var noteText by remember { mutableStateOf("") }

    val offsets = remember(doseTakenAtEpochSec, nowSec) {
        listOf(
            "Now" to nowSec,
            "+30m" to (doseTakenAtEpochSec + 1_800L),
            "+1h" to (doseTakenAtEpochSec + 3_600L),
            "+2h" to (doseTakenAtEpochSec + 7_200L),
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = GooseShapes.Sheet,
        containerColor = tokens.surfaceElevated,
        contentColor = tokens.contentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "ADD SESSION NOTE · ${formatEpochHm(selectedEpoch, zone)}",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                offsets.forEach { (lbl, ts) ->
                    PkNoteChoiceChip(
                        label = lbl,
                        selected = selectedEpoch == ts,
                        onClick = { selectedEpoch = ts },
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DoseNoteMood.entries.forEach { mood ->
                    PkNoteChoiceChip(
                        label = mood.label,
                        selected = selectedMood == mood,
                        onClick = { selectedMood = if (selectedMood == mood) null else mood },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "INTENSITY",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    modifier = Modifier.padding(end = 4.dp),
                )
                (1..5).forEach { lvl ->
                    PkNoteChoiceChip(
                        label = "$lvl",
                        selected = selectedIntensity == lvl,
                        onClick = { selectedIntensity = if (selectedIntensity == lvl) null else lvl },
                    )
                }
            }
            PkMonoTextField(
                value = noteText,
                onValueChange = { noteText = it.take(180) },
                label = "Subjective note (optional)",
                numeric = false,
                modifier = Modifier.fillMaxWidth(),
            )
            GoosePrimaryButton(
                text = "Save Note",
                enabled = selectedMood != null || selectedIntensity != null || noteText.isNotBlank(),
                onClick = { onSave(selectedMood, selectedIntensity, noteText, selectedEpoch) },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun PkNoteChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(GooseShapes.Control)
            .background(if (selected) tokens.surfaceActionPrimary else tokens.surfaceSlab)
            .border(
                width = 0.5.dp,
                color = if (selected) tokens.surfaceActionPrimary else tokens.borderHairline,
                shape = GooseShapes.Control,
            )
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(
                color = if (selected) tokens.contentOnActionPrimary else tokens.contentPrimary,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun PkDoseDeleteDialog(
    doseTitle: String,
    isFoodDerived: Boolean,
    onDismiss: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val bodyText = if (isFoodDerived) {
        "Removes $doseTitle from Body Load only. Your Food & Energy log entry stays unchanged."
    } else {
        "Delete $doseTitle and any attached session notes?"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = tokens.surfaceElevated,
        titleContentColor = tokens.contentPrimary,
        textContentColor = tokens.contentSecondary,
        title = { Text("Delete dose", style = GooseType.CardTitle) },
        text = { Text(bodyText, style = GooseType.Body) },
        confirmButton = {
            TextButton(onClick = onConfirmDelete) {
                Text("Delete", style = GooseType.MonoLabel.copy(color = tokens.signalRecoveryLow))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", style = GooseType.MonoLabel.copy(color = tokens.contentSecondary))
            }
        },
    )
}
