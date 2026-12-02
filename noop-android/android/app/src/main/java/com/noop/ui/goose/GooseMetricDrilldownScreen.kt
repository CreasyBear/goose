package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.ui.AppViewModel
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt

private data class LoadedGhostOverlay(
    val metric: GooseMetricKey,
    val range: GooseChartRange,
    val anchorDate: LocalDate,
    val revision: Long,
    val rawHistory: List<Pair<LocalDate, Double>>,
)

internal fun toggleGhostTraceMetric(
    primary: GooseMetricKey,
    currentGhost: GooseMetricKey?,
    tapped: GooseMetricKey,
): GooseMetricKey? = when {
    tapped == primary -> null
    currentGhost == tapped -> null
    else -> tapped
}

internal fun attachGhostOverlayToSeries(
    base: GooseChartSeries,
    ghostMetric: GooseMetricKey,
    ghostRawHistory: List<Pair<LocalDate, Double>>,
): GooseChartSeries {
    val finite = ghostRawHistory.filter { it.second.isFinite() }.sortedBy { it.first }
    if (finite.isEmpty() || base.points.isEmpty()) return base
    val byDay = finite.associate { it.first to it.second }
    val secValues = ArrayList<Double?>(base.points.size)
    var hasAny = false
    for (pt in base.points) {
        val startD = pt.day ?: pt.endDay
        val endD = pt.endDay ?: pt.day
        val gv = when {
            startD == null || endD == null -> null
            startD == endD -> byDay[startD]
            else -> {
                var sum = 0.0
                var count = 0
                for ((d, v) in finite) {
                    if (!d.isBefore(startD) && !d.isAfter(endD)) {
                        sum += v
                        count++
                    }
                }
                if (count > 0) sum / count.toDouble() else null
            }
        }
        if (gv != null && gv.isFinite()) hasAny = true
        secValues.add(gv?.takeIf { it.isFinite() })
    }
    if (!hasAny) return base
    val secPts = base.points.mapIndexed { idx, pt ->
        val gv = secValues[idx]
        pt.copy(
            value = gv,
            min = gv,
            max = gv,
            quality = if (gv != null) PointQuality.SCORED else PointQuality.GAP,
        )
    }
    val mergedPts = base.points.mapIndexed { idx, pt ->
        pt.copy(secondaryValue = secValues[idx])
    }
    val label = ghostMetric.shortLabel.uppercase(Locale.US)
    val baseLegend = base.restLegendText?.takeIf { it.isNotBlank() }
    val legend = if (baseLegend != null) "VS $label · $baseLegend" else "VS $label"
    return base.copy(
        datasetKey = base.datasetKey.copy(windowKey = "${base.datasetKey.windowKey}:ghost:${ghostMetric.wireKey}"),
        points = mergedPts,
        secondaryPoints = secPts,
        secondaryLabel = label,
        secondaryUnit = ghostMetric.unit,
        restLegendText = legend,
    )
}

private fun attachShadowOverlayToSeries(
    base: GooseChartSeries,
    metric: GooseMetricKey,
    shadow: GooseMetricSeriesLoader.ShadowDiagnostics,
): GooseChartSeries {
    val shadowMap: Map<LocalDate, Double> = when (metric) {
        GooseMetricKey.Hrv -> {
            if (shadow.hrvLtRmssd.isNotEmpty()) {
                shadow.hrvLtRmssd.toMap()
            } else {
                shadow.lnRmssd7v60ByDay.mapValues { exp(it.value.m7) }
            }
        }
        GooseMetricKey.RestingHr -> shadow.rhrLow5.toMap()
        else -> emptyMap()
    }
    if (shadowMap.isEmpty()) return base
    val secPts = base.points.map { pt ->
        val sv = pt.endDay?.let { shadowMap[it] }
        pt.copy(value = sv, min = sv, max = sv, quality = if (sv != null) PointQuality.SCORED else PointQuality.GAP)
    }
    val mergedPts = base.points.mapIndexed { idx, pt ->
        pt.copy(secondaryValue = secPts[idx].value)
    }
    val label = if (metric == GooseMetricKey.Hrv) "LT SHADOW" else "LOW5 SHADOW"
    return base.copy(
        datasetKey = base.datasetKey.copy(windowKey = "${base.datasetKey.windowKey}:shadow"),
        points = mergedPts,
        secondaryPoints = secPts,
        secondaryLabel = label,
        secondaryUnit = metric.unit,
        restLegendText = "$label · ${base.restLegendText.orEmpty()}".trimEnd(' ', '·'),
    )
}

private val SLEEP_STAGE_METRICS: Set<GooseMetricKey> = setOf(
    GooseMetricKey.SleepMinutes,
    GooseMetricKey.DeepMinutes,
    GooseMetricKey.RemMinutes,
    GooseMetricKey.LightMinutes,
)

/**
 * Unified Layer B Metric Drilldown screen (`2.1`, `2.2`, `2.3`, `2.6`, `2.7`).
 *
 * Supports every [GooseMetricKey] with:
 * - Multi-horizon range chips (`7D · 14D · 30D · 90D · 1Y · ALL`)
 * - Hero scrubbable chart with leak-free personal normal band (`mean ± 2σ`) or warm-up dashed range (`BASELINE n/14`)
 * - Out-of-range markers & `OPEN DAY ›` jump-to-day
 * - Opt-in W5.2 `SHADOW` overlay & diagnostics drawer on HRV (`hrv_lt_rmssd`, artefacts, `lnRmssd7v60`) and RHR (`rhr_low5`, `rhr_low30`)
 * - `CoreMetricDetail.insights` statistics & cross-metric correlations
 * - Stacked Sleep Stages view for sleep duration / stage drilldowns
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
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val zone = remember { ZoneId.systemDefault() }
    val personalStressBaseline = remember(context, coreRevision) { NoopPrefs.stressPersonalBaseline(context) }

    var metric by rememberSaveable(initialMetric.wireKey) { mutableStateOf(initialMetric) }
    var range by rememberSaveable(initialRange.name) {
        mutableStateOf(if (initialMetric.supportsRange(initialRange)) initialRange else GooseChartRange.D30)
    }
    var showShadow by rememberSaveable(metric.wireKey, initialShowShadow) { mutableStateOf(initialShowShadow) }
    var showStackedStages by rememberSaveable(metric.wireKey, initialShowStackedStages) { mutableStateOf(initialShowStackedStages) }
    var ghostMetricWire by rememberSaveable(metric.wireKey) { mutableStateOf<String?>(null) }
    var activeAnchor by remember(anchorDate) { mutableStateOf(anchorDate) }
    var loaded by remember { mutableStateOf<GooseMetricSeriesLoader.LoadedMetricDetail?>(null) }
    var loadedGhost by remember { mutableStateOf<LoadedGhostOverlay?>(null) }
    var loading by remember { mutableStateOf(true) }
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
        pkToggleOverride ?: (
            pkOverlaySnap != null ||
                pkMarkersSnap?.hasMultiWeekRegimen == true ||
                pkMarkersSnap?.markers?.isNotEmpty() == true
            )
        )

    LaunchedEffect(metric, effectiveRange, activeAnchor, showShadow, showStackedStages) {
        onStateChanged(metric, effectiveRange, activeAnchor, showShadow, showStackedStages)
    }

    LaunchedEffect(metric, effectiveRange, activeAnchor, coreRevision, showShadow, personalStressBaseline) {
        loading = true
        loaded = withContext(Dispatchers.IO) {
            GooseMetricSeriesLoader.loadMetricDetail(
                context = context,
                viewModel = viewModel,
                metric = metric,
                range = effectiveRange,
                anchorDate = activeAnchor,
                revision = coreRevision,
                zone = zone,
                includeOverlayHrvForCharge = metric == GooseMetricKey.Charge,
                includeInsights = true,
                includeShadow = showShadow && supportsShadow,
            )
        }
        loading = false
    }

    LaunchedEffect(ghostMetric, effectiveRange, activeAnchor, coreRevision) {
        val target = ghostMetric
        if (target == null || target == metric) {
            loadedGhost = null
            return@LaunchedEffect
        }
        loadedGhost = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val ghostDetail = GooseMetricSeriesLoader.loadMetricDetail(
                    context = context,
                    viewModel = viewModel,
                    metric = target,
                    range = effectiveRange,
                    anchorDate = activeAnchor,
                    revision = coreRevision,
                    zone = zone,
                    includeOverlayHrvForCharge = false,
                    includeInsights = false,
                    includeShadow = false,
                )
                LoadedGhostOverlay(
                    metric = target,
                    range = effectiveRange,
                    anchorDate = activeAnchor,
                    revision = coreRevision,
                    rawHistory = ghostDetail.rawHistory,
                )
            }.getOrNull()
        }
    }

    LaunchedEffect(pkEligible, effectiveRange, activeAnchor, coreRevision) {
        if (!pkEligible) {
            pkMarkersSnap = null
            pkOverlaySnap = null
            return@LaunchedEffect
        }
        val (markers, overlay) = withContext(Dispatchers.IO) {
            val loader = PkSnapshotLoader.create(context)
            val m = runCatchingCancellable {
                loader.loadMultiWeekStepMarkers(
                    windowDays = effectiveRange.days.toInt(),
                    endDay = activeAnchor,
                    zone = zone,
                )
            }.getOrNull()
            val targetCompoundId = m?.markers?.lastOrNull()?.compoundId
                ?: runCatchingCancellable {
                    val store = BiohackStoreProvider.get(context)
                    val endSec = activeAnchor.plusDays(1).atStartOfDay(zone).toEpochSecond()
                    val startSec = activeAnchor.minusDays(effectiveRange.days + 14L).atStartOfDay(zone).toEpochSecond()
                    val doses = store.dosesForWindow(startSec, endSec)
                    val logged = selectLoggedOverlayCompounds(PkCompoundCatalog.ALL, doses)
                    logged.firstOrNull { (it.halfLifeHours ?: 0.0) >= 24.0 }?.id ?: logged.firstOrNull()?.id
                }.getOrNull()
            val ov = targetCompoundId?.let { cid ->
                runCatchingCancellable {
                    loader.loadBiometricOverlay(
                        compoundId = cid,
                        endDay = activeAnchor,
                        windowDays = effectiveRange.days.toInt(),
                        includeForecast = false,
                    )
                }.getOrNull()
            }
            m to ov
        }
        pkMarkersSnap = markers
        pkOverlaySnap = overlay
    }

    val isSleepStageMetric = metric in SLEEP_STAGE_METRICS

    // Strictly gate all rendering on exact requested dataset identity (`P2 #8`, `P2 #12`)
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
        ghostMetric != null &&
            g.metric == ghostMetric &&
            g.range == effectiveRange &&
            g.anchorDate == activeAnchor &&
            g.revision == coreRevision
    }

    // Attach optional W5.2 shadow / 1-tap ghost co-movement trace + LongitudinalExposureOverlay (14D/30D/90D)
    val displaySeries = remember(matchedLoaded, showShadow, metric, showPkMarkers, pkMarkersSnap, pkOverlaySnap, matchedGhost) {
        val base = matchedLoaded?.series ?: return@remember null
        val withSecondary = when {
            showShadow && supportsShadow -> attachShadowOverlayToSeries(base, metric, matchedLoaded.shadow)
            matchedGhost != null -> attachGhostOverlayToSeries(base, matchedGhost.metric, matchedGhost.rawHistory)
            else -> base
        }
        if (!showPkMarkers) return@remember withSecondary
        val chartMarkers = pkMarkersSnap?.markers?.takeIf { it.isNotEmpty() }
            ?.let { mapPkStepMarkersToChartMarkers(it, withSecondary.points) }
            .orEmpty()
        val longitudinalOverlay = GooseLongitudinalOverlayMath.buildMetricOverlay(
            points = withSecondary.points,
            pkOverlaySnapshot = pkOverlaySnap,
            pkMarkersSnap = pkMarkersSnap,
        )
        if (chartMarkers.isEmpty() && longitudinalOverlay == null) {
            withSecondary
        } else {
            val baseLegend = withSecondary.restLegendText?.takeIf { it.isNotBlank() }
            val overlayLegend = longitudinalOverlay?.legendLabel?.takeIf { it.isNotBlank() }
            val mergedLegend = listOfNotNull(overlayLegend, baseLegend).joinToString(" · ").ifBlank { null }
            withSecondary.copy(
                datasetKey = withSecondary.datasetKey.copy(
                    windowKey = "${withSecondary.datasetKey.windowKey}:pk:${longitudinalOverlay?.compoundId.orEmpty()}",
                ),
                markers = chartMarkers,
                longitudinalOverlay = longitudinalOverlay,
                restLegendText = mergedLegend,
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = metric.title,
            subtitle = "$activeAnchor · ${metric.kicker}",
            onBack = onBack,
            instrumentMode = true,
        )

        val groupMetrics = remember(metric.group) {
            GooseMetricKey.trendsSwitcherMetrics.filter { it.group == metric.group }
        }
        val stackedActive = showStackedStages && isSleepStageMetric &&
            matchedLoaded?.sleepStageStacks?.isNotEmpty() == true
        val panelTrailing = if (stackedActive) {
            stackedStagesWindowLabel(matchedLoaded!!.sleepStageStacks, effectiveRange)
        } else {
            effectiveRange.label
        }
        val debt = matchedLoaded?.sleepDebtLedger
        val ins = matchedLoaded?.insights
        val askCoachAllowed = rememberAskCoachAllowed()

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 36.dp),
            ) {
                // Range switcher + optional SHADOW / STACKED toggles
                item(key = "range_and_switcher", contentType = "controls") {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GooseRangeChips(
                                ranges = GooseChartRange.entries,
                                selected = range,
                                onSelect = { range = it },
                                isEnabled = { metric.supportsRange(it) },
                                modifier = Modifier.weight(1f),
                            )
                            if (pkAvailable) {
                                TogglePillChip(
                                    label = "PK",
                                    active = showPkMarkers,
                                    onClick = { pkToggleOverride = !showPkMarkers },
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            if (supportsShadow) {
                                TogglePillChip(
                                    label = "SHADOW",
                                    active = showShadow,
                                    onClick = {
                                        val nextShadow = !showShadow
                                        showShadow = nextShadow
                                        if (nextShadow) ghostMetricWire = null
                                    },
                                )
                            } else if (isSleepStageMetric) {
                                TogglePillChip(
                                    label = "STACKED",
                                    active = showStackedStages,
                                    onClick = { showStackedStages = !showStackedStages },
                                )
                            }
                        }

                        if (groupMetrics.size > 1) {
                            GooseMetricSwitcherRow(
                                metrics = groupMetrics,
                                selected = metric,
                                onSelect = { next ->
                                    metric = next
                                    if (!next.supportsRange(range)) range = GooseChartRange.D30
                                },
                            )
                        }
                    }
                }

                // Hero Scrubbable Chart Panel
                item(key = "hero_chart_panel", contentType = "chart") {
                    GooseInstrumentPanel(
                        title = metric.kicker,
                        trailing = panelTrailing,
                    ) {
                        val s = displaySeries
                        when {
                            matchedLoaded == null && loading -> {
                                Text(
                                    text = "—",
                                    style = GooseType.MonoHero,
                                    modifier = Modifier.padding(vertical = 28.dp),
                                )
                            }
                            stackedActive -> {
                                val stackedBaseKey = s?.datasetKey ?: matchedLoaded!!.series.datasetKey
                                val stackWindowDays = minOf(effectiveRange.days, 30L).coerceAtLeast(1L)
                                SleepStackedStagesChart(
                                    stacks = matchedLoaded!!.sleepStageStacks,
                                    requestedRange = effectiveRange,
                                    windowStart = activeAnchor.minusDays(stackWindowDays - 1L),
                                    windowEndInclusive = activeAnchor,
                                    datasetKey = stackedBaseKey.copy(metricKey = "${stackedBaseKey.metricKey}:stacked"),
                                    onJumpToDay = onJumpToDay,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            s == null || s.points.none { it.isMeasured } -> {
                                Text(
                                    text = "NO DATA IN ${effectiveRange.label}",
                                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                                    modifier = Modifier.padding(vertical = 24.dp),
                                )
                            }
                            else -> {
                                if (ghostMetric != null) {
                                    GhostTraceDismissChip(
                                        metricShortLabel = ghostMetric.shortLabel,
                                        isLoading = matchedGhost == null,
                                        onDismiss = { ghostMetricWire = null },
                                    )
                                    Spacer(Modifier.height(6.dp))
                                }
                                GooseScrubbableChart(
                                    series = s,
                                    plotHeight = 200.dp,
                                    onJumpToDay = onJumpToDay,
                                    onZoomBucket = { bucketEnd ->
                                        activeAnchor = bucketEnd
                                        range = range.nextFinerRange()
                                    },
                                    onActiveIndexChanged = { idx ->
                                        scrubbedDayIso = idx?.let { i ->
                                            val pt = s.points.getOrNull(i)
                                            (pt?.endDay ?: pt?.day)?.toString()
                                        }
                                    },
                                    customReadoutFor = if (showPkMarkers && (pkMarkersSnap != null || s.longitudinalOverlay != null)) {
                                        { _, pt ->
                                            val baseReadout = buildDefaultReadout(s, pt)
                                            val dayIso = (pt.endDay ?: pt.day)?.toString()
                                            val withCtx = enrichMetricReadoutWithPkContext(baseReadout, dayIso, pkMarkersSnap)
                                            GooseLongitudinalOverlayMath.enrichReadoutWithDepot(
                                                base = withCtx,
                                                overlay = s.longitudinalOverlay,
                                                xFraction = pt.xFraction.toFloat(),
                                            )
                                        }
                                    } else null,
                                )
                            }
                        }
                    }
                }

                // Multi-week PK dose-step legend strip + 1-tap 30D-90D overlay bridge
                val activePkSnap = pkMarkersSnap
                if (showPkMarkers && activePkSnap != null) {
                    item(key = "pk_trends_legend_strip", contentType = "pk_legend") {
                        GooseGridRule()
                        GooseTrendsPkLegendStrip(
                            snapshot = activePkSnap,
                            selectedDayIso = scrubbedDayIso,
                            onOpenTrendsOverlay = {
                                onOpenTrendsOverlay(activePkSnap.markers.lastOrNull()?.compoundId)
                            },
                        )
                        GooseGridRule()
                    }
                }

                // W5.2 Shadow Diagnostics Drawer (strictly shadow-labeled, never competing headline)
                if (showShadow && supportsShadow && matchedLoaded != null) {
                    item(key = "shadow_diagnostics", contentType = "panel") {
                        Spacer(Modifier.height(12.dp))
                        val sh = matchedLoaded.shadow
                        GooseInstrumentPanel(
                            title = "SHADOW DIAGNOSTICS (W5.2 / W5.4)",
                            trailing = "SHADOW ONLY",
                            trailingColor = tokens.contentSecondary,
                        ) {
                            if (metric == GooseMetricKey.Hrv) {
                                val ltLatest = sh.hrvLtRmssd.lastOrNull()?.second
                                GooseInstrumentKvRow(
                                    key = "HRV L-T RMSSD",
                                    value = ltLatest?.let { String.format(Locale.US, "%.1f ms", it) } ?: "—",
                                    delta = sh.latestMaskCoverage?.let { "${(it * 100.0).roundToInt()}% MASK" },
                                )
                                GooseInstrumentKvRow(
                                    key = "ARTEFACT FRACTION",
                                    value = sh.latestArtefactFrac?.let { String.format(Locale.US, "%.1f%%", it * 100.0) } ?: "—",
                                    delta = listOfNotNull(
                                        sh.latestEctopicCount?.let { "ECT $it" },
                                        sh.latestMissedCount?.let { "MISS $it" },
                                        sh.latestExtraCount?.let { "EXT $it" },
                                    ).joinToString(" · ").ifEmpty { null },
                                )
                                val ln = sh.lnRmssd7v60ByDay[activeAnchor] ?: sh.lnRmssd7v60ByDay.values.lastOrNull()
                                if (ln != null) {
                                    val m7Ms = exp(ln.m7).roundToInt()
                                    val loMs = exp(ln.m60 - 0.5 * ln.sd60).roundToInt()
                                    val hiMs = exp(ln.m60 + 0.5 * ln.sd60).roundToInt()
                                    GooseInstrumentKvRow(
                                        key = "LN RMSSD 7D / 60D",
                                        value = "$m7Ms ms",
                                        delta = "BAND $loMs–$hiMs · Z ${GooseChargeProvenanceText.signedDecimal(ln.z, 2)}",
                                        showRule = false,
                                    )
                                }
                            } else {
                                val low5 = sh.rhrLow5.lastOrNull()?.second
                                val low30 = sh.rhrLow30.lastOrNull()?.second
                                GooseInstrumentKvRow(
                                    key = "RHR LOW-5M (DECIMAL)",
                                    value = low5?.let { String.format(Locale.US, "%.1f bpm", it) } ?: "—",
                                    delta = "LOWEST 5M WINDOW",
                                )
                                GooseInstrumentKvRow(
                                    key = "RHR LOW-30M (DECIMAL)",
                                    value = low30?.let { String.format(Locale.US, "%.1f bpm", it) } ?: "—",
                                    delta = "LOWEST 30M WINDOW",
                                    showRule = false,
                                )
                            }
                        }
                    }
                }

                // Sleep Debt ledger summary
                if (metric == GooseMetricKey.SleepDebt && debt != null) {
                    item(key = "sleep_debt_ledger", contentType = "panel") {
                        Spacer(Modifier.height(12.dp))
                        GooseInstrumentPanel(
                            title = "SLEEP DEBT LEDGER",
                            trailing = "${debt.nightCount} NIGHTS",
                        ) {
                            GooseInstrumentKvRow(key = "BALANCE", value = debt.balanceText.ifEmpty { "—" })
                            GooseInstrumentKvRow(key = "SLEEP NEED", value = debt.needText.ifEmpty { "—" }, showRule = false)
                        }
                    }
                }

                // CoreMetricDetail.insights stats & correlations
                if (ins != null && ins.n > 0) {
                    item(key = "window_stats", contentType = "panel") {
                        Spacer(Modifier.height(12.dp))
                        GooseInstrumentPanel(
                            title = "WINDOW STATISTICS",
                            trailing = "N = ${ins.n}",
                        ) {
                            GooseInstrumentKvRow(
                                key = "MEAN",
                                value = metric.formatValue(ins.mean),
                                delta = ins.delta?.let { d ->
                                    val pct = ins.pctChange?.let { p ->
                                        String.format(Locale.US, " (%+.1f%%)", p).replace('-', '−')
                                    }.orEmpty()
                                    "${metric.formatDelta(d) ?: ""}$pct".trim()
                                },
                            )
                            GooseInstrumentKvRow(
                                key = "MIN / MAX",
                                value = "${metric.formatValue(ins.min)} / ${metric.formatValue(ins.max)}",
                                showRule = false,
                            )
                        }
                    }

                    if (ins.correlations.isNotEmpty()) {
                        item(key = "cross_metric_correlations", contentType = "panel") {
                            Spacer(Modifier.height(12.dp))
                            GooseInstrumentPanel(
                                title = "CROSS-METRIC CORRELATIONS",
                                trailing = "PEARSON R",
                            ) {
                                ins.correlations.take(5).forEachIndexed { idx, corr ->
                                    val target = GooseMetricKey.fromWire(corr.key)
                                    val isGhostActive = ghostMetric == target && target != metric
                                    CorrelationDivergingRow(
                                        title = corr.title,
                                        r = corr.r,
                                        n = corr.n,
                                        isGhostActive = isGhostActive,
                                        showRule = idx < minOf(4, ins.correlations.lastIndex),
                                        onToggleGhost = {
                                            val nextGhost = toggleGhostTraceMetric(metric, ghostMetric, target)
                                            ghostMetricWire = nextGhost?.wireKey
                                            if (nextGhost != null) showShadow = false
                                        },
                                        onNavigate = {
                                            if (target != metric) onOpenMetric(target, range)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                if (onAskCoach != null && askCoachAllowed && matchedLoaded != null) {
                    item(key = "ask_coach", contentType = "action_row") {
                        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                            Spacer(Modifier.height(10.dp))
                            GooseAskCoachRow(
                                title = "Ask Coach about ${metric.shortLabel} (${effectiveRange.label})",
                                subtitle = "Window mean, min/max & baseline delta",
                                onClick = {
                                    val deltaText = ins?.delta?.let { metric.formatDelta(it) }
                                    val summary = buildMetricAskCoachSummary(
                                        metricLabel = metric.title,
                                        rangeLabel = effectiveRange.label,
                                        meanText = ins?.let { metric.formatValue(it.mean) },
                                        minText = ins?.let { metric.formatValue(it.min) },
                                        maxText = ins?.let { metric.formatValue(it.max) },
                                        deltaText = deltaText,
                                        sampleCount = ins?.n,
                                    )
                                    onAskCoach("${metric.shortLabel} · ${effectiveRange.label}", summary)
                                },
                            )
                            GooseHairlineDivider()
                        }
                    }
                }
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun TogglePillChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .goosePressable(pressedScale = 0.96f, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(if (active) tokens.surfaceElevated else tokens.surfaceInstrument)
                .border(
                    width = 0.5.dp,
                    color = if (active) tokens.contentPrimary else tokens.borderHairline,
                    shape = RoundedCornerShape(6.dp),
                )
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Text(
                text = label,
                style = GooseType.MonoLabel.copy(
                    fontSize = 10.sp,
                    color = if (active) tokens.contentPrimary else tokens.contentTertiary,
                ),
            )
        }
    }
}

internal fun correlationBarSpan(r: Double): Pair<Float, Float> {
    if (!r.isFinite()) return 0.5f to 0.5f
    val clamped = r.coerceIn(-1.0, 1.0).toFloat()
    return if (clamped >= 0f) {
        0.5f to (0.5f + clamped * 0.5f)
    } else {
        (0.5f + clamped * 0.5f) to 0.5f
    }
}

@Composable
private fun GhostTraceDismissChip(
    metricShortLabel: String,
    isLoading: Boolean,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val chipText = if (isLoading) "vs $metricShortLabel … ×" else "vs $metricShortLabel ×"
    Row(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceElevated)
            .border(0.5.dp, tokens.contentPrimary.copy(alpha = 0.55f), GooseShapes.Control)
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onDismiss)
            .semantics { contentDescription = "Clear $metricShortLabel overlay" }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(tokens.contentPrimary),
        )
        Text(
            text = chipText,
            style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
            maxLines = 1,
        )
    }
}

@Composable
private fun CorrelationDivergingRow(
    title: String,
    r: Double,
    n: Int,
    isGhostActive: Boolean,
    showRule: Boolean,
    onToggleGhost: () -> Unit,
    onNavigate: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val rText = remember(r) { String.format(Locale.US, "r = %+.2f", r).replace('-', '−') }
    val (barStart, barEnd) = remember(r) { correlationBarSpan(r) }
    val barColor = if (r >= 0.0) tokens.signalStrain else tokens.signalWarning
    val trackSubtle = tokens.trackSubtle
    val contentTertiary = tokens.contentTertiary
    val borderHairline = tokens.borderHairline
    val barModifier = remember(barStart, barEnd, barColor, trackSubtle, contentTertiary) {
        Modifier.drawWithCache {
            val trackH = 3.dp.toPx()
            val midY = size.height / 2f
            val corner = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
            val x1 = barStart * size.width
            val x2 = barEnd * size.width
            val hasSpan = x2 > x1
            val barWidth = (x2 - x1).coerceAtLeast(1.5.dp.toPx())
            val centerX = size.width / 2f
            val tickInset = 1.dp.toPx()
            val tickStroke = 1.dp.toPx()
            onDrawBehind {
                drawRoundRect(
                    color = trackSubtle,
                    topLeft = Offset(0f, midY - trackH / 2f),
                    size = Size(size.width, trackH),
                    cornerRadius = corner,
                )
                if (hasSpan) {
                    drawRoundRect(
                        color = barColor,
                        topLeft = Offset(x1, midY - trackH / 2f),
                        size = Size(barWidth, trackH),
                        cornerRadius = corner,
                    )
                }
                drawLine(
                    color = contentTertiary,
                    start = Offset(centerX, tickInset),
                    end = Offset(centerX, size.height - tickInset),
                    strokeWidth = tickStroke,
                )
            }
        }
    }
    val ruleModifier = remember(borderHairline) {
        Modifier.drawWithCache {
            val stroke = 0.5.dp.toPx()
            val dash = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
            onDrawBehind {
                drawLine(
                    color = borderHairline,
                    start = Offset(0f, 0.5f),
                    end = Offset(size.width, 0.5f),
                    strokeWidth = stroke,
                    pathEffect = dash,
                )
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .goosePressable(pressedScale = 0.985f, role = Role.Button, onClick = onToggleGhost)
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isGhostActive) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(tokens.contentPrimary),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = title.uppercase(Locale.US),
                    style = GooseType.MonoCaption.copy(
                        color = if (isGhostActive) tokens.contentPrimary else tokens.contentSecondary,
                    ),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .width(52.dp)
                        .height(12.dp)
                        .then(barModifier),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = rText,
                    style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.widthIn(min = 60.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "n=$n",
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.widthIn(min = 28.dp),
                )
            }
            Box(
                modifier = Modifier
                    .size(width = 36.dp, height = 48.dp)
                    .goosePressable(pressedScale = 0.92f, role = Role.Button, onClick = onNavigate)
                    .semantics { contentDescription = "Open $title" },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "›",
                    style = GooseType.MonoValue.copy(color = tokens.contentSecondary),
                )
            }
        }
        if (showRule) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .then(ruleModifier),
            )
        }
    }
}

private val stackHudDateFmt = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.US)
private val stackTickDateFmt = DateTimeFormatter.ofPattern("d MMM", Locale.US)

internal fun stackedStagesMaxMinutes(
    stacks: List<GooseMetricSeriesLoader.SleepStageDayStack>,
): Double {
    val peak = stacks.maxOfOrNull { it.deepMin + it.remMin + it.lightMin } ?: 480.0
    return maxOf(480.0, peak * 1.08)
}

internal data class StackedStageCalendarSlot(
    val day: LocalDate,
    val stack: GooseMetricSeriesLoader.SleepStageDayStack?,
    val startFraction: Double,
    val endFraction: Double,
    val centerFraction: Double,
)

internal fun buildStackedStageCalendarAxis(
    stacks: List<GooseMetricSeriesLoader.SleepStageDayStack>,
    windowStart: LocalDate? = null,
    windowEndInclusive: LocalDate? = null,
): List<StackedStageCalendarSlot> {
    val sorted = stacks.sortedBy { it.day }
    val byDay = sorted.associateBy { it.day }
    val hasExplicitWindow = windowStart != null && windowEndInclusive != null && !windowEndInclusive.isBefore(windowStart)
    val firstDay: LocalDate
    val lastDay: LocalDate
    if (hasExplicitWindow) {
        firstDay = if (sorted.isEmpty()) windowStart!! else minOf(windowStart!!, sorted.first().day)
        lastDay = if (sorted.isEmpty()) windowEndInclusive!! else maxOf(windowEndInclusive!!, sorted.last().day)
    } else {
        if (sorted.isEmpty()) return emptyList()
        firstDay = sorted.first().day
        lastDay = sorted.last().day
    }
    val calendarDays = (ChronoUnit.DAYS.between(firstDay, lastDay).toInt() + 1).coerceAtLeast(1)
    return (0 until calendarDays).map { offset ->
        val day = firstDay.plusDays(offset.toLong())
        StackedStageCalendarSlot(
            day = day,
            stack = byDay[day],
            startFraction = offset.toDouble() / calendarDays.toDouble(),
            endFraction = (offset + 1).toDouble() / calendarDays.toDouble(),
            centerFraction = (offset.toDouble() + 0.5) / calendarDays.toDouble(),
        )
    }
}

internal fun buildStackedStageXTicks(
    slots: List<StackedStageCalendarSlot>,
): List<PositionedXTick> {
    val n = slots.size
    if (n == 0) return emptyList()
    val indices = when {
        n == 1 -> listOf(0)
        n == 2 -> listOf(0, 1)
        else -> listOf(0, n / 2, n - 1)
    }
    return indices.distinct().map { idx ->
        val slot = slots[idx]
        PositionedXTick(
            fraction = slot.centerFraction,
            label = slot.day.format(stackTickDateFmt).uppercase(Locale.US),
        )
    }
}

internal fun stackedStagesWindowLabel(
    stacks: List<GooseMetricSeriesLoader.SleepStageDayStack>,
    requestedRange: GooseChartRange,
): String {
    val count = stacks.size
    val capped = requestedRange.days > 30L
    if (count == 0) return if (capped) "0 NIGHTS · 30D CAP" else "0 NIGHTS"
    if (count == 1) return if (capped) "1 SCORED NIGHT · 30D CAP" else "1 SCORED NIGHT"
    val sorted = stacks.sortedBy { it.day }
    val spanDays = (ChronoUnit.DAYS.between(sorted.first().day, sorted.last().day) + 1L).coerceAtLeast(1L)
    return when {
        capped && spanDays > count.toLong() -> "$count NIGHTS · ${spanDays}D / 30D CAP"
        capped -> "$count NIGHTS · 30D CAP"
        spanDays > count.toLong() -> "$count NIGHTS · ${spanDays}D SPAN"
        else -> "$count NIGHTS"
    }
}

internal fun formatStackedStageReadout(
    stack: GooseMetricSeriesLoader.SleepStageDayStack,
): ScrubReadout = formatStackedStageSlotReadout(stack.day, stack)

internal fun formatStackedStageSlotReadout(
    day: LocalDate,
    stack: GooseMetricSeriesLoader.SleepStageDayStack?,
): ScrubReadout {
    val hasAnyKnown = stack != null && (stack.deepKnown || stack.remKnown || stack.lightKnown)
    val totalMin = stack?.let {
        (if (it.deepKnown) it.deepMin else 0.0) +
            (if (it.remKnown) it.remMin else 0.0) +
            (if (it.lightKnown) it.lightMin else 0.0)
    } ?: 0.0
    if (!hasAnyKnown || !totalMin.isFinite()) {
        return ScrubReadout(
            primaryLabel = day.format(stackHudDateFmt).uppercase(Locale.US),
            contextLabel = "NO STAGE DATA",
            valueText = "—",
            deltaOrTag = "UNSCORED",
            isGapOrMissing = true,
            actionLabel = "OPEN DAY ›",
            actionDay = day,
        )
    }
    val nonNullStack = stack!!
    val totalStr = GooseLogic.formatDurationMinutes(totalMin)
    val deepStr = if (nonNullStack.deepKnown) GooseLogic.formatDurationMinutes(nonNullStack.deepMin) else "—"
    val remStr = if (nonNullStack.remKnown) GooseLogic.formatDurationMinutes(nonNullStack.remMin) else "—"
    val lightStr = if (nonNullStack.lightKnown) GooseLogic.formatDurationMinutes(nonNullStack.lightMin) else "—"
    val isPartial = !(nonNullStack.deepKnown && nonNullStack.remKnown && nonNullStack.lightKnown)
    return ScrubReadout(
        primaryLabel = day.format(stackHudDateFmt).uppercase(Locale.US),
        contextLabel = "DEEP $deepStr · REM $remStr · LIGHT $lightStr",
        valueText = totalStr,
        deltaOrTag = if (isPartial) "PARTIAL" else "TOTAL",
        isGapOrMissing = false,
        actionLabel = "OPEN DAY ›",
        actionDay = day,
    )
}

@Composable
private fun SleepStackedStagesChart(
    stacks: List<GooseMetricSeriesLoader.SleepStageDayStack>,
    requestedRange: GooseChartRange,
    windowStart: LocalDate? = null,
    windowEndInclusive: LocalDate? = null,
    datasetKey: DatasetKey,
    onJumpToDay: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val scrubHolder = rememberGooseScrubState(datasetKey)

    val calendarSlots = remember(stacks, windowStart, windowEndInclusive) {
        buildStackedStageCalendarAxis(stacks, windowStart, windowEndInclusive)
    }
    val preparedPoints = remember(datasetKey, calendarSlots) {
        calendarSlots.map { slot ->
            val hasAnyKnown = slot.stack != null && (slot.stack.deepKnown || slot.stack.remKnown || slot.stack.lightKnown)
            val total = if (hasAnyKnown) {
                val s = slot.stack!!
                ((if (s.deepKnown) s.deepMin else 0.0) +
                    (if (s.remKnown) s.remMin else 0.0) +
                    (if (s.lightKnown) s.lightMin else 0.0)).takeIf { it.isFinite() }
            } else {
                null
            }
            ChartPoint(
                xKey = slot.day.toString(),
                xFraction = slot.centerFraction,
                day = slot.day,
                value = total,
                startFraction = slot.startFraction,
                endFraction = slot.endFraction,
                quality = if (total != null) PointQuality.SCORED else PointQuality.GAP,
            )
        }
    }
    val prepared = remember(datasetKey, preparedPoints) { PreparedPointListChart(preparedPoints) }

    val rightGutterDp = 28.dp
    val rightGutterPx = with(density) { rightGutterDp.toPx() }
    var totalWidthPx by remember { mutableStateOf(0f) }
    val plotX = remember(totalWidthPx, rightGutterPx) {
        val right = (totalWidthPx - rightGutterPx).coerceAtLeast(1f)
        if (totalWidthPx > rightGutterPx) PlotX(0.0, right.toDouble()) else PlotX(0.0, 0.0)
    }

    val activeIdx = (scrubHolder.state.activeHit as? ChartHit.DayCell)?.canonicalIndex
        ?.takeIf { it in calendarSlots.indices }
    val activeSlot = activeIdx?.let { calendarSlots[it] }
    val activeReadout = remember(activeSlot) {
        activeSlot?.let { formatStackedStageSlotReadout(it.day, it.stack) }
    }

    val maxTotal = remember(stacks) { stackedStagesMaxMinutes(stacks) }
    val dateTicks = remember(calendarSlots) { buildStackedStageXTicks(calendarSlots) }
    val windowLabel = remember(stacks, requestedRange) { stackedStagesWindowLabel(stacks, requestedRange) }
    val avgTotalMin = remember(stacks) {
        stacks.filter { it.deepKnown || it.remKnown || it.lightKnown }
            .map {
                (if (it.deepKnown) it.deepMin else 0.0) +
                    (if (it.remKnown) it.remMin else 0.0) +
                    (if (it.lightKnown) it.lightMin else 0.0)
            }
            .filter { it.isFinite() }
            .takeIf { it.isNotEmpty() }
            ?.average()
    }
    val guideLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(fontSize = 9.sp, color = tokens.contentTertiary)
    }
    val xLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary)
    }
    val hourGuides = remember { listOf(240.0 to "4h", 360.0 to "6h", 480.0 to "8h") }

    // Memoize static drawWithCache modifiers keyed strictly on static inputs (never activeIdx)
    val staticChromeModifier = remember(maxTotal, rightGutterPx, hourGuides, guideLabelStyle, textMeasurer, tokens) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val plotW = (size.width - rightGutterPx).coerceAtLeast(24f)
                val topPad = 8.dp.toPx()
                val botPad = 2.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                val baselineY = topPad + plotH
                val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                val guideDraws = hourGuides.map { (mins, label) ->
                    val frac = (mins / maxTotal).toFloat().coerceIn(0f, 1f)
                    val gy = baselineY - frac * plotH
                    val measured = textMeasurer.measure(label, style = guideLabelStyle)
                    Triple(gy, measured, (gy - measured.size.height / 2f).coerceIn(0f, (size.height - measured.size.height).coerceAtLeast(0f)))
                }
                val labelX = plotW + 6.dp.toPx()
                onDrawBehind {
                    guideDraws.forEach { (gy, measured, labelY) ->
                        drawLine(
                            color = tokens.borderHairline,
                            start = Offset(0f, gy),
                            end = Offset(plotW, gy),
                            strokeWidth = 0.5.dp.toPx(),
                            pathEffect = dash,
                        )
                        drawText(measured, topLeft = Offset(labelX, labelY))
                    }
                    drawLine(tokens.borderHairline, Offset(0f, baselineY), Offset(plotW, baselineY), 0.5.dp.toPx())
                }
            }
    }
    val dateTicksModifier = remember(dateTicks, rightGutterPx, xLabelStyle, textMeasurer) {
        Modifier
            .fillMaxWidth()
            .height(16.dp)
            .drawWithCache {
                val plotW = (size.width - rightGutterPx).coerceAtLeast(24f)
                val tickDraws = dateTicks.map { tick ->
                    val m = textMeasurer.measure(tick.label, style = xLabelStyle)
                    val rawX = (tick.fraction.toFloat() * plotW) - m.size.width / 2f
                    val clamped = rawX.coerceIn(0f, (plotW - m.size.width).coerceAtLeast(0f))
                    m to clamped
                }
                onDrawBehind {
                    tickDraws.forEach { (measured, x) ->
                        drawText(measured, topLeft = Offset(x, 0f))
                    }
                }
            }
    }

    Column(modifier = modifier) {
        GooseChartHudHeader(
            kicker = "SLEEP STAGES",
            kickerColor = tokens.signalSleep,
            title = "Deep · REM · Light",
            restValue = GooseLogic.formatDurationMinutes(avgTotalMin),
            restTag = "AVG",
            restLegend = windowLabel,
            activeReadout = activeReadout,
            isPinned = scrubHolder.state.isPinned,
            supportsNudge = true,
            onNudgePrev = {
                scrubHolder.dispatch(ScrubEvent.SelectPrevious(datasetKey), prepared, plotX, 8.0)
            },
            onNudgeNext = {
                scrubHolder.dispatch(ScrubEvent.SelectNext(datasetKey), prepared, plotX, 8.0)
            },
            onClearPin = { scrubHolder.dismiss() },
            onActionClick = {
                activeSlot?.let { onJumpToDay(it.day) }
            },
        )
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(192.dp)
                .onSizeChanged { totalWidthPx = it.width.toFloat() }
                .gooseScrubGesture(
                    datasetKey = datasetKey,
                    scrubHolder = scrubHolder,
                    prepared = prepared,
                    plotXProvider = { plotX },
                    preservePinOnDragRelease = true,
                ),
        ) {
            // Static layer: memoized Modifier identity preserves drawWithCache across every scrub frame
            Spacer(modifier = staticChromeModifier)
            // Interactive bar + crosshair overlay: zero PathEffect or text measurement allocations per scrub frame
            Spacer(
                modifier = Modifier
                    .fillMaxSize()
                    .drawBehind {
                        val plotW = (size.width - rightGutterPx).coerceAtLeast(24f)
                        val topPad = 8.dp.toPx()
                        val botPad = 2.dp.toPx()
                        val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                        val baselineY = topPad + plotH
                        val n = calendarSlots.size.coerceAtLeast(1)
                        val slotW = plotW / n.toFloat()
                        val barW = (slotW * 0.56f).coerceIn(3.dp.toPx(), 12.dp.toPx())

                        calendarSlots.forEachIndexed { idx, slot ->
                            val cx = (slot.centerFraction.toFloat()) * plotW
                            if (activeIdx == idx) {
                                val sx = floor(cx) + 0.5f
                                drawLine(tokens.chartCrosshair, Offset(sx, topPad), Offset(sx, baselineY), 1.dp.toPx())
                            }
                            val s = slot.stack ?: return@forEachIndexed
                            val deepMin = if (s.deepKnown) s.deepMin else 0.0
                            val remMin = if (s.remKnown) s.remMin else 0.0
                            val lightMin = if (s.lightKnown) s.lightMin else 0.0
                            val total = deepMin + remMin + lightMin
                            if (!total.isFinite() || total <= 0.0) return@forEachIndexed
                            val left = cx - barW / 2f
                            val barAlpha = if (activeIdx == null || activeIdx == idx) 1f else 0.42f
                            val deepH = ((deepMin / maxTotal).toFloat() * plotH).coerceAtLeast(0f)
                            val remH = ((remMin / maxTotal).toFloat() * plotH).coerceAtLeast(0f)
                            val lightH = ((lightMin / maxTotal).toFloat() * plotH).coerceAtLeast(0f)
                            var y = baselineY
                            if (deepH > 0f) {
                                y -= deepH
                                drawRect(tokens.stageDeep.copy(alpha = barAlpha), Offset(left, y), Size(barW, deepH))
                            }
                            if (remH > 0f) {
                                y -= remH
                                drawRect(tokens.stageRem.copy(alpha = barAlpha), Offset(left, y), Size(barW, remH))
                            }
                            if (lightH > 0f) {
                                y -= lightH
                                drawRect(tokens.stageLight.copy(alpha = barAlpha), Offset(left, y), Size(barW, lightH))
                            }
                        }
                    },
            )
        }
        Spacer(Modifier.height(4.dp))
        // Start / mid / end date ticks aligned to plot width (memoized Modifier identity)
        Spacer(modifier = dateTicksModifier)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            StageSwatch("DEEP", tokens.stageDeep)
            StageSwatch("REM", tokens.stageRem)
            StageSwatch("LIGHT", tokens.stageLight)
        }
    }
}

@Composable
private fun StageSwatch(label: String, color: androidx.compose.ui.graphics.Color) {
    val tokens = GooseTheme.tokens
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = Modifier.size(7.dp).clip(RoundedCornerShape(1.5.dp)).background(color))
        Text(label, style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentSecondary))
    }
}
