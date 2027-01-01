package com.noop.analytics.spacetime

import com.noop.biohack.demoCaffeineClearanceMg
import com.noop.biohack.pk.GooseSeriesStats
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

// The one-hour R-R engine (Beat Loom Δln(RR), signal gaps > 2.5 s, Contact Print, Phase Engine schedule), its
// column resampler and the full-trace facts the R-R page prints. The Kotlin twin of Swift's `GooseSpacetimeMicroEngine`
// and `GooseSpacetimeMicroEngine.envelope`/`summary`. It sat in `ui/designsystem/GooseCoreTelemetryEngines.kt` until
// Gate 1 R3 P0-1: a log-ratio, a bucket mean and a share of beats are engine maths, not a design system's.

enum class MicroSleepStage(val label: String) {
    Deep("DEEP SLEEP"),
    Rem("REM SLEEP"),
    Light("LIGHT SLEEP"),
    Awake("AWAKE"),
    Unknown("UNSTAGED"),
}

data class MicroRrBeat(
    val offsetSec: Double,
    val rrMs: Double,
    val deltaLogRr: Double,
)

data class MicroSignalGap(
    val startOffsetSec: Double,
    val endOffsetSec: Double,
) {
    fun contains(offsetSec: Double): Boolean = offsetSec in startOffsetSec..endOffsetSec
}

data class MicroSleepEpoch(
    val offsetSec: Double,
    val durationSec: Double,
    val stage: MicroSleepStage,
)

data class MicroClearanceSeries(
    val label: String,
    val unit: String,
    val samples: List<Double>,
    val isAlcohol: Boolean = false,
) {
    fun valueAt(offsetSec: Double, windowDurationSec: Double): Double? {
        if (samples.isEmpty() || windowDurationSec <= 0.0) return null
        val frac = (offsetSec / windowDurationSec).coerceIn(0.0, 1.0)
        val fIdx = frac * (samples.size - 1)
        val lo = floor(fIdx).toInt().coerceIn(0, samples.lastIndex)
        val hi = min(lo + 1, samples.lastIndex)
        val t = fIdx - lo
        val v = samples[lo] + (samples[hi] - samples[lo]) * t
        return v.takeIf { it.isFinite() }
    }
}

data class MicroNightTrace(
    val title: String,
    val subtitle: String,
    val windowStartSec: Long,
    val windowDurationSec: Double = 3600.0,
    val beats: List<MicroRrBeat>,
    val gaps: List<MicroSignalGap>,
    val epochs: List<MicroSleepEpoch>,
    val hrPerMin: List<Double?>,
    val clearance: MicroClearanceSeries?,
    val summaryRmssdMs: Double?,
    val isDemo: Boolean,
)

data class MicroContactPrint(
    val epochSec: Long,
    val offsetSec: Double,
    val stage: MicroSleepStage,
    val primaryHrBpm: Double?,
    val compareHrBpm: Double?,
    val primaryRmssdMs: Double?,
    val compareRmssdMs: Double?,
    val primaryLoad: Double?,
    val primaryLoadLabel: String?,
    val primaryLoadUnit: String?,
    val compareLoad: Double?,
    val compareLoadLabel: String?,
    val compareLoadUnit: String?,
    val isNoSignalGap: Boolean,
)

data class PhaseEngineBeatEvent(
    val delaySec: Double,
    val isPrimary: Boolean,
    val rrMs: Double,
)

object GooseSpacetimeMicroEngine {
    const val GAP_THRESHOLD_SEC: Double = 2.5
    const val DEFAULT_WINDOW_SEC: Double = 3600.0

    fun buildFromRaw(
        title: String,
        subtitle: String,
        windowStartSec: Long,
        windowDurationSec: Double = DEFAULT_WINDOW_SEC,
        rawRr: List<Pair<Double, Double>>,
        rawHr: List<Pair<Long, Double>> = emptyList(),
        epochs: List<MicroSleepEpoch> = emptyList(),
        clearance: MicroClearanceSeries? = null,
        isDemo: Boolean = false,
    ): MicroNightTrace {
        val sorted = rawRr
            .filter { (_, rr) -> rr.isFinite() && rr in 250.0..2500.0 }
            .sortedBy { it.first }

        val beats = ArrayList<MicroRrBeat>(sorted.size)
        val gaps = mutableListOf<MicroSignalGap>()
        val successiveDiffs = ArrayList<Double>()
        var prevOffset: Double? = null
        var prevRr: Double? = null

        for ((epochSec, rrMs) in sorted) {
            val offset = epochSec - windowStartSec.toDouble()
            if (offset < 0.0 || offset > windowDurationSec) continue
            var dLog = 0.0
            val pOff = prevOffset
            val pRr = prevRr
            if (pOff != null && pRr != null) {
                val dt = offset - pOff
                if (dt > GAP_THRESHOLD_SEC) {
                    gaps.add(MicroSignalGap(pOff, offset))
                } else {
                    dLog = ln(rrMs / pRr).coerceIn(-0.25, 0.25)
                    val diff = rrMs - pRr
                    successiveDiffs.add(diff)
                }
            }
            beats.add(MicroRrBeat(offsetSec = offset, rrMs = rrMs, deltaLogRr = dLog))
            prevOffset = offset
            prevRr = rrMs
        }

        val rmssd = if (successiveDiffs.size >= 2) GooseSeriesStats.rootMeanSquare(successiveDiffs) else null
        val bins = max((windowDurationSec / 60.0).roundToInt(), 1)
        val hrSums = DoubleArray(bins)
        val hrCounts = IntArray(bins)

        for ((epochSec, bpm) in rawHr) {
            if (!bpm.isFinite() || bpm !in 25.0..240.0) continue
            val off = (epochSec - windowStartSec).toDouble()
            if (off < 0.0 || off >= windowDurationSec) continue
            val idx = (off / 60.0).toInt().coerceIn(0, bins - 1)
            hrSums[idx] += bpm
            hrCounts[idx] += 1
        }
        if (hrCounts.all { it == 0 }) {
            for (b in beats) {
                val idx = (b.offsetSec / 60.0).toInt().coerceIn(0, bins - 1)
                hrSums[idx] += 60_000.0 / b.rrMs
                hrCounts[idx] += 1
            }
        }
        val hrPerMin = List(bins) { i -> if (hrCounts[i] > 0) hrSums[i] / hrCounts[i] else null }

        return MicroNightTrace(
            title = title,
            subtitle = subtitle,
            windowStartSec = windowStartSec,
            windowDurationSec = windowDurationSec,
            beats = beats,
            gaps = gaps,
            epochs = epochs,
            hrPerMin = hrPerMin,
            clearance = clearance,
            summaryRmssdMs = rmssd,
            isDemo = isDemo,
        )
    }

    fun contactPrint(
        primary: MicroNightTrace,
        compare: MicroNightTrace?,
        offsetSec: Double,
    ): MicroContactPrint {
        val clamped = offsetSec.coerceIn(0.0, primary.windowDurationSec)
        val inGap = primary.gaps.any { it.contains(clamped) }
        val stage = primary.epochs.firstOrNull { clamped >= it.offsetSec && clamped < it.offsetSec + it.durationSec }?.stage
            ?: MicroSleepStage.Unknown
        val pHr = if (inGap) null else localHr(primary, clamped)
        val cHr = compare?.let { localHr(it, clamped) }
        val pRmssd = if (inGap) null else localRmssd(primary.beats, clamped, 45.0)
        val cRmssd = compare?.let { localRmssd(it.beats, clamped, 45.0) }
        val pLoad = primary.clearance?.valueAt(clamped, primary.windowDurationSec)
        val cLoad = compare?.clearance?.valueAt(clamped, compare.windowDurationSec)

        return MicroContactPrint(
            epochSec = primary.windowStartSec + clamped.roundToLong(),
            offsetSec = clamped,
            stage = stage,
            primaryHrBpm = pHr,
            compareHrBpm = cHr,
            primaryRmssdMs = pRmssd,
            compareRmssdMs = cRmssd,
            primaryLoad = pLoad,
            primaryLoadLabel = primary.clearance?.label,
            primaryLoadUnit = primary.clearance?.unit,
            compareLoad = cLoad,
            compareLoadLabel = compare?.clearance?.label,
            compareLoadUnit = compare?.clearance?.unit,
            isNoSignalGap = inGap,
        )
    }

    fun phaseEngineSchedule(
        primary: MicroNightTrace,
        compare: MicroNightTrace?,
        startOffsetSec: Double,
        durationSec: Double = 8.0,
    ): List<PhaseEngineBeatEvent> {
        val events = mutableListOf<PhaseEngineBeatEvent>()
        fun append(trace: MicroNightTrace, isPrimary: Boolean) {
            val slice = trace.beats.filter { it.offsetSec in startOffsetSec..(startOffsetSec + durationSec) }
            val base = slice.firstOrNull()?.offsetSec ?: return
            for (b in slice) {
                val d = b.offsetSec - base
                if (d in 0.0..durationSec) events.add(PhaseEngineBeatEvent(d, isPrimary, b.rrMs))
            }
        }
        append(primary, true)
        if (compare != null) append(compare, false)
        return events.sortedWith(compareBy<PhaseEngineBeatEvent> { it.delaySec }.thenByDescending { it.isPrimary })
    }

    fun buildDemoPair(windowStartSec: Long, hourOffset: Int = 0): Pair<MicroNightTrace, MicroNightTrace> {
        val dur = DEFAULT_WINDOW_SEC
        val rawPrimary = mutableListOf<Pair<Double, Double>>()
        val hourPhase = hourOffset * 1.15
        val hourRrShiftMs = if (hourOffset == 0) 0.0 else ((Math.floorMod(hourOffset + 2, 5) - 2) * 52.0 + sin(hourOffset * 0.85) * 38.0)
        val rsaScale = if (hourOffset == 0) 1.0 else (0.78 + 0.36 * abs(cos(hourOffset * 0.72)))
        val gapStart = if (hourOffset == 0) 2760.0 else (900.0 + Math.floorMod(abs(hourOffset) * 530, 1950))
        val gapEnd = gapStart + if (hourOffset == 0) 90.0 else (60.0 + Math.floorMod(abs(hourOffset) * 19, 45))
        var t = 0.0
        while (t < dur) {
            if (t in gapStart..gapEnd) {
                t = gapEnd + 1.0
                continue
            }
            val frac = t / dur
            val baseRr = (if (frac < 0.58) 1175.0 else 1085.0) + hourRrShiftMs
            val rsa = (sin(t * 2.0 * Math.PI * 0.23 + hourPhase) * 58.0 + cos(t * 2.0 * Math.PI * 0.09 + hourPhase * 0.5) * 24.0) * rsaScale
            val rr = (baseRr + rsa).coerceIn(720.0, 1450.0)
            rawPrimary.add((windowStartSec.toDouble() + t) to rr)
            t += rr / 1000.0
        }

        val rawCompare = mutableListOf<Pair<Double, Double>>()
        var tc = 0.0
        val compareShiftMs = if (hourOffset == 0) 0.0 else sin(hourOffset * 0.65) * 34.0
        while (tc < dur) {
            val spike = exp(-((tc - 2280.0) / 85.0).pow(2.0))
            val baseRr = 955.0 + compareShiftMs - spike * 185.0
            val rsa = sin(tc * 2.0 * Math.PI * 0.27 + hourPhase * 0.6) * (19.0 + spike * 62.0) +
                sin(tc * 2.0 * Math.PI * 0.61) * (spike * 35.0)
            val rr = (baseRr + rsa).coerceIn(640.0, 1250.0)
            rawCompare.add((windowStartSec.toDouble() + tc) to rr)
            tc += rr / 1000.0
        }

        val stageRotation = Math.floorMod(hourOffset, 4)
        val primaryEpochs = List(120) { i ->
            val stage = when (stageRotation) {
                0 -> when {
                    i < 68 -> MicroSleepStage.Deep
                    i < 74 -> MicroSleepStage.Light
                    i < 104 -> MicroSleepStage.Rem
                    i < 108 -> MicroSleepStage.Light
                    else -> MicroSleepStage.Rem
                }
                1 -> when {
                    i < 36 -> MicroSleepStage.Light
                    i < 78 -> MicroSleepStage.Deep
                    i < 96 -> MicroSleepStage.Rem
                    else -> MicroSleepStage.Light
                }
                2 -> when {
                    i < 52 -> MicroSleepStage.Rem
                    i < 70 -> MicroSleepStage.Light
                    i < 102 -> MicroSleepStage.Deep
                    else -> MicroSleepStage.Light
                }
                else -> when {
                    i < 45 -> MicroSleepStage.Deep
                    i < 60 -> MicroSleepStage.Light
                    i < 110 -> MicroSleepStage.Rem
                    else -> MicroSleepStage.Awake
                }
            }
            MicroSleepEpoch(i * 30.0, 30.0, stage)
        }
        val compareEpochs = List(120) { i ->
            val stage = when {
                i in 74..79 || i in 99..102 -> MicroSleepStage.Awake
                i < 42 -> MicroSleepStage.Light
                i < 64 -> MicroSleepStage.Deep
                else -> MicroSleepStage.Light
            }
            MicroSleepEpoch(i * 30.0, 30.0, stage)
        }

        // The demo strip is the engine's own curve for one synthetic 100 mg caffeine dose six hours before the
        // window, not a hand-rolled power of 0.5 (Gate 1 P0-1, Zero-Fiction law: a fabricated decay tick is fiction
        // even in a demo).
        val primaryClearance = MicroClearanceSeries(
            label = "CAF",
            unit = "mg",
            samples = demoCaffeineClearanceMg(windowStartSec).toList(),
            isAlcohol = false,
        )
        val compareClearance = MicroClearanceSeries(
            label = "ALC",
            unit = "%",
            samples = List(61) { m -> max(0.026 - m * 0.00024, 0.008) },
            isAlcohol = true,
        )

        val primary = buildFromRaw(
            title = "Tonight",
            subtitle = "Deep → REM · Demo",
            windowStartSec = windowStartSec,
            rawRr = rawPrimary,
            epochs = primaryEpochs,
            clearance = primaryClearance,
            isDemo = true,
        )
        val compare = buildFromRaw(
            title = "Nov 14",
            subtitle = "Carbon: Nov 14 (2 drinks)",
            windowStartSec = windowStartSec,
            rawRr = rawCompare,
            epochs = compareEpochs,
            clearance = compareClearance,
            isDemo = true,
        )
        return primary to compare
    }

    private fun localHr(trace: MicroNightTrace, offsetSec: Double): Double? {
        if (trace.hrPerMin.isEmpty()) return null
        val idx = (offsetSec / 60.0).toInt().coerceIn(0, trace.hrPerMin.lastIndex)
        return trace.hrPerMin[idx]?.takeIf { it.isFinite() }
    }

    private fun localRmssd(beats: List<MicroRrBeat>, offsetSec: Double, halfWindowSec: Double): Double? {
        val lo = offsetSec - halfWindowSec
        val hi = offsetSec + halfWindowSec
        var prev: MicroRrBeat? = null
        val diffs = ArrayList<Double>()
        for (b in beats) {
            if (b.offsetSec < lo || b.offsetSec > hi) continue
            val p = prev
            if (p != null && (b.offsetSec - p.offsetSec) <= GAP_THRESHOLD_SEC) {
                diffs.add(b.rrMs - p.rrMs)
            }
            prev = b
        }
        return if (diffs.size >= 2) GooseSeriesStats.rootMeanSquare(diffs) else null
    }
}

class RrTraceSegment(
    val firstBeatIndex: Int,
    val lastBeatIndex: Int,
    val xFractions: FloatArray,
    val meanMs: FloatArray,
    val minMs: FloatArray,
    val maxMs: FloatArray,
) {
    val pointCount: Int get() = xFractions.size
}

object RrTrace {
    const val DEFAULT_COLUMNS: Int = 360

    fun segments(
        beats: List<MicroRrBeat>,
        windowDurationSec: Double,
        columns: Int = DEFAULT_COLUMNS,
    ): List<RrTraceSegment> {
        if (beats.isEmpty()) return emptyList()
        val duration = windowDurationSec.coerceAtLeast(1.0)
        val cols = columns.coerceAtLeast(1)
        val out = ArrayList<RrTraceSegment>()
        var runStart = 0
        for (i in 1..beats.size) {
            val breaksHere = i == beats.size ||
                beats[i].offsetSec - beats[i - 1].offsetSec > GooseSpacetimeMicroEngine.GAP_THRESHOLD_SEC
            if (breaksHere) {
                out.add(thin(beats, runStart, i - 1, duration, cols))
                runStart = i
            }
        }
        return out
    }

    private fun thin(beats: List<MicroRrBeat>, from: Int, to: Int, duration: Double, cols: Int): RrTraceSegment {
        val xs = ArrayList<Float>()
        val means = ArrayList<Float>()
        val lows = ArrayList<Float>()
        val highs = ArrayList<Float>()
        var column = -1
        var sum = 0.0
        var sumOffset = 0.0
        var count = 0
        var lo = 0.0
        var hi = 0.0
        fun flush() {
            if (count == 0) return
            xs.add(((sumOffset / count) / duration).toFloat().coerceIn(0f, 1f))
            means.add((sum / count).toFloat())
            lows.add(lo.toFloat())
            highs.add(hi.toFloat())
        }
        for (i in from..to) {
            val beat = beats[i]
            val c = ((beat.offsetSec / duration) * cols).toInt().coerceIn(0, cols - 1)
            if (c != column) {
                flush()
                column = c
                sum = 0.0
                sumOffset = 0.0
                count = 0
                lo = beat.rrMs
                hi = beat.rrMs
            }
            sum += beat.rrMs
            sumOffset += beat.offsetSec
            count += 1
            if (beat.rrMs < lo) lo = beat.rrMs
            if (beat.rrMs > hi) hi = beat.rrMs
        }
        flush()
        return RrTraceSegment(from, to, xs.toFloatArray(), means.toFloatArray(), lows.toFloatArray(), highs.toFloatArray())
    }

    fun unmeasuredRanges(trace: MicroNightTrace): List<MicroSignalGap> {
        val duration = trace.windowDurationSec
        val first = trace.beats.firstOrNull() ?: return listOf(MicroSignalGap(0.0, duration))
        val last = trace.beats.last()
        val threshold = GooseSpacetimeMicroEngine.GAP_THRESHOLD_SEC
        return buildList {
            if (first.offsetSec > threshold) add(MicroSignalGap(0.0, first.offsetSec))
            addAll(trace.gaps)
            if (duration - last.offsetSec > threshold) add(MicroSignalGap(last.offsetSec, duration))
        }
    }

    fun nearestBeatIndex(beats: List<MicroRrBeat>, offsetSec: Double): Int {
        if (beats.isEmpty()) return -1
        var lo = 0
        var hi = beats.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (beats[mid].offsetSec < offsetSec) lo = mid + 1 else hi = mid
        }
        if (lo > 0 && offsetSec - beats[lo - 1].offsetSec <= beats[lo].offsetSec - offsetSec) return lo - 1
        return lo
    }

    fun firstBeatIndexAtOrAfter(beats: List<MicroRrBeat>, offsetSec: Double): Int {
        var lo = 0
        var hi = beats.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (beats[mid].offsetSec < offsetSec) lo = mid + 1 else hi = mid
        }
        return if (lo < beats.size) lo else -1
    }
}

data class RrAutonomicFacts(
    val meanRrText: String,
    val hasRmssdComparison: Boolean,
    val rmssdVsPriorText: String,
    val hrRangeText: String,
    val deepRemBeatsText: String,
    val gapsOverThresholdText: String,
    val coverageText: String,
    val rawBeatCount: Int,
    val gapCount: Int,
    val totalGapSec: Double,
    val coveragePct: Double,
)

fun formatRrGapMmSs(totalSec: Double): String {
    val sec = totalSec.roundToInt().coerceAtLeast(0)
    return "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
}

private fun formatGapDurationText(totalSec: Double): String {
    val sec = totalSec.roundToInt().coerceAtLeast(0)
    val m = sec / 60
    val s = sec % 60
    return when {
        m > 0 && s > 0 -> "${m}m ${s}s"
        m > 0 -> "${m}m"
        else -> "${s}s"
    }
}

fun computeRrAutonomicFacts(
    primary: MicroNightTrace,
    compare: MicroNightTrace? = null,
    rmssdSourceIsStrap: Boolean = true,
): RrAutonomicFacts {
    val beats = primary.beats
    // No beats is no mean: a dash, never a fabricated 0 ms.
    val meanRrText = GooseSeriesStats.mean(beats.map { it.rrMs })
        ?.let { String.format(Locale.US, "%,d ms", it.roundToInt()) } ?: "—"

    val pRmssd = primary.summaryRmssdMs?.takeIf { rmssdSourceIsStrap && it.isFinite() }?.roundToInt()
    val cRmssd = compare?.summaryRmssdMs?.takeIf { rmssdSourceIsStrap && it.isFinite() }?.roundToInt()
    val hasRmssdComparison = pRmssd != null && cRmssd != null
    val rmssdVsPriorText = when {
        hasRmssdComparison -> "$pRmssd / $cRmssd ms"
        pRmssd != null -> "$pRmssd ms"
        else -> "—"
    }

    // Derive HR range from the exact same beat array used for the hero instantaneous BPM readout so the
    // displayed hero BPM is mathematically guaranteed never to fall outside the displayed HR range.
    val beatBpms = beats.mapNotNull { rrInstantBpmFromMs(it.rrMs) }
    val hrRangeText = if (beatBpms.isNotEmpty()) {
        val lo = beatBpms.min()
        val hi = beatBpms.max()
        if (lo == hi) "$lo bpm" else "$lo – $hi bpm"
    } else {
        val finiteHr = primary.hrPerMin.filterNotNull().filter { it.isFinite() }
        if (finiteHr.isNotEmpty()) {
            val lo = finiteHr.min().roundToInt()
            val hi = finiteHr.max().roundToInt()
            if (lo == hi) "$lo bpm" else "$lo – $hi bpm"
        } else {
            "—"
        }
    }

    val deepRemBeatsText = if (beats.isEmpty() || primary.epochs.isEmpty()) {
        "—"
    } else {
        var deepBeats = 0
        var remBeats = 0
        var epIdx = 0
        val sortedEpochs = primary.epochs.sortedBy { it.offsetSec }
        for (beat in beats) {
            while (epIdx < sortedEpochs.size && sortedEpochs[epIdx].offsetSec + sortedEpochs[epIdx].durationSec <= beat.offsetSec) {
                epIdx++
            }
            val ep = sortedEpochs.getOrNull(epIdx)
            if (ep != null && beat.offsetSec >= ep.offsetSec && beat.offsetSec < ep.offsetSec + ep.durationSec) {
                when (ep.stage) {
                    MicroSleepStage.Deep -> deepBeats++
                    MicroSleepStage.Rem -> remBeats++
                    else -> Unit
                }
            }
        }
        val deepPct = (deepBeats * 100.0 / beats.size.toDouble()).roundToInt()
        val remPct = (remBeats * 100.0 / beats.size.toDouble()).roundToInt()
        "$deepPct% / $remPct%"
    }

    val unmeasured = if (beats.isEmpty()) {
        listOf(MicroSignalGap(0.0, primary.windowDurationSec.coerceAtLeast(1.0)))
    } else {
        RrTrace.unmeasuredRanges(primary)
    }
    val interiorOrAllGaps = if (beats.isEmpty()) emptyList() else unmeasured
    val totalGapSec = unmeasured.sumOf { (it.endOffsetSec - it.startOffsetSec).coerceAtLeast(0.0) }
    val gapsOverThresholdText = when {
        beats.isEmpty() -> "—"
        interiorOrAllGaps.isEmpty() -> "0"
        else -> "${interiorOrAllGaps.size} · ${formatGapDurationText(totalGapSec)}"
    }

    val duration = primary.windowDurationSec.coerceAtLeast(1.0)
    val coveragePct = if (beats.isEmpty()) {
        0.0
    } else {
        (((duration - totalGapSec) / duration) * 100.0).coerceIn(0.0, 100.0)
    }
    val coverageText = String.format(Locale.US, "%.1f%%", coveragePct)

    return RrAutonomicFacts(
        meanRrText = meanRrText,
        hasRmssdComparison = hasRmssdComparison,
        rmssdVsPriorText = rmssdVsPriorText,
        hrRangeText = hrRangeText,
        deepRemBeatsText = deepRemBeatsText,
        gapsOverThresholdText = gapsOverThresholdText,
        coverageText = coverageText,
        rawBeatCount = beats.size,
        gapCount = interiorOrAllGaps.size,
        totalGapSec = totalGapSec,
        coveragePct = coveragePct,
    )
}

fun isRrOffsetInUnmeasuredGap(trace: MicroNightTrace, offsetSec: Double): Boolean {
    if (trace.beats.isEmpty()) return true
    return RrTrace.unmeasuredRanges(trace).any { offsetSec > it.startOffsetSec && offsetSec < it.endOffsetSec }
}

fun rrInstantBpmFromMs(rrMs: Double): Int? =
    if (rrMs.isFinite() && rrMs > 0.0) (60_000.0 / rrMs).roundToInt() else null
