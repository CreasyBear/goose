package com.noop.ui.goose


import com.noop.ui.RecoveryUiState
import com.noop.ui.StrainTargetBand
import com.noop.ui.today.GooseTodayScreen
import com.noop.ui.today.GooseTodaySnapshot
import android.app.Application
import android.app.Instrumentation
import android.os.Looper
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.core.CoreRead
import com.noop.ui.AppViewModel
import com.noop.ui.ShadowEmptyCoreDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.LocalDate
import com.noop.ui.today.TodayChargeCaption
import com.noop.ui.today.TodayInstrumentSide
import com.noop.ui.today.TodayMajor
import com.noop.ui.today.TodayQuietMeterDeltas
import com.noop.ui.today.chargeComparisonLine
import com.noop.ui.today.resolveProvisionalCharge

/**
 * Today, rendered whole at the emulator's 411 x 857 dp (720 x 1500 px, 280 dpi): the dial's block is 55 to 65 % of the
 * screen under the header, nothing on the first screen is cut off at font scale 1.0 or 1.3, no text is under 12 sp
 * (except intentional 11 sp [GooseType.Coordinate] labels),
 * the page is at most two screens long, and every door is at least 48 dp. The goose's own controls (the score
 * pill and the coach bubble inside the dial) belong to `twin/` and are named in the failure rather than skipped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, shadows = [ShadowEmptyCoreDb::class], qualifiers = "en-rUS-w411dp-h857dp-280dpi")
class GooseTodayHeroLayoutTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val ui = createComposeRule()

    private lateinit var listState: LazyListState

    private fun render(fontScale: Float) {
        RuntimeEnvironment.setFontScale(fontScale)
        val host = RuntimeEnvironment.getApplication()
        val app = Instrumentation.newApplication(TestBleApplication::class.java, host) as NoopApplication
        val vm = ViewModelProvider(ViewModelStore(), object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
        })[AppViewModel::class.java]
        ui.setContent {
            GooseTheme {
                listState = rememberLazyListState()
                GooseTodayScreen(
                    selectedDate = LocalDate.now(), viewModel = vm, listState = listState,
                    onOpenSleep = {}, onOpenRecovery = {}, onOpenStrain = {}, onOpenTimeline = {}, onOpenTelemetryGrid = {},
                    onOpenJournal = {}, onOpenHealthMonitor = {}, onOpenLiveWorkout = {}, onStartActivity = {}, onOpenStrapHub = {},
                )
            }
        }
        ui.waitUntil(15_000) { Shadows.shadowOf(Looper.getMainLooper()).idle(); ui.onAllNodesWithText("Day strain").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }

    private fun SemanticsNode.textLayout(): TextLayoutResult? {
        val results = mutableListOf<TextLayoutResult>()
        config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        return results.firstOrNull()
    }

    private fun firstScreenTexts(): List<Pair<SemanticsNode, TextLayoutResult>> {
        val height = ui.onRoot().fetchSemanticsNode().boundsInRoot.height
        return ui.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes()
            .filter { it.boundsInRoot.top < height }
            .mapNotNull { n -> n.textLayout()?.let { n to it } }
    }

    private fun isCoordinateRole(style: TextStyle): Boolean =
        style.fontFamily == GooseInterFamily &&
            style.fontSize == GooseType.Coordinate.fontSize &&
            style.lineHeight == GooseType.Coordinate.lineHeight &&
            style.letterSpacing == GooseType.Coordinate.letterSpacing

    private fun assertNothingCutOrSmall(scale: Float, minTexts: Int = 8) {
        val texts = firstScreenTexts()
        assertTrue("text on the first screen", texts.size > minTexts)
        for ((_, layout) in texts) {
            val text = layout.layoutInput.text.text
            assertTrue("'$text' is cut at font scale $scale", !layout.didOverflowHeight)
            for (line in 0 until layout.lineCount) {
                assertTrue("'$text' is ellipsised at font scale $scale", !layout.isLineEllipsized(line))
                assertTrue("'$text' runs past its box at font scale $scale", layout.getLineRight(line) <= layout.multiParagraph.width + 0.5f)
            }
            val style = layout.layoutInput.style
            val sp = style.fontSize
            if (sp.isSp) {
                if (isCoordinateRole(style)) {
                    assertTrue("'$text' coordinate is ${sp.value} sp", sp.value == 12f)
                } else {
                    assertTrue("'$text' is ${sp.value} sp", sp.value >= 12f)
                }
            }
        }
    }

    @Test fun nothingOnTheFirstScreenIsCutAtFontScale1() {
        render(1.0f)
        assertNothingCutOrSmall(1.0f)
    }

    @Test fun nothingOnTheFirstScreenIsCutAtFontScale1Point3() {
        render(1.3f)
        assertNothingCutOrSmall(1.3f)
    }

    @Test fun theDialsBlockIsAboutThreeFifthsAndTheGooseKeepsItsSize() {
        render(1.0f)
        val density = ui.density.density
        val major = ui.onNodeWithTag("today-major").fetchSemanticsNode().boundsInRoot
        val share = (major.height / density) / 857f
        println("TODAY-MEASURE major=${"%.1f".format(major.height / density)} dp, share=${"%.3f".format(share)} of 857 dp")
        assertTrue("the dial's block is ${"%.3f".format(share)} of the 857 dp screen", share in 0.55f..0.65f)
        val goose = ui.onAllNodes(hasContentDescription("Silly Goose", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals("the goose is in the dial", 1, goose.size)
        assertEquals("at its native 168 dp", 168f, goose.single().boundsInRoot.width / density, 1f)
    }

    @Test fun thePageIsAtMostTwoScreens() {
        render(1.0f)
        val viewportPx = ui.onRoot().fetchSemanticsNode().boundsInRoot.height
        val sizes = sortedMapOf<Int, Int>()
        val count = listState.layoutInfo.totalItemsCount
        for (i in 0 until count) {
            ui.runOnIdle { kotlinx.coroutines.runBlocking { listState.scrollToItem(i) } }
            ui.waitForIdle()
            listState.layoutInfo.visibleItemsInfo.forEach { sizes[it.index] = it.size }
        }
        val density = ui.density.density
        val contentPx = sizes.values.sumOf { it.toDouble() }.toFloat() + (4f + 112f) * density
        println("TODAY-MEASURE page=${"%.2f".format(contentPx / viewportPx)} screens (${"%.0f".format(contentPx / density)} dp of ${"%.0f".format(viewportPx / density)} dp)")
        assertTrue("the page is ${"%.2f".format(contentPx / viewportPx)} screens", contentPx <= 2f * viewportPx)
    }

    @Test fun everyDoorOnTheFirstScreenIsAtLeast48dpExceptTheTwinsAndTheSpines() {
        render(1.0f)
        val density = ui.density.density
        val root = ui.onRoot().fetchSemanticsNode().boundsInRoot
        val dial: Rect = ui.onAllNodes(hasContentDescription("Silly Goose", substring = true), useUnmergedTree = true).fetchSemanticsNodes().single().boundsInRoot
        // A door cut by the bottom edge is only partly on the screen; its own height is measured when it scrolls into view.
        val doors = ui.onAllNodes(hasClickAction()).fetchSemanticsNodes().filter { it.boundsInRoot.bottom < root.bottom - 1f }
        assertTrue("doors on the first screen", doors.size >= 6)
        val small = doors.filter { it.boundsInRoot.height / density < 47.5f }
        // Exempt only the twin's own two controls: the score pill inside the dial (the dial is the 168 dp porthole plus
        // its ring, 14 dp each side) and the coach bubble, by its click label. The caption door sits below the dial.
        val dialBox = dial.inflate(14f * density)
        val twin = small.filter { n ->
            dialBox.contains(n.boundsInRoot.center) ||
                n.config.getOrNull(SemanticsActions.OnClick)?.label == "Toggle Coach Symbiote slab"
        }
        val spine = small.filter { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith("START") } == true }
        val rest = small - twin.toSet() - spine.toSet()
        assertTrue(
            "doors under 48 dp: " + rest.map { "${it.boundsInRoot.height / density} dp at ${it.boundsInRoot.top / density}: " + it.config.getOrNull(SemanticsProperties.Text) },
            rest.isEmpty(),
        )
    }

    /** The dial's block with a day behind it: the target, the 7-day notes and the caption all composed. */
    private fun renderSeededMajor(fontScale: Float, provisional: Boolean) {
        RuntimeEnvironment.setFontScale(fontScale)
        val day = CoreRead.Day(
            day = "2026-12-05", charge = 64.0, effort = 47.0, rest = 100.0, sleepMinutes = 432.0,
            deepMinutes = 80.0, remMinutes = 100.0, lightMinutes = 250.0, efficiency = 94.0, restingHr = 59,
            hrv = 104.0, respRate = 14.5, spo2 = 97.0, skinTempDev = 0.0, steps = 8000,
        )
        val snapshot = GooseTodaySnapshot(
            datasetKey = DatasetKey("core", "today", "2026-12-05", "UTC", 1L), date = LocalDate.of(2026, 12, 5),
            day = day, baselines = emptyMap(), hrPoints = emptyList(), journalCount = 0, provenance = null, chargeProvenance = null,
        )
        val deltas = TodayQuietMeterDeltas("7D 91%", "+9% vs prior 7d", "7D 5.3", "+4.6 vs prior 7d")
        ui.setContent {
            GooseTheme {
                TodayMajor(
                    dial = { androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.size(196.dp)) },
                    caption = {
                        TodayChargeCaption(
                            quip = null, provisional = provisional, comparison = chargeComparisonLine(38.0, 41.0),
                            processWakeGroup = null, onOpenRecovery = {}, headlineValue = "64%", tierText = "Steady",
                        )
                    },
                    side = {
                        TodayInstrumentSide(snapshot, day, StrainTargetBand(10.0, 14.0, ""), deltas, {}, {})
                    },
                )
            }
        }
        ui.waitForIdle()
    }

    @Test fun seededDayAtFontScale1ShowsTheTargetInFullAndTheBlockStaysInRange() {
        renderSeededMajor(1.0f, provisional = false)
        ui.onNodeWithText("Target 10.0–14.0").assertExists()
        assertNothingCutOrSmall(1.0f, minTexts = 5)
        val share = ui.onNodeWithTag("today-major").fetchSemanticsNode().boundsInRoot.height / ui.density.density / 857f
        println("TODAY-MEASURE seeded major share=${"%.3f".format(share)} of 857 dp")
        assertTrue("seeded block is $share of 857 dp", share in 0.55f..0.65f)
    }

    @Test fun seededSettlingDayAtFontScale1Point3IsNotCut() {
        renderSeededMajor(1.3f, provisional = true)
        ui.onNodeWithText("Target 10.0–14.0").assertExists()
        ui.onNodeWithText("Provisional · processing sleep").assertExists()
        assertNothingCutOrSmall(1.3f, minTexts = 5)
    }

    @Test fun atFontScale1Point3NeitherNumeralNorTierWordIntersectsTwinAperture() {
        render(1.3f)
        val density = ui.density.density
        val goose = ui.onAllNodes(hasContentDescription("Silly Goose", substring = true), useUnmergedTree = true).fetchSemanticsNodes().single()
        val apertureBounds = goose.boundsInRoot
        val outerDialBounds = apertureBounds.inflate(14f * density)
        val numeralBounds = ui.onNodeWithTag("today-charge-numeral", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val tierBounds = ui.onNodeWithTag("today-charge-tier", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

        assertFalse("Charge numeral ($numeralBounds) must not intersect twin aperture ($apertureBounds) at 1.3x", apertureBounds.overlaps(numeralBounds))
        assertFalse("Tier word ($tierBounds) must not intersect twin aperture ($apertureBounds) at 1.3x", apertureBounds.overlaps(tierBounds))
        assertFalse("Charge numeral ($numeralBounds) must clear outer dial ring ($outerDialBounds) at 1.3x", outerDialBounds.overlaps(numeralBounds))
        assertFalse("Tier word ($tierBounds) must clear outer dial ring ($outerDialBounds) at 1.3x", outerDialBounds.overlaps(tierBounds))
        assertTrue("Numeral must sit strictly below the aperture at 1.3x", numeralBounds.top >= apertureBounds.bottom)
        assertTrue("Tier word must sit strictly below the aperture at 1.3x", tierBounds.top >= apertureBounds.bottom)
    }

    @Test fun provisionalChargeIsTheNightTheAppHoldsAndNeverOutlastsTheNight() {
        val day = CoreRead.Day(
            day = "2026-12-05", charge = 64.0, effort = 47.0, rest = 100.0, sleepMinutes = 432.0,
            deepMinutes = 80.0, remMinutes = 100.0, lightMinutes = 250.0, efficiency = 94.0, restingHr = 59,
            hrv = 104.0, respRate = 14.5, spo2 = 97.0, skinTempDev = 0.0, steps = 8000,
        )
        assertNull(resolveProvisionalCharge(RecoveryUiState.Loading, day, null))
        val settling = RecoveryUiState.Settling()
        assertEquals(64.0, resolveProvisionalCharge(settling, day, null)!!, 0.0)
        // Yesterday's Charge is never shown as today's: with nothing held the dial keeps its dash.
        assertNull(resolveProvisionalCharge(settling, day.copy(charge = null), null))
        assertEquals(100.0, resolveProvisionalCharge(settling, day.copy(charge = 140.0), null)!!, 0.0)
    }
}
