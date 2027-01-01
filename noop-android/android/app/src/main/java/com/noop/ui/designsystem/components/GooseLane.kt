package com.noop.ui.designsystem.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseMissing
import com.noop.ui.designsystem.GooseSpacing
import java.time.ZoneId

private val LaneHeight = 44.dp
private val LaneTimes = 20.dp

/**
 * One compound's level in a strip 44 high, under its row. The twin of `GooseLane.swift`: same name, same parameters.
 *
 * It runs edge to edge and its row keeps the 20 margin. It uses the clock of the plot above it, so the beams line up down the
 * page. In a [GooseStack] the beams and the times are the stack's.
 *
 * - [shown]: the level the row states, whole.
 * - [detail]: `Oral, half-life 5.5 h`.
 * - [points]: null for a compound with no curve. There is no strip then, and the row says "No curve for this one".
 * - [now]: the present moment, on every day. Outside the clock it has no beam.
 * - [showsTimes]: on the last lane of a list that stands on its own.
 */
@Composable
fun GooseLane(
    mark: GooseMark,
    name: String,
    shown: GooseShown,
    measure: GooseLevelMeasure,
    points: List<GooseLevelPoint>?,
    start: Long,
    end: Long,
    zone: ZoneId,
    modifier: Modifier = Modifier,
    detail: String? = null,
    now: Long? = null,
    bed: Long? = null,
    showsTimes: Boolean = false,
    open: (() -> Unit)? = null,
) {
    val value = if (points == null) GooseShown.Missing(GooseMissing.NoCurve) else shown
    Column(modifier.fillMaxWidth()) {
        GooseListRow(
            title = name,
            kind = if (open == null) GooseRowKind.Reading(value) else GooseRowKind.Value(value),
            modifier = Modifier.padding(horizontal = GooseSpacing.PageMargin),
            detail = detail,
            mark = mark,
            open = open,
        )
        if (points != null) {
            val axis = remember(start, end, zone) { GooseChartAxis.Clock(start, end, zone) }
            // The row above has the name.
            val curves = remember(mark, measure, points) { listOf(GooseLevelCurve(mark, "", measure, points)) }
            GooseChartFrame(
                unit = "",
                height = LaneHeight + if (showsTimes) LaneTimes else 0.dp,
                axis = axis,
                ticks = remember(axis, showsTimes) { if (showsTimes) axis.ticks() else emptyList() },
                beams = listOfNotNull(
                    now?.let { GooseBeam(GoosePlotPosition.Moment(it), GooseBeamKind.Now) },
                    bed?.let { GooseBeam(GoosePlotPosition.Moment(it), GooseBeamKind.Bed) },
                ),
                read = { readLevels(curves, it, zone) },
                spoken = name,
            ) { area -> GooseLevelCurves(curves, now, area) }
        }
    }
}
