package com.noop.ui.goose


import com.noop.ui.today.FoodPortionPresetResolver
import com.noop.ui.today.FrequentFoodRanker
import com.noop.ui.today.LiveDosePreviewMath
import com.noop.ui.today.LivePlateTargetMath
import com.noop.ui.today.MacroLockState
import com.noop.ui.today.PkLastDoseMemoryResolver
import com.noop.ui.today.PkStackBundleResolver
import com.noop.ui.today.applyCaptureTimestampEdit
import com.noop.ui.today.captureWindowSec
import com.noop.ui.today.parseCaptureHmOrNull
import com.noop.ui.today.resolveDefaultCaptureEpochSec
import com.noop.ui.today.resolveEffectiveCaptureEpochSec
import com.noop.ui.today.resolveStepperPreviewQuantity
import com.noop.ui.today.stepCaptureEpochSec
import com.noop.ui.trends.ioDispatcher
import com.noop.ui.biohack.*
import com.noop.ui.nutrition.*

import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.StackCompound
import com.noop.biohack.isFoodDerived
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import com.noop.core.CoreFood
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class GooseCaptureOverhaulTest {

    private class FakeCaptureFoodBackend : RecoverableIntakeFoodBackend {
        private val originals = mutableMapOf<String, CoreFood.Entry>()
        override fun snapshotEntries(ids: List<String>): String = org.json.JSONArray().apply {
            for (id in ids) entriesById[id]?.let {
                originals[id] = it
                put(JSONObject().put("id", id))
            }
        }.toString()
        var loseRestoreAcknowledgement = false
        override fun restoreEntries(snapshot: String): List<CoreFood.Entry> {
            val rows = org.json.JSONArray(snapshot)
            return (0 until rows.length()).map { i ->
                val id = rows.getJSONObject(i).getString("id")
                originals.getValue(id).also { entriesById[id] = it }
            }.also {
                if (loseRestoreAcknowledgement) {
                    loseRestoreAcknowledgement = false
                    error("Restore committed before acknowledgement")
                }
            }
        }
        val entriesById = LinkedHashMap<String, CoreFood.Entry>()
        private var nextId = 1

        override fun logCart(
            lines: List<CoreFood.CartLine>,
            atEpochSec: Long,
            mealSlot: String?,
            origin: String,
        ): List<CoreFood.Entry> {
            val day = Instant.ofEpochSecond(atEpochSec).atZone(ZoneOffset.UTC).toLocalDate().toString()
            return lines.map { line ->
                val id = "food_cart_${nextId++}"
                val entry = CoreFood.Entry(
                    id = id,
                    loggedAt = atEpochSec,
                    day = day,
                    meal = mealSlot,
                    foodId = line.item.id,
                    name = line.item.name,
                    brand = line.item.brand,
                    grams = line.grams,
                    portionLabel = line.portionLabel,
                    totals = line.item.scaled(line.grams),
                    per100g = line.item.per100g,
                    origin = line.origin ?: origin,
                    healthId = null,
                )
                entriesById[id] = entry
                entry
            }
        }

        override fun logQuick(
            name: String,
            kcal: Double,
            proteinG: Double?,
            carbsG: Double?,
            fatG: Double?,
            atEpochSec: Long,
            mealSlot: String?,
            origin: String,
        ): List<CoreFood.Entry> {
            val day = Instant.ofEpochSecond(atEpochSec).atZone(ZoneOffset.UTC).toLocalDate().toString()
            val id = "food_quick_${nextId++}"
            val totals = buildMap {
                put("energy_kcal", kcal)
                proteinG?.let { put("protein_g", it) }
                carbsG?.let { put("carbs_g", it) }
                fatG?.let { put("fat_g", it) }
            }
            val entry = CoreFood.Entry(
                id = id,
                loggedAt = atEpochSec,
                day = day,
                meal = mealSlot,
                foodId = null,
                name = name,
                brand = null,
                grams = null,
                portionLabel = null,
                totals = totals,
                per100g = null,
                origin = origin,
                healthId = null,
            )
            entriesById[id] = entry
            return listOf(entry)
        }

        override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> =
            ids.mapNotNull { entriesById.remove(it) }

        private val versions = mutableMapOf<String, CoreFood.Entry>()
        override fun editEntry(
            id: String,
            grams: Double?,
            atEpochSec: Long?,
            mealSlot: String?,
            changeMeal: Boolean,
        ): CoreFood.Edit? {
            val prev = entriesById[id] ?: return null
            val nextGrams = grams ?: prev.grams
            val per100 = prev.per100g
            val nextTotals = if (nextGrams != null && per100 != null) {
                per100.mapValues { it.value * nextGrams / 100.0 }
            } else {
                prev.totals
            }
            val nextEpoch = atEpochSec ?: prev.loggedAt
            val nextDay = Instant.ofEpochSecond(nextEpoch).atZone(ZoneOffset.UTC).toLocalDate().toString()
            val nextMeal = if (changeMeal) mealSlot else prev.meal
            val updated = prev.copy(
                loggedAt = nextEpoch,
                day = nextDay,
                meal = nextMeal,
                grams = nextGrams,
                totals = nextTotals,
            )
            entriesById[id] = updated
            versions["updated"] = updated
            versions["previous"] = prev
            return CoreFood.Edit(updated, prev, "updated", "previous")
        }

        override fun revertEdit(expected: String, previous: String, recovering: Boolean): CoreFood.Reversal? {
            val updated = versions.getValue(expected)
            val original = versions.getValue(previous)
            if (entriesById[updated.id] != updated) return null
            entriesById[updated.id] = original
            return CoreFood.Reversal(original, updated, true)
        }

        override fun entriesForDay(dayKey: String): List<CoreFood.Entry> =
            entriesById.values.filter { it.day == dayKey }
    }

    private fun makeFoodItem(
        id: String,
        source: String,
        name: String,
        servingG: Double?,
        servingLabel: String?,
        per100g: Map<String, Double>,
    ): CoreFood.Item = CoreFood.Item(
        json = JSONObject()
            .put("id", id)
            .put("source", source)
            .put("name", name)
            .put("per100g", JSONObject(per100g))
            .apply {
                servingG?.let { put("servingG", it) }
                servingLabel?.let { put("servingLabel", it) }
            },
        id = id,
        source = source,
        name = name,
        brand = null,
        servingG = servingG,
        servingLabel = servingLabel,
        per100g = per100g,
        barcode = null,
    )

    @Test fun correctionPreviewKeepsTheAlreadyDebitedBalance() {
        val supply = com.noop.biohack.PkInventoryItem("caffeine", "doses", 3.0)
        val result = LiveDosePreviewMath.compute(PkCompoundCatalog.CAFFEINE, DoseQuantity(10.0, DoseUnit.MG),
            60780, inventoryItem = supply, editing = true)
        assertEquals(3.0, result.inventoryAfter!!, 0.0)
        assertEquals("3 doses left", result.inventoryPreviewLabel)
    }

    @Test
    fun retroDateTimestamp_preservesLocalTimeOfDay_neverClampsTo235959() {
        val zone = ZoneOffset.UTC
        val today = LocalDate.of(2026, 12, 2)
        val now0830 = today.atTime(8, 30, 15).toInstant(zone)

        // Same day returns exact nowInstant
        assertEquals(now0830.epochSecond, resolveDefaultCaptureEpochSec(today, now0830, zone))

        // Historical date preserves 08:30:15 wall-clock time on 2026-11-15 — NEVER clamps to 23:59:59!
        val pastDate = LocalDate.of(2026, 11, 15)
        val dayStart = captureWindowSec(pastDate, zone).first
        val dayEnd = captureWindowSec(pastDate, zone).last
        val resolvedPast = resolveDefaultCaptureEpochSec(pastDate, now0830, zone)

        assertTrue(resolvedPast in dayStart..dayEnd)
        assertNotEquals("Must never clamp morning retro-log to 23:59:59", dayEnd, resolvedPast)
        assertEquals(pastDate.atTime(8, 30, 15).toEpochSecond(zone), resolvedPast)

        // Stepping and HH:MM parsing stay strictly inside [dayStart, dayEnd]
        val steppedBack = stepCaptureEpochSec(resolvedPast, -3_600L, pastDate, zone)
        assertEquals(pastDate.atTime(7, 30, 15).toEpochSecond(zone), steppedBack)
        val windowStart = captureWindowSec(pastDate, zone).first
        assertEquals(windowStart, stepCaptureEpochSec(windowStart + 300L, -3_600L, pastDate, zone))

        assertEquals(pastDate.atTime(19, 0).toEpochSecond(zone), parseCaptureHmOrNull("19:00", pastDate, zone))
        assertEquals(pastDate.atTime(7, 5).toEpochSecond(zone), parseCaptureHmOrNull("7:05", pastDate, zone))
        assertNull(parseCaptureHmOrNull("25:99", pastDate, zone))
    }

    @Test
    fun asUsualHabitAndCombo_stageConstituentFoodItems_neverFlattenToQuickKcal() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val takenAt = day.atTime(8, 15).toEpochSecond(zone)
        val store = InMemoryBiohackStore()
        val backend = FakeCaptureFoodBackend()

        val eggPer100 = mapOf("energy_kcal" to 143.0, "protein_g" to 12.6, "carbs_g" to 0.7, "fat_g" to 9.5, "vitamin_b12_ug" to 1.1)
        val espressoPer100 = mapOf("energy_kcal" to 9.0, "protein_g" to 0.1, "caffeine_mg" to 212.0)

        val habit = CoreFood.Habit(
            kind = "breakfast",
            days = 5,
            entries = listOf(
                CoreFood.Entry(
                    id = "h_egg",
                    loggedAt = takenAt - 86_400L,
                    day = "2026-11-30",
                    meal = "breakfast",
                    foodId = "fdc:egg_boiled",
                    name = "Boiled Egg",
                    brand = null,
                    grams = 100.0,
                    portionLabel = "2 large eggs",
                    totals = eggPer100,
                    per100g = eggPer100,
                    origin = "search",
                    healthId = null,
                ),
                CoreFood.Entry(
                    id = "h_esp",
                    loggedAt = takenAt - 86_400L,
                    day = "2026-11-30",
                    meal = "breakfast",
                    foodId = "fdc:espresso",
                    name = "Espresso",
                    brand = null,
                    grams = 60.0,
                    portionLabel = "1 double shot",
                    totals = espressoPer100.mapValues { it.value * 0.6 },
                    per100g = espressoPer100,
                    origin = "search",
                    healthId = null,
                ),
            ),
            motif = "eggs",
        )

        val stagedHabitItems = FoodPortionPresetResolver.stageHabitEntries(habit)
        assertEquals(2, stagedHabitItems.size)
        assertTrue("Every habit item must preserve constituent CoreFood.Item (never quickKcal flatten)", stagedHabitItems.all { it.item != null && it.quickKcal == null })
        assertEquals(listOf("fdc:egg_boiled", "fdc:espresso"), stagedHabitItems.map { it.item?.id })
        assertTrue(stagedHabitItems.all { it.origin == "habit" })

        val state = IntakeStagingReducer.stageAll(
            state = IntakeStagingState.Empty,
            itemsToStage = stagedHabitItems,
            takenAtEpochSec = takenAt,
            mealSlot = "breakfast",
        )
        assertEquals(2, state.stagedItems.size)

        val receipt = IntakeCommitExecutor.commit(
            items = state.stagedItems,
            takenAtEpochSec = takenAt,
            dayKey = day.toString(),
            mealSlot = "breakfast",
            biohackStore = store,
            foodBackend = backend,
            zone = zone,
            ioDispatcher = Dispatchers.Unconfined,
        )

        val persistedFoods = backend.entriesForDay(day.toString())
        assertEquals(2, persistedFoods.size)
        assertEquals(1.1, persistedFoods.first { it.foodId == "fdc:egg_boiled" }.totals["vitamin_b12_ug"] ?: 0.0, 1e-6)
        assertNotNull(receipt.foodSyncResult)
        assertTrue(
            "PkFoodSyncEngine must derive caffeine dose from constituent espresso entry",
            store.listAllDoses().any { it.compoundId == PkCompoundCatalog.CAFFEINE.id && it.sourceKind.isFoodDerived },
        )
    }

    @Test
    fun foodPortionPresetResolver_buildsHouseholdUnitChipsAndStepsCleanly() {
        val eggOptions = FoodPortionPresetResolver.resolveOptions(
            servingG = 50.0,
            servingLabel = "1 large egg",
            lastGrams = 150.0,
        )
        assertTrue("Expected 0.5, 1, 2, 3 egg serving chips: $eggOptions", eggOptions.any { it.servingMultiplier == 1.0 && it.grams == 50.0 })
        assertTrue(eggOptions.any { it.servingMultiplier == 2.0 && it.grams == 100.0 })
        assertTrue(eggOptions.any { it.servingMultiplier == 3.0 && it.grams == 150.0 })

        val scoopOptions = FoodPortionPresetResolver.resolveOptions(
            servingG = 30.0,
            servingLabel = "1 scoop",
            lastGrams = 45.0,
        )
        assertTrue(scoopOptions.any { it.servingMultiplier == 0.5 && it.grams == 15.0 })
        assertTrue(scoopOptions.any { it.servingMultiplier == 1.5 && it.grams == 45.0 })
        assertTrue(scoopOptions.any { it.grams == 100.0 })
        assertTrue(scoopOptions.any { it.grams == 200.0 })

        // Serving-mode stepping: 1 egg (50g) -> +1 step -> 1.5 eggs (75g) -> +1 step -> 2 eggs (100g)
        val (g1, lbl1) = FoodPortionPresetResolver.stepPortion(50.0, +1, servingG = 50.0, servingLabel = "1 egg", preferServingStep = true)
        assertEquals(75.0, g1, 1e-6)
        assertNotNull(lbl1)
        val (g2, lbl2) = FoodPortionPresetResolver.stepPortion(g1, +1, servingG = 50.0, servingLabel = "1 egg", preferServingStep = true)
        assertEquals(100.0, g2, 1e-6)
        assertTrue("Expected plural '2 eggs' in '$lbl2'", lbl2?.contains("2") == true)

        // Gram-mode stepping: 100g +1 -> 125g, 80g -1 -> 70g
        val (gramUp, _) = FoodPortionPresetResolver.stepPortion(100.0, +1, servingG = null, servingLabel = null, preferServingStep = false)
        assertEquals(125.0, gramUp, 1e-6)
        val (gramDown, _) = FoodPortionPresetResolver.stepPortion(80.0, -1, servingG = null, servingLabel = null, preferServingStep = false)
        assertEquals(70.0, gramDown, 1e-6)
    }

    @Test
    fun livePlateTargetMath_computesDualToneProgressProteinLockAndBedtimeWarning() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val yogurt = makeFoodItem(
            id = "fdc:greek_yogurt",
            source = "usda",
            name = "Greek Yogurt",
            servingG = 200.0,
            servingLabel = "1 bowl",
            per100g = mapOf("energy_kcal" to 95.0, "protein_g" to 17.0, "carbs_g" to 4.0, "fat_g" to 0.5),
        )
        val staged = listOf(
            StagedIntakeItem.Food(
                key = "food:yogurt",
                label = "Greek Yogurt",
                item = yogurt,
                grams = 200.0,
                portionLabel = "1 bowl",
            ),
        )

        val snapshot = LivePlateTargetMath.compute(
            eatenKcal = 1_800.0,
            eatenProteinG = 142.0,
            eatenCarbsG = 175.0,
            eatenFatG = 55.0,
            stagedFoods = staged,
            targetKcal = 2_400.0,
            targetProteinG = 175.0,
            targetCarbsG = 220.0,
            targetFatG = 70.0,
            isTrainingDay = true,
            activeBonusKcal = 320.0,
            mealEpochSec = day.atTime(20, 45).toEpochSecond(zone),
            plannedBedtimeEpochSec = day.atTime(23, 0).toEpochSecond(zone),
        )

        // 1800 + 190 = 1990 / 2400 -> 410 LEFT; Protein 142 + 34 = 176 / 175 (100.6% -> LOCKED!)
        assertEquals(190.0, snapshot.plateKcal, 1e-6)
        assertEquals(1_990.0, snapshot.combinedKcal, 1e-6)
        assertEquals(176.0, snapshot.combinedProteinG, 1e-6)
        assertEquals(MacroLockState.LOCKED, snapshot.proteinLockState)
        assertTrue(snapshot.isProteinLocked)
        assertFalse(snapshot.isKcalOverTarget)
        assertEquals("410 LEFT", snapshot.kcalStatusLabel)
        assertEquals("+320 kcal Training Day", snapshot.trainingBonusLabel)
        assertTrue("20:45 vs 23:00 (2.25h) must flag <3.0h bedtime warning", snapshot.isLateMealPreBed)
        assertNotNull(snapshot.bedtimeWarningLabel)
    }

    @Test
    fun frequentFoodRanker_sortsByFrequencyThenRecencyAndRemembersLastGrams() {
        val oats = makeFoodItem("fdc:oats", "usda", "Rolled Oats", 80.0, "1 bowl", mapOf("energy_kcal" to 380.0))
        val salmon = makeFoodItem("fdc:salmon", "usda", "Wild Salmon", 180.0, "1 fillet", mapOf("energy_kcal" to 208.0))

        val history = listOf(
            CoreFood.Entry("1", 100L, "2026-11-28", "breakfast", "fdc:oats", "Rolled Oats", null, 80.0, "1 bowl", mapOf("energy_kcal" to 304.0), oats.per100g, "search", null),
            CoreFood.Entry("2", 200L, "2026-11-29", "breakfast", "fdc:oats", "Rolled Oats", null, 90.0, "1 bowl", mapOf("energy_kcal" to 342.0), oats.per100g, "search", null),
            CoreFood.Entry("3", 300L, "2026-11-30", "breakfast", "fdc:oats", "Rolled Oats", null, 95.0, "1 bowl", mapOf("energy_kcal" to 361.0), oats.per100g, "search", null),
            CoreFood.Entry("4", 400L, "2026-11-30", "dinner", "fdc:salmon", "Wild Salmon", null, 210.0, "1 fillet", mapOf("energy_kcal" to 436.8), salmon.per100g, "search", null),
        )
        val ranked = FrequentFoodRanker.rank(
            historyEntries = history,
            recents = listOf(salmon to 210.0, oats to 95.0),
        )
        assertEquals(2, ranked.size)
        assertEquals("fdc:oats", ranked[0].item.id)
        assertEquals(3, ranked[0].timesLogged)
        assertEquals(95.0, ranked[0].rememberedGrams, 1e-6)
        assertEquals("fdc:salmon", ranked[1].item.id)
        assertEquals(1, ranked[1].timesLogged)
        assertEquals(210.0, ranked[1].rememberedGrams, 1e-6)
    }

    @Test
    fun pkStackBundleResolver_computesProgressAndStagesOnlyRemainingUnloggedItems() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()

        val stackItems = listOf(
            StackCompound("caffeine", "Caffeine", 100.0, 5.5, "Before 2 PM"),
            StackCompound("l_theanine", "L-Theanine", 200.0, 1.1, "AM / pre-bed"),
            StackCompound("omega_3", "Omega-3 EPA/DHA", 2000.0, 12.0, "With meal"),
            StackCompound("vitamin_d3", "Vitamin D3", 2000.0, 24.0, "Morning"),
            StackCompound("magnesium_l_threonate", "Mg L-Threonate", 144.0, 6.0, "45m pre-bed"),
        )
        stackItems.forEach(store::upsertStackCompound)

        // Already logged 2 of the 4 Morning Stack items today (Caffeine + L-Theanine)
        val todayDoses = listOf(
            createDoseEventForSpec("d1", PkCompoundCatalog.CAFFEINE, DoseQuantity(100.0, DoseUnit.MG), day.atTime(8, 0).toEpochSecond(zone)),
            createDoseEventForSpec("d2", PkCompoundCatalog.L_THEANINE, DoseQuantity(200.0, DoseUnit.MG), day.atTime(8, 5).toEpochSecond(zone)),
        )

        val bundles = PkStackBundleResolver.resolveBundles(
            stackItems = store.listStack(),
            savedPresets = emptyList(),
            todayDoses = todayDoses,
            allCompounds = PkCompoundCatalog.ALL,
        )
        val morning = bundles.firstOrNull { it.title == "Morning Stack" }
        assertNotNull("Expected Morning Stack bundle, got $bundles", morning)
        assertEquals(4, morning!!.totalCount)
        assertEquals(2, morning.takenCount)
        assertEquals(2, morning.remainingItemsToStage.size)
        assertEquals(
            setOf(PkCompoundCatalog.OMEGA_3.id, PkCompoundCatalog.VITAMIN_D3.id),
            morning.remainingItemsToStage.map { it.compoundSpec.id }.toSet(),
        )
        // Vitamin D3 preserves ACTIVITY (IU) unit family!
        val vitDStaged = morning.remainingItemsToStage.first { it.compoundSpec.id == PkCompoundCatalog.VITAMIN_D3.id }
        assertEquals(DoseUnit.IU, vitDStaged.quantity.unit)

        // Round-trip saving a custom user stack into InMemoryBiohackStore
        val savedCount = PkStackBundleResolver.saveCustomStackFromStagedDoses(
            stackName = "Focus Stack",
            stagedDoses = listOf(
                StagedIntakeItem.Dose("k1", PkCompoundCatalog.ALPHA_GPC, "Alpha-GPC", DoseQuantity(300.0, DoseUnit.MG)),
                StagedIntakeItem.Dose("k2", PkCompoundCatalog.L_TYROSINE, "L-Tyrosine", DoseQuantity(500.0, DoseUnit.MG)),
            ),
            store = store,
            nowEpochSec = day.atTime(9, 0).toEpochSecond(zone),
        )
        assertEquals(2, savedCount)
        val updatedBundles = PkStackBundleResolver.resolveBundles(
            stackItems = store.listStack(),
            savedPresets = store.listPresets(),
            todayDoses = emptyList(),
            allCompounds = PkCompoundCatalog.ALL,
        )
        val focusBundle = updatedBundles.firstOrNull { it.title == "Focus Stack" }
        assertNotNull("Expected persisted custom Focus Stack", focusBundle)
        assertEquals(2, focusBundle!!.totalCount)
    }

    @Test
    fun pkLastDoseMemoryResolver_prefersLastLoggedDoseUnitAndRouteOverCatalogDefault() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()

        store.logDose(
            createDoseEventForSpec(
                id = "th_older",
                spec = PkCompoundCatalog.L_THEANINE,
                quantity = DoseQuantity(200.0, DoseUnit.MG),
                takenAtEpochSec = day.minusDays(1).atTime(9, 0).toEpochSecond(zone),
                route = Route.ORAL,
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "th_latest",
                spec = PkCompoundCatalog.L_THEANINE,
                quantity = DoseQuantity(400.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(9, 0).toEpochSecond(zone),
                route = Route.SUBLINGUAL,
                formulation = Formulation.IMMEDIATE_RELEASE,
                fedState = FedState.FASTED,
            ),
        )

        val memoryMap = PkLastDoseMemoryResolver.resolveMap(store.recentDoses(60), PkCompoundCatalog.ALL)
        val remembered = PkLastDoseMemoryResolver.resolveDefaultForSpec(PkCompoundCatalog.L_THEANINE, memoryMap)
        assertEquals(DoseQuantity(400.0, DoseUnit.MG), remembered.quantity)
        assertEquals(Route.SUBLINGUAL, remembered.route)
        assertEquals(FedState.FASTED, remembered.fedState)
    }

    @Test
    fun liveDosePreviewMath_computesCaffeineBedtimeResidualEthanolClearanceAndU100Units() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val bedtime = day.atTime(23, 0).toEpochSecond(zone)

        // 1. 150 mg caffeine at 16:00 -> bedtime residual > 28 mg wired threshold
        val cafPreview = LiveDosePreviewMath.compute(
            spec = PkCompoundCatalog.CAFFEINE,
            quantity = DoseQuantity(150.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(16, 0).toEpochSecond(zone),
            plannedBedtimeEpochSec = bedtime,
            zone = zone,
        )
        assertNotNull(cafPreview.peakLabel)
        assertNotNull(cafPreview.bedtimeResidualMg)
        assertTrue("Expected > 28 mg at 23:00, got ${cafPreview.bedtimeResidualMg}", cafPreview.bedtimeResidualMg!! > 28.0)
        assertTrue(cafPreview.exceedsCaffeineWiredThreshold)

        // 2. 28 g ethanol at 19:00 for 75 kg male -> Cleared by 23:00 + mandatory disclaimer
        val ethPreview = LiveDosePreviewMath.compute(
            spec = PkCompoundCatalog.ETHANOL,
            quantity = DoseQuantity(28.0, DoseUnit.G),
            takenAtEpochSec = day.atTime(19, 0).toEpochSecond(zone),
            bodyContext = PkBodyContext(weightKg = 75.0, sex = "male"),
            zone = zone,
        )
        assertNotNull(ethPreview.ethanolClearedByLabel)
        assertTrue(ethPreview.ethanolClearedByLabel!!.contains("Cleared by 23:00"))
        assertEquals(PkEthanolModel.EPISTEMIC_DISCLAIMER, ethPreview.ethanolDisclaimer)

        // 3. Tirzepatide 2.5 mg with 10 mg / 2.0 mL vial preset + 4 doses left inventory -> 0.50 mL (50 units) + 4 -> 3 doses
        val vialPreset = PkPreset(
            id = "p_tirz",
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
            label = "Tirz 10mg/2mL",
            mode = PkPresetMode.VIAL_RECONSTITUTION,
            vialMg = 10.0,
            diluentMl = 2.0,
            defaultCountOrDose = 2.5,
            unit = DoseUnit.MG,
        )
        val inv = PkInventoryItem(
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
            unitLabel = "doses",
            remainingAmount = 4.0,
            lowThreshold = 2.0,
        )
        val tirzPreview = LiveDosePreviewMath.compute(
            spec = PkCompoundCatalog.TIRZEPATIDE_SC,
            quantity = DoseQuantity(2.5, DoseUnit.MG),
            takenAtEpochSec = day.atTime(8, 0).toEpochSecond(zone),
            savedPresets = listOf(vialPreset),
            inventoryItem = inv,
            zone = zone,
        )
        val u100 = tirzPreview.u100Reconstitution
        assertNotNull(u100)
        assertEquals(0.50, u100!!.drawMl, 1e-6)
        assertEquals(50.0, u100.u100SyringeUnits, 1e-6)
        assertEquals(PkReconstitutionMath.ARITHMETIC_DISCLAIMER, tirzPreview.u100Disclaimer)
        assertEquals(4.0, tirzPreview.inventoryBefore!!, 1e-6)
        assertEquals(3.0, tirzPreview.inventoryAfter!!, 1e-6)

        // 4. L-2 regression: cleared/zero dose input (even after unit switch to g) must NEVER preview
        // spec.defaultDose or false inventory decrement!
        val cafSupply = PkInventoryItem(
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            unitLabel = "caps",
            remainingAmount = 20.0,
            lowThreshold = 5.0,
        )
        val blankCafPreview = LiveDosePreviewMath.compute(
            spec = PkCompoundCatalog.CAFFEINE,
            quantity = DoseQuantity(0.0, DoseUnit.G),
            takenAtEpochSec = day.atTime(16, 0).toEpochSecond(zone),
            plannedBedtimeEpochSec = bedtime,
            inventoryItem = cafSupply,
            zone = zone,
        )
        assertNull(blankCafPreview.peakLabel)
        assertNull(blankCafPreview.bedtimeResidualMg)
        assertFalse(blankCafPreview.exceedsCaffeineWiredThreshold)
        assertNull("Zero/blank dose must not preview inventory decrement", blankCafPreview.inventoryPreviewLabel)
        assertNull(blankCafPreview.inventoryAfter)
    }

    @Test
    fun foodDeleteAndEditUndo_reconcilesPkFoodSyncAndRestoresDeletedEntriesWithin5s() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()
        val backend = FakeCaptureFoodBackend()

        val coffee = makeFoodItem(
            id = "bls:coffee",
            source = "bls",
            name = "Filter Coffee",
            servingG = 240.0,
            servingLabel = "1 mug",
            per100g = mapOf("energy_kcal" to 2.0, "caffeine_mg" to 40.0),
        )

        // Commit 240g coffee at 08:00 -> derives 96 mg caffeine in BiohackStore
        val initialReceipt = IntakeCommitExecutor.commit(
            items = listOf(
                StagedIntakeItem.Food("food:coffee", "Filter Coffee", item = coffee, grams = 240.0, portionLabel = "1 mug"),
            ),
            takenAtEpochSec = day.atTime(8, 0).toEpochSecond(zone),
            dayKey = day.toString(),
            mealSlot = "breakfast",
            biohackStore = store,
            foodBackend = backend,
            zone = zone,
            nowEpochMs = 1_000L,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(1, initialReceipt.insertedFoodIds.size)
        assertEquals(96.0, store.listAllDoses().single().doseMg, 0.5)

        // Edit entry to 120g at 09:30 -> updates timestamp AND eagerly halves derived caffeine to 48 mg!
        val loggedEntry = backend.entriesForDay(day.toString()).single()
        val editReceipt = IntakeCommitExecutor.commitEditFoodEntry(
            entry = loggedEntry,
            newGrams = 120.0,
            newAtEpochSec = day.atTime(9, 30).toEpochSecond(zone),
            newMealSlot = "breakfast",
            changeMeal = false,
            biohackStore = store,
            foodBackend = backend,
            zone = zone,
            nowEpochMs = 2_000L,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertNotNull(editReceipt)
        assertEquals(day.atTime(9, 30).toEpochSecond(zone), backend.entriesForDay(day.toString()).single().loggedAt)
        assertEquals(48.0, store.listAllDoses().single().doseMg, 0.5)

        // Undo edit within 5s -> restores 240g at 08:00 and 96 mg caffeine!
        assertTrue(editReceipt!!.undo(nowEpochMs = 3_500L) is IntakeUndoResult.Undone)
        assertEquals(day.atTime(8, 0).toEpochSecond(zone), backend.entriesForDay(day.toString()).single().loggedAt)
        assertEquals(96.0, store.listAllDoses().single().doseMg, 0.5)

        // Delete entry -> eagerly reconciles derived caffeine dose out of BiohackStore!
        val restoredEntry = backend.entriesForDay(day.toString()).single()
        val beforeDose = store.listAllDoses().single()
        val note = com.noop.biohack.pk.DoseSessionNote("N", beforeDose.id, beforeDose.takenAtEpochSec, text = "Focused")
        store.insertDoseNote(note)
        val denied = object : RecoverableIntakeFoodBackend by backend {
            override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> = error("Native delete denied")
        }
        assertTrue(runCatching {
            IntakeCommitExecutor.commitDeleteFoodEntries(listOf(restoredEntry), day.toString(), store, denied,
                zone, nowEpochMs = 9_990L, ioDispatcher = Dispatchers.Unconfined)
        }.isFailure)
        assertTrue("A fully refused removal has no pending ticket", store.recoveries().isEmpty())
        assertEquals(listOf(restoredEntry), backend.entriesForDay(day.toString()))
        val deleteReceipt = IntakeCommitExecutor.commitDeleteFoodEntries(
            entriesToDelete = listOf(restoredEntry),
            dayKey = day.toString(),
            biohackStore = store,
            foodBackend = backend,
            zone = zone,
            nowEpochMs = 10_000L,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertTrue("The ordinary delete now offers Undo", deleteReceipt.isUndoWindowOpen(10_001L))
        assertTrue(backend.entriesForDay(day.toString()).isEmpty())
        assertTrue("Deleting caffeinated meal must remove derived caffeine dose", store.listAllDoses().isEmpty())

        backend.loseRestoreAcknowledgement = true
        assertTrue(deleteReceipt.undo(nowEpochMs = 12_000L) is IntakeUndoResult.Failed)
        assertEquals(listOf(restoredEntry), backend.entriesForDay(day.toString()))
        val recovered = pendingIntakeReceipts(store, backend, 30_000L, zone, Dispatchers.Unconfined).single()
        val undoDelete = recovered.undo(nowEpochMs = 30_000L)
        assertTrue("Expected Undone on delete rollback, got $undoDelete", undoDelete is IntakeUndoResult.Undone)
        assertEquals(1, backend.entriesForDay(day.toString()).size)
        assertEquals(96.0, store.listAllDoses().single().doseMg, 0.5)
        assertEquals(restoredEntry, backend.entriesForDay(day.toString()).single())
        assertEquals(beforeDose, store.listAllDoses().single())
        assertEquals(listOf(note), store.getDoseNotes(beforeDose.id))
        assertTrue(store.listFoodSuppressions().isEmpty())
    }

    @Test
    fun m1_stagedDoseAndUnifiedHeaderTimestamps_preservePreStageAndPostStageTimeEdits() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val bedtimeSec = day.atTime(23, 0).toEpochSecond(zone)
        val store = InMemoryBiohackStore()
        val backend = FakeCaptureFoodBackend()

        // 1. Standalone DoseLogger: stage Cabinet item at 09:00 -> step DoseQuickTimeStrip to 08:00 ->
        // stage additional item -> commit must write BOTH doses at 08:00 (never stale 09:00!).
        val t0900 = day.atTime(9, 0).toEpochSecond(zone)
        val t0800 = day.atTime(8, 0).toEpochSecond(zone)
        var standaloneEpoch = t0900
        var standaloneStaging: IntakeStagingState = IntakeStagingReducer.toggleStage(
            state = IntakeStagingState.Empty,
            item = StagedIntakeItem.Dose("dose:cabinet:caffeine", PkCompoundCatalog.CAFFEINE, "Caffeine", DoseQuantity(100.0, DoseUnit.MG)),
            takenAtEpochSec = resolveEffectiveCaptureEpochSec(IntakeStagingState.Empty, null, standaloneEpoch),
        )
        val (steppedStandaloneEpoch, steppedStandaloneStaging) = applyCaptureTimestampEdit(standaloneStaging, t0800)
        standaloneEpoch = steppedStandaloneEpoch
        standaloneStaging = steppedStandaloneStaging

        standaloneStaging = IntakeStagingReducer.stageAll(
            state = standaloneStaging,
            itemsToStage = listOf(
                StagedIntakeItem.Dose("dose:cabinet:l_theanine", PkCompoundCatalog.L_THEANINE, "L-Theanine", DoseQuantity(200.0, DoseUnit.MG)),
            ),
            takenAtEpochSec = resolveEffectiveCaptureEpochSec(standaloneStaging, null, standaloneEpoch),
        )
        val standaloneCommitEpoch = resolveEffectiveCaptureEpochSec(standaloneStaging, null, standaloneEpoch)
        assertEquals(t0800, standaloneCommitEpoch)
        IntakeCommitExecutor.commit(
            items = standaloneStaging.stagedItems,
            takenAtEpochSec = standaloneCommitEpoch,
            dayKey = day.toString(),
            mealSlot = null,
            biohackStore = store,
            foodBackend = backend,
            zone = zone,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(listOf(t0800, t0800), store.listAllDoses().map { it.takenAtEpochSec })

        // 2. Unified GooseIntakeCaptureSheet: open at 21:30 -> step top header -3h to 18:30 BEFORE staging ->
        // child FoodLogger & DoseLogger must immediately see 18:30 (not stale child 21:30), stage at 18:30,
        // and react to subsequent header step back to 21:30 (< 3.0h pre-bed warning + commit timestamp).
        val t2130 = day.atTime(21, 30).toEpochSecond(zone)
        val t1830 = day.atTime(18, 30).toEpochSecond(zone)
        val staleChildControllerEpoch = t2130
        var unifiedStaging: IntakeStagingState = IntakeStagingState.Empty
        assertEquals(t2130, resolveEffectiveCaptureEpochSec(unifiedStaging, t2130, staleChildControllerEpoch))

        val (preStageHeaderEpoch, preStageStaging) = applyCaptureTimestampEdit(unifiedStaging, t1830)
        var unifiedHeaderEpoch = preStageHeaderEpoch
        unifiedStaging = preStageStaging

        val effectiveBeforeStage = resolveEffectiveCaptureEpochSec(
            stagingState = unifiedStaging,
            externalTakenAtEpochSec = unifiedHeaderEpoch,
            controllerTakenAtEpochSec = staleChildControllerEpoch,
        )
        assertEquals("Pre-stage unified header step must override stale child controller epoch", t1830, effectiveBeforeStage)

        val oats = makeFoodItem("fdc:oats", "usda", "Rolled Oats", 80.0, "1 bowl", mapOf("energy_kcal" to 380.0, "protein_g" to 13.0))
        val stagedOats = StagedIntakeItem.Food("food:oats", "Rolled Oats", item = oats, grams = 80.0, portionLabel = "1 bowl")
        unifiedStaging = IntakeStagingReducer.stageAll(unifiedStaging, listOf(stagedOats), effectiveBeforeStage, "dinner")
        assertEquals(t1830, (unifiedStaging as IntakeStagingState.Staging).takenAtEpochSec)

        val earlyPlate = LivePlateTargetMath.compute(
            eatenKcal = 1_500.0, eatenProteinG = 120.0, eatenCarbsG = 140.0, eatenFatG = 50.0,
            stagedFoods = listOf(stagedOats), targetKcal = 2_200.0, targetProteinG = 160.0, targetCarbsG = 220.0, targetFatG = 70.0,
            isTrainingDay = false, activeBonusKcal = 0.0,
            mealEpochSec = resolveEffectiveCaptureEpochSec(unifiedStaging, unifiedHeaderEpoch, staleChildControllerEpoch),
            plannedBedtimeEpochSec = bedtimeSec,
        )
        assertFalse("18:30 vs 23:00 (4.5h) must NOT flag <3.0h late meal", earlyPlate.isLateMealPreBed)

        // Step unified header forward to 21:30 after staging -> updates tray + lights up <3.0h pre-bed warning
        val (postStageHeaderEpoch, postStageStaging) = applyCaptureTimestampEdit(unifiedStaging, t2130)
        unifiedHeaderEpoch = postStageHeaderEpoch
        unifiedStaging = postStageStaging

        val lateEffective = resolveEffectiveCaptureEpochSec(unifiedStaging, unifiedHeaderEpoch, t1830)
        assertEquals(t2130, lateEffective)
        val latePlate = LivePlateTargetMath.compute(
            eatenKcal = 1_500.0, eatenProteinG = 120.0, eatenCarbsG = 140.0, eatenFatG = 50.0,
            stagedFoods = listOf(stagedOats), targetKcal = 2_200.0, targetProteinG = 160.0, targetCarbsG = 220.0, targetFatG = 70.0,
            isTrainingDay = false, activeBonusKcal = 0.0,
            mealEpochSec = lateEffective,
            plannedBedtimeEpochSec = bedtimeSec,
        )
        assertTrue("21:30 vs 23:00 (1.5h) must immediately flag <3.0h late meal after header step", latePlate.isLateMealPreBed)
    }

    @Test
    fun m2_m3_l2_l3_mealDismissKeysActiveDayUndoScopingAndOnlineSharedTrayPrep() = runBlocking {
        val zone = ZoneOffset.UTC
        val dayA = LocalDate.of(2026, 12, 1)
        val dayB = LocalDate.of(2026, 12, 2)
        val store = InMemoryBiohackStore()
        val backend = FakeCaptureFoodBackend()

        // L-2: Stepper preview quantity resolves blank/zero text to 0.0 in selected unit (never defaultDose in switched unit)
        val (blankParsed, blankQty) = resolveStepperPreviewQuantity("", DoseUnit.G)
        assertNull(blankParsed)
        assertEquals(DoseQuantity(0.0, DoseUnit.G), blankQty)
        val (zeroParsed, zeroQty) = resolveStepperPreviewQuantity("0", DoseUnit.G)
        assertNull(zeroParsed)
        assertEquals(DoseQuantity(0.0, DoseUnit.G), zeroQty)

        // L-3: Shared cross-domain tray preparation persists source="online" food items via saveOwn before commit
        val onlineBar = makeFoodItem("off:bar_99", "online", "Protein Bar", 60.0, "1 bar", mapOf("energy_kcal" to 350.0, "protein_g" to 33.0))
        val mixedTray = listOf(
            StagedIntakeItem.Food("food:bar", "Protein Bar", item = onlineBar, grams = 60.0, portionLabel = "1 bar", origin = "online"),
            StagedIntakeItem.Dose("dose:creatine", PkCompoundCatalog.CREATINE_MONOHYDRATE, "Creatine", DoseQuantity(5.0, DoseUnit.G)),
        )
        val prepared = prepareStagedItemsForCommit(
            items = mixedTray,
            estimateMissing = false,
            coachEnabled = false,
            saveOwnOnline = { item -> makeFoodItem("own:${item.id}", "own", item.name, item.servingG, item.servingLabel, item.per100g) },
            enrichItem = { null },
        )
        val dayAReceipt = IntakeCommitExecutor.commit(
            items = prepared,
            takenAtEpochSec = dayA.atTime(12, 30).toEpochSecond(zone),
            dayKey = dayA.toString(),
            mealSlot = "lunch",
            biohackStore = store,
            foodBackend = backend,
            zone = zone,
            nowEpochMs = 5_000L,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertEquals("own:off:bar_99", backend.entriesForDay(dayA.toString()).single().foodId)
        assertEquals(1, store.listAllDoses().size)

        // M-2: Deleting first entry in a multi-entry meal preserves surviving sibling's stable dismiss key (never index 0!)
        val secondReceipt = IntakeCommitExecutor.commit(
            items = listOf(StagedIntakeItem.Food("food:quick_esp", "Espresso", quickKcal = 5.0)),
            takenAtEpochSec = dayA.atTime(12, 35).toEpochSecond(zone),
            dayKey = dayA.toString(),
            mealSlot = "lunch",
            biohackStore = store,
            foodBackend = backend,
            zone = zone,
            nowEpochMs = 5_100L,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertNotNull(secondReceipt)
        val beforeDelete = backend.entriesForDay(dayA.toString())
        assertEquals(2, beforeDelete.size)
        val firstKey = resolveMealEntryDismissKey(beforeDelete[0])
        val siblingKeyBefore = resolveMealEntryDismissKey(beforeDelete[1])
        assertNotEquals(firstKey, siblingKeyBefore)
        backend.deleteEntries(listOf(beforeDelete[0].id))
        val afterDelete = backend.entriesForDay(dayA.toString())
        assertEquals(1, afterDelete.size)
        assertEquals("Surviving sibling at idx=0 must retain its own entry.id dismiss key", siblingKeyBefore, resolveMealEntryDismissKey(afterDelete[0]))

        // M-3: Active undo snackbar receipt scopes strictly to activeDayKey and disappears across date switches
        assertEquals(dayAReceipt, resolveActiveDayUndoReceipt(dayAReceipt, dayA.toString()))
        assertNull("Switching from Day A to Day B must hide Day A's undo receipt", resolveActiveDayUndoReceipt(dayAReceipt, dayB.toString()))
    }
}
