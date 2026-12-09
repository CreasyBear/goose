package com.noop.ui.goose


import com.noop.ui.sleep.HypnogramStage
import com.noop.ui.today.GooseDayChartMath
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.ui.strain.GooseWorkoutHrMath
import com.noop.prefs.TemperatureUnit
import com.noop.analytics.DaytimeStress
import com.noop.analytics.EffortScore
import com.noop.analytics.HeartRateRecovery
import com.noop.analytics.SleepEpochKind
import com.noop.core.CoreRead
import com.noop.core.CoreSleepEpochs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import com.noop.ui.sleep.GooseSleepEpochScrubMath
import com.noop.ui.sleep.GooseSleepProvenanceText

/**
 * Deterministic JVM falsifier suite proving contracts `C01–C13` with zero Android/Compose dependencies.
 */
class GooseChartScrubMathTest {

    private val epsDomain = 1e-9
    private val epsPx = 1e-6

    // =========================================================================
    // C01 — emptySeriesHasNoNumericDomainOrInventedSelection
    // =========================================================================
    @Test
    fun c01_emptySeriesHasNoNumericDomainOrInventedSelection() {
        val window = EpochWindow(100L, 200L)
        val plot = PlotX(20.0, 220.0)
        val policy = DomainPolicy(minPadding = 2.0, paddingFraction = 0.1)

        assertNull(GooseChartMath.yDomain(emptyList(), policy))

        val prepared = PreparedTimedSeries.prepare(
            window = window,
            rawSamples = emptyList(),
            gapPolicy = GapPolicy(maxJoinGapS = 30L, snapToleranceS = 10L),
            domainPolicy = policy,
        )
        assertNull(prepared.domain)
        assertTrue(prepared.validSamples.isEmpty())
        assertTrue(prepared.components.isEmpty())
        assertTrue(prepared.singletonNodes.isEmpty())

        val hit = prepared.hitAtOffset(50.0)
        assertTrue("Expected Gap(Missing), got $hit", hit is ChartHit.Gap && hit.reason == GapReason.MISSING)
        assertNull(hit.numericValue)

        val delta = GooseBaselineMath.evaluateDelta(
            selectedState = ValueState.Missing,
            baseline = BaselineResult.Abstained("empty", 0),
            unit = "bpm",
        )
        assertNull(delta.absoluteDelta)
        assertNull(delta.zScore)

        val key = DatasetKey("strap-A", "hr", "100:200", "UTC", 1L)
        var state = ChartScrubState(key)
        assertEquals(ScrubMode.Idle, state.mode)

        // Tapping in-domain gap pins a Gap, never sample 0 or synthetic 0 bpm
        state = ScrubArbiter.reduce(state, ScrubEvent.Down(key, 1L, 120.0, 50.0), prepared, plot, 8.0).state
        state = ScrubArbiter.reduce(state, ScrubEvent.Up(key, 1L, 120.0, 50.0), prepared, plot, 8.0).state
        assertTrue(state.mode is ScrubMode.Pinned)
        val pinnedHit = (state.mode as ScrubMode.Pinned).hit
        assertTrue(pinnedHit is ChartHit.Gap)
        assertNull(pinnedHit.numericValue)

        // Invalid / zero-width PlotX and non-finite x reject as OutsidePlot
        assertEquals(ChartHit.OutsidePlot, prepared.hitAtX(PlotX(20.0, 20.0), 20.0))
        assertEquals(ChartHit.OutsidePlot, prepared.hitAtX(PlotX(20.0, 19.0), 20.0))
        assertEquals(ChartHit.OutsidePlot, prepared.hitAtX(plot, Double.NaN))
        assertEquals(ChartHit.OutsidePlot, prepared.hitAtX(plot, Double.POSITIVE_INFINITY))
        assertEquals(ChartHit.OutsidePlot, prepared.hitAtX(plot, Double.NEGATIVE_INFINITY))
    }

    // =========================================================================
    // C02 — singlePointRendersAndSelectsItsRecordedTimestamp
    // =========================================================================
    @Test
    fun c02_singlePointRendersAndSelectsItsRecordedTimestamp() {
        val window = EpochWindow(100L, 200L)
        val plot = PlotX(20.0, 220.0)
        val policy = DomainPolicy(minPadding = 2.0, paddingFraction = 0.1)
        val prepared = PreparedTimedSeries.prepare(
            window = window,
            rawSamples = listOf(TimedDatum(150L, 80.0)),
            gapPolicy = GapPolicy(maxJoinGapS = 30L, snapToleranceS = 0L),
            domainPolicy = policy,
        )

        val dom = prepared.domain!!
        assertEquals(78.0, dom.low, epsDomain)
        assertEquals(82.0, dom.high, epsDomain)
        assertEquals(0.5, GooseChartMath.normalizedY(dom, 80.0), epsDomain)

        assertEquals(1, prepared.singletonNodes.size)
        assertTrue(prepared.lineComponents.isEmpty())
        assertEquals(120.0, prepared.xForSample(plot, prepared.singletonNodes.first()), epsPx)

        val hitExact = prepared.hitAtX(plot, 120.0)
        assertTrue(hitExact is ChartHit.TimeSample)
        hitExact as ChartHit.TimeSample
        assertEquals(0, hitExact.canonicalIndex)
        assertEquals(150L, hitExact.sampleS)
        assertEquals(80.0, hitExact.numericValue!!, epsDomain)

        val hitOff = prepared.hitAtX(plot, 118.0)
        assertTrue("Expected Gap(NoNearbySample), got $hitOff", hitOff is ChartHit.Gap && hitOff.reason == GapReason.NO_NEARBY_SAMPLE)
        assertNull(hitOff.numericValue)

        // Singleton does not invent 5 minutes of workout zone exposure
        val slices = WorkoutZoneMath.computeActiveZoneSlicesFromSamples(
            samples = listOf(TimedDatum(150L, 150.0)),
            activeWindow = window,
            maxHr = 200,
        )
        assertEquals(0.0, slices.sumOf { it.minutes }, epsDomain)
    }

    // =========================================================================
    // C03 — flatSeriesHasFinitePaddedDomain
    // =========================================================================
    @Test
    fun c03_flatSeriesHasFinitePaddedDomain() {
        val window = EpochWindow(100L, 160L)
        val policy = DomainPolicy(minPadding = 2.0, paddingFraction = 0.1)
        val prepared = PreparedTimedSeries.prepare(
            window = window,
            rawSamples = listOf(TimedDatum(100L, 60.0), TimedDatum(130L, 60.0), TimedDatum(160L, 60.0)),
            gapPolicy = GapPolicy(maxJoinGapS = 30L, snapToleranceS = 5L),
            domainPolicy = policy,
        )

        val dom = prepared.domain!!
        assertEquals(58.0, dom.low, epsDomain)
        assertEquals(62.0, dom.high, epsDomain)
        assertEquals(4.0, dom.span, epsDomain)
        assertEquals(1, prepared.components.size)
        assertEquals(listOf(100L, 130L, 160L), prepared.components.first().map { it.ts })
        prepared.validSamples.forEach { s ->
            val v = s.state.numericValue!!
            assertEquals(0.5, GooseChartMath.normalizedY(dom, v), epsDomain)
        }

        // Legal bounds [0, 100] with flat 100 -> [98, 100] retaining positive span and 100
        val legalDom = GooseChartMath.yDomain(
            listOf(100.0, 100.0, 100.0),
            DomainPolicy(minPadding = 2.0, paddingFraction = 0.1, legalBounds = 0.0 to 100.0),
        )!!
        assertEquals(98.0, legalDom.low, epsDomain)
        assertEquals(100.0, legalDom.high, epsDomain)
        assertTrue(legalDom.span > 0.0)
        assertEquals(1.0, GooseChartMath.normalizedY(legalDom, 100.0), epsDomain)
    }

    // =========================================================================
    // C04 — nonFiniteInputsBecomePositionedInvalidGaps
    // =========================================================================
    @Test
    fun c04_nonFiniteInputsBecomePositionedInvalidGaps() {
        val window = EpochWindow(100L, 240L)
        val policy = DomainPolicy(minPadding = 2.0, paddingFraction = 0.1)
        val prepared = PreparedTimedSeries.prepare(
            window = window,
            rawSamples = listOf(
                TimedDatum(100L, Double.NaN),
                TimedDatum(130L, 60.0),
                TimedDatum(160L, Double.POSITIVE_INFINITY),
                TimedDatum(190L, 61.0),
                TimedDatum(220L, Double.NEGATIVE_INFINITY),
            ),
            gapPolicy = GapPolicy(maxJoinGapS = 90L, snapToleranceS = 15L),
            domainPolicy = policy,
        )

        assertEquals(5, prepared.samples.size)
        assertEquals(ValueState.Invalid, prepared.samples[0].state)
        assertEquals(ValueState.Invalid, prepared.samples[2].state)
        assertEquals(ValueState.Invalid, prepared.samples[4].state)

        val dom = prepared.domain!!
        assertEquals(58.0, dom.low, epsDomain)
        assertEquals(63.0, dom.high, epsDomain)

        // Invalid position 160 breaks continuity even though 190 - 130 = 60 <= 90
        assertEquals(listOf(listOf(130L), listOf(190L)), prepared.components.map { c -> c.map { it.ts } })

        val hit160 = prepared.hitAtOffset(60.0)
        assertTrue("Expected Gap(Invalid) at 160, got $hit160", hit160 is ChartHit.Gap && hit160.reason == GapReason.INVALID)
        assertNull(hit160.numericValue)

        // Daily cells preserve 5 dates and 3 Invalid positions
        val start = LocalDate.of(2026, 3, 1)
        val daily = PreparedDailySeries.prepare(
            window = DayWindow(start, start.plusDays(5)),
            records = listOf(
                DailyCell(start, ValueState.Measured(Double.NaN)),
                DailyCell(start.plusDays(1), ValueState.Measured(60.0)),
                DailyCell(start.plusDays(2), ValueState.Measured(Double.POSITIVE_INFINITY)),
                DailyCell(start.plusDays(3), ValueState.Measured(61.0)),
                DailyCell(start.plusDays(4), ValueState.Measured(Double.NEGATIVE_INFINITY)),
            ),
            domainPolicy = policy,
        )
        assertEquals(5, daily.cells.size)
        assertEquals(3, daily.cells.count { it.state == ValueState.Invalid })
        assertEquals(2, daily.observedDays)
    }

    // =========================================================================
    // C05 — sleepIntervalsAreHalfOpenAndHolesRemainHoles
    // =========================================================================
    @Test
    fun c05_sleepIntervalsAreHalfOpenAndHolesRemainHoles() {
        val window = EpochWindow(100L, 220L)
        val plot = PlotX(0.0, 120.0)
        val series = PreparedIntervalSeries(
            window = window,
            rawIntervals = listOf(
                PreparedInterval(0, 100L, 130L, ValueState.Measured(HypnogramStage.LIGHT.lane.toDouble(), "LIGHT"), "LIGHT"),
                PreparedInterval(1, 160L, 190L, ValueState.Unscored, "UNSCORED"),
                PreparedInterval(2, 190L, 220L, ValueState.Measured(HypnogramStage.REM.lane.toDouble(), "REM"), "REM"),
            ),
        )

        val h0 = series.hitAtX(plot, 0.0) as ChartHit.IntervalCell
        assertEquals(100L, h0.startS)
        assertTrue(h0.state is ValueState.Measured)

        val h29 = series.hitAtX(plot, 29.999) as ChartHit.IntervalCell
        assertEquals(100L, h29.startS)

        val h30 = series.hitAtX(plot, 30.0)
        assertTrue("Expected Gap(Missing) at 30, got $h30", h30 is ChartHit.Gap && h30.reason == GapReason.MISSING)
        assertNull(h30.numericValue)

        val h59 = series.hitAtX(plot, 59.999)
        assertTrue(h59 is ChartHit.Gap && h59.reason == GapReason.MISSING)

        val h60 = series.hitAtX(plot, 60.0) as ChartHit.IntervalCell
        assertEquals(ValueState.Unscored, h60.state)
        assertNotEquals(ChartHit.Gap::class, h60::class)

        val h90 = series.hitAtX(plot, 90.0) as ChartHit.IntervalCell
        assertEquals(190L, h90.startS)

        val h120 = series.hitAtX(plot, 120.0)
        assertTrue("Terminal rightPx must yield OutsideData, got $h120", h120 is ChartHit.OutsideData)

        assertEquals(ChartHit.OutsidePlot, series.hitAtX(plot, -1.0))
        assertEquals(ChartHit.OutsidePlot, series.hitAtX(plot, 121.0))

        // Exact pixel rectangles without growth into the hole
        val rects = series.pixelRects(plot)
        assertEquals(3, rects.size)
        assertEquals(0.0, rects[0].leftPx, epsPx)
        assertEquals(30.0, rects[0].rightPx, epsPx)
        assertEquals(60.0, rects[1].leftPx, epsPx)
        assertEquals(90.0, rects[1].rightPx, epsPx)
        assertEquals(90.0, rects[2].leftPx, epsPx)
        assertEquals(120.0, rects[2].rightPx, epsPx)
    }

    // =========================================================================
    // C06 — fiveTracksUseEpochOriginAndPreserveQualityReasons
    // =========================================================================
    @Test
    fun c06_fiveTracksUseEpochOriginAndPreserveQualityReasons() {
        val outerWindow = EpochWindow(1000L, 1240L)
        val plot = PlotX(0.0, 240.0)
        val epochs = CoreSleepEpochs.Night(
            startTs = 1060L,
            endTs = 1150L,
            epochS = 30,
            n = 3,
            source = "strap",
            method = "v3",
            engine = 5300,
            state = "stored",
            sidecar = "v1",
            stage = listOf(2, 1, 3), // DEEP, LIGHT, REM
            kind = listOf(
                SleepEpochKind.SCORED.code,
                SleepEpochKind.UNSURE.code,
                SleepEpochKind.EXCLUDED_ON_WRIST.code,
            ),
            confQ = listOf(880, 580, 0),
            motion = listOf(0.1, 0.2, 0.3),
            band = listOf(2, 2, 1),
            hr = listOf(60.0, 61.0, 62.0),
            rsa = listOf(null, 0.7, 0.8),
            skinC = listOf(33.0, 34.0, 35.0),
        )
        val night = CoreRead.Night(
            startTs = 1000L,
            endTs = 1240L,
            efficiency = 90.0,
            restingHr = 55,
            hrv = 60.0,
            edited = false,
            stages = listOf(
                CoreRead.Night.Stage("deep", 1060L, 1090L),
                CoreRead.Night.Stage("light", 1090L, 1120L),
                CoreRead.Night.Stage("rem", 1120L, 1150L),
            ),
        )

        val rects = GooseSleepEpochScrubMath.epochPixelRects(outerWindow, epochs, plot)
        assertEquals(3, rects.size)
        assertEquals(60.0, rects[0].leftPx, epsPx)
        assertEquals(90.0, rects[0].rightPx, epsPx)
        assertEquals(90.0, rects[1].leftPx, epsPx)
        assertEquals(120.0, rects[1].rightPx, epsPx)
        assertEquals(120.0, rects[2].leftPx, epsPx)
        assertEquals(150.0, rects[2].rightPx, epsPx)

        val prepared = GooseSleepEpochScrubMath.prepare(night, epochs, emptyList())
        val utc = ZoneId.of("UTC")

        // At 1080 -> index 0: HR=60, motion=0.1, RSA=Missing, skin=33, band=2, DEEP scored
        val r0 = GooseSleepEpochScrubMath.readoutAtTimestamp(prepared, 1080L, utc, temp = TemperatureUnit.CELSIUS)
        assertEquals(0, r0.epochIndex)
        assertEquals(HypnogramStage.DEEP, r0.stage)
        assertEquals(60.0, r0.hrState.numericValue!!, epsDomain)
        assertEquals(0.1, r0.motionState.numericValue!!, epsDomain)
        assertEquals(ValueState.Missing, r0.rsaState)
        assertEquals(33.0, r0.skinCState.numericValue!!, epsDomain)
        assertEquals(2.0, r0.bandState.numericValue!!, epsDomain)
        assertEquals(0.88, r0.posterior!!, epsDomain)

        // At 1100 -> index 1: LIGHT + UNSURE on stage & features
        val r1 = GooseSleepEpochScrubMath.readoutAtTimestamp(prepared, 1100L, utc, temp = TemperatureUnit.CELSIUS)
        assertEquals(1, r1.epochIndex)
        assertEquals(HypnogramStage.LIGHT, r1.stage)
        assertTrue(r1.state is ValueState.Unsure)
        assertTrue(r1.hrState is ValueState.Unsure)
        assertTrue(r1.hudLine2.contains("Low confidence"))

        // At 1130 -> index 2: EXCLUDED_ON_WRIST -> WEAR FLAG (not OFF WRIST), zero numeric leakage
        val r2 = GooseSleepEpochScrubMath.readoutAtTimestamp(prepared, 1130L, utc, temp = TemperatureUnit.CELSIUS)
        assertEquals(2, r2.epochIndex)
        assertEquals(ValueState.Excluded(ExclusionReason.ON_WRIST_FLAG), r2.state)
        assertNull(r2.hrState.numericValue)
        assertNull(r2.motionState.numericValue)
        assertNull(r2.rsaState.numericValue)
        assertNull(r2.skinCState.numericValue)
        assertNull(r2.bandState.numericValue)
        assertEquals("loose fit", r2.exclusionTag)
        assertTrue(r2.hudLine2.contains("loose fit"))
        assertFalse(r2.hudLine2.contains("off wrist"))

        // Also check GooseSleepProvenanceText.scrubLabel preserves WEAR FLAG vs OFF WRIST
        assertEquals(
            "03:12 · Not scored · loose fit",
            GooseSleepProvenanceText.scrubLabel("03:12", HypnogramStage.REM, SleepEpochKind.EXCLUDED_ON_WRIST, 62),
        )

        // Outside epoch sub-window: 1059 and 1150 -> Missing
        assertEquals(ValueState.Missing, GooseSleepEpochScrubMath.readoutAtTimestamp(prepared, 1059L, utc, temp = TemperatureUnit.CELSIUS).state)
        assertEquals(ValueState.Missing, GooseSleepEpochScrubMath.readoutAtTimestamp(prepared, 1150L, utc, temp = TemperatureUnit.CELSIUS).state)
    }

    // =========================================================================
    // C07 — denseAndBinnedSeriesNeverSnapOrDrawAcrossHoles
    // =========================================================================
    @Test
    fun c07_denseAndBinnedSeriesNeverSnapOrDrawAcrossHoles() {
        // Part A: HR samples with 1800s hole
        val hrSeries = PreparedTimedSeries.prepare(
            window = EpochWindow(1000L, 3400L),
            rawSamples = listOf(
                TimedDatum(1000L, 60.0),
                TimedDatum(1300L, 62.0),
                TimedDatum(3100L, 65.0),
                TimedDatum(3400L, 68.0),
            ),
            gapPolicy = GapPolicy(maxJoinGapS = 900L, snapToleranceS = 900L),
        )
        assertEquals(listOf(listOf(1000L, 1300L), listOf(3100L, 3400L)), hrSeries.components.map { c -> c.map { it.ts } })

        // Midpoint of hole (2200) returns Gap(Missing) even though 900s from 1300 & 3100
        val midHit = hrSeries.hitAtOffset(1200.0)
        assertTrue("Expected Gap(Missing) at 2200, got $midHit", midHit is ChartHit.Gap && midHit.reason == GapReason.MISSING)
        assertNull(midHit.numericValue)

        // Exact endpoints remain selectable
        val end1300 = hrSeries.hitAtOffset(300.0) as ChartHit.TimeSample
        assertEquals(1300L, end1300.sampleS)
        val start3100 = hrSeries.hitAtOffset(2100.0) as ChartHit.TimeSample
        assertEquals(3100L, start3100.sampleS)

        // Strict > threshold: dt == 900 remains ONE component
        val boundarySeries = PreparedTimedSeries.prepare(
            window = EpochWindow(1000L, 1900L),
            rawSamples = listOf(TimedDatum(1000L, 60.0), TimedDatum(1900L, 65.0)),
            gapPolicy = GapPolicy(maxJoinGapS = 900L, snapToleranceS = 900L),
        )
        assertEquals(1, boundarySeries.components.size)

        // Tie inside valid component snaps to earlier timestamp (1000 vs 1030 at 1015)
        val tieSeries = PreparedTimedSeries.prepare(
            window = EpochWindow(1000L, 1030L),
            rawSamples = listOf(TimedDatum(1000L, 60.0), TimedDatum(1030L, 70.0)),
            gapPolicy = GapPolicy(maxJoinGapS = 60L, snapToleranceS = 15L),
        )
        val tieHit = tieSeries.hitAtOffset(15.0) as ChartHit.TimeSample
        assertEquals(1000L, tieHit.sampleS)

        // Part B: 30-second stress bins with mask & hole
        val stressWin = EpochWindow(0L, 150L)
        val stressPts = listOf(
            DaytimeStress.HourPoint(0, 0L, 1.0, 65.0, 45.0, maskedForActivity = false),
            DaytimeStress.HourPoint(0, 30L, null, 145.0, 20.0, maskedForActivity = true, maskReason = "workout"),
            DaytimeStress.HourPoint(0, 120L, 2.0, 80.0, 30.0, maskedForActivity = false),
        )
        val cadence = GooseDayChartMath.resolveStressCadence(stressPts, "30s_banked")
        assertEquals(30L, cadence.binDurationS)
        val (stressSeries, stressSegs) = GooseDayChartMath.prepareStressIntervals(stressWin, stressPts, cadence)

        val s29 = stressSeries.hitAtOffset(29.999) as ChartHit.IntervalCell
        assertEquals(1.0, s29.numericValue!!, epsDomain)

        val s30 = stressSeries.hitAtOffset(30.0) as ChartHit.IntervalCell
        assertTrue(s30.state is ValueState.Excluded)
        assertNull(s30.numericValue)
        assertEquals(30L, s30.endS - s30.startS) // Exact 30s mask width, NOT 1800s!

        assertTrue(stressSeries.hitAtOffset(60.0) is ChartHit.Gap)
        assertTrue(stressSeries.hitAtOffset(119.999) is ChartHit.Gap)

        val s120 = stressSeries.hitAtOffset(120.0) as ChartHit.IntervalCell
        assertEquals(2.0, s120.numericValue!!, epsDomain)

        // No path bridges across mask/hole
        assertEquals(2, stressSegs.size)

        // Gap readout never leaks dayMean=1.5
        val dayChart = GooseDayChartMath.prepareDayChart(
            date = LocalDate.of(2026, 3, 1),
            zone = ZoneId.of("UTC"),
            hrSamples = emptyList(),
            stressPoints = listOf(
                DaytimeStress.HourPoint(0, LocalDate.of(2026, 3, 1).atStartOfDay(ZoneId.of("UTC")).toEpochSecond(), 1.0, 65.0, 45.0),
            ),
            stressDensityMode = "30s_banked",
            dayMeanStress = 1.5,
        )
        val gapReadout = GooseDayChartMath.readoutAtOffset(dayChart, 3600.0)
        assertTrue(gapReadout.isGapOnly)
        assertNull(gapReadout.stressLevel)
        assertNull(gapReadout.hrBpm)
        assertNull(gapReadout.rmssdMs)

        // Move D: RMSSD surfaces on unmasked stress interval readout, stays null on masked intervals
        val dayStart = LocalDate.of(2026, 3, 1).atStartOfDay(ZoneId.of("UTC")).toEpochSecond()
        val rmssdChart = GooseDayChartMath.prepareDayChart(
            date = LocalDate.of(2026, 3, 1),
            zone = ZoneId.of("UTC"),
            hrSamples = listOf(TimedDatum(dayStart + 10L, 68.0), TimedDatum(dayStart + 40L, 122.0)),
            stressPoints = listOf(
                DaytimeStress.HourPoint(0, dayStart, 1.2, 68.0, 44.3, maskedForActivity = false),
                DaytimeStress.HourPoint(0, dayStart + 30L, null, 122.0, 18.0, maskedForActivity = true, maskReason = "workout"),
            ),
            stressDensityMode = "30s_banked",
        )
        val measuredReadout = GooseDayChartMath.readoutAtOffset(rmssdChart, 10.0)
        assertEquals(44.3, measuredReadout.rmssdMs!!, epsDomain)
        assertTrue("HUD line 2 must surface RMSSD: ${measuredReadout.hudLine2}", measuredReadout.hudLine2.contains("RMSSD 44 ms"))

        val maskedReadout = GooseDayChartMath.readoutAtOffset(rmssdChart, 40.0)
        assertNull("Masked interval must not surface RMSSD", maskedReadout.rmssdMs)
        assertFalse(maskedReadout.hudLine2.contains("RMSSD"))
    }

    // =========================================================================
    // C08 — springForwardHas23HoursAndInstantPositionedTicks
    // =========================================================================
    @Test
    fun c08_springForwardHas23HoursAndInstantPositionedTicks() {
        val date = LocalDate.of(2026, 3, 8)
        val ny = ZoneId.of("America/New_York")
        val plot = PlotX(0.0, 230.0)

        val win = GooseChartTimeMath.localDayWindow(date, ny)
        assertEquals(Instant.parse("2026-03-08T05:00:00Z").epochSecond, win.startS)
        assertEquals(Instant.parse("2026-03-09T04:00:00Z").epochSecond, win.endS)
        assertEquals(82_800L, win.durationS)

        val ticks = GooseChartTimeMath.hourlyTicks(date, ny)
        assertEquals(24, ticks.size)
        val expectedLabels = listOf("00:00", "01:00") +
            (3..23).map { String.format("%02d:00", it) } +
            listOf("00:00 (+1d)")
        assertEquals(expectedLabels, ticks.map { it.label })
        assertFalse(ticks.any { it.label.startsWith("02:00") })
        for (i in 1 until ticks.size) {
            assertEquals(3_600L, ticks[i].instantS - ticks[i - 1].instantS)
        }

        val t06 = ticks.first { it.label == "06:00" }
        assertEquals(Instant.parse("2026-03-08T10:00:00Z").epochSecond, t06.instantS)
        assertEquals(5.0 / 23.0, t06.fraction, epsDomain)
        assertEquals(50.0, plot.xForU(t06.fraction), epsPx)

        val t12 = ticks.first { it.label == "12:00" }
        assertEquals(11.0 / 23.0, t12.fraction, epsDomain)
        assertEquals(110.0, plot.xForU(t12.fraction), epsPx)

        // Daily calendar geometry still uses exactly 1 cell for DST date
        val daily = PreparedDailySeries.prepare(
            window = DayWindow(date, date.plusDays(1)),
            records = listOf(DailyCell(date, ValueState.Measured(75.0))),
        )
        assertEquals(1, daily.cells.size)
    }

    // =========================================================================
    // C09 — fallBackHas25HoursAndDisambiguatedRepeatedTimes
    // =========================================================================
    @Test
    fun c09_fallBackHas25HoursAndDisambiguatedRepeatedTimes() {
        val date = LocalDate.of(2026, 11, 1)
        val ny = ZoneId.of("America/New_York")
        val plot = PlotX(0.0, 250.0)

        val win = GooseChartTimeMath.localDayWindow(date, ny)
        assertEquals(Instant.parse("2026-11-01T04:00:00Z").epochSecond, win.startS)
        assertEquals(Instant.parse("2026-11-02T05:00:00Z").epochSecond, win.endS)
        assertEquals(90_000L, win.durationS)

        val ticks = GooseChartTimeMath.hourlyTicks(date, ny)
        assertEquals(26, ticks.size)
        for (i in 1 until ticks.size) {
            assertTrue(ticks[i].instantS > ticks[i - 1].instantS)
        }

        assertEquals(Instant.parse("2026-11-01T05:00:00Z").epochSecond, ticks[1].instantS)
        assertEquals(10.0, plot.xForU(ticks[1].fraction), epsPx)
        assertEquals("01:00 -04:00", ticks[1].label)

        assertEquals(Instant.parse("2026-11-01T06:00:00Z").epochSecond, ticks[2].instantS)
        assertEquals(20.0, plot.xForU(ticks[2].fraction), epsPx)
        assertEquals("01:00 -05:00", ticks[2].label)

        val t06 = ticks.first { it.label == "06:00" }
        assertEquals(Instant.parse("2026-11-01T11:00:00Z").epochSecond, t06.instantS)
        assertEquals(7.0 / 25.0, t06.fraction, epsDomain)
        assertEquals(70.0, plot.xForU(t06.fraction), epsPx)

        assertEquals(
            "2026-11-01 01:30 -04:00",
            GooseChartTimeMath.formatSelectionTime(Instant.parse("2026-11-01T05:30:00Z").epochSecond, ny),
        )
        assertEquals(
            "2026-11-01 01:30 -05:00",
            GooseChartTimeMath.formatSelectionTime(Instant.parse("2026-11-01T06:30:00Z").epochSecond, ny),
        )

        val keyNy = DatasetKey("strap", "hr", date.toString(), ny.id, 1L)
        val keyUtc = DatasetKey("strap", "hr", date.toString(), "UTC", 1L)
        assertNotEquals(keyNy, keyUtc)
    }

    // =========================================================================
    // C10 — thousandDayEnvelopePreservesExtremaCoverageAndExactDayHits
    // =========================================================================
    @Test
    fun c10_thousandDayEnvelopePreservesExtremaCoverageAndExactDayHits() {
        val start = LocalDate.of(2023, 1, 1)
        val endExcl = start.plusDays(1000)
        val records = ArrayList<DailyCell>(1000)
        for (off in 0 until 1000) {
            if (off in 400..409 || off == 505) continue
            val v = when (off) {
                123, 124 -> 20.0
                877 -> 300.0
                else -> 100.0
            }
            records.add(DailyCell(start.plusDays(off.toLong()), ValueState.Measured(v)))
        }

        val series = PreparedDailySeries.prepare(DayWindow(start, endExcl), records)
        val reversedSeries = PreparedDailySeries.prepare(DayWindow(start, endExcl), records.reversed())

        assertEquals(1000, series.cells.size)
        assertEquals(989, series.observedDays)

        val envs = series.reduce(100)
        val revEnvs = reversedSeries.reduce(100)
        assertEquals(100, envs.size)
        assertEquals(envs, revEnvs)

        // Bin j covers [start + 10j, start + 10j + 10)
        for (j in 0 until 100) {
            assertEquals(start.plusDays(10L * j), envs[j].start)
            assertEquals(start.plusDays(10L * j + 10L), envs[j].endExclusive)
        }

        // Bin 12: min=(day123, 20), max=(day120, 100), observed=10/10, mean=84.0
        val bin12 = envs[12]
        assertEquals(Extremum(start.plusDays(123), 20.0), bin12.minimum)
        assertEquals(Extremum(start.plusDays(120), 100.0), bin12.maximum)
        assertEquals(10, bin12.observedDays)
        assertEquals(10, bin12.expectedDays)
        assertEquals(84.0, bin12.mean!!, epsDomain)

        // Bin 87: max=(day877, 300), min=(day870, 100), mean=120.0
        val bin87 = envs[87]
        assertEquals(Extremum(start.plusDays(877), 300.0), bin87.maximum)
        assertEquals(Extremum(start.plusDays(870), 100.0), bin87.minimum)
        assertEquals(120.0, bin87.mean!!, epsDomain)

        // Bin 40: observed=0/10, null mean/min/max, 10-day missing run
        val bin40 = envs[40]
        assertEquals(0, bin40.observedDays)
        assertEquals(10, bin40.expectedDays)
        assertNull(bin40.mean)
        assertNull(bin40.minimum)
        assertNull(bin40.maximum)
        assertEquals(listOf(DayWindow(start.plusDays(400), start.plusDays(410))), bin40.missingRuns)

        // Bin 50: observed=9/10, missing day 505
        val bin50 = envs[50]
        assertEquals(9, bin50.observedDays)
        assertEquals(10, bin50.expectedDays)
        assertFalse(bin50.hasFullCoverage)
        assertEquals(listOf(DayWindow(start.plusDays(505), start.plusDays(506))), bin50.missingRuns)

        // Exact day hits on plot [0, 1000]
        val plot = PlotX(0.0, 1000.0)
        val hit505 = series.hitAtX(plot, 505.5) as ChartHit.DayCell
        assertEquals(start.plusDays(505), hit505.day)
        assertEquals(ValueState.Missing, hit505.state)
        assertNull(hit505.numericValue)

        val hit123 = series.hitAtX(plot, 123.5) as ChartHit.DayCell
        assertEquals(start.plusDays(123), hit123.day)
        assertEquals(20.0, hit123.numericValue!!, epsDomain)
        assertEquals(hit123, reversedSeries.hitAtX(plot, 123.5))

        // Reduced domain includes 20 and 300, and no line crosses bin 40 or day 505 hole
        val redDom = series.reducedDomain(envs)!!
        assertTrue(redDom.low <= 20.0)
        assertTrue(redDom.high >= 300.0)
        val segs = series.reducedMeanLineSegments(envs)
        assertTrue(segs.none { seg -> seg.contains(40) })
        assertTrue(segs.none { seg -> seg.contains(49) && seg.contains(50) })
        assertTrue(segs.none { seg -> seg.contains(50) && seg.contains(51) })

        // Production buildChartSeries + PreparedPointListChart 1,000-day check (`P2 #5 & #6`)
        val rawPts = records.mapNotNull { c ->
            c.state.numericValue?.let { CoreRead.Point(c.day.toString(), it) }
        }
        val rawHistory = records.mapNotNull { c ->
            c.state.numericValue?.let { c.day to it }
        }
        val anchor = endExcl.minusDays(1)
        val prodSeries = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Hrv,
            range = GooseChartRange.ALL,
            anchorDate = anchor,
            zone = ZoneId.of("UTC"),
            revision = 1L,
            rawPoints = rawPts,
            rawHistory = rawHistory,
        )
        val prodAdapter = PreparedPointListChart(prodSeries.points)
        val minBucketIdx = prodSeries.points.indexOfFirst { it.min == 20.0 }
        val maxBucketIdx = prodSeries.points.indexOfFirst { it.max == 300.0 }
        assertTrue(minBucketIdx >= 0)
        assertTrue(maxBucketIdx >= 0)
        val minHit = prodAdapter.hitAtCanonicalIndex(minBucketIdx) as ChartHit.BucketCell
        val maxHit = prodAdapter.hitAtCanonicalIndex(maxBucketIdx) as ChartHit.BucketCell
        assertEquals("Min extremum date must be interior day 123, not bucket endpoint", start.plusDays(123), minHit.minDay)
        assertEquals("Max extremum date must be interior day 877, not bucket endpoint", start.plusDays(877), maxHit.maxDay)

        // Line segments must break across the bucket containing missing day 505 and the 10-day hole
        val gap505BucketIdx = prodSeries.points.indexOfFirst { pt ->
            val d1 = pt.day ?: return@indexOfFirst false
            val d2 = pt.endDay ?: return@indexOfFirst false
            val day505 = start.plusDays(505)
            !day505.isBefore(d1) && !day505.isAfter(d2)
        }
        assertTrue(gap505BucketIdx >= 0)
        assertTrue(prodSeries.points[gap505BucketIdx].hasInternalGap)
        val prodSegs = GooseChartMath.lineSegmentIndices(prodSeries.points)
        assertTrue(prodSegs.none { seg -> seg.contains(gap505BucketIdx) && seg.size > 1 })

        // Canonical daily series preserves exact 1,000-day cells & missing day 505 hit
        val canonical = prodSeries.canonicalDaily!!
        assertEquals(1000, canonical.cells.size)
        val canonical505 = canonical.hitAtX(PlotX(0.0, 1000.0), 505.5) as ChartHit.DayCell
        assertEquals(start.plusDays(505), canonical505.day)
        assertEquals(ValueState.Missing, canonical505.state)

        // Window stats must be computed from underlying raw days (exact min/max/avg)
        assertEquals(20.0, prodSeries.windowStats!!.min, epsDomain)
        assertEquals(300.0, prodSeries.windowStats!!.max, epsDomain)
        assertEquals(989, prodSeries.windowStats!!.count)
        val expectedRawAvg = rawHistory.map { it.second }.average()
        assertEquals(expectedRawAvg, prodSeries.windowStats!!.avg, 1e-6)
    }

    @Test
    fun c10_liveBucketedScrubOverMissingDayInMonthlyAllBucketResolvesToMissing() {
        // Residual P2 #5: Multi-year ALL series produces monthly buckets.
        // July 2025 is partially populated (30 of 31 days; 2025-07-15 is missing).
        val start = LocalDate.of(2025, 1, 1)
        val anchor = LocalDate.of(2026, 2, 15)
        val missingDay = LocalDate.of(2025, 7, 15)

        val rawHistory = ArrayList<Pair<LocalDate, Double>>()
        var d = start
        while (!d.isAfter(anchor)) {
            if (d != missingDay) {
                rawHistory.add(d to (62.0 + (d.dayOfMonth % 7)))
            }
            d = d.plusDays(1)
        }
        val rawPts = rawHistory.map { (day, v) -> CoreRead.Point(day.toString(), v) }

        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Hrv,
            range = GooseChartRange.ALL,
            anchorDate = anchor,
            zone = ZoneId.of("UTC"),
            revision = 1L,
            rawPoints = rawPts,
            rawHistory = rawHistory,
        )
        assertTrue("ALL horizon over 411 days should produce bucketed monthly points", series.isBucketedAggregate)
        val julyBucketIdx = series.points.indexOfFirst {
            it.day == LocalDate.of(2025, 7, 1) && it.endDay == LocalDate.of(2025, 7, 31)
        }
        assertTrue("Expected July 2025 monthly bucket", julyBucketIdx > 0)
        val julyBucket = series.points[julyBucketIdx]
        assertEquals(30, julyBucket.observedDays)
        assertEquals(31, julyBucket.expectedDays)
        assertNotNull(julyBucket.value)

        val canonical = series.canonicalDaily!!
        val adapter = PreparedPointListChart(series.points, canonical)
        val plot = PlotX(0.0, canonical.cells.size.toDouble())
        val missingIdx = java.time.temporal.ChronoUnit.DAYS.between(start, missingDay).toInt()

        // Direct hitAtX on missing day 2025-07-15 inside populated July bucket MUST resolve to Missing
        // while keeping canonicalIndex in the bucket coordinate system (`0 until canonicalCount`).
        val missingHit = adapter.hitAtX(plot, missingIdx + 0.5)
        assertTrue("Expected DayCell(Missing) on missing day inside monthly bucket, got $missingHit", missingHit is ChartHit.DayCell)
        missingHit as ChartHit.DayCell
        assertEquals(missingDay, missingHit.day)
        assertEquals(julyBucketIdx, missingHit.canonicalIndex)
        assertEquals(ValueState.Missing, missingHit.state)
        assertTrue(missingHit.isGap)
        assertNull("Missing calendar day must NEVER return populated bucket mean", missingHit.numericValue)

        // Live ScrubArbiter drag onto the missing day produces Missing with null numericValue
        val key = series.datasetKey
        var scrub = ChartScrubState(key)
        scrub = ScrubArbiter.reduce(scrub, ScrubEvent.Down(key, 1L, missingIdx - 10.0, 20.0), adapter, plot, 8.0).state
        scrub = ScrubArbiter.reduce(scrub, ScrubEvent.Move(key, 1L, missingIdx + 0.5, 20.0), adapter, plot, 8.0).state
        assertTrue(scrub.isDragging)
        val dragHit = scrub.activeHit as ChartHit.DayCell
        assertEquals(missingDay, dragHit.day)
        assertEquals(julyBucketIdx, dragHit.canonicalIndex)
        assertEquals(ValueState.Missing, dragHit.state)
        assertNull(dragHit.numericValue)

        // Accessibility SelectPrevious / SelectNext from the missing-day hit must step across
        // adjacent buckets (June 2025 / August 2025), never clamping to the terminal Feb 2026 bucket.
        val pinnedMissing = ScrubArbiter.reduce(
            ScrubArbiter.reduce(ChartScrubState(key), ScrubEvent.Down(key, 2L, missingIdx + 0.5, 20.0), adapter, plot, 8.0).state,
            ScrubEvent.Up(key, 2L, missingIdx + 0.5, 20.0),
            adapter,
            plot,
            8.0,
        ).state
        assertTrue(pinnedMissing.isPinned)
        assertEquals(missingDay, (pinnedMissing.activeHit as ChartHit.DayCell).day)

        val prevState = ScrubArbiter.reduce(pinnedMissing, ScrubEvent.SelectPrevious(key), adapter, plot, 8.0).state
        assertTrue(prevState.isPinned)
        val prevBucket = prevState.activeHit as ChartHit.BucketCell
        assertEquals("SelectPrevious must step backward to June 2025 bucket", julyBucketIdx - 1, prevBucket.bucketIndex)
        assertEquals(LocalDate.of(2025, 6, 1), prevBucket.startDay)
        assertEquals(LocalDate.of(2025, 6, 30), prevBucket.endDay)

        val nextState = ScrubArbiter.reduce(pinnedMissing, ScrubEvent.SelectNext(key), adapter, plot, 8.0).state
        assertTrue(nextState.isPinned)
        val nextBucket = nextState.activeHit as ChartHit.BucketCell
        assertEquals("SelectNext must step forward to August 2025 bucket", julyBucketIdx + 1, nextBucket.bucketIndex)
        assertEquals(LocalDate.of(2025, 8, 1), nextBucket.startDay)
        assertEquals(LocalDate.of(2025, 8, 31), nextBucket.endDay)

        // Adjacent observed days in the SAME July 2025 monthly bucket resolve to the populated BucketCell
        for (adjOffset in listOf(missingIdx - 1, missingIdx + 1)) {
            val adjHit = adapter.hitAtX(plot, adjOffset + 0.5)
            assertTrue("Expected BucketCell on observed day inside July bucket, got $adjHit", adjHit is ChartHit.BucketCell)
            adjHit as ChartHit.BucketCell
            assertEquals(LocalDate.of(2025, 7, 1), adjHit.startDay)
            assertEquals(LocalDate.of(2025, 7, 31), adjHit.endDay)
            assertEquals(30, adjHit.observedDays)
            assertEquals(31, adjHit.expectedDays)
            assertEquals(julyBucket.value!!, adjHit.mean!!, epsDomain)
        }
    }

    // =========================================================================
    // C11 — scrubStateResetsByIdentityAndHonorsDirectionLock
    // =========================================================================
    @Test
    fun c11_scrubStateResetsByIdentityAndHonorsDirectionLock() {
        val baseKey = DatasetKey("strap-A", "hrv", "2026-11-24:7D", "UTC", 1L)
        val start = LocalDate.of(2026, 11, 18)
        val prepared = PreparedDailySeries.prepare(
            window = DayWindow(start, start.plusDays(7)),
            records = listOf(
                DailyCell(start.plusDays(0), ValueState.Measured(55.0)),
                DailyCell(start.plusDays(1), ValueState.Measured(60.0)),
                // day 2 is Missing gap
                DailyCell(start.plusDays(3), ValueState.Measured(65.0)),
                DailyCell(start.plusDays(4), ValueState.Measured(70.0)),
            ),
        )
        val plot = PlotX(0.0, 70.0)
        val slop = 8.0
        var state = ChartScrubState(baseKey)

        // 1. Tap measured day 0 (x=5) -> Pinned; same-cell tap -> Idle; tap gap day 2 (x=25) -> Pinned(Gap)
        state = ScrubArbiter.reduce(state, ScrubEvent.Down(baseKey, 1L, 5.0, 20.0), prepared, plot, slop).state
        state = ScrubArbiter.reduce(state, ScrubEvent.Up(baseKey, 1L, 5.0, 20.0), prepared, plot, slop).state
        assertTrue(state.mode is ScrubMode.Pinned)
        assertEquals(0, ((state.mode as ScrubMode.Pinned).hit as ChartHit.DayCell).canonicalIndex)

        state = ScrubArbiter.reduce(state, ScrubEvent.Down(baseKey, 2L, 5.0, 20.0), prepared, plot, slop).state
        state = ScrubArbiter.reduce(state, ScrubEvent.Up(baseKey, 2L, 5.0, 20.0), prepared, plot, slop).state
        assertEquals(ScrubMode.Idle, state.mode)

        state = ScrubArbiter.reduce(state, ScrubEvent.Down(baseKey, 3L, 25.0, 20.0), prepared, plot, slop).state
        state = ScrubArbiter.reduce(state, ScrubEvent.Up(baseKey, 3L, 25.0, 20.0), prepared, plot, slop).state
        assertTrue(state.mode is ScrubMode.Pinned)
        val gapPin = (state.mode as ScrubMode.Pinned).hit
        assertTrue(gapPin.isGap)
        assertNull(gapPin.numericValue)

        // 2. Vertical drag Down(20,20), Move(23,29) -> Vertical, consume=false; Up restores earlier pin
        state = ScrubArbiter.reduce(state, ScrubEvent.Down(baseKey, 4L, 20.0, 20.0), prepared, plot, slop).state
        val vertRed = ScrubArbiter.reduce(state, ScrubEvent.Move(baseKey, 4L, 23.0, 29.0), prepared, plot, slop)
        assertTrue(vertRed.state.mode is ScrubMode.Vertical)
        assertFalse(vertRed.consumeHorizontalChange)
        state = ScrubArbiter.reduce(vertRed.state, ScrubEvent.Up(baseKey, 4L, 23.0, 29.0), prepared, plot, slop).state
        assertTrue(state.mode is ScrubMode.Pinned)
        assertEquals(gapPin, (state.mode as ScrubMode.Pinned).hit)

        // 2b. Production adapter-exit settlement (`P2 #7`): breaking pointer loop on ScrubMode.Vertical
        // invokes settleGestureExitIfNeeded -> Cancel settles Vertical cleanly back to Pinned (or Idle)
        val holder = GooseScrubStateHolder(baseKey)
        holder.dispatch(ScrubEvent.PinHit(baseKey, gapPin), prepared, plot, slop)
        assertTrue(holder.state.isPinned)
        val gidVert = holder.nextGesture()
        holder.dispatch(ScrubEvent.Down(baseKey, gidVert, 20.0, 20.0), prepared, plot, slop)
        val moveVert = holder.dispatch(ScrubEvent.Move(baseKey, gidVert, 23.0, 29.0), prepared, plot, slop)
        assertTrue(moveVert.state.mode is ScrubMode.Vertical)
        assertFalse(moveVert.state.isPinned)
        // Adapter breaks loop and runs finally -> settleGestureExitIfNeeded
        settleGestureExitIfNeeded(holder, baseKey, gidVert, prepared, plot, slop, preservePinOnDragRelease = true)
        assertTrue("Vertical exit must settle back to Pinned so Back clears pin", holder.state.isPinned)
        assertEquals(gapPin, holder.state.activeHit)

        val idleHolder = GooseScrubStateHolder(baseKey)
        val gidIdleVert = idleHolder.nextGesture()
        idleHolder.dispatch(ScrubEvent.Down(baseKey, gidIdleVert, 20.0, 20.0), prepared, plot, slop)
        idleHolder.dispatch(ScrubEvent.Move(baseKey, gidIdleVert, 23.0, 29.0), prepared, plot, slop)
        assertTrue(idleHolder.state.mode is ScrubMode.Vertical)
        settleGestureExitIfNeeded(idleHolder, baseKey, gidIdleVert, prepared, plot, slop, preservePinOnDragRelease = true)
        assertEquals(ScrubMode.Idle, idleHolder.state.mode)
        assertNull(idleHolder.state.activeHit)

        // 3. Horizontal drag Down(20,20), Move(29,23) -> Dragging, consume=true; Move(31,80) stays horizontal; Up -> Idle
        state = ScrubArbiter.reduce(state, ScrubEvent.Down(baseKey, 5L, 20.0, 20.0), prepared, plot, slop).state
        val horizRed = ScrubArbiter.reduce(state, ScrubEvent.Move(baseKey, 5L, 29.0, 23.0), prepared, plot, slop)
        assertTrue(horizRed.state.mode is ScrubMode.Dragging)
        assertTrue(horizRed.consumeHorizontalChange)
        val driftRed = ScrubArbiter.reduce(horizRed.state, ScrubEvent.Move(baseKey, 5L, 31.0, 80.0), prepared, plot, slop)
        assertTrue(driftRed.state.mode is ScrubMode.Dragging)
        assertTrue(driftRed.consumeHorizontalChange)
        state = ScrubArbiter.reduce(driftRed.state, ScrubEvent.Up(baseKey, 5L, 31.0, 80.0), prepared, plot, slop).state
        assertEquals(ScrubMode.Idle, state.mode)

        // 4. Exact diagonal tie Down(20,20), Move(29,29) -> Vertical
        state = ScrubArbiter.reduce(state, ScrubEvent.Down(baseKey, 6L, 20.0, 20.0), prepared, plot, slop).state
        val tieRed = ScrubArbiter.reduce(state, ScrubEvent.Move(baseKey, 6L, 29.0, 29.0), prepared, plot, slop)
        assertTrue(tieRed.state.mode is ScrubMode.Vertical)
        assertFalse(tieRed.consumeHorizontalChange)

        // 5. DatasetChanged across every identity field resets both Pinned and Dragging to Idle; same key preserves
        val changedKeys = listOf(
            baseKey.copy(windowKey = "2026-11-25:7D"),
            baseKey.copy(windowKey = "2026-11-24:30D"),
            baseKey.copy(metricKey = "rhr"),
            baseKey.copy(sourceIdentity = "strap-B"),
            baseKey.copy(zoneId = "America/New_York"),
            baseKey.copy(revision = 2L),
        )
        for (newKey in changedKeys) {
            val pinnedState = ChartScrubState(baseKey, ScrubMode.Pinned(prepared.hitAtCanonicalIndex(0)!!))
            assertEquals(ScrubMode.Idle, ScrubArbiter.reduce(pinnedState, ScrubEvent.DatasetChanged(newKey), prepared, plot, slop).state.mode)

            val draggingState = ChartScrubState(baseKey, ScrubMode.Dragging(prepared.hitAtCanonicalIndex(0)!!, null, false, 99L))
            val reset = ScrubArbiter.reduce(draggingState, ScrubEvent.DatasetChanged(newKey), prepared, plot, slop).state
            assertEquals(ScrubMode.Idle, reset.mode)
            assertEquals(newKey, reset.key)

            // 6. Stale Move/Up from old key/gesture after reset is ignored
            val afterStaleMove = ScrubArbiter.reduce(reset, ScrubEvent.Move(baseKey, 99L, 35.0, 20.0), prepared, plot, slop).state
            assertEquals(ScrubMode.Idle, afterStaleMove.mode)
            val afterStaleUp = ScrubArbiter.reduce(reset, ScrubEvent.Up(baseKey, 99L, 35.0, 20.0), prepared, plot, slop).state
            assertEquals(ScrubMode.Idle, afterStaleUp.mode)
        }
        val pinnedPreserved = ChartScrubState(baseKey, ScrubMode.Pinned(prepared.hitAtCanonicalIndex(0)!!))
        assertEquals(pinnedPreserved, ScrubArbiter.reduce(pinnedPreserved, ScrubEvent.DatasetChanged(baseKey), prepared, plot, slop).state)
    }

    // =========================================================================
    // C12 — baselineAndDeltaBelongToTheScrubbedDay
    // =========================================================================
    @Test
    fun c12_baselineAndDeltaBelongToTheScrubbedDay() {
        val baseMar4 = GooseBaselineMath.priorMeanSampleSd(listOf(50.0, 60.0, 70.0), minN = 3) as BaselineResult.Available
        assertEquals(60.0, baseMar4.center, epsDomain)
        assertEquals(10.0, baseMar4.sd!!, epsDomain)
        assertEquals(50.0, baseMar4.low, epsDomain)
        assertEquals(70.0, baseMar4.high, epsDomain)
        assertEquals(3, baseMar4.eligibleN)

        val dMar4 = GooseBaselineMath.evaluateDelta(ValueState.Measured(80.0), baseMar4, unit = "ms")
        assertEquals(20.0, dMar4.absoluteDelta!!, epsDomain)
        assertEquals(100.0 / 3.0, dMar4.relativeDeltaPct!!, epsDomain)
        assertEquals(2.0, dMar4.zScore!!, epsDomain)

        // March 5 uses its own authoritative baseline (center=70, SD=5, n=3)
        val baseMar5 = BaselineResult.Available(BaselineMethod.MEAN_SAMPLE_SD, 70.0, 65.0, 75.0, 5.0, 3, "30D")
        val dMar5 = GooseBaselineMath.evaluateDelta(ValueState.Measured(90.0), baseMar5, unit = "ms")
        assertEquals(20.0, dMar5.absoluteDelta!!, epsDomain)
        assertEquals(4.0, dMar5.zScore!!, epsDomain)

        // Abstains below minN=3
        val abstained = GooseBaselineMath.priorMeanSampleSd(listOf(50.0, 60.0), minN = 3)
        assertTrue(abstained is BaselineResult.Abstained)
        val dAbstained = GooseBaselineMath.evaluateDelta(ValueState.Measured(80.0), abstained, unit = "ms")
        assertNull(dAbstained.absoluteDelta)
        assertNull(dAbstained.zScore)
        assertNull(dAbstained.bandLabel)

        // Non-scorable cells produce no metric delta
        listOf(
            ValueState.Missing,
            ValueState.Unscored,
            ValueState.Excluded(ExclusionReason.OFF_WRIST),
            ValueState.Invalid,
        ).forEach { st ->
            val r = GooseBaselineMath.evaluateDelta(st, baseMar4, unit = "ms")
            assertNull(r.absoluteDelta)
            assertNull(r.zScore)
        }

        // SD = 0 -> flat band [60, 60], delta = 20, z = null (never Infinity)
        val flatBase = GooseBaselineMath.priorMeanSampleSd(listOf(60.0, 60.0, 60.0), minN = 3) as BaselineResult.Available
        assertEquals(60.0, flatBase.low, epsDomain)
        assertEquals(60.0, flatBase.high, epsDomain)
        val dFlat = GooseBaselineMath.evaluateDelta(ValueState.Measured(80.0), flatBase, unit = "ms")
        assertEquals(20.0, dFlat.absoluteDelta!!, epsDomain)
        assertNull(dFlat.zScore)

        // Center = 0 -> null relativeDelta, valid absoluteDelta
        val zeroCenter = BaselineResult.Available(BaselineMethod.MEAN_SAMPLE_SD, 0.0, -1.0, 1.0, 1.0, 5, "30D")
        val dZero = GooseBaselineMath.evaluateDelta(ValueState.Measured(0.5), zeroCenter, unit = "°C")
        assertEquals(0.5, dZero.absoluteDelta!!, epsDomain)
        assertNull(dZero.relativeDeltaPct)

        // Quartile baseline honestly labelled P25–P75, never ±1σ
        val qBase = GooseBaselineMath.quartileBand(center = 60.0, p25 = 55.0, p75 = 65.0, eligibleN = 14)
        val dQ = GooseBaselineMath.evaluateDelta(ValueState.Measured(70.0), qBase, unit = "ms")
        assertEquals("P25–P75", dQ.bandLabel)
        assertNotEquals("±1σ", dQ.bandLabel)

        // Recovery uses percentage points ("pp")
        val dRec = GooseBaselineMath.evaluateDelta(ValueState.Measured(78.0), baseMar4, unit = "%", isPercentagePoints = true)
        assertEquals("pp", dRec.unit)
    }

    // =========================================================================
    // C13 — workoutZonesAndHrrMarkersShareAnAuthoritativeTimeAxis
    // =========================================================================
    @Test
    fun c13_workoutZonesAndHrrMarkersShareAnAuthoritativeTimeAxis() {
        val activeWin = EpochWindow(1000L, 1120L)
        val plot = PlotX(0.0, 300.0)
        val maxHr = 200

        // Supported active intervals [1000,1060)=100 (Z1), [1060,1120)=160 (Z4)
        val secs = WorkoutZoneMath.computeActiveZoneExposureSeconds(
            intervals = listOf(
                GooseWorkoutHrMath.SupportedHrInterval(1000L, 1060L, 100.0),
                GooseWorkoutHrMath.SupportedHrInterval(1060L, 1120L, 160.0),
                // Post-stop interval MUST NOT be counted as active exposure
                GooseWorkoutHrMath.SupportedHrInterval(1120L, 1180L, 150.0),
            ),
            activeWindow = activeWin,
            maxHr = maxHr,
        )
        assertEquals(60L, secs[0])
        assertEquals(0L, secs[1])
        assertEquals(0L, secs[2])
        assertEquals(60L, secs[3])
        assertEquals(0L, secs[4])
        assertEquals(120L, secs.sum())

        // 30-second active fixture cannot exceed 30 seconds
        val shortSecs = WorkoutZoneMath.computeActiveZoneExposureSeconds(
            intervals = listOf(GooseWorkoutHrMath.SupportedHrInterval(1000L, 1300L, 160.0)),
            activeWindow = EpochWindow(1000L, 1030L),
            maxHr = maxHr,
        )
        assertEquals(30L, shortSecs.sum())

        // Authoritative HRR-60s geometry on [1000, 1180]
        val hrr = GooseWorkoutHrMath.buildHrrGeometry(
            activeStartTs = 1000L,
            cessationTs = 1120L,
            postTailS = 60L,
            isAuthoritativeCessation = true,
            hrr60Bpm = 30.0,
            hrrEndHr = 150.0,
            refusal = null,
        )
        assertTrue(hrr.isMeasured)
        assertEquals(200.0, plot.xForU(hrr.cessationFraction), epsPx)
        assertEquals(300.0, plot.xForU(hrr.post60Fraction), epsPx)
        assertEquals(30.0, hrr.measuredDropBpm!!, epsDomain)
        assertEquals(120.0, hrr.post60HrBpm!!, epsDomain)

        // All 8 Strict60Refusal cases map to exact non-empty tags and never claim measured numeric HRR
        for (ref in HeartRateRecovery.Strict60Refusal.entries) {
            val refused = GooseWorkoutHrMath.buildHrrGeometry(
                activeStartTs = 1000L,
                cessationTs = 1120L,
                postTailS = 60L,
                isAuthoritativeCessation = ref != HeartRateRecovery.Strict60Refusal.NON_AUTHORITATIVE_CESSATION,
                hrr60Bpm = null,
                hrrEndHr = null,
                refusal = ref,
            )
            assertFalse(refused.isMeasured)
            assertNull(refused.measuredDropBpm)
            assertNotNull(refused.refusalTag)
            assertTrue(refused.statusLabel.contains(refused.refusalTag!!))
        }

        // Timestamp-space gap splitting: maxJoinGapS=60 -> 60 joins, 61 splits regardless of 600s vs 86400s viewport
        for (dur in listOf(600L, 86_400L)) {
            val win = EpochWindow(1000L, 1000L + dur)
            val joined = PreparedTimedSeries.prepare(
                window = win,
                rawSamples = listOf(TimedDatum(1000L, 140.0), TimedDatum(1060L, 142.0)),
                gapPolicy = GapPolicy(maxJoinGapS = 60L, snapToleranceS = 10L),
            )
            assertEquals("dt=60 must join on dur=$dur", 1, joined.components.size)

            val split = PreparedTimedSeries.prepare(
                window = win,
                rawSamples = listOf(TimedDatum(1000L, 140.0), TimedDatum(1061L, 142.0)),
                gapPolicy = GapPolicy(maxJoinGapS = 60L, snapToleranceS = 10L),
            )
            assertEquals("dt=61 must split on dur=$dur", 2, split.components.size)
        }

        // P1 #1 — Authoritative W5.5 6-entry [Z0..Z5] contract & %HRR vs %HRmax consistency
        val authoritativeEffort = EffortScore.EffortResult(
            recipeId = EffortScore.EFFORT_RECIPE_ID,
            value = 12.4,
            refusal = null,
            load = 18.0,
            hrMax = 200.0,
            hrMaxSource = "override",
            restingHR = 60.0,
            restingHRSource = "daily",
            samplesTotal = 1800,
            samplesDistinct = 1800,
            samplesUsed = 1800,
            rejectedKnown = 0,
            excludedUnknown = 0,
            ungatedSamples = 0,
            rejected = emptyMap(),
            uncountedLowIntensity = 0,
            creditedSeconds = 1800L,
            coveredSeconds = 1800L,
            windowSeconds = 1800L,
            creditedMinutes = 30.0,
            coveredMinutes = 30.0,
            gapCount = 0,
            uncreditedGapSeconds = 0L,
            uncreditedGapMinutes = 0.0,
            coverage = 1.0,
            lowCoverage = false,
            zoneScheme = EffortScore.ZoneScheme.HRR50.raw,
            zoneSeconds = listOf(720L, 300L, 360L, 240L, 120L, 60L),
            zoneMinutes = listOf(12.0, 5.0, 6.0, 4.0, 2.0, 1.0),
        )
        val resolved = WorkoutZoneMath.resolveZoneBreakdown(
            effort = authoritativeEffort,
            fallbackSamples = listOf(TimedDatum(1000L, 175.0), TimedDatum(1120L, 175.0)),
            activeWindow = activeWin,
            fallbackMaxHr = 190,
        )
        assertTrue(resolved.isAuthoritative)
        assertTrue(resolved.zoneModel.isHrr)
        assertEquals(12.0, resolved.z0Minutes!!, epsDomain)
        assertEquals(5, resolved.slices.size)
        // Indices 1..5 map explicitly to Z1..Z5 (never Z0..Z4 and never chart-sample fallback)
        assertEquals(listOf(5.0, 6.0, 4.0, 2.0, 1.0), resolved.slices.map { it.minutes })
        assertTrue(resolved.slices.first().rangeLabel.contains("HRR"))

        // HRmax=200 / RHR=60 -> reserve=140 -> Z1=[130,144), Z2=[144,158), Z3=[158,172)
        // 140 bpm is Z1 under W5.5 HRR50, whereas legacy %HRmax classifies 140 bpm as Z3 (70%).
        val bands = GooseWorkoutHrMath.zoneBands(resolved.zoneModel)
        assertEquals(130.0, bands[0].lowBpm, epsDomain)
        assertEquals(144.0, bands[0].highBpm, epsDomain)
        assertEquals(186.0, bands[4].lowBpm, epsDomain)
        assertEquals(1, GooseWorkoutHrMath.zoneForBpm(140.0, resolved.zoneModel))
        assertEquals(3, GooseWorkoutHrMath.zoneForBpm(140.0, 200))
        val hudTag = GooseWorkoutHrMath.intensityTag(140.0, resolved.zoneModel)
        assertTrue("Expected Z1 HRR tag, got $hudTag", hudTag.startsWith("Z1") && hudTag.contains("% HRR"))

        // Authoritative refusal with null zoneMinutes must NOT substitute chart-sample estimates
        val refusedEffort = authoritativeEffort.copy(
            value = null,
            refusal = EffortScore.Refusal.INVALID_RESERVE,
            zoneSeconds = null,
            zoneMinutes = null,
        )
        val refusedResolved = WorkoutZoneMath.resolveZoneBreakdown(
            effort = refusedEffort,
            fallbackSamples = listOf(TimedDatum(1000L, 175.0), TimedDatum(1120L, 175.0)),
            activeWindow = activeWin,
            fallbackMaxHr = 200,
        )
        assertTrue(refusedResolved.isAuthoritative)
        assertTrue(refusedResolved.slices.isEmpty())
        assertEquals("Heart rate range not set", refusedResolved.refusalTag)
    }

    // =========================================================================
    // A secondary axis reserves a left gutter; drawing and scrubbing share the shifted plot
    // =========================================================================
    @Test
    fun secondaryAxisGutterShiftsThePlotAndTheScrubMapping() {
        val fourDp = 7f
        val rightGutter = 73.5f
        val bare = computePlotHorizontalBounds(totalWidthPx = 600f, secTickMaxWidthPx = 0f, fourDpPx = fourDp, rightGutterPx = rightGutter)
        assertEquals("no secondary axis, no gutter", 0.0, bare.leftPx, epsPx)
        assertEquals(526.5, bare.rightPx, epsPx)

        val secTickWidth = 61.4f
        val plot = computePlotHorizontalBounds(600f, secTickWidth, fourDp, rightGutter)
        assertTrue("the plot starts past the widest secondary tick and its 4 dp gap", plot.leftPx >= secTickWidth + fourDp)
        assertEquals("the gutter lands on a whole pixel so the padded layers and the scrub agree", 69.0, plot.leftPx, epsPx)
        assertEquals(526.5, plot.rightPx, epsPx)

        val points = (0 until 7).map { i -> ChartPoint(xKey = "d$i", xFraction = (i + 0.5) / 7.0, value = 50.0 + i) }
        val prepared = PreparedPointListChart(points)
        fun index(x: Double) = (prepared.hitAtX(plot, x) as ChartHit.DayCell).canonicalIndex
        assertEquals(0, index(plot.leftPx))
        assertEquals(points.lastIndex, index(plot.rightPx))
        assertEquals("the first bar's slot begins at the plot edge, right of the labels", 0, index(plot.leftPx + plot.widthPx / 7.0 - 0.5))
        assertEquals("a touch on the tick labels selects nothing", ChartHit.OutsidePlot, prepared.hitAtX(plot, plot.leftPx - 1.0))
        assertTrue("a chart narrower than its gutters keeps a valid plot", computePlotHorizontalBounds(40f, secTickWidth, fourDp, rightGutter).isValid)
    }

    @Test
    fun xAxisLabelsKeepAGapAndTheFirstAndLastWin() {
        val gap = 14f
        fun spans(vararg lefts: Float) = lefts.map { it to 80f }
        assertEquals("labels with room all stay", listOf(0, 1, 2), nonCollidingTickIndices(spans(0f, 100f, 200f), gap))
        assertEquals("a label inside the gap of the one before it is dropped", listOf(0, 2), nonCollidingTickIndices(spans(0f, 90f, 200f), gap))
        // Recovery 14D at 1.3x: Nov 23, Nov 26, Nov 30, Dec 3, Dec 6. The newest date stays; Dec 3 gives way to it.
        assertEquals(listOf(0, 2, 4), nonCollidingTickIndices(spans(0f, 86f, 220f, 331f, 424f), gap))
        assertEquals("the last label never removes the first", listOf(0), nonCollidingTickIndices(spans(0f, 40f), gap))
        assertEquals(listOf(0), nonCollidingTickIndices(spans(0f), gap))
        assertEquals(emptyList<Int>(), nonCollidingTickIndices(emptyList(), gap))
    }
}
