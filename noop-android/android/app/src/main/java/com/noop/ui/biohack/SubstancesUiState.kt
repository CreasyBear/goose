package com.noop.ui.biohack

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import com.noop.BuildConfig
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.DoseEvent
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.PkPreset
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkOverlapNote
import com.noop.biohack.pk.PkOverlapNotes
import com.noop.ui.today.GooseUnifiedDayProfileMath
import com.noop.ui.formatDayLabel
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class PkSheetRequest(
    val mode: PkSheetMode = PkSheetMode.LOG_DOSE,
    val compoundId: String? = null,
    val editingDose: DoseEvent? = null,
    val supplyTab: PkReconstitutionSheetTab? = null,
) {
    companion object {
        val Saver: Saver<PkSheetRequest?, String> = Saver(
            save = { encode(it) },
            restore = { decode(it) },
        )

        fun encode(req: PkSheetRequest?): String {
            if (req == null) return ""
            return JSONObject().apply {
                put("mode", req.mode.name)
                req.compoundId?.let { put("compoundId", it) }
                req.supplyTab?.let { put("supplyTab", it.name) }
                req.editingDose?.let { put("editingDose", BiohackJsonCodec.encodeDose(it)) }
            }.toString()
        }

        fun decode(raw: String): PkSheetRequest? {
            if (raw.isBlank()) return null
            return try {
                val o = JSONObject(raw)
                val mode = PkSheetMode.entries.firstOrNull { it.name == o.optString("mode") }
                    ?: PkSheetMode.LOG_DOSE
                val supplyTab = o.optString("supplyTab", "").ifEmpty { null }?.let { tabName ->
                    PkReconstitutionSheetTab.entries.firstOrNull { it.name == tabName }
                }
                val editingDose = o.optString("editingDose", "").ifEmpty { null }?.let { doseJson ->
                    BiohackJsonCodec.decodeDose(doseJson)
                }
                PkSheetRequest(
                    mode = mode,
                    compoundId = o.optString("compoundId", "").ifEmpty { null },
                    editingDose = editingDose,
                    supplyTab = supplyTab,
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

internal data class PkLedgerDerivedState(
    val invByCompoundId: Map<String, PkInventoryItem>,
    val clinicalCompounds: List<PkCompoundSpec>,
    val doseWikiCompounds: List<PkCompoundSpec>,
    val showDoseWikiRows: Boolean,
    val filteredDoseWiki: List<PkCompoundSpec>,
)

internal fun buildPkLedgerDerivedState(
    allCompounds: List<PkCompoundSpec>,
    inventory: List<PkInventoryItem>,
    doseWikiExpanded: Boolean,
    doseWikiQuery: String,
): PkLedgerDerivedState {
    val invMap = inventory.associateBy { it.compoundId.lowercase(Locale.US) }
    val (clinical, doseWiki) = splitLedgerCompounds(allCompounds)
    val showRows = doseWikiExpanded || doseWikiQuery.isNotBlank()
    val filtered = if (showRows) {
        if (doseWikiQuery.isBlank()) {
            doseWiki
        } else {
            filterCompoundsForPicker(
                allCompounds = doseWiki,
                query = doseWikiQuery,
                maxResults = doseWiki.size,
            )
        }
    } else {
        emptyList()
    }
    return PkLedgerDerivedState(
        invByCompoundId = invMap,
        clinicalCompounds = clinical,
        doseWikiCompounds = doseWiki,
        showDoseWikiRows = showRows,
        filteredDoseWiki = filtered,
    )
}

internal suspend fun executePkStoreMutation(
    mutateOffMain: suspend () -> Unit,
    notifyCoreDataChanged: () -> Unit,
    bumpRefreshTick: () -> Unit,
) {
    var succeeded = false
    try {
        mutateOffMain()
        succeeded = true
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        succeeded = false
    }
    if (succeeded) {
        notifyCoreDataChanged()
    }
    bumpRefreshTick()
}

internal data class PkCalendarNavState(
    val month: YearMonth,
    val selectedDay: LocalDate,
    val filterIds: Set<String>? = null,
)

private val calendarVisitSaver = listSaver<PkCalendarNavState, Any>(
    save = { visit ->
        listOf(visit.month.year, visit.month.monthValue, visit.selectedDay.toEpochDay(), visit.filterIds != null) +
            visit.filterIds.orEmpty().sorted()
    },
    restore = { values ->
        PkCalendarNavState(
            YearMonth.of(values[0] as Int, values[1] as Int),
            LocalDate.ofEpochDay(values[2] as Long),
            if (values[3] as Boolean) values.drop(4).map { it as String }.toSet() else null,
        )
    },
)

@Composable
internal fun rememberPkCalendarNavState(day: LocalDate) = rememberSaveable(day, stateSaver = calendarVisitSaver) {
    mutableStateOf(PkCalendarNavState(YearMonth.from(day), day))
}

internal data class SubstancesUiState(
    val loading: Boolean = true,
    val snapshot24h: Pk24hSnapshot? = null,
    val waterfall: PkVerticalWaterfallModel? = null,
    val linkedBiomarkers: Map<String, BiomarkerReading> = emptyMap(),
    val allDoses: List<DoseEvent> = emptyList(),
    val presets: List<PkPreset> = emptyList(),
    val inventory: List<PkInventoryItem> = emptyList(),
    val overlapNotes: List<PkOverlapNote> = emptyList(),
)

internal suspend fun loadSubstancesStateOffMain(
    context: Context,
    selectedDate: LocalDate,
    zone: ZoneId,
): SubstancesUiState = withContext(Dispatchers.IO) {
    try {
        val store = BiohackStoreProvider.get(context)
        if (BuildConfig.ENABLE_DEMO) {
            BiohackStoreProvider.seedSyntheticDemoIfEmpty(store, selectedDate)
        }
        val loader = PkSnapshotLoader.create(context)
        val snap = loader.load24hSnapshot(day = selectedDate, zone = zone)
        val panels = store.listBiomarkerPanels()
        val linked = linkedMapOf<String, BiomarkerReading>()
        for (spec in snap.allCompounds) {
            val key = (spec.model as? KineticModel.TissueStore)?.linkedBiomarkerKey ?: continue
            val targetNorm = key.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
            val reading = panels
                .flatMap { it.readings }
                .filter { r ->
                    val kNorm = r.markerKey.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
                    val nNorm = r.displayName.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
                    kNorm == targetNorm || nNorm == targetNorm || nNorm.contains(targetNorm)
                }
                .maxByOrNull { it.date }
            if (reading != null) linked[spec.id] = reading
        }
        val selectedMonth = YearMonth.from(selectedDate)
        val windowStartDate = minOf(selectedDate.minusDays(180L), selectedMonth.atDay(1).minusDays(7L))
        val windowEndDate = maxOf(selectedDate.plusDays(1L), selectedMonth.atEndOfMonth().plusDays(1L))
        val windowStartSec = windowStartDate.atStartOfDay(zone).toEpochSecond()
        val windowEndSec = windowEndDate.plusDays(1L).atStartOfDay(zone).toEpochSecond() - 1L
        val allDoses = store.dosesForWindow(windowStartSec, windowEndSec)
        val presets = store.listPresets()
        val inventory = store.listInventory()
        val overlapNotes = PkOverlapNotes.findOverlapsFromCurves(
            doses = snap.lookbackDoses,
            curvesByCompoundId = snap.curvesByCompoundId,
            catalog = snap.allCompounds,
            bedtimeEpochSec = snap.nocturnalNadir.sleepStartEpochSec,
        )
        SubstancesUiState(
            loading = false,
            snapshot24h = snap,
            waterfall = GoosePkVerticalWaterfallMath.buildDayModel(snap, zone, Instant.now().epochSecond),
            linkedBiomarkers = linked,
            allDoses = allDoses,
            presets = presets,
            inventory = inventory,
            overlapNotes = overlapNotes,
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        SubstancesUiState(loading = false)
    }
}

internal suspend fun loadOverlayOffMain(
    context: Context,
    compoundId: String,
    endDay: LocalDate,
    windowDays: Int,
    includeForecast: Boolean = true,
    zone: ZoneId,
): Pair<PkOverlaySnapshot?, Map<String, Set<String>>> = withContext(Dispatchers.IO) {
    try {
        val loader = PkSnapshotLoader.create(context)
        val snap = loader.loadBiometricOverlay(
            compoundId = compoundId,
            endDay = endDay,
            windowDays = windowDays,
            includeForecast = includeForecast,
            zone = zone,
        )
        val markers = loader.loadMultiWeekStepMarkers(
            windowDays = windowDays,
            endDay = endDay,
            compoundIdFilter = compoundId,
            zone = zone,
        )
        snap to markers.dayContextTagsByIso
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        null to emptyMap()
    }
}

internal fun pickDefaultOverlayCompoundId(
    snap: Pk24hSnapshot,
    allDoses: List<DoseEvent>,
    currentId: String,
): String {
    val loggedCompounds = selectLoggedOverlayCompounds(snap.allCompounds, allDoses)
    if (loggedCompounds.isEmpty()) return ""
    val loggedIds = loggedCompounds.map { it.id }.toSet()
    val activeScheduledGlp1 = snap.activeSchedules.firstOrNull { sched ->
        sched.compoundId in loggedIds &&
            snap.allCompounds.firstOrNull { it.id == sched.compoundId }?.category == PkCompoundCategory.GLP1_INCRETIN
    }?.compoundId
    if (activeScheduledGlp1 != null) return activeScheduledGlp1
    if (currentId in loggedIds) return currentId
    return loggedCompounds.first().id
}

internal fun encodePkPageTrailEntry(tab: GoosePkTab, day: LocalDate): String = "${tab.name}@${day.toEpochDay()}"

internal fun decodePkPageTrailEntry(raw: String): Pair<GoosePkTab, LocalDate>? {
    val tab = GoosePkTab.entries.firstOrNull { it.name == raw.substringBefore('@') } ?: return null
    val day = raw.substringAfter('@', "").toLongOrNull()?.let(LocalDate::ofEpochDay) ?: return null
    return tab to day
}

internal fun formatPkDayHeading(day: LocalDate): String = formatDayLabel(day, today = day)

internal fun pkPageTitle(tab: GoosePkTab): String = when (tab) {
    GoosePkTab.BODY_LOAD_24H -> "Substances"
    GoosePkTab.MG_OVERLAY_30_90 -> "30–90 days"
    GoosePkTab.CALENDAR -> "Calendar"
    GoosePkTab.LEDGER_SCHEDULES -> "Library"
}

internal fun pkPageSubtitle(tab: GoosePkTab, day: LocalDate): String = when (tab) {
    GoosePkTab.BODY_LOAD_24H -> formatDayLabel(day)
    GoosePkTab.MG_OVERLAY_30_90 -> "Level against your nights to ${formatPkDayHeading(day)}"
    GoosePkTab.CALENDAR -> "Entries by day"
    GoosePkTab.LEDGER_SCHEDULES -> "Compounds, schedules and supply"
}

internal fun pkWaterfallFootnote(disclaimer: String?, hasUnrecordedAmount: Boolean): String = buildList {
    add("Estimates · each curve as a share of its own peak")
    disclaimer?.takeIf { it.isNotBlank() }?.let(::add)
    if (hasUnrecordedAmount) add("an entry without an amount is not in the totals")
}.joinToString(" · ")

internal data class PkCarriedEntry(
    val dose: DoseEvent,
    val name: String,
    val amount: String,
    val subtitle: String,
    val shotDay: LocalDate,
)

internal fun pkDoseAmountText(dose: DoseEvent): String =
    dose.journalQuantity?.toString()
        ?: if (dose.doseUnknown) "unrecorded" else DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()

internal fun buildPkCarriedEntries(
    snapshot: Pk24hSnapshot,
    lanes: List<PkWaterfallLaneModel>,
    zone: ZoneId,
): List<PkCarriedEntry> {
    fun canonical(dose: DoseEvent) = resolveCanonicalPkCompoundId(dose.compoundId, snapshot.allCompounds)
    return lanes.mapNotNull { lane ->
        if (snapshot.todayDoses.any { canonical(it) == lane.compoundId }) return@mapNotNull null
        val dose = snapshot.lookbackDoses.filter { canonical(it) == lane.compoundId }
            .maxByOrNull { it.takenAtEpochSec } ?: return@mapNotNull null
        val shotDay = Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).toLocalDate()
        val spec = snapshot.allCompounds.firstOrNull { it.id == lane.compoundId }
        val cycleDays = snapshot.activeSchedules.firstOrNull { it.compoundId == lane.compoundId }
            ?.steps?.firstOrNull()?.let { (it.intervalHours / 24.0).roundToInt() }?.takeIf { it > 1 }
            ?: 7.takeIf { GooseUnifiedDayProfileMath.isWeeklyDepotSpec(spec) }
        val dayN = ChronoUnit.DAYS.between(shotDay, snapshot.day)
        val shotHm = formatEpochHm(dose.takenAtEpochSec, zone)
        val subtitle = buildString {
            append(if (cycleDays != null) "carried · shot " else "carried · taken ")
            append("${formatDayLabel(shotDay)} $shotHm")
            if (cycleDays != null) append(" · day $dayN of $cycleDays")
        }
        PkCarriedEntry(dose, lane.compoundName, pkDoseAmountText(dose), subtitle, shotDay)
    }
}

internal fun pkLowestHrRowText(snapshot: Pk24hSnapshot): String? {
    val hrSummary = snapshot.nocturnalNadir
    val hours = hrSummary.rhrNadirOffsetHours ?: return null
    val timingWord = if (hrSummary.nadirDelayed == true) "late" else "early"
    return "${String.format(Locale.US, "%.1f", hours)}h after onset · $timingWord"
}
