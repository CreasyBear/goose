package com.noop.ui.twin

import com.noop.data.GooseStoreGateway

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.noop.biohack.BiohackStore
import com.noop.biohack.ConfounderType
import com.noop.biohack.JournalResult
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.journalNotWritten
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.twin.TwinQuip
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinTrialContext
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.coreVoidHairlineSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

internal fun persistTrialConfounderFlag(
    store: BiohackStore,
    dayKey: String,
    confounder: ConfounderType,
): Boolean {
    val existing = store.metabolicLog(dayKey) ?: MetabolicDayLog(date = dayKey)
    if (confounder !in existing.confounders) {
        store.saveMetabolicLog(existing.copy(confounders = existing.confounders + confounder))
    }
    return true
}

@Composable
internal fun GooseSymbioteCoach(
    dayKey: String,
    plan: TwinRenderPlan,
    quip: TwinQuip,
    activeTrial: TwinTrialContext?,
    coachBriefHeadline: String?,
    monoLeica1Bit: Boolean,
    onConfounderFlagged: (ConfounderType) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    var flaggedConfounder by remember(dayKey, activeTrial?.trialId) { mutableStateOf<ConfounderType?>(null) }
    var flagging by remember { mutableStateOf(false) }
    var notFlagged by remember(dayKey, activeTrial?.trialId) { mutableStateOf(false) }

    val pendingConfounder = plan.detectedConfounderToFlag
        ?.takeIf { activeTrial != null && it != flaggedConfounder }
    val overline = when {
        activeTrial != null && plan.hasConfounderStack ->
            "Trial ${activeTrial.trialId} · confounder"
        !coachBriefHeadline.isNullOrBlank() ->
            "Symbiote · morning brief"
        else ->
            "Symbiote · field notes"
    }
    val headline = coachBriefHeadline?.takeIf { it.isNotBlank() && !plan.hasConfounderStack } ?: quip.text

    Column(
        modifier = modifier
            .fillMaxWidth()
            .coreVoidHairlineSurface()
            .padding(GooseSpacing.S16),
    ) {
        SymbioteCoachTitle(
            plan = plan,
            monoLeica1Bit = monoLeica1Bit,
            overline = overline,
            headline = headline,
            onDismiss = {
                GoosePiezoSynth.play(context, GoosePiezoPatch.CRANK_CLICK, view)
                onDismiss()
            },
        )

        if (pendingConfounder != null || flaggedConfounder != null) {
            Spacer(Modifier.height(GooseSpacing.S12))
            SymbioteCoachActions(
                activeTrial = activeTrial,
                pendingConfounder = pendingConfounder,
                flaggedConfounder = flaggedConfounder,
                flagging = flagging,
                onFlagConfounder = { conf ->
                    if (!flagging) {
                        flagging = true
                        GoosePiezoSynth.play(context, GoosePiezoPatch.CRANK_CLICK, view)
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                GooseStoreGateway.withBiohackStore(context, "a flag on a trial") { store ->
                                    persistTrialConfounderFlag(
                                        store = store,
                                        dayKey = dayKey,
                                        confounder = conf,
                                    )
                                }
                            }
                            flagging = false
                            notFlagged = ok == JournalResult.Failed
                            if (ok.orNull() == true) {
                                flaggedConfounder = conf
                                onConfounderFlagged(conf)
                            }
                        }
                    }
                },
            )
            if (notFlagged) {
                CoreText("Not saved. ${GooseFormatter.journalNotWritten}", size = 12, color = GooseTheme.colors.contentPrimary)
            }
        }
    }
}

@Composable
private fun SymbioteCoachTitle(
    plan: TwinRenderPlan,
    monoLeica1Bit: Boolean,
    overline: String,
    headline: String,
    onDismiss: () -> Unit,
) {
    val colors = GooseTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        GooseTwinAvatarBezel(
            plan = plan,
            monoLeica1Bit = monoLeica1Bit,
        )
        Spacer(Modifier.width(GooseSpacing.S12))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoreText(
                    text = overline,
                    size = 11,
                    color = colors.coreMeta,
                    maxLines = 2,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(GooseSpacing.S8))
                GooseCoreActionPill(label = "Close", onClick = onDismiss)
            }
            Spacer(Modifier.height(GooseSpacing.S4))
            CoreText(
                text = headline,
                size = 17,
                color = colors.contentPrimary,
                maxLines = 3,
            )
        }
    }
}

@Composable
private fun SymbioteCoachActions(
    activeTrial: TwinTrialContext?,
    pendingConfounder: ConfounderType?,
    flaggedConfounder: ConfounderType?,
    flagging: Boolean,
    onFlagConfounder: (ConfounderType) -> Unit,
) {
    val colors = GooseTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (pendingConfounder != null && activeTrial != null) {
            GooseCoreActionPill(
                label = if (flagging) {
                    "Flagging…"
                } else {
                    "Flag ${pendingConfounder.label.lowercase(Locale.US)} · ${activeTrial.trialId}"
                },
                enabled = !flagging,
                onClick = { onFlagConfounder(pendingConfounder) },
            )
        } else if (flaggedConfounder != null) {
            CoreText(
                text = "Flagged · ${flaggedConfounder.label.lowercase(Locale.US)}",
                size = 12,
                color = colors.signalRecoveryHigh,
                maxLines = 1,
            )
        }
        Spacer(Modifier.weight(1f))
    }
}
