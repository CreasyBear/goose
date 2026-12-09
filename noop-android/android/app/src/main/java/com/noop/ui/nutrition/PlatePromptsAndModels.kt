package com.noop.ui.nutrition

import com.noop.biohack.JournalSentenceParser
import com.noop.concierge.CardResolutionState
import com.noop.concierge.ConciergeActionCard
import com.noop.concierge.ConciergeConfidence
import com.noop.concierge.ConciergeIntentRouter
import com.noop.concierge.ConciergeProvenance
import com.noop.concierge.MealCardItem
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONObject

object ConciergePlatePrompts {
    const val LOW_CONFIDENCE_THRESHOLD = 0.75

    const val PLATE_VISION_SYSTEM_PROMPT =
        "You are a precision sports nutrition visual estimator. Analyze the meal photo and any " +
            "accompanying voice or text note. Anchor portion weights using visual cues: standard " +
            "dinner plate ~26 cm diameter, cupped hand ~100 g cooked rice/grains/pasta, palm ~130 g " +
            "lean meat/fish, thumb ~15 g oil/butter/sauce. Explicitly account for visible cooking " +
            "oils, glazes, dressings, and sauces. Estimate direct macros for each dish item as " +
            "served (do not substitute unrelated generic staples). Return STRICT JSON ONLY with no " +
            "markdown or commentary:\n" +
            """{"foods":[{"name":"Dish or item name","grams":180,"kcal":340,"protein_g":32,"carbs_g":12,"fat_g":18,"confidence":0.82}]}"""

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
                Unit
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

internal data class EditablePlateEntry(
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

internal typealias EditablePlateRow = EditablePlateEntry

internal fun stepPlateRowGrams(row: EditablePlateEntry, deltaGrams: Double): EditablePlateEntry {
    val current = row.grams ?: return row
    val nextGrams = (current + deltaGrams).coerceIn(1.0, 5_000.0)
    return row.copy(grams = nextGrams)
}

internal fun shouldShowMealFallbackBanner(
    card: ConciergeActionCard.MealCard,
    activeRowCount: Int,
): Boolean =
    card.state == CardResolutionState.QUEUED_OFFLINE ||
        card.state == CardResolutionState.FAILED ||
        (activeRowCount == 0 && card.fallbackActions.isNotEmpty())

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

internal fun resolveMealCardOverline(provenance: ConciergeProvenance): String = when (provenance) {
    ConciergeProvenance.PHOTO_ESTIMATED -> "PLATE ESTIMATE"
    ConciergeProvenance.BARCODE -> "BARCODE MEAL"
    ConciergeProvenance.OCR -> "LABEL OCR MEAL"
    ConciergeProvenance.VOICE_PARSED -> "VOICE MEAL"
    ConciergeProvenance.TEXT_PARSED -> "MEAL LOG"
    ConciergeProvenance.COACH_REFINED -> "MEAL ESTIMATE"
    ConciergeProvenance.MEASURED -> "MEAL LOG"
}

internal fun resolvePlateItemBadge(item: MealCardItem, provenance: ConciergeProvenance): String = when {
    item.foodId != null && !item.estimated -> "CATALOG VERIFIED"
    item.estimated && provenance == ConciergeProvenance.PHOTO_ESTIMATED -> "PHOTO ESTIMATED"
    item.estimated -> "ESTIMATED"
    else -> "QUICK MACRO"
}

internal fun formatCompactPlateGrams(value: Double): String {
    if (!value.isFinite()) return "0"
    val rounded = (value * 10.0).roundToInt() / 10.0
    return if (abs(rounded - rounded.roundToInt().toDouble()) < 0.05) {
        rounded.roundToInt().toString()
    } else {
        String.format(Locale.US, "%.1f", rounded)
    }
}
