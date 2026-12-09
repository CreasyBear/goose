package com.noop.ui.device

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseBrandEmblem

/**
 * Exit path chosen on [GooseWelcomeScreen] so `TermsGateScreen` -> `OnboardingScreen` completes in
 * `<= 3` total taps (`2` taps without strap, `3` taps with strap + OS BLE permission) without
 * touching `MainActivity.kt`.
 */
enum class GooseWelcomeExitMode {
    ENTER_ONLY,
    CONNECT_AND_ENTER,
}

/** Single-use in-memory handoff between `TermsGateScreen` and `OnboardingScreen`. */
object GooseWelcomeHandoff {
    @Volatile
    private var pending: GooseWelcomeExitMode? = null

    fun set(mode: GooseWelcomeExitMode) {
        synchronized(this) { pending = mode }
    }

    fun consume(): GooseWelcomeExitMode? = synchronized(this) {
        val current = pending
        pending = null
        current
    }

    internal fun clear() {
        synchronized(this) { pending = null }
    }
}

/**
 * Zero-config cold-start welcome and consent screen (`<= 3` taps to live Today).
 * Units, clock, sleep need, and heart-rate zones configure themselves from the phone and strap.
 */
@Composable
fun GooseWelcomeScreen(
    requireTermsConsent: Boolean,
    returningUser: Boolean = false,
    onEnterWithoutStrap: () -> Unit,
    onConnectAndEnter: () -> Unit,
) {
    GooseTheme {
        val tokens = GooseTheme.tokens
        var agreed by rememberSaveable { mutableStateOf(!requireTermsConsent) }
        var showFullTerms by rememberSaveable { mutableStateOf(false) }
        val canProceed = !requireTermsConsent || agreed

        GoosePageShell(
            showHeader = false,
            modifier = Modifier.statusBarsPadding(),
        ) {
            item(key = "welcome_intro") {
                Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S16)) {
                    GooseBrandEmblem()
                    Spacer(Modifier.height(GooseSpacing.S16))
                    Text("GOOSE · OFFLINE COMPANION", style = GooseType.Overline.copy(color = tokens.contentSecondary))
                    Spacer(Modifier.height(GooseSpacing.S8))
                    Text(
                        text = if (returningUser) "Updated Terms of Use" else "Your strap, on your device.",
                        style = GooseType.Headline.copy(color = tokens.contentPrimary),
                    )
                    Spacer(Modifier.height(GooseSpacing.S8))
                    Text(
                        text = if (returningUser) {
                            "Please review and acknowledge the updated terms before continuing."
                        } else {
                            "Units, clock, sleep need, and heart-rate zones configure themselves automatically from your phone and strap."
                        },
                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                    )
                }
                GooseHairlineDivider()
            }

            item(key = "welcome_commitments") {
                GooseSection(title = "Before you start") {
                    GooseRecordRow(
                        title = "Independent & open-source",
                        subtitle = "Not affiliated with or endorsed by WHOOP. Provided as-is for your own strap.",
                        subtitleMaxLines = 2,
                        showChevron = false,
                    )
                    GooseHairlineDivider()
                    GooseRecordRow(
                        title = "Not medical advice",
                        subtitle = "General wellness and fitness telemetry only — never for diagnosis or treatment.",
                        subtitleMaxLines = 2,
                        showChevron = false,
                    )
                    GooseHairlineDivider()
                    GooseRecordRow(
                        title = "100% offline & local",
                        subtitle = "Zero accounts, zero cloud sync, zero background telemetry. Every online tool is off by default.",
                        subtitleMaxLines = 2,
                        showChevron = false,
                    )
                    GooseHairlineDivider()
                    GooseRecordRow(
                        title = if (showFullTerms) "Hide full terms summary" else "Read full terms summary",
                        expanded = showFullTerms,
                        onClick = { showFullTerms = !showFullTerms },
                    )
                    if (showFullTerms) {
                        Terms.points.forEach { (headRes, bodyRes) ->
                            Spacer(Modifier.height(GooseSpacing.S8))
                            Text(stringResource(headRes), style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
                            Text(stringResource(bodyRes), style = GooseType.Caption.copy(color = tokens.contentSecondary))
                        }
                    }
                }
            }

            item(key = "welcome_actions") {
                GooseSection(title = if (requireTermsConsent) "Acknowledgement" else "Get started", showBottomRule = false) {
                    if (requireTermsConsent) {
                        GooseSwitchRow(
                            title = "Acknowledge terms",
                            subtitle = "I understand Goose is an independent, non-medical, as-is tool for my own strap.",
                            checked = agreed,
                            onCheckedChange = { agreed = it },
                        )
                        Spacer(Modifier.height(GooseSpacing.S12))
                    }
                    if (returningUser) {
                        GoosePrimaryButton(
                            text = "Accept & Continue",
                            enabled = canProceed,
                            onClick = onEnterWithoutStrap,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        GoosePrimaryButton(
                            text = "Connect Strap & Enter",
                            enabled = canProceed,
                            onClick = onConnectAndEnter,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(GooseSpacing.S8))
                        GooseGhostButton(
                            text = "Enter Without Strap",
                            enabled = canProceed,
                            onClick = onEnterWithoutStrap,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
