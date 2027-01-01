package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

private val MenuRowHeight = 48.dp
private val CheckWidth = 20.dp

/**
 * One choice in a [GooseMenu]. [title] is the choice: "mg", "Amount not recorded". [detail] is what choosing it will do:
 * "Clears the amount", "Saves the dose with no number". [trailing] is what it gives, at the right: the amount in that unit.
 */
@Immutable
data class GooseMenuRow(
    val id: String,
    val title: String,
    val detail: String? = null,
    val trailing: String? = null,
    val chosen: Boolean,
)

/**
 * Short choices that one word names, such as a unit. Six at most. The twin of `GooseMenu.swift`.
 *
 * It opens under the control it belongs to, and above it when there is no room under it. It never covers it. The current
 * choice has a check. A tap calls [select], then [dismiss]; a tap beside the menu and system back only [dismiss].
 *
 * [anchor] is the control's frame in its window: put [gooseMenuAnchor] on the control.
 *
 * Never for a vial: that choice needs the dose, the draw and a date, so it is the Vial pane. Never for navigation.
 */
@Composable
fun GooseMenu(rows: List<GooseMenuRow>, anchor: IntRect, select: (String) -> Unit, dismiss: () -> Unit) {
    val tokens = GooseTheme.tokens
    val density = LocalDensity.current
    val window = LocalView.current.rootView
    val gap = with(density) { GooseSpacing.S8.roundToPx() }
    val margin = with(density) { GooseSpacing.PageMargin.roundToPx() }
    // The larger side. A menu higher than that scrolls.
    val highest = maxOf(window.height - anchor.bottom, anchor.top) - gap - margin
    val widest = (window.width - 2 * margin).coerceAtLeast(0)
    val place = remember(anchor, gap, margin) { MenuPlace(anchor, gap, margin) }
    val shape = RoundedCornerShape(GooseRadius.cardCorner)
    Popup(place, onDismissRequest = dismiss, properties = PopupProperties(focusable = true)) {
        Column(
            with(density) {
                Modifier
                    .widthIn(min = anchor.width.coerceAtMost(widest).toDp(), max = widest.toDp())
                    .heightIn(max = highest.coerceAtLeast(0).toDp())
            }
                .shadow(GooseSpacing.S16, shape)
                .clip(shape)
                .background(tokens.pressed)
                .verticalScroll(rememberScrollState())
                .width(IntrinsicSize.Max)
                .selectableGroup(),
        ) {
            rows.forEach { row ->
                key(row.id) {
                    MenuRow(row) {
                        select(row.id)
                        dismiss()
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuRow(row: GooseMenuRow, press: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = MenuRowHeight)
            .selectable(row.chosen, source, indication = null, role = Role.RadioButton, onClick = press)
            .background(if (pressed) GooseTheme.tokens.line else Color.Transparent)
            .padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S8),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.widthIn(min = CheckWidth)) { if (row.chosen) GooseIconView(GooseIcon.Check, size = CheckWidth) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            // No line limit: both wrap.
            GooseText(row.title, GooseType.RowTitle)
            row.detail?.let { GooseText(it, GooseType.Detail) }
        }
        row.trailing?.let { GooseText(it, GooseType.Body) }
    }
}

/** 8 under the control, or 8 above it, and 20 clear of the sides. */
private class MenuPlace(private val anchor: IntRect, private val gap: Int, private val margin: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val under = windowSize.height - anchor.bottom - gap - margin
        val above = anchor.top - gap - margin
        val opensUnder = popupContentSize.height <= under || under >= above
        val left = minOf(anchor.left, windowSize.width - margin - popupContentSize.width)
        return IntOffset(
            left.coerceAtLeast(margin),
            if (opensUnder) anchor.bottom + gap else anchor.top - gap - popupContentSize.height,
        )
    }
}

/** Tells [frame] where this control is in its window, for the `anchor` of its [GooseMenu]. */
fun Modifier.gooseMenuAnchor(frame: (IntRect) -> Unit): Modifier = onGloballyPositioned { frame(it.boundsInWindow().roundToIntRect()) }
