package com.noop.ui.designsystem

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.components.GooseRulerFace
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.RulerTickPitch
import java.math.BigInteger
import java.text.NumberFormat
import kotlin.math.*

internal val ScaleSpec.increment: Long get() = if (fine) (step / 4).coerceAtLeast(1) else step

internal fun ScaleSpec.rulerLabelAt(center: Long, steps: Int): Long? {
    val candidate = BigInteger.valueOf(center) + BigInteger.valueOf(increment) * BigInteger.valueOf(steps.toLong())
    return candidate.takeIf { it in BigInteger.valueOf(min)..BigInteger.valueOf(max) }?.toLong()
}

internal fun scaleAdjust(model: ScaleSpec, from: Long, steps: Long): Long {
    val min = BigInteger.valueOf(model.min)
    val max = BigInteger.valueOf(model.max)
    val candidate = BigInteger.valueOf(from) + BigInteger.valueOf(model.increment) * BigInteger.valueOf(steps)
    return if (model.cyclic) ((candidate - min).mod(max - min + BigInteger.ONE) + min).toLong()
    else candidate.coerceIn(min, max).toLong()
}

internal fun scaleAtFraction(model: ScaleSpec, fraction: Double): Long {
    if (!fraction.isFinite() || fraction <= 0) return model.min
    if (fraction >= 1) return model.max
    val span = model.max.toDouble() - model.min.toDouble()
    val lattice = (span * fraction / model.increment).roundToLong()
    return scaleAdjust(model.copy(cyclic = false), model.min, lattice)
}

internal fun ScaleSpec.resolvedInstant(): Long? {
    if (!requiresChoice && choices.isEmpty()) return instantMs
    return choices.singleOrNull {
        it.action.id == selectedChoiceId && it.action.enabled && it.contextKey == contextKey &&
            (it.quantum == null || it.quantum == value)
    }?.epochMs
}

private val ScaleNumberFormat: java.lang.ThreadLocal<NumberFormat> =
    java.lang.ThreadLocal.withInitial {
        NumberFormat.getNumberInstance().apply {
            maximumFractionDigits = 6
            isGroupingUsed = false
        }
    }

private fun ScaleSpec.formatted(at: Long): String =
    requireNotNull(ScaleNumberFormat.get()).format(at * quantum)

/** The label under a tick of the old ruler: an hour, a clock time or a number, without its unit. */
private fun ScaleSpec.rulerText(at: Long): String = when {
    cyclic && unit == "h" -> String.format(java.util.Locale.US, "%02d", Math.floorMod((at * quantum).roundToInt(), 24))
    display != null && at >= 1_000_000_000L -> formatSpacetimeClockHm(at, java.time.ZoneId.systemDefault())
    else -> formatted(at)
}

@Composable
fun GooseScale(model: ScaleSpec, modifier: Modifier = Modifier, send: Send) =
    GooseScale(model, modifier, accentColor = null, send = send)

@Composable
internal fun GooseScale(model: ScaleSpec, modifier: Modifier = Modifier, accentColor: Color? = null, send: Send) {
    val colors = GooseTheme.colors
    val haptic = LocalHapticFeedback.current
    val latestModel by rememberUpdatedState(model)
    val latestSend by rememberUpdatedState(send)
    var lastDetent by remember(model.id) { mutableLongStateOf(-55L) }
    val reduced = LocalGooseReducedMotion.current
    var touchValue by remember(model.id) { mutableStateOf<Long?>(null) }
    var drift by remember(model.id) { mutableFloatStateOf(0f) }
    var dragging by remember(model.id) { mutableStateOf(false) }
    LaunchedEffect(model.id, dragging, reduced) {
        if (!dragging && drift != 0f) {
            if (reduced) drift = 0f
            else Animatable(drift).animateTo(0f, GooseMotion.coreRise) { drift = value }
        }
    }
    val displayValue = touchValue ?: model.value
    val action = Action(model.id, model.label, model.enabled)
    val adjust: (Long, Long) -> Unit = { previous, next ->
        val now = SystemClock.elapsedRealtime()
        if (latestModel.enabled && next != previous) {
            if (GooseMotion.detent(previous, next, now - lastDetent, latestModel.hapticsEnabled)) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                lastDetent = now
            }
            Action(latestModel.id, latestModel.label).emit(latestSend, Event.Command.Adjust(next))
        }
    }
    val shown = when {
        displayValue == model.value && model.display != null -> model.display
        model.mode == ScaleSpec.Mode.RadialDial && model.display != null && model.quantum == 1.0 -> formatDialMinute(displayValue)
        else -> model.formatted(displayValue)
    }
    val spoken = model.spoken ?: listOfNotNull(model.label, shown, model.unit).joinToString(" ")
    val span = model.max.toDouble() - model.min.toDouble()
    val ratio = if (span > 0) ((displayValue.toDouble() - model.min.toDouble()) / span).toFloat() else 0f
    fun semanticsForScale() = Modifier.semantics {
        contentDescription = spoken
        progressBarRangeInfo = ProgressBarRangeInfo(ratio, 0f..1f)
        if (model.enabled) {
            setProgress { fraction ->
                val next = scaleAtFraction(model, fraction.toDouble())
                adjust(model.value, next)
                next != model.value
            }
            customActions = listOf(
                CustomAccessibilityAction(model.controls.decrease) {
                    val next = scaleAdjust(model, model.value, -1)
                    adjust(model.value, next)
                    next != model.value
                },
                CustomAccessibilityAction(model.controls.increase) {
                    val next = scaleAdjust(model, model.value, 1)
                    adjust(model.value, next)
                    next != model.value
                },
            )
        } else disabled()
    }
    val gesture = if (!model.enabled) Modifier else Modifier.pointerInput(model.id, model.mode, model.axis) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var current = latestModel.value
            drift = 0f
            dragging = true
            var previousPosition = down.position
            val pitch = RulerTickPitch.toPx()
            fun select(position: Offset): Long = if (model.axis == ScaleSpec.Axis.Vertical) {
                scaleAtFraction(latestModel, (1 - position.y / size.height.coerceAtLeast(1)).toDouble())
            } else {
                val inset = 14.dp.toPx()
                scaleAtFraction(latestModel, ((position.x - inset) / (size.width - 2 * inset).coerceAtLeast(1f)).toDouble())
            }
            try {
                if (model.mode == ScaleSpec.Mode.VernierBar) {
                    val next = select(down.position)
                    touchValue = next
                    adjust(current, next)
                    current = next
                    down.consume()
                }
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed || change.isConsumed) break
                    val next = when (model.mode) {
                        ScaleSpec.Mode.VernierBar -> select(change.position)
                        ScaleSpec.Mode.RadialDial, ScaleSpec.Mode.PillRuler -> {
                            val movement = if (model.mode == ScaleSpec.Mode.RadialDial) {
                                val (cx, cy) = radialCenter(size.width.toFloat(), size.height.toFloat())
                                fun angle(p: Offset) = atan2(p.x - cx, cy - p.y)
                                val degrees = (angle(previousPosition) - angle(change.position)) * 180f / PI.toFloat()
                                degrees / 1.35f
                            } else -change.positionChange().x / pitch
                            val travel = drift + movement
                            val steps = travel.toInt()
                            val changed = scaleAdjust(latestModel, current, steps.toLong())
                            drift = if (steps != 0 && changed == current) 0f else travel - steps
                            if (movement != 0f) change.consume()
                            changed
                        }
                        ScaleSpec.Mode.DeltaSpectrum -> current
                    }
                    previousPosition = change.position
                    if (next != current) {
                        touchValue = next
                        adjust(current, next)
                        current = next
                        change.consume()
                    } else if (model.mode == ScaleSpec.Mode.VernierBar) change.consume()
                }
            } finally {
                touchValue = null
                dragging = false
            }
        }
    }
    val stepOrb: @Composable (Long) -> Unit = { direction ->
        val next = scaleAdjust(model, model.value, direction)
        GooseOrb(
            OrbSpec(OrbSpec.Kind.Action, if (direction < 0) "−" else "+",
                action.copy(label = if (direction < 0) model.controls.decrease else model.controls.increase,
                    enabled = model.enabled && next != model.value)),
        ) { adjust(model.value, next) }
    }

    when (model.mode) {
        // The old name for `GooseRuler`, with its look: old parameters, for sheets not rebuilt yet. Some of those have no
        // figure above the ruler, so the value stays under the marker. New code calls `GooseRuler`.
        ScaleSpec.Mode.PillRuler -> Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            GooseRulerFace(
                position = displayValue.toDouble() / model.increment + drift,
                low = model.min.toDouble() / model.increment,
                high = model.max.toDouble() / model.increment,
                enabled = model.enabled,
                canStep = { scaleAdjust(model, model.value, it.toLong()) != model.value },
                tickLabel = { model.rulerText(it * model.increment) },
                stepSpoken = { if (it < 0) model.controls.decrease else model.controls.increase },
                press = { adjust(model.value, scaleAdjust(model, model.value, it.toLong())) },
                ticks = gesture.then(semanticsForScale()),
                centreLabel = shown,
            ) { direction, on ->
                GooseText((if (direction < 0) "−" else "+") + model.formatted(model.increment), GooseType.Choice,
                    color = if (on) colors.textPrimary else colors.textTertiary)
                model.unit?.let {
                    GooseText(it, GooseType.Detail, color = if (on) colors.textSecondary else colors.textTertiary)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                CoreText(listOfNotNull("Step · ${model.formatted(model.increment)}", model.unit).joinToString(" "), size = 13, color = colors.coreMeta)
                GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(action.copy(label = model.controls.fine, selected = model.fine)),
                    command = Event.Command.Select(if (model.fine) "coarse" else "fine")), send = send)
            }
        }
        ScaleSpec.Mode.RadialDial -> Column(
            modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (model.choices.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                    model.choices.forEach { choice ->
                        val valid = choice.contextKey == model.contextKey && (choice.quantum == null || choice.quantum == model.value)
                        val offset = choice.action.copy(
                            enabled = model.enabled && choice.action.enabled && valid,
                            selected = choice.action.id == model.selectedChoiceId && valid,
                        )
                        Box(Modifier.weight(1f, fill = false)) {
                            GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(offset), command = Event.Command.Select(offset.id))) {
                                action.emit(send, it.command)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
            }
            Box(Modifier.clearAndSetSemantics {}) { GooseNumeral(shown, null, GooseType.Focal(64), spoken) }
            Box(Modifier.fillMaxWidth().height(model.visualHeight ?: 132.dp).then(gesture).then(semanticsForScale())) {
                Spacer(
                    Modifier.matchParentSize().drawWithCache {
                        val (cx, cy, radius) = radialCenter(size.width, size.height)
                        val domeRadius = (radius - 31.dp.toPx()).coerceAtLeast(1f)
                        val domeTop = cy - domeRadius
                        val domeBrush = Brush.verticalGradient(
                            listOf(colors.coreSwitchWell.copy(alpha = .64f), colors.coreSwitchWell.copy(alpha = 0f)),
                            startY = domeTop,
                            endY = size.height,
                        )
                        val r7 = radius - 7.dp.toPx()
                        val tickMinor = 9.dp.toPx()
                        val tickMid = 15.dp.toPx()
                        val tickMajor = 23.dp.toPx()
                        val strokeW = 1.dp.toPx()
                        val dotRadius = .8.dp.toPx()
                        val needleTop = 51.dp.toPx()
                        val needleStroke = coreInstrumentNeedle.toPx()
                        onDrawBehind {
                            drawArc(
                                domeBrush,
                                startAngle = 210f, sweepAngle = 120f, useCenter = false,
                                topLeft = Offset(cx - domeRadius, domeTop), size = Size(2 * domeRadius, 2 * domeRadius),
                            )
                            for (i in 0..90) {
                                if (i == 45 && abs(drift) < .2f) continue
                                val angle = (i - 45 - drift) * 1.35 * PI / 180
                                val ux = sin(angle).toFloat()
                                val uy = -cos(angle).toFloat()
                                fun point(r: Float) = Offset(cx + ux * r, cy + uy * r)
                                val graduation = i + (displayValue % 10).toInt()
                                val length = when {
                                    graduation % 10 == 0 -> tickMajor
                                    graduation % 5 == 0 -> tickMid
                                    else -> tickMinor
                                }
                                drawLine(
                                    if (graduation % 5 == 0) colors.contentPrimary else colors.coreMeta,
                                    point(r7), point(r7 - length), strokeW,
                                )
                                drawCircle(colors.coreMeta, dotRadius, point(radius))
                            }
                            needle(colors.coreNeedle, cx, needleTop, strokeWidth = needleStroke)
                        }
                    },
                )
                Row(
                    Modifier.align(Alignment.Center).padding(top = 44.dp).clearAndSetSemantics {},
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                ) {
                    CoreText("−${model.formatted(15)}", size = 12, color = colors.coreMeta)
                    CoreText(model.unit ?: model.label, size = 12, color = colors.coreMeta)
                    CoreText("+${model.formatted(15)}", size = 12, color = colors.coreMeta)
                }
            }
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                GooseOrb(OrbSpec(OrbSpec.Kind.Action, "×", action.copy(label = model.controls.cancel), command = Event.Command.Dismiss), send = send)
                if (model.steppers) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { stepOrb(-1); stepOrb(1) }
                GooseOrb(OrbSpec(OrbSpec.Kind.Action, "✓", action.copy(label = model.controls.apply,
                    enabled = model.enabled && model.resolvedInstant() != null), command = Event.Command.Commit(model.sessionId)), send = send)
            }
        }
        ScaleSpec.Mode.VernierBar -> {
            if (model.axis == ScaleSpec.Axis.Vertical) {
                Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    if (model.showsFocal) Box(Modifier.clearAndSetSemantics {}) {
                        GooseNumeral(shown, model.unit, GooseType.Focal(39), spoken)
                    }
                    // Without its numeral the bar runs the height its host gives it (a tile's full height), 96 dp at least.
                    val barHeight = if (model.showsFocal || model.visualHeight != null) Modifier.height(model.visualHeight ?: 96.dp)
                    else Modifier.heightIn(min = 96.dp).fillMaxHeight()
                    Canvas(Modifier.width(52.dp).then(barHeight).then(gesture).then(semanticsForScale())) {
                        val selectedY = 3.dp.toPx() + (size.height - 6.dp.toPx()) * (1 - ratio)
                        for (i in 0..23) {
                            val y = 3.dp.toPx() + (size.height - 6.dp.toPx()) * i / 23
                            val width = (if (i % 5 == 0) 21 else 12).dp.toPx() / 2
                            drawLine(colors.coreMark, Offset(center.x - width, y), Offset(center.x + width, y))
                        }
                        drawLine(colors.coreIndex, Offset(3.dp.toPx(), selectedY), Offset(size.width - 14.dp.toPx(), selectedY), 2.dp.toPx())
                        triangle(colors.coreIndex, Offset(size.width - 10.dp.toPx(), selectedY),
                            Offset(size.width - 3.dp.toPx(), selectedY - 5.dp.toPx()), Offset(size.width - 3.dp.toPx(), selectedY + 5.dp.toPx()))
                    }
                }
            } else {
                Column(modifier, horizontalAlignment = Alignment.End) {
                    if (model.showsFocal) Box(Modifier.clearAndSetSemantics {}) {
                        GooseNumeral(shown, model.unit, GooseType.Focal(32), spoken)
                    }
                    Canvas(Modifier.fillMaxWidth().height(48.dp).then(gesture).then(semanticsForScale())) {
                        val inset = 14.dp.toPx()
                        val x = inset + (size.width - 2 * inset).coerceAtLeast(0f) * ratio
                        drawLine(colors.coreMeta, Offset(inset, center.y), Offset(size.width - inset, center.y), 4.dp.toPx(), StrokeCap.Round)
                        drawLine(colors.coreIndex, Offset(inset, center.y), Offset(x, center.y), 4.dp.toPx(), StrokeCap.Round)
                        triangle(colors.coreIndex, Offset(x, center.y + 5.dp.toPx()),
                            Offset(x - 8.dp.toPx(), center.y - 7.dp.toPx()), Offset(x + 8.dp.toPx(), center.y - 7.dp.toPx()))
                    }
                }
            }
        }
        ScaleSpec.Mode.DeltaSpectrum -> {
            val calibrating = model.display.isCalibratingDisplay()
            DeltaSpectrum(
                model = model,
                value = displayValue.takeUnless { calibrating },
                shown = shown,
                spoken = spoken,
                showsFocal = model.showsFocal && model.display != null && !calibrating,
                accentColor = accentColor,
                modifier = modifier,
            )
        }
    }
}

private const val DeltaTicks = 30

private fun String?.isCalibratingDisplay(): Boolean =
    this != null && (isBlank() || trim() == "—" || trim().equals("Calibrating", ignoreCase = true))

/** The active index on the 31-tick delta spectrum: the value's fraction of `[min, max]`; null without a reading. */
internal fun deltaSpectrumActiveTick(min: Long, max: Long, value: Long?, ticks: Int = DeltaTicks): Int? {
    if (value == null) return null
    val span = max.toDouble() - min.toDouble()
    if (span <= 0) return ticks / 2
    return (((value.toDouble() - min.toDouble()) / span).coerceIn(0.0, 1.0) * ticks).roundToInt()
}

/** Clearance ticks lit between the zero reference and the active tick: none at zero, none without a reading. */
internal fun deltaSpectrumLitTicks(min: Long, max: Long, value: Long?, ticks: Int = DeltaTicks): IntRange {
    val active = deltaSpectrumActiveTick(min, max, value, ticks) ?: return IntRange.EMPTY
    val zero = deltaSpectrumActiveTick(min, max, 0L.coerceIn(min, max), ticks) ?: return IntRange.EMPTY
    return when {
        value == 0L || active == zero -> IntRange.EMPTY
        active > zero -> (zero + 1)..active
        else -> active until zero
    }
}

@Composable
private fun DeltaSpectrum(
    model: ScaleSpec,
    value: Long?,
    shown: String,
    spoken: String,
    showsFocal: Boolean,
    accentColor: Color?,
    modifier: Modifier,
) {
    val colors = GooseTheme.colors
    val activeInk = accentColor ?: colors.coreIndex
    val active = deltaSpectrumActiveTick(model.min, model.max, value)
    val lit = deltaSpectrumLitTicks(model.min, model.max, value)
    val zero = deltaSpectrumActiveTick(model.min, model.max, 0L.coerceIn(model.min, model.max)) ?: DeltaTicks / 2
    val missingLabel = if (model.display?.trim() == "—") "—" else "Calibrating"
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = if (value == null) "${model.label}, $missingLabel" else spoken },
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            CoreText(model.formatted(model.min).replace('-', '−'), size = 12, color = colors.coreMeta)
            when {
                value == null -> CoreText(missingLabel, size = 12, color = colors.coreMeta)
                showsFocal -> GooseNumeral(shown, model.unit, GooseType.Focal(37), spoken)
                else -> CoreText(when {
                    value > 0L -> "+${model.formatted(value)}"
                    value < 0L -> model.formatted(value).replace('-', '−')
                    else -> if (accentColor != null) "0" else "avg"
                }, size = 12, color = activeInk)
            }
            CoreText("+${model.formatted(model.max)}", size = 12, color = colors.coreMeta)
        }
        // Calibrating draws the bare scale: no active tick and no lit clearance, never an invented reading.
        val canvasModifier = if (model.showsFocal) Modifier.fillMaxWidth(.63f).height(36.dp) else Modifier.fillMaxWidth().height(24.dp)
        Canvas(canvasModifier) {
            for (i in 0..DeltaTicks) {
                val x = size.width * i / DeltaTicks
                val isActive = i == active
                val isLit = i in lit
                val half = when {
                    isActive || i == zero -> 13.dp
                    isLit || i % 5 == 0 -> 9.dp
                    else -> 4.dp
                }
                val tickColor = when {
                    isActive -> activeInk
                    isLit -> activeInk.copy(alpha = .55f)
                    i == zero -> colors.contentSecondary
                    else -> colors.coreMeta
                }
                drawLine(tickColor, Offset(x, center.y - half.toPx()), Offset(x, center.y + half.toPx()), if (isActive) 2.dp.toPx() else 1f)
            }
        }
    }
}

private fun formatDialMinute(minute: Long): String {
    val dayMinute = Math.floorMod(minute, 1440L)
    return (dayMinute / 60).toString().padStart(2, '0') + ":" + (dayMinute % 60).toString().padStart(2, '0')
}

private data class RadialCenter(val x: Float, val y: Float, val radius: Float)

private fun radialCenter(width: Float, height: Float): RadialCenter {
    val radius = min(width * .535f, height * 1.66f)
    return RadialCenter(width / 2, radius + height * .05f, radius)
}

internal fun DrawScope.triangle(color: Color, tip: Offset, a: Offset, b: Offset) {
    drawPath(Path().apply { moveTo(tip.x, tip.y); lineTo(a.x, a.y); lineTo(b.x, b.y); close() }, color)
}

internal val coreInstrumentNeedle = 1.75.dp

/** The scrub needle shared by GoosePolarDial and GooseCartesianPlot: crisp at 1x/2x/3x, inside the 1–1.5 pt band. */
internal val GooseNeedleStroke = 1.25.dp

/** Snap [epochMs] to the scrub detent lattice anchored at [origin]. */
internal fun snapEpoch(epochMs: Long, origin: Long, pitchMs: Long?): Long {
    if (pitchMs == null || pitchMs <= 0) return epochMs
    return origin + Math.round((epochMs - origin).toDouble() / pitchMs) * pitchMs
}


/** A scrub timestamp: 24-hour wall clock in [zone], rendered in tabular figures by its callers. */
internal fun formatScrubClock(epochMs: Long, zone: java.time.ZoneId): String =
    com.noop.domain.GooseClockText.of(java.time.Instant.ofEpochMilli(epochMs).atZone(zone).toLocalTime())

internal fun DrawScope.needle(color: Color, x: Float, height: Float, mirrored: Boolean = false, strokeWidth: Float = 1f) {
    val half = 5.dp.toPx()
    val axis = if (strokeWidth == 1f) floor(x) + .5f else x
    drawLine(color, Offset(axis, 0f), Offset(axis, height), strokeWidth)
    triangle(color, Offset(axis, half), Offset(axis - half, 0f), Offset(axis + half, 0f))
    if (mirrored) triangle(color, Offset(axis, height - half), Offset(axis - half, height), Offset(axis + half, height))
}
