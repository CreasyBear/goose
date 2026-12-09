package com.noop.ui.goose


import com.noop.ui.trends.GooseBaselines
import com.noop.ui.trends.GooseMetricKey
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.prefs.TemperatureUnit
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The lane-0 shared APIs: baselines come back in display units, skin temperature follows the unit, the ledger is numeric. */
class GooseSpineApiTest {
    @Test fun effortBaselineIsInStrainUnitsSoItSubtractsFromADisplayedValue() {
        val pts = listOf(CoreRead.Point("2026-12-01", 22.0), CoreRead.Point("2026-12-02", 24.0))
        val base = GooseBaselines.baselineFromPoints(CoreRead.Metric.Effort, pts)!!
        assertEquals(23.0 * 21.0 / 100.0, base, 1e-9)
        assertEquals(60.0, GooseBaselines.baselineFromPoints(CoreRead.Metric.Hrv, listOf(CoreRead.Point("d", 58.0), CoreRead.Point("e", 62.0)))!!, 1e-9)
        assertNull(GooseBaselines.baselineFromPoints(CoreRead.Metric.Effort, emptyList()))
    }

    @Test fun valuesOverloadExcludesTheShownDayAndAnythingOlderThanSeven() {
        val day = LocalDate.parse("2026-12-05")
        val v = listOf(
            day.minusDays(8) to 100.0, day.minusDays(7) to 10.0, day.minusDays(1) to 20.0, day to 999.0,
        )
        assertEquals(15.0, GooseBaselines.sevenDayBaseline(v, day)!!, 1e-9)
    }

    @Test fun skinTempReadsTheSameInFahrenheitEverywhere() {
        val f = TemperatureUnit.FAHRENHEIT
        assertEquals("+0.9 °F", GooseMetricKey.SkinTemp.formatValue(0.5, temp = f))
        assertEquals("+0.9 °F", GooseMetricKey.SkinTemp.formatDelta(0.5, temp = f))
        assertEquals("92.1 °F", GooseMetricKey.SkinTemp.formatValue(33.4, temp = f))
        assertEquals("+0.5 °C", GooseMetricKey.SkinTemp.formatValue(0.5))
        assertEquals("92.1", GooseMetricKey.SkinTemp.formatAxisTick(33.4, temp = f))
    }

    @Test fun ledgerCarriesNumbersAndPerDayBalance() {
        val l = CoreSleepDebt.parse(
            """{"nightCount":2,"deltas":[-30,-48],"balanceMin":-87.0,"needMin":480.0,"balanceText":"−1h 27m",
               "needText":"8h 0m","balanceByDay":[{"day":"2026-12-04","balanceMin":-40.5},{"day":"2026-12-05","balanceMin":-87.0}]}""",
        )!!
        assertEquals(-87.0, l.balanceMin, 0.0)
        assertEquals(480.0, l.needMin, 0.0)
        assertEquals(l.balanceMin, l.balanceByDay.last().balanceMin, 0.0)
        assertEquals("2026-12-04", l.balanceByDay.first().day)
    }

    @Test fun displayMagnitudeIsTheOneTemperatureConversion() {
        val f = TemperatureUnit.FAHRENHEIT
        val sk = GooseMetricKey.SkinTemp
        assertEquals(92.12, sk.displayMagnitude(33.4, com.noop.prefs.UnitSystem.METRIC, f), 1e-9)
        assertEquals(0.9, sk.displayMagnitude(0.5, com.noop.prefs.UnitSystem.METRIC, f), 1e-9)
        assertEquals(0.5, sk.displayMagnitude(0.5, com.noop.prefs.UnitSystem.METRIC), 1e-9)
    }

    @Test fun correlationKeysFromTheCoreOpenTheirOwnPage() {
        assertEquals(GooseMetricKey.RespRate, GooseMetricKey.fromWire("resp_rate"))
        assertEquals(GooseMetricKey.SkinTemp, GooseMetricKey.fromWire("skin_temp"))
        assertEquals(GooseMetricKey.SleepMinutes, GooseMetricKey.fromWire("sleep_total_min"))
        assertEquals(GooseMetricKey.SleepEfficiency, GooseMetricKey.fromWire("sleep_efficiency"))
    }

    @Test fun skinTempBaselineDoesNotMixAbsoluteReadingsWithDeviations() {
        val pts = listOf(CoreRead.Point("2026-12-01", 34.0), CoreRead.Point("2026-12-02", 0.2), CoreRead.Point("2026-12-03", 0.4))
        assertEquals(0.3, GooseBaselines.baselineFromPoints(CoreRead.Metric.SkinTemp, pts)!!, 1e-9)
    }

    @Test fun ledgerAsOfHasOneTodayRuleAndThatDaysNeed() {
        val l = CoreSleepDebt.Ledger(
            nightCount = 3, onTarget = false, isDebt = true, deltas = listOf(-30.0), headline = "≈1h 27m", tag = "sleep debt",
            read = "", balanceText = "−1h 27m", needText = "8h 30m", tone = "warning", balanceMin = -87.0, needMin = 510.0,
            balanceByDay = listOf(
                CoreSleepDebt.DayBalance("2026-12-03", -20.0, 480.0, 2, listOf(-10.0)),
                CoreSleepDebt.DayBalance("2026-12-04", -48.0, 480.0, 3, listOf(-10.0, -30.0)),
                CoreSleepDebt.DayBalance("2026-12-05", -87.0, 510.0, 3, listOf(-30.0)),
            ),
        )
        assertEquals(l, l.asOf(LocalDate.parse("2026-12-05")))
        assertEquals(l, l.asOf(LocalDate.parse("2026-12-09")))
        val past = l.asOf(LocalDate.parse("2026-12-04"))!!
        assertEquals(-48.0, past.balanceMin, 0.0)
        assertEquals(480.0, past.needMin, 0.0)
        assertEquals("8h 0m", past.needText)
        assertEquals("−48m", past.balanceText)
        assertEquals(2, past.balanceByDay.size)
        assertNull(l.asOf(LocalDate.parse("2026-12-01")))
    }
}
