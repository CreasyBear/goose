package com.noop.ui.goose

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSizeIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The chart readout: ONE fixed block under the plot (LAYOUT-GRAMMAR 2.3, 2.11). It always occupies the same
 * 52 dp, so the plot never moves and a thumb never covers it:
 * - at rest it names the series with its resting value and legend line (what the chart is, measured or modelled,
 *   every mark's label);
 * - while scrubbing or pinned it shows the instant under the crosshair with every value and unit, and the door to
 *   the record under it on the right.
 * Nothing floats over the data: no boxed flags, no bubbles. The function name is kept for existing callers.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GooseChartHudHeader(
    kicker: String,
    kickerColor: Color,
    title: String,
    restValue: String,
    restTag: String,
    restLegend: String?,
    activeReadout: ScrubReadout?,
    isPinned: Boolean,
    supportsNudge: Boolean,
    onNudgePrev: (() -> Unit)? = null,
    onNudgeNext: (() -> Unit)? = null,
    onClearPin: (() -> Unit)? = null,
    onActionClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val isActive = activeReadout != null

    Column(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Crossfade(
                targetState = activeReadout,
                animationSpec = tween(durationMillis = 100),
                label = "goose_chart_readout_swap",
            ) { readout ->
                if (readout == null) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.Center) {
                        if (kicker.isNotBlank() || restValue.isNotBlank() || restTag.isNotBlank()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = kicker.uppercase(),
                                    style = GooseType.Overline.copy(color = kickerColor),
                                    modifier = Modifier.weight(1f).padding(end = GooseSpacing.S8),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                                    Text(
                                        text = restValue,
                                        style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                                        maxLines = 1,
                                    )
                                    if (restTag.isNotEmpty()) {
                                        Text(text = restTag, style = GooseType.Caption, maxLines = 1)
                                    }
                                }
                            }
                            Spacer(Modifier.height(GooseSpacing.S4))
                        }
                        val legendLine = listOfNotNull(title.takeIf { it.isNotBlank() }, restLegend?.takeIf { it.isNotBlank() })
                            .joinToString(" · ")
                        if (legendLine.isNotEmpty()) {
                            Text(
                                text = legendLine,
                                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                } else {
                    val valueColor = when {
                        readout.isGapOrMissing -> tokens.contentTertiary
                        readout.isWarning -> tokens.signalWarning
                        readout.valueColorRole != null -> GooseColorResolver.resolve(readout.valueColorRole, tokens)
                        else -> tokens.contentPrimary
                    }
                    val pinDotColor = when {
                        readout.isWarning -> tokens.signalWarning
                        readout.isGapOrMissing -> tokens.contentTertiary
                        else -> kickerColor
                    }
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.Center) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier.weight(1f).padding(end = GooseSpacing.S8),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                            ) {
                                if (isPinned) {
                                    Box(Modifier.size(6.dp).clip(CircleShape).background(pinDotColor))
                                }
                                Text(
                                    text = readout.primaryLabel,
                                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = readout.valueText,
                                style = GooseType.TabularSmall.copy(color = valueColor),
                                textAlign = TextAlign.End,
                                maxLines = 1,
                            )
                        }
                        Spacer(Modifier.height(GooseSpacing.S4))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = readout.contextLabel,
                                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                modifier = Modifier.weight(1f).padding(end = GooseSpacing.S8),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!readout.deltaOrTag.isNullOrBlank()) {
                                Text(
                                    text = readout.deltaOrTag,
                                    style = GooseType.Caption.copy(
                                        color = if (readout.isWarning) tokens.signalWarning else tokens.contentSecondary,
                                    ),
                                    textAlign = TextAlign.End,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Pinned controls (hidden at rest): plain text and glyph targets, each at least 48 x 48 dp.
        if (isPinned && isActive) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                if (supportsNudge && onNudgePrev != null && onNudgeNext != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        HudGlyphTarget(glyph = "‹", a11yLabel = "Previous point", onClick = onNudgePrev)
                        HudGlyphTarget(glyph = "›", a11yLabel = "Next point", onClick = onNudgeNext)
                    }
                }
                val actionText = activeReadout?.actionLabel
                if (actionText != null && onActionClick != null) {
                    GooseTextDoor(text = if (actionText.trimEnd().endsWith("›")) actionText else "$actionText ›", onClick = onActionClick)
                }
                if (onClearPin != null) {
                    HudGlyphTarget(glyph = "×", a11yLabel = "Clear selection", quiet = true, onClick = onClearPin)
                }
            }
        }
    }
}

@Composable
private fun HudGlyphTarget(
    glyph: String,
    a11yLabel: String,
    quiet: Boolean = false,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .requiredSizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .semantics { contentDescription = a11yLabel }
            .goosePressable(pressedScale = 0.94f, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = glyph,
            style = GooseType.MetricNumber.copy(
                color = if (quiet) tokens.contentSecondary else tokens.contentPrimary,
            ),
        )
    }
}

/** Min, average and max of the window as one line of plain text under the readout. */
@Composable
fun GooseRangeStrip(
    minText: String?,
    avgText: String?,
    maxText: String?,
    overrideText: String? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    if (!overrideText.isNullOrBlank()) {
        Text(
            text = overrideText,
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier.fillMaxWidth().padding(top = GooseSpacing.S8),
        )
        return
    }
    if (minText == null && avgText == null && maxText == null) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = GooseSpacing.S8),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (minText != null) RangeStatPair("MIN", minText)
        if (avgText != null) RangeStatPair("AVG", avgText)
        if (maxText != null) RangeStatPair("MAX", maxText)
    }
}

@Composable
private fun RangeStatPair(label: String, value: String) {
    val tokens = GooseTheme.tokens
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        Text(text = label, style = GooseType.Caption.copy(color = tokens.contentTertiary))
        Text(text = value, style = GooseType.Caption.copy(color = tokens.contentPrimary))
    }
}
