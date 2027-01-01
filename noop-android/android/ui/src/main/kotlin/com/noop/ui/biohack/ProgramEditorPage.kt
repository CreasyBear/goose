package com.noop.ui.biohack

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import com.noop.readmodel.ProgramEditIntent
import com.noop.readmodel.ProgramEditorRead
import com.noop.readmodel.ProgramEditorRow
import com.noop.readmodel.ProgramField
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

/** Inline content of the existing scrollable Goose capture sheet. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProgramEditorPage(read: ProgramEditorRead, send: (ProgramEditIntent) -> Unit) {
    val colors = GooseTheme.tokens
    val control = Modifier.heightIn(min = GooseSpacing.TouchTarget).clip(GooseShapes.Control)
    val inset = Modifier.padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        read.rows.forEach { row ->
            when (row) {
                is ProgramEditorRow.Heading -> GooseText(row.text, GooseType.Overline, color = colors.coreInkTertiary)
                is ProgramEditorRow.Note -> GooseText(row.text, GooseType.Body,
                    color = if (row.warning) colors.signalWarning else colors.contentSecondary)
                is ProgramEditorRow.Field -> key(read.scheduleId, row.key) {
                    val input = when (row.key) {
                        ProgramField.Search, ProgramField.StartTime -> KeyboardType.Text
                        is ProgramField.Amount -> KeyboardType.Decimal
                        else -> KeyboardType.Number
                    }
                    Row(control.fillMaxWidth().background(colors.surfaceElevated).then(inset),
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                        verticalAlignment = Alignment.CenterVertically) {
                        GooseText(row.title, GooseType.Body, Modifier.weight(1f))
                        BasicTextField(
                            value = row.text, onValueChange = { send(ProgramEditIntent.Type(row.key, it)) },
                            modifier = Modifier.weight(1f).semantics { contentDescription = row.title },
                            textStyle = GooseType.RowTitle.copy(color = colors.contentPrimary),
                            cursorBrush = SolidColor(colors.contentPrimary), singleLine = true,
                            enabled = !read.saving, keyboardOptions = KeyboardOptions(keyboardType = input),
                        )
                    }
                }
                is ProgramEditorRow.Choices -> FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                ) {
                    row.options.forEach { choice ->
                        Box(control.background(if (choice.selected) colors.surfaceActionPrimary else colors.surfaceElevated)
                            .selectable(choice.selected, enabled = !read.saving, role = Role.RadioButton) { send(choice.intent) }
                            .then(inset), contentAlignment = Alignment.Center) {
                            GooseText(choice.label, GooseType.Choice,
                                color = if (choice.selected) colors.contentOnActionPrimary else colors.contentPrimary)
                        }
                    }
                }
                is ProgramEditorRow.Reminder -> Row(
                    control.fillMaxWidth().toggleable(row.enabled, enabled = !read.saving, role = Role.Switch) {
                        send(ProgramEditIntent.Remind(it))
                    }.then(inset), verticalAlignment = Alignment.CenterVertically,
                ) {
                    GooseText(row.title, GooseType.Body, Modifier.weight(1f))
                    GooseText(if (row.enabled) "On" else "Off", GooseType.Choice)
                }
                is ProgramEditorRow.Action -> Box(
                    control.fillMaxWidth().background(if (row.primary) colors.surfaceActionPrimary else colors.surfaceElevated)
                        .clickable(enabled = !read.saving, role = Role.Button) { send(row.intent) }.then(inset),
                    contentAlignment = Alignment.Center,
                ) {
                    GooseText(row.title, GooseType.Button,
                        color = if (row.primary) colors.contentOnActionPrimary else colors.contentPrimary)
                }
            }
        }
    }
}
