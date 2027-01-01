package com.noop.ui.goose

import com.noop.domain.GooseLogic
import com.noop.domain.StrapDrainReadout
import com.noop.domain.StrapIdentityCell


import com.noop.ui.strain.matches
import com.noop.analytics.BatteryEstimator
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.data.BatteryProvenance
import com.noop.data.BatterySample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GooseStrapDrainReadoutTest {

    private val noProseRegex = Regex("""^[A-Z0-9 %./·—]*$""")

    private fun assertNoProse(readout: StrapDrainReadout) {
        val fields = listOf(
            readout.source.value, readout.source.sub,
            readout.live.value, readout.live.sub,
            readout.passive.value, readout.passive.sub,
        )
        for (text in fields) {
            assertTrue("Readout cell violates strict no-prose token grammar: '$text'", noProseRegex.matches(text))
        }
    }

    @Test
    fun emptyInputsProduceStableDashCellsWithZeroProse() {
        val out = GooseLogic.strapDrainReadout(
            readings = emptyList(),
            links = emptyList(),
            ratedHours = BatteryEstimator.ratedLifeHoursWhoop5,
            nowMs = 1_736_000_000_000L,
        )
        assertEquals(StrapIdentityCell("—", "—"), out.source)
        assertEquals(StrapIdentityCell("—", "—"), out.live)
        assertEquals(StrapIdentityCell("—", "—"), out.passive)
        assertNoProse(out)
    }

    @Test
    fun peerSublineEnforces300sInclusiveVs301sCutoff() {
        val base = 1_736_000_000L
        val latestEvent = BatterySample("mg", base, soc = 84.4, source = BatteryProvenance.EVENT, normalizedPct = 84.4)
        val peerAt300 = BatterySample("mg", base - 300L, soc = 85.0, source = BatteryProvenance.STD_2A19, normalizedPct = 85.0)
        val peerAt301 = BatterySample("mg", base - 301L, soc = 85.0, source = BatteryProvenance.STD_2A19, normalizedPct = 85.0)

        val within300 = GooseLogic.strapDrainReadout(
            readings = listOf(latestEvent, peerAt300),
            links = emptyList(),
            ratedHours = BatteryEstimator.ratedLifeHoursWhoop5,
            nowMs = base * 1000L,
        )
        assertEquals(StrapIdentityCell("EVENT", "2A19 85%"), within300.source)
        assertNoProse(within300)

        val beyond300 = GooseLogic.strapDrainReadout(
            readings = listOf(latestEvent, peerAt301),
            links = emptyList(),
            ratedHours = BatteryEstimator.ratedLifeHoursWhoop5,
            nowMs = base * 1000L,
        )
        assertEquals(StrapIdentityCell("EVENT", "—"), beyond300.source)
        assertNoProse(beyond300)
    }

    @Test
    fun measuredAndUnmeasuredModesFormatUncappedSlopesAndSpans() {
        val t0 = 1_736_000_000L
        // Link 1 (whoop5): t0 .. t0 + 4h (LIVE_STREAMING, drops 80 -> 72 = 2.00 %/hr)
        // Gap: t0 + 4h .. t0 + 104h (PASSIVE_BANKING, drops 72 -> 56 over 100h = 0.16 %/hr, uncapped!)
        val link = LinkLedgerRecord(
            linkId = "link-1",
            startedAtMs = t0 * 1000L,
            endedAtMs = (t0 + 4L * 3_600L) * 1000L,
            redactedDeviceId = "mg-01",
            hardwareFamily = "whoop5",
        )
        val readings = listOf(
            BatterySample("mg", t0, soc = 80.0, source = BatteryProvenance.EVENT, normalizedPct = 80.0),
            BatterySample("mg", t0 + 2L * 3_600L, soc = 76.0, source = BatteryProvenance.EVENT, normalizedPct = 76.0),
            BatterySample("mg", t0 + 4L * 3_600L, soc = 72.0, source = BatteryProvenance.EVENT, normalizedPct = 72.0),
            BatterySample("mg", t0 + 5L * 3_600L, soc = 72.0, source = BatteryProvenance.EVENT, normalizedPct = 72.0),
            BatterySample("mg", t0 + 55L * 3_600L, soc = 64.0, source = BatteryProvenance.EVENT, normalizedPct = 64.0),
            BatterySample("mg", t0 + 105L * 3_600L, soc = 56.0, source = BatteryProvenance.EVENT, normalizedPct = 56.0),
            BatterySample("mg", t0 + 105L * 3_600L, soc = 56.0, source = BatteryProvenance.STD_2A19, normalizedPct = 56.0),
        )
        val out = GooseLogic.strapDrainReadout(
            readings = readings,
            links = listOf(link),
            ratedHours = BatteryEstimator.ratedLifeHoursWhoop5,
            nowMs = (t0 + 105L * 3_600L) * 1000L,
        )
        assertEquals(StrapIdentityCell("EVENT", "2A19 56%"), out.source)
        assertEquals(StrapIdentityCell("2.00", "3 · 4.0 H"), out.live)
        assertEquals(StrapIdentityCell("0.16", "3 · 100.0 H"), out.passive)
        assertNoProse(out)

        // Sub-threshold live run (0.8 h): shows "—" over "2 · 0.8 H"
        val shortReadings = listOf(
            BatterySample("mg", t0, soc = 80.0, source = BatteryProvenance.COMMAND, normalizedPct = 80.0),
            BatterySample("mg", t0 + 2_880L, soc = 79.0, source = BatteryProvenance.COMMAND, normalizedPct = 79.0),
        )
        val shortOut = GooseLogic.strapDrainReadout(
            readings = shortReadings,
            links = listOf(link),
            ratedHours = BatteryEstimator.ratedLifeHoursWhoop5,
            nowMs = (t0 + 3_000L) * 1000L,
        )
        assertEquals(StrapIdentityCell("CMD", "—"), shortOut.source)
        assertEquals(StrapIdentityCell("—", "2 · 0.8 H"), shortOut.live)
        assertEquals(StrapIdentityCell("—", "—"), shortOut.passive)
        assertNoProse(shortOut)
    }

    @Test
    fun perModeUsesItsOwnSourceAndNeverSpansUnobservedLinksOrExplicitCharging() {
        val selected = LinkLedgerRecord("live", 1_999L, 10_801_999L, "mg", hardwareFamily = "whoop5")
        val foreign = LinkLedgerRecord("foreign", 21_000_000L, 22_000_000L, "other", hardwareFamily = "whoop5")
        val secondLive = selected.copy(linkId = "second", startedAtMs = 36_000_000L, endedAtMs = 55_000_000L)
        fun event(ts: Long, pct: Double?, charging: Boolean? = null) =
            BatterySample("mg", ts, soc = pct, normalizedPct = pct, source = BatteryProvenance.EVENT, charging = charging)
        fun standard(ts: Long, pct: Double) =
            BatterySample("mg", ts, soc = pct, normalizedPct = pct, source = BatteryProvenance.STD_2A19)
        val rows = listOf(
            standard(1, 90.0), standard(10_801, 60.0),
            event(12_000, 90.0), event(16_000, 85.0),
            event(25_000, 80.0), event(29_000, 75.0),
            event(36_000, 79.0), event(41_000, null, charging = true), event(50_000, 61.0),
            BatterySample("mg", 55_000, soc = 25.0), // Legacy source does not supply mode evidence.
        )
        val result = GooseLogic.strapDrainReadout(rows.reversed(), listOf(selected, secondLive),
            BatteryEstimator.ratedLifeHoursWhoop5, 55_000_000L, listOf(foreign))
        assertEquals(StrapIdentityCell("10.00", "2 · 3.0 H"), result.live)
        assertEquals(StrapIdentityCell("—", "2 · 1.1 H"), result.passive)
    }
}
