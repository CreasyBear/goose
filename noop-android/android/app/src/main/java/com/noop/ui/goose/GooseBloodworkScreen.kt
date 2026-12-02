package com.noop.ui.goose

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * First-class Layer B Bloodwork & Biomarkers Vault (`GooseDrilldownRoute.BloodworkVault`).
 *
 * Cleanly unbundled from Sailing Telemetry:
 * - Virtualized [LazyColumn] of unit-safe bloodwork panels & longitudinal markers
 * - `drawWithCache` `(prev -> latest)` Vector Trajectory [BiomarkerRangeBulletBar] across `STD`/`OPT`
 * - Off-Main (`Dispatchers.IO`, `CancellationException`-safe) [LabBookProjection.pairMarkerToWearable]
 *   linking each draw date to its 14-day trailing strap means (`RHR`, `HRV`, `Sleep`) on expand.
 */
@Composable
fun GooseBloodworkScreen(
    viewModel: com.noop.ui.AppViewModel,
    selectedDate: LocalDate,
    initialMarkerKey: String? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = GooseTheme.tokens

    var refreshTick by remember { mutableIntStateOf(0) }
    var pasteCsvOpen by remember { mutableStateOf(false) }
    var expandedMarkerKey by remember(initialMarkerKey) { mutableStateOf(initialMarkerKey) }
    var snapshot by remember {
        mutableStateOf(
            BiomarkerCoreBridge.UnifiedBiomarkerSnapshot(
                panels = emptyList(),
                biohackPanelCount = 0,
                coreLabReadingCount = 0,
                totalUniqueReadings = 0,
            ),
        )
    }

    LaunchedEffect(selectedDate, refreshTick) {
        snapshot = loadBloodworkSnapshotOffMain(context, viewModel, selectedDate)
    }

    val csvPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val (msg, ok) = importCsvUriOffMain(context, viewModel, uri)
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            if (ok) refreshTick++
        }
    }

    val panels = snapshot.panels
    val summary = remember(panels) {
        val deltas = BiomarkerVault.computeLongitudinalDeltas(panels)
        buildUnitSafeBloodworkSummary(deltas, panels)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Bloodwork Vault",
            subtitle = "OPTIMAL BANDS · 14D STRAP PAIRING",
            onBack = onBack,
            instrumentMode = true,
        )

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "bloodwork_header", contentType = "header_panel") {
                BloodworkVaultHeaderPanel(
                    snapshot = snapshot,
                    summary = summary,
                    onImportCsvFile = {
                        csvPicker.launch(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "*/*"))
                    },
                    onPasteCsv = { pasteCsvOpen = true },
                )
            }

            if (summary.rows.isEmpty()) {
                item(key = "bloodwork_empty", contentType = "empty_strip") {
                    Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                        GooseStatusStrip(
                            title = "No bloodwork panels imported",
                            detail = "Supports Lab CSV, WHOOP Biomarker CSV, ApoB, hs-CRP, Ferritin & HbA1c",
                            actionLabel = "IMPORT",
                            onAction = {
                                csvPicker.launch(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "*/*"))
                            },
                        )
                    }
                }
            } else {
                item(key = "bloodwork_list_header", contentType = "section_hdr") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "OPTIMAL VS STANDARD PANEL",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        Text(
                            text = panels.lastOrNull()?.date.orEmpty(),
                            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                        )
                    }
                }

                itemsIndexed(
                    items = summary.rows,
                    key = { idx, row -> "marker_${row.delta.markerKey}_$idx" },
                    contentType = { _, _ -> "marker_row" },
                ) { idx, row ->
                    val expanded = expandedMarkerKey == row.delta.markerKey
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument)
                            .padding(horizontal = 16.dp),
                    ) {
                        BloodworkMarkerRow(
                            row = row,
                            panels = panels,
                            expanded = expanded,
                            onToggleExpand = {
                                expandedMarkerKey = if (expanded) null else row.delta.markerKey
                            },
                        )
                        if (idx < summary.rows.lastIndex) {
                            GooseHairlineDivider()
                        }
                    }
                }
            }
        }
    }

    if (pasteCsvOpen) {
        PasteBiomarkerCsvDialog(
            onDismiss = { pasteCsvOpen = false },
            onImport = { csv ->
                pasteCsvOpen = false
                scope.launch {
                    val (msg, ok) = importCsvTextOffMain(context, viewModel, csv)
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    if (ok) refreshTick++
                }
            },
        )
    }
}

private suspend fun loadBloodworkSnapshotOffMain(
    context: Context,
    viewModel: com.noop.ui.AppViewModel,
    selectedDate: LocalDate,
): BiomarkerCoreBridge.UnifiedBiomarkerSnapshot = withContext(Dispatchers.IO) {
    val store = BiohackStoreProvider.get(context)
    if (BuildConfig.ENABLE_DEMO) {
        BiohackStoreProvider.seedSyntheticDemoIfEmpty(store, selectedDate)
    }
    BiomarkerCoreBridge.loadUnifiedSnapshot(
        store = store,
        repo = viewModel.repo,
        deviceIds = listOf(BiomarkerCoreBridge.DEFAULT_LAB_DEVICE_ID, viewModel.activeStrapId),
    )
}

private suspend fun importCsvUriOffMain(
    context: Context,
    viewModel: com.noop.ui.AppViewModel,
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
        val store = BiohackStoreProvider.get(context)
        BiomarkerCoreBridge.importCsvUnified(csvText = text, store = store, repo = viewModel.repo)
    }.getOrNull()
    when {
        fileTooLarge -> "CSV file exceeds 32 MB size limit" to false
        outcome != null && outcome.readingCount > 0 ->
            "Imported ${outcome.readingCount} reading(s) (${outcome.format.label})" to true
        else -> "No biomarker rows matched supported CSV headers" to false
    }
}

private suspend fun importCsvTextOffMain(
    context: Context,
    viewModel: com.noop.ui.AppViewModel,
    csv: String,
): Pair<String, Boolean> = withContext(Dispatchers.IO) {
    val outcome = runCatchingCancellable {
        val store = BiohackStoreProvider.get(context)
        BiomarkerCoreBridge.importCsvUnified(csvText = csv, store = store, repo = viewModel.repo)
    }.getOrNull()
    if (outcome != null && outcome.readingCount > 0) {
        "Imported ${outcome.readingCount} reading(s) (${outcome.format.label})" to true
    } else {
        "No biomarker rows matched supported CSV headers" to false
    }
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
        val maxDate = dates.maxOrNull() ?: LocalDate.now()
        val fromIso = DayKey.format(minDate)
        val toIso = DayKey.format(maxDate)

        CoreRead.open(context)
        val rhr = CoreRead.series(CoreRead.Metric.RestingHr, fromIso, toIso).map { it.day to it.value }
        val hrv = CoreRead.series(CoreRead.Metric.Hrv, fromIso, toIso).map { it.day to it.value }
        val sleep = CoreRead.series(CoreRead.Metric.SleepMinutes, fromIso, toIso).map { it.day to it.value }

        pairMarkerDrawsToWearableTrails(
            markerSeries = markerSeries,
            rhrSeries = rhr,
            hrvSeries = hrv,
            sleepMinutesSeries = sleep,
            windowDays = LabBookProjection.DEFAULT_WINDOW_DAYS,
        )
    }.getOrDefault(emptyList())
}

@Composable
private fun BloodworkVaultHeaderPanel(
    snapshot: BiomarkerCoreBridge.UnifiedBiomarkerSnapshot,
    summary: BloodworkUnitSafeSummary,
    onImportCsvFile: () -> Unit,
    onPasteCsv: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val panels = snapshot.panels
    GooseInstrumentPanel(
        title = "UNIFIED BLOODWORK VAULT",
        trailing = if (panels.isEmpty()) "0 PANELS" else "${panels.size} PANELS · ${summary.optimalCount} OPT",
        trailingColor = if (summary.outCount > 0) tokens.signalWarning else tokens.signalLabActive,
    ) {
        Text(
            text = if (panels.isEmpty()) {
                "Import lab CSV or WHOOP biomarker export."
            } else {
                buildString {
                    append("${summary.optimalCount} optimal · ${summary.outCount} out-of-range · Latest ${panels.lastOrNull()?.date ?: "—"}")
                    if (snapshot.coreLabReadingCount > 0) {
                        append(" · ${snapshot.totalUniqueReadings} unified")
                    }
                }
            },
            style = GooseType.MonoCaption,
        )
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GoosePrimaryButton(
                text = "Import CSV",
                icon = Icons.Rounded.UploadFile,
                onClick = onImportCsvFile,
                modifier = Modifier.weight(1f),
            )
            GooseGhostButton(
                text = "Paste CSV",
                onClick = onPasteCsv,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BloodworkMarkerRow(
    row: UnitSafeBiomarkerDisplay,
    panels: List<BiomarkerPanel>,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val delta = row.delta
    val bandColor = when (row.verifiedBand) {
        BiomarkerBand.OPTIMAL -> tokens.signalRecoveryHigh
        BiomarkerBand.STANDARD -> tokens.signalRecoveryMid
        BiomarkerBand.OUT_OF_RANGE -> tokens.signalRecoveryLow
        null -> tokens.contentTertiary
    }
    val bandCode = when (row.verifiedBand) {
        BiomarkerBand.OPTIMAL -> "OPT"
        BiomarkerBand.STANDARD -> "STD"
        BiomarkerBand.OUT_OF_RANGE -> "OUT"
        null -> if (delta.spec != null) "UNIT" else "RAW"
    }

    var pairings by remember(delta.markerKey, panels) { mutableStateOf<List<BiomarkerWearableDrawPairing>?>(null) }
    LaunchedEffect(expanded, delta.markerKey, panels) {
        if (expanded && pairings == null) {
            pairings = loadWearablePairingsOffMain(context, row, panels)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .goosePressable(pressedScale = 0.99f, role = Role.Button, onClick = onToggleExpand)
            .padding(vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(bandColor))
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = delta.displayName,
                    style = GooseType.CardTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = row.deltaLine,
                    style = GooseType.MonoCaption.copy(
                        color = if (!row.unitSafe && delta.spec != null) tokens.contentTertiary else tokens.contentSecondary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                val valueText = if (row.displayUnit.isNotEmpty()) {
                    "${formatBloodworkMarkerValue(delta.latestValue)} ${row.displayUnit}"
                } else {
                    formatBloodworkMarkerValue(delta.latestValue)
                }
                Text(valueText, style = GooseType.MonoValue)
                Text(bandCode, style = GooseType.MonoLabel.copy(color = bandColor))
            }
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (expanded) "Collapse wearable pairing" else "Expand wearable pairing",
                tint = tokens.contentTertiary,
                modifier = Modifier.size(16.dp),
            )
        }

        val spec = delta.spec
        if (spec != null) {
            if (row.unitSafe) {
                val geom = remember(delta.latestValue, row.safePreviousValue, spec) {
                    computeBiomarkerBulletGeometry(
                        value = delta.latestValue,
                        standardBand = spec.standardBand,
                        optimalBand = spec.optimalBand,
                        previousValue = row.safePreviousValue,
                    )
                }
                Spacer(Modifier.height(8.dp))
                BiomarkerRangeBulletBar(
                    geometry = geom,
                    markerColor = bandColor,
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "STD ${spec.standardBand.format(spec.unit)}",
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    )
                    Text(
                        text = "OPT ${spec.optimalBand.format(spec.unit)}",
                        style = GooseType.MonoCaption.copy(color = tokens.signalRecoveryHigh.copy(alpha = 0.85f)),
                    )
                }
            } else {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = when {
                        row.displayUnit.isBlank() -> "REF ${spec.standardBand.format(spec.unit)} (unit missing)"
                        row.priorUnitMismatch && row.specUnitCompatible -> "REF ${spec.standardBand.format(spec.unit)} (prior unit differs)"
                        else -> "REF ${spec.standardBand.format(spec.unit)} (unit differs)"
                    },
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                )
            }
        }

        if (expanded) {
            Spacer(Modifier.height(10.dp))
            BloodworkWearablePairingStrip(
                displayUnit = row.displayUnit,
                pairings = pairings,
            )
        }
    }
}

/**
 * `drawWithCache` `(prev -> latest)` Vector Trajectory Bullet across `STD` and `OPT` bands.
 */
@Composable
internal fun BiomarkerRangeBulletBar(
    geometry: BiomarkerBulletGeometry,
    markerColor: Color,
) {
    val tokens = GooseTheme.tokens
    val bulletModifier = remember(geometry, markerColor, tokens) {
        Modifier
            .fillMaxWidth()
            .height(16.dp)
            .drawWithCache {
                val w = size.width
                val cy = size.height / 2f
                val trackH = 3.dp.toPx()
                val optH = 4.dp.toPx()
                val r = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
                val tickStroke = 1.dp.toPx()
                val vectorStroke = 1.5.dp.toPx()
                val prevStroke = Stroke(width = 1.25.dp.toPx())
                val padX = 5.dp.toPx()
                val maxX = (w - padX).coerceAtLeast(padX)

                val stdX1 = geometry.stdStart * w
                val stdX2 = geometry.stdEnd * w
                val optX1 = geometry.optStart * w
                val optX2 = geometry.optEnd * w
                val latestX = (geometry.markerFrac * w).coerceIn(padX, maxX)
                val prevX = geometry.previousFrac?.let { (it * w).coerceIn(padX, maxX) }

                val arrowPath = if (prevX != null && abs(latestX - prevX) >= 8.dp.toPx()) {
                    val dir = if (latestX > prevX) 1f else -1f
                    val tipX = latestX - dir * 4.5.dp.toPx()
                    val wingLen = 3.dp.toPx()
                    val wingY = 2.6.dp.toPx()
                    Path().apply {
                        moveTo(tipX - dir * wingLen, cy - wingY)
                        lineTo(tipX, cy)
                        lineTo(tipX - dir * wingLen, cy + wingY)
                    }
                } else null
                val arrowStroke = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round)

                onDrawBehind {
                    drawRoundRect(
                        color = tokens.trackSubtle,
                        topLeft = Offset(0f, cy - trackH / 2f),
                        size = Size(w, trackH),
                        cornerRadius = r,
                    )
                    if (stdX2 > stdX1) {
                        drawRoundRect(
                            color = tokens.contentTertiary.copy(alpha = 0.36f),
                            topLeft = Offset(stdX1, cy - trackH / 2f),
                            size = Size(stdX2 - stdX1, trackH),
                            cornerRadius = r,
                        )
                    }
                    if (optX2 > optX1) {
                        drawRoundRect(
                            color = tokens.signalRecoveryHigh.copy(alpha = 0.42f),
                            topLeft = Offset(optX1, cy - optH / 2f),
                            size = Size(optX2 - optX1, optH),
                            cornerRadius = r,
                        )
                        drawLine(
                            color = tokens.signalRecoveryHigh.copy(alpha = 0.85f),
                            start = Offset(optX1, 2.dp.toPx()),
                            end = Offset(optX1, size.height - 2.dp.toPx()),
                            strokeWidth = tickStroke,
                        )
                        drawLine(
                            color = tokens.signalRecoveryHigh.copy(alpha = 0.85f),
                            start = Offset(optX2, 2.dp.toPx()),
                            end = Offset(optX2, size.height - 2.dp.toPx()),
                            strokeWidth = tickStroke,
                        )
                    }

                    // Trajectory vector from previous draw to latest draw
                    if (prevX != null) {
                        drawLine(
                            color = markerColor.copy(alpha = 0.80f),
                            start = Offset(prevX, cy),
                            end = Offset(latestX, cy),
                            strokeWidth = vectorStroke,
                            cap = StrokeCap.Round,
                        )
                        if (arrowPath != null) {
                            drawPath(path = arrowPath, color = markerColor, style = arrowStroke)
                        }
                        drawCircle(color = tokens.surfaceInstrument, radius = 3.5.dp.toPx(), center = Offset(prevX, cy))
                        drawCircle(
                            color = tokens.contentSecondary,
                            radius = 2.75.dp.toPx(),
                            center = Offset(prevX, cy),
                            style = prevStroke,
                        )
                    }

                    // Latest draw solid dot with knockout halo
                    drawCircle(color = tokens.surfaceInstrument, radius = 5.dp.toPx(), center = Offset(latestX, cy))
                    drawCircle(color = markerColor, radius = 3.25.dp.toPx(), center = Offset(latestX, cy))
                }
            }
    }
    Box(modifier = bulletModifier)
}

@Composable
private fun BloodworkWearablePairingStrip(
    displayUnit: String,
    pairings: List<BiomarkerWearableDrawPairing>?,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "14D TRAILING STRAP MEAN PER DRAW",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        when {
            pairings == null -> {
                Text(
                    text = "Pairing draw dates with trailing 14d strap means…",
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                )
            }
            pairings.isEmpty() -> {
                Text(
                    text = "No draw history available for this marker.",
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                )
            }
            else -> {
                pairings.take(5).forEachIndexed { idx, p ->
                    val rhrTxt = p.rhr14dMeanBpm?.let { "RHR ${it.roundToInt()}" } ?: "RHR —"
                    val hrvTxt = p.hrv14dMeanMs?.let { "HRV ${it.roundToInt()}" } ?: "HRV —"
                    val slpTxt = p.sleep14dMeanHours?.let { String.format(Locale.US, "SLP %.1fh", it) } ?: "SLP —"
                    val valTxt = if (displayUnit.isNotEmpty()) {
                        "${formatBloodworkMarkerValue(p.markerValue)} $displayUnit"
                    } else {
                        formatBloodworkMarkerValue(p.markerValue)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${p.drawDay} · $valTxt",
                            style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                            maxLines = 1,
                        )
                        Text(
                            text = "$rhrTxt · $hrvTxt · $slpTxt",
                            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (idx < minOf(4, pairings.lastIndex)) {
                        GooseHairlineDivider(color = tokens.borderHairline)
                    }
                }
            }
        }
    }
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
    val canImport = !tooLarge && (parsedImport?.readingCount ?: 0) > 0
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = tokens.surfaceSlab,
        title = { Text("Import Bloodwork CSV", style = GooseType.CardTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = when {
                        tooLarge -> "Pasted CSV exceeds 512 KB limit; use Import CSV file instead."
                        canImport && parsedImport != null ->
                            "${parsedImport!!.format.label} · ${parsedImport!!.readingCount} reading(s)"
                        else -> "Standard Lab CSV (date,marker,value,unit) or WHOOP Biomarker export."
                    },
                    style = GooseType.Caption.copy(
                        color = when {
                            tooLarge -> tokens.signalWarning
                            canImport -> tokens.signalLabActive
                            else -> tokens.contentSecondary
                        },
                    ),
                )
                OutlinedTextField(
                    value = csvText,
                    onValueChange = { csvText = it },
                    placeholder = {
                        Text(
                            text = "date,marker,value,unit,lab\n2026-11-01,ApoB,78,mg/dL,Local Lab",
                            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                        )
                    },
                    textStyle = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                    shape = GooseShapes.Control,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = tokens.contentPrimary,
                        unfocusedTextColor = tokens.contentPrimary,
                        focusedBorderColor = tokens.contentPrimary,
                        unfocusedBorderColor = tokens.borderGridRule,
                    ),
                    minLines = 5,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            GoosePrimaryButton(
                text = "Import",
                enabled = canImport,
                onClick = { onImport(csvText) },
            )
        },
        dismissButton = {
            GooseGhostButton(text = "Cancel", onClick = onDismiss)
        },
    )
}
