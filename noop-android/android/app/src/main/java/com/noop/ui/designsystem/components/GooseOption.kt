package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

/** An option and an answer are drawn 44 high, with [GoosePillMargin] above and below to make 48 for a finger. */
internal val GoosePillHeight = 44.dp
internal val GoosePillMargin = 2.dp
private val OutlineWidth = 1.5.dp

/**
 * A 44 high pill on Pressed, 12 on each side of its label. The chosen one has a white outline. The twin of `GooseOption.swift`.
 *
 * For recent items and a suggestion on a sheet, and for the compounds or measurements under the plots of an Analysis page,
 * where each has its mark. A suggestion fills only what it names. [label] is a whole name and wraps: a name too long for the
 * line has the line to itself.
 */
@Composable
fun GooseOption(
    label: String,
    chosen: Boolean,
    press: () -> Unit,
    modifier: Modifier = Modifier,
    mark: GooseMark? = null,
    enabled: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    val source = remember { MutableInteractionSource() }
    Box(
        modifier
            // The least a finger needs, both ways: 48.
            .widthIn(min = GooseSpacing.TouchTarget)
            .heightIn(min = GooseSpacing.TouchTarget)
            .selectable(chosen, source, indication = null, enabled = enabled, role = Role.Button, onClick = press)
            .goosePress(source)
            .padding(vertical = GoosePillMargin),
        contentAlignment = Alignment.Center,
        propagateMinConstraints = true,
    ) {
        Row(
            Modifier
                .heightIn(min = GoosePillHeight)
                .goosePillShape(if (enabled) tokens.pressed else tokens.raised, outlined = chosen)
                .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (mark != null && mark.isDrawn) GooseCompoundMark(mark)
            GooseText(
                label,
                GooseType.Choice.copy(textAlign = TextAlign.Center),
                Modifier.weight(1f, fill = false),
                color = if (enabled) tokens.textPrimary else tokens.textTertiary,
            )
        }
    }
}

/** The shape an option and an answer share: a filled pill, with the outline that says it is chosen. */
@Composable
internal fun Modifier.goosePillShape(fill: Color, outlined: Boolean): Modifier =
    background(fill, CircleShape).then(if (outlined) Modifier.border(OutlineWidth, GooseTheme.tokens.textPrimary, CircleShape) else Modifier)
