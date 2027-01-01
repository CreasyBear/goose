package com.noop.widget

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.content.res.XmlResourceParser
import android.view.LayoutInflater
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.Color
import com.noop.R
import com.noop.domain.GooseSessionClocks
import com.noop.prefs.NoopPrefs
import java.time.Instant
import java.time.ZoneId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Behavioral regression suite for Glance home-screen widgets (`RC-H14` Phase A):
 * - `WidgetTheme.isDark(ctx)` stays `true` under `"system"` default even in daytime OS light mode,
 *   flipping `false` only on an explicit `"light"` override.
 * - Packaged Glance widget providers carry Goose labels, distinct preview layouts, zero legacy `"NOOP"` strings,
 *   Optical Obsidian / Nordic Slate palette tokens, and `updatePeriodMillis == 0` (zero periodic polling).
 * - Quiet intervals emit zero redundant refreshes, while publishing one real store revision updates the target state
 *   and leaves unrelated widget fields untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [WidgetLaunchShadow::class])
class GooseWidgetNordicSlateTest {

    private lateinit var ctx: Application

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        ctx.getSharedPreferences("noop_widget", Context.MODE_PRIVATE).edit().clear().commit()
        WidgetSnapshotStore.resetPlacementCacheForTest()
        PushGate.resetForTest()
        RenderedGate.resetForTest()
        WidgetTelemetry.resetForTest()
    }

    @After
    fun tearDown() {
        WidgetSnapshotStore.resetPlacementCacheForTest()
        PushGate.resetForTest()
        RenderedGate.resetForTest()
        WidgetTelemetry.resetForTest()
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
        val androidNs = "http://schemas.android.com/apk/res/android"
        // Verify packaged Glance receivers, provider metadata resources, labels, preview layouts, and error layout.
        val receivers = listOf(
            NoopWidgetReceiver() to (R.xml.noop_widget_info to ctx.getString(R.string.app_name)),
            NoopCompactWidgetReceiver() to (R.xml.noop_compact_widget_info to ctx.getString(R.string.widget_compact_name)),
            HrWidgetReceiver() to (R.xml.hr_widget_info to ctx.getString(R.string.widget_hr_name)),
            StressWidgetReceiver() to (R.xml.stress_widget_info to ctx.getString(R.string.widget_stress_name)),
            DosesWidgetReceiver() to (R.xml.doses_widget_info to ctx.getString(R.string.shortcut_log_dose_short)),
        )
        val previewLayoutIds = mutableSetOf<Int>()
        val parent = FrameLayout(ctx)
        val inflater = LayoutInflater.from(ctx)

        for ((receiver, meta) in receivers) {
            assertTrue("${receiver::class.java.simpleName} must inherit GooseWidgetReceiver", receiver is GooseWidgetReceiver)
            assertNotNull(receiver.glanceAppWidget)
            val (xmlRes, label) = meta
            assertTrue("Widget label must be non-blank", label.isNotBlank())
            assertFalse("Widget label '$label' must not retain legacy 'NOOP' prefix", label.contains("NOOP"))

            ctx.resources.getXml(xmlRes).use { parser ->
                while (parser.next() != XmlResourceParser.END_DOCUMENT) {
                    if (parser.eventType == XmlResourceParser.START_TAG && parser.name == "appwidget-provider") {
                        val period = parser.getAttributeIntValue(androidNs, "updatePeriodMillis", -1)
                        assertEquals("Provider $xmlRes must disable periodic polling (updatePeriodMillis=0)", 0, period)
                        val descRes = parser.getAttributeResourceValue(androidNs, "description", 0)
                        assertNotEquals("Provider $xmlRes must declare description resource", 0, descRes)
                        val desc = ctx.getString(descRes)
                        assertTrue(desc.isNotBlank())
                        assertFalse("Description '$desc' must not say 'Open NOOP to connect'", desc.contains("Open NOOP", ignoreCase = true))
                        val previewRes = parser.getAttributeResourceValue(androidNs, "previewLayout", 0)
                        assertNotEquals("Provider $xmlRes must declare a previewLayout", 0, previewRes)
                        assertTrue("Each provider must have its own distinct preview layout", previewLayoutIds.add(previewRes))
                        val preview = inflater.inflate(previewRes, parent, false)
                        assertNotNull(preview)
                        if (receiver is DosesWidgetReceiver) {
                            assertEquals(R.layout.doses_widget_preview, previewRes)
                            val card = preview as LinearLayout
                            assertEquals(2, card.childCount)
                            val mark = card.getChildAt(0) as ImageView
                            val title = card.getChildAt(1) as TextView
                            assertEquals(ctx.getString(R.string.doses_w_goose_mark), mark.contentDescription.toString())
                            assertEquals(dosesPlaceholder(ctx.resources).tight, title.text.toString())
                            assertFalse(card.isClickable || mark.isClickable || title.isClickable)
                        }
                    }
                }
            }
        }
        assertEquals(receivers.size, previewLayoutIds.size)
        assertNotNull("Error fallback layout must inflate cleanly", inflater.inflate(R.layout.noop_widget_error, parent, false))

        // Palette tokens: Optical Obsidian / Nordic Slate dark tokens and zero legacy #0A1322 navy.
        val legacyNavy = Color(0xFF0A1322)
        assertEquals(Color(0xFF030406), WidgetTheme.surfaceColor(dark = true))
        assertEquals(Color(0xFF000000), WidgetTheme.surfaceColor(dark = true, pureOled = true))
        assertEquals(Color(0xFF141820), WidgetTheme.trackColor(dark = true))
        assertEquals(Color(0xFFECEFF3), WidgetTheme.textPrimaryColor(dark = true))
        assertEquals(Color(0xFFADB1B9), WidgetTheme.textSecondaryColor(dark = true))
        assertNotEquals(legacyNavy, WidgetTheme.surfaceColor(dark = true))
        assertNotEquals(legacyNavy, WidgetTheme.trackColor(dark = true))

        // Quiet interval under fixed clock: saving an initial snapshot admits once, then zero refreshes occur while unchanged.
        val fixedNow = Instant.parse("2026-11-14T14:00:00Z")
        val fixedZone = ZoneId.of("UTC")
        GooseSessionClocks.withScoped(GooseSessionClocks.fixed(fixedNow, fixedZone)) {
            val initial = WidgetSnapshot(
                scoreDay = "2026-11-14",
                sleepSettled = true,
                recoveryPct = 73,
                restPct = 80,
                strainTenths = 112,
                heartRate = 58,
                batteryPct = 88,
                connected = true,
                stressSeries = listOf(StressPoint(ts = fixedNow.epochSecond - 1_800L, level = 1.2)),
                stressDay = fixedNow.atZone(fixedZone).toLocalDate().toEpochDay(),
                updatedAtMs = fixedNow.toEpochMilli(),
            )
            WidgetSnapshotStore.save(ctx, initial, writerAdmission = null)
            val state0 = WidgetRevision.read { WidgetState.read(ctx) }
            assertEquals(73, state0.snapshot.recoveryPct)
            assertEquals(58, state0.snapshot.heartRate)
            assertTrue(RenderedGate.changed(state0.snapshot, state0.dark))
            assertFalse("Quiet interval with no new data must trigger zero periodic refreshes", RenderedGate.changed(state0.snapshot, state0.dark))

            // Negative control: publish one real store revision changing recoveryPct -> relevant tile state updates,
            // while unrelated HR, battery, and stress values remain completely stable.
            WidgetSnapshotStore.save(ctx, initial.copy(recoveryPct = 89), writerAdmission = null)
            WidgetRevision.bump()
            val state1 = WidgetRevision.read { WidgetState.read(ctx) }
            assertTrue("Store revision must register as a rendered change", RenderedGate.changed(state1.snapshot, state1.dark))
            assertEquals(89, state1.snapshot.recoveryPct)
            assertEquals("Unrelated Rest reading must remain stable", 80, state1.snapshot.restPct)
            assertEquals("Unrelated HR reading must remain stable", 58, state1.snapshot.heartRate)
            assertEquals("Unrelated battery reading must remain stable", 88, state1.snapshot.batteryPct)
            assertEquals("Unrelated stress series must remain stable", listOf(1.2), state1.snapshot.stressSeries.map { it.level })
        }
    }
}
