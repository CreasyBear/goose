package com.noop.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `ageless.snapshot` as `CoreAgeLess.swift` encodes it: every field reaches Kotlin, absent stays absent. */
class CoreAgeLessTest {
    @Test
    fun aWeekKeepsEveryFieldTheCoreSends() {
        val out = CoreAgeLess.parse(HealthspanFixtures.AGELESS)!!
        assertEquals("2026-12-08", out.today)
        assertEquals(listOf("2026-11-29", "2026-12-06"), out.weeks.map { it.day })
        val w = out.weeks.last()
        assertTrue(w.provisional)
        assertEquals(120, w.coveredDays)
        assertEquals(41.2, w.age, 0.0)
        assertEquals(44.0, w.actualAge, 0.0)
        assertEquals(-2.8, w.delta, 0.0)
        assertEquals(0.82, w.pace!!, 0.0)
        assertEquals("slowing", w.paceClass)
        assertEquals(41.61, w.projectedAge!!, 0.0)
        assertEquals("youngerSteady", w.narrative)
        assertEquals("sleepDuration", w.helper)
        assertEquals("restingHR", w.lever)
        assertEquals(CoreAgeLess.Lever("restingHR", 55.0, 52.0, -0.4), w.levers.first())
        assertEquals(-0.62, w.leversYears!!, 0.0)
        val rhr = w.domains.first { it.domain == "fitness" }.measures.first { it.component == "restingHR" }
        assertEquals(55.0, rhr.value!!, 0.0)
        assertEquals(52.0, rhr.target!!, 0.0)
        assertEquals(0.4, rhr.position!!, 0.0)
        assertEquals(false, rhr.trendRising)
        assertEquals(true, rhr.trendBetter)
        val lean = w.domains.first { it.domain == "fitness" }.measures.first { it.component == "leanMass" }
        assertNull(lean.value)
        assertNull(lean.years)
        assertNull(lean.position)
        assertNull(lean.trendRising)
    }

    @Test
    fun aWeekWithoutPaceKeepsPaceProjectionAndLeversNull() {
        val w = CoreAgeLess.parse(HealthspanFixtures.AGELESS)!!.weeks.first()
        assertFalse(w.provisional)
        assertNull(w.pace)
        assertNull(w.paceClass)
        assertNull(w.projectedAge)
        assertNull(w.leversYears)
        assertEquals(emptyList<CoreAgeLess.Lever>(), w.levers)
    }

    @Test
    fun noWeekYetCarriesTheGapNightsAndTheMissingCoreMeasures() {
        val out = CoreAgeLess.parse(HealthspanFixtures.AGELESS_BUILDING)!!
        assertEquals(emptyList<CoreAgeLess.Week>(), out.weeks)
        assertEquals(12, out.gapNights)
        // Mask 0b0101: bits 0 and 2 of `HealthspanWindow.coreComponents`.
        assertEquals(listOf("sleepDuration", "dailySteps"), out.gapMissing)
        val none = CoreAgeLess.parse("""{"weeks":[],"today":"2026-12-08"}""")!!
        assertNull(none.gapNights)
        assertEquals(emptyList<String>(), none.gapMissing)
    }

    @Test
    fun anErrorOrBrokenAnswerIsNoReading() {
        assertNull(CoreAgeLess.parse("""{"error":"noStore"}"""))
        assertNull(CoreAgeLess.parse("{"))
    }
}

/** `rhythm.snapshot` as `CoreRhythmAge.swift` encodes each of its three states. */
class CoreRhythmAgeTest {
    @Test
    fun aReadingKeepsTheCurveLevelsSentencesAndHistory() {
        val r = CoreRhythmAge.parse(HealthspanFixtures.RHYTHM_READING)!!
        assertEquals("reading", r.state)
        assertEquals(1.2, r.advance!!, 0.0)
        assertEquals(24, r.hourly.size)
        assertNull("an unobserved hour stays unknown, not zero", r.hourly[3])
        assertEquals(24, r.typical.size)
        assertEquals(1, r.movementLevel)
        assertEquals(2, r.contrastLevel)
        assertEquals(17, r.busiestStart)
        assertEquals("You moved most in the early evening.", r.daySentence)
        assertEquals("A walk before noon would lift your morning.", r.lever)
        assertEquals(listOf("2026-12-06" to 1.4, "2026-12-07" to 1.2), r.history)
    }

    @Test
    fun collectingKeepsItsHoursAndNoLevels() {
        val r = CoreRhythmAge.parse(HealthspanFixtures.RHYTHM_COLLECTING)!!
        assertEquals("collecting", r.state)
        assertEquals(10.5, r.collectedHours!!, 0.0)
        assertNull(r.advance)
        assertNull(r.movementLevel)
        assertNull(r.busiestStart)
        assertEquals(emptyList<Double?>(), r.hourly)
    }

    /**
     * DESIGN-SPEC-R5 §5.2 golden, over the fixture built from the pace: the least-squares slope of the weekly ages by
     * their own dates, × 52, is the pace within 0.05, and the six-month projection is `age + 0.5 × pace`
     * (`HealthspanPresentation.swift:78`). The page prints both verbatim; nothing biological is recomputed on Kotlin.
     */
    @Test
    fun theAgeLineAndThePaceAgreeAndTheProjectionIsHalfAYearOfPace() {
        val out = CoreAgeLess.parse(HealthspanFixtures.AGELESS_26W)!!
        assertEquals("one unpriced week is absent", 25, out.weeks.size)
        val xs = out.weeks.map { java.time.LocalDate.parse(it.day).toEpochDay() / 7.0 }
        val ys = out.weeks.map { it.age }
        val mx = xs.average()
        val my = ys.average()
        val slope = xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) } / xs.sumOf { (it - mx) * (it - mx) }
        val last = out.weeks.last()
        assertEquals(last.pace!!, slope * 52, 0.05)
        assertEquals(last.age + 0.5 * last.pace!!, last.projectedAge!!, 1e-6)
    }
}
