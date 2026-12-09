package com.noop.ui.nutrition

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.noop.core.CoreFood
import com.noop.ui.designsystem.GooseDivergingEffectBar
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs

@Composable
internal fun AheiDietQualityBlock(
    score: CoreFood.Score?,
    male: Boolean,
) {
    val tokens = GooseTheme.tokens
    if (score == null || score.loggedDays <= 0) {
        GooseSection(title = "Diet quality") {
            Text("Log meals across the week to unlock diet quality scoring.", style = GooseType.Body.copy(color = tokens.contentSecondary))
        }
        return
    }
    val ledger = remember(score, male) { GooseFoodPlanModels.buildAheiLedger(score, male) }
    val bars = remember(ledger) { GooseFoodPlanModels.buildAheiButterflyBars(ledger) }

    GooseSection(
        title = "Diet quality · ${ledger.scoreInt} / 100",
        trailingDoor = listOfNotNull(ledger.scoreLabel, ledger.nova4Text).joinToString(" · "),
    ) {
        Text("${ledger.loggedDays} logged days this week", style = GooseType.Caption.copy(color = tokens.contentSecondary))
        Spacer(Modifier.height(GooseSpacing.S8))
        bars.forEach { bar ->
            val signedNorm = (bar.signedPoints / 10.0).coerceIn(-1.0, 1.0)
            val color = if (bar.isDeduction) tokens.signalWarning else tokens.signalRecoveryHigh
            GooseRecordRow(
                title = bar.displayName,
                subtitle = "${bar.amountText} · goal ${bar.goalText}",
                trailingText = bar.signedPointsText,
                trailingColor = color,
                showChevron = false,
                belowContent = {
                    GooseDivergingEffectBar(value = signedNorm, color = color)
                },
            )
        }
    }
}

@Composable
internal fun NutrientsOverviewBlock(
    report: CoreFood.NutrientReport?,
    span: NutrientSpan,
    onSelectSpan: (NutrientSpan) -> Unit,
    pinnedKeys: List<String>,
    allExpanded: Boolean,
    expandedKey: String?,
    onToggleExpandAll: () -> Unit,
    onToggleExpandNutrient: (String) -> Unit,
    onTogglePin: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val rowsByKey = remember(report) { report?.rows.orEmpty().associateBy { it.nutrient } }

    GooseSection(
        title = "Micronutrients · 33 tracked",
        trailingDoor = if (allExpanded) "Pinned only" else "All 33",
        onTrailingClick = onToggleExpandAll,
    ) {
        GooseUnderlineTabs(
            items = NutrientSpan.entries.map { it to it.label },
            selected = span,
            onSelect = onSelectSpan,
        )
        if (report == null || report.rows.isEmpty()) {
            Text("Log catalog foods to inspect EFSA micronutrient coverage.", style = GooseType.Body.copy(color = tokens.contentSecondary))
            return@GooseSection
        }

        val groups = if (allExpanded) {
            EfsaNutrientGroup.entries.map { it.label to it.keys }
        } else {
            listOf("Pinned priority (${pinnedKeys.size}/4)" to pinnedKeys)
        }

        groups.forEach { (groupTitle, keys) ->
            Spacer(Modifier.height(GooseSpacing.S8))
            GooseSectionLabel(groupTitle)
            keys.forEach { key ->
                val row = rowsByKey[key]
                val value = if (span == NutrientSpan.WEEK) row?.average ?: 0.0 else row?.today ?: 0.0
                val ref = row?.reference
                val frac = GooseFoodPlanModels.computeNutrientBarFraction(value, ref)
                val tone = row?.let(GooseFoodPlanModels::classifyNutrientTone) ?: NutrientBarTone.MUTED
                val barColor = when (tone) {
                    NutrientBarTone.ON_TARGET -> tokens.signalRecoveryHigh
                    NutrientBarTone.ATTENTION -> tokens.signalWarning
                    NutrientBarTone.MUTED -> tokens.contentTertiary
                }
                val isOpen = expandedKey == key
                val isPinned = key in pinnedKeys
                val estTag = row?.let(GooseFoodPlanModels::formatEstimatedTag)
                val subtitle = listOfNotNull(
                    ref?.let { "${if (row.atMost) "≤ " else "target "}${GooseFoodPlanModels.formatNutrientAmount(it, key)}" },
                    estTag,
                ).joinToString(" · ").ifEmpty { null }

                GooseRecordRow(
                    title = GooseFoodPlanModels.nutrientDisplayName(key),
                    subtitle = subtitle,
                    trailingText = GooseFoodPlanModels.formatNutrientAmount(value, key),
                    expanded = isOpen,
                    showChevron = false,
                    onClick = { onToggleExpandNutrient(key) },
                    belowContent = {
                        GooseProportionTrack(shares = listOf(GooseProportionShare(frac, barColor)))
                    },
                )
                if (isOpen) {
                    Column(Modifier.padding(vertical = GooseSpacing.S4)) {
                        GooseTextDoor(
                            text = if (isPinned) "Unpin from top 4" else "Pin to top 4",
                            onClick = { onTogglePin(key) },
                        )
                        row?.topFoods.orEmpty().take(3).forEach { (foodName, amount) ->
                            GooseKeyValueRow(
                                key = foodName,
                                value = GooseFoodPlanModels.formatNutrientAmount(amount, key),
                                showRule = false,
                            )
                        }
                    }
                }
            }
        }
    }
}
