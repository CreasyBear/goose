package com.noop.ui.today

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinWearStatus
import com.noop.domain.TimedDatum
import com.noop.ui.daytimeline.DayTimelineSnapshot
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.TodayEvent
import com.noop.ui.twin.GooseTwinDialAperture
import com.noop.ui.twin.TWIN_DIAL_OUTER_DP
import com.noop.ui.twin.TWIN_PORTHOLE_DIAMETER_DP
import com.noop.ui.twin.TwinPageCoach
import com.noop.ui.twin.TwinPageExtras
import kotlin.math.ceil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Today's dial on the page itself: the goose's place, the ways to the Pond, and what a finger on the ring reads. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class TodayDialHeroTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private val golden = TodayTestDay.golden("00_zero_compounds")
    private val events = mutableListOf<TodayEvent>()
    private var extras by mutableStateOf(TwinPageExtras.None)

    private fun showToday(snapshot: GooseTodaySnapshot = TodayGolden.snapshot(golden), goose: @Composable () -> Unit) {
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                GooseTodayScreen(
                    model = TodayGolden.model(golden, snapshot), onEvent = { events += it }, choices = null,
                    slots = TodayScreenSlots(goose = { _, _, _, dial -> dial(goose, extras) }),
                )
            }
        }
        compose.waitForIdle()
    }

    /**
     * The twin host scales itself by `min(available, 196 dp) / 196 dp`: the dial gives it the whole 196 dp, rounded up to a whole pixel, so
     * that scale is exactly 1 and the goose's texels stay whole device pixels.
     */
    private fun assertTheGooseHasItsWholeSize() {
        var given: Dp? = null
        var density = 0f
        showToday {
            density = LocalDensity.current.density
            BoxWithConstraints {
                given = maxWidth
                Box(Modifier.size(TWIN_PORTHOLE_DIAMETER_DP.dp).testTag("probe_porthole"))
            }
        }
        assertTrue("the goose's view gets at least its outer box: $given", given!! >= TWIN_DIAL_OUTER_DP.dp)
        assertEquals(ceil(TWIN_DIAL_OUTER_DP * density - 1e-3f).toInt(), Math.round(given!!.value * density))
        val porthole = compose.onNodeWithTag("probe_porthole", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(TWIN_PORTHOLE_DIAMETER_DP.toFloat(), (porthole.bottom - porthole.top).value, .75f)
        assertEquals(TWIN_PORTHOLE_DIAMETER_DP.toFloat(), (porthole.right - porthole.left).value, .75f)
    }

    @Test
    fun theTwinSlotIsWholeAt412dp() = assertTheGooseHasItsWholeSize()

    @Test
    @Config(qualifiers = "w360dp-h800dp-420dpi")
    fun theTwinSlotIsWholeAt360dp() = assertTheGooseHasItsWholeSize()

    /** A density where 196 dp rounds down (450 dpi): the box is rounded up, so the host still draws at scale 1. */
    @Test
    @Config(qualifiers = "w360dp-h800dp-450dpi")
    fun theTwinSlotIsWholeAt450dpi() = assertTheGooseHasItsWholeSize()

    /** The Pond has a way in that can be seen: a button at the dial's corner, with a full target. */
    @Test
    fun thePondChipOpensThePond() {
        showToday {}
        val button = compose.onNodeWithText("Pond").assertHasClickAction()
        val bounds = button.getUnclippedBoundsInRoot()
        assertTrue((bounds.bottom - bounds.top).value >= 47.5f && (bounds.right - bounds.left).value >= 47.5f)
        button.performClick()
        compose.onNodeWithText("Timeline").performClick()
        compose.onNodeWithTag("today.vital.recovery").performClick()
        compose.waitForIdle()
        assertEquals(listOf(TodayEvent.OpenPond, TodayEvent.OpenTimeline36h, TodayEvent.OpenRecovery), events)
    }

    /** On the goose itself only its own view takes the finger: a long press opens the Pond once, and a tap honks and opens nothing. */
    @Test
    fun aLongPressOnTheGooseOpensThePondOnce() {
        val plan = GooseTwinStateMachine.evaluate(
            TwinMachineMemory(),
            GooseTwinSignalSnapshot(
                monotonicElapsedMs = 5_000L, wallEpochSec = 1_765_098_000L, civilDateIso = "2026-12-07", localMinuteOfDay = 9 * 60,
                wearStatus = TwinWearStatus.SCORED, chargePct = 78.0,
            ),
        ).plan
        var opened = 0
        var honks = 0
        showToday {
            Box(Modifier.size(TWIN_DIAL_OUTER_DP.dp).testTag("goose")) {
                GooseTwinDialAperture(
                    plan = plan, kicker = "", valueText = "", compactTierText = "", monoLeica1Bit = false, honkSeq = 0, honkBurstActive = false,
                    listState = rememberLazyListState(), onHonkTap = { honks++ }, onScoreTap = {}, onOpenPond = { opened++ }, showsWhisperLine = false,
                )
            }
        }
        compose.onNodeWithTag("goose", useUnmergedTree = true).performTouchInput { longClick() }
        compose.waitForIdle()
        assertEquals("one Pond per long press", 1, opened)
        compose.onNodeWithTag("goose", useUnmergedTree = true).performTouchInput { click() }
        compose.waitForIdle()
        assertEquals("a tap honks", 1, honks)
        assertEquals("a tap opens nothing", 1, opened)
        assertTrue("and the page adds nothing of its own", events.isEmpty())
    }

    /** Six steps round the ring, as TalkBack sends them, change what is read and never draw the goose again. */
    @Test
    fun aScrubRecomposesTheReadoutAndNeverTheHero() {
        val now = golden.today.nowEpochSec
        val heart = DayTimelineSnapshot(
            hrSamples = listOf(TimedDatum((now - 3_600) / 300 * 300, 62.0)), hrGrainTag = "", restingHr = null, stressDay = null, mainNight = null,
            naps = emptyList(), journalCount = 0, provenance = null,
        )
        var passes = 0
        showToday(TodayGolden.snapshot(golden).copy(dayProfile = heart)) { SideEffect { passes++ } }
        val before = compose.runOnIdle { passes }
        val face = compose.onNode(hasContentDescription("Day dial", substring = true))
        fun said() = face.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)
        val actions = face.fetchSemanticsNode().config[SemanticsActions.CustomActions].associateBy { it.label }
        fun act(label: String) {
            compose.runOnIdle { actions.getValue(label).action() }
            compose.waitForIdle()
        }
        assertNull("nothing is read at rest", said())
        act("An hour earlier")
        val read = said().orEmpty()
        assertTrue(read, GooseFormatter.heartRate(62.0).spoken in read)
        repeat(5) { act("An hour earlier") }
        assertTrue("a moment with no heart rate borrows none", "62" !in said().orEmpty().substringAfter(". "))
        act("Stop reading")
        assertNull(said())
        assertEquals("a scrub never draws the goose again", before, compose.runOnIdle { passes })
    }

    /** The way to the trial's panel is a row under the Pond, and it is there only while there is a trial. */
    @Test
    fun theTrialHasItsRowOnlyWhileThereIsOne() {
        var toggles = 0
        showToday {}
        val row = hasText("Flag this day in your trial")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("today.row.stress"))
        compose.onAllNodes(row).assertCountEquals(0)
        compose.runOnIdle { extras = TwinPageExtras(coach = TwinPageCoach(expanded = false, hasConfounderAlert = false, onToggle = { toggles++ })) }
        compose.waitForIdle()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(row)
        compose.onNode(row).performClick()
        assertEquals(1, toggles)
    }
}
