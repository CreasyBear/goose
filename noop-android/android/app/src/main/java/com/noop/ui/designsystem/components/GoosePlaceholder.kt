package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme

private val PlaceholderHeight = 14.dp

/**
 * Where a value will stand once it has loaded: a flat bar. It does not move, and it is never a number. The twin of
 * `GoosePlaceholder.swift`.
 */
@Composable
fun GoosePlaceholder(width: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier
            .width(width)
            .height(PlaceholderHeight)
            .background(GooseTheme.tokens.raised)
            .semantics { contentDescription = "Loading" },
    )
}
