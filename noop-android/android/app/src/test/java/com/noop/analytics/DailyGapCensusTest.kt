package com.noop.analytics

import com.noop.ble.ledger.LinkDeviceKey
import com.noop.ble.ledger.LinkIdentity
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.data.EventRow
import com.noop.data.TsStorageSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Random

class DailyGapCensusTest {

    private val utc = ZoneId.of("UTC")
    private val strapDeviceId = "strap-alpha"
    private val strapDeviceKey = LinkDeviceKey.of("strap-alpha-synthetic")
    private val otherDeviceId = "strap-beta"
    private val otherDeviceKey = LinkDeviceKey.of("strap-beta-synthetic")

    private fun ms(hour: Int, minute: Int, second: Int = 0, dayStartMs: Long): Long =
        dayStartMs + ((hour * 3_600L) + (minute * 60L) + second) * 1_000L

    private fun eventAt(deviceId: String, epochMs: Long, kind: String): EventRow =
        EventRow(deviceId = deviceId, ts = epochMs / 1_000L, kind = kind, payloadJSON = "{}")

    private fun ledgerLink(
        linkId: String,
        startedAtMs: Long,
        endedAtMs: Long?,
        disconnectReason: String?,
        deviceKey: String = strapDeviceKey,
        redactedDeviceId: String = "AA:XX:XX:XX:XX:BB",
    ): LinkLedgerRecord = LinkLedgerRecord(
        linkId = linkId,
        startedAtMs = startedAtMs,
        endedAtMs = endedAtMs,
        redactedDeviceId = redactedDeviceId,
        disconnectReason = disconnectReason,
        deviceKey = deviceKey,
    )

    private fun generateDaySamplesWithGaps(
        day: CensusSpan,
        stepMs: Long,
        removedOpenIntervals: List<CensusSpan>,
    ): List<Long> {
        val out = ArrayList<Long>()
        var t = day.startMs
        while (t <= day.endMs) {
            val insideRemoved = removedOpenIntervals.any { t > it.startMs && t < it.endMs }
            if (!insideRemoved) {
                out.add(t)
            }
            t += stepMs
        }
        return out
    }

    @Test
    fun oneSyntheticDayFromLedgerAndEventRowsYieldsFiveGapsEachWithItsCause() {
        val day = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 10), utc)!!
        assertEquals(86_400_000L, day.durationMs)

        val g1 = CensusSpan(ms(2, 0, dayStartMs = day.startMs), ms(2, 30, dayStartMs = day.startMs)) // 30m off-wrist
        val g2 = CensusSpan(ms(5, 0, dayStartMs = day.startMs), ms(5, 20, dayStartMs = day.startMs)) // 20m link-down(status=8)
        val g3 = CensusSpan(ms(9, 0, dayStartMs = day.startMs), ms(9, 45, dayStartMs = day.startMs)) // 45m phone-asleep
        val g4 = CensusSpan(ms(13, 0, dayStartMs = day.startMs), ms(13, 40, dayStartMs = day.startMs)) // 40m app-killed
        val g5 = CensusSpan(ms(17, 0, dayStartMs = day.startMs), ms(17, 10, dayStartMs = day.startMs)) // 10m unknown

        val liveHr = generateDaySamplesWithGaps(day, stepMs = 10_000L, removedOpenIntervals = listOf(g1, g2, g3, g4, g5))

        val wearEvents = listOf(
            eventAt(strapDeviceId, g1.startMs, "WRIST_OFF(10)"),
            eventAt(strapDeviceId, g1.endMs, "WRIST_ON(9)"),
        )
        val phoneIdleEvents = listOf(
            eventAt(DailyGapCensus.APP_EVENT_DEVICE_ID, g3.startMs, DailyGapCensus.KIND_PHONE_IDLE_ENTER),
            eventAt(DailyGapCensus.APP_EVENT_DEVICE_ID, g3.endMs, DailyGapCensus.KIND_PHONE_IDLE_EXIT),
        )
        val ledger = listOf(
            ledgerLink("link-1", day.startMs, g2.startMs, "status=8"),
            ledgerLink("link-2", g2.endMs, g4.startMs, LinkIdentity.DISCONNECT_PROCESS_DEATH),
            ledgerLink("link-3", g4.endMs, null, null),
        )

        val census = DailyGapCensus.fromRows(
            day = day,
            liveHrAtMs = liveHr,
            events = wearEvents + phoneIdleEvents,
            ledger = ledger,
            deviceId = strapDeviceId,
            deviceKey = strapDeviceKey,
        )

        assertEquals(day, census.day)
        assertEquals(day, census.analysed)
        assertEquals(DailyGapCensus.DEFAULT_GAP_THRESHOLD_MS, census.gapThresholdMs)
        assertEquals(5, census.gaps.size)

        val expected = listOf(
            Triple(g1, GapCause.OffWrist, "off-wrist"),
            Triple(g2, GapCause.LinkDown("status=8"), "link-down(status=8)"),
            Triple(g3, GapCause.PhoneAsleep, "phone-asleep"),
            Triple(g4, GapCause.AppKilled, "app-killed"),
            Triple(g5, GapCause.Unknown, "unknown"),
        )
        for ((idx, exp) in expected.withIndex()) {
            val gap = census.gaps[idx]
            assertEquals("gap $idx start", exp.first.startMs, gap.startMs)
            assertEquals("gap $idx end", exp.first.endMs, gap.endMs)
            assertEquals("gap $idx duration", exp.first.durationMs, gap.durationMs)
            assertEquals("gap $idx cause", exp.second, gap.cause)
            assertEquals("gap $idx summary", exp.third, gap.cause.summary)
            assertEquals("gap $idx segment count", 1, gap.segments.size)
            assertEquals("gap $idx segment conservation", gap.durationMs, gap.segments.sumOf { it.durationMs })
            assertTrue("gap $idx startObserved", gap.startObserved)
            assertTrue("gap $idx endObserved", gap.endObserved)
        }

        val expectedTotal = (30L + 20L + 45L + 40L + 10L) * 60_000L
        assertEquals(expectedTotal, census.totalGapMs)
        assertEquals(
            listOf("off-wrist", "link-down(status=8)", "phone-asleep", "app-killed", "unknown"),
            census.msByCause.keys.toList(),
        )
        assertEquals(30L * 60_000L, census.msByCause["off-wrist"])
        assertEquals(20L * 60_000L, census.msByCause["link-down(status=8)"])
        assertEquals(45L * 60_000L, census.msByCause["phone-asleep"])
        assertEquals(40L * 60_000L, census.msByCause["app-killed"])
        assertEquals(10L * 60_000L, census.msByCause["unknown"])
        assertEquals(census.totalGapMs, census.msByCause.values.sum())

        // Pinned production variant: without PHONE_IDLE_* emitter, gap #3 must classify honestly as unknown.
        val prodCensus = DailyGapCensus.fromRows(
            day = day,
            liveHrAtMs = liveHr,
            events = wearEvents,
            ledger = ledger,
            deviceId = strapDeviceId,
            deviceKey = strapDeviceKey,
        )
        assertEquals(
            census.gaps.map { gap ->
                if (gap.cause != GapCause.PhoneAsleep) gap else gap.copy(
                    cause = GapCause.Unknown,
                    segments = listOf(GapSegment(g3.startMs, g3.endMs, GapCause.Unknown)),
                )
            },
            prodCensus.gaps,
        )
        assertEquals(
            listOf(
                "off-wrist" to g1.durationMs,
                "link-down(status=8)" to g2.durationMs,
                "unknown" to (g3.durationMs + g5.durationMs),
                "app-killed" to g4.durationMs,
            ),
            prodCensus.msByCause.toList(),
        )
        assertEquals(expectedTotal, prodCensus.totalGapMs)
    }

    @Test
    fun thresholdBoundaryStrictInequalityAndValidation() {
        val day = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 10), utc)!!

        // Default 60 s threshold: exact 60_000 ms is NOT a gap; 60_001 ms IS a gap.
        val t0 = day.startMs
        // Add dense filler after t0 + 120_001L so only the first two intervals are tested.
        val denseTail = ArrayList<Long>()
        var cursor = t0 + 120_001L
        while (cursor < day.endMs) {
            denseTail.add(cursor)
            cursor += 30_000L
        }
        denseTail.add(day.endMs)
        val censusDefault = DailyGapCensus.compute(
            GapCensusInput(
                day = day,
                liveHrAtMs = listOf(t0, t0 + 60_000L) + denseTail,
            ),
        )
        assertEquals(1, censusDefault.gaps.size)
        assertEquals(t0 + 60_000L, censusDefault.gaps[0].startMs)
        assertEquals(t0 + 120_001L, censusDefault.gaps[0].endMs)
        assertEquals(60_001L, censusDefault.gaps[0].durationMs)

        // Custom 10 s threshold: 10_000 ms NOT a gap; 10_001 ms IS a gap.
        val shortDay = CensusSpan(day.startMs, day.startMs + 30_000L)
        val censusCustom = DailyGapCensus.compute(
            GapCensusInput(
                day = shortDay,
                liveHrAtMs = listOf(
                    shortDay.startMs,
                    shortDay.startMs + 10_000L,
                    shortDay.startMs + 20_001L,
                    shortDay.endMs,
                ),
                gapThresholdMs = 10_000L,
            ),
        )
        assertEquals(1, censusCustom.gaps.size)
        assertEquals(10_001L, censusCustom.gaps[0].durationMs)

        // Non-positive threshold must fail fast.
        for (bad in listOf(0L, -1L, -60_000L)) {
            val threw = try {
                DailyGapCensus.compute(GapCensusInput(day = shortDay, liveHrAtMs = emptyList(), gapThresholdMs = bad))
                false
            } catch (_: IllegalArgumentException) {
                true
            }
            assertTrue("Expected IllegalArgumentException for threshold=$bad", threw)
        }
    }

    @Test
    fun midnightStraddleConservesExactDurationEvenWhenClippedSliceIsBelowThreshold() {
        val day1 = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 10), utc)!!
        val day2 = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 11), utc)!!
        assertEquals(day1.endMs, day2.startMs)
        val midnight = day1.endMs

        // 90 s gap straddling midnight: 4 s on day 1 (below 60 s threshold!) + 86 s on day 2.
        val gapStart = midnight - 4_000L
        val gapEnd = midnight + 86_000L

        val samples = ArrayList<Long>()
        var t = day1.startMs
        while (t <= gapStart) {
            samples.add(t)
            t += 30_000L
        }
        if (samples.last() != gapStart) samples.add(gapStart)
        t = gapEnd
        while (t <= day2.endMs) {
            samples.add(t)
            t += 30_000L
        }
        if (samples.last() != day2.endMs) samples.add(day2.endMs)

        // Pre-midnight WRIST_OFF carry-in covering both sides of midnight.
        val events = listOf(
            eventAt(strapDeviceId, gapStart - 10_000L, "WRIST_OFF(10)"),
            eventAt(strapDeviceId, gapEnd + 10_000L, "WRIST_ON(9)"),
        )

        val c1 = DailyGapCensus.fromRows(day1, samples, events, emptyList(), deviceId = strapDeviceId)
        val c2 = DailyGapCensus.fromRows(day2, samples, events, emptyList(), deviceId = strapDeviceId)

        assertEquals(1, c1.gaps.size)
        assertEquals(1, c2.gaps.size)

        val g1 = c1.gaps[0]
        assertEquals(gapStart, g1.startMs)
        assertEquals(midnight, g1.endMs)
        assertEquals(4_000L, g1.durationMs)
        assertTrue(g1.startObserved)
        assertFalse(g1.endObserved)
        assertEquals(GapCause.OffWrist, g1.cause)

        val g2 = c2.gaps[0]
        assertEquals(midnight, g2.startMs)
        assertEquals(gapEnd, g2.endMs)
        assertEquals(86_000L, g2.durationMs)
        assertFalse(g2.startObserved)
        assertTrue(g2.endObserved)
        assertEquals(GapCause.OffWrist, g2.cause)

        // Cross-day sum conserves the full 90 s exactly.
        assertEquals(90_000L, c1.totalGapMs + c2.totalGapMs)
        assertEquals(90_000L, (c1.msByCause["off-wrist"] ?: 0L) + (c2.msByCause["off-wrist"] ?: 0L))
    }

    @Test
    fun dstSpringForwardFallBackAndSkippedCalendarDate() {
        val london = ZoneId.of("Europe/London")
        val newYork = ZoneId.of("America/New_York")
        val apia = ZoneId.of("Pacific/Apia")

        // Europe/London 2026: spring forward 2026-03-29 (23h), fall back 2026-10-25 (25h)
        val londonSpring = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 29), london)!!
        val londonNormal = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 30), london)!!
        val londonFall = DailyGapCensus.dayWindow(LocalDate.of(2026, 10, 25), london)!!
        assertEquals(82_800_000L, londonSpring.durationMs)
        assertEquals(86_400_000L, londonNormal.durationMs)
        assertEquals(90_000_000L, londonFall.durationMs)

        // America/New_York 2026: spring forward 2026-03-08 (23h), fall back 2026-11-01 (25h)
        val nySpring = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 8), newYork)!!
        val nyFall = DailyGapCensus.dayWindow(LocalDate.of(2026, 11, 1), newYork)!!
        assertEquals(82_800_000L, nySpring.durationMs)
        assertEquals(ZonedDateTime.parse("2026-03-08T05:00:00Z").toInstant().toEpochMilli(), nySpring.startMs)
        assertEquals(ZonedDateTime.parse("2026-03-09T04:00:00Z").toInstant().toEpochMilli(), nySpring.endMs)
        assertEquals(90_000_000L, nyFall.durationMs)
        assertEquals(ZonedDateTime.parse("2026-11-01T04:00:00Z").toInstant().toEpochMilli(), nyFall.startMs)
        assertEquals(ZonedDateTime.parse("2026-11-02T05:00:00Z").toInstant().toEpochMilli(), nyFall.endMs)

        // Repeated wall-hour disambiguation on America/New_York fall-back (01:30 EDT vs 01:30 EST).
        val first0130Ms = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, ZoneOffset.ofHours(-4)).toInstant().toEpochMilli()
        val second0130Ms = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, ZoneOffset.ofHours(-5)).toInstant().toEpochMilli()
        assertEquals(3_600_000L, second0130Ms - first0130Ms)

        val fallSamples = generateDaySamplesWithGaps(
            day = nyFall,
            stepMs = 30_000L,
            removedOpenIntervals = listOf(CensusSpan(first0130Ms, second0130Ms)),
        )
        val fallCensus = DailyGapCensus.compute(GapCensusInput(day = nyFall, liveHrAtMs = fallSamples))
        assertEquals(1, fallCensus.gaps.size)
        assertEquals(first0130Ms, fallCensus.gaps[0].startMs)
        assertEquals(second0130Ms, fallCensus.gaps[0].endMs)
        assertEquals(3_600_000L, fallCensus.gaps[0].durationMs)

        // Skipped calendar date: Pacific/Apia skipped 2011-12-30 completely.
        assertNull(DailyGapCensus.dayWindow(LocalDate.of(2011, 12, 30), apia))
        assertNotNull(DailyGapCensus.dayWindow(LocalDate.of(2011, 12, 29), apia))
        assertNotNull(DailyGapCensus.dayWindow(LocalDate.of(2011, 12, 31), apia))
        assertNull(DailyGapCensus.dayWindow(LocalDate.MIN, utc))
        assertNull(DailyGapCensus.dayWindow(LocalDate.MAX, utc))
    }

    @Test
    fun emptyDayAndAsOfHorizonSemantics() {
        val day = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 10), utc)!!

        // Empty live HR -> single whole-day unknown gap with both endpoints unobserved.
        val emptyCensus = DailyGapCensus.compute(GapCensusInput(day = day, liveHrAtMs = emptyList()))
        assertEquals(1, emptyCensus.gaps.size)
        assertEquals(day.startMs, emptyCensus.gaps[0].startMs)
        assertEquals(day.endMs, emptyCensus.gaps[0].endMs)
        assertEquals(86_400_000L, emptyCensus.totalGapMs)
        assertEquals(GapCause.Unknown, emptyCensus.gaps[0].cause)
        assertFalse(emptyCensus.gaps[0].startObserved)
        assertFalse(emptyCensus.gaps[0].endObserved)

        // Day in progress with asOfMs at 06:00: clips trailing gap and ignores future samples/events/links.
        val asOf = ms(6, 0, dayStartMs = day.startMs)
        val lastSample = ms(4, 0, dayStartMs = day.startMs)
        val samplesBeforeAsOf = ArrayList<Long>()
        var t = day.startMs
        while (t <= lastSample) {
            samplesBeforeAsOf.add(t)
            t += 30_000L
        }
        // Future sample and WRIST_ON at 07:00, plus a future link at 08:00, must all be ignored.
        val futureSamples = samplesBeforeAsOf + listOf(ms(7, 0, dayStartMs = day.startMs))
        val eventsWithFutureClose = listOf(
            eventAt(strapDeviceId, lastSample, "WRIST_OFF(10)"),
            eventAt(strapDeviceId, ms(7, 0, dayStartMs = day.startMs), "WRIST_ON(9)"),
        )
        val ledgerWithFutureClose = listOf(
            ledgerLink("link-a", day.startMs, ms(7, 0, dayStartMs = day.startMs), "status=8"),
            ledgerLink("link-future", ms(8, 0, dayStartMs = day.startMs), ms(9, 0, dayStartMs = day.startMs), "intentional"),
        )
        val inProgress = DailyGapCensus.fromRows(
            day = day,
            liveHrAtMs = futureSamples,
            events = eventsWithFutureClose,
            ledger = ledgerWithFutureClose,
            deviceId = strapDeviceId,
            deviceKey = strapDeviceKey,
            asOfMs = asOf,
        )
        assertEquals(CensusSpan(day.startMs, asOf), inProgress.analysed)
        assertEquals(1, inProgress.gaps.size)
        val trailing = inProgress.gaps[0]
        assertEquals(lastSample, trailing.startMs)
        assertEquals(asOf, trailing.endMs)
        assertTrue(trailing.startObserved)
        assertFalse(trailing.endObserved)
        // Because WRIST_ON(9) and link-a close are after asOf, both are excluded -> trailing gap is Unknown.
        assertEquals(GapCause.Unknown, trailing.cause)

        val shortRemainder = DailyGapCensus.compute(
            GapCensusInput(
                day = day,
                liveHrAtMs = samplesBeforeAsOf + (lastSample + 120_000L),
                asOfMs = lastSample + 30_000L,
            ),
        )
        assertTrue("A future sample must not qualify the 30s trailing interval", shortRemainder.gaps.isEmpty())

        // asOfMs <= day.startMs yields empty analysed window and zero gaps.
        val beforeDay = DailyGapCensus.compute(
            GapCensusInput(day = day, liveHrAtMs = emptyList(), asOfMs = day.startMs),
        )
        assertEquals(CensusSpan(day.startMs, day.startMs), beforeDay.analysed)
        assertTrue(beforeDay.gaps.isEmpty())
        assertEquals(0L, beforeDay.totalGapMs)
        assertTrue(beforeDay.msByCause.isEmpty())

        // Inverted day yields empty census.
        val invertedDay = DailyGapCensus.compute(
            GapCensusInput(day = CensusSpan(day.endMs, day.startMs), liveHrAtMs = emptyList()),
        )
        assertTrue(invertedDay.gaps.isEmpty())
        assertEquals(0L, invertedDay.totalGapMs)
    }

    @Test
    fun overlappingCausesPrecedenceExactPartitionAndTieBreaking() {
        val day = CensusSpan(1_000_000L, 1_000_000L + 100_000L)
        val gStart = day.startMs + 10_000L
        val gEnd = day.startMs + 90_000L // 80 s gap
        val samples = listOf(day.startMs, gStart, gEnd, day.endMs)

        // Within [10s, 90s):
        // - LinkDown(status=22) covers [10s, 80s) -> effective: [55s, 80s) = 25s
        // - PhoneAsleep covers [20s, 55s) -> effective: [30s, 55s) = 25s
        // - OffWrist covers [10s, 30s) -> effective: [10s, 30s) = 20s
        // - Uncovered [80s, 90s) -> Unknown = 10s
        // PhoneAsleep (25s) ties LinkDown(status=22) (25s) and wins by precedence rank (3 < 4).
        val census = DailyGapCensus.compute(
            GapCensusInput(
                day = day,
                liveHrAtMs = samples,
                offWrist = listOf(CensusSpan(day.startMs + 10_000L, day.startMs + 30_000L)),
                phoneAsleep = listOf(CensusSpan(day.startMs + 20_000L, day.startMs + 55_000L)),
                links = listOf(
                    CensusLink("l-down", day.startMs, day.startMs + 10_000L, "status=22"),
                    CensusLink("l-mid", day.startMs + 80_000L, day.endMs, null),
                ),
                gapThresholdMs = 15_000L,
            ),
        )
        assertEquals(1, census.gaps.size)
        val gap1 = census.gaps[0]
        assertEquals(80_000L, gap1.durationMs)
        assertEquals(gap1.durationMs, gap1.segments.sumOf { it.durationMs })
        assertEquals(
            listOf(
                GapSegment(day.startMs + 10_000L, day.startMs + 30_000L, GapCause.OffWrist),
                GapSegment(day.startMs + 30_000L, day.startMs + 55_000L, GapCause.PhoneAsleep),
                GapSegment(day.startMs + 55_000L, day.startMs + 80_000L, GapCause.LinkDown("status=22")),
                GapSegment(day.startMs + 80_000L, day.startMs + 90_000L, GapCause.Unknown),
            ),
            gap1.segments,
        )
        // PhoneAsleep = 25s, LinkDown(status=22) = 25s -> equal total duration tie breaks by precedence rank:
        // PhoneAsleep (rank 3) beats LinkDown (rank 4).
        assertEquals(GapCause.PhoneAsleep, gap1.cause)

        // Now test all 5 precedence levels (OffWrist > AppKilled > PhoneAsleep > LinkDown > Unknown)
        // in one gap where each tier has equal 10 s duration, verifying exact precedence order.
        val tieDay = CensusSpan(2_000_000L, 2_000_000L + 70_000L)
        val tieGapStart = tieDay.startMs + 10_000L
        val tieGapEnd = tieDay.startMs + 60_000L // 50 s gap
        val tieSamples = listOf(tieDay.startMs, tieGapStart, tieGapEnd, tieDay.endMs)
        // [10s, 30s): process-death link ends at 10s -> next link starts at 30s, ends at 30s (zero-width status=22) -> next at 50s.
        val tieCensus = DailyGapCensus.compute(
            GapCensusInput(
                day = tieDay,
                liveHrAtMs = tieSamples,
                offWrist = listOf(CensusSpan(tieDay.startMs + 10_000L, tieDay.startMs + 20_000L)), // 10s over AppKilled
                phoneAsleep = listOf(CensusSpan(tieDay.startMs + 10_000L, tieDay.startMs + 40_000L)), // loses to OffWrist & AppKilled, wins [30s, 40s) over LinkDown
                links = listOf(
                    CensusLink("l1-pd", tieDay.startMs, tieDay.startMs + 10_000L, LinkIdentity.DISCONNECT_PROCESS_DEATH),
                    CensusLink("l2-ld", tieDay.startMs + 30_000L, tieDay.startMs + 30_000L, "status=22"),
                    CensusLink("l3-open", tieDay.startMs + 50_000L, null, null),
                ),
                gapThresholdMs = 15_000L,
            ),
        )
        assertEquals(1, tieCensus.gaps.size)
        val tieGap = tieCensus.gaps[0]
        assertEquals(
            listOf(
                GapSegment(tieDay.startMs + 10_000L, tieDay.startMs + 20_000L, GapCause.OffWrist),
                GapSegment(tieDay.startMs + 20_000L, tieDay.startMs + 30_000L, GapCause.AppKilled),
                GapSegment(tieDay.startMs + 30_000L, tieDay.startMs + 40_000L, GapCause.PhoneAsleep),
                GapSegment(tieDay.startMs + 40_000L, tieDay.startMs + 50_000L, GapCause.LinkDown("status=22")),
                GapSegment(tieDay.startMs + 50_000L, tieDay.startMs + 60_000L, GapCause.Unknown),
            ),
            tieGap.segments,
        )
        assertEquals(50_000L, tieGap.segments.sumOf { it.durationMs })
        // All 5 causes have 10s each -> rank 1 (OffWrist) wins headline.
        assertEquals(GapCause.OffWrist, tieGap.cause)

        // Unknown's two segments total 30s, beating the longest individual segment (20s OffWrist).
        val dominantUnknown = DailyGapCensus.compute(
            GapCensusInput(
                day = tieDay,
                liveHrAtMs = tieSamples,
                offWrist = listOf(CensusSpan(tieDay.startMs + 22_000L, tieDay.startMs + 42_000L)),
                gapThresholdMs = 15_000L,
            ),
        )
        assertEquals(1, dominantUnknown.gaps.size)
        assertEquals(GapCause.Unknown, dominantUnknown.gaps[0].cause)

        // Verify AppKilled > PhoneAsleep tie-break when OffWrist is absent.
        val appVsPhone = DailyGapCensus.compute(
            GapCensusInput(
                day = tieDay,
                liveHrAtMs = tieSamples,
                phoneAsleep = listOf(CensusSpan(tieDay.startMs + 30_000L, tieDay.startMs + 50_000L)), // 20s
                links = listOf(
                    CensusLink("l1-pd", tieDay.startMs, tieDay.startMs + 10_000L, LinkIdentity.DISCONNECT_PROCESS_DEATH), // 20s [10s,30s)
                    CensusLink("l2-open", tieDay.startMs + 30_000L, null, null),
                ),
                gapThresholdMs = 15_000L,
            ),
        )
        assertEquals(GapCause.AppKilled, appVsPhone.gaps[0].cause)

        // Verify two distinct LinkDown causes with equal total duration tie-break by first-seen segment order.
        val linkTie = DailyGapCensus.compute(
            GapCensusInput(
                day = tieDay,
                liveHrAtMs = tieSamples,
                links = listOf(
                    CensusLink("l1", tieDay.startMs, tieDay.startMs + 10_000L, "status=22"), // [10s, 30s) = 20s
                    CensusLink("l2", tieDay.startMs + 30_000L, tieDay.startMs + 30_000L, "status=8"), // [30s, 50s) = 20s
                    CensusLink("l3", tieDay.startMs + 50_000L, null, null),
                ),
                gapThresholdMs = 15_000L,
            ),
        )
        assertEquals(GapCause.LinkDown("status=22"), linkTie.gaps[0].cause)

        // Verify AppKilled beats LinkDown on the exact same slice even when the LinkDown link started earlier.
        val appBeatsLinkOnSameSlice = DailyGapCensus.compute(
            GapCensusInput(
                day = tieDay,
                liveHrAtMs = tieSamples,
                links = listOf(
                    CensusLink("l-earlier-ld", tieDay.startMs, tieDay.startMs + 10_000L, "status=22"),
                    CensusLink("l-later-pd", tieDay.startMs + 5_000L, tieDay.startMs + 10_000L, LinkIdentity.DISCONNECT_PROCESS_DEATH),
                    CensusLink("l-open", tieDay.startMs + 50_000L, null, null),
                ),
                gapThresholdMs = 15_000L,
            ),
        )
        assertEquals(GapCause.AppKilled, appBeatsLinkOnSameSlice.gaps[0].segments[0].cause)
        assertEquals(tieDay.startMs + 10_000L, appBeatsLinkOnSameSlice.gaps[0].segments[0].startMs)
        assertEquals(tieDay.startMs + 50_000L, appBeatsLinkOnSameSlice.gaps[0].segments[0].endMs)
    }

    @Test
    fun wearEventEdgeCasesFailClosedAndRejectLoosePrefixes() {
        val day = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 10), utc)!!
        val t1 = ms(1, 0, dayStartMs = day.startMs)
        val t2 = ms(2, 0, dayStartMs = day.startMs)
        val t3 = ms(3, 0, dayStartMs = day.startMs)
        val t4 = ms(4, 0, dayStartMs = day.startMs)

        // 1. Repeated WRIST_OFF coalesces to earliest start; loose prefixes and malformed codes rejected.
        val spansCoalesced = DailyGapCensus.pairEvents(
            events = listOf(
                eventAt(strapDeviceId, t1, "WRIST_OFF_TEST"),
                eventAt(strapDeviceId, t1, "WRIST_OFF_EXTRA"),
                eventAt(strapDeviceId, t1, "WRIST_OFF()"),
                eventAt(strapDeviceId, t1, "WRIST_OFF(1a)"),
                eventAt(strapDeviceId, t1 + 10_000L, "WRIST_OFF(10)"),
                eventAt(strapDeviceId, t1 + 20_000L, "WRIST_OFF"),
                eventAt(strapDeviceId, t1 + 30_000L, "WRIST_ON_TEST"),
                eventAt(strapDeviceId, t2, "WRIST_ON(9)"),
                // Wrong device ignored
                eventAt(otherDeviceId, t3, "WRIST_OFF(10)"),
                eventAt(otherDeviceId, t4, "WRIST_ON(9)"),
                // Invalid timestamps ignored
                EventRow(strapDeviceId, 0L, "WRIST_OFF", "{}"),
                EventRow(strapDeviceId, -5L, "WRIST_ON", "{}"),
                EventRow(strapDeviceId, Long.MAX_VALUE, "WRIST_OFF", "{}"),
            ),
            enterKind = DailyGapCensus.KIND_WRIST_OFF,
            exitKind = DailyGapCensus.KIND_WRIST_ON,
            allowedDeviceIds = setOf(strapDeviceId),
        )
        assertEquals(listOf(CensusSpan(t1 + 10_000L, t2)), spansCoalesced)

        // 2. Unpaired trailing WRIST_OFF fails closed (emits no span -> gap stays Unknown).
        val unpaired = DailyGapCensus.pairEvents(
            events = listOf(eventAt(strapDeviceId, t1, "WRIST_OFF(10)")),
            enterKind = DailyGapCensus.KIND_WRIST_OFF,
            exitKind = DailyGapCensus.KIND_WRIST_ON,
            allowedDeviceIds = setOf(strapDeviceId),
        )
        assertTrue(unpaired.isEmpty())

        // 3. Same-second WRIST_OFF / WRIST_ON collision fails closed with zero lexical bias in either order.
        val collisionForward = DailyGapCensus.pairEvents(
            events = listOf(
                eventAt(strapDeviceId, t1, "WRIST_OFF(10)"),
                eventAt(strapDeviceId, t2, "WRIST_OFF(10)"),
                eventAt(strapDeviceId, t2, "WRIST_ON(9)"),
                eventAt(strapDeviceId, t3, "WRIST_ON(9)"),
            ),
            enterKind = DailyGapCensus.KIND_WRIST_OFF,
            exitKind = DailyGapCensus.KIND_WRIST_ON,
            allowedDeviceIds = setOf(strapDeviceId),
        )
        val collisionReverse = DailyGapCensus.pairEvents(
            events = listOf(
                eventAt(strapDeviceId, t3, "WRIST_ON(9)"),
                eventAt(strapDeviceId, t2, "WRIST_ON(9)"),
                eventAt(strapDeviceId, t2, "WRIST_OFF(10)"),
                eventAt(strapDeviceId, t1, "WRIST_OFF(10)"),
            ),
            enterKind = DailyGapCensus.KIND_WRIST_OFF,
            exitKind = DailyGapCensus.KIND_WRIST_ON,
            allowedDeviceIds = setOf(strapDeviceId),
        )
        assertTrue(collisionForward.isEmpty())
        assertTrue(collisionReverse.isEmpty())

        // 4. Pre-day carry-in WRIST_OFF before day start closes inside the day.
        val preDayOff = day.startMs - 600_000L
        val inDayOn = ms(0, 20, dayStartMs = day.startMs)
        val samples = generateDaySamplesWithGaps(
            day = day,
            stepMs = 30_000L,
            removedOpenIntervals = listOf(CensusSpan(day.startMs - 60_000L, inDayOn)),
        ).filter { it >= inDayOn }
        val carryInCensus = DailyGapCensus.fromRows(
            day = day,
            liveHrAtMs = samples,
            events = listOf(
                eventAt(strapDeviceId, preDayOff, "WRIST_OFF(10)"),
                eventAt(strapDeviceId, inDayOn, "WRIST_ON(9)"),
            ),
            ledger = emptyList(),
            deviceId = strapDeviceId,
        )
        assertEquals(1, carryInCensus.gaps.size)
        assertEquals(day.startMs, carryInCensus.gaps[0].startMs)
        assertEquals(inDayOn, carryInCensus.gaps[0].endMs)
        assertEquals(GapCause.OffWrist, carryInCensus.gaps[0].cause)
        assertFalse(carryInCensus.gaps[0].startObserved)
        assertTrue(carryInCensus.gaps[0].endObserved)
    }

    @Test
    fun ledgerEdgeCasesSupersededStartFallbackOverlapsAndReasonAllowlist() {
        val day = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 10), utc)!!

        // 1. Time before first ledger row -> Unknown.
        // 2. superseded link -> NO LinkDown span -> Unknown.
        // 3. process-death with endedAtMs == startedAtMs -> NO AppKilled span -> Unknown.
        // 4. Inverted link (endedAtMs < startedAtMs) & startedAtMs <= 0 ignored.
        // 5. Overlapping active link subtracts connected coverage so earlier status=8 never labels active time.
        // 6. Untrusted/PII disconnectReason maps strictly to link-down(unspecified).
        // 7. Open link (endedAtMs == null) with gap -> Unknown.
        // 8. Last closed link (intentional / bond-refused / status=-1) explains trailing gap to analysed.endMs.
        // Invalid starts end before the first legitimate start, with no evidence for this interval.
        val invalidStartGap = CensusSpan(ms(0, 10, dayStartMs = day.startMs), ms(0, 20, dayStartMs = day.startMs))
        val gBeforeLedger = CensusSpan(ms(0, 30, dayStartMs = day.startMs), ms(0, 40, dayStartMs = day.startMs))
        val invertedClose = CensusSpan(ms(0, 45, dayStartMs = day.startMs), ms(0, 55, dayStartMs = day.startMs))
        val gSuperseded = CensusSpan(ms(2, 0, dayStartMs = day.startMs), ms(2, 10, dayStartMs = day.startMs))
        val gStartOnlyPd = CensusSpan(ms(4, 0, dayStartMs = day.startMs), ms(4, 10, dayStartMs = day.startMs))
        val gOverlapActive = CensusSpan(ms(6, 5, dayStartMs = day.startMs), ms(6, 15, dayStartMs = day.startMs))
        val gUntrustedReason = CensusSpan(ms(8, 0, dayStartMs = day.startMs), ms(8, 10, dayStartMs = day.startMs))
        val gBondRefused = CensusSpan(ms(10, 0, dayStartMs = day.startMs), ms(10, 10, dayStartMs = day.startMs))
        val gNegativeStatus = CensusSpan(ms(12, 0, dayStartMs = day.startMs), ms(12, 10, dayStartMs = day.startMs))
        val gIntentionalTrailing = CensusSpan(ms(22, 0, dayStartMs = day.startMs), day.endMs)

        val removed = listOf(
            invalidStartGap,
            gBeforeLedger,
            invertedClose,
            gSuperseded,
            gStartOnlyPd,
            gOverlapActive,
            gUntrustedReason,
            gBondRefused,
            gNegativeStatus,
        )
        val liveHr = generateDaySamplesWithGaps(day, stepMs = 30_000L, removedOpenIntervals = removed)
            .filter { it <= gIntentionalTrailing.startMs }

        val links = listOf(
            // Corrupt / inverted rows (must be ignored completely)
            CensusLink("bad-zero", 0L, invalidStartGap.startMs, "status=8"),
            CensusLink("bad-neg", -100L, invalidStartGap.startMs, "status=8"),
            CensusLink("bad-inverted", invertedClose.endMs, invertedClose.startMs, "status=8"),
            // First valid link starts at 01:00 -> gBeforeLedger (00:30..00:40) stays Unknown
            CensusLink("l-sup", ms(1, 0, dayStartMs = day.startMs), gSuperseded.startMs, DailyGapCensus.REASON_SUPERSEDED),
            // Start-only process-death fallback: startedAtMs == endedAtMs == 04:00 -> rejected
            CensusLink("l-pd-zero", gStartOnlyPd.startMs, gStartOnlyPd.startMs, LinkIdentity.DISCONNECT_PROCESS_DEATH),
            // Overlapping links: l-ov1 closes at 06:00 with status=8 while l-ov2 is active 05:50..08:00
            CensusLink("l-ov1", ms(5, 0, dayStartMs = day.startMs), ms(6, 0, dayStartMs = day.startMs), "status=8"),
            CensusLink(
                "l-ov2",
                ms(5, 50, dayStartMs = day.startMs),
                gUntrustedReason.startMs,
                "status=8; WHOOP 4A12345678 AA:BB:CC:DD:EE:FF",
            ),
            // bond-refused link
            CensusLink("l-bond", gUntrustedReason.endMs, gBondRefused.startMs, "bond-refused"),
            // negative status code (allowed by ^status=-?\d{1,9}$)
            CensusLink("l-neg-status", gBondRefused.endMs, gNegativeStatus.startMs, "status=-1"),
            // last closed link with no successor -> explains trailing gap to day.endMs
            CensusLink("l-last", gNegativeStatus.endMs, gIntentionalTrailing.startMs, "intentional"),
        )

        val census = DailyGapCensus.compute(
            GapCensusInput(
                day = day,
                liveHrAtMs = liveHr,
                links = links,
            ),
        )

        val expectedGaps = listOf(
            invalidStartGap to GapCause.Unknown,
            gBeforeLedger to GapCause.Unknown,
            invertedClose to GapCause.Unknown,
            gSuperseded to GapCause.Unknown,
            gStartOnlyPd to GapCause.Unknown,
            gOverlapActive to GapCause.Unknown,
            gUntrustedReason to GapCause.LinkDown("unspecified"),
            gBondRefused to GapCause.LinkDown("bond-refused"),
            gNegativeStatus to GapCause.LinkDown("status=-1"),
            gIntentionalTrailing to GapCause.LinkDown("intentional"),
        )
        assertEquals(
            expectedGaps.map { (span, cause) ->
                HrGap(
                    span.startMs, span.endMs, cause,
                    listOf(GapSegment(span.startMs, span.endMs, cause)),
                    startObserved = true, endObserved = span != gIntentionalTrailing,
                )
            },
            census.gaps,
        )

        // Verify zero PII or free-text survived into any cause summary.
        for (key in census.msByCause.keys) {
            assertFalse("Unexpected leak in key: $key", key.contains("WHOOP"))
            assertFalse("Unexpected MAC leak in key: $key", key.contains("AA:BB"))
        }

        // Open link with gap and no events stays Unknown; null/blank reasons map to unspecified.
        val openDay = CensusSpan(day.startMs, day.startMs + 600_000L)
        val openCensus = DailyGapCensus.compute(
            GapCensusInput(
                day = openDay,
                liveHrAtMs = listOf(openDay.startMs, openDay.startMs + 200_000L, openDay.endMs),
                links = listOf(CensusLink("open-1", openDay.startMs, null, null)),
            ),
        )
        assertEquals(2, openCensus.gaps.size)
        assertTrue(openCensus.gaps.all { it.cause == GapCause.Unknown })

        val base = openDay.startMs
        for (reason in listOf(null, "   ", "status=1000000000", "status=2147483648", "status=+8", "status=８")) {
            val malformedReason = DailyGapCensus.compute(
                GapCensusInput(
                    day = openDay,
                    liveHrAtMs = listOf(base, openDay.endMs),
                    links = listOf(CensusLink("last", base, base + 100_000L, reason)),
                ),
            )
            assertEquals(
                "reason=$reason",
                listOf(
                    GapSegment(base, base + 100_000L, GapCause.Unknown),
                    GapSegment(base + 100_000L, openDay.endMs, GapCause.LinkDown("unspecified")),
                ),
                malformedReason.gaps.single().segments,
            )
        }

        // Simultaneous link close tie-break: earliest (startedAtMs, linkId) wins deterministically.
        val tieLinksCensus = DailyGapCensus.compute(
            GapCensusInput(
                day = openDay,
                liveHrAtMs = listOf(openDay.startMs, openDay.endMs),
                links = listOf(
                    CensusLink("link-b", openDay.startMs + 50_000L, openDay.startMs + 100_000L, "status=19"),
                    CensusLink("link-a", openDay.startMs + 10_000L, openDay.startMs + 100_000L, "status=8"),
                ),
            ),
        )
        val coveredSeg = tieLinksCensus.gaps[0].segments.first { it.startMs == openDay.startMs + 100_000L }
        assertEquals(GapCause.LinkDown("status=8"), coveredSeg.cause)

        // Two zero-width failed links at the exact same timestamp do not mutually cancel out,
        // and tie-break consistently by earliest (startedAtMs, linkId).
        val sameTsZeroWidth = DailyGapCensus.compute(
            GapCensusInput(
                day = openDay,
                liveHrAtMs = listOf(openDay.startMs, openDay.endMs),
                links = listOf(
                    CensusLink("zw-2", openDay.startMs + 100_000L, openDay.startMs + 100_000L, "status=8"),
                    CensusLink("zw-1", openDay.startMs + 100_000L, openDay.startMs + 100_000L, "bond-refused"),
                ),
            ),
        )
        val zwSeg = sameTsZeroWidth.gaps[0].segments.first { it.startMs == openDay.startMs + 100_000L }
        assertEquals(GapCause.LinkDown("bond-refused"), zwSeg.cause)

        // A same-timestamp superseded or start-only process-death zero-width peer must NOT erase
        // a valid zero-width failure regardless of linkId ordering.
        for (peerReason in listOf(DailyGapCensus.REASON_SUPERSEDED, LinkIdentity.DISCONNECT_PROCESS_DEATH)) {
            for ((validId, peerId) in listOf("zw-1" to "zw-2", "zw-2" to "zw-1")) {
                val res = DailyGapCensus.compute(
                    GapCensusInput(
                        day = openDay,
                        liveHrAtMs = listOf(openDay.startMs, openDay.endMs),
                        links = listOf(
                            CensusLink(validId, openDay.startMs + 100_000L, openDay.startMs + 100_000L, "bond-refused"),
                            CensusLink(peerId, openDay.startMs + 100_000L, openDay.startMs + 100_000L, peerReason),
                        ),
                    ),
                )
                val seg = res.gaps[0].segments.first { it.startMs == openDay.startMs + 100_000L }
                assertEquals(
                    "validId=$validId peerId=$peerId peerReason=$peerReason",
                    GapCause.LinkDown("bond-refused"),
                    seg.cause,
                )
            }
        }

        // A real active link starting at the exact same timestamp as a zero-width failure covers it.
        val zeroWidthCoveredByActive = DailyGapCensus.compute(
            GapCensusInput(
                day = openDay,
                liveHrAtMs = listOf(openDay.startMs, openDay.endMs),
                links = listOf(
                    CensusLink("zw-1", openDay.startMs + 100_000L, openDay.startMs + 100_000L, "bond-refused"),
                    CensusLink("active-1", openDay.startMs + 100_000L, openDay.endMs, null),
                ),
            ),
        )
        assertEquals(1, zeroWidthCoveredByActive.gaps.size)
        assertEquals(GapCause.Unknown, zeroWidthCoveredByActive.gaps[0].cause)

        // Nested and partial link overlaps:
        // - Nested inner link closing inside outer active span does not overwrite outer's close reason.
        val nestedLinks = DailyGapCensus.compute(
            GapCensusInput(
                day = openDay,
                liveHrAtMs = listOf(openDay.startMs, openDay.endMs),
                links = listOf(
                    CensusLink("outer", openDay.startMs + 50_000L, openDay.startMs + 250_000L, "status=8"),
                    CensusLink("inner", openDay.startMs + 100_000L, openDay.startMs + 150_000L, "intentional"),
                    CensusLink("after", openDay.startMs + 450_000L, null, null),
                ),
            ),
        )
        val afterOuterSeg = nestedLinks.gaps[0].segments.first { it.startMs == openDay.startMs + 250_000L }
        assertEquals(GapCause.LinkDown("status=8"), afterOuterSeg.cause)
        assertEquals(openDay.startMs + 450_000L, afterOuterSeg.endMs)

        // - Partial overlap: earlier status=8 closing inside a later active link cannot jump across
        //   the later link to override its intentional disconnect (or superseded close).
        val partialOverlap = DailyGapCensus.compute(
            GapCensusInput(
                day = openDay,
                liveHrAtMs = listOf(openDay.startMs, openDay.endMs),
                links = listOf(
                    CensusLink("early", openDay.startMs + 50_000L, openDay.startMs + 150_000L, "status=8"),
                    CensusLink("late", openDay.startMs + 100_000L, openDay.startMs + 250_000L, "intentional"),
                    CensusLink("after", openDay.startMs + 450_000L, null, null),
                ),
            ),
        )
        val afterLateSeg = partialOverlap.gaps[0].segments.first { it.startMs == openDay.startMs + 250_000L }
        assertEquals(GapCause.LinkDown("intentional"), afterLateSeg.cause)
        assertEquals(openDay.startMs + 450_000L, afterLateSeg.endMs)

        val repairedOrphan = DailyGapCensus.compute(
            GapCensusInput(
                day = openDay,
                liveHrAtMs = listOf(base, base + 100_000L),
                links = listOf(CensusLink("repaired-orphan", base, base + 100_000L, LinkIdentity.DISCONNECT_PROCESS_DEATH)),
                asOfMs = base + 300_000L,
            ),
        )
        assertEquals(
            listOf(GapSegment(base + 100_000L, base + 300_000L, GapCause.AppKilled)),
            repairedOrphan.gaps.last().segments,
        )
    }

    @Test
    fun duplicateLedgerSourceKeyDoesNotMakeCauseDependOnInputOrder() {
        val day = CensusSpan(1_000_000L, 1_200_000L)
        val end = day.startMs + 20_000L
        val input = GapCensusInput(
            day = day,
            liveHrAtMs = listOf(day.startMs, day.endMs),
            links = listOf(
                CensusLink("same-id", day.startMs, end, "status=9"),
                CensusLink("same-id", day.startMs, end, "status=8"),
            ),
        )
        val first = DailyGapCensus.compute(input)
        assertEquals(
            listOf(
                GapSegment(day.startMs, end, GapCause.Unknown),
                GapSegment(end, day.endMs, GapCause.LinkDown("status=8")),
            ),
            first.gaps.single().segments,
        )
        assertEquals(first, DailyGapCensus.compute(input.copy(links = input.links.reversed())))
    }

    @Test
    fun liveReceiptMsProvenanceFilterRejectsNonPhoneReceiptAndBackfillNeverClosesLiveGaps() {
        val recvMs = 1_773_100_800_456L
        val matchingTsSec = recvMs / 1_000L

        assertEquals(recvMs, DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, recvMs))
        assertEquals(recvMs, DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, recvMs, matchingTsSec))

        // Reject all non-phone-receipt provenance tags even when recvMs is positive.
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.STRAP_CLOCK_RAW, recvMs, matchingTsSec))
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.STRAP_CLOCK_CORRECTED, recvMs, matchingTsSec))
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.IMPORTED, recvMs, matchingTsSec))
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.UNKNOWN_LEGACY, recvMs, matchingTsSec))
        assertNull(DailyGapCensus.liveReceiptMs(null, recvMs, matchingTsSec))

        // Reject invalid recvMs or mismatched/non-positive tsSec.
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, null))
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, 0L))
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, -1_000L))
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, recvMs, matchingTsSec + 1L))
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, recvMs, matchingTsSec - 1L))
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, 500L, 0L))
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, recvMs, -1L))
        assertNull(DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, recvMs, Long.MAX_VALUE))
        assertEquals(
            Long.MAX_VALUE,
            DailyGapCensus.liveReceiptMs(TsStorageSource.PHONE_RECEIPT, Long.MAX_VALUE, Long.MAX_VALUE / 1_000L),
        )

        // End-to-end: backfilled strap-clock rows inside a live-HR outage must NOT close the live gap.
        val day = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 10), utc)!!
        val outage = CensusSpan(ms(10, 0, dayStartMs = day.startMs), ms(10, 30, dayStartMs = day.startMs))
        val rawRows = ArrayList<Triple<TsStorageSource, Long?, Long>>()
        var t = day.startMs
        while (t <= day.endMs) {
            val sec = t / 1_000L
            if (t > outage.startMs && t < outage.endMs) {
                // Historical offload backfill arrives with STRAP_CLOCK_CORRECTED / STRAP_CLOCK_RAW
                rawRows.add(Triple(TsStorageSource.STRAP_CLOCK_CORRECTED, null, sec))
                rawRows.add(Triple(TsStorageSource.STRAP_CLOCK_RAW, t, sec))
            } else {
                rawRows.add(Triple(TsStorageSource.PHONE_RECEIPT, t, sec))
            }
            t += 30_000L
        }
        val liveOnly = rawRows.mapNotNull { (src, rMs, sec) -> DailyGapCensus.liveReceiptMs(src, rMs, sec) }
        val census = DailyGapCensus.compute(GapCensusInput(day = day, liveHrAtMs = liveOnly))
        assertEquals(1, census.gaps.size)
        assertEquals(outage.startMs, census.gaps[0].startMs)
        assertEquals(outage.endMs, census.gaps[0].endMs)
        assertEquals(30L * 60_000L, census.totalGapMs)
    }

    @Test
    fun multiDeviceIsolationAndInputOrderDeterminism() {
        val day = DailyGapCensus.dayWindow(LocalDate.of(2026, 3, 10), utc)!!
        val g1 = CensusSpan(ms(3, 0, dayStartMs = day.startMs), ms(3, 20, dayStartMs = day.startMs))
        val g2 = CensusSpan(ms(7, 0, dayStartMs = day.startMs), ms(7, 25, dayStartMs = day.startMs))
        val g3 = CensusSpan(ms(11, 0, dayStartMs = day.startMs), ms(11, 15, dayStartMs = day.startMs))

        val liveHr = generateDaySamplesWithGaps(day, stepMs = 30_000L, removedOpenIntervals = listOf(g1, g2, g3))

        val events = listOf(
            // Target strap wear event for g1
            eventAt(strapDeviceId, g1.startMs, "WRIST_OFF(10)"),
            eventAt(strapDeviceId, g1.endMs, "WRIST_ON(9)"),
            // Different strap wear event covering g2 & g3 -> must NOT contaminate target strap!
            eventAt(otherDeviceId, g2.startMs, "WRIST_OFF(10)"),
            eventAt(otherDeviceId, g2.endMs, "WRIST_ON(9)"),
            eventAt(otherDeviceId, g3.startMs, "WRIST_OFF(10)"),
            eventAt(otherDeviceId, g3.endMs, "WRIST_ON(9)"),
            // Host app phone-idle event for g2 -> applies via APP_EVENT_DEVICE_ID
            eventAt(DailyGapCensus.APP_EVENT_DEVICE_ID, g2.startMs, DailyGapCensus.KIND_PHONE_IDLE_ENTER),
            eventAt(DailyGapCensus.APP_EVENT_DEVICE_ID, g2.endMs, DailyGapCensus.KIND_PHONE_IDLE_EXIT),
            // Other strap phone-idle event for g3 -> must NOT contaminate target strap!
            eventAt(otherDeviceId, g3.startMs, DailyGapCensus.KIND_PHONE_IDLE_ENTER),
            eventAt(otherDeviceId, g3.endMs, DailyGapCensus.KIND_PHONE_IDLE_EXIT),
        )
        val ledger = listOf(
            ledgerLink("target-1", day.startMs, g3.startMs, "status=8", deviceKey = strapDeviceKey),
            ledgerLink("target-2", g3.endMs, null, null, deviceKey = strapDeviceKey),
            // Different strap process-death over g1/g2/g3 -> must NOT contaminate target strap!
            ledgerLink("other-1", day.startMs, g1.startMs, LinkIdentity.DISCONNECT_PROCESS_DEATH, deviceKey = otherDeviceKey),
            ledgerLink("other-2", g3.endMs, null, null, deviceKey = otherDeviceKey),
        )

        val baseline = DailyGapCensus.fromRows(
            day = day,
            liveHrAtMs = liveHr,
            events = events,
            ledger = ledger,
            deviceId = strapDeviceId,
            deviceKey = strapDeviceKey,
        )
        assertEquals(3, baseline.gaps.size)
        assertEquals(GapCause.OffWrist, baseline.gaps[0].cause)
        assertEquals(GapCause.PhoneAsleep, baseline.gaps[1].cause)
        assertEquals(GapCause.LinkDown("status=8"), baseline.gaps[2].cause)

        // Shuffled samples (with duplicates and invalid non-positive entries), shuffled events, shuffled ledger
        // must produce an identical DayGapCensus.
        val rng = Random(20260310L)
        repeat(5) {
            val shuffledHr = (liveHr + liveHr.take(20) + listOf(0L, -100L)).shuffled(rng)
            val shuffledEvents = events.shuffled(rng)
            val shuffledLedger = ledger.shuffled(rng)
            val replay = DailyGapCensus.fromRows(
                day = day,
                liveHrAtMs = shuffledHr,
                events = shuffledEvents,
                ledger = shuffledLedger,
                deviceId = strapDeviceId,
                deviceKey = strapDeviceKey,
            )
            assertEquals(baseline, replay)
            assertEquals(baseline.msByCause.entries.toList(), replay.msByCause.entries.toList())
        }
    }

    @Test
    fun hostIdleEnterCannotBeClosedByStrapTaggedExit() {
        val day = CensusSpan(1_000_000L, 1_120_000L)
        val census = DailyGapCensus.fromRows(
            day = day,
            liveHrAtMs = listOf(day.startMs, day.endMs),
            events = listOf(
                eventAt(DailyGapCensus.APP_EVENT_DEVICE_ID, day.startMs, DailyGapCensus.KIND_PHONE_IDLE_ENTER),
                eventAt(strapDeviceId, day.endMs, DailyGapCensus.KIND_PHONE_IDLE_EXIT),
            ),
            ledger = emptyList(),
            deviceId = strapDeviceId,
        )
        assertEquals(listOf(GapSegment(day.startMs, day.endMs, GapCause.Unknown)), census.gaps.single().segments)
    }

    @Test
    fun outOfDaySamplesShortDaysAndExtremeLongBoundaries() {
        val day = CensusSpan(1_000_000L, 1_100_000L) // 100 s day

        // 1. All live HR samples strictly before day.startMs -> clipped whole-day gap, neither endpoint observed.
        val allBefore = DailyGapCensus.compute(
            GapCensusInput(
                day = day,
                liveHrAtMs = listOf(day.startMs - 50_000L, day.startMs - 10_000L),
                gapThresholdMs = 60_000L,
            ),
        )
        assertEquals(1, allBefore.gaps.size)
        assertEquals(day.startMs, allBefore.gaps[0].startMs)
        assertEquals(day.endMs, allBefore.gaps[0].endMs)
        assertFalse(allBefore.gaps[0].startObserved)
        assertFalse(allBefore.gaps[0].endObserved)

        // 2. All live HR samples strictly after analysed.endMs -> clipped whole-day gap, neither endpoint observed.
        val allAfter = DailyGapCensus.compute(
            GapCensusInput(
                day = day,
                liveHrAtMs = listOf(day.endMs + 10_000L, day.endMs + 50_000L),
                gapThresholdMs = 60_000L,
            ),
        )
        assertEquals(1, allAfter.gaps.size)
        assertEquals(day.startMs, allAfter.gaps[0].startMs)
        assertEquals(day.endMs, allAfter.gaps[0].endMs)
        assertFalse(allAfter.gaps[0].startObserved)
        assertFalse(allAfter.gaps[0].endObserved)

        // 3. Day shorter than gapThresholdMs (40 s < 60 s):
        //    - With no samples, 40 s <= 60 s -> no gap.
        //    - With pre-day and post-day samples spanning 90 s > 60 s -> whole 40 s day IS a gap (conservation).
        val shortDay = CensusSpan(1_000_000L, 1_040_000L)
        val shortEmpty = DailyGapCensus.compute(
            GapCensusInput(day = shortDay, liveHrAtMs = emptyList(), gapThresholdMs = 60_000L),
        )
        assertTrue(shortEmpty.gaps.isEmpty())

        val shortSpanned = DailyGapCensus.compute(
            GapCensusInput(
                day = shortDay,
                liveHrAtMs = listOf(shortDay.startMs - 25_000L, shortDay.endMs + 25_000L),
                gapThresholdMs = 60_000L,
            ),
        )
        assertEquals(1, shortSpanned.gaps.size)
        assertEquals(40_000L, shortSpanned.gaps[0].durationMs)
        assertFalse(shortSpanned.gaps[0].startObserved)
        assertFalse(shortSpanned.gaps[0].endObserved)

        // 4. Extreme Long boundaries without arithmetic overflow.
        val epochDay = CensusSpan(0L, 86_400_000L)
        val epochMaxHorizon = DailyGapCensus.compute(
            GapCensusInput(
                day = epochDay,
                liveHrAtMs = emptyList(),
                asOfMs = Long.MAX_VALUE,
                gapThresholdMs = 60_000L,
            ),
        )
        assertEquals(86_400_000L, epochMaxHorizon.totalGapMs)

        val maxThreshold = DailyGapCensus.compute(
            GapCensusInput(
                day = epochDay,
                liveHrAtMs = emptyList(),
                gapThresholdMs = Long.MAX_VALUE,
            ),
        )
        assertTrue(maxThreshold.gaps.isEmpty())

        val overflowingDay = DailyGapCensus.compute(
            GapCensusInput(day = CensusSpan(Long.MIN_VALUE, 0L), liveHrAtMs = emptyList(), gapThresholdMs = 1L),
        )
        assertEquals(CensusSpan(Long.MIN_VALUE, Long.MIN_VALUE), overflowingDay.analysed)
        assertEquals(0L, overflowingDay.totalGapMs)
        assertTrue(overflowingDay.gaps.isEmpty())

        // The unclipped leading gap exceeds Long.MAX_VALUE, but the piece that intersects the day fits.
        val overflowBeforeClipping = DailyGapCensus.compute(
            GapCensusInput(
                day = CensusSpan(-4L, 1L),
                liveHrAtMs = listOf(Long.MAX_VALUE),
                gapThresholdMs = Long.MAX_VALUE,
            ),
        )
        val clipped = overflowBeforeClipping.gaps.single()
        assertEquals(listOf(GapSegment(-4L, 1L, GapCause.Unknown)), clipped.segments)
        assertEquals(5L, clipped.durationMs)
        assertFalse(clipped.startObserved)
        assertFalse(clipped.endObserved)

        val invalidSamples = DailyGapCensus.compute(
            GapCensusInput(day = CensusSpan(-4L, 2L), liveHrAtMs = listOf(-2L, 0L), gapThresholdMs = 1L),
        )
        assertEquals(listOf(GapSegment(-4L, 2L, GapCause.Unknown)), invalidSamples.gaps.single().segments)

        // pairEvents accepts ts == Long.MAX_VALUE / 1000L and rejects ts == Long.MAX_VALUE / 1000L + 1L.
        val maxSec = Long.MAX_VALUE / 1_000L
        val boundaryPairs = DailyGapCensus.pairEvents(
            events = listOf(
                EventRow(strapDeviceId, maxSec - 10L, "WRIST_OFF", "{}"),
                EventRow(strapDeviceId, maxSec, "WRIST_ON", "{}"),
                EventRow(strapDeviceId, maxSec + 1L, "WRIST_OFF", "{}"),
            ),
            enterKind = DailyGapCensus.KIND_WRIST_OFF,
            exitKind = DailyGapCensus.KIND_WRIST_ON,
            allowedDeviceIds = setOf(strapDeviceId),
        )
        assertEquals(listOf(CensusSpan((maxSec - 10L) * 1_000L, maxSec * 1_000L)), boundaryPairs)

        // Multiplying this corrupt second without a guard would wrap to positive 1000ms.
        val wrappedSeconds = (1L shl 61) + 1L
        assertTrue(
            DailyGapCensus.pairEvents(
                events = listOf(
                    EventRow(strapDeviceId, wrappedSeconds, "WRIST_OFF", "{}"),
                    EventRow(strapDeviceId, 2L, "WRIST_ON", "{}"),
                ),
                enterKind = "WRIST_OFF",
                exitKind = "WRIST_ON",
            ).isEmpty(),
        )
    }
}
