package com.noop.ui.biohack

import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.SaidRefusal
import com.noop.ui.recovery.RecoveryRead
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoseDetailDayTest {
    private val monday = LocalDate.of(2026, 12, 21)
    private val tuesday = monday.plusDays(1)
    private val zone = ZoneOffset.ofHours(8)
    private val boundary = tuesday.atTime(4, 0).toEpochSecond(zone)
    private val tapped = DoseEvent(
        "tapped", "caffeine", "Caffeine", 100.0, boundary - 60, 5.0, utcOffsetSeconds = zone.totalSeconds,
    )
    private val earlier = tapped.copy(id = "earlier", takenAtEpochSec = boundary - 3_600)
    private val store = InMemoryBiohackStore(emitMutationSignal = false).apply {
        logDose(earlier)
        logDose(tapped)
    }

    // Rebuild the detail's selection with the same route after the journal refreshes.
    private fun page(date: LocalDate, id: String?, phone: ZoneOffset = zone, movedId: String? = null) = DoseFacts(
        id = tapped.compoundId, date = date, today = tuesday, zone = phone, now = boundary + 3_600,
        day = null, hasFailed = false, doseId = id, deletedId = null, movedId = movedId,
        reads = DosePageReads(
            all = RecoveryRead.Done(store.listAllDoses()), injections = emptyList(), detail = RecoveryRead.NotLoaded,
            openVials = RecoveryRead.NotLoaded, vialInUse = null, hasVial = false, injectedBy = null, sites = null, program = null,
        ),
    )

    @Test fun movingAcrossFourLeavesMondayWithoutAnOpenDoseOrReplacement() {
        assertEquals(tapped, page(monday, tapped.id).open)
        DoseEdit.of(tapped, tapped.doseUnit).copy(takenAt = boundary).saveTo(store, tapped, zone, false)
        val moved = requireNotNull(store.getDoseById(tapped.id))
        assertEquals(tuesday, doseDay(moved, zone))
        assertEquals(moved, page(tuesday, tapped.id).open)
        val refreshed = page(monday, tapped.id)
        assertEquals(monday, refreshed.date)
        assertEquals(listOf(earlier), refreshed.doses)
        assertNull(refreshed.open)
    }

    @Test fun earlierTapSameDayEditAndRefusedMoveKeepTheExactDose() {
        assertEquals(earlier, page(tuesday, earlier.id).open)
        val edit = DoseEdit.of(earlier, earlier.doseUnit)
        edit.copy(takenAt = boundary - 120).saveTo(store, earlier, zone, false)
        val saved = requireNotNull(store.getDoseById(earlier.id))
        assertEquals(boundary - 120, saved.takenAtEpochSec)
        assertEquals(saved, page(monday, earlier.id).open)
        val stale = runCatching { edit.copy(takenAt = boundary).saveTo(store, earlier, zone, false) }
        assertTrue(stale.exceptionOrNull() is SaidRefusal)
        assertEquals(saved, page(monday, earlier.id).open)
        assertEquals(tapped, page(monday, tapped.id).open)
    }

    @Test fun allDosesCountsBothDaysAndOpensEachIdOnItsCaptureDayAfterTravel() {
        DoseEdit.of(tapped, tapped.doseUnit).copy(takenAt = boundary).saveTo(store, tapped, zone, false)
        val later = requireNotNull(store.getDoseById(tapped.id))
        // In UTC both events are on Monday. At capture the second is on Tuesday.
        val oldPage = page(monday, earlier.id, ZoneOffset.UTC)
        assertEquals(earlier, oldPage.open)
        assertEquals(listOf(earlier), oldPage.doses)
        assertTrue(oldPage.hasOtherDoses)
        assertEquals(2, oldPage.historyCount)
        val destinations = mutableListOf<Pair<String, Long>>()
        for (dose in listOf(later, earlier)) {
            oldPage.openHistoryDose(dose) { id, day ->
                destinations += id to day
                assertEquals(dose, page(LocalDate.ofEpochDay(day), id, ZoneOffset.UTC).open)
            }
        }
        assertEquals(listOf(later.id to tuesday.toEpochDay(), earlier.id to monday.toEpochDay()), destinations)
        assertEquals(monday, oldPage.date)
    }

    @Test fun aMoveClearsTheCompoundSelectionWhileTheOldReadIsStillMounted() {
        val edit = DoseEdit.of(tapped, tapped.doseUnit)
        assertEquals(tapped, page(monday, null).open)
        assertFalse(edit.copy(takenAt = boundary - 120).movesDay(tapped, zone))
        assertTrue(edit.copy(takenAt = boundary).movesDay(tapped, zone))
        val oldRead = page(monday, null, movedId = tapped.id)
        assertNull(oldRead.open)
        assertEquals(listOf(earlier), oldRead.doses)
        assertEquals(2, oldRead.historyCount)
        // With the move cleared and the original read restored the compound selects its last dose again.
        assertEquals(tapped, page(monday, null, movedId = null).open)
    }

    @Test fun movingBackAcrossFourAlsoClearsTheOpenDose() {
        val later = tapped.copy(id = "later", takenAtEpochSec = boundary)
        store.logDose(later)
        val edit = DoseEdit.of(later, later.doseUnit)
        assertFalse(edit.copy(note = "Evening").movesDay(later, ZoneOffset.UTC))
        val move = edit.copy(takenAt = boundary - 120)
        assertTrue(move.movesDay(later, zone))
        move.saveTo(store, later, zone, false)
        val oldPage = page(tuesday, later.id, movedId = later.id)
        assertNull(oldPage.open)
        assertEquals(listOf(tapped, earlier), oldPage.doses)
        assertEquals(boundary - 120, page(monday, later.id).open?.takenAtEpochSec)
    }
}
