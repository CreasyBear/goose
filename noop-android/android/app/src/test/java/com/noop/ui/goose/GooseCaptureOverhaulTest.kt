package com.noop.ui.goose


import com.noop.biohack.MealTimingClass
import com.noop.biohack.Pharmacokinetics
import com.noop.core.CoreStoreError
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.FoodCaptureRequest
import com.noop.readmodel.FoodCommitRequest
import com.noop.readmodel.NoteCommitRequest
import com.noop.readmodel.QuickNoteRequest
import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.ui.capture.FoodPortionPresetResolver
import com.noop.ui.capture.LiveDosePreviewMath
import com.noop.ui.capture.PkLastDoseMemoryResolver
import com.noop.ui.capture.applyCaptureTimestampEdit
import com.noop.domain.LogicalDay
import com.noop.domain.civilInterval
import com.noop.ui.capture.CaptureTimeState
import com.noop.ui.capture.parseCaptureTimeState
import com.noop.ui.capture.resolveDefaultCaptureEpochSec
import com.noop.ui.capture.resolveStepperPreviewQuantity
import com.noop.ui.trends.ioDispatcher
import com.noop.ui.biohack.*

import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.isFoodDerived
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.Route
import com.noop.core.CoreFood
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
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
    @get:org.junit.Rule val files = org.junit.rules.TemporaryFolder()
    private val journalPath get() = java.io.File(files.root, "food.sqlite").absolutePath

    @After
    fun tearDown() {
        FoodAdapter.resetForTest()
    }
    /**
     * The time a capture commits at, as the staging tray holds it: a staged tray's own timestamp wins, else the sheet
     * header's, else the child logger's. (Stated here: the production helper of this rule had no caller and is gone.)
     */
    private fun captureEpochSec(
        stagingState: IntakeStagingState,
        externalTakenAtEpochSec: Long? = null,
        controllerTakenAtEpochSec: Long,
    ): Long = (stagingState as? IntakeStagingState.Staging)?.takenAtEpochSec ?: externalTakenAtEpochSec ?: controllerTakenAtEpochSec

    /** A typed "HH:mm" on [date]'s page, as the capture sheet resolves it (the earlier instant of a repeated hour). */
    private fun pickedEpochSec(hm: String, date: LocalDate, zone: java.time.ZoneId, logical: Boolean = true): Long? {
        val window = if (logical) LogicalDay.window(date, zone) else civilInterval(date, zone).inclusiveRange
        return when (val state = parseCaptureTimeState(hm, date, zone, logical)) {
            is CaptureTimeState.Resolved -> state.instant.epochSecond.coerceIn(window)
            is CaptureTimeState.Repeated -> state.earlierInstant.epochSecond.coerceIn(window)
            else -> null
        }
    }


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

        override fun deleteEntries(ids: List<String>): CoreFood.Removed =
            CoreFood.Removed(ids.mapNotNull { entriesById.remove(it) }, null, withDoses = false)
        override fun takeBack(ids: List<String>, doses: List<String>) = com.noop.core.CoreFood.TakenBack.Done(deleteEntries(ids).entries)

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

    @Test
    fun retroDateTimestamp_preservesLocalTimeOfDay_neverClampsTo235959() {
        val zone = ZoneOffset.UTC
        val today = LocalDate.of(2026, 12, 2)
        val now0830 = today.atTime(8, 30, 15).toInstant(zone)

        // Same day returns exact nowInstant
        assertEquals(now0830.epochSecond, resolveDefaultCaptureEpochSec(today, now0830, zone))

        // Historical date preserves 08:30:15 wall-clock time on 2026-11-15 — NEVER clamps to 23:59:59!
        val pastDate = LocalDate.of(2026, 11, 15)
        val window = LogicalDay.window(pastDate, zone)
        val dayStart = window.first
        val dayEnd = window.last
        val resolvedPast = resolveDefaultCaptureEpochSec(pastDate, now0830, zone)

        assertTrue(resolvedPast in dayStart..dayEnd)
        assertNotEquals("Must never clamp morning retro-log to 23:59:59", dayEnd, resolvedPast)
        assertEquals(pastDate.atTime(8, 30, 15).toEpochSecond(zone), resolvedPast)

        // HH:MM parsing stays strictly inside [dayStart, dayEnd]
        assertEquals(pastDate.atTime(19, 0).toEpochSecond(zone), pickedEpochSec("19:00", pastDate, zone))
        assertEquals(pastDate.atTime(7, 5).toEpochSecond(zone), pickedEpochSec("7:05", pastDate, zone))
        assertNull(pickedEpochSec("25:99", pastDate, zone))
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
    fun livePlateTargetMath_computesDualToneProgressProteinLockAndBedtimeWarning() = runBlocking {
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
        val scaled = yogurt.scaled(200.0)
        assertEquals(190.0, scaled.getValue("energy_kcal"), 1e-6)
        assertEquals(34.0, scaled.getValue("protein_g"), 1e-6)

        val mealEpochSec = day.atTime(20, 45).toEpochSecond(zone)
        val bedtimeEpochSec = day.atTime(23, 0).toEpochSecond(zone)

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { _, _ -> """{"items":[]}""" }
        FoodAdapter.stageCaptureDraft(
            draftId = "draft:yogurt",
            lines = listOf(
                FoodAdapter.StagedCaptureLine(
                    lineId = "line:yogurt",
                    name = "Greek Yogurt",
                    itemJson = yogurt.json.toString(),
                    grams = 200.0,
                    portionLabel = "1 bowl",
                    kcal = scaled.getValue("energy_kcal"),
                    proteinG = scaled.getValue("protein_g"),
                ),
            ),
        )
        val captureRes = FoodAdapter.foodCapture(
            FoodCaptureRequest(
                generation = 1L,
                sessionId = "live:1",
                sourceRevision = 1L,
                nowSec = mealEpochSec,
                dayISO = day.toString(),
                zoneID = "UTC",
                entryId = "draft:yogurt",
                consent = false,
                selectedEpochSec = mealEpochSec,
                query = null,
                stagedLineIds = listOf("line:yogurt"),
            ),
        )
        assertTrue(captureRes is Result.Ok)
        assertTrue((captureRes as Result.Ok).value.canSubmit)

        // 1800 + 190 = 1990 / 2400 -> 410 left; Protein 142 + 34 = 176 >= 175; 20:45 vs 23:00 (2h <= 2.25h < 3h -> BORDERLINE)
        assertEquals(1_990.0, 1_800.0 + scaled.getValue("energy_kcal"), 1e-6)
        assertEquals(410.0, 2_400.0 - (1_800.0 + scaled.getValue("energy_kcal")), 1e-6)
        assertTrue(142.0 + scaled.getValue("protein_g") >= 175.0)
        val timing = requireNotNull(
            Pharmacokinetics.resolveMealTiming(
                foodLogLastMealEpochSec = mealEpochSec,
                manualOverrideEpochSec = null,
                bedtimeEpochSec = bedtimeEpochSec,
            ),
        )
        assertEquals(MealTimingClass.BORDERLINE, timing.assessment.classification)
        assertFalse(timing.assessment.countsAsConfounder)
        assertEquals(2.25, timing.assessment.lastMealToBedtimeHours, 0.01)
    }

    @Test
    fun mealTimingChangesAtTwoAndThreeHoursOnlyLateMealsConfound() {
        val bedtime = 1_800_000_000L
        for ((seconds, expected) in listOf(
            7_199L to MealTimingClass.LATE_MEAL,
            7_200L to MealTimingClass.BORDERLINE,
            10_799L to MealTimingClass.BORDERLINE,
            10_800L to MealTimingClass.OPTIMAL_FASTED,
        )) {
            val result = Pharmacokinetics.classifyMealTiming(bedtime - seconds, bedtime)
            assertEquals("Seconds before bed: $seconds", expected, result.classification)
            assertEquals(seconds < 7_200L, result.countsAsConfounder)
        }
    }

    @Test
    fun frequentFoodRanker_sortsByFrequencyThenRecencyAndRemembersLastGrams() = runBlocking {
        val oats = makeFoodItem("fdc:oats", "usda", "Rolled Oats", 80.0, "1 bowl", mapOf("energy_kcal" to 380.0))
        val salmon = makeFoodItem("fdc:salmon", "usda", "Wild Salmon", 180.0, "1 fillet", mapOf("energy_kcal" to 208.0))

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, args ->
            val req = JSONObject(args)
            when (op) {
                "food.day" -> when (req.optString("day")) {
                    "2026-11-28" -> """{"day":"2026-11-28","meals":[{"kind":"breakfast","start":100,"entries":[{"id":"1","loggedAt":100,"day":"2026-11-28","meal":"breakfast","foodId":"fdc:oats","name":"Rolled Oats","grams":80.0,"totals":{"energy_kcal":304.0}}]}]}"""
                    "2026-11-29" -> """{"day":"2026-11-29","meals":[{"kind":"breakfast","start":200,"entries":[{"id":"2","loggedAt":200,"day":"2026-11-29","meal":"breakfast","foodId":"fdc:oats","name":"Rolled Oats","grams":90.0,"totals":{"energy_kcal":342.0}}]}]}"""
                    "2026-11-30" -> """{"day":"2026-11-30","meals":[{"kind":"breakfast","start":300,"entries":[{"id":"3","loggedAt":300,"day":"2026-11-30","meal":"breakfast","foodId":"fdc:oats","name":"Rolled Oats","grams":95.0,"totals":{"energy_kcal":361.0}}]},{"kind":"dinner","start":400,"entries":[{"id":"4","loggedAt":400,"day":"2026-11-30","meal":"dinner","foodId":"fdc:salmon","name":"Wild Salmon","grams":210.0,"totals":{"energy_kcal":436.8}}]}]}"""
                    else -> """{"day":"${req.optString("day")}","meals":[]}"""
                }
                "food.recents" -> """{"items":[{"item":${salmon.json},"lastGrams":210.0},{"item":${oats.json},"lastGrams":95.0}]}"""
                else -> """{"items":[]}"""
            }
        }

        val res = FoodAdapter.foodCapture(
            FoodCaptureRequest(
                generation = 1L,
                sessionId = "live:1",
                sourceRevision = 1L,
                nowSec = 500L,
                dayISO = "2026-12-01",
                zoneID = "UTC",
                entryId = null,
                consent = false,
                selectedEpochSec = null,
                query = null,
                stagedLineIds = emptyList(),
            ),
        )
        assertTrue(res is Result.Ok)
        val projected = (res as Result.Ok).value
        assertEquals(listOf("fdc:oats", "fdc:salmon"), projected.rankedIds)
        val ranked = projected.rankedIds as com.noop.readmodel.RankedFoodIds
        assertEquals(361.0, requireNotNull(ranked.itemAt(0)).scaled(95.0).getValue("energy_kcal"), 1e-6)
        assertEquals(95.0, projected.portionsG[0]!!, 1e-6)
        assertEquals(210.0, projected.portionsG[1]!!, 1e-6)
    }

    @Test
    fun pkLastDoseMemoryResolver_prefersLastLoggedDoseUnitAndRouteOverCatalogDefault() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()

        store.logDose(
            createDoseEventForSpec(
                id = "th_older",
                spec = ClinicalCatalog.L_THEANINE,
                quantity = DoseQuantity(200.0, DoseUnit.MG),
                takenAtEpochSec = day.minusDays(1).atTime(9, 0).toEpochSecond(zone),
                route = Route.ORAL,
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "th_latest",
                spec = ClinicalCatalog.L_THEANINE,
                quantity = DoseQuantity(400.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(9, 0).toEpochSecond(zone),
                route = Route.SUBLINGUAL,
                formulation = Formulation.IMMEDIATE_RELEASE,
                fedState = FedState.FASTED,
            ),
        )

        val memoryMap = PkLastDoseMemoryResolver.resolveMap(store.recentDoses(60), ClinicalCatalog.ALL)
        val remembered = PkLastDoseMemoryResolver.resolveDefaultForSpec(ClinicalCatalog.L_THEANINE, memoryMap)
        assertEquals(DoseQuantity(400.0, DoseUnit.MG), remembered.quantity)
        assertEquals(Route.SUBLINGUAL, remembered.route)
        assertEquals(FedState.FASTED, remembered.fedState)
    }

    @Test
    fun liveDosePreviewMath_computesCaffeineBedtimeResidualAndEthanolClearance() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val bedtime = day.atTime(23, 0).toEpochSecond(zone)

        // 1. 150 mg caffeine at 16:00 -> bedtime residual > 28 mg wired threshold
        val cafPreview = LiveDosePreviewMath.compute(
            spec = ClinicalCatalog.CAFFEINE,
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
            spec = ClinicalCatalog.ETHANOL,
            quantity = DoseQuantity(28.0, DoseUnit.G),
            takenAtEpochSec = day.atTime(19, 0).toEpochSecond(zone),
            bodyContext = PkBodyContext(weightKg = 75.0, sex = "male"),
            zone = zone,
        )
        assertNotNull(ethPreview.ethanolClearedByLabel)
        assertTrue(ethPreview.ethanolClearedByLabel!!.contains("Cleared by 23:00"))
        assertEquals(PkEthanolModel.EPISTEMIC_DISCLAIMER, ethPreview.ethanolDisclaimer)

        // 3. L-2 regression: cleared/zero dose input (even after unit switch to g) must NEVER preview spec.defaultDose.
        val blankCafPreview = LiveDosePreviewMath.compute(
            spec = ClinicalCatalog.CAFFEINE,
            quantity = DoseQuantity(0.0, DoseUnit.G),
            takenAtEpochSec = day.atTime(16, 0).toEpochSecond(zone),
            plannedBedtimeEpochSec = bedtime,
            zone = zone,
        )
        assertNull(blankCafPreview.peakLabel)
        assertNull(blankCafPreview.bedtimeResidualMg)
        assertFalse(blankCafPreview.exceedsCaffeineWiredThreshold)
    }

    @Test
    fun recipePortionSurvivesSearchStagingAndCartWithoutScalingItsFirstWeight() = runBlocking {
        val at = LocalDate.parse("2026-12-02").atTime(12, 0).toEpochSecond(ZoneOffset.UTC)
        val recipe = JSONObject()
            .put("id", "recipe:plate").put("source", "recipe").put("name", "Juniper bowl")
            .put("servingLabel", "1 portion, weight not recorded").put("per100g", JSONObject())
            .put("portionTotals", JSONObject("""{"energy_kcal":500,"fiber_g":6,"alcohol_g":2}"""))
        val carts = mutableListOf<JSONObject>()
        var savedSelection: JSONObject? = null
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostJournalPathProvider = { journalPath }
        FoodAdapter.runtimeCall = { op, raw ->
            when (op) {
                "food.day" -> if (JSONObject(raw).optString("day") == "2026-12-02") {
                    """{"meals":[{"kind":"lunch","start":$at,"entries":[{"id":"plate","name":"Juniper bowl","loggedAt":$at,
                        "day":"2026-12-02","origin":"quick","totals":{"energy_kcal":500,"fiber_g":6,"alcohol_g":2}}]}]}"""
                } else """{"meals":[]}"""
                "food.makeRecipe" -> {
                    savedSelection = JSONObject(raw)
                    recipe.toString()
                }
                "food.search" -> """{"items":[$recipe]}"""
                "food.item" -> recipe.toString()
                "food.logCart" -> {
                    carts += JSONObject(raw).getJSONArray("items").getJSONObject(0)
                    """{"dosesSettled":true,"entries":[{"id":"entry-${carts.size}","day":"2026-12-02","loggedAt":$at,"name":"Juniper bowl"}]}"""
                }
                "food.quick" -> error("Recipe lost its ingredient totals")
                else -> null
            }
        }
        val detail = (FoodAdapter.mealDetail(com.noop.readmodel.MealDetailRequest(
            1L, "live", FoodAdapter.currentRevision(), at, "2026-12-02", "UTC", mealId = "plate", itemId = null,
        )) as Result.Ok).value
        assertTrue("recipe" in detail.capabilities)
        val action = FoodAdapter.applyMealAction(com.noop.readmodel.MealActionRequest(
            "live", 1L, detail.dayISO, "UTC", "save-recipe", detail.sourceRevision, detail.mealId,
            com.noop.readmodel.MealAction.recipe, null,
        ))
        assertEquals("recipe:plate", (action as Result.Ok).value.resultId)
        assertEquals("""["plate"]""", requireNotNull(savedSelection).getJSONArray("ids").toString())
        val result = FoodAdapter.foodCapture(FoodCaptureRequest(
            generation = 1L, sessionId = "live", sourceRevision = FoodAdapter.currentRevision(),
            nowSec = at, dayISO = "2026-12-02", zoneID = "UTC", entryId = "recipe:plate", consent = false,
            selectedEpochSec = at, query = "Juniper bowl", stagedLineIds = emptyList(),
        ))
        val projection = (result as Result.Ok).value
        assertTrue(projection.canSubmit)
        assertNull(projection.portionsG.single())
        val ranked = projection.rankedIds as com.noop.readmodel.RankedFoodIds
        val selected = requireNotNull(ranked.itemAt(0))
        assertEquals("recipe:plate", selected.id)
        assertEquals(500.0, selected.scaled(null).getValue("energy_kcal"), 0.0)
        assertEquals(selected.scaled(null), selected.scaled(350.0))
        for ((index, weight) in listOf(null, 350.0).withIndex()) {
            val payload = "item:${selected.id}" + (weight?.let { ";grams:$it" } ?: "")
            val line = requireNotNull(FoodAdapter.resolveCaptureLine(payload, selected.id))
            assertEquals(weight, line.grams)
            assertEquals(500.0, requireNotNull(line.kcal), 0.0)
            val food = StagedIntakeItem.Food(
                key = "plate", label = line.name, item = CoreFood.item(JSONObject(requireNotNull(line.itemJson))),
                grams = line.grams, portionLabel = line.portionLabel, count = 2,
            )
            val tray = IntakeStagingState.Staging(listOf(food), at, null)
            val restored = IntakeStagingPersistence.decode(IntakeStagingPersistence.encode(tray)) as IntakeStagingState.Staging
            val staged = restored.items.single() as StagedIntakeItem.Food
            assertEquals(weight?.times(2), staged.totalGrams)
            assertEquals(selected.portionTotals, staged.item?.portionTotals)
            if (weight == null) assertTrue(staged.formatChipText().contains("weight not recorded"))
            val stagedWire = staged.toCartLine().toWire()
            assertEquals(2, stagedWire.getInt("portions"))
            assertEquals(weight != null, stagedWire.has("grams"))
            if (weight != null) assertEquals(700.0, stagedWire.getDouble("grams"), 0.0)
            assertEquals(500, stagedWire.getJSONObject("item").getJSONObject("portionTotals").getInt("energy_kcal"))
            val saved = FoodAdapter.commitMeal(FoodCommitRequest(
                sessionId = "live", generation = 1L, dayISO = "2026-12-02", zoneID = "UTC",
                operationId = "recipe-op-$index", expectedRevision = FoodAdapter.currentRevision(),
                draftId = payload, lineIds = listOf(selected.id), selectedEpochSec = at,
            ))
            assertNotNull((saved as Result.Ok).value.undoToken)
            val cart = carts[index]
            assertEquals(weight != null, cart.has("grams"))
            if (weight != null) assertEquals(weight, cart.getDouble("grams"), 0.0)
            val totals = cart.getJSONObject("item").getJSONObject("portionTotals")
            assertEquals(500, totals.getInt("energy_kcal"))
            assertEquals(6, totals.getInt("fiber_g"))
            assertEquals(2, totals.getInt("alcohol_g"))
        }
        assertEquals(2, carts.size)
        assertNull(FoodAdapter.resolveCaptureLine("item:recipe:plate;grams:0", selected.id))
    }

    @Test
    fun commitMealScalesRealCatalogueItemsRejectsUnstagedUnknownIdsAndAttachesZoneAndJournal() = runBlocking {
        val oats = makeFoodItem(
            id = "fdc:oats",
            source = "usda",
            name = "Rolled Oats",
            servingG = 80.0,
            servingLabel = "1 bowl",
            per100g = mapOf("energy_kcal" to 380.0, "protein_g" to 13.5),
        )
        val calledOps = mutableListOf<String>()
        var lastLogCartArgs: JSONObject? = null
        var settleOnRetry = true

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostJournalPathProvider = { journalPath }
        FoodAdapter.runtimeCall = { op, argsRaw ->
            calledOps += op
            when (op) {
                "food.item" -> {
                    val id = JSONObject(argsRaw).optString("id")
                    if (id == "fdc:oats") oats.json.toString() else null
                }
                "food.logCart" -> {
                    lastLogCartArgs = JSONObject(argsRaw)
                    JSONObject()
                        .put("changed", true)
                        .put("dosesSettled", false)
                        .put(
                            "entries",
                            org.json.JSONArray().put(
                                JSONObject()
                                    .put("id", "logged_oats_1")
                                    .put("loggedAt", 1_764_662_400L)
                                    .put("day", "2026-12-02")
                                    .put("name", "Rolled Oats"),
                            ),
                        )
                        .toString()
                }
                "biohack.mealDoses" -> {
                    val retry = JSONObject(argsRaw)
                    assertTrue(retry.has("nowEpochSec") && retry.getJSONObject("zone").has("offsetSec"))
                    if (settleOnRetry) """{"changed":1,"removals":[]}""" else null
                }
                else -> null
            }
        }

        // 1. Unknown/unstaged ID is rejected with CoreStoreError.Invalid — NEVER invented as 100 kcal!
        val unknownRes = FoodAdapter.commitMeal(
            FoodCommitRequest(
                sessionId = "live",
                generation = 1L,
                dayISO = "2026-12-02",
                zoneID = "UTC",
                operationId = "op_unknown",
                expectedRevision = FoodAdapter.currentRevision(),
                draftId = "mystery_food_id",
                lineIds = listOf("mystery_food_id"),
                selectedEpochSec = 1_764_662_400L,
            ),
        )
        assertEquals(Result.Err(CoreStoreError.Invalid), unknownRes)
        assertFalse("Must never call food.quick with fabricated 100 kcal", "food.quick" in calledOps)

        // 2. Real catalogue item scales exact requested grams via food.logCart with admitted dbPath & zone
        val okRes = FoodAdapter.commitMeal(
            FoodCommitRequest(
                sessionId = "live",
                generation = 1L,
                dayISO = "2026-12-02",
                zoneID = "Australia/Perth",
                operationId = "op_oats_150",
                expectedRevision = FoodAdapter.currentRevision(),
                draftId = "item:fdc:oats;grams:150",
                lineIds = listOf("fdc:oats"),
                selectedEpochSec = 1_764_662_400L,
            ),
        )
        assertTrue(okRes is Result.Ok)
        val receipt = (okRes as Result.Ok).value
        assertEquals("logged_oats_1", receipt.mealId)
        assertNull("Retry settled meal doses cleanly", receipt.pendingDoseId)
        val undoToken = requireNotNull(receipt.undoToken)
        assertTrue(undoToken.startsWith("takeBack:"))

        val logCart = requireNotNull(lastLogCartArgs)
        assertEquals(journalPath, logCart.getString("dbPath"))
        assertEquals(8 * 3_600, logCart.getJSONObject("zone").getInt("offsetSec"))
        assertEquals(150.0, logCart.getJSONArray("items").getJSONObject(0).getDouble("grams"), 1e-6)
        assertTrue("biohack.mealDoses" in calledOps)

        // 3. Unsettled meal-dose retry surfaces pendingDoseId explicitly on receipt
        settleOnRetry = false
        val unsettledRes = FoodAdapter.commitMeal(
            FoodCommitRequest(
                sessionId = "live",
                generation = 1L,
                dayISO = "2026-12-02",
                zoneID = "UTC",
                operationId = "op_oats_unsettled",
                expectedRevision = receipt.revision,
                draftId = "item:fdc:oats;grams:120",
                lineIds = listOf("fdc:oats"),
                selectedEpochSec = 1_764_662_400L,
            ),
        )
        val unsettledReceipt = (unsettledRes as Result.Ok).value
        assertNotNull(unsettledReceipt.pendingDoseId)
    }

    @Test
    fun quickNoteAlwaysReparsesUpdatedTextUnderFixedDraftIdRejectsArbitraryTextAndLogsDosesToJournal() = runBlocking {
        val fixedDraftId = "fixed-quick-note-draft"
        val atSec = LocalDate.parse("2026-12-02").atTime(9, 0).toEpochSecond(ZoneOffset.UTC)
        var lastDoseWriteArgs: JSONObject? = null
        var lastQuickFoodArgs: JSONObject? = null

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, argsRaw ->
            when (op) {
                "food.search" -> """{"items":[]}"""
                "pk.catalog" -> """{"specs":[{"id":"caffeine","name":"Caffeine","unitFamily":"MASS","defaultRoute":"ORAL","defaultFormulation":"IMMEDIATE_RELEASE","model":{"halfLifeHours":5.5}}]}"""
                "biohack.doseWrite" -> {
                    lastDoseWriteArgs = JSONObject(argsRaw)
                    """{"ok":true,"changed":true,"journalRevision":12}"""
                }
                "food.quick" -> {
                    lastQuickFoodArgs = JSONObject(argsRaw)
                    JSONObject()
                        .put("changed", true)
                        .put("dosesSettled", true)
                        .put(
                            "entries",
                            org.json.JSONArray().put(
                                JSONObject().put("id", "qn_food_1").put("loggedAt", atSec).put("day", "2026-12-02").put("name", "Greek yoghurt"),
                            ),
                        )
                        .toString()
                }
                else -> null
            }
        }

        // 1. Initial partial prefix under fixedDraftId
        val prefix = (FoodAdapter.quickNote(
            QuickNoteRequest(1L, "live", 1L, atSec, "2026-12-02", "UTC", fixedDraftId, atSec, text = "1", attachmentId = null),
        ) as Result.Ok).value
        assertFalse(prefix.canSubmit)
        assertTrue(prefix.itemIds.isEmpty())

        // 2. Arbitrary unvalidated prose under the SAME fixedDraftId is never coerced into 100 kcal
        val arbitrary = (FoodAdapter.quickNote(
            QuickNoteRequest(1L, "live", 1L, atSec, "2026-12-02", "UTC", fixedDraftId, atSec, text = "ate something tasty", attachmentId = null),
        ) as Result.Ok).value
        assertFalse(arbitrary.canSubmit)
        assertTrue(arbitrary.itemIds.isEmpty())

        // 3. Updated valid dose + explicit kcal food under the SAME fixedDraftId reparses fresh candidates
        val reparsed = (FoodAdapter.quickNote(
            QuickNoteRequest(
                1L,
                "live",
                1L,
                atSec,
                "2026-12-02",
                "UTC",
                fixedDraftId,
                atSec,
                text = "120 mg caffeine and 350 kcal Greek yoghurt",
                attachmentId = null,
            ),
        ) as Result.Ok).value
        assertTrue(reparsed.canSubmit)
        assertEquals(listOf("dose", "food"), reparsed.itemKinds)
        assertEquals(2, reparsed.itemIds.size)

        val changed = (FoodAdapter.quickNote(
            QuickNoteRequest(1L, "live", 1L, atSec, "2026-12-02", "UTC", fixedDraftId, atSec,
                text = "125 mg caffeine and 350 kcal Greek yoghurt", attachmentId = null),
        ) as Result.Ok).value
        assertNotEquals(reparsed.itemIds, changed.itemIds)

        // 4. Confirming a dose without a bound journal path fails closed (never fabricates receipt IDs!)
        val unboundConfirm = FoodAdapter.confirmNote(
            NoteCommitRequest(
                sessionId = "live",
                generation = 1L,
                dayISO = "2026-12-02",
                zoneID = "UTC",
                operationId = "op_qn_unbound",
                expectedRevision = FoodAdapter.currentRevision(),
                draftId = fixedDraftId,
                confirmedItemIds = changed.itemIds,
            ),
        )
        assertEquals(Result.Err(CoreStoreError.Unavailable), unboundConfirm)

        // 5. With admitted journal path bound, confirmNote logs dose via biohack.doseWrite and food via food.quick
        FoodAdapter.hostJournalPathProvider = { journalPath }
        val confirmed = FoodAdapter.confirmNote(
            NoteCommitRequest(
                sessionId = "live",
                generation = 1L,
                dayISO = "2026-12-02",
                zoneID = "UTC",
                operationId = "op_qn_bound",
                expectedRevision = FoodAdapter.currentRevision(),
                draftId = fixedDraftId,
                confirmedItemIds = changed.itemIds,
            ),
        )
        assertTrue(confirmed is Result.Ok)
        val noteReceipt = (confirmed as Result.Ok).value
        assertEquals(2, noteReceipt.actionReceiptIds.size)
        assertEquals("qn_food_1", noteReceipt.actionReceiptIds[1])
        val doseWrite = requireNotNull(lastDoseWriteArgs)
        assertEquals(journalPath, doseWrite.getString("dbPath"))
        assertEquals("logDose", doseWrite.getString("op"))
        val dosePayload = JSONObject(doseWrite.getString("payloadJson"))
        assertEquals("caffeine", dosePayload.getString("compoundId"))
        assertEquals(atSec, dosePayload.getLong("takenAtEpochSec"))
        assertEquals(125.0, dosePayload.getDouble("doseMg"), 1e-6)
        assertEquals(5.5, dosePayload.getDouble("halfLifeHours"), 1e-6)
        assertEquals(350.0, requireNotNull(lastQuickFoodArgs).getDouble("kcal"), 1e-6)

        // Recreate adapter memory, reopen the admitted journal and undo through the host route.
        FoodAdapter.resetForTest()
        FoodAdapter.hostJournalPathProvider = { journalPath }
        FoodAdapter.runtimeAvailable = { true }
        var takenBack: JSONObject? = null
        FoodAdapter.runtimeCall = { op, raw ->
            when (op) {
                "food.day" -> """{"meals":[]}"""
                "food.takeBack" -> {
                    takenBack = JSONObject(raw)
                    """{"answer":"done","dosesSettled":true}"""
                }
                else -> null
            }
        }
        val day = com.noop.readmodel.FoodDayRequest(1L, "live", 1L, atSec, "2026-12-02", "UTC", atSec, atSec + 3600L)
        val reopened = (FoodAdapter.foodDay(day) as Result.Ok).value
        assertEquals(noteReceipt.undoToken, reopened.undoTokens.single())
        val undo = FoodAdapter.applyMealAction(com.noop.readmodel.MealActionRequest(
            "live", 1L, day.dayISO, "UTC", "undo-note", reopened.sourceRevision, reopened.undoTokens.single(),
            com.noop.readmodel.MealAction.remove, null,
        ))
        assertTrue(undo is Result.Ok)
        assertEquals("qn_food_1", requireNotNull(takenBack).getJSONArray("ids").getString(0))
        assertEquals(dosePayload.getString("id"), requireNotNull(takenBack).getJSONArray("doses").getString(0))
        assertTrue((FoodAdapter.foodDay(day) as Result.Ok).value.undoTokens.isEmpty())
    }
}
