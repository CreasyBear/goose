package com.noop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

enum class TermsPageIntent { Accept, Close }

@Composable
fun TermsPage(read: SetupRead, send: (TermsPageIntent) -> Unit) {
    val secondary = GooseTheme.tokens.textSecondary
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GooseText(read.version, GooseType.Detail, color = secondary)
        read.points.forEach { (heading, detail) ->
            GooseText(heading, GooseType.RowTitle)
            GooseText(detail, GooseType.Body, color = secondary)
        }
        GooseText(read.attest, GooseType.RowTitle)
        read.statements.forEach { GooseText(it, GooseType.Body, color = secondary) }
        GooseText(read.footer, GooseType.Detail, color = secondary)
        read.notice?.let { GooseText(it, GooseType.Body, color = GooseTheme.tokens.signalDestructive) }
        FoodActionPill(read.consent, primary = true) { send(TermsPageIntent.Accept) }
        FoodActionPill("Close", primary = false) { send(TermsPageIntent.Close) }
    }
}
