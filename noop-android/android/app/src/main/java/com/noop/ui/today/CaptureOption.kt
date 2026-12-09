package com.noop.ui.today

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.noop.biohack.BiohackStore
import com.noop.core.runCatchingCancellable
import com.noop.core.CoreFood
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.biohack.IntakeRecoveryKind
import com.noop.ui.biohack.IntakeStagingPersistence
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt

internal object CaptureOption {
    suspend fun savePreset(primary: UndoableCommitReceipt, name: String, items: List<StagedIntakeItem.Dose>,
                           epoch: Long, store: BiohackStore, io: CoroutineDispatcher) {
        val draft = IntakeStagingPersistence.encode(IntakeStagingState.Staging(items, epoch))
        save(primary, JSONObject().put("draft", draft), name, store, io)
    }

    suspend fun saveRecipe(primary: UndoableCommitReceipt, name: String, store: BiohackStore, io: CoroutineDispatcher) {
        save(primary, JSONObject().put("food", JSONArray(primary.insertedFoodIds)), name, store, io)
    }

    private suspend fun save(primary: UndoableCommitReceipt, row: JSONObject, name: String, store: BiohackStore, io: CoroutineDispatcher) {
        row.put("kind", IntakeRecoveryKind.CaptureOption.wire).put("name", name).put("at", primary.committedAtEpochMs)
            .put("day", primary.dayKey).put("label", primary.summaryLabel).put("doses", JSONArray(primary.insertedDoseIds))
        val retry = receipt("option_${primary.receiptId}", row, store, io)
        if (retry.finish() is IntakeUndoResult.Failed) {
            primary.secondaryFailure = retry.recoveryMessage
            primary.pendingOption = retry
        }
    }

    fun receipt(id: String, row: JSONObject, store: BiohackStore, io: CoroutineDispatcher): UndoableCommitReceipt {
        val preset = row.has("draft")
        val message = if (preset) "Preset was not saved." else "Recipe was not saved."
        val retry = UndoableCommitReceipt(id, row.getString("day"), row.getLong("at"),
            summaryLabel = row.getString("label"), insertedDoseIds = row.getJSONArray("doses").let { a -> (0 until a.length()).map(a::getString) },
            insertedFoodIds = row.optJSONArray("food")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty())
        retry.recoveryMessage = message
        retry.boundFinish = {
            withContext(io) {
                runCatchingCancellable {
                    store.saveRecovery(id, row.toString())
                    if (preset) {
                        val draft = IntakeStagingPersistence.decode(row.getString("draft")) as IntakeStagingState.Staging
                        val items = draft.items.filterIsInstance<StagedIntakeItem.Dose>()
                        check(items.isNotEmpty() && items.size == PkStackBundleResolver.saveCustomStackFromStagedDoses(
                            row.getString("name"), items, store, draft.takenAtEpochSec))
                    } else {
                        val ids = row.getJSONArray("food").let { a -> (0 until a.length()).map(a::getString) }
                        checkNotNull(CoreFood.makeRecipe(row.getString("name"), ids, 1.0, id))
                    }
                    store.deleteRecovery(id)
                    IntakeUndoResult.Recovered(retry.insertedDoseIds.firstOrNull() ?: id)
                }.getOrElse { IntakeUndoResult.Failed(message) }
            }
        }
        return retry
    }
}

@Composable
internal fun CaptureOptionPrompt(primary: UndoableCommitReceipt?, onFinish: (UndoableCommitReceipt) -> Unit) {
    val retry = primary?.pendingOption ?: return
    val scope = rememberCoroutineScope()
    var busy by remember(retry.receiptId) { mutableStateOf(false) }
    val tokens = GooseTheme.tokens
    val finish = { onFinish(primary) }
    GooseConfirmDialog(
        onDismissRequest = { if (!busy) finish() },
        title = { Text(primary.summaryLabel, style = GooseType.CardTitle, color = tokens.contentPrimary) },
        text = { Text(retry.recoveryMessage.orEmpty(), style = GooseType.Body, color = tokens.contentSecondary) },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try {
                        if (retry.finish() is IntakeUndoResult.Recovered) {
                            primary.secondaryFailure = null
                            primary.pendingOption = null
                            finish()
                        }
                    } finally {
                        busy = false
                    }
                }
            }) { Text(if (busy) "Saving…" else "Retry") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = finish) { Text("Later") } },
    )
}
