package com.noop.ui.device

import android.content.Context
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreEcg
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.data.JournalEntry
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.data.mg.ClaspEcgArchive
import com.noop.ecg.CoreEcgAnalysisParser
import com.noop.mg.ecg.EcgPoincareAnalysis
import com.noop.mg.ecg.EcgStripComparison
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.EcgSignalAnalysis
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.recovery.isUnwellJournalQuestion
import com.noop.ui.readMergedJournal
import com.noop.ui.trends.GooseMetricKey
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val KEY_ECG_BASELINE_READING_ID: String = "noop.ecgBaselineReadingId"

internal fun readPinnedEcgBaselineId(context: Context): String? =
    NoopPrefs.of(context).getString(KEY_ECG_BASELINE_READING_ID, null)?.takeIf { it.isNotBlank() }

internal fun writePinnedEcgBaselineId(context: Context, readingId: String?) {
    val edit = NoopPrefs.of(context).edit()
    if (readingId.isNullOrBlank()) edit.remove(KEY_ECG_BASELINE_READING_ID)
    else edit.putString(KEY_ECG_BASELINE_READING_ID, readingId)
    edit.apply()
}

/**
 * Passively derives physiological context chips for a saved ECG strip without touching SQLite schemas:
 * joins same-day `skinTempDevC`, any workout ending within the preceding 2 hours, active Rest Mode,
 * and same-day journal tags (`caffeine`, `alcohol`, `sick`).
 */
internal fun deriveEcgStripContextChips(
    reading: CoreEcg.Reading,
    daysByKey: Map<String, DailyMetric>,
    workouts: List<WorkoutRow> = emptyList(),
    journalByDay: Map<String, List<JournalEntry>> = emptyMap(),
    pinnedBaselineId: String? = null,
    zoneId: ZoneId = ZoneId.systemDefault(),
    temp: TemperatureUnit,
): List<String> {
    val chips = ArrayList<String>(4)
    if (pinnedBaselineId != null && reading.id == pinnedBaselineId) {
        chips.add("Baseline")
    }
    val zdt = Instant.ofEpochSecond(reading.startTs).atZone(zoneId)
    val dayKey = zdt.toLocalDate().toString()

    // Recent workout ending within 2 hours prior to capture
    val recentWorkout = workouts.firstOrNull { w ->
        val endSec = w.endTs
        endSec <= reading.startTs + 300L && (reading.startTs - endSec) in 0L..7_200L
    }
    if (recentWorkout != null) {
        val durMin = ((recentWorkout.endTs - recentWorkout.startTs).coerceAtLeast(0L) / 60L).toInt()
        val sportName = recentWorkout.sport.trim().ifBlank { "Session" }
        chips.add(if (durMin > 0) "Post-$sportName · ${durMin}m" else "Post-$sportName")
    }

    val dayRow = daysByKey[dayKey]
    val tempDev = dayRow?.skinTempDevC
    if (tempDev != null && tempDev.isFinite() && abs(tempDev) >= 0.5) {
        chips.add("Temp ${GooseMetricKey.SkinTemp.formatValue(tempDev, system = UnitSystem.METRIC, temp = temp)}")
    }

    val dayJournal = journalByDay[dayKey].orEmpty().filter { it.answeredYes }
    if (dayJournal.any { it.question.contains("caffeine", ignoreCase = true) }) {
        chips.add("Caffeine")
    }
    if (dayJournal.any { it.question.contains("alcohol", ignoreCase = true) }) {
        chips.add("Alcohol")
    }
    if (dayJournal.any { isUnwellJournalQuestion(it.question) }) {
        chips.add("Unwell")
    }

    return chips.take(4)
}

@OptIn(ExperimentalLayoutApi::class)

@Immutable
internal data class LoadedCompareState(
    val baselineReading: CoreEcg.Reading,
    val candidateReading: CoreEcg.Reading,
    val comparison: EcgStripComparison.ComparisonResult,
)

internal class EcgStripSnapshotCache {
    private val map = HashMap<String, EcgStripComparison.StripSnapshot>()

    suspend fun getOrLoad(
        reading: CoreEcg.Reading,
        loader: suspend (CoreEcg.Reading) -> EcgStripComparison.StripSnapshot?,
    ): EcgStripComparison.StripSnapshot? {
        map[reading.id]?.let { return it }
        val loaded = loader(reading) ?: return null
        map[reading.id] = loaded
        return loaded
    }

    fun retainIds(validIds: Set<String>) {
        map.keys.retainAll(validIds)
    }

    val size: Int get() = map.size
}

internal suspend fun compareCachedStripsOffMain(
    cache: EcgStripSnapshotCache,
    baselineReading: CoreEcg.Reading,
    candidateReading: CoreEcg.Reading,
    validIds: Set<String>,
    loader: suspend (CoreEcg.Reading) -> EcgStripComparison.StripSnapshot?,
): LoadedCompareState? {
    cache.retainIds(validIds)
    val baseSnap = cache.getOrLoad(baselineReading, loader) ?: return null
    val candSnap = cache.getOrLoad(candidateReading, loader) ?: return null
    val comparison = withContext(Dispatchers.Default) {
        EcgStripComparison.compare(baseSnap, candSnap)
    }
    return LoadedCompareState(
        baselineReading = baselineReading,
        candidateReading = candidateReading,
        comparison = comparison,
    )
}

internal suspend fun loadStripSnapshot(
    archive: ClaspEcgArchive,
    reading: CoreEcg.Reading,
    dates: GooseDateFormats = GooseDateFormats(is24Hour = true),
): EcgStripComparison.StripSnapshot? = archive.withReading(reading.id) { detail ->
    val buffer = EcgBuffer(100, EcgHonestyContract.R17_RATE, detail.samples)
    val sig = EcgSignalAnalysis.analyze(buffer)
    val poincare = EcgPoincareAnalysis.analyzeFromSamplesAndPeaksMs(detail.samples, 100, sig.peaks)
    val parsed = CoreEcgAnalysisParser.parse(detail, 100, sig, poincare)
    val shortTs = ecgStripLabel(reading.startTs, dates)
    EcgStripComparison.StripSnapshot(
        id = reading.id,
        label = shortTs,
        capturedAtEpochSec = reading.startTs,
        sampleRateHz = 100,
        samples = detail.samples,
        meanHrBpm = parsed.meanHrBpm.takeIf { it > 0.0 },
        meanRrMs = poincare.meanNnMs.takeIf { it > 0.0 },
        rmssdMs = parsed.rmssdMs,
        sdnnMs = parsed.sdnnMs,
        sd1Ms = poincare.sd1Ms.takeIf { poincare.rrIntervalsMs.size >= 2 },
        qrsMs = parsed.qrsMs,
        qtcMs = parsed.qtcFridericiaMs,
        templateCountsOrMv = parsed.templateDoubleMv,
        templateRIndex = parsed.templateRIndex,
    )
}

/** "5 Dec · 14:32": a strip's short label in the phone's date order and clock. */
internal fun ecgStripLabel(
    startTs: Long,
    dates: GooseDateFormats = GooseDateFormats(is24Hour = true),
): String =
    dates.dayTime(Instant.ofEpochSecond(startTs), ZoneId.systemDefault())

internal fun formatSignedDelta(delta: Double?, unit: String): String {
    if (delta == null || !delta.isFinite()) return "—"
    val r = delta.roundToInt()
    return when {
        r > 0 -> "+$r $unit"
        r < 0 -> "−${abs(r)} $unit"
        else -> "0 $unit"
    }
}

private const val ECG_CONTEXT_MAX_LOOKBACK_SEC: Long = 180L * 86_400L

internal fun computeEcgContextQueryBounds(
    readings: List<CoreEcg.Reading>,
    maxLookbackSeconds: Long = ECG_CONTEXT_MAX_LOOKBACK_SEC,
): Pair<Long, Long>? {
    if (readings.isEmpty()) return null
    val maxReadingTs = readings.maxOf { it.startTs }
    val maxTs = maxReadingTs + 3_600L
    val earliestAllowedTs = (maxReadingTs - maxLookbackSeconds.coerceAtLeast(86_400L)).coerceAtLeast(0L)
    val rawMinTs = (readings.minOf { it.startTs } - 10_800L).coerceAtLeast(0L)
    val minTs = maxOf(rawMinTs, earliestAllowedTs)
    return minTs to maxTs
}

internal fun resolveAllEcgStripContextChips(
    readings: List<CoreEcg.Reading>,
    days: List<DailyMetric>,
    workouts: List<WorkoutRow>,
    journalByDay: Map<String, List<JournalEntry>>,
    pinnedBaselineId: String?,
    zoneId: ZoneId = ZoneId.systemDefault(),
    temp: TemperatureUnit,
): Map<String, List<String>> {
    if (readings.isEmpty()) return emptyMap()
    val daysByKey = days.associateBy { it.day }
    val workoutsByEndDay = HashMap<LocalDate, MutableList<WorkoutRow>>()
    for (w in workouts) {
        val endDate = Instant.ofEpochSecond(w.endTs).atZone(zoneId).toLocalDate()
        workoutsByEndDay.getOrPut(endDate) { ArrayList(2) }.add(w)
    }
    return readings.associate { r ->
        val rDate = Instant.ofEpochSecond(r.startTs).atZone(zoneId).toLocalDate()
        val nearbyWorkouts = buildList {
            workoutsByEndDay[rDate.minusDays(1)]?.let { addAll(it) }
            workoutsByEndDay[rDate]?.let { addAll(it) }
            workoutsByEndDay[rDate.plusDays(1)]?.let { addAll(it) }
        }
        r.id to deriveEcgStripContextChips(
            reading = r,
            daysByKey = daysByKey,
            workouts = nearbyWorkouts,
            journalByDay = journalByDay,
            pinnedBaselineId = pinnedBaselineId,
            zoneId = zoneId,
            temp = temp,
        )
    }
}

@Composable
internal fun rememberEcgStripContextById(
    viewModel: AppViewModel,
    readings: List<CoreEcg.Reading>?,
    pinnedBaselineId: String?,
): Map<String, List<String>> {
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var workoutsAndJournal by remember {
        mutableStateOf<Pair<List<WorkoutRow>, Map<String, List<JournalEntry>>>>(emptyList<WorkoutRow>() to emptyMap())
    }

    LaunchedEffect(readings, coreRevision) {
        val list = readings.orEmpty()
        val bounds = computeEcgContextQueryBounds(list)
        if (bounds == null) {
            workoutsAndJournal = emptyList<WorkoutRow>() to emptyMap()
            return@LaunchedEffect
        }
        workoutsAndJournal = withContext(Dispatchers.IO) {
            val (minTs, maxTs) = bounds
            val zone = ZoneId.systemDefault()
            val fromDay = Instant.ofEpochSecond(minTs).atZone(zone).toLocalDate().toString()
            val toDay = Instant.ofEpochSecond(maxTs).atZone(zone).toLocalDate().toString()
            val strapIds = WhoopRepository.importedSourceIdsFor(viewModel.activeStrapId)
            val workouts = runCatchingCancellable {
                strapIds.flatMap { dev -> viewModel.repo.workouts(dev, minTs, maxTs) }
            }.getOrNull().orEmpty()
            val journal = runCatchingCancellable {
                readMergedJournal(viewModel.repo, viewModel.activeStrapId, fromDay, toDay)
                    .groupBy { it.day }
            }.getOrNull().orEmpty()
            workouts to journal
        }
    }

    val temp = UnitPrefs.temperature(LocalContext.current)
    return remember(readings, days, workoutsAndJournal, pinnedBaselineId, temp) {
        resolveAllEcgStripContextChips(
            readings = readings.orEmpty(),
            days = days,
            workouts = workoutsAndJournal.first,
            journalByDay = workoutsAndJournal.second,
            pinnedBaselineId = pinnedBaselineId,
            zoneId = ZoneId.systemDefault(),
            temp = temp,
        )
    }
}

