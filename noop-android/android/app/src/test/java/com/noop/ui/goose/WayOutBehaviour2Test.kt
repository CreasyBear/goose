package com.noop.ui.goose


import com.noop.ui.followToday
import com.noop.core.ActivitySuggestions
import com.noop.data.SleepSession
import com.noop.ui.device.ActivitySubmission
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.noop.ui.sleep.sleepSessionsMatching

class WayOutBehaviour2Test {
    private fun session(id: String, start: Long, end: Long, adjusted: Long? = null) =
        SleepSession(deviceId = id, startTs = start, endTs = end, startTsAdjusted = adjusted)

    @Test
    fun napDeleteMatchesTheExactRowNotAnOverlappingNight() {
        val nap = session("my-whoop-noop", 1_000, 2_000)
        val computedNight = session("my-whoop-noop", 0, 2_000)
        val twin = session("my-whoop", 1_000, 2_000)
        val neighbour = session("my-whoop", 2_000, 3_000)
        assertEquals(listOf(nap, twin), sleepSessionsMatching(listOf(computedNight, nap, twin, neighbour), 1_000, 2_000))
    }

    @Test
    fun napMatchUsesTheAdjustedStart() {
        val moved = session("x", 100, 2_000, adjusted = 1_000)
        assertEquals(listOf(moved), sleepSessionsMatching(listOf(moved), 1_000, 2_000))
    }

    @Test
    fun selectedDayFollowsTodayOnlyWhenItWasToday() {
        assertEquals(20_001L, followToday(selectedEpochDay = 20_000, oldToday = 20_000, newToday = 20_001))
        assertEquals(19_990L, followToday(selectedEpochDay = 19_990, oldToday = 20_000, newToday = 20_001))
        assertEquals(19_999L, followToday(selectedEpochDay = 20_000, oldToday = 20_000, newToday = 19_999))
        assertEquals(19_999L, followToday(selectedEpochDay = 20_000, oldToday = 19_999, newToday = 19_999))
    }

    @Test
    fun failedActivityWriteKeepsTheSheetOpenWithAPlainMessage() = runBlocking {
        val submission = ActivitySubmission()
        var closed = false
        submission.submit({ closed = true }) { ActivitySuggestions.Outcome.NotSaved }
        assertFalse(closed)
        assertEquals("The activity was not saved. Retry when ready.", submission.error)
        submission.submit({ closed = true }) { ActivitySuggestions.Outcome.Saved }
        assertTrue(closed)
        assertNull(submission.error)
    }
}
