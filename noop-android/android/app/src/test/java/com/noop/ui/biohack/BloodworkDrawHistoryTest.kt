package com.noop.ui.biohack

import com.noop.biohack.BiomarkerCoreBridge
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.BiomarkerVault
import com.noop.data.BiomarkerBandV4
import com.noop.data.BiomarkerDrawPointV4Dto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BloodworkDrawHistoryTest {
    private val day = "2026-03-19"
    private val key = "hs_crp"
    private fun panel(id: String, value: Double, date: String = day, unit: String = "mg/L", qualifier: String = "") =
        BiomarkerPanel(id, date, "Fixture", listOf(BiomarkerReading(key, "hs-CRP", value, unit, date, "Fixture", qualifier)))

    private fun frozen(value: Double?, text: String? = null, unit: String = "mg/L") =
        BiomarkerDrawPointV4Dto(key, "hs-CRP", day, value, text, unit, BiomarkerBandV4.STANDARD, null, null, null, null)

    private fun history(panels: List<BiomarkerPanel>, vararg frozen: BiomarkerDrawPointV4Dto) =
        markerHistory(buildUnitSafeBloodworkSummary(BiomarkerVault.computeLongitudinalDeltas(panels), panels).rows,
            panels, frozen.toList(), key).histories.getValue(key)

    @Test fun sameDayPrimaryDrawsRemainSeparateThroughBothMerges() {
        val first = panel("draw-a", 1.3)
        val second = panel("draw-b", 1.8)
        val reports = listOf(first, second)
        val snapshot = BiomarkerCoreBridge.mergeUnifiedPanels(reports, BiomarkerCoreBridge.panelsToLabMarkerRows(reports))
        val draws = history(snapshot.panels, frozen(1.3), frozen(1.8), frozen(1.8))
        assertEquals(listOf("1.3 mg/L", "1.8 mg/L"), draws.map { it.result })
        assertTrue(draws.all { it.day == day && it.delta == null })
    }

    @Test fun matchingResultsOnTwoPanelsSurviveButReplayAndUnidentifiedNumericSnapshotsAddNothing() {
        val draw = panel("draw-a", 1.3)
        val other = panel("draw-b", 1.3)
        assertEquals(1, history(listOf(draw, draw.copy()), frozen(1.3), frozen(1.7)).size)
        assertEquals(2, history(listOf(draw, other), frozen(1.3)).size)
    }

    @Test fun reportedLimitAndAlternateUnitsAreKeptWithoutCountingTheBoundTwice() {
        val draws = history(listOf(panel("a", 0.3, qualifier = "<"), panel("b", 1.7), panel("c", 3.0, unit = "mg/dL")),
            frozen(0.3), frozen(0.3, "<0.3"), frozen(null, "< 0.30"), frozen(1.7), frozen(null, "1.70"),
            frozen(3.0, unit = "mg/dL"), frozen(null, "Pending"))
        assertEquals(listOf("<0.3 mg/L", "1.7 mg/L", "3 mg/dL", "Pending mg/L"), draws.map { it.result })
        assertTrue(draws.all { it.delta == null })
    }

    @Test fun ambiguousPriorDrawDoesNotBecomeAnArbitraryDelta() {
        val old = panel("a", 0.5, "2026-03-18")
        val latest = panel("b", 0.9)
        assertEquals("+0.4 mg/L vs 2026-03-18", history(listOf(old, latest)).first().delta)
        assertNull(history(listOf(old, old.copy(panelId = "other"), latest)).first().delta)
        assertNull(history(listOf(panel("a", 0.5, "2026-03-18", unit = "mg/dL"), latest)).first().delta)
    }
}
