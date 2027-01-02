package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

public enum class LatestCaffeineSheetIntent { Close }
public data class CaffeineFacts(
    val latest: String,
    val bedtime: String,
    val doseMg: String,
    val thresholdMg: String,
    val atBedMg: String,
    val halfLifeHours: String,
    val passed: Boolean,
)

@Composable
public fun LatestCaffeineSheet(read: CaffeineFacts, send: (LatestCaffeineSheetIntent) -> Unit) {
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxWidth().background(tokens.sheet).verticalScroll(rememberScrollState()).padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GooseText("Latest caffeine", GooseType.SectionTitle, Modifier.weight(1f), color = tokens.textPrimary)
            TimelineAction("Close", "timeline.caffeine.close") { send(LatestCaffeineSheetIntent.Close) }
        }
        listOf(
            "Latest time" to read.latest,
            "Last oral dose" to read.doseMg,
            "Target at bed" to read.thresholdMg,
            "Bedtime" to read.bedtime,
            "From logged doses at bed" to read.atBedMg,
            "Half-life" to read.halfLifeHours,
        ).forEachIndexed { index, (label, value) ->
            if (index > 0) Spacer(Modifier.fillMaxWidth().height(1.dp).background(tokens.line))
            Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                GooseText(label, GooseType.RowTitle, Modifier.weight(1f), color = tokens.textPrimary)
                GooseText(value, GooseType.Body, color = tokens.textSecondary)
            }
            if (index == 0 && read.passed) GooseText("That time has passed", GooseType.Detail, color = tokens.textSecondary)
        }
        GooseText("The time estimate models one dose of the last recorded size. It leaves bedtime unchanged.",
            GooseType.Detail, color = tokens.textSecondary)
    }
}
