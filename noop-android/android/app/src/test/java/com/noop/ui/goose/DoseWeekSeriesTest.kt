package com.noop.ui.goose

import com.noop.ui.biohack.*

import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.PkDoseNightContext
import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DoseWeekSeriesTest {
    @Test fun weekCoversSevenDaysWithATickPerDayAndTheDoseMarked() {
        val spec = PkCompoundCatalog.TIRZEPATIDE_SC
        val taken = 1_700_000_000L
        val start = taken - 6 * 3600L
        val end = taken + 7 * 24 * 3600L
        val curve = PkEngine.evaluateCurve(spec, listOf(PkDoseInput("d", spec.id, spec.defaultDose, taken, spec.defaultRoute)), start, end, 3600L)
            as PkCurveResult.SystemicMassCurve
        val night = taken + 10 * 3600L
        val snapshot = PkDoseActivityDetailSnapshot(
            DoseEvent("d", spec.id, spec.name, 5.0, taken, 5.5), spec, isLongActingWeekly = true,
            windowStartEpochSec = start, windowEndEpochSec = end, activeWindowStartEpochSec = taken,
            activeWindowEndEpochSec = taken + 72 * 3600L, curve = curve, mealEpochsSec = emptyList(),
            sessionNotes = emptyList(), activeWorkouts = emptyList(), activeWindowMeanHrBpm = null,
            activeWindowPeakHrBpm = null, daytimeStressMean = null,
            thatNight = PkDoseNightContext(sleepStartEpochSec = night), thisDayOutcome = PkDayBodyOutcome("x"), similarDays = emptyList(),
        )
        val series = buildWeekSeries(snapshot, ZoneOffset.UTC)!!
        assertTrue(series.points.last().epochS!! - series.points.first().epochS!! >= 6 * 24 * 3600L)
        assertTrue(series.xTicks.size >= 7)
        assertEquals(listOf("Dose"), series.markers.map { it.label }.filter { it == "Dose" })
        assertTrue(series.markers.any { it.label.startsWith("Sleep") })
    }
}
