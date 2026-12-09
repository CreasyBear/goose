package com.noop.ui.goose


import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.RecoverableIntakeFoodBackend
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.pendingIntakeReceipts
import com.noop.ui.trends.ioDispatcher
import com.noop.ui.nutrition.*

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkFoodSyncEngine
import com.noop.biohack.SqliteBiohackStore
import com.noop.biohack.pk.DoseSessionNote
import com.noop.core.CoreBackup
import com.noop.core.CoreFood
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class FoodCrossStoreTest {
    private val context = RuntimeEnvironment.getApplication()
    private val date = LocalDate.of(2026, 10, 13)
    private val day = date.toString()
    private val utc = ZoneOffset.UTC
    private val at = date.atTime(9, 21).toEpochSecond(utc)
    private val coffee = CoreFood.Entry("F:audit", at, day, "breakfast", null, "Coffee", null, 175.0, null,
        mapOf("caffeine_mg" to 70.0), mapOf("caffeine_mg" to 40.0), "search", null)

    @Test fun absentVaultSourceAndSubsequentLastEntryDeletion() {
        val source = SqliteBiohackStore(context, "audit-source.sqlite")
        val incoming = SqliteBiohackStore(context, "audit-receiver.sqlite")
        source.use {
            PkFoodSyncEngine.reconcileDay(day, listOf(coffee), source, utc)
            val dose = source.listAllDoses().single()
            val note = DoseSessionNote("audit-note", dose.id, at + 5, text = "Alert after breakfast")
            source.insertDoseNote(note)
            incoming.use {
                incoming.importBackupJson(source.exportBackupJson(at + 40))
                fun survives() {
                    assertEquals(dose, incoming.getDoseById(dose.id))
                    assertEquals(listOf(note), incoming.getDoseNotes(dose.id))
                }
                PkFoodSyncEngine.reconcileDay(day, incoming, utc, { 10L }) { emptyList() }
                survives()
                assertThrows(IllegalStateException::class.java) {
                    PkFoodSyncEngine.reconcileDay(day, incoming, utc, { 11L }) { null }
                }
                survives()
                incoming.logDose(DoseEvent("audit-manual", "caffeine", "Caffeine", 81.0, at + 181, 5.1))
                PkFoodSyncEngine.reconcileDay(day, incoming, utc, { 12L }) { emptyList() }
                survives()
                PkFoodSyncEngine.reconcileDay(day, incoming, utc, { 13L }) { listOf(coffee) }
                survives()
                assertFalse(incoming.recoveries().keys.any { it.startsWith("unresolvedFood:") })
                PkFoodSyncEngine.reconcileDay(day, incoming, utc, { 14L }) { emptyList() }
                assertNull("A previously observed source was deleted and the day is now genuinely empty", incoming.getDoseById(dose.id))
                assertTrue(incoming.getDoseNotes(dose.id).isEmpty())
            }
        }
    }

    private val native get() = File(context.filesDir, "core/noop-core.sqlite")
    private val sidecar get() = context.getDatabasePath(SqliteBiohackStore.DEFAULT_DB_NAME)

    private fun sql(statement: String) {
        native.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(native, null).use { it.execSQL(statement) }
    }

    private fun initArchive() {
        sql("CREATE TABLE foodLogEntry(id TEXT PRIMARY KEY, grams INTEGER, loggedAt INTEGER)")
        sql("INSERT INTO foodLogEntry VALUES ('F:audit', 175, $at)")
        val store = BiohackStoreProvider.get(context)
        PkFoodSyncEngine.reconcileDay(day, listOf(coffee), store, utc)
        val dose = store.listAllDoses().single()
        assertEquals(70.0, dose.doseMg, 0.001)
        store.insertDoseNote(DoseSessionNote("audit-export-note", dose.id, at, text = "Archive note"))
    }

    private fun stageZip(paths: CoreBackup.ExportPaths, settings: String) {
        ZipOutputStream(paths.stagedArchive.outputStream()).use { zip ->
            fun write(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            write("noop-backup.sqlite", native.readBytes())
            write("settings.json", settings.toByteArray())
            for (f in paths.extrasDir.listFiles().orEmpty()) write(f.name, f.readBytes())
        }
    }

    @Test fun exportRefusesCutBeforeLiveFoodEditHasUpdatedDerivedJournal(): Unit = runBlocking {
        initArchive()
        val edited = coffee.copy(grams = 275.0, totals = mapOf("caffeine_mg" to 110.0))
        val nativeCommitted = CountDownLatch(1)
        val finishEdit = CountDownLatch(1)
        val backend = object : IntakeFoodBackend {
            override fun editEntry(id: String, grams: Double?, atEpochSec: Long?, mealSlot: String?, changeMeal: Boolean): CoreFood.Edit {
                synchronized(CoreFood) { sql("UPDATE foodLogEntry SET grams=275") }
                return CoreFood.Edit(edited, coffee, "audit-updated", "audit-prior")
            }
            override suspend fun mirrorEdit(edit: CoreFood.Edit): CoreFood.Edit {
                nativeCommitted.countDown()
                check(finishEdit.await(10, TimeUnit.SECONDS))
                return edit
            }
            override fun entriesForDay(dayKey: String) = listOf(edited)
            override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> = error("not used")
            override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> = error("not used")
            override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> = error("not used")
        }
        val committing = async(Dispatchers.IO) {
            IntakeCommitExecutor.commitEditFoodEntry(coffee, 275.0, null, null, false,
                BiohackStoreProvider.get(context), backend, utc)
        }
        val out = ByteArrayOutputStream()
        val result = try {
            assertTrue(nativeCommitted.await(10, TimeUnit.SECONDS))
            CoreBackup.exportArchive(context, out) { paths, settings ->
                stageZip(paths, settings)
                CoreBackup.Result.Done
            }
        } finally {
            finishEdit.countDown()
        }
        assertNotNull(committing.await())
        fun archivedFacts(out: ByteArrayOutputStream): Pair<Int, Double> {
            val zip = File(context.cacheDir, "published-audit.noopbak").apply { writeBytes(out.toByteArray()) }
            return ZipFile(zip).use { archive ->
                fun extract(name: String, temp: String) = File(context.cacheDir, temp).apply {
                    archive.getInputStream(archive.getEntry(name)).use { writeBytes(it.readBytes()) }
                }
                val archivedNative = extract("noop-backup.sqlite", "native-audit.sqlite")
                val archivedSide = extract(sidecar.name, "journal-audit.sqlite")
                val archivedG = SQLiteDatabase.openDatabase(archivedNative.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT grams FROM foodLogEntry", null).use { assertTrue(it.moveToFirst()); it.getInt(0) }
                }
                val archivedMg = SQLiteDatabase.openDatabase(archivedSide.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT payload FROM dose_logs", null).use {
                        assertTrue(it.moveToFirst())
                        org.json.JSONObject(it.getString(0)).getDouble("doseMg")
                    }
                }
                archivedG to archivedMg
            }
        }
        assertTrue("An unfinished meal was exported: ${if (out.size() > 0) archivedFacts(out) else result}",
            result is CoreBackup.Result.Failed)
        assertEquals(0, out.size())
        assertEquals(CoreBackup.Result.Done, CoreBackup.exportArchive(context, out) { paths, settings ->
            stageZip(paths, settings)
            CoreBackup.Result.Done
        })
        assertEquals(275 to 110.0, archivedFacts(out))
    }

    @Test fun readingTheDayAfterAnInterruptedEditUnblocksAConsistentBackup() = runBlocking {
        initArchive()
        val store = BiohackStoreProvider.get(context)
        val edited = coffee.copy(grams = 275.0)
        assertTrue(runCatching {
            com.noop.biohack.PendingFoodWrite.track(store, listOf(day), coffee.id) {
                sql("UPDATE foodLogEntry SET grams=275")
                error("Interrupted before reconciliation")
            }
        }.isFailure)
        val bytes = ByteArrayOutputStream()
        fun export() = CoreBackup.exportArchive(context, bytes) { paths, settings ->
            stageZip(paths, settings)
            CoreBackup.Result.Done
        }
        assertEquals(CoreBackup.unfinishedFoodExport, export())
        assertEquals(0, bytes.size())
        PkFoodSyncEngine.reconcileDay(day, store, utc) { listOf(edited) }
        assertEquals(110.0, store.listAllDoses().single().doseMg, 0.001)
        assertEquals(CoreBackup.Result.Done, export())
        assertTrue(bytes.size() > 0)
    }

    private inner class EditTrial {
        val store = BiohackStoreProvider.get(context)
        var current = coffee
        var locked = false
        var dayReadDenied = false
        var afterNativeUndo: (() -> Unit)? = null
        val backend = object : RecoverableIntakeFoodBackend {
            override fun editEntry(id: String, grams: Double?, atEpochSec: Long?, mealSlot: String?, changeMeal: Boolean): CoreFood.Edit {
                val old = current
                val weight = requireNotNull(grams)
                current = old.copy(grams = weight, totals = mapOf("caffeine_mg" to weight * 0.4))
                synchronized(CoreFood) { sql("UPDATE foodLogEntry SET grams=$weight") }
                return CoreFood.Edit(current, old, weight.toString(), old.grams.toString())
            }
            override fun revertEdit(expected: String, previous: String, recovering: Boolean): CoreFood.Reversal? {
                if (locked) return null
                check(expected == current.grams.toString()) { "The meal has a newer change. It was kept." }
                val old = current
                current = old.copy(grams = previous.toDouble())
                sql("UPDATE foodLogEntry SET grams=$previous")
                return CoreFood.Reversal(current, old, true)
            }
            override suspend fun onEntryReplaced(old: CoreFood.Entry, new: CoreFood.Entry) { afterNativeUndo?.invoke() }
            override fun entriesForDay(dayKey: String): List<CoreFood.Entry> {
                check(!dayReadDenied) { "Food read denied" }
                return listOf(current)
            }
            override fun snapshotEntries(ids: List<String>): String = error("not used")
            override fun restoreEntries(snapshot: String): List<CoreFood.Entry> = error("not used")
            override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> = error("not used")
            override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> = error("not used")
            override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> = error("not used")
        }
        suspend fun edit(grams: Double, time: Long) = checkNotNull(IntakeCommitExecutor.commitEditFoodEntry(
            current, grams, null, null, false, store, backend, utc, time, Dispatchers.Unconfined))

        suspend fun refused(): UndoableCommitReceipt {
            val receipt = edit(250.0, 1000)
            locked = true
            assertTrue(receipt.undo(1500) is IntakeUndoResult.Failed)
            locked = false
            return receipt
        }

        fun assertCanBackUp() {
            val bytes = ByteArrayOutputStream()
            assertEquals(CoreBackup.Result.Done, CoreBackup.exportArchive(context, bytes) { paths, settings ->
                stageZip(paths, settings)
                CoreBackup.Result.Done
            })
            assertTrue(bytes.size() > 0)
            assertEquals(current.grams!! * 0.4, store.listAllDoses().single().doseMg, 0.001)
        }
    }

    @Test fun reconciledNewerEditAllowsImmediateBackup() = runBlocking {
        initArchive()
        val trial = EditTrial()
        trial.refused()
        trial.edit(275.0, 2000)
        trial.assertCanBackUp()
    }

    @Test fun startReconcilesAnUnacknowledgedLegacyUndoBeforeAllowingBackup() = runBlocking {
        initArchive()
        val trial = EditTrial()
        val first = trial.refused()
        val row = org.json.JSONObject(trial.store.recoveries().getValue(first.receiptId))
        row.remove("reverted")
        row.remove("source")
        trial.store.saveRecovery(first.receiptId, row.toString())
        trial.current = coffee.copy(grams = 275.0)
        sql("UPDATE foodLogEntry SET grams=275")
        pendingIntakeReceipts(trial.store, trial.backend, 18000, utc, Dispatchers.Unconfined)
        trial.assertCanBackUp()
    }

    @Test fun expiredFoodEditOfferReleasesItsTicket() = runBlocking {
        initArchive()
        val trial = EditTrial()
        val first = trial.edit(250.0, 1000)
        assertEquals(IntakeUndoResult.WindowExpired, first.undo(9000))
        assertFalse(trial.store.recoveries().containsKey(first.receiptId))
        trial.assertCanBackUp()
    }

    @Test fun replacementOfferRetiresOnlyThePriorOfferForThatFood() = runBlocking {
        initArchive()
        val trial = EditTrial()
        val first = trial.edit(250.0, 1000)
        val different = coffee.copy(id = "F:other")
        val unrelated = FoodEditRecovery.offer(CoreFood.Edit(different, different, "other-edit", "other-prior"),
            trial.store, trial.backend, utc, 1500, Dispatchers.Unconfined)
        val next = trial.edit(275.0, 2000)
        assertTrue(trial.store.recoveries().containsKey(unrelated.receiptId))
        assertFalse(trial.store.recoveries().containsKey(first.receiptId))
        assertTrue(trial.store.recoveries().containsKey(next.receiptId))
        assertEquals(IntakeUndoResult.AlreadyUndone, first.undo(2300))
        trial.assertCanBackUp()
    }

    @Test fun refusedUndoThenCorrectionExpiryReopenAndRepeatedBackupKeepTheSettledMeal() = runBlocking {
        initArchive()
        val trial = EditTrial()
        val first = trial.refused()
        trial.assertCanBackUp()
        trial.edit(275.0, 2000)
        pendingIntakeReceipts(trial.store, trial.backend, 18000, utc, Dispatchers.Unconfined)
        repeat(2) {
            first.undo(19000L + it)
            PkFoodSyncEngine.reconcileDay(day, trial.store, utc) { listOf(trial.current) }
            trial.assertCanBackUp()
        }
        val dose = trial.store.listAllDoses().single()
        assertEquals("audit-export-note", trial.store.getDoseNotes(dose.id).single().id)
    }

    @Test fun missingAcknowledgementCannotBeReleasedByAnotherDeniedNativeAttempt() = runBlocking {
        initArchive()
        val trial = EditTrial()
        val first = trial.refused()
        val ambiguous = org.json.JSONObject(trial.store.recoveries().getValue(first.receiptId))
        ambiguous.remove("reverted")
        trial.store.saveRecovery(first.receiptId, ambiguous.toString())
        trial.current = coffee
        sql("UPDATE foodLogEntry SET grams=175")
        trial.locked = true
        trial.dayReadDenied = true
        assertTrue(first.undo(1700) is IntakeUndoResult.Failed)
        val bytes = ByteArrayOutputStream()
        assertEquals(CoreBackup.unfinishedFoodExport, CoreBackup.exportArchive(context, bytes) { _, _ ->
            fail("An unknown previous native commit was exposed"); CoreBackup.Result.Done
        })
        assertEquals(0, bytes.size())
        trial.dayReadDenied = false
        pendingIntakeReceipts(trial.store, trial.backend, 18000, utc, Dispatchers.Unconfined)
        trial.assertCanBackUp()
    }

    @Test fun legacyUndoStopsBlockingWhenANewerEditReconcilesItsDays() = runBlocking {
        initArchive()
        val trial = EditTrial()
        val first = trial.refused()
        val legacy = org.json.JSONObject(trial.store.recoveries().getValue(first.receiptId))
        legacy.remove("source")
        legacy.remove("reverted")
        trial.store.saveRecovery(first.receiptId, legacy.toString())
        trial.edit(275.0, 2000)
        trial.assertCanBackUp()
    }

    @Test fun parkedUndoStillRefusesExportUntilBothOwnersAgree() = runBlocking {
        initArchive()
        val trial = EditTrial()
        val first = trial.refused()
        var inspected = false
        trial.afterNativeUndo = {
            val bytes = ByteArrayOutputStream()
            assertEquals(CoreBackup.unfinishedFoodExport, CoreBackup.exportArchive(context, bytes) { _, _ ->
                fail("Unreconciled Undo was published"); CoreBackup.Result.Done
            })
            assertEquals(0, bytes.size())
            inspected = true
        }
        assertTrue(first.undo(1900) is IntakeUndoResult.Undone)
        assertTrue(inspected)
        trial.assertCanBackUp()
    }

    @Test fun nativeRefusalKeepsMealAndNotesUntilTheNextNormalDelete() = runBlocking {
        val failures = mutableListOf<String>()
        for (entryCount in listOf(1, 2)) for (wholeMeal in listOf(false, true)) {
            SqliteBiohackStore(context, "r3-$entryCount-$wholeMeal.sqlite").use { journal ->
                val food = (1..entryCount).map { coffee.copy(id = "fixture-$it", loggedAt = at + it) }
                val requestedIds = (if (wholeMeal) food else food.take(1)).map { it.id }.toSet()
                var persistedFood = food
                var locked = true
                var successfulDeletes = 0
                val backend = object : RecoverableIntakeFoodBackend {
                    override fun snapshotEntries(ids: List<String>) =
                        org.json.JSONArray(persistedFood.filter { it.id in ids }.map { org.json.JSONObject().put("id", it.id) }).toString()
                    override fun restoreEntries(snapshot: String): List<CoreFood.Entry> {
                        val rows = org.json.JSONArray(snapshot)
                        val ids = (0 until rows.length()).map { rows.getJSONObject(it).getString("id") }.toSet()
                        val result = food.filter { it.id in ids }
                        persistedFood = (persistedFood + result).distinctBy { it.id }
                        return result
                    }
                    override fun entriesForDay(dayKey: String) = persistedFood
                    override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> {
                        if (locked) return emptyList()
                        val deleted = persistedFood.filter { it.id in ids }
                        persistedFood = persistedFood - deleted.toSet()
                        if (deleted.isNotEmpty()) successfulDeletes++
                        return deleted
                    }
                    override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> = error("not used")
                    override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String): List<CoreFood.Entry> = error("not used")
                }
                PkFoodSyncEngine.reconcileDay(day, food, journal, utc)
                val doses = journal.listAllDoses()
                assertEquals(entryCount, doses.size)
                doses.forEach { dose ->
                    journal.insertDoseNote(DoseSessionNote("note-${dose.id}", dose.id, at, text = "Synthetic note"))
                }
                val targetDoses = requestedIds.map { id -> journal.findDoseByExternalRef("food:$id:caffeine")!! }
                var failed: Exception? = null
                submitFoodDayRemoval(
                    remove = { IntakeCommitExecutor.commitDeleteFoodEntries(food.filter { it.id in requestedIds }, day, journal, backend, utc,
                        nowEpochMs = 3000L, ioDispatcher = Dispatchers.Unconfined) },
                    committed = { fail("Removal succeeded under lock") },
                    failed = { failed = it },
                )
                assertEquals(food, persistedFood)
                assertEquals(doses, journal.listAllDoses())
                assertTrue(doses.all { journal.getDoseNotes(it.id).size == 1 })
                if (failed is FoodRemovalIncomplete || journal.recoveries().isNotEmpty() ||
                    failed?.message != "Nothing was deleted. Your meal and notes are still saved.") {
                    failures += "wholeMeal=$wholeMeal items=$entryCount retained a refusal ticket or the wrong message: $failed"
                }
                locked = false
                val removed = IntakeCommitExecutor.commitDeleteFoodEntries(food.filter { it.id in requestedIds },
                    day, journal, backend, utc, nowEpochMs = 4000, ioDispatcher = Dispatchers.Unconfined)
                assertTrue(removed.isUndoWindowOpen(5500))
                val foodLeft = persistedFood.count { it.id in requestedIds }
                val dosesLeft = targetDoses.count { journal.getDoseById(it.id) != null }
                val notesLeft = targetDoses.count { journal.getDoseNotes(it.id).isNotEmpty() }
                val description = "wholeMeal=$wholeMeal items=$entryCount targets=${requestedIds.size} deleteCommits=$successfulDeletes targetFood/Dose/Notes=$foodLeft/$dosesLeft/$notesLeft"
                assertEquals(food.filterNot { it.id in requestedIds }, persistedFood)
                assertTrue((doses - targetDoses.toSet()).all { journal.getDoseNotes(it.id).size == 1 })
                if (successfulDeletes != 1 || foodLeft != 0 || dosesLeft != 0 || notesLeft != 0)
                    failures += description
            }
        }
        assertEquals(emptyList<String>(), failures)
    }
}
