package com.noop.ui.goose


import com.noop.ui.SleepChartViewMode
import com.noop.ui.SleepStateReducer
import com.noop.ui.biohack.formatConsumerDoseTitle
import com.noop.ui.designsystem.weekDayLabel
import com.noop.ui.sleep.SleepNightSection
import com.noop.ui.strain.matches
import com.noop.ui.trends.GooseMetricKey
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.noop.core.CoreRead
import com.noop.core.CoreSleepEpochs
import com.noop.data.NamedWeekRange
import com.noop.data.SleepWeekRecords
import com.noop.data.wakeDate
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.noop.ui.sleep.GooseSleepTelemetryDrawer
import com.noop.ui.sleep.SLEEP_CHART_TAG
import com.noop.ui.sleep.SLEEP_MAJOR_TAG
import com.noop.ui.sleep.SLEEP_STAGE_BAR_TAG
import com.noop.ui.sleep.SleepAverages
import com.noop.ui.sleep.SleepHistoryContent
import com.noop.ui.sleep.SleepNightLinks
import com.noop.ui.sleep.SleepNightPage
import com.noop.ui.sleep.SleepRecordList
import com.noop.ui.sleep.GooseSleepSnapshot
import com.noop.ui.sleep.SleepNightStages
import com.noop.ui.sleep.sleepNightPlotData
import com.noop.ui.sleep.sleepVitalsSeries
import com.noop.ui.sleep.sleepWeekStats
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.sleep.nightRecords
import com.noop.ui.sleep.sleepWeekSeries

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SleepNightPagesTest {
    @get:Rule val compose = createComposeRule()
    private val zone = ZoneId.systemDefault()
    private val date = LocalDate.of(2026, 12, 3)
    private val wake = date.atTime(6, 30).atZone(zone).toEpochSecond()
    private val start = wake - 8 * 3600
    private val periods = listOf(
        0 to 6, 1 to 17, 2 to 32, 1 to 16, 3 to 11, 1 to 32, 2 to 39, 1 to 20,
        3 to 18, 0 to 4, 1 to 30, 2 to 29, 1 to 22, 3 to 27, 0 to 5, 1 to 32,
        2 to 12, 1 to 16, 3 to 35, 1 to 24, 3 to 38, 1 to 11, 0 to 4,
    )
    private val stageNames = listOf("wake", "light", "deep", "rem")
    private val stageCodes = periods.flatMap { (stage, minutes) -> List(minutes * 2) { stage } }
    private val n = stageCodes.size
    private val night = CoreRead.Night(start, wake, 461.0 / 480, 51, 62.0, false, buildList {
        var cursor = start
        for ((stage, minutes) in periods) {
            val end = cursor + minutes * 60L
            add(CoreRead.Night.Stage(stageNames[stage], cursor, end))
            cursor = end
        }
    })
    private fun signal(targets: List<Double>, response: Double, noise: Double, seed: Int): List<Double> {
        val random = kotlin.random.Random(seed)
        var previous = targets[0]
        return stageCodes.map { stage ->
            previous += (targets[stage] - previous) * response + random.nextDouble(-noise, noise)
            previous
        }
    }
    private val heart = signal(listOf(68.0, 55.0, 49.0, 60.0), 0.10, 0.8, 12)
    private val hrs = heart.chunked(4).mapIndexed { i, samples -> CoreRead.HeartPoint(start + i * 120, samples.average()) }
    private val epochs = CoreSleepEpochs.Night(start, wake, 30, n, "fixture", null, null, "scored", "ok",
        stageCodes, List(n) { 0 }, List(n) { 90 },
        signal(listOf(0.16, 0.045, 0.018, 0.035), 0.32, 0.009, 25), stageCodes.map { if (it == 0) 0 else 2 }, heart,
        signal(listOf(26.0, 42.0, 51.0, 37.0), 0.11, 1.8, 41),
        signal(listOf(32.8, 33.15, 33.40, 33.10), 0.025, 0.012, 64))
    private lateinit var view: View

    private fun screenshot(name: String) {
        val dir = System.getenv("GOOSE_S9_SCREENSHOTS") ?: return
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    private fun assertTwoScreens() {
        val scroll = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNode()
        assertTrue("More than two viewports", scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() <= scroll.boundsInRoot.height)
    }

    private fun snapshot(day: CoreRead.Day?) = GooseSleepSnapshot(date, day, night, emptyList(), emptyList(), hrs, null, epochs = epochs)

    /** Whole positions of every text node reading [text], not the part the edge of the list leaves visible. */
    private fun textRects(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes()
        .map { androidx.compose.ui.geometry.Rect(it.positionInRoot, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }

    @Test fun hypnogramLeadsStageTotalsAndOpensNightControls() {
        val day = CoreRead.parseDay("""{"day":"2026-12-03","rest":89,"sleepMinutes":461}""")
        val state = SleepStateReducer.reduce(false, date, day, night)
        var edited: CoreRead.Night? = null
        var metric: Pair<GooseMetricKey, GooseChartRange>? = null
        var section: SleepNightSection? = null
        var mode: SleepChartViewMode? = null
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Column(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceCanvas)) {
                    GooseSubpageHeader("Sleep", date.format(weekDayLabel), {})
                    SleepNightPage(date, state, snapshot(day), null, { edited = it }, {}, false, {},
                        { k, r -> metric = k to r }, { section = it }, {},
                        onViewModeChanged = { mode = it },
                        planner = { GooseHairlineRow(title = "Wake window and alarm") },
                        modifier = Modifier.weight(1f))
                }
            }
        }
        // The major (R5 A3): sleep vs need, the share of the night's need the stored performance implies (461 of 518 min).
        compose.onNodeWithText("SLEEP VS NEED").assertIsDisplayed()
        compose.onNodeWithText("Asleep\u00A07h\u00A041m\u00A0of\u00A08h\u00A038m\u00A0needed", substring = true).assertIsDisplayed()
        compose.onNodeWithText("89% of need").assertExists()
        // The stage names sit in the gutter left of the plot, so no bar or trace is ever drawn over them.
        val chart = compose.onNodeWithTag(SLEEP_CHART_TAG).fetchSemanticsNode().boundsInRoot
        val plot = compose.onNodeWithTag("goose_hypnogram_plot", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val laneNames = listOf(GooseGlossary.STAGE_AWAKE, GooseGlossary.STAGE_REM, GooseGlossary.STAGE_LIGHT, GooseGlossary.STAGE_DEEP)
        assertEquals(listOf("Awake", "REM", "Light", "Deep"), laneNames)
        val gutterNames = laneNames.map { name -> textRects(name).first { it.top >= chart.top && it.bottom <= chart.bottom } }
        for (name in gutterNames) assertTrue("a lane name runs into the plot: $name vs $plot", name.right <= plot.left + 0.5f)
        assertEquals("lane names run top to bottom", gutterNames.sortedBy { it.top }, gutterNames)
        // The rest readout is plain words; none of the old instrument tags is on the page.
        compose.onNodeWithText("Lowest HR ", substring = true).assertIsDisplayed()
        compose.onNodeWithText("after falling asleep", substring = true).assertIsDisplayed()
        for (gone in listOf("NADIR", "EPOCHS", "HYPNOGRAM", "TRACKS", "ONSET")) compose.onNodeWithText(gone, substring = true).assertDoesNotExist()
        // Each stage row carries its share on a track under its name: Deep, REM, Light and Awake.
        val bars = compose.onAllNodes(hasTestTag(SLEEP_STAGE_BAR_TAG), useUnmergedTree = true).fetchSemanticsNodes()
            .map { androidx.compose.ui.geometry.Rect(it.positionInRoot, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }
        assertEquals(4, bars.size)
        for (stage in listOf("Deep", "REM", "Light", "Awake")) {
            val name = textRects(stage).last()
            assertTrue("the stages come after the chart", name.top >= chart.bottom)
            assertTrue("$stage has no track under its name", bars.any { it.top >= name.bottom && it.top - name.bottom < 24f * compose.density.density })
        }
        screenshot("one-night")
        compose.onNodeWithText("Vitals").performClick()
        assertEquals(SleepChartViewMode.TRACKS, mode)
        compose.onNodeWithTag(SLEEP_CHART_TAG).assertExists()
        screenshot("overnight-vitals")
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Edit sleep ›"))
        compose.onNodeWithText("Edit sleep ›").performClick()
        assertEquals(night, edited)
        list.performScrollToNode(hasText("Sleep timing"))
        compose.onNodeWithText("Sleep timing").performClick()
        assertEquals(SleepNightSection.TIMING, section)
        list.performScrollToNode(hasText("Every night"))
        compose.onNodeWithText("Every night").performClick()
        assertEquals(GooseMetricKey.SleepMinutes to GooseChartRange.D30, metric)
    }

    /**
     * Measures the night page on a 1500 px by density 280 phone (about 411 x 857 dp) at font scale 1.0 and 1.3, as
     * DosePageLayoutTest does for the dose page: the major's share of the screen, the text below it (12 sp floor, nothing
     * cut), the scroll range (two screens at most) and the size of every door.
     */
    @Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
    @Test fun theNightChartIsTheMajorAndTheRestOfThePageIsReadable() {
        val day = CoreRead.parseDay("""{"day":"2026-12-03","rest":89,"sleepMinutes":461}""")
        val state = SleepStateReducer.reduce(false, date, day, night)
        var fontScale by mutableStateOf(1f)
        lateinit var listState: androidx.compose.foundation.lazy.LazyListState
        compose.setContent {
            view = LocalView.current
            val base = androidx.compose.ui.platform.LocalDensity.current
            listState = androidx.compose.foundation.lazy.rememberLazyListState()
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(base.density, fontScale),
            ) {
                GooseTheme {
                    Column(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceCanvas)) {
                        GooseSubpageHeader("Sleep", date.format(weekDayLabel), {})
                        SleepNightPage(date, state, snapshot(day), null, {}, {}, false, {}, { _, _ -> }, {}, {},
                            planner = { GooseHairlineRow(title = "Wake window and alarm") },
                            modifier = Modifier.weight(1f), listState = listState)
                    }
                }
            }
        }
        for (scale in listOf(1f, 1.3f)) {
            compose.runOnIdle { fontScale = scale }
            compose.waitForIdle()
            val density = compose.density.density
            val viewportDp = view.height / density
            val major = compose.onNodeWithTag(SLEEP_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
            val majorDp = major.height / density
            val list = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNode()
            // A lazy list reports only what it has composed, so visit every item and add up their heights.
            val sizes = sortedMapOf<Int, Int>()
            val scroller = compose.onNode(hasScrollToIndexAction())
            for (i in 0 until compose.runOnIdle { listState.layoutInfo.totalItemsCount }) {
                scroller.performScrollToIndex(i)
                compose.runOnIdle { listState.layoutInfo.visibleItemsInfo.forEach { sizes[it.index] = it.size } }
            }
            scroller.performScrollToIndex(0)
            val contentDp = sizes.values.sum() / density
            val listDp = list.boundsInRoot.height / density
            println("SLEEP-MEASURE fontScale=$scale viewport=${viewportDp}dp box=${major.height / density}dp chart=${majorDp}dp share=${majorDp / viewportDp} top=${major.top / density}dp content=${contentDp}dp list=${listDp}dp screens=${contentDp / listDp}")
            if (scale == 1f) {
                assertTrue("the major is 0.55 to 0.65 of the first screen, ${majorDp}dp of ${viewportDp}dp", majorDp / viewportDp in 0.55f..0.65f)
                assertTrue("major starts one Group (24 dp) under the 56 dp header", major.top / density in 80f..90f)
            }
            assertTrue("at most two screens, content ${contentDp}dp in a ${listDp}dp list", contentDp <= 2 * listDp)
            val bad = mutableListOf<String>()
            val below = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult))
                .fetchSemanticsNodes().filter { it.boundsInRoot.top >= major.bottom && it.boundsInRoot.top < view.height }
            assertTrue("figures sit under the major", below.isNotEmpty())
            for (node in below) {
                val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
                for (r in results) {
                    if (r.layoutInput.style.fontSize.value < 12f) bad += "${r.layoutInput.text.text}: ${r.layoutInput.style.fontSize} under 12 sp"
                    if ((0 until r.lineCount).any { r.isLineEllipsized(it) }) bad += "${r.layoutInput.text.text}: ellipsized"
                }
            }
            val doors = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).fetchSemanticsNodes()
                .filter { it.boundsInRoot.top >= major.bottom && it.boundsInRoot.bottom <= view.height - 2 }
            assertTrue("the figures row opens a page", doors.isNotEmpty())
            for (door in doors) if (door.boundsInRoot.height / density < 47.5f) bad += "door ${door.boundsInRoot} under 48 dp"
            assertTrue("fontScale $scale: $bad", bad.isEmpty())
            if (scale == 1f) screenshot("night-first-screen")
        }
    }

    /** The vitals series overlays only the measures the night has, and the stages alone read in plain words at either font scale. */
    @Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
    @Test fun theVitalsOverlayOnlyMeasuresWithDataAndTheStagesReadInPlainWords() {
        val dates = GooseDateFormats(is24Hour = true)
        val full = sleepVitalsSeries(sleepNightPlotData(night, epochs, hrs), 1, dates, zone)
        assertEquals(listOf("RSA", "Movement", "Skin temp"), full.overlaySeries.map { it.label })
        assertEquals("bpm", full.unit)
        assertTrue("a night of 30-second intervals is averaged down", full.points.size in 2..240)
        assertEquals(listOf(dates.time(start, zone), dates.time(wake, zone)), full.xTicks.map { it.label })
        val sparse = epochs.copy(motion = null, skinC = null, band = null, rsa = null)
        assertEquals(emptyList<String>(), sleepVitalsSeries(sleepNightPlotData(night, sparse, hrs), 1, dates, zone).overlaySeries.map { it.label })
        var fontScale by mutableStateOf(1f)
        compose.setContent {
            val base = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(base.density, fontScale),
            ) { GooseTheme { SleepNightStages(night, hrs, sparse, 461.0, zone) } }
        }
        for (scale in listOf(1f, 1.3f)) {
            compose.runOnIdle { fontScale = scale }
            compose.waitForIdle()
            compose.onNodeWithText("Lowest HR ", substring = true).assertExists()
            val bad = mutableListOf<String>()
            for (node in compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes()) {
                val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
                for (r in results) {
                    val text = r.layoutInput.text.text
                    val size = r.layoutInput.style.fontSize.value
                    val axisText = Regex("""\d{1,2}:\d{2}( [AP]M)?""").matches(text) || text in listOf("Awake", "REM", "Light", "Deep")
                    if (size < 12f && !(size == 11f && axisText)) bad += "$text: ${size}sp"
                    if ((0 until r.lineCount).any { r.isLineEllipsized(it) }) bad += "$text: ellipsized"
                    for (jargon in listOf("NADIR", "EPOCH", "TOTAL")) if (text.contains(jargon, ignoreCase = true)) bad += "$text: says $jargon"
                }
            }
            assertTrue("stages at $scale: $bad", bad.isEmpty())
        }
    }

    @Test fun linkedRowsCarryTheirNumbers() {
        val pk = com.noop.biohack.PkPreSleepContextSnapshot(date, date.minusDays(1), start, wake, emptyList(),
            lastMealEpochSec = start - 3600, lastMealToBedMinutes = 60)
        val snapshot = GooseSleepSnapshot(date, null, night, emptyList(), emptyList(), emptyList(), null,
            averages = SleepAverages(weekRest = 87.0, monthSleepMinutes = 451.0, weekSleepMinutes = 461.0))
        var section: SleepNightSection? = null
        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SleepNightLinks(true, snapshot, emptyList(), snapshot.averages, pk, zone, { section = it }, {}, { _, _ -> }, { _, _ -> }, {})
                }
            }
        }
        compose.onNodeWithText("1h before bed", substring = true).assertExists()
        compose.onNodeWithText("avg 7h 41m").assertExists()
        compose.onNodeWithText("30-day avg 7h 31m").assertExists()
        compose.onNodeWithText("no naps").performClick()
        assertEquals(SleepNightSection.NAPS, section)
    }

    @Test fun sourceShowsMeasuredSecondsAndKeepsImportedTelemetryUnavailable() {
        val measured = com.noop.analytics.SleepProvenance(date.toString(), com.noop.analytics.SleepProvenanceState.STORED,
            detectorStartTs = start, detectorEndTs = wake,
            coverage = com.noop.analytics.SleepStreamCoverage(28800, 28500, 23000, 21000, 1200, 14310))
        var source by mutableStateOf(measured)
        compose.setContent { GooseTheme { GooseSleepTelemetryDrawer(source) } }
        compose.onNodeWithText("Heart rate").assertExists()
        compose.onNodeWithText("99.0%").assertExists()
        compose.onNodeWithText("49.7%").assertExists()
        compose.onNodeWithText("Detected window").assertExists()
        compose.runOnIdle { source = measured.copy(state = com.noop.analytics.SleepProvenanceState.IMPORTED, coverage = null) }
        compose.onNodeWithText("Sensor detail").assertExists()
        compose.onNodeWithText("Imported").assertExists()
        compose.onNodeWithText("99.0%").assertDoesNotExist()
    }

    @Test fun restoringTheNightKeepsItsScrubbedInstant() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { GooseTheme { SleepNightStages(night, hrs, epochs, 461.0, zone) } }
        val chart = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        val later = chart.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "Later" }
        compose.runOnIdle { later.action(); later.action() }
        compose.onNodeWithText("Lowest HR ", substring = true).assertDoesNotExist()
        val readout = compose.onNode(hasText(" bpm", substring = true)).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        assertTrue("the scrubbed instant reads time, stage and heart rate: $readout", readout.split(" · ").size == 3 && readout.contains("HR "))
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(readout).assertExists()
    }

    @Test fun recordedMarksUseTheNightIntervalAndKeepTiedEntriesSeparate() {
        val at = start + 1000
        val dose = com.noop.biohack.DoseEvent("fixture-dose", "caffeine", "Caffeine", 80.0, at, 5.0)
        val meal = com.noop.core.CoreFood.Meal("snack", at, emptyList(), emptyMap())
        val workout = com.noop.data.WorkoutRow("fixture", wake - 300, wake, "Walk", "manual")
        val records = nightRecords(start, wake, listOf(dose, dose.copy(id = "outside", takenAtEpochSec = wake)),
            listOf(meal, meal.copy(start = start - 1)), listOf(workout))
        assertEquals(listOf(at, at, wake - 300), records.map { it.instant })
        var opened: Pair<String, Long>? = null
        var session: com.noop.data.WorkoutRow? = null
        compose.setContent {
            GooseTheme {
                Column {
                    SleepRecordList(records, start, zone, { id, day -> opened = id to day }, { session = it })
                }
            }
        }
        compose.onNodeWithText(formatConsumerDoseTitle(dose)).performClick()
        assertEquals(dose.id to java.time.Instant.ofEpochSecond(at).atZone(zone).toLocalDate().toEpochDay(), opened)
        compose.onNodeWithText("Walk").performClick()
        assertEquals(workout, session)
    }

    @Test fun sleepWeekChangesMetricAndOpensTheSelectedMemberOfASplitWakeDate() {
        val range = NamedWeekRange.containing(date, zone)
        val split = night.copy(startTs = wake - 2 * 3600, endTs = wake + 45 * 60, stages = emptyList())
        val random = kotlin.random.Random(124)
        val prior = (1..49).map { i -> CoreRead.Point(range.monday.minusDays(i.toLong()).toString(),
            (434 + random.nextInt(-38, 42) + if (i % 7 in 1..2) 17 else 0).toDouble()) }
        val minutes = listOf(418, 451, 395, 461, 438, 469, 429)
        val scores = listOf(84, 88, 77, 89, 87, 93, 85)
        val weekDates = minutes.indices.map { range.monday.plusDays(it.toLong()) }
        val others = weekDates.filter { it != date }.mapIndexed { i, day ->
            val end = day.atTime(6 + (i % 3) / 2, listOf(18, 42, 9, 30, 53, 14)[i]).atZone(zone).toEpochSecond()
            val onset = end - (minutes[day.dayOfWeek.value - 1] + 19) * 60L
            night.copy(startTs = onset, endTs = end, stages = listOf(CoreRead.Night.Stage("light", onset, end)))
        }
        val records = SleepWeekRecords(listOf(split, night) + others,
            prior + weekDates.mapIndexed { i, d -> CoreRead.Point(d.toString(), minutes[i].toDouble()) },
            prior.map { it.copy(value = (it.value / 5.1).coerceAtMost(100.0)) } +
                weekDates.mapIndexed { i, d -> CoreRead.Point(d.toString(), scores[i].toDouble()) },
            weekDates.associate { it.toString() to 480.0 })
        val series = sleepWeekSeries(records, range, false, 1)
        assertEquals(0.0, series.explicitYDomain!!.low, 0.0)
        assertTrue(series.explicitYDomain!!.high >= 480)
        val sparse = records.copy(duration = records.duration.takeLast(2))
        val twoDaySeries = sleepWeekSeries(sparse, range, false, 1)
        assertEquals(2, sleepWeekStats(twoDaySeries.points)!!.count)
        assertEquals(0.0, twoDaySeries.explicitYDomain!!.low, 0.0)
        assertEquals(0.0, twoDaySeries.explicitYTicks!!.first(), 0.0)
        var opened: Pair<LocalDate, CoreRead.Night?>? = null
        compose.setContent {
            view = LocalView.current
            GooseTheme { SleepHistoryContent(range, date, weekDates.last(), records, 1, {}, {}, { day, id -> opened = day to id }) }
        }
        compose.onAllNodesWithText("6h 35m").onFirst().assertExists()
        compose.onAllNodesWithText("7h 49m").onFirst().assertExists()
        compose.onNodeWithText("Days").assertExists()
        compose.onNodeWithText("7 of 7").assertExists()
        compose.onNodeWithText("usual ", substring = true, useUnmergedTree = true).assertExists()
        screenshot("sleep-week")
        compose.onNodeWithText("Performance", ignoreCase = true).performClick()
        compose.onAllNodesWithText("77%").onFirst().assertExists()
        compose.onAllNodesWithText("93%").onFirst().assertExists()
        val phone = GooseDateFormats(android.text.format.DateFormat.is24HourFormat(androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()))
        val nightClock = phone.timeRange(java.time.Instant.ofEpochSecond(split.startTs), java.time.Instant.ofEpochSecond(split.endTs), zone)
        compose.onNodeWithText(nightClock, substring = true).performScrollTo().performClick()
        assertEquals(date to split, opened)
        assertTwoScreens()
        val earlyWake = date.atTime(2, 30).atZone(zone).toEpochSecond()
        assertEquals(date, night.copy(endTs = earlyWake).wakeDate(zone))
    }
}
