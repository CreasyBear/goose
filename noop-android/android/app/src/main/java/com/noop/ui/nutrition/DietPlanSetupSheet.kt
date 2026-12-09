package com.noop.ui.nutrition

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.core.CoreDietPlan
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import java.time.ZoneId
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun DietPlanSetupSheet(
    existingPlan: CoreDietPlan.Plan?,
    person: CoreDietPlan.Person,
    burnForPlan: Double?,
    kcalPerKg: Double?,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onSavePlan: (CoreDietPlan.Plan) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val todayKey = remember(zone) { DayKey.today(zone) }

    var goal by rememberSaveable { mutableStateOf(existingPlan?.goal ?: "lose") }
    var form by rememberSaveable { mutableStateOf(existingPlan?.form ?: "highProtein") }
    var addon by rememberSaveable { mutableStateOf(existingPlan?.addon) }
    var steering by rememberSaveable { mutableStateOf(existingPlan?.steering ?: "coached") }
    var pacePct by rememberSaveable { mutableStateOf((existingPlan?.pacePercent ?: 0.5).toFloat().coerceIn(0.1f, 1.2f)) }
    var goalWeightText by rememberSaveable {
        mutableStateOf(existingPlan?.goalWeightKg?.let { String.format(Locale.US, "%.1f", it) }.orEmpty())
    }
    var trainingDays by rememberSaveable { mutableStateOf(existingPlan?.trainingWeekdays?.toSet() ?: setOf(2, 4, 6)) }
    var hideNumbers by rememberSaveable { mutableStateOf(existingPlan?.hideNumbers ?: false) }

    val orderedForms = remember(existingPlan?.form) {
        GooseFoodPlanModels.buildOrderedDietForms(emptyList(), existingPlan?.form)
    }

    val draftPlan = remember(goal, form, addon, steering, pacePct, goalWeightText, trainingDays, hideNumbers) {
        val goalKg = goalWeightText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 25.0 }
        (existingPlan ?: CoreDietPlan.Plan(goal = goal, startDay = todayKey, startWeightKg = person.weightKg)).copy(
            goal = goal,
            form = form,
            addon = addon,
            steering = steering,
            pacePercent = pacePct.toDouble(),
            goalWeightKg = goalKg,
            trainingWeekdays = trainingDays.sorted(),
            hideNumbers = hideNumbers,
        )
    }

    val previewResolved = remember(draftPlan, person, burnForPlan, kcalPerKg, todayKey) {
        runCatchingCancellable { CoreDietPlan.resolve(draftPlan, person, burnForPlan, kcalPerKg, todayKey) }.getOrNull()
    }

    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        title = if (existingPlan != null) "Edit diet plan" else "Create diet plan",
        subtitle = previewResolved?.let {
            "${GooseFoodEnergyModels.formatKcalRounded(it.dayKcal)} kcal · ${it.dayProteinG.toInt()}g P · ${GooseFoodPlanModels.effortLabel(it.effort)}"
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(vertical = GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            GooseSection(title = "Goal") {
                GooseUnderlineTabs(
                    items = GooseFoodPlanModels.DIET_GOALS,
                    selected = goal,
                    onSelect = { goal = it },
                )
                if (goal == "lose" || goal == "gain") {
                    Spacer(Modifier.height(GooseSpacing.S8))
                    Text(
                        text = "Weekly pace · ${String.format(Locale.US, "%.2f%%", pacePct)} body weight/wk",
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    )
                    Slider(
                        value = pacePct,
                        onValueChange = { pacePct = it },
                        valueRange = 0.15f..1.0f,
                    )
                    GooseTextField(
                        value = goalWeightText,
                        onValueChange = { goalWeightText = it },
                        placeholder = "Goal weight (kg, optional)",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            GooseSection(title = "Dietary pattern") {
                GooseUnderlineTabs(
                    items = orderedForms.map { it to GooseFoodPlanModels.formLabel(it) },
                    selected = form,
                    onSelect = { form = it },
                )
                Text(GooseFoodPlanModels.formSummary(form), style = GooseType.Caption.copy(color = tokens.contentSecondary))
                GooseUnderlineTabs(
                    items = GooseFoodPlanModels.DIET_ADDONS,
                    selected = addon,
                    onSelect = { addon = it },
                )
            }

            GooseSection(title = "Steering & training days", showBottomRule = false) {
                GooseUnderlineTabs(
                    items = GooseFoodPlanModels.DIET_STEERING_OPTIONS,
                    selected = steering,
                    onSelect = { steering = it },
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    GooseFoodPlanModels.WEEKDAY_ORDER_IOS.forEach { wd ->
                        val active = wd in trainingDays
                        GooseTextDoor(
                            text = if (active) "✓ ${GooseFoodPlanModels.weekdayShortLabel(wd)}" else GooseFoodPlanModels.weekdayShortLabel(wd),
                            onClick = { trainingDays = if (active) trainingDays - wd else trainingDays + wd },
                        )
                    }
                }
                GooseSwitchRow(
                    title = "Hide daily calorie numbers",
                    subtitle = "Focus on food quality & protein habits without numeric targets",
                    checked = hideNumbers,
                    onCheckedChange = { hideNumbers = it },
                )
                previewResolved?.notes.orEmpty().mapNotNull(GooseFoodPlanModels::planNoteText).forEach { note ->
                    Text(note, style = GooseType.Caption.copy(color = tokens.signalWarning))
                }
                Spacer(Modifier.height(GooseSpacing.S8))
                GoosePrimaryButton(
                    text = if (existingPlan != null) "Save plan" else "Start plan",
                    onClick = { onSavePlan(draftPlan) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
