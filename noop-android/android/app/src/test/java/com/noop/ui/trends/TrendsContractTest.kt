package com.noop.ui.trends

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.noop.analytics.DaytimeStress
import com.noop.core.CoreDoseRules
import com.noop.core.CoreGoose
import com.noop.core.CoreRead
import com.noop.data.CalibrationDto
import com.noop.data.CalibrationStage
import com.noop.data.GoldenSnapshot
import com.noop.data.GoldenSnapshotContract
import com.noop.data.TrendLane
import com.noop.ui.ExposureRead
import com.noop.ui.LevelsPage
import com.noop.ui.LevelsPageIntent
import com.noop.ui.TrendChoice
import com.noop.ui.TrendFact
import com.noop.ui.designsystem.CompositeLaneSpec
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.components.GooseBeat
import com.noop.ui.designsystem.components.GooseNightLines
import com.noop.ui.designsystem.honestGapRanges
import com.noop.ui.designsystem.honestSegments
import com.noop.ui.recovery.stressDayCompositeSpec
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Door 3 · Trends on Android, against the golden fixtures: the iOS `Door3TrendsContractTests` mirror. One unified
 * Exposure × Physiology composite with honest gaps and collapsed empty lanes, Aligned Nights on any compound id on the
 * `04:00` night, Matched Nights, Program Rollups and Bloodwork that abstain instead of fabricating a delta, an honest
 * SpO₂ in the Health Monitor, and no PELT / What-If wording anywhere in Door 3.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrendsContractTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private val dates = GooseDateFormats(locale = Locale.US)

    private fun <T : Any> androidx.compose.ui.semantics.SemanticsConfiguration.getOrNull(
        key: androidx.compose.ui.semantics.SemanticsPropertyKey<T>,
    ): T? = if (contains(key)) get(key) else null

    private fun collectSemanticsStrings(root: SemanticsNode): List<String> {
        val out = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { out += it }
            node.children.forEach(::walk)
        }
        walk(root)
        return out
    }

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return dir
    }

    private fun golden(id: String): GoldenSnapshot =
        GoldenSnapshotContract.decode(File(repoRoot(), "spec/golden-snapshots/$id.json").readText())

    private fun exposure(s: GoldenSnapshot, days: Int): Pair<ExposurePhysiologyModel, TrendsHistory> {
        val history = TrendsHistory.fromGolden(s)
        return ExposurePhysiologyModel.fromGolden(s.trends, days, history.compounds, history.calibration.isCalibrated) to history
    }

    // ---- 02 sparse 90 d, gaps, no SpO₂ ----------------------------------------------------------------------------

    @Test
    fun sparseFixtureCollapsesSpo2AndBreaksEveryGap() {
        val s = golden("02_sparse_90d_gaps_missing_spo2")
        for (days in ExposurePhysiologyModel.windows) {
            val (model, _) = exposure(s, days)
            val spo2 = model.physiology.first { it.key == TrendLane.SPO2.name }
            assertEquals("$days: SpO₂ has no scored day", 0, spo2.scoredDays)
            assertFalse(spo2.hasData)
            assertFalse("the SpO₂ lane collapses in the engine", model.lane(spo2).hasData)
            assertTrue(model.collapsedLanes.any { it.key == TrendLane.SPO2.name })
            assertTrue(model.collapsedLanes.all { it.scoredDays == 0 })
            assertTrue(model.collapseNote!!.contains("SpO₂"))
            val spec = model.spec()
            assertFalse(spec.lanes.any { it.id == TrendLane.SPO2.name })
            assertTrue("every drawn lane holds data", spec.lanes.all { it.hasData })
            // Core availability agrees with what the plot drew.
            val availability = s.metricAvailability.filter { it.days == days }
            for (lane in model.physiology.filter { it.key in TrendLane.entries.map { l -> l.name } }) {
                assertEquals("$days ${lane.key}", availability.first { it.key == lane.key }.scoredDays, lane.scoredDays)
            }
        }

        val (model, _) = exposure(s, 90)
        val hrv = model.physiology.first { it.key == TrendLane.HRV.name }
        val samples = model.lane(hrv).series.first().samples
        assertEquals(90, samples.size)
        assertTrue("missing days are null samples", samples.any { it.value == null })
        assertFalse("a missing day is never a zero", samples.any { it.value == 0.0 })
        val runs = honestSegments(samples)
        assertTrue("the line splits at the gaps", runs.size > 1)
        runs.forEach { run -> assertTrue(run.all { it.value?.isFinite() == true }) }
        runs.zipWithNext().forEach { (left, right) ->
            assertTrue(left.last().epochMs < right.first().epochMs)
            assertTrue("a null sits between two runs", samples.any { it.value == null && it.epochMs in left.last().epochMs..right.first().epochMs })
        }
        assertTrue(honestGapRanges(samples, model.domain).isNotEmpty())

        // Scrubbing a missing day reads `No data`, never zero.
        val missing = hrv.values.indexOfFirst { it == null }
        val readout = model.readout(missing, dates)!!
        assertTrue(readout.values, readout.values.contains("${hrv.title} No data"))
        assertFalse(readout.values.contains("${hrv.title} 0"))

        // Health Monitor: SpO₂ is unavailable, never 0 % and never green.
        val absent = healthMonitorSpo2Readout(null, allowNumeric = true, shownText = "—")
        assertFalse(absent.available)
        assertEquals("Unavailable (—)", absent.valueText)
        assertEquals(Signal.Neutral, absent.signal)
        val zero = healthMonitorSpo2Readout(0.0, allowNumeric = true, shownText = "0%")
        assertEquals("Unavailable (—)", zero.valueText)
        assertEquals(Signal.Neutral, zero.signal)
        val suppressed = healthMonitorSpo2Readout(97.0, allowNumeric = false, shownText = "97%")
        assertEquals("Unavailable (—)", suppressed.valueText)
        assertEquals("97%", healthMonitorSpo2Readout(97.0, allowNumeric = true, shownText = "97%").valueText)
    }

    @Test
    fun scrubbingAGapKeepsLoggedExposure() {
        val s = golden("05_late_night_0215_log")
        val (base, _) = exposure(s, 21)
        val series = base.exposure.first { it.doseDays.isNotEmpty() }
        val day = series.doseDays.max()
        // Knock out every physiology value on a dosed day: the physiology must read `No data`, the dose must stay.
        val holed = ExposurePhysiologyModel(
            base.days, base.startDay,
            base.physiology.map { lane -> lane.copy(values = lane.values.mapIndexed { i, v -> if (i == day) null else v }) },
            base.exposure, base.compounds, base.showsBands,
        )
        val readout = holed.readout(day, dates)!!
        assertTrue(readout.day, readout.day.endsWith("No data"))
        assertTrue(readout.values, readout.values.contains("${TrendsCompounds.name(series.compoundId)} "))
        assertTrue(readout.values.contains("dose"))
    }

    // ---- 04 uncalibrated, night 2 --------------------------------------------------------------------------------

    @Test
    fun uncalibratedFixtureAbstainsEverywhere() {
        val s = golden("04_uncalibrated_night2_baseline")
        val (model, history) = exposure(s, 21)
        assertFalse(history.calibration.isCalibrated)
        assertFalse(model.showsBands)
        model.activeLanes.forEach { assertTrue("no band before calibration", model.lane(it).band.isEmpty()) }

        assertTrue(history.compounds.isNotEmpty())
        for (id in history.compounds) {
            val reading = AlignedNightsReading(history, id)
            assertFalse("$id must not be ready on night 2", reading.status == AlignedNightsReading.Status.Ready)
            assertNull(reading.plotSpec())
            assertTrue(reading.rows.all { it.delta == null })
            assertTrue(reading.countText, reading.countText.startsWith("n = ${reading.snapshot.eventCount}"))
            assertTrue(reading.statusText, reading.statusText.contains("dose nights") || reading.statusText.contains("baseline nights"))
        }

        val matched = MatchedNightsReading(model, history.compounds.first(), history.calibration, TrendsNightDays(setOf(model.day(0)), setOf(model.day(1))))
        assertFalse(matched.status == MatchedNightsReading.Status.Ready)
        assertTrue(matched.rows.all { it.delta == null })
        assertTrue(matched.cohortText.startsWith("N exposed = "))

        val rollup = s.programRollups.first()
        val reading = ProgramRollupReading(rollup)
        assertNull(rollup.bodyWeightDeltaKg)
        assertNull(reading.weightDeltaKg)
        assertEquals("—", reading.weightDeltaText)
        assertNull("the program card reads Calibrating", reading.cardSpec.baselineDelta)
        reading.rows.filter { it.abstained }.forEach { assertEquals("—", it.delta) }
        assertTrue(reading.rows.any { it.key == "weight" })
        assertTrue(reading.baselineText(dates).startsWith("14 days before"))
    }

    // ---- 01 twelve compounds -------------------------------------------------------------------------------------

    @Test
    fun twelveCompoundsAreAllListedWithNoTruncation() {
        val s = golden("01_twelve_simultaneous_multi_route")
        val history = TrendsHistory.fromGolden(s)
        assertEquals(12, history.compounds.size)
        assertEquals("twelve distinct readable names", 12, history.compounds.map(TrendsCompounds::name).toSet().size)
        assertTrue("no raw snake_case id is shown", history.compounds.map(TrendsCompounds::name).none { '_' in it })
        for (days in ExposurePhysiologyModel.windows) {
            val (model, _) = exposure(s, days)
            assertEquals(history.compounds.toSet(), model.compounds.toSet())
            assertEquals(12, model.compounds.size)
            val ribbon = model.spec().lanes.first { it.id == ExposurePhysiologyModel.EXPOSURE_ID }
            assertEquals("exposure lane draws lines with envelopes, not StackedBars rainbow barcode", CompositeLaneSpec.Kind.Line, ribbon.kind)
            val hidden = model.exposure.first().compoundId
            assertEquals(model.exposure.size - 1, model.exposureLane(setOf(hidden))!!.series.size)
        }
        // Every compound, all twelve, gets an alignment with its own count; none is silently dropped.
        assertTrue(history.compounds.all { history.aligned(it).compoundId == TrendsCompounds.key(it) })

        val rollup = s.programRollups.first()
        val reading = ProgramRollupReading(rollup)
        assertEquals(rollup.bodyWeightDeltaKg, reading.weightDeltaKg)
        assertTrue(reading.weightDeltaText, reading.weightDeltaText.startsWith("-1.4 kg"))
        assertEquals(listOf("hrv", "rhr", "recovery", "deep", "rem", "weight"), reading.rows.map { it.key })
        assertEquals(-1.4, reading.cardSpec.baselineDelta!!, 0.05)

        // Mount LevelsPage with 12 synthetic compounds including two lookalikes and a long final name:
        // all 12 are listed without truncation, selectable by unique label, and spelled in full.
        val twelveChoices = listOf(
            TrendChoice("caffeine", "Caffeine"),
            TrendChoice("l_theanine", "L-Theanine"),
            TrendChoice("creatine_monohydrate", "Creatine Monohydrate"),
            TrendChoice("magnesium_glycinate", "Magnesium Glycinate"),
            TrendChoice("magnesium_l_threonate", "Magnesium L-Threonate"),
            TrendChoice("semaglutide_sc", "Semaglutide SC"),
            TrendChoice("tirzepatide_sc", "Tirzepatide SC"),
            TrendChoice("vitamin_d3", "Vitamin D3"),
            TrendChoice("omega_3_epa", "Omega-3 EPA"),
            TrendChoice("ashwagandha", "Ashwagandha KSM-66"),
            TrendChoice("glycine", "Evening Glycine"),
            TrendChoice("melatonin_er_micro", "Extended-Release Melatonin Microdose"),
        )
        assertEquals(12, twelveChoices.size)

        var visibleChoices by mutableStateOf(twelveChoices)
        var selectedCompoundId by mutableStateOf(twelveChoices.first().id)

        compose.setContent {
            GooseTheme {
                LevelsPage(
                    read = ExposureRead(
                        days = 30,
                        options = visibleChoices,
                        current = selectedCompoundId,
                        measurement = "HRV (ms)",
                        comparison = listOf(TrendFact("Days measured", "28 of 30")),
                    ),
                    send = { intent ->
                        if (intent is LevelsPageIntent.Compound) {
                            selectedCompoundId = intent.id
                        }
                    },
                )
            }
        }
        compose.waitForIdle()

        for (choice in twelveChoices) {
            compose.onNodeWithText(choice.title).performScrollTo().assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertEquals("Tapping '${choice.title}' must select '${choice.id}'", choice.id, selectedCompoundId)
        }

        // Negative control: remove exactly one lookalike ("Magnesium Glycinate") -> its row disappears while adjacent
        // lookalike ("Magnesium L-Threonate") still selects its own distinct compound ID.
        compose.runOnIdle {
            visibleChoices = twelveChoices.filterNot { it.id == "magnesium_glycinate" }
            selectedCompoundId = "caffeine"
        }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText("Magnesium Glycinate").fetchSemanticsNodes().size)
        compose.onNodeWithText("Magnesium L-Threonate").performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals("magnesium_l_threonate", selectedCompoundId)
    }

    // ---- 05 late-night 02:15 log, and any compound id -----------------------------------------------------------

    @Test
    fun latestLogAndEligibleNightZeroKeepTheirOwnDoseDates() = runBlocking {
        val sample = JSONObject(File(repoRoot(), "spec/sample-person.json").readText())
        val zone = ZoneId.of(sample.getJSONObject("person").getString("timeZone"))
        val records = sample.getJSONArray("doses")
        val doses = (0 until records.length()).map { records.getJSONObject(it) }
            .filter { it.getString("compound") == "caffeine" }.takeLast(2)
            .map { "caffeine" to java.time.LocalDateTime.parse(it.getString("at")).atZone(zone).toEpochSecond() }
        val wake = LocalDate.parse("2026-12-20")
        val mornings = sample.getJSONArray("nights")
        val morning = (0 until mornings.length()).map { mornings.getJSONObject(it) }.single { it.getString("date") == wake.toString() }
        val days = listOf(TrendsDay(wake, morning.getDouble("hrvMs"), morning.getDouble("restingHr"),
            morning.getDouble("asleepMin"), morning.getDouble("recovery")))
        CoreGoose.callSeam = { op, args ->
            assertEquals(CoreDoseRules.NIGHTS, op)
            val sent = JSONObject(args).getJSONArray("doseEpochsSec")
            assertEquals(1, sent.length())
            assertEquals(doses.first().second, sent.getLong(0))
            """{"aligned":{"compoundId":"caffeine","eventCount":1,"requiredEvents":3,"isAbstained":true,"nights":[],
                "hrvDeltaMs":null,"rhrDeltaBpm":null,"sleepDeltaMinutes":null,"leftOut":0},
                "split":{"exposed":[0],"unexposed":[],"leftOut":[]}}"""
        }
        val nights = TrendsNights.load(doses, days, wake.plusDays(2), zone, first = wake)
        fun reading(finished: List<TrendsDay>) = AlignedNightsReading(TrendsHistory.live(doses, finished, zone, nights), "caffeine")
        val result = reading(days)
        assertEquals(doses.first().second to wake, result.latest)
        assertEquals("Last logged dose 22 Dec 18:00\nLatest eligible dose 19 Dec 19:30 · Night 0 = 20 Dec", result.nightZeroText(dates))
        assertNull(result.plotSpec())
        val pending = reading(emptyList())
        assertNull(pending.latest)
        assertEquals("Last logged dose 22 Dec 18:00", pending.nightZeroText(dates))
        assertNull(reading(listOf(TrendsDay(wake, null, null, null, null))).latest)
        assertEquals(result.latest, reading(listOf(TrendsDay(wake, null, null, null, 0.0))).latest)
    }

    /** TRENDS-023, TRENDS-025, TRENDS-029: a dose is read against the first night that ends after it, by the core, for any id. */
    @Test
    fun aDoseIsReadAgainstTheNightAfterItForAnyCompound() = runBlocking {
        val perth = ZoneId.of("Australia/Perth")
        val custom = "my_custom_peptide_x7"
        fun at(iso: String, h: Int, m: Int = 0) = LocalDate.parse(iso).atTime(h, m).atZone(perth).toEpochSecond()
        // 21:00 on the 3rd and 02:15 on the 6th and the 8th: the nights that end on the 4th, the 6th and the 8th.
        val doses = listOf(custom to at("2026-03-03", 21), custom to at("2026-03-06", 2, 15), custom to at("2026-03-08", 2, 15))
        val start = LocalDate.parse("2026-02-25")
        val days = (0 until 14).map { o -> TrendsDay(start.plusDays(o.toLong()), 40.0 + o, 55.0, 420.0, 60.0) }
        val today = LocalDate.parse("2026-03-09")
        CoreGoose.callSeam = { op, args ->
            val sent = JSONObject(args)
            assertEquals(CoreDoseRules.NIGHTS, op)
            assertEquals(start.toString(), sent.getString("startDayIso"))
            assertEquals(doses.map { it.second }, sent.getJSONArray("doseEpochsSec").let { a -> List(a.length()) { a.getLong(it) } })
            assertEquals(14, sent.getJSONArray("days").length())
            assertTrue("the night after a dose taken today is inside the span", start.plusDays(sent.getLong("dayCount") - 1L) > today)
            """{"aligned":{"compoundId":"$custom","eventCount":3,"requiredEvents":3,"isAbstained":false,"nights":[
                {"offset":-1,"scoredEvents":3,"hrvMs":47.0,"restingHrBpm":55.0,"sleepMinutes":420.0,"recoveryPct":60.0},
                {"offset":0,"scoredEvents":3,"hrvMs":49.0,"restingHrBpm":55.0,"sleepMinutes":420.0,"recoveryPct":60.0}],
                "hrvDeltaMs":2.0,"rhrDeltaBpm":0.0,"sleepDeltaMinutes":null},"split":{"exposed":[7,9,11],"unexposed":[0,1,2,3,4,5,6,13]}}"""
        }
        val nights = TrendsNights.load(doses, days, today, perth)
        val history = TrendsHistory.live(doses, days, perth, nights)
        val calibrated = CalibrationDto(90, 4, 14, true, CalibrationStage.CALIBRATED, "Baseline calibrated · 90 nights")

        val reading = AlignedNightsReading(history, custom)
        assertEquals(3, reading.snapshot.eventCount)
        assertEquals("Night 0 is the core's, not the night before the dose", 49.0, reading.rows.first { it.key == "hrv" }.values[2]!!, 1e-9)
        assertEquals(LocalDate.parse("2026-03-08"), reading.latest!!.second)
        assertEquals(doses.last().second, reading.latest!!.first)
        assertTrue(reading.nightZeroText(dates)!!, reading.nightZeroText(dates)!!.endsWith("Night 0 = ${dates.dayMonth(LocalDate.parse("2026-03-08"))}"))

        // Matched nights: the nights after a dose are the 4th, 6th and 8th. The dose's own day is not one of them.
        val hrv = PhysioSeries(TrendLane.HRV.name, "HRV", "ms", Signal.Neutral, days.map { it.hrvMs })
        val model = ExposurePhysiologyModel(14, start, listOf(hrv), listOf(ExposureSeries(custom, List(14) { 1.0 }, setOf(6, 8, 10))), listOf(custom), true, emptyList())
        val matched = MatchedNightsReading(model, custom, calibrated, history.nightDays(custom))
        assertEquals("N exposed = 3 · N matched = 8", matched.cohortText)
        assertEquals((47.0 + 49.0 + 51.0) / 3, matched.rows.single().exposedMean!!, 1e-9)

        // An id with nothing from the core abstains with no nights rather than a guess.
        assertTrue(history.aligned("never_logged_anything").isAbstained)
        assertEquals(0, history.aligned("never_logged_anything").eventCount)
        assertEquals(MatchedNightsReading.Status.NoSeries, MatchedNightsReading(model, custom, calibrated, null).status)
    }

    @After
    fun dropTheSeam() {
        CoreGoose.callSeam = null
    }

    // ---- Bloodwork pairs a delta with the exposure between draws -------------------------------------------------

    @Test
    fun bloodworkPairsTheDeltaWithInterDrawExposure() {
        val s = golden("02_sparse_90d_gaps_missing_spo2")
        val history = TrendsHistory.fromGolden(s)
        assertEquals(1, history.biomarkerDeltas.size)
        val reading = BloodworkReading(history.biomarkerDeltas.first(), history)
        assertEquals(
            "${dates.dayMonthYear(LocalDate.parse("2025-12-01"))} → ${dates.dayMonthYear(LocalDate.parse("2026-03-01"))}",
            reading.datesText(dates),
        )
        assertTrue(reading.deltaText, reading.deltaText.startsWith("-0.30 %"))
        assertTrue(reading.exposureBadges(dates).any { it.startsWith("Evening magnesium") })
        assertNotNull(reading.scale)
    }

    // ---- Secondary physiology on the composite engine ------------------------------------------------------------

    @Test
    fun secondaryScreensDrawOnTheCompositeEngineWithHonestGaps() {
        // Stress: an activity-masked hour is a gap, and the day draws as one composite.
        val zone = ZoneOffset.UTC
        val t0 = LocalDate.parse("2026-03-08").atTime(8, 0).atZone(zone).toEpochSecond()
        val points = listOf(
            DaytimeStress.HourPoint(hour = 8, startTs = t0, level = 1.2, meanHr = 70.0, rmssd = 40.0, maskedForActivity = false, maskReason = null),
            DaytimeStress.HourPoint(hour = 9, startTs = t0 + 3_600, level = 2.0, meanHr = 120.0, rmssd = null, maskedForActivity = true, maskReason = "workout"),
            DaytimeStress.HourPoint(hour = 10, startTs = t0 + 7_200, level = 1.4, meanHr = 72.0, rmssd = 38.0, maskedForActivity = false, maskReason = null),
        )
        val stress = stressDayCompositeSpec(points, 1.3, t0 - 3_600, t0 + 10 * 3_600, emptyList(), zone)
        val stressSamples = stress.lanes.single { it.id == "stress" }.series.single().samples
        assertNull("a masked hour is never drawn as stress", stressSamples[1].value)
        assertEquals(2, honestSegments(stressSamples).size)

        // Recovery: a silence of more than a quarter of an hour in overnight heart rate is a break.
        val beats = listOf(0L, 60L, 120L, 1_200L, 1_260L).map { GooseBeat(t0 - 7 * 3_600 + it, 55.0) }
        assertEquals(listOf(3, 2), GooseNightLines.runs(beats, emptyList(), t0 - 8 * 3_600, t0).map { it.size })
        assertTrue(GooseNightLines.runs(emptyList(), emptyList(), t0 - 8 * 3_600, t0).isEmpty())
    }

    // ---- Words ---------------------------------------------------------------------------------------------------

    private fun hasBannedTrendsJargon(strings: List<String>): Boolean =
        strings.any { s ->
            s.contains("PELT") ||
                s.contains("What-If", ignoreCase = true) ||
                s.contains("What if", ignoreCase = true)
        }

    @Test
    fun noPeltAndNoWhatIfInAnyTrendsString() {
        val anchor = LocalDate.of(2026, 12, 20)
        val shiftDays = (0 until 28).map { idx -> anchor.minusDays((27 - idx).toLong()) }
        val hrvVals = (0 until 28).map { idx -> if (idx < 14) 52.0 else 66.0 }
        val finding = requireNotNull(
            TrendsRegimeShifts.detectForSeries(GooseMetricKey.Hrv.name, "HRV", hrvVals, shiftDays, 1).firstOrNull(),
        )
        val shiftSeries = listOf(TrendRegimeShiftSeries(finding, shiftDays, hrvVals, Signal.Recovery))

        fun side(mean: Double?, days: Int) = CoreRead.MonthSide(mean, days, 0)
        val changes = CoreRead.MonthChanges(
            14,
            mapOf("hrv" to CoreRead.MonthChange(side(66.0, 14), side(52.0, 14), 14.0)),
        )
        val hist = mapOf(GooseMetricKey.Hrv to shiftDays.zip(hrvVals))

        compose.setContent {
            GooseTheme {
                Column {
                    TrendsRegimeShiftDetailContent(
                        series = shiftSeries,
                        exposureNotes = listOf(Triple("Dec 07 · Magnesium", "400 mg", Signal.Recovery)),
                        windowDays = 28,
                        dayFormatter = { it.toString() },
                    )
                    TrendsDeltasDetailScreen(trendsDeltasSummary(changes, hist, anchor), onBack = {})
                }
            }
        }
        compose.waitForIdle()

        val renderedStrings = collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())
        assertTrue("Door 3 Trends detail views must render non-empty semantics", renderedStrings.size > 4)
        assertFalse("Door 3 Trends rendered copy must never expose 'PELT' or 'What-If': $renderedStrings", hasBannedTrendsJargon(renderedStrings))

        // Negative control: detector catches both "PELT" and "What-If" immediately if reintroduced.
        assertTrue(hasBannedTrendsJargon(listOf("PELT · 2 shifts")))
        assertTrue(hasBannedTrendsJargon(listOf("What-If scenario")))
        assertTrue(hasBannedTrendsJargon(listOf("What if projection")))
    }
}
