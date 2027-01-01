package com.noop.ui.biohack

import com.noop.biohack.BiomarkerCoreBridge
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerVault
import com.noop.ui.spokenMarkerLimit
import com.noop.ui.trends.TrendsBloodwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BloodMarkerLimitTest {
    private fun panels(vararg results: String): List<BiomarkerPanel> {
        val dates = listOf("2026-09-10", "2026-10-15", "2026-11-19", "2026-12-17")
        val rows = dates.zip(results.toList()).joinToString("\n") { (date, result) ->
            "$date,hs-CRP,$result,mg/L,Lab"
        }
        return BiomarkerVault.parseCsv("date,marker,value,unit,lab\n$rows")
    }

    private fun summary(source: List<BiomarkerPanel>) =
        buildUnitSafeBloodworkSummary(BiomarkerVault.computeLongitudinalDeltas(source), source)

    @Test fun limitsStayTextOnlyInHistoryInspectorAndLabBookMirror() {
        for ((op, words) in listOf("<" to "Less than", "<=" to "Less than or equal to",
            ">" to "Greater than", ">=" to "Greater than or equal to")) {
            val source = panels("1.2", op + "0.5")
            val mirror = BiomarkerCoreBridge.panelsToLabMarkerRows(source)
            val restored = BiomarkerCoreBridge.labMarkerRowsToPanels(mirror)
            assertEquals(op, restored.last().readings.single().qualifier)
            for (draws in listOf(source, restored)) {
                val summary = summary(draws)
                val row = summary.rows.single()
                val latest = markerHistory(summary.rows, draws, emptyList(), "hs_crp")
                    .histories.getValue("hs_crp").first()
                assertEquals(op + "0.5 mg/L", latest.result)
                assertEquals("$words 0.5 mg/L", spokenMarkerLimit(latest.result))
                assertEquals(latest.result, row.latestResult)
                assertNull(latest.delta)
                assertNull(row.delta.latestValue)
                assertNull(row.delta.latestBand)
                assertNull(row.safePreviousValue)
                assertNull(row.verifiedBand)
                assertNull(row.delta.absoluteDelta)
                assertNull(row.delta.percentDelta)
                assertEquals(0, summary.optimalCount)
                assertTrue(TrendsBloodwork.intervals(draws).isEmpty())
            }
        }
    }

    @Test fun mixedHistoryNeverComparesAgainstOrAcrossALimit() {
        val source = panels("1.2", "<0.5", "0.8")
        val summary = summary(source)
        val row = summary.rows.single()
        val history = markerHistory(summary.rows, source, emptyList(), "hs_crp").histories.getValue("hs_crp")
        assertEquals(listOf("0.8 mg/L", "<0.5 mg/L", "1.2 mg/L"), history.map { it.result })
        assertTrue(history.all { it.delta == null })
        assertEquals("Prior <0.5 mg/L", row.deltaLine)
        assertEquals(0.8, requireNotNull(row.delta.latestValue), 0.0)
        assertNull(row.safePreviousValue)
        val interval = TrendsBloodwork.intervals(source).single()
        assertNull(interval.previousValue)
        assertNull(interval.absoluteDelta)
        assertNull(interval.percentDelta)
    }

    @Test fun twoMeasurementsAfterALimitResumeNormalDeltas() {
        val source = panels("1.2", "<0.5", "0.8", "1.1")
        val rows = summary(source).rows
        val latest = markerHistory(rows, source, emptyList(), "hs_crp").histories.getValue("hs_crp").first()
        assertEquals("1.1 mg/L", latest.result)
        assertEquals("+0.3 mg/L vs 2026-11-19", latest.delta)
        assertEquals(0.8, requireNotNull(rows.single().safePreviousValue), 0.0)
        assertNull(spokenMarkerLimit(latest.result))
    }
}
