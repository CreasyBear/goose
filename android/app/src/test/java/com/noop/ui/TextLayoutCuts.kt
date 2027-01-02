package com.noop.ui

import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign

/**
 * Check each line against the measured text box. Compose can reconstruct a wider paragraph
 * for semantics, so didOverflowWidth can report overflow even when the whole label fits.
 *
 * Android rounds the left edge of a centred line down and the right edge up. With 415 px to spare,
 * a 374 px label therefore spans 375 px between those edges. Use the line's advance for these labels.
 * Keep the visible edges for wrapped text since getLineWidth counts trailing spaces at line breaks.
 */
internal fun TextLayoutResult.cutsText(): Boolean =
    didOverflowHeight || (0 until lineCount).any { line ->
        val width = if (lineCount == 1 && layoutInput.style.textAlign == TextAlign.Center) {
            multiParagraph.getLineWidth(line)
        } else {
            getLineRight(line) - getLineLeft(line)
        }
        isLineEllipsized(line) || width > size.width + 0.5f
    }
