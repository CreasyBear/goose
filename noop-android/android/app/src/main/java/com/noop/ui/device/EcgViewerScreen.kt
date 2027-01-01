package com.noop.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.core.CoreEcg
import com.noop.domain.GooseSessionClocks
import com.noop.ui.ECGRead
import com.noop.ui.ECGDetailPage
import com.noop.ui.ECGDetailPageIntent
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
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseBentoPair
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreStatRow
import com.noop.ui.designsystem.GooseCoreStatusRow
import com.noop.ui.designsystem.GooseCoreStepperRow
import com.noop.ui.designsystem.GooseCoreTabRow
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseModalDrawer
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.instruments.EcgTemplateSpec
import com.noop.ui.designsystem.instruments.GooseEcgTemplate
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.time.Instant
import kotlin.math.abs
import kotlin.math.roundToInt
import com.noop.ui.designsystem.GooseType

private class LoadedEcgReading(
    val buffer: EcgBuffer,
    val analysis: EcgAnalysis,
    val parsed: CoreEcgAnalysisParser.ParsedCoreEcgAnalysis,
    val comparison: ComparedStrip?,
    val dualLens: EcgDualLensUiModel,
)

private const val ECG_WINDOW_SECONDS = 4
private const val ECG_WINDOW_STEP_SECONDS = 2

/**
 * One saved clasp strip on Core-14: calibrated ECG waveform plot with fiducial markers, PR/QRS/QTc/HRV bentos,
 * Gain & sweep + PDF export drawer, beat-to-beat tachogram, R-R geometry / median beat, and optical agreement.
 */
@Composable
internal fun GooseEcgViewerScreen(
    reading: CoreEcg.Reading,
    archive: ClaspEcgArchive,
    onBack: () -> Unit,
    contextTags: List<String> = emptyList(),
    onDelete: () -> Unit,
) {
    if (ecgInSample()) {
        ECGDetailPage(ECGRead(sample = true)) {}
        return
    }
    val colors = GooseTheme.colors
    // The archive host owns tombstones and unmounts a deleted selection.
    var strip by remember(reading.id, archive) { mutableStateOf<LoadedEcgReading?>(null) }
    var loaded by remember(reading.id, archive) { mutableStateOf(false) }
    var windowStart by remember(reading.id) { mutableIntStateOf(0) }
    var scrubbedBeat by remember(reading.id) { mutableStateOf<Int?>(null) }
    var selectedCaliper by rememberSaveable(reading.id) { mutableIntStateOf(0) }
    var sweepMmPerSec by rememberSaveable(reading.id) { mutableIntStateOf(25) }
    var gainMultiplier by rememberSaveable(reading.id) { mutableFloatStateOf(1f) }
    var drawerVisible by rememberSaveable(reading.id) { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(reading.id, archive) {
        strip = archive.withReading(reading.id) {
            val buffer = EcgBuffer(100, EcgHonestyContract.R17_RATE, it.samples)
            val analysis = EcgSignalAnalysis.analyze(buffer)
            val poincare = EcgPoincareAnalysis.analyzeFromSamplesAndPeaksMs(it.samples, 100, analysis.peaks)
            val parsed = CoreEcgAnalysisParser.parse(it, 100, analysis, poincare)
            val dualLens = buildEcgDualLensUiModel(parsed, poincare, analysis.mainsFraction, 100)
            val comparison = compareClaspReading(reading.id, analysis, it.samples.size / 100.0, archive.index)
            LoadedEcgReading(buffer, analysis, parsed, comparison, dualLens)
        }
        loaded = true
    }

    val s = strip
    if (s == null) {
        GooseScreen(mode = ScreenMode.Utility, listState = listState) {
            item {
                Box(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                    GooseBar(
                        mode = BarMode.Top(back = Action("back", "Back")),
                        title = Core14Type.Title("Clasp ECG", "", 22, maxLines = 1),
                        leading = {},
                        trailing = {},
                    ) { ev -> if (ev.command == Event.Command.Pop || ev.command == Event.Command.Dismiss) onBack() }
                }
            }
            item {
                GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                    GooseState(StateSpec(StateSpec.Kind.Empty, message = if (loaded) "Strip unavailable" else "Opening strip")) {}
                }}
            }
        }
        return
    }

    val samples = s.buffer.samples
    val hz = s.buffer.hz
    val windowSeconds = if (sweepMmPerSec == 50) 2 else ECG_WINDOW_SECONDS
    val stripBounds = remember(samples) { computeEcgAmplitudeBounds(samples) }
    val viewport = ecgViewportWindow(samples.size, hz, windowSeconds, windowStart, windowStart)
    val tachogram = remember(s.analysis.intervals, samples, hz) { buildEcgTachogramModel(s.analysis.intervals, samples, hz) }
    val totalSeconds = samples.size.toDouble() / hz
    val startSec = viewport.clampedStart.toDouble() / hz
    val endSec = (viewport.clampedStart + viewport.windowSize).toDouble() / hz
    val beat = scrubbedBeat?.let { tachogram.beats.getOrNull(it) }

    val windowSamples = remember(samples, viewport.clampedStart, viewport.windowSize) {
        samples.subList(viewport.clampedStart, (viewport.clampedStart + viewport.windowSize).coerceAtMost(samples.size))
    }
    val domainStartMs = (viewport.clampedStart * 1000L) / hz.coerceAtLeast(1)
    val domainEndMs = ((viewport.clampedStart + windowSamples.size.coerceAtLeast(2) - 1).toLong() * 1000L) / hz.coerceAtLeast(1)
    val midAmp = (stripBounds.first + stripBounds.second) * 0.5
    val halfSpan = (((stripBounds.second - stripBounds.first) * 0.5).coerceAtLeast(1.0) / gainMultiplier).coerceAtLeast(1.0)

    val fidMarkers = remember(s.analysis.peaks, s.parsed, domainStartMs, domainEndMs, selectedCaliper, beat) {
        buildEcgPlotMarkers(
            peaksMs = s.analysis.peaks,
            parsed = s.parsed,
            startMs = domainStartMs,
            endMs = domainEndMs,
            preferredBeatEndMs = beat?.endMs,
            selectedCaliper = selectedCaliper,
        )
    }

    val gainText = if (gainMultiplier == 0.5f) "0.5×" else "${gainMultiplier.roundToInt()}×"
    val rmssdVal = s.parsed.rmssdMs ?: s.dualLens.poincare.rmssdMs.takeIf { s.dualLens.poincare.rrIntervalsMs.size >= 2 }
    val dates = rememberGooseDateFormats()
    val recordingDescription = EcgHonestyContract.wearerRecordingDescription(
        whenTaken = dates.dayTime(Instant.ofEpochSecond(reading.startTs), GooseSessionClocks.current().zone),
        seconds = reading.seconds,
        averageHr = reading.averageHr,
    )

    GooseScreen(
        mode = ScreenMode.Instrument,
        listState = listState,
        modifier = Modifier.testTag("ecg_viewer_scaffold"),
    ) {
        item(key = "ecg_top_bar") {
            Box(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                GooseBar(
                    mode = BarMode.Top(back = Action("back", "Back")),
                    title = Core14Type.Title("Clasp ECG", "${totalSeconds.ecgNumber(0)} s strip", 22, maxLines = 1, softWrap = true),
                    leading = {},
                    trailing = {
                        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            GooseCoreActionPill(label = "Archive", onClick = onBack)
                        }
                    },
                ) { ev ->
                    if (ev.command == Event.Command.Pop || ev.command == Event.Command.Dismiss) onBack()
                }
            }
        }
        item(key = "ecg_hero") {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                GooseSurface(
                    tier = Tier.Instrument,
                    wash = Wash.Hero(Signal.Recovery),
                    cornerMark = false,
                    modifier = Modifier.testTag("ecg_strip"),
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    ) {
                        EcgHeroHeader(
                            hz = hz,
                            scaleLabel = "${startSec.ecgNumber(1)}–${endSec.ecgNumber(1)} s · $sweepMmPerSec mm/s · $gainText",
                            averageHr = reading.averageHr,
                            recordingDescription = recordingDescription,
                            beatLabel = beat?.let { "Beat ${(it.endMs / 1000.0).ecgNumber(2)} s · ${it.rrMs.ecgNumber(0)} ms" }
                                ?: "${s.analysis.peaks.size} beats",
                        )
                        val waveformSamples = remember(windowSamples, domainStartMs, hz) {
                            windowSamples.mapIndexed { idx, value ->
                                PlotSpec.Sample(
                                    epochMs = domainStartMs + (idx.toLong() * 1000L) / hz.coerceAtLeast(1),
                                    value = value?.toDouble(),
                                )
                            }
                        }
                        GoosePlot(
                            model = PlotSpec(
                                id = "ecg_waveform_${reading.id}",
                                mode = PlotSpec.Mode.Line,
                                domain = domainStartMs..domainEndMs.coerceAtLeast(domainStartMs + 1L),
                                values = (midAmp - halfSpan)..(midAmp + halfSpan),
                                lanes = listOf(PlotSpec.Lane("ecg_raw", Signal.Recovery, waveformSamples)),
                                markers = fidMarkers,
                                axisFormat = PlotSpec.AxisFormat.MinutesSeconds,
                                spoken = "$recordingDescription, ${startSec.ecgNumber(1)} to ${endSec.ecgNumber(1)} seconds",
                                scrubEnabled = false,
                                height = 160.dp,
                            ),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp).testTag("ecg_hero_plot"),
                            twin = {},
                        ) {}
                    }
                }
            }
        }
        item(key = "detail_actions") {
            ECGDetailPage(ECGRead(sample = false, selected = ECGRead.Strip(reading.id, reading.seconds, reading.averageHr))) {
                when (it) {
                    ECGDetailPageIntent.Controls -> drawerVisible = true
                    ECGDetailPageIntent.RequestDeletion -> onDelete()
                }
            }
        }
        item(key = "ecg_bento_top") {
            GooseBentoPair(
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                first = {
                    EcgIntervalMetric(
                        title = "PR · P → Q",
                        value = s.parsed.prMs?.roundToInt()?.let { "$it ms" } ?: "—",
                        fraction = s.parsed.prMs?.let { (it / 360.0).coerceIn(0.05, 1.0) },
                        signal = Signal.Recovery,
                        tag = "ecg_tile_pr",
                    ) { selectedCaliper = 0 }
                },
                second = {
                    EcgIntervalMetric(
                        title = "QRS · Width",
                        value = s.parsed.qrsMs?.roundToInt()?.let { "$it ms" } ?: "—",
                        fraction = s.parsed.qrsMs?.let { (it / 220.0).coerceIn(0.05, 1.0) },
                        signal = Signal.Sleep,
                        tag = "ecg_tile_qrs",
                    ) { selectedCaliper = 1 }
                },
            )
        }
        item(key = "ecg_bento_bottom") {
            GooseBentoPair(
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                first = {
                    EcgIntervalMetric(
                        title = "QTc · Fridericia",
                        value = s.parsed.qtcFridericiaMs?.roundToInt()?.let { "$it ms" } ?: "—",
                        fraction = s.parsed.qtcFridericiaMs?.let { (it / 560.0).coerceIn(0.05, 1.0) },
                        signal = Signal.Strain,
                        tag = "ecg_tile_qtc",
                    ) { selectedCaliper = 2 }
                },
                second = {
                    EcgIntervalMetric(
                        title = "HRV · RMSSD",
                        value = rmssdVal?.roundToInt()?.let { "$it ms" } ?: "—",
                        fraction = rmssdVal?.let { (it / 120.0).coerceIn(0.05, 1.0) },
                        signal = Signal.Neutral,
                        tag = "ecg_tile_hrv",
                    ) { drawerVisible = true }
                },
            )
        }
        if (tachogram.beats.size >= 2) {
            item(key = "ecg_tachogram") {
                GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4), Arrangement.SpaceBetween, Alignment.CenterVertically) { CoreText("Beat intervals", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.weight(1f)); ("${tachogram.beats.size} beats")?.takeIf { it.isNotBlank() }?.let { t -> CoreText(t, role = GooseType.Caption, color = GooseTheme.colors.coreMeta) } }
                    val beatSamples = remember(tachogram) {
                        tachogram.beats.map { b -> PlotSpec.Sample(b.endMs.toLong(), b.rrMs) }
                    }
                    val domain = (beatSamples.first().epochMs)..(beatSamples.last().epochMs.coerceAtLeast(beatSamples.first().epochMs + 1L))
                    val rrRange = (tachogram.minRrMs - 40.0).coerceAtLeast(200.0)..(tachogram.maxRrMs + 40.0)
                    var scrubMs by remember(reading.id) { mutableStateOf<Long?>(null) }
                    GoosePlot(
                        model = PlotSpec(
                            id = "ecg_rr_${reading.id}",
                            mode = PlotSpec.Mode.Line,
                            domain = domain,
                            values = rrRange,
                            lanes = listOf(PlotSpec.Lane("ecg_rr", Signal.Sleep, beatSamples, endpoint = true)),
                            cursor = scrubMs,
                            axisFormat = PlotSpec.AxisFormat.MinutesSeconds,
                            spoken = "R-R interval tachogram, ${tachogram.beats.size} beats",
                        ),
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                        twin = {},
                    ) { ev ->
                        if (ev.command is Event.Command.Scrub) {
                            scrubMs = ev.command.epochMs
                            val t = ev.command.epochMs
                            if (t != null) {
                                val nearest = tachogram.beats.minByOrNull { abs(it.endMs - t) }
                                scrubbedBeat = nearest?.let { tachogram.beats.indexOf(it) }
                                nearest?.let { b ->
                                    windowStart = ecgWindowStartCenteredAtFraction(b.xFraction, samples.size, viewport.windowSize)
                                }
                            } else {
                                scrubbedBeat = null
                            }
                        }
                    }
                    CoreText(
                        listOfNotNull(
                            "${tachogram.minRrMs.ecgNumber(0)}–${tachogram.maxRrMs.ecgNumber(0)} ms",
                            "${tachogram.stepOver20Count} steps over 20%".takeIf { tachogram.stepOver20Count > 0 },
                            "${tachogram.dropouts.size} dropouts".takeIf { tachogram.dropouts.isNotEmpty() },
                        ).joinToString(" · "),
                        size = 12,
                        color = colors.contentSecondary,
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    )
                }}
            }
        }
        item(key = "ecg_lens") {
            EcgLensDetails(s.dualLens, reading.id)
        }
        item(key = "ecg_agreement") {
            val a = s.comparison
            val pool = a?.pool
            GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText(EcgAgreement.LABEL, role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                GooseCoreNavRow(title = "Unmatched beats", valueText = a?.reading?.unmatchedRate?.let { (it * 100).ecgNumber() + "%" } ?: "—")
                GooseCoreNavRow(
                    title = "Matched beats",
                    subtitle = "optical, 1 s bins".takeIf { a?.reading != null },
                    valueText = a?.reading?.matched?.toString() ?: "—",
                )
                if (pool?.standardErrorMs != null) {
                    GooseCoreNavRow(
                        title = "RMSSD difference",
                        subtitle = "standard error, ${pool.n} readings",
                        valueText = "${pool.meanDifferenceMs!!.ecgNumber()} ± ${pool.standardErrorMs!!.ecgNumber()} ms",
                    )
                } else {
                    GooseCoreNavRow(title = "Paired readings", valueText = pool?.let { "${it.n} of 10" } ?: "—")
                }
                if (contextTags.isNotEmpty()) {
                    GooseCoreNavRow(title = "Context", valueText = contextTags.joinToString(" · "))
                }
            }}
        }
    }

    if (drawerVisible) {
        GooseModalDrawer(
            title = "Gain & sweep",
            subtitle = "Export & strip controls",
            onDismiss = { drawerVisible = false },
        ) {
            if (viewport.windowSize < samples.size) {
                GooseCoreStepperRow(
                    title = "${startSec.ecgNumber(1)}–${endSec.ecgNumber(1)} s",
                    subtitle = "of ${totalSeconds.ecgNumber(1)} s",
                    valueText = "$ECG_WINDOW_STEP_SECONDS s",
                    canDecrement = viewport.clampedStart > 0,
                    canIncrement = viewport.clampedStart < viewport.maxWindowStart,
                    onDecrement = { windowStart = (viewport.clampedStart - ECG_WINDOW_STEP_SECONDS * hz).coerceAtLeast(0) },
                    onIncrement = { windowStart = (viewport.clampedStart + ECG_WINDOW_STEP_SECONDS * hz).coerceAtMost(viewport.maxWindowStart) },
                )
            }
            CoreText("Sweep", size = 13, color = colors.contentSecondary)
            GooseCoreTabRow(
                items = listOf(25 to "25 mm/s", 50 to "50 mm/s"),
                selected = sweepMmPerSec,
                onSelect = { sweepMmPerSec = it },
            )
            CoreText("Gain", size = 13, color = colors.contentSecondary)
            GooseCoreTabRow(
                items = listOf(0.5f to "0.5×", 1f to "1×", 2f to "2×"),
                selected = gainMultiplier,
                onSelect = { gainMultiplier = it },
            )
            CoreText(
                text = EcgHonestyContract.UNCALIBRATED_SIGNAL_NOTE,
                size = 12,
                color = colors.contentSecondary,
            )
            GooseEcgExportActions(reading.id, archive, contextTags = contextTags)
        }
    }
}

/**
 * Measures both hero pairs against the available width at the user's font scale, switching either pair
 * to full-width stacked lines whenever side-by-side layout cannot hold both groups without mid-token wrapping.
 */
@Composable
private fun EcgHeroHeader(
    hz: Int,
    scaleLabel: String,
    averageHr: Int?,
    recordingDescription: String,
    beatLabel: String,
) {
    val colors = GooseTheme.colors
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val leadLabel = "${EcgHonestyContract.ONE_LEAD_LABEL} · $hz Hz"
    val bpmValue = averageHr?.toString() ?: "—"
    val bpmSpoken = averageHr?.let { "$it beats per minute" } ?: "Heart rate unavailable"

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gapPx = with(density) { GooseSpacing.S12.toPx() }
        val unitGapPx = with(density) { 6.dp.toPx() }
        val style13 = GooseType.TabularSmall.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium)
        val style12 = GooseType.TabularSmall.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
        val styleFocal = GooseType.TabularSmall.copy(fontSize = 48.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")

        val leadWidthPx = textMeasurer.measure(leadLabel, style13, softWrap = false).size.width
        val scaleWidthPx = textMeasurer.measure(scaleLabel, style12, softWrap = false).size.width
        val topFitsRow = leadWidthPx + gapPx + scaleWidthPx <= constraints.maxWidth

        val bpmNumberWidthPx = textMeasurer.measure(bpmValue, styleFocal, softWrap = false).size.width
        val bpmUnitWidthPx = textMeasurer.measure("bpm", GooseType.UnitMedium, softWrap = false).size.width
        val bpmTotalWidthPx = bpmNumberWidthPx + unitGapPx + bpmUnitWidthPx
        val descWidthPx = textMeasurer.measure(recordingDescription, style13, softWrap = false).size.width
        val beatWidthPx = textMeasurer.measure(beatLabel, style12, softWrap = false).size.width
        val detailWidthPx = maxOf(descWidthPx, beatWidthPx)
        val bottomFitsRow = bpmTotalWidthPx + gapPx + detailWidthPx <= constraints.maxWidth

        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            if (topFitsRow) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoreText(leadLabel, size = 13, color = colors.contentSecondary)
                    CoreText(
                        scaleLabel,
                        modifier = Modifier.testTag("ecg_hero_scale"),
                        size = 12,
                        tabular = true,
                        color = colors.contentSecondary,
                    )
                }
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    CoreText(leadLabel, modifier = Modifier.fillMaxWidth(), size = 13, color = colors.contentSecondary)
                    CoreText(
                        scaleLabel,
                        modifier = Modifier.fillMaxWidth().testTag("ecg_hero_scale"),
                        size = 12,
                        tabular = true,
                        color = colors.contentSecondary,
                    )
                }
            }

            if (bottomFitsRow) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    GooseNumeral(
                        value = bpmValue,
                        unit = "bpm",
                        type = Core14Type.Focal(48),
                        spoken = bpmSpoken,
                        modifier = Modifier.testTag("ecg_hero_bpm"),
                    )
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                        CoreText(
                            recordingDescription,
                            modifier = Modifier.testTag("ecg_hero_description"),
                            size = 13,
                            color = colors.contentSecondary,
                        )
                        CoreText(
                            beatLabel,
                            modifier = Modifier.testTag("ecg_hero_beats"),
                            size = 12,
                            tabular = true,
                            color = colors.contentSecondary,
                        )
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    GooseNumeral(
                        value = bpmValue,
                        unit = "bpm",
                        type = Core14Type.Focal(48),
                        spoken = bpmSpoken,
                        modifier = Modifier.fillMaxWidth().testTag("ecg_hero_bpm"),
                    )
                    CoreText(
                        recordingDescription,
                        modifier = Modifier.fillMaxWidth().testTag("ecg_hero_description"),
                        size = 13,
                        color = colors.contentSecondary,
                    )
                    CoreText(
                        beatLabel,
                        modifier = Modifier.fillMaxWidth().testTag("ecg_hero_beats"),
                        size = 12,
                        tabular = true,
                        color = colors.contentSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun EcgIntervalMetric(
    title: String,
    value: String,
    fraction: Double?,
    signal: Signal,
    tag: String,
    onClick: () -> Unit,
) {
    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.testTag(tag)) {
        Column(Modifier.fillMaxWidth().padding(bottom = GooseSpacing.S8)) {
            GooseCoreNavRow(title = title, valueText = value, onClick = onClick)
            fraction?.let { frac ->
                Box(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                    GooseMeter(
                        MeterSpec(
                            mode = MeterSpec.Mode.Track,
                            samples = listOf(frac),
                            domain = 0.0..1.0,
                            signal = signal,
                            spoken = "$title $value",
                        ),
                    )
                }
            }
        }
    }
}

private fun buildEcgPlotMarkers(
    peaksMs: List<Double>,
    parsed: CoreEcgAnalysisParser.ParsedCoreEcgAnalysis,
    startMs: Long,
    endMs: Long,
    preferredBeatEndMs: Double?,
    selectedCaliper: Int,
): List<PlotSpec.VerticalMarker> {
    val visiblePeaks = peaksMs.filter { it.isFinite() && it in startMs.toDouble()..endMs.toDouble() }
    val centerMs = (startMs + endMs) * 0.5
    val anchorPeakMs = when {
        preferredBeatEndMs != null && visiblePeaks.isNotEmpty() ->
            visiblePeaks.minByOrNull { abs(it - preferredBeatEndMs) }
        visiblePeaks.isNotEmpty() ->
            visiblePeaks.minByOrNull { abs(it - centerMs) }
        else -> null
    } ?: return emptyList()

    val fid = parsed.fiducialsMs
    val out = ArrayList<PlotSpec.VerticalMarker>(4)
    val (offsetStart, offsetEnd, label, signal) = when (selectedCaliper) {
        0 -> Quadruple(fid.pOnsetMs, fid.qOnsetMs, parsed.prMs?.let { "PR · ${it.roundToInt()} ms" }, Signal.Recovery)
        1 -> Quadruple(fid.qOnsetMs, fid.jPointMs, parsed.qrsMs?.let { "QRS · ${it.roundToInt()} ms" }, Signal.Sleep)
        else -> Quadruple(fid.qOnsetMs, fid.tEndMs, parsed.qtMs?.let { "QT · ${it.roundToInt()} ms" }, Signal.Strain)
    }
    if (offsetStart != null && offsetEnd != null && offsetStart.isFinite() && offsetEnd.isFinite()) {
        val mStart = (anchorPeakMs + offsetStart).toLong()
        val mEnd = (anchorPeakMs + offsetEnd).toLong()
        if (mStart in startMs..endMs && mEnd in startMs..endMs && mEnd > mStart) {
            out += PlotSpec.VerticalMarker(mStart, label = label, signal = signal, pillAtTop = true)
            out += PlotSpec.VerticalMarker(mEnd, signal = signal)
        }
    }
    return out
}

private data class Quadruple<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

/** The two lenses on a strip's beats: the R-R scatter with its spread figures, and the median beat with its intervals. */
@Composable
private fun EcgLensDetails(model: EcgDualLensUiModel, readingId: String) {
    val colors = GooseTheme.colors
    var lens by rememberSaveable { mutableStateOf(EcgViewerLens.POINCARE) }
    val p = model.poincare
    GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
        CoreText("Beat shape and rhythm", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
        GooseCoreTabRow(
            items = EcgViewerLens.entries.map { it to it.label },
            selected = lens,
            onSelect = { lens = it },
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        )
        when (lens) {
            EcgViewerLens.POINCARE -> {
                val pairs = remember(p) { p.pairs.filter { it.kind != EcgPoincareAnalysis.PairKind.ARTIFACT }.sortedBy { it.rrNMs } }
                if (pairs.size >= 2) {
                    val pts = remember(pairs) { pairs.map { PlotSpec.Sample(it.rrNMs.toLong(), it.rrNextMs) } }
                    GoosePlot(
                        model = PlotSpec(
                            id = "ecg_poincare_$readingId",
                            mode = PlotSpec.Mode.Distribution,
                            domain = 300L..1500L,
                            values = 300.0..1500.0,
                            lanes = listOf(PlotSpec.Lane("poincare", Signal.Recovery, pts)),
                            spoken = "${p.cleanBeatPairCount} beat pairs, each interval against the next",
                            scrubEnabled = false,
                        ),
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                        twin = {},
                    ) {}
                }
                CoreText(
                    model.stabilityDetail,
                    size = 12,
                    color = colors.contentSecondary,
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                )
                GooseCoreNavRow(title = "SD1 (short term)", valueText = model.sd1Text)
                GooseCoreNavRow(title = "SD2 (long term)", valueText = model.sd2Text)
                GooseCoreNavRow(title = "SD1 / SD2", valueText = model.ratioText)
                GooseCoreNavRow(title = "SDNN · RMSSD", valueText = "${model.sdnnText} · ${model.rmssdText}")
                if (p.ectopicOrPausePairCount > 0) {
                    GooseCoreNavRow(title = "Pairs stepping over 20%", valueText = "${p.ectopicOrPausePairCount}")
                }
            }
            EcgViewerLens.MEDIAN_BEAT -> {
                if (model.templateSamplesMv.size >= 2) {
                    val fidSummary = listOfNotNull(
                        "PR ${model.prText}",
                        "QRS ${model.qrsText}",
                        "QTcF ${model.qtcText}",
                    ).joinToString(" · ")
                    GooseEcgTemplate(
                        spec = EcgTemplateSpec(
                            id = "ecg_median_template_$readingId",
                            spoken = "Median beat template, $fidSummary",
                            samplesMv = model.templateSamplesMv,
                            fiducialsLabel = fidSummary,
                            height = 104.dp,
                        ),
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                    )
                    CoreText(
                        listOfNotNull(model.beatsSummaryText, model.fiducialMarkers.joinToString(" · ") { "${it.label} ${it.offsetMsText}" }.ifEmpty { null })
                            .joinToString(" · "),
                        size = 12,
                        color = colors.contentSecondary,
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    )
                } else {
                    GooseCoreStatusRow(title = "No complete beats for a median beat")
                }
                Box(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                    GooseCoreStatRow(
                        cells = listOf(
                            "PR" to model.prText,
                            "QRS" to model.qrsText,
                            "QTcF" to model.qtcText,
                            "40 Hz alias" to model.aliasPowerText,
                        ),
                    )
                }
                CoreText(
                    if (model.fromSwiftCore) "Intervals measured on the median beat" else "Intervals are a candidate estimate",
                    size = 12,
                    color = colors.contentSecondary,
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                )
            }
        }
    }}
}
