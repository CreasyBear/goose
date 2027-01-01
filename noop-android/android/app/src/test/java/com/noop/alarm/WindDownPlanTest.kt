package com.noop.alarm

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import com.noop.domain.GooseSessionClocks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant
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

    @Test fun onlyTheCurrentRegistrationCanFireAndItCannotFireTwice() {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        val alarms = shadowOf(ctx.getSystemService(AlarmManager::class.java))
        val wind = WindDownStore.from(ctx)
        wind.enabled = true
        wind.leadMinutes = 45
        fun register() = GooseSessionClocks.withScoped(GooseSessionClocks.fixed(Instant.parse("2026-01-15T12:00:00Z"))) {
            WindDownScheduler.reschedule(ctx)
            val alarm = alarms.scheduledAlarms.single()
            alarm.triggerAtMs to Intent(shadowOf(alarm.operation).savedIntent)
        }
        val (_, stale) = register()
        val (at, current) = register()
        GooseSessionClocks.withScoped(GooseSessionClocks.fixed(Instant.ofEpochMilli(at))) {
            WindDownReceiver().onReceive(ctx, stale)
            assertTrue(manager.activeNotifications.isEmpty())
            WindDownReceiver().onReceive(ctx, current)
            assertEquals(4311, manager.activeNotifications.single().id)
            manager.cancelAll()
            WindDownReceiver().onReceive(ctx, Intent(current))
            assertTrue(manager.activeNotifications.isEmpty())
            assertTrue(alarms.scheduledAlarms.single().triggerAtMs > at)
        }
    }

    @Test fun aChangedLeadInvalidatesEvenAnAlreadyQueuedBroadcast() {
        val wind = WindDownStore.from(ctx)
        wind.enabled = true
        wind.leadMinutes = 45
        val alarm = GooseSessionClocks.withScoped(GooseSessionClocks.fixed(Instant.parse("2026-01-15T12:00:00Z"))) {
            WindDownScheduler.reschedule(ctx)
            shadowOf(ctx.getSystemService(AlarmManager::class.java)).scheduledAlarms.single()
        }
        val queued = Intent(shadowOf(alarm.operation).savedIntent)
        wind.leadMinutes = 30
        GooseSessionClocks.withScoped(GooseSessionClocks.fixed(Instant.ofEpochMilli(alarm.triggerAtMs))) {
            WindDownReceiver().onReceive(ctx, queued)
            assertTrue(ctx.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
        }
    }

    @Test fun aDisabledOrUnidentifiedWakeCannotNotify() {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        val wind = WindDownStore.from(ctx)
        val stale = Intent(WindDownScheduler.ACTION_NUDGE)
        wind.enabled = false
        WindDownReceiver().onReceive(ctx, stale)
        assertTrue(manager.activeNotifications.isEmpty())
        wind.enabled = true
        WindDownReceiver().onReceive(ctx, stale)
        assertTrue(manager.activeNotifications.isEmpty())
        shadowOf(manager).setNotificationsEnabled(false)
        WindDownScheduler.fireNotification(ctx)
        assertTrue(manager.activeNotifications.isEmpty())
    }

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
                    val plans = WindDownPlan.TIERS.map { WindDownPlan.resolve(wake, tonight, it) }
                    val beds = plans.map { it.bedBy }
                    for ((i, tier) in WindDownPlan.TIERS.withIndex()) {
                        val windDown = WindDownPlan.reminder(beds[i], lead)
                        assertEquals(beds[i].toInstant(), windDown.plusMinutes(lead.toLong()).toInstant())
                        // Real minutes in bed are exactly the tier's share, clocks change or not.
                        assertEquals(Math.round(tonight * tier / 100.0), plans[i].sleepMinutes.toLong())
                        assertEquals(plans[i].sleepMinutes.toLong(), Duration.between(beds[i], wake).toMinutes())
                        cases++
                    }
                    val full = WindDownPlan.reminder(WindDownPlan.resolve(wake, tonight, WindDownPlan.FULL).bedBy, lead).plusMinutes(lead.toLong())
                    assertTrue(beds.all { !full.toInstant().isAfter(it.toInstant()) })
                }
            }
        }
        assertTrue("the property ran over the whole grid", cases > 50_000)
    }

    @Test fun theReviewersNightBedsAt2110AndWindsDownAt2025NeverAt2200() {
        val wake = ZonedDateTime.of(2026, 6, 16, 6, 30, 0, 0, ZoneId.of("UTC"))
        val tonight = WindDownPlan.tonightMinutes(8 * 60 + 80, 8 * 60)
        val plan = WindDownPlan.resolve(wake, tonight, 100)
        assertEquals(21 * 60 + 10, plan.bedBy.let { it.hour * 60 + it.minute })
        assertEquals(20 * 60 + 25, WindDownPlan.reminder(plan.bedBy, 45).let { it.hour * 60 + it.minute })
        assertEquals(20 * 60 + 25 to -1, WindDownPlan.windDownWallClock(6 * 60 + 30, tonight, 100, 45,
            com.noop.domain.ReadContext(wake.minusDays(1).toInstant(), wake.zone)))
    }

    @Test fun theNextReminderLeadsTheRealBedAcrossBothClockChanges() {
        val zone = ZoneId.of("America/New_York")
        fun reminder(date: String, hour: Int): Pair<Int, Int> {
            val instant = LocalDate.parse(date).atTime(hour, 0).atZone(zone).toInstant()
            return WindDownPlan.windDownWallClock(390, 480, 100, 45, com.noop.domain.ReadContext(instant, zone))
        }
        assertEquals(20 * 60 + 45 to -1, reminder("2026-03-07", 12))
        assertEquals(22 * 60 + 45 to -1, reminder("2026-10-31", 12))
        // After the spring reminder, the following day's reminder is back to the usual wall time.
        assertEquals(21 * 60 + 45 to -1, reminder("2026-03-07", 22))
    }

    @Test fun theSchedulerReadsTheSameTonightTierAndLeadTheScreenWrites() = com.noop.domain.GooseSessionClocks.withScoped(
        com.noop.domain.GooseSessionClocks.fixed(java.time.Instant.parse("2026-01-15T12:00:00Z")),
    ) {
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
