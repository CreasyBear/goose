package com.noop.ui.goose

import com.noop.data.JournalDisclosurePolicy
import com.noop.data.JournalTimelineDays
import com.noop.domain.ChartHapticKind
import com.noop.domain.ChartHit
import com.noop.domain.GooseChartRange
import com.noop.domain.HapticTickPolicy
import com.noop.domain.PlotX
import com.noop.domain.PointQuality
import com.noop.domain.ValueState


import com.noop.ui.presenter.JournalCohortView
import com.noop.ui.recovery.TestVitalBandsOracle
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.trends.GooseTrendsAggregator
import com.noop.ui.biohack.*
import com.noop.prefs.TemperatureUnit
import com.noop.analytics.VitalBands
import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure JVM tests for `GooseMetricCatalog`, `GooseVitalRangeMath`, `HapticTickPolicy`,
 * `GooseTrendsAggregator` extended ranges (`14D`, `90D`, `1Y`), and `JournalImpactEngine.extractObservations`.
 */
class GooseSurfaceChartMathTest {

    @Test fun everydayHistoryKeepsMissingDaysAndActiveBurnOnTheKcalAxis() {
        val day = LocalDate.of(2026, 12, 1)
        val primary = listOf(CoreRead.Point(day.toString(), 2090.0))
        val active = listOf(CoreRead.Point(day.toString(), 420.0))
        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.CaloriesBurned, range = GooseChartRange.D7, anchorDate = day,
            zone = java.time.ZoneOffset.UTC, revision = 1, rawPoints = primary, rawHistory = listOf(day to 2090.0),
            secondaryRawPoints = active)
        val measured = series.points.single { it.value != null }
        assertEquals(2090.0, measured.value!!, 0.0)
        assertEquals(420.0, measured.secondaryValue!!, 0.0)
        assertEquals("Active", series.secondaryLabel)
        assertEquals("kcal", series.secondaryUnit)
        assertTrue(series.points.any { it.value == null })
        assertTrue(series.explicitYDomain!!.low <= 420.0)
        for (metric in listOf(GooseMetricKey.Steps, GooseMetricKey.CaloriesBurned, GooseMetricKey.Weight)) {
            assertEquals(metric, GooseMetricKey.fromWire(metric.wireKey))
        }
    }

    @Test
    fun metricCatalogCoversEveryKeyWithFormatterAndRangeSupport() {
        for (m in GooseMetricKey.entries) {
            assertTrue(m.wireKey.isNotBlank())
            assertTrue(m.title.isNotBlank())
            assertTrue(m.shortLabel.isNotBlank())
            assertNotEqualsBlank(m.formatValue(65.0))
            assertEquals("—", m.formatValue(null))
            assertEquals("—", m.formatValue(Double.NaN))
            assertNotEqualsBlank(m.formatAxisTick(65.0))
            assertTrue(m.supportsRange(GooseChartRange.D7))
            assertTrue(m.supportsRange(GooseChartRange.D30))
        }
        assertFalse(GooseMetricKey.Stress.supportsRange(GooseChartRange.D90))
        assertFalse(GooseMetricKey.Sri.supportsRange(GooseChartRange.Y1))
        assertTrue(GooseMetricKey.Hrv.supportsRange(GooseChartRange.ALL))
        assertEquals(GooseMetricKey.SkinTemp, GooseMetricKey.fromVitalKey("skin"))
        assertEquals(GooseMetricKey.RestingHr, GooseMetricKey.fromVitalKey("rhr"))
    }

    @Test
    fun vitalRangeMathComputesLeakFreePersonalBandAndWarmupUnder14Nights() {
        val start = LocalDate.of(2026, 1, 1)
        // Warm-up: 9 prior nights -> no personal band, warmingUp=true, nights=9
        val warmHistory = (0 until 10).map { i -> start.plusDays(i.toLong()) to (55.0 + (i % 3)) }
        val warmSummary = TestVitalBandsOracle.evaluateSeries(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = warmHistory,
            displayDays = listOf(start.plusDays(9)),
            temp = TemperatureUnit.CELSIUS,
        )
        assertTrue(warmSummary.isWarmingUp)
        assertNull(warmSummary.latestPersonalBand)
        assertEquals(9, warmSummary.warmupNights)

        // Trusted: 20 prior nights around 52 bpm -> personal band trusted; outlier 72 bpm flagged out-of-range
        val trustedHistory = (0 until 20).map { i -> start.plusDays(i.toLong()) to (51.0 + (i % 3)) } +
            listOf(start.plusDays(20) to 72.0)
        val trustedSummary = TestVitalBandsOracle.evaluateSeries(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = trustedHistory,
            displayDays = listOf(start.plusDays(19), start.plusDays(20)),
            temp = TemperatureUnit.CELSIUS,
        )
        assertFalse(trustedSummary.isWarmingUp)
        assertNotNull(trustedSummary.latestPersonalBand)
        val day20Eval = trustedSummary.evaluations.last()
        assertEquals(VitalBands.Basis.PERSONAL, day20Eval.basis)
        assertTrue(day20Eval.isOutOfRange)
        assertTrue(day20Eval.deviationText!!.contains("above range"))
    }

    @Test
    fun hapticTickPolicyThrottlesAndStaysSilentOnGaps() {
        // Silent on gaps
        assertEquals(
            ChartHapticKind.NONE,
            HapticTickPolicy.decide(0, 1, 10, isGap = true, isPinEvent = false, meaningfulTransition = true, nowMs = 100L, lastTickMs = 0L),
        )
        // Firm on pin
        assertEquals(
            ChartHapticKind.FIRM,
            HapticTickPolicy.decide(0, 2, 10, isGap = false, isPinEvent = true, meaningfulTransition = true, nowMs = 100L, lastTickMs = 95L),
        )
        // Throttled under 28ms
        assertEquals(
            ChartHapticKind.NONE,
            HapticTickPolicy.decide(1, 2, 10, isGap = false, isPinEvent = false, meaningfulTransition = true, nowMs = 120L, lastTickMs = 100L),
        )
        // Fires at >= 28ms
        assertEquals(
            ChartHapticKind.TICK,
            HapticTickPolicy.decide(1, 2, 10, isGap = false, isPinEvent = false, meaningfulTransition = true, nowMs = 128L, lastTickMs = 100L),
        )
        // Disabled via HapticPrefs
        assertEquals(
            ChartHapticKind.NONE,
            HapticTickPolicy.decide(1, 2, 10, isGap = false, isPinEvent = false, meaningfulTransition = true, nowMs = 200L, lastTickMs = 0L, hapticsEnabled = false),
        )
    }

    @Test
    fun trendsAggregatorSupports14D90DAnd1YWithExpectedCoverageMetadata() {
        val anchor = LocalDate.of(2026, 11, 25)
        val pts = (0 until 365).map { back ->
            CoreRead.Point(anchor.minusDays(back.toLong()).toString(), 50.0 + (back % 15))
        }
        assertEquals(14, GooseTrendsAggregator.aggregate(pts, GooseChartRange.D14, anchor).size)
        assertEquals(90, GooseTrendsAggregator.aggregate(pts, GooseChartRange.D90, anchor).size)
        val y1 = GooseTrendsAggregator.aggregate(pts, GooseChartRange.Y1, anchor)
        assertEquals(52, y1.size)
        assertTrue(y1.all { it.expectedDays == 7 })
        assertNotNull(y1.first().minDay)
        assertNotNull(y1.first().maxDay)
    }

    @Test
    fun journalImpactExtractObservationsMatchesEvaluateCountsAndDeltaExactly() {
        val start = LocalDate.of(2026, 1, 1)
        val outcomeSeries = LinkedHashMap<LocalDate, Double>()
        val rows = ArrayList<JournalBehaviorRow>()
        val feverDay = start.plusDays(30)

        for (i in 0 until 90) {
            val d = start.plusDays(i.toLong())
            val yes = i >= 15 && i % 3 == 0
            val no = i >= 15 && i % 3 != 0
            // Clear -8 ms effect on next morning after alcohol
            val prevYes = i > 15 && (i - 1) % 3 == 0
            val hrv = 65.0 + (if (prevYes) -8.0 else 0.0) + ((i % 4) - 1.5) * 0.5
            outcomeSeries[d] = hrv
            if (yes || no) {
                rows.add(JournalBehaviorRow(d, "alcohol", answeredYes = yes, displayName = "Alcohol"))
            }
        }

        val evaluated = JournalImpactEngine.evaluate(
            outcomesByName = mapOf("HRV (ms)" to outcomeSeries),
            journalRows = rows,
            feverDays = setOf(feverDay),
        )
        val row = evaluated.first { it.canonical == "alcohol" && it.outcome == "HRV (ms)" }
        val obs = JournalImpactEngine.extractObservations(
            outcomeSeries = outcomeSeries,
            journalRows = rows,
            canonical = "alcohol",
            outcome = "HRV (ms)",
            lagDays = row.lagDays,
            feverDays = setOf(feverDay),
        )

        assertEquals(row.nYes, obs.nYes)
        assertEquals(row.nNo, obs.nNo)
        assertEquals(row.nYes + row.nNo, obs.observations.size)
        assertEquals(row.feverDaysExcluded, obs.feverExcludedDates.size)
        assertNotNull(row.effectDelta)
        assertNotNull(obs.effectDelta)
        assertEquals(row.effectDelta!!, obs.effectDelta!!, 1e-9)
    }

    @Test
    fun vitalRangeSigmaEdgeMatchesDeviationPredicateAtBoundaryBetween2SpreadAnd2Sigma() {
        // P1 #3: 14 prior nights at 60 bpm -> spread floor=2.0 -> 2*spread=4.0 (64.0),
        // while 2*sigma = 2*(1.253*2.0) = 5.012 (54.988..65.012).
        val start = LocalDate.of(2026, 2, 1)
        val day15 = start.plusDays(14)
        val base14 = (0 until 14).map { i -> start.plusDays(i.toLong()) to 60.0 }

        val insideSummary = TestVitalBandsOracle.evaluateSeries(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = base14 + (day15 to 64.5),
            displayDays = listOf(day15),
            temp = TemperatureUnit.CELSIUS,
        )
        val evInside = insideSummary.evaluations.single()
        assertEquals(VitalBands.Basis.PERSONAL, evInside.basis)
        assertEquals(54.988, evInside.lowerEdge!!, 1e-3)
        assertEquals(65.012, evInside.upperEdge!!, 1e-3)
        assertFalse("64.5 bpm is within ±2σ (65.012) and must NOT be flagged out-of-range", evInside.isOutOfRange)
        assertEquals("In range", evInside.deviationText)

        val outsideSummary = TestVitalBandsOracle.evaluateSeries(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = base14 + (day15 to 65.5),
            displayDays = listOf(day15),
            temp = TemperatureUnit.CELSIUS,
        )
        val evOutside = outsideSummary.evaluations.single()
        assertTrue("65.5 bpm exceeds +2σ (65.012)", evOutside.isOutOfRange)
        assertTrue(evOutside.deviationText!!.contains("above range"))
    }

    @Test
    fun d30WarmupToTrustedChartNeverPaintsLatestPersonalBandAcrossWarmupDays() {
        // P1 #4: First 30 recorded nights — days 1..14 have <14 prior nights (warming up),
        // days 15..30 have >=14 prior nights (personal band).
        val start = LocalDate.of(2026, 3, 1)
        val anchor = start.plusDays(29)
        val rawHistory = (0 until 30).map { i -> start.plusDays(i.toLong()) to (58.0 + (i % 3)) }
        val rawPts = rawHistory.map { (d, v) -> CoreRead.Point(d.toString(), v) }
        val displayDays = rawHistory.map { it.first }

        val vitalRange = TestVitalBandsOracle.evaluateSeries(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = rawHistory,
            displayDays = displayDays,
            temp = TemperatureUnit.CELSIUS,
        )
        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.RestingHr,
            range = GooseChartRange.D30,
            anchorDate = anchor,
            zone = ZoneId.of("UTC"),
            revision = 1L,
            rawPoints = rawPts,
            rawHistory = rawHistory,
            vitalRange = vitalRange,
        )

        assertNull("Latest personal band must NEVER be painted flat across historical days", series.baselineBand)
        assertTrue(series.perPointBandsArePersonal)
        assertEquals(30, series.perPointBands.size)
        for (i in 0 until 14) {
            assertNull("Warm-up day index $i must NOT inherit day 30's personal band", series.perPointBands[i])
        }
        for (i in 14 until 30) {
            assertNotNull("Trusted day index $i must have its own prior-only personal band", series.perPointBands[i])
        }
        assertNotNull("Warm-up days should retain dashed population fallback", series.fallbackDashedBand)
        assertTrue(series.fallbackDashedBand!!.isDashedOutline)
    }

    @Test
    fun y1PartiallyWarmedBucketWithholdsPersonalBandWhileFullyWarmedBucketEmitsIt() {
        // Residual P1 #4: Y1 anchored 2026-11-25 with first 16 daily RHR records on Nov 10–25.
        // The Nov 19–25 weekly bucket spans untrusted warm-up days Nov 19–23 (<14 prior nights)
        // and trusted days Nov 24–25 (>=14 prior nights) -> MUST withhold personal band on Nov 19–25.
        val firstRecord = LocalDate.of(2026, 11, 10)
        val anchor16 = LocalDate.of(2026, 11, 25)
        val rawHistory16 = (0 until 16).map { i -> firstRecord.plusDays(i.toLong()) to (58.0 + (i % 3)) }
        val rawPts16 = rawHistory16.map { (d, v) -> CoreRead.Point(d.toString(), v) }
        val windowStart16 = anchor16.plusDays(1).minusYears(1)
        val displayDays16 = buildList {
            var d = windowStart16
            while (!d.isAfter(anchor16)) {
                add(d)
                d = d.plusDays(1)
            }
        }

        val vitalRange16 = TestVitalBandsOracle.evaluateSeries(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = rawHistory16,
            displayDays = displayDays16,
            temp = TemperatureUnit.CELSIUS,
        )
        val evalByDay16 = vitalRange16.evaluations.associateBy { it.day }
        assertTrue("Nov 23 has 13 prior nights and must be warming up", evalByDay16[LocalDate.of(2026, 11, 23)]!!.isWarmingUp)
        assertFalse("Nov 24 has 14 prior nights and is trusted", evalByDay16[LocalDate.of(2026, 11, 24)]!!.isWarmingUp)
        assertFalse("Nov 25 has 15 prior nights and is trusted", evalByDay16[LocalDate.of(2026, 11, 25)]!!.isWarmingUp)

        val series16 = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.RestingHr,
            range = GooseChartRange.Y1,
            anchorDate = anchor16,
            zone = ZoneId.of("UTC"),
            revision = 1L,
            rawPoints = rawPts16,
            rawHistory = rawHistory16,
            vitalRange = vitalRange16,
        )

        assertNull("Y1 must never paint a static full-width personal band", series16.baselineBand)
        assertEquals(52, series16.points.size)
        val lastBucket16 = series16.points.last()
        assertEquals(LocalDate.of(2026, 11, 19), lastBucket16.day)
        assertEquals(LocalDate.of(2026, 11, 25), lastBucket16.endDay)
        assertNull(
            "Partially-warmed Nov 19–25 bucket MUST withhold personal band rather than painting over Nov 19–23 warm-up days",
            series16.perPointBands.last(),
        )
        assertTrue("No bucket in Y1 should have a personal band while all buckets contain warm-up days", series16.perPointBands.all { it == null })
        assertNotNull("Dashed population fallback should remain active across warm-up buckets", series16.fallbackDashedBand)

        // Extend by 1 more week (Nov 10 – Dec 2, anchored 2026-12-02):
        // Nov 19–25 bucket is STILL partially warmed -> null; Nov 26–Dec 2 has all 7 days trusted -> personal band attached.
        val anchor23 = LocalDate.of(2026, 12, 2)
        val rawHistory23 = (0 until 23).map { i -> firstRecord.plusDays(i.toLong()) to (58.0 + (i % 3)) }
        val rawPts23 = rawHistory23.map { (d, v) -> CoreRead.Point(d.toString(), v) }
        val windowStart23 = anchor23.plusDays(1).minusYears(1)
        val displayDays23 = buildList {
            var d = windowStart23
            while (!d.isAfter(anchor23)) {
                add(d)
                d = d.plusDays(1)
            }
        }
        val vitalRange23 = TestVitalBandsOracle.evaluateSeries(
            metric = GooseMetricKey.RestingHr,
            allSortedHistory = rawHistory23,
            displayDays = displayDays23,
            temp = TemperatureUnit.CELSIUS,
        )
        val series23 = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.RestingHr,
            range = GooseChartRange.Y1,
            anchorDate = anchor23,
            zone = ZoneId.of("UTC"),
            revision = 1L,
            rawPoints = rawPts23,
            rawHistory = rawHistory23,
            vitalRange = vitalRange23,
        )
        val nov19BucketIdx = series23.points.indexOfFirst {
            it.day == LocalDate.of(2026, 11, 19) && it.endDay == LocalDate.of(2026, 11, 25)
        }
        val nov26BucketIdx = series23.points.indexOfFirst {
            it.day == LocalDate.of(2026, 11, 26) && it.endDay == LocalDate.of(2026, 12, 2)
        }
        assertTrue(nov19BucketIdx >= 0)
        assertTrue(nov26BucketIdx >= 0)
        assertNull("Partially-warmed Nov 19–25 bucket must remain withheld", series23.perPointBands[nov19BucketIdx])
        assertNotNull("Fully-trusted Nov 26–Dec 2 bucket must emit its personal band", series23.perPointBands[nov26BucketIdx])
    }

    @Test
    fun sleepDebtLedgerAsOfADayIsTheCoresBalanceThenAndNeverTodays() {
        val core = CoreSleepDebt.Ledger(
            nightCount = 5, onTarget = false, isDebt = true, deltas = emptyList(), headline = "", tag = "", read = "",
            balanceText = "−1h 30m", needText = "8h 0m", tone = "warning", balanceMin = -90.0, needMin = 480.0,
            balanceByDay = listOf(
                CoreSleepDebt.DayBalance("2026-05-01", -30.0, 480.0),
                CoreSleepDebt.DayBalance("2026-05-02", 0.0, 480.0),
                CoreSleepDebt.DayBalance("2026-05-06", -60.0, 480.0),
                CoreSleepDebt.DayBalance("2026-11-26", -90.0, 480.0),
            ),
        )
        val historicalAnchor = LocalDate.of(2026, 5, 6)
        val may = core.asOf(historicalAnchor)!!
        assertEquals(-60.0, may.balanceMin, 1e-9)
        assertEquals(may.balanceMin, may.balanceByDay.last().balanceMin, 1e-9)
        assertEquals("−1h 0m", may.balanceText)
        assertEquals(480.0, may.needMin, 1e-9)
        // Today's ledger is returned unchanged, so the headline and the last chart point are the same number.
        assertEquals(core, core.asOf(LocalDate.of(2026, 11, 26)))
        // Before any recorded night there is no ledger (never today's).
        assertNull(core.asOf(LocalDate.of(2026, 2, 1)))

        // Chart series over 7D ending May 6 must keep May 3..5 as explicit GAPs, never fabricated dates
        val points = may.balanceByDay.map { CoreRead.Point(it.day, it.balanceMin) }
        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.SleepDebt,
            range = GooseChartRange.D7,
            anchorDate = historicalAnchor,
            zone = ZoneId.of("UTC"),
            revision = 1L,
            rawPoints = points,
            rawHistory = points.map { LocalDate.parse(it.day) to it.value },
        )
        val byDay = series.points.associateBy { it.day }
        assertEquals(PointQuality.GAP, byDay[LocalDate.of(2026, 5, 3)]?.quality)
        assertEquals(PointQuality.GAP, byDay[LocalDate.of(2026, 5, 5)]?.quality)
        assertEquals(may.balanceMin, byDay[LocalDate.of(2026, 5, 6)]?.value!!, 1e-6)
    }

    @Test
    fun bucketedWindowStatsWeightByObservedDaysAndPreserveTrueExtrema() {
        // P2 #6: Week 1 has 7 obs (100x7), Week 2 has 1 obs (0) -> true AVG=87.5 (not 50), MIN=0, MAX=100.
        val anchor = LocalDate.of(2026, 11, 25)
        val rawPts = buildList {
            for (d in 7..13) add(CoreRead.Point(anchor.minusDays(d.toLong()).toString(), 100.0))
            add(CoreRead.Point(anchor.toString(), 0.0))
        }
        val rawHistory = rawPts.map { LocalDate.parse(it.day) to it.value }.sortedBy { it.first }
        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Hrv,
            range = GooseChartRange.Y1,
            anchorDate = anchor,
            zone = ZoneId.of("UTC"),
            revision = 1L,
            rawPoints = rawPts,
            rawHistory = rawHistory,
        )
        val st = series.windowStats!!
        assertEquals(0.0, st.min, 1e-6)
        assertEquals(100.0, st.max, 1e-6)
        assertEquals(87.5, st.avg, 1e-6)
        assertEquals(8, st.count)

        // Also check single week with [0, 100, 100, 100, 100, 100, 100] -> MIN=0, MAX=100 (not MIN=MAX=85.7)
        val oneWeekPts = listOf(0.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0).mapIndexed { idx, v ->
            CoreRead.Point(anchor.minusDays(idx.toLong()).toString(), v)
        }
        val oneWeekSeries = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Hrv,
            range = GooseChartRange.Y1,
            anchorDate = anchor,
            zone = ZoneId.of("UTC"),
            revision = 1L,
            rawPoints = oneWeekPts,
            rawHistory = oneWeekPts.map { LocalDate.parse(it.day) to it.value }.sortedBy { it.first },
        )
        assertEquals(0.0, oneWeekSeries.windowStats!!.min, 1e-6)
        assertEquals(100.0, oneWeekSeries.windowStats!!.max, 1e-6)
        assertEquals(600.0 / 7.0, oneWeekSeries.windowStats!!.avg, 1e-6)
    }

    @Test
    fun journalBuildingSuppressesEffectAndDistributionAndTimelineUsesCalendarGeometry() {
        // P2 #10: Building (< MIN_GROUP_SIZE=10) keeps inferential summary null and locks TIMELINE
        val start = LocalDate.of(2026, 1, 1)
        val outcomeSeries = LinkedHashMap<LocalDate, Double>()
        for (i in 0 until 45) {
            outcomeSeries[start.plusDays(i.toLong())] = 65.0 + (i % 5)
        }
        val buildingRows = listOf(
            JournalBehaviorRow(start.plusDays(20), "magnesium", true, "Magnesium"),
            JournalBehaviorRow(start.plusDays(21), "magnesium", true, "Magnesium"),
            JournalBehaviorRow(start.plusDays(22), "magnesium", false, "Magnesium"),
            JournalBehaviorRow(start.plusDays(23), "magnesium", false, "Magnesium"),
        )
        val obsSet = JournalImpactEngine.extractObservations(
            outcomeSeries = outcomeSeries,
            journalRows = buildingRows,
            canonical = "magnesium",
            outcome = "HRV (ms)",
            lagDays = 1,
        )
        assertEquals(2, obsSet.nYes)
        assertEquals(2, obsSet.nNo)
        assertEquals(4, obsSet.observations.size)
        assertNull("effectDelta must stay null below MIN_GROUP_SIZE", obsSet.effectDelta)
        assertNull("meanYesResidual must stay null below MIN_GROUP_SIZE", obsSet.meanYesResidual)
        assertNull("meanNoResidual must stay null below MIN_GROUP_SIZE", obsSet.meanNoResidual)

        val buildingRow = JournalImpactRow(
            canonical = "magnesium",
            displayName = "Magnesium",
            outcome = "HRV (ms)",
            nYes = 2,
            nNo = 2,
            lagDays = 1,
            effectDelta = null,
            ciLow = null,
            ciHigh = null,
            excludesZero = false,
            fdrSignificant = false,
            feverDaysExcluded = 0,
            status = JournalImpactStatus.Building(2, 2, JournalImpactEngine.MIN_GROUP_SIZE),
            pValue = null,
            adjustedP = null,
        )
        val policy = JournalDisclosurePolicy.resolve(buildingRow, obsSet, JournalCohortView.DISTRIBUTION)
        assertFalse(policy.isRanked)
        assertFalse(policy.allowDistribution)
        assertFalse(policy.showResidualReadout)
        assertEquals(JournalCohortView.TIMELINE, policy.effectiveView)

        // P2 #11: Calendar-day timeline over Jan 1, Jan 2, Feb 20 breaks across the 49-day gap
        val sparseObs = listOf(
            JournalImpactEngine.ObservationPoint(LocalDate.of(2025, 12, 31), LocalDate.of(2026, 1, 1), true, 60.0, 2.0),
            JournalImpactEngine.ObservationPoint(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2), false, 64.0, -1.0),
            JournalImpactEngine.ObservationPoint(LocalDate.of(2026, 2, 19), LocalDate.of(2026, 2, 20), true, 72.0, 4.0),
        )
        val geom = JournalTimelineDays.build(sparseObs)!!
        assertEquals(51, geom.window.dayCount)
        assertEquals(listOf(listOf(0, 1), listOf(50)), geom.contiguousDayIndexSegments)
        val dxAdjacent = geom.xFractionForDayIndex(1) - geom.xFractionForDayIndex(0)
        val dxGap = geom.xFractionForDayIndex(50) - geom.xFractionForDayIndex(1)
        assertTrue("49-day gap must span ~49x an adjacent day", dxGap > dxAdjacent * 40.0)
        val midHit = geom.hitAtX(PlotX(0.0, 510.0), 255.0) as ChartHit.DayCell
        assertEquals(LocalDate.of(2026, 1, 26), midHit.day)
        assertEquals(ValueState.Missing, midHit.state)
        val febHit = geom.hitAtCanonicalIndex(50) as ChartHit.DayCell
        assertEquals(LocalDate.of(2026, 2, 20), febHit.day)
        assertEquals(72.0, febHit.numericValue!!, 1e-6)
    }

    @Test
    fun stressCacheKeyAndDatasetKeyIncludePersonalBaselineMode() {
        // P2 #12: Toggling personal baseline must miss old cache and reset dataset identity
        val keyOff = GooseMetricSeriesLoader.stressCacheKey("2026-11-25", 1L, personalStressBaseline = false)
        val keyOn = GooseMetricSeriesLoader.stressCacheKey("2026-11-25", 1L, personalStressBaseline = true)
        assertNotEquals(keyOff, keyOn)

        val anchor = LocalDate.of(2026, 11, 25)
        val pts = listOf(CoreRead.Point("2026-11-25", 1.4))
        val hist = listOf(anchor to 1.4)
        val sOff = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Stress,
            range = GooseChartRange.D7,
            anchorDate = anchor,
            zone = ZoneId.of("UTC"),
            revision = 1L,
            rawPoints = pts,
            rawHistory = hist,
            personalStressBaseline = false,
        )
        val sOn = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Stress,
            range = GooseChartRange.D7,
            anchorDate = anchor,
            zone = ZoneId.of("UTC"),
            revision = 1L,
            rawPoints = pts,
            rawHistory = hist,
            personalStressBaseline = true,
        )
        assertNotEquals(sOff.datasetKey, sOn.datasetKey)
    }

    private fun assertNotEqualsBlank(s: String) {
        assertTrue("Expected non-blank formatted text", s.isNotBlank())
    }
}
