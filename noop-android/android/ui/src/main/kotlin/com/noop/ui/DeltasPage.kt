package com.noop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

sealed interface DeltasPageIntent {
    data class Window(val days: Int) : DeltasPageIntent
    data class Metric(val index: Int) : DeltasPageIntent
}

@Composable
fun DeltasPage(read: NightComparisonRead, send: (DeltasPageIntent) -> Unit) {
    Column {
        TrendOptions(listOf(7, 30), read.days) { send(DeltasPageIntent.Window(it)) }
        GooseText(if (read.days == 7) "Last 7 days against the previous 30" else "Last 30 days against the previous 90", GooseType.RowTitle)
        read.rows.forEachIndexed { index, row ->
            TrendButton(row.title + "   " + row.value + "  ›") { send(DeltasPageIntent.Metric(index)) }
            GooseText(row.note, GooseType.Caption)
        }
        GooseText("Rest, sick and unfinished days are left out.", GooseType.Caption)
    }
}
