package com.noop.ui.goose


import com.noop.ui.recovery.VitalRangeMath
import com.noop.ui.trends.GooseMetricKey
import com.noop.analytics.Baselines
import com.noop.analytics.VitalBands
import com.noop.ui.Vital
import com.noop.ui.VitalDirection
import com.noop.ui.VitalMetricKind
import com.noop.ui.classifyVitalDirection
import com.noop.ui.trends.formatTrendsWindowCaption
import com.noop.ui.trends.resolveHealthMonitorVitalDisplay
import com.noop.vitals.Spo2HonestyGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Pure JVM tests for S3 Neon UI Deepening (Trends Explorer, Interactive Charts & Health Monitor):
 * - Personal-range bullet track geometry (personal mean ± 2σ vs population warmup, bimodal skin temp).
 * - Alignment between HealthVitalsLogic / VitalBands population ranges and GooseVitalRangeMath (RHR 42 bpm).
 * - Strict 5-state SpO2 honesty guard across bullet, displayed value text, delta, AND accessibility text.
 * - 900d/1Y bucket whisker + IQR + median envelope computation (linear multi-bucket + null median when < 2 samples).
 * - Active inspection column wash bounds & Trends explorer window caption formatting.
 */
class GooseTrendsHealthPolishTest {

    @Test
    fun bulletTrackComputesPersonalBandAndPopulationFallbackHonestly() {
        val start = LocalDate.of(2026, 4, 1)

        // Warmup (< 14 prior nights): falls back to canonical HealthVitalsLogic population band (40..60 bpm)
        val warmHistory = (0 until 8).map { i -> start.plusDays(i.toLong()) to (54.0 + (i % 3)) }
        val warmBullet = VitalRangeMath.evaluateBulletForDay(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = warmHistory,
            targetDay = start.plusDays(8),
            actualValue = 56.0,
            allowPlotValue = true,
        )
        assertNotNull(warmBullet)
        assertFalse(warmBullet!!.isPersonalBand)
        assertEquals(40.0, warmBullet.lowerEdge, 1e-6)
        assertEquals(60.0, warmBullet.upperEdge, 1e-6)
        assertTrue(warmBullet.bandStartFraction < warmBullet.centerFraction)
        assertTrue(warmBullet.centerFraction < warmBullet.bandEndFraction)
        assertNotNull(warmBullet.valueFraction)
        assertFalse(warmBullet.isOutOfRange)

        // Trusted (>= 14 prior nights): personal mean ± 2σ band and out-of-range dot placement
        val trustedHistory = (0 until 20).map { i -> start.plusDays(i.toLong()) to (52.0 + (i % 3)) }
        val outlierBullet = VitalRangeMath.evaluateBulletForDay(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = trustedHistory,
            targetDay = start.plusDays(20),
            actualValue = 70.0,
            allowPlotValue = true,
        )
        assertNotNull(outlierBullet)
        assertTrue(outlierBullet!!.isPersonalBand)
        assertTrue(outlierBullet.isOutOfRange)
        assertTrue(
            "Out-of-range high reading must sit right of bandEndFraction",
            outlierBullet.valueFraction!! > outlierBullet.bandEndFraction,
        )

        // Missing value keeps band geometry intact but strictly omits dot
        val missingBullet = VitalRangeMath.evaluateBulletForDay(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = trustedHistory,
            targetDay = start.plusDays(20),
            actualValue = null,
            allowPlotValue = false,
        )
        assertNotNull(missingBullet)
        assertNull(missingBullet!!.valueFraction)
    }

    @Test
    fun rhr42BpmDuringWarmupMatchesHealthVitalsLogicPopulationRangeWithoutContradiction() {
        val day = LocalDate.of(2026, 11, 24)
        val priorHistory = (1..6).map { back -> day.minusDays(back.toLong()) to 48.0 }
        val rhr42 = 42.0

        val direction = classifyVitalDirection(
            kind = VitalMetricKind.RHR,
            value = rhr42,
            history = priorHistory.map { it.second },
            populationRange = 40.0..60.0,
            cfg = Baselines.restingHRCfg,
        )
        val bullet = VitalRangeMath.evaluateBulletForDay(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = priorHistory,
            targetDay = day,
            actualValue = rhr42,
            allowPlotValue = true,
        )
        assertEquals(VitalDirection.IN_RANGE, direction)
        assertNotNull(bullet)
        assertFalse("RHR 42 bpm must be inside canonical 40..60 bpm warmup band", bullet!!.isOutOfRange)
        assertEquals(40.0, bullet.lowerEdge, 1e-6)
        assertEquals(60.0, bullet.upperEdge, 1e-6)
        assertTrue(
            "RHR 42 bpm dot must sit inside drawn pill band [bandStartFraction..bandEndFraction]",
            bullet.valueFraction!! in bullet.bandStartFraction..bullet.bandEndFraction,
        )
    }

    @Test
    fun spo2HonestyGuardMasksBulletValueDeltaAndAccessibilityAcrossAllFiveStates() {
        val day = LocalDate.of(2026, 11, 24)

        fun makeSpo2Vital(
            value: Double?,
            isEstimate: Boolean,
            direction: VitalDirection,
            deltaText: String? = "(+1)",
        ) = Vital(
            key = "spo2",
            label = "Blood O2",
            unit = "%",
            value = value,
            format = { String.format(java.util.Locale.US, "%.0f", it) },
            deltaText = deltaText,
            readingDay = day.toString(),
            rangeCaption = "within 95 -- 100 %",
            missingCaption = "No overnight SpO2",
            banding = VitalBands.Result(
                if (direction == VitalDirection.NO_DATA) VitalBands.Band.NO_DATA else VitalBands.Band.IN_RANGE,
                VitalBands.Basis.POPULATION,
                0,
            ),
            metricColor = GooseDarkTokens.signalRecoveryHigh,
            isEstimate = isEstimate,
            direction = direction,
        )

        // 1 & 2: Calibrated strap firmware and imported WHOOP CSV are allowed in bullet + text + a11y
        val allowedCases = listOf(
            Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED to "Calibrated overnight SpO2",
            Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY to "WHOOP CSV import",
        )
        for ((state, caption) in allowedCases) {
            val v = makeSpo2Vital(value = 98.0, isEstimate = false, direction = VitalDirection.IN_RANGE)
            val allow = VitalRangeMath.allowSpo2Plot(v.isEstimate, v.direction == VitalDirection.NO_DATA, state)
            assertTrue("Expected $state to allow plotting", allow)
            val bullet = VitalRangeMath.evaluateBulletForDay(
                metric = GooseMetricKey.SpO2,
                allSortedHistory = emptyList(),
                targetDay = day,
                actualValue = v.value,
                allowPlotValue = allow,
            )
            assertNotNull(bullet?.valueFraction)
            val b = bullet!!
            assertTrue(b.valueFraction!! in b.bandStartFraction..b.bandEndFraction)

            val display = resolveHealthMonitorVitalDisplay(v, captionOverride = caption, spo2State = state)
            assertEquals("98%", display.valueText)
            assertEquals("+1%", display.formattedDelta)
            assertTrue(display.accessibilityDescription.contains("98%"))
            assertEquals("In range", display.statusLabel)
        }

        // 3, 4, 5: TOGGLE_OFF, ZERO_VALID, ABSENT MUST mask bullet, valueText, delta, AND a11y even if numeric value leaked in Vital
        val suppressedCases = listOf(
            Spo2HonestyGuard.Spo2NightState.TOGGLE_OFF to "SpO2 disabled on strap",
            Spo2HonestyGuard.Spo2NightState.ZERO_VALID to "Low overnight signal",
            Spo2HonestyGuard.Spo2NightState.ABSENT to "No overnight SpO2",
        )
        for ((state, caption) in suppressedCases) {
            val leakyVital = makeSpo2Vital(value = 97.0, isEstimate = false, direction = VitalDirection.IN_RANGE)
            val allow = VitalRangeMath.allowSpo2Plot(leakyVital.isEstimate, leakyVital.direction == VitalDirection.NO_DATA, state)
            assertFalse("SpO2 state $state must never permit plotting", allow)
            val bullet = VitalRangeMath.evaluateBulletForDay(
                metric = GooseMetricKey.SpO2,
                allSortedHistory = emptyList(),
                targetDay = day,
                actualValue = leakyVital.value,
                allowPlotValue = allow,
            )
            assertNotNull(bullet)
            assertNull("SpO2 state $state must emit null valueFraction", bullet!!.valueFraction)

            val display = resolveHealthMonitorVitalDisplay(leakyVital, captionOverride = caption, spo2State = state)
            assertEquals("—", display.valueText)
            assertNull(display.formattedDelta)
            assertEquals(caption, display.captionLine)
            assertFalse("a11y must never leak uncalibrated % for $state", display.accessibilityDescription.contains("97"))
            assertFalse("a11y must never leak % symbol for $state", display.accessibilityDescription.contains("%"))
            assertEquals(if (state == Spo2HonestyGuard.Spo2NightState.TOGGLE_OFF) "Off" else "No data", display.statusLabel)
        }

        // Unverified candidate estimate (spo2Toggle ON, isEstimate = true) MUST NEVER leak % into bullet, valueText, delta, or a11y
        val estimateVital = makeSpo2Vital(value = 96.0, isEstimate = true, direction = VitalDirection.NO_DATA)
        for (state in Spo2HonestyGuard.Spo2NightState.entries) {
            val allow = VitalRangeMath.allowSpo2Plot(estimateVital.isEstimate, estimateVital.direction == VitalDirection.NO_DATA, state)
            assertFalse("Candidate estimate must never plot in state $state", allow)
            val bullet = VitalRangeMath.evaluateBulletForDay(
                metric = GooseMetricKey.SpO2,
                allSortedHistory = emptyList(),
                targetDay = day,
                actualValue = estimateVital.value,
                allowPlotValue = allow,
            )
            assertNull("Uncalibrated candidate SpO2 must NEVER plot a dot", bullet!!.valueFraction)

            val display = resolveHealthMonitorVitalDisplay(estimateVital, captionOverride = "Low overnight signal", spo2State = state)
            assertEquals("—", display.valueText)
            assertNull(display.formattedDelta)
            assertFalse("Candidate estimate value 96 must NEVER appear in a11y", display.accessibilityDescription.contains("96"))
            assertFalse("Candidate estimate % must NEVER appear in a11y", display.accessibilityDescription.contains("%"))
        }
    }

    @Test
    fun skinTempBulletHandlesAbsoluteAndDeviationScalesAlignedWithHealthVitalsLogic() {
        val day = LocalDate.of(2026, 11, 24)
        val absBullet = VitalRangeMath.evaluateBulletForDay(
            metric = GooseMetricKey.SkinTemp,
            allSortedHistory = emptyList(),
            targetDay = day,
            actualValue = 34.1,
            allowPlotValue = true,
        )
        assertNotNull(absBullet)
        assertEquals(33.0, absBullet!!.lowerEdge, 1e-6)
        assertEquals(36.0, absBullet.upperEdge, 1e-6)
        assertNotNull(absBullet.valueFraction)
        assertFalse(absBullet.isOutOfRange)

        val devBullet = VitalRangeMath.evaluateBulletForDay(
            metric = GooseMetricKey.SkinTemp,
            allSortedHistory = emptyList(),
            targetDay = day,
            actualValue = 0.2,
            allowPlotValue = true,
        )
        assertNotNull(devBullet)
        assertEquals(-0.6, devBullet!!.lowerEdge, 1e-6)
        assertEquals(0.6, devBullet.upperEdge, 1e-6)
        assertNotNull(devBullet.valueFraction)
        assertFalse(devBullet.isOutOfRange)
    }

    @Test
    fun bucketWhiskerEnvelopeComputesRealIqrAndLeavesMedianNullWithoutDailySamples() {
        val start = LocalDate.of(2026, 10, 1)
        val end = LocalDate.of(2026, 10, 7)
        val window = DayWindow(start, end.plusDays(1))
        val values = listOf(40.0, 50.0, 60.0, 70.0, 80.0, 90.0, 100.0)
        val daily = PreparedDailySeries.prepare(
            window = window,
            records = values.mapIndexed { i, v -> DailyCell(start.plusDays(i.toLong()), ValueState.Measured(v)) },
            domainPolicy = DomainPolicy(minPadding = 2.0),
        )
        val bucketPt = ChartPoint(
            xKey = "Oct 1",
            xFraction = 0.5,
            day = start,
            endDay = end,
            value = 70.0,
            min = 40.0,
            max = 100.0,
            observedDays = 7,
            expectedDays = 7,
        )
        val env = computeBucketWhiskerEnvelope(bucketPt, daily)
        assertNotNull(env)
        assertEquals(40.0, env!!.min, 1e-6)
        assertEquals(55.0, env.q1!!, 1e-6)
        assertEquals(70.0, env.median!!, 1e-6)
        assertEquals(85.0, env.q3!!, 1e-6)
        assertEquals(100.0, env.max, 1e-6)
        assertEquals(7, env.sampleCount)

        // Single-pass batch computation matches single-bucket computation across multiple buckets
        val batch = computeAllBucketWhiskerEnvelopes(listOf(bucketPt), daily, isBucketedAggregate = true)
        assertEquals(1, batch.size)
        assertEquals(env, batch.single())

        // Sparse 3-day bucket omits Q1/Q3 rather than fabricating quartiles, while keeping true median/min/max
        val sparseDaily = PreparedDailySeries.prepare(
            window = window,
            records = listOf(
                DailyCell(start, ValueState.Measured(50.0)),
                DailyCell(start.plusDays(2), ValueState.Measured(62.0)),
                DailyCell(start.plusDays(5), ValueState.Measured(90.0)),
            ),
            domainPolicy = DomainPolicy(minPadding = 2.0),
        )
        val sparseEnv = computeBucketWhiskerEnvelope(bucketPt.copy(min = 50.0, max = 90.0, observedDays = 3), sparseDaily)
        assertNotNull(sparseEnv)
        assertNull(sparseEnv!!.q1)
        assertNull(sparseEnv.q3)
        assertEquals(62.0, sparseEnv.median!!, 1e-6)
        assertEquals(50.0, sparseEnv.min, 1e-6)
        assertEquals(90.0, sparseEnv.max, 1e-6)

        // L1: When canonicalDaily is absent OR has < 2 samples in bucket, median MUST be null (never fabricated from mean!)
        val noDailyEnv = computeBucketWhiskerEnvelope(bucketPt, canonicalDaily = null)
        assertNotNull(noDailyEnv)
        assertNull("Median must be null when canonicalDaily is absent", noDailyEnv!!.median)
        assertNull(noDailyEnv.q1)
        assertNull(noDailyEnv.q3)
        assertEquals(40.0, noDailyEnv.min, 1e-6)
        assertEquals(100.0, noDailyEnv.max, 1e-6)

        val singleSampleDaily = PreparedDailySeries.prepare(
            window = window,
            records = listOf(DailyCell(start, ValueState.Measured(65.0))),
            domainPolicy = DomainPolicy(minPadding = 2.0),
        )
        val oneSampleEnv = computeBucketWhiskerEnvelope(bucketPt, canonicalDaily = singleSampleDaily)
        assertNotNull(oneSampleEnv)
        assertNull("Median must be null when < 2 daily samples are available", oneSampleEnv!!.median)
        assertNull(oneSampleEnv.q1)
        assertNull(oneSampleEnv.q3)
    }

    @Test
    fun activeSlotBoundsClampWithinPlotAndTrendsWindowCaptionFormatsZoomAnd900d() {
        val anchor = LocalDate.of(2026, 11, 24)
        val w900 = DayWindow(anchor.minusDays(899), anchor.plusDays(1))
        assertEquals("900D WINDOW", formatTrendsWindowCaption(GooseChartRange.ALL, anchor, w900, isZoomed = false))

        val w7 = DayWindow(LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 25))
        assertEquals("NOV 18 – NOV 24", formatTrendsWindowCaption(GooseChartRange.D7, anchor, w7, isZoomed = true))
        assertNull(formatTrendsWindowCaption(GooseChartRange.D7, anchor, w7, isZoomed = false))

        val crossYear = DayWindow(LocalDate.of(2025, 11, 25), LocalDate.of(2026, 11, 25))
        assertEquals("NOV '25 – NOV '26", formatTrendsWindowCaption(GooseChartRange.Y1, anchor, crossYear, isZoomed = true))

        val pt = ChartPoint(
            xKey = "Nov 18",
            xFraction = 0.01,
            day = LocalDate.of(2026, 11, 18),
            value = 72.0,
            startFraction = 0.0,
            endFraction = 0.01,
        )
        val dummySeries = GooseChartSeries(
            datasetKey = DatasetKey("core", "charge", "7d", "UTC", 1L),
            kicker = "CHARGE",
            title = "Recovery",
            unit = "%",
            markStyle = ChartMarkStyle.BAR,
            colorRole = GooseChartColorRole.RECOVERY,
            points = listOf(pt),
        )
        val bounds = computeActiveSlotBoundsPx(pt, null, dummySeries, plotW = 300f, minWidthPx = 18f)
        assertNotNull(bounds)
        assertEquals(0f, bounds!!.first, 1e-3f)
        assertEquals(18f, bounds.second, 1e-3f)
    }
}
