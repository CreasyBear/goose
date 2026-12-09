package com.noop.perf

import com.noop.analytics.Baselines
import com.noop.analytics.TrainingLoadEngine
import com.noop.analytics.VitalBands
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.Route
import com.noop.core.CoreRead
import com.noop.data.SleepSession
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.prefs.TemperatureUnit
import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.goose.ChartDoseMarks
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DailyCell
import com.noop.ui.goose.DayWindow
import com.noop.ui.goose.DomainPolicy
import com.noop.ui.goose.GooseChartRange
import com.noop.ui.goose.PreparedDailySeries
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.goose.ValueState
import com.noop.ui.goose.enrichReadoutWithDoses
import com.noop.ui.goose.groupDosesByLocalDay
import com.noop.ui.recovery.VitalRangeMath
import com.noop.ui.sleep.GooseSleepCircadianMath
import com.noop.ui.strain.sessionHistory
import com.noop.ui.strain.workoutHistory
import com.noop.ui.trends.GooseLongitudinalOverlayMath
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseTrendsAggregator
import com.noop.ui.workoutHistoryTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/**
 * R2-05 — Reproducible `1x -> 8x` (`120d -> 960d` synthetic history) Scaling Benchmark & Parity Suite.
 *
 * Verifies `O(n log n)` time and linear allocation scaling (`960d / 120d <= 9.0x` elapsed time;
 * quadratic `O(n^2)` scans would exhibit `~64x` growth) across all four core domains:
 *  1. **Trends:** [GooseTrendsAggregator] (`ALL` / `1Y` / `90D`), [PreparedDailySeries.prepare], and
 *     [VitalRangeMath.evaluateSeries] (HRV log-EWMA + bimodal SkinTemp).
 *  2. **Sleep:** [WhoopRepository.dedupSleepBlocksWithStats] (multi-source nights + naps) and
 *     [GooseSleepCircadianMath.fromCoreNights].
 *  3. **Strain:** [TrainingLoadEngine.evaluate] (`CTL / ATL / TSB`) and [workoutHistory] +
 *     [sessionHistory] across multi-session daily workouts.
 *  4. **PK / Substances:** [PkEngine.evaluateBiometricOverlay] + [GooseLongitudinalOverlayMath.buildMetricOverlay]
 *     (daily kinetic doses + 3x/day meal proximity) and [groupDosesByLocalDay] + [enrichReadoutWithDoses].
 */
class R2ScalingBenchmarkTest {

    @Volatile
    private var blackhole: Long = 0L

    private data class BenchMeasurement(
        val domain: String,
        val workload: String,
        val median120Ms: Double,
        val median960Ms: Double,
        val timeRatio: Double,
        val alloc120KiB: Double?,
        val alloc960KiB: Double?,
        val allocRatio: Double?,
        val detailNote: String,
    )

    private data class SyntheticHistory(
        val days: Int,
        val startDate: LocalDate,
        val endDate: LocalDate,
        val allDates: List<LocalDate>,
        val recordedDayIsos: List<String>,
        val trendPoints: List<CoreRead.Point>,
        val dailyCells: List<DailyCell>,
        val hrvPairs: List<Pair<LocalDate, Double>>,
        val skinPairs: List<Pair<LocalDate, Double>>,
        val sleepSessions: List<SleepSession>,
        val coreNights: List<CoreRead.Night>,
        val dailyLoads: List<TrainingLoadEngine.DailyLoad>,
        val workouts: List<WorkoutRow>,
        val anchorWorkoutTarget: GooseDrilldownRoute.Workout,
        val pkInputs: List<PkDoseInput>,
        val doseEvents: List<DoseEvent>,
        val mealEpochsSec: List<Long>,
        val rhrByIso: Map<String, Double>,
        val hrvByIso: Map<String, Double>,
        val chartPoints: List<ChartPoint>,
        val stepMarkersSnap: PkMultiWeekStepMarkersSnapshot,
    )

    private fun buildSyntheticHistory(days: Int): SyntheticHistory {
        val endDate = LocalDate.of(2026, 12, 1)
        val startDate = endDate.minusDays((days - 1).toLong())
        val allDates = ArrayList<LocalDate>(days)
        val recordedDayIsos = ArrayList<String>(days)
        val trendPoints = ArrayList<CoreRead.Point>(days)
        val dailyCells = ArrayList<DailyCell>(days)
        val hrvPairs = ArrayList<Pair<LocalDate, Double>>(days)
        val skinPairs = ArrayList<Pair<LocalDate, Double>>(days)
        val sleepSessions = ArrayList<SleepSession>(days * 4)
        val coreNights = ArrayList<CoreRead.Night>(days)
        val dailyLoads = ArrayList<TrainingLoadEngine.DailyLoad>(days)
        val workouts = ArrayList<WorkoutRow>(days * 2)
        val pkInputs = ArrayList<PkDoseInput>(days * 2)
        val doseEvents = ArrayList<DoseEvent>(days * 2)
        val mealEpochsSec = ArrayList<Long>(days * 3)
        val rhrByIso = LinkedHashMap<String, Double>(days)
        val hrvByIso = LinkedHashMap<String, Double>(days)
        val chartPoints = ArrayList<ChartPoint>(days)
        val regimenMap = LinkedHashMap<String, String>(days)

        for (i in 0 until days) {
            val d = startDate.plusDays(i.toLong())
            val iso = d.toString()
            val dayStartSec = d.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
            allDates += d
            recordedDayIsos += iso

            val isWearGap = (i % 47 == 23) && (i < days - 30)
            val hrv = 58.0 + 11.0 * sin(i * 0.21) + (i % 5) * 1.4
            val rhr = 54.0 - 3.5 * sin(i * 0.17) + (i % 3) * 0.8
            val skin = if (i < days / 3) 34.4 + 0.35 * sin(i * 0.19) else 0.15 * sin(i * 0.23)

            if (!isWearGap) {
                trendPoints += CoreRead.Point(iso, hrv)
                dailyCells += DailyCell(d, ValueState.Measured(hrv))
                hrvPairs += d to hrv
                skinPairs += d to skin
                rhrByIso[iso] = rhr
                hrvByIso[iso] = hrv
            } else {
                dailyCells += DailyCell(d, ValueState.Missing)
            }

            // Sleep: active + imported nights and afternoon naps
            val nightStart = dayStartSec - 2 * 3_600L + (i % 7) * 420L
            val nightEnd = dayStartSec + 6 * 3_600L + (i % 5) * 360L
            sleepSessions += SleepSession(deviceId = "strap-active", startTs = nightStart, endTs = nightEnd)
            sleepSessions += SleepSession(deviceId = "strap-active", startTs = dayStartSec + 13 * 3_600L, endTs = dayStartSec + 13 * 3_600L + 2_400L)
            sleepSessions += SleepSession(deviceId = "archive-import", startTs = nightStart + 180L, endTs = nightEnd - 120L)
            sleepSessions += SleepSession(deviceId = "archive-import", startTs = dayStartSec + 13 * 3_600L + 90L, endTs = dayStartSec + 13 * 3_600L + 2_460L)

            if (!isWearGap) {
                coreNights += CoreRead.Night(
                    startTs = nightStart,
                    endTs = nightEnd,
                    efficiency = 89.0 + (i % 8),
                    restingHr = rhr.toInt(),
                    hrv = hrv,
                    edited = false,
                    stages = listOf(
                        CoreRead.Night.Stage("light", nightStart, nightStart + 10_800L),
                        CoreRead.Night.Stage("deep", nightStart + 10_800L, nightStart + 18_000L),
                        CoreRead.Night.Stage("rem", nightStart + 18_000L, nightEnd),
                    ),
                )
            }

            // Strain: contiguous daily loads + 2 sessions/day (Running + Cycling)
            val load = 42.0 + 24.0 * abs(sin(i * 0.31))
            dailyLoads += TrainingLoadEngine.DailyLoad(day = iso, load = load)
            workouts += WorkoutRow(
                deviceId = "strap-active",
                startTs = dayStartSec + 7 * 3_600L,
                endTs = dayStartSec + 8 * 3_600L,
                sport = "Running",
                source = "strap",
                durationS = 3_600.0,
                energyKcal = 540.0 + (i % 9) * 15.0,
                avgHr = 148 + (i % 11),
                maxHr = 176 + (i % 8),
                strain = 58.0 + (i % 15),
                distanceM = 9_500.0 + (i % 7) * 250.0,
            )
            workouts += WorkoutRow(
                deviceId = "strap-active",
                startTs = dayStartSec + 17 * 3_600L,
                endTs = dayStartSec + 17 * 3_600L + 2_700L,
                sport = "Cycling",
                source = "strap",
                durationS = 2_700.0,
                energyKcal = 410.0,
                avgHr = 136,
                maxHr = 164,
                strain = 44.0 + (i % 10),
                distanceM = 18_000.0,
            )

            // Meals (3x/day) + 2 kinetic caffeine doses/day
            mealEpochsSec += dayStartSec + 8 * 3_600L
            mealEpochsSec += dayStartSec + 13 * 3_600L
            mealEpochsSec += dayStartSec + 19 * 3_600L

            val doseAmt1 = if (i < days / 2) 100.0 else 150.0
            val tDose1 = dayStartSec + 7 * 3_600L + 1_800L
            val tDose2 = dayStartSec + 13 * 3_600L + 900L
            pkInputs += PkDoseInput(
                id = "d_${i}_a",
                compoundId = PkCompoundCatalog.CAFFEINE.id,
                quantity = DoseQuantity(doseAmt1, DoseUnit.MG),
                takenAtEpochSec = tDose1,
                route = Route.ORAL,
                formulation = Formulation.IMMEDIATE_RELEASE,
                fedState = FedState.AUTO,
            )
            pkInputs += PkDoseInput(
                id = "d_${i}_b",
                compoundId = PkCompoundCatalog.CAFFEINE.id,
                quantity = DoseQuantity(80.0, DoseUnit.MG),
                takenAtEpochSec = tDose2,
                route = Route.ORAL,
                formulation = Formulation.IMMEDIATE_RELEASE,
                fedState = FedState.AUTO,
            )
            doseEvents += DoseEvent(
                id = "d_${i}_a",
                compoundId = PkCompoundCatalog.CAFFEINE.id,
                compoundName = "Caffeine",
                doseMg = doseAmt1,
                takenAtEpochSec = tDose1,
                halfLifeHours = 5.0,
            )
            doseEvents += DoseEvent(
                id = "d_${i}_b",
                compoundId = PkCompoundCatalog.CAFFEINE.id,
                compoundName = "Caffeine",
                doseMg = 80.0,
                takenAtEpochSec = tDose2,
                halfLifeHours = 5.0,
            )

            val xFrac = if (days > 1) i.toDouble() / (days - 1).toDouble() else 0.5
            chartPoints += ChartPoint(
                xKey = iso,
                xFraction = xFrac,
                day = d,
                endDay = d,
                value = if (isWearGap) null else hrv,
            )
            regimenMap[iso] = if (i < days / 2) "Creatine 5 g W${i / 7 + 1}" else "Creatine 5 g · Magnesium 400 mg"
        }

        val anchorRunning = workouts.last { it.sport == "Running" }
        val stepMarkersSnap = PkMultiWeekStepMarkersSnapshot(
            windowStartDayIso = startDate.toString(),
            windowEndDayIso = endDate.toString(),
            windowDays = days,
            markers = emptyList(),
            dayContextTagsByIso = emptyMap(),
            activeRegimenSummaryByDayIso = regimenMap,
            hasMultiWeekRegimen = true,
        )

        return SyntheticHistory(
            days = days,
            startDate = startDate,
            endDate = endDate,
            allDates = allDates,
            recordedDayIsos = recordedDayIsos,
            trendPoints = trendPoints,
            dailyCells = dailyCells,
            hrvPairs = hrvPairs,
            skinPairs = skinPairs,
            sleepSessions = sleepSessions,
            coreNights = coreNights,
            dailyLoads = dailyLoads,
            workouts = workouts,
            anchorWorkoutTarget = workoutHistoryTarget(anchorRunning),
            pkInputs = pkInputs,
            doseEvents = doseEvents,
            mealEpochsSec = mealEpochsSec,
            rhrByIso = rhrByIso,
            hrvByIso = hrvByIso,
            chartPoints = chartPoints,
            stepMarkersSnap = stepMarkersSnap,
        )
    }

    private fun threadAllocatedBytes(): Long? = runCatching {
        val mf = Class.forName("java.lang.management.ManagementFactory")
        val bean = mf.getMethod("getThreadMXBean").invoke(null) ?: return@runCatching null
        val sunIfc = Class.forName("com.sun.management.ThreadMXBean")
        val method = sunIfc.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        method.invoke(bean, Thread.currentThread().id) as Long
    }.getOrNull()

    private fun benchmarkPair(
        domain: String,
        workload: String,
        batchReps: Int,
        detailNote: String,
        op120: () -> Long,
        op960: () -> Long,
    ): BenchMeasurement {
        // JIT warm-up across both input sizes
        repeat(8) {
            blackhole = blackhole xor op120()
            blackhole = blackhole xor op960()
        }

        val trials = 7
        val times120 = DoubleArray(trials)
        val times960 = DoubleArray(trials)
        val allocs120 = ArrayList<Double>(trials)
        val allocs960 = ArrayList<Double>(trials)

        for (t in 0 until trials) {
            val a0 = threadAllocatedBytes()
            val s0 = System.nanoTime()
            var acc1 = 0L
            repeat(batchReps) { acc1 += op120() }
            val e0 = System.nanoTime()
            val a1 = threadAllocatedBytes()
            blackhole = blackhole xor acc1
            times120[t] = (e0 - s0) / 1_000_000.0 / batchReps.toDouble()
            if (a0 != null && a1 != null && a1 >= a0) {
                allocs120 += (a1 - a0).toDouble() / batchReps.toDouble() / 1024.0
            }

            val b0 = threadAllocatedBytes()
            val s1 = System.nanoTime()
            var acc2 = 0L
            repeat(batchReps) { acc2 += op960() }
            val e1 = System.nanoTime()
            val b1 = threadAllocatedBytes()
            blackhole = blackhole xor acc2
            times960[t] = (e1 - s1) / 1_000_000.0 / batchReps.toDouble()
            if (b0 != null && b1 != null && b1 >= b0) {
                allocs960 += (b1 - b0).toDouble() / batchReps.toDouble() / 1024.0
            }
        }

        times120.sort()
        times960.sort()
        allocs120.sort()
        allocs960.sort()

        val med120 = times120[trials / 2]
        val med960 = times960[trials / 2]
        // Floor denominator at 0.02 ms so sub-20us cache-hot ops never divide by timer noise
        val timeRatio = med960 / maxOf(0.02, med120)

        val medAlloc120 = allocs120.takeIf { it.isNotEmpty() }?.get(allocs120.size / 2)
        val medAlloc960 = allocs960.takeIf { it.isNotEmpty() }?.get(allocs960.size / 2)
        val allocRatio = if (medAlloc120 != null && medAlloc960 != null && medAlloc120 > 1.0) {
            medAlloc960 / medAlloc120
        } else {
            null
        }

        return BenchMeasurement(
            domain = domain,
            workload = workload,
            median120Ms = med120,
            median960Ms = med960,
            timeRatio = timeRatio,
            alloc120KiB = medAlloc120,
            alloc960KiB = medAlloc960,
            allocRatio = allocRatio,
            detailNote = detailNote,
        )
    }

    /** Reference pre-optimization O(D^2) VitalRangeMath oracle to pin bit-for-bit equivalence. */
    private fun referenceVitalRangeOracle(
        metric: GooseMetricKey,
        allSortedHistory: List<Pair<LocalDate, Double>>,
        displayDays: List<LocalDate>,
        temp: TemperatureUnit,
    ): VitalRangeMath.VitalRangeSummary {
        val (baseCfg, popRange) = VitalRangeMath.configFor(metric)
        val byDay = allSortedHistory.filter { it.second.isFinite() }.associate { it.first to it.second }
        val allRows = allSortedHistory.filter { it.second.isFinite() }.sortedBy { it.first }
        val absSkinPop = 33.0..36.0

        val evals = displayDays.map { day ->
            val value = byDay[day]
            val priorRows = allRows.filter { it.first.isBefore(day) }.map { it.first.toString() to (it.second as Double?) }
            val paddedHistory = VitalBands.calendarSeries(priorRows, endDayExclusive = day.toString())
            val effectiveCfg = if (metric == GooseMetricKey.SkinTemp && value != null && VitalBands.isAbsoluteSkinTemp(value)) {
                Baselines.metricCfg["skin_temp"]
            } else {
                baseCfg
            }
            val effectivePop = if (metric == GooseMetricKey.SkinTemp && value != null && VitalBands.isAbsoluteSkinTemp(value)) {
                absSkinPop
            } else {
                popRange
            }
            val filteredHistory = if (metric == GooseMetricKey.SkinTemp && value != null) {
                VitalBands.skinTempHistory(value, paddedHistory)
            } else {
                paddedHistory
            }
            if (effectiveCfg == null) {
                val out = value != null && effectivePop != null && !effectivePop.contains(value)
                VitalRangeMath.VitalDayEvaluation(
                    day, value, effectivePop?.start, effectivePop?.endInclusive,
                    effectivePop?.let { (it.start + it.endInclusive) * 0.5 },
                    VitalBands.Basis.POPULATION, 0, out, false, null,
                )
            } else {
                val isLog = effectiveCfg == Baselines.hrvLnCfg || effectiveCfg == Baselines.readinessHRVLnCfg
                val evalHist = if (isLog) filteredHistory.map { it?.let(Baselines::hrvLn) } else filteredHistory
                val state = Baselines.foldHistory(evalHist, effectiveCfg, rejectHardOutliers = !isLog)
                val trusted = state.trusted && state.nValid >= VitalRangeMath.WARMUP_NIGHTS
                if (trusted) {
                    val sigma = Baselines.sigma(state)
                    val loE = state.baseline - VitalBands.sigmaK * sigma
                    val hiE = state.baseline + VitalBands.sigmaK * sigma
                    val lo = if (isLog) exp(loE) else loE
                    val hi = if (isLog) exp(hiE) else hiE
                    val ctr = if (isLog) exp(state.baseline) else state.baseline
                    val out = if (value == null) false else {
                        val ev = if (isLog) Baselines.hrvLn(value) else value
                        ev == null || !(effectiveCfg.minVal <= ev && ev <= effectiveCfg.maxVal) || ev < loE || ev > hiE
                    }
                    VitalRangeMath.VitalDayEvaluation(day, value, lo, hi, ctr, VitalBands.Basis.PERSONAL, state.nValid, out, false, null)
                } else {
                    val out = value != null && effectivePop != null && !effectivePop.contains(value)
                    VitalRangeMath.VitalDayEvaluation(day, value, null, null, null, VitalBands.Basis.POPULATION, state.nValid, out, true, null)
                }
            }
        }
        return VitalRangeMath.VitalRangeSummary(evals, null, popRange, false, 0, evals.count { it.value != null && it.isOutOfRange })
    }

    @Test
    fun vitalRangeMathForwardSweepMatchesReferenceOracleBitForBit() {
        val h120 = buildSyntheticHistory(120)
        for ((metric, pairs) in listOf(
            GooseMetricKey.Hrv to h120.hrvPairs,
            GooseMetricKey.RestingHr to h120.hrvPairs.map { it.first to (50.0 + (it.second % 14.0)) },
            GooseMetricKey.SkinTemp to h120.skinPairs,
            GooseMetricKey.SpO2 to h120.hrvPairs.map { it.first to (96.0 + (it.second % 3.0)) },
        )) {
            val expected = referenceVitalRangeOracle(metric, pairs, h120.allDates, TemperatureUnit.CELSIUS)
            val actual = VitalRangeMath.evaluateSeries(metric, pairs, h120.allDates, TemperatureUnit.CELSIUS)
            assertEquals("daysOutsideCount mismatch for $metric", expected.daysOutsideCount, actual.daysOutsideCount)
            assertEquals("evaluation size mismatch for $metric", expected.evaluations.size, actual.evaluations.size)
            for (idx in expected.evaluations.indices) {
                val e = expected.evaluations[idx]
                val a = actual.evaluations[idx]
                assertEquals("$metric day[$idx] basis", e.basis, a.basis)
                assertEquals("$metric day[$idx] nightsUsed", e.nightsUsed, a.nightsUsed)
                assertEquals("$metric day[$idx] isOutOfRange", e.isOutOfRange, a.isOutOfRange)
                assertEquals("$metric day[$idx] lowerEdge", e.lowerEdge ?: Double.NaN, a.lowerEdge ?: Double.NaN, 1e-12)
                assertEquals("$metric day[$idx] upperEdge", e.upperEdge ?: Double.NaN, a.upperEdge ?: Double.NaN, 1e-12)
                assertEquals("$metric day[$idx] center", e.center ?: Double.NaN, a.center ?: Double.NaN, 1e-12)
            }
        }
    }

    @Test
    fun r2Scaling120dTo960dStaysWithinLinearLogLinearBoundAcrossAllFourDomains() {
        val h120 = buildSyntheticHistory(120)
        val h960 = buildSyntheticHistory(960)

        fun runTrends(h: SyntheticHistory): Long {
            val allBuckets = GooseTrendsAggregator.aggregate(h.trendPoints, GooseChartRange.ALL, h.endDate)
            val y1Buckets = GooseTrendsAggregator.aggregate(h.trendPoints, GooseChartRange.Y1, h.endDate)
            val d90Buckets = GooseTrendsAggregator.aggregate(h.trendPoints, GooseChartRange.D90, h.endDate)
            val prepared = PreparedDailySeries.prepare(
                window = DayWindow(h.startDate, h.endDate.plusDays(1)),
                records = h.dailyCells,
                domainPolicy = DomainPolicy(),
            )
            val hrvRanges = VitalRangeMath.evaluateSeries(GooseMetricKey.Hrv, h.hrvPairs, h.allDates, TemperatureUnit.CELSIUS)
            val skinRanges = VitalRangeMath.evaluateSeries(GooseMetricKey.SkinTemp, h.skinPairs, h.allDates, TemperatureUnit.CELSIUS)
            return (allBuckets.size + y1Buckets.size + d90Buckets.size + prepared.canonicalCount +
                hrvRanges.evaluations.size + skinRanges.evaluations.size).toLong()
        }

        fun runSleep(h: SyntheticHistory): Long {
            val (deduped, comparisons) = WhoopRepository.dedupSleepBlocksWithStats(h.sleepSessions)
            val corridor = GooseSleepCircadianMath.fromCoreNights(
                selectedDate = h.endDate,
                nights = h.coreNights,
                zone = ZoneOffset.UTC,
            )
            return deduped.size.toLong() + comparisons + corridor.nights.size.toLong()
        }

        fun runStrain(h: SyntheticHistory): Long {
            val tl = TrainingLoadEngine.evaluate(h.dailyLoads, through = h.endDate.toString())
            val wh = workoutHistory(
                metric = GooseMetricKey.PeakStrain,
                workouts = h.workouts,
                recordedDays = h.recordedDayIsos,
                from = h.startDate.toString(),
                to = h.endDate.toString(),
                zone = ZoneOffset.UTC,
            )
            val sh = sessionHistory(
                target = h.anchorWorkoutTarget,
                workouts = h.workouts,
                revision = 1L,
                zone = ZoneOffset.UTC,
            )
            return tl.points.size.toLong() + wh.size.toLong() + (sh?.records?.size ?: 0).toLong()
        }

        fun runPkSubstances(h: SyntheticHistory): Long {
            val overlaySummary = PkEngine.evaluateBiometricOverlay(
                compound = PkCompoundCatalog.CAFFEINE,
                confirmedDoses = h.pkInputs,
                dailyRhrBpm = h.rhrByIso,
                dailyHrvMs = h.hrvByIso,
                windowStartDayIso = h.startDate.toString(),
                windowEndDayIso = h.endDate.toString(),
                mealEpochsSec = h.mealEpochsSec,
            )
            val overlaySnap = PkOverlaySnapshot(
                compound = PkCompoundCatalog.CAFFEINE,
                windowStartDayIso = h.startDate.toString(),
                windowEndDayIso = h.endDate.toString(),
                windowDays = h.days,
                lookbackStartEpochSec = h.startDate.atStartOfDay(ZoneOffset.UTC).toEpochSecond(),
                confirmedDoses = h.doseEvents,
                overlay = overlaySummary,
                forecastTail = null,
                activeSchedule = null,
            )
            val metricOverlay = GooseLongitudinalOverlayMath.buildMetricOverlay(
                points = h.chartPoints,
                pkOverlaySnapshot = overlaySnap,
                pkMarkersSnap = h.stepMarkersSnap,
            )
            val byDay = groupDosesByLocalDay(h.doseEvents, ZoneOffset.UTC)
            val marks = ChartDoseMarks(h.startDate, h.endDate, byDay, emptyList())
            val baseReadout = ScrubReadout(primaryLabel = "Dec 1", contextLabel = "", valueText = "62 ms")
            var enrichedLen = 0L
            for (pt in h.chartPoints) {
                enrichedLen += enrichReadoutWithDoses(baseReadout, pt, marks).contextLabel.length
            }
            return overlaySummary.days.size.toLong() + (metricOverlay?.depotPoints?.size ?: 0).toLong() + enrichedLen
        }

        val (_, cmp120) = WhoopRepository.dedupSleepBlocksWithStats(h120.sleepSessions)
        val (_, cmp960) = WhoopRepository.dedupSleepBlocksWithStats(h960.sleepSessions)

        val results = listOf(
            benchmarkPair(
                domain = "Trends",
                workload = "GooseTrendsAggregator (ALL/1Y/90D) + PreparedDailySeries + VitalRangeMath (HRV + SkinTemp)",
                batchReps = 16,
                detailNote = "120d -> 960d daily rows; single-pass EWMA fold",
                op120 = { runTrends(h120) },
                op960 = { runTrends(h960) },
            ),
            benchmarkPair(
                domain = "Sleep",
                workload = "WhoopRepository.dedupSleepBlocks (4*D multi-source blocks) + GooseSleepCircadianMath",
                batchReps = 20,
                detailNote = "AVL interval comparisons: $cmp120 (120d) -> $cmp960 (960d), ratio=${String.format(Locale.US, "%.2f", cmp960.toDouble() / maxOf(1L, cmp120))}x",
                op120 = { runSleep(h120) },
                op960 = { runSleep(h960) },
            ),
            benchmarkPair(
                domain = "Strain",
                workload = "TrainingLoadEngine (CTL/ATL/TSB) + workoutHistory + sessionHistory (2*D sessions)",
                batchReps = 20,
                detailNote = "240 -> 1,920 workouts + 120d -> 960d Banister load",
                op120 = { runStrain(h120) },
                op960 = { runStrain(h960) },
            ),
            benchmarkPair(
                domain = "PK / Substances",
                workload = "PkEngine.evaluateBiometricOverlay (2*D doses, 3*D meals) + LongitudinalOverlay + DoseMarks scrub",
                batchReps = 16,
                detailNote = "240 -> 1,920 doses, 360 -> 2,880 meals, 841 -> 6,721 PK grid samples + D scrub readouts",
                op120 = { runPkSubstances(h120) },
                op960 = { runPkSubstances(h960) },
            ),
        )

        val report = buildString {
            appendLine("=== R2-05 1x -> 8x (120d -> 960d) Scaling Benchmark ===")
            for (r in results) {
                val allocSummary = if (r.alloc120KiB != null && r.alloc960KiB != null && r.allocRatio != null) {
                    String.format(
                        Locale.US,
                        "alloc=%.1f KiB -> %.1f KiB (%.2fx)",
                        r.alloc120KiB,
                        r.alloc960KiB,
                        r.allocRatio,
                    )
                } else {
                    "alloc=n/a"
                }
                appendLine(
                    String.format(
                        Locale.US,
                        "%-16s | 120d=%.3f ms | 960d=%.3f ms | timeRatio=%.2fx (<=9.0x) | %s | %s",
                        r.domain,
                        r.median120Ms,
                        r.median960Ms,
                        r.timeRatio,
                        allocSummary,
                        r.detailNote,
                    ),
                )
            }
        }
        println(report)

        System.getProperty("noop.writeScalingSummary")?.takeIf { it.isNotBlank() }?.let { outPath ->
            File(outPath).apply {
                parentFile?.mkdirs()
                writeText(report, Charsets.UTF_8)
            }
        }

        for (r in results) {
            assertTrue(
                "${r.domain} 960d/120d elapsed ratio (${String.format(Locale.US, "%.2f", r.timeRatio)}x: " +
                    "${String.format(Locale.US, "%.3f", r.median120Ms)} ms -> ${String.format(Locale.US, "%.3f", r.median960Ms)} ms) " +
                    "exceeded 9.0x O(n log n) ceiling",
                r.timeRatio <= 9.0,
            )
            if (r.allocRatio != null) {
                assertTrue(
                    "${r.domain} 960d/120d allocation ratio (${String.format(Locale.US, "%.2f", r.allocRatio)}x) " +
                        "exceeded 9.5x linear memory ceiling",
                    r.allocRatio <= 9.5,
                )
            }
        }
    }
}
