package com.noop.ui.biohack

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ui.MarkerLibrary
import com.noop.ui.MarkerLibraryIntent
import com.noop.ui.spokenMarkerLimit
import com.noop.domain.GooseSessionClocks
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.OrbSpec
import com.noop.biohack.BiomarkerBand
import com.noop.biohack.BiomarkerCoreBridge
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerVault
import com.noop.biohack.JournalResult
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.runCatchingCancellable
import com.noop.data.BiomarkerDrawPointV4Dto
import java.time.Instant
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.FieldSpec
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreStatusRow
import com.noop.ui.designsystem.GooseCoreTabRow
import com.noop.ui.designsystem.GooseCustomModal
import com.noop.ui.designsystem.GooseField
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseModalDrawer
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.presenter.ToolsAndMorePresenter
import com.noop.ui.presenter.ToolsAndMorePresenter.BloodworkFeedback
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.noop.ui.designsystem.GooseType

private val CSV_MIME_TYPES = arrayOf("text/csv", "text/comma-separated-values", "text/plain", "*/*")
private enum class BloodworkBandFilter(val label: String) {
    ALL("All"),
    OPTIMAL("Optimal"),
    WATCH("Watch"),
    OUT("Out"),
    UNVERIFIED("Unverified"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MarkerLibraryRoute(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    initialMarkerKey: String? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = GooseTheme.colors
    val session by viewModel.noopApp.writerAdmission.sampleSession.collectAsStateWithLifecycle()
    val sample = session.active || ToolsAndMorePresenter.bloodworkInSample(context)
    val strapId by viewModel.activeStrapIdFlow.collectAsStateWithLifecycle()
    val readKey = Triple(selectedDate, sample, strapId) to ToolsAndMorePresenter.bloodworkGeneration(context)
    val listState = rememberLazyListState()

    var refreshTick by remember { mutableIntStateOf(0) }
    var pasteGeneration by remember(readKey) { mutableStateOf<Long?>(null) }
    var pickerGeneration by rememberSaveable { mutableStateOf<Long?>(null) }
    var importing by remember { mutableStateOf(false) }
    var drawerOpen by remember { mutableStateOf(false) }
    var activeFilter by remember { mutableStateOf(BloodworkBandFilter.ALL) }
    var activeCategory by remember { mutableStateOf(BloodworkPanelCategory.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var expandedMarkerKey by remember(readKey, initialMarkerKey) { mutableStateOf(initialMarkerKey) }
    var inspectMarkerKey by remember(readKey) { mutableStateOf<String?>(null) }
    var importFeedback by remember(readKey) { mutableStateOf<BloodworkFeedback?>(null) }
    var snapshot by remember(readKey) {
        mutableStateOf(BiomarkerCoreBridge.UnifiedBiomarkerSnapshot(emptyList(), 0, 0, 0))
    }
    var panelsNotRead by remember(readKey) { mutableStateOf(false) }
    var reading by remember(readKey) { mutableStateOf(true) }
    var vaultDrawsV4 by remember(readKey) { mutableStateOf<List<BiomarkerDrawPointV4Dto>>(emptyList()) }

    LaunchedEffect(readKey, refreshTick) {
        reading = true
        val read = loadBloodworkSnapshotOffMain(context, viewModel, selectedDate)
        panelsNotRead = read !is JournalResult.Done
        read.orNull()?.let { snapshot = it }
        // The panel model only carries numeric values. Preserve qualitative reports from the typed vault.
        vaultDrawsV4 = if (!sample && !ToolsAndMorePresenter.bloodworkInSample(context) && !panelsNotRead && CoreBiohack.available) {
            val clock = GooseSessionClocks.current()
            val now = clock.nowSec()
            runCatchingCancellable {
                CoreBiohack.bloodworkVault(
                    dbPath = CoreBiohack.defaultDbPath(context),
                    zone = CoreGooseWire.ZoneRecord.of(clock.zone, Instant.ofEpochSecond(now)),
                    nowEpochSec = now,
                ).draws
            }.getOrNull().orEmpty()
        } else emptyList()
        reading = false
    }

    fun runImport(generation: Long, perform: suspend () -> BloodworkFeedback) {
        if (sample || importing) return
        importing = true
        importFeedback = null
        scope.launch {
            try {
                val result = perform()
                if (generation != ToolsAndMorePresenter.bloodworkGeneration(context)) {
                    importFeedback = if (result.status == BiomarkerCoreBridge.ImportStatus.REFUSED) result
                    else BloodworkFeedback(BiomarkerCoreBridge.ImportStatus.UNCONFIRMED,
                        "The session changed. Check your saved readings before importing again.")
                    refreshTick++
                    return@launch
                }
                importFeedback = result
                Toast.makeText(context, "${result.title}. ${result.detail}", Toast.LENGTH_LONG).show()
                if (result.refresh) refreshTick++
            } finally {
                importing = false
            }
        }
    }

    val csvPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val generation = pickerGeneration
        pickerGeneration = null
        if (uri != null && generation != null) runImport(generation) {
            importCsvUriOffMain(context, viewModel, uri, generation)
        }
    }
    fun chooseFile() {
        if (!sample && !importing && pickerGeneration == null) {
            pickerGeneration = ToolsAndMorePresenter.bloodworkGeneration(context)
            csvPicker.launch(CSV_MIME_TYPES)
        }
    }
    fun paste() {
        if (!sample && !importing) {
            drawerOpen = false
            pasteGeneration = ToolsAndMorePresenter.bloodworkGeneration(context)
        }
    }

    val activePanels = snapshot.panels
    val summary = remember(activePanels) {
        buildUnitSafeBloodworkSummary(BiomarkerVault.computeLongitudinalDeltas(activePanels), activePanels)
    }

    val unverifiedCount = remember(summary) { summary.rows.count { it.verifiedBand == null } }

    val filteredRows = remember(summary, activeFilter, activeCategory, searchQuery) {
        val query = searchQuery.trim().lowercase(Locale.US)
        summary.rows.filter { row ->
            val matchesBand = when (activeFilter) {
                BloodworkBandFilter.ALL -> true
                BloodworkBandFilter.OPTIMAL -> row.verifiedBand == BiomarkerBand.OPTIMAL
                BloodworkBandFilter.WATCH -> row.verifiedBand == BiomarkerBand.STANDARD
                BloodworkBandFilter.OUT -> row.verifiedBand == BiomarkerBand.OUT_OF_RANGE
                BloodworkBandFilter.UNVERIFIED -> row.verifiedBand == null
            }
            val matchesQuery = query.isEmpty() ||
                row.delta.displayName.lowercase(Locale.US).contains(query) ||
                row.delta.markerKey.lowercase(Locale.US).contains(query) ||
                row.delta.spec?.category?.lowercase(Locale.US)?.contains(query) == true
            matchesBand && matchesQuery && activeCategory.matches(row.delta.spec?.category)
        }
    }

    val markerRead = remember(summary, filteredRows, activePanels, expandedMarkerKey, vaultDrawsV4, activeFilter, searchQuery, activeCategory) {
        val visible = filteredRows.map { it.delta.markerKey }.toSet()
        val stored = summary.rows.map { it.delta.markerKey }.toSet()
        val sourceDraws = vaultDrawsV4.filter { draw ->
            draw.markerKey in visible || (draw.markerKey !in stored && activeFilter == BloodworkBandFilter.ALL &&
                activeCategory.matches(BiomarkerVault.specFor(draw.markerKey)?.category) &&
                draw.displayName.contains(searchQuery.trim(), ignoreCase = true))
        }
        markerHistory(filteredRows, activePanels, sourceDraws, expandedMarkerKey)
    }

    val inspectRow = remember(inspectMarkerKey, summary) {
        inspectMarkerKey?.let { key -> summary.rows.firstOrNull { it.delta.markerKey == key } }
    }

    Box(Modifier.fillMaxSize().background(colors.surfaceCanvas).testTag("bloodwork_scaffold")) {
        GooseScreen(
            listState = listState,
            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
            contentPadding = PaddingValues(bottom = 96.dp),
        ) {
            item(key = "bw_top_bar") {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                ) {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        Row(
                            Modifier.padding(end = GooseSpacing.S8),
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GooseOrb(OrbSpec(OrbSpec.Kind.Navigation, "<", Action("back", "Back"))) { onBack() }
                            CoreText(
                                "Blood markers", role = GooseType.CardTitle, color = colors.contentPrimary,
                                weight = FontWeight.Bold,
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GooseCoreActionPill(label = "Filter", onClick = { drawerOpen = true })
                            if (sample) {
                                com.noop.ui.designsystem.GooseBadgeTag(
                                    text = "Sample",
                                    textColor = colors.contentSecondary,
                                    fillColor = colors.coreGlass,
                                    rimColor = colors.borderHairline,
                                )
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        BloodworkPanelCategory.entries.forEach { cat ->
                            val selected = activeCategory == cat
                            com.noop.ui.designsystem.GooseBadgeTag(
                                text = cat.label,
                                textColor = if (selected) colors.contentPrimary else colors.contentSecondary,
                                fillColor = if (selected) colors.coreGlass else colors.surfaceSlab,
                                rimColor = if (selected) colors.contentSecondary.copy(alpha = 0.55f) else colors.borderHairline,
                                weight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                onClick = { activeCategory = cat },
                            )
                        }
                    }
                }
            }

            item(key = "marker_history") {
                when {
                    reading -> CoreText("Reading lab results…", size = 15, color = colors.contentSecondary)
                    panelsNotRead -> GooseCoreActionPill(label = "Could not read lab results. Retry", onClick = { refreshTick++ })
                    markerRead.histories.isEmpty() && (summary.rows.isNotEmpty() || vaultDrawsV4.isNotEmpty()) ->
                        GooseCoreActionPill(label = "No matches. Show all", onClick = {
                            activeCategory = BloodworkPanelCategory.ALL
                            activeFilter = BloodworkBandFilter.ALL
                            searchQuery = ""
                        })
                    else -> MarkerLibrary(markerRead) { intent ->
                        when (intent) {
                            is MarkerLibraryIntent.Select -> expandedMarkerKey = intent.key
                            is MarkerLibraryIntent.Inspect -> inspectMarkerKey = intent.key
                        }
                    }
                }
            }
            if (!sample) item(key = "markers_import") {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.PageMargin), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    BloodworkImportStatus(importFeedback, importing)
                    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(GooseSpacing.S8)) {
                        GooseCoreActionPill(label = "Import lab file", solid = true, modifier = Modifier.weight(1f),
                            enabled = !importing, onClick = ::chooseFile)
                        GooseCoreActionPill(label = "Paste CSV", enabled = !importing, onClick = ::paste)
                    }
                }
            }
        }
    }

    if (drawerOpen) {
        GooseModalDrawer(
            title = "Blood markers",
            subtitle = if (sample) "Filter" else "Filter and import CSV",
            onDismiss = { drawerOpen = false },
        ) {
            BloodworkImportFilterContent(
                allowImport = !sample,
                activeFilter = activeFilter,
                onSelectFilter = { activeFilter = it },
                includeUnverifiedTab = unverifiedCount > 0 || activeFilter == BloodworkBandFilter.UNVERIFIED,
                searchQuery = searchQuery,
                onSearchChange = { searchQuery = it },
                importFeedback = importFeedback,
                importing = importing,
                onImportFile = ::chooseFile,
                onPasteCsv = ::paste,
                onResetFilters = {
                    activeFilter = BloodworkBandFilter.ALL
                    searchQuery = ""
                    activeCategory = BloodworkPanelCategory.ALL
                },
                hasActiveFilters = activeFilter != BloodworkBandFilter.ALL ||
                    searchQuery.isNotBlank(),
            )
        }
    }

    if (inspectRow != null) {
        GooseModalDrawer(
            title = inspectRow.delta.displayName,
            subtitle = (if (inspectRow.delta.latestValue == null) "Reported limit"
                else bloodworkBandWord(inspectRow.verifiedBand, inspectRow.delta.spec != null)) +
                " · " + inspectRow.deltaLine,
            onDismiss = { inspectMarkerKey = null },
        ) {
            BloodworkMarkerInspectContent(
                row = inspectRow,
                panels = activePanels,
                onDismiss = { inspectMarkerKey = null },
            )
        }
    }

    val generation = pasteGeneration
    if (!sample && generation != null) {
        PasteBiomarkerCsvDialog(
            onDismiss = { pasteGeneration = null },
            onImport = { csv ->
                pasteGeneration = null
                runImport(generation) { importCsvTextOffMain(context, viewModel, csv, generation) }
            },
        )
    }
}

@Composable
private fun BloodworkImportStatus(feedback: BloodworkFeedback?, importing: Boolean) {
    val colors = GooseTheme.colors
    if (importing) {
        CoreText("Importing lab results…", size = 13, color = colors.contentSecondary)
    } else if (feedback != null) {
        GooseCoreStatusRow(
            title = feedback.title,
            dotColor = if (feedback.status == BiomarkerCoreBridge.ImportStatus.COMPLETE) colors.signalLabActive else colors.signalRecoveryLow,
        )
        CoreText(feedback.detail, size = 14, color = colors.contentPrimary)
    }
}

@Composable
private fun BloodworkImportFilterContent(
    allowImport: Boolean,
    activeFilter: BloodworkBandFilter,
    onSelectFilter: (BloodworkBandFilter) -> Unit,
    includeUnverifiedTab: Boolean,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    importFeedback: BloodworkFeedback?,
    importing: Boolean,
    onImportFile: () -> Unit,
    onPasteCsv: () -> Unit,
    onResetFilters: () -> Unit,
    hasActiveFilters: Boolean,
) {
    val colors = GooseTheme.colors
    val tabs = remember(includeUnverifiedTab) {
        buildList {
            add(BloodworkBandFilter.ALL to BloodworkBandFilter.ALL.label)
            add(BloodworkBandFilter.OPTIMAL to BloodworkBandFilter.OPTIMAL.label)
            add(BloodworkBandFilter.WATCH to BloodworkBandFilter.WATCH.label)
            add(BloodworkBandFilter.OUT to BloodworkBandFilter.OUT.label)
            if (includeUnverifiedTab) add(BloodworkBandFilter.UNVERIFIED to BloodworkBandFilter.UNVERIFIED.label)
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        CoreText("Filter panel", size = 13, color = colors.contentSecondary)
        if (hasActiveFilters) GooseCoreActionPill(label = "Reset", onClick = onResetFilters)
    }
    GooseCoreTabRow(items = tabs, selected = activeFilter, onSelect = onSelectFilter)
    GooseField(FieldSpec("bw_search", FieldSpec.Kind.Search, searchQuery, "Search marker or category")) { ev ->
        if (ev.command is Event.Command.Edit) onSearchChange(ev.command.text)
    }
    if (!allowImport) return
    CoreText("Import lab CSV", size = 13, color = colors.contentSecondary)
    BloodworkImportStatus(importFeedback, importing)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        GooseCoreActionPill(label = "Import CSV", solid = true, enabled = !importing, onClick = onImportFile, modifier = Modifier.weight(1f))
        GooseCoreActionPill(label = "Paste CSV", enabled = !importing, onClick = onPasteCsv, modifier = Modifier.weight(1f))
    }
    CoreText(
        "Supports standard lab CSV (date, marker, value, unit, lab), WHOOP biomarker exports, and Lab Book CSVs. Limits: 32 MB file · 512 KB paste.",
        size = 12,
        color = colors.contentSecondary,
    )
}

@Composable
private fun BloodworkMarkerInspectContent(
    row: UnitSafeBiomarkerDisplay,
    panels: List<BiomarkerPanel>,
    onDismiss: () -> Unit,
) {
    val colors = GooseTheme.colors
    val context = LocalContext.current
    val delta = row.delta
    val spec = delta.spec
    val bandSig = bloodworkBandSignal(row.verifiedBand)
    var pairings by remember(delta.markerKey, panels) { mutableStateOf<List<BiomarkerWearableDrawPairing>?>(null) }
    LaunchedEffect(delta.markerKey, panels) {
        pairings = loadWearablePairingsOffMain(context, row, panels)
    }

    val latestTitle = "Latest (${delta.latestDate})"
    val limitLabel = spokenMarkerLimit(row.latestResult)
    GooseCoreNavRow(
        title = latestTitle,
        subtitle = row.safePreviousValue?.let { "Prior ${withUnit(it, row.displayUnit)}" },
        valueText = row.latestResult,
        modifier = if (limitLabel == null) Modifier else Modifier.clearAndSetSemantics {
            contentDescription = "$latestTitle, $limitLabel"
        },
    )
    val measured = delta.latestValue
    if (spec != null && row.unitSafe && measured != null) {
        val range = remember(measured, row.safePreviousValue, spec) {
            computeBiomarkerRangeFractions(measured, spec.standardBand, spec.optimalBand, row.safePreviousValue)
        }
        GooseMeter(
            MeterSpec(
                mode = MeterSpec.Mode.Track,
                samples = listOf(range.markerFrac.toDouble()),
                domain = 0.0..1.0,
                signal = bandSig,
                spoken = delta.displayName,
            ),
        )
        GooseCoreNavRow(title = "Standard lab range", valueText = spec.standardBand.format(spec.unit))
        GooseCoreNavRow(title = "Optimal target band", valueText = spec.optimalBand.format(spec.unit))
    } else if (spec != null) {
        GooseCoreNavRow(title = "Reference range", subtitle = row.deltaLine, valueText = spec.standardBand.format(spec.unit))
    } else {
        GooseCoreStatusRow(title = "No curated reference band", detail = row.deltaLine)
    }

    CoreText("Draw history & 14-day strap averages", size = 13, color = colors.contentSecondary)
    val shown = pairings
    when {
        shown == null -> CoreText("Loading wearable averages…", size = 12, color = colors.contentSecondary)
        shown.isEmpty() -> CoreText("No draw history for this marker.", size = 12, color = colors.contentSecondary)
        else -> shown.forEach { p ->
            GooseCoreNavRow(title = p.drawDay, valueText = strapAverages(p))
        }
    }
    GooseCoreActionPill(label = "Close", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
}

private fun bloodworkBandSignal(band: BiomarkerBand?): Signal = when (band) {
    BiomarkerBand.OPTIMAL -> Signal.Recovery
    BiomarkerBand.STANDARD -> Signal.Warning
    BiomarkerBand.OUT_OF_RANGE -> Signal.Danger
    null -> Signal.Neutral
}

internal fun bloodworkBandWord(band: BiomarkerBand?, hasReference: Boolean): String = when (band) {
    BiomarkerBand.OPTIMAL -> "Optimal"
    BiomarkerBand.STANDARD -> "In range"
    BiomarkerBand.OUT_OF_RANGE -> "Out of range"
    null -> if (hasReference) "Unit not verified" else "No reference range"
}

private fun withUnit(value: Double, unit: String): String =
    if (unit.isNotEmpty()) "${formatBloodworkMarkerValue(value)} $unit" else formatBloodworkMarkerValue(value)

internal fun strapAverages(p: BiomarkerWearableDrawPairing): String = listOf(
    "RHR " + (p.rhr14dMeanBpm?.roundToInt()?.toString() ?: "—"),
    "HRV " + (p.hrv14dMeanMs?.roundToInt()?.toString() ?: "—"),
    "Sleep " + (p.sleep14dMeanHours?.let { String.format(Locale.US, "%.1fh", it) } ?: "—"),
).joinToString(" · ")

private suspend fun loadBloodworkSnapshotOffMain(
    context: Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
): JournalResult<BiomarkerCoreBridge.UnifiedBiomarkerSnapshot> =
    ToolsAndMorePresenter.loadBloodworkSnapshot(context, viewModel, selectedDate)

private suspend fun importCsvUriOffMain(
    context: Context,
    viewModel: AppViewModel,
    uri: Uri,
    generation: Long,
): BloodworkFeedback = ToolsAndMorePresenter.importBloodworkCsvUri(context, viewModel, uri, generation)

private suspend fun importCsvTextOffMain(
    context: Context,
    viewModel: AppViewModel,
    csv: String,
    generation: Long,
): BloodworkFeedback = ToolsAndMorePresenter.importBloodworkCsvText(context, viewModel, csv, generation)

private suspend fun loadWearablePairingsOffMain(
    context: Context,
    row: UnitSafeBiomarkerDisplay,
    panels: List<BiomarkerPanel>,
): List<BiomarkerWearableDrawPairing> = ToolsAndMorePresenter.loadBloodworkWearablePairings(context, row, panels)

@Composable
internal fun PasteBiomarkerCsvDialog(
    onDismiss: () -> Unit,
    onImport: (String) -> Unit,
) {
    val colors = GooseTheme.colors
    var csvText by remember { mutableStateOf("") }
    var parsedImport by remember(csvText) { mutableStateOf<BiomarkerCoreBridge.ParsedBiomarkerImport?>(null) }
    val tooLarge = csvText.length > BiomarkerCoreBridge.MAX_PASTE_CHARS
    val input = csvText
    LaunchedEffect(input) {
        parsedImport = if (input.isBlank() || tooLarge) {
            null
        } else {
            withContext(Dispatchers.Default) { BiomarkerCoreBridge.parseForImport(input) }
        }
    }
    val parsed = parsedImport
    val conflict = parsed?.hasConflicts == true
    val canImport = !tooLarge && !conflict && (parsed?.readingCount ?: 0) > 0
    val invalidInput = csvText.isNotBlank() && !tooLarge && parsed != null && parsed.readingCount == 0
    GooseCustomModal(onDismissRequest = onDismiss) {
        CoreText("Import bloodwork CSV", size = 18, color = colors.contentPrimary)
        CoreText(
            text = when {
                tooLarge -> "Pasted CSV exceeds 512 KB. Choose the file instead."
                conflict -> ToolsAndMorePresenter.BLOODWORK_CONFLICT
                invalidInput -> "No lab readings found. Check the date, marker and value columns."
                canImport && parsed != null -> buildString {
                    append("${parsed.format.label} · ${parsed.readingCount} found")
                    if (parsed.skippedRows > 0) append(" · ${parsed.skippedRows} skipped")
                }
                else -> "Standard lab CSV (date,marker,value,unit) or a biomarker export."
            },
            size = 12,
            color = when {
                tooLarge || conflict || invalidInput -> colors.signalRecoveryLow
                canImport -> colors.signalLabActive
                else -> colors.contentSecondary
            },
        )
        GooseField(FieldSpec("bw_csv_paste", FieldSpec.Kind.Text, csvText, "date,marker,value,unit,lab")) { ev ->
            if (ev.command is Event.Command.Edit) csvText = ev.command.text
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8, Alignment.End)) {
            GooseCoreActionPill(label = "Cancel", onClick = onDismiss)
            GooseCoreActionPill(label = "Import", solid = true, enabled = canImport, onClick = { onImport(csvText) })
        }
    }
}
