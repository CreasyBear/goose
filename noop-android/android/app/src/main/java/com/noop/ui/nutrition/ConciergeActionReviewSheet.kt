package com.noop.ui.nutrition

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.biohack.JournalProposal
import com.noop.concierge.ConciergeActionCard
import com.noop.concierge.ConciergeCommand
import com.noop.concierge.ConciergeNavTarget
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import kotlin.math.roundToInt

@Composable
internal fun CheckInActionEditor(
    card: ConciergeActionCard.CheckInCard,
    submitting: Boolean = false,
    onConfirm: (ConciergeActionCard.CheckInCard) -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val editableProposals = remember(card.cardId, card.draft.journalProposals) {
        mutableStateListOf<JournalProposal>().apply { addAll(card.draft.journalProposals) }
    }
    var saveNote by remember(card.cardId) { mutableStateOf(card.saveDailyNote) }

    GooseSection(title = "Daily check-in", trailingDoor = card.provenance.badge, modifier = modifier) {
        card.groundedSynthesisLines.take(2).forEach { line ->
            Text(line, style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
        editableProposals.forEachIndexed { idx, proposal ->
            GooseRecordRow(
                title = proposal.displayName,
                trailingText = if (proposal.answeredYes) "Yes" else "No",
                leadingDotColor = if (proposal.answeredYes) tokens.signalLabActive else tokens.contentTertiary,
                onClick = { editableProposals[idx] = proposal.copy(answeredYes = !proposal.answeredYes) },
                showChevron = false,
            )
        }
        val metaItems = buildList {
            card.moodScore?.let { add("Mood ${formatCompactPlateGrams(it)} / 5") }
            if (card.draft.caffeineDoses.isNotEmpty()) {
                add("Caffeine ${card.draft.caffeineDoses.sumOf { it.totalMg }.roundToInt()}mg")
            }
            card.draft.mealTiming?.let { add("Last meal logged") }
        }
        if (metaItems.isNotEmpty()) {
            Text(metaItems.joinToString(" · "), style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
        GooseSwitchRow(title = "Save verbatim Daily Note", subtitle = null, checked = saveNote, onCheckedChange = { saveNote = it })
        Spacer(Modifier.height(GooseSpacing.S8))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseGhostButton(text = "Discard", enabled = !submitting, onClick = onDiscard, modifier = Modifier.weight(0.36f))
            GoosePrimaryButton(
                text = if (submitting) "Saving..." else "Confirm check-in",
                icon = Icons.Rounded.Check,
                enabled = !submitting && (editableProposals.isNotEmpty() || card.moodScore != null || saveNote),
                onClick = {
                    onConfirm(
                        card.copy(
                            confirmed = true,
                            draft = card.draft.copy(journalProposals = editableProposals.toList()),
                            saveDailyNote = saveNote,
                        ),
                    )
                },
                modifier = Modifier.weight(0.64f),
            )
        }
    }
}

@Composable
internal fun CommandActionEditor(
    card: ConciergeActionCard.CommandCard,
    submitting: Boolean = false,
    onConfirm: (ConciergeActionCard.CommandCard) -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val ctaLabel = when (val c = card.command) {
        is ConciergeCommand.SetPhoneAlarm -> if (c.enabled) "Arm phone alarm" else "Disable alarm"
        is ConciergeCommand.SetRestMode -> if (c.enabled) "Enable rest mode" else "Disable rest mode"
        is ConciergeCommand.SetTravelMode -> if (c.enabled) "Enable travel mode" else "Disable travel mode"
    }
    GooseSection(title = "Command", trailingDoor = card.provenance.badge, modifier = modifier) {
        Text(card.summaryTitle, style = GooseType.HeaderTitle.copy(color = tokens.contentPrimary))
        Text(card.impactSubtitle, style = GooseType.Body.copy(color = tokens.contentSecondary))
        Spacer(Modifier.height(GooseSpacing.S8))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseGhostButton(text = "Discard", enabled = !submitting, onClick = onDiscard, modifier = Modifier.weight(0.36f))
            GoosePrimaryButton(
                text = if (submitting) "Applying..." else ctaLabel,
                icon = Icons.Rounded.Check,
                enabled = !submitting,
                onClick = { onConfirm(card.copy(confirmed = true)) },
                modifier = Modifier.weight(0.64f),
            )
        }
    }
}

@Composable
internal fun BiometricAnswerSummary(
    card: ConciergeActionCard.BiometricAnswerCard,
    onNavigate: (ConciergeNavTarget) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    GooseSection(title = "Biometric summary", trailingDoor = card.provenance.badge, modifier = modifier) {
        Text(card.headline, style = GooseType.HeaderTitle.copy(color = tokens.contentPrimary))
        card.detailLines.forEach { line ->
            Text(line, style = GooseType.Body.copy(color = tokens.contentSecondary))
        }
        if (card.citedMetrics.isNotEmpty()) {
            GooseStatStrip(
                card.citedMetrics.take(4).map { chip ->
                    GooseStatCell(chip.label, chip.valueText, chip.deltaText)
                },
            )
        }
        card.deepLinks.forEach { link ->
            GooseRecordRow(title = link.label, onClick = { onNavigate(link.target) })
        }
        Spacer(Modifier.height(GooseSpacing.S8))
        GooseGhostButton(text = "Done", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
internal fun ConciergeActionReviewSheet(
    cards: List<ConciergeActionCard>,
    itemConfidencesByCardId: Map<String, Map<Int, Double>>,
    committingCardId: String?,
    statusMessage: String?,
    onConfirmCard: (ConciergeActionCard) -> Unit,
    onDiscardCard: (ConciergeActionCard) -> Unit,
    onNavigate: (ConciergeNavTarget) -> Unit,
    onFallbackAction: (ConciergeActionCard.MealCard, String) -> Unit,
    onClose: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    GoosePageShell(
        title = "Review actions",
        subtitle = "${cards.size} pending · explicit confirm",
        onBack = onClose,
        modifier = Modifier.statusBarsPadding().navigationBarsPadding().imePadding(),
    ) {
        if (!statusMessage.isNullOrBlank()) {
            item(key = "review_status", contentType = "status") {
                GooseStatusStrip(title = statusMessage, dotColor = tokens.signalLabActive)
            }
        }
        cards.forEach { card ->
            val busy = committingCardId == card.cardId
            item(key = "review_card_${card.cardId}", contentType = "action_card") {
                when (card) {
                    is ConciergeActionCard.MealCard -> PlateActionEditor(
                        card = card,
                        itemConfidences = itemConfidencesByCardId[card.cardId].orEmpty(),
                        submitting = busy,
                        onConfirm = onConfirmCard,
                        onDiscard = { onDiscardCard(card) },
                        onOpenFallback = { action -> onFallbackAction(card, action) },
                    )
                    is ConciergeActionCard.CheckInCard -> CheckInActionEditor(
                        card = card,
                        submitting = busy,
                        onConfirm = onConfirmCard,
                        onDiscard = { onDiscardCard(card) },
                    )
                    is ConciergeActionCard.CommandCard -> CommandActionEditor(
                        card = card,
                        submitting = busy,
                        onConfirm = onConfirmCard,
                        onDiscard = { onDiscardCard(card) },
                    )
                    is ConciergeActionCard.BiometricAnswerCard -> BiometricAnswerSummary(
                        card = card,
                        onNavigate = { target ->
                            onClose()
                            onNavigate(target)
                        },
                        onDismiss = { onDiscardCard(card) },
                    )
                }
            }
        }
    }
}
