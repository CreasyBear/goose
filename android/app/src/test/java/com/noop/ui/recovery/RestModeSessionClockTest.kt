package com.noop.ui.recovery

import android.app.Application
import android.content.Context
import com.noop.core.CoreRuntime
import com.noop.domain.GooseSessionClock
import com.noop.domain.GooseSessionClocks
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class RestModeSessionClockTest {
    private val app get() = RuntimeEnvironment.getApplication() as Application
    private val prefs get() = app.getSharedPreferences("synthetic-rest", Context.MODE_PRIVATE)
    private val owner = "synthetic-device"

    @Before fun start() {
        CoreRuntime.resetScopeForTest(started = true, activeId = owner)
    }

    @After fun stop() {
        CoreRuntime.resetScopeForTest()
    }

    // The action is dispatched after the caller's clock scope ends. Only the tap knows its session.
    private suspend fun CoroutineScope.turn(hold: RestModeHold, clock: GooseSessionClock, on: Boolean) {
        GooseSessionClocks.withScoped(clock) { hold.turn(on) }
        coroutineContext.job.children.toList().joinAll()
        assertNull(hold.saving)
    }

    @Test fun refusedThenRetriedSampleTapUsesItsCivilDayAcrossDispatchAndReload() = runBlocking {
        val zone = ZoneId.of("Australia/Perth")
        val civil = LocalDate.of(2024, 5, 14)
        val tap = civil.atTime(1, 15).atZone(zone).toInstant()
        val clock = GooseSessionClocks.fixed(tap, zone, isSample = true)
        assertEquals(civil.minusDays(1), clock.capture().logicalDay)
        val writes = mutableListOf<JSONObject>()
        var row: JSONObject? = null
        val mode = GooseRestMode(prefs, available = { true }) { op, args ->
            when (op) {
                "restMode.sync" -> {
                    writes += args
                    if (writes.size == 1) null else {
                        row = args
                        """{"ok":true}"""
                    }
                }
                // Native latest excludes windows starting after the fixed session instant.
                "restMode.latest" -> row?.takeIf { it.getLong("activatedAtEpochMs") <= tap.toEpochMilli() }?.toString() ?: "{}"
                "restMode.close" -> {
                    assertEquals(row?.getString("deviceToken"), args.getString("deviceToken"))
                    row = null // Closing at the activation instant cancels a zero-length interval.
                    """{"ok":true}"""
                }
                else -> error(op)
            }
        }
        val hold = RestModeHold(app, mode, this).also { it.owner = owner }
        turn(hold, clock, true)
        assertEquals(true, hold.notSaved)
        assertEquals(1, writes.size)
        assertNull(row)
        assertFalse(hold.isActive)
        assertFalse(prefs.contains(GooseRestMode.KEY))

        turn(hold, clock, true)
        assertEquals(2, writes.size)
        for (write in writes) {
            assertEquals(tap.toEpochMilli(), write.getLong("activatedAtEpochMs"))
            assertEquals(civil.toString(), write.getString("startDay"))
        }
        assertNull(hold.notSaved)
        assertTrue(hold.isActive)
        assertEquals(RestWindow(tap.toEpochMilli()), mode.read())
        val reopened = RestModeHold(app, mode, this).also { it.owner = owner }
        kotlinx.coroutines.withContext(GooseSessionClocks.element(clock)) { reopened.load() }
        assertTrue(reopened.isActive)
        assertEquals(2, writes.size)
        turn(reopened, clock, false)
        assertNull(reopened.notSaved)
        assertFalse(reopened.isActive)
        assertNull(row)
        assertNull(mode.read())
    }

    @Test fun ordinaryClockKeepsTheRecordedInstantAndUsesThePhoneDate() = runBlocking {
        val clock = GooseSessionClocks.live()
        var written: JSONObject? = null
        val mode = GooseRestMode(prefs, available = { true }) { op, args ->
            when (op) {
                "restMode.sync" -> {
                    written = args
                    """{"ok":true}"""
                }
                "restMode.latest" -> checkNotNull(written).toString()
                else -> error(op)
            }
        }
        val hold = RestModeHold(app, mode, this).also { it.owner = owner }
        val before = clock.nowMs()
        turn(hold, clock, true)
        val record = requireNotNull(written)
        val at = record.getLong("activatedAtEpochMs")
        assertTrue(at in before..clock.nowMs())
        assertEquals(Instant.ofEpochMilli(at).atZone(clock.zone).toLocalDate().toString(), record.getString("startDay"))
        assertEquals(RestWindow(at), mode.read())
        assertTrue(hold.isActive)
    }

    @Test fun legacyDatesUseTheSessionZoneAndAnExclusiveMidnightEnd() {
        val date = LocalDate.of(2024, 3, 10)
        val zone = ZoneId.of("America/Denver")
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val clock = GooseSessionClocks.fixed(Instant.ofEpochMilli(end), zone)
        val mode = GooseRestMode(prefs, available = { true }) { op, args ->
            assertEquals("restMode.latest", op)
            JSONObject().put("version", 1).put("deviceToken", args.getString("deviceToken"))
                .put("startDay", date.toString()).put("endDay", date.toString()).toString()
        }
        GooseSessionClocks.withScoped(clock) {
            assertTrue(mode.sync(null, adoptLegacy = true))
            assertEquals(RestWindow(start, end), mode.read())
            assertFalse(requireNotNull(mode.read()).active(clock.nowMs()))
        }
    }

    @Test fun boundedLegacyWindowMigratesOnceAndExpiresOnlyOnItsOwnClock() = runBlocking {
        val zone = ZoneId.of("Australia/Perth")
        val date = LocalDate.of(2094, 7, 12)
        val start = date.atTime(0, 15).atZone(zone).toInstant()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant()
        val window = RestWindow(start.toEpochMilli(), end.toEpochMilli())
        val beforeEnd = GooseSessionClocks.fixed(end.minusMillis(1), zone, isSample = true)
        val calls = mutableListOf<String>()
        var row: JSONObject? = null
        val mode = GooseRestMode(prefs, available = { true }) { op, args ->
            calls += op
            when (op) {
                "restMode.latest" -> row?.toString() ?: "{}"
                "restMode.sync" -> {
                    row = args
                    """{"ok":true}"""
                }
                else -> error(op)
            }
        }
        mode.set(window)
        val hold = RestModeHold(app, mode, this).also { it.owner = owner }
        kotlinx.coroutines.withContext(GooseSessionClocks.element(beforeEnd)) { hold.load() }
        assertEquals(date.toString(), requireNotNull(row).getString("startDay"))
        assertEquals(date.toString(), requireNotNull(row).getString("endDay"))
        assertEquals(window, hold.window)
        assertTrue(hold.isActive)
        val atEnd = GooseSessionClocks.fixed(end, zone, isSample = true)
        kotlinx.coroutines.withContext(GooseSessionClocks.element(atEnd)) { hold.load() }
        assertEquals(window, hold.window)
        assertFalse(hold.isActive)
        assertEquals(listOf("restMode.latest", "restMode.sync", "restMode.latest", "restMode.latest"), calls)
        CoreRuntime.resetScopeForTest(started = true, activeId = "other-device")
        assertNull(mode.read())
        assertFalse(mode.sync(null, expectedOwner = owner))
        assertEquals(4, calls.size)
    }

    @Test fun nativeCloseAfterTheTapKeepsTheEndedWindowOnTheSameDay() = runBlocking {
        val start = Instant.parse("2094-07-12T18:00:00Z")
        val tap = start.plusSeconds(30)
        val commit = tap.plusMillis(125)
        val clock = object : GooseSessionClock {
            @Volatile var instant = tap
            override val zone = ZoneId.of("America/Denver")
            override fun capture(zone: ZoneId) = com.noop.domain.ReadContext(instant, zone)
            override fun clockIn(zone: ZoneId) = java.time.Clock.fixed(instant, zone)
        }
        val mode = GooseRestMode(prefs, available = { true }) { op, args ->
            when (op) {
                "restMode.close" -> {
                    clock.instant = commit
                    """{"ok":true}"""
                }
                "restMode.latest" -> JSONObject().put("version", 1).put("deviceToken", args.getString("deviceToken"))
                    .put("startDay", start.atZone(clock.zone).toLocalDate().toString())
                    .put("activatedAtEpochMs", start.toEpochMilli()).put("expiresAtEpochMs", commit.toEpochMilli()).toString()
                else -> error(op)
            }
        }
        val hold = RestModeHold(app, mode, this).also { it.owner = owner }
        turn(hold, clock, false)
        assertNull(hold.notSaved)
        assertFalse(hold.isActive)
        assertEquals(RestWindow(start.toEpochMilli(), commit.toEpochMilli()), mode.read())
    }
}
