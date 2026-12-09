package com.noop.ui.goose


import com.noop.ui.trends.ioDispatcher
import com.noop.ui.biohack.*
import com.noop.ui.nutrition.*

import android.app.Application
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkFoodSyncEngine
import com.noop.biohack.SqliteBiohackStore
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.FoodLogEntryInput
import com.noop.core.CoreFood
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class FoodReviewRegressionTest {
    private val day = LocalDate.of(2026, 12, 3)
    private val zone = ZoneOffset.UTC
    private val at = day.atTime(16, 53).toEpochSecond(zone)
    private val coffee = FoodLogEntryInput("review-food", at, "Black coffee, brewed", null, 240.0, null)

    @Test fun vaultOnlyRestoreKeepsOriginalDoseAndNoteWhenNativeSourceIsUnresolved() {
        val context = RuntimeEnvironment.getApplication()
        SqliteBiohackStore(context, "review-source.sqlite").use { source ->
            PkFoodSyncEngine.reconcileDayInputs(day.toString(), listOf(coffee), source, zone)
            val dose = source.listAllDoses().single()
            val note = DoseSessionNote("review-note", dose.id, at, text = "Focused")
            source.insertDoseNote(note)
            SqliteBiohackStore(context, "review-restored.sqlite").use { restored ->
                restored.importBackupJson(source.exportBackupJson(42))
                assertEquals(dose, restored.getDoseById(dose.id))
                assertEquals(listOf(note), restored.getDoseNotes(dose.id))
                // A reader may have computed its active references before this vault commit.
                assertEquals(0, restored.deleteOrphanFoodDoses(at - 1, at + 1, emptySet()))
                PkFoodSyncEngine.reconcileDayInputs(day.toString(), emptyList(), restored, zone)
                assertEquals("The vault-only dose must survive while its native source is unresolved", dose, restored.getDoseById(dose.id))
                assertEquals(listOf(note), restored.getDoseNotes(dose.id))
                restored.close()
                SqliteBiohackStore(context, "review-restored.sqlite").use { reopened ->
                    val other = coffee.copy(entryId = "another", loggedAtEpochSec = at - 7200)
                    PkFoodSyncEngine.reconcileDayInputs(day.toString(), listOf(other), reopened, zone)
                    assertEquals(dose, reopened.getDoseById(dose.id))
                    PkFoodSyncEngine.reconcileDayInputs(day.toString(), listOf(coffee), reopened, zone)
                    PkFoodSyncEngine.reconcileDayInputs(day.toString(), listOf(other), reopened, zone)
                    assertNull("The source was seen and then removed", reopened.getDoseById(dose.id))
                }
            }
        }
    }

    @Test fun staleUnfencedReconcileMovesSameFoodDoseBackToOldDay() {
        SqliteBiohackStore(RuntimeEnvironment.getApplication(), "review-stale.sqlite").use { store ->
            PkFoodSyncEngine.reconcileDayInputs(day.toString(), listOf(coffee), store, zone)
            val original = store.listAllDoses().single()
            val entry = CoreFood.Entry(coffee.entryId, at, day.toString(), null, null, coffee.name, null, 240.0,
                null, emptyMap(), null, "search", null)
            var revision = 0L
            PkFoodSyncEngine.reconcileDay(day.toString(), store, zone, { revision }) {
                if (revision != 0L) emptyList() else {
                    val tomorrow = day.plusDays(1).toString()
                    revision++
                    PkFoodSyncEngine.reconcileDay(tomorrow, store, zone, { revision }) {
                        listOf(entry.copy(loggedAt = at + 86400, day = tomorrow))
                    }
                    assertEquals(at + 86400, store.getDoseById(original.id)?.takenAtEpochSec)
                    listOf(entry)
                }
            }
            assertEquals("A stale copy-to-day reconciliation must not roll back the moved Food occurrence", at + 86400, store.getDoseById(original.id)?.takenAtEpochSec)
        }
    }

    @Test fun deniedCopyReadIsReportedAndKeepsOriginalNote() {
        val store = InMemoryBiohackStore()
        PkFoodSyncEngine.reconcileDayInputs(day.toString(), listOf(coffee), store, zone)
        val dose = store.listAllDoses().single()
        val note = DoseSessionNote("N", dose.id, at, text = "Focused")
        store.insertDoseNote(note)
        assertThrows(IllegalStateException::class.java) {
            PkFoodSyncEngine.reconcileDay(day.toString(), store, zone, { 2L }) { null }
        }
        assertEquals(dose, store.getDoseById(dose.id))
        assertEquals(listOf(note), store.getDoseNotes(dose.id))
    }

    @Test fun deniedFoodEditUndoCannotAcknowledgeSuccess() = runBlocking {
        val store = InMemoryBiohackStore()
        val original = CoreFood.Entry("F", at, day.toString(), "dinner", null, "Black coffee, brewed", null,
            240.0, null, emptyMap(), emptyMap(), "search", null)
        val updated = original.copy(grams = 360.0)
        var denied = true
        var present = updated
        val food = object : IntakeFoodBackend {
            override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String) = error("Not used")
            override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?,
                atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> = error("Not used")
            override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> = error("Not used")
            override fun editEntry(id: String, grams: Double?, atEpochSec: Long?, mealSlot: String?, changeMeal: Boolean) =
                CoreFood.Edit(updated, original, "360-version", "240-version")
            override fun revertEdit(expected: String, previous: String, recovering: Boolean): CoreFood.Reversal? {
                assertEquals("360-version", expected)
                assertEquals("240-version", previous)
                if (denied || present != updated) return null
                present = original
                return CoreFood.Reversal(original, updated, true)
            }
            override fun entriesForDay(dayKey: String) = listOf(present)
        }
        val receipt = checkNotNull(IntakeCommitExecutor.commitEditFoodEntry(original, 360.0, null, null, false, store, food,
            zone, 1000, Dispatchers.Unconfined))
        val outcome = receipt.undo(1001)
        assertTrue("Denied restoration still has 360 g; got $outcome", outcome is IntakeUndoResult.Failed)
        assertEquals(updated, present)
        val (id, raw) = store.recoveries().entries.single()
        val pending = FoodEditRecovery.receipt(id, org.json.JSONObject(raw), store, food, zone, Dispatchers.Unconfined)
        assertNotNull(pending.recoveryMessage)
        denied = false
        assertTrue(pending.undo(9000) is IntakeUndoResult.Undone)
        assertEquals(original, present)
        assertTrue(store.recoveries().isEmpty())
    }
    @Test fun reconciliationRetryAfterCompletedReversalKeepsNewerFoodWithoutRewritingIt() = runBlocking {
        val store = InMemoryBiohackStore()
        val before = CoreFood.Entry("F", at, day.toString(), null, null, "Coffee", null, 240.0, null, emptyMap(), null, "search", null)
        val after = before.copy(grams = 360.0)
        var current = after
        var reversals = 0
        var denyRead = true
        val food = object : IntakeFoodBackend {
            override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String) = error("unused")
            override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?,
                                  atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> = error("unused")
            override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> = error("unused")
            override fun entriesForDay(dayKey: String): List<CoreFood.Entry> {
                check(!denyRead)
                return listOf(current)
            }
            override fun revertEdit(expected: String, previous: String, recovering: Boolean): CoreFood.Reversal? {
                reversals++
                if (current != after) return null
                current = before
                return CoreFood.Reversal(before, after, true)
            }
        }
        val receipt = FoodEditRecovery.offer(CoreFood.Edit(after, before, "360", "240"), store, food, zone, 1000, Dispatchers.Unconfined)
        assertTrue(receipt.undo(1001) is IntakeUndoResult.Failed)
        assertEquals(before, current)
        current = before.copy(grams = 480.0)
        denyRead = false
        val (id, raw) = store.recoveries().entries.single()
        val reopened = FoodEditRecovery.receipt(id, org.json.JSONObject(raw), store, food, zone, Dispatchers.Unconfined)
        assertTrue(reopened.undo(9000) is IntakeUndoResult.Undone)
        assertEquals(1, reversals)
        assertEquals(480.0, current.grams!!, 0.0)
    }

    @Test fun deniedUndoKeepsTheTechnicalReasonOutOfTheReceipt() = runBlocking {
        val receipt = UndoableCommitReceipt("undo", day.toString(), 1000, summaryLabel = "Logged dose",
            insertedDoseIds = listOf("D"), insertedFoodIds = emptyList())
        receipt.boundRollback = { _, _ -> throw android.database.sqlite.SQLiteDatabaseLockedException("database is locked (code 5 SQLITE_BUSY)") }
        val failed = receipt.undo(1001) as IntakeUndoResult.Failed
        assertEquals(JournalFailureKind.Busy, failed.kind)
        assertFalse(failed.message.contains("SQLITE"))
        assertTrue(failed.message.contains("busy", ignoreCase = true))
    }

    @Test fun existingFoodAtManualOverlapKeepsItsNote() {
        val store = InMemoryBiohackStore()
        PkFoodSyncEngine.reconcileDayInputs(day.toString(), listOf(coffee), store, zone)
        val saved = store.listAllDoses().single()
        val note = DoseSessionNote("N", saved.id, at, text = "Focused")
        store.insertDoseNote(note)
        store.logDose(com.noop.biohack.DoseEvent("manual", "caffeine", "Caffeine", 100.0, at, 5.5))
        val sync = PkFoodSyncEngine.reconcileDayInputs(day.toString(), listOf(coffee), store, zone)
        assertEquals(1, sync.skippedManualOverlapCount)
        assertEquals(saved, store.getDoseById(saved.id))
        assertEquals(listOf(note), store.getDoseNotes(saved.id))
    }

    @Test fun refusedSwipeAndWholeMealLeaveNoRecoveryTicket() = runBlocking {
        for (count in 1..2) {
            val store = InMemoryBiohackStore()
            val entries = (1..count).map { i -> CoreFood.Entry("F$i", at + i, day.toString(), null, null,
                coffee.name, null, 240.0, null, emptyMap(), null, "search", null) }
            PkFoodSyncEngine.reconcileDay(day.toString(), entries, store, zone)
            val doses = store.listAllDoses()
            val backend = object : RecoverableIntakeFoodBackend {
                override fun snapshotEntries(ids: List<String>) = org.json.JSONArray(ids.map { org.json.JSONObject().put("id", it) }).toString()
                override fun restoreEntries(snapshot: String) = entries
                override fun entriesForDay(dayKey: String) = entries
                override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> = throw android.database.sqlite.SQLiteDatabaseLockedException("SQLITE_BUSY")
                override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String) = error("unused")
                override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String) = error("unused")
            }
            var error: Exception? = null
            submitFoodDayRemoval({ IntakeCommitExecutor.commitDeleteFoodEntries(entries, day.toString(),
                store, backend, zone, nowEpochMs = 1000L, ioDispatcher = Dispatchers.Unconfined) },
                { fail("An incomplete removal was announced") }, { error = it })
            assertEquals(doses, store.listAllDoses())
            assertTrue(error is FoodRemovalRefused)
            assertEquals(JournalFailureKind.Busy, error!!.journalFailureKind())
            assertEquals("Nothing was deleted. Your meal and notes are still saved.", error?.message)
            assertTrue(store.recoveries().isEmpty())
        }
    }

}
