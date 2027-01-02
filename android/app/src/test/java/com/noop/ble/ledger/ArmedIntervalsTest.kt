package com.noop.ble.ledger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Covers normalization, UTC/DST overlap, flooring, and ledger extraction.
 */
class ArmedIntervalsTest {

    private fun ms(isoUtc: String): Long = Instant.parse(isoUtc).toEpochMilli()

    @Test
    fun normalizeDropsInvalidSortsMergesOverlappingAndTouchingAndIsIdempotent() {
        val raw = listOf(
            ArmedInterval(500L, 500L, ArmStream.REALTIME_HR), // zero-length -> drop
            ArmedInterval(900L, 400L, ArmStream.REALTIME_HR), // inverted -> drop
            ArmedInterval(100L, 200L, ArmStream.REALTIME_IMU), // wrong stream -> drop
            ArmedInterval(300L, 400L, ArmStream.REALTIME_HR),
            ArmedInterval(100L, 200L, ArmStream.REALTIME_HR),
            ArmedInterval(200L, 250L, ArmStream.REALTIME_HR), // touching [100, 200) -> merges to [100, 250)
            ArmedInterval(240L, 310L, ArmStream.REALTIME_HR), // overlaps [100, 250) and [300, 400) -> [100, 400)
            ArmedInterval(600L, 700L, ArmStream.REALTIME_HR),
        )
        val norm = ArmedIntervals.normalize(raw, ArmStream.REALTIME_HR)
        assertEquals(
            listOf(
                ArmedInterval(100L, 400L, ArmStream.REALTIME_HR),
                ArmedInterval(600L, 700L, ArmStream.REALTIME_HR),
            ),
            norm,
        )
        // Idempotent.
        assertEquals(norm, ArmedIntervals.normalize(norm, ArmStream.REALTIME_HR))
        // IMU stream isolates cleanly.
        assertEquals(
            listOf(ArmedInterval(100L, 200L, ArmStream.REALTIME_IMU)),
            ArmedIntervals.normalize(raw, ArmStream.REALTIME_IMU),
        )
    }

    @Test
    fun overlapMinutesFloorsOnceAtEndNeverPerInterval() {
        val sleep = SleepWindow(0L, 300_000L)
        // Two disjoint 30 s armed pieces inside sleep -> 60_000 ms -> 1 minute (NOT 0 + 0 = 0).
        val twoHalves = listOf(
            ArmedInterval(10_000L, 40_000L, ArmStream.REALTIME_HR),
            ArmedInterval(100_000L, 130_000L, ArmStream.REALTIME_HR),
        )
        assertEquals(60_000L, ArmedIntervals.overlapMs(twoHalves, sleep))
        assertEquals(1L, ArmedIntervals.overlapMinutes(twoHalves, sleep))

        // 59_999 ms -> 0 minutes.
        val justUnder = listOf(ArmedInterval(0L, 59_999L, ArmStream.REALTIME_HR))
        assertEquals(59_999L, ArmedIntervals.overlapMs(justUnder, sleep))
        assertEquals(0L, ArmedIntervals.overlapMinutes(justUnder, sleep))

        // Inverted or zero-length sleep window -> 0.
        assertEquals(0L, ArmedIntervals.overlapMs(twoHalves, SleepWindow(100L, 100L)))
        assertEquals(0L, ArmedIntervals.overlapMs(twoHalves, SleepWindow(200L, 100L)))
    }

    @Test
    fun multiWindowEvaluationUnionsOverlappingSleepsAndFloorsTotalOnce() {
        val intervals = listOf(
            ArmedInterval(0L, 120_000L, ArmStream.REALTIME_HR),
            ArmedInterval(300_000L, 330_000L, ArmStream.REALTIME_HR),
            ArmedInterval(600_000L, 630_000L, ArmStream.REALTIME_HR),
        )
        // Two overlapping sleep windows (overlap on [60_000, 120_000)) plus two disjoint windows each with 30 s overlap.
        val sleeps = listOf(
            SleepWindow(0L, 120_000L),      // 120_000 ms (2 min)
            SleepWindow(60_000L, 180_000L), // 60_000 ms (1 min) — overlaps window 0 by 60_000 ms!
            SleepWindow(300_000L, 400_000L), // 30_000 ms (0 min individually)
            SleepWindow(600_000L, 700_000L), // 30_000 ms (0 min individually)
        )
        val result = ArmedIntervals.evaluateAgainstSleep(intervals, sleeps)
        assertEquals(4, result.perWindow.size)
        assertEquals(listOf(120_000L, 60_000L, 30_000L, 30_000L), result.perWindow.map { it.overlapMs })
        assertEquals(listOf(2L, 1L, 0L, 0L), result.perWindow.map { it.overlapMinutes })

        // Unioned total = 120_000 + 30_000 + 30_000 = 180_000 ms = 3 min (NOT 120+60+30+30=240k double-count, and NOT 2+1+0+0 by accident).
        assertEquals(180_000L, result.totalOverlapMs)
        assertEquals(3L, result.totalOverlapMinutes)

        // Two disjoint nights with 30s each: per-window minutes are [0, 0], totalOverlapMinutes is 1!
        val twoNights = ArmedIntervals.evaluateAgainstSleep(
            intervals,
            listOf(SleepWindow(300_000L, 400_000L), SleepWindow(600_000L, 700_000L)),
        )
        assertEquals(listOf(0L, 0L), twoNights.perWindow.map { it.overlapMinutes })
        assertEquals(60_000L, twoNights.totalOverlapMs)
        assertEquals(1L, twoNights.totalOverlapMinutes)
    }

    @Test
    fun sleepWindowFromEpochSecondsConvertsEffectiveStartTsCleanly() {
        val startTs = 1_800_000_000L
        val adjustedStartTs = 1_800_000_600L
        val endTs = 1_800_028_800L
        val effectiveStartSec = adjustedStartTs
        val w = SleepWindow.fromEpochSeconds(effectiveStartSec, endTs)
        assertEquals(adjustedStartTs * 1_000L, w.startMs)
        assertEquals(endTs * 1_000L, w.endMs)
        assertTrue(w.startMs > startTs * 1_000L)
    }

    @Test
    fun utcEpochOverlapIsExactAcrossUsDstSpringForwardAndFallBack() {
        // Spring forward (America/New_York 2026-03-08 02:00 EST -> 03:00 EDT = 07:00Z):
        // 06:50Z -> 07:10Z is exactly 20 real minutes.
        val springSleep = SleepWindow(ms("2026-03-08T04:00:00Z"), ms("2026-03-08T11:00:00Z"))
        val springArmed = listOf(ArmedInterval(ms("2026-03-08T06:50:00Z"), ms("2026-03-08T07:10:00Z"), ArmStream.REALTIME_HR))
        assertEquals(20L * 60_000L, ArmedIntervals.overlapMs(springArmed, springSleep))
        assertEquals(20L, ArmedIntervals.overlapMinutes(springArmed, springSleep))

        // Fall back (America/New_York 2026-11-01 02:00 EDT -> 01:00 EST = 06:00Z):
        // 05:30Z -> 06:30Z is exactly 60 real minutes.
        val fallSleep = SleepWindow(ms("2026-11-01T03:00:00Z"), ms("2026-11-01T12:00:00Z"))
        val fallArmed = listOf(ArmedInterval(ms("2026-11-01T05:30:00Z"), ms("2026-11-01T06:30:00Z"), ArmStream.REALTIME_HR))
        assertEquals(60L * 60_000L, ArmedIntervals.overlapMs(fallArmed, fallSleep))
        assertEquals(60L, ArmedIntervals.overlapMinutes(fallArmed, fallSleep))
    }

    @Test
    fun fromLedgerRecordsExtractsClosedAndOptionalAsOfOpenIntervalsAndMergesAcrossLinks() {
        val link1 = LinkLedgerRecord(
            linkId = "l1",
            startedAtMs = 1_000L,
            endedAtMs = 5_000L,
            redactedDeviceId = "AA:XX:XX:XX:XX:FF",
            streamArm = StreamArmLog(
                intervals = listOf(
                    RawArmedInterval(1, ArmStream.REALTIME_HR, startMs = 1_000L, endMs = 4_000L, lastObsMs = 4_000L, closeReason = StreamArm.CLOSE_DISCONNECT),
                    RawArmedInterval(2, ArmStream.REALTIME_IMU, startMs = 2_000L, endMs = 3_000L, lastObsMs = 3_000L, closeReason = StreamArm.CLOSE_DISARM),
                ),
            ),
        )
        val link2 = LinkLedgerRecord(
            linkId = "l2",
            startedAtMs = 4_000L,
            endedAtMs = null,
            redactedDeviceId = "AA:XX:XX:XX:XX:FF",
            streamArm = StreamArmLog(
                intervals = listOf(
                    RawArmedInterval(1, ArmStream.REALTIME_HR, startMs = 4_000L, endMs = null, lastObsMs = 6_000L, closeReason = null),
                ),
            ),
        )

        // Default asOfMs = null omits unclosed interval on link2.
        assertEquals(
            listOf(ArmedInterval(1_000L, 4_000L, ArmStream.REALTIME_HR)),
            ArmedIntervals.fromLedgerRecords(listOf(link1, link2)),
        )
        // Explicit asOfMs = 8_000L includes and merges touching [1_000, 4_000) + [4_000, 8_000) -> [1_000, 8_000).
        assertEquals(
            listOf(ArmedInterval(1_000L, 8_000L, ArmStream.REALTIME_HR)),
            ArmedIntervals.fromLedgerRecords(listOf(link1, link2), asOfMs = 8_000L),
        )
        // Stream filter isolates IMU.
        assertEquals(
            listOf(ArmedInterval(2_000L, 3_000L, ArmStream.REALTIME_IMU)),
            ArmedIntervals.fromLedgerRecords(listOf(link1, link2), stream = ArmStream.REALTIME_IMU),
        )
    }

    @Test
    fun midnightCrossingClipsToSleepAndIgnoresUnarmedLinks() {
        val from = ms("2026-11-23T23:50:00Z")
        val midnight = ms("2026-11-24T00:00:00Z")
        val end = ms("2026-11-24T00:20:00Z")
        val unarmed = LinkLedgerRecord("unarmed", from, end, "AA:XX:XX:XX:XX:FF")
        assertEquals(0L, ArmedIntervals.overlapMs(ArmedIntervals.fromLedgerRecords(listOf(unarmed)), SleepWindow(from, end)))
        val armed = listOf(ArmedInterval(from, end, ArmStream.REALTIME_HR))
        val sleep = SleepWindow(midnight - 60_000L, midnight + 120_000L)
        assertEquals(180_000L, ArmedIntervals.overlapMs(armed, sleep))
    }

    @Test
    fun overflowingConversionIsInvalidAndSignedEpochOverlapNeverWraps() {
        val all = listOf(ArmedInterval(Long.MIN_VALUE, Long.MAX_VALUE, ArmStream.REALTIME_HR))
        assertEquals(0L, ArmedIntervals.overlapMs(all, SleepWindow.fromEpochSeconds(Long.MAX_VALUE, 1L)))
        assertEquals(2L, ArmedIntervals.overlapMs(all, SleepWindow(-1L, 1L)))
        assertEquals(Long.MAX_VALUE, ArmedIntervals.overlapMs(all, SleepWindow(Long.MIN_VALUE, Long.MAX_VALUE)))
    }

    @Test
    fun endedLinkCannotExtendAnUnclosedIntervalToAsOf() {
        val orphan = LinkLedgerRecord(
            "orphan", 100L, 300L, "AA:XX:XX:XX:XX:FF",
            streamArm = StreamArmLog(intervals = listOf(
                RawArmedInterval(1, ArmStream.REALTIME_HR, 150L, null, 200L, null),
            )),
        )
        assertEquals(
            listOf(ArmedInterval(150L, 200L, ArmStream.REALTIME_HR)),
            ArmedIntervals.fromLedgerRecords(listOf(orphan), asOfMs = 100_000L),
        )
    }
}
