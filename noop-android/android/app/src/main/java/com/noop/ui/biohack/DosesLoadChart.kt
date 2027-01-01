package com.noop.ui.biohack

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.noop.ui.designsystem.CartesianProjection
import com.noop.ui.designsystem.CompositeLayout
import com.noop.ui.designsystem.CompositePlotSpec
import com.noop.ui.designsystem.GooseCompositePlot
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LegibleInk
import com.noop.ui.designsystem.Send
import com.noop.ui.designsystem.SpineShapes
import com.noop.ui.designsystem.laneLabel
import com.noop.ui.designsystem.laneY
import com.noop.ui.designsystem.layoutComposite
import com.noop.ui.journal.JournalPage
import kotlin.math.roundToInt

/*
 * The Doses chart card's plot, the iPhone's `DosesLoadChartView` (`Screens/Doses/DosesLoadChart.swift`): one
 * `GooseCompositePlot`, and where the largest lines are named, each name at its line's peak, placed in the engine's own
 * lane frames (`layoutComposite`, the frames the plot draws with), as Trends places its names
 * (`ExposurePhysiologyPlotLabels`). The names are composed text, not a canvas: they take no touch (scrubbing stays the
 * plot's) and are hidden from accessibility (the plot speaks them). They are always drawn, as the iPhone draws them
 * (`DosesLoadChart.swift:15-26`): a reading never hides them, and they never cover its callout, which the plot draws in
 * its top rail, above every lane's curve rect (see [DosesLoadPlot]).
 */

/** The pure geometry of the peak names. Every distance is in pixels; the composable converts the iPhone's points. */
internal object DosesPeakLabelLayout {
    /** The iPhone's gap between a name and its peak, in dp (`DosesLoadChart.swift:189`). */
    const val GAP_DP = 3f

    /** Names closer than this read as one, in dp (`DosesLoadChart.swift:191`). */
    const val CLEARANCE_DP = 2f

    /** A name's box. Two boxes that only touch do not overlap. */
    data class LabelBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        fun overlaps(other: LabelBox): Boolean = left < other.right && other.left < right && top < other.bottom && other.top < bottom
        fun grown(by: Float): LabelBox = LabelBox(left - by, top - by, right + by, bottom + by)
    }

    /**
     * Where a name [width] × [height] goes for a peak at ([x], [y]): just above it, else below, else to its right, else
     * to its left, kept inside [bounds] and [clearance] clear of every box already [placed]. When nothing by the peak is
     * clear it walks the lane from the top in name-height steps for the first clear row; failing that, above the peak.
     * The iPhone's `DosesPeakLabelLayout.place` (`DosesLoadChart.swift:186-217`), line for line.
     */
    fun place(width: Float, height: Float, x: Float, y: Float, bounds: LabelBox, placed: List<LabelBox>, gap: Float, clearance: Float): LabelBox {
        val w = minOf(width, bounds.width)
        val h = height
        fun clamped(left: Float, top: Float): LabelBox {
            val l = minOf(maxOf(left, bounds.left), maxOf(bounds.left, bounds.right - w))
            val t = minOf(maxOf(top, bounds.top), maxOf(bounds.top, bounds.bottom - h))
            return LabelBox(l, t, l + w, t + h)
        }
        fun clear(box: LabelBox): Boolean = placed.none { it.grown(clearance).overlaps(box) }
        val candidates = listOf(
            clamped(x - w / 2, y - gap - h),
            clamped(x - w / 2, y + gap),
            clamped(x + gap * 2, y - h / 2),
            clamped(x - gap * 2 - w, y - h / 2),
        )
        candidates.firstOrNull(::clear)?.let { return it }
        var top = bounds.top
        while (top + h <= bounds.bottom + 0.5f) {
            val box = clamped(x - w / 2, top)
            if (clear(box)) return box
            top += h + clearance
        }
        return candidates[0]
    }

    /**
     * Every mark's box over [spec] laid out as [layout], in mark order: inside its lane's curve rect and under the
     * lane's caption as drawn (its [captionHeights] entry, the caption's measured height from the strip's top: at font
     * scale 1.3 and above a caption is taller than the strip and reaches into the curve rect, and the name starts under
     * it), so never over a caption, and under the rail, so never over a marker's pill or the reading's callout; at its
     * peak, clear of the names placed before it. A mark whose lane is not drawn, or whose name was not measured, is
     * left out.
     */
    fun boxes(
        spec: CompositePlotSpec,
        layout: CompositeLayout,
        marks: List<JournalPage.PeakMark>,
        sizes: Map<String, IntSize>,
        captionHeights: Map<Int, Float>,
        gap: Float,
        clearance: Float,
    ): List<Pair<JournalPage.PeakMark, LabelBox>> {
        val projection = CartesianProjection(spec.domain, 0f, layout.width)
        val placed = ArrayList<Pair<JournalPage.PeakMark, LabelBox>>()
        for (mark in marks) {
            val frame = layout.lanes.firstOrNull { it.index == mark.lane } ?: continue
            val lane = spec.lanes.getOrNull(mark.lane) ?: continue
            val size = sizes[mark.text] ?: continue
            val underCaption = captionHeights[mark.lane]?.let { frame.labelTop + it } ?: frame.top
            val bounds = LabelBox(0f, maxOf(frame.top, underCaption), layout.width, frame.bottom)
            val box = place(
                size.width.toFloat(), size.height.toFloat(),
                projection.x(mark.peakEpochMs), laneY(mark.peakValue, lane.values, frame),
                bounds, placed.map { it.second }, gap, clearance,
            )
            placed += mark to box
        }
        return placed
    }
}

/**
 * The chart card's plot for one range: [plot]'s composite with [cursor] as its pinned reading, and each of
 * [JournalPage.LoadPlot.peaks] named at its peak in its compound's ink, lifted to read on the
 * instrument surface (`DosesLegibleInk.color`, `DosesLoadChart.swift:119-122, 183`), on a backing of that surface so a
 * line under it never strikes it. [palette] is the theme's compound palette. Scrubs reach [send].
 */
@Composable
internal fun DosesLoadPlot(
    plot: JournalPage.LoadPlot,
    cursor: Long?,
    modifier: Modifier = Modifier,
    send: Send = {},
) {
    val colors = GooseTheme.colors
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    // When each lane already holds a single compound (PerCompound), the lane header carries its compound name,
    // so drawing an inline peak mark too would print the compound name twice. Multi-series route lanes still draw peak marks.
    val visiblePeaks = remember(plot) {
        if (plot.grouping == JournalPage.LoadGrouping.PerCompound) emptyList() else plot.peaks
    }
    // The plot says the names it shows (`DosesLoadChart.swift:28-31`); a released scrub stays where the finger left it.
    val still = remember(plot, visiblePeaks) {
        val named = visiblePeaks.map { it.text }
        plot.spec.copy(
            spoken = if (named.isEmpty()) plot.spec.spoken else "${plot.spec.spoken}. Largest now: ${named.joinToString(", ")}",
            pinCursorOnRelease = true,
        )
    }
    val spec = remember(still, cursor) { still.copy(cursor = cursor) }
    // The axis readout face at its own size, as the iPhone names its peaks: no new text style.
    val style = GooseType.AxisTabular
    val sizes = remember(visiblePeaks, measurer, density.density, density.fontScale) {
        visiblePeaks.map { it.text }.distinct().associateWith { measurer.measure(it, style, softWrap = false, maxLines = 1).size }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        GooseCompositePlot(spec = spec, send = send)
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth.toFloat() else 0f
        val layout = remember(still, width, density.density, density.fontScale) {
            layoutComposite(still, width, density.density, density.fontScale)
        }
        if (layout.collapsed || width <= 0f || visiblePeaks.isEmpty()) return@BoxWithConstraints
        // Each lane caption's height as the plot draws it (the engine's own `laneLabel`): one line that grows with the
        // font scale past the fixed 16 dp strip.
        val captionHeights = remember(still, measurer, colors, density.density, density.fontScale) {
            still.lanes.withIndex().mapNotNull { (index, lane) ->
                laneLabel(lane, measurer, colors)?.let { index to it.size.height.toFloat() }
            }.toMap()
        }
        val boxes = remember(still, layout, visiblePeaks, sizes, captionHeights, density.density) {
            DosesPeakLabelLayout.boxes(
                still, layout, visiblePeaks, sizes, captionHeights,
                gap = DosesPeakLabelLayout.GAP_DP * density.density,
                clearance = DosesPeakLabelLayout.CLEARANCE_DP * density.density,
            )
        }
        // The names stay while a reading is shown (the plot pins a released scrub, and nothing on the card unpins it).
        // They cannot cover the callout: the plot draws it at the top of its rail (`drawScrubCallout(…, top = 0)`), one
        // `AxisTabular` line (16 sp at most) plus 2 dp tall: at most 18 dp at font scale 1.0, 22.8 at 1.3, 34 at 2.0.
        // Every name is bounded by a lane's curve rect and its caption, which start at the rail (18 dp) plus the lane's
        // caption strip (16 dp) or lower: 34 dp for the first lane. So a name's top is at or under the callout's foot up
        // to font scale 2.0, where they at most touch.
        val backing = colors.surfaceInstrument.copy(alpha = 0.72f)
        Box(Modifier.matchParentSize().clearAndSetSemantics {}) {
            boxes.forEach { (mark, box) ->
                val hue = GooseCompoundColors.forCompound(mark.compoundId, colors)
                Text(
                    mark.text,
                    Modifier.offset { IntOffset(box.left.roundToInt(), box.top.roundToInt()) }.background(backing, SpineShapes.Hairline),
                    style = style.copy(color = LegibleInk.ink(hue, colors.surfaceInstrument)),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
