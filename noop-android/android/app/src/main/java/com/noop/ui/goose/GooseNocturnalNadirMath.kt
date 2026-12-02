package com.noop.ui.goose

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
