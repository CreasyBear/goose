package com.noop.ui.trends

import com.noop.ui.presenter.TrendsPresenter
import com.noop.core.CoreGoose
import android.content.Context
import com.noop.analytics.SkinTempDisplay
import com.noop.data.CoreChargeProvenanceRecord
import com.noop.data.CoreMetricInsights
import com.noop.data.CoreReadMetric
import com.noop.data.CoreReadPoint
import com.noop.data.CoreSleepDebtLedger
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.core.runCatchingCancellable
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseChartTimeMath
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitPrefs
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.ui.recovery.VitalBandsBridge
import com.noop.ui.strain.GooseWorkoutHrMath
import com.noop.ui.strain.strainActiveMinutes
import com.noop.ui.strain.strainDayZones
import com.noop.ui.strain.workoutHistory
import com.noop.ui.trends.GooseMetricSeriesLoader.LoadedMetricDetail
import com.noop.ui.trends.GooseMetricSeriesLoader.ShadowDiagnostics
import com.noop.ui.trends.GooseMetricSeriesLoader.SleepStageDayStack
import com.noop.ui.trends.GooseMetricSeriesLoader.buildChartSeries
import com.noop.ui.trends.GooseMetricSeriesLoader.computeDisplayWindow
import com.noop.ui.trends.GooseMetricSeriesLoader.mergeHealthConnectSpo2Points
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
    val effectiveRange = if (metric.supportsRange(range)) range else GooseChartRange.D30
    if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) {
        val lookbackDays = if (effectiveRange == GooseChartRange.ALL) 90L else effectiveRange.days + 30L
        val personal = NoopPrefs.stressPersonalBaseline(context)
        val rawPoints = readDailySeries(context, viewModel, metric, effectiveRange, anchorDate.minusDays(lookbackDays),
            anchorDate, zone, personal).points
        val rawHistory = rawPoints.mapNotNull { pt ->
            pt.value.takeIf { it.isFinite() }?.let { LocalDate.parse(pt.day) to it }
        }.sortedBy { it.first }
        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = metric,
            range = effectiveRange,
            anchorDate = anchorDate,
            zone = zone,
            revision = revision,
            rawPoints = rawPoints,
            rawHistory = rawHistory,
            sourceIdentity = "sample",
            personalStressBaseline = personal,
            system = unitSystemFor(context, metric),
            temp = UnitPrefs.temperature(context),
            dates = dates,
        )
        return GooseMetricSeriesLoader.LoadedMetricDetail(
            metric = metric,
            range = effectiveRange,
            anchorDate = anchorDate,
            series = series,
            rawHistory = rawHistory,
            provenanceByDay = emptyMap(),
            vitalRange = null,
            insights = null,
            shadow = ShadowDiagnostics(),
            sleepDebtLedger = null,
            sleepStageStacks = emptyList(),
            spo2TagByDay = emptyMap(),
            includesShadow = false,
            personalStressBaseline = personal,
            openDays = rawPoints.filter { it.isOpen }.map { LocalDate.parse(it.day) }.toSet(),
            sevenDayBaseline = null,
        )
    }
    val lookbackDays = when {
        effectiveRange == GooseChartRange.ALL -> 3650L
        metric == GooseMetricKey.Stress -> maxOf(effectiveRange.days - 1, 7L)
        else -> effectiveRange.days + 60L
    }
    val historyFrom = anchorDate.minusDays(lookbackDays)
    val fromIso = historyFrom.toString()
    val toIso = anchorDate.toString()

    val recentDays = viewModel.recentDays.value
    val activeStrap = viewModel.activeStrapId
    val personalStressBaseline = NoopPrefs.stressPersonalBaseline(context)

    val daily = readDailySeries(context, viewModel, metric, effectiveRange, historyFrom, anchorDate,
        zone, personalStressBaseline)
    val rawPoints = daily.points
    val burns = daily.burns
    val coreLedger = daily.ledger

    val rawHistory: List<Pair<LocalDate, Double>> = rawPoints.mapNotNull { pt ->
        if (!pt.value.isFinite()) return@mapNotNull null
        runCatchingCancellable { LocalDate.parse(pt.day) }.getOrNull()?.let { d ->
            if (!d.isAfter(anchorDate)) d to pt.value else null
        }
    }.sortedBy { it.first }
    val openDays = rawPoints.filter { it.isOpen }.mapNotNull { runCatchingCancellable { LocalDate.parse(it.day) }.getOrNull() }.toSet()
    val finished = rawHistory.filterNot { it.first in openDays }
    val noteByDay = rawPoints.mapNotNull { pt ->
        val note = metric.dayNote(pt) ?: return@mapNotNull null
        runCatchingCancellable { LocalDate.parse(pt.day) }.getOrNull()?.let { it to note }
    }.toMap()

    // Charge provenance for Charge, HRV, RHR
    val provByDay: Map<LocalDate, CoreChargeProvenanceRecord> = if (
        metric == GooseMetricKey.Charge || metric == GooseMetricKey.Hrv || metric == GooseMetricKey.RestingHr
    ) {
        val provFrom = anchorDate.minusDays(minOf(effectiveRange.days + 30L, 399L)).toString()
        TrendsAndPhysiologyStore.readChargeProvenanceRange(provFrom, toIso).mapNotNull { p ->
            runCatchingCancellable { LocalDate.parse(p.day) }.getOrNull()?.let { it to p }
        }.toMap()
    } else {
        emptyMap()
    }

    val secondaryRawPoints: List<CoreReadPoint> = if (includeOverlayHrvForCharge && metric == GooseMetricKey.Charge) {
        TrendsAndPhysiologyStore.readSeries(CoreReadMetric.Hrv, fromIso, toIso)
    } else if (metric == GooseMetricKey.CaloriesBurned) {
        burns.mapNotNull { day -> day.active?.let { CoreReadPoint(day.day, it) } }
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

    val stageFrom = anchorDate.minusDays(minOf(effectiveRange.days, 30L) - 1L)
    fun stageMean(known: (SleepStageDayStack) -> Boolean, minutes: (SleepStageDayStack) -> Double) =
        GooseBaselines.mean("sleep_stage", sleepStacks.filter(known).map { it.day to minutes(it) }, stageFrom, anchorDate).mean
    val stageAverages = Triple(
        stageMean({ it.deepKnown }) { it.deepMin }, stageMean({ it.remKnown }) { it.remMin },
        stageMean({ it.lightKnown }) { it.lightMin },
    )

    // The 7-day line is the core's rolling week. It carries the last 90 days; older days have none.
    val coreRolling7 = if (TrendsPresenter.coversMetric(metric.name)) {
        runCatchingCancellable {
            val days = rawHistory.filterNot { it.first in openDays }
            TrendsPresenter.rollingWeek(CoreGoose.trends(TrendsPresenter.buildTrendsInputs(mapOf(metric.name to days), anchorDate, zone)), metric.name)
        }.getOrDefault(emptyMap())
    } else emptyMap()

    // SpO2 honesty per-day tag (Calibrated > Health Connect > WHOOP CSV)
    val spo2TagByDay: Map<LocalDate, String> = if (metric == GooseMetricKey.SpO2) {
        rawPoints.mapNotNull { point ->
            val tag = when (point.source) {
                "my-whoop" -> "IMPORTED"
                "health-connect" -> "HEALTH CONNECT"
                "apple-health" -> "APPLE HEALTH"
                else -> point.source ?: return@mapNotNull null
            }
            LocalDate.parse(point.day) to tag
        }.toMap()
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
        VitalBandsBridge.evaluateSeriesViaCore(metric, finished, displayDays, UnitPrefs.temperature(context))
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
            TrendsAndPhysiologyStore.readSeries(CoreReadMetric.Charge, toIso, toIso).lastOrNull()?.value
        } else null,
        temp = UnitPrefs.temperature(context),
        dates = dates,
    )

    val insights: CoreMetricInsights? = if (includeInsights && metric.catalogKey != null && finished.size >= 2) {
        val allPairs = finished.map { it.first.toString() to it.second }
        val windowPairs = finished
            .filter { !it.first.isBefore(displayWindow.start) && it.first.isBefore(displayWindow.endExclusive) }
            .map { it.first.toString() to it.second }
        if (windowPairs.isNotEmpty()) {
            TrendsAndPhysiologyStore.readMetricInsights(
                catalogKey = metric.catalogKey,
                catalogSource = activeStrap.ifBlank { "core" },
                series = allPairs,
                windowed = windowPairs,
                isAll = effectiveRange == GooseChartRange.ALL,
                revision = revision.toInt(),
                // The window's length asks the rule for how many days its average needs; the whole history has none.
                windowDays = effectiveRange.days.toInt().takeIf { effectiveRange != GooseChartRange.ALL },
            )
        } else null
    } else null

    val shadow = if (includeShadow && (metric == GooseMetricKey.Hrv || metric == GooseMetricKey.RestingHr)) {
        loadShadowDiagnostics(viewModel, metric, fromIso, toIso, anchorDate, provByDay)
    } else {
        ShadowDiagnostics()
    }

    val sevenDay = GooseBaselines.weekMean(metric, finished, anchorDate, zone)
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
        stageAverages = stageAverages,
        coreRolling7 = coreRolling7,
        spo2TagByDay = spo2TagByDay,
        includesShadow = includeShadow && (metric == GooseMetricKey.Hrv || metric == GooseMetricKey.RestingHr),
        personalStressBaseline = personalStressBaseline,
        sevenDayBaseline = sevenDay.mean,
        comparisonNotLoaded = sevenDay.notLoaded,
        openDays = openDays,
        noteByDay = noteByDay,
    )
}

private suspend fun loadShadowDiagnostics(
    viewModel: AppViewModel,
    metric: GooseMetricKey,
    fromIso: String,
    toIso: String,
    anchorDate: LocalDate,
    provByDay: Map<LocalDate, CoreChargeProvenanceRecord>,
): ShadowDiagnostics {
    val strap = viewModel.activeStrapId
    suspend fun readKey(key: String): List<Pair<LocalDate, Double>> {
        val repoRef = viewModel.let { it.repo }
        val rows = TrendsAndPhysiologyStore.readStoredMetricSeries(repoRef, strap, key, fromIso, toIso)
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

/** Shared by Trends rows, the chart detail loader and History. Supplemental
 * chart data stays attached to the exact reading from which it was derived. */
internal data class DailySeries(
    val points: List<CoreReadPoint>,
    val ledger: CoreSleepDebtLedger? = null,
    val burns: List<com.noop.data.CoreEnergyDailyBurn> = emptyList(),
)

internal suspend fun readDailySeries(
    context: Context,
    viewModel: AppViewModel,
    metric: GooseMetricKey,
    range: GooseChartRange,
    historyFrom: LocalDate,
    anchorDate: LocalDate,
    zone: ZoneId,
    personalStressBaseline: Boolean,
): DailySeries {
    val fromIso = historyFrom.toString()
    val toIso = anchorDate.toString()
    val sample = com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)
    if (sample) {
        val today = com.noop.domain.GooseSessionClocks.current().capture(zone).logicalDay
        val fixture = com.noop.ui.today.GooseSampleSandbox.fixtureFor(context, today, zone)
        return DailySeries(GooseMetricSeriesLoader.sampleMetricPoints(fixture, metric, historyFrom, anchorDate))
    }
    TrendsAndPhysiologyStore.openCoreRead(context)
    val recentDays = viewModel.recentDays.value
    val coreLedger: CoreSleepDebtLedger? = if (metric == GooseMetricKey.SleepDebt || metric == GooseMetricKey.SleepMinutes) {
        TrendsAndPhysiologyStore.readSleepDebtLedger(historyFrom)
    } else null

    val hcSpo2ByDay: Map<String, Double> = if (metric == GooseMetricKey.SpO2) {
        GooseSpo2Data.loadHealthConnectSpo2ByDay(viewModel, fromIso, toIso)
    } else {
        emptyMap()
    }

    val burns = if (metric == GooseMetricKey.CaloriesBurned) {
        TrendsAndPhysiologyStore.readEnergyBurns(context, fromIso, toIso, dismissedTrainingWorkouts(context))
    } else emptyList()

    val rawPoints: List<CoreReadPoint> = if (metric == GooseMetricKey.SleepDebt) {
        sleepDebtPoints(coreLedger, anchorDate)
    } else if (metric == GooseMetricKey.CaloriesBurned) {
        burns.mapNotNull { day -> day.total?.let { CoreReadPoint(day.day, it) } }
    } else if (metric == GooseMetricKey.ActiveMinutes) {
        val dismissed = dismissedTrainingWorkouts(context)
        (0L..java.time.temporal.ChronoUnit.DAYS.between(historyFrom, anchorDate)).mapNotNull { offset ->
            val date = anchorDate.minusDays(offset)
            val key = date.toString()
            val restingHr = TrendsAndPhysiologyStore.readDay(context, key)?.restingHr
            val effort = TrendsAndPhysiologyStore.readDayEffort(context, key, restingHr, dismissed)?.effort
            val minutes = effort?.creditedMinutes?.takeIf { it.isFinite() && it >= 0.0 } ?: run {
                val window = GooseChartTimeMath.localDayWindow(date, zone)
                val zoneModel = GooseWorkoutHrMath.zoneModel(TrendsAndPhysiologyStore.readHeartZones(context, date))
                val preloadedHr = if (effort?.zoneMinutes?.size == 5) {
                    emptyList()
                } else {
                    TrendsAndPhysiologyStore.readHeartRate(context, window.startS, window.endS)
                }
                val zones = strainDayZones(effort, window, zoneModel, viewModel.workouts.value.filter { it.startTs in window.startS until window.endS }) {
                    preloadedHr
                }
                strainActiveMinutes(effort, zones.sumOf { it.minutes })
            }
            minutes?.let { CoreReadPoint(key, it) }
        }.asReversed()
    } else if (metric == GooseMetricKey.Distance || metric == GooseMetricKey.WorkoutMinutes || metric == GooseMetricKey.PeakStrain) {
        workoutHistory(metric, viewModel.workouts.value, recentDays.map { it.day }, fromIso, toIso, zone)
    } else {
        val basePoints = loadRawPoints(
            metric = metric,
            range = range,
            anchorDate = anchorDate,
            fromIso = fromIso,
            toIso = toIso,
            recentDays = recentDays,
            zone = zone,
            personalStressBaseline = personalStressBaseline,
        )
        if (metric == GooseMetricKey.SpO2 && hcSpo2ByDay.isNotEmpty()) {
            mergeHealthConnectSpo2Points(basePoints, hcSpo2ByDay, recentDays)
        } else {
            basePoints
        }
    }


    val admitted = rawPoints.asSequence().filter { point ->
        point.value.isFinite() && point.day in fromIso..toIso &&
            runCatchingCancellable { LocalDate.parse(point.day) }.isSuccess
    }.associateBy { it.day }.values.sortedBy { it.day }
    if (metric == GooseMetricKey.SkinTemp && admitted.isNotEmpty()) {
        val kind = SkinTempDisplay.kind(admitted.last().value)
        return DailySeries(admitted.filter { SkinTempDisplay.kind(it.value) == kind })
    }
    return DailySeries(admitted, coreLedger, burns)
}
