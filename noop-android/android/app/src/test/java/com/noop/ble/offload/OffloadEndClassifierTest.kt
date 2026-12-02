package com.noop.ble.offload

import org.junit.Assert.assertEquals
import org.junit.Test

class OffloadEndClassifierTest {

    @Test
    fun classifiesNoStartStrapEndedAppTimeoutAndStoreFailure() {
        assertEquals(
            OffloadEnd.NO_START,
            OffloadEndClassifier.classifyTimeout(totalFrames = 0, lastFrameWasEnd = false, endRepeats = 0),
        )
        assertEquals(
            OffloadEnd.STRAP_ENDED,
            OffloadEndClassifier.classifyTimeout(totalFrames = 10, lastFrameWasEnd = true, endRepeats = 4),
        )
        assertEquals(
            OffloadEnd.APP_TIMEOUT,
            OffloadEndClassifier.classifyTimeout(totalFrames = 10, lastFrameWasEnd = true, endRepeats = 3),
        )
        assertEquals(
            OffloadEnd.APP_TIMEOUT,
            OffloadEndClassifier.classifyTimeout(totalFrames = 10, lastFrameWasEnd = false, endRepeats = 4),
        )
        assertEquals(
            OffloadEnd.STORE_FAILURE,
            OffloadEndClassifier.classifyTimeout(totalFrames = 10, lastFrameWasEnd = true, endRepeats = 4, persistStalled = true),
        )
    }

    @Test
    fun trackerCountsIdenticalRepeatsWithZeroFramesBetweenAndResetsOnInterveningData() {
        val tracker = OffloadEndTracker()
        tracker.onStart()
        tracker.onDataFrame()
        tracker.onEnd("0102030405060708", 1_000L)
        assertEquals(0, tracker.endRepeats)

        tracker.onEnd("0102030405060708", 3_000L)
        tracker.onEnd("0102030405060708", 5_000L)
        tracker.onEnd("0102030405060708", 7_000L)
        tracker.onEnd("0102030405060708", 9_000L)
        assertEquals(4, tracker.endRepeats)

        val (end, msSince) = tracker.classifyIdleTimeout(nowMs = 69_000L, persistStalled = false)
        assertEquals(OffloadEnd.STRAP_ENDED, end)
        assertEquals(60_000L, msSince)

        // Intervening data frame resets the streak.
        tracker.onDataFrame()
        tracker.onEnd("0102030405060708", 70_000L)
        assertEquals(0, tracker.endRepeats)
        val (end2, _) = tracker.classifyIdleTimeout(nowMs = 130_000L, persistStalled = false)
        assertEquals(OffloadEnd.APP_TIMEOUT, end2)
    }
}
