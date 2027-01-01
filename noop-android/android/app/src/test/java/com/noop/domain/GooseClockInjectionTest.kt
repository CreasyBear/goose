package com.noop.domain

import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** One clock per test instance. The fixture can advance between opening a form and committing it. */
class SessionClockRule : TestRule, GooseSessionClock {
    @Volatile private var pinned: Instant? = null

    fun pin(instant: Instant) { pinned = instant }

    private fun clock(zone: ZoneId) = pinned?.let { GooseSessionClocks.fixed(it, zone) } ?: GooseSessionClocks.live(zone)
    override fun capture(zone: ZoneId) = clock(zone).capture(zone)
    override fun clockIn(zone: ZoneId) = clock(zone).clockIn(zone)

    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() = GooseSessionClocks.withScoped(this@SessionClockRule) { base.evaluate() }
    }
}

class GooseClockInjectionTest {
    @Test fun overlappingSessionsKeepTheirOwnDaysAndZoneAcrossDispatch() {
        val both = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val at = Instant.parse("2026-03-08T02:15:00Z")
        try {
            val sessions = listOf(
                GooseSessionClocks.fixed(at, ZoneId.of("UTC")),
                GooseSessionClocks.fixed(at.plusSeconds(1), ZoneId.of("Australia/Perth"), isSample = true),
            ).map { clock ->
                pool.submit<ReadContext> {
                    GooseSessionClocks.withScoped(clock) {
                        both.await(5, TimeUnit.SECONDS)
                        val captured = GooseSessionClocks.current().capture()
                        kotlinx.coroutines.runBlocking(GooseSessionClocks.element()) {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                assertEquals(captured, GooseSessionClocks.current().capture())
                            }
                        }
                        assertEquals(captured.logicalDay, logicalDayNow())
                        captured
                    }
                }
            }.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals("2026-03-07", sessions[0].logicalDay.toString())
            assertEquals("2026-03-08", sessions[1].logicalDay.toString())
            assertEquals(at, sessions[0].instant)
            assertEquals(at.plusSeconds(1), sessions[1].instant)
            assertEquals(listOf(false, true), sessions.map { it.isSample })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun aSuspendedReadKeepsItsDayAndTheNextReadUsesTheNewZone() {
        val at = Instant.parse("2026-03-08T03:59:59Z")
        val original = GooseSessionClocks.fixed(at, ZoneId.of("UTC"))
        val snapshot = original.capture()
        val moved = GooseSessionClocks.fixed(at.plusSeconds(2), ZoneId.of("America/New_York"))
        GooseSessionClocks.withScoped(moved) {
            kotlinx.coroutines.runBlocking(GooseSessionClocks.element()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO + snapshot.element()) {
                    kotlinx.coroutines.yield()
                    assertEquals(snapshot, GooseSessionClocks.current().capture())
                    assertEquals("2026-03-07", logicalDayKeyNow())
                    assertEquals("2026-03-08", snapshot.civilDate.toString())
                }
                assertEquals(moved.capture(), GooseSessionClocks.current().capture())
                assertEquals("2026-03-07", GooseSessionClocks.current().capture().civilDate.toString())
            }
        }
    }

    @Test
    fun theClockCanBePinnedAndAlwaysComesBack() {
        val before = GooseSessionClocks.current().nowSec()
        val pinned = Instant.parse("2026-03-08T16:00:00Z")
        val seen = GooseSessionClocks.withScoped(GooseSessionClocks.fixed(pinned)) {
            assertEquals(pinned.epochSecond, GooseSessionClocks.current().nowSec())
            assertEquals(pinned.toEpochMilli(), GooseSessionClocks.current().nowMs())
            // ...and the domain's own day resolver follows it: 16:00 UTC is past the 04:00 rollover.
            assertEquals("2026-03-08", logicalDayNow(java.time.ZoneId.of("UTC")).toString())
            GooseSessionClocks.current().now()
        }
        assertEquals(pinned, seen)
        assertTrue("the clock must be restored", GooseSessionClocks.current().nowSec() >= before)
        // 02:15 local is still the previous biological day, through the same injected clock.
        GooseSessionClocks.withScoped(GooseSessionClocks.fixed(Instant.parse("2026-03-08T02:15:00Z"))) {
            assertEquals("2026-03-07", logicalDayNow(java.time.ZoneId.of("UTC")).toString())
        }
    }

    @Test
    fun aThrowingBodyStillRestoresTheClock() {
        val before = GooseSessionClocks.current().nowSec()
        val thrown = runCatching {
            GooseSessionClocks.withScoped(GooseSessionClocks.fixed(Instant.parse("1999-01-01T00:00:00Z"))) { error("boom") }
        }.exceptionOrNull()
        assertEquals("boom", thrown?.message)
        assertTrue(GooseSessionClocks.current().nowSec() >= before)
    }
}
