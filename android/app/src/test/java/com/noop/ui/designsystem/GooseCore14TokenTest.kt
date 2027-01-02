package com.noop.ui.designsystem

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.noop.TestBleApplication
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.domain.logicalDayNow
import com.noop.ui.capture.GooseCaptureDeck
import com.noop.ui.cutsText
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePage
import com.noop.ui.designsystem.components.GooseText
import java.time.ZoneOffset
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class)
class GooseCore14TokenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @After fun resetScale() = RuntimeEnvironment.setFontScale(1f)

    private fun checkTextLayout(label: String, scale: Float) {
        val results = mutableListOf<TextLayoutResult>()
        val node = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(results)) }
        val layout = results.single()
        assertEquals(scale, layout.layoutInput.density.fontScale, 0.01f)
        // Semantics may rebuild a paragraph at the parent's width. Check the lines and the visible text box.
        val visible = node.fetchSemanticsNode().boundsInRoot
        val details = "'$label' at $scale in ${layout.size}, visible=$visible, constraints=${layout.layoutInput.constraints}, " +
            "paragraph=${layout.multiParagraph.width}, advances=${(0 until layout.lineCount).map { layout.multiParagraph.getLineWidth(it) }}"
        assertFalse(details, layout.cutsText())
        assertEquals(details, layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertTrue(details, visible.width + 0.5f >= layout.size.width && visible.height + 0.5f >= layout.size.height)
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xhdpi")
    fun quickLogKeepsTheDoseAndActionReachableAtDoubleType() {
        RuntimeEnvironment.setFontScale(2f)
        FakeCoreBiohackSeam.install()
        try {
            var commits = 0
            compose.setContent {
                GooseTheme {
                    GooseCaptureDeck(
                        selectedDate = logicalDayNow(ZoneOffset.UTC),
                        initialCompoundId = "caffeine",
                        isSample = true,
                        zone = ZoneOffset.UTC,
                        onDismiss = {},
                        onCommitted = { commits++ },
                    )
                }
            }
            compose.onNodeWithTag("log.amount").performScrollTo().performTextReplacement("100")
            val action = compose.onNodeWithText("Log 100 mg").assertIsEnabled().assertIsDisplayed()
            checkTextLayout("Log 100 mg", 2f)
            val bounds = action.getUnclippedBoundsInRoot()
            assertTrue(bounds.bottom - bounds.top >= 48.dp)
            val add = compose.onNodeWithText("Add to stack").assertIsEnabled().assertIsDisplayed()
            checkTextLayout("Add to stack", 2f)
            val addBounds = add.getUnclippedBoundsInRoot()
            assertTrue(addBounds.bottom - addBounds.top >= 48.dp)
            assertTrue("Both actions must fit without overlap", bounds.bottom <= addBounds.top || addBounds.right <= bounds.left)
            compose.onNodeWithText("Note and more").performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithText("Release").performScrollTo().assertIsDisplayed()
            compose.onNode(hasContentDescription("Back")).performClick()
            compose.onNodeWithText("Log 100 mg").assertIsEnabled().assertIsDisplayed()
            assertEquals(0, commits)
        } finally {
            FakeCoreBiohackSeam.uninstall()
        }
    }

    @Test
    fun colorsAndHighContrastMatchCore14() {
        val tokens = GooseDarkTokens
        assertEquals("coreRimTop", 0x2AFFFFFF.toInt(), tokens.coreRimTop.toArgb())
        assertEquals("coreRimBottom", 0x14FFFFFF.toInt(), tokens.coreRimBottom.toArgb())
        assertEquals("coreRimStrong", 0x66FFFFFF.toInt(), tokens.coreRimStrong.toArgb())
        assertEquals("coreRimOrb", 0x28FFFFFF.toInt(), tokens.coreRimOrb.toArgb())
        assertEquals("coreGlass", 0xFF141923.toInt(), tokens.coreGlass.toArgb())
        assertEquals("coreField", 0xFF0C1017.toInt(), tokens.coreField.toArgb())
        assertEquals("coreRecess", 0xFF040507.toInt(), tokens.coreRecess.toArgb())
        assertEquals("coreTitleTail", 0xFF8C96A8.toInt(), tokens.coreTitleTail.toArgb())
        assertEquals("coreMeta", 0xFFA6B0C1.toInt(), tokens.coreMeta.toArgb())
        assertEquals("coreMark", 0xFF8591A4.toInt(), tokens.coreMark.toArgb())
        assertEquals("coreNeedle", 0xFFFF453A.toInt(), tokens.coreNeedle.toArgb())
        assertEquals("coreVeil", 0x66030406.toInt(), tokens.coreVeil.toArgb())
        assertEquals("coreScrim", 0x9E030406.toInt(), tokens.coreScrim.toArgb())
        assertEquals("coreSwitchWell", 0xFF252D3B.toInt(), tokens.coreSwitchWell.toArgb())
        assertEquals("coreBadge", 0xFF193531.toInt(), tokens.coreBadge.toArgb())
        assertEquals("coreIndex", 0xFFFFDA69.toInt(), tokens.coreIndex.toArgb())
        assertEquals("coreFocus", 0xFF6CCBE0.toInt(), tokens.coreFocus.toArgb())
        assertEquals("coreDanger", 0xFFF27FA3.toInt(), tokens.coreDanger.toArgb())
        assertEquals("coreDivider", 0x19FFFFFF.toInt(), tokens.coreDivider.toArgb())

        assertEquals(tokens.borderGraticuleFaint, tokens.coreDivider)
        for (pureOled in listOf(false, true)) {
            val base = resolveGooseTokens(tokens, pureOled = pureOled)
            val contrast = resolveGooseTokens(tokens, pureOled = pureOled, highContrast = true)
            assertEquals("coreRimTop", 0x66FFFFFF.toInt(), contrast.coreRimTop.toArgb())
            assertEquals("coreRimBottom", 0x66FFFFFF.toInt(), contrast.coreRimBottom.toArgb())
            assertEquals("coreRimOrb", 0x66FFFFFF.toInt(), contrast.coreRimOrb.toArgb())
            assertEquals("coreTitleTail", 0xFFC0C4CB.toInt(), contrast.coreTitleTail.toArgb())
            assertEquals("coreMeta", 0xFFD3DCE8.toInt(), contrast.coreMeta.toArgb())
            assertEquals("coreMark", 0xFFD9DEE9.toInt(), contrast.coreMark.toArgb())
            assertEquals(base.surfaceCanvas, contrast.surfaceCanvas)
            assertEquals(base.coreScrim, contrast.coreScrim)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xhdpi")
    fun spacingRadiusAndMotionMatchCore14() {
        var viewportWidth by mutableStateOf(360.dp)
        var deckOpen by mutableStateOf(true)
        var backgroundRoute by mutableStateOf("Today · 2026-12-16")
        var draftSummary by mutableStateOf("Magnesium glycinate · 200 mg before sleep")
        var commits = 0

        val capture: @Composable () -> Unit = {
            GooseTheme {
                GooseText(backgroundRoute, GooseType.RowTitle, modifier = Modifier.testTag("bg_route"))
                if (deckOpen) {
                    GooseCapturePage(
                        title = "Log dose",
                        dismiss = { deckOpen = false },
                        modifier = Modifier.padding(horizontal = (360.dp - viewportWidth) / 2).testTag("capture_viewport"),
                        settings = {
                            GooseText(draftSummary, GooseType.Body, modifier = Modifier.testTag("capture_draft"))
                        },
                        footer = {
                            GooseButton(
                                action = GooseAction("Save dose", enabled = true) { commits += 1 },
                                kind = GooseButtonKind.Main,
                                modifier = Modifier.testTag("capture_primary_cta"),
                            )
                        },
                    )
                }
            }
        }
        // A device font change can recreate the Activity. Keep the draft and route above
        // the host and attach to the current Activity before opening the Dialog.
        fun attachCapture() {
            compose.activityRule.scenario.onActivity { activity -> activity.setContent(content = capture) }
            compose.waitForIdle()
        }
        attachCapture()

        // Positive: at baseline and 2.0x font scale, primary CTA meets >= 48dp interactive bounds,
        // text expands without loss, and closing/reopening preserves both draft and background route.
        val ctaBounds1x = compose.onNodeWithTag("capture_primary_cta").getUnclippedBoundsInRoot()
        val draftBounds1x = compose.onNodeWithTag("capture_draft").getUnclippedBoundsInRoot()
        assertTrue("Primary capture CTA must be >= 48dp tall", (ctaBounds1x.bottom - ctaBounds1x.top) >= 48.dp)

        checkTextLayout(draftSummary, 1f)
        checkTextLayout("Save dose", 1f)
        compose.onNode(hasContentDescription("Close")).performClick()
        compose.onNodeWithTag("capture_draft").assertDoesNotExist()
        compose.onNodeWithText(backgroundRoute).assertIsDisplayed()
        RuntimeEnvironment.setFontScale(2f)
        attachCapture()
        compose.onNodeWithText(backgroundRoute).assertIsDisplayed()
        compose.runOnIdle { deckOpen = true }
        compose.waitForIdle()
        checkTextLayout(draftSummary, 2f)
        checkTextLayout("Save dose", 2f)
        val ctaBounds2x = compose.onNodeWithTag("capture_primary_cta").getUnclippedBoundsInRoot()
        val draftBounds2x = compose.onNodeWithTag("capture_draft").getUnclippedBoundsInRoot()
        assertTrue("Primary capture CTA stays >= 48dp at 2.0x fontScale", (ctaBounds2x.bottom - ctaBounds2x.top) >= 48.dp)
        assertTrue("Draft copy expands cleanly at 2.0x fontScale", (draftBounds2x.bottom - draftBounds2x.top) > (draftBounds1x.bottom - draftBounds1x.top))

        compose.onNode(hasContentDescription("Close")).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("capture_draft").assertDoesNotExist()
        compose.onNodeWithText("Today · 2026-12-16").assertIsDisplayed()
        compose.runOnIdle { deckOpen = true }
        compose.waitForIdle()
        compose.onNodeWithText(draftSummary).assertIsDisplayed()
        compose.onNodeWithTag("capture_primary_cta").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, commits)

        // Negative control: narrow device width + reduced motion independently.
        // Long copy remains usable/reachable and reduced motion collapses motion duration/springs without losing state.
        compose.runOnIdle { viewportWidth = 280.dp }
        compose.waitForIdle()
        val viewport = compose.onNodeWithTag("capture_viewport").getUnclippedBoundsInRoot()
        assertEquals(280.dp, viewport.right - viewport.left)
        checkTextLayout(draftSummary, 2f)
        checkTextLayout("Save dose", 2f)
        compose.onNodeWithText(draftSummary).assertIsDisplayed()
        compose.onNodeWithTag("capture_primary_cta").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(2, commits)

        val animatedDeck = GooseMotion.resolve(Level.L2_5, reduced = false, progress = 0.5f)
        val reducedDeck = GooseMotion.resolve(Level.L2_5, reduced = true, progress = 0.5f)
        assertEquals(240, animatedDeck.durationMs)
        assertFalse(animatedDeck.complete)
        assertEquals(0, reducedDeck.durationMs)
        assertNull(reducedDeck.stiffness)
        assertTrue("Reduced motion must skip intermediate animation frames immediately", reducedDeck.complete)
        val easing = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)
        assertEquals(easing.transform(0.5f), GooseMotion.coreDeck.easing.transform(0.5f), 1e-6f)
    }

    @Test
    fun allEighteenContrastPairsMeetTheirFloors() {
        val tokens = GooseDarkTokens
        val contrast = resolveGooseTokens(tokens, highContrast = true)
        val oled = resolveGooseTokens(tokens, pureOled = true)
        val lavenderPeak = composite(tokens.signalSleep, tokens.surfaceSlab, GooseMotion.coreActiveAlpha.toDouble())
        val heroPeak = composite(tokens.signalRecoveryHigh, tokens.surfaceInstrument, GooseMotion.coreHeroAlpha.toDouble())
        assertEquals(0xFF252A3A.toInt(), lavenderPeak.toArgb())
        assertEquals(0xFF1E3931.toInt(), heroPeak.toArgb())

        val pairs = listOf(
            ContrastPair("Primary / elevated", tokens.contentPrimary, tokens.surfaceElevated, 4.5),
            ContrastPair("Title tail / elevated", tokens.coreTitleTail, tokens.surfaceElevated, 4.5),
            ContrastPair("Title tail / lavender peak", tokens.coreTitleTail, lavenderPeak, 4.5),
            ContrastPair("Meta / hero peak", tokens.coreMeta, heroPeak, 4.5),
            ContrastPair("High contrast tail / slab", contrast.coreTitleTail, tokens.surfaceSlab, 4.5),
            ContrastPair("Matrix / OLED", tokens.contentPrimary, oled.surfaceCanvas, 4.5),
            ContrastPair("Glass ink / glass", tokens.contentPrimary, tokens.coreGlass, 4.5),
            ContrastPair("Primary ink / CTA", tokens.surfaceInstrument, tokens.surfaceActionPrimary, 4.5),
            ContrastPair("Error / elevated", tokens.coreDanger, tokens.surfaceElevated, 4.5),
            ContrastPair("Destructive ink", tokens.surfaceInstrument, tokens.coreDanger, 4.5),
            ContrastPair("Switch on", tokens.surfaceInstrument, tokens.signalRecoveryHigh, 8.0),
            ContrastPair("Switch off", tokens.contentPrimary, tokens.coreSwitchWell, 8.0),
            ContrastPair("Needle / recess", tokens.coreNeedle, tokens.coreRecess, 3.0),
            ContrastPair("Needle / elevated", tokens.coreNeedle, tokens.surfaceElevated, 3.0),
            ContrastPair("Index / slab", tokens.coreIndex, tokens.surfaceSlab, 3.0),
            ContrastPair("Selection / elevated", tokens.coreMark, tokens.surfaceElevated, 3.0),
            ContrastPair("Focus / field", tokens.coreFocus, tokens.coreField, 3.0),
            ContrastPair("LED / slab", tokens.signalRecoveryHigh, tokens.surfaceSlab, 3.0),
        )
        assertEquals(18, pairs.size)
        for (pair in pairs) {
            assertTrue("${pair.name}: ${pair.ratio} < ${pair.floor}", pair.passes())
        }
    }

    @Test
    fun contrastCheckerRejectsSyntheticLowContrastText() {
        val pair = ContrastPair("Low-contrast text", Color(0xFF5E6673), GooseDarkTokens.surfaceElevated, 4.5)
        assertEquals(2.95, pair.ratio, 0.005)
        assertFalse(pair.passes())
    }

    private data class ContrastPair(val name: String, val foreground: Color, val ground: Color, val floor: Double) {
        val ratio: Double
            get() {
                val a = luminance(foreground)
                val b = luminance(ground)
                return (max(a, b) + 0.05) / (min(a, b) + 0.05)
            }

        fun passes() = ratio >= floor
    }
}

private fun luminance(color: Color): Double {
    fun linear(channel: Int): Double {
        val srgb = channel / 255.0
        return if (srgb <= 0.04045) srgb / 12.92 else ((srgb + 0.055) / 1.055).pow(2.4)
    }
    val argb = color.toArgb()
    return 0.2126 * linear((argb ushr 16) and 0xFF) +
        0.7152 * linear((argb ushr 8) and 0xFF) +
        0.0722 * linear(argb and 0xFF)
}

private fun composite(wash: Color, ground: Color, alpha: Double): Color {
    val fg = wash.toArgb()
    val bg = ground.toArgb()
    fun channel(shift: Int): Int {
        val foreground = (fg ushr shift) and 0xFF
        val background = (bg ushr shift) and 0xFF
        return (foreground * alpha + background * (1.0 - alpha)).roundToInt()
    }
    return Color(red = channel(16), green = channel(8), blue = channel(0))
}
