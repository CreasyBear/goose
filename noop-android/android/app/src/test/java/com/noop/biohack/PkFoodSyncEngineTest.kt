package com.noop.biohack

import android.app.Application
import com.noop.BuildConfig
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * RC-H10 Lane 2 unit tests for [PkFoodSyncEngine]:
 * - 0-tap extraction from `CoreFood.Entry` (`alcohol_g` -> `FOOD_LOG_MEASURED`, beverages -> `FOOD_LOG_ESTIMATED`)
 * - Idempotency (repeated calls create 0 duplicates and perform 0 redundant updates)
 * - `pk_food_suppressions` respect after user `deleteDose`
 * - `±30 min` (`1800 s`) manual & schedule overlap deduplication (same canonical compound only)
 * - `user_modified = 1` edit lock preservation
 * - Orphan removal when an unmodified meal is deleted from `CoreFood`
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class PkFoodSyncEngineTest {

    private val day = LocalDate.of(2026, 12, 1)
    private val dayKey = day.toString()
    private val zone = ZoneOffset.UTC

    private fun foodEntry(
        id: String,
        hour: Int,
        min: Int,
        name: String,
        brand: String? = null,
        grams: Double? = null,
        alcoholGrams: Double? = null,
    ): CoreFood.Entry = CoreFood.Entry(
        id = id,
        loggedAt = day.atTime(hour, min).toEpochSecond(zone),
        day = dayKey,
        meal = "meal",
        foodId = null,
        name = name,
        brand = brand,
        grams = grams,
        portionLabel = null,
        totals = buildMap {
            if (alcoholGrams != null) put("alcohol_g", alcoholGrams)
        },
        per100g = null,
        origin = "search",
        healthId = null,
    )

    private fun runAgainstBothStores(block: (BiohackStore) -> Unit) {
        block(InMemoryBiohackStore())
        val ctx = RuntimeEnvironment.getApplication()
        val sqlite = SqliteBiohackStore(ctx, "food_sync_${UUID.randomUUID()}.sqlite")
        try {
            block(sqlite)
        } finally {
            sqlite.close()
        }
    }

    @Test
    fun `0-tap reconcile extracts ethanol and caffeine idempotently and skips decaf`() = runAgainstBothStores { store ->
        val entries = listOf(
            foodEntry("e1", 8, 15, "Espresso (double)", grams = 56.6),
            foodEntry("e2", 10, 0, "Decaf Latte", grams = 300.0),
            foodEntry("e3", 20, 15, "2 x Craft IPA", grams = 710.0, alcoholGrams = 28.0),
            foodEntry("e4", 21, 0, "Chicken Salad", grams = 350.0),
        )

        val first = PkFoodSyncEngine.reconcileDay(dayKey, entries, store, zone)
        assertEquals(2, first.insertedCount)
        assertEquals(0, first.updatedCount)
        assertEquals(0, first.deletedOrphanCount)

        val caff = store.findDoseByExternalRef("food:e1:caffeine")
        assertNotNull(caff)
        assertEquals(DoseSourceKind.FOOD_LOG_ESTIMATED, caff!!.sourceKind)
        assertEquals(119.992, caff.doseAmount, 0.2)
        assertEquals(DoseUnit.MG, caff.doseUnit)

        val eth = store.findDoseByExternalRef("food:e3:ethanol")
        assertNotNull(eth)
        assertEquals(DoseSourceKind.FOOD_LOG_MEASURED, eth!!.sourceKind)
        assertEquals(28.0, eth.doseAmount, 1e-6)
        assertEquals(DoseUnit.G, eth.doseUnit)
        assertEquals(28_000.0, eth.doseMg, 1e-6)

        // Second pass is 100% idempotent (0 inserts, 0 updates, 0 deletes)
        val second = PkFoodSyncEngine.reconcileDay(dayKey, entries, store, zone)
        assertEquals(0, second.insertedCount)
        assertEquals(0, second.updatedCount)
        assertEquals(0, second.deletedOrphanCount)
        assertEquals(2, store.listAllDoses().size)
    }

    @Test
    fun `manual overlap within plus-minus 30 min dedupes same canonical compound without blocking other compounds`() =
        runAgainstBothStores { store ->
            val manualTs = day.atTime(8, 30).toEpochSecond(zone)
            // Log manual dose with alias "coffee" (resolves to canonical "caffeine")
            store.logDose(
                DoseEvent(
                    id = "manual_coffee_am",
                    compoundId = "coffee",
                    compoundName = "Coffee",
                    doseMg = 120.0,
                    takenAtEpochSec = manualTs,
                    halfLifeHours = 5.5,
                    sourceKind = DoseSourceKind.MANUAL,
                ),
            )

            val entries = listOf(
                // Exactly 30 min earlier (08:00 -> 1800s diff): MUST be skipped!
                foodEntry("e_overlap_exact", 8, 0, "Brewed Coffee", grams = 240.0),
                // 31 min later (09:01 -> 1860s diff): MUST be inserted!
                foodEntry("e_outside", 9, 1, "Matcha Latte", grams = 240.0),
                // Different compound (ethanol) at exact same minute (08:30): MUST NOT be blocked by caffeine!
                foodEntry("e_diff_compound", 8, 30, "Mimosa", grams = 200.0, alcoholGrams = 12.0),
            )

            val res = PkFoodSyncEngine.reconcileDay(dayKey, entries, store, zone)
            assertEquals(1, res.skippedManualOverlapCount)
            assertEquals(2, res.insertedCount)
            assertNull(store.findDoseByExternalRef("food:e_overlap_exact:caffeine"))
            assertNotNull(store.findDoseByExternalRef("food:e_outside:caffeine"))
            assertNotNull(store.findDoseByExternalRef("food:e_diff_compound:ethanol"))
        }

    @Test
    fun `food dose logged first is dropped when a manual dose overlaps later unless it has a note`() =
        runAgainstBothStores { store ->
            val coffee = foodEntry("e_first", 8, 0, "Brewed Coffee", grams = 240.0)
            val noted = foodEntry("e_noted", 12, 0, "Brewed Coffee", grams = 240.0)
            PkFoodSyncEngine.reconcileDay(dayKey, listOf(coffee, noted), store, zone)
            val notedDose = store.findDoseByExternalRef("food:e_noted:caffeine")!!
            store.insertDoseNote(DoseSessionNote("N", notedDose.id, notedDose.takenAtEpochSec, text = "Focused"))
            for (hour in listOf(8, 12)) {
                store.logDose(DoseEvent("manual_$hour", "caffeine", "Coffee", 100.0,
                    day.atTime(hour, 0).toEpochSecond(zone), 5.5, sourceKind = DoseSourceKind.MANUAL))
            }
            PkFoodSyncEngine.reconcileDay(dayKey, listOf(coffee, noted), store, zone)
            assertNull(store.findDoseByExternalRef("food:e_first:caffeine"))
            assertNotNull(store.findDoseByExternalRef("food:e_noted:caffeine"))
        }

    @Test
    fun `deleted food dose stays suppressed, user_modified dose stays locked, and deleted meal removes unmodified orphan`() =
        runAgainstBothStores { store ->
            val entries = listOf(
                foodEntry("e_keep_edit", 8, 15, "Brewed Coffee", grams = 240.0),
                foodEntry("e_delete_pk", 13, 0, "Cold Brew", grams = 200.0),
                foodEntry("e_delete_meal", 19, 30, "Red Wine", grams = 150.0, alcoholGrams = 15.0),
            )
            assertEquals(3, PkFoodSyncEngine.reconcileDay(dayKey, entries, store, zone).insertedCount)

            // 1. User edits e_keep_edit (96 mg -> 150 mg): locks user_modified = 1
            val editedTarget = store.findDoseByExternalRef("food:e_keep_edit:caffeine")!!
            store.updateDose(editedTarget.copy(doseMg = 150.0, doseAmount = 150.0))

            // 2. User deletes e_delete_pk from Dose Detail: suppresses externalRefId
            val deleteTarget = store.findDoseByExternalRef("food:e_delete_pk:caffeine")!!
            assertTrue(store.deleteDose(deleteTarget.id))

            // 3. User edits e_keep_edit grams in CoreFood AND removes e_delete_meal from CoreFood
            val nextEntries = listOf(
                foodEntry("e_keep_edit", 8, 15, "Brewed Coffee", grams = 350.0),
                foodEntry("e_delete_pk", 13, 0, "Cold Brew", grams = 200.0),
            )
            val sync = PkFoodSyncEngine.reconcileDay(dayKey, nextEntries, store, zone)

            assertEquals(1, sync.skippedUserModifiedCount)
            assertEquals(1, sync.skippedSuppressedCount)
            assertEquals(1, sync.deletedOrphanCount)
            assertEquals(0, sync.insertedCount)

            // Verify user_modified dose kept 150 mg
            assertEquals(150.0, store.findDoseByExternalRef("food:e_keep_edit:caffeine")!!.doseAmount, 1e-6)
            // Verify suppressed dose never resurrected
            assertNull(store.findDoseByExternalRef("food:e_delete_pk:caffeine"))
            // Verify deleted meal orphan was removed
            assertNull(store.findDoseByExternalRef("food:e_delete_meal:ethanol"))

            // 4. Even if e_keep_edit meal is later deleted from CoreFood, user_modified = 1 row is preserved!
            val afterAllDeleted = PkFoodSyncEngine.reconcileDay(dayKey, emptyList(), store, zone)
            assertEquals(0, afterAllDeleted.deletedOrphanCount)
            assertNotNull(store.findDoseByExternalRef("food:e_keep_edit:caffeine"))
            assertEquals(PkCompoundCatalog.CAFFEINE.id, store.findDoseByExternalRef("food:e_keep_edit:caffeine")!!.compoundId)
        }

    @Test
    fun `demo scenario food-sync rows survive live CoreFood orphan cleanup in demo builds while real orphans are still deleted`() =
        runAgainstBothStores { store ->
            val seeded = listOf(
                foodEntry(DemoPkScenarios.SCENARIO_A_ESPRESSO_ENTRY_ID, 8, 15, "Espresso (double)", grams = 56.6),
                foodEntry(DemoPkScenarios.SCENARIO_B_IPA_ENTRY_ID, 20, 15, "2 x Craft IPA", grams = 710.0, alcoholGrams = 28.0),
                foodEntry("regular_meal_1", 19, 30, "Red Wine", grams = 150.0, alcoholGrams = 15.0),
            )
            assertEquals(3, PkFoodSyncEngine.reconcileDay(dayKey, seeded, store, zone).insertedCount)

            val livePass = PkFoodSyncEngine.reconcileDay(dayKey, emptyList(), store, zone)

            // Regular meal orphan MUST always be deleted.
            assertNull(store.findDoseByExternalRef("food:regular_meal_1:ethanol"))
            if (BuildConfig.ENABLE_DEMO) {
                assertEquals(1, livePass.deletedOrphanCount)
                assertNotNull(store.findDoseByExternalRef("food:${DemoPkScenarios.SCENARIO_A_ESPRESSO_ENTRY_ID}:caffeine"))
                assertNotNull(store.findDoseByExternalRef("food:${DemoPkScenarios.SCENARIO_B_IPA_ENTRY_ID}:ethanol"))
            } else {
                assertEquals(3, livePass.deletedOrphanCount)
                assertNull(store.findDoseByExternalRef("food:${DemoPkScenarios.SCENARIO_A_ESPRESSO_ENTRY_ID}:caffeine"))
                assertNull(store.findDoseByExternalRef("food:${DemoPkScenarios.SCENARIO_B_IPA_ENTRY_ID}:ethanol"))
            }
        }

    @Test
    fun `P0-5 reconcileDay is strictly read-before-write with zero store writes when unchanged`() =
        runAgainstBothStores { backing ->
            val upsertCalls = AtomicInteger(0)
            val deleteOrphanCalls = AtomicInteger(0)
            val countingStore = object : BiohackStore by backing {
                override fun upsertFoodDerivedDose(event: DoseEvent): FoodDoseUpsertStatus {
                    upsertCalls.incrementAndGet()
                    return backing.upsertFoodDerivedDose(event)
                }

                override fun deleteOrphanFoodDoses(
                    dayStartEpochSec: Long,
                    dayEndEpochSec: Long,
                    activeExternalRefs: Set<String>,
                    removedFoodIds: Set<String>?,
                ): Int {
                    deleteOrphanCalls.incrementAndGet()
                    return backing.deleteOrphanFoodDoses(dayStartEpochSec, dayEndEpochSec, activeExternalRefs, removedFoodIds)
                }
            }

            // 0. Empty day with zero existing food doses -> ZERO writes, ZERO deleteOrphanFoodDoses calls!
            val emptyPass = PkFoodSyncEngine.reconcileDay(dayKey, emptyList(), countingStore, zone)
            assertEquals(0, emptyPass.insertedCount)
            assertEquals(0, emptyPass.deletedOrphanCount)
            assertEquals(0, upsertCalls.get())
            assertEquals(0, deleteOrphanCalls.get())

            // 1. Initial sync inserts 2 derived doses and skips deleteOrphanFoodDoses (zero orphans exist)
            val entries = listOf(
                foodEntry("e_caff", 8, 15, "Espresso (double)", grams = 56.6),
                foodEntry("e_eth", 20, 15, "Red Wine", grams = 150.0, alcoholGrams = 15.0),
            )
            val first = PkFoodSyncEngine.reconcileDay(dayKey, entries, countingStore, zone)
            assertEquals(2, first.insertedCount)
            assertEquals(2, upsertCalls.get())
            assertEquals(0, deleteOrphanCalls.get())

            // 2. Re-running with unchanged meals MUST perform ZERO upserts and ZERO orphan delete writes!
            upsertCalls.set(0)
            deleteOrphanCalls.set(0)
            val second = PkFoodSyncEngine.reconcileDay(dayKey, entries, countingStore, zone)
            assertEquals(0, second.insertedCount)
            assertEquals(0, second.updatedCount)
            assertEquals(0, second.deletedOrphanCount)
            assertEquals("Expected zero upsertFoodDerivedDose writes on unchanged pass", 0, upsertCalls.get())
            assertEquals("Expected zero deleteOrphanFoodDoses writes on unchanged pass", 0, deleteOrphanCalls.get())

            // 3. Removing one meal triggers exactly 1 orphan delete call and removes the orphan
            val removedOne = PkFoodSyncEngine.reconcileDay(dayKey, listOf(entries.first()), countingStore, zone)
            assertEquals(1, removedOne.deletedOrphanCount)
            assertEquals(1, deleteOrphanCalls.get())
            assertNull(backing.findDoseByExternalRef("food:e_eth:ethanol"))

            // 4. Subsequent pass after orphan cleanup is again zero-write
            upsertCalls.set(0)
            deleteOrphanCalls.set(0)
            val afterCleanup = PkFoodSyncEngine.reconcileDay(dayKey, listOf(entries.first()), countingStore, zone)
            assertEquals(0, afterCleanup.deletedOrphanCount)
            assertEquals(0, upsertCalls.get())
            assertEquals(0, deleteOrphanCalls.get())
        }

    @Test
    fun `P0-5 PkSnapshotLoader reads each food day once per pass via readFoodDaySnapshot without double meal queries`() =
        runBlocking {
            val store = InMemoryBiohackStore()
            val snapshotReadCounts = linkedMapOf<String, Int>()
            val mealEpochFallbackCalls = AtomicInteger(0)
            val rev = AtomicInteger(1)
            val espresso = PkFoodSyncEngine.toFoodLogEntryInput(
                foodEntry("e_snap", 8, 30, "Espresso (double)", grams = 56.6),
            )!!

            val telemetry = object : PkTelemetrySource {
                override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
                override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> {
                    mealEpochFallbackCalls.incrementAndGet()
                    return emptyList()
                }
                override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
                override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
                override fun foodReconcileRevisionToken(): String = "scope:${rev.get()}"
                override fun readFoodDaySnapshot(dayKey: String): PkFoodDaySnapshot {
                    snapshotReadCounts[dayKey] = (snapshotReadCounts[dayKey] ?: 0) + 1
                    return if (dayKey == this@PkFoodSyncEngineTest.dayKey) {
                        PkFoodDaySnapshot(entries = listOf(espresso), mealEpochsSec = listOf(espresso.loggedAtEpochSec))
                    } else {
                        PkFoodDaySnapshot(entries = emptyList(), mealEpochsSec = emptyList())
                    }
                }
            }

            val loader = PkSnapshotLoader(store = store, telemetry = telemetry)
            val snap = loader.load24hSnapshot(day = day, zone = zone)

            assertEquals("Expected zero fallback readMealEpochsForDays calls", 0, mealEpochFallbackCalls.get())
            assertEquals("Expected single readFoodDaySnapshot for target day", 1, snapshotReadCounts[dayKey])
            assertEquals("Expected single readFoodDaySnapshot for previous day", 1, snapshotReadCounts[day.minusDays(1).toString()])
            assertTrue("Expected reconciled caffeine curve in snapshot", snap.curvesByCompoundId.containsKey(PkCompoundCatalog.CAFFEINE.id))
            assertEquals(1, snap.multiCompoundChart.series.size)
            assertTrue("Expected meal epoch reused from single snapshot read", snap.mealEpochsSec.contains(espresso.loggedAtEpochSec))
        }
}
