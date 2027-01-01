package com.noop.ui.goose.SpacetimeRenderTests

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseBottomDockScrim
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.instruments.drawPhosphorPath
import com.noop.ui.designsystem.instruments.polylinePath
import com.noop.ui.presenter.GooseDoor
import kotlin.math.exp
import kotlin.math.roundToInt

/** Real floating frosted Slava dock matching `GooseShellHosts.kt` (zero Unicode tab glyphs!). */
@Composable
internal fun RealSlavaDockFooter(selectedDoor: GooseDoor, showCaptureOrb: Boolean) {
    val doors = GooseDoor.entries.map { door ->
        BarMode.Door(BarMode.Destination.valueOf(door.name), Action(door.name, door.label))
    }
    val capture = if (showCaptureOrb) Action("capture", "Log") else null
    Box(Modifier.fillMaxWidth()) {
        GooseBottomDockScrim(Modifier.align(Alignment.BottomCenter))
        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp)) {
            GooseBar(BarMode.Dock(doors, selectedDoor.name, capture), null, {}, {}, send = {})
        }
    }
}

/** Real detail-screen frame with `<` back button via `GooseBar(BarMode.Top(back = ...))`. */
@Composable
internal fun RealDetailScreenFrame(
    titleLead: String,
    titleMain: String,
    trailing: @Composable () -> Unit = {},
    body: @Composable () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxSize().background(tokens.surfaceVoid)) {
        Box(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = 8.dp)) {
            GooseBar(
                mode = BarMode.Top(back = Action("back", "Back")),
                title = Core14Type.Title(titleLead, titleMain, 22, maxLines = 1, softWrap = false),
                leading = {},
                trailing = trailing,
                send = {},
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = GooseSpacing.PageEdge),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            body()
        }
    }
}

/** Real root-tab frame with floating Slava `GooseBar(BarMode.Dock)` + optional `+` orb. */
@Composable
internal fun RealRootTabFrame(
    selectedDoor: GooseDoor,
    showCaptureOrb: Boolean,
    body: @Composable ColumnScope.() -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(Modifier.fillMaxSize().background(tokens.surfaceVoid)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 10.dp, bottom = 78.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            body()
        }
        Box(Modifier.align(Alignment.BottomCenter)) {
            RealSlavaDockFooter(selectedDoor = selectedDoor, showCaptureOrb = showCaptureOrb)
        }
    }
}

/** Generates a normalized Gaussian KDE curve over `[minX, maxX]` from sample mean/sd for authentic rendering. */
internal fun gaussianKdeCurve(
    mean: Float,
    sd: Float,
    minX: Float,
    maxX: Float,
    steps: Int = 64,
): List<Pair<Float, Float>> = (0 until steps).map { i ->
    val x = minX + (maxX - minX) * (i / (steps - 1f))
    val z = (x - mean) / sd
    x to exp(-0.5f * z * z)
}

/** Full-night hypnogram ribbon with proportional stage blocks (sums to exact 7h 25m asleep + 30m awake = 7h 55m). */
@Composable
internal fun FullNightHypnogram(
    segments: List<Triple<Float, Float, String>>,
    hrSeries: List<Pair<Float, Float>>,
    totalMinutes: Float,
    startLabel: String,
    midLabel: String,
    endLabel: String,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    Core21GraphWell(Modifier.fillMaxWidth().height(190.dp), recessed = true) {
        Column(Modifier.fillMaxSize()) {
            Canvas(Modifier.fillMaxWidth().weight(1f)) {
                val padL = 12.dp.toPx()
                val padR = 36.dp.toPx()
                val padT = 20.dp.toPx()
                val padB = 22.dp.toPx()
                val pw = (size.width - padL - padR).coerceAtLeast(1f)
                val hrH = 74.dp.toPx()
                val stageY = padT + hrH + 14.dp.toPx()
                val stageH = 28.dp.toPx()

                fun xOf(min: Float) = padL + (min.coerceIn(0f, totalMinutes) / totalMinutes) * pw
                val minHr = 44f
                val maxHr = 78f
                fun yHr(bpm: Float) = padT + hrH - ((bpm - minHr) / (maxHr - minHr)).coerceIn(0f, 1f) * hrH

                val unitL = measurer.measure("bpm", GooseType.Coordinate.copy(color = tokens.coreInkTertiary), softWrap = false)
                drawText(unitL, topLeft = Offset(size.width - padR + 5.dp.toPx(), 2.dp.toPx()))
                listOf(45, 60, 75).forEach { bpm ->
                    val y = yHr(bpm.toFloat())
                    drawLine(tokens.borderGraticuleFaint, Offset(padL, y), Offset(size.width - padR, y), 0.75.dp.toPx())
                    val l = measurer.measure("$bpm", GooseType.Coordinate.copy(color = tokens.coreInkTertiary), softWrap = false)
                    drawText(l, topLeft = Offset(size.width - padR + 5.dp.toPx(), y - l.size.height / 2f))
                }
                if (hrSeries.size >= 2) {
                    val pts = hrSeries.map { (m, b) -> Offset(xOf(m), yHr(b)) }
                    drawPhosphorPath(polylinePath(pts), tokens.sigOxygen, coreWidthPx = 1.5.dp.toPx(), haloWidthPx = 3.5.dp.toPx(), tightGlowWidthPx = 2.2.dp.toPx())
                }
                segments.forEach { (s, e, name) ->
                    val sx = xOf(s)
                    val sw = (xOf(e) - sx).coerceAtLeast(2.dp.toPx())
                    val col = when (name) {
                        "Awake" -> tokens.stageAwake
                        "REM" -> tokens.sigOxygen
                        "Deep" -> tokens.sigSleep
                        else -> tokens.sigSilver.copy(alpha = 0.55f)
                    }
                    val blockTop = when (name) {
                        "Awake" -> stageY
                        "REM" -> stageY + 6.dp.toPx()
                        "Light" -> stageY + 12.dp.toPx()
                        else -> stageY + 16.dp.toPx()
                    }
                    val blockH = (stageY + stageH - blockTop).coerceAtLeast(8.dp.toPx())
                    drawRoundRect(col.copy(alpha = 0.80f), Offset(sx, blockTop), Size(sw, blockH), CornerRadius(3.dp.toPx()))
                }
                val axisY = size.height - 17.dp.toPx()
                listOf(0f to startLabel, totalMinutes / 2f to midLabel, totalMinutes to endLabel).forEach { (m, lbl) ->
                    val l = measurer.measure(lbl, GooseType.Coordinate.copy(color = tokens.coreInkTertiary), softWrap = false)
                    val tx = when (m) {
                        0f -> padL
                        totalMinutes -> (size.width - padR - l.size.width).coerceAtLeast(padL)
                        else -> xOf(m) - l.size.width / 2f
                    }
                    drawText(l, topLeft = Offset(tx, axisY))
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(
                    "Awake" to tokens.stageAwake,
                    "REM" to tokens.sigOxygen,
                    "Light" to tokens.sigSilver.copy(alpha = 0.72f),
                    "Deep" to tokens.sigSleep,
                ).forEach { (label, col) ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(7.dp).clip(RoundedCornerShape(2.dp)).background(col))
                        CoreText(label, role = GooseType.Coordinate, color = tokens.contentSecondary)
                    }
                }
            }
        }
    }
}

/** Compact stage legend tile with matching color swatch and duration. */
@Composable
internal fun SleepStageBreakdownRow(label: String, duration: String, share: Float, color: Color) {
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(color))
                CoreText(label, role = GooseType.TabularSmall, color = color, weight = FontWeight.Medium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CoreText(duration, role = GooseType.TabularSmall, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                CoreText("${(share * 100f).roundToInt()}%", role = GooseType.Coordinate, color = tokens.contentTertiary)
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(tokens.coreRecess)
                .border(0.5.dp, tokens.borderGraticuleFaint, RoundedCornerShape(3.dp)),
        ) {
            Box(Modifier.fillMaxWidth(share.coerceIn(0.02f, 1f)).height(6.dp).background(color.copy(alpha = 0.85f)))
        }
    }
}
