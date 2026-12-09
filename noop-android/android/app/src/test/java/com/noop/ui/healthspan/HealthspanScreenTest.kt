package com.noop.ui.healthspan

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import com.noop.core.CoreAgeLess
import com.noop.ui.designsystem.MAJOR_PLOT_TAG
import com.noop.core.CoreRhythmAge
import com.noop.core.HealthspanFixtures
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.goals.assertNoTextCut
import com.noop.ui.trends.GooseMetricKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Healthspan page renders the core's numbers verbatim, says why a number is missing instead of inventing one,
 * speaks without engine words, and fits a 360 dp phone at font scale 1.3 with no text cut to an ellipsis.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w360dp-h800dp")
class HealthspanScreenTest {
    @get:Rule val compose = createComposeRule()

    private val opened = mutableListOf<Pair<GooseMetricKey, GooseChartRange>>()
    private var retries = 0
    private val nb = '\u00A0'

    private var data by mutableStateOf<HealthspanData?>(null)
    private var started = false

    /** Shows the page for these core answers at 1.3x; a second call swaps the answers on the same page. */
    private fun show(ageless: String?, rhythm: String?, loaded: Boolean = true) {
        data = if (!loaded) null else HealthspanData(ageless?.let { CoreAgeLess.parse(it) }, rhythm?.let { CoreRhythmAge.parse(it) })
        if (!started) {
            started = true
            compose.setContent {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                    GooseTheme {
                        // Keyed by the answers, so each state starts unscrolled and unselected like a fresh page.
                        key(data) { HealthspanContent(data = data, onBack = {}, onOpenMetric = { k, r -> opened += k to r }, onRetry = { retries++ }) }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    /** A lazy row is composed only once scrolled to: bring [text] into the list's window first. */
    private fun shown(text: String): SemanticsNodeInteraction {
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText(text))
        return compose.onNodeWithText(text)
    }

    private fun texts(): List<String> =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { n -> n.config[SemanticsProperties.Text].map { it.text } }


    @Test
    fun theMajorCarriesTheCoresAgeActualAgeDeltaAndCoverage() {
        show(HealthspanFixtures.AGELESS, HealthspanFixtures.RHYTHM_READING)
        compose.onNodeWithText("HEALTHSPAN AGE").assertExists()
        compose.onNodeWithContentDescription("41.2").assertExists()
        compose.onNodeWithText("PROVISIONAL").assertExists()
        compose.onNodeWithText("actual${nb}44.0").assertExists()
        compose.onNodeWithText("2.8${nb}y younger than your age").assertExists()
        compose.onNodeWithText("Week ending Dec 6").assertExists()
        compose.onNodeWithText("Provisional · 120${nb}of${nb}182${nb}nights · modelled on this phone").assertExists()
        // The readout at rest names the latest week; the age line is keyed.
        compose.onNodeWithText("LATEST · WEEK ENDING DEC 6").assertExists()
        compose.onAllNodesWithText("Line healthspan age · dashed actual age", substring = true).onFirst().assertExists()
    }

    @Test
    fun noEngineWordsAndTheNarrativeIsCut() {
        show(HealthspanFixtures.AGELESS, HealthspanFixtures.RHYTHM_READING)
        shown("Busiest")
        val all = texts().joinToString("\n")
        listOf("scrubbed", "core", "priced", "Where you stand", "PACE OF AGING ·", "ageing").forEach {
            assertTrue("\"$it\" in\n$all", !all.contains(it, ignoreCase = true))
        }
    }

    @Test
    fun paceOfAgingShowsTheEnginesPaceClassWindowAndProjection() {
        show(HealthspanFixtures.AGELESS, null)
        shown("PACE OF AGING").assertExists()
        compose.onNodeWithText("0.82× · Slowing").assertExists()
        shown("Pace window · last 30${nb}days").assertExists()
        shown("41.6${nb}y").assertExists()
        shown("Left slower than the calendar · right faster · shaded band: steady, 0.95–1.05×").assertExists()
    }

    @Test
    fun driversShowTheTopFiveThenAllWithLeversAndTrendsLinks() {
        show(HealthspanFixtures.AGELESS, null)
        shown("DRIVERS · 9 MEASURES").assertExists()
        shown("Sleep duration").assertExists()
        compose.onNodeWithText("Resting heart rate").assertDoesNotExist()
        compose.onNodeWithText("All 9$nb›").performClick()
        compose.waitForIdle()
        shown("If 55${nb}bpm → 52${nb}bpm").assertExists()
        shown("Resting heart rate").performClick()
        assertEquals(listOf(GooseMetricKey.RestingHr to GooseChartRange.D90), opened)
        // VO₂max has no Trends history: the row does not pretend to open one.
        shown("VO₂max").performClick()
        assertEquals(1, opened.size)
        shown("not measured yet").assertExists()
    }

    @Test
    fun rhythmShowsTheBusiestAndQuietestHoursOfTheEnginesCurve() {
        assertEquals(23 to 0, busiestAndQuietest((0 until 24).map { if (it == 3) null else 10.5 + it }))
        assertEquals(null, busiestAndQuietest(listOf(null, null)))
        show(HealthspanFixtures.AGELESS, HealthspanFixtures.RHYTHM_READING)
        shown("Busiest").assertExists()
        shown("Quietest").assertExists()
        shown("Rhythm advance").assertExists()
        shown("+1.2${nb}y").assertExists()
        shown("2${nb}days").assertExists()
    }

    @Test
    fun theAgeLineIsPlacedByDateAndBreaksAtASkippedWeek() {
        val weeks = CoreAgeLess.parse(HealthspanFixtures.AGELESS_26W)!!.weeks
        val slots = ageSlots(weeks)
        assertEquals("25 priced weeks and one empty slot", 26, slots.size)
        // The 14th week (Sun 13 Sep) was not priced: its slot carries no week, so the line has no point there.
        val gap = slots.single { it.week == null }
        assertEquals(java.time.LocalDate.of(2026, 9, 13), gap.day)
        assertEquals(13, slots.indexOf(gap))
        assertEquals(weeks.map { it.day }, slots.mapNotNull { it.week?.day })
        val xs = slotX(slots)
        assertEquals(0.0, xs.first(), 1e-9)
        assertEquals(1.0, xs.last(), 1e-9)
        val steps = xs.zipWithNext { a, b -> b - a }
        assertEquals("every slot is one week apart by date", steps.min(), steps.max(), 1e-9)
        val contiguous = weeks.drop(13)
        assertEquals("no slot is added where no week is missing", contiguous.size, ageSlots(contiguous).size)
        assertEquals(12, windowWeeks(weeks, "12").size)
        assertEquals(25, windowWeeks(weeks, "26").size)
        assertEquals(25, windowWeeks(weeks, "all").size)
    }

    @Test
    fun selectingTheUnpricedWeekShowsThatWeekNotTheLatestOne() {
        show(HealthspanFixtures.AGELESS_26W, null)
        compose.onNode(hasText("26 weeks") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)).performClick()
        compose.waitForIdle()
        // Tap across the plot until the 14th slot (Sun 13 Sep, the week the core left out) is pinned.
        val plot = compose.onNodeWithTag(MAJOR_PLOT_TAG)
        val width = plot.fetchSemanticsNode().size.width
        val gapSubtitle = "Selected · week ending Sep 13"
        val hit = (0 until width step 2).firstOrNull { x ->
            plot.performTouchInput { click(Offset(x.toFloat(), centerY)) }
            compose.waitForIdle()
            compose.onAllNodesWithText(gapSubtitle).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue("the unpriced week can be selected", hit != null)
        compose.onAllNodesWithText(gapSubtitle).onFirst().assertExists()
        compose.onNode(androidx.compose.ui.test.hasText("—") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag(com.noop.ui.designsystem.MAJOR_HEADLINE_TAG)), useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("41.2").assertDoesNotExist()
        compose.onNodeWithText("Not enough data to model this week").assertExists()
        val all = texts()
        assertTrue(all.none { it.startsWith("Building") || it.startsWith("Not enough steady data") })
        assertTrue("no latest-week figures beside the gap", all.none { it == "MODELLED" || it.startsWith("actual") })
        compose.assertNoTextCut()
        // Latest › puts the latest week back on the major and in the subtitle.
        compose.onNodeWithText("Latest ›").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Week ending Dec 6").assertExists()
        compose.onNodeWithContentDescription("41.2").assertExists()
    }

    @Test
    fun aDeltaThatRoundsToZeroIsNeverSigned() {
        assertEquals(0, HealthspanCopy.sign(0.04))
        assertEquals(0, HealthspanCopy.sign(-0.04))
        assertEquals(-1, HealthspanCopy.sign(-0.06))
        assertEquals(1, HealthspanCopy.sign(0.05))
    }

    @Test
    fun buildingSaysTheCountOnceAndWhatIsMissing() {
        show(HealthspanFixtures.AGELESS_BUILDING, HealthspanFixtures.RHYTHM_COLLECTING)
        compose.onNode(androidx.compose.ui.test.hasText("—") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag(com.noop.ui.designsystem.MAJOR_HEADLINE_TAG)), useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Building · 12${nb}of${nb}30${nb}nights").assertExists()
        compose.onNodeWithText("No age line yet").assertExists()
        compose.onNodeWithText("Needs Sleep duration, Daily steps").assertExists()
        compose.onNodeWithText("Modelled on this phone").assertExists()
        shown("— · needs 14${nb}of${nb}30${nb}nights").assertExists()
        shown("10.5${nb}of${nb}72${nb}hours").assertExists()
    }

    @Test
    fun noStoredGapSaysBuildingWithoutInventingACount() {
        show("""{"today":"2026-12-08","weeks":[]}""", null)
        compose.onNodeWithText("Building").assertExists()
        compose.onNodeWithText("Age line starts after your first full week").assertExists()
        assertTrue(texts().none { it.contains("0${nb}of") })
    }

    @Test
    fun enoughNightsWithNothingMissingIsCalledDeclinedNotBuilding() {
        show("""{"today":"2026-12-08","weeks":[],"gapNights":45,"gapMissingMask":0}""", null)
        compose.onNodeWithText("Not enough steady data for an age").assertExists()
        assertTrue(texts().none { it.startsWith("Building") })
    }

    @Test
    fun anUnavailableCoreIsSaidPlainlyWithRetry() {
        show(null, null)
        compose.onNodeWithText("Healthspan couldn’t load on this phone").assertExists()
        compose.onAllNodesWithText("Healthspan unavailable right now").onFirst().assertExists()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, retries)
    }

    @Test
    fun whileReadingTheMajorHoldsItsFrame() {
        show(null, null, loaded = false)
        compose.onNodeWithText("Reading your weeks…").assertExists()
        compose.onNodeWithContentDescription("0").assertDoesNotExist()
    }

    @Test
    fun everyStateFitsA360dpPhoneAt13xWithoutEllipsis() {
        show(HealthspanFixtures.AGELESS_26W, HealthspanFixtures.RHYTHM_READING)
        compose.assertNoTextCut()
        shown("PACE OF AGING"); compose.assertNoTextCut()
        shown("DRIVERS · 9 MEASURES"); compose.assertNoTextCut()
        shown("Busiest"); compose.assertNoTextCut()
        show(HealthspanFixtures.AGELESS, null); compose.assertNoTextCut()
        show(HealthspanFixtures.AGELESS_BUILDING, HealthspanFixtures.RHYTHM_COLLECTING); compose.assertNoTextCut()
        show("""{"today":"2026-12-08","weeks":[],"gapNights":45,"gapMissingMask":0}""", null); compose.assertNoTextCut()
        show(null, null); compose.assertNoTextCut()
    }
}
