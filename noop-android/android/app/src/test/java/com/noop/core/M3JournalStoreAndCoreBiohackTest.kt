package com.noop.core

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.noop.biohack.BiohackStoreProvider
import com.noop.data.JournalStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class M3JournalStoreAndCoreBiohackTest {

    @After
    fun clearSeam() {
        CoreBiohack.callSeam = null
    }

    @Test
    fun defaultDbPathTargetsBiohackDatabaseFile() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val path = CoreBiohack.defaultDbPath(ctx)
        assertTrue(path.endsWith("/${BiohackStoreProvider.DEFAULT_DB_NAME}"))
    }

    @Test
    fun coreBiohackDispatchesOffMainAndDecodesSnapshot24h() = runBlocking {
        var sawOp: String? = null
        var ranOffMain = false
        CoreBiohack.callSeam = { op, _ ->
            sawOp = op
            ranOffMain = Looper.myLooper() != Looper.getMainLooper()
            JSONObject()
                .put("riverStartEpochSec", 1_700_000_000L)
                .put("riverEndEpochSec", 1_700_086_400L)
                .put("sampleCount", 2)
                .put("nowEpochSec", 1_700_020_000L)
                .put("onBoardMassTotalMg", 42.5)
                .put("rivers", JSONArray())
                .put(
                    "onBoard",
                    JSONArray().put(
                        JSONObject()
                            .put("compoundId", "caffeine")
                            .put("displayUnitLabel", "mg")
                            .put("activeNowCanonical", 20.0)
                            .put("clearBelowEpochSec", 1_700_031_600L)
                            .put("halfLifeHours", 5.5)
                            .put("fractionRemainingInOneHour", 0.8815892),
                    ),
                )
                .put("forecasts", JSONArray())
                .put("overlaps", JSONArray())
                .put("dueCheckIns", JSONArray())
                .toString()
        }

        val resp = CoreBiohack.snapshot24h(CoreBiohack.Snapshot24hArgs(nowEpochSec = 1_700_020_000L))
        assertEquals(CoreBiohack.SNAPSHOT_24H, sawOp)
        assertTrue("Expected CoreBiohack.snapshot24h to execute off main thread", ranOffMain)
        assertEquals(42.5, resp.onBoardMassTotalMg, 1e-6)
        assertEquals(2, resp.sampleCount)
        assertNotNull(resp.toCoreSubstancesSnapshot())
        // The deck's three keys beyond the id and the level, through the op's own decoder: a misspelt one would read
        // as null here and as a zero, a missing unit and a resampled hour fraction on the Doses deck.
        val onBoard = resp.toCoreSubstancesSnapshot().onBoard.single()
        assertEquals("mg", onBoard.displayUnitLabel)
        assertEquals(5.5, onBoard.halfLifeHours!!, 0.0)
        assertEquals(0.8815892, onBoard.fractionRemainingInOneHour!!, 1e-9)
        assertEquals(1_700_031_600L, onBoard.clearBelowEpochSec)
    }

    @Test
    fun sampleExtraNutrientsPreserveAlcoholAndFiberAcrossCopiesAndPruneOldGenerations() {
        val oldGen = 1L
        val activeGen = 2L
        JournalStore.recordSampleExtraNutrients(oldGen, "e-old", alcoholG = 14.0, fiberG = null)
        JournalStore.recordSampleExtraNutrients(activeGen, "e-copied", alcoholG = 19.5, fiberG = 6.0)

        val baseDay = CoreFood.Day(
            day = "2026-12-08",
            meals = listOf(
                CoreFood.Meal(
                    kind = "dinner",
                    start = 1_765_220_000L,
                    entries = listOf(
                        CoreFood.Entry(
                            id = "e-copied",
                            loggedAt = 1_765_220_000L,
                            day = "2026-12-08",
                            meal = "dinner",
                            foodId = "wine",
                            name = "Pinot Noir",
                            brand = null,
                            grams = 150.0,
                            portionLabel = null,
                            totals = mapOf("energy_kcal" to 125.0, "protein_g" to 0.1, "carbs_g" to 3.8, "fat_g" to 0.0),
                            per100g = null,
                            origin = "copy",
                            healthId = null,
                        ),
                    ),
                    totals = mapOf("energy_kcal" to 125.0),
                ),
            ),
            totals = mapOf("energy_kcal" to 125.0),
            otherKcal = null,
            otherSource = null,
        )

        val enriched = JournalStore.applySampleNutrientExtras(activeGen, baseDay)!!
        val copiedEntry = enriched.meals.single().entries.single()
        assertEquals(19.5, copiedEntry.totals.getValue("alcohol_g"), 1e-6)
        assertEquals(6.0, copiedEntry.totals.getValue("fiber_g"), 1e-6)
        assertEquals(19.5, enriched.totals.getValue("alcohol_g"), 1e-6)

        // Prior generation entries were pruned on active generation write.
        val staleCheck = JournalStore.applySampleNutrientExtras(oldGen, baseDay)!!
        assertFalse(staleCheck.meals.single().entries.single().totals.containsKey("alcohol_g"))
    }
}
