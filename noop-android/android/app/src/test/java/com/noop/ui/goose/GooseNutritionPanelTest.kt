package com.noop.ui.goose


import com.noop.biohack.BiohackTrialStoreOps
import com.noop.biohack.BiomarkerBand
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.BiomarkerVault
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.biohack.MealTimingClass
import com.noop.biohack.MealTimingSource
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.ProtocolState
import com.noop.biohack.seedSyntheticBiohackDemo
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.data.ToolsAndMoreStore.extractPromotableJournalFindings
import com.noop.data.ToolsAndMoreStore.formatActiveProtocolHeadline
import com.noop.data.ToolsAndMoreStore.mergeVoiceDictationNote
import com.noop.readmodel.FoodDayRequest
import com.noop.readmodel.FoodDayState
import com.noop.ui.biohack.buildUnitSafeBloodworkSummary
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class GooseNutritionPanelTest {

    @Test
    fun extractNutritionDaySummaryComputesMacrosChronologicalMealsAndLatestMealTimestamp() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 11, 20)
        val breakfastTs = day.atTime(8, 15).toEpochSecond(zone)
        val lunchTs = day.atTime(13, 0).toEpochSecond(zone)
        val dinnerTs = day.atTime(19, 30).toEpochSecond(zone)
        val dessertEntryTs = day.atTime(19, 45).toEpochSecond(zone)
        val bedtimeTs = day.atTime(23, 0).toEpochSecond(zone)

        val dayJson = JSONObject()
            .put("day", "2026-11-20")
            .put(
                "totals",
                JSONObject()
                    .put("energy_kcal", 1470.0)
                    .put("protein_g", 110.0)
                    .put("carbs_g", 145.0)
                    .put("fat_g", 48.0),
            )
            .put(
                "meals",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("kind", "dinner")
                            .put("start", dinnerTs)
                            .put("totals", JSONObject().put("energy_kcal", 540.0).put("protein_g", 47.0))
                            .put(
                                "entries",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("id", "e3")
                                            .put("loggedAt", dinnerTs)
                                            .put("day", "2026-11-20")
                                            .put("meal", "dinner")
                                            .put("name", "Grilled Salmon")
                                            .put("grams", 220.0)
                                            .put("origin", "quick")
                                            .put("totals", JSONObject().put("energy_kcal", 480.0).put("protein_g", 46.0)),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "e4")
                                            .put("loggedAt", dessertEntryTs)
                                            .put("day", "2026-11-20")
                                            .put("meal", "dinner")
                                            .put("name", "Blueberries")
                                            .put("grams", 100.0)
                                            .put("origin", "quick")
                                            .put("totals", JSONObject().put("energy_kcal", 60.0).put("protein_g", 1.0)),
                                    ),
                            ),
                    )
                    .put(
                        JSONObject()
                            .put("kind", "breakfast")
                            .put("start", breakfastTs)
                            .put("totals", JSONObject().put("energy_kcal", 310.0).put("protein_g", 11.0))
                            .put(
                                "entries",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "e1")
                                        .put("loggedAt", breakfastTs)
                                        .put("day", "2026-11-20")
                                        .put("meal", "breakfast")
                                        .put("name", "Oats")
                                        .put("grams", 80.0)
                                        .put("origin", "quick")
                                        .put("totals", JSONObject().put("energy_kcal", 310.0).put("protein_g", 11.0)),
                                ),
                            ),
                    )
                    .put(
                        JSONObject()
                            .put("kind", "lunch")
                            .put("start", lunchTs)
                            .put("totals", JSONObject().put("energy_kcal", 620.0).put("protein_g", 52.0))
                            .put(
                                "entries",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "e2")
                                        .put("loggedAt", lunchTs)
                                        .put("day", "2026-11-20")
                                        .put("meal", "lunch")
                                        .put("name", "Chicken Bowl")
                                        .put("grams", 350.0)
                                        .put("origin", "quick")
                                        .put("totals", JSONObject().put("energy_kcal", 620.0).put("protein_g", 52.0)),
                                ),
                            ),
                    ),
            )

        FoodAdapter.resetForTest()
        try {
            FoodAdapter.runtimeAvailable = { true }
            FoodAdapter.runtimeCall = { op, _ ->
                if (op == "food.day") dayJson.toString() else null
            }
            val res = FoodAdapter.foodDay(
                FoodDayRequest(
                    generation = 1L,
                    sessionId = "live",
                    sourceRevision = 1L,
                    nowSec = bedtimeTs,
                    dayISO = "2026-11-20",
                    zoneID = "UTC",
                    fromSec = day.atStartOfDay().toEpochSecond(zone),
                    throughSec = day.plusDays(1).atStartOfDay().toEpochSecond(zone),
                ),
            )
            assertTrue(res is Result.Ok)
            val proj = (res as Result.Ok).value
            val state = FoodDayState(
                generation = proj.generation,
                sourceRevision = proj.sourceRevision,
                dayISO = proj.dayISO,
                zoneID = proj.zoneID,
                source = proj.source,
                missingReasons = proj.missingReasons,
                mealIds = proj.mealIds,
                energyKcal = proj.energyKcal,
                proteinG = proj.proteinG,
                goalKcal = proj.goalKcal,
                mealTimesSec = proj.mealTimesSec,
                fedState = proj.fedState,
                traceEpochSec = proj.traceEpochSec,
                eatenKcal = proj.eatenKcal,
                burnedKcal = proj.burnedKcal,
                complete = proj.complete,
                undoTokens = proj.undoTokens,
                meals = proj.meals,
            )

            assertEquals(3, proj.mealIds.size)
            assertEquals(3, proj.meals.size)
            assertEquals(1470.0, requireNotNull(proj.energyKcal), 1e-6)
            assertEquals(110.0, requireNotNull(proj.proteinG), 1e-6)
            assertEquals(
                listOf("Oats", "Chicken Bowl", "Grilled Salmon, Blueberries"),
                state.meals.map { it.title },
            )
            assertEquals(listOf("breakfast", "lunch", "dinner"), state.meals.map { it.slot })
            assertEquals(listOf(310.0, 620.0, 540.0), state.meals.map { it.kcal })
            assertEquals("20:45", com.noop.ui.formatEpochHm(day.atTime(20, 45).toEpochSecond(zone), "UTC"))
            assertEquals("08:15", com.noop.ui.formatEpochHm(state.meals[0].epochSec, "UTC"))
            assertEquals("19:45", com.noop.ui.formatEpochHm(state.meals[2].epochSec, "UTC"))
            assertEquals(dessertEntryTs, state.latestMealEpochSec)

            val resolved = Pharmacokinetics.resolveMealTiming(
                foodLogLastMealEpochSec = state.latestMealEpochSec,
                manualOverrideEpochSec = null,
                bedtimeEpochSec = bedtimeTs,
            )
            assertNotNull(resolved)
            assertEquals(MealTimingSource.FOOD_LOG, resolved!!.source)
            assertEquals(MealTimingClass.OPTIMAL_FASTED, resolved.assessment.classification)
            assertEquals(3.25, resolved.assessment.lastMealToBedtimeHours, 0.01)
        } finally {
            FoodAdapter.resetForTest()
        }
    }

    @Test
    fun extractNutritionDaySummaryHandlesEmptyAndNullDaysCleanly() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 11, 20)
        FoodAdapter.resetForTest()
        try {
            FoodAdapter.runtimeAvailable = { true }
            FoodAdapter.runtimeCall = { op, _ ->
                if (op == "food.day") """{"day":"2026-11-20","meals":[],"totals":{}}""" else null
            }
            val res = FoodAdapter.foodDay(
                FoodDayRequest(
                    generation = 1L,
                    sessionId = "live",
                    sourceRevision = 1L,
                    nowSec = day.atTime(12, 0).toEpochSecond(zone),
                    dayISO = "2026-11-20",
                    zoneID = "UTC",
                    fromSec = day.atStartOfDay().toEpochSecond(zone),
                    throughSec = day.plusDays(1).atStartOfDay().toEpochSecond(zone),
                ),
            )
            val proj = (res as Result.Ok).value
            val emptyState = FoodDayState(
                generation = proj.generation,
                sourceRevision = proj.sourceRevision,
                dayISO = proj.dayISO,
                zoneID = proj.zoneID,
                source = proj.source,
                missingReasons = proj.missingReasons,
                mealIds = proj.mealIds,
                energyKcal = proj.energyKcal,
                proteinG = proj.proteinG,
                goalKcal = proj.goalKcal,
                mealTimesSec = proj.mealTimesSec,
                fedState = proj.fedState,
                traceEpochSec = proj.traceEpochSec,
                eatenKcal = proj.eatenKcal,
                burnedKcal = proj.burnedKcal,
                complete = proj.complete,
                undoTokens = proj.undoTokens,
            )
            assertTrue("no_meals" in emptyState.missingReasons)
            assertTrue(emptyState.mealIds.isEmpty())
            assertTrue(proj.meals.isEmpty())
            assertNull(emptyState.energyKcal)
            assertNull(emptyState.latestMealEpochSec)
            assertEquals("2026-11-20", emptyState.dayISO)
        } finally {
            FoodAdapter.resetForTest()
        }
    }

    @Test
    fun extractPromotableJournalFindingsFiltersBuildingTotalSleepAndUnsupportedOutcomes() {
        val rankedHrv = JournalImpactRow(
            canonical = "magnesium", displayName = "Magnesium", outcome = "HRV (ms)",
            nYes = 14, nNo = 15, lagDays = 1, effectDelta = 4.2, ciLow = 1.1, ciHigh = 7.3,
            excludesZero = true, fdrSignificant = true, feverDaysExcluded = 0,
            status = JournalImpactStatus.Ranked,
        )
        val building = rankedHrv.copy(
            canonical = "sauna", displayName = "Sauna", effectDelta = null,
            status = JournalImpactStatus.Building(6, 12),
        )
        // M3 regression: total "Sleep (min)" must be excluded from promotable candidates
        val totalSleep = rankedHrv.copy(
            canonical = "reading", displayName = "Reading", outcome = "Sleep (min)",
        )
        val unknownOutcome = rankedHrv.copy(
            canonical = "stretch", displayName = "Stretch", outcome = "Custom Signal",
        )
        val rankedRhr = rankedHrv.copy(
            canonical = "alcohol", displayName = "Alcohol", outcome = "Resting HR",
            effectDelta = 3.1, fdrSignificant = false,
        )

        val promotable = extractPromotableJournalFindings(
            listOf(rankedHrv, building, totalSleep, unknownOutcome, rankedRhr),
            limit = 3,
        )
        assertEquals(listOf("magnesium", "alcohol"), promotable.map { it.canonical })
    }

    @Test
    fun mergeVoiceDictationNoteAppendsCleanlyWithoutClobberingTypedText() {
        assertEquals("Took Mg 144mg", mergeVoiceDictationNote("", "  Took Mg 144mg  "))
        assertEquals("Late dinner. Took Mg 144mg", mergeVoiceDictationNote("Late dinner.", "Took Mg 144mg"))
        assertEquals("Late dinner.", mergeVoiceDictationNote("Late dinner.", "   "))
    }

    @Test
    fun trialActivationSupersedesPriorActiveTrialAndNeverCollidesIds() {
        // H2 regression: repeated promotions from seeded demo (T-104 active, E-101..E-103) must
        // mint strictly monotonic T-105 -> T-106, close every prior active trial, and never overwrite T-105.
        val store = InMemoryBiohackStore()
        seedSyntheticBiohackDemo(store, LocalDate.of(2026, 11, 20))
        assertEquals("T-104", store.activeTrial()?.protocol?.trialId)

        val finding1 = JournalImpactRow(
            canonical = "magnesium", displayName = "Magnesium", outcome = "HRV (ms)",
            nYes = 15, nNo = 15, lagDays = 1, effectDelta = 4.8, ciLow = 1.5, ciHigh = 8.1,
            excludesZero = true, fdrSignificant = true, feverDaysExcluded = 0,
            status = JournalImpactStatus.Ranked,
        )
        val finding2 = finding1.copy(
            canonical = "alcohol_cutoff", displayName = "Zero Alcohol", outcome = "Resting HR",
            effectDelta = -2.4, ciLow = -4.1, ciHigh = -0.8,
        )

        val t105 = BiohackTrialStoreOps.activateNewTrial(store, 1_760_100_000L) { tid, hid ->
            Nof1ProtocolEngine.promoteFromJournalImpact(finding1, tid, hid, 1_760_100_000L)
        }
        assertEquals("T-105", t105.protocol.trialId)
        assertEquals("T-105", store.activeTrial()?.protocol?.trialId)
        assertEquals(1, store.listTrials().count { it.state.isActiveTrial })
        assertEquals(ProtocolState.INCONCLUSIVE, store.listTrials().first { it.protocol.trialId == "T-104" }.state)

        // Behavioral promotion headline omits artificial "1 mg"
        assertEquals("Magnesium", formatActiveProtocolHeadline(t105.protocol))

        val t106 = BiohackTrialStoreOps.activateNewTrial(store, 1_760_200_000L) { tid, hid ->
            Nof1ProtocolEngine.promoteFromJournalImpact(finding2, tid, hid, 1_760_200_000L)
        }
        assertEquals("T-106", t106.protocol.trialId)
        assertEquals("T-106", store.activeTrial()?.protocol?.trialId)
        assertEquals(1, store.listTrials().count { it.state.isActiveTrial })
        // T-105 frozen protocol must still exist untouched as INCONCLUSIVE (never overwritten!)
        val archivedT105 = store.listTrials().first { it.protocol.trialId == "T-105" }
        assertEquals("Magnesium", archivedT105.protocol.compound)
        assertEquals(ProtocolState.INCONCLUSIVE, archivedT105.state)
    }

    @Test
    fun sameDayDistinctUnitReadingsKeepUnitSafeBadgeAndDeltaInSummary() {
        // M2 UI regression: same-day ng/mL (Vault) + nmol/L (Lab Book) must NOT set priorUnitMismatch
        val panels = BiomarkerVault.mergePanelsUnitSafe(
            primaryPanels = listOf(
                BiomarkerPanel(
                    panelId = "p1",
                    date = "2026-05-12",
                    labName = "Biohack Lab",
                    readings = listOf(BiomarkerReading("vitamin_d", "Vitamin D", 38.0, "ng/mL", "2026-05-12", "Biohack Lab")),
                ),
                BiomarkerPanel(
                    panelId = "p2",
                    date = "2026-10-20",
                    labName = "Biohack Lab",
                    readings = listOf(BiomarkerReading("vitamin_d", "Vitamin D", 64.0, "ng/mL", "2026-10-20", "Biohack Lab")),
                ),
            ),
            secondaryPanels = listOf(
                BiomarkerPanel(
                    panelId = "c2",
                    date = "2026-10-20",
                    labName = "Lab Book CSV",
                    readings = listOf(BiomarkerReading("vitamin_d", "Vitamin D", 160.0, "nmol/L", "2026-10-20", "Lab Book CSV")),
                ),
            ),
        )
        val deltas = BiomarkerVault.computeLongitudinalDeltas(panels)
        val summary = buildUnitSafeBloodworkSummary(deltas, panels)
        val row = summary.rows.single()
        assertEquals(1, summary.optimalCount)
        assertEquals(0, summary.outCount)
        assertTrue(row.unitSafe)
        assertFalse(row.priorUnitMismatch)
        assertEquals(BiomarkerBand.OPTIMAL, row.verifiedBand)
        assertEquals("ng/mL", row.displayUnit)
        assertEquals("+26 ng/mL vs 05-12", row.deltaLine)
    }
}
