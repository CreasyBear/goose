package com.noop.ui.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseSpacing
import java.time.LocalDate

/**
 * Several plots on one axis, one under the other, with one pair of beams through all of them. The twin of `GooseStack.swift`:
 * same name, same parameters.
 *
 * The plots run over the same span, each on its own axis: one can have a clock and the next days. It draws the beams, a mark and
 * the times once. The plots, lanes and trend lanes inside it leave theirs out. A finger on any of
 * them moves the one beam, and each that can be read shows its own value at that place.
 *
 * - [read]: any value that no plot inside shows for itself, with the time or the date. The stack says the place by itself. It
 *   says "No reading" only when this gives nothing there.
 * - [spoken]: what a screen reader calls the stack. Without it, its span, from edge to edge. It always says the names of the beams
 *   and of a mark, and steps along the axis.
 * - [today]: over several days, whether the date under a finger needs its year. Without it the year is always there.
 * - [plots]: each has its own name, value and scale. They stand 24 apart. One with nothing to show gives its own frame a
 *   reason, and the others go on.
 * - [events]: a [GooseEventLine] on the same clock.
 */
@Composable
fun GooseStack(
    axis: GooseChartAxis,
    modifier: Modifier = Modifier,
    beams: List<GooseBeam> = emptyList(),
    read: ((GoosePlotPosition) -> GoosePlotReading?)? = null,
    spoken: String? = null,
    today: LocalDate? = null,
    events: (@Composable () -> Unit)? = null,
    plots: @Composable () -> Unit,
) {
    val finger = remember { GoosePlotFinger() }
    val reads = read != null
    val place = remember(finger, reads, axis) { GooseStackPlace(finger, reads, axis) }
    val shown = axis.shown(beams)
    val ticks = remember(axis) { axis.ticks() }
    val cursor = GoosePlotCursor(GoosePlotSpan(axis), read, GoosePlotPart.Stack, today)
    Box(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            Box(Modifier.fillMaxWidth()) {
                GoosePlotTopLine("", axis, shown, finger)
                val name = spoken ?: axis.spanned(today)
                GoosePlotReader(name, shown, cursor, finger, finger, Modifier.matchParentSize())
            }
            Box(Modifier.fillMaxWidth()) {
                GooseBeams(axis, shown, finger, Modifier.matchParentSize())
                CompositionLocalProvider(LocalGooseStackPlace provides place) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24)) { plots() }
                        events?.invoke()
                    }
                }
            }
            if (ticks.isNotEmpty()) GoosePlotTicks(axis, ticks)
        }
        GoosePlotReadout(cursor, finger, finger)
    }
}
