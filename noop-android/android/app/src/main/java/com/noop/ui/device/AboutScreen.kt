package com.noop.ui.device

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.BuildConfig
import com.noop.BuildIdentity
import com.noop.ui.AppChangelog
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.today.WhatsNewSheet
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

@Immutable
internal data class GooseLegalNotice(
    val category: String,
    val body: String,
)

internal object GooseLegalNoticesCatalog {
    val requiredPolyFormNotices = listOf(
        "Required Notice: Copyright 2026 NoopApp",
        "Required Notice: Copyright 2026 DX23876 (NOOP Forge) – https://github.com/DX23876/noop",
    )

    val sections = listOf(
        GooseLegalNotice(
            category = "PolyForm Noncommercial License 1.0.0",
            body = "Covers original NOOP and NOOP Forge application code and documentation. Noncommercial personal and research use only; commercial redistribution is not permitted under PolyForm Noncommercial 1.0.0.",
        ),
        GooseLegalNotice(
            category = "MIT License Components",
            body = "OpenStrap (release v0.10.0 MG ECG reading state machine & flow) · MuscleMap body geometry · llama.cpp on-device inference · AyushRajSinghParihar/weaponized-curiosity N-of-1 protocol concepts · LeonardSEO/wearable5.0 Karvonen zone reference.",
        ),
        GooseLegalNotice(
            category = "Apache License 2.0 Components",
            body = "Swift Crypto (with NOTICE) · nomic-embed-text-v2-moe · openmhealth/schemas vocabulary · ZXing barcode decoding · Tesseract / tessdata_fast OCR · AndroidX, Jetpack Compose, Glance, CameraX & OkHttp.",
        ),
        GooseLegalNotice(
            category = "Open Datasets & Typefaces",
            body = "USDA FoodData Central (Public Domain / CC0 1.0 Universal) · DoseWiki pharmacokinetic reference parameters (CC0) · Max Rubner-Institut BLS 4.0 (CC BY 4.0) · Space Grotesk, Plus Jakarta Sans, Inter & Roboto Mono typefaces (SIL Open Font License 1.1).",
        ),
        GooseLegalNotice(
            category = "Interoperability & Physiology References",
            body = "Independent protocol interoperability facts from johnmiddleton12/my-whoop (4.0) and b-nnett/goose (5.0/MG); clean-room HRV artefact and cardiac math from Lipponen & Tarvainen (2019) and ESC/NASPE Task Force (1996). Not affiliated with or endorsed by WHOOP, Inc.",
        ),
    )
}

/** More › About: what changed in this release (H28 reopens the What's new page) and the open-source notices. */
@Composable
fun GooseAboutScreen(onBack: () -> Unit) {
    var showWhatsNew by rememberSaveable { mutableStateOf(false) }
    var showLegal by rememberSaveable { mutableStateOf(false) }
    if (showWhatsNew) {
        BackHandler { showWhatsNew = false }
        WhatsNewSheet(onClose = { showWhatsNew = false })
        return
    }
    GoosePageShell(title = "About", subtitle = "goose · v${BuildIdentity.uiVersion}", onBack = onBack) {
        item(key = "about") {
            GooseSection(title = "This app", showBottomRule = false) {
                GooseRecordRow(title = "What’s new", subtitle = "Changes in v${AppChangelog.CURRENT_VERSION} and before", onClick = { showWhatsNew = true })
                GooseHairlineDivider()
                GooseRecordRow(
                    title = "Open-source notices",
                    subtitle = "PolyForm NC 1.0.0, MIT & Apache-2.0",
                    onClick = { showLegal = true },
                )
            }
        }
    }
    if (showLegal) GooseSettingsLegalSheet(onDismiss = { showLegal = false })
}

/** About: the build, the licence notices the licences require verbatim, and what each third-party part is under. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GooseSettingsLegalSheet(onDismiss: () -> Unit) {
    val tokens = GooseTheme.tokens
    GooseModalSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        title = "About & open-source notices",
        subtitle = "goose · v${BuildIdentity.uiVersion}",
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                Text("${BuildConfig.APPLICATION_ID} · Offline wellness companion (not a medical device).", style = GooseType.Caption.copy(color = tokens.contentSecondary))
                GooseLegalNoticesCatalog.requiredPolyFormNotices.forEach { Text(it, style = GooseType.Caption.copy(color = tokens.contentPrimary)) }
                GooseLegalNoticesCatalog.sections.forEach { section ->
                    GooseHairlineDivider()
                    Text(section.category, style = GooseType.RowTitle)
                    Text(section.body, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                }
                GoosePrimaryButton(text = "Close", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
