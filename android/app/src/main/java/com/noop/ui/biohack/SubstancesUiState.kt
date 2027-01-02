package com.noop.ui.biohack

import com.noop.domain.formatDayLabel

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.DoseEvent
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.ui.presenter.MissedDose
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale
import org.json.JSONObject

internal data class PkSheetRequest(
    val mode: PkSheetMode = PkSheetMode.LOG_DOSE,
    val compoundId: String? = null,
    val editingDose: DoseEvent? = null,
    val supplyTab: PkReconstitutionSheetTab? = null,
    val scheduleId: String? = null,
    val missed: MissedDose? = null,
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
                req.scheduleId?.let { put("scheduleId", it) }
                req.missed?.let { dose ->
                    put("missed", JSONObject().apply {
                        put("slot", Json.encodeToString(CoreBiohack.DaySlotWire.serializer(), dose.slot))
                        put("spec", BiohackJsonCodec.encodeCustomCompound(dose.spec))
                        put("route", dose.route.name)
                        put("formulation", dose.formulation.name)
                        put("zone", dose.zoneId)
                        put("generation", dose.generation)
                    })
                }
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
                    scheduleId = o.optString("scheduleId", "").ifEmpty { null },
                    missed = if (!o.has("missed")) null else o.getJSONObject("missed").let {
                        MissedDose(
                            Json.decodeFromString(CoreBiohack.DaySlotWire.serializer(), it.getString("slot")),
                            BiohackJsonCodec.decodeCustomCompound(it.getString("spec")),
                            Route.valueOf(it.getString("route")), Formulation.valueOf(it.getString("formulation")),
                            it.getString("zone"), it.getLong("generation"),
                        )
                    },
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

internal fun formatPkDayHeading(day: LocalDate): String = formatDayLabel(day)

internal fun pkPageTitle(tab: GoosePkTab): String = when (tab) {
    GoosePkTab.BODY_LOAD_24H -> "Substances"
    GoosePkTab.MG_OVERLAY_30_90 -> "30–90 days"
    GoosePkTab.CALENDAR -> "Calendar"
    GoosePkTab.LEDGER_SCHEDULES -> "Library"
}

internal fun pkPageSubtitle(tab: GoosePkTab, day: LocalDate): String = when (tab) {
    GoosePkTab.BODY_LOAD_24H -> formatPkDayHeading(day)
    GoosePkTab.MG_OVERLAY_30_90 -> "Level against your nights to ${formatPkDayHeading(day)}"
    GoosePkTab.CALENDAR -> "Entries by day"
    GoosePkTab.LEDGER_SCHEDULES -> "Compounds, schedules and supply"
}

internal data class PkCarriedEntry(
    val dose: DoseEvent,
    val name: String,
    val amount: String,
    val subtitle: String,
    val shotDay: LocalDate,
)

internal fun pkDoseAmountText(dose: DoseEvent): String =
    dose.unreadable?.let { com.noop.biohack.DOSE_CANNOT_BE_READ } ?: dose.journalQuantity?.toString()
        ?: com.noop.biohack.format.GooseFormatter.amount(dose.doseAmount.takeUnless { dose.doseUnknown }, dose.doseUnit).text

internal fun pkLowestHrRowText(snapshot: Pk24hSnapshot): String? {
    val hrSummary = snapshot.nocturnalNadir
    val hours = hrSummary.rhrNadirOffsetHours ?: return null
    val timingWord = if (hrSummary.nadirDelayed == true) "late" else "early"
    return "${String.format(Locale.US, "%.1f", hours)}h after onset · $timingWord"
}

internal suspend fun loadSubstancesOverlay(
    context: Context,
    compoundId: String,
    anchorDay: LocalDate,
    windowDays: Int = 30,
    includeForecast: Boolean = true,
    zone: ZoneId = ZoneId.systemDefault(),
): com.noop.data.JournalStore.DosesOverlayData {
    val query = com.noop.corebridge.ExposureQuery(anchorDay, zone, windowDays, compoundId)
    return requireNotNull(com.noop.corebridge.TrendsAdapter.levelsAgainstMeasurements<com.noop.data.JournalStore.DosesOverlayData>(
        query,
        identity = { data ->
            data.overlay?.let { overlay ->
                com.noop.corebridge.ExposureQuery(LocalDate.parse(overlay.windowEndDayIso), zone,
                    overlay.windowDays, overlay.compound.id)
            } ?: query
        },
    ) {
        com.noop.ui.presenter.JournalPresenter.loadDosesOverlay(
            context = context, compoundId = compoundId, endDay = anchorDay,
            windowDays = windowDays, includeForecast = includeForecast, zone = zone,
        )
    })
}
