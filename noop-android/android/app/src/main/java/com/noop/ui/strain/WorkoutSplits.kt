package com.noop.ui.strain

/** A closing part split shorter than this is not a row; its distance stays in the total. */
internal const val MIN_PARTIAL_SPLIT_M = 100.0

/** The splits that get a row: every full split and a closing part split of at least [MIN_PARTIAL_SPLIT_M]. */
internal fun shownSplits(result: WorkoutSplitMath.Result): List<WorkoutSplitMath.Split> =
    result.splits.filter { it.full || it.distanceM >= MIN_PARTIAL_SPLIT_M }
