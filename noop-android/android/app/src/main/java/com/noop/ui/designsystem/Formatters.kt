package com.noop.ui.designsystem

import androidx.compose.runtime.Composable

/** The one date and time formatter: the phone's 12 / 24 hour clock and locale order. Features never call ofPattern. */
typealias GooseDateFormats = com.noop.ui.goose.GooseDateFormats

@Composable
fun rememberGooseDateFormats(): GooseDateFormats = com.noop.ui.goose.rememberGooseDateFormats()
