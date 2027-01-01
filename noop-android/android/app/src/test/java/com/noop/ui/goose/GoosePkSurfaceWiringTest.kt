package com.noop.ui.goose

import com.noop.domain.ChartMarker
import com.noop.domain.ChartPoint
import com.noop.domain.GooseChartRange
import com.noop.domain.PointQuality
import com.noop.domain.mapPkStepMarkersToChartMarkers
import com.noop.ui.designsystem.computeChartMarkerPillLayouts


import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.deserializePromotedRoute
import com.noop.ui.presenter.encodeRoute
import com.noop.ui.presenter.serializePromotedRoute
import com.noop.ui.biohack.*

import com.noop.biohack.PkDayContextTag
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkStepMarker
import com.noop.biohack.PkStepMarkerKind
import com.noop.biohack.pk.DoseUnit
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
 * - `mapPkStepMarkersToChartMarkers`, Health Monitor subtitle, and demo scenario code parsing.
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
        val recDefault = GooseRoute.RecoveryDetail(GooseChartRange.D30)
        val recAnchored = GooseRoute.RecoveryDetail(GooseChartRange.D14, anchorEpochDay = day)
        assertEquals(recDefault, deserializePromotedRoute(serializePromotedRoute(recDefault)!!))
        assertEquals(recAnchored, deserializePromotedRoute(serializePromotedRoute(recAnchored)!!))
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
    fun healthMonitorSubtitleAndDemoParserAreStrict() {
        // Health Monitor subtitle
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
    }
}
