package com.noop.ui.sleep

import com.noop.core.CoreRead
import com.noop.core.CoreSleepEpochs
import com.noop.analytics.SleepEpochKind
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pure nocturnal resting-HR nadir calculation for autonomic meal-timing verification.
 *
 * Slides a 15-minute (900 s) window across valid heart-rate samples within the main sleep block
 * `[sleepStartTs, sleepEndTs]` and returns the offset (in hours post sleep onset) of the minimum
 * mean HR window midpoint. Returns `null` when sleep coverage is `< 2h` or fewer than `6` valid
 * HR samples fall inside the block.
 */
object GooseNocturnalNadirMath {
    const val MIN_SAMPLES = 6
    const val MIN_SLEEP_COVERAGE_SEC = 2L * 3_600L
    const val WINDOW_SEC = 15L * 60L
    const val MIN_VALID_HR_BPM = 25.0
    const val MAX_VALID_HR_BPM = 220.0
}

/**
 * Computes the nocturnal RHR nadir offset in hours after [sleepStartTs] from [hrPoints]
 * (`(epochSec, bpm)` pairs).
 */
fun computeNocturnalRhrNadirOffsetHours(
    sleepStartTs: Long,
    sleepEndTs: Long,
    hrPoints: List<Pair<Long, Double>>,
): Double? {
    if (sleepEndTs - sleepStartTs < GooseNocturnalNadirMath.MIN_SLEEP_COVERAGE_SEC) return null

    val valid = hrPoints
        .asSequence()
        .filter { (ts, bpm) ->
            ts in sleepStartTs..sleepEndTs &&
                bpm.isFinite() &&
                bpm in GooseNocturnalNadirMath.MIN_VALID_HR_BPM..GooseNocturnalNadirMath.MAX_VALID_HR_BPM
        }
        .sortedBy { it.first }
        .toList()

    if (valid.size < GooseNocturnalNadirMath.MIN_SAMPLES) return null
    val sampleSpanSec = valid.last().first - valid.first().first
    if (sampleSpanSec < GooseNocturnalNadirMath.MIN_SLEEP_COVERAGE_SEC) return null

    var hasMultiSampleWindow = false
    var rightCheck = 0
    for (left in valid.indices) {
        while (rightCheck + 1 < valid.size &&
            valid[rightCheck + 1].first - valid[left].first <= GooseNocturnalNadirMath.WINDOW_SEC
        ) {
            rightCheck++
        }
        if (rightCheck > left) {
            hasMultiSampleWindow = true
            break
        }
    }
    val minWindowSamples = if (hasMultiSampleWindow) 2 else 1

    var bestMean = Double.POSITIVE_INFINITY
    var bestMidTs = 0.0
    var windowSum = 0.0
    var right = -1

    for (left in valid.indices) {
        while (right + 1 < valid.size &&
            valid[right + 1].first - valid[left].first <= GooseNocturnalNadirMath.WINDOW_SEC
        ) {
            right++
            windowSum += valid[right].second
        }
        val count = right - left + 1
        if (count >= minWindowSamples) {
            val mean = windowSum / count.toDouble()
            if (mean < bestMean) {
                bestMean = mean
                bestMidTs = (valid[left].first + valid[right].first) / 2.0
            }
        }
        windowSum -= valid[left].second
    }

    if (!bestMean.isFinite()) return null
    return ((bestMidTs - sleepStartTs.toDouble()) / 3_600.0).coerceAtLeast(0.0)
}

/** The night's lowest sustained heart rate: when it came after sleep onset, and the heart rate at onset. */
internal data class SleepNadirSummary(
    val offsetHours: Double,
    val nadirTs: Long,
    val nadirBpm: Int,
    val onsetBpm: Int?,
)

internal fun computeSleepNadirSummary(
    night: CoreRead.Night,
    epochs: CoreSleepEpochs.Night?,
    hrPoints: List<CoreRead.HeartPoint>,
): SleepNadirSummary? {
    val pairs: List<Pair<Long, Double>> = buildList {
        val epochHr = epochs?.hr
        if (epochs != null && epochHr != null && epochs.n > 0) {
            val count = minOf(epochs.n, epochHr.size, epochs.kind.size)
            for (i in 0 until count) {
                val k = SleepEpochKind.fromCode(epochs.kind[i])
                val v = epochHr[i]
                if (k == SleepEpochKind.UNSCORED || k.isExcluded || v == null || !v.isFinite()) continue
                val tCenter = epochs.startTs + i.toLong() * epochs.epochS.toLong() + epochs.epochS / 2L
                add(tCenter to v)
            }
        }
        if (isEmpty()) {
            hrPoints.forEach { pt ->
                if (pt.bpm.isFinite()) add(pt.ts to pt.bpm)
            }
        }
    }.filter { (ts, bpm) ->
        ts in night.startTs..night.endTs &&
            bpm in GooseNocturnalNadirMath.MIN_VALID_HR_BPM..GooseNocturnalNadirMath.MAX_VALID_HR_BPM
    }.sortedBy { it.first }

    val offsetHours = computeNocturnalRhrNadirOffsetHours(night.startTs, night.endTs, pairs) ?: return null
    val nadirTs = (night.startTs + (offsetHours * 3_600.0).roundToLong()).coerceIn(night.startTs, night.endTs)
    val halfWin = GooseNocturnalNadirMath.WINDOW_SEC / 2L
    val nadirWindow = pairs.filter { (ts, _) -> ts in (nadirTs - halfWin)..(nadirTs + halfWin) }
    val nadirMean = if (nadirWindow.isNotEmpty()) {
        nadirWindow.map { it.second }.average()
    } else {
        pairs.minByOrNull { abs(it.first - nadirTs) }?.second ?: return null
    }
    val onsetWindow = pairs.filter { (ts, _) -> ts in night.startTs..(night.startTs + GooseNocturnalNadirMath.WINDOW_SEC) }
    val onsetBpm = when {
        onsetWindow.isNotEmpty() -> onsetWindow.map { it.second }.average().roundToInt()
        else -> pairs.firstOrNull { (ts, _) -> ts - night.startTs <= 1_800L }?.second?.roundToInt()
    }
    return SleepNadirSummary(
        offsetHours = offsetHours,
        nadirTs = nadirTs,
        nadirBpm = nadirMean.roundToInt(),
        onsetBpm = onsetBpm,
    )
}
