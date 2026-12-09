package com.noop.ui.sleep

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import com.noop.analytics.SleepEpochKind
import com.noop.core.CoreRead
import com.noop.core.CoreSleepEpochs
import com.noop.prefs.TemperatureUnit
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseHypnogram
import com.noop.ui.designsystem.GooseHypnogramSpan
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseTheme
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.ui.biohack.GoosePkLuminanceMath
import com.noop.ui.biohack.formatOvernightPkSummaryAtEpoch
import com.noop.ui.designsystem.GooseOnBoardLuminanceStrip
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartOverlaySeries
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.ScrubReadout
import java.time.ZoneId
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.Column
import com.noop.ui.designsystem.GooseHypnogramGutter
import com.noop.ui.GooseLogic
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.Text
import com.noop.prefs.UnitPrefs
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.padding
import com.noop.ui.designsystem.rememberGooseDateFormats
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/** Tag on the night plot itself, so a layout test measures the chart and not the box around it. */
internal const val SLEEP_CHART_TAG = "sleep_chart"

/** Everything the night plot draws, prepared once per night; no colour and no pixel in it. */
internal class SleepNightPlotData(
    val prepared: GooseSleepEpochScrubMath.PreparedSleepNight,
    val overlay: List<GooseSleepProvenanceText.OverlaySpan>,
    val hrRange: GooseSleepProvenanceText.OvernightHrCalibration?,
    val lowest: SleepNadirSummary?,
    /** Overnight heart rate as (night fraction, 0..1 height), broken where the strap was off or the time unscored. */
    val trace: List<List<Pair<Float, Float>>>,
    val lowestPoint: Pair<Float, Float>?,
) {
    val startS: Long get() = prepared.window.startS
    val durationS: Long get() = prepared.window.durationS.coerceAtLeast(1L)
    fun fraction(ts: Long): Float = ((ts - startS).toDouble() / durationS).toFloat().coerceIn(0f, 1f)
    fun timestamp(fraction: Float): Long = startS + (fraction.coerceIn(0f, 1f) * durationS).toLong().coerceAtMost(durationS - 1)
}

internal fun sleepNightPlotData(
    night: CoreRead.Night,
    intervals: CoreSleepEpochs.Night?,
    hrPoints: List<CoreRead.HeartPoint>,
): SleepNightPlotData {
    val prepared = GooseSleepEpochScrubMath.prepare(night, intervals, hrPoints)
    val overlay = GooseSleepProvenanceText.overlaySpans(intervals)
    val range = GooseSleepProvenanceText.overnightHrCalibration(prepared, overlay)
    val lowest = computeSleepNadirSummary(night, intervals, hrPoints)
    val start = prepared.window.startS
    val duration = prepared.window.durationS.coerceAtLeast(1L).toDouble()
    fun x(ts: Long) = ((ts - start) / duration).toFloat().coerceIn(0f, 1f)
    fun y(bpm: Double) = range?.let { ((bpm - it.domain.low) / (it.domain.high - it.domain.low)).toFloat().coerceIn(0f, 1f) } ?: 0.5f
    val hr = intervals?.hr
    val trace: List<List<Pair<Float, Float>>> = if (intervals != null && hr != null && intervals.n > 0) {
        buildList {
            var run = ArrayList<Pair<Float, Float>>()
            for (i in 0 until minOf(intervals.n, hr.size, intervals.kind.size)) {
                val kind = SleepEpochKind.fromCode(intervals.kind[i])
                val bpm = hr[i]
                if (kind == SleepEpochKind.UNSCORED || kind.isExcluded || bpm == null || !bpm.isFinite()) {
                    if (run.size >= 2) add(run)
                    run = ArrayList()
                } else {
                    run.add(x(intervals.startTs + i.toLong() * intervals.epochS + intervals.epochS / 2L) to y(bpm))
                }
            }
            if (run.size >= 2) add(run)
        }
    } else {
        GooseSleepProvenanceText.maskedFallbackHrSegments(prepared.fallbackHrPoints, overlay).map { segment -> segment.map { x(it.ts) to y(it.bpm) } }
    }
    return SleepNightPlotData(prepared, overlay, range, lowest, trace, lowest?.let { x(it.nadirTs) to y(it.nadirBpm.toDouble()) })
}

/**
 * The night's stages: each stage on its own lane with its name in the left gutter, overnight heart rate over them and
 * a ring on its lowest point. A tap or drag reports the instant through [onScrub].
 */
@Composable
internal fun SleepStagesPlot(
    data: SleepNightPlotData,
    records: List<SleepRecord>,
    activeTs: Long?,
    dates: GooseDateFormats,
    zone: ZoneId,
    asleepText: String,
    onScrub: (Long) -> Unit,
    onStep: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val spans = remember(data, tokens) {
        data.prepared.stages.mapNotNull { stage ->
            val resolved = resolveHypnogramStage(stage.stage)
            val color = when (resolved) {
                HypnogramStage.WAKE -> tokens.stageAwake
                HypnogramStage.REM -> tokens.stageRem
                HypnogramStage.LIGHT -> tokens.stageLight
                HypnogramStage.ASLEEP -> tokens.stageAsleep
                HypnogramStage.DEEP -> tokens.stageDeep
                HypnogramStage.UNKNOWN -> return@mapNotNull null
            }
            GooseHypnogramSpan(data.fraction(stage.start), data.fraction(stage.end), resolved.lane, color)
        }
    }
    // Time with no stage is shaded across every lane: unscored blocks and intervals the scorer left out.
    val shaded = remember(data) {
        data.prepared.stages.filter { resolveHypnogramStage(it.stage) == HypnogramStage.UNKNOWN }
            .map { data.fraction(it.start)..data.fraction(it.end) } +
            data.overlay.filter { it.kind == SleepEpochKind.UNSCORED || it.kind.isExcluded }
                .map { data.fraction(it.startTs)..data.fraction(it.endTs) }
    }
    val marks = remember(data, records) { records.map { data.fraction(it.instant) } }
    val start = dates.time(data.startS, zone)
    val end = dates.time(data.prepared.window.endS, zone)
    // A3: whole hours every 2 h under the plot, and the wake time left of its line at the night's end. The
    // hypnogram's own end labels are left blank so this lane sits in their row.
    val axis = remember(data, dates, zone) { hypnogramHours(data, zone) { dates.time(it, zone) } }
    Box(modifier) {
        GooseHypnogram(
            lanes = listOf(GooseGlossary.STAGE_AWAKE, GooseGlossary.STAGE_REM, GooseGlossary.STAGE_LIGHT, GooseGlossary.STAGE_DEEP),
            spans = spans,
            startLabel = "",
            endLabel = "",
            modifier = Modifier.fillMaxSize().testTag(SLEEP_CHART_TAG).semantics {
                contentDescription = "Sleep stages from $start to $end, $asleepText asleep"
                customActions = listOf(
                    CustomAccessibilityAction("Earlier") { onStep(-1); true },
                    CustomAccessibilityAction("Later") { onStep(1); true },
                )
            },
            trace = data.trace,
            tracePoint = data.lowestPoint,
            shaded = shaded,
            marks = marks,
            activeFraction = activeTs?.let(data::fraction),
            onScrub = { onScrub(data.timestamp(it)) },
        )
        RulerLabels(
            texts = listOf(RulerText("woke $end", 1f, color = tokens.contentSecondary)) +
                axis.map { (f, label) -> RulerText(label, f, center = true, color = tokens.contentTertiary) },
            obstacles = emptyList(),
            modifier = Modifier.align(Alignment.BottomStart).padding(start = GooseHypnogramGutter),
            inset = GooseSpacing.Zero,
        )
    }
}

/** Whole hours inside the night, every 2 h from the first one, as (night fraction, label). */
internal fun hypnogramHours(data: SleepNightPlotData, zone: ZoneId, label: (Long) -> String): List<Pair<Float, String>> {
    val first = java.time.Instant.ofEpochSecond(data.startS).atZone(zone).truncatedTo(java.time.temporal.ChronoUnit.HOURS).plusHours(1)
    val endS = data.startS + data.durationS
    return generateSequence(first) { it.plusHours(2) }.map { it.toEpochSecond() }.takeWhile { it < endS }
        .map { data.fraction(it) to label(it) }.toList()
}

/** Spreads [values] over [low]..[high] so a second measure can share the heart-rate axis as a shape, not a number. */
private fun rescaled(values: List<Double?>, low: Double, high: Double): List<Double?> {
    val finite = values.filterNotNull().filter { it.isFinite() }
    val min = finite.minOrNull() ?: return values.map { null }
    val span = (finite.max() - min).takeIf { it > 0.0 } ?: return values.map { v -> v?.let { (low + high) / 2.0 } }
    return values.map { v -> v?.takeIf { it.isFinite() }?.let { low + (it - min) / span * (high - low) } }
}

/** At most this many points per line: a night of 30-second intervals is averaged down to it. */
private const val VITALS_MAX_POINTS = 240

/**
 * The night's vitals as one series: heart rate on its own axis, with breathing-linked variation (RSA), movement and
 * skin temperature overlaid as shapes on that axis. Their real values are read from the scrub readout.
 */
internal fun sleepVitalsSeries(data: SleepNightPlotData, revision: Long, dates: GooseDateFormats, zone: ZoneId): GooseChartSeries {
    val intervals = data.prepared.epochs
    val n = intervals?.n ?: 0
    val key = DatasetKey("night", "sleep_vitals", "${data.startS}:${data.prepared.window.endS}:$n", zone.id, revision)
    val step = maxOf(1, (n + VITALS_MAX_POINTS - 1) / VITALS_MAX_POINTS)
    fun scorable(i: Int) = intervals != null && SleepEpochKind.fromCode(intervals.kind[i]).let { it != SleepEpochKind.UNSCORED && !it.isExcluded }
    fun bucketed(values: List<Double?>?): List<Double?> = (0 until n step step).map { from ->
        (from until minOf(from + step, n)).mapNotNull { i -> values?.getOrNull(i)?.takeIf { it.isFinite() && scorable(i) } }
            .takeIf { it.isNotEmpty() }?.average()
    }
    val times = (0 until n step step).map { from -> intervals!!.startTs + (from + step / 2.0).toLong() * intervals.epochS }
    val hr: List<Pair<Long, Double?>> = if (intervals?.hr != null) times.zip(bucketed(intervals.hr))
        else data.prepared.fallbackHrPoints.map { it.ts to it.bpm.takeIf { bpm -> bpm.isFinite() } }
    fun points(values: List<Pair<Long, Double?>>) = values.map { (ts, v) ->
        ChartPoint(xKey = ts.toString(), xFraction = data.fraction(ts).toDouble(), epochS = ts, value = v)
    }
    val low = data.hrRange?.minBpm ?: 40.0
    val high = data.hrRange?.maxBpm ?: 80.0
    fun overlay(id: String, label: String, role: GooseChartColorRole, values: List<Double?>?): ChartOverlaySeries? =
        values?.takeIf { intervals?.hr != null }?.let { ChartOverlaySeries(id, label, role, points(times.zip(rescaled(bucketed(it), low, high))), dashed = true) }
    return GooseChartSeries(
        datasetKey = key,
        kicker = "Overnight vitals",
        title = "",
        unit = "bpm",
        markStyle = ChartMarkStyle.LINE,
        colorRole = GooseChartColorRole.PRIMARY,
        points = points(hr),
        overlaySeries = listOfNotNull(
            overlay("rsa", "RSA", GooseChartColorRole.RECOVERY, intervals?.rsa),
            overlay("movement", "Movement", GooseChartColorRole.STRAIN, intervals?.motion),
            overlay("skin", GooseGlossary.SKIN_TEMP_SHORT, GooseChartColorRole.SLEEP, intervals?.skinC),
        ),
        xTicks = listOf(
            PositionedXTick(0.0, dates.time(data.startS, zone), data.startS),
            PositionedXTick(1.0, dates.time(data.prepared.window.endS, zone), data.prepared.window.endS),
        ),
        valueFormatter = { "${it.roundToInt()} bpm" },
        restSummaryValue = data.hrRange?.let { "${it.minBpm.roundToInt()}–${it.maxBpm.roundToInt()} bpm" } ?: "—",
        restSummaryTag = "Range",
        supportsDayJump = false,
        coverageUnit = "points",
    )
}

/** The Vitals tab: the series above on the one chart, reporting the scrubbed instant through [onScrub]. */
@Composable
internal fun SleepVitalsPlot(
    data: SleepNightPlotData,
    revision: Long,
    dates: GooseDateFormats,
    zone: ZoneId,
    temp: TemperatureUnit,
    onScrub: (Long?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val series = remember(data, revision, dates, zone) { sleepVitalsSeries(data, revision, dates, zone) }
    Box(modifier) { GooseScrubbableChart(
        series = series,
        modifier = Modifier.testTag(SLEEP_CHART_TAG),
        plotHeight = GoosePlotHeight.Compact,
        showReadout = false,
        showRangeStrip = false,
        onActiveIndexChanged = { index -> onScrub(index?.let { series.points.getOrNull(it)?.epochS }) },
        customReadoutFor = { _, point ->
            val readout = point.epochS?.let { GooseSleepEpochScrubMath.readoutAtTimestamp(data.prepared, it, zone, temp, dates) }
            ScrubReadout(
                primaryLabel = point.epochS?.let { dates.time(it, zone) }.orEmpty(),
                contextLabel = readout?.hudLine2.orEmpty(),
                valueText = point.value?.let { "${it.roundToInt()} bpm" } ?: "—",
            )
        },
    ) }
}

/**
 * The night's stages on their own, with their readout line, for a host that places them outside the night page.
 * [docked] is drawn under the plot on the plot's time axis and receives the scrubbed instant.
 */
@Composable
fun SleepNightStages(
    night: CoreRead.Night,
    hrPoints: List<CoreRead.HeartPoint>,
    intervals: CoreSleepEpochs.Night?,
    asleepMinutes: Double?,
    zone: ZoneId = ZoneId.systemDefault(),
    modifier: Modifier = Modifier,
    records: List<SleepRecord> = emptyList(),
    onActiveTimestampChanged: ((Long?) -> Unit)? = null,
    docked: (@Composable (activeTs: Long?) -> Unit)? = null,
) {
    val dates = rememberGooseDateFormats()
    val context = LocalContext.current
    val temp = remember(context) { UnitPrefs.temperature(context) }
    val data = remember(night, intervals, hrPoints) { sleepNightPlotData(night, intervals, hrPoints) }
    var activeTs by rememberSaveable(night.startTs, night.endTs) { mutableStateOf<Long?>(null) }
    LaunchedEffect(activeTs) { onActiveTimestampChanged?.invoke(activeTs) }
    val active = activeTs?.let { GooseSleepEpochScrubMath.readoutAtTimestamp(data.prepared, it, zone, temp, dates) }
    Column(modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
        SleepStagesPlot(
            data, records, activeTs, dates, zone, GooseLogic.formatDurationMinutes(asleepMinutes),
            onScrub = { activeTs = it },
            onStep = { delta -> activeTs = GooseSleepEpochScrubMath.nudgeTimestamp(data.prepared, activeTs ?: data.startS, delta) },
            modifier = Modifier.height(GooseSpacing.SheetListMax),
        )
        if (docked != null) Column(Modifier.padding(start = GooseHypnogramGutter)) { docked(activeTs) }
        Text(
            active?.let { GooseSleepProvenanceText.scrubLine(it, vitals = false) } ?: GooseSleepProvenanceText.lowestHrLine(data.lowest).orEmpty(),
            Modifier.padding(vertical = GooseSpacing.S8),
            style = GooseType.Caption.copy(color = GooseTheme.tokens.contentPrimary),
        )
    }
}

@Composable
internal fun SleepOnBoardView(snapshot: PkPreSleepContextSnapshot, activeTs: Long?) {
    if (snapshot.activeCompounds.isEmpty() && snapshot.weeklyDepots.isEmpty()) return
    val strip = remember(snapshot) {
        GoosePkLuminanceMath.buildStrip(GoosePkLuminanceMath.laneInputsFromPreSleep(snapshot), snapshot.nightStartEpochSec, snapshot.nightEndEpochSec, bedtimeEpochSec = null)
    }
    strip?.let { GooseOnBoardLuminanceStrip(model = it, crosshairEpochSec = activeTs) }
    activeTs?.let { formatOvernightPkSummaryAtEpoch(snapshot, it) }?.let {
        Text(it, style = GooseType.Caption.copy(color = GooseTheme.tokens.contentSecondary), maxLines = 1)
    }
}
