package com.noop.ui.goose

import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.GooseLogic
import com.noop.ui.GooseDockItem
import com.noop.ui.GooseTab
import com.noop.ui.GooseDayProvenance
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Medication
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.dp
import com.noop.data.WorkoutRow
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.ui.StrapStatusChrome
import com.noop.ui.Vital
import com.noop.ui.VitalDirection
import com.noop.ui.designsystem.GooseMotion as DesignMotion
import com.noop.ui.designsystem.goosePressScale
import com.noop.ui.designsystem.goosePressable as designGoosePressable
import com.noop.vitals.Spo2HonestyGuard.Spo2NightState
import com.noop.core.CoreChargeRange
import java.util.Locale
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

private val DOCK_ITEMS: List<Pair<GooseDockItem, ImageVector>> = listOf(
    GooseDockItem.Today to Icons.Rounded.Home,
    GooseDockItem.Doses to Icons.Rounded.Medication,
    GooseDockItem.Food to Icons.Rounded.Restaurant,
    GooseDockItem.Trends to Icons.AutoMirrored.Rounded.ShowChart,
    GooseDockItem.More to Icons.Rounded.Menu,
)

private val DIAL_UNSCORED_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 10f))
private val KV_RULE_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))

/**
 * Immediate tactile press-down scale feedback (`0.97f` interruptible spring) backed by
 * [com.noop.ui.designsystem.goosePressable].
 */
fun Modifier.goosePressable(
    enabled: Boolean = true,
    pressedScale: Float = DesignMotion.PRESS_SCALE,
    role: Role? = Role.Button,
    onClick: () -> Unit,
): Modifier = this.designGoosePressable(
    enabled = enabled,
    pressedScale = pressedScale,
    role = role,
    onClick = onClick,
)

// =============================================================================
// SHARED STRUCTURAL RULES, ACTIONS & UNIFIED EMPTY/STATUS GRAMMAR
// =============================================================================

@Composable
fun GooseHairlineDivider(
    modifier: Modifier = Modifier,
    color: Color = GooseTheme.tokens.borderGraticuleFaint,
) {
    HorizontalDivider(modifier = modifier, thickness = 0.5.dp, color = color)
}

@Composable
fun GooseGridRule(
    modifier: Modifier = Modifier,
    color: Color = GooseTheme.tokens.borderGraticule,
) {
    HorizontalDivider(modifier = modifier, thickness = 0.5.dp, color = color)
}

/**
 * Primary CTA: `Ink100` fill with `#030406` void ink (or void fill with faint graticule border when disabled),
 * a 48 dp touch height and `0.97f` tactile press spring.
 */
@Composable
fun GoosePrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    applyPressScale: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    val reducedMotion = LocalGooseReducedMotion.current
    val bg by animateColorAsState(
        targetValue = if (enabled) tokens.surfaceActionPrimary else tokens.surfaceVoid,
        animationSpec = DesignMotion.specOrSnap(reducedMotion, GooseMotion.ColorTween),
        label = "primary_btn_bg",
    )
    val fg = if (enabled) tokens.contentOnActionPrimary else tokens.contentTertiary
    val borderColor = if (enabled) tokens.borderGraticule else tokens.borderGraticuleFaint
    Row(
        modifier = modifier
            .heightIn(min = GooseHeader.Slot)
            .clip(GooseShapes.Panel)
            .background(bg)
            .border(0.5.dp, borderColor, GooseShapes.Panel)
            .then(
                if (applyPressScale) {
                    Modifier.goosePressable(enabled = enabled, pressedScale = DesignMotion.PRESS_SCALE, onClick = onClick)
                } else {
                    Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                },
            )
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = text,
            style = GooseType.TabularSmall.copy(
                fontWeight = FontWeight.SemiBold,
                color = fg,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Quiet 0.5dp graticule-hairline ghost button over `#030406` void for secondary actions, at least 48 dp tall. */
@Composable
fun GooseGhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accent: Color = GooseTheme.tokens.contentPrimary,
    containerColor: Color = GooseTheme.tokens.surfaceVoid,
    borderColor: Color = GooseTheme.tokens.borderGraticule,
    icon: ImageVector? = null,
    applyPressScale: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    val fg = if (enabled) accent else tokens.contentTertiary
    val resolvedBorder = if (enabled) borderColor else tokens.borderGraticuleFaint
    Row(
        modifier = modifier
            .heightIn(min = GooseHeader.Slot)
            .clip(GooseShapes.Panel)
            .background(containerColor)
            .border(0.5.dp, resolvedBorder, GooseShapes.Panel)
            .then(
                if (applyPressScale) {
                    Modifier.goosePressable(enabled = enabled, pressedScale = DesignMotion.PRESS_SCALE, onClick = onClick)
                } else {
                    Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                },
            )
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = text,
            style = GooseType.TabularSmall.copy(
                fontWeight = FontWeight.Medium,
                color = fg,
            ),
            maxLines = 2,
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
    dotColor: Color = GooseTheme.tokens.contentTertiary,
    detailMaxLines: Int = 1,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceVoid)
            .heightIn(min = if (detail.isNullOrBlank()) GooseHeader.Slot else 52.dp)
            .then(
                if (onAction != null) Modifier.goosePressable(pressedScale = 0.985f, onClick = onAction)
                else Modifier,
            )
            .padding(vertical = if (onAction != null) GooseSpacing.S8 else GooseSpacing.S12),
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
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = detail,
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    maxLines = detailMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.width(12.dp))
            GooseTextDoor(text = "$actionLabel ›", onClick = onAction)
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
    val tokens = GooseTheme.tokens
    if (secondaryActionLabel == null || onSecondaryAction == null) {
        GooseStatusStrip(
            title = title,
            detail = reason,
            dotColor = tokens.contentTertiary,
            detailMaxLines = reasonMaxLines,
            actionLabel = actionLabel,
            onAction = onAction,
            modifier = modifier,
        )
    } else {
        GooseQuietSlab(modifier = modifier) {
            Text(
                text = title,
                style = GooseType.CardTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!reason.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = reason,
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(16.dp))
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
    /** The status slot: a 48 dp text door in the right group (for example "Offline", "24h load ›"). Null draws nothing. */
    statusText: String? = null,
    onStatusClick: (() -> Unit)? = null,
    provenanceNote: String? = null,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceCanvas)
            .statusBarsPadding(),
    ) {
        Layout(modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S8), content = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(min = 48.dp)
                        .heightIn(min = 48.dp)
                        .clip(CircleShape)
                        .goosePressable(pressedScale = 0.94f, onClick = onOpenSettings)
                        .semantics { contentDescription = "Settings and Profile" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Person,
                        contentDescription = null,
                        tint = tokens.contentSecondary,
                        modifier = Modifier.size(19.dp),
                    )
                }
                if (onOpenTelemetryGrid != null) {
                    Box(
                        modifier = Modifier
                            .widthIn(min = 48.dp)
                            .heightIn(min = 48.dp)
                            .goosePressable(pressedScale = 0.95f, onClick = onOpenTelemetryGrid)
                            .semantics { contentDescription = "Open Telemetry Grid" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(GooseShapes.Control)
                                .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.GridView,
                                contentDescription = null,
                                tint = tokens.contentSecondary,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }
            }

            Box(contentAlignment = Alignment.Center) {
                if (titleOverride != null) {
                    Text(
                        text = titleOverride,
                        style = GooseType.HeaderTitle,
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
                                .size(48.dp)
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
                            style = GooseType.CardTitle.copy(color = GooseTheme.tokens.contentPrimary),
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .clickable(enabled = onResetToday != null) { onResetToday?.invoke() }
                                .padding(horizontal = GooseSpacing.S4, vertical = GooseSpacing.S8),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Box(
                            modifier = Modifier
                                .size(48.dp)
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
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (statusText != null) {
                    GooseTextDoor(text = statusText, onClick = onStatusClick)
                }
                GooseStrapStatusDot(
                    chrome = chrome,
                    onClick = onOpenStrapHub,
                    provenanceNote = provenanceNote,
                    modifier = Modifier.weight(1f, fill = false),
                )

                if (onActionClick != null) {
                    Box(
                        modifier = Modifier
                            .widthIn(min = 48.dp)
                            .heightIn(min = 48.dp)
                            .goosePressable(pressedScale = 0.95f, onClick = onActionClick)
                            .semantics { contentDescription = "Add activity or log journal" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(tokens.surfaceSlab)
                                .border(0.5.dp, tokens.borderDock, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = null,
                                tint = tokens.contentPrimary,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    }
                }
            }
        }) { children, constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val left = children[0].measure(loose)
            val date = children[1].measure(loose)
            val width = constraints.maxWidth
            val maxRightW = (width - left.width - 8.dp.roundToPx()).coerceAtLeast(48.dp.roundToPx())
            val right = children[2].measure(loose.copy(maxWidth = maxRightW))
            val sideWidth = maxOf(left.width, right.width)
            val stacked = date.width + 2 * (sideWidth + 8.dp.roundToPx()) > width
            val toolsHeight = maxOf(48.dp.roundToPx(), left.height, right.height)
            val height = if (stacked) toolsHeight + date.height else maxOf(GooseHeader.Height.roundToPx(), toolsHeight, date.height)
            layout(width, height) {
                val sideHeight = if (stacked) toolsHeight else height
                left.placeRelative(0, (sideHeight - left.height) / 2)
                right.placeRelative(width - right.width, (sideHeight - right.height) / 2)
                date.placeRelative((width - date.width) / 2, if (stacked) toolsHeight else (height - date.height) / 2)
            }
        }
        if (showDivider) {
            GooseHairlineDivider()
        }
    }
}

/** Quiet inline MG strap dot + readout with 48 dp touch target and honest offline provenance. */
@Composable
fun GooseStrapStatusDot(
    chrome: StrapStatusChrome,
    onClick: () -> Unit,
    provenanceNote: String? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val pct = chrome.batteryPct?.roundToInt()
    val dotColor = when {
        chrome.backfilling || chrome.analyzingHistory -> tokens.signalStrain
        chrome.connected && (pct ?: 100) <= 20 -> tokens.signalRecoveryLow
        chrome.connected -> tokens.signalRecoveryHigh
        chrome.scanning -> tokens.signalRecoveryMid
        else -> tokens.contentSecondary
    }
    val label = when {
        chrome.backfilling -> "SYNC"
        chrome.connected && pct != null -> "$pct%"
        chrome.connected -> "LINKED"
        chrome.scanning -> "SCAN"
        else -> GooseSourceLabel.formatTopBarOfflineBadge(
            lastSyncEpochSec = chrome.syncAtForStatus,
            nowEpochSec = System.currentTimeMillis() / 1000L,
            provenanceNote = provenanceNote,
        )
    }

    Row(
        modifier = modifier
            .widthIn(min = 48.dp)
            .heightIn(min = 48.dp)
            .clip(GooseShapes.Card)
            .goosePressable(pressedScale = 0.96f, onClick = onClick)
            .padding(horizontal = GooseSpacing.S8)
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
            style = GooseType.Caption.copy(
                color = if (chrome.connected) tokens.contentPrimary else tokens.contentSecondary,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Whisper floating bottom dock (`Today`, `Doses`, `Food`, `Trends`, `More`).
 * Borderless over void canvas using [GooseTokens.contentDockInactive] when unselected and
 * [GooseTokens.contentPrimary] when active, preserving all labels whole across font scales.
 */
@Composable
fun GooseFloatingPillDock(
    selected: GooseTab,
    onSelect: (GooseDockItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val selectedItem = GooseDockItem.forTab(selected)
    val reducedMotion = LocalGooseReducedMotion.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S8),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Transparent)
                .padding(horizontal = GooseSpacing.S8, vertical = GooseSpacing.S4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            DOCK_ITEMS.forEach { (tab, icon) ->
                val isSelected = tab == selectedItem
                val interactionSource = remember { MutableInteractionSource() }
                val isPressed by interactionSource.collectIsPressedAsState()
                val isActive = isSelected || isPressed
                val targetTint = if (isActive) tokens.contentPrimary else tokens.contentDockInactive
                val contentTint by animateColorAsState(
                    targetValue = targetTint,
                    animationSpec = DesignMotion.specOrSnap(
                        reducedMotion = reducedMotion,
                        spec = GooseMotion.ColorTween,
                    ),
                    label = "dock_tint_${tab.name}",
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .goosePressScale(
                            pressedScale = DesignMotion.PRESS_SCALE,
                            reducedMotion = reducedMotion,
                        )
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            role = Role.Tab,
                            onClick = { onSelect(tab) },
                        )
                        .semantics { this.selected = isSelected }
                        .padding(horizontal = GooseSpacing.S4, vertical = GooseSpacing.S4),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = contentTint,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = tab.label,
                        style = GooseType.Caption.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = contentTint,
                        ),
                        maxLines = 1,
                        softWrap = false,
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
    val tokens = GooseTheme.tokens
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = kicker.uppercase(),
            style = GooseType.Overline.copy(
                color = if (hasFraction) animatedAccent.copy(alpha = 0.9f) else tokens.contentTertiary,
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
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                maxLines = 1,
            )
        }
    }
}

// =============================================================================
// LAYER A — OBSIDIAN ATHLETIC INSTRUMENT (INLINE SUMMARY INSIDE C)
// =============================================================================

/** Void slab with `0.5dp` graticule hairline. */
@Composable
fun GooseQuietSlab(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(GooseShapes.Sheet)
            .background(tokens.surfaceVoid)
            .border(0.5.dp, tokens.borderGraticuleFaint, GooseShapes.Sheet)
            .then(
                if (onClick != null) Modifier.goosePressable(pressedScale = 0.985f, onClick = onClick)
                else Modifier,
            )
            .padding(horizontal = 16.dp, vertical = 16.dp),
        content = content,
    )
}

/**
 * Layer A / C Hairline List Row:
 * Fixed-width `24dp` leading slot for optical alignment across repeated rows, single-line title
 * (`maxLines = 1, Ellipsis`), single-line detail on line 2, constant minimum height (`56dp`),
 * and immediate press-down feedback (`0.985f`). Zero tinted icon squares!
 */
@Composable
fun GooseHairlineRow(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconTint: Color = GooseTheme.tokens.contentSecondary,
    leadingDotColor: Color? = null,
    trailingText: String? = null,
    trailingColor: Color = GooseTheme.tokens.contentPrimary,
    showChevron: Boolean = true,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    subtitleMaxLines: Int = 2,
    /** Non-null for an expand-in-place row: false draws the closed glyph, true the open one. Never a chevron. */
    expanded: Boolean? = null,
    /** Null draws the subtitle in secondary ink. */
    subtitleColor: Color? = null,
    /** A small figure immediately left of the trailing text (a [GooseSparkline]). */
    trailingContent: (@Composable () -> Unit)? = null,
    /** A figure under the subtitle, inside the text column (a proportion bar, a [GooseDivergingEffectBar]). */
    belowContent: (@Composable () -> Unit)? = null,
    /** With a chevron: the chevron gets its own 48 dp target, so the row body can act in place and the chevron open the page. */
    onTrailingClick: (() -> Unit)? = null,
    /** A timed record's time: measured from the widest clock string at normal scale, or stacked cleanly above title at >1.15x. */
    timeText: String? = null,
    /** Optional optical 0.5dp pulse ring around the leading dot indicator. */
    pulseRingColor: Color? = null,
    /** Set false when the caller (e.g. `GooseRecordRow`) already attaches [goosePressScale]. */
    applyPressScale: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    val reducedMotion = LocalGooseReducedMotion.current
    val pulseProgress = if (pulseRingColor != null && !reducedMotion) {
        val transition = rememberInfiniteTransition(label = "row_pulse")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1600, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "row_pulse_progress",
        ).value
    } else if (pulseRingColor != null) {
        0.35f
    } else {
        0f
    }
    // The chevron's 48 dp target sits inside the row's usual 56 dp: it takes 8 dp of the row's padding, the text keeps its 12.
    val ownChevron = onTrailingClick != null && showChevron && expanded == null
    val density = androidx.compose.ui.platform.LocalDensity.current
    val stackTimeAboveTitle = timeText != null && density.fontScale > 1.15f
    val textMeasurer = rememberTextMeasurer()
    val timeColumnWidth = if (timeText != null && !stackTimeAboveTitle) {
        if (timeText.any { it.isLetter() }) {
            val widestPx = remember(density.density, density.fontScale, textMeasurer) {
                textMeasurer.measure("12:45 PM", style = GooseType.Caption).size.width
            }
            val measuredDp = with(density) { widestPx.toDp() } + 24.dp
            if (measuredDp > GooseRecordTimeColumn) measuredDp else GooseRecordTimeColumn
        } else {
            GooseRecordTimeColumn
        }
    } else GooseRecordTimeColumn
    val resolvedDotColor = leadingDotColor ?: pulseRingColor
    val dotPulseModifier = if (pulseRingColor != null) {
        Modifier.drawBehind {
            val strokePx = 0.5.dp.toPx()
            val radius = 3.5.dp.toPx() + pulseProgress * 5.dp.toPx()
            val alpha = (1f - pulseProgress).coerceIn(0f, 1f) * 0.85f
            drawCircle(
                color = pulseRingColor.copy(alpha = alpha),
                radius = radius,
                style = Stroke(width = strokePx),
            )
        }
    } else {
        Modifier
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceVoid)
            .heightIn(min = 56.dp)
            .then(
                when {
                    onClick != null && applyPressScale ->
                        Modifier.goosePressable(pressedScale = 0.985f, onClick = onClick)
                    onClick != null ->
                        Modifier.clickable(role = Role.Button, onClick = onClick)
                    else -> Modifier
                },
            )
            .padding(vertical = if (ownChevron) 4.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (timeText != null && !stackTimeAboveTitle) {
            Row(Modifier.width(timeColumnWidth), verticalAlignment = Alignment.CenterVertically) {
                Text(timeText, style = GooseType.Caption, maxLines = 1, softWrap = false)
                Spacer(Modifier.weight(1f))
                if (resolvedDotColor != null) {
                    Box(
                        Modifier
                            .padding(end = GooseSpacing.S8)
                            .size(7.dp)
                            .then(dotPulseModifier)
                            .clip(CircleShape)
                            .background(resolvedDotColor),
                    )
                }
            }
        } else if (timeText == null && (resolvedDotColor != null || icon != null)) {
            Box(
                modifier = Modifier.width(28.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (resolvedDotColor != null) {
                    Box(
                        modifier = Modifier
                            .padding(start = 4.dp)
                            .size(7.dp)
                            .then(dotPulseModifier)
                            .clip(CircleShape)
                            .background(resolvedDotColor),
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
        Column(modifier = Modifier.weight(1f).padding(vertical = if (ownChevron) 8.dp else 0.dp)) {
            if (stackTimeAboveTitle) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (resolvedDotColor != null) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .then(dotPulseModifier)
                                .clip(CircleShape)
                                .background(resolvedDotColor),
                        )
                    }
                    Text(timeText!!, style = GooseType.Caption, maxLines = 1, softWrap = false)
                }
                Spacer(Modifier.height(2.dp))
            }
            Text(
                text = title,
                style = GooseType.CardTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    style = GooseType.Caption.copy(color = subtitleColor ?: tokens.contentSecondary),
                    maxLines = subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (belowContent != null) {
                Spacer(Modifier.height(6.dp))
                belowContent()
            }
        }
        if (trailingContent != null) {
            Spacer(Modifier.width(12.dp))
            trailingContent()
        }
        if (trailingText != null) {
            Spacer(Modifier.width(if (trailingContent != null) 8.dp else 12.dp))
            Text(
                text = trailingText,
                style = GooseType.TabularSmall.copy(color = trailingColor),
                maxLines = 1,
            )
        }
        if (expanded != null) {
            Spacer(Modifier.width(GooseSpacing.S8))
            GooseExpandGlyph(expanded)
        } else if (ownChevron) {
            Box(
                modifier = Modifier
                    .size(GooseHeader.Slot)
                    .semantics { contentDescription = "Open $title" }
                    .goosePressable(pressedScale = 0.9f, role = Role.Button, onClick = onTrailingClick!!),
                contentAlignment = Alignment.CenterEnd,
            ) { GooseChevronGlyph() }
        } else if (showChevron && onClick != null) {
            Spacer(Modifier.width(GooseSpacing.S8))
            GooseChevronGlyph()
        }
    }
}

/** The time column of a timed record row: 52 dp, so the title sits at x 68 on the 16 dp page edge. */
private val GooseRecordTimeColumn = 52.dp

/** Where a diverging bar starts and ends as fractions of its width: from the centre tick towards [value] (-1 to 1). */
internal fun divergingBarSpan(value: Double): Pair<Float, Float> {
    if (!value.isFinite()) return 0.5f to 0.5f
    val v = value.coerceIn(-1.0, 1.0).toFloat()
    return if (v >= 0f) 0.5f to (0.5f + v * 0.5f) else (0.5f + v * 0.5f) to 0.5f
}

/** Where a CI whisker starts and ends as fractions of the bar's width: each end mapped on its own, so an interval that does not cross zero stays clear of the centre tick. */
internal fun divergingWhiskerSpan(ci: ClosedFloatingPointRange<Double>): Pair<Float, Float>? {
    if (!ci.start.isFinite() || !ci.endInclusive.isFinite()) return null
    val a = 0.5f + ci.start.coerceIn(-1.0, 1.0).toFloat() * 0.5f
    val b = 0.5f + ci.endInclusive.coerceIn(-1.0, 1.0).toFloat() * 0.5f
    return minOf(a, b) to maxOf(a, b)
}

/**
 * The one diverging effect bar: [value] (-1 to 1) drawn from the centre tick over a hairline rule, with an optional
 * [ci] whisker on the same scale. A correlation's r, or a journal effect with its 95% CI.
 */
@Composable
fun GooseDivergingEffectBar(
    value: Double,
    color: Color,
    modifier: Modifier = Modifier,
    ci: ClosedFloatingPointRange<Double>? = null,
) {
    val tokens = GooseTheme.tokens
    val resolvedColor = if (ci != null && ci.start.isFinite() && ci.endInclusive.isFinite() &&
        ci.start <= 0.0 && ci.endInclusive >= 0.0
    ) {
        tokens.signalNeutralSilver
    } else {
        color
    }
    val draw = remember(value, ci, resolvedColor, tokens) {
        Modifier.drawWithCache {
            // A 4 dp inset each side, so a value or whisker at +-1 never touches the row edge.
            val inset = GooseSpacing.S4.toPx()
            val w = (size.width - inset * 2f).coerceAtLeast(1f)
            fun x(f: Float) = inset + f * w
            val (start, end) = divergingBarSpan(value)
            val midX = x(0.5f)
            val midY = size.height / 2f
            val barW = ((end - start) * w).coerceAtLeast(2.dp.toPx())
            val corner = CornerRadius(2.dp.toPx(), 2.dp.toPx())
            val whisker = ci?.let(::divergingWhiskerSpan)?.let { (lo, hi) -> x(lo) to x(hi) }
            val ciColor = tokens.contentPrimary.copy(alpha = 0.7f)
            onDrawBehind {
                drawLine(tokens.borderGridRule, Offset(inset, midY), Offset(size.width - inset, midY), 1.dp.toPx())
                drawLine(tokens.contentTertiary, Offset(midX, 1.dp.toPx()), Offset(midX, size.height - 1.dp.toPx()), 1.dp.toPx())
                drawRoundRect(resolvedColor, Offset(x(start), midY - 3.dp.toPx()), Size(barW, 6.dp.toPx()), corner)
                whisker?.let { (lo, hi) -> drawLine(ciColor, Offset(lo, midY), Offset(hi, midY), 1.2.dp.toPx()) }
            }
        }
    }
    Spacer(modifier.fillMaxWidth().height(14.dp).then(draw))
}

/** Tag on every [GooseSparkline]. */
internal const val GOOSE_SPARKLINE_TAG = "goose_sparkline"

/**
 * The one row sparkline: the values as a 1.4 dp line in [accent], a faint dashed line at their mean, and a solid dot
 * with a halo on the last value. Not interactive; fewer than two finite values draw nothing.
 */
@Composable
fun GooseSparkline(
    values: List<Double?>,
    accent: Color,
    modifier: Modifier = Modifier.size(width = 72.dp, height = 28.dp),
) {
    val tokens = GooseTheme.tokens
    val finite = remember(values) { values.filterNotNull().filter { it.isFinite() } }
    val dom = remember(finite) { GooseChartMath.yDomain(finite, DomainPolicy(minPadding = 1.0, paddingFraction = 0.1)) }
    val meanVal = remember(finite) { finite.takeIf { it.size >= 2 }?.average() }
    val sparkDrawModifier = remember(finite, dom, meanVal, accent, tokens) {
        Modifier.drawWithCache {
            if (dom == null || finite.size < 2) {
                return@drawWithCache onDrawBehind {}
            }
            val padX = 3.dp.toPx()
            val padY = 3.dp.toPx()
            val innerW = (size.width - padX * 2f).coerceAtLeast(1f)
            val innerH = (size.height - padY * 2f).coerceAtLeast(1f)
            fun yAt(v: Double): Float =
                padY + innerH * (1f - GooseChartMath.normalizedY(dom, v).toFloat().coerceIn(0f, 1f))

            val dashPx = 3.dp.toPx()
            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(dashPx, dashPx))
            val meanStrokePx = 0.75.dp.toPx()
            val lineStroke = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round)
            val haloRadius = 3.25.dp.toPx()
            val dotRadius = 2.25.dp.toPx()
            val meanY = meanVal?.takeIf { it.isFinite() }?.let { yAt(it) }

            val path = Path()
            val step = innerW / (finite.size - 1).coerceAtLeast(1).toFloat()
            var lastX = padX
            var lastY = yAt(finite.first())
            finite.forEachIndexed { idx, v ->
                val x = padX + idx * step
                val y = yAt(v)
                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                lastX = x
                lastY = y
            }
            val endCenter = Offset(lastX, lastY)

            onDrawBehind {
                if (meanY != null) {
                    drawLine(
                        color = tokens.borderGridRule,
                        start = Offset(0f, meanY),
                        end = Offset(size.width, meanY),
                        strokeWidth = meanStrokePx,
                        pathEffect = dashEffect,
                    )
                }
                drawPath(path, color = accent, style = lineStroke)
                drawCircle(color = tokens.surfaceCanvas, radius = haloRadius, center = endCenter)
                drawCircle(color = accent, radius = dotRadius, center = endCenter)
            }
        }
    }
    Spacer(modifier.testTag(GOOSE_SPARKLINE_TAG).then(sparkDrawModifier))
}

/** The glyph that means "opens a page". Nothing else uses it. */
@Composable
private fun GooseChevronGlyph() {
    Icon(
        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
        contentDescription = null,
        tint = GooseTheme.tokens.contentTertiary,
        modifier = Modifier.size(18.dp),
    )
}

/** The glyph that means "expands in place": down when closed, up when open. */
@Composable
private fun GooseExpandGlyph(expanded: Boolean) {
    Icon(
        imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
        contentDescription = if (expanded) "Collapse" else "Expand",
        tint = GooseTheme.tokens.contentTertiary,
        modifier = Modifier.size(18.dp),
    )
}

/**
 * The one section label: caps [GooseType.Overline] (Inter, tertiary) with an optional count or door on the right.
 * [GooseSectionHeader] and the heading inside [GooseInstrumentPanel] both draw this, so a label looks the same
 * wherever it sits. A door is a 48 dp text door ([GooseTextDoor]); a count is plain text.
 */
@Composable
fun GooseSectionLabel(
    title: String,
    trailing: String? = null,
    onTrailingClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    trailingColor: Color = Color.Unspecified,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 24.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title.uppercase(),
            style = GooseType.Overline,
            modifier = Modifier.weight(1f, fill = false).semantics { heading() },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailing != null) {
            Spacer(Modifier.width(GooseSpacing.S12))
            if (onTrailingClick != null) {
                GooseTextDoor(text = trailing, onClick = onTrailingClick)
            } else {
                Text(
                    text = trailing,
                    style = GooseType.Caption.copy(
                        color = if (trailingColor.isSpecified) trailingColor else GooseTheme.tokens.contentTertiary,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

/** Section label with room above it: one label style, 16 dp above and 8 dp below. */
@Composable
fun GooseSectionHeader(
    title: String,
    trailing: String? = null,
    onTrailingClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    GooseSectionLabel(
        title = title,
        trailing = trailing,
        onTrailingClick = onTrailingClick,
        modifier = modifier.padding(top = GooseSpacing.S16, bottom = GooseSpacing.S8),
    )
}

/**
 * A text door: tappable text with a 48 x 48 dp hit area ("Day clock ›", "+ Activity", "Offline", "24h load ›").
 * Drawn in the door colour so tappable text never looks like static text; with no [onClick] it is plain
 * secondary text (a status that cannot be tapped).
 */
@Composable
fun GooseTextDoor(
    text: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    color: Color = GooseTheme.tokens.contentDoor,
) {
    if (onClick == null) {
        Box(modifier.defaultMinSize(minHeight = GooseHeader.Slot), contentAlignment = Alignment.CenterEnd) {
            Text(text, style = GooseType.TabularSmall.copy(color = GooseTheme.tokens.contentSecondary), maxLines = 1)
        }
        return
    }
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = GooseHeader.Slot, minHeight = GooseHeader.Slot)
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick),
        contentAlignment = if (text.length <= 4) Alignment.Center else Alignment.CenterEnd,
    ) {
        Text(text, style = GooseType.TabularSmall.copy(color = color), maxLines = 1)
    }
}

/**
 * Minimalist solid-surface underline segment bar with exact label-width `2dp` indicator. Each tab's target is at
 * least 48 x 48 dp: it runs from its label over the gap to the next one, so the labels sit where they always did.
 */
@Composable
fun <T> GooseUnderlineTabs(
    items: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    backgroundColor: Color = Color.Transparent,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val scrollState = rememberScrollState()
    val fadeBg = if (backgroundColor != Color.Transparent) backgroundColor else tokens.surfaceCanvas
    BoxWithConstraints(modifier.fillMaxWidth().background(backgroundColor)) {
        val scrolls = constraints.hasBoundedWidth
        val showEndFade = scrolls && scrollState.canScrollForward
        val showStartFade = scrolls && scrollState.canScrollBackward
        Column(Modifier.fillMaxWidth()) {
            // Scrolls sideways when the labels outgrow the width (five tabs at 1.3x font), so the last tab is never
            // clipped. Right/left edge fades signal scroll affordance cleanly when tabs overflow.
            Box(Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (scrolls) Modifier.horizontalScroll(scrollState) else Modifier)
                        .padding(horizontal = GooseSpacing.PageEdge),
                ) {
                    items.forEach { (item, label) ->
                        val active = item == selected
                        val textColor by animateColorAsState(
                            targetValue = if (active) tokens.contentPrimary else tokens.contentTertiary,
                            animationSpec = GooseMotion.ColorTween,
                            label = "tab_text_$label",
                        )
                        val barColorState = animateColorAsState(
                            targetValue = if (active) tokens.contentPrimary else Color.Transparent,
                            animationSpec = GooseMotion.ColorTween,
                            label = "tab_bar_$label",
                        )
                        Box(
                            modifier = Modifier
                                .goosePressable(pressedScale = 0.97f, role = Role.Tab) { onSelect(item) }
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .padding(end = GooseSpacing.S24),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Box(
                                modifier = Modifier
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
                                    .defaultMinSize(minHeight = 48.dp)
                                    .padding(top = GooseSpacing.S12, bottom = GooseSpacing.S12),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = label,
                                    style = GooseType.CardTitle.copy(
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                        color = textColor,
                                    ),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                if (showEndFade) {
                    Box(
                        Modifier
                            .align(Alignment.CenterEnd)
                            .width(24.dp)
                            .height(48.dp)
                            .background(Brush.horizontalGradient(listOf(Color.Transparent, fadeBg))),
                    )
                }
                if (showStartFade) {
                    Box(
                        Modifier
                            .align(Alignment.CenterStart)
                            .width(16.dp)
                            .height(48.dp)
                            .background(Brush.horizontalGradient(listOf(fadeBg, Color.Transparent))),
                    )
                }
            }
            GooseHairlineDivider()
        }
    }
}

// =============================================================================
// LAYER B — BRAUN / LEICA TELEMETRY GRID PRIMITIVES
// =============================================================================

/**
 * The grammar header (LAYOUT-GRAMMAR 2.2): a 56 dp band, back slot at 48 dp, title in [GooseType.HeaderTitle]
 * (Inter 17/22) and an Inter subtitle in secondary ink that names the date or scope in words, then a hairline.
 * [instrumentMode] only chooses the band's surface now; the subtitle is never set in mono. A null [onBack] (a docked
 * root tab) drops the back slot and starts the title on the page edge.
 */
@Composable
fun GooseSubpageHeader(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)?,
    instrumentMode: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val bg = if (instrumentMode) tokens.surfaceInstrument else tokens.surfaceCanvas
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(GooseHeader.Height)
                .padding(start = GooseSpacing.S4, end = GooseSpacing.S8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.size(GooseHeader.Slot)) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = tokens.contentPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            } else {
                Spacer(Modifier.width(GooseSpacing.PageEdge - GooseSpacing.S8))
            }
            Column(modifier = Modifier.weight(1f).padding(start = GooseSpacing.S4)) {
                Text(
                    text = title,
                    style = GooseType.HeaderTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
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

/** Header geometry shared by the page header and the root tab header. */
object GooseHeader {
    val Height = 56.dp
    /** Every header slot (back, date step, action, status door) is at least this big. */
    val Slot = 48.dp
}

/**
 * The detail-page shell Recovery was built with: instrument background, [GooseSubpageHeader], a scrolling
 * list, the bottom scrim and 32 dp of end padding. [listState] is hoisted by pages that must keep their position across a landscape round trip.
 * [showHeader] false is the same list for a root tab, whose app header and dock sit outside it: no Back header,
 * background, scrim or inset ([modifier] is the tab's own), and [bottomPadding] is [GooseDockClearance].
 * [major] is the page's one subject instrument (LAYOUT-GRAMMAR §2.3): ordinary content, first in the list, at least
 * [gooseMajorHeight] of the first screen tall (it grows with font scale).
 */
@Composable
internal fun GoosePageShell(
    title: String = "",
    subtitle: String? = null,
    onBack: (() -> Unit)? = {},
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    bottomPadding: Dp = GooseSpacing.Section,
    listState: LazyListState = rememberLazyListState(),
    trailing: (@Composable () -> Unit)? = null,
    major: (@Composable () -> Unit)? = null,
    majorMinHeight: Dp = Dp.Unspecified,
    content: LazyListScope.() -> Unit,
) {
    Column(if (showHeader) modifier.fillMaxSize().background(GooseTheme.tokens.surfaceInstrument).navigationBarsPadding() else modifier.fillMaxSize()) {
        if (showHeader) GooseSubpageHeader(title = title, subtitle = subtitle, onBack = onBack, instrumentMode = true, trailing = trailing)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            // The first screen is this viewport plus the header above it (the shell's own, or the root tab's).
            val majorHeight = if (majorMinHeight.isSpecified) majorMinHeight else gooseMajorHeight(maxHeight + GooseHeader.Height)
            LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = bottomPadding)) {
                if (major != null) item(key = "major", contentType = "major") {
                    Box(Modifier.fillMaxWidth().heightIn(min = majorHeight)) {
                        CompositionLocalProvider(LocalGooseMajorHeight provides majorHeight) { major() }
                    }
                }
                content()
            }
            if (showHeader) GooseBottomEdgeScrim(Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** Room under a page's last row so the dock never covers it, and the line a bottom strip floats above (LAYOUT-GRAMMAR 2.1). */
internal val GooseDockClearance = 96.dp + GooseSpacing.Section

/** The major height [GoosePageShell] gave its major slot; unspecified outside one. */
internal val LocalGooseMajorHeight = staticCompositionLocalOf { Dp.Unspecified }

/** The one major of a page: 0.58 of the whole first screen (header included), floored at 400 dp and capped at 540 dp. */
internal fun gooseMajorHeight(firstScreenHeight: Dp): Dp = (firstScreenHeight * 0.58f).coerceIn(400.dp, 540.dp)

/**
 * Layer B Braun / Leica Instrument Panel:
 * Full-bleed matte `#090A0B` section bounded top & bottom by `0.5dp` `GridRule`,
 * with uppercase monospace section header + right-aligned metric badge.
 */
@Composable
fun GooseInstrumentPanel(
    title: String,
    trailing: String? = null,
    trailingColor: Color = GooseTheme.tokens.contentSecondary,
    onTrailingClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    GooseInstrumentSurface(modifier) {
        GooseInstrumentHeading(title, trailing, trailingColor, onTrailingClick)
        Spacer(Modifier.height(GooseSpacing.PanelGap))
        content()
    }
}

@Composable
internal fun GooseInstrumentSurface(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument),
    ) {
        GooseGridRule()
        Column(modifier = Modifier.padding(horizontal = GooseSpacing.PanelInsetH, vertical = GooseSpacing.PanelInsetV)) {
            content()
        }
        GooseGridRule()
    }
}

@Composable
private fun GooseInstrumentHeading(
    title: String, trailing: String?, trailingColor: Color, onTrailingClick: (() -> Unit)? = null,
) {
    GooseSectionLabel(title = title, trailing = trailing, onTrailingClick = onTrailingClick, trailingColor = trailingColor)
}

/**
 * Label, one large number with optional unit, and a right-hand comparison.
 * The caller picks the label style and heading height so each page keeps its existing kicker.
 * [trailingLabelColor] colours the heading's right-hand label; [trailingValueColor] colours the
 * right-hand value beside the number.
 */
@Composable
internal fun GooseHeroBlock(
    label: String,
    value: String?,
    unit: String? = null,
    trailingLabel: String? = null,
    trailingValue: String? = null,
    valueColor: Color = GooseTheme.tokens.contentPrimary,
    modifier: Modifier = Modifier,
    labelStyle: TextStyle = GooseType.Overline,
    valueStyle: TextStyle = GooseType.Headline,
    trailingLabelColor: Color = GooseTheme.tokens.contentSecondary,
    trailingValueColor: Color = GooseTheme.tokens.contentSecondary,
    headingHeight: Dp = Dp.Unspecified,
    gapBelowHeading: Dp = 12.dp,
) {
    val tokens = GooseTheme.tokens
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().then(if (headingHeight.isSpecified) Modifier.height(headingHeight) else Modifier),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label.uppercase(), if (trailingLabel != null) Modifier.weight(1f, fill = false) else Modifier,
                style = labelStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (trailingLabel != null) {
                Text(trailingLabel, style = labelStyle.copy(color = trailingLabelColor), maxLines = 1)
            }
        }
        Spacer(Modifier.height(gapBelowHeading))
        if (value != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Text(value, style = valueStyle,
                    color = valueColor, maxLines = 1)
                if (unit != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(unit, Modifier.padding(bottom = 6.dp), style = GooseType.HeadlineUnit, color = tokens.contentSecondary)
                }
                if (trailingValue != null) {
                    Spacer(Modifier.weight(1f))
                    Text(trailingValue, Modifier.padding(bottom = 6.dp), style = GooseType.Caption,
                        color = trailingValueColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

data class GooseStatCell(
    val label: String,
    val value: String,
    val sub: String? = null,
    val valueColor: Color? = null,
    val onClick: (() -> Unit)? = null,
)

internal const val STAT_STRIP_TOP_RULE_TAG = "goose_stat_strip_top_rule"
internal const val STAT_STRIP_BOTTOM_RULE_TAG = "goose_stat_strip_bottom_rule"

/** Pulls a full-bleed child (one that owns its own page edge) out of a parent that already pads [GooseSpacing.PageEdge]. */
internal fun Modifier.gooseBleedPageEdge(): Modifier = layout { measurable, constraints ->
    val edge = GooseSpacing.PageEdge.roundToPx()
    val width = constraints.maxWidth + 2 * edge
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-edge, 0) }
}

/**
 * The one stat cell row: label (tertiary, across the whole cell so it wraps only between words), value, optional sub
 * line. A cell that opens something draws the open-a-page chevron beside its value and is at least 48 dp tall, so a
 * tappable cell never looks static. The strip is at least 64 dp tall and owns the 16 dp page edge: place it
 * full-bleed, or with [gooseBleedPageEdge] inside a parent that already pads the edge. Turn off a rule that would
 * stack on a neighbour's.
 */
@Composable
internal fun GooseStatStrip(
    cells: List<GooseStatCell>,
    modifier: Modifier = Modifier,
    showTopRule: Boolean = true,
    showBottomRule: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    // Five short cells (Z1..Z5) still fit one row at 2.0x; only three or four reflow.
    val reflowTwoByTwo = cells.size in 3..4 && androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.15f
    val rows: List<List<GooseStatCell?>> = if (reflowTwoByTwo) {
        cells.chunked(2).map { pair -> if (pair.size == 1) listOf(pair[0], null) else pair }
    } else {
        listOf(cells)
    }
    Column(modifier.fillMaxWidth()) {
        if (showTopRule) GooseHairlineDivider(Modifier.testTag(STAT_STRIP_TOP_RULE_TAG), color = tokens.borderHairline)
        rows.forEachIndexed { rowIdx, rowCells ->
            if (rowIdx > 0) GooseHairlineDivider(color = tokens.borderGridRule)
            val anySub = rowCells.any { it?.sub != null }
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12)) {
                rowCells.forEachIndexed { index, cell ->
                    val divider = if (index > 0 && cell != null) Modifier.drawBehind {
                        drawLine(tokens.borderGridRule, Offset(0f, 0f), Offset(0f, size.height), 0.5.dp.toPx())
                    } else Modifier
                    if (cell == null) {
                        Spacer(Modifier.weight(1f))
                    } else {
                        val click = cell.onClick?.let {
                            Modifier.defaultMinSize(minHeight = GooseHeader.Slot).goosePressable(role = Role.Button, onClick = it)
                        } ?: Modifier
                        Column(Modifier.weight(1f).then(divider).then(click)
                            .padding(start = if (index == 0) 0.dp else GooseSpacing.S8, end = if (index == rowCells.lastIndex) 0.dp else GooseSpacing.S8),
                            verticalArrangement = Arrangement.Center) {
                            Text(cell.label, style = GooseType.Caption, color = tokens.contentTertiary, maxLines = 2)
                            Spacer(Modifier.height(GooseSpacing.S4))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(cell.value, Modifier.weight(1f, fill = false), style = GooseType.TabularSmall,
                                    color = cell.valueColor ?: tokens.contentPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (cell.onClick != null) {
                                    Spacer(Modifier.width(GooseSpacing.S4))
                                    GooseChevronGlyph()
                                }
                            }
                            if (anySub) {
                                Spacer(Modifier.height(GooseSpacing.S4))
                                Text(cell.sub ?: " ", style = GooseType.Caption, color = tokens.contentTertiary,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
        if (showBottomRule) GooseHairlineDivider(Modifier.testTag(STAT_STRIP_BOTTOM_RULE_TAG), color = tokens.borderHairline)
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

/**
 * Subtle Layer B bottom-edge fade scrim (`20.dp` gradient from Transparent to [surfaceColor])
 * overlaid at the bottom of a scrollable viewport right above `navigationBarsPadding()` so
 * content near the bottom fold softens cleanly instead of slicing mid-descender at the gesture bar.
 */
@Composable
private fun GooseBottomEdgeScrim(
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
    deltaColor: Color = GooseTheme.tokens.contentSecondary,
    valueColor: Color = GooseTheme.tokens.contentPrimary,
    leadingDotColor: Color? = null,
    showRule: Boolean = true,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** Draws the open-a-page chevron. Only for a row that navigates. */
    showChevron: Boolean = false,
    /** Non-null for an expand-in-place row: its own glyph, never a chevron. */
    expanded: Boolean? = null,
    keyMaxLines: Int = 1,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (onClick != null) 48.dp else 40.dp)
                .then(
                    if (onClick != null) Modifier.goosePressable(pressedScale = 0.985f, onClick = onClick)
                    else Modifier,
                )
                .padding(vertical = 12.dp),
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
                style = GooseType.TabularSmall.copy(color = tokens.contentSecondary, fontWeight = FontWeight.Normal),
                modifier = Modifier.weight(1f),
                maxLines = keyMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(GooseSpacing.S12))
            Text(
                text = value,
                style = GooseType.TabularSmall.copy(color = valueColor),
                modifier = Modifier.defaultMinSize(minWidth = 56.dp),
                textAlign = if (delta == null) TextAlign.End else TextAlign.Start,
                maxLines = 1,
            )
            if (delta != null) {
                Spacer(Modifier.width(12.dp))
                Text(
                    text = delta,
                    style = GooseType.Caption.copy(color = deltaColor),
                    maxLines = 1,
                )
            }
            if (expanded != null) {
                Spacer(Modifier.width(GooseSpacing.S8))
                GooseExpandGlyph(expanded)
            } else if (showChevron && onClick != null) {
                Spacer(Modifier.width(GooseSpacing.S8))
                GooseChevronGlyph()
            }
        }
        if (showRule) {
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .drawBehind {
                        drawLine(
                            color = tokens.borderHairline,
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

/** Bare monochrome icon + tabular strain readout (fixed slot, single-line title). */
@Composable
fun GooseActivityRow(
    workout: WorkoutRow,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    onClick: (() -> Unit)? = null,
) {
    val dates = rememberGooseDateFormats()
    val durationMin = (workout.durationS ?: (workout.endTs - workout.startTs).toDouble()) / 60.0
    val timeWindow = "${dates.time(workout.startTs, zone)} – ${dates.time(workout.endTs, zone)}"
    val sportLower = workout.sport.lowercase()
    val icon = when {
        sportLower.contains("cycl") || sportLower.contains("bike") ||
            sportLower.contains("biking") || sportLower.contains("spin") ||
            sportLower.contains("ride") -> Icons.AutoMirrored.Rounded.DirectionsBike
        sportLower.contains("strength") || sportLower.contains("weight") ||
            sportLower.contains("lift") -> Icons.Rounded.FitnessCenter
        else -> Icons.AutoMirrored.Rounded.DirectionsRun
    }

    val strainText = workout.strain?.let { "${GooseLogic.formatStrainFromEffort(it)} strain" }
    val subtitle = "$timeWindow · ${GooseLogic.formatDurationMinutes(durationMin)}" +
        (workout.avgHr?.let { " · $it bpm" } ?: "") +
        if (workout.avgHr == null && workout.strain == null) " · no heart rate, not counted in strain" else ""

    val tokens = GooseTheme.tokens
    GooseHairlineRow(
        icon = icon,
        iconTint = tokens.contentSecondary,
        title = workout.sport.replaceFirstChar { it.uppercaseChar() },
        subtitle = subtitle,
        trailingText = strainText,
        trailingColor = tokens.contentPrimary,
        showChevron = onClick != null,
        onClick = onClick,
    )
}

/**
 * The live status choice shared by active capture flows (IMU and Clasp ECG): a status dot and a label as plain
 * text, 48 dp tall to touch, with no capsule, fill or border. [borderColor] is kept for call-site
 * compatibility and no longer draws anything. Name kept for existing callers.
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
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .then(semanticsModifier)
            .padding(horizontal = GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(accentColor),
        )
        Text(
            text = label,
            style = GooseType.Caption.copy(color = tokens.contentPrimary),
            maxLines = 1,
        )
    }
}

internal fun formatUsualRangeBound(rangeKey: String, value: Double, temp: TemperatureUnit): String {
    if (!value.isFinite()) return "—"
    return when (rangeKey) {
        "hrv" -> "${value.roundToInt()} ms"
        "rhr" -> "${value.roundToInt()} bpm"
        "resp" -> String.format(Locale.US, "%.1f rpm", value)
        "sleep" -> "${value.roundToInt()}%"
        "skin" -> {
            val u = GooseGlossary.skinTempUnit(temp)
            val shown = GooseGlossary.skinTempMagnitude(value, temp)
            if (kotlin.math.abs(value) >= 20.0) String.format(Locale.US, "%.1f %s", shown, u)
            else if (kotlin.math.abs(shown) < 0.05) "±0.0 $u"
            else String.format(Locale.US, "%s%.1f %s", if (shown > 0) "+" else "−", kotlin.math.abs(shown), u)
        }
        else -> String.format(Locale.US, "%.1f", value)
    }
}

@Composable
internal fun GooseUsualRangeTrack(
    range: CoreChargeRange.Range,
    rangeKey: String,
    accent: Color,
) {
    val tokens = GooseTheme.tokens
    val textMeasurer = rememberTextMeasurer()
    val boundStyle = remember(tokens.contentTertiary) {
        GooseType.Caption.copy(color = tokens.contentTertiary)
    }
    val temp = UnitPrefs.temperature(LocalContext.current)
    val lowLabel = remember(rangeKey, range.low, temp) { formatUsualRangeBound(rangeKey, range.low, temp) }
    val highLabel = remember(rangeKey, range.high, temp) { formatUsualRangeBound(rangeKey, range.high, temp) }
    val borderHairline = tokens.borderHairline
    val contentSecondary = tokens.contentSecondary
    val contentTertiary = tokens.contentTertiary
    val surfaceInstrument = tokens.surfaceInstrument
    val trackModifier = remember(
        range.bandLow,
        range.bandHigh,
        range.position,
        lowLabel,
        highLabel,
        accent,
        borderHairline,
        contentSecondary,
        contentTertiary,
        surfaceInstrument,
        boundStyle,
        textMeasurer,
    ) {
        Modifier.drawWithCache {
            val midY = 7.dp.toPx()
            val trackH = 3.dp.toPx()
            val r = CornerRadius(2.dp.toPx(), 2.dp.toPx())
            val bandStart = (range.bandLow / 100.0).coerceIn(0.0, 1.0).toFloat() * size.width
            val bandEnd = (range.bandHigh / 100.0).coerceIn(0.0, 1.0).toFloat() * size.width
            val hasBand = bandEnd > bandStart
            val bandColor = contentSecondary.copy(alpha = 0.28f)
            val tickColor = contentTertiary.copy(alpha = 0.7f)
            val tickStroke = 0.75.dp.toPx()
            val tickBottom = midY + trackH + 3.dp.toPx()
            val posX = (range.position / 100.0).coerceIn(0.02, 0.98).toFloat() * size.width
            val outerR = 5.dp.toPx()
            val innerR = 3.5.dp.toPx()

            // Personal usual-range bound labels measured once in drawWithCache (zero draw-phase measure)
            val lowMeasured = textMeasurer.measure(lowLabel, style = boundStyle)
            val highMeasured = textMeasurer.measure(highLabel, style = boundStyle)
            val labelY = midY + trackH + 4.dp.toPx()
            val minGap = 8.dp.toPx()
            var lowX = (bandStart - lowMeasured.size.width / 2f)
                .coerceIn(0f, (size.width - lowMeasured.size.width).coerceAtLeast(0f))
            var highX = (bandEnd - highMeasured.size.width / 2f)
                .coerceIn(0f, (size.width - highMeasured.size.width).coerceAtLeast(0f))
            if (lowX + lowMeasured.size.width + minGap > highX) {
                val mid = ((bandStart + bandEnd) / 2f).coerceIn(
                    lowMeasured.size.width + minGap / 2f,
                    (size.width - highMeasured.size.width - minGap / 2f).coerceAtLeast(lowMeasured.size.width + minGap / 2f),
                )
                lowX = (mid - minGap / 2f - lowMeasured.size.width).coerceAtLeast(0f)
                highX = (mid + minGap / 2f).coerceAtMost((size.width - highMeasured.size.width).coerceAtLeast(0f))
            }

            onDrawBehind {
                drawRoundRect(
                    color = borderHairline,
                    topLeft = Offset(0f, midY - trackH / 2f),
                    size = Size(size.width, trackH),
                    cornerRadius = r,
                )
                if (hasBand) {
                    drawRoundRect(
                        color = bandColor,
                        topLeft = Offset(bandStart, midY - trackH),
                        size = Size(bandEnd - bandStart, trackH * 2f),
                        cornerRadius = r,
                    )
                    drawLine(
                        color = tickColor,
                        start = Offset(bandStart, midY + trackH),
                        end = Offset(bandStart, tickBottom),
                        strokeWidth = tickStroke,
                    )
                    drawLine(
                        color = tickColor,
                        start = Offset(bandEnd, midY + trackH),
                        end = Offset(bandEnd, tickBottom),
                        strokeWidth = tickStroke,
                    )
                }
                drawCircle(color = surfaceInstrument, radius = outerR, center = Offset(posX, midY))
                drawCircle(color = accent, radius = innerR, center = Offset(posX, midY))
                drawText(lowMeasured, topLeft = Offset(lowX, labelY))
                drawText(highMeasured, topLeft = Offset(highX, labelY))
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp)
                .then(trackModifier),
        )
    }
}

/** Ink for a control that is off because its parent is off: tertiary at 0.55, about `#4A4E55` on the void. */
internal fun GooseTokens.disabledInk(): Color = contentTertiary.copy(alpha = 0.55f)

/** Alpha of a disabled switch, so the one enabled control on a page is the only full-strength one. */
private const val DISABLED_SWITCH_ALPHA = 0.18f

/**
 * The one set of switch colours. Every switch in Goose reads these. An enabled off track is outlined in tertiary ink
 * (about 6:1 on the void); a disabled switch drops to [DISABLED_SWITCH_ALPHA].
 */
@Composable
private fun gooseSwitchColors(): SwitchColors {
    val tokens = GooseTheme.tokens
    return SwitchDefaults.colors(
        checkedThumbColor = tokens.contentOnActionPrimary,
        checkedTrackColor = tokens.surfaceActionPrimary,
        uncheckedThumbColor = tokens.contentSecondary,
        uncheckedTrackColor = tokens.surfaceVoid,
        uncheckedBorderColor = tokens.contentTertiary,
        disabledCheckedThumbColor = tokens.contentOnActionPrimary,
        disabledCheckedTrackColor = tokens.surfaceActionPrimary.copy(alpha = DISABLED_SWITCH_ALPHA),
        disabledUncheckedThumbColor = tokens.contentSecondary.copy(alpha = DISABLED_SWITCH_ALPHA),
        disabledUncheckedTrackColor = tokens.surfaceVoid,
        disabledUncheckedBorderColor = tokens.contentSecondary.copy(alpha = DISABLED_SWITCH_ALPHA),
    )
}

/** Title, optional subtitle and a switch. Derived from the Sleep planner toggle row. */
@Composable
internal fun GooseSwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    subtitleMaxLines: Int = 2,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = title,
                style = GooseType.CardTitle.copy(
                    color = if (enabled) tokens.contentPrimary else tokens.disabledInk(),
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = GooseType.Caption.copy(color = if (enabled) tokens.contentSecondary else tokens.disabledInk()),
                    maxLines = subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            colors = gooseSwitchColors(),
        )
    }
}

/**
 * Square step control with a 48 dp touch target around a 34 dp face. Derived from the Sleep planner
 * step button. [symbol] may be a glyph or a short label such as "-25g"; the face widens to fit.
 */
@Composable
private fun GooseStepButton(
    symbol: String,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    visualSize: Dp = 34.dp,
    disabledInk: Color = GooseTheme.tokens.contentTertiary,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .goosePressable(enabled = enabled, pressedScale = 0.94f, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = visualSize, minHeight = visualSize)
                .clip(GooseShapes.Card)
                .background(tokens.surfaceVoid)
                .border(0.5.dp, if (enabled) tokens.borderGraticule else tokens.borderGraticuleFaint, GooseShapes.Card)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = symbol,
                style = GooseType.CardTitle.copy(
                    color = if (enabled) tokens.contentPrimary else disabledInk,
                ),
                maxLines = 1,
            )
        }
    }
}

/**
 * Title, optional subtitle, and a minus / value / plus stepper. Derived from the Sleep planner stepper row.
 * [enabled] false (its parent switch is off) drops every ink to [disabledInk] and turns both steps off.
 */
@Composable
internal fun GooseStepperRow(
    title: String,
    subtitle: String?,
    valueText: String,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    modifier: Modifier = Modifier,
    canDecrement: Boolean = true,
    canIncrement: Boolean = true,
    valueMinWidth: Dp = 64.dp,
    enabled: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    val off = tokens.disabledInk()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = title,
                style = GooseType.CardTitle.copy(color = if (enabled) tokens.contentPrimary else off),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = GooseType.Caption.copy(color = if (enabled) tokens.contentTertiary else off),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            GooseStepButton(
                symbol = "−",
                description = "Decrease $title",
                enabled = enabled && canDecrement,
                onClick = onDecrement,
                disabledInk = if (enabled) tokens.contentTertiary else off,
            )
            Text(
                text = valueText,
                style = GooseType.TabularSmall.copy(color = if (enabled) tokens.contentPrimary else off),
                modifier = Modifier.defaultMinSize(minWidth = valueMinWidth),
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            GooseStepButton(
                symbol = "+",
                description = "Increase $title",
                enabled = enabled && canIncrement,
                onClick = onIncrement,
                disabledInk = if (enabled) tokens.contentTertiary else off,
            )
        }
    }
}

/**
 * The one confirm dialog. Owns container and text colours and registers the landscape blocker, so no
 * caller sets either. Derived from the Workouts delete confirmation.
 */
@Composable
internal fun GooseConfirmDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier.border(0.5.dp, tokens.borderGraticule, GooseShapes.Sheet),
        shape = GooseShapes.Sheet,
        containerColor = tokens.surfaceVoid,
        tonalElevation = 0.dp,
        titleContentColor = tokens.contentPrimary,
        textContentColor = tokens.contentSecondary,
        title = title,
        text = text,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
    )
}

/**
 * The one modal bottom sheet. Owns colours and shape and registers the landscape blocker for as long
 * as the sheet is composed. Derived from the Coach sheets.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GooseModalSheet(
    onDismissRequest: () -> Unit,
    sheetState: SheetState,
    modifier: Modifier = Modifier,
    blocker: GooseLandscapeBlocker = GooseLandscapeBlocker.MODAL_OR_DIALOG,
    /** The one sheet header: a title (and optional subtitle) above the content, set apart by a hairline. Null draws none. */
    title: String? = null,
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val tokens = GooseTheme.tokens
    RegisterGooseLandscapeBlocker(blocker)
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier.border(0.5.dp, tokens.borderGraticuleFaint, GooseShapes.Sheet),
        sheetState = sheetState,
        containerColor = tokens.surfaceVoid,
        contentColor = tokens.contentPrimary,
        tonalElevation = 0.dp,
        scrimColor = tokens.surfaceVoid.copy(alpha = 0.78f),
        shape = GooseShapes.Sheet,
    ) {
        if (title != null) {
            Column(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = GooseSpacing.S16).padding(bottom = GooseSpacing.S12)) {
                    Text(title, style = GooseType.EditorialTitle, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() })
                    if (subtitle != null) {
                        Spacer(Modifier.height(GooseSpacing.S4))
                        Text(subtitle, style = GooseType.Caption.copy(color = tokens.contentSecondary), maxLines = 2,
                            overflow = TextOverflow.Ellipsis)
                    }
                }
                GooseHairlineDivider()
            }
        }
        content()
    }
}

/**
 * The one selectable option, drawn as a plain choice: text that reads ink with a 2 dp underline when selected and
 * secondary when not, 48 dp tall to touch. No capsule, fill or border. With [touchHeight] set, the touch target
 * is that tall. The name stays for existing callers.
 */
@Composable
private fun GooseChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    role: Role = Role.Button,
    touchHeight: Dp = 0.dp,
) {
    val tokens = GooseTheme.tokens
    val ink = when {
        !enabled -> tokens.contentTertiary
        selected -> tokens.contentPrimary
        else -> tokens.contentSecondary
    }
    val underline = if (selected && enabled) tokens.contentPrimary else Color.Transparent
    Box(
        modifier = modifier
            .heightIn(min = if (touchHeight > 48.dp) touchHeight else 48.dp)
            .goosePressable(enabled = enabled, pressedScale = 0.96f, role = role, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = GooseSpacing.S12),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            modifier = Modifier
                .drawBehind {
                    val h = 2.dp.toPx()
                    drawRect(underline, Offset(0f, size.height + 2.dp.toPx()), Size(size.width, h))
                },
            style = GooseType.Caption.copy(color = ink),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A horizontally scrolling row of [GooseChoiceChip] for choosing one of [options]. */
@Composable
internal fun <T> GooseChoiceChipRow(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { option ->
            GooseChoiceChip(
                label = label(option),
                selected = option == selected,
                onClick = { onSelect(option) },
            )
        }
    }
}
