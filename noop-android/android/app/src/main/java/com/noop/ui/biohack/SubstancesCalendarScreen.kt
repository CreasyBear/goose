package com.noop.ui.biohack

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.formatDayLabel
import com.noop.ui.goose.goosePressable
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

private val CAL_WEEKDAY_LABELS: List<String> = listOf("M", "T", "W", "T", "F", "S", "S")

internal data class PkCalendarDepotSpan(
    val compoundId: String,
    val startCol: Int,
    val endCol: Int,
    val continuesLeft: Boolean,
    val continuesRight: Boolean,
)

internal data class PkCalendarDayEntry(
    val date: LocalDate,
    val inMonth: Boolean,
    val dotCompoundIds: List<String>,
    val stepUpBadge: String?,
    val doses: List<DoseEvent>,
)

internal data class PkCalendarWeekEntry(
    val days: List<PkCalendarDayEntry>,
    val depotSpans: List<PkCalendarDepotSpan>,
)

internal data class PkCalendarFilterItem(
    val compoundId: String,
    val label: String,
    val isScheduledOrNonDaily: Boolean,
)

internal data class PkCalendarMonthModel(
    val yearMonth: YearMonth,
    val monthLabel: String,
    val weeks: List<PkCalendarWeekEntry>,
    val filterChips: List<PkCalendarFilterItem>,
    val activeCompoundIds: Set<String>,
    val dosesByDate: Map<LocalDate, List<DoseEvent>>,
    val stepUpByDate: Map<LocalDate, String>,
)

internal fun selectDefaultCalendarCompoundIds(
    allDoses: List<DoseEvent>,
    activeSchedules: List<DoseSchedule>,
    catalog: List<PkCompoundSpec>,
): Set<String> {
    val specsById = catalog.associateBy { it.id.lowercase(Locale.US) }
    val scheduledIds = activeSchedules.mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }.toSet()
    val nonDailyScheduleIds = activeSchedules
        .filter { s -> s.steps.any { it.intervalHours > 24.0 } }
        .mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }
        .toSet()
    val loggedIds = allDoses.mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }.toSet()
    val candidates = loggedIds + scheduledIds
    if (candidates.isEmpty()) return emptySet()

    val nonDailyOrScheduled = candidates.filter { cid ->
        val spec = specsById[cid.lowercase(Locale.US)]
        val isLongActing = (spec?.halfLifeHours ?: 0.0) > 24.0 || spec?.category == PkCompoundCategory.GLP1_INCRETIN
        cid in nonDailyScheduleIds || isLongActing ||
            (cid in scheduledIds && !cid.equals(PkCompoundCatalog.CAFFEINE.id, ignoreCase = true))
    }.toSet()
    if (nonDailyOrScheduled.isNotEmpty()) return nonDailyOrScheduled

    val withoutDailyCoffee = candidates.filterNot { it.equals(PkCompoundCatalog.CAFFEINE.id, ignoreCase = true) }.toSet()
    return if (withoutDailyCoffee.isNotEmpty()) withoutDailyCoffee else candidates
}

internal fun pkCalendarFetchWindow(yearMonth: YearMonth): Pair<LocalDate, LocalDate> {
    val firstOfMonth = yearMonth.atDay(1)
    val lastOfMonth = yearMonth.atEndOfMonth()
    val gridStart = firstOfMonth.minusDays(((firstOfMonth.dayOfWeek.value - DayOfWeek.MONDAY.value + 7) % 7).toLong())
    val trailingPad = (DayOfWeek.SUNDAY.value - lastOfMonth.dayOfWeek.value + 7) % 7
    return gridStart.minusDays(7) to lastOfMonth.plusDays(trailingPad.toLong())
}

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

    val canonicalDoses = allDoses
        .sortedBy { it.takenAtEpochSec }
        .map { ev ->
            val cid = resolveCanonicalPkCompoundId(ev.compoundId, catalog) ?: ev.compoundId.lowercase(Locale.US)
            val date = Instant.ofEpochSecond(ev.takenAtEpochSec).atZone(zone).toLocalDate()
            Triple(cid, date, ev)
        }

    val monthRangeStart = gridStart.minusDays(7)
    val relevantDoses = canonicalDoses.filter { (_, date, _) -> !date.isBefore(monthRangeStart) && !date.isAfter(gridEnd) }
    val scheduledIds = activeSchedules.mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }.toSet()
    val allPresentIds = (relevantDoses.map { it.first } + scheduledIds).distinct()

    val filterChips = allPresentIds.map { cid ->
        val spec = specsById[cid.lowercase(Locale.US)]
        val label = spec?.let { formatPkChipLabel(it) } ?: formatPkChipLabel(cid, cid)
        val isNonDaily = cid in scheduledIds || (spec?.halfLifeHours ?: 0.0) > 24.0 || spec?.category == PkCompoundCategory.GLP1_INCRETIN
        PkCalendarFilterItem(
            compoundId = cid,
            label = label,
            isScheduledOrNonDaily = isNonDaily,
        )
    }.sortedWith(compareByDescending<PkCalendarFilterItem> { it.isScheduledOrNonDaily }.thenBy { it.label })

    val effectiveFilter: Set<String> = when {
        selectedCompoundIds == null -> selectDefaultCalendarCompoundIds(
            allDoses = relevantDoses.map { it.third },
            activeSchedules = activeSchedules,
            catalog = catalog,
        )
        selectedCompoundIds.isEmpty() -> allPresentIds.toSet()
        else -> selectedCompoundIds
    }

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
                if (!date.isBefore(gridStart) && !date.isAfter(gridEnd)) stepUpByDate[date] = badge
            }
        }
        lastDoseByCid[cid] = date to ev.doseAmount
    }

    val filteredByDate = linkedMapOf<LocalDate, MutableList<Pair<String, DoseEvent>>>()
    val allByDate = linkedMapOf<LocalDate, MutableList<DoseEvent>>()
    for ((cid, date, ev) in canonicalDoses) {
        if (!date.isBefore(gridStart) && !date.isAfter(gridEnd)) {
            allByDate.getOrPut(date) { mutableListOf() }.add(ev)
            if (cid in effectiveFilter) filteredByDate.getOrPut(date) { mutableListOf() }.add(cid to ev)
        }
    }

    val weeklyDepotIntervals = relevantDoses
        .filter { (cid, _, ev) ->
            if (ev.doseUnknown || cid !in effectiveFilter) return@filter false
            val spec = specsById[cid.lowercase(Locale.US)]
            (spec?.halfLifeHours ?: 0.0) > 24.0 || spec?.category == PkCompoundCategory.GLP1_INCRETIN
        }
        .map { (cid, date, _) -> Triple(cid, date, date.plusDays(6)) }

    val weeks = mutableListOf<PkCalendarWeekEntry>()
    var cursor = gridStart
    while (!cursor.isAfter(gridEnd)) {
        val weekStart = cursor
        val weekEnd = cursor.plusDays(6)
        val cells = (0..6).map { offset ->
            val d = weekStart.plusDays(offset.toLong())
            val entries = filteredByDate[d].orEmpty()
            val cids = entries.map { (cid, _) -> cid }.distinct().take(3)
            PkCalendarDayEntry(
                date = d,
                inMonth = d.month == yearMonth.month && d.year == yearMonth.year,
                dotCompoundIds = cids,
                stepUpBadge = stepUpByDate[d],
                doses = allByDate[d].orEmpty(),
            )
        }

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
                        add(makeDepotSpan(cid, curStart, curEnd, weekStart, weekEnd, weeklyDepotIntervals))
                        curStart = r.first
                        curEnd = r.last
                    }
                }
                add(makeDepotSpan(cid, curStart, curEnd, weekStart, weekEnd, weeklyDepotIntervals))
            }
        }.take(2)

        weeks.add(PkCalendarWeekEntry(days = cells, depotSpans = spans))
        cursor = cursor.plusDays(7)
    }

    val monthName = yearMonth.month.getDisplayName(TextStyle.FULL, Locale.US)
    return PkCalendarMonthModel(
        yearMonth = yearMonth,
        monthLabel = "$monthName ${yearMonth.year}",
        weeks = weeks,
        filterChips = filterChips,
        activeCompoundIds = effectiveFilter,
        dosesByDate = allByDate,
        stepUpByDate = stepUpByDate,
    )
}

private fun makeDepotSpan(
    cid: String,
    curStart: Int,
    curEnd: Int,
    weekStart: LocalDate,
    weekEnd: LocalDate,
    weeklyDepotIntervals: List<Triple<String, LocalDate, LocalDate>>,
) = PkCalendarDepotSpan(
    compoundId = cid,
    startCol = curStart,
    endCol = curEnd,
    continuesLeft = curStart == 0 && weeklyDepotIntervals.any { it.first == cid && it.second.isBefore(weekStart) && !it.third.isBefore(weekStart) },
    continuesRight = curEnd == 6 && weeklyDepotIntervals.any { it.first == cid && !it.second.isAfter(weekEnd) && it.third.isAfter(weekEnd) },
)

@Composable
internal fun SubstancesCalendarView(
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
    val dates = BindModelClock()
    val specsById = allCompounds.associateBy { it.id.lowercase(Locale.US) }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseTextDoor("‹", onClick = onPrevMonth)
                Text(model.monthLabel, style = GooseType.CardTitle.copy(color = tokens.contentPrimary), maxLines = 1)
                GooseTextDoor("›", onClick = onNextMonth)
            }
            Text("7d depot · step-up", style = GooseType.Caption.copy(color = tokens.contentTertiary))
        }

        if (model.filterChips.isNotEmpty()) {
            val allSelected = model.filterChips.all { it.compoundId in model.activeCompoundIds }
            val tabs = listOf<Pair<String?, String>>(null to "All") + model.filterChips.map { it.compoundId to it.label }
            val currentTab: String? = if (allSelected) null else model.activeCompoundIds.singleOrNull()
            GooseUnderlineTabs(items = tabs, selected = currentTab, onSelect = onToggleFilterChip)
        }

        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                CAL_WEEKDAY_LABELS.forEach { label ->
                    Text(label, style = GooseType.Caption.copy(color = tokens.contentTertiary), textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(GooseSpacing.S8))
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                model.weeks.forEach { week ->
                    week.depotSpans.forEach { span ->
                        val barColor = GooseCompoundColors.forCompound(span.compoundId, tokens)
                        GooseProportionTrack(
                            shares = listOf(
                                GooseProportionShare(span.startCol / 7f, Color.Transparent),
                                GooseProportionShare((span.endCol - span.startCol + 1) / 7f, barColor.copy(alpha = 0.75f)),
                                GooseProportionShare((6 - span.endCol) / 7f, Color.Transparent),
                            ),
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                        week.days.forEach { entry ->
                            CalendarDayTarget(entry = entry, selected = entry.date == selectedDay, onClick = { onSelectDay(entry.date) }, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        GooseHairlineDivider()

        val selectedDoses = model.dosesByDate[selectedDay].orEmpty()
        val stepBadge = model.stepUpByDate[selectedDay]
        GooseSection(
            title = formatDayLabel(selectedDay, today = selectedDay),
            trailingDoor = "Open day ›",
            onTrailingClick = { onJumpToDay(selectedDay) },
        ) {
            if (stepBadge != null) {
                Text("Step-up $stepBadge", style = GooseType.Caption.copy(color = tokens.signalWarning))
            }
            if (selectedDoses.isEmpty()) {
                Text("No entries recorded on this day.", style = GooseType.Body.copy(color = tokens.contentSecondary))
            } else {
                selectedDoses.forEach { dose ->
                    val spec = specsById[dose.compoundId.lowercase(Locale.US)]
                    GooseRecordRow(
                        title = formatConsumerDoseTitle(dose, spec),
                        timeText = dates.time(dose.takenAtEpochSec, zone),
                        leadingDotColor = GooseCompoundColors.forCompound(dose.compoundId, tokens),
                        onClick = onOpenDoseDetail?.let { open -> { open(dose.id, selectedDay.toEpochDay()) } },
                        showChevron = onOpenDoseDetail != null,
                    )
                }
            }
        }

        if (inventory.isNotEmpty()) {
            GooseSection(title = "Active supply", trailingDoor = "Calculator", onTrailingClick = { onOpenReconstitutionSheet(null) }) {
                inventory.forEach { item ->
                    val spec = specsById[item.compoundId.lowercase(Locale.US)]
                    GooseRecordRow(
                        title = spec?.let { formatPkChipLabel(it) } ?: formatPkChipLabel(item.compoundId, item.compoundId),
                        trailingText = "${formatTrimmedPlotNumber(item.remainingAmount)} ${item.unitLabel} left",
                        trailingColor = if (item.isLowSupply) tokens.signalWarning else tokens.contentPrimary,
                        onClick = { onOpenReconstitutionSheet(item.compoundId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CalendarDayTarget(
    entry: PkCalendarDayEntry,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val bg = when {
        selected -> tokens.surfaceElevated
        entry.inMonth -> tokens.surfaceSlab
        else -> tokens.surfaceInstrument
    }
    val dayInk = when {
        selected -> tokens.contentPrimary
        entry.inMonth -> tokens.contentSecondary
        else -> tokens.contentTertiary.copy(alpha = 0.45f)
    }
    Column(
        modifier = modifier
            .height(GooseSpacing.TouchTarget)
            .background(bg, GooseShapes.Subtle)
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = GooseSpacing.S4, vertical = GooseSpacing.S4),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(entry.date.dayOfMonth.toString(), style = GooseType.Caption.copy(color = dayInk), maxLines = 1)
            entry.stepUpBadge?.let {
                Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning), maxLines = 1, overflow = TextOverflow.Clip)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4), verticalAlignment = Alignment.CenterVertically) {
            entry.dotCompoundIds.forEach { cid ->
                Box(modifier = Modifier.size(GooseSpacing.S8).background(GooseCompoundColors.forCompound(cid, tokens), GooseShapes.Subtle))
            }
        }
    }
}
