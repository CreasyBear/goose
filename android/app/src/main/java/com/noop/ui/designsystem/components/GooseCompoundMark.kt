package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme

/** The mark is 8 wide. */
internal val GooseMarkSize = 8.dp
private val RingWidth = 2.dp

/**
 * A compound's mark, 8 wide, before its name in every list. The twin of `GooseCompoundMark.swift`.
 *
 * Four colours in four shapes: places 0 to 3 are a dot, 4 to 7 a square, 8 to 11 a ring, 12 to 15 a square ring. The
 * seventeenth compound repeats the first mark. A compound with no curve is a grey ring. One that was never logged draws
 * nothing and takes no room, so leave out the gap after it too: see [isDrawn].
 *
 * A screen reader skips it, because the name follows.
 */
@Composable
fun GooseCompoundMark(mark: GooseMark, modifier: Modifier = Modifier) {
    if (!mark.isDrawn) return
    val tokens = GooseTheme.tokens
    val place = (mark as? GooseMark.Place)?.n
    val color = if (place == null) tokens.textTertiary else tokens.compoundPalette[Math.floorMod(place, tokens.compoundPalette.size)]
    // Which of the four shapes: a compound with no curve is always a ring. Places repeat after sixteen.
    val form = if (place == null) 2 else Math.floorMod(place / 4, 4)
    val shape = if (form == 0 || form == 2) CircleShape else RectangleShape
    Box(modifier.size(GooseMarkSize).then(if (form < 2) Modifier.background(color, shape) else Modifier.border(RingWidth, color, shape)))
}

/** False for a compound that was never logged: nothing stands before its name. */
val GooseMark.isDrawn: Boolean get() = this != GooseMark.NeverLogged
