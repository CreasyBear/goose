package com.noop.ble

import com.noop.data.DailyMetric
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NotifyDayStateCacheTest {

    private fun days(): List<DailyMetric> = (1..14).map { day ->
        DailyMetric(
            deviceId = "my-whoop",
            day = "2026-07-${day.toString().padStart(2, '0')}",
            totalSleepMin = 420.0,
            restingHr = 54,
            avgHrv = 42.0,
            recovery = day.toDouble(),
            strain = (day + 20).toDouble(),
        )
    }

    @Test
    fun notificationAnalyticsDoNotBlockTheServiceMainThread() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            runBlocking(main) {
                val evaluating = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val projected = CompletableDeferred<NotifyDayState>()
                val cache = NotifyDayStateCache {
                    evaluating.complete(Unit)
                    check(release.await(2, SECONDS)) { "service main thread was blocked by analytics" }
                    "alert"
                }
                val job = launchNotificationWork(Mutex()) {
                    projected.complete(cache.resolve(days(), "2026-07-14", "2026-07-14", illnessEnabled = true))
                }
                try {
                    withTimeout(3_000) {
                        evaluating.await()
                        assertTrue("main must run before the calculation returns", !projected.isCompleted)
                        release.countDown()
                        assertEquals("alert", projected.await().illness)
                    }
                } finally {
                    release.countDown()
                    job.cancel()
                }
            }
        }
    }

    @Test
    fun emptyHistoryCannotProduceAnIllnessAlert() {
        var illnessCalls = 0
        val cache = NotifyDayStateCache {
            illnessCalls += 1
            "stale alert"
        }

        val state = cache.resolve(emptyList(), "2026-07-14", "2026-07-14", illnessEnabled = true)
        assertNull(state.illness)
        assertEquals(0, illnessCalls)
    }

    /** Eight hours are the need of somebody whose need was read and is not known yet. Not read is another thing. */
    @Test
    fun noRestIsSaidWhileTheSleepNeedCouldNotBeRead() {
        // In place of the core: the share of the need that was slept.
        val cache = NotifyDayStateCache(rest = { day, traits -> day.totalSleepMin!! / 60.0 / traits.needHoursFor(day.day) * 100.0 })
        val days = days()
        fun rest(traits: com.noop.analytics.RestTraitLookup?) =
            cache.resolve(days, "2026-07-14", "2026-07-14", illnessEnabled = false, restTraits = traits).widgetRest
        assertNull(rest(null))
        assertEquals("seven of seven hours", 100, rest(com.noop.analytics.RestTraitLookup(mapOf("2026-07-14" to 420.0), emptyMap())))
        assertEquals("read, and none is known yet", 88, rest(com.noop.analytics.RestTraitLookup.EMPTY))
    }

    @Test
    fun liveTicksReuseDailyProjectionWhileInputsAreUnchanged() {
        var illnessCalls = 0
        val cache = NotifyDayStateCache {
            illnessCalls += 1
            "alert-$illnessCalls"
        }
        val days = days()

        val first = cache.resolve(days, "2026-07-14", "2026-07-14", illnessEnabled = true)
        repeat(1_000) {
            assertSame(first, cache.resolve(days, "2026-07-14", "2026-07-14", illnessEnabled = true))
        }

        assertEquals(1, illnessCalls)
        assertEquals(14.0, first.todayRecovery)
        assertEquals(14, first.widgetRecovery)
        assertEquals("34 of 100 is 7.1 of 21", 71, first.widgetStrainTenths)
    }

    @Test
    fun newRoomEmissionRefreshesEvenWhenRowsCompareEqual() {
        var illnessCalls = 0
        val cache = NotifyDayStateCache {
            illnessCalls += 1
            null
        }
        val firstDays = days()
        val secondDays = ArrayList(firstDays)

        val first = cache.resolve(firstDays, "2026-07-14", "2026-07-14", illnessEnabled = true)
        val second = cache.resolve(secondDays, "2026-07-14", "2026-07-14", illnessEnabled = true)

        assertNotSame(first, second)
        assertEquals(2, illnessCalls)
        assertSame(secondDays, second.days)
    }

    @Test
    fun preferenceChangeClearsIllnessWithoutWaitingForRoom() {
        var illnessCalls = 0
        val cache = NotifyDayStateCache {
            illnessCalls += 1
            "strained"
        }
        val days = days()

        val enabled = cache.resolve(days, "2026-07-14", "2026-07-14", illnessEnabled = true)
        val disabled = cache.resolve(days, "2026-07-14", "2026-07-14", illnessEnabled = false)

        assertEquals("strained", enabled.illness)
        assertNull(disabled.illness)
        assertEquals(1, illnessCalls)
    }

    @Test
    fun logicalDayRolloverRefreshesWithoutWaitingForRoom() {
        var illnessCalls = 0
        val cache = NotifyDayStateCache {
            illnessCalls += 1
            "alert-$illnessCalls"
        }
        val days = days()

        val before = cache.resolve(days, "2026-07-14", "2026-07-14", illnessEnabled = true)
        val after = cache.resolve(days, "2026-07-15", "2026-07-15", illnessEnabled = true)

        assertNotSame(before, after)
        assertEquals(14.0, before.todayRecovery)
        assertNull(after.todayRecovery)
        assertEquals("alert-1", before.illness)
        assertNull(after.illness)
        assertEquals(1, illnessCalls)
    }
}
