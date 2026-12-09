package com.noop.ui.goose


import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.GooseDrilldownRouter
import com.noop.ui.GooseRoute
import com.noop.ui.decodeRoute
import com.noop.ui.encodeRoute
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.biohack.*

import com.noop.biohack.DemoPkScenario
import com.noop.biohack.PkDayContextTag
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkStepMarker
import com.noop.biohack.PkStepMarkerKind
import com.noop.biohack.pk.DoseUnit
import com.noop.data.WorkoutRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Unit tests for RC-H10 Lane 3B bidirectional PK surface wiring:
 * - `GooseRoute.DoseDetail` & `GooseRoute.BodyLoadPk` encode/decode round-trip
 * - `GooseDrilldownRoute.RecoveryDetail` anchorEpochDay round-trip
 * - `GooseChartPrimitives` `computeChartMarkerPillLayouts` non-overlapping layout & bounds safety
 * - `mapPkStepMarkersToChartMarkers`, `interleaveTodayActivities`, Weeks-timescale eligibility,
 *   Health Monitor subtitle, scrub HUD enrichment, and demo scenario code parsing.
 */
class GoosePkSurfaceWiringTest {

    @Test
    fun doseDetailRouteEncodeDecodeRoundTripAndValidation() {
        val day = LocalDate.of(2026, 12, 1).toEpochDay()
        val cases = listOf(
            GooseRoute.DoseDetail(doseId = "demo_h10_caff_pm_0", epochDay = day),
            GooseRoute.DoseDetail(doseId = "food:demo_h10_food_espresso_am:caffeine", epochDay = day),
            GooseRoute.DoseDetail(doseId = "sched:demo_h10_sched_tirzepatide:slot_5", epochDay = day - 14L),
        )
        for (route in cases) {
            val encoded = encodeRoute(route)
            assertNotNull(encoded)
            assertEquals("dose_detail|${route.doseId}|${route.epochDay}", encoded)
            assertEquals(route, decodeRoute(encoded!!, emptyList()))
        }

        // Fallback unit-separator decoding also succeeds
        assertEquals(
            GooseRoute.DoseDetail("dose-1", day),
            decodeRoute("dose_detail\u001Fdose-1\u001F$day", emptyList()),
        )

        // Malformed inputs safely return null
        assertNull(decodeRoute("dose_detail||$day", emptyList()))
        assertNull(decodeRoute("dose_detail|dose-1|not_a_long", emptyList()))
        assertNull(decodeRoute("dose_detail|missing_day", emptyList()))

        // Extended BodyLoadPk preserves epochDay & compoundId cleanly
        val pkOverlay = GooseRoute.BodyLoadPk(
            initialTab = GoosePkTab.MG_OVERLAY_30_90,
            initialEpochDay = day - 1L,
            initialCompoundId = "tirzepatide_sc",
        )
        assertEquals(pkOverlay, decodeRoute(encodeRoute(pkOverlay)!!, emptyList()))

        // RecoveryDetail optional anchorEpochDay round-trip preserves backward compatibility
        val recDefault = GooseDrilldownRoute.RecoveryDetail(GooseChartRange.D30)
        val recAnchored = GooseDrilldownRoute.RecoveryDetail(GooseChartRange.D14, anchorEpochDay = day)
        assertEquals(recDefault, GooseDrilldownRouter.deserializeRoute(GooseDrilldownRouter.serializeRoute(recDefault)))
        assertEquals(recAnchored, GooseDrilldownRouter.deserializeRoute(GooseDrilldownRouter.serializeRoute(recAnchored)))
    }

    @Test
    fun chartMarkerPillLayoutClampsSafelyAndSuppressesCollisionsWhileKeepingHairlines() {
        val markers = listOf(
            ChartMarker(fraction = 0.0, instantS = 100L, label = "Start"),
            ChartMarker(fraction = 0.50, instantS = 200L, label = "2.5→5mg", isWarning = true),
            ChartMarker(fraction = 0.52, instantS = 210L, label = "5→7.5mg", isWarning = true),
            ChartMarker(fraction = 1.0, instantS = 300L, label = "10 mg"),
            ChartMarker(fraction = Double.NaN, instantS = 400L, label = "Bad"),
            ChartMarker(fraction = 0.75, instantS = 250L, label = ""),
        )
        val widths = listOf(42f, 56f, 56f, 44f, 30f, 0f)
        val layouts = computeChartMarkerPillLayouts(
            markers = markers,
            plotW = 300f,
            pillWidths = widths,
            minGapPx = 4f,
        )

        // NaN marker skipped; remaining 5 hairlines all present in X order
        assertEquals(5, layouts.size)
        assertTrue(layouts.all { it.hairlineX in 0f..300f })

        // Edge pills clamped strictly within [0f, plotW - pillWidth]
        val startLay = layouts.first { it.markerIndex == 0 }
        assertTrue(startLay.showPill)
        assertEquals(0f, startLay.pillLeft, 0.01f)

        val endLay = layouts.first { it.markerIndex == 3 }
        assertTrue(endLay.showPill)
        assertEquals(300f - 44f, endLay.pillLeft, 0.01f)

        // Closely spaced markers (0.50 vs 0.52 -> 6px apart < 56px pill): first pill shows, second suppressed, BOTH hairlines kept
        val m1 = layouts.first { it.markerIndex == 1 }
        val m2 = layouts.first { it.markerIndex == 2 }
        assertTrue(m1.showPill)
        assertFalse(m2.showPill)
        assertEquals(150f, m1.hairlineX, 0.1f)
        assertEquals(156f, m2.hairlineX, 0.1f)

        // Blank label suppresses pill while keeping hairline
        val blankLay = layouts.first { it.markerIndex == 5 }
        assertFalse(blankLay.showPill)
        assertEquals(225f, blankLay.hairlineX, 0.1f)

        // Zero or negative width returns empty safely
        assertTrue(computeChartMarkerPillLayouts(markers, plotW = 0f, pillWidths = widths, minGapPx = 4f).isEmpty())
        assertTrue(computeChartMarkerPillLayouts(markers, plotW = -10f, pillWidths = widths, minGapPx = 4f).isEmpty())
    }

    @Test
    fun mapPkStepMarkersAlignsWithDailyPointsAndSkipsOutOfWindowMarkers() {
        val start = LocalDate.of(2026, 11, 2)
        val points = (0 until 30).map { i ->
            val d = start.plusDays(i.toLong())
            ChartPoint(
                xKey = d.toString(),
                xFraction = (i + 0.5) / 30.0,
                day = d,
                endDay = d,
                value = 54.0,
                quality = PointQuality.SCORED,
            )
        }
        val stepDay = start.plusDays(15)
        val markers = listOf(
            PkStepMarker(
                dayIso = stepDay.toString(),
                epochSec = stepDay.atStartOfDay(ZoneOffset.UTC).toEpochSecond(),
                compoundId = "tirzepatide_sc",
                compoundName = "Tirzepatide",
                shortLabel = "2.5→5mg",
                detailLabel = "Tirzepatide 2.5 → 5.0 mg",
                kind = PkStepMarkerKind.DOSE_STEP_UP,
                isWarning = true,
                previousDoseAmount = 2.5,
                newDoseAmount = 5.0,
                doseUnit = DoseUnit.MG,
            ),
            PkStepMarker(
                dayIso = start.minusDays(5).toString(),
                epochSec = start.minusDays(5).atStartOfDay(ZoneOffset.UTC).toEpochSecond(),
                compoundId = "tirzepatide_sc",
                compoundName = "Tirzepatide",
                shortLabel = "Start",
                detailLabel = "Out of window",
                kind = PkStepMarkerKind.PROTOCOL_START,
                isWarning = false,
                newDoseAmount = 2.5,
                doseUnit = DoseUnit.MG,
            ),
        )
        val mapped = mapPkStepMarkersToChartMarkers(markers, points)
        assertEquals(1, mapped.size)
        assertEquals("2.5→5mg", mapped[0].label)
        assertTrue(mapped[0].isWarning)
        assertEquals(points[15].xFraction, mapped[0].fraction, 0.0001)
    }

    @Test
    fun weeksTimescaleEligibilityAndInterleavingAndDemoParserAreStrict() {
        // Eligible only on 14D/30D/90D for RHR/HRV/Charge/Sleep/Deep/REM/Resp
        assertTrue(isMetricPkMarkerEligible(GooseMetricKey.RestingHr, GooseChartRange.D30))
        assertTrue(isMetricPkMarkerEligible(GooseMetricKey.Hrv, GooseChartRange.D90))
        assertTrue(isMetricPkMarkerEligible(GooseMetricKey.DeepMinutes, GooseChartRange.D14))
        assertTrue(isMetricPkMarkerEligible(GooseMetricKey.RespRate, GooseChartRange.D30))
        assertFalse(isMetricPkMarkerEligible(GooseMetricKey.RestingHr, GooseChartRange.D7))
        assertFalse(isMetricPkMarkerEligible(GooseMetricKey.RestingHr, GooseChartRange.Y1))
        assertFalse(isMetricPkMarkerEligible(GooseMetricKey.RestingHr, GooseChartRange.ALL))
        assertFalse(isMetricPkMarkerEligible(GooseMetricKey.Strain, GooseChartRange.D30))

        // Interleaving sorts descending chronologically
        val w1 = WorkoutRow(deviceId = "d1", startTs = 1_000L, endTs = 2_000L, sport = "Running", source = "whoop")
        val d1 = GoosePkActivityRowModel(
            doseId = "dose1",
            compoundId = "caffeine",
            takenAtEpochSec = 1_500L,
            title = "Caffeine · 110 mg",
            subtitle = "16:15 · Logged",
            anchoredTrailingValue = "42–88 mg at bed",
        )
        val merged = interleaveTodayActivities(listOf(w1), listOf(d1))
        assertEquals(2, merged.size)
        assertTrue(merged[0] is TodayChronologicalActivity.Dose)
        assertTrue(merged[1] is TodayChronologicalActivity.Workout)

        // Health Monitor subtitle & HUD enrichment
        val snap = PkMultiWeekStepMarkersSnapshot(
            windowStartDayIso = "2026-11-02",
            windowEndDayIso = "2026-12-01",
            windowDays = 30,
            markers = listOf(
                PkStepMarker(
                    dayIso = "2026-11-17",
                    epochSec = 1_794_873_600L,
                    compoundId = "tirzepatide_sc",
                    compoundName = "Tirzepatide",
                    shortLabel = "2.5→5mg",
                    detailLabel = "Tirzepatide 2.5 → 5.0 mg",
                    kind = PkStepMarkerKind.DOSE_STEP_UP,
                    isWarning = true,
                    previousDoseAmount = 2.5,
                    newDoseAmount = 5.0,
                    doseUnit = DoseUnit.MG,
                ),
            ),
            dayContextTagsByIso = mapOf("2026-11-18" to setOf(PkDayContextTag.ALCOHOL)),
            activeRegimenSummaryByDayIso = mapOf("2026-11-18" to "Tirzepatide 5 mg"),
            hasMultiWeekRegimen = true,
        )
        val sub = formatHealthMonitorPkSubtitle(snap)
        assertTrue(sub.contains("Tirzepatide 5 mg"))
        assertTrue(sub.contains("2.5→5mg"))

        val enriched = enrichMetricReadoutWithPkContext(
            base = ScrubReadout(primaryLabel = "WED 18 NOV", contextLabel = "30D", valueText = "57 bpm"),
            dayIso = "2026-11-18",
            pkSnapshot = snap,
        )
        assertTrue(enriched.contextLabel.contains("Tirzepatide 5 mg"))
        assertTrue(enriched.contextLabel.contains("Alcohol"))

        // Demo scenario code parser
        assertEquals(DemoPkScenario.CAFFEINE_DEEP_SLEEP, parseDemoPkScenarioCode("A"))
        assertEquals(DemoPkScenario.ALCOHOL_LATE_DINNER, parseDemoPkScenarioCode("b"))
        assertEquals(DemoPkScenario.TIRZEPATIDE_TITRATION, parseDemoPkScenarioCode("C"))
        assertEquals(DemoPkScenario.NULL_L_THEANINE, parseDemoPkScenarioCode("D"))
        assertEquals(DemoPkScenario.ALL, parseDemoPkScenarioCode("ALL"))
        assertNull(parseDemoPkScenarioCode("unknown"))
        assertNull(parseDemoPkScenarioCode(null))
    }
}
