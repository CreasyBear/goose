package com.noop.ui.biohack

import com.noop.biohack.pk.PkClearanceHorizon
import com.noop.domain.formatDayLabel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.goosePressable
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt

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
            (cid in scheduledIds && !cid.equals(ClinicalCatalog.CAFFEINE.id, ignoreCase = true))
    }.toSet()
    if (nonDailyOrScheduled.isNotEmpty()) return nonDailyOrScheduled

    val withoutDailyCoffee = candidates.filterNot { it.equals(ClinicalCatalog.CAFFEINE.id, ignoreCase = true) }.toSet()
    return if (withoutDailyCoffee.isNotEmpty()) withoutDailyCoffee else candidates
}

internal fun buildPkCalendarMonthModel(
    yearMonth: YearMonth,
    allDoses: List<DoseEvent>,
    activeSchedules: List<DoseSchedule>,
    catalog: List<PkCompoundSpec>,
    selectedFilterIds: Set<String>?,
    zone: ZoneId = ZoneId.systemDefault(),
): PkCalendarMonthModel {
    val specsById = catalog.associateBy { it.id.lowercase(Locale.US) }
    val allByDate = allDoses.groupBy { Instant.ofEpochSecond(it.takenAtEpochSec).atZone(zone).toLocalDate() }
        .mapValues { (_, list) -> list.sortedBy { it.takenAtEpochSec } }

    val loggedIds = allDoses.mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }.toSet()
    val scheduledIds = activeSchedules.mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }.toSet()
    val candidateIds = (loggedIds + scheduledIds).sorted()

    val filterChips = candidateIds.map { cid ->
        val spec = specsById[cid.lowercase(Locale.US)]
        val sched = activeSchedules.firstOrNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) == cid }
        val nonDaily = sched?.steps?.any { it.intervalHours > 24.0 } == true ||
            (spec?.halfLifeHours ?: 0.0) > 24.0 ||
            spec?.category == PkCompoundCategory.GLP1_INCRETIN
        PkCalendarFilterItem(
            compoundId = cid,
            label = spec?.let { formatPkChipLabel(it) } ?: formatPkChipLabel(cid, cid),
            isScheduledOrNonDaily = nonDaily || cid in scheduledIds,
        )
    }.sortedWith(compareByDescending<PkCalendarFilterItem> { it.isScheduledOrNonDaily }.thenBy { it.label })

    val effectiveFilter = when {
        selectedFilterIds != null && selectedFilterIds.isNotEmpty() -> selectedFilterIds
        selectedFilterIds != null && selectedFilterIds.isEmpty() -> candidateIds.toSet()
        else -> selectDefaultCalendarCompoundIds(allDoses, activeSchedules, catalog)
    }

    val weeklyDepotCompoundIds = catalog.filter { spec ->
        (spec.halfLifeHours ?: 0.0) > 48.0 || spec.category == PkCompoundCategory.GLP1_INCRETIN
    }.map { it.id }.toSet()

    val weeklyDepotIntervals = mutableListOf<Triple<String, LocalDate, LocalDate>>()
    val stepUpByDate = mutableMapOf<LocalDate, String>()
    val groupedByCompound = allDoses.groupBy { resolveCanonicalPkCompoundId(it.compoundId, catalog) ?: it.compoundId }
    for ((cid, doses) in groupedByCompound) {
        if (cid !in effectiveFilter) continue
        val sorted = doses.sortedBy { it.takenAtEpochSec }
        var prevAmount: Double? = null
        for (d in sorted) {
            val day = Instant.ofEpochSecond(d.takenAtEpochSec).atZone(zone).toLocalDate()
            if (!d.doseUnknown && d.doseAmount > 0.0) {
                val p = prevAmount
                if (p != null && d.doseAmount > p * 1.15) {
                    stepUpByDate[day] = "${formatTrimmedPlotNumber(p)}→${formatTrimmedPlotNumber(d.doseAmount)}"
                }
                prevAmount = d.doseAmount
            }
            if (cid in weeklyDepotCompoundIds) {
                val spec = specsById[cid.lowercase(Locale.US)]
                // How long a depot stays on board is the engine's rule; a compound with no half-life gets no band.
                val spanDays = if (spec?.category == PkCompoundCategory.GLP1_INCRETIN) {
                    PkClearanceHorizon.GLP1_DEPOT_SPAN_DAYS
                } else {
                    PkClearanceHorizon.depotSpanDays(spec?.halfLifeHours)
                }
                if (spanDays != null) {
                    weeklyDepotIntervals.add(Triple(cid, day, day.plusDays((spanDays - 1).toLong())))
                }
            }
        }
    }

    val firstOfMonth = yearMonth.atDay(1)
    val lastOfMonth = yearMonth.atEndOfMonth()
    val gridStart = firstOfMonth.minusDays(((firstOfMonth.dayOfWeek.value - DayOfWeek.MONDAY.value + 7) % 7).toLong())
    val trailingPad = (DayOfWeek.SUNDAY.value - lastOfMonth.dayOfWeek.value + 7) % 7
    val gridEnd = lastOfMonth.plusDays(trailingPad.toLong())

    val weeks = mutableListOf<PkCalendarWeekEntry>()
    var cursor = gridStart
    while (!cursor.isAfter(gridEnd)) {
        val weekStart = cursor
        val weekEnd = cursor.plusDays(6L)
        val cells = (0..6).map { offset ->
            val date = weekStart.plusDays(offset.toLong())
            val dosesThatDay = allByDate[date].orEmpty()
            val dotIds = dosesThatDay
                .mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }
                .filter { it in effectiveFilter }
                .distinct()
                .take(3)
            PkCalendarDayEntry(
                date = date,
                inMonth = date.month == yearMonth.month,
                dotCompoundIds = dotIds,
                stepUpBadge = stepUpByDate[date],
                doses = dosesThatDay,
            )
        }

        val spans = weeklyDepotIntervals.map { it.first }.distinct().mapNotNull { cid ->
            val intervals = weeklyDepotIntervals.filter { it.first == cid && !it.third.isBefore(weekStart) && !it.second.isAfter(weekEnd) }
            if (intervals.isEmpty()) return@mapNotNull null
            val coveredCols = (0..6).filter { col ->
                val day = weekStart.plusDays(col.toLong())
                intervals.any { !day.isBefore(it.second) && !day.isAfter(it.third) }
            }
            if (coveredCols.isEmpty()) return@mapNotNull null
            makeDepotSpan(
                cid = cid,
                curStart = coveredCols.first(),
                curEnd = coveredCols.last(),
                weekStart = weekStart,
                weekEnd = weekEnd,
                weeklyDepotIntervals = weeklyDepotIntervals,
            )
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
    val dates = rememberGooseDateFormats()
    val specsById = allCompounds.associateBy { it.id.lowercase(Locale.US) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        GooseSurface(tier = Tier.Slab, wash = Wash.Active(Signal.Sema), cornerMark = false, modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S12),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GooseOrb(OrbSpec(OrbSpec.Kind.Action, "‹", Action("prev_month", "Previous month")), send = { onPrevMonth() })
                        Column {
                            CoreText("PROGRAM · CALENDAR", role = GooseType.DiagnosticsMono, color = tokens.sigSema)
                            Text(model.monthLabel, style = GooseType.CardTitle.copy(color = tokens.contentPrimary), maxLines = 1)
                        }
                        GooseOrb(OrbSpec(OrbSpec.Kind.Action, "›", Action("next_month", "Next month")), send = { onNextMonth() })
                    }
                    Text("7d depot · step-up", style = GooseType.Caption.copy(color = tokens.contentTertiary))
                }

                if (model.filterChips.isNotEmpty()) {
                    val allSelected = model.filterChips.all { it.compoundId in model.activeCompoundIds }
                    val actions = listOf(Action("ALL", "All")) + model.filterChips.take(4).map { Action(it.compoundId, it.label) }
                    val currentId = if (allSelected) "ALL" else model.activeCompoundIds.singleOrNull() ?: "ALL"
                    GoosePill(
                        model = PillSpec(PillSpec.Kind.Segmented, actions, selectedId = currentId),
                        modifier = Modifier.fillMaxWidth(),
                        send = { ev ->
                            val sel = (ev.command as? Event.Command.Select)?.optionId
                            onToggleFilterChip(if (sel == "ALL") null else sel)
                        },
                    )
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    CAL_WEEKDAY_LABELS.forEach { label ->
                        Text(label, style = GooseType.Caption.copy(color = tokens.contentTertiary), textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    model.weeks.forEach { week ->
                        week.depotSpans.forEach { span ->
                            val frac = ((span.endCol - span.startCol + 1).toDouble() / 7.0).coerceIn(0.0, 1.0)
                            GooseMeter(
                                MeterSpec(
                                    mode = MeterSpec.Mode.Track,
                                    samples = listOf(frac),
                                    domain = 0.0..1.0,
                                    signal = Signal.Recovery,
                                    spoken = "Weekly depot span",
                                ),
                            )
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            week.days.forEach { entry ->
                                CalendarDayTarget(
                                    entry = entry,
                                    selected = entry.date == selectedDay,
                                    onClick = { onSelectDay(entry.date) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }

        val selectedDoses = model.dosesByDate[selectedDay].orEmpty()
        val stepBadge = model.stepUpByDate[selectedDay]
        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
                GooseRow(
                    model = RowSpec(
                        mode = RowSpec.Mode.Compact,
                        title = formatDayLabel(selectedDay, today = selectedDay),
                        accessory = RowSpec.Accessory.Value("Open day ›"),
                        action = Action("jump_day", "Open day"),
                    ),
                    leading = {},
                    trailing = {},
                    send = { onJumpToDay(selectedDay) },
                )
                if (stepBadge != null) {
                    Text(
                        "Step-up $stepBadge",
                        style = GooseType.Caption.copy(color = tokens.signalWarning),
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    )
                }
                if (selectedDoses.isEmpty()) {
                    Text(
                        "No entries recorded on this day.",
                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                    )
                } else {
                    selectedDoses.forEach { dose ->
                        val spec = specsById[dose.compoundId.lowercase(Locale.US)]
                        GooseRow(
                            model = RowSpec(
                                mode = RowSpec.Mode.Standard,
                                title = formatConsumerDoseTitle(dose, spec),
                                timestamp = dates.time(dose.takenAtEpochSec, zone),
                                accessory = if (onOpenDoseDetail != null) RowSpec.Accessory.Chevron else RowSpec.Accessory.None,
                                action = onOpenDoseDetail?.let { Action("cal_dose_${dose.id}", dose.compoundName) },
                            ),
                            leading = {},
                            trailing = {},
                            send = { onOpenDoseDetail?.invoke(dose.id, selectedDay.toEpochDay()) },
                        )
                    }
                }
            }
        }

        if (inventory.isNotEmpty()) {
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
                    GooseRow(
                        model = RowSpec(
                            mode = RowSpec.Mode.Compact,
                            title = "Active supply",
                            accessory = RowSpec.Accessory.Value("Calculator"),
                            action = Action("calc_open", "Calculator"),
                        ),
                        leading = {},
                        trailing = {},
                        send = { onOpenReconstitutionSheet(null) },
                    )
                    inventory.forEach { item ->
                        val spec = specsById[item.compoundId.lowercase(Locale.US)]
                        val title = spec?.let { formatPkChipLabel(it) } ?: formatPkChipLabel(item.compoundId, item.compoundId)
                        GooseRow(
                            model = RowSpec(
                                mode = RowSpec.Mode.Compact,
                                title = title,
                                accessory = RowSpec.Accessory.Value("${formatTrimmedPlotNumber(item.remainingAmount)} ${item.unitLabel} left"),
                                action = Action("supply_${item.compoundId}", title),
                            ),
                            leading = {},
                            trailing = {},
                            send = { onOpenReconstitutionSheet(item.compoundId) },
                        )
                    }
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
    val tier = when {
        selected -> Tier.Elevated
        entry.inMonth -> Tier.Slab
        else -> Tier.Void
    }
    val dayInk = when {
        selected -> tokens.contentPrimary
        entry.inMonth -> tokens.contentSecondary
        else -> tokens.contentTertiary
    }
    val cellContent: @Composable () -> Unit = {
        GooseSurface(
            tier = tier,
            wash = if (selected) Wash.Active(Signal.Sema) else Wash.None,
            cornerMark = selected,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.TouchTarget)
                .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick),
        ) {
            Column(
                modifier = Modifier.padding(GooseSpacing.S4),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(entry.date.dayOfMonth.toString(), style = GooseType.AxisTabular.copy(color = dayInk), maxLines = 1)
                    entry.stepUpBadge?.let {
                        Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning), maxLines = 1, overflow = TextOverflow.Clip)
                    }
                }
                if (entry.dotCompoundIds.isNotEmpty()) {
                    Text(
                        "•".repeat(entry.dotCompoundIds.size),
                        style = GooseType.Caption.copy(color = tokens.signalLabActive),
                        maxLines = 1,
                    )
                }
            }
        }
    }
    if (selected) {
        com.noop.ui.designsystem.GooseRimFrame(
            rimColor = tokens.contentPrimary,
            strokeWidth = GooseSpacing.S4,
            modifier = modifier,
            content = cellContent,
        )
    } else {
        Box(modifier) { cellContent() }
    }
}
