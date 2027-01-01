package com.noop.ui.biohack

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.noop.NoopApplication
import com.noop.biohack.BiohackFileGate
import com.noop.biohack.BiohackStoreHandle
import com.noop.biohack.BiohackStoreMode
import com.noop.biohack.CoreBiohackStore
import com.noop.biohack.DoseEvent
import com.noop.biohack.DoseRouteOrigin
import com.noop.biohack.JournalQuantity
import com.noop.biohack.UndoAnswer
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreBiohack
import com.noop.core.CoreDoseRules
import com.noop.core.CoreGooseWire
import com.noop.domain.GooseSessionClocks
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WordedDoseReplacementIT {
    @Test fun replaceReopenAndUndoRestoreTheExactWordsAndOmittedRoute() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val path = File(context.cacheDir, "worded-edit-${UUID.randomUUID()}.sqlite").absolutePath
        val zone = ZoneOffset.UTC
        val clock = GooseSessionClocks.current()
        val at = clock.nowSec() - 300
        val generation = NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L
        fun open() = CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.LIVE, path, zone, generation, null))
        assertTrue(CoreBiohack.available)
        assertNull(CoreBiohack.callSeam)
        try {
            CoreBiohack.ensureSchema(
                dbPath = path, zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(at)), nowEpochSec = at,
            )
            val words = JournalQuantity("2.50", "level scoops")
            val original = DoseEvent(
                "worded", "magnesium_glycinate", "Magnesium Bisglycinate", 0.0, at, 6.0,
                doseUnknown = true, journalQuantity = words, utcOffsetSeconds = 0,
            ).withRouteOrigin(DoseRouteOrigin.Omitted)
            val first = open().use { store ->
                store.logDose(original)
                val source = checkNotNull(store.getDoseById(original.id))
                val edit = DoseEdit.of(source, DoseUnit.MG).copy(note = "Evening")
                checkNotNull(edit.saveTo(store, source, zone, false))
            }
            val replacement = open().use { store ->
                val source = checkNotNull(store.getDoseById(original.id))
                assertEquals(words, source.journalQuantity)
                assertEquals(DoseRouteOrigin.Omitted, source.routeOrigin)
                val blank = DoseEdit.of(source, DoseUnit.MG).chooseUnit(CoreDoseRules.DoseEntry("", DoseUnit.MG))
                val edit = blank.copy(entry = blank.entry.copy(amountText = "125.5"))
                checkNotNull(edit.saveTo(store, source, zone, false))
            }
            assertNotEquals(first, replacement)
            open().use { store ->
                val saved = store.listAllDoses().single()
                assertEquals(original.id, saved.id)
                assertEquals(DoseRouteOrigin.Omitted, saved.routeOrigin)
                assertEquals(DoseUnit.MG, saved.doseUnit)
                assertEquals(125.5, saved.doseAmount, 0.0)
                assertEquals(125.5, saved.doseMg, 0.0)
                assertFalse(saved.doseUnknown)
                assertNull(saved.journalQuantity)
                assertEquals(UndoAnswer.Done, store.undo(replacement, clock.nowMs()))
            }
            open().use { store ->
                val restored = store.listAllDoses().single()
                assertEquals(original.id, restored.id)
                assertEquals(words, restored.journalQuantity)
                assertEquals("Evening", restored.note)
                assertEquals(DoseRouteOrigin.Omitted, restored.routeOrigin)
                assertTrue(restored.toPkDoseInput().doseUnknown)
                assertTrue(store.undoable(clock.nowMs()).any { it.id == first })
            }
        } finally {
            BiohackFileGate.journal.kotlinSide {
                for (suffix in listOf("", "-wal", "-shm")) File(path + suffix).delete()
            }
        }
    }
}
