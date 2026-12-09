package com.noop.ui.strain

import com.noop.ui.AppViewModel
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.noop.BuildConfig
import com.noop.biohack.AcwrBand
import com.noop.biohack.CardiacDriftSeverity
import com.noop.biohack.SailingTelemetryEngine
import com.noop.biohack.TackBurstEvent
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.StoredSailingSession
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.goose.ChartBand
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.biohack.BloodworkScreen
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.recovery.BunkMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt

/** Which page the sailing route opens. An enum of states, not a widget. */
enum class SailingBiomarkerSegment(val label: String) {
    SAILING("Sailing"),
    BIOMARKERS("Biomarker vault"),
}

/** Sailing: overnight motion aboard, then each analysed session's heart rate with its tack bursts, drift and load. */
@Composable
fun SailingScreen(
    viewModel: com.noop.ui.AppViewModel,
    selectedDate: LocalDate,
    initialSegment: SailingBiomarkerSegment = SailingBiomarkerSegment.SAILING,
    onBack: () -> Unit,
) {
    if (initialSegment == SailingBiomarkerSegment.BIOMARKERS) {
        BloodworkScreen(viewModel = viewModel, selectedDate = selectedDate, onBack = onBack)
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

    GoosePageShell(title = "Sailing", subtitle = "On-water sessions", onBack = onBack) {
        item(key = "bunk_motion") { BunkMotion(viewModel, selectedDate) }
        if (sessions.isEmpty()) item(key = "sailing_empty") {
            GooseSection(title = "On the water", showBottomRule = false) {
                GooseStatusStrip(title = "No sailing sessions analysed yet", detail = "Sync an on-water session to see tack bursts and drift", detailMaxLines = 2)
            }
        }
        sessions.forEachIndexed { index, stored -> item(key = "sailing_$index") { SailingSessionReview(stored, index) } }
    }
}

/** One analysed session: its heart rate with a marker on each tack burst, then the session's four figures and load. */
@Composable
private fun SailingSessionReview(stored: StoredSailingSession, index: Int) {
    val tokens = GooseTheme.tokens
    val r = stored.report
    val driftColor = when (r.driftSeverity) {
        CardiacDriftSeverity.LOW -> tokens.signalRecoveryHigh
        CardiacDriftSeverity.MODERATE -> tokens.signalRecoveryMid
        CardiacDriftSeverity.HIGH -> tokens.signalWarning
    }
    val loadColor = when (r.acwrBand) {
        AcwrBand.SWEET_SPOT -> tokens.signalRecoveryHigh
        AcwrBand.UNDERLOAD -> tokens.signalSleep
        AcwrBand.CAUTION -> tokens.signalRecoveryMid
        AcwrBand.OVERREACH -> tokens.signalRecoveryLow
        AcwrBand.CALIBRATING -> tokens.contentTertiary
    }
    val title = if (r.title.equals("Synthetic Harbor Regatta Leg (Demo)", ignoreCase = true)) "Harbor regatta leg · sample" else r.title
    GooseSection(title = title, trailingDoor = SailingTelemetryEngine.formatDurationHm(r.durationSec)) {
        Text(
            listOfNotNull(
                "Avg ${r.avgHr.roundToInt()} bpm", "Peak ${r.peakHr.roundToInt()} bpm",
                r.distanceNm?.let { String.format(Locale.US, "%.1f nm", it) }, r.driftSeverity.label,
            ).joinToString(" · "),
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
        if (stored.hrProfilePreviewBpm.size >= 4) {
            val series = remember(stored) { sailingHrSeries(stored, index) }
            GooseScrubbableChart(
                series = series, plotHeight = GoosePlotHeight.Compact, showRangeStrip = false,
                customReadoutFor = { i, point ->
                    val at = sailingSampleEpochSec(i, series.points.size, r.startedAtSec, r.durationSec)
                    ScrubReadout(
                        primaryLabel = formatElapsedMmSs(at - r.startedAtSec),
                        contextLabel = if (isSampleInTackBurst(at, r.tackBursts)) "Tack burst" else "Steady",
                        valueText = point.value?.let { "${it.roundToInt()} bpm" } ?: "—",
                    )
                },
            )
        }
        GooseStatStrip(
            listOf(
                GooseStatCell("Zones 1–2", "${r.isometricZ1Z2BasePct.roundToInt()}%", "Hiking and helm"),
                GooseStatCell("Tack bursts", "${r.tackBurstCount}", r.peakBurstHr?.let { "Peak ${it.roundToInt()} bpm" } ?: "None detected"),
            ),
            showBottomRule = false,
        )
        GooseStatStrip(
            listOf(
                GooseStatCell(
                    "Cardiac drift", "${if (r.cardiacDriftPct >= 0) "+" else ""}${String.format(Locale.US, "%.1f", r.cardiacDriftPct)}%",
                    "${r.firstWindowBaselineHr.roundToInt()} to ${r.finalWindowBaselineHr.roundToInt()} bpm", driftColor,
                ),
                GooseStatCell("Sodium lost, est.", "${r.estimatedSodiumLossMg.roundToInt()} mg", "${String.format(Locale.US, "%.1f", r.estimatedFluidLossLiters)} L fluid"),
            ),
        )
        GooseKeyValueRow(
            key = "Load vs usual · session load ${r.sessionLoadScore.roundToInt()}",
            value = r.acwr?.let { String.format(Locale.US, "%.2f", it) } ?: "Needs 28 days",
            delta = r.acwrBand.label, deltaColor = loadColor, showRule = false,
        )
    }
}

/**
 * The session's heart rate as one shared chart series: the trace, the first-to-last baseline as the shaded band
 * (its width is the drift), and a marker on the peak of each tack burst.
 */
internal fun sailingHrSeries(stored: StoredSailingSession, index: Int): GooseChartSeries {
    val r = stored.report
    val samples = stored.hrProfilePreviewBpm
    val last = (samples.size - 1).coerceAtLeast(1)
    val peaks = selectEngineTackBurstPeakIndices(samples, r.tackBursts, r.startedAtSec, r.durationSec)
    return GooseChartSeries(
        datasetKey = DatasetKey("sailing", "session_hr", "${r.startedAtSec}:$index", "UTC", samples.size.toLong()),
        kicker = "",
        title = "",
        unit = "bpm",
        markStyle = ChartMarkStyle.LINE,
        colorRole = GooseChartColorRole.STRAIN,
        points = samples.mapIndexed { i, bpm -> ChartPoint(xKey = "s$i", xFraction = i.toDouble() / last, value = bpm) },
        baselineBand = ChartBand(
            low = minOf(r.firstWindowBaselineHr, r.finalWindowBaselineHr), high = maxOf(r.firstWindowBaselineHr, r.finalWindowBaselineHr) + 0.5,
            label = "Drift",
        ),
        markers = peaks.map { i -> ChartMarker(fraction = i.toDouble() / last, instantS = sailingSampleEpochSec(i, samples.size, r.startedAtSec, r.durationSec), label = "Tack", value = samples[i]) },
        xTicks = listOf(0.0, 0.5, 1.0).map { f -> PositionedXTick(f, formatElapsedMmSs((f * r.durationSec).toLong())) },
        valueFormatter = { "${it.roundToInt()} bpm" },
        restSummaryValue = "",
        restSummaryTag = "",
        restLegendText = "Heart rate · band is first to last baseline · marks are tack bursts",
        supportsDayJump = false,
        plainMarkerLabels = true,
    )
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

