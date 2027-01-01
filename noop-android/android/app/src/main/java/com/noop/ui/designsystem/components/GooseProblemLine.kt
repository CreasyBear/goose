package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

/**
 * What went wrong, straight under the control that failed: `Not saved. Rest mode is still off.` It says what is true now,
 * and stays until the user acts. The twin of `GooseProblemLine.swift`.
 *
 * [retry] is the way out: "Try again", with the icon for again. With [opensPage] it opens the place where this is fixed, such as
 * the phone's settings, and has a chevron instead.
 */
@Composable
fun GooseProblemLine(text: String, modifier: Modifier = Modifier, retry: GooseAction? = null, opensPage: Boolean = false) {
    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            Row(
                // It appears after a tap somewhere else, so TalkBack is told.
                Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                GooseToneDot(tone = GooseTone.Low, role = GooseType.Body)
                GooseText(text, GooseType.Body, Modifier.weight(1f), color = GooseTheme.tokens.textPrimary)
            }
            if (retry != null) {
                GooseButton(
                    action = retry, kind = GooseButtonKind.Quiet, opensPage = opensPage, icon = if (opensPage) null else GooseIcon.Again,
                )
            }
        },
    ) { measurables, constraints ->
        // A button that would take more than half of the width stands under the sentence, in line with its words, so what went wrong
        // always has room.
        val bounded = constraints.hasBoundedWidth
        val indent = (ToneDotSize + GooseSpacing.S8).roundToPx()
        val most = if (bounded) (constraints.maxWidth - indent).coerceAtLeast(0) else Constraints.Infinity
        val button = measurables.getOrNull(1)?.measure(Constraints(maxWidth = most))
        val taken = if (button == null) 0 else button.width + GooseSpacing.S16.roundToPx()
        val beside = !bounded || taken <= constraints.maxWidth / 2
        val sentence = measurables[0].measure(
            if (bounded) Constraints(maxWidth = constraints.maxWidth - if (beside) taken else 0) else Constraints(),
        )
        val width = if (bounded) constraints.maxWidth else sentence.width + taken
        val buttonHeight = button?.height ?: 0
        val height = if (beside) maxOf(sentence.height, buttonHeight) else sentence.height + buttonHeight
        layout(width, height) {
            sentence.placeRelative(0, if (beside) (height - sentence.height) / 2 else 0)
            when {
                button == null -> Unit
                beside -> button.placeRelative(width - button.width, (height - buttonHeight) / 2)
                else -> button.placeRelative(indent, sentence.height)
            }
        }
    }
}

private val ToneDotSize = 8.dp

/**
 * The 8 wide mark before a line that needs a look, as high as the first line of the words in [role] beside it.
 * [GooseTone.None] draws nothing and takes no room.
 */
@Composable
internal fun GooseToneDot(tone: GooseTone, role: TextStyle, modifier: Modifier = Modifier) {
    val tokens = GooseTheme.tokens
    val color = when (tone) {
        GooseTone.Good -> tokens.good
        GooseTone.Middle -> tokens.middle
        GooseTone.Low -> tokens.low
        GooseTone.None -> return
    }
    val line = with(LocalDensity.current) { role.lineHeight.toDp() }
    Box(modifier.height(line), contentAlignment = Alignment.Center) {
        Box(Modifier.size(ToneDotSize).background(color, CircleShape))
    }
}
