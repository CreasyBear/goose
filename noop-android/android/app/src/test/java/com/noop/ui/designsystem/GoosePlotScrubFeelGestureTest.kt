package com.noop.ui.designsystem

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * The engage rule a [ScrubFeel] brings, through a real GoosePlot: with [ScrubFeel.holdToScrub] a still finger starts
 * the scrub after the hold and half the slop sideways starts it; a finger that moves upright first never scrubs. A plot
 * without it keeps GoosePlot's own rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp")
class GoosePlotScrubFeelGestureTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val day = 86_400_000L
    private val events = ArrayList<Event>()
    // Every scrub event, a clear (`Scrub(null)`) included: mapping each to its epoch inside `mapNotNull` dropped every
    // clear, so "released, the reading clears" could never be seen (gate 2: `[43200000]`, the clear filtered out).
    private val scrubs: List<Long?> get() = events.mapNotNull { it.command as? Event.Command.Scrub }.map { it.epochMs }

    private fun show(feel: ScrubFeel) {
        val spec = PlotSpec(
            mode = PlotSpec.Mode.Line,
            domain = 0L..day,
            lanes = listOf(PlotSpec.Lane("hr", Signal.Neutral, (0..288).map { PlotSpec.Sample(it * 300_000L, 60.0 + it % 7) })),
            spoken = "Feel plot",
            axisLabels = false,
            scrubFeel = feel,
        )
        compose.setContent { GooseTheme { GoosePlot(spec, twin = {}, send = { events += it }) } }
        compose.waitForIdle()
    }

    @Test
    fun withoutTheHoldAStillFingerScrubsNothing() {
        show(ScrubFeel())
        compose.onNodeWithContentDescription("Feel plot").performTouchInput { down(center); advanceEventTime(300); up() }
        compose.waitForIdle()
        assertTrue("GoosePlot's own scrub never starts under a still finger, was $scrubs", scrubs.isEmpty())
    }

    @Test
    fun withTheHoldAStillFingerScrubsWhereItRests() {
        show(ScrubFeel(holdToScrub = true))
        compose.onNodeWithContentDescription("Feel plot").performTouchInput { down(center); advanceEventTime(300); up() }
        compose.waitForIdle()
        assertTrue("the hold starts a scrub, was $scrubs", scrubs.size >= 2)
        assertTrue("the scrub starts under the finger, mid-day, was ${scrubs.first()}", abs(scrubs.first()!! - day / 2) <= 300_000L)
        assertEquals("released, the reading clears (this plot does not pin)", null, scrubs.last())
    }

    @Test
    fun aStillFingerThatJittersStillStartsTheScrubAtTheHold() {
        show(ScrubFeel(holdToScrub = true))
        compose.onNodeWithContentDescription("Feel plot").performTouchInput {
            down(center)
            // A resting finger on a fast panel: a one-pixel move every 8 ms for 240 ms, always within half the slop.
            repeat(30) { i -> advanceEventTime(8); moveTo(center + Offset(if (i % 2 == 0) 1f else 0f, 0f)) }
            up()
        }
        compose.waitForIdle()
        assertTrue("one deadline for the hold: a jittering still finger still starts the scrub, was $scrubs", scrubs.firstOrNull() != null)
    }

    @Test
    fun halfTheSlopSidewaysStartsTheScrubOnlyWithTheFeel() {
        show(ScrubFeel())
        compose.onNodeWithContentDescription("Feel plot").performTouchInput {
            down(center); moveBy(Offset(viewConfiguration.touchSlop * .75f, 0f)); up()
        }
        compose.waitForIdle()
        assertTrue("GoosePlot's own rule needs the full slop, was $scrubs", scrubs.isEmpty())
    }

    @Test
    fun withTheFeelHalfTheSlopSidewaysStartsTheScrub() {
        show(ScrubFeel(holdToScrub = true))
        compose.onNodeWithContentDescription("Feel plot").performTouchInput {
            down(center); moveBy(Offset(viewConfiguration.touchSlop * .75f, 0f)); up()
        }
        compose.waitForIdle()
        assertTrue("three quarters of the slop sideways starts the scrub, was $scrubs", scrubs.firstOrNull() != null)
    }

    @Test
    fun withTheFeelAFingerThatMovesUprightFirstIsLeftToThePage() {
        show(ScrubFeel(holdToScrub = true))
        compose.onNodeWithContentDescription("Feel plot").performTouchInput {
            down(center); moveBy(Offset(0f, viewConfiguration.touchSlop * 1.5f)); advanceEventTime(300); up()
        }
        compose.waitForIdle()
        assertTrue("an upright move past the slop leaves the finger to the page, even if it then stays, was $scrubs", scrubs.isEmpty())
    }
}
