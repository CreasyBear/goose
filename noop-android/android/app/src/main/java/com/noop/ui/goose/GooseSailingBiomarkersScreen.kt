package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import com.noop.BuildConfig
import com.noop.biohack.AcwrBand
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.CardiacDriftSeverity
import com.noop.biohack.SailingTelemetryEngine
import com.noop.biohack.StoredSailingSession
import com.noop.biohack.TackBurstEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale

enum class SailingBiomarkerSegment(val label: String) {
    SAILING("Sailing Telemetry"),
    BIOMARKERS("Biomarker Vault"),
}

/**
 * Layer B Braun / Leica Instrument Mode — Regatta Sailing Telemetry.
 * Bloodwork & Biomarkers now lives on its own first-class route (`GooseDrilldownRoute.BloodworkVault` / [GooseBloodworkScreen]).
 */
@Composable
fun GooseSailingBiomarkersScreen(
    viewModel: com.noop.ui.AppViewModel,
    selectedDate: LocalDate,
    initialSegment: SailingBiomarkerSegment = SailingBiomarkerSegment.SAILING,
    onBack: () -> Unit,
) {
    if (initialSegment == SailingBiomarkerSegment.BIOMARKERS) {
        GooseBloodworkScreen(
            viewModel = viewModel,
            selectedDate = selectedDate,
            onBack = onBack,
        )
        return
    }

    val context = LocalContext.current
    var sessions by remember { mutableStateOf<List<StoredSailingSession>>(emptyList()) }

    LaunchedEffect(selectedDate) {
        sessions = withContext(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(context)
            if (BuildConfig.ENABLE_DEMO) {
                BiohackStoreProvider.seedSyntheticDemoIfEmpty(store, selectedDate)
            }
            store.listSailingSessions()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(GooseTheme.tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Sailing Telemetry",
            subtitle = "ON-WATER PHYSIOLOGY · TACK BURSTS & DRIFT",
            onBack = onBack,
            instrumentMode = true,
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                GooseBunkModePanel(viewModel, selectedDate)
                SailingTelemetrySection(sessions = sessions)
                Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun SailingTelemetrySection(sessions: List<StoredSailingSession>) {
    if (sessions.isEmpty()) {
        GooseInstrumentPanel(title = "ON-WATER TELEMETRY", trailing = "AWAITING SESSION") {
            GooseStatusStrip(
                title = "No sailing sessions analyzed yet",
                detail = "Sync an on-water MG session to compute tack bursts & drift",
            )
        }
        return
    }

    sessions.forEachIndexed { idx, stored ->
        val r = stored.report
        val driftColor = when (r.driftSeverity) {
            CardiacDriftSeverity.LOW -> GooseColors.RecoveryHigh
            CardiacDriftSeverity.MODERATE -> GooseColors.RecoveryMed
            CardiacDriftSeverity.HIGH -> GooseColors.Warning
        }
        val acwrColor = when (r.acwrBand) {
            AcwrBand.SWEET_SPOT -> GooseColors.RecoveryHigh
            AcwrBand.UNDERLOAD -> GooseColors.Sleep
            AcwrBand.CAUTION -> GooseColors.RecoveryMed
            AcwrBand.OVERREACH -> GooseColors.RecoveryLow
            AcwrBand.CALIBRATING -> GooseColors.Tertiary
        }

        if (idx > 0) Spacer(Modifier.height(10.dp))

        val displayTitle = if (r.title.equals("Synthetic Harbor Regatta Leg (Demo)", ignoreCase = true)) {
            "HARBOR REGATTA LEG · SAMPLE"
        } else {
            r.title.uppercase()
        }

        GooseInstrumentPanel(
            title = displayTitle,
            trailing = SailingTelemetryEngine.formatDurationHm(r.durationSec),
            trailingColor = GooseColors.Bone,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "AVG ${"%.0f".format(r.avgHr)} BPM · PEAK ${"%.0f".format(r.peakHr)} BPM" +
                        (r.distanceNm?.let { " · ${String.format(Locale.US, "%.1f", it)} NM" } ?: ""),
                    style = GooseType.MonoCaption.copy(color = GooseColors.Muted),
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(driftColor))
                    Text(r.driftSeverity.label.uppercase(), style = GooseType.MonoLabel.copy(color = driftColor, fontSize = 9.sp))
                }
            }

            if (stored.hrProfilePreviewBpm.size >= 4) {
                Spacer(Modifier.height(12.dp))
                Text("TACK-BURST HR OSCILLOSCOPE & DRIFT", style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = GooseColors.Tertiary))
                Spacer(Modifier.height(8.dp))
                SailingHrSparkline(
                    samples = stored.hrProfilePreviewBpm,
                    tackBursts = r.tackBursts,
                    startedAtSec = r.startedAtSec,
                    firstBaselineHr = r.firstWindowBaselineHr,
                    finalBaselineHr = r.finalWindowBaselineHr,
                    durationSec = r.durationSec,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // 2x2 Hairline Sailing Metrics Grid
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(GooseColors.CanvasInstrument),
        ) {
            Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                SailingGridCell(
                    label = "Z1–Z2 ISOMETRIC BASE",
                    value = "${"%.0f".format(r.isometricZ1Z2BasePct)}%",
                    sub = "Sustained hiking / helm",
                    accent = GooseColors.Sleep,
                    modifier = Modifier.weight(1f),
                )
                Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(GooseColors.GridRule))
                SailingGridCell(
                    label = "Z4–Z5 TACK BURSTS",
                    value = "${r.tackBurstCount} bursts",
                    sub = r.peakBurstHr?.let { "Peak ${"%.0f".format(it)} bpm" } ?: "None detected",
                    accent = GooseColors.Warning,
                    modifier = Modifier.weight(1f),
                )
            }
            GooseGridRule()
            Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                SailingGridCell(
                    label = "CARDIAC DRIFT",
                    value = "${if (r.cardiacDriftPct >= 0) "+" else ""}${String.format(Locale.US, "%.1f", r.cardiacDriftPct)}%",
                    sub = "${"%.0f".format(r.firstWindowBaselineHr)} to ${"%.0f".format(r.finalWindowBaselineHr)} bpm",
                    accent = driftColor,
                    modifier = Modifier.weight(1f),
                )
                Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(GooseColors.GridRule))
                SailingGridCell(
                    label = "ELECTROLYTE DEBT",
                    value = "${"%.0f".format(r.estimatedSodiumLossMg)} mg Na+",
                    sub = "${String.format(Locale.US, "%.1f", r.estimatedFluidLossLiters)} L fluid loss",
                    accent = GooseColors.Strain,
                    modifier = Modifier.weight(1f),
                )
            }
            GooseGridRule()
            // Regatta ACWR mono strip
            Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                GooseInstrumentKvRow(
                    key = "REGATTA ACWR · LOAD ${"%.0f".format(r.sessionLoadScore)}",
                    value = r.acwr?.let { String.format(Locale.US, "%.2f", it) } ?: "CAL 28D",
                    delta = r.acwrBand.label.uppercase(),
                    deltaColor = acwrColor,
                    leadingDotColor = acwrColor,
                    showRule = false,
                )
            }
            GooseGridRule()
        }
    }
}

internal fun formatElapsedMmSs(elapsedSec: Long): String {
    val safe = elapsedSec.coerceAtLeast(0L)
    val hrs = safe / 3600L
    val mins = (safe % 3600L) / 60L
    val secs = safe % 60L
    return if (hrs > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}

internal fun sailingSampleEpochSec(
    idx: Int,
    sampleCount: Int,
    startedAtSec: Long,
    durationSec: Long,
): Long {
    val frac = idx.toDouble() / (sampleCount - 1).coerceAtLeast(1).toDouble()
    return startedAtSec + (frac * durationSec.coerceAtLeast(1L)).roundToInt().toLong()
}

internal fun isSampleInTackBurst(
    sampleEpochSec: Long,
    tackBursts: List<TackBurstEvent>,
): Boolean = tackBursts.any { sampleEpochSec in it.startSec..it.endSec }

internal fun selectEngineTackBurstPeakIndices(
    samples: List<Double>,
    tackBursts: List<TackBurstEvent>,
    startedAtSec: Long,
    durationSec: Long,
): List<Int> {
    if (samples.isEmpty() || tackBursts.isEmpty() || durationSec <= 0L) return emptyList()
    val windowEndSec = startedAtSec + durationSec
    val out = LinkedHashSet<Int>()
    tackBursts.forEach { burst ->
        if (burst.endSec < startedAtSec || burst.startSec > windowEndSec) return@forEach
        val inSpanIndices = samples.indices.filter { idx ->
            sailingSampleEpochSec(idx, samples.size, startedAtSec, durationSec) in burst.startSec..burst.endSec
        }
        val peakIdx = inSpanIndices.maxByOrNull { samples[it] } ?: return@forEach
        out.add(peakIdx)
    }
    return out.sorted()
}

@Composable
private fun SailingHrSparkline(
    samples: List<Double>,
    tackBursts: List<TackBurstEvent>,
    startedAtSec: Long,
    firstBaselineHr: Double,
    finalBaselineHr: Double,
    durationSec: Long,
    modifier: Modifier = Modifier,
) {
    val textMeasurer = rememberTextMeasurer()
    // Preserve true Z4–Z5 burst peaks strictly on discrete sample indices inside each in-window TackBurstEvent span
    val plottedSamples = remember(samples, tackBursts, startedAtSec, durationSec) {
        val out = samples.toMutableList()
        if (out.size >= 4 && durationSec > 0L) {
            val windowEndSec = startedAtSec + durationSec
            tackBursts.forEach { burst ->
                if (burst.endSec < startedAtSec || burst.startSec > windowEndSec) return@forEach
                val inSpanIndices = out.indices.filter { idx ->
                    sailingSampleEpochSec(idx, out.size, startedAtSec, durationSec) in burst.startSec..burst.endSec
                }
                val existingPeakIdx = inSpanIndices.maxByOrNull { out[it] } ?: return@forEach
                if (out[existingPeakIdx] < burst.peakHr) {
                    out[existingPeakIdx] = burst.peakHr
                }
            }
        }
        out
    }
    val burstPeakIndices = remember(plottedSamples, tackBursts, startedAtSec, durationSec) {
        selectEngineTackBurstPeakIndices(
            samples = plottedSamples,
            tackBursts = tackBursts,
            startedAtSec = startedAtSec,
            durationSec = durationSec,
        )
    }
    val lo = minOf(100.0, ((plottedSamples.minOrNull() ?: 100.0) - 8.0)).coerceAtLeast(60.0)
    val hi = maxOf(180.0, ((plottedSamples.maxOrNull() ?: 180.0) + 8.0)).coerceAtLeast(lo + 40.0)
    val mid = (lo + hi) * 0.5
    val span = (hi - lo).coerceAtLeast(1.0)
    val tokens = GooseTheme.tokens
    val yLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(fontSize = 9.sp, color = tokens.contentTertiary)
    }
    val normalizedPoints = remember(plottedSamples, lo, span) {
        val denom = (plottedSamples.size - 1).coerceAtLeast(1).toFloat()
        plottedSamples.mapIndexed { idx, bpm ->
            val xFrac = idx.toFloat() / denom
            val yFrac = ((bpm - lo) / span).toFloat().coerceIn(0f, 1f)
            xFrac to yFrac
        }
    }
    val yTickLayouts = remember(hi, mid, lo, textMeasurer, yLabelStyle) {
        listOf(hi, mid, lo).map { tv ->
            val yFrac = ((tv - lo) / span).toFloat().coerceIn(0f, 1f)
            yFrac to textMeasurer.measure("${tv.roundToInt()}", style = yLabelStyle)
        }
    }

    val totalHours = (durationSec / 3600.0).coerceAtLeast(0.5)
    val midHours = totalHours / 2.0
    fun fmtHrTick(h: Double): String = if (h == h.roundToInt().toDouble()) "${h.roundToInt()}h" else String.format(Locale.US, "%.1fh", h)

    var pinnedIdx by remember(plottedSamples) { mutableStateOf<Int?>(null) }
    var scrubbedIdx by remember(plottedSamples) { mutableStateOf<Int?>(null) }
    val activeIdx = scrubbedIdx ?: pinnedIdx

    val activeBpm = activeIdx?.let { plottedSamples.getOrNull(it) }
    val activeEpochSec = activeIdx?.let { idx ->
        sailingSampleEpochSec(idx, plottedSamples.size, startedAtSec, durationSec)
    }
    val activeElapsedSec = activeEpochSec?.let { (it - startedAtSec).coerceAtLeast(0L) }
    val activeIsBurst = activeEpochSec?.let { isSampleInTackBurst(it, tackBursts) } == true

    val firstBaseFrac = ((firstBaselineHr - lo) / span).toFloat().coerceIn(0f, 1f)
    val finalBaseFrac = ((finalBaselineHr - lo) / span).toFloat().coerceIn(0f, 1f)

    Column(modifier = modifier) {
        // Fixed-height inspection HUD strip (zero layout shift on scrub/pin)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(22.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (activeIdx != null && activeBpm != null && activeElapsedSec != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "T+${formatElapsedMmSs(activeElapsedSec)}",
                        style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = tokens.contentPrimary),
                    )
                    if (activeIsBurst) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(tokens.signalWarning),
                        )
                        Text(
                            text = "TACK BURST",
                            style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.signalWarning),
                        )
                    }
                }
                Text(
                    text = "${activeBpm.roundToInt()} BPM",
                    style = GooseType.MonoValue.copy(
                        fontSize = 12.sp,
                        color = if (activeIsBurst) tokens.signalWarning else tokens.contentPrimary,
                    ),
                )
            } else {
                Text(
                    text = "BASE ${"%.0f".format(firstBaselineHr)} → ${"%.0f".format(finalBaselineHr)} BPM",
                    style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentSecondary),
                )
                Text(
                    text = if (tackBursts.isNotEmpty()) "${tackBursts.size} TACK BURSTS" else "STEADY LEG",
                    style = GooseType.MonoLabel.copy(
                        fontSize = 9.sp,
                        color = if (tackBursts.isNotEmpty()) tokens.signalWarning else tokens.contentTertiary,
                    ),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(116.dp)
                .pointerInput(plottedSamples) {
                    val rightLabelW = 30.dp.toPx()
                    fun idxForX(x: Float): Int {
                        val plotW = (size.width - rightLabelW).coerceAtLeast(1f)
                        val frac = (x / plotW).coerceIn(0f, 1f)
                        return (frac * (plottedSamples.size - 1).coerceAtLeast(0)).roundToInt()
                            .coerceIn(0, plottedSamples.lastIndex.coerceAtLeast(0))
                    }
                    detectTapGestures { offset ->
                        val hit = idxForX(offset.x)
                        pinnedIdx = if (hit == pinnedIdx) null else hit
                    }
                }
                .pointerInput(plottedSamples) {
                    val rightLabelW = 30.dp.toPx()
                    fun idxForX(x: Float): Int {
                        val plotW = (size.width - rightLabelW).coerceAtLeast(1f)
                        val frac = (x / plotW).coerceIn(0f, 1f)
                        return (frac * (plottedSamples.size - 1).coerceAtLeast(0)).roundToInt()
                            .coerceIn(0, plottedSamples.lastIndex.coerceAtLeast(0))
                    }
                    detectHorizontalDragGestures(
                        onDragEnd = { scrubbedIdx = null },
                        onDragCancel = { scrubbedIdx = null },
                    ) { change, _ ->
                        scrubbedIdx = idxForX(change.position.x)
                    }
                },
        ) {
            SailingStaticTraceLayer(
                normalizedPoints = normalizedPoints,
                burstPeakIndices = burstPeakIndices,
                yTickLayouts = yTickLayouts,
                firstBaseFrac = firstBaseFrac,
                finalBaseFrac = finalBaseFrac,
                tokens = tokens,
            )
            SailingScrubOverlayLayer(
                activeIdxProvider = { scrubbedIdx ?: pinnedIdx },
                normalizedPoints = normalizedPoints,
                tackBursts = tackBursts,
                startedAtSec = startedAtSec,
                durationSec = durationSec,
                tokens = tokens,
            )
        }
        Spacer(Modifier.height(5.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 30.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("0h", style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = GooseTheme.tokens.contentTertiary))
            Text(fmtHrTick(midHours), style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = GooseTheme.tokens.contentTertiary))
            Text(fmtHrTick(totalHours), style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = GooseTheme.tokens.contentTertiary))
        }
    }
}

@Composable
private fun SailingStaticTraceLayer(
    normalizedPoints: List<Pair<Float, Float>>,
    burstPeakIndices: List<Int>,
    yTickLayouts: List<Pair<Float, TextLayoutResult>>,
    firstBaseFrac: Float,
    finalBaseFrac: Float,
    tokens: GooseTokens,
) {
    val staticDrawModifier = remember(
        normalizedPoints,
        burstPeakIndices,
        yTickLayouts,
        firstBaseFrac,
        finalBaseFrac,
        tokens,
    ) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val rightLabelW = 30.dp.toPx()
                val w = (size.width - rightLabelW).coerceAtLeast(40f)
                val padY = 8.dp.toPx()
                val plotH = (size.height - padY * 2f).coerceAtLeast(24f)
                fun yForFrac(f: Float): Float = padY + plotH * (1f - f)

                val hairlineStroke = 0.5.dp.toPx()
                val labelX = w + 6.dp.toPx()
                val driftDash = PathEffect.dashPathEffect(floatArrayOf(6f, 5f))
                val driftStroke = 0.9.dp.toPx()
                val driftStart = Offset(0f, yForFrac(firstBaseFrac))
                val driftEnd = Offset(w, yForFrac(finalBaseFrac))

                val traceStroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                val tracePath = Path()
                val screenPts = Array(normalizedPoints.size) { idx ->
                    val (xf, yf) = normalizedPoints[idx]
                    val pt = Offset(xf * w, yForFrac(yf))
                    if (idx == 0) tracePath.moveTo(pt.x, pt.y) else tracePath.lineTo(pt.x, pt.y)
                    pt
                }
                val burstPts = burstPeakIndices.mapNotNull { screenPts.getOrNull(it) }
                val gridRows = yTickLayouts.map { (yf, layout) ->
                    val gy = yForFrac(yf)
                    val textY = (gy - layout.size.height / 2f).coerceIn(0f, (size.height - layout.size.height).coerceAtLeast(0f))
                    Triple(gy, Offset(labelX, textY), layout)
                }
                val burstOuterR = 4.dp.toPx()
                val burstInnerR = 2.8.dp.toPx()

                onDrawBehind {
                    for (row in gridRows) {
                        drawLine(
                            color = tokens.borderHairline,
                            start = Offset(0f, row.first),
                            end = Offset(w, row.first),
                            strokeWidth = hairlineStroke,
                        )
                        drawText(
                            textLayoutResult = row.third,
                            topLeft = row.second,
                        )
                    }

                    drawLine(
                        color = tokens.contentSecondary.copy(alpha = 0.55f),
                        start = driftStart,
                        end = driftEnd,
                        strokeWidth = driftStroke,
                        pathEffect = driftDash,
                    )

                    drawPath(
                        path = tracePath,
                        color = tokens.signalStrain,
                        style = traceStroke,
                    )

                    for (pt in burstPts) {
                        drawCircle(color = tokens.surfaceInstrument, radius = burstOuterR, center = pt)
                        drawCircle(color = tokens.signalWarning, radius = burstInnerR, center = pt)
                    }
                }
            }
    }
    Spacer(modifier = staticDrawModifier)
}

@Composable
private fun SailingScrubOverlayLayer(
    activeIdxProvider: () -> Int?,
    normalizedPoints: List<Pair<Float, Float>>,
    tackBursts: List<TackBurstEvent>,
    startedAtSec: Long,
    durationSec: Long,
    tokens: GooseTokens,
) {
    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val idx = activeIdxProvider() ?: return@drawBehind
                if (idx !in normalizedPoints.indices) return@drawBehind
                val rightLabelW = 30.dp.toPx()
                val w = (size.width - rightLabelW).coerceAtLeast(40f)
                val padY = 8.dp.toPx()
                val plotH = (size.height - padY * 2f).coerceAtLeast(24f)
                val (xf, yf) = normalizedPoints[idx]
                val pt = Offset(xf * w, padY + plotH * (1f - yf))
                val epochSec = sailingSampleEpochSec(idx, normalizedPoints.size, startedAtSec, durationSec)
                val isBurstNow = isSampleInTackBurst(epochSec, tackBursts)
                drawLine(
                    color = tokens.chartCrosshair,
                    start = Offset(pt.x, padY),
                    end = Offset(pt.x, padY + plotH),
                    strokeWidth = 1.dp.toPx(),
                )
                drawCircle(
                    color = tokens.chartHaloKnockout,
                    radius = 5.5.dp.toPx(),
                    center = pt,
                )
                drawCircle(
                    color = if (isBurstNow) tokens.signalWarning else tokens.contentPrimary,
                    radius = 3.25.dp.toPx(),
                    center = pt,
                )
            },
    )
}

@Composable
private fun SailingGridCell(
    label: String,
    value: String,
    sub: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
        Text(label, style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = accent))
        Spacer(Modifier.height(5.dp))
        Text(value, style = GooseType.MonoMetric.copy(fontSize = 17.sp), maxLines = 1)
        Spacer(Modifier.height(2.dp))
        Text(sub, style = GooseType.MonoCaption.copy(fontSize = 10.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
