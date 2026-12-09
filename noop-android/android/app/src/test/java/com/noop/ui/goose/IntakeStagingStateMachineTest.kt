package com.noop.ui.goose


import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.IntakeStagingPersistence
import com.noop.ui.biohack.IntakeStagingPhase
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.today.PkStackBundleResolver
import com.noop.ui.today.stackRecipe
import com.noop.ui.trends.ioDispatcher
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.isFoodDerived
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.Route
import com.noop.core.CoreFood
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class IntakeStagingStateMachineTest {

    private class FakeIntakeFoodBackend : IntakeFoodBackend {
        val entriesById = LinkedHashMap<String, CoreFood.Entry>()
        private var nextId = 1

        override fun logCart(
            lines: List<CoreFood.CartLine>,
            atEpochSec: Long,
            mealSlot: String?,
            origin: String,
        ): List<CoreFood.Entry> {
            val day = java.time.Instant.ofEpochSecond(atEpochSec)
                .atZone(ZoneOffset.UTC)
                .toLocalDate()
                .toString()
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
            val day = java.time.Instant.ofEpochSecond(atEpochSec)
                .atZone(ZoneOffset.UTC)
                .toLocalDate()
                .toString()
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
                grams = 240.0,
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

        override fun entriesForDay(dayKey: String): List<CoreFood.Entry> =
            entriesById.values.filter { it.day == dayKey }
    }

    @Test fun restoredNamedTraySavesOnlyCheckedMembersAndUndoesOnlyTheirStock() = runBlocking {
        val store = InMemoryBiohackStore()
        val cafe = PkCompoundCatalog.CAFFEINE
        val tea = PkCompoundCatalog.L_THEANINE
        val entries = listOf(cafe, tea).map { spec ->
            StagedIntakeItem.Dose(spec.id, spec, spec.name, spec.defaultDose)
        }
        PkStackBundleResolver.saveCustomStackFromStagedDoses("Test stack", entries, store, 42)
        val bundle = PkStackBundleResolver.resolveBundles(emptyList(), store.listPresets(), emptyList(), listOf(cafe, tea)).single()
        val first = bundle.items.first { it.compoundSpec.id == tea.id }.stagedDose
        val day = LocalDate.of(2026, 12, 1)
        val at = day.atTime(8, 0).toEpochSecond(ZoneOffset.UTC)
        val staged = IntakeStagingReducer.stageAll(IntakeStagingState.Empty, listOf(first), at)
        val stepped = IntakeStagingReducer.stepItemCount(staged, first.key, 1)
        val restored = IntakeStagingPersistence.decode(IntakeStagingPersistence.encode(stepped))
        val food = FakeIntakeFoodBackend()
        store.upsertInventory(PkInventoryItem(tea.id, "mg", 1000.0))
        val receipt = IntakeCommitExecutor.commit(restored.stagedItems, at, day.toString(), null, store, food,
            ZoneOffset.UTC, nowEpochMs = 1000, ioDispatcher = Dispatchers.Unconfined)
        val dose = store.listAllDoses().single()
        assertEquals("Test stack", receipt.summaryLabel)
        assertEquals(listOf(dose.id), dose.stack!!.memberIds)
        assertEquals(first.quantity.amount * 2, dose.doseAmount, 0.0)
        assertEquals(bundle.items.first().stagedDose.stackRecipe, dose.stack!!.recipe)
        val replay = IntakeCommitExecutor.commit(restored.stagedItems, at, day.toString(), null, store, food,
            ZoneOffset.UTC, nowEpochMs = 1030, ioDispatcher = Dispatchers.Unconfined)
        assertEquals("Already logged", replay.summaryLabel)
        assertTrue(replay.insertedDoseIds.isEmpty())
        assertTrue(receipt.undo(nowEpochMs = 1500) is IntakeUndoResult.Undone)
        assertTrue(store.listAllDoses().isEmpty())
        assertEquals(1000.0, store.getInventory(tea.id)!!.remainingAmount, 0.0)
    }

    @Test
    fun invInt02_03_threeTapsOnLTheanineProduceZeroStagingWritesAndExactlyOneCommittedDose() = runBlocking {
        val store = InMemoryBiohackStore()
        val foodBackend = FakeIntakeFoodBackend()
        val day = LocalDate.of(2026, 12, 1)
        val takenAt = day.atTime(9, 0).atZone(ZoneOffset.UTC).toEpochSecond()

        val lTheanine = StagedIntakeItem.Dose(
            key = "dose:preset_l_theanine",
            compoundSpec = PkCompoundCatalog.L_THEANINE,
            label = "L-Theanine",
            quantity = DoseQuantity(200.0, DoseUnit.MG),
        )

        var state: IntakeStagingState = IntakeStagingState.Empty
        assertEquals(IntakeStagingPhase.EMPTY, state.phase)
        assertEquals(0, state.stagedItems.size)

        // Tap 1: 0 -> 1 staged (0 DB writes)
        state = IntakeStagingReducer.toggleStage(state, lTheanine, takenAt)
        assertEquals(IntakeStagingPhase.STAGING, state.phase)
        assertEquals(1, state.stagedItems.size)
        assertEquals(0, store.listAllDoses().size)

        // Tap 2: 1 -> 0 staged (toggles OFF — never duplicates!)
        state = IntakeStagingReducer.toggleStage(state, lTheanine, takenAt)
        assertEquals(IntakeStagingPhase.EMPTY, state.phase)
        assertEquals(0, state.stagedItems.size)
        assertEquals(0, store.listAllDoses().size)

        // Tap 3: 0 -> 1 staged (still 0 DB writes!)
        state = IntakeStagingReducer.toggleStage(state, lTheanine, takenAt)
        assertEquals(IntakeStagingPhase.STAGING, state.phase)
        assertEquals(1, state.stagedItems.size)
        assertEquals("Log 1 Dose", IntakeStagingReducer.formatPrimaryCtaLabel(state.stagedItems))
        assertEquals(0, store.listAllDoses().size)

        // Explicit commit transitions Staging -> Committing -> Committed and writes EXACTLY 1 DoseEvent
        val committing = IntakeStagingReducer.beginCommit(state)
        assertEquals(IntakeStagingPhase.COMMITTING, committing.phase)
        // Re-entrancy guard: taps during Committing are ignored
        assertEquals(committing, IntakeStagingReducer.toggleStage(committing, lTheanine, takenAt))

        val receipt = IntakeCommitExecutor.commit(
            items = committing.stagedItems,
            takenAtEpochSec = takenAt,
            dayKey = day.toString(),
            mealSlot = null,
            biohackStore = store,
            foodBackend = foodBackend,
            zone = ZoneOffset.UTC,
            nowEpochMs = 1_000_000L,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val committed = IntakeStagingReducer.markCommitted(committing, receipt)
        assertEquals(IntakeStagingPhase.COMMITTED, committed.phase)
        assertEquals(1, store.listAllDoses().size)
        val persisted = store.listAllDoses().single()
        assertEquals(PkCompoundCatalog.L_THEANINE.id, persisted.compoundId)
        assertEquals(200.0, persisted.doseMg, 1e-6)
        assertEquals(listOf(persisted.id), receipt.insertedDoseIds)
    }

    @Test
    fun invInt03_explicitStepperScalesDoseAndRemovesAtZeroWithoutDbWrites() {
        val takenAt = LocalDate.of(2026, 12, 1).atTime(8, 0).atZone(ZoneOffset.UTC).toEpochSecond()
        val theanine = StagedIntakeItem.Dose(
            key = "dose:theanine",
            compoundSpec = PkCompoundCatalog.L_THEANINE,
            label = "L-Theanine",
            quantity = DoseQuantity(200.0, DoseUnit.MG),
        )
        var state = IntakeStagingReducer.toggleStage(IntakeStagingState.Empty, theanine, takenAt)
        state = IntakeStagingReducer.stepItemCount(state, theanine.key, +1)
        val scaled = state.stagedItems.single() as StagedIntakeItem.Dose
        assertEquals(2, scaled.count)
        assertEquals(400.0, scaled.totalQuantity.amount, 1e-6)

        // Progressive disclosure edit in memory
        state = IntakeStagingReducer.updateDoseItem(state, theanine.key) {
            it.copy(fedState = FedState.FASTED, note = "Pre-focus")
        }
        val edited = state.stagedItems.single() as StagedIntakeItem.Dose
        assertEquals(FedState.FASTED, edited.fedState)
        assertEquals("Pre-focus", edited.note)

        // Step down 2 -> 1 -> 0 removes chip cleanly to Empty
        state = IntakeStagingReducer.stepItemCount(state, theanine.key, -1)
        assertEquals(1, state.stagedItems.single().count)
        state = IntakeStagingReducer.stepItemCount(state, theanine.key, -1)
        assertEquals(IntakeStagingState.Empty, state)
    }

    @Test
    fun invInt04_05_mixedFoodDoseInventoryCommitAndUndoRestoresExactPreCommitState() = runBlocking {
        val store = InMemoryBiohackStore()
        val foodBackend = FakeIntakeFoodBackend()
        val day = LocalDate.of(2026, 12, 1)
        val takenAt = day.atTime(8, 30).atZone(ZoneOffset.UTC).toEpochSecond()

        // Pre-commit state: Tirzepatide vial preset + mL inventory + L-Theanine mg inventory + existing override
        val vialPreset = PkPreset(
            id = "p_tirz",
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
            label = "Tirz 2.5mg · 50u",
            mode = PkPresetMode.VIAL_RECONSTITUTION,
            vialMg = 10.0,
            diluentMl = 2.0,
            defaultCountOrDose = 2.5,
            unit = DoseUnit.MG,
        )
        store.upsertPreset(vialPreset)

        val preTirzInv = PkInventoryItem(
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
            unitLabel = "mL",
            remainingAmount = 1.75,
            lowThreshold = 0.5,
            updatedAtEpochSec = 100L,
        )
        // Intentionally low L-Theanine inventory that will clamp at 0.0 during commit to verify byte-identical restore!
        val preTheanineInv = PkInventoryItem(
            compoundId = PkCompoundCatalog.L_THEANINE.id,
            unitLabel = "mg",
            remainingAmount = 120.0,
            lowThreshold = 200.0,
            updatedAtEpochSec = 100L,
        )
        store.upsertInventory(preTirzInv)
        store.upsertInventory(preTheanineInv)

        val preOverride = PkCompoundOverride(
            compoundId = PkCompoundCatalog.L_THEANINE.id,
            overrideHalfLifeHours = 1.5,
            note = "Baseline",
            updatedAtEpochSec = 100L,
        )
        store.upsertCompoundOverride(preOverride)

        val coffeeItem = CoreFood.Item(
            json = JSONObject().put("id", "bls_coffee").put("name", "Filter Coffee"),
            id = "bls_coffee",
            source = "bls",
            name = "Filter Coffee",
            brand = null,
            servingG = 240.0,
            servingLabel = "1 mug",
            per100g = mapOf("energy_kcal" to 2.0),
            barcode = null,
        )
        val stagedFood = StagedIntakeItem.Food(
            key = "food:item:bls_coffee",
            label = "Filter Coffee",
            item = coffeeItem,
            grams = 240.0,
            portionLabel = "1 mug",
            origin = "search",
        )
        val stagedTheanine = StagedIntakeItem.Dose(
            key = "dose:theanine",
            compoundSpec = PkCompoundCatalog.L_THEANINE,
            label = "L-Theanine",
            quantity = DoseQuantity(200.0, DoseUnit.MG),
            overrideHalfLifeHours = 2.2,
        )
        val stagedTirz = StagedIntakeItem.Dose(
            key = "dose:sched:tirz",
            compoundSpec = PkCompoundCatalog.TIRZEPATIDE_SC,
            label = "Tirzepatide",
            quantity = DoseQuantity(2.5, DoseUnit.MG),
            route = Route.SUBCUTANEOUS,
            scheduleId = "sched_tirz",
            scheduleSlotKey = "sched:sched_tirz:2026-12-01",
            sourceKind = DoseSourceKind.SCHEDULE,
            isInjectableOrVial = true,
        )

        var state: IntakeStagingState = IntakeStagingState.Empty
        state = IntakeStagingReducer.toggleStage(state, stagedFood, takenAt)
        state = IntakeStagingReducer.toggleStage(state, stagedTheanine, takenAt)
        state = IntakeStagingReducer.toggleStage(state, stagedTirz, takenAt)
        assertEquals("Log Meal & 2 Doses", IntakeStagingReducer.formatPrimaryCtaLabel(state.stagedItems))

        val committedAtMs = 5_000_000L
        val committing = IntakeStagingReducer.beginCommit(state)
        val receipt = IntakeCommitExecutor.commit(
            items = committing.stagedItems,
            takenAtEpochSec = takenAt,
            dayKey = day.toString(),
            mealSlot = "breakfast",
            biohackStore = store,
            foodBackend = foodBackend,
            zone = ZoneOffset.UTC,
            nowEpochMs = committedAtMs,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val committed = IntakeStagingReducer.markCommitted(committing, receipt)
        assertEquals(IntakeStagingPhase.COMMITTED, committed.phase)

        // Post-commit verification:
        // 1. Food written & eagerly reconciled via PkFoodSyncEngine -> derived caffeine dose exists immediately!
        assertEquals(1, foodBackend.entriesForDay(day.toString()).size)
        assertNotNull(receipt.foodSyncResult)
        assertEquals(1, receipt.foodSyncResult!!.insertedCount)
        assertTrue(
            "Expected derived caffeine dose immediately after food commit",
            store.listAllDoses().any {
                it.compoundId == PkCompoundCatalog.CAFFEINE.id && it.sourceKind.isFoodDerived
            },
        )
        // 2. Both manual + scheduled doses persisted (3 total including derived caffeine)
        assertEquals(3, store.listAllDoses().size)
        // 3. Inventory decremented (Tirz: 1.75 - 0.50 = 1.25 mL; L-Theanine clamped 120 - 200 -> 0.0 mg)
        assertEquals(1.25, store.getInventory(PkCompoundCatalog.TIRZEPATIDE_SC.id)!!.remainingAmount, 1e-6)
        assertEquals(0.0, store.getInventory(PkCompoundCatalog.L_THEANINE.id)!!.remainingAmount, 1e-6)
        // 4. Personal override updated
        assertEquals(2.2, store.getCompoundOverride(PkCompoundCatalog.L_THEANINE.id)!!.overrideHalfLifeHours, 1e-6)

        // Attempting undo AFTER 5,000 ms window is rejected cleanly without mutating DB
        val expired = receipt.undo(nowEpochMs = committedAtMs + 5_001L, enforceWindow = true)
        assertEquals(IntakeUndoResult.WindowExpired, expired)
        assertEquals(3, store.listAllDoses().size)

        // Calling receipt.undo() INSIDE the 5,000 ms window atomically restores exact pre-commit state!
        val undoResult = receipt.undo(nowEpochMs = committedAtMs + 2_500L, enforceWindow = true)
        assertTrue("Expected Undone result, got $undoResult", undoResult is IntakeUndoResult.Undone)
        val undoneState = IntakeStagingReducer.markUndone(committed, receipt)
        assertEquals(IntakeStagingPhase.UNDONE, undoneState.phase)

        // Verify byte-identical restoration across BiohackStore, CoreFood, pk_inventory, overrides & suppressions!
        assertTrue("All doses (including derived caffeine) must be removed on UNDO", store.listAllDoses().isEmpty())
        assertTrue("CoreFood day entries must be empty after UNDO", foodBackend.entriesForDay(day.toString()).isEmpty())
        assertTrue("pk_food_suppressions must remain clean (no tombstones from UNDO)", store.listFoodSuppressions().isEmpty())
        assertEquals(preTirzInv, store.getInventory(PkCompoundCatalog.TIRZEPATIDE_SC.id))
        assertEquals(preTheanineInv, store.getInventory(PkCompoundCatalog.L_THEANINE.id))
        assertEquals(preOverride, store.getCompoundOverride(PkCompoundCatalog.L_THEANINE.id))

        // Calling receipt.undo() a second time is strictly idempotent
        assertEquals(IntakeUndoResult.AlreadyUndone, receipt.undo(nowEpochMs = committedAtMs + 3_000L))
    }

    @Test
    fun undoRestoresAbsentOverrideToNullWhenNoneExistedBeforeCommit() = runBlocking {
        val store = InMemoryBiohackStore()
        val foodBackend = FakeIntakeFoodBackend()
        val day = LocalDate.of(2026, 12, 1)
        val takenAt = day.atTime(10, 0).atZone(ZoneOffset.UTC).toEpochSecond()

        val staged = StagedIntakeItem.Dose(
            key = "dose:caf",
            compoundSpec = PkCompoundCatalog.CAFFEINE,
            label = "Caffeine",
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            overrideHalfLifeHours = 7.5,
        )
        val receipt = IntakeCommitExecutor.commit(
            items = listOf(staged),
            takenAtEpochSec = takenAt,
            dayKey = day.toString(),
            mealSlot = null,
            biohackStore = store,
            foodBackend = foodBackend,
            zone = ZoneOffset.UTC,
            nowEpochMs = 2_000L,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(7.5, store.getCompoundOverride(PkCompoundCatalog.CAFFEINE.id)?.overrideHalfLifeHours)

        val undone = receipt.undo(nowEpochMs = 4_000L)
        assertTrue(undone is IntakeUndoResult.Undone)
        assertNull(store.getCompoundOverride(PkCompoundCatalog.CAFFEINE.id))
        assertTrue(store.listAllDoses().isEmpty())
    }

    @Test
    fun invInt04_zeroRemainingInventoryCommitAndUndoNeverFabricatesPhantomSupply() = runBlocking {
        val store = InMemoryBiohackStore()
        val foodBackend = FakeIntakeFoodBackend()
        val day = LocalDate.of(2026, 12, 1)
        val takenAt = day.atTime(9, 0).atZone(ZoneOffset.UTC).toEpochSecond()

        // Empty bottle/vial tracked at exactly 0.0 remainingAmount before commit
        val preEmptyInv = PkInventoryItem(
            compoundId = PkCompoundCatalog.L_THEANINE.id,
            unitLabel = "mg",
            remainingAmount = 0.0,
            lowThreshold = 200.0,
            updatedAtEpochSec = 100L,
        )
        store.upsertInventory(preEmptyInv)

        val staged = StagedIntakeItem.Dose(
            key = "dose:theanine_empty",
            compoundSpec = PkCompoundCatalog.L_THEANINE,
            label = "L-Theanine",
            quantity = DoseQuantity(200.0, DoseUnit.MG),
        )
        val receipt = IntakeCommitExecutor.commit(
            items = listOf(staged),
            takenAtEpochSec = takenAt,
            dayKey = day.toString(),
            mealSlot = null,
            biohackStore = store,
            foodBackend = foodBackend,
            zone = ZoneOffset.UTC,
            nowEpochMs = 10_000L,
            ioDispatcher = Dispatchers.Unconfined,
        )

        // Post-commit: dose exists, remainingAmount stayed clamped at 0.0, and snapshot was captured
        assertEquals(1, store.listAllDoses().size)
        assertEquals(0.0, store.getInventory(PkCompoundCatalog.L_THEANINE.id)!!.remainingAmount, 1e-9)
        assertEquals(1, receipt.stockCount)
        assertEquals(0.0, store.capturedStock(receipt.insertedDoseIds.single())!!.second, 1e-9)

        // Undo must delete the dose AND leave remainingAmount == 0.0 (never fabricating +200.0 mg!)
        val undoResult = receipt.undo(nowEpochMs = 12_000L)
        assertTrue("Expected Undone result, got $undoResult", undoResult is IntakeUndoResult.Undone)
        assertTrue(store.listAllDoses().isEmpty())
        val afterUndo = store.getInventory(PkCompoundCatalog.L_THEANINE.id)
        assertEquals(preEmptyInv, afterUndo)
        assertEquals(0.0, afterUndo!!.remainingAmount, 1e-9)
    }

    @Test
    fun midBatchCommitFailureRollsBackAlreadyInsertedDosesInventoryAndOverrides() = runBlocking {
        val store = InMemoryBiohackStore()
        val failingFoodBackend = object : IntakeFoodBackend {
            override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> =
                throw IllegalStateException("Simulated food write failure")
            override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> =
                throw IllegalStateException("Simulated food write failure")
            override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> = emptyList()
            override fun entriesForDay(dayKey: String): List<CoreFood.Entry> = emptyList()
        }
        val day = LocalDate.of(2026, 12, 1)
        val takenAt = day.atTime(9, 0).atZone(ZoneOffset.UTC).toEpochSecond()

        val preInv = PkInventoryItem(
            compoundId = PkCompoundCatalog.L_THEANINE.id,
            unitLabel = "mg",
            remainingAmount = 0.0,
            lowThreshold = 200.0,
            updatedAtEpochSec = 100L,
        )
        store.upsertInventory(preInv)

        val stagedDose = StagedIntakeItem.Dose(
            key = "dose:theanine_fail",
            compoundSpec = PkCompoundCatalog.L_THEANINE,
            label = "L-Theanine",
            quantity = DoseQuantity(200.0, DoseUnit.MG),
            overrideHalfLifeHours = 2.5,
        )
        val stagedFood = StagedIntakeItem.Food(
            key = "food:quick_fail",
            label = "Oats",
            origin = "quick",
            quickKcal = 350.0,
        )

        var threw = false
        try {
            IntakeCommitExecutor.commit(
                items = listOf(stagedDose, stagedFood),
                takenAtEpochSec = takenAt,
                dayKey = day.toString(),
                mealSlot = null,
                biohackStore = store,
                foodBackend = failingFoodBackend,
                zone = ZoneOffset.UTC,
                nowEpochMs = 10_000L,
                ioDispatcher = Dispatchers.Unconfined,
            )
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue("Expected commit to rethrow mid-batch failure", threw)
        assertTrue("Already-inserted dose must be rolled back on mid-batch failure", store.listAllDoses().isEmpty())
        assertEquals(preInv, store.getInventory(PkCompoundCatalog.L_THEANINE.id))
        assertNull(store.getCompoundOverride(PkCompoundCatalog.L_THEANINE.id))
    }
}
