package com.noop.analytics

import kotlin.math.roundToInt

/**
 * Canonical pure-Kotlin statistical helpers shared across `:app` analytics and UI readouts.
 *
 * Leaf modules (`:biohack-core`, `:protocol-oura`) remain zero-dependency and self-contained.
 */
object StatsMath {

    /**
     * Exact sample median of [values], or `null` when [values] is empty.
     *
     * Uses Kotlin's total-order [Iterable.sorted] semantics and averages the two middle elements
     * for even-length inputs.
     */
    fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val s = values.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2.0
    }

    /** Convenience overload returning `0.0` when [values] is empty. */
    fun medianOrZero(values: List<Double>): Double = median(values) ?: 0.0

    /**
     * Exact sample median of integer [values] rounded to nearest [Int] via [Double.roundToInt],
     * or `null` when [values] is empty.
     */
    fun medianInt(values: List<Int>): Int? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            ((sorted[middle - 1].toDouble() + sorted[middle].toDouble()) / 2.0).roundToInt()
        } else {
            sorted[middle]
        }
    }
}
