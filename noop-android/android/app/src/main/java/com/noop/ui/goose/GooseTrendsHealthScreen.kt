package com.noop.ui.goose

import androidx.activity.compose.BackHandler
import android.content.Context
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Biotech
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Sailing
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.analytics.IllnessSignalEngine
import com.noop.analytics.VitalBands
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.Provenance
import com.noop.core.CoreEcg
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.data.DailyMetric
import com.noop.ui.AppViewModel
import com.noop.prefs.NoopPrefs
import com.noop.prefs.UnitPrefs
import com.noop.ui.Vital
import com.noop.ui.VitalDirection
import com.noop.ui.latestVitals
import com.noop.ui.rememberPoseStill
import com.noop.vitals.Spo2HonestyGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private val TRENDS_SEGMENT_TABS: List<Pair<TrendsSegment, String>> =
    TrendsSegment.entries.map { it to it.label }

private val ecgDateTimeFmtCache = ConcurrentHashMap<Locale, DateTimeFormatter>()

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
) {
    val tokens = GooseTheme.tokens
    val bg = if (segment == TrendsSegment.HealthMonitor) tokens.surfaceInstrument else tokens.surfaceCanvas

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bg),
    ) {
        // Solid sticky underline tab bar: Trends | Health Monitor (zero bleed from scrolling content)
        GooseUnderlineTabs(
            items = TRENDS_SEGMENT_TABS,
            selected = segment,
            onSelect = onSelectSegment,
            backgroundColor = bg,
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds(),
        ) {
            when (segment) {
                TrendsSegment.Trends -> GooseTrendsBody(
                    selectedDate = selectedDate,
                    viewModel = viewModel,
                    listState = trendsListState,
                    onOpenJournal = onOpenJournal,
                    onOpenBloodworkVault = onOpenBloodworkVault,
                    onOpenStrapHub = onOpenStrapHub,
                    onOpenMetric = onOpenMetric,
                    onJumpToDay = onJumpToDay,
                )
                TrendsSegment.HealthMonitor -> GooseHealthMonitorBody(
                    selectedDate = selectedDate,
                    viewModel = viewModel,
                    listState = healthListState,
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

internal data class TrendsExplorerSnapshot(
    val heroDetail: GooseMetricSeriesLoader.LoadedMetricDetail,
    val chargeSummary: Pair<Double?, List<Double?>>,
    val sleepSummary: Pair<Double?, List<Double?>>,
    val strainSummary: Pair<Double?, List<Double?>>,
)

internal suspend fun loadTrendsExplorerSnapshot(
    context: Context,
    viewModel: AppViewModel,
    explorerAnchor: LocalDate,
    selectedMetric: GooseMetricKey,
    effectiveRange: GooseChartRange,
    coreRevision: Long,
    zone: ZoneId,
): TrendsExplorerSnapshot = withContext(Dispatchers.IO) {
    val detail = GooseMetricSeriesLoader.loadMetricDetail(
        context = context,
        viewModel = viewModel,
        metric = selectedMetric,
        range = effectiveRange,
        anchorDate = explorerAnchor,
        revision = coreRevision,
        zone = zone,
        includeOverlayHrvForCharge = selectedMetric == GooseMetricKey.Charge,
        includeInsights = false,
        includeShadow = false,
    )
    val from = explorerAnchor.minusDays(minOf(effectiveRange.days, 90L) - 1L).toString()
    val to = explorerAnchor.toString()
    fun summary(m: CoreRead.Metric, scaleStrain: Boolean = false): Pair<Double?, List<Double?>> {
        val pts = CoreRead.series(m, from, to).mapNotNull { pt ->
            val v = if (scaleStrain) GooseLogic.effortToWhoopStrain(pt.value) else pt.value
            v?.takeIf { it.isFinite() }
        }
        return pts.takeIf { it.isNotEmpty() }?.average() to pts.takeLast(14)
    }
    TrendsExplorerSnapshot(
        heroDetail = detail,
        chargeSummary = summary(CoreRead.Metric.Charge),
        sleepSummary = summary(CoreRead.Metric.SleepMinutes),
        strainSummary = summary(CoreRead.Metric.Effort, scaleStrain = true),
    )
}

internal fun TrendsExplorerSnapshot.approxBytes(): Long =
    4_096L + 96L * (heroDetail.series.points.size + heroDetail.rawHistory.size +
        heroDetail.provenanceByDay.size + heroDetail.sleepStageStacks.size + heroDetail.spo2TagByDay.size)

@Composable
private fun GooseTrendsBody(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    listState: LazyListState,
    onOpenJournal: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val inputs = rememberGooseSnapshotKeyInputs(viewModel)
    val coreRevision = inputs.coreRevision
    val zone = ZoneId.of(inputs.zoneId)

    var range by rememberSaveable { mutableStateOf(GooseChartRange.D7) }
    var selectedMetric by rememberSaveable { mutableStateOf(GooseMetricKey.Charge) }
    var explorerAnchor by remember(selectedDate) { mutableStateOf(selectedDate) }
    val personalStressBaseline = remember(context, coreRevision) { NoopPrefs.stressPersonalBaseline(context) }
    val effectiveRange = if (selectedMetric.supportsRange(range)) range else GooseChartRange.D30

    val cache = viewModel.gooseSnapshots
    val key = trendsSnapshotKey(inputs, explorerAnchor, com.noop.ui.logicalDayNow(zone), selectedMetric, effectiveRange, personalStressBaseline)
    var snapshot by rememberGooseSnapshot<TrendsExplorerSnapshot>(cache, key)
    LaunchedEffect(key) {
        snapshot = cache.loadSnapshot(key, approxBytes = TrendsExplorerSnapshot::approxBytes) {
            loadTrendsExplorerSnapshot(context, viewModel, explorerAnchor, selectedMetric, effectiveRange, coreRevision, zone)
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
    val summarySnapshot = snapshot?.takeIf { snap ->
        val d = snap.heroDetail
        d.range == effectiveRange &&
            d.anchorDate == explorerAnchor &&
            d.series.datasetKey.zoneId == zone.id
    }
    val heroSeries = matchedSnapshot?.heroDetail?.series
    val isZoomedAnchor = explorerAnchor != selectedDate
    val windowCaption = remember(effectiveRange, explorerAnchor, heroSeries, isZoomedAnchor) {
        formatTrendsWindowCaption(
            range = effectiveRange,
            anchorDate = explorerAnchor,
            window = heroSeries?.canonicalDaily?.window,
            isZoomed = isZoomedAnchor,
        )
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(top = 8.dp, start = 20.dp, end = 20.dp, bottom = 112.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "trends_header", contentType = "trends_header") {
            // Range heading ("This week" exact node on D7 for `scripts/check emulator-demo`)
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = range.heading,
                        style = GooseType.EditorialTitle.copy(color = tokens.contentPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (windowCaption != null || isZoomedAnchor) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (windowCaption != null) {
                                Text(
                                    text = windowCaption,
                                    style = GooseType.MonoCaption.copy(
                                        fontSize = 10.sp,
                                        color = if (isZoomedAnchor) tokens.contentSecondary else tokens.contentTertiary,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (isZoomedAnchor) {
                                Box(
                                    modifier = Modifier
                                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                        .semantics { contentDescription = "Reset explorer window to selected date" }
                                        .goosePressable(pressedScale = 0.95f, role = Role.Button) {
                                            explorerAnchor = selectedDate
                                        },
                                    contentAlignment = Alignment.CenterEnd,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(tokens.surfaceElevated)
                                            .border(0.5.dp, tokens.borderDockActive, RoundedCornerShape(999.dp))
                                            .padding(horizontal = 9.dp, vertical = 4.dp),
                                    ) {
                                        Text(
                                            text = "RESET",
                                            style = GooseType.MonoLabel.copy(
                                                fontSize = 9.sp,
                                                color = tokens.contentPrimary,
                                            ),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
        }

        item(key = "range_chips", contentType = "chips") {
            // 48dp range chips: 7D · 14D · 30D · 90D · 1Y · ALL
            GooseRangeChips(
                ranges = GooseChartRange.entries,
                selected = range,
                onSelect = { range = it },
                isEnabled = { selectedMetric.supportsRange(it) },
            )
        }

        item(key = "metric_switcher", contentType = "chips") {
            // 48dp metric switcher chips across Recovery · Sleep · Load · Vitals
            Column {
                GooseMetricSwitcherRow(
                    metrics = GooseMetricKey.trendsSwitcherMetrics,
                    selected = selectedMetric,
                    onSelect = { next ->
                        selectedMetric = next
                        if (!next.supportsRange(range)) range = GooseChartRange.D30
                    },
                )
                Spacer(Modifier.height(14.dp))
            }
        }

        item(key = "hero_chart", contentType = "chart") {
            // Hero scrubbable chart (200dp) — keeps exact "CHARGE" text node when Charge is selected
            Column {
                if (matchedSnapshot == null) {
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp)) {
                        Text(
                            text = selectedMetric.kicker,
                            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "—",
                            style = GooseType.MonoHero.copy(color = tokens.contentPrimary),
                        )
                    }
                } else if (heroSeries == null || heroSeries.points.none { it.isMeasured }) {
                    GooseEmptyState(
                        title = selectedMetric.kicker,
                        reason = "No ${selectedMetric.shortLabel.lowercase(Locale.US)} history in ${effectiveRange.label}",
                        actionLabel = "STRAP",
                        onAction = onOpenStrapHub,
                    )
                } else {
                    GooseScrubbableChart(
                        series = heroSeries,
                        plotHeight = 200.dp,
                        onJumpToDay = onJumpToDay,
                        onZoomBucket = { bucketEnd ->
                            explorerAnchor = bucketEnd
                            range = range.nextFinerRange()
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .goosePressable(pressedScale = 0.985f) { onOpenMetric(selectedMetric, effectiveRange) }
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "FULL ${selectedMetric.shortLabel.uppercase(Locale.US)} ANALYSIS",
                            style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = tokens.contentSecondary),
                        )
                        Text(
                            text = "OPEN ›",
                            style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = tokens.contentPrimary),
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                GooseHairlineDivider()
                Spacer(Modifier.height(14.dp))
            }
        }

        // Compact tappable summary sparkline rows (`2.6`) — keeps CHARGE node always present
        item(key = "summary_charge", contentType = "sparkline_row") {
            Column {
                TrendsCompactSummaryRow(
                    kicker = "CHARGE",
                    valueText = "${GooseLogic.formatPercent(summarySnapshot?.chargeSummary?.first)} AVG",
                    values = summarySnapshot?.chargeSummary?.second.orEmpty(),
                    accent = tokens.forRecovery(summarySnapshot?.chargeSummary?.first),
                    active = selectedMetric == GooseMetricKey.Charge,
                    onClick = { selectedMetric = GooseMetricKey.Charge },
                )
                GooseHairlineDivider()
            }
        }

        item(key = "summary_sleep", contentType = "sparkline_row") {
            Column {
                TrendsCompactSummaryRow(
                    kicker = "SLEEP",
                    valueText = "${GooseLogic.formatDurationMinutes(summarySnapshot?.sleepSummary?.first)} AVG",
                    values = summarySnapshot?.sleepSummary?.second.orEmpty(),
                    accent = tokens.signalSleep,
                    active = selectedMetric == GooseMetricKey.SleepMinutes,
                    onClick = { selectedMetric = GooseMetricKey.SleepMinutes },
                )
                GooseHairlineDivider()
            }
        }

        item(key = "summary_strain", contentType = "sparkline_row") {
            Column {
                TrendsCompactSummaryRow(
                    kicker = "STRAIN",
                    valueText = "${GooseLogic.formatStrain(summarySnapshot?.strainSummary?.first)} AVG",
                    values = summarySnapshot?.strainSummary?.second.orEmpty(),
                    accent = tokens.signalStrain,
                    active = selectedMetric == GooseMetricKey.Strain,
                    onClick = { selectedMetric = GooseMetricKey.Strain },
                )
                GooseHairlineDivider()
            }
        }

        item(key = "insights_header", contentType = "section_header") {
            Column {
                Spacer(Modifier.height(18.dp))
                GooseSectionHeader(title = "INSIGHTS & LOGS")
            }
        }

        item(key = "row_journal", contentType = "hairline_row") {
            Column {
                GooseHairlineRow(
                    icon = Icons.Rounded.EditNote,
                    iconTint = tokens.contentSecondary,
                    title = "Daily Journal",
                    subtitle = "Voice or sentence check-in & impact",
                    onClick = onOpenJournal,
                )
                GooseHairlineDivider()
            }
        }

        item(key = "row_biomarkers", contentType = "hairline_row") {
            Column {
                GooseHairlineRow(
                    icon = Icons.Rounded.Biotech,
                    iconTint = tokens.contentSecondary,
                    title = "Bloodwork Vault",
                    subtitle = "Labs, optimal bands & 14d strap pairing",
                    onClick = onOpenBloodworkVault,
                )
                GooseHairlineDivider()
            }
        }

        item(key = "nav_spacer", contentType = "spacer") {
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}

private val spanSameYearFmt = DateTimeFormatter.ofPattern("MMM d", Locale.US)
private val spanCrossYearFmt = DateTimeFormatter.ofPattern("MMM ''yy", Locale.US)

/**
 * Pure date-span caption for the Trends explorer header: shows exact calendar bounds when zoomed
 * into an older bucket (`NOV 18 – NOV 24`), or `{N}D WINDOW` (e.g. `900D WINDOW`) on long-horizon `ALL`.
 */
internal fun formatTrendsWindowCaption(
    range: GooseChartRange,
    anchorDate: LocalDate,
    window: DayWindow?,
    isZoomed: Boolean,
): String? {
    val start: LocalDate
    val end: LocalDate
    if (window != null && window.isValid) {
        start = window.start
        end = window.endExclusive.minusDays(1)
    } else if (range == GooseChartRange.ALL) {
        return null
    } else {
        start = anchorDate.minusDays((range.days - 1L).coerceAtLeast(0L))
        end = anchorDate
    }

    val spanDays = window?.dayCount ?: (java.time.temporal.ChronoUnit.DAYS.between(start, end).toInt() + 1)
    if (range == GooseChartRange.ALL && !isZoomed && spanDays >= 180) {
        return "${spanDays}D WINDOW"
    }
    if (!isZoomed && range != GooseChartRange.ALL) {
        return null
    }
    val fmt = if (start.year == end.year) spanSameYearFmt else spanCrossYearFmt
    return "${start.format(fmt).uppercase(Locale.US)} – ${end.format(fmt).uppercase(Locale.US)}"
}

@Composable
private fun TrendsCompactSummaryRow(
    kicker: String,
    valueText: String,
    values: List<Double?>,
    accent: Color,
    active: Boolean,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .goosePressable(pressedScale = 0.985f, onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Explicit active-left 2dp vertical accent rule
        Box(
            modifier = Modifier
                .width(2.dp)
                .height(34.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(if (active) accent else Color.Transparent),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = kicker,
                style = GooseType.MonoLabel.copy(
                    color = if (active) accent else tokens.contentSecondary,
                ),
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = valueText,
                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
            )
        }
        // Non-interactive 28dp sparkline with faint dashed mean reference line + solid endpoint dot (drawWithCache)
        val finite = remember(values) { values.filterNotNull().filter { it.isFinite() } }
        val dom = remember(finite) {
            GooseChartMath.yDomain(finite, DomainPolicy(minPadding = 1.0, paddingFraction = 0.1))
        }
        val meanVal = remember(finite) { finite.takeIf { it.size >= 2 }?.average() }
        val sparkDrawModifier = remember(finite, dom, meanVal, accent, tokens) {
            Modifier.drawWithCache {
                if (dom == null || finite.size < 2) {
                    return@drawWithCache onDrawBehind {}
                }
                val padX = 3.dp.toPx()
                val padY = 3.dp.toPx()
                val innerW = (size.width - padX * 2f).coerceAtLeast(1f)
                val innerH = (size.height - padY * 2f).coerceAtLeast(1f)
                fun yAt(v: Double): Float =
                    padY + innerH * (1f - GooseChartMath.normalizedY(dom, v).toFloat().coerceIn(0f, 1f))

                val dashPx = 3.dp.toPx()
                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(dashPx, dashPx))
                val meanStrokePx = 0.75.dp.toPx()
                val lineStroke = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round)
                val haloRadius = 3.25.dp.toPx()
                val dotRadius = 2.25.dp.toPx()
                val meanY = meanVal?.takeIf { it.isFinite() }?.let { yAt(it) }

                val path = Path()
                val step = innerW / (finite.size - 1).coerceAtLeast(1).toFloat()
                var lastX = padX
                var lastY = yAt(finite.first())
                finite.forEachIndexed { idx, v ->
                    val x = padX + idx * step
                    val y = yAt(v)
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    lastX = x
                    lastY = y
                }
                val endCenter = Offset(lastX, lastY)

                onDrawBehind {
                    if (meanY != null) {
                        drawLine(
                            color = tokens.borderGridRule,
                            start = Offset(0f, meanY),
                            end = Offset(size.width, meanY),
                            strokeWidth = meanStrokePx,
                            pathEffect = dashEffect,
                        )
                    }
                    drawPath(path, color = accent, style = lineStroke)
                    drawCircle(color = tokens.surfaceCanvas, radius = haloRadius, center = endCenter)
                    drawCircle(color = accent, radius = dotRadius, center = endCenter)
                }
            }
        }
        Spacer(
            modifier = Modifier
                .width(88.dp)
                .height(28.dp)
                .then(sparkDrawModifier),
        )
    }
}

private data class HealthMonitorSnapshot(
    val journalFlags: RadarJournalFlags,
    val spo2ByDay: Map<String, Double>,
)

private suspend fun loadHealthMonitorSnapshot(viewModel: AppViewModel, date: LocalDate) =
    HealthMonitorSnapshot(
        journalFlags = loadRadarJournalFlags(viewModel, date),
        spo2ByDay = GooseSpo2Data.loadHealthConnectSpo2ByDay(viewModel, date.minusDays(89).toString(), date.toString()),
    )

@Composable
private fun rememberHealthMonitorSnapshot(viewModel: AppViewModel, date: LocalDate): HealthMonitorSnapshot? {
    val inputs = rememberGooseSnapshotKeyInputs(viewModel)
    val cache = viewModel.gooseSnapshots
    val healthConnectLastSync by viewModel.hcLastSync.collectAsStateWithLifecycle()
    val cacheKey = GooseSnapshotKeys.health(
        inputs, date.toEpochDay(), com.noop.ui.logicalDayNow().toEpochDay(),
        "${CoreReaderState.coreAvailable}|$healthConnectLastSync",
    )
    var snapshot by key(date) {
        rememberGooseSnapshot<HealthMonitorSnapshot>(cache, cacheKey)
    }
    LaunchedEffect(cacheKey) {
        snapshot = cache.loadSnapshot(cacheKey, approxBytes = { 512L + 96L * it.spo2ByDay.size }) {
            loadHealthMonitorSnapshot(viewModel, date)
        }
    }
    return snapshot
}

@Composable
private fun GooseHealthMonitorBody(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    listState: LazyListState,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
    onOpenLiveHrStress: () -> Unit,
    onOpenEcg: () -> Unit,
    onOpenBackupExport: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    onOpenBodyLoadPkOverlay: () -> Unit,
    onOpenStrapHub: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val spo2CandidateByDay by viewModel.spo2CandidateByDay.collectAsStateWithLifecycle()
    val hrvOverCountByDay by viewModel.hrvOverCountByDay.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val health = rememberHealthMonitorSnapshot(viewModel, selectedDate)
    val radarJournalFlags = health?.journalFlags ?: RadarJournalFlags()
    val hcSpo2ByDay = health?.spo2ByDay.orEmpty()
    val tempUnit = remember { UnitPrefs.temperature(context) }
    val spo2Toggle = remember { NoopPrefs.spo2CandidateDisplay(context) }
    val vitals = remember(days, selectedDate, spo2CandidateByDay, hrvOverCountByDay, tempUnit, spo2Toggle, hcSpo2ByDay) {
        latestVitals(
            days = days,
            tempUnit = tempUnit,
            spo2CandidateByDay = spo2CandidateByDay,
            spo2ToggleOn = spo2Toggle,
            hrvOverCountByDay = hrvOverCountByDay,
            asOfDay = selectedDate.toString(),
            hcSpo2ByDay = hcSpo2ByDay,
        )
            .filter { it.key != "spo2raw" }
            .sortedBy {
                listOf("hrv", "rhr", "resp", "spo2", "skin").indexOf(it.key).let { i -> if (i < 0) 99 else i }
            }
    }
    val hasRawSpo2 = spo2CandidateByDay[selectedDate.toString()] != null
    val healthModel = remember(selectedDate, days, vitals, hasRawSpo2, radarJournalFlags, hcSpo2ByDay) {
        HealthMonitorReducer.evaluate(
            selectedDate = selectedDate,
            days = days,
            vitals = vitals,
            // NoopPrefs.spo2CandidateDisplay gates unverified candidate estimates, not the strap SpO2 sensor.
            spo2ToggleEnabled = true,
            hasRawSpo2Records = hasRawSpo2,
            userLoggedFeverOrSick = radarJournalFlags.sick,
            confounderAlcohol = radarJournalFlags.alcohol,
            confounderStress = radarJournalFlags.stress,
            hcSpo2ByDay = hcSpo2ByDay,
        )
    }
    val scored = remember(vitals) { vitals.filter { it.direction != VitalDirection.NO_DATA } }
    val outOfRange = healthModel.outOfRangeCount
    val inRange = healthModel.inRangeOrFavorableCount

    val statusColor = when {
        scored.isEmpty() -> tokens.contentTertiary
        outOfRange > 0 -> tokens.signalWarning
        else -> tokens.signalRecoveryHigh
    }
    val vitalsRangeSummary = when {
        healthModel.warmingUpBaselineNights != null -> "BASELINE ${healthModel.warmingUpBaselineNights}/14 · POP. RANGE"
        scored.isEmpty() -> "CALIBRATING · 30D"
        outOfRange == 0 -> "$inRange/${scored.size} IN RANGE · 30D"
        else -> "$outOfRange OUTSIDE · 30D"
    }

    val vitalBullets = remember(days, selectedDate, vitals, healthModel.spo2HonestyState, hcSpo2ByDay) {
        buildHealthMonitorBulletMap(
            days = days,
            selectedDate = selectedDate,
            vitals = vitals,
            spo2State = healthModel.spo2HonestyState.state,
            hcSpo2ByDay = hcSpo2ByDay,
        )
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(top = 12.dp, bottom = 112.dp),
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument),
    ) {
        item(key = "deviation_radar", contentType = "instrument_panel") {
            Column {
                GooseDeviationRadarHost(
                    selectedDate = selectedDate,
                    viewModel = viewModel,
                    collapsibleWhenNominal = true,
                    onOpenMetric = { metric -> onOpenMetric(metric, GooseChartRange.D30) },
                    preloadedHcSpo2ByDay = hcSpo2ByDay,
                    preloadedJournalFlags = radarJournalFlags,
                )
                Spacer(Modifier.height(10.dp))
            }
        }

        item(key = "live_cardiac", contentType = "live_cardiac") {
            Column {
                LiveCardiacMonitorPanel(
                    viewModel = viewModel,
                    onOpenLiveHrStress = onOpenLiveHrStress,
                )
                Spacer(Modifier.height(10.dp))
            }
        }

        // 5 Overnight Vitals vs Personal Baseline Instrument Grid (virtualized per vital row)
        item(key = "vitals_header", contentType = "instrument_header") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(tokens.surfaceInstrument),
            ) {
                GooseGridRule()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "5 OVERNIGHT VITALS VS BASELINE",
                        style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = vitalsRangeSummary,
                        style = GooseType.MonoLabel.copy(color = statusColor),
                        maxLines = 1,
                    )
                }
            }
        }

        if (vitals.isEmpty()) {
            item(key = "vitals_empty", contentType = "empty_state") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(tokens.surfaceInstrument)
                        .padding(horizontal = 16.dp),
                ) {
                    GooseEmptyState(
                        title = "Calibrating overnight baselines",
                        reason = "Awaiting overnight baseline nights",
                        actionLabel = "STRAP",
                        onAction = onOpenStrapHub,
                    )
                }
            }
        } else {
            itemsIndexed(
                items = vitals,
                key = { _, v -> "vital_${v.key}" },
                contentType = { _, _ -> "vital_row" },
            ) { idx, v ->
                val inlineProvenanceLabel: String? = if (v.key == "spo2") {
                    when {
                        healthModel.spo2HonestyState.state == Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED ->
                            com.noop.ui.HealthVitalsLogic.Provenance.CAL.badge
                        healthModel.spo2HonestyState.state == Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT ->
                            com.noop.ui.HealthVitalsLogic.Provenance.HC.badge
                        healthModel.spo2HonestyState.state == Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY ->
                            com.noop.ui.HealthVitalsLogic.Provenance.CSV.badge
                        hasRawSpo2 -> Provenance.CAND.name
                        else -> null
                    }
                } else null
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(tokens.surfaceInstrument)
                        .padding(horizontal = 16.dp),
                ) {
                    HealthMonitorVitalInstrumentRow(
                        vital = v,
                        bullet = vitalBullets[v.key],
                        spo2State = healthModel.spo2HonestyState.state,
                        captionOverride = if (v.key == "spo2") healthModel.spo2Caption else null,
                        provenanceLabel = inlineProvenanceLabel,
                        onClick = { onOpenMetric(GooseMetricKey.fromVitalKey(v.key), GooseChartRange.D30) },
                    )
                    if (idx < vitals.lastIndex) GooseHairlineDivider(color = tokens.borderHairline)
                }
            }
        }

        item(key = "vitals_footer", contentType = "rule") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(tokens.surfaceInstrument),
            ) {
                Spacer(Modifier.height(14.dp))
                GooseGridRule()
                Spacer(Modifier.height(10.dp))
            }
        }

        // Diagnostic & Cardiac Tools (strictly monochrome icons; live vital status is the only color)
        item(key = "cardiac_tools_header", contentType = "section_header") {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                GooseSectionHeader(title = "CARDIAC TOOLS")
                GooseEcgCaptureEntry(viewModel.ble)
            }
        }

        item(key = "tool_ecg", contentType = "hairline_row") {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                GooseHairlineRow(
                    icon = Icons.Rounded.MonitorHeart,
                    iconTint = tokens.contentSecondary,
                    title = EcgHonestyContract.CHANNEL,
                    subtitle = "Waveform & beat intervals",
                    trailingText = "STRIPS",
                    trailingColor = tokens.contentTertiary,
                    onClick = onOpenEcg,
                )
                GooseHairlineDivider(color = tokens.borderHairline)
            }
        }

        item(key = "tool_live_hr", contentType = "hairline_row") {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                GooseHairlineRow(
                    icon = Icons.Rounded.Favorite,
                    iconTint = tokens.contentSecondary,
                    title = "Live HR & Stress Monitor",
                    subtitle = "Real-time BPM, R-R intervals, stress curve & breathwork",
                    onClick = onOpenLiveHrStress,
                )
                GooseHairlineDivider(color = tokens.borderHairline)
            }
        }

        item(key = "tool_biomarkers", contentType = "hairline_row") {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                GooseHairlineRow(
                    icon = Icons.Rounded.Biotech,
                    iconTint = tokens.contentSecondary,
                    title = "Bloodwork Biomarker Vault",
                    subtitle = "ApoB, hs-CRP, Ferritin, Vitamin D, Free T & 14d strap pairing",
                    onClick = onOpenBloodworkVault,
                )
                GooseHairlineDivider(color = tokens.borderHairline)
            }
        }

        item(key = "tool_pk_overlay", contentType = "hairline_row") {
            HealthMonitorPkOverlayRow(
                selectedDate = selectedDate,
                coreRevision = coreRevision,
                onOpenBodyLoadPkOverlay = onOpenBodyLoadPkOverlay,
            )
        }

        item(key = "tool_export", contentType = "hairline_row") {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                GooseHairlineRow(
                    icon = Icons.Rounded.Download,
                    iconTint = tokens.contentSecondary,
                    title = "Export Local Biometric Data",
                    subtitle = "Offline archive & CSV export",
                    onClick = onOpenBackupExport,
                )
                GooseHairlineDivider(color = tokens.borderHairline)
            }
        }

        item(key = "nav_spacer", contentType = "spacer") {
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}

/**
 * Isolated leaf composable collecting 1 Hz [AppViewModel.bpm] and [AppViewModel.live] so
 * Health Monitor's overnight vitals, bullet tracks, and cardiac tools never recompose at 1 Hz.
 */
@Composable
private fun LiveCardiacMonitorPanel(
    viewModel: AppViewModel,
    onOpenLiveHrStress: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val bpm by viewModel.bpm.collectAsStateWithLifecycle()
    val live by viewModel.live.collectAsStateWithLifecycle()
    val liveHr = bpm ?: live.heartRate
    val isStreaming = live.streamingLiveHR

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument),
    ) {
        GooseGridRule()
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "LIVE CARDIAC MONITOR",
                    style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onOpenLiveHrStress),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Text(
                        text = "STREAM ›",
                        style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .goosePressable(pressedScale = 0.985f, role = Role.Button, onClick = onOpenLiveHrStress)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Cell 1: LIVE BPM
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "LIVE BPM",
                        style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LiveCardiacPulseDot(streaming = isStreaming)
                        Text(
                            text = liveHr?.let { "$it bpm" } ?: "— bpm",
                            style = GooseType.MonoMetric.copy(
                                fontSize = 22.sp,
                                color = if (liveHr != null) tokens.contentPrimary else tokens.contentSecondary,
                            ),
                            maxLines = 1,
                        )
                    }
                }

                // Vertical instrument rule separating cells
                Box(
                    modifier = Modifier
                        .padding(horizontal = 14.dp)
                        .width(0.5.dp)
                        .height(38.dp)
                        .background(tokens.borderHairline),
                )

                // Cell 2: STREAM STATE
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "STREAM STATE",
                        style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (isStreaming) "STREAMING" else "IDLE",
                        style = GooseType.MonoValue.copy(
                            fontSize = 14.sp,
                            color = if (isStreaming) tokens.signalRecoveryLow else tokens.contentSecondary,
                        ),
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = if (isStreaming) {
                            "LIVE HR · STREAMING"
                        } else {
                            "${liveHr?.let { "$it bpm" } ?: "— bpm"} · LIVE HR · IDLE"
                        },
                        style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        GooseGridRule()
    }
}

@Composable
private fun LiveCardiacPulseDot(streaming: Boolean) {
    val tokens = GooseTheme.tokens
    if (streaming && !rememberPoseStill()) {
        val transition = rememberInfiniteTransition(label = "live_cardiac_pulse")
        val alphaState = transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "live_cardiac_pulse_alpha",
        )
        Box(
            modifier = Modifier
                .size(8.dp)
                .graphicsLayer { alpha = alphaState.value }
                .clip(CircleShape)
                .background(tokens.signalRecoveryLow),
        )
    } else {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (streaming) tokens.signalRecoveryLow else tokens.contentTertiary),
        )
    }
}

internal fun buildHealthMonitorBulletMap(
    days: List<DailyMetric>,
    selectedDate: LocalDate,
    vitals: List<Vital>,
    spo2State: Spo2HonestyGuard.Spo2NightState,
    hcSpo2ByDay: Map<String, Double> = emptyMap(),
): Map<String, GooseVitalRangeMath.VitalBulletGeometry?> {
    val parsedDays = days.mapNotNull { dm ->
        runCatching { LocalDate.parse(dm.day) }.getOrNull()?.let { it to dm }
    }.sortedBy { it.first }

    val out = LinkedHashMap<String, GooseVitalRangeMath.VitalBulletGeometry?>(vitals.size)
    for (v in vitals) {
        val metric = GooseMetricKey.fromVitalKey(v.key)
        val targetDay = v.readingDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: selectedDate
        val allowPlot = when (v.key) {
            "spo2" -> GooseVitalRangeMath.allowSpo2Plot(
                isEstimate = v.isEstimate,
                isNoData = v.direction == VitalDirection.NO_DATA,
                state = spo2State,
            )
            else -> !v.isEstimate && v.direction != VitalDirection.NO_DATA
        }
        val history: List<Pair<LocalDate, Double>> = when (v.key) {
            "hrv" -> parsedDays.mapNotNull { (d, dm) -> dm.avgHrv?.let { d to it } }
            "rhr" -> parsedDays.mapNotNull { (d, dm) -> dm.restingHr?.toDouble()?.let { d to it } }
            "resp" -> parsedDays.mapNotNull { (d, dm) -> dm.respRateBpm?.let { d to it } }
            "spo2" -> {
                val merged = LinkedHashMap<LocalDate, Double>()
                for ((d, dm) in parsedDays) {
                    val vPct = GooseSpo2Data.resolveDaySpo2(dm.day, dm, hcSpo2ByDay).spo2Pct
                    if (vPct != null && vPct.isFinite()) merged[d] = vPct
                }
                for ((dayIso, hcVal) in hcSpo2ByDay) {
                    val d = runCatching { LocalDate.parse(dayIso) }.getOrNull() ?: continue
                    if (hcVal.isFinite() && hcVal in 50.0..100.0 && d !in merged) merged[d] = hcVal
                }
                merged.entries.sortedBy { it.key }.map { it.key to it.value }
            }
            "skin" -> {
                val leadsAbsolute = v.value?.let { VitalBands.isAbsoluteSkinTemp(it) } == true
                parsedDays.mapNotNull { (d, dm) ->
                    val raw = if (leadsAbsolute) {
                        dm.skinTempC ?: dm.skinTempDevC?.takeIf { VitalBands.isAbsoluteSkinTemp(it) }
                    } else {
                        dm.skinTempDevC
                    }
                    raw?.let { d to it }
                }
            }
            else -> emptyList()
        }
        out[v.key] = GooseVitalRangeMath.evaluateBulletForDay(
            metric = metric,
            allSortedHistory = history,
            targetDay = targetDay,
            actualValue = v.value,
            allowPlotValue = allowPlot,
        )
    }
    return out
}

internal enum class VitalDisplayStatusTone {
    POSITIVE,
    WARNING,
    NEUTRAL,
}

internal data class HealthMonitorVitalDisplayModel(
    val title: String,
    val valueText: String,
    val formattedDelta: String?,
    val captionLine: String,
    val statusLabel: String,
    val statusTone: VitalDisplayStatusTone,
    val isCaveatWarning: Boolean,
    val accessibilityDescription: String,
)

/**
 * Pure presentation resolver for Health Monitor rows enforcing the 5-state [Spo2HonestyGuard]
 * across visible value text, delta text, status label, and TalkBack accessibility output so an
 * uncalibrated or suppressed SpO2 % NEVER leaks into UI or screen-reader copy.
 */
internal fun resolveHealthMonitorVitalDisplay(
    vital: Vital,
    captionOverride: String?,
    spo2State: Spo2HonestyGuard.Spo2NightState,
): HealthMonitorVitalDisplayModel {
    val title = GooseLogic.formatVitalTitle(vital.label)
    val baseCaption = captionOverride
        ?: GooseLogic.normalizeVitalRangeCaption(vital.rangeCaption)
        ?: vital.missingCaption

    val isSpo2 = vital.key == "spo2"
    val allowSpo2Numeric = !isSpo2 || GooseVitalRangeMath.allowSpo2Plot(
        isEstimate = vital.isEstimate,
        isNoData = vital.direction == VitalDirection.NO_DATA,
        state = spo2State,
    )

    if (!allowSpo2Numeric) {
        val statusLabel = when (spo2State) {
            Spo2HonestyGuard.Spo2NightState.TOGGLE_OFF -> "OFF"
            else -> "NO DATA"
        }
        return HealthMonitorVitalDisplayModel(
            title = title,
            valueText = "—",
            formattedDelta = null,
            captionLine = baseCaption,
            statusLabel = statusLabel,
            statusTone = VitalDisplayStatusTone.NEUTRAL,
            isCaveatWarning = false,
            accessibilityDescription = "$title: $baseCaption",
        )
    }

    val (statusLabel, statusTone) = when {
        vital.isEstimate && vital.value != null -> "ESTIMATE" to VitalDisplayStatusTone.NEUTRAL
        vital.direction == VitalDirection.FAVORABLE -> "FAVORABLE" to VitalDisplayStatusTone.POSITIVE
        vital.direction == VitalDirection.IN_RANGE -> "IN RANGE" to VitalDisplayStatusTone.POSITIVE
        vital.direction == VitalDirection.ADVERSE -> "OUTSIDE" to VitalDisplayStatusTone.WARNING
        else -> "NO DATA" to VitalDisplayStatusTone.NEUTRAL
    }

    val hasReading = vital.direction != VitalDirection.NO_DATA || vital.value != null
    val captionLine = buildString {
        if (!vital.secondary.isNullOrBlank() && vital.direction != VitalDirection.NO_DATA) {
            append(vital.secondary.replace("Δ°", "°"))
            append(" · ")
        }
        append(baseCaption)
        if (!vital.caveat.isNullOrBlank() && hasReading) {
            append(" · ")
            append(vital.caveat)
        }
    }
    val formattedDelta = GooseLogic.formatVitalDelta(vital.deltaText, vital.unit)
    val valueText = GooseLogic.formatVitalValue(vital.formattedValue)
    val a11y = if (hasReading && valueText != "—") {
        listOfNotNull("$title: $valueText", vital.asOfLabel, captionLine, statusLabel).joinToString(", ")
    } else {
        "$title: $baseCaption"
    }

    return HealthMonitorVitalDisplayModel(
        title = title,
        valueText = valueText,
        formattedDelta = formattedDelta,
        captionLine = captionLine,
        statusLabel = statusLabel,
        statusTone = statusTone,
        isCaveatWarning = !vital.caveat.isNullOrBlank() && hasReading,
        accessibilityDescription = a11y,
    )
}

/**
 * Layer B Health Monitor vital instrument row featuring a horizontal personal-range bullet track
 * (`mean ± 2σ` personal band or population fallback, center tick, knockout-halo dot at the actual
 * calibrated value), inline `GooseProvenanceChip` (`CAL`/`CAND`), and inline `Vital.caveat`.
 */
@Composable
private fun HealthMonitorVitalInstrumentRow(
    vital: Vital,
    bullet: GooseVitalRangeMath.VitalBulletGeometry?,
    spo2State: Spo2HonestyGuard.Spo2NightState,
    captionOverride: String? = null,
    provenance: Provenance? = null,
    provenanceLabel: String? = null,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val display = remember(vital, captionOverride, spo2State) {
        resolveHealthMonitorVitalDisplay(
            vital = vital,
            captionOverride = captionOverride,
            spo2State = spo2State,
        )
    }
    val statusColor = when (display.statusTone) {
        VitalDisplayStatusTone.POSITIVE -> tokens.signalRecoveryHigh
        VitalDisplayStatusTone.WARNING -> tokens.signalWarning
        VitalDisplayStatusTone.NEUTRAL -> tokens.contentTertiary
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .goosePressable(pressedScale = 0.985f, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = display.accessibilityDescription }
            .padding(vertical = 12.dp),
    ) {
        // Row 1: status dot + title + inline provenance chip | value + delta
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).padding(end = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Text(
                    text = display.title,
                    style = GooseType.CardTitle.copy(fontSize = 14.sp, color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (provenanceLabel != null) {
                    GooseProvenanceChip(label = provenanceLabel)
                } else if (provenance != null) {
                    GooseProvenanceChip(provenance)
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (display.formattedDelta != null) {
                    Text(
                        text = display.formattedDelta,
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary, fontSize = 10.sp),
                        maxLines = 1,
                    )
                }
                Text(
                    text = display.valueText,
                    style = GooseType.MonoValue.copy(fontSize = 14.sp, color = tokens.contentPrimary),
                    maxLines = 1,
                )
            }
        }

        // Row 2: Horizontal personal-range bullet track (shaded band, center tick, knockout-halo value dot)
        if (bullet != null) {
            Spacer(Modifier.height(8.dp))
            val bulletDrawModifier = remember(bullet, statusColor, tokens) {
                Modifier.drawWithCache {
                    val midY = size.height * 0.5f
                    val trackH = 1.5.dp.toPx()
                    val bandL = bullet.bandStartFraction * size.width
                    val bandR = bullet.bandEndFraction * size.width
                    val bandW = (bandR - bandL).coerceAtLeast(4.dp.toPx())
                    val bandH = 8.dp.toPx()
                    val bandTop = midY - bandH * 0.5f
                    val corner = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                    val bandStroke = Stroke(width = 0.5.dp.toPx())
                    val bracketStroke = 0.75.dp.toPx()
                    val centerStroke = 1.dp.toPx()
                    val centerHalfH = 6.dp.toPx()
                    val cx = bullet.centerFraction * size.width
                    val centerColor = tokens.contentTertiary.copy(alpha = 0.75f)
                    val valFrac = bullet.valueFraction
                    val vx = valFrac?.let { it * size.width }
                    val haloRadius = 5.5.dp.toPx()
                    val dotRadius = 3.25.dp.toPx()

                    onDrawBehind {
                        drawLine(
                            color = tokens.trackSubtle,
                            start = Offset(0f, midY),
                            end = Offset(size.width, midY),
                            strokeWidth = trackH,
                            cap = StrokeCap.Round,
                        )
                        if (bullet.isPersonalBand) {
                            drawRoundRect(
                                color = tokens.chartBandOptimal,
                                topLeft = Offset(bandL, bandTop),
                                size = Size(bandW, bandH),
                                cornerRadius = corner,
                            )
                            drawRoundRect(
                                color = tokens.borderGridRule,
                                topLeft = Offset(bandL, bandTop),
                                size = Size(bandW, bandH),
                                cornerRadius = corner,
                                style = bandStroke,
                            )
                        } else {
                            drawRoundRect(
                                color = tokens.surfaceSlabWash,
                                topLeft = Offset(bandL, bandTop),
                                size = Size(bandW, bandH),
                                cornerRadius = corner,
                            )
                            drawLine(tokens.borderGridRule, Offset(bandL, bandTop), Offset(bandL, bandTop + bandH), bracketStroke)
                            drawLine(tokens.borderGridRule, Offset(bandR, bandTop), Offset(bandR, bandTop + bandH), bracketStroke)
                        }
                        drawLine(
                            color = centerColor,
                            start = Offset(cx, midY - centerHalfH),
                            end = Offset(cx, midY + centerHalfH),
                            strokeWidth = centerStroke,
                        )
                        if (vx != null) {
                            drawCircle(color = tokens.chartHaloKnockout, radius = haloRadius, center = Offset(vx, midY))
                            drawCircle(color = statusColor, radius = dotRadius, center = Offset(vx, midY))
                        }
                    }
                }
            }
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(16.dp)
                    .then(bulletDrawModifier),
            )
        }

        // Row 3: range / honesty caption (+ inline caveat) | directional status tag
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = display.captionLine,
                style = GooseType.MonoCaption.copy(
                    fontSize = 10.sp,
                    color = if (display.isCaveatWarning) tokens.signalWarning else tokens.contentTertiary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 10.dp),
            )
            Text(
                text = display.statusLabel,
                style = GooseType.MonoLabel.copy(color = statusColor, fontSize = 9.sp),
                maxLines = 1,
            )
        }
    }
}

// =============================================================================
// NATIVE LAYER B MG ON-DEMAND ECG ARCHIVE SCREEN (REPLACES LEGACY BLUE FORGE ECG)
// =============================================================================

@Composable
fun GooseEcgScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenLocalBackup: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var readings by remember { mutableStateOf<List<CoreEcg.Reading>?>(null) }
    var selectedReading by remember { mutableStateOf<CoreEcg.Reading?>(null) }
    var pendingDelete by remember { mutableStateOf<CoreEcg.Reading?>(null) }
    var compareMode by rememberSaveable { mutableStateOf(false) }
    var pinnedBaselineId by remember { mutableStateOf(readPinnedEcgBaselineId(context)) }
    val archive = viewModel.ble.claspEcg.archive
    val tombstonedIds by archive.tombstonedIds.collectAsStateWithLifecycle(initialValue = emptySet())

    LaunchedEffect(viewModel.ble) { viewModel.ble.claspEcg.recoverOnOpen() }
    val capture by viewModel.ble.claspEcg.state.collectAsStateWithLifecycle()
    LaunchedEffect(capture.phase) {
        readings = viewModel.ble.claspEcg.readings().orEmpty()
    }

    val visibleReadings = remember(readings, tombstonedIds, archive) {
        readings?.let { archive.visibleReadings(it, tombstonedIds) }
    }
    val contextById = rememberEcgStripContextById(
        viewModel = viewModel,
        readings = visibleReadings,
        pinnedBaselineId = pinnedBaselineId,
    )

    BackHandler(enabled = selectedReading != null) {
        selectedReading = null
    }

    val current = selectedReading
    if (current != null) {
        GooseEcgViewerScreen(
            reading = current,
            archive = viewModel.ble.claspEcg.archive,
            onBack = { selectedReading = null },
            contextTags = contextById[current.id].orEmpty(),
        )
        return
    }

    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = EcgHonestyContract.CHANNEL,
            subtitle = "SAVED READINGS",
            onBack = onBack,
            instrumentMode = true,
        )

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val list = visibleReadings
            val trailingCount = when {
                list == null -> "LOADING"
                list.size == 1 -> "1 STRIP"
                else -> "${list.size} STRIPS"
            }
            LazyColumn(
                contentPadding = PaddingValues(bottom = 32.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "ecg_capture_entry", contentType = "capture_entry") {
                    GooseEcgCaptureEntry(viewModel.ble)
                }

                item(key = "ecg_header", contentType = "instrument_header") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument),
                    ) {
                        GooseGridRule()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "CLASP STRIPS",
                                style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (list != null && list.isNotEmpty()) {
                                    Box(
                                        modifier = Modifier
                                            .clip(GooseShapes.Subtle)
                                            .background(if (compareMode) tokens.surfaceDockActive else tokens.surfaceSlab)
                                            .border(
                                                0.5.dp,
                                                if (compareMode) tokens.signalLabActive else tokens.borderGridRule,
                                                GooseShapes.Subtle,
                                            )
                                            .goosePressable(
                                                pressedScale = 0.96f,
                                                role = Role.Button,
                                                onClick = { compareMode = !compareMode },
                                            )
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    ) {
                                        Text(
                                            text = if (compareMode) "COMPARE · ON" else "COMPARE",
                                            style = GooseType.MonoLabel.copy(
                                                color = if (compareMode) tokens.contentPrimary else tokens.contentSecondary,
                                            ),
                                            maxLines = 1,
                                        )
                                    }
                                }
                                Text(
                                    text = trailingCount,
                                    style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }

                if (compareMode && list != null && list.isNotEmpty()) {
                    item(key = "ecg_compare_panel", contentType = "compare_panel") {
                        Column {
                            GooseEcgComparePanel(
                                readings = list,
                                pinnedBaselineId = pinnedBaselineId,
                                archive = archive,
                            )
                            Spacer(Modifier.height(10.dp))
                        }
                    }
                }

                when {
                    list == null -> {
                        item(key = "ecg_loading", contentType = "status_strip") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(tokens.surfaceInstrument)
                                    .padding(horizontal = 16.dp),
                            ) {
                                GooseStatusStrip(
                                    title = "Reading local archive",
                                    detail = "Checking stored strips",
                                )
                            }
                        }
                    }
                    list.isEmpty() -> {
                        item(key = "ecg_empty", contentType = "empty_state") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(tokens.surfaceInstrument)
                                    .padding(horizontal = 16.dp),
                            ) {
                                GooseEmptyState(
                                    title = "No clasp strips recorded",
                                    reason = "Imported archives appear here",
                                    actionLabel = "LOCAL BACKUP",
                                    onAction = onOpenLocalBackup,
                                )
                            }
                        }
                    }
                    else -> {
                        itemsIndexed(
                            items = list,
                            key = { _, r -> "ecg_${r.id}" },
                            contentType = { _, _ -> "ecg_strip" },
                        ) { idx, r ->
                            val chips = contextById[r.id].orEmpty()
                            val isPinned = pinnedBaselineId == r.id
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(tokens.surfaceInstrument)
                                    .padding(horizontal = 16.dp),
                            ) {
                                EcgArchiveStripRow(
                                    reading = r,
                                    onSelect = { selectedReading = r },
                                    onDelete = { pendingDelete = r },
                                )
                                GooseEcgContextChipsRow(
                                    chips = chips,
                                    isBaseline = isPinned,
                                    onToggleBaseline = {
                                        val next = if (isPinned) null else r.id
                                        pinnedBaselineId = next
                                        writePinnedEcgBaselineId(context, next)
                                    },
                                    modifier = Modifier.padding(bottom = 10.dp),
                                )
                                if (idx < list.lastIndex) GooseHairlineDivider(color = tokens.borderHairline)
                            }
                        }
                    }
                }

                item(key = "ecg_footer", contentType = "rule") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument),
                    ) {
                        Spacer(Modifier.height(14.dp))
                        GooseGridRule()
                    }
                }
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = { Text("Delete ECG strip?", style = GooseType.CardTitle.copy(color = tokens.contentPrimary)) },
            text = {
                Text(
                    text = "${EcgHonestyContract.result(target.resultCode)} · ${formatEcgDateTime(target.startTs)}",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        scope.launch { viewModel.ble.claspEcg.delete(target.id) }
                    },
                ) {
                    Text("Delete", color = tokens.signalRecoveryLow, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("Cancel", color = tokens.contentTertiary)
                }
            },
        )
    }
}

@Composable
private fun EcgArchiveStripRow(
    reading: CoreEcg.Reading,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .goosePressable(pressedScale = 0.985f, role = Role.Button, onClick = onSelect)
                .padding(vertical = 12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(tokens.contentSecondary),
                    )
                    Text(
                        text = EcgHonestyContract.result(reading.resultCode),
                        style = GooseType.CardTitle.copy(
                            fontSize = 13.sp,
                            color = tokens.contentPrimary,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = reading.averageHr?.let { "$it bpm" } ?: "— bpm",
                    style = GooseType.MonoValue.copy(
                        fontSize = 13.sp,
                        color = if (reading.averageHr != null) tokens.contentPrimary else tokens.contentTertiary,
                    ),
                    maxLines = 1,
                )
            }
            Spacer(Modifier.height(5.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${formatEcgDateTime(reading.startTs)} · ${reading.seconds}s",
                    style = GooseType.MonoCaption.copy(
                        fontSize = 10.sp,
                        color = tokens.contentSecondary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                Text(
                    text = "CODE ${reading.resultCode} · 100 Hz",
                    style = GooseType.MonoLabel.copy(
                        fontSize = 9.sp,
                        color = tokens.contentTertiary,
                    ),
                    maxLines = 1,
                )
            }
        }
        Box(
            modifier = Modifier
                .padding(start = 8.dp)
                .width(0.5.dp)
                .height(28.dp)
                .background(tokens.borderHairline),
        )
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(8.dp))
                .semantics { contentDescription = "Delete strip code ${reading.resultCode}" }
                .goosePressable(pressedScale = 0.94f, role = Role.Button, onClick = onDelete),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Delete,
                contentDescription = null,
                tint = tokens.contentTertiary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

private fun formatEcgDateTime(tsSec: Long): String {
    val locale = Locale.getDefault()
    val fmt = ecgDateTimeFmtCache.computeIfAbsent(locale) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(it)
    }
    return Instant.ofEpochSecond(tsSec).atZone(ZoneId.systemDefault()).format(fmt)
}
