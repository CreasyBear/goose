package com.noop.ui.today

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import com.noop.core.SampleVariant
import com.noop.corebridge.RRHourQuery
import com.noop.corebridge.TimelineAdapter
import com.noop.ui.cutsText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.RrPaginatedRead
import com.noop.ui.designsystem.RrPlaybackOutput
import com.noop.ui.designsystem.buildRrIntervalsModel
import com.noop.ui.designsystem.components.GoosePlotLabels
import com.noop.analytics.spacetime.computeRrAutonomicFacts
import com.noop.ui.designsystem.instruments.BeatLoomSample
import com.noop.ui.instruments.RrOscilloscopeCore21
import com.noop.ui.presenter.RrOscilloscopePreviewHost
import com.noop.ui.presenter.rrInitialWindowStart
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import com.noop.analytics.spacetime.MicroSleepStage
import com.noop.biohack.DueVial
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.doseRow
import com.noop.biohack.format.dueSince
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.PkDoseInput
import com.noop.ui.presenter.timelineCaffeineFacts
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.data.CannedDue
import com.noop.data.DoseUnitCode
import com.noop.data.GoldenFixtureLoader
import com.noop.data.GoldenSnapshotContract
import com.noop.data.decodeV4
import com.noop.domain.TimedDatum
import com.noop.ui.biohack.CAPTURE_TAKEN_ROW_TAG
import com.noop.ui.capture.GooseCaptureDeck
import com.noop.ui.designsystem.CompositeLaneSpec
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.SpacetimePkTrajectory
import com.noop.ui.designsystem.SpacetimeSeamModel
import com.noop.ui.designsystem.SpacetimeSleepSegment
import com.noop.ui.designsystem.components.GooseDialBand
import com.noop.ui.designsystem.components.GooseDialClock
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.instruments.Timeline36hCore21
import com.noop.ui.instruments.TimelineGapStrip
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import com.noop.ui.presenter.CaptureMode
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Today against the golden fixtures. The iPhone's twin is `TodayContractTests.swift`, on the same files and the same numbers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TodayContractTest {
    @get:org.junit.Rule val sessionClock = com.noop.domain.SessionClockRule()
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun installSeam() {
        FakeCoreBiohackSeam.install()
    }

    @After
    fun tearDownSeam() {
        FakeCoreBiohackSeam.uninstall()
    }

    private fun golden(id: String) = TodayTestDay.golden(id)

    /**
     * Fixture 06 (two 14 g drinks at 19:00 and 20:30 UTC, the recorded 92 kg male body). A finger on the dial reads the level at its own
     * moment. By hand, from Core's samples: 0.0162943 g/dL at 21:30, 0.0164862 at 21:29 and 0.0136932 at 21:44.
     */
    @Test
    fun fixture06TheDialReadsTheLevelAtTheMomentUnderTheFinger() {
        val s = golden("06_alcohol_with_body")
        val now = 1_773_005_400L // 21:30 UTC on 2026-03-08, the fixture's `now`
        assertEquals(now, s.today.nowEpochSec)
        val levels = TodayLevels(TodayGolden.core(s))
        for ((moment, level) in listOf(now to 0.0162943, now - 60 to 0.0164862, now + 14 * 60 to 0.0136932)) {
            // Nobody measured a heart rate in this file, so the level is all there is to read.
            val (name, shown) = TodayDialModel.read(moment, emptyList(), levels, "ethanol").single()
            assertEquals("Alcohol", name)
            assertEquals("$moment", GooseShown.Value(GooseFormatter.bloodAlcohol(level)), shown)
        }
    }

    /** A finger on the dial reads the heart rate first, then the compound on the ring. The iPhone pins the same order. */
    @Test
    fun theDialReadsTheHeartRateThenTheCompound() {
        val s = golden("06_alcohol_with_body")
        val moment = s.today.nowEpochSec / 300 * 300
        val read = TodayDialModel.read(moment + 40, listOf(TimedDatum(moment, 61.0)), TodayLevels(TodayGolden.core(s)), "caffeine")
        assertEquals(listOf("Heart rate", "Caffeine"), read.map { it.first })
        assertEquals(GooseShown.Value(GooseFormatter.heartRate(61.0)), read.first().second)
    }

    /** What is on board is the core's list, every compound of it, and each has its level. Journal counts the same ones. */
    @Test
    fun theOnBoardRowsAreTheCoresList() {
        for ((id, count) in listOf("06_alcohol_with_body" to 2, "01_twelve_simultaneous_multi_route" to 9)) {
            val s = golden(id)
            val base = TodayGolden.core(s)
            val rows = TodayOnBoard(base.core, TodayLevels(base), null, isToday = true, now = s.today.nowEpochSec, zone = ZoneId.of(s.timeZoneId)).rows
            assertEquals(id, count, rows.size)
            assertEquals(id, JournalPage.onBoardIds(JournalSources.fromGolden(s)).toSet(), rows.map { it.id }.toSet())
            assertTrue(id, rows.all { it.shown is GooseShown.Value && it.name.isNotEmpty() })
        }
        // Fixture 08 of the fourth format: fifteen on board and twelve curves, which the list is never cut to.
        val overflow = GoldenSnapshotContract.decodeV4(File(TodayTestDay.root(), "spec/golden-snapshots/v4/08_channel_overflow_18c.json").readText())
        val membership = overflow.today.membership
        assertEquals(listOf(15, 12, 3), listOf(membership.onBoardIds, membership.sampledChannelIds, membership.omittedChannelIds).map { it.size })
        val base = TodayGolden.core(golden("06_alcohol_with_body")).let {
            it.copy(core = it.core.copy(onBoard = CoreGooseWire.OnBoardAnswer(membership.onBoardIds), moreChannelIds = membership.omittedChannelIds))
        }
        assertEquals(15, TodayOnBoard(base.core, TodayLevels(base), null, isToday = true, now = base.core.nowEpochSec, zone = ZoneId.of("UTC")).rows.size)
    }

    /** Fixture 01: the dose that is due has its amount, its vial and its draw, and the one five hours away is not on the card. */
    @Test
    fun theDueCardHasTheDoseItsVialAndItsDrawAndLeavesTheOneFiveHoursAwayOut() {
        val s = golden("01_twelve_simultaneous_multi_route")
        val utc = ZoneId.of(s.timeZoneId)
        val now = s.today.nowEpochSec
        val found = TodayDueLayout.due(TodayGolden.due(s), emptyMap(), now).single()
        assertEquals("tirzepatide_sc", found.item.compoundId)
        // The vials come from the store, which a golden file has none of.
        val lot = CannedDue.vial("lot-tirz", "Tirzepatide 10 mg vial", draw = 5.0, remaining = 7.5, units = 100.0)
            .copy(strength = CoreGoose.DrawStrengthDto(5.0, DoseUnitCode.MG))
        val due = found.copy(item = found.item.copy(usableVials = listOf(DueVial(lot)), drawLot = lot))
        val card = TodayDueCard.make(listOf(due), emptyMap(), null, emptyList(), now, LocalDate.parse(s.biologicalDay), utc) { GooseMark.NoCurve }!!
        val row = card.rows.single()
        assertTrue(card.canTake)
        assertEquals(GooseFormatter.amount(5.0, DoseUnit.MG), row.amount)
        assertEquals(GooseFormatter.doseRow(due.amount, due.item.route), row.detail)
        val draw = row.vial?.draw
        assertEquals("Tirzepatide 10 mg vial", draw?.vial)
        assertEquals("100 units", draw?.value?.text)
        assertEquals(GooseFormatter.dueSince(due.item.scheduledEpochSec, utc, overdue = true), card.status)
    }

    @Test
    fun zeroCompoundsHasARecoveryAndNothingElseOnTheDial() {
        val s = golden("00_zero_compounds")
        val base = TodayGolden.core(s)
        val levels = TodayLevels(base)
        assertTrue(levels.all.isEmpty())
        assertTrue(TodayDialModel.doses(base.core, levels, emptyList(), ZoneId.of("UTC")).isEmpty())
        assertNull(TodayDialModel.compound(levels, base.core, null, isToday = true, now = s.today.nowEpochSec))
        assertTrue(TodayOnBoard(base.core, levels, null, isToday = true, now = s.today.nowEpochSec, zone = ZoneId.of("UTC")).rows.isEmpty())
        assertTrue(TodayGolden.due(s).isEmpty())
        val snapshot = TodayGolden.snapshot(s).let { it.copy(day = it.day!!.copy(recoveryBand = "green")) }
        assertEquals(GooseShown.Value(GooseFormatter.percent(71.0)), TodayMetrics.recovery(TodayGolden.facts(s, snapshot)))
        assertEquals(GooseDialBand.High, TodayMetrics.band(snapshot))
        assertEquals(GooseShown.Missing(GooseMissing.NotLogged), TodayMetrics.rows(TodayGolden.facts(s)).last().shown)
    }

    @Test
    fun fixture04IsHonestlyCalibratingOnNightTwo() {
        val s = golden("04_uncalibrated_night2_baseline")
        val facts = TodayGolden.facts(s)
        assertEquals(GooseShown.Missing(GooseMissing.TooFewNights(1, 4)), TodayMetrics.recovery(facts))
        assertEquals("a band without a score", GooseDialBand.Words("Recovery"), TodayMetrics.band(facts.snapshot!!))
        val rows = TodayMetrics.rows(facts)
        assertEquals(TodayMetricKind.entries.toList(), rows.map { it.kind })
        val hrv = rows.single { it.kind == TodayMetricKind.Hrv }
        assertTrue(hrv.shown is GooseShown.Missing && hrv.track.marker == null)
        assertFalse("no zero stands for a reading", rows.any { (it.shown as? GooseShown.Value)?.readout?.text == "0" })
        // A score stored for it all the same is not shown before there is a baseline.
        val early = facts.snapshot!!.let { it.copy(day = it.day!!.copy(charge = 86.0)) }
        assertTrue(TodayMetrics.recovery(TodayGolden.facts(s, early)) is GooseShown.Missing)
    }

    @Test
    fun fixture05Has0215InsideTheDayThatBeganAt0400() {
        val s = golden("05_late_night_0215_log")
        val zone = ZoneId.of(s.timeZoneId)
        assertEquals("2026-03-07", s.biologicalDay)
        val base = TodayGolden.core(s)
        val melatonin = s.today.doseMarks.single { it.compoundId == "melatonin_ir" }.takenAtEpochSec
        assertTrue(melatonin in base.core.windowStartEpochSec until base.core.windowEndEpochSec)
        assertTrue(TodayDialModel.doses(base.core, TodayLevels(base), emptyList(), zone).any { it.at == melatonin })
        // Noon is at the top, so 02:15 stands 14 hours and a quarter on.
        assertEquals(14.25 * 15, GooseDialClock.angle(melatonin, zone), 1e-9)
    }

    /** In the week the clocks went forward the dial's day is still the core's, and no curve and no dose stands outside it. */
    @Test
    fun fixture03TheDialsDayIsTheCoresAndHoldsItsCurvesAndDoses() {
        val s = golden("03_dst_transition_week")
        val base = TodayGolden.core(s)
        val zone = ZoneId.of(s.timeZoneId)
        val day = base.core.windowStartEpochSec..base.core.windowEndEpochSec
        assertEquals(base.core.windowEndEpochSec, GooseDialClock.dayEnd(base.core.windowStartEpochSec, zone))
        val levels = TodayLevels(base)
        assertTrue(levels.all.isNotEmpty())
        for (level in levels.all) assertEquals(day, level.curve.points.first().at..level.curve.points.last().at)
        assertTrue(TodayDialModel.doses(base.core, levels, emptyList(), zone).all { it.at in day })
    }

    /** A track has a marker only for a number, and its ends never move from one day to the next. */
    @Test
    fun aRowMarksItsTrackOnlyForARealNumber() {
        fun rows(id: String) = golden(id).let { s -> TodayMetrics.rows(TodayGolden.facts(s)) }.associateBy { it.kind }
        val all = GoldenFixtureLoader.fixtureIds.map(::rows)
        for (kind in TodayMetricKind.entries) {
            for (rows in all) {
                val row = rows.getValue(kind)
                assertEquals("$kind", row.shown is GooseShown.Value, row.track.marker != null)
                assertEquals("$kind", kind.scale, row.track.scaleLow..row.track.scaleHigh)
            }
        }
    }

    @Test
    fun theCaptureTimeNamesTheBiologicalDayItFilesUnder() {
        val perth = ZoneId.of("Australia/Perth")
        val bioDay = LocalDate.parse("2026-03-07")
        val takenAt = 1_772_907_300L
        sessionClock.pin(Instant.ofEpochSecond(takenAt))
        compose.setContent {
            GooseTheme {
                GooseCaptureDeck(
                    selectedDate = bioDay,
                    initialMode = CaptureMode.Dose,
                    initialAtEpochSec = takenAt,
                    initialCompoundId = "melatonin_ir",
                    isSample = true,
                    zone = perth,
                    onDismiss = {},
                    onCommitted = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(CAPTURE_TAKEN_ROW_TAG).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Sun 8 Mar, 02:15", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Listed under Sat 7 Mar", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun unknownCaffeineKeepsTheNextCalendarBedtimeAndDoesNotInventALatestTime() {
        val zone = ZoneId.of("America/New_York")
        val date = LocalDate.of(2026, 10, 31)
        val day = BiologicalDayWindow.of(date, zone)
        val bedtime = date.plusDays(1).atTime(0, 30).atZone(zone).toEpochSecond()
        val now = date.atTime(16, 0).atZone(zone).toEpochSecond()
        val unknown = PkDoseInput("coffee", ClinicalCatalog.CAFFEINE.id, DoseQuantity(0.0, DoseUnit.MG),
            now - 3_600L, doseUnknown = true)
        val facts = timelineCaffeineFacts(day, day.resolveBedtime(bedtime, zone),
            listOf(unknown), emptyList(), ClinicalCatalog.CAFFEINE, now)
        assertEquals(bedtime, facts.bedtimeEpochSec)
        assertNull(facts.doseMg)
        assertNull(facts.atBedMg)
        assertNull(facts.latestEpochSec)
        assertFalse(facts.passed)
    }

    @Test
    fun timelineOrdersGuidesAndDatesAcrossMidnightAndDst() {
        val zone = ZoneId.of("Australia/Perth")
        val day = LocalDate.of(2026, 12, 22)
        val start = day.minusDays(1).atTime(21, 0).atZone(zone).toEpochSecond()
        val ticks = timelineClockTicks(start, start + 36 * 3600, zone)
        assertEquals(listOf("22 Dec", "12:00", "23 Dec"), ticks.map { it.second })
        assertEquals(listOf(3f / 36, 15f / 36, 27f / 36), ticks.map { it.first })
        // At phone width the two badges overlap if both are centred on their guides.
        for ((now, bed) in listOf(24f to 26f, 26f to 24f, 24f to 27.5f)) {
            val guides = listOf(now, bed).map { 42 + it / 36 * 234 }
            val (nowLabel, bedLabel) = GoosePlotLabels.topLine(310f, 6f, 4f, 0f, guides, listOf(68f, 62f)).names
            if (now < bed) assertTrue(nowLabel.left + 68 <= bedLabel.left)
            else assertTrue(bedLabel.left + 62 <= nowLabel.left)
        }
        val ny = ZoneId.of("America/New_York")
        for ((date, elapsed) in listOf(LocalDate.of(2026, 3, 8) to 23, LocalDate.of(2026, 11, 1) to 25)) {
            val midnight = date.atStartOfDay(ny).toEpochSecond()
            val local = timelineClockTicks(midnight, midnight + 36 * 3600, ny)
            val next = local.single { it.second == GooseFormatter.axisDate(date.plusDays(1)) }
            assertEquals(elapsed / 36f, next.first, 1e-6f)
        }
    }

    @Test
    fun rrUsesTheSampleClockAndElapsedHoursAcrossDst() {
        val day = LocalDate.of(2026, 12, 22)
        val perth = ZoneId.of("Australia/Perth")
        for ((variant, hour) in listOf(SampleVariant.base to 2, SampleVariant.area5 to 8)) {
            val start = rrInitialWindowStart(day, perth, variant, null, null, day.atTime(21, 0).atZone(perth).toEpochSecond())
            assertEquals(day.atTime(hour, 0).atZone(perth).toEpochSecond(), start)
            val query = RRHourQuery(day, perth, start, 0)
            val later = TimelineAdapter.rrHour(query.copy(hourOffset = 1))
            assertEquals(day, later.day)
            assertEquals(start + 3_600L, later.startEpochSec)
            assertEquals(start, TimelineAdapter.rrHour(query).startEpochSec)
        }
        val zone = ZoneId.of("America/New_York")
        for ((date, endHour) in listOf(LocalDate.of(2026, 3, 8) to 3, LocalDate.of(2026, 11, 1) to 1)) {
            val anchor = date.atTime(1, 0).atZone(zone).toEpochSecond()
            val read = TimelineAdapter.rrHour(RRHourQuery(date.minusDays(1), zone, anchor, 0))
            assertEquals(date.minusDays(1), read.day)
            assertEquals(3_600L, read.endEpochSec - read.startEpochSec)
            assertEquals(endHour, Instant.ofEpochSecond(read.endEpochSec).atZone(zone).hour)
            assertTrue(read.clockLabel.contains("-04:00") && read.clockLabel.contains("-05:00"))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun emptyRrHourDisablesBothPlayAndCompareWithoutClaimingGapFreeCoverage() {
        checkEmptyHour(hour = 8, fontScale = 1f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun baseEmptyDrawerKeepsItsReasonAndDisabledButtonAtLargeType() {
        checkEmptyHour(hour = 2, fontScale = 1.3f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w800dp-h360dp-land-xxhdpi")
    fun baseEmptyDrawerKeepsItsReasonAndDisabledButtonInLandscape() {
        checkEmptyHour(hour = 2, fontScale = 1.3f)
    }

    private fun checkEmptyHour(hour: Int, fontScale: Float) {
        val zone = ZoneId.of("Australia/Perth")
        val start = LocalDate.of(2026, 12, 22).atTime(hour, 0).atZone(zone).toEpochSecond()
        val read = RrPaginatedRead(emptyList(), start, start + 3_600L)
        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    RrOscilloscopePreviewHost(result = read, sourceLabel = "Sample data", zone = zone)
                }
            }
        }
        compose.onNodeWithTag("rr_play").assertIsNotEnabled().assertTextContains("No beats in this hour")
        compose.onNodeWithTag("rr_compare_toggle").assertIsNotEnabled()
        compose.onNodeWithTag("rr_trace_label").assertTextContains("No beats in this hour")
        compose.onNodeWithText("no gaps over 2.5 s", substring = true).assertDoesNotExist()
        // More is below the plot. A composed lazy item can still be outside the viewport.
        compose.onNodeWithTag("rr_transport_expand").performScrollTo().assertIsDisplayed().performClick()
        val deck = "rr_transport_sheet_deck"
        compose.onNodeWithTag(deck, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(deck).assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "R-R Transport & Signal"))
        compose.onNodeWithTag("rr_play").assertDoesNotExist()
        val inDrawer = hasAnyAncestor(hasTestTag(deck))
        assertWholeLabel(inDrawer, "No beats in this hour", scroll = true)
        compose.onNodeWithText("Play R-R").assertDoesNotExist()
        compose.onNode(inDrawer and hasText("No gap")).assertDoesNotExist()
        compose.onNodeWithText("Unavailable").assertIsDisplayed().assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        assertWholeLabel(inDrawer, "Unavailable")
        assertHourButtons(inDrawer)
    }

    private fun assertHourButtons(inDrawer: SemanticsMatcher) {
        for ((spoken, label) in listOf("Previous hour" to "‹ −1h", "Next hour" to "+1h ›")) {
            compose.onNode(inDrawer and hasContentDescription(spoken)).assertIsDisplayed().assertIsEnabled()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            assertWholeLabel(inDrawer, label)
        }
    }

    private fun assertWholeLabel(scope: SemanticsMatcher, label: String, scroll: Boolean = false): Rect {
        val node = compose.onNode(scope and hasText(label), useUnmergedTree = true)
        if (scroll) node.performScrollTo()
        val layouts = mutableListOf<TextLayoutResult>()
        node.assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val layout = layouts.single()
        assertEquals(label, 1, layout.lineCount)
        assertFalse(
            "$label in ${layout.size} under ${layout.layoutInput.constraints}, " +
                "advance=${layout.multiParagraph.getLineWidth(0)}, edges=${layout.getLineLeft(0)}..${layout.getLineRight(0)}",
            layout.cutsText(),
        )
        return node.fetchSemanticsNode().boundsInRoot
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun centredLabelDistinguishesRoundedEdgesFromLostText() {
        lateinit var measurer: TextMeasurer
        compose.setContent { measurer = rememberTextMeasurer(cacheSize = 0) }
        compose.runOnIdle {
            val label = "Haptic + Piezo"
            val style = GooseType.AxisTabular.copy(textAlign = TextAlign.Center)
            val natural = measurer.measure(label, style)
            val width = natural.size.width
            // GetTextLayoutResult pairs a paragraph at the parent's width with the label's own size.
            val centred = measurer.measure(label, style, constraints = Constraints.fixedWidth(width + 101))
                .copy(size = natural.size)
            assertEquals(width + 1f, centred.getLineRight(0) - centred.getLineLeft(0), 0f)
            assertFalse(centred.cutsText())

            val narrow = Constraints(maxWidth = width - 1)
            val clipped = measurer.measure(label, style, softWrap = false, overflow = TextOverflow.Clip, constraints = narrow)
            assertEquals(1, clipped.lineCount)
            assertFalse(clipped.didOverflowHeight || clipped.isLineEllipsized(0))
            // Constraints use whole pixels. The glyph advance can be fractional even at this density.
            val advance = natural.multiParagraph.getLineWidth(0)
            assertEquals(width - 1, clipped.size.width)
            assertEquals(advance, clipped.multiParagraph.getLineWidth(0), 0f)
            assertTrue(advance - clipped.size.width > 0.5f)
            assertTrue(clipped.cutsText())

            val shortened = measurer.measure(label, style, maxLines = 1, overflow = TextOverflow.Ellipsis, constraints = narrow)
            assertTrue(shortened.isLineEllipsized(0))
            assertTrue(shortened.cutsText())
            val missingLine = measurer.measure("$label\n$label", style, maxLines = 1)
            assertTrue(missingLine.multiParagraph.didExceedMaxLines)
            assertTrue(missingLine.cutsText())
            val shortBox = measurer.measure(label, style, constraints = Constraints(maxHeight = natural.size.height - 1))
            assertTrue(shortBox.didOverflowHeight)
            assertTrue(shortBox.cutsText())
        }
    }

    @Test
    fun measuredRrWithoutAnotherNightCanPlayAndKeepsTheTrace() {
        val start = 1_797_897_600L
        val read = RrPaginatedRead((0L..59L).map { start + it to (900.0 + it) }, start, start + 3_600L)
        compose.setContent {
            GooseTheme {
                RrOscilloscopePreviewHost(result = read, sourceLabel = "Sample data", zone = ZoneId.of("Australia/Perth"))
            }
        }
        compose.onNodeWithTag("rr_compare_toggle").assertIsNotEnabled().assertTextContains("No prior night")
        val play = compose.onNodeWithTag("rr_play")
        play.performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        play.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Playing"))
        compose.onNodeWithTag("rr_plot_v2").assertIsDisplayed()
        play.performScrollTo().performClick()
        play.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Stopped"))
    }

    @Test
    fun area5TraceRetainsAlternatingBeatsAndOnlyComparesTwoRmssdValues() {
        val read = area5Hour()
        val trace = buildRrIntervalsModel(read, "08:00", "Sample data").trace
        assertEquals(3_600, trace.beats.size)
        val samples = trace.beats.map { BeatLoomSample((it.offsetSec / 60).toFloat(), it.rrMs.toFloat()) }
        val drawing = RrOscilloscopeCore21.displaySamples(samples)
        assertEquals(samples.first(), drawing.first())
        assertEquals(samples.last(), drawing.last())
        assertTrue(drawing.zipWithNext().all { (a, b) -> a.minute < b.minute })
        assertTrue(samples.containsAll(drawing))
        val cursor = samples[23]
        assertTrue(RrOscilloscopeCore21.displaySamples(samples, selected = cursor).contains(cursor))
        for (minute in 0 until 60) {
            assertEquals(setOf(990f, 1_010f), drawing.filter { it.minute.toInt() == minute }.map { it.rrMs }.toSet())
        }
        val prior = trace.copy(title = "Prior", windowStartSec = trace.windowStartSec - 86_400L, summaryRmssdMs = 35.0)
        val single = computeRrAutonomicFacts(trace)
        assertFalse(single.hasRmssdComparison)
        assertEquals("20 ms", single.rmssdVsPriorText)
        assertFalse(computeRrAutonomicFacts(trace, prior.copy(summaryRmssdMs = null)).hasRmssdComparison)
        assertFalse(computeRrAutonomicFacts(trace.copy(summaryRmssdMs = null), prior).hasRmssdComparison)
        val paired = computeRrAutonomicFacts(trace, prior)
        assertTrue(paired.hasRmssdComparison)
        assertEquals("20 / 35 ms", paired.rmssdVsPriorText)

        compose.setContent {
            GooseTheme {
                RrOscilloscopePreviewHost(result = read, sourceLabel = "Sample data", zone = ZoneId.of("Australia/Perth"), compare = prior)
            }
        }
        val page = compose.onNode(hasScrollToNodeAction())
        page.performScrollToNode(hasTestTag("rr_facts_bento_v2"))
        compose.onNodeWithText("RMSSD").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("RMSSD vs prior").assertDoesNotExist()
        page.performScrollToNode(hasTestTag("rr_compare_toggle"))
        compose.onNodeWithTag("rr_compare_toggle").performScrollTo().performClick()
        page.performScrollToNode(hasTestTag("rr_facts_bento_v2"))
        compose.onNodeWithText("RMSSD vs prior").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("20 / 35 ms").performScrollTo().assertIsDisplayed()
    }

    private fun area5Hour(): RrPaginatedRead {
        val hour = JSONObject(File(TodayTestDay.root(), "spec/sample-person.json").readText()).getJSONObject("rrHour")
        val start = LocalDateTime.parse(hour.getString("start")).atZone(ZoneId.of("Australia/Perth")).toEpochSecond()
        val pair = hour.getJSONArray("rrMs")
        var elapsedMs = 0L
        val rows = buildList<Pair<Long, Double>> {
            repeat(hour.getInt("pairs")) {
                for (i in 0 until pair.length()) {
                    val ms = pair.getLong(i)
                    add(start + elapsedMs / 1_000 to ms.toDouble())
                    elapsedMs += ms
                }
            }
        }
        return RrPaginatedRead(rows, start, start + 3_600L)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun measuredDrawerKeepsLastCaptureSeparateFromTheWindowEnd() = checkMeasuredDrawer()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w800dp-h360dp-land-xxhdpi")
    fun measuredDrawerKeepsLastCaptureSeparateInLandscape() = checkMeasuredDrawer()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun measuredDrawerFitsLargeTypeOnPhone() = checkMeasuredDrawer(fontScale = 1.3f)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w800dp-h360dp-land-xxhdpi")
    fun measuredDrawerFitsLargeTypeInLandscape() = checkMeasuredDrawer(fontScale = 1.3f)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun measuredDrawerShowsTheWholeGapDuration() = checkMeasuredDrawer(fontScale = 1.3f, dropout = true)

    private fun checkMeasuredDrawer(fontScale: Float = 1f, dropout: Boolean = false) {
        val hour = area5Hour()
        val zone = ZoneId.of("Australia/Perth")
        val zoneLabel = DateTimeFormatter.ofPattern("z").withZone(zone).format(Instant.ofEpochSecond(hour.fromEpochSec))
        val steps = mutableListOf<Int>()
        // Last beat at 00:59, next at 02:00 within this hour.
        val read = if (dropout) hour.copy(rows = hour.rows.filterNot { it.first - hour.fromEpochSec in 60L..119L }) else hour
        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    RrOscilloscopePreviewHost(
                        result = read, sourceLabel = "Sample data", zone = zone,
                        initialOutput = RrPlaybackOutput.HapticAndPiezo,
                        onStepHour = { steps.add(it) },
                    )
                }
            }
        }
        assertWholeLabel(hasAnyAncestor(hasTestTag("rr_readout_v2")), "08:00:00", scroll = true)
        compose.onNodeWithTag("rr_transport_expand").performScrollTo().assertIsDisplayed().performClick()
        val inDrawer = hasAnyAncestor(hasTestTag("rr_transport_sheet_deck"))
        assertWholeLabel(inDrawer, "Viewport · $zoneLabel 08:00–09:00", scroll = true)
        assertWholeLabel(inDrawer, if (dropout) "1:01 gap" else "No gap", scroll = true)
        val ruler = compose.onNodeWithContentDescription("R-R window 08:00 – 09:00", useUnmergedTree = true)
        val capture = compose.onNodeWithText("08:59", substring = true, useUnmergedTree = true)
        capture.performScrollTo().assertIsDisplayed()
        ruler.assertIsDisplayed()
        assertTrue(ruler.fetchSemanticsNode().boundsInRoot.bottom <= capture.fetchSemanticsNode().boundsInRoot.top)
        assertWholeLabel(inDrawer, "Haptic + Piezo", scroll = true)
        assertWholeLabel(inDrawer, "No prior night", scroll = true)
        compose.onNode(inDrawer and hasText("No prior night")).assertIsNotEnabled()
        compose.onNode(inDrawer and hasText("Play R-R")).assertIsEnabled()
        assertWholeLabel(inDrawer, "Play R-R")
        assertHourButtons(inDrawer)
        compose.onNodeWithContentDescription("Next hour").performClick()
        compose.onNodeWithContentDescription("Previous hour").performClick()
        compose.runOnIdle { assertEquals(listOf(1, -1), steps) }
    }

    @Test
    fun traceThinningRetainsActualSamplesAndBothSidesOfEachDropout() {
        val beats = (0..599).map { i ->
            BeatLoomSample((i + if (i > 299) 60 else 0) / 60f, 900f + i % 50, isGapAfter = i == 299)
        }
        val drawing = RrOscilloscopeCore21.displaySamples(beats, columns = 100)
        assertTrue(drawing.size < beats.size && beats.containsAll(drawing))
        assertTrue(drawing.contains(beats[299]) && drawing.contains(beats[300]))
        assertEquals(beats.last(), drawing.last())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun timelineGapKeepsOneRowWhenItFits() = checkTimelineGap(fontScale = 1f, stacked = false)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun timelineGapSeparatesTheWholeIntervalAndDurationAtLargeType() = checkTimelineGap(fontScale = 1.3f, stacked = true)

    private fun checkTimelineGap(fontScale: Float, stacked: Boolean) {
        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    Box(Modifier.padding(horizontal = GooseSpacing.PageEdge + GooseSpacing.S12).testTag("hero")) {
                        TimelineGapStrip("13:59–16:00", 121)
                    }
                }
            }
        }
        val hero = hasAnyAncestor(hasTestTag("hero"))
        val interval = assertWholeLabel(hero, "//// 13:59–16:00")
        val reason = assertWholeLabel(hero, "121m without heart rate")
        if (stacked) {
            assertTrue(interval.bottom < reason.top)
        } else {
            assertEquals(interval.top, reason.top, 0f)
            assertTrue(interval.right < reason.left)
        }
    }

    @Test
    fun the36hTimelineIsOneCompositeCanvasWithOneRail() {
        val zone = ZoneId.of("UTC")
        val seam = SpacetimeSeamModel(
            windowStartEpochSec = 1_772_900_000L,
            windowDurationSec = 36L * 3_600L,
            zone = zone,
            axisTicks = emptyList(),
            nowFraction = .5f,
            nowClockLabel = "12:00",
            defaultBedtimeFraction = .7f,
            sleepSegments = listOf(
                SpacetimeSleepSegment(.05f, .10f, MicroSleepStage.Light),
                SpacetimeSleepSegment(.10f, .15f, MicroSleepStage.Deep),
                SpacetimeSleepSegment(.15f, .16f, MicroSleepStage.Unknown),
            ),
            hrSamples = listOf(.1f to 52f, .2f to 60f, .3f to 71f),
            pkTrajectories = listOf(
                SpacetimePkTrajectory("caffeine", "Caffeine", null, Color.Unspecified, floatArrayOf(0f, .5f, 1f, .4f), doubleArrayOf(0.0, 50.0, 100.0, 40.0), isPrimary = true),
            ),
            events = emptyList(),
        )
        val cutoff = 1_772_900_000L + 25L * 3_600L
        val spec = Timeline36hCore21.compositeSpec(seam, cutoff)
        assertEquals(listOf("exposure", "hr", "sleep"), spec.lanes.map { it.id })
        assertEquals(CompositeLaneSpec.Kind.StageBlocks, spec.lanes.last().kind)
        assertTrue(spec.lanes.all { it.hasData })
        assertEquals(listOf("Now", "Cutoff"), spec.markers.map { it.label })
        assertTrue("one top pill rail", spec.markers.all { it.pillAtTop })
        assertEquals(36L * 3_600_000L, spec.domain.last - spec.domain.first)
        // Unstaged time is not a stage: the Deep block closes with a null, never a bridged Unknown block.
        val stages = spec.lanes.last().series.single().samples
        assertEquals(listOf(2.0, 3.0, null), stages.map { it.value })
    }
}
