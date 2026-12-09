package com.noop.ui.biohack

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.NoopApplication
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.pk.DoseNight
import com.noop.biohack.pk.DoseNoteMood
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.PkOverlapNote
import com.noop.core.CoreDailyRows
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.trends.GooseBaselines
import com.noop.ui.trends.GooseMetricKey
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DoseDetailLoadState(
    val state: DoseDetailState,
    val allCompounds: List<PkCompoundSpec> = emptyList(),
    val overrides: Map<String, PkCompoundOverride> = emptyMap(),
)

internal class DoseDetailReadOwner {
    private val loaded = MutableStateFlow(DoseDetailLoadState(DoseDetailState.Loading))
    val state = loaded.asStateFlow()
    private val request = AtomicLong()

    suspend fun refresh(isCurrent: () -> Boolean, read: suspend () -> DoseDetailLoadState) {
        val sequence = request.incrementAndGet()
        val previous = loaded.value
        val content = previous.state as? DoseDetailState.Content
        if (content != null) loaded.value = previous.copy(state = content.copy(stale = true))
        val next = read()
        if (sequence == request.get() && isCurrent()) loaded.value = next
    }
}

@Composable
fun DoseDetailScreen(
    doseId: String,
    epochDay: Long,
    onBack: () -> Unit,
    onDeleted: (UndoableCommitReceipt) -> Unit = {},
    onOpenWorkout: ((WorkoutRow) -> Unit)? = null,
    onOpenSleepNight: ((Long) -> Unit)? = null,
    onOpenRecoveryDetail: ((Long) -> Unit)? = null,
    onOpenMetricHistory: ((GooseMetricKey, Long) -> Unit)? = null,
    onPreviousDoses: ((String) -> Unit)? = null,
    onOpenDoseDetail: ((String, Long) -> Unit)? = null,
    onOpenStack: ((String) -> Unit)? = null,
    onOpenTrendsOverlay: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zone = remember { ZoneId.systemDefault() }
    val day = remember(epochDay) { LocalDate.ofEpochDay(epochDay) }

    var refreshTick by remember { mutableIntStateOf(0) }
    val reader = remember(doseId, epochDay) { DoseDetailReadOwner() }
    val loadState by reader.state.collectAsStateWithLifecycle()
    val writer = remember(doseId) { DoseWriteOwner() }
    val writeState by writer.state.collectAsStateWithLifecycle()
    var noteId by rememberSaveable(doseId) { mutableStateOf(UUID.randomUUID().toString()) }
    var deleteId by rememberSaveable(doseId) { mutableStateOf(UUID.randomUUID().toString()) }
    var showAddNoteSheet by rememberSaveable { mutableStateOf(false) }
    var sheetMode by rememberSaveable { mutableStateOf<PkSheetMode?>(null) }
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }
    var pinnedEpochRequest by rememberSaveable { mutableStateOf<Long?>(null) }

    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val foodRevision by CoreFood.writeRevisions.collectAsStateWithLifecycle()
    LaunchedEffect(doseId, epochDay, refreshTick, doseRevision, foodRevision) {
        val doseAtStart = doseRevision
        val foodAtStart = foodRevision
        reader.refresh(
            isCurrent = {
                doseAtStart == BiohackMutationSignal.generation.value &&
                    foodAtStart == CoreFood.writeRevision
            },
        ) { loadDoseDetailOffMain(context, doseId, day, zone, revision = refreshTick) }
    }

    fun runIo(acknowledged: () -> Unit = {}, block: () -> Unit) {
        scope.launch {
            writer.submit({ withContext(Dispatchers.IO) { block() } }) {
                CoreReaderState.noteDoseJournalChanged()
                refreshTick++
                acknowledged()
            }
        }
    }

    fun deleteDose(id: String, journalOnly: Boolean = false) {
        scope.launch {
            writer.deleteDose(context, id, day.toString(), journalOnly, deleteId) { receipt ->
                CoreReaderState.noteDoseJournalChanged()
                refreshTick++
                onDeleted(receipt)
                sheetMode = null
                showDeleteConfirm = false
                onBack()
            }
        }
    }

    val snapshot = (loadState.state as? DoseDetailState.Content)?.snapshot
    val displayZone = snapshot?.dose?.captureZoneOr(zone)
        ?: (loadState.state as? DoseDetailState.Partial)?.dose?.captureZoneOr(zone)
        ?: zone
    DoseDetailContent(
        state = loadState.state,
        writeState = writeState,
        zone = displayZone,
        pinnedEpochRequest = pinnedEpochRequest,
        onEvent = { event ->
            when (event) {
                DoseDetailEvent.Back -> if (writeState != DoseWriteState.Pending) onBack()
                DoseDetailEvent.Retry -> refreshTick++
                DoseDetailEvent.Edit -> sheetMode = PkSheetMode.LOG_DOSE
                DoseDetailEvent.Override -> sheetMode = PkSheetMode.HALF_LIFE_OVERRIDE
                DoseDetailEvent.AddNote -> {
                    noteId = UUID.randomUUID().toString()
                    showAddNoteSheet = true
                }
                is DoseDetailEvent.PinNote -> pinnedEpochRequest = event.note.recordedAtEpochSec
                is DoseDetailEvent.DeleteNote -> runIo {
                    check(BiohackStoreProvider.get(context).deleteDoseNote(event.id)) { "The note could not be deleted." }
                }
                DoseDetailEvent.RequestDelete -> {
                    deleteId = UUID.randomUUID().toString()
                    showDeleteConfirm = true
                }
                DoseDetailEvent.PinConsumed -> pinnedEpochRequest = null
            }
        },
        onPreviousDoses = onPreviousDoses,
        onOpenWorkout = onOpenWorkout,
        onOpenSleepNight = onOpenSleepNight,
        onOpenRecoveryDetail = onOpenRecoveryDetail,
        onOpenMetricHistory = onOpenMetricHistory,
        onOpenDoseDetail = onOpenDoseDetail,
        onOpenStack = onOpenStack,
        onOpenTrendsOverlay = onOpenTrendsOverlay,
    )

    if (showAddNoteSheet && snapshot != null) {
        DoseAddNoteSheet(
            doseTakenAtEpochSec = snapshot.dose.takenAtEpochSec,
            zone = displayZone,
            writeState = writeState,
            onDismiss = { if (writeState != DoseWriteState.Pending) showAddNoteSheet = false },
            onSave = { mood, intensity, text, recordedAt ->
                val note = DoseSessionNote(
                    id = noteId,
                    doseId = snapshot.dose.id,
                    recordedAtEpochSec = recordedAt,
                    mood = mood,
                    intensity = intensity,
                    text = text.trim(),
                )
                runIo({ showAddNoteSheet = false }) { BiohackStoreProvider.get(context).insertDoseNote(note) }
            },
        )
    }

    val activeSheetMode = sheetMode
    if (activeSheetMode != null && snapshot != null) {
        DoseEditorSheet(
            selectedDate = day,
            zone = zone,
            allCompounds = loadState.allCompounds.ifEmpty { listOf(snapshot.compound) },
            overrides = loadState.overrides,
            scheduledSuggestions = emptyList(),
            initialMode = activeSheetMode,
            initialCompoundId = snapshot.compound.id,
            editingDose = if (activeSheetMode == PkSheetMode.LOG_DOSE) snapshot.dose else null,
            writeState = writeState,
            onDismiss = { if (writeState != DoseWriteState.Pending) sheetMode = null },
            onSaveDose = { updated -> runIo({ sheetMode = null }) { BiohackStoreProvider.get(context).updateDose(updated) } },
            onDeleteDose = { deleteDose(it) },
            onJournalOnly = { deleteDose(snapshot.dose.id, true) },
            onSaveSchedule = { sched -> runIo({ sheetMode = null }) { BiohackStoreProvider.get(context).upsertSchedule(sched) } },
            onSaveCustomCompound = { spec -> runIo({ sheetMode = null }) { BiohackStoreProvider.get(context).upsertCustomCompound(spec) } },
            onSaveOverride = { ov -> runIo({ sheetMode = null }) { BiohackStoreProvider.get(context).upsertCompoundOverride(ov) } },
            onDeleteOverride = { cid -> runIo({ sheetMode = null }) { BiohackStoreProvider.get(context).deleteCompoundOverride(cid) } },
        )
    }

    if (showDeleteConfirm && snapshot != null) {
        DoseDeleteConfirm(
            doseTitle = formatConsumerDoseTitle(snapshot.dose, snapshot.compound, nonBreakingUnit = true),
            isFoodDerived = snapshot.dose.sourceKind == DoseSourceKind.FOOD_LOG_MEASURED ||
                snapshot.dose.sourceKind == DoseSourceKind.FOOD_LOG_ESTIMATED,
            writeState = writeState,
            onDismiss = { if (writeState != DoseWriteState.Pending) showDeleteConfirm = false },
            onConfirmDelete = { deleteDose(snapshot.dose.id) },
            onJournalOnly = { deleteDose(snapshot.dose.id, true) },
        )
    }
}

private suspend fun loadDoseDetailOffMain(
    context: Context,
    doseId: String,
    day: LocalDate,
    zone: ZoneId,
    revision: Int,
): DoseDetailLoadState = withContext(Dispatchers.IO) {
    var authored: DoseEvent? = null
    var savedNotes = emptyList<DoseSessionNote>()
    try {
        val store = BiohackStoreProvider.get(context)
        val dose = store.getDoseById(doseId) ?: return@withContext DoseDetailLoadState(DoseDetailState.Unavailable(doseId))
        authored = dose
        savedNotes = store.getDoseNotes(doseId)
        val loader = PkSnapshotLoader.create(context)
        val detail = loader.loadDoseActivityDetail(doseId = doseId, day = day, zone = zone)
        val catalog = loader.loadCatalogWithOverrides()
        val overrides = store.listCompoundOverrides().associateBy { it.compoundId.lowercase(Locale.US) }

        var sleepHrSeries: List<Pair<Long, Double>> = emptyList()
        var nadirEpoch: Long? = null
        var baseline = PkSevenDayUsualBaseline()
        var overlapNotes: List<PkOverlapNote> = emptyList()
        var withoutOutcomes: List<PkDayBodyOutcome> = emptyList()

        if (detail != null) {
            val sStart = detail.thatNight.sleepStartEpochSec
            val sEnd = detail.thatNight.sleepEndEpochSec
            val doseZone = detail.dose.captureZoneOr(zone)
            val doseDay = Instant.ofEpochSecond(detail.dose.takenAtEpochSec).atZone(doseZone).toLocalDate()
            try {
                overlapNotes = loader.loadSameDayOverlapNotes(
                    targetCompoundId = detail.compound.id,
                    day = doseDay,
                    catalog = catalog,
                    bedtimeEpochSec = sStart,
                    zone = doseZone,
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
                val wakeDate = detail.thatNight.wakeDate ?: DoseNight.wakeDate(detail.dose.takenAtEpochSec, doseZone)
                val lookbackStartDay = doseDay.minusDays(90L)
                val dailyRows = CoreDailyRows.rows(
                    from = lookbackStartDay.toString(),
                    to = maxOf(wakeDate, doseDay).toString(),
                    deviceId = deviceId,
                ).orEmpty()
                val trailingFrom = wakeDate.minusDays(7L).toString()
                val trailingTo = wakeDate.minusDays(1L).toString()
                val trailingRows = dailyRows.filter { it.day in trailingFrom..trailingTo }
                if (trailingRows.isNotEmpty()) {
                    fun usual(pick: (DailyMetric) -> Double?): Double? = GooseBaselines.sevenDayBaseline(
                        trailingRows.mapNotNull { r -> pick(r)?.takeIf(Double::isFinite)?.let { LocalDate.parse(r.day) to it } },
                        wakeDate,
                    )
                    baseline = PkSevenDayUsualBaseline(
                        deepMinutes = usual { it.deepMin },
                        restingHrBpm = usual { it.restingHr?.toDouble() },
                        hrvMs = usual { it.avgHrv },
                        recoveryPct = usual { it.recovery },
                    )
                }
                if (dailyRows.isNotEmpty()) {
                    val carryoverDays = (((detail.compound.halfLifeHours ?: 0.0) * 4.0) / 24.0).toLong().coerceIn(0L, 35L)
                    val doseWindowStart = lookbackStartDay.minusDays(carryoverDays).atStartOfDay(zone).toEpochSecond()
                    val doseWindowEnd = doseDay.atStartOfDay(zone).toEpochSecond() - 1L
                    val lookbackDoses = store.dosesForWindow(doseWindowStart, doseWindowEnd)
                    val metabolicLogs = store.listMetabolicLogs()
                    withoutOutcomes = buildWithoutCompoundOutcomes(
                        compound = detail.compound,
                        catalog = catalog,
                        doseDay = doseDay,
                        isPostMidnightPreSleep = doseDay == wakeDate,
                        dailyRows = dailyRows,
                        doses = lookbackDoses,
                        metabolicLogs = metabolicLogs,
                        zone = zone,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                Unit
            }
        }

        DoseDetailLoadState(
            state = if (detail == null) {
                DoseDetailState.Partial(dose, "Couldn’t load dose activity.", savedNotes)
            } else {
                DoseDetailState.Content(
                    snapshot = detail,
                    revision = revision,
                    stale = false,
                    measuredSleepHrSeries = sleepHrSeries,
                    rhrNadirEpochSec = nadirEpoch,
                    sevenDayBaseline = baseline,
                    overlapNotes = overlapNotes,
                    withoutOutcomes = withoutOutcomes,
                )
            },
            allCompounds = catalog,
            overrides = overrides,
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        DoseDetailLoadState(
            authored?.let { DoseDetailState.Partial(it, "Couldn’t load dose activity.", savedNotes) }
                ?: DoseDetailState.Failed,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DoseAddNoteSheet(
    writeState: DoseWriteState,
    doseTakenAtEpochSec: Long,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onSave: (mood: DoseNoteMood?, intensity: Int?, text: String, recordedAtEpochSec: Long) -> Unit,
) {
    val dates = BindModelClock()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val nowSec = rememberSaveable { Instant.now().epochSecond }
    val defaultOffsetSec = remember(doseTakenAtEpochSec, nowSec) {
        if (nowSec - doseTakenAtEpochSec in 0L..(12L * 3_600L)) nowSec else doseTakenAtEpochSec + 3_600L
    }
    var selectedEpoch by rememberSaveable(defaultOffsetSec) { mutableStateOf(defaultOffsetSec) }
    var selectedMood by rememberSaveable { mutableStateOf<DoseNoteMood?>(null) }
    var selectedIntensity by rememberSaveable { mutableStateOf<Int?>(null) }
    var noteText by rememberSaveable { mutableStateOf("") }

    val offsets = remember(doseTakenAtEpochSec, nowSec) {
        listOf(
            (nowSec to "Now"),
            ((doseTakenAtEpochSec + 1_800L) to "+30m"),
            ((doseTakenAtEpochSec + 3_600L) to "+1h"),
            ((doseTakenAtEpochSec + 7_200L) to "+2h"),
        )
    }

    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        title = "Add session note",
        subtitle = dates.time(selectedEpoch, zone),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            GooseUnderlineTabs(items = offsets, selected = selectedEpoch, onSelect = { selectedEpoch = it })
            GooseUnderlineTabs(
                items = listOf<Pair<DoseNoteMood?, String>>(null to "No mood") + DoseNoteMood.entries.map { it to it.label },
                selected = selectedMood,
                onSelect = { selectedMood = it },
            )
            GooseSectionLabel("Intensity")
            GooseUnderlineTabs(
                items = listOf<Pair<Int?, String>>(null to "None") + (1..5).map { it to "$it" },
                selected = selectedIntensity,
                onSelect = { selectedIntensity = it },
            )
            GooseTextField(
                value = noteText,
                onValueChange = { noteText = it.take(180) },
                placeholder = "Subjective note (optional)",
                modifier = Modifier.fillMaxWidth(),
            )
            DoseWriteStatus(writeState)
            GoosePrimaryButton(
                text = "Save note",
                enabled = writeState != DoseWriteState.Pending && (selectedMood != null || selectedIntensity != null || noteText.isNotBlank()),
                onClick = { onSave(selectedMood, selectedIntensity, noteText, selectedEpoch) },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(GooseSpacing.S8))
        }
    }
}

@Composable
private fun DoseDeleteConfirm(
    writeState: DoseWriteState,
    onJournalOnly: () -> Unit,
    doseTitle: String,
    isFoodDerived: Boolean,
    onDismiss: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val bodyText = if (isFoodDerived) {
        "Removes $doseTitle from ${GooseGlossary.DOSES} only. Your Food & Energy log entry stays unchanged."
    } else {
        "Delete $doseTitle and any attached session notes?"
    }
    GooseConfirmDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete dose", style = GooseType.CardTitle) },
        text = {
            Column {
                Text(bodyText, style = GooseType.Body)
                DoseWriteStatus(writeState, onJournalOnly)
            }
        },
        confirmButton = {
            if (writeState != DoseWriteState.Pending) {
                GooseTextDoor("Delete", onClick = onConfirmDelete)
            }
        },
        dismissButton = { GooseTextDoor("Cancel", onClick = onDismiss) },
    )
}

/**
 * Builds clean baseline nights from 90-day [CoreDailyRows] lookback, excluding every day where
 * [compound] was taken or still active and every day carrying major confounders (metabolic tags,
 * >=10 g alcohol, fever, or spike strain).
 */
internal fun buildWithoutCompoundOutcomes(
    compound: PkCompoundSpec,
    catalog: List<PkCompoundSpec>,
    doseDay: LocalDate,
    isPostMidnightPreSleep: Boolean,
    dailyRows: List<DailyMetric>,
    doses: List<DoseEvent>,
    metabolicLogs: List<MetabolicDayLog>,
    zone: ZoneId,
    lookbackDays: Long = 90L,
): List<PkDayBodyOutcome> {
    if (dailyRows.isEmpty()) return emptyList()
    val lookbackStart = doseDay.minusDays(lookbackDays)
    val targetId = resolveCanonicalPkCompoundId(compound.id, catalog) ?: compound.id
    val rowsByIso = dailyRows.associateBy { it.day }
    val metabolicByIso = metabolicLogs.associateBy { it.date }
    val strains = dailyRows.mapNotNull { it.strain?.takeIf(Double::isFinite) }.sorted()
    val medianStrain = strains.getOrNull(strains.size / 2)
    val highStrainThreshold = if (medianStrain != null) maxOf(16.0, medianStrain * 1.4) else 16.0

    val excludedDoseDays = HashSet<String>()
    for (ev in doses) {
        val cid = resolveCanonicalPkCompoundId(ev.compoundId, catalog) ?: ev.compoundId
        val evZone = ev.captureZoneOr(zone)
        val evDate = Instant.ofEpochSecond(ev.takenAtEpochSec).atZone(evZone).toLocalDate()
        if (cid.equals(targetId, ignoreCase = true)) {
            excludedDoseDays.add(evDate.toString())
            val effectiveHalfLife = (ev.overrideHalfLifeHours ?: compound.halfLifeHours)?.takeIf { it.isFinite() && it > 12.0 }
            if (effectiveHalfLife != null) {
                val activeEndSec = ev.takenAtEpochSec + (effectiveHalfLife * 4.0 * 3_600.0).toLong().coerceAtMost(35L * 86_400L)
                var d = evDate.plusDays(1L)
                while (d.isBefore(doseDay) && d.atTime(22, 0).atZone(evZone).toEpochSecond() <= activeEndSec) {
                    excludedDoseDays.add(d.toString())
                    d = d.plusDays(1L)
                }
            }
        } else if (!targetId.equals(PkCompoundCatalog.ETHANOL.id, ignoreCase = true) &&
            cid.equals(PkCompoundCatalog.ETHANOL.id, ignoreCase = true)
        ) {
            val alcoholGrams = ev.toPkDoseInput().quantity.toCanonical()
            if (alcoholGrams >= 10.0) {
                excludedDoseDays.add(evDate.toString())
            }
        }
    }

    val out = ArrayList<PkDayBodyOutcome>()
    var cursor = lookbackStart
    while (cursor.isBefore(doseDay)) {
        val dayIso = cursor.toString()
        val dayRow = rowsByIso[dayIso]
        val hasMetabolicConfounder = metabolicByIso[dayIso]?.confounders?.isNotEmpty() == true
        val hasHighStrain = dayRow?.strain?.let { it.isFinite() && it >= highStrainThreshold } == true
        val hasFever = dayRow?.skinTempDevC?.let { it.isFinite() && it >= 0.8 } == true
        if (dayIso !in excludedDoseDays && !hasMetabolicConfounder && !hasHighStrain && !hasFever) {
            val nightIso = if (isPostMidnightPreSleep) dayIso else cursor.plusDays(1L).toString()
            val nightRow = rowsByIso[nightIso]
            if (nightRow != null && (nightRow.avgHrv != null || nightRow.restingHr != null || nightRow.deepMin != null)) {
                out.add(
                    PkDayBodyOutcome(
                        dayIso = dayIso,
                        sleepPerfPct = null,
                        asleepMinutes = nightRow.totalSleepMin,
                        deepMinutes = nightRow.deepMin,
                        remMinutes = nightRow.remMin,
                        restingHrBpm = nightRow.restingHr?.toDouble(),
                        hrvMs = nightRow.avgHrv,
                        recoveryPct = nightRow.recovery,
                        dayStrain = dayRow?.strain,
                    ),
                )
            }
        }
        cursor = cursor.plusDays(1L)
    }
    return out
}
