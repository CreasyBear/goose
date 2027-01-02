package com.noop.ui.biohack

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.noop.biohack.UndoableOperation
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreDoseRules
import com.noop.core.runCatchingCancellable
import com.noop.data.JournalStore
import com.noop.ui.GooseNoticeBoard
import com.noop.ui.designsystem.components.GooseBarRow
import com.noop.ui.designsystem.components.GooseDotLine
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.journal.JournalUndo
import com.noop.ui.recovery.RecoveryRead
import java.time.ZoneId

/** Shared [GooseBarRow] forwarding entry for `com.noop.ui.biohack` supply pages. */
@Composable
internal fun SupplyBarRow(
    title: String, detail: String?, mark: GooseMark?, kind: GooseRowKind, part: Double?, whole: Double?, wholeName: String,
    modifier: Modifier = Modifier, open: (() -> Unit)? = null, note: String? = null, under: @Composable () -> Unit,
) = GooseBarRow(
    title = title, detail = detail, mark = mark, kind = kind, part = part, whole = whole, wholeName = wholeName,
    modifier = modifier, open = open, note = note, under = under,
)

/** Shared [GooseDotLine] forwarding entry for `com.noop.ui.biohack` supply pages. */
@Composable
internal fun SupplyDotLine(text: String, tone: GooseTone, modifier: Modifier = Modifier) =
    GooseDotLine(text = text, tone = tone, modifier = modifier)

/** What the notice after a tap on these pages says, by the core's own list of what can be undone, with its one Undo. */
internal object SupplyNotices {
    /** [kind] is what the core calls the thing: `vial`, `program`, `recipe`. [changes] are what else the tap did, [telling] what the core's own count says of that. */
    suspend fun saved(
        kind: String, context: Context, notices: GooseNoticeBoard?, zone: ZoneId, title: String? = null, changes: List<String> = emptyList(),
        telling: (UndoableOperation) -> List<String> = { emptyList() },
    ) {
        val operation = runCatchingCancellable { JournalUndo.all(context).firstOrNull { it.kind.startsWith("$kind.") } }.getOrNull()
        JournalUndo.announce(context, notices, zone, title, changes + operation?.let(telling).orEmpty()) { it.id == operation?.id }
    }
}

/** The units the core offers for a compound, each with the same dose in it. An empty one is a dose that has no amount there. */
@Composable
internal fun rememberDoseUnits(compoundId: String, entry: CoreDoseRules.DoseEntry): List<CoreDoseRules.DoseEntry> {
    val context = LocalContext.current
    var units by remember(compoundId) { mutableStateOf(listOf(entry)) }
    LaunchedEffect(compoundId, entry) {
        val offered = RecoveryRead.of { JournalStore.biohackStoreOrShut(context).doseUnits(compoundId).units }.answer?.map { DoseUnit.valueOf(it.name) } ?: listOf(entry.unit)
        units = (offered + entry.unit).distinct().map { CoreDoseRules.changeUnit(entry, it) }
    }
    return units
}
