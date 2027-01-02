package com.noop.ui.today

import android.app.Application
import com.noop.biohack.DemoPkScenario
import com.noop.biohack.DemoPkScenarios
import com.noop.core.CoreRead
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The sample and demo PK telemetry hand out the Effort series on the scale its live twin
 * (`AndroidPkTelemetrySource.readDailySeries` → `CoreRead.series(Effort)`) hands out: the stored 0–100 Effort.
 * Nothing reads this series today; this keeps the next reader right in every mode. The other sample and demo
 * fields (the PK day summary's `dayStrain`, the Pond triplet) stay on 0–21, as their live twins now do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SampleEffortSeriesScaleTest {
    private val anchor = LocalDate.of(2026, 12, 15)
    private val zone = ZoneId.of("UTC")

    @Test
    fun theSampleEffortSeriesIsTheStoredEffort() {
        val fixture = buildSampleFixture(anchor, zone)
        val iso = anchor.toString()
        val series = SamplePkTelemetrySource(fixture).readDailySeries(CoreRead.Metric.Effort, iso, iso)
        assertEquals("the anchor's strain 12.6 is Effort 60", 60.0, series.getValue(iso), 1e-6)
        // The sample's PK day summary keeps the 0–21 strain its consumer and its live twin carry.
        assertEquals(12.6, SamplePkTelemetrySource(fixture).readDaySummary(iso)!!.dayStrain!!, 1e-9)
    }

    @Test
    fun theDemoEffortSeriesIsTheStoredEffort() {
        val telemetry = DemoPkScenarios.syntheticFixtureTelemetry(anchor, DemoPkScenario.ALL, zone)
        val iso = anchor.minusDays(30).toString()
        val series = telemetry.readDailySeries(CoreRead.Metric.Effort, iso, iso)
        assertEquals("the demo's strain 10.5 is Effort 50", 50.0, series.getValue(iso), 1e-6)
        assertEquals(10.5, telemetry.readDaySummary(iso)!!.dayStrain!!, 1e-9)
        assertNull(telemetry.readDailySeries(CoreRead.Metric.Effort, "1999-01-01", "1999-01-02")["1999-01-01"])
    }
}
