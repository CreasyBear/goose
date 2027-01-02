package com.noop.ui.designsystem.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme

private val BarRowWidth = 88.dp
private val BarHeight = 6.dp
private val TargetHeight = 16.dp
private val TargetWidth = 1.5.dp

/**
 * How much of a whole. The twin of `GooseAmountBar.swift`: same name, same parameters.
 *
 * With no [whole] there is no bar, and with no [part] neither: an empty bar would say that nothing is there. [wholeName]
 * is what the row says about the whole, `9.75 of 10 mg left` or `80 of 120 g target`, from the formatter. The row shows
 * it. With an empty one there is no bar. [target] is a point inside the whole, in the same measure. [domain] is
 * `tokens.sleep` or `tokens.strain` for a measurement that has a domain colour. With neither that nor a [tone] it is
 * grey. [spoken] is what TalkBack says: [wholeName] unless given. Pass an empty text where the row already says it.
 *
 * It never has the white marker or a beam: those mean here, and an amount is not a place.
 */
@Composable
fun GooseAmountBar(
    part: Double?,
    whole: Double?,
    wholeName: String,
    modifier: Modifier = Modifier,
    target: Double? = null,
    tone: GooseTone = GooseTone.None,
    domain: Color? = null,
    width: GooseTrackWidth = GooseTrackWidth.Row,
    spoken: String? = null,
) {
    if (whole == null || !whole.isFinite() || whole <= 0 || part == null || !part.isFinite() || wholeName.isEmpty()) return
    val tokens = GooseTheme.tokens
    val share = (part / whole).coerceIn(0.0, 1.0).toFloat()
    val mark = target?.takeIf { it.isFinite() && it > 0 && it <= whole }?.let { (it / whole).toFloat() }
    val fill = domain ?: tone.bandColour() ?: tokens.textSecondary
    val words = spoken ?: wholeName
    val sized = if (width == GooseTrackWidth.Row) Modifier.width(BarRowWidth) else Modifier.fillMaxWidth()
    Canvas(
        modifier.then(sized).height(if (mark == null) BarHeight else TargetHeight)
            .clearAndSetSemantics { if (words.isNotEmpty()) contentDescription = words },
    ) {
        val high = BarHeight.toPx()
        val top = (size.height - high) / 2
        fun bar(colour: Color, length: Float) =
            drawRoundRect(colour, Offset(0f, top), Size(length, high), CornerRadius(high / 2))
        bar(tokens.line, size.width)
        // As long as it is high at the least, so that a little left never looks like nothing.
        if (share > 0f) bar(fill, maxOf(high, size.width * share))
        mark?.let {
            val wide = TargetWidth.toPx()
            val x = (size.width * it - wide / 2).coerceIn(0f, (size.width - wide).coerceAtLeast(0f))
            drawRect(tokens.textPrimary, Offset(x, 0f), Size(wide, size.height))
        }
    }
}
