package com.noop.concierge

import com.noop.biohack.CaffeineBedtimeAssessment
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalCatalogDescriptor
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalProposalOrigin
import com.noop.biohack.JournalSentenceParser
import com.noop.biohack.ParsedCheckInDraft
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-JVM Tier-0 offline router + Biometric Q&A synthesizer + defensive Tier-1 JSON parser.
 *
 * Architectural contract:
 * 1. Reuses [JournalSentenceParser] and [ConciergeCommandParser] verbatim.
 * 2. Holds ZERO writable store references; every returned card has `confirmed = false`.
 * 3. Every emitted card passes [ConciergeCardValidator.validate].
 * 4. Defensive Tier-1 JSON parsing strips prose/code fences, rejects negative macros and unknown
 *    hallucinated canonicals, clamps bounds, and never throws on noisy local VLM output.
 */
object ConciergeIntentRouter {

    // Biometric question detection
    private val QUESTION_CUE_REGEX = Regex(
        """(?:\?|\b(?:why|how|what|explain|compare|check|show|tell\s+me)\b|\b(?:is|was|are)\s+my\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val METRIC_HRV_REGEX = Regex("""\b(?:hrv|heart\s+rate\s+variability|rmssd)\b""", RegexOption.IGNORE_CASE)
    private val METRIC_RHR_REGEX = Regex("""\b(?:rhr|resting\s+hr|resting\s+heart\s+rate)\b""", RegexOption.IGNORE_CASE)
    private val METRIC_SLEEP_REGEX = Regex("""\b(?:sleep|deep\s+sleep|rem\s+sleep|sleep\s+debt|sleep\s+efficiency)\b""", RegexOption.IGNORE_CASE)
    private val METRIC_RECOVERY_REGEX = Regex("""\b(?:recovery|charge|readiness)\b""", RegexOption.IGNORE_CASE)
    private val METRIC_STRAIN_REGEX = Regex("""\b(?:strain|effort|load)\b""", RegexOption.IGNORE_CASE)
    private val METRIC_STRESS_REGEX = Regex("""\b(?:daytime\s+stress|stress\s+score|stress\s+level)\b""", RegexOption.IGNORE_CASE)
    private val METRIC_VITALS_REGEX = Regex("""\b(?:skin\s+temp(?:erature)?|temp(?:erature)?|spo2|blood\s+oxygen|resp(?:iratory)?\s+rate)\b""", RegexOption.IGNORE_CASE)

    // Meal voice/text parsing (pure JVM mirror of FoodVoiceParser rules)
    private val MEAL_LEADING_FILLER_REGEX = Regex(
        """^(?:(?:please\s+)?(?:log|add|track|record|ate|had|eat|eating|i\s+ate|i\s+had|just\s+had|just\s+ate)\s+)+""",
        RegexOption.IGNORE_CASE,
    )
    private val KCAL_REGEX = Regex(
        """(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:kcal|kcals|kilocalories?|calories?|cals?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PROTEIN_AFTER_REGEX = Regex(
        """(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\s*(?:of\s+)?(?:protein|prot)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PROTEIN_BEFORE_REGEX = Regex(
        """\b(?:protein|prot)\s*[:=]?\s*(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CARBS_AFTER_REGEX = Regex(
        """(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\s*(?:of\s+)?(?:carbs?|carbohydrates?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CARBS_BEFORE_REGEX = Regex(
        """\b(?:carbs?|carbohydrates?)\s*[:=]?\s*(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FAT_AFTER_REGEX = Regex(
        """(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\s*(?:of\s+)?(?:fats?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FAT_BEFORE_REGEX = Regex(
        """\b(?:fats?)\s*[:=]?\s*(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FOOD_QTY_UNIT_REGEX = Regex(
        """(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?|half|quarter|one|two|three|four|five|six|seven|eight|nine|ten)\s*(kilograms?|kg|grams?|gr|g|millilit(?:er|re)s?|ml|lit(?:er|re)s?|l|ounces?|oz|pounds?|lbs?|scoops?|tablespoons?|tbsp|teaspoons?|tsp|cups?|slices?)\b(?:\s+of\b)?""",
        RegexOption.IGNORE_CASE,
    )
    private val SUPPLEMENT_GUARD_REGEX = Regex(
        """\b(?:magnesium|mag|glycinate|threonate|caffeine|creatine|melatonin|zinc|vitamin|ashwagandha|theanine|omega|coffees?|espressos?|lattes?|americanos?|cappuccinos?|flat\s+whites?|cold\s+brews?|macchiatos?|matcha|teas?|chai|decaf(?:feinated)?|energy\s+drinks?|red\s+bulls?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MULTI_SPACE_REGEX = Regex("""\s+""")
    private val EDGE_PUNCT_REGEX = Regex("""^(?:with|and|of|,|·|-|:)+\s*|\s*(?:with|and|of|,|·|-|:)+$""", RegexOption.IGNORE_CASE)

    private val WORD_NUMBERS: Map<String, Double> = mapOf(
        "half" to 0.5,
        "quarter" to 0.25,
        "one" to 1.0,
        "two" to 2.0,
        "three" to 3.0,
        "four" to 4.0,
        "five" to 5.0,
        "six" to 6.0,
        "seven" to 7.0,
        "eight" to 8.0,
        "nine" to 9.0,
        "ten" to 10.0,
    )

    private val UNIT_TO_GRAMS: Map<String, Double> = mapOf(
        "g" to 1.0, "gr" to 1.0, "gram" to 1.0, "grams" to 1.0,
        "kg" to 1_000.0, "kilogram" to 1_000.0, "kilograms" to 1_000.0,
        "ml" to 1.0, "milliliter" to 1.0, "milliliters" to 1.0, "millilitre" to 1.0, "millilitres" to 1.0,
        "l" to 1_000.0, "liter" to 1_000.0, "liters" to 1_000.0, "litre" to 1_000.0, "litres" to 1_000.0,
        "oz" to 28.35, "ounce" to 28.35, "ounces" to 28.35,
        "lb" to 453.6, "lbs" to 453.6, "pound" to 453.6, "pounds" to 453.6,
        "scoop" to 30.0, "scoops" to 30.0,
        "tbsp" to 15.0, "tablespoon" to 15.0, "tablespoons" to 15.0,
        "tsp" to 5.0, "teaspoon" to 5.0, "teaspoons" to 5.0,
        "cup" to 240.0, "cups" to 240.0,
        "slice" to 35.0, "slices" to 35.0,
    )

    // Nutrition label OCR regexes (for Tier-0 offline label parsing)
    private val LABEL_KCAL_REGEX = Regex("""(?:energy|calories|kcal)[^0-9]{0,16}(\d+(?:[.,]\d+)?)\s*(?:kcal)?""", RegexOption.IGNORE_CASE)
    private val LABEL_PROTEIN_REGEX = Regex("""protein[^0-9]{0,12}(\d+(?:[.,]\d+)?)\s*g?""", RegexOption.IGNORE_CASE)
    private val LABEL_CARBS_REGEX = Regex("""carb(?:ohydrate)?s?[^0-9]{0,12}(\d+(?:[.,]\d+)?)\s*g?""", RegexOption.IGNORE_CASE)
    private val LABEL_FAT_REGEX = Regex("""\bfat[^0-9]{0,12}(\d+(?:[.,]\d+)?)\s*g?""", RegexOption.IGNORE_CASE)

    // Canonical starter + 13-key union + 14th late-meal catalogue descriptors (`DC-P3FBW-530`, `DC-P3FBW-531`).
    val STARTER_CATALOG_DESCRIPTORS: List<JournalCatalogDescriptor> = listOf(
        JournalCatalogDescriptor(JournalSentenceParser.CANONICAL_ALCOHOL, "Alcohol"),
        JournalCatalogDescriptor(JournalSentenceParser.CANONICAL_LATE_CAFFEINE, "Late caffeine"),
        JournalCatalogDescriptor(JournalSentenceParser.CANONICAL_SCREEN_IN_BED, "Screen in bed"),
        JournalCatalogDescriptor(JournalSentenceParser.CANONICAL_LATE_MEAL, "Late meal"),
        JournalCatalogDescriptor(JournalSentenceParser.CANONICAL_STRESSED, "Stressed"),
        JournalCatalogDescriptor(JournalSentenceParser.CANONICAL_SAUNA, "Sauna"),
        JournalCatalogDescriptor(JournalSentenceParser.CANONICAL_SHARE_BED, "Shared bed"),
        JournalCatalogDescriptor(JournalSentenceParser.CANONICAL_SICK, "Sick or ill"),
        JournalCatalogDescriptor(JournalSentenceParser.CANONICAL_MAGNESIUM, "Magnesium"),
        JournalCatalogDescriptor(JournalSentenceParser.CANONICAL_READ_BEFORE_BED, "Read before bed"),
        JournalCatalogDescriptor("Ate breakfast", "Ate breakfast"),
        JournalCatalogDescriptor("Daylight before noon", "Daylight before noon"),
        JournalCatalogDescriptor("Late meal, after 20:00", "Late meal, after 20:00"),
    )

    /** Resolves the single normalized allowlist of behaviour catalogue descriptors for one selected day (`DC-P3FBW-529`, `DC-P3FBW-530`). */
    fun resolveAllowedCatalogDescriptors(
        catalog: List<JournalCatalogDescriptor>,
    ): LinkedHashMap<String, JournalCatalogDescriptor> {
        val allowed = LinkedHashMap<String, JournalCatalogDescriptor>(STARTER_CATALOG_DESCRIPTORS.size + catalog.size)
        for (starter in STARTER_CATALOG_DESCRIPTORS) {
            allowed[JournalSentenceParser.normalizeKey(starter.canonical)] = starter
        }
        for (item in catalog) {
            val norm = JournalSentenceParser.normalizeKey(item.canonical)
            if (norm.isNotEmpty()) {
                val fallbackDisplay = allowed[norm]?.displayName ?: item.canonical
                allowed[norm] = item.copy(displayName = item.displayName.ifBlank { fallbackDisplay })
            }
        }
        return allowed
    }

    /**
     * Pure Tier-0 offline router (`0 0 0 0` network, `<20 ms`). Combines:
     * 1. Biometric Q&A matcher (read-only grounded answer + deep links).
     * 2. [ConciergeCommandParser] (Phone Smart Alarm, Rest Mode, Travel Mode).
     * 3. Offline Meal voice/text parser (quick macros + quantity BLS lookup).
     * 4. [JournalSentenceParser] (verbatim reuse) + [JournalSentenceParser.extractMoodScore].
     */
    fun routeOffline(
        rawInput: String,
        inputMode: ConciergeInputMode = ConciergeInputMode.VOICE,
        date: LocalDate,
        zone: ZoneId,
        plannedBedtimeEpochSec: Long?,
        nowEpochMs: Long,
        catalog: List<JournalCatalogDescriptor> = emptyList(),
        biometricSnapshot: BiometricSnapshot? = null,
        foodLookup: FoodLookupPort? = null,
        idPrefix: String = "card",
        caffeineAssessor: (doses: List<DoseEvent>, bedtimeEpochSec: Long) -> CaffeineBedtimeAssessment?,
    ): List<ConciergeActionCard> {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return emptyList()

        // Bind resolved behaviour descriptor list once per selected day (`DC-P3FBW-529`).
        val resolvedCatalog = resolveAllowedCatalogDescriptors(catalog).values.toList()

        val dayKey = date.toString()
        val provenance = when (inputMode) {
            ConciergeInputMode.VOICE -> ConciergeProvenance.VOICE_PARSED
            ConciergeInputMode.TEXT -> ConciergeProvenance.TEXT_PARSED
            ConciergeInputMode.PHOTO -> ConciergeProvenance.PHOTO_ESTIMATED
            ConciergeInputMode.BARCODE -> ConciergeProvenance.BARCODE
            ConciergeInputMode.LABEL_OCR -> ConciergeProvenance.OCR
        }
        var seq = 0
        fun nextId(kind: String): String = "${idPrefix}_${kind}_${++seq}"

        // 1. Biometric question / synthesis (read-only)
        if (isBiometricQuestion(trimmed)) {
            return listOf(
                buildBiometricAnswerCard(
                    cardId = nextId("bio"),
                    dayKey = dayKey,
                    nowEpochMs = nowEpochMs,
                    rawInput = trimmed,
                    snapshot = biometricSnapshot,
                    provenance = ConciergeProvenance.MEASURED,
                ),
            )
        }

        val cards = mutableListOf<ConciergeActionCard>()

        // 2. Conversational commands (Alarm / Rest Mode / Travel Mode)
        val commands = ConciergeCommandParser.parseAll(trimmed)
        val commandCards = commands.map { match ->
            ConciergeActionCard.CommandCard(
                cardId = nextId("cmd"),
                dayKey = dayKey,
                createdAtEpochMs = nowEpochMs,
                rawInput = trimmed,
                provenance = provenance,
                confidence = ConciergeConfidence.HIGH,
                state = CardResolutionState.READY,
                confirmed = false,
                command = match.command,
                summaryTitle = match.summaryTitle,
                impactSubtitle = match.impactSubtitle,
                requiresExactAlarmPermission = match.command is ConciergeCommand.SetPhoneAlarm && match.command.enabled,
            )
        }

        // Strip command clauses before handing remainder to meal / journal parsers.
        val remainder = if (commands.isNotEmpty()) {
            ConciergeCommandParser.stripCommandClauses(trimmed)
        } else {
            trimmed
        }

        // 3. Offline Meal voice/text parser (quick macros or explicit food quantity + BLS lookup)
        val mealCard = if (remainder.isNotBlank()) {
            tryParseOfflineMeal(
                cardId = nextId("meal"),
                dayKey = dayKey,
                nowEpochMs = nowEpochMs,
                loggedAtEpochSec = nowEpochMs / 1000L,
                rawInput = trimmed,
                remainder = remainder,
                inputMode = inputMode,
                provenance = provenance,
                foodLookup = foodLookup,
            )
        } else {
            null
        }
        if (mealCard != null) {
            cards.add(mealCard)
        }

        // 4. Journal Check-In (reusing JournalSentenceParser verbatim + mood helper)
        val checkInCard = if (remainder.isNotBlank() && mealCard == null) {
            buildOfflineCheckInCard(
                cardId = nextId("checkin"),
                dayKey = dayKey,
                nowEpochMs = nowEpochMs,
                rawInput = trimmed,
                remainder = remainder,
                date = date,
                zone = zone,
                plannedBedtimeEpochSec = plannedBedtimeEpochSec,
                catalog = resolvedCatalog,
                provenance = provenance,
                biometricSnapshot = biometricSnapshot,
                hasRestModeCommand = commands.any { it.command is ConciergeCommand.SetRestMode },
                caffeineAssessor = caffeineAssessor,
            )
        } else {
            null
        }

        // Emit CheckIn + Command cards cleanly. When a sentence begins with an illness+freeze command
        // (e.g. "I'm sick with a fever, freeze my baseline"), both cards are returned for 1-tap review.
        if (checkInCard != null) {
            cards.add(checkInCard)
        }
        cards.addAll(commandCards)

        return cards
    }

    /** Tier-0 barcode lookup hit -> HIGH confidence `MealCard` with `origin="barcode"`. */
    fun buildBarcodeMealCard(
        cardId: String,
        dayKey: String,
        nowEpochMs: Long,
        barcode: String,
        match: FoodLookupCandidate,
        grams: Double? = null,
        loggedAtEpochSec: Long = nowEpochMs / 1000L,
    ): ConciergeActionCard.MealCard {
        val g = (grams ?: match.servingG ?: 100.0).coerceIn(1.0, ConciergeCardValidator.MAX_GRAMS)
        val factor = g / 100.0
        val kcal = round1(match.kcalPer100g * factor)
        val protein = match.proteinPer100g?.let { round1(it * factor) }
        val carbs = match.carbsPer100g?.let { round1(it * factor) }
        val fat = match.fatPer100g?.let { round1(it * factor) }
        val item = MealCardItem(
            foodId = match.foodId,
            name = match.name,
            grams = g,
            kcal = kcal,
            proteinG = protein,
            carbsG = carbs,
            fatG = fat,
            origin = "barcode",
            estimated = false,
            catalogJson = match.catalogJson,
        )
        return ConciergeActionCard.MealCard(
            cardId = cardId,
            dayKey = dayKey,
            createdAtEpochMs = nowEpochMs,
            rawInput = barcode,
            provenance = ConciergeProvenance.BARCODE,
            confidence = ConciergeConfidence.HIGH,
            state = CardResolutionState.READY,
            confirmed = false,
            loggedAtEpochSec = loggedAtEpochSec,
            items = listOf(item),
            totalKcal = kcal,
            proteinG = protein,
            carbsG = carbs,
            fatG = fat,
        )
    }

    /**
     * Tier-0 nutrition label OCR parser -> `MealCard` with `provenance=OCR` and `origin="label"`.
     * Works 100% offline (zero Open Food Facts network calls).
     */
    fun buildLabelOcrMealCard(
        cardId: String,
        dayKey: String,
        nowEpochMs: Long,
        rawLines: List<String>,
        itemName: String = "Scanned Label Item",
        grams: Double = 100.0,
        loggedAtEpochSec: Long = nowEpochMs / 1000L,
    ): ConciergeActionCard.MealCard {
        val joined = rawLines.joinToString(" / ")
        val kcal100 = extractFirstDouble(LABEL_KCAL_REGEX, joined)
        val protein100 = extractFirstDouble(LABEL_PROTEIN_REGEX, joined)
        val carbs100 = extractFirstDouble(LABEL_CARBS_REGEX, joined)
        val fat100 = extractFirstDouble(LABEL_FAT_REGEX, joined)

        if (kcal100 == null) {
            return ConciergeActionCard.MealCard(
                cardId = cardId,
                dayKey = dayKey,
                createdAtEpochMs = nowEpochMs,
                rawInput = joined,
                provenance = ConciergeProvenance.OCR,
                confidence = ConciergeConfidence.LOW,
                state = CardResolutionState.FAILED,
                confirmed = false,
                loggedAtEpochSec = loggedAtEpochSec,
                items = emptyList(),
                totalKcal = 0.0,
                proteinG = null,
                carbsG = null,
                fatG = null,
                fallbackActions = listOf("retry_label_ocr", "quick_kcal", "voice_describe"),
                errorMessage = "Could not read calories from label — retry or enter manually.",
            )
        }

        val g = grams.coerceIn(1.0, ConciergeCardValidator.MAX_GRAMS)
        val factor = g / 100.0
        val kcal = round1(kcal100 * factor)
        val protein = protein100?.let { round1(it * factor) }
        val carbs = carbs100?.let { round1(it * factor) }
        val fat = fat100?.let { round1(it * factor) }
        val item = MealCardItem(
            foodId = null,
            name = itemName.trim().ifEmpty { "Scanned Label Item" },
            grams = g,
            kcal = kcal,
            proteinG = protein,
            carbsG = carbs,
            fatG = fat,
            origin = "label",
            estimated = false,
        )
        return ConciergeActionCard.MealCard(
            cardId = cardId,
            dayKey = dayKey,
            createdAtEpochMs = nowEpochMs,
            rawInput = joined,
            provenance = ConciergeProvenance.OCR,
            confidence = if (protein != null && carbs != null && fat != null) {
                ConciergeConfidence.HIGH
            } else {
                ConciergeConfidence.MEDIUM
            },
            state = CardResolutionState.READY,
            confirmed = false,
            loggedAtEpochSec = loggedAtEpochSec,
            items = listOf(item),
            totalKcal = kcal,
            proteinG = protein,
            carbsG = carbs,
            fatG = fat,
        )
    }

    /**
     * Graceful offline / `0 0 0 0` photo fallback card:
     * - When [tier1Enabled] is `true` and device is offline away from LAN -> `QUEUED_OFFLINE` card.
     * - When [tier1Enabled] is `false` (Coach OFF or `KEY_COACH_MULTIMODAL=false`) -> instant
     *   `READY` fallback card offering `scan_label_ocr`, `voice_describe`, and `quick_kcal`.
     */
    fun buildOfflinePhotoFallbackCard(
        cardId: String,
        dayKey: String,
        nowEpochMs: Long,
        localPhotoId: String?,
        tier1Enabled: Boolean,
        loggedAtEpochSec: Long = nowEpochMs / 1000L,
    ): ConciergeActionCard.MealCard {
        return ConciergeActionCard.MealCard(
            cardId = cardId,
            dayKey = dayKey,
            createdAtEpochMs = nowEpochMs,
            rawInput = localPhotoId?.let { "photo:$it" } ?: "photo",
            provenance = ConciergeProvenance.PHOTO_ESTIMATED,
            confidence = ConciergeConfidence.LOW,
            state = if (tier1Enabled) CardResolutionState.QUEUED_OFFLINE else CardResolutionState.READY,
            confirmed = false,
            loggedAtEpochSec = loggedAtEpochSec,
            items = emptyList(),
            localPhotoId = localPhotoId,
            totalKcal = 0.0,
            proteinG = null,
            carbsG = null,
            fatG = null,
            fallbackActions = if (tier1Enabled) {
                listOf("retry_when_online", "voice_describe", "quick_kcal")
            } else {
                listOf("scan_label_ocr", "voice_describe", "quick_kcal")
            },
        )
    }

    /**
     * Defensive Tier-1 plate-photo JSON parser:
     * Expected shape: `{"foods":[{"name":"...","grams":180,"search":"...","kcal":...,"protein_g":...,"carbs_g":...,"fat_g":...,"confidence":"high|medium|low"}]}`.
     *
     * Strips prose/code fences, matches each food against offline BLS ([foodLookup]) whenever
     * available, marks unmatched restaurant dishes `estimated=true`, rejects negative/NaN macros,
     * and never throws on malformed or hallucinated VLM replies.
     */
    fun parseTier1FoodVisionJson(
        rawJson: String,
        cardId: String,
        dayKey: String,
        nowEpochMs: Long,
        localPhotoId: String?,
        foodLookup: FoodLookupPort? = null,
        loggedAtEpochSec: Long = nowEpochMs / 1000L,
        itemOrigin: String = "photo",
        provenance: ConciergeProvenance = ConciergeProvenance.PHOTO_ESTIMATED,
    ): ConciergeActionCard.MealCard {
        val safeOrigin = if (itemOrigin in ConciergeCardValidator.ALLOWED_FOOD_ORIGINS) itemOrigin else "coach"
        val root = PureJson.extractObject(rawJson)
        val foodsArray = root?.get("foods") as? List<*>
        if (foodsArray == null || foodsArray.isEmpty()) {
            return failedMealCard(
                cardId = cardId,
                dayKey = dayKey,
                nowEpochMs = nowEpochMs,
                rawInput = rawJson.take(240),
                localPhotoId = localPhotoId,
                loggedAtEpochSec = loggedAtEpochSec,
                errorMessage = "Model response did not contain a valid foods list — retry or describe by voice.",
                provenance = provenance,
            )
        }

        val items = mutableListOf<MealCardItem>()
        val unmatchedNames = mutableListOf<String>()
        var anyEstimated = false
        var anyCatalogMatched = false

        for (entry in foodsArray.take(20)) {
            val obj = entry as? Map<*, *> ?: continue
            val name = (obj["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val grams = obj.doubleOrNull("grams")?.takeIf { it.isFinite() && it > 0.0 && it <= ConciergeCardValidator.MAX_GRAMS }
                ?: continue

            // Reject explicitly negative or non-finite kcal/macros from noisy models.
            val rawKcal = obj.doubleOrNull("kcal")
            if (rawKcal != null && (!rawKcal.isFinite() || rawKcal < 0.0 || rawKcal > ConciergeCardValidator.MAX_KCAL)) {
                continue
            }
            val rawProtein = obj.doubleOrNull("protein_g") ?: obj.doubleOrNull("proteinG")
            val rawCarbs = obj.doubleOrNull("carbs_g") ?: obj.doubleOrNull("carbsG")
            val rawFat = obj.doubleOrNull("fat_g") ?: obj.doubleOrNull("fatG")
            if (listOfNotNull(rawProtein, rawCarbs, rawFat).any { !it.isFinite() || it < 0.0 || it > ConciergeCardValidator.MAX_MACRO_G }) {
                continue
            }

            val searchQuery = (obj["search"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: name
            val candidate = foodLookup?.search(searchQuery, 3)?.firstOrNull()
                ?: if (searchQuery != name) foodLookup?.search(name, 3)?.firstOrNull() else null

            if (candidate != null && candidate.kcalPer100g.isFinite() && candidate.kcalPer100g >= 0.0) {
                anyCatalogMatched = true
                val factor = grams / 100.0
                items.add(
                    MealCardItem(
                        foodId = candidate.foodId,
                        name = candidate.name,
                        grams = grams,
                        kcal = round1(candidate.kcalPer100g * factor),
                        proteinG = candidate.proteinPer100g?.let { round1(it * factor) },
                        carbsG = candidate.carbsPer100g?.let { round1(it * factor) },
                        fatG = candidate.fatPer100g?.let { round1(it * factor) },
                        origin = safeOrigin,
                        estimated = false,
                        catalogJson = candidate.catalogJson,
                    ),
                )
            } else if (rawKcal != null && rawKcal > 0.0) {
                anyEstimated = true
                items.add(
                    MealCardItem(
                        foodId = null,
                        name = name,
                        grams = grams,
                        kcal = round1(rawKcal),
                        proteinG = rawProtein?.let(::round1),
                        carbsG = rawCarbs?.let(::round1),
                        fatG = rawFat?.let(::round1),
                        origin = safeOrigin,
                        estimated = true,
                    ),
                )
            } else {
                unmatchedNames.add(name)
            }
        }

        if (items.isEmpty() && unmatchedNames.isEmpty()) {
            return failedMealCard(
                cardId = cardId,
                dayKey = dayKey,
                nowEpochMs = nowEpochMs,
                rawInput = rawJson.take(240),
                localPhotoId = localPhotoId,
                loggedAtEpochSec = loggedAtEpochSec,
                errorMessage = "Rejected invalid or negative food estimates from model — retry or log manually.",
                provenance = provenance,
            )
        }

        val confidence = when {
            items.isEmpty() -> ConciergeConfidence.LOW
            anyEstimated && !anyCatalogMatched -> ConciergeConfidence.LOW
            else -> ConciergeConfidence.MEDIUM
        }
        val totalKcal = round1(items.sumOf { it.kcal })
        val totalProtein = items.mapNotNull { it.proteinG }.takeIf { it.isNotEmpty() }?.sum()?.let(::round1)
        val totalCarbs = items.mapNotNull { it.carbsG }.takeIf { it.isNotEmpty() }?.sum()?.let(::round1)
        val totalFat = items.mapNotNull { it.fatG }.takeIf { it.isNotEmpty() }?.sum()?.let(::round1)

        return ConciergeActionCard.MealCard(
            cardId = cardId,
            dayKey = dayKey,
            createdAtEpochMs = nowEpochMs,
            rawInput = localPhotoId?.let { "photo:$it" } ?: "photo",
            provenance = provenance,
            confidence = confidence,
            state = CardResolutionState.READY,
            confirmed = false,
            loggedAtEpochSec = loggedAtEpochSec,
            items = items,
            unmatchedNames = unmatchedNames,
            localPhotoId = localPhotoId,
            totalKcal = totalKcal,
            proteinG = totalProtein,
            carbsG = totalCarbs,
            fatG = totalFat,
        )
    }

    /**
     * Defensive Tier-1 multi-domain JSON parser for rich voice/text utterances.
     *
     * Strips unknown/hallucinated journal canonicals, rejects negative macros, validates command
     * bounds, and falls back gracefully to Tier-0 [routeOffline] whenever Tier-1 JSON is malformed
     * or empty. Every returned card has `confirmed = false` and passes [ConciergeCardValidator].
     */
    fun parseTier1MultiDomainJson(
        rawJson: String,
        rawInput: String,
        inputMode: ConciergeInputMode = ConciergeInputMode.VOICE,
        date: LocalDate,
        zone: ZoneId,
        plannedBedtimeEpochSec: Long?,
        nowEpochMs: Long,
        catalog: List<JournalCatalogDescriptor> = emptyList(),
        biometricSnapshot: BiometricSnapshot? = null,
        foodLookup: FoodLookupPort? = null,
        idPrefix: String = "t1",
        caffeineAssessor: (doses: List<DoseEvent>, bedtimeEpochSec: Long) -> CaffeineBedtimeAssessment? = { _, _ -> null },
    ): List<ConciergeActionCard> {
        val dayKey = date.toString()
        val failureProvenance = when (inputMode) {
            ConciergeInputMode.VOICE -> ConciergeProvenance.VOICE_PARSED
            ConciergeInputMode.TEXT -> ConciergeProvenance.TEXT_PARSED
            ConciergeInputMode.PHOTO -> ConciergeProvenance.PHOTO_ESTIMATED
            ConciergeInputMode.BARCODE -> ConciergeProvenance.BARCODE
            ConciergeInputMode.LABEL_OCR -> ConciergeProvenance.OCR
        }
        val mealItemOrigin = when (inputMode) {
            ConciergeInputMode.PHOTO -> "photo"
            ConciergeInputMode.VOICE -> "voice"
            ConciergeInputMode.BARCODE -> "barcode"
            ConciergeInputMode.LABEL_OCR -> "label"
            ConciergeInputMode.TEXT -> "coach"
        }
        val root = PureJson.extractObject(rawJson)
        val offlineCards = routeOffline(
            rawInput = rawInput,
            inputMode = inputMode,
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = plannedBedtimeEpochSec,
            nowEpochMs = nowEpochMs,
            catalog = catalog,
            biometricSnapshot = biometricSnapshot,
            foodLookup = foodLookup,
            idPrefix = "${idPrefix}_t0",
            caffeineAssessor = caffeineAssessor,
        )

        if (root == null) {
            return offlineCards.ifEmpty {
                listOf(
                    failedMealCard(
                        cardId = "${idPrefix}_failed_1",
                        dayKey = dayKey,
                        nowEpochMs = nowEpochMs,
                        rawInput = rawInput,
                        localPhotoId = null,
                        loggedAtEpochSec = nowEpochMs / 1000L,
                        errorMessage = "Model returned malformed JSON — retry or edit manually.",
                        provenance = failureProvenance,
                    ),
                )
            }
        }

        val allowedDescriptorsByNorm = resolveAllowedCatalogDescriptors(catalog)

        var seq = 0
        fun nextId(kind: String): String = "${idPrefix}_${kind}_${++seq}"
        val cards = mutableListOf<ConciergeActionCard>()

        // 1. Journal proposals (strictly allowlisted canonicals only!)
        val journalArray = root["journal"] as? List<*>
        val parsedProposals = mutableListOf<JournalProposal>()
        val seenNorms = HashSet<String>()
        if (journalArray != null) {
            for (entry in journalArray) {
                val obj = entry as? Map<*, *> ?: continue
                val rawCanonical = (obj["canonical"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val norm = JournalSentenceParser.normalizeKey(rawCanonical)
                val desc = allowedDescriptorsByNorm[norm] ?: continue // Strip hallucinated canonicals!
                val yes = obj["yes"] as? Boolean ?: continue
                if (!seenNorms.add(norm)) continue
                val num = obj.doubleOrNull("numeric")
                    ?.takeIf { it.isFinite() && it in 0.0..ConciergeCardValidator.MAX_JOURNAL_NUMERIC }
                val note = (obj["note"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                parsedProposals.add(
                    JournalProposal(
                        canonical = desc.canonical,
                        displayName = desc.displayName.ifBlank { desc.canonical },
                        answeredYes = yes,
                        numericValue = num,
                        noteSnippet = note,
                        sourceClause = rawInput,
                        origin = JournalProposalOrigin.COACH,
                    ),
                )
            }
        }

        val moodFromJson = root.doubleOrNull("mood")?.takeIf { it.isFinite() && it in 1.0..5.0 }
        val synthesisFromJson = (root["synthesis"] as? List<*>)
            ?.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            ?.take(2)
            .orEmpty()

        // 2. Commands from JSON (strictly validated)
        val commandsFromJson = parseTier1Commands(root["commands"] as? List<*>)

        // 3. Foods from JSON (only if valid, non-negative)
        val hasFoodsField = root["foods"] is List<*> && (root["foods"] as List<*>).isNotEmpty()
        var rejectedAllFoods = false
        if (hasFoodsField) {
            val mealProvenance = if (inputMode == ConciergeInputMode.PHOTO) {
                ConciergeProvenance.PHOTO_ESTIMATED
            } else {
                ConciergeProvenance.COACH_REFINED
            }
            val mealCard = parseTier1FoodVisionJson(
                rawJson = rawJson,
                cardId = nextId("meal"),
                dayKey = dayKey,
                nowEpochMs = nowEpochMs,
                localPhotoId = null,
                foodLookup = foodLookup,
                itemOrigin = mealItemOrigin,
                provenance = mealProvenance,
            )
            if (mealCard.state == CardResolutionState.READY) {
                cards.add(
                    mealCard.copy(
                        rawInput = rawInput,
                        provenance = mealProvenance,
                    ),
                )
            } else {
                rejectedAllFoods = true
            }
        }

        // Assemble CheckInCard if Tier-1 found valid journal proposals or mood
        if (parsedProposals.isNotEmpty() || moodFromJson != null) {
            val offlineCheckIn = offlineCards.filterIsInstance<ConciergeActionCard.CheckInCard>().firstOrNull()
            val mergedDraft = ParsedCheckInDraft(
                rawSentence = rawInput,
                journalProposals = parsedProposals,
                caffeineDoses = offlineCheckIn?.draft?.caffeineDoses.orEmpty(),
                mealTiming = offlineCheckIn?.draft?.mealTiming,
                unmatchedClauses = emptyList(),
            )
            val hasSick = parsedProposals.any {
                it.canonical == JournalSentenceParser.CANONICAL_SICK && it.answeredYes
            }
            val hasRestCmd = commandsFromJson.any { it.command is ConciergeCommand.SetRestMode }
            cards.add(
                ConciergeActionCard.CheckInCard(
                    cardId = nextId("checkin"),
                    dayKey = dayKey,
                    createdAtEpochMs = nowEpochMs,
                    rawInput = rawInput,
                    provenance = ConciergeProvenance.COACH_REFINED,
                    confidence = ConciergeConfidence.HIGH,
                    state = CardResolutionState.READY,
                    confirmed = false,
                    draft = mergedDraft,
                    moodScore = moodFromJson ?: offlineCheckIn?.moodScore,
                    groundedSynthesisLines = synthesisFromJson.ifEmpty {
                        buildCheckInSynthesisLines(biometricSnapshot)
                    },
                    suggestRestMode = hasSick && !hasRestCmd,
                ),
            )
        }

        for (match in commandsFromJson) {
            cards.add(
                ConciergeActionCard.CommandCard(
                    cardId = nextId("cmd"),
                    dayKey = dayKey,
                    createdAtEpochMs = nowEpochMs,
                    rawInput = rawInput,
                    provenance = ConciergeProvenance.COACH_REFINED,
                    confidence = ConciergeConfidence.HIGH,
                    state = CardResolutionState.READY,
                    confirmed = false,
                    command = match.command,
                    summaryTitle = match.summaryTitle,
                    impactSubtitle = match.impactSubtitle,
                    requiresExactAlarmPermission = match.command is ConciergeCommand.SetPhoneAlarm && match.command.enabled,
                ),
            )
        }

        // If Tier-1 yielded zero valid cards (e.g. all hallucinated/negative as in F20), degrade
        // gracefully to a retryable FAILED card + any valid Tier-0 offline parse.
        if (cards.isEmpty()) {
            if (rejectedAllFoods) {
                val failCard = failedMealCard(
                    cardId = nextId("failed"),
                    dayKey = dayKey,
                    nowEpochMs = nowEpochMs,
                    rawInput = rawInput,
                    localPhotoId = null,
                    loggedAtEpochSec = nowEpochMs / 1000L,
                    errorMessage = "Rejected invalid model output — retry or use offline capture.",
                    provenance = failureProvenance,
                )
                return listOf(failCard) + offlineCards
            }
            return offlineCards.ifEmpty {
                listOf(
                    failedMealCard(
                        cardId = nextId("failed"),
                        dayKey = dayKey,
                        nowEpochMs = nowEpochMs,
                        rawInput = rawInput,
                        localPhotoId = null,
                        loggedAtEpochSec = nowEpochMs / 1000L,
                        errorMessage = "No valid actions found in model response — retry or enter manually.",
                        provenance = failureProvenance,
                    ),
                )
            }
        }

        return cards
    }

    // -------------------------------------------------------------------------
    // Internal Helpers: Biometric Q&A, Meal Voice, Check-In, Tier-1 Commands
    // -------------------------------------------------------------------------

    fun isBiometricQuestion(input: String): Boolean {
        if (!QUESTION_CUE_REGEX.containsMatchIn(input)) return false
        return METRIC_HRV_REGEX.containsMatchIn(input) ||
            METRIC_RHR_REGEX.containsMatchIn(input) ||
            METRIC_SLEEP_REGEX.containsMatchIn(input) ||
            METRIC_RECOVERY_REGEX.containsMatchIn(input) ||
            METRIC_STRAIN_REGEX.containsMatchIn(input) ||
            METRIC_STRESS_REGEX.containsMatchIn(input) ||
            METRIC_VITALS_REGEX.containsMatchIn(input)
    }

    private fun buildBiometricAnswerCard(
        cardId: String,
        dayKey: String,
        nowEpochMs: Long,
        rawInput: String,
        snapshot: BiometricSnapshot?,
        provenance: ConciergeProvenance,
    ): ConciergeActionCard.BiometricAnswerCard {
        val focusHrv = METRIC_HRV_REGEX.containsMatchIn(rawInput)
        val focusRhr = METRIC_RHR_REGEX.containsMatchIn(rawInput)
        val focusSleep = METRIC_SLEEP_REGEX.containsMatchIn(rawInput)
        val focusRecovery = METRIC_RECOVERY_REGEX.containsMatchIn(rawInput)
        val focusStrain = METRIC_STRAIN_REGEX.containsMatchIn(rawInput)
        val focusStress = METRIC_STRESS_REGEX.containsMatchIn(rawInput)
        val focusVitals = METRIC_VITALS_REGEX.containsMatchIn(rawInput)

        val chips = mutableListOf<CitedMetricChip>()
        val details = mutableListOf<String>()
        val links = mutableListOf<ConciergeDeepLink>()

        val hrv = snapshot?.hrvMs
        val hrvBase = snapshot?.hrvBaseline7dMs
        val hrvPctDelta = if (hrv != null && hrvBase != null && hrvBase > 0.0) {
            (((hrv - hrvBase) / hrvBase) * 100.0).roundToInt()
        } else {
            null
        }
        val rhr = snapshot?.restingHrBpm
        val rhrBase = snapshot?.restingHrBaseline7dBpm
        val rhrDelta = if (rhr != null && rhrBase != null) (rhr - rhrBase).roundToInt() else null

        if (hrv != null) {
            val delta = hrvPctDelta?.let { "${signedInt(it)}% vs 7d" }
            chips.add(CitedMetricChip("HRV", "${hrv.roundToInt()} ms", delta))
        }
        if (rhr != null) {
            val delta = rhrDelta?.let { "${signedInt(it)} bpm vs 7d" }
            chips.add(CitedMetricChip("RHR", "${rhr.roundToInt()} bpm", delta))
        }
        snapshot?.sleepMinutes?.let { min ->
            val delta = snapshot.sleepBaseline7dMinutes?.let { base ->
                "${signedInt((min - base).roundToInt())}m vs 7d"
            }
            chips.add(CitedMetricChip("Sleep", formatHoursMinutes(min), delta))
        }
        snapshot?.chargePct?.let { chg ->
            chips.add(CitedMetricChip("Recovery", "${chg.roundToInt()}%", null))
        }

        val headline = when {
            focusHrv && hrv != null && hrvBase != null && hrvPctDelta != null ->
                "HRV is ${hrv.roundToInt()} ms (${signedInt(hrvPctDelta)}% vs your ${hrvBase.roundToInt()} ms 7d baseline)."
            focusRhr && rhr != null && rhrBase != null && rhrDelta != null ->
                "Resting HR is ${rhr.roundToInt()} bpm (${signedInt(rhrDelta)} bpm vs your ${rhrBase.roundToInt()} bpm 7d baseline)."
            focusSleep && snapshot?.sleepMinutes != null ->
                "Overnight sleep was ${formatHoursMinutes(snapshot.sleepMinutes)}."
            focusRecovery && snapshot?.chargePct != null ->
                "Today's Recovery is ${snapshot.chargePct.roundToInt()}%."
            focusStrain && snapshot?.strain != null ->
                "Current Strain is ${String.format(Locale.US, "%.1f", snapshot.strain)}."
            focusStress && snapshot?.stressMean != null ->
                "Daytime Stress averaged ${String.format(Locale.US, "%.1f", snapshot.stressMean)} / 3.0."
            focusVitals && snapshot?.skinTempDevC != null ->
                "Skin temperature deviation is ${signedDecimal1(snapshot.skinTempDevC)}°C."
            else ->
                "Overnight metrics are ready to inspect in your trends."
        }

        // Grounded factual detail line 1: paired autonomic / sleep context
        val pairParts = mutableListOf<String>()
        if (hrv != null && hrvPctDelta != null && !focusHrv) {
            pairParts.add("HRV ${hrv.roundToInt()} ms (${signedInt(hrvPctDelta)}%)")
        }
        if (rhr != null && rhrDelta != null) {
            pairParts.add("RHR ${rhr.roundToInt()} bpm (${signedInt(rhrDelta)} bpm vs 7d)")
        }
        if (snapshot?.skinTempDevC != null && abs(snapshot.skinTempDevC) >= 0.4) {
            pairParts.add("Skin temp ${signedDecimal1(snapshot.skinTempDevC)}°C")
        }
        if (pairParts.isNotEmpty()) {
            details.add("Overnight vitals: ${pairParts.joinToString(" · ")}.")
        }

        // Grounded factual detail line 2: logged confounders from journal
        val confounders = snapshot?.recentConfounders.orEmpty().filter { it.isNotBlank() }
        if (confounders.isNotEmpty()) {
            details.add("Logged yesterday: ${confounders.joinToString(", ")} — known recovery confounders in your log.")
        } else if (details.isEmpty()) {
            details.add("No recent journal confounders logged; open the trend view to inspect your 30-day range.")
        }

        // Legal 1-tap deep links mapped 1:1 to GooseDrilldownRoute
        when {
            focusHrv -> {
                links.add(
                    ConciergeDeepLink(
                        label = "Inspect 30d HRV ›",
                        target = ConciergeNavTarget.MetricHistory(
                            metricWireKey = ConciergeMetricWireKey.HRV.wireKey,
                            range = ConciergeChartRangeWire.D30,
                        ),
                    ),
                )
                links.add(
                    ConciergeDeepLink(
                        label = "Recovery Detail ›",
                        target = ConciergeNavTarget.RecoveryDetail(ConciergeChartRangeWire.D14),
                    ),
                )
            }
            focusRhr -> {
                links.add(
                    ConciergeDeepLink(
                        label = "Inspect 30d RHR ›",
                        target = ConciergeNavTarget.MetricHistory(
                            metricWireKey = ConciergeMetricWireKey.RESTING_HR.wireKey,
                            range = ConciergeChartRangeWire.D30,
                        ),
                    ),
                )
                links.add(
                    ConciergeDeepLink(
                        label = "Recovery Detail ›",
                        target = ConciergeNavTarget.RecoveryDetail(ConciergeChartRangeWire.D14),
                    ),
                )
            }
            focusSleep -> {
                links.add(ConciergeDeepLink("Inspect Sleep Night ›", ConciergeNavTarget.SleepNight(dayKey)))
                links.add(
                    ConciergeDeepLink(
                        label = "30d Sleep Trend ›",
                        target = ConciergeNavTarget.MetricHistory(
                            metricWireKey = ConciergeMetricWireKey.SLEEP_MINUTES.wireKey,
                            range = ConciergeChartRangeWire.D30,
                        ),
                    ),
                )
            }
            focusStrain -> {
                links.add(
                    ConciergeDeepLink(
                        label = "30d Strain Trend ›",
                        target = ConciergeNavTarget.MetricHistory(
                            metricWireKey = ConciergeMetricWireKey.STRAIN.wireKey,
                            range = ConciergeChartRangeWire.D30,
                        ),
                    ),
                )
            }
            focusStress -> {
                links.add(
                    ConciergeDeepLink(
                        label = "30d Stress Trend ›",
                        target = ConciergeNavTarget.MetricHistory(
                            metricWireKey = ConciergeMetricWireKey.STRESS.wireKey,
                            range = ConciergeChartRangeWire.D30,
                        ),
                    ),
                )
            }
            focusVitals -> {
                links.add(
                    ConciergeDeepLink(
                        label = "30d Skin Temp ›",
                        target = ConciergeNavTarget.MetricHistory(
                            metricWireKey = ConciergeMetricWireKey.SKIN_TEMP.wireKey,
                            range = ConciergeChartRangeWire.D30,
                        ),
                    ),
                )
            }
            else -> {
                links.add(
                    ConciergeDeepLink(
                        label = "Recovery Detail ›",
                        target = ConciergeNavTarget.RecoveryDetail(ConciergeChartRangeWire.D14),
                    ),
                )
            }
        }

        return ConciergeActionCard.BiometricAnswerCard(
            cardId = cardId,
            dayKey = dayKey,
            createdAtEpochMs = nowEpochMs,
            rawInput = rawInput,
            provenance = provenance,
            confidence = if (snapshot != null && chips.isNotEmpty()) ConciergeConfidence.HIGH else ConciergeConfidence.MEDIUM,
            state = CardResolutionState.READY,
            confirmed = false,
            headline = headline,
            detailLines = details.take(3),
            citedMetrics = chips.take(4),
            deepLinks = links,
        )
    }

    private fun tryParseOfflineMeal(
        cardId: String,
        dayKey: String,
        nowEpochMs: Long,
        loggedAtEpochSec: Long,
        rawInput: String,
        remainder: String,
        inputMode: ConciergeInputMode,
        provenance: ConciergeProvenance,
        foodLookup: FoodLookupPort?,
    ): ConciergeActionCard.MealCard? {
        val cleaned = remainder
            .trim()
            .replace(MULTI_SPACE_REGEX, " ")
            .replace(MEAL_LEADING_FILLER_REGEX, "")
            .trim()
        if (cleaned.isEmpty()) return null

        val origin = if (inputMode == ConciergeInputMode.VOICE) "voice" else "quick"

        // Case A: Explicit quick macros ("log protein shake 320 kcal 40g protein 15g carbs 8g fat")
        val kcalMatch = KCAL_REGEX.find(cleaned)
        if (kcalMatch != null) {
            val kcal = parsePositiveDouble(kcalMatch.groupValues[1])
                ?.takeIf { it <= ConciergeCardValidator.MAX_KCAL }
            if (kcal != null) {
                val matchedRanges = mutableListOf(kcalMatch.range)
                val protein = extractMacro(cleaned, PROTEIN_AFTER_REGEX, PROTEIN_BEFORE_REGEX, matchedRanges)
                val carbs = extractMacro(cleaned, CARBS_AFTER_REGEX, CARBS_BEFORE_REGEX, matchedRanges)
                val fat = extractMacro(cleaned, FAT_AFTER_REGEX, FAT_BEFORE_REGEX, matchedRanges)
                val name = stripRanges(cleaned, matchedRanges).ifEmpty { "Quick meal" }
                val item = MealCardItem(
                    foodId = null,
                    name = name,
                    grams = null,
                    kcal = round1(kcal),
                    proteinG = protein?.let(::round1),
                    carbsG = carbs?.let(::round1),
                    fatG = fat?.let(::round1),
                    origin = origin,
                    estimated = false,
                )
                return ConciergeActionCard.MealCard(
                    cardId = cardId,
                    dayKey = dayKey,
                    createdAtEpochMs = nowEpochMs,
                    rawInput = rawInput,
                    provenance = provenance,
                    confidence = ConciergeConfidence.HIGH,
                    state = CardResolutionState.READY,
                    confirmed = false,
                    loggedAtEpochSec = loggedAtEpochSec,
                    items = listOf(item),
                    totalKcal = item.kcal,
                    proteinG = item.proteinG,
                    carbsG = item.carbsG,
                    fatG = item.fatG,
                )
            }
        }

        // Case B: Explicit food quantity + food name ("200g grilled salmon") — never steal supplements!
        if (SUPPLEMENT_GUARD_REGEX.containsMatchIn(cleaned)) return null
        val qtyMatch = FOOD_QTY_UNIT_REGEX.find(cleaned) ?: return null
        val rawAmt = qtyMatch.groupValues[1].lowercase(Locale.US)
        val rawUnit = qtyMatch.groupValues[2].lowercase(Locale.US)
        val amount = WORD_NUMBERS[rawAmt] ?: parsePositiveDouble(rawAmt) ?: return null
        val factor = UNIT_TO_GRAMS[rawUnit] ?: return null
        val grams = (amount * factor).takeIf { it > 0.0 && it <= ConciergeCardValidator.MAX_GRAMS } ?: return null
        val query = stripRanges(cleaned, listOf(qtyMatch.range))
        if (query.isEmpty()) return null

        val match = foodLookup?.search(query, 5)?.firstOrNull()
        val itemOrigin = if (inputMode == ConciergeInputMode.VOICE) "voice" else "search"
        if (match != null && match.kcalPer100g.isFinite() && match.kcalPer100g >= 0.0) {
            val scale = grams / 100.0
            val item = MealCardItem(
                foodId = match.foodId,
                name = match.name,
                grams = round1(grams),
                kcal = round1(match.kcalPer100g * scale),
                proteinG = match.proteinPer100g?.let { round1(it * scale) },
                carbsG = match.carbsPer100g?.let { round1(it * scale) },
                fatG = match.fatPer100g?.let { round1(it * scale) },
                origin = itemOrigin,
                estimated = false,
                catalogJson = match.catalogJson,
            )
            return ConciergeActionCard.MealCard(
                cardId = cardId,
                dayKey = dayKey,
                createdAtEpochMs = nowEpochMs,
                rawInput = rawInput,
                provenance = provenance,
                confidence = ConciergeConfidence.MEDIUM,
                state = CardResolutionState.READY,
                confirmed = false,
                loggedAtEpochSec = loggedAtEpochSec,
                items = listOf(item),
                totalKcal = item.kcal,
                proteinG = item.proteinG,
                carbsG = item.carbsG,
                fatG = item.fatG,
            )
        }

        // Unmatched food search phrase with valid quantity -> still emits transparent editable MealCard
        return ConciergeActionCard.MealCard(
            cardId = cardId,
            dayKey = dayKey,
            createdAtEpochMs = nowEpochMs,
            rawInput = rawInput,
            provenance = provenance,
            confidence = ConciergeConfidence.LOW,
            state = CardResolutionState.READY,
            confirmed = false,
            loggedAtEpochSec = loggedAtEpochSec,
            items = emptyList(),
            unmatchedNames = listOf(query),
            totalKcal = 0.0,
            proteinG = null,
            carbsG = null,
            fatG = null,
            fallbackActions = listOf("search_catalog", "quick_kcal"),
        )
    }

    private fun buildOfflineCheckInCard(
        cardId: String,
        dayKey: String,
        nowEpochMs: Long,
        rawInput: String,
        remainder: String,
        date: LocalDate,
        zone: ZoneId,
        plannedBedtimeEpochSec: Long?,
        catalog: List<JournalCatalogDescriptor>,
        provenance: ConciergeProvenance,
        biometricSnapshot: BiometricSnapshot?,
        hasRestModeCommand: Boolean,
        caffeineAssessor: (doses: List<DoseEvent>, bedtimeEpochSec: Long) -> CaffeineBedtimeAssessment?,
    ): ConciergeActionCard.CheckInCard? {
        val rawDraft = JournalSentenceParser.parse(
            sentence = remainder,
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = plannedBedtimeEpochSec,
            catalog = catalog,
            caffeineAssessor = caffeineAssessor,
        )
        val moodScore = JournalSentenceParser.extractMoodScore(remainder)
        val cleanedUnmatched = if (moodScore != null) {
            rawDraft.unmatchedClauses.filterNot { JournalSentenceParser.isMoodClause(it) }
        } else {
            rawDraft.unmatchedClauses
        }
        val draft = rawDraft.copy(
            rawSentence = rawInput,
            unmatchedClauses = cleanedUnmatched,
        )
        val hasStructuredSignal = draft.journalProposals.isNotEmpty() ||
            draft.caffeineDoses.isNotEmpty() ||
            draft.mealTiming != null ||
            moodScore != null
        if (!hasStructuredSignal) return null

        val hasSick = draft.journalProposals.any {
            it.canonical == JournalSentenceParser.CANONICAL_SICK && it.answeredYes
        }
        val confidence = if (draft.unmatchedClauses.isEmpty()) {
            ConciergeConfidence.HIGH
        } else {
            ConciergeConfidence.MEDIUM
        }
        return ConciergeActionCard.CheckInCard(
            cardId = cardId,
            dayKey = dayKey,
            createdAtEpochMs = nowEpochMs,
            rawInput = rawInput,
            provenance = provenance,
            confidence = confidence,
            state = CardResolutionState.READY,
            confirmed = false,
            draft = draft,
            moodScore = moodScore,
            saveDailyNote = true,
            groundedSynthesisLines = buildCheckInSynthesisLines(biometricSnapshot),
            suggestRestMode = hasSick && !hasRestModeCommand,
        )
    }

    private fun buildCheckInSynthesisLines(snapshot: BiometricSnapshot?): List<String> {
        if (snapshot == null) return emptyList()
        val parts = mutableListOf<String>()
        snapshot.hrvMs?.let { hrv ->
            val pct = snapshot.hrvBaseline7dMs?.takeIf { it > 0.0 }?.let { base ->
                " (${signedInt((((hrv - base) / base) * 100.0).roundToInt())}% vs 7d)"
            }.orEmpty()
            parts.add("HRV ${hrv.roundToInt()} ms$pct")
        }
        snapshot.restingHrBpm?.let { rhr ->
            parts.add("RHR ${rhr.roundToInt()} bpm")
        }
        snapshot.sleepMinutes?.let { min ->
            parts.add("Sleep ${formatHoursMinutes(min)}")
        }
        if (parts.isEmpty()) return emptyList()
        return listOf("Overnight baseline context: ${parts.joinToString(" · ")}.")
    }

    private fun parseTier1Commands(rawList: List<*>?): List<ParsedCommandMatch> {
        if (rawList == null) return emptyList()
        val out = mutableListOf<ParsedCommandMatch>()
        for (entry in rawList) {
            val obj = entry as? Map<*, *> ?: continue
            val type = (obj["type"] as? String)?.trim()?.lowercase(Locale.US) ?: continue
            when (type) {
                "set_phone_alarm", "set_alarm", "alarm" -> {
                    val enabled = obj["enabled"] as? Boolean ?: continue
                    val targetMinutes = obj.intOrNull("target_minutes") ?: obj.intOrNull("targetMinutes")
                    if (targetMinutes != null && targetMinutes !in 0..1439) continue
                    val windowMinutes = (obj.intOrNull("window_minutes") ?: obj.intOrNull("windowMinutes"))
                        ?.takeIf { it in 0..60 }
                    val weekdays = (obj["weekdays"] as? List<*>)
                        ?.mapNotNull { (it as? Number)?.toInt()?.takeIf { d -> d in 1..7 } }
                        ?.toSet()
                        ?.takeIf { it.isNotEmpty() }
                    val cmd = ConciergeCommand.SetPhoneAlarm(
                        enabled = enabled,
                        targetMinutes = targetMinutes,
                        windowMinutes = windowMinutes,
                        weekdays = weekdays,
                    )
                    val title = if (enabled) {
                        targetMinutes?.let { "Set Phone Alarm · ${ConciergeCommandParser.formatMinutes(it)}" }
                            ?: "Enable Phone Alarm"
                    } else {
                        "Turn Off Phone Alarm"
                    }
                    out.add(
                        ParsedCommandMatch(
                            command = cmd,
                            summaryTitle = title,
                            impactSubtitle = if (enabled) {
                                "Arms Phone Smart Alarm (phone-only · 0 strap BLE writes)."
                            } else {
                                "Disarms Phone Smart Alarm only."
                            },
                            matchedClause = type,
                        ),
                    )
                }
                "set_rest_mode", "rest_mode" -> {
                    val enabled = obj["enabled"] as? Boolean ?: continue
                    val rawReason = (obj["reason"] as? String)?.trim()?.lowercase(Locale.US)
                    val reason = rawReason?.takeIf { it in ConciergeCardValidator.ALLOWED_REST_REASONS }
                    val durationDays = (obj.intOrNull("duration_days") ?: obj.intOrNull("durationDays"))
                        ?.takeIf { it in 1..30 }
                    val cmd = ConciergeCommand.SetRestMode(
                        enabled = enabled,
                        reason = reason,
                        durationDays = durationDays,
                    )
                    out.add(
                        ParsedCommandMatch(
                            command = cmd,
                            summaryTitle = if (enabled) "Enable Rest Mode" else "Turn Off Rest Mode",
                            impactSubtitle = if (enabled) {
                                "Freezes personal HRV/RHR baselines and pauses illness alerts."
                            } else {
                                "Closes active Rest Mode window and resumes baseline updates."
                            },
                            matchedClause = type,
                        ),
                    )
                }
                "set_travel_mode", "travel_mode" -> {
                    val enabled = obj["enabled"] as? Boolean ?: continue
                    val freeze = obj["freeze_baseline"] as? Boolean ?: obj["freezeBaseline"] as? Boolean ?: enabled
                    val cmd = ConciergeCommand.SetTravelMode(enabled = enabled, freezeBaseline = freeze)
                    out.add(
                        ParsedCommandMatch(
                            command = cmd,
                            summaryTitle = if (enabled) "Enable Travel Mode" else "Turn Off Travel Mode",
                            impactSubtitle = if (enabled) {
                                "Enables Travel Mode during timezone shift."
                            } else {
                                "Clears Travel Mode preference."
                            },
                            matchedClause = type,
                        ),
                    )
                }
            }
        }
        return out
    }

    private fun failedMealCard(
        cardId: String,
        dayKey: String,
        nowEpochMs: Long,
        rawInput: String,
        localPhotoId: String?,
        loggedAtEpochSec: Long,
        errorMessage: String,
        provenance: ConciergeProvenance = ConciergeProvenance.PHOTO_ESTIMATED,
    ): ConciergeActionCard.MealCard = ConciergeActionCard.MealCard(
        cardId = cardId,
        dayKey = dayKey,
        createdAtEpochMs = nowEpochMs,
        rawInput = rawInput,
        provenance = provenance,
        confidence = ConciergeConfidence.LOW,
        state = CardResolutionState.FAILED,
        confirmed = false,
        loggedAtEpochSec = loggedAtEpochSec,
        items = emptyList(),
        localPhotoId = localPhotoId,
        totalKcal = 0.0,
        proteinG = null,
        carbsG = null,
        fatG = null,
        fallbackActions = listOf("retry", "voice_describe", "quick_kcal"),
        errorMessage = errorMessage,
    )

    private fun extractMacro(
        source: String,
        afterRegex: Regex,
        beforeRegex: Regex,
        matchedRanges: MutableList<IntRange>,
    ): Double? {
        val m = afterRegex.find(source) ?: beforeRegex.find(source) ?: return null
        val raw = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: return null
        val value = parsePositiveDouble(raw)?.takeIf { it <= ConciergeCardValidator.MAX_MACRO_G } ?: return null
        matchedRanges += m.range
        return value
    }

    private fun stripRanges(source: String, ranges: List<IntRange>): String {
        val sorted = ranges.sortedBy { it.first }
        val sb = StringBuilder(source.length)
        var cursor = 0
        for (r in sorted) {
            if (r.first > cursor) {
                sb.append(source, cursor, r.first)
                sb.append(' ')
            }
            if (r.last + 1 > cursor) cursor = r.last + 1
        }
        if (cursor < source.length) sb.append(source, cursor, source.length)
        var out = sb.toString().replace(MULTI_SPACE_REGEX, " ").trim()
        while (true) {
            val next = out.replace(EDGE_PUNCT_REGEX, "").replace(MULTI_SPACE_REGEX, " ").trim()
            if (next == out) break
            out = next
        }
        return out
    }

    private fun extractFirstDouble(regex: Regex, text: String): Double? =
        regex.find(text)?.groupValues?.getOrNull(1)?.let(::parsePositiveDouble)

    private fun parsePositiveDouble(raw: String): Double? =
        raw.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }

    private fun round1(v: Double): Double = kotlin.math.round(v * 10.0) / 10.0

    private fun signedInt(v: Int): String = if (v > 0) "+$v" else "$v"

    private fun signedDecimal1(v: Double): String =
        if (v > 0.0) String.format(Locale.US, "+%.1f", v) else String.format(Locale.US, "%.1f", v)

    private fun formatHoursMinutes(minutes: Double): String {
        val total = minutes.roundToInt().coerceAtLeast(0)
        val h = total / 60
        val m = total % 60
        return if (h > 0) "${h}h ${m}m" else "${m}m"
    }

    private fun Map<*, *>.doubleOrNull(key: String): Double? = when (val v = this[key]) {
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull()
        else -> null
    }

    private fun Map<*, *>.intOrNull(key: String): Int? = when (val v = this[key]) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }
}

/**
 * Minimal, crash-proof, pure-Kotlin JSON parser (zero `org.json` dependency so `:biohack-core`
 * stays strictly pure JVM). Tolerates leading/trailing prose and markdown fences around `{...}`.
 */
internal object PureJson {
    fun extractObject(raw: String): Map<String, Any?>? {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        // Try parsing from each '{' to matching '}' in case prose contains stray braces.
        var idx = cleaned.indexOf('{')
        while (idx >= 0) {
            val parser = Parser(cleaned, idx)
            val obj = parser.parseObjectOrNull()
            if (obj != null) return obj
            idx = cleaned.indexOf('{', idx + 1)
        }
        return null
    }

    private class Parser(private val s: String, private var pos: Int) {
        private val len = s.length

        fun parseObjectOrNull(): Map<String, Any?>? = try {
            skipWs()
            if (pos >= len || s[pos] != '{') null else parseObject()
        } catch (_: Exception) {
            null
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= len) throw IllegalArgumentException("Unexpected EOF")
            return when (val c = s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '$c' at $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < len && s[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWs()
                if (pos >= len) throw IllegalArgumentException("Unterminated object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < len && s[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWs()
                if (pos >= len) throw IllegalArgumentException("Unterminated array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < len) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= len) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = s[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > len) throw IllegalArgumentException("Short unicode escape")
                                val hex = s.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < len && s[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < len && s[pos] == '.') {
                isFloat = true
                pos++
                while (pos < len && s[pos] in '0'..'9') pos++
            }
            if (pos < len && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < len && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < len && s[pos] in '0'..'9') pos++
            }
            val token = s.substring(start, pos)
            return if (isFloat) {
                token.toDouble()
            } else {
                token.toLongOrNull() ?: token.toDouble()
            }
        }

        private fun parseLiteral(expected: String, value: Any?): Any? {
            if (!s.startsWith(expected, pos)) throw IllegalArgumentException("Expected $expected at $pos")
            pos += expected.length
            return value
        }

        private fun expect(ch: Char) {
            if (pos >= len || s[pos] != ch) throw IllegalArgumentException("Expected '$ch' at $pos")
            pos++
        }

        private fun skipWs() {
            while (pos < len && s[pos].isWhitespace()) pos++
        }
    }
}
