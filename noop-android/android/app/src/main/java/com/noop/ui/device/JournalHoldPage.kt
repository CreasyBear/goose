package com.noop.ui.device

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.JournalOutcome
import com.noop.biohack.JournalStep
import com.noop.core.CoreBiohack
import com.noop.core.CoreBiohack.JournalHoldWire.Way
import com.noop.data.GooseStoreGateway
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSettingsPage
import com.noop.ui.designsystem.components.GooseSettingsSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Stands in place of the app while the dose journal does not open: a settings page with one card. The twin of
 * `JournalHoldPage.swift`. What it says and offers comes from the core, in the core's order. The first choice is the card's button,
 * the others are rows under it. What came of a choice stands on its row, and under the card when it was the card's.
 *
 * The provider finishes an admitted restore and keeps its answer if rotation cancels [scope].
 */
@Composable
internal fun JournalHoldPage(hold: CoreBiohack.JournalHoldWire, scope: CoroutineScope) {
    val app = LocalContext.current.applicationContext
    var files by remember { mutableStateOf<CoreBiohack.JournalFilesToSave?>(null) }
    var offer by remember(hold) { mutableStateOf<JournalOutcome.Offer?>(null) }
    val restored by GooseStoreGateway.restoredJournalFlow().collectAsStateWithLifecycle()
    // What came of the last choice, and which one that was.
    var said by remember { mutableStateOf<Pair<Way, JournalOutcome.Said>?>(null) }
    var working by remember { mutableStateOf(false) }

    /** [step] is a part of the choice [way]. [ask] gets what there is to save, and may open the system's save sheet. */
    fun take(way: Way, step: JournalStep, on: CoroutineScope = scope, ask: (CoreBiohack.JournalFilesToSave) -> Unit = {}) {
        if (working) return
        if (step is JournalStep.Restore && offer !== step.checked) return
        if (step is JournalStep.Cancel && offer !== step.checked) return
        working = true
        said = null
        on.launch {
            try {
                val outcome = GooseStoreGateway.journalWayOut(app, step)
                offer = outcome as? JournalOutcome.Offer
                said = (outcome as? JournalOutcome.Said)?.let { way to it }
                (outcome as? JournalOutcome.ToSave)?.let { ask(it.files) }
            } finally {
                working = false
            }
        }
    }

    // So that the row says what will be saved before it is tapped. The tap asks again, so nothing hangs on this answer.
    LaunchedEffect(hold) {
        (GooseStoreGateway.journalWayOut(app, JournalStep.AskWhatToSave) as? JournalOutcome.ToSave)?.let { files = it.files }
    }

    val pickBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) take(Way.restoreBackup, JournalStep.Check(picked))
    }
    val saveTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { made ->
        if (made != null) take(Way.saveFile, JournalStep.Save(made))
    }
    // Only a page that is there can open the save sheet, so this question ends with the page.
    val page = rememberCoroutineScope()

    fun choose(way: Way) {
        if (working) return
        when (way) {
            Way.tryAgain -> take(way, JournalStep.Open)
            Way.restoreBackup -> try {
                pickBackup.launch(arrayOf("*/*"))
            } catch (_: ActivityNotFoundException) {
                // A phone without the system's file screen. Asking for nothing gets the core's words for it.
                take(way, JournalStep.Check(Uri.EMPTY))
            }
            Way.saveFile -> take(way, JournalStep.AskWhatToSave, on = page) { found ->
                files = found
                val isOpen = found.paths.isNotEmpty() && try {
                    saveTo.launch(found.archiveName)
                    true
                } catch (_: ActivityNotFoundException) {
                    false
                }
                if (!isOpen) said = way to JournalOutcome.Said(found.notSaved, isProblem = true)
            }
        }
    }

    fun button(label: String, kind: GooseButtonKind, run: () -> Unit) = GooseSheetButton(GooseAction(label, run = run), kind)

    val asked = offer
    val done = restored
    val rows = if (asked == null && done == null) hold.choices.drop(1) else emptyList()
    val line = said
    // The card's own choice has no row, and there are none while the card asks or says that a backup is restored.
    val underCard = line?.takeIf { (way, _) -> rows.none { it.way == way } }?.second
    GooseSettingsPage(
        header = GooseHeader(title = hold.page),
        modifier = Modifier.testTag(GOOSE_JOURNAL_CARD_TAG),
        card = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                when {
                    done != null -> GooseCard(
                        title = done.title, lines = listOf(done.message), working = working,
                        buttons = listOf(button(done.goOn, GooseButtonKind.Main) { take(Way.tryAgain, JournalStep.Open) }),
                    )
                    asked != null -> GooseCard(
                        title = asked.offer.title, lines = listOf(asked.offer.message), working = working,
                        buttons = listOf(
                            button(asked.offer.cancel, GooseButtonKind.Secondary) { take(Way.restoreBackup, JournalStep.Cancel(asked)) },
                            button(asked.offer.confirm, GooseButtonKind.Main) { take(Way.restoreBackup, JournalStep.Restore(asked)) },
                        ),
                    )
                    else -> GooseCard(
                        title = hold.title, lines = listOf(hold.message), working = working,
                        buttons = hold.choices.take(1).map {
                            button(it.label, if (it.way == Way.tryAgain) GooseButtonKind.Main else GooseButtonKind.Secondary) { choose(it.way) }
                        },
                    )
                }
                if (underCard != null) {
                    if (underCard.isProblem) GooseProblemLine(underCard.text) else GooseText(underCard.text, GooseType.Body)
                }
            }
        },
        sections = if (rows.isEmpty()) emptyList() else listOf(
            GooseSettingsSection {
                rows.forEach { choice ->
                    val answer = line?.takeIf { (way, _) -> way == choice.way }?.second
                    GooseListRow(
                        title = choice.label, kind = GooseRowKind.Link(), enabled = !working,
                        detail = files?.message?.takeIf { choice.way == Way.saveFile },
                        note = answer?.takeIf { !it.isProblem }?.text, problem = answer?.takeIf { it.isProblem }?.text,
                        open = { choose(choice.way) },
                    )
                }
            },
        ),
    )
}
