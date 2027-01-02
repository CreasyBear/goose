package com.noop.ble.offload

import com.noop.protocol.DataRangeReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalTrimDetectorTest {

    private fun structured(trim: Long, write: Long = 2000L, cap: Long = 131_072L) = RangeSnapshot(
        parseMode = DataRangeReply.MODE_STRUCTURED,
        revision = 1,
        readPage = trim,
        writePage = write,
        trimPage = trim,
        wrapState = 0L,
        capacityPages = cap,
        recordEstimate = 100L,
        backlogPages = if (write >= trim) write - trim else (cap - trim) + write,
        estMin = 2L,
    )

    @Test
    fun detectsForwardAndWrapAroundExternalTrimWhenZeroAcksSent() {
        assertEquals(
            25L,
            ExternalTrimDetector.detectDeltaPages(
                previousRangeAfter = structured(trim = 100L),
                previousRangeBefore = null,
                currentRangeBefore = structured(trim = 125L),
                acksSentSincePrevious = 0,
            ),
        )
        // Wrap-around through capacity 1000: 990 -> 15 = 25 pages.
        assertEquals(
            25L,
            ExternalTrimDetector.detectDeltaPages(
                previousRangeAfter = null,
                previousRangeBefore = structured(trim = 990L, write = 50L, cap = 1_000L),
                currentRangeBefore = structured(trim = 15L, write = 50L, cap = 1_000L),
                acksSentSincePrevious = 0,
            ),
        )
    }

    @Test
    fun returnsNullWhenAcksSentOrRangeHeuristicOrRingFaultedOrCapacityChanged() {
        assertNull(
            ExternalTrimDetector.detectDeltaPages(
                previousRangeAfter = structured(trim = 100L),
                previousRangeBefore = null,
                currentRangeBefore = structured(trim = 125L),
                acksSentSincePrevious = 1,
            ),
        )
        assertNull(
            ExternalTrimDetector.detectDeltaPages(
                previousRangeAfter = RangeSnapshot(parseMode = DataRangeReply.MODE_HEURISTIC),
                previousRangeBefore = null,
                currentRangeBefore = structured(trim = 125L),
                acksSentSincePrevious = 0,
            ),
        )
        assertNull(
            ExternalTrimDetector.detectDeltaPages(
                previousRangeAfter = structured(trim = 100L, write = 250L, cap = 1000L),
                previousRangeBefore = null,
                currentRangeBefore = structured(trim = 125L, write = 250L, cap = 2000L),
                acksSentSincePrevious = 0,
            ),
        )
        assertNull(
            ExternalTrimDetector.detectDeltaPages(
                previousRangeAfter = structured(trim = 100L).copy(ringFault = "CAPACITY_ZERO"),
                previousRangeBefore = null,
                currentRangeBefore = structured(trim = 125L),
                acksSentSincePrevious = 0,
            ),
        )
    }
}
