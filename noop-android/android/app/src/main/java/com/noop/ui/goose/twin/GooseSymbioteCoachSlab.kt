package com.noop.ui.goose.twin

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.ConfounderType
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.twin.TwinQuip
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinTrialContext
import com.noop.ui.CoachHandoff
import com.noop.ui.goose.GooseQuietSlab
import com.noop.ui.goose.GooseShapes
import com.noop.ui.goose.GooseTheme
import com.noop.ui.goose.GooseType
import com.noop.ui.goose.rememberAskCoachAllowed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Pure `CoachHandoff` card payload builder for [GooseSymbioteCoachSlab].
 * Grounded strictly in local telemetry with zero network calls.
 */
internal fun buildSymbioteCoachHandoffCard(
    dayKey: String,
    plan: TwinRenderPlan,
    quip: TwinQuip,
    activeTrial: TwinTrialContext?,
): Pair<String, String> {
    val title = if (activeTrial != null && plan.hasConfounderStack) {
        "Trial ${activeTrial.trialId} · Confounder Check"
    } else {
        "Digital Twin · $dayKey"
    }
    val summary = buildList {
        add(quip.text)
        activeTrial?.let { add("${it.trialId} (${it.compoundName}) Day ${it.activeDayNumber}") }
        plan.detectedConfounderToFlag?.let { add("Detected confounder: ${it.label}") }
    }.joinToString(" · ")
    return title to summary
}

/**
 * Pure store write helper persisting a 1-tap [ConfounderType] flag to [BiohackStore] (`MetabolicDayLog`).
 * Must be invoked off-Main on `Dispatchers.IO`.
 */
internal fun persistTrialConfounderFlag(
    store: BiohackStore,
    dayKey: String,
    confounder: ConfounderType,
): Boolean = try {
    val existing = store.metabolicLog(dayKey) ?: MetabolicDayLog(date = dayKey)
    if (confounder !in existing.confounders) {
        store.saveMetabolicLog(existing.copy(confounders = existing.confounders + confounder))
    }
    true
} catch (_: Throwable) {
    false
}

/**
 * Inline Editorial Dawn Coach slab expanded beneath `TodayHeroSection` when the ambient `[···]`
 * bubble is opened (hiding `GooseTodayCoachStrip` while open so zero duplicate Coach cards appear).
 */
@Composable
internal fun GooseSymbioteCoachSlab(
    dayKey: String,
    plan: TwinRenderPlan,
    quip: TwinQuip,
    activeTrial: TwinTrialContext?,
    coachBriefHeadline: String?,
    monoLeica1Bit: Boolean,
    onConfounderFlagged: (ConfounderType) -> Unit,
    onOpenCoach: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val askCoachAllowed = rememberAskCoachAllowed()
    var flaggedConfounder by remember(dayKey, activeTrial?.trialId) { mutableStateOf<ConfounderType?>(null) }
    var flagging by remember { mutableStateOf(false) }

    val pendingConfounder = plan.detectedConfounderToFlag
        ?.takeIf { activeTrial != null && it != flaggedConfounder }
    val overline = when {
        activeTrial != null && plan.hasConfounderStack ->
            "TRIAL ${activeTrial.trialId} · CONFOUNDER"
        !coachBriefHeadline.isNullOrBlank() ->
            "COACH SYMBIOTE · MORNING BRIEF"
        else ->
            "COACH SYMBIOTE · LOCAL CONTEXT"
    }
    val headline = coachBriefHeadline?.takeIf { it.isNotBlank() && !plan.hasConfounderStack } ?: quip.text

    GooseQuietSlab(modifier = modifier) {
        SymbioteCoachHeaderRow(
            plan = plan,
            monoLeica1Bit = monoLeica1Bit,
            overline = overline,
            headline = headline,
            onDismiss = onDismiss,
        )

        if (pendingConfounder != null || flaggedConfounder != null || askCoachAllowed) {
            Spacer(Modifier.height(10.dp))
            SymbioteCoachActionRow(
                activeTrial = activeTrial,
                pendingConfounder = pendingConfounder,
                flaggedConfounder = flaggedConfounder,
                flagging = flagging,
                askCoachAllowed = askCoachAllowed,
                onFlagConfounder = { conf ->
                    if (!flagging) {
                        flagging = true
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                persistTrialConfounderFlag(
                                    store = BiohackStoreProvider.get(context),
                                    dayKey = dayKey,
                                    confounder = conf,
                                )
                            }
                            flagging = false
                            if (ok) {
                                flaggedConfounder = conf
                                onConfounderFlagged(conf)
                            }
                        }
                    }
                },
                onAskCoach = {
                    val (cardTitle, cardSummary) = buildSymbioteCoachHandoffCard(
                        dayKey = dayKey,
                        plan = plan,
                        quip = quip,
                        activeTrial = activeTrial,
                    )
                    CoachHandoff.pendingCard = cardTitle to cardSummary
                    onOpenCoach()
                },
            )
        }
    }
}

@Composable
private fun SymbioteCoachHeaderRow(
    plan: TwinRenderPlan,
    monoLeica1Bit: Boolean,
    overline: String,
    headline: String,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        GooseTwinAvatarBezel(
            plan = plan,
            monoLeica1Bit = monoLeica1Bit,
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = overline,
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "CLOSE",
                    style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                    modifier = Modifier
                        .clip(GooseShapes.Subtle)
                        .clickable(role = Role.Button, onClick = onDismiss)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = headline,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SymbioteCoachActionRow(
    activeTrial: TwinTrialContext?,
    pendingConfounder: ConfounderType?,
    flaggedConfounder: ConfounderType?,
    flagging: Boolean,
    askCoachAllowed: Boolean,
    onFlagConfounder: (ConfounderType) -> Unit,
    onAskCoach: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (pendingConfounder != null && activeTrial != null) {
            SymbioteActionChip(
                label = if (flagging) {
                    "FLAGGING…"
                } else {
                    "FLAG ${pendingConfounder.label.uppercase(Locale.US)} · ${activeTrial.trialId}"
                },
                accentBorder = true,
                enabled = !flagging,
                onClick = { onFlagConfounder(pendingConfounder) },
            )
        } else if (flaggedConfounder != null) {
            Text(
                text = "FLAGGED · ${flaggedConfounder.label.uppercase(Locale.US)}",
                style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
                maxLines = 1,
            )
        }
        Spacer(Modifier.weight(1f))
        if (askCoachAllowed) {
            SymbioteActionChip(
                label = "ASK COACH ›",
                accentBorder = false,
                enabled = true,
                onClick = onAskCoach,
            )
        }
    }
}

@Composable
private fun SymbioteActionChip(
    label: String,
    accentBorder: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val borderColor = if (accentBorder) tokens.signalWarning else tokens.borderDockActive
    val textColor = if (accentBorder) tokens.signalWarning else tokens.contentPrimary
    Box(
        modifier = Modifier
            .clip(GooseShapes.Pill)
            .background(tokens.surfaceInstrument)
            .border(width = 1.dp, color = borderColor, shape = GooseShapes.Pill)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(color = textColor),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
