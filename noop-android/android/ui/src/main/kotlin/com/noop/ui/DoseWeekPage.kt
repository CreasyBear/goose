package com.noop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class DoseWeekRead(
    val days: Int,
    val rows: List<TrendFact>,
    val doses: List<TrendFact>,
    val dosesReadable: Boolean,
    val doseDates: String,
)
sealed interface DoseWeekPageIntent {
    data class Window(val days: Int) : DoseWeekPageIntent
    data class Dose(val index: Int) : DoseWeekPageIntent
}

@Composable
fun DoseWeekPage(read: DoseWeekRead, send: (DoseWeekPageIntent) -> Unit) {
    Column {
        GooseText("Nights after doses", GooseType.RowTitle)
        TrendOptions(listOf(7, 30), read.days) { send(DoseWeekPageIntent.Window(it)) }
        GooseText(
            "Dose dates · ${read.doseDates}",
            GooseType.RowTitle,
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            digits = true,
        )
        GooseText("Resting heart rate the morning after", GooseType.Body)
        TrendFacts(read.rows)
        GooseText(if (read.dosesReadable) "Logged doses · " + read.doses.size else "Doses not loaded", GooseType.RowTitle)
        read.doses.forEachIndexed { i, dose ->
            TrendButton(dose.title + " · " + dose.value + "  ›") { send(DoseWeekPageIntent.Dose(i)) }
        }
    }
}
