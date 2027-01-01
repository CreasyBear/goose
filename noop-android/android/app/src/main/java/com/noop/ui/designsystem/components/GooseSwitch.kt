package com.noop.ui.designsystem.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.LocalGooseReducedMotion

private val SwitchWidth = 52.dp
private val SwitchHeight = 32.dp
private val ThumbEdge = 4.dp
private const val OFF_ALPHA = 0.4f

/**
 * On or off, 52 by 32. On is Good, off is Pressed. The twin of `GooseSwitch.swift`.
 *
 * It shows [isOn] and holds nothing itself, so give it the stored state: when a save fails, that state goes back and the
 * switch with it. [spoken] names what it turns on. In a row use [GooseListRow] with `Toggle`: there the whole row flips it.
 */
@Composable
fun GooseSwitch(
    isOn: Boolean,
    spoken: String,
    change: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val source = remember { MutableInteractionSource() }
    Box(
        modifier
            // The least a finger needs, both ways: 48.
            .sizeIn(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget)
            .toggleable(
                value = isOn,
                interactionSource = source,
                indication = null,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = change,
            )
            .semantics { contentDescription = spoken }
            .goosePress(source),
        contentAlignment = Alignment.Center,
    ) {
        GooseSwitchFace(isOn, enabled = enabled)
    }
}

/** The drawing alone, for a row that is the control itself. */
@Composable
internal fun GooseSwitchFace(isOn: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val tokens = GooseTheme.tokens
    val reduced = LocalGooseReducedMotion.current
    val side by animateFloatAsState(if (isOn) 1f else -1f, GooseMotion.specOrSnap(reduced, GooseMotion.coreFeedback), label = "switch")
    Box(
        modifier
            .alpha(if (enabled) 1f else OFF_ALPHA)
            .size(SwitchWidth, SwitchHeight)
            .background(if (isOn) tokens.good else tokens.pressed, CircleShape)
            .padding(ThumbEdge),
        contentAlignment = BiasAlignment(side, 0f),
    ) {
        Box(Modifier.size(SwitchHeight - ThumbEdge * 2).background(if (isOn) tokens.textOnMain else tokens.textPrimary, CircleShape))
    }
}
