package com.noop.analytics

import com.noop.data.HrSample
import com.noop.data.StepSample
import org.junit.Assert.assertEquals
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the analyzeDay hot-path optimization (#996): the integer UTC-bounds membership check that replaced
 * the per-sample `dayString(ts, offsetSec) == day` DateFormatter must be BYTE-IDENTICAL to it. If the two
 * ever diverge, samples get attributed to the wrong calendar day (wrong step / calorie / Effort totals), so
 * this sweeps timestamps densely across BOTH midnight edges at a range of fixed offsets — including the
 * FRACTIONAL ones (+5:30 Kolkata, +5:45 Kathmandu, −9:30 Marquesas, −3:30 Newfoundland) — and asserts the two
 * agree at every point. The macOS twin is `AnalyticsEngineDayBoundsTests` (same anchor, same prime step, same
 * offsets) so the cross-platform golden vectors stay in lockstep.
 */
class DayTimeCodecDayBoundsTest {

    // --- Membership equivalence sweep -----------------------------------------

    @Test fun integerBoundsMatchDayStringAcrossMidnightAndOffsets() {
        val anchor = 1_700_000_000L  // 2023-11-14T22:13:20Z
        val offsets = listOf(
            0L,
            -4 * 3600L, 5 * 3600L, 13 * 3600L, -12 * 3600L, 14 * 3600L,
            5 * 3600L + 1800L,      // +5:30 Kolkata
            5 * 3600L + 2700L,      // +5:45 Kathmandu
            -(9 * 3600L + 1800L),   // −9:30 Marquesas
            -(3 * 3600L + 1800L),   // −3:30 Newfoundland
        )
        for (off in offsets) {
            val day = DayTimeCodec.dayString(anchor, off)
            val start = DayTimeCodec.dayStartUtcSeconds(day)
            // ±28 h around the anchor at a prime step, so both midnight edges of `day` are crossed densely
            // and never in phase with the day grid.
            var ts = anchor - 100_800L
            while (ts < anchor + 100_800L) {
                val viaFormatter = DayTimeCodec.dayString(ts, off) == day
                val viaBounds = (ts + off) >= start && (ts + off) < start + 86_400L
                assertEquals("ts=$ts off=$off", viaFormatter, viaBounds)
                ts += 97L
            }
        }
    }

    @Test fun exactMidnightEdgesAtFractionalOffset() {
        // The two boundary seconds are where an off-by-one would hide: the local-midnight second is IN the
        // day, the next local-midnight second is OUT. +5:30 so a whole-hour bug can't pass by luck.
        val off = 5 * 3600L + 1800L
        val day = "2021-06-15"
        val start = DayTimeCodec.dayStartUtcSeconds(day)   // 2021-06-15T00:00:00Z = 1623715200
        assertEquals(1_623_715_200L, start)
        val localMidnightUtcTs = start - off                  // wall-clock 00:00 +05:30 as a UTC instant
        val probes = listOf(
            localMidnightUtcTs to true,            // first second of the local day
            localMidnightUtcTs - 1 to false,       // last second of the day before
            localMidnightUtcTs + 86_399 to true,   // last second of the local day
            localMidnightUtcTs + 86_400 to false,  // first second of the next
        )
        for ((probe, expected) in probes) {
            assertEquals("probe=$probe", expected, DayTimeCodec.dayString(probe, off) == day)
            assertEquals("probe=$probe", expected, (probe + off) >= start && (probe + off) < start + 86_400L)
        }
    }

    // --- dayStartUtcSeconds ----------------------------------------------------

    @Test fun dayStartUtcSecondsIsUtcMidnight() {
        assertEquals(0L, DayTimeCodec.dayStartUtcSeconds("1970-01-01"))
        // 1_700_000_000 is 2023-11-14T22:13:20Z, so that day's UTC midnight is 80_000 s earlier.
        assertEquals(1_699_920_000L, DayTimeCodec.dayStartUtcSeconds("2023-11-14"))
        assertEquals(1_623_715_200L, DayTimeCodec.dayStartUtcSeconds("2021-06-15"))
    }

    @Test fun dayStartUtcSecondsRoundTripsThroughDayString() {
        for (day in listOf("1970-01-01", "2021-06-15", "2023-11-14", "2024-02-29", "2026-12-31")) {
            assertEquals(day, DayTimeCodec.dayString(DayTimeCodec.dayStartUtcSeconds(day)))
        }
    }

    @Test fun malformedDayFallsBackToEmptyEpochWindowNotATrap() {
        // Nil-tolerant failure mode (#996 review): a malformed `day` degrades to 0 — an empty 1970 window no
        // real sample matches — on BOTH platforms, never a crash. Unreachable in practice (`day` always comes
        // from dayString), locked so the parity can't silently drift.
        assertEquals(0L, DayTimeCodec.dayStartUtcSeconds("not-a-day"))
        assertEquals(0L, DayTimeCodec.dayStartUtcSeconds(""))
    }

    // --- Byte-identity pin: same inputs → same DailyMetric numbers -------------

    /** The optimization's whole contract: analyzeDay over FULL streams (which the tsInDay bounds check must
     *  trim to the day) produces the IDENTICAL DailyMetric as analyzeDay over streams PRE-trimmed with the old
     *  formatter compare. Runs at a fractional offset with spill samples planted on both sides of the local
     *  day, so any membership divergence changes the step/kcal/Effort numbers and fails equals. */
}
