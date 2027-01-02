package com.noop.ui.trends

import com.noop.domain.GooseSessionClocks
import com.noop.ui.presenter.TrendsPresenter
import com.noop.data.TrendsDto
import com.noop.core.CoreRead
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseFormatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.noop.biohack.pk.PeltChangePoints
import com.noop.biohack.pk.PeltShiftSignificance
import com.noop.biohack.pk.GooseSeriesStats
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseBadgeTag
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.trends.GooseMetricKey
import com.noop.domain.GooseLogic

import com.noop.data.DailyMetric
import com.noop.ui.presenter.TrendLaneBaselineIqr
import com.noop.ui.presenter.TrendPeltMarker
import com.noop.ui.glossary.GooseGlossary
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class TrendRegimeShiftFinding(
    val laneId: String,
    val laneLabel: String,
    val dayIndex: Int,
    val day: LocalDate?,
    val preMean: Double,
    val postMean: Double,
    val pooledSd: Double,
    val snr: Double,
    val preText: String,
    val postText: String,
    val unitDeltaText: String,
    val compactDeltaText: String,
    val pooledSdText: String,
    val snrText: String,
) {
    val isUp: Boolean get() = postMean > preMean
    val headline: String get() = "$laneLabel shifted ${if (isUp) "up" else "down"}"
}

internal data class TrendRollingDeltaItem(
    val metric: GooseMetricKey,
    val laneLabel: String,
    val recentSevenDayText: String,
    val vsPriorSevenDayText: String,
    val vsThirtyDayText: String,
    val scoredDaysInSeven: Int,
)

internal object TrendsRegimeShifts {
    const val MIN_SEGMENT_DAYS: Int = 7
    private const val SNR_CEILING: Double = 100.0

    fun detectForSeries(
        laneId: String,
        laneLabel: String,
        values: List<Double?>,
        days: List<LocalDate>,
        maxShifts: Int = if (values.size <= 30) 1 else 2,
    ): List<TrendRegimeShiftFinding> {
        if (maxShifts <= 0 || values.isEmpty()) return emptyList()
        val finiteValues = ArrayList<Double>(values.size)
        val dayIndices = ArrayList<Int>(values.size)
        for (index in values.indices) {
            val v = values[index]
            if (v != null && v.isFinite()) {
                finiteValues.add(v)
                dayIndices.add(index)
            }
        }
        val segments = PeltChangePoints.detect(finiteValues, minSegmentLength = MIN_SEGMENT_DAYS).segments

        val rawShifts = PeltShiftSignificance.shifts(segments).map { shift ->
            val dayIdx = dayIndices[shift.next.start]
            TrendRegimeShiftFinding(
                laneId = laneId,
                laneLabel = laneLabel,
                dayIndex = dayIdx,
                day = days.getOrNull(dayIdx),
                preMean = shift.previous.mean,
                postMean = shift.next.mean,
                pooledSd = shift.pooledSd,
                snr = shift.snr,
                preText = formatLaneValue(laneId, shift.previous.mean),
                postText = formatLaneValue(laneId, shift.next.mean),
                unitDeltaText = formatLaneDeltaWithUnit(laneId, shift.delta),
                compactDeltaText = formatLaneCompactDelta(laneId, shift.delta),
                pooledSdText = formatLaneSpread(laneId, shift.pooledSd),
                snrText = if (shift.snr >= SNR_CEILING) "≥ 100" else String.format(Locale.US, "%.1f", shift.snr),
            )
        }.toMutableList()
        rawShifts.sortWith { a, b ->
            if (a.snr == b.snr) a.dayIndex.compareTo(b.dayIndex) else b.snr.compareTo(a.snr)
        }
        return rawShifts.take(maxShifts)
    }

    fun toPeltMarkers(findings: List<TrendRegimeShiftFinding>): List<TrendPeltMarker> =
        findings.map { f ->
            TrendPeltMarker(
                laneId = f.laneId,
                dayIndex = f.dayIndex,
                deltaLabel = f.compactDeltaText,
            )
        }

    fun computeThirtyDayIqrByLane(
        recentDays: List<DailyMetric>,
        anchor: LocalDate,
    ): Map<String, TrendLaneBaselineIqr?> {
        val earliest = anchor.minusDays(29L).toString()
        val latest = anchor.toString()
        val windowRows = recentDays.filter { it.day in earliest..latest }
        fun iqrOf(pick: (DailyMetric) -> Double?): TrendLaneBaselineIqr? {
            // The interquartile band is the engine's definition, the same one the dose page and Swift use.
            val finite = windowRows.mapNotNull { row -> pick(row)?.takeIf { it.isFinite() } }
            if (finite.size < 4) return null
            return TrendLaneBaselineIqr(
                q25 = GooseSeriesStats.quantile(finite, 0.25) ?: return null,
                q75 = GooseSeriesStats.quantile(finite, 0.75) ?: return null,
                supportDays = finite.size.coerceAtMost(30),
            )
        }
        return mapOf(
            GooseMetricKey.Charge.name to iqrOf { it.recovery },
            GooseMetricKey.SleepMinutes.name to iqrOf { it.totalSleepMin?.takeIf { m -> m > 0.0 } },
            GooseMetricKey.Hrv.name to iqrOf { it.avgHrv },
            GooseMetricKey.RestingHr.name to iqrOf { it.restingHr?.toDouble() },
            GooseMetricKey.SpO2.name to iqrOf { it.spo2Pct },
        )
    }

    /** The five measures of the sheet of 7-day changes, with the value of a day of each. */
    private val ROLLING: List<Triple<GooseMetricKey, String, (DailyMetric) -> Double?>> = listOf(
        Triple(GooseMetricKey.Charge, GooseGlossary.RECOVERY) { it.recovery },
        Triple(GooseMetricKey.SleepMinutes, GooseGlossary.SLEEP) { it.totalSleepMin?.takeIf { m -> m > 0.0 } },
        Triple(GooseMetricKey.Hrv, GooseGlossary.HRV_SHORT) { it.avgHrv },
        Triple(GooseMetricKey.RestingHr, GooseGlossary.RESTING_HR_SHORT) { it.restingHr?.toDouble() },
        Triple(GooseMetricKey.SpO2, GooseGlossary.SPO2_SHORT) { it.spo2Pct },
    )

    /** The daily rows as `goose.trends` takes them, for the week against the week before. */
    fun rollingInputs(recentDays: List<DailyMetric>): Map<String, List<Pair<LocalDate, Double>>> = ROLLING.associate { (metric, _, pick) ->
        metric.name to recentDays.mapNotNull { row -> pick(row)?.takeIf { it.isFinite() }?.let { LocalDate.parse(row.day) to it } }
    }

    /**
     * The sheet of 7-day changes, all of it the core's: the week and its change against the 30 days before it
     * (`read.weekChange`), and against the week before (`goose.trends`). Null for either: it could not be read.
     */
    fun rollingDeltas(month: Map<String, CoreRead.MonthChange>?, week: TrendsDto?): List<TrendRollingDeltaItem> =
        ROLLING.map { (metric, label, _) ->
            val answer = metric.coreReadMetric?.let { month?.get(it.key) }
            val prior = TrendsPresenter.rowSummary(week, metric.name)
            val vsPriorText = prior?.delta?.let { "${formatLaneDeltaWithUnit(metric.name, it)} vs prior 7d" }
                ?: if (week == null || week.daysLeftOut == null) GooseFormatter.comparisonNotLoaded("prior 7d") else "No prior 7d"
            val vs30Text = when {
                month == null -> GooseFormatter.comparisonNotLoaded("30d")
                answer?.change != null -> "${formatLaneDeltaWithUnit(metric.name, answer.change)} vs 30d"
                // The side that is short says how many days it has of those it needs.
                else -> listOfNotNull(answer?.recent, answer?.earlier).firstOrNull { it.mean == null }
                    ?.let { GooseMissing.TooFewDays(it.days, it.needed).text } ?: "—"
            }
            TrendRollingDeltaItem(
                metric = metric,
                laneLabel = label,
                recentSevenDayText = answer?.recent?.mean?.let { formatLaneValue(metric.name, it) } ?: "—",
                vsPriorSevenDayText = vsPriorText,
                vsThirtyDayText = vs30Text,
                scoredDaysInSeven = answer?.recent?.days ?: 0,
            )
        }

    private fun signedIntText(delta: Double): String {
        val mag = abs(delta).roundToInt()
        val sign = if (delta < 0.0 && mag > 0) "−" else "+"
        return "$sign$mag"
    }

    internal fun formatLaneValue(laneId: String, value: Double): String = when (laneId) {
        GooseMetricKey.SleepMinutes.name -> GooseLogic.formatDurationMinutes(value)
        GooseMetricKey.Hrv.name -> "${value.roundToInt()} ms"
        GooseMetricKey.RestingHr.name -> "${value.roundToInt()} bpm"
        GooseMetricKey.Charge.name, GooseMetricKey.SpO2.name -> "${value.roundToInt()}%"
        else -> "${value.roundToInt()}"
    }

    internal fun formatLaneCompactDelta(laneId: String, delta: Double): String = when (laneId) {
        GooseMetricKey.SleepMinutes.name -> "${signedIntText(delta)}m"
        else -> signedIntText(delta)
    }

    internal fun formatLaneDeltaWithUnit(laneId: String, delta: Double): String = when (laneId) {
        GooseMetricKey.SleepMinutes.name -> "${signedIntText(delta)}m"
        GooseMetricKey.Hrv.name -> "${signedIntText(delta)} ms"
        GooseMetricKey.RestingHr.name -> "${signedIntText(delta)} bpm"
        GooseMetricKey.Charge.name, GooseMetricKey.SpO2.name -> "${signedIntText(delta)}%"
        else -> signedIntText(delta)
    }

    internal fun formatLaneSpread(laneId: String, sd: Double): String {
        val num = String.format(Locale.US, "%.1f", sd)
        return when (laneId) {
            GooseMetricKey.SleepMinutes.name -> "$num min"
            GooseMetricKey.Hrv.name -> "$num ms"
            GooseMetricKey.RestingHr.name -> "$num bpm"
            GooseMetricKey.Charge.name, GooseMetricKey.SpO2.name -> "$num%"
            else -> num
        }
    }
}

/** Input series bundle for rendering one regime-shift analysis inside [TrendsRegimeShiftDetailContent]. */
internal data class TrendRegimeShiftSeries(
    val finding: TrendRegimeShiftFinding,
    val days: List<LocalDate>,
    val values: List<Double?>,
    val signal: Signal,
)

/**
 * Core-21 Slava regime-shift detail panel: `Tier.Instrument` hero wash header with focal
 * dot-matrix deltas, recessed `#040507` [Core21GraphWell] step plot(s) with unbridged gaps,
 * exposure timeline, and honest non-causal interpretation note.
 * Zero algorithm acronyms in primary chrome.
 */
@Composable
internal fun TrendsRegimeShiftDetailContent(
    series: List<TrendRegimeShiftSeries>,
    exposureNotes: List<Triple<String, String, Signal>> = emptyList(),
    windowDays: Int = 28,
    dayFormatter: (LocalDate) -> String = { it.toString() },
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val primary = series.firstOrNull()
    val heroSignal = primary?.signal ?: Signal.Neutral
    val shiftDateText = primary?.finding?.day?.let(dayFormatter) ?: "No shift"
    val zone = GooseSessionClocks.current().zone

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("trends_regime_shift_detail_content"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        GooseSurface(
            tier = Tier.Instrument,
            wash = Wash.Hero(heroSignal),
            cornerMark = false,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(GooseSpacing.S16),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoreText(
                        text = "BASELINE SHIFT · ${windowDays}D",
                        role = GooseType.DiagnosticsMono,
                        color = tokens.coreInkTertiary,
                        maxLines = 1,
                    )
                    GooseBadgeTag(
                        text = shiftDateText,
                        textColor = tokens.sigCaffeine,
                        mono = true,
                    )
                }

                if (series.isEmpty()) {
                    CoreText(
                        text = "No sustained baseline shifts detected across this window.",
                        role = GooseType.Caption,
                        color = tokens.coreMeta,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
                    ) {
                        series.take(2).forEach { spec ->
                            val f = spec.finding
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                                GooseNumeral(
                                    value = f.compactDeltaText,
                                    unit = when (f.laneId) {
                                        GooseMetricKey.Hrv.name -> "ms"
                                        GooseMetricKey.SleepMinutes.name -> "min"
                                        GooseMetricKey.RestingHr.name -> "bpm"
                                        GooseMetricKey.Charge.name, GooseMetricKey.SpO2.name -> "%"
                                        else -> null
                                    },
                                    type = Core14Type.Focal(32),
                                    spoken = "${f.laneLabel} ${f.unitDeltaText}",
                                )
                                CoreText(
                                    text = "${f.laneLabel} · ${f.preText} → ${f.postText}",
                                    role = GooseType.AxisTabular,
                                    color = tokens.contentSecondary,
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(GooseSpacing.S8),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                        ) {
                            series.forEach { spec ->
                                val f = spec.finding
                                val plotSpec = remember(spec, zone) {
                                    buildRegimeShiftPlotSpec(spec, zone, dayFormatter)
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        CoreText(
                                            text = f.laneLabel,
                                            role = GooseType.AxisTabular,
                                            color = tokens.contentPrimary,
                                            weight = FontWeight.Medium,
                                            maxLines = 1,
                                        )
                                        CoreText(
                                            text = "${f.preText} → ${f.postText}",
                                            role = GooseType.DiagnosticsMono,
                                            color = tokens.coreMeta,
                                            maxLines = 1,
                                        )
                                    }
                                    GoosePlot(
                                        model = plotSpec,
                                        twin = {},
                                        modifier = Modifier.fillMaxWidth(),
                                        send = {},
                                    )
                                }
                            }
                        }
                    }

                    primary?.finding?.let { f ->
                        GooseRow(
                            model = RowSpec(
                                mode = RowSpec.Mode.StatColumns,
                                columns = listOf(
                                    RowSpec.Stat("Before", f.preText),
                                    RowSpec.Stat("After", f.postText),
                                    RowSpec.Stat("Change", f.unitDeltaText),
                                    RowSpec.Stat("Spread", f.pooledSdText),
                                ),
                            ),
                            leading = {},
                            trailing = {},
                            send = {},
                        )
                    }
                }
            }
        }

        if (exposureNotes.isNotEmpty()) {
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(GooseSpacing.S12),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    CoreText(
                        text = "Exposure timeline",
                        role = GooseType.SectionHeading,
                        color = tokens.contentPrimary,
                        weight = FontWeight.SemiBold,
                    )
                    exposureNotes.forEach { (title, value, sig) ->
                        val valColor = when (sig) {
                            Signal.Danger -> tokens.sigDanger
                            Signal.Recovery -> tokens.sigMint
                            Signal.Warning -> tokens.sigCaffeine
                            Signal.Oxygen -> tokens.sigOxygen
                            Signal.Sleep -> tokens.sigSleep
                            else -> tokens.contentSecondary
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = GooseSpacing.S4),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CoreText(title, role = GooseType.TabularSmall, color = tokens.contentPrimary, maxLines = 1)
                            CoreText(value, role = GooseType.DiagnosticsMono, color = valColor, maxLines = 1)
                        }
                    }
                }
            }
        }

        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(GooseSpacing.S16),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                CoreText(
                    text = "Timing note",
                    role = GooseType.CardTitle,
                    color = tokens.contentPrimary,
                    weight = FontWeight.SemiBold,
                )
                CoreText(
                    text = "A detected shift marks when the rolling baseline moved. Timing alone cannot establish a cause.",
                    role = GooseType.Caption,
                    color = tokens.coreMeta,
                )
            }
        }
    }
}

private fun buildRegimeShiftPlotSpec(
    spec: TrendRegimeShiftSeries,
    zone: ZoneId,
    dayFormatter: (LocalDate) -> String,
): PlotSpec {
    val f = spec.finding
    val count = minOf(spec.days.size, spec.values.size)
    val epochs = (0 until count).map { idx ->
        spec.days[idx].atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    }
    val domainStart = epochs.firstOrNull() ?: 0L
    val domainEnd = epochs.lastOrNull()?.coerceAtLeast(domainStart + 1L) ?: 1L
    val shiftEpoch = epochs.getOrNull(f.dayIndex.coerceIn(0, (count - 1).coerceAtLeast(0))) ?: domainStart

    val rawSamples = (0 until count).map { idx ->
        val v = spec.values[idx]?.takeIf { it.isFinite() }
        PlotSpec.Sample(epochs[idx], v, source = f.laneLabel)
    }
    val meanSamples = (0 until count).map { idx ->
        val mean = if (idx < f.dayIndex) f.preMean else f.postMean
        PlotSpec.Sample(epochs[idx], mean, source = "Segment mean")
    }
    val finite = rawSamples.mapNotNull { it.value } + listOf(f.preMean, f.postMean)
    val lo = finite.minOrNull() ?: 0.0
    val hi = finite.maxOrNull() ?: 1.0
    val pad = ((hi - lo) * 0.18).coerceAtLeast(1.0)
    return PlotSpec(
        id = "regime_shift_${f.laneId}",
        mode = PlotSpec.Mode.Line,
        domain = domainStart..domainEnd,
        lanes = listOf(
            PlotSpec.Lane("raw_${f.laneId}", spec.signal, rawSamples, endpoint = true),
            PlotSpec.Lane("mean_${f.laneId}", Signal.Neutral, meanSamples, dashed = true),
        ),
        markers = listOf(
            PlotSpec.VerticalMarker(
                epochMs = shiftEpoch,
                label = f.day?.let(dayFormatter) ?: "Shift",
                signal = Signal.Caffeine,
                dashed = true,
            ),
        ),
        values = (lo - pad)..maxOf(lo - pad + 1.0, hi + pad),
        spoken = "${f.headline}, ${f.preText} to ${f.postText}",
        height = 104.dp,
        scrubEnabled = false,
        axisLabels = true,
        axisFormat = PlotSpec.AxisFormat.CalendarDays,
    )
}
