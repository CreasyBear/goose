package com.noop.ui.designsystem.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.GooseTheme
import java.time.ZoneId
import kotlin.math.roundToInt

/** What a line down the plot stands for. */
enum class GooseBeamKind {
    /** This moment, on today only. */
    Now,
    Bed,

    /** Where a finger reads. [GooseBeams] draws it from the finger's place. */
    Finger,

    /** Where something changed, or what the nights are lined up on. A dashed line and not a beam: it has no halo. */
    Mark,
}

/**
 * A white or periwinkle light beam, or a dashed mark, at one place on an axis. [name] stands above it: `Now`, `Bed 23:00`,
 * `16 Dec`. The twin of `GooseBeam.swift`.
 */
@Immutable
data class GooseBeam(val at: GoosePlotPosition, val kind: GooseBeamKind, val name: String? = null) {
    companion object {
        fun now(moment: Long): GooseBeam = GooseBeam(GoosePlotPosition.Moment(moment), GooseBeamKind.Now, "Now")

        fun bed(moment: Long, zone: ZoneId): GooseBeam =
            GooseBeam(GoosePlotPosition.Moment(moment), GooseBeamKind.Bed, "Bed ${GooseFormatter.time(moment, zone)}")

        /**
         * On an axis of days it stands at the left edge of its day, because the change is between two nights. On an axis of
         * nights it stands in the middle of its night. On a clock a day begins at 04:00. A plot has one at most: any after the
         * first is left out.
         */
        fun mark(at: GoosePlotPosition, name: String): GooseBeam = GooseBeam(at, GooseBeamKind.Mark, name)
    }
}

/**
 * Whether [beam] is drawn. A beam outside the axis is left out, so a past day never has a now beam, whatever its screen passes. See
 * [onPlot]. A mark belongs to the day it begins, so the day after the last one has none.
 */
internal fun GooseChartAxis.holds(beam: GooseBeam): Boolean {
    val at = beam.at
    if (beam.kind == GooseBeamKind.Now && at is GoosePlotPosition.Moment) return onPlot(at.sec) != null
    val fraction = fraction(beam) ?: return false
    return fraction >= 0 && if (beam.kind == GooseBeamKind.Mark) fraction < 1 else fraction <= 1
}

/** The beams that are drawn: those the axis holds, and one mark at most. */
internal fun GooseChartAxis.shown(beams: List<GooseBeam>): List<GooseBeam> {
    val held = beams.filter { holds(it) }
    val first = held.indexOfFirst { it.kind == GooseBeamKind.Mark }
    return held.filterIndexed { index, beam -> beam.kind != GooseBeamKind.Mark || index == first }
}

private val BeamCore = 1.5.dp
private val BeamHalo = 22.dp

/** Lower than this there is no halo. */
private val HaloFrom = 60.dp
private const val HALO_STRENGTH = 0.3f

/**
 * One beam, as high as the room it is given: a line 1.5 wide, and a soft halo 22 to each side that fades at both ends. In a strip it is
 * only the line: two halos near each other would fill the strip like a box.
 */
@Composable
private fun GooseBeamLine(kind: GooseBeamKind, modifier: Modifier) {
    val tokens = GooseTheme.tokens
    val colour = if (kind == GooseBeamKind.Bed) tokens.bedBeam else tokens.nowBeam
    Spacer(
        modifier
            .width(BeamHalo * 2)
            .fillMaxHeight()
            // A layer of its own: moving the beam draws nothing again, and the fade cuts only the halo.
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithCache {
                val dark = colour.copy(alpha = 0f)
                val halo = Brush.horizontalGradient(listOf(dark, colour.copy(alpha = HALO_STRENGTH), dark))
                val fade = Brush.verticalGradient(0f to Color.Transparent, 0.3f to Color.Black, 0.7f to Color.Black, 1f to Color.Transparent)
                val core = Size(BeamCore.toPx(), size.height)
                val left = Offset((size.width - core.width) / 2f, 0f)
                val hasHalo = size.height >= HaloFrom.toPx()
                onDrawBehind {
                    if (hasHalo) {
                        drawRect(halo)
                        drawRect(fade, blendMode = BlendMode.DstIn)
                    }
                    drawRect(colour, left, core)
                }
            },
    )
}

/** A mark, as high as the room it is given: a dashed line 1 wide, 3 on and 4 off. */
@Composable
private fun GooseMarkLine(modifier: Modifier) {
    val colour = GooseTheme.tokens.textSecondary
    Spacer(
        modifier
            .width(BeamHalo * 2)
            .fillMaxHeight()
            .drawWithCache {
                val dashes = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx()))
                val top = Offset(size.width / 2f, 0f)
                val bottom = Offset(size.width / 2f, size.height)
                onDrawBehind { drawLine(colour, top, bottom, 1.dp.toPx(), pathEffect = dashes) }
            },
    )
}

/**
 * The beams of one axis, and the finger's while it reads. It stands behind what is drawn over it, so a dot on a curve covers
 * the beam. [beams] has only beams the axis holds.
 */
@Composable
internal fun GooseBeams(
    axis: GooseChartAxis,
    beams: List<GooseBeam>,
    finger: GoosePlotFinger?,
    modifier: Modifier,
    spot: (() -> GoosePlotSpot?)? = null,
) {
    Box(modifier.clipToBounds()) {
        for (beam in beams) {
            val place = Modifier.centredAt { axis.fraction(beam) }
            if (beam.kind == GooseBeamKind.Mark) GooseMarkLine(place) else GooseBeamLine(beam.kind, place)
        }
        if (finger != null) {
            GooseBeamLine(
                GooseBeamKind.Finger,
                Modifier.centredAt { (spot?.invoke() ?: finger.at)?.let { GoosePlotSpan(axis).place(it) } },
            )
        }
    }
}

/** Centres what follows at [fraction] of the width. It is read while placing, so a finger that moves only moves the beam. */
private fun Modifier.centredAt(fraction: () -> Double?): Modifier = layout { measurable, constraints ->
    val beam = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
    layout(constraints.maxWidth, constraints.maxHeight) {
        val at = fraction()
        if (at != null) beam.place((at * constraints.maxWidth - beam.width / 2.0).roundToInt(), 0)
    }
}
