package com.noop.food

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FoodVoiceParserTest {

    @Test
    fun parsesGramQuantityPrefixIntoSearchIntent() {
        val intent = FoodVoiceParser.parse("200g grilled chicken")
        assertEquals(FoodVoiceIntent.SearchIntent(query = "grilled chicken", grams = 200.0), intent)
    }

    @Test
    fun parsesScoopsIntoStandardThirtyGramServings() {
        val intent = FoodVoiceParser.parse("2 scoops whey")
        assertEquals(FoodVoiceIntent.SearchIntent(query = "whey", grams = 60.0), intent)
    }

    @Test
    fun parsesSpokenWordNumbersAndConnectors() {
        val intent = FoodVoiceParser.parse("Log two tablespoons of peanut butter")
        assertEquals(FoodVoiceIntent.SearchIntent(query = "peanut butter", grams = 30.0), intent)
    }

    @Test
    fun parsesTrailingQuantityAndImperialUnits() {
        val intent = FoodVoiceParser.parse("grilled salmon 6 oz")
        assertTrue(intent is FoodVoiceIntent.SearchIntent)
        val search = intent as FoodVoiceIntent.SearchIntent
        assertEquals("grilled salmon", search.query)
        assertEquals(170.1, search.grams!!, 0.01)
    }

    @Test
    fun parsesQuickMacroIntentWithKcalAndProtein() {
        val intent = FoodVoiceParser.parse("chicken bowl 550 kcal 45 protein")
        assertEquals(
            FoodVoiceIntent.QuickMacroIntent(
                name = "chicken bowl",
                kcal = 550.0,
                proteinG = 45.0,
                carbsG = null,
                fatG = null,
            ),
            intent,
        )
    }

    @Test
    fun parsesFullMacroLineWithAllThreeMacros() {
        val intent = FoodVoiceParser.parse("I ate post workout shake 420 calories 40g protein 38g carbs 8g fat")
        assertEquals(
            FoodVoiceIntent.QuickMacroIntent(
                name = "post workout shake",
                kcal = 420.0,
                proteinG = 40.0,
                carbsG = 38.0,
                fatG = 8.0,
            ),
            intent,
        )
    }

    @Test
    fun parsesCompactMacroLettersAndDefaultQuickMealName() {
        val intent = FoodVoiceParser.parse("350 kcal 30p 25c 10f")
        assertEquals(
            FoodVoiceIntent.QuickMacroIntent(
                name = "Quick meal",
                kcal = 350.0,
                proteinG = 30.0,
                carbsG = 25.0,
                fatG = 10.0,
            ),
            intent,
        )
    }

    @Test
    fun parsesPlainFoodSearchWithoutQuantity() {
        val intent = FoodVoiceParser.parse("wholemeal sourdough bread")
        assertEquals(FoodVoiceIntent.SearchIntent(query = "wholemeal sourdough bread", grams = null), intent)
    }

    @Test
    fun returnsNullForBlankInput() {
        assertNull(FoodVoiceParser.parse(""))
        assertNull(FoodVoiceParser.parse("   "))
    }
}
