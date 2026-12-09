package com.noop.ui.goose


import com.noop.ui.device.GooseSettingsHealthConnectPrivacyActivity
import android.app.Application
import android.content.Intent
import android.net.Uri
import com.noop.SharePreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * System-edge Phase A contract & behavioral tests (`RC-H14`):
 * 1. Static App Shortcuts (`res/xml/shortcuts.xml` + `AndroidManifest.xml` alias metadata + 4 vector drawables).
 * 2. Sharesheet `ClipData` + `EXTRA_TITLE` preview propagation (`SharePreview`) and `.edf` SAF MIME fix.
 * 3. Health Connect rationale & privacy usage intent wiring (`GooseSettingsHealthConnectPrivacyActivity`)
 *    without touching `MainActivity.kt` or `GooseRoot.kt`.
 * 4. In-app PolyForm Noncommercial 1.0.0 / MIT / Apache-2.0 legal notice sheet + `BuildIdentity.uiVersion`
 *    in `GooseStrapMoreSettings.kt`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseSystemEdgePhaseATest {

    private fun locateAppMainDir(): File {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main"),
            File("android/app/src/main"),
            File("noop-android/android/app/src/main"),
        )
        val found = candidates.firstOrNull { File(it, "AndroidManifest.xml").isFile }
        assertNotNull("Unable to locate app/src/main", found)
        return found!!
    }

    @Test
    fun sharePreviewPropagatesClipDataExtraTitleAndReadGrantToChooser() {
        val app = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://io.github.creasybear.goose.fileprovider/logs/goose-strap.txt")
        val chooser = SharePreview.buildChooserIntent(
            context = app,
            uri = uri,
            mimeType = "text/plain",
            title = "Goose strap log",
            subject = "Goose strap log",
            chooserTitle = "Share strap log",
        )

        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertNotNull("Chooser must carry ClipData for Android 10-15 Sharesheet preview", chooser.clipData)
        assertEquals(uri, chooser.clipData!!.getItemAt(0).uri)
        assertTrue(
            "Chooser must carry FLAG_GRANT_READ_URI_PERMISSION",
            (chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0,
        )
        assertTrue(
            "Non-Activity context must add FLAG_ACTIVITY_NEW_TASK",
            (chooser.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0,
        )

        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(send)
        assertEquals(Intent.ACTION_SEND, send!!.action)
        assertEquals("text/plain", send.type)
        assertEquals("Goose strap log", send.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals("Goose strap log", send.getStringExtra(Intent.EXTRA_SUBJECT))
        assertNotNull(send.clipData)
        assertEquals(uri, send.clipData!!.getItemAt(0).uri)
        assertTrue((send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

        val mainDir = locateAppMainDir()
        for (rel in listOf("java/com/noop/ui/LogExport.kt", "java/com/noop/ingest/RawSensorExport.kt", "java/com/noop/testcentre/GroundTruthCollector.kt")) {
            val src = File(mainDir, rel).readText(Charsets.UTF_8)
            assertTrue("$rel must use SharePreview.buildChooserIntent", src.contains("SharePreview.buildChooserIntent("))
        }

        val ecgExport = File(mainDir, "java/com/noop/ui/device/EcgExport.kt").readText(Charsets.UTF_8)
        assertFalse("EDF export must not pass unrecognized application/edf MIME", ecgExport.contains("\"application/edf\""))
        assertTrue("EDF export must pass application/octet-stream so SAF preserves .edf", ecgExport.contains("EDF(\"EDF+\", \"application/octet-stream\", \"edf\")"))
    }

    @Test
    fun appShortcutsManifestAliasesAndHealthConnectPrivacyActivityAreCleanlyWired() {
        val mainDir = locateAppMainDir()
        val shortcutsXml = File(mainDir, "res/xml/shortcuts.xml")
        assertTrue("Expected res/xml/shortcuts.xml", shortcutsXml.isFile)

        val parser = Class.forName("org.kxml2.io.KXmlParser")
            .getDeclaredConstructor().newInstance() as XmlPullParser
        val shortcutIds = mutableListOf<String>()
        val targetPackages = mutableListOf<String>()
        val dataUris = mutableListOf<String>()
        shortcutsXml.inputStream().use { input ->
            parser.setInput(input, "UTF-8")
            var ev = parser.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG && parser.name == "shortcut") {
                    for (i in 0 until parser.attributeCount) {
                        if (parser.getAttributeName(i).endsWith("shortcutId")) {
                            shortcutIds += parser.getAttributeValue(i)
                        }
                    }
                } else if (ev == XmlPullParser.START_TAG && parser.name == "intent") {
                    for (i in 0 until parser.attributeCount) {
                        if (parser.getAttributeName(i).endsWith("targetPackage")) {
                            targetPackages += parser.getAttributeValue(i)
                        }
                        if (parser.getAttributeName(i).endsWith("data")) {
                            dataUris += parser.getAttributeValue(i)
                        }
                    }
                }
                ev = parser.next()
            }
        }
        assertEquals(List(4) { "@string/shortcut_target_package" }, targetPackages)
        assertEquals(listOf("log_food", "log_dose", "take_ecg", "today"), shortcutIds)
        assertEquals(
            listOf(
                "goose://shortcut/food",
                "goose://shortcut/dose",
                "goose://shortcut/ecg",
                "goose://shortcut/today",
            ),
            dataUris,
        )

        for (icon in listOf("ic_shortcut_food.xml", "ic_shortcut_dose.xml", "ic_shortcut_ecg.xml", "ic_shortcut_today.xml")) {
            assertTrue("Expected shortcut vector $icon", File(mainDir, "res/drawable/$icon").isFile)
        }

        val manifest = File(mainDir, "AndroidManifest.xml").readText(Charsets.UTF_8)
        assertEquals(
            "Both IconDefault and IconNavy launcher aliases must carry android.app.shortcuts metadata",
            2,
            Regex("""android:name="android\.app\.shortcuts"""").findAll(manifest).count(),
        )
        assertFalse("Legacy 'NOOP wrist alerts' label must be replaced", manifest.contains("NOOP wrist alerts"))
        assertTrue(manifest.contains("goose wrist alerts"))
        assertTrue(
            "Health Connect rationale/usage must route to GooseSettingsHealthConnectPrivacyActivity",
            manifest.contains("com.noop.ui.device.GooseSettingsHealthConnectPrivacyActivity"),
        )
    }

    @Test
    fun healthConnectPrivacyDisclosesWhenAndWhereCoachSharesHealthSummaries() {
        val disclosure = File(
            locateAppMainDir(),
            "java/com/noop/ui/device/HealthConnectPrivacyActivity.kt",
        ).readText(Charsets.UTF_8)

        assertTrue(
            "Disclose sharing on Coach questions and separately enabled scheduled briefs",
            disclosure.contains("when you ask Coach a question or when an optional scheduled Coach brief runs"),
        )
        assertTrue(
            "Disclose that a custom endpoint can be local or remote",
            disclosure.contains("a custom endpoint on your local network or on a remote server"),
        )
        assertTrue(
            "Identify the opt-in for sharing a compact health summary",
            disclosure.contains("If you turn on “Share compact health summary,” goose sends a compact health summary"),
        )
        assertTrue(
            "Disclose the default on-device storage and absence of network sharing",
            disclosure.contains("only on this phone and does not send it over the network"),
        )
    }

    @Test
    fun settingsIncludesVerbatimPolyFormMitApacheNoticesAndBuildIdentityVersion() {
        val mainDir = locateAppMainDir()
        val noticeFile = File(mainDir, "../../../../NOTICE").canonicalFile
        assertTrue("Expected noop-android/NOTICE", noticeFile.isFile)
        val noticeText = noticeFile.readText(Charsets.UTF_8)

        val legalKtFile = File(mainDir, "java/com/noop/ui/device/AboutScreen.kt")
        assertTrue("Expected AboutScreen.kt", legalKtFile.isFile)
        val legalKt = legalKtFile.readText(Charsets.UTF_8)

        val requiredLine1 = "Required Notice: Copyright 2026 NoopApp"
        val requiredLine2 = "Required Notice: Copyright 2026 DX23876 (NOOP Forge) – https://github.com/DX23876/noop"
        assertTrue(noticeText.contains(requiredLine1) && noticeText.contains(requiredLine2))
        assertTrue("In-app legal sheet must display verbatim PolyForm notice 1", legalKt.contains(requiredLine1))
        assertTrue("In-app legal sheet must display verbatim PolyForm notice 2", legalKt.contains(requiredLine2))
        for (component in listOf("PolyForm Noncommercial", "OpenStrap", "AndroidX", "Swift Crypto", "USDA FoodData Central", "SIL Open Font License")) {
            assertTrue("In-app legal sheet must credit $component", legalKt.contains(component))
        }

        val settingsKt = File(mainDir, "java/com/noop/ui/device/SettingsScreen.kt").readText(Charsets.UTF_8)
        assertTrue("SettingsScreen's footer must name goose's release through BuildIdentity", settingsKt.contains("goose · v\${com.noop.BuildIdentity.displayVersion}"))
        assertFalse("SettingsScreen must not read raw BuildConfig.VERSION_NAME directly", settingsKt.contains("BuildConfig.VERSION_NAME"))
        // R5-07: About moved from Settings to More › About, which opens the same notices sheet and What's new (H28).
        val destinationsKt = File(mainDir, "java/com/noop/ui/GooseRootDestinations.kt").readText(Charsets.UTF_8)
        assertTrue("More › About must reach GooseAboutScreen", destinationsKt.contains("GooseRoute.About -> GooseAboutScreen("))
        assertTrue("About must open the legal sheet", legalKt.contains("GooseSettingsLegalSheet(onDismiss = { showLegal = false })"))
        assertTrue("About must reopen What's new", legalKt.contains("WhatsNewSheet(onClose = { showWhatsNew = false })"))
        assertTrue("The legal sheet keeps its About & open-source notices title", legalKt.contains("About & open-source notices", ignoreCase = true))
    }
}
