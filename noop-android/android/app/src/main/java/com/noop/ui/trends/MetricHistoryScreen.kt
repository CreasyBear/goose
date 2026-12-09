package com.noop.ui.trends

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.prefs.UnitPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseMajorChartReadout
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseScrubStateHolder
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.rememberGooseScrubState
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.designsystem.DoseMarkTarget
import com.noop.ui.designsystem.DoseMarks
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.goose.buildDefaultReadout
import com.noop.ui.biohack.enrichMetricReadoutWithPkContext
import com.noop.ui.goose.enrichReadoutWithDoses
import com.noop.ui.designsystem.localDateStateSaver
import com.noop.ui.biohack.mapPkStepMarkersToChartMarkers
import com.noop.ui.goose.openDoseEntryMark
import com.noop.ui.designsystem.rememberDoseMarks
import com.noop.ui.biohack.selectLoggedOverlayCompounds
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId

/** Test tag of the history page's one major: the metric's headline, range tabs and chart. */
internal const val METRIC_HISTORY_MAJOR_TAG = "metric_history_major"

/**
 * One metric's history: the latest reading against the 7-day baseline, range tabs, the scrubbable chart with the
 * personal usual range, then the window's figures, the overlay switches, the metrics of the same group, and how the
 * metric moves with others (the working sits one tap inside each comparison).
 */
@Composable
fun GooseMetricDrilldownScreen(
    initialMetric: GooseMetricKey,
    initialRange: GooseChartRange,
    anchorDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    initialShowShadow: Boolean = false,
    initialShowStackedStages: Boolean = false,
    onStateChanged: (
        metric: GooseMetricKey,
        range: GooseChartRange,
        anchor: LocalDate,
        showShadow: Boolean,
        showStackedStages: Boolean,
    ) -> Unit = { _, _, _, _, _ -> },
    onAskCoach: ((title: String, summary: String) -> Unit)? = null,
    onOpenTrendsOverlay: (compoundId: String?) -> Unit = {},
    onOpenDoseMark: (DoseMarkTarget) -> Unit = {},
) {
    val context = LocalContext.current
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    val zone = remember { ZoneId.systemDefault() }
    val tempUnit = remember { UnitPrefs.temperature(context) }
    val personalStressBaseline = remember(context, coreRevision) { NoopPrefs.stressPersonalBaseline(context) }
    val dates = rememberGooseDateFormats()
    val compactWeekdayTicks = LocalDensity.current.fontScale > 1.15f

    val metric by rememberSaveable(initialMetric.wireKey) { mutableStateOf(initialMetric) }
    var range by rememberSaveable(initialRange.name) {
        mutableStateOf(if (initialMetric.supportsRange(initialRange)) initialRange else GooseChartRange.D30)
    }
    var showShadow by rememberSaveable(metric.wireKey, initialShowShadow) { mutableStateOf(initialShowShadow) }
    var showStackedStages by rememberSaveable(metric.wireKey, initialShowStackedStages) { mutableStateOf(initialShowStackedStages) }
    var ghostMetricWire by rememberSaveable(metric.wireKey) { mutableStateOf<String?>(null) }
    var activeAnchor by rememberSaveable(anchorDate, saver = localDateStateSaver) { mutableStateOf(anchorDate) }
    var loaded by remember { mutableStateOf<GooseMetricSeriesLoader.LoadedMetricDetail?>(null) }
    var loadedGhost by remember { mutableStateOf<LoadedGhostOverlay?>(null) }
    var pkMarkersSnap by remember { mutableStateOf<PkMultiWeekStepMarkersSnapshot?>(null) }
    var pkOverlaySnap by remember { mutableStateOf<PkOverlaySnapshot?>(null) }
    var pkToggleOverride by rememberSaveable(metric.wireKey, range.name) { mutableStateOf<Boolean?>(null) }
    var scrubbedDayIso by remember(metric.wireKey, range.name, activeAnchor) { mutableStateOf<String?>(null) }

    val effectiveRange = if (metric.supportsRange(range)) range else GooseChartRange.D30
    val supportsShadow = metric == GooseMetricKey.Hrv || metric == GooseMetricKey.RestingHr
    val ghostMetric = remember(ghostMetricWire, metric) {
        ghostMetricWire?.let { GooseMetricKey.fromWire(it) }?.takeIf { it != metric }
    }
    val pkEligible = metric.supportsLongitudinalExposureOverlay(effectiveRange)
    val pkAvailable = pkEligible && (
        pkOverlaySnap != null ||
            pkMarkersSnap?.let { it.hasMultiWeekRegimen || it.markers.isNotEmpty() || it.dayContextTagsByIso.isNotEmpty() || it.activeRegimenSummaryByDayIso.isNotEmpty() } == true
        )
    val showPkMarkers = pkAvailable && (
        pkToggleOverride ?: (pkOverlaySnap != null || pkMarkersSnap?.hasMultiWeekRegimen == true || pkMarkersSnap?.markers?.isNotEmpty() == true)
        )

    LaunchedEffect(metric, effectiveRange, activeAnchor, showShadow, showStackedStages) {
        onStateChanged(metric, effectiveRange, activeAnchor, showShadow, showStackedStages)
    }

    LaunchedEffect(metric, effectiveRange, activeAnchor, coreRevision, showShadow, personalStressBaseline, dates) {
        loaded = GooseMetricSeriesLoader.loadMetricDetail(
            context = context, viewModel = viewModel, metric = metric, range = effectiveRange, anchorDate = activeAnchor,
            revision = coreRevision, zone = zone, includeOverlayHrvForCharge = metric == GooseMetricKey.Charge,
            includeInsights = true, includeShadow = showShadow && supportsShadow, dates = dates,
        )
    }

    LaunchedEffect(ghostMetric, effectiveRange, activeAnchor, coreRevision) {
        val target = ghostMetric
        if (target == null || target == metric) {
            loadedGhost = null
            return@LaunchedEffect
        }
        loadedGhost = runCatchingCancellable {
            val ghostDetail = GooseMetricSeriesLoader.loadMetricDetail(
                context = context, viewModel = viewModel, metric = target, range = effectiveRange, anchorDate = activeAnchor,
                revision = coreRevision, zone = zone, includeOverlayHrvForCharge = false, includeInsights = false, includeShadow = false,
            )
            LoadedGhostOverlay(target, effectiveRange, activeAnchor, coreRevision, ghostDetail.rawHistory)
        }.getOrNull()
    }

    LaunchedEffect(pkEligible, effectiveRange, activeAnchor, coreRevision) {
        if (!pkEligible) {
            pkMarkersSnap = null
            pkOverlaySnap = null
            return@LaunchedEffect
        }
        val (markers, overlay) = withContext(ioDispatcher) {
            val loader = PkSnapshotLoader.create(context)
            val m = runCatchingCancellable {
                loader.loadMultiWeekStepMarkers(windowDays = effectiveRange.days.toInt(), endDay = activeAnchor, zone = zone)
            }.getOrNull()
            val targetCompoundId = m?.markers?.lastOrNull()?.compoundId
                ?: runCatchingCancellable {
                    val store = com.noop.biohack.BiohackStoreProvider.get(context)
                    val endSec = activeAnchor.plusDays(1).atStartOfDay(zone).toEpochSecond()
                    val startSec = activeAnchor.minusDays(effectiveRange.days + 14L).atStartOfDay(zone).toEpochSecond()
                    val logged = selectLoggedOverlayCompounds(PkCompoundCatalog.ALL, store.dosesForWindow(startSec, endSec))
                    logged.firstOrNull { (it.halfLifeHours ?: 0.0) >= 24.0 }?.id ?: logged.firstOrNull()?.id
                }.getOrNull()
            val ov = targetCompoundId?.let { cid ->
                runCatchingCancellable {
                    loader.loadBiometricOverlay(compoundId = cid, endDay = activeAnchor, windowDays = effectiveRange.days.toInt(), includeForecast = false)
                }.getOrNull()
            }
            m to ov
        }
        pkMarkersSnap = markers
        pkOverlaySnap = overlay
    }

    val isSleepStageMetric = metric in SLEEP_STAGE_METRICS

    // Draw only the dataset that was asked for: the metric, range, anchor, revision, zone and overlay all match.
    val matchedLoaded = loaded?.takeIf { d ->
        d.metric == metric &&
            d.range == effectiveRange &&
            d.anchorDate == activeAnchor &&
            d.series.datasetKey.revision == coreRevision &&
            d.series.datasetKey.zoneId == zone.id &&
            (!showShadow || !supportsShadow || d.includesShadow) &&
            (metric != GooseMetricKey.Stress || d.personalStressBaseline == personalStressBaseline)
    }
    val matchedGhost = loadedGhost?.takeIf { g ->
        ghostMetric != null && g.metric == ghostMetric && g.range == effectiveRange && g.anchorDate == activeAnchor && g.revision == coreRevision
    }

    // The optional second trace (shadow or a compared metric) and the dose overlay on 14, 30 and 90 day windows.
    val displaySeries = remember(matchedLoaded, showShadow, metric, showPkMarkers, pkMarkersSnap, pkOverlaySnap, matchedGhost) {
        val base = matchedLoaded?.series ?: return@remember null
        val withSecondary = when {
            showShadow && supportsShadow -> attachShadowOverlayToSeries(base, metric, matchedLoaded.shadow)
            matchedGhost != null -> attachGhostOverlayToSeries(base, matchedGhost.metric, matchedGhost.rawHistory)
            else -> base
        }
        if (!showPkMarkers) return@remember withSecondary
        val chartMarkers = pkMarkersSnap?.markers?.takeIf { it.isNotEmpty() }
            ?.let { mapPkStepMarkersToChartMarkers(it, withSecondary.points) }.orEmpty()
        val longitudinalOverlay = GooseLongitudinalOverlayMath.buildMetricOverlay(
            points = withSecondary.points, pkOverlaySnapshot = pkOverlaySnap, pkMarkersSnap = pkMarkersSnap,
        )
        if (chartMarkers.isEmpty() && longitudinalOverlay == null) withSecondary else {
            val mergedLegend = listOfNotNull(
                longitudinalOverlay?.legendLabel?.takeIf { it.isNotBlank() }, withSecondary.restLegendText?.takeIf { it.isNotBlank() },
            ).joinToString(" · ").ifBlank { null }
            withSecondary.copy(
                datasetKey = withSecondary.datasetKey.copy(windowKey = "${withSecondary.datasetKey.windowKey}:pk:${longitudinalOverlay?.compoundId.orEmpty()}"),
                markers = chartMarkers,
                longitudinalOverlay = longitudinalOverlay,
                restLegendText = mergedLegend,
            )
        }
    }

    val stackedActive = showStackedStages && isSleepStageMetric && matchedLoaded?.sleepStageStacks?.isNotEmpty() == true
    val debt = matchedLoaded?.sleepDebtLedger
    val rows = rememberTrendsRowsSnapshot(viewModel, anchorDate)
    val headline = remember(matchedLoaded) {
        matchedLoaded?.let { trendsRowSummary(it.rawHistory, it.anchorDate, it.sevenDayBaseline) }
    }
    val unitSystem = GooseMetricSeriesLoader.unitSystemFor(context, metric)
    // Where the window's days came from, said once under the chart; strap days say nothing.
    val sourceFooter = remember(recentDays, displaySeries) {
        val window = displaySeries?.canonicalDaily?.window?.takeIf { it.isValid }
        recentDays.asSequence()
            .filter { d -> window == null || runCatching { LocalDate.parse(d.day) }.getOrNull()?.let { !it.isBefore(window.start) && it.isBefore(window.endExclusive) } == true }
            .map { GooseSourceLabel.fromDaySource(it.deviceId) }.distinct().sortedBy { it.ordinal }
            .mapNotNull { GooseSourceLabel.footerLabel(it) }.joinToString(" · ").ifEmpty { null }
    }

    val rawPlotSeries = displaySeries?.let {
        if (stackedActive) stackedStagesSeries(it, matchedLoaded!!.sleepStageStacks, effectiveRange) else it
    }
    val hasMeasuredChart = matchedLoaded != null && rawPlotSeries != null && rawPlotSeries.points.any { it.isMeasured }
    val doseMarks = rawPlotSeries?.takeIf { hasMeasuredChart }?.let { rememberDoseMarks(it, zone) }
    val stackByDay = remember(matchedLoaded, stackedActive) {
        if (stackedActive) matchedLoaded?.sleepStageStacks?.associateBy { it.day } else null
    }
    val pkMarkersForChart = pkMarkersSnap.takeIf { showPkMarkers }
    val chartSeries = rawPlotSeries?.takeIf { hasMeasuredChart }?.let { base ->
        val hasGapDays = effectiveRange == GooseChartRange.D7 && base.points.any { p -> !p.isMeasured || p.value == null }
        val legend = listOfNotNull(
            base.restLegendText?.takeIf { it.isNotBlank() },
            "Missing = No wear".takeIf { hasGapDays },
        ).joinToString(" · ").ifEmpty { null }
        withCleanDoseMarks(
            withWeekdayTicks(base, effectiveRange, compactForLargeFont = compactWeekdayTicks).let {
                it.copy(restSummaryValue = trendsSpanText(it, dates).orEmpty(), restSummaryTag = "", title = "", kicker = "")
            },
            doseMarks,
            legend,
        )
    }
    val scrubHolder = chartSeries?.let { rememberGooseScrubState(it.datasetKey) }
    val customReadoutFor: ((Int, ChartPoint) -> ScrubReadout)? = remember(stackByDay, pkMarkersForChart, rawPlotSeries, doseMarks, dates) {
        when {
            rawPlotSeries == null -> null
            stackByDay != null -> { _, pt ->
                (pt.endDay ?: pt.day)?.let { formatStackedStageSlotReadout(it, stackByDay[it], dates) } ?: buildDefaultReadout(rawPlotSeries, pt)
            }
            pkMarkersForChart != null || rawPlotSeries.longitudinalOverlay != null -> { _, pt ->
                val withCtx = enrichMetricReadoutWithPkContext(buildDefaultReadout(rawPlotSeries, pt), (pt.endDay ?: pt.day)?.toString(), pkMarkersForChart)
                enrichReadoutWithDoses(
                    GooseLongitudinalOverlayMath.enrichReadoutWithDepot(base = withCtx, overlay = rawPlotSeries.longitudinalOverlay, xFraction = pt.xFraction.toFloat()),
                    pt, doseMarks,
                )
            }
            doseMarks != null && !doseMarks.isEmpty -> { _, pt -> enrichReadoutWithDoses(buildDefaultReadout(rawPlotSeries, pt), pt, doseMarks) }
            else -> null
        }
    }
    val onZoomBucket: (LocalDate) -> Unit = { bucketEnd ->
        activeAnchor = bucketEnd
        range = range.nextFinerRange()
    }

    GoosePageShell(
        title = metric.title,
        subtitle = dates.weekdayDayMonth(activeAnchor),
        onBack = onBack,
        major = {
            // The major keeps its frame while the chart loads or has no data, so the page does not jump between ranges.
            GooseMajorInstrument(
                // The page header already names the day; the kicker says so only when the reading is from another day.
                kicker = when {
                    headline?.latest == null && headline?.spark?.isNotEmpty() == true -> "No wear"
                    headline?.latestDay != null && headline.latestDay != activeAnchor -> dates.weekdayDayMonth(headline.latestDay)
                    headline?.delta != null && metric != GooseMetricKey.SleepDebt -> "Latest vs prior 7d"
                    else -> "Latest"
                },
                // Sleep debt is the balance the Sleep tab shows, not the last night's shortfall.
                value = when {
                    matchedLoaded == null -> "—"
                    metric == GooseMetricKey.SleepDebt && debt != null -> sleepDebtText(debt.balanceMin)
                    metric == GooseMetricKey.SleepDebt -> headline?.latest?.let { sleepDebtText(it) } ?: "—"
                    else -> metric.formatValue(headline?.latest, system = unitSystem, temp = tempUnit)
                },
                comparison = headline?.delta?.takeIf { metric != GooseMetricKey.SleepDebt }
                    ?.let { d ->
                        metric.formatDelta(d, unitSystem, tempUnit)?.let { deltaStr ->
                            if (headline.latestDay == activeAnchor) deltaStr else "$deltaStr ${GooseBaselines.SEVEN_DAY_LABEL}"
                        }
                    },
                modifier = Modifier.testTag(METRIC_HISTORY_MAJOR_TAG),
                tabs = {
                    GooseUnderlineTabs(
                        items = GooseChartRange.entries.filter { metric.supportsRange(it) }.map { it to it.label },
                        selected = effectiveRange,
                        onSelect = { range = it },
                    )
                },
                plot = { slot ->
                    when {
                        matchedLoaded == null -> Box(slot)
                        !hasMeasuredChart || rawPlotSeries == null || chartSeries == null || scrubHolder == null -> GooseEmptyState(
                            title = "No data in ${effectiveRange.label}",
                            modifier = slot,
                            reason = "Pick a longer range, or wear the strap to fill this one.",
                        )
                        else -> MetricHistoryPlot(
                            rawSeries = rawPlotSeries,
                            chartSeries = chartSeries,
                            scrubHolder = scrubHolder,
                            doseMarks = doseMarks,
                            modifier = slot,
                            onJumpToDay = onJumpToDay,
                            onZoomBucket = onZoomBucket,
                            onScrubDay = { scrubbedDayIso = it },
                            onOpenDoseMark = onOpenDoseMark,
                            customReadoutFor = customReadoutFor,
                        )
                    }
                },
                readout = if (hasMeasuredChart && chartSeries != null && scrubHolder != null) ({
                    GooseMajorChartReadout(
                        series = chartSeries,
                        scrubHolder = scrubHolder,
                        onJumpToDay = onJumpToDay,
                        onZoomBucket = onZoomBucket,
                        customReadoutFor = customReadoutFor,
                    )
                }) else null,
                source = sourceFooter,
            )
        },
    ) {
        metricHistoryItems(
            MetricHistoryDetails(
                metric = metric, range = effectiveRange, anchor = activeAnchor, loaded = matchedLoaded, series = displaySeries,
                rows = rows, unitSystem = unitSystem, temp = tempUnit, ghostMetric = ghostMetric,
                pkAvailable = pkAvailable, showPkMarkers = showPkMarkers, pkMarkersSnap = pkMarkersSnap, scrubbedDayIso = scrubbedDayIso,
                supportsShadow = supportsShadow, showShadow = showShadow, isSleepStageMetric = isSleepStageMetric,
                showStackedStages = showStackedStages, stackedActive = stackedActive,
            ),
            onTogglePk = { pkToggleOverride = it },
            onToggleShadow = {
                showShadow = it
                if (it) ghostMetricWire = null
            },
            onToggleStacked = { showStackedStages = it },
            onGhost = { target ->
                val next = toggleGhostTraceMetric(metric, ghostMetric, target)
                ghostMetricWire = next?.wireKey
                if (next != null) showShadow = false
            },
            onOpenMetric = onOpenMetric,
            onOpenTrendsOverlay = onOpenTrendsOverlay,
            onAskCoach = onAskCoach,
        )
    }
}

/** The history chart: fills the instrument's plot slot with readout routed to `GooseMajorInstrument`. */
@Composable
private fun MetricHistoryPlot(
    rawSeries: GooseChartSeries,
    chartSeries: GooseChartSeries,
    scrubHolder: GooseScrubStateHolder,
    doseMarks: DoseMarks?,
    modifier: Modifier,
    onJumpToDay: (LocalDate) -> Unit,
    onZoomBucket: (LocalDate) -> Unit,
    onScrubDay: (String?) -> Unit,
    onOpenDoseMark: (DoseMarkTarget) -> Unit,
    customReadoutFor: ((Int, ChartPoint) -> ScrubReadout)?,
) {
    val tokens = GooseTheme.tokens
    val leftAxisLabel = if (chartSeries.secondaryPoints.isNotEmpty() && !chartSeries.secondaryLabel.isNullOrBlank()) {
        val secUnit = chartSeries.secondaryUnit?.takeIf { it.isNotBlank() }
        if (secUnit != null) "${chartSeries.secondaryLabel} ($secUnit)" else chartSeries.secondaryLabel
    } else null
    val rightAxisLabel = chartSeries.unit.takeIf { it.isNotBlank() && it != "clock" }
    Column(modifier) {
        if (leftAxisLabel != null || rightAxisLabel != null) {
            Row(Modifier.fillMaxWidth().padding(bottom = GooseSpacing.S4)) {
                if (leftAxisLabel != null) {
                    Text(leftAxisLabel, style = GooseType.Caption.copy(color = tokens.contentSecondary), maxLines = 1)
                }
                Spacer(Modifier.weight(1f))
                if (rightAxisLabel != null) {
                    Text(rightAxisLabel, style = GooseType.Caption.copy(color = tokens.contentSecondary), maxLines = 1)
                }
            }
        }
        GooseScrubbableChart(
            series = chartSeries,
            modifier = Modifier.fillMaxWidth().weight(1f),
            scrubHolder = scrubHolder,
            showReadout = false,
            showRangeStrip = false,
            expandToFillParent = true,
            onEntryMarkTap = { key -> openDoseEntryMark(key, doseMarks, onOpenDoseMark) },
            onJumpToDay = onJumpToDay,
            onZoomBucket = onZoomBucket,
            onActiveIndexChanged = { idx -> onScrubDay(idx?.let { i -> rawSeries.points.getOrNull(i)?.let { it.endDay ?: it.day }?.toString() }) },
            customReadoutFor = customReadoutFor,
        )
        CompoundDoseLegend(doseMarks)
    }
}
