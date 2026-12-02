package com.noop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.noop.R
import com.noop.prefs.NoopPrefs
import com.noop.ui.goose.GooseWelcomeExitMode
import com.noop.ui.goose.GooseWelcomeHandoff
import com.noop.ui.goose.GooseWelcomeScreen

/**
 * Current Terms of Use version. Bump on a MATERIAL change (risk / liability / medical / affiliation
 * wording) to re-prompt every user for a fresh acknowledgment; leave it for typo fixes. Mirrors macOS
 * `Terms.currentVersion`. The full text ships in TERMS.md.
 */
object Terms {
    const val CURRENT_VERSION = "2.0"

    /**
     * Plain-English summary of TERMS.md §1–§6 — kept identical to the macOS `Terms.points`. Each is
     * a (headline, body) pair of string-resource ids so the gate is localized like the rest of the
     * app (PR #984); the English source wording lives in values/strings.xml, byte-identical to what
     * used to be hardcoded here. The binding text stays TERMS.md — a translation is a courtesy, not
     * the agreement.
     */
    val points: List<Pair<Int, Int>> = listOf(
        R.string.terms_point_independent_head to R.string.terms_point_independent_body,
        R.string.terms_point_tos_head to R.string.terms_point_tos_body,
        R.string.terms_point_experimental_head to R.string.terms_point_experimental_body,
        R.string.terms_point_medical_head to R.string.terms_point_medical_body,
        R.string.terms_point_warranty_head to R.string.terms_point_warranty_body,
    )

    /**
     * Retained for localization & cross-platform reference. Cold-start consent is captured through
     * the single conspicuous affirmative checkbox in [GooseWelcomeScreen].
     */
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
 * change. Delegates to the Editorial Dawn [GooseWelcomeScreen] so cold start → live Today completes
 * in `<= 3` taps (`2` taps without strap, `3` taps with strap + OS BLE allow).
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
