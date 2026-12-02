package com.noop.ui

import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.noop.ui.goose.GooseTheme
import com.noop.ui.goose.GooseWelcomeExitMode
import com.noop.ui.goose.GooseWelcomeHandoff
import com.noop.ui.goose.GooseWelcomeScreen

/**
 * Pure permission gate for [OnboardingScreen]: connect to the strap only when every requested
 * Android BLE permission was granted (an empty or partially-denied result declines BLE connect).
 */
internal fun shouldConnectAfterBlePermissionResult(grants: Map<String, Boolean>): Boolean =
    grants.isNotEmpty() && grants.values.all { it }

/**
 * Zero-config Goose cold-start onboarding (`<= 3` taps to live Today).
 *
 * Delegates to [GooseWelcomeScreen]:
 * - If the user already chose `Enter Without Strap` or `Connect Strap & Enter` on the combined
 *   [TermsGateScreen], this composable consumes the handoff immediately (0 extra taps for
 *   `Enter Without Strap`, or 1 OS BLE permission dialog for `Connect Strap & Enter`) and
 *   transitions straight into live Today.
 * - If terms were accepted in an earlier session (handoff absent), renders [GooseWelcomeScreen]
 *   with `requireTermsConsent = false` so the user enters in 1 tap.
 *
 * Units, 12h/24h clock, HR max/zones, sleep need, and power-saving defaults all self-configure
 * automatically without blocking first launch.
 */
@Composable
fun OnboardingScreen(viewModel: AppViewModel, onFinished: () -> Unit) {
    val context = LocalContext.current
    val handoff = remember { GooseWelcomeHandoff.consume() }
    val blePerms = remember { blePermissions() }

    val blePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (shouldConnectAfterBlePermissionResult(grants)) {
            viewModel.connect(promoteService = true)
        }
        onFinished()
    }

    fun startConnectAndEnter() {
        val allGranted = blePerms.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            viewModel.connect(promoteService = true)
            onFinished()
        } else {
            blePermissionLauncher.launch(blePerms)
        }
    }

    LaunchedEffect(handoff) {
        when (handoff) {
            GooseWelcomeExitMode.ENTER_ONLY -> onFinished()
            GooseWelcomeExitMode.CONNECT_AND_ENTER -> startConnectAndEnter()
            null -> Unit
        }
    }

    if (handoff == null) {
        GooseWelcomeScreen(
            requireTermsConsent = false,
            returningUser = false,
            onEnterWithoutStrap = onFinished,
            onConnectAndEnter = ::startConnectAndEnter,
        )
    } else {
        GooseTheme {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(GooseTheme.tokens.surfaceCanvas),
            )
        }
    }
}
