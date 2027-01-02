package com.noop.ui.designsystem.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GOOSE_DOCK_CAPTURE_TAG
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

/** The four tabs. */
enum class GooseDockTab(val label: String) {
    Today("Today"),
    Journal("Journal"),
    Trends("Trends"),
    More("More"),
}

/** The sizes that a page and the notice need from the dock. */
object GooseDockSize {
    val Height = 60.dp

    /** From the sides of the screen. */
    val Side = GooseSpacing.S16

    /** The page is black this far above the dock. */
    val Fade = GooseSpacing.S24

    /** From the bottom of the screen: 24, or 8 above the system's navigation bar if that is higher. */
    val bottom: Dp
        @Composable
        get() = maxOf(GooseSpacing.S24, WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + GooseSpacing.S8)

    /** From the bottom of the screen to the top of the dock. */
    val top: Dp
        @Composable
        get() = Height + bottom
}

private val DockIconSize = 20.dp

/**
 * Four tabs and a separate white add button, 60 high. On tab pages only, and never with a badge. The twin of
 * `GooseDock.swift`.
 *
 * [add] opens the capture sheet for the day on screen. It is off while that day loads.
 */
@Composable
fun GooseDock(selected: GooseDockTab, select: (GooseDockTab) -> Unit, add: GooseAction, modifier: Modifier = Modifier) {
    val tokens = GooseTheme.tokens
    // Dock labels do not grow with the phone's text.
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
        Row(modifier.fillMaxWidth().height(GooseDockSize.Height), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            Row(
                Modifier.weight(1f).fillMaxHeight().background(tokens.raised, CircleShape).padding(GooseSpacing.S4).selectableGroup(),
            ) {
                GooseDockTab.entries.forEach { tab -> DockTab(tab, chosen = tab == selected) { select(tab) } }
            }
            AddButton(add)
        }
    }
}

@Composable
private fun RowScope.DockTab(tab: GooseDockTab, chosen: Boolean, press: () -> Unit) {
    val tokens = GooseTheme.tokens
    val ink = if (chosen) tokens.textPrimary else tokens.textSecondary
    val source = remember { MutableInteractionSource() }
    Column(
        Modifier
            .weight(1f)
            .fillMaxHeight()
            .selectable(chosen, source, indication = null, role = Role.Tab, onClick = press)
            .goosePress(source)
            .background(if (chosen) tokens.pressed else Color.Transparent, CircleShape),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        DockIcon(tab, ink)
        GooseText(tab.label, GooseType.Axis, color = ink, lines = 1)
    }
}

@Composable
private fun AddButton(add: GooseAction) {
    val tokens = GooseTheme.tokens
    val source = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(GooseDockSize.Height)
            .testTag(GOOSE_DOCK_CAPTURE_TAG)
            .clickable(source, indication = null, enabled = add.enabled, role = Role.Button, onClick = add.run)
            .semantics { contentDescription = add.spoken }
            .goosePress(source)
            .background(if (add.enabled) tokens.textPrimary else tokens.raised, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        GooseIconView(GooseIcon.Plus, size = GooseSpacing.S24, color = if (add.enabled) tokens.textOnMain else tokens.textTertiary)
    }
}

/** The lines of each tab's icon, on a square of 24. The Swift twin draws the same ones. */
@Composable
private fun DockIcon(tab: GooseDockTab, color: Color) {
    Canvas(Modifier.size(DockIconSize)) {
        val unit = size.width / 24
        val path = Path()
        fun line(vararg points: Pair<Float, Float>) = points.forEachIndexed { index, (x, y) ->
            if (index == 0) path.moveTo(x * unit, y * unit) else path.lineTo(x * unit, y * unit)
        }
        when (tab) {
            GooseDockTab.Today -> {
                line(4f to 11f, 12f to 4f, 20f to 11f, 20f to 20f, 4f to 20f, 4f to 11f)
                line(12f to 20f, 12f to 14f)
            }
            GooseDockTab.Journal -> {
                line(6f to 4f, 18f to 4f, 18f to 20f, 6f to 20f, 6f to 4f)
                line(10f to 9f, 15f to 9f)
                line(10f to 13f, 15f to 13f)
            }
            GooseDockTab.Trends -> {
                line(4f to 17f, 9f to 11f, 13f to 15f, 20f to 6f)
                line(15f to 6f, 20f to 6f, 20f to 11f)
            }
            GooseDockTab.More -> {
                line(4f to 7f, 20f to 7f)
                line(4f to 12f, 20f to 12f)
                line(4f to 17f, 20f to 17f)
            }
        }
        drawPath(path, color, style = Stroke(2 * unit, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** The page fades to black over 24 above the dock, and is black under it. It takes no touches. */
@Composable
fun GooseDockFade(modifier: Modifier = Modifier) {
    val page = GooseTheme.tokens.page
    val fade = remember(page) { Brush.verticalGradient(listOf(page.copy(alpha = 0f), page)) }
    Column(modifier.fillMaxWidth()) {
        Spacer(Modifier.fillMaxWidth().height(GooseDockSize.Fade).background(fade))
        Spacer(Modifier.fillMaxWidth().height(GooseDockSize.top).background(page))
    }
}
