package com.noop.analytics

import com.noop.data.SleepSession
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A sleep edit either changes the stored night and the page shows it, or is refused with a sentence. */
class SleepEditTrustTest {
    private val zone = ZoneId.of("UTC")
    private val dev = "synthetic"
    private fun at(day: Int, hour: Int, minute: Int = 0) =
        ZonedDateTime.of(2026, 3, day, hour, minute, 0, 0, zone).toEpochSecond()

    private fun night(deviceId: String, start: Long, end: Long, stages: String? = null) =
        SleepSession(deviceId = deviceId, startTs = start, endTs = end, stagesJSON = stages)

    // A: a strap-measured night lives only under the computed id.
    @Test fun aStrapNightIsFoundThoughNothingImportedCoversIt() {
        val strap = night("strap-noop", at(10, 23), at(11, 7))
        val rows = SleepGroupEdit.nightSessions(emptyList(), listOf(strap), at(10, 23), at(11, 7), zone)
        assertEquals(listOf(strap), rows)
    }

    @Test fun anImportedNightWinsOverItsComputedTwin() {
        val imported = night("my-whoop", at(10, 23), at(11, 7))
        val twin = night("my-whoop-noop", at(10, 23, 4), at(11, 6, 58))
        val rows = SleepGroupEdit.nightSessions(listOf(imported), listOf(twin), at(10, 23), at(11, 7), zone)
        assertEquals(listOf(imported), rows)
    }

    @Test fun aRowOutsideTheNightIsLeftAlone() {
        val other = night("strap-noop", at(9, 23), at(10, 7))
        assertTrue(SleepGroupEdit.nightSessions(emptyList(), listOf(other), at(10, 23), at(11, 7), zone).isEmpty())
    }

    private fun minutes(json: String?) = checkNotNull(SleepStageTotals.minutes(json))

    @Test fun anEditedNightComesBackWhenTheOldTimesAreSetAgain() {
        val start = at(10, 23)
        val end = at(11, 7)
        val timed = AnalyticsEngine.encodeStages(listOf(
            StageSegment(start, start + 3 * 3600, "light"), StageSegment(start + 3 * 3600, start + 5 * 3600, "deep"),
            StageSegment(start + 5 * 3600, end, "rem"),
        ))
        val longer = SleepWindowReclip.reclipPreservingUnscored(timed, start, end, at(10, 18), at(11, 9))
        assertEquals(minutes(timed).asleep, minutes(longer).asleep, 1e-9)
        val back = SleepWindowReclip.reclipPreservingUnscored(longer, at(10, 18), at(11, 9), start, end)
        assertEquals(minutes(timed), minutes(back))
    }

    // D and E: one plain sentence for a window that will not be saved.
    @Test fun aWindowThatCannotBeSavedSaysWhy() {
        val now = at(11, 9)
        assertNull(SleepEditWindow.refusal(at(10, 23), at(11, 7), now))
        assertEquals("Wake time has to be after bedtime.", SleepEditWindow.refusal(at(11, 7), at(10, 23), now))
        assertEquals("A night has to be at least 5 minutes long.", SleepEditWindow.refusal(at(11, 7), at(11, 7, 3), now))
        assertEquals("A night can be at most 24 hours long.", SleepEditWindow.refusal(at(10, 5), at(11, 7), now))
        assertEquals("Wake time can't be in the future.", SleepEditWindow.refusal(at(10, 23), at(11, 12), now))
        assertEquals("A nap can't end in the future.", SleepEditWindow.napRefusal(at(11, 8), at(11, 12), now))
        assertNull(SleepEditWindow.napRefusal(at(11, 8), at(11, 8, 45), now))
    }

    @Test fun aClockTimeLandsOnTheNightBeingEdited() {
        val wake = at(11, 7)
        assertEquals(at(10, 23), SleepEditWindow.bedBefore(wake, 23 * 60, zone))
        assertEquals(at(11, 1), SleepEditWindow.bedBefore(wake, 60, zone))
        assertEquals(at(11, 7), SleepEditWindow.wakeAfter(at(10, 23), 7 * 60, zone))
        assertEquals(at(11, 7), SleepEditWindow.wakeAfter(at(11, 1), 7 * 60, zone))
        assertEquals(at(11, 1), SleepEditWindow.wakeAfter(at(10, 23), 60, zone))
    }
}
