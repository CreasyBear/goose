package com.noop.ui.goose.SpacetimeRenderTests

import com.noop.analytics.spacetime.MicroNightTrace
import com.noop.analytics.spacetime.MicroRrBeat
import com.noop.analytics.spacetime.computeRrAutonomicFacts
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.data.GoldenSnapshotV4Dto
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.FoodMealSummary
import com.noop.readmodel.FoodWeekState
import com.noop.ui.StrapStatusChrome
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.PhaseLockNight
import com.noop.ui.designsystem.RrPaginatedRead
import com.noop.ui.designsystem.RrPlaybackOutput
import com.noop.ui.designsystem.ScaleSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Timeline36hEvidence
import com.noop.ui.designsystem.buildRrIntervalsModel
import com.noop.ui.designsystem.formatSpacetimeClockHm
import com.noop.ui.presenter.RrOscilloscopeUiModel
import com.noop.ui.presenter.Timeline36hUiModel
import com.noop.ui.today.buildCircadian36hWindow
import com.noop.ui.today.buildTimeline36hModel
import com.noop.ui.trends.AlignedMeal
import com.noop.ui.trends.AlignedNightSpan
import com.noop.ui.trends.ExposurePhysiologyModel
import com.noop.ui.trends.ExposureSeries
import com.noop.ui.trends.PhysioSeries
import com.noop.ui.trends.TrendsHistory
import com.noop.ui.trends.buildAlignedNights
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

internal object S24V03RealFixtures {
    val perthZone: ZoneId = ZoneId.of("Australia/Perth")
    val dec20: LocalDate = LocalDate.of(2026, 12, 20)
    val dec19: LocalDate = LocalDate.of(2026, 12, 19)
    val dec21: LocalDate = LocalDate.of(2026, 12, 21)

    // Canonical Dec 21 02:30 AWST (logical day Dec 20 open until 04:00 AWST).
    val nowEpochSec: Long = dec21.atTime(2, 30).atZone(perthZone).toEpochSecond()

    val bpc157Spec: PkCompoundSpec = ClinicalCatalog.TIRZEPATIDE_SC.copy(
        id = "bpc_157",
        name = "BPC-157",
        defaultRoute = Route.SUBCUTANEOUS,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        defaultDose = DoseQuantity(0.25, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(halfLifeHours = 4.0, timeToPeakHours = 0.5, bioavailability = 1.0),
        titrationCadence = emptyList(),
    )

    val semaSchedule: DoseSchedule = DoseSchedule(
        id = "prog_semaglutide_titration",
        compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id,
        startEpochSec = LocalDate.of(2026, 9, 21).atTime(8, 0).atZone(perthZone).toEpochSecond(),
        active = true,
        steps = listOf(
            TitrationStep(0, DoseQuantity(0.25, DoseUnit.MG), 168.0, 28, "Step 1"),
            TitrationStep(1, DoseQuantity(0.5, DoseUnit.MG), 168.0, 63, "Step 2"),
            TitrationStep(2, DoseQuantity(1.0, DoseUnit.MG), 168.0, 28, "Step 3"),
        ),
        route = Route.SUBCUTANEOUS,
        formulation = Formulation.IMMEDIATE_RELEASE,
        note = "Program B titration",
    )

    fun buildTrendsHistoryFromV4(f07: GoldenSnapshotV4Dto): TrendsHistory {
        val compounds = (
            f07.alignedNights.map { it.compoundId } +
                f07.trends.overlays.map { it.compoundId } +
                f07.pkOverlay.lanes.map { it.compoundId } +
                f07.substances.rivers.map { it.compoundId } +
                f07.today.doseMarks.map { it.compoundId }
            ).distinct()
        val epochs = f07.today.doseMarks.groupBy({ it.compoundId }, { it.takenAtEpochSec })
        return TrendsHistory(
            compounds = compounds,
            alignedNights = f07.alignedNights,
            doseEpochs = epochs,
            zone = ZoneId.of(f07.timeZoneId),
            calibration = f07.calibration,
            programRollups = emptyList(),
            biomarkerDeltas = f07.trends.biomarkerDeltas,
        )
    }

    fun buildTimeline36hUiModel(tokens: GooseTokens): Timeline36hUiModel {
        val anchor = nowEpochSec
        val windowStart = anchor - 86_400L // Dec 20 02:30 AWST
        val windowEnd = anchor + 5_400L // Dec 21 04:00 AWST (exact 90m off-wrist gap!)
        val spanSec = (windowEnd - windowStart).toDouble()
        val hrPoints = (0..144).map { i ->
            val ts = windowStart + i * 600L
            val h = i / 6.0
            val bpm = when {
                i == 144 -> 70.0
                h < 5.0 -> 50.0 + 4.0 * sin(h * 1.4) + 1.8 * cos(h * 3.7)
                h in 14.0..15.2 -> 125.0 + 30.0 * sin(((h - 14.0) / 1.2) * Math.PI)
                h < 20.5 -> 68.0 + 14.0 * sin(h * 0.9) + 6.0 * cos(h * 2.1)
                else -> 64.0 + 6.0 * sin(h * 1.3)
            }.coerceIn(47.0, 155.0)
            CoreRead.HeartPoint(ts, bpm)
        }
        val nightStart = dec20.atTime(2, 30).atZone(perthZone).toEpochSecond()
        val stages = listOf(
            CoreRead.Night.Stage("light", nightStart, nightStart + 3600L),
            CoreRead.Night.Stage("deep", nightStart + 3600L, nightStart + 7200L),
            CoreRead.Night.Stage("light", nightStart + 7200L, nightStart + 11400L),
            CoreRead.Night.Stage("rem", nightStart + 11400L, nightStart + 15000L),
            CoreRead.Night.Stage("wake", nightStart + 15000L, nightStart + 15900L),
            CoreRead.Night.Stage("deep", nightStart + 15900L, nightStart + 19500L),
            CoreRead.Night.Stage("rem", nightStart + 19500L, nightStart + 24000L),
            CoreRead.Night.Stage("light", nightStart + 24000L, nightStart + 25680L),
        )
        val night = CoreRead.Night(
            startTs = nightStart,
            endTs = nightStart + 25_680L,
            efficiency = 0.93,
            restingHr = 54,
            hrv = 62.0,
            edited = false,
            stages = stages,
            minutes = mapOf("deep" to 72.0, "rem" to 104.0, "light" to 224.0, "wake" to 28.0),
        )
        val window = buildCircadian36hWindow(anchor, hrPoints, listOf(night))
        val bed = dec20.atTime(23, 0).atZone(perthZone).toEpochSecond()
        val doses = listOf(
            PkDoseInput("caf_am", ClinicalCatalog.CAFFEINE.id, ClinicalCatalog.CAFFEINE.defaultDose, dec20.atTime(8, 0).atZone(perthZone).toEpochSecond()),
            PkDoseInput("caf_pm", ClinicalCatalog.CAFFEINE.id, ClinicalCatalog.CAFFEINE.defaultDose.copy(amount = 115.0), dec20.atTime(17, 30).atZone(perthZone).toEpochSecond()),
        )
        val baseSeam = buildTimeline36hModel(window, doses, emptyList(), bed, perthZone, tokens)
        val scale = (window.spanSeconds.toDouble() / spanSec).toFloat()
        fun rescale(f: Float) = (f * scale).coerceIn(0f, 1f)
        val seam = baseSeam.copy(
            windowDurationSec = (windowEnd - windowStart),
            nowFraction = ((anchor - windowStart).toDouble() / spanSec).toFloat(),
            defaultBedtimeFraction = ((bed - windowStart).toDouble() / spanSec).toFloat(),
            hrSamples = baseSeam.hrSamples.filter { it.first * scale <= 1f }.map { rescale(it.first) to it.second },
            sleepSegments = baseSeam.sleepSegments.filter { it.startFraction * scale < 1f }.map {
                it.copy(startFraction = rescale(it.startFraction), endFraction = rescale(it.endFraction))
            },
            pkTrajectories = baseSeam.pkTrajectories.map { traj ->
                val count = traj.normalizedSamples.size
                val resampled = FloatArray(count) { i ->
                    val origFrac = ((i.toFloat() / (count - 1).coerceAtLeast(1)) / scale).coerceIn(0f, 1f)
                    val idx = (origFrac * (count - 1)).roundToInt().coerceIn(0, count - 1)
                    traj.normalizedSamples[idx]
                }
                val rawResampled = DoubleArray(count) { i ->
                    val origFrac = ((i.toFloat() / (count - 1).coerceAtLeast(1)) / scale).coerceIn(0f, 1f)
                    val idx = (origFrac * (count - 1)).roundToInt().coerceIn(0, count - 1)
                    traj.rawAmounts[idx]
                }
                traj.copy(normalizedSamples = resampled, rawAmounts = rawResampled)
            },
            axisTicks = listOf(0.0f to "02:30", 0.25f to "08:30", 0.5f to "14:30", 0.75f to "20:30", 1.0f to "04:00"),
        )
        val rule = ScaleSpec(
            mode = ScaleSpec.Mode.PillRuler,
            axis = ScaleSpec.Axis.Horizontal,
            min = seam.windowStartEpochSec + 18L * 3600L,
            max = seam.windowStartEpochSec + 34L * 3600L,
            value = bed,
            step = 300L,
            id = "cutoff",
            label = "Bedtime Cutoff",
            display = formatSpacetimeClockHm(bed, perthZone),
            spoken = "Bedtime cutoff at ${formatSpacetimeClockHm(bed, perthZone)}",
        )
        return Timeline36hUiModel(
            isLoading = false,
            selectedDate = dec20,
            model = seam,
            hrPlot = null,
            sleepPlot = null,
            pkPlot = null,
            cutoffRule = rule,
            cutoffSlice = null,
            cutoffEpochSec = bed,
            defaultCutoffEpochSec = bed,
            cutoffDrawerExpanded = false,
            evidence = listOf(
                Timeline36hEvidence("Heart rate & HRV history", "Measured", "70 bpm Ref", "90m gap"),
                Timeline36hEvidence("Open Trends window", "90d", "Dec 14", "2 gaps"),
            ),
            strapChrome = StrapStatusChrome(connected = false, batteryPct = 86.0),
            provenanceNote = "Sun, Dec 20 · Perth AWST",
            bedtimeCaffeineMg = 0.0,
        )
    }

    fun buildRrOscilloscopeUiModel(): RrOscilloscopeUiModel {
        val winStart = dec21.atTime(1, 30).atZone(perthZone).toEpochSecond()
        // Authentic non-periodic physiological HRV trace (respiratory sinus arrhythmia + slow Mayer drift + arousal transients + stage baseline shifts).
        val rng = java.util.Random(20261220L)
        val todayRows = ArrayList<Pair<Long, Double>>(2578)
        var tCur = 0.0
        var drift = 0.0
        for (idx in 0 until 2578) {
            val frac = idx / 2578.0
            val stageBase = when {
                frac < 0.36 -> 1185.0 // Deep
                frac < 0.72 -> 1118.0 + 38.0 * sin(frac * 19.0) // REM variable
                else -> 1168.0 // Light
            }
            drift = (drift * 0.985 + rng.nextGaussian() * 6.5).coerceIn(-68.0, 68.0)
            val rsa = (if (frac < 0.36) 22.0 else 44.0) * sin(tCur * 1.48)
            val arousal = if (idx in 910..955 || idx in 1820..1860) -145.0 * sin(((idx % 45) / 45.0) * Math.PI) else 0.0
            val peakBoost = if (idx == 2020) 76.0 else 0.0
            val rr = (stageBase + drift + rsa + arousal + rng.nextGaussian() * 14.0 + peakBoost)
                .coerceIn(880.0, 1280.0)
            val exactRr = if (idx == 2020) 1256.0 else rr
            val tSec = idx * (3075.0 / 2577.0) // Ends cleanly at 02:21:15 -> exact 8:45 right-edge gap
            tCur = tSec
            todayRows += (winStart + kotlin.math.round(tSec).toLong()) to exactRr
        }
        val rawRead = RrPaginatedRead(rows = todayRows, fromEpochSec = winStart, toEpochSec = winStart + 3600L)
        val epochs = (0 until 103).map { e ->
            val st = when {
                e < 38 -> com.noop.analytics.spacetime.MicroSleepStage.Deep
                e < 74 -> com.noop.analytics.spacetime.MicroSleepStage.Rem
                else -> com.noop.analytics.spacetime.MicroSleepStage.Light
            }
            com.noop.analytics.spacetime.MicroSleepEpoch(offsetSec = e * 30.0, durationSec = 30.0, stage = st)
        }
        val intervals = buildRrIntervalsModel(rawRead, title = "Dec 20 · Night", sourceLabel = "Measured R-R", epochs = epochs)
        val yRng = java.util.Random(20261219L)
        var yDrift = 0.0
        val yestBeats = (0 until 3168).map { i ->
            val off = i * (3600.0 / 3168.0)
            val frac = i / 3168.0
            // Clear dip-and-rise macro contour (~960..1,280 ms) matching Doop & iOS Yesterday lane.
            val base = when {
                frac < 0.16 -> 1225.0 - frac * 420.0
                frac < 0.44 -> 1158.0 - 155.0 * sin(((frac - 0.16) / 0.28) * Math.PI)
                frac < 0.72 -> 1092.0 + 115.0 * ((frac - 0.44) / 0.28)
                else -> 1207.0 + 28.0 * sin((frac - 0.72) * 18.0)
            }
            yDrift = (yDrift * 0.96 + yRng.nextGaussian() * 9.5).coerceIn(-46.0, 46.0)
            val rsa = 26.0 * sin(off * 1.32 + 0.7)
            val rr = (if (i == 2480) 1193.0 else base + yDrift + rsa + yRng.nextGaussian() * 14.0).coerceIn(960.0, 1280.0)
            MicroRrBeat(offsetSec = off, rrMs = rr, deltaLogRr = 0.0)
        }
        val compareTrace = MicroNightTrace(
            title = "Yesterday",
            subtitle = "Compare sync",
            windowStartSec = winStart - 86_400L,
            windowDurationSec = 3600.0,
            beats = yestBeats,
            gaps = emptyList(),
            epochs = emptyList(),
            hrPerMin = emptyList(),
            clearance = null,
            summaryRmssdMs = 41.0,
            isDemo = false,
        )
        val primaryForFacts = intervals.trace.copy(summaryRmssdMs = 54.0)
        val facts = computeRrAutonomicFacts(primaryForFacts, compare = compareTrace)
        return RrOscilloscopeUiModel(
            isLoading = false,
            selectedDate = dec20,
            hourOffset = 0,
            windowStartEpochSec = winStart,
            windowClockLabel = "01:30–02:30",
            intervalsModel = intervals,
            compareTrace = compareTrace,
            compareEnabled = true,
            facts = facts,
            provenanceLine = "", // Derived strictly from facts/trace in RrOscilloscopeScreen so footer never drifts from badge
            truncationNotice = null,
            rrPlot = null,
            stagePlot = null,
            isPlaying = false,
            pulseActive = false,
            playbackOutput = RrPlaybackOutput.HapticAndPiezo,
            canStepForward = false,
            zone = perthZone,
        )
    }

    fun buildTrendsModel(restored: Boolean): ExposurePhysiologyModel {
        val count = 90
        val start = dec20.minusDays(89)
        fun gap(i: Int) = i == 26 || i == 58
        val semaVals = (0 until count).map { i ->
            val phase = i % 7
            val missedDip = !restored && i in 83..89
            val level = 55.0 + 38.0 * exp(-phase * 0.22) - (if (missedDip) 34.0 else 0.0)
            level.coerceIn(12.0, 96.0)
        }
        val recVals = (0 until count).map { i ->
            when {
                gap(i) -> null
                i == count - 1 -> if (restored) 74.0 else 64.0
                else -> (66.0 + 11.0 * sin(i * 0.35) + 5.0 * cos(i * 0.17)).coerceIn(48.0, 92.0)
            }
        }
        val sleepVals = (0 until count).map { i ->
            when {
                gap(i) -> null
                i == count - 1 -> if (restored) 450.0 else 400.0
                else -> (425.0 + 26.0 * sin(i * 0.29)).coerceIn(360.0, 490.0)
            }
        }
        val hrvVals = (0 until count).map { i ->
            when {
                gap(i) -> null
                i == count - 1 -> if (restored) 71.0 else 62.0
                else -> (64.0 + 7.5 * sin(i * 0.31)).coerceIn(49.0, 82.0)
            }
        }
        val rhrVals = (0 until count).map { i ->
            when {
                gap(i) -> null
                i == count - 1 -> if (restored) 51.0 else 54.0
                else -> (53.0 - 2.5 * sin(i * 0.27)).coerceIn(48.0, 59.0)
            }
        }
        val spo2Vals = (0 until count).map { i -> if (gap(i)) null else 98.0 + (if (i % 9 == 0) -0.5 else 0.0) }
        val lanes = listOf(
            PhysioSeries("RECOVERY", "Recovery", "%", Signal.Recovery, recVals),
            PhysioSeries("SLEEP", "Sleep", "m", Signal.Sleep, sleepVals),
            PhysioSeries("HRV", "HRV", "ms", Signal.Oxygen, hrvVals),
            PhysioSeries("RHR", "RHR", "bpm", Signal.Neutral, rhrVals),
            PhysioSeries("SPO2", "SpO2", "%", Signal.Oxygen, spo2Vals),
        )
        val doseDays = (0 until count step 7).filter { restored || it != 84 }.toSet()
        return ExposurePhysiologyModel(
            days = count,
            startDay = start,
            physiology = lanes,
            exposure = listOf(ExposureSeries("semaglutide_sc", semaVals, doseDays)),
            compounds = listOf("semaglutide_sc", "bpc_157", "caffeine"),
            showsBands = true,
        )
    }

    fun buildAlignedNights21(): List<PhaseLockNight> {
        val spans = (0 until 21).map { n ->
            val d = dec19.minusDays((20 - n).toLong())
            val onset = d.atTime(23, 0).atZone(perthZone).toEpochSecond() + ((n % 5) - 2) * 300L
            AlignedNightSpan(
                startSec = onset,
                endSec = onset + 7L * 3600L,
                restingHrBpm = 54.0,
                hrvMs = 62.0,
                sleepMinutes = 400.0,
                stages = listOf(com.noop.ui.trends.AlignedStageSpan("light", onset, onset + 7L * 3600L)),
            )
        }
        val hrSamples = ArrayList<Pair<Long, Double>>()
        val meals = ArrayList<AlignedMeal>()
        val cafs = ArrayList<Long>()
        spans.forEachIndexed { n, sp ->
            meals += AlignedMeal("dinner", sp.startSec - 4L * 3600L)
            cafs += sp.startSec - 9L * 3600L
            for (m in -180..480 step 10) {
                val h = m / 60.0
                val nadirH = if (n == spans.lastIndex) 140.0 / 60.0 else (140.0 / 60.0) + (((n + 1) % 5) - 2) * 0.08
                val bpm = when {
                    h < 0.0 -> 64.0 + 18.0 * (-h / 3.0)
                    else -> 64.0 - 17.0 * exp(-((h - nadirH) * (h - nadirH)) / 1.1)
                }.coerceIn(46.0, 84.0)
                hrSamples += (sp.startSec + m * 60L) to bpm
            }
        }
        return buildAlignedNights(spans, hrSamples, cafs, meals, perthZone)
    }

    fun buildFoodDec20Fixtures(): Pair<FoodDayState, FoodWeekState> {
        val bStart = dec20.atTime(8, 0).atZone(perthZone).toEpochSecond()
        val lStart = dec20.atTime(12, 30).atZone(perthZone).toEpochSecond()
        val sStart = dec20.atTime(16, 0).atZone(perthZone).toEpochSecond()
        val dStart = dec20.atTime(19, 30).atZone(perthZone).toEpochSecond()
        val dayStart = dec20.atTime(4, 0).atZone(perthZone).toEpochSecond()
        val meals = listOf(
            FoodMealSummary("m1", "Sourdough eggs & avocado", bStart, 510.0, proteinG = 28.0, carbsG = 54.0, fatG = 21.0, slot = "breakfast"),
            FoodMealSummary("m2", "Chicken quinoa bowl", lStart, 720.0, proteinG = 46.0, carbsG = 82.0, fatG = 22.0, slot = "lunch"),
            FoodMealSummary("m3", "Greek yogurt & berries", sStart, 240.0, proteinG = 18.0, carbsG = 32.0, fatG = 5.0, slot = "snack"),
            FoodMealSummary("m4", "Grilled salmon, jasmine rice & greens", dStart, 640.0, proteinG = 48.0, carbsG = 66.0, fatG = 20.0, slot = "dinner"),
        )
        val dayState = FoodDayState(
            generation = 1L,
            sourceRevision = 1L,
            dayISO = "2026-12-20",
            zoneID = perthZone.id,
            source = "sample",
            missingReasons = emptyList(),
            mealIds = meals.map { it.id },
            energyKcal = 2_110.0,
            proteinG = 140.0,
            goalKcal = 2_250.0,
            mealTimesSec = meals.map { it.epochSec },
            fedState = listOf(0.0, 0.4, 0.7, 0.5, 0.8),
            traceEpochSec = listOf(dayStart, bStart, lStart, sStart, dStart),
            eatenKcal = listOf(0.0, 510.0, 1_230.0, 1_470.0, 2_110.0),
            burnedKcal = listOf(0.0, 420.0, 1_120.0, 1_680.0, 2_480.0),
            complete = false,
            undoTokens = emptyList(),
            meals = meals,
        )
        val weekDays = (6L downTo 0L).map { dec20.minusDays(it).toString() }
        val weekState = FoodWeekState(
            generation = 1L,
            sourceRevision = 1L,
            dayISO = "2026-12-20",
            zoneID = perthZone.id,
            source = "sample",
            missingReasons = emptyList(),
            days = weekDays,
            kcal = listOf(2_180.0, 1_960.0, 2_310.0, 2_050.0, 2_240.0, 2_390.0, 2_110.0),
            measuredDays = 7,
            meanKcal = 2_177.0,
            burnKcal = (0..6).map { 2_340.0 + (it % 3) * 115.0 },
            targetsKcal = List(7) { 2_250.0 },
            complete = List(7) { true },
        )
        return dayState to weekState
    }

}
