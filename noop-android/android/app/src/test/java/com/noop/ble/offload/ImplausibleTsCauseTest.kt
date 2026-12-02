package com.noop.ble.offload

import com.noop.ble.ClockRef
import com.noop.ble.SyntheticStrapHistory
import com.noop.protocol.DeviceFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImplausibleTsCauseTest {

    private val wallNow = 1_760_000_000L

    @Test
    fun classifiesAllFourCausesAndPlausibleTimestamps() {
        assertEquals(ImplausibleTsCause.LOST_RTC, ImplausibleTsClassifier.classify(0L, wallNow))
        assertEquals(ImplausibleTsCause.LOST_RTC, ImplausibleTsClassifier.classify(63_071_999L, wallNow))
        assertEquals(ImplausibleTsCause.FAR_PAST, ImplausibleTsClassifier.classify(63_072_000L, wallNow))
        assertEquals(ImplausibleTsCause.FAR_PAST, ImplausibleTsClassifier.classify(1_699_999_999L, wallNow))
        assertEquals(ImplausibleTsCause.FUTURE, ImplausibleTsClassifier.classify(wallNow + 86_401L, wallNow))
        assertEquals(
            ImplausibleTsCause.OUTSIDE_SESSION_WINDOW,
            ImplausibleTsClassifier.classify(
                unix = wallNow - 30L * 86_400L,
                wallNowUnix = wallNow,
                sessionOldestUnix = wallNow - 2L * 86_400L,
                sessionNewestUnix = wallNow,
            ),
        )
        assertNull(
            ImplausibleTsClassifier.classify(
                unix = wallNow - 3_600L,
                wallNowUnix = wallNow,
                sessionOldestUnix = wallNow - 86_400L,
                sessionNewestUnix = wallNow,
            ),
        )
    }

    @Test
    fun tallyReconcilesExactSumAgainstReportedDroppedCount() {
        val frames = listOf(
            SyntheticStrapHistory.buildR18HistoricalRecord(1L, 120L, 60),
            SyntheticStrapHistory.buildR18HistoricalRecord(2L, wallNow + 5L * 86_400L, 62),
            SyntheticStrapHistory.buildR18HistoricalRecord(3L, wallNow - 100L, 64),
        )
        val tallied = ImplausibleTsClassifier.tally(
            frames = frames,
            family = DeviceFamily.WHOOP5,
            clockRef = ClockRef(wallNow.toInt(), wallNow.toInt()),
            sessionOldestUnix = null,
            sessionNewestUnix = null,
            reportedDroppedCount = 3,
            wallNowUnix = wallNow,
        )
        assertEquals(1, tallied[ImplausibleTsCause.LOST_RTC])
        assertEquals(1, tallied[ImplausibleTsCause.FUTURE])
        assertEquals(1, tallied[ImplausibleTsCause.UNCLASSIFIED])
        assertEquals(3, tallied.values.sum())
    }
}
