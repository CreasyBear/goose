package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkOverlapNote
import com.noop.biohack.pk.PkOverlapNotes
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.core.CoreReaderState
import com.noop.ui.HapticPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

private val PK_TABS: List<Pair<GoosePkTab, String>> =
    GoosePkTab.entries.map { it to it.label }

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

private data class PkCalendarNavState(
    val month: YearMonth,
    val selectedDay: LocalDate,
    val filterIds: Set<String>? = null,
)

private data class PkScreenUiState(
    val loading: Boolean = true,
    val snapshot24h: Pk24hSnapshot? = null,
    val waterfall: PkVerticalWaterfallModel? = null,
    val linkedBiomarkers: Map<String, BiomarkerReading> = emptyMap(),
    val allDoses: List<DoseEvent> = emptyList(),
    val presets: List<PkPreset> = emptyList(),
    val inventory: List<PkInventoryItem> = emptyList(),
    val overlapNotes: List<PkOverlapNote> = emptyList(),
)

/**
 * Layer B Braun / Leica Pharmacokinetics & MG Biometric Coupling instrument screen (`GooseRoute.BodyLoadPk`).
 *
 * Strictly executes all `BiohackStore` and `Core*` reads/writes off the main thread on `Dispatchers.IO`
 * via [PkSnapshotLoader], virtualizes all lists in [LazyColumn] with index-tie-broken keys, and uses
 * only `GooseTheme.tokens` and `GooseType.*` tokens.
 */
@Composable
fun GoosePkScreen(
    selectedDate: LocalDate,
    initialTab: GoosePkTab = GoosePkTab.BODY_LOAD_24H,
    initialCompoundId: String? = null,
    onBack: () -> Unit,
    onOpenBiomarkers: (() -> Unit)? = null,
    onOpenDoseDetail: ((doseId: String, epochDay: Long) -> Unit)? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val zone = remember { ZoneId.systemDefault() }
    val listState = rememberLazyListState()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()

    var activeTab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    var activeDate by rememberSaveable(selectedDate) { mutableStateOf(selectedDate) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var uiState by remember(activeDate) { mutableStateOf(PkScreenUiState()) }

    val moveHolder = remember(activeDate) { PkWaterfallInteractionHolder() }
    var selected24hCompounds by remember(activeDate) { mutableStateOf<Set<String>>(emptySet()) }
    var calendarState by remember(selectedDate) {
        mutableStateOf(PkCalendarNavState(month = YearMonth.from(selectedDate), selectedDay = selectedDate))
    }
    var calendarWindowDoses by remember(activeDate, refreshTick, coreRevision) { mutableStateOf<List<DoseEvent>?>(null) }
    var overlayWindow by rememberSaveable { mutableStateOf(PkOverlayWindow.D30) }
    var overlayMetric by rememberSaveable { mutableStateOf(PkBiometricMetric.RHR) }
    var showForecast by rememberSaveable { mutableStateOf(true) }
    var overlayCompoundId by rememberSaveable(initialCompoundId) {
        mutableStateOf(initialCompoundId?.takeIf { it.isNotBlank() }.orEmpty())
    }
    var overlayCompoundManuallySelected by rememberSaveable(initialCompoundId) {
        mutableStateOf(!initialCompoundId.isNullOrBlank())
    }
    var overlaySnapshot by remember { mutableStateOf<PkOverlaySnapshot?>(null) }
    var overlayDayContextTags by remember { mutableStateOf<Map<String, Set<String>>>(emptyMap()) }

    var sheetRequest by rememberSaveable(stateSaver = PkSheetRequest.Saver) { mutableStateOf<PkSheetRequest?>(null) }
    var pendingUndoReceipt by remember(activeDate) { mutableStateOf<UndoableCommitReceipt?>(null) }
    var doseConfirmationBanner by remember(activeDate) { mutableStateOf<String?>(null) }
    var doseWikiExpanded by rememberSaveable { mutableStateOf(false) }
    var doseWikiQuery by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(doseConfirmationBanner) {
        if (doseConfirmationBanner != null) {
            delay(2500L)
            doseConfirmationBanner = null
        }
    }

    LaunchedEffect(activeDate, refreshTick, coreRevision) {
        val loaded = loadPkScreenStateOffMain(context, activeDate, zone)
        uiState = loaded
        val snap = loaded.snapshot24h
        if (snap != null) {
            val logged = selectLoggedOverlayCompounds(snap.allCompounds, loaded.allDoses)
            val currentValid = overlayCompoundId.isNotBlank() &&
                logged.any { it.id.equals(overlayCompoundId, ignoreCase = true) }
            if (!overlayCompoundManuallySelected || !currentValid) {
                val defaultId = pickDefaultOverlayCompoundId(snap, loaded.allDoses, overlayCompoundId)
                if (defaultId != overlayCompoundId) {
                    overlayCompoundId = defaultId
                }
            }
        }
    }

    LaunchedEffect(activeTab, calendarState.month, activeDate, refreshTick, coreRevision) {
        if (activeTab != GoosePkTab.CALENDAR || calendarState.month == YearMonth.from(activeDate)) {
            calendarWindowDoses = null
            return@LaunchedEffect
        }
        calendarWindowDoses = withContext(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(context)
            val calStartSec = calendarState.month.atDay(1).minusDays(7L).atStartOfDay(zone).toEpochSecond()
            val calEndSec = calendarState.month.atEndOfMonth().plusDays(2L).atStartOfDay(zone).toEpochSecond() - 1L
            store.dosesForWindow(calStartSec, calEndSec)
        }
    }

    LaunchedEffect(activeTab, activeDate, overlayCompoundId, overlayWindow, refreshTick, coreRevision) {
        if (activeTab != GoosePkTab.MG_OVERLAY_30_90 || overlayCompoundId.isBlank()) {
            if (overlayCompoundId.isBlank()) {
                overlaySnapshot = null
                overlayDayContextTags = emptyMap()
            }
            return@LaunchedEffect
        }
        val (snap, tagsByIso) = loadOverlayOffMain(
            context = context,
            compoundId = overlayCompoundId,
            endDay = activeDate,
            windowDays = overlayWindow.days,
            includeForecast = true,
            zone = zone,
        )
        overlaySnapshot = snap
        overlayDayContextTags = tagsByIso
    }

    fun runStoreMutation(block: () -> Unit) {
        scope.launch {
            executePkStoreMutation(
                mutateOffMain = { withContext(Dispatchers.IO) { block() } },
                notifyCoreDataChanged = { CoreReaderState.noteDataChanged() },
                bumpRefreshTick = { refreshTick++ },
            )
        }
    }

    val snap24h = uiState.snapshot24h
    val loggedCompoundIds = remember(snap24h?.allCompounds, uiState.allDoses) {
        resolveLoggedCompoundIds(uiState.allDoses, snap24h?.allCompounds ?: PkCompoundCatalog.ALL)
    }
    val chart24hModel = remember(snap24h, selected24hCompounds, zone) {
        snap24h?.let { buildPk24hChartModel(it, selected24hCompounds, zone) }
    }
    val honestyCards = remember(snap24h, uiState.linkedBiomarkers, loggedCompoundIds, zone) {
        if (snap24h != null) {
            buildPkHonestyCards(
                allCompounds = snap24h.allCompounds,
                curvesByCompoundId = snap24h.curvesByCompoundId,
                todayDoses = snap24h.todayDoses,
                linkedBiomarkersByCompoundId = uiState.linkedBiomarkers,
                zone = zone,
                loggedCompoundIds = loggedCompoundIds,
            )
        } else {
            emptyList()
        }
    }
    val scheduledSuggestions = remember(snap24h) {
        if (snap24h == null) {
            emptyList()
        } else {
            val nowSec = Instant.now().epochSecond
            val specsById = snap24h.allCompounds.associateBy { it.id }
            snap24h.activeSchedules.mapNotNull { sched ->
                val name = specsById[sched.compoundId]?.name ?: sched.compoundId
                resolveNextScheduledDose(sched, name, snap24h.lookbackDoses, nowSec)
            }
        }
    }
    val overlayCompounds = remember(snap24h?.allCompounds, uiState.allDoses) {
        selectLoggedOverlayCompounds(snap24h?.allCompounds ?: PkCompoundCatalog.ALL, uiState.allDoses)
    }
    val lowSupplyItems = remember(uiState.inventory) {
        uiState.inventory.filter { it.isLowSupply }
    }
    val sortedTodayDoses = remember(snap24h?.todayDoses) {
        snap24h?.todayDoses?.sortedByDescending { it.takenAtEpochSec }.orEmpty()
    }
    val ledgerDerived = remember(snap24h?.allCompounds, uiState.inventory, doseWikiExpanded, doseWikiQuery) {
        buildPkLedgerDerivedState(
            allCompounds = snap24h?.allCompounds ?: PkCompoundCatalog.ALL,
            inventory = uiState.inventory,
            doseWikiExpanded = doseWikiExpanded,
            doseWikiQuery = doseWikiQuery,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceCanvas)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Body Load & Accumulation",
            subtitle = "$activeDate · PHARMACOKINETICS",
            onBack = onBack,
            instrumentMode = true,
            trailing = {
                IconButton(onClick = { sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE) }) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "Log Dose",
                        tint = tokens.contentPrimary,
                        modifier = Modifier.size(22.dp),
                    )
                }
            },
        )

        GooseUnderlineTabs(
            items = PK_TABS,
            selected = activeTab,
            onSelect = { activeTab = it },
            backgroundColor = tokens.surfaceInstrument,
        )

        doseConfirmationBanner?.let { msg ->
            PkLoggedConfirmationStrip(message = msg)
        }

        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(bottom = 36.dp),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when (activeTab) {
                GoosePkTab.BODY_LOAD_24H -> {
                    item(key = "pk_24h_chart", contentType = "pk_24h_chart") {
                        PkBodyLoadWaterfallItem(
                            loading = uiState.loading,
                            model = uiState.waterfall,
                            snapshot = snap24h,
                            selectedIds = selected24hCompounds,
                            onToggle = { cid ->
                                selected24hCompounds = when {
                                    cid == null -> emptySet()
                                    cid in selected24hCompounds -> selected24hCompounds - cid
                                    else -> selected24hCompounds + cid
                                }
                            },
                            holder = moveHolder,
                            zone = zone,
                        )
                    }

                    if (uiState.overlapNotes.isNotEmpty()) {
                        item(key = "pk_24h_overlap_notes", contentType = "pk_overlap_notes") {
                            GoosePkOverlapNotesStrip(
                                notes = uiState.overlapNotes,
                                zone = zone,
                            )
                        }
                    }

                    if (lowSupplyItems.isNotEmpty()) {
                        item(key = "pk_low_supply_strip", contentType = "pk_low_supply") {
                            PkLowSupplyAlertStrip(
                                items = lowSupplyItems,
                                allCompounds = snap24h?.allCompounds ?: PkCompoundCatalog.ALL,
                                onOpenSupply = { cid ->
                                    sheetRequest = PkSheetRequest(
                                        mode = PkSheetMode.LOG_DOSE,
                                        compoundId = cid,
                                        supplyTab = PkReconstitutionSheetTab.SUPPLY,
                                    )
                                },
                            )
                        }
                    }

                    if (scheduledSuggestions.isNotEmpty() && snap24h != null) {
                        item(key = "pk_24h_sched_banner", contentType = "pk_sched_banner") {
                            PkQuickScheduledStrip(
                                suggestions = scheduledSuggestions,
                                onConfirmScheduled = { sug ->
                                    val spec = snap24h.allCompounds.firstOrNull { it.id == sug.compoundId } ?: return@PkQuickScheduledStrip
                                    val now = resolveDefaultCaptureEpochSec(activeDate, Instant.now(), zone)
                                    val slotKey = "sched:${sug.scheduleId}:$activeDate"
                                    val staged = StagedIntakeItem.Dose(
                                        key = "dose:$slotKey",
                                        compoundSpec = spec,
                                        label = formatPkChipLabel(spec),
                                        quantity = sug.quantity,
                                        route = sug.route,
                                        formulation = sug.formulation,
                                        note = sug.stepLabel,
                                        scheduleId = sug.scheduleId,
                                        scheduleSlotKey = slotKey,
                                        sourceKind = DoseSourceKind.SCHEDULE,
                                    )
                                    scope.launch {
                                        val receipt = withContext(Dispatchers.IO) {
                                            try {
                                                IntakeCommitExecutor.commit(
                                                    items = listOf(staged),
                                                    takenAtEpochSec = now,
                                                    dayKey = activeDate.toString(),
                                                    mealSlot = null,
                                                    biohackStore = BiohackStoreProvider.get(context),
                                                    foodBackend = CoreFoodIntakeBackend(context.applicationContext),
                                                    zone = zone,
                                                )
                                            } catch (ce: CancellationException) {
                                                throw ce
                                            } catch (_: Exception) {
                                                null
                                            }
                                        }
                                        if (receipt != null) {
                                            if (receipt.dayKey == activeDate.toString()) {
                                                pendingUndoReceipt = receipt
                                            }
                                            CoreReaderState.noteDataChanged()
                                            refreshTick++
                                        }
                                    }
                                },
                            )
                        }
                    }

                    if (snap24h != null && chart24hModel != null && chart24hModel.series.isNotEmpty()) {
                        item(key = "pk_active_header", contentType = "section_header") {
                            PkSectionLabel("ACTIVE SYSTEMIC PROFILES")
                        }
                        itemsIndexed(
                            items = chart24hModel.series,
                            key = { idx, s -> "pk_active_${s.compoundId}_$idx" },
                            contentType = { _, _ -> "pk_active_row" },
                        ) { _, series ->
                            val spec = snap24h.allCompounds.firstOrNull { it.id == series.compoundId }
                            PkActiveCompoundRow(
                                series = series,
                                spec = spec,
                                zone = zone,
                                onEditOverride = if (spec?.halfLifeHours != null) {
                                    {
                                        sheetRequest = PkSheetRequest(
                                            mode = PkSheetMode.HALF_LIFE_OVERRIDE,
                                            compoundId = spec.id,
                                        )
                                    }
                                } else null,
                            )
                        }
                    }

                    if (honestyCards.isNotEmpty()) {
                        item(key = "pk_honesty_header", contentType = "section_header") {
                            PkSectionLabel("NON-KINETIC, SATURATION & SATURABLE PROFILES")
                        }
                        itemsIndexed(
                            items = honestyCards,
                            key = { idx, c -> "pk_honesty_${c.compoundId}_$idx" },
                            contentType = { _, _ -> "pk_honesty_card" },
                        ) { _, card ->
                            PkHonestyCard(
                                card = card,
                                onOpenBiomarkers = if (card.kind == PkHonestyCardKind.TISSUE_STORE) onOpenBiomarkers else null,
                            )
                        }
                    }

                    if (snap24h != null) {
                        item(key = "pk_nadir_row", contentType = "pk_nadir_row") {
                            PkNocturnalNadirPanel(snap24h, zone)
                        }

                        item(key = "pk_doses_header", contentType = "section_header") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "LOGGED DOSES (${snap24h.todayDoses.size})",
                                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .clip(GooseShapes.Control)
                                            .background(tokens.surfaceSlab)
                                            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                                            .goosePressable(pressedScale = 0.96f, role = Role.Button) {
                                                sheetRequest = PkSheetRequest(
                                                    mode = PkSheetMode.LOG_DOSE,
                                                    supplyTab = PkReconstitutionSheetTab.VIAL_U100,
                                                )
                                            }
                                            .padding(horizontal = 9.dp, vertical = 5.dp),
                                    ) {
                                        Text(
                                            text = "PRESETS",
                                            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .clip(GooseShapes.Control)
                                            .background(tokens.surfaceElevated)
                                            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                                            .goosePressable(pressedScale = 0.96f, role = Role.Button) {
                                                sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE)
                                            }
                                            .padding(horizontal = 10.dp, vertical = 5.dp),
                                    ) {
                                        Text(
                                            text = "+ LOG DOSE",
                                            style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                                        )
                                    }
                                }
                            }
                        }

                        if (snap24h.todayDoses.isEmpty()) {
                            item(key = "pk_doses_empty", contentType = "empty_row") {
                                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                    Text(
                                        text = "No doses logged for $activeDate.",
                                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                                    )
                                }
                            }
                        } else {
                            itemsIndexed(
                                items = sortedTodayDoses,
                                key = { idx, d -> "pk_dose_${d.id}_$idx" },
                                contentType = { _, _ -> "pk_dose_row" },
                            ) { _, dose ->
                                PkLoggedDoseRow(
                                    dose = dose,
                                    zone = zone,
                                    hasDetailTarget = onOpenDoseDetail != null,
                                    onOpenOrEdit = {
                                        if (onOpenDoseDetail != null) {
                                            onOpenDoseDetail(dose.id, activeDate.toEpochDay())
                                        } else {
                                            sheetRequest = PkSheetRequest(
                                                mode = PkSheetMode.LOG_DOSE,
                                                editingDose = dose,
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                }

                GoosePkTab.MG_OVERLAY_30_90 -> {
                    if (overlayCompounds.isEmpty()) {
                        item(key = "pk_overlay_empty", contentType = "pk_overlay_empty") {
                            PkOverlayEmptyTrendsPanel(
                                onLogDose = { sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE) },
                            )
                        }
                    } else {
                        item(key = "pk_overlay_chart", contentType = "pk_overlay_chart") {
                            PkUnifiedMultiWeekOverlayPanel(
                                snapshot = overlaySnapshot,
                                selectableCompounds = overlayCompounds,
                                selectedCompoundId = overlayCompoundId,
                                onSelectCompound = {
                                    overlayCompoundManuallySelected = true
                                    overlayCompoundId = it
                                },
                                window = overlayWindow,
                                onSelectWindow = { overlayWindow = it },
                                metric = overlayMetric,
                                onSelectMetric = { overlayMetric = it },
                                showForecast = showForecast,
                                onToggleForecast = { showForecast = it },
                                dayContextTagsByIso = overlayDayContextTags,
                                revision = refreshTick.toLong(),
                                zoneId = zone.id,
                            )
                            GooseGridRule()
                        }

                        val activeSched = overlaySnapshot?.activeSchedule
                        if (activeSched != null && snap24h != null) {
                            val compName = overlaySnapshot?.compound?.name ?: activeSched.compoundId
                            val sug = resolveNextScheduledDose(
                                schedule = activeSched,
                                compoundName = compName,
                                confirmedDoses = snap24h.lookbackDoses,
                                nowEpochSec = Instant.now().epochSecond,
                            )
                            if (sug != null) {
                                item(key = "pk_overlay_sched_card", contentType = "pk_sched_card") {
                                    PkOverlayScheduleCard(
                                        schedule = activeSched,
                                        suggestion = sug,
                                        onConfirmDose = {
                                            val spec = overlaySnapshot?.compound ?: return@PkOverlayScheduleCard
                                            val now = resolveDefaultCaptureEpochSec(activeDate, Instant.now(), zone)
                                            val slotKey = "sched:${sug.scheduleId}:$activeDate"
                                            val staged = StagedIntakeItem.Dose(
                                                key = "dose:$slotKey",
                                                compoundSpec = spec,
                                                label = formatPkChipLabel(spec),
                                                quantity = sug.quantity,
                                                route = sug.route,
                                                formulation = sug.formulation,
                                                note = sug.stepLabel,
                                                scheduleId = sug.scheduleId,
                                                scheduleSlotKey = slotKey,
                                                sourceKind = DoseSourceKind.SCHEDULE,
                                            )
                                            scope.launch {
                                                val receipt = withContext(Dispatchers.IO) {
                                                    try {
                                                        IntakeCommitExecutor.commit(
                                                            items = listOf(staged),
                                                            takenAtEpochSec = now,
                                                            dayKey = activeDate.toString(),
                                                            mealSlot = null,
                                                            biohackStore = BiohackStoreProvider.get(context),
                                                            foodBackend = CoreFoodIntakeBackend(context.applicationContext),
                                                            zone = zone,
                                                        )
                                                    } catch (ce: CancellationException) {
                                                        throw ce
                                                    } catch (_: Exception) {
                                                        null
                                                    }
                                                }
                                                if (receipt != null) {
                                                    if (receipt.dayKey == activeDate.toString()) {
                                                        pendingUndoReceipt = receipt
                                                    }
                                                    CoreReaderState.noteDataChanged()
                                                    refreshTick++
                                                }
                                            }
                                        },
                                        onDeleteSchedule = {
                                            runStoreMutation { BiohackStoreProvider.get(context).deleteSchedule(activeSched.id) }
                                        },
                                    )
                                }
                            }
                        }

                        val overlayHonestyCards = honestyCards.filter {
                            it.kind == PkHonestyCardKind.CREATINE_SATURATION ||
                                it.kind == PkHonestyCardKind.TISSUE_STORE
                        }
                        if (overlayHonestyCards.isNotEmpty()) {
                            item(key = "pk_overlay_honesty_hdr", contentType = "section_header") {
                                PkSectionLabel("SATURATION & TISSUE-STORE PROGRESS")
                            }
                            itemsIndexed(
                                items = overlayHonestyCards,
                                key = { idx, c -> "pk_ov_honesty_${c.compoundId}_$idx" },
                                contentType = { _, _ -> "pk_honesty_card" },
                            ) { _, card ->
                                PkHonestyCard(
                                    card = card,
                                    onOpenBiomarkers = if (card.kind == PkHonestyCardKind.TISSUE_STORE) onOpenBiomarkers else null,
                                )
                            }
                        }
                    }
                }

                GoosePkTab.CALENDAR -> {
                    item(key = "pk_calendar_grid", contentType = "pk_calendar_grid") {
                        val allCompounds = snap24h?.allCompounds ?: PkCompoundCatalog.ALL
                        val schedules = snap24h?.activeSchedules.orEmpty()
                        val effectiveCalendarDoses = calendarWindowDoses ?: uiState.allDoses
                        val calModel = remember(
                            calendarState.month,
                            calendarState.filterIds,
                            effectiveCalendarDoses,
                            schedules,
                            allCompounds,
                            zone,
                        ) {
                            buildPkCalendarMonthModel(
                                yearMonth = calendarState.month,
                                allDoses = effectiveCalendarDoses,
                                activeSchedules = schedules,
                                catalog = allCompounds,
                                selectedCompoundIds = calendarState.filterIds,
                                zone = zone,
                            )
                        }
                        GoosePkCalendarGrid(
                            model = calModel,
                            selectedDay = calendarState.selectedDay,
                            allCompounds = allCompounds,
                            inventory = uiState.inventory,
                            zone = zone,
                            onPrevMonth = {
                                val nextMonth = calendarState.month.minusMonths(1)
                                calendarState = calendarState.copy(month = nextMonth, selectedDay = nextMonth.atDay(1))
                            },
                            onNextMonth = {
                                val nextMonth = calendarState.month.plusMonths(1)
                                calendarState = calendarState.copy(month = nextMonth, selectedDay = nextMonth.atDay(1))
                            },
                            onSelectDay = { day ->
                                calendarState = calendarState.copy(selectedDay = day)
                            },
                            onToggleFilterChip = { cid ->
                                val nextFilter = when {
                                    cid == null -> emptySet()
                                    else -> {
                                        val cur = calModel.activeCompoundIds
                                        if (cid in cur) {
                                            val remaining = cur - cid
                                            remaining.ifEmpty { emptySet() }
                                        } else {
                                            cur + cid
                                        }
                                    }
                                }
                                calendarState = calendarState.copy(filterIds = nextFilter)
                            },
                            onJumpToDay = { day ->
                                if (day != activeDate) {
                                    pendingUndoReceipt = null
                                    doseConfirmationBanner = null
                                }
                                activeDate = day
                                activeTab = GoosePkTab.BODY_LOAD_24H
                            },
                            onOpenDoseDetail = onOpenDoseDetail,
                            onOpenReconstitutionSheet = { cid ->
                                sheetRequest = PkSheetRequest(
                                    mode = PkSheetMode.LOG_DOSE,
                                    compoundId = cid,
                                    supplyTab = if (cid != null) PkReconstitutionSheetTab.SUPPLY else PkReconstitutionSheetTab.VIAL_U100,
                                )
                            },
                        )
                        GooseGridRule()
                    }
                }

                GoosePkTab.LEDGER_SCHEDULES -> {
                    item(key = "pk_ledger_actions", contentType = "pk_ledger_actions") {
                        PkLedgerActionsRow(
                            onNewSchedule = { sheetRequest = PkSheetRequest(mode = PkSheetMode.SCHEDULE) },
                            onNewCustom = { sheetRequest = PkSheetRequest(mode = PkSheetMode.CUSTOM) },
                            onEditOverride = { sheetRequest = PkSheetRequest(mode = PkSheetMode.HALF_LIFE_OVERRIDE) },
                            onOpenPresets = {
                                sheetRequest = PkSheetRequest(
                                    mode = PkSheetMode.LOG_DOSE,
                                    supplyTab = PkReconstitutionSheetTab.VIAL_U100,
                                )
                            },
                        )
                    }

                    if (snap24h != null && snap24h.activeSchedules.isNotEmpty()) {
                        item(key = "pk_sched_list_hdr", contentType = "section_header") {
                            PkSectionLabel("ACTIVE TITRATION & RECURRING SCHEDULES")
                        }
                        itemsIndexed(
                            items = snap24h.activeSchedules,
                            key = { idx, s -> "pk_sched_${s.id}_$idx" },
                            contentType = { _, _ -> "pk_sched_item" },
                        ) { _, sched ->
                            val name = snap24h.allCompounds.firstOrNull { it.id == sched.compoundId }?.name ?: sched.compoundId
                            PkScheduleSummaryRow(
                                schedule = sched,
                                compoundName = name,
                                inventoryItem = ledgerDerived.invByCompoundId[sched.compoundId.lowercase(Locale.US)],
                                onEditSupply = {
                                    sheetRequest = PkSheetRequest(
                                        mode = PkSheetMode.LOG_DOSE,
                                        compoundId = sched.compoundId,
                                        supplyTab = PkReconstitutionSheetTab.SUPPLY,
                                    )
                                },
                                onDelete = {
                                    runStoreMutation { BiohackStoreProvider.get(context).deleteSchedule(sched.id) }
                                },
                            )
                        }
                    }

                    item(key = "pk_ledger_hdr", contentType = "section_header") {
                        PkSectionLabel("CLINICAL LIBRARY (${ledgerDerived.clinicalCompounds.size})")
                    }
                    itemsIndexed(
                        items = ledgerDerived.clinicalCompounds,
                        key = { idx, spec -> "pk_ledger_${spec.id}_$idx" },
                        contentType = { _, _ -> "pk_ledger_row" },
                    ) { _, spec ->
                        PkLedgerCompoundCard(
                            spec = spec,
                            onOverrideClick = if (spec.halfLifeHours != null) {
                                {
                                    sheetRequest = PkSheetRequest(
                                        mode = PkSheetMode.HALF_LIFE_OVERRIDE,
                                        compoundId = spec.id,
                                    )
                                }
                            } else null,
                            onQuickLogClick = {
                                sheetRequest = PkSheetRequest(
                                    mode = PkSheetMode.LOG_DOSE,
                                    compoundId = spec.id,
                                )
                            },
                        )
                    }

                    if (ledgerDerived.doseWikiCompounds.isNotEmpty()) {
                        item(key = "pk_dosewiki_ref_hdr", contentType = "section_header") {
                            PkDoseWikiReferenceHeader(
                                totalCount = ledgerDerived.doseWikiCompounds.size,
                                expanded = ledgerDerived.showDoseWikiRows,
                                query = doseWikiQuery,
                                onToggleExpand = {
                                    if (ledgerDerived.showDoseWikiRows) {
                                        doseWikiExpanded = false
                                        doseWikiQuery = ""
                                    } else {
                                        doseWikiExpanded = true
                                    }
                                },
                                onQueryChange = { q ->
                                    doseWikiQuery = q
                                    if (q.isNotBlank()) doseWikiExpanded = true
                                },
                            )
                        }
                        if (ledgerDerived.showDoseWikiRows) {
                            itemsIndexed(
                                items = ledgerDerived.filteredDoseWiki,
                                key = { idx, spec -> "pk_dosewiki_${spec.id}_$idx" },
                                contentType = { _, _ -> "pk_dosewiki_row" },
                            ) { _, spec ->
                                PkLedgerCompoundCard(
                                    spec = spec,
                                    onOverrideClick = null,
                                    onQuickLogClick = {
                                        sheetRequest = PkSheetRequest(
                                            mode = PkSheetMode.LOG_DOSE,
                                            compoundId = spec.id,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (activeTab == GoosePkTab.BODY_LOAD_24H) {
            PkBodyLoadMoveFooter(moveHolder, snap24h, zone) { dose, epochSec, message ->
                runStoreMutation {
                    BiohackStoreProvider.get(context).updateDose(dose.copy(takenAtEpochSec = epochSec))
                    scope.launch { doseConfirmationBanner = message }
                }
            }
        }

        val activeUndo = resolveActiveDayUndoReceipt(pendingUndoReceipt, activeDate.toString())
        if (activeUndo != null) {
            PkScreenUndoFooter(
                receipt = activeUndo,
                onUndone = {
                    pendingUndoReceipt = null
                    CoreReaderState.noteDataChanged()
                    refreshTick++
                },
                onExpired = { pendingUndoReceipt = null },
            )
        }
    }

    val activeSheet = sheetRequest
    if (activeSheet != null) {
        val recentIds = remember(snap24h?.todayDoses, snap24h?.curvesByCompoundId) {
            buildSet {
                snap24h?.todayDoses?.forEach { add(it.compoundId) }
                snap24h?.curvesByCompoundId?.keys?.let(::addAll)
            }
        }
        GoosePkDoseSheet(
            selectedDate = activeDate,
            zone = zone,
            allCompounds = snap24h?.allCompounds ?: PkCompoundCatalog.ALL,
            overrides = snap24h?.overrides.orEmpty(),
            scheduledSuggestions = scheduledSuggestions,
            initialMode = activeSheet.mode,
            initialCompoundId = activeSheet.compoundId,
            editingDose = activeSheet.editingDose,
            recentCompoundIds = recentIds,
            savedPresets = uiState.presets,
            inventoryByCompoundId = ledgerDerived.invByCompoundId,
            initialSupplyTab = activeSheet.supplyTab,
            onOpenReconstitutionSheet = { cid, tab ->
                sheetRequest = PkSheetRequest(
                    mode = PkSheetMode.LOG_DOSE,
                    compoundId = cid,
                    supplyTab = tab,
                )
            },
            onCommittedReceipt = { receipt ->
                doseConfirmationBanner = null
                if (receipt.dayKey == activeDate.toString()) {
                    pendingUndoReceipt = receipt
                }
                refreshTick++
            },
            onDismiss = { sheetRequest = null },
            onSaveDose = { dose ->
                val wasEditing = activeSheet.editingDose != null
                sheetRequest = null
                val amtStr = if (dose.doseUnknown) "unrecorded" else DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()
                val label = formatConsumerCompoundName(dose.compoundId, dose.compoundName)
                doseConfirmationBanner = if (wasEditing) "Updated $label · $amtStr" else "Logged $label · $amtStr"
                runStoreMutation {
                    val store = BiohackStoreProvider.get(context)
                    if (wasEditing) store.updateDose(dose) else store.logDose(dose)
                }
            },
            onDeleteDose = { id ->
                sheetRequest = null
                runStoreMutation { BiohackStoreProvider.get(context).deleteDose(id) }
            },
            onSaveSchedule = { sched ->
                sheetRequest = null
                runStoreMutation { BiohackStoreProvider.get(context).upsertSchedule(sched) }
            },
            onSaveCustomCompound = { spec ->
                sheetRequest = null
                runStoreMutation { BiohackStoreProvider.get(context).upsertCustomCompound(spec) }
            },
            onSaveOverride = { ov ->
                sheetRequest = null
                runStoreMutation { BiohackStoreProvider.get(context).upsertCompoundOverride(ov) }
            },
            onDeleteOverride = { cid ->
                sheetRequest = null
                runStoreMutation { BiohackStoreProvider.get(context).deleteCompoundOverride(cid) }
            },
        )
    }
}

@Composable
private fun PkBodyLoadMoveFooter(
    holder: PkWaterfallInteractionHolder,
    snapshot: Pk24hSnapshot?,
    zone: ZoneId,
    onCommit: (DoseEvent, Long, String) -> Unit,
) {
    val preview = holder.preview ?: return
    if (holder.move.isDragging || preview.previewEpochSec != holder.move.previewEpochSec) return
    PkWaterfallMoveConfirmBar(
        preview = preview,
        onReset = { holder.dispatch(PkWaterfallMoveEvent.Reset) },
        onSave = save@{
            if (holder.preview !== preview || holder.move.previewEpochSec != preview.previewEpochSec) return@save
            val effect = holder.dispatch(PkWaterfallMoveEvent.ConfirmSave(Instant.now().epochSecond, preview.canCommit))
            if (effect is PkWaterfallMoveEffect.CommitDoseTime) {
                val dose = snapshot?.todayDoses?.firstOrNull { it.id == effect.doseId } ?: return@save
                val hm = formatEpochHm(effect.newEpochSec, zone)
                onCommit(dose, effect.newEpochSec, "Moved ${preview.lane.compoundName} · $hm")
            }
        },
    )
}

@Composable
private fun PkBodyLoadWaterfallItem(
    loading: Boolean, model: PkVerticalWaterfallModel?, snapshot: Pk24hSnapshot?,
    selectedIds: Set<String>, onToggle: (String?) -> Unit, holder: PkWaterfallInteractionHolder, zone: ZoneId,
) {
    if (loading) {
        PkLoadingPlaceholder()
        return
    }
    if (model == null) return
    if (model.isEmpty) {
        model.depotLabel?.let {
            PkWaterfallDepotChip(it)
            GooseGridRule()
        }
        return
    }
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val hapticsEnabled = remember(context) { HapticPrefs.enabled(context, HapticPrefs.LIVE_SESSION) }
    Column(Modifier.fillMaxWidth().background(tokens.surfaceInstrument).padding(horizontal = 16.dp, vertical = 14.dp)) {
        if (model.lanes.size > 1) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PkFilterChip("ALL (${model.lanes.size})", selectedIds.isEmpty(), tokens.contentSecondary) { onToggle(null) }
                for (lane in model.lanes) {
                    PkFilterChip("${formatPkChipLabel(lane.compoundId, lane.compoundName)} · ${lane.scaleChipLabel}",
                        lane.compoundId in selectedIds, resolvePkSeriesColor(lane.colorRole, tokens)) { onToggle(lane.compoundId) }
                }
            }
        }
        GoosePkVerticalWaterfall(model, zone, holder, selectedCompoundIds = selectedIds, previewSource = snapshot,
            hapticsEnabled = hapticsEnabled)
        model.disclaimer?.let {
            Text(it, Modifier.padding(top = 6.dp), style = GooseType.MonoCaption, color = tokens.signalWarning)
        }
        if (snapshot?.todayDoses?.any { it.doseUnknown } == true ||
            snapshot?.curvesByCompoundId?.values?.any { it.hasUnknownPkDose() } == true) {
            Text("Includes unrecorded-amount event (excluded from summed mass).", Modifier.padding(top = 4.dp),
                style = GooseType.MonoCaption, color = tokens.contentTertiary)
        }
    }
    GooseGridRule()
}

@Composable
private fun PkScreenUndoFooter(
    receipt: UndoableCommitReceipt,
    onUndone: () -> Unit,
    onExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var undoing by remember(receipt.receiptId) { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        IntakeUndoSnackbar(
            receipt = receipt,
            undoInFlight = undoing,
            onUndo = {
                if (undoing) return@IntakeUndoSnackbar
                undoing = true
                scope.launch {
                    val outcome = try {
                        receipt.undo()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        null
                    }
                    if (outcome is IntakeUndoResult.Undone) {
                        onUndone()
                    } else {
                        onExpired()
                    }
                }
            },
            onExpired = onExpired,
        )
    }
}

private suspend fun loadPkScreenStateOffMain(
    context: android.content.Context,
    selectedDate: LocalDate,
    zone: ZoneId,
): PkScreenUiState = withContext(Dispatchers.IO) {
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
        PkScreenUiState(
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
        PkScreenUiState(loading = false)
    }
}

private suspend fun loadOverlayOffMain(
    context: android.content.Context,
    compoundId: String,
    endDay: LocalDate,
    windowDays: Int,
    includeForecast: Boolean,
    zone: ZoneId,
): Pair<PkOverlaySnapshot?, Map<String, Set<String>>> = withContext(Dispatchers.IO) {
    try {
        val loader = PkSnapshotLoader.create(context)
        val snap = loader.loadBiometricOverlay(
            compoundId = compoundId,
            endDay = endDay,
            windowDays = windowDays,
            includeForecast = includeForecast,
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

private fun pickDefaultOverlayCompoundId(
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

@Composable
private fun PkLoggedConfirmationStrip(message: String) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceElevated)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(tokens.signalLabActive),
        )
        Text(
            text = message,
            style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PkOverlayEmptyTrendsPanel(onLogDose: () -> Unit) {
    val tokens = GooseTheme.tokens
    GooseInstrumentPanel(
        title = "30D–90D TRENDS",
        trailing = "+ LOG DOSE",
        onTrailingClick = onLogDose,
    ) {
        Text(
            text = "Log a recurring compound to see 30d–90d trends",
            style = GooseType.Body.copy(color = tokens.contentSecondary),
        )
    }
}

@Composable
private fun PkSectionLabel(title: String) {
    val tokens = GooseTheme.tokens
    Text(
        text = title,
        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp),
    )
}

@Composable
private fun PkDoseWikiReferenceHeader(
    totalCount: Int,
    expanded: Boolean,
    query: String,
    onToggleExpand: () -> Unit,
    onQueryChange: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "DOSE.WIKI REFERENCE ($totalCount · CC0)",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                Text(
                    text = "Duration phase window (dose.wiki CC0) — not blood concentration",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            }
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                    .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onToggleExpand)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = if (expanded) "HIDE" else "BROWSE",
                    style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                )
            }
        }
        if (expanded) {
            Spacer(Modifier.height(8.dp))
            PkMonoTextField(
                value = query,
                onValueChange = onQueryChange,
                label = "Search CC0 reference (name or alias)",
                numeric = false,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PkLoadingPlaceholder() {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(140.dp)
            .background(tokens.surfaceInstrument)
            .padding(16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = "Loading pharmacokinetic curves…",
            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
        )
    }
}

@Composable
private fun PkQuickScheduledStrip(
    suggestions: List<PkScheduledDoseSuggestion>,
    onConfirmScheduled: (PkScheduledDoseSuggestion) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "SCHEDULED DOSES (CONFIRM TO LOG)",
            style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
        )
        suggestions.forEach { sug ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Card)
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${sug.compoundName} · ${sug.quantity.formatCompact()}",
                        style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = sug.dueLabel,
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    )
                }
                Box(
                    modifier = Modifier
                        .heightIn(min = 36.dp)
                        .clip(GooseShapes.Control)
                        .background(tokens.surfaceActionPrimary)
                        .goosePressable(pressedScale = 0.96f, role = Role.Button) { onConfirmScheduled(sug) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "LOG DOSE",
                        style = GooseType.MonoLabel.copy(color = tokens.contentOnActionPrimary),
                    )
                }
            }
        }
    }
}

@Composable
private fun PkActiveCompoundRow(
    series: Pk24hTraceSeries,
    spec: PkCompoundSpec?,
    zone: ZoneId,
    onEditOverride: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val accent = resolvePkSeriesColor(series.colorRole, tokens)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(accent),
                )
                Text(
                    text = series.compoundName,
                    style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (series.isUserOverride) {
                Text(
                    text = "PERSONAL OVERRIDE",
                    style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
                )
            } else if (series.clearBelowEpochSec != null) {
                val badgePrefix = if (series.isPhaseEnvelope) "ENDS" else "CLEAR"
                Text(
                    text = "$badgePrefix ${formatEpochHm(series.clearBelowEpochSec, zone)}",
                    style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        val peakStr = formatActiveCompoundPeakSummary(series)
        val metaLine = if (spec != null) "$peakStr · ${formatTmaxSummary(spec)} · ${formatHalfLifeSummary(spec)}" else peakStr
        Text(
            text = metaLine,
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
        )
        if (spec != null && spec.qualitativeNotes.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = spec.qualitativeNotes,
                style = GooseType.Caption.copy(color = tokens.contentTertiary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onEditOverride != null) {
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Control)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                    .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onEditOverride)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    text = "PERSONAL t½ OVERRIDE",
                    style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                )
            }
        }
    }
}

@Composable
private fun PkHonestyCard(
    card: PkHonestyCardModel,
    onOpenBiomarkers: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val accent = resolvePkSeriesColor(card.colorRole, tokens)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = card.compoundName,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onOpenBiomarkers != null) {
                Box(
                    modifier = Modifier
                        .clip(GooseShapes.Control)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                        .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onOpenBiomarkers)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "BIOMARKERS ›",
                        style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = card.headline,
            style = GooseType.MonoValue.copy(color = accent),
        )
        if (card.progressFraction != null) {
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(GooseShapes.Hairline)
                    .background(tokens.trackSubtle),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(card.progressFraction.coerceIn(0f, 1f))
                        .height(5.dp)
                        .background(accent),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = card.detail,
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = card.footer,
            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
        )
    }
}

@Composable
private fun PkNocturnalNadirPanel(snapshot: Pk24hSnapshot, zone: ZoneId) {
    val tokens = GooseTheme.tokens
    val nadir = snapshot.nocturnalNadir
    val nadirText = nadir.rhrNadirOffsetHours?.let { hrs ->
        val status = if (nadir.nadirDelayed == true) "Delayed (>=4.5h)" else "Early (<=4.0h)"
        "${String.format(Locale.US, "%.1f", hrs)}h post-onset · $status"
    } ?: "No nocturnal HR nadir sample"
    val mealText = nadir.lastMealEpochSec?.let { ts ->
        val src = nadir.mealTimingSource?.label ?: "MEAL"
        "Last meal ${formatEpochHm(ts, zone)} ($src)"
    } ?: "No meal timestamp"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceInstrument)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = "NOCTURNAL RHR NADIR & GASTRIC COUPLING",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = nadirText,
            style = GooseType.MonoValue.copy(
                color = if (nadir.nadirDelayed == true) tokens.signalWarning else tokens.contentPrimary,
            ),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = mealText,
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
        )
    }
}

@Composable
private fun PkLoggedDoseRow(
    dose: DoseEvent,
    zone: ZoneId,
    hasDetailTarget: Boolean,
    onOpenOrEdit: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .goosePressable(pressedScale = 0.99f, role = Role.Button, onClick = onOpenOrEdit),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = formatConsumerDoseTitle(dose),
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = buildString {
                    append(formatEpochHm(dose.takenAtEpochSec, zone))
                    append(" · ")
                    append(formatDoseSourceBadge(dose.sourceKind, dose.userModified))
                    append(" · ")
                    append(dose.route.label)
                    if (dose.note.isNotBlank()) {
                        append(" · ")
                        append(dose.note)
                    }
                }
                Text(
                    text = meta,
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = if (hasDetailTarget) "DETAIL ›" else "EDIT",
                style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
            )
        }
        GooseHairlineDivider()
    }
}

@Composable
private fun PkOverlayScheduleCard(
    schedule: DoseSchedule,
    suggestion: PkScheduledDoseSuggestion,
    onConfirmDose: () -> Unit,
    onDeleteSchedule: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "ACTIVE TITRATION SCHEDULE",
                style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
            )
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Control)
                    .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
                    .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onDeleteSchedule)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(text = "REMOVE", style = GooseType.MonoLabel.copy(color = tokens.signalWarning))
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "${suggestion.compoundName} · ${suggestion.stepLabel}",
            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
        )
        Text(
            text = "${suggestion.dueLabel} · ${schedule.steps.size} steps",
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
        )
        Spacer(Modifier.height(10.dp))
        GoosePrimaryButton(
            text = "Log Scheduled Dose (${suggestion.quantity.formatCompact()})",
            onClick = onConfirmDose,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun PkLowSupplyAlertStrip(
    items: List<PkInventoryItem>,
    allCompounds: List<PkCompoundSpec>,
    onOpenSupply: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val specsById = allCompounds.associateBy { it.id.lowercase(Locale.US) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "SUPPLY COUNTER",
            style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
        )
        items.forEach { item ->
            val spec = specsById[item.compoundId.lowercase(Locale.US)]
            val name = spec?.let { formatPkChipLabel(it) } ?: formatPkChipLabel(item.compoundId, item.compoundId)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Card)
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.signalWarning.copy(alpha = 0.55f), GooseShapes.Card)
                    .goosePressable(pressedScale = 0.985f, role = Role.Button) { onOpenSupply(item.compoundId) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = name,
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                GoosePkSupplyBadge(item = item)
            }
        }
    }
}

@Composable
private fun PkLedgerActionsRow(
    onNewSchedule: () -> Unit,
    onNewCustom: () -> Unit,
    onEditOverride: () -> Unit,
    onOpenPresets: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PkLedgerActionBtn("+ SCHEDULE", onNewSchedule, Modifier.weight(1f))
            PkLedgerActionBtn("PRESETS / SUPPLY", onOpenPresets, Modifier.weight(1f))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PkLedgerActionBtn("+ CUSTOM", onNewCustom, Modifier.weight(1f))
            PkLedgerActionBtn("t½ OVERRIDE", onEditOverride, Modifier.weight(1f))
        }
    }
    GooseHairlineDivider(color = tokens.borderHairline)
}

@Composable
private fun PkLedgerActionBtn(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = modifier
            .heightIn(min = 40.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
            maxLines = 1,
        )
    }
}

@Composable
private fun PkScheduleSummaryRow(
    schedule: DoseSchedule,
    compoundName: String,
    inventoryItem: PkInventoryItem?,
    onEditSupply: () -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = compoundName,
                    style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                )
                val cadenceStr = schedule.steps.joinToString(" → ") { it.doseQuantity.formatCompact() }
                Text(
                    text = cadenceStr,
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Control)
                    .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
                    .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onDelete)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            ) {
                Text(text = "REMOVE", style = GooseType.MonoLabel.copy(color = tokens.signalWarning))
            }
        }
        if (inventoryItem != null) {
            GoosePkSupplyBadge(item = inventoryItem, onClick = onEditSupply)
        }
    }
}

@Composable
private fun PkLedgerCompoundCard(
    spec: PkCompoundSpec,
    onOverrideClick: (() -> Unit)?,
    onQuickLogClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    var sourceExpanded by remember(spec.id) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = spec.name,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            val tierColor = when (spec.provenance.sourceTier) {
                PkProvenanceTier.USER_OVERRIDE -> tokens.signalWarning
                PkProvenanceTier.USER_CUSTOM -> tokens.signalStrain
                else -> tokens.contentTertiary
            }
            Text(
                text = spec.provenance.sourceTier.label.uppercase(Locale.US),
                style = GooseType.MonoLabel.copy(color = tierColor),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(4.dp))
        val bioText = when (val m = spec.model) {
            is KineticModel.Bateman1Comp -> "F ${(m.bioavailability * 100.0).roundToInt()}%"
            is KineticModel.BimodalRelease -> "F ${(m.bioavailability * 100.0).roundToInt()}%"
            else -> spec.defaultRoute.label
        }
        Text(
            text = "${formatTmaxSummary(spec)} · ${formatHalfLifeSummary(spec)} · $bioText · Default ${spec.defaultDose.formatCompact()}",
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
        )
        if (sourceExpanded) {
            Spacer(Modifier.height(6.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(6.dp))
            if (spec.qualitativeNotes.isNotBlank()) {
                Text(
                    text = spec.qualitativeNotes,
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
                Spacer(Modifier.height(4.dp))
            }
            Text(
                text = spec.provenance.citation,
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                    .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onQuickLogClick)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(text = "LOG DOSE", style = GooseType.MonoLabel.copy(color = tokens.contentPrimary))
            }
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Control)
                    .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
                    .goosePressable(pressedScale = 0.96f, role = Role.Button) { sourceExpanded = !sourceExpanded }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = if (sourceExpanded) "SOURCE ▾" else "SOURCE ▸",
                    style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                )
            }
            if (onOverrideClick != null) {
                Box(
                    modifier = Modifier
                        .clip(GooseShapes.Control)
                        .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
                        .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onOverrideClick)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = if (spec.isUserOverride) "EDIT t½" else "PERSONAL t½",
                        style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    )
                }
            }
        }
    }
}

// =============================================================================
// UNIFIED 30D–90D MULTI-WEEK OVERLAY PANEL (GooseScrubbableChart + LongitudinalExposureOverlay)
// =============================================================================

@Composable
private fun PkUnifiedMultiWeekOverlayPanel(
    snapshot: PkOverlaySnapshot?,
    selectableCompounds: List<PkCompoundSpec>,
    selectedCompoundId: String,
    onSelectCompound: (String) -> Unit,
    window: PkOverlayWindow,
    onSelectWindow: (PkOverlayWindow) -> Unit,
    metric: PkBiometricMetric,
    onSelectMetric: (PkBiometricMetric) -> Unit,
    showForecast: Boolean,
    onToggleForecast: (Boolean) -> Unit,
    dayContextTagsByIso: Map<String, Set<String>>,
    revision: Long,
    zoneId: String,
) {
    val tokens = GooseTheme.tokens
    var activeScrubIdx by remember(selectedCompoundId, window, metric, showForecast) {
        mutableStateOf<Int?>(null)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        PkOverlayControlsRow(
            window = window,
            onSelectWindow = onSelectWindow,
            metric = metric,
            onSelectMetric = onSelectMetric,
            hasForecast = snapshot?.forecastTail != null,
            showForecast = showForecast,
            onToggleForecast = onToggleForecast,
        )
        Spacer(Modifier.height(10.dp))
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                items = selectableCompounds,
                key = { idx, spec -> "pk_ov_chip_${spec.id}_$idx" },
            ) { idx, spec ->
                val color = resolvePkSeriesColor(pkSeriesColorRoleFor(spec.id, idx), tokens)
                PkFilterChip(
                    label = formatPkChipLabel(spec),
                    selected = spec.id == selectedCompoundId,
                    dotColor = color,
                    onClick = { onSelectCompound(spec.id) },
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        if (snapshot == null) {
            PkOverlayPlaceholderCard("Select a compound to inspect 30d–90d accumulation vs. RHR/HRV.")
            return@Column
        }
        if (snapshot.saturationTimeline != null) {
            PkOverlaySaturationCard(snapshot)
            return@Column
        }
        if (snapshot.nonKineticResult != null) {
            PkOverlayNonKineticCard(snapshot)
            return@Column
        }

        val (series, model) = remember(snapshot, metric, showForecast, dayContextTagsByIso, revision, zoneId) {
            GooseLongitudinalOverlayMath.buildPkOverlaySeries(
                snapshot = snapshot,
                metric = metric,
                showForecast = showForecast,
                dayContextTagsByIso = dayContextTagsByIso,
                revision = revision,
                zoneId = zoneId,
            )
        }

        val activeTags = activeScrubIdx?.let { idx ->
            model.days.getOrNull(idx)?.contextTags.orEmpty()
        }.orEmpty()
        if (activeTags.isNotEmpty()) {
            PkConfounderBadgeRow(tags = activeTags, prefixLabel = "Also that day")
            Spacer(Modifier.height(6.dp))
        }

        GooseScrubbableChart(
            series = series,
            plotHeight = 188.dp,
            showRangeStrip = false,
            onActiveIndexChanged = { activeScrubIdx = it },
            customReadoutFor = { _, pt ->
                val base = buildDefaultReadout(series, pt)
                GooseLongitudinalOverlayMath.enrichReadoutWithDepot(
                    base = base,
                    overlay = series.longitudinalOverlay,
                    xFraction = pt.xFraction.toFloat(),
                )
            },
        )

        Spacer(Modifier.height(12.dp))
        GooseHairlineDivider()
        Spacer(Modifier.height(10.dp))
        PkOverlaySummaryRow(model = model)

        if (model.titrationMarkers.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            PkOverlayTitrationCard(markers = model.titrationMarkers)
        }
        if (!model.labelReferenceNote.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = model.labelReferenceNote,
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        }
    }
}

@Composable
private fun PkOverlayControlsRow(
    window: PkOverlayWindow,
    onSelectWindow: (PkOverlayWindow) -> Unit,
    metric: PkBiometricMetric,
    onSelectMetric: (PkBiometricMetric) -> Unit,
    hasForecast: Boolean,
    showForecast: Boolean,
    onToggleForecast: (Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PkOverlayWindow.entries.forEach { w ->
                PkOverlayToggleChip(label = w.label, selected = w == window, onClick = { onSelectWindow(w) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PkBiometricMetric.entries.forEach { m ->
                PkOverlayToggleChip(label = m.label, selected = m == metric, onClick = { onSelectMetric(m) })
            }
            if (hasForecast) {
                PkOverlayToggleChip(
                    label = "+14D",
                    selected = showForecast,
                    accentBorder = tokens.signalLabActive,
                    onClick = { onToggleForecast(!showForecast) },
                )
            }
        }
    }
}

@Composable
private fun PkOverlayToggleChip(
    label: String,
    selected: Boolean,
    accentBorder: androidx.compose.ui.graphics.Color? = null,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val borderColor = when {
        selected && accentBorder != null -> accentBorder
        selected -> tokens.contentPrimary
        else -> tokens.borderHairline
    }
    Box(
        modifier = Modifier
            .heightIn(min = 34.dp)
            .clip(GooseShapes.Control)
            .background(if (selected) tokens.surfaceElevated else tokens.surfaceSlab)
            .border(0.5.dp, borderColor, GooseShapes.Control)
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(
                color = if (selected) tokens.contentPrimary else tokens.contentSecondary,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun PkOverlaySummaryRow(model: PkOverlayChartModel) {
    val tokens = GooseTheme.tokens
    val deltaColor = when {
        model.deltaFormatted == "—" -> tokens.contentTertiary
        model.metric == PkBiometricMetric.RHR && model.deltaFormatted.startsWith("+") -> tokens.signalWarning
        model.metric == PkBiometricMetric.HRV && model.deltaFormatted.startsWith("-") -> tokens.signalWarning
        else -> tokens.signalLabActive
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        PkOverlayStatCell("PRE-START BASE", model.preStartBaseFormatted, tokens.contentSecondary, Modifier.weight(1f))
        PkOverlayStatCell("CURRENT 14D", model.current14dFormatted, tokens.contentPrimary, Modifier.weight(1f))
        PkOverlayStatCell("DELTA", model.deltaFormatted, deltaColor, Modifier.weight(1f))
    }
}

@Composable
private fun PkOverlayStatCell(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier) {
        Text(text = label, style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), maxLines = 1)
        Spacer(Modifier.height(3.dp))
        Text(text = value, style = GooseType.MonoValue.copy(color = valueColor), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PkOverlayTitrationCard(markers: List<PkTitrationMarker>) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(text = "TITRATION STEPS", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
        markers.takeLast(4).forEach { m ->
            Text(
                text = "${formatDayShort(m.dayIso)} · ${m.summary}",
                style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PkOverlaySaturationCard(snapshot: PkOverlaySnapshot) {
    val tokens = GooseTheme.tokens
    val sat = snapshot.saturationTimeline ?: return
    val pct = sat.currentSaturationPct.roundToInt().coerceIn(0, 100)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(14.dp),
    ) {
        Text(
            text = "INTRAMUSCULAR SATURATION · ${snapshot.compound.name.uppercase(Locale.US)}",
            style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "$pct% estimated muscle saturation · Washout ~${sat.estimatedWashoutDays}d",
            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
        )
        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(GooseShapes.Hairline)
                .background(tokens.trackSubtle),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth((pct / 100f).coerceIn(0f, 1f))
                    .height(6.dp)
                    .background(tokens.signalLabActive),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Tracked as multi-week intramuscular phosphocreatine saturation rather than acute plasma exponential decay.",
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
    }
}

@Composable
private fun PkOverlayNonKineticCard(snapshot: PkOverlaySnapshot) {
    val tokens = GooseTheme.tokens
    val nk = snapshot.nonKineticResult ?: return
    val biomarker = snapshot.linkedBiomarkerReading
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(14.dp),
    ) {
        Text(
            text = "NON-KINETIC COMPOUND · ${snapshot.compound.name.uppercase(Locale.US)}",
            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (biomarker != null) {
                "Latest ${biomarker.displayName}: ${biomarker.value.roundToInt()} ${biomarker.unit} (${biomarker.date})"
            } else {
                nk.linkedBiomarkerKey?.let { "Linked to Bloodwork Vault ($it)" }
                    ?: "Tracked by daily intake cadence"
            },
            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
        )
        Spacer(Modifier.height(6.dp))
        Text(text = nk.reason, style = GooseType.Caption.copy(color = tokens.contentSecondary))
    }
}

@Composable
private fun PkOverlayPlaceholderCard(message: String) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(14.dp),
    ) {
        Text(text = message, style = GooseType.Body.copy(color = tokens.contentSecondary))
    }
}
