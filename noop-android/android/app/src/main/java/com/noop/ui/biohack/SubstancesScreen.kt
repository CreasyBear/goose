package com.noop.ui.biohack

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.biohack.PkActiveWindowSnapshot
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.PkCurveResult
import com.noop.data.GooseSnapshotKeyInputs
import com.noop.data.NamedWeek
import com.noop.data.NamedWeekRange
import com.noop.data.readWeekLevels
import com.noop.data.weekReadIsCurrent
import com.noop.ui.biohack.buildPkOverlayChartModel
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseBadgeTag
import com.noop.ui.designsystem.GooseCompositePlot
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GoosePageTopBar
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.WeekEntryPage
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.journal.NamedWeekArrows
import com.noop.ui.journal.NamedWeekHeader
import com.noop.ui.journal.NamedWeekPanel
import com.noop.ui.journal.namedWeekSubtitle
import com.noop.ui.journal.WeekLevel
import com.noop.ui.journal.weekCount
import java.time.ZoneId
import kotlin.math.roundToInt
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.DueTakeReceipt
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.SaidRefusal
import com.noop.biohack.DoseEvent
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.deletedProgram
import com.noop.biohack.logicalDayNow
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.data.DueReads
import com.noop.data.JournalStore
import com.noop.data.SchedulePhaseReads
import com.noop.domain.GooseSessionClocks
import com.noop.domain.LogicalDay
import com.noop.domain.ReadContext
import com.noop.domain.formatDayLabel
import com.noop.prefs.UnitPrefs
import com.noop.ui.LocalGooseNotices
import com.noop.ui.designsystem.components.GooseTimeChoice
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseScrollDockClearance
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStrapWording
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.instruments.ProgramHorizonSpec
import com.noop.ui.journal.JournalDoses
import com.noop.ui.journal.JournalDosesActions
import com.noop.ui.journal.JournalDosesPage
import com.noop.ui.journal.JournalFormat
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import com.noop.ui.journal.JournalUndo
import com.noop.ui.presenter.DosesUiModel
import com.noop.ui.presenter.JournalPresenter
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.today.DueRows
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.stepProgress
import com.noop.ui.today.toProcessSampleDose
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Tag on the calm surface a Doses day shows when it holds nothing. */
internal const val SUBSTANCES_EMPTY_DAY_TAG = "journal_doses_empty"

/** The first row of the old `Now`: only the fixture door draws it. */
internal const val DOSES_HEADLINE_TAG = "doses_headline"

/**
 * The compound "Body response" opens on: the first on board, else the last one that was logged. Null when nothing was ever logged.
 */
internal fun bodyResponseCompoundId(doses: JournalDoses?): String? =
    doses?.lanes?.firstOrNull()?.id ?: doses?.last?.compoundId

/** Back after a day was chosen: every page behind this one is on the chosen day, so no page returns to the old one. */
internal fun pageTrailOnDay(trail: List<String>, day: LocalDate): List<String> =
    trail.mapNotNull(::decodePkPageTrailEntry).map { (tab, _) -> encodePkPageTrailEntry(tab, day) }

/**
 * One Take, one Undo. Every dose in it is taken back together, and only then is the group due again.
 */
internal fun scheduledTakeReceipt(
    doseIds: List<String>,
    dayKey: String,
    summaryLabel: String,
    committedAtEpochMs: Long,
    remove: suspend (nowMs: Long) -> Boolean,
    onUndone: () -> Unit,
): UndoableCommitReceipt {
    val receipt = UndoableCommitReceipt(
        receiptId = "sched_take_${doseIds.joinToString("+")}",
        dayKey = dayKey,
        committedAtEpochMs = committedAtEpochMs,
        summaryLabel = summaryLabel,
        insertedDoseIds = doseIds,
        insertedFoodIds = emptyList(),
    )
    receipt.boundRollback = { now, enforce ->
        if (enforce && !receipt.isUndoWindowOpen(now)) IntakeUndoResult.WindowExpired else {
            if (!remove(now)) IntakeUndoResult.Failed("Could not undo.") else {
                onUndone()
                IntakeUndoResult.Undone(deletedDoseCount = doseIds.size, deletedFoodCount = 0, restoredInventoryCount = 0)
            }
        }
    }
    return receipt
}

/** One displayed slot. Claim it on the main thread, before a dispatch or a second click. */
internal class ScheduledDoseOffer(
    val slot: PkPendingScheduleItem,
    val day: LocalDate,
    val zone: ZoneId,
    val today: Boolean,
    val sample: Boolean,
    val generation: Long,
) {
    var claimed = false
        private set

    fun releaseAfterRefusal() { claimed = false }

    fun confirm(choice: GooseTimeChoice, item: PkPendingScheduleItem = slot): ScheduledDoseTap? {
        if (claimed) return null
        val tap = GooseSessionClocks.current().capture(zone)
        if (item != slot) {
            if (!today || !slot.needsVial || !item.vialChosen) return null
            val vial = slot.usableVials.firstOrNull { it.lot == item.drawLot }
            if (item != slot.drawnFrom(vial)) return null
        }
        if (slot.scheduledEpochSec !in LogicalDay.window(day, zone)) return null
        val at = when (choice) {
            GooseTimeChoice.Now -> {
                if (!today || tap.logicalDay != day || item.needsVial || item.scheduledEpochSec > tap.epochSec ||
                    item.phase == CoreBiohack.DueSlotPhase.COMING_UP) return null
                tap.epochSec
            }
            is GooseTimeChoice.At -> {
                if (today || day >= tap.logicalDay || choice.moment !in LogicalDay.window(day, zone)) return null
                choice.moment
            }
            is GooseTimeChoice.Unset -> return null
        }
        claimed = true
        return ScheduledDoseTap(this, item, tap, at)
    }
}

internal class ScheduledDoseTap(
    val offer: ScheduledDoseOffer,
    val item: PkPendingScheduleItem,
    val tap: ReadContext,
    val takenAt: Long,
) {
    suspend fun take(
        writer: ProcessWriterAdmission,
        save: suspend (List<PkPendingScheduleItem>, Long, ZoneId) -> DueTakeReceipt,
    ): DueTakeReceipt = live(writer) {
        check(offer.today)
        save(listOf(item), tap.epochMs, tap.zone)
    }

    suspend fun <T> live(writer: ProcessWriterAdmission, write: suspend () -> T): T {
        if (!offer.sample) {
            val result = writer.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, offer.generation, block = write)
            if (result is ProcessWriterAdmission.AdmissionResult.Executed) return result.value
        }
        throw SaidRefusal("The journal changed. Check the schedule again")
    }

    fun sample(writer: ProcessWriterAdmission): ProcessWriterAdmission.SampleIntake? {
        if (!offer.sample || writer.sampleSession.value.loggedDoses.any { it.scheduleSlotKey == item.slotKey }) return null
        val dose = item.toConfirmDoseEvent(takenAt, tap.zone).toProcessSampleDose()
        return writer.appendSampleIntake(offer.generation, listOf(dose), emptyList())
    }

    fun pastDraft(requestId: String, programId: String) = CoreBiohack.DoseDraftWire(
        requestId = requestId,
        compoundId = item.compoundId,
        compoundName = item.compoundName,
        amount = CoreBiohack.DoseAmountDraftWire.Known(item.doseQuantity.amount, item.doseQuantity.unit.name),
        route = item.route.name,
        formulation = item.formulation.name,
        whenDraft = CoreBiohack.DoseWhenDraftWire.At(takenAt),
        slot = CoreBiohack.DoseSlotRefWire(item.scheduleId, item.slotKey, programId, item.stepIndex),
        zoneId = tap.zone.id,
    )
}

internal const val SUPPLY_TRAIL_PREFIX = "supply:"

internal fun encodeSupplyRoute(trail: List<String>): String =
    SUPPLY_TRAIL_PREFIX + trail.joinToString("\n")

internal fun decodeSupplyRoute(initialCompoundId: String?): List<String> =
    initialCompoundId?.takeIf { it.startsWith(SUPPLY_TRAIL_PREFIX) }
        ?.removePrefix(SUPPLY_TRAIL_PREFIX)
        ?.split('\n')
        ?.filter { it.isNotBlank() }
        .orEmpty()

@Composable
fun SubstancesScreen(
    selectedDate: LocalDate,
    initialTab: GoosePkTab = GoosePkTab.BODY_LOAD_24H,
    /** With [GoosePkTab.BODY_LOAD_24H] this is the page of that compound, else the compound that page opens on. */
    initialCompoundId: String? = null,
    onBack: () -> Unit,
    onOpenBiomarkers: (() -> Unit)? = null,
    onOpenDoseDetail: ((doseId: String, epochDay: Long) -> Unit)? = null,
    onOpenWeek: ((LocalDate) -> Unit)? = null,
    asTab: Boolean = false,
    reselectSignal: Int = 0,
    onActiveDateChanged: ((LocalDate) -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
    onSelectDate: ((LocalDate) -> Unit)? = null,
    /** The header has the shell's strap ([com.noop.ui.LocalGooseStrapNow]), so this one and [onOpenStrapHub] do nothing any more. */
    @Suppress("UNUSED_PARAMETER") strap: () -> GooseStrapWording? = { null },
    @Suppress("UNUSED_PARAMETER") onOpenStrapHub: (() -> Unit)? = null,
    onShowUndo: ((UndoableCommitReceipt) -> Unit)? = null,
    /** The pages that the night after a dose opens. */
    links: DosePageLinks = DosePageLinks(),
    /** Hosts pushed Supply pages above the root tab dock when opened from the Journal Doses tab. */
    onOpenSupply: ((List<String>) -> Unit)? = null,
    /** Jumps from a pushed Supply/Calendar route back to the root Journal Doses tab on that day. */
    onOpenDosesDay: ((LocalDate) -> Unit)? = null,
    /** Reports whether an in-tab subpage stands over the Journal Doses root page so the shell dock can unmount. */
    onSubpageShown: ((Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val notices = LocalGooseNotices.current
    val scope = rememberCoroutineScope()
    val zone = rememberDeviceZone()
    val foodRevision by JournalStore.foodWriteRevisions.collectAsStateWithLifecycle()
    val doseRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val coreRevision by JournalStore.coreDataRevisions.collectAsStateWithLifecycle()
    val admission = remember(context) { NoopApplication.writerAdmissionOrNull(context) }
    val sampleSessionFlow = admission?.sampleSession
    val sampleSession = sampleSessionFlow?.collectAsStateWithLifecycle()?.value
    val sampleRevision = if (sampleSession?.active == true) sampleSession.mutationRevision else 0L

    var activeTab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    var activeDate by rememberSaveable(selectedDate) { mutableStateOf(selectedDate) }
    var pageTrail by rememberSaveable(initialTab) { mutableStateOf(emptyList<String>()) }
    var syncedDate by rememberSaveable { mutableStateOf(selectedDate) }
    val reportActiveDate by rememberUpdatedState(onActiveDateChanged)
    LaunchedEffect(activeDate) { reportActiveDate?.invoke(activeDate) }

    var refreshTick by remember { mutableIntStateOf(0) }
    val generation = admission?.currentGeneration()
    var uiState by remember(activeDate, zone, generation) { mutableStateOf(DosesUiModel(selectedDate = activeDate)) }
    val writer = remember { DoseWriteOwner() }
    val writeState by writer.state.collectAsStateWithLifecycle()
    var calendarState by rememberPkCalendarNavState(selectedDate)
    var calendarWindowDoses by remember(activeDate, refreshTick, coreRevision, foodRevision, doseRevision, sampleRevision) {
        mutableStateOf<List<DoseEvent>?>(null)
    }
    val initialSupply = remember(initialCompoundId, asTab) {
        if (asTab) emptyList() else decodeSupplyRoute(initialCompoundId)
    }
    val directCompoundId = remember(initialCompoundId, asTab, initialTab) {
        initialCompoundId?.takeIf { it.isNotBlank() && (asTab || !it.startsWith(SUPPLY_TRAIL_PREFIX)) }
            ?: com.noop.ui.presenter.GooseActiveFocus.state.value.focusedCompoundId
                ?.takeIf { initialTab == GoosePkTab.MG_OVERLAY_30_90 }
    }
    var overlayWindow by rememberSaveable { mutableStateOf(PkOverlayWindow.D30) }
    var overlayMetric by rememberSaveable { mutableStateOf(PkBiometricMetric.RHR) }
    var showForecast by rememberSaveable { mutableStateOf(true) }
    var overlayCompoundId by rememberSaveable(directCompoundId) { mutableStateOf(directCompoundId.orEmpty()) }
    var overlayCompoundManuallySelected by rememberSaveable(directCompoundId) { mutableStateOf(!directCompoundId.isNullOrBlank()) }
    var overlayData by remember(overlayCompoundId, activeDate, overlayWindow, zone, showForecast) { mutableStateOf<JournalStore.DosesOverlayData?>(null) }
    var overlayRead by remember(overlayCompoundId, activeDate, overlayWindow, zone, showForecast) { mutableStateOf(OverlayRead.Loading) }

    var sheetRequest by rememberSaveable(stateSaver = PkSheetRequest.Saver) { mutableStateOf<PkSheetRequest?>(null) }
    var pendingUndoReceipt by remember(activeDate) { mutableStateOf<UndoableCommitReceipt?>(null) }
    var doseConfirmationMessage by remember(activeDate) { mutableStateOf<String?>(null) }
    var doseWikiExpanded by rememberSaveable { mutableStateOf(false) }
    var doseWikiQuery by rememberSaveable { mutableStateOf("") }
    var showReminderSettings by rememberSaveable { mutableStateOf(false) }
    // The page of programs over the day, the open program, and the day drawer of the calendar.
    var door2Mode by rememberSaveable { mutableStateOf(DOOR2_MODE_NOW) }
    var door2ProgramId by rememberSaveable { mutableStateOf<String?>(null) }
    // A page of vials, recipes, compounds or the calendar over this one (`SupplyPages`).
    var supplyTrail by rememberSaveable(initialCompoundId) { mutableStateOf(initialSupply) }
    val showsDay = activeTab == GoosePkTab.BODY_LOAD_24H && door2Mode != DOOR2_MODE_PROGRAMS
    // The page that is open has its own place in its own list. Shared with the page under it, a page pushed from half way
    // down opened on whatever was last in it.
    val pageList = if (showsDay) listState
    else key(pageTrail.size, activeTab, door2ProgramId) { rememberLazyListState() }
    var door2AdherenceDay by rememberSaveable { mutableStateOf<String?>(null) }
    var restoredDays by remember { mutableStateOf<Set<String>>(emptySet()) }

    // The compound whose page stands here, because it has no dose that the shell could open.
    var openCompound by rememberSaveable(directCompoundId) {
        mutableStateOf(directCompoundId?.takeIf { initialTab == GoosePkTab.BODY_LOAD_24H && !asTab })
    }

    val latestOpenSupply by rememberUpdatedState(onOpenSupply)
    LaunchedEffect(asTab, supplyTrail) {
        val pushSupply = latestOpenSupply
        if (asTab && supplyTrail.isNotEmpty() && pushSupply != null) {
            val trail = supplyTrail
            supplyTrail = emptyList()
            pushSupply(trail)
        }
    }
    val subpageShown = openCompound != null || supplyTrail.isNotEmpty() || !showsDay
    val reportSubpageShown by rememberUpdatedState(onSubpageShown)
    LaunchedEffect(subpageShown) { reportSubpageShown?.invoke(subpageShown) }

    LaunchedEffect(doseConfirmationMessage) {
        val message = doseConfirmationMessage ?: return@LaunchedEffect
        // The old pages have a line for it. The day has none, so the shell says it.
        if (showsDay) notices?.show(title = message) else delay(2500L)
        doseConfirmationMessage = null
    }

    com.noop.ui.today.AskAgainAt(uiState.due?.counts?.wakeAtEpochSec?.takeIf { uiState.isToday }) { refreshTick++ }

    // Only the old pages and the Log sheet read this. The day has a read of its own.
    val readsOldPages = !showsDay || sheetRequest != null
    LaunchedEffect(readsOldPages, activeDate, activeTab, refreshTick, coreRevision, foodRevision, doseRevision, sampleRevision, zone, generation) {
        if (!readsOldPages) return@LaunchedEffect
        val loaded = try {
            val page = JournalPresenter.loadDosesDay(context, activeDate, zone, activeTab)
            // The presenter's due list is always today's. Show the actual historical step before asking for its time.
            if (activeTab != GoosePkTab.MG_OVERLAY_30_90 || page.isToday) page else {
                val snap = page.snapshot24h
                val day = page.selectedDate
                val due = if (snap == null || day >= logicalDayNow(zone)) null else com.noop.core.runCatchingCancellable {
                    val noon = DueReads.noon(day, zone)
                    if (page.isSample) {
                        val sample = checkNotNull(JournalPresenter.sampleSourceOrNull(context, day, zone))
                        DueRows.sample(sample.biohackStore, snap.allCompounds, noon, zone)
                    } else {
                        check(admission != null && admission.currentGeneration() == generation && !admission.isSampleMode)
                        DueReads.day(DueReads.source(context, zone), snap.allCompounds, noon)
                    }
                }.getOrNull()?.takeIf { it.dayIso == day.toString() }
                page.copy(
                    due = due, dueReadFailed = due == null,
                    scheduledSuggestions = due?.let { DueRows.suggestions(it, snap?.activeSchedules.orEmpty(), zone) }.orEmpty(),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            DosesUiModel(loading = false, selectedDate = activeDate)
        }
        uiState = loaded
        val snap = loaded.snapshot24h
        if (snap != null) {
            val logged = selectLoggedOverlayCompounds(snap.allCompounds, loaded.allDoses)
            val currentValid = overlayCompoundId.isNotBlank() && logged.any { it.id.equals(overlayCompoundId, ignoreCase = true) }
            if (!overlayCompoundManuallySelected && !currentValid) {
                val defaultId = pickDefaultOverlayCompoundId(snap, loaded.allDoses, overlayCompoundId)
                if (defaultId != overlayCompoundId) overlayCompoundId = defaultId
            }
        }
    }

    LaunchedEffect(activeTab, calendarState.month, activeDate, refreshTick, coreRevision, foodRevision, doseRevision, sampleRevision) {
        if (activeTab != GoosePkTab.CALENDAR) return@LaunchedEffect
        calendarWindowDoses = try {
            JournalPresenter.loadCalendarDoses(context, calendarState.month, activeDate, zone)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    LaunchedEffect(activeTab, overlayCompoundId, activeDate, overlayWindow, showForecast, refreshTick, coreRevision, foodRevision, doseRevision, sampleRevision) {
        if (activeTab != GoosePkTab.MG_OVERLAY_30_90 || overlayCompoundId.isBlank()) {
            overlayData = null
            overlayRead = OverlayRead.Done
            return@LaunchedEffect
        }
        overlayData = null
        overlayRead = OverlayRead.Loading
        overlayData = try {
            loadSubstancesOverlay(context, overlayCompoundId, activeDate, overlayWindow.days, includeForecast = showForecast, zone = zone)
                .also { overlayRead = OverlayRead.Done }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            overlayRead = OverlayRead.Failed
            null
        }
    }

    // The nights after a dose of the same compound, up to the day the page is on.
    var overlayNights by remember(overlayCompoundId, activeDate) { mutableStateOf<RecoveryRead<CoreBiohack.DoseDetailResponse>>(RecoveryRead.Loading) }
    LaunchedEffect(activeTab, overlayCompoundId, uiState) {
        if (activeTab != GoosePkTab.MG_OVERLAY_30_90 || overlayCompoundId.isBlank() || uiState.loading) return@LaunchedEffect
        overlayNights = uiState.snapshot24h?.let { DosePageReads.detail(context, overlayCompoundId, uiState.nowEpochSec, zone, it.mealEpochsSec) }
            ?: RecoveryRead.NotLoaded
    }

    fun deleteDose(doseId: String, journalOnly: Boolean) {
        if (GooseSampleSandbox.isSampleActive(context)) {
            val admission = NoopApplication.writerAdmissionOrNull(context)
            admission?.removeSampleDose(doseId)
            doseConfirmationMessage = if (journalOnly) "Marked journal-only" else "Deleted entry"
            sheetRequest = null
            JournalStore.noteDoseJournalChanged()
            refreshTick++
            return
        }
        scope.launch {
            val ticket = UUID.randomUUID().toString()
            writer.submit({ JournalStore.deleteDoseLive(context, doseId, ticket, journalOnly) }) {
                doseConfirmationMessage = if (journalOnly) "Marked journal-only" else "Deleted entry"
                sheetRequest = null
                refreshTick++
            }
        }
    }

    fun runStoreMutation(block: (com.noop.biohack.BiohackStore) -> Unit) {
        if (GooseSampleSandbox.isSampleActive(context)) {
            doseConfirmationMessage = "Sample Mode: schedules, custom compounds, and overrides stay read-only."
            return
        }
        scope.launch {
            try {
                JournalStore.mutateBiohackStore(context, block)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                doseConfirmationMessage = notSavedWords(e)
            }
            refreshTick++
        }
    }

    // A chooser stays bound to the displayed day and source. Refreshing a slot closes its old question.
    val offers = remember(uiState.scheduledSuggestions, uiState.isToday, uiState.isSample, activeDate, zone, generation) {
        uiState.scheduledSuggestions.mapNotNull { sug ->
            val slot = sug.slot ?: return@mapNotNull null
            if (generation == null || uiState.due?.dayIso != activeDate.toString()) return@mapNotNull null
            slot.slotKey to ScheduledDoseOffer(slot, activeDate, zone, uiState.isToday, uiState.isSample, generation)
        }.toMap()
    }
    val currentOffers by rememberUpdatedState(offers)
    var pending by remember(offers) { mutableStateOf<PkScheduledDoseSuggestion?>(null) }
    var pastFormId by rememberSaveable(activeDate, generation) { mutableStateOf(UUID.randomUUID().toString()) }

    fun publishUndo(r: UndoableCommitReceipt) {
        if (onShowUndo != null) onShowUndo(r)
        else if (r.dayKey == activeDate.toString()) pendingUndoReceipt = r
    }

    fun saveScheduled(sug: PkScheduledDoseSuggestion, choice: GooseTimeChoice) {
        if (currentOffers !== offers) return
        val slot = sug.slot ?: return
        val offer = offers[slot.slotKey]
        val action = offer?.confirm(choice, slot)
        if (offer == null || action == null || admission == null) {
            if (offer?.claimed != true) {
                doseConfirmationMessage = "Check the day and schedule again."
                refreshTick++
            }
            return
        }
        val summary = sug.doseWords
        val dayKey = offer.day.toString()
        fun logged(ids: List<String>, remove: suspend (Long) -> Boolean) {
            publishUndo(scheduledTakeReceipt(ids, dayKey, summary, action.tap.epochMs, remove) { JournalStore.noteDoseJournalChanged() })
        }
        if (offer.sample) {
            val saved = action.sample(admission)
            if (saved == null) {
                doseConfirmationMessage = "Could not log $summary."
                offer.releaseAfterRefusal()
            } else {
                logged(saved.doseIds) { saved.undo() == ProcessWriterAdmission.SampleUndo.Removed }
                JournalStore.noteDoseJournalChanged()
            }
            refreshTick++
            return
        }
        val spec = uiState.snapshot24h?.allCompounds?.firstOrNull { it.id.equals(slot.compoundId, ignoreCase = true) }
        val requestId = "past:$pastFormId:${slot.slotKey}:${action.takenAt}"
        scope.launch {
            try {
                if (offer.today) {
                    val take = action.take(admission) { items, ms, atZone ->
                        JournalStore.takeDueLive(context, items, ms, atZone)
                    }
                    if (take.isEmpty) {
                        doseConfirmationMessage = "Could not log $summary."
                        offer.releaseAfterRefusal()
                    } else {
                        logged(take.doses.map { it.doseId }) { nowMs ->
                            action.live(admission) { JournalStore.undoTakeLive(context, take, nowMs) }
                        }
                    }
                    return@launch
                }

                val answer = withContext(Dispatchers.IO + action.tap.element()) {
                    action.live(admission) {
                        val store = JournalStore.biohackStoreOrShut(context)
                        val current = DueReads.day(DueReads.source(context, zone), listOfNotNull(spec), DueReads.noon(offer.day, zone))
                        if (current.items.singleOrNull { it.slotKey == slot.slotKey } != slot) {
                            throw SaidRefusal("The schedule changed. Check the dose again")
                        }
                        val programId = store.activeSchedules().firstOrNull { it.id == slot.scheduleId }?.programId
                        val draft = action.pastDraft(requestId, programId.orEmpty())
                        store.saveAsStack(listOf(StackDose(draft)), requestId, zone)
                    }
                }
                pastFormId = UUID.randomUUID().toString()
                if (answer.status == "REPLAYED") {
                    doseConfirmationMessage = "Already logged"
                } else {
                    val receipt = answer.receipt
                    restoredDays = restoredDays + dayKey
                    doseConfirmationMessage = "Restored $summary on $dayKey"
                    val db = CoreBiohack.defaultDbPath(context.applicationContext)
                    val undoReceipt = UndoableCommitReceipt(
                        receiptId = receipt.stackCaptureId,
                        dayKey = dayKey,
                        committedAtEpochMs = receipt.commitUtcMs,
                        summaryLabel = "Restored $summary",
                        insertedDoseIds = receipt.insertedDoseIds,
                        insertedFoodIds = emptyList(),
                        toastCreatedUptimeMs = android.os.SystemClock.elapsedRealtime(),
                    ).also { r ->
                        r.boundRollback = { nowMs, _ ->
                            action.live(admission) {
                                IntakeCommitExecutor.mapStackUndoOutcome(
                                    IntakeCommitExecutor.undoStackBatchAuthoritative(db, receipt.stackCaptureId, zone, nowUtcMs = nowMs),
                                )
                            }.also { outcome ->
                                if (outcome is IntakeUndoResult.Undone) {
                                    restoredDays = restoredDays - r.dayKey
                                    JournalStore.noteDoseJournalChanged()
                                }
                            }
                        }
                    }
                    publishUndo(undoReceipt)
                }
                JournalStore.noteDoseJournalChanged()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                offer.releaseAfterRefusal()
                doseConfirmationMessage = doseNotSaved(e, nameVial = slot::vialNamed) { slot.compoundName } ?: notSavedWords(e)
            } finally {
                refreshTick++
            }
        }
    }

    fun commitScheduled(sug: PkScheduledDoseSuggestion) {
        if (currentOffers !== offers || pending != null) return
        if (!uiState.isToday || sug.slot?.needsVial == true) pending = sug
        else saveScheduled(sug, GooseTimeChoice.Now)
    }

    /** It goes at once. The notice names it, and Undo is there for 15 minutes. */
    fun deleteSchedule(id: String) {
        val compoundId = (uiState.snapshot24h?.activeSchedules.orEmpty() + listOfNotNull(overlayData?.overlay?.activeSchedule))
            .firstOrNull { it.id == id }?.compoundId.orEmpty()
        val name = formatConsumerCompoundName(
            compoundId, (uiState.snapshot24h?.allCompounds ?: ClinicalCatalog.ALL).firstOrNull { it.id.equals(compoundId, ignoreCase = true) }?.name ?: compoundId,
        )
        scope.launch {
            val at = GooseSessionClocks.current().nowMs()
            try {
                JournalStore.mutateBiohackStore(context) { it.deleteSchedule(id) }
                JournalUndo.announce(context, notices, zone, title = GooseFormatter.deletedProgram(name)) { it.madeAtMs >= at && it.kind.endsWith(".deleted") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                doseConfirmationMessage = notSavedWords(e)
            }
            refreshTick++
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

    fun openSupply(entry: String) {
        val pushSupply = latestOpenSupply
        if (asTab && pushSupply != null) pushSupply(listOf(entry))
        else supplyTrail = listOf(entry)
    }

    fun openVials() = openSupply(SupplyPage.Vials.name)

    fun openLibrary() = openPage(GoosePkTab.LEDGER_SCHEDULES)

    fun goBack() {
        if (activeTab == GoosePkTab.BODY_LOAD_24H && door2Mode == DOOR2_MODE_PROGRAMS) {
            if (door2ProgramId != null) door2ProgramId = null else door2Mode = DOOR2_MODE_NOW
            return
        }
        val previous = pageTrail.lastOrNull()?.let(::decodePkPageTrailEntry) ?: run { onBack(); return }
        pageTrail = pageTrail.dropLast(1)
        if (previous.second != activeDate) {
            pendingUndoReceipt = null
            doseConfirmationMessage = null
        }
        activeTab = previous.first
        activeDate = previous.second
    }

    BackHandler(enabled = (pageTrail.isNotEmpty() || !showsDay) && sheetRequest == null) { goBack() }

    LaunchedEffect(selectedDate) {
        if (selectedDate == syncedDate) return@LaunchedEffect
        syncedDate = selectedDate
        if (pageTrail.isEmpty()) activeDate = selectedDate
    }

    val handledReselect = remember { reselectSignal }
    LaunchedEffect(reselectSignal) {
        if (reselectSignal == handledReselect) return@LaunchedEffect
        val root = pageTrail.firstOrNull()?.let(::decodePkPageTrailEntry)
        pageTrail = emptyList()
        door2Mode = DOOR2_MODE_NOW
        door2ProgramId = null
        openCompound = null
        supplyTrail = emptyList()
        if (root != null) {
            activeTab = root.first
            activeDate = root.second
        }
        if (root != null) listState.scrollToItem(0) else pageList.animateScrollToItem(0)
    }

    val snap24h = uiState.snapshot24h
    val loggedCompoundIds = remember(snap24h?.allCompounds, uiState.allDoses) {
        resolveLoggedCompoundIds(uiState.allDoses, snap24h?.allCompounds ?: ClinicalCatalog.ALL)
    }
    val chart24hModel = remember(snap24h, zone) {
        snap24h?.let { buildPk24hChartModel(it, emptySet(), zone) }
    }
    val honestyCards = remember(snap24h, uiState.linkedBiomarkers, loggedCompoundIds, zone) {
        if (snap24h != null) {
            buildPkHonestyCards(snap24h.allCompounds, snap24h.curvesByCompoundId, snap24h.todayDoses, uiState.linkedBiomarkers, zone, loggedCompoundIds)
        } else emptyList()
    }
    val overlayCompounds = remember(snap24h?.allCompounds, uiState.allDoses) {
        selectLoggedOverlayCompounds(snap24h?.allCompounds ?: ClinicalCatalog.ALL, uiState.allDoses)
    }
    val ledgerDerived = remember(snap24h?.allCompounds, uiState.inventory, doseWikiExpanded, doseWikiQuery) {
        buildPkLedgerDerivedState(snap24h?.allCompounds ?: ClinicalCatalog.ALL, uiState.inventory, doseWikiExpanded, doseWikiQuery)
    }
    val isToday = uiState.isToday && activeDate == logicalDayNow(zone)
    val massSystem = UnitPrefs.system(context)
    val door2Src = remember(uiState, zone, massSystem) { JournalSources.fromLive(uiState, zone, massSystem) }
    val door2Cards = remember(door2Src) { JournalPage.programCards(door2Src) }
    val door2Programs = activeTab == GoosePkTab.BODY_LOAD_24H && !showsDay
    val primaryProgramCard = door2Cards.firstOrNull()
    val primaryProgramSchedule = remember(primaryProgramCard?.id, snap24h?.activeSchedules) {
        primaryProgramCard?.let { pc ->
            snap24h?.activeSchedules.orEmpty().firstOrNull { it.id == pc.id || it.programId == pc.id }
        }
    }
    var programsHorizon by remember(primaryProgramSchedule?.id, door2Src.nowEpochSec) {
        mutableStateOf<ProgramHorizonSpec?>(null)
    }
    LaunchedEffect(door2Programs, primaryProgramSchedule?.id, door2Src.nowEpochSec, uiState.allDoses.size) {
        if (!door2Programs) return@LaunchedEffect
        val sched = primaryProgramSchedule ?: run {
            programsHorizon = null
            return@LaunchedEffect
        }
        val zoneRecord = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(door2Src.nowEpochSec))
        val fromDay = activeDate.minusDays(28L)
        val toDay = fromDay.plusDays(84L)
        val confirmed = uiState.allDoses.filter {
            JournalPage.canonical(it.compoundId) == JournalPage.canonical(sched.compoundId) &&
                it.takenAtEpochSec <= door2Src.nowEpochSec
        }
        val preview = try {
            CoreBiohack.programHorizonDraftPreview(
                zone = zoneRecord,
                scheduleJson = CoreGooseWire.encode(CoreGooseWire.ScheduleRecord.of(sched)),
                confirmedDosesJson = JournalPage.dosesToCoreJson(confirmed),
                fromDayIso = fromDay.toString(),
                toDayIso = toDay.toString(),
                asOfEpochSec = door2Src.nowEpochSec,
                stepSec = 3_600L,
            )
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            null
        }
        val phaseDays = try {
            if (GooseSampleSandbox.isSampleActive(context)) emptyList()
            else SchedulePhaseReads.load(CoreBiohack.defaultDbPath(context.applicationContext), sched, fromDay, toDay, door2Src.nowEpochSec, zone)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            emptyList()
        }
        programsHorizon = preview?.let {
            JournalPage.programHorizonSpecFromPreview(
                id = "programs.horizon.${sched.id}",
                title = JournalPage.shortName(sched.compoundId),
                preview = it,
                asOfEpochSec = door2Src.nowEpochSec,
                zone = zone,
                phaseDays = phaseDays,
            )
        }
    }
    val programsHeatmap = remember(door2Src.adherence, restoredDays) {
        JournalPage.programHorizonHeatmapSpec(door2Src.adherence, restoredDays = restoredDays, fillWidth = true)?.first
    }
    val programVials = remember(door2Src) { JournalPage.vialLines(door2Src) }
    val expiredProgramVials = programVials.filter { "Expired" in it.flags }
    val programTakenSummary = JournalPage.adherenceRatioText(door2Src.adherence)
    val programRatio90d = programTakenSummary?.let { "90d: $it" }
    val programCadenceLabel = primaryProgramSchedule?.steps?.firstOrNull()?.let { st ->
        val startClock = JournalFormat.clock(primaryProgramSchedule.startEpochSec, zone)
        if (st.intervalHours >= 168.0) "Weekly · $startClock"
        else "Daily · $startClock"
    }
    fun selectDay(day: LocalDate) {
        pendingUndoReceipt = null
        doseConfirmationMessage = null
        activeDate = day
        pageTrail = pageTrailOnDay(pageTrail, day)
        onSelectDate?.invoke(day)
    }
    // A day picked in the calendar is the day everywhere: this page, the pages behind it, Today and Food.
    fun jumpToDay(day: LocalDate) {
        val root = pageTrail.firstOrNull()?.let(::decodePkPageTrailEntry)?.first
        selectDay(day)
        door2Mode = DOOR2_MODE_NOW
        door2ProgramId = null
        if (root == GoosePkTab.BODY_LOAD_24H) {
            pageTrail = emptyList()
            activeTab = GoosePkTab.BODY_LOAD_24H
        } else openPage(GoosePkTab.BODY_LOAD_24H, day)
    }
    val compound = openCompound
    if (compound != null) {
        fun close() {
            if (compound == directCompoundId) onBack() else openCompound = null
        }
        BackHandler { close() }
        DoseCompoundPage(compound, activeDate, onBack = ::close, onOpenDose = onOpenDoseDetail, links = links)
        return
    }

    val isStandaloneSupply = !asTab && initialSupply.isNotEmpty()
    val stepSupply: (List<String>) -> Unit = { next ->
        if (next.isEmpty() && isStandaloneSupply) onBack() else supplyTrail = next
    }
    val openDayFromSupply: (LocalDate) -> Unit = { day ->
        if (isStandaloneSupply && onOpenDosesDay != null) onOpenDosesDay(day)
        else {
            supplyTrail = emptyList()
            jumpToDay(day)
        }
    }

    if (supplyTrail.isNotEmpty()) SupplyPages(
        supplyTrail, stepSupply,
        SupplyLinks(
            log = { id, missed ->
                if (missed != null) selectDay(missed.day)
                sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE, compoundId = id, missed = missed)
            },
            logRecipe = null,
            program = { schedule, compound -> sheetRequest = PkSheetRequest(mode = PkSheetMode.SCHEDULE, compoundId = compound, scheduleId = schedule) },
            openDay = openDayFromSupply, openDose = { id, day -> onOpenDoseDetail?.invoke(id, day.toEpochDay()) }, openCompound = { openCompound = it },
        ),
    ) else if (showsDay) JournalDosesPage(
        date = activeDate, listState = listState,
        actions = JournalDosesActions(
            back = onBack.takeIf { !asTab }, select = ::selectDay,
            openDose = { id, day -> onOpenDoseDetail?.invoke(id, day.toEpochDay()) }, openCompound = { openCompound = it },
            logDose = { sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE, compoundId = it) },
            openBodyResponse = { doses ->
                bodyResponseCompoundId(doses)?.let {
                    overlayCompoundManuallySelected = true
                    overlayCompoundId = it
                }
                openPage(GoosePkTab.MG_OVERLAY_30_90)
            },
            // The library has the list of the schedules.
            openSchedule = ::openLibrary, openVials = ::openVials,
            openPrograms = { id -> openSupply(if (id == null) SupplyPage.Programs.name else SupplyPage.Program.of(id)) },
            openCalendar = { openSupply(SupplyPage.Calendar.name) }, openRecipes = { openSupply(SupplyPage.Recipes.name) }, openWeek = onOpenWeek?.let { open -> { open(activeDate) } }, openBloodMarkers = onOpenBiomarkers,
            openBedtime = links.openBedtime,
        ),
    ) else Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceCanvas)
            .statusBarsPadding(),
    ) {
        GooseBar(
            mode = BarMode.Top(back = Action("back", "Back")),
            title = if (activeTab == GoosePkTab.CALENDAR) {
                // Two lines, never truncated: what the page is, then the month in view.
                Core14Type.Title("Dose Calendar", JournalFormat.monthYear(calendarState.month.atDay(1)), sizeSp = 22)
            } else {
                Core14Type.Title(if (door2Programs) "Programs" else pkPageTitle(activeTab), if (door2Programs) "" else pkPageSubtitle(activeTab, activeDate), sizeSp = 22)
            },
            leading = {},
            trailing = {
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4), verticalAlignment = Alignment.CenterVertically) {
                    if (!asTab) {
                        GooseOrb(
                            OrbSpec(OrbSpec.Kind.Action, "+", Action("log_dose", "Log dose")),
                            send = { sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE) },
                        )
                    }
                    GooseOrb(
                        OrbSpec(OrbSpec.Kind.Action, "•••", Action("more_settings", "Settings")),
                        send = { showReminderSettings = true },
                    )
                }
            },
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
            send = { ev ->
                if (ev.command is Event.Command.Pop) goBack()
            },
        )
        if (activeTab == GoosePkTab.CALENDAR) {
            // The calendar's bar prints the month, so this line is not a repeat of it (every other page's bar prints it).
            Text(
                text = pkPageSubtitle(activeTab, activeDate),
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
            )
        }
        GooseScreen(
            listState = pageList,
            modifier = Modifier.weight(1f),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = GooseScrollDockClearance),
        ) {
            doseConfirmationMessage?.let { dosesStatusItem(it) }
            if (door2Programs) {
                val openProgram = door2ProgramId
                if (openProgram != null) {
                    door2ProgramsHeading(count = null)
                    programDetailItems(
                        programId = openProgram,
                        src = door2Src,
                        schedules = snap24h?.activeSchedules.orEmpty(),
                        compounds = snap24h?.allCompounds ?: ClinicalCatalog.ALL,
                        doses = uiState.allDoses,
                        onBack = { door2ProgramId = null },
                        onOpenDay = { day -> jumpToDay(day) },
                        onReconstitute = { sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE, supplyTab = PkReconstitutionSheetTab.VIAL_U100) },
                        onEditSchedule = {
                            val s = snap24h?.activeSchedules.orEmpty().firstOrNull { it.id == openProgram || it.programId == openProgram }
                            if (s != null) sheetRequest = PkSheetRequest(mode = PkSheetMode.SCHEDULE, compoundId = s.compoundId, scheduleId = s.id)
                        },
                        onOpenCalendar = { openSupply(SupplyPage.Calendar.name) },
                    )
                } else {
                    door2ProgramItems(
                        cards = door2Cards,
                        onOpenProgram = { door2ProgramId = it },
                        onOpenStudio = { sheetRequest = PkSheetRequest(mode = PkSheetMode.SCHEDULE) },
                        onOpenVialBench = ::openVials,
                        onOpenCalendar = { openSupply(SupplyPage.Calendar.name) },
                        horizonSpec = programsHorizon,
                        adherenceSpec = programsHeatmap,
                        recipeSummary = uiState.journalCore.stackRecipes.takeIf { it.isNotEmpty() }?.joinToString(" · ") { it.name },
                        onOpenRecipes = { openSupply(SupplyPage.Recipes.name) },
                        vialSummary = vialsInWords(programVials),
                        // The draw is one vial's. With several there is no one draw to show.
                        vialDrawBadge = drawableVials(programVials).singleOrNull()?.draw?.substringBefore(" ·"),
                        expiredAlertSummary = expiredProgramVials.takeIf { it.isNotEmpty() }?.joinToString(", ") { v ->
                            listOfNotNull(v.title, v.useBy).joinToString(" · ")
                        },
                        onOpenExpiredLot = ::openVials,
                        programHeroReadout = programTakenSummary,
                        ratioPillLabel = programRatio90d,
                        cadenceLabel = programCadenceLabel,
                        stepNote = primaryProgramCard?.phase?.takeIf(String::isNotBlank)?.let { "Active · $it" } ?: "Advances on confirmed doses",
                    )
                }
            }
            when (activeTab) {
                GoosePkTab.BODY_LOAD_24H -> Unit
                GoosePkTab.MG_OVERLAY_30_90 -> {
                    val overlaySnap = overlayData?.overlay
                    val activeSchedule = overlaySnap?.activeSchedule?.let { sched ->
                        val step = uiState.due?.states?.get(sched.id)
                        ActiveScheduleCard(
                            sched, step?.stepLabel, step?.stepProgress(),
                            uiState.scheduledSuggestions.firstOrNull {
                                it.scheduleId == sched.id && it.slot?.slotKey in offers &&
                                    (if (uiState.isToday) isToday && it.canTakeNow else it.isDue)
                            },
                            pastDay = activeDate.takeUnless { uiState.isToday },
                        )
                    }
                    substancesOverlayItems(
                        overlayCompounds = overlayCompounds,
                        overlaySnapshot = overlaySnap,
                        read = if (uiState.loading) OverlayRead.Loading else overlayRead,
                        selectedCompoundId = overlayCompoundId,
                        onSelectCompound = {
                            overlayCompoundManuallySelected = true
                            overlayCompoundId = it
                            com.noop.ui.presenter.GooseActiveFocus.focusCompound(it, com.noop.ui.presenter.GooseDoor.Journal)
                        },
                        window = overlayWindow,
                        onSelectWindow = { overlayWindow = it },
                        metric = overlayMetric,
                        onSelectMetric = { overlayMetric = it },
                        showForecast = showForecast,
                        onToggleForecast = { showForecast = it },
                        dayContextTagsByIso = overlayData?.dayContextTagsByIso.orEmpty(),
                        revision = refreshTick.toLong(),
                        zoneId = zone.id,
                        activeSchedule = activeSchedule,
                        onConfirmScheduled = ::commitScheduled,
                        onLogAtAnotherTime = { sheetRequest = PkSheetRequest(PkSheetMode.LOG_DOSE, compoundId = it.compoundId) },
                        onDeleteSchedule = ::deleteSchedule,
                        honestyCards = honestyCards,
                        onOpenBiomarkers = onOpenBiomarkers,
                        onLogDose = { sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE) },
                        nights = { id, name -> DoseNightsDistribution(id, name, overlayNights) },
                    )
                }
                GoosePkTab.CALENDAR -> {
                    item(key = "door2_adherence", contentType = "door2_adherence") {
                        val selectedDateObj = door2AdherenceDay?.let(LocalDate::parse) ?: calendarState.selectedDay
                        val selectedDrawer = remember(door2Src, selectedDateObj) {
                            selectedDateObj?.let { JournalPage.dayDrawer(door2Src, it) }
                        }
                        val selectedStatus = selectedDrawer?.lines?.toMap()?.get("Status")
                        val priorCompleted = remember(door2Src, selectedDateObj) {
                            door2Src.adherence?.days
                                ?.filter { selectedDateObj != null && LocalDate.parse(it.dayIso).isBefore(selectedDateObj) && it.takenCount > 0 }
                                ?.maxByOrNull { it.dayIso }
                                ?.let { "Prior slot · ${JournalFormat.monthDay(LocalDate.parse(it.dayIso))}" }
                        }
                        JournalAdherenceCalendar(
                            src = door2Src,
                            grid = remember(door2Src) { JournalPage.adherenceGrid(door2Src) },
                            selected = selectedDateObj,
                            onSelectDay = { door2AdherenceDay = it.toString(); calendarState = calendarState.copy(selectedDay = it) },
                            onLogMissed = { day -> selectDay(day); sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE) },
                            onJumpToDay = { day -> jumpToDay(day) },
                            restoredDays = restoredDays,
                            selectedStatusLabel = selectedStatus,
                            priorSlotLabel = priorCompleted,
                            onOpenLoggedDoses = { jumpToDay(selectedDateObj ?: activeDate) },
                        )
                    }
                    item(key = "pk_calendar_grid", contentType = "pk_calendar_grid") {
                    val allCompounds = snap24h?.allCompounds ?: ClinicalCatalog.ALL
                    val schedules = snap24h?.activeSchedules.orEmpty()
                    val effectiveCalendarDoses = calendarWindowDoses ?: uiState.allDoses
                    val calModel = remember(calendarState.month, calendarState.filterIds, effectiveCalendarDoses, schedules, allCompounds, zone) {
                        buildPkCalendarMonthModel(calendarState.month, effectiveCalendarDoses, schedules, allCompounds, calendarState.filterIds, zone)
                    }
                    SubstancesCalendarView(
                        model = calModel,
                        selectedDay = calendarState.selectedDay,
                        allCompounds = allCompounds,
                        inventory = uiState.inventory,
                        zone = zone,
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
                        onJumpToDay = { day -> jumpToDay(day) },
                        onOpenDoseDetail = onOpenDoseDetail,
                        onOpenReconstitutionSheet = { cid ->
                            sheetRequest = PkSheetRequest(
                                mode = PkSheetMode.LOG_DOSE,
                                compoundId = cid,
                                supplyTab = if (cid != null) PkReconstitutionSheetTab.SUPPLY else PkReconstitutionSheetTab.VIAL_U100,
                            )
                        },
                    )
                    }
                }
                GoosePkTab.LEDGER_SCHEDULES -> {
                    substancesLibraryItems(
                    snap24h = snap24h,
                    chart24hModel = chart24hModel,
                    lowSupplyItems = uiState.lowSupplyItems,
                    scheduledSuggestions = uiState.scheduledSuggestions.filter { it.slot?.slotKey in offers },
                    isToday = isToday,
                    ledgerDerived = ledgerDerived,
                    doseWikiQuery = doseWikiQuery,
                    zone = zone,
                    onOpenSupply = { cid -> sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE, compoundId = cid, supplyTab = PkReconstitutionSheetTab.SUPPLY) },
                    onConfirmScheduled = ::commitScheduled,
                    onOpenSheet = { sheetRequest = it },
                    onDeleteSchedule = ::deleteSchedule,
                    onToggleDoseWiki = { if (ledgerDerived.showDoseWikiRows) { doseWikiExpanded = false; doseWikiQuery = "" } else doseWikiExpanded = true },
                    onDoseWikiQueryChange = { q -> doseWikiQuery = q; if (q.isNotBlank()) doseWikiExpanded = true },
                    )
                }
            }
        }

        val activeUndo = if (onShowUndo == null) resolveActiveDayUndoReceipt(pendingUndoReceipt, activeDate.toString()) else null
        if (activeUndo != null) {
            SubstancesUndoFooter(
                receipt = activeUndo,
                onUndone = { pendingUndoReceipt = null; JournalStore.noteDataChanged(); refreshTick++ },
                onExpired = { pendingUndoReceipt = null },
            )
        } else if (onShowUndo == null) {
            DoseTakenUndo(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8))
        }
    }

    pending?.let { sug ->
        val slot = sug.slot ?: return@let
        val offer = offers[slot.slotKey] ?: return@let
        if (offer.today) {
            ScheduledVialChoice(sug, dismiss = { pending = null }) { chosen ->
                if (pending === sug) {
                    pending = null
                    saveScheduled(chosen, GooseTimeChoice.Now)
                }
            }
        } else {
            PastDoseTime(sug, offer.day, zone, dismiss = { pending = null }) { time ->
                if (pending === sug) {
                    pending = null
                    saveScheduled(sug, time)
                }
            }
        }
    }

    sheetRequest?.takeIf { !uiState.loading }?.let { activeSheet ->
        val missed = activeSheet.missed
        if (missed != null && (missed.day != activeDate || missed.zoneId != zone.id || missed.generation != generation ||
                missed.slot.compoundId != activeSheet.compoundId || missed.spec.id != missed.slot.compoundId ||
                admission?.isSampleMode != false)) {
            LaunchedEffect(activeSheet) {
                sheetRequest = null
                notices?.show(title = "The calendar changed. Open the dose again.")
            }
            return@let
        }
        val recentIds = remember(snap24h?.todayDoses, snap24h?.curvesByCompoundId) {
            buildSet { snap24h?.todayDoses?.forEach { add(it.compoundId) }; snap24h?.curvesByCompoundId?.keys?.let(::addAll) }
        }
        val activeEditingSchedule = remember(activeSheet.scheduleId, snap24h?.activeSchedules) {
            activeSheet.scheduleId?.let { sid -> snap24h?.activeSchedules.orEmpty().firstOrNull { it.id == sid } }
        }
        DoseCaptureDeck(
            isSample = GooseSampleSandbox.isSampleActive(context),
            selectedDate = activeDate,
            zone = zone,
            allCompounds = snap24h?.allCompounds ?: ClinicalCatalog.ALL,
            overrides = snap24h?.overrides.orEmpty(),
            scheduledSuggestions = uiState.scheduledSuggestions,
            initialMode = activeSheet.mode,
            initialCompoundId = activeSheet.compoundId,
            missed = missed,
            editingDose = activeSheet.editingDose,
            editingSchedule = activeEditingSchedule,
            recentCompoundIds = recentIds,
            savedPresets = uiState.presets,
            inventoryByCompoundId = ledgerDerived.invByCompoundId,
            initialSupplyTab = activeSheet.supplyTab,
            onOpenReconstitutionSheet = { cid, tab -> sheetRequest = PkSheetRequest(mode = PkSheetMode.LOG_DOSE, compoundId = cid, supplyTab = tab) },
            onCommittedReceipt = { receipt ->
                doseConfirmationMessage = null
                if (onShowUndo != null) {
                    onShowUndo(receipt)
                } else if (receipt.originDayKey == activeDate.toString()) {
                    pendingUndoReceipt = receipt
                }
                refreshTick++
            },
            writeState = writeState,
            onDismiss = { if (writeState != DoseWriteState.Pending) sheetRequest = null },
            onSaveDose = { dose ->
                val wasEditing = activeSheet.editingDose != null
                if (GooseSampleSandbox.isSampleActive(context)) {
                    val admission = NoopApplication.writerAdmissionOrNull(context)
                    val saved = if (wasEditing) {
                        admission?.upsertSampleDose(dose.toProcessSampleDose())
                    } else {
                        val ps = dose.toProcessSampleDose()
                        admission?.logSampleDose(
                            compoundId = ps.compoundId,
                            label = ps.label,
                            amountMg = ps.amountMg,
                            takenAtEpochSec = ps.takenAtEpochSec,
                            doseAmount = ps.doseAmount,
                            doseUnitWire = ps.doseUnitWire,
                            routeWire = ps.routeWire,
                            formulationWire = ps.formulationWire,
                            fedStateWire = ps.fedStateWire,
                            halfLifeHours = ps.halfLifeHours,
                            overrideHalfLifeHours = ps.overrideHalfLifeHours,
                            doseUnknown = ps.doseUnknown,
                            note = ps.note,
                            scheduleId = ps.scheduleId,
                            scheduleSlotKey = ps.scheduleSlotKey,
                        )
                    }
                    if (saved != null) {
                        val amount = dose.journalQuantity?.toString() ?: if (dose.doseUnknown) "unrecorded" else GooseFormatter.amount(dose.doseAmount, dose.doseUnit).text
                        val label = formatConsumerCompoundName(dose.compoundId, dose.compoundName)
                        doseConfirmationMessage = if (wasEditing) "Updated $label · $amount" else "Logged $label · $amount"
                        sheetRequest = null
                        JournalStore.noteDoseJournalChanged()
                        refreshTick++
                    } else {
                        writer.rejectReadOnlySample("Sample Mode dose could not be saved.")
                    }
                } else {
                    scope.launch {
                        writer.submit({ JournalStore.saveDoseLive(context, dose, wasEditing) }) {
                            val amount = dose.journalQuantity?.toString() ?: if (dose.doseUnknown) "unrecorded" else GooseFormatter.amount(dose.doseAmount, dose.doseUnit).text
                            val label = formatConsumerCompoundName(dose.compoundId, dose.compoundName)
                            doseConfirmationMessage = if (wasEditing) "Updated $label · $amount" else "Logged $label · $amount"
                            sheetRequest = null
                            refreshTick++
                        }
                    }
                }
            },
            onDeleteDose = { id -> deleteDose(id, false) },
            onJournalOnly = activeSheet.editingDose?.let { dose -> { deleteDose(dose.id, true) } },
            onSaved = { refreshTick++ },
        )
    }
    if (showReminderSettings) DoseReminderSettings(onDismiss = { showReminderSettings = false })
}

/** A Doses day with nothing to draw: `No doses on <day>`, one line of why, and `Log dose`. */
@Composable
internal fun DosesEmptyDay(day: LocalDate, onLogDose: () -> Unit) {
    val tokens = GooseTheme.tokens
    GooseSurface(
        tier = Tier.Slab,
        wash = Wash.None,
        cornerMark = false,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S16).testTag(SUBSTANCES_EMPTY_DAY_TAG),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Text("No doses on ${formatDayLabel(day)}", style = GooseType.CardTitle.copy(color = tokens.contentPrimary))
            Text("Nothing logged or carried over.", style = GooseType.Body.copy(color = tokens.contentSecondary))
            GoosePill(
                PillSpec(PillSpec.Kind.Primary, listOf(Action("empty_log_dose", "Log dose"))),
                send = { onLogDose() },
            )
        }
    }
}

/** The overlay's schedule: the step the core says it is in, and its open slot today when it has one. */
internal data class ActiveScheduleCard(
    val schedule: DoseSchedule,
    val stepLabel: String?,
    val progress: String?,
    val slot: PkScheduledDoseSuggestion?,
    val pastDay: LocalDate? = null,
) {
    fun stepLine(name: String): String = listOfNotNull(name, stepLabel).joinToString(" · ")
    fun statusLine(): String =
        listOfNotNull(progress, "${schedule.steps.size} step${if (schedule.steps.size == 1) "" else "s"}").joinToString(" · ")
}

/** Where the read of the 30 to 90 days page stands, so a page with nothing to draw says which it is. */
internal enum class OverlayRead { Loading, Failed, Done }

/** What stands where the chart would, and why. */
internal fun overlayMissingWords(read: OverlayRead, compound: String?): String = when {
    read == OverlayRead.Loading -> "Reading the last days"
    compound == null -> "Choose a compound"
    read == OverlayRead.Failed -> "Could not read $compound. Go back and open this page again"
    else -> "No levels of $compound in these days"
}

internal fun LazyListScope.substancesOverlayItems(
    overlayCompounds: List<PkCompoundSpec>,
    overlaySnapshot: PkOverlaySnapshot?,
    read: OverlayRead,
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
    activeSchedule: ActiveScheduleCard?,
    onConfirmScheduled: (PkScheduledDoseSuggestion) -> Unit,
    onLogAtAnotherTime: (PkScheduledDoseSuggestion) -> Unit,
    onDeleteSchedule: (String) -> Unit,
    honestyCards: List<PkHonestyCardModel>,
    onOpenBiomarkers: (() -> Unit)?,
    onLogDose: () -> Unit,
    /** What the core says of the nights after a dose of the chosen compound. */
    nights: @Composable (String, String) -> Unit,
) {
    if (overlayCompounds.isEmpty()) {
        item(key = "pk_overlay_empty", contentType = "pk_overlay_empty") {
            GooseSurface(
                tier = Tier.Slab,
                wash = Wash.None,
                cornerMark = false,
                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
            ) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    Text("30d–90d trends", style = GooseType.RowTitle.copy(color = GooseTheme.tokens.contentPrimary))
                    Text(
                        // Nothing logged is not known until the doses are read.
                        text = if (read == OverlayRead.Loading) "Reading the last days" else "Log a recurring compound to see 30d–90d trends",
                        style = GooseType.Body.copy(color = GooseTheme.tokens.contentSecondary),
                    )
                    GoosePill(
                        model = PillSpec(PillSpec.Kind.Primary, listOf(Action("log_dose", "+ Log dose"))),
                        send = { onLogDose() },
                    )
                }
            }
        }
        return
    }

    item(key = "pk_overlay_chart", contentType = "pk_overlay_chart") {
        SubstancesOverlayMainView(
            snapshot = overlaySnapshot,
            read = read,
            selectableCompounds = overlayCompounds,
            selectedCompoundId = selectedCompoundId,
            onSelectCompound = onSelectCompound,
            window = window,
            onSelectWindow = onSelectWindow,
            metric = metric,
            onSelectMetric = onSelectMetric,
            showForecast = showForecast,
            onToggleForecast = onToggleForecast,
            dayContextTagsByIso = dayContextTagsByIso,
            revision = revision,
            zoneId = zoneId,
        )
    }

    overlayCompounds.firstOrNull { it.id.equals(selectedCompoundId, ignoreCase = true) }?.let { chosen ->
        item(key = "pk_overlay_nights", contentType = "pk_overlay_nights") {
            nights(chosen.id, formatConsumerCompoundName(chosen.id, chosen.name))
        }
    }

    if (activeSchedule != null && overlaySnapshot != null) {
        val schedule = activeSchedule.schedule
        val slot = activeSchedule.slot
        item(key = "pk_overlay_sched_card", contentType = "pk_sched_card") {
            GooseSurface(
                tier = Tier.Slab,
                wash = Wash.None,
                cornerMark = false,
                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
            ) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Active titration schedule", style = GooseType.RowTitle.copy(color = GooseTheme.tokens.contentPrimary))
                        GoosePill(
                            model = PillSpec(PillSpec.Kind.Destructive, listOf(Action("rem_sched", "Remove"))),
                            send = { onDeleteSchedule(schedule.id) },
                        )
                    }
                    Text(activeSchedule.stepLine(overlaySnapshot.compound.name), style = GooseType.Body.copy(color = GooseTheme.tokens.contentPrimary))
                    Text(activeSchedule.statusLine(), style = GooseType.Caption.copy(color = GooseTheme.tokens.contentSecondary))
                    if (slot != null) ScheduledDoseControl(slot, ZoneId.of(zoneId), activeSchedule.pastDay, onLogAtAnotherTime) {
                        onConfirmScheduled(slot)
                    }
                }
            }
        }
    }

    if (honestyCards.isNotEmpty()) {
        item(key = "pk_overlay_honesty_hdr", contentType = "section_header") {
            Text(
                text = "Saturation, tissue store & non-kinetic profiles",
                style = GooseType.Caption.copy(color = GooseTheme.tokens.contentTertiary),
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            )
        }
        itemsIndexed(
            items = honestyCards,
            key = { idx, c -> "pk_ov_honesty_${c.compoundId}_$idx" },
            contentType = { _, _ -> "pk_honesty_card" },
        ) { _, card ->
            OverlayHonestySummary(
                card = card,
                onOpenBiomarkers = if (card.kind == PkHonestyCardKind.TISSUE_STORE) onOpenBiomarkers else null,
            )
        }
    }
}

@Composable
internal fun SubstancesOverlayMainView(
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
    read: OverlayRead = OverlayRead.Done,
) {
    val tokens = GooseTheme.tokens
    var scrubEpochMs by remember(selectedCompoundId, window, metric, showForecast) { mutableStateOf<Long?>(null) }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        val measurement = metric.seriesLegendLabel
        val summary = snapshot?.overlay
        val facts = if (summary == null || summary.days.isEmpty()) emptyList() else {
            val count = summary.days.count { day ->
                val value = if (metric == PkBiometricMetric.HRV) day.hrvMs else day.restingHrBpm
                value?.isFinite() == true
            }
            listOf(com.noop.ui.TrendFact("Days measured", "$count of ${window.days}"))
        }
        com.noop.ui.LevelsPage(com.noop.ui.ExposureRead(
            window.days, selectableCompounds.map { com.noop.ui.TrendChoice(it.id, formatConsumerCompoundName(it.id, it.name)) },
            selectedCompoundId, measurement, facts,
        )) { intent ->
            when (intent) {
                is com.noop.ui.LevelsPageIntent.Window -> onSelectWindow(PkOverlayWindow.entries.first { it.days == intent.days })
                is com.noop.ui.LevelsPageIntent.Compound -> onSelectCompound(intent.id)
                com.noop.ui.LevelsPageIntent.Measurement ->
                    onSelectMetric(if (metric == PkBiometricMetric.HRV) PkBiometricMetric.RHR else PkBiometricMetric.HRV)
            }
        }
        Row {
            if (snapshot?.forecastTail != null) {
                Spacer(Modifier.height(GooseSpacing.S4))
                GoosePill(
                    model = PillSpec(
                        kind = PillSpec.Kind.Chip,
                        actions = listOf(Action("forecast_toggle", if (showForecast) "+14d on" else "+14d off", selected = showForecast)),
                    ),
                    send = { onToggleForecast(!showForecast) },
                )
            }
        }
        if (snapshot == null) {
            val chosen = selectableCompounds.firstOrNull { it.id.equals(selectedCompoundId, ignoreCase = true) }
            Text(
                overlayMissingWords(read, chosen?.let { formatConsumerCompoundName(it.id, it.name) }),
                style = GooseType.Body.copy(color = tokens.contentSecondary),
                modifier = Modifier.padding(vertical = GooseSpacing.S16),
            )
            return
        }
        if (snapshot.saturationTimeline != null) {
            val sat = snapshot.saturationTimeline
            val pct = sat.currentSaturationPct.roundToInt().coerceIn(0, 100)
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    Text("Intramuscular saturation · ${snapshot.compound.name}", style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
                    Text("$pct% estimated muscle saturation · Washout ~${sat.estimatedWashoutDays}d", style = GooseType.AxisTabular.copy(color = tokens.contentPrimary))
                    Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                        Box(Modifier.fillMaxWidth().padding(GooseSpacing.S12)) {
                            GooseMeter(
                                MeterSpec(
                                    mode = MeterSpec.Mode.Track,
                                    samples = listOf((pct / 100.0).coerceIn(0.0, 1.0)),
                                    domain = 0.0..1.0,
                                    signal = Signal.Neutral,
                                    colorOverride = GooseCompoundColors.forCompound(snapshot.compound.id, tokens),
                                    spoken = "$pct percent estimated saturation",
                                ),
                            )
                        }
                    }
                    GooseRow(
                        model = RowSpec(
                            mode = RowSpec.Mode.Compact,
                            title = "Model",
                            accessory = RowSpec.Accessory.Value("Saturation"),
                            disclosureDetail = "Intramuscular phosphocreatine saturation rather than plasma decay",
                        ),
                        leading = {},
                        trailing = {},
                    ) {}
                }
            }
            return
        }
        if (snapshot.nonKineticResult != null) {
            val nk = snapshot.nonKineticResult
            val biomarker = snapshot.linkedBiomarkerReading
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    Text("Non-kinetic compound · ${snapshot.compound.name}", style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
                    Text(
                        text = if (biomarker != null) {
                            "Latest ${biomarker.displayName}: ${biomarker.value.roundToInt()} ${biomarker.unit} (${biomarker.date})"
                        } else {
                            nk.linkedBiomarkerKey?.let { "Linked to Bloodwork ($it)" } ?: "Tracked by daily intake cadence"
                        },
                        style = GooseType.Body.copy(color = tokens.contentPrimary),
                    )
                    Text(text = nk.reason, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                }
            }
            return
        }

        val zone = remember(zoneId) { try { ZoneId.of(zoneId) } catch (_: Throwable) { ZoneId.systemDefault() } }
        val model = remember(snapshot, metric, showForecast, dayContextTagsByIso, revision, zone) {
            buildPkOverlayChartModel(
                snapshot = snapshot,
                metric = metric,
                showForecast = showForecast,
                dayContextTagsByIso = dayContextTagsByIso,
                zone = zone,
            )
        }
        val color = GooseCompoundColors.forCompound(snapshot.compound.id, tokens)
        val composite = remember(model, color, zone) { buildSubstanceOverlayComposite(model, color, zone) }
        val activeDayIdx = remember(scrubEpochMs, model.days) {
            val c = scrubEpochMs ?: return@remember null
            model.days.indices.minByOrNull {
                kotlin.math.abs(LocalDate.parse(model.days[it].dayIso).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli() - c)
            }
        }

        GooseSurface(tier = Tier.Instrument, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                        CoreText(
                            "EXPOSURE HISTORY \u00B7 ${window.label.uppercase()}",
                            role = GooseType.DiagnosticsMono,
                            color = tokens.coreInkTertiary,
                        )
                        CoreText(
                            snapshot.compound.name,
                            role = GooseType.CardTitle,
                            color = tokens.contentPrimary,
                        )
                    }
                    GooseBadgeTag(
                        text = window.label,
                        textColor = tokens.sigCaffeine,
                        mono = true,
                    )
                }
                GooseNumeral(
                    value = model.deltaFormatted.ifBlank { "\u2014" },
                    unit = model.metric.label,
                    type = Core14Type.Focal(32),
                    spoken = "${snapshot.compound.name} ${model.metric.label} delta ${model.deltaFormatted}",
                )
                val activeDay = activeDayIdx?.let { model.days.getOrNull(it) }
                if (activeDay != null) {
                    if (activeDay.contextTags.isNotEmpty()) {
                        DayContextTagsLine(tags = activeDay.contextTags, prefixLabel = "Also that day")
                    }
                    val bioText = activeDay.biometricValue?.takeIf { it.isFinite() && it > 0 }
                        ?.let { "${formatPlotYTick(it, model.metric.unit)} ${model.metric.unit}" } ?: "No data"
                    Text(
                        "${formatDayShort(activeDay.dayIso)} · ${model.metric.label} $bioText · Level ${com.noop.ui.journal.JournalFormat.level(activeDay.pkPeakCanonical)}",
                        style = GooseType.AxisTabular.copy(color = tokens.contentPrimary),
                    )
                }
                if (composite == null || composite.lanes.none { it.hasData }) {
                    Text("No levels or nights to draw in these days", style = GooseType.Body.copy(color = tokens.contentSecondary))
                } else composite.let { spec ->
                    Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                        Box(Modifier.fillMaxWidth().padding(GooseSpacing.S8)) {
                            GooseCompositePlot(spec = spec.copy(cursor = scrubEpochMs), modifier = Modifier.fillMaxWidth()) { ev ->
                                (ev.command as? Event.Command.Scrub)?.let { scrubEpochMs = it.epochMs }
                            }
                        }
                    }
                }
                // The core's words for the levels ahead, and for the doses that are in none of them.
                if (showForecast && snapshot.forecastTail != null) {
                    Text(model.forecastLabel, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                }
                if (!model.labelReferenceNote.isNullOrBlank()) {
                    Text(model.labelReferenceNote, style = GooseType.Caption.copy(color = tokens.contentTertiary))
                }
                GooseRow(
                    model = RowSpec(
                        mode = RowSpec.Mode.StatColumns,
                        columns = listOf(
                            RowSpec.Stat("Pre-start base", model.preStartBaseFormatted),
                            RowSpec.Stat("Current 14d", model.current14dFormatted),
                            RowSpec.Stat("Delta", model.deltaFormatted),
                        ),
                    ),
                    leading = {},
                    trailing = {},
                    send = {},
                )
            }
        }

        if (model.titrationMarkers.isNotEmpty()) {
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    Text("Titration steps", style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
                    model.titrationMarkers.forEach { m ->
                        Text("${formatDayShort(m.dayIso)} · ${m.summary}", style = GooseType.Caption.copy(color = tokens.contentSecondary))
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayHonestySummary(
    card: PkHonestyCardModel,
    onOpenBiomarkers: (() -> Unit)?,
) {
    val signal = when (card.kind) {
        PkHonestyCardKind.TISSUE_STORE -> Signal.Recovery
        PkHonestyCardKind.CREATINE_SATURATION -> Signal.Strain
        else -> Signal.Neutral
    }
    GooseSurface(
        tier = Tier.Slab,
        wash = Wash.Active(signal),
        cornerMark = false,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    ) {
        Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S4)) {
            GooseRow(
                model = RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = card.compoundName,
                    // The headline is a sentence. On the trailing edge it took the whole row, and the name beside it wrapped
                    // one letter to a line, many screens tall.
                    subtitle = listOf(card.headline, card.detail, card.footer).joinToString(" · "),
                    accessory = if (onOpenBiomarkers != null) RowSpec.Accessory.Value("Biomarkers ›") else RowSpec.Accessory.None,
                    action = onOpenBiomarkers?.let { Action("bio_${card.compoundId}", "Biomarkers") },
                ),
                leading = {},
                trailing = {},
                send = { onOpenBiomarkers?.invoke() },
            )
            card.progressFraction?.let { frac ->
                GooseMeter(
                    model = MeterSpec(
                        mode = MeterSpec.Mode.Track,
                        samples = listOf(frac.toDouble().coerceIn(0.0, 1.0)),
                        domain = 0.0..1.0,
                        signal = signal,
                        spoken = "${(frac * 100f).roundToInt()} percent",
                    ),
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                )
            }
        }
    }
}

internal fun weekLevels(snapshot: PkActiveWindowSnapshot, range: NamedWeekRange): List<WeekLevel> {
    val midnights = (0L..7L).map { range.monday.plusDays(it).atStartOfDay(range.zone).toEpochSecond() }
    return snapshot.activeCompounds.mapNotNull { item ->
        val samples = when (val curve = item.curve) {
            is PkCurveResult.SystemicMassCurve -> curve.points.map { it.epochSec to it.centralCanonical }
            is PkCurveResult.PhaseEnvelopeCurve -> curve.points.map { it.epochSec to it.centralCanonical }
            is PkCurveResult.EthanolBacCurve -> curve.points.map { it.epochSec to it.michaelisMentenGdL }
            else -> return@mapNotNull null
        }.filter { it.first in snapshot.windowStartEpochSec..snapshot.windowEndEpochSec }
        val peak = samples.maxOfOrNull { it.second }?.takeIf { it > 0 } ?: return@mapNotNull null
        val peaks = mutableMapOf<LocalDate, Double>()
        val points = samples.map { (ts, value) ->
            val date = Instant.ofEpochSecond(ts).atZone(range.zone).toLocalDate()
            val day = date.dayOfWeek.value - 1
            val fraction = (ts - midnights[day]).toFloat() / (midnights[day + 1] - midnights[day])
            peaks[date] = maxOf(peaks[date] ?: 0.0, value)
            Offset((day + fraction) / 7f, (value / peak).toFloat())
        }
        WeekLevel(
            compoundId = item.compoundId,
            name = formatConsumerCompoundName(item.compoundId, item.compoundName),
            points = points,
            peaks = peaks.mapValues { (_, value) ->
                when {
                    item.isEthanol -> "${com.noop.ui.journal.JournalFormat.level(value)} g/dL"
                    item.isPhaseEnvelope -> "${(100 * value).roundToInt()}% phase"
                    else -> formatCanonicalForUnit(value, requireNotNull(item.displayUnit))
                }
            },
        )
    }
}

@Composable
internal fun DoseWeekHost(
    sources: com.noop.data.NamedWeekSources?,
    week: NamedWeek?,
    range: NamedWeekRange,
    selected: LocalDate,
    today: LocalDate,
    inputs: GooseSnapshotKeyInputs,
    onSelect: (LocalDate) -> Unit,
    onBack: () -> Unit,
    onDose: (String, Long) -> Unit,
    onDay: (Long) -> Unit,
    onRetry: () -> Unit,
    headerSlot: (@Composable () -> Unit)? = null,
    namedWeekChromeSlot: @Composable (levels: List<WeekLevel>, history: Boolean, onHistory: (Boolean) -> Unit, onRetry: () -> Unit) -> Unit = { lvls, history, onHistory, retry ->
        NamedWeekPanel(week, selected, today, true, onSelect, retry, history, onHistory, levels = lvls)
    },
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var levels by remember(range, inputs.readerScope, inputs.biohackGeneration) { mutableStateOf<List<WeekLevel>?>(emptyList()) }
    var retry by remember { mutableIntStateOf(0) }
    var overlaps by remember(selected, inputs.readerScope) { mutableStateOf<RecoveryRead<DoseOverlaps>>(RecoveryRead.Loading) }
    LaunchedEffect(selected, range.zone, inputs, retry) { overlaps = RecoveryRead.of { DoseOverlaps.read(context, selected, range.zone) } }
    LaunchedEffect(owner, range, today, inputs, retry, week?.reading) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val reading = week?.reading ?: GooseSessionClocks.current().capture(range.zone)
            val end = minOf(range.endExclusiveSec - 1, reading.epochSec)
            val snapshot = readWeekLevels(context, range.startSec, end, range.monday, range.zone)
            if (inputs.weekReadIsCurrent()) levels = snapshot?.let { weekLevels(it, range) }
        }
    }
    SubstancesWeekContent(
        week = week,
        levels = levels,
        range = range,
        selected = selected,
        today = today,
        onSelect = onSelect,
        onBack = onBack,
        onDose = onDose,
        onDay = onDay,
        onRetry = { retry++; onRetry() },
        headerSlot = headerSlot,
        namedWeekChromeSlot = namedWeekChromeSlot,
        overlaps = overlaps,
        sources = sources,
    )
}

// The comparison treats any unconfirmed wake as pending. Only a successful read of a
// past morning without a session can explain the gap more precisely on this page.
private fun NamedWeek.missingSession(wake: LocalDate, today: LocalDate): String? =
    if (nightsFailure == null && wake < today && wake !in morningsByWake) "No sleep session recorded" else null

@Composable
internal fun SubstancesWeekContent(
    week: NamedWeek?,
    levels: List<WeekLevel>?,
    range: NamedWeekRange,
    selected: LocalDate,
    today: LocalDate,
    onSelect: (LocalDate) -> Unit,
    onBack: () -> Unit,
    onDose: (String, Long) -> Unit,
    onDay: (Long) -> Unit,
    onRetry: () -> Unit,
    headerSlot: (@Composable () -> Unit)? = null,
    namedWeekChromeSlot: @Composable (levels: List<WeekLevel>, history: Boolean, onHistory: (Boolean) -> Unit, onRetry: () -> Unit) -> Unit = { lvls, history, onHistory, retry ->
        NamedWeekPanel(week, selected, today, true, onSelect, retry, history, onHistory, levels = lvls)
    },
    /** The overlaps of the chosen day. */
    overlaps: RecoveryRead<DoseOverlaps> = RecoveryRead.Loading,
    sources: com.noop.data.NamedWeekSources? = null,
) {
    val dates = rememberGooseDateFormats()
    val tokens = GooseTheme.tokens
    var history by rememberSaveable { mutableStateOf(false) }
    var span by rememberSaveable { mutableIntStateOf(7) }
    var showNights by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = showNights) { showNights = false }

    if (showNights && week != null) {
        val nightsListState = rememberLazyListState()
        Column(Modifier.fillMaxSize().background(tokens.surfaceCanvas).statusBarsPadding()) {
            GooseBar(
                mode = BarMode.Top(Action("back_nights", "Back")),
                title = Core14Type.Title("Nights after logged days", dates.weekdayDayMonth(selected), sizeSp = 20),
                leading = {},
                trailing = {},
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                send = { showNights = false },
            )
            GooseScreen(ScreenMode.Utility, nightsListState) {
                item(key = "nights_rhr_comparison") {
                    GooseSurface(
                        tier = Tier.Slab,
                        wash = Wash.None,
                        cornerMark = false,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
                            Text(
                                "Resting heart rate · prior 8 weeks",
                                style = GooseType.RowTitle.copy(color = tokens.contentPrimary),
                                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                            )
                            val compounds = week.days[selected.dayOfWeek.value - 1].doses.distinctBy { it.compoundId }
                            for (dose in WeekEntryPage(compounds, selected.toEpochDay(), "Compounds")) {
                                val comparison = week.nightComparisons.getValue(dose.compoundId)
                                Text(
                                    formatConsumerCompoundName(dose.compoundId, dose.compoundName),
                                    style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                                )
                                val enough = comparison.loggedNights >= 5 && comparison.otherNights >= 5
                                fun rhr(value: Double?, count: Int): String {
                                    val n = weekCount(count, "night")
                                    return if (enough && value != null) "${GooseFormatter.heartRate(value).text} · $n" else n
                                }
                                GooseRow(
                                    RowSpec(RowSpec.Mode.Compact, "After a logged dose", accessory = RowSpec.Accessory.Value(rhr(comparison.loggedMean, comparison.loggedNights))),
                                    leading = {}, trailing = {}, send = {},
                                )
                                GooseRow(
                                    RowSpec(RowSpec.Mode.Compact, "After other days", accessory = RowSpec.Accessory.Value(rhr(comparison.otherMean, comparison.otherNights))),
                                    leading = {}, trailing = {}, send = {},
                                )
                                if (comparison.coLoggedNights > 0) {
                                    Text(
                                        "Other compounds were logged on ${comparison.coLoggedNights} of ${comparison.loggedNights} dose days.",
                                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                                    )
                                }
                                if (!enough) {
                                    Text(
                                        "Averages need 5 measured nights in each group.",
                                        style = GooseType.Caption.copy(color = tokens.contentTertiary),
                                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                                    )
                                }
                                Spacer(Modifier.height(GooseSpacing.S12))
                            }
                        }
                    }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize().background(tokens.surfaceCanvas).navigationBarsPadding()) {
        when {
            headerSlot != null -> headerSlot()
            history || week == null -> NamedWeekHeader("Substances", selected, range, today, onSelect, onBack)
            else -> GoosePageTopBar(
                title = "Substances",
                onBack = onBack,
                trailing = { NamedWeekArrows(selected, range, today, onSelect) },
            )
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            val entries = if (!history && week != null) {
                val query = com.noop.corebridge.DoseWeekQuery(selected, span, asOf = today)
                com.noop.corebridge.TrendsAdapter.nightsAfterDoses(query, week.morningsByWake)
            } else emptyList()
            if (!history && week != null) {
                val doses = week.dosesByDay
                val rows = entries.map { entry ->
                    val missing = week.missingSession(entry.wake, today)
                    val label = when {
                        week.nightsFailure != null -> "Not loaded"
                        missing != null -> "—"
                        entry.pending -> "Pending"
                        else -> entry.restingHrBpm?.let { GooseFormatter.heartRate(it).text } ?: "—"
                    }
                    val doseCount = if (week.dosesReadable) "${doses[entry.day].orEmpty().size} doses" else "Doses not loaded"
                    val note = listOfNotNull(doseCount, "Morning of ${dates.dayMonth(entry.wake)}", missing).joinToString(" · ")
                    com.noop.ui.TrendFact(dates.dayMonth(entry.day), label, note)
                }
                val logged = entries.asReversed().flatMap { entry -> doses[entry.day].orEmpty().map { entry.day to it } }
                val loggedRows = logged.map { (day, dose) ->
                    com.noop.ui.TrendFact(formatConsumerDoseTitle(dose), dates.dayMonth(day))
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                    val doseDates = GooseFormatter.dayRange(entries.first().day, entries.last().day, today)
                    com.noop.ui.DoseWeekPage(com.noop.ui.DoseWeekRead(span, rows, loggedRows, week.dosesReadable, doseDates)) { intent ->
                        when (intent) {
                            is com.noop.ui.DoseWeekPageIntent.Window -> span = intent.days
                            is com.noop.ui.DoseWeekPageIntent.Dose -> logged.getOrNull(intent.index)?.let { (day, dose) ->
                                onDose(dose.id, day.toEpochDay())
                            }
                        }
                    }
                }
            }
            if (!history && week != null) {
                GooseText(
                    "Calendar week · ${namedWeekSubtitle(range)}",
                    GooseType.RowTitle,
                    Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                )
            }
            namedWeekChromeSlot(levels.orEmpty(), history, { history = it }, onRetry)
            if (!history && week != null) {
                val index = selected.dayOfWeek.value - 1
                val day = week.days[index]
                GooseSurface(
                    tier = Tier.Slab,
                    wash = Wash.None,
                    cornerMark = false,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                ) {
                    Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
                        if (levels == null) {
                            GooseRow(
                                RowSpec(RowSpec.Mode.Compact, "Estimated levels unavailable", accessory = RowSpec.Accessory.Value("Retry"), action = Action("retry_week", "Retry")),
                                leading = {}, trailing = {}, send = { onRetry() },
                            )
                        }
                        if (day.doses.isNotEmpty() && sources == null) {
                            Text(
                                "Entries · ${day.doses.size}",
                                style = GooseType.Caption.copy(color = tokens.contentTertiary),
                                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                            )
                            val ordered = day.doses.sortedBy { it.takenAtEpochSec }
                            for (dose in WeekEntryPage(ordered, ordered.firstOrNull()?.takenAtEpochSec, "Entries")) {
                                GooseRow(
                                    RowSpec(
                                        mode = RowSpec.Mode.Standard,
                                        title = formatConsumerDoseTitle(dose),
                                        timestamp = dates.time(dose.takenAtEpochSec, range.zone),
                                        accessory = RowSpec.Accessory.Chevron,
                                        action = Action("week_dose_${dose.id}", dose.compoundName),
                                    ),
                                    leading = {}, trailing = {},
                                    send = { onDose(dose.id, selected.toEpochDay()) },
                                )
                            }
                            val next = entries.last()
                            val missing = week.missingSession(next.wake, today)
                            GooseRow(
                                RowSpec(
                                    RowSpec.Mode.Compact,
                                    "Night ending ${dates.weekdayDayMonth(selected.plusDays(1))}",
                                    accessory = RowSpec.Accessory.Value(when {
                                        week.nightsFailure != null -> "Not loaded"
                                        missing != null -> missing
                                        next.pending -> "Pending"
                                        else -> next.restingHrBpm?.let { "${GooseFormatter.heartRate(it).text} · 1 night" } ?: "—"
                                    }),
                                ),
                                leading = {}, trailing = {}, send = {},
                            )
                            GooseRow(
                                RowSpec(
                                    RowSpec.Mode.Compact,
                                    "Nights after logged days",
                                    subtitle = "Prior 8 weeks",
                                    accessory = RowSpec.Accessory.Chevron,
                                    action = Action("nights_compare", "Nights after logged days"),
                                ),
                                leading = {}, trailing = {},
                                send = { showNights = true },
                            )
                        }
                        if (sources != null && day.doses.isNotEmpty() && week.nightsFailure == null) {
                            GooseRow(RowSpec(RowSpec.Mode.Compact, "Nights after logged days", subtitle = "Prior 8 weeks",
                                accessory = RowSpec.Accessory.Chevron, action = Action("nights_compare", "Nights after logged days")),
                                leading = {}, trailing = {}, send = { showNights = true })
                        }
                        GooseRow(
                            RowSpec(
                                RowSpec.Mode.Compact,
                                "Open day",
                                subtitle = dates.weekdayDayMonth(selected),
                                accessory = RowSpec.Accessory.Chevron,
                                action = Action("open_day", "Open day"),
                            ),
                            leading = {}, trailing = {},
                            send = { onDay(selected.toEpochDay()) },
                        )
                    }
                }
                DoseOverlapsCard(overlaps)
            }
        }
    }
}
