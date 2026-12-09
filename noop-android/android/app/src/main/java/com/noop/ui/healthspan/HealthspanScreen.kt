package com.noop.ui.healthspan

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.noop.R
import com.noop.core.CoreAgeLess
import com.noop.core.CoreRhythmAge
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseDivergingEffectBar
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseMajorChartReadout
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseProportionTrack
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
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartOverlaySeries
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.healthspan.HealthspanCopy.DASH
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Both core readouts the page renders; a null half means the core could not answer it. */
data class HealthspanData(val ageless: CoreAgeLess.Output?, val rhythm: CoreRhythmAge.Output?)

internal const val HEALTHSPAN_HERO_TAG = "healthspan_hero"

/**
 * Healthspan: healthspan age and pace of aging (`CoreAgeLess`), the measures driving them, and daily rhythm
 * (`CoreRhythmAge`). Both JNI reads run on [Dispatchers.IO], again on Retry; [onOpenMetric] opens a measure in Trends.
 */
@Composable
fun HealthspanScreen(
    onBack: () -> Unit,
    onOpenMetric: ((GooseMetricKey, GooseChartRange) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current.applicationContext
    var attempt by remember { mutableIntStateOf(0) }
    val data by produceState<HealthspanData?>(null, attempt) {
        value = null
        value = withContext(Dispatchers.IO) { HealthspanData(CoreAgeLess.snapshot(context), CoreRhythmAge.snapshot()) }
    }
    HealthspanContent(data = data, onBack = onBack, onOpenMetric = onOpenMetric, modifier = modifier, onRetry = { attempt++ })
}

/** The weeks one range tab shows: the last 12 or 26 weeks by date, or all of them. */
internal fun windowWeeks(weeks: List<CoreAgeLess.Week>, range: String): List<CoreAgeLess.Week> {
    val n = range.toLongOrNull() ?: return weeks
    val last = weeks.lastOrNull()?.let { runCatching { LocalDate.parse(it.day) }.getOrNull() } ?: return weeks
    val from = last.minusWeeks(n)
    return weeks.filter { w -> runCatching { LocalDate.parse(w.day) }.getOrNull()?.isAfter(from) ?: false }
}

/** One week on the age line: the core's week, or null for a week it could not price, which breaks the line. */
internal data class AgeSlot(val day: LocalDate, val week: CoreAgeLess.Week?)

/**
 * The weeks as the line draws them: each priced week at its own date, and an empty slot for every week in between
 * that the core left out, so the line breaks there instead of bridging the gap.
 */
internal fun ageSlots(weeks: List<CoreAgeLess.Week>): List<AgeSlot> {
    val dated = weeks.mapNotNull { w -> runCatching { LocalDate.parse(w.day) }.getOrNull()?.let { AgeSlot(it, w) } }
    return dated.flatMapIndexed { i, slot ->
        val previous = dated.getOrNull(i - 1)?.day ?: return@flatMapIndexed listOf(slot)
        generateSequence(previous.plusWeeks(1)) { it.plusWeeks(1) }.takeWhile { it.isBefore(slot.day) }
            .map { AgeSlot(it, null) }.toList() + slot
    }
}

/** Each slot's place on the x axis by its date. */
internal fun slotX(slots: List<AgeSlot>): List<Double> {
    val first = slots.firstOrNull()?.day?.toEpochDay() ?: return emptyList()
    val span = slots.last().day.toEpochDay() - first
    return slots.map { if (span <= 0L) 0.5 else (it.day.toEpochDay() - first).toDouble() / span }
}

/** The page for [data]; null while the core is read. [onRetry] reads again after the core could not answer. */
@Composable
fun HealthspanContent(
    data: HealthspanData?,
    onBack: () -> Unit,
    onOpenMetric: ((GooseMetricKey, GooseChartRange) -> Unit)? = null,
    modifier: Modifier = Modifier,
    onRetry: () -> Unit = {},
) {
    val dates = rememberGooseDateFormats()
    val ageless = data?.ageless
    val weeks = ageless?.weeks.orEmpty()
    val latest = weeks.lastOrNull()
    var range by rememberSaveable { mutableStateOf("12") }
    val shown = remember(weeks, range) { windowWeeks(weeks, range) }
    val slots = remember(shown) { ageSlots(shown) }
    var selected by remember(slots) { mutableStateOf<Int?>(null) }
    // The selected slot, not only its week: an unpriced week is selected too, and the major must say so.
    val selectedSlot = selected?.let { slots.getOrNull(it) }?.takeIf { it !== slots.lastOrNull() }
    val subtitle = when {
        selectedSlot != null -> stringResource(R.string.healthspan_selected_week, dates.dayMonth(selectedSlot.day))
        latest != null -> stringResource(R.string.healthspan_week_ending, dayMonth(latest.day, dates))
        else -> null
    }
    GoosePageShell(
        title = stringResource(R.string.healthspan_title),
        subtitle = subtitle,
        onBack = onBack,
        modifier = modifier,
        major = {
            AgeMajor(
                data, ageless, shown, slots, if (selectedSlot != null) selectedSlot.week else latest,
                isSelectedGap = selectedSlot != null && selectedSlot.week == null, range, { range = it }, { selected = it }, dates, onRetry)
        },
    ) {
        if (ageless != null) {
            item(key = "pace", contentType = "section") { PaceOfAging(ageless, latest, weeks.getOrNull(weeks.size - 2), dates) }
        }
        if (latest != null) {
            item(key = "drivers", contentType = "section") { Drivers(latest, onOpenMetric) }
        }
        if (data != null && ageless != null) {
            item(key = "rhythm", contentType = "section") { Rhythm(data.rhythm, dates) }
        }
    }
}

private fun dayMonth(day: String, dates: GooseDateFormats): String =
    runCatching { dates.dayMonth(LocalDate.parse(day)) }.getOrDefault(day)

@Composable
private fun AgeMajor(
    data: HealthspanData?,
    ageless: CoreAgeLess.Output?,
    shown: List<CoreAgeLess.Week>,
    slots: List<AgeSlot>,
    week: CoreAgeLess.Week?,
    isSelectedGap: Boolean,
    range: String,
    onRange: (String) -> Unit,
    onSelect: (Int?) -> Unit,
    dates: GooseDateFormats,
    onRetry: () -> Unit,
) {
    val gapNights = ageless?.gapNights
    // The core's "engine declined" case: enough nights and every core measure, still no age this week.
    val declined = gapNights != null && gapNights >= HealthspanCopy.MIN_NIGHTS && ageless?.gapMissing?.isEmpty() == true
    val latestLabel = shown.lastOrNull()?.let { stringResource(R.string.healthspan_latest_week, dayMonth(it.day, dates)) }.orEmpty()
    val legend = stringResource(R.string.healthspan_line_legend)
    val readoutFor = weekReadout(slots, dates)
    val latestValue = shown.lastOrNull()?.let { stringResource(R.string.healthspan_years_value, HealthspanCopy.one(it.age)) }.orEmpty()
    val series = remember(slots, latestLabel, legend, latestValue) {
        slots.takeIf { it.isNotEmpty() }?.let { ageSeries(it, dates, latestLabel, legend, latestValue) }
    }
    // One scrub state shared by the plot and the readout row under it.
    val scrub = series?.let { rememberGooseScrubState(it.datasetKey) }
    val measured = week?.domains?.sumOf { d -> d.measures.count { it.value != null } } ?: 0
    GooseMajorInstrument(
        kicker = stringResource(R.string.healthspan_kicker),
        value = when {
            data == null -> " "
            week != null -> HealthspanCopy.one(week.age)
            else -> DASH
        },
        unit = week?.let { stringResource(R.string.healthspan_years_unit) },
        useMonumentOdometer = true,
        statusRight = week?.let { stringResource(if (it.provisional) R.string.healthspan_provisional else R.string.healthspan_modelled) },
        comparison = week?.let { stringResource(R.string.healthspan_actual, HealthspanCopy.one(it.actualAge)) },
        contextLine = when {
            week != null -> HealthspanCopy.delta(week.delta)
            isSelectedGap -> stringResource(R.string.healthspan_gap_week)
            data == null -> stringResource(R.string.healthspan_reading)
            ageless == null -> stringResource(R.string.healthspan_unavailable_context)
            declined -> stringResource(R.string.healthspan_declined)
            gapNights == null -> stringResource(R.string.healthspan_building)
            else -> stringResource(R.string.healthspan_building_count, gapNights, HealthspanCopy.MIN_NIGHTS)
        },
        modifier = Modifier.testTag(HEALTHSPAN_HERO_TAG),
        // Nothing to switch until there are weeks to window; the row keeps its height either way.
        tabs = if (ageless == null || ageless.weeks.size < 2) null else ({
            GooseUnderlineTabs(
                items = listOf(
                    "12" to stringResource(R.string.healthspan_tab_12),
                    "26" to stringResource(R.string.healthspan_tab_26),
                    "all" to stringResource(R.string.healthspan_tab_all),
                ),
                selected = range,
                onSelect = onRange,
            )
        }),
        plot = { plotModifier ->
            if (series == null || scrub == null) {
                if (data != null) {
                    GooseEmptyState(
                        title = stringResource(if (ageless == null) R.string.healthspan_could_not_load else R.string.healthspan_no_age_line),
                        modifier = plotModifier,
                        reason = when {
                            ageless == null -> null
                            ageless.gapMissing.isNotEmpty() ->
                                stringResource(R.string.healthspan_needs, ageless.gapMissing.map { c -> HealthspanCopy.component(c) }.joinToString(", "))
                            else -> stringResource(R.string.healthspan_age_line_starts)
                        },
                    )
                }
            } else {
                GooseScrubbableChart(
                    series = series,
                    modifier = plotModifier,
                    plotHeight = GoosePlotHeight.Standard,
                    scrubHolder = scrub,
                    showReadout = false,
                    showRangeStrip = false,
                    expandToFillParent = true,
                    onActiveIndexChanged = onSelect,
                    customReadoutFor = readoutFor,
                )
            }
        },
        readout = when {
            series != null && scrub != null -> ({
                // `Latest ›` on a past week dismisses the selection, back to the latest week.
                GooseMajorChartReadout(series, scrub, onJumpToDay = { scrub.dismiss(); onSelect(null) }, customReadoutFor = readoutFor)
            })
            data != null && ageless == null -> ({
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.healthspan_unavailable_readout), Modifier.weight(1f), style = GooseType.Caption.copy(color = GooseTheme.tokens.contentPrimary))
                    GooseTextDoor(stringResource(R.string.healthspan_retry), onClick = onRetry)
                }
            })
            else -> null
        },
        source = when {
            week == null -> if (ageless != null) stringResource(R.string.healthspan_source) else null
            week.provisional -> stringResource(R.string.healthspan_source_provisional, week.coveredDays, HealthspanCopy.AGE_WINDOW_DAYS)
            else -> stringResource(R.string.healthspan_source_full, measured, week.coveredDays, HealthspanCopy.AGE_WINDOW_DAYS)
        },
    )
}

/** The selected week as the core gave it: its date, age, actual age and delta; a past week offers `Latest ›`. */
@Composable
private fun weekReadout(slots: List<AgeSlot>, dates: GooseDateFormats): (Int, ChartPoint) -> ScrubReadout {
    val selectedFmt = stringResource(R.string.healthspan_selected_week, "%s")
    val latestFmt = stringResource(R.string.healthspan_latest_week, "%s")
    val yearsFmt = stringResource(R.string.healthspan_years_value, "%s")
    val actualFmt = stringResource(R.string.healthspan_actual, "%s")
    val provisional = stringResource(R.string.healthspan_provisional_tag)
    val latest = stringResource(R.string.healthspan_latest)
    val younger = stringResource(R.string.healthspan_advance_younger, "%s")
    val older = stringResource(R.string.healthspan_advance_older, "%s")
    val latestDay = slots.lastOrNull()?.day
    return { i, _ ->
        val slot = slots.getOrElse(i) { slots.last() }
        val isLatest = i >= slots.size - 1
        val w = slot.week
        ScrubReadout(
            // The latest point reads as the latest week, as the subtitle does at rest.
            primaryLabel = (if (isLatest) latestFmt else selectedFmt).format(dates.dayMonth(slot.day)),
            contextLabel = w?.let { actualFmt.format(HealthspanCopy.one(it.actualAge)) + if (it.provisional) " · $provisional" else "" } ?: "",
            valueText = w?.let { yearsFmt.format(HealthspanCopy.one(it.age)) } ?: DASH,
            // The same rounding as the drivers' years: a delta that rounds to 0.0 reads 0.0 y, never ±0.0 y.
            deltaOrTag = w?.let {
                val d = HealthspanCopy.one(abs(it.delta))
                when (HealthspanCopy.sign(it.delta)) {
                    0 -> yearsFmt.format(d)
                    -1 -> younger.format(d)
                    else -> older.format(d)
                }
            },
            isGapOrMissing = w == null,
            actionLabel = latest.takeUnless { isLatest },
            actionDay = latestDay.takeUnless { isLatest },
        )
    }
}

/** Weekly healthspan age on the line, placed by date; actual age dashed. Values verbatim from the core. */
private fun ageSeries(
    slots: List<AgeSlot>, dates: GooseDateFormats, latestLabel: String, legend: String, latestValue: String,
): GooseChartSeries {
    val xs = slotX(slots)
    val days = slots.map { it.day }
    return GooseChartSeries(
        datasetKey = DatasetKey("core", "ageless", "weeks", "local", slots.hashCode().toLong()),
        kicker = latestLabel,
        title = "",
        unit = "",
        markStyle = ChartMarkStyle.LINE_WITH_DOTS,
        colorRole = GooseChartColorRole.RECOVERY,
        points = slots.mapIndexed { i, s -> ChartPoint(xKey = s.day.toString(), xFraction = xs[i], day = s.day, value = s.week?.age) },
        overlaySeries = listOf(ChartOverlaySeries(
            id = "actual", label = legend, colorRole = GooseChartColorRole.NEUTRAL, dashed = true,
            points = slots.mapIndexed { i, s -> ChartPoint(xKey = "actual-${s.day}", xFraction = xs[i], value = s.week?.actualAge) },
        )),
        xTicks = listOfNotNull(
            days.firstOrNull()?.let { PositionedXTick(xs.first(), dates.dayMonth(it)) },
            days.lastOrNull()?.takeIf { slots.size > 1 }?.let { PositionedXTick(xs.last(), dates.dayMonth(it)) },
        ),
        valueFormatter = HealthspanCopy::one,
        yFormatter = HealthspanCopy::one,
        restSummaryValue = latestValue,
        restSummaryTag = "",
        restLegendText = legend,
        supportsDayJump = false,
    )
}

// ---- Pace of aging -----------------------------------------------------------------------------------------------

@Composable
private fun PaceOfAging(ageless: CoreAgeLess.Output, week: CoreAgeLess.Week?, previous: CoreAgeLess.Week?, dates: GooseDateFormats) {
    val tokens = GooseTheme.tokens
    val pace = week?.pace?.takeIf { it.isFinite() }
    val className = HealthspanCopy.paceClass(week?.paceClass)
    val paceText = pace?.let { stringResource(R.string.healthspan_pace_value, HealthspanCopy.two(it)) }
    GooseSection(
        title = stringResource(R.string.healthspan_pace_title),
        trailingDoor = paceText?.let { p -> className?.let { stringResource(R.string.healthspan_pace_trailing, p, it) } ?: p },
    ) {
        if (pace == null) {
            GooseKeyValueRow(
                key = stringResource(R.string.healthspan_pace_building),
                value = stringResource(R.string.healthspan_pace_needs, HealthspanCopy.MIN_PACE_NIGHTS, HealthspanCopy.PACE_WINDOW_DAYS),
                showRule = false,
            )
            return@GooseSection
        }
        val markerColor = when {
            week.provisional -> tokens.contentTertiary
            week.paceClass == "reversing" || week.paceClass == "slowing" -> tokens.signalRecoveryHigh
            week.paceClass == "accelerating" -> tokens.signalWarning
            else -> tokens.contentPrimary
        }
        GooseProportionTrack(
            band = HealthspanCopy.meter(HealthspanCopy.STEADY_LOW)..HealthspanCopy.meter(HealthspanCopy.STEADY_HIGH),
            marker = HealthspanCopy.meter(pace),
            markerColor = markerColor,
            thickness = GooseSpacing.TrackThin,
        )
        Box(Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.healthspan_pace_low_end), Modifier.align(Alignment.CenterStart), style = GooseType.Caption)
            Text(stringResource(R.string.healthspan_pace_mid), Modifier.align(Alignment.Center), style = GooseType.Caption)
            Text(stringResource(R.string.healthspan_pace_high_end), Modifier.align(Alignment.CenterEnd), style = GooseType.Caption)
        }
        Text(
            stringResource(R.string.healthspan_pace_legend, HealthspanCopy.two(HealthspanCopy.STEADY_LOW), HealthspanCopy.two(HealthspanCopy.STEADY_HIGH)),
            Modifier.padding(top = GooseSpacing.S4),
            style = GooseType.Caption,
        )
        Text(stringResource(R.string.healthspan_pace_window, HealthspanCopy.PACE_WINDOW_DAYS), Modifier.padding(top = GooseSpacing.S4), style = GooseType.Caption)
        previous?.pace?.takeIf { it.isFinite() }?.let {
            GooseKeyValueRow(
                key = stringResource(R.string.healthspan_pace_last_week, dayMonth(previous.day, dates)),
                value = stringResource(R.string.healthspan_pace_value, HealthspanCopy.two(it)),
                showRule = false,
            )
        }
        week.projectedAge?.let {
            GooseKeyValueRow(
                key = stringResource(R.string.healthspan_six_months),
                value = stringResource(R.string.healthspan_years_value, HealthspanCopy.one(it)),
                showRule = false,
            )
        }
    }
}

// ---- Drivers -----------------------------------------------------------------------------------------------------

@Composable
private fun Drivers(week: CoreAgeLess.Week, onOpenMetric: ((GooseMetricKey, GooseChartRange) -> Unit)?) {
    val tokens = GooseTheme.tokens
    var all by rememberSaveable { mutableStateOf(false) }
    // Largest contribution first; a measure with no years yet sorts last.
    val measures = week.domains.flatMap { it.measures }.sortedByDescending { it.years?.let(::abs) ?: -1.0 }
    val maxAbs = measures.mapNotNull { it.years?.let(::abs) }.maxOrNull()?.takeIf { it > 0 } ?: 1.0
    val shown = if (all) measures else measures.take(5)
    GooseSection(
        title = stringResource(R.string.healthspan_drivers_title, measures.size),
        trailingDoor = when {
            measures.size <= 5 -> null
            all -> stringResource(R.string.healthspan_drivers_fewer)
            else -> stringResource(R.string.healthspan_drivers_all, measures.size)
        },
        onTrailingClick = if (measures.size > 5) ({ all = !all }) else null,
    ) {
        shown.forEachIndexed { i, m ->
            if (i > 0) GooseHairlineDivider()
            val metric = GooseMetricKey.forHealthspanComponent(m.component)
            val toTrends = if (metric != null && onOpenMetric != null) ({ onOpenMetric(metric, GooseChartRange.D90) }) else null
            val years = m.years
            val rounded = years == null || HealthspanCopy.one(abs(years)) == HealthspanCopy.one(0.0)
            GooseRecordRow(
                title = HealthspanCopy.component(m.component),
                subtitle = if (m.value == null) stringResource(R.string.healthspan_not_measured) else listOfNotNull(
                    HealthspanCopy.measure(m.component, m.value),
                    m.target?.let { stringResource(R.string.healthspan_target, HealthspanCopy.measure(m.component, it)) },
                    HealthspanCopy.trend(m.trendRising, m.trendBetter),
                ).joinToString(" · "),
                subtitleColor = if (m.value == null) tokens.contentTertiary else null,
                trailingText = HealthspanCopy.signedYears(years),
                belowContent = if (years == null) null else ({
                    GooseDivergingEffectBar(
                        value = years / maxAbs,
                        color = when {
                            rounded -> tokens.signalNeutralSilver
                            years < 0 -> tokens.signalRecoveryHigh
                            else -> tokens.signalWarning
                        },
                    )
                }),
                onClick = toTrends,
                showChevron = toTrends != null,
            )
            // The engine's next step for this measure, when it named one.
            week.levers.filter { it.component == m.component }.forEach { l ->
                GooseKeyValueRow(
                    key = stringResource(R.string.healthspan_lever, HealthspanCopy.measure(l.component, l.current), HealthspanCopy.measure(l.component, l.next)),
                    value = HealthspanCopy.signedYears(l.years),
                    valueColor = tokens.signalRecoveryHigh,
                    keyMaxLines = 2,
                    showRule = false,
                )
            }
        }
    }
}

// ---- Daily rhythm ------------------------------------------------------------------------------------------------

/** The hour with the most and the least movement in the engine's own `hourly` array: a selection, not a model. */
internal fun busiestAndQuietest(hourly: List<Double?>): Pair<Int, Int>? {
    val known = hourly.withIndex().filter { it.value != null && it.value!!.isFinite() }
    if (known.isEmpty()) return null
    return known.maxBy { it.value!! }.index to known.minBy { it.value!! }.index
}

@Composable
private fun Rhythm(rhythm: CoreRhythmAge.Output?, dates: GooseDateFormats) {
    val tokens = GooseTheme.tokens
    GooseSection(title = stringResource(R.string.healthspan_rhythm_title), showBottomRule = false) {
        when {
            rhythm == null -> Text(stringResource(R.string.healthspan_rhythm_unavailable), style = GooseType.Caption)
            rhythm.state == "collecting" -> GooseKeyValueRow(
                key = stringResource(R.string.healthspan_rhythm_collecting),
                value = stringResource(
                    R.string.healthspan_rhythm_collecting_value,
                    HealthspanCopy.one(rhythm.collectedHours ?: 0.0), HealthspanCopy.RHYTHM_WEAR_HOURS,
                ),
                showRule = false,
            )
            rhythm.state != "reading" -> Text(stringResource(R.string.healthspan_rhythm_none), style = GooseType.Caption)
            else -> {
                val valueFmt = stringResource(R.string.healthspan_rhythm_value, "%s")
                val typicalFmt = stringResource(R.string.healthspan_rhythm_typical, "%s")
                val series = rhythmSeries(
                    rhythm, dates,
                    kicker = stringResource(R.string.healthspan_rhythm_kicker),
                    title = stringResource(R.string.healthspan_rhythm_series),
                    typical = stringResource(R.string.healthspan_rhythm_typical_label),
                    legend = stringResource(R.string.healthspan_rhythm_legend),
                )
                GooseScrubbableChart(
                    series = series,
                    modifier = Modifier.fillMaxWidth(),
                    plotHeight = GoosePlotHeight.Compact,
                    showRangeStrip = false,
                    customReadoutFor = { h, p ->
                        ScrubReadout(
                            primaryLabel = dates.hourLabel(h),
                            contextLabel = rhythm.typical.getOrNull(h)?.let { typicalFmt.format(HealthspanCopy.one(it)) } ?: "",
                            valueText = p.value?.let { valueFmt.format(HealthspanCopy.one(it)) } ?: DASH,
                            isGapOrMissing = p.value == null,
                        )
                    },
                )
                val span = busiestAndQuietest(rhythm.hourly)
                val hourSpan: @Composable (Int) -> String = { h -> stringResource(R.string.healthspan_hour_span, dates.hourLabel(h), dates.hourLabel((h + 1) % 24)) }
                GooseStatStrip(
                    listOfNotNull(
                        GooseStatCell(stringResource(R.string.healthspan_busiest), span?.let { hourSpan(it.first) } ?: DASH),
                        GooseStatCell(stringResource(R.string.healthspan_quietest), span?.let { hourSpan(it.second) } ?: DASH),
                        rhythm.advance?.takeIf { it.isFinite() }?.let {
                            GooseStatCell(stringResource(R.string.healthspan_rhythm_advance), HealthspanCopy.signedYears(it))
                        },
                    ),
                )
            }
        }
        if (rhythm != null && rhythm.history.size >= 2) {
            GooseRecordRow(
                title = stringResource(R.string.healthspan_past_readings),
                subtitle = stringResource(R.string.healthspan_past_days, rhythm.history.size),
                trailingContent = { GooseSparkline(values = rhythm.history.map { it.second }, accent = tokens.contentPrimary) },
                showChevron = false,
            )
        }
    }
}

/** The day's hourly movement as an ink line, the typical day dashed under it; both verbatim from the core. */
private fun rhythmSeries(
    rhythm: CoreRhythmAge.Output, dates: GooseDateFormats,
    kicker: String, title: String, typical: String, legend: String,
): GooseChartSeries {
    fun x(h: Int) = h / 23.0
    return GooseChartSeries(
        datasetKey = DatasetKey("core", "rhythm", "hourly", "local", rhythm.hourly.hashCode().toLong()),
        kicker = kicker,
        title = title,
        unit = "",
        markStyle = ChartMarkStyle.LINE,
        colorRole = GooseChartColorRole.PRIMARY,
        points = rhythm.hourly.mapIndexed { h, v -> ChartPoint(xKey = "h$h", xFraction = x(h), value = v) },
        overlaySeries = listOf(ChartOverlaySeries(
            id = "typical", label = typical, colorRole = GooseChartColorRole.NEUTRAL, dashed = true,
            points = rhythm.typical.mapIndexed { h, v -> ChartPoint(xKey = "t$h", xFraction = x(h), value = v) },
        )),
        xTicks = listOf(0, 6, 12, 18).map { PositionedXTick(x(it), dates.hourTick(it)) },
        restSummaryValue = "",
        restSummaryTag = "",
        restLegendText = legend,
        supportsDayJump = false,
    )
}
