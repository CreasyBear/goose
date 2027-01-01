package com.noop.biohack

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.data.CannedDue
import com.noop.data.DueReads

/** Today's due row: Log, Undo, Log again must log the slot again (the Undo retires the first capture). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DueDoseRelogTest {
    private val day = LocalDate.of(2026, 12, 1)
    private val zone = ZoneOffset.UTC

    private fun relog(store: BiohackStore) = runBlocking {
        DemoPkScenarios.seedSyntheticFixture(store, day, DemoPkScenario.ALL, zone)
        val now = day.atTime(9, 0).toEpochSecond(zone)
        suspend fun items() = DueReads.day(CannedDue.source(store, zone), ClinicalCatalog.ALL, now).items
        val due = items().first { it.compoundId == "creatine_monohydrate" }
        val at = day.atTime(8, 0).toEpochSecond(zone)
        fun logged() = store.listAllDoses().filter { it.externalRefId == due.slotKey }
        fun stillDue() = runBlocking { items().any { it.slotKey == due.slotKey } }

        // Today's Log and Undo, using distinct per-commit capture IDs (3C).
        val first = due.toConfirmDoseEvent(at)
        assertTrue(first.id != due.slotKey)
        assertTrue(store.confirmScheduledDose(due.scheduleId, due.slotKey, first))
        assertTrue(store.deleteDose(first.id))
        assertTrue(stillDue())

        val second = due.toConfirmDoseEvent(at + 60)
        assertTrue(second.id != first.id && second.id != due.slotKey)
        assertTrue(store.confirmScheduledDose(due.scheduleId, due.slotKey, second))
        assertEquals(1, logged().size)
        assertEquals(at + 60, logged().single().takenAtEpochSec)
        assertTrue(!stillDue())
        // Replaying the first capture's Undo receipt MUST NOT delete the retake!
        assertTrue(!store.deleteDose(first.id))
        assertEquals(1, logged().size)
        // A second tap on the same Log still inserts nothing.
        assertTrue(!store.confirmScheduledDose(due.scheduleId, due.slotKey, due.toConfirmDoseEvent(at + 60)))

        assertTrue(store.deleteDose(second.id))
        assertEquals(0, logged().size)
        assertTrue(stillDue())
    }

    @Test fun `in-memory store logs a due dose again after Undo`() = relog(InMemoryBiohackStore())

    @Test fun `sqlite store logs a due dose again after Undo`() {
        val store = FakeCoreBiohackSeam.openStore(RuntimeEnvironment.getApplication(), "relog_${UUID.randomUUID()}.sqlite")
        try { relog(store) } finally { store.close() }
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
