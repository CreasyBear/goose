package com.noop.ui.device

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.core.view.WindowCompat
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import com.noop.ui.DataSettingsRead
import com.noop.ui.HealthPrivacyPage
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseUtilityScreen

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
                HealthConnectPrivacyScreen(onClose = { finish() })
                // The only other activity: a restore's restart surface covers it too (CoreStoreLatch).
                CoreStoreRestartSurface()
            }
        }
    }
}

/** Pure Core-21 Slava content for Health Connect privacy rationale & permission disclosure. */
@Composable
internal fun HealthConnectPrivacyScreen(onClose: () -> Unit) {
    GooseUtilityScreen(
        title = "Health Connect Privacy",
        subtitle = "Data disclosure",
        onBack = onClose,
    ) {
        item(key = "disclosure") {
            HealthPrivacyPage(DataSettingsRead(restriction = if (inSample()) NOT_IN_SAMPLE else null)) { onClose() }
        }
    }
}
