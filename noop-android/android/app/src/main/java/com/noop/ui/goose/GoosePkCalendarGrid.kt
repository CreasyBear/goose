package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private val CAL_MONTH_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)
private val CAL_DAY_HDR_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM", Locale.US)
private val CAL_WEEKDAY_LABELS: List<String> = listOf("M", "T", "W", "T", "F", "S", "S")

internal data class PkCalendarDepotSpan(
    val compoundId: String,
    val startCol: Int,
    val endCol: Int,
    val colorRole: PkSeriesColorRole,
    val continuesLeft: Boolean,
    val continuesRight: Boolean,
)

internal data class PkCalendarDayCell(
    val date: LocalDate,
    val inMonth: Boolean,
    val dotRoles: List<PkSeriesColorRole>,
    val stepUpBadge: String?,
    val doses: List<DoseEvent>,
)

internal data class PkCalendarWeekRow(
    val days: List<PkCalendarDayCell>,
    val depotSpans: List<PkCalendarDepotSpan>,
)

internal data class PkCalendarFilterChipItem(
    val compoundId: String,
    val label: String,
    val colorRole: PkSeriesColorRole,
    val isScheduledOrNonDaily: Boolean,
)

internal data class PkCalendarMonthModel(
    val yearMonth: YearMonth,
    val monthLabel: String,
    val weeks: List<PkCalendarWeekRow>,
    val filterChips: List<PkCalendarFilterChipItem>,
    val activeCompoundIds: Set<String>,
    val dosesByDate: Map<LocalDate, List<DoseEvent>>,
    val stepUpByDate: Map<LocalDate, String>,
)

/**
 * Selects default calendar filter compounds favoring scheduled / non-daily regimens (weekly GLP-1s,
 * multi-day cadences, active schedules excluding daily caffeine) so daily coffee never creates
 * dot soup on the monthly grid.
 */
internal fun selectDefaultCalendarCompoundIds(
    allDoses: List<DoseEvent>,
    activeSchedules: List<DoseSchedule>,
    catalog: List<PkCompoundSpec>,
): Set<String> {
    val specsById = catalog.associateBy { it.id.lowercase(Locale.US) }
    val scheduledIds = activeSchedules
        .mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }
        .toSet()
    val nonDailyScheduleIds = activeSchedules
        .filter { s -> s.steps.any { it.intervalHours > 24.0 } }
        .mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }
        .toSet()

    val loggedIds = allDoses
        .mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }
        .toSet()
    val candidates = (loggedIds + scheduledIds)
    if (candidates.isEmpty()) return emptySet()

    val nonDailyOrScheduled = candidates.filter { cid ->
        val spec = specsById[cid.lowercase(Locale.US)]
        val isLongActing = (spec?.halfLifeHours ?: 0.0) > 24.0 ||
            spec?.category == PkCompoundCategory.GLP1_INCRETIN
        cid in nonDailyScheduleIds || isLongActing ||
            (cid in scheduledIds && !cid.equals(PkCompoundCatalog.CAFFEINE.id, ignoreCase = true))
    }.toSet()

    if (nonDailyOrScheduled.isNotEmpty()) return nonDailyOrScheduled

    val withoutDailyCoffee = candidates.filterNot {
        it.equals(PkCompoundCatalog.CAFFEINE.id, ignoreCase = true)
    }.toSet()
    return if (withoutDailyCoffee.isNotEmpty()) withoutDailyCoffee else candidates
}

/**
 * Pure builder for the monthly dose & titration calendar grid:
 * - Monday-first 7-column weeks covering [yearMonth]
 * - Continuous horizontal 7-day depot spans across week rows for weekly GLP-1s (`t½ > 24h`)
 * - Titration step-up badges (`2.5→5`) when a dose strictly increases over the prior dose
 * - 1-tap filterable regimen chips defaulting to scheduled/non-daily compounds
 */
internal fun buildPkCalendarMonthModel(
    yearMonth: YearMonth,
    allDoses: List<DoseEvent>,
    activeSchedules: List<DoseSchedule>,
    catalog: List<PkCompoundSpec>,
    selectedCompoundIds: Set<String>?,
    zone: ZoneId = ZoneId.systemDefault(),
): PkCalendarMonthModel {
    val specsById = catalog.associateBy { it.id.lowercase(Locale.US) }
    val firstOfMonth = yearMonth.atDay(1)
    val lastOfMonth = yearMonth.atEndOfMonth()
    val gridStart = firstOfMonth.minusDays(((firstOfMonth.dayOfWeek.value - DayOfWeek.MONDAY.value + 7) % 7).toLong())
    val trailingPad = (DayOfWeek.SUNDAY.value - lastOfMonth.dayOfWeek.value + 7) % 7
    val gridEnd = lastOfMonth.plusDays(trailingPad.toLong())

    // Build canonicalized dose list with local date
    val canonicalDoses = allDoses
        .sortedBy { it.takenAtEpochSec }
        .map { ev ->
            val cid = resolveCanonicalPkCompoundId(ev.compoundId, catalog) ?: ev.compoundId.lowercase(Locale.US)
            val date = Instant.ofEpochSecond(ev.takenAtEpochSec).atZone(zone).toLocalDate()
            Triple(cid, date, ev)
        }

    // Doses visible in or near this month (include 7d lookback for continuous weekly depot spans)
    val monthRangeStart = gridStart.minusDays(7)
    val relevantDoses = canonicalDoses.filter { (_, date, _) ->
        !date.isBefore(monthRangeStart) && !date.isAfter(gridEnd)
    }

    val scheduledIds = activeSchedules
        .mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }
        .toSet()

    val allPresentIds = (relevantDoses.map { it.first } + scheduledIds).distinct()
    val filterChips = allPresentIds.mapIndexed { idx, cid ->
        val spec = specsById[cid.lowercase(Locale.US)]
        val label = spec?.let { formatPkChipLabel(it) } ?: formatPkChipLabel(cid, cid)
        val isNonDaily = cid in scheduledIds ||
            (spec?.halfLifeHours ?: 0.0) > 24.0 ||
            spec?.category == PkCompoundCategory.GLP1_INCRETIN
        PkCalendarFilterChipItem(
            compoundId = cid,
            label = label,
            colorRole = pkSeriesColorRoleFor(cid, idx),
            isScheduledOrNonDaily = isNonDaily,
        )
    }.sortedWith(compareByDescending<PkCalendarFilterChipItem> { it.isScheduledOrNonDaily }.thenBy { it.label })

    val effectiveFilter: Set<String> = when {
        selectedCompoundIds == null -> selectDefaultCalendarCompoundIds(
            allDoses = relevantDoses.map { it.third },
            activeSchedules = activeSchedules,
            catalog = catalog,
        )
        selectedCompoundIds.isEmpty() -> allPresentIds.toSet()
        else -> selectedCompoundIds
    }

    val colorRoleByCid = filterChips.associate { it.compoundId to it.colorRole }

    // Detect titration step-ups per compound across full history so step-ups on day 1 of month still show
    val stepUpByDate = linkedMapOf<LocalDate, String>()
    val lastDoseByCid = mutableMapOf<String, Pair<LocalDate, Double>>()
    for ((cid, date, ev) in canonicalDoses) {
        if (ev.doseUnknown || ev.doseAmount <= 0.0) continue
        val prev = lastDoseByCid[cid]
        if (cid in effectiveFilter && prev != null) {
            val daysApart = ChronoUnit.DAYS.between(prev.first, date)
            val isLongActingOrScheduled = cid in scheduledIds ||
                specsById[cid.lowercase(Locale.US)]?.category == PkCompoundCategory.GLP1_INCRETIN ||
                (specsById[cid.lowercase(Locale.US)]?.halfLifeHours ?: 0.0) > 24.0
            if (isLongActingOrScheduled && daysApart in 1..35 && ev.doseAmount > prev.second * 1.05) {
                val badge = "${formatTrimmedPlotNumber(prev.second)}→${formatTrimmedPlotNumber(ev.doseAmount)}"
                if (!date.isBefore(gridStart) && !date.isAfter(gridEnd)) {
                    stepUpByDate[date] = badge
                }
            }
        }
        lastDoseByCid[cid] = date to ev.doseAmount
    }

    val filteredByDate = linkedMapOf<LocalDate, MutableList<Pair<String, DoseEvent>>>()
    val allByDate = linkedMapOf<LocalDate, MutableList<DoseEvent>>()
    for ((cid, date, ev) in canonicalDoses) {
        if (!date.isBefore(gridStart) && !date.isAfter(gridEnd)) {
            allByDate.getOrPut(date) { mutableListOf() }.add(ev)
            if (cid in effectiveFilter) {
                filteredByDate.getOrPut(date) { mutableListOf() }.add(cid to ev)
            }
        }
    }

    // Collect 7-day depot intervals for weekly long-acting compounds (t½ > 24h)
    val weeklyDepotIntervals = relevantDoses
        .filter { (cid, _, ev) ->
            if (ev.doseUnknown || cid !in effectiveFilter) return@filter false
            val spec = specsById[cid.lowercase(Locale.US)]
            (spec?.halfLifeHours ?: 0.0) > 24.0 || spec?.category == PkCompoundCategory.GLP1_INCRETIN
        }
        .map { (cid, date, _) -> Triple(cid, date, date.plusDays(6)) }

    val weeks = mutableListOf<PkCalendarWeekRow>()
    var cursor = gridStart
    while (!cursor.isAfter(gridEnd)) {
        val weekStart = cursor
        val weekEnd = cursor.plusDays(6)
        val cells = (0..6).map { offset ->
            val d = weekStart.plusDays(offset.toLong())
            val entries = filteredByDate[d].orEmpty()
            val roles = entries
                .map { (cid, _) -> colorRoleByCid[cid] ?: pkSeriesColorRoleFor(cid, 0) }
                .distinct()
                .take(3)
            PkCalendarDayCell(
                date = d,
                inMonth = d.month == yearMonth.month && d.year == yearMonth.year,
                dotRoles = roles,
                stepUpBadge = stepUpByDate[d],
                doses = allByDate[d].orEmpty(),
            )
        }

        // Clip weekly depot intervals into this week row's [0..6] columns
        val spans = buildList {
            val mergedByCid = linkedMapOf<String, MutableList<IntRange>>()
            for ((cid, spanStart, spanEnd) in weeklyDepotIntervals) {
                if (spanEnd.isBefore(weekStart) || spanStart.isAfter(weekEnd)) continue
                val clippedStart = if (spanStart.isBefore(weekStart)) weekStart else spanStart
                val clippedEnd = if (spanEnd.isAfter(weekEnd)) weekEnd else spanEnd
                val sCol = ChronoUnit.DAYS.between(weekStart, clippedStart).toInt().coerceIn(0, 6)
                val eCol = ChronoUnit.DAYS.between(weekStart, clippedEnd).toInt().coerceIn(sCol, 6)
                mergedByCid.getOrPut(cid) { mutableListOf() }.add(sCol..eCol)
            }
            for ((cid, ranges) in mergedByCid) {
                val sorted = ranges.sortedBy { it.first }
                var curStart = sorted.first().first
                var curEnd = sorted.first().last
                for (r in sorted.drop(1)) {
                    if (r.first <= curEnd + 1) {
                        curEnd = maxOf(curEnd, r.last)
                    } else {
                        add(
                            PkCalendarDepotSpan(
                                compoundId = cid,
                                startCol = curStart,
                                endCol = curEnd,
                                colorRole = colorRoleByCid[cid] ?: PkSeriesColorRole.LAB_ACTIVE,
                                continuesLeft = curStart == 0 && weeklyDepotIntervals.any {
                                    it.first == cid && it.second.isBefore(weekStart) && !it.third.isBefore(weekStart)
                                },
                                continuesRight = curEnd == 6 && weeklyDepotIntervals.any {
                                    it.first == cid && !it.second.isAfter(weekEnd) && it.third.isAfter(weekEnd)
                                },
                            ),
                        )
                        curStart = r.first
                        curEnd = r.last
                    }
                }
                add(
                    PkCalendarDepotSpan(
                        compoundId = cid,
                        startCol = curStart,
                        endCol = curEnd,
                        colorRole = colorRoleByCid[cid] ?: PkSeriesColorRole.LAB_ACTIVE,
                        continuesLeft = curStart == 0 && weeklyDepotIntervals.any {
                            it.first == cid && it.second.isBefore(weekStart) && !it.third.isBefore(weekStart)
                        },
                        continuesRight = curEnd == 6 && weeklyDepotIntervals.any {
                            it.first == cid && !it.second.isAfter(weekEnd) && it.third.isAfter(weekEnd)
                        },
                    ),
                )
            }
        }.take(2)

        weeks.add(PkCalendarWeekRow(days = cells, depotSpans = spans))
        cursor = cursor.plusDays(7)
    }

    return PkCalendarMonthModel(
        yearMonth = yearMonth,
        monthLabel = yearMonth.format(CAL_MONTH_FMT).uppercase(Locale.US),
        weeks = weeks,
        filterChips = filterChips,
        activeCompoundIds = effectiveFilter,
        dosesByDate = allByDate,
        stepUpByDate = stepUpByDate,
    )
}

/**
 * Braun/Leica Monthly Dose & Titration Calendar Grid (Carbon Move 5):
 * - 1-tap filterable regimen chips (defaulting to scheduled/non-daily compounds)
 * - Continuous horizontal 7-day depot bars for weekly GLP-1s
 * - Titration step-up badges (`2.5→5`)
 * - 1-tap day jump into `24H LOAD` + Active Supply Counter card
 */
@Composable
internal fun GoosePkCalendarGrid(
    model: PkCalendarMonthModel,
    selectedDay: LocalDate,
    allCompounds: List<PkCompoundSpec>,
    inventory: List<PkInventoryItem>,
    zone: ZoneId,
    onPrevMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onSelectDay: (LocalDate) -> Unit,
    onToggleFilterChip: (String?) -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
    onOpenDoseDetail: ((doseId: String, epochDay: Long) -> Unit)?,
    onOpenReconstitutionSheet: (compoundId: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        PkCalendarMonthHeader(
            monthLabel = model.monthLabel,
            onPrevMonth = onPrevMonth,
            onNextMonth = onNextMonth,
        )
        Spacer(Modifier.height(10.dp))

        if (model.filterChips.isNotEmpty()) {
            PkCalendarRegimenFilterRow(
                chips = model.filterChips,
                activeIds = model.activeCompoundIds,
                onToggle = onToggleFilterChip,
            )
            Spacer(Modifier.height(10.dp))
        }

        PkCalendarWeekdayHeader()
        Spacer(Modifier.height(6.dp))

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            model.weeks.forEach { week ->
                PkCalendarWeekRowView(
                    week = week,
                    selectedDay = selectedDay,
                    onSelectDay = onSelectDay,
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        GooseHairlineDivider()
        Spacer(Modifier.height(12.dp))

        PkCalendarDaySummaryStrip(
            day = selectedDay,
            doses = model.dosesByDate[selectedDay].orEmpty(),
            stepUpBadge = model.stepUpByDate[selectedDay],
            allCompounds = allCompounds,
            zone = zone,
            onJumpToDay = { onJumpToDay(selectedDay) },
            onOpenDoseDetail = onOpenDoseDetail,
        )

        if (inventory.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(12.dp))
            PkCalendarSupplySummaryCard(
                inventory = inventory,
                allCompounds = allCompounds,
                onEditSupply = onOpenReconstitutionSheet,
            )
        }
    }
}

@Composable
private fun PkCalendarMonthHeader(
    monthLabel: String,
    onPrevMonth: () -> Unit,
    onNextMonth: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PkCalendarNavButton(label = "‹", onClick = onPrevMonth)
            Text(
                text = monthLabel,
                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                maxLines = 1,
            )
            PkCalendarNavButton(label = "›", onClick = onNextMonth)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(12.dp)
                    .height(3.dp)
                    .clip(GooseShapes.Subtle)
                    .background(tokens.signalLabActive),
            )
            Text(
                text = "7D DEPOT",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Box(
                modifier = Modifier
                    .width(8.dp)
                    .height(3.dp)
                    .clip(GooseShapes.Subtle)
                    .background(tokens.signalWarning),
            )
            Text(
                text = "STEP",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
        }
    }
}

@Composable
private fun PkCalendarNavButton(
    label: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
            .goosePressable(pressedScale = 0.94f, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
        )
    }
}

@Composable
private fun PkCalendarRegimenFilterRow(
    chips: List<PkCalendarFilterChipItem>,
    activeIds: Set<String>,
    onToggle: (String?) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val allSelected = chips.isNotEmpty() && chips.all { it.compoundId in activeIds }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PkFilterChip(
            label = "ALL",
            selected = allSelected,
            dotColor = tokens.contentSecondary,
            onClick = { onToggle(null) },
        )
        chips.forEach { chip ->
            PkFilterChip(
                label = chip.label,
                selected = chip.compoundId in activeIds,
                dotColor = resolvePkSeriesColor(chip.colorRole, tokens),
                onClick = { onToggle(chip.compoundId) },
            )
        }
    }
}

@Composable
private fun PkCalendarWeekdayHeader() {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CAL_WEEKDAY_LABELS.forEach { label ->
            Text(
                text = label,
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun PkCalendarWeekRowView(
    week: PkCalendarWeekRow,
    selectedDay: LocalDate,
    onSelectDay: (LocalDate) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (week.depotSpans.isNotEmpty()) {
            week.depotSpans.forEach { span ->
                PkCalendarDepotSpanBar(span = span)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            week.days.forEach { cell ->
                PkCalendarDayCellView(
                    cell = cell,
                    selected = cell.date == selectedDay,
                    onClick = { onSelectDay(cell.date) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun PkCalendarDepotSpanBar(span: PkCalendarDepotSpan) {
    val tokens = GooseTheme.tokens
    val barColor = resolvePkSeriesColor(span.colorRole, tokens)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(4.dp),
        horizontalArrangement = Arrangement.spacedBy(0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (span.startCol > 0) {
            Spacer(Modifier.weight(span.startCol.toFloat()))
        }
        Box(
            modifier = Modifier
                .weight((span.endCol - span.startCol + 1).toFloat())
                .height(3.dp)
                .clip(GooseShapes.Subtle)
                .background(barColor.copy(alpha = 0.72f)),
        )
        val remaining = 6 - span.endCol
        if (remaining > 0) {
            Spacer(Modifier.weight(remaining.toFloat()))
        }
    }
}

@Composable
private fun PkCalendarDayCellView(
    cell: PkCalendarDayCell,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val bg = when {
        selected -> tokens.surfaceElevated
        cell.inMonth -> tokens.surfaceSlab
        else -> tokens.surfaceInstrument
    }
    val borderColor = when {
        selected -> tokens.contentPrimary
        cell.stepUpBadge != null -> tokens.signalWarning.copy(alpha = 0.65f)
        else -> tokens.borderHairline
    }
    val dayInk = when {
        selected -> tokens.contentPrimary
        cell.inMonth -> tokens.contentSecondary
        else -> tokens.contentTertiary.copy(alpha = 0.45f)
    }

    Column(
        modifier = modifier
            .height(46.dp)
            .clip(GooseShapes.Subtle)
            .background(bg)
            .border(if (selected) 1.dp else 0.5.dp, borderColor, GooseShapes.Subtle)
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        if (cell.stepUpBadge != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(tokens.signalWarning),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = cell.date.dayOfMonth.toString(),
                style = GooseType.MonoCaption.copy(color = dayInk),
                maxLines = 1,
            )
            if (cell.stepUpBadge != null) {
                Text(
                    text = cell.stepUpBadge,
                    style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.height(6.dp),
        ) {
            cell.dotRoles.forEach { role ->
                Box(
                    modifier = Modifier
                        .size(4.5.dp)
                        .clip(CircleShape)
                        .background(resolvePkSeriesColor(role, tokens)),
                )
            }
        }
    }
}

@Composable
private fun PkCalendarDaySummaryStrip(
    day: LocalDate,
    doses: List<DoseEvent>,
    stepUpBadge: String?,
    allCompounds: List<PkCompoundSpec>,
    zone: ZoneId,
    onJumpToDay: () -> Unit,
    onOpenDoseDetail: ((doseId: String, epochDay: Long) -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val dayTitle = buildString {
        append(day.format(CAL_DAY_HDR_FMT).uppercase(Locale.US))
        if (stepUpBadge != null) append(" · STEP-UP ($stepUpBadge)")
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = dayTitle,
                style = GooseType.MonoLabel.copy(
                    color = if (stepUpBadge != null) tokens.signalWarning else tokens.contentTertiary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                    .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onJumpToDay)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = "OPEN DAY ›",
                    style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                )
            }
        }

        if (doses.isEmpty()) {
            Text(
                text = "No doses logged on $day.",
                style = GooseType.Caption.copy(color = tokens.contentTertiary),
            )
        } else {
            val specsById = allCompounds.associateBy { it.id.lowercase(Locale.US) }
            doses.sortedBy { it.takenAtEpochSec }.forEachIndexed { idx, dose ->
                val cid = resolveCanonicalPkCompoundId(dose.compoundId, allCompounds) ?: dose.compoundId
                val spec = specsById[cid.lowercase(Locale.US)]
                val color = resolvePkSeriesColor(pkSeriesColorRoleFor(cid, idx), tokens)
                val qty = if (dose.doseUnknown) "Unrecorded" else DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()
                val hm = formatEpochHm(dose.takenAtEpochSec, zone)
                val name = formatConsumerCompoundName(cid, spec?.name ?: dose.compoundName)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 38.dp)
                        .clip(GooseShapes.Subtle)
                        .background(tokens.surfaceSlab)
                        .border(0.5.dp, tokens.borderHairline, GooseShapes.Subtle)
                        .then(
                            if (onOpenDoseDetail != null) {
                                Modifier.goosePressable(pressedScale = 0.985f, role = Role.Button) {
                                    onOpenDoseDetail(dose.id, day.toEpochDay())
                                }
                            } else Modifier,
                        )
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(color),
                    )
                    Text(
                        text = name,
                        style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "$qty · $hm",
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                        maxLines = 1,
                    )
                    if (onOpenDoseDetail != null) {
                        Text(
                            text = "›",
                            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PkCalendarSupplySummaryCard(
    inventory: List<PkInventoryItem>,
    allCompounds: List<PkCompoundSpec>,
    onEditSupply: (compoundId: String?) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val specsById = allCompounds.associateBy { it.id.lowercase(Locale.US) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "ACTIVE SUPPLY COUNTER",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Box(
                modifier = Modifier
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                    .goosePressable(pressedScale = 0.96f, role = Role.Button) { onEditSupply(null) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = "EDIT PRESET ›",
                    style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                )
            }
        }

        inventory.forEach { item ->
            val spec = specsById[item.compoundId.lowercase(Locale.US)]
            val name = spec?.let { formatPkChipLabel(it) } ?: formatPkChipLabel(item.compoundId, item.compoundId)
            PkCalendarSupplyItemCard(
                item = item,
                displayName = name,
                onClick = { onEditSupply(item.compoundId) },
            )
        }
    }
}

@Composable
private fun PkCalendarSupplyItemCard(
    item: PkInventoryItem,
    displayName: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val denom = maxOf(item.remainingAmount, item.lowThreshold * 4.0, 4.0)
    val fraction = (item.remainingAmount / denom).toFloat().coerceIn(0f, 1f)
    val accent = if (item.isLowSupply) tokens.signalWarning else tokens.signalLabActive

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(
                0.5.dp,
                if (item.isLowSupply) tokens.signalWarning.copy(alpha = 0.65f) else tokens.borderHairline,
                GooseShapes.Card,
            )
            .goosePressable(pressedScale = 0.99f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = displayName,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            Text(
                text = "${formatTrimmedPlotNumber(item.remainingAmount)} ${item.unitLabel} left",
                style = GooseType.MonoValue.copy(color = accent),
                maxLines = 1,
            )
        }
        GooseMicroTickBar(
            fraction = fraction,
            accent = accent,
            segments = 16,
            height = 7.dp,
        )
        if (item.isLowSupply) {
            Text(
                text = "LOW SUPPLY · THRESHOLD ${formatTrimmedPlotNumber(item.lowThreshold)} ${item.unitLabel.uppercase(Locale.US)}",
                style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
            )
        }
    }
}
