package com.noop.ui

import com.noop.domain.logicalDayNow
import com.noop.biohack.optimalStrainRange
import com.noop.biohack.resolveTodayRow
import com.noop.biohack.widgetRow
import com.noop.domain.GooseDayProvenance
import com.noop.domain.GooseLogic

import android.content.Context
import androidx.lifecycle.viewModelScope
import com.noop.analytics.DayTimeCodec
import com.noop.analytics.Baselines
import com.noop.analytics.ChargeBaselines
import com.noop.analytics.IllnessSignalEngine
import com.noop.analytics.IllnessWatch
import com.noop.analytics.CircadianEngine
import com.noop.analytics.V5HealthSignals
import com.noop.core.CoreMath
import com.noop.ble.PuffinExperiment
import com.noop.data.DailyMetric
import com.noop.data.CycleTrackingStore
import com.noop.data.WhoopRepository
import com.noop.domain.LiveConsoleReadout
import com.noop.domain.UnitFormatter
import com.noop.notif.IllnessAlertNotifier
import com.noop.notif.ScheduledReportNotifier
import com.noop.notif.StrainTargetNotifier
import com.noop.notif.scorePctOrNull
import com.noop.widget.WidgetSnapshot
import com.noop.widget.WidgetSnapshotStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.TimeZone
import kotlin.math.roundToInt
import com.noop.prefs.NoopPrefs
import com.noop.core.runCatchingCancellable
import com.noop.core.DayKey
import com.noop.core.mapUnlessNoStore
import com.noop.domain.GooseSessionClocks
import com.noop.prefs.UnitPrefs
import com.noop.prefs.EffortScale
import com.noop.prefs.HrvWindow
import com.noop.ui.AppViewModel.ChargeBaselineInputs
import com.noop.ui.today.GooseCalibrationStatus
import com.noop.ui.today.GooseMetricKind
import com.noop.ui.today.GooseMetricSourceKind
import com.noop.ui.today.GooseMetricUnit
import com.noop.ui.today.HrvMethod
import com.noop.ui.today.MetricProvenance
import com.noop.ui.today.MetricSample
import com.noop.ui.today.SourceMergePolicy
import com.noop.ui.today.SourceMergeResult
import com.noop.ui.twin.TwinStateReadout
import com.noop.ui.twin.resolveTwinStrapOffWrist
import com.noop.biohack.twin.TwinStateId
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Off-main local data presence state (`R1-05` / `M1` #11), strictly independent of the 90-day
 * dashboard cache so a fresh install is never confused with a loading state or a locked store.
 */
sealed interface LocalDataPresence {
    data object Loading : LocalDataPresence
    /** Both stores answered, but reading history must wait for current consent. */
    data object ConsentRequired : LocalDataPresence
    data class HasData(
        val hasDailyHistory: Boolean = false,
        val hasBiohackData: Boolean = false,
        val hasFoodLogs: Boolean = false,
        val hasRawOrWorkoutData: Boolean = false,
    ) : LocalDataPresence
    data object VerifiedEmpty : LocalDataPresence
    data class Unavailable(val reason: String) : LocalDataPresence
}

/** Maps a stored `deviceId` to Wave 1's canonical merge-precedence tier (`GooseSourceMerge`). */
internal fun classifyMetricSourceKind(deviceId: String): GooseMetricSourceKind {
    val id = deviceId.trim().lowercase()
    return when {
        id.endsWith("-noop") || id.startsWith("whoop-") -> GooseMetricSourceKind.PRIMARY_STRAP
        id == "my-whoop" -> GooseMetricSourceKind.WHOOP_ARCHIVE
        id == "apple-health" -> GooseMetricSourceKind.APPLE_HEALTH
        id == "health-connect" -> GooseMetricSourceKind.HEALTH_CONNECT
        else -> GooseMetricSourceKind.CSV_IMPORT
    }
}

private fun isEligibleRmssdValue(value: Double?): Boolean =
    value != null && value.isFinite() && value in 5.0..250.0

private fun isEligibleSleepMinutes(value: Double?): Boolean =
    value != null && value.isFinite() && value > 0.0

private fun isEligibleRestingHr(value: Int?): Boolean =
    value != null && value in 25..220

/** The core's rows say which HRV a figure is: `avgHrv` is an RMSSD and `avgSdnn` an SDNN, from every source (`AppleHealthDay`). */
private fun measuredMs(value: Double?): Double? = value?.takeIf { it.isFinite() && it > 0.0 }

/**
 * Merges multi-source [DailyMetric] rows per day and per measurement using Wave 1's [SourceMergePolicy]. It carries no
 * Recovery and no Strain: where a day has two, the core chooses.
 * - Preserves explicit per-metric source ID and HRV method (`RMSSD` vs `SDNN`) independent of input order.
 * - Normalizes SpO2 once (`0.97 -> 97.0%`, idempotent on already-percent values).
 * - An SDNN never enters `avgHrv` or a baseline, and pairing Apple Health's with same-day Health Connect
 *   RMSSD never strips Health Connect RMSSD provenance.
 */
internal fun mergeDailyMetricsWithSourcePolicy(
    rows: List<DailyMetric>,
    measuredAtForDay: (String) -> Long = { day ->
        runCatching { LocalDate.parse(day).toEpochDay() * 86_400L }.getOrDefault(0L)
    },
): Pair<List<DailyMetric>, SourceMergeResult> {
    if (rows.isEmpty()) return emptyList<DailyMetric>() to SourceMergeResult(emptyList(), emptyList())
    val samples = ArrayList<MetricSample>(rows.size * 6)
    val rowsByDay = LinkedHashMap<String, MutableList<DailyMetric>>()
    for (row in rows) {
        rowsByDay.getOrPut(row.day) { ArrayList() }.add(row)
        val source = classifyMetricSourceKind(row.deviceId)
        val ts = measuredAtForDay(row.day)
        fun addMetric(kind: GooseMetricKind, value: Double?, method: HrvMethod? = null) {
            if (value == null || !value.isFinite()) return
            samples += MetricSample(
                dayIso = row.day,
                metric = kind,
                value = value,
                provenance = MetricProvenance(
                    source = source,
                    deviceId = row.deviceId,
                    unit = kind.unit,
                    method = method,
                    measuredAtEpochSec = ts,
                ),
            )
        }
        addMetric(GooseMetricKind.SLEEP, row.totalSleepMin)
        addMetric(GooseMetricKind.HRV, measuredMs(row.avgHrv), HrvMethod.RMSSD)
        addMetric(GooseMetricKind.HRV, measuredMs(row.avgSdnn), HrvMethod.SDNN)
        addMetric(GooseMetricKind.RESTING_HR, row.restingHr?.toDouble())
        addMetric(GooseMetricKind.SPO2, com.noop.core.CoreDailyRows.normalizeSpo2Pct(row.spo2Pct))
        addMetric(GooseMetricKind.RESP_RATE, row.respRateBpm)
        addMetric(GooseMetricKind.SKIN_TEMP_DEV, row.skinTempDevC)
    }

    val mergeResult = SourceMergePolicy.merge(samples)
    val mergedByDay = LinkedHashMap<String, MutableList<com.noop.ui.today.MergedMetric>>()
    for (m in mergeResult.merged) {
        mergedByDay.getOrPut(m.dayIso) { ArrayList() }.add(m)
    }

    val allDays = (rowsByDay.keys + mergedByDay.keys).sorted()
    val mergedRows = ArrayList<DailyMetric>(allDays.size)
    for (day in allDays) {
        // Total deterministic order so [apple, hc] and [hc, apple] produce identical merged rows.
        val contributors = rowsByDay[day].orEmpty().sortedWith(
            compareBy<DailyMetric>(
                { classifyMetricSourceKind(it.deviceId).precedenceTier },
                { classifyMetricSourceKind(it.deviceId).ordinal },
                { it.deviceId },
            ),
        )
        val primary = contributors.firstOrNull()
        val dayMerged = mergedByDay[day].orEmpty()

        fun metricVal(kind: GooseMetricKind): Double? =
            dayMerged.firstOrNull { it.metric == kind && it.isHeadline }?.value

        val rmssdWinner = dayMerged.firstOrNull {
            it.metric == GooseMetricKind.HRV && it.provenance.method == HrvMethod.RMSSD
        }
        val sdnn = dayMerged.firstOrNull {
            it.metric == GooseMetricKind.HRV && it.provenance.method == HrvMethod.SDNN
        }?.value

        // Never tag a merged day "apple-health" when an RMSSD-capable source (e.g. Health Connect
        // or strap) supplied RMSSD on that day, so downstream consumers preserve RMSSD eligibility.
        val effectiveDeviceId = when {
            primary != null && classifyMetricSourceKind(primary.deviceId) != GooseMetricSourceKind.APPLE_HEALTH ->
                primary.deviceId
            rmssdWinner?.provenance?.deviceId != null -> rmssdWinner.provenance.deviceId
            else -> primary?.deviceId ?: "merged"
        }

        mergedRows += DailyMetric(
            deviceId = effectiveDeviceId,
            day = day,
            totalSleepMin = metricVal(GooseMetricKind.SLEEP),
            deepMin = contributors.firstNotNullOfOrNull { it.deepMin },
            remMin = contributors.firstNotNullOfOrNull { it.remMin },
            lightMin = contributors.firstNotNullOfOrNull { it.lightMin },
            efficiency = contributors.firstNotNullOfOrNull { it.efficiency },
            restingHr = metricVal(GooseMetricKind.RESTING_HR)?.roundToInt(),
            // Strict RMSSD-only headline field; SDNN never enters avgHrv!
            avgHrv = rmssdWinner?.value,
            avgSdnn = sdnn,
            // The scores are the core's, put on after the merge ([com.noop.core.CoreShownScores]).
            recovery = null,
            strain = null,
            disturbances = contributors.firstNotNullOfOrNull { it.disturbances },
            spo2Pct = com.noop.core.CoreDailyRows.normalizeSpo2Pct(metricVal(GooseMetricKind.SPO2)),
            respRateBpm = metricVal(GooseMetricKind.RESP_RATE),
            skinTempDevC = metricVal(GooseMetricKind.SKIN_TEMP_DEV),
            exerciseCount = contributors.firstNotNullOfOrNull { it.exerciseCount },
            steps = contributors.firstNotNullOfOrNull { it.steps },
        )
    }
    return mergedRows to mergeResult
}

/**
 * Returns whether [row] (and optional per-metric [rmssdFromMerge]) represents a complete
 * qualifying calibration night: measured sleep (>0 min) + measured RHR (25..220 bpm) +
 * eligible RMSSD (5..250 ms).
 */
private fun isQualifyingCalibrationNight(
    row: DailyMetric,
    rmssdFromMerge: Double? = null,
): Boolean {
    if (!isEligibleSleepMinutes(row.totalSleepMin)) return false
    if (!isEligibleRestingHr(row.restingHr)) return false
    val rmssd = rmssdFromMerge ?: measuredMs(row.avgHrv)
    return isEligibleRmssdValue(rmssd)
}

private fun rmssdByDayFromMerge(mergeResult: SourceMergeResult?): Map<String, Double> {
    if (mergeResult == null) return emptyMap()
    val out = HashMap<String, Double>()
    for (m in mergeResult.merged) {
        if (m.metric == GooseMetricKind.HRV &&
            m.provenance.method == HrvMethod.RMSSD &&
            isEligibleRmssdValue(m.value)
        ) {
            out[m.dayIso] = m.value
        }
    }
    return out
}

/**
 * Resolves [GooseCalibrationStatus] as of [asOfDayIso] from [days] using the causal Night 5 rule:
 * - Requires a measured qualifying night: sleep + RHR + eligible RMSSD (SDNN-only or partial nights excluded).
 * - Counts strictly PRIOR qualifying nights (`date < asOfDate`) before scoring [asOfDayIso]
 *   (so Nights 1..4 have 0..3 prior nights and suppress Recovery; Night 5 has 4 prior nights -> PROVISIONAL).
 * - Computes `nightsSinceUpdate` from the latest prior qualifying night to [asOfDate] (>14d -> STALE).
 */
internal fun resolveCalibrationStatus(
    days: List<DailyMetric>,
    asOfDayIso: String,
    mergeResult: SourceMergeResult? = null,
): GooseCalibrationStatus {
    val asOfDate = runCatching { LocalDate.parse(asOfDayIso) }.getOrNull()
        ?: return GooseCalibrationStatus(validNights = 0, nightsSinceUpdate = 0)
    val mergedRmssdByDay = rmssdByDayFromMerge(mergeResult)
    val eligibleDates = HashSet<LocalDate>()
    var latestValid: LocalDate? = null
    for (row in days) {
        val date = runCatching { LocalDate.parse(row.day) }.getOrNull() ?: continue
        // Causal rule: only nights STRICTLY BEFORE asOfDate establish the baseline for scoring asOfDate.
        if (!date.isBefore(asOfDate)) continue
        if (isQualifyingCalibrationNight(row, mergedRmssdByDay[row.day])) {
            if (eligibleDates.add(date)) {
                if (latestValid == null || date.isAfter(latestValid)) {
                    latestValid = date
                }
            }
        }
    }
    val validNights = eligibleDates.size
    val nightsSinceUpdate = latestValid?.let { ChronoUnit.DAYS.between(it, asOfDate).toInt().coerceAtLeast(0) } ?: 0
    return GooseCalibrationStatus(validNights = validNights, nightsSinceUpdate = nightsSinceUpdate)
}

private fun parseIsoEpochDayFast(iso: String): Long {
    if (iso.length == 10 && iso[4] == '-' && iso[7] == '-') {
        val y = parseAsciiDigits(iso, 0, 4)
        val m = parseAsciiDigits(iso, 5, 7)
        val d = parseAsciiDigits(iso, 8, 10)
        if (y in 1900..2200 && m in 1..12 && d in 1..31) {
            return runCatching { LocalDate.of(y, m, d).toEpochDay() }.getOrDefault(Long.MIN_VALUE)
        }
    }
    return runCatching { LocalDate.parse(iso).toEpochDay() }.getOrDefault(Long.MIN_VALUE)
}

private fun parseAsciiDigits(s: String, start: Int, end: Int): Int {
    var acc = 0
    for (i in start until end) {
        val c = s[i] - '0'
        if (c < 0 || c > 9) return -1
        acc = acc * 10 + c
    }
    return acc
}

/**
 * O(n log n) single-pass causal calibration suppression gate across a list of daily rows:
 * for every day, evaluates strictly PRIOR qualifying nights (sleep + RHR + eligible RMSSD) before
 * scoring that day, suppressing `recovery` whenever `<4` prior qualifying nights exist or `>14`
 * nights have elapsed since the latest prior qualifying night.
 */
internal fun gateRecoveryByCalibration(
    days: List<DailyMetric>,
    mergeResult: SourceMergeResult? = null,
): List<DailyMetric> {
    val n = days.size
    if (n == 0) return emptyList()
    val mergedRmssdByDay = if (mergeResult == null) null else rmssdByDayFromMerge(mergeResult)
    val epochDays = LongArray(n)
    val qualifying = BooleanArray(n)
    var strictlyIncreasing = true
    var prevDay = Long.MIN_VALUE
    var validDateCount = 0
    for (i in 0 until n) {
        val row = days[i]
        val ed = parseIsoEpochDayFast(row.day)
        epochDays[i] = ed
        if (ed != Long.MIN_VALUE) {
            validDateCount++
            if (ed <= prevDay) strictlyIncreasing = false
            prevDay = ed
            val rmssdOverride = mergedRmssdByDay?.get(row.day)
            qualifying[i] = isQualifyingCalibrationNight(row, rmssdOverride)
        } else {
            strictlyIncreasing = false
        }
    }

    // Fast O(n) path when rows are already in strictly ascending unique date order (the common case).
    if (strictlyIncreasing) {
        var priorValidCount = 0
        var latestPriorDay = Long.MIN_VALUE
        val out = ArrayList<DailyMetric>(n)
        for (i in 0 until n) {
            val row = days[i]
            val ed = epochDays[i]
            val canShow = priorValidCount >= com.noop.ui.today.GooseCalibrationStage.SEED_NIGHTS &&
                latestPriorDay != Long.MIN_VALUE &&
                (ed - latestPriorDay) <= com.noop.ui.today.GooseCalibrationStage.STALE_NIGHTS
            val gatedRecovery = if (canShow) row.recovery else null
            out.add(if (gatedRecovery == row.recovery) row else row.copy(recovery = gatedRecovery))
            if (qualifying[i]) {
                priorValidCount++
                latestPriorDay = ed
            }
        }
        return out
    }

    // General O(n log n) path for unsorted or duplicate-date inputs using primitive packed keys.
    val packed = LongArray(validDateCount)
    var p = 0
    for (i in 0 until n) {
        val ed = epochDays[i]
        if (ed != Long.MIN_VALUE) {
            packed[p++] = (ed shl 1) or (if (qualifying[i]) 1L else 0L)
        }
    }
    packed.sort()

    // Deduplicate unique dates (OR-ing qualifying bit per date) into parallel primitive arrays.
    val uniqueDays = LongArray(validDateCount)
    val uniqueCanShow = BooleanArray(validDateCount)
    var uCount = 0
    var priorValidCount = 0
    var latestPriorDay = Long.MIN_VALUE
    var idx = 0
    while (idx < validDateCount) {
        val day = packed[idx] shr 1
        var dayQual = (packed[idx] and 1L) != 0L
        idx++
        while (idx < validDateCount && (packed[idx] shr 1) == day) {
            if ((packed[idx] and 1L) != 0L) dayQual = true
            idx++
        }
        val canShow = priorValidCount >= com.noop.ui.today.GooseCalibrationStage.SEED_NIGHTS &&
            latestPriorDay != Long.MIN_VALUE &&
            (day - latestPriorDay) <= com.noop.ui.today.GooseCalibrationStage.STALE_NIGHTS
        uniqueDays[uCount] = day
        uniqueCanShow[uCount] = canShow
        uCount++
        if (dayQual) {
            priorValidCount++
            latestPriorDay = day
        }
    }

    val out = ArrayList<DailyMetric>(n)
    for (i in 0 until n) {
        val row = days[i]
        val ed = epochDays[i]
        val canShow = if (ed == Long.MIN_VALUE) {
            false
        } else {
            val pos = java.util.Arrays.binarySearch(uniqueDays, 0, uCount, ed)
            pos >= 0 && uniqueCanShow[pos]
        }
        val gatedRecovery = if (canShow) row.recovery else null
        out.add(if (gatedRecovery == row.recovery) row else row.copy(recovery = gatedRecovery))
    }
    return out
}

/**
 * Pure, off-main local data presence probe distinguishing [LocalDataPresence.HasData],
 * [LocalDataPresence.VerifiedEmpty], and [LocalDataPresence.Unavailable] across all local stores.
 */
internal suspend fun probeLocalDataPresence(
    checkDailyHistory: suspend () -> Boolean,
    checkBiohackData: suspend () -> Boolean,
    checkFoodLogs: suspend () -> Boolean,
    checkRawOrWorkoutData: suspend () -> Boolean,
): LocalDataPresence {
    return try {
        val daily = checkDailyHistory()
        val biohack = checkBiohackData()
        val food = checkFoodLogs()
        val rawOrWorkouts = checkRawOrWorkoutData()
        if (daily || biohack || food || rawOrWorkouts) {
            LocalDataPresence.HasData(
                hasDailyHistory = daily,
                hasBiohackData = biohack,
                hasFoodLogs = food,
                hasRawOrWorkoutData = rawOrWorkouts,
            )
        } else {
            LocalDataPresence.VerifiedEmpty
        }
    } catch (e: Exception) {
        if (e is kotlin.coroutines.cancellation.CancellationException) throw e
        LocalDataPresence.Unavailable(e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName)
    }
}

internal fun AppViewModel.resolveCalibrationStatusForDay(date: LocalDate): GooseCalibrationStatus =
    resolveCalibrationStatus(recentDays.value, date.toString(), _mergedSources.value)

internal suspend fun AppViewModel.loadCircadian36hImpl(
    anchorEpochSec: Long,
    isHistorical: Boolean = false,
    zone: java.time.ZoneId = GooseSessionClocks.current().zone,
): com.noop.ui.today.Circadian36hWindow = withContext(Dispatchers.IO) {
    com.noop.ui.today.loadCircadian36hWindow(
        context = appContext,
        viewModel = this@loadCircadian36hImpl,
        anchorEpochSec = anchorEpochSec,
        isHistorical = isHistorical,
        zone = zone,
    )
}

internal suspend fun AppViewModel.loadRrTimedCompleteImpl(
    deviceId: String = activeStrapId,
    fromEpochSec: Long,
    toEpochSec: Long,
    pageLimit: Int = com.noop.ui.today.DEFAULT_RR_PAGE_LIMIT,
    maxTotalRows: Int = com.noop.ui.today.DEFAULT_RR_MAX_ROWS,
): com.noop.ui.today.PaginatedRrResult = withContext(Dispatchers.IO) {
    if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(appContext)) {
        val fixture = sampleSandbox.fixture(anchorDate = logicalDayNow())
        val rows = fixture.days.asSequence()
            .flatMap { rec ->
                rec.rrPointsMs.asSequence()
                    .filter { (ts, _) -> ts in fromEpochSec until toEpochSec }
                    .map { (ts, rrMs) -> com.noop.data.RrTimedRow(ts = ts, rrMs = rrMs.toInt(), tsSource = "sample", recvMs = ts * 1000L) }
            }
            .sortedBy { it.ts }
            .take(maxTotalRows)
            .toList()
        return@withContext com.noop.ui.today.PaginatedRrResult(
            rows = rows,
            truncated = false,
            pageCount = 1,
            fromEpochSec = fromEpochSec,
            toEpochSec = toEpochSec,
        )
    }
    com.noop.ui.today.readRrTimedPaginated(
        fromEpochSec = fromEpochSec,
        toEpochSec = toEpochSec,
        pageLimit = pageLimit,
        maxTotalRows = maxTotalRows,
    ) { lo, hi, limit ->
        runCatchingCancellable {
            com.noop.data.ToolsAndMoreStore.readCoreRrTimed(deviceId, lo, hi, limit)
                ?: repo.rrTimed(deviceId, lo, hi, limit)
        }.getOrNull()
    }
}

// Declared BEFORE the init block on purpose: the recentDays collector launched from init
// runs synchronously on Main.immediate and reads this on its very first (cached) emission —
// a declaration after init would still be null there (JVM initializes fields in declaration
// order) and crash the constructor. Opt-OUT, default ON (Android has always run the watch);
// port of macOS behavior.illnessWatch, which is opt-in.

/** Last (bins, daysObserved) computed on the collector pass. Reused by the cycle-tracking
 *  re-evaluates below so they need no store read of their own — without this, flipping the
 *  cycle-tracking toggle would blank the body clock until the next collector tick.
 *
 *  Those sites now go through [freshCircadianBins], which reads the store ONLY when this cache is
 *  empty, and they sit inside `viewModelScope.launch`. On `Dispatchers.Main.immediate` a body that
 *  never suspends runs inline, so the populated-cache path is as immediate as the plain call it
 *  replaced; only the empty-cache case actually defers. (This comment previously said the
 *  re-evaluate was SYNCHRONOUS and had no coroutine — true before that change, not after.)
 *
 *  Not volatile and not synchronised, deliberately: the write resumes on `viewModelScope`
 *  (Dispatchers.Main.immediate) and the read is a UI-thread settings callback, so both touch it on
 *  the main thread. The Swift twin gets the same guarantee from `@MainActor` on AppModel. */

/**
 * The pure half of the body-clock binning (#852): hourly HR buckets + a timezone offset -> a per-hour
 * activity profile and the number of distinct local days it spans.
 *
 * Separated from the store read so it is unit-testable with no Context, no ViewModel and no database.
 * Byte-for-byte mirror of the maths in Swift `AppModel.computeCircadianPhase`: the >= 24-bucket floor,
 * pooling by LOCAL hour-of-day, mean bpm per populated hour, and distinct local days as `daysObserved`.
 */
internal fun circadianBinsFrom(
    buckets: List<com.noop.data.HrBucket>,
    tzOffsetSeconds: Long,
): Pair<List<CircadianEngine.ActivityBin>, Int> {
    if (buckets.size < 24) return emptyList<CircadianEngine.ActivityBin>() to 0
    val sums = DoubleArray(24)
    val counts = IntArray(24)
    val days = HashSet<Long>()
    for (b in buckets) {
        val local = b.bucket + tzOffsetSeconds
        val hour = (((local % 86_400L) + 86_400L) % 86_400L / 3_600L).toInt()
        sums[hour] += b.avgBpm
        counts[hour] += 1
        days.add(local / 86_400L)
    }
    val bins = (0 until 24).mapNotNull { h ->
        if (counts[h] > 0) CircadianEngine.ActivityBin(h.toDouble(), sums[h] / counts[h]) else null
    }
    return bins to days.size
}

internal fun AppViewModel.observeDailySummary() {
    // Recompute the illness banner + today's row whenever cached days change.
    viewModelScope.launch {
        recentDays.collect { days ->
            // Only treat a row as "today" if its date is the phone's ACTUAL local calendar day.
            // Was days.lastOrNull() — the newest stored row regardless of date — so after importing
            // historical data the newest import (e.g. months old) showed as today's synthesis (#23).
            // Resolve via the LOGICAL day (rolls at 04:00 local), so between midnight and 4am we keep
            // showing the prior logical day's row instead of an empty new-calendar-day row (#144).
            // Presentation-only: stored row keys are untouched.
            //
            // Non-UTC pre-04:00 carve-out (#304): a user who sleeps before midnight and wakes before
            // the 04:00 rollover has the just-finished night banked under the NEW local calendar day
            // (sleep is keyed by the local wake-day), while the logical key still points at yesterday.
            // So: if the local calendar day differs from the logical day AND a row for the local day
            // has a banked night (totalSleepMin != null), prefer it; otherwise fall back to the
            // logical-day row, preserving the #144 anti-blank guard (no night yet ⇒ keep yesterday's).
            val reading = GooseSessionClocks.current().capture()
            val logicalKey = reading.logicalDay.toString()
            val localKey = reading.civilDate.toString()
            val mergeSnapshot = _mergedSources.value
            val calibration = resolveCalibrationStatus(days, logicalKey, mergeSnapshot)
            _calibrationStatus.value = calibration
            val todayResolved = resolveTodayRow(days, logicalKey, localKey)?.let { row ->
                val rowCalibration = resolveCalibrationStatus(days, row.day, mergeSnapshot)
                val gated = if (calibration.canShowRecoveryPct && rowCalibration.canShowRecoveryPct) {
                    row.recovery
                } else null
                row.copy(recovery = gated)
            }
            _today.value = todayResolved
            val liveSnap = ble.state.value
            val liveTwinState = if (resolveTwinStrapOffWrist(liveSnap.connected, liveSnap.wristThisLink)) {
                TwinStateId.OFF_WRIST
            } else {
                TwinStateId.IDLE_PERCH
            }
            _twinReadout.value = calibration.twinReadout(
                isPastDay = false,
                liveState = liveTwinState,
                signals = TwinStateReadout.Signals(
                    heartRateBpm = withContext(Dispatchers.IO) { liveBpmNow() },
                    restingHrBpm = todayResolved?.restingHr,
                    sleepMinutes = todayResolved?.totalSleepMin,
                ),
            )
            // Sample mode suppresses all live persistence, notifications, prefs writes, and widget sync.
            if (noopApp.writerAdmission.isSampleMode) return@collect
            val summaryGen = noopApp.writerAdmission.currentGeneration()
            // One answer to how much sleep tonight needs, so the planner, Today and the nudge plan the same night. One that
            // could not be read changes nothing.
            com.noop.data.TrendsAndPhysiologyStore.readTonightNeed()?.let { need ->
                if (!noopApp.writerAdmission.isSampleMode && noopApp.writerAdmission.isGenerationCurrent(summaryGen)) {
                    com.noop.ui.sleep.GooseSleepPlannerLogic.syncTonight(appContext, need)
                }
            }
            // W6.2 F04: Offload multi-year IllnessWatch evaluation off Dispatchers.Main.
            val evaluatedAlert = withContext(Dispatchers.Default) {
                (if (_illnessWatchEnabled.value && todayResolved != null &&
                    days.lastOrNull()?.day == todayResolved.day
                ) {
                    IllnessWatch.evaluate(days)
                } else null)
                    ?.let { IllnessAlertNotifier.withWindow(appContext, it, days) }
            }
            _healthAlert.value = evaluatedAlert
            if (!noopApp.writerAdmission.isSampleMode && noopApp.writerAdmission.isGenerationCurrent(summaryGen) && days.size >= 14) {
                IllnessAlertNotifier.onEvaluated(appContext, _healthAlert.value)
            }
            if (!noopApp.writerAdmission.isSampleMode && noopApp.writerAdmission.isGenerationCurrent(summaryGen)) {
                _today.value?.let { todayRow ->
                    val gatedCharge = calibration.displayedRecoveryPct(todayRow.recovery)
                    if (todayRow.totalSleepMin != null && com.noop.widget.settledNight(todayRow.day) == true) {
                        ScheduledReportNotifier.onMorning(
                            context = appContext,
                            reportDay = todayRow.day,
                            chargePct = gatedCharge.scorePctOrNull(),
                            restPct = withContext(Dispatchers.IO) {
                                CoreMath.restFromDaily(todayRow, restTraits.value).scorePctOrNull()
                            },
                        )
                    }
                    StrainTargetNotifier.onStrainTarget(
                        context = appContext,
                        day = todayRow.day,
                        dayStrain21 = todayRow.strain?.let { UnitFormatter.effortValue(it, EffortScale.WHOOP) },
                        target21 = optimalStrainRange(gatedCharge)?.first,
                    )
                }
            }
            // W6.2 F04: Offload multi-year V5HealthSignals + circadian bins + cycle starts off Main.
            runCatchingCancellable {
                val computedV5 = withContext(Dispatchers.Default) {
                    val bins = circadianActivityBins()
                    val loggedPeriodStarts = CycleTrackingStore(repo).starts()
                    val evaluated = V5HealthSignals.evaluate(
                        days = days,
                        cycleOptedIn = _cycleTrackingEnabled.value,
                        loggedPeriodStarts = loggedPeriodStarts,
                        journalContext = illnessJournalContext(days),
                        activityBins = bins.first,
                        daysObserved = bins.second,
                    )
                    Triple(bins, loggedPeriodStarts, evaluated)
                }
                lastCircadianBins = computedV5.first
                _periodStarts.value = computedV5.second
                _v5Signals.value = withCoreCycle(computedV5.third)
            }
            viewModelScope.launch(Dispatchers.IO) {
                if (noopApp.writerAdmission.isSampleMode || !noopApp.writerAdmission.isGenerationCurrent(summaryGen)) return@launch
                runCatchingCancellable {
                    val nowSec = System.currentTimeMillis() / 1000L
                    val sessions = repo.sleepSessionsUnion(
                        deviceId = activeStrapId,
                        from = nowSec - 14L * 86_400L,
                        to = nowSec,
                    )
                    val midsleep = com.noop.alarm.WindDownStore.inferHabitualMidsleepMinutes(
                        sessions.map { it.startTs to it.endTs },
                    )
                    if (!noopApp.writerAdmission.isSampleMode && noopApp.writerAdmission.isGenerationCurrent(summaryGen)) {
                        NoopPrefs.setHabitualMidsleepMinutes(appContext, midsleep)
                    }
                }
                if (noopApp.writerAdmission.isSampleMode || !noopApp.writerAdmission.isGenerationCurrent(summaryGen)) return@launch
                runCatchingCancellable {
                    val live = ble.state.value
                    val settled = com.noop.widget.settledNight(logicalKey)
                    val widgetDay = widgetRow(days, logicalKey)
                    val widgetDayCalibration = widgetDay?.let { resolveCalibrationStatus(days, it.day, mergeSnapshot) } ?: calibration
                    val gatedWidgetRecovery = if (calibration.canShowRecoveryPct && widgetDayCalibration.canShowRecoveryPct) {
                        widgetDay?.recovery?.roundToInt()
                    } else null
                    val stressCurve = if (WidgetSnapshotStore.hasStressWidget(appContext)) {
                        com.noop.widget.StressWidgetProducer.todayCurve(repo, activeStrapId)
                    } else {
                        null
                    }
                    pushDailySummaryWidgetSnapshot(
                        context = appContext,
                        writerAdmission = noopApp.writerAdmission,
                        expectedGeneration = summaryGen,
                        snap = WidgetSnapshot(
                            scoreDay = logicalKey,
                            sleepSettled = settled,
                            recoveryPct = gatedWidgetRecovery.takeIf { settled == true },
                            restPct = widgetDay?.takeIf { settled == true }?.let { CoreMath.restFromDaily(it, restTraits.value)?.roundToInt() },
                            strainTenths = com.noop.widget.widgetStrainTenths(widgetDay?.strain),
                            // The same question as the background service asks, which also writes this widget.
                            heartRate = withContext(Dispatchers.IO) { ble.liveBpm() },
                            batteryPct = LiveConsoleReadout.batteryPercent(
                                activeIsWhoop = ble.activeDeviceIsWhoop,
                                whoopPct = live.batteryNow,
                                ringPct = null,
                            ),
                            connected = live.connected,
                            stressSeries = stressCurve?.points ?: emptyList(),
                            stressDay = stressCurve?.epochDay,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Publishes the daily summary widget snapshot carrying [expectedGeneration] straight into
 * [WidgetSnapshotStore.push] so a summary computed before a Sample mode enter/exit round-trip
 * can never acquire a fresh post-Sample generation and overwrite widget prefs (`#10b`).
 */
internal suspend fun pushDailySummaryWidgetSnapshot(
    context: Context,
    writerAdmission: com.noop.ProcessWriterAdmission,
    expectedGeneration: Long,
    snap: WidgetSnapshot,
) {
    if (writerAdmission.isSampleMode || !writerAdmission.isGenerationCurrent(expectedGeneration)) return
    WidgetSnapshotStore.push(
        context = context,
        snap = snap,
        writerAdmission = writerAdmission,
        expectedGeneration = expectedGeneration,
    )
}

/** WHOOP-style day streak (#569): consecutive local days that carry a Charge score, computed on
 *  device from the merged daily metrics. A day "qualifies" when its [com.noop.data.DailyMetric] has a
 *  non-null `recovery`. Pure math lives in [com.noop.analytics.StreakCalculator] (Swift/Kotlin twin). */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun AppViewModel.observeStreaks(): StateFlow<com.noop.analytics.StreakCalculator.Streaks> =
    authoritativeDeviceIdFlow
        .flatMapLatest { activeId -> repo.recentDaysMergedCoalescedFlow(activeId) }
        .map { days ->
            val nowSec = System.currentTimeMillis() / 1000L
            val tz = java.util.TimeZone.getDefault().getOffset(nowSec * 1000L) / 1000L
            val today = com.noop.analytics.DayTimeCodec.dayString(nowSec, tz)
            com.noop.analytics.StreakCalculator.streaks(
                dayKeys = days.map { it.day },
                qualified = days.map { it.recovery != null },
                today = today,
            )
        }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000L),
            com.noop.analytics.StreakCalculator.Streaks(0, 0),
        )

/**
 * The circadian bins, re-read first if the cache is empty.
 *
 * Only the main collect path refreshed [lastCircadianBins]; the cycle-tracking paths reused whatever
 * was cached, which starts as `emptyList() to 0` and returns to empty whenever a store read fails
 * (`circadianActivityBins` swallows that to an empty list). Either way a cycle re-evaluation would
 * then hand `V5HealthSignals` no bins, drop below its six-bin floor, and null out `bodyClock` — the
 * Health card disappearing on a device whose data is fine, which is exactly the symptom that started
 * this. Refreshing only when EMPTY keeps the cheap path cheap: a populated cache is left alone and
 * the collector stays the thing that keeps it current.
 */
private suspend fun AppViewModel.freshCircadianBins(): Pair<List<CircadianEngine.ActivityBin>, Int> {
    if (lastCircadianBins.first.isEmpty()) lastCircadianBins = circadianActivityBins()
    return lastCircadianBins
}

/**
 * Per-hour activity profile for the body clock (#852), from the last ~14 days of hourly HR buckets.
 * HR amplitude is a usable rest/activity rhythm proxy when raw motion is not to hand.
 *
 * Byte-for-byte mirror of Swift `AppModel.computeCircadianPhase`: 3600 s buckets, the >= 24-bucket
 * floor, pooling by LOCAL hour-of-day, and `daysObserved` as the count of distinct local days. The
 * binning lives here rather than in `CircadianEngine` precisely because Swift keeps it in AppModel —
 * the engine stays an untouched byte-for-byte mirror on both platforms.
 *
 * Returns an empty list when there is too little to read; the caller treats that as "no estimate".
 */
private suspend fun AppViewModel.circadianActivityBins(): Pair<List<CircadianEngine.ActivityBin>, Int> {
    val nowMs = System.currentTimeMillis()
    val now = nowMs / 1000L
    val from = now - 14L * 86_400L
    // hrBucketsUnion, not hrBuckets: the Swift twin's `repo.hrBuckets(from:to:)` UNIONs the active
    // strap with the canonical "my-whoop" (#814 read spine). Reading one id here would give Android
    // strictly less data than Apple after a strap re-add — enough to miss the 24-bucket floor and
    // render no estimate where Swift renders one. Single-WHOOP install resolves to one id either way.
    val buckets = runCatchingCancellable { repo.hrBucketsUnion(deviceId, from, now, 3_600L) }
        .getOrDefault(emptyList())
    val tz = TimeZone.getDefault().getOffset(nowMs) / 1000L
    return circadianBinsFrom(buckets, tz)
}

/**
 * Recent daily metrics (newest last), backing the Today grid + illness watch.
 * MERGED: imported "my-whoop" rows win per day; on-device computed "my-whoop-noop"
 * rows (from [IntelligenceEngine]) gap-fill, so recovery/strain/sleep populate from
 * the strap with no WHOOP import.
 */
/**
 * Collects raw daily rows across core/Room PLUS explicit Health Connect and Apple Health tables
 * even when [coreRows] is an empty non-null list (e.g. Health Connect-only user with core ready).
 */
internal suspend fun loadRecentRawDailyRows(
    coreRows: List<DailyMetric>?,
    readRoomBase: suspend () -> List<DailyMetric>,
    readHealthConnect: suspend () -> List<DailyMetric>,
    readAppleHealth: suspend () -> List<DailyMetric>,
): List<DailyMetric> {
    val base = coreRows ?: readRoomBase()
    val hc = runCatchingCancellable { readHealthConnect() }.getOrDefault(emptyList())
    val apple = runCatchingCancellable { readAppleHealth() }.getOrDefault(emptyList())
    return base + hc + apple
}

internal fun AppViewModel.observeRecentDays(): StateFlow<List<DailyMetric>> =
    // W6.2 F02/P08/P1#2: Drive dashboard hydration from ONE revision- and identity-coalesced snapshot
    // so active-device switches and startup warm resolution immediately refresh the dashboard.
    combine(
        com.noop.core.CoreReaderState.dataRevision,
        authoritativeDeviceIdFlow,
        sampleSandbox.state,
    ) { _, activeId, sample -> activeId to sample }
        // A read that finds no store (the core's store has not opened) emits nothing and the flow lives: the open ticks
        // the revision and this reads again. Any other failure still fails the flow. No `.catch` after it: that ends the
        // flow, and `recentDays` would never update once the store opens.
        .mapUnlessNoStore { (activeId, sample) ->
            if (sample.active) {
                return@mapUnlessNoStore sampleSandbox.fixture(anchorDate = logicalDayNow()).dailyMetrics
            }
            val reading = GooseSessionClocks.current().capture()
            val todayKey = DayKey.format(reading.civilDate)
            val cutoff = Baselines.cutoffKey(todayKey, WhoopRepository.RECENT_DAYS_CAP)
            val coreRows = if (coreReadsReady()) {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    com.noop.core.CoreDailyRows.rows(cutoff, "9999-12-31", activeId)
                }
            } else {
                null
            }
            val rawRows = loadRecentRawDailyRows(
                coreRows = coreRows,
                readRoomBase = { repo.recentDaysMergedSnapshot(activeId) },
                readHealthConnect = { repo.dailyMetrics("health-connect", cutoff, "9999-12-31") },
                readAppleHealth = { repo.dailyMetrics("apple-health", cutoff, "9999-12-31") },
            )
            val (merged, mergeResult) = mergeDailyMetricsWithSourcePolicy(rawRows)
            _mergedSources.value = mergeResult
            gateRecoveryByCalibration(com.noop.core.CoreShownScores.onto(merged), mergeResult)
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

/** How long the Lab compare waits for the recent rows before it answers that it has none. */
private const val LAB_COMPARE_WAIT_MS = 5_000L

/** Room's merge against the core's for the recent window: every disagreeing (day, field), for the Lab check. */
internal suspend fun AppViewModel.compareDailyRowsWithCoreImpl(): List<com.noop.core.CoreDailyRows.Deviation>? = withContext(Dispatchers.IO) {
    // The observed flow skips reads that find no store and waits for the open: a Lab check answers "no answer" (null)
    // after a few seconds instead of waiting until the store opens.
    val room = kotlinx.coroutines.withTimeoutOrNull(LAB_COMPARE_WAIT_MS) { repo.recentDaysMergedFlow(deviceId).first() }
        ?: return@withContext null
    if (room.isEmpty()) return@withContext emptyList()
    com.noop.core.CoreDailyRows.rows(room.first().day, room.last().day, deviceId)?.let {
        com.noop.core.CoreDailyRows.compare(room, it)
    }
}

/**
 * #2525: the Charge baselines (HRV, resting HR, respiration) resolved with the engine's own rule from the
 * imported and own daily rows, read apart because the rule needs to know which nights are imported. The
 * single funnel every Charge readout below the headline reads (the "What shaped it" rows, the
 * calibration count, the confidence tier), so none of them can fold a different history than the score
 * was computed against. Since AI-35 these are the INPUTS: each shown day resolves its own baselines from
 * them ([ChargeBaselineInputs.resolve], the nights before it), with the two recalibration epochs read on
 * each emission exactly as the engine reads them per pass. The read range reaches the window before the
 * oldest day a screen shows; [ChargeBaselines.history] trims to each day's own. Mirrors the Swift
 * `Repository.chargeBaselines(forDay:)`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun AppViewModel.observeChargeInputs(): StateFlow<ChargeBaselineInputs?> =
    authoritativeDeviceIdFlow
        .flatMapLatest { activeId ->
            val startSec = System.currentTimeMillis() / 1000L
            val startTz = java.util.TimeZone.getDefault().getOffset(startSec * 1000L) / 1000L
            // A shown day up to four months back still gets its full window of nights before it.
            val from = Baselines.cutoffKey(DayTimeCodec.dayString(startSec, startTz), ChargeBaselines.windowDays + 120)
            combine(
                repo.importedDailyUnionFlow(activeId, from, "9999-12-31"),
                repo.computedDailyUnionFlow(activeId, from, "9999-12-31"),
            ) { imported, own ->
                val nowSec = System.currentTimeMillis() / 1000L
                val tz = java.util.TimeZone.getDefault().getOffset(nowSec * 1000L) / 1000L
                val prefs = NoopPrefs.of(appContext)
                ChargeBaselineInputs(
                    imported = imported,
                    own = own,
                    todayKey = DayTimeCodec.dayString(nowSec, tz),
                    hrvEpoch = prefs.getLong(Baselines.hrvBaselineEpochKey, 0L).toDouble(),
                    recoveryEpoch = prefs.getLong(Baselines.recoveryBaselineEpochKey, 0L).toDouble(),
                )
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

/** AI-35: the stored Rest traits of the wearer's nights, for every Rest rebuilt from a daily row. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun AppViewModel.observeRestTraits(): StateFlow<com.noop.analytics.RestTraitLookup> =
    authoritativeDeviceIdFlow
        // The `.catch` sits inside: after it the whole flow ended, and the traits stayed empty for the life of the
        // ViewModel. Inside, a failure empties this device's traits only until the next device id. A store that has
        // not opened yet is no failure here: the observed reads skip it and read again when it opens.
        .flatMapLatest { activeId ->
            repo.restTraitsFlow(activeId).catch { emit(com.noop.analytics.RestTraitLookup.EMPTY) }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.noop.analytics.RestTraitLookup.EMPTY)

/** Today's Charge baselines (the nights before today, AI-35); a past day resolves through [chargeBaselineInputs]. */
internal fun AppViewModel.observeChargeBaselines(): StateFlow<ChargeBaselines.Resolved?> = chargeBaselineInputs
    .map { it?.resolve(it.todayKey) }
    .flowOn(Dispatchers.Default)
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

/**
 * #103: SpO₂ candidate @82 nightly mean per day, loaded from the "spo2_candidate" metricSeries
 * key (written by IntelligenceEngine when the experimental display toggle is ON). Empty when the
 * toggle is OFF or no candidate data exists — the Blood O₂ tile then behaves exactly as before.
 * Mirrors the iOS HealthView loading `spo2_candidate` from the repo.
 */
internal fun AppViewModel.observeSpo2Candidates(): StateFlow<Map<String, Double>> =
    combine(recentDays, NoopPrefs.spo2CandidateDisplayFlow(appContext)) { days, toggleOn ->
        if (!toggleOn || days.isEmpty()) emptyMap()
        else {
            val from = days.first().day
            val to = days.last().day
            repo.metricSeriesComputedUnion(deviceId, "spo2_candidate", from, to)
                .associate { it.day to it.value }
        }
    }.flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

/**
 * #1118: per-night HRV over-count flags (1/0), loaded from the "hrv_rr_overcount" metricSeries key
 * (written by IntelligenceEngine for every scored night with in-sleep R-R). Drives the HRV tile's
 * "unverified · over-reports R-R" caveat on a WHOOP 4.0 over-counted night. Always loaded (no toggle,
 * unlike the SpO₂ candidate). Mirrors iOS HealthView loading `hrv_rr_overcount`.
 */
internal fun AppViewModel.observeHrvOverCounts(): StateFlow<Map<String, Double>> =
    recentDays.map { days ->
        if (days.isEmpty()) emptyMap()
        else repo.metricSeriesComputedUnion(deviceId, "hrv_rr_overcount", days.first().day, days.last().day)
            .associate { it.day to it.value }
    }.flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

/**
 * The whole merged daily history (Swift `Repository.days`): with the Lab switch on, reads directly
 * from the shared core's merge (`CoreDailyRows`, revision-cached) without running and discarding
 * a redundant Kotlin merge (W6.2 F02). Falls back to `repo.daysMerged` only when core is absent.
 */
internal suspend fun AppViewModel.mergedDaysImpl(deviceId: String): List<com.noop.data.DailyMetric> = withContext(Dispatchers.IO) {
    val core = if (coreReadsReady()) {
        com.noop.core.CoreDailyRows.rows("0000-01-01", "9999-12-31", deviceId)
    } else {
        null
    }
    core ?: repo.daysMerged(deviceId)
}

/** Resolves whether [dayKey] is backed by an imported WHOOP CSV row (`whoop_csv_import`) or live MG scoring (`goose_mg_live`). */
internal suspend fun AppViewModel.resolveDayProvenanceImpl(
    dayKey: String,
    heroSources: List<String>,
): com.noop.domain.GooseDayProvenance? = withContext(Dispatchers.IO) {
    val hasImported = runCatchingCancellable {
        repo.dailyMetrics(WhoopRepository.WHOOP_SOURCE, dayKey, dayKey).isNotEmpty()
    }.getOrDefault(false)
    val hasComputed = runCatchingCancellable {
        repo.computedDailyUnion(activeStrapId, dayKey, dayKey).isNotEmpty()
    }.getOrDefault(false)
    com.noop.domain.GooseLogic.resolveDayProvenance(
        hasImportedWhoopRow = hasImported,
        hasComputedRow = hasComputed,
        heroSources = heroSources,
    )
}

/**
 * The Lab switch (`CoreDailyRows.coreReads`), once the core's input lanes hold Room's rows: adopted first if
 * this process has not checked them yet, off while they are missing or wait for a repair, so the core's
 * imports never read as empty days or a short workout list.
 */
internal suspend fun AppViewModel.coreReadsReady(): Boolean {
    if (!com.noop.core.CoreDailyRows.coreReads(appContext)) return false
    if (!com.noop.core.CoreInputLanes.ready) {
        runCatchingCancellable { repo.ensureSharedJournalHydration() }
            .onFailure { if (it is kotlin.coroutines.cancellation.CancellationException) throw it }
    }
    return com.noop.core.CoreInputLanes.ready
}

// --- Illness watch (opt-out; the evaluation itself is the pure IllnessWatch.evaluate).
// State lives next to _healthAlert above (declaration-order constraint); setter here with
// the other settings mutators. ---
internal fun AppViewModel.setIllnessWatchEnabledImpl(enabled: Boolean) {
    _illnessWatchEnabled.value = enabled
    NoopPrefs.setIllnessWatch(appContext, enabled)
    // Recompute now — the recentDays collector only fires on data changes.
    val days = recentDays.value
    _healthAlert.value = (if (enabled && _today.value != null &&
        days.lastOrNull()?.day == _today.value?.day
    ) {
        IllnessWatch.evaluate(days)
    } else null)
        ?.let { IllnessAlertNotifier.withWindow(appContext, it, days) }
    // Reported like any other evaluation, because the persisted edge (#2586) is only correct if
    // EVERY change of state reaches it. Switching the watch off while an alert was raised used to
    // clear the banner here and leave the stored flag raised, so the next genuine transition —
    // possibly months later, after switching the watch back on — would be read as "already raised"
    // and silently suppressed.
    if (days.size >= 14) IllnessAlertNotifier.onEvaluated(appContext, _healthAlert.value)
}

/** #hide-cycle: hide/show the cycle-awareness offer. Hiding also stops active tracking, so "hidden"
 *  means fully gone; showing re-offers it. Reversible. Twin of the iOS Automations master toggle. */
internal fun AppViewModel.setCycleAwarenessHiddenImpl(hidden: Boolean) {
    _cycleAwarenessHidden.value = hidden
    NoopPrefs.setCycleAwarenessHidden(appContext, hidden)
    if (hidden && _cycleTrackingEnabled.value) setCycleTrackingEnabled(false)
}

/** Flip cycle awareness (v5 skin-temp suite). Persists and recomputes the v5 signals immediately so
 *  the Health hub's Cycle card flips between its opt-in card and the live result without a data change. */
internal fun AppViewModel.setCycleTrackingEnabledImpl(enabled: Boolean) {
    _cycleTrackingEnabled.value = enabled
    NoopPrefs.setCycleTracking(appContext, enabled)
    // Launched, like the sibling toggles, because the bins may need a store read before this snapshot
    // is safe to publish — evaluating straight off an empty cache is what erased `bodyClock`.
    viewModelScope.launch {
        val days = recentDays.value
        runCatching {
            val evaluated = withContext(Dispatchers.Default) {
                val bins = freshCircadianBins()
                V5HealthSignals.evaluate(
                    days = days,
                    cycleOptedIn = enabled,
                    loggedPeriodStarts = _periodStarts.value,
                    journalContext = illnessJournalContext(days),
                    activityBins = bins.first,
                    daysObserved = bins.second,
                )
            }
            _v5Signals.value = withCoreCycle(evaluated)
        }
    }
}

/** #103: Flip the SpO₂ candidate display toggle. Persists and immediately re-scores so the @82
 *  candidate is computed and persisted on this flip — without this the user waits up to 15 min
 *  for the next analyze loop, and the Blood Oxygen tile stays blank in the meantime. Mirrors the
 *  iOS SettingsView `.onChangeCompat` → `analyzeRecent()` pattern. */
internal fun AppViewModel.setSpo2CandidateDisplayImpl(enabled: Boolean) {
    NoopPrefs.setSpo2CandidateDisplay(appContext, enabled)
    viewModelScope.launch { rescoreAfterEdit() }
}

/** #1545: the Effort TRIMP recipe changes stored Effort for EVERY day in the window, so re-score on
 *  the flip rather than leaving the user on the old recipe's numbers until the next analyze tick —
 *  which the toggle's own copy promises. Twin of the iOS onChange handler. */
internal fun AppViewModel.setBanisterEffortImpl(enabled: Boolean) {
    NoopPrefs.setBanisterEffort(appContext, enabled)
    viewModelScope.launch { rescoreAfterEdit() }
}

/**
 * Lab: rated strength sessions add to Effort (#2438). As on iOS the flip scores the whole history again in the
 * core, unchanged days reused, so a store imported from an iPhone moves too, not only the last three weeks.
 */
internal fun AppViewModel.setEffortStrengthBonusImpl(enabled: Boolean) {
    com.noop.core.CoreFeatures.setEffortStrengthBonus(appContext, enabled)
    viewModelScope.launch {
        val analyzed = withContext(Dispatchers.IO) {
            com.noop.core.CoreShadowHost.ensureStarted(appContext, deviceId)
            val experiment = PuffinExperiment.from(appContext)
            com.noop.core.CoreAnalysis.analyzeAndWait(deviceId,
                profileStore, effortBanister = NoopPrefs.banisterEffort(appContext),
                sleepStagerV2 = experiment.experimentalSleepV2,
                motionAwareWake = experiment.motionAwareWake,
                deepHrvWindow = UnitPrefs.hrvWindow(appContext) == HrvWindow.DEEP_SLEEP,
                dayCycleMode = NoopPrefs.dayCycleMode(appContext).persistedValue,
                healthspan = com.noop.core.CoreFeatures.healthspan(appContext),
                rhythmAge = com.noop.core.CoreFeatures.rhythmAge(appContext),
                extras = com.noop.core.CoreAnalysis.extras(appContext, profileStore,
                    spo2CandidateDisplay = NoopPrefs.spo2CandidateDisplay(appContext),
                    historyRescore = true))
        }
        if (!analyzed) rescoreAfterEdit()
    }
}

/**
 * The cycle phase from the shared core (`CycleReading.swift`), the reading the iPhone runs, in place of the Kotlin
 * classifier's, so the cycle page, the Today card and the tracker cannot disagree with iOS. The Kotlin result
 * stays when the core is not there or tracking is off.
 */
private suspend fun AppViewModel.withCoreCycle(snapshot: V5HealthSignals.Snapshot): V5HealthSignals.Snapshot {
    if (!_cycleTrackingEnabled.value) return snapshot
    val core = withContext(Dispatchers.IO) { runCatchingCancellable { com.noop.core.CoreCycle.phase(appContext) }.getOrNull() }
    return if (core != null) snapshot.copy(cycle = core) else snapshot
}

/** Reads the logged starts and the phase again after a log written through the core. */
internal fun AppViewModel.refreshCycleImpl() {
    viewModelScope.launch { reloadPeriodStartsAndCycle(CycleTrackingStore(repo)) }
}

/** Log one local day as cycle day 1, then immediately re-run the classifier with the new anchor. */
internal fun AppViewModel.logPeriodStartImpl(day: String) {
    viewModelScope.launch {
        val store = CycleTrackingStore(repo)
        store.logStart(day)
        reloadPeriodStartsAndCycle(store)
    }
}

/** Remove one logged start and immediately update the tracker + cycle estimate. */
internal fun AppViewModel.deletePeriodStartImpl(day: String) {
    viewModelScope.launch {
        val store = CycleTrackingStore(repo)
        store.deleteStart(day)
        reloadPeriodStartsAndCycle(store)
    }
}

/** Delete all period-start history after the UI's explicit confirmation. */
internal fun AppViewModel.deleteAllPeriodStartsImpl() {
    viewModelScope.launch {
        val store = CycleTrackingStore(repo)
        store.deleteAll()
        reloadPeriodStartsAndCycle(store)
    }
}

private suspend fun AppViewModel.reloadPeriodStartsAndCycle(store: CycleTrackingStore) {
    val days = recentDays.value
    val (starts, evaluated) = withContext(Dispatchers.Default) {
        val loadedStarts = store.starts()
        val bins = freshCircadianBins()
        val snap = V5HealthSignals.evaluate(
            days = days,
            cycleOptedIn = _cycleTrackingEnabled.value,
            loggedPeriodStarts = loadedStarts,
            journalContext = illnessJournalContext(days),
            activityBins = bins.first,
            daysObserved = bins.second,
        )
        loadedStarts to snap
    }
    _periodStarts.value = starts
    _v5Signals.value = withCoreCycle(evaluated)
}

/**
 * Same-day confounder context for [IllnessSignalEngine] from the day's journal — alcohol / hard-or-late
 * workout / "feeling unwell" suppress an anomaly so a hangover or a late session never reads as illness.
 * Lightweight: derived from the latest day's exercise count + the cached "unwell" flag we can see here.
 * (A fuller journal-tag read lands with the Mind pillar; this keeps the v5 pass honest without new I/O.)
 */
private fun AppViewModel.illnessJournalContext(days: List<DailyMetric>): IllnessSignalEngine.Context {
    val latest = days.lastOrNull()
    val hardOrLate = (latest?.exerciseCount ?: 0) >= 2
    return IllnessSignalEngine.Context(
        hardOrLateWorkout = hardOrLate,
        alreadyUnwell = false,
    )
}
