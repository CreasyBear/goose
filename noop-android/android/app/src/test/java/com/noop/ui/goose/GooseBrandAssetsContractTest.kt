package com.noop.ui.goose

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * Verifies Skunk Works Telemetry Goose (Concept B) vector brand assets, cold-launch splash parity,
 * removal of malformed legacy NOOP PNG blobs, and GooseWelcomeScreen hero emblem wiring (`RC-H14`).
 */
class GooseBrandAssetsContractTest {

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

    private fun parseVectorPaths(xmlFile: File): List<String> {
        assertTrue("Expected vector file ${xmlFile.path}", xmlFile.isFile)
        val parser = Class.forName("org.kxml2.io.KXmlParser")
            .getDeclaredConstructor().newInstance() as XmlPullParser
        val paths = mutableListOf<String>()
        var sawVectorRoot = false
        xmlFile.inputStream().use { input ->
            parser.setInput(input, "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    if (parser.name == "vector") sawVectorRoot = true
                    if (parser.name == "path") {
                        for (i in 0 until parser.attributeCount) {
                            if (parser.getAttributeName(i).endsWith("pathData")) {
                                paths += parser.getAttributeValue(i)
                            }
                        }
                    }
                }
                event = parser.next()
            }
        }
        assertTrue("${xmlFile.name} must declare a <vector> root", sawVectorRoot)
        assertTrue("${xmlFile.name} must contain at least one <path>", paths.isNotEmpty())
        return paths
    }

    @Test
    fun malformedMipmapBlobsAndDeadRasterLauncherPngsAreRemoved() {
        val resDir = File(locateAppMainDir(), "res")
        val forbiddenBlobs = listOf(
            "mipmap-mdpi",
            "mipmap-hdpi",
            "mipmap-xhdpi",
            "mipmap-xxhdpi",
            "mipmap-xxxhdpi",
            "drawable/ic_launcher_metal.png",
            "drawable/ic_launcher_metal_navy.png",
        )
        for (rel in forbiddenBlobs) {
            assertFalse("Legacy raster blob must be deleted: $rel", File(resDir, rel).exists())
        }
    }

    @Test
    fun skunkWorksConceptBLauncherSplashAndNotificationVectorsAreValidAndFreeOfNoopNeon() {
        val mainDir = locateAppMainDir()
        val resDir = File(mainDir, "res")

        val fgFile = File(resDir, "drawable/ic_launcher_foreground.xml")
        val bgFile = File(resDir, "drawable/ic_launcher_background.xml")
        val bgSlateFile = File(resDir, "drawable/ic_launcher_background_slate.xml")
        val monoFile = File(resDir, "drawable/ic_launcher_monochrome.xml")
        val statGooseFile = File(resDir, "drawable/ic_stat_goose.xml")

        for (f in listOf(fgFile, bgFile, bgSlateFile, monoFile, statGooseFile)) {
            val paths = parseVectorPaths(f)
            assertTrue("Non-blank pathData required in ${f.name}", paths.all { it.isNotBlank() })
        }

        val fgText = fgFile.readText(Charsets.UTF_8)
        assertFalse("Legacy NOOP #03E095 loop must be removed from foreground", fgText.contains("03E095", ignoreCase = true))
        assertFalse("Searing #FFFFFF dot must not appear in foreground", fgText.contains("#FFFFFF", ignoreCase = true))
        assertTrue("Foreground must include machined-titanium ring (#94A3B8)", fgText.contains("#94A3B8", ignoreCase = true))
        assertTrue("Foreground must include bone-fog delta chevron (#E7ECF2)", fgText.contains("#E7ECF2", ignoreCase = true))
        assertTrue("Foreground must include sage-emerald heartbeat horizon (#48C78E)", fgText.contains("#48C78E", ignoreCase = true))

        val bgText = bgFile.readText(Charsets.UTF_8)
        assertTrue("Launcher background must anchor on Nordic Slate #131820", bgText.contains("#131820", ignoreCase = true))

        val navyXml = File(resDir, "mipmap-anydpi-v26/ic_launcher_navy.xml").readText(Charsets.UTF_8)
        assertTrue(
            "ic_launcher_navy.xml must reference pure vector ic_launcher_background_slate",
            navyXml.contains("@drawable/ic_launcher_background_slate"),
        )

        val colorsXml = File(resDir, "values/colors.xml").readText(Charsets.UTF_8)
        assertTrue("colors.xml surface_base must be #FF131820", colorsXml.contains("#FF131820", ignoreCase = true))
        assertTrue("colors.xml notif_accent must be #FF48C78E", colorsXml.contains("#FF48C78E", ignoreCase = true))

        val splashV31 = File(resDir, "values-v31/themes.xml").readText(Charsets.UTF_8)
        assertTrue(splashV31.contains("android:windowSplashScreenBackground"))
        assertTrue(splashV31.contains("@drawable/ic_launcher_foreground"))

        val welcomeKt = File(mainDir, "java/com/noop/ui/goose/GooseWelcomeScreen.kt").readText(Charsets.UTF_8)
        assertTrue("GooseWelcomeScreen must render GooseBrandEmblem hero mark", welcomeKt.contains("GooseBrandEmblem("))
    }
}
