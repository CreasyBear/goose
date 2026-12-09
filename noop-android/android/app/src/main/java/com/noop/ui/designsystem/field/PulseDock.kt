package com.noop.ui.designsystem.field

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseHighContrast
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.goosePressScale
import com.noop.ui.designsystem.performGooseConfirm

private const val PULSE_FLASH_DURATION_MS = 120

/**
 * Three-glyph optical pulse dock (`Snap · Speak · Repeat`) with `56.dp` circular `0.5.dp` hairline rings, zero
 * container slab/pill, expanding optical pulse feedback, and visible captions across font scales. It is laid out as
 * the page's footer, below the scrolling content, so it never covers a row at any font scale.
 */
@Composable
fun PulseDock(
    onSnap: () -> Unit,
    onSpeak: () -> Unit,
    onRepeat: () -> Unit,
    modifier: Modifier = Modifier,
    repeatEnabled: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    val reducedMotion = LocalGooseReducedMotion.current
    val highContrast = LocalGooseHighContrast.current
    val view = LocalView.current

    val items = listOf(
        Triple("Snap", Icons.Rounded.CameraAlt, true to onSnap),
        Triple("Speak", Icons.Rounded.Mic, true to onSpeak),
        Triple("Repeat", Icons.Rounded.Replay, repeatEnabled to onRepeat),
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument)
            .padding(top = GooseSpacing.S12, bottom = GooseSpacing.S16),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S32, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.Top,
    ) {
        for ((label, icon, stateAction) in items) {
            val (enabled, onClick) = stateAction
            key(label) {
                var pulseTrigger by remember { mutableIntStateOf(0) }
                var pulseActive by remember { mutableStateOf(false) }
                val pulseProgress = remember { Animatable(0f) }
                val interactionSource = remember { MutableInteractionSource() }

                LaunchedEffect(pulseTrigger) {
                    if (pulseTrigger == 0) return@LaunchedEffect
                    pulseActive = true
                    pulseProgress.snapTo(0f)
                    val spec: AnimationSpec<Float> = if (reducedMotion) {
                        tween(durationMillis = PULSE_FLASH_DURATION_MS, easing = LinearEasing)
                    } else {
                        GooseMotion.settle
                    }
                    pulseProgress.animateTo(targetValue = 1f, animationSpec = spec)
                    pulseActive = false
                }

                val ringColor = if (enabled) tokens.borderGraticule else tokens.borderGraticuleFaint
                val disabledAlpha = if (highContrast) 0.55f else GooseMotion.FOVEATED_PERIPHERAL_ALPHA
                val iconTint = if (enabled) tokens.contentPrimary else tokens.contentTertiary.copy(alpha = disabledAlpha)
                val captionColor = if (enabled) tokens.contentTertiary else tokens.contentTertiary.copy(alpha = disabledAlpha)

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(56.dp)
                            .semantics { contentDescription = label }
                            .goosePressScale(enabled = enabled, reducedMotion = reducedMotion)
                            .drawBehind {
                                val hairlinePx = 0.5.dp.toPx()
                                val baseRadius = (size.minDimension - hairlinePx) / 2f
                                drawCircle(
                                    color = ringColor,
                                    radius = baseRadius,
                                    style = Stroke(width = hairlinePx),
                                )
                                if (pulseActive) {
                                    val p = pulseProgress.value.coerceIn(0f, 1f)
                                    val flashAlpha = (1f - p) * 0.85f
                                    if (flashAlpha > 0.005f) {
                                        val pulseRadius = if (reducedMotion) {
                                            baseRadius
                                        } else {
                                            baseRadius * (1f + 0.55f * p)
                                        }
                                        drawCircle(
                                            color = tokens.contentPrimary.copy(alpha = flashAlpha),
                                            radius = pulseRadius,
                                            style = Stroke(width = hairlinePx),
                                        )
                                    }
                                }
                            }
                            .clickable(
                                enabled = enabled,
                                interactionSource = interactionSource,
                                indication = null,
                                role = Role.Button,
                            ) {
                                view.performGooseConfirm()
                                pulseActive = true
                                pulseTrigger++
                                onClick()
                            },
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Spacer(Modifier.height(GooseSpacing.S8))
                    Text(
                        text = label,
                        style = GooseType.Coordinate.copy(color = captionColor),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
