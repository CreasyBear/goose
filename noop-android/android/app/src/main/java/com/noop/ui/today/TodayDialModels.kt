package com.noop.ui.today

import com.noop.ui.designsystem.GooseLevelFormat
import java.time.LocalDate
import java.util.Locale

/** Where one of the day's reads stands: coming, not readable, or done. */
internal enum class TodayRead { Loading, Failed, Done }

/**
 * What pages of other areas still ask of Today's old dial: Doses, Sleep and the Timeline. Each goes with its last caller. Today itself
 * is in `TodayPageModels.kt`.
 */
internal object TodayDialLogic {
    /** Between the clauses of a line: the dot stays with the clause before it, so a wrapped line never starts with one. */
    const val SEPARATOR = "\u00A0· "
    const val DOSES_NOT_READ = "Could not read your doses"

    /**
     * A channel's level now over its own peak in the day window: the level at [nowMs] by the instant rule
     * ([levelAt], linear between the two samples around it), over the highest finite sample in [raw]. Null when the
     * channel has no positive peak. It is what a row's meter shows, and says nothing about what is on board.
     */
    fun onBoardShare(raw: DoubleArray, epochsSec: LongArray, nowMs: Long): Double? {
        var peak = 0.0
        for (v in raw) if (v.isFinite() && v > peak) peak = v
        if (!(peak > 0.0)) return null
        val level = levelAt(raw, epochsSec, nowMs)?.takeIf { it.isFinite() } ?: return null
        return level / peak
    }

    /** The level at a moment, from samples in order of time. */
    private fun levelAt(raw: DoubleArray, epochs: LongArray, epochMs: Long): Double? {
        val count = minOf(raw.size, epochs.size)
        if (count == 0) return null
        val sec = epochMs / 1_000.0
        if (sec <= epochs[0]) return raw[0]
        if (sec >= epochs[count - 1]) return raw[count - 1]
        // epochs[lo] <= sec < epochs[hi], hi == lo + 1.
        var lo = 0
        var hi = count - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (epochs[mid] <= sec) lo = mid else hi = mid
        }
        val span = (epochs[hi] - epochs[lo]).toDouble()
        val f = if (span > 0) (sec - epochs[lo]) / span else 0.0
        return raw[lo] + (raw[hi] - raw[lo]) * f
    }

    /** `Wed, Dec 9` */
    fun dateLabel(day: LocalDate): String {
        val dow = day.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale.US)
        val month = day.month.getDisplayName(java.time.format.TextStyle.SHORT, Locale.US)
        return "$dow, $month ${day.dayOfMonth}"
    }

    /**
     * The at-bed caffeine as the old pages print it: from 1 mg, whole milligrams, the exact binary value rounded half to even; under that
     * the level formatter, so 0.5 mg reads `0.5` and never `0`.
     */
    fun atBedMilligrams(mg: Double): String = if (mg < 1.0) GooseLevelFormat.level(mg) else GooseLevelFormat.exact(mg, 0)

    fun number(value: Double, digits: Int): String =
        if (digits <= 0) Math.round(value).toString() else String.format(Locale.US, "%.${digits}f", value)
}
