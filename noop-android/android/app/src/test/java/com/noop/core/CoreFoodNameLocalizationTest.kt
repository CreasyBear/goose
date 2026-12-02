package com.noop.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class CoreFoodNameLocalizationTest {

    private fun sampleBlsJson(name: String = "Vollkornbrot", nameEn: String? = "Wholemeal bread"): JSONObject =
        JSONObject()
            .put("id", "bls:B101000")
            .put("source", "bls")
            .put("name", name)
            .apply { if (nameEn != null) put("nameEn", nameEn) }
            .put("per100g", JSONObject().put("energy_kcal", 213.0).put("protein_g", 7.4))

    @Test
    fun prefersNameEnForEnglishAndNonGermanLocales() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            val enItem = CoreFood.item(sampleBlsJson())
            assertEquals("Wholemeal bread", enItem.name)
            assertEquals("Wholemeal bread", enItem.nameEn)
            assertEquals("Wholemeal bread", enItem.json.optString("name"))

            Locale.setDefault(Locale.FRENCH)
            val frItem = CoreFood.item(sampleBlsJson())
            assertEquals("Wholemeal bread", frItem.name)
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun keepsGermanNameForGermanLocale() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val deItem = CoreFood.item(sampleBlsJson())
            assertEquals("Vollkornbrot", deItem.name)
            assertEquals("Wholemeal bread", deItem.nameEn)
            assertEquals("Vollkornbrot", deItem.json.optString("name"))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun fallsBackToNameWhenNameEnIsMissingOrBlank() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            val missingEn = CoreFood.item(sampleBlsJson(name = "Hausgemachter Shake", nameEn = null))
            assertEquals("Hausgemachter Shake", missingEn.name)
            assertNull(missingEn.nameEn)

            val blankEn = CoreFood.item(sampleBlsJson(name = "Dinkelbrot", nameEn = "   "))
            assertEquals("Dinkelbrot", blankEn.name)
            assertNull(blankEn.nameEn)
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun coreShadowHostResolvesFoodLanguageWithEnglishFallback() {
        assertEquals("en", CoreShadowHost.resolveFoodLanguageCode(null, Locale.US))
        assertEquals("en", CoreShadowHost.resolveFoodLanguageCode(null, Locale("en", "AU")))
        assertEquals("en", CoreShadowHost.resolveFoodLanguageCode(null, Locale.FRENCH))
        assertEquals("en", CoreShadowHost.resolveFoodLanguageCode("en-GB", Locale.GERMANY))
        assertEquals("de", CoreShadowHost.resolveFoodLanguageCode(null, Locale.GERMANY))
        assertEquals("de", CoreShadowHost.resolveFoodLanguageCode("de-AT", Locale.US))
    }

    @Test
    fun parseSearchResultDecodesItemsAndComboParts() {
        val eggItem = JSONObject()
            .put("id", "en:scrambled-eggs")
            .put("source", "usda")
            .put("name", "Scrambled eggs")
            .put("nameEn", "Scrambled eggs")
            .put("servingG", 120.0)
            .put("servingLabel", "2 large eggs")
            .put("per100g", JSONObject().put("energy_kcal", 149.0).put("protein_g", 10.0))
        val toastItem = JSONObject()
            .put("id", "en:sourdough-toast")
            .put("source", "usda")
            .put("name", "Sourdough toast")
            .put("nameEn", "Sourdough toast")
            .put("servingG", 45.0)
            .put("servingLabel", "1 slice toasted (45 g)")
            .put("per100g", JSONObject().put("energy_kcal", 274.0).put("protein_g", 10.8))
        val dishItem = JSONObject()
            .put("id", "en:eggs-on-toast")
            .put("source", "usda")
            .put("name", "Eggs on toast")
            .put("nameEn", "Eggs on toast")
            .put("servingG", 185.0)
            .put("servingLabel", "2 eggs on 2 slices toast")
            .put("per100g", JSONObject().put("energy_kcal", 205.0).put("protein_g", 11.4))

        val payload = JSONObject()
            .put("items", JSONArray().put(dishItem))
            .put(
                "combo",
                JSONObject()
                    .put("label", "Scrambled eggs + Sourdough toast")
                    .put(
                        "parts",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("query", "eggs")
                                    .put("item", eggItem)
                                    .put("suggestedGrams", 120.0)
                                    .put("portionLabel", "2 large eggs"),
                            )
                            .put(
                                JSONObject()
                                    .put("query", "toast")
                                    .put("item", toastItem)
                                    .put("suggestedGrams", 90.0)
                                    .put("portionLabel", "2 slices"),
                            ),
                    ),
            )

        val result = CoreFood.parseSearchResult(payload, language = "en")
        assertEquals(1, result.items.size)
        assertEquals("Eggs on toast", result.items.first().name)
        assertEquals("usda", result.items.first().source)
        val combo = result.combo
        assertNotNull(combo)
        assertEquals("Scrambled eggs + Sourdough toast", combo!!.label)
        assertEquals(2, combo.parts.size)
        assertEquals(120.0, combo.parts[0].suggestedGrams, 1e-6)
        assertEquals("2 slices", combo.parts[1].portionLabel)
    }
}
