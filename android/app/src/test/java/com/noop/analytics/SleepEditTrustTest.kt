package com.noop.analytics

import com.noop.core.CoreRecord
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A sleep edit either changes the stored night and the page shows it, or is refused with a sentence. */
class SleepEditTrustTest {
    private val zone = ZoneId.of("UTC")
    private fun at(day: Int, hour: Int, minute: Int = 0) =
        ZonedDateTime.of(2026, 3, day, hour, minute, 0, 0, zone).toEpochSecond()

    @After fun close() { CoreRecord.callSeam = null }

    private fun refuse(answer: String) = runBlocking {
        CoreRecord.callSeam = { _, _ -> answer }
        CoreRecord.refusal(CoreRecord.Kind.NIGHT, at(10, 23), at(11, 7))
    }

    /** The page words what the core answered, and stays silent when the core allows the times. */
    @Test fun aWindowTheCoreRefusesSaysWhy() {
        assertNull(refuse("""{"answer":"ok"}"""))
        val other = checkNotNull(refuse(
            """{"answer":"overlapsSleep","overlaps":{"kind":"nap","id":"x","start":${at(11, 6)},"end":${at(11, 6, 30)}}}"""))
        assertEquals("Another sleep is already recorded in those hours: 06:00 to 06:30.",
            CoreRecord.sentence(CoreRecord.Kind.NIGHT, other, zone))
        val long = checkNotNull(refuse("""{"answer":"tooLong","maxSeconds":86400}"""))
        assertEquals("A night can be at most 24 hours long.", CoreRecord.sentence(CoreRecord.Kind.NIGHT, long, zone))
    }

    /** A write that the core refuses is never taken for one that was made. */
    @Test fun aRefusedWriteThrowsTheCoresReason() {
        CoreRecord.callSeam = { _, _ -> """{"error":"endsInFuture"}""" }
        val refused = runCatching { runBlocking { CoreRecord.write("sleep.addNap", JSONObject()) } }.exceptionOrNull()
        assertEquals("endsInFuture", (refused as CoreRecord.Refused).reason)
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
