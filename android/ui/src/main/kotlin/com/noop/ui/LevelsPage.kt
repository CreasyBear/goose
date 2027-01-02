package com.noop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class ExposureRead(
    val days: Int, val options: List<TrendChoice>, val current: String, val measurement: String,
    val comparison: List<TrendFact>,
)

sealed interface LevelsPageIntent {
    data class Window(val days: Int) : LevelsPageIntent
    data class Compound(val id: String) : LevelsPageIntent
    data object Measurement : LevelsPageIntent
}

@Composable
fun LevelsPage(read: ExposureRead, send: (LevelsPageIntent) -> Unit) {
    Column {
        GooseText("Levels against measurements", GooseType.RowTitle)
        TrendOptions(listOf(30, 90), read.days) { send(LevelsPageIntent.Window(it)) }
        TrendCompounds(read.options, read.current) { send(LevelsPageIntent.Compound(it)) }
        TrendButton("Measurement · " + read.measurement + "  ›") { send(LevelsPageIntent.Measurement) }
        TrendFacts(read.comparison)
        GooseText("Timing alone cannot show a cause.", GooseType.Caption)
    }
}
