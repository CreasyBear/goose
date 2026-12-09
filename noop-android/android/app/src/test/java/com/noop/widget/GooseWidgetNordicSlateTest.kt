package com.noop.widget

import android.app.Application
import android.content.res.Configuration
import androidx.compose.ui.graphics.Color
import com.noop.prefs.NoopPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression suite for Glance home-screen widgets (`RC-H14` Phase A):
 * - Fixes daytime beige flip: `WidgetTheme.isDark(ctx)` stays `true` under `"system"` default even
 *   when the phone OS is in daytime light mode (`UI_MODE_NIGHT_NO`), flipping `false` only on an
 *   explicit `"light"` override.
 * - Eliminates legacy `#0A1322` navy and `"Open NOOP to connect"` across all 6 Glance widgets,
 *   aligning dark surfaces to Nordic Slate `#1C232E` and error fallback `#1C232E`.
 * - Verifies all 6 `*_widget_info.xml` providers set `updatePeriodMillis="0"`, `description`, and
 *   `previewLayout`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseWidgetNordicSlateTest {

    private lateinit var ctx: Application

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
    }

    @Test
    fun widgetThemeStaysDarkInDaytimeSystemModeAndRespectsExplicitLightOverride() {
        // Simulate daytime phone UI (UI_MODE_NIGHT_NO):
        ctx.resources.configuration.uiMode =
            (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                Configuration.UI_MODE_NIGHT_NO

        // Default ("system" / unset) must NOT flip Goose widgets to daytime beige:
        assertTrue("Default widget theme must stay dark Nordic Slate in daytime OS mode", WidgetTheme.isDark(ctx))

        NoopPrefs.of(ctx).edit().putString("theme.appearance", "system").commit()
        assertTrue("System appearance must stay dark Nordic Slate for Goose widgets", WidgetTheme.isDark(ctx))

        // Explicit light override still honored if ever set:
        NoopPrefs.of(ctx).edit().putString("theme.appearance", "light").commit()
        assertFalse(WidgetTheme.isDark(ctx))

        NoopPrefs.of(ctx).edit().putString("theme.appearance", "dark").commit()
        assertTrue(WidgetTheme.isDark(ctx))
    }

    @Test
    fun allSixGlanceWidgetsAndProvidersUseNordicSlateAndZeroLegacyNoopStringsOrPolling() {
        val mainDir = listOf(
            File("src/main"),
            File("app/src/main"),
            File("android/app/src/main"),
            File("noop-android/android/app/src/main"),
        ).firstOrNull { File(it, "AndroidManifest.xml").isFile }
        assertNotNull("Unable to locate app/src/main", mainDir)

        val widgetKtDir = File(mainDir, "java/com/noop/widget")
        val ktFiles = widgetKtDir.listFiles { f -> f.isFile && f.extension == "kt" }.orEmpty()
        assertTrue(ktFiles.isNotEmpty())

        for (f in ktFiles) {
            val text = f.readText(Charsets.UTF_8)
            assertFalse("${f.name} still contains legacy #0A1322 navy", text.contains("0xFF0A1322", ignoreCase = true))
            assertFalse("${f.name} still contains legacy 'Open NOOP to connect'", text.contains("Open NOOP to connect"))
        }

        val widgetThemeText = File(widgetKtDir, "WidgetTheme.kt").readText(Charsets.UTF_8)
        assertTrue("WidgetTheme must define Optical Obsidian OLED void card surface 0xFF030406", widgetThemeText.contains("0xFF030406", ignoreCase = true))
        assertTrue("WidgetTheme must define OLED track surface 0xFF141820", widgetThemeText.contains("0xFF141820", ignoreCase = true))
        assertTrue("WidgetTheme must define GooseDarkTokens primary text 0xFFECEFF3", widgetThemeText.contains("0xFFECEFF3", ignoreCase = true))
        assertTrue("WidgetTheme must define GooseDarkTokens secondary text 0xFFADB1B9", widgetThemeText.contains("0xFFADB1B9", ignoreCase = true))
        assertEquals(Color(0xFF030406), WidgetTheme.surfaceColor(true))
        assertEquals(Color(0xFF141820), WidgetTheme.trackColor(true))
        assertEquals(Color(0xFFECEFF3), WidgetTheme.textPrimaryColor(true))
        assertEquals(Color(0xFFADB1B9), WidgetTheme.textSecondaryColor(true))

        for (widgetFile in listOf("CoachBriefGlanceWidget.kt", "GoalsGlanceWidget.kt")) {
            val src = File(widgetKtDir, widgetFile).readText(Charsets.UTF_8)
            assertTrue("$widgetFile must override onCompositionError fallback", src.contains("override fun onCompositionError("))
        }

        val errorXml = File(mainDir, "res/layout/noop_widget_error.xml").readText(Charsets.UTF_8)
        assertTrue("noop_widget_error.xml must use Nordic Slate #1C232E", errorXml.contains("#1C232E", ignoreCase = true))

        val providerXmls = listOf(
            "noop_widget_info.xml",
            "noop_compact_widget_info.xml",
            "hr_widget_info.xml",
            "stress_widget_info.xml",
            "coach_brief_widget_info.xml",
            "goals_widget_info.xml",
        )
        val previews = mutableSetOf<String>()
        for (xmlName in providerXmls) {
            val xml = File(mainDir, "res/xml/$xmlName").readText(Charsets.UTF_8)
            assertTrue("$xmlName must set updatePeriodMillis=\"0\"", xml.contains("android:updatePeriodMillis=\"0\""))
            assertTrue("$xmlName must declare android:description", xml.contains("android:description="))
            val preview = Regex("""android:previewLayout="@layout/(\w+)"""").find(xml)?.groupValues?.get(1)
            assertNotNull("$xmlName must reference a preview layout", preview)
            assertTrue("Missing preview for $xmlName", File(mainDir, "res/layout/$preview.xml").isFile)
            assertTrue("$xmlName needs its own representative sample", previews.add(preview!!))
        }

        val stringsEn = File(mainDir, "res/values/strings.xml").readText(Charsets.UTF_8)
        assertEquals(false, stringsEn.contains(">NOOP Heart Rate<"))
        assertEquals(false, stringsEn.contains(">NOOP Stress<"))
        assertEquals(false, stringsEn.contains(">NOOP Compact<"))
    }
}
