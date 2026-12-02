package com.noop.ui.goose

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DirectionsBike
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.ShowChart
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.data.WorkoutRow
import com.noop.ui.StrapStatusChrome
import com.noop.ui.Vital
import com.noop.ui.VitalDirection
import com.noop.vitals.Spo2HonestyGuard.Spo2NightState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

// =============================================================================
// TACTILE MOTION & PRESS FEEDBACK (emil-design-eng + apple-design)
// =============================================================================

object GooseMotion {
    val PressSpring = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
    )
    val ArcSpring = spring<Float>(
        dampingRatio = 0.86f,
        stiffness = Spring.StiffnessLow,
    )
    val MeterSpring = spring<Float>(
        dampingRatio = 0.88f,
        stiffness = Spring.StiffnessMediumLow,
    )
    val ColorTween = tween<Color>(durationMillis = 150, easing = FastOutSlowInEasing)

    internal const val TAB_ENTER_MS = 160
    internal const val TAB_EXIT_MS = 120
    internal const val PUSH_ENTER_MS = 180
    internal const val PUSH_EXIT_MS = 120
    internal const val POP_MS = 150

    fun tabTransition(): ContentTransform =
        fadeIn(tween(TAB_ENTER_MS, easing = FastOutSlowInEasing)) togetherWith
            fadeOut(tween(TAB_EXIT_MS, easing = FastOutSlowInEasing))

    fun drillTransition(isPush: Boolean): ContentTransform = if (isPush) {
        (slideInHorizontally(tween(PUSH_ENTER_MS, easing = FastOutSlowInEasing)) { it / 12 } +
            fadeIn(tween(PUSH_ENTER_MS, easing = FastOutSlowInEasing))) togetherWith
            fadeOut(tween(PUSH_EXIT_MS, easing = FastOutSlowInEasing))
    } else {
        fadeIn(tween(POP_MS, easing = FastOutSlowInEasing)) togetherWith
            (slideOutHorizontally(tween(POP_MS, easing = FastOutSlowInEasing)) { it / 10 } +
                fadeOut(tween(POP_MS, easing = FastOutSlowInEasing)))
    }
}

private val DOCK_ITEMS: List<Pair<GooseTab, ImageVector>> = listOf(
    GooseTab.Today to Icons.Rounded.Home,
    GooseTab.Sleep to Icons.Rounded.Bedtime,
    GooseTab.Trends to Icons.AutoMirrored.Rounded.ShowChart,
    GooseTab.More to Icons.Rounded.Menu,
)

private val DIAL_UNSCORED_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 10f))
private val TRACE_MEAN_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
private val KV_RULE_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))

private data class GoosePressScaleElement(
    val enabled: Boolean,
    val pressedScale: Float,
) : ModifierNodeElement<GoosePressScaleNode>() {
    override fun create(): GoosePressScaleNode = GoosePressScaleNode(enabled, pressedScale)
    override fun update(node: GoosePressScaleNode) {
        node.update(enabled, pressedScale)
    }
    override fun InspectorInfo.inspectableProperties() {
        name = "goosePressScale"
        properties["enabled"] = enabled
        properties["pressedScale"] = pressedScale
    }
}

private class GoosePressScaleNode(
    private var enabled: Boolean,
    private var pressedScale: Float,
) : Modifier.Node(), PointerInputModifierNode, DrawModifierNode {
    private var currentScale: Float = 1f
    private var isPressed: Boolean = false
    private var animJob: Job? = null

    fun update(enabled: Boolean, pressedScale: Float) {
        this.enabled = enabled
        this.pressedScale = pressedScale
        if (!enabled && (isPressed || currentScale != 1f)) {
            isPressed = false
            animateTo(1f)
        }
    }

    private fun animateTo(target: Float) {
        if (!isAttached) {
            currentScale = target
            return
        }
        if (currentScale == target && animJob?.isActive != true) return
        animJob?.cancel()
        animJob = coroutineScope.launch {
            val anim = Animatable(currentScale)
            anim.animateTo(targetValue = target, animationSpec = GooseMotion.PressSpring) {
                currentScale = value
                invalidateDraw()
            }
            currentScale = target
            invalidateDraw()
        }
    }

    override fun onPointerEvent(
        pointerEvent: PointerEvent,
        pass: PointerEventPass,
        bounds: IntSize,
    ) {
        if (!enabled) return
        when (pass) {
            PointerEventPass.Initial -> {
                if (pointerEvent.type == PointerEventType.Press && !isPressed) {
                    if (pointerEvent.changes.any { it.pressed && !it.isConsumed }) {
                        isPressed = true
                        animateTo(pressedScale)
                    }
                }
            }
            PointerEventPass.Final -> {
                if (!isPressed) return
                when (pointerEvent.type) {
                    PointerEventType.Move -> {
                        if (pointerEvent.changes.any { it.isConsumed } || pointerEvent.changes.none { it.pressed }) {
                            isPressed = false
                            animateTo(1f)
                        }
                    }
                    PointerEventType.Release, PointerEventType.Exit -> {
                        if (pointerEvent.changes.none { it.pressed }) {
                            isPressed = false
                            animateTo(1f)
                        }
                    }
                }
            }
            PointerEventPass.Main -> Unit
        }
    }

    override fun onCancelPointerInput() {
        if (isPressed || currentScale != 1f) {
            isPressed = false
            animateTo(1f)
        }
    }

    override fun onDetach() {
        animJob?.cancel()
        animJob = null
        isPressed = false
        currentScale = 1f
    }

    override fun ContentDrawScope.draw() {
        val s = currentScale
        if (s == 1f) {
            drawContent()
        } else {
            scale(scaleX = s, scaleY = s) {
                this@draw.drawContent()
            }
        }
    }
}

/**
 * Immediate tactile press-down scale feedback (`0.97f` interruptible spring) implemented as a
 * zero-allocation [ModifierNodeElement] (replacing deprecated `Modifier.composed`): idle rows
 * allocate zero interaction collectors, coroutines, or graphics layers.
 */
fun Modifier.goosePressable(
    enabled: Boolean = true,
    pressedScale: Float = 0.97f,
    role: Role? = Role.Button,
    onClick: () -> Unit,
): Modifier = this
    .then(GoosePressScaleElement(enabled = enabled, pressedScale = pressedScale))
    .clickable(
        enabled = enabled,
        role = role,
        onClick = onClick,
    )

// =============================================================================
// SHARED STRUCTURAL RULES, ACTIONS & UNIFIED EMPTY/STATUS GRAMMAR
// =============================================================================

@Composable
fun GooseHairlineDivider(
    modifier: Modifier = Modifier,
    color: Color = GooseColors.Hairline,
) {
    HorizontalDivider(modifier = modifier, thickness = 0.5.dp, color = color)
}

@Composable
fun GooseGridRule(
    modifier: Modifier = Modifier,
    color: Color = GooseColors.GridRule,
) {
    HorizontalDivider(modifier = modifier, thickness = 0.5.dp, color = color)
}

/**
 * Refined Layer C / B primary CTA: calm warm-stone (`#E5E1D8`) fill with `#0A0B0D` ink,
 * fixed `46dp` height (zero layout shift on state swap) and `0.97f` tactile press spring.
 */
@Composable
fun GoosePrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val bg by animateColorAsState(
        targetValue = if (enabled) GooseColors.ButtonStone else GooseColors.SlabElevated,
        animationSpec = GooseMotion.ColorTween,
        label = "primary_btn_bg",
    )
    val fg = if (enabled) GooseColors.ButtonOnStone else GooseColors.Tertiary
    Row(
        modifier = modifier
            .height(46.dp)
            .clip(GooseShapes.Panel)
            .background(bg)
            .goosePressable(enabled = enabled, pressedScale = 0.97f, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
        }
        Text(
            text = text,
            style = GooseType.TabularSmall.copy(
                fontWeight = FontWeight.SemiBold,
                color = fg,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Quiet 0.5dp hairline tonal/ghost button for secondary actions with fixed `46dp` height. */
@Composable
fun GooseGhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accent: Color = GooseColors.Bone,
    containerColor: Color = GooseColors.Surface2,
    borderColor: Color = GooseColors.GridRule,
    icon: ImageVector? = null,
) {
    val fg = if (enabled) accent else GooseColors.Tertiary
    Row(
        modifier = modifier
            .height(46.dp)
            .clip(GooseShapes.Panel)
            .background(containerColor)
            .border(0.5.dp, borderColor, GooseShapes.Panel)
            .goosePressable(enabled = enabled, pressedScale = 0.97f, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
        }
        Text(
            text = text,
            style = GooseType.TabularSmall.copy(
                fontWeight = FontWeight.Medium,
                color = fg,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Unified restrained obsidian empty / calibrating / offline status grammar (`craft-states`).
 * Single-line title, concise detail on line 2, quiet semantic dot, and clear hairline next action.
 * Never renders a shouty whole-screen banner or dead empty box.
 */
@Composable
fun GooseStatusStrip(
    title: String,
    detail: String? = null,
    modifier: Modifier = Modifier,
    dotColor: Color = GooseColors.Tertiary,
    detailMaxLines: Int = 1,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = if (detail.isNullOrBlank()) 46.dp else 52.dp)
            .then(
                if (onAction != null) Modifier.goosePressable(pressedScale = 0.985f, onClick = onAction)
                else Modifier,
            )
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.width(22.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = GooseType.TabularSmall.copy(color = GooseColors.Bone, fontSize = 13.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = detail,
                    style = GooseType.Caption.copy(color = GooseColors.Muted),
                    maxLines = detailMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.width(12.dp))
            Text(
                text = "$actionLabel ›",
                style = GooseType.MonoLabel.copy(color = GooseColors.Bone, fontSize = 10.sp),
                maxLines = 1,
            )
        }
    }
}

/**
 * Unified empty-state component (`craft-states`: "No state without a way out").
 * Plain-language title + optional reason + 1-tap primary action (plus optional secondary action for Day-Zero).
 */
@Composable
fun GooseEmptyState(
    title: String,
    reason: String? = null,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    reasonMaxLines: Int = 1,
) {
    if (secondaryActionLabel == null || onSecondaryAction == null) {
        GooseStatusStrip(
            title = title,
            detail = reason,
            dotColor = GooseColors.Tertiary,
            detailMaxLines = reasonMaxLines,
            actionLabel = actionLabel,
            onAction = onAction,
            modifier = modifier,
        )
    } else {
        GooseQuietSlab(modifier = modifier) {
            Text(
                text = title,
                style = GooseType.CardTitle.copy(fontSize = 15.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!reason.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = reason,
                    style = GooseType.Caption.copy(color = GooseColors.Muted),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(14.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (actionLabel != null && onAction != null) {
                    GoosePrimaryButton(
                        text = actionLabel,
                        onClick = onAction,
                        modifier = Modifier.weight(1f),
                    )
                }
                GooseGhostButton(
                    text = secondaryActionLabel,
                    onClick = onSecondaryAction,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

// =============================================================================
// LAYER C — EDITORIAL DAWN SHELL PRIMITIVES
// =============================================================================

/**
 * Subtle top radial atmospheric wash tinted by active physiological state,
 * fading cleanly into `#080809` obsidian canvas.
 */
@Composable
fun GooseAtmosphericWash(
    accent: Color,
    modifier: Modifier = Modifier,
    height: Dp = 320.dp,
    intensity: Float = 0.14f,
) {
    val animatedAccentState = animateColorAsState(
        targetValue = accent,
        animationSpec = tween(260, easing = FastOutSlowInEasing),
        label = "wash_accent",
    )
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .drawWithCache {
                val washColor = animatedAccentState.value
                val center = Offset(size.width * 0.5f, -size.height * 0.12f)
                val radius = (size.width * 0.92f).coerceAtLeast(1f)
                val brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.0f to washColor.copy(alpha = intensity),
                        0.48f to washColor.copy(alpha = intensity * 0.34f),
                        1.0f to Color.Transparent,
                    ),
                    center = center,
                    radius = radius,
                )
                onDrawBehind {
                    drawRect(brush = brush)
                }
            },
    )
}

/**
 * Calm Layer C minimalist sticky top utility bar on a solid `#080809` surface:
 * Left: bare monochrome profile/settings trigger.
 * Center: editorial date stepper (`< Tuesday, Nov 24 >`) or static section title.
 * Right: optional `GRID` hairline drill-down trigger, readable `MG` dot/readout, and crisp `+` trigger.
 */
@Composable
fun GooseTopBar(
    chrome: StrapStatusChrome,
    titleOverride: String? = null,
    dateLabel: String = "Today",
    canGoNextDay: Boolean = false,
    showDivider: Boolean = false,
    onPrevDay: (() -> Unit)? = null,
    onNextDay: (() -> Unit)? = null,
    onResetToday: (() -> Unit)? = null,
    onOpenSettings: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onActionClick: (() -> Unit)? = null,
    onOpenTelemetryGrid: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(GooseColors.Canvas)
            .statusBarsPadding(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .padding(horizontal = 10.dp),
        ) {
            Row(
                modifier = Modifier.align(Alignment.CenterStart),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .goosePressable(pressedScale = 0.94f, onClick = onOpenSettings)
                        .semantics { contentDescription = "Settings and Profile" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Person,
                        contentDescription = null,
                        tint = GooseTheme.tokens.contentSecondary,
                        modifier = Modifier.size(19.dp),
                    )
                }
                if (onOpenTelemetryGrid != null) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(GooseShapes.Control)
                            .border(0.5.dp, GooseTheme.tokens.borderGridRule, GooseShapes.Control)
                            .goosePressable(pressedScale = 0.95f, onClick = onOpenTelemetryGrid)
                            .semantics { contentDescription = "Open Telemetry Grid" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.GridView,
                            contentDescription = null,
                            tint = GooseTheme.tokens.contentSecondary,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 74.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (titleOverride != null) {
                    Text(
                        text = titleOverride,
                        style = GooseType.EditorialTitle.copy(fontSize = 16.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    var swipeAccum by remember { mutableFloatStateOf(0f) }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier
                            .pointerInput(canGoNextDay, onPrevDay, onNextDay) {
                                detectHorizontalDragGestures(
                                    onDragStart = { swipeAccum = 0f },
                                    onHorizontalDrag = { _, dragAmount -> swipeAccum += dragAmount },
                                    onDragEnd = {
                                        if (swipeAccum > 56f) {
                                            onPrevDay?.invoke()
                                        } else if (swipeAccum < -56f && canGoNextDay) {
                                            onNextDay?.invoke()
                                        }
                                        swipeAccum = 0f
                                    },
                                    onDragCancel = { swipeAccum = 0f },
                                )
                            },
                    ) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .goosePressable(enabled = onPrevDay != null, pressedScale = 0.94f) { onPrevDay?.invoke() }
                                .semantics { contentDescription = "Previous day" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Rounded.ChevronLeft,
                                contentDescription = null,
                                tint = GooseTheme.tokens.contentSecondary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        Text(
                            text = dateLabel,
                            style = GooseType.CardTitle.copy(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = GooseTheme.tokens.contentPrimary,
                            ),
                            modifier = Modifier
                                .clickable(enabled = onResetToday != null) { onResetToday?.invoke() }
                                .padding(horizontal = 2.dp, vertical = 6.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .goosePressable(enabled = canGoNextDay && onNextDay != null, pressedScale = 0.94f) {
                                    if (canGoNextDay) onNextDay?.invoke()
                                }
                                .semantics { contentDescription = "Next day" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = if (canGoNextDay) GooseTheme.tokens.contentSecondary else GooseTheme.tokens.contentTertiary.copy(alpha = 0.30f),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.align(Alignment.CenterEnd),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                GooseStrapStatusDot(chrome = chrome, onClick = onOpenStrapHub)

                if (onActionClick != null) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(GooseTheme.tokens.surfaceSlab)
                            .border(0.5.dp, GooseTheme.tokens.borderDock, CircleShape)
                            .goosePressable(pressedScale = 0.95f, onClick = onActionClick)
                            .semantics { contentDescription = "Add activity or log journal" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            tint = GooseTheme.tokens.contentPrimary,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            }
        }
        if (showDivider) {
            GooseHairlineDivider()
        }
    }
}

/** Quiet inline MG strap dot + readout with fixed min width (zero header layout shift). */
@Composable
fun GooseStrapStatusDot(
    chrome: StrapStatusChrome,
    onClick: () -> Unit,
) {
    val pct = chrome.batteryPct?.roundToInt()
    val dotColor = when {
        chrome.backfilling || chrome.analyzingHistory -> GooseColors.Strain
        chrome.connected && (pct ?: 100) <= 20 -> GooseColors.RecoveryLow
        chrome.connected -> GooseColors.RecoveryHigh
        chrome.scanning -> GooseColors.RecoveryMed
        else -> GooseColors.TextSecondary
    }
    val label = when {
        chrome.backfilling -> "SYNC"
        chrome.connected && pct != null -> "$pct%"
        chrome.connected -> "MG"
        chrome.scanning -> "SCAN"
        else -> "MG"
    }

    Row(
        modifier = Modifier
            .height(32.dp)
            .widthIn(min = 38.dp)
            .clip(GooseShapes.Card)
            .goosePressable(pressedScale = 0.96f, onClick = onClick)
            .padding(horizontal = 5.dp)
            .semantics { contentDescription = "MG Strap Hub $label" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(
                fontSize = 10.sp,
                color = if (chrome.connected) GooseColors.Bone else GooseColors.TextSecondary,
            ),
            maxLines = 1,
        )
    }
}

/**
 * Layer C Floating Frosted Pill Dock (`Today`, `Sleep`, `Trends`, `More`).
 * Uses calm warm-glass active tab highlight (Option C) on high-opacity `#141518` pill base.
 * Exact labels preserve `scripts/check emulator-demo` selectors. Zero neon green FAB!
 */
@Composable
fun GooseFloatingPillDock(
    selected: GooseTab,
    onSelect: (GooseTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(GooseShapes.Pill)
                .background(GooseColors.DockFrosted)
                .border(0.5.dp, GooseColors.DockRim, GooseShapes.Pill)
                .padding(horizontal = 6.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            DOCK_ITEMS.forEach { (tab, icon) ->
                val isSelected = tab == selected
                val pillBg by animateColorAsState(
                    targetValue = if (isSelected) GooseColors.DockActiveGlass else Color.Transparent,
                    animationSpec = GooseMotion.ColorTween,
                    label = "dock_bg_${tab.name}",
                )
                val pillRim by animateColorAsState(
                    targetValue = if (isSelected) GooseColors.DockActiveRim else Color.Transparent,
                    animationSpec = GooseMotion.ColorTween,
                    label = "dock_rim_${tab.name}",
                )
                val contentTint by animateColorAsState(
                    targetValue = if (isSelected) GooseColors.Bone else GooseColors.DockInactive,
                    animationSpec = GooseMotion.ColorTween,
                    label = "dock_fg_${tab.name}",
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .clip(GooseShapes.Pill)
                        .background(pillBg)
                        .border(0.5.dp, pillRim, GooseShapes.Pill)
                        .goosePressable(pressedScale = 0.97f, role = Role.Tab) { onSelect(tab) }
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = contentTint,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = tab.label,
                        style = GooseType.Caption.copy(
                            fontSize = 11.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = contentTint,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Layer C Monumental Editorial Dial:
 * Thin `3.5dp` smooth radial track + interruptible spring-animated sweep-gradient active arc +
 * `48sp` light-weight tabular score + tactile press scale. Zero outer card box.
 */
@Composable
fun GooseEditorialDial(
    valueText: String,
    kicker: String,
    statusLine: String? = null,
    fraction: Float?,
    accent: Color,
    diameter: Dp = 196.dp,
    strokeWidth: Dp = 3.5.dp,
    semanticLabel: String? = null,
    onClick: (() -> Unit)? = null,
    centerContent: (@Composable BoxScope.(animatedAccent: Color) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val animatedFractionState = animateFloatAsState(
        targetValue = (fraction ?: 0f).coerceIn(0f, 1f),
        animationSpec = GooseMotion.ArcSpring,
        label = "dial_arc_fraction",
    )
    val animatedAccent by animateColorAsState(
        targetValue = accent,
        animationSpec = GooseMotion.ColorTween,
        label = "dial_accent",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (semanticLabel != null) {
                    Modifier.semantics { contentDescription = semanticLabel }
                } else Modifier,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(diameter)
                .clip(CircleShape)
                .then(
                    if (onClick != null) Modifier.goosePressable(pressedScale = 0.97f, onClick = onClick)
                    else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            val trackSubtle = GooseTheme.tokens.trackSubtle
            val hasFraction = fraction != null
            Spacer(
                modifier = Modifier
                    .size(diameter)
                    .drawWithCache {
                        val strokePx = strokeWidth.toPx()
                        val pad = strokePx + 6.dp.toPx()
                        val arcSize = Size(this.size.width - pad * 2f, this.size.height - pad * 2f)
                        val topLeft = Offset(pad, pad)
                        val startAngle = 135f
                        val maxSweep = 270f
                        val trackStroke = Stroke(
                            width = strokePx,
                            cap = StrokeCap.Round,
                            pathEffect = if (!hasFraction) DIAL_UNSCORED_DASH else null,
                        )
                        val glowStroke = Stroke(width = strokePx * 2.6f, cap = StrokeCap.Round)
                        val arcStroke = Stroke(width = strokePx, cap = StrokeCap.Round)
                        val glowColor = animatedAccent.copy(alpha = 0.22f)
                        val sweepBrush = Brush.sweepGradient(
                            0.0f to animatedAccent.copy(alpha = 0.55f),
                            0.45f to animatedAccent,
                            1.0f to animatedAccent,
                        )
                        val r = arcSize.width / 2f
                        val halfW = this.size.width / 2f
                        val halfH = this.size.height / 2f
                        val dotRadius = strokePx * 1.15f

                        onDrawBehind {
                            drawArc(
                                color = trackSubtle,
                                startAngle = startAngle,
                                sweepAngle = maxSweep,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = trackStroke,
                            )

                            val currentFraction = animatedFractionState.value
                            if (hasFraction && currentFraction > 0.005f) {
                                val sweep = maxSweep * currentFraction.coerceIn(0.02f, 1f)
                                drawArc(
                                    color = glowColor,
                                    startAngle = startAngle,
                                    sweepAngle = sweep,
                                    useCenter = false,
                                    topLeft = topLeft,
                                    size = arcSize,
                                    style = glowStroke,
                                )
                                drawArc(
                                    brush = sweepBrush,
                                    startAngle = startAngle,
                                    sweepAngle = sweep,
                                    useCenter = false,
                                    topLeft = topLeft,
                                    size = arcSize,
                                    style = arcStroke,
                                )
                                val endRad = (startAngle + sweep) * PI / 180.0
                                val cx = halfW + (r * cos(endRad)).toFloat()
                                val cy = halfH + (r * sin(endRad)).toFloat()
                                drawCircle(color = animatedAccent, radius = dotRadius, center = Offset(cx, cy))
                            }
                        }
                    },
            )

            if (centerContent != null) {
                centerContent(animatedAccent)
            } else {
                GooseEditorialDialDefaultCenter(
                    kicker = kicker,
                    valueText = valueText,
                    statusLine = statusLine,
                    hasFraction = hasFraction,
                    animatedAccent = animatedAccent,
                )
            }
        }
    }
}

@Composable
private fun GooseEditorialDialDefaultCenter(
    kicker: String,
    valueText: String,
    statusLine: String?,
    hasFraction: Boolean,
    animatedAccent: Color,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = kicker.uppercase(),
            style = GooseType.MonoLabel.copy(
                fontSize = 10.sp,
                letterSpacing = 1.6.sp,
                color = if (hasFraction) animatedAccent.copy(alpha = 0.9f) else GooseColors.Tertiary,
            ),
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = valueText,
            style = GooseType.HeroLight,
            maxLines = 1,
        )
        if (statusLine != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = statusLine,
                style = GooseType.Caption.copy(color = GooseColors.Muted),
                maxLines = 1,
            )
        }
    }
}

/** Quiet tertiary inline provenance caption with a `5dp` dot (zero bordered pill). */
@Composable
fun GooseProvenanceCaption(
    provenance: GooseDayProvenance?,
    modifier: Modifier = Modifier,
    extraSuffix: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val dotColor = when (provenance) {
        GooseDayProvenance.WhoopCsvImport -> GooseColors.Strain.copy(alpha = 0.75f)
        GooseDayProvenance.MgLive -> GooseColors.LabActive.copy(alpha = 0.85f)
        null -> GooseColors.Tertiary
    }
    val label = buildString {
        append(GooseLogic.formatQuietProvenance(provenance))
        if (!extraSuffix.isNullOrBlank()) {
            append(" · ")
            append(extraSuffix)
        }
    }
    Row(
        modifier = modifier
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(color = GooseColors.Tertiary, fontSize = 11.sp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// =============================================================================
// LAYER A — OBSIDIAN ATHLETIC INSTRUMENT (INLINE SUMMARY INSIDE C)
// =============================================================================

/** Whisper-quiet borderless matte slab (`#111214`, zero border soup). */
@Composable
fun GooseQuietSlab(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(GooseShapes.Sheet)
            .background(GooseColors.Slab)
            .then(
                if (onClick != null) Modifier.goosePressable(pressedScale = 0.985f, onClick = onClick)
                else Modifier,
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        content = content,
    )
}

/**
 * Layer A horizontal performance meter:
 * Label + tabular readout on top, `3dp` hairline track with spring-animated fill bar
 * and optional optimal target-band markers below.
 */
@Composable
fun GooseQuietMeter(
    label: String,
    valueText: String,
    secondaryText: String? = null,
    fraction: Float?,
    accent: Color,
    targetBand: ClosedFloatingPointRange<Float>? = null,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val animatedFillState = animateFloatAsState(
        targetValue = (fraction ?: 0f).coerceIn(0f, 1f),
        animationSpec = GooseMotion.MeterSpring,
        label = "quiet_meter_fill",
    )
    val hasFraction = fraction != null
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) Modifier.goosePressable(pressedScale = 0.985f, onClick = onClick)
                else Modifier,
            )
            .padding(vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = GooseType.Caption.copy(color = GooseColors.Muted, fontSize = 13.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = valueText,
                    style = GooseType.TabularSmall.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = GooseColors.Bone,
                    ),
                    maxLines = 1,
                )
                if (secondaryText != null) {
                    Text(
                        text = secondaryText,
                        style = GooseType.Caption.copy(color = GooseColors.Tertiary, fontSize = 12.sp),
                        maxLines = 1,
                    )
                }
            }
        }
        Spacer(Modifier.height(7.dp))
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (targetBand != null) 7.dp else 3.dp)
                .drawWithCache {
                    val trackH = 3.dp.toPx()
                    val trackY = (size.height - trackH) / 2f
                    val r = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                    val tickStroke = 1.dp.toPx()
                    val bandFillColor = accent.copy(alpha = 0.24f)
                    val bandTickColor = accent.copy(alpha = 0.65f)
                    val bx1 = targetBand?.start?.coerceIn(0f, 1f)?.times(size.width)
                    val bx2 = targetBand?.endInclusive?.coerceIn(0f, 1f)?.times(size.width)
                    onDrawBehind {
                        drawRoundRect(
                            color = GooseColors.Hairline,
                            topLeft = Offset(0f, trackY),
                            size = Size(size.width, trackH),
                            cornerRadius = r,
                        )
                        if (bx1 != null && bx2 != null && bx2 > bx1) {
                            drawRoundRect(
                                color = bandFillColor,
                                topLeft = Offset(bx1, trackY),
                                size = Size(bx2 - bx1, trackH),
                                cornerRadius = r,
                            )
                            drawLine(
                                color = bandTickColor,
                                start = Offset(bx1, 0f),
                                end = Offset(bx1, size.height),
                                strokeWidth = tickStroke,
                            )
                            drawLine(
                                color = bandTickColor,
                                start = Offset(bx2, 0f),
                                end = Offset(bx2, size.height),
                                strokeWidth = tickStroke,
                            )
                        }
                        val fill = animatedFillState.value
                        if (hasFraction && fill > 0.005f) {
                            val fillW = size.width * fill.coerceIn(0.02f, 1f)
                            drawRoundRect(
                                color = accent,
                                topLeft = Offset(0f, trackY),
                                size = Size(fillW, trackH),
                                cornerRadius = r,
                            )
                        }
                    }
                },
        )
    }
}

data class AutonomicColumn(
    val label: String,
    val value: String,
    val delta: String? = null,
    val deltaColor: Color = GooseColors.Tertiary,
    val onClick: (() -> Unit)? = null,
)

/**
 * Layer A 3-column hairline autonomic strip (`HRV | RHR | Resp`) bounded top & bottom by `0.5dp`
 * hairlines with vertical `0.5dp` dividers between columns. Constant 3-line height eliminates
 * vertical layout shift when switching between days with/without 7-day baselines.
 */
@Composable
fun GooseAutonomicStrip(
    columns: List<AutonomicColumn>,
    modifier: Modifier = Modifier,
) {
    val count = columns.size
    val hairlineColor = GooseColors.Hairline
    Column(modifier = modifier.fillMaxWidth()) {
        GooseHairlineDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .drawBehind {
                    if (count > 1) {
                        val strokePx = 0.5.dp.toPx()
                        val padY = 10.dp.toPx()
                        val topY = padY.coerceAtMost(size.height * 0.5f)
                        val botY = (size.height - padY).coerceAtLeast(topY)
                        val cellW = size.width / count.toFloat()
                        for (i in 1 until count) {
                            val x = cellW * i
                            drawLine(
                                color = hairlineColor,
                                start = Offset(x, topY),
                                end = Offset(x, botY),
                                strokeWidth = strokePx,
                            )
                        }
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            columns.forEach { col ->
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .then(
                            if (col.onClick != null) Modifier.goosePressable(pressedScale = 0.97f, onClick = col.onClick)
                            else Modifier,
                        )
                        .padding(horizontal = 8.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = col.label.uppercase(),
                        style = GooseType.Overline.copy(fontSize = 10.sp, color = GooseColors.Tertiary),
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(5.dp))
                    Text(
                        text = col.value,
                        style = GooseType.MetricNumber.copy(fontSize = 17.sp),
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = col.delta ?: "—",
                        style = GooseType.MonoCaption.copy(
                            fontSize = 10.sp,
                            color = if (col.delta != null) col.deltaColor else GooseColors.Tertiary.copy(alpha = 0.45f),
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
        GooseHairlineDivider()
    }
}

/**
 * Layer A / C Hairline List Row:
 * Fixed-width `24dp` leading slot for optical alignment across repeated rows, single-line title
 * (`maxLines = 1, Ellipsis`), single-line detail on line 2, constant minimum height (`58dp`),
 * and immediate press-down feedback (`0.985f`). Zero tinted icon squares!
 */
@Composable
fun GooseHairlineRow(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconTint: Color = GooseColors.Muted,
    leadingDotColor: Color? = null,
    trailingText: String? = null,
    trailingColor: Color = GooseColors.Bone,
    showChevron: Boolean = true,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    subtitleMaxLines: Int = 1,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .then(
                if (onClick != null) Modifier.goosePressable(pressedScale = 0.985f, onClick = onClick)
                else Modifier,
            )
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingDotColor != null || icon != null) {
            Box(
                modifier = Modifier.width(28.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (leadingDotColor != null) {
                    Box(
                        modifier = Modifier
                            .padding(start = 5.dp)
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(leadingDotColor),
                    )
                } else if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = GooseType.CardTitle.copy(fontSize = 15.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = GooseType.Caption.copy(color = GooseColors.Muted),
                    maxLines = subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailingText != null) {
            Spacer(Modifier.width(10.dp))
            Text(
                text = trailingText,
                style = GooseType.TabularSmall.copy(color = trailingColor),
                maxLines = 1,
            )
        }
        if (showChevron && onClick != null) {
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = GooseColors.Tertiary,
                modifier = Modifier.size(17.dp),
            )
        }
    }
}

/** Minimalist section label (quiet uppercase overline + optional right action). */
@Composable
fun GooseSectionHeader(
    title: String,
    trailing: String? = null,
    onTrailingClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title.uppercase(),
            style = GooseType.MonoLabel.copy(color = GooseColors.Tertiary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailing != null) {
            Text(
                text = trailing,
                style = GooseType.MonoCaption.copy(
                    color = if (onTrailingClick != null) GooseColors.Bone else GooseColors.Tertiary,
                ),
                modifier = if (onTrailingClick != null) {
                    Modifier.goosePressable(pressedScale = 0.96f, onClick = onTrailingClick)
                } else Modifier,
                maxLines = 1,
            )
        }
    }
}

/** Minimalist solid-surface underline segment bar with exact label-width `2dp` indicator. */
@Composable
fun <T> GooseUnderlineTabs(
    items: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    backgroundColor: Color = GooseColors.Canvas,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(backgroundColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            items.forEach { (item, label) ->
                val active = item == selected
                val textColor by animateColorAsState(
                    targetValue = if (active) GooseColors.Bone else GooseColors.Tertiary,
                    animationSpec = GooseMotion.ColorTween,
                    label = "tab_text_$label",
                )
                val barColorState = animateColorAsState(
                    targetValue = if (active) GooseColors.Bone else Color.Transparent,
                    animationSpec = GooseMotion.ColorTween,
                    label = "tab_bar_$label",
                )
                Box(
                    modifier = Modifier
                        .goosePressable(pressedScale = 0.97f, role = Role.Tab) { onSelect(item) }
                        .drawBehind {
                            val barColor = barColorState.value
                            if (barColor.alpha > 0f) {
                                val h = 2.dp.toPx()
                                drawRect(
                                    color = barColor,
                                    topLeft = Offset(0f, size.height - h),
                                    size = Size(size.width, h),
                                )
                            }
                        }
                        .padding(top = 8.dp, bottom = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = GooseType.CardTitle.copy(
                            fontSize = 14.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = textColor,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
        GooseHairlineDivider()
    }
}

// =============================================================================
// LAYER B — BRAUN / LEICA TELEMETRY GRID PRIMITIVES
// =============================================================================

/** Matte `#090A0B` full-bleed subpage header with `0.5dp` structural bottom rule. */
@Composable
fun GooseSubpageHeader(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    instrumentMode: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val bg = if (instrumentMode) GooseColors.CanvasInstrument else GooseColors.Canvas
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = GooseColors.Bone,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = GooseType.CardTitle.copy(fontSize = 16.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = if (instrumentMode) GooseType.MonoCaption else GooseType.Caption,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            trailing?.invoke()
        }
        GooseGridRule()
    }
}

/**
 * Layer B Braun / Leica Instrument Panel:
 * Full-bleed matte `#090A0B` section bounded top & bottom by `0.5dp` `GridRule`,
 * with uppercase monospace section header + right-aligned metric badge.
 */
@Composable
fun GooseInstrumentPanel(
    title: String,
    trailing: String? = null,
    trailingColor: Color = GooseColors.Muted,
    onTrailingClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(GooseColors.CanvasInstrument),
    ) {
        GooseGridRule()
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title.uppercase(),
                    style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                    modifier = if (trailing != null && onTrailingClick != null) Modifier.weight(1f) else Modifier,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (trailing != null) {
                    if (onTrailingClick != null) {
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onTrailingClick),
                            contentAlignment = Alignment.CenterEnd,
                        ) {
                            Text(text = trailing, style = GooseType.MonoLabel.copy(color = GooseColors.Bone), maxLines = 1)
                        }
                    } else {
                        Text(text = trailing, style = GooseType.MonoLabel.copy(color = trailingColor), maxLines = 1)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            content()
        }
        GooseGridRule()
    }
}

/**
 * Layer B Chronograph Micro-Tick Bar (10 or 20 discrete vertical segments) with smooth spring progress.
 */
@Composable
fun GooseMicroTickBar(
    fraction: Float?,
    accent: Color,
    segments: Int = 20,
    height: Dp = 14.dp,
    modifier: Modifier = Modifier,
) {
    val animatedFracState = animateFloatAsState(
        targetValue = (fraction ?: 0f).coerceIn(0f, 1f),
        animationSpec = GooseMotion.MeterSpring,
        label = "micro_tick_fraction",
    )
    val hasFraction = fraction != null
    val unlitTickColor = GooseTheme.tokens.trackMicroTickUnlit
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .drawWithCache {
                val count = segments.coerceAtLeast(1)
                val gap = 2.5.dp.toPx()
                val tickW = ((size.width - gap * (count - 1)) / count).coerceAtLeast(1.5.dp.toPx())
                val activeH = size.height
                val idleH = size.height * 0.62f
                val corner = CornerRadius(1.dp.toPx(), 1.dp.toPx())
                val step = tickW + gap

                onDrawBehind {
                    val activeCount = if (!hasFraction) {
                        0
                    } else {
                        GooseLogic.microTickActiveCount(animatedFracState.value, segments)
                    }
                    for (i in 0 until count) {
                        val isLit = i < activeCount
                        val x = i * step
                        val h = if (isLit) activeH else idleH
                        val y = size.height - h
                        drawRoundRect(
                            color = if (isLit) accent else unlitTickColor,
                            topLeft = Offset(x, y),
                            size = Size(tickW, h),
                            cornerRadius = corner,
                        )
                    }
                }
            },
    )
}

data class TraceWindow(
    val startFraction: Float,
    val endFraction: Float,
    val color: Color,
    val label: String? = null,
)

/**
 * Layer B Oscilloscope Continuous Trace:
 * Polyline over `#090A0B` with shaded reference/sleep/activity windows, dashed baseline mean line,
 * optional Y-axis ticks, hollow circular point markers + solid active endpoint (with optional value readout),
 * and mono X-axis ticks.
 */
@Composable
fun GooseOscilloscopeTrace(
    values: List<Pair<Float, Double>>,
    minVal: Double,
    maxVal: Double,
    traceColor: Color,
    modifier: Modifier = Modifier,
    height: Dp = 126.dp,
    horizontalPlotInset: Dp = 0.dp,
    meanLineValue: Double? = null,
    bandRange: Pair<Double, Double>? = null,
    windows: List<TraceWindow> = emptyList(),
    showHollowNodes: Boolean = false,
    xTicks: List<String> = emptyList(),
    positionedXTicks: List<PositionedXTick> = emptyList(),
    highlightLastXTick: Boolean = true,
    yAxisFormatter: ((Double) -> String)? = null,
    highlightLatestValue: ((Double) -> String)? = null,
    /** Optional max normalized X-gap before breaking the polyline & shading [GooseTokens.chartGapOffWrist]. */
    gapThresholdFraction: Float? = null,
) {
    val tokens = GooseTheme.tokens
    val textMeasurer = rememberTextMeasurer()
    val safeMax = remember(values, minVal, maxVal) {
        maxOf(maxVal, values.maxOfOrNull { it.second } ?: maxVal).coerceAtLeast(minVal + 1.0)
    }
    val span = (safeMax - minVal).coerceAtLeast(1.0)
    val midVal = minVal + span * 0.5
    val yLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(fontSize = 9.sp, color = tokens.contentTertiary)
    }
    val latestStyle = remember(traceColor) {
        GooseType.MonoLabel.copy(fontSize = 10.sp, color = traceColor)
    }
    val hasYAxis = yAxisFormatter != null
    val rightGutterDp = if (hasYAxis) 34.dp else 0.dp
    val plotRightGapDp = if (hasYAxis) 10.dp else 0.dp

    val plotDrawModifier = remember(
        values,
        minVal,
        safeMax,
        span,
        midVal,
        traceColor,
        meanLineValue,
        bandRange,
        windows,
        showHollowNodes,
        yAxisFormatter,
        highlightLatestValue,
        gapThresholdFraction,
        horizontalPlotInset,
        rightGutterDp,
        plotRightGapDp,
        yLabelStyle,
        latestStyle,
        tokens,
        textMeasurer,
    ) {
        Modifier.drawWithCache {
            val rightGutter = rightGutterDp.toPx()
            val plotRightGap = plotRightGapDp.toPx()
            val axisStartX = (size.width - rightGutter).coerceAtLeast(40f)
            val w = (axisStartX - plotRightGap).coerceAtLeast(32f)
            val plotInset = horizontalPlotInset.toPx().coerceIn(0f, (w * 0.25f).coerceAtLeast(0f))
            val innerW = (w - plotInset * 2f).coerceAtLeast(24f)
            val h = size.height
            val topPad = if (highlightLatestValue != null) 16.dp.toPx() else 8.dp.toPx()
            val bottomPad = if (highlightLatestValue != null) 24.dp.toPx() else 8.dp.toPx()
            val plotH = (h - topPad - bottomPad).coerceAtLeast(24f)
            fun xFor(xf: Float): Float = plotInset + xf.coerceIn(0f, 1f) * innerW
            fun yFor(v: Double): Float = topPad + plotH * (1f - ((v - minVal) / span).toFloat().coerceIn(0f, 1f))

            val gridStrokePx = 0.5.dp.toPx()
            val meanStrokePx = 0.75.dp.toPx()
            val capBarH = 1.5.dp.toPx()
            val lineStroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
            val hollowStroke = Stroke(width = 1.2.dp.toPx())
            val pillBorderStroke = Stroke(width = 0.5.dp.toPx())
            val hollowRadius = 3.2.dp.toPx()
            val endOuterRadius = 4.5.dp.toPx()
            val endInnerRadius = 3.2.dp.toPx()
            val pillCorner = CornerRadius(6.dp.toPx(), 6.dp.toPx())
            val fillBrush = Brush.verticalGradient(
                listOf(traceColor.copy(alpha = 0.16f), Color.Transparent),
            )
            val meanColor = tokens.contentSecondary.copy(alpha = 0.45f)

            val yTickDraws = ArrayList<Triple<Float, TextLayoutResult?, Offset>>(3)
            val tickValues = listOf(safeMax, midVal, minVal)
            val labelX = axisStartX + 4.dp.toPx()
            tickValues.forEachIndexed { i, tv ->
                val gy = topPad + plotH * (i / 2f)
                val layout = yAxisFormatter?.let { fmt -> textMeasurer.measure(fmt(tv), style = yLabelStyle) }
                val pos = if (layout != null) {
                    Offset(
                        x = labelX,
                        y = (gy - layout.size.height / 2f).coerceIn(0f, (h - layout.size.height).coerceAtLeast(0f)),
                    )
                } else {
                    Offset.Zero
                }
                yTickDraws.add(Triple(gy, layout, pos))
            }

            val gapRects = ArrayList<Pair<Float, Float>>()
            val linePaths = ArrayList<Path>()
            val fillPaths = ArrayList<Path>()
            val allPts = ArrayList<Offset>(values.size)

            if (values.size >= 2) {
                val segments = ArrayList<MutableList<Offset>>()
                var curSeg = mutableListOf(Offset(xFor(values.first().first), yFor(values.first().second)))
                for (i in 1 until values.size) {
                    val prevF = values[i - 1].first
                    val curF = values[i].first
                    val pt = Offset(xFor(curF), yFor(values[i].second))
                    if (gapThresholdFraction != null && (curF - prevF) > gapThresholdFraction) {
                        val gx1 = xFor(prevF)
                        val gx2 = xFor(curF)
                        if (gx2 > gx1) gapRects.add(gx1 to (gx2 - gx1))
                        segments.add(curSeg)
                        curSeg = mutableListOf(pt)
                    } else {
                        curSeg.add(pt)
                    }
                }
                segments.add(curSeg)

                for (seg in segments) {
                    allPts.addAll(seg)
                    if (seg.size >= 2) {
                        val lp = Path().apply {
                            seg.forEachIndexed { idx, p ->
                                if (idx == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
                            }
                        }
                        val fp = Path().apply {
                            moveTo(seg.first().x, topPad + plotH)
                            seg.forEach { p -> lineTo(p.x, p.y) }
                            lineTo(seg.last().x, topPad + plotH)
                            close()
                        }
                        linePaths.add(lp)
                        fillPaths.add(fp)
                    }
                }
            }

            val endPt = allPts.lastOrNull()
            val latestPillLayout: TextLayoutResult?
            val latestPillPos: Offset
            val latestPillSize: Size
            val latestTextPos: Offset
            if (endPt != null && highlightLatestValue != null && values.size >= 2) {
                val latestVal = values.last().second
                val normalizedVal = ((latestVal - minVal) / span).coerceIn(0.0, 1.0)
                val label = highlightLatestValue(latestVal)
                val m = textMeasurer.measure(label, style = latestStyle)
                val pillPadH = 5.dp.toPx()
                val pillPadV = 2.dp.toPx()
                val pillW = m.size.width + pillPadH * 2f
                val pillH = m.size.height + pillPadV * 2f
                val pillX = (endPt.x - pillW / 2f).coerceIn(0f, (w - pillW).coerceAtLeast(0f))
                val pillY = if (normalizedVal < 0.24) {
                    (endPt.y - 10.dp.toPx() - pillH).coerceIn(0f, (h - pillH).coerceAtLeast(0f))
                } else {
                    (endPt.y + 16.dp.toPx() - pillH / 2f).coerceIn(0f, (h - pillH).coerceAtLeast(0f))
                }
                latestPillLayout = m
                latestPillPos = Offset(pillX, pillY)
                latestPillSize = Size(pillW, pillH)
                latestTextPos = Offset(pillX + pillPadH, pillY + pillPadV)
            } else {
                latestPillLayout = null
                latestPillPos = Offset.Zero
                latestPillSize = Size.Zero
                latestTextPos = Offset.Zero
            }

            val meanY = meanLineValue?.let { yFor(it) }
            val bandTop = bandRange?.let { yFor(it.second) }
            val bandBot = bandRange?.let { yFor(it.first) }

            onDrawBehind {
                windows.forEach { win ->
                    val x1 = xFor(win.startFraction)
                    val x2 = xFor(win.endFraction)
                    if (x2 > x1) {
                        val fillColor = if (win.color.alpha < 0.99f) win.color else win.color.copy(alpha = 0.20f)
                        drawRect(
                            color = fillColor,
                            topLeft = Offset(x1, topPad),
                            size = Size(x2 - x1, plotH),
                        )
                        drawRect(
                            color = win.color.copy(alpha = 0.65f),
                            topLeft = Offset(x1, topPad),
                            size = Size(x2 - x1, capBarH),
                        )
                    }
                }

                if (bandTop != null && bandBot != null && bandBot > bandTop) {
                    drawRect(
                        color = tokens.surfaceSlabWash,
                        topLeft = Offset(0f, bandTop),
                        size = Size(w, bandBot - bandTop),
                    )
                }

                for ((gy, layout, pos) in yTickDraws) {
                    drawLine(
                        color = tokens.borderHairline,
                        start = Offset(0f, gy),
                        end = Offset(w, gy),
                        strokeWidth = gridStrokePx,
                    )
                    if (layout != null) {
                        drawText(textLayoutResult = layout, topLeft = pos)
                    }
                }

                if (meanY != null) {
                    drawLine(
                        color = meanColor,
                        start = Offset(0f, meanY),
                        end = Offset(w, meanY),
                        strokeWidth = meanStrokePx,
                        pathEffect = TRACE_MEAN_DASH,
                    )
                }

                for ((gx1, gw) in gapRects) {
                    drawRect(
                        color = tokens.chartGapOffWrist,
                        topLeft = Offset(gx1, topPad),
                        size = Size(gw, plotH),
                    )
                }

                for (i in linePaths.indices) {
                    drawPath(path = fillPaths[i], brush = fillBrush)
                    drawPath(path = linePaths[i], color = traceColor, style = lineStroke)
                }

                if (showHollowNodes && allPts.size >= 2) {
                    for (i in 0 until allPts.lastIndex) {
                        val p = allPts[i]
                        drawCircle(color = tokens.surfaceInstrument, radius = hollowRadius, center = p)
                        drawCircle(color = traceColor, radius = hollowRadius, center = p, style = hollowStroke)
                    }
                }

                if (endPt != null) {
                    drawCircle(color = tokens.surfaceInstrument, radius = endOuterRadius, center = endPt)
                    drawCircle(color = traceColor, radius = endInnerRadius, center = endPt)
                }

                if (latestPillLayout != null) {
                    drawRoundRect(
                        color = tokens.surfaceInstrument,
                        topLeft = latestPillPos,
                        size = latestPillSize,
                        cornerRadius = pillCorner,
                    )
                    drawRoundRect(
                        color = tokens.borderGridRule,
                        topLeft = latestPillPos,
                        size = latestPillSize,
                        cornerRadius = pillCorner,
                        style = pillBorderStroke,
                    )
                    drawText(textLayoutResult = latestPillLayout, topLeft = latestTextPos)
                }
            }
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(height)
                .then(plotDrawModifier),
        )
        if (positionedXTicks.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            val xStyle = remember(tokens.contentTertiary) {
                GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary)
            }
            val xTicksDrawModifier = remember(positionedXTicks, xStyle, textMeasurer) {
                Modifier.drawWithCache {
                    val measured = positionedXTicks.map { tick ->
                        val m = textMeasurer.measure(tick.label, style = xStyle)
                        val rawX = (tick.fraction.toFloat() * size.width) - m.size.width / 2f
                        val clamped = rawX.coerceIn(0f, (size.width - m.size.width).coerceAtLeast(0f))
                        m to Offset(clamped, 0f)
                    }
                    onDrawBehind {
                        for ((m, pos) in measured) {
                            drawText(m, topLeft = pos)
                        }
                    }
                }
            }
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(16.dp)
                    .padding(start = horizontalPlotInset, end = rightGutterDp + plotRightGapDp + horizontalPlotInset)
                    .then(xTicksDrawModifier),
            )
        } else if (xTicks.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = horizontalPlotInset, end = rightGutterDp + plotRightGapDp + horizontalPlotInset),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                xTicks.forEachIndexed { idx, tick ->
                    Text(
                        text = tick,
                        style = GooseType.MonoCaption.copy(
                            fontSize = 10.sp,
                            color = if (highlightLastXTick && idx == xTicks.lastIndex) {
                                tokens.contentPrimary
                            } else {
                                tokens.contentTertiary
                            },
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Subtle Layer B bottom-edge fade scrim (`20.dp` gradient from Transparent to [surfaceColor])
 * overlaid at the bottom of a scrollable viewport right above `navigationBarsPadding()` so
 * content near the bottom fold softens cleanly instead of slicing mid-descender at the gesture bar.
 */
@Composable
fun GooseBottomEdgeScrim(
    modifier: Modifier = Modifier,
    surfaceColor: Color = GooseTheme.tokens.surfaceInstrument,
    height: Dp = 20.dp,
) {
    val scrimBrush = remember(surfaceColor) {
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.0f to Color.Transparent,
                0.65f to surfaceColor.copy(alpha = 0.72f),
                1.0f to surfaceColor,
            ),
        )
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .background(scrimBrush),
    )
}

/**
 * Layer B 3-column monospace-aligned key / value / delta row with subtle dashed rule,
 * 42dp minimum height, increased to 48dp when actionable.
 */
@Composable
fun GooseInstrumentKvRow(
    key: String,
    value: String,
    delta: String? = null,
    deltaColor: Color = GooseColors.Muted,
    valueColor: Color = GooseColors.Bone,
    leadingDotColor: Color? = null,
    showRule: Boolean = true,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (onClick != null) 48.dp else 42.dp)
                .then(
                    if (onClick != null) Modifier.goosePressable(pressedScale = 0.985f, onClick = onClick)
                    else Modifier,
                )
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingDotColor != null) {
                Box(
                    modifier = Modifier.width(16.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(leadingDotColor),
                    )
                }
            }
            Text(
                text = key,
                style = GooseType.MonoCaption.copy(color = GooseColors.Muted, fontSize = 12.sp),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                style = GooseType.MonoValue.copy(color = valueColor),
                maxLines = 1,
            )
            if (delta != null) {
                Spacer(Modifier.width(12.dp))
                Text(
                    text = delta,
                    style = GooseType.MonoCaption.copy(color = deltaColor, fontSize = 11.sp),
                    maxLines = 1,
                )
            }
        }
        if (showRule) {
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .drawBehind {
                        drawLine(
                            color = GooseColors.Hairline,
                            start = Offset(0f, 0.5f),
                            end = Offset(size.width, 0.5f),
                            strokeWidth = 0.5.dp.toPx(),
                            pathEffect = KV_RULE_DASH,
                        )
                    },
            )
        }
    }
}

// =============================================================================
// REFINED DOMAIN ROWS (FIXED SCAN HEIGHT, SINGLE-LINE TITLES, ZERO SLOP)
// =============================================================================

internal data class VitalRowDisplay(
    val valueText: String,
    val formattedDelta: String?,
    val captionLine: String,
    val statusLabel: String,
    val statusColor: Color,
)

/** A populated daily SpO₂ value alone cannot establish that the night has a verified reading. */
internal fun resolveVitalRowDisplay(
    vital: Vital,
    captionOverride: String?,
    spo2State: Spo2NightState = Spo2NightState.ABSENT,
): VitalRowDisplay {
    val suppressSpo2 = vital.key == "spo2" && !GooseVitalRangeMath.allowSpo2Plot(
        isEstimate = vital.isEstimate,
        isNoData = vital.value == null || vital.direction == VitalDirection.NO_DATA,
        state = spo2State,
    )
    if (suppressSpo2) {
        val (status, caption) = when {
            spo2State == Spo2NightState.TOGGLE_OFF -> "OFF" to "SpO₂ disabled on strap"
            vital.isEstimate -> "NO DATA" to "Uncalibrated SpO₂ estimate"
            spo2State == Spo2NightState.ZERO_VALID -> "NO DATA" to "No valid overnight SpO₂"
            else -> "NO DATA" to "No verified SpO₂ reading"
        }
        return VitalRowDisplay(
            valueText = "—", formattedDelta = null, captionLine = caption,
            statusLabel = status,
            statusColor = GooseColors.Tertiary,
        )
    }
    val (statusLabel, statusColor) = when {
        vital.isEstimate && vital.value != null -> "ESTIMATE" to GooseColors.Tertiary
        vital.direction == VitalDirection.FAVORABLE -> "FAVORABLE" to GooseColors.RecoveryHigh
        vital.direction == VitalDirection.IN_RANGE -> "IN RANGE" to GooseColors.RecoveryHigh
        vital.direction == VitalDirection.ADVERSE -> "OUTSIDE" to GooseColors.Warning
        else -> "NO DATA" to GooseColors.Tertiary
    }
    return VitalRowDisplay(
        valueText = GooseLogic.formatVitalValue(vital.formattedValue),
        formattedDelta = GooseLogic.formatVitalDelta(vital.deltaText, vital.unit),
        captionLine = captionOverride ?: GooseLogic.normalizeVitalRangeCaption(vital.rangeCaption) ?: vital.missingCaption,
        statusLabel = statusLabel,
        statusColor = statusColor,
    )
}

/** Bare monochrome icon + tabular strain readout (fixed slot, single-line title). */
@Composable
fun GooseActivityRow(
    workout: WorkoutRow,
    onClick: (() -> Unit)? = null,
) {
    val durationMin = (workout.durationS ?: (workout.endTs - workout.startTs).toDouble()) / 60.0
    val timeWindow = "${GooseLogic.formatEpochTime(workout.startTs)} – ${GooseLogic.formatEpochTime(workout.endTs)}"
    val sportLower = workout.sport.lowercase()
    val icon = when {
        sportLower.contains("cycl") || sportLower.contains("bike") ||
            sportLower.contains("biking") || sportLower.contains("spin") ||
            sportLower.contains("ride") -> Icons.AutoMirrored.Rounded.DirectionsBike
        sportLower.contains("strength") || sportLower.contains("weight") ||
            sportLower.contains("lift") -> Icons.Rounded.FitnessCenter
        else -> Icons.AutoMirrored.Rounded.DirectionsRun
    }

    val strainText = workout.strain?.let { GooseLogic.formatStrainFromEffort(it) }
    val subtitle = "$timeWindow · ${GooseLogic.formatDurationMinutes(durationMin)}" +
        (workout.avgHr?.let { " · $it bpm" } ?: "")

    GooseHairlineRow(
        icon = icon,
        iconTint = GooseColors.Muted,
        title = workout.sport.replaceFirstChar { it.uppercaseChar() },
        subtitle = subtitle,
        trailingText = strainText,
        trailingColor = GooseColors.Bone,
        showChevron = onClick != null,
        onClick = onClick,
    )
}

/**
 * Canonical pill-shaped live status chip shared by active capture flows (IMU & Clasp ECG).
 * Preserves a `48dp` minimum touch height, [GooseShapes.Pill], `0.5dp` hairline border,
 * `6dp` status indicator dot, and [GooseType.MonoLabel] typography.
 */
@Composable
fun GooseLiveStatusPill(
    label: String,
    accentColor: Color,
    borderColor: Color = GooseTheme.tokens.borderGridRule,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val semanticsModifier = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(GooseShapes.Pill)
            .background(tokens.surfaceElevated)
            .border(0.5.dp, borderColor, GooseShapes.Pill)
            .goosePressable(pressedScale = 0.96f, onClick = onClick)
            .then(semanticsModifier)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(accentColor),
        )
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
            maxLines = 1,
        )
    }
}
