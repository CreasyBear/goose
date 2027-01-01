package com.noop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.noop.readmodel.FoodCaptureIntent
import com.noop.readmodel.FoodCaptureState
import com.noop.readmodel.PageAction
import com.noop.readmodel.RankedFoodIds
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.SpineShapes
import com.noop.ui.designsystem.components.GooseText
import kotlin.math.roundToInt

/**
 * Design B Food Capture sheet body (`DC-P3FBW-006`, Screen Row 18, render `32-log-food.png`).
 *
 * Contract invariants (`Blocker #5`, `Blocker #17`):
 * - Never invents calorie densities (`2.2 kcal/g` or arbitrary fallbacks).
 * - Displays and commits either a real catalogue selection (`activeId != null` with gram portion,
 *   scaled from the catalogue record by `:core-bridge` / host) or explicit user-entered calories
 *   and macros (`explicitKcal > 0.0`). Unresolved queries without explicit calories cannot be logged.
 * - Module invariant: strictly `:design` + `:readmodel` only.
 */
@Composable
public fun FoodCapturePage(
    state: FoodCaptureState,
    send: (FoodCaptureIntent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val draftId = state.draftId
    val barcode = state.barcode
    var queryText by rememberSaveable(state.dayISO) { mutableStateOf("") }
    var selectedIdx by rememberSaveable(state.dayISO, state.rankedIds) { mutableIntStateOf(0) }
    val ranked = state.rankedIds as? RankedFoodIds
    val selectedItem = ranked?.itemAt(selectedIdx)
    val activeId = selectedItem?.id
    val defaultPortionG = state.portionsG.getOrNull(selectedIdx)
    var currentGrams by rememberSaveable(state.dayISO, activeId) { mutableDoubleStateOf(defaultPortionG ?: 100.0) }
    var recipeWeight by rememberSaveable(state.dayISO, activeId) { mutableStateOf("") }

    var customNutritionOpen by rememberSaveable(state.dayISO) { mutableStateOf(false) }
    var customKcalText by rememberSaveable(state.dayISO) { mutableStateOf("") }
    var customProteinText by rememberSaveable(state.dayISO) { mutableStateOf("") }
    var customCarbsText by rememberSaveable(state.dayISO) { mutableStateOf("") }
    var customFatText by rememberSaveable(state.dayISO) { mutableStateOf("") }

    val explicitKcal = customKcalText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 && it <= 20_000.0 }
    val explicitProtein = customProteinText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    val explicitCarbs = customCarbsText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    val explicitFat = customFatText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }

    val customEntered = listOf(customKcalText, customProteinText, customCarbsText, customFatText).any { it.isNotBlank() }
    val byPortion = selectedItem?.portionTotals != null && !customEntered
    val weight = if (byPortion) recipeWeight.trim().replace(',', '.').toDoubleOrNull() else currentGrams
    val validWeight = if (weight == null) byPortion && recipeWeight.isBlank() else weight in 1.0..5_000.0
    val amount = weight?.let { "${formatFoodInt(it)} g" } ?: "1 portion, weight not recorded"
    val catalogueKcal = selectedItem?.scaled(weight)?.get("energy_kcal")?.takeIf { it.isFinite() && it >= 0.0 }
    val previewKcal = if (customEntered) explicitKcal else catalogueKcal
    val isLoading = "loading" in state.missingReasons
    val isFailed = state.missingReasons.any { it == "failed" || it == "unavailable" }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.sheet)
            .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16)
            .testTag("food_capture_page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S20),
    ) {
        if (isLoading) {
            FoodStateBanner(
                title = "Loading food catalogue",
                detail = "Preparing local foods and your recent meals.",
                actionLabel = null,
                onAction = null,
            )
            return@Column
        }

        if (isFailed) {
            FoodStateBanner(
                title = "Catalogue unavailable",
                detail = "Retry loading local foods or enter explicit calories below.",
                actionLabel = "Retry",
                onAction = {
                    send(FoodCaptureIntent(PageAction.retry, state.generation, state.dayISO, null, null, draftId, null))
                },
            )
        }

        // 1. Ranked Quick Suggestion Pills (`32-log-food.png` top row)
        if (state.rankedIds.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                state.rankedIds.take(6).forEachIndexed { idx, itemId ->
                    key(itemId) {
                        FoodChoiceChip(
                            label = ranked?.itemAt(idx)?.name ?: humanizeFoodId(itemId),
                            selected = idx == selectedIdx,
                            onClick = {
                                selectedIdx = idx
                                send(
                                    FoodCaptureIntent(
                                        PageAction.selectItem,
                                        state.generation,
                                        state.dayISO,
                                        itemId,
                                        null,
                                        draftId,
                                        null,
                                    ),
                                )
                            },
                        )
                    }
                }
                FoodChoiceChip(
                    label = "All",
                    selected = false,
                    onClick = {
                        send(FoodCaptureIntent(PageAction.seek, state.generation, state.dayISO, "all", null, "", null))
                    },
                )
            }
        }

        // 2. Search / Barcode Input Field
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.coreField)
                .clip(GooseShapes.Control)
                .background(tokens.coreField)
                .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Control)
                .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S12),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.weight(1f)) {
                if (queryText.isEmpty()) {
                    GooseText(
                        text = barcode?.let { "Barcode $it" } ?: "Search foods or scan barcode",
                        role = GooseType.Body,
                        color = tokens.textTertiary,
                    )
                }
                BasicTextField(
                    value = queryText,
                    onValueChange = { next ->
                        queryText = next
                        send(FoodCaptureIntent(PageAction.seek, state.generation, state.dayISO, null, null, next, null))
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Search foods" },
                    textStyle = GooseType.RowTitle.copy(color = tokens.textPrimary),
                    cursorBrush = SolidColor(tokens.textPrimary),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                )
            }
            if (queryText.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(GooseSpacing.TouchTarget)
                        .clickable(role = Role.Button) {
                            queryText = ""
                            send(FoodCaptureIntent(PageAction.seek, state.generation, state.dayISO, null, null, "", null))
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText(text = "×", role = GooseType.SectionTitle, color = tokens.textSecondary)
                }
            }
        }

        // 3. Online Consent Prompt when barcode/search misses locally (`requiresConsent`)
        if (state.requiresConsent) {
            FoodStateBanner(
                title = "Online lookup is turned off",
                detail = "Allow Open Food Facts lookup to check unknown barcodes over the network.",
                actionLabel = "Allow online lookup",
                onAction = {
                    send(FoodCaptureIntent(PageAction.requestPermission, state.generation, state.dayISO, barcode, null, draftId, null))
                },
            )
        }

        // 4. Focal Dot-Matrix Portion / Explicit Energy & Portion Stepper (`32-log-food.png` middle)
        val sourceCaption = when {
            byPortion -> if (validWeight) amount else "Enter a weight from 1 to 5,000 g"
            explicitKcal != null -> "Custom nutrition · ${currentGrams.roundToInt()} g"
            activeId != null -> state.sources.getOrNull(selectedIdx)?.let { src ->
                when (src) {
                    "habit" -> "Filled from your usual meal"
                    "recent" -> "Filled from your recent log"
                    "online" -> "Open Food Facts"
                    else -> "Local catalogue · ${currentGrams.roundToInt()} g"
                }
            } ?: "Catalogue portion · ${currentGrams.roundToInt()} g"
            else -> "Select a catalogue match or enter custom kcal"
        }

        GooseText(text = sourceCaption, role = GooseType.Detail, color = tokens.textSecondary, digits = true)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                if (previewKcal != null) {
                    GooseDotMatrixText(
                        text = formatFoodInt(previewKcal),
                        style = GooseType.HeroNight,
                        color = tokens.textPrimary,
                        unitForSemantics = "kcal",
                        testTag = "food_capture_hero_kcal",
                    )
                    GooseText(
                        text = "kcal",
                        role = GooseType.FigureUnit,
                        color = tokens.textSecondary,
                        modifier = Modifier.padding(bottom = GooseSpacing.S4),
                    )
                } else if (activeId != null && !byPortion) {
                    GooseDotMatrixText(
                        text = formatFoodInt(currentGrams),
                        style = GooseType.HeroNight,
                        color = tokens.textPrimary,
                        unitForSemantics = "g",
                        testTag = "food_capture_hero_grams",
                    )
                    GooseText(
                        text = "g",
                        role = GooseType.FigureUnit,
                        color = tokens.textSecondary,
                        modifier = Modifier.padding(bottom = GooseSpacing.S4),
                    )
                } else {
                    GooseText(text = "—", role = GooseType.PageTitle, color = tokens.textTertiary)
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                GooseText(
                    text = if (explicitKcal != null) "Portion" else "Nutrition",
                    role = GooseType.Detail,
                    color = tokens.textTertiary,
                )
                GooseText(
                    text = when {
                        explicitKcal != null -> "${formatFoodInt(currentGrams)} g"
                        activeId != null -> "From catalogue"
                        else -> "Required"
                    },
                    role = GooseType.Value,
                    color = tokens.textPrimary,
                )
            }
        }

        // Graduation Ruler + -25 / +25 Steppers (`32-log-food.png`)
        if (byPortion) {
            FoodCaptureNumericField(label = "Portion weight (g, optional)", value = recipeWeight, onValueChange = { recipeWeight = it })
        } else Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FoodRoundStepperOrb(
                topLabel = "−25",
                unitLabel = "g",
                contentDesc = "Decrease portion by 25 grams",
                onClick = {
                    currentGrams = (currentGrams - 25.0).coerceAtLeast(5.0)
                    send(
                        FoodCaptureIntent(
                            PageAction.edit,
                            state.generation,
                            state.dayISO,
                            activeId,
                            null,
                            "grams:$currentGrams",
                            null,
                        ),
                    )
                },
            )

            Canvas(
                modifier = Modifier
                    .weight(1f)
                    .height(GooseSpacing.coreRuler)
                    .padding(horizontal = GooseSpacing.S12),
            ) {
                val ticks = 20
                val step = size.width / ticks
                val midY = size.height / 2f
                for (i in 0..ticks) {
                    val x = i * step
                    val isCenter = i == ticks / 2
                    val isMajor = i % 5 == 0
                    val halfH = when {
                        isCenter -> size.height * 0.44f
                        isMajor -> size.height * 0.24f
                        else -> size.height * 0.14f
                    }
                    drawLine(
                        color = if (isCenter) tokens.nowBeam else tokens.borderGraticule,
                        start = Offset(x, midY - halfH),
                        end = Offset(x, midY + halfH),
                        strokeWidth = if (isCenter) 3.dp.toPx() else 1.dp.toPx(),
                    )
                }
            }

            FoodRoundStepperOrb(
                topLabel = "+25",
                unitLabel = "g",
                contentDesc = "Increase portion by 25 grams",
                onClick = {
                    currentGrams = (currentGrams + 25.0).coerceAtMost(5_000.0)
                    send(
                        FoodCaptureIntent(
                            PageAction.edit,
                            state.generation,
                            state.dayISO,
                            activeId,
                            null,
                            "grams:$currentGrams",
                            null,
                        ),
                    )
                },
            )
        }

        // 5. Detail Rows (`Custom kcal & macros`, `Eaten`, `Caffeine, alcohol, note`)
        Column(modifier = Modifier.fillMaxWidth()) {
            FoodNavigableRow(
                title = "Custom calories & macros",
                subtitle = if (explicitKcal != null) "${formatFoodInt(explicitKcal)} kcal entered" else "Enter explicit figures for unlisted foods",
                trailing = if (customNutritionOpen) "Hide" else "Enter ›",
                onClick = { customNutritionOpen = !customNutritionOpen },
            )
            if (customNutritionOpen) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    FoodCaptureNumericField(label = "Calories (kcal)", value = customKcalText, onValueChange = { customKcalText = it })
                    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        FoodCaptureNumericField(label = "Protein (g)", value = customProteinText, modifier = Modifier.weight(1f), onValueChange = { customProteinText = it })
                        FoodCaptureNumericField(label = "Carbs (g)", value = customCarbsText, modifier = Modifier.weight(1f), onValueChange = { customCarbsText = it })
                        FoodCaptureNumericField(label = "Fat (g)", value = customFatText, modifier = Modifier.weight(1f), onValueChange = { customFatText = it })
                    }
                }
            }
            FoodDivider()
            FoodNavigableRow(
                title = "Eaten",
                subtitle = null,
                trailing = "Now ›",
                onClick = {
                    send(FoodCaptureIntent(PageAction.selectHour, state.generation, state.dayISO, activeId, null, draftId, null))
                },
            )
            FoodDivider()
            FoodNavigableRow(
                title = "Caffeine, alcohol, note",
                subtitle = null,
                trailing = "Quick note ›",
                onClick = {
                    send(FoodCaptureIntent(PageAction.openQuickNote, state.generation, state.dayISO, activeId, null, draftId, null))
                },
            )
        }

        // Warnings
        state.warnings.forEach { warning ->
            val warningCopy = when (warning) {
                "future_timestamp" -> "Choose a time that has already happened before logging."
                "sample_session_isolated" -> "Sample session: logged meals stay inside the sample preview."
                else -> warning
            }
            GooseText(text = warningCopy, role = GooseType.Detail, color = tokens.signalWarning)
        }

        // 6. Plain-English Summary & Dual Footer CTAs (`Add food` | `Log ...`)
        val explicitName = queryText.trim().takeIf { it.isNotEmpty() } ?: selectedItem?.name
        val hasValidExplicitQuick = explicitKcal != null && !explicitName.isNullOrBlank() && ';' !in explicitName &&
            (customProteinText.isBlank() || explicitProtein != null) && (customCarbsText.isBlank() || explicitCarbs != null) &&
            (customFatText.isBlank() || explicitFat != null)
        val hasValidCatalogueLine = activeId != null && catalogueKcal != null && !customEntered && validWeight
        val canStageSingleLine = hasValidCatalogueLine || hasValidExplicitQuick
        val canCommit = validWeight && (state.canSubmit || canStageSingleLine) && "future_timestamp" !in state.warnings

        val summaryLine = when {
            hasValidExplicitQuick && explicitKcal != null ->
                "${formatFoodInt(explicitKcal)} kcal $explicitName, ${formatFoodInt(currentGrams)} g, ${formatShortDayLabel(state.dayISO)}"
            hasValidCatalogueLine ->
                "${selectedItem?.name.orEmpty()}, $amount, ${formatShortDayLabel(state.dayISO)}"
            else ->
                "Choose a catalogue match or enter explicit calories to log on ${formatShortDayLabel(state.dayISO)}"
        }
        GooseText(
            text = summaryLine,
            role = GooseType.Detail,
            color = tokens.textSecondary,
            digits = true,
        )

        val encodedLinePayload: String? = when {
            hasValidExplicitQuick && explicitKcal != null -> buildString {
                append("quick:").append(explicitName)
                append(";kcal:").append(explicitKcal)
                explicitProtein?.let { append(";protein:").append(it) }
                explicitCarbs?.let { append(";carbs:").append(it) }
                explicitFat?.let { append(";fat:").append(it) }
                append(";grams:").append(currentGrams)
            }
            hasValidCatalogueLine -> "item:$activeId" + (weight?.let { ";grams:$it" } ?: "")
            else -> null
        }

        val primaryButtonLabel = when {
            hasValidExplicitQuick && explicitKcal != null -> "Log ${formatFoodInt(explicitKcal)} kcal"
            hasValidCatalogueLine -> if (weight == null) "Log 1 portion" else "Log $amount"
            else -> "Log food"
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FoodActionPill(
                label = "Add food",
                primary = false,
                enabled = canStageSingleLine,
                modifier = Modifier.weight(0.42f),
                testTag = "food_capture_stage_cta",
                onClick = {
                    val payload = encodedLinePayload ?: return@FoodActionPill
                    send(
                        FoodCaptureIntent(
                            PageAction.edit,
                            state.generation,
                            state.dayISO,
                            activeId ?: explicitName,
                            null,
                            "stage;$payload",
                            null,
                        ),
                    )
                },
            )
            FoodActionPill(
                label = primaryButtonLabel,
                primary = true,
                enabled = canCommit,
                modifier = Modifier.weight(0.58f),
                testTag = "food_capture_commit_cta",
                onClick = {
                    val hasMultiLineCart = draftId != null && draftId.startsWith("capture:")
                    val commitDraft = if (hasMultiLineCart) {
                        draftId
                    } else {
                        encodedLinePayload ?: draftId
                    } ?: return@FoodActionPill
                    val targetEntity = if (hasMultiLineCart) commitDraft else activeId ?: explicitName ?: return@FoodActionPill
                    send(
                        FoodCaptureIntent(
                            PageAction.save,
                            state.generation,
                            state.dayISO,
                            targetEntity,
                            null,
                            commitDraft,
                            "commit:${state.dayISO}:$targetEntity",
                        ),
                    )
                },
            )
        }
    }
}

@Composable
private fun FoodCaptureNumericField(
    label: String,
    value: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    onValueChange: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        GooseText(text = label, role = GooseType.Detail, color = tokens.textSecondary)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.coreField)
                .clip(GooseShapes.Control)
                .background(tokens.coreField)
                .border(GooseSpacing.SurfaceHairlineWidth, tokens.line, GooseShapes.Control)
                .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                value = value,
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

@Composable
private fun FoodRoundStepperOrb(
    topLabel: String,
    unitLabel: String,
    contentDesc: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .size(56.dp)
            .clip(SpineShapes.Pill)
            .background(tokens.raised)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = contentDesc },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        GooseText(text = topLabel, role = GooseType.Choice, color = tokens.textPrimary, digits = true)
        GooseText(text = unitLabel, role = GooseType.Axis, color = tokens.textSecondary)
    }
}

private fun humanizeFoodId(raw: String): String =
    raw.substringAfter(':')
        .replace('_', ' ')
        .replace('-', ' ')
        .trim()
        .replaceFirstChar { it.uppercaseChar() }
        .ifBlank { "Meal" }
