package com.noop.biohack

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The first dose after the update of a phone in use, through the app's own preview and save. It breaks when the dose is not
 * stored, or when storing it changes a record that the old app wrote.
 */
@RunWith(AndroidJUnit4::class)
class V022PostUpgradeWriteIT {
    private val folder = File(ApplicationProvider.getApplicationContext<Context>().cacheDir, "v022-write-${UUID.randomUUID()}")
    private val journal = File(folder, "goose_biohack.sqlite")

    @After
    fun removeTheJournal() {
        folder.deleteRecursively()
    }

    @Test
    fun theFirstDoseAfterTheUpdateIsStoredAndNoOldRecordChanges() = runBlocking {
        val nowMs = 1_798_074_000_000L
        val nowSec = nowMs / 1_000L
        val zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, Instant.ofEpochSecond(nowSec))
        V5Journal.write(journal)
        CoreBiohack.ensureSchema(dbPath = journal.absolutePath, zone = zone, nowEpochSec = nowSec)
        val updated = V5Journal.records(journal)

        // A compound that has a dose already and no count, so nothing but the dose is to change.
        val draft = CoreBiohack.DoseDraftWire(
            requestId = "after-the-update-${UUID.randomUUID()}",
            compoundId = "magnesium_glycinate",
            compoundName = "Magnesium Glycinate",
            amount = CoreBiohack.DoseAmountDraftWire.Known(300.0, "mg"),
            route = "ORAL",
            formulation = "IMMEDIATE_RELEASE",
            whenDraft = CoreBiohack.DoseWhenDraftWire.At(nowSec),
            note = "the first one after the update",
            zoneId = "UTC",
        )
        val preview = CoreGoose.doseCommitPreview(draft = draft, nowMs = nowMs, zone = zone, zoneId = "UTC")
        assertTrue("nothing stands against this dose: ${preview.blockers}", preview.blockers.isEmpty())
        val commit = CoreBiohack.commitDose(
            dbPath = journal.absolutePath, zone = zone, draft = draft, draftHash = preview.draftHash, tapEpochMs = nowMs + 1_000L,
        )
        assertEquals("COMMITTED", commit.status)

        val after = V5Journal.records(journal)
        V5Journal.assertKept(updated, after)
        assertEquals(setOf("text ${commit.doseId}"), V5Journal.added(updated, after)["dose_logs"])
        val store = CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.READ_ONLY, journal.absolutePath, ZoneOffset.UTC, 1L, null))
        val saved = try { checkNotNull(store.getDoseById(commit.doseId)) } finally { store.close() }
        assertEquals(300.0, saved.doseAmount, 0.0)
        assertEquals("the first one after the update", saved.note)
    }
}
