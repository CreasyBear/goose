package com.noop.ui.nutrition

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.concierge.CardResolutionState
import com.noop.concierge.ConciergeActionCard
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import kotlin.math.roundToInt

private val PLATE_SLOT_OPTIONS: List<Pair<String?, String>> = listOf(
    null to "Auto",
    "breakfast" to "Breakfast",
    "lunch" to "Lunch",
    "dinner" to "Dinner",
    "snack" to "Snack",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlateActionEditor(
    card: ConciergeActionCard.MealCard,
    itemConfidences: Map<Int, Double> = emptyMap(),
    submitting: Boolean = false,
    onConfirm: (ConciergeActionCard.MealCard) -> Unit,
    onDiscard: () -> Unit,
    onOpenFallback: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    var selectedSlot by remember(card.cardId) { mutableStateOf(card.mealSlot) }
    val rows = remember(card.cardId, card.items) {
        mutableStateListOf<EditablePlateEntry>().apply {
            card.items.forEachIndexed { idx, item ->
                val baseGrams = item.grams?.takeIf { it.isFinite() && it > 0.0 }
                val conf = itemConfidences[idx] ?: ConciergePlatePrompts.defaultConfidenceFor(item, card.confidence)
                add(EditablePlateEntry(id = idx, baseItem = item, origGrams = baseGrams, grams = baseGrams, confidence = conf))
            }
        }
    }

    val activeRows = rows.filterNot { it.removed }
    val totalKcal = activeRows.sumOf { it.scaledKcal }
    val totalProtein = activeRows.mapNotNull { it.scaledProteinG }.takeIf { it.isNotEmpty() }?.sum()
    val totalCarbs = activeRows.mapNotNull { it.scaledCarbsG }.takeIf { it.isNotEmpty() }?.sum()
    val totalFat = activeRows.mapNotNull { it.scaledFatG }.takeIf { it.isNotEmpty() }?.sum()

    GooseSection(
        title = resolveMealCardOverline(card.provenance),
        trailingDoor = card.provenance.badge,
        modifier = modifier,
    ) {
        GooseStatStrip(
            listOf(
                GooseStatCell("Kcal", totalKcal.roundToInt().toString()),
                GooseStatCell("Protein", totalProtein?.let { "${it.roundToInt()}g" } ?: "—"),
                GooseStatCell("Carbs", totalCarbs?.let { "${it.roundToInt()}g" } ?: "—"),
                GooseStatCell("Fat", totalFat?.let { "${it.roundToInt()}g" } ?: "—"),
            ),
        )
        Spacer(Modifier.height(GooseSpacing.S8))

        GooseUnderlineTabs(
            items = PLATE_SLOT_OPTIONS,
            selected = selectedSlot,
            onSelect = { selectedSlot = it },
        )

        if (shouldShowMealFallbackBanner(card, activeRows.size)) {
            val (bannerTitle, bannerDetail) = resolveMealFallbackBannerCopy(card)
            GooseStatusStrip(title = bannerTitle, detail = bannerDetail, dotColor = tokens.signalWarning)
            if (card.fallbackActions.isNotEmpty() && onOpenFallback != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    card.fallbackActions.forEach { action ->
                        GooseTextDoor(formatFallbackActionLabel(action), onClick = { onOpenFallback(action) })
                    }
                }
            }
        }

        activeRows.forEach { row ->
            val listIndex = rows.indexOfFirst { it.id == row.id }
            val lowConfidence = row.confidence < ConciergePlatePrompts.LOW_CONFIDENCE_THRESHOLD
            val matchBadge = resolvePlateItemBadge(row.baseItem, card.provenance)
            val subtitle = buildList {
                add(matchBadge)
                if (lowConfidence) add("Verify portion")
                row.scaledProteinG?.let { add("${it.roundToInt()}g P") }
            }.joinToString(" · ")
            if (row.grams != null) {
                Text(subtitle, style = GooseType.Caption.copy(color = if (lowConfidence) tokens.signalWarning else tokens.contentSecondary))
                GooseStepperRow(
                    title = row.baseItem.name, subtitle = null,
                    valueText = "${formatCompactPlateGrams(row.grams)} g · ${row.scaledKcal.roundToInt()} kcal",
                    onDecrement = { if (listIndex >= 0) rows[listIndex] = stepPlateRowGrams(rows[listIndex], -25.0) },
                    onIncrement = { if (listIndex >= 0) rows[listIndex] = stepPlateRowGrams(rows[listIndex], +25.0) },
                )
                GooseTextDoor("Remove item", onClick = { if (listIndex >= 0) rows[listIndex] = rows[listIndex].copy(removed = true) })
            } else {
                GooseRecordRow(
                    title = row.baseItem.name,
                    subtitle = subtitle,
                    trailingText = "${row.scaledKcal.roundToInt()} kcal",
                    onTrailingClick = { if (listIndex >= 0) rows[listIndex] = rows[listIndex].copy(removed = true) },
                    showChevron = false,
                )
            }
        }

        Spacer(Modifier.height(GooseSpacing.S8))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseGhostButton(
                text = "Discard",
                enabled = !submitting,
                onClick = onDiscard,
                modifier = Modifier.weight(0.36f),
            )
            GoosePrimaryButton(
                text = if (submitting) "Logging..." else "Confirm & log meal",
                icon = Icons.Rounded.Check,
                enabled = !submitting && activeRows.isNotEmpty() && card.state != CardResolutionState.PROCESSING,
                onClick = {
                    val updatedItems = activeRows.map { it.toMealCardItem() }
                    val confirmed = card.copy(
                        confirmed = true,
                        mealSlot = selectedSlot,
                        items = updatedItems,
                        totalKcal = updatedItems.sumOf { it.kcal },
                        proteinG = updatedItems.mapNotNull { it.proteinG }.takeIf { it.isNotEmpty() }?.sum(),
                        carbsG = updatedItems.mapNotNull { it.carbsG }.takeIf { it.isNotEmpty() }?.sum(),
                        fatG = updatedItems.mapNotNull { it.fatG }.takeIf { it.isNotEmpty() }?.sum(),
                    )
                    onConfirm(confirmed)
                },
                modifier = Modifier.weight(0.64f),
            )
        }
    }
}
