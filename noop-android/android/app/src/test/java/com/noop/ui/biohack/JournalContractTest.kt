package com.noop.ui.biohack

import com.noop.biohack.pk.Route
import com.noop.data.AdherenceState
import com.noop.data.GoldenSnapshot
import com.noop.data.GoldenSnapshotContract
import com.noop.data.decodeV4
import com.noop.prefs.UnitSystem
import com.noop.corebridge.BehavioursAdapter
import com.noop.ui.designsystem.ProgramCardSpec
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import com.noop.ui.journal.JournalFormat
import com.noop.ui.designsystem.GOOSE_DATE_STEPPER_TAG
import com.noop.ui.designsystem.GOOSE_COMPACT_SWITCH_SEGMENT_TAG
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.ui.today.TodayDialLogic
import com.noop.ui.today.TodayGolden
import com.noop.ui.today.TodayLevels
import com.noop.ui.today.TodayMetricKind
import com.noop.ui.today.TodayMetrics
import com.noop.ui.today.TodayOnBoard
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.height
import androidx.compose.ui.test.performScrollToNode
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.AdherenceState as GridState
import com.noop.ui.designsystem.components.GooseShown

/**
 * Door 2 (`Journal`) on Android against the golden fixtures, the twin of iOS `Door2JournalContractTests`. Every
 * projection is pure, so no window, store or clock is involved: the fixture is the only input.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class JournalContractTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun fixture(id: String): GoldenSnapshot {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return GoldenSnapshotContract.decode(File(dir, "spec/golden-snapshots/$id.json").readText())
    }

    private fun source(id: String) = JournalSources.fromGolden(fixture(id))

    /**
     * The one shared level table. Every row is written the same way in the iPhone's
     * `JournalContractTests.theLevelFormatterPrintsTheSameStringsAsAndroid`, and the two must stay the same table:
     * one number, one string, both phones. Both round the exact binary value half to even, so the near-ties below
     * (which Java's `Formatter` rounded half up on `Double.toString`'s digits) print one string too.
     */
    private val sharedLevelTable = listOf(
        0.0 to "0",
        0.00004 to "<0.0001",          // positive, but four decimals round it to zero: never printed as `0`
        0.0163 to "0.016",             // two significant figures
        0.016293526803 to "0.016",     // fixture 06's ethanol level at 21:30 for a 92 kg man
        0.25 to "0.25",
        0.5 to "0.5",                  // trailing zero dropped, the same way on both phones
        0.96 to "0.96",
        1.0 to "1.0",                  // from 1 to under 10, one decimal
        9.36 to "9.4",
        9.96 to "10.0",                // the branch is chosen by the value, not by what it rounds to
        10.0 to "10",                  // 10 and above, no decimals
        41.2 to "41",
        // Near-ties: rounded from the exact binary value, half to even, on both phones (`0.145` is 0.14499999...).
        0.145 to "0.14",
        0.205 to "0.2",
        0.295 to "0.29",
        1.15 to "1.1",
        1.25 to "1.2",                 // an exact binary tie: half to even
        2.25 to "2.2",                 // an exact binary tie: half to even
        9.95 to "9.9",
        0.995 to "0.99",
        0.00015 to "0.0001",
        12.5 to "12",                  // an exact binary tie: half to even
    )

    @Test
    fun theLevelFormatterPrintsTheSameStringsAsTheiPhone() {
        for ((value, expected) in sharedLevelTable) {
            assertEquals("level($value)", expected, JournalFormat.level(value))
        }
        // The rule this exists for: a level above zero is never printed as zero, so the meter beside it stays lit.
        for ((value, _) in sharedLevelTable.filter { it.first > 0.0 }) {
            assertFalse("level($value) prints as zero", JournalPage.printsZero(JournalFormat.level(value)))
        }
        assertTrue("and exactly zero still prints zero", JournalPage.printsZero(JournalFormat.level(0.0)))
        // Not finite is not a level either, and it must not reach a screen as `NaN`.
        assertEquals("0", JournalFormat.level(Double.NaN))
        assertEquals("0", JournalFormat.level(Double.POSITIVE_INFINITY))
    }

    /**
     * The older Doses surfaces print a level by the deck's rule: it starts in the unit it is given and only steps down,
     * and what is too small to show is never zero. Fails on the old rules: `formatBac2Dec` printed 0.016 as `0.02`, the
     * field printed `0.02 g/dL`, and a tiny mass printed `0 µg`.
     */
    @Test
    fun theOlderDosesSurfacesPrintALevelByTheSameRule() {
        assertEquals("83 mg", formatCanonicalForUnit(83.4, com.noop.biohack.pk.DoseUnit.MG))
        assertEquals("0.36 mg", formatCanonicalForUnit(0.36, com.noop.biohack.pk.DoseUnit.MG))
        assertEquals("2,500 mg", formatCanonicalForUnit(2_500.0, com.noop.biohack.pk.DoseUnit.MG))
        assertEquals("under 0.01 µg", formatCanonicalForUnit(1e-9, com.noop.biohack.pk.DoseUnit.MG))
        assertEquals("0.016 to 0.031 g/dL", formatBacRange2Dec(0.016, 0.0163, 0.031))
        assertEquals("0.016 g/dL", formatBacRange2Dec(0.0163, 0.0163, 0.0163))
        assertEquals("0.016 g/dL est.", com.noop.ui.designsystem.field.formatTelemetryLevel(0.016293526803, "g/dL"))
        // The field's axis ticks are a scale, not a reading, and keep their own number.
        assertEquals("0.02 g/dL", com.noop.ui.designsystem.field.formatTelemetryAmount(0.016293526803, "g/dL"))
    }

    @Test
    fun theAlcoholDeckRowPrintsItsLevelAndKeepsItsMeter() {
        val src = source("06_alcohol_with_body")
        val ethanol = JournalPage.exposureLines(src).single { it.id == "ethanol" }
        // 0.016293526803 g/dL at 21:30 for the fixture's 92 kg male body. The old `1 decimal under 10` rule printed
        // `0.0` here and dropped the meter with it; this is the whole of item 1 in one row.
        assertEquals("0.016", ethanol.amountText)
        assertEquals("g/dL est.", ethanol.unit)
        assertEquals(0.016293526803117582, ethanol.meterValue!!, 1e-9)
        // ...and the next line is still the clear time, which is the check that tells the two bodies apart.
        assertEquals("Below threshold 22:43", ethanol.next)
        // The meter shows the level now over the compound's own day peak: alcohol 0.571 lights 18 of 32, caffeine 0.243
        // lights 8, the same as the iPhone's deck. The heading counts the core's rows, the number Today's line prints.
        val lines = JournalPage.exposureLines(src)
        assertEquals(0.57112, ethanol.meterShare!!, 1e-4)
        assertEquals(18, ethanol.litLeds)
        assertEquals(8, lines.single { it.id == "caffeine" }.litLeds)
        assertEquals(2, lines.count { it.onBoard })
        // Fixture 01: nine of its ten deck lines are on board (the due magnesium is listed and not counted), as
        // Today's line says `9 on board`.
        assertEquals(9, JournalPage.exposureLines(source("01_twelve_simultaneous_multi_route")).count { it.onBoard })
    }

    @Test
    fun zeroCompoundsIsACalmEmptyStateWithNoDummyCompound() {
        val src = source("00_zero_compounds")
        assertEquals(emptyList<JournalPage.ExposureLine>(), JournalPage.exposureLines(src))
        assertNull("no plot at all, not a flat 0.0 mg line", JournalPage.exposureHero(src))
        assertTrue(JournalPage.dueRows(src).isEmpty())
        assertTrue(JournalPage.programCards(src).isEmpty())
        assertTrue(JournalPage.vialLines(src).isEmpty())
        assertNull("nothing scheduled draws no grid", JournalPage.adherenceGrid(src))
    }

    @Test
    fun twelveCompoundsAreAllKeptWithNoTakeFourClipping() {
        val snapshot = fixture("01_twelve_simultaneous_multi_route")
        val src = JournalSources.fromGolden(snapshot)
        val lines = JournalPage.exposureLines(src)
        assertEquals("9 on board plus magnesium, due with no curve", 10, lines.size)
        val onBoard = snapshot.substances.onBoard.map { JournalPage.canonical(it.compoundId) }.toSet()
        assertTrue(lines.map { it.id }.containsAll(onBoard))
        assertTrue("magnesium is due and has no curve", lines.any { it.id == "magnesium_glycinate" && it.amountText == null && it.next != null })
        assertEquals("one line per compound", lines.size, lines.map { it.id }.toSet().size)

        val hero = JournalPage.exposureHero(src)!!
        assertEquals("every overlay lane is drawn", snapshot.pkOverlay.lanes.size, JournalPage.heroSeriesCount(hero))
        assertTrue("more than three compounds share route-family lanes", hero.lanes.size in 1..3)
        assertTrue(hero.lanes.all { it.label.contains(" · ") })
        assertTrue("Now is marked", hero.markers.any { it.label == "Now" })
    }

    @Test
    fun theBedHeroPrintsTheNumberTodaysRowPrints() {
        val snapshot = fixture("01_twelve_simultaneous_multi_route")
        val hero = JournalPage.bedHero(JournalSources.fromGolden(snapshot))!!
        assertEquals("the same amount as Today's row", caffeineOnToday(TodayGolden.snapshot(snapshot)), "${hero.amount} mg est.")
        assertEquals("48", hero.amount)
        assertEquals("mg", hero.unit)
        val bed = JournalFormat.clock(snapshot.today.bedtimeEpochSec, ZoneId.of(snapshot.timeZoneId))
        assertEquals("Caffeine at bed · $bed", hero.caption)
        assertTrue("24-hour clock", Regex("""\d{2}:\d{2}""").matches(bed))
    }

    @Test
    fun belowHalfAMilligramAtBedThereIsNoHeroAndNeverAZero() {
        val src = source("01_twelve_simultaneous_multi_route")
        val core = src.dayCore!!
        fun at(mg: Double) = JournalPage.bedHero(src.copy(dayCore = core.copy(caffeineAtBedtimeMg = mg)))
        assertNull(at(0.49))
        assertNull(at(0.0))
        assertNull(at(Double.NaN))
        assertNull("no Core answer, no hero", JournalPage.bedHero(src.copy(dayCore = null)))
        assertNull("zero compounds, no hero", JournalPage.bedHero(source("00_zero_compounds")))
        // Round 8: from 1 mg whole milligrams, half to even on the exact value (as the iPhone's `%.0f`); under 1 mg the
        // level formatter, so the 0.5 mg the line shows from reads `0.5`, never `0` (round 7 printed `0` and drew no
        // hero there, against the rule that shows it). Fails on a whole number under 1 mg or a tie rounded up.
        assertEquals("0.5", TodayDialLogic.atBedMilligrams(0.5))
        assertEquals("0.5", at(0.5)?.amount)
        assertEquals("0.96", at(0.96)?.amount)
        assertEquals("1", at(1.0)?.amount)
        assertEquals("2", at(1.5)?.amount)
        assertEquals("16", at(16.5)?.amount)
        assertEquals("17", at(16.51)?.amount)
        assertEquals("Today's own number", TodayDialLogic.atBedMilligrams(16.5), at(16.5)?.amount)
    }

    /** The deck's heading and Today's line count one day from one source: the core's on-board rows. */
    @Test
    fun theDeckAndTodayCountOnBoardFromOneSource() {
        for ((id, n) in listOf("06_alcohol_with_body" to 2, "01_twelve_simultaneous_multi_route" to 9)) {
            val snapshot = fixture(id)
            assertEquals(id, n, JournalPage.onBoardIds(JournalSources.fromGolden(snapshot)).size)
            val today = TodayGolden.core(snapshot)
            assertEquals(id, n, TodayOnBoard(today.core, TodayLevels(today), null, isToday = true, now = snapshot.today.nowEpochSec, zone = ZoneId.of("UTC")).rows.size)
        }
    }

    @Test
    fun v4OverflowPreservesFullPreTruncationChannelMembership() {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots/v4").isDirectory) dir = dir.parentFile
        val v4 = GoldenSnapshotContract.decodeV4(File(dir, "spec/golden-snapshots/v4/08_channel_overflow_18c.json").readText())
        val src = JournalSources.fromGoldenV4(v4)
        val membership = requireNotNull(src.membership)
        assertEquals(15, membership.onBoardIds.size)
        assertEquals(2, membership.ringedIds.size)
        assertEquals(12, membership.sampledChannelIds.size)
        assertEquals(3, membership.omittedChannelIds.size)
        assertEquals("15 on board · 2 ringed · 12 sampled · 3 omitted", membership.summaryLine)
        assertEquals(15, JournalPage.onBoardIds(src).size)
        assertTrue(membership.omittedChannelIds.containsAll(listOf("semaglutide_sc", "l_theanine", "ashwagandha")))
        assertEquals(12, v4.adherenceSummary.totalTakenItems)
        assertEquals(13, v4.adherenceSummary.totalDueItems)
        assertEquals("Left quad", JournalPage.siteLabel(com.noop.data.InjectionSiteCode.LEFT_QUAD))
        assertFalse(JournalPage.exposureLines(src).any { it.halfLifeText?.contains("t½") == true })
    }

    private fun caffeineOnToday(snapshot: GooseTodaySnapshot): String? {
        val facts = TodayGolden.facts(fixture("06_alcohol_with_body"), snapshot)
        return (TodayMetrics.rows(facts).single { it.kind == TodayMetricKind.CaffeineAtBed }.shown as? GooseShown.Value)?.readout?.text
    }

    /**
     * Today's row and the hero of Doses read one field of the core, `caffeineAtBedtimeMg`, whatever is on board. The iPhone pins the same
     * (`TodayContractTests.todayAndDosesReadOneCaffeineAtBed`).
     */
    @Test
    fun todayAndDosesAgreeOnTheCaffeineAtBed() {
        val snapshot = fixture("06_alcohol_with_body")
        val base = TodayGolden.core(snapshot)
        val today = TodayGolden.snapshot(snapshot).copy(
            todayCore = base.copy(core = base.core.copy(caffeineAtBedtimeMg = 0.6, onBoard = com.noop.core.CoreGooseWire.OnBoardAnswer())),
        )
        assertEquals("0.6 mg est.", caffeineOnToday(today))

        val src = JournalSources.fromGolden(snapshot)
        val doses = src.copy(onBoard = emptyList(), dayCore = src.dayCore!!.copy(caffeineAtBedtimeMg = 0.6, channels = listOf(JournalPage.DayChannel("caffeine", listOf(100f, 3f, 2f)))))
        assertEquals("0.6", JournalPage.bedHero(doses)?.amount)
        assertEquals("the deck counts nothing on board", 0, JournalPage.exposureLines(doses).count { it.onBoard })
        assertNull(JournalPage.bedHero(doses.copy(dayCore = doses.dayCore!!.copy(caffeineAtBedtimeMg = 0.4))))
    }

    @Test
    fun everyPercentOfPeakOnDosesSharesOneDenominator() {
        for (id in listOf("01_twelve_simultaneous_multi_route", "03_dst_transition_week")) {
            val snapshot = fixture(id)
            val src = JournalSources.fromGolden(snapshot)
            // Start at the wire. Only on-board tracks contribute a river peak, but a historical
            // overlay and a day stream can still have samples when nothing is currently on board.
            val onBoard = snapshot.substances.onBoard.map { it.compoundId }.toSet()
            val peaks = buildList<Pair<String, Double>> {
                snapshot.substances.rivers.filter { it.compoundId in onBoard }.forEach {
                    add(it.compoundId to it.peakCanonical)
                }
                snapshot.pkOverlay.lanes.forEach { add(it.compoundId to it.peakCanonical) }
                snapshot.today.channels.forEach { channel ->
                    GoldenSnapshotContract.samples(channel.rawCanonicalSamples).filter { it.isFinite() }.maxOrNull()?.let {
                        add(channel.compoundId to it.toDouble())
                    }
                }
            }.filter { it.second.isFinite() && it.second > 0.0 }
                .groupBy({ it.first }, { it.second }).mapValues { it.value.max() }
            assertEquals(id, peaks, JournalPage.peaks(src))
            // Nothing the page draws stands above its compound's one peak: the track's peak, nor today's day stream.
            src.onBoard.forEach { o -> o.peakCanonical?.let { assertTrue("$id ${o.compoundId}", it <= peaks.getValue(o.compoundId) + 1e-9) } }
            src.dayCore!!.channels.forEach { c ->
                c.rawCanonicalSamples.filter { it.isFinite() }.maxOrNull()?.takeIf { it > 0f }?.let {
                    assertTrue("$id ${c.compoundId} day stream", it.toDouble() <= peaks.getValue(c.compoundId) + 1e-6)
                }
            }
            // The level's full scale is that one peak (a meter with a day stream reads its day share, `meterShare`).
            val lines = JournalPage.exposureLines(src)
            assertEquals(id, onBoard, lines.filter { it.onBoard }.map { it.id }.toSet())
            lines.forEach { line ->
                if (line.id in onBoard) {
                    assertEquals("$id ${line.id}", peaks.getValue(line.id), line.meterPeak)
                } else {
                    assertNull(line.level)
                    assertNull(line.meterValue)
                    assertNull(line.meterPeak)
                    assertNull(line.meterShare)
                    assertEquals(0, line.litLeds)
                }
            }
            if (id == "03_dst_transition_week") {
                assertEquals(setOf("caffeine"), onBoard)
                assertEquals(0.06137549335792235, peaks.getValue("melatonin_er"), 1e-12)
                val due = lines.single { it.id == "melatonin_er" }
                assertEquals(Route.ORAL, due.badge.route)
                assertTrue(due.next != null)
                assertNull(due.lastDoseEpochSec)
            }
            // The 7 d chart: the plotted percent times the one peak gives back the overlay's level; nothing exceeds 100.
            val hero = requireNotNull(JournalPage.exposureHero(src))
            val lanes = snapshot.pkOverlay.lanes.associateBy { JournalPage.canonical(it.compoundId) }
            assertEquals(id, lanes.keys, hero.lanes.flatMap { it.series }.map { it.id }.toSet())
            val index = snapshot.pkOverlay.epochsSec.withIndex().associate { (i, t) -> t * 1_000L to i }
            hero.lanes.flatMap { it.series }.forEach { series ->
                val lane = lanes.getValue(series.id)
                val peak = peaks.getValue(series.id)
                series.samples.forEach { sample ->
                    val plotted = sample.value ?: return@forEach
                    assertTrue("$id ${series.id} plots $plotted %", plotted <= 100.0 + 1e-9)
                    val level = lane.percentOfPeak[index.getValue(sample.epochMs)] * lane.peakCanonical / 100.0
                    assertEquals("$id ${series.id} at ${sample.epochMs}", level, plotted * peak / 100.0, 1e-9 * maxOf(1.0, level))
                }
            }
        }
    }

    @Test
    fun theDueStackCarriesTheHundredUnitDrawAndTheAdvisorSite() {
        val rows = JournalPage.dueRows(source("01_twelve_simultaneous_multi_route"))
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals(2, row.stackCount)
        // Both upper sites had a needle this week, whatever was in it. Lower right had none.
        assertEquals("Abdomen LR", row.site)
        assertEquals("5 mg at 5 mg/mL is 100 U on a U-100 syringe", "Tirzepatide 10 mg vial · 100 U", row.draw)
        assertTrue(row.title.contains("Tirzepatide"))
        assertEquals("a stack undo window is 15 minutes", 15 * 60_000L, JournalPage.undoWindowMs(row.stackCount))
        assertEquals("a single dose undo window is 5 seconds", 5_000L, JournalPage.undoWindowMs(1))
    }

    @Test
    fun everyLevelOnBoardIsPrintedAndADecayedOneIsNotRoundedAway() {
        val lines = JournalPage.exposureLines(source("01_twelve_simultaneous_multi_route"))
        // A row exists only for what the core says is on board, so no row on this deck may print as zero.
        for (line in lines.filter { it.amountText != null }) {
            assertFalse("${line.id} prints ${line.amountText}", JournalPage.printsZero(line.amountText!!))
        }
        // A very small level against a 1 mg scale still lights one LED; 6.14e-78 casts to 0f without the guard.
        assertEquals(1, JournalPage.litLeds(1.4755e-06, 1.0))
        assertEquals(1, JournalPage.litLeds(6.14e-78, 1.0))
        assertTrue(com.noop.ui.designsystem.normalize(6.14e-78, 0.0..1.0)!! > 0f)
        assertEquals(0f, com.noop.ui.designsystem.normalize(0.0, 0.0..1.0)!!, 0f)
        val caffeine = lines.single { it.id == "caffeine" }
        assertEquals("83", caffeine.amountText)
        assertTrue("an active compound lights its share", caffeine.litLeds in 1..32)
        assertEquals("Below threshold is the Core's clear time", true, caffeine.next?.startsWith("Below threshold"))
        // GooseMeter's own rule on both phones: none at zero, max(1, round(32 x value / peak)) above it.
        assertEquals(16, JournalPage.litLeds(50.0, 100.0))
        assertEquals(0, JournalPage.litLeds(0.0, 100.0))
        assertEquals(0, JournalPage.litLeds(5.0, null))
        assertEquals("a sliver left is one LED, never none (round(32 x 1e-6) is 0)", 1, JournalPage.litLeds(1e-6, 1.0))
        assertEquals("full only when it rounds to full", 32, JournalPage.litLeds(2.0, 1.0))
    }

    @Test
    fun aLineThatPrintsZeroIsStillTheCompactKindAndNoFixtureMakesOneNow() {
        val src = source("01_twelve_simultaneous_multi_route")
        val lines = JournalPage.exposureLines(src)
        val tirzepatide = lines.single { it.id == "tirzepatide_sc" }
        assertFalse("a compound above zero keeps its full row", tirzepatide.isCompact)
        assertTrue("and its meter", (tirzepatide.meterValue ?: 0.0) > 0.0)
        // The compact line is what a compound with nothing left gets.
        val cleared = src.copy(onBoard = src.onBoard.map { if (JournalPage.canonical(it.compoundId) == "tirzepatide_sc") it.copy(activeNowCanonical = 0.0) else it })
        assertTrue("a compound with nothing left is the compact kind", JournalPage.exposureLines(cleared).single { it.id == "tirzepatide_sc" }.isCompact)
        // No golden row prints zero: the core sends rows for what is on board only.
        assertTrue("no golden line prints zero any more", lines.none { it.isCompact })
        assertFalse("a compound with no curve is not a cleared one", lines.single { it.id == "magnesium_glycinate" }.isCompact)
    }

    @Test
    fun theCompactLineIsOneTargetRowAndStillOpensItsCompound() {
        // A row with nothing left, made by hand: the core sends rows for what is on board only.
        val src = source("01_twelve_simultaneous_multi_route")
        val undosed = JournalPage.OnBoardLevel("liraglutide_sc", "mg", 0.0, null, null, null)
        val lines = JournalPage.exposureLines(src.copy(onBoard = src.onBoard + undosed))
        assertEquals(listOf("liraglutide_sc"), lines.filter { it.isCompact }.map { it.id })
        var opened: String? = null
        compose.setContent { GooseTheme { OnBoardDeckPage(lines) { opened = it } } }
        val row = compose.onNodeWithTag("$DOOR2_COMPACT_ENTRY_TAG.liraglutide_sc")
        assertEquals("one 48 dp row", 48f, row.getUnclippedBoundsInRoot().height.value, 0.5f)
        row.performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals("liraglutide_sc", opened)
        compose.onAllNodesWithTag("$DOOR2_COMPACT_ENTRY_TAG.tirzepatide_sc").assertCountEquals(0)
    }

    @Test
    fun aCompoundCountIsSaidAsItIsWritten() {
        val snapshot = fixture("01_twelve_simultaneous_multi_route")
        val hero = JournalPage.exposureHero(JournalSources.fromGolden(snapshot))!!
        assertEquals("${com.noop.biohack.format.GooseFormatter.compounds(JournalPage.heroSeriesCount(hero))}, each as a share of its own peak", hero.spoken)
    }

    @Test
    fun routeBadgesNeverGuessARouteForAnUnknownCompound() {
        val src = source("01_twelve_simultaneous_multi_route")
        assertEquals("SC", JournalPage.routeBadge("tirzepatide_sc", src).routeShort)
        assertEquals("Oral", JournalPage.routeBadge("caffeine", src).routeShort)
        // The fixture's custom compounds carry no route and no dose names one: the badge says so, never guessing from the id.
        assertEquals("Route not logged", JournalPage.routeBadge("testosterone_cyp_im", src).routeShort)
        assertEquals("Route not logged", JournalPage.routeBadge("my_own_compound", src).routeShort)
    }

    @Test
    fun theVialBenchPrintsMassAndVolumeApartWithExpiry() {
        val vials = JournalPage.vialLines(source("01_twelve_simultaneous_multi_route"))
        assertEquals(4, vials.size)
        val tirz = vials.single { it.compoundId == "tirzepatide_sc" }
        assertEquals("5 mg/mL", tirz.concentration)
        assertEquals("100 units, 1 mL on U-100", tirz.draw)
        assertEquals("1 dose left", tirz.dosesLeft)
        // 7.5 mg gives today's 5 mg and not the 5 mg of a week later.
        assertTrue("${tirz.runsOut}", "15 Mar" in tirz.runsOut.orEmpty())
        assertTrue("${tirz.useBy}", "28 Mar" in tirz.useBy.orEmpty())
        assertEquals("7.5 mg left of 10 mg", tirz.remaining)
        val sema = vials.single { it.compoundId == "semaglutide_sc" }
        assertTrue("low is a named flag, never colour alone", "Low" in sema.flags)
        assertEquals(28, JournalPage.RECONSTITUTED_SHELF_DAYS)
    }

    @Test
    fun programsCarryTheCoreRollupAndCalibrateWhenAbstained() {
        val src = source("01_twelve_simultaneous_multi_route")
        val card = JournalPage.programCards(src).single()
        assertEquals(ProgramCardSpec.Kind.OnOffCycle, card.kind)
        assertEquals("GLP-1 titration", card.title)
        assertEquals("5 on · 2 off", card.phase)
        assertEquals(4, card.adherencePercent)
        assertEquals(-1.44, card.baselineDelta!!, 1e-9)
        assertEquals("kg", card.deltaUnit)
        val lines = JournalPage.rollupLines(src.rollups.single())
        assertEquals("−1.4 kg", lines.first { it.title == "Weight" }.value)
        // Whoever reads weights in pounds reads them so here too, on the card and in the list.
        assertEquals("−3.2 lb", lines.first { it.title == "Weight" }.shown(UnitSystem.IMPERIAL))
        assertEquals("−1.4 kg", lines.first { it.title == "Weight" }.shown(UnitSystem.METRIC))
        val pounds = JournalPage.programCards(src.copy(massSystem = UnitSystem.IMPERIAL)).single()
        assertEquals("lb", pounds.deltaUnit)
        assertEquals(-3.17, pounds.baselineDelta!!, 0.01)
        assertEquals("Calibrating", JournalPage.rollupLines(null).single().value)
    }

    @Test
    fun theAdherenceGridDrawsAPlannedDayAsPlanned() {
        val snapshot = fixture("03_dst_transition_week")
        val src = JournalSources.fromGolden(snapshot)
        val grid = JournalPage.adherenceGrid(src)!!
        val byDay = grid.days.toMap()
        snapshot.adherenceSummary.days.filter { it.stateCode == AdherenceState.FUTURE_PLANNED }.forEach {
            assertEquals(GridState.FuturePlanned, byDay[LocalDate.parse(it.dayIso)])
        }
        // Today, with one of its two doses taken, is still planned: the core calls no day partial while a dose can be taken.
        assertEquals("1 of 2", JournalPage.dayDrawer(src, LocalDate.parse("2026-03-08")).lines.toMap()["Taken"])
        val future = snapshot.adherenceSummary.days.last { it.stateCode == AdherenceState.FUTURE_PLANNED }
        val drawer = JournalPage.dayDrawer(src, LocalDate.parse(future.dayIso))
        assertEquals("Planned", drawer.lines.toMap()["Status"])
    }

    @Test
    fun adherenceStatesStayDistinct() {
        val src = source("01_twelve_simultaneous_multi_route")
        val grid = JournalPage.adherenceGrid(src)!!
        assertEquals(5, grid.days.count { it.second == GridState.Missed })
        assertEquals(1, grid.days.count { it.second == GridState.Complete })
        val drawer = JournalPage.dayDrawer(src, LocalDate.parse("2026-03-07")).lines.toMap()
        assertEquals("1 of 1", drawer["Taken"])
        assertEquals("3 logged", drawer["Unscheduled"])
        assertEquals("Abdomen UL", drawer["Sites"])
    }

    @Test
    fun aLateNightLogWithNothingDueDrawsNoGridAndIsNamedInTheDrawer() {
        val src = source("05_late_night_0215_log")
        assertNull(JournalPage.adherenceGrid(src))
        val extra = src.adherence!!.days.single { it.stateCode == AdherenceState.UNSCHEDULED_EXTRA }
        val drawer = JournalPage.dayDrawer(src, LocalDate.parse(extra.dayIso)).lines.toMap()
        assertEquals("Nothing scheduled", drawer["Status"])
        assertEquals("${extra.unscheduledCount} logged", drawer["Unscheduled"])
    }

    @Test
    fun pkCoveredBehavioursDeriveFromDosesOnTheBiologicalDay() {
        val zone = ZoneId.of("Australia/Perth")
        fun at(day: String, hh: Int, mm: Int) = ZonedDateTime.of(LocalDate.parse(day).atTime(hh, mm), zone).toEpochSecond()
        val doses = listOf(
            BehavioursAdapter.DoseIntakeFact("c1", "caffeine", 150.0, "mg", at("2026-03-07", 9, 0)),
            BehavioursAdapter.DoseIntakeFact("c2", "caffeine", 50.0, "mg", at("2026-03-07", 14, 30)),
            BehavioursAdapter.DoseIntakeFact("e1", "ethanol", 14.0, "g", at("2026-03-07", 20, 0)),
            // 02:15 on the 8th belongs to the 7th's biological day.
            BehavioursAdapter.DoseIntakeFact("m1", "magnesium_glycinate", 400.0, "mg", at("2026-03-08", 2, 15)),
            BehavioursAdapter.DoseIntakeFact("t1", "l_theanine", 200.0, "mg", at("2026-03-07", 9, 0)),
            BehavioursAdapter.DoseIntakeFact("c3", "caffeine", 100.0, "mg", at("2026-03-08", 9, 0)),
        )
        val derived = BehavioursAdapter.deriveDoseBehaviours(doses, "2026-03-07", zone)
        assertEquals(listOf("caffeine", "alcohol", "magnesium"), derived.map { it.id })
        val caffeine = derived.first()
        assertEquals("150 mg 09:00 · 50 mg 14:30", caffeine.detail)
        assertEquals(listOf("c1", "c2"), caffeine.doseIds)
        assertEquals("Auto from Doses", caffeine.provenance)
        assertFalse("theanine answers no behaviour", derived.any { "t1" in it.doseIds })
        // Undoing a dose removes its answer: the derivation reads the doses every time.
        assertFalse(BehavioursAdapter.deriveDoseBehaviours(doses.filterNot { it.id == "e1" }, "2026-03-07", zone).any { it.id == "alcohol" })
        assertTrue(BehavioursAdapter.normalizeWordKey("Did you drink any alcohol?") in BehavioursAdapter.replacedQuestionKeys)
        // The check-in withdraws the toggles the doses answered, and keeps the rest.
        assertTrue(BehavioursAdapter.isAnsweredByDerivedDoses("Caffeine", derived))
        assertTrue(BehavioursAdapter.isAnsweredByDerivedDoses("Did you drink any alcohol?", derived))
        assertFalse(BehavioursAdapter.isAnsweredByDerivedDoses("Late meal", derived))
        assertFalse(BehavioursAdapter.isAnsweredByDerivedDoses("Nicotine", derived))
    }

    @Test
    fun aCalibratingDoseDetailIsOneMeterNotRepeatedRows() {
        val calibrating = com.noop.ui.designsystem.CalibrationProgressSpec(
            current = 5,
            required = 14,
            isMet = false,
            labelKind = com.noop.ui.designsystem.CalibrationLabelKind.InterferometerNights,
        )
        assertEquals(5, calibrating.current)
        assertEquals(14, calibrating.required)
        assertFalse(calibrating.isMet)
        assertTrue(calibrating.copy(current = 14, isMet = true).isMet)
    }

    @Test
    fun everyFixtureProjectsWithoutThrowing() {
        listOf(
            "00_zero_compounds", "01_twelve_simultaneous_multi_route", "02_sparse_90d_gaps_missing_spo2",
            "03_dst_transition_week", "04_uncalibrated_night2_baseline", "05_late_night_0215_log",
        ).forEach { id ->
            val src = source(id)
            JournalPage.exposureLines(src); JournalPage.exposureHero(src); JournalPage.dueRows(src); JournalPage.programCards(src)
            JournalPage.vialLines(src); JournalPage.adherenceGrid(src)
        }
    }

    @Test
    fun theFixtureDoorRendersACalmEmptyStateForZeroCompounds() {
        compose.setContent { GooseTheme { JournalFixtureScreen(fixture("00_zero_compounds")) } }
        // The door mounts live Doses' Now: the date bar, the headline row (no number: nothing at bed) with the switch,
        // then the empty day where the chart card and the deck would be.
        compose.onNodeWithTag(GOOSE_DATE_STEPPER_TAG).assertExists()
        compose.onNodeWithTag(DOSES_HEADLINE_TAG).assertExists()
        compose.onNodeWithTag(DOOR2_MODE_TAG).assertExists()
        compose.onAllNodesWithTag(DOSES_BED_HERO_TAG).assertCountEquals(0)
        compose.onNodeWithTag(SUBSTANCES_EMPTY_DAY_TAG).assertExists()
        compose.onAllNodesWithTag(DOSES_HERO_TAG).assertCountEquals(0)
        compose.onAllNodesWithTag(DOSES_CLEARANCE_ROW_TAG).assertCountEquals(0)
    }

    @Test
    fun theFixtureDoorRendersTwelveCompoundsTheDrawAndThePrograms() {
        compose.setContent { GooseTheme { JournalFixtureScreen(fixture("01_twelve_simultaneous_multi_route")) } }
        // Live Doses' Now, in its order: the date bar, the headline row with Today's 48 mg at bed, then the chart card.
        val bar = compose.onNodeWithTag(GOOSE_DATE_STEPPER_TAG).getUnclippedBoundsInRoot()
        val headline = compose.onNodeWithTag(DOSES_HEADLINE_TAG).getUnclippedBoundsInRoot()
        val chart = compose.onNodeWithTag(DOSES_HERO_TAG).getUnclippedBoundsInRoot()
        assertTrue("the headline row follows the date bar", headline.top >= bar.bottom)
        assertTrue("the chart card follows the headline row and Due now", chart.top >= headline.bottom)
        // The chart card is live Doses' own: it opens on Today, drawn from the fixture's eleven day streams by route.
        compose.onNodeWithTag("$GOOSE_COMPACT_SWITCH_SEGMENT_TAG.${JournalPage.LoadRange.Today.id}").assertIsSelected()
        compose.onNodeWithTag("$GOOSE_COMPACT_SWITCH_SEGMENT_TAG.${JournalPage.LoadRange.Week.id}").assertExists()
        compose.onNodeWithText(JournalPage.todayLoad(source("01_twelve_simultaneous_multi_route"))!!.caption).assertExists()
        compose.onNodeWithTag(DOSES_BED_HERO_TAG).assertExists()
        compose.onNodeWithContentDescription("Caffeine at bed", substring = true).assertExists()
        // The sentence replaces the hero's own semantics, so the drawn caption is found in the unmerged tree: the
        // caption the door's own hero gives (`Caffeine at bed · ` and the fixture's bed clock).
        val caption = JournalPage.bedHero(source("01_twelve_simultaneous_multi_route"))!!.caption
        compose.onNodeWithText(caption, useUnmergedTree = true).assertExists()
        // The on-board count is printed once, on the deck's heading.
        compose.onNode(androidx.compose.ui.test.hasScrollToIndexAction()).performScrollToNode(androidx.compose.ui.test.hasTestTag(DOSES_CLEARANCE_ROW_TAG))
        compose.onAllNodesWithText("On board", substring = true, ignoreCase = true, useUnmergedTree = true).assertCountEquals(1)
        compose.onNode(androidx.compose.ui.test.hasScrollToIndexAction()).performScrollToNode(androidx.compose.ui.test.hasTestTag(DOSES_HEADLINE_TAG))
        compose.onNodeWithText("100 U", substring = true, useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Abdomen LR", substring = true, useUnmergedTree = true).assertExists()
        compose.onNodeWithTag(DOOR2_MODE_TAG).assertExists()
        compose.onNodeWithText("Programs").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("GLP-1 titration", substring = true, useUnmergedTree = true).assertExists()
        compose.onNode(androidx.compose.ui.test.hasScrollToIndexAction()).performScrollToNode(androidx.compose.ui.test.hasTestTag(DOOR2_VIAL_BENCH_TAG))
        compose.onNodeWithTag(DOOR2_VIAL_BENCH_TAG).assertExists()
        compose.onAllNodes(hasText("5 mg/mL", substring = true), useUnmergedTree = true).fetchSemanticsNodes().let {
            assertTrue("the tirzepatide vial prints its strength", it.isNotEmpty())
        }
    }

    @Test
    fun aDueRowCarriesTheClockAndTheOverdueFlagApart() {
        val base = source("01_twelve_simultaneous_multi_route")
        val item = base.due.first().items.first()
        val hourAgo = base.nowEpochSec - 3_600
        // Live Doses gives only Core's worded label; the fixture gives the instant.
        val src = base.copy(due = listOf(
            JournalPage.DueStack("due.late", "Late", null, "Overdue 08:00", listOf(item)),
            JournalPage.DueStack("due.now", "Now", null, "Due 09:00", listOf(item)),
            JournalPage.DueStack("due.next", "Next", null, "Next in 5 days", listOf(item)),
            JournalPage.DueStack("due.past", "Past", hourAgo, null, listOf(item), phase = com.noop.core.CoreBiohack.DueSlotPhase.OVERDUE),
        ))
        val rows = JournalPage.dueRows(src, taken = setOf("due.past")).associateBy { it.id }
        assertEquals("08:00", rows.getValue("due.late").due)
        assertTrue(rows.getValue("due.late").overdue)
        assertEquals("09:00", rows.getValue("due.now").due)
        assertFalse(rows.getValue("due.now").overdue)
        // DOSES-104: a dose five days away is not offered under "Due now". The deck says when it is next.
        assertFalse("due.next" in rows)
        assertEquals("Next in 5 days", JournalPage.exposureLines(base.copy(due = src.due.filter { it.id == "due.next" }))
            .single { it.id == JournalPage.canonical(item.compoundId) }.next)
        // A passed instant is overdue until it is taken; the clock never carries the word.
        assertEquals(JournalFormat.clock(hourAgo, src.zone), rows.getValue("due.past").due)
        assertFalse("a taken dose is not overdue", rows.getValue("due.past").overdue)
        assertTrue(JournalPage.dueRows(src).single { it.id == "due.past" }.overdue)
    }

    @Test
    fun theDeckMetaLineSaysEachDueWordOnce() {
        val base = source("01_twelve_simultaneous_multi_route")
        val item = base.due.first().items.first()
        // Four compounds on board, each given one due group of its own, so each line's meta reads its own group.
        val ids = base.onBoard.map { JournalPage.canonical(it.compoundId) }.distinct().take(4)
        assertEquals(4, ids.size)
        val hourAgo = base.nowEpochSec - 3_600
        val src = base.copy(due = listOf(
            JournalPage.DueStack("due.late", "Late", null, "Overdue 08:00", listOf(item.copy(compoundId = ids[0]))),
            JournalPage.DueStack("due.now", "Now", null, "Due 09:00", listOf(item.copy(compoundId = ids[1]))),
            JournalPage.DueStack("due.next", "Next", null, "Next in 5 days", listOf(item.copy(compoundId = ids[2]))),
            JournalPage.DueStack("due.past", "Past", hourAgo, null, listOf(item.copy(compoundId = ids[3])), phase = com.noop.core.CoreBiohack.DueSlotPhase.OVERDUE),
        ))
        val next = JournalPage.exposureLines(src).associate { it.id to it.next }
        // Live Doses' worded labels print as Core wrote them: never `Due Overdue 08:00`, `Due Due 09:00` or `Due Next in …`.
        assertEquals("Overdue 08:00", next[ids[0]])
        assertEquals("Due 09:00", next[ids[1]])
        assertEquals("Next in 5 days", next[ids[2]])
        // A fixture instant that has passed says so, as its due row does.
        assertEquals("Overdue ${JournalFormat.clock(hourAgo, src.zone)}", next[ids[3]])
        // The row and the meta line read one split.
        val rows = JournalPage.dueRows(src).associateBy { it.id }
        assertEquals("08:00", rows.getValue("due.late").due)
        assertTrue(rows.getValue("due.late").overdue)
    }
}
