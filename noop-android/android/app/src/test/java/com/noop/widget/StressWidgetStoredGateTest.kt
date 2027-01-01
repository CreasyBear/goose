package com.noop.widget

import com.noop.analytics.DaytimeStress
import com.noop.core.CoreStress
import com.noop.data.PairedDeviceRow
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.domain.GooseSessionClocks
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #2710 — every gate standing in front of a UNION stress read must itself be a union witness.
 *
 * The producer's memo was only the first of three. The worker's gate is the one that bites hardest:
 * it compares a PERSISTED value and returns before [StressWidgetProducer.todayCurve] is reached at
 * all, so keyed on the active strap alone it skipped the scoring pass outright after a backfill landed
 * today's rows under an alias id (#908, a strap re-added through the device manager). The widget then
 * held a curve that nothing would correct until the active strap's own count moved.
 *
 * Stubbed through a Proxy [WhoopDao] (no Room), answering per-id so a change under ONE id is visible,
 * and refusing every row fetch: this gate exists to AVOID one.
 */
class StressWidgetStoredGateTest {

    // 2023-11-14T22:13:20Z, on stress day 19675 in UTC.
    private val nowMs = 1_700_000_000_000L
    private val utc = ZoneId.of("UTC")
    private val utcWindow = Instant.parse("2023-11-14T04:00:00Z").epochSecond to 1_700_000_000L

    private fun row(id: String) = PairedDeviceRow(
        id = id, brand = "WHOOP", model = "4.0", nickname = null,
        sourceKind = "strap", capabilities = "hr", status = "active",
        addedAt = 0L, lastSeenAt = 0L,
    )

    private fun repo(
        registered: List<String>,
        counts: Map<String, Int>,
        maxTs: Map<String, Long>,
        seen: MutableList<String>? = null,
        windows: MutableList<Pair<Long, Long>>? = null,
    ): WhoopRepository {
        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "pairedDevices" -> registered.map(::row)
                "countHrInWindow" -> {
                    val id = args[0] as String
                    seen?.add("count:$id")
                    windows?.add((args[1] as Long) to (args[2] as Long))
                    counts[id] ?: 0
                }
                "maxHrTsInWindow" -> {
                    val id = args[0] as String
                    seen?.add("maxTs:$id")
                    windows?.add((args[1] as Long) to (args[2] as Long))
                    maxTs[id] ?: 0L
                }
                else -> throw UnsupportedOperationException("the stored gate must not call ${method.name}")
            }
        } as WhoopDao
        return WhoopRepository(dao)
    }

    @Test fun walksEveryUnionIdOverTodaySoFarWithIndexAggregatesOnly() = runBlocking {
        val seen = mutableListOf<String>()
        val windows = mutableListOf<Pair<Long, Long>>()
        val fp = StressWidgetRefresh.storedFingerprint(
            repo(
                registered = listOf("whoop-alias"),
                counts = mapOf("whoop-active" to 3, "whoop-alias" to 7, "my-whoop" to 11),
                maxTs = mapOf("whoop-active" to 300L, "whoop-alias" to 700L, "my-whoop" to 1100L),
                seen = seen,
                windows = windows,
            ),
            deviceId = "whoop-active", nowMs = nowMs, zone = utc,
        )

        assertEquals(
            "whoop-active=3:300,whoop-alias=7:700,my-whoop=11:1100|day=19675",
            fp,
        )
        assertEquals(
            listOf(
                "count:whoop-active", "maxTs:whoop-active",
                "count:whoop-alias", "maxTs:whoop-alias",
                "count:my-whoop", "maxTs:my-whoop",
            ),
            seen,
        )
        // Both COUNT and MAX for each of the three sources include 04:00 through now.
        assertEquals(List(6) { utcWindow }, windows)
    }

    // THE #2710 CASE. The active strap is idle and unchanged; the day's rows arrive under the alias.
    @Test fun aliasBackfillMovesTheStoredFingerprint() = runBlocking {
        val before = StressWidgetRefresh.storedFingerprint(
            repo(
                registered = listOf("whoop-alias"),
                counts = mapOf("whoop-active" to 3, "whoop-alias" to 0, "my-whoop" to 0),
                maxTs = mapOf("whoop-active" to 300L),
            ),
            deviceId = "whoop-active", nowMs = nowMs, zone = utc,
        )
        val after = StressWidgetRefresh.storedFingerprint(
            repo(
                registered = listOf("whoop-alias"),
                counts = mapOf("whoop-active" to 3, "whoop-alias" to 412, "my-whoop" to 0),
                maxTs = mapOf("whoop-active" to 300L, "whoop-alias" to 1_699_999_000L),
            ),
            deviceId = "whoop-active", nowMs = nowMs, zone = utc,
        )

        assertNotEquals(before, after)
    }

    // With unchanged counts and timestamps, the day must still advance at 04:00 UTC.
    @Test fun theLocalDayIsPartOfTheStoredIdentity() {
        fun at(ms: Long) = runBlocking {
            StressWidgetRefresh.storedFingerprint(
                repo(
                    registered = emptyList(),
                    counts = mapOf("whoop-active" to 5, "my-whoop" to 0),
                    maxTs = mapOf("whoop-active" to 500L),
                ),
                deviceId = "whoop-active", nowMs = ms, zone = utc,
            )
        }

        assertNotEquals(at(nowMs), at(nowMs + 86_400_000L))
        assertEquals(at(nowMs), at(nowMs))
        assertEquals(at(nowMs), at(Instant.parse("2023-11-15T03:59:59Z").toEpochMilli()))
        assertNotEquals(at(nowMs), at(Instant.parse("2023-11-15T04:00:00Z").toEpochMilli()))
    }

    @Test fun storedGateIncludesTheLastSecondAndOpensANewDayAtFour() = runBlocking {
        suspend fun checkWindow(zone: String, now: String, start: String, day: String) {
            val windows = mutableListOf<Pair<Long, Long>>()
            val instant = Instant.parse(now)
            val fp = StressWidgetRefresh.storedFingerprint(
                repo(emptyList(), emptyMap(), emptyMap(), windows = windows),
                deviceId = "whoop-active", nowMs = instant.toEpochMilli(), zone = ZoneId.of(zone),
            )
            assertEquals("whoop-active=0:0,my-whoop=0:0|day=${LocalDate.parse(day).toEpochDay()}", fp)
            val expected = Instant.parse(start).epochSecond to instant.epochSecond
            assertEquals("$zone at $now", List(4) { expected }, windows)
        }

        // The clock jumps at 07:00Z, one hour before March 7's 23-hour day closes.
        checkWindow("America/New_York", "2026-03-08T07:59:59Z", "2026-03-07T09:00:00Z", "2026-03-07")
        checkWindow("America/New_York", "2026-03-08T08:00:00Z", "2026-03-08T08:00:00Z", "2026-03-08")
        checkWindow("Asia/Singapore", "2026-03-14T19:59:59Z", "2026-03-13T20:00:00Z", "2026-03-14")
        checkWindow("Asia/Singapore", "2026-03-14T20:00:00Z", "2026-03-14T20:00:00Z", "2026-03-15")
    }

    @Test fun everyStressGateUsesTheUnionWitness() = runBlocking(
        GooseSessionClocks.element(GooseSessionClocks.fixed(Instant.ofEpochMilli(nowMs), utc)),
    ) {
        StressWidgetProducer.resetForTest()
        try {
            var unionCounts = mapOf("whoop-active" to 3, "whoop-alias" to 120, "my-whoop" to 0)
            var unionMaxTs = mapOf("whoop-active" to 300L, "whoop-alias" to 1_699_970_400L)
            var scoreCalls = 0

            StressWidgetProducer.scoreToday = { personalBaseline ->
                scoreCalls += 1
                val totalUnionSamples = unionCounts.values.sum()
                val hourPoint = if (totalUnionSamples >= 60) {
                    val level = if (totalUnionSamples >= 200) 2.1 else 1.6
                    DaytimeStress.HourPoint(
                        hour = 14,
                        startTs = 1_699_970_400L,
                        level = level,
                        meanHr = 74.0,
                        rmssd = 38.0,
                    )
                } else {
                    DaytimeStress.HourPoint(
                        hour = 14,
                        startTs = 1_699_970_400L,
                        level = null,
                        meanHr = null,
                        rmssd = null,
                        maskReason = "insufficient_samples",
                    )
                }
                CoreStress.Day(
                    result = DaytimeStress.Result(
                        hours = listOf(hourPoint),
                        sustainedHigh = hourPoint.level?.let { it >= DaytimeStress.highBandFloor } == true,
                        sustainedRun = if ((hourPoint.level ?: 0.0) >= DaytimeStress.highBandFloor) 1 else 0,
                        dayMean = hourPoint.level,
                        peak = hourPoint.takeIf { it.level != null },
                    ),
                    usesPersonalBaseline = personalBaseline,
                    missingReason = if (hourPoint.level == null) "insufficient_samples" else null,
                )
            }

            fun currentRepo(windows: MutableList<Pair<Long, Long>>? = null) = repo(
                registered = listOf("whoop-alias"),
                counts = unionCounts,
                maxTs = unionMaxTs,
                windows = windows,
            )

            // 1. Positive: usable union witness (active strap idle at 3 samples, alias strap carrying 120 waking samples)
            //    produces the matching stress curve (1.6), memoizes when the union witness is unchanged, and invalidates
            //    immediately when ONLY the alias strap receives additional rows (120 -> 240 -> 2.1).
            val initialFp = StressWidgetRefresh.storedFingerprint(currentRepo(), "whoop-active", nowMs, utc)
            val producerWindows = mutableListOf<Pair<Long, Long>>()
            val initialCurve = StressWidgetProducer.todayCurve(
                currentRepo(producerWindows),
                deviceId = "whoop-active",
                nowSeconds = nowMs / 1_000L,
                zone = utc,
            )
            assertNotNull(initialCurve)
            assertEquals(List(6) { utcWindow }, producerWindows)
            assertEquals(19_675L, initialCurve!!.epochDay)
            assertEquals(listOf(1.6), initialCurve.points.map { it.level })
            assertEquals(1, scoreCalls)

            // Unchanged union witness hits the memo without re-scoring.
            val cachedCurve = StressWidgetProducer.todayCurve(
                currentRepo(),
                deviceId = "whoop-active",
                nowSeconds = nowMs / 1_000L,
                zone = utc,
            )
            assertEquals(listOf(1.6), cachedCurve?.points?.map { it.level })
            assertEquals(1, scoreCalls)

            // Alias-only backfill advances both the persisted worker witness and the producer's curve.
            unionCounts = mapOf("whoop-active" to 3, "whoop-alias" to 240, "my-whoop" to 0)
            unionMaxTs = mapOf("whoop-active" to 300L, "whoop-alias" to 1_699_974_000L)
            val updatedFp = StressWidgetRefresh.storedFingerprint(currentRepo(), "whoop-active", nowMs, utc)
            assertNotEquals(initialFp, updatedFp)
            val updatedCurve = StressWidgetProducer.todayCurve(
                currentRepo(),
                deviceId = "whoop-active",
                nowSeconds = nowMs / 1_000L,
                zone = utc,
            )
            assertEquals(listOf(2.1), updatedCurve?.points?.map { it.level })
            assertEquals(2, scoreCalls)

            // 2. Negative control: remove the required union witness from the otherwise identical snapshot.
            //    The producer invalidates the prior 2.1 memo and withholds any numeric stress score (empty points / null stats).
            unionCounts = emptyMap()
            unionMaxTs = emptyMap()
            val absentFp = StressWidgetRefresh.storedFingerprint(currentRepo(), "whoop-active", nowMs, utc)
            assertNotEquals(updatedFp, absentFp)
            val insufficientCurve = StressWidgetProducer.todayCurve(
                currentRepo(),
                deviceId = "whoop-active",
                nowSeconds = nowMs / 1_000L,
                zone = utc,
            )
            assertNotNull(insufficientCurve)
            assertTrue(
                "Removing the union witness must drop the numeric reading rather than retaining stale 2.1",
                insufficientCurve!!.points.isEmpty(),
            )
            assertNull(StressTrace.stats(insufficientCurve.points))
            assertEquals(3, scoreCalls)
        } finally {
            StressWidgetProducer.resetForTest()
        }
    }
}
