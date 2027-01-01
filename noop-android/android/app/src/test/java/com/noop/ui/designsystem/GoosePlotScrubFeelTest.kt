package com.noop.ui.designsystem

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ScrubFeel]: off by default; with slots set, the day charts' old haptics, played on the slot under the needle. */
class GoosePlotScrubFeelTest {
    private val day = 86_400_000L
    private val week = 0L..7 * day

    private fun spec(values: List<Double?>, feel: ScrubFeel) = CompositePlotSpec(
        id = "week",
        domain = week,
        lanes = listOf(
            CompositeLaneSpec(
                "plot", CompositeLaneSpec.Kind.StackedBars, "",
                listOf(CompositeLaneSpec.Series("strain", Signal.Strain, values.mapIndexed { i, v -> PlotSpec.Sample(i * day + day / 2, v) })),
            ),
        ),
        spoken = "Week",
        scrubFeel = feel,
    )

    private class Recorder : HapticFeedback {
        val played = ArrayList<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { played += hapticFeedbackType }
    }

    /** The middle of day [i]'s slot, as a fraction of the week. */
    private fun dayAt(i: Int) = (i + .5) / 7

    @Test
    fun theDefaultFeelIsGooseplotsOwn() {
        assertEquals(ScrubFeel(0, haptics = false), ScrubFeel())
        assertEquals(ScrubFeel(), PlotSpec(PlotSpec.Mode.Line, week, emptyList(), spoken = "").scrubFeel)
        assertEquals(ScrubFeel(), CompositePlotSpec("p", week, emptyList(), "").scrubFeel)
        // A PlotSpec hands its feel to the composite it is drawn as.
        val felt = PlotSpec(PlotSpec.Mode.Line, week, emptyList(), spoken = "", scrubFeel = ScrubFeel(7, haptics = true))
        assertEquals(ScrubFeel(7, haptics = true), felt.toCompositePlotSpec(preparePlot(felt, 100)).scrubFeel)
    }

    @Test
    fun gooseplotsOwnEngageRuleNeedsTheFullSlopAndNoHold() {
        val plain = ScrubFeel()
        assertEquals(ScrubEngage.Wait, scrubEngage(6f, 0f, 8f, plain))
        assertEquals(ScrubEngage.Scrub, scrubEngage(9f, 3f, 8f, plain))
        assertEquals(ScrubEngage.Leave, scrubEngage(3f, 9f, 8f, plain))
        assertEquals("a diagonal tie goes to the page", ScrubEngage.Leave, scrubEngage(6f, 6f, 8f, plain))
        assertFalse(plain.holdToScrub)
    }

    @Test
    fun theOldChartsEngageRuleTakesHalfTheSlopSidewaysAndLeavesAnUprightMoveToThePage() {
        // The old ScrubArbiter's cases at an 8 px slop.
        val held = ScrubFeel(holdToScrub = true)
        assertEquals("three quarters of the slop sideways starts the scrub", ScrubEngage.Scrub, scrubEngage(6f, 0f, 8f, held))
        assertEquals(ScrubEngage.Scrub, scrubEngage(9f, 3f, 8f, held))
        assertEquals("not yet 1.25 times more sideways than upright", ScrubEngage.Wait, scrubEngage(5f, 4.5f, 8f, held))
        assertEquals("inside half the slop it waits (for the hold)", ScrubEngage.Wait, scrubEngage(3f, 2f, 8f, held))
        assertEquals("upright past the slop: the page scrolls", ScrubEngage.Leave, scrubEngage(3f, 9f, 8f, held))
        assertEquals("a diagonal tie goes to the page", ScrubEngage.Leave, scrubEngage(9f, 9f, 8f, held))
        assertEquals("upright past the slop, sideways but not 1.25 times: the page", ScrubEngage.Leave, scrubEngage(10f, 9f, 8f, held))
        // The hold lasts while the finger stays within half the slop both ways.
        assertEquals(140L, SCRUB_HOLD_MS)
        assertTrue(scrubStillHeld(4f, 4f, 8f))
        assertFalse(scrubStillHeld(4.1f, 0f, 8f))
        assertFalse(scrubStillHeld(0f, 4.1f, 8f))
    }

    @Test
    fun aTapOnThePinnedSlotAgainUnpinsOnlyWithTheFeel() {
        val feel = ScrubFeel(7, tapAgainUnpins = true)
        assertTrue("the pinned day tapped again", scrubTapUnpins(feel, dayAt(2) + .05, dayAt(2)))
        assertFalse("another day pins that day", scrubTapUnpins(feel, dayAt(3), dayAt(2)))
        assertFalse("nothing pinned: a tap pins", scrubTapUnpins(feel, dayAt(2), null))
        assertFalse("GoosePlot's own rule pins again", scrubTapUnpins(ScrubFeel(7), dayAt(2), dayAt(2)))
        assertFalse("no slots: no rule", scrubTapUnpins(ScrubFeel(tapAgainUnpins = true), dayAt(2), dayAt(2)))
        // The day profile: grid point 100 (at 100 / 288 of the day) is pinned; a tap in its slot unpins, the next one pins.
        val profile = ScrubFeel(289, tapAgainUnpins = true)
        assertTrue(scrubTapUnpins(profile, 100.4 / 289, 100.0 / 288))
        assertFalse(scrubTapUnpins(profile, 101.5 / 289, 100.0 / 288))
    }

    @Test
    fun talkBackStepsFivePercentByDefaultAndOneSlotWithTheFeel() {
        val plain = ScrubFeel(7)
        assertEquals(.45, scrubStep(null, -1, plain), 1e-12)
        assertEquals(.30, scrubStep(.25, 1, plain), 1e-12)
        // The strain week: from a pinned day's middle, one press is the next day's middle (5 % stayed inside the day).
        val week = ScrubFeel(7, slotSteps = true)
        assertEquals(dayAt(3), scrubStep(dayAt(2), 1, week), 1e-12)
        assertEquals(dayAt(1), scrubStep(dayAt(2), -1, week), 1e-12)
        assertEquals("clamped at the last day", dayAt(6), scrubStep(dayAt(6), 1, week), 1e-12)
        assertEquals("no cursor: Previous goes to the last day", dayAt(6), scrubStep(null, -1, week), 1e-12)
        assertEquals("no cursor: Next goes to the first day", dayAt(0), scrubStep(null, 1, week), 1e-12)
        // The day profile: from grid point 100 (at 100 / 288 of the day) to grid point 101, the slot the screen reads.
        val profile = ScrubFeel(289, slotSteps = true)
        assertEquals(101, scrubSlot(scrubStep(100.0 / 288, 1, profile), 289))
        assertEquals(99, scrubSlot(scrubStep(100.0 / 288, -1, profile), 289))
    }

    @Test
    fun aFractionFallsInItsSlotAndTheLastSlotHoldsTheEnd() {
        assertNull(scrubSlot(.5, 0))
        assertEquals(0, scrubSlot(0.0, 7))
        assertEquals(0, scrubSlot(-.2, 7))
        assertEquals(1, scrubSlot(dayAt(1), 7))
        assertEquals(6, scrubSlot(1.0, 7))
        assertEquals(6, scrubSlot(1.3, 7))
        // The day profile: 289 slots over the day, slot k holds grid point k (at k / 288 of the day).
        assertEquals(287, scrubSlot(287.0 / 288, 289))
        assertEquals(288, scrubSlot(1.0, 289))
    }

    @Test
    fun aSlotHasAReadingOnlyWhereAFiniteSampleFallsInIt() {
        val samples = listOf(10.0, 8.4, null, 5.3, 12.0, null, 9.0).mapIndexed { i, v -> PlotSpec.Sample(i * day + day / 2, v) }
        assertTrue(slotHasReading(samples, 0, 7, week))
        assertFalse("an unmeasured day has no reading", slotHasReading(samples, 2, 7, week))
        assertTrue(slotHasReading(samples, 6, 7, week))
        assertFalse(slotHasReading(samples, 7, 7, week))
        // A sample on the domain's end belongs to the last slot.
        assertTrue(slotHasReading(listOf(PlotSpec.Sample(week.last, 1.0)), 6, 7, week))
        assertFalse(slotHasReading(listOf(PlotSpec.Sample(week.last, 1.0)), 5, 7, week))
    }

    @Test
    fun aDragTicksOnEachNewDayWithAReadingAndATapPinsFirmly() {
        val haptic = Recorder()
        var now = 1_000L
        val ticker = ScrubTicker(haptic, { true }, { now })
        val strain = spec(listOf(10.0, 8.4, null, 5.3, 12.0, 7.0, 9.0), ScrubFeel(7, haptics = true))
        ticker.scrub(strain, dayAt(1), pin = false, shown = null) // a new day with a reading
        now += 100; ticker.scrub(strain, dayAt(1) + .01, pin = false, shown = dayAt(1)) // the same day
        now += 100; ticker.scrub(strain, dayAt(2), pin = false, shown = dayAt(1) + .01) // no strain that day
        now += 100; ticker.scrub(strain, dayAt(3), pin = false, shown = dayAt(2))
        now += 10; ticker.scrub(strain, dayAt(4), pin = false, shown = dayAt(3)) // 10 ms after the last tick: too soon
        now += 100; ticker.scrub(strain, dayAt(6), pin = false, shown = dayAt(4)) // the last day: firm
        now += 100; ticker.scrub(strain, dayAt(5), pin = true, shown = dayAt(6)) // a tap pins: firm
        now += 100; ticker.scrub(strain, null, pin = false, shown = dayAt(5)) // the cursor cleared
        assertEquals(
            listOf(HapticFeedbackType.TextHandleMove, HapticFeedbackType.TextHandleMove, HapticFeedbackType.LongPress, HapticFeedbackType.LongPress),
            haptic.played,
        )
    }

    @Test
    fun nothingPlaysWithoutTheFeelTheSettingOrForATalkBackStep() {
        val haptic = Recorder()
        var now = 1_000L
        val values = listOf(10.0, 8.4, 6.0, 5.3, 12.0, 7.0, 9.0)
        ScrubTicker(haptic, { true }, { now }).let { plain ->
            listOf(1, 2, 3).forEach { now += 100; plain.scrub(spec(values, ScrubFeel()), dayAt(it), pin = it == 3, shown = dayAt(it - 1)) }
        }
        ScrubTicker(haptic, { false }, { now }).let { off ->
            listOf(1, 2, 3).forEach { now += 100; off.scrub(spec(values, ScrubFeel(7, haptics = true)), dayAt(it), pin = it == 3, shown = dayAt(it - 1)) }
        }
        assertTrue("no haptic by default or with the user's setting off", haptic.played.isEmpty())
        val ticker = ScrubTicker(haptic, { true }, { now })
        val felt = spec(values, ScrubFeel(7, haptics = true))
        now += 100; ticker.scrub(felt, dayAt(2), pin = false, shown = null, play = false)
        now += 100; ticker.scrub(felt, dayAt(2), pin = false, shown = dayAt(2))
        assertTrue("a TalkBack step is silent, and the finger landing on its day is no new day", haptic.played.isEmpty())
        now += 100; ticker.scrub(felt, dayAt(3), pin = false, shown = dayAt(2))
        assertEquals(listOf(HapticFeedbackType.TextHandleMove), haptic.played)
    }

    @Test
    fun aDayUnpinnedFromOutsideThePlotTicksAgainWhenTheFingerReturnsToIt() {
        val haptic = Recorder()
        var now = 1_000L
        val ticker = ScrubTicker(haptic, { true }, { now })
        val week = spec(listOf(10.0, 8.4, 6.0, 5.3, 12.0, 7.0, 9.0), ScrubFeel(7, haptics = true))
        // A tap pins Wednesday: firm.
        ticker.scrub(week, dayAt(2), pin = true, shown = null)
        // Still pinned, a hold on Wednesday is no new day: silent.
        now += 100; ticker.scrub(week, dayAt(2), pin = false, shown = dayAt(2))
        // Back (or Clear, or a new dataset) clears the pin outside the plot: no needle stands anywhere. A hold on
        // Wednesday again is a new day under the needle: one tick, as the old chart played.
        now += 100; ticker.scrub(week, dayAt(2), pin = false, shown = null)
        assertEquals(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.TextHandleMove), haptic.played)
    }
}
