package com.noop.alarm

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * B10 closed by construction: the planner and the wind-down scheduler share one formula, so the reminder always leads
 * the bed-by it names and the Full bed-by is the earliest bedtime the page suggests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class WindDownPlanTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    /** Plain days and clocks-change nights in both directions, in two zones. */
    private val wakeDays = listOf(
        ZoneId.of("Europe/London") to LocalDate.of(2026, 6, 16),
        ZoneId.of("Europe/London") to LocalDate.of(2026, 10, 25),
        ZoneId.of("Europe/London") to LocalDate.of(2026, 3, 29),
        ZoneId.of("America/New_York") to LocalDate.of(2026, 11, 1),
        ZoneId.of("America/New_York") to LocalDate.of(2026, 3, 8),
    )

    @Test fun theWindDownLeadsItsBedByAndFullIsTheEarliestBedtimeOnEveryNight() {
        var cases = 0
        for ((zone, day) in wakeDays) {
            for (wakeMin in (4 * 60)..(10 * 60) step 15) {
                val wake = day.atTime(wakeMin / 60, wakeMin % 60).atZone(zone)
                for (need in (6 * 60)..(10 * 60) step 30) for (debt in 0..(3 * 60) step 20) for (lead in listOf(0, 30, 45, 120)) {
                    val tonight = WindDownPlan.tonightMinutes(need + debt, 480)
                    val beds = WindDownPlan.TIERS.map { WindDownPlan.bedBy(wake, tonight, it) }
                    for ((i, tier) in WindDownPlan.TIERS.withIndex()) {
                        val windDown = WindDownPlan.windDownAt(wake, tonight, tier, lead)
                        assertEquals(beds[i].toInstant(), windDown.plusMinutes(lead.toLong()).toInstant())
                        // Real minutes in bed are exactly the tier's share, clocks change or not.
                        assertEquals(WindDownPlan.sleepMinutes(tonight, tier).toLong(), Duration.between(beds[i], wake).toMinutes())
                        cases++
                    }
                    val full = WindDownPlan.windDownAt(wake, tonight, WindDownPlan.FULL, lead).plusMinutes(lead.toLong())
                    assertTrue(beds.all { !full.toInstant().isAfter(it.toInstant()) })
                }
            }
        }
        assertTrue("the property ran over the whole grid", cases > 50_000)
    }

    @Test fun theReviewersNightBedsAt2110AndWindsDownAt2025NeverAt2200() {
        val wake = ZonedDateTime.of(2026, 6, 16, 6, 30, 0, 0, ZoneId.of("UTC"))
        val tonight = WindDownPlan.tonightMinutes(8 * 60 + 80, 8 * 60)
        assertEquals(21 * 60 + 10, WindDownPlan.bedBy(wake, tonight, 100).let { it.hour * 60 + it.minute })
        assertEquals(20 * 60 + 25, WindDownPlan.windDownAt(wake, tonight, 100, 45).let { it.hour * 60 + it.minute })
        assertEquals(20 * 60 + 25 to -1, WindDownPlan.windDownWallClock(6 * 60 + 30, tonight, 100, 45))
    }

    @Test fun theSchedulerReadsTheSameTonightTierAndLeadTheScreenWrites() {
        val store = WindDownStore.from(ctx)
        assertEquals("tier defaults to Full", 100, store.tierPercent)
        assertNull("no ledger yet", store.ledgerTonightMinutes)
        assertEquals("without a ledger the planner need is tonight", store.sleepNeedMinutes, store.tonightMinutes)
        store.ledgerTonightMinutes = 560
        store.leadMinutes = 45
        assertEquals(20 * 60 + 25 to -1, store.nudgeAt(6 * 60 + 30))
        store.tierPercent = 70
        // 70 % of 9h 20m is 6h 32m: bed 23:58, wind-down 23:13 the evening before.
        assertEquals(23 * 60 + 13 to -1, store.nudgeAt(6 * 60 + 30))
        store.tierPercent = 55
        assertEquals("an unknown tier falls back to Full", 100, WindDownStore.from(ctx).tierPercent)
        store.ledgerTonightMinutes = null
        assertNull(WindDownStore.from(ctx).ledgerTonightMinutes)
    }
}
