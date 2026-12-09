package com.noop.biohack

import android.app.Application
import kotlinx.coroutines.runBlocking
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

/** Today's due row: Log, Undo, Log again must log the slot again (the Undo retires the first capture). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DueDoseRelogTest {
    private val day = LocalDate.of(2026, 12, 1)
    private val zone = ZoneOffset.UTC

    private fun relog(store: BiohackStore) = runBlocking {
        DemoPkScenarios.seedIntoStore(store, day, DemoPkScenario.ALL, zone)
        val loader = PkSnapshotLoader(store, DemoPkScenarios.buildSyntheticTelemetrySource(day, DemoPkScenario.ALL, zone)!!)
        val due = loader.loadPendingTodaySchedules(day, zone = zone).first { it.compoundId == "tirzepatide_sc" }
        val at = day.atTime(8, 0).toEpochSecond(zone)
        fun logged() = store.listAllDoses().filter { it.externalRefId == due.slotKey }
        fun stillDue() = runBlocking { loader.loadPendingTodaySchedules(day, zone = zone).any { it.slotKey == due.slotKey } }

        // Today's Log and Undo, as GooseTodayScreen calls them.
        assertTrue(store.confirmScheduledDose(due.scheduleId, due.slotKey, due.toConfirmDoseEvent(at)))
        assertTrue(store.deleteDose(due.slotKey))
        assertTrue(stillDue())

        assertTrue(store.confirmScheduledDose(due.scheduleId, due.slotKey, due.toConfirmDoseEvent(at + 60)))
        assertEquals(1, logged().size)
        assertEquals(at + 60, logged().single().takenAtEpochSec)
        assertTrue(!stillDue())
        // A second tap on the same Log still inserts nothing.
        assertTrue(!store.confirmScheduledDose(due.scheduleId, due.slotKey, due.toConfirmDoseEvent(at + 60)))

        assertTrue(store.deleteDose(due.slotKey))
        assertEquals(0, logged().size)
        assertTrue(stillDue())
    }

    @Test fun `in-memory store logs a due dose again after Undo`() = relog(InMemoryBiohackStore())

    @Test fun `sqlite store logs a due dose again after Undo`() {
        val store = SqliteBiohackStore(RuntimeEnvironment.getApplication(), "relog_${UUID.randomUUID()}.sqlite")
        try { relog(store) } finally { store.close() }
    }
}
