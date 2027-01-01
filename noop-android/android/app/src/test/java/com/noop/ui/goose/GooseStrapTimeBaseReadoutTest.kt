package com.noop.ui.goose

import com.noop.domain.GooseLogic
import com.noop.domain.StrapIdentityCell
import com.noop.domain.StrapTimeBaseReadout


import com.noop.ble.ledger.ClockOffsetReason
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.RrUnitVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Locale

/** Pure unit tests for Strap Hub TIME BASE panel formatting (#95, #96). */
class GooseStrapTimeBaseReadoutTest {

    private val nov25 = 1_795_598_040_000L

    private fun row(
        clockOffsetMs: Long? = null,
        clockRttMs: Long? = null,
        clockStatus: ClockOffsetReason? = null,
        rrUnitRatio: Double? = null,
        rrUnitVerdict: RrUnitVerdict? = null,
        rrWindowMs: Long? = null,
        rrBeatCount: Int? = null,
    ) = LinkLedgerRecord(
        linkId = "link-tb",
        startedAtMs = nov25,
        endedAtMs = nov25 + 310_000L,
        redactedDeviceId = "AA:XX:XX:XX:XX:FF",
        hardwareFamily = "whoop5",
        clockOffsetMs = clockOffsetMs,
        clockRttMs = clockRttMs,
        clockStatus = clockStatus,
        rrUnitRatio = rrUnitRatio,
        rrUnitVerdict = rrUnitVerdict,
        rrWindowMs = rrWindowMs,
        rrBeatCount = rrBeatCount,
    )

    private fun assertCleanHardwareTokens(readout: StrapTimeBaseReadout) {
        for (cell in listOf(readout.offset, readout.rtt, readout.rr)) {
            for (text in listOf(cell.value, cell.sub)) {
                assertFalse("no prose 'Tap' in '$text'", text.contains("Tap", ignoreCase = true))
                assertFalse("no grouping comma in '$text'", text.contains(','))
                assertFalse("no lowercase letters in '$text'", text.any { it.isLowerCase() })
                assertFalse("no unit verdict in '$text'", text.contains("MS_1000") || text.contains("TICKS_1024") || text.contains("INCONCLUSIVE"))
            }
        }
    }

    @Test
    fun nullAndEmptyRowsRenderDashesWithStableEmptySubs() {
        val empty = StrapTimeBaseReadout(
            offset = StrapIdentityCell("—"),
            rtt = StrapIdentityCell("—"),
            rr = StrapIdentityCell("—"),
        )
        assertEquals(empty, GooseLogic.strapTimeBaseReadout(null).also(::assertCleanHardwareTokens))
        assertEquals(empty, GooseLogic.strapTimeBaseReadout(row()).also(::assertCleanHardwareTokens))
    }

    @Test
    fun validClockOffsetsFormatSignedMsAndSecondsThreshold() {
        val behind = GooseLogic.strapTimeBaseReadout(
            row(clockOffsetMs = 1_700L, clockRttMs = 42L, clockStatus = ClockOffsetReason.VALID),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("+1700 MS", "STRAP BEHIND"), behind.offset)
        assertEquals(StrapIdentityCell("42 MS"), behind.rtt)

        val ahead = GooseLogic.strapTimeBaseReadout(
            row(clockOffsetMs = -150L, clockRttMs = 100L, clockStatus = ClockOffsetReason.VALID),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("-150 MS", "STRAP AHEAD"), ahead.offset)
        assertEquals(StrapIdentityCell("100 MS"), ahead.rtt)

        val zero = GooseLogic.strapTimeBaseReadout(
            row(clockOffsetMs = 0L, clockRttMs = 18L, clockStatus = ClockOffsetReason.VALID),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("0 MS"), zero.offset)

        assertEquals(
            StrapIdentityCell("+99999 MS", "STRAP BEHIND"),
            GooseLogic.strapTimeBaseReadout(row(clockOffsetMs = 99_999L, clockStatus = ClockOffsetReason.VALID)).also(::assertCleanHardwareTokens).offset,
        )
        assertEquals(
            StrapIdentityCell("+100 S", "STRAP BEHIND"),
            GooseLogic.strapTimeBaseReadout(row(clockOffsetMs = 100_000L, clockStatus = ClockOffsetReason.VALID)).also(::assertCleanHardwareTokens).offset,
        )
        assertEquals(
            StrapIdentityCell("-1800 S", "STRAP AHEAD"),
            GooseLogic.strapTimeBaseReadout(row(clockOffsetMs = -1_800_000L, clockStatus = ClockOffsetReason.VALID)).also(::assertCleanHardwareTokens).offset,
        )
    }

    @Test
    fun invalidClockStatusesRenderExplicitReasonSubAndRetainMeasuredRtt() {
        val zeroClock = GooseLogic.strapTimeBaseReadout(
            row(clockOffsetMs = null, clockRttMs = 42L, clockStatus = ClockOffsetReason.SENTINEL_ZERO_CLOCK),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("INVALID", "ZERO CLOCK"), zeroClock.offset)
        assertEquals(StrapIdentityCell("42 MS"), zeroClock.rtt)

        val maxClock = GooseLogic.strapTimeBaseReadout(
            row(clockStatus = ClockOffsetReason.SENTINEL_MAX_CLOCK, clockRttMs = 50L),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("INVALID", "MAX CLOCK"), maxClock.offset)

        val excessive = GooseLogic.strapTimeBaseReadout(
            row(clockStatus = ClockOffsetReason.EXCESSIVE_RTT, clockRttMs = 12_000L),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("INVALID", "RTT OVER 10 S"), excessive.offset)
        assertEquals(StrapIdentityCell("12000 MS"), excessive.rtt)

        val unpaired = GooseLogic.strapTimeBaseReadout(
            row(clockStatus = ClockOffsetReason.MISSING_SEND_TIMESTAMP, clockRttMs = null),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("INVALID", "UNPAIRED REPLY"), unpaired.offset)
        assertEquals(StrapIdentityCell("—"), unpaired.rtt)
    }

    @Test
    fun rrRatioRendersThreeDecimalsWithWindowSecondsAndHidesPreV4RatioWithoutWindow() {
        val ms = GooseLogic.strapTimeBaseReadout(
            row(rrUnitRatio = 1.0, rrUnitVerdict = RrUnitVerdict.MS_1000, rrWindowMs = 300_000L, rrBeatCount = 300),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("1.000", "300 S"), ms.rr)

        val sub = GooseLogic.strapTimeBaseReadout(
            row(rrUnitRatio = 0.9764, rrUnitVerdict = RrUnitVerdict.INCONCLUSIVE, rrWindowMs = 300_412L, rrBeatCount = 300),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("0.976", "300 S"), sub.rr)

        val ticks = GooseLogic.strapTimeBaseReadout(
            row(rrUnitRatio = 1.0244, rrUnitVerdict = RrUnitVerdict.TICKS_1024, rrWindowMs = 301_000L, rrBeatCount = 301),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("1.024", "301 S"), ticks.rr)

        // Pre-v4 row: ratio without window length is never shown as evidence.
        val preV4 = GooseLogic.strapTimeBaseReadout(
            row(rrUnitRatio = 1.0, rrUnitVerdict = RrUnitVerdict.MS_1000, rrWindowMs = null, rrBeatCount = null),
        ).also(::assertCleanHardwareTokens)
        assertEquals(StrapIdentityCell("—"), preV4.rr)

        val invalid = GooseLogic.strapTimeBaseReadout(
            row(rrUnitRatio = Double.POSITIVE_INFINITY, rrWindowMs = 300_000L, rrBeatCount = 300),
        )
        assertEquals(StrapIdentityCell("—"), invalid.rr)
    }

    @Test
    fun ratioFormattingIsLocaleIndependentUnderGermanyDefault() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val r = GooseLogic.strapTimeBaseReadout(
                row(rrUnitRatio = 1.0, rrUnitVerdict = RrUnitVerdict.MS_1000, rrWindowMs = 300_000L, rrBeatCount = 300),
            ).also(::assertCleanHardwareTokens)
            assertEquals(StrapIdentityCell("1.000", "300 S"), r.rr)
        } finally {
            Locale.setDefault(previous)
        }
    }
}
