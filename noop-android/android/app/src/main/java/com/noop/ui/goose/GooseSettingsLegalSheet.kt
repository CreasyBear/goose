package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.noop.BuildConfig
import com.noop.BuildIdentity

@Immutable
internal data class GooseLegalSection(
    val category: String,
    val body: String,
)

internal object GooseLegalNoticesCatalog {
    val requiredPolyFormNotices = listOf(
        "Required Notice: Copyright 2026 NoopApp",
        "Required Notice: Copyright 2026 DX23876 (NOOP Forge) – https://github.com/DX23876/noop",
    )

    val sections = listOf(
        GooseLegalSection(
            category = "PolyForm Noncommercial License 1.0.0",
            body = "Covers original NOOP and NOOP Forge application code and documentation. Noncommercial personal and research use only; commercial redistribution is not permitted under PolyForm Noncommercial 1.0.0.",
        ),
        GooseLegalSection(
            category = "MIT License Components",
            body = "OpenStrap (release v0.10.0 MG ECG reading state machine & flow) · MuscleMap body geometry · GRDB.swift SQLite persistence · ZIPFoundation archive reader · llama.cpp on-device inference · MarkdownUI · AyushRajSinghParihar/weaponized-curiosity N-of-1 protocol concepts · LeonardSEO/wearable5.0 Karvonen zone reference.",
        ),
        GooseLegalSection(
            category = "Apache License 2.0 Components",
            body = "Swift Crypto (with NOTICE) · nomic-embed-text-v2-moe · openmhealth/schemas vocabulary · ZXing barcode decoding · Tesseract / tessdata_fast OCR · AndroidX, Jetpack Compose, Glance, CameraX & OkHttp.",
        ),
        GooseLegalSection(
            category = "Open Datasets & Typefaces",
            body = "USDA FoodData Central (Public Domain / CC0 1.0 Universal) · DoseWiki pharmacokinetic reference parameters (CC0) · Max Rubner-Institut BLS 4.0 (CC BY 4.0) · Inter & Nunito typefaces (SIL Open Font License 1.1).",
        ),
        GooseLegalSection(
            category = "Interoperability & Physiology References",
            body = "Independent protocol interoperability facts from johnmiddleton12/my-whoop (4.0) and b-nnett/goose (5.0/MG); clean-room HRV artefact and cardiac math from Lipponen & Tarvainen (2019) and ESC/NASPE Task Force (1996). Not affiliated with or endorsed by WHOOP, Inc.",
        ),
    )
}

@Composable
internal fun GooseAboutAndLegalRow() {
    val tokens = GooseTheme.tokens
    var showSheet by rememberSaveable { mutableStateOf(false) }

    GooseHairlineRow(
        icon = Icons.Rounded.Info,
        iconTint = tokens.contentSecondary,
        title = "About & Open-Source Notices",
        subtitle = "Build v${BuildIdentity.uiVersion} · PolyForm NC 1.0.0, MIT & Apache-2.0",
        onClick = { showSheet = true },
    )
    GooseHairlineDivider()

    if (showSheet) {
        GooseSettingsLegalSheet(onDismiss = { showSheet = false })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GooseSettingsLegalSheet(
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "ABOUT & OPEN-SOURCE NOTICES",
                    style = GooseType.Overline.copy(color = tokens.contentSecondary),
                )
                Text(
                    text = "goose · v${BuildIdentity.uiVersion}",
                    style = GooseType.EditorialTitle.copy(color = tokens.contentPrimary),
                )
                Text(
                    text = "${BuildConfig.APPLICATION_ID} · Offline wellness companion (not a medical device).",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(GooseShapes.Card)
                        .background(tokens.surfaceInstrument)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GooseLegalNoticesCatalog.requiredPolyFormNotices.forEach { noticeLine ->
                        Text(
                            text = noticeLine,
                            style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                        )
                    }
                }

                GooseLegalNoticesCatalog.sections.forEach { section ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(GooseShapes.Card)
                            .background(tokens.surfaceInstrument)
                            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = section.category,
                            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                        )
                        Text(
                            text = section.body,
                            style = GooseType.Caption.copy(color = tokens.contentSecondary),
                        )
                    }
                }

                Spacer(Modifier.height(4.dp))
                GoosePrimaryButton(
                    text = "Close",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}
