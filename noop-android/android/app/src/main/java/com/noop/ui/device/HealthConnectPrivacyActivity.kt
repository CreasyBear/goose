package com.noop.ui.device

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseTheme

/**
 * Dedicated Health Connect rationale & data-handling disclosure screen (`RC-H14` Phase A).
 *
 * Handles both `androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE` (Android 13 and below) and
 * `android.intent.action.VIEW_PERMISSION_USAGE` (`ViewPermissionUsageActivity`, Android 14+).
 */
class GooseSettingsHealthConnectPrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            GooseTheme {
                GoosePageShell(
                    title = "Health Connect Privacy",
                    subtitle = "Data disclosure",
                    onBack = { finish() },
                ) {
                    item(key = "disclosure") {
                        GooseSection(title = "How goose handles Health Connect data", showBottomRule = false) {
                            GooseRecordRow(
                                title = "On-device database",
                                subtitle = "By default, goose stores Health Connect data only on this phone and does not send it over the network. " +
                                    "It uses a private database for sleep, recovery, workout, and nutrition calculations.",
                                subtitleMaxLines = 4,
                                showChevron = false,
                            )
                            GooseHairlineDivider()
                            GooseRecordRow(
                                title = "No accounts or remote analytics",
                                subtitle = "goose requires no account and sends no remote telemetry. You can choose to export a file or push data to your own server.",
                                subtitleMaxLines = 4,
                                showChevron = false,
                            )
                            GooseHairlineDivider()
                            GooseRecordRow(
                                title = "Optional Coach sharing",
                                subtitle = "If you turn on “Share compact health summary,” goose sends a compact health summary " +
                                    "when you ask Coach a question or when an optional scheduled Coach brief runs. " +
                                    "Your configured Coach provider receives the summary and any question you submit. " +
                                    "You can choose Anthropic, OpenAI, Gemini, or a custom endpoint on your local network or on a remote server.",
                                subtitleMaxLines = 6,
                                showChevron = false,
                            )
                            GooseHairlineDivider()
                            GooseRecordRow(
                                title = "Granular revocation",
                                subtitle = "You can grant or revoke individual metric permissions at any time inside Android's Health Connect settings.",
                                subtitleMaxLines = 3,
                                showChevron = false,
                            )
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
    }
}
