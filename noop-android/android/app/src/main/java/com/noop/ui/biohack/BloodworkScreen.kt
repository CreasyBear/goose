package com.noop.ui.biohack

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.noop.BuildConfig
import com.noop.analytics.LabBookProjection
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.BiomarkerBand
import com.noop.biohack.BiomarkerCoreBridge
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerVault
import com.noop.core.CoreRead
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CSV_MIME_TYPES = arrayOf("text/csv", "text/comma-separated-values", "text/plain", "*/*")

/**
 * Bloodwork: every imported marker against its standard and optimal range. A marker row expands in place to the
 * 14-day strap averages around each draw, paired off the main thread by [pairMarkerDrawsToWearableTrails].
 */
@Composable
fun BloodworkScreen(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    initialMarkerKey: String? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refreshTick by remember { mutableIntStateOf(0) }
    var pasteCsvOpen by remember { mutableStateOf(false) }
    var expandedMarkerKey by remember(initialMarkerKey) { mutableStateOf(initialMarkerKey) }
    var snapshot by remember {
        mutableStateOf(BiomarkerCoreBridge.UnifiedBiomarkerSnapshot(emptyList(), 0, 0, 0))
    }
    LaunchedEffect(selectedDate, refreshTick) {
        snapshot = loadBloodworkSnapshotOffMain(context, viewModel, selectedDate)
    }
    fun report(result: Pair<String, Boolean>) {
        Toast.makeText(context, result.first, Toast.LENGTH_SHORT).show()
        if (result.second) refreshTick++
    }
    val csvPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { report(importCsvUriOffMain(context, viewModel, uri)) }
    }
    val panels = snapshot.panels
    val summary = remember(panels) {
        buildUnitSafeBloodworkSummary(BiomarkerVault.computeLongitudinalDeltas(panels), panels)
    }
    val edge = Modifier.padding(horizontal = GooseSpacing.PageEdge)

    GoosePageShell(title = "Bloodwork", onBack = onBack) {
        if (summary.rows.isEmpty()) {
            item(key = "bloodwork_empty") {
                GooseEmptyState(
                    title = "No bloodwork yet",
                    reason = "Import a lab CSV or a biomarker export to see each marker against its range.",
                    actionLabel = "Import CSV",
                    onAction = { csvPicker.launch(CSV_MIME_TYPES) },
                    secondaryActionLabel = "Paste CSV",
                    onSecondaryAction = { pasteCsvOpen = true },
                )
            }
        } else {
            item(key = "bloodwork_summary") {
                GooseSection(title = "Panels", trailingDoor = panels.lastOrNull()?.date) {
                    Text(bloodworkSummaryLine(snapshot, summary), style = GooseType.Caption)
                    Spacer(Modifier.height(GooseSpacing.S12))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GoosePrimaryButton(
                            text = "Import CSV",
                            icon = Icons.Rounded.UploadFile,
                            onClick = { csvPicker.launch(CSV_MIME_TYPES) },
                            modifier = Modifier.weight(1f),
                        )
                        GooseGhostButton(text = "Paste CSV", onClick = { pasteCsvOpen = true }, modifier = Modifier.weight(1f))
                    }
                }
            }
            items(summary.rows, key = { it.delta.markerKey }) { row ->
                val expanded = expandedMarkerKey == row.delta.markerKey
                BloodworkMarker(
                    row = row,
                    panels = panels,
                    expanded = expanded,
                    onToggleExpand = { expandedMarkerKey = if (expanded) null else row.delta.markerKey },
                    modifier = edge,
                )
            }
        }
    }

    if (pasteCsvOpen) {
        PasteBiomarkerCsvDialog(
            onDismiss = { pasteCsvOpen = false },
            onImport = { csv ->
                pasteCsvOpen = false
                scope.launch { report(importCsvTextOffMain(context, viewModel, csv)) }
            },
        )
    }
}

internal fun bloodworkSummaryLine(
    snapshot: BiomarkerCoreBridge.UnifiedBiomarkerSnapshot,
    summary: BloodworkUnitSafeSummary,
): String = buildString {
    val count = snapshot.panels.size
    append(if (count == 1) "1 panel" else "$count panels")
    append(" · ${summary.optimalCount} optimal · ${summary.outCount} out of range")
    if (snapshot.coreLabReadingCount > 0) append(" · ${snapshot.totalUniqueReadings} readings")
}

/** The word a marker's verified band prints; a marker whose unit cannot be checked claims no band. */
internal fun bloodworkBandWord(band: BiomarkerBand?, hasReference: Boolean): String = when (band) {
    BiomarkerBand.OPTIMAL -> "Optimal"
    BiomarkerBand.STANDARD -> "In range"
    BiomarkerBand.OUT_OF_RANGE -> "Out of range"
    null -> if (hasReference) "Unit not verified" else "No reference range"
}

@Composable
private fun BloodworkMarker(
    row: UnitSafeBiomarkerDisplay,
    panels: List<BiomarkerPanel>,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val delta = row.delta
    val spec = delta.spec
    val bandColor = when (row.verifiedBand) {
        BiomarkerBand.OPTIMAL -> tokens.signalRecoveryHigh
        BiomarkerBand.STANDARD -> tokens.signalRecoveryMid
        BiomarkerBand.OUT_OF_RANGE -> tokens.signalRecoveryLow
        null -> tokens.contentTertiary
    }
    var pairings by remember(delta.markerKey, panels) { mutableStateOf<List<BiomarkerWearableDrawPairing>?>(null) }
    LaunchedEffect(expanded, delta.markerKey, panels) {
        if (expanded && pairings == null) pairings = loadWearablePairingsOffMain(context, row, panels)
    }
    GooseRecordRow(
        title = delta.displayName,
        modifier = modifier,
        subtitle = bloodworkBandWord(row.verifiedBand, spec != null) + " · " + row.deltaLine,
        leadingDotColor = bandColor,
        trailingText = withUnit(delta.latestValue, row.displayUnit),
        expanded = expanded,
        onClick = onToggleExpand,
        belowContent = {
            Column(Modifier.fillMaxWidth()) {
                if (spec != null && row.unitSafe) {
                    val range = remember(delta.latestValue, row.safePreviousValue, spec) {
                        computeBiomarkerRangeFractions(delta.latestValue, spec.standardBand, spec.optimalBand, row.safePreviousValue)
                    }
                    GooseProportionTrack(
                        shares = listOf(
                            GooseProportionShare(range.stdStart, Color.Transparent),
                            GooseProportionShare(range.stdEnd - range.stdStart, tokens.contentTertiary),
                        ),
                        band = range.optimalBand,
                        marker = range.markerFrac,
                        markerColor = bandColor,
                    )
                    Text(
                        "Standard ${spec.standardBand.format(spec.unit)} · Optimal ${spec.optimalBand.format(spec.unit)}",
                        style = GooseType.Caption,
                    )
                } else if (spec != null) {
                    Text("Reference ${spec.standardBand.format(spec.unit)}", style = GooseType.Caption)
                }
                if (expanded) {
                    Spacer(Modifier.height(GooseSpacing.S8))
                    Text("14-day strap average at each draw", style = GooseType.Overline)
                    val shown = pairings
                    when {
                        shown == null -> Text("Loading…", style = GooseType.Caption)
                        shown.isEmpty() -> Text("No draw history for this marker.", style = GooseType.Caption)
                        else -> shown.take(5).forEachIndexed { idx, p ->
                            GooseKeyValueRow(
                                key = p.drawDay + " · " + withUnit(p.markerValue, row.displayUnit),
                                value = strapAverages(p),
                                showRule = idx < minOf(4, shown.lastIndex),
                            )
                        }
                    }
                }
            }
        },
    )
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
): BiomarkerCoreBridge.UnifiedBiomarkerSnapshot = withContext(Dispatchers.IO) {
    val store = BiohackStoreProvider.get(context)
    if (BuildConfig.ENABLE_DEMO) BiohackStoreProvider.seedSyntheticDemoIfEmpty(store, selectedDate)
    BiomarkerCoreBridge.loadUnifiedSnapshot(
        store = store,
        repo = viewModel.repo,
        deviceIds = listOf(BiomarkerCoreBridge.DEFAULT_LAB_DEVICE_ID, viewModel.activeStrapId),
    )
}

private fun importMessage(outcome: BiomarkerCoreBridge.UnifiedImportOutcome?): Pair<String, Boolean> =
    if (outcome != null && outcome.readingCount > 0) {
        "Imported ${outcome.readingCount} reading(s) (${outcome.format.label})" to true
    } else {
        "No biomarker rows matched supported CSV headers" to false
    }

private suspend fun importCsvUriOffMain(
    context: Context,
    viewModel: AppViewModel,
    uri: android.net.Uri,
): Pair<String, Boolean> = withContext(Dispatchers.IO) {
    var fileTooLarge = false
    val outcome = runCatchingCancellable {
        val stream = context.contentResolver.openInputStream(uri) ?: return@runCatchingCancellable null
        val text = stream.use { BiomarkerCoreBridge.readTextCapped(it) }
        if (text == null) {
            fileTooLarge = true
            return@runCatchingCancellable null
        }
        BiomarkerCoreBridge.importCsvUnified(csvText = text, store = BiohackStoreProvider.get(context), repo = viewModel.repo)
    }.getOrNull()
    if (fileTooLarge) "CSV file exceeds 32 MB size limit" to false else importMessage(outcome)
}

private suspend fun importCsvTextOffMain(
    context: Context,
    viewModel: AppViewModel,
    csv: String,
): Pair<String, Boolean> = withContext(Dispatchers.IO) {
    importMessage(
        runCatchingCancellable {
            BiomarkerCoreBridge.importCsvUnified(csvText = csv, store = BiohackStoreProvider.get(context), repo = viewModel.repo)
        }.getOrNull(),
    )
}

private suspend fun loadWearablePairingsOffMain(
    context: Context,
    row: UnitSafeBiomarkerDisplay,
    panels: List<BiomarkerPanel>,
): List<BiomarkerWearableDrawPairing> = withContext(Dispatchers.IO) {
    runCatchingCancellable {
        val readings = extractCanonicalMarkerReadings(row.delta.markerKey, row.delta.spec, panels)
        val markerSeries = readings.map { it.date to it.value }
        if (markerSeries.isEmpty()) return@runCatchingCancellable emptyList()
        val dates = readings.mapNotNull { DayKey.parseOrNull(it.date) }
        val minDate = (dates.minOrNull() ?: LocalDate.now()).minusDays(LabBookProjection.DEFAULT_WINDOW_DAYS.toLong() + 7L)
        val fromIso = DayKey.format(minDate)
        val toIso = DayKey.format(dates.maxOrNull() ?: LocalDate.now())
        CoreRead.open(context)
        pairMarkerDrawsToWearableTrails(
            markerSeries = markerSeries,
            rhrSeries = CoreRead.series(CoreRead.Metric.RestingHr, fromIso, toIso).map { it.day to it.value },
            hrvSeries = CoreRead.series(CoreRead.Metric.Hrv, fromIso, toIso).map { it.day to it.value },
            sleepMinutesSeries = CoreRead.series(CoreRead.Metric.SleepMinutes, fromIso, toIso).map { it.day to it.value },
            windowDays = LabBookProjection.DEFAULT_WINDOW_DAYS,
        )
    }.getOrDefault(emptyList())
}

@Composable
internal fun PasteBiomarkerCsvDialog(
    onDismiss: () -> Unit,
    onImport: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var csvText by remember { mutableStateOf("") }
    var parsedImport by remember { mutableStateOf<BiomarkerCoreBridge.ParsedBiomarkerImport?>(null) }
    val tooLarge = csvText.length > BiomarkerCoreBridge.MAX_PASTE_CHARS
    LaunchedEffect(csvText) {
        parsedImport = if (csvText.isBlank() || tooLarge) {
            null
        } else {
            withContext(Dispatchers.Default) {
                runCatchingCancellable { BiomarkerCoreBridge.parseAnyBiomarkerCsv(csvText) }.getOrNull()
            }
        }
    }
    val parsed = parsedImport
    val canImport = !tooLarge && (parsed?.readingCount ?: 0) > 0
    GooseConfirmDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import bloodwork CSV", style = GooseType.CardTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                Text(
                    text = when {
                        tooLarge -> "Pasted CSV exceeds 512 KB limit; use Import CSV file instead."
                        canImport && parsed != null -> "${parsed.format.label} · ${parsed.readingCount} reading(s)"
                        else -> "Standard lab CSV (date,marker,value,unit) or a biomarker export."
                    },
                    style = GooseType.Caption.copy(
                        color = when {
                            tooLarge -> tokens.signalWarning
                            canImport -> tokens.signalLabActive
                            else -> tokens.contentSecondary
                        },
                    ),
                )
                GooseTextField(
                    value = csvText,
                    onValueChange = { csvText = it },
                    placeholder = "date,marker,value,unit,lab",
                    singleLine = false,
                )
            }
        },
        confirmButton = { GoosePrimaryButton(text = "Import", enabled = canImport, onClick = { onImport(csvText) }) },
        dismissButton = { GooseGhostButton(text = "Cancel", onClick = onDismiss) },
    )
}
