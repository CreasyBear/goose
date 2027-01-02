package com.noop.ui.journal

import android.app.Application
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.data.GoldenSnapshot
import com.noop.data.GoldenSnapshotContract
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.LegibleInk
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Wash
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Doses chart's two ranges as data, from the golden fixtures: `Today` from the day core's streams (a lane per
 * compound up to four, else lanes by route with the four largest named at their peak, one `Now` and one `Bed`), and
 * `7 d` from the composite the card always drew, with its peaks named.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DosesLoadModelTest {

    private fun fixture(id: String): GoldenSnapshot {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return GoldenSnapshotContract.decode(File(dir, "spec/golden-snapshots/$id.json").readText())
    }

    private fun source(id: String) = JournalSources.fromGolden(fixture(id))

    private val twelve = source("01_twelve_simultaneous_multi_route")

    /**
     * Fixture 01 with its first [n] day streams. It carries eleven; the twelfth is a copy of caffeine's stream under
     * the ethanol id, an oral compound, so twelve compounds can be drawn from the fixture's own numbers.
     */
    private fun withStreams(n: Int): JournalPage.JournalSource {
        val core = twelve.dayCore!!
        val streams = core.channels
        val chosen = if (n <= streams.size) streams.take(n) else {
            val caffeine = streams.first { it.compoundId == ClinicalCatalog.CAFFEINE.id }
            streams + JournalPage.DayChannel(ClinicalCatalog.ETHANOL.id, caffeine.rawCanonicalSamples)
        }
        assertEquals("the fixture gives $n streams", n, chosen.size)
        return twelve.copy(dayCore = core.copy(channels = chosen))
    }

    @Test
    fun theRangeOpensOnTodayAndCarriesTheIphonesIdentifiers() {
        assertEquals(JournalPage.LoadRange.Today, JournalPage.LoadRange.Initial)
        assertEquals("doses.span.today", JournalPage.LoadRange.Today.id)
        assertEquals("doses.span.7d", JournalPage.LoadRange.Week.id)
        assertEquals("Today", JournalPage.LoadRange.Today.title(past = false))
        assertEquals("24 h", JournalPage.LoadRange.Today.title(past = true))
        assertEquals("7 d", JournalPage.LoadRange.Week.title(past = true))
        assertEquals(JournalPage.LoadRange.Week, JournalPage.LoadRange.of("doses.span.7d"))
    }

    @Test
    fun theCardOpensOnTheWeekOnlyWhenTheDayHasNoStreamAndTheWeekHasAPlot() {
        val core = twelve.dayCore!!
        assertNotNull("fixture 01 has a week", JournalPage.exposureHero(twelve))
        // Streams: Today, as the iPhone opens.
        assertEquals(JournalPage.LoadRange.Today, JournalPage.initialRange(twelve))
        // No stream (Sample Mode, no native core) and a week: 7 d.
        assertEquals(JournalPage.LoadRange.Week, JournalPage.initialRange(twelve.copy(dayCore = null)))
        assertEquals(JournalPage.LoadRange.Week, JournalPage.initialRange(twelve.copy(dayCore = core.copy(channels = emptyList()))))
        // A stream of one sample draws no line, so it counts as none.
        val single = core.channels.map { it.copy(rawCanonicalSamples = it.rawCanonicalSamples.take(1)) }
        assertEquals(JournalPage.LoadRange.Week, JournalPage.initialRange(twelve.copy(dayCore = core.copy(channels = single))))
        // Neither a stream nor a week: Today, with its no-curve words.
        assertEquals(JournalPage.LoadRange.Today, JournalPage.initialRange(twelve.copy(dayCore = null, overlay = null)))
    }

    @Test
    fun oneAndFourCompoundsDrawALaneEachInTheirOwnUnit() {
        for (n in listOf(1, 4)) {
            val src = withStreams(n)
            val plot = JournalPage.todayLoad(src)
            assertNotNull("$n streams draw a plot", plot)
            plot!!
            assertEquals(JournalPage.LoadGrouping.PerCompound, plot.grouping)
            val ids = src.dayCore!!.channels.map { JournalPage.canonical(it.compoundId) }
            assertEquals("a lane per compound, in stream order", ids, plot.spec.lanes.map { it.id })
            plot.spec.lanes.forEach { lane ->
                assertEquals(1, lane.series.size)
                assertEquals(JournalPage.shortName(lane.id), lane.label)
                assertEquals("its own unit", JournalPage.displayUnit(lane.id, src), lane.unit)
                // The caption strip prints the name and the unit, the iPhone's `title · unit`.
                assertEquals("${JournalPage.shortName(lane.id)} · ${lane.unit}", lane.caption)
                assertTrue("a compound's own unit is never a share of peak", lane.unit != "% of peak" && lane.unit.isNotBlank())
                val values = lane.series.single().samples.mapNotNull { it.value }
                assertEquals("the lane's range is its own lowest to highest", values.min(), lane.values.start, 1e-9)
                assertEquals(values.max(), lane.values.endInclusive, 1e-9)
            }
            assertTrue("no line is named at its peak where each lane is one compound", plot.peaks.isEmpty())
        }
    }

    @Test
    fun fiveAndTwelveCompoundsDrawLanesByRouteWithTheFourLargestNamed() {
        for (n in listOf(5, 12)) {
            val src = withStreams(n)
            val plot = JournalPage.todayLoad(src)!!
            assertEquals(JournalPage.LoadGrouping.ByRoute, plot.grouping)
            assertTrue("every lane is a route family", plot.spec.lanes.all { it.id.startsWith("family.") && it.unit == "% of peak" })
            // Each caption prints the family, its member count and the unit, the iPhone's `title · unit`.
            plot.spec.lanes.forEach { lane ->
                val family = JournalPage.Family.valueOf(lane.id.removePrefix("family."))
                assertEquals("${family.title} · ${lane.series.size} · % of peak", lane.caption)
            }
            val oral = plot.spec.lanes.first { it.id == "family.Oral" }
            assertEquals(if (n == 5) "Oral & buccal · 1 · % of peak" else "Oral & buccal · 6 · % of peak", oral.caption)
            assertEquals("every compound is drawn", n, plot.spec.lanes.sumOf { it.series.size })
            assertEquals("the four largest are named", 4, plot.peaks.size)
            // Each named line is at least as high now as every line left unnamed.
            val now = src.nowEpochSec * 1_000L
            fun levelNow(id: String) = plot.spec.lanes.flatMap { it.series }.first { it.id == id }.samples
                .filter { it.value?.isFinite() == true }.lastOrNull { it.epochMs <= now }?.value ?: 0.0
            val named = plot.peaks.map { it.compoundId }.toSet()
            val unnamed = plot.spec.lanes.flatMap { it.series }.map { it.id }.filter { it !in named }
            val lowestNamed = named.minOf(::levelNow)
            unnamed.forEach { assertTrue("$it is not higher now than every named line", levelNow(it) <= lowestNamed) }
            // A name sits at its line's highest sample.
            plot.peaks.forEach { mark ->
                val series = plot.spec.lanes[mark.lane].series.first { it.id == mark.compoundId }
                assertEquals(series.samples.mapNotNull { it.value }.max(), mark.peakValue, 1e-9)
            }
        }
    }

    @Test
    fun everyTodayLineIsTheCoresWholeDayUnclamped() {
        val src = withStreams(4)
        val core = src.dayCore!!
        JournalPage.todayLoad(src)!!.spec.lanes.flatMap { it.series }.forEach { series ->
            assertEquals("every sample the Core sent", 512, series.samples.size)
            assertEquals(core.windowStartEpochSec * 1_000L, series.samples.first().epochMs)
            assertEquals(core.windowEndEpochSec * 1_000L, series.samples.last().epochMs)
            assertEquals("no two samples share an instant", series.samples.size, series.samples.map { it.epochMs }.distinct().size)
        }
    }

    @Test
    fun nowAndBedAppearOnceAndBedIsTheDayCoresBedtime() {
        for (n in listOf(4, 12)) {
            val core = withStreams(n).dayCore!!
            // A page whose own bedtime is another clock (live: a measured sleep onset) still marks the day core's.
            val src = withStreams(n).copy(bedtimeEpochSec = core.bedtimeEpochSec + 5_400L)
            val markers = JournalPage.todayLoad(src)!!.spec.markers
            assertEquals(1, markers.count { it.label == "Now" })
            assertEquals(1, markers.count { it.label == "Bed" })
            assertEquals("only Now and Bed", 2, markers.size)
            assertEquals(core.bedtimeEpochSec * 1_000L, markers.first { it.label == "Bed" }.epochMs)
            assertEquals(src.nowEpochSec * 1_000L, markers.first { it.label == "Now" }.epochMs)
            assertTrue("both on the rail", markers.all { it.pillAtTop })
        }
    }

    @Test
    fun aPastDayHasNoNowAndSaysThisDay() {
        val src = withStreams(4)
        val past = src.copy(nowEpochSec = src.dayCore!!.windowEndEpochSec + 3 * 86_400L)
        val plot = JournalPage.todayLoad(past)!!
        assertTrue(plot.spec.markers.none { it.label == "Now" })
        assertEquals(1, plot.spec.markers.count { it.label == "Bed" })
        assertTrue(plot.spec.spoken, plot.spec.spoken.contains("this day"))
        assertFalse(plot.spec.spoken.contains("today"))
    }

    @Test
    fun noDayStreamDrawsNoTodayPlotAndTheWeekStillBuilds() {
        assertNull(JournalPage.todayLoad(twelve.copy(dayCore = twelve.dayCore!!.copy(channels = emptyList()))))
        assertNull(JournalPage.todayLoad(twelve.copy(dayCore = null)))
        assertNotNull(JournalPage.weekLoad(twelve.copy(dayCore = null)))
        assertNotNull(JournalPage.weekLoad(twelve.copy(dayCore = twelve.dayCore!!.copy(channels = emptyList()))))
    }

    @Test
    fun aChipOnACompoundWithNoDayStreamLeavesTodayWithNoCurveAsTheWeekIsolatesIt() {
        val caffeine = ClinicalCatalog.CAFFEINE.id
        val core = twelve.dayCore!!
        val noStream = twelve.copy(dayCore = core.copy(channels = core.channels.filter { JournalPage.canonical(it.compoundId) != caffeine }))
        val focused = JournalPage.focus(noStream, setOf(caffeine))
        // Today follows the chip: the chosen compound has no stream, so Today has no curve (the card's "no curve" words),
        // never every other compound.
        assertNull(JournalPage.todayLoad(focused))
        assertEquals("7 d isolates the chosen one", listOf(caffeine), JournalPage.weekLoad(focused)!!.spec.lanes.flatMap { it.series }.map { it.id })
        // With a stream, the chip draws that one lane.
        assertEquals(listOf(caffeine), JournalPage.todayLoad(JournalPage.focus(twelve, setOf(caffeine)))!!.spec.lanes.map { it.id })
        // No chip chosen: every stream.
        assertEquals(core.channels.size, JournalPage.todayLoad(JournalPage.focus(twelve, emptySet()))!!.spec.lanes.sumOf { it.series.size })
    }

    @Test
    fun theWeekIsTheCompositeItWasWithItsPeaksNamedAtEveryCount() {
        for (id in listOf("01_twelve_simultaneous_multi_route", "03_dst_transition_week", "05_late_night_0215_log")) {
            val src = source(id)
            val week = JournalPage.weekLoad(src)!!
            // What it draws is the hero's, Bed at the day core's bedtime; only how it reads differs (rounds 7 and 8: the
            // reading's separator, zero and empty lanes left out, whole clauses, the phone's clock, every series read
            // as its share in the plot's number). Fails on any change to the drawn lanes, series, markers or domain.
            val hero = JournalPage.exposureHero(src.copy(bedtimeEpochSec = src.dayCore!!.bedtimeEpochSec))!!
            val drawn = { spec: com.noop.ui.designsystem.CompositePlotSpec ->
                spec.copy(
                    lanes = spec.lanes.map { it.copy(valueFormat = null, scrubReading = com.noop.ui.designsystem.CompositeLaneSpec.ScrubReading.NearerSample, readsEverySeries = false) },
                    readoutSeparator = com.noop.ui.designsystem.CompositePlotSpec.DEFAULT_READOUT_SEPARATOR, omitsZeroReadings = false,
                    keepsClausesWhole = false, readingClockFollowsPhone = false,
                )
            }
            assertEquals("unchanged in what it draws, Bed at the day core's bedtime", drawn(hero), drawn(week.spec))
            assertTrue(week.spec.omitsZeroReadings && week.spec.keepsClausesWhole && week.spec.lanes.all { it.readsEverySeries })
            val lines = week.spec.lanes.flatMap { it.series }.count { s -> s.samples.any { (it.value ?: 0.0) > 0.0 } }
            assertEquals("$id: the four largest, or every line under four", minOf(4, lines), week.peaks.size)
            assertTrue("route lanes and the week keep the plot's own caption ink", week.spec.lanes.all { it.captionColor == null })
        }
    }

    @Test
    fun theWeeksBedIsTheDayCoresBedtime() {
        val core = twelve.dayCore!!
        // A page whose own bedtime is another clock (live: a measured sleep onset) still marks the day core's on 7 d,
        // the clock Today and the headline show.
        val moved = twelve.copy(bedtimeEpochSec = core.bedtimeEpochSec + 5_400L)
        val beds = JournalPage.weekLoad(moved)!!.spec.markers.filter { it.label == "Bed" }
        assertEquals(1, beds.size)
        assertEquals(core.bedtimeEpochSec * 1_000L, beds.single().epochMs)
        // With no day core, the page's own bedtime.
        val alone = JournalPage.weekLoad(moved.copy(dayCore = null))!!.spec.markers.filter { it.label == "Bed" }
        assertEquals((core.bedtimeEpochSec + 5_400L) * 1_000L, alone.single().epochMs)
    }

    @Test
    fun aFlatLaneIsPaddedAsTheIphonePadsIt() {
        val zeros = listOf(PlotSpec.Sample(0L, 0.0), PlotSpec.Sample(1L, 0.0))
        assertEquals(-1.0..1.0, JournalPage.laneRange(listOf(zeros)))
        val flat = listOf(PlotSpec.Sample(0L, 200.0), PlotSpec.Sample(1L, 200.0))
        assertEquals(196.0..204.0, JournalPage.laneRange(listOf(flat)))
        assertNull(JournalPage.laneRange(listOf(listOf(PlotSpec.Sample(0L, null)))))
    }

    @Test
    fun theReadoutPrintsEachRouteLineAsItsShare() {
        // Five streams, so route lanes: the reading (what the header prints, `compositeReadingClauses`) gives each line
        // its share of the one peak at the instant, linear between the two Core samples around it, in the iPhone's plot
        // number and `%` (round 8). Fails on a share turned back into milligrams (the old `levelsAt` header).
        val src = withStreams(5)
        val plot = JournalPage.todayLoad(src)!!
        assertEquals(JournalPage.LoadGrouping.ByRoute, plot.grouping)
        val series = plot.spec.lanes.flatMap { it.series }.first { it.id == ClinicalCatalog.CAFFEINE.id }
        val now = src.nowEpochSec * 1_000L
        val index = series.samples.indexOfLast { it.epochMs <= now }
        val a = series.samples[index]
        val b = series.samples.getOrNull(index + 1)
        val share = if (b == null || a.epochMs == now) a.value!! else
            a.value!! + (b.value!! - a.value!!) * (now - a.epochMs).toDouble() / (b.epochMs - a.epochMs).toDouble()
        val clauses = com.noop.ui.designsystem.compositeReadingClauses(plot.spec, now).joinToString(" | ")
        assertTrue(clauses, clauses.contains("${com.noop.ui.designsystem.GooseLevelFormat.plotNumber(share)}\u00A0%"))
        assertFalse(clauses, clauses.contains("\u00A0mg"))
    }

    /**
     * Fixture 06 (two 14 g drinks at 19:00 and 20:30 UTC, the recorded 92 kg male body): the chart reading at 21:30
     * prints `Alcohol 0.016 g/dL`, the clause the iPhone's Doses chart prints at the same instant
     * (`JournalContractTests.theDosesChartReadingPrintsALevelWhileEveryOtherPlotKeepsItsOwnNumber`) and the one both
     * phones' Today readouts print. The fixture's samples 372 (21:28:17) and 373 (21:31:06) hold 0.0166260 and
     * 0.0160849 g/dL, so 21:30 reads 0.0162962; 21:29 reads 0.0164883 (`0.016`) and 21:44 reads 0.0136947 (`0.014`).
     * Fails on the last sample at or before the instant, which printed sample 372's `0.017` at 21:30 (and the iPhone's
     * nearer-sample rule printed `0.016`: the two phones disagreed for every cursor in 21:29:42 to 21:31:06).
     */
    @Test
    fun fixture06TheChartReadingPrintsEachLevelAtItsInstant() {
        val src = source("06_alcohol_with_body")
        val plot = JournalPage.todayLoad(src)!!
        // What the header and the plot's callout print (one string since round 8): `compositeReading`.
        fun reading(epochSec: Long) = com.noop.ui.designsystem.compositeReading(plot.spec, epochSec * 1_000L)
        val now = 1_773_005_400L // 21:30 UTC on 2026-03-08, the fixture's `now`
        assertEquals(now, src.nowEpochSec)
        assertTrue(reading(now), reading(now).contains("Alcohol\u00A00.016\u00A0g/dL"))
        assertTrue(reading(now - 60), reading(now - 60).contains("Alcohol\u00A00.016\u00A0g/dL"))
        assertTrue(reading(now + 14 * 60), reading(now + 14 * 60).contains("Alcohol\u00A00.014\u00A0g/dL"))
    }

    /**
     * The plot's own callout and TalkBack reading (`compositeReading`) on fixture 06's Doses `Today` chart print what the
     * header prints, clause for clause: `Alcohol 0.016 g/dL` at 21:30. Fails on the plot's old reading, which printed
     * the nearer sample at one decimal (`Alcohol 0.0 g/dL`) and joined it with a plain ` · `.
     */
    @Test
    fun fixture06ThePlotsOwnCalloutReadsAsTheHeader() {
        // The header prints the plot's own reading (`SubstancesDayScreen`: `compositeReading` with the phone's clock),
        // so this pins that one string, with the 24-hour clock a fixture runs on.
        val src = source("06_alcohol_with_body")
        val plot = JournalPage.todayLoad(src)!!
        val now = 1_773_005_400L // 21:30 UTC, the fixture's `now`
        val separator = com.noop.ui.today.TodayDialLogic.SEPARATOR
        for ((at, alcohol) in listOf(now to "0.016", now - 60 to "0.016", now + 14 * 60 to "0.014")) {
            val callout = com.noop.ui.designsystem.compositeReading(plot.spec, at * 1_000L)
            assertTrue(callout, callout.contains("${separator}Alcohol\u00A0$alcohol\u00A0g/dL"))
        }
        assertEquals("21:30${separator}Caffeine\u00A020\u00A0mg${separator}Alcohol\u00A00.016\u00A0g/dL",
            com.noop.ui.designsystem.compositeReading(plot.spec, now * 1_000L))
        assertFalse(plot.spec.readingClockFollowsPhone)
        assertTrue(plot.spec.keepsClausesWhole)
    }

    /**
     * The route lanes read as the iPhone reads them (round 8): every series of a lane, each its share of the one peak at
     * the instant in the iPhone's plot number and its sample's `%`, joined by the reading's separator after the lane's
     * title; zero shares left out. Fixture 01 at now, eleven streams, so route lanes. The iPhone's
     * `JournalContractTests.theRouteLanesReadEverySeriesAsAndroidDoes` builds the same clause from its own trace.
     * Fails on the old Android reading (each compound's level in its own unit, `Caffeine 83 mg`) or a lane read from its
     * first series only.
     */
    @Test
    fun theRouteLanesReadEverySeriesShareAsTheiPhoneDoes() {
        val plot = JournalPage.todayLoad(twelve)!!
        assertEquals(JournalPage.LoadGrouping.ByRoute, plot.grouping)
        val at = twelve.nowEpochSec * 1_000L
        val nb = "\u00A0"
        val sep = com.noop.ui.today.TodayDialLogic.SEPARATOR
        val expected = plot.spec.lanes.filter { it.hasData }.mapNotNull { lane ->
            val shares = lane.series.mapNotNull { series ->
                val v = com.noop.ui.designsystem.valueAtCursor(series.samples.sortedBy { it.epochMs }, at, plot.spec.gaps,
                    com.noop.ui.designsystem.CompositeLaneSpec.ScrubReading.Linear) ?: return@mapNotNull null
                com.noop.ui.designsystem.GooseLevelFormat.plotNumber(v).takeUnless { n -> n.all { it == '0' || it == '.' } }?.let { "$it$nb%" }
            }
            if (shares.isEmpty()) null else "${lane.label}$nb${shares.joinToString(sep)}"
        }
        assertTrue("the lanes hold several series", plot.spec.lanes.any { it.series.size > 1 })
        assertEquals(expected, com.noop.ui.designsystem.compositeReadingClauses(plot.spec, at))
        assertTrue(expected.joinToString().contains("%") && !expected.joinToString().contains(" mg"))
    }

    /**
     * Only levels above zero are listed, in the header and in the plot's own callout, as on the iPhone's chart reading
     * (`JournalContractTests.theDosesChartReadingListsOnlyLevelsAboveZeroAsAndroidDoes`): fixture 06 at 06:00, before the
     * morning's caffeine, reads `06:00` on both phones. Fails on a callout that lists `Caffeine 0 mg · Alcohol 0 g/dL`.
     */
    @Test
    fun fixture06TheChartReadingListsOnlyLevelsAboveZero() {
        val src = source("06_alcohol_with_body")
        val plot = JournalPage.todayLoad(src)!!
        val six = 1_772_949_600_000L // 06:00 UTC on the 8th
        assertEquals("06:00", com.noop.ui.designsystem.compositeReading(plot.spec, six))
        assertTrue(plot.spec.omitsZeroReadings && JournalPage.weekLoad(src)!!.spec.omitsZeroReadings)
    }

    @Test
    fun theWeekReadingPrintsEachShareAsTheiPhoneDoes() {
        // 7 d's lanes are shares of the one peak (`% of peak`), and the reading prints the share itself in the iPhone's
        // plot number and `%` (round 8), as the iPhone's `7 d` reading does. Fails on a share turned back into a level.
        val src = source("03_dst_transition_week")
        val week = JournalPage.weekLoad(src)!!
        assertTrue(week.spec.lanes.all { it.unit == JournalPage.ROUTE_LANE_UNIT && it.readsEverySeries })
        val series = week.spec.lanes.flatMap { it.series }.first { it.id == ClinicalCatalog.CAFFEINE.id }
        // Caffeine's highest plotted share inside the week: an exact sample, so the reading is that sample.
        val top = series.samples.filter { it.epochMs in week.spec.domain && it.value?.isFinite() == true }.maxByOrNull { it.value!! }!!
        assertTrue("caffeine is on board then", top.value!! > 1.0)
        val clauses = com.noop.ui.designsystem.compositeReadingClauses(week.spec, top.epochMs).joinToString(" | ")
        assertTrue(clauses, clauses.contains("${com.noop.ui.designsystem.GooseLevelFormat.plotNumber(top.value!!)}\u00A0%"))
        assertFalse(clauses, clauses.contains("\u00A0mg"))
    }

    @Test
    fun aCompoundWhoseOwnUnitIsPercentReadsAsDrawnInItsOwnLane() {
        // One stream on its own lane, whose compound prints in `%` (a phase envelope does): the lane is in its own
        // unit, so the reading is the sample by the level rule beside `%`, never a share of the peak turned back.
        val base = withStreams(1)
        val channel = base.dayCore!!.channels.single()
        val id = JournalPage.canonical(channel.compoundId)
        val src = base.copy(onBoard = base.onBoard.filter { JournalPage.canonical(it.compoundId) != id } +
            JournalPage.OnBoardLevel(id, "%", 1.0, null, null, null))
        val plot = JournalPage.todayLoad(src)!!
        assertEquals(JournalPage.LoadGrouping.PerCompound, plot.grouping)
        val lane = plot.spec.lanes.single()
        assertEquals("%", lane.unit)
        val peak = JournalPage.peaks(src)[id]!!
        assertTrue("the one peak is not 100, so a conversion would show", kotlin.math.abs(peak - 100.0) > 1e-6)
        // At the stream's highest sample, where the level is above zero.
        val top = channel.rawCanonicalSamples.indices.filter { channel.rawCanonicalSamples[it].isFinite() }
            .maxByOrNull { channel.rawCanonicalSamples[it] }!!
        assertTrue(channel.rawCanonicalSamples[top] > 0f)
        val at = lane.series.single().samples[top].epochMs
        val expected = "${lane.label}\u00A0${com.noop.ui.designsystem.GooseLevelFormat.level(channel.rawCanonicalSamples[top].toDouble())}\u00A0%"
        assertEquals(listOf(expected), com.noop.ui.designsystem.compositeReadingClauses(plot.spec, at))
    }

    /** Red, green and blue, 0 to 255. */
    private fun channels(color: Color) = color.toArgb().let { listOf(it shr 16 and 0xFF, it shr 8 and 0xFF, it and 0xFF) }

    @Test
    fun aOneCompoundLaneNamesItsCompoundInItsInkLiftedForTheCard() {
        // The grounds a caption can stand on, darkest and lightest: a washed card's are the harder ones.
        val grounds = LegibleInk.washedCardGrounds(GooseDarkTokens, Wash.Hero(Signal.Caffeine), 328f, 340f, 102f)
        val src = source("03_dst_transition_week")
        val plot = JournalPage.todayLoad(src, GooseDarkTokens, grounds)!!
        assertEquals(JournalPage.LoadGrouping.PerCompound, plot.grouping)
        assertEquals(2, plot.spec.lanes.size)
        assertEquals("Caffeine · mg", plot.spec.lanes.first { it.id == ClinicalCatalog.CAFFEINE.id }.caption)
        plot.spec.lanes.forEach { lane ->
            val ink = com.noop.ui.designsystem.GooseCompoundColors.forCompound(lane.id, GooseDarkTokens)
            val caption = lane.captionColor
            assertNotNull("${lane.id} is captioned in its own ink", caption)
            assertEquals("${lane.id}: the engine's lift of its ink on the card's grounds", LegibleInk.ink(ink, grounds), caption)
            grounds.forEach { assertTrue("${lane.id} reads 4.5:1 on $it", LegibleInk.contrast(caption!!, it) >= LegibleInk.MINIMUM_CONTRAST) }
            // The hue stays the compound's: the lift only moves each channel toward white on this dark card.
            channels(ink).zip(channels(caption!!)).forEach { (from, to) -> assertTrue("${lane.id} only lifts", to >= from) }
        }
        // Route lanes keep the plot's own caption ink.
        assertTrue(JournalPage.todayLoad(withStreams(5), GooseDarkTokens, grounds)!!.spec.lanes.all { it.captionColor == null })
    }
}
