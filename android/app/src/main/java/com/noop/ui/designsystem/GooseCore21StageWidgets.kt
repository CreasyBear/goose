package com.noop.ui.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.components.GoosePlotLabels
import kotlin.math.abs
import kotlin.math.roundToInt

/** Stage span for [GooseSleepHypnogramCanvas]. */
data class SleepHypnoSpan(val startFraction: Float, val endFraction: Float, val tier: Int)

/** Pure Core-21 4-tier hypnogram with white HR overlay and yellow nadir dot. */
@Composable
fun GooseSleepHypnogramCanvas(
    spans: List<SleepHypnoSpan>,
    hrRunsBpm: List<List<Pair<Float, Float>>>,
    hrLo: Float,
    hrHi: Float,
    hrTicks: List<Int>,
    lowestPoint: Pair<Float, Float>?,
    activeFraction: Float?,
    startLabel: String,
    endLabel: String,
    onScrubFraction: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val wellShape = RoundedCornerShape(GooseRadius.coreField)
    val scrubMod = Modifier
        .pointerInput(startLabel, endLabel) {
            detectTapGestures { pos ->
                val padL = 42.dp.toPx(); val padR = 26.dp.toPx()
                val f = ((pos.x - padL) / (size.width - padL - padR).coerceAtLeast(1f)).coerceIn(0f, 1f)
                onScrubFraction(f)
            }
        }
        .pointerInput(startLabel, endLabel) {
            detectHorizontalDragGestures { change, _ ->
                change.consume()
                val padL = 42.dp.toPx(); val padR = 26.dp.toPx()
                val f = ((change.position.x - padL) / (size.width - padL - padR).coerceAtLeast(1f)).coerceIn(0f, 1f)
                onScrubFraction(f)
            }
        }
    Box(
        modifier
            .clip(wellShape)
            .background(tokens.coreRecess)
            .border(GooseSpacing.SurfaceHairlineWidth, tokens.borderGraticuleFaint, wellShape)
            .clearAndSetSemantics { contentDescription = "Sleep stages hypnogram with heart rate overlay" }
            .then(scrubMod),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val padL = 44.dp.toPx()
            val padR = 26.dp.toPx()
            val padT = 10.dp.toPx()
            val padB = 22.dp.toPx()
            val pw = (size.width - padL - padR).coerceAtLeast(1f)
            val ph = (size.height - padT - padB).coerceAtLeast(40f)
            val rowH = ph / 4f
            fun xOf(f: Float) = padL + f.coerceIn(0f, 1f) * pw
            fun yCenterOf(row: Int) = padT + (row + 0.5f) * rowH

            listOf(
                Triple(0, "Awake", tokens.stageAwake),
                Triple(1, "REM", tokens.sigOxygen),
                Triple(2, "Light", tokens.sigSleep),
                Triple(3, "Deep", tokens.stageDeep),
            ).forEach { (row, label, _) ->
                val y = yCenterOf(row)
                drawLine(tokens.borderGraticuleFaint.copy(alpha = 0.25f), Offset(padL, y), Offset(padL + pw, y), 0.7.dp.toPx())
                val tl = measurer.measure(label, GooseType.AxisTabular.copy(color = tokens.coreMeta), softWrap = false)
                drawText(tl, topLeft = Offset((padL - tl.size.width - 6.dp.toPx()).coerceAtLeast(4.dp.toPx()), y - tl.size.height * 0.5f))
            }
            val spanHr = (hrHi - hrLo).coerceAtLeast(1f)
            hrTicks.forEach { bpm ->
                val y = padT + ph - ((bpm - hrLo) / spanHr).coerceIn(0f, 1f) * ph
                val tl = measurer.measure(bpm.toString(), GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
                drawText(tl, topLeft = Offset(padL + pw + 5.dp.toPx(), y - tl.size.height * 0.5f))
            }
            spans.forEach { span ->
                val col = when (span.tier) {
                    0 -> tokens.stageAwake
                    1 -> tokens.sigOxygen
                    2 -> tokens.sigSleep
                    3 -> tokens.stageDeep
                    else -> return@forEach
                }
                val sx = xOf(span.startFraction)
                val sw = (xOf(span.endFraction) - sx).coerceAtLeast(2.dp.toPx())
                val bh = (rowH * 0.76f).coerceAtLeast(8.dp.toPx())
                drawRoundRect(col.copy(alpha = 0.90f), Offset(sx, yCenterOf(span.tier) - bh * 0.5f), Size(sw, bh), CornerRadius(3.dp.toPx()))
            }
            hrRunsBpm.forEach { run ->
                if (run.size < 2) return@forEach
                val path = Path()
                run.forEachIndexed { idx, (f, bpm) ->
                    val px = xOf(f)
                    val py = padT + ph - ((bpm - hrLo) / spanHr).coerceIn(0f, 1f) * ph
                    if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                drawPath(path, tokens.contentPrimary, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            lowestPoint?.let { (f, bpm) ->
                val pt = Offset(xOf(f), padT + ph - ((bpm - hrLo) / spanHr).coerceIn(0f, 1f) * ph)
                drawCircle(tokens.sigYellow.copy(alpha = 0.30f), radius = 10.dp.toPx(), center = pt)
                drawCircle(tokens.sigYellow, radius = 6.dp.toPx(), center = pt)
                drawCircle(tokens.coreRecess, radius = 3.dp.toPx(), center = pt)
            }
            activeFraction?.let { f ->
                val sx = xOf(f)
                drawLine(tokens.sigCrimson, Offset(sx, padT), Offset(sx, padT + ph), strokeWidth = 1.4.dp.toPx())
            }
            val startLbl = measurer.measure(startLabel, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
            val endLbl = measurer.measure(endLabel, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
            drawText(startLbl, topLeft = Offset(padL, padT + ph + 4.dp.toPx()))
            drawText(endLbl, topLeft = Offset((padL + pw - endLbl.size.width).coerceAtLeast(padL), padT + ph + 4.dp.toPx()))
        }
    }
}

/** 270° radial recovery gauge with perimeter ticks, glowing arc, knob, and dot-matrix `%`. */
@Composable
fun GooseRecoveryGaugeRing(
    score: Int?,
    isNightOpen: Boolean,
    selectedDateLabel: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val gaugeColor = when {
        score == null -> tokens.coreInkTertiary
        score >= 67 -> tokens.sigMint
        score >= 34 -> tokens.signalRecoveryMid
        else -> tokens.signalRecoveryLow
    }
    val bandLabel = when {
        score == null -> null
        score >= 67 -> "Optimal"
        score >= 34 -> "Moderate"
        else -> "Low"
    }
    val spokenScore = if (score != null) "Recovery $score%${bandLabel?.let { " $it" }.orEmpty()}" else "Recovery unavailable"
    Box(modifier.semantics { contentDescription = spokenScore }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val side = minOf(size.width, size.height)
            val cx = size.width * 0.5f
            val cy = size.height * 0.54f
            val rTrack = side * 0.39f
            val rTickOuter = side * 0.48f
            val startDeg = 135f
            val totalSweep = 270f
            for (i in 0..50) {
                val deg = startDeg + totalSweep * (i / 50f)
                val rad = Math.toRadians(deg.toDouble())
                val isMajor = i % 25 == 0
                val isMid = i % 5 == 0
                val len = (if (isMajor) 10f else if (isMid) 6f else 4f).dp.toPx()
                val col = if (isMajor) tokens.contentPrimary.copy(alpha = 0.72f) else tokens.coreInkTertiary.copy(alpha = 0.35f)
                drawLine(
                    col,
                    Offset(cx + (rTickOuter * kotlin.math.cos(rad)).toFloat(), cy + (rTickOuter * kotlin.math.sin(rad)).toFloat()),
                    Offset(cx + ((rTickOuter - len) * kotlin.math.cos(rad)).toFloat(), cy + ((rTickOuter - len) * kotlin.math.sin(rad)).toFloat()),
                    strokeWidth = (if (isMajor) 1.6f else 0.9f).dp.toPx(),
                )
            }
            val tl = Offset(cx - rTrack, cy - rTrack)
            val sz = Size(rTrack * 2f, rTrack * 2f)
            drawArc(tokens.borderGraticuleFaint, startDeg, totalSweep, false, tl, sz, style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
            if (score != null) {
                val sweep = totalSweep * (score.coerceIn(0, 100) / 100f)
                drawArc(gaugeColor.copy(alpha = 0.22f), startDeg, sweep, false, tl, sz, style = Stroke(12.dp.toPx(), cap = StrokeCap.Round))
                drawArc(gaugeColor.copy(alpha = 0.42f), startDeg, sweep, false, tl, sz, style = Stroke(7.dp.toPx(), cap = StrokeCap.Round))
                drawArc(gaugeColor, startDeg, sweep, false, tl, sz, style = Stroke(3.6.dp.toPx(), cap = StrokeCap.Round))
                val endRad = Math.toRadians((startDeg + sweep).toDouble())
                val knob = Offset(cx + (rTrack * kotlin.math.cos(endRad)).toFloat(), cy + (rTrack * kotlin.math.sin(endRad)).toFloat())
                drawCircle(tokens.coreRecess, radius = 6.dp.toPx(), center = knob)
                drawCircle(tokens.contentPrimary, radius = 5.dp.toPx(), center = knob, style = Stroke(2.dp.toPx()))
                drawCircle(gaugeColor, radius = 2.6.dp.toPx(), center = knob)
            }
            listOf(0f to "0", 0.5f to "50", 1f to "100").forEach { (f, txt) ->
                val rad = Math.toRadians((startDeg + totalSweep * f).toDouble())
                val lr = rTrack - 18.dp.toPx()
                val tlText = measurer.measure(txt, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
                drawText(tlText, topLeft = Offset(cx + (lr * kotlin.math.cos(rad)).toFloat() - tlText.size.width * 0.5f, cy + (lr * kotlin.math.sin(rad)).toFloat() - tlText.size.height * 0.5f))
            }
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.padding(bottom = 4.dp),
        ) {
            GooseDotMatrixText(
                text = score?.let { "$it%" } ?: "\u2014",
                style = GooseType.HeroTile,
                color = gaugeColor,
                semanticText = score?.let { "Recovery $it percent" } ?: "Recovery pending",
            )
            CoreText(
                text = if (isNightOpen) "SETTLING" else "RECOVERY",
                size = 10,
                color = tokens.coreMeta,
                mono = true,
            )
            bandLabel?.let { lbl ->
                CoreText(lbl, size = 11, color = gaugeColor, weight = FontWeight.SemiBold, mono = true)
            }
            CoreText(selectedDateLabel, size = 10, color = tokens.coreInkTertiary, mono = true)
        }
    }
}

/** 7-night recovery bar card with rounded colored bars and hollow `open` day placeholder. */
@Composable
fun GooseSevenNightBars(
    dayLetters: List<String>,
    scores: List<Int?>,
    scoredCount: Int,
    avgScore: Int?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    GooseSurface(Tier.Slab, Wash.None, false, modifier.goosePressable(onClick = onClick)) {
        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                CoreText("7-Night Recovery", size = 15, weight = FontWeight.SemiBold, color = tokens.contentPrimary)
                CoreText("$scoredCount scored \u00B7 avg ${avgScore?.let { "$it%" } ?: "\u2014"}", size = 11, color = tokens.coreMeta, mono = true)
            }
            Row(Modifier.fillMaxWidth().height(88.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
                dayLetters.forEachIndexed { idx, dayLetter ->
                    val s = scores.getOrNull(idx)
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (s != null) {
                            CoreText(s.toString(), size = 10, color = tokens.coreMeta, mono = true)
                            val barColor = when {
                                s >= 67 -> tokens.sigMint.copy(alpha = 0.85f)
                                s >= 34 -> tokens.signalRecoveryMid.copy(alpha = 0.82f)
                                else -> tokens.signalRecoveryLow.copy(alpha = 0.82f)
                            }
                            val barH = (18f + (s.coerceIn(0, 100) / 100f) * 32f).dp
                            Box(Modifier.fillMaxWidth().height(barH).clip(RoundedCornerShape(6.dp)).background(barColor))
                        } else {
                            CoreText(" ", size = 10, mono = true)
                            Box(
                                Modifier.fillMaxWidth().height(34.dp).clip(RoundedCornerShape(6.dp))
                                    .border(1.dp, tokens.coreInkTertiary.copy(alpha = 0.4f), RoundedCornerShape(6.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                CoreText("open", size = 9, color = tokens.coreInkTertiary, mono = true)
                            }
                        }
                        CoreText(dayLetter, size = 10, color = tokens.coreInkTertiary, mono = true)
                    }
                }
            }
        }
    }
}

/** Compact Fed-State PK Exposure Bridge sparkline well with meal stems and hatched off-wrist gap. */
@Composable
fun GooseFedStateBridgeWell(
    mealDots: List<Pair<Float, String>>,
    caffeineCurve: List<Pair<Float, Float>>,
    ethanolCurve: List<Pair<Float, Float>>,
    playheadFrac: Float,
    gapLabel: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val cafColor = tokens.sigCaffeine
    val etohColor = tokens.sigSleep
    val mintColor = tokens.sigMint
    val crimsonColor = tokens.sigCrimson
    val hatchStroke = tokens.coreInkTertiary.copy(alpha = 0.38f)
    val hatchBg = tokens.coreInkTertiary.copy(alpha = 0.10f)
    val baselineColor = tokens.borderGraticuleFaint
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        Core21GraphWell(modifier = Modifier.fillMaxWidth(), recessed = true) {
            Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp, start = 8.dp, end = 8.dp)) {
                Canvas(modifier = Modifier.fillMaxWidth().height(40.dp)) {
                    val w = size.width; val h = size.height
                    val padX = 4.dp.toPx()
                    val plotW = (w - padX * 2f).coerceAtLeast(1f)
                    val baseY = h - 4.dp.toPx(); val topY = 8.dp.toPx()
                    val curveH = (baseY - topY).coerceAtLeast(1f)
                    val needleX = padX + plotW * playheadFrac
                    drawLine(baselineColor, Offset(padX, baseY), Offset(w - padX, baseY), strokeWidth = 1.dp.toPx())
                    val gapLeft = needleX; val gapRight = w - padX
                    if (gapRight > gapLeft) {
                        clipRect(left = gapLeft, top = topY - 2.dp.toPx(), right = gapRight, bottom = baseY) {
                            drawRect(hatchBg, Offset(gapLeft, topY - 2.dp.toPx()), Size(gapRight - gapLeft, baseY - (topY - 2.dp.toPx())))
                            val stepPx = 5.dp.toPx()
                            var x = gapLeft - h
                            while (x <= gapRight + h) {
                                drawLine(hatchStroke, Offset(x, baseY), Offset(x + h, topY - 2.dp.toPx()), strokeWidth = 1.dp.toPx())
                                x += stepPx
                            }
                        }
                    }
                    fun drawCurve(points: List<Pair<Float, Float>>, color: Color, strokeDp: Float) {
                        val clamped = points.filter { (t, _) -> t <= playheadFrac + 0.005f }
                        if (clamped.size < 2) return
                        val path = Path().apply {
                            clamped.forEachIndexed { idx, (t, y) ->
                                val px = padX + plotW * t.coerceIn(0f, playheadFrac)
                                val py = baseY - y.coerceIn(0f, 1f) * curveH
                                if (idx == 0) moveTo(px, py) else lineTo(px, py)
                            }
                        }
                        drawPath(path, color = color, style = Stroke(width = strokeDp.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                    if (caffeineCurve.isNotEmpty()) drawCurve(caffeineCurve, cafColor, 1.5f)
                    if (ethanolCurve.isNotEmpty()) drawCurve(ethanolCurve, etohColor.copy(alpha = 0.9f), 1.4f)
                    mealDots.forEach { (frac, _) ->
                        val mx = padX + plotW * frac
                        drawRoundRect(mintColor, Offset(mx - 1.dp.toPx(), baseY - 6.dp.toPx()), Size(2.dp.toPx(), 6.dp.toPx()), CornerRadius(1.dp.toPx(), 1.dp.toPx()))
                        drawCircle(mintColor, radius = 2.6.dp.toPx(), center = Offset(mx, 4.dp.toPx()))
                    }
                    drawLine(crimsonColor, Offset(needleX, 0f), Offset(needleX, baseY), strokeWidth = 1.2.dp.toPx())
                }
                Row(modifier = Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    val shownClocks = mealDots.take(4).map { it.second }
                    if (shownClocks.isEmpty()) {
                        CoreText("No meals logged", role = GooseType.AxisTabular, color = tokens.coreInkTertiary, maxLines = 1)
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                            shownClocks.forEach { clk -> CoreText(clk, role = GooseType.AxisTabular, color = tokens.coreInkTertiary, maxLines = 1) }
                        }
                    }
                    CoreText("Now", role = GooseType.AxisTabular, color = crimsonColor, maxLines = 1)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            GooseDot(mintColor, size = 5.dp)
            CoreText("Meal logged · $gapLabel", role = GooseType.AxisTabular, color = tokens.coreInkTertiary, maxLines = 1)
        }
    }
}

/** Sleep segment tuple for [GooseTimeline36hPlot]. */
data class Timeline36hSleepSeg(val startFraction: Float, val endFraction: Float, val tier: Int)

/** Exposure lane tuple for [GooseTimeline36hPlot]. */
data class Timeline36hPkTrack(val label: String, val color: Color, val samples: FloatArray)

/** Synchronized 3-lane Core-21 36h timeline canvas (`Heart rate`, `Sleep stages`, `Exposure`). */
@Composable
fun GooseTimeline36hPlot(
    hrRuns: List<List<Pair<Float, Float>>>,
    sleepSegments: List<Timeline36hSleepSeg>,
    pkTracks: List<Timeline36hPkTrack>,
    nowFraction: Float,
    nowClockLabel: String,
    bedFraction: Float,
    bedClockLabel: String,
    bedBadgeLabel: String,
    gapStartFraction: Float?,
    gapEndFraction: Float?,
    gapMinutes: Int,
    axisTicks: List<Pair<Float, String>>,
    scrubFraction: Float?,
    onScrubFraction: (Float?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val scrub by rememberUpdatedState(onScrubFraction)
    val density = LocalDensity.current
    fun label(text: String, color: Color) =
        measurer.measure(text, GooseType.AxisTabular.copy(color = color), softWrap = false)
    val stages = listOf(label("Awake", tokens.stageAwake), label("REM", tokens.sigOxygen),
        label("Light", tokens.sigSleep), label("Deep", tokens.stageDeep))
    val hrTitle = label("Heart rate · bpm", tokens.contentPrimary)
    val sleepTitle = label("Sleep stages · Ref", tokens.sigSleep)
    val exposure = if (pkTracks.isEmpty()) label("Exposure · no doses", tokens.coreInkTertiary)
        else label("On board", tokens.contentPrimary)
    val validHr = hrRuns.flatten().map { it.second }.filter { it.isFinite() && it > 0f }
    val hrMin = validHr.minOrNull()?.let { (it - 8f).coerceAtLeast(35f) } ?: 45f
    val hrMax = validHr.maxOrNull()?.let { (it + 8f).coerceAtLeast(hrMin + 40f) } ?: 155f
    val bpmLabels = listOf(hrMax, (hrMin + hrMax) * 0.5f, hrMin).map {
        label(it.roundToInt().toString(), tokens.coreInkTertiary)
    }
    Core21GraphWell(
        modifier = modifier.clearAndSetSemantics {
            contentDescription = "36-hour timeline with heart rate, sleep stages, and caffeine lanes. Now $nowClockLabel. $bedBadgeLabel."
        },
        fullBleed = false,
        recessed = true,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = constraints.maxWidth.toFloat()
            val px = density.density
            val padL = maxOf(42 * px, stages.maxOf { it.size.width } + 10 * px)
            val padR = maxOf(34 * px, bpmLabels.maxOf { it.size.width } + 9 * px)
            val pw = (width - padL - padR).coerceAtLeast(1f)
            fun xOf(frac: Float) = padL + frac.coerceIn(0f, 1f) * pw
            fun fraction(x: Float) = ((x - padL) / pw).coerceIn(0f, 1f)
            val showBed = bedFraction in 0f..1f
            val guideXs = if (showBed) listOf(xOf(nowFraction), xOf(bedFraction)) else listOf(xOf(nowFraction))
            val guideColors = listOf(tokens.sigCrimson, tokens.sigMelatonin)
            val badges = listOfNotNull(
                measurer.measure("NOW $nowClockLabel", GooseType.AxisTabular.copy(color = tokens.sigCrimson, fontWeight = FontWeight.Bold), softWrap = false),
                if (showBed) measurer.measure(
                    bedBadgeLabel, GooseType.AxisTabular.copy(color = tokens.sigMelatonin, fontWeight = FontWeight.Medium), softWrap = false,
                ) else null,
            )
            val widths = badges.map { it.size.width + 12 * px }
            val badgeHeight = badges.maxOf { it.size.height } + 4 * px
            val placement = GoosePlotLabels.topLine(width, 6 * px, 4 * px, 0f, guideXs, widths)
            val padT = 12 * px + placement.rows * (badgeHeight + 4 * px)
            val ticks = axisTicks.map { label(it.second, tokens.coreInkTertiary) }
            val padB = 8 * px + (ticks.maxOfOrNull { it.size.height } ?: 0)
            // Reserve the measured type first. The four rows then grow with the system font.
            val tickHeight = bpmLabels.maxOf { it.size.height }
            val hrTop = padT + hrTitle.size.height + tickHeight / 2f + 4 * px
            val hrBottom = hrTop + maxOf(64 * px, 2 * tickHeight + 8 * px)
            val sleepTitleY = hrBottom + tickHeight / 2f + 4 * px
            val stageTop = sleepTitleY + sleepTitle.size.height + 2 * px
            val tierH = stages.maxOf { it.size.height } + 2 * px
            val stageBottom = stageTop + stages.size * tierH + 12 * px
            val cafTop = stageBottom + exposure.size.height + 6 * px
            val cafBottom = cafTop + 60 * px
            val plotBottom = cafBottom + 4 * px
            val height = with(density) { (plotBottom + padB).toDp() }
            Canvas(Modifier.fillMaxWidth().height(height)
                .pointerInput(padL, pw) { detectTapGestures { scrub(fraction(it.x)) } }
                .pointerInput(padL, pw) {
                    detectHorizontalDragGestures(onDragEnd = { scrub(null) }, onDragCancel = { scrub(null) }) { change, _ ->
                        change.consume()
                        scrub(fraction(change.position.x))
                    }
                }
            ) {
                listOf(0.0f, 0.5f, 1.0f).forEach { t ->
                    val y = hrTop + (hrBottom - hrTop) * t
                    drawLine(tokens.borderGraticuleFaint.copy(alpha = 0.35f), Offset(padL, y), Offset(padL + pw, y), 0.7.dp.toPx())
                }
                bpmLabels.forEachIndexed { idx, tl ->
                    val y = hrTop + (hrBottom - hrTop) * (idx * 0.5f)
                    drawText(tl, topLeft = Offset(padL + pw + 4.dp.toPx(), y - tl.size.height / 2f))
                }
                if (gapStartFraction != null && gapEndFraction != null && gapEndFraction > gapStartFraction) {
                    val gx1 = xOf(gapStartFraction); val gx2 = xOf(gapEndFraction)
                    val gw = (gx2 - gx1).coerceAtLeast(6.dp.toPx())
                    clipRect(gx1, padT, gx1 + gw, plotBottom) {
                        drawRect(tokens.sigCaffeine.copy(alpha = 0.08f), Offset(gx1, padT), Size(gw, plotBottom - padT))
                        val step = 6.dp.toPx(); var x = gx1 - (plotBottom - padT)
                        while (x <= gx1 + gw + (plotBottom - padT)) {
                            drawLine(tokens.sigCaffeine.copy(alpha = 0.34f), Offset(x, plotBottom), Offset(x + (plotBottom - padT), padT), 1.dp.toPx())
                            x += step
                        }
                    }
                    val gLbl = measurer.measure("${gapMinutes}m", GooseType.AxisTabular.copy(color = tokens.sigCaffeine, fontWeight = FontWeight.SemiBold), softWrap = false)
                    val pillW = gLbl.size.width + 8.dp.toPx()
                    val pillH = gLbl.size.height + 3.dp.toPx()
                    // The strip below always gives the duration. Only repeat it where no stage is covered.
                    val tx = listOf(gx1 + (gw - pillW) / 2, gx1 - pillW - 3 * px, gx2 + 3 * px).firstOrNull { left ->
                        left >= padL && left + pillW <= padL + pw && sleepSegments.none {
                            xOf(it.startFraction) < left + pillW && xOf(it.endFraction) > left
                        }
                    }
                    if (tx != null) {
                        val ty = (stageTop + stageBottom - pillH) * 0.5f
                        drawRoundRect(tokens.coreRecess.copy(alpha = 0.96f), Offset(tx, ty), Size(pillW, pillH), CornerRadius(3.dp.toPx()))
                        drawRoundRect(tokens.sigCaffeine.copy(alpha = 0.55f), Offset(tx, ty), Size(pillW, pillH), CornerRadius(3.dp.toPx()), style = Stroke(0.8.dp.toPx()))
                        drawText(gLbl, topLeft = Offset(tx + 4.dp.toPx(), ty + 1.5.dp.toPx()))
                    }
                }
                hrRuns.forEach { run ->
                    val sorted = run.filter { it.second.isFinite() && it.second > 0f }.sortedBy { it.first }
                    if (sorted.size >= 2) {
                        val path = Path()
                        sorted.forEachIndexed { idx, (f, bpm) ->
                            val sampleX = xOf(f)
                            val py = hrBottom - ((bpm - hrMin) / (hrMax - hrMin).coerceAtLeast(1f)).coerceIn(0f, 1f) * (hrBottom - hrTop)
                            if (idx == 0) path.moveTo(sampleX, py) else path.lineTo(sampleX, py)
                        }
                        drawPath(path, tokens.sigMint.copy(alpha = 0.22f), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                        drawPath(path, tokens.contentPrimary, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                }
                stages.forEachIndexed { idx, sl ->
                    drawText(sl, topLeft = Offset((padL - sl.size.width - 5.dp.toPx()).coerceAtLeast(2.dp.toPx()), stageTop + idx * tierH + (tierH - sl.size.height) * 0.5f))
                }
                val ribbonY = stageBottom - 8.dp.toPx()
                sleepSegments.forEach { seg ->
                    val col = when (seg.tier) {
                        0 -> tokens.stageAwake; 1 -> tokens.sigOxygen; 2 -> tokens.sigSleep; 3 -> tokens.stageDeep; else -> return@forEach
                    }
                    val sx = xOf(seg.startFraction)
                    val sw = (xOf(seg.endFraction) - sx).coerceAtLeast(2.dp.toPx())
                    drawRoundRect(col, Offset(sx, stageTop + seg.tier * tierH + 2.dp.toPx()), Size(sw, (tierH - 4.dp.toPx()).coerceAtLeast(4f)), CornerRadius(2.dp.toPx()))
                    drawRect(col.copy(alpha = 0.85f), Offset(sx, ribbonY), Size(sw, 5.dp.toPx()))
                }
                pkTracks.forEachIndexed { tIdx, track ->
                    val samples = track.samples
                    if (samples.size < 2) return@forEachIndexed
                    val n = samples.size
                    val maxV = samples.filter { it.isFinite() }.maxOrNull()?.takeIf { it > 0f } ?: 1f
                    val line = Path(); var lastPt = Offset(padL, cafBottom); var firstPt = lastPt
                    samples.forEachIndexed { idx, v ->
                        val pt = Offset(xOf(idx.toFloat() / (n - 1).toFloat()), cafBottom - (v.coerceIn(0f, maxV) / maxV) * (cafBottom - cafTop))
                        if (idx == 0) { firstPt = pt; line.moveTo(pt.x, pt.y) } else line.lineTo(pt.x, pt.y)
                        lastPt = pt
                    }
                    if (tIdx == 0) {
                        val area = Path().apply { addPath(line); lineTo(lastPt.x, cafBottom); lineTo(firstPt.x, cafBottom); close() }
                        drawPath(area, Brush.verticalGradient(0f to track.color.copy(alpha = 0.28f), 1f to Color.Transparent, startY = cafTop, endY = cafBottom))
                        drawPath(line, track.color.copy(alpha = 0.22f), style = Stroke(6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                    drawPath(line, track.color.copy(alpha = 0.45f), style = Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                    drawPath(line, track.color, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                // The clock owns the guides. Only their labels move to make room.
                badges.forEachIndexed { index, badge ->
                    val place = placement.names[index]
                    val top = 6.dp.toPx() + place.row * (badgeHeight + 4.dp.toPx())
                    val color = guideColors[index]
                    val x = guideXs[index]
                    val stem = x.coerceIn(place.left + 6.dp.toPx(), place.left + widths[index] - 6.dp.toPx())
                    drawLine(color, Offset(stem, top + badgeHeight), Offset(x, padT), 1.dp.toPx())
                    drawLine(color, Offset(x, padT), Offset(x, plotBottom), if (index == 0) 1.6.dp.toPx() else 1.2.dp.toPx(),
                        pathEffect = if (index == 0) null else PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))
                    val box = Size(widths[index], badgeHeight)
                    drawRoundRect(tokens.coreRecess, Offset(place.left, top), box, CornerRadius(6.dp.toPx()))
                    drawRoundRect(color.copy(alpha = 0.55f), Offset(place.left, top), box, CornerRadius(6.dp.toPx()), style = Stroke(0.8.dp.toPx()))
                    drawText(badge, topLeft = Offset(place.left + 6.dp.toPx(), top + 2.dp.toPx()))
                }
                scrubFraction?.let { sf -> drawLine(tokens.contentPrimary.copy(alpha = 0.72f), Offset(xOf(sf), padT), Offset(xOf(sf), plotBottom), 1.dp.toPx()) }
                // Guides stay on the time axis even when a heading crosses them.
                fun heading(text: TextLayoutResult, y: Float) {
                    val x = minOf(padL + 2 * px, width - text.size.width - 5 * px).coerceAtLeast(5 * px)
                    drawRect(tokens.coreRecess, Offset(x - px, y), Size(text.size.width + 2 * px, text.size.height.toFloat()))
                    drawText(text, topLeft = Offset(x, y))
                }
                heading(hrTitle, padT)
                heading(sleepTitle, sleepTitleY)
                heading(exposure, stageBottom)
                val axisY = plotBottom + 5.dp.toPx()
                val lefts = GoosePlotLabels.ticks(size.width, 4.dp.toPx(), 6.dp.toPx(),
                    axisTicks.map { xOf(it.first) }, ticks.map { it.size.width.toFloat() })
                lefts.forEachIndexed { index, left ->
                    if (left != null) drawText(ticks[index], topLeft = Offset(left, axisY))
                }
            }
        }
    }
}

/** Linked exposure spans timeline canvas inside a recessed Core-21 graph well for Bloodwork Vault. */
@Composable
fun GooseBloodworkExposureWell(modifier: Modifier = Modifier) {
    val colors = GooseTheme.colors
    Core21GraphWell(
        modifier = modifier.fillMaxWidth().height(96.dp),
        recessed = true,
    ) {
        Canvas(Modifier.fillMaxSize().padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S12)) {
            val w = size.width
            val h = size.height
            val dash = PathEffect.dashPathEffect(floatArrayOf(GooseSpacing.S4.toPx(), GooseSpacing.S4.toPx()))
            val drawXs = listOf(0.06f, 0.34f, 0.63f, 0.94f).map { it * w }
            val semaY = h * 0.34f
            val bpcY = h * 0.72f
            drawXs.forEach { x ->
                drawLine(colors.contentSecondary.copy(alpha = 0.42f), Offset(x, semaY - GooseSpacing.S8.toPx()), Offset(x, h), GooseSpacing.SurfaceHairlineWidth.toPx(), pathEffect = dash)
            }
            drawLine(colors.sigSema.copy(alpha = 0.25f), Offset(drawXs.first(), semaY), Offset(w * 0.96f, semaY), 8.dp.toPx(), cap = StrokeCap.Round)
            drawLine(colors.sigSema, Offset(drawXs.first(), semaY), Offset(w * 0.96f, semaY), GooseSpacing.S4.toPx(), cap = StrokeCap.Round)
            val totalDots = 13
            for (i in 0 until totalDots) {
                val dx = drawXs.first() + (i / (totalDots - 1).toFloat()) * (w * 0.90f)
                if (i == 11) {
                    drawCircle(colors.coreRecess, radius = 4.dp.toPx(), center = Offset(dx, semaY))
                    drawCircle(colors.sigSema, radius = 4.dp.toPx(), center = Offset(dx, semaY), style = Stroke(GooseSpacing.S4.toPx()))
                } else {
                    drawCircle(colors.sigSema, radius = GooseSpacing.S4.toPx(), center = Offset(dx, semaY))
                }
            }
            val bpcStart = w * 0.80f
            val bpcEnd = w * 0.96f
            drawRoundRect(colors.sigOxygen.copy(alpha = 0.32f), Offset(bpcStart, bpcY - GooseSpacing.S4.toPx()), Size((bpcEnd - bpcStart).coerceAtLeast(8.dp.toPx()), GooseSpacing.S8.toPx()), CornerRadius(GooseSpacing.S4.toPx()))
            drawLine(colors.sigOxygen, Offset(bpcStart, bpcY), Offset(bpcEnd, bpcY), GooseSpacing.S4.toPx(), cap = StrokeCap.Round)
        }
    }
}

/** Smooth tightly auto-scaled mini sparkline with cubic Bezier curve, subtle area wash, and endpoint ring. */
@Composable
fun GooseSmoothSparkline(
    values: List<Double>,
    accentColor: Color,
    modifier: Modifier = Modifier,
    trackColor: Color = GooseTheme.tokens.borderGraticuleFaint,
) {
    val tokens = GooseTheme.tokens
    Canvas(modifier.fillMaxWidth()) {
        val finite = values.filter { it.isFinite() }
        val midY = size.height * 0.5f
        drawLine(trackColor.copy(alpha = 0.45f), Offset(0f, midY), Offset(size.width, midY), 0.7.dp.toPx())
        if (finite.isEmpty()) return@Canvas
        val padY = 3.5.dp.toPx()
        val padX = 3.dp.toPx()
        val usableW = (size.width - padX * 2f).coerceAtLeast(1f)
        val usableH = (size.height - padY * 2f).coerceAtLeast(6f)
        if (finite.size == 1) {
            drawCircle(accentColor, radius = 3.dp.toPx(), center = Offset(size.width - padX, midY))
            return@Canvas
        }
        val rawLo = finite.minOrNull() ?: 0.0
        val rawHi = finite.maxOrNull() ?: 1.0
        val rawSpan = (rawHi - rawLo).coerceAtLeast(0.4)
        val pad = (rawSpan * 0.14).coerceIn(0.1, 1.5)
        val lo = rawLo - pad
        val hi = rawHi + pad
        val span = (hi - lo).coerceAtLeast(0.2)
        val pts = finite.mapIndexed { i, v ->
            val fx = i.toFloat() / (finite.size - 1).coerceAtLeast(1)
            val fy = ((v - lo) / span).toFloat().coerceIn(0f, 1f)
            Offset(padX + fx * usableW, padY + usableH * (1f - fy))
        }
        val curve = Path().apply {
            moveTo(pts.first().x, pts.first().y)
            for (i in 0 until pts.lastIndex) {
                val p0 = pts[i]
                val p1 = pts[i + 1]
                val cx = (p0.x + p1.x) * 0.5f
                cubicTo(cx, p0.y, cx, p1.y, p1.x, p1.y)
            }
        }
        val area = Path().apply {
            addPath(curve)
            lineTo(pts.last().x, size.height)
            lineTo(pts.first().x, size.height)
            close()
        }
        drawPath(
            area,
            Brush.verticalGradient(0f to accentColor.copy(alpha = 0.22f), 1f to Color.Transparent, startY = padY, endY = size.height),
        )
        drawPath(curve, accentColor.copy(alpha = 0.24f), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawPath(curve, accentColor, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(tokens.coreRecess, radius = 3.2.dp.toPx(), center = pts.last())
        drawCircle(accentColor, radius = 2.6.dp.toPx(), center = pts.last())
    }
}
