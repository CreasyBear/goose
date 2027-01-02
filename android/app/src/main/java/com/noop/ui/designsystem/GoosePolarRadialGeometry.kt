package com.noop.ui.designsystem

import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * The polar dial's pure radial geometry: its hour ticks, where the needle and a radial mark may run beside the hour
 * numerals, and how far out the time callout sits. No drawing, no Compose.
 */

internal data class PolarHourTick(val epochMs: Long, val angleDeg: Double, val label: String?)

/** One tick per elapsed hour; even wall-clock hours carry a two-digit tabular label, each hour labelled once. */
internal fun polarHourTicks(start: Long, end: Long, zone: ZoneId): List<PolarHourTick> {
    if (end <= start) return emptyList()
    val seen = HashSet<Int>()
    return (0 until ((end - start + 1_799_999L) / 3_600_000L).toInt()).map { k ->
        val epoch = start + k * 3_600_000L
        val hour = Instant.ofEpochMilli(epoch).atZone(zone).hour
        val label = if (hour % 2 == 0 && seen.add(hour)) "%02d".format(hour) else null
        PolarHourTick(epoch, polarAngleDeg(epoch, start, end), label)
    }
}

/** Where the scrub needle ends: the inner boundary of the hour ticks (7 dp long), never inside the numeral band. */
internal fun polarNeedleInnerRadius(tickOuter: Float, density: Float): Float = tickOuter - 7f * density

/**
 * The one rule every radial mark on the face follows: the stretch [inner]…[outer] at [angleDeg], whole, or split around
 * the numeral band ([numeralInner]…[tickInner]) where it passes within [halfTurnDeg] of an hour numeral at one of
 * [labelAngles], so no stroke crosses a numeral's glyph. Radii in one unit, inner first; angles in degrees.
 */
internal fun polarRadialSpans(
    angleDeg: Double,
    inner: Float,
    outer: Float,
    labelAngles: List<Double>,
    numeralInner: Float,
    tickInner: Float,
    halfTurnDeg: Double,
): List<ClosedFloatingPointRange<Float>> {
    if (!(inner < outer)) return emptyList()
    val crosses = labelAngles.any { label ->
        val delta = abs(angleDeg - label) % 360.0
        min(delta, 360.0 - delta) <= halfTurnDeg
    }
    if (!crosses || inner >= tickInner || outer <= numeralInner) return listOf(inner..outer)
    return buildList {
        if (inner < numeralInner) add(inner..numeralInner)
        if (outer > tickInner) add(tickInner..outer)
    }
}

/**
 * How far above the hub the face's time callout is centred: midway between the well's edge and the inner edge of the
 * hour numerals, or, when that band is narrower than the callout's [height], just clear of the well. It moves toward
 * the numerals, never into the well. Radii and height in one unit.
 */
internal fun polarCalloutRadius(numeralInner: Float, wellRadius: Float, height: Float): Float =
    max((numeralInner + wellRadius) / 2, wellRadius + height / 2)
