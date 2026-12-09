package com.noop.ui.device

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.noop.ai.ChatMsg
import com.noop.core.CoreCoach
import com.noop.core.CoreCoachDrafts
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import com.noop.ui.CoachViewModel
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSearchField
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CoachConversationModals(
    coachVm: CoachViewModel,
    historyOpen: Boolean,
    onDismissHistory: () -> Unit,
    memoryOpen: Boolean,
    onDismissMemory: () -> Unit,
    draftPreviewOpen: Boolean,
    drafts: CoreCoachDrafts.Drafts?,
    onDraftsUpdated: (CoreCoachDrafts.Drafts?) -> Unit,
    onDismissDraftPreview: () -> Unit,
    editingReceipt: ChatMsg.Saved?,
    onDismissEditingReceipt: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    if (historyOpen) {
        CoachHistoryModal(
            onDismiss = onDismissHistory,
            onPicked = { onDismissHistory(); coachVm.showCoreConversation() },
        )
    }

    if (memoryOpen) CoachMemoryModal(onDismiss = onDismissMemory)

    if (draftPreviewOpen && drafts != null) {
        CoachDraftPreviewModal(
            drafts = drafts,
            onDismiss = onDismissDraftPreview,
            onAct = { op, id ->
                scope.launch {
                    val updated = withContext(Dispatchers.IO) {
                        runCatchingCancellable { CoreRead.open(context); CoreCoachDrafts.drafts(context, op = op, id = id) }.getOrNull()
                    }
                    onDraftsUpdated(updated)
                }
            },
            onRefreshDrafts = {
                scope.launch {
                    val updated = withContext(Dispatchers.IO) {
                        runCatchingCancellable { CoreRead.open(context); CoreCoachDrafts.drafts(context) }.getOrNull()
                    }
                    onDraftsUpdated(updated)
                }
            },
        )
    }

    editingReceipt?.let { saved ->
        var editedText by remember(saved.id) { mutableStateOf(saved.text) }
        GooseConfirmDialog(
            onDismissRequest = onDismissEditingReceipt,
            title = { Text("Edit Coach memory", style = GooseType.RowTitle) },
            text = { GooseTextField(value = editedText, onValueChange = { editedText = it }) },
            confirmButton = {
                GooseTextDoor(
                    text = "Save",
                    onClick = {
                        val trimmed = editedText.trim()
                        if (trimmed.isNotEmpty()) coachVm.receipt("update", saved.id, trimmed)
                        onDismissEditingReceipt()
                    },
                )
            },
            dismissButton = { GooseTextDoor(text = "Cancel", onClick = onDismissEditingReceipt) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CoachHistoryModal(onDismiss: () -> Unit, onPicked: () -> Unit) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var conversations by remember { mutableStateOf<List<CoreCoach.Conversation>>(emptyList()) }
    var search by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        conversations = withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreRead.open(context); CoreCoach.conversations().orEmpty() }.getOrDefault(emptyList())
        }
    }

    val filtered = remember(conversations, search) {
        val query = search.trim()
        if (query.isEmpty()) conversations
        else conversations.filter { it.searchText.contains(query, ignoreCase = true) || it.title.contains(query, ignoreCase = true) }
    }

    GooseModalSheet(onDismissRequest = onDismiss, sheetState = sheetState, title = "Conversations") {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            GooseTextDoor(
                text = "+ New thread",
                onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatchingCancellable { CoreRead.open(context); CoreCoach.newConversation() } }
                        onPicked()
                    }
                },
            )
            GooseSearchField(query = search, onQueryChange = { search = it }, placeholder = "Search threads", onClear = { search = "" })
            if (filtered.isEmpty()) {
                Text("No saved conversations", style = GooseType.Caption.copy(color = tokens.contentTertiary), modifier = Modifier.padding(vertical = GooseSpacing.S12))
            } else {
                filtered.forEachIndexed { idx, conv ->
                    if (idx > 0) GooseHairlineDivider()
                    val previewText = remember(conv.preview, conv.updatedAt) {
                        conv.preview.ifBlank { DateUtils.getRelativeTimeSpanString(conv.updatedAt).toString() }
                    }
                    GooseRecordRow(
                        title = conv.title.ifBlank { "Conversation" },
                        subtitle = previewText,
                        showChevron = false,
                        trailingContent = {
                            IconButton(onClick = {
                                scope.launch {
                                    conversations = withContext(Dispatchers.IO) {
                                        runCatchingCancellable { CoreRead.open(context); CoreCoach.conversationOp("delete", conv.id).orEmpty() }.getOrDefault(conversations)
                                    }
                                }
                            }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete conversation", tint = tokens.contentTertiary)
                            }
                        },
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { runCatchingCancellable { CoreRead.open(context); CoreCoach.conversationOp("switch", conv.id) } }
                                onPicked()
                            }
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CoachMemoryModal(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var memory by remember { mutableStateOf<CoreCoach.Memory?>(null) }
    var newFactText by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        memory = withContext(Dispatchers.IO) { runCatchingCancellable { CoreRead.open(context); CoreCoach.memory() }.getOrNull() }
    }

    GooseModalSheet(onDismissRequest = onDismiss, sheetState = sheetState, title = "Coach memory") {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseTextField(value = newFactText, onValueChange = { newFactText = it }, placeholder = "Add a memory note…", modifier = Modifier.weight(1f))
                GoosePrimaryButton(
                    text = "Add",
                    enabled = newFactText.isNotBlank(),
                    onClick = {
                        val text = newFactText.trim()
                        newFactText = ""
                        scope.launch {
                            memory = withContext(Dispatchers.IO) {
                                runCatchingCancellable { CoreRead.open(context); CoreCoach.memory("add", text = text) }.getOrNull() ?: memory
                            }
                        }
                    },
                )
            }
            val facts = memory?.facts.orEmpty()
            if (facts.isEmpty()) {
                Text("No saved Coach memories", style = GooseType.Caption.copy(color = tokens.contentTertiary), modifier = Modifier.padding(vertical = GooseSpacing.S12))
            } else {
                facts.forEachIndexed { idx, fact ->
                    if (idx > 0) GooseHairlineDivider()
                    GooseRecordRow(
                        title = fact.text,
                        subtitle = fact.categoryLabel.takeIf { it.isNotBlank() },
                        subtitleMaxLines = 2,
                        showChevron = false,
                        trailingContent = {
                            IconButton(onClick = {
                                scope.launch {
                                    memory = withContext(Dispatchers.IO) {
                                        runCatchingCancellable { CoreRead.open(context); CoreCoach.memory("remove", id = fact.id) }.getOrNull() ?: memory
                                    }
                                }
                            }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Forget memory", tint = tokens.signalWarning)
                            }
                        },
                    )
                }
            }
        }
    }
}
