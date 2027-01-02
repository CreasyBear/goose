package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.biohack.DueVial
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.logicalDayNow
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.core.CoreBiohack
import com.noop.core.takesSite
import com.noop.core.usualDose
import com.noop.domain.GooseSessionClocks
import com.noop.domain.LogicalDay
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.FieldSpec
import com.noop.ui.designsystem.GooseField
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseTimeChoice
import com.noop.ui.designsystem.components.GooseTimePicker
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.today.TodayDueLayout
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

internal fun LazyListScope.substancesLibraryItems(
    snap24h: Pk24hSnapshot?,
    chart24hModel: Pk24hChartModel?,
    lowSupplyItems: List<PkInventoryItem>,
    scheduledSuggestions: List<PkScheduledDoseSuggestion>,
    isToday: Boolean,
    ledgerDerived: PkLedgerDerivedState,
    doseWikiQuery: String,
    zone: ZoneId,
    onOpenSupply: (String) -> Unit,
    onConfirmScheduled: (PkScheduledDoseSuggestion) -> Unit,
    onOpenSheet: (PkSheetRequest) -> Unit,
    onDeleteSchedule: (String) -> Unit,
    onToggleDoseWiki: () -> Unit,
    onDoseWikiQueryChange: (String) -> Unit,
) {
    if (lowSupplyItems.isNotEmpty() && snap24h != null) {
        item(key = "pk_low_supply_lib", contentType = "pk_low_supply") {
            LowSupplyBlock(lowSupplyItems, snap24h.allCompounds, onOpenSupply)
        }
    }
    if (isToday && scheduledSuggestions.any { it.canTakeNow }) {
        item(key = "pk_lib_sched_sug", contentType = "pk_sched_banner") {
            ScheduledSuggestionsBlock(
                suggestions = scheduledSuggestions,
                zone = zone,
                onLog = { onOpenSheet(PkSheetRequest(PkSheetMode.LOG_DOSE, compoundId = it.compoundId)) },
                onConfirmScheduled = onConfirmScheduled,
            )
        }
    }

    if (snap24h != null && chart24hModel != null && chart24hModel.series.isNotEmpty()) {
        item(key = "pk_active_header", contentType = "section_header") {
            Text(
                "Active systemic profiles",
                style = GooseType.Caption.copy(color = GooseTheme.tokens.contentTertiary),
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            )
        }
        itemsIndexed(
            items = chart24hModel.series,
            key = { idx, s -> "pk_active_${s.compoundId}_$idx" },
            contentType = { _, _ -> "pk_active_row" },
        ) { _, series ->
            val spec = snap24h.allCompounds.firstOrNull { it.id == series.compoundId }
            ActiveProfileItem(
                series = series,
                spec = spec,
                zone = zone,
                onEditOverride = if (spec?.halfLifeHours != null) {
                    { onOpenSheet(PkSheetRequest(mode = PkSheetMode.HALF_LIFE_OVERRIDE, compoundId = spec.id)) }
                } else null,
            )
        }
    }

    item(key = "pk_ledger_actions", contentType = "pk_ledger_actions") {
        GooseSurface(
            tier = Tier.Slab,
            wash = Wash.None,
            cornerMark = false,
            modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        ) {
            Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S4)) {
                GooseRow(
                    model = RowSpec(
                        mode = RowSpec.Mode.StatColumns,
                        columns = listOf(
                            RowSpec.Stat("Schedule", "+ New"),
                            RowSpec.Stat("Supply", "Presets"),
                            RowSpec.Stat("Custom", "+ Add"),
                            RowSpec.Stat("Half-life", "Personal"),
                        ),
                    ),
                    leading = {},
                    trailing = {},
                    send = {},
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("new_sched", "+ Schedule"))), send = {
                        onOpenSheet(PkSheetRequest(mode = PkSheetMode.SCHEDULE))
                    })
                    GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("presets", "Presets"))), send = {
                        onOpenSheet(PkSheetRequest(mode = PkSheetMode.LOG_DOSE, supplyTab = PkReconstitutionSheetTab.VIAL_U100))
                    })
                    GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("custom", "+ Custom"))), send = {
                        onOpenSheet(PkSheetRequest(mode = PkSheetMode.CUSTOM))
                    })
                    GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("half_life", "Half-life"))), send = {
                        onOpenSheet(PkSheetRequest(mode = PkSheetMode.HALF_LIFE_OVERRIDE))
                    })
                }
            }
        }
    }

    if (snap24h != null && snap24h.activeSchedules.isNotEmpty()) {
        item(key = "pk_sched_list_hdr", contentType = "section_header") {
            Text(
                "Active titration & recurring schedules",
                style = GooseType.Caption.copy(color = GooseTheme.tokens.contentTertiary),
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            )
        }
        itemsIndexed(
            items = snap24h.activeSchedules,
            key = { idx, s -> "pk_sched_${s.id}_$idx" },
            contentType = { _, _ -> "pk_sched_item" },
        ) { _, sched ->
            val name = snap24h.allCompounds.firstOrNull { it.id == sched.compoundId }?.name ?: sched.compoundId
            LibraryScheduleItem(
                schedule = sched,
                compoundName = name,
                inventoryItem = ledgerDerived.invByCompoundId[sched.compoundId.lowercase(Locale.US)],
                onEditSupply = { onOpenSupply(sched.compoundId) },
                onDelete = { onDeleteSchedule(sched.id) },
            )
        }
    }

    item(key = "pk_ledger_hdr", contentType = "section_header") {
        Text(
            "Clinical library (${ledgerDerived.clinicalCompounds.size})",
            style = GooseType.Caption.copy(color = GooseTheme.tokens.contentTertiary),
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
        )
    }
    itemsIndexed(
        items = ledgerDerived.clinicalCompounds,
        key = { idx, spec -> "pk_ledger_${spec.id}_$idx" },
        contentType = { _, _ -> "pk_ledger_row" },
    ) { _, spec ->
        LibraryCompoundItem(
            spec = spec,
            onOverrideClick = if (spec.halfLifeHours != null) {
                { onOpenSheet(PkSheetRequest(mode = PkSheetMode.HALF_LIFE_OVERRIDE, compoundId = spec.id)) }
            } else null,
            onQuickLogClick = { onOpenSheet(PkSheetRequest(mode = PkSheetMode.LOG_DOSE, compoundId = spec.id)) },
        )
    }

    if (ledgerDerived.doseWikiCompounds.isNotEmpty()) {
        item(key = "pk_dosewiki_ref_hdr", contentType = "section_header") {
            GooseSurface(
                tier = Tier.Slab,
                wash = Wash.None,
                cornerMark = false,
                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
            ) {
                Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    GooseRow(
                        model = RowSpec(
                            mode = RowSpec.Mode.Standard,
                            title = "dose.wiki reference (${ledgerDerived.doseWikiCompounds.size} · CC0)",
                            subtitle = "Duration phase window (dose.wiki CC0) — not blood concentration",
                            accessory = RowSpec.Accessory.Value(if (ledgerDerived.showDoseWikiRows) "Hide" else "Browse"),
                            action = Action("toggle_dosewiki", "Toggle reference"),
                        ),
                        leading = {},
                        trailing = {},
                        send = { onToggleDoseWiki() },
                    )
                    if (ledgerDerived.showDoseWikiRows) {
                        GooseField(
                            model = FieldSpec(
                                id = "dosewiki_search",
                                kind = FieldSpec.Kind.Search,
                                value = doseWikiQuery,
                                label = "Search CC0 reference (name or alias)",
                            ),
                            inputModifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
                            send = { ev ->
                                if (ev.command is Event.Command.Edit) {
                                    onDoseWikiQueryChange(ev.command.text)
                                }
                            },
                        )
                    }
                }
            }
        }
        if (ledgerDerived.showDoseWikiRows) {
            itemsIndexed(
                items = ledgerDerived.filteredDoseWiki,
                key = { idx, spec -> "pk_dosewiki_${spec.id}_$idx" },
                contentType = { _, _ -> "pk_dosewiki_row" },
            ) { _, spec ->
                LibraryCompoundItem(
                    spec = spec,
                    onOverrideClick = null,
                    onQuickLogClick = { onOpenSheet(PkSheetRequest(mode = PkSheetMode.LOG_DOSE, compoundId = spec.id)) },
                )
            }
        }
    }
}

@Composable
internal fun LowSupplyBlock(
    items: List<PkInventoryItem>,
    allCompounds: List<PkCompoundSpec>,
    onOpenSupply: (String) -> Unit,
) {
    val specsById = allCompounds.associateBy { it.id.lowercase(Locale.US) }
    GooseSurface(
        tier = Tier.Slab,
        wash = Wash.Active(Signal.Warning),
        cornerMark = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    ) {
        Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
            GooseRow(
                model = RowSpec(mode = RowSpec.Mode.Compact, title = "Low supply"),
                leading = {},
                trailing = {},
                send = {},
            )
            items.forEach { item ->
                val spec = specsById[item.compoundId.lowercase(Locale.US)]
                val title = spec?.let { formatPkChipLabel(it) } ?: formatPkChipLabel(item.compoundId, item.compoundId)
                GooseRow(
                    model = RowSpec(
                        mode = RowSpec.Mode.Compact,
                        title = title,
                        accessory = RowSpec.Accessory.Value("${GooseFormatter.vialBalance(item.remainingAmount, item.unitLabel).text} left"),
                        action = Action("low_sup_${item.compoundId}", title),
                    ),
                    leading = {},
                    trailing = {},
                    send = { onOpenSupply(item.compoundId) },
                )
            }
        }
    }
}

internal val PkScheduledDoseSuggestion.canTakeNow: Boolean
    get() = isDue && slot?.phase != CoreBiohack.DueSlotPhase.COMING_UP

internal val PkScheduledDoseSuggestion.doseWords: String
    get() = GooseFormatter.dose(
        GooseFormatter.amount(quantity.amount, quantity.unit), formatConsumerCompoundName(compoundId, compoundName),
    ) + ", " + GooseFormatter.route(route)

/** Only the vial in the command can supply a draw. A site suggestion never enters the command. */
internal fun PkScheduledDoseSuggestion.takeDetail(): String = buildList {
    val item = slot
    add(if (item?.needsVial == true) VIAL_TAP_TIME else "Saves at the time you tap Take")
    item?.drawLot?.let {
        val draw = TodayDueLayout.draw(DueVial(it), item.usableVials)
        add(if (draw.hasDraw) draw.sentence else draw.vial)
    }
    if (route.takesSite) {
        if (item?.drawLot == null && item?.needsVial != true) add("No vial")
        val site = item?.site?.let { GooseFormatter.site(it.name) }
        add(if (site == null) "Site not recorded" else "Suggested site · $site (not recorded)")
    }
}.joinToString(" · ")

@Composable
internal fun ScheduledSuggestionsBlock(
    suggestions: List<PkScheduledDoseSuggestion>,
    zone: ZoneId = GooseSessionClocks.current().zone,
    onLog: ((PkScheduledDoseSuggestion) -> Unit)? = null,
    onConfirmScheduled: (PkScheduledDoseSuggestion) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        // Only a schedule due today has a slot today; logging another one would file its dose under a slot it does not have.
        suggestions.filter { it.canTakeNow }.forEach { sug ->
            GooseSurface(
                tier = Tier.Slab,
                wash = Wash.None,
                cornerMark = false,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ScheduledDoseControl(sug, zone, onLog = onLog) { onConfirmScheduled(sug) }
            }
        }
    }
}

@Composable
internal fun ScheduledDoseControl(
    sug: PkScheduledDoseSuggestion,
    zone: ZoneId,
    pastDay: LocalDate? = null,
    onLog: ((PkScheduledDoseSuggestion) -> Unit)? = null,
    confirm: () -> Unit,
) {
    val answer = when {
        pastDay != null -> "Choose a time"
        sug.slot?.needsVial == true -> CHOOSE_A_VIAL
        else -> "Take now"
    }
    val due = sug.slot?.scheduledEpochSec ?: sug.scheduledEpochSec
    val detail = if (pastDay != null) {
        val whenDue = due?.let { GooseFormatter.dateTime(it, zone, logicalDayNow(zone)) } ?: pastDay.toString()
        "Scheduled for $whenDue · No vial or site recorded"
    } else {
        val time = due?.let { " at ${GooseFormatter.time(it, zone)}" }.orEmpty()
        "Scheduled · Due today$time\n${sug.takeDetail()}"
    }
    Column(Modifier.fillMaxWidth()) {
        GooseRow(
            model = RowSpec(
                mode = RowSpec.Mode.Standard,
                title = sug.doseWords,
                subtitle = detail,
                accessory = RowSpec.Accessory.Value(answer),
                action = Action("confirm_sched_${sug.scheduleId}", "$answer, ${sug.doseWords}"),
            ),
            leading = {},
            trailing = {},
            send = { confirm() },
        )
        if (onLog != null && pastDay == null) {
            GooseButton("Log at another time", GooseButtonKind.Quiet, Modifier.fillMaxWidth(),
                spoken = "Log ${sug.compoundName} at another time") { onLog(sug) }
        }
    }
}

private const val VIAL_TAP_TIME = "Picking a vial or “No vial” saves the dose at that moment"

@Composable
internal fun ScheduledVialChoice(
    sug: PkScheduledDoseSuggestion,
    dismiss: () -> Unit,
    take: (PkScheduledDoseSuggestion) -> Unit,
) {
    val slot = requireNotNull(sug.slot)
    VialChoice(
        "${sug.doseWords}. $VIAL_TAP_TIME",
        slot.usableVials, onDismiss = dismiss, takes = false,
    ) { vial -> take(sug.copy(slot = slot.drawnFrom(vial))) }
}

@Composable
internal fun PastDoseTime(
    sug: PkScheduledDoseSuggestion,
    day: LocalDate,
    zone: ZoneId,
    dismiss: () -> Unit,
    log: (GooseTimeChoice.At) -> Unit,
) {
    val reading = remember(day, zone) { GooseSessionClocks.current().capture(zone) }
    var choice by remember { mutableStateOf<GooseTimeChoice>(GooseTimeChoice.Empty) }
    val picked = choice as? GooseTimeChoice.At
    val valid = picked?.takeIf { it.moment in LogicalDay.window(day, zone) }
    fun takenTime(moment: Long) = GooseFormatter.doseDateTime(moment, zone, reading.logicalDay)
    val label = valid?.let { "Log · ${takenTime(it.moment)}" }
        ?: (choice as? GooseTimeChoice.Unset)?.asks ?: "Choose another time"
    GooseSheet(
        title = "When did you take it?", dismiss = dismiss,
        footer = {
            GooseSheetFooter(
                lines = listOf(sug.doseWords, "No vial or site recorded"),
                buttons = listOf(GooseSheetButton(
                    GooseAction(label, enabled = valid != null) { if (valid != null) log(valid) }, GooseButtonKind.Main,
                )),
            )
        },
    ) {
        GooseTimePicker(
            choice = choice, day = day, today = reading.logicalDay, zone = zone, now = reading.epochSec,
            listedUnder = { LogicalDay.of(Instant.ofEpochSecond(it), zone) },
            change = { choice = it }, offersNow = false,
            formatMoment = ::takenTime,
            problem = if (picked != null && valid == null) "Choose a time listed under $day" else null,
        )
    }
}

@Composable
private fun ActiveProfileItem(
    series: Pk24hTraceSeries,
    spec: PkCompoundSpec?,
    zone: ZoneId,
    onEditOverride: (() -> Unit)?,
) {
    val dates = rememberGooseDateFormats()
    val peakStr = formatActiveCompoundPeakSummary(series)
    val metaLine = if (spec != null) "$peakStr · ${formatPeakTimingSummary(spec)} · ${formatHalfLifeSummary(spec)}" else peakStr
    val clearAt = series.clearBelowEpochSec?.let { dates.time(it, zone) }
    val trailing = when {
        series.isUserOverride -> "Personal"
        clearAt != null -> "${if (series.isPhaseEnvelope) "Ends" else "Clear"} $clearAt"
        else -> null
    }
    GooseSurface(
        tier = Tier.Slab,
        wash = Wash.Active(Signal.Caffeine),
        cornerMark = false,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    ) {
        GooseRow(
            model = RowSpec(
                mode = RowSpec.Mode.Standard,
                title = series.compoundName,
                subtitle = metaLine,
                accessory = trailing?.let { RowSpec.Accessory.Value(it) } ?: RowSpec.Accessory.None,
                action = onEditOverride?.let { Action("edit_ov_${series.compoundId}", series.compoundName) },
            ),
            leading = {},
            trailing = {},
            send = { onEditOverride?.invoke() },
        )
    }
}

@Composable
private fun LibraryScheduleItem(
    schedule: DoseSchedule,
    compoundName: String,
    inventoryItem: PkInventoryItem?,
    onEditSupply: () -> Unit,
    onDelete: () -> Unit,
) {
    val cadenceStr = schedule.steps.joinToString(" → ") { GooseFormatter.amount(it.doseQuantity.amount, it.doseQuantity.unit).text }
    GooseSurface(
        tier = Tier.Slab,
        wash = Wash.None,
        cornerMark = false,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    ) {
        Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S4)) {
            GooseRow(
                model = RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = compoundName,
                    subtitle = cadenceStr,
                    accessory = RowSpec.Accessory.Value("Remove"),
                    action = Action("del_sched_${schedule.id}", "Remove"),
                ),
                leading = {},
                trailing = {},
                send = { onDelete() },
            )
            inventoryItem?.let { item ->
                GooseRow(
                    model = RowSpec(
                        mode = RowSpec.Mode.Compact,
                        title = "Supply",
                        accessory = RowSpec.Accessory.Value("${GooseFormatter.vialBalance(item.remainingAmount, item.unitLabel).text} left"),
                        action = Action("sup_${item.compoundId}", "Edit supply"),
                    ),
                    leading = {},
                    trailing = {},
                    send = { onEditSupply() },
                )
            }
        }
    }
}

@Composable
private fun LibraryCompoundItem(
    spec: PkCompoundSpec,
    onOverrideClick: (() -> Unit)?,
    onQuickLogClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    var sourceExpanded by remember(spec.id) { mutableStateOf(false) }
    val bioText = when (val m = spec.model) {
        is KineticModel.Bateman1Comp -> "F ${(m.bioavailability * 100.0).roundToInt()}%"
        is KineticModel.BimodalRelease -> "F ${(m.bioavailability * 100.0).roundToInt()}%"
        else -> spec.defaultRoute.label
    }
    GooseSurface(
        tier = Tier.Slab,
        wash = when (spec.provenance.sourceTier) {
            PkProvenanceTier.USER_OVERRIDE -> Wash.Active(Signal.Warning)
            PkProvenanceTier.USER_CUSTOM -> Wash.Active(Signal.Strain)
            else -> Wash.None
        },
        cornerMark = false,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    ) {
        Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S4)) {
            GooseRow(
                model = RowSpec(
                    mode = RowSpec.Mode.Standard,
                    title = spec.name,
                    subtitle = listOfNotNull(
                        spec.usualDose?.let { "Default ${GooseFormatter.amount(it.amount, it.unit).text}" }, spec.defaultRoute.label, GooseSourceLabel.pkFooterLabel(spec.provenance.sourceTier.name),
                    ).joinToString(" · "),
                    accessory = if (sourceExpanded) RowSpec.Accessory.ExpandedDisclosure else RowSpec.Accessory.Disclosure,
                    action = Action("expand_${spec.id}", spec.name),
                ),
                leading = {},
                trailing = {},
                send = { sourceExpanded = !sourceExpanded },
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("log_${spec.id}", "Log dose"))), send = { onQuickLogClick() })
                if (onOverrideClick != null) {
                    GoosePill(
                        PillSpec(
                            PillSpec.Kind.Chip,
                            listOf(Action("ov_${spec.id}", if (spec.isUserOverride) "Edit personal half-life" else "Personal half-life")),
                        ),
                        send = { onOverrideClick() },
                    )
                }
            }
            if (sourceExpanded) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    Text(
                        "${formatPeakTimingSummary(spec)} · ${formatHalfLifeSummary(spec)} · $bioText",
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    )
                    if (spec.qualitativeNotes.isNotBlank()) {
                        Text(spec.qualitativeNotes, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                    }
                    Text(spec.provenance.citation, style = GooseType.Caption.copy(color = tokens.contentTertiary))
                }
            }
        }
    }
}
