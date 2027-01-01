package com.noop.ui.biohack

import android.app.Application
import com.noop.biohack.DoseEvent
import com.noop.biohack.DoseRouteOrigin
import com.noop.biohack.JournalQuantity
import com.noop.biohack.UnreadableDose
import com.noop.biohack.format.GooseDoseAction
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.biohack.format.button
import com.noop.biohack.format.deleteDoseButton
import com.noop.biohack.format.deletedDose
import com.noop.biohack.format.readout
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.core.CoreDoseRules
import com.noop.ui.capture.readout as stagedReadout
import com.noop.ui.capture.summary
import com.noop.ui.journal.JournalDoses
import com.noop.ui.presenter.SavingDose
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WordedDoseReadoutTest {
    private val name = "Magnesium Bisglycinate"
    private val day = LocalDate.of(2026, 12, 29)
    private val zone = ZoneOffset.UTC
    private val at = day.atTime(11, 31).toEpochSecond(zone)
    private val dose = DoseEvent(
        "words", "magnesium_glycinate", name, 0.0, at, 6.0, doseUnknown = true,
        journalQuantity = JournalQuantity("2", "scoops"), utcOffsetSeconds = 0,
    ).withRouteOrigin(DoseRouteOrigin.Omitted)

    @Test fun journalDeleteAndReceiptUseTheRecordedNumberAndUnit() {
        val amount = JournalDoses.amount(dose)
        assertEquals(GooseReadoutPart("2", "scoops"), amount.parts.single())
        assertEquals("2 scoops", amount.spoken)
        assertEquals("2 scoops", dose.recordedQuantity())
        assertEquals("Delete 2 scoops, Tue 29 Dec, 11:31", GooseFormatter.deleteDoseButton(amount, at, zone, day, 0))
        assertEquals("Deleted 2 scoops $name, Tue 29 Dec, 11:31", GooseFormatter.deletedDose(amount, name, at, zone, day, 0))
        val decimal = JournalQuantity("2.50", "level scoops")
        assertEquals(GooseReadoutPart("2.50", "level scoops"), decimal.readout.parts.single())
        assertEquals("2.50 level scoops", JournalDoses.amount(dose.copy(journalQuantity = decimal)).text)
    }

    @Test fun noteRouteAndTakenKeepThePaneHeadingFooterAndSavedNoticeInAgreement() {
        val note = DoseEdit.of(dose, DoseUnit.MG).copy(note = "Evening")
        val oral = note.copy(route = Route.ORAL)
        val later = oral.copy(takenAt = at + 240)
        fun footer(edit: DoseEdit) = GooseFormatter.savedSentence(
            listOf(edit.summary(name, draw = null, vialExpired = false)), edit.takenAt, zone, day,
        ).single()
        assertEquals("2 scoops $name, route not recorded, Tue 29 Dec, 11:31", footer(note))
        assertEquals(DoseRouteOrigin.Omitted, note.over(dose, zone).routeOrigin)
        assertEquals("2 scoops $name, oral, Tue 29 Dec, 11:31", footer(oral))
        assertEquals("2 scoops $name, oral, Tue 29 Dec, 11:35", footer(later))
        for (edit in listOf(note, oral, later)) {
            assertEquals("For 2 scoops $name", edit.paneLine(name))
            assertEquals("Saved 2 scoops $name", edit.savedNotice(name))
            assertNull(edit.quantity)
            val saved = edit.over(dose, zone)
            assertEquals(JournalQuantity("2", "scoops"), saved.journalQuantity)
            assertEquals("Evening", saved.note)
            assertTrue(saved.toPkDoseInput().doseUnknown)
            assertNull(saved.heldMg)
        }
        val replacement = later.copy(isUnknown = false, entry = CoreDoseRules.DoseEntry("125", DoseUnit.MG))
        assertEquals("125 mg $name, oral, Tue 29 Dec, 11:35", footer(replacement))
        assertNull(replacement.over(dose, zone).journalQuantity)
    }

    @Test fun absenceUnreadableAndNumericAreDistinctAndUnitlessTextNeverClaimsAnAmount() {
        val absent = dose.copy(journalQuantity = null)
        val unreadable = absent.copy(unreadable = UnreadableDose(10.0, "mg"))
        val numeric = absent.copy(doseUnknown = false, doseAmount = 25.0, doseMg = 25.0)
        assertNull(absent.recordedQuantity())
        assertEquals("Amount not recorded", JournalDoses.amount(absent).text)
        assertEquals("Delete dose, amount not recorded, Tue 29 Dec, 11:31",
            GooseFormatter.deleteDoseButton(JournalDoses.amount(absent), at, zone, day))
        assertEquals("cannot be read", unreadable.recordedQuantity())
        assertNull(JournalDoses.amount(unreadable).parts.single().unit)
        assertEquals("25 mg $name", GooseFormatter.dose(JournalDoses.amount(numeric), name))
        val unitless = GooseReadout(listOf(GooseReadoutPart("2 scoops")))
        assertEquals("$name, amount not recorded", GooseFormatter.dose(unitless, name))
    }

    @Test fun captureKeepsScaleWhenCountingAndUsesTheOriginalWordsForAnEdit() {
        val form = StagedIntakeItem.Dose(
            "form", ClinicalCatalog.MAGNESIUM_GLYCINATE, name, DoseQuantity(0.0, DoseUnit.MG), doseUnknown = true,
        )
        val saving = SavingDose(form, draw = null, vialExpired = false)
        val edit = saving.summary(dose, asksRoute = true)
        assertEquals(GooseReadoutPart("2", "scoops"), edit.amount.parts.single())
        assertNull(edit.route)
        assertEquals(Route.ORAL, saving.summary(dose, asksRoute = false).route)
        assertEquals("Log without amount", GooseFormatter.button(GooseDoseAction.Log, form.stagedReadout))
        val counted = form.copy(count = 3, journalQuantity = JournalQuantity("2.50", "scoops"))
        assertEquals(GooseReadoutPart("7.50", "scoops"), counted.stagedReadout.parts.single())
        assertEquals("Log 7.50 scoops", GooseFormatter.button(GooseDoseAction.Log, counted.stagedReadout))
        assertEquals("7.50 scoops $name, oral, now", GooseFormatter.savedSentence(
            listOf(saving.copy(dose = counted).summary(null, asksRoute = false)), null, zone, day,
        ).single())
    }
}
