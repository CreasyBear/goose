package com.noop.ui.nutrition

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.today.LivePlateTargetSnapshot
import com.noop.ui.biohack.StagedIntakeItem
import kotlin.math.roundToInt

@Composable
internal fun FoodPlateSummaryView(
    snapshot: LivePlateTargetSnapshot,
    stagedItems: List<StagedIntakeItem>,
    selectedPlateKey: String?,
    saveMealExpanded: Boolean,
    saveMealName: String,
    submitting: Boolean,
    primaryCtaLabel: String,
    onSelectPlateChip: (String) -> Unit,
    onStepPlateCount: (String, Int) -> Unit,
    onRemovePlateItem: (String) -> Unit,
    onToggleSaveMeal: () -> Unit,
    onSaveMealNameChange: (String) -> Unit,
    onCommit: () -> Unit,
    compactForIme: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val foodCount = stagedItems.count { it is StagedIntakeItem.Food }
    val totalAfter = (snapshot.eatenKcal + snapshot.plateKcal).roundToInt()
    val remainingText = snapshot.targetKcal?.takeIf { it > 0.0 }?.let { target ->
        val diff = (target - (snapshot.eatenKcal + snapshot.plateKcal)).roundToInt()
        if (diff >= 0) "$diff left" else "${-diff} over"
    } ?: "No target"

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceDock),
    ) {
        GooseHairlineDivider()
        if (!compactForIme) {
            GooseStatStrip(
                listOf(
                    GooseStatCell("Eaten", totalAfter.toString(), if (snapshot.plateKcal > 0.0) "+${snapshot.plateKcal.roundToInt()} plate" else "kcal"),
                    GooseStatCell("Remaining", remainingText, snapshot.targetKcal?.let { "of ${it.roundToInt()}" }),
                    GooseStatCell("Protein", "${(snapshot.eatenProteinG + snapshot.plateProteinG).roundToInt()}g"),
                    GooseStatCell("Carbs · Fat", "${(snapshot.eatenCarbsG + snapshot.plateCarbsG).roundToInt()}g · ${(snapshot.eatenFatG + snapshot.plateFatG).roundToInt()}g"),
                ),
                showTopRule = false,
            )
            val denom = (snapshot.targetKcal?.takeIf { it > 0.0 } ?: maxOf(snapshot.eatenKcal + snapshot.plateKcal, 2000.0)).toFloat()
            Column(Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)) {
                GooseProportionTrack(
                    shares = listOf(
                        GooseProportionShare((snapshot.eatenKcal.toFloat() / denom).coerceIn(0f, 1f), tokens.contentSecondary),
                        GooseProportionShare((snapshot.plateKcal.toFloat() / denom).coerceIn(0f, 1f), tokens.signalStrain),
                    ),
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Eaten $totalAfter kcal", style = GooseType.Caption.copy(color = tokens.contentPrimary))
                Text(remainingText, style = GooseType.Caption.copy(color = tokens.contentSecondary))
            }
        }

        if (snapshot.bedtimeWarningLabel != null && foodCount > 0) {
            GooseStatusStrip(title = snapshot.bedtimeWarningLabel, dotColor = tokens.signalWarning)
        }

        if (stagedItems.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Plate (${stagedItems.size})", style = GooseType.TabularSmall.copy(color = tokens.contentSecondary))
                    if (foodCount >= 1) {
                        GooseTextDoor(
                            text = if (saveMealExpanded) "Hide save meal" else "Save as meal",
                            onClick = onToggleSaveMeal,
                        )
                    }
                }

                stagedItems.forEach { item ->
                    val selected = item.key == selectedPlateKey
                    val label = when (item) {
                        is StagedIntakeItem.Food -> item.formatChipText()
                        is StagedIntakeItem.Dose -> item.formatChipText()
                    }
                    GooseRecordRow(
                        title = label,
                        leadingDotColor = if (selected) tokens.signalStrain else null,
                        onClick = { onSelectPlateChip(item.key) },
                        showChevron = false,
                        trailingContent = {
                            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                                GooseTextDoor("−", onClick = { onStepPlateCount(item.key, -1) })
                                GooseTextDoor("+", onClick = { onStepPlateCount(item.key, +1) })
                                GooseTextDoor("×", onClick = { onRemovePlateItem(item.key) })
                            }
                        },
                    )
                }

                if (saveMealExpanded && foodCount >= 1) {
                    GooseTextField(
                        value = saveMealName,
                        onValueChange = onSaveMealNameChange,
                        placeholder = "Saved meal name (e.g. Post-lift bowl)",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(Modifier.height(GooseSpacing.S4))
                GoosePrimaryButton(
                    text = if (submitting) "Logging..." else primaryCtaLabel,
                    enabled = !submitting,
                    onClick = onCommit,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
