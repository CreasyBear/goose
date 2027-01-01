package com.noop.ui.presenter

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackFileGate
import com.noop.core.CalendarRequest
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.CoreStoreError
import com.noop.core.EpochSeconds
import com.noop.core.LogicalDay
import com.noop.core.Result
import com.noop.core.SaveVialIntent
import com.noop.core.SupplyContext
import com.noop.core.SupplyHost
import com.noop.core.SupplyPort
import com.noop.core.SupplyReceipt
import com.noop.core.VialDraftInput
import com.noop.core.VialInput
import com.noop.core.WeekZone
import com.noop.core.requireStore
import com.noop.readmodel.CalendarDetails
import com.noop.readmodel.CompoundLibraryState
import com.noop.readmodel.InventoryVial
import com.noop.readmodel.RecipesState
import com.noop.readmodel.SupplyCatalog
import com.noop.readmodel.SupplyUnit
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The real Supply adapter, file gate, writer and packaged Swift core against a disposable journal. */
@RunWith(AndroidJUnit4::class)
class VialConfirmationIT {
    @Test fun rolloverInsideAdmissionRejectsOldPreviewUntilFreshSave() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val admission = checkNotNull(NoopApplication.writerAdmissionOrNull(app))
        val generation = admission.currentGeneration()
        val folder = File(app.cacheDir, "vial-confirmation-" + UUID.randomUUID())
        val path = File(folder, "journal.sqlite").absolutePath
        val four = Instant.parse("2026-12-19T04:00:00Z").epochSecond
        var now = four - 60
        val zone = CoreGooseWire.ZoneRecord.UTC
        val host = object : SupplyHost {
            override fun <T> withJournal(block: () -> T) = BiohackFileGate.journal.swiftSide(block)
            override suspend fun admit(block: () -> SupplyReceipt): SupplyReceipt {
                val result = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, generation) {
                    now = four
                    block()
                }
                check(result is ProcessWriterAdmission.AdmissionResult.Executed)
                return result.value
            }
            override suspend fun assess(draft: VialInput) = draft.assessVial(now, zone, path)
            override fun catalog(): SupplyCatalog = error("Unexpected catalog read")
            override fun library(lots: List<InventoryVial>): CompoundLibraryState = error("Unexpected library read")
            override fun calendar(request: CalendarRequest): CalendarDetails = error("Unexpected calendar read")
            override suspend fun recipes(): RecipesState = error("Unexpected recipes read")
        }
        suspend fun capture(journal: String = path) = SupplyContext.capture(
            host, journal, generation, WeekZone.UTC, EpochSeconds(now),
            LogicalDay(LocalDate.parse(if (now < four) "2026-12-18" else "2026-12-19")),
        ).requireStore()
        val port = SupplyPort.Default
        val draft = VialInput(compoundId = "semaglutide_sc", amount = 10.0, unit = SupplyUnit.MG,
            diluentMl = 2.0, dose = 250.0, doseUnit = SupplyUnit.MCG, useWithinDays = 30)
        try {
            assertTrue(folder.mkdirs())
            CoreBiohack.ensureSchema(dbPath = path, zone = zone, nowEpochSec = now)
            val revision = CoreBiohack.journalRevision(path, zone, now)
            val shown = port.vialDraft(VialDraftInput(capture(), draft)).requireStore()
            assertEquals("2026-12-18", shown.state.now.mixedDayIso)
            assertEquals("2027-01-17", shown.state.now.lastDayIso)
            val first = port.saveVial(SaveVialIntent(capture(), shown) { EpochSeconds(now) })
            assertEquals(Result.Err(CoreStoreError.Stale), first)
            assertEquals(revision, CoreBiohack.journalRevision(path, zone, now))
            val refreshed = port.vialDraft(VialDraftInput(capture(), draft)).requireStore()
            assertEquals("2026-12-19", refreshed.state.now.mixedDayIso)
            assertEquals("2027-01-18", refreshed.state.now.lastDayIso)
            val other = File(folder, "other.sqlite").absolutePath
            CoreBiohack.ensureSchema(dbPath = other, zone = zone, nowEpochSec = now)
            val wrongSource = port.saveVial(SaveVialIntent(capture(other), refreshed) { EpochSeconds(now) })
            assertEquals(Result.Err(CoreStoreError.Stale), wrongSource)
            assertEquals(revision, CoreBiohack.journalRevision(other, zone, now))
            val saved = port.saveVial(SaveVialIntent(capture(), refreshed) { EpochSeconds(now) }).requireStore()
            assertTrue(saved.changed && saved.id.isNotBlank())
            val duplicate = port.saveVial(SaveVialIntent(capture(), refreshed) { EpochSeconds(now) })
            assertEquals(Result.Err(CoreStoreError.Stale), duplicate)
            assertEquals(revision + 1, CoreBiohack.journalRevision(path, zone, now))
        } finally {
            folder.deleteRecursively()
        }
    }
}
