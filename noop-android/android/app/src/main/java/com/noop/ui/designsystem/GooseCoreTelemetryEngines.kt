package com.noop.ui.designsystem

import com.noop.analytics.spacetime.MicroSleepStage
import com.noop.analytics.spacetime.MicroRrBeat
import com.noop.analytics.spacetime.MicroSleepEpoch
import com.noop.analytics.spacetime.MicroNightTrace
import com.noop.analytics.spacetime.GooseSpacetimeMicroEngine
import com.noop.analytics.spacetime.RrTraceSegment
import com.noop.analytics.spacetime.RrTrace
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import com.noop.ui.glossary.GooseGlossary
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

// Pure, deterministic cross-platform Telemetry & Bio-Chronobiotic Engines:
// 1. 1-hour R-R Intervals (Beat Loom Δln(RR), explicit signal gaps > 2.5 s, Contact Print, Phase Engine schedule)
// 2. 21d/90d Circadian Phase Lock (t' = t - t_trigger alignment across historical nights + nadir timing delta)
// 3. Bedtime Cutoff slice & live 36h PK trajectories

enum class PhaseLockTrigger(val label: String) {
    Chrono(GooseGlossary.CLOCK),
    SleepOnset(GooseGlossary.SLEEP_ONSET),
    Dinner(GooseGlossary.DINNER),
    LastCaffeine(GooseGlossary.LAST_CAFFEINE),
    HrNadir(GooseGlossary.HR_NADIR),
}

data class PhaseLockNight(
    val dayIso: String,
    val triggerEpochs: Map<PhaseLockTrigger, Long>,
    val restingHrBpm: Double? = null,
    val hrvMs: Double? = null,
    val sleepMinutes: Double? = null,
    val nadirEpochSec: Long? = null,
    val hrSamples: List<Pair<Long, Double>>,
    val nadirBpm: Double? = null,
)

data class PhaseLockResult(
    val trigger: PhaseLockTrigger,
    val historicalCurves: List<FloatArray>,
    val latestCurve: FloatArray,
    val latestNadirRelMin: Int?,
    val medianNadirRelMin: Int?,
    val nadirDeltaMin: Int?,
    val latestNadirBpm: Double?,
    val validNightCount: Int,
    val totalNightCount: Int,
    val isSummaryAnchor: Boolean,
) {
    companion object {
        const val MIN_REL_HOURS: Double = -3.0
        const val MAX_REL_HOURS: Double = 8.0
        const val BIN_COUNT: Int = 45
    }

    val minBpm: Float
        get() {
            var lo = Float.POSITIVE_INFINITY
            for (c in historicalCurves) for (v in c) if (v.isFinite() && v < lo) lo = v
            for (v in latestCurve) if (v.isFinite() && v < lo) lo = v
            if (!lo.isFinite()) return 45f
            return max(35f, floor((lo - 4f) / 5f) * 5f)
        }

    val maxBpm: Float
        get() {
            var hi = Float.NEGATIVE_INFINITY
            for (c in historicalCurves) for (v in c) if (v.isFinite() && v > hi) hi = v
            for (v in latestCurve) if (v.isFinite() && v > hi) hi = v
            if (!hi.isFinite()) return 85f
            return min(140f, ceil((hi + 4f) / 5f) * 5f)
        }
}

// ============================================================================
// Pure Telemetry Domain Models & Formatters (Timeline 36h, R-R, Today Vitals)
// ============================================================================

const val SPACETIME_VITAL_MISSING: String = "—"
const val SPACETIME_DUE_UNDO_WINDOW_MS: Long = 5_000L
const val TODAY_V2_CALIBRATION_MIN_NIGHTS: Int = 4
const val TODAY_V2_DIAL_DIVISIONS: Int = 96
const val TODAY_V2_DIAL_MAJOR_HOURS: Int = 24

const val TIMELINE_CUTOFF_STEP_SEC: Long = 300L

enum class SpacetimeScale(val label: String) {
    D90("90d"),
    D21("21d"),
    H36("36h"),
    H1("1h"),
}

enum class PhaseAudioMode(val label: String, val soundEnabled: Boolean, val hapticsEnabled: Boolean) {
    HapticAndPiezo("Haptic + Piezo", soundEnabled = true, hapticsEnabled = true),
    HapticOnly("Haptic Only", soundEnabled = false, hapticsEnabled = true),
    VisualOnly("Visual", soundEnabled = false, hapticsEnabled = false),
    ;

    fun next(): PhaseAudioMode = entries[(ordinal + 1) % entries.size]
}

@Immutable
data class SpacetimeSleepSegment(
    val startFraction: Float,
    val endFraction: Float,
    val stage: MicroSleepStage,
)

@Immutable
data class SpacetimePkTrajectory(
    val id: String,
    val shortName: String,
    val peakLabel: String?,
    val color: Color,
    val normalizedSamples: FloatArray,
    val rawAmounts: DoubleArray,
    val unit: String = "mg",
    val isPrimary: Boolean = false,
) {
    fun sampleNormalized(fraction: Float): Float {
        if (normalizedSamples.isEmpty()) return 0f
        val f = fraction.coerceIn(0f, 1f) * (normalizedSamples.size - 1)
        val lo = floor(f).toInt().coerceIn(0, normalizedSamples.lastIndex)
        val hi = min(lo + 1, normalizedSamples.lastIndex)
        val t = f - lo
        val a = normalizedSamples[lo]
        val b = normalizedSamples[hi]
        return if (a.isFinite() && b.isFinite()) (a + (b - a) * t).coerceIn(0f, 1f) else 0f
    }

    fun sampleRaw(fraction: Float): Double {
        if (rawAmounts.isEmpty()) return 0.0
        val f = fraction.coerceIn(0f, 1f) * (rawAmounts.size - 1)
        val lo = floor(f).toInt().coerceIn(0, rawAmounts.lastIndex)
        val hi = min(lo + 1, rawAmounts.lastIndex)
        val t = (f - lo).toDouble()
        val a = rawAmounts[lo]
        val b = rawAmounts[hi]
        return if (a.isFinite() && b.isFinite()) max(0.0, a + (b - a) * t) else 0.0
    }
}

enum class SpacetimeEventKind {
    Meal,
    Dose,
    Workout,
}

@Immutable
data class SpacetimeSeamEvent(
    val id: String,
    val timeLabel: String,
    val title: String,
    val detail: String,
    val xFraction: Float,
    val color: Color,
    val kind: SpacetimeEventKind,
)

/** Original bucket starts, independent of the stride used to draw the heart-rate lane. */
@Immutable
data class TimelineHeartBuckets(
    val samples: List<Pair<Long, Double>>,
    val grainSec: Long,
    val cutoffSec: Long,
    val historical: Boolean,
) {
    fun at(cursorSec: Long?): Double? {
        val time = cursorSec ?: cutoffSec
        if (time > cutoffSec || (historical && time == cutoffSec)) return null
        val index = samples.binarySearchBy(time) { it.first }
        val bucket = samples.getOrNull(if (index >= 0) index else -index - 2) ?: return null
        return bucket.second.takeIf { time - bucket.first < grainSec }
    }
}

@Immutable
data class SpacetimeSeamModel(
    val windowStartEpochSec: Long,
    val windowDurationSec: Long = 28L * 3_600L,
    val zone: ZoneId = ZoneOffset.UTC,
    val axisTicks: List<Pair<Float, String>>,
    val nowFraction: Float,
    val nowClockLabel: String,
    val defaultBedtimeFraction: Float,
    val sleepSegments: List<SpacetimeSleepSegment>,
    val wakeClockLabel: String? = null,
    val wakeFraction: Float? = null,
    val hrSamples: List<Pair<Float, Float>>,
    val nadirFraction: Float? = null,
    val nadirBpm: Int? = null,
    val nadirClockLabel: String? = null,
    val pkTrajectories: List<SpacetimePkTrajectory>,
    val events: List<SpacetimeSeamEvent>,
    val heartBuckets: TimelineHeartBuckets? = null,
) {
    val hasTelemetry: Boolean
        get() = sleepSegments.isNotEmpty() || hrSamples.isNotEmpty() || pkTrajectories.isNotEmpty() || events.isNotEmpty()
}

@Immutable
data class BedtimeGuillotineSlice(
    val bedtimeFraction: Float,
    val clockLabel: String,
    val compoundShortName: String?,
    val amount: Double?,
    val unit: String,
    val yNormalized: Float,
)

object GooseBedtimeSliceEvaluator {
    fun evaluate(
        model: SpacetimeSeamModel,
        bedtimeFraction: Float,
    ): BedtimeGuillotineSlice {
        val minFrac = if (model.nowFraction in 0.05f..0.90f) max(model.nowFraction + 0.04f, 0.52f) else 0.60f
        val clamped = bedtimeFraction.coerceIn(minFrac, 0.96f)
        val epochSec = model.windowStartEpochSec + (clamped.toDouble() * model.windowDurationSec.toDouble()).roundToLong()
        val clock = formatSpacetimeClockHm(epochSec, model.zone)
        val chosen = model.pkTrajectories.firstOrNull { it.isPrimary }
            ?: model.pkTrajectories.firstOrNull { it.id.contains("caffeine", ignoreCase = true) }
            ?: model.pkTrajectories.maxByOrNull { it.sampleRaw(clamped) }
        if (chosen == null) {
            return BedtimeGuillotineSlice(
                bedtimeFraction = clamped,
                clockLabel = clock,
                compoundShortName = null,
                amount = null,
                unit = "mg",
                yNormalized = 0f,
            )
        }
        return BedtimeGuillotineSlice(
            bedtimeFraction = clamped,
            clockLabel = clock,
            compoundShortName = chosen.shortName,
            amount = chosen.sampleRaw(clamped),
            unit = chosen.unit,
            yNormalized = chosen.sampleNormalized(clamped),
        )
    }
}

@Immutable
data class Timeline36hEvidence(
    val label: String,
    val source: String,
    val value: String,
    val coverage: String,
)

fun splitHrRunsAtGaps(
    samples: List<Pair<Float, Float>>,
    gapFraction: Float,
): List<List<Pair<Float, Float>>> {
    val valid = samples.filter { it.first.isFinite() && it.second.isFinite() }.sortedBy { it.first }
    if (valid.isEmpty()) return emptyList()
    val runs = ArrayList<List<Pair<Float, Float>>>()
    var current = ArrayList<Pair<Float, Float>>()
    for (sample in valid) {
        val previous = current.lastOrNull()
        if (previous != null && sample.first - previous.first > gapFraction) {
            runs += current
            current = ArrayList()
        }
        current += sample
    }
    runs += current
    return runs
}

fun snapTimelineCutoffEpochSec(epochSec: Long): Long =
    ((epochSec + TIMELINE_CUTOFF_STEP_SEC / 2) / TIMELINE_CUTOFF_STEP_SEC) * TIMELINE_CUTOFF_STEP_SEC

fun SpacetimeSeamModel.defaultCutoffEpochSec(): Long {
    val raw = windowStartEpochSec + (defaultBedtimeFraction.toDouble() * windowDurationSec.toDouble()).roundToLong()
    return ((raw + 30L) / 60L) * 60L
}

fun SpacetimeSeamModel.fractionOf(epochSec: Long): Float =
    ((epochSec - windowStartEpochSec).toDouble() / windowDurationSec.coerceAtLeast(1L).toDouble()).toFloat()

internal fun clampSnappedCutoffEpochSec(model: SpacetimeSeamModel, epochSec: Long): Long {
    val snapped = snapTimelineCutoffEpochSec(epochSec)
    val clamped = GooseBedtimeSliceEvaluator.evaluate(model, model.fractionOf(snapped)).bedtimeFraction
    val next = model.windowStartEpochSec + (clamped.toDouble() * model.windowDurationSec.toDouble()).roundToLong()
    return if (abs(next - snapped) <= 1L) snapped else next
}

fun formatSpacetimeClockHm(epochSec: Long, zone: ZoneId = ZoneOffset.UTC): String =
    com.noop.biohack.format.GooseFormatter.time(epochSec, zone)

fun formatSpacetimeClockHms(epochSec: Long, zone: ZoneId = ZoneOffset.UTC): String {
    val zdt = Instant.ofEpochSecond(epochSec).atZone(zone)
    return String.format(Locale.US, "%02d:%02d:%02d", zdt.hour, zdt.minute, zdt.second)
}

enum class RrPlaybackOutput(
    val storageKey: String,
    val label: String,
    val soundEnabled: Boolean,
    val hapticsEnabled: Boolean,
) {
    Haptic("haptic", "Haptic", soundEnabled = false, hapticsEnabled = true),
    HapticAndPiezo("haptic_piezo", "Haptic + Piezo", soundEnabled = true, hapticsEnabled = true),
    Silent("visual", "Visual only", soundEnabled = false, hapticsEnabled = false),
    ;

    fun next(): RrPlaybackOutput = entries[(ordinal + 1) % entries.size]

    fun toPhaseAudioMode(): PhaseAudioMode = when (this) {
        Haptic -> PhaseAudioMode.HapticOnly
        HapticAndPiezo -> PhaseAudioMode.HapticAndPiezo
        Silent -> PhaseAudioMode.VisualOnly
    }

    companion object {
        fun fromPhaseAudioMode(mode: PhaseAudioMode): RrPlaybackOutput = when (mode) {
            PhaseAudioMode.HapticOnly -> Haptic
            PhaseAudioMode.HapticAndPiezo -> HapticAndPiezo
            PhaseAudioMode.VisualOnly -> Silent
        }

        fun fromStorageKey(raw: String?): RrPlaybackOutput? = when (raw?.trim()?.lowercase()) {
            "haptic", "hapticonly", "haptic_only" -> Haptic
            "haptic_piezo", "hapticandpiezo", "haptic_and_piezo" -> HapticAndPiezo
            "visual", "visualonly", "visual_only", "silent", "quiet" -> Silent
            else -> null
        }
    }
}

@Immutable
data class RrIntervalsProvenance(
    val sourceLabel: String,
    val scoredDays: Int? = null,
    val truncated: Boolean = false,
    val hitMaxRowsCap: Boolean = false,
)

@Immutable
data class RrIntervalsModel(
    val trace: MicroNightTrace,
    val provenance: RrIntervalsProvenance,
)

@Immutable
data class RrPaginatedRead(
    val rows: List<Pair<Long, Double>>,
    val fromEpochSec: Long,
    val toEpochSec: Long,
    val truncated: Boolean = false,
    val hitMaxRowsCap: Boolean = false,
)

fun buildRrIntervalsModel(
    result: RrPaginatedRead,
    title: String,
    sourceLabel: String,
    scoredDays: Int? = null,
    rawHr: List<Pair<Long, Double>> = emptyList(),
    epochs: List<MicroSleepEpoch> = emptyList(),
): RrIntervalsModel {
    val durationSec = (result.toEpochSec - result.fromEpochSec).coerceAtLeast(1L).toDouble()
    val trace = GooseSpacetimeMicroEngine.buildFromRaw(
        title = title,
        subtitle = sourceLabel,
        windowStartSec = result.fromEpochSec,
        windowDurationSec = durationSec,
        rawRr = result.rows.map { it.first.toDouble() to it.second },
        rawHr = rawHr,
        epochs = epochs,
        isDemo = false,
    )
    return RrIntervalsModel(
        trace = trace,
        provenance = RrIntervalsProvenance(
            sourceLabel = sourceLabel,
            scoredDays = scoredDays,
            truncated = result.truncated,
            hitMaxRowsCap = result.hitMaxRowsCap,
        ),
    )
}

data class RrPlaybackBeat(
    val beatIndex: Int,
    val offsetSec: Double,
    val waitMs: Long,
    val afterGap: Boolean,
)

object RrPlayback {
    const val MIN_WAIT_MS: Long = 250L
    const val MAX_WAIT_MS: Long = 2_500L
    const val GAP_PAUSE_MS: Long = 1_200L
    const val PULSE_LIT_MS: Long = 90L

    fun waitBeforeMs(previous: MicroRrBeat?, beat: MicroRrBeat): Long = when {
        previous == null -> 0L
        isAfterGap(previous, beat) -> GAP_PAUSE_MS
        else -> beat.rrMs.roundToLong().coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
    }

    fun isAfterGap(previous: MicroRrBeat, beat: MicroRrBeat): Boolean =
        beat.offsetSec - previous.offsetSec > GooseSpacetimeMicroEngine.GAP_THRESHOLD_SEC

    fun schedule(beats: List<MicroRrBeat>, startOffsetSec: Double, maxBeats: Int = Int.MAX_VALUE): List<RrPlaybackBeat> {
        val start = RrTrace.firstBeatIndexAtOrAfter(beats, startOffsetSec)
        if (start < 0 || maxBeats <= 0) return emptyList()
        val end = min(beats.size.toLong(), start.toLong() + maxBeats.toLong()).toInt()
        return (start until end).map { i ->
            val previous = if (i == start) null else beats[i - 1]
            RrPlaybackBeat(
                beatIndex = i,
                offsetSec = beats[i].offsetSec,
                waitMs = waitBeforeMs(previous, beats[i]),
                afterGap = previous != null && isAfterGap(previous, beats[i]),
            )
        }
    }
}

internal fun rrStageWord(stage: MicroSleepStage): String = when (stage) {
    MicroSleepStage.Deep -> GooseGlossary.STAGE_DEEP
    MicroSleepStage.Rem -> GooseGlossary.STAGE_REM
    MicroSleepStage.Light -> GooseGlossary.STAGE_LIGHT
    MicroSleepStage.Awake -> GooseGlossary.STAGE_AWAKE
    MicroSleepStage.Unknown -> "Unscored"
}

internal fun rrBeatCountText(count: Int): String =
    String.format(Locale.US, "%,d %s", count, if (count == 1) "beat" else "beats")

internal fun rrProvenanceLine(provenance: RrIntervalsProvenance, beatCount: Int, gapCount: Int): String = listOfNotNull(
    provenance.sourceLabel.takeIf { it.isNotBlank() },
    rrBeatCountText(beatCount),
    when (gapCount) {
        0 -> "no gaps over 2.5 s"
        1 -> "1 gap over 2.5 s"
        else -> "$gapCount gaps over 2.5 s"
    },
    provenance.scoredDays?.let { days -> if (days == 1) "1 scored day" else String.format(Locale.US, "%,d scored days", days) },
).joinToString(" · ")

internal fun rrTruncationNotice(provenance: RrIntervalsProvenance, beatCount: Int, lastBeatClock: String?): String? {
    if (!provenance.truncated) return null
    val loaded = rrBeatCountText(beatCount)
    val upTo = lastBeatClock?.let { " to $it" }.orEmpty()
    val cause = if (provenance.hitMaxRowsCap) "The read reached its row limit" else "The read stopped early"
    return "Partial hour · $loaded loaded$upTo. $cause; later beats are not shown."
}

internal fun rrYDomain(runs: List<RrTraceSegment>): ClosedFloatingPointRange<Float> {
    var lo = Float.POSITIVE_INFINITY
    var hi = Float.NEGATIVE_INFINITY
    for (run in runs) {
        for (v in run.minMs) if (v < lo) lo = v
        for (v in run.maxMs) if (v > hi) hi = v
    }
    if (!lo.isFinite() || !hi.isFinite()) return 600f..1_200f
    val mid = (lo + hi) / 2f
    val half = max((hi - lo) / 2f + 25f, 100f)
    val low = floor((mid - half) / 50f) * 50f
    val high = ceil((mid + half) / 50f) * 50f
    return low.coerceAtLeast(0f)..high
}

const val TODAY_HERO_WELL_V2_TAG: String = "today_hero_well_v2"
const val TODAY_VITAL_GRID_V2_TAG: String = "today_vital_bento_grid_v2"

const val FOOD_TARGET_IMPACT_V2_TAG: String = "food_target_impact_v2"
