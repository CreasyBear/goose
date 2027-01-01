package com.noop.ui

import com.noop.R
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.ui.graphics.vector.ImageVector

// Single source of truth for the in-app "What's New" sheet and the expectation-setting copy used in onboarding.
//
// Icon mapping:
//   Icons.Outlined.Science        (independent / experimental)
//   Icons.Outlined.VerifiedUser   (the supported path)
//   Icons.Outlined.HourglassEmpty (scores build over time)
//   Icons.Outlined.Shield         (everything stays on-device)

object AppChangelog {

    /** The installed release. Give each release its entry below: "What's new" opens once after an update and starts with the newest. */
    val CURRENT_VERSION: String get() = com.noop.BuildIdentity.displayVersion

    data class Release(
        val version: String,
        val title: String,
        val date: String,
        val items: List<String>,
    )

    /** Newest first. */
    val releases: List<Release> = listOf(
        Release(
            version = "0.3.0",
            title = "goose 0.3.0",
            date = "December 2026",
            items = listOf(
                "Settings, Profile and About are new pages. Profile says where each number comes from, and when your scores did not take a change.",
                "Doses go by one set of rules on both phones: what is due, which vial can give it, and what a vial has left.",
                "A backup is restored whole or not at all. One that cannot be finished puts back what you had.",
            ),
        ),
        Release(
            version = "0.2.3",
            title = "goose 0.2.3",
            date = "December 2026",
            items = listOf(
                "Unified instrument views across Today, Journal, Doses, Trends, and More using the Core-14 primitives, keeping layout and interaction consistent on both phones.",
                "Shared live focus across compounds and physiology. Selecting a substance or metric dims unrelated traces and highlights matching intervals across charts.",
                "Single-truth PK curves, causal dose-response plots, and 36-hour exposure timelines computed identically in the shared core across Android and iOS.",
            ),
        ),
        Release(
            version = "0.2.2",
            title = "goose 0.2.2",
            date = "December 2026",
            items = listOf(
                "WHOOP-calibrated daily Strain. Waking heart rate below 50% HRR outside workouts now counts at 0.30 weight, so ordinary days score accurately instead of 0.0. Your history is re-scored once on upgrade; imported WHOOP rows are left untouched.",
                "Single-truth core math. HRmax, heart-rate zone bands and the daily Strain curve now come from one place in the core, and the curve is computed in a single faster pass.",
                "Lifting lanes in Workout Detail. Sessions with an explicit RPE show Cardio and Muscular lanes, labeled honestly for whether the strength bonus counts toward your day load.",
            ),
        ),
        Release(
            version = "0.2.1",
            title = "goose 0.2.1",
            date = "December 2026",
            items = listOf(
                "Daily Strain fixed on ordinary days. Stopped forwarding all-time workout peak heart rate as a manual max-HR override so the core engine's 50% HRR floor stays calibrated.",
                "Automatic repair on upgrade or backup restore. Installs that never set a manual max HR heal any prior 0.0 Strain days in one pass on first launch while preserving explicit manual overrides.",
                "Zone bands match the core. Strain and workout HR zone bands now use the same max HR the core engine resolved.",
            ),
        ),
        Release(
            version = "0.2.0",
            title = "goose 0.2.0",
            date = "December 2026",
            items = listOf(
                "Your strap, read locally. WHOOP 4.0 syncs end to end over Bluetooth with no account and no cloud. On WHOOP 5.0 and MG, live heart rate works today while deeper metrics and opt-in ECG capture are still maturing.",
                "Doses you can see working. A 24-hour Substances waterfall shows what is active in you now, and the 36-hour timeline shows what each logged dose is still doing at bedtime.",
                "Food and energy in one place. Log a meal with a snap, your voice or a quick repeat, and watch intake against burn on the thermal flux field.",
                "Today from 12 AM to 12 AM. The front timeline now runs midnight to midnight, with Silly Goose keeping you company.",
                "Sleep that plans ahead. The Sleep Planner sets your bed-by, and Smart Wake wakes you inside the window you choose.",
                "The long view. Goals, Healthspan and Trends track where you are heading, week to month.",
                "At a glance. Home-screen widgets and due-dose reminders, one tap from logging.",
            ),
        ),
    )

    /**
     * Expectation-setting points shown during onboarding and at the top of "What's New". This is the
     * “what is this and what should I expect” story, so people don't have to go read GitHub.
     */
    data class Expectation(
        val icon: ImageVector,
        val title: String,
        val body: String,
    )

    val expectations: List<Expectation> = listOf(
        Expectation(
            icon = Icons.Outlined.Science,
            title = uiString(R.string.l10n_app_changelog_independent_and_experimental_f9b65317),
            body = uiString(R.string.onboarding_expectation_independent_body),
        ),
        Expectation(
            icon = Icons.Outlined.VerifiedUser,
            title = uiString(R.string.l10n_app_changelog_whoop_4_0_is_the_supported_16893d9d),
            body = uiString(R.string.onboarding_expectation_whoop_support_body),
        ),
        Expectation(
            icon = Icons.Outlined.HourglassEmpty,
            title = uiString(R.string.l10n_app_changelog_your_scores_build_over_a_few_41388c54),
            body = uiString(R.string.onboarding_expectation_scores_body),
        ),
        Expectation(
            icon = Icons.Outlined.Shield,
            title = uiString(R.string.l10n_app_changelog_everything_stays_on_your_device_575125e9),
            body = uiString(R.string.onboarding_expectation_local_body),
        ),
    )
}
