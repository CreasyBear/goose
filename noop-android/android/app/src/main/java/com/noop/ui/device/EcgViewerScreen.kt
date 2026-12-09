package com.noop.ui.device

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ScrubReadout
import com.noop.core.CoreEcg
import com.noop.data.mg.ClaspEcgArchive
import com.noop.data.mg.ComparedStrip
import com.noop.data.mg.compareClaspReading
import com.noop.ecg.CoreEcgAnalysisParser
import com.noop.mg.ecg.EcgPoincareAnalysis
import com.noop.mgcore.EcgAgreement
import com.noop.mgcore.EcgAnalysis
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.EcgSignalAnalysis

private class LoadedEcgReading(
    val buffer: EcgBuffer,
    val analysis: EcgAnalysis,
    val comparison: ComparedStrip?,
    val dualLens: EcgDualLensUiModel,
)

/** Seconds of waveform on screen at once, and how far one step of the window moves. */
private const val ECG_WINDOW_SECONDS = 4
private const val ECG_WINDOW_STEP_SECONDS = 2

/**
 * One saved clasp strip: the waveform a window at a time, the beat-to-beat intervals over the whole strip (scrub a
 * beat to move the window there), the R-R geometry and median beat, how the strap's optical beats agree, and export.
 */
@Composable
internal fun GooseEcgViewerScreen(
    reading: CoreEcg.Reading,
    archive: ClaspEcgArchive,
    onBack: () -> Unit,
    contextTags: List<String> = emptyList(),
) {
    val tokens = GooseTheme.tokens
    val revision by archive.deletions.collectAsStateWithLifecycle()
    var strip by remember(reading.id, revision) { mutableStateOf<LoadedEcgReading?>(null) }
    var loaded by remember(reading.id, revision) { mutableStateOf(false) }
    var windowStart by remember(reading.id) { mutableIntStateOf(0) }
    var scrubbedBeat by remember(reading.id) { mutableStateOf<Int?>(null) }
    LaunchedEffect(reading.id, revision) {
        strip = archive.withReading(reading.id) {
            val buffer = EcgBuffer(100, EcgHonestyContract.R17_RATE, it.samples)
            val analysis = EcgSignalAnalysis.analyze(buffer)
            val poincare = EcgPoincareAnalysis.analyzeFromSamplesAndPeaksMs(it.samples, 100, analysis.peaks)
            val parsed = CoreEcgAnalysisParser.parse(it, 100, analysis, poincare)
            val dualLens = buildEcgDualLensUiModel(parsed, poincare, analysis.mainsFraction, 100)
            val comparison = compareClaspReading(reading.id, analysis, it.samples.size / 100.0, archive.index)
            LoadedEcgReading(buffer, analysis, comparison, dualLens)
        }
        loaded = true
    }

    val s = strip
    if (s == null) {
        GoosePageShell(title = EcgHonestyContract.CHANNEL, onBack = onBack) {
            item { GooseEmptyState(title = if (loaded) "Strip unavailable" else "Opening strip") }
        }
        return
    }
    val samples = s.buffer.samples
    val hz = s.buffer.hz
    val stripBounds = remember(samples) { computeEcgAmplitudeBounds(samples) }
    val viewport = ecgViewportWindow(samples.size, hz, ECG_WINDOW_SECONDS, windowStart, windowStart)
    val tachogram = remember(s.analysis.intervals, samples, hz) { buildEcgTachogramModel(s.analysis.intervals, samples, hz) }
    val totalSeconds = samples.size.toDouble() / hz
    val startSec = viewport.clampedStart.toDouble() / hz
    val endSec = (viewport.clampedStart + viewport.windowSize).toDouble() / hz
    val beat = scrubbedBeat?.let { tachogram.beats.getOrNull(it) }

    GoosePageShell(
        title = EcgHonestyContract.CHANNEL,
        subtitle = EcgHonestyContract.result(reading.resultCode),
        onBack = onBack,
        major = {
            GooseMajorInstrument(
                kicker = "Waveform · $hz Hz",
                value = reading.averageHr?.toString() ?: "—",
                unit = "bpm",
                comparison = "${s.analysis.peaks.size} beats · ${totalSeconds.ecgNumber(1)} s",
                contextLine = "Showing ${startSec.ecgNumber(1)}–${endSec.ecgNumber(1)} s · ${EcgHonestyContract.AMPLITUDE}",
                plot = { slot ->
                    GooseLiveWaveform(
                        samples = samples.subList(viewport.clampedStart, (viewport.clampedStart + viewport.windowSize).coerceAtMost(samples.size)).asTrace(),
                        color = tokens.contentPrimary,
                        modifier = slot,
                        capacity = viewport.windowSize,
                        range = stripBounds.first.toFloat()..stripBounds.second.toFloat(),
                    )
                },
                readout = beat?.let {
                    { Text("Beat at ${(it.endMs / 1000.0).ecgNumber(2)} s · ${it.rrMs.ecgNumber()} ms · ${ecgInstantaneousBpm(it.rrMs) ?: "—"} bpm", style = GooseType.Caption) }
                },
                source = "Measured by the clasp electrodes",
            )
        },
    ) {
        if (viewport.windowSize < samples.size) item(key = "window") {
            GooseSection(title = "Window") {
                GooseStepperRow(
                    title = "${startSec.ecgNumber(1)}–${endSec.ecgNumber(1)} s",
                    subtitle = "of ${totalSeconds.ecgNumber(1)} s",
                    valueText = "$ECG_WINDOW_STEP_SECONDS s",
                    onDecrement = { windowStart = (viewport.clampedStart - ECG_WINDOW_STEP_SECONDS * hz).coerceAtLeast(0) },
                    onIncrement = { windowStart = (viewport.clampedStart + ECG_WINDOW_STEP_SECONDS * hz).coerceAtMost(viewport.maxWindowStart) },
                    canDecrement = viewport.clampedStart > 0,
                    canIncrement = viewport.clampedStart < viewport.maxWindowStart,
                )
            }
        }
        if (tachogram.beats.size >= 2) item(key = "intervals") {
            GooseSection(title = "Beat intervals") {
                GooseScrubbableChart(
                    series = remember(tachogram) {
                        telemetrySeries(
                            key = "ecg_rr_${reading.id}", title = "R-R interval", unit = "ms",
                            points = tachogram.beats.map { it.xFraction.toDouble() to it.rrMs },
                            style = ChartMarkStyle.LINE_WITH_DOTS,
                            summary = "${tachogram.beats.size} intervals",
                            legend = listOfNotNull(
                                "${tachogram.minRrMs.ecgNumber(0)}–${tachogram.maxRrMs.ecgNumber(0)} ms",
                                "${tachogram.stepOver20Count} steps over 20%".takeIf { tachogram.stepOver20Count > 0 },
                                "${tachogram.dropouts.size} dropouts".takeIf { tachogram.dropouts.isNotEmpty() },
                            ).joinToString(" · "),
                        )
                    },
                    plotHeight = GoosePlotHeight.Compact,
                    showRangeStrip = false,
                    // Scrubbing a beat moves the waveform window to it.
                    onActiveIndexChanged = { idx ->
                        scrubbedBeat = idx
                        idx?.let { tachogram.beats.getOrNull(it) }?.let { b ->
                            windowStart = ecgWindowStartCenteredAtFraction(b.xFraction, samples.size, viewport.windowSize)
                        }
                    },
                    customReadoutFor = { i, _ ->
                        val b = tachogram.beats[i.coerceIn(0, tachogram.beats.lastIndex)]
                        ScrubReadout(
                            primaryLabel = "${(b.endMs / 1000.0).ecgNumber(2)} s",
                            contextLabel = "R-R interval",
                            valueText = "${b.rrMs.ecgNumber()} ms",
                            deltaOrTag = ecgInstantaneousBpm(b.rrMs)?.let { "$it bpm" },
                            isWarning = b.deltaRrStepOver20Pct,
                        )
                    },
                )
            }
        }
        item(key = "lens") { EcgLensDetails(s.dualLens, reading.id) }
        item(key = "agreement") {
            val a = s.comparison
            val pool = a?.pool
            GooseSection(title = EcgAgreement.LABEL) {
                GooseKeyValueRow(key = "Unmatched beats", value = a?.reading?.unmatchedRate?.let { (it * 100).ecgNumber() + "%" } ?: "—")
                GooseKeyValueRow(key = "Matched beats", value = a?.reading?.matched?.toString() ?: "—", delta = "optical, 1 s bins".takeIf { a != null })
                if (pool?.standardErrorMs != null) {
                    GooseKeyValueRow(
                        key = "RMSSD difference", value = "${pool.meanDifferenceMs!!.ecgNumber()} ± ${pool.standardErrorMs!!.ecgNumber()} ms",
                        delta = "standard error, ${pool.n} readings", showRule = false,
                    )
                } else {
                    GooseKeyValueRow(key = "Paired readings", value = "${pool?.n ?: 0} of 10", showRule = false)
                }
            }
        }
        item(key = "export") { GooseEcgExportActions(reading.id, archive, contextTags = contextTags) }
    }
}

/** The two lenses on a strip's beats: the R-R scatter with its spread figures, and the median beat with its intervals. */
@Composable
private fun EcgLensDetails(model: EcgDualLensUiModel, readingId: String) {
    val tokens = GooseTheme.tokens
    var lens by rememberSaveable { mutableStateOf(EcgViewerLens.POINCARE) }
    val p = model.poincare
    GooseSection(title = "Beat shape and rhythm") {
        GooseUnderlineTabs(items = EcgViewerLens.entries.map { it to it.label }, selected = lens, onSelect = { lens = it })
        when (lens) {
            EcgViewerLens.POINCARE -> {
                val pairs = remember(p) { p.pairs.filter { it.kind != EcgPoincareAnalysis.PairKind.ARTIFACT }.sortedBy { it.rrNMs } }
                if (pairs.size >= 2) GooseScrubbableChart(
                    series = remember(pairs) {
                        // Each beat's interval against the next one, on the fixed 300 to 1500 ms square.
                        telemetrySeries(
                            key = "ecg_poincare_$readingId", title = "Next interval", unit = "ms",
                            points = pairs.map { ((it.rrNMs - 300.0) / 1200.0) to it.rrNextMs },
                            style = ChartMarkStyle.DOTS, role = GooseChartColorRole.PRIMARY,
                            summary = "${p.cleanBeatPairCount} pairs", legend = "Each interval against the next · 300–1500 ms",
                        )
                    },
                    plotHeight = GoosePlotHeight.Compact,
                    showRangeStrip = false,
                    customReadoutFor = { i, _ ->
                        val pair = pairs[i.coerceIn(0, pairs.lastIndex)]
                        ScrubReadout(
                            primaryLabel = "${pair.rrNMs.ecgNumber(0)} ms", contextLabel = "then", valueText = "${pair.rrNextMs.ecgNumber(0)} ms",
                            isWarning = pair.kind != EcgPoincareAnalysis.PairKind.NORMAL,
                        )
                    },
                )
                Text(model.stabilityDetail, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                GooseKeyValueRow(key = "SD1 (short term)", value = model.sd1Text)
                GooseKeyValueRow(key = "SD2 (long term)", value = model.sd2Text)
                GooseKeyValueRow(key = "SD1 / SD2", value = model.ratioText)
                GooseKeyValueRow(key = "SDNN · RMSSD", value = "${model.sdnnText} · ${model.rmssdText}", showRule = p.ectopicOrPausePairCount > 0)
                if (p.ectopicOrPausePairCount > 0) {
                    GooseKeyValueRow(key = "Pairs stepping over 20%", value = "${p.ectopicOrPausePairCount}", valueColor = tokens.signalWarning, showRule = false)
                }
            }
            EcgViewerLens.MEDIAN_BEAT -> {
                if (model.templateSamplesMv.size >= 2) {
                    GooseLiveWaveform(samples = model.templateSamplesMv, color = tokens.contentPrimary, modifier = Modifier.fillMaxWidth())
                    Text(
                        listOfNotNull(model.beatsSummaryText, model.fiducialMarkers.joinToString(" · ") { "${it.label} ${it.offsetMsText}" }.ifEmpty { null })
                            .joinToString(" · "),
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    )
                } else {
                    GooseEmptyState(title = "No complete beats for a median beat")
                }
                GooseStatStrip(
                    cells = listOf(
                        GooseStatCell("PR", model.prText), GooseStatCell("QRS", model.qrsText),
                        GooseStatCell("QTcF", model.qtcText), GooseStatCell("40 Hz alias", model.aliasPowerText),
                    ),
                    showBottomRule = false,
                )
                Text(
                    if (model.fromSwiftCore) "Intervals measured on the median beat" else "Intervals are a candidate estimate",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            }
        }
    }
}
