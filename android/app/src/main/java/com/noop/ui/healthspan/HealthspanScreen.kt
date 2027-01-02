package com.noop.ui.healthspan

import com.noop.biohack.format.GooseFormatter
import com.noop.ui.recovery.ScoreGap
import com.noop.ui.recovery.ScoreGapNotice
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.noop.R
import com.noop.core.CoreAgeLess
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreRead
import com.noop.core.CoreWearerBody
import com.noop.core.WearerBody
import com.noop.corebridge.VitalsAdapter
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.ui.HealthspanPage
import com.noop.ui.HealthspanRead
import com.noop.ui.VitalLine
import com.noop.ui.VitalsScaffold
import com.noop.ui.today.rememberVitalsSource
import com.noop.core.CoreRhythmAge
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseBentoPair
import com.noop.domain.GooseChartRange
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreStatRow
import com.noop.ui.designsystem.GooseCoreTabRow
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseHealthspanDeltaRuler
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseModalDrawer
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.signal
import com.noop.ui.healthspan.HealthspanCopy.DASH
import com.noop.ui.trends.GooseMetricKey
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Both core readouts the page renders; a null half means the core could not answer it. */
data class HealthspanData(val ageless: CoreAgeLess.Output?, val rhythm: CoreRhythmAge.Output?)

internal const val HEALTHSPAN_HERO_TAG = "healthspan_hero"

private enum class HealthspanDrawerMode {
    History,
    Drivers,
    Rhythm,
}

private data class AgeProjection(
    val profile: WearerBody,
    val example: VitalsAdapter.SampleEstimate?,
    val output: CoreAgeLess.Output,
    val nights: List<CoreRead.Point>?,
)

private fun ageProjection(date: LocalDate, source: VitalsAdapter.Source): AgeProjection? {
    val profile = CoreWearerBody.read() ?: return null
    val snapshot = VitalsAdapter.ageSnapshot(profile.ageYears, profile.sex, source, date.toString()) ?: return null
    val output = CoreAgeLess.parse(snapshot.wire) ?: return null
    val from = date.minusDays(HealthspanCopy.AGE_WINDOW_DAYS - 1L)
    val nights = CoreRead.seriesResult(CoreRead.Metric.SleepMinutes, from.toString(), date.toString()).valueOrNull()
        ?.filter { !it.isOpen && it.value.isFinite() && it.value > 0 }
    return AgeProjection(profile, snapshot.example, output, nights)
}

@Composable
fun HealthspanScreen(
    onBack: () -> Unit,
    onOpenMetric: ((GooseMetricKey, GooseChartRange) -> Unit)? = null,
    modifier: Modifier = Modifier,
    selectedDate: LocalDate = com.noop.biohack.logicalDayNow(),
) {
    val context = LocalContext.current.applicationContext
    val source = rememberVitalsSource()
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    var attempt by remember { mutableIntStateOf(0) }
    key(source, selectedDate, revision, attempt) {
        var loading by remember { mutableStateOf(true) }
        val projection by produceState<AgeProjection?>(null) {
            try {
                if (source.canRead) {
                    if (!source.sample) TrendsAndPhysiologyStore.openCoreRead(context)
                    value = withContext(Dispatchers.IO) {
                        TrendsAndPhysiologyStore.withReaderScope { ageProjection(selectedDate, source) }
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                value = null
            } finally {
                loading = false
            }
        }
        Box(modifier) {
            VitalsScaffold("Healthspan", onBack) {
                val age = projection
                if (age == null) {
                    GooseState(StateSpec(kind = StateSpec.Kind.StatusBanner, message = when {
                        loading -> "Reading Healthspan…"
                        !source.canRead -> "Healthspan is unavailable in this session."
                        else -> "Healthspan could not be read."
                    }, action = if (!loading && source.canRead) Action("healthspan_retry", "Try again") else null,
                        status = StateSpec.Status.Warning)) { attempt++ }
                } else {
                    HealthspanPage(age.page(selectedDate, source.sample, onOpenMetric != null)) {
                        onOpenMetric?.invoke(GooseMetricKey.valueOf(it.metric), GooseChartRange.D90)
                    }
                }
            }
        }
    }
}

@Composable
private fun AgeProjection.page(date: LocalDate, sample: Boolean, links: Boolean): HealthspanRead {
    val current = date.toString() == output.today
    val week = output.weeks.lastOrNull {
        it.day <= date.toString() && (if (current) output.gapNights == null else it.day <= date.minusDays(6).toString())
    }
    val measured = week?.domains.orEmpty().flatMap { it.measures }
    val imported = nights?.count { it.source == "imported" }
    val recorded = nights?.takeIf { list -> list.all { it.source != null } }?.count { it.source == "strap" }
    val count = measured.firstOrNull { it.component == "sleepDuration" }?.count
        ?: output.gapNights?.takeIf { current } ?: recorded
    val ask = GooseFormatter.enterDetails(output.missing)
    val detail = buildList {
        when {
            example != null -> {
                add("Sample estimate from ${example.measures.size} example measurements. This is separate from recorded nights.")
                add("Pace · ${HealthspanCopy.two(example.pace)} years per year")
            }
            week != null -> {
                add((if (week.provisional) "Provisional estimate" else "Estimate") + " · Week of " + week.day)
                week.pace?.takeIf(Double::isFinite)?.let { add("Pace · ${HealthspanCopy.two(it)} years per year") }
            }
            ask != null -> add(ask)
            else -> add("No estimate. Body age needs ${HealthspanCopy.MIN_NIGHTS} recorded nights and enough activity and resting heart rate readings.")
        }
        if (imported != null && imported > 0) add("$imported imported nights do not count.")
    }.joinToString("\n")
    val rows = mutableListOf<VitalLine>()
    for ((component, value) in example?.measures.orEmpty()) {
        rows += VitalLine(HealthspanCopy.component(component), HealthspanCopy.measure(component, value),
            if (value == null) "Not measured" else "Sample input")
    }
    if (example == null) for (measure in measured) {
        val basis = when (measure.component) { "strength" -> "sessions"; "vo2max" -> "readings"; else -> "days" }
        rows += VitalLine(
            HealthspanCopy.component(measure.component), HealthspanCopy.measure(measure.component, measure.value),
            if (measure.value == null) "Not measured" else measure.count?.let { "$it $basis" } ?: "Count unavailable",
            metric = GooseMetricKey.forHealthspanComponent(measure.component)?.name?.takeIf { links },
        )
    }
    if (week == null && example == null) rows += VitalLine("Sleep history", nights?.let { "${it.size} nights" } ?: DASH,
        if (nights == null) "Count unavailable" else "Finished nights · Includes imports",
        metric = GooseMetricKey.SleepMinutes.name.takeIf { links })
    profile.weightKg?.let { rows += VitalLine("Weight", GooseMetricKey.Weight.formatValue(it), "From Profile") }
    return HealthspanRead(
        source = if (example != null) "Sample · Example measurements · $date"
            else (if (sample) "Sample · " else "") + "Profile and recorded history · " + date,
        isExample = example != null,
        age = (example?.age ?: week?.age)?.takeIf(Double::isFinite)?.let(HealthspanCopy::one),
        profileAge = example?.actualAge ?: profile.ageYears, detail = detail, nights = count, needed = HealthspanCopy.MIN_NIGHTS, rows = rows,
    )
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
    gap: ScoreGap = ScoreGap(),
) {
    val colors = GooseTheme.colors
    val dates = rememberGooseDateFormats()
    val listState = rememberLazyListState()
    val ageless = data?.ageless
    val weeks = ageless?.weeks.orEmpty()
    val latest = weeks.lastOrNull()
    var range by rememberSaveable { mutableStateOf("12") }
    val shown = remember(weeks, range) { windowWeeks(weeks, range) }
    val slots = remember(shown) { ageSlots(shown) }
    var selected by remember(slots) { mutableStateOf<Int?>(null) }
    var drawerOpen by rememberSaveable { mutableStateOf(false) }
    var drawerMode by rememberSaveable { mutableStateOf(HealthspanDrawerMode.History) }

    val selectedSlot = selected?.let { slots.getOrNull(it) }?.takeIf { it !== slots.lastOrNull() }
    val activeWeek = if (selectedSlot != null) selectedSlot.week else latest
    val isSelectedGap = selectedSlot != null && selectedSlot.week == null
    val previousWeek = activeWeek?.let { active ->
        val idx = weeks.indexOf(active)
        if (idx > 0) weeks[idx - 1] else null
    }

    val openDrawer: (HealthspanDrawerMode) -> Unit = { mode ->
        drawerMode = mode
        drawerOpen = true
    }

    val gapNights = ageless?.gapNights
    val declined = gapNights != null && gapNights >= HealthspanCopy.MIN_NIGHTS && ageless?.gapMissing?.isEmpty() == true
    // With a detail missing there is no age at all, however many nights there are.
    val askFor = GooseFormatter.enterDetails(ageless?.missing.orEmpty())
    val rawPace = activeWeek?.pace?.takeIf { it.isFinite() }
    val paceClassLabel = HealthspanCopy.paceClass(activeWeek?.paceClass)

    val paceSignal = when {
        activeWeek == null -> if (data != null && ageless == null) Signal.Danger else Signal.Neutral
        rawPace != null -> when (activeWeek.paceClass) {
            "reversing", "slowing" -> Signal.Recovery
            "accelerating" -> Signal.Warning
            else -> Signal.Neutral
        }
        HealthspanCopy.sign(activeWeek.delta) == -1 -> Signal.Recovery
        HealthspanCopy.sign(activeWeek.delta) == 1 -> Signal.Warning
        else -> Signal.Neutral
    }
    val roundedHealthspanAge = activeWeek?.age?.takeIf { it.isFinite() }?.let { round(it * 10.0) / 10.0 }
    val roundedActualAge = activeWeek?.actualAge?.takeIf { it.isFinite() }?.let { round(it * 10.0) / 10.0 }
    // Single authoritative delta derived from the displayed rounded ages so scale readout, thumb position,
    // and subtitle ("-1.8 y vs chronological") can never drift apart due to IEEE-754 truncation.
    val canonicalDeltaYears = if (roundedHealthspanAge != null && roundedActualAge != null) {
        round((roundedHealthspanAge - roundedActualAge) * 10.0) / 10.0
    } else {
        activeWeek?.delta?.takeIf { it.isFinite() }?.let { round(it * 10.0) / 10.0 }
    }

    val ageDeltaSignal = canonicalDeltaYears?.let {
        when (HealthspanCopy.sign(it)) {
            -1 -> Signal.Recovery
            1 -> Signal.Warning
            else -> Signal.Neutral
        }
    } ?: Signal.Neutral

    val headerEyebrow = when {
        selectedSlot != null -> stringResource(R.string.healthspan_selected_week, dates.dayMonth(selectedSlot.day))
        activeWeek != null -> stringResource(R.string.healthspan_week_ending, dayMonth(activeWeek.day, dates))
        data == null -> stringResource(R.string.healthspan_kicker)
        ageless == null -> stringResource(R.string.healthspan_could_not_load)
        declined || askFor != null -> stringResource(R.string.healthspan_kicker)
        else -> stringResource(R.string.healthspan_building)
    }

    val headerStatus = when {
        activeWeek != null -> {
            val statusMode = stringResource(if (activeWeek.provisional) R.string.healthspan_provisional else R.string.healthspan_modelled)
            when {
                paceClassLabel != null && activeWeek.provisional -> "$paceClassLabel · $statusMode"
                paceClassLabel != null -> paceClassLabel
                else -> statusMode
            }
        }
        isSelectedGap -> DASH
        data == null -> stringResource(R.string.healthspan_reading)
        ageless == null -> stringResource(R.string.healthspan_unavailable_status)
        askFor != null -> DASH
        declined -> stringResource(R.string.healthspan_paused_status)
        gapNights != null -> "$gapNights/${HealthspanCopy.MIN_NIGHTS} nights"
        else -> stringResource(R.string.healthspan_building)
    }

    val dialSubtitle = when {
        activeWeek != null && rawPace != null -> if (activeWeek.provisional) {
            stringResource(R.string.healthspan_dial_provisional, activeWeek.coveredDays, HealthspanCopy.AGE_WINDOW_DAYS)
        } else {
            stringResource(R.string.healthspan_dial_estimate, HealthspanCopy.PACE_WINDOW_DAYS)
        }
        activeWeek != null -> stringResource(R.string.healthspan_pace_needs, HealthspanCopy.MIN_PACE_NIGHTS, HealthspanCopy.PACE_WINDOW_DAYS)
        isSelectedGap -> stringResource(R.string.healthspan_gap_week)
        data == null -> stringResource(R.string.healthspan_reading)
        ageless == null -> stringResource(R.string.healthspan_unavailable_context)
        askFor != null -> askFor
        declined -> stringResource(R.string.healthspan_declined)
        gapNights != null -> stringResource(R.string.healthspan_building_count, gapNights, HealthspanCopy.MIN_NIGHTS)
        else -> stringResource(R.string.healthspan_building)
    }

    val comparisonEyebrow = if (activeWeek != null && activeWeek.provisional) {
        stringResource(R.string.healthspan_age_coverage_days, activeWeek.coveredDays, HealthspanCopy.AGE_WINDOW_DAYS)
    } else {
        stringResource(R.string.healthspan_age_name)
    }

    val comparisonStatus = when {
        canonicalDeltaYears != null -> {
            val sign = HealthspanCopy.sign(canonicalDeltaYears)
            if (sign == 0) stringResource(R.string.healthspan_age_even)
            else stringResource(R.string.healthspan_age_delta_chronological, HealthspanCopy.signedYears(canonicalDeltaYears))
        }
        isSelectedGap -> stringResource(R.string.healthspan_gap_week)
        data == null -> stringResource(R.string.healthspan_reading)
        ageless == null -> stringResource(R.string.healthspan_unavailable_readout)
        askFor != null -> askFor
        ageless.gapMissing.isNotEmpty() ->
            stringResource(R.string.healthspan_needs, ageless.gapMissing.map { c -> HealthspanCopy.component(c) }.joinToString(", "))
        else -> stringResource(R.string.healthspan_age_line_starts)
    }

    val paceValueText = rawPace?.let { HealthspanCopy.two(it) } ?: DASH

    GooseScreen(
        mode = ScreenMode.Instrument,
        listState = listState,
        modifier = modifier,
    ) {
        item(key = "hs_top_bar") {
            Box(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                GooseBar(
                    mode = BarMode.Top(back = Action("back", "Back")),
                    title = Core14Type.Title(stringResource(R.string.healthspan_title), "", 22, maxLines = 1, softWrap = true),
                    leading = {},
                    trailing = {
                        GooseCoreActionPill(
                            label = stringResource(R.string.healthspan_history_door),
                            onClick = { openDrawer(HealthspanDrawerMode.History) },
                        )
                    },
                ) { ev ->
                    if (ev.command == Event.Command.Pop || ev.command == Event.Command.Dismiss) onBack()
                }
            }
            ScoreGapNotice(gap)
        }
        item(key = "hs_hero") {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                GooseSurface(
                    tier = Tier.Instrument,
                    wash = Wash.Hero(paceSignal),
                    cornerMark = false,
                    modifier = Modifier.testTag(HEALTHSPAN_HERO_TAG),
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            CoreText(headerEyebrow, size = 13, color = colors.contentSecondary)
                            CoreText(headerStatus, size = 12, color = colors.signal(paceSignal))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                            GooseNumeral(
                                value = paceValueText,
                                unit = "×",
                                type = Core14Type.Focal(56),
                                spoken = "${stringResource(R.string.healthspan_pace_title)} $paceValueText",
                            )
                            Column(horizontalAlignment = Alignment.End) {
                                CoreText(stringResource(R.string.healthspan_pace_title), size = 13, color = colors.contentPrimary)
                                CoreText(dialSubtitle, size = 12, color = colors.contentSecondary)
                            }
                        }
                        Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                            Box(Modifier.fillMaxWidth().padding(GooseSpacing.S8)) {
                                GooseMeter(
                                    MeterSpec(
                                        mode = MeterSpec.Mode.Led,
                                        samples = listOf((rawPace ?: 0.5).coerceIn(0.5, 1.5)),
                                        domain = 0.5..1.5,
                                        signal = paceSignal,
                                        spoken = "${stringResource(R.string.healthspan_pace_title)} $paceValueText",
                                        pips = 24,
                                    ),
                                )
                            }
                        }
                        HealthspanDeltaRuler(
                            deltaYears = canonicalDeltaYears?.toFloat(),
                            spoken = comparisonStatus,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            verticalAlignment = Alignment.Top,
                        ) {
                            CoreText(comparisonEyebrow, size = 12, color = colors.contentSecondary, maxLines = 1)
                            CoreText(
                                comparisonStatus,
                                size = 12,
                                tabular = true,
                                color = if (activeWeek != null) colors.signal(ageDeltaSignal) else colors.contentSecondary,
                                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (activeWeek != null && activeWeek.age.isFinite() && activeWeek.actualAge.isFinite()) {
                            val baselineMax = maxOf(activeWeek.age, activeWeek.actualAge, 1.0) / 0.85
                            GooseCoreNavRow(
                                title = stringResource(R.string.healthspan_age_name),
                                valueText = "${HealthspanCopy.one(activeWeek.age)} yr",
                            )
                            GooseMeter(
                                MeterSpec(
                                    mode = MeterSpec.Mode.Track,
                                    samples = listOf((activeWeek.age / baselineMax).coerceIn(0.05, 1.0)),
                                    domain = 0.0..1.0,
                                    signal = ageDeltaSignal,
                                    spoken = "${HealthspanCopy.one(activeWeek.age)} years healthspan age",
                                ),
                            )
                            GooseCoreNavRow(
                                title = "Actual age",
                                valueText = "${HealthspanCopy.one(activeWeek.actualAge)} yr",
                            )
                            GooseMeter(
                                MeterSpec(
                                    mode = MeterSpec.Mode.Track,
                                    samples = listOf((activeWeek.actualAge / baselineMax).coerceIn(0.05, 1.0)),
                                    domain = 0.0..1.0,
                                    signal = Signal.Neutral,
                                    spoken = "${HealthspanCopy.one(activeWeek.actualAge)} years chronological age",
                                ),
                            )
                        }
                    }
                }
            }
        }
        item(key = "hs_bento") {
            HealthspanBentoLine(
                data = data,
                ageless = ageless,
                week = activeWeek,
                isSelectedGap = isSelectedGap,
                onOpenDrawer = openDrawer,
                onRetry = onRetry,
            )
        }
    }

    if (drawerOpen) {
        GooseModalDrawer(
            title = stringResource(R.string.healthspan_history_title),
            subtitle = stringResource(R.string.healthspan_drawer_hint),
            onDismiss = { drawerOpen = false },
        ) {
            GooseCoreTabRow(
                items = listOf(
                    HealthspanDrawerMode.History to stringResource(R.string.healthspan_history_tab),
                    HealthspanDrawerMode.Drivers to stringResource(R.string.healthspan_drivers_tab),
                    HealthspanDrawerMode.Rhythm to stringResource(R.string.healthspan_rhythm_tab),
                ),
                selected = drawerMode,
                onSelect = { drawerMode = it },
                modifier = Modifier.fillMaxWidth(),
            )
            when (drawerMode) {
                HealthspanDrawerMode.History -> AgeHistoryContent(
                    data = data,
                    ageless = ageless,
                    shown = shown,
                    slots = slots,
                    week = activeWeek,
                    previousWeek = previousWeek,
                    selectedSlot = selectedSlot,
                    isSelectedGap = isSelectedGap,
                    range = range,
                    onRange = { range = it },
                    onSelect = { selected = it },
                    dates = dates,
                    onRetry = onRetry,
                )
                HealthspanDrawerMode.Drivers -> DriversContent(
                    data = data,
                    ageless = ageless,
                    week = activeWeek,
                    isSelectedGap = isSelectedGap,
                    onOpenMetric = { key, chartRange ->
                        drawerOpen = false
                        onOpenMetric?.invoke(key, chartRange)
                    },
                    onRetry = onRetry,
                )
                HealthspanDrawerMode.Rhythm -> RhythmContent(
                    rhythm = data?.rhythm,
                    dates = dates,
                    onRetry = onRetry,
                )
            }
        }
    }
}

/**
 * Single-source-of-truth `-3..+3` ruler and slider bar for Healthspan delta years.
 * Computes `frac = ((deltaYears + 3f) / 6f).coerceIn(0f, 1f)` ONCE so the yellow numeric callout,
 * vertical tick mark, slider fill, and downward triangle thumb share the exact same X coordinate.
 */
@Composable
private fun HealthspanDeltaRuler(
    deltaYears: Float?,
    spoken: String,
    modifier: Modifier = Modifier,
) {
    val calloutText = if (deltaYears != null && deltaYears.isFinite()) {
        HealthspanCopy.signedYears(deltaYears.toDouble()).substringBefore('\u00A0').trim()
    } else null
    GooseHealthspanDeltaRuler(
        deltaYears = deltaYears,
        calloutText = calloutText,
        spoken = spoken,
        modifier = modifier,
    )
}

private fun dayMonth(day: String, dates: GooseDateFormats): String =
    runCatching { dates.dayMonth(LocalDate.parse(day)) }.getOrDefault(day)

@Composable
private fun HealthspanBentoLine(
    data: HealthspanData?,
    ageless: CoreAgeLess.Output?,
    week: CoreAgeLess.Week?,
    isSelectedGap: Boolean,
    onOpenDrawer: (HealthspanDrawerMode) -> Unit,
    onRetry: () -> Unit,
) {
    val dates = rememberGooseDateFormats()
    val firstContent: @Composable () -> Unit = {
        when {
            data == null -> HealthspanBentoMetric(stringResource(R.string.healthspan_top_drivers), stringResource(R.string.healthspan_reading), DASH, null) {}
            ageless == null -> HealthspanBentoMetric(
                stringResource(R.string.healthspan_could_not_load),
                stringResource(R.string.healthspan_unavailable_readout),
                stringResource(R.string.healthspan_retry),
                null,
                onRetry,
            )
            week == null && isSelectedGap -> HealthspanBentoMetric(
                stringResource(R.string.healthspan_selected_week_title),
                stringResource(R.string.healthspan_gap_week),
                DASH,
                null,
            ) { onOpenDrawer(HealthspanDrawerMode.History) }
            week == null -> {
                val gapNights = ageless.gapNights
                val sub = GooseFormatter.enterDetails(ageless.missing) ?: if (ageless.gapMissing.isNotEmpty()) {
                    stringResource(R.string.healthspan_needs, ageless.gapMissing.map { HealthspanCopy.component(it) }.joinToString(", "))
                } else {
                    stringResource(R.string.healthspan_age_window, HealthspanCopy.AGE_WINDOW_DAYS)
                }
                HealthspanBentoMetric(
                    title = stringResource(R.string.healthspan_age_coverage),
                    subtitle = sub,
                    value = gapNights?.let { "$it/${HealthspanCopy.MIN_NIGHTS} nights" } ?: DASH,
                    fraction = gapNights?.let { (it.toDouble() / HealthspanCopy.MIN_NIGHTS).coerceIn(0.0, 1.0) },
                ) { onOpenDrawer(HealthspanDrawerMode.History) }
            }
            else -> {
                val measures = week.domains.flatMap { it.measures }.sortedByDescending { it.years?.let(::abs) ?: -1.0 }
                val measured = measures.filter { it.value != null }
                val topDriver = measured.firstOrNull()
                val measuredLabels = measured.take(2).map { m ->
                    "${HealthspanCopy.component(m.component)} ${HealthspanCopy.measure(m.component, m.value)}"
                }
                val sub = if (measuredLabels.isNotEmpty()) measuredLabels.joinToString(" · ") else stringResource(R.string.healthspan_not_measured)
                HealthspanBentoMetric(
                    title = stringResource(R.string.healthspan_top_drivers),
                    subtitle = sub,
                    value = topDriver?.let { HealthspanCopy.signedYears(it.years) } ?: DASH,
                    fraction = null,
                ) { onOpenDrawer(HealthspanDrawerMode.Drivers) }
            }
        }
    }

    val secondContent: @Composable () -> Unit = {
        val rhythm = data?.rhythm
        val strength = week?.domains?.flatMap { it.measures }?.find { it.component == "strength" }
        when {
            strength != null -> {
                val ratio = when {
                    strength.value != null && strength.value.isFinite() && strength.target != null && strength.target.isFinite() && strength.target > 0 ->
                        (strength.value / strength.target).coerceIn(0.0, 1.0)
                    strength.position != null && strength.position.isFinite() -> strength.position.coerceIn(0.0, 1.0)
                    else -> 0.0
                }
                val valStr = strength.value?.takeIf { it.isFinite() }?.let {
                    NumberFormat.getIntegerInstance(Locale.getDefault()).format(round(it).toLong()) + " min/wk"
                } ?: DASH
                val sub = strength.target?.let {
                    stringResource(R.string.healthspan_target, HealthspanCopy.measure("strength", it))
                } ?: HealthspanCopy.signedYears(strength.years)
                HealthspanBentoMetric(HealthspanCopy.component("strength"), sub, valStr, ratio) {
                    onOpenDrawer(HealthspanDrawerMode.Drivers)
                }
            }
            data == null -> HealthspanBentoMetric(stringResource(R.string.healthspan_rhythm_title), stringResource(R.string.healthspan_rhythm_reading), DASH, null) {}
            rhythm == null -> HealthspanBentoMetric(stringResource(R.string.healthspan_rhythm_title), stringResource(R.string.healthspan_rhythm_unavailable), DASH, null, onRetry)
            rhythm.state == "collecting" -> {
                val hours = rhythm.collectedHours ?: 0.0
                HealthspanBentoMetric(
                    title = stringResource(R.string.healthspan_rhythm_title),
                    subtitle = stringResource(R.string.healthspan_rhythm_collecting),
                    value = "${HealthspanCopy.one(hours)} / ${HealthspanCopy.RHYTHM_WEAR_HOURS} h",
                    fraction = (hours / HealthspanCopy.RHYTHM_WEAR_HOURS).coerceIn(0.0, 1.0),
                ) { onOpenDrawer(HealthspanDrawerMode.Rhythm) }
            }
            rhythm.state != "reading" -> HealthspanBentoMetric(
                title = stringResource(R.string.healthspan_rhythm_title),
                subtitle = stringResource(R.string.healthspan_rhythm_none),
                value = DASH,
                fraction = null,
            ) { onOpenDrawer(HealthspanDrawerMode.Rhythm) }
            else -> {
                val span = busiestAndQuietest(rhythm.hourly)
                val hourSpan = span?.let {
                    stringResource(R.string.healthspan_hour_span, dates.hourLabel(it.first), dates.hourLabel((it.first + 1) % 24))
                }
                HealthspanBentoMetric(
                    title = stringResource(R.string.healthspan_rhythm_title),
                    subtitle = hourSpan?.let { "${stringResource(R.string.healthspan_busiest)} · $it" } ?: rhythm.daySentence.orEmpty(),
                    value = HealthspanCopy.signedYears(rhythm.advance),
                    fraction = null,
                ) { onOpenDrawer(HealthspanDrawerMode.Rhythm) }
            }
        }
    }

    GooseBentoPair(
        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        first = firstContent,
        second = secondContent,
    )
}

@Composable
private fun HealthspanBentoMetric(
    title: String,
    subtitle: String,
    value: String,
    fraction: Double?,
    onClick: () -> Unit,
) {
    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
        Column(Modifier.fillMaxWidth().padding(bottom = GooseSpacing.S8)) {
            GooseCoreNavRow(title = title, subtitle = subtitle, valueText = value, onClick = onClick)
            fraction?.let { f ->
                Box(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                    GooseMeter(
                        MeterSpec(
                            mode = MeterSpec.Mode.Track,
                            samples = listOf(f),
                            domain = 0.0..1.0,
                            signal = Signal.Recovery,
                            spoken = "$title $value",
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun AgeHistoryContent(
    data: HealthspanData?,
    ageless: CoreAgeLess.Output?,
    shown: List<CoreAgeLess.Week>,
    slots: List<AgeSlot>,
    week: CoreAgeLess.Week?,
    previousWeek: CoreAgeLess.Week?,
    selectedSlot: AgeSlot?,
    isSelectedGap: Boolean,
    range: String,
    onRange: (String) -> Unit,
    onSelect: (Int?) -> Unit,
    dates: GooseDateFormats,
    onRetry: () -> Unit,
) {
    val colors = GooseTheme.colors
    if (data == null) {
        CoreText(
            stringResource(R.string.healthspan_reading),
            size = 12,
            color = colors.contentSecondary,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        )
        return
    }
    if (ageless == null) {
        GooseState(
            StateSpec(
                kind = StateSpec.Kind.ErrorRetry,
                message = "${stringResource(R.string.healthspan_could_not_load)} · ${stringResource(R.string.healthspan_unavailable_readout)}",
                action = Action("hs_retry", stringResource(R.string.healthspan_retry)),
            ),
        ) { onRetry() }
        return
    }

    val gapNights = ageless.gapNights
    val declined = gapNights != null && gapNights >= HealthspanCopy.MIN_NIGHTS && ageless.gapMissing.isEmpty()

    if (ageless.weeks.size >= 2) {
        GooseCoreTabRow(
            items = listOf(
                "12" to stringResource(R.string.healthspan_tab_12),
                "26" to stringResource(R.string.healthspan_tab_26),
                "all" to stringResource(R.string.healthspan_tab_all),
            ),
            selected = range,
            onSelect = onRange,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        )
    }

    if (slots.isEmpty()) {
        val askFor = GooseFormatter.enterDetails(ageless.missing)
        val reason = when {
            askFor != null -> askFor
            declined -> stringResource(R.string.healthspan_declined)
            ageless.gapMissing.isNotEmpty() ->
                stringResource(R.string.healthspan_needs, ageless.gapMissing.map { c -> HealthspanCopy.component(c) }.joinToString(", "))
            gapNights != null -> stringResource(R.string.healthspan_building_count, gapNights, HealthspanCopy.MIN_NIGHTS)
            else -> stringResource(R.string.healthspan_age_line_starts)
        }
        CoreText(
            stringResource(R.string.healthspan_no_age_line),
            size = 14,
            color = colors.contentPrimary,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
        )
        CoreText(
            reason,
            size = 12,
            color = colors.contentSecondary,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
        )
    } else {
        val ageSamples = slots.map { s ->
            PlotSpec.Sample(s.day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), s.week?.age)
        }
        val actualSamples = slots.map { s ->
            PlotSpec.Sample(s.day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), s.week?.actualAge)
        }
        val vals = (ageSamples + actualSamples).mapNotNull { it.value }
        val lo = (vals.minOrNull() ?: 20.0) - 2.0
        val hi = (vals.maxOrNull() ?: 60.0) + 2.0
        val domain = ageSamples.first().epochMs..ageSamples.last().epochMs.coerceAtLeast(ageSamples.first().epochMs + 86_400_000L)
        val cursorEpoch = selectedSlot?.day?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli()
        Core21GraphWell(
            modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
            recessed = true,
        ) {
            GoosePlot(
                model = PlotSpec(
                    id = "healthspan_age_history",
                    mode = PlotSpec.Mode.Line,
                    domain = domain,
                    values = lo..hi.coerceAtLeast(lo + 4.0),
                    lanes = listOf(
                        PlotSpec.Lane("hs_age", Signal.Recovery, ageSamples, endpoint = true),
                        PlotSpec.Lane("hs_actual", Signal.Neutral, actualSamples, dashed = true),
                    ),
                    cursor = cursorEpoch,
                    pinCursorOnRelease = true,
                    axisFormat = PlotSpec.AxisFormat.CalendarDays,
                    spoken = stringResource(R.string.healthspan_age_name),
                ),
                modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S4).testTag("healthspan_age_history_plot"),
                twin = {},
            ) { ev ->
                if (ev.command is Event.Command.Scrub) {
                    val ms = ev.command.epochMs
                    if (ms == null) {
                        onSelect(null)
                    } else {
                        val idx = ageSamples.indices.minByOrNull { abs(ageSamples[it].epochMs - ms) }
                        onSelect(idx)
                    }
                }
            }
        }
        CoreText(
            stringResource(R.string.healthspan_line_legend),
            size = 12,
            color = colors.contentSecondary,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
        )
        if (selectedSlot != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoreText(
                    stringResource(R.string.healthspan_selected_week, dates.dayMonth(selectedSlot.day)),
                    size = 12,
                    color = colors.contentSecondary,
                    modifier = Modifier.weight(1f).padding(end = GooseSpacing.S8),
                )
                GooseCoreActionPill(
                    label = "${stringResource(R.string.healthspan_latest)} ›",
                    onClick = { onSelect(null) },
                )
            }
        } else if (week != null) {
            CoreText(
                stringResource(R.string.healthspan_latest_week, dayMonth(week.day, dates)),
                size = 12,
                color = colors.contentSecondary,
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
            )
        }
    }

    if (isSelectedGap) {
        CoreText(
            stringResource(R.string.healthspan_gap_week),
            size = 12,
            color = colors.contentSecondary,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        )
    }

    if (week != null) {
        val measured = week.domains.sumOf { d -> d.measures.count { it.value != null } }
        val coverageText = if (week.provisional) {
            stringResource(R.string.healthspan_source_provisional, week.coveredDays, HealthspanCopy.AGE_WINDOW_DAYS)
        } else {
            stringResource(R.string.healthspan_source_full, measured, week.coveredDays, HealthspanCopy.AGE_WINDOW_DAYS)
        }
        CoreText(
            coverageText,
            size = 12,
            color = colors.contentSecondary,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        )
        PaceDetails(week = week, previous = previousWeek, dates = dates)
    } else {
        CoreText(
            stringResource(R.string.healthspan_source),
            size = 12,
            color = colors.contentTertiary,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        )
    }
}

@Composable
private fun PaceDetails(week: CoreAgeLess.Week, previous: CoreAgeLess.Week?, dates: GooseDateFormats) {
    val pace = week.pace?.takeIf { it.isFinite() }
    val className = HealthspanCopy.paceClass(week.paceClass)
    val paceText = pace?.let { stringResource(R.string.healthspan_pace_value, HealthspanCopy.two(it)) }
    val trailing = paceText?.let { p -> className?.let { stringResource(R.string.healthspan_pace_trailing, p, it) } ?: p }

    GooseCoreNavRow(
        title = stringResource(R.string.healthspan_pace_title),
        valueText = trailing,
    )
    if (pace == null) {
        GooseCoreNavRow(
            title = stringResource(R.string.healthspan_pace_building),
            subtitle = stringResource(R.string.healthspan_pace_needs, HealthspanCopy.MIN_PACE_NIGHTS, HealthspanCopy.PACE_WINDOW_DAYS),
        )
        return
    }
    Box(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
        GooseMeter(
            MeterSpec(
                mode = MeterSpec.Mode.Track,
                samples = listOf(HealthspanCopy.meter(pace).toDouble()),
                domain = 0.0..1.0,
                signal = when {
                    week.provisional -> Signal.Neutral
                    week.paceClass == "reversing" || week.paceClass == "slowing" -> Signal.Recovery
                    week.paceClass == "accelerating" -> Signal.Warning
                    else -> Signal.Neutral
                },
                spoken = "${stringResource(R.string.healthspan_pace_title)} ${paceText ?: ""}",
            ),
        )
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge), horizontalArrangement = Arrangement.SpaceBetween) {
        CoreText(stringResource(R.string.healthspan_pace_low_end), size = 11, color = GooseTheme.colors.contentSecondary)
        CoreText(stringResource(R.string.healthspan_pace_mid), size = 11, color = GooseTheme.colors.contentSecondary)
        CoreText(stringResource(R.string.healthspan_pace_high_end), size = 11, color = GooseTheme.colors.contentSecondary)
    }
    CoreText(
        stringResource(R.string.healthspan_pace_legend, HealthspanCopy.two(HealthspanCopy.STEADY_LOW), HealthspanCopy.two(HealthspanCopy.STEADY_HIGH)),
        size = 12,
        color = GooseTheme.colors.contentSecondary,
        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    )
    CoreText(
        stringResource(R.string.healthspan_pace_window, HealthspanCopy.PACE_WINDOW_DAYS),
        size = 12,
        color = GooseTheme.colors.contentSecondary,
        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    )
    previous?.pace?.takeIf { it.isFinite() }?.let {
        GooseCoreNavRow(
            title = stringResource(R.string.healthspan_pace_last_week, dayMonth(previous.day, dates)),
            valueText = stringResource(R.string.healthspan_pace_value, HealthspanCopy.two(it)),
        )
    }
    week.projectedAge?.takeIf { it.isFinite() }?.let {
        GooseCoreNavRow(
            title = stringResource(R.string.healthspan_six_months),
            valueText = stringResource(R.string.healthspan_years_value, HealthspanCopy.one(it)),
        )
    }
}

@Composable
private fun DriversContent(
    data: HealthspanData?,
    ageless: CoreAgeLess.Output?,
    week: CoreAgeLess.Week?,
    isSelectedGap: Boolean,
    onOpenMetric: ((GooseMetricKey, GooseChartRange) -> Unit)?,
    onRetry: () -> Unit,
) {
    val colors = GooseTheme.colors
    if (data == null) {
        CoreText(
            stringResource(R.string.healthspan_reading),
            size = 12,
            color = colors.contentSecondary,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        )
        return
    }
    if (ageless == null) {
        GooseState(
            StateSpec(
                kind = StateSpec.Kind.ErrorRetry,
                message = "${stringResource(R.string.healthspan_could_not_load)} · ${stringResource(R.string.healthspan_unavailable_readout)}",
                action = Action("drivers_retry", stringResource(R.string.healthspan_retry)),
            ),
        ) { onRetry() }
        return
    }
    if (week == null) {
        val gapNights = ageless.gapNights
        val title = if (isSelectedGap) stringResource(R.string.healthspan_gap_week) else stringResource(R.string.healthspan_no_age_line)
        val reason = when {
            isSelectedGap -> ""
            ageless.missing.isNotEmpty() -> GooseFormatter.enterDetails(ageless.missing).orEmpty()
            ageless.gapMissing.isNotEmpty() ->
                stringResource(R.string.healthspan_needs, ageless.gapMissing.map { c -> HealthspanCopy.component(c) }.joinToString(", "))
            gapNights != null -> stringResource(R.string.healthspan_building_count, gapNights, HealthspanCopy.MIN_NIGHTS)
            else -> stringResource(R.string.healthspan_age_line_starts)
        }
        GooseState(StateSpec(StateSpec.Kind.Empty, message = listOfNotNull(title, reason.ifBlank { null }).joinToString(" · "))) {}
        return
    }

    var all by rememberSaveable { mutableStateOf(false) }
    val measures = week.domains.flatMap { it.measures }.sortedByDescending { it.years?.let(::abs) ?: -1.0 }
    val maxAbs = measures.mapNotNull { it.years?.let(::abs) }.maxOrNull()?.takeIf { it > 0 } ?: 1.0
    val shown = if (all) measures else measures.take(5)
    if (measures.size > 5) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Measure the action at its natural width. The title can wrap on narrow screens.
            CoreText(stringResource(R.string.healthspan_drivers_title, measures.size), modifier = Modifier.weight(1f),
                size = 13, color = colors.contentSecondary)
            GooseCoreActionPill(
                label = if (all) stringResource(R.string.healthspan_drivers_fewer) else stringResource(R.string.healthspan_drivers_all, measures.size),
                onClick = { all = !all },
            )
        }
    }
    shown.forEachIndexed { i, m ->
        val metric = GooseMetricKey.forHealthspanComponent(m.component)
        val toTrends = if (metric != null && onOpenMetric != null) ({ onOpenMetric(metric, GooseChartRange.D90) }) else null
        val years = m.years
        val rounded = years == null || HealthspanCopy.one(abs(years)) == HealthspanCopy.one(0.0)
        GooseCoreNavRow(
            title = HealthspanCopy.component(m.component),
            subtitle = if (m.value == null) stringResource(R.string.healthspan_not_measured) else listOfNotNull(
                HealthspanCopy.measure(m.component, m.value),
                m.target?.let { stringResource(R.string.healthspan_target, HealthspanCopy.measure(m.component, it)) },
                HealthspanCopy.trend(m.trendRising, m.trendBetter),
            ).joinToString(" · "),
            valueText = HealthspanCopy.signedYears(years),
            chevron = toTrends != null,
            onClick = toTrends,
        )
        if (years != null) {
            val norm = ((years / maxAbs + 1.0) * 0.5).coerceIn(0.0, 1.0)
            Box(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                GooseMeter(
                    MeterSpec(
                        mode = MeterSpec.Mode.Track,
                        samples = listOf(norm),
                        domain = 0.0..1.0,
                        signal = when {
                            rounded -> Signal.Neutral
                            years < 0 -> Signal.Recovery
                            else -> Signal.Warning
                        },
                        spoken = "${HealthspanCopy.component(m.component)} ${HealthspanCopy.signedYears(years)}",
                    ),
                )
            }
        }
        week.levers.filter { it.component == m.component }.forEach { l ->
            GooseCoreNavRow(
                title = stringResource(R.string.healthspan_lever, HealthspanCopy.measure(l.component, l.current), HealthspanCopy.measure(l.component, l.next)),
                valueText = HealthspanCopy.signedYears(l.years),
            )
        }
    }
}

/** The hour with the most and the least movement in the engine's own `hourly` array: a selection, not a model. */
internal fun busiestAndQuietest(hourly: List<Double?>): Pair<Int, Int>? {
    val known = hourly.withIndex().filter { it.value != null && it.value!!.isFinite() }
    if (known.isEmpty()) return null
    return known.maxBy { it.value!! }.index to known.minBy { it.value!! }.index
}

@Composable
private fun RhythmContent(rhythm: CoreRhythmAge.Output?, dates: GooseDateFormats, onRetry: () -> Unit) {
    val colors = GooseTheme.colors
    when {
        rhythm == null -> GooseState(
            StateSpec(
                kind = StateSpec.Kind.ErrorRetry,
                message = "${stringResource(R.string.healthspan_rhythm_title)} · ${stringResource(R.string.healthspan_rhythm_unavailable)}",
                action = Action("rhythm_retry", stringResource(R.string.healthspan_retry)),
            ),
        ) { onRetry() }
        rhythm.state == "collecting" -> {
            val hours = rhythm.collectedHours ?: 0.0
            GooseCoreNavRow(
                title = stringResource(R.string.healthspan_rhythm_collecting),
                valueText = stringResource(
                    R.string.healthspan_rhythm_collecting_value,
                    HealthspanCopy.one(hours),
                    HealthspanCopy.RHYTHM_WEAR_HOURS,
                ),
            )
            Box(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                GooseMeter(
                    MeterSpec(
                        mode = MeterSpec.Mode.Track,
                        samples = listOf((hours / HealthspanCopy.RHYTHM_WEAR_HOURS).coerceIn(0.0, 1.0)),
                        domain = 0.0..1.0,
                        signal = Signal.Strain,
                        spoken = "${HealthspanCopy.one(hours)} hours collected",
                    ),
                )
            }
        }
        rhythm.state != "reading" -> CoreText(
            stringResource(R.string.healthspan_rhythm_none),
            size = 12,
            color = colors.contentSecondary,
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        )
        else -> {
            val hourlySamples = rhythm.hourly.mapIndexed { h, v -> PlotSpec.Sample(h * 3_600_000L, v) }
            val typicalSamples = rhythm.typical.mapIndexed { h, v -> PlotSpec.Sample(h * 3_600_000L, v) }
            val vals = (rhythm.hourly + rhythm.typical).filterNotNull().filter { it.isFinite() }
            val lo = vals.minOrNull() ?: 0.0
            val hi = vals.maxOrNull()?.let { if (it > lo) it else lo + 1.0 } ?: 1.0
            Core21GraphWell(
                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
                recessed = true,
            ) {
                GoosePlot(
                    model = PlotSpec(
                        id = "healthspan_rhythm",
                        mode = PlotSpec.Mode.Line,
                        domain = 0L..(23 * 3_600_000L),
                        values = lo..hi,
                        lanes = listOf(
                            PlotSpec.Lane("rhythm_hourly", Signal.Strain, hourlySamples, endpoint = true),
                            PlotSpec.Lane("rhythm_typical", Signal.Neutral, typicalSamples, dashed = true),
                        ),
                        axisFormat = PlotSpec.AxisFormat.RelativeHours(0L),
                        spoken = stringResource(R.string.healthspan_rhythm_series),
                        scrubEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S4),
                    twin = {},
                ) {}
            }
            val span = busiestAndQuietest(rhythm.hourly)
            val hourSpan: @Composable (Int) -> String = { h ->
                stringResource(R.string.healthspan_hour_span, dates.hourLabel(h), dates.hourLabel((h + 1) % 24))
            }
            Box(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                GooseCoreStatRow(
                    cells = listOfNotNull(
                        stringResource(R.string.healthspan_busiest) to (span?.let { hourSpan(it.first) } ?: DASH),
                        stringResource(R.string.healthspan_quietest) to (span?.let { hourSpan(it.second) } ?: DASH),
                        rhythm.advance?.takeIf { it.isFinite() }?.let {
                            stringResource(R.string.healthspan_rhythm_advance) to HealthspanCopy.signedYears(it)
                        },
                    ),
                )
            }
            rhythm.daySentence?.takeIf { it.isNotBlank() }?.let {
                CoreText(
                    it,
                    size = 14,
                    color = colors.contentPrimary,
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                )
            }
            rhythm.lever?.takeIf { it.isNotBlank() }?.let {
                CoreText(
                    it,
                    size = 12,
                    color = colors.signalLabActive,
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                )
            }
        }
    }
    if (rhythm != null && rhythm.history.size >= 2) {
        val hist = rhythm.history.map { it.second }
        val lo = hist.minOrNull() ?: 0.0
        val hi = hist.maxOrNull()?.let { if (it > lo) it else lo + 1.0 } ?: 1.0
        GooseCoreNavRow(
            title = stringResource(R.string.healthspan_past_readings),
            subtitle = stringResource(R.string.healthspan_past_days, rhythm.history.size),
        )
        Box(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
            GooseMeter(
                MeterSpec(
                    mode = MeterSpec.Mode.Spark,
                    samples = hist,
                    domain = lo..hi,
                    signal = Signal.Neutral,
                    spoken = stringResource(R.string.healthspan_past_readings),
                ),
            )
        }
    }
}
