package com.noop.ui.goose

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.lifecycle.viewmodel.compose.viewModel as screenViewModel
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.core.CoreReaderState
import com.noop.ui.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

/**
 * Layer B Journal Impact Deep Dive (`2.8`).
 *
 * - Reuses [JournalImpactEngine.extractObservations] so displayed dots match `nYes`, `nNo`, and `effectDelta`.
 * - Two views when ranked: `DISTRIBUTION` (ON vs OFF horizontal dot strip + median/IQR) and `TIMELINE` (calendar-day axis, filled ON / hollow OFF dots, `OPEN DAY ›`).
 * - Building state (`min(nYes, nNo) < 10`) locks to raw-observation TIMELINE/counts ONLY — zero group distribution estimates, zero residual effect readouts, zero CI.
 * - Strictly factual language: deltas, intervals, and counts only — zero causal/preachy verbs.
 */

internal data class JournalDisclosurePolicy(
    val isRanked: Boolean,
    val allowDistribution: Boolean,
    val showResidualReadout: Boolean,
    val effectiveView: JournalCohortView,
) {
    companion object {
        fun resolve(
            row: JournalImpactRow?,
            obsSet: JournalImpactEngine.ObservationSet,
            requestedView: JournalCohortView,
        ): JournalDisclosurePolicy {
            val minGroup = minOf(obsSet.nYes, obsSet.nNo)
            val ranked = row?.status == JournalImpactStatus.Ranked &&
                row.effectDelta != null &&
                minGroup >= JournalImpactEngine.MIN_GROUP_SIZE
            return if (ranked) {
                JournalDisclosurePolicy(
                    isRanked = true,
                    allowDistribution = true,
                    showResidualReadout = true,
                    effectiveView = requestedView,
                )
            } else {
                JournalDisclosurePolicy(
                    isRanked = false,
                    allowDistribution = false,
                    showResidualReadout = false,
                    effectiveView = JournalCohortView.TIMELINE,
                )
            }
        }
    }
}

/**
 * Pure calendar-day geometry for Journal Timeline (`P2 #11`):
 * positions observations strictly by calendar date over an explicit [DayWindow], preserves
 * absent days as [ValueState.Missing] in hit-testing, and breaks line paths across any gap.
 */
internal data class JournalTimelineGeometry(
    val window: DayWindow,
    val observations: List<JournalImpactEngine.ObservationPoint>,
    val observationByDayIndex: Map<Int, JournalImpactEngine.ObservationPoint>,
    val contiguousDayIndexSegments: List<List<Int>>,
) : PreparedChart {
    override val canonicalCount: Int
        get() = window.dayCount

    fun dayForIndex(index: Int): LocalDate = window.start.plusDays(index.toLong())

    fun xFractionForDayIndex(index: Int): Double {
        val n = window.dayCount.coerceAtLeast(1).toDouble()
        return ((index.toDouble() + 0.5) / n).coerceIn(0.0, 1.0)
    }

    override fun hitAtX(plot: PlotX, x: Double): ChartHit {
        val u = plot.uForX(x) ?: return ChartHit.OutsidePlot
        val n = window.dayCount
        if (n <= 0) return ChartHit.OutsidePlot
        val idx = floor(u * n.toDouble()).toInt().coerceIn(0, n - 1)
        return hitAtCanonicalIndex(idx) ?: ChartHit.OutsidePlot
    }

    override fun hitAtCanonicalIndex(index: Int): ChartHit? {
        if (index < 0 || index >= window.dayCount) return null
        val day = dayForIndex(index)
        val obs = observationByDayIndex[index]
        val state = if (obs != null && obs.rawValue.isFinite()) {
            ValueState.Measured(obs.rawValue)
        } else {
            ValueState.Missing
        }
        return ChartHit.DayCell(day = day, canonicalIndex = index, state = state)
    }

    companion object {
        fun build(rawObservations: List<JournalImpactEngine.ObservationPoint>): JournalTimelineGeometry? {
            val sorted = rawObservations
                .filter { it.rawValue.isFinite() }
                .sortedBy { it.outcomeDate }
            if (sorted.isEmpty()) return null
            val start = sorted.first().outcomeDate
            val endExcl = sorted.last().outcomeDate.plusDays(1)
            val window = DayWindow(start, endExcl)
            val byIdx = LinkedHashMap<Int, JournalImpactEngine.ObservationPoint>(sorted.size)
            for (o in sorted) {
                val idx = ChronoUnit.DAYS.between(start, o.outcomeDate).toInt()
                byIdx[idx] = o
            }
            val segments = ArrayList<MutableList<Int>>()
            var cur: MutableList<Int>? = null
            val sortedIndices = byIdx.keys.sorted()
            for (idx in sortedIndices) {
                val existing = cur
                if (existing == null) {
                    cur = mutableListOf(idx)
                } else if (idx == existing.last() + 1) {
                    existing.add(idx)
                } else {
                    segments.add(existing)
                    cur = mutableListOf(idx)
                }
            }
            cur?.let { segments.add(it) }
            return JournalTimelineGeometry(
                window = window,
                observations = sorted,
                observationByDayIndex = byIdx,
                contiguousDayIndexSegments = segments,
            )
        }
    }
}

private data class JournalDetailLoaded(
    val key: DatasetKey,
    val row: JournalImpactRow?,
    val obsSet: JournalImpactEngine.ObservationSet,
    val metricKey: GooseMetricKey,
)

private val journalShortDateFmt = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)

@Composable
fun GooseJournalImpactDetailScreen(
    selectionId: String?,
    canonical: String,
    outcome: String,
    anchorDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
    initialViewMode: JournalCohortView = JournalCohortView.DISTRIBUTION,
    onViewModeChanged: (JournalCohortView) -> Unit = {},
    onAskCoach: ((title: String, summary: String) -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val strap by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()
    val liveRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val current = rememberJournalImpactRevision(anchorDate, strap, liveRevision)
    val selection = screenViewModel<JournalImpactSelection>()
    val evidence = current?.let { selection.evidence(selectionId, it) }
    var viewMode by remember(canonical, outcome, initialViewMode) { mutableStateOf(initialViewMode) }
    var loaded by remember(evidence) { mutableStateOf<JournalDetailLoaded?>(null) }
    LaunchedEffect(evidence) {
        val selected = evidence ?: return@LaunchedEffect
        loaded = withContext(Dispatchers.Default) {
            val key = selected.evaluation.key
            JournalDetailLoaded(
                key = DatasetKey(key.scope.cacheToken(), "$canonical:$outcome", key.anchor.toString(), key.zone.id, key.revision),
                row = selected.row,
                obsSet = selected.evaluation.inputs.observations(selected.row, canonical, outcome),
                metricKey = GooseMetricKey.fromOutcomeName(outcome),
            )
        }
    }
    val data = loaded
    val row = data?.row
    val disclosure = data?.let { JournalDisclosurePolicy.resolve(it.row, it.obsSet, viewMode) }
    val isRanked = disclosure?.isRanked == true
    val effectiveViewMode = disclosure?.effectiveView ?: JournalCohortView.TIMELINE
    val displayTitle = row?.displayName ?: data?.obsSet?.displayName ?: canonical

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = displayTitle,
            subtitle = "${outcome.uppercase(Locale.US)} · ${JournalImpactUiReducer.lagLabel(row?.lagDays ?: 1).uppercase(Locale.US)}",
            onBack = onBack,
            instrumentMode = true,
        )

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                if (evidence == null) {
                    GooseEmptyState(title = "Reopen this cohort", reason = "Choose the impact again for the current journal.",
                        actionLabel = "BACK", onAction = onBack)
                } else if (data == null) {
                    GooseInstrumentPanel(title = "COHORT SUMMARY") {
                        Text("—", style = GooseType.MonoHero, modifier = Modifier.padding(vertical = 16.dp))
                    }
                } else {
                    val obs = data.obsSet
                    val minGroup = minOf(obs.nYes, obs.nNo)
                    val ciTag = when {
                        !isRanked -> "$minGroup / 10 PER GROUP"
                        row?.excludesZero == true -> "CI EXCLUDES 0"
                        else -> "CI SPANS 0"
                    }

                    // Header HUD (rest summary — zero effect numbers in building state!)
                    GooseInstrumentPanel(
                        title = "${displayTitle.uppercase(Locale.US)} → ${outcome.uppercase(Locale.US)}",
                        trailing = ciTag,
                        trailingColor = when {
                            !isRanked -> tokens.contentSecondary
                            row?.excludesZero == true -> tokens.contentPrimary
                            else -> tokens.contentTertiary
                        },
                    ) {
                        if (isRanked && row != null) {
                            JournalImpactUiReducer.correction(row)?.let {
                                Text(it, style = GooseType.MonoCaption.copy(color = tokens.contentPrimary))
                            }
                            JournalImpactUiReducer.balanceBadge(row)?.let {
                                Text(it, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary))
                            }
                            for (measure in row.balance.measures) {
                                val smd = measure.smd?.let { String.format(Locale.US, "%+.2f", it) } ?: "unavailable"
                                Text(
                                    "${measure.covariate.label} · SMD $smd · ${measure.yesCovered}/${row.nYes} Yes, " +
                                        "${measure.noCovered}/${row.nNo} No",
                                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                                )
                            }
                            Text("Pre-exposure stress unavailable · date-only entries", style = GooseType.MonoCaption)
                            val deltaStr = String.format(Locale.US, "%+.1f", row.effectDelta).replace('-', '−')
                            val ciStr = if (row.ciLow != null && row.ciHigh != null) {
                                String.format(Locale.US, "95%% CI %+.1f … %+.1f", row.ciLow, row.ciHigh).replace('-', '−')
                            } else "—"
                            Text(
                                text = deltaStr,
                                style = GooseType.MonoHero.copy(
                                    color = if (!row.excludesZero) tokens.contentSecondary
                                    else if (JournalImpactUiReducer.isPositiveFavorable(outcome, row.effectDelta!!)) tokens.signalRecoveryHigh
                                    else tokens.signalRecoveryLow,
                                ),
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(ciStr, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary))
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "N ${obs.nYes} ON · ${obs.nNo} OFF",
                                style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                            )
                        } else {
                            Text(
                                text = "$minGroup / 10 PER GROUP",
                                style = GooseType.MonoMetric.copy(color = tokens.contentPrimary),
                            )
                            Spacer(Modifier.height(6.dp))
                            GooseMicroTickBar(
                                fraction = (minGroup.toFloat() / 10f).coerceIn(0f, 1f),
                                accent = tokens.contentSecondary,
                                segments = 10,
                                height = 10.dp,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "N ${obs.nYes} ON · ${obs.nNo} OFF",
                                style = GooseType.MonoLabel.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // DISTRIBUTION | TIMELINE tabs (Building locks strictly to raw-observation TIMELINE, `P2 #10`)
                    if (disclosure?.allowDistribution == true) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            JournalViewTab("DISTRIBUTION", effectiveViewMode == JournalCohortView.DISTRIBUTION) {
                                viewMode = JournalCohortView.DISTRIBUTION
                                onViewModeChanged(JournalCohortView.DISTRIBUTION)
                            }
                            JournalViewTab("TIMELINE", effectiveViewMode == JournalCohortView.TIMELINE) {
                                viewMode = JournalCohortView.TIMELINE
                                onViewModeChanged(JournalCohortView.TIMELINE)
                            }
                        }
                    }

                    GooseInstrumentPanel(
                        title = if (effectiveViewMode == JournalCohortView.DISTRIBUTION) "ON VS OFF DISTRIBUTION" else "OBSERVED TIMELINE",
                        trailing = "${obs.observations.size} OBS",
                    ) {
                        if (obs.observations.isEmpty()) {
                            Text("NO ELIGIBLE OBSERVATIONS", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary))
                        } else if (effectiveViewMode == JournalCohortView.DISTRIBUTION && disclosure?.allowDistribution == true) {
                            JournalDistributionStripChart(
                                data = data,
                                onJumpToDay = onJumpToDay,
                            )
                        } else {
                            JournalTimelineChart(
                                data = data,
                                showResidualReadout = disclosure?.showResidualReadout == true,
                                onJumpToDay = onJumpToDay,
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    val askCoachAllowed = rememberAskCoachAllowed()
                    if (onAskCoach != null && askCoachAllowed && isRanked && row != null && row.effectDelta != null) {
                        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                            Spacer(Modifier.height(8.dp))
                            GooseAskCoachRow(
                                title = "Ask Coach about $displayTitle → $outcome",
                                subtitle = "Observational delta, 95% CI & covariate balance",
                                onClick = {
                                    val summary = buildJournalImpactAskCoachSummary(
                                        displayTitle = displayTitle,
                                        outcome = outcome,
                                        effectDelta = row.effectDelta!!,
                                        ciLow = row.ciLow,
                                        ciHigh = row.ciHigh,
                                        nYes = obs.nYes,
                                        nNo = obs.nNo,
                                        lagDays = obs.lagDays,
                                        fdrSignificant = row.fdrSignificant,
                                        balanceSummary = JournalImpactUiReducer.balanceBadge(row),
                                    )
                                    onAskCoach("$displayTitle → $outcome", summary)
                                },
                            )
                            GooseHairlineDivider()
                        }
                    }

                    // Facts footer row
                    GooseInstrumentPanel(title = "ELIGIBILITY & DESIGN") {
                        GooseInstrumentKvRow(
                            key = "FEVER DAYS EXCLUDED",
                            value = "${obs.feverExcludedDates.size}",
                        )
                        GooseInstrumentKvRow(
                            key = "LAG",
                            value = "+${obs.lagDays}D",
                            delta = JournalImpactUiReducer.lagLabel(obs.lagDays).uppercase(Locale.US),
                        )
                        GooseInstrumentKvRow(
                            key = "DETRENDING",
                            value = "30D TRAILING MEDIAN",
                            showRule = false,
                        )
                    }
                }
                Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun JournalViewTab(label: String, active: Boolean, onClick: () -> Unit) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .sizeIn(minWidth = 84.dp, minHeight = 48.dp)
            .semantics { selected = active }
            .goosePressable(pressedScale = 0.96f, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = label,
                style = GooseType.MonoLabel.copy(
                    fontSize = 11.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (active) tokens.contentPrimary else tokens.contentTertiary,
                ),
            )
            Spacer(Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .width(36.dp)
                    .height(1.dp)
                    .background(if (active) tokens.contentPrimary else Color.Transparent),
            )
        }
    }
}

internal data class QuartileStats(
    val q25: Double,
    val median: Double,
    val q75: Double,
)

internal fun computeQuartileStats(values: List<Double>): QuartileStats? {
    val sorted = values.filter { it.isFinite() }.sorted()
    if (sorted.isEmpty()) return null
    fun quantile(p: Double): Double {
        if (sorted.size == 1) return sorted[0]
        val pos = p * (sorted.size - 1)
        val lo = floor(pos).toInt().coerceIn(0, sorted.lastIndex)
        val hi = (lo + 1).coerceAtMost(sorted.lastIndex)
        val weight = pos - lo
        return sorted[lo] * (1.0 - weight) + sorted[hi] * weight
    }
    return QuartileStats(
        q25 = quantile(0.25),
        median = quantile(0.50),
        q75 = quantile(0.75),
    )
}

private fun formatSignedResidual(v: Double): String =
    String.format(Locale.US, "%+.1f", v).replace('-', '−')

@Composable
private fun JournalOnOffLegendSwatches(
    showIqrCue: Boolean = false,
) {
    val tokens = GooseTheme.tokens
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(tokens.contentPrimary),
            )
            Text(
                text = "ON",
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentSecondary),
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(tokens.surfaceInstrument)
                    .border(1.25.dp, tokens.contentSecondary, CircleShape),
            )
            Text(
                text = "OFF",
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentSecondary),
            )
        }
        if (showIqrCue) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(10.dp)
                        .height(2.dp)
                        .background(tokens.contentSecondary.copy(alpha = 0.75f)),
                )
                Text(
                    text = "IQR",
                    style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                )
            }
        }
    }
}

@Composable
private fun JournalDistributionStripChart(
    data: JournalDetailLoaded,
    onJumpToDay: (LocalDate) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val obsList = remember(data.obsSet.observations) {
        data.obsSet.observations.sortedBy { it.residualValue }
    }
    val domain = remember(obsList) {
        GooseChartMath.yDomain(obsList.map { it.residualValue }, DomainPolicy(minPadding = 1.0, paddingFraction = 0.12))
            ?: YAxisDomain(-1.0, 1.0)
    }
    val distKey = remember(data.key) { data.key.copy(metricKey = "${data.key.metricKey}:dist") }
    val scrubHolder = rememberGooseScrubState(distKey)

    val prepared = remember(distKey, obsList, domain) {
        object : PreparedChart {
            override val canonicalCount: Int = obsList.size
            override fun hitAtX(plot: PlotX, x: Double): ChartHit {
                val u = plot.uForX(x) ?: return ChartHit.OutsidePlot
                if (obsList.isEmpty()) return ChartHit.OutsidePlot
                val targetVal = domain.low + u * domain.span
                var bestIdx = 0
                var bestDist = Double.POSITIVE_INFINITY
                for (i in obsList.indices) {
                    val d = abs(obsList[i].residualValue - targetVal)
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = i
                    }
                }
                return hitAtCanonicalIndex(bestIdx) ?: ChartHit.OutsidePlot
            }

            override fun hitAtCanonicalIndex(index: Int): ChartHit? {
                val o = obsList.getOrNull(index) ?: return null
                return ChartHit.DayCell(o.outcomeDate, index, ValueState.Measured(o.residualValue))
            }
        }
    }

    BackHandler(enabled = scrubHolder.state.isPinned) { scrubHolder.dismiss() }

    val activeIdx = (scrubHolder.state.activeHit as? ChartHit.DayCell)?.canonicalIndex
    val activeObs = activeIdx?.let { obsList.getOrNull(it) }
    val readout = activeObs?.let { o ->
        val resStr = formatSignedResidual(o.residualValue)
        ScrubReadout(
            primaryLabel = o.outcomeDate.format(journalShortDateFmt).uppercase(Locale.US),
            contextLabel = "${if (o.answeredYes) "ON" else "OFF"} · RAW ${data.metricKey.formatValue(o.rawValue)}",
            valueText = resStr,
            deltaOrTag = "VS DETRENDED",
            actionLabel = "OPEN DAY ›",
            actionDay = o.outcomeDate,
        )
    }

    var widthPx by remember { mutableStateOf(0f) }
    val plotX = remember(widthPx) { if (widthPx > 0f) PlotX(0.0, widthPx.toDouble()) else PlotX(0.0, 0.0) }

    val onVals = remember(obsList) { obsList.filter { it.answeredYes }.map { it.residualValue }.sorted() }
    val offVals = remember(obsList) { obsList.filter { !it.answeredYes }.map { it.residualValue }.sorted() }
    val onStats = remember(onVals) { computeQuartileStats(onVals) }
    val offStats = remember(offVals) { computeQuartileStats(offVals) }

    Column(modifier = Modifier.fillMaxWidth()) {
        GooseChartHudHeader(
            kicker = "RESIDUAL DISTRIBUTION",
            kickerColor = tokens.contentSecondary,
            title = "ON (${onVals.size}) vs OFF (${offVals.size})",
            restValue = onStats?.let { formatSignedResidual(it.median) } ?: "±0",
            restTag = "ON MED",
            restLegend = onStats?.let {
                "IQR ${formatSignedResidual(it.q25)} … ${formatSignedResidual(it.q75)}"
            } ?: "IQR BRACKET",
            activeReadout = readout,
            isPinned = scrubHolder.state.isPinned,
            supportsNudge = true,
            onNudgePrev = { scrubHolder.dispatch(ScrubEvent.SelectPrevious(distKey), prepared, plotX, 8.0) },
            onNudgeNext = { scrubHolder.dispatch(ScrubEvent.SelectNext(distKey), prepared, plotX, 8.0) },
            onClearPin = { scrubHolder.dismiss() },
            onActionClick = { activeObs?.let { onJumpToDay(it.outcomeDate) } },
        )

        if (onStats != null || offStats != null) {
            Spacer(Modifier.height(6.dp))
            GooseHairlineDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
            ) {
                CohortQuartileCallout(
                    label = "ON MEDIAN",
                    filledSwatch = true,
                    stats = onStats,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .width(0.5.dp)
                        .fillMaxHeight()
                        .background(tokens.borderHairline),
                )
                CohortQuartileCallout(
                    label = "OFF MEDIAN",
                    filledSwatch = false,
                    stats = offStats,
                    modifier = Modifier.weight(1f),
                )
            }
            GooseHairlineDivider()
        }

        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(128.dp)
                .onSizeChanged { widthPx = it.width.toFloat() }
                .gooseScrubGesture(
                    datasetKey = distKey,
                    scrubHolder = scrubHolder,
                    prepared = prepared,
                    plotXProvider = { plotX },
                )
                .padding(vertical = 12.dp),
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val onY = h * 0.30f
                val offY = h * 0.72f
                fun xVal(v: Double): Float = (GooseChartMath.normalizedY(domain, v).toFloat().coerceIn(0f, 1f)) * w

                // Zero reference rule
                if (0.0 in domain.low..domain.high) {
                    val zx = xVal(0.0)
                    drawLine(tokens.borderGridRule, Offset(zx, 0f), Offset(zx, h), 0.75.dp.toPx())
                }
                drawLine(tokens.borderHairline, Offset(0f, onY), Offset(w, onY), 0.5.dp.toPx())
                drawLine(tokens.borderHairline, Offset(0f, offY), Offset(w, offY), 0.5.dp.toPx())

                fun drawQuartile(stats: QuartileStats?, y: Float, color: Color) {
                    if (stats == null) return
                    drawLine(color.copy(alpha = 0.75f), Offset(xVal(stats.q25), y), Offset(xVal(stats.q75), y), 2.dp.toPx())
                    val mx = xVal(stats.median)
                    drawLine(tokens.contentPrimary, Offset(mx, y - 7.dp.toPx()), Offset(mx, y + 7.dp.toPx()), 1.5.dp.toPx())
                }
                drawQuartile(onStats, onY, tokens.contentPrimary)
                drawQuartile(offStats, offY, tokens.contentSecondary)

                // Individual 2.5dp observation dots
                obsList.forEach { o ->
                    val cx = xVal(o.residualValue)
                    val cy = if (o.answeredYes) onY else offY
                    if (o.answeredYes) {
                        drawCircle(tokens.contentPrimary, radius = 2.5.dp.toPx(), center = Offset(cx, cy))
                    } else {
                        drawCircle(tokens.surfaceInstrument, radius = 2.5.dp.toPx(), center = Offset(cx, cy))
                        drawCircle(tokens.contentSecondary, radius = 2.5.dp.toPx(), center = Offset(cx, cy), style = Stroke(1.25.dp.toPx()))
                    }
                }

                // Active crosshair + halo
                activeObs?.let { o ->
                    val sx = floor(xVal(o.residualValue)) + 0.5f
                    val sy = if (o.answeredYes) onY else offY
                    drawLine(tokens.chartCrosshair, Offset(sx, 0f), Offset(sx, h), 1.dp.toPx())
                    drawCircle(tokens.chartHaloKnockout, radius = 5.5.dp.toPx(), center = Offset(sx, sy))
                    drawCircle(tokens.contentPrimary, radius = 3.25.dp.toPx(), center = Offset(sx, sy))
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            JournalOnOffLegendSwatches(showIqrCue = true)
            Text(
                text = String.format(Locale.US, "%.1f … %+.1f", domain.low, domain.high).replace('-', '−'),
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
            )
        }
    }
}

@Composable
private fun CohortQuartileCallout(
    label: String,
    filledSwatch: Boolean,
    stats: QuartileStats?,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier.padding(vertical = 8.dp, horizontal = 8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (filledSwatch) tokens.contentPrimary else tokens.surfaceInstrument)
                    .then(
                        if (!filledSwatch) Modifier.border(1.25.dp, tokens.contentSecondary, CircleShape)
                        else Modifier,
                    ),
            )
            Text(
                text = label,
                style = GooseType.MonoLabel.copy(fontSize = 8.5.sp, color = tokens.contentTertiary),
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = stats?.let { formatSignedResidual(it.median) } ?: "—",
            style = GooseType.MonoValue.copy(fontSize = 13.sp, color = tokens.contentPrimary),
        )
        Text(
            text = stats?.let { "IQR ${formatSignedResidual(it.q25)} … ${formatSignedResidual(it.q75)}" } ?: "—",
            style = GooseType.MonoCaption.copy(fontSize = 9.5.sp, color = tokens.contentSecondary),
        )
    }
}

@Composable
private fun JournalTimelineChart(
    data: JournalDetailLoaded,
    showResidualReadout: Boolean,
    onJumpToDay: (LocalDate) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val geometry = remember(data.obsSet.observations) {
        JournalTimelineGeometry.build(data.obsSet.observations)
    } ?: return
    val obsList = geometry.observations
    val domain = remember(obsList) {
        GooseChartMath.yDomain(obsList.map { it.rawValue }, data.metricKey.domainPolicy())
            ?: YAxisDomain(0.0, 100.0)
    }
    val rawStats = remember(obsList, showResidualReadout) {
        if (showResidualReadout) computeQuartileStats(obsList.map { it.rawValue }) else null
    }
    val tlKey = remember(data.key) { data.key.copy(metricKey = "${data.key.metricKey}:timeline") }
    val scrubHolder = rememberGooseScrubState(tlKey)

    BackHandler(enabled = scrubHolder.state.isPinned) { scrubHolder.dismiss() }

    val activeCell = scrubHolder.state.activeHit as? ChartHit.DayCell
    val activeDayIdx = activeCell?.canonicalIndex
    val activeObs = activeDayIdx?.let { geometry.observationByDayIndex[it] }
    val readout = when {
        activeObs != null -> {
            val resStr = if (showResidualReadout) {
                String.format(Locale.US, "%+.1f vs detrended", activeObs.residualValue).replace('-', '−')
            } else {
                if (activeObs.answeredYes) "LOGGED ON" else "LOGGED OFF"
            }
            ScrubReadout(
                primaryLabel = "${activeObs.outcomeDate.format(journalShortDateFmt).uppercase(Locale.US)} · ${if (activeObs.answeredYes) "ON" else "OFF"}",
                contextLabel = data.metricKey.kicker,
                valueText = data.metricKey.formatValue(activeObs.rawValue),
                deltaOrTag = resStr,
                actionLabel = "OPEN DAY ›",
                actionDay = activeObs.outcomeDate,
            )
        }
        activeCell != null -> {
            ScrubReadout(
                primaryLabel = activeCell.day.format(journalShortDateFmt).uppercase(Locale.US),
                contextLabel = data.metricKey.kicker,
                valueText = "—",
                deltaOrTag = "NO DATA",
                isGapOrMissing = true,
            )
        }
        else -> null
    }

    var widthPx by remember { mutableStateOf(0f) }
    val plotX = remember(widthPx) { if (widthPx > 0f) PlotX(0.0, widthPx.toDouble()) else PlotX(0.0, 0.0) }

    Column(modifier = Modifier.fillMaxWidth()) {
        GooseChartHudHeader(
            kicker = "OBSERVED OUTCOME",
            kickerColor = tokens.contentSecondary,
            title = data.metricKey.title,
            restValue = if (showResidualReadout && rawStats != null) {
                data.metricKey.formatValue(rawStats.median)
            } else {
                "${obsList.size} OBS"
            },
            restTag = if (showResidualReadout && rawStats != null) {
                "MEDIAN"
            } else {
                "${data.obsSet.nYes} ON · ${data.obsSet.nNo} OFF"
            },
            restLegend = if (showResidualReadout && rawStats != null) {
                "IQR ${data.metricKey.formatValue(rawStats.q25)}–${data.metricKey.formatValue(rawStats.q75)}"
            } else {
                null
            },
            activeReadout = readout,
            isPinned = scrubHolder.state.isPinned,
            supportsNudge = true,
            onNudgePrev = { scrubHolder.dispatch(ScrubEvent.SelectPrevious(tlKey), geometry, plotX, 8.0) },
            onNudgeNext = { scrubHolder.dispatch(ScrubEvent.SelectNext(tlKey), geometry, plotX, 8.0) },
            onClearPin = { scrubHolder.dismiss() },
            onActionClick = { activeObs?.let { onJumpToDay(it.outcomeDate) } },
        )
        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(168.dp)
                .onSizeChanged { widthPx = it.width.toFloat() }
                .gooseScrubGesture(
                    datasetKey = tlKey,
                    scrubHolder = scrubHolder,
                    prepared = geometry,
                    plotXProvider = { plotX },
                )
                .padding(vertical = 12.dp),
        ) {
            JournalImpactStaticLayer(
                geometry = geometry,
                domain = domain,
                tokens = tokens,
            )
            JournalImpactScrubOverlayLayer(
                activeDayIdxProvider = { (scrubHolder.state.activeHit as? ChartHit.DayCell)?.canonicalIndex },
                geometry = geometry,
                domain = domain,
                tokens = tokens,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = geometry.window.start.format(journalShortDateFmt).uppercase(Locale.US),
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
            )
            JournalOnOffLegendSwatches()
            Text(
                text = geometry.window.endExclusive.minusDays(1).format(journalShortDateFmt).uppercase(Locale.US),
                style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
            )
        }
    }
}

@Composable
private fun JournalImpactStaticLayer(
    geometry: JournalTimelineGeometry,
    domain: YAxisDomain,
    tokens: GooseTokens,
) {
    val staticDrawModifier = remember(geometry, domain, tokens) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val w = size.width
                val h = size.height
                val topPad = 6.dp.toPx()
                val botPad = 6.dp.toPx()
                val plotH = (h - topPad - botPad).coerceAtLeast(12f)
                fun xAtDayIdx(dayIdx: Int): Float = (geometry.xFractionForDayIndex(dayIdx) * w).toFloat()
                fun yAt(v: Double): Float = topPad + plotH * (1f - GooseChartMath.normalizedY(domain, v).toFloat().coerceIn(0f, 1f))

                val baselineY = topPad + plotH
                val hairlineStroke = 0.5.dp.toPx()
                val segStroke = Stroke(1.25.dp.toPx(), cap = StrokeCap.Round)
                val dotRadius = 2.75.dp.toPx()
                val dotStroke = Stroke(1.25.dp.toPx())

                // Connect ONLY consecutive calendar days; break across any missing date (`P2 #11`)
                val segmentPaths = geometry.contiguousDayIndexSegments.mapNotNull { seg ->
                    if (seg.size < 2) return@mapNotNull null
                    val p = Path()
                    seg.forEachIndexed { pos, dayIdx ->
                        val o = geometry.observationByDayIndex[dayIdx] ?: return@forEachIndexed
                        val x = xAtDayIdx(dayIdx)
                        val y = yAt(o.rawValue)
                        if (pos == 0) p.moveTo(x, y) else p.lineTo(x, y)
                    }
                    p
                }
                val onDots = ArrayList<Offset>()
                val offDots = ArrayList<Offset>()
                geometry.observationByDayIndex.forEach { (dayIdx, o) ->
                    val pt = Offset(xAtDayIdx(dayIdx), yAt(o.rawValue))
                    if (o.answeredYes) onDots.add(pt) else offDots.add(pt)
                }

                onDrawBehind {
                    drawLine(tokens.borderHairline, Offset(0f, baselineY), Offset(w, baselineY), hairlineStroke)
                    for (p in segmentPaths) {
                        drawPath(p, tokens.borderGridRule, style = segStroke)
                    }
                    for (pt in onDots) {
                        drawCircle(tokens.contentPrimary, radius = dotRadius, center = pt)
                    }
                    for (pt in offDots) {
                        drawCircle(tokens.surfaceInstrument, radius = dotRadius, center = pt)
                        drawCircle(tokens.contentSecondary, radius = dotRadius, center = pt, style = dotStroke)
                    }
                }
            }
    }
    Spacer(modifier = staticDrawModifier)
}

@Composable
private fun JournalImpactScrubOverlayLayer(
    activeDayIdxProvider: () -> Int?,
    geometry: JournalTimelineGeometry,
    domain: YAxisDomain,
    tokens: GooseTokens,
) {
    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val dayIdx = activeDayIdxProvider() ?: return@drawBehind
                val w = size.width
                val h = size.height
                val topPad = 6.dp.toPx()
                val botPad = 6.dp.toPx()
                val plotH = (h - topPad - botPad).coerceAtLeast(12f)
                val sx = floor((geometry.xFractionForDayIndex(dayIdx) * w).toFloat()) + 0.5f
                drawLine(tokens.chartCrosshair, Offset(sx, topPad), Offset(sx, topPad + plotH), 1.dp.toPx())
                val obs = geometry.observationByDayIndex[dayIdx]
                if (obs != null) {
                    val sy = topPad + plotH * (1f - GooseChartMath.normalizedY(domain, obs.rawValue).toFloat().coerceIn(0f, 1f))
                    drawCircle(tokens.chartHaloKnockout, radius = 5.5.dp.toPx(), center = Offset(sx, sy))
                    drawCircle(tokens.contentPrimary, radius = 3.25.dp.toPx(), center = Offset(sx, sy))
                }
            },
    )
}
