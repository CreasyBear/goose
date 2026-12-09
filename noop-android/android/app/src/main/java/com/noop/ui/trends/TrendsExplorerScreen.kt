package com.noop.ui.trends

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.noop.prefs.NoopPrefs
import com.noop.prefs.UnitPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.VitalDirection
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseMajorChartReadout
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSparkline
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.rememberGooseScrubState
import com.noop.ui.designsystem.DoseMarkTarget
import com.noop.ui.strain.SailingBiomarkerSegment
import com.noop.ui.TrendsSegment
import com.noop.ui.designsystem.chartRoleColor
import com.noop.ui.designsystem.chartWindowStats
import com.noop.ui.loadSnapshot
import com.noop.ui.designsystem.localDateStateSaver
import com.noop.ui.goose.openDoseEntryMark
import com.noop.ui.designsystem.rememberDoseMarks
import com.noop.ui.rememberGooseSnapshot
import com.noop.ui.rememberGooseSnapshotKeyInputs
import com.noop.ui.trendsSnapshotKey
import com.noop.ui.logicalDayNow
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.launch

/** The Trends tab: the metric explorer, or the Health Monitor pushed from its row. */
@Composable
fun GooseTrendsHealthScreen(
    selectedDate: LocalDate,
    segment: TrendsSegment,
    onSelectSegment: (TrendsSegment) -> Unit,
    viewModel: AppViewModel,
    trendsListState: LazyListState = rememberLazyListState(),
    healthListState: LazyListState = rememberLazyListState(),
    onOpenJournal: () -> Unit,
    onOpenLiveHrStress: () -> Unit,
    onOpenEcg: () -> Unit,
    onOpenBackupExport: () -> Unit,
    onOpenBloodworkVault: () -> Unit = {},
    onOpenSailingBiomarkers: (SailingBiomarkerSegment) -> Unit = {},
    onOpenBodyLoadPkOverlay: () -> Unit = {},
    onOpenStrapHub: () -> Unit = {},
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit = { _, _ -> },
    onJumpToDay: (LocalDate) -> Unit = {},
    onOpenDoseMark: (DoseMarkTarget) -> Unit = {},
    onOpenHealthspan: () -> Unit = {},
) {
    val tokens = GooseTheme.tokens
    val bg = if (segment == TrendsSegment.HealthMonitor) tokens.surfaceInstrument else tokens.surfaceCanvas
    Box(Modifier.fillMaxSize().background(bg)) {
        when (segment) {
            TrendsSegment.Trends -> TrendsExplorer(
                selectedDate = selectedDate,
                viewModel = viewModel,
                listState = trendsListState,
                onOpenHealthMonitor = { onSelectSegment(TrendsSegment.HealthMonitor) },
                onOpenJournal = onOpenJournal,
                onOpenBloodworkVault = onOpenBloodworkVault,
                onOpenStrapHub = onOpenStrapHub,
                onOpenMetric = onOpenMetric,
                onJumpToDay = onJumpToDay,
                onOpenDoseMark = onOpenDoseMark,
                onOpenHealthspan = onOpenHealthspan,
            )
            TrendsSegment.HealthMonitor -> {
                // Reached from a Trends row, so it behaves like a pushed page: Back returns to Trends.
                BackHandler { onSelectSegment(TrendsSegment.Trends) }
                // The tab's top bar already sits under the status bar: the header must not add that gap again.
                Box(Modifier.consumeWindowInsets(WindowInsets.statusBars)) {
                    HealthMonitorPage(
                        selectedDate = selectedDate,
                        viewModel = viewModel,
                        listState = healthListState,
                        onBack = { onSelectSegment(TrendsSegment.Trends) },
                        onOpenMetric = onOpenMetric,
                        onOpenLiveHrStress = onOpenLiveHrStress,
                        onOpenEcg = onOpenEcg,
                        onOpenBackupExport = onOpenBackupExport,
                        onOpenBloodworkVault = onOpenBloodworkVault,
                        onOpenBodyLoadPkOverlay = onOpenBodyLoadPkOverlay,
                        onOpenStrapHub = onOpenStrapHub,
                    )
                }
            }
        }
    }
}

/** Test tag of the Trends tab's one major: the metric's chart with its headline. */
internal const val TRENDS_MAJOR_TAG = "trends_major"

@Composable
private fun TrendsExplorer(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    listState: LazyListState,
    onOpenHealthMonitor: () -> Unit,
    onOpenJournal: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
    onOpenDoseMark: (DoseMarkTarget) -> Unit,
    onOpenHealthspan: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val dates = rememberGooseDateFormats()
    val compactWeekdayTicks = LocalDensity.current.fontScale > 1.15f
    val inputs = rememberGooseSnapshotKeyInputs(viewModel)
    val coreRevision = inputs.coreRevision
    val zone = ZoneId.of(inputs.zoneId)

    var range by rememberSaveable { mutableStateOf(GooseChartRange.D7) }
    var selectedMetric by rememberSaveable { mutableStateOf(GooseMetricKey.Charge) }
    var explorerAnchor by rememberSaveable(selectedDate, saver = localDateStateSaver) { mutableStateOf(selectedDate) }
    val personalStressBaseline = remember(context, coreRevision) { NoopPrefs.stressPersonalBaseline(context) }
    val effectiveRange = if (selectedMetric.supportsRange(range)) range else GooseChartRange.D30

    val cache = viewModel.gooseSnapshots
    val key = trendsSnapshotKey(inputs, explorerAnchor, com.noop.ui.logicalDayNow(zone), selectedMetric, effectiveRange, personalStressBaseline, GooseMetricSeriesLoader.displayUnitsKey(context))
    var snapshot by rememberGooseSnapshot<TrendsExplorerSnapshot>(cache, key)
    LaunchedEffect(key, dates) {
        snapshot = cache.loadSnapshot(key, approxBytes = TrendsExplorerSnapshot::approxBytes) {
            loadTrendsExplorerSnapshot(context, viewModel, explorerAnchor, selectedMetric, effectiveRange, coreRevision, zone, dates)
        }
    }

    // Match the selected metric/range/anchor/stress mode while its next revision loads.
    val matchedSnapshot = snapshot?.takeIf { snap ->
        val d = snap.heroDetail
        d.metric == selectedMetric &&
            d.range == effectiveRange &&
            d.anchorDate == explorerAnchor &&
            d.series.datasetKey.zoneId == zone.id &&
            (selectedMetric != GooseMetricKey.Stress || d.personalStressBaseline == personalStressBaseline)
    }
    // Keep the last drawn chart while the next one loads, so the rows under it do not jump.
    val held = remember { arrayOfNulls<TrendsExplorerSnapshot>(1) }
    if (matchedSnapshot != null) held[0] = matchedSnapshot
    val shown = matchedSnapshot ?: held[0]
    val heroSeries = shown?.heroDetail?.series
    // While the next metric loads the old chart stays; its headline and readout keep that metric's formats.
    val shownMetric = shown?.heroDetail?.metric ?: selectedMetric
    val isZoomedAnchor = explorerAnchor != selectedDate
    val windowCaption = remember(effectiveRange, explorerAnchor, heroSeries, isZoomedAnchor, dates) {
        formatTrendsWindowCaption(effectiveRange, explorerAnchor, heroSeries?.canonicalDaily?.window, isZoomedAnchor, dates)
    }

    val rows = rememberTrendsRowsSnapshot(viewModel, selectedDate)
    val health = rememberHealthModelBundle(viewModel, selectedDate)
    val vitalsInRange = remember(health) {
        val scored = health.vitals.count { it.direction != VitalDirection.NO_DATA }
        when {
            health.model.warmingUpBaselineNights != null -> "${health.model.warmingUpBaselineNights} of 14 nights"
            scored == 0 -> null
            else -> "${health.model.inRangeOrFavorableCount} of $scored in range"
        }
    }
    val tempUnit = remember { UnitPrefs.temperature(context) }
    val shownSystem = GooseMetricSeriesLoader.unitSystemFor(context, shownMetric)
    val doseMarks = rememberDoseMarks(heroSeries, zone)
    // The readout line under the plot says what the bars and line are and the span they cover; the headline keeps the average.
    val attachedSeries = remember(heroSeries, effectiveRange, doseMarks, dates, compactWeekdayTicks) {
        heroSeries?.let { withWeekdayTicks(it, effectiveRange, compactForLargeFont = compactWeekdayTicks) }?.let {
            val hasGapDays = effectiveRange == GooseChartRange.D7 && it.points.any { p -> !p.isMeasured || p.value == null }
            val legend = listOfNotNull(
                trendsLegendText(shownMetric, it, effectiveRange),
                "Missing = No wear".takeIf { hasGapDays },
            ).joinToString(" · ").ifEmpty { null }
            withCleanDoseMarks(
                it.copy(restSummaryValue = trendsSpanText(it, dates).orEmpty(), restSummaryTag = "", title = "", kicker = ""),
                doseMarks,
                legend,
            )
        }
    }
    val scrubHolder = heroSeries?.let { rememberGooseScrubState(it.datasetKey) }
    val hasMeasuredChart = shown != null && attachedSeries != null && heroSeries != null && scrubHolder != null && heroSeries.points.any { it.isMeasured }
    val chart: @Composable (Modifier, GoosePlotHeight, Boolean) -> Unit = { modifier, plotHeight, inMajor ->
        // While nothing has loaded the frame stays empty; with no history the frame says so and offers the strap.
        if (shown == null) Box(modifier) else if (!hasMeasuredChart) {
            GooseEmptyState(
                title = "No ${selectedMetric.shortLabel.lowercase(Locale.US)} history in ${effectiveRange.label}",
                modifier = modifier,
                reason = "Wear the strap and sync to fill this window.",
                actionLabel = "Strap",
                onAction = onOpenStrapHub,
            )
        } else {
            val activeSeries = attachedSeries!!
            val leftAxisLabel = if (activeSeries.secondaryPoints.isNotEmpty() && !activeSeries.secondaryLabel.isNullOrBlank()) {
                val secUnit = activeSeries.secondaryUnit?.takeIf { it.isNotBlank() }
                if (secUnit != null) "${activeSeries.secondaryLabel} ($secUnit)" else activeSeries.secondaryLabel
            } else null
            val rightAxisLabel = activeSeries.unit.takeIf { it.isNotBlank() && it != "clock" && it != "%" }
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
                    series = activeSeries,
                    modifier = if (inMajor) Modifier.fillMaxWidth().weight(1f) else Modifier.fillMaxWidth(),
                    plotHeight = plotHeight,
                    scrubHolder = scrubHolder!!,
                    showReadout = !inMajor,
                    expandToFillParent = inMajor,
                    showRangeStrip = false,
                    onEntryMarkTap = { key -> openDoseEntryMark(key, doseMarks, onOpenDoseMark) },
                    onJumpToDay = onJumpToDay,
                    onZoomBucket = { bucketEnd ->
                        explorerAnchor = bucketEnd
                        range = range.nextFinerRange()
                    },
                )
                CompoundDoseLegend(doseMarks)
            }
        }
    }

    // Rotated phone: the chart and its readout only, full width, clear of the dock.
    if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE) {
        GoosePageShell(showHeader = false, reserveBottomDock = true, listState = listState) {
            item(key = "landscape_chart", contentType = "chart") {
                chart(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8), GoosePlotHeight.Compact, false)
            }
        }
        return
    }

    val stats = heroSeries?.let { it.windowStats ?: chartWindowStats(it.points) }
    val debt = rows?.sleepDebtBalance?.takeIf { shownMetric == GooseMetricKey.SleepDebt }
    val hasRowData = rows?.byMetric?.values?.any { it.latest != null || it.spark.isNotEmpty() } == true
    val rowViews = GooseMetricKey.trendsSwitcherMetrics.filter { m ->
        // A metric with no history at all has nothing to show, so its row is not offered (unless nothing has data).
        val summary = rows?.byMetric?.get(m)
        !hasRowData || m == selectedMetric || summary?.latest != null || summary?.spark?.isNotEmpty() == true ||
            (m == GooseMetricKey.SleepDebt && rows?.sleepDebtBalance != null)
    }.map { m ->
        val summary = rows?.byMetric?.get(m)
        TrendsRowView(
            metric = m,
            value = trendsRowValueText(m, summary, rows?.sleepDebtBalance, GooseMetricSeriesLoader.unitSystemFor(context, m), tempUnit),
            accent = chartRoleColor(m.colorRole, tokens, summary?.latest),
            onChart = selectedMetric == m,
            onOpen = { onOpenMetric(m, effectiveRange) },
            sparkValues = summary?.spark.orEmpty(),
        )
    }

    TrendsTabContent(
        listState = listState,
        metricKicker = shownMetric.kicker,
        headline = if (shown == null) "—" else debt ?: shownMetric.formatValue(stats?.avg, system = shownSystem, temp = tempUnit),
        headlineUnit = if (debt == null && stats != null && stats.count > 1) "avg" else null,
        windowCaption = windowCaption ?: effectiveRange.heading,
        isZoomed = isZoomedAnchor,
        onReset = { explorerAnchor = selectedDate },
        onSelectMetric = { m ->
            selectedMetric = m
            if (!m.supportsRange(range)) range = GooseChartRange.D30
            // The chart is above the rows: bring it into view so the pick is visible.
            scope.launch { listState.animateScrollToItem(0) }
        },
        ranges = GooseChartRange.entries.filter { selectedMetric.supportsRange(it) },
        selectedRange = effectiveRange,
        onSelectRange = { range = it },
        chart = { chart(it, GoosePlotHeight.Standard, true) },
        chartReadout = if (hasMeasuredChart) ({
            GooseMajorChartReadout(
                series = attachedSeries!!,
                scrubHolder = scrubHolder!!,
                onJumpToDay = onJumpToDay,
                onZoomBucket = { bucketEnd ->
                    explorerAnchor = bucketEnd
                    range = range.nextFinerRange()
                },
            )
        }) else null,
        figures = heroSeries?.let { trendsFigureCells(shownMetric, it, shownSystem, tempUnit) }.orEmpty(),
        rows = rowViews,
        more = listOf(
            TrendsDoor("Health Monitor", vitalsInRange ?: "—", onClick = onOpenHealthMonitor),
            TrendsDoor("Daily Journal", rows?.journalDays?.let { "$it of 30 days" }, onClick = onOpenJournal),
            TrendsDoor("Bloodwork Vault", null, onClick = onOpenBloodworkVault),
            healthspanDoor(onOpenHealthspan),
        ),
    )
}

/** The "More" row that opens the Healthspan page (pace of aging and daily rhythm). */
internal fun healthspanDoor(onOpen: () -> Unit) = TrendsDoor("Healthspan", null, subtitle = "Pace of aging & rhythm", onClick = onOpen)

/**
 * The tab, laid out: one major (the metric's headline, range tabs, chart and its readout line) at about three fifths of
 * the first screen, a short row of figures, then every metric as a row with its sparkline, in its group. Every row
 * starts on the page edge. A row puts its metric on the chart; the row already on the chart, or any row's sparkline,
 * opens that metric's history page.
 */
@Composable
internal fun TrendsTabContent(
    listState: LazyListState,
    metricKicker: String,
    headline: String,
    headlineUnit: String?,
    windowCaption: String,
    isZoomed: Boolean,
    onReset: () -> Unit,
    onSelectMetric: (GooseMetricKey) -> Unit,
    ranges: List<GooseChartRange>,
    selectedRange: GooseChartRange,
    onSelectRange: (GooseChartRange) -> Unit,
    chart: @Composable (Modifier) -> Unit,
    chartReadout: (@Composable () -> Unit)? = null,
    figures: List<GooseStatCell>,
    rows: List<TrendsRowView>,
    more: List<TrendsDoor>,
) {
    val tokens = GooseTheme.tokens
    GoosePageShell(
        showHeader = false,
        reserveBottomDock = true,
        listState = listState,
        major = {
            GooseMajorInstrument(
                kicker = metricKicker,
                value = headline,
                unit = headlineUnit,
                comparison = windowCaption,
                modifier = Modifier.testTag(TRENDS_MAJOR_TAG),
                tabs = { GooseUnderlineTabs(items = ranges.map { it to it.label }, selected = selectedRange, onSelect = onSelectRange) },
                plot = chart,
                readout = if (isZoomed || chartReadout != null) {
                    {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (chartReadout != null) Box(Modifier.weight(1f)) { chartReadout() }
                            if (isZoomed) {
                                GooseTextDoor(text = "Reset window", onClick = onReset, modifier = Modifier.semantics { contentDescription = "Reset explorer window to selected date" })
                            }
                        }
                    }
                } else null,
            )
        },
    ) {
        if (figures.isNotEmpty()) item(key = "figures", contentType = "stat_strip") { GooseStatStrip(figures, showTopRule = false) }

        rows.groupBy { it.metric.group }.forEach { (group, groupRows) ->
            item(key = "group_${group.name}", contentType = "metric_group") {
                val sectionTitle = if (group.label.equals(metricKicker, ignoreCase = true)) {
                    "${group.label} metrics"
                } else {
                    group.label
                }
                GooseSection(title = sectionTitle) {
                    groupRows.forEachIndexed { i, r ->
                        if (i > 0) GooseHairlineDivider()
                        // The reading sits under the name in primary ink, so nothing is cut at font scale 1.3.
                        GooseRecordRow(
                            title = r.metric.shortLabel,
                            subtitle = r.value,
                            subtitleColor = tokens.contentPrimary,
                            trailingContent = { GooseSparkline(values = r.sparkValues, accent = r.accent) },
                            onClick = { if (r.onChart) r.onOpen() else onSelectMetric(r.metric) },
                            onTrailingClick = r.onOpen,
                        )
                    }
                }
            }
        }

        item(key = "more", contentType = "metric_group") {
            GooseSection(title = "More", showBottomRule = false) {
                more.forEachIndexed { i, m ->
                    if (i > 0) GooseHairlineDivider()
                    GooseRecordRow(title = m.title, subtitle = m.subtitle, trailingText = m.trailing, onClick = m.onClick)
                }
            }
        }
    }
}
