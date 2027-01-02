package com.noop.ui.journal

import com.noop.biohack.format.GooseFormatter

import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CartesianProjection
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCoreTabRow
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.GoosePageTopBar
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GoosePlotSideInset
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.ScrubFeel
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.WeekEntryPage
import com.noop.ui.designsystem.goosePlotProjection
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.rememberPlotPin

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.noop.biohack.DoseEvent
import com.noop.data.NamedWeek
import com.noop.data.NamedWeekRange
import com.noop.data.NamedWeekSummary
import com.noop.data.WorkoutRow
import com.noop.domain.GooseLogic
import com.noop.domain.WorkoutEditing
import com.noop.ui.glossary.GooseGlossary
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class WeekLevel(
    val compoundId: String,
    val name: String,
    val points: List<Offset>,
    val peaks: Map<LocalDate, String>,
)

private val shortDate = DateTimeFormatter.ofPattern("MMM d", Locale.US)
internal val weekDayLabel: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
private val dayInitial = DateTimeFormatter.ofPattern("EEE")
private val dayTick = DateTimeFormatter.ofPattern("EEE d")

@Composable
internal fun NamedWeekHeader(
    title: String,
    selected: LocalDate,
    range: NamedWeekRange,
    today: LocalDate,
    onSelect: (LocalDate) -> Unit,
    onBack: () -> Unit,
) {
    GoosePageTopBar(
        title = title,
        subtitleDoor = namedWeekSubtitle(range),
        onBack = onBack,
        trailing = { NamedWeekArrows(selected, range, today, onSelect) },
    )
}

internal fun namedWeekSubtitle(range: NamedWeekRange): String {
    val sunday = range.monday.plusDays(6)
    return "${range.monday.format(shortDate)} – ${sunday.format(shortDate)} ${sunday.year}"
}

@Composable
internal fun NamedWeekArrows(
    selected: LocalDate,
    range: NamedWeekRange,
    today: LocalDate,
    onSelect: (LocalDate) -> Unit,
) {
    val sunday = range.monday.plusDays(6)
    val canAdvance = sunday < today
    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        GooseOrb(
            OrbSpec(OrbSpec.Kind.Action, "<", Action("week_prev", "Previous week")),
        ) { onSelect(selected.minusWeeks(1)) }
        GooseOrb(
            OrbSpec(OrbSpec.Kind.Action, ">", Action("week_next", "Next week", enabled = canAdvance)),
        ) { if (canAdvance) onSelect(minOf(today, selected.plusWeeks(1))) }
    }
}

@Composable
internal fun NamedWeekPanel(
    week: NamedWeek?,
    selected: LocalDate,
    today: LocalDate,
    substances: Boolean,
    onSelect: (LocalDate) -> Unit,
    onRetry: () -> Unit,
    history: Boolean,
    onHistory: (Boolean) -> Unit,
    target: ClosedFloatingPointRange<Double>? = null,
    levels: List<WeekLevel> = emptyList(),
    onOpenWorkout: ((WorkoutRow) -> Unit)? = null,
    onOpenDose: ((String) -> Unit)? = null,
) {
    val colors = GooseTheme.colors
    val tokens = GooseTheme.tokens
    GooseCoreTabRow(
        items = listOf(false to "Week", true to "8 weeks"),
        selected = history,
        onSelect = onHistory,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
    )
    if (week == null) {
        CoreText("Loading week…", Modifier.padding(GooseSpacing.S16), size = 13, color = colors.contentSecondary)
        return
    }
    if (history) {
        GooseSurface(
            tier = Tier.Slab,
            wash = Wash.None,
            cornerMark = false,
            modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
        ) {
            Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText(
                    if (substances) "ENTRIES AND NIGHT RHR" else "AVERAGE DAY STRAIN",
                    role = GooseType.TabularSmall,
                    color = colors.contentSecondary,
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                )
                for (item in week.history.asReversed()) {
                    val value = if (substances) {
                        if (week.dosesReadable) "${weekCount(item.doses, "entry", "entries")} · ${weekCount(item.loggedDays, "day")}" else "Entries unavailable"
                    } else {
                        "${GooseLogic.formatStrain(item.averageStrain)} · ${item.measuredDays}/7 days"
                    }
                    GooseCoreNavRow(
                        title = "${item.monday.format(shortDate)} – ${item.monday.plusDays(6).format(shortDate)}",
                        subtitle = if (substances) rhrSummary(item) else null,
                        valueText = value,
                        onClick = {
                            onHistory(false)
                            onSelect(minOf(today, item.monday.plusDays((selected.dayOfWeek.value - 1).toLong())))
                        },
                    )
                }
            }
        }
        return
    }

    val summary = week.history.last()
    val subtitle = if (substances) {
        if (week.dosesReadable) "${weekCount(summary.doses, "entry", "entries")} · ${weekCount(summary.loggedDays, "logged day")}" else "Entries unavailable"
    } else {
        "${GooseLogic.formatStrain(summary.averageStrain)} avg strain · ${summary.measuredDays} of 7 days"
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S8)) {
        CoreText(subtitle, size = 17, color = colors.contentPrimary)
        CoreText(
            if (substances) {
                rhrSummary(summary)
            } else {
                week.reference?.let {
                    "Usual ${GooseLogic.formatStrain(it.start)}–${GooseLogic.formatStrain(it.endInclusive)} · ${week.referenceCount} days in prior 8 weeks"
                } ?: "Usual range · 0 measured days in prior 8 weeks"
            },
            size = 13,
            color = colors.contentSecondary,
        )
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            if (substances) WeekDayStrip(week, selected, today, levels, onSelect)
            else StrainWeekChart(week, selected, today, target, onSelect)
        }
        val day = week.days[selected.dayOfWeek.value - 1]
        val dayValue = if (substances) day.nightRhr?.let { "night RHR ${GooseFormatter.heartRate(it.toDouble()).text}" } ?: "no night RHR"
        else "strain ${GooseLogic.formatStrain(day.strain)} / 21"
        CoreText("${selected.format(weekDayLabel)} · $dayValue", size = 13, color = colors.contentPrimary)
        val marks = buildList {
            if (!substances) add(GooseLogic.formatSessionCount(day.workouts.size))
            if (week.dosesReadable && (substances || week.days.any { it.doses.isNotEmpty() })) add(weekCount(day.doses.size, "dose"))
            if (!substances && target != null) add("target ${GooseLogic.formatStrain(target.start)}–${GooseLogic.formatStrain(target.endInclusive)}")
        }
        if (marks.isNotEmpty()) CoreText(marks.joinToString(" · "), size = 12, color = colors.contentSecondary)
        if (week.days.any { it.workouts.isNotEmpty() || it.doses.isNotEmpty() }) {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                if (!substances && week.days.any { it.workouts.isNotEmpty() }) {
                    CoreText("Sessions", size = 12, color = tokens.signalStrain)
                }
                if (week.days.any { it.doses.isNotEmpty() }) {
                    CoreText("Doses", size = 12, color = colors.contentSecondary)
                }
            }
        }
        if (!substances && onOpenWorkout != null && onOpenDose != null) {
            StrainWeekEntries(day.workouts, day.doses, remember { ZoneId.systemDefault() }, onOpenWorkout, onOpenDose)
        }
        if (levels.isNotEmpty()) {
            CoreText("Estimated levels · each curve scaled to its weekly peak", size = 12, color = colors.contentSecondary)
            for (level in WeekEntryPage(levels, selected.toEpochDay(), "Compounds")) {
                val peak = level.peaks[selected] ?: continue
                CoreText(
                    "${level.name} · $peak day peak",
                    size = 12,
                    color = GooseCompoundColors.forCompound(level.compoundId, tokens),
                )
            }
        }
        if (!week.dosesReadable) {
            GooseCoreNavRow(title = "Entries unavailable", valueText = "Retry", onClick = onRetry)
        }
    }
    Spacer(Modifier.fillMaxWidth().height(GooseSpacing.SurfaceHairlineWidth).background(colors.borderGraticuleFaint))
}

internal fun weekCount(count: Int, singular: String, plural: String = "${singular}s") =
    "$count ${if (count == 1) singular else plural}"

private fun rhrSummary(summary: NamedWeekSummary): String = summary.meanRhr?.let {
    "${JournalFormat.number(it, 1)} bpm avg" + " · " + weekCount(summary.nights, "night")
} ?: if (summary.nights == 0) "No measured nights" else "No average · " + weekCount(summary.nights, "night")

internal const val STRAIN_WEEK_CHART_TAG = "strain-week-chart"
private const val STRAIN_DAY_MS = 86_400_000L

/** Monday 00:00 of [week] in [zone]: the strain plot's first instant. Each day is one even 24 h slot from there. */
internal fun strainWeekStart(week: NamedWeek, zone: ZoneId): Long =
    week.days.first().date.atStartOfDay(zone).toInstant().toEpochMilli()

/** The middle of day [index]'s slot: where its bar stands and where the needle sits when that day is pinned. */
internal fun strainWeekDayCentre(start: Long, index: Int): Long = start + index * STRAIN_DAY_MS + STRAIN_DAY_MS / 2

/** The day a scrub at [epochMs] lands on: the slot it falls in, clamped to the week. */
internal fun strainWeekDayAt(week: NamedWeek, epochMs: Long, zone: ZoneId): LocalDate {
    val slot = Math.floorDiv(epochMs - strainWeekStart(week, zone), STRAIN_DAY_MS)
    return week.days[slot.coerceIn(0L, week.days.lastIndex.toLong()).toInt()].date
}

/**
 * The day a strain-week scrub pins and selects: the day under [epochMs]; null (unpin) for a cleared cursor (TalkBack's
 * Clear cursor sends no instant) or for a day after [today].
 */
internal fun strainWeekPinAt(week: NamedWeek, epochMs: Long?, today: LocalDate, zone: ZoneId): LocalDate? =
    epochMs?.let { strainWeekDayAt(week, it, zone) }?.takeIf { it <= today }

/**
 * The strain week as a GoosePlot: one bar per day in the middle of its slot on the 0–21 scale, in [ink] (the strain
 * role colour the day row prints its values in); the usual range as a band across the week and the target range as a
 * band over the selected day; the needle on the selected day while it is [pinned]. Slots are an even 24 h from Monday
 * 00:00, so day i is the i-th seventh of the plot even in a week with a clock change, and the day row under it lines up.
 */
internal fun strainWeekPlotSpec(
    week: NamedWeek,
    selected: LocalDate,
    target: ClosedFloatingPointRange<Double>?,
    pinned: Boolean,
    ink: Color,
    zone: ZoneId,
): PlotSpec {
    val start = strainWeekStart(week, zone)
    val domain = start..(start + week.days.size * STRAIN_DAY_MS)
    val selectedIndex = selected.dayOfWeek.value - 1
    val usual = week.reference?.let { range ->
        PlotSpec.EnvelopeBand(
            listOf(PlotSpec.BandPoint(domain.first, range.start, range.endInclusive), PlotSpec.BandPoint(domain.last, range.start, range.endInclusive)),
            Signal.Neutral,
            alpha = 0.07f,
        )
    }
    val goal = target?.let { range ->
        val slot = start + selectedIndex * STRAIN_DAY_MS
        PlotSpec.EnvelopeBand(
            listOf(0.04, 0.96).map { edge -> PlotSpec.BandPoint(slot + (edge * STRAIN_DAY_MS).toLong(), range.start, range.endInclusive) },
            Signal.Neutral,
        )
    }
    val measured = week.days.mapNotNull { it.strain }
    val spoken = buildString {
        append("Day strain, ${GooseLogic.formatStrain(week.history.lastOrNull()?.averageStrain)} average")
        if (measured.isNotEmpty()) append(", range ${GooseLogic.formatStrain(measured.minOrNull())} to ${GooseLogic.formatStrain(measured.maxOrNull())}")
    }
    return PlotSpec(
        mode = PlotSpec.Mode.StackedBars,
        domain = domain,
        lanes = listOf(
            PlotSpec.Lane(
                id = "strain",
                signal = Signal.Strain,
                samples = week.days.mapIndexed { i, day -> PlotSpec.Sample(strainWeekDayCentre(start, i), day.strain) },
                colorOverride = ink,
            ),
        ),
        cursor = if (pinned) strainWeekDayCentre(start, selectedIndex) else null,
        spoken = spoken,
        id = STRAIN_WEEK_CHART_TAG,
        values = 0.0..21.0,
        height = 114.dp,
        axisLabels = false,
        bands = listOfNotNull(usual, goal),
        axisFormat = PlotSpec.AxisFormat.CalendarDays,
        pinCursorOnRelease = true,
        // As the old chart felt: a tick on each new day that has a strain, a firm tap on a pin and at either end; a
        // still finger starts the scrub after 140 ms, a sideways move after half the touch slop; a tap on the pinned day
        // again unpins it; TalkBack steps one day.
        scrubFeel = ScrubFeel(slots = week.days.size, haptics = true, holdToScrub = true, tapAgainUnpins = true, slotSteps = true),
    )
}

/**
 * The week labels' form under the strain plot, for a day slot [slotPx] wide: true for weekday and date (`Wed 2`) when
 * the widest such label ([widestDayAndDatePx]) fits, false for the weekday alone (`Wed`, its widest [widestDayPx]),
 * which is also the form when neither fits, being the shorter. One form for all seven days, so the row reads evenly.
 */
@Suppress("UNUSED_PARAMETER")
internal fun weekTicksShowDate(slotPx: Float, widestDayAndDatePx: Float, widestDayPx: Float): Boolean =
    widestDayAndDatePx <= slotPx

/**
 * The style the day row prints its labels in, measured for [weekTicksShowDate]: `CoreText(size = 12)`'s face (Inter
 * Medium, 12 / 16 sp, tabular figures, no tracking), which is exactly the type scale's axis role, so it is that role
 * rather than a raw size override.
 */
private val weekTickStyle = GooseType.AxisTabular

@Composable
private fun StrainWeekChart(
    week: NamedWeek,
    selected: LocalDate,
    today: LocalDate,
    target: ClosedFloatingPointRange<Double>?,
    onSelect: (LocalDate) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val zone = remember { ZoneId.systemDefault() }
    // The pinned day (its epoch day); a new week starts unpinned. It survives a pushed visit and rotation.
    val pin = rememberPlotPin(week.days.first().date)
    val pinned = pin.value == selected.toEpochDay()
    BackHandler(enabled = pinned) { pin.value = null }
    val selectedIndex = selected.dayOfWeek.value - 1
    val spec = remember(week, selected, target, pinned, tokens, zone) {
        strainWeekPlotSpec(week, selected, target, pinned, tokens.signalStrain, zone)
    }
    val currentSelected by rememberUpdatedState(selected)
    val currentToday by rememberUpdatedState(today)
    val currentSelect by rememberUpdatedState(onSelect)
    val hasWorkouts = week.days.any { it.workouts.isNotEmpty() }
    val hasDoses = week.days.any { it.doses.isNotEmpty() }
    val measurer = rememberTextMeasurer()
    Column(Modifier.fillMaxWidth().drawBehind {
        // The selected day's column, on the plot's own time axis: the slot its bar and its day row share.
        val projection = goosePlotProjection(spec.domain, size.width)
        val left = projection.x(spec.domain.first + selectedIndex * STRAIN_DAY_MS)
        val right = projection.x(spec.domain.first + (selectedIndex + 1) * STRAIN_DAY_MS)
        drawRect(tokens.surfaceSlab, Offset(left, 0f), Size((right - left).coerceAtLeast(0f), size.height))
    }) {
        GoosePlot(
            model = spec,
            twin = {},
            // A scrub at the screen edge stays a scrub: system edge gestures are excluded over the plot.
            modifier = Modifier.testTag(STRAIN_WEEK_CHART_TAG).systemGestureExclusion(),
            send = { event ->
                val scrub = event.command as? Event.Command.Scrub ?: return@GoosePlot
                // A cleared cursor or a future day drops the pin (and with it the needle and the Back interception).
                val date = strainWeekPinAt(week, scrub.epochMs, currentToday, zone)
                pin.value = date?.toEpochDay()
                if (date != null && date != currentSelected) currentSelect(date)
            },
        )
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = GoosePlotSideInset)) {
            // The label form is chosen by what fits the slot, measured in the row's own style, never by an ellipsis.
            val slot = constraints.maxWidth / week.days.size.toFloat()
            val showsDate = remember(week, slot, measurer) {
                fun widest(format: DateTimeFormatter) =
                    week.days.maxOf { measurer.measure(it.date.format(format), weekTickStyle, softWrap = false, maxLines = 1).size.width }.toFloat()
                weekTicksShowDate(slot, widest(dayTick), widest(dayInitial))
            }
            Row(Modifier.fillMaxWidth()) {
                week.days.forEachIndexed { i, day ->
                    val label = day.date.format(weekDayLabel)
                    Column(
                        Modifier.weight(1f).selectable(i == selectedIndex, enabled = day.date <= today, onClick = {
                            pin.value = day.date.toEpochDay()
                            onSelect(day.date)
                        }).semantics { contentDescription = label },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CoreText(day.date.format(if (showsDate) dayTick else dayInitial), size = 12, color = tokens.contentTertiary, maxLines = 1)
                        CoreText(day.strain?.let { GooseLogic.formatStrain(it) } ?: " ", size = 12, color = tokens.signalStrain)
                        if (hasWorkouts || hasDoses) Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            if (hasWorkouts) WeekMark(day.workouts.size, tokens.signalStrain)
                            if (hasWorkouts && hasDoses) CoreText("·", size = 12, color = tokens.contentTertiary)
                            if (hasDoses) WeekMark(day.doses.size, tokens.contentSecondary)
                        }
                        Spacer(Modifier.fillMaxWidth().height(2.dp).background(
                            if (i == selectedIndex) tokens.contentPrimary else tokens.borderHairline,
                        ))
                    }
                }
            }
        }
    }
}

@Composable
private fun WeekDayStrip(
    week: NamedWeek,
    selected: LocalDate,
    today: LocalDate,
    levels: List<WeekLevel>,
    onSelect: (LocalDate) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val currentSelect by rememberUpdatedState(onSelect)
    val selectedIndex = selected.dayOfWeek.value - 1
    val plotHeight = 100.dp
    val hasDoses = week.days.any { it.doses.isNotEmpty() }
    Column(
        Modifier.fillMaxWidth().semantics { contentDescription = "Week chart" }
            .pointerInput(week.days.first().date, today) {
                fun selectAt(x: Float) {
                    val index = (x * 7 / size.width).toInt().coerceIn(0, 6)
                    week.days[index].date.takeIf { it <= today }?.let(currentSelect)
                }
                detectHorizontalDragGestures(onDragStart = { selectAt(it.x) }) { change, _ ->
                    selectAt(change.position.x)
                }
            },
    ) {
        Box(Modifier.fillMaxWidth()) {
            Canvas(Modifier.fillMaxWidth().height(plotHeight).align(Alignment.TopCenter)) {
                val cell = size.width / 7
                val floor = size.height - 2.dp.toPx()
                drawRect(tokens.surfaceSlab, Offset(selectedIndex * cell, 0f), Size(cell, size.height))
                drawLine(tokens.borderGridRule, Offset(0f, floor), Offset(size.width, floor))
                val rhr = week.days.mapNotNull { it.nightRhr }
                val lo = (rhr.minOrNull() ?: 0) - 2
                val hi = (rhr.maxOrNull() ?: 0) + 2
                var previous: Offset? = null
                week.days.forEachIndexed { index, day ->
                    val point = day.nightRhr?.let { Offset((index + .5f) * cell, floor * (hi - it) / (hi - lo)) }
                    if (point != null) {
                        previous?.let { drawLine(tokens.contentPrimary, it, point, 1.dp.toPx()) }
                        drawCircle(tokens.contentPrimary, 3.dp.toPx(), point)
                    }
                    previous = point
                }
            }
            if (levels.isNotEmpty()) Canvas(Modifier.fillMaxWidth().padding(top = plotHeight).height(38.dp)) {
                for (level in levels) {
                    val color = GooseCompoundColors.forCompound(level.compoundId, tokens)
                    var last: Offset? = null
                    for (sample in level.points) {
                        val next = Offset(sample.x * size.width, (1f - sample.y) * size.height)
                        last?.let { drawLine(color, it, next, 1.5.dp.toPx()) }
                        last = next
                    }
                }
            }
            Row(Modifier.fillMaxWidth()) {
                week.days.forEachIndexed { i, day ->
                    val label = day.date.format(weekDayLabel)
                    val ink = if (i == selectedIndex) tokens.contentPrimary else tokens.contentSecondary
                    Column(
                        Modifier.weight(1f).selectable(
                            i == selectedIndex,
                            enabled = day.date <= today,
                            onClick = { onSelect(day.date) },
                        ).semantics { contentDescription = label },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Spacer(Modifier.height(plotHeight + if (levels.isEmpty()) 2.dp else 40.dp))
                        CoreText(day.nightRhr?.toString() ?: " ", size = 12, color = ink)
                        CoreText(day.date.format(dayInitial), size = 12, color = ink)
                        CoreText(day.date.dayOfMonth.toString(), size = 13, color = ink)
                        if (hasDoses) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            WeekMark(day.doses.size, tokens.contentSecondary)
                        }
                        Spacer(Modifier.fillMaxWidth().height(2.dp).background(
                            if (i == selectedIndex) tokens.contentPrimary else tokens.borderHairline,
                        ))
                    }
                }
            }
        }
    }
}

@Composable
private fun WeekMark(count: Int, color: Color) {
    CoreText(if (count > 0) count.toString() else " ", size = 12, color = color)
}

/**
 * A Strain week workout row's strain: [WorkoutRow.strain] is the stored 0–100 Effort, shown on WHOOP's 0–21 through
 * [GooseLogic.resolveSessionStrain21], the resolver every other workout surface uses. "—" when the session has none.
 */
internal fun strainWeekWorkoutStrain(workout: WorkoutRow): String =
    GooseLogic.formatStrain(GooseLogic.resolveSessionStrain21(workout))

@Composable
internal fun StrainWeekEntries(
    workouts: List<WorkoutRow>,
    doses: List<DoseEvent>,
    zone: ZoneId,
    onWorkout: (WorkoutRow) -> Unit,
    onDose: (String) -> Unit,
) {
    val dates = rememberGooseDateFormats()
    val colors = GooseTheme.colors
    workouts.take(2).forEach { workout ->
        val timeText = dates.time(workout.startTs, zone)
        val strainLabel = strainWeekWorkoutStrain(workout)
        GooseCoreNavRow(
            title = WorkoutEditing.displaySport(workout.sport),
            subtitle = "$timeText · $strainLabel strain",
            leadingDotColor = colors.signalStrain,
            chevron = true,
            onClick = { onWorkout(workout) },
        )
    }
    WeekDoseRows(doses.takeLast(2), zone, onDose)
}

@Composable
internal fun WeekDoseRows(doses: List<DoseEvent>, zone: ZoneId, onDose: (String) -> Unit) {
    val dates = rememberGooseDateFormats()
    val tokens = GooseTheme.tokens
    val ordered = remember(doses) { doses.sortedWith(compareByDescending<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id }) }
    for (dose in WeekEntryPage(ordered, ordered.firstOrNull()?.takenAtEpochSec, "Entries")) {
        GooseCoreNavRow(
            title = GooseGlossary.formatDoseTitle(dose),
            subtitle = dates.time(dose.takenAtEpochSec, zone),
            leadingDotColor = GooseCompoundColors.forCompound(dose.compoundId, tokens),
            onClick = { onDose(dose.id) },
        )
        Spacer(Modifier.fillMaxWidth().height(GooseSpacing.SurfaceHairlineWidth).background(tokens.borderGraticuleFaint))
    }
}
