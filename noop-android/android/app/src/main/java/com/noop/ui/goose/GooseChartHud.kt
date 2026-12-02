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
 * Top-pinned fixed-height (46dp) morphing HUD, range strip, range chips, and metric switcher (`1.3`, `4.1`, `4.4`).
 * Strictly consumes `GooseTheme.tokens` (`LocalGooseTokens`). Zero vertical layout shift during scrub.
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
        // Fixed 46dp morphing HUD slot — thumb never obscures it and plot never jumps vertically.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
            contentAlignment = Alignment.Center,
        ) {
            Crossfade(
                targetState = activeReadout,
                animationSpec = tween(durationMillis = 100),
                label = "goose_chart_hud_swap",
            ) { readout ->
                if (readout == null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = kicker,
                                style = GooseType.MonoLabel.copy(color = kickerColor),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = title,
                                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Row(
                                verticalAlignment = Alignment.Bottom,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = restValue,
                                    style = GooseType.MonoMetric.copy(color = tokens.contentPrimary),
                                    textAlign = TextAlign.End,
                                    maxLines = 1,
                                    modifier = Modifier.widthIn(min = 64.dp),
                                )
                                if (restTag.isNotEmpty()) {
                                    Text(
                                        text = restTag,
                                        style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                                        modifier = Modifier.padding(bottom = 2.dp),
                                    )
                                }
                            }
                            if (!restLegend.isNullOrBlank()) {
                                Text(
                                    text = restLegend,
                                    style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (isPinned) {
                                    Box(
                                        modifier = Modifier
                                            .size(5.dp)
                                            .clip(CircleShape)
                                            .background(pinDotColor),
                                    )
                                }
                                Text(
                                    text = readout.primaryLabel,
                                    style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = readout.contextLabel,
                                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = readout.valueText,
                                style = GooseType.MonoMetric.copy(color = valueColor),
                                textAlign = TextAlign.End,
                                maxLines = 1,
                                modifier = Modifier.widthIn(min = 76.dp),
                            )
                            if (!readout.deltaOrTag.isNullOrBlank()) {
                                Text(
                                    text = readout.deltaOrTag,
                                    style = GooseType.MonoCaption.copy(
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

        // Pinned action bar (hidden at rest; FlowRow wraps cleanly on narrow widths so every chip stays >= 48dp x 48dp)
        if (isPinned && isActive) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (supportsNudge && onNudgePrev != null && onNudgeNext != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HudIconActionChip(
                            glyph = "‹",
                            a11yLabel = "Previous point",
                            onClick = onNudgePrev,
                        )
                        HudIconActionChip(
                            glyph = "›",
                            a11yLabel = "Next point",
                            onClick = onNudgeNext,
                        )
                    }
                }
                val actionText = activeReadout?.actionLabel
                if (actionText != null && onActionClick != null) {
                    Box(
                        modifier = Modifier
                            .requiredSizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onActionClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(tokens.surfaceElevated)
                                .border(0.5.dp, tokens.borderDockActive, RoundedCornerShape(999.dp))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = actionText,
                                style = GooseType.MonoLabel.copy(
                                    fontSize = 10.sp,
                                    color = tokens.contentPrimary,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (onClearPin != null) {
                    HudIconActionChip(
                        glyph = "×",
                        a11yLabel = "Clear selection",
                        quiet = true,
                        onClick = onClearPin,
                    )
                }
            }
        }
    }
}

@Composable
private fun HudIconActionChip(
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
        Box(
            modifier = Modifier
                .width(34.dp)
                .height(30.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (quiet) Color.Transparent else tokens.surfaceElevated)
                .border(
                    width = 0.5.dp,
                    color = if (quiet) tokens.borderHairline else tokens.borderGridRule,
                    shape = RoundedCornerShape(6.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = glyph,
                style = GooseType.MonoMetric.copy(
                    fontSize = if (quiet) 15.sp else 17.sp,
                    color = if (quiet) tokens.contentSecondary else tokens.contentPrimary,
                ),
            )
        }
    }
}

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
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier.fillMaxWidth().padding(top = 6.dp),
        )
        return
    }
    if (minText == null && avgText == null && maxText == null) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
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
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary),
        )
        Text(
            text = value,
            style = GooseType.MonoCaption.copy(fontSize = 11.sp, color = tokens.contentPrimary),
        )
    }
}

/**
 * Horizontal `48dp` touch-target range chips (`7D · 14D · 30D · 90D · 1Y · ALL`).
 */
@Composable
fun GooseRangeChips(
    ranges: List<GooseChartRange>,
    selected: GooseChartRange,
    onSelect: (GooseChartRange) -> Unit,
    isEnabled: (GooseChartRange) -> Boolean = { true },
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ranges.forEach { r ->
            val active = r == selected
            val enabled = isEnabled(r)
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .semantics { this.selected = active }
                    .then(
                        if (enabled) {
                            Modifier.goosePressable(pressedScale = 0.95f, role = Role.Tab) { onSelect(r) }
                        } else {
                            Modifier.alpha(0.32f)
                        },
                    )
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = r.label,
                        style = GooseType.MonoLabel.copy(
                            fontSize = 11.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) tokens.contentPrimary else tokens.contentTertiary,
                        ),
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(4.dp))
                    Box(
                        modifier = Modifier
                            .width(20.dp)
                            .height(1.dp)
                            .background(if (active) tokens.contentPrimary else Color.Transparent),
                    )
                }
            }
        }
    }
}

/**
 * Horizontally scrolling `48dp`-tall mono metric switcher chips across Recovery · Sleep · Load · Vitals.
 */
@Composable
fun GooseMetricSwitcherRow(
    metrics: List<GooseMetricKey>,
    selected: GooseMetricKey,
    onSelect: (GooseMetricKey) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        metrics.forEach { m ->
            val active = m == selected
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .semantics { this.selected = active }
                    .goosePressable(pressedScale = 0.96f, role = Role.Tab) { onSelect(m) },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (active) tokens.surfaceElevated else Color.Transparent)
                        .border(
                            width = 0.5.dp,
                            color = if (active) tokens.borderDockActive else tokens.borderHairline,
                            shape = RoundedCornerShape(6.dp),
                        )
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = m.shortLabel.uppercase(),
                        style = GooseType.MonoLabel.copy(
                            fontSize = 11.sp,
                            color = if (active) tokens.contentPrimary else tokens.contentSecondary,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
