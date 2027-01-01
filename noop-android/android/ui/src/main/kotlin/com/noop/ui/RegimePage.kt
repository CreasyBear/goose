package com.noop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

sealed interface RegimePageIntent {
    data class Window(val days: Int) : RegimePageIntent
}

@Composable
fun RegimePage(read: NightComparisonRead, send: (RegimePageIntent) -> Unit) {
    Column {
        TrendOptions(listOf(21, 90), read.days) { send(RegimePageIntent.Window(it)) }
        read.plots.forEach { TrendStrip(it) }
        GooseText("The step", GooseType.RowTitle)
        TrendFacts(read.rows)
        GooseText("Each side needs seven scored days. Timing alone cannot show a cause.", GooseType.Caption)
    }
}
