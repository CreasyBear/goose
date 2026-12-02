package com.noop.perf

import com.noop.data.DailyMetric
import com.noop.data.SleepSession
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/**
 * W6.2 P08 — One cold subscription & bounded revision fan-out + F07 scalar count/existence guards.
 *
 * Proves:
 *  - [WhoopRepository.recentDaysMergedCoalescedFlow] executes ONE bounded snapshot per unique
 *    `(deviceId, revision)` independent of D (no intermediate partial emissions, no O(D) query fan-out).
 *  - Re-reading at the same revision hits the revision-keyed cache (0 additional DAO calls).
 *  - Bumping revision once refreshes once and publishes the updated row.
 *  - [WhoopRepository.hasAnyDay], [WhoopRepository.daysCount], and [WhoopRepository.appleDailyCount]
 *    use scalar COUNT queries and NEVER decode 10-year `days()` / `appleDaily()` lists.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ColdSubscriptionAndRevisionFanOutTest {

    private fun seedDays(device: String, count: Int, baseRecovery: Double): List<DailyMetric> {
        val start = LocalDate.of(2016, 1, 1)
        return (0 until count).map { i ->
            DailyMetric(
                deviceId = device,
                day = start.plusDays(i.toLong()).toString(),
                recovery = baseRecovery + (i % 20),
                avgHrv = 60.0 + (i % 15),
                restingHr = 52,
                totalSleepMin = 420.0,
            )
        }
    }

    @Test
    fun singleColdReadAndBoundedRevisionFanOutIndependentOfD() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val revision = MutableStateFlow(1L)
        val importedCalls = AtomicInteger(0)
        val computedCalls = AtomicInteger(0)
        val activityCalls = AtomicInteger(0)
        val editedCalls = AtomicInteger(0)

        var importedRows = seedDays("my-whoop", 1000, 50.0)
        val computedRows = seedDays("my-whoop-noop", 1000, 48.0)

        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "dailyMetricsRange" -> {
                    when (args[0] as String) {
                        "my-whoop" -> {
                            importedCalls.incrementAndGet()
                            importedRows
                        }
                        "my-whoop-noop" -> {
                            computedCalls.incrementAndGet()
                            computedRows
                        }
                        WhoopRepository.ACTIVITY_FILE_SOURCE -> {
                            activityCalls.incrementAndGet()
                            emptyList<DailyMetric>()
                        }
                        else -> emptyList<DailyMetric>()
                    }
                }
                "editedSleepSessions" -> {
                    editedCalls.incrementAndGet()
                    emptyList<SleepSession>()
                }
                else -> throw UnsupportedOperationException("Unexpected DAO call: ${method.name}")
            }
        } as WhoopDao

        val repo = WhoopRepository(dao).apply {
            ioDispatcher = testDispatcher
            revisionProvider = { revision.value }
            clockSeconds = { 1_538_006_400L } // 2018-09-27 (covers 1,000d from 2016-01-01)
        }

        val emissions = mutableListOf<List<DailyMetric>>()
        val job = launch {
            repo.recentDaysMergedCoalescedFlow("my-whoop", revision)
                .take(2)
                .toList(emissions)
        }
        advanceUntilIdle()

        // Cold subscription: exactly 1 emission and 1 bounded SQL call per source (independent of D=1,000)
        assertEquals(1, emissions.size)
        assertEquals(1000, emissions[0].size)
        assertEquals(1, importedCalls.get())
        assertEquals(1, computedCalls.get())
        assertEquals(1, activityCalls.get())
        assertEquals(1, editedCalls.get())
        assertEquals(50.0, emissions[0].first().recovery)

        // Warm re-entry at unchanged revision -> ZERO additional DAO reads
        val warm = repo.recentDaysMergedSnapshot("my-whoop")
        assertEquals(1000, warm.size)
        assertEquals(1, importedCalls.get())
        assertEquals(1, computedCalls.get())

        // Duplicate same-revision emit must be deduplicated (no extra read)
        revision.value = 1L
        advanceUntilIdle()
        assertEquals(1, importedCalls.get())

        // One relevant write revision -> refreshes exactly ONCE with new data
        importedRows = importedRows.toMutableList().also { list ->
            list[0] = list[0].copy(recovery = 91.0)
        }
        revision.value = 2L
        advanceUntilIdle()
        job.join()

        assertEquals(2, emissions.size)
        assertEquals(2, importedCalls.get())
        assertEquals(2, computedCalls.get())
        assertEquals(91.0, emissions[1].first().recovery)
    }

    @Test
    fun hasAnyDayAndScalarCountsNeverDecodeFullHistories() = runTest {
        val daysCountCalls = AtomicInteger(0)
        val appleCountCalls = AtomicInteger(0)
        val forbiddenFullDecodeCalls = AtomicInteger(0)
        var myWhoopCount = 0
        var activityCount = 0

        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "daysCount" -> {
                    daysCountCalls.incrementAndGet()
                    when (args[0] as String) {
                        "my-whoop" -> myWhoopCount
                        WhoopRepository.ACTIVITY_FILE_SOURCE -> activityCount
                        else -> 0
                    }
                }
                "appleDailyCount" -> {
                    appleCountCalls.incrementAndGet()
                    365
                }
                "days", "appleDaily" -> {
                    forbiddenFullDecodeCalls.incrementAndGet()
                    throw AssertionError("F07 violation: full history decode called for scalar count/existence")
                }
                else -> throw UnsupportedOperationException("Unexpected DAO call: ${method.name}")
            }
        } as WhoopDao

        val repo = WhoopRepository(dao)

        assertFalse(repo.hasAnyDay("my-whoop"))
        // Preserves activity-file contributor semantics
        activityCount = 1
        assertTrue(repo.hasAnyDay("my-whoop"))
        activityCount = 0
        myWhoopCount = 3650
        assertTrue(repo.hasAnyDay("my-whoop"))

        assertEquals(3650, repo.daysCount("my-whoop"))
        assertEquals(365, repo.appleDailyCount("apple-health", "2016-01-01", "2026-01-01"))
        assertEquals(0, forbiddenFullDecodeCalls.get())
        assertTrue(daysCountCalls.get() > 0)
        assertEquals(1, appleCountCalls.get())
    }
}
