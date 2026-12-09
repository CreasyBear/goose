package com.noop.ui.goals

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Whether [r] lost text to its box: an ellipsis, lines past `maxLines`, a line wider than a bounded box, or a paragraph
 * taller than its box. This is what `hasVisualOverflow` means; the semantics copy of a `BasicText` layout reports
 * `didOverflowWidth` for every text (its paragraph is as wide as the constraint, its size as wide as the words), so
 * the flag itself cannot be read from a test.
 */
internal fun isCut(r: TextLayoutResult): Boolean {
    if (r.multiParagraph.didExceedMaxLines) return true
    if (r.multiParagraph.height > r.size.height + 0.5f) return true
    return (0 until r.lineCount).any { line ->
        r.isLineEllipsized(line) || (r.layoutInput.constraints.hasBoundedWidth && r.getLineRight(line) - r.getLineLeft(line) > r.size.width + 0.5f)
    }
}

/** Every text laid out on screen fits its box: nothing is cut to an ellipsis or clipped. */
internal fun ComposeContentTestRule.assertNoTextCut() {
    val nodes = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes()
    assertTrue("some text is laid out", nodes.isNotEmpty())
    val cut = nodes.flatMap { n ->
        val results = mutableListOf<TextLayoutResult>()
        n.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        results.filter(::isCut).map { it.layoutInput.text.text }
    }
    assertEquals("text cut at 360 dp × 1.3", emptyList<String>(), cut)
}
