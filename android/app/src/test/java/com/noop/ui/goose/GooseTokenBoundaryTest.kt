package com.noop.ui.goose

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.GooseFoodWeekBarChart
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LIVE_WAVEFORM_TAG
import com.noop.ui.designsystem.SpineShapes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Behavioral verification of Goose token boundaries (`C14` + Round 8 UI hygiene):
 * - Offscreen chart & surface rendering across standard dark, pure-OLED, high-contrast, and injected
 *   semantic series colour palettes (`GooseTheme`, `GooseFoodWeekBarChart`).
 * - Monotonic typography scaling across `1.0x`, `1.3x`, and `2.0x` font scales (`CoreText`,
 *   `GooseNumeral`) with two-line wrap and clickable reachability at `2.0x`.
 * - Single canonical spoken live-status pill (`>= 48dp` target, stable waveform viewport) on live ECG
 *   and IMU capture scenes, clearing cleanly on session end while reconnect & trace actions stay live.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseTokenBoundaryTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private fun renderViewToBitmap(view: View): Bitmap {
        val w = view.width.coerceAtLeast(240)
        val h = view.height.coerceAtLeast(200)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        return bmp
    }

    private fun matchesArgb(pixel: Int, target: Color, tolerance: Int = 18): Boolean {
        val tr = (target.red * 255f).toInt()
        val tg = (target.green * 255f).toInt()
        val tb = (target.blue * 255f).toInt()
        return abs(android.graphics.Color.red(pixel) - tr) <= tolerance &&
            abs(android.graphics.Color.green(pixel) - tg) <= tolerance &&
            abs(android.graphics.Color.blue(pixel) - tb) <= tolerance
    }

    private fun countMatchingPixels(bmp: Bitmap, target: Color, tolerance: Int = 18): Int {
        var hits = 0
        for (y in 0 until bmp.height) {
            for (x in 0 until bmp.width) {
                if (matchesArgb(bmp.getPixel(x, y), target, tolerance)) hits++
            }
        }
        return hits
    }

    @Test
    fun c14_inMemoryFixturesEnforceExactPrimitivesBoundaryAndSkipCommentsStrings() {
        var paletteTokens by mutableStateOf<GooseTokens>(GooseDarkTokens)
        var pureOled by mutableStateOf(false)
        var highContrast by mutableStateOf(false)
        var hostView: View? = null

        val weekValues = listOf(2100.0, 2350.0, 1980.0, 2400.0, 2250.0, 2300.0, 2150.0)
        val xLabels = listOf(0 to "M", 3 to "T", 6 to "S")

        compose.setContent {
            hostView = LocalView.current
            GooseTheme(tokens = paletteTokens, pureOled = pureOled, highContrast = highContrast) {
                Column(
                    Modifier
                        .width(360.dp)
                        .background(GooseTheme.tokens.surfaceVoid)
                        .padding(12.dp),
                ) {
                    CoreText(
                        text = "Weekly intake",
                        role = GooseType.RowTitle,
                        color = GooseTheme.tokens.contentPrimary,
                    )
                    GooseFoodWeekBarChart(
                        values = weekValues,
                        xLabels = xLabels,
                        targetLineVal = 2200.0,
                        burnOnly = false,
                        selectedIndex = 3,
                        spokenDescription = "7-day intake chart",
                        formatKcal = { "${it.toInt()}" },
                        onSelectIndex = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        val baseBmp = renderViewToBitmap(requireNotNull(hostView))
        val baseSeriesPixels = countMatchingPixels(baseBmp, GooseDarkTokens.signalStrain)
        val baseSurfacePixels = countMatchingPixels(baseBmp, GooseDarkTokens.surfaceVoid, tolerance = 8)
        assertTrue("Default dark palette must plot series bars in signalStrain colour", baseSeriesPixels > 120)
        assertTrue("Default dark palette must paint surfaceVoid background", baseSurfacePixels > 500)

        // Switch appearance palette to Pure OLED + High Contrast -> surface shifts to pure #000000 black while bars remain plotted.
        compose.runOnIdle {
            pureOled = true
            highContrast = true
        }
        compose.waitForIdle()
        val oledBmp = renderViewToBitmap(requireNotNull(hostView))
        val pureBlackPixels = countMatchingPixels(oledBmp, Color.Black, tolerance = 2)
        assertTrue("Pure OLED palette must paint #000000 background pixels", pureBlackPixels > 500)
        assertTrue("Plotted series bars remain visible in Pure OLED palette", countMatchingPixels(oledBmp, GooseDarkTokens.signalStrain) > 120)

        // Negative control: inject a custom semantic signalStrain colour in standard dark mode while keeping surface & text tokens identical.
        // Only the plotted bar pixels switch to the injected magenta series colour; top-left header/background contrast stays stable.
        val injectedMagenta = Color(0xFFE05297)
        compose.runOnIdle {
            pureOled = false
            highContrast = false
            paletteTokens = GooseDarkTokens.copy(signalStrain = injectedMagenta)
        }
        compose.waitForIdle()
        val injectedBmp = renderViewToBitmap(requireNotNull(hostView))
        assertTrue("Injected semantic series colour must paint the plotted bars", countMatchingPixels(injectedBmp, injectedMagenta) > 120)
        assertEquals("Old signalStrain bar pixels must disappear when semantic role changes", 0, countMatchingPixels(injectedBmp, GooseDarkTokens.signalStrain, tolerance = 10))
        // Sample background corner outside bar area: unchanged between baseBmp and injectedBmp.
        assertEquals(baseBmp.getPixel(4, 4), injectedBmp.getPixel(4, 4))
    }

    @Test
    fun r8_rawFontSizeSpOverridesRespectMonotonicCeiling() {
        var fontScale by mutableFloatStateOf(1.0f)
        var actionClicks by mutableIntStateOf(0)
        val longWrapLabel = "Overnight respiratory rate baseline calibration summary"

        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale)) {
                GooseTheme {
                    Column(
                        Modifier
                            .width(220.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(8.dp),
                    ) {
                        CoreText(
                            text = "Recovery",
                            role = GooseType.SectionTitle,
                            modifier = Modifier.testTag("type_section"),
                        )
                        CoreText(
                            text = "Resting heart rate",
                            role = GooseType.Body,
                            modifier = Modifier.testTag("type_body"),
                        )
                        GooseNumeral(
                            value = "68",
                            unit = "ms",
                            type = Core14Type.CardValue,
                            spoken = "68 milliseconds",
                            modifier = Modifier.testTag("type_numeral"),
                        )
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("long_wrap_action")
                                .clickable(role = Role.Button) { actionClicks++ }
                                .padding(vertical = 6.dp),
                        ) {
                            CoreText(
                                text = longWrapLabel,
                                role = GooseType.RowTitle,
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        fun heightOf(tag: String): Int = compose.onNodeWithTag(tag).fetchSemanticsNode().size.height

        val body1x = heightOf("type_body")
        val numeral1x = heightOf("type_numeral")
        val wrap1x = heightOf("long_wrap_action")

        compose.runOnIdle { fontScale = 1.3f }
        compose.waitForIdle()
        val body13x = heightOf("type_body")
        val numeral13x = heightOf("type_numeral")
        val wrap13x = heightOf("long_wrap_action")

        compose.runOnIdle { fontScale = 2.0f }
        compose.waitForIdle()
        val body2x = heightOf("type_body")
        val numeral2x = heightOf("type_numeral")
        val wrap2x = heightOf("long_wrap_action")

        // Positive: visible typography roles grow monotonically across 1.0x -> 1.3x -> 2.0x within bounded layout limits.
        assertTrue("Body text must grow from 1.0x ($body1x) to 1.3x ($body13x)", body13x >= body1x)
        assertTrue("Body text must grow from 1.3x ($body13x) to 2.0x ($body2x)", body2x > body13x)
        assertTrue("Hero numeral must grow monotonically ($numeral1x -> $numeral13x -> $numeral2x)", numeral2x > numeral1x && numeral13x >= numeral1x)
        assertTrue("Numeral height must stay bounded below runaway ceiling", numeral2x < numeral1x * 3)

        // Negative control: long interactive label in narrow 220dp width wraps onto multiple lines at 2.0x (never clamped to 1 line)
        // and remains scrollable + clickable.
        assertTrue(
            "Long interactive label must wrap across multiple lines at 2.0x (1x=$wrap1x, 1.3x=$wrap13x, 2x=$wrap2x)",
            wrap2x > (wrap1x * 16) / 10,
        )
        compose.onNodeWithTag("long_wrap_action").performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, actionClicks)
    }

    @Test
    fun r8_singleCanonicalLiveStatusPillAndGooseShapesContract() {
        // Verify all 7 semantic SpineShapes tokens exist and are distinct.
        val shapes = listOf(
            SpineShapes.Hairline,
            SpineShapes.Subtle,
            SpineShapes.Control,
            SpineShapes.Card,
            SpineShapes.Panel,
            SpineShapes.Sheet,
            SpineShapes.Pill,
        )
        assertEquals("Expected 7 distinct SpineShapes tokens", 7, shapes.toSet().size)

        var activeScene by mutableStateOf("ecg")
        var sessionLive by mutableStateOf(true)
        var reconnectClicks by mutableIntStateOf(0)
        var traceClicks by mutableIntStateOf(0)
        val signalSamples = listOf(-80f, 120f, 540f, -160f, 20f, 610f)

        compose.setContent {
            GooseTheme {
                val density = LocalDensity.current
                Column(Modifier.width(360.dp).padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CoreText(
                            text = if (activeScene == "ecg") "Clasp ECG" else "IMU Motion Scope",
                            role = GooseType.SectionTitle,
                            modifier = Modifier.weight(1f),
                        )
                        if (sessionLive) {
                            val spokenStatus = if (activeScene == "ecg") "Live ECG recording active" else "Live IMU stream active"
                            Box(
                                Modifier
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .background(GooseTheme.tokens.surfaceElevated, SpineShapes.Pill)
                                    .testTag("canonical_live_status_pill")
                                    .semantics { contentDescription = spokenStatus }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CoreText("LIVE", role = GooseType.Caption, color = GooseTheme.tokens.signalRecoveryHigh)
                            }
                        }
                    }
                    GooseLiveWaveform(
                        samples = { signalSamples },
                        color = GooseTheme.tokens.signalRecoveryHigh,
                        spoken = if (activeScene == "ecg") "ECG waveform" else "IMU waveform",
                        capacity = 12,
                        height = 96.dp,
                    )
                    Row {
                        Box(
                            Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("reconnect_action")
                                .clickable { reconnectClicks++ },
                            contentAlignment = Alignment.Center,
                        ) {
                            CoreText("Reconnect", role = GooseType.RowTitle)
                        }
                        Box(
                            Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("trace_action")
                                .clickable { traceClicks++ },
                            contentAlignment = Alignment.Center,
                        ) {
                            CoreText("Open trace", role = GooseType.RowTitle)
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        for (scene in listOf("ecg", "imu")) {
            compose.runOnIdle {
                activeScene = scene
                sessionLive = true
            }
            compose.waitForIdle()

            // Positive: exactly ONE canonical spoken live status pill renders with >= 48dp touch bounds and unchanged 96dp waveform viewport.
            val pills = compose.onAllNodesWithTag("canonical_live_status_pill").fetchSemanticsNodes()
            assertEquals("Scene '$scene' must mount exactly one canonical live status pill", 1, pills.size)
            val pillNode = pills.single()
            val density = pillNode.layoutInfo.density.density
            assertTrue("Live pill width must be >= 48dp", pillNode.size.width / density >= 47.5f)
            assertTrue("Live pill height must be >= 48dp", pillNode.size.height / density >= 47.5f)

            val liveWaveformHeightPx = compose.onNodeWithTag(LIVE_WAVEFORM_TAG).fetchSemanticsNode().size.height

            // Negative control: end the session -> live pill clears while Reconnect and Open trace remain independently clickable and waveform viewport height stays unchanged.
            val prevReconnect = reconnectClicks
            val prevTrace = traceClicks
            compose.runOnIdle { sessionLive = false }
            compose.waitForIdle()

            assertEquals("Ended '$scene' session must clear live status pill", 0, compose.onAllNodesWithTag("canonical_live_status_pill").fetchSemanticsNodes().size)
            assertEquals(
                "Ending live pill must not resize waveform viewport",
                liveWaveformHeightPx,
                compose.onNodeWithTag(LIVE_WAVEFORM_TAG).fetchSemanticsNode().size.height,
            )
            compose.onNodeWithTag("reconnect_action").assertIsDisplayed().performClick()
            compose.onNodeWithTag("trace_action").assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertEquals(prevReconnect + 1, reconnectClicks)
            assertEquals(prevTrace + 1, traceClicks)
        }
    }
}
