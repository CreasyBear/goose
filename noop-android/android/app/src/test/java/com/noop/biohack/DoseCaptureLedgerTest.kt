package com.noop.biohack

import android.app.Application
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
    private fun open(): BiohackStore = if (sqlite) FakeCoreBiohackSeam.openStore(context, name) else { FakeCoreBiohackSeam.install(); InMemoryBiohackStore() }
    private var store = open()
    private val a = DoseEvent("A", "caffeine", "Caffeine", 5.0, 1_796_268_060L, 5.0, utcOffsetSeconds = 0)
    private fun stock() = store.getInventory(a.compoundId)!!.remainingAmount
    private fun stock(amount: Double, unit: String) =
        store.upsertInventory(PkInventoryItem(a.compoundId, unit, amount))
    private fun reopen() {
        if (sqlite) {
            (store as CoreBiohackStore).close()
            store = open()
        }
    }

    @After fun close() {
        (store as? CoreBiohackStore)?.close()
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

    @Test fun newerFoodSuppressionSurvivesAnOlderRestore() {
        val source = a.copy(sourceKind = com.noop.biohack.pk.DoseSourceKind.FOOD_LOG_ESTIMATED,
            externalRefId = "food:F:caffeine")
        store.logDose(source)
        assertTrue(store.deleteDoseForUndo(source.id, "food-delete"))
        store.suppressExternalRef("food:F:caffeine", "later-deletion", 1234)
        reopen()
        assertTrue(runCatching { store.restoreDeletedDose(source.id, "food-delete") }.getOrNull() != true)
        assertNull(store.getDoseById(source.id))
        assertTrue(store.doseRetired(source.id))
        assertTrue(store.isExternalRefSuppressed("food:F:caffeine"))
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

    @Test fun editMissingOccurrenceCannotInsertIt() {
        assertTrue(runCatching { store.updateDose(a) }.isFailure)
        assertNull(store.getDoseById(a.id))
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
