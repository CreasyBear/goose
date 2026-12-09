package com.noop.ui.biohack

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.R
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreFood
import com.noop.core.CoreReaderState
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseWaterfallStateHolder
import com.noop.ui.designsystem.gooseDockClearance
import com.noop.ui.today.resolveDefaultCaptureEpochSec
import com.noop.ui.logicalDayNow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SubstancesScreen(
    selectedDate: LocalDate,
    initialTab: GoosePkTab = GoosePkTab.BODY_LOAD_24H,
    initialCompoundId: String? = null,
    onBack: () -> Unit,
    onOpenBiomarkers: (() -> Unit)? = null,
    onOpenDoseDetail: ((doseId: String, epochDay: Long) -> Unit)? = null,
    onOpenWeek: ((LocalDate) -> Unit)? = null,
    asTab: Boolean = false,
    reselectSignal: Int = 0,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val dates = BindModelClock()
    val scope = rememberCoroutineScope()
    val zone = remember { ZoneId.systemDefault() }
    val listState = rememberLazyListState()
    val foodRevision by CoreFood.writeRevisions.collectAsStateWithLifecycle()
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()

    var activeTab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    var activeDate by rememberSaveable { mutableStateOf(selectedDate) }
    var pageTrail by rememberSaveable(initialTab) { mutableStateOf(emptyList<String>()) }
    var syncedDate by rememberSaveable { mutableStateOf(selectedDate) }
    var showEstimateDetails by rememberSaveable { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var uiState by remember(activeDate) { mutableStateOf(SubstancesUiState()) }

    val moveHolder = remember(activeDate) { GooseWaterfallStateHolder() }
    var selected24hCompounds by remember(activeDate) { mutableStateOf<Set<String>>(emptySet()) }
    val writer = remember { DoseWriteOwner() }
    val writeState by writer.state.collectAsStateWithLifecycle()
    var calendarState by rememberPkCalendarNavState(selectedDate)
    var calendarWindowDoses by remember(activeDate, refreshTick, coreRevision, foodRevision, doseRevision) { mutableStateOf<List<DoseEvent>?>(null) }
    var overlayWindow by rememberSaveable { mutableStateOf(PkOverlayWindow.D30) }
    var overlayMetric by rememberSaveable { mutableStateOf(PkBiometricMetric.RHR) }
    var showForecast by rememberSaveable { mutableStateOf(true) }
    var overlayCompoundId by rememberSaveable(initialCompoundId) { mutableStateOf(initialCompoundId?.takeIf { it.isNotBlank() }.orEmpty()) }
    var overlayCompoundManuallySelected by rememberSaveable(initialCompoundId) { mutableStateOf(!initialCompoundId.isNullOrBlank()) }
    var overlaySnapshot by remember { mutableStateOf<PkOverlaySnapshot?>(null) }
    var overlayDayContextTags by remember { mutableStateOf<Map<String, Set<String>>>(emptyMap()) }

    var sheetRequest by rememberSaveable(stateSaver = PkSheetRequest.Saver) { mutableStateOf<PkSheetRequest?>(null) }
    var pendingUndoReceipt by remember(activeDate) { mutableStateOf<UndoableCommitReceipt?>(null) }
    var doseConfirmationMessage by remember(activeDate) { mutableStateOf<String?>(null) }
    var doseWikiExpanded by rememberSaveable { mutableStateOf(false) }
    var doseWikiQuery by rememberSaveable { mutableStateOf("") }
    var showReminderSettings by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(doseConfirmationMessage) {
        if (doseConfirmationMessage != null) {
            delay(2500L)
            doseConfirmationMessage = null
        }
    }

    LaunchedEffect(activeDate, refreshTick, coreRevision, foodRevision, doseRevision) {
        val loaded = loadSubstancesStateOffMain(context, activeDate, zone)
        uiState = loaded
        val snap = loaded.snapshot24h
        if (snap != null) {
            val logged = selectLoggedOverlayCompounds(snap.allCompounds, loaded.allDoses)
            val currentValid = overlayCompoundId.isNotBlank() && logged.any { it.id.equals(overlayCompoundId, ignoreCase = true) }
            if (!overlayCompoundManuallySelected || !currentValid) {
                val defaultId = pickDefaultOverlayCompoundId(snap, loaded.allDoses, overlayCompoundId)
                if (defaultId != overlayCompoundId) overlayCompoundId = defaultId
            }
        }
    }

    LaunchedEffect(activeTab, calendarState.month, activeDate, refreshTick, coreRevision, foodRevision, doseRevision) {
        if (activeTab != GoosePkTab.CALENDAR) {
            calendarWindowDoses = null
            return@LaunchedEffect
        }
        calendarWindowDoses = withContext(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(context)
            val (fetchStart, fetchEnd) = pkCalendarFetchWindow(calendarState.month)
            val calStartSec = fetchStart.atStartOfDay(zone).toEpochSecond()
            val calEndSec = fetchEnd.plusDays(1L).atStartOfDay(zone).toEpochSecond() - 1L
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
        val (snap, tagsByIso) = loadOverlayOffMain(context, overlayCompoundId, activeDate, overlayWindow.days, true, zone)
        overlaySnapshot = snap
        overlayDayContextTags = tagsByIso
    }

    fun deleteDose(id: String, journalOnly: Boolean) {
        scope.launch {
            writer.deleteDose(context, id, activeDate.toString(), journalOnly) { receipt ->
                pendingUndoReceipt = receipt
                sheetRequest = null
                CoreReaderState.noteDoseJournalChanged()
                refreshTick++
            }
        }
    }

    fun runStoreMutation(block: () -> Unit) {
        scope.launch {
            executePkStoreMutation(
                mutateOffMain = { withContext(Dispatchers.IO) { block() } },
                notifyCoreDataChanged = { CoreReaderState.noteDoseJournalChanged() },
                bumpRefreshTick = { refreshTick++ },
            )
        }
    }

    fun commitScheduled(sug: PkScheduledDoseSuggestion, spec: PkCompoundSpec) {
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
                if (receipt.dayKey == activeDate.toString()) pendingUndoReceipt = receipt
                CoreReaderState.noteDataChanged()
                refreshTick++
            }
        }
    }

    fun openPage(tab: GoosePkTab, day: LocalDate = activeDate) {
        pageTrail = pageTrail + encodePkPageTrailEntry(activeTab, activeDate)
        if (day != activeDate) {
            pendingUndoReceipt = null
            doseConfirmationMessage = null
        }
        activeTab = tab
        activeDate = day
    }

    fun goBack() {
        val previous = pageTrail.lastOrNull()?.let(::decodePkPageTrailEntry) ?: run { onBack(); return }
        pageTrail = pageTrail.dropLast(1)
        if (previous.second != activeDate) {
            pendingUndoReceipt = null
            doseConfirmationMessage = null
        }
        activeTab = previous.first
        activeDate = previous.second
    }

    BackHandler(enabled = pageTrail.isNotEmpty() && sheetRequest == null) { goBack() }

    // The day the app is on moved (a new logical day, a link): follow it unless a page is open over the root.
    LaunchedEffect(selectedDate) {
        if (selectedDate == syncedDate) return@LaunchedEffect
        syncedDate = selectedDate
        if (pageTrail.isEmpty()) activeDate = selectedDate
    }
    // The lit dock door tapped again: back to the root page, scrolled to the top.
    val handledReselect = remember { reselectSignal }
    LaunchedEffect(reselectSignal) {
        if (reselectSignal == handledReselect) return@LaunchedEffect
        val root = pageTrail.firstOrNull()?.let(::decodePkPageTrailEntry)
        pageTrail = emptyList()
        if (root != null) {
            activeTab = root.first
            activeDate = root.second
        }
        listState.animateScrollToItem(0)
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
            buildPkHonestyCards(snap24h.allCompounds, snap24h.curvesByCompoundId, snap24h.todayDoses, uiState.linkedBiomarkers, zone, loggedCompoundIds)
        } else emptyList()
    }
    val scheduledSuggestions = remember(snap24h) {
        if (snap24h == null) emptyList() else {
            val nowSec = Instant.now().epochSecond
            val specsById = snap24h.allCompounds.associateBy { it.id }
            snap24h.activeSchedules.mapNotNull { sched ->
                resolveNextScheduledDose(sched, specsById[sched.compoundId]?.name ?: sched.compoundId, snap24h.lookbackDoses, nowSec)
            }
        }
    }
    val overlayCompounds = remember(snap24h?.allCompounds, uiState.allDoses) {
        selectLoggedOverlayCompounds(snap24h?.allCompounds ?: PkCompoundCatalog.ALL, uiState.allDoses)
    }
    val lowSupplyItems = remember(uiState.inventory) { uiState.inventory.filter { it.isLowSupply } }
    val sortedTodayDoses = remember(snap24h?.todayDoses) { snap24h?.todayDoses?.sortedBy { it.takenAtEpochSec }.orEmpty() }
    val ledgerDerived = remember(snap24h?.allCompounds, uiState.inventory, doseWikiExpanded, doseWikiQuery) {
        buildPkLedgerDerivedState(snap24h?.allCompounds ?: PkCompoundCatalog.ALL, uiState.inventory, doseWikiExpanded, doseWikiQuery)
    }
    val carriedEntries = remember(snap24h, uiState.waterfall, zone) {
        if (snap24h == null) emptyList() else buildPkCarriedEntries(snap24h, uiState.waterfall?.lanes.orEmpty(), zone)
    }
    val isToday = activeDate == logicalDayNow(zone)

    Column(modifier = Modifier.fillMaxWidth().gooseDockClearance(asTab)) {
        GoosePageShell(
            title = pkPageTitle(activeTab),
            subtitle = pkPageSubtitle(activeTab, activeDate),
            onBack = if (asTab && pageTrail.isEmpty()) null else ::goBack,
            listState = listState,
            modifier = Modifier.weight(1f),
            trailing = {
                if (activeTab == GoosePkTab.BODY_LOAD_24H) {
                    IconButton(onClick = { pendingUndoReceipt = null; doseConfirmationMessage = null; activeDate = activeDate.minusDays(1L) }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "Previous day", tint = tokens.contentPrimary)
                    }
                    val canAdvance = activeDate < logicalDayNow(zone)
                    IconButton(enabled = canAdvance, onClick = { pendingUndoReceipt = null; doseConfirmationMessage = null; activeDate = activeDate.plusDays(1L) }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = "Next day", tint = if (canAdvance) tokens.contentPrimary else tokens.contentTertiary)
                    }
                }
                IconButton(onClick = { sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE) }) {
                    Icon(Icons.Rounded.Add, contentDescription = "Log Dose", tint = tokens.contentPrimary)
                }
                IconButton(onClick = { showReminderSettings = true }) {
                    Icon(Icons.Rounded.MoreHoriz, contentDescription = stringResource(R.string.doses_s_more), tint = tokens.contentPrimary)
                }
            },
            major = if (activeTab == GoosePkTab.BODY_LOAD_24H) {
                {
                    SubstancesDayMajor(
                        loading = uiState.loading, model = uiState.waterfall, snapshot = snap24h, selectedIds = selected24hCompounds,
                        onToggle = { cid ->
                            selected24hCompounds = when {
                                cid == null -> emptySet()
                                cid in selected24hCompounds -> selected24hCompounds - cid
                                else -> selected24hCompounds + cid
                            }
                        },
                        holder = moveHolder, zone = zone, nextScheduled = scheduledSuggestions.firstOrNull().takeIf { isToday },
                        showEstimateDetails = showEstimateDetails, onToggleEstimateDetails = { showEstimateDetails = !showEstimateDetails },
                        onOpenDose = onOpenDoseDetail?.let { open -> { id -> open(id, activeDate.toEpochDay()) } },
                    )
                }
            } else null,
        ) {
            doseConfirmationMessage?.let { msg ->
                item(key = "pk_confirm_msg", contentType = "status") { GooseStatusStrip(title = msg, dotColor = tokens.signalLabActive) }
            }
            when (activeTab) {
                GoosePkTab.BODY_LOAD_24H -> substancesDayItems(
                    activeDate = activeDate, isToday = isToday, zone = zone, dates = dates, uiState = uiState, snap24h = snap24h,
                    sortedTodayDoses = sortedTodayDoses, carriedEntries = carriedEntries, lowSupplyItems = lowSupplyItems,
                    scheduledSuggestions = scheduledSuggestions, onOpenDoseDetail = onOpenDoseDetail, onOpenWeek = onOpenWeek,
                    onOpenPage = ::openPage, onOpenSheet = { sheetRequest = it },
                    onConfirmScheduled = { sug -> snap24h?.allCompounds?.firstOrNull { it.id == sug.compoundId }?.let { commitScheduled(sug, it) } },
                )
                GoosePkTab.MG_OVERLAY_30_90 -> {
                    val activeSchedPair = overlaySnapshot?.activeSchedule?.let { sched ->
                        if (snap24h == null) null else resolveNextScheduledDose(
                            sched, overlaySnapshot?.compound?.name ?: sched.compoundId, snap24h.lookbackDoses, Instant.now().epochSecond,
                        )?.let { sched to it }
                    }
                    substancesOverlayItems(
                        overlayCompounds = overlayCompounds, overlaySnapshot = overlaySnapshot, selectedCompoundId = overlayCompoundId,
                        onSelectCompound = { overlayCompoundManuallySelected = true; overlayCompoundId = it },
                        window = overlayWindow, onSelectWindow = { overlayWindow = it }, metric = overlayMetric, onSelectMetric = { overlayMetric = it },
                        showForecast = showForecast, onToggleForecast = { showForecast = it }, dayContextTagsByIso = overlayDayContextTags,
                        revision = refreshTick.toLong(), zoneId = zone.id, activeScheduleSuggestion = activeSchedPair,
                        onConfirmScheduled = ::commitScheduled,
                        onDeleteSchedule = { schedId -> runStoreMutation { BiohackStoreProvider.get(context).deleteSchedule(schedId) } },
                        honestyCards = honestyCards, onOpenBiomarkers = onOpenBiomarkers,
                        onLogDose = { sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE) },
                    )
                }
                GoosePkTab.CALENDAR -> item(key = "pk_calendar_grid", contentType = "pk_calendar_grid") {
                    val allCompounds = snap24h?.allCompounds ?: PkCompoundCatalog.ALL
                    val schedules = snap24h?.activeSchedules.orEmpty()
                    val effectiveCalendarDoses = calendarWindowDoses ?: uiState.allDoses
                    val calModel = remember(calendarState.month, calendarState.filterIds, effectiveCalendarDoses, schedules, allCompounds, zone) {
                        buildPkCalendarMonthModel(calendarState.month, effectiveCalendarDoses, schedules, allCompounds, calendarState.filterIds, zone)
                    }
                    SubstancesCalendarView(
                        model = calModel, selectedDay = calendarState.selectedDay, allCompounds = allCompounds, inventory = uiState.inventory, zone = zone,
                        onPrevMonth = { val next = calendarState.month.minusMonths(1); calendarState = calendarState.copy(month = next, selectedDay = next.atDay(1)) },
                        onNextMonth = { val next = calendarState.month.plusMonths(1); calendarState = calendarState.copy(month = next, selectedDay = next.atDay(1)) },
                        onSelectDay = { calendarState = calendarState.copy(selectedDay = it) },
                        onToggleFilterChip = { cid ->
                            val nextFilter = if (cid == null) emptySet() else {
                                val cur = calModel.activeCompoundIds
                                if (cid in cur) (cur - cid).ifEmpty { emptySet() } else cur + cid
                            }
                            calendarState = calendarState.copy(filterIds = nextFilter)
                        },
                        onJumpToDay = { day -> openPage(GoosePkTab.BODY_LOAD_24H, day) },
                        onOpenDoseDetail = onOpenDoseDetail,
                        onOpenReconstitutionSheet = { cid ->
                            sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE, compoundId = cid, supplyTab = if (cid != null) PkReconstitutionSheetTab.SUPPLY else PkReconstitutionSheetTab.VIAL_U100)
                        },
                    )
                }
                GoosePkTab.LEDGER_SCHEDULES -> substancesLibraryItems(
                    snap24h = snap24h, chart24hModel = chart24hModel, lowSupplyItems = lowSupplyItems, scheduledSuggestions = scheduledSuggestions,
                    isToday = isToday, ledgerDerived = ledgerDerived, doseWikiQuery = doseWikiQuery, zone = zone,
                    onOpenSupply = { cid -> sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE, compoundId = cid, supplyTab = PkReconstitutionSheetTab.SUPPLY) },
                    onConfirmScheduled = { sug -> snap24h?.allCompounds?.firstOrNull { it.id == sug.compoundId }?.let { commitScheduled(sug, it) } },
                    onOpenSheet = { sheetRequest = it },
                    onDeleteSchedule = { schedId -> runStoreMutation { BiohackStoreProvider.get(context).deleteSchedule(schedId) } },
                    onToggleDoseWiki = { if (ledgerDerived.showDoseWikiRows) { doseWikiExpanded = false; doseWikiQuery = "" } else doseWikiExpanded = true },
                    onDoseWikiQueryChange = { q -> doseWikiQuery = q; if (q.isNotBlank()) doseWikiExpanded = true },
                )
            }
        }

        if (activeTab == GoosePkTab.BODY_LOAD_24H) {
            SubstancesWaterfallMovePrompt(moveHolder, snap24h, zone, dates) { dose, hm, compoundName ->
                runStoreMutation {
                    BiohackStoreProvider.get(context).updateDose(dose)
                    scope.launch { doseConfirmationMessage = "Moved $compoundName · $hm" }
                }
            }
        }

        val activeUndo = resolveActiveDayUndoReceipt(pendingUndoReceipt, activeDate.toString())
        if (activeUndo != null) {
            SubstancesUndoFooter(
                receipt = activeUndo,
                onUndone = { pendingUndoReceipt = null; CoreReaderState.noteDataChanged(); refreshTick++ },
                onExpired = { pendingUndoReceipt = null },
            )
        } else {
            DoseTakenUndo(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8))
        }
    }

    sheetRequest?.let { activeSheet ->
        val recentIds = remember(snap24h?.todayDoses, snap24h?.curvesByCompoundId) {
            buildSet { snap24h?.todayDoses?.forEach { add(it.compoundId) }; snap24h?.curvesByCompoundId?.keys?.let(::addAll) }
        }
        DoseEditorSheet(
            selectedDate = activeDate, zone = zone, allCompounds = snap24h?.allCompounds ?: PkCompoundCatalog.ALL,
            overrides = snap24h?.overrides.orEmpty(), scheduledSuggestions = scheduledSuggestions,
            initialMode = activeSheet.mode, initialCompoundId = activeSheet.compoundId, editingDose = activeSheet.editingDose,
            recentCompoundIds = recentIds, savedPresets = uiState.presets, inventoryByCompoundId = ledgerDerived.invByCompoundId,
            initialSupplyTab = activeSheet.supplyTab,
            onOpenReconstitutionSheet = { cid, tab -> sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE, compoundId = cid, supplyTab = tab) },
            onCommittedReceipt = { receipt ->
                doseConfirmationMessage = null
                if (receipt.originDayKey == activeDate.toString()) pendingUndoReceipt = receipt
                refreshTick++
            },
            writeState = writeState,
            onDismiss = { if (writeState != DoseWriteState.Pending) sheetRequest = null },
            onSaveDose = { dose ->
                val wasEditing = activeSheet.editingDose != null
                scope.launch {
                    writer.submit({ BiohackStoreProvider.saveDose(context, dose, wasEditing) }) {
                        val amount = dose.journalQuantity?.toString() ?: if (dose.doseUnknown) "unrecorded" else DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()
                        val label = formatConsumerCompoundName(dose.compoundId, dose.compoundName)
                        doseConfirmationMessage = if (wasEditing) "Updated $label · $amount" else "Logged $label · $amount"
                        sheetRequest = null; CoreReaderState.noteDoseJournalChanged(); refreshTick++
                    }
                }
            },
            onDeleteDose = { id -> deleteDose(id, false) },
            onJournalOnly = activeSheet.editingDose?.let { dose -> { deleteDose(dose.id, true) } },
            onSaveSchedule = { sched -> sheetRequest = null; runStoreMutation { BiohackStoreProvider.get(context).upsertSchedule(sched) } },
            onSaveCustomCompound = { spec -> sheetRequest = null; runStoreMutation { BiohackStoreProvider.get(context).upsertCustomCompound(spec) } },
            onSaveOverride = { ov -> sheetRequest = null; runStoreMutation { BiohackStoreProvider.get(context).upsertCompoundOverride(ov) } },
            onDeleteOverride = { cid -> sheetRequest = null; runStoreMutation { BiohackStoreProvider.get(context).deleteCompoundOverride(cid) } },
        )
    }
    if (showReminderSettings) DoseReminderSettings(onDismiss = { showReminderSettings = false })
}
