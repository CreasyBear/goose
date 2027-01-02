package com.noop.ui.recovery

import com.noop.core.CoreRead
import com.noop.core.CoreUsualRange
import com.noop.core.CoreUsualRange.Range
import com.noop.corebridge.VitalsAdapter.Source
import com.noop.ui.VitalDirection
import com.noop.ui.VitalDirection.ADVERSE
import com.noop.ui.VitalDirection.FAVORABLE
import com.noop.ui.VitalDirection.IN_RANGE
import com.noop.ui.VitalDirection.NO_DATA
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.today.TodayAnswer
import com.noop.ui.today.TodayFacts
import com.noop.ui.today.TodayGolden
import com.noop.ui.today.TodayReads
import com.noop.ui.today.TodayVitals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorVitalsTest {
    private val date = RecoveryPageFixture.date
    private val day = RecoveryPageFixture.row(82.0).copy(spo2Source = "my-whoop")
    private val ranges = mapOf(
        "hrv" to Range.Own(66.0, 86.0, 28),
        "restingHr" to Range.Own(52.0, 57.0, 28),
        "respRate" to Range.Own(13.5, 14.8, 28),
        "skinTemp" to Range.Own(-0.2, 0.2, 28),
        "spo2" to Range.General(95.0, 100.0),
    )

    private fun today(row: CoreRead.Day, reads: TodayReads): GooseRowKind {
        val snapshot = TodayGolden.ofDay(date, RecoveryPageFixture.zone, row)
        return TodayVitals.row(TodayFacts(snapshot, failed = false, isToday = true, reads = reads))
    }

    @Test fun area5UsesTheSameFiveReadingsOnTodayHealthAndMore() {
        val reads = TodayReads(date = date, ranges = TodayAnswer.Known(CoreUsualRange.Ranges(ranges)))
        assertEquals(GooseRowKind.Link("5 of 5 in range or better"), today(day, reads))
        val monitor = MonitorVitals(date, day, ranges).page(Source.Sample, stressLink = true)
        assertEquals(5, monitor.count.assessed)
        assertEquals(5, monitor.count.inside)
        assertEquals(listOf("HRV"), monitor.count.better)
        val hrv = monitor.lines.single { it.label == "HRV" }
        assertEquals("91 ms", hrv.value)
        assertTrue(hrv.detail.startsWith("Better than usual · Usual 66 ms to 86 ms"))
        val scoring = RecoveryPageFixture.scoring
        val breathing = scoring.usual.getValue(RecoveryPart.Breathing).copy(range = ranges.getValue("respRate"))
        val more = RecoveryWords.vitalsInRange(RecoveryPageFixture.day().copy(row = day),
            scoring.copy(usual = scoring.usual + (RecoveryPart.Breathing to breathing)))
        assertEquals("5 of 5 vitals in range or better", more)
    }

    @Test fun bothEdgesAreInclusiveAndOnlyTheRightDirectionCanImprove() {
        fun check(row: CoreRead.Day, vararg expected: VitalDirection) {
            val vitals = MonitorVitals(date, row, ranges)
            assertEquals(expected.toList(), vitals.items.map { it.evaluation.direction })
        }
        check(day.copy(hrv = 66.0, restingHr = 52, respRate = 13.5, skinTempDev = -0.2, spo2 = 95.0),
            IN_RANGE, IN_RANGE, IN_RANGE, IN_RANGE, IN_RANGE)
        check(day.copy(hrv = 86.0, restingHr = 57, respRate = 14.8, skinTempDev = 0.2, spo2 = 100.0),
            IN_RANGE, IN_RANGE, IN_RANGE, IN_RANGE, IN_RANGE)
        check(day.copy(hrv = 65.0, restingHr = 51, respRate = 13.4, skinTempDev = -0.3, spo2 = 94.0),
            ADVERSE, FAVORABLE, FAVORABLE, ADVERSE, ADVERSE)
        check(day.copy(hrv = 87.0, restingHr = 58, respRate = 14.9, skinTempDev = 0.3, spo2 = 101.0),
            FAVORABLE, ADVERSE, ADVERSE, ADVERSE, NO_DATA)
        val oxygen = MonitorVitals(date, day, mapOf("spo2" to Range.General(94.0, 96.0)))
        assertEquals(listOf("Blood oxygen"), oxygen.count.better)
    }

    @Test fun missingInvalidAndCalibratingReadingsStayOutOfBothCounts() {
        val absent = day.copy(hrv = Double.NaN, restingHr = 0, respRate = -1.0, skinTempDev = 34.2, spo2 = null)
        assertNull(MonitorVitals(date, absent, ranges).summary())
        val unusable = mapOf(
            "hrv" to Range.Own(86.0, 66.0, 28),
            "restingHr" to Range.Own(Double.NaN, 57.0, 28),
            "respRate" to Range.TooFew(2, 7),
            "skinTemp" to Range.Own(33.0, 35.0, 28),
        )
        val page = MonitorVitals(date, day, unusable).page(Source.Live, stressLink = true)
        assertEquals(0, page.count.assessed)
        assertEquals(0, page.count.inside)
        assertTrue(page.lines.all { it.track == null })
        assertEquals("2 of 7 nights", page.lines.single { it.label == "Breathing" }.detail)
        assertEquals("Range unavailable", page.lines.single { it.label == "HRV" }.detail)
    }

    @Test fun aNewDayOrSourceCannotReuseThePreviousAssessment() {
        val yesterday = date.minusDays(1)
        val old = TodayReads(date = yesterday, ranges = TodayAnswer.Known(CoreUsualRange.Ranges(ranges)))
        assertEquals(GooseRowKind.Value(GooseShown.Loading), today(day, old))
        assertNull(MonitorVitals(yesterday, day, ranges).summary())
        val sample = MonitorVitals(date, day, ranges).page(Source.Sample, stressLink = true)
        val other = day.copy(hrv = null, spo2 = 90.0, spo2Source = "health-connect")
        val live = MonitorVitals(date, other, ranges).page(Source.Live, stressLink = true)
        assertEquals("Sample · $date", sample.source)
        assertEquals(date.toString(), live.source)
        assertEquals(3, live.count.inside)
        assertEquals(4, live.count.assessed)
        assertTrue(live.count.better.isEmpty())
        val oxygen = live.lines.single { it.label == "Blood oxygen" }
        assertTrue(oxygen.detail.contains("below range"))
        assertTrue(oxygen.detail.endsWith("Health Connect"))
        assertTrue(sample.lines.single { it.label == "Blood oxygen" }.detail.endsWith("WHOOP"))
    }
}
