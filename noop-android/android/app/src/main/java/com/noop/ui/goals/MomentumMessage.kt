package com.noop.ui.goals

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.res.stringResource
import com.noop.R
import com.noop.core.CoreMomentum
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val MOMENTUM_MESSAGE_TAG = "momentum_message"

/** The one colour a message's tone (`MomentumTone`) may carry; neutral stays ink. */
internal fun momentumToneColor(tone: String, tokens: GooseTokens): Color = when (tone) {
    "positive" -> tokens.signalRecoveryHigh
    "caution" -> tokens.signalWarning
    "critical" -> tokens.signalRecoveryLow
    else -> tokens.contentPrimary
}

/**
 * One proactive message from `CoreMomentum.feed`: headline, detail, the optional progress track with its label and
 * delta, the action door (its `destination` handed to [onAction]) and Not today ([onSnooze]). Pure OLED: void ground,
 * no surface or border, hairline below.
 */
@Composable
fun MomentumMessage(
    message: CoreMomentum.Message,
    onAction: (destination: String?) -> Unit,
    onSnooze: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val tone = momentumToneColor(message.tone, tokens)
    Column(modifier.fillMaxWidth().testTag(MOMENTUM_MESSAGE_TAG)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12)) {
            Text(message.headline, style = GooseType.CardTitle.copy(color = tokens.contentPrimary))
            if (message.detail.isNotBlank()) {
                Text(message.detail, style = GooseType.Body.copy(color = tokens.contentSecondary))
            }
            message.actionLine?.let { Text(it, style = GooseType.Caption) }
            val progress = message.progress
            if (progress != null) {
                GooseProportionTrack(
                    modifier = Modifier.padding(top = GooseSpacing.S8),
                    shares = listOf(GooseProportionShare(progress.toFloat().coerceIn(0f, 1f), tone)),
                )
            }
            // The label and chip belong to the track; the delta stands on its own.
            val figures = listOfNotNull(message.progressLabel.takeIf { progress != null }, message.progressChip.takeIf { progress != null }, message.deltaText)
            if (figures.isNotEmpty()) Text(figures.joinToString(" · "), style = GooseType.TabularSmall.copy(color = tokens.contentSecondary))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val title = message.actionTitle
                if (title != null && message.destination != "none") GooseTextDoor(text = title, onClick = { onAction(message.destination) })
                Spacer(Modifier.weight(1f))
                GooseTextDoor(text = stringResource(R.string.momentum_not_today), onClick = onSnooze)
            }
        }
        GooseHairlineDivider()
    }
}

/**
 * The only kinds the slot shows: goal, milestone, streak, plan and strap-battery facts. Everything else (bedtime and
 * debt, the recovery read, vitals restatements, coach directives, unknown kinds) belongs elsewhere on Today (A-R4-01).
 */
internal val MOMENTUM_ALLOWED_KINDS = setOf(
    "goalCheckIn",
    "weeklyTrainingGoal",
    "stepGoal",
    "milestone",
    "weightMilestone",
    "streak",
    "planDeviation",
    "strapBattery",
)

/** The first message the slot may show; kinds outside [MOMENTUM_ALLOWED_KINDS] are skipped and never noted as shown. */
internal fun leadingMomentum(feed: List<CoreMomentum.Message>?): CoreMomentum.Message? =
    feed?.firstOrNull { it.kind in MOMENTUM_ALLOWED_KINDS }

/** Where [MomentumSlot] reads its message and records Not today; the core by default, a fake in a test. */
interface MomentumSource {
    /** The leading message, already noted as shown; null when the feed is empty or the core is unavailable. */
    suspend fun leading(live: CoreMomentum.Live): CoreMomentum.Message?
    suspend fun snooze(kind: String)
}

/** `CoreMomentum.feed / noteShown / snooze`, each on IO. */
class CoreMomentumSource(private val context: Context) : MomentumSource {
    override suspend fun leading(live: CoreMomentum.Live) = withContext(Dispatchers.IO) {
        // No logical day means no core: answer nothing before touching the store.
        CoreMomentum.logicalDay() ?: return@withContext null
        leadingMomentum(CoreMomentum.feed(context, dismissedTrainingWorkouts(context), live))
            ?.also { CoreMomentum.noteShown(context, it.kind) }
    }

    override suspend fun snooze(kind: String) {
        withContext(Dispatchers.IO) { CoreMomentum.snooze(context, kind) }
    }
}

/**
 * The Today mount for [MomentumMessage]: shows the leading message from [source] and snoozes its kind for the logical
 * day on Not today. Renders nothing while the feed is empty or the core is unavailable. A snoozed kind stays hidden
 * even if a [live] change re-reads the feed before the snooze is stored.
 */
@Composable
fun MomentumSlot(
    onAction: (destination: String?) -> Unit,
    modifier: Modifier = Modifier,
    live: CoreMomentum.Live = CoreMomentum.Live(),
    source: MomentumSource = LocalContext.current.applicationContext.let { remember(it) { CoreMomentumSource(it) } },
) {
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<CoreMomentum.Message?>(null) }
    val snoozed = remember { mutableStateListOf<String>() }
    LaunchedEffect(live, source) { message = source.leading(live)?.takeUnless { it.kind in snoozed } }
    message?.takeUnless { it.kind in snoozed }?.let { m ->
        MomentumMessage(
            message = m,
            onAction = onAction,
            onSnooze = {
                // Recorded before the message goes, so a feed re-read during the store's IO cannot bring it back.
                snoozed += m.kind
                message = null
                scope.launch { source.snooze(m.kind) }
            },
            modifier = modifier,
        )
    }
}
