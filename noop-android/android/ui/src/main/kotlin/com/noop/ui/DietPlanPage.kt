package com.noop.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import com.noop.readmodel.DietPlanIntent
import com.noop.readmodel.DietPlanState
import com.noop.readmodel.PageAction
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.components.GooseText
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * Design B Diet Plan detail & typed setup page (`DC-P3FBW-119`, Screen Row 25).
 *
 * Transfers `DC-COREDB-2619..2624` (typed diet plan setup form, unit conversion/validation,
 * hide-numbers option, and dirty-draft confirmation) cleanly into `:ui` before `DietPlanSetupSheet.kt`
 * is retired (`DC-P3FBW-163`).
 *
 * Contract invariants (`DC-P3FBW-119`, `DC-P3FBW-151`, `DC-P3FBW-170`, `DC-P3FBW-543`):
 * - Supports no-plan state, inline setup/edit capture pane, weigh-in entry, pending weekly coached
 *   update (`state.changePending`, never auto-acknowledged until durable save), hidden numbers
 *   omission (`"numbers_hidden" in state.missingReasons`), assumption source disclosure, Sample Mode
 *   read-only isolation, and two-step End Plan confirmation.
 * - Module invariant: strictly `:design` + `:readmodel` only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
public fun DietPlanPage(
    state: DietPlanState,
    send: (DietPlanIntent) -> Unit,
    editorEffect: @Composable (requestClose: () -> Unit) -> Unit = {},
    saveSetup: suspend (DietPlanIntent) -> Boolean = {
        send(it)
        // Only a host with a save receipt can confirm that the draft is safe to close.
        false
    },
) {
    val tokens = GooseTheme.tokens
    val source = state.source
    val targetKcal = state.targetKcal
    val weeklyChangeKg = state.weeklyChangeKg
    val isSample = source == "sample"
    val isLoading = "loading" in state.missingReasons
    val isFailed = state.missingReasons.any { it == "failed" || it == "unavailable" }
    val hasNoPlan = "no_active_plan" in state.missingReasons && targetKcal == null && "numbers_hidden" !in state.missingReasons
    val hideNumbers = "numbers_hidden" in state.missingReasons
    val assumedBurn = "burn_basis_assumed" in state.missingReasons

    // A journal refresh is not a request to discard the draft.
    var setupOpen by rememberSaveable(state.dayISO, state.generation, isSample) { mutableStateOf(false) }
    val weightScope = rememberCoroutineScope()
    var weightText by rememberSaveable(state.dayISO, state.zoneID, state.generation, isSample) {
        mutableStateOf<String?>(null)
    }
    var weightRefused by rememberSaveable(state.dayISO, state.zoneID, state.generation, isSample) {
        mutableStateOf(false)
    }
    var weightSaving by remember(state.dayISO, state.zoneID, state.generation, isSample) { mutableStateOf(false) }
    var weightEdit by remember { mutableStateOf(0) }
    var confirmEndOpen by rememberSaveable(state.dayISO) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.page)
            .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16)
            .testTag("diet_plan_page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        if (isLoading) {
            FoodStateBanner(
                title = "Loading diet plan",
                detail = "Resolving targets and weigh-in trend.",
                actionLabel = null,
                onAction = null,
            )
            return@Column
        }

        if (isFailed) {
            FoodStateBanner(
                title = "Could not load diet plan",
                detail = "Your stored plan is unchanged. Try reading again.",
                actionLabel = "Try again",
                onAction = {
                    send(DietPlanIntent(PageAction.retry, state.generation, state.dayISO, null, null, null, null))
                },
            )
            return@Column
        }

        if (setupOpen && !isSample) {
            DietPlanTypedSetupForm(
                state = state,
                editorEffect = editorEffect,
                onClose = { setupOpen = false },
                onSaveDraft = { encodedPlanJson ->
                    saveSetup(
                        DietPlanIntent(
                            PageAction.save,
                            state.generation,
                            state.dayISO,
                            "diet_plan",
                            null,
                            encodedPlanJson,
                            "save_plan:${state.dayISO}:${state.revision}",
                        ),
                    )
                },
            )
            return@Column
        }

        if (hasNoPlan) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                GooseText(text = "No plan yet", role = GooseType.SectionTitle, color = tokens.textPrimary)
                GooseText(
                    text = "A plan sets a target for each day, worked out from what you burn, and adjusts calmly as your weight trend settles.",
                    role = GooseType.Body,
                    color = tokens.textSecondary,
                )
                if (isSample) {
                    GooseText(
                        text = "Sample preview is read-only. Exit Sample Mode to save a personal plan.",
                        role = GooseType.Detail,
                        color = tokens.textTertiary,
                    )
                }
                FoodActionPill(
                    label = "Set up a plan",
                    primary = true,
                    enabled = !isSample,
                    testTag = "diet_plan_setup_cta",
                    onClick = {
                        setupOpen = true
                        send(DietPlanIntent(PageAction.edit, state.generation, state.dayISO, "setup", null, null, null))
                    },
                )
            }
            return@Column
        }

        // Active Plan Header & Daily Target (omits figures when hideNumbers is active)
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseText(
                text = if (assumedBurn) "Active plan · Formula TDEE assumed" else "Active plan · Strap expenditure",
                role = GooseType.Detail,
                color = tokens.textSecondary,
            )

            if (hideNumbers) {
                GooseText(
                    text = "Numbers hidden",
                    role = GooseType.PageTitle,
                    color = tokens.textPrimary,
                )
                GooseText(
                    text = "Targets and weigh-in figures are hidden by your plan setting. Coaching guidance continues below.",
                    role = GooseType.Body,
                    color = tokens.textSecondary,
                )
            } else if (targetKcal != null) {
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    GooseDotMatrixText(
                        text = formatFoodInt(targetKcal),
                        style = GooseType.HeroNight,
                        color = tokens.textPrimary,
                        unitForSemantics = "kcal daily target",
                        testTag = "diet_plan_target_kcal",
                    )
                    GooseText(
                        text = "kcal target",
                        role = GooseType.FigureUnit,
                        color = tokens.textSecondary,
                        modifier = Modifier.padding(bottom = GooseSpacing.S4),
                    )
                }
            }
        }

        // Pending Weekly Coached Adjustment (`DC-P3FBW-170`, `DC-P3FBW-543`)
        if (state.changePending) {
            FoodStateBanner(
                title = "Weekly check-in ready",
                detail = "A coached target adjustment is ready for this week. Targets only update once saved.",
                actionLabel = if (isSample) null else "Apply weekly update",
                onAction = if (isSample) {
                    null
                } else {
                    {
                        send(
                            DietPlanIntent(
                                PageAction.confirm,
                                state.generation,
                                state.dayISO,
                                "weekly_adjustment",
                                null,
                                "apply_weekly",
                                "weekly:${state.dayISO}:${state.revision}",
                            ),
                        )
                    }
                },
            )
        }

        // Macro Targets (hidden when hideNumbers == true)
        if (!hideNumbers && state.trainingGoals.size >= 4) {
            Column(modifier = Modifier.fillMaxWidth()) {
                FoodSectionHeader(title = "Daily targets", count = null, actionLabel = null, onAction = null)
                Spacer(Modifier.height(GooseSpacing.S8))

                FoodSummaryMetricRow(
                    title = "Protein",
                    subtitle = null,
                    valueText = state.trainingGoals[1]?.let { "${formatFoodInt(it)} g" } ?: "—",
                )
                FoodDivider()
                FoodSummaryMetricRow(
                    title = "Carbs",
                    subtitle = null,
                    valueText = state.trainingGoals[2]?.let { "${formatFoodInt(it)} g" } ?: "—",
                )
                FoodDivider()
                FoodSummaryMetricRow(
                    title = "Fat",
                    subtitle = null,
                    valueText = state.trainingGoals[3]?.let { "${formatFoodInt(it)} g" } ?: "—",
                )
            }
        }

        // Weigh-ins & Weekly Trend
        if (!hideNumbers) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                val latestKg = state.weighInsKg.lastOrNull()
                val canWeighIn = !isSample && source != null
                FoodSectionHeader(
                    title = "Weight trend",
                    count = state.weighInsKg.size.takeIf { it > 0 },
                    actionLabel = if (canWeighIn && !weightSaving) "Log weigh-in ›" else null,
                    onAction = {
                        if (canWeighIn && !weightSaving) {
                            weightEdit++
                            weightRefused = false
                            weightText = if (weightText == null) formatFoodOneDecimal(latestKg ?: 75.0) else null
                        }
                    },
                )

                if (state.weighInsKg.size >= 2) {
                    val minW = (state.weighInsKg.minOrNull() ?: 60.0) - 1.0
                    val maxW = (state.weighInsKg.maxOrNull() ?: 80.0) + 1.0
                    GooseMeter(
                        model = MeterSpec(
                            mode = MeterSpec.Mode.Spark,
                            samples = state.weighInsKg,
                            domain = minW..maxW,
                            signal = Signal.Neutral,
                            spoken = "Weigh-in trend ending at ${formatFoodOneDecimal(state.weighInsKg.last())} kilograms",
                        ),
                    )
                }

                FoodSummaryMetricRow(
                    title = "Latest weigh-in",
                    subtitle = weeklyChangeKg?.let { rate ->
                        val dir = if (rate >= 0.0) "+" else "−"
                        "$dir${String.format(Locale.US, "%.2f", abs(rate))} kg / week"
                    } ?: "Log 6 weigh-ins for trend pace",
                    valueText = latestKg?.let { "${formatFoodOneDecimal(it)} kg" } ?: "—",
                )

                val draft = weightText
                if (draft != null && canWeighIn) {
                    DietPlanWeighInCaptureBox(
                        text = draft,
                        saving = weightSaving,
                        refused = weightRefused,
                        onEdit = { text ->
                            if (text != weightText) {
                                weightEdit++
                                weightRefused = false
                                weightText = text
                            }
                        },
                        onSaveKg = { kg ->
                            if (weightSaving || weightText != draft) return@DietPlanWeighInCaptureBox
                            val edit = weightEdit
                            val intent = DietPlanIntent(
                                PageAction.save, state.generation, state.dayISO, "weigh_in", null,
                                "weightKg=$kg", "weigh_in:${state.dayISO}:$kg",
                            )
                            weightSaving = true
                            weightScope.launch {
                                try {
                                    // Use the host's receipt path once. An edit made while
                                    // awaiting it belongs to a different submission.
                                    val saved = saveSetup(intent)
                                    if (weightEdit == edit) {
                                        weightRefused = !saved
                                        if (saved) weightText = null
                                    }
                                } finally {
                                    weightSaving = false
                                }
                            }
                        },
                    )
                }
            }
        }

        // Weekly Coaching Advice
        if (state.advice.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                FoodSectionHeader(title = "This week", count = state.advice.size, actionLabel = null, onAction = null)
                Spacer(Modifier.height(GooseSpacing.S8))

                state.advice.forEachIndexed { idx, item ->
                    key(item) {
                        if (idx > 0) FoodDivider()
                        FoodNavigableRow(
                            title = item.substringBefore(':').replace('_', ' ').replaceFirstChar { it.uppercaseChar() },
                            subtitle = item.substringAfter(':', "").replace('_', ' ').ifBlank { null },
                            trailing = "›",
                            onClick = {
                                send(DietPlanIntent(PageAction.selectItem, state.generation, state.dayISO, item, null, null, null))
                            },
                        )
                    }
                }
            }
        }

        // Edit or End Plan Actions (`DC-P3FBW-151`: retain confirmation, stay on page on failure)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            FoodActionPill(
                label = "Edit plan",
                primary = false,
                enabled = !isSample,
                onClick = { setupOpen = true },
            )
            FoodActionPill(
                label = "End plan",
                primary = false,
                destructive = true,
                enabled = !isSample,
                testTag = "diet_plan_end_cta",
                onClick = { confirmEndOpen = true },
            )
        }

        if (confirmEndOpen) {
            FoodStateBanner(
                title = "End current diet plan?",
                detail = "Your food log and weigh-ins stay intact. Daily calorie targets will clear once ending succeeds.",
                actionLabel = "Confirm end plan",
                onAction = {
                    confirmEndOpen = false
                    send(
                        DietPlanIntent(
                            PageAction.delete,
                            state.generation,
                            state.dayISO,
                            "end_plan",
                            null,
                            "__END_PLAN__",
                            "end_plan:${state.dayISO}:${state.revision}",
                        ),
                    )
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun DietPlanTypedSetupForm(
    state: DietPlanState,
    editorEffect: @Composable (requestClose: () -> Unit) -> Unit,
    onClose: () -> Unit,
    onSaveDraft: suspend (String) -> Boolean,
) {
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var goal by rememberSaveable(state.dayISO) { mutableStateOf("lose") }
    var mode by rememberSaveable(state.dayISO) { mutableStateOf("simple") }
    var steering by rememberSaveable(state.dayISO) { mutableStateOf("coached") }
    var form by rememberSaveable(state.dayISO) { mutableStateOf("balanced") }
    var pacePercent by rememberSaveable(state.dayISO) { mutableDoubleStateOf(0.5) }
    var usePounds by rememberSaveable(state.dayISO) { mutableStateOf(false) }
    val initialWeight = rememberSaveable(state.dayISO) {
        formatFoodOneDecimal(state.weighInsKg.lastOrNull() ?: 75.0)
    }
    var startWeightText by rememberSaveable(state.dayISO) { mutableStateOf(initialWeight) }
    var goalWeightText by rememberSaveable(state.dayISO) { mutableStateOf("") }
    var hideNumbers by rememberSaveable(state.dayISO) { mutableStateOf(false) }
    var askDiscard by rememberSaveable(state.dayISO) { mutableStateOf(false) }

    val parsedStartInput = startWeightText.trim().toDoubleOrNull()
    val startWeightKg = parsedStartInput?.let { if (usePounds) it * 0.45359237 else it }
    val parsedGoalInput = goalWeightText.trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()
    val goalWeightKg = parsedGoalInput?.let { if (usePounds) it * 0.45359237 else it }

    val validStart = startWeightKg != null && startWeightKg.isFinite() && startWeightKg in 30.0..300.0
    val validGoal = goalWeightText.isBlank() || (goalWeightKg != null && goalWeightKg.isFinite() && goalWeightKg in 30.0..300.0)
    val requestClose: () -> Unit = {
        val isDirty = goal != "lose" || mode != "simple" || steering != "coached" ||
            form != "balanced" || pacePercent != 0.5 || usePounds ||
            startWeightText != initialWeight || goalWeightText.isNotEmpty() || hideNumbers
        when {
            saving -> Unit
            askDiscard -> askDiscard = false
            isDirty -> askDiscard = true
            else -> onClose()
        }
    }
    editorEffect(requestClose)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diet_plan_setup_form"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S20),
    ) {
        GooseText(text = "Set up diet plan", role = GooseType.PageTitle, color = tokens.textPrimary)

        // Goal
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseText(text = "Goal", role = GooseType.Detail, color = tokens.textSecondary)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                for ((id, label) in listOf("lose" to "Lose weight", "maintain" to "Maintain", "gain" to "Gain", "recomp" to "Recomp")) {
                    FoodChoiceChip(label = label, selected = goal == id, enabled = !saving, onClick = { goal = id })
                }
            }
        }

        // Mode & Steering
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseText(text = "Guidance", role = GooseType.Detail, color = tokens.textSecondary)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                for ((id, label) in listOf("coached" to "Coached weekly", "manual" to "Manual")) {
                    FoodChoiceChip(label = label, selected = steering == id, enabled = !saving, onClick = { steering = id })
                }
                for ((id, label) in listOf("simple" to "Simple", "advanced" to "Advanced")) {
                    FoodChoiceChip(label = label, selected = mode == id, enabled = !saving, onClick = { mode = id })
                }
            }
        }

        // Weekly Pace
        if (goal != "maintain") {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseText(text = "Weekly pace (% body weight)", role = GooseType.Detail, color = tokens.textSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    for (p in listOf(0.25, 0.5, 0.75, 1.0)) {
                        FoodChoiceChip(
                            label = "$p%",
                            selected = abs(pacePercent - p) < 0.01,
                            enabled = !saving,
                            onClick = { pacePercent = p },
                        )
                    }
                }
            }
        }

        // Macro Form
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseText(text = "Macro split", role = GooseType.Detail, color = tokens.textSecondary)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                for ((id, label) in listOf("balanced" to "Balanced", "higher_carb" to "Higher carb", "higher_fat" to "Higher fat")) {
                    FoodChoiceChip(label = label, selected = form == id, enabled = !saving, onClick = { form = id })
                }
            }
        }

        // Weight Unit Toggle (kg / lb) & Weight Fields
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GooseText(text = "Progress units", role = GooseType.RowTitle, color = tokens.textPrimary)
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                FoodChoiceChip(
                    label = "kg",
                    selected = !usePounds,
                    enabled = !saving,
                    onClick = {
                        if (usePounds) {
                            startWeightKg?.let { startWeightText = formatFoodOneDecimal(it) }
                            goalWeightKg?.let { goalWeightText = formatFoodOneDecimal(it) }
                            usePounds = false
                        }
                    },
                )
                FoodChoiceChip(
                    label = "lb",
                    selected = usePounds,
                    enabled = !saving,
                    onClick = {
                        if (!usePounds) {
                            startWeightKg?.let { startWeightText = formatFoodOneDecimal(it / 0.45359237) }
                            goalWeightKg?.let { goalWeightText = formatFoodOneDecimal(it / 0.45359237) }
                            usePounds = true
                        }
                    },
                )
            }
        }

        val unitSuffix = if (usePounds) "lb" else "kg"
        DietPlanNumericInput(
            label = "Starting weight ($unitSuffix)",
            value = startWeightText,
            enabled = !saving,
            onValueChange = { startWeightText = it },
        )
        DietPlanNumericInput(
            label = "Goal weight ($unitSuffix, optional)",
            value = goalWeightText,
            enabled = !saving,
            onValueChange = { goalWeightText = it },
        )

        if (!validStart || !validGoal) {
            GooseText(
                text = "Enter a realistic weight between 30 kg (66 lb) and 300 kg (660 lb).",
                role = GooseType.Detail,
                color = tokens.signalWarning,
            )
        }

        FoodToggleRow(
            title = "Hide calorie and weight numbers",
            subtitle = "Focuses on habits and coaching without showing daily figures",
            checked = hideNumbers,
            enabled = !saving,
            onToggle = { hideNumbers = it },
        )

        if (askDiscard) {
            // Header and system Back can be used while the footer is off screen.
            val prompt = remember { BringIntoViewRequester() }
            LaunchedEffect(prompt) { prompt.bringIntoView() }
            Column(
                modifier = Modifier.bringIntoViewRequester(prompt),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                FoodStateBanner(
                    title = "Discard plan draft?",
                    detail = "Your unsaved setup choices will be cleared.",
                    actionLabel = "Discard draft",
                    onAction = onClose,
                )
                FoodActionPill(label = "Keep editing", primary = false, onClick = requestClose)
            }
            return@Column
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            FoodActionPill(
                label = "Cancel",
                primary = false,
                enabled = !saving,
                modifier = Modifier.weight(0.38f),
                onClick = requestClose,
            )
            FoodActionPill(
                label = if (saving) "Saving…" else "Save plan",
                primary = true,
                enabled = !saving && validStart && validGoal,
                modifier = Modifier.weight(0.62f),
                testTag = "diet_plan_save_cta",
                onClick = {
                    val kg = startWeightKg ?: return@FoodActionPill
                    val goalPart = if (goalWeightKg != null) ""","goalWeightKg":$goalWeightKg""" else ""
                    val planJson = """{"goal":"$goal","mode":"$mode","steering":"$steering","pacePercent":$pacePercent,"form":"$form","startDay":"${state.dayISO}","startWeightKg":$kg,"hideNumbers":$hideNumbers$goalPart}"""
                    if (saving) return@FoodActionPill
                    saving = true
                    scope.launch {
                        try {
                            if (onSaveDraft(planJson)) onClose()
                        } finally {
                            saving = false
                        }
                    }
                },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DietPlanWeighInCaptureBox(
    text: String,
    saving: Boolean,
    refused: Boolean,
    onEdit: (String) -> Unit,
    onSaveKg: (Double) -> Unit,
) {
    val parsed = text.trim().toDoubleOrNull()
    val valid = parsed != null && parsed.isFinite() && parsed in 30.0..300.0
    val editor = remember { BringIntoViewRequester() }
    LaunchedEffect(refused, saving) {
        if (refused && !saving) editor.bringIntoView()
    }
    Column(
        modifier = Modifier.bringIntoViewRequester(editor),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        DietPlanNumericInput(
            label = "Today's weigh-in (kg)",
            value = text,
            onValueChange = onEdit,
        )
        if (refused) {
            GooseText(
                text = "Weigh-in could not be saved. Try again.",
                role = GooseType.Detail,
                color = GooseTheme.tokens.signalDestructive,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        FoodActionPill(
            label = "Save weigh-in",
            primary = true,
            enabled = valid && !saving,
            onClick = { if (valid && !saving) parsed?.let(onSaveKg) },
        )
    }
}

@Composable
private fun DietPlanNumericInput(
    label: String,
    value: String,
    enabled: Boolean = true,
    onValueChange: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        GooseText(text = label, role = GooseType.Detail, color = tokens.textSecondary)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.coreField)
                .clip(GooseShapes.Control)
                .background(tokens.coreField)
                .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Control)
                .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S12),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                value = value,
                enabled = enabled,
                onValueChange = onValueChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = label },
                textStyle = GooseType.RowTitle.copy(color = tokens.textPrimary),
                cursorBrush = SolidColor(tokens.textPrimary),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
        }
    }
}
