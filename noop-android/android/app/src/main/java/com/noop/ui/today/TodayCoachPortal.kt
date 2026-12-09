package com.noop.ui.today

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ai.AiKeyStore
import com.noop.core.CoreCoach
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.ui.BottomBarStyleStore
import com.noop.ui.CoachBriefSettings
import com.noop.ui.CoachTodayPrefs
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Opt-in Today Coach door. Renders `0 dp` and makes zero JNI or network calls when Private Coach is OFF.
 */
@Composable
fun TodayCoachBrief(
    onOpenCoach: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    @Suppress("UNUSED_VARIABLE")
    val todayPrefsRev = CoachTodayPrefs.version
    @Suppress("UNUSED_VARIABLE")
    val barCoachEnabled = BottomBarStyleStore.coachEnabled

    if (!isTodayCoachStripVisible(
            coachEnabled = NoopPrefs.coachEnabled(context),
            uiShown = CoachTodayPrefs.shown(context),
            bannerEnabled = CoachTodayPrefs.banner(context),
        )
    ) {
        return
    }

    val tokens = GooseTheme.tokens
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var displayState by remember { mutableStateOf<TodayCoachBriefDisplay?>(null) }

    LaunchedEffect(coreRevision) {
        displayState = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.open(context)
                val latestNote = CoreCoach.notes(days = 1).firstOrNull()
                val todayCard = CoreCoach.todayCard()
                val unseen = CoreCoach.unseen()
                val storedBrief = CoachBriefSettings.from(context).storedBrief
                resolveTodayCoachStripDisplay(latestNote, storedBrief, todayCard, unseen)
            }.getOrNull()
        }
    }

    val display = displayState ?: return
    Column(modifier = modifier) {
        Spacer(Modifier.height(GooseSpacing.S12))
        GooseRecordRow(
            leadingDotColor = if (display.unseen) tokens.contentPrimary else null,
            title = display.headline,
            subtitle = display.overline,
            subtitleMaxLines = 2,
            trailingText = "Coach",
            trailingColor = tokens.contentSecondary,
            onClick = onOpenCoach,
        )
        GooseHairlineDivider()
    }
}

/**
 * Off-main gate for contextual `"Ask Coach"` doors. Immediately returns `false` when `NoopPrefs.coachEnabled` is `false`.
 */
@Composable
internal fun rememberAskCoachAllowed(): Boolean {
    val context = LocalContext.current
    @Suppress("UNUSED_VARIABLE")
    val barCoachEnabled = BottomBarStyleStore.coachEnabled
    val enabled = NoopPrefs.coachEnabled(context)
    if (!enabled) return false

    var allowed by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) {
        allowed = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val consentGranted = AiKeyStore.readConsent(context)
                val provider = AiKeyStore.readProvider(context)
                val configured = isCoachConfigured(
                    provider = provider,
                    hasKey = hasProviderKey(context, provider),
                    customConnected = AiKeyStore.readCustomConnected(context),
                )
                if (!consentGranted || !configured) {
                    false
                } else {
                    CoreRead.open(context)
                    canOfferContextualAskCoach(
                        coachEnabled = true,
                        consentGranted = true,
                        configured = true,
                        cardAllowed = CoreCoach.cardAllowed(),
                    )
                }
            }.getOrDefault(false)
        }
    }
    return allowed
}

@Composable
internal fun GooseAskCoachDoor(
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    GooseRecordRow(
        title = title,
        subtitle = subtitle,
        trailingText = "Coach",
        trailingColor = tokens.contentSecondary,
        onClick = onClick,
        modifier = modifier,
    )
}
