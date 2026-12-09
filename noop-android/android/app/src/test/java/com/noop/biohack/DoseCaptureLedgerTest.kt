package com.noop.biohack

import android.app.Application
import com.noop.biohack.pk.PkPresetMode
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DoseCaptureLedgerTest(private val sqlite: Boolean) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "sqlite={0}")
        fun stores() = listOf(arrayOf(false), arrayOf(true))
    }

    private val context = RuntimeEnvironment.getApplication()
    private val name = "dose-correction.sqlite"
    private fun open(): BiohackStore = if (sqlite) SqliteBiohackStore(context, name) else InMemoryBiohackStore()
    private var store = open()
    private val a = DoseEvent("A", "caffeine", "Caffeine", 5.0, 1_796_268_060L, 5.0, utcOffsetSeconds = 0)
    private val vial = PkPreset(id = "vial", compoundId = a.compoundId, label = "5 mg/mL",
        mode = PkPresetMode.VIAL_RECONSTITUTION, vialMg = 10.0, diluentMl = 2.0, defaultCountOrDose = 5.0)
    private fun stock() = store.getInventory(a.compoundId)!!.remainingAmount
    private fun stock(amount: Double, unit: String) =
        store.upsertInventory(PkInventoryItem(a.compoundId, unit, amount))
    private fun reopen() {
        if (sqlite) {
            (store as SqliteBiohackStore).close()
            store = open()
        }
    }

    @After fun close() {
        (store as? SqliteBiohackStore)?.close()
        context.deleteDatabase(name)
    }

    // F2: a food removal reads only the doses that food produced, the same rows on both stores.
    @Test fun externalRefPrefixReadsOnlyThatFoodsDoses() {
        val food = com.noop.biohack.pk.DoseSourceKind.FOOD_LOG_ESTIMATED
        store.logDose(a.copy(id = "f-caf", externalRefId = "food:F:caffeine", sourceKind = food))
        store.logDose(a.copy(id = "f-thea", compoundId = "theanine", externalRefId = "food:F:theanine", sourceKind = food))
        store.logDose(a.copy(id = "fx", externalRefId = "food:FX:caffeine", sourceKind = food))
        store.logDose(a.copy(id = "g", externalRefId = "food:G:caffeine", sourceKind = food))
        store.logDose(a.copy(id = "manual"))
        assertEquals(setOf("f-caf", "f-thea"), store.dosesWithExternalRefPrefix("food:F:").map { it.id }.toSet())
        assertEquals(emptyList<String>(), store.dosesWithExternalRefPrefix("food:none:").map { it.id })
    }

    @Test fun stackMembershipSurvivesReplayPresetChangesAndBackup() {
        stock(8.0, "doses")
        val b = a.copy(id = "B", compoundId = "creatine", compoundName = "Creatine")
        val first = listOf(a, b)
        store.logDose(a.copy(id = "older"))
        val morning = StackRecipe("Morning", "recipe-a")
        store.logDoseStack(morning, first)
        store.logDoseStack(morning, first)
        assertEquals(6.0, stock(), 0.0)
        assertNull(store.getDoseById("older")!!.stack)
        val snapshot = com.noop.ingest.DoseCsvSnapshot.from(store.doseExportPayloads(), java.time.ZoneOffset.UTC)
        val exported = snapshot.confirmedCsv(snapshot.digest).lineSequence().filter { it.isNotBlank() }.drop(1)
            .associate { line -> line.substringBeforeLast(',').substringAfterLast(',') to line.substringAfterLast(',') }
        assertEquals(mapOf("older" to "", "A" to "A", "B" to "A"), exported)
        val group = store.getDoseById("B")!!.stack!!
        assertEquals(listOf("A", "B"), group.memberIds)
        store.logDoseStack(morning.copy(signature = "recipe-b"), listOf(a.copy(id = "next", doseAmount = 3.0)))
        assertEquals(2, store.getDoseById("next")!!.stack!!.version)
        assertEquals(1, group.version)
        store.updateDose(b.copy(doseAmount = 4.0))
        assertEquals(group, store.getDoseById("B")!!.stack)
        val note = com.noop.biohack.pk.DoseSessionNote("member-note", "B", b.takenAtEpochSec + 30, text = "Evening entry")
        store.insertDoseNote(note)
        assertTrue(store.deleteDose("A"))
        val restored = InMemoryBiohackStore()
        restored.importBackupJson(store.exportBackupJson(42))
        assertEquals(group, restored.originalDose("A")!!.stack)
        assertNull(restored.getDoseById("A"))
        assertEquals(listOf(note), restored.getDoseNotes("B"))
        assertTrue(restored.getDoseNotes("A").isEmpty())
        assertEquals(5.0, restored.originalDose("B")!!.doseAmount, 0.0)
        assertEquals(4.0, restored.getDoseById("B")!!.doseAmount, 0.0)
        assertTrue(runCatching { restored.logDoseStack(morning, first) }.isFailure)
        assertEquals(stock(), restored.getInventory(a.compoundId)!!.remainingAmount, 0.0)
        assertEquals(group, restored.getDoseById("B")!!.stack)
    }

    @Test fun sqliteInterruptedGroupRollsBackAndSidecarRestoresTheExactSurvivor() {
        if (!sqlite) return
        stock(4.0, "doses")
        val events = listOf(a, a.copy(id = "B"))
        val recipe = StackRecipe("Evening", "first")
        val file = context.getDatabasePath(name)
        android.database.sqlite.SQLiteDatabase.openDatabase(file.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("CREATE TRIGGER stop_second BEFORE INSERT ON dose_logs WHEN NEW.id = 'B' BEGIN SELECT RAISE(ABORT, 'interrupted'); END")
            assertTrue(runCatching { store.logDoseStack(recipe, events) }.isFailure)
            assertNull(store.getDoseById("A"))
            assertNull(store.originalDose("A"))
            assertEquals(4.0, stock(), 0.0)
            db.execSQL("DROP TRIGGER stop_second")
        }
        store.logDoseStack(recipe, events)
        store.deleteDose("A")
        val staged = java.io.File(context.cacheDir, "stack-sidecar.sqlite")
        assertTrue(store.snapshotTo(staged))
        val target = "stack-restored.sqlite"
        try {
            assertTrue(com.noop.core.CoreBackup.restoreSqliteSidecar(staged, context.getDatabasePath(target)))
            SqliteBiohackStore(context, target).use { restored ->
                val changed = assertThrows(StackChangedException::class.java) { restored.logDoseStack(recipe, events) }
                assertTrue(changed.message!!.contains("1 of 2"))
                assertEquals(listOf("B"), restored.listAllDoses().map { it.id })
                assertEquals(listOf("A", "B"), restored.getDoseById("B")!!.stack!!.memberIds)
                assertEquals(stock(), restored.getInventory(a.compoundId)!!.remainingAmount, 0.0)
            }
        } finally {
            context.deleteDatabase(target)
            staged.delete()
        }
    }

    @Test fun conflictingSecondMemberCannotSaveFirstMemberOrDebitSupply() {
        stock(4.0, "doses")
        store.logDose(a.copy(id = "taken"))
        val duplicate = a.copy(id = "taken", doseAmount = 3.0)
        assertTrue(runCatching { store.logDoseStack(StackRecipe("Morning", "a"), listOf(a, duplicate)) }.isFailure)
        reopen()
        assertNull(store.getDoseById("A"))
        assertEquals(3.0, stock(), 0.0)
    }

    @Test fun editThenDeleteReturnsOnlyAppliedVolume() {
        store.upsertPreset(vial)
        stock(4.0, "mL")
        store.logDose(a)
        assertEquals(3.0, stock(), 0.0)
        val corrected = a.copy(doseAmount = 10.0, doseMg = 10.0)
        store.updateDose(corrected)
        reopen()
        assertEquals(10.0, store.getDoseById(a.id)!!.doseAmount, 0.0)
        assertEquals(3.0, stock(), 0.0)
        assertTrue(store.deleteDose(a.id))
        assertEquals(4.0, stock(), 0.0)
        assertFalse(store.deleteDose(a.id))
    }

    @Test fun newerFoodSuppressionSurvivesAnOlderRestore() {
        val source = a.copy(sourceKind = com.noop.biohack.pk.DoseSourceKind.FOOD_LOG_ESTIMATED,
            externalRefId = "food:F:caffeine")
        store.upsertFoodDerivedDose(source)
        assertTrue(store.deleteDoseForUndo(source.id, "food-delete"))
        store.suppressExternalRef("food:F:caffeine", "later-deletion", 1234)
        reopen()
        assertTrue(runCatching { store.restoreDeletedDose(source.id, "food-delete") }.getOrNull() != true)
        assertNull(store.getDoseById(source.id))
        assertTrue(store.doseRetired(source.id))
        assertTrue(store.isExternalRefSuppressed("food:F:caffeine"))
    }

    @Test fun zeroDebitDeleteReturnsZero() {
        stock(0.0, "doses")
        store.logDose(a.copy(doseAmount = 200.0, doseMg = 200.0))
        reopen()
        assertTrue(store.deleteDose(a.id))
        assertEquals(0.0, stock(), 0.0)
    }

    @Test fun partialDebitSurvivesPresetChangeAndInterveningDose() {
        store.upsertPreset(vial)
        stock(1.25, "mL")
        store.logDose(a)
        val b = a.copy(id = "B")
        store.logDose(b)
        assertEquals(0.0, stock(), 0.0)
        store.upsertPreset(vial.copy(vialMg = 20.0))
        reopen()
        assertTrue(store.deleteDose(b.id))
        assertEquals(0.25, stock(), 0.0)
        assertTrue(store.deleteDose(a.id))
        assertEquals(1.25, stock(), 0.0)
    }

    @Test fun vaultFileWinsOverLaterChangesOnThePhone() {
        stock(4.0, "doses")
        store.logDose(a)
        val archive = store.exportBackupJson(42)
        store.logDose(a.copy(id = "later", takenAtEpochSec = a.takenAtEpochSec + 1))
        store.updateDose(a.copy(note = "Edited after the backup"))
        store.importBackupJson(archive)
        reopen()
        assertEquals(a, store.getDoseById(a.id))
        assertEquals(3.0, stock(), 0.0)
        // The newer dose cannot give supply back after the file replaced the counter.
        assertTrue(runCatching { store.deleteDoseForUndo("later", "t1") }.isFailure)
        assertTrue(store.deleteDoseForUndo("later", "t2", journalOnly = true))
        assertEquals(3.0, stock(), 0.0)
    }

    @Test fun vaultFileRemovesADoseItSaysWasRemovedEvenIfThePhoneRestoredIt() {
        stock(4.0, "doses")
        store.logDose(a)
        val note = com.noop.biohack.pk.DoseSessionNote("N", a.id, a.takenAtEpochSec, text = "Kept")
        store.insertDoseNote(note)
        assertTrue(store.deleteDoseForUndo(a.id, "gone"))
        val archive = store.exportBackupJson(42)
        assertTrue(store.restoreDeletedDose(a.id, "gone"))
        assertEquals(a, store.getDoseById(a.id))
        store.importBackupJson(archive)
        reopen()
        assertNull(store.getDoseById(a.id))
        assertTrue(store.getDoseNotes(a.id).isEmpty())
        assertTrue(store.doseRetired(a.id))
        assertEquals(4.0, stock(), 0.0)
    }

    @Test fun vaultFileBringsBackADoseDeletedAfterTheBackup() {
        stock(4.0, "doses")
        store.logDose(a)
        val archive = store.exportBackupJson(42)
        assertTrue(store.deleteDose(a.id))
        store.importBackupJson(archive)
        reopen()
        assertEquals(a, store.getDoseById(a.id))
        store.logDose(a)
    }

    @Test fun bothRestoresKeepFactsAndAppliedEffects() {
        stock(0.25, "mg")
        store.logDose(a)
        val backup = store.exportBackupJson(42)
        close()
        store = open()
        repeat(2) { store.importBackupJson(backup) }
        reopen()
        assertEquals(a, store.getDoseById(a.id))
        assertTrue(store.deleteDose(a.id))
        assertEquals(0.25, stock(), 0.0)
    }

    @Test fun retiredOperationStaysRetiredAfterRestore() {
        stock(4.0, "doses")
        store.logDose(a)
        assertTrue(store.deleteDose(a.id))
        val backup = store.exportBackupJson(42)
        close()
        store = open()
        store.importBackupJson(backup)
        reopen()
        val rejection = org.junit.Assert.assertThrows(IllegalStateException::class.java) { store.logDose(a) }
        assertEquals("This dose was removed.", rejection.message)
        assertNull(store.getDoseById(a.id))
        assertEquals(4.0, stock(), 0.0)
        val lookalike = a.copy(id = "B")
        store.logDose(lookalike)
        assertEquals(listOf(lookalike), store.listAllDoses())
        assertEquals(3.0, stock(), 0.0)
    }

    @Test fun replayDoesNotOverwriteASubsequentCorrection() {
        stock(4.0, "doses")
        store.logDose(a)
        val changed = a.copy(note = "Corrected")
        store.updateDose(changed)
        reopen()
        store.logDose(a)
        assertEquals(changed, store.getDoseById(a.id))
        assertEquals(3.0, stock(), 0.0)
        assertTrue(runCatching { store.logDose(a.copy(note = "Other draft")) }.isFailure)
    }

    @Test fun explicitDeleteUndoRestoresSameCorrectedOccurrenceAndNote() {
        stock(4.0, "mg")
        store.logDose(a)
        val corrected = a.copy(doseAmount = 10.0, doseMg = 10.0)
        store.updateDose(corrected)
        val note = com.noop.biohack.pk.DoseSessionNote("N", a.id, a.takenAtEpochSec, text = "Focused")
        store.insertDoseNote(note)
        val ticket = store.deleteDoseForUndo(a.id, "delete-A")
        assertTrue(ticket)
        assertEquals(4.0, stock(), 0.0)
        reopen()
        assertTrue(store.restoreDeletedDose(a.id, "delete-A"))
        assertEquals(corrected, store.getDoseById(a.id))
        assertEquals(listOf(note), store.getDoseNotes(a.id))
        assertEquals(0.0, stock(), 0.0)
        assertTrue(store.deleteDoseForUndo(a.id, "delete-B"))
        assertFalse(store.restoreDeletedDose(a.id, "delete-A"))
        assertNull(store.getDoseById(a.id))
    }

    @Test fun legacyDoseDeleteCreditsWhatMainCreditedAndUndoTakesItBack() {
        val payload = """{"doses":[{"compoundId":"caffeine","compoundName":"Caffeine","doseMg":5,"halfLifeHours":5.5,"id":"old","takenAtEpochSec":120}]}"""
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val vault = org.json.JSONObject().put("format", "goose-biohack-vault-v1").put("schemaVersion", 1)
            .put("exportedAtMs", 100).put("sha256", digest).put("payload", org.json.JSONObject(payload))
        store.importBackupJson(vault.toString())
        fun originalRow() = org.json.JSONObject(store.exportBackupJson(200)).getJSONObject("payload")
            .getJSONArray("doses").getJSONObject(0)
        assertFalse(originalRow().has("doseUnit"))
        assertFalse(originalRow().has("route"))
        stock(4.0, "mg")
        assertTrue(store.deleteDoseForUndo("old", "remove"))
        assertEquals(9.0, stock(), 0.0)
        reopen()
        assertTrue(store.restoreDeletedDose("old", "remove"))
        assertEquals(4.0, stock(), 0.0)
        assertFalse(originalRow().has("doseUnit"))
        assertFalse(originalRow().has("route"))
    }

    @Test fun editMissingOccurrenceCannotInsertIt() {
        assertTrue(runCatching { store.updateDose(a) }.isFailure)
        assertNull(store.getDoseById(a.id))
    }
}
