package com.noop.ui.goose

import android.content.Context
import com.noop.analytics.ChargeChallengerSummary
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.RestTraitLookup
import com.noop.analytics.SleepDebt
import com.noop.analytics.SleepDebtLedger
import com.noop.analytics.VitalBands
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreMetricDetail
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.core.CoreSleepProvenance
import com.noop.core.CoreStoredInputs
import com.noop.core.CoreStress
import com.noop.core.CoreReaderState
import com.noop.data.DailyMetric
import com.noop.ui.AppViewModel
import com.noop.prefs.NoopPrefs
import com.noop.ui.logicalDayNow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.noop.core.runCatchingCancellable

/**
 * IO-layer loader for multi-horizon metrics, personal ranges, W5.2 shadow diagnostics,
 * W5.4 Charge provenance, dated Sleep Balance/Debt, and `CoreMetricDetail.insights`.
 * Blocking core calls run strictly on `Dispatchers.IO` from callers.
 */
object GooseMetricSeriesLoader {

    private val shortDateFmt = DateTimeFormatter.ofPattern("MMM d", Locale.US)

    internal data class DailyCacheKey(
        val metric: GooseMetricKey,
        val day: String,
        val revision: Long,
        val personalStressBaseline: Boolean = false,
    )

    internal fun stressCacheKey(day: String, revision: Long, personalStressBaseline: Boolean): DailyCacheKey =
        DailyCacheKey(GooseMetricKey.Stress, day, revision, personalStressBaseline = personalStressBaseline)

    // Bounded in-memory cache for expensive per-day RPCs (Stress & SRI over 7D/14D/30D).
    private val perDayValueCache = ConcurrentHashMap<DailyCacheKey, Double>()
    private val perDayMissCache = ConcurrentHashMap<DailyCacheKey, Boolean>()

    data class DatedSleepBalance(
        val points: List<CoreRead.Point>,
        val ledger: SleepDebtLedger,
        val asOfDate: LocalDate,
        val balanceText: String,
        val needText: String,
    )

    /**
     * Pure, dated Sleep Balance / Debt builder cut off strictly at [anchorDate].
     * Retains every actual night's calendar date (never subtracts array offsets across wear gaps
     * and never projects today's undated ledger onto historical dates).
     */
    fun computeDatedSleepBalance(
        sleepPoints: List<CoreRead.Point>,
        needMinByDay: Map<String, Double>,
        anchorDate: LocalDate,
    ): DatedSleepBalance {
        val byDate = LinkedHashMap<LocalDate, Double>()
        for (pt in sleepPoints) {
            if (!pt.value.isFinite() || pt.value <= 0.0) continue
            val d = runCatching { LocalDate.parse(pt.day) }.getOrNull() ?: continue
            if (!d.isAfter(anchorDate)) {
                byDate[d] = pt.value
            }
        }
        val sorted = byDate.entries.sortedBy { it.key }
        val traits = RestTraitLookup(needMinByDay = needMinByDay, consistencyPctByDay = emptyMap())
        val deltaPoints = sorted.map { (day, sleptMin) ->
            val needMin = traits.needHoursFor(day.toString()) * 60.0
            CoreRead.Point(day.toString(), sleptMin - needMin)
        }
        val asOfNeedHours = traits.needHoursFor(anchorDate.toString())
        val ledger = SleepDebt.ledger(
            series = sorted.map { (day, sleptMin) -> day.toString() to sleptMin },
            needHours = asOfNeedHours,
        )
        return DatedSleepBalance(
            points = deltaPoints,
            ledger = ledger,
            asOfDate = anchorDate,
            balanceText = formatSleepDebtSigned(ledger.balanceMin),
            needText = formatSleepDebtDuration(ledger.needMin),
        )
    }

    internal fun toCoreSleepDebtLedger(balance: DatedSleepBalance): CoreSleepDebt.Ledger? {
        val l = balance.ledger
        if (l.nightCount <= 0) return null
        val onTarget = l.magnitudeMin < SleepDebt.ON_TARGET_BAND_MIN
        val tone = if (onTarget || !l.isDebt) "positive" else if (l.magnitudeMin < 180.0) "warning" else "critical"
        val headline = if (onTarget) "On target" else "≈${formatSleepDebtDuration(l.magnitudeMin)}"
        val tag = if (!onTarget && l.isDebt) "sleep debt" else "balanced"
        return CoreSleepDebt.Ledger(
            nightCount = l.nightCount,
            onTarget = onTarget,
            isDebt = l.isDebt,
            deltas = l.nights.map { it.deltaMin },
            headline = headline,
            tag = tag,
            read = "",
            balanceText = balance.balanceText,
            needText = balance.needText,
            tone = tone,
        )
    }

    internal fun formatSleepDebtSigned(minutes: Double): String {
        if (!minutes.isFinite() || abs(minutes) < 1.0) return "0m"
        return "${if (minutes >= 0.0) "+" else "−"}${formatSleepDebtDuration(abs(minutes))}"
    }

    internal fun formatSleepDebtDuration(minutes: Double): String {
        if (!minutes.isFinite()) return "—"
        val m = minutes.roundToInt().coerceAtLeast(0)
        return if (m < 60) "${m}m" else "${m / 60}h ${m % 60}m"
    }

    suspend fun loadDatedSleepDebtLedger(
        viewModel: AppViewModel,
        anchorDate: LocalDate,
    ): CoreSleepDebt.Ledger? = withContext(Dispatchers.IO) {
        val fromIso = anchorDate.minusDays(120L).toString()
        val toIso = anchorDate.toString()
        val sleepPts = loadDatedSleepPoints(fromIso, toIso, viewModel.recentDays.value)
        val needMap = loadSleepNeedMap(viewModel, fromIso, toIso)
        toCoreSleepDebtLedger(computeDatedSleepBalance(sleepPts, needMap, anchorDate))
    }

    private fun loadDatedSleepPoints(
        fromIso: String,
        toIso: String,
        recentDays: List<DailyMetric>,
    ): List<CoreRead.Point> {
        val coreSleep = runCatching { CoreRead.series(CoreRead.Metric.SleepMinutes, fromIso, toIso) }.getOrDefault(emptyList())
        val merged = LinkedHashMap<String, Double>()
        for (dm in recentDays) {
            val mins = dm.totalSleepMin?.takeIf { it.isFinite() && it > 0.0 } ?: continue
            if (dm.day in fromIso..toIso) merged[dm.day] = mins
        }
        for (pt in coreSleep) {
            if (pt.value.isFinite() && pt.value > 0.0) merged[pt.day] = pt.value
        }
        return merged.entries.sortedBy { it.key }.map { CoreRead.Point(it.key, it.value) }
    }

    private suspend fun loadSleepNeedMap(
        viewModel: AppViewModel,
        fromIso: String,
        toIso: String,
    ): Map<String, Double> {
        val strap = viewModel.activeStrapId
        val rows = runCatchingCancellable {
            viewModel.repo.metricSeriesComputedUnion(strap, RestTraitLookup.NEED_KEY, fromIso, toIso)
        }.getOrNull().orEmpty().ifEmpty {
            val computedId = if (strap.endsWith("-noop")) strap else "$strap-noop"
            runCatchingCancellable { CoreStoredInputs.metricSeries(computedId, RestTraitLookup.NEED_KEY, fromIso, toIso) }.getOrNull().orEmpty()
        }
        return rows.mapNotNull { r ->
            if (!r.value.isFinite() || r.value <= 0.0) null else r.day to r.value
        }.toMap()
    }

    data class SleepStageDayStack(
        val day: LocalDate,
        val deepMin: Double,
        val remMin: Double,
        val lightMin: Double,
        val deepKnown: Boolean = true,
        val remKnown: Boolean = true,
        val lightKnown: Boolean = true,
    )

    data class ShadowDiagnostics(
        val hrvLtRmssd: List<Pair<LocalDate, Double>> = emptyList(),
        val rhrLow5: List<Pair<LocalDate, Double>> = emptyList(),
        val rhrLow30: List<Pair<LocalDate, Double>> = emptyList(),
        val latestArtefactFrac: Double? = null,
        val latestEctopicCount: Int? = null,
        val latestMissedCount: Int? = null,
        val latestExtraCount: Int? = null,
        val latestMaskCoverage: Double? = null,
        val lnRmssd7v60ByDay: Map<LocalDate, ChargeChallengerSummary.LnRmssd7v60> = emptyMap(),
    )

    data class LoadedMetricDetail(
        val metric: GooseMetricKey,
        val range: GooseChartRange,
        val anchorDate: LocalDate,
        val series: GooseChartSeries,
        val rawHistory: List<Pair<LocalDate, Double>>,
        val provenanceByDay: Map<LocalDate, ChargeProvenance>,
        val vitalRange: GooseVitalRangeMath.VitalRangeSummary?,
        val insights: CoreMetricDetail.Insights?,
        val shadow: ShadowDiagnostics,
        val sleepDebtLedger: CoreSleepDebt.Ledger?,
        val sleepStageStacks: List<SleepStageDayStack>,
        val spo2TagByDay: Map<LocalDate, String>,
        val includesShadow: Boolean = false,
        val personalStressBaseline: Boolean = false,
    )

    suspend fun loadMetricDetail(
        context: Context,
        viewModel: AppViewModel,
        metric: GooseMetricKey,
        range: GooseChartRange,
        anchorDate: LocalDate,
        revision: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        includeOverlayHrvForCharge: Boolean = false,
        includeInsights: Boolean = true,
        includeShadow: Boolean = false,
    ): LoadedMetricDetail = withContext(Dispatchers.IO) {
        CoreRead.open(context)
        val effectiveRange = if (metric.supportsRange(range)) range else GooseChartRange.D30
        val lookbackDays = if (effectiveRange == GooseChartRange.ALL) 3650L else effectiveRange.days + 60L
        val historyFrom = anchorDate.minusDays(lookbackDays)
        val fromIso = historyFrom.toString()
        val toIso = anchorDate.toString()

        val recentDays = viewModel.recentDays.value
        val activeStrap = viewModel.activeStrapId
        val personalStressBaseline = NoopPrefs.stressPersonalBaseline(context)

        val datedSleepBalance: DatedSleepBalance? = if (metric == GooseMetricKey.SleepDebt || metric == GooseMetricKey.SleepMinutes) {
            val debtFromIso = minOf(historyFrom, anchorDate.minusDays(120L)).toString()
            val sleepPts = loadDatedSleepPoints(debtFromIso, toIso, recentDays)
            val needMap = loadSleepNeedMap(viewModel, debtFromIso, toIso)
            computeDatedSleepBalance(sleepPts, needMap, anchorDate)
        } else null

        val hcSpo2ByDay: Map<String, Double> = if (metric == GooseMetricKey.SpO2) {
            GooseSpo2Data.loadHealthConnectSpo2ByDay(viewModel, fromIso, toIso)
        } else {
            emptyMap()
        }

        val rawPoints: List<CoreRead.Point> = if (metric == GooseMetricKey.SleepDebt) {
            datedSleepBalance?.points.orEmpty()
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

        // Optional curated Charge + HRV overlay
        val overlayHrvPoints: List<CoreRead.Point> = if (includeOverlayHrvForCharge && metric == GooseMetricKey.Charge) {
            CoreRead.series(CoreRead.Metric.Hrv, fromIso, toIso)
        } else {
            emptyList()
        }

        // Never project today's undated CoreSleepDebt ledger onto historical dates (`P1 #2`).
        val sleepDebtLedger = if (metric == GooseMetricKey.SleepDebt || metric == GooseMetricKey.SleepMinutes) {
            if (anchorDate == logicalDayNow()) {
                runCatchingCancellable { CoreSleepDebt.read() }.getOrNull()
                    ?: datedSleepBalance?.let(::toCoreSleepDebtLedger)
            } else {
                datedSleepBalance?.let(::toCoreSleepDebtLedger)
            }
        } else null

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
            GooseVitalRangeMath.evaluateSeries(metric, rawHistory, displayDays)
        } else null

        val series = buildChartSeries(
            metric = metric,
            range = effectiveRange,
            anchorDate = anchorDate,
            zone = zone,
            revision = revision,
            rawPoints = rawPoints,
            rawHistory = rawHistory,
            overlayHrvPoints = overlayHrvPoints,
            provByDay = provByDay,
            vitalRange = vitalRange,
            spo2TagByDay = spo2TagByDay,
            sourceIdentity = activeStrap.ifBlank { "core" },
            personalStressBaseline = personalStressBaseline,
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

        LoadedMetricDetail(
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

    private fun loadRawPoints(
        metric: GooseMetricKey,
        range: GooseChartRange,
        anchorDate: LocalDate,
        fromIso: String,
        toIso: String,
        recentDays: List<DailyMetric>,
        revision: Long,
        zone: ZoneId,
        personalStressBaseline: Boolean,
    ): List<CoreRead.Point> {
        val coreMetric = metric.coreReadMetric
        if (coreMetric != null) {
            val raw = CoreRead.series(coreMetric, fromIso, toIso)
            return if (metric == GooseMetricKey.Strain) {
                raw.mapNotNull { pt ->
                    GooseLogic.effortToWhoopStrain(pt.value)?.let { CoreRead.Point(pt.day, it) }
                }
            } else {
                raw
            }
        }

        return when (metric) {
            GooseMetricKey.SleepEfficiency -> recentDays.mapNotNull { d ->
                val eff = d.efficiency?.takeIf { it.isFinite() } ?: return@mapNotNull null
                val pct = if (eff <= 1.0) eff * 100.0 else eff
                CoreRead.Point(d.day, pct.coerceIn(0.0, 100.0))
            }
            GooseMetricKey.DeepMinutes -> recentDays.mapNotNull { d ->
                d.deepMin?.takeIf { it.isFinite() && it >= 0.0 }?.let { CoreRead.Point(d.day, it) }
            }
            GooseMetricKey.RemMinutes -> recentDays.mapNotNull { d ->
                d.remMin?.takeIf { it.isFinite() && it >= 0.0 }?.let { CoreRead.Point(d.day, it) }
            }
            GooseMetricKey.LightMinutes -> recentDays.mapNotNull { d ->
                d.lightMin?.takeIf { it.isFinite() && it >= 0.0 }?.let { CoreRead.Point(d.day, it) }
            }
            GooseMetricKey.SleepDebt -> emptyList()
            GooseMetricKey.Midsleep -> {
                val fromSec = LocalDate.parse(fromIso).minusDays(1).atStartOfDay(zone).toEpochSecond()
                val toSec = anchorDate.plusDays(1).atStartOfDay(zone).toEpochSecond()
                val nights = CoreRead.nights(fromSec, toSec)
                val byDay = LinkedHashMap<LocalDate, CoreRead.Night>()
                for (n in nights) {
                    val wakeDay = Instant.ofEpochSecond(n.endTs).atZone(zone).toLocalDate()
                    val existing = byDay[wakeDay]
                    if (existing == null || (n.endTs - n.startTs) > (existing.endTs - existing.startTs)) {
                        byDay[wakeDay] = n
                    }
                }
                byDay.entries.sortedBy { it.key }.map { (day, n) ->
                    val midTs = (n.startTs + n.endTs) / 2L
                    val zdt = Instant.ofEpochSecond(midTs).atZone(zone)
                    var mins = zdt.hour * 60 + zdt.minute
                    // Unwrap pre-midnight midpoints around 00:00 so 23:30 sits adjacent to 00:30.
                    if (mins >= 18 * 60) mins -= 24 * 60
                    CoreRead.Point(day.toString(), mins.toDouble())
                }
            }
            GooseMetricKey.Sri -> {
                val span = minOf(range.days, 30L).toInt()
                (0 until span).mapNotNull { back ->
                    val d = anchorDate.minusDays((span - 1 - back).toLong())
                    val iso = d.toString()
                    val cacheKey = DailyCacheKey(GooseMetricKey.Sri, iso, revision)
                    val cached = perDayValueCache[cacheKey]
                    val v = when {
                        cached != null -> cached
                        perDayMissCache.containsKey(cacheKey) -> null
                        else -> {
                            val fetched = runCatching {
                                CoreSleepProvenance.regularityForDay(iso, windowDays = 7)?.sri
                            }.getOrNull()?.takeIf { it.isFinite() }
                            if (fetched != null) perDayValueCache[cacheKey] = fetched
                            else perDayMissCache[cacheKey] = true
                            fetched
                        }
                    }
                    v?.let { CoreRead.Point(iso, it) }
                }
            }
            GooseMetricKey.Stress -> {
                val span = minOf(range.days, 30L).toInt()
                (0 until span).mapNotNull { back ->
                    val d = anchorDate.minusDays((span - 1 - back).toLong())
                    val iso = d.toString()
                    val cacheKey = stressCacheKey(iso, revision, personalStressBaseline)
                    val cached = perDayValueCache[cacheKey]
                    val v = when {
                        cached != null -> cached
                        perDayMissCache.containsKey(cacheKey) -> null
                        else -> {
                            val fetched = if (CoreReaderState.coreAvailable) {
                                runCatching {
                                    CoreStress.day(iso, personalBaseline = personalStressBaseline)?.result?.dayMean
                                }.getOrNull()?.takeIf { it.isFinite() }
                            } else null
                            if (fetched != null) perDayValueCache[cacheKey] = fetched
                            else perDayMissCache[cacheKey] = true
                            fetched
                        }
                    }
                    v?.let { CoreRead.Point(iso, it) }
                }
            }
            else -> emptyList()
        }
    }

    private fun computeDisplayWindow(
        range: GooseChartRange,
        anchorDate: LocalDate,
        rawHistory: List<Pair<LocalDate, Double>>,
    ): DayWindow {
        val endExcl = anchorDate.plusDays(1)
        val start = when (range) {
            GooseChartRange.D7 -> anchorDate.minusDays(6)
            GooseChartRange.D14 -> anchorDate.minusDays(13)
            GooseChartRange.D30 -> anchorDate.minusDays(29)
            GooseChartRange.D90 -> anchorDate.minusDays(89)
            GooseChartRange.Y1 -> endExcl.minusYears(1)
            GooseChartRange.ALL -> rawHistory.firstOrNull()?.first ?: anchorDate.minusDays(29)
        }
        return DayWindow(start, endExcl)
    }

    fun buildChartSeries(
        metric: GooseMetricKey,
        range: GooseChartRange,
        anchorDate: LocalDate,
        zone: ZoneId,
        revision: Long,
        rawPoints: List<CoreRead.Point>,
        rawHistory: List<Pair<LocalDate, Double>>,
        overlayHrvPoints: List<CoreRead.Point> = emptyList(),
        provByDay: Map<LocalDate, ChargeProvenance> = emptyMap(),
        vitalRange: GooseVitalRangeMath.VitalRangeSummary? = null,
        spo2TagByDay: Map<LocalDate, String> = emptyMap(),
        sourceIdentity: String = "core",
        personalStressBaseline: Boolean = false,
    ): GooseChartSeries {
        val isBucketed = range == GooseChartRange.Y1 || range == GooseChartRange.ALL
        val buckets = GooseTrendsAggregator.aggregate(rawPoints, range, anchorDate)
        val overlayBuckets = if (overlayHrvPoints.isNotEmpty()) {
            GooseTrendsAggregator.aggregate(overlayHrvPoints, range, anchorDate)
        } else emptyList()
        val overlayByStart = overlayBuckets.associateBy { it.startDay }

        val vitalEvalByDay = vitalRange?.evaluations?.associateBy { it.day }.orEmpty()
        val isPersonalVital = vitalRange != null && metric != GooseMetricKey.SpO2

        fun isTrustedPersonalEval(ev: GooseVitalRangeMath.VitalDayEvaluation?): Boolean =
            ev != null && ev.basis == VitalBands.Basis.PERSONAL && !ev.isWarmingUp &&
                ev.lowerEdge != null && ev.upperEdge != null

        fun bucketAllDaysTrusted(startD: LocalDate?, endD: LocalDate?): Boolean {
            if (startD == null || endD == null || endD.isBefore(startD)) return false
            var d: LocalDate = startD
            while (!d.isAfter(endD)) {
                if (!isTrustedPersonalEval(vitalEvalByDay[d])) return false
                d = d.plusDays(1)
            }
            return true
        }

        fun bucketWarmupEval(startD: LocalDate?, endD: LocalDate?): GooseVitalRangeMath.VitalDayEvaluation? {
            if (startD == null || endD == null || endD.isBefore(startD)) return null
            var lastWarmup: GooseVitalRangeMath.VitalDayEvaluation? = null
            var d: LocalDate = startD
            while (!d.isAfter(endD)) {
                val ev = vitalEvalByDay[d]
                if (ev != null && ev.isWarmingUp) {
                    lastWarmup = ev
                }
                d = d.plusDays(1)
            }
            return lastWarmup
        }

        // Rolling leak-free baseline per daily point
        val displayDays = buckets.mapNotNull { runCatching { LocalDate.parse(it.endDay) }.getOrNull() }
        val rollingBaselines = if (!isBucketed && displayDays.isNotEmpty()) {
            GooseBaselineMath.rollingPriorBands(rawHistory, displayDays, windowDays = 30, minN = 7)
        } else emptyList()

        // Canonical daily calendar window spanning the displayed buckets (`C10`)
        val firstBucketStart = buckets.firstOrNull()?.let { runCatching { LocalDate.parse(it.startDay) }.getOrNull() }
        val lastBucketEnd = buckets.lastOrNull()?.let { runCatching { LocalDate.parse(it.endDay) }.getOrNull() }
        val displayWindow = if (firstBucketStart != null && lastBucketEnd != null && !lastBucketEnd.isBefore(firstBucketStart)) {
            DayWindow(firstBucketStart, lastBucketEnd.plusDays(1))
        } else {
            computeDisplayWindow(range, anchorDate, rawHistory)
        }
        val canonicalDaily = PreparedDailySeries.prepare(
            window = displayWindow,
            records = rawHistory.map { (d, v) -> DailyCell(d, ValueState.Measured(v)) },
            domainPolicy = metric.domainPolicy(),
        )
        val totalSpanDays = displayWindow.dayCount.coerceAtLeast(1).toDouble()

        val n = buckets.size.coerceAtLeast(1)
        val chartPoints = buckets.mapIndexed { idx, b ->
            val startD = runCatching { LocalDate.parse(b.startDay) }.getOrNull()
            val endD = runCatching { LocalDate.parse(b.endDay) }.getOrNull()
            val minD = b.minDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val maxD = b.maxDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val startFrac: Double
            val endFrac: Double
            val xFrac: Double
            if (isBucketed && startD != null && endD != null && displayWindow.isValid) {
                val sOff = ChronoUnit.DAYS.between(displayWindow.start, startD).toDouble().coerceIn(0.0, totalSpanDays)
                val eOff = (ChronoUnit.DAYS.between(displayWindow.start, endD) + 1L).toDouble().coerceIn(sOff, totalSpanDays)
                startFrac = sOff / totalSpanDays
                endFrac = eOff / totalSpanDays
                xFrac = ((startFrac + endFrac) * 0.5).coerceIn(0.0, 1.0)
            } else {
                startFrac = idx.toDouble() / n.toDouble()
                endFrac = (idx + 1).toDouble() / n.toDouble()
                xFrac = if (n == 1) 0.5 else (idx.toDouble() + 0.5) / n.toDouble()
            }
            val prov = endD?.let { provByDay[it] }
            val bucketFullyTrusted = !isPersonalVital || bucketAllDaysTrusted(startD, endD ?: startD)
            val vEval = when {
                isPersonalVital && isBucketed && !bucketFullyTrusted -> bucketWarmupEval(startD, endD ?: startD)
                else -> endD?.let { vitalEvalByDay[it] }
            }
            val rollingBase = rollingBaselines.getOrNull(idx)

            val quality: PointQuality
            val qualityTag: String?
            var isOutOfRange = false

            when {
                b.isGap -> {
                    quality = if (metric == GooseMetricKey.Charge && prov != null) {
                        PointQuality.UNSCORED
                    } else {
                        PointQuality.GAP
                    }
                    qualityTag = if (metric == GooseMetricKey.Charge && prov != null) {
                        GooseChargeProvenanceText.missingChargeRow(prov)?.let { "${it.first} · ${it.second}" } ?: "NO DATA"
                    } else {
                        "NO DATA"
                    }
                }
                vEval != null && vEval.isOutOfRange -> {
                    quality = PointQuality.OUT_OF_RANGE
                    qualityTag = vEval.deviationText ?: "OUTSIDE RANGE"
                    isOutOfRange = true
                }
                vEval != null && vEval.isWarmingUp -> {
                    quality = PointQuality.WARMING_UP
                    qualityTag = vEval.deviationText
                }
                metric == GooseMetricKey.Charge && prov?.confidence == "low" -> {
                    quality = PointQuality.LOW_CONFIDENCE
                    val firstCause = GooseChargeProvenanceText.lowConfidenceCauseLines(prov).firstOrNull()
                    qualityTag = if (firstCause != null) "LOW CONF · $firstCause" else "LOW CONF"
                }
                metric == GooseMetricKey.SpO2 && endD != null &&
                    (spo2TagByDay[endD] == "WHOOP CSV" || spo2TagByDay[endD] == "HEALTH CONNECT") -> {
                    quality = PointQuality.IMPORTED
                    qualityTag = spo2TagByDay[endD]
                }
                b.isPartialCoverage -> {
                    quality = PointQuality.SCORED
                    qualityTag = "${b.sampleCount} OF ${b.expectedDays} NIGHTS"
                }
                else -> {
                    quality = PointQuality.SCORED
                    qualityTag = if (vEval != null) vEval.deviationText else null
                }
            }

            val deltaText: String? = when {
                b.isGap -> null
                vEval != null && !vEval.isWarmingUp && vEval.center != null -> {
                    val dStr = metric.formatDelta(b.value!! - vEval.center)
                    if (vEval.isOutOfRange) vEval.deviationText else dStr?.let { "$it vs baseline" }
                }
                rollingBase is BaselineResult.Available && b.value != null -> {
                    val readout = GooseBaselineMath.evaluateDelta(
                        selectedState = ValueState.Measured(b.value),
                        baseline = rollingBase,
                        unit = metric.unit,
                        isPercentagePoints = metric.isPercentagePoints,
                    )
                    metric.formatDelta(readout.absoluteDelta)?.let { "$it vs 30D" }
                }
                else -> null
            }

            val secVal = overlayByStart[b.startDay]?.value?.takeIf { it.isFinite() }

            ChartPoint(
                xKey = b.label,
                xFraction = xFrac,
                day = startD,
                endDay = endD,
                value = b.value,
                min = b.minValue,
                max = b.maxValue,
                minDay = minD,
                maxDay = maxD,
                observedDays = b.sampleCount,
                expectedDays = b.expectedDays,
                missingRuns = b.missingRuns,
                startFraction = startFrac,
                endFraction = endFrac,
                quality = quality,
                qualityTag = qualityTag,
                deltaText = deltaText,
                secondaryValue = secVal,
                provenanceTag = if (endD != null) spo2TagByDay[endD] else null,
                isOutOfRange = isOutOfRange,
            )
        }

        val secondaryPoints = if (overlayHrvPoints.isNotEmpty()) {
            chartPoints.map { cp ->
                cp.copy(
                    value = cp.secondaryValue,
                    min = cp.secondaryValue,
                    max = cp.secondaryValue,
                    quality = if (cp.secondaryValue != null) PointQuality.SCORED else PointQuality.GAP,
                )
            }
        } else emptyList()

        // Prior-only per-day/per-bucket bands (`P1 #4`): NEVER paint a personal band backwards across warm-up days.
        // On bucketed horizons (Y1/ALL), withhold the bucket band whenever ANY covered calendar day is still warming up.
        val perPointBands: List<Pair<Double, Double>?> = when {
            isPersonalVital -> chartPoints.map { cp ->
                val startD = cp.day
                val endD = cp.endDay ?: startD
                if (bucketAllDaysTrusted(startD, endD)) {
                    val ev = vitalEvalByDay[endD!!]!!
                    ev.lowerEdge!! to ev.upperEdge!!
                } else null
            }
            rollingBaselines.isNotEmpty() -> rollingBaselines.map { br ->
                (br as? BaselineResult.Available)?.let { it.low to it.high }
            }
            else -> emptyList()
        }

        val hasAnyWarmupDay = isPersonalVital && perPointBands.any { it == null }
        val fallbackDashedBand: ChartBand? = if (hasAnyWarmupDay && vitalRange?.populationRange != null) {
            ChartBand(
                low = vitalRange.populationRange.start,
                high = vitalRange.populationRange.endInclusive,
                label = "BASELINE ${vitalRange.warmupNights}/14 · POP. RANGE",
                isPersonalRange = false,
                isDashedOutline = true,
            )
        } else null

        val staticBand: ChartBand? = when {
            metric == GooseMetricKey.SpO2 && vitalRange?.populationRange != null -> ChartBand(
                low = vitalRange.populationRange.start,
                high = vitalRange.populationRange.endInclusive,
                label = "95–100% RANGE",
                isPersonalRange = true,
            )
            metric == GooseMetricKey.Strain -> ChartBand(10.0, 14.0, "10–14 OPTIMAL")
            else -> null
        }

        // Compute window MIN/AVG/MAX from underlying finite raw days (or count-weighted bucket stats, `P2 #6`).
        val windowRawValues = if (firstBucketStart != null && lastBucketEnd != null && rawHistory.isNotEmpty()) {
            rawHistory
                .filter { !it.first.isBefore(firstBucketStart) && !it.first.isAfter(lastBucketEnd) }
                .map { it.second }
        } else emptyList()
        val stats = GooseChartMath.rangeStats(windowRawValues)
            ?: GooseChartMath.windowStatsFromPoints(chartPoints)

        val windowOverlayValues = if (firstBucketStart != null && lastBucketEnd != null && overlayHrvPoints.isNotEmpty()) {
            overlayHrvPoints.mapNotNull { pt ->
                if (!pt.value.isFinite()) return@mapNotNull null
                val d = runCatching { LocalDate.parse(pt.day) }.getOrNull() ?: return@mapNotNull null
                if (!d.isBefore(firstBucketStart) && !d.isAfter(lastBucketEnd)) pt.value else null
            }
        } else emptyList()
        val hrvStats = if (secondaryPoints.isNotEmpty()) {
            GooseChartMath.rangeStats(windowOverlayValues) ?: GooseChartMath.windowStatsFromPoints(secondaryPoints)
        } else null

        val explicitDomain: YAxisDomain?
        val explicitTicks: List<Double>?
        when (metric) {
            GooseMetricKey.Charge -> {
                explicitDomain = YAxisDomain(0.0, 100.0)
                explicitTicks = listOf(0.0, 50.0, 100.0)
            }
            GooseMetricKey.Strain -> {
                explicitDomain = YAxisDomain(0.0, 21.0)
                explicitTicks = listOf(0.0, 10.0, 21.0)
            }
            GooseMetricKey.SleepMinutes -> {
                val (ceilMin, ticks) = GooseTelemetryMath.computeSleepChartCeilingMinutes(stats?.max, 480.0)
                explicitDomain = YAxisDomain(0.0, ceilMin)
                explicitTicks = ticks.sorted()
            }
            GooseMetricKey.Stress -> {
                explicitDomain = YAxisDomain(0.0, 3.0)
                explicitTicks = listOf(0.0, 1.0, 2.0, 3.0)
            }
            else -> {
                val allY = buildList {
                    chartPoints.forEach { cp ->
                        cp.value?.takeIf { it.isFinite() }?.let { add(it) }
                        cp.min?.takeIf { it.isFinite() }?.let { add(it) }
                        cp.max?.takeIf { it.isFinite() }?.let { add(it) }
                    }
                    staticBand?.let { add(it.low); add(it.high) }
                    fallbackDashedBand?.let { add(it.low); add(it.high) }
                    perPointBands.forEach { b -> if (b != null) { add(b.first); add(b.second) } }
                }
                explicitDomain = GooseChartMath.yDomain(allY, metric.domainPolicy())
                explicitTicks = explicitDomain?.let { GooseChartMath.niceTicks(it, maxTicks = 4) }
            }
        }

        val xTicks = buildXTicks(chartPoints, range)
        val targetVal = if (metric == GooseMetricKey.SleepMinutes) 480.0 else if (metric == GooseMetricKey.SleepDebt || metric == GooseMetricKey.SkinTemp) 0.0 else null
        val targetLbl = if (metric == GooseMetricKey.SleepMinutes) "8h target" else null

        val legend = when {
            hrvStats != null -> "HRV ${GooseLogic.formatHrvMs(hrvStats.avg)}"
            staticBand != null -> staticBand.label
            vitalRange?.latestPersonalBand != null -> "PERSONAL RANGE"
            fallbackDashedBand != null -> fallbackDashedBand.label
            targetLbl != null -> targetLbl
            else -> null
        }

        val rangeStripOverride = if (vitalRange != null) {
            when {
                vitalRange.isWarmingUp -> "BASELINE ${vitalRange.warmupNights}/14 · POP. RANGE"
                vitalRange.latestPersonalBand != null -> {
                    val loStr = metric.formatValue(vitalRange.latestPersonalBand.first)
                    val hiStr = metric.formatValue(vitalRange.latestPersonalBand.second)
                    "RANGE $loStr–$hiStr · ${vitalRange.daysOutsideCount} DAYS OUTSIDE · ${range.label}"
                }
                else -> null
            }
        } else null

        val datasetMetricKey = if (metric == GooseMetricKey.Stress) {
            "${metric.wireKey}:${if (personalStressBaseline) "personal" else "today"}"
        } else {
            metric.wireKey
        }

        return GooseChartSeries(
            datasetKey = DatasetKey(
                sourceIdentity = sourceIdentity,
                metricKey = datasetMetricKey,
                windowKey = "${range.name}:$anchorDate",
                zoneId = zone.id,
                revision = revision,
            ),
            kicker = metric.kicker,
            title = metric.title,
            unit = metric.unit,
            markStyle = metric.markStyleFor(range),
            colorRole = metric.colorRole,
            points = chartPoints,
            secondaryPoints = secondaryPoints,
            secondaryLabel = if (secondaryPoints.isNotEmpty()) "HRV" else null,
            secondaryUnit = if (secondaryPoints.isNotEmpty()) "ms" else null,
            baselineBand = staticBand,
            perPointBands = perPointBands,
            perPointBandsArePersonal = isPersonalVital,
            fallbackDashedBand = fallbackDashedBand,
            targetLineValue = targetVal,
            targetLineLabel = targetLbl,
            xTicks = xTicks,
            domainPolicy = metric.domainPolicy(),
            explicitYDomain = explicitDomain,
            explicitYTicks = explicitTicks,
            windowStats = stats,
            canonicalDaily = canonicalDaily,
            yFormatter = { metric.formatAxisTick(it) },
            valueFormatter = { metric.formatValue(it) },
            restSummaryValue = metric.formatValue(stats?.avg),
            restSummaryTag = "AVG",
            restLegendText = legend,
            rangeStripLabel = rangeStripOverride,
            supportsDayJump = true,
            supportsNudge = !isBucketed && chartPoints.size >= 14,
            isBucketedAggregate = isBucketed,
        )
    }

    private fun buildXTicks(points: List<ChartPoint>, range: GooseChartRange): List<PositionedXTick> {
        if (points.isEmpty()) return emptyList()
        if (range == GooseChartRange.D7 && points.size <= 7) {
            return points.map { PositionedXTick(it.xFraction, it.xKey) }
        }
        val count = minOf(5, points.size)
        if (count == 1) {
            val p = points.first()
            return listOf(PositionedXTick(p.xFraction, p.day?.format(shortDateFmt) ?: p.xKey))
        }
        val indices = (0 until count).map { i ->
            ((i.toDouble() / (count - 1).toDouble()) * points.lastIndex).roundToInt().coerceIn(0, points.lastIndex)
        }.distinct()
        return indices.map { idx ->
            val p = points[idx]
            PositionedXTick(p.xFraction, p.xKey)
        }
    }

    internal fun mergeHealthConnectSpo2Points(
        basePoints: List<CoreRead.Point>,
        hcSpo2ByDay: Map<String, Double>,
        recentDays: List<DailyMetric> = emptyList(),
    ): List<CoreRead.Point> {
        if (hcSpo2ByDay.isEmpty()) return basePoints
        val calibratedStrapDays = recentDays
            .asSequence()
            .filter { it.deviceId.endsWith("-noop") && it.spo2Pct != null && it.spo2Pct.isFinite() && it.spo2Pct in 50.0..100.0 }
            .mapTo(HashSet()) { it.day }
        val byDay = LinkedHashMap<String, Double>(basePoints.size + hcSpo2ByDay.size)
        for (pt in basePoints) {
            if (pt.value.isFinite()) {
                byDay[pt.day] = pt.value
            }
        }
        for ((dayIso, hcVal) in hcSpo2ByDay) {
            if (hcVal.isFinite() && hcVal in 50.0..100.0 && dayIso !in calibratedStrapDays) {
                byDay[dayIso] = hcVal
            }
        }
        return byDay.entries
            .sortedBy { it.key }
            .map { (dayIso, value) -> CoreRead.Point(dayIso, value) }
    }

    internal fun resolveSpo2TagsByDay(
        recentDays: List<DailyMetric>,
        hcSpo2ByDay: Map<String, Double>,
    ): Map<LocalDate, String> {
        val dmByDay = recentDays.associateBy { it.day }
        val candidateDays = LinkedHashSet<String>(recentDays.size + hcSpo2ByDay.size)
        for (dm in recentDays) candidateDays.add(dm.day)
        for (dayIso in hcSpo2ByDay.keys) candidateDays.add(dayIso)
        val out = LinkedHashMap<LocalDate, String>()
        for (dayIso in candidateDays) {
            val d = runCatchingCancellable { LocalDate.parse(dayIso) }.getOrNull() ?: continue
            val tag = GooseSpo2Data.resolveDaySpo2(dayIso, dmByDay[dayIso], hcSpo2ByDay).metricDrilldownTag
                ?: continue
            out[d] = tag
        }
        return out
    }
}
