package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSearchField
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseSourceLabel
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
    if (lowSupplyItems.isNotEmpty()) {
        item(key = "pk_low_supply_strip", contentType = "pk_low_supply") {
            LowSupplyBlock(
                items = lowSupplyItems,
                allCompounds = snap24h?.allCompounds.orEmpty(),
                onOpenSupply = onOpenSupply,
            )
        }
    }

    if (scheduledSuggestions.isNotEmpty() && snap24h != null && isToday) {
        item(key = "pk_24h_sched_banner", contentType = "pk_sched_banner") {
            ScheduledSuggestionsBlock(
                suggestions = scheduledSuggestions,
                onConfirmScheduled = onConfirmScheduled,
            )
        }
    }

    if (snap24h != null && chart24hModel != null && chart24hModel.series.isNotEmpty()) {
        item(key = "pk_active_header", contentType = "section_header") {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                GooseSectionLabel("Active systemic profiles")
            }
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
        GooseStatStrip(
            listOf(
                GooseStatCell("Schedule", "+ New", onClick = { onOpenSheet(PkSheetRequest(mode = PkSheetMode.SCHEDULE)) }),
                GooseStatCell("Supply", "Presets", onClick = {
                    onOpenSheet(PkSheetRequest(mode = PkSheetMode.LOG_DOSE, supplyTab = PkReconstitutionSheetTab.VIAL_U100))
                }),
                GooseStatCell("Custom", "+ Add", onClick = { onOpenSheet(PkSheetRequest(mode = PkSheetMode.CUSTOM)) }),
                GooseStatCell("Half-life", "Personal", onClick = { onOpenSheet(PkSheetRequest(mode = PkSheetMode.HALF_LIFE_OVERRIDE)) }),
            ),
        )
    }

    if (snap24h != null && snap24h.activeSchedules.isNotEmpty()) {
        item(key = "pk_sched_list_hdr", contentType = "section_header") {
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                GooseSectionLabel("Active titration & recurring schedules")
            }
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
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
            GooseSectionLabel("Clinical library (${ledgerDerived.clinicalCompounds.size})")
        }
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
            GooseSection(
                title = "dose.wiki reference (${ledgerDerived.doseWikiCompounds.size} · CC0)",
                trailingDoor = if (ledgerDerived.showDoseWikiRows) "Hide" else "Browse",
                onTrailingClick = onToggleDoseWiki,
            ) {
                Text(
                    text = "Duration phase window (dose.wiki CC0) — not blood concentration",
                    style = GooseType.Caption.copy(color = GooseTheme.tokens.contentSecondary),
                )
                if (ledgerDerived.showDoseWikiRows) {
                    Spacer(Modifier.height(GooseSpacing.S8))
                    GooseSearchField(
                        query = doseWikiQuery,
                        onQueryChange = onDoseWikiQueryChange,
                        placeholder = "Search CC0 reference (name or alias)",
                    )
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
    GooseSection(title = "Supply") {
        items.forEach { item ->
            val spec = specsById[item.compoundId.lowercase(Locale.US)]
            GooseRecordRow(
                title = spec?.let { formatPkChipLabel(it) } ?: formatPkChipLabel(item.compoundId, item.compoundId),
                trailingText = "${formatTrimmedPlotNumber(item.remainingAmount)} ${item.unitLabel} left",
                trailingColor = GooseTheme.tokens.signalWarning,
                onClick = { onOpenSupply(item.compoundId) },
            )
        }
    }
}

@Composable
internal fun ScheduledSuggestionsBlock(
    suggestions: List<PkScheduledDoseSuggestion>,
    onConfirmScheduled: (PkScheduledDoseSuggestion) -> Unit,
) {
    suggestions.forEach { sug ->
        GooseSection(title = "Scheduled", trailingDoor = "Log", onTrailingClick = { onConfirmScheduled(sug) }) {
            GooseRecordRow(
                title = "${formatConsumerCompoundName(sug.compoundId, sug.compoundName)} ${sug.quantity.formatCompact()}",
                trailingText = "Due today",
                showChevron = false,
            )
        }
    }
}

@Composable
private fun ActiveProfileItem(
    series: Pk24hTraceSeries,
    spec: PkCompoundSpec?,
    zone: ZoneId,
    onEditOverride: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val dates = BindModelClock()
    val accent = GooseCompoundColors.forCompound(series.compoundId, tokens)
    val peakStr = formatActiveCompoundPeakSummary(series)
    val metaLine = if (spec != null) "$peakStr · ${formatPeakTimingSummary(spec)} · ${formatHalfLifeSummary(spec)}" else peakStr
    val clearAt = series.clearBelowEpochSec?.let { dates.time(it, zone) }
    val trailing = when {
        series.isUserOverride -> "Personal"
        clearAt != null -> "${if (series.isPhaseEnvelope) "Ends" else "Clear"} $clearAt"
        else -> null
    }
    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
        GooseRecordRow(
            title = series.compoundName,
            subtitle = metaLine,
            subtitleMaxLines = 2,
            leadingDotColor = accent,
            trailingText = trailing,
            trailingColor = if (series.isUserOverride) tokens.signalWarning else tokens.signalLabActive,
            onClick = onEditOverride,
            showChevron = onEditOverride != null,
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
    val tokens = GooseTheme.tokens
    val cadenceStr = schedule.steps.joinToString(" → ") { it.doseQuantity.formatCompact() }
    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
        GooseRecordRow(
            title = compoundName,
            subtitle = cadenceStr,
            trailingText = "Remove",
            trailingColor = tokens.signalWarning,
            onClick = onDelete,
            showChevron = false,
            belowContent = inventoryItem?.let { item ->
                { SupplyStatusLine(item = item, onClick = onEditSupply) }
            },
        )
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
    val tierColor = when (spec.provenance.sourceTier) {
        PkProvenanceTier.USER_OVERRIDE -> tokens.signalWarning
        PkProvenanceTier.USER_CUSTOM -> tokens.signalStrain
        else -> tokens.contentTertiary
    }
    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
        GooseRecordRow(
            title = spec.name,
            subtitle = "Default ${spec.defaultDose.formatCompact()} · ${spec.defaultRoute.label}",
            subtitleMaxLines = 2,
            trailingText = GooseSourceLabel.pkFooterLabel(spec.provenance.sourceTier.name),
            trailingColor = tierColor,
            expanded = sourceExpanded,
            showChevron = false,
            onClick = { sourceExpanded = !sourceExpanded },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseTextDoor("Log dose", onClick = onQuickLogClick)
            if (onOverrideClick != null) {
                GooseTextDoor(
                    text = if (spec.isUserOverride) "Edit personal half-life" else "Personal half-life",
                    onClick = onOverrideClick,
                )
            }
        }
        if (sourceExpanded) {
            Text(
                "${formatPeakTimingSummary(spec)} · ${formatHalfLifeSummary(spec)} · $bioText",
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
            Spacer(Modifier.height(GooseSpacing.S4))
            if (spec.qualitativeNotes.isNotBlank()) {
                Text(spec.qualitativeNotes, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                Spacer(Modifier.height(GooseSpacing.S4))
            }
            Text(spec.provenance.citation, style = GooseType.Caption.copy(color = tokens.contentTertiary))
            Spacer(Modifier.height(GooseSpacing.S8))
        }
    }
}
