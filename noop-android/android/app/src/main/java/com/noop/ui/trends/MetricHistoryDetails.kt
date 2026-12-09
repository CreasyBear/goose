package com.noop.ui.trends

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.core.CoreMetricDetail
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDivergingEffectBar
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.today.GooseAskCoachDoor
import com.noop.ui.recovery.GooseChargeProvenanceText
import com.noop.ui.GooseLogic
import com.noop.ui.biohack.TrendsStepMarkersBlock
import com.noop.ui.today.buildMetricAskCoachSummary
import com.noop.ui.today.rememberAskCoachAllowed
import java.time.LocalDate
import java.util.Locale
import kotlin.math.exp
import kotlin.math.roundToInt

/** Everything the rows under the history chart read. */
internal class MetricHistoryDetails(
    val metric: GooseMetricKey,
    val range: GooseChartRange,
    val anchor: LocalDate,
    val loaded: GooseMetricSeriesLoader.LoadedMetricDetail?,
    val series: GooseChartSeries?,
    val rows: TrendsRowsSnapshot?,
    val unitSystem: UnitSystem,
    val temp: TemperatureUnit,
    val ghostMetric: GooseMetricKey?,
    val pkAvailable: Boolean,
    val showPkMarkers: Boolean,
    val pkMarkersSnap: PkMultiWeekStepMarkersSnapshot?,
    val scrubbedDayIso: String?,
    val supportsShadow: Boolean,
    val showShadow: Boolean,
    val isSleepStageMetric: Boolean,
    val showStackedStages: Boolean,
    val stackedActive: Boolean,
)

internal fun LazyListScope.metricHistoryItems(
    d: MetricHistoryDetails,
    onTogglePk: (Boolean) -> Unit,
    onToggleShadow: (Boolean) -> Unit,
    onToggleStacked: (Boolean) -> Unit,
    onGhost: (GooseMetricKey) -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenTrendsOverlay: (compoundId: String?) -> Unit,
    onAskCoach: ((title: String, summary: String) -> Unit)?,
) {
    val metric = d.metric
    val ins = d.loaded?.insights
    val fmt = { v: Double? -> metric.formatValue(v, system = d.unitSystem, temp = d.temp) }

    if (ins != null && ins.n > 0) item(key = "window_stats", contentType = "section") {
        GooseSection(title = "This window") {
            GooseRecordRow(
                title = "Average",
                subtitle = ins.delta?.let { delta ->
                    val pct = ins.pctChange?.let { String.format(Locale.US, " (%+.1f%%)", it).replace('-', '−') }.orEmpty()
                    val suffix = when (d.range) {
                        GooseChartRange.D7 -> "7-day average vs the 7 days before"
                        GooseChartRange.D14 -> "14-day average vs the 14 days before"
                        GooseChartRange.D30 -> "30-day average vs the 30 days before"
                        GooseChartRange.D90 -> "90-day average vs the 90 days before"
                        GooseChartRange.Y1 -> "1-year average vs the year before"
                        GooseChartRange.ALL -> "period average vs prior window"
                    }
                    listOfNotNull(metric.formatDelta(delta, d.unitSystem, d.temp)?.plus(pct), suffix).joinToString(" · ")
                },
                subtitleMaxLines = 2,
                trailingText = fmt(ins.mean),
                showChevron = false,
            )
            GooseHairlineDivider()
            d.series?.let { usualBandText(metric, it, d.unitSystem, d.temp) }?.let {
                GooseKeyValueRow(key = if (metric == GooseMetricKey.Strain) "Target range" else "Usual range", value = it)
            }
            GooseKeyValueRow(key = "Days with data", value = "${ins.n}", showRule = false)
        }
    }

    if (d.stackedActive && d.loaded != null) item(key = "stage_share", contentType = "section") {
        val tokens = GooseTheme.tokens
        val (deep, rem, light) = stackedStageAverages(d.loaded.sleepStageStacks)
        val total = listOfNotNull(deep, rem, light).sum().takeIf { it > 0.0 }
        GooseSection(title = "Stage share") {
            if (total != null) GooseProportionTrack(
                shares = listOf(
                    GooseProportionShare(((deep ?: 0.0) / total).toFloat(), tokens.stageDeep),
                    GooseProportionShare(((rem ?: 0.0) / total).toFloat(), tokens.stageRem),
                    GooseProportionShare(((light ?: 0.0) / total).toFloat(), tokens.stageLight),
                ),
            )
            GooseStatStrip(
                cells = listOf(
                    GooseStatCell(GooseGlossary.STAGE_DEEP, deep?.let { GooseLogic.formatDurationMinutes(it) } ?: "—", valueColor = tokens.stageDeep),
                    GooseStatCell(GooseGlossary.STAGE_REM, rem?.let { GooseLogic.formatDurationMinutes(it) } ?: "—", valueColor = tokens.stageRem),
                    GooseStatCell(GooseGlossary.STAGE_LIGHT, light?.let { GooseLogic.formatDurationMinutes(it) } ?: "—", valueColor = tokens.stageLight),
                ),
                showTopRule = false, showBottomRule = false,
            )
        }
    }

    // Overlays are switches, so they look like the switches they are.
    if (d.pkAvailable || d.supportsShadow || d.isSleepStageMetric || d.ghostMetric != null) item(key = "overlay_rows", contentType = "section") {
        GooseSection(title = "Overlay") {
            if (d.pkAvailable) GooseSwitchRow(title = "Dose overlay", subtitle = null, checked = d.showPkMarkers, onCheckedChange = onTogglePk)
            d.ghostMetric?.let { ghost ->
                GooseSwitchRow(title = "Compared with ${ghost.shortLabel}", subtitle = null, checked = true, onCheckedChange = { onGhost(ghost) })
            }
            if (d.supportsShadow) {
                GooseSwitchRow(title = GooseGlossary.PRIOR_SEVEN_DAY_LINE, subtitle = null, checked = d.showShadow, onCheckedChange = onToggleShadow)
            } else if (d.isSleepStageMetric) {
                GooseSwitchRow(title = "Sleep stages", subtitle = "Scrub a night for its Deep, REM and Light split", checked = d.showStackedStages, onCheckedChange = onToggleStacked)
            }
        }
    }

    // The metrics of the same group; each row opens that metric's own page (its value is on the row).
    val groupMetrics = GooseMetricKey.trendsSwitcherMetrics.filter { it.group == metric.group }
    if (groupMetrics.size > 1) item(key = "group_metrics", contentType = "section") {
        val context = LocalContext.current
        GooseSection(title = metric.group.label) {
            groupMetrics.forEachIndexed { i, m ->
                if (i > 0) GooseHairlineDivider()
                val summary = d.rows?.byMetric?.get(m)
                GooseRecordRow(
                    title = m.shortLabel,
                    trailingText = trendsRowValueText(m, summary?.copy(delta = null), d.rows?.sleepDebtBalance, GooseMetricSeriesLoader.unitSystemFor(context, m), d.temp),
                    showChevron = m != metric,
                    onClick = if (m == metric) null else ({ onOpenMetric(m, d.range) }),
                )
            }
        }
    }

    // Dose steps over several weeks, with the door to the 30 to 90 day overlay.
    val activePkSnap = d.pkMarkersSnap
    if (d.showPkMarkers && activePkSnap != null) item(key = "dose_legend", contentType = "section") {
        TrendsStepMarkersBlock(snapshot = activePkSnap, selectedDayIso = d.scrubbedDayIso, onOpenTrendsOverlay = { onOpenTrendsOverlay(activePkSnap.markers.lastOrNull()?.compoundId) })
    }

    if (d.showShadow && d.supportsShadow && d.loaded != null) item(key = "shadow_diagnostics", contentType = "section") {
        val sh = d.loaded.shadow
        GooseSection(title = "Shadow readings") {
            if (metric == GooseMetricKey.Hrv) {
                GooseKeyValueRow(
                    key = "HRV long-term",
                    value = sh.hrvLtRmssd.lastOrNull()?.second?.let { String.format(Locale.US, "%.1f ms", it) } ?: "—",
                    delta = sh.latestMaskCoverage?.let { "${(it * 100.0).roundToInt()}% masked" },
                )
                GooseKeyValueRow(
                    key = "Artefact share",
                    value = sh.latestArtefactFrac?.let { String.format(Locale.US, "%.1f%%", it * 100.0) } ?: "—",
                    delta = listOfNotNull(
                        sh.latestEctopicCount?.let { "$it ectopic" }, sh.latestMissedCount?.let { "$it missed" }, sh.latestExtraCount?.let { "$it extra" },
                    ).joinToString(" · ").ifEmpty { null },
                )
                (sh.lnRmssd7v60ByDay[d.anchor] ?: sh.lnRmssd7v60ByDay.values.lastOrNull())?.let { ln ->
                    val lo = exp(ln.m60 - 0.5 * ln.sd60).roundToInt()
                    val hi = exp(ln.m60 + 0.5 * ln.sd60).roundToInt()
                    GooseKeyValueRow(
                        key = "7-day against 60-day",
                        value = "${exp(ln.m7).roundToInt()} ms",
                        delta = "Band $lo–$hi · z ${GooseChargeProvenanceText.signedDecimal(ln.z, 2)}",
                        showRule = false,
                    )
                }
            } else {
                GooseKeyValueRow(key = "Lowest 5 minutes", value = sh.rhrLow5.lastOrNull()?.second?.let { String.format(Locale.US, "%.1f bpm", it) } ?: "—")
                GooseKeyValueRow(key = "Lowest 30 minutes", value = sh.rhrLow30.lastOrNull()?.second?.let { String.format(Locale.US, "%.1f bpm", it) } ?: "—", showRule = false)
            }
        }
    }

    val debt = d.loaded?.sleepDebtLedger
    if (metric == GooseMetricKey.SleepDebt && debt != null) item(key = "sleep_debt_ledger", contentType = "section") {
        GooseSection(title = "Sleep debt over ${debt.nightCount} nights") {
            GooseKeyValueRow(key = "Balance", value = sleepDebtText(debt.balanceMin))
            GooseKeyValueRow(key = GooseGlossary.SLEEP_NEED, value = debt.needText.ifEmpty { "—" }, showRule = false)
        }
    }

    // How this metric moves with others: never the metric against itself.
    val compare = ins?.correlations.orEmpty().filter { GooseMetricKey.fromWire(it.key) != metric }.take(5)
    if (ins != null && ins.n > 0 && compare.isNotEmpty()) item(key = "cross_metric_correlations", contentType = "section") {
        GooseSection(title = "Moves with") {
            compare.forEachIndexed { i, corr ->
                if (i > 0) GooseHairlineDivider()
                MetricComparison(corr, onChart = d.ghostMetric == GooseMetricKey.fromWire(corr.key), onGhost = onGhost) { onOpenMetric(it, d.range) }
            }
        }
    }

    if (onAskCoach != null && d.loaded != null) item(key = "ask_coach", contentType = "section") {
        if (rememberAskCoachAllowed()) GooseSection(title = "Coach", showBottomRule = false) {
            GooseAskCoachDoor(title = "Ask Coach about ${metric.shortLabel} (${d.range.label})", subtitle = "Window mean, min/max & baseline delta", onClick = {
                val summary = buildMetricAskCoachSummary(
                    metricLabel = metric.title,
                    rangeLabel = d.range.label,
                    meanText = ins?.let { fmt(it.mean) },
                    minText = ins?.let { fmt(it.min) },
                    maxText = ins?.let { fmt(it.max) },
                    deltaText = ins?.delta?.let { metric.formatDelta(it, d.unitSystem, d.temp) },
                    sampleCount = ins?.n,
                )
                onAskCoach("${metric.shortLabel} · ${d.range.label}", summary)
            })
        }
    }
}

/**
 * One comparison: the other metric and how the two move together as a bar. A tap opens the working in place
 * (the coefficient, the sample size and the timing), with the doors to draw it on the chart or open its history.
 */
@Composable
private fun MetricComparison(
    corr: CoreMetricDetail.Correlation,
    onChart: Boolean,
    onGhost: (GooseMetricKey) -> Unit,
    onOpen: (GooseMetricKey) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val target = GooseMetricKey.fromWire(corr.key)
    var open by rememberSaveable(corr.key) { mutableStateOf(false) }
    val barColor = if (corr.r >= 0.0) tokens.signalStrain else tokens.signalWarning
    GooseRecordRow(
        title = corr.title,
        subtitle = if (corr.r >= 0.0) "Rises and falls together" else "Moves the opposite way",
        belowContent = { GooseDivergingEffectBar(corr.r, barColor) },
        expanded = open,
        onClick = { open = !open },
    )
    if (open) {
        val working = GooseMethodWorking.correlation(corr.r, corr.n, lagDays = 0)
        Text(working.summary, style = GooseType.Caption.copy(color = tokens.contentSecondary))
        working.rows.forEach { (key, value) -> GooseKeyValueRow(key = key, value = value) }
        GooseTextDoor(text = if (onChart) "Remove from chart" else "Draw on chart", onClick = { onGhost(target) })
        GooseTextDoor(text = "Open ${target.shortLabel} history ›", onClick = { onOpen(target) })
    }
}
