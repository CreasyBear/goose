package com.noop.ui.goose


import com.noop.ui.displayName
import com.noop.ui.nutrition.extractNutritionDaySummary
import com.noop.ui.biohack.*
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.BiohackTrialStoreOps
import com.noop.biohack.BiomarkerBand
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.BiomarkerVault
import com.noop.biohack.ConfounderType
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.biohack.MealTimingClass
import com.noop.biohack.MealTimingSource
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.ProtocolState
import com.noop.core.CoreFood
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
    fun extractNutritionDaySummaryComputesMacrosChronologicalMealsAndLatestMealTimestamp() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 11, 20)
        val breakfastTs = day.atTime(8, 15).toEpochSecond(zone)
        val lunchTs = day.atTime(13, 0).toEpochSecond(zone)
        val dinnerTs = day.atTime(19, 30).toEpochSecond(zone)
        val dessertEntryTs = day.atTime(19, 45).toEpochSecond(zone)
        val bedtimeTs = day.atTime(23, 0).toEpochSecond(zone)

        val coreDay = CoreFood.Day(
            day = "2026-11-20",
            meals = listOf(
                CoreFood.Meal(
                    kind = "dinner",
                    start = dinnerTs,
                    entries = listOf(
                        CoreFood.Entry(
                            id = "e3", loggedAt = dinnerTs, day = "2026-11-20", meal = "dinner",
                            foodId = null, name = "Grilled Salmon", brand = null, grams = 220.0,
                            portionLabel = null, totals = mapOf("energy_kcal" to 480.0, "protein_g" to 46.0),
                            per100g = null, origin = "quick", healthId = null,
                        ),
                        CoreFood.Entry(
                            id = "e4", loggedAt = dessertEntryTs, day = "2026-11-20", meal = "dinner",
                            foodId = null, name = "Blueberries", brand = null, grams = 100.0,
                            portionLabel = null, totals = mapOf("energy_kcal" to 60.0, "protein_g" to 1.0),
                            per100g = null, origin = "quick", healthId = null,
                        ),
                    ),
                    totals = mapOf("energy_kcal" to 540.0, "protein_g" to 47.0),
                ),
                CoreFood.Meal(
                    kind = "breakfast",
                    start = breakfastTs,
                    entries = listOf(
                        CoreFood.Entry(
                            id = "e1", loggedAt = breakfastTs, day = "2026-11-20", meal = "breakfast",
                            foodId = null, name = "Oats", brand = null, grams = 80.0,
                            portionLabel = null, totals = mapOf("energy_kcal" to 310.0, "protein_g" to 11.0),
                            per100g = null, origin = "quick", healthId = null,
                        ),
                    ),
                    totals = mapOf("energy_kcal" to 310.0, "protein_g" to 11.0),
                ),
                CoreFood.Meal(
                    kind = "lunch",
                    start = lunchTs,
                    entries = listOf(
                        CoreFood.Entry(
                            id = "e2", loggedAt = lunchTs, day = "2026-11-20", meal = "lunch",
                            foodId = null, name = "Chicken Bowl", brand = null, grams = 350.0,
                            portionLabel = null, totals = mapOf("energy_kcal" to 620.0, "protein_g" to 52.0),
                            per100g = null, origin = "quick", healthId = null,
                        ),
                    ),
                    totals = mapOf("energy_kcal" to 620.0, "protein_g" to 52.0),
                ),
            ),
            totals = mapOf("energy_kcal" to 1470.0, "protein_g" to 110.0, "carbs_g" to 145.0, "fat_g" to 48.0),
            otherKcal = null,
            otherSource = null,
        )

        val summary = extractNutritionDaySummary(coreDay, "2026-11-20", zone)
        assertTrue(summary.hasLoggedMeals)
        assertEquals(1470.0, summary.totalKcal, 1e-6)
        assertEquals(110.0, summary.proteinG, 1e-6)
        assertEquals(145.0, summary.carbsG, 1e-6)
        assertEquals(48.0, summary.fatG, 1e-6)
        assertEquals(listOf("BREAKFAST", "LUNCH", "DINNER"), summary.meals.map { it.label })
        assertEquals("8:15\u00A0AM", summary.meals[0].timeLabel)
        assertEquals("7:45\u00A0PM", summary.meals[2].timeLabel)
        assertEquals(dessertEntryTs, summary.latestMealEpochSec)

        val resolved = Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = summary.latestMealEpochSec,
            manualOverrideEpochSec = null,
            bedtimeEpochSec = bedtimeTs,
        )
        assertNotNull(resolved)
        assertEquals(MealTimingSource.FOOD_LOG, resolved!!.source)
        assertEquals(MealTimingClass.OPTIMAL_FASTED, resolved.assessment.classification)
        assertEquals(3.25, resolved.assessment.lastMealToBedtimeHours, 0.01)
    }

    @Test
    fun extractNutritionDaySummaryHandlesEmptyAndNullDaysCleanly() {
        val empty = extractNutritionDaySummary(null, "2026-11-20", ZoneOffset.UTC)
        assertFalse(empty.hasLoggedMeals)
        assertNull(empty.latestMealEpochSec)
        assertEquals("2026-11-20", empty.dayKey)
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
        BiohackStoreProvider.seedSyntheticDemoIfEmpty(store, LocalDate.of(2026, 11, 20))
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
    fun applyQuickMealLogToMetabolicPreservesManualOverrideBedtimeAndNeverRewindsCoreOff() {
        // M4 regression
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 11, 20)
        val breakfast0800 = day.atTime(8, 0).toEpochSecond(zone)
        val dinner1900 = day.atTime(19, 0).toEpochSecond(zone)
        val late2100 = day.atTime(21, 0).toEpochSecond(zone)
        val late2130 = day.atTime(21, 30).toEpochSecond(zone)
        val customBed2215 = day.atTime(22, 15).toEpochSecond(zone)
        val defaultBed2300 = day.atTime(23, 0).toEpochSecond(zone)

        // 1. Core-on: logging breakfast at 08:00 does NOT clobber later 21:00 manual override or 22:15 bedtime
        val withManualLate = MetabolicDayLog(
            date = "2026-11-20",
            lastMealEpochSec = late2100,
            bedtimeEpochSec = customBed2215,
        )
        val afterBreakfastCoreOn = applyQuickMealLogToMetabolic(
            log = withManualLate,
            mealEpochSec = breakfast0800,
            persistedInCoreFood = true,
            fallbackBedtimeSec = defaultBed2300,
        )
        assertEquals(late2100, afterBreakfastCoreOn.lastMealEpochSec)
        assertEquals(customBed2215, afterBreakfastCoreOn.bedtimeEpochSec)
        assertTrue(ConfounderType.LATE_MEAL in afterBreakfastCoreOn.confounders)

        // 2. Core-on: logging a LATER dinner at 21:30 clears earlier 19:00 manual override so Food Log drives timing
        val withEarlierManual = MetabolicDayLog(
            date = "2026-11-20",
            lastMealEpochSec = dinner1900,
            bedtimeEpochSec = customBed2215,
        )
        val afterLateDinnerCoreOn = applyQuickMealLogToMetabolic(
            log = withEarlierManual,
            mealEpochSec = late2130,
            persistedInCoreFood = true,
            fallbackBedtimeSec = defaultBed2300,
        )
        assertNull(afterLateDinnerCoreOn.lastMealEpochSec)
        assertEquals(customBed2215, afterLateDinnerCoreOn.bedtimeEpochSec)
        assertTrue(ConfounderType.LATE_MEAL in afterLateDinnerCoreOn.confounders)

        // 3. Core-off: logging 08:00 breakfast after 21:30 dinner NEVER rewinds lastMealEpochSec backwards
        val coreOffAfterDinner = MetabolicDayLog(
            date = "2026-11-20",
            lastMealEpochSec = late2130,
            bedtimeEpochSec = customBed2215,
        )
        val coreOffAfterBreakfast = applyQuickMealLogToMetabolic(
            log = coreOffAfterDinner,
            mealEpochSec = breakfast0800,
            persistedInCoreFood = false,
            fallbackBedtimeSec = defaultBed2300,
        )
        assertEquals(late2130, coreOffAfterBreakfast.lastMealEpochSec)
        assertEquals(customBed2215, coreOffAfterBreakfast.bedtimeEpochSec)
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
