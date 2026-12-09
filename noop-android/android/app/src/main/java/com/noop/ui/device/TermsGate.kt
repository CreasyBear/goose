package com.noop.ui.device

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.noop.R
import com.noop.prefs.NoopPrefs

/**
 * Current Terms of Use version. Bump on a MATERIAL change (risk / liability / medical / affiliation
 * wording) to re-prompt every user for a fresh acknowledgment; leave it for typo fixes. Mirrors macOS
 * `Terms.currentVersion`. The full text ships in TERMS.md.
 */
object Terms {
    const val CURRENT_VERSION = "2.0"

    val points: List<Pair<Int, Int>> = listOf(
        R.string.terms_point_independent_head to R.string.terms_point_independent_body,
        R.string.terms_point_tos_head to R.string.terms_point_tos_body,
        R.string.terms_point_experimental_head to R.string.terms_point_experimental_body,
        R.string.terms_point_medical_head to R.string.terms_point_medical_body,
        R.string.terms_point_warranty_head to R.string.terms_point_warranty_body,
    )

    val attestations: List<Int> = listOf(
        R.string.terms_attest_not_affiliated,
        R.string.terms_attest_own_device,
        R.string.terms_attest_asis,
        R.string.terms_attest_liability,
    )
}

/**
 * First-run acknowledgment gate (clickwrap), shown over everything — before onboarding, pairing, or
 * any Bluetooth access — until [Terms.CURRENT_VERSION] is accepted, and again if the terms materially
 * change. Delegates to [GooseWelcomeScreen] so cold start → live Today completes in `<= 3` taps.
 */
@Composable
fun TermsGateScreen(onAccept: () -> Unit) {
    val context = LocalContext.current
    val alreadyOnboarded = remember(context) {
        NoopPrefs.of(context).getBoolean(NoopPrefs.KEY_ONBOARDED, false)
    }
    GooseWelcomeScreen(
        requireTermsConsent = true,
        returningUser = alreadyOnboarded,
        onEnterWithoutStrap = {
            if (!alreadyOnboarded) GooseWelcomeHandoff.set(GooseWelcomeExitMode.ENTER_ONLY)
            onAccept()
        },
        onConnectAndEnter = {
            if (!alreadyOnboarded) GooseWelcomeHandoff.set(GooseWelcomeExitMode.CONNECT_AND_ENTER)
            onAccept()
        },
    )
}
