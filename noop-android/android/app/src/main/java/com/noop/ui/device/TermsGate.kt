package com.noop.ui.device

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.noop.R
import com.noop.ui.SetupRead
import com.noop.ui.SetupSource
import com.noop.ui.TermsPage
import com.noop.ui.TermsPageIntent
import com.noop.ui.designsystem.GooseModalDrawer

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

internal const val GOOSE_TERMS_SHEET_TAG = "goose_terms_sheet"

@Composable
internal fun setupPageRead(
    sources: List<GooseSource>,
    version: String,
    agreed: Boolean,
    notice: GooseSetupNotice?,
    returning: Boolean,
) = SetupRead(
    title = GooseSetupCopy.HEADLINE,
    subtitle = if (returning) GooseSetupCopy.SUBTITLE_RETURNING else GooseSetupCopy.SUBTITLE,
    sources = sources.map { SetupSource(it.id.name, it.title, it.scope, it.enabled, GOOSE_SOURCE_TAG_PREFIX + it.id.name) },
    version = GooseSetupCopy.version(version),
    checked = agreed,
    consent = GooseSetupCopy.CONSENT,
    skip = GooseSetupCopy.SKIP,
    terms = GooseSetupCopy.TERMS_LINK,
    disclaimer = GooseSetupCopy.DISCLAIMER,
    notice = notice?.let(GooseSetupCopy::notice),
    points = Terms.points.map { (heading, body) -> stringResource(heading) to stringResource(body) },
    attest = stringResource(R.string.terms_attest_head),
    statements = Terms.attestations.map { stringResource(it) },
    footer = stringResource(R.string.terms_footer),
)

@Composable
internal fun TermsContent(read: SetupRead, send: (TermsPageIntent) -> Unit) {
    GooseModalDrawer(
        title = "Terms of Use",
        onDismiss = { send(TermsPageIntent.Close) },
        modifier = Modifier.fillMaxWidth().testTag(GOOSE_TERMS_SHEET_TAG),
    ) {
        TermsPage(read, send)
    }
}
