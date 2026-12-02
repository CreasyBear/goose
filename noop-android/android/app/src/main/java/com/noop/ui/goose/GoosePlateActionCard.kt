package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FlightTakeoff
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalSentenceParser
import com.noop.concierge.CardResolutionState
import com.noop.concierge.ConciergeActionCard
import com.noop.concierge.ConciergeCommand
import com.noop.concierge.ConciergeConfidence
import com.noop.concierge.ConciergeIntentRouter
import com.noop.concierge.ConciergeNavTarget
import com.noop.concierge.ConciergeProvenance
import com.noop.concierge.MealCardItem
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Portion-anchored structured JSON prompts and pure parsers for MacroFactor-style plate analysis
 * and multi-domain concierge parsing.
 */
object ConciergePlatePrompts {
    const val LOW_CONFIDENCE_THRESHOLD = 0.75

    /**
     * MacroFactor-style portion-anchored plate prompt.
     *
     * Anchors visual estimation to a 26 cm standard dinner plate, cupped hand (~100 g grains),
     * palm (~130 g lean protein), and thumb (~15 g oils/dressings/sauces), explicitly accounting
     * for cooking oils and sauces, and emitting direct dish macros with numeric confidence so
     * composite dishes are badged `PHOTO ESTIMATED` without forced German BLS mismatches.
     */
    const val PLATE_VISION_SYSTEM_PROMPT =
        "You are a precision sports nutrition visual estimator. Analyze the meal photo and any " +
            "accompanying voice or text note. Anchor portion weights using visual cues: standard " +
            "dinner plate ~26 cm diameter, cupped hand ~100 g cooked rice/grains/pasta, palm ~130 g " +
            "lean meat/fish, thumb ~15 g oil/butter/sauce. Explicitly account for visible cooking " +
            "oils, glazes, dressings, and sauces. Estimate direct macros for each dish item as " +
            "served (do not substitute unrelated generic staples). Return STRICT JSON ONLY with no " +
            "markdown or commentary:\n" +
            """{"foods":[{"name":"Dish or item name","grams":180,"kcal":340,"protein_g":32,"carbs_g":12,"fat_g":18,"confidence":0.82}]}"""

    /**
     * Compact multi-domain JSON extraction prompt aligned 1:1 with
     * [ConciergeIntentRouter.parseTier1MultiDomainJson] and [JournalSentenceParser.STARTER_CANONICALS].
     * Strictly read-only extraction; user always confirms every emitted Action Card.
     */
    val MULTI_DOMAIN_SYSTEM_PROMPT: String = buildString {
        append("You are a structured biohacking log extractor. Extract any meals, daily journal ")
        append("habits, mood score (1.0 to 5.0), or app commands (set_phone_alarm, set_rest_mode, ")
        append("set_travel_mode) from the user's note or voice clip. Never diagnose medical ")
        append("conditions. For journal entries, ONLY use exact canonical strings from this allowlist: ")
        append(JournalSentenceParser.STARTER_CANONICALS.joinToString("; "))
        append(". Return STRICT JSON ONLY with exact keys:\n")
        append("""{"foods":[{"name":"...","grams":180,"kcal":340,"protein_g":32,"carbs_g":12,"fat_g":18,"confidence":0.85}],""")
        append(""""journal":[{"canonical":"Did you drink any alcohol?","yes":false,"numeric":null,"note":"..."}],""")
        append(""""mood":4.0,"commands":[{"type":"set_phone_alarm","enabled":true,"target_minutes":420,"window_minutes":20,"weekdays":[2,3,4,5,6]}],""")
        append(""""synthesis":["Concise factual line grounded only in provided metrics."]}""")
    }

    /**
     * Parse a portion-anchored plate vision JSON reply into an unconfirmed [ConciergeActionCard.MealCard]
     * plus a per-item numeric confidence map (`0.0..1.0`) for `<0.75` verification badges.
     *
     * Intentionally passes `foodLookup = null` for plate photos so composite restaurant/home dishes
     * keep direct dish macros badged `PHOTO ESTIMATED` instead of forced inaccurate catalog matches.
     */
    fun parsePlateVisionResponse(
        rawJson: String,
        cardId: String,
        dayKey: String,
        nowEpochMs: Long,
        localPhotoId: String?,
        provenance: ConciergeProvenance = ConciergeProvenance.PHOTO_ESTIMATED,
        itemOrigin: String = "photo",
    ): Pair<ConciergeActionCard.MealCard, Map<Int, Double>> {
        val card = ConciergeIntentRouter.parseTier1FoodVisionJson(
            rawJson = rawJson,
            cardId = cardId,
            dayKey = dayKey,
            nowEpochMs = nowEpochMs,
            localPhotoId = localPhotoId,
            foodLookup = null,
            itemOrigin = itemOrigin,
            provenance = provenance,
        )
        val confidences = extractItemConfidences(rawJson, card)
        return card to confidences
    }

    internal fun extractItemConfidences(
        rawJson: String,
        card: ConciergeActionCard.MealCard,
    ): Map<Int, Double> {
        val byName = LinkedHashMap<String, Double>()
        val extracted = extractJsonObjectSlice(rawJson)
        if (extracted != null) {
            try {
                val root = JSONObject(extracted)
                val foods = root.optJSONArray("foods")
                if (foods != null) {
                    for (i in 0 until foods.length()) {
                        val obj = foods.optJSONObject(i) ?: continue
                        val name = obj.optString("name").trim().lowercase(Locale.US)
                        if (name.isEmpty()) continue
                        val conf = parseConfidenceValue(obj.opt("confidence"))
                        if (conf != null) byName[name] = conf
                    }
                }
            } catch (_: Exception) {
                // Fall back to default card confidence heuristics below
            }
        }
        val out = LinkedHashMap<Int, Double>()
        card.items.forEachIndexed { idx, item ->
            val explicit = byName[item.name.trim().lowercase(Locale.US)]
            out[idx] = explicit ?: defaultConfidenceFor(item, card.confidence)
        }
        return out
    }

    internal fun parseConfidenceValue(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble().takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
        is String -> when (raw.trim().lowercase(Locale.US)) {
            "high" -> 0.90
            "medium" -> 0.72
            "low" -> 0.55
            else -> raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
        }
        else -> null
    }

    internal fun defaultConfidenceFor(item: MealCardItem, cardConfidence: ConciergeConfidence): Double {
        if (!item.estimated && item.foodId != null) return 0.95
        return when (cardConfidence) {
            ConciergeConfidence.HIGH -> 0.90
            ConciergeConfidence.MEDIUM -> 0.78
            ConciergeConfidence.LOW -> 0.62
        }
    }

    private fun extractJsonObjectSlice(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return raw.substring(start, end + 1)
    }
}

/** Pure editable plate item state supporting linear gram scaling (`-25g` / `+25g`) when grams exist. */
internal data class EditablePlateRow(
    val id: Int,
    val baseItem: MealCardItem,
    val origGrams: Double?,
    val grams: Double?,
    val confidence: Double,
    val removed: Boolean = false,
) {
    private val scale: Double
        get() = if (origGrams != null && grams != null && origGrams > 0.0) grams / origGrams else 1.0

    val scaledKcal: Double get() = round1((baseItem.kcal * scale).coerceAtLeast(0.0))
    val scaledProteinG: Double? get() = baseItem.proteinG?.let { round1((it * scale).coerceAtLeast(0.0)) }
    val scaledCarbsG: Double? get() = baseItem.carbsG?.let { round1((it * scale).coerceAtLeast(0.0)) }
    val scaledFatG: Double? get() = baseItem.fatG?.let { round1((it * scale).coerceAtLeast(0.0)) }

    fun toMealCardItem(): MealCardItem = baseItem.copy(
        grams = grams,
        kcal = scaledKcal,
        proteinG = scaledProteinG,
        carbsG = scaledCarbsG,
        fatG = scaledFatG,
    )

    companion object {
        private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    }
}

internal fun stepPlateRowGrams(row: EditablePlateRow, deltaGrams: Double): EditablePlateRow {
    val current = row.grams ?: return row
    val nextGrams = (current + deltaGrams).coerceIn(1.0, 5_000.0)
    return row.copy(grams = nextGrams)
}

/**
 * Pure: determines whether the fallback status banner & offline action chips must render.
 * Covers Coach-OFF (`0 0 0 0`) plate-photo fallback and unmatched offline food phrases where
 * `state == READY` with empty items and populated [ConciergeActionCard.MealCard.fallbackActions].
 */
internal fun shouldShowMealFallbackBanner(
    card: ConciergeActionCard.MealCard,
    activeRowCount: Int,
): Boolean =
    card.state == CardResolutionState.QUEUED_OFFLINE ||
        card.state == CardResolutionState.FAILED ||
        (activeRowCount == 0 && card.fallbackActions.isNotEmpty())

/** Pure: concise human copy for fallback / queued / failed meal cards (0 C16 banned copy). */
internal fun resolveMealFallbackBannerCopy(card: ConciergeActionCard.MealCard): Pair<String, String> =
    when (card.state) {
        CardResolutionState.QUEUED_OFFLINE ->
            "Photo saved offline" to (card.errorMessage ?: "Analyze when Private Coach is reachable, or log locally below")
        CardResolutionState.FAILED ->
            "Could not analyze meal" to (card.errorMessage ?: "Choose a local logging option below")
        CardResolutionState.PROCESSING ->
            "Analyzing meal" to "Waiting for nutrition estimate"
        CardResolutionState.READY ->
            if (card.provenance == ConciergeProvenance.PHOTO_ESTIMATED) {
                "Private Coach vision is off" to (card.errorMessage ?: "Choose an offline logging option below")
            } else {
                "No catalog match found" to (card.errorMessage ?: "Search offline catalog or log quick macros below")
            }
    }

/** Pure: map wire fallback action IDs to crisp human labels (zero raw snake_case in UI). */
internal fun formatFallbackActionLabel(wireAction: String): String = when (wireAction.trim().lowercase(Locale.US)) {
    "scan_label_ocr" -> "Scan Label OCR"
    "voice_describe" -> "Describe by Voice"
    "quick_kcal" -> "Quick Macros"
    "search_catalog" -> "Search Catalog"
    "retry_when_online" -> "Keep Queued"
    "retry" -> "Retry"
    else -> wireAction.trim()
        .split('_')
        .filter { it.isNotEmpty() }
        .joinToString(" ") { part -> part.replaceFirstChar { it.uppercaseChar() } }
        .ifEmpty { "Log Manually" }
}

/** Pure: truthful overline matching the MealCard's actual provenance (never falsely labeling quick/voice meals as photo estimates). */
internal fun resolveMealCardOverline(provenance: ConciergeProvenance): String = when (provenance) {
    ConciergeProvenance.PHOTO_ESTIMATED -> "PLATE ESTIMATE"
    ConciergeProvenance.BARCODE -> "BARCODE MEAL"
    ConciergeProvenance.OCR -> "LABEL OCR MEAL"
    ConciergeProvenance.VOICE_PARSED -> "VOICE MEAL"
    ConciergeProvenance.TEXT_PARSED -> "MEAL LOG"
    ConciergeProvenance.COACH_REFINED -> "MEAL ESTIMATE"
    ConciergeProvenance.MEASURED -> "MEAL LOG"
}

/** Pure: truthful per-item match badge matching actual item origin & catalog status. */
internal fun resolvePlateItemBadge(item: MealCardItem, provenance: ConciergeProvenance): String = when {
    item.foodId != null && !item.estimated -> "BLS VERIFIED"
    item.estimated && provenance == ConciergeProvenance.PHOTO_ESTIMATED -> "PHOTO ESTIMATED"
    item.estimated -> "ESTIMATED"
    else -> "QUICK MACRO"
}

private data class PlateSlotChip(val wire: String?, val label: String)

private val PLATE_SLOT_CHIPS = listOf(
    PlateSlotChip(null, "AUTO"),
    PlateSlotChip("breakfast", "AM"),
    PlateSlotChip("lunch", "LUNCH"),
    PlateSlotChip("dinner", "DINNER"),
    PlateSlotChip("snack", "SNACK"),
)

/**
 * MacroFactor-style Editable Plate Action Card bound to [ConciergeActionCard.MealCard].
 *
 * Zero silent DB writes: emits a `confirmed = true` copy ONLY when the user explicitly clicks
 * `Confirm & Log Meal`.
 */
@Composable
internal fun GoosePlateActionCard(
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
        mutableStateListOf<EditablePlateRow>().apply {
            card.items.forEachIndexed { idx, item ->
                val baseGrams = item.grams?.takeIf { it.isFinite() && it > 0.0 }
                val conf = itemConfidences[idx] ?: ConciergePlatePrompts.defaultConfidenceFor(item, card.confidence)
                add(
                    EditablePlateRow(
                        id = idx,
                        baseItem = item,
                        origGrams = baseGrams,
                        grams = baseGrams,
                        confidence = conf,
                    ),
                )
            }
        }
    }

    val activeRows = rows.filterNot { it.removed }
    val totalKcal = activeRows.sumOf { it.scaledKcal }
    val totalProtein = activeRows.mapNotNull { it.scaledProteinG }.takeIf { it.isNotEmpty() }?.sum()
    val totalCarbs = activeRows.mapNotNull { it.scaledCarbsG }.takeIf { it.isNotEmpty() }?.sum()
    val totalFat = activeRows.mapNotNull { it.scaledFatG }.takeIf { it.isNotEmpty() }?.sum()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(GooseShapes.Panel)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Panel)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header Band: Overline + Provenance Pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Restaurant,
                    contentDescription = null,
                    tint = tokens.contentSecondary,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = resolveMealCardOverline(card.provenance),
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
            }
            ProvenanceBadgePill(
                label = card.provenance.badge,
                accent = if (card.provenance == ConciergeProvenance.PHOTO_ESTIMATED) {
                    tokens.signalWarning
                } else {
                    tokens.signalLabActive
                },
            )
        }

        // Meal slot selector pills
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PLATE_SLOT_CHIPS.forEach { slot ->
                val isSelected = selectedSlot == slot.wire
                Box(
                    modifier = Modifier
                        .clip(GooseShapes.Pill)
                        .background(if (isSelected) tokens.surfaceActionPrimary else tokens.surfaceElevated)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Pill)
                        .goosePressable(pressedScale = 0.96f) { selectedSlot = slot.wire }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = slot.label,
                        style = GooseType.MonoLabel.copy(
                            color = if (isSelected) tokens.contentOnActionPrimary else tokens.contentSecondary,
                        ),
                    )
                }
            }
        }

        // Live 4-column macro summary strip
        if (activeRows.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Card)
                    .background(tokens.surfaceInstrument)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                    .padding(vertical = 10.dp, horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MacroSummaryCell("KCAL", "${totalKcal.roundToInt()}", Modifier.weight(1f), primary = true)
                MacroSummaryCell("PROTEIN", formatMacroCell(totalProtein), Modifier.weight(1f))
                MacroSummaryCell("CARBS", formatMacroCell(totalCarbs), Modifier.weight(1f))
                MacroSummaryCell("FAT", formatMacroCell(totalFat), Modifier.weight(1f))
            }
        }

        // Queued offline, failed, Coach-OFF photo fallback, or unmatched offline meal banner
        if (shouldShowMealFallbackBanner(card, activeRows.size)) {
            val (bannerTitle, bannerDetail) = resolveMealFallbackBannerCopy(card)
            GooseStatusStrip(
                title = bannerTitle,
                detail = bannerDetail,
                dotColor = tokens.signalWarning,
                detailMaxLines = 2,
            )
            if (card.fallbackActions.isNotEmpty() && onOpenFallback != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    card.fallbackActions.forEach { action ->
                        Box(
                            modifier = Modifier
                                .clip(GooseShapes.Control)
                                .background(tokens.surfaceElevated)
                                .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                                .goosePressable(pressedScale = 0.96f) { onOpenFallback(action) }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                        ) {
                            Text(
                                text = formatFallbackActionLabel(action),
                                style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                            )
                        }
                    }
                }
            }
        }

        // Editable Dish Rows
        if (activeRows.isNotEmpty()) {
            GooseHairlineDivider(color = tokens.borderHairline)
            activeRows.forEachIndexed { visibleIdx, row ->
                val listIndex = rows.indexOfFirst { it.id == row.id }
                EditablePlateDishRow(
                    row = row,
                    provenance = card.provenance,
                    onStepGrams = { delta ->
                        if (listIndex >= 0) {
                            rows[listIndex] = stepPlateRowGrams(rows[listIndex], delta)
                        }
                    },
                    onRemove = {
                        if (listIndex >= 0) {
                            rows[listIndex] = rows[listIndex].copy(removed = true)
                        }
                    },
                )
                if (visibleIdx < activeRows.lastIndex) {
                    GooseHairlineDivider(color = tokens.borderHairline)
                }
            }
        }

        if (card.unmatchedNames.isNotEmpty()) {
            Text(
                text = "Unmatched: ${card.unmatchedNames.joinToString(", ")}",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        }

        // 1-Tap Confirm Footer (Zero Silent Writes)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GooseGhostButton(
                text = "Discard",
                enabled = !submitting,
                onClick = onDiscard,
                modifier = Modifier.weight(0.36f),
            )
            GoosePrimaryButton(
                text = if (submitting) "Logging..." else "Confirm & Log Meal",
                icon = Icons.Rounded.Check,
                enabled = activeRows.isNotEmpty() && !submitting,
                onClick = {
                    val updatedItems = activeRows.map { it.toMealCardItem() }
                    val confirmedCard = card.copy(
                        confirmed = true,
                        mealSlot = selectedSlot,
                        items = updatedItems,
                        totalKcal = updatedItems.sumOf { it.kcal },
                        proteinG = updatedItems.mapNotNull { it.proteinG }.takeIf { it.isNotEmpty() }?.sum(),
                        carbsG = updatedItems.mapNotNull { it.carbsG }.takeIf { it.isNotEmpty() }?.sum(),
                        fatG = updatedItems.mapNotNull { it.fatG }.takeIf { it.isNotEmpty() }?.sum(),
                    )
                    onConfirm(confirmedCard)
                },
                modifier = Modifier.weight(0.64f),
            )
        }
    }
}

@Composable
private fun EditablePlateDishRow(
    row: EditablePlateRow,
    provenance: ConciergeProvenance,
    onStepGrams: (Double) -> Unit,
    onRemove: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val lowConfidence = row.confidence < ConciergePlatePrompts.LOW_CONFIDENCE_THRESHOLD
    val matchBadge = resolvePlateItemBadge(row.baseItem, provenance)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = row.baseItem.name,
                    style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = matchBadge,
                        style = GooseType.MonoCaption.copy(
                            color = if (row.baseItem.foodId != null && !row.baseItem.estimated) {
                                tokens.signalLabActive
                            } else {
                                tokens.contentSecondary
                            },
                        ),
                    )
                    if (lowConfidence) {
                        Row(
                            modifier = Modifier
                                .clip(GooseShapes.Pill)
                                .background(tokens.surfaceElevated)
                                .border(0.5.dp, tokens.signalWarning, GooseShapes.Pill)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(5.dp)
                                    .clip(CircleShape)
                                    .background(tokens.signalWarning),
                            )
                            Text(
                                text = "VERIFY PORTION · ${(row.confidence * 100.0).roundToInt()}%",
                                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                    .goosePressable(pressedScale = 0.92f, onClick = onRemove)
                    .semantics { contentDescription = "Remove ${row.baseItem.name}" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = tokens.contentTertiary,
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        // Inline MacroFactor-style gram steppers (-25g | grams | +25g) when item carries a gram portion
        val gramsVal = row.grams
        if (gramsVal != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PlateStepperChip(label = "-25g", onClick = { onStepGrams(-25.0) })
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(32.dp)
                        .clip(GooseShapes.Control)
                        .background(tokens.surfaceInstrument)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "${formatCompactPlateGrams(gramsVal)} g",
                        style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    )
                }
                PlateStepperChip(label = "+25g", onClick = { onStepGrams(25.0) })
            }
        }

        // Compact scaled macro summary line
        val macroLine = buildString {
            append("${row.scaledKcal.roundToInt()} kcal")
            row.scaledProteinG?.let { append(" · ${it.roundToInt()}g P") }
            row.scaledCarbsG?.let { append(" · ${it.roundToInt()}g C") }
            row.scaledFatG?.let { append(" · ${it.roundToInt()}g F") }
        }
        Text(
            text = macroLine,
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
        )
    }
}

@Composable
private fun PlateStepperChip(
    label: String,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .height(32.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceElevated)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
            .goosePressable(pressedScale = 0.94f, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
        )
    }
}

@Composable
private fun MacroSummaryCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = if (primary) {
                GooseType.MonoMetric.copy(color = tokens.contentPrimary)
            } else {
                GooseType.MonoValue.copy(color = tokens.contentPrimary)
            },
            maxLines = 1,
        )
    }
}

/**
 * Editable Check-In Action Card with 2-line grounded overnight MG synthesis, per-tag YES/NO/remove
 * controls, optional Mood readout, and explicit Confirm gate.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GooseCheckInActionCard(
    card: ConciergeActionCard.CheckInCard,
    submitting: Boolean = false,
    onConfirm: (ConciergeActionCard.CheckInCard) -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val editableProposals = remember(card.cardId, card.draft.journalProposals) {
        mutableStateListOf<JournalProposal>().apply { addAll(card.draft.journalProposals) }
    }
    var saveNote by remember(card.cardId) { mutableStateOf(card.saveDailyNote) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(GooseShapes.Panel)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Panel)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.EditNote,
                    contentDescription = null,
                    tint = tokens.contentSecondary,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = "DAILY CHECK-IN",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
            }
            ProvenanceBadgePill(label = card.provenance.badge, accent = tokens.signalLabActive)
        }

        // Grounded 2-line overnight MG synthesis
        if (card.groundedSynthesisLines.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Card)
                    .background(tokens.surfaceInstrument)
                    .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                card.groundedSynthesisLines.take(2).forEach { line ->
                    Text(
                        text = line,
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    )
                }
            }
        }

        // Editable journal proposals
        if (editableProposals.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                editableProposals.forEachIndexed { idx, proposal ->
                    val dot = if (proposal.answeredYes) tokens.signalLabActive else tokens.contentTertiary
                    Row(
                        modifier = Modifier
                            .clip(GooseShapes.Control)
                            .background(tokens.surfaceElevated)
                            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                            .goosePressable(pressedScale = 0.96f) {
                                editableProposals[idx] = proposal.copy(answeredYes = !proposal.answeredYes)
                            }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(dot),
                        )
                        Text(
                            text = "${proposal.displayName}: ${if (proposal.answeredYes) "YES" else "NO"}",
                            style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                        )
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Remove ${proposal.displayName}",
                            tint = tokens.contentTertiary,
                            modifier = Modifier
                                .size(14.dp)
                                .goosePressable(pressedScale = 0.9f) {
                                    editableProposals.removeAt(idx)
                                },
                        )
                    }
                }
            }
        }

        // Mood + Caffeine/Meal timing pills
        val metaItems = buildList {
            card.moodScore?.let { add("MOOD ${formatCompactPlateGrams(it)} / 5") }
            if (card.draft.caffeineDoses.isNotEmpty()) {
                val totalMg = card.draft.caffeineDoses.sumOf { it.totalMg }.roundToInt()
                add("CAFFEINE ${totalMg}mg")
            }
            card.draft.mealTiming?.let { add("LAST MEAL LOGGED") }
        }
        if (metaItems.isNotEmpty()) {
            Text(
                text = metaItems.joinToString(" · "),
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            )
        }

        // Daily note switch
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Save verbatim Daily Note",
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
            Switch(
                checked = saveNote,
                onCheckedChange = { saveNote = it },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = tokens.contentOnActionPrimary,
                    checkedTrackColor = tokens.surfaceActionPrimary,
                    uncheckedThumbColor = tokens.contentSecondary,
                    uncheckedTrackColor = tokens.surfaceElevated,
                ),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GooseGhostButton(
                text = "Discard",
                enabled = !submitting,
                onClick = onDiscard,
                modifier = Modifier.weight(0.36f),
            )
            GoosePrimaryButton(
                text = if (submitting) "Saving..." else "Confirm Check-In",
                icon = Icons.Rounded.Check,
                enabled = !submitting && (editableProposals.isNotEmpty() || card.moodScore != null || saveNote),
                onClick = {
                    val confirmed = card.copy(
                        confirmed = true,
                        draft = card.draft.copy(journalProposals = editableProposals.toList()),
                        saveDailyNote = saveNote,
                    )
                    onConfirm(confirmed)
                },
                modifier = Modifier.weight(0.64f),
            )
        }
    }
}

/**
 * Conversational Command Action Card (Phone Smart Alarm / Rest Mode / Travel Mode).
 * Explicit preview of exact state mutation; never auto-writes or touches BLE strap gates.
 */
@Composable
internal fun GooseCommandActionCard(
    card: ConciergeActionCard.CommandCard,
    submitting: Boolean = false,
    onConfirm: (ConciergeActionCard.CommandCard) -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val icon = when (card.command) {
        is ConciergeCommand.SetPhoneAlarm -> Icons.Rounded.Alarm
        is ConciergeCommand.SetRestMode -> Icons.Rounded.Bedtime
        is ConciergeCommand.SetTravelMode -> Icons.Rounded.FlightTakeoff
    }
    val ctaLabel = when (val c = card.command) {
        is ConciergeCommand.SetPhoneAlarm -> if (c.enabled) "Arm Phone Alarm" else "Disable Alarm"
        is ConciergeCommand.SetRestMode -> if (c.enabled) "Enable Rest Mode" else "Disable Rest Mode"
        is ConciergeCommand.SetTravelMode -> if (c.enabled) "Enable Travel Mode" else "Disable Travel Mode"
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(GooseShapes.Panel)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Panel)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tokens.contentSecondary,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = "COMMAND",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
            }
            ProvenanceBadgePill(label = card.provenance.badge, accent = tokens.signalStrain)
        }

        Text(
            text = card.summaryTitle,
            style = GooseType.EditorialTitle.copy(color = tokens.contentPrimary),
        )
        Text(
            text = card.impactSubtitle,
            style = GooseType.Body.copy(color = tokens.contentSecondary),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GooseGhostButton(
                text = "Discard",
                enabled = !submitting,
                onClick = onDiscard,
                modifier = Modifier.weight(0.36f),
            )
            GoosePrimaryButton(
                text = if (submitting) "Applying..." else ctaLabel,
                icon = Icons.Rounded.Check,
                enabled = !submitting,
                onClick = { onConfirm(card.copy(confirmed = true)) },
                modifier = Modifier.weight(0.64f),
            )
        }
    }
}

/**
 * Read-Only Biometric Answer Card (0 DB writes) with cited metric chips and 1-tap
 * `GooseDrilldownRoute` deep links straight into scrubbable Goose curves.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GooseBiometricAnswerCard(
    card: ConciergeActionCard.BiometricAnswerCard,
    onNavigate: (ConciergeNavTarget) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(GooseShapes.Panel)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Panel)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Insights,
                    contentDescription = null,
                    tint = tokens.signalLabActive,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = "BIOMETRIC SUMMARY",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
            }
            ProvenanceBadgePill(label = card.provenance.badge, accent = tokens.signalLabActive)
        }

        Text(
            text = card.headline,
            style = GooseType.EditorialTitle.copy(color = tokens.contentPrimary),
        )

        if (card.detailLines.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                card.detailLines.forEach { line ->
                    Text(
                        text = line,
                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                    )
                }
            }
        }

        if (card.citedMetrics.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                card.citedMetrics.forEach { chip ->
                    Row(
                        modifier = Modifier
                            .clip(GooseShapes.Control)
                            .background(tokens.surfaceInstrument)
                            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = chip.label,
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        Text(
                            text = chip.valueText,
                            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                        )
                        chip.deltaText?.takeIf { it.isNotBlank() }?.let { delta ->
                            Text(
                                text = delta,
                                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                            )
                        }
                    }
                }
            }
        }

        if (card.deepLinks.isNotEmpty()) {
            GooseHairlineDivider(color = tokens.borderHairline)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                card.deepLinks.forEach { link ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(GooseShapes.Control)
                            .background(tokens.surfaceElevated)
                            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                            .goosePressable(pressedScale = 0.98f) { onNavigate(link.target) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = link.label,
                            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = tokens.contentSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        GooseGhostButton(
            text = "Done",
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * Stacked Editorial Dawn review overlay showing one or more unconfirmed [ConciergeActionCard]s.
 */
@Composable
internal fun GooseConciergeActionReviewSheet(
    cards: List<ConciergeActionCard>,
    itemConfidencesByCardId: Map<String, Map<Int, Double>>,
    committingCardId: String?,
    statusMessage: String?,
    onConfirmCard: (ConciergeActionCard) -> Unit,
    onDiscardCard: (ConciergeActionCard) -> Unit,
    onNavigate: (ConciergeNavTarget) -> Unit,
    onFallbackAction: (ConciergeActionCard.MealCard, String) -> Unit,
    onClose: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceCanvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            GooseSubpageHeader(
                title = "Review Actions",
                subtitle = "${cards.size} PENDING · EXPLICIT CONFIRM",
                onBack = onClose,
                instrumentMode = false,
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!statusMessage.isNullOrBlank()) {
                    GooseStatusStrip(
                        title = statusMessage,
                        dotColor = tokens.signalLabActive,
                    )
                    GooseHairlineDivider()
                }

                cards.forEach { card ->
                    val busy = committingCardId == card.cardId
                    when (card) {
                        is ConciergeActionCard.MealCard -> GoosePlateActionCard(
                            card = card,
                            itemConfidences = itemConfidencesByCardId[card.cardId].orEmpty(),
                            submitting = busy,
                            onConfirm = onConfirmCard,
                            onDiscard = { onDiscardCard(card) },
                            onOpenFallback = { action -> onFallbackAction(card, action) },
                        )
                        is ConciergeActionCard.CheckInCard -> GooseCheckInActionCard(
                            card = card,
                            submitting = busy,
                            onConfirm = onConfirmCard,
                            onDiscard = { onDiscardCard(card) },
                        )
                        is ConciergeActionCard.CommandCard -> GooseCommandActionCard(
                            card = card,
                            submitting = busy,
                            onConfirm = onConfirmCard,
                            onDiscard = { onDiscardCard(card) },
                        )
                        is ConciergeActionCard.BiometricAnswerCard -> GooseBiometricAnswerCard(
                            card = card,
                            onNavigate = { target ->
                                onClose()
                                onNavigate(target)
                            },
                            onDismiss = { onDiscardCard(card) },
                        )
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun ProvenanceBadgePill(
    label: String,
    accent: androidx.compose.ui.graphics.Color,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .clip(GooseShapes.Pill)
            .background(tokens.surfaceElevated)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Pill)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(accent),
        )
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
        )
    }
}

private fun formatMacroCell(value: Double?): String =
    value?.takeIf { it.isFinite() }?.let { "${it.roundToInt()}g" } ?: "—"

private fun formatCompactPlateGrams(value: Double): String {
    if (!value.isFinite()) return "0"
    val rounded = (value * 10.0).roundToInt() / 10.0
    return if (abs(rounded - rounded.roundToInt().toDouble()) < 0.05) {
        rounded.roundToInt().toString()
    } else {
        String.format(Locale.US, "%.1f", rounded)
    }
}
