package com.noop.ui.trends

import com.noop.ui.presenter.TrendsPresenter
import com.noop.ui.TrendFact
import com.noop.ui.TrendGuide
import com.noop.biohack.format.GooseFormatter
import com.noop.core.CoreGoose
import com.noop.ui.trends.TrendRegimeShiftFinding
import com.noop.ui.trends.TrendRollingDeltaItem
import com.noop.ui.trends.TrendsRegimeShifts
import com.noop.core.CoreRead
import com.noop.core.CoreStoreError
import com.noop.core.Result as CoreResult
import com.noop.core.runCatchingCancellable
import com.noop.data.CoreReadNight
import com.noop.data.DailyMetric
import com.noop.data.FoodMealDay
import com.noop.data.HrBucket
import com.noop.ui.designsystem.PhaseLockNight
import com.noop.ui.designsystem.PhaseLockResult
import com.noop.ui.designsystem.PhaseLockTrigger
import com.noop.ui.designsystem.SpacetimeTrendWindow
import com.noop.ui.presenter.TrendLaneBaselineIqr
import com.noop.ui.presenter.TrendPeltMarker
import com.noop.ui.glossary.GooseGlossary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One lane's daily values on the shared axis: plain data, no colour and no callback. */
internal data class TrendLaneSeries(val metric: GooseMetricKey, val label: String, val values: List<Double?>)

internal data class RegimePlot(
    val lane: TrendLaneSeries, val labels: List<String>, val note: String, val guides: List<TrendGuide>,
)

/** Project the same filtered values and findings used by the overview, on its compute dispatcher. */
internal data class RegimeDetail(val rows: List<TrendFact>, val plots: List<RegimePlot>)

private fun regimeDetail(
    lanes: List<TrendLaneSeries>, findings: List<TrendRegimeShiftFinding>, loaded: Boolean,
): RegimeDetail {
    val byLane = findings.groupBy { it.laneId }
    val plots = mutableListOf<RegimePlot>()
    val rows = lanes.flatMap { lane ->
        val shifts = byLane[lane.metric.name].orEmpty()
        val count = lane.values.count { it != null }
        if (shifts.isEmpty()) {
            val need = 2 * TrendsRegimeShifts.MIN_SEGMENT_DAYS
            val note = when {
                !loaded -> "Not loaded"
                count < need -> "$count of $need days needed"
                else -> "No change detected"
            }
            listOf(TrendFact(lane.label, "—", note))
        } else {
            val labels = lane.values.map { value ->
                value?.let { TrendsRegimeShifts.formatLaneValue(lane.metric.name, it) } ?: "—"
            }
            val guides = shifts.sortedBy { it.dayIndex }.map { shift ->
                TrendGuide(shift.dayIndex, shift.day?.let { GooseFormatter.axisDate(it) } ?: "Step")
            }
            plots += RegimePlot(lane, labels, "$count days measured", guides)
            shifts.map { f ->
                TrendFact(f.headline, f.unitDeltaText,
                    "${f.day ?: "Date unavailable"} · ${f.preText} → ${f.postText} · Pooled SD ${f.pooledSdText} · Ratio ${f.snrText}")
            }
        }
    }
    return RegimeDetail(rows, plots)
}

/** The five lanes' values for the window ending at [anchor], oldest day first; null on a day that was not scored. */
internal fun trendLaneSeries(days: List<DailyMetric>, anchor: LocalDate, window: SpacetimeTrendWindow): List<TrendLaneSeries> {
    val byDay = days.associateBy { it.day }
    val axis = trendAxis(anchor, window)
    fun series(metric: GooseMetricKey, label: String, pick: (DailyMetric) -> Double?) =
        TrendLaneSeries(metric, label, axis.map { day -> byDay[day.toString()]?.let(pick)?.takeIf { it.isFinite() } })
    return listOf(
        series(GooseMetricKey.Charge, GooseGlossary.RECOVERY) { it.recovery },
        series(GooseMetricKey.SleepMinutes, GooseGlossary.SLEEP) { it.totalSleepMin?.takeIf { m -> m > 0.0 } },
        series(GooseMetricKey.Hrv, GooseGlossary.HRV_SHORT) { it.avgHrv },
        series(GooseMetricKey.RestingHr, GooseGlossary.RESTING_HR_SHORT) { it.restingHr?.toDouble() },
        series(GooseMetricKey.SpO2, GooseGlossary.SPO2_SHORT) { it.spo2Pct },
    )
}

internal fun trendAxis(anchor: LocalDate, window: SpacetimeTrendWindow): List<LocalDate> =
    List(window.days) { i -> anchor.minusDays((window.days - 1 - i).toLong()) }

/** Everything the lanes need that is worked out from the daily rows. The key is the value data it was built from. */
internal data class TrendsAnalysisKey(
    val days: List<DailyMetric>,
    val anchor: LocalDate,
    val window: SpacetimeTrendWindow,
    val caffeineDoses: List<Pair<Long, Double?>>,
    val zone: ZoneId,
    val snapshot: com.noop.data.TrendsDto? = null,
    val unfinished: Set<LocalDate> = emptySet(),
    val excluded: Set<LocalDate>? = emptySet(),
    val coreDays: List<com.noop.core.CoreGooseWire.TrendsInputs.Day>? = null,
)

internal data class TrendsAnalysis(
    val anchor: LocalDate,
    val window: SpacetimeTrendWindow,
    val axis: List<LocalDate>,
    val lanes: List<TrendLaneSeries>,
    val caffeineByDay: List<Double?>?,
    val iqrByLaneId: Map<String, TrendLaneBaselineIqr?>,
    val peltFindings: List<TrendRegimeShiftFinding>,
    val peltMarkers: List<TrendPeltMarker>,
    val rollingDeltas: List<TrendRollingDeltaItem>,
    val regime: RegimeDetail = RegimeDetail(emptyList(), emptyList()),
) {
    companion object {
        /** The frame before the first analysis lands: the axis with nothing on it, never a synthetic zero. */
        fun pending(anchor: LocalDate, window: SpacetimeTrendWindow): TrendsAnalysis {
            val axis = trendAxis(anchor, window)
            return TrendsAnalysis(anchor, window, axis, emptyList(), null, emptyMap(), emptyList(), emptyList(), emptyList())
        }
    }
}

/** The sheet of 7-day changes for [key], from the core. Blocking reads; off the main thread. */
private suspend fun TrendsLayerSource.rollingDeltasFor(key: TrendsAnalysisKey): List<TrendRollingDeltaItem> {
    val fixture = runCatchingCancellable { sandboxFixture(key.anchor, key.zone) }
        .getOrElse { return TrendsRegimeShifts.rollingDeltas(null, key.snapshot) }
    val month = runCatchingCancellable {
        trendsChanges(key.anchor, 7, fixture) { CoreRead.weekChanges(key.anchor.toString()) }
    }.getOrNull()
    val week = key.snapshot ?: if (fixture != null) null else runCatchingCancellable {
        CoreGoose.trends(TrendsPresenter.buildTrendsInputs(TrendsRegimeShifts.rollingInputs(key.days), key.anchor, key.zone))
    }.getOrNull()
    return TrendsRegimeShifts.rollingDeltas(month, week)
}

/** The pure analysis pass: lanes, personal IQR and level shifts. The 7-day changes are the core's, read after it. */
internal fun analyseTrends(key: TrendsAnalysisKey): TrendsAnalysis {
    val query = com.noop.corebridge.NightComparisonQuery(
        com.noop.corebridge.TrendsQuery(key.anchor, key.zone, key.window.days, null), key.excluded, key.unfinished,
    )
    val axis = trendAxis(key.anchor, key.window)
    val byDay = key.coreDays?.associateBy { it.dayIso }
    val lanes = trendLaneSeries(if (byDay == null) key.days else emptyList(), key.anchor, key.window).map { lane ->
        val raw = if (byDay == null) lane.values else axis.map { day ->
            val row = byDay[day.toString()]
            when (lane.metric) {
                GooseMetricKey.Hrv -> row?.hrvMs
                GooseMetricKey.RestingHr -> row?.restingHrBpm
                GooseMetricKey.SleepMinutes -> row?.sleepMinutes
                GooseMetricKey.Charge -> row?.recoveryPct
                GooseMetricKey.SpO2 -> row?.spo2Pct
                else -> null
            }
        }
        lane.copy(values = com.noop.corebridge.TrendsAdapter.nightComparisons(query, raw))
    }
    val maxShifts = Int.MAX_VALUE
    val findings = lanes.flatMap { TrendsRegimeShifts.detectForSeries(it.metric.name, it.label, it.values, axis, maxShifts) }
    return TrendsAnalysis(
        anchor = key.anchor,
        window = key.window,
        axis = axis,
        lanes = lanes,
        caffeineByDay = caffeineOverlayAmounts(key.caffeineDoses, key.anchor, key.window, key.zone),
        iqrByLaneId = TrendsRegimeShifts.computeThirtyDayIqrByLane(key.days, key.anchor),
        peltFindings = findings,
        regime = regimeDetail(lanes, findings, loaded = key.excluded != null),
        peltMarkers = TrendsRegimeShifts.toPeltMarkers(findings),
        rollingDeltas = emptyList(),
    )
}

/** One aligned picture per event, with what its detail prints, worked out once off the main thread. */
data class AlignedNightsView(
    val result: PhaseLockResult,
    val availability: Map<PhaseLockTrigger, Int>,
    val readout: AlignedNightsReadout,
)

fun alignedNightsView(
    nights: List<PhaseLockNight>,
    trigger: PhaseLockTrigger,
    availability: Map<PhaseLockTrigger, Int> = alignedTriggerAvailability(nights),
): AlignedNightsView {
    val result = alignNights(nights, trigger)
    return AlignedNightsView(result, availability, alignedNightsReadout(nights, trigger, result))
}

/** What Aligned Nights and the Overlay read off the main thread for one window. */
internal data class TrendsLayerInputs(
    val nights: List<PhaseLockNight> = emptyList(),
    val caffeineDoses: List<Pair<Long, Double?>> = emptyList(),
    val aligned: Map<PhaseLockTrigger, AlignedNightsView> = emptyMap(),
    val nightFailure: CoreStoreError? = null,
) {
    fun view(trigger: PhaseLockTrigger): AlignedNightsView = aligned[trigger] ?: EMPTY_VIEWS.getValue(trigger)

    private companion object {
        val EMPTY_VIEWS = PhaseLockTrigger.entries.associateWith { alignedNightsView(emptyList(), it, emptyMap()) }
    }
}

internal data class TrendsLayerRequest(
    val strapId: String,
    val anchor: LocalDate,
    val window: SpacetimeTrendWindow,
    val zone: ZoneId,
    val coreRevision: Long,
    val biohackGeneration: Long,
    val foodRevision: Long,
)

/** The reads behind [TrendsLayerInputs]. Each is one bounded query; none is called on the main thread. */
internal interface TrendsLayerSource {
    fun sandboxFixture(anchor: LocalDate, zone: ZoneId): com.noop.ui.today.SampleDayFixture? = null

    /** Caffeine doses taken in `[startSec, endSec]` as (epoch second, milligrams). */
    suspend fun caffeineDoses(startSec: Long, endSec: Long): List<Pair<Long, Double?>>
    suspend fun nights(fromSec: Long, toSec: Long): List<CoreReadNight>
    suspend fun hrBucketsForNights(strapId: String, windows: List<LongRange>, bucketWidthSec: Long): CoreResult<List<List<HrBucket>>, CoreStoreError>
    suspend fun mealsInRange(firstDay: LocalDate, lastDay: LocalDate): List<FoodMealDay>?

    /** The core's lowest heart rate of each of [nights] that is its day's night, by the night's start. */
    suspend fun lowestHeartRates(nights: List<CoreReadNight>, zone: ZoneId): Map<Long, CoreRead.LowestHeartRate> = emptyMap()
}

/**
 * Loads and analyses the Trends tab off the main thread and keeps what a revisit would read again.
 *
 * Heart rate is batched across missing nights over the span Aligned Nights draws (`onset − 3 h` to an hour past wake) and kept by
 * `(strap, night start)`: a night whose heart rate reaches its wake time is never read again, a night still filling
 * is read again when the core's revision moves. Food days are kept by `(day, food revision)`, caffeine by
 * `(window, dose generation)`, and the whole analysis pass by the value data it was built from.
 */
internal class TrendsExplorerLoader(
    private val source: TrendsLayerSource,
    private val io: CoroutineContext = Dispatchers.IO,
    private val compute: CoroutineContext = Dispatchers.Default,
) {
    private data class NightKey(val strapId: String, val startSec: Long)
    private class NightHr(val endSec: Long, val revision: Long, val complete: Boolean, val buckets: List<HrBucket>)
    private class DayMeals(val revision: Long, val meals: List<AlignedMeal>)
    private class Caffeine(val startSec: Long, val endSec: Long, val generation: Long, val doses: List<Pair<Long, Double?>>)

    private val layerMutex = Mutex()
    private val nightHr = lru<NightKey, NightHr>(NIGHT_HR_ENTRIES)
    private val dayMeals = lru<LocalDate, DayMeals>(MEAL_DAY_ENTRIES)
    private var caffeine: Caffeine? = null
    private var lastLayer: Pair<TrendsLayerRequest, TrendsLayerInputs>? = null

    private val analysisLock = Any()
    private val analyses = lru<TrendsAnalysisKey, TrendsAnalysis>(ANALYSIS_ENTRIES)

    /** How many analysis passes actually ran (a cache hit does not count), and the thread the last one ran on. */
    val analysisRuns = AtomicInteger()
    @Volatile var lastAnalysisThread: String? = null
        private set

    fun cachedAnalysis(key: TrendsAnalysisKey): TrendsAnalysis? = synchronized(analysisLock) { analyses[key] }

    suspend fun analyse(key: TrendsAnalysisKey): TrendsAnalysis = cachedAnalysis(key) ?: run {
        val pure = withContext(compute) {
            analyseTrends(key).also {
                analysisRuns.incrementAndGet()
                lastAnalysisThread = Thread.currentThread().name
            }
        }
        val deltas = withContext(io) { source.rollingDeltasFor(key) }
        pure.copy(rollingDeltas = deltas).also { synchronized(analysisLock) { analyses[key] = it } }
    }

    suspend fun loadLayer(request: TrendsLayerRequest): TrendsLayerInputs = layerMutex.withLock {
        lastLayer?.takeIf { it.first == request }?.let { return@withLock it.second }
        val zone = request.zone
        val nightSpanDays = request.window.days.toLong()
        val earliestSec = request.anchor.minusDays(nightSpanDays).atStartOfDay(zone).toEpochSecond()
        val anchorEndSec = request.anchor.plusDays(1L).atStartOfDay(zone).toEpochSecond()
        val read = withContext(io) {
            val doses = caffeineFor(request, earliestSec, anchorEndSec)
            val nights = runCatchingCancellable { source.nights(earliestSec, anchorEndSec) }
                .getOrElse { return@withContext LayerRead(doses, failure = CoreStoreError.Decode) }
            if (nights.isEmpty() || request.strapId.isBlank()) return@withContext LayerRead(doses)
            val lowest = runCatchingCancellable { source.lowestHeartRates(nights, zone) }.getOrNull().orEmpty()
            when (val hr = hrFor(request, nights)) {
                is CoreResult.Err -> LayerRead(doses, failure = hr.error)
                is CoreResult.Ok -> LayerRead(doses, nights, hr.value, mealsFor(request, nights), lowest)
            }
        }
        read.failure?.let { return@withLock TrendsLayerInputs(caffeineDoses = read.doses, nightFailure = it) }
        val inputs = withContext(compute) {
            val nights = buildAlignedNightInputsFromCoreRead(
                read.nights, read.buckets, read.doses.map { it.first }, read.meals, zone, read.lowest,
            ).filter { it.dayIso in request.anchor.minusDays(nightSpanDays - 1).toString()..request.anchor.toString() }
            val availability = alignedTriggerAvailability(nights)
            TrendsLayerInputs(
                nights = nights,
                caffeineDoses = read.doses,
                aligned = PhaseLockTrigger.entries.associateWith { alignedNightsView(nights, it, availability) },
            )
        }
        lastLayer = request to inputs
        inputs
    }

    private class LayerRead(
        val doses: List<Pair<Long, Double?>>,
        val nights: List<CoreReadNight> = emptyList(),
        val buckets: List<HrBucket> = emptyList(),
        val meals: List<AlignedMeal> = emptyList(),
        val lowest: Map<Long, CoreRead.LowestHeartRate> = emptyMap(),
        val failure: CoreStoreError? = null,
    )

    /** Caffeine for the lanes' overlay and for every night's 18 h lookback: one windowed read per dose generation. */
    private suspend fun caffeineFor(request: TrendsLayerRequest, earliestNightSec: Long, anchorEndSec: Long): List<Pair<Long, Double?>> {
        val overlayStartSec = request.anchor.minusDays(request.window.days.toLong()).atStartOfDay(request.zone).toEpochSecond()
        val startSec = minOf(overlayStartSec, earliestNightSec - AlignedNightsRules.CAFFEINE_LOOKBACK_SEC)
        // A logical day runs past midnight, so the last day's doses may sit after the calendar day's end.
        val endSec = anchorEndSec + LOGICAL_DAY_TAIL_SEC
        caffeine?.takeIf { it.startSec == startSec && it.endSec == endSec && it.generation == request.biohackGeneration }?.let { return it.doses }
        val doses = runCatchingCancellable { source.caffeineDoses(startSec, endSec) }.getOrNull() ?: return emptyList()
        caffeine = Caffeine(startSec, endSec, request.biohackGeneration, doses)
        return doses
    }

    private suspend fun hrFor(request: TrendsLayerRequest, nights: List<CoreReadNight>): CoreResult<List<HrBucket>, CoreStoreError> {
        val width = AlignedNightsRules.HR_BUCKET_WIDTH_SEC
        val cached = nights.map { night ->
            nightHr[NightKey(request.strapId, night.startTs)]
                ?.takeIf { it.endSec == night.endTs && (it.complete || it.revision == request.coreRevision) }
        }.toMutableList()
        val missing = nights.indices.filter { cached[it] == null }
        if (missing.isNotEmpty()) {
            val windows = missing.map { index ->
                val night = nights[index]
                val from = night.startTs - AlignedNightsRules.LEAD_SEC
                val to = maxOf(night.endTs + 3_600L, night.startTs + 8L * 3_600L)
                from..to
            }
            val fetched = when (val batch = source.hrBucketsForNights(request.strapId, windows, width)) {
                is CoreResult.Err -> return batch
                is CoreResult.Ok -> batch.value
            }
            if (fetched.size != missing.size) return CoreResult.Err(CoreStoreError.Decode)
            missing.zip(fetched).forEach { (index, buckets) ->
                val night = nights[index]
                val complete = buckets.any { it.bucket >= night.endTs - 2L * width }
                val entry = NightHr(night.endTs, request.coreRevision, complete, buckets)
                nightHr[NightKey(request.strapId, night.startTs)] = entry
                cached[index] = entry
            }
        }
        return CoreResult.Ok(cached.flatMap { checkNotNull(it).buckets }.distinctBy { it.bucket })
    }

    /** Dinner comes from the food log: every meal logged on a day a night could draw its evening meal from. */
    private suspend fun mealsFor(request: TrendsLayerRequest, nights: List<CoreReadNight>): List<AlignedMeal> {
        val days = nights.flatMap { n ->
            listOf(n.startTs - AlignedNightsRules.DINNER_LOOKBACK_SEC, n.startTs).map { Instant.ofEpochSecond(it).atZone(request.zone).toLocalDate() }
        }.distinct()
        val cached = days.map { day -> dayMeals[day]?.takeIf { it.revision == request.foodRevision } }.toMutableList()
        val missing = days.indices.filter { cached[it] == null }
        if (missing.isNotEmpty()) {
            val missingDays = missing.map(days::get)
            val fetched = runCatchingCancellable { source.mealsInRange(missingDays.min(), missingDays.max()) }
                .getOrNull()
            if (fetched != null) {
                val byDay = fetched.associateBy { it.day }
                missing.forEach { index ->
                    val day = days[index]
                    val meals = byDay[day]?.meals.orEmpty().map { AlignedMeal(it.kind, it.start) }
                    val entry = DayMeals(request.foodRevision, meals)
                    dayMeals[day] = entry
                    cached[index] = entry
                }
            }
        }
        return cached.flatMap { it?.meals.orEmpty() }
    }

    private companion object {
        const val NIGHT_HR_ENTRIES = 96
        const val MEAL_DAY_ENTRIES = 96
        const val ANALYSIS_ENTRIES = 4
        const val LOGICAL_DAY_TAIL_SEC = 12L * 3_600L

        fun <K, V> lru(capacity: Int): MutableMap<K, V> = object : LinkedHashMap<K, V>(capacity, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > capacity
        }
    }
}
