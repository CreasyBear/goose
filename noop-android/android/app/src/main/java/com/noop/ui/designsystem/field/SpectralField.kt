package com.noop.ui.designsystem.field

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseHighContrast
import com.noop.ui.designsystem.LocalGoosePureOled
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.smoothCurvePath
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlinx.coroutines.isActive

@Immutable
data class FieldFocusState(
    val active: Boolean = false,
    val xPx: Float = 0f,
    val yPx: Float = 0f,
    val xFraction: Float = 0f,
    val strength: Float = 0f,
    val snappedMilestone: PkFieldMilestone? = null,
)

@Composable
fun rememberFieldClock(frozen: Boolean): State<Float> {
    val reducedMotion = LocalGooseReducedMotion.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val shouldFreeze = frozen || reducedMotion || !windowFocused
    val phase = remember { mutableFloatStateOf(0f) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, shouldFreeze) {
        if (shouldFreeze) {
            if (frozen || reducedMotion) phase.floatValue = 0f
            return@LaunchedEffect
        }
        // No frames while the screen is not visible; resume from the held phase so the field does not jump.
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val base = phase.floatValue
            var startNanos = Long.MIN_VALUE
            while (isActive) {
                withInfiniteAnimationFrameNanos { frameNanos ->
                    if (startNanos == Long.MIN_VALUE) startNanos = frameNanos
                    phase.floatValue = (base + (frameNanos - startNanos) / 1_000_000_000f) % 3600f
                }
            }
        }
    }
    return phase
}

internal fun isPowerSaveOrModerateThermal(context: Context): Boolean = runCatching {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching false
    if (pm.isPowerSaveMode) return@runCatching true
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
    ) {
        return@runCatching true
    }
    false
}.getOrDefault(false)

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun buildAgslFieldHandle(
    series: PkFieldSeries,
    tokens: GooseTokens,
    pureOled: Boolean,
    highContrast: Boolean,
): Triple<RuntimeShader, ShaderBrush, Bitmap>? = runCatching {
    val bitmap = series.toBitmap()
    val bitmapShader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    val shader = RuntimeShader(GOOSE_FIELD_AGSL)
    shader.setInputBuffer("uDataTex", bitmapShader)

    fun setChannelColor(name: String, idx: Int) {
        val ch = series.channels.getOrNull(idx)
        if (ch != null) {
            shader.setFloatUniform(name, ch.color.red, ch.color.green, ch.color.blue, ch.weight)
        } else {
            shader.setFloatUniform(name, 0f, 0f, 0f, 0f)
        }
    }

    setChannelColor("uColor0", 0)
    setChannelColor("uColor1", 1)
    setChannelColor("uColor2", 2)
    setChannelColor("uColor3", 3)

    val p0 = series.channels.getOrNull(0)?.causticPhase ?: 0f
    val p1 = series.channels.getOrNull(1)?.causticPhase ?: 1.570796f
    val p2 = series.channels.getOrNull(2)?.causticPhase ?: 3.141593f
    val p3 = series.channels.getOrNull(3)?.causticPhase ?: 4.712389f
    shader.setFloatUniform("uPhases", p0, p1, p2, p3)

    val ambient = if (series.ambientColor != Color.Unspecified) series.ambientColor else tokens.ambientLunar
    shader.setFloatUniform("uAmbientColor", ambient.red, ambient.green, ambient.blue, 1f)
    shader.setFloatUniform("uNowColor", tokens.lineNow.red, tokens.lineNow.green, tokens.lineNow.blue, 1f)
    shader.setFloatUniform("uBedColor", tokens.lineBedtime.red, tokens.lineBedtime.green, tokens.lineBedtime.blue, 1f)
    shader.setFloatUniform("uPureOled", if (pureOled) 1f else 0f)
    shader.setFloatUniform("uHighContrast", if (highContrast) 1f else 0f)
    val hasGhost = series.channels.any { ch -> ch.ghostSamples.any { it > 0.002f } }
    shader.setFloatUniform("uHasGhost", if (hasGhost) 1f else 0f)

    Triple(shader, ShaderBrush(shader), bitmap)
}.getOrNull()

/**
 * Neural-Cortex continuous 24h spectral field.
 *
 * Uses Android 13+ AGSL [RuntimeShader] when available and not constrained by thermal/power-save
 * state or [forceCanvasFallback]; otherwise falls back cleanly to a 3-pass additive Catmull-Rom
 * Canvas renderer. Static shader/bitmap/path allocation stays strictly inside `remember { drawWithCache }`,
 * while dynamic time/focus/now/bedtime values are read strictly inside `onDrawBehind`.
 */
internal data class SpectralAxisTick(
    val layout: TextLayoutResult,
    val x: Float,
    val y: Float,
)

/**
 * The bottom time axis: each drawn tick's label and left x, with adjacent labels at least [minGap] apart. A window of
 * up to 36 h gets clock ticks every 6 h (the exact window end, a day's closing 12 AM, included and right-aligned by the
 * [edgePad] clamp); a longer one gets three dates. The NOW and bedtime rules stop above the band, so they never hide one.
 */
internal fun spectralTimeTicks(
    windowStartEpochSec: Long,
    windowEndEpochSec: Long,
    zone: ZoneId,
    dates: GooseDateFormats,
    plotW: Float,
    edgePad: Float,
    minGap: Float,
    labelWidth: (String) -> Float,
): List<Pair<String, Float>> {
    val spanSec = (windowEndEpochSec - windowStartEpochSec).coerceAtLeast(1L)
    val rawTicks = if (spanSec <= 36L * 3600L) {
        val startLocal = Instant.ofEpochSecond(windowStartEpochSec).atZone(zone)
        var cursor = startLocal.truncatedTo(ChronoUnit.HOURS).let { t ->
            val rem = t.hour % 6
            if (rem == 0 && startLocal.minute == 0 && startLocal.second == 0) t
            else t.plusHours((6 - rem).toLong())
        }
        val out = mutableListOf<Pair<Float, String>>()
        while (out.size < 5) {
            val ep = cursor.toEpochSecond()
            if (ep > windowEndEpochSec) break
            val frac = ((ep - windowStartEpochSec).toFloat() / spanSec).coerceIn(0f, 1f)
            out += frac to dates.hourLabel(cursor.hour)
            cursor = cursor.plusHours(6)
        }
        out.ifEmpty {
            (0..3).map { k ->
                val ep = windowStartEpochSec + k * 6L * 3600L
                val frac = ((ep - windowStartEpochSec).toFloat() / spanSec).coerceIn(0f, 1f)
                val zdt = Instant.ofEpochSecond(ep).atZone(zone)
                frac to (if (zdt.minute == 0) dates.hourLabel(zdt.hour) else dates.time(ep, zone))
            }
        }
    } else {
        listOf(0.25f, 0.50f, 0.75f).map { f ->
            val ep = windowStartEpochSec + (spanSec * f).toLong()
            f to dates.dayMonth(Instant.ofEpochSecond(ep).atZone(zone).toLocalDate())
        }
    }
    var prevRight = Float.NEGATIVE_INFINITY
    return rawTicks.mapNotNull { (frac, label) ->
        // A tick crowding the right edge is dropped, except the window's exact end.
        if (frac > 0.94f && frac < 0.999f && rawTicks.size > 1) return@mapNotNull null
        val width = labelWidth(label)
        val x = (frac * plotW - width * 0.5f).coerceIn(edgePad, (plotW - width - edgePad).coerceAtLeast(edgePad))
        if (x < prevRight + minGap) return@mapNotNull null
        prevRight = x + width
        label to x
    }
}

internal fun collidesWithVerticalRule(
    boxLeft: Float,
    boxWidth: Float,
    ruleXs: List<Float>,
    clearancePx: Float,
): Boolean {
    if (ruleXs.isEmpty()) return false
    val center = boxLeft + boxWidth * 0.5f
    for (rx in ruleXs) {
        if (!rx.isFinite() || rx < 0f) continue
        val overlapsBox = rx >= boxLeft - 4f && rx <= boxLeft + boxWidth + 4f
        if (overlapsBox || abs(center - rx) < clearancePx) return true
    }
    return false
}

internal fun resolveNonCollidingPeakLeft(
    defaultLeft: Float,
    peakWidth: Float,
    plotWidth: Float,
    rightReservedWidth: Float,
    ruleXs: List<Float>,
    clearancePx: Float,
    overlapsCurve: (left: Float) -> Boolean = { false },
): Float {
    val maxLeft = (plotWidth - rightReservedWidth - peakWidth - defaultLeft).coerceAtLeast(defaultLeft)
    fun clearOfRules(left: Float) = !collidesWithVerticalRule(left, peakWidth, ruleXs, clearancePx)
    if (clearOfRules(defaultLeft) && !overlapsCurve(defaultLeft)) return defaultLeft
    val candidates = buildList {
        add(defaultLeft)
        for (rx in ruleXs) {
            if (!rx.isFinite() || rx < 0f) continue
            add(rx + clearancePx)
            add(rx - clearancePx - peakWidth)
        }
        add(maxLeft)
        add((plotWidth - rightReservedWidth - peakWidth) * 0.5f)
        // Then every quarter label width across the plot, for a spot the curves leave free.
        val step = (peakWidth * 0.25f).coerceAtLeast(1f)
        var x = defaultLeft
        while (x < maxLeft) {
            add(x)
            x += step
        }
    }.map { it.coerceIn(defaultLeft, maxLeft) }
    candidates.firstOrNull { clearOfRules(it) && !overlapsCurve(it) }?.let { return it }
    candidates.firstOrNull { clearOfRules(it) }?.let { return it }
    return candidates.maxByOrNull { c ->
        val center = c + peakWidth * 0.5f
        ruleXs.filter { it.isFinite() && it >= 0f }.minOfOrNull { abs(center - it) } ?: Float.MAX_VALUE
    } ?: defaultLeft
}

/**
 * True when any plotted curve passes through the label box grown by [clearancePx]. Curves are the dense sample
 * polylines, so each segment is tested by its x and y spans (a steep segment can cross the box between samples).
 */
internal fun labelOverlapsCurves(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    curves: List<List<Offset>>,
    clearancePx: Float,
): Boolean {
    val l = left - clearancePx
    val r = left + width + clearancePx
    val t = top - clearancePx
    val b = top + height + clearancePx
    for (pts in curves) {
        for (i in 1 until pts.size) {
            val p = pts[i - 1]
            val q = pts[i]
            if (maxOf(p.x, q.x) < l || minOf(p.x, q.x) > r) continue
            if (maxOf(p.y, q.y) >= t && minOf(p.y, q.y) <= b) return true
        }
    }
    return false
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpectralField(
    series: PkFieldSeries,
    focus: State<FieldFocusState>,
    nowFraction: Float,
    bedtimeFraction: Float,
    modifier: Modifier = Modifier,
    onFocusChange: ((FieldFocusState) -> Unit)? = null,
    onFoveationChange: ((Float) -> Unit)? = null,
    forceCanvasFallback: Boolean = false,
    interactive: Boolean = true,
    showSeriesKey: Boolean = true,
    showTimeTicks: Boolean = true,
) {
    if (series.channels.isEmpty() && series.measuredHr.size < 2) return

    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val pureOled = LocalGoosePureOled.current
    val highContrast = LocalGooseHighContrast.current
    val reducedMotion = LocalGooseReducedMotion.current
    val dates = rememberGooseDateFormats()
    val zone = remember { ZoneId.systemDefault() }
    val textMeasurer = rememberTextMeasurer()
    val time = rememberFieldClock(frozen = reducedMotion || !focus.value.active)

    val nowState = rememberUpdatedState(nowFraction)
    val bedState = rememberUpdatedState(bedtimeFraction)
    val useAgsl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        !forceCanvasFallback &&
        !isPowerSaveOrModerateThermal(context)

    val fieldModifier = remember(series, pureOled, highContrast, tokens, useAgsl, dates, zone, textMeasurer, showTimeTicks) {
        Modifier.drawWithCache {
            val agslHandle = if (useAgsl && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                buildAgslFieldHandle(series, tokens, pureOled, highContrast)
            } else {
                null
            }

            val axisLabelColor = tokens.contentSecondary
            val axisStyle = GooseType.Coordinate.copy(color = axisLabelColor)
            val coordLineHeight = textMeasurer.measure(text = "0", style = axisStyle, maxLines = 1).size.height.toFloat()
            val sampleTickHeight = if (showTimeTicks) {
                textMeasurer.measure(text = "12 PM", style = axisStyle, maxLines = 1).size.height.toFloat()
            } else {
                0f
            }
            val bottomReserve = if (showTimeTicks) sampleTickHeight + 6.dp.toPx() else 6.dp.toPx()
            val baseY = (size.height - bottomReserve).coerceIn(size.height * 0.50f, size.height * 0.90f)
            val topReserve = maxOf(10.dp.toPx(), coordLineHeight * 0.5f + 2.dp.toPx())
            val topY = topReserve.coerceAtMost((baseY - 24.dp.toPx()).coerceAtLeast(topReserve))
            val spanY = (baseY - topY).coerceAtLeast(1f)
            val baseYNorm = (baseY / size.height.coerceAtLeast(1f)).coerceIn(0.1f, 0.98f)
            val spanYNorm = (spanY / size.height.coerceAtLeast(1f)).coerceIn(0.05f, 0.95f)
            val plotW = size.width.coerceAtLeast(1f)

            val maxChannelWeighted = series.channels.maxOfOrNull { ch ->
                var m = 0f
                for (i in 0 until FIELD_SAMPLE_COUNT) {
                    val s = ch.samples.getOrNull(i) ?: 0f
                    val g = ch.ghostSamples.getOrNull(i) ?: 0f
                    m = maxOf(m, (s + g) * ch.weight)
                }
                m
            } ?: 0f
            val normScale = maxChannelWeighted.takeIf { it > 1e-4f } ?: 1f

            val curveBounds = Rect(0f, topY, plotW, baseY)
            val curvePolylines = ArrayList<List<Offset>>()
            val channelPaths = series.channels.map { ch ->
                val activePts = ArrayList<Offset>(FIELD_SAMPLE_COUNT)
                var hasGhost = false
                for (i in 0 until FIELD_SAMPLE_COUNT) {
                    val x = (i.toFloat() / (FIELD_SAMPLE_COUNT - 1)) * plotW
                    val s = ch.samples.getOrNull(i) ?: 0f
                    val hNorm = ((s * ch.weight) / normScale).coerceIn(0f, 1f)
                    activePts.add(Offset(x, baseY - hNorm * spanY))
                    if (!hasGhost && (ch.ghostSamples.getOrNull(i) ?: 0f) > 0.002f) {
                        hasGhost = true
                    }
                }
                if (activePts.any { it.y < baseY - 0.5f }) curvePolylines.add(activePts)
                val activePath = smoothCurvePath(activePts, curveBounds)
                val ghostPath = if (hasGhost) {
                    val ghostPts = ArrayList<Offset>(FIELD_SAMPLE_COUNT)
                    for (i in 0 until FIELD_SAMPLE_COUNT) {
                        val x = (i.toFloat() / (FIELD_SAMPLE_COUNT - 1)) * plotW
                        val s = ch.samples.getOrNull(i) ?: 0f
                        val g = ch.ghostSamples.getOrNull(i) ?: 0f
                        val hNorm = (((s + g) * ch.weight) / normScale).coerceIn(0f, 1f)
                        ghostPts.add(Offset(x, baseY - hNorm * spanY))
                    }
                    curvePolylines.add(ghostPts)
                    smoothCurvePath(ghostPts, curveBounds)
                } else {
                    null
                }
                Triple(ch, activePath, ghostPath)
            }

            val measuredHrPath = if (series.measuredHr.size >= 2) {
                val hrPts = series.measuredHr.map { (xf, yn) ->
                    Offset(
                        x = xf.coerceIn(0f, 1f) * plotW,
                        y = baseY - yn.coerceIn(0f, 1f) * spanY,
                    )
                }
                curvePolylines.add(hrPts)
                smoothCurvePath(hrPts, curveBounds)
            } else {
                null
            }

            val mealTickXs = series.milestones
                .filter { it.kind == PkMilestoneKind.MEAL }
                .map { it.xFraction.coerceIn(0f, 1f) * plotW }

            val stroke14 = Stroke(width = 14.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val stroke5 = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val stroke12 = Stroke(width = 1.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val strokeCoreHc = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val strokeGhost = Stroke(
                width = 1.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
            )
            val strokeHr = Stroke(width = 0.75.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val mealTickStrokePx = 0.5.dp.toPx()
            val mealTickTop = baseY
            val mealTickBottom = (baseY + 5.dp.toPx()).coerceAtMost(size.height)
            val planeGlowHalfWidthPx = 12.dp.toPx()
            val ambientColor = if (series.ambientColor != Color.Unspecified) series.ambientColor else tokens.ambientLunar
            val hrColor = tokens.contentSecondary.copy(alpha = 0.72f)
            val mealColor = tokens.signalFoodWarm.copy(alpha = 0.65f)
            val foveaPeripheralAlpha = GooseMotion.peripheralAlpha(highContrast)
            val foveaRadiusPx = 140.dp.toPx()
            val ambientBrush = if (!pureOled) {
                val radius = maxOf(size.width, size.height) * 0.72f
                if (radius > 0f) {
                    Brush.radialGradient(
                        colors = listOf(ambientColor.copy(alpha = 0.14f), Color.Transparent),
                        center = Offset(size.width * 0.5f, size.height * 0.72f),
                        radius = radius,
                    )
                } else {
                    null
                }
            } else {
                null
            }
            val nowGlowBrush = if (pureOled) {
                null
            } else {
                Brush.horizontalGradient(
                    colors = listOf(Color.Transparent, tokens.lineNow.copy(alpha = 0.14f), Color.Transparent),
                    startX = -planeGlowHalfWidthPx,
                    endX = planeGlowHalfWidthPx,
                )
            }
            val bedGlowBrush = if (pureOled) {
                null
            } else {
                Brush.horizontalGradient(
                    colors = listOf(Color.Transparent, tokens.lineBedtime.copy(alpha = 0.14f), Color.Transparent),
                    startX = -planeGlowHalfWidthPx,
                    endX = planeGlowHalfWidthPx,
                )
            }
            val dominantChannel = series.channels.maxByOrNull { ch ->
                val activeW = (ch.samples.maxOrNull() ?: 0f) * ch.weight
                if (activeW > 0f) activeW.toDouble()
                else (ch.ghostSamples.maxOrNull() ?: 0f) * ch.weight.toDouble()
            }
            val rawActivePeak = dominantChannel?.let { dom ->
                dom.rawCanonicalSamples.maxOrNull()?.takeIf { it > 0.0 }
                    ?: dom.rawGhostCanonicalSamples.maxOrNull()?.takeIf { it > 0.0 }
                    ?: dom.peakInHistoryCanonical.takeIf { it > 0.0 }
            }
            val domActivePeakWeighted = dominantChannel?.let { dom ->
                val act = (dom.samples.maxOrNull() ?: 0f) * dom.weight
                if (act > 0f) act else (dom.ghostSamples.maxOrNull() ?: 0f) * dom.weight
            } ?: 0f
            val domCombinedPeakWeighted = dominantChannel?.let { dom ->
                var m = 0f
                for (i in 0 until FIELD_SAMPLE_COUNT) {
                    val s = dom.samples.getOrNull(i) ?: 0f
                    val g = dom.ghostSamples.getOrNull(i) ?: 0f
                    m = maxOf(m, (s + g) * dom.weight)
                }
                m
            } ?: 0f
            val domRawCombinedMax = dominantChannel?.let { dom ->
                (0 until FIELD_SAMPLE_COUNT).maxOfOrNull { idx ->
                    (dom.rawCanonicalSamples.getOrElse(idx) { 0.0 }) + (dom.rawGhostCanonicalSamples.getOrElse(idx) { 0.0 })
                }?.takeIf { it > 0.0 }
            }
            val yAxisMax = when {
                domRawCombinedMax != null && domCombinedPeakWeighted > 1e-4f ->
                    domRawCombinedMax * (normScale.toDouble() / domCombinedPeakWeighted.toDouble())
                else -> rawActivePeak
            }
            val dominantPeakLabel = dominantChannel?.let { dom ->
                if (rawActivePeak != null) {
                    "Peak ${formatTelemetryAmount(rawActivePeak, dom.displayUnitLabel)}"
                } else {
                    dom.displayUnitLabel.takeIf { it.isNotBlank() }
                }
            }
            val dominantPeakLayout = dominantPeakLabel?.let {
                textMeasurer.measure(text = it, style = axisStyle, maxLines = 1)
            }
            val activePeakY = if (domActivePeakWeighted > 1e-4f) {
                baseY - (domActivePeakWeighted / normScale).coerceIn(0f, 1f) * spanY
            } else {
                topY
            }
            val peakTopLeft = Offset(
                x = 8.dp.toPx(),
                y = dominantPeakLayout?.let { tl ->
                    (activePeakY - tl.size.height * 0.5f)
                        .coerceIn(2.dp.toPx(), (baseY - tl.size.height - 4.dp.toPx()).coerceAtLeast(2.dp.toPx()))
                } ?: 4.dp.toPx(),
            )

            val rightEdgeMargin = 4.dp.toPx()
            val yScaleTicks = if (dominantChannel != null && yAxisMax != null) {
                val topTickText = formatTelemetryAmount(yAxisMax, dominantChannel.displayUnitLabel)
                val midTickText = formatTelemetryAmount(yAxisMax * 0.5, dominantChannel.displayUnitLabel)
                val topTl = textMeasurer.measure(text = topTickText, style = axisStyle, maxLines = 1)
                val midTl = textMeasurer.measure(text = midTickText, style = axisStyle, maxLines = 1)
                val zeroTl = textMeasurer.measure(text = "0", style = axisStyle, maxLines = 1)
                listOf(
                    topTl to (topY - topTl.size.height * 0.5f).coerceAtLeast(2.dp.toPx()),
                    midTl to ((topY + baseY) * 0.5f - midTl.size.height * 0.5f),
                    zeroTl to (baseY - zeroTl.size.height).coerceAtLeast(topY),
                ).map { (tl, y) ->
                    SpectralAxisTick(
                        layout = tl,
                        x = (plotW - tl.size.width - rightEdgeMargin).coerceAtLeast(0f),
                        y = y,
                    )
                }
            } else {
                emptyList()
            }
            val rightReservedWidth = if (yScaleTicks.isEmpty()) 0f
            else (yScaleTicks.maxOf { it.layout.size.width } + rightEdgeMargin + 8.dp.toPx())
            // Where the Peak label would sit on a curve (any channel, ghost or HR): fixed per plot, so measured once.
            val peakCurveGridStep = 2.dp.toPx()
            val peakCurveBlocked = dominantPeakLayout?.let { tl ->
                val curveClearance = 3.dp.toPx()
                BooleanArray((plotW / peakCurveGridStep).toInt() + 2) { k ->
                    labelOverlapsCurves(
                        left = k * peakCurveGridStep,
                        top = peakTopLeft.y,
                        width = tl.size.width.toFloat(),
                        height = tl.size.height.toFloat(),
                        curves = curvePolylines,
                        clearancePx = curveClearance,
                    )
                }
            }
            val peakOverlapsCurve: (Float) -> Boolean = { left ->
                val grid = peakCurveBlocked
                if (grid == null) {
                    false
                } else {
                    val k = (left / peakCurveGridStep).toInt().coerceIn(0, grid.size - 2)
                    grid[k] || grid[k + 1]
                }
            }

            val edgePad = 4.dp.toPx()
            val minTickGap = 8.dp.toPx()
            val ruleClearancePx = 28.dp.toPx()
            val yRuleClearancePx = 12.dp.toPx()
            // The rules stop above this band, so no time label is ever hidden behind one.
            val tickBandTop = if (showTimeTicks) size.height - sampleTickHeight - 4.dp.toPx() else size.height
            val tickLayouts = HashMap<String, TextLayoutResult>()
            val candidateTicks = if (!showTimeTicks) {
                emptyList()
            } else {
                val tickY = (size.height - sampleTickHeight - 2.dp.toPx()).coerceAtLeast(0f)
                spectralTimeTicks(series.windowStartEpochSec, series.windowEndEpochSec, zone, dates, plotW, edgePad, minTickGap) { label ->
                    tickLayouts.getOrPut(label) { textMeasurer.measure(text = label, style = axisStyle, maxLines = 1) }.size.width.toFloat()
                }.map { (label, x) -> SpectralAxisTick(tickLayouts.getValue(label), x, tickY) }
            }
            val foveaMaskBrush = Brush.radialGradient(
                0f to Color.Transparent,
                0.35f to Color.Transparent,
                1f to tokens.surfaceVoid,
                center = Offset.Zero,
                radius = foveaRadiusPx,
            )

            onDrawBehind {
                val currentTime = time.value
                val currentFocus = focus.value
                val nowFrac = nowState.value
                val bedFrac = bedState.value

                drawRect(color = tokens.surfaceVoid)
                var renderedAgsl = false
                clipRect(bottom = tickBandTop) {
                    renderedAgsl = if (agslHandle != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        runCatching {
                            drawAgslField(
                                handle = agslHandle,
                                timeSec = currentTime,
                                nowFraction = nowFrac,
                                bedtimeFraction = bedFrac,
                                focusState = currentFocus,
                                baseYNorm = baseYNorm,
                                spanYNorm = spanYNorm,
                                normScale = normScale,
                            )
                            true
                        }.getOrDefault(false)
                    } else {
                        false
                    }

                    if (!renderedAgsl) {
                        drawCanvasFallbackField(
                            tokens = tokens,
                            highContrast = highContrast,
                            ambientBrush = ambientBrush,
                            nowGlowBrush = nowGlowBrush,
                            bedGlowBrush = bedGlowBrush,
                            channelPaths = channelPaths,
                            stroke14 = stroke14,
                            stroke5 = stroke5,
                            stroke12 = stroke12,
                            strokeCoreHc = strokeCoreHc,
                            strokeGhost = strokeGhost,
                            nowFraction = nowFrac,
                            bedtimeFraction = bedFrac,
                            planeGlowHalfWidthPx = planeGlowHalfWidthPx,
                        )
                    }
                }

                if (measuredHrPath != null) {
                    drawPath(path = measuredHrPath, color = hrColor, style = strokeHr)
                }

                for (mx in mealTickXs) {
                    drawLine(
                        color = mealColor,
                        start = Offset(mx, mealTickTop),
                        end = Offset(mx, mealTickBottom),
                        strokeWidth = mealTickStrokePx,
                    )
                }

                val axisAlpha = if (currentFocus.active) {
                    (1f - currentFocus.strength.coerceIn(0f, 1f) * (1f - foveaPeripheralAlpha))
                        .coerceIn(foveaPeripheralAlpha, 1f)
                } else {
                    1f
                }
                val ruleXs = buildList {
                    if (nowFrac in 0f..1f) add(nowFrac * plotW)
                    if (bedFrac in 0f..1f) add(bedFrac * plotW)
                }
                dominantPeakLayout?.let { tl ->
                    val adjustedPeakX = resolveNonCollidingPeakLeft(
                        defaultLeft = peakTopLeft.x,
                        peakWidth = tl.size.width.toFloat(),
                        plotWidth = plotW,
                        rightReservedWidth = rightReservedWidth,
                        ruleXs = ruleXs,
                        clearancePx = ruleClearancePx,
                        overlapsCurve = peakOverlapsCurve,
                    )
                    drawText(textLayoutResult = tl, topLeft = Offset(adjustedPeakX, peakTopLeft.y), alpha = axisAlpha)
                }
                for (yTick in yScaleTicks) {
                    if (!collidesWithVerticalRule(yTick.x, yTick.layout.size.width.toFloat(), ruleXs, yRuleClearancePx)) {
                        drawText(textLayoutResult = yTick.layout, topLeft = Offset(yTick.x, yTick.y), alpha = axisAlpha)
                    }
                }
                for (tick in candidateTicks) {
                    drawText(textLayoutResult = tick.layout, topLeft = Offset(tick.x, tick.y), alpha = axisAlpha)
                }

                if (!renderedAgsl && currentFocus.active && currentFocus.strength > 0f) {
                    val darkenAlpha = ((1f - foveaPeripheralAlpha) * currentFocus.strength.coerceIn(0f, 1f))
                        .coerceIn(0f, 0.85f)
                    if (darkenAlpha > 0.005f) {
                        val cx = currentFocus.xPx.coerceIn(0f, size.width)
                        val cy = currentFocus.yPx.coerceIn(0f, size.height)
                        translate(left = cx, top = cy) {
                            drawRect(
                                brush = foveaMaskBrush,
                                topLeft = Offset(-cx, -cy),
                                size = size,
                                alpha = darkenAlpha,
                            )
                        }
                    }
                }
            }
        }
    }

    val keyItems = remember(series.channels, series.measuredHr.size, tokens.contentPrimary) {
        buildList {
            for (ch in series.channels) {
                add(ch.label to ch.color)
            }
            if (series.measuredHr.size >= 2) {
                add("HR" to tokens.contentPrimary)
            }
        }
    }

    Column(modifier = modifier) {
        if (showSeriesKey && keyItems.isNotEmpty()) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = GooseSpacing.S4)
                    .semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                keyItems.forEach { (label, swatch) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                    ) {
                        Box(Modifier.size(6.dp).background(swatch, CircleShape))
                        Text(
                            text = label,
                            style = GooseType.Coordinate.copy(color = tokens.contentSecondary),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            Spacer(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .then(fieldModifier),
            )
            if (interactive) {
                ReticleOverlay(
                    focus = focus,
                    series = series,
                    nowFraction = nowFraction,
                    bedtimeFraction = bedtimeFraction,
                    modifier = Modifier.matchParentSize(),
                    onFocusChange = onFocusChange,
                    onFoveationChange = onFoveationChange,
                )
            }
        }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun DrawScope.drawAgslField(
    handle: Triple<RuntimeShader, ShaderBrush, Bitmap>,
    timeSec: Float,
    nowFraction: Float,
    bedtimeFraction: Float,
    focusState: FieldFocusState,
    baseYNorm: Float,
    spanYNorm: Float,
    normScale: Float,
) {
    val (shader, brush, _) = handle
    shader.setFloatUniform("uRes", size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f))
    shader.setFloatUniform("uTexels", FIELD_SAMPLE_COUNT.toFloat())
    shader.setFloatUniform("uDensity", density)
    shader.setFloatUniform("uTime", timeSec)
    shader.setFloatUniform("uNowX", nowFraction)
    shader.setFloatUniform("uBedX", bedtimeFraction)
    shader.setFloatUniform("uBaseY", baseYNorm)
    shader.setFloatUniform("uSpanY", spanYNorm)
    shader.setFloatUniform("uNormScale", normScale)
    shader.setFloatUniform("uFocusX", focusState.xPx)
    shader.setFloatUniform("uFocusY", focusState.yPx)
    shader.setFloatUniform(
        "uFocusStrength",
        if (focusState.active) focusState.strength.coerceIn(0f, 1f) else 0f,
    )
    drawRect(brush = brush)
}

private fun DrawScope.drawCanvasFallbackField(
    tokens: GooseTokens,
    highContrast: Boolean,
    ambientBrush: Brush?,
    nowGlowBrush: Brush?,
    bedGlowBrush: Brush?,
    channelPaths: List<Triple<PkFieldChannel, Path, Path?>>,
    stroke14: Stroke,
    stroke5: Stroke,
    stroke12: Stroke,
    strokeCoreHc: Stroke,
    strokeGhost: Stroke,
    nowFraction: Float,
    bedtimeFraction: Float,
    planeGlowHalfWidthPx: Float,
) {
    drawRect(color = tokens.surfaceVoid)

    val nowX = if (nowFraction.isFinite()) nowFraction * size.width else -1f
    if (ambientBrush != null) {
        drawRect(brush = ambientBrush)
    }

    val haloScale = if (highContrast) 0.4f else 1f
    val hasNowSplit = nowFraction in 0f..1f

    fun drawChannelsWithAlphaScale(alphaMul: Float) {
        for ((channel, activePath, ghostPath) in channelPaths) {
            val baseColor = channel.color
            drawPath(
                path = activePath,
                color = baseColor.copy(alpha = 0.06f * haloScale * alphaMul),
                style = stroke14,
                blendMode = BlendMode.Plus,
            )
            drawPath(
                path = activePath,
                color = baseColor.copy(alpha = 0.18f * haloScale * alphaMul),
                style = stroke5,
                blendMode = BlendMode.Plus,
            )
            drawPath(
                path = activePath,
                color = baseColor.copy(alpha = 0.90f * alphaMul),
                style = stroke12,
                blendMode = BlendMode.Plus,
            )
            if (highContrast) {
                drawPath(
                    path = activePath,
                    color = baseColor.copy(alpha = alphaMul),
                    style = strokeCoreHc,
                    blendMode = BlendMode.SrcOver,
                )
            }
            if (ghostPath != null) {
                drawPath(
                    path = ghostPath,
                    color = baseColor.copy(alpha = 0.55f * alphaMul),
                    style = strokeGhost,
                    blendMode = BlendMode.Plus,
                )
            }
        }
    }

    if (hasNowSplit) {
        val splitX = nowX.coerceIn(0f, size.width)
        if (splitX > 0f) {
            clipRect(left = 0f, top = 0f, right = splitX, bottom = size.height) {
                drawChannelsWithAlphaScale(1f)
            }
        }
        if (splitX < size.width) {
            clipRect(left = splitX, top = 0f, right = size.width, bottom = size.height) {
                drawChannelsWithAlphaScale(0.5f)
            }
        }
    } else {
        drawChannelsWithAlphaScale(1f)
    }

    if (nowFraction in 0f..1f) {
        drawVerticalPlane(
            x = nowX.coerceIn(0f, size.width),
            color = tokens.lineNow,
            glowBrush = nowGlowBrush,
            glowHalfWidthPx = planeGlowHalfWidthPx,
        )
    }
    if (bedtimeFraction in 0f..1f) {
        val bedX = (bedtimeFraction * size.width).coerceIn(0f, size.width)
        drawVerticalPlane(
            x = bedX,
            color = tokens.lineBedtime,
            glowBrush = bedGlowBrush,
            glowHalfWidthPx = planeGlowHalfWidthPx,
        )
    }
}

private fun DrawScope.drawVerticalPlane(
    x: Float,
    color: Color,
    glowBrush: Brush?,
    glowHalfWidthPx: Float,
) {
    if (glowBrush != null) {
        translate(left = x, top = 0f) {
            drawRect(
                brush = glowBrush,
                topLeft = Offset(-glowHalfWidthPx, 0f),
                size = Size(glowHalfWidthPx * 2f, size.height),
            )
        }
    }
    drawLine(
        color = color.copy(alpha = 0.85f),
        start = Offset(x, 0f),
        end = Offset(x, size.height),
        strokeWidth = 1f,
    )
}
