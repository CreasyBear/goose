package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.rememberBatterySaverOn
import kotlin.math.roundToInt

private val BandHeight = 232.dp
private val BandFade = 24.dp

/**
 * The Pond as a scene at the end of Today, edge to edge, over the row that opens it. The twin of `GoosePondBand.swift`: same
 * name, same parameters, same sizes.
 *
 * - [alive]: what the page knows, such as whether its tab is showing. The band adds reduced motion, battery saver and being
 *   off the screen.
 * - [timeOfDay] and [mood]: the words in the row, "Night" and "asleep".
 * - [focus]: the goose's place in the scene, from 0 to 1 both ways, from the world's `gooseX` and `gooseY` through the projection the
 *   scene draws with. With it the band is a near view: the scene gets a room twice as wide and twice as high, and the band shows the
 *   part around the goose, which stands in the middle, 60% down. The view goes with it and stops at the edges of the scene. Without
 *   it the band shows the whole Pond, small. It is read while placing, so a goose that moves only moves the scene.
 * - [scene]: the live `GoosePondScene`, not a copy. It is never scaled, so its pixels stay whole. It is given false when the band
 *   must be still, and whoever steps the Pond stops then.
 *
 * Give it the full width of the page: its row keeps the side margin itself. It takes no touches of its own. A tap anywhere
 * opens the Pond.
 */
@Composable
fun GoosePondBand(
    timeOfDay: String,
    mood: String,
    open: () -> Unit,
    scene: @Composable (alive: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    alive: Boolean = true,
    focus: (() -> Offset)? = null,
) {
    val page = GooseTheme.tokens.page
    val reducedMotion = LocalGooseReducedMotion.current
    val batterySaver by rememberBatterySaverOn()
    var onScreen by remember { mutableStateOf(false) }
    val latestOpen by rememberUpdatedState(open)
    val moves = alive && onScreen && !reducedMotion && !batterySaver
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(BandHeight)
                .clipToBounds()
                .onGloballyPositioned { onScreen = it.boundsInWindow().height > 0f }
                // The row under it says the same and is the button.
                .clearAndSetSemantics {},
        ) {
            // Reduced motion is how the scene itself holds still.
            CompositionLocalProvider(LocalGooseReducedMotion provides !moves) {
                val room = if (focus == null) Modifier else Modifier.nearView(focus)
                Box(Modifier.matchParentSize().then(room), propagateMinConstraints = true) { scene(moves) }
            }
            Box(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().height(BandFade)
                    .background(Brush.verticalGradient(listOf(page, page.copy(alpha = 0f)))),
            )
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(BandFade)
                    .background(Brush.verticalGradient(listOf(page.copy(alpha = 0f), page))),
            )
            // Over the scene, so a touch never reaches it.
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { latestOpen() } })
        }
        GooseListRow(
            title = "Pond",
            kind = GooseRowKind.Link("$timeOfDay, $mood"),
            modifier = Modifier.padding(horizontal = GooseSpacing.PageMargin),
            open = open,
        )
    }
}

private const val NEAR = 2
private const val GOOSE_ACROSS = 0.5f
private const val GOOSE_DOWN = 0.6f

/** The scene in a room twice as wide and twice as high as the band, moved so that the goose stands in the middle and 60% down. */
private fun Modifier.nearView(focus: () -> Offset): Modifier = layout { measurable, constraints ->
    val band = IntSize(constraints.maxWidth, constraints.maxHeight)
    val scene = measurable.measure(Constraints.fixed(band.width * NEAR, band.height * NEAR))
    layout(band.width, band.height) {
        val corner = pondCorner(focus(), band)
        scene.place(corner.x, corner.y)
    }
}

/** Where the scene's upper left corner stands in the band, never so far that the band shows past an edge of the scene. */
internal fun pondCorner(focus: Offset, band: IntSize): IntOffset {
    fun place(share: Float, length: Int, at: Float): Int =
        (length * at - (if (share.isFinite()) share else at) * length * NEAR).roundToInt().coerceIn(length - length * NEAR, 0)
    return IntOffset(place(focus.x, band.width, GOOSE_ACROSS), place(focus.y, band.height, GOOSE_DOWN))
}
