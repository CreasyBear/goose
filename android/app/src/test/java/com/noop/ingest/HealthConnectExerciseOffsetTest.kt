package com.noop.ingest

import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import com.noop.data.WorkoutRow
import com.noop.domain.GooseSessionClocks
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class HealthConnectExerciseOffsetTest {
    private val spring = workout("2026-03-08T06:30:00Z", "2026-03-08T07:30:00Z")
    private val autumn = workout("2026-11-01T05:30:00Z", "2026-11-01T06:30:00Z")

    @Test fun newYorkSpringJumpKeepsOneElapsedHour() {
        assertRecords(spring, "America/New_York", -5, -4)
    }

    @Test fun newYorkRepeatedOneThirtyKeepsTwoDistinctInstants() {
        assertRecords(autumn, "America/New_York", -4, -5)
    }

    @Test fun perthKeepsTheSameOffsetAcrossBothIntervals() {
        assertRecords(spring, "Australia/Perth", 8, 8)
        assertRecords(autumn, "Australia/Perth", 8, 8)
    }

    @Test fun withoutARecordedZoneOnlyTheFallbackOffsetsDependOnTheWritingPhone() {
        val row = workout("2026-01-15T23:30:00Z", "2026-01-16T00:30:00Z")
        val original = row.copy()
        assertRecords(row, "America/New_York", -5, -5)
        assertRecords(row, "Australia/Perth", 8, 8)
        assertEquals(original, row)
    }

    private fun workout(start: String, end: String) = WorkoutRow(
        deviceId = "fixture", startTs = Instant.parse(start).epochSecond, endTs = Instant.parse(end).epochSecond,
        sport = "Running", source = "manual", distanceM = 5_123.5,
    )

    private fun assertRecords(row: WorkoutRow, zone: String, startHours: Int, endHours: Int) {
        val clock = GooseSessionClocks.fixed(Instant.parse("2026-07-01T12:00:00Z"), ZoneId.of(zone))
        val records = GooseSessionClocks.withScoped(clock) {
            HealthConnectWriter.buildExerciseRecords(row, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING)
        }
        assertEquals(2, records.size)
        val session = records[0] as ExerciseSessionRecord
        val distance = records[1] as DistanceRecord
        assertEquals(Instant.ofEpochSecond(row.startTs), session.startTime)
        assertEquals(Instant.ofEpochSecond(row.endTs), session.endTime)
        assertEquals(ZoneOffset.ofHours(startHours), session.startZoneOffset)
        assertEquals(ZoneOffset.ofHours(endHours), session.endZoneOffset)
        assertEquals(session.startTime, distance.startTime)
        assertEquals(session.endTime, distance.endTime)
        assertEquals(session.startZoneOffset, distance.startZoneOffset)
        assertEquals(session.endZoneOffset, distance.endZoneOffset)
        assertEquals("noop-workout-${row.startTs}", session.metadata.clientRecordId)
        assertEquals("noop-workout-dist-${row.startTs}", distance.metadata.clientRecordId)
        assertEquals(row.endTs, session.metadata.clientRecordVersion)
        assertEquals(row.endTs, distance.metadata.clientRecordVersion)
        assertEquals(5_123.5, distance.distance.inMeters, 0.0)
    }
}
