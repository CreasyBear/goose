package com.noop.ui.designsystem

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.ui.goose.gooseBleedPageEdge

/** Plain text tabs with a 2 dp underline on the selected one; 48 dp targets; scrolls sideways when labels outgrow the row. */
@Composable
fun <T> GooseUnderlineTabs(
    items: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) = com.noop.ui.goose.GooseUnderlineTabs(
    items = items,
    selected = selected,
    onSelect = onSelect,
    modifier = if (LocalInsideGooseSection.current) modifier.gooseBleedPageEdge() else modifier,
)

/** The one forward action on a screen: 48 dp, stone fill. */
@Composable
fun GoosePrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) = com.noop.ui.goose.GoosePrimaryButton(
    text = text,
    onClick = onClick,
    modifier = modifier.goosePressScale(
        enabled = enabled,
        pressedScale = GooseMotion.PRESS_SCALE,
        reducedMotion = LocalGooseReducedMotion.current,
    ),
    enabled = enabled,
    icon = icon,
    applyPressScale = false,
)

/** A secondary action: 48 dp, hairline border. */
@Composable
fun GooseGhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) = com.noop.ui.goose.GooseGhostButton(
    text = text,
    onClick = onClick,
    modifier = modifier.goosePressScale(
        enabled = enabled,
        pressedScale = GooseMotion.PRESS_SCALE,
        reducedMotion = LocalGooseReducedMotion.current,
    ),
    enabled = enabled,
    icon = icon,
    applyPressScale = false,
)

/** Tappable text in the door colour with a 48 dp target; with no [onClick] it is plain secondary text. */
@Composable
fun GooseTextDoor(
    text: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) = com.noop.ui.goose.GooseTextDoor(text = text, onClick = onClick, modifier = modifier)

/** Title, optional subtitle and a switch. */
@Composable
fun GooseSwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    subtitleMaxLines: Int = 2,
) = com.noop.ui.goose.GooseSwitchRow(
    title = title,
    subtitle = subtitle,
    checked = checked,
    onCheckedChange = onCheckedChange,
    modifier = modifier,
    enabled = enabled,
    subtitleMaxLines = subtitleMaxLines,
)

/** Title, optional subtitle and a minus / value / plus stepper with 48 dp steps; [enabled] false dims it and turns both steps off. */
@Composable
fun GooseStepperRow(
    title: String,
    subtitle: String?,
    valueText: String,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    modifier: Modifier = Modifier,
    canDecrement: Boolean = true,
    canIncrement: Boolean = true,
    enabled: Boolean = true,
) = com.noop.ui.goose.GooseStepperRow(
    title = title,
    subtitle = subtitle,
    valueText = valueText,
    onDecrement = onDecrement,
    onIncrement = onIncrement,
    modifier = modifier,
    canDecrement = canDecrement,
    canIncrement = canIncrement,
    enabled = enabled,
)

/** A state with a way out: plain title, the reason, and one action (plus an optional second for day zero). */
@Composable
fun GooseEmptyState(
    title: String,
    modifier: Modifier = Modifier,
    reason: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
) = com.noop.ui.goose.GooseEmptyState(
    title = title,
    reason = reason,
    modifier = modifier,
    actionLabel = actionLabel,
    onAction = onAction,
    secondaryActionLabel = secondaryActionLabel,
    onSecondaryAction = onSecondaryAction,
    reasonMaxLines = 2,
)

/** One status line: dot, title, detail, and an optional door; 8 dp breathing room above and below a two-line detail. */
@Composable
fun GooseStatusStrip(
    title: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    dotColor: Color = GooseTheme.tokens.contentTertiary,
    detailMaxLines: Int = 2,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) = com.noop.ui.goose.GooseStatusStrip(
    title = title,
    detail = detail,
    modifier = modifier,
    dotColor = dotColor,
    detailMaxLines = detailMaxLines,
    actionLabel = actionLabel,
    onAction = onAction,
)

/** Field colours: hairline border, the door colour on focus, no fill. */
@Composable
private fun gooseFieldColors() = GooseTheme.tokens.let { tokens ->
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = tokens.contentPrimary,
        unfocusedTextColor = tokens.contentPrimary,
        focusedBorderColor = tokens.contentDoor,
        unfocusedBorderColor = tokens.borderHairline,
        focusedLabelColor = tokens.contentSecondary,
        unfocusedLabelColor = tokens.contentTertiary,
        cursorColor = tokens.contentDoor,
        focusedContainerColor = Color.Transparent,
        unfocusedContainerColor = Color.Transparent,
    )
}

/** The one text input: full width, at least 48 dp tall, an optional floating [label] and a unit [suffix]. */
@Composable
fun GooseTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    suffix: String? = null,
    singleLine: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val tokens = GooseTheme.tokens
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp),
        textStyle = GooseType.Body.copy(color = tokens.contentPrimary),
        label = label?.let { { Text(it) } },
        placeholder = placeholder?.let {
            { Text(it, style = GooseType.Body.copy(color = tokens.contentTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis) }
        },
        suffix = suffix?.let { { Text(it, style = GooseType.Body.copy(color = tokens.contentSecondary)) } },
        singleLine = singleLine,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        shape = GooseShapes.Control,
        colors = gooseFieldColors(),
    )
}

/** The one search input: a search glyph, the query, and a 48 dp clear button once there is text and [onClear] is set. */
@Composable
fun GooseSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String = "Search",
    onClear: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp),
        textStyle = GooseType.Body.copy(color = tokens.contentPrimary),
        placeholder = { Text(placeholder, style = GooseType.Body.copy(color = tokens.contentTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = tokens.contentTertiary) },
        trailingIcon = if (onClear != null && query.isNotEmpty()) {
            { IconButton(onClick = onClear) { Icon(Icons.Rounded.Close, contentDescription = "Clear search", tint = tokens.contentSecondary) } }
        } else null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        shape = GooseShapes.Control,
        colors = gooseFieldColors(),
    )
}

/**
 * A horizontal scrub across a time span, 48 dp tall: a visible track with an hour graticule, an accent lead-in up
 * to [fraction] (`0..1` of the track) and a ringed handle, with [startLabel] / [endLabel] under its ends. A touch
 * on the track claims the gesture at once, so the page never scrolls out from under a drag, and every position is
 * reported through [onScrub] until release ([onScrubEnd]).
 */
@Composable
fun GooseScrubTrack(
    fraction: Float,
    startLabel: String,
    endLabel: String,
    accent: Color,
    contentDescription: String,
    onScrub: (Float) -> Unit,
    modifier: Modifier = Modifier,
    tickCount: Int = 12,
    onScrubEnd: () -> Unit = {},
) {
    val tokens = GooseTheme.tokens
    val latestOnScrub by rememberUpdatedState(onScrub)
    val latestOnScrubEnd by rememberUpdatedState(onScrubEnd)
    val shown = fraction.coerceIn(0f, 1f)
    Column(modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(GooseSpacing.TouchTarget)
                .testTag(GOOSE_SCRUB_TRACK_TAG)
                .semantics {
                    this.contentDescription = contentDescription
                    progressBarRangeInfo = ProgressBarRangeInfo(shown, 0f..1f)
                    setProgress { target ->
                        latestOnScrub(target.coerceIn(0f, 1f))
                        latestOnScrubEnd()
                        true
                    }
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val width = size.width.coerceAtLeast(1).toFloat()
                        latestOnScrub((down.position.x / width).coerceIn(0f, 1f))
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            if (change.positionChange() != Offset.Zero) {
                                change.consume()
                                latestOnScrub((change.position.x / width).coerceIn(0f, 1f))
                            }
                        }
                        latestOnScrubEnd()
                    }
                }
                .drawWithCache {
                    val cy = size.height / 2f
                    val trackPx = 2.dp.toPx()
                    val tickPx = 4.dp.toPx()
                    val handleR = 7.dp.toPx()
                    val haloR = 14.dp.toPx()
                    val ringPx = 1.dp.toPx()
                    val tickXs = FloatArray(tickCount.coerceAtLeast(1) + 1) { k -> size.width * k / tickCount.coerceAtLeast(1) }
                    onDrawBehind {
                        val hx = size.width * shown
                        drawLine(tokens.contentTertiary, Offset(0f, cy), Offset(size.width, cy), trackPx, StrokeCap.Round)
                        for (tx in tickXs) drawLine(tokens.contentTertiary, Offset(tx, cy - tickPx), Offset(tx, cy + tickPx), ringPx)
                        drawLine(accent, Offset(0f, cy), Offset(hx, cy), trackPx, StrokeCap.Round)
                        drawCircle(accent.copy(alpha = 0.18f), haloR, Offset(hx, cy))
                        drawCircle(accent, handleR, Offset(hx, cy))
                        drawCircle(tokens.contentPrimary, handleR, Offset(hx, cy), style = Stroke(ringPx))
                    }
                },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(startLabel, style = GooseType.Coordinate.copy(color = tokens.contentSecondary), maxLines = 1)
            Text(endLabel, style = GooseType.Coordinate.copy(color = tokens.contentSecondary), maxLines = 1)
        }
    }
}

const val GOOSE_SCRUB_TRACK_TAG = "goose_scrub_track"
