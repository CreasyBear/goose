package com.noop.ui.device

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.noop.biohack.JournalOutcome
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.stepDidNotWork
import com.noop.core.CoreBiohack
import com.noop.core.CoreBiohack.RestoreHoldWire.Way
import com.noop.core.RestoreWayOut
import com.noop.core.runCatchingCancellable
import com.noop.data.export.exportFailed
import com.noop.ui.designsystem.GooseSpacing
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The card that stands in place of the app after a restore that stopped half way ([RestoreHoldPage]). */
internal const val GOOSE_RESTORE_CARD_TAG = "goose_restore_card"

/**
 * Stands in place of the app after a restore that stopped half way and that the start could not put right. Built as
 * [JournalHoldPage] is: what it says and offers comes from the core, in the core's order. The first choice is the card's button,
 * the others are rows under it. Every way but saving ends in a restart, because only a start may open or replace the stores. What is
 * said here is about the save, or that a way did not work. It stands on the row that was tapped, or under the card for the card's button.
 *
 * [scope] outlives the page, so what was begun goes on when the phone is turned.
 */
@Composable
internal fun RestoreHoldPage(hold: CoreBiohack.RestoreHoldWire, scope: CoroutineScope, onRestart: () -> Unit) {
    val app = LocalContext.current.applicationContext
    var asks by remember(hold) { mutableStateOf(false) }
    var said by remember(hold) { mutableStateOf<Pair<Way, JournalOutcome.Said>?>(null) }
    var working by remember(hold) { mutableStateOf(false) }

    /** [step] says what came of it, or null when the app starts again. One that throws leaves the record of the restore, so a start is still a way on. */
    fun take(way: Way, step: suspend () -> JournalOutcome.Said?) {
        if (working || hold.choices.none { it.way == way }) return
        working = true
        said = null
        scope.launch {
            try {
                val outcome = runCatchingCancellable { step() }
                    .getOrElse { JournalOutcome.Said(GooseFormatter.stepDidNotWork, isProblem = true) }
                if (outcome == null) onRestart() else {
                    said = way to outcome
                    asks = false
                }
            } finally {
                working = false
            }
        }
    }

    val saveTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { made ->
        if (made != null && !com.noop.sample.inSample()) take(Way.saveFiles) {
            val failure = RestoreWayOut.saveFiles(app, made)
            JournalOutcome.Said(if (failure == null) hold.saved else exportFailed(hold.notSaved, failure), isProblem = failure != null)
        }
    }

    fun choose(way: Way) {
        if (working || (way == Way.saveFiles && com.noop.sample.inSample())) return
        when (way) {
            Way.tryAgain -> onRestart()
            Way.goBack -> take(way) { RestoreWayOut.goBack(app); null }
            Way.openAsItIs -> asks = true
            Way.saveFiles -> try {
                saveTo.launch(hold.archiveName)
            } catch (_: ActivityNotFoundException) {
                said = way to JournalOutcome.Said(hold.notSaved, isProblem = true) // a phone without the system's file screen
            }
        }
    }

    fun button(label: String, kind: GooseButtonKind, run: () -> Unit) = GooseSheetButton(GooseAction(label, run = run), kind)

    val rows = if (asks) emptyList() else hold.choices.drop(1).filterNot { it.way == Way.saveFiles && com.noop.sample.inSample() }
    val line = said
    val underCard = line?.takeIf { (way, _) -> !asks && rows.none { it.way == way } }?.second
    GooseSettingsPage(
        header = GooseHeader(title = hold.page),
        modifier = Modifier.testTag(GOOSE_RESTORE_CARD_TAG),
        card = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                if (asks) {
                    val question = hold.beforeOpening
                    GooseCard(
                        title = question.title, lines = listOf(question.message), working = working,
                        buttons = listOf(
                            button(question.cancel, GooseButtonKind.Secondary) { asks = false },
                            button(question.confirm, GooseButtonKind.Main) { take(Way.openAsItIs) { RestoreWayOut.openAsItIs(app); null } },
                        ),
                    )
                } else {
                    GooseCard(
                        title = hold.title, lines = listOf(hold.message), working = working,
                        buttons = hold.choices.take(1).map { button(it.label, GooseButtonKind.Main) { choose(it.way) } },
                    )
                }
                if (underCard != null) GooseProblemLine(underCard.text)
            }
        },
        sections = if (rows.isEmpty()) emptyList() else listOf(
            GooseSettingsSection {
                rows.forEach { choice ->
                    val answer = line?.takeIf { (way, _) -> way == choice.way }?.second
                    GooseListRow(
                        title = choice.label, kind = GooseRowKind.Link(), enabled = !working,
                        note = answer?.takeIf { !it.isProblem }?.text, problem = answer?.takeIf { it.isProblem }?.text,
                        open = { choose(choice.way) },
                    )
                }
            },
        ),
    )
}
