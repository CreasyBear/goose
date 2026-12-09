package com.noop.ui.goose


import com.noop.ui.today.CaptureOption
import com.noop.ui.trends.ioDispatcher
import com.noop.ui.biohack.*
import android.app.Application
import com.noop.biohack.BiohackStore
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.SqliteBiohackStore
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DoseCaptureOwnerTest {
    private val context = RuntimeEnvironment.getApplication()
    private val spec = PkCompoundCatalog.CAFFEINE
    private val backend = CoreFoodIntakeBackend(context)
    private val day = "2026-12-02"
    private val epoch = java.time.LocalDate.parse(day).atTime(10, 1).toEpochSecond(ZoneOffset.UTC)
    private val member = StagedIntakeItem.Dose("picker:caffeine", spec, spec.name, DoseQuantity(5.0, DoseUnit.MG))
    private fun draft() = IntakeStagingReducer.toggleStage(IntakeStagingState.Empty, member, epoch)
    private suspend fun submit(state: IntakeStagingState, store: BiohackStore) =
        IntakeCommitExecutor.commit(items = state.stagedItems, takenAtEpochSec = epoch, dayKey = day,
            mealSlot = null, biohackStore = store, foodBackend = backend, zone = ZoneOffset.UTC,
            nowEpochMs = 1000L, ioDispatcher = Dispatchers.Unconfined)

    @Test fun authoredAmountSurvivesRecreationAndSqliteReopen() = runBlocking {
        val fact = com.noop.biohack.JournalQuantity("2.00", "scoops")
        val custom = stagedJournalDose("Breakfast blend", fact, "dose-fixed")
        val staged = IntakeStagingReducer.stageAll(IntakeStagingState.Empty, listOf(custom), epoch)
        val saved = IntakeStagingPersistence.decode(IntakeStagingPersistence.encode(staged))
        val receipt = SqliteBiohackStore(context, "literal.sqlite").use { submit(saved, it) }
        SqliteBiohackStore(context, "literal.sqlite").use { store ->
            val event = store.getDoseById(receipt.insertedDoseIds.single())!!
            assertEquals("Breakfast blend · 2.00 scoops", formatConsumerDoseTitle(event))
            assertEquals(epoch, event.takenAtEpochSec)
            assertEquals(0, event.utcOffsetSeconds)
            SqliteBiohackStore(context, "restored-literal.sqlite").use { restored ->
                restored.importBackupJson(store.exportBackupJson(4200))
                assertEquals(event, restored.getDoseById(event.id))
            }
            assertTrue(store.snapshotTo(context.getDatabasePath("standalone-literal.sqlite")))
            SqliteBiohackStore(context, "standalone-literal.sqlite").use { restored ->
                assertEquals(event, restored.getDoseById(event.id))
            }
            assertTrue(event.toPkDoseInput().doseUnknown)
            assertNull(PkCompoundCatalog.findByIdOrAlias(event.compoundId))
        }
    }

    @Test fun reopenAfterCommitBeforeReceiptReusesIdAndDebit() = runBlocking {
        val name = "receipt-loss.sqlite"
        val first = draft()
        val saved = IntakeStagingPersistence.encode(IntakeStagingReducer.beginCommit(first))
        val initial = SqliteBiohackStore(context, name).use { store ->
            store.upsertInventory(PkInventoryItem(spec.id, "doses", 4.0))
            submit(first, store)
            store.listAllDoses().single()
        }
        SqliteBiohackStore(context, name).use { store ->
            val replay = submit(IntakeStagingPersistence.decode(saved), store)
            assertEquals(listOf(initial), store.listAllDoses())
            assertEquals(epoch, initial.takenAtEpochSec)
            assertEquals(listOf(initial.id), replay.insertedDoseIds)
            val (before, debit) = store.capturedStock(initial.id)!!
            assertEquals(4.0, before.remainingAmount, 0.0)
            assertEquals(1.0, debit, 0.0)
            assertEquals(3.0, store.getInventory(spec.id)!!.remainingAmount, 0.0)
            val next = submit(draft(), store)
            assertNotEquals(replay.insertedDoseIds, next.insertedDoseIds)
            assertEquals(2.0, store.getInventory(spec.id)!!.remainingAmount, 0.0)
        }
    }

    @Test fun acceptedSingleDoseCanRecoverAfterBothSidesOfCommit() = runBlocking {
        val name = "accepted-save.sqlite"
        for (afterCommit in listOf(false, true)) {
            context.deleteDatabase(name)
            val first = draft()
            SqliteBiohackStore(context, name).use { store ->
                store.upsertInventory(PkInventoryItem(spec.id, "doses", 4.0))
                val interrupted = object : BiohackStore by store {
                    override fun logDose(event: com.noop.biohack.DoseEvent) {
                        if (afterCommit) store.logDose(event)
                        throw kotlinx.coroutines.CancellationException("process lost")
                    }
                }
                assertTrue(runCatching { submit(first, interrupted) }.isFailure)
            }
            SqliteBiohackStore(context, name).use { store ->
                val recovery = pendingIntakeReceipts(store, backend, 12_000, ZoneOffset.UTC, Dispatchers.Unconfined).single()
                assertNotNull(recovery.recoveryMessage)
                assertTrue(recovery.finish() is IntakeUndoResult.Recovered)
                assertEquals(listOf((first.stagedItems.single() as StagedIntakeItem.Dose).occurrenceId),
                    store.listAllDoses().map { it.id })
                assertEquals(3.0, store.getInventory(spec.id)!!.remainingAmount, 0.0)
                assertTrue(store.recoveries().isEmpty())
            }
        }
    }

    @Test fun undoRejectedBeforeDeleteCanRetry() = runBlocking {
        SqliteBiohackStore(context, "denied.sqlite").use { store ->
            var denied = true
            val writer = object : BiohackStore by store {
                override fun deleteDose(id: String) = if (denied) false else store.deleteDose(id)
            }
            val receipt = submit(draft(), writer)
            val first = runCatching { receipt.undo(1500) }.getOrNull()
            assertFalse(first is IntakeUndoResult.Undone || first == IntakeUndoResult.AlreadyUndone)
            assertEquals(receipt.insertedDoseIds, store.listAllDoses().map { it.id })
            denied = false
            assertTrue(receipt.undo(1600) is IntakeUndoResult.Undone)
            assertTrue(store.listAllDoses().isEmpty())
        }
    }

    @Test fun partialUndoSurvivesRestartWithoutPhantomStock() = runBlocking {
        val name = "s1a-recovery.db"
        context.deleteDatabase(name)
        val food = object : RecoverableIntakeFoodBackend by backend {
            var present = true
            var removals = 0
            override fun deleteEntries(ids: List<String>): List<com.noop.core.CoreFood.Entry> {
                if (present) { present = false; removals++ }
                return emptyList()
            }
            override fun snapshotEntries(ids: List<String>) = if (present) """[{"id":"F"}]""" else "[]"
            override fun entriesForDay(dayKey: String) = emptyList<com.noop.core.CoreFood.Entry>()
        }
        SqliteBiohackStore(context, name).use { store ->
            store.upsertInventory(PkInventoryItem(spec.id, "mg", 4.0))
            val receipt = submit(draft(), store)
            val mixed = receipt.copy(insertedFoodIds = listOf("F"), receiptId = "mixed")
            val reject = object : BiohackStore by store {
                override fun deleteDose(id: String) = false
            }
            val outcome = IntakeCommitExecutor.undo(mixed, reject, food, ZoneOffset.UTC, 1500, ioDispatcher = Dispatchers.Unconfined)
            assertTrue(outcome is IntakeUndoResult.Failed)
            assertEquals(1, food.removals)
            assertEquals(0.0, store.getInventory(spec.id)!!.remainingAmount, 0.0)
        }
        SqliteBiohackStore(context, name).use { reopened ->
            val pending = pendingIntakeReceipts(reopened, food, 26_000, ZoneOffset.UTC, Dispatchers.Unconfined).single()
            assertEquals("mixed", pending.receiptId)
            assertTrue(pending.undo(26_000) is IntakeUndoResult.Undone)
            assertEquals(1, food.removals)
            assertEquals(4.0, reopened.getInventory(spec.id)!!.remainingAmount, 0.0)
            assertTrue(reopened.listAllDoses().isEmpty())
            assertTrue(reopened.recoveries().isEmpty())
        }
    }

    @Test fun interruptedExplicitDeleteUndoCanFinishAfterExpiry() = runBlocking {
        val name = "restore-deleted.db"
        val ticket = "explicit-delete"
        val id = SqliteBiohackStore(context, name).use { store ->
            val id = submit(draft(), store).insertedDoseIds.single()
            assertTrue(store.deleteDoseForUndo(id, ticket))
            val denied = object : BiohackStore by store {
                override fun restoreDeletedDose(id: String, operationId: String) = false
            }
            val receipt = deletedDoseReceipt(id, day, ticket, 1000L) { action -> action(denied) }
            assertTrue(receipt.undo(1500L) is IntakeUndoResult.Failed)
            id
        }
        SqliteBiohackStore(context, name).use { store ->
            val recovery = pendingIntakeReceipts(store, backend, 99_000, ZoneOffset.UTC, Dispatchers.Unconfined).single()
            assertTrue(recovery.undo(99_000) is IntakeUndoResult.Undone)
            assertEquals(listOf(id), store.listAllDoses().map { it.id })
            assertTrue(store.recoveries().isEmpty())
        }
    }

    @Test fun resubmittingAnAcknowledgedChangeKeepsTheLaterOverride() = runBlocking {
        SqliteBiohackStore(context, "accepted-override.db").use { store ->
            val staged = IntakeStagingReducer.toggleStage(IntakeStagingState.Empty, member.copy(overrideHalfLifeHours = 6.0), epoch)
            val first = submit(staged, store)
            val later = com.noop.biohack.PkCompoundOverride(spec.id, 9.0, "Later choice", epoch + 1)
            store.upsertCompoundOverride(later)
            val replay = submit(staged, store)
            assertEquals(first.insertedDoseIds, replay.insertedDoseIds)
            assertEquals(later, store.getCompoundOverride(spec.id))
            assertTrue(replay.undo(1500) is IntakeUndoResult.Undone)
            assertEquals(later, store.getCompoundOverride(spec.id))
        }
    }

    @Test fun deniedCompensationKeepsARecoverableMixedReceipt() = runBlocking {
        val name = "mixed-compensation.db"
        val dose = member.copy(occurrenceId = "accepted-member")
        val quick = StagedIntakeItem.Food(key = "quick", label = "Orange", quickKcal = 42.0)
        val food = object : RecoverableIntakeFoodBackend by backend {
            override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?,
                atEpochSec: Long, mealSlot: String?, origin: String): List<com.noop.core.CoreFood.Entry> = error("Food denied")
        }
        SqliteBiohackStore(context, name).use { store ->
            val denied = object : BiohackStore by store { override fun deleteDose(id: String) = false }
            assertTrue(runCatching { IntakeCommitExecutor.commit(listOf(dose, quick), epoch, day, null, denied,
                food, ZoneOffset.UTC, 1000L, Dispatchers.Unconfined) }.isFailure)
            assertEquals(listOf(dose.occurrenceId), store.listAllDoses().map { it.id })
        }
        SqliteBiohackStore(context, name).use { store ->
            val receipt = pendingIntakeReceipts(store, food, 9_000, ZoneOffset.UTC, Dispatchers.Unconfined).single()
            assertTrue(receipt.undo(9_000) is IntakeUndoResult.Undone)
            assertTrue(store.listAllDoses().isEmpty())
        }
    }

    @Test fun optionalPresetRetriesAfterRestartWithoutAnotherDose() = runBlocking {
        val name = "retry-preset.db"
        val staged = draft()
        val id = SqliteBiohackStore(context, name).use { store ->
            val saved = submit(staged, store)
            val rejectPreset = object : BiohackStore by store {
                override fun upsertPreset(preset: com.noop.biohack.PkPreset) = error("Preset denied")
            }
            CaptureOption.savePreset(saved, "Travel", staged.stagedItems.filterIsInstance<StagedIntakeItem.Dose>(),
                epoch, rejectPreset, Dispatchers.Unconfined)
            assertEquals("Preset was not saved.", saved.secondaryFailure)
            assertEquals(saved.insertedDoseIds, store.listAllDoses().map { it.id })
            saved.insertedDoseIds.single()
        }
        SqliteBiohackStore(context, name).use { store ->
            val recovery = pendingIntakeReceipts(store, backend, 30_000, ZoneOffset.UTC, Dispatchers.Unconfined).single()
            assertTrue(recovery.finish() is IntakeUndoResult.Recovered)
            assertEquals(listOf(id), store.listAllDoses().map { it.id })
            assertEquals(5.0, store.listPresets(spec.id).single().defaultCountOrDose, 0.0)
            assertTrue(store.recoveries().isEmpty())
        }
    }

    @Test fun optionalPresetFailureKeepsSavedDoseAndItsUndo() = runBlocking {
        SqliteBiohackStore(context, "s1a-preset-failure.db").use { store ->
            val receipt = submit(draft(), store)
            val denied = object : BiohackStore by store {
                override fun upsertPreset(preset: com.noop.biohack.PkPreset) = error("denied")
            }
            CaptureOption.savePreset(receipt, "Morning", listOf(member), epoch, denied, Dispatchers.Unconfined)
            assertEquals("Preset was not saved.", receipt.secondaryFailure)
            assertEquals(store.listAllDoses().single().id, receipt.insertedDoseIds.single())
            assertTrue(receipt.undo(1500) is IntakeUndoResult.Undone)
        }
    }

    @Test fun coffeeSearchSelectsCaffeineOffline() {
        val other = spec.copy(id = "authored-coffee", name = "Coffee")
        val choices = listOf(other, spec)
        assertEquals(listOf(spec.id), filterCompoundsForPicker(listOf(spec), "  CoFfEe  ").map { it.id })
        assertEquals(listOf(other, spec), filterCompoundsForPicker(choices, "Coffee"))
        assertEquals(listOf(spec), filterCompoundsForPicker(choices, "Caffeine"))
        assertEquals(choices, filterCompoundsForPicker(choices, " "))
        assertTrue(filterCompoundsForPicker(choices, "absent").isEmpty())
    }

    @Test fun unreadablePendingRowIsSkippedAndVaultImportDropsPendingRows() {
        SqliteBiohackStore(context, "pending-src.sqlite").use { src ->
            src.saveRecovery("unknown", """{"kind":"fromANewerBuild"}""")
            src.saveRecovery("broken", """{"kind":"acceptedDose","draft":"x","day":"d","at":1}""")
            assertTrue(pendingIntakeReceipts(src, backend, 1L, ZoneOffset.UTC, Dispatchers.Unconfined).isEmpty())
            SqliteBiohackStore(context, "pending-dst.sqlite").use { dst ->
                dst.importBackupJson(src.exportBackupJson(1))
                assertTrue(dst.recoveries().isEmpty())
            }
        }
    }
}
