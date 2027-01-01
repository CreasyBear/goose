package com.noop.ui.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import kotlinx.coroutines.delay

/**
 * One tap that wrote something. [title] is what it did, `Deleted Vial B`, and [detail] the time of the tap, `21:04`.
 * [minutesLeft] is how long it can still be undone.
 */
@Immutable
data class GooseUndoItem(val id: String, val title: String, val detail: String, val minutesLeft: Int)

/** An Undo that has not taken its row away by now did not work, and may be tried again. */
private const val UNDO_SETTLES_MS = 5_000L
private val UndoRowHeight = 68.dp

/**
 * The section "Can be undone": one row for each tap that wrote something, whatever it was. The twin of
 * `GooseUndoList.swift`. The caller gives the rows, the newest first, and nothing is drawn when there are none.
 *
 * [undo] gets the id of the row. One Undo runs at a time: until its row is gone, no tap here starts another.
 */
@Composable
fun GooseUndoList(items: List<GooseUndoItem>, undo: (String) -> Unit, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    var running by remember { mutableStateOf<String?>(null) }
    val stands = items.any { it.id == running }
    LaunchedEffect(running, stands) {
        if (running == null) return@LaunchedEffect
        if (stands) delay(UNDO_SETTLES_MS)
        running = null
    }
    Column(modifier.fillMaxWidth()) {
        GooseText(
            "Can be undone",
            GooseType.SectionTitle,
            Modifier.padding(bottom = GooseSpacing.S8).semantics { heading() },
        )
        items.forEachIndexed { index, item ->
            key(item.id) {
                if (index > 0) GooseRowLine()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = UndoRowHeight).padding(vertical = GooseSpacing.S8),
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        Modifier.weight(1f).semantics(mergeDescendants = true) {},
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                    ) {
                        GooseText(item.title, GooseType.RowTitle)
                        GooseText("${item.detail}, for ${GooseFormatter.remaining(item.minutesLeft)}", GooseType.Detail)
                    }
                    GooseButton(
                        action = GooseAction(label = "Undo", spoken = "Undo ${item.title}") {
                            if (running == null) {
                                running = item.id
                                undo(item.id)
                            }
                        },
                        kind = GooseButtonKind.Quiet,
                        icon = GooseIcon.Undo,
                        working = running == item.id,
                    )
                }
            }
        }
    }
}
