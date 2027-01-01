package com.noop.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.noop.ui.SetupPage
import com.noop.ui.SetupPageIntent
import com.noop.ui.SetupRead
import com.noop.ui.designsystem.GooseBrandEmblem
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseSettingsPage

internal const val GOOSE_SETUP_TAG = "goose_setup"
internal const val GOOSE_SETUP_SKIP_TAG = "goose_setup_skip"
internal const val GOOSE_SETUP_CONSENT_TAG = "goose_setup_consent"
internal const val GOOSE_SETUP_TERMS_TAG = "goose_setup_terms"
internal const val GOOSE_SETUP_NOTICE_TAG = "goose_setup_notice"

/** What Setup says under the consent row when a tap could not go ahead. */
internal enum class GooseSetupNotice {
    /** A live row or Skip was tapped with the box unchecked. Nothing was saved and nothing was asked for. */
    ConsentNeeded,

    /** The synchronous write did not reach disk, so the app stayed on Setup. */
    NotSaved,
}

/** Setup's own words in one place, so the copy is checked as it is shown. */
internal object GooseSetupCopy {
    const val WORDMARK = "GOOSE"
    const val SKIP = "Skip"
    const val HEADLINE = "Connect a source"
    const val SUBTITLE = "Kept on this phone. No account, no cloud."
    const val SUBTITLE_RETURNING = "Terms updated. Accept them to continue."
    const val TERMS_LINK = "Terms ›"
    const val DISCLAIMER = "Not a medical device. Provided as-is."
    const val CONSENT_NEEDED = "Accept the terms to connect a source or skip."
    const val NOT_SAVED = "Your acceptance could not be saved, so nothing was connected. Try again."

    /** The clickwrap line. Under it sits [version], which is what gets recorded with the acceptance. */
    const val CONSENT = "I accept the Terms of Use"

    fun version(version: String) = "Version $version"

    fun notice(notice: GooseSetupNotice) = when (notice) {
        GooseSetupNotice.ConsentNeeded -> CONSENT_NEEDED
        GooseSetupNotice.NotSaved -> NOT_SAVED
    }

    fun all(version: String) = listOf(
        WORDMARK, SKIP, HEADLINE, SUBTITLE, SUBTITLE_RETURNING, TERMS_LINK, DISCLAIMER, CONSENT_NEEDED, NOT_SAVED, CONSENT,
        version(version),
    )
}

@Composable
internal fun SetupContent(read: SetupRead, send: (SetupPageIntent) -> Unit) {
    GooseSettingsPage(
        header = GooseHeader(title = GooseSetupCopy.WORDMARK),
        sections = emptyList(),
        modifier = Modifier.testTag(GOOSE_SETUP_TAG),
        card = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                GooseBrandEmblem(size = 64.dp)
                SetupPage(read, send)
            }
        },
    )
}
