package com.noop.ui.goose

import com.noop.biohack.pk.PkCompoundCatalog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.noop.ui.today.GooseDayOnBoardMath

class GooseDayOnBoardMathTest {
    private fun model(f: PkDisplayFixture, onset: Long? = null) = runBlocking {
        GooseDayOnBoardMath.build(f.snapshot(), f.at(0), f.at(0, offsetDays = 1), onset, f.zone)!!
    }

    @Test fun everyCompoundIsScaledToItsOwnPeakOnOneSharedAxis() {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(8), amount = 200.0, id = "coffee")
        f.dose(PkCompoundCatalog.L_THEANINE, f.at(13), id = "theanine")
        val m = model(f)
        assertEquals(setOf(PkCompoundCatalog.CAFFEINE.id, PkCompoundCatalog.L_THEANINE.id), m.series.map { it.compoundId }.toSet())
        m.series.forEach { s ->
            assertEquals(m.sampleEpochs.size, s.shares.size)
            assertEquals(1.0, s.shares.filterNotNull().max(), 1e-9)
        }
        val caffeine = m.series.first { it.compoundId == PkCompoundCatalog.CAFFEINE.id }
        // No value before the dose: the curve starts at its source instant.
        assertTrue(m.sampleEpochs.zip(caffeine.shares).filter { it.first < f.at(8) }.all { (it.second ?: 0.0) == 0.0 })
        assertTrue(caffeine.peakEpochSec > f.at(8))
        assertTrue(caffeine.peakAmountText.endsWith("mg"))
    }

    @Test fun readoutGivesEveryCompoundsRealAmountWithUnitAndEstimate() {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(8), amount = 200.0, id = "coffee")
        f.dose(PkCompoundCatalog.ETHANOL, f.at(19), id = "wine")
        val m = model(f)
        val rows = GooseDayOnBoardMath.readoutAt(m, f.at(19, 45))
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.estimated })
        assertTrue(rows.first { it.compoundId == PkCompoundCatalog.CAFFEINE.id }.amountText.endsWith("mg"))
        assertTrue(rows.first { it.compoundId == PkCompoundCatalog.ETHANOL.id }.amountText.endsWith("g/dL"))
        assertTrue(GooseDayOnBoardMath.readoutAt(m, f.at(7)).isEmpty())
    }

    @Test fun eachDoseHasItsOwnMarkAndTiesAtOneMinuteBothComeBack() {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(8), amount = 80.0, id = "A")
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(14), amount = 80.0, id = "B")
        f.dose(PkCompoundCatalog.L_THEANINE, f.at(14), id = "C")
        val m = model(f)
        assertEquals(listOf("A", "B", "C"), m.marks.map { it.doseId })
        assertEquals(listOf("A"), GooseDayOnBoardMath.marksNear(m, f.at(8, 2), 300).map { it.doseId })
        assertEquals(setOf("B", "C"), GooseDayOnBoardMath.marksNear(m, f.at(14), 300).map { it.doseId }.toSet())
        assertTrue(GooseDayOnBoardMath.marksNear(m, f.at(11), 300).isEmpty())
    }

    @Test fun calloutsCarryClearedByAndLevelAtSleepOnset() {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(8), amount = 200.0, id = "coffee")
        val m = model(f, onset = f.at(23))
        val s = m.series.single()
        assertNotNull(s.clearedByEpochSec ?: s.sleepOnsetAmountText)
        assertNotNull(s.sleepOnsetAmountText)
        assertEquals(f.at(23), m.sleepOnsetEpochSec)
        assertNull(model(f, onset = f.at(2, offsetDays = 2)).sleepOnsetEpochSec)
    }

    @Test fun unknownAmountStaysAMarkWithoutAGuessedCurve() {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(9), id = "unknown", unknown = true)
        val m = model(f)
        assertEquals("amount not recorded", m.marks.single().amountText)
    }
}
