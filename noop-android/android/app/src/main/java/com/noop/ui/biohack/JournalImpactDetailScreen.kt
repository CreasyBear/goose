package com.noop.ui.biohack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.semantics.selected
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel as screenViewModel
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.core.CoreReaderState
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDivergingEffectBar
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.JournalCohortView
import com.noop.ui.JournalImpactUiReducer
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.today.buildJournalImpactAskCoachSummary
import com.noop.ui.today.rememberAskCoachAllowed
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class JournalDetailLoaded(
    val key: DatasetKey,
    val row: JournalImpactRow?,
    val obsSet: JournalImpactEngine.ObservationSet,
    val metricKey: GooseMetricKey,
)

private val COHORT_VIEWS = listOf(JournalCohortView.DISTRIBUTION to "Comparison", JournalCohortView.TIMELINE to "Timeline")

private fun signed(v: Double): String = String.format(Locale.US, "%+.1f", v).replace('-', '−')

/** The effect and its interval on the bar's -1..1 scale, sized so the widest of them fills four fifths of a side. */
internal fun journalEffectScale(effect: Double, ciLow: Double?, ciHigh: Double?): Double =
    listOfNotNull(effect, ciLow, ciHigh).maxOf { abs(it) }.takeIf { it > 0.0 }?.let { it * 1.25 } ?: 1.0

/**
 * One journal behaviour against one outcome. Ranked pairs show the difference between days with and days without,
 * with its 95% interval; a pair still building shows only the logged days and how many more each group needs.
 * The statistical working sits one expand below, in plain words.
 */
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
    onTestThis: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val temp = UnitPrefs.temperature(LocalContext.current)
    val strap by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()
    val liveRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val current = rememberJournalImpactRevision(anchorDate, strap, liveRevision)
    val selection = screenViewModel<JournalImpactSelection>()
    val evidence = current?.let { selection.evidence(selectionId, it) }
    var viewMode by remember(canonical, outcome, initialViewMode) { mutableStateOf(initialViewMode) }
    var methodOpen by rememberSaveable { mutableStateOf(false) }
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
    val effect = row?.effectDelta?.takeIf { disclosure?.isRanked == true }
    val displayTitle = row?.displayName ?: data?.obsSet?.displayName ?: canonical
    val lagWords = JournalImpactUiReducer.lagLabel(row?.lagDays ?: 1)
    val askCoachAllowed = rememberAskCoachAllowed()
    val effectColor = when {
        effect == null || row?.excludesZero != true -> tokens.contentSecondary
        JournalImpactUiReducer.isPositiveFavorable(outcome, effect) -> tokens.signalRecoveryHigh
        else -> tokens.signalRecoveryLow
    }
    val edge = Modifier.padding(horizontal = GooseSpacing.PageEdge)

    if (evidence == null) {
        GoosePageShell(title = displayTitle, onBack = onBack) {
            item {
                GooseEmptyState(
                    title = "Reopen this comparison",
                    reason = "Choose the impact again for the current journal.",
                    actionLabel = "Back",
                    onAction = onBack,
                )
            }
        }
        return
    }
    val obs = data?.obsSet
    val days = remember(obs) { obs?.let { JournalTimelineDays.build(it.observations) } }
    val minGroup = obs?.let { minOf(it.nYes, it.nNo) } ?: 0
    GoosePageShell(
        title = displayTitle,
        subtitle = "$outcome · $lagWords",
        onBack = onBack,
        major = {
            GooseMajorInstrument(
                kicker = outcome,
                value = when {
                    data == null -> "—"
                    effect != null -> formatImpactDeltaWithUnit(outcome, effect).replace('-', '−')
                    else -> "$minGroup of ${JournalImpactEngine.MIN_GROUP_SIZE}"
                },
                comparison = if (effect != null && row?.ciLow != null && row.ciHigh != null) {
                    "95% CI ${signed(row.ciLow!!)} to ${signed(row.ciHigh!!)}"
                } else null,
                contextLine = when {
                    obs == null -> null
                    effect != null -> "${obs.nYes} days with vs ${obs.nNo} days without"
                    else -> "days logged in the smaller group · ${obs.nYes} with, ${obs.nNo} without"
                },
                tabs = if (disclosure?.allowDistribution == true) {
                    {
                        GooseUnderlineTabs(items = COHORT_VIEWS, selected = disclosure.effectiveView, onSelect = {
                            viewMode = it
                            onViewModeChanged(it)
                        })
                    }
                } else null,
                plot = { plotModifier ->
                    when {
                        data == null || obs == null -> Spacer(plotModifier)
                        days == null -> Text("No eligible days yet", plotModifier, style = GooseType.Caption)
                        effect != null && disclosure?.effectiveView == JournalCohortView.DISTRIBUTION -> Column(plotModifier) {
                            val scale = journalEffectScale(effect, row?.ciLow, row?.ciHigh)
                            GooseDivergingEffectBar(
                                value = effect / scale,
                                color = effectColor,
                                ci = if (row?.ciLow != null && row.ciHigh != null) (row.ciLow!! / scale)..(row.ciHigh!! / scale) else null,
                            )
                            for ((label, yes) in listOf("Days with" to true, "Days without" to false)) {
                                val stats = computeQuartileStats(obs.observations.filter { it.answeredYes == yes }.map { it.rawValue })
                                GooseKeyValueRow(
                                    key = label,
                                    value = data.metricKey.formatValue(stats?.median, temp = temp),
                                    delta = stats?.let {
                                        "middle half " + data.metricKey.formatValue(it.q25, temp = temp) + " to " + data.metricKey.formatValue(it.q75, temp = temp)
                                    },
                                )
                            }
                        }
                        else -> GooseScrubbableChart(
                            series = journalTimelineSeries(data, days, temp),
                            modifier = plotModifier,
                            showRangeStrip = false,
                            onJumpToDay = onJumpToDay,
                            customReadoutFor = { index, point ->
                                val o = days.observationByDayIndex[index]
                                val day = days.dayForIndex(index)
                                ScrubReadout(
                                    primaryLabel = dates.dayMonthYear(day) + (o?.let { if (it.answeredYes) " · With" else " · Without" } ?: ""),
                                    contextLabel = data.metricKey.kicker,
                                    valueText = data.metricKey.formatValue(point.value, temp = temp),
                                    deltaOrTag = when {
                                        o == null -> "No data"
                                        disclosure?.showResidualReadout == true -> signed(o.residualValue) + " vs your trend"
                                        else -> null
                                    },
                                    isGapOrMissing = o == null,
                                    actionLabel = o?.let { "Open day" },
                                    actionDay = o?.outcomeDate,
                                )
                            },
                        )
                    }
                },
                source = "Observational · your own logged days",
            )
        },
    ) {
        if (data == null || obs == null) return@GoosePageShell
        // §7.1: an observed difference is a hypothesis; the N-of-1 Lab is where it gets tested.
        if (onTestThis != null) item(key = "test_this") {
            GooseRecordRow(title = "Test this", subtitle = "Run it as an N-of-1 experiment in the Lab", modifier = edge, onClick = onTestThis)
        }
        if (effect == null) {
            item(key = "building") {
                GooseSection(title = "Still building") {
                    GooseProportionTrack(
                        shares = listOf(GooseProportionShare(minGroup.toFloat() / JournalImpactEngine.MIN_GROUP_SIZE, tokens.contentSecondary)),
                    )
                    Text(
                        "A difference shows once both groups have ${JournalImpactEngine.MIN_GROUP_SIZE} days.",
                        style = GooseType.Caption,
                    )
                }
            }
        } else if (row != null) {
            val working = GooseMethodWorking.journalImpact(
                effect = effect, ciLow = row.ciLow, ciHigh = row.ciHigh, nWith = obs.nYes, nWithout = obs.nNo,
                fdrP = row.adjustedP, lagDays = obs.lagDays, unit = impactOutcomeUnit(outcome).trim(),
            )
            item(key = "method") {
                GooseRecordRow(
                    title = working.title,
                    modifier = edge,
                    subtitle = working.summary,
                    subtitleMaxLines = 2,
                    expanded = methodOpen,
                    onClick = { methodOpen = !methodOpen },
                    belowContent = if (methodOpen) {
                        {
                            Column {
                                working.rows.forEach { (key, value) -> GooseKeyValueRow(key = key, value = value) }
                                row.balance.measures.forEach { measure ->
                                    GooseKeyValueRow(
                                        key = measure.covariate.label,
                                        value = measure.smd?.let { String.format(Locale.US, "%+.2f", it) } ?: "—",
                                        delta = "${measure.yesCovered}/${row.nYes} with · ${measure.noCovered}/${row.nNo} without",
                                    )
                                }
                                GooseKeyValueRow(key = "Fever days left out", value = obs.feverExcludedDates.size.toString())
                                GooseKeyValueRow(key = "Trend removed", value = "30-day trailing median", showRule = false)
                                JournalImpactUiReducer.balanceBadge(row)?.let { Text(it, style = GooseType.Caption) }
                            }
                        }
                    } else null,
                )
            }
            if (onAskCoach != null && askCoachAllowed) {
                item(key = "ask_coach") {
                    GooseRecordRow(
                        title = "Ask Coach about $displayTitle and $outcome",
                        modifier = edge,
                        subtitle = "The difference, its interval and how the two groups compare",
                        onClick = {
                            onAskCoach(
                                "$displayTitle → $outcome",
                                buildJournalImpactAskCoachSummary(
                                    displayTitle = displayTitle, outcome = outcome, effectDelta = effect,
                                    ciLow = row.ciLow, ciHigh = row.ciHigh, nYes = obs.nYes, nNo = obs.nNo,
                                    lagDays = obs.lagDays, fdrSignificant = row.fdrSignificant,
                                    balanceSummary = JournalImpactUiReducer.balanceBadge(row),
                                ),
                            )
                        },
                    )
                }
            }
        }
    }
}

/** Every calendar day of the logged span as one point, so a gap in logging stays a gap on the plot. */
private fun journalTimelineSeries(data: JournalDetailLoaded, days: JournalTimelineDays, temp: TemperatureUnit): GooseChartSeries =
    GooseChartSeries(
        datasetKey = data.key.copy(metricKey = data.key.metricKey + ":timeline"),
        kicker = data.metricKey.kicker,
        title = data.metricKey.title,
        unit = data.metricKey.unit,
        markStyle = ChartMarkStyle.DOTS,
        colorRole = data.metricKey.colorRole,
        points = (0 until days.window.dayCount).map { index ->
            val day = days.dayForIndex(index)
            val o = days.observationByDayIndex[index]
            ChartPoint(
                xKey = day.toString(),
                xFraction = days.xFractionForDayIndex(index),
                day = day,
                value = o?.rawValue,
                qualityTag = o?.let { if (it.answeredYes) "With" else "Without" },
            )
        },
        domainPolicy = data.metricKey.domainPolicy(),
        valueFormatter = { data.metricKey.formatValue(it, temp = temp) },
        yFormatter = { data.metricKey.formatValue(it, temp = temp) },
    )
