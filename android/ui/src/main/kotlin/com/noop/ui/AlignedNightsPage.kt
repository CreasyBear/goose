package com.noop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class NightComparisonRead(
    val days: Int, val rows: List<TrendFact>, val options: List<TrendChoice> = emptyList(),
    val current: String? = null, val plots: List<TrendPlot> = emptyList(),
)

sealed interface AlignedNightsPageIntent {
    data class Window(val days: Int) : AlignedNightsPageIntent
    data class Compound(val id: String) : AlignedNightsPageIntent
    data object Measurement : AlignedNightsPageIntent
}

@Composable
fun AlignedNightsPage(read: NightComparisonRead, send: (AlignedNightsPageIntent) -> Unit) {
    Column {
        TrendOptions(listOf(21, 90), read.days) { send(AlignedNightsPageIntent.Window(it)) }
        read.plots.forEach { TrendStrip(it) }
        TrendCompounds(read.options, read.current) { send(AlignedNightsPageIntent.Compound(it)) }
        GooseText("What it shows", GooseType.RowTitle)
        TrendFacts(read.rows)
        GooseText("Timing alone cannot show a cause.", GooseType.Caption)
        TrendButton("Change measurement") { send(AlignedNightsPageIntent.Measurement) }
    }
}
