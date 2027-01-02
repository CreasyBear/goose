package com.noop.ui.trends

import com.noop.data.GoldenSnapshot
import com.noop.data.GoldenSnapshotContract
import com.noop.data.TrendLane
import com.noop.data.TrendMetric
import com.noop.ui.designsystem.compositeReading
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Trends instrument's lanes against the golden fixtures: each lane's caption reads its latest value. */
class ExposurePhysiologyLanesTest {

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return dir
    }

    private fun golden(id: String): GoldenSnapshot =
        GoldenSnapshotContract.decode(File(repoRoot(), "spec/golden-snapshots/$id.json").readText())

    private fun model(id: String, days: Int): ExposurePhysiologyModel {
        val s = golden(id)
        val history = TrendsHistory.fromGolden(s)
        return ExposurePhysiologyModel.fromGolden(s.trends, days, history.compounds, history.calibration.isCalibrated)
    }

    private val twelve = "01_twelve_simultaneous_multi_route"
    private val sparse = "02_sparse_90d_gaps_missing_spo2"

    // ---- T1: each lane shows its current value ------------------------------------------------------------------

    @Test
    fun eachLaneCaptionReadsItsTitleAndLatestScoredValue() {
        val model = model(twelve, 21)
        val captions = model.spec().lanes.filter { it.id != ExposurePhysiologyModel.EXPOSURE_ID }.associate { it.id to it.caption }
        assertEquals(
            mapOf(
                TrendLane.HRV.name to "HRV · 47 ms",
                TrendLane.RESTING_HR.name to "RHR · 59 bpm",
                TrendLane.SLEEP.name to "Sleep · 7h 9m",
                TrendLane.RECOVERY.name to "Recovery · 81%",
                TrendMetric.STRAIN.name to "Strain · 14.0/21",
                TrendLane.SPO2.name to "SpO₂ · 96%",
            ),
            captions,
        )
        model.activeLanes.forEach { lane ->
            assertEquals(lane.title, model.lane(lane).label)
            assertEquals("${lane.title} · ${lane.headerValue}", model.lane(lane).caption)
        }
    }

    @Test
    fun theCalloutReadsTheTitleAloneSoTheValueIsNeverPrintedTwice() {
        val model = model(twelve, 21)
        val spec = model.spec()
        val reading = compositeReading(spec, model.ms(model.count - 1))
        assertTrue(reading, reading.contains("HRV ") && reading.contains("ms"))
        assertTrue(reading, reading.contains("Sleep ") && reading.contains("min"))
        model.activeLanes.forEach {
            val l = model.lane(it)
            assertTrue("${it.key} preserves 7d rolling trend alongside raw daily samples", l.series.single().smoothSamples != null)
            assertFalse(reading, reading.contains(it.caption))
        }
    }

    @Test
    fun theHeaderValueIsTheLatestScoredDayAndADashWithoutOne() {
        val lane = PhysioSeries(TrendLane.HRV.name, "HRV", "ms", com.noop.ui.designsystem.Signal.Neutral, listOf(51.0, 48.0, null, null))
        assertEquals("48 ms", lane.headerValue)
        assertEquals("HRV · 48 ms", lane.caption)
        val empty = lane.copy(values = listOf(null, null, Double.NaN))
        assertEquals("—", empty.headerValue)
    }

    @Test
    fun aLaneWithNoScoredDayCollapsesAndTheNoteCarriesTheDash() {
        for (days in ExposurePhysiologyModel.windows) {
            val model = model(sparse, days)
            assertFalse(model.spec().lanes.any { it.id == TrendLane.SPO2.name })
            assertEquals("SpO₂ — not recorded in this $days-day window", model.collapseNote)
        }
        assertEquals(null, model(twelve, 21).collapseNote)
    }

    @Test
    fun theNoteShowsWhereTheIphoneShowsIt() {
        // A trend lane with no scored day is there and collapses into the note, as iOS reads its snapshot (all NaN).
        val strain = PhysioSeries(TrendMetric.STRAIN.name, "Strain", "/21", com.noop.ui.designsystem.Signal.Strain, List(3) { null })
        assertEquals("—", strain.headerValue)
        // A snapshot with no strain series has no strain lane, so the note never names it.
        val s = golden(twelve)
        val history = TrendsHistory.fromGolden(s)
        val noStrain = s.trends.copy(series = s.trends.series.filter { it.metric != TrendMetric.STRAIN })
        val model = ExposurePhysiologyModel.fromGolden(noStrain, 21, history.compounds, history.calibration.isCalibrated)
        assertFalse(model.physiology.any { it.key == TrendMetric.STRAIN.name })
        assertEquals(null, model.collapseNote)
        // A snapshot whose lane exists with no scored day: HRV all NaN collapses and is named with its dash.
        val nan = com.noop.data.GoldenSnapshotContract.samples(s.trends.series.first { it.metric == TrendMetric.HRV && it.days == 21 }.values)
        val blankHrv = s.trends.copy(series = s.trends.series.map {
            if (it.metric == TrendMetric.HRV && it.days == 21) it.copy(values = com.noop.core.Float32Base64.encode(FloatArray(nan.size) { Float.NaN })) else it
        })
        val blank = ExposurePhysiologyModel.fromGolden(blankHrv, 21, history.compounds, history.calibration.isCalibrated)
        assertEquals("HRV — not recorded in this 21-day window", blank.collapseNote)
    }
}
