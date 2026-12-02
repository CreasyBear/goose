package com.noop.ble.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistoryServedLatchTest {

    @Test
    fun latchesNoOnlyAfterThreeConsecutiveQualifyingAttemptsThenClearsOnDecodedAndResetsOnFirmwareChange() {
        var state: HistoryServedLatchState? = null
        // Empty history with backlog <= 6 must NOT qualify for NO.
        state = HistoryServedLatch.evaluate(
            previous = state, deviceKey = "dev_001", firmware = "50.41.1.0",
            attemptEndedAtMs = 1_000L, end = OffloadEnd.HISTORY_COMPLETE,
            recordsDecoded = 0, backlogPagesBefore = 6L, liveHrSeen = true, rangeBeforeStructured = true,
        )
        assertEquals(HistoryServedVerdict.UNKNOWN, state.verdict)
        assertEquals(0, state.qualifyingAttempts)

        // 2 qualifying attempts stay UNKNOWN.
        repeat(2) { i ->
            state = HistoryServedLatch.evaluate(
                previous = state, deviceKey = "dev_001", firmware = "50.41.1.0",
                attemptEndedAtMs = 2_000L + i * 1_000L, end = OffloadEnd.NO_START,
                recordsDecoded = 0, backlogPagesBefore = 50L, liveHrSeen = true, rangeBeforeStructured = true,
            )
            assertEquals(HistoryServedVerdict.UNKNOWN, state!!.verdict)
        }
        assertEquals(2, state!!.qualifyingAttempts)

        // 3rd qualifying attempt latches NO with sinceMs.
        state = HistoryServedLatch.evaluate(
            previous = state, deviceKey = "dev_001", firmware = "50.41.1.0",
            attemptEndedAtMs = 5_000L, end = OffloadEnd.APP_TIMEOUT,
            recordsDecoded = 0, backlogPagesBefore = 50L, liveHrSeen = true, rangeBeforeStructured = true,
        )
        assertEquals(HistoryServedVerdict.NO, state!!.verdict)
        assertEquals(5_000L, state!!.sinceMs)
        assertEquals(3, state!!.qualifyingAttempts)

        // Firmware change resets to UNKNOWN.
        val afterFwChange = HistoryServedLatch.evaluate(
            previous = state, deviceKey = "dev_001", firmware = "50.42.0.0",
            attemptEndedAtMs = 6_000L, end = OffloadEnd.ABORTED,
            recordsDecoded = 0, backlogPagesBefore = 50L, liveHrSeen = true, rangeBeforeStructured = true,
        )
        assertEquals(HistoryServedVerdict.UNKNOWN, afterFwChange.verdict)
        assertNull(afterFwChange.sinceMs)
        assertEquals(0, afterFwChange.qualifyingAttempts)

        // Any decoded record immediately sets YES.
        val afterDecoded = HistoryServedLatch.evaluate(
            previous = state, deviceKey = "dev_001", firmware = "50.41.1.0",
            attemptEndedAtMs = 7_000L, end = OffloadEnd.STRAP_ENDED,
            recordsDecoded = 1, backlogPagesBefore = 50L, liveHrSeen = true, rangeBeforeStructured = true,
        )
        assertEquals(HistoryServedVerdict.YES, afterDecoded.verdict)
        assertEquals(7_000L, afterDecoded.sinceMs)
        assertEquals(0, afterDecoded.qualifyingAttempts)
    }

    @Test
    fun silenceWithNoBacklogOrAnInterruptedStreakCannotReportNo() {
        fun evaluate(prev: HistoryServedLatchState?, backlog: Long, end: OffloadEnd) =
            HistoryServedLatch.evaluate(prev, "synthetic", "50.41.1.0", 100L, end, 0, backlog, true, true)
        var state = evaluate(null, 40, OffloadEnd.NO_START)
        state = evaluate(state, 40, OffloadEnd.NO_START)
        state = evaluate(state, 6, OffloadEnd.NO_START)
        state = evaluate(state, 40, OffloadEnd.NO_START)
        assertEquals(HistoryServedVerdict.UNKNOWN, state.verdict)
        assertEquals(1, state.qualifyingAttempts)
    }
}
