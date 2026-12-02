package com.noop.analytics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins `SleepAccuracyStatement` (rendered on `NoopLimitationsScreen`) directly against
 * `tools/calibration/sleep_baseline.json` so the screen can never overclaim PSG or MG accuracy.
 */
class SleepAccuracyStatementTest {
    private fun findBaselineFile(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        repeat(6) {
            val cand = File(dir, "tools/calibration/sleep_baseline.json")
            if (cand.isFile) return cand
            dir = dir?.parentFile
        }
        error("Could not locate tools/calibration/sleep_baseline.json from ${System.getProperty("user.dir")}")
    }

    @Test
    fun statementMatchesCommittedBaselineAndNeverFabricatesPsg() {
        val baseline = JSONObject(findBaselineFile().readText())
        assertEquals(SleepAccuracyStatement.ENGINE, baseline.getInt("engine"))
        assertEquals(SleepAccuracyStatement.SHIPPED_METHOD, baseline.getString("shipped_method"))

        val synth = baseline.getJSONObject("synthetic")
        assertEquals(SleepAccuracyStatement.SYNTHETIC_NIGHTS, synth.getInt("nights"))
        assertEquals(synth.getDouble("kappa4"), SleepAccuracyStatement.SYNTHETIC_KAPPA4, 1e-4)
        val recall = synth.getJSONObject("recall")
        assertEquals(recall.getDouble("deep"), SleepAccuracyStatement.SYNTHETIC_DEEP_RECALL, 1e-4)

        val psg = baseline.getJSONObject("psg")
        val psgMeasured = psg.getBoolean("measured")
        assertEquals(psgMeasured, SleepAccuracyStatement.PSG_MEASURED)

        val lines = SleepAccuracyStatement.lines().associate { it.label to it.value }
        assertTrue(lines.containsKey("SYNTHETIC CORPUS"))
        assertTrue(lines["SYNTHETIC CORPUS"]!!.contains("GATED"))
        if (!psgMeasured) {
            assertEquals("NOT MEASURED", lines["PSG REFERENCE"])
            assertEquals("NOT MEASURED", lines["WHOOP MG VS PSG"])
            assertFalse(lines["PSG REFERENCE"]!!.contains("κ"))
        }
        assertTrue(SleepAccuracyStatement.DISCLOSURE_LINE.contains("MG accuracy not measured against PSG"))
    }
}
