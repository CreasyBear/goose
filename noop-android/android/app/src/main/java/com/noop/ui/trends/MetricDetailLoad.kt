package com.noop.ui.trends

import android.content.Context
import com.noop.analytics.ChargeProvenance
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreMetricDetail
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.core.CoreStoredInputs
import com.noop.core.CoreWorkoutEffort
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitPrefs
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.ui.recovery.VitalRangeMath
import com.noop.ui.strain.GooseWorkoutHrMath
import com.noop.ui.designsystem.chartLocalDayWindow
import com.noop.ui.strain.strainActiveMinutes
import com.noop.ui.strain.strainDayZones
import com.noop.ui.strain.workoutHistory
import com.noop.ui.trends.GooseMetricSeriesLoader.LoadedMetricDetail
import com.noop.ui.trends.GooseMetricSeriesLoader.ShadowDiagnostics
import com.noop.ui.trends.GooseMetricSeriesLoader.SleepStageDayStack
import com.noop.ui.trends.GooseMetricSeriesLoader.buildChartSeries
import com.noop.ui.trends.GooseMetricSeriesLoader.computeDisplayWindow
import com.noop.ui.trends.GooseMetricSeriesLoader.mergeHealthConnectSpo2Points
import com.noop.ui.trends.GooseMetricSeriesLoader.resolveSpo2TagsByDay
import com.noop.ui.trends.GooseMetricSeriesLoader.sevenDayBaselineFor
import com.noop.ui.trends.GooseMetricSeriesLoader.sleepDebtPoints
import com.noop.ui.trends.GooseMetricSeriesLoader.unitSystemFor
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

internal suspend fun loadMetricDetailOnIo(
    context: Context,
    viewModel: AppViewModel,
    metric: GooseMetricKey,
    range: GooseChartRange,
    anchorDate: LocalDate,
    revision: Long,
    zone: ZoneId,
    includeOverlayHrvForCharge: Boolean,
    includeInsights: Boolean,
    includeShadow: Boolean,
    dates: GooseDateFormats = GooseMetricSeriesLoader.tickDates,
): LoadedMetricDetail {
    CoreRead.open(context)
    val effectiveRange = if (metric.supportsRange(range)) range else GooseChartRange.D30
    val lookbackDays = if (effectiveRange == GooseChartRange.ALL) 3650L else effectiveRange.days + 60L
    val historyFrom = anchorDate.minusDays(lookbackDays)
    val fromIso = historyFrom.toString()
    val toIso = anchorDate.toString()

    val recentDays = viewModel.recentDays.value
    val activeStrap = viewModel.activeStrapId
    val personalStressBaseline = NoopPrefs.stressPersonalBaseline(context)

    val coreLedger: CoreSleepDebt.Ledger? = if (metric == GooseMetricKey.SleepDebt || metric == GooseMetricKey.SleepMinutes) {
        runCatchingCancellable { CoreSleepDebt.read(from = historyFrom) }.getOrNull()
    } else null

    val hcSpo2ByDay: Map<String, Double> = if (metric == GooseMetricKey.SpO2) {
        GooseSpo2Data.loadHealthConnectSpo2ByDay(viewModel, fromIso, toIso)
    } else {
        emptyMap()
    }

    val burns = if (metric == GooseMetricKey.CaloriesBurned) {
        CoreEnergyDetail.burns(context, fromIso, toIso, dismissedTrainingWorkouts(context))
    } else emptyList()

    val rawPoints: List<CoreRead.Point> = if (metric == GooseMetricKey.SleepDebt) {
        sleepDebtPoints(coreLedger, anchorDate)
    } else if (metric == GooseMetricKey.CaloriesBurned) {
        burns.mapNotNull { day -> day.total?.let { CoreRead.Point(day.day, it) } }
    } else if (metric == GooseMetricKey.ActiveMinutes) {
        val dismissed = dismissedTrainingWorkouts(context)
        val profileMaxHr = ProfileStore.from(context).refreshHrMax().bpm
        (0L until effectiveRange.days).mapNotNull { offset ->
            val date = anchorDate.minusDays(offset)
            val key = date.toString()
            val effort = CoreWorkoutEffort.readDay(context, key, CoreRead.day(key)?.restingHr, dismissed)?.effort
            val minutes = effort?.creditedMinutes?.takeIf { it.isFinite() && it > 0.0 } ?: run {
                val window = chartLocalDayWindow(date, zone)
                val zoneModel = GooseWorkoutHrMath.zoneModelFor(effort, profileMaxHr, CoreRead.day(key)?.restingHr?.toDouble())
                val zones = strainDayZones(effort, window, zoneModel, viewModel.workouts.value.filter { it.startTs in window.startS until window.endS }) {
                    CoreRead.heartRate(window.startS, window.endS)
                }
                strainActiveMinutes(effort, zones.sumOf { it.minutes })
            }
            minutes?.let { CoreRead.Point(key, it) }
        }.asReversed()
    } else if (metric == GooseMetricKey.Distance || metric == GooseMetricKey.WorkoutMinutes || metric == GooseMetricKey.PeakStrain) {
        workoutHistory(metric, viewModel.workouts.value, recentDays.map { it.day }, fromIso, toIso, zone)
    } else {
        val basePoints = loadRawPoints(
            metric = metric,
            range = effectiveRange,
            anchorDate = anchorDate,
            fromIso = fromIso,
            toIso = toIso,
            recentDays = recentDays,
            revision = revision,
            zone = zone,
            personalStressBaseline = personalStressBaseline,
        )
        if (metric == GooseMetricKey.SpO2 && hcSpo2ByDay.isNotEmpty()) {
            mergeHealthConnectSpo2Points(basePoints, hcSpo2ByDay, recentDays)
        } else {
            basePoints
        }
    }

    val rawHistory: List<Pair<LocalDate, Double>> = rawPoints.mapNotNull { pt ->
        if (!pt.value.isFinite()) return@mapNotNull null
        runCatchingCancellable { LocalDate.parse(pt.day) }.getOrNull()?.let { d ->
            if (!d.isAfter(anchorDate)) d to pt.value else null
        }
    }.sortedBy { it.first }

    // Charge provenance for Charge, HRV, RHR
    val provByDay: Map<LocalDate, ChargeProvenance> = if (
        metric == GooseMetricKey.Charge || metric == GooseMetricKey.Hrv || metric == GooseMetricKey.RestingHr
    ) {
        val provFrom = anchorDate.minusDays(minOf(effectiveRange.days + 30L, 399L)).toString()
        CoreChargeProvenance.forRange(provFrom, toIso).orEmpty().mapNotNull { p ->
            runCatchingCancellable { LocalDate.parse(p.day) }.getOrNull()?.let { it to p }
        }.toMap()
    } else {
        emptyMap()
    }

    val secondaryRawPoints: List<CoreRead.Point> = if (includeOverlayHrvForCharge && metric == GooseMetricKey.Charge) {
        CoreRead.series(CoreRead.Metric.Hrv, fromIso, toIso)
    } else if (metric == GooseMetricKey.CaloriesBurned) {
        burns.mapNotNull { day -> day.active?.let { CoreRead.Point(day.day, it) } }
    } else {
        emptyList()
    }

    val sleepDebtLedger = coreLedger?.asOf(anchorDate)

    val sleepStacks = if (metric in setOf(
            GooseMetricKey.SleepMinutes,
            GooseMetricKey.DeepMinutes,
            GooseMetricKey.RemMinutes,
            GooseMetricKey.LightMinutes,
        )
    ) {
        val stackStart = anchorDate.minusDays(minOf(effectiveRange.days, 30L) - 1L)
        recentDays.mapNotNull { dm ->
            val d = runCatchingCancellable { LocalDate.parse(dm.day) }.getOrNull() ?: return@mapNotNull null
            if (d.isBefore(stackStart) || d.isAfter(anchorDate)) return@mapNotNull null
            val deepKnown = dm.deepMin != null && dm.deepMin.isFinite()
            val remKnown = dm.remMin != null && dm.remMin.isFinite()
            val lightKnown = dm.lightMin != null && dm.lightMin.isFinite()
            if (!deepKnown && !remKnown && !lightKnown) return@mapNotNull null
            val deep = if (deepKnown) dm.deepMin!!.coerceAtLeast(0.0) else 0.0
            val rem = if (remKnown) dm.remMin!!.coerceAtLeast(0.0) else 0.0
            val light = if (lightKnown) dm.lightMin!!.coerceAtLeast(0.0) else 0.0
            SleepStageDayStack(d, deep, rem, light, deepKnown, remKnown, lightKnown)
        }.sortedBy { it.day }
    } else emptyList()

    // SpO2 honesty per-day tag (Calibrated > Health Connect > WHOOP CSV)
    val spo2TagByDay: Map<LocalDate, String> = if (metric == GooseMetricKey.SpO2) {
        resolveSpo2TagsByDay(recentDays, hcSpo2ByDay)
    } else emptyMap()

    val displayWindow = computeDisplayWindow(effectiveRange, anchorDate, rawHistory)
    val displayDays = buildList {
        var d = displayWindow.start
        while (d.isBefore(displayWindow.endExclusive)) {
            add(d)
            d = d.plusDays(1)
        }
    }

    // Vital personal range evaluation for the 5 Health Monitor vitals
    val vitalRange = if (metric in setOf(
            GooseMetricKey.Hrv,
            GooseMetricKey.RestingHr,
            GooseMetricKey.RespRate,
            GooseMetricKey.SkinTemp,
            GooseMetricKey.SpO2,
        )
    ) {
        VitalRangeMath.evaluateSeries(metric, rawHistory, displayDays, UnitPrefs.temperature(context))
    } else null

    val series = buildChartSeries(
        metric = metric,
        range = effectiveRange,
        anchorDate = anchorDate,
        zone = zone,
        revision = revision,
        system = unitSystemFor(context, metric),
        rawPoints = rawPoints,
        rawHistory = rawHistory,
        secondaryRawPoints = secondaryRawPoints,
        provByDay = provByDay,
        vitalRange = vitalRange,
        spo2TagByDay = spo2TagByDay,
        sourceIdentity = activeStrap.ifBlank { "core" },
        personalStressBaseline = personalStressBaseline,
        strainTargetCharge = if (metric == GooseMetricKey.Strain) {
            CoreRead.series(CoreRead.Metric.Charge, toIso, toIso).lastOrNull()?.value
        } else null,
        temp = UnitPrefs.temperature(context),
        dates = dates,
    )

    val insights: CoreMetricDetail.Insights? = if (includeInsights && metric.catalogKey != null && rawHistory.size >= 2) {
        val allPairs = rawHistory.map { it.first.toString() to it.second }
        val windowPairs = rawHistory
            .filter { !it.first.isBefore(displayWindow.start) && it.first.isBefore(displayWindow.endExclusive) }
            .map { it.first.toString() to it.second }
        if (windowPairs.isNotEmpty()) {
            runCatchingCancellable {
                CoreMetricDetail.insights(
                    catalogKey = metric.catalogKey,
                    catalogSource = activeStrap.ifBlank { "core" },
                    series = allPairs,
                    windowed = windowPairs,
                    isAll = effectiveRange == GooseChartRange.ALL,
                    revision = revision.toInt(),
                )
            }.getOrNull()
        } else null
    } else null

    val shadow = if (includeShadow && (metric == GooseMetricKey.Hrv || metric == GooseMetricKey.RestingHr)) {
        loadShadowDiagnostics(viewModel, metric, fromIso, toIso, anchorDate, provByDay)
    } else {
        ShadowDiagnostics()
    }

    return LoadedMetricDetail(
        metric = metric,
        range = effectiveRange,
        anchorDate = anchorDate,
        series = series,
        rawHistory = rawHistory,
        provenanceByDay = provByDay,
        vitalRange = vitalRange,
        insights = insights,
        shadow = shadow,
        sleepDebtLedger = sleepDebtLedger,
        sleepStageStacks = sleepStacks,
        spo2TagByDay = spo2TagByDay,
        includesShadow = includeShadow && (metric == GooseMetricKey.Hrv || metric == GooseMetricKey.RestingHr),
        personalStressBaseline = personalStressBaseline,
        sevenDayBaseline = sevenDayBaselineFor(metric, rawHistory, anchorDate),
    )
}

private suspend fun loadShadowDiagnostics(
    viewModel: AppViewModel,
    metric: GooseMetricKey,
    fromIso: String,
    toIso: String,
    anchorDate: LocalDate,
    provByDay: Map<LocalDate, ChargeProvenance>,
): ShadowDiagnostics {
    val strap = viewModel.activeStrapId
    suspend fun readKey(key: String): List<Pair<LocalDate, Double>> {
        val rows = runCatchingCancellable {
            viewModel.repo.metricSeriesComputedUnion(strap, key, fromIso, toIso)
        }.getOrNull().orEmpty().ifEmpty {
            val computedId = if (strap.endsWith("-noop")) strap else "$strap-noop"
            runCatchingCancellable { CoreStoredInputs.metricSeries(computedId, key, fromIso, toIso) }.getOrNull().orEmpty()
        }
        return rows.mapNotNull { r ->
            if (!r.value.isFinite()) return@mapNotNull null
            runCatchingCancellable { LocalDate.parse(r.day) }.getOrNull()?.let { it to r.value }
        }.sortedBy { it.first }
    }

    return if (metric == GooseMetricKey.Hrv) {
        val lt = readKey("hrv_lt_rmssd")
        val artFrac = readKey("hrv_lt_artefact_frac").lastOrNull { !it.first.isAfter(anchorDate) }?.second
        val ectopic = readKey("hrv_lt_n_ectopic").lastOrNull { !it.first.isAfter(anchorDate) }?.second?.roundToInt()
        val missed = readKey("hrv_lt_n_missed").lastOrNull { !it.first.isAfter(anchorDate) }?.second?.roundToInt()
        val extra = readKey("hrv_lt_n_extra").lastOrNull { !it.first.isAfter(anchorDate) }?.second?.roundToInt()
        val maskCov = readKey("hrv_lt_mask_coverage").lastOrNull { !it.first.isAfter(anchorDate) }?.second
        val lnMap = provByDay.mapNotNull { (d, p) -> p.challengers?.lnRmssd7v60?.let { d to it } }.toMap()
        ShadowDiagnostics(
            hrvLtRmssd = lt,
            latestArtefactFrac = artFrac,
            latestEctopicCount = ectopic,
            latestMissedCount = missed,
            latestExtraCount = extra,
            latestMaskCoverage = maskCov,
            lnRmssd7v60ByDay = lnMap,
        )
    } else {
        val low5 = readKey("rhr_low5")
        val low30 = readKey("rhr_low30")
        ShadowDiagnostics(
            rhrLow5 = low5,
            rhrLow30 = low30,
        )
    }
}
