package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noop.core.CoreFood
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Inline serving & gram portion stepper (`GooseFoodPortionStepper`) with household unit chips
 * (`1 egg`, `2 eggs`, `1 scoop`, `Last`, `50g`, `100g`, `150g`, `200g`), tactile `− / +` buttons,
 * exact numeral field, and live `tnum` macro preview.
 */
internal fun resolveLivePortionGrams(
    gramsText: String,
    fallbackGrams: Double,
): Double = gramsText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    ?: fallbackGrams.coerceAtLeast(1.0)

internal fun shouldCollapsePlateMetersForIme(imeVisible: Boolean): Boolean = imeVisible

@Composable
internal fun GooseFoodPortionStepper(
    itemKey: String,
    foodName: String,
    per100g: Map<String, Double>?,
    servingG: Double?,
    servingLabel: String?,
    lastGrams: Double?,
    initialGrams: Double,
    initialPortionLabel: String?,
    primaryActionLabel: String,
    onConfirmPortion: (grams: Double, portionLabel: String?) -> Unit,
    onGramsChanged: ((grams: Double, portionLabel: String?) -> Unit)? = null,
    primaryActionEnabled: Boolean = true,
    onRemove: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val haptics = LocalHapticFeedback.current
    val options = remember(servingG, servingLabel, lastGrams) {
        FoodPortionPresetResolver.resolveOptions(servingG, servingLabel, lastGrams)
    }

    var gramsText by rememberSaveable(itemKey, initialGrams) {
        mutableStateOf(formatCompactDecimal(initialGrams, 1))
    }
    var activePortionLabel by rememberSaveable(itemKey, initialPortionLabel) {
        mutableStateOf(initialPortionLabel)
    }
    var preferServingStep by rememberSaveable(itemKey, servingG) {
        mutableStateOf(servingG != null && servingG > 0.0)
    }

    val currentGrams = resolveLivePortionGrams(gramsText, initialGrams)
    val scaled = remember(per100g, currentGrams) {
        per100g?.mapValues { it.value * currentGrams / 100.0 }.orEmpty()
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderDockActive, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PortionMacroPreviewHeader(
            foodName = foodName,
            portionLabel = activePortionLabel,
            grams = currentGrams,
            scaledNutrients = scaled,
        )

        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(items = options, key = { it.id }) { opt ->
                val selected = abs(opt.grams - currentGrams) < 0.5
                PkSmallOptionChip(
                    label = opt.label,
                    selected = selected,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        gramsText = formatCompactDecimal(opt.grams, 1)
                        activePortionLabel = opt.portionLabel
                        preferServingStep = opt.mode == FoodPortionStepMode.SERVING
                        onGramsChanged?.invoke(opt.grams, opt.portionLabel)
                    },
                )
            }
        }

        PortionStepperInputRow(
            gramsText = gramsText,
            preferServingStep = preferServingStep,
            hasServingUnit = servingG != null && servingG > 0.0,
            onStep = { dir ->
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                val (nextG, nextLbl) = FoodPortionPresetResolver.stepPortion(
                    currentGrams = currentGrams,
                    direction = dir,
                    servingG = servingG,
                    servingLabel = servingLabel,
                    preferServingStep = preferServingStep,
                )
                gramsText = formatCompactDecimal(nextG, 1)
                activePortionLabel = nextLbl
                onGramsChanged?.invoke(nextG, nextLbl)
            },
            onGramsTextChange = { raw ->
                val cleaned = raw.filter { it.isDigit() || it == '.' || it == ',' }.take(7)
                gramsText = cleaned
                activePortionLabel = null
                onGramsChanged?.invoke(resolveLivePortionGrams(cleaned, initialGrams), null)
            },
            onToggleMode = { preferServingStep = !preferServingStep },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (onRemove != null) {
                GooseGhostButton(
                    text = "Remove",
                    onClick = onRemove,
                    accent = tokens.signalWarning,
                    containerColor = tokens.surfaceInstrument,
                    borderColor = tokens.signalWarning.copy(alpha = 0.45f),
                    modifier = Modifier.weight(1f),
                )
            }
            GoosePrimaryButton(
                text = primaryActionLabel,
                enabled = currentGrams > 0.0 && primaryActionEnabled,
                onClick = { onConfirmPortion(currentGrams, activePortionLabel) },
                modifier = Modifier.weight(if (onRemove != null) 1.5f else 1f),
            )
        }
    }
}

@Composable
private fun PortionMacroPreviewHeader(
    foodName: String,
    portionLabel: String?,
    grams: Double,
    scaledNutrients: Map<String, Double>,
) {
    val tokens = GooseTheme.tokens
    val kcal = (scaledNutrients["energy_kcal"] ?: 0.0).roundToInt()
    val p = (scaledNutrients["protein_g"] ?: 0.0).roundToInt()
    val c = (scaledNutrients["carbs_g"] ?: 0.0).roundToInt()
    val f = (scaledNutrients["fat_g"] ?: 0.0).roundToInt()
    val unitTag = portionLabel?.let { "$it · ${formatCompactDecimal(grams, 1)}g" } ?: "${formatCompactDecimal(grams, 1)}g"

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = foodName,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = unitTag,
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = "$kcal kcal · ${p}g P · ${c}g C · ${f}g F",
            style = GooseType.MonoCaption.copy(color = tokens.signalLabActive),
            maxLines = 1,
        )
    }
}

@Composable
private fun PortionStepperInputRow(
    gramsText: String,
    preferServingStep: Boolean,
    hasServingUnit: Boolean,
    onStep: (Int) -> Unit,
    onGramsTextChange: (String) -> Unit,
    onToggleMode: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PlateStepperSquareButton(symbol = "−", onClick = { onStep(-1) })
        OutlinedTextField(
            value = gramsText,
            onValueChange = onGramsTextChange,
            singleLine = true,
            label = { Text("Grams (g)", style = GooseType.MonoCaption) },
            textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            shape = GooseShapes.Control,
            colors = foodLoggerFieldColors(),
            modifier = Modifier.weight(1f),
        )
        PlateStepperSquareButton(symbol = "+", onClick = { onStep(+1) })
        if (hasServingUnit) {
            PkSmallOptionChip(
                label = if (preferServingStep) "UNIT" else "GRAM",
                selected = preferServingStep,
                onClick = onToggleMode,
            )
        }
    }
}

@Composable
private fun PlateStepperSquareButton(
    symbol: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .heightIn(min = 44.dp)
            .width(44.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceInstrument)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
            .goosePressable(pressedScale = 0.94f, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = symbol,
            style = GooseType.DialNumber.copy(color = tokens.contentPrimary),
        )
    }
}

/**
 * Sticky MacroFactor-grade bottom Plate Dock (`GooseFoodPlateDock`):
 * - Dual-tone `Eaten + Plate` calorie & `P · C · F` lock-in meters (`Modifier.drawWithCache` wrapped
 *   in `remember(staticInputsOnly)`)
 * - Interactive staged Plate chips (selecting edits portion; never hair-trigger deletes!)
 * - Optional inline `"Save Plate as Meal"` recipe saver
 * - Primary warm-Bone `Log Meal` CTA.
 */
@Composable
internal fun GooseFoodPlateDock(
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

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceDock)
            .border(0.5.dp, tokens.borderDockActive, GooseShapes.Sheet)
            .padding(horizontal = 14.dp, vertical = if (compactForIme) 6.dp else 10.dp),
        verticalArrangement = Arrangement.spacedBy(if (compactForIme) 5.dp else 8.dp),
    ) {
        PlateTargetSummaryHeader(snapshot = snapshot, compactForIme = compactForIme)

        if (!compactForIme) {
            PlateDualToneMacroMeters(snapshot = snapshot)
        }

        if (snapshot.bedtimeWarningLabel != null && foodCount > 0) {
            Text(
                text = snapshot.bedtimeWarningLabel,
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                maxLines = 1,
            )
        }

        if (stagedItems.isNotEmpty()) {
            PlateStagedChipsRow(
                items = stagedItems,
                selectedKey = selectedPlateKey,
                canSaveAsMeal = foodCount >= 1,
                saveMealExpanded = saveMealExpanded,
                onSelect = onSelectPlateChip,
                onStepCount = onStepPlateCount,
                onRemove = onRemovePlateItem,
                onToggleSaveMeal = onToggleSaveMeal,
            )

            if (saveMealExpanded && foodCount >= 1) {
                PkMonoTextField(
                    value = saveMealName,
                    onValueChange = onSaveMealNameChange,
                    label = "Saved Meal name (e.g. Post-Lift Bowl)",
                    numeric = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            GoosePrimaryButton(
                text = if (submitting) "Logging..." else primaryCtaLabel,
                enabled = !submitting,
                onClick = onCommit,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PlateTargetSummaryHeader(
    snapshot: LivePlateTargetSnapshot,
    compactForIme: Boolean = false,
) {
    val tokens = GooseTheme.tokens
    val statusColor = when {
        snapshot.isKcalOverTarget -> tokens.signalWarning
        snapshot.isProteinLocked -> tokens.signalRecoveryHigh
        else -> tokens.contentPrimary
    }
    val leftTag = buildString {
        append("EATEN + PLATE")
        if (compactForIme) {
            append(" · P ")
            append(snapshot.combinedProteinG.roundToInt())
            snapshot.targetProteinG?.let { append("/").append(it.roundToInt()) }
            append("g · C ")
            append(snapshot.combinedCarbsG.roundToInt())
            append("g · F ")
            append(snapshot.combinedFatG.roundToInt())
            append("g")
        } else if (snapshot.trainingBonusLabel != null) {
            append(" · ")
            append(snapshot.trainingBonusLabel.uppercase())
        }
    }
    val rightTag = if (snapshot.targetKcal != null) {
        "${snapshot.combinedKcal.roundToInt()} / ${snapshot.targetKcal.roundToInt()} KCAL · ${snapshot.kcalStatusLabel}"
    } else {
        snapshot.kcalStatusLabel
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = leftTag,
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = rightTag,
            style = GooseType.MonoCaption.copy(color = statusColor),
            maxLines = 1,
        )
    }
}

@Composable
private fun PlateDualToneMacroMeters(snapshot: LivePlateTargetSnapshot) {
    val tokens = GooseTheme.tokens
    val pLabel = if (snapshot.isProteinLocked && snapshot.targetProteinG != null) {
        "PROTEIN LOCKED · ${snapshot.combinedProteinG.roundToInt()}/${snapshot.targetProteinG.roundToInt()}g"
    } else if (snapshot.targetProteinG != null) {
        "P ${snapshot.combinedProteinG.roundToInt()}/${snapshot.targetProteinG.roundToInt()}g"
    } else {
        "P ${snapshot.combinedProteinG.roundToInt()}g"
    }
    val pPlateColor = when (snapshot.proteinLockState) {
        MacroLockState.LOCKED -> tokens.signalRecoveryHigh
        MacroLockState.OVER -> tokens.signalWarning
        else -> tokens.contentPrimary
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DualToneProgressBar(
            eatenFraction = snapshot.kcalEatenFraction,
            plateFraction = snapshot.kcalPlateFraction,
            trackColor = tokens.trackSubtle,
            eatenColor = tokens.contentSecondary.copy(alpha = 0.55f),
            plateColor = if (snapshot.isKcalOverTarget) tokens.signalWarning else tokens.contentPrimary,
            barHeightDp = 5f,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MacroMiniCell(
                label = pLabel,
                labelColor = if (snapshot.isProteinLocked) tokens.signalRecoveryHigh else tokens.contentSecondary,
                eatenFraction = snapshot.proteinEatenFraction,
                plateFraction = snapshot.proteinPlateFraction,
                plateColor = pPlateColor,
                modifier = Modifier.weight(1.3f),
            )
            MacroMiniCell(
                label = if (snapshot.targetCarbsG != null) "C ${snapshot.combinedCarbsG.roundToInt()}/${snapshot.targetCarbsG.roundToInt()}g" else "C ${snapshot.combinedCarbsG.roundToInt()}g",
                labelColor = tokens.contentSecondary,
                eatenFraction = snapshot.carbsEatenFraction,
                plateFraction = snapshot.carbsPlateFraction,
                plateColor = tokens.signalStrain,
                modifier = Modifier.weight(1f),
            )
            MacroMiniCell(
                label = if (snapshot.targetFatG != null) "F ${snapshot.combinedFatG.roundToInt()}/${snapshot.targetFatG.roundToInt()}g" else "F ${snapshot.combinedFatG.roundToInt()}g",
                labelColor = tokens.contentSecondary,
                eatenFraction = snapshot.fatEatenFraction,
                plateFraction = snapshot.fatPlateFraction,
                plateColor = tokens.signalRecoveryMid,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun MacroMiniCell(
    label: String,
    labelColor: Color,
    eatenFraction: Float,
    plateFraction: Float,
    plateColor: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(color = labelColor),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        DualToneProgressBar(
            eatenFraction = eatenFraction,
            plateFraction = plateFraction,
            trackColor = tokens.trackSubtle,
            eatenColor = plateColor.copy(alpha = 0.42f),
            plateColor = plateColor,
            barHeightDp = 4f,
        )
    }
}

@Composable
private fun DualToneProgressBar(
    eatenFraction: Float,
    plateFraction: Float,
    trackColor: Color,
    eatenColor: Color,
    plateColor: Color,
    barHeightDp: Float,
) {
    val staticDrawModifier = remember(eatenFraction, plateFraction, trackColor, eatenColor, plateColor, barHeightDp) {
        Modifier.drawWithCache {
            val r = CornerRadius(size.height / 2f, size.height / 2f)
            val eatenW = (size.width * eatenFraction.coerceIn(0f, 1f)).coerceAtLeast(0f)
            val combinedW = (size.width * (eatenFraction + plateFraction).coerceIn(0f, 1f)).coerceAtLeast(eatenW)
            val plateW = (combinedW - eatenW).coerceAtLeast(0f)
            onDrawBehind {
                drawRoundRect(color = trackColor, size = size, cornerRadius = r)
                if (combinedW > 0f && plateW > 0f) {
                    drawRoundRect(
                        color = plateColor,
                        topLeft = Offset.Zero,
                        size = Size(combinedW, size.height),
                        cornerRadius = r,
                    )
                }
                if (eatenW > 0f) {
                    drawRoundRect(
                        color = eatenColor,
                        topLeft = Offset.Zero,
                        size = Size(eatenW, size.height),
                        cornerRadius = r,
                    )
                }
            }
        }
    }
    Spacer(
        modifier = Modifier
            .fillMaxWidth()
            .height(barHeightDp.dp)
            .then(staticDrawModifier),
    )
}

@Composable
private fun PlateStagedChipsRow(
    items: List<StagedIntakeItem>,
    selectedKey: String?,
    canSaveAsMeal: Boolean,
    saveMealExpanded: Boolean,
    onSelect: (String) -> Unit,
    onStepCount: (String, Int) -> Unit,
    onRemove: (String) -> Unit,
    onToggleSaveMeal: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "PLATE (${items.size})",
            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
        )
        if (canSaveAsMeal) {
            Text(
                text = if (saveMealExpanded) "HIDE SAVE MEAL" else "SAVE AS MEAL",
                style = GooseType.MonoLabel.copy(
                    color = if (saveMealExpanded) tokens.signalLabActive else tokens.contentSecondary,
                ),
                modifier = Modifier.goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onToggleSaveMeal),
            )
        }
    }
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(items = items, key = { it.key }) { item ->
            val selected = item.key == selectedKey
            val label = when (item) {
                is StagedIntakeItem.Food -> item.formatChipText()
                is StagedIntakeItem.Dose -> item.formatChipText()
            }
            Row(
                modifier = Modifier
                    .clip(GooseShapes.Control)
                    .background(if (selected) tokens.surfaceElevated else tokens.surfaceInstrument)
                    .border(
                        width = if (selected) 1.dp else 0.5.dp,
                        color = if (selected) tokens.contentPrimary else tokens.borderHairline,
                        shape = GooseShapes.Control,
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = label,
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.goosePressable(pressedScale = 0.97f, role = Role.Button) {
                        onSelect(item.key)
                    },
                )
                PlateTinyAction("−") { onStepCount(item.key, -1) }
                PlateTinyAction("+") { onStepCount(item.key, +1) }
                PlateTinyAction("×") { onRemove(item.key) }
            }
        }
    }
}

@Composable
private fun PlateTinyAction(symbol: String, onClick: () -> Unit) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .heightIn(min = 24.dp)
            .clip(GooseShapes.Subtle)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Subtle)
            .goosePressable(pressedScale = 0.93f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = symbol, style = GooseType.MonoLabel.copy(color = tokens.contentPrimary))
    }
}

private val LOGGED_MEAL_SLOT_OPTIONS: List<Pair<String?, String>> = listOf(
    null to "AUTO",
    "breakfast" to "AM",
    "lunch" to "LUNCH",
    "dinner" to "DINNER",
    "snack" to "SNACK",
)

/**
 * Full-capability post-log editor (`GooseLoggedFoodEditor`) replacing the legacy `FoodEntryEditDialog`
 * `AlertDialog` on `GooseFoodEnergyScreen`:
 * - Serving & gram preset chips + `− / +` stepper
 * - Meal slot selector (`AUTO / AM / LUNCH / DINNER / SNACK`)
 * - Real `atEpoch` timestamp editing (`HH:MM` field + `-1h / -30m / -15m / +15m / 19:00` chips)
 * - 1-tap `Duplicate` and `Delete` (wired to 5s `IntakeUndoSnackbar`).
 */
@Composable
internal fun GooseLoggedFoodEditor(
    entry: CoreFood.Entry,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onSave: (newGrams: Double?, newAtEpochSec: Long, newMealSlot: String?) -> Unit,
    onDuplicate: (grams: Double?, atEpochSec: Long, mealSlot: String?) -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val entryDate = remember(entry.day, entry.loggedAt, zone) {
        parseLocalDateOrNull(entry.day) ?: Instant.ofEpochSecond(entry.loggedAt).atZone(zone).toLocalDate()
    }
    var mealSlot by rememberSaveable(entry.id) { mutableStateOf(entry.meal) }
    var atEpochSec by rememberSaveable(entry.id) { mutableLongStateOf(entry.loggedAt) }
    var hmText by rememberSaveable(entry.id) { mutableStateOf(formatEpochHm(entry.loggedAt, zone)) }
    val parsedHmEpochSec = remember(hmText, entryDate, zone) {
        parseCaptureHmOrNull(hmText, entryDate, zone)
    }
    val isTimeValid = parsedHmEpochSec != null
    val initialGrams = entry.grams?.takeIf { it.isFinite() && it > 0.0 }
    val seedGrams = remember(entry.id) { initialGrams ?: 100.0 }
    var gramsValue by rememberSaveable(entry.id) { mutableStateOf(seedGrams) }
    var portionLabel by rememberSaveable(entry.id) { mutableStateOf(entry.portionLabel) }

    fun updateEpoch(nextSec: Long) {
        atEpochSec = nextSec
        hmText = formatEpochHm(nextSec, zone)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(tokens.surfaceInstrument)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "EDIT LOGGED FOOD",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    )
                    Text(
                        text = entry.name,
                        style = GooseType.EditorialTitle.copy(color = tokens.contentPrimary),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                PkSmallOptionChip(label = "CLOSE", selected = false, onClick = onDismiss)
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LOGGED_MEAL_SLOT_OPTIONS.forEach { (wire, label) ->
                    PkSmallOptionChip(
                        label = label,
                        selected = mealSlot == wire,
                        onClick = { mealSlot = wire },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            LoggedFoodTimeEditorRow(
                hmText = hmText,
                isTimeValid = isTimeValid,
                onHmTextChange = { raw ->
                    hmText = raw.take(5)
                    parseCaptureHmOrNull(hmText, entryDate, zone)?.let { atEpochSec = it }
                },
                onStepSec = { delta -> updateEpoch(stepCaptureEpochSec(atEpochSec, delta, entryDate, zone)) },
                onSet1900 = {
                    parseCaptureHmOrNull("19:00", entryDate, zone)?.let { updateEpoch(it) }
                },
            )

            if (initialGrams != null || !entry.per100g.isNullOrEmpty()) {
                GooseFoodPortionStepper(
                    itemKey = entry.id,
                    foodName = entry.name,
                    per100g = entry.per100g,
                    servingG = initialGrams,
                    servingLabel = entry.portionLabel,
                    lastGrams = initialGrams,
                    initialGrams = seedGrams,
                    initialPortionLabel = entry.portionLabel,
                    primaryActionLabel = "Save Changes",
                    primaryActionEnabled = isTimeValid,
                    onGramsChanged = { nextG, nextLbl ->
                        gramsValue = nextG
                        portionLabel = nextLbl
                    },
                    onConfirmPortion = { nextG, nextLbl ->
                        val validEpoch = parsedHmEpochSec ?: return@GooseFoodPortionStepper
                        gramsValue = nextG
                        portionLabel = nextLbl
                        onSave(nextG, validEpoch, mealSlot)
                    },
                )
            } else {
                val quickKcal = (entry.totals["energy_kcal"] ?: 0.0).roundToInt()
                Text(
                    text = "Quick entry · $quickKcal kcal",
                    style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                )
                GoosePrimaryButton(
                    text = "Save Time & Meal Slot",
                    enabled = isTimeValid,
                    onClick = {
                        val validEpoch = parsedHmEpochSec ?: return@GoosePrimaryButton
                        onSave(null, validEpoch, mealSlot)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GooseGhostButton(
                    text = "Duplicate",
                    icon = Icons.Rounded.ContentCopy,
                    enabled = isTimeValid,
                    onClick = {
                        val validEpoch = parsedHmEpochSec ?: return@GooseGhostButton
                        val effectiveGrams = if (initialGrams != null || !entry.per100g.isNullOrEmpty()) gramsValue else null
                        onDuplicate(effectiveGrams, validEpoch, mealSlot)
                    },
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceSlab,
                    borderColor = tokens.borderGridRule,
                    modifier = Modifier.weight(1f),
                )
                GooseGhostButton(
                    text = "Delete",
                    icon = Icons.Rounded.DeleteOutline,
                    onClick = onDelete,
                    accent = tokens.signalWarning,
                    containerColor = tokens.surfaceSlab,
                    borderColor = tokens.signalWarning.copy(alpha = 0.45f),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun LoggedFoodTimeEditorRow(
    hmText: String,
    isTimeValid: Boolean,
    onHmTextChange: (String) -> Unit,
    onStepSec: (Long) -> Unit,
    onSet1900: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "MEAL TIMESTAMP (HH:MM)",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedTextField(
                value = hmText,
                onValueChange = onHmTextChange,
                singleLine = true,
                isError = !isTimeValid,
                label = { Text("Time", style = GooseType.MonoCaption) },
                textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                shape = GooseShapes.Control,
                colors = foodLoggerFieldColors(),
                modifier = Modifier.width(104.dp),
            )
            PkSmallOptionChip("-1H", false, { onStepSec(-3_600L) }, Modifier.weight(1f))
            PkSmallOptionChip("-15M", false, { onStepSec(-900L) }, Modifier.weight(1f))
            PkSmallOptionChip("+15M", false, { onStepSec(+900L) }, Modifier.weight(1f))
            PkSmallOptionChip("19:00", false, onSet1900, Modifier.weight(1f))
        }
        if (!isTimeValid) {
            Text(
                text = "Enter valid 24h time (00:00–23:59) before saving.",
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
            )
        }
    }
}

private fun parseLocalDateOrNull(dayIso: String): LocalDate? = try {
    LocalDate.parse(dayIso)
} catch (_: Exception) {
    null
}
