package com.noop.ui.today

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.noop.ui.designsystem.GooseDivergingEffectBar
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.JournalImpactItemUi
import com.noop.ui.biohack.JournalImpactOutcomeFilter
import com.noop.ui.biohack.formatImpactDeltaWithUnit
import com.noop.ui.biohack.partitionJournalImpactTiers
import java.util.Locale
import kotlin.math.abs

@Composable
internal fun JournalImpactContent(
    items: List<JournalImpactItemUi>?,
    onOpenCheckIn: () -> Unit,
    onOpenImpactDetail: (canonical: String, outcome: String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var selectedOutcome by rememberSaveable { mutableStateOf(JournalImpactOutcomeFilter.ALL) }
    var noClearExpanded by rememberSaveable { mutableStateOf(false) }
    var showAllBuilding by rememberSaveable { mutableStateOf(false) }

    val partition = remember(items, selectedOutcome) {
        if (items.isNullOrEmpty()) null else partitionJournalImpactTiers(items, selectedOutcome)
    }
    val verifiedMaxAbs = remember(partition) {
        partition?.verifiedSignals?.takeIf { it.isNotEmpty() }
            ?.maxOf { maxOf(abs(it.ciLow), abs(it.ciHigh), abs(it.effectDelta)) }?.coerceAtLeast(1.0) ?: 1.0
    }
    val noClearMaxAbs = remember(partition) {
        partition?.noClearEffect?.takeIf { it.isNotEmpty() }
            ?.maxOf { maxOf(abs(it.ciLow), abs(it.ciHigh), abs(it.effectDelta)) }?.coerceAtLeast(1.0) ?: 1.0
    }
    val visibleBuilding = remember(partition, showAllBuilding) {
        val list = partition?.building.orEmpty()
        if (showAllBuilding || list.size <= 5) list else list.take(5)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = GooseSpacing.S32),
    ) {
        when {
            items == null -> item(key = "impact_loading", contentType = "status") {
                Column(modifier = Modifier.padding(GooseSpacing.S16)) {
                    GooseStatusStrip(
                        title = "Computing behavior impact",
                        detail = "Detrended 30d baseline · 95% confidence range",
                    )
                }
            }
            items.isEmpty() -> item(key = "impact_empty", contentType = "empty") {
                Column(modifier = Modifier.padding(GooseSpacing.S16)) {
                    GooseEmptyState(
                        title = "No impact data yet",
                        reason = "Log Yes and No days in Check-In to measure personal recovery associations.",
                        actionLabel = "Check-In",
                        onAction = onOpenCheckIn,
                    )
                }
            }
            partition != null -> {
                item(key = "impact_outcome_filters", contentType = "filter_strip") {
                    GooseUnderlineTabs(
                        items = JournalImpactOutcomeFilter.entries.map { it to it.label },
                        selected = selectedOutcome,
                        onSelect = { selectedOutcome = it },
                    )
                }

                item(key = "verified_header", contentType = "panel_header") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S12)) {
                        GooseSectionLabel(
                            title = "Clear signals",
                            trailing = "${partition.verifiedSignals.size} clear",
                        )
                    }
                }
                if (partition.verifiedSignals.isEmpty()) {
                    item(key = "verified_empty", contentType = "empty_text") {
                        val scopeText = if (selectedOutcome == JournalImpactOutcomeFilter.ALL) {
                            "No behavior pairs show a statistically clear difference yet."
                        } else {
                            "No ${selectedOutcome.label} pairs show a statistically clear difference yet."
                        }
                        Text(
                            text = scopeText,
                            style = GooseType.Caption.copy(color = tokens.contentSecondary),
                            modifier = Modifier.padding(horizontal = GooseSpacing.S16),
                        )
                    }
                } else {
                    itemsIndexed(
                        items = partition.verifiedSignals,
                        key = { idx, row -> "verified_${row.canonical}|${row.outcome}|${row.lagLabel}_$idx" },
                        contentType = { _, _ -> "impact_ranked" },
                    ) { _, row ->
                        JournalImpactEntry(
                            row = row,
                            maxAbs = verifiedMaxAbs,
                            tokens = tokens,
                            onClick = { onOpenImpactDetail(row.canonical, row.outcome) },
                        )
                    }
                }

                if (partition.noClearEffect.isNotEmpty()) {
                    item(key = "noclear_header", contentType = "accordion_header") {
                        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S16)) {
                            Spacer(Modifier.height(GooseSpacing.S16))
                            GooseRecordRow(
                                title = "No clear effect (${partition.noClearEffect.size})",
                                subtitle = "Confidence range spans zero or needs more days",
                                showChevron = false,
                                expanded = noClearExpanded,
                                onClick = { noClearExpanded = !noClearExpanded },
                            )
                            GooseHairlineDivider()
                        }
                    }
                    if (noClearExpanded) {
                        itemsIndexed(
                            items = partition.noClearEffect,
                            key = { idx, row -> "noclear_${row.canonical}|${row.outcome}|${row.lagLabel}_$idx" },
                            contentType = { _, _ -> "impact_ranked" },
                        ) { _, row ->
                            JournalImpactEntry(
                                row = row,
                                maxAbs = noClearMaxAbs,
                                tokens = tokens,
                                onClick = { onOpenImpactDetail(row.canonical, row.outcome) },
                            )
                        }
                    }
                }

                if (partition.building.isNotEmpty()) {
                    item(key = "building_header", contentType = "panel_header") {
                        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S12)) {
                            Spacer(Modifier.height(GooseSpacing.S8))
                            GooseSectionLabel(
                                title = "Building sample size",
                                trailing = "${partition.building.size} tracked",
                            )
                        }
                    }
                    itemsIndexed(
                        items = visibleBuilding,
                        key = { idx, row -> "building_${row.canonical}|${row.outcome}_$idx" },
                        contentType = { _, _ -> "impact_building" },
                    ) { _, row ->
                        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S16)) {
                            GooseRecordRow(
                                title = row.displayName,
                                subtitle = row.outcome,
                                trailingText = "${row.minGroupCount}/${row.target} days",
                                showChevron = false,
                                onClick = { onOpenImpactDetail(row.canonical, row.outcome) },
                                belowContent = {
                                    GooseProportionTrack(
                                        shares = listOf(GooseProportionShare(row.minGroupCount.toFloat() / row.target.toFloat(), tokens.contentSecondary)),
                                    )
                                },
                            )
                            GooseHairlineDivider()
                        }
                    }
                    if (partition.building.size > 5) {
                        item(key = "building_toggle", contentType = "toggle_button") {
                            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S16)) {
                                GooseTextDoor(
                                    text = if (showAllBuilding) "Show top 5" else "Show all ${partition.building.size} tracked",
                                    onClick = { showAllBuilding = !showAllBuilding },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JournalImpactEntry(
    row: JournalImpactItemUi.ImpactRanked,
    maxAbs: Double,
    tokens: GooseTokens,
    onClick: () -> Unit,
) {
    val barColor = journalImpactColor(row, tokens)
    val totalDays = row.nYes + row.nNo
    val working = remember(row) {
        GooseMethodWorking.journalImpact(
            effect = row.effectDelta,
            ciLow = row.ciLow,
            ciHigh = row.ciHigh,
            nWith = row.nYes,
            nWithout = row.nNo,
            fdrP = null,
            lagDays = parseLagDays(row.lagLabel),
            unit = outcomeUnit(row.outcome),
        )
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S16)) {
        GooseRecordRow(
            title = row.displayName,
            subtitle = "${row.outcome} · ${row.lagLabel} · $totalDays days",
            trailingText = formatImpactDeltaWithUnit(row.outcome, row.effectDelta),
            trailingColor = barColor,
            onClick = onClick,
            belowContent = {
                GooseDivergingEffectBar(
                    value = row.effectDelta / maxAbs,
                    color = barColor,
                    ci = (row.ciLow / maxAbs)..(row.ciHigh / maxAbs),
                )
            },
        )
        GooseMethodDisclosure(working)
        GooseHairlineDivider()
    }
}

private fun journalImpactColor(row: JournalImpactItemUi.ImpactRanked, tokens: GooseTokens): Color = when {
    !row.excludesZero || !row.fdrSignificant -> tokens.contentTertiary
    row.isPositiveForOutcome -> tokens.signalRecoveryHigh
    else -> tokens.signalRecoveryLow
}

private fun parseLagDays(lagLabel: String): Int {
    val lower = lagLabel.lowercase(Locale.US)
    if (lower.contains("next") || lower.contains("+1")) return 1
    return Regex("""\+(\d+)""").find(lower)?.groupValues?.get(1)?.toIntOrNull() ?: 0
}

private fun outcomeUnit(outcome: String): String = when (outcome.lowercase(Locale.US)) {
    "hrv" -> "ms"
    "rhr", "resting hr" -> "bpm"
    "sleep" -> "min"
    else -> "%"
}
