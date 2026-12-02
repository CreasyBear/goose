package com.noop.ui.goose

import com.noop.analytics.ChargeTermBaselineProvenance
import com.noop.analytics.ChargeTermProvenance
import com.noop.analytics.ChargeTermSensitivity
import com.noop.analytics.EffortScore
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class GooseTodayDrilldownUiTest {

    @Test
    fun todayQuietMeterDeltas_computeReal7dSleepAndStrainDeltas() {
        val day = CoreRead.Day(
            day = "2026-11-26",
            charge = 78.0,
            effort = 60.0, // 12.6 on 0..21 scale
            rest = 92.0,
            sleepMinutes = 465.0,
            deepMinutes = 95.0,
            remMinutes = 110.0,
            lightMinutes = 260.0,
            efficiency = 91.0,
            restingHr = 49,
            hrv = 74.0,
            respRate = 14.4,
            spo2 = 98.0,
            skinTempDev = 0.1,
            steps = 8400,
        )
        val baselines = mapOf(
            CoreRead.Metric.Rest to 85.0,
            CoreRead.Metric.Effort to 50.0, // 10.5 on 0..21 scale
        )
        val deltas = formatTodayQuietMeterDeltas(day, baselines)
        assertEquals("7D 85%", deltas.sleepBaselineLabel)
        assertEquals("+7% vs 7d", deltas.sleepDelta7d)
        assertEquals("7D 10.5", deltas.strainBaselineLabel)
        assertEquals("+2.1 vs 7d", deltas.strainDelta7d)

        val emptyDeltas = formatTodayQuietMeterDeltas(day, emptyMap())
        assertNull(emptyDeltas.sleepDelta7d)
        assertNull(emptyDeltas.strainDelta7d)

        // Hierarchical 1-row Body Load PK summary aggregates multiple logged doses into one calm Today row
        assertNull(buildTodayPkSummaryRow(emptyList(), null))
        val d1 = GoosePkActivityRowModel(
            doseId = "d1",
            compoundId = "caffeine",
            takenAtEpochSec = 1000L,
            colorRole = PkSeriesColorRole.entries.first(),
            title = "Caffeine",
            subtitle = "08:00 · 120 mg",
            anchoredTrailingValue = "18 mg now",
        )
        val d2 = d1.copy(doseId = "d2", compoundId = "creatine", title = "Creatine", takenAtEpochSec = 2000L)
        val withCarryover = buildTodayPkSummaryRow(listOf(d1, d2), "Caffeine 3.4–43 mg now")!!
        assertEquals("Body Load", withCarryover.title)
        assertEquals("2 logged · Caffeine 3.4–43 mg now", withCarryover.subtitle)
        assertEquals("2", withCarryover.trailingText)

        val namesOnly = buildTodayPkSummaryRow(listOf(d1, d2), null)!!
        assertEquals("2 logged · Caffeine, Creatine", namesOnly.subtitle)

        val carryoverOnly = buildTodayPkSummaryRow(emptyList(), "Caffeine 8 mg now")!!
        assertEquals("Active carryover · Caffeine 8 mg now", carryoverOnly.subtitle)
        assertEquals("24H LOAD", carryoverOnly.trailingText)
    }

    @Test
    fun intradayCardiacSummary_splitsSleepAndDayHrHonestly() {
        val night = CoreRead.Night(
            startTs = 1_000L,
            endTs = 2_000L,
            efficiency = 92.0,
            restingHr = 50,
            hrv = 70.0,
            edited = false,
            stages = emptyList(),
        )
        val hrPoints = listOf(
            CoreRead.HeartPoint(1_200L, 52.0),
            CoreRead.HeartPoint(1_800L, 48.0),
            CoreRead.HeartPoint(3_000L, 80.0),
            CoreRead.HeartPoint(3_600L, 140.0),
            CoreRead.HeartPoint(4_200L, Double.NaN),
        )
        val summary = computeIntradayCardiacSummary(hrPoints, night, restingHr = 49)
        assertEquals(50, summary.sleepHrBpm)
        assertEquals(110, summary.dayHrBpm)
        assertEquals(140, summary.peakBpm)
        assertEquals(49, summary.rhrBpm)
        assertTrue(summary.isSplitBySleep)
        assertEquals("DAY HR", summary.secondaryHrLabel)

        // Without night window, sleepHrBpm stays null and 2nd cell labels AVG HR (never DAY HR)
        val noNight = computeIntradayCardiacSummary(hrPoints, night = null, restingHr = null)
        assertNull(noNight.sleepHrBpm)
        assertEquals(80, noNight.dayHrBpm)
        assertEquals(140, noNight.peakBpm)
        assertNull(noNight.rhrBpm)
        assertFalse(noNight.isSplitBySleep)
        assertEquals("AVG HR", noNight.secondaryHrLabel)
    }

    @Test
    fun usualRangeBoundsAndProvenanceDrawerRows_formatCleanly() {
        assertEquals("52 ms", formatUsualRangeBound("hrv", 52.4))
        assertEquals("48 bpm", formatUsualRangeBound("rhr", 47.6))
        assertEquals("14.3 rpm", formatUsualRangeBound("resp", 14.32))
        assertEquals("86%", formatUsualRangeBound("sleep", 85.9))

        val term = ChargeTermProvenance(
            id = "hrv",
            unit = "ms",
            quality = "measured",
            qualityCode = 0,
            value = 74.0,
            baseline = ChargeTermBaselineProvenance(
                meanFold = 4.16,
                meanDisplay = 64.0,
                spread = 0.12,
                sigmaFold = 0.12,
                sigmaDisplayPlus = 8.0,
                domain = "ln",
                nightsUsed = 28,
                ageDays = 0,
                status = "ready",
            ),
            rawZ = 1.25,
            saturatedZ = 1.25,
            nominalWeight = 0.45,
            effectiveWeight = 0.45,
            sensitivity = ChargeTermSensitivity(plus1Sigma = 7.2, minus1Sigma = -7.8),
        )
        val rows = buildProvenanceDrawerRows(term)
        assertEquals(4, rows.size)
        assertEquals("BASELINE", rows[0].key)
        assertEquals("64 ± 8 ms", rows[0].value)
        assertEquals("28N · READY", rows[0].meta)
        assertEquals("Z-SCORE", rows[1].key)
        assertEquals("+1.25", rows[1].value)
        assertEquals("WT 0.45", rows[1].meta)
        assertEquals("±1σ IMPACT", rows[2].key)
        assertEquals("+7.2 / −7.8 pts", rows[2].value)
        assertEquals("INPUT", rows[3].key)
        assertEquals("MEASURED", rows[3].value)

        // Move C: inline 3-row contributor provenance (`Z`, `WT`, `±1σ IMPACT`) + metric drilldown routing
        val inlineRows = buildInlineContributorProvenanceRows(term)
        assertEquals(3, inlineRows.size)
        assertEquals("Z", inlineRows[0].key)
        assertEquals("+1.25", inlineRows[0].value)
        assertEquals("WT", inlineRows[1].key)
        assertEquals("0.45", inlineRows[1].value)
        assertEquals("28N · READY", inlineRows[1].meta)
        assertEquals("±1σ IMPACT", inlineRows[2].key)
        assertEquals("+7.2 / −7.8 pts", inlineRows[2].value)
        assertEquals(GooseMetricKey.SleepMinutes, metricKeyForContributorTerm("rest"))
        assertEquals(GooseMetricKey.Hrv, metricKeyForContributorTerm("hrv"))

        // Move D: Breathe biofeedback delta strip stays hidden < 30s and formats BPM + RMSSD >= 30s
        assertNull(formatBreatheBiofeedbackDelta(29L, 74, 66, 38.0, 52.0))
        assertEquals(
            "HR 74→66 bpm (-8)  ·  RMSSD 38→52 ms (+14)",
            formatBreatheBiofeedbackDelta(30L, 74, 66, 38.0, 52.0),
        )
    }

    @Test
    fun driverStripHeaderValue_updatesDynamicallyWhileScrubbing() {
        val vals = listOf(62.0, null, 75.4)
        val fmt: (Double) -> String = { "${Math.round(it)} ms" }

        val atRest = resolveDriverStripHeaderValue(vals, activeIdx = null, latestText = "75 ms", valueFormatter = fmt)
        assertEquals("75 ms", atRest.first)
        assertFalse(atRest.second)

        val activeMeasured = resolveDriverStripHeaderValue(vals, activeIdx = 0, latestText = "75 ms", valueFormatter = fmt)
        assertEquals("62 ms", activeMeasured.first)
        assertTrue(activeMeasured.second)

        val activeGap = resolveDriverStripHeaderValue(vals, activeIdx = 1, latestText = "75 ms", valueFormatter = fmt)
        assertEquals("—", activeGap.first)
        assertTrue(activeGap.second)
    }

    @Test
    fun strainTargetWindowAndSummary_computeRealMetrics() {
        val target = StrainTargetBand(10.0, 14.0, "Steady training load")
        val (lo, hi) = strainTargetWindowFractions(target)
        assertEquals(10f / 21f, lo, 0.001f)
        assertEquals(14f / 21f, hi, 0.001f)

        val workout = WorkoutRow(
            deviceId = "strap-1",
            startTs = 10_000L,
            endTs = 12_700L, // 45m
            sport = "Running",
            source = "manual",
            strain = 50.0, // 10.5 on 0..21 scale
            durationS = 2700.0,
        )
        val effort = EffortScore.EffortResult(
            recipeId = "v1",
            value = 60.0, // 12.6
            refusal = null,
            load = 120.0,
            hrMax = 190.0,
            hrMaxSource = "profile",
            restingHR = 50.0,
            restingHRSource = "night",
            samplesTotal = 1000,
            samplesDistinct = 1000,
            samplesUsed = 950,
            rejectedKnown = 0,
            excludedUnknown = 0,
            ungatedSamples = 0,
            rejected = emptyMap(),
            uncountedLowIntensity = 0,
            creditedSeconds = 5400L,
            coveredSeconds = 80000L,
            windowSeconds = 86400L,
            creditedMinutes = 90.0,
            coveredMinutes = 1333.0,
            gapCount = 0,
            uncreditedGapSeconds = 0L,
            uncreditedGapMinutes = 0.0,
            coverage = 0.93,
            lowCoverage = false,
            zoneScheme = "hrr50",
            zoneSeconds = null,
            zoneMinutes = null,
        )
        val summary = summarizeDayStrainMetrics(
            dayEffortScore = 60.0,
            dayEffortResult = effort,
            dayWorkouts = listOf(workout),
            zoneTotalMinutes = 70.0,
            target = target,
        )
        assertEquals("1h 30m", summary.activeDurationText)
        assertEquals("93% HR COV", summary.activeSubText)
        assertEquals("45m", summary.workoutDurationText)
        assertEquals("1 SESSION", summary.workoutSubText)
        assertEquals("10.5", summary.strainValueText)
        assertEquals("OF 12.6 DAY", summary.strainSubText)
    }

    @Test
    fun recoveryScrubSync_updatesBidirectionallyAcrossDragReleasePinAndUnpin() {
        val day4Hit = ChartHit.DayCell(LocalDate.of(2026, 11, 20), canonicalIndex = 4, state = ValueState.Measured(72.0))
        val day9Hit = ChartHit.DayCell(LocalDate.of(2026, 11, 25), canonicalIndex = 9, state = ValueState.Measured(81.0))

        // 1. Driver drag sets isPinned = false (never falsely pins Charge)
        var sync = RecoveryScrubSync()
        sync = reduceRecoverySyncFromMode(
            current = sync,
            origin = RecoveryScrubSource.DRIVERS,
            mode = ScrubMode.Dragging(day4Hit, previousPin = null, startedFromPin = false, gestureId = 1L),
            wasActiveInOrigin = false,
        )
        assertEquals(4, sync.activeIdx)
        assertEquals(RecoveryScrubSource.DRIVERS, sync.source)
        assertFalse(sync.isPinned)

        // Mirrored Dragging(-1L) observed on Charge is ignored (no feedback loop)
        val afterMirror = reduceRecoverySyncFromMode(
            current = sync,
            origin = RecoveryScrubSource.CHARGE,
            mode = ScrubMode.Dragging(day4Hit, previousPin = null, startedFromPin = false, gestureId = MIRROR_GESTURE_ID),
            wasActiveInOrigin = false,
        )
        assertEquals(sync, afterMirror)

        // 2. Driver drag release (Idle) clears shared sync cleanly
        val afterRelease = reduceRecoverySyncFromMode(
            current = sync,
            origin = RecoveryScrubSource.DRIVERS,
            mode = ScrubMode.Idle,
            wasActiveInOrigin = true,
        )
        assertNull(afterRelease.activeIdx)
        assertEquals(RecoveryScrubSource.NONE, afterRelease.source)
        assertFalse(afterRelease.isPinned)

        // 3. Driver pin -> same-day unpin (Idle) clears shared sync cleanly
        val pinnedDriver = reduceRecoverySyncFromMode(
            current = afterRelease,
            origin = RecoveryScrubSource.DRIVERS,
            mode = ScrubMode.Pinned(day4Hit),
            wasActiveInOrigin = false,
        )
        assertEquals(4, pinnedDriver.activeIdx)
        assertEquals(RecoveryScrubSource.DRIVERS, pinnedDriver.source)
        assertTrue(pinnedDriver.isPinned)

        val unpinnedDriver = reduceRecoverySyncFromMode(
            current = pinnedDriver,
            origin = RecoveryScrubSource.DRIVERS,
            mode = ScrubMode.Idle,
            wasActiveInOrigin = true,
        )
        assertNull(unpinnedDriver.activeIdx)
        assertEquals(RecoveryScrubSource.NONE, unpinnedDriver.source)

        // 4. Charge drag -> pin -> drag release / unpin clears both Charge and Drivers
        val draggedCharge = reduceRecoverySyncFromMode(
            current = unpinnedDriver,
            origin = RecoveryScrubSource.CHARGE,
            mode = ScrubMode.Dragging(day9Hit, previousPin = null, startedFromPin = false, gestureId = 2L),
            wasActiveInOrigin = false,
        )
        assertEquals(9, draggedCharge.activeIdx)
        assertEquals(RecoveryScrubSource.CHARGE, draggedCharge.source)
        assertFalse(draggedCharge.isPinned)

        // Idle on non-active Drivers does NOT clobber active Charge scrub
        val driversIdleNoop = reduceRecoverySyncFromMode(
            current = draggedCharge,
            origin = RecoveryScrubSource.DRIVERS,
            mode = ScrubMode.Idle,
            wasActiveInOrigin = false,
        )
        assertEquals(draggedCharge, driversIdleNoop)

        val releasedCharge = reduceRecoverySyncFromMode(
            current = draggedCharge,
            origin = RecoveryScrubSource.CHARGE,
            mode = ScrubMode.Idle,
            wasActiveInOrigin = true,
        )
        assertNull(releasedCharge.activeIdx)
        assertEquals(RecoveryScrubSource.NONE, releasedCharge.source)
        assertFalse(releasedCharge.isPinned)

        // 5. Same-day tap on sibling chart unpins: (CHARGE, 5, isPinned=true) + real Pinned(5) from DRIVERS -> Idle
        val day5Hit = ChartHit.DayCell(LocalDate.of(2026, 11, 21), canonicalIndex = 5, state = ValueState.Measured(76.0))
        val chargePinned5 = reduceRecoverySyncFromMode(
            current = releasedCharge,
            origin = RecoveryScrubSource.CHARGE,
            mode = ScrubMode.Pinned(day5Hit),
            wasActiveInOrigin = false,
        )
        assertEquals(5, chargePinned5.activeIdx)
        assertEquals(RecoveryScrubSource.CHARGE, chargePinned5.source)
        assertTrue(chargePinned5.isPinned)

        val siblingSameDayUnpin = reduceRecoverySyncFromMode(
            current = chargePinned5,
            origin = RecoveryScrubSource.DRIVERS,
            mode = ScrubMode.Pinned(day5Hit),
            wasActiveInOrigin = false,
        )
        assertNull(siblingSameDayUnpin.activeIdx)
        assertEquals(RecoveryScrubSource.NONE, siblingSameDayUnpin.source)
        assertFalse(siblingSameDayUnpin.isPinned)

        // 6. Pinned -> Pending(previousPin) -> Idle on mirrored chart clears shared sync cleanly
        val driverPinned5 = reduceRecoverySyncFromMode(
            current = siblingSameDayUnpin,
            origin = RecoveryScrubSource.DRIVERS,
            mode = ScrubMode.Pinned(day5Hit),
            wasActiveInOrigin = false,
        )
        val pendingMode = ScrubMode.Pending(downX = 10.0, downY = 10.0, downMs = 1L, previousPin = day5Hit, gestureId = 7L)
        assertTrue(isActiveOrPinnedPending(pendingMode))
        val afterPending = reduceRecoverySyncFromMode(
            current = driverPinned5,
            origin = RecoveryScrubSource.CHARGE,
            mode = pendingMode,
            wasActiveInOrigin = true,
        )
        assertEquals(driverPinned5, afterPending)
        val afterUnpinIdle = reduceRecoverySyncFromMode(
            current = afterPending,
            origin = RecoveryScrubSource.CHARGE,
            mode = ScrubMode.Idle,
            wasActiveInOrigin = isActiveOrPinnedPending(pendingMode),
        )
        assertNull(afterUnpinIdle.activeIdx)
        assertEquals(RecoveryScrubSource.NONE, afterUnpinIdle.source)
        assertFalse(afterUnpinIdle.isPinned)

        // 7. Vertical scroll or outside-plot cancel restoration preserves mirrored pin without desync
        val verticalMode = ScrubMode.Vertical(previousPin = day5Hit, gestureId = 8L)
        val restoredPinned5 = ScrubMode.Pinned(day5Hit)
        assertTrue(isRestoredSamePin(verticalMode, restoredPinned5))
        assertTrue(isRestoredSamePin(pendingMode, restoredPinned5))
        assertFalse(isRestoredSamePin(ScrubMode.Idle, restoredPinned5))

        val afterVerticalRestore = reduceRecoverySyncFromMode(
            current = driverPinned5,
            origin = RecoveryScrubSource.CHARGE,
            mode = restoredPinned5,
            wasActiveInOrigin = false,
            restoredSamePin = isRestoredSamePin(verticalMode, restoredPinned5),
        )
        assertEquals(driverPinned5, afterVerticalRestore)

        val afterOutsidePlotRestore = reduceRecoverySyncFromMode(
            current = driverPinned5,
            origin = RecoveryScrubSource.CHARGE,
            mode = restoredPinned5,
            wasActiveInOrigin = true,
            restoredSamePin = isRestoredSamePin(pendingMode, restoredPinned5),
        )
        assertEquals(driverPinned5, afterOutsidePlotRestore)

        // 8. Pending from Idle NEVER dismisses chargeScrubHolder when scrubSync.activeIdx == null
        val idleSync = RecoveryScrubSync()
        val freshPending = ScrubMode.Pending(downX = 12.0, downY = 12.0, downMs = 2L, previousPin = null, gestureId = 9L)
        val afterFreshPending = reduceRecoverySyncFromMode(
            current = idleSync,
            origin = RecoveryScrubSource.CHARGE,
            mode = freshPending,
            wasActiveInOrigin = false,
            restoredSamePin = false,
        )
        assertEquals(idleSync, afterFreshPending)
        assertFalse(shouldDismissOriginAfterSync(idleSync, afterFreshPending, freshPending))

        // Whereas an actual toggle-off from an active pin (prevSync.activeIdx != null -> next.activeIdx == null) DOES dismiss
        assertTrue(shouldDismissOriginAfterSync(chargePinned5, siblingSameDayUnpin, ScrubMode.Pinned(day5Hit)))
        assertFalse(shouldDismissOriginAfterSync(chargePinned5, siblingSameDayUnpin, ScrubMode.Idle))
    }

    @Test
    fun stackedStagesChartAndCorrelationBars_calibrateAccurately() {
        val stacks = listOf(
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20), 90.0, 100.0, 230.0),
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 21), 85.0, 95.0, 240.0),
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 22), 110.0, 120.0, 270.0),
        )
        assertTrue(stackedStagesMaxMinutes(stacks) >= 500.0 * 1.07)

        val slots = buildStackedStageCalendarAxis(stacks)
        assertEquals(3, slots.size)
        val ticks = buildStackedStageXTicks(slots)
        assertEquals(3, ticks.size)
        assertEquals("20 NOV", ticks[0].label)
        assertEquals("21 NOV", ticks[1].label)
        assertEquals("22 NOV", ticks[2].label)

        // M1: Missing calendar days between Nov 20 and Nov 24 are NOT compressed
        val sparseStacks = listOf(
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20), 90.0, 100.0, 230.0),
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 24), 100.0, 110.0, 250.0),
        )
        val sparseSlots = buildStackedStageCalendarAxis(sparseStacks)
        assertEquals(5, sparseSlots.size)
        assertEquals(LocalDate.of(2026, 11, 20), sparseSlots[0].day)
        assertEquals(0.1, sparseSlots[0].centerFraction, 0.0001)
        assertNull(sparseSlots[1].stack)
        assertNull(sparseSlots[2].stack)
        assertNull(sparseSlots[3].stack)
        assertEquals(LocalDate.of(2026, 11, 24), sparseSlots[4].day)
        assertEquals(0.9, sparseSlots[4].centerFraction, 0.0001)
        val sparseTicks = buildStackedStageXTicks(sparseSlots)
        assertEquals(listOf("20 NOV", "22 NOV", "24 NOV"), sparseTicks.map { it.label })

        // M1: Never conflate scored sample count with elapsed calendar span or 30D cap
        val sparse12Across28Days = (0 until 11).map { i ->
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 1).plusDays(i * 2L), 80.0, 90.0, 220.0)
        } + GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 28), 80.0, 90.0, 220.0)
        assertEquals("12 NIGHTS · 28D SPAN", stackedStagesWindowLabel(sparse12Across28Days, GooseChartRange.D30))
        assertEquals("12 NIGHTS · 28D / 30D CAP", stackedStagesWindowLabel(sparse12Across28Days, GooseChartRange.D90))
        assertEquals("12 NIGHTS · 28D / 30D CAP", stackedStagesWindowLabel(sparse12Across28Days, GooseChartRange.ALL))

        val sparse12Across20Days = (0 until 11).map { i ->
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 1).plusDays(i.toLong()), 80.0, 90.0, 220.0)
        } + GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20), 80.0, 90.0, 220.0)
        assertEquals("12 NIGHTS · 20D / 30D CAP", stackedStagesWindowLabel(sparse12Across20Days, GooseChartRange.D90))

        val singleNight = listOf(
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20), 80.0, 90.0, 220.0),
        )
        assertEquals("1 SCORED NIGHT · 30D CAP", stackedStagesWindowLabel(singleNight, GooseChartRange.D90))
        assertEquals("1 SCORED NIGHT", stackedStagesWindowLabel(singleNight, GooseChartRange.D30))

        val contiguous7 = (0 until 7).map { i ->
            GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 20).plusDays(i.toLong()), 80.0, 90.0, 220.0)
        }
        assertEquals("7 NIGHTS", stackedStagesWindowLabel(contiguous7, GooseChartRange.D7))

        // H3: Explicit window preserves leading & trailing all-missing edge nights as blank unscored slots
        val edgeWindowSlots = buildStackedStageCalendarAxis(
            stacks = listOf(
                GooseMetricSeriesLoader.SleepStageDayStack(LocalDate.of(2026, 11, 22), 90.0, 100.0, 230.0),
            ),
            windowStart = LocalDate.of(2026, 11, 20),
            windowEndInclusive = LocalDate.of(2026, 11, 24),
        )
        assertEquals(5, edgeWindowSlots.size)
        assertNull(edgeWindowSlots.first().stack)
        assertNull(edgeWindowSlots.last().stack)
        val leadingReadout = formatStackedStageSlotReadout(edgeWindowSlots.first().day, edgeWindowSlots.first().stack)
        assertEquals("NO STAGE DATA", leadingReadout.contextLabel)
        assertEquals("UNSCORED", leadingReadout.deltaOrTag)
        assertEquals("—", leadingReadout.valueText)
        assertTrue(leadingReadout.isGapOrMissing)

        // Measured stage night readout
        val readout = formatStackedStageReadout(stacks[0])
        assertEquals("7h 00m", readout.valueText)
        assertEquals("TOTAL", readout.deltaOrTag)
        assertFalse(readout.isGapOrMissing)
        assertTrue(readout.contextLabel.contains("DEEP 1h 30m"))
        assertTrue(readout.contextLabel.contains("REM 1h 40m"))
        assertTrue(readout.contextLabel.contains("LIGHT 3h 50m"))
        assertEquals("OPEN DAY ›", readout.actionLabel)

        // H3: Partial night renders unknown REM stage as "REM —" (never "REM 0m") and tags PARTIAL
        val partialStageStack = GooseMetricSeriesLoader.SleepStageDayStack(
            day = LocalDate.of(2026, 11, 23),
            deepMin = 80.0,
            remMin = 0.0,
            lightMin = 210.0,
            deepKnown = true,
            remKnown = false,
            lightKnown = true,
        )
        val partialReadout = formatStackedStageReadout(partialStageStack)
        assertEquals("4h 50m", partialReadout.valueText)
        assertEquals("PARTIAL", partialReadout.deltaOrTag)
        assertFalse(partialReadout.isGapOrMissing)
        assertTrue(partialReadout.contextLabel.contains("REM —"))
        assertFalse(partialReadout.contextLabel.contains("REM 0m"))

        // H3: Explicitly known-zero night stays consistently scored ("0m" / "TOTAL", isGapOrMissing = false)
        val knownZeroStageStack = GooseMetricSeriesLoader.SleepStageDayStack(
            day = LocalDate.of(2026, 11, 23),
            deepMin = 0.0,
            remMin = 0.0,
            lightMin = 0.0,
            deepKnown = true,
            remKnown = true,
            lightKnown = true,
        )
        val knownZeroReadout = formatStackedStageReadout(knownZeroStageStack)
        assertEquals("0m", knownZeroReadout.valueText)
        assertEquals("DEEP 0m · REM 0m · LIGHT 0m", knownZeroReadout.contextLabel)
        assertEquals("TOTAL", knownZeroReadout.deltaOrTag)
        assertFalse(knownZeroReadout.isGapOrMissing)

        // H3: Truly all-missing night (all known == false or null stack) reports NO STAGE DATA / UNSCORED
        val emptyStageStack = GooseMetricSeriesLoader.SleepStageDayStack(
            day = LocalDate.of(2026, 11, 23),
            deepMin = 0.0,
            remMin = 0.0,
            lightMin = 0.0,
            deepKnown = false,
            remKnown = false,
            lightKnown = false,
        )
        val emptyReadout = formatStackedStageReadout(emptyStageStack)
        assertEquals("—", emptyReadout.valueText)
        assertEquals("NO STAGE DATA", emptyReadout.contextLabel)
        assertEquals("UNSCORED", emptyReadout.deltaOrTag)
        assertTrue(emptyReadout.isGapOrMissing)
        assertFalse(emptyReadout.contextLabel.contains("0m"))

        val (posS, posE) = correlationBarSpan(0.6)
        assertEquals(0.5f, posS, 0.0001f)
        assertEquals(0.8f, posE, 0.0001f)

        val (negS, negE) = correlationBarSpan(-0.4)
        assertEquals(0.3f, negS, 0.0001f)
        assertEquals(0.5f, negE, 0.0001f)

        val (nanS, nanE) = correlationBarSpan(Double.NaN)
        assertEquals(0.5f, nanS, 0.0001f)
        assertEquals(0.5f, nanE, 0.0001f)
    }
}
