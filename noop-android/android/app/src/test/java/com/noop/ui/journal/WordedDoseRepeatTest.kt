package com.noop.ui.journal

import android.app.Application
import com.noop.ProcessWriterAdmission
import com.noop.biohack.DoseEvent
import com.noop.biohack.DoseRouteOrigin
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.JournalQuantity
import com.noop.biohack.SaidRefusal
import com.noop.biohack.UnreadableDose
import com.noop.biohack.pk.Route
import com.noop.core.CaptureCommand
import com.noop.core.CoreCapture
import com.noop.ui.presenter.LogDoseReads
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WordedDoseRepeatTest {
    private val day = LocalDate.of(2026, 12, 29)
    private val now = day.atTime(12, 0).toEpochSecond(ZoneOffset.UTC)
    private val words = DoseEvent(
        "words", "magnesium_glycinate", "Magnesium Glycinate", 0.0, now - 60, 6.0,
        doseUnknown = true, journalQuantity = JournalQuantity("2", "scoops"), note = "Evening",
        route = Route.ORAL, utcOffsetSeconds = 0,
    )
    private val numeric = words.copy(
        id = "number", takenAtEpochSec = now - 120, doseMg = 120.0, doseAmount = 120.0,
        doseUnknown = false, journalQuantity = null, route = Route.SUBLINGUAL,
    )
    private val absent = words.copy(id = "absent", journalQuantity = null)
    private val store = InMemoryBiohackStore(emitMutationSignal = false)

    @Test fun onlyTheRepresentableDoseCanBeRepeatedAndOnlyNumbersCanBeUsual() {
        val excluded = listOf(
            words, numeric.withRouteOrigin(DoseRouteOrigin.Omitted),
            numeric.withRouteOrigin(DoseRouteOrigin.Unrecognized("other")),
            absent.copy(unreadable = UnreadableDose()),
        )
        assertNull(JournalDoses.lastRepeatable(excluded, now))
        assertEquals(numeric, JournalDoses.lastRepeatable(excluded + numeric, now))
        assertEquals(absent, JournalDoses.lastRepeatable(excluded + numeric + absent, now))
        assertEquals(listOf(numeric), LogDoseReads.latest(excluded + numeric + absent))
        val replaced = numeric.copy(id = words.id)
        assertEquals(replaced, JournalDoses.lastRepeatable(listOf(replaced), now))
        assertEquals(listOf(replaced), LogDoseReads.latest(listOf(replaced)))
    }

    @Test fun repeatRechecksTheSelectedRowAfterAdmissionBeforeCallingSave() = runBlocking {
        val writer = ProcessWriterAdmission()
        val generation = writer.currentGeneration()
        val saved = mutableListOf<String>()
        store.logDose(words)
        store.logDose(numeric)
        store.logDose(absent)
        suspend fun dispatch(source: DoseEvent) {
            repeatJournalDose(source, writer, generation, store::getDoseById) { saved.add(source.id) }
        }
        val stale = numeric.copy(id = words.id)
        for (source in listOf(words, stale, numeric.copy(id = "gone"))) {
            assertTrue(runCatching { dispatch(source) }.exceptionOrNull() is SaidRefusal)
        }
        assertTrue(saved.isEmpty())
        dispatch(numeric)
        dispatch(absent)
        assertEquals(listOf(numeric.id, absent.id), saved)
        assertEquals(words, store.getDoseById(words.id))
    }

    @Test fun rankingAndDirectQuickLogRejectWordedAndStaleSourcesButKeepNumericIdentityAndUndo() {
        store.logDose(words)
        store.logDose(absent)
        store.logDose(numeric)
        val capture = CoreCapture({ store }, ZoneOffset.UTC, rpc = { op, args ->
            assertEquals("capture.suggestions", op)
            val history = JSONObject(args).getJSONArray("doseHistory")
            assertEquals(1, history.length())
            val item = history.getJSONObject(0).getJSONObject("item")
            """{"recents":[{"item":$item,"score":1}],"stacks":[],"journalHabits":[],"copyYesterday":[]}"""
        })
        val choice = capture.suggestions(day, now, emptyList(), emptyList()).choices.single().command
        assertEquals(CaptureCommand.Dose(numeric), choice)
        val original = store.listAllDoses()
        for (source in listOf(words, numeric.copy(id = words.id))) {
            val failure = runCatching { capture.quickLog(CaptureCommand.Dose(source), day, now) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(original, store.listAllDoses())
        }
        val undo = capture.quickLog(choice, day, now)
        val added = store.listAllDoses().single { it.takenAtEpochSec == now }
        assertEquals(original.size + 1, store.listAllDoses().size)
        assertEquals(numeric.copy(id = added.id, takenAtEpochSec = now), added)
        undo.perform()
        assertEquals(original, store.listAllDoses())
    }
}
