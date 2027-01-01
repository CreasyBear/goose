package com.noop.ui.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.noop.domain.ChartMarker
import kotlin.math.roundToInt

/*
 * The lanes a GoosePlot carries under it: a row of marker labels and a row of tappable entries (logged doses). Neither
 * keeps geometry of its own: every mark is placed by the plot's own projection ([goosePlotProjection]), so it sits on
 * the plot's time axis at any width and density.
 */

/** A plot's lane height (the day profile's compact strip, its full chart, and the lens lane under the full chart). */
enum class GoosePlotHeight(internal val dp: Dp) { Compact(120.dp), Standard(148.dp), Lens(48.dp) }

/** A tappable entry under a plot at [epochMs]: [tapKey] is sent back on a tap, [entryIds] colour up to three dots. */
@Immutable
data class PlotEntryMark(val epochMs: Long, val tapKey: String, val description: String, val entryIds: List<String>)

/**
 * A plot's pinned reading (an instant, a day), kept across a pushed visit, rotation and process recreation. A new [key]
 * (another dataset) starts unpinned.
 */
@Composable
fun rememberPlotPin(key: Any?): MutableState<Long?> = rememberSaveable(key) { mutableStateOf<Long?>(null) }

/** Pure JVM layout result for one marker label: its x on the plot, and where its label sits when it fits. */
internal data class ChartMarkerPillLayout(
    val markerIndex: Int,
    val hairlineX: Float,
    val pillLeft: Float,
    val pillWidth: Float,
    val showPill: Boolean,
)

/**
 * Pure greedy non-overlapping horizontal layout for marker labels.
 * - Filters out non-finite fractions or non-positive `plotW`.
 * - Clamps hairlines and pills strictly within `[0f, plotW]`.
 * - Suppresses colliding pill labels (`< minGapPx`) while preserving every vertical hairline.
 */
internal fun computeChartMarkerPillLayouts(
    markers: List<ChartMarker>,
    plotW: Float,
    pillWidths: List<Float>,
    minGapPx: Float,
): List<ChartMarkerPillLayout> {
    if (markers.isEmpty() || !plotW.isFinite() || plotW <= 0f) return emptyList()
    val safeGap = minGapPx.coerceAtLeast(0f)
    val ordered = markers.mapIndexedNotNull { idx, marker ->
        if (!marker.fraction.isFinite()) return@mapIndexedNotNull null
        val hx = (marker.fraction.coerceIn(0.0, 1.0) * plotW.toDouble()).toFloat()
        idx to hx
    }.sortedBy { it.second }

    val out = ArrayList<ChartMarkerPillLayout>(ordered.size)
    var lastPillRight = Float.NEGATIVE_INFINITY
    for ((idx, hx) in ordered) {
        val marker = markers[idx]
        val w = pillWidths.getOrElse(idx) { 0f }.takeIf { it.isFinite() && it > 0f } ?: 0f
        if (marker.label.isBlank() || w <= 0f || w > plotW) {
            out.add(ChartMarkerPillLayout(idx, hx, 0f, 0f, showPill = false))
            continue
        }
        val pillLeft = (hx - w * 0.5f).coerceIn(0f, (plotW - w).coerceAtLeast(0f))
        val fits = lastPillRight == Float.NEGATIVE_INFINITY || pillLeft >= lastPillRight + safeGap
        if (fits) {
            lastPillRight = pillLeft + w
            out.add(ChartMarkerPillLayout(idx, hx, pillLeft, w, showPill = true))
        } else {
            out.add(ChartMarkerPillLayout(idx, hx, pillLeft, w, showPill = false))
        }
    }
    return out
}

/**
 * The label lane under a GoosePlot over [domain]: each marker's label as plain text at its instant
 * ([ChartMarker.instantS]) on the plot's time axis, in the marker's colour. A label that would touch the one before it
 * is left out; every hairline stays in the plot.
 */
@Composable
internal fun GoosePlotMarkLabels(domain: LongRange, markers: List<ChartMarker>, modifier: Modifier = Modifier) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val style = remember(tokens) { GooseType.Caption.copy(color = tokens.contentSecondary) }
    val drawModifier = remember(domain, markers, tokens, style, measurer) {
        Modifier
            .fillMaxWidth()
            .height(24.dp)
            .drawWithCache {
                val projection = goosePlotProjection(domain, size.width)
                val plotW = projection.right - projection.left
                // The pill layout works in plot fractions; the projection's own fraction puts each label on its instant.
                val placed = markers.map { it.copy(fraction = plotFraction(it.instantS * 1000L, domain)) }
                val measured = placed.map { m -> if (m.label.isBlank()) null else measurer.measure(m.label, style = style) }
                val layouts = computeChartMarkerPillLayouts(
                    markers = placed,
                    plotW = plotW,
                    pillWidths = measured.map { it?.size?.width?.toFloat() ?: 0f },
                    minGapPx = 8.dp.toPx(),
                )
                val top = 6.dp.toPx()
                onDrawBehind {
                    for (lay in layouts) {
                        val label = measured[lay.markerIndex] ?: continue
                        if (!lay.showPill) continue
                        val color = if (placed[lay.markerIndex].isWarning) tokens.signalWarning else tokens.contentSecondary
                        drawText(label, color = color, topLeft = Offset(projection.left + lay.pillLeft, top))
                    }
                }
            }
    }
    Spacer(modifier.then(drawModifier))
}

/**
 * The entry lane under a GoosePlot over [domain]: one 48 dp tap target per [PlotEntryMark], centred on its instant on
 * the plot's time axis, with up to three compound dots. A tap sends the mark's [PlotEntryMark.tapKey] to [onTap]; each
 * target speaks the mark's description.
 */
@Composable
internal fun GoosePlotEntryMarks(
    domain: LongRange,
    marks: List<PlotEntryMark>,
    onTap: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxWidth().height(GooseSpacing.TouchTarget)) {
        val projection = remember(domain, constraints.maxWidth, density) {
            with(density) { goosePlotProjection(domain, constraints.maxWidth.toFloat()) }
        }
        val half = with(density) { (GooseSpacing.TouchTarget / 2).roundToPx() }
        for (mark in marks) {
            val x = projection.x(mark.epochMs.coerceIn(domain.first, domain.last)).roundToInt()
            Box(
                modifier = Modifier
                    .offset { IntOffset(x - half, 0) }
                    .size(GooseSpacing.TouchTarget)
                    .semantics { contentDescription = mark.description }
                    .goosePressable(pressedScale = 0.9f, role = Role.Button) { onTap(mark.tapKey) },
                contentAlignment = Alignment.BottomCenter,
            ) {
                Column(
                    modifier = Modifier.padding(bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    for (id in mark.entryIds.distinct().take(3)) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(GooseCompoundColors.forCompound(id, tokens)))
                    }
                }
            }
        }
    }
}
