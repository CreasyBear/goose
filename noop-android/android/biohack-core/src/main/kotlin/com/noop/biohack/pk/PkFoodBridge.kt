package com.noop.biohack.pk

import com.noop.biohack.DoseEvent
import java.util.Locale

/**
 * Neutral food-entry metadata bridged from `:app` (`CoreFood.Entry`) into `:biohack-core`
 * without introducing any Android or SwiftCore dependency.
 */
data class FoodLogEntryInput(
    val entryId: String,
    val loggedAtEpochSec: Long,
    val name: String,
    val brand: String? = null,
    val grams: Double? = null,
    val alcoholGrams: Double? = null,
) {
    init {
        require(entryId.isNotBlank()) { "entryId must not be blank" }
    }
}

/**
 * A pharmacokinetic dose derived automatically from a logged food or beverage entry.
 */
data class FoodDerivedDose(
    val compoundId: String,
    val compoundName: String,
    val quantity: DoseQuantity,
    val takenAtEpochSec: Long,
    val sourceKind: DoseSourceKind,
    val externalRefId: String,
    val matchedRuleLabel: String,
) {
    /**
     * Materializes this derived entry into a persisted-shape [DoseEvent] for `BiohackStore`.
     */
    fun toDoseEvent(id: String = externalRefId): DoseEvent {
        val spec = PkCompoundCatalog.findByIdOrAlias(compoundId)
        val canonicalMg = if (quantity.family == UnitFamily.MASS) quantity.toCanonical() else 0.0
        return DoseEvent(
            id = id,
            compoundId = compoundId,
            compoundName = spec?.name ?: compoundName,
            doseMg = canonicalMg,
            takenAtEpochSec = takenAtEpochSec,
            halfLifeHours = spec?.halfLifeHours ?: 0.0,
            doseAmount = quantity.amount,
            doseUnit = quantity.unit,
            route = spec?.defaultRoute ?: Route.ORAL,
            formulation = spec?.defaultFormulation ?: Formulation.IMMEDIATE_RELEASE,
            fedState = FedState.AUTO,
            scheduleId = null,
            doseUnknown = false,
            note = matchedRuleLabel,
            overrideHalfLifeHours = null,
            sourceKind = sourceKind,
            externalRefId = externalRefId,
            userModified = false,
        )
    }
}

/**
 * Clean-room 0-tap Food->PK extractor grounded exclusively in measured `alcohol_g` nutrient totals
 * and USDA FoodData Central standard reference beverage caffeine concentrations.
 *
 * - Extracts `ethanol` (`FOOD_LOG_MEASURED`, `g`) whenever `alcoholGrams >= 1.0`.
 * - Extracts `caffeine` (`FOOD_LOG_ESTIMATED`, `mg`) via specific-first beverage lexicon with
 *   hard decaf/herbal/caffeine-free exclusions checked first, `0.5x` half-caff modifier,
 *   dry-vs-prepared matcha scaling, and `[10.0, 600.0] mg` safety clamping.
 * - Drinks containing both alcohol and caffeine (e.g., espresso martini, rum & coke) emit both
 *   doses with distinct deterministic `externalRefId = "food:${entryId}:${compoundId}"`.
 */
object CoreFoodPkExtractor {

    const val MIN_ALCOHOL_GRAMS: Double = 1.0
    const val MIN_CAFFEINE_MG: Double = 10.0
    const val MAX_CAFFEINE_MG: Double = 600.0
    const val HALF_CAFF_MULTIPLIER: Double = 0.5
    const val MATCHA_DRY_POWDER_MAX_GRAMS: Double = 10.0
    const val MATCHA_DRY_MG_PER_GRAM: Double = 32.0

    private data class CaffeineBeverageRule(
        val label: String,
        val pattern: Regex,
        val mgPer100g: Double,
        val fallbackSingleServingMg: Double,
        val isMatcha: Boolean = false,
    )

    private fun wordBounded(vararg alternatives: String): Regex =
        Regex(
            "(?<![\\p{L}\\p{N}])(?:${alternatives.joinToString("|")})(?![\\p{L}\\p{N}])",
            RegexOption.IGNORE_CASE,
        )

    /** Hard caffeine exclusions checked FIRST before any beverage match. */
    private val CAFFEINE_EXCLUSION_REGEX: Regex = wordBounded(
        "decaf",
        "decaffeinated",
        "caffeine[\\s-]+free",
        "without\\s+caffeine",
        "no\\s+caffeine",
        "koffeinfrei",
        "entkoffeiniert",
        "herbal",
        "rooibos",
        "chamomile",
        "peppermint",
        "hibiscus",
        "ginger\\s+tea",
        "barley\\s+tea",
        "tisane",
        "turmeric",
        "golden\\s+milk",
        "golden\\s+latte",
        "beetroot",
    )

    /**
     * Non-beverage foods, coffee substitutes, creamers, desserts, confectionery, and beers
     * excluded from caffeine extraction so USDA/BLS solid foods and nitro beers never emit
     * phantom caffeine doses (measured `alcohol_g` still extracts ethanol independently).
     */
    private val NON_BEVERAGE_EXCLUSION_REGEX: Regex = wordBounded(
        "coffee[\\s-]?cake",
        "coffee[\\s-]+creamer",
        "coffee[\\s-]+cream",
        "coffee[\\s-]+whiteners?",
        "creamer",
        "coffee[\\s-]+substitute",
        "kaffee[\\s-]?ersatz",
        "kaffeeersatzpulver",
        "zichorienkaffee",
        "zichorienkaffeepulver",
        "kaffeesahne",
        "kaffeegebäck",
        "kaffeecreme",
        "mokkacreme",
        "mokkasahne",
        "mokkabuttercreme",
        "mokkaflammeri",
        "speiseeis",
        "kaffeeeis",
        "mokkasahneeis",
        "ice[\\s-]+cream",
        "gelato",
        "cake",
        "torte",
        "cookies?",
        "muffins?",
        "pastry",
        "bread",
        "candy",
        "candies",
        "pralinen",
        "syrup",
        "sauce",
        "yogurt",
        "joghurt",
        "pudding",
        "bars?",
        "chocolate",
        "\\p{L}*schokolade",
        "tea[\\s-]+tree",
        "beer",
        "stout",
        "ale",
        "lager",
    )

    /** Half-caff modifier (`0.5x` multiplier applied prior to clamping). */
    private val HALF_CAFF_REGEX: Regex = wordBounded(
        "half[\\s-]+caff",
        "half\\s+the\\s+caffeine",
        "50\\s*%\\s+less\\s+caffeine",
        "koffeinreduziert",
    )

    /**
     * USDA FoodData Central reference caffeine concentrations ordered most-specific first.
     * Milk-diluted espresso drinks (`latte macchiato`, `caramel macchiato`, `latte`, `cappuccino`,
     * `flat white`, `mocha`) match BEFORE pure espresso (`espresso`, `macchiato`) so 250-355 g
     * milk beverages are never scaled at pure espresso concentration (`212 mg/100g`).
     */
    private val CAFFEINE_RULES: List<CaffeineBeverageRule> = listOf(
        CaffeineBeverageRule(
            label = "USDA cold brew reference",
            pattern = wordBounded(
                "cold[\\s-]+brew",
                "coldbrew",
                "nitro[\\s-]+(?:cold[\\s-]+brew|coldbrew|coffee|brew)",
            ),
            mgPer100g = 85.0,
            fallbackSingleServingMg = 180.0,
        ),
        CaffeineBeverageRule(
            label = "USDA matcha reference",
            pattern = wordBounded("matcha"),
            mgPer100g = 35.0,
            fallbackSingleServingMg = 70.0,
            isMatcha = true,
        ),
        CaffeineBeverageRule(
            label = "USDA espresso milk drink reference",
            pattern = wordBounded(
                "latte[\\s-]+macchiato",
                "caramel[\\s-]+macchiato",
                "vanilla[\\s-]+macchiato",
                "iced[\\s-]+macchiato",
                "latte",
                "cappuccino",
                "flat[\\s-]+white",
                "mocha",
            ),
            mgPer100g = 32.0,
            fallbackSingleServingMg = 75.0,
        ),
        CaffeineBeverageRule(
            label = "USDA espresso reference",
            pattern = wordBounded("espresso", "ristretto", "cortado", "macchiato"),
            mgPer100g = 212.0,
            fallbackSingleServingMg = 64.0,
        ),
        CaffeineBeverageRule(
            label = "USDA brewed coffee reference",
            pattern = wordBounded("coffee", "drip", "americano", "pour[\\s-]+over", "pourover", "kaffee", "filterkaffee", "eiskaffee"),
            mgPer100g = 40.0,
            fallbackSingleServingMg = 95.0,
        ),
        CaffeineBeverageRule(
            label = "USDA energy drink reference",
            pattern = wordBounded("energy[\\s-]+drink", "red[\\s-]+bull", "redbull", "monster", "celsius"),
            mgPer100g = 32.0,
            fallbackSingleServingMg = 80.0,
        ),
        CaffeineBeverageRule(
            label = "USDA yerba mate reference",
            pattern = wordBounded("yerba[\\s-]+mate", "yerba", "mate[\\s-]+tee"),
            mgPer100g = 35.0,
            fallbackSingleServingMg = 80.0,
        ),
        CaffeineBeverageRule(
            label = "USDA black tea reference",
            pattern = wordBounded(
                "black[\\s-]+tea",
                "earl[\\s-]+grey",
                "earl[\\s-]+gray",
                "chai",
                "schwarztee",
                "tea\\s*,[^\\n]*?(?<![\\p{L}\\p{N}])black",
            ),
            mgPer100g = 20.0,
            fallbackSingleServingMg = 48.0,
        ),
        CaffeineBeverageRule(
            label = "USDA green/oolong tea reference",
            pattern = wordBounded(
                "green[\\s-]+tea",
                "oolong",
                "sencha",
                "grüntee",
                "gruentee",
                "grüner[\\s-]+tee",
                "tea\\s*,[^\\n]*?(?<![\\p{L}\\p{N}])green",
            ),
            mgPer100g = 12.0,
            fallbackSingleServingMg = 28.0,
        ),
        CaffeineBeverageRule(
            label = "USDA caffeinated cola reference",
            pattern = wordBounded("cola", "colagetränk", "colagetraenk", "coke", "pepsi", "dr\\.?\\s*pepper", "mountain[\\s-]+dew", "mtn[\\s-]+dew"),
            mgPer100g = 10.0,
            fallbackSingleServingMg = 36.0,
        ),
    )

    fun externalRefId(entryId: String, compoundId: String): String =
        "food:$entryId:$compoundId"

    fun extract(
        entryId: String,
        loggedAtEpochSec: Long,
        name: String,
        brand: String? = null,
        grams: Double? = null,
        alcoholGrams: Double? = null,
    ): List<FoodDerivedDose> = extract(
        FoodLogEntryInput(
            entryId = entryId,
            loggedAtEpochSec = loggedAtEpochSec,
            name = name,
            brand = brand,
            grams = grams,
            alcoholGrams = alcoholGrams,
        ),
    )

    fun extractAll(entries: List<FoodLogEntryInput>): List<FoodDerivedDose> =
        entries.flatMap(::extract)

    fun extract(entry: FoodLogEntryInput): List<FoodDerivedDose> {
        val results = mutableListOf<FoodDerivedDose>()

        val alc = entry.alcoholGrams
        if (alc != null && alc.isFinite() && alc >= MIN_ALCOHOL_GRAMS) {
            results.add(
                FoodDerivedDose(
                    compoundId = PkCompoundCatalog.ETHANOL.id,
                    compoundName = PkCompoundCatalog.ETHANOL.name,
                    quantity = DoseQuantity(alc, DoseUnit.G),
                    takenAtEpochSec = entry.loggedAtEpochSec,
                    sourceKind = DoseSourceKind.FOOD_LOG_MEASURED,
                    externalRefId = externalRefId(entry.entryId, PkCompoundCatalog.ETHANOL.id),
                    matchedRuleLabel = "Measured alcohol_g from food log",
                ),
            )
        }

        extractCaffeine(entry)?.let(results::add)

        return results
    }

    private fun extractCaffeine(entry: FoodLogEntryInput): FoodDerivedDose? {
        val searchText = listOfNotNull(
            entry.name.trim().takeIf { it.isNotEmpty() },
            entry.brand?.trim()?.takeIf { it.isNotEmpty() },
        ).joinToString(" ").lowercase(Locale.ROOT)
        if (searchText.isEmpty()) return null

        // Hard exclusions checked first so decaf, caffeine-free, herbal, and non-beverage foods
        // never emit phantom caffeine doses.
        if (CAFFEINE_EXCLUSION_REGEX.containsMatchIn(searchText)) return null
        if (NON_BEVERAGE_EXCLUSION_REGEX.containsMatchIn(searchText)) return null

        val matchedRule = CAFFEINE_RULES.firstOrNull { it.pattern.containsMatchIn(searchText) }
            ?: return null

        val validGrams = entry.grams?.takeIf { it.isFinite() && it > 0.0 }
        val rawMg = when {
            validGrams == null -> matchedRule.fallbackSingleServingMg
            matchedRule.isMatcha && validGrams <= MATCHA_DRY_POWDER_MAX_GRAMS ->
                validGrams * MATCHA_DRY_MG_PER_GRAM
            else -> (validGrams / 100.0) * matchedRule.mgPer100g
        }

        val isHalfCaff = HALF_CAFF_REGEX.containsMatchIn(searchText)
        val scaledMg = if (isHalfCaff) rawMg * HALF_CAFF_MULTIPLIER else rawMg
        val clampedMg = scaledMg.coerceIn(MIN_CAFFEINE_MG, MAX_CAFFEINE_MG)

        val ruleSuffix = if (isHalfCaff) " (half-caff 0.5x)" else ""
        return FoodDerivedDose(
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            compoundName = PkCompoundCatalog.CAFFEINE.name,
            quantity = DoseQuantity(clampedMg, DoseUnit.MG),
            takenAtEpochSec = entry.loggedAtEpochSec,
            sourceKind = DoseSourceKind.FOOD_LOG_ESTIMATED,
            externalRefId = externalRefId(entry.entryId, PkCompoundCatalog.CAFFEINE.id),
            matchedRuleLabel = "${matchedRule.label}$ruleSuffix",
        )
    }
}
