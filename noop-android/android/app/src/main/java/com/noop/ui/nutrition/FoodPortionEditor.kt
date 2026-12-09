package com.noop.ui.nutrition

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noop.core.CoreFood
import com.noop.ui.today.formatCompactDecimal
import com.noop.ui.today.parseCaptureHmOrNull
import com.noop.ui.today.stepCaptureEpochSec
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.biohack.DoseWriteState
import com.noop.ui.today.FoodPortionPresetResolver
import com.noop.ui.today.FoodPortionStepMode
import com.noop.core.runCatchingCancellable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun resolveLivePortionGrams(
    gramsText: String,
    fallbackGrams: Double,
): Double = gramsText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    ?: fallbackGrams.coerceAtLeast(1.0)

internal fun shouldCollapsePlateMetersForIme(imeVisible: Boolean): Boolean = imeVisible

@Composable
internal fun FoodPortionControls(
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
    val kcal = (scaled["energy_kcal"] ?: 0.0).roundToInt()
    val p = (scaled["protein_g"] ?: 0.0).roundToInt()
    val c = (scaled["carbs_g"] ?: 0.0).roundToInt()
    val f = (scaled["fat_g"] ?: 0.0).roundToInt()
    val unitTag = activePortionLabel?.let { "$it · ${formatCompactDecimal(currentGrams, 1)}g" } ?: "${formatCompactDecimal(currentGrams, 1)}g"

    GooseSection(
        title = foodName,
        trailingDoor = "$kcal kcal · ${p}g P · ${c}g C · ${f}g F",
        modifier = modifier,
    ) {
        Text(unitTag, style = GooseType.Caption.copy(color = tokens.contentSecondary), maxLines = 1)
        if (options.isNotEmpty()) {
            val activeOptId = options.firstOrNull { abs(it.grams - currentGrams) < 0.5 }?.id ?: options.first().id
            GooseUnderlineTabs(
                items = options.map { it.id to it.label },
                selected = activeOptId,
                onSelect = { pickedId ->
                    val opt = options.firstOrNull { it.id == pickedId } ?: return@GooseUnderlineTabs
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    gramsText = formatCompactDecimal(opt.grams, 1)
                    activePortionLabel = opt.portionLabel
                    preferServingStep = opt.mode == FoodPortionStepMode.SERVING
                    onGramsChanged?.invoke(opt.grams, opt.portionLabel)
                },
            )
        }
        GooseStepperRow(
            title = if (servingG != null && servingG > 0.0 && preferServingStep) "Portion step (serving)" else "Portion step (grams)", subtitle = null,
            valueText = "${formatCompactDecimal(currentGrams, 1)} g",
            onDecrement = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                val (nextG, nextLbl) = FoodPortionPresetResolver.stepPortion(currentGrams, -1, servingG, servingLabel, preferServingStep)
                gramsText = formatCompactDecimal(nextG, 1)
                activePortionLabel = nextLbl
                onGramsChanged?.invoke(nextG, nextLbl)
            },
            onIncrement = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                val (nextG, nextLbl) = FoodPortionPresetResolver.stepPortion(currentGrams, +1, servingG, servingLabel, preferServingStep)
                gramsText = formatCompactDecimal(nextG, 1)
                activePortionLabel = nextLbl
                onGramsChanged?.invoke(nextG, nextLbl)
            },
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            GooseTextField(
                value = gramsText,
                onValueChange = { raw ->
                    val cleaned = raw.filter { it.isDigit() || it == '.' || it == ',' }.take(7)
                    gramsText = cleaned
                    activePortionLabel = null
                    onGramsChanged?.invoke(resolveLivePortionGrams(cleaned, initialGrams), null)
                },
                placeholder = "Grams (g)",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f),
            )
            if (servingG != null && servingG > 0.0) {
                GooseTextDoor(
                    text = if (preferServingStep) "Unit step" else "Gram step",
                    onClick = { preferServingStep = !preferServingStep },
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            if (onRemove != null) {
                GooseGhostButton(text = "Remove", onClick = onRemove, modifier = Modifier.weight(1f))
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

private val LOGGED_MEAL_SLOT_OPTIONS: List<Pair<String?, String>> = listOf(
    null to "Auto",
    "breakfast" to "Breakfast",
    "lunch" to "Lunch",
    "dinner" to "Dinner",
    "snack" to "Snack",
)

@Composable
internal fun LoggedFoodEditor(
    entry: CoreFood.Entry,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onSave: (newGrams: Double?, newAtEpochSec: Long, newMealSlot: String?) -> Unit,
    onDuplicate: (grams: Double?, atEpochSec: Long, mealSlot: String?) -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val dates = BindNutritionClock()
    val entryDate = remember(entry.day, entry.loggedAt, zone) {
        runCatchingCancellable { LocalDate.parse(entry.day) }.getOrNull() ?: Instant.ofEpochSecond(entry.loggedAt).atZone(zone).toLocalDate()
    }
    var mealSlot by rememberSaveable(entry.id) { mutableStateOf(entry.meal) }
    var atEpochSec by rememberSaveable(entry.id) { mutableLongStateOf(entry.loggedAt) }
    var hmText by rememberSaveable(entry.id) { mutableStateOf(dates.time(entry.loggedAt, zone)) }
    val parsedHmEpochSec = remember(hmText, entryDate, zone) {
        parseCaptureHmOrNull(hmText, entryDate, zone, logical = false) ?: atEpochSec.takeIf { hmText == dates.time(it, zone) }
    }
    val isTimeValid = parsedHmEpochSec != null
    val initialGrams = entry.grams?.takeIf { it.isFinite() && it > 0.0 }
    val seedGrams = remember(entry.id) { initialGrams ?: 100.0 }
    var gramsValue by rememberSaveable(entry.id) { mutableStateOf(seedGrams) }
    var portionLabel by rememberSaveable(entry.id) { mutableStateOf(entry.portionLabel) }

    fun updateEpoch(nextSec: Long) {
        atEpochSec = nextSec
        hmText = dates.time(nextSec, zone)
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
                .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S16),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("EDIT LOGGED FOOD", style = GooseType.Overline.copy(color = tokens.contentTertiary))
                    Text(entry.name, style = GooseType.HeaderTitle.copy(color = tokens.contentPrimary), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                GooseTextDoor("Close", onClick = onDismiss)
            }

            GooseUnderlineTabs(
                items = LOGGED_MEAL_SLOT_OPTIONS,
                selected = mealSlot,
                onSelect = { mealSlot = it },
            )

            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                Text("Meal time", style = GooseType.Caption.copy(color = tokens.contentTertiary))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    GooseTextField(
                        value = hmText,
                        onValueChange = { raw ->
                            hmText = raw.take(8)
                            parseCaptureHmOrNull(hmText, entryDate, zone, logical = false)?.let { atEpochSec = it }
                        },
                        placeholder = "Time",
                        modifier = Modifier.weight(1f),
                    )
                    GooseTextDoor("-1h", onClick = { updateEpoch(stepCaptureEpochSec(atEpochSec, -3_600L, entryDate, zone, logical = false)) })
                    GooseTextDoor("-15m", onClick = { updateEpoch(stepCaptureEpochSec(atEpochSec, -900L, entryDate, zone, logical = false)) })
                    GooseTextDoor("+15m", onClick = { updateEpoch(stepCaptureEpochSec(atEpochSec, +900L, entryDate, zone, logical = false)) })
                    GooseTextDoor("19:00", onClick = {
                        parseCaptureHmOrNull("19:00", entryDate, zone, logical = false)?.let { updateEpoch(it) }
                    })
                }
                if (!isTimeValid) {
                    Text("Enter a valid time before saving.", style = GooseType.Caption.copy(color = tokens.signalWarning))
                }
            }

            if (initialGrams != null || !entry.per100g.isNullOrEmpty()) {
                FoodPortionControls(
                    itemKey = entry.id,
                    foodName = entry.name,
                    per100g = entry.per100g,
                    servingG = initialGrams,
                    servingLabel = entry.portionLabel,
                    lastGrams = initialGrams,
                    initialGrams = seedGrams,
                    initialPortionLabel = entry.portionLabel,
                    primaryActionLabel = "Save changes",
                    primaryActionEnabled = isTimeValid,
                    onGramsChanged = { nextG, nextLbl ->
                        gramsValue = nextG
                        portionLabel = nextLbl
                    },
                    onConfirmPortion = { nextG, nextLbl ->
                        val validEpoch = parsedHmEpochSec ?: return@FoodPortionControls
                        gramsValue = nextG
                        portionLabel = nextLbl
                        onSave(nextG, validEpoch, mealSlot)
                    },
                )
            } else {
                val quickKcal = (entry.totals["energy_kcal"] ?: 0.0).roundToInt()
                Text("Quick entry · $quickKcal kcal", style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
                GoosePrimaryButton(
                    text = "Save time & meal slot",
                    enabled = isTimeValid,
                    onClick = {
                        val validEpoch = parsedHmEpochSec ?: return@GoosePrimaryButton
                        onSave(null, validEpoch, mealSlot)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseGhostButton(
                    text = "Duplicate",
                    icon = Icons.Rounded.ContentCopy,
                    enabled = isTimeValid,
                    onClick = {
                        val validEpoch = parsedHmEpochSec ?: return@GooseGhostButton
                        val effectiveGrams = if (initialGrams != null || !entry.per100g.isNullOrEmpty()) gramsValue else null
                        onDuplicate(effectiveGrams, validEpoch, mealSlot)
                    },
                    modifier = Modifier.weight(1f),
                )
                GooseGhostButton(
                    text = "Delete",
                    icon = Icons.Rounded.DeleteOutline,
                    onClick = onDelete,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
