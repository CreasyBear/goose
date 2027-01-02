package com.noop.ui.trends

import com.noop.data.TrendLane
import com.noop.data.TrendMetric
import org.junit.Assert.assertEquals
import org.junit.Test

/** How Trends words a value: sleep in hours and minutes, every other lane as before. */
class TrendsWordsTest {

    @Test
    fun sleepReadsHoursAndMinutesWithNoZeroPadding() {
        assertEquals("7h 9m", TrendsWords.value("SLEEP", 429.0))
        assertEquals("7h 9m", TrendsWords.value(TrendLane.SLEEP.name, 429.4))
        assertEquals("7h 12m", TrendsWords.value("sleep", 432.0))
        assertEquals("0h 45m", TrendsWords.value("deep", 45.0))
        assertEquals("1h 30m", TrendsWords.value("rem", 89.6))
        assertEquals("8h 0m", TrendsWords.value("sleep", 480.0))
    }

    @Test
    fun aSleepChangeReadsSignedWholeMinutesAsTheIphonePrintsIt() {
        assertEquals("+18m", TrendsWords.delta("sleep", 18.0))
        assertEquals("−18m", TrendsWords.delta(TrendLane.SLEEP.name, -18.2))
        assertEquals("+78m", TrendsWords.delta("sleep", 78.0))
        assertEquals("+5m", TrendsWords.delta("deep", 4.6))
        assertEquals("—", TrendsWords.delta("sleep", null))
        assertEquals("—", TrendsWords.delta("sleep", Double.NaN))
    }

    @Test
    fun aChangeThatRoundsToZeroPrintsPlusMinusZeroNeverASignedZero() {
        assertEquals("±0m", TrendsWords.delta("sleep", 0.0))
        assertEquals("±0m", TrendsWords.delta("sleep", -0.3))
        assertEquals("±0 ms", TrendsWords.delta("hrv", 0.4))
        assertEquals("±0 bpm", TrendsWords.delta("rhr", -0.2))
        assertEquals("±0%", TrendsWords.delta("recovery", 0.0))
        assertEquals("±0.0", TrendsWords.delta("weight", -0.04))
        assertEquals("−1m", TrendsWords.delta("sleep", -0.6))
    }

    @Test
    fun everyOtherLaneKeepsItsWords() {
        assertEquals("47 ms", TrendsWords.value(TrendLane.HRV.name, 47.2))
        assertEquals("59 bpm", TrendsWords.value("rhr", 58.6))
        assertEquals("81%", TrendsWords.value(TrendLane.RECOVERY.name, 81.0))
        assertEquals("96%", TrendsWords.value(TrendLane.SPO2.name, 96.0))
        assertEquals("14.0", TrendsWords.value(TrendMetric.STRAIN.name, 14.0))
        assertEquals("+4 ms", TrendsWords.delta("hrv", 4.0))
        assertEquals("−2 bpm", TrendsWords.delta("rhr", -2.0))
        assertEquals("+3%", TrendsWords.delta("recovery", 3.0))
    }
}
