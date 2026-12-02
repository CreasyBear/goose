package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.noop.ui.Terms

/**
 * Exit path chosen on [GooseWelcomeScreen] so `TermsGateScreen` → `OnboardingScreen` completes in
 * `<= 3` total taps (`2` taps without strap, `3` taps with strap + OS BLE permission) without
 * touching `MainActivity.kt`.
 */
enum class GooseWelcomeExitMode {
    ENTER_ONLY,
    CONNECT_AND_ENTER,
}

/**
 * Single-use in-memory handoff between `TermsGateScreen` and `OnboardingScreen`.
 */
object GooseWelcomeHandoff {
    @Volatile
    private var pending: GooseWelcomeExitMode? = null

    fun set(mode: GooseWelcomeExitMode) {
        synchronized(this) {
            pending = mode
        }
    }

    fun consume(): GooseWelcomeExitMode? = synchronized(this) {
        val current = pending
        pending = null
        current
    }

    internal fun clear() {
        synchronized(this) {
            pending = null
        }
    }
}

/**
 * Editorial Dawn zero-config cold-start welcome & consent screen (`<= 3` taps to live Today).
 *
 * - Tap 1 (Consent): Single clear un-pre-checked affirmative checkbox.
 * - Tap 2 (Enter): Primary `Connect Strap & Enter` or secondary `Enter Without Strap`.
 * - Tap 3 (OS BLE permission, only on `Connect Strap & Enter`): Android BLE permission dialog.
 *
 * Zero manual unit, clock, goal, power, or algorithm pickers: locale, 12h/24h clock, HR max/zones,
 * sleep need, and power-saving hysteresis all self-configure automatically.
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

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(tokens.surfaceCanvas)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 20.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                Spacer(Modifier.height(8.dp))

                GooseBrandEmblem(size = 56.dp)

                Text(
                    text = "GOOSE · OFFLINE COMPANION",
                    style = GooseType.Overline.copy(color = tokens.contentSecondary),
                )

                Text(
                    text = if (returningUser) {
                        "Updated Terms of Use"
                    } else {
                        "Your strap,\non your device."
                    },
                    style = GooseType.HeroMedium.copy(color = tokens.contentPrimary),
                )

                Text(
                    text = if (returningUser) {
                        "Please review and acknowledge the updated terms before continuing."
                    } else {
                        "Units, clock, sleep need, and heart-rate zones configure themselves automatically from your phone and strap."
                    },
                    style = GooseType.Body.copy(color = tokens.contentSecondary),
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(GooseShapes.Panel)
                        .background(tokens.surfaceSlab)
                        .border(0.5.dp, tokens.borderHairline, GooseShapes.Panel)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    WelcomeHonestyBullet(
                        title = "Independent & open-source",
                        detail = "Not affiliated with or endorsed by WHOOP. Provided as-is for your own strap.",
                    )
                    GooseHairlineDivider()
                    WelcomeHonestyBullet(
                        title = "Not medical advice",
                        detail = "General wellness and fitness telemetry only — never for diagnosis or treatment.",
                    )
                    GooseHairlineDivider()
                    WelcomeHonestyBullet(
                        title = "100% offline & local",
                        detail = "Zero accounts, zero cloud sync, zero background telemetry. Every online tool is off by default.",
                    )
                }

                Text(
                    text = if (showFullTerms) "Hide full terms summary" else "Read full terms summary",
                    style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    modifier = Modifier
                        .clickable(role = Role.Button) { showFullTerms = !showFullTerms }
                        .padding(vertical = 4.dp),
                )

                if (showFullTerms) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(GooseShapes.Card)
                            .background(tokens.surfaceInstrument)
                            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Terms.points.forEach { (headRes, bodyRes) ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = stringResource(headRes),
                                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                                )
                                Text(
                                    text = stringResource(bodyRes),
                                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            if (requireTermsConsent) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(GooseShapes.Card)
                        .background(tokens.surfaceSlab)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                        .clickable(role = Role.Checkbox) { agreed = !agreed }
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = agreed,
                        onCheckedChange = { agreed = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = tokens.surfaceActionPrimary,
                            uncheckedColor = tokens.contentTertiary,
                            checkmarkColor = tokens.contentOnActionPrimary,
                        ),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "I understand Goose is an independent, non-medical, as-is tool for my own strap.",
                        style = GooseType.Caption.copy(color = tokens.contentPrimary),
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(14.dp))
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
                Spacer(Modifier.height(10.dp))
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

@Composable
private fun WelcomeHonestyBullet(
    title: String,
    detail: String,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 7.dp)
                .size(6.dp)
                .clip(CircleShape)
                .background(tokens.signalRecoveryHigh),
        )
        Spacer(Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = title,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
            )
            Text(
                text = detail,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
        }
    }
}
