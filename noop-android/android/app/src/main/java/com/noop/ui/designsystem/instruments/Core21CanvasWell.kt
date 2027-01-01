package com.noop.ui.designsystem.instruments

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.Send
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Slot
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash

/** Core-14 primitives and instruments still mounted by the app. */
object Core21InstrumentRegistry {
    val core14: List<String> = listOf(
        "GooseSurface", "GooseNumeral", "GooseOrb", "GoosePill", "GooseRow", "GooseField",
        "GooseScale", "GooseMeter", "GoosePlot", "GooseBar", "GooseScreen", "GooseSheet",
        "GooseState", "GooseWidget",
    )
    val instruments: List<String> = listOf(
        "GoosePhosphorRiver",
        "GooseTrendLaneView",
        "GooseAlignedNightsPlot",
        "GooseBeatLoomPlot",
        "GooseProtocolInstruments",
        "GooseCausalPlot",
    )
    val all: List<String> get() = core14 + instruments
}

/**
 * Full-bleed or framed obsidian glass well (`#06080C` / `#040507`) for Core-21 instruments.
 * Nested cleanly inside Slava slabs with zero outer specular rim clutter.
 */
@Composable
fun Core21GraphWell(
    modifier: Modifier = Modifier,
    fullBleed: Boolean = false,
    recessed: Boolean = true,
    accentBorder: Color? = null,
    content: Slot,
) {
    val tokens = GooseTheme.tokens
    val fill = if (recessed) tokens.coreRecess else tokens.surfaceGraphCanvas
    val borderColor = accentBorder ?: tokens.borderGraticuleFaint
    val shape = if (fullBleed) RoundedCornerShape(0.dp) else RoundedCornerShape(GooseRadius.coreField)
    Box(
        modifier = modifier
            .clip(shape)
            .background(fill)
            .then(
                if (fullBleed) Modifier else Modifier.border(GooseSpacing.SurfaceHairlineWidth, borderColor, shape),
            ),
        content = { content() },
    )
}

/** Draws a crisp diagonal hatch across an unmeasured gap region; never bridges missing readings. */
internal fun DrawScope.drawDiagonalHatch(
    topLeft: Offset,
    rectSize: Size,
    strokeColor: Color,
    backgroundColor: Color,
    stepPx: Float = 6.dp.toPx(),
) {
    if (rectSize.width <= 0f || rectSize.height <= 0f || stepPx <= 1f) return
    val right = topLeft.x + rectSize.width
    val bottom = topLeft.y + rectSize.height
    clipRect(left = topLeft.x, top = topLeft.y, right = right, bottom = bottom) {
        drawRect(color = backgroundColor, topLeft = topLeft, size = rectSize)
        var x = topLeft.x - rectSize.height
        while (x <= right + rectSize.height) {
            drawLine(
                color = strokeColor,
                start = Offset(x, bottom),
                end = Offset(x + rectSize.height, topLeft.y),
                strokeWidth = 1.dp.toPx(),
            )
            x += stepPx
        }
    }
}

/**
 * Dual-pass luminous phosphor stroke over obsidian glass: wide halo + tight glow + crisp core filament. Old plots only: a new
 * one calls `drawGlowingCurve`, which blurs.
 */
internal fun DrawScope.drawPhosphorPath(
    path: Path,
    color: Color,
    coreWidthPx: Float = 1.8.dp.toPx(),
    haloWidthPx: Float = 7.dp.toPx(),
    tightGlowWidthPx: Float = 3.4.dp.toPx(),
) {
    drawPath(
        path = path,
        color = color.copy(alpha = 0.14f),
        style = Stroke(width = haloWidthPx, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
    drawPath(
        path = path,
        color = color.copy(alpha = 0.34f),
        style = Stroke(width = tightGlowWidthPx, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
    drawPath(
        path = path,
        color = color,
        style = Stroke(width = coreWidthPx, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

/** Vertical luminous shaft for `now` crimson playhead or `bed` melatonin marker. */
internal fun DrawScope.drawVerticalShaft(
    x: Float,
    topY: Float,
    bottomY: Float,
    color: Color,
    dashed: Boolean = false,
) {
    if (bottomY <= topY) return
    drawLine(
        color = color.copy(alpha = 0.24f),
        start = Offset(x, topY),
        end = Offset(x, bottomY),
        strokeWidth = 4.dp.toPx(),
        cap = StrokeCap.Round,
    )
    val dash = if (dashed) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())) else null
    drawLine(
        color = color,
        start = Offset(x, topY),
        end = Offset(x, bottomY),
        strokeWidth = 1.3.dp.toPx(),
        pathEffect = dash,
        cap = StrokeCap.Round,
    )
}

/** Builds contiguous path segments broken cleanly at every `null` or non-finite Y coordinate. */
internal fun buildHonestSegments(points: List<Pair<Float, Float?>>): List<List<Offset>> {
    val segments = mutableListOf<List<Offset>>()
    var current = mutableListOf<Offset>()
    for ((x, y) in points) {
        if (y == null || !x.isFinite() || !y.isFinite()) {
            if (current.isNotEmpty()) {
                segments.add(current)
                current = mutableListOf()
            }
        } else {
            current.add(Offset(x, y))
        }
    }
    if (current.isNotEmpty()) segments.add(current)
    return segments
}

internal fun polylinePath(points: List<Offset>): Path = Path().apply {
    if (points.isEmpty()) return@apply
    moveTo(points[0].x, points[0].y)
    for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
}

internal fun GooseTokens.hatchStrokeColor(): Color = coreInkTertiary.copy(alpha = 0.44f)
internal fun GooseTokens.hatchBgColor(): Color = coreInkTertiary.copy(alpha = 0.08f)

/** Immutable spec for an L2.5 single-header refusal state (e.g. expired vial lot guard). */
@Immutable
data class RefusalSheetSpec(
    val statusEyebrow: String,
    val elapsedLabel: String,
    val entityId: String,
    val detail: String,
    val remainingLabel: String,
    val remainingFraction: Float,
    val flagsText: String,
    val replacementTitle: String,
    val replacementMeta: String,
    val caliperSummary: String,
    val cancelLabel: String = "Cancel",
    val primaryActionLabel: String = "Switch to active lot",
    val primaryActionId: String = "switch_active_lot",
)

/** Single-header refusal body composed inside [com.noop.ui.designsystem.GooseSheet] (zero cartoon bottle SVGs). */
@Composable
fun GooseRefusalSheetBody(
    spec: RefusalSheetSpec,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        GooseSurface(Tier.Slab, Wash.Active(Signal.Danger), cornerMark = false) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(spec.statusEyebrow, style = GooseType.AxisTabular.copy(color = tokens.sigDanger))
                    Text(spec.elapsedLabel, style = GooseType.AxisTabular.copy(color = tokens.coreMeta))
                }
                Text(spec.entityId, style = GooseType.DiagnosticsMono.copy(color = tokens.contentPrimary))
                Text(spec.detail, style = GooseType.Caption.copy(color = tokens.coreMeta))
            }
        }
        Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Remaining balance", style = GooseType.Caption.copy(color = tokens.coreMeta))
                    Text(spec.remainingLabel, style = GooseType.DiagnosticsMono.copy(color = tokens.contentPrimary))
                }
                val f = spec.remainingFraction.coerceIn(0f, 1f)
                Box(Modifier.fillMaxWidth().height(GooseSpacing.S4).clip(RoundedCornerShape(GooseRadius.coreField)).background(tokens.coreSwitchWell)) {
                    Box(Modifier.fillMaxWidth(f).height(GooseSpacing.S4).background(tokens.sigDanger))
                }
                Text(spec.flagsText, style = GooseType.AxisTabular.copy(color = tokens.coreInkTertiary))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("ACTIVE REPLACEMENT", style = GooseType.AxisTabular.copy(color = tokens.coreInkTertiary))
                Text(spec.replacementTitle, style = GooseType.DiagnosticsMono.copy(color = tokens.sigMint))
                Text(spec.replacementMeta, style = GooseType.Caption.copy(color = tokens.coreMeta))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp), horizontalAlignment = Alignment.End) {
                Text("DRAW CALIPER", style = GooseType.AxisTabular.copy(color = tokens.coreInkTertiary))
                Text(spec.caliperSummary, style = GooseType.DiagnosticsMono.copy(color = tokens.contentPrimary))
            }
        }
    }
}

/** Fixed footer for L2.5 refusal sheet: Cancel + primary switch CTA. */
@Composable
fun GooseRefusalSheetFooter(
    spec: RefusalSheetSpec,
    modifier: Modifier = Modifier,
    send: Send,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            GoosePill(
                PillSpec(PillSpec.Kind.Glass, listOf(Action("refusal_cancel", spec.cancelLabel)), command = Event.Command.Dismiss),
                send = send,
            )
        }
        Box(Modifier.weight(1f)) {
            GoosePill(
                PillSpec(PillSpec.Kind.Primary, listOf(Action(spec.primaryActionId, spec.primaryActionLabel)), command = Event.Command.Activate),
                send = send,
            )
        }
    }
}
