package com.noop.ingest

import android.app.Application
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.StepsRecord
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class HealthConnectStepsWindowTest {
    private val start = Instant.EPOCH
    private val end = start.plusSeconds(60)

    @Test fun emptyAndReversedWindowsReturnTheImportFailure() {
        for (invalid in listOf(end, end.plusSeconds(1))) {
            assertEquals("Health Connect import window is empty.", HealthConnectImporter.invalidWindow(invalid, end)?.message)
        }
        assertNull(HealthConnectImporter.invalidWindow(start, end))
    }

    @Test fun malformedSecondStepsPageKeepsFirstAndAllowsNextType() = runBlocking {
        val counts = mutableListOf<Long>()
        val failures = mutableListOf<String>()
        val ok = HealthConnectImporter.readPages(StepsRecord::class, "fixture", failures::add, { counts += it.count }) { token ->
            if (token == null) {
                listOf(StepsRecord(start, null, end, null, 7)) to "next"
            } else {
                // The SDK validates the interval while converting the page, before our callback.
                assertEquals("next", token)
                listOf(StepsRecord(end, null, end, null, 1)) to null
            }
        }
        assertFalse(ok)
        assertEquals(listOf(7L), counts)
        assertTrue(failures.single().startsWith("java.lang.IllegalArgumentException sdkFrame=androidx.health.connect.client.records.StepsRecord.<init>:"))
        var nextRead = false
        assertTrue(HealthConnectImporter.readPages(DistanceRecord::class, "fixture", failures::add, { fail("empty page") }) {
            nextRead = true
            emptyList<DistanceRecord>() to null
        })
        assertTrue(nextRead)
    }

    @Test fun resilientStepsReadIsolatesZeroDurationRecordAndDeduplicatesStraddlingRecords() = runBlocking {
        val base = Instant.parse("2026-01-01T00:00:00Z")
        val windowEnd = base.plusSeconds(4 * 86_400L) // 4 days
        val poisonedInstant = base.plusSeconds(2 * 86_400L + 1_800L) // Day 2, 00:30 UTC

        // Healthy records before, straddling the midpoint (Day 2 00:00), and after the poisoned instant.
        val healthyRecords = listOf(
            StepsRecord(base.plusSeconds(3_600L), null, base.plusSeconds(7_200L), null, 500),
            // Straddles the Day 2 00:00 midpoint — returned by BOTH left and right split windows!
            StepsRecord(base.plusSeconds(2 * 86_400L - 600L), null, base.plusSeconds(2 * 86_400L + 600L), null, 250),
            StepsRecord(base.plusSeconds(3 * 86_400L + 3_600L), null, base.plusSeconds(3 * 86_400L + 7_200L), null, 900),
        )

        val collected = mutableListOf<Long>()
        val result = HealthConnectImporter.readRangeResilient(
            type = StepsRecord::class,
            start = base,
            end = windowEnd,
            selfPackage = "com.noop",
            minBucketSeconds = 3_600L,
            recordKey = HealthConnectImporter::stepsRecordKey,
            onRecord = { collected += it.count },
        ) { lo, hi, _ ->
            if (!poisonedInstant.isBefore(lo) && poisonedInstant.isBefore(hi)) {
                // Reproduce exact SDK StepsRecord.<init>:46 zero-duration IllegalArgumentException.
                listOf(StepsRecord(poisonedInstant, null, poisonedInstant, null, 1)) to null
            } else {
                val overlapping = healthyRecords.filter { r ->
                    r.endTime.isAfter(lo) && r.startTime.isBefore(hi)
                }
                overlapping to null
            }
        }

        assertFalse(result.complete)
        assertEquals(1, result.skippedBuckets)
        assertFalse(result.aborted)
        assertTrue(result.lastFailureDetail!!.startsWith("java.lang.IllegalArgumentException sdkFrame=androidx.health.connect.client.records.StepsRecord.<init>:"))
        // Every healthy record collected exactly once (straddling record NOT double-counted!).
        assertEquals(listOf(500L, 250L, 900L), collected)
    }

    @Test fun resilientStepsReadDoesNotSplitOnNonIllegalArgumentException() = runBlocking {
        val base = Instant.parse("2026-01-01T00:00:00Z")
        val windowEnd = base.plusSeconds(4 * 86_400L)
        var calls = 0
        val result = HealthConnectImporter.readRangeResilient(
            type = StepsRecord::class,
            start = base,
            end = windowEnd,
            selfPackage = "com.noop",
            recordKey = HealthConnectImporter::stepsRecordKey,
            onRecord = { fail("should not emit records on SecurityException") },
        ) { _, _, _ ->
            calls++
            throw SecurityException("permission revoked")
        }
        assertEquals(1, calls)
        assertFalse(result.complete)
        assertEquals(0, result.skippedBuckets)
        assertFalse(result.aborted)
        assertTrue(result.lastFailureDetail!!.startsWith("java.lang.SecurityException"))
    }

    @Test fun resilientStepsReadStopsAtMaxSkippedBucketsCap() = runBlocking {
        val base = Instant.parse("2026-01-01T00:00:00Z")
        val windowEnd = base.plusSeconds(10 * 86_400L)
        val result = HealthConnectImporter.readRangeResilient(
            type = StepsRecord::class,
            start = base,
            end = windowEnd,
            selfPackage = "com.noop",
            minBucketSeconds = 3_600L,
            maxSkippedBuckets = 3,
            recordKey = HealthConnectImporter::stepsRecordKey,
            onRecord = {},
        ) { _, _, _ ->
            throw IllegalArgumentException("every bucket poisoned")
        }
        assertFalse(result.complete)
        assertEquals(3, result.skippedBuckets)
        assertTrue(result.aborted)
    }

    @Test fun importProgressEndAlwaysResetsRunningState() {
        val ctx = RuntimeEnvironment.getApplication()
        ImportProgress.begin(ctx, "health-connect")
        assertTrue(ImportProgress.running)
        ImportProgress.end(ctx)
        assertFalse(ImportProgress.running)
        // Idempotent second end must not throw.
        ImportProgress.end(ctx)
        assertFalse(ImportProgress.running)
    }
}
