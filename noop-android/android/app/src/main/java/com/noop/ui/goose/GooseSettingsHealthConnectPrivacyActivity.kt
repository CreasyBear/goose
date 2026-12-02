package com.noop.ui.goose

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

/**
 * Dedicated Health Connect rationale & data-handling disclosure screen (`RC-H14` Phase A).
 *
 * Handles both `androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE` (Android 13 and below) and
 * `android.intent.action.VIEW_PERMISSION_USAGE` (`ViewPermissionUsageActivity`, Android 14+)
 * without touching `MainActivity.kt` or `GooseRoot.kt`.
 */
class GooseSettingsHealthConnectPrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            GooseTheme {
                val tokens = GooseTheme.tokens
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
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Spacer(Modifier.height(8.dp))
                        GooseBrandEmblem(size = 48.dp)
                        Text(
                            text = "HEALTH CONNECT · DATA DISCLOSURE",
                            style = GooseType.Overline.copy(color = tokens.contentSecondary),
                        )
                        Text(
                            text = "Health Connect Privacy",
                            style = GooseType.HeroMedium.copy(color = tokens.contentPrimary),
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(GooseShapes.Panel)
                                .background(tokens.surfaceSlab)
                                .border(0.5.dp, tokens.borderHairline, GooseShapes.Panel)
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = "On-device database",
                                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                            )
                            Text(
                                text = "By default, goose stores Health Connect data only on this phone and does not send it over the network. " +
                                    "It uses a private database for sleep, recovery, workout, and nutrition calculations.",
                                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                            )
                            GooseHairlineDivider()
                            Text(
                                text = "No accounts or remote analytics",
                                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                            )
                            Text(
                                text = "goose requires no account and sends no remote telemetry. You can choose to export a file or push data to your own server.",
                                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                            )
                            GooseHairlineDivider()
                            Text(
                                text = "Optional Coach sharing",
                                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                            )
                            Text(
                                text = "If you turn on “Share compact health summary,” goose sends a compact health summary " +
                                    "when you ask Coach a question or when an optional scheduled Coach brief runs. " +
                                    "Your configured Coach provider receives the summary and any question you submit. " +
                                    "You can choose Anthropic, OpenAI, Gemini, or a custom endpoint on your local network or on a remote server.",
                                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                            )
                            GooseHairlineDivider()
                            Text(
                                text = "Granular revocation",
                                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                            )
                            Text(
                                text = "You can grant or revoke individual metric permissions at any time inside Android's Health Connect settings.",
                                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    GoosePrimaryButton(
                        text = "Close",
                        onClick = { finish() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
