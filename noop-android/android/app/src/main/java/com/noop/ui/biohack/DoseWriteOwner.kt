package com.noop.ui.biohack

import android.content.Context
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.UnknownSupplyHistory
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class JournalFailureKind { Busy, Storage, Rejected }

internal fun Exception.journalFailureKind(): JournalFailureKind =
    when (generateSequence<Throwable>(this) { it.cause }.filterIsInstance<SQLiteException>().firstOrNull()) {
        is SQLiteDatabaseLockedException -> JournalFailureKind.Busy
        null -> JournalFailureKind.Rejected
        else -> JournalFailureKind.Storage
    }

internal fun Exception.journalReason(fallback: String, busy: String = "The journal is busy. Try again."): String =
    when (journalFailureKind()) {
        JournalFailureKind.Busy -> busy
        JournalFailureKind.Storage -> fallback
        JournalFailureKind.Rejected -> if (this is IllegalStateException || this is IllegalArgumentException) message ?: fallback else fallback
    }

internal fun Exception.undoFailure(fallback: String) = IntakeUndoResult.Failed(
    journalReason(fallback, "The journal is busy. Undo did not finish. Retry to finish the change."),
    journalFailureKind(),
)

internal class DoseWriteOwner {
    private val current = MutableStateFlow<DoseWriteState>(DoseWriteState.Ready)
    val state = current.asStateFlow()

    fun dismissFailure() {
        val shown = current.value
        if (shown is DoseWriteState.Failed) current.compareAndSet(shown, DoseWriteState.Ready)
    }

    suspend fun submit(write: suspend () -> Unit, acknowledged: () -> Unit) {
        val before = current.value
        if (before == DoseWriteState.Pending || !current.compareAndSet(before, DoseWriteState.Pending)) return
        try {
            write()
        } catch (e: CancellationException) {
            current.value = DoseWriteState.Ready
            throw e
        } catch (e: Exception) {
            val reason = e.journalReason("The journal could not save this change.")
            current.value = DoseWriteState.Failed(reason, e is UnknownSupplyHistory, e.journalFailureKind())
            return
        }
        current.value = DoseWriteState.Ready
        acknowledged()
    }
}

@Composable
internal fun DoseWriteStatus(state: DoseWriteState, onJournalOnly: (() -> Unit)? = null) {
    val label = when (state) {
        DoseWriteState.Ready -> return
        DoseWriteState.Pending -> "Saving…"
        is DoseWriteState.Failed -> state.reason
    }
    Text(label, style = GooseType.Caption, color = GooseTheme.tokens.contentPrimary)
    if (state is DoseWriteState.Failed && state.canDeleteJournalOnly && onJournalOnly != null) {
        GooseTextDoor(text = "Delete journal entry only", onClick = onJournalOnly)
    }
}

/** The one way a screen deletes a dose: delete under the writer, then hand back the Undo receipt. */
internal suspend fun DoseWriteOwner.deleteDose(
    context: Context,
    id: String,
    day: String,
    journalOnly: Boolean = false,
    ticket: String = UUID.randomUUID().toString(),
    onDeleted: (UndoableCommitReceipt) -> Unit,
) = submit({ BiohackStoreProvider.deleteDose(context, id, ticket, journalOnly) }) {
    onDeleted(deletedDoseReceipt(id, day, ticket, context))
}

internal fun deletedDoseReceipt(
    id: String,
    day: String,
    ticket: String,
    context: Context,
): UndoableCommitReceipt = deletedDoseReceipt(id, day, ticket, System.currentTimeMillis()) { action ->
    BiohackStoreProvider.changeJournal(context, action)
}

internal fun deletedDoseReceipt(
    id: String,
    day: String,
    ticket: String,
    at: Long,
    withStore: suspend ((BiohackStore) -> IntakeUndoResult) -> IntakeUndoResult,
): UndoableCommitReceipt {
    val receipt = UndoableCommitReceipt(
        ticket, day, at, summaryLabel = "Deleted dose",
        insertedDoseIds = emptyList(), insertedFoodIds = emptyList(),
    )
    receipt.boundRollback = { now, enforce ->
        if (enforce && !receipt.isUndoWindowOpen(now)) IntakeUndoResult.WindowExpired
        else withStore { store ->
            val pending = JSONObject()
                .put("kind", IntakeRecoveryKind.RestoreDose.wire)
                .put("day", day)
                .put("at", at)
                .put("dose", id)
            store.saveRecovery(ticket, pending.toString())
            if (store.restoreDeletedDose(id, ticket) || (store.getDoseById(id) != null && !store.doseRetired(id))) {
                store.deleteRecovery(ticket)
                IntakeUndoResult.Undone(0, 0, 0)
            } else IntakeUndoResult.Failed("The deleted dose could not be restored.")
        }
    }
    return receipt
}
