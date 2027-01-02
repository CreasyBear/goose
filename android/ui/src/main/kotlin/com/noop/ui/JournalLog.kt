@file:JvmName("JournalLogRenderer")

package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.noop.readmodel.JournalIntent
import com.noop.readmodel.JournalItemKind
import com.noop.readmodel.JournalRowState
import com.noop.readmodel.JournalState
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

/** Inline check-in. The host supplies the existing badge and orb controls and owns every edit. */
@Composable
fun JournalLog(
    state: JournalState,
    send: (JournalIntent) -> Unit,
    choices: @Composable (JournalRowState, (Boolean) -> Unit) -> Unit,
    stepper: @Composable (JournalRowState, (Double?) -> Unit) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S16, vertical = GooseSpacing.S12)) {
        val rows = state.rows.filterNot { it.hidden }
        rows.forEachIndexed { index, row ->
            key(state.dateIso, row.canonical) {
                if (index == 0 || rows[index - 1].groupKey != row.groupKey) {
                    GooseText(
                        text = row.groupKey,
                        role = GooseType.Overline,
                        color = tokens.coreInkTertiary,
                        modifier = Modifier.padding(top = if (index == 0) GooseSpacing.Zero else GooseSpacing.S12, bottom = GooseSpacing.S4),
                    )
                } else {
                    Box(Modifier.fillMaxWidth().height(GooseSpacing.SurfaceHairlineWidth).background(tokens.coreDivider))
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f).padding(end = GooseSpacing.S8),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                    ) {
                        GooseText(
                            text = row.displayName,
                            role = GooseType.TabularSmall.copy(fontWeight = FontWeight.Medium),
                            color = tokens.contentPrimary,
                            lines = 1,
                        )
                        val note = row.note
                        if (!note.isNullOrBlank()) {
                            GooseText(note, role = GooseType.AxisTabular, color = tokens.coreInkTertiary, lines = 1)
                        }
                    }
                    when (row.kind) {
                        JournalItemKind.Bool -> choices(row) { selected ->
                            val intent = row.choice(selected)
                            if (state.accepts(row, intent)) send(intent)
                        }
                        JournalItemKind.Numeric -> stepper(row) { value ->
                            val intent = JournalIntent.SetNumeric(row.canonical, value)
                            if (state.accepts(row, intent)) send(intent)
                        }
                    }
                }
            }
        }
    }
}
