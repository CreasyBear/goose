package com.noop.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class HealthspanRead(
    val source: String, val age: String?, val profileAge: Int?, val detail: String,
    val nights: Int?, val needed: Int, val rows: List<VitalLine>, val isExample: Boolean = false,
)
data class HealthspanPageIntent(val metric: String)

@Composable
fun HealthspanPage(read: HealthspanRead, send: (HealthspanPageIntent) -> Unit) {
    GooseText(read.source, GooseType.Body, Modifier.testTag("healthspan.source"), color = GooseTheme.tokens.textSecondary)
    GooseText(if (read.isExample) "Example body age" else "Body age", GooseType.RowTitle)
    VitalFigure(read.age, "years", "healthspan.age")
    VitalRow(VitalLine(if (read.isExample) "Example age" else "Your age", read.profileAge?.let { "$it years" } ?: "—",
        if (read.isExample) "Sample input" else "From Profile"))
    GooseText(read.detail, GooseType.Body)
    GooseText("Recorded by your strap", GooseType.SectionTitle)
    VitalRow(VitalLine("Nights", read.nights?.let { "$it of ${read.needed}" } ?: "—",
        if (read.nights == null) "Count unavailable" else "Imported nights do not count"))
    GooseText("Measurements", GooseType.SectionTitle)
    read.rows.forEach { line ->
        VitalRow(line, line.metric?.let { key -> { send(HealthspanPageIntent(key)) } })
    }
    GooseText("How it is worked out", GooseType.SectionTitle)
    GooseText(
        if (read.isExample) "This example uses sample sleep, activity and fitness measurements. It does not use your profile or recorded nights."
        else "Goose estimates body age from recorded sleep, activity and fitness over six months. Age and sex come from Profile.",
        GooseType.Body,
    )
}
