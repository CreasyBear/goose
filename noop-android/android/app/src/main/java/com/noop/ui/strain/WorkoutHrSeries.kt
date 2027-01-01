package com.noop.ui.strain

import kotlin.math.ceil
import kotlin.math.floor

/** The live chart from [fromMs] on. A sample without a value lies between two stretches, so no line is drawn there. */
internal fun liveHeartTrace(heart: com.noop.core.LiveHeart, fromMs: Long): List<com.noop.ui.designsystem.PlotSpec.Sample> =
    heart.stretches.map { stretch -> stretch.filter { it.atMs >= fromMs } }.filter { it.isNotEmpty() }
        .flatMapIndexed { i, stretch ->
            val gap = if (i == 0) emptyList() else listOf(com.noop.ui.designsystem.PlotSpec.Sample(stretch.first().atMs - 1L, null))
            gap + stretch.map { com.noop.ui.designsystem.PlotSpec.Sample(it.atMs, it.bpm.toDouble(), unit = "bpm") }
        }

/** The live trace's y range: the readings shown, 6 bpm clear of each end and rounded out to 10, at least 20 bpm tall. */
internal fun liveHrRange(bpm: List<Float>): ClosedFloatingPointRange<Float>? {
    val shown = bpm.filter { it.isFinite() && it > 0f }.ifEmpty { return null }
    val low = floor((shown.min() - 6.0) / 10.0) * 10.0
    val high = ceil((shown.max() + 6.0) / 10.0) * 10.0
    return low.toFloat()..maxOf(low + 20.0, high).toFloat()
}
