package com.noop.ui.device

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.noop.BuildConfig
import com.noop.BuildIdentity
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.AppChangelog
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSettingsPage
import com.noop.ui.designsystem.components.GooseSettingsSection
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The parts of the app under one licence. The page shows each part of [body] by itself. */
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

/** One licence on the page, by what it covers. */
@Immutable
private data class Licence(val title: String, val detail: String, val parts: List<Part>) {
    /**
     * [title] only where the page has more than one part. [text] is written in this file. [file] is an asset, byte for byte as its
     * project ships it.
     */
    @Immutable
    data class Part(val title: String? = null, val text: List<String> = emptyList(), val file: String? = null)
}

private fun partsOf(category: String): List<String> = GooseLegalNoticesCatalog.sections.first { it.category == category }.body.split(" · ")

/** The same five as on iOS, by the same names. */
private val LICENCES: List<Licence> = listOf(
    Licence(
        "Goose", "PolyForm Noncommercial License 1.0.0",
        // The two required notices stand word for word with the licence that requires them.
        listOf(
            Licence.Part(
                text = GooseLegalNoticesCatalog.requiredPolyFormNotices + partsOf("PolyForm Noncommercial License 1.0.0"),
                file = "licenses/LICENSE",
            ),
        ),
    ),
    Licence(
        "Typefaces", "SIL Open Font License 1.1",
        listOf(
            Licence.Part("Space Grotesk", file = "licenses/SpaceGrotesk-OFL.txt"),
            Licence.Part("Inter", file = "licenses/Inter-OFL.txt"),
            Licence.Part("Roboto Mono", file = "licenses/RobotoMono-OFL.txt"),
            Licence.Part("Plus Jakarta Sans", file = "licenses/PlusJakartaSans-OFL.txt"),
        ),
    ),
    Licence(
        "Code under the MIT License", "GRDB, ZIPFoundation and other parts",
        listOf(
            // The shared core has the first two in it.
            Licence.Part("GRDB", file = "licenses/GRDB-LICENSE.txt"),
            Licence.Part("ZIPFoundation", file = "licenses/ZIPFoundation-LICENSE.txt"),
            Licence.Part("MuscleMap", file = "musclemap/LICENSE"),
            Licence.Part("Other parts", text = partsOf("MIT License Components")),
        ),
    ),
    Licence(
        "Code under the Apache License", "Version 2.0",
        listOf(
            // One text for all of them, as Swift Crypto brings it.
            Licence.Part("Parts", text = partsOf("Apache License 2.0 Components"), file = "licenses/SwiftCrypto-LICENSE.txt"),
            Licence.Part("Notices of Swift Crypto", file = "licenses/SwiftCrypto-NOTICE.txt"),
            Licence.Part("Notices of Swift ASN.1", file = "licenses/SwiftASN1-NOTICE.txt"),
            Licence.Part("Notices of OkHttp", file = "licenses/OkHttp-PublicSuffix-NOTICE.txt"),
        ),
    ),
    Licence(
        "Data sets and references", "Foods, compounds and formulas",
        listOf(Licence.Part(text = partsOf("Open Datasets & Typefaces") + partsOf("Interoperability & Physiology References"))),
    ),
)

/** More, About: what this build is, what changed in it, and the licences that ship with it. The twin of `AboutLicencesView.swift`. */
@Composable
fun GooseAboutScreen(onBack: () -> Unit) {
    var showWhatsNew by rememberSaveable { mutableStateOf(false) }
    var opened by rememberSaveable { mutableStateOf<Int?>(null) }
    // Kept here, so the page is where it was when a licence closes.
    val list = rememberLazyListState()
    if (showWhatsNew) {
        BackHandler { showWhatsNew = false }
        WhatsNewSheet(onClose = { showWhatsNew = false })
        return
    }
    opened?.let { LICENCES.getOrNull(it) }?.let { licence ->
        BackHandler { opened = null }
        LicencePage(licence) { opened = null }
        return
    }
    GooseSettingsPage(
        header = GooseHeader(title = "About", back = GooseAction("Back", run = onBack)),
        listState = list,
        sections = listOf(
            GooseSettingsSection {
                GooseListRow(
                    title = "Version", kind = GooseRowKind.Fact(BuildIdentity.displayVersion),
                    detail = GooseFormatter.build(BuildIdentity.stamp ?: "${BuildConfig.VERSION_CODE}"),
                )
                GooseListRow(
                    title = "Stays on this phone", kind = GooseRowKind.Fact(""),
                    detail = "No account. Backups go only where you choose",
                )
                GooseListRow(title = "Not a medical device", kind = GooseRowKind.Fact(""), detail = "Numbers are for your own record")
            },
            GooseSettingsSection("Changes") {
                GooseListRow(title = "What’s new", kind = GooseRowKind.Link(AppChangelog.CURRENT_VERSION), open = { showWhatsNew = true })
            },
            GooseSettingsSection("Licences") {
                LICENCES.forEachIndexed { index, licence ->
                    GooseListRow(title = licence.title, kind = GooseRowKind.Link(), detail = licence.detail, open = { opened = index })
                }
            },
        ),
    )
}

/** What a part's file says: null while it is read, empty when it could not be. */
private typealias FileText = List<String>?

/** The text of one licence. Its files are read off the main thread. */
@Composable
private fun LicencePage(licence: Licence, back: () -> Unit) {
    val context = LocalContext.current
    var tries by remember { mutableIntStateOf(0) }
    val files by produceState<List<FileText>>(licence.parts.map { null }, licence, tries) {
        value = withContext(Dispatchers.IO) { licence.parts.map { part -> part.file?.let { readLicence(context, it) } } }
    }
    GooseSettingsPage(
        header = GooseHeader(title = licence.title, back = GooseAction("Back", run = back)),
        sections = licence.parts.mapIndexed { index, part ->
            GooseSettingsSection(part.title) {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                    for (paragraph in part.text) GooseText(paragraph, GooseType.Body)
                    val file = files[index]
                    when {
                        part.file == null -> Unit
                        file == null -> GooseListRow(title = "Reading the text", kind = GooseRowKind.Reading(GooseShown.Loading))
                        file.isEmpty() -> GooseProblemLine("This licence did not load.", retry = GooseAction("Try again") { tries++ })
                        else -> file.forEach { GooseText(it, GooseType.Body) }
                    }
                }
            }
        },
    )
}

private fun readLicence(context: Context, file: String): List<String> = try {
    GooseFormatter.licenceParagraphs(context.assets.open(file).bufferedReader().use { it.readText() })
} catch (_: IOException) {
    emptyList()
}
