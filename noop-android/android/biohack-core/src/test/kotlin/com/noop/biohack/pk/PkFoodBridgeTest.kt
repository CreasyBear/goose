package com.noop.biohack.pk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies clean-room 0-tap Food->PK extraction (`CoreFoodPkExtractor`) across measured ethanol,
 * all 10 USDA caffeine beverage classes, hard decaf/herbal exclusions, half-caff `0.5x`, dry vs.
 * prepared matcha, `[10, 600] mg` clamping, dual-compound cocktails, and deterministic `externalRefId`.
 */
class PkFoodBridgeTest {

    private val t0: Long = 1_760_000_000L

    @Test
    fun measuredAlcoholGramsExtractsEthanolAboveThresholdAndIgnoresTraceAmounts() {
        val beer = CoreFoodPkExtractor.extract(
            entryId = "entry_beer_1",
            loggedAtEpochSec = t0,
            name = "Craft IPA",
            grams = 355.0,
            alcoholGrams = 16.5,
        )
        assertEquals(1, beer.size)
        val dose = beer.single()
        assertEquals("ethanol", dose.compoundId)
        assertEquals(DoseSourceKind.FOOD_LOG_MEASURED, dose.sourceKind)
        assertEquals(DoseUnit.G, dose.quantity.unit)
        assertEquals(16.5, dose.quantity.amount, 1e-9)
        assertEquals("food:entry_beer_1:ethanol", dose.externalRefId)

        // Exact boundary 1.0 g extracts; trace 0.99 g (kombucha / NA beer) does not.
        val boundary = CoreFoodPkExtractor.extract("e_1g", t0, "Light Shandy", alcoholGrams = 1.0)
        assertEquals(1, boundary.size)
        assertEquals(1.0, boundary.single().quantity.amount, 1e-9)

        val trace = CoreFoodPkExtractor.extract("e_na", t0, "Non-Alcoholic Beer", alcoholGrams = 0.99)
        assertTrue("Trace alcohol < 1.0 g must not emit ethanol dose", trace.isEmpty())
    }

    @Test
    fun allTenUsdaCaffeineCategoriesExtractScaledAndFallbackAmounts() {
        data class CategoryCase(
            val id: String,
            val name: String,
            val brand: String?,
            val grams: Double,
            val expectedScaledMg: Double,
            val expectedFallbackMg: Double,
        )

        val cases = listOf(
            CategoryCase("c1", "Double Espresso", null, 60.0, 127.2, 64.0),
            CategoryCase("c2", "Ristretto Shot", null, 30.0, 63.6, 64.0),
            CategoryCase("c3", "Cortado", null, 100.0, 212.0, 64.0),
            CategoryCase("c4", "Espresso Macchiato", null, 50.0, 106.0, 64.0),
            CategoryCase("c5", "Cold Brew Coffee", null, 300.0, 255.0, 180.0),
            CategoryCase("c6", "Nitro Cold Brew", null, 200.0, 170.0, 180.0),
            CategoryCase("c7", "Iced Matcha Beverage", null, 240.0, 84.0, 70.0),
            CategoryCase("c8", "Oat Milk Latte", null, 300.0, 96.0, 75.0),
            CategoryCase("c9", "Cappuccino", null, 200.0, 64.0, 75.0),
            CategoryCase("c10", "Flat White", null, 200.0, 64.0, 75.0),
            CategoryCase("c11", "Iced Mocha", null, 250.0, 80.0, 75.0),
            CategoryCase("c12", "Pour Over Coffee", null, 250.0, 100.0, 95.0),
            CategoryCase("c13", "Americano", null, 300.0, 120.0, 95.0),
            CategoryCase("c14", "Filterkaffee", null, 200.0, 80.0, 95.0),
            CategoryCase("c15", "Zero Ultra", "Monster", 500.0, 160.0, 80.0),
            CategoryCase("c16", "Red Bull Sugarfree", null, 250.0, 80.0, 80.0),
            CategoryCase("c17", "Sparkling Orange", "Celsius", 355.0, 113.6, 80.0),
            CategoryCase("c18", "Yerba Mate Traditional", null, 250.0, 87.5, 80.0),
            CategoryCase("c19", "Earl Grey Black Tea", null, 250.0, 50.0, 48.0),
            CategoryCase("c20", "Schwarztee", null, 300.0, 60.0, 48.0),
            CategoryCase("c21", "Spiced Chai Tea", null, 240.0, 48.0, 48.0),
            CategoryCase("c22", "Sencha Green Tea", null, 250.0, 30.0, 28.0),
            CategoryCase("c23", "Bio Grüntee", null, 300.0, 36.0, 28.0),
            CategoryCase("c24", "Oolong Tea", null, 200.0, 24.0, 28.0),
            CategoryCase("c25", "Diet Pepsi", null, 355.0, 35.5, 36.0),
            CategoryCase("c26", "Dr. Pepper Zero", null, 355.0, 35.5, 36.0),
            CategoryCase("c27", "Mountain Dew", null, 355.0, 35.5, 36.0),
        )

        for (c in cases) {
            val scaled = CoreFoodPkExtractor.extract(c.id, t0, c.name, c.brand, grams = c.grams)
            assertEquals("Expected 1 caffeine dose for ${c.name}", 1, scaled.size)
            val dScaled = scaled.single()
            assertEquals("caffeine", dScaled.compoundId)
            assertEquals(DoseSourceKind.FOOD_LOG_ESTIMATED, dScaled.sourceKind)
            assertEquals(DoseUnit.MG, dScaled.quantity.unit)
            assertEquals("Scaled mg mismatch for ${c.name}", c.expectedScaledMg, dScaled.quantity.amount, 1e-6)
            assertEquals("food:${c.id}:caffeine", dScaled.externalRefId)

            val fallback = CoreFoodPkExtractor.extract(c.id, t0, c.name, c.brand, grams = null)
            assertEquals("Fallback mg mismatch for ${c.name}", c.expectedFallbackMg, fallback.single().quantity.amount, 1e-6)
        }
    }

    @Test
    fun hardExclusionsSuppressAllDecafCaffeineFreeAndHerbalBeverages() {
        val excludedItems = listOf(
            "Decaf Espresso" to null,
            "Decaffeinated Green Tea" to null,
            "Caffeine-Free Diet Coke" to null,
            "Caffeine Free Cola" to null,
            "Black Tea Without Caffeine" to null,
            "Coffee (No Caffeine)" to null,
            "Kaffee Koffeinfrei" to null,
            "Entkoffeiniert Espresso" to null,
            "Herbal Tea Blend" to null,
            "Rooibos Chai" to null,
            "Chamomile Tea" to null,
            "Peppermint Infusion" to null,
            "Iced Hibiscus Tea" to null,
            "Fresh Ginger Tea" to null,
            "Roasted Barley Tea" to null,
            "Evening Tisane" to null,
            "Cold Brew" to "Decaf Roasters",
        )

        for ((idx, pair) in excludedItems.withIndex()) {
            val (name, brand) = pair
            val doses = CoreFoodPkExtractor.extract("ex_$idx", t0, name, brand, grams = 250.0)
            assertTrue("Expected exclusion for '$name' (brand=$brand), got $doses", doses.isEmpty())
        }

        // Plain non-caffeinated foods produce zero doses
        assertTrue(CoreFoodPkExtractor.extract("food_1", t0, "Grilled Salmon & Broccoli", grams = 300.0).isEmpty())
        assertTrue(CoreFoodPkExtractor.extract("food_2", t0, "Sparkling Water", grams = 500.0).isEmpty())
    }

    @Test
    fun halfCaffModifierAppliesHalfMultiplierAcrossAllVariants() {
        val variants = listOf(
            "Half-Caff Drip Coffee",
            "Half Caff Americano",
            "Coffee with Half the Caffeine",
            "Brewed Coffee (50% less caffeine)",
            "Kaffee Koffeinreduziert",
        )
        for ((idx, name) in variants.withIndex()) {
            val scaled = CoreFoodPkExtractor.extract("hc_$idx", t0, name, grams = 250.0).single()
            // 250 g * 40 mg/100g = 100 mg * 0.5 = 50 mg
            assertEquals("Half-caff scaled mismatch for '$name'", 50.0, scaled.quantity.amount, 1e-6)

            val fallback = CoreFoodPkExtractor.extract("hcf_$idx", t0, name, grams = null).single()
            // 95 mg * 0.5 = 47.5 mg
            assertEquals("Half-caff fallback mismatch for '$name'", 47.5, fallback.quantity.amount, 1e-6)
        }
    }

    @Test
    fun matchaDistinguishesDryPowderFromPreparedBeverageAndClampsWithin10To600Mg() {
        // Dry matcha powder (<= 10 g): 32 mg/g
        val dry2g = CoreFoodPkExtractor.extract("m_2g", t0, "Ceremonial Matcha Powder", grams = 2.0).single()
        assertEquals(64.0, dry2g.quantity.amount, 1e-6)

        val dry10g = CoreFoodPkExtractor.extract("m_10g", t0, "Matcha Powder", grams = 10.0).single()
        assertEquals(320.0, dry10g.quantity.amount, 1e-6)

        // Prepared matcha (> 10 g): 35 mg/100g
        val prepared200g = CoreFoodPkExtractor.extract("m_200g", t0, "Matcha Latte", grams = 200.0).single()
        assertEquals(70.0, prepared200g.quantity.amount, 1e-6)

        // Lower clamp at 10 mg (tiny sip of cola: 20 g * 10/100 = 2 mg -> 10 mg)
        val lowClamped = CoreFoodPkExtractor.extract("clamp_lo", t0, "Cola", grams = 20.0).single()
        assertEquals(10.0, lowClamped.quantity.amount, 1e-6)

        // Upper clamp at 600 mg (huge 500 g espresso: 500 * 212/100 = 1060 mg -> 600 mg)
        val highClamped = CoreFoodPkExtractor.extract("clamp_hi", t0, "Espresso Jug", grams = 500.0).single()
        assertEquals(600.0, highClamped.quantity.amount, 1e-6)
    }

    @Test
    fun dualAlcoholAndCaffeineCocktailsEmitDistinctDeterministicExternalRefIds() {
        val espressoMartini = CoreFoodPkExtractor.extract(
            entryId = "cocktail_42",
            loggedAtEpochSec = t0,
            name = "Espresso Martini",
            grams = 45.0,
            alcoholGrams = 14.0,
        )
        assertEquals(2, espressoMartini.size)

        val eth = espressoMartini.first { it.compoundId == "ethanol" }
        val caf = espressoMartini.first { it.compoundId == "caffeine" }
        assertEquals(DoseSourceKind.FOOD_LOG_MEASURED, eth.sourceKind)
        assertEquals(14.0, eth.quantity.amount, 1e-9)
        assertEquals("food:cocktail_42:ethanol", eth.externalRefId)

        assertEquals(DoseSourceKind.FOOD_LOG_ESTIMATED, caf.sourceKind)
        assertEquals(95.4, caf.quantity.amount, 1e-6) // 45 g * 212/100 = 95.4 mg
        assertEquals("food:cocktail_42:caffeine", caf.externalRefId)

        // Rum & Coke dual extraction
        val rumAndCoke = CoreFoodPkExtractor.extract(
            entryId = "cocktail_43",
            loggedAtEpochSec = t0,
            name = "Rum & Coke",
            grams = 250.0,
            alcoholGrams = 14.0,
        )
        assertEquals(2, rumAndCoke.size)
        assertEquals(
            setOf("food:cocktail_43:ethanol", "food:cocktail_43:caffeine"),
            rumAndCoke.map { it.externalRefId }.toSet(),
        )
        assertEquals(25.0, rumAndCoke.first { it.compoundId == "caffeine" }.quantity.amount, 1e-6)

        // Decaf Espresso Martini still extracts measured alcohol, suppresses caffeine
        val decafMartini = CoreFoodPkExtractor.extract(
            entryId = "cocktail_44",
            loggedAtEpochSec = t0,
            name = "Decaf Espresso Martini",
            grams = 120.0,
            alcoholGrams = 14.0,
        )
        assertEquals(1, decafMartini.size)
        assertEquals("ethanol", decafMartini.single().compoundId)
        assertEquals("food:cocktail_44:ethanol", decafMartini.single().externalRefId)

        // Materialization into DoseEvent preserves sourceKind, externalRefId, and userModified == false
        val event = caf.toDoseEvent()
        assertEquals(DoseSourceKind.FOOD_LOG_ESTIMATED, event.sourceKind)
        assertEquals("food:cocktail_42:caffeine", event.externalRefId)
        assertEquals(false, event.userModified)
        assertEquals(95.4, event.doseMg, 1e-6)
    }

    @Test
    fun nonBeverageFoodsCoffeeSubstitutesAndNitroBeersNeverEmitPhantomCaffeine() {
        val nonBeverages = listOf(
            "Coffee cake, yeast type",
            "Cake, coffeecake, cinnamon with crumb topping, commercially prepared",
            "Bread, Spanish coffee",
            "Coffee creamer",
            "Coffee creamer, liquid, flavored",
            "Cream, fluid, light (coffee cream or table cream)",
            "Oil, industrial, coconut (hydrogenated), used for whipped toppings and coffee whiteners",
            "Coffee substitute",
            "Beverages, coffee substitute, cereal grain beverage, prepared with water",
            "Kaffeeersatz (Getränk)",
            "Zichorienkaffee (Getränk)",
            "Kaffee-Ersatz",
            "Speiseeis Kaffee, in Waffeltüte",
            "Kaffeeeis",
            "Coffee Ice Cream",
            "Espresso Gelato",
            "Mocha Cookie",
            "Coffee Muffin",
            "Candies, dark chocolate coated coffee beans",
            "Pralinen gefüllt mit Kaffee",
            "Zartbitter-/Halbbitterschokolade, mit Mokka/Kaffee",
            "Espresso Syrup",
            "Coffee Sauce",
            "Coffee Yogurt",
            "Joghurt mind. 3,5 % Fett, mit Kaffeezubereitung, gesüßt",
            "Coffee Pudding",
            "Coffee Protein Bar",
            "Dark Chocolate",
            "Tea Tree Oil",
            "Turmeric Latte",
            "Guinness Nitro",
            "Nitro Stout",
            "Coffee Ale",
            "Espresso Lager",
            "Nitro Beer",
        )
        for ((idx, name) in nonBeverages.withIndex()) {
            val doses = CoreFoodPkExtractor.extract("nb_$idx", t0, name, grams = 250.0)
            assertTrue("Expected zero caffeine doses for non-beverage '$name', got $doses", doses.isEmpty())
        }

        // Nitro Stout with alcohol_g >= 1.0 emits ONLY measured ethanol, zero phantom caffeine
        val nitroStout = CoreFoodPkExtractor.extract(
            entryId = "beer_nitro_1",
            loggedAtEpochSec = t0,
            name = "Nitro Stout",
            grams = 473.0,
            alcoholGrams = 18.0,
        )
        assertEquals(1, nitroStout.size)
        assertEquals("ethanol", nitroStout.single().compoundId)
        assertEquals(DoseSourceKind.FOOD_LOG_MEASURED, nitroStout.single().sourceKind)
        assertEquals(18.0, nitroStout.single().quantity.amount, 1e-9)

        // True nitro coffee / nitro cold brew STILL extracts at cold-brew concentration (85 mg/100g)
        val nitroCoffee = CoreFoodPkExtractor.extract("nc_1", t0, "Nitro Coffee", grams = 200.0).single()
        assertEquals("caffeine", nitroCoffee.compoundId)
        assertEquals(170.0, nitroCoffee.quantity.amount, 1e-6)
    }

    @Test
    fun latteAndCaramelMacchiatoUseMilkDrinkConcentrationWhilePureEspressoMacchiatoStaysConcentrated() {
        // Shipped BLS Latte macchiato (250 g -> 80 mg, NOT 530 mg!)
        val blsLatteMacchiato = CoreFoodPkExtractor.extract(
            entryId = "bls_lm",
            loggedAtEpochSec = t0,
            name = "Latte macchiato (Getränk) mit Milch 3,5 % Fett",
            grams = 250.0,
        ).single()
        assertEquals(80.0, blsLatteMacchiato.quantity.amount, 1e-6)

        // Caramel Macchiato (350 g -> 112 mg, NOT clamped 600 mg!)
        val caramelMacchiato = CoreFoodPkExtractor.extract("cm_1", t0, "Caramel Macchiato", grams = 350.0).single()
        assertEquals(112.0, caramelMacchiato.quantity.amount, 1e-6)

        val vanillaMacchiato = CoreFoodPkExtractor.extract("vm_1", t0, "Vanilla Macchiato", grams = 300.0).single()
        assertEquals(96.0, vanillaMacchiato.quantity.amount, 1e-6)

        val icedMacchiato = CoreFoodPkExtractor.extract("im_1", t0, "Iced Macchiato", grams = 300.0).single()
        assertEquals(96.0, icedMacchiato.quantity.amount, 1e-6)

        // Fallback single-serving for Caramel Macchiato uses milk-drink fallback (75 mg)
        val caramelFallback = CoreFoodPkExtractor.extract("cm_fb", t0, "Caramel Macchiato", grams = null).single()
        assertEquals(75.0, caramelFallback.quantity.amount, 1e-6)

        // Pure espresso macchiato / USDA "Coffee, macchiato" stays at 212 mg/100g
        val espressoMacchiato = CoreFoodPkExtractor.extract("em_1", t0, "Espresso Macchiato", grams = 50.0).single()
        assertEquals(106.0, espressoMacchiato.quantity.amount, 1e-6)

        val usdaMacchiato = CoreFoodPkExtractor.extract("um_1", t0, "Coffee, macchiato", grams = 50.0).single()
        assertEquals(106.0, usdaMacchiato.quantity.amount, 1e-6)
    }

    @Test
    fun commaInvertedUsdaNamesAndBlsColaAndMateTeeExtractAccurately() {
        // USDA comma-inverted teas
        val greenTea = CoreFoodPkExtractor.extract("ut_g1", t0, "Tea, green", grams = 250.0).single()
        assertEquals(30.0, greenTea.quantity.amount, 1e-6)
        val usdaGreenLeaf = CoreFoodPkExtractor.extract("ut_g2", t0, "Tea, hot, leaf, green", grams = 250.0).single()
        assertEquals(30.0, usdaGreenLeaf.quantity.amount, 1e-6)
        val usdaGreenBottled = CoreFoodPkExtractor.extract("ut_g3", t0, "Tea, iced, bottled, green", grams = null).single()
        assertEquals(28.0, usdaGreenBottled.quantity.amount, 1e-6)

        val blackTea = CoreFoodPkExtractor.extract("ut_b1", t0, "Tea, black", grams = 250.0).single()
        assertEquals(50.0, blackTea.quantity.amount, 1e-6)
        val usdaBlackLeaf = CoreFoodPkExtractor.extract("ut_b2", t0, "Tea, hot, leaf, black", grams = 250.0).single()
        assertEquals(50.0, usdaBlackLeaf.quantity.amount, 1e-6)
        val usdaBlackBrewed = CoreFoodPkExtractor.extract("ut_b3", t0, "Tea, iced, brewed, black, unsweetened", grams = null).single()
        assertEquals(48.0, usdaBlackBrewed.quantity.amount, 1e-6)

        val usdaOolong = CoreFoodPkExtractor.extract("ut_o1", t0, "Tea, oolong", grams = 250.0).single()
        assertEquals(30.0, usdaOolong.quantity.amount, 1e-6)

        // Decaf comma-inverted USDA tea is still excluded
        assertTrue(CoreFoodPkExtractor.extract("ut_decaf", t0, "Tea, hot, leaf, black, decaffeinated", grams = 250.0).isEmpty())

        // USDA comma-inverted coffees
        val coffeeBrewed = CoreFoodPkExtractor.extract("uc_1", t0, "Coffee, brewed", grams = 250.0).single()
        assertEquals(100.0, coffeeBrewed.quantity.amount, 1e-6)
        val coffeeInstant = CoreFoodPkExtractor.extract("uc_2", t0, "Coffee, instant, reconstituted", grams = 250.0).single()
        assertEquals(100.0, coffeeInstant.quantity.amount, 1e-6)
        val coffeeEspresso = CoreFoodPkExtractor.extract("uc_3", t0, "Coffee, espresso", grams = 60.0).single()
        assertEquals(127.2, coffeeEspresso.quantity.amount, 1e-6)

        // BLS Colagetränk & Mate-Tee
        val blsCola = CoreFoodPkExtractor.extract("bls_cola", t0, "Colagetränk koffeinhaltig", grams = 330.0).single()
        assertEquals(33.0, blsCola.quantity.amount, 1e-6)
        assertTrue(CoreFoodPkExtractor.extract("bls_cola_cf", t0, "Colagetränk koffeinfrei", grams = 330.0).isEmpty())

        val blsMate = CoreFoodPkExtractor.extract("bls_mate", t0, "Mate-Tee (Getränk)", grams = 250.0).single()
        assertEquals(87.5, blsMate.quantity.amount, 1e-6)
    }
}
