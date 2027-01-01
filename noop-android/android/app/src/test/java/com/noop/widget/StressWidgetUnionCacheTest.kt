package com.noop.widget

import com.noop.analytics.DaytimeStress
import com.noop.core.CoreStress
import com.noop.data.HrSample
import com.noop.data.PairedDeviceRow
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** Exercises the producer's actual memo gate with an in-memory DAO, without Room or a strap. */
class StressWidgetUnionCacheTest {
    private val now = Instant.parse("2026-10-01T12:00:00Z").epochSecond
    private val active = "whoop-active"

    /** How often the core was asked to score the day. */
    private var asked = 0

    @Before fun reset() {
        StressWidgetProducer.resetForTest()
        asked = 0
        StressWidgetProducer.scoreToday = {
            asked++
            CoreStress.Day(DaytimeStress.Result(emptyList(), sustainedHigh = false, sustainedRun = 0, dayMean = null, peak = null), it)
        }
    }

    @After fun close() = StressWidgetProducer.resetForTest()

    private class Data {
        val rows = mutableMapOf<String, List<HrSample>>()
        val registered = mutableListOf<String>()

        private fun device(id: String) = PairedDeviceRow(
            id = id, brand = "WHOOP", model = "4.0", nickname = null,
            sourceKind = "strap", capabilities = "hr", status = "archived",
            addedAt = 0L, lastSeenAt = 0L,
        )

        val repo: WhoopRepository = WhoopRepository(
            Proxy.newProxyInstance(
                WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "pairedDevices" -> registered.map(::device)
                    "countHrInWindow", "maxHrTsInWindow" -> {
                        val id = args[0] as String
                        val from = args[1] as Long
                        val to = args[2] as Long
                        val samples = rows[id].orEmpty().filter { it.ts in from..to }
                        if (method.name == "countHrInWindow") samples.size else samples.maxOfOrNull { it.ts } ?: 0L
                    }
                    else -> throw UnsupportedOperationException("producer touched ${method.name}")
                }
            } as WhoopDao,
        )
    }

    // These measure whether the core is asked again, not what it answers. An empty curve is cached too.
    private fun curve(data: Data, id: String = active, personal: Boolean = false) = runBlocking {
        StressWidgetProducer.todayCurve(data.repo, id, personal, now, ZoneId.of("UTC"))
    }

    @Test fun unchangedUnionReusesTheCurveWithoutAskingAgain() {
        val data = Data()
        assertNotNull(curve(data))
        assertNotNull(curve(data))
        assertEquals(1, asked)
    }

    @Test fun canonicalImportInvalidatesAnIdleActiveStrapsCurve() {
        val data = Data()
        assertNotNull(curve(data))
        data.rows["my-whoop"] = listOf(HrSample("my-whoop", now - 60, 65))
        assertNotNull(curve(data))
        assertNotNull(curve(data))
        assertEquals("asked again once, then memoized", 2, asked)
    }

    @Test fun archivedSourceBackfillInvalidatesEvenWhenNewestTimestampDoesNotMove() {
        val data = Data()
        val alias = "whoop-archived"
        data.registered += alias
        data.rows[alias] = listOf(HrSample(alias, now - 60, 65))
        assertNotNull(curve(data))
        data.rows[alias] = data.rows.getValue(alias) + HrSample(alias, now - 120, 64)
        assertNotNull(curve(data))
        assertEquals(2, asked)
    }

    @Test fun switchingActiveSourcesWithEqualCountsStillReloads() {
        val data = Data()
        assertNotNull(curve(data))
        assertNotNull(curve(data, id = "whoop-other"))
        assertEquals(2, asked)
    }

    @Test fun bothLensesKeepTheirOwnWarmUnionGate() {
        val data = Data()
        repeat(2) {
            assertNotNull(curve(data))
            assertNotNull(curve(data, personal = true))
        }
        assertEquals(2, asked)
    }

    /** A core that does not answer leaves the widget what it had: no curve, and nothing remembered. */
    @Test fun noAnswerIsNotAnEmptyDay() {
        StressWidgetProducer.scoreToday = { asked++; null }
        val data = Data()
        assertNull(curve(data))
        assertNull(curve(data))
        assertEquals(2, asked)
    }
}
