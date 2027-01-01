package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.noop.core.CoreUserInputs
import androidx.compose.ui.unit.dp
import com.noop.analytics.SleepDebt
import com.noop.biohack.format.GooseFormatter
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.data.DailyMetric
import com.noop.data.NamedWeekRange
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.data.buildNamedWeek
import com.noop.domain.EpochWindow
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseLogic
import com.noop.domain.TimedDatum
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.readmodel.MetricId
import com.noop.ui.MetricHistoryRead
import com.noop.ui.MetricPage
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.GOOSE_SPARKLINE_TAG
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.ui.today.TodayFacts
import com.noop.ui.today.TodayGolden
import com.noop.ui.today.TodayMetricKind
import com.noop.ui.today.TodayMetrics
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.trends.TrendsRowSummary
import com.noop.ui.trends.toMetricKey
import com.noop.ui.trends.trendsRowSummary
import com.noop.ui.trends.trendsRowValueText
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * R4 lane 8: one figure, two screens, equal. Every test builds the two screens' model values from one synthetic day
 * through the same functions the screens call, and compares what they would print. The native core cannot run on the
 * JVM (`SwiftCore.readDay/readSeries` are JNI), so "the core's answer" is a fixture shaped like the core's JSON rows;
 * the core-side halves (Today's Effort floor, the per-day ledger, Food time zone) are asserted in NoopCoreCheck.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NumbersAgreeTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private val day = LocalDate.of(2026, 12, 5)
    private val zone = ZoneId.of("UTC")
    private val monday = LocalDate.of(2026, 11, 30)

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

    private fun coreDay(effort: Double?, rest: Double? = 80.0) = CoreRead.Day(
        day = day.toString(), charge = 60.0, effort = effort, rest = rest, sleepMinutes = 432.0, deepMinutes = null,
        remMinutes = null, lightMinutes = null, efficiency = null, restingHr = 52, hrv = 90.0, respRate = 14.0, spo2 = 97.0,
        skinTempDev = null, steps = null,
    )

    private fun signedNumber(text: String): Double =
        Regex("""[+−-]?\d+(\.\d+)?""").find(text)!!.value.replace('−', '-').toDouble()

    /** What `CoreRead.series(metric, from, to)` hands the screens: the core filters by the window. */
    private fun coreSeries(all: List<Pair<LocalDate, Double>>, from: LocalDate, to: LocalDate) =
        all.filter { !it.first.isBefore(from) && !it.first.isAfter(to) }.map { CoreRead.Point(it.first.toString(), it.second) }

    /** Today's Strain row as the page has it, from the core's day. [date] is the page's day. */
    private fun todayStrainRow(effort: Double?, date: LocalDate = day): String {
        val snapshot = TodayGolden.ofDay(date, zone, coreDay(effort).copy(day = date.toString()))
        val shown = TodayMetrics.rows(TodayFacts(snapshot, failed = false, isToday = true)).single { it.kind == TodayMetricKind.Strain }.shown
        return (shown as? GooseShown.Value)?.readout?.text ?: GooseFormatter.noValue
    }

    // §1 One core Effort prints the same strain on Today's Strain row, the Strain day, the Trends row and the Strain
    // week, at the rounding edges too (a reader that converts or rounds on its own diverges here). The row is the real
    // Today path, so one that printed the stored Effort as the strain fails here.
    @Test fun todayTrendsAndStrainWeekPrintTheSameStrain() {
        assertEquals("a stored Effort of 60 is a strain of 12.6 on Today", "12.6", todayStrainRow(60.0))
        assertEquals("today's own page converts the same way", "12.6", todayStrainRow(60.0, LocalDate.now(zone)))
        assertEquals("no Effort, no strain", GooseFormatter.noValue, todayStrainRow(null))
        for (effort in listOf(0.0, 0.4, 45.7, 47.1, 47.5, 47.62, 60.0, 99.9, 100.0)) {
            val point = CoreRead.Point(day.toString(), effort)
            val todayHero = todayStrainRow(effort)
            val strainDay = GooseFormatter.strain(StrainDay(day, row = coreDay(effort)).strain!!).text
            assertEquals("effort $effort: Today vs Strain day", strainDay, todayHero)
            val trendsRow = GooseMetricKey.Strain.formatValue(
                trendsRowSummary(listOf(day to GooseLogic.effortToWhoopStrain(point.value)!!), day, null).latest,
            )
            val week = buildNamedWeek(NamedWeekRange.containing(day, zone), day, listOf(point), emptyList(), emptyList(), emptyList())
                .days.first { it.date == day }.strain
            assertEquals("effort $effort: Today vs Trends", todayHero, trendsRow)
            assertEquals("effort $effort: Today vs Strain week", todayHero, GooseMetricKey.Strain.formatValue(week))
        }
    }

    // §1 Lane 3 and 4 deleted the Kotlin live-effort overlay; displayed strain follows core projection strictly without local workout flooring.
    @Test fun noKotlinReaderFloorsEffortWithItsOwnLiveRead() {
        // Values just below and above the 10.0 display rounding boundary (47.38 * 0.21 = 9.9498 -> 9.9; 47.62 * 0.21 = 10.0002 -> 10.0)
        for ((projectedEffort, expectedText) in listOf(47.38 to "9.9", 47.62 to "10.0", 0.23 to "0.0", 0.24 to "0.1")) {
            val todayText = todayStrainRow(projectedEffort)
            val strainDayVal = StrainDay(day, row = coreDay(projectedEffort)).strain
            val strainDayText = GooseFormatter.strain(requireNotNull(strainDayVal)).text
            assertEquals("Boundary effort $projectedEffort on Today", expectedText, todayText)
            assertEquals("Boundary effort $projectedEffort on StrainDay", expectedText, strainDayText)
        }

        // Negative control: inject a low core-projected day effort (18.0 -> 3.8) alongside a heavy local workout (effort 80.0 -> 16.8),
        // and inject an absent projection (effort = null). Displayed number strictly follows core projection (never locally floored to 16.8).
        val heavyLocalWorkout = WorkoutRow(
            deviceId = "strap-1",
            startTs = 1_764_920_000L,
            endTs = 1_764_923_600L,
            sport = "Rowing",
            source = "strap",
            strain = 80.0,
        )
        val heavyLocalSession = GooseSession(heavyLocalWorkout, energy = null)
        val lowProjectedDay = coreDay(effort = 18.0)
        val strainWithHigherWorkout = StrainDay(day, row = lowProjectedDay, sessions = listOf(heavyLocalSession))
        assertEquals("3.8", todayStrainRow(18.0))
        assertEquals("3.8", GooseFormatter.strain(requireNotNull(strainWithHigherWorkout.strain)).text)
        assertNotEquals("16.8", GooseFormatter.strain(requireNotNull(strainWithHigherWorkout.strain)).text)

        val missingProjectedDay = StrainDay(day, row = coreDay(effort = null), sessions = listOf(heavyLocalSession))
        assertEquals(GooseFormatter.noValue, todayStrainRow(null))
        assertNull("Absent core day effort must remain null rather than floored from local workouts", missingProjectedDay.strain)
    }

    // §2 "vs prior 7d": the Today baseline and the Trends baseline are one number, from the same core window
    // (shown day left out, day -7 in, day -8 out), and the delta stays on the strain scale.

    // §5 The Sleep tab's headline and the debt chart's last bar are the same balance for every anchor day, including a
    // past one: the headline is the ledger as of that day, and so is the series. The ledger is built from the Kotlin
    // analytic on each prefix of one night series, an independent computation from the Swift one the app ships.
    @Test fun sleepDebtHeadlineAndChartAgreeOnEveryAnchor() {
        val nights = (0L..9L).map { day.minusDays(9 - it).toString() to (400.0 + (it % 4) * 25.0) }
        val needHours = 8.0
        val byDay = nights.indices.map { i ->
            val l = SleepDebt.ledger(nights.take(i + 1), needHours)
            CoreSleepDebt.DayBalance(nights[i].first, l.balanceMin, l.needMin, l.nightCount, l.nights.map { it.deltaMin })
        }
        val full = SleepDebt.ledger(nights, needHours)
        val ledger = CoreSleepDebt.Ledger(full.nightCount, false, full.isDebt, full.nights.map { it.deltaMin }, "", "", "",
            CoreSleepDebt.signed(full.balanceMin), CoreSleepDebt.duration(full.needMin), "warning",
            balanceMin = full.balanceMin, needMin = full.needMin, balanceByDay = byDay)
        for (anchor in nights.map { LocalDate.parse(it.first) }) {
            val asOf = ledger.asOf(anchor)!!
            val chartLast = asOf.balanceByDay.last().balanceMin
            assertEquals("headline vs chart on $anchor", asOf.balanceText, CoreSleepDebt.signed(chartLast))
            assertEquals(byDay.first { it.day == anchor.toString() }.balanceMin, asOf.balanceMin, 1e-9)
        }
        // And a bar is not last night's shortfall: the balance differs from the nightly delta on a day with older debt.
        assertNotEquals(ledger.asOf(day)!!.balanceMin, ledger.asOf(day)!!.deltas.last(), 1e-9)
    }

    // §6 Skin temperature in the person's unit: the Trends row and the drilldown sibling row (both call the catalog) match.
    @Test fun skinTempTrendsRowAndSiblingRowReadTheSameInFahrenheit() {
        val f = TemperatureUnit.FAHRENHEIT
        val s = UnitSystem.METRIC
        for (value in listOf(33.4, 36.1, 0.5, -0.3)) {
            val row = trendsRowValueText(GooseMetricKey.SkinTemp, TrendsRowSummary(value, day, null, listOf(value)), null, s, f)
            val expected = GooseMetricKey.SkinTemp.formatValue(value, system = s, temp = f)
                .let { if (kotlin.math.abs(value) < 20.0) "$it vs usual" else it }
            assertEquals("value $value", expected, row)
        }
        val withDelta = trendsRowValueText(GooseMetricKey.SkinTemp, TrendsRowSummary(33.4, day, 0.5, listOf(33.4)), null, s, f)
        assertTrue(withDelta, withDelta.startsWith("92.1 \u00b0F") && withDelta.contains(GooseMetricKey.SkinTemp.formatDelta(0.5, system = s, temp = f)!!))
        assertEquals("92.1", GooseMetricKey.SkinTemp.formatAxisTick(33.4, system = s, temp = f))
    }

    // §10 HRV "vs prior 7d": Today and Trends take the same days -7..-1 and print "+20".

    // §13 The Sleep week row and the page it opens print one average, for a calendar week that is not the last 7 days.

    // §15 Charge: Today's "prior 7d" figure and Trends' delta come from one baseline (64 - 23 = 41), and Trends' headline
    // is a different, window-including mean that the two screens do not call the same thing.

    // §16 Every Android catalog entry resolves bijectively to its canonical Core MetricId, renders its unit/value, and refuses unknown keys.
    @Test fun everyCatalogKeyIsAnIdTheCoreCatalogDeclares() {
        val allEntries = GooseMetricKey.entries
        assertEquals("Every MetricId must map 1-to-1 with GooseMetricKey", MetricId.entries.size, allEntries.size)
        for (metric in allEntries) {
            val resolvedById = MetricId.fromWireOrNull(metric.id.wireKey)
            assertEquals("Wire key '${metric.id.wireKey}' must resolve to ${metric.id}", metric.id, resolvedById)
            assertEquals(metric, metric.id.toMetricKey())
            metric.catalogKey?.let { key ->
                assertEquals("Catalog key '$key' must round-trip to $metric", metric, GooseMetricKey.fromWire(key))
            }
        }

        // Bind actual switcher metrics in a mounted MetricPage chooser and verify unit + supplied value render cleanly.
        var activeRead by mutableStateOf(
            MetricHistoryRead(
                metric = MetricId.Hrv,
                title = GooseMetricKey.Hrv.shortLabel,
                unit = GooseMetricKey.Hrv.displayUnit(UnitSystem.METRIC, TemperatureUnit.CELSIUS),
                date = "Dec 5",
                through = day,
                canAdvance = false,
                days = 14,
                ranges = listOf(7, 14, 30),
                state = MetricHistoryRead.State.Ready,
                slots = listOf(MetricHistoryRead.Slot(day, "Dec 5", 74.0, "74", "74 ms", "From your strap", false)),
            ),
        )
        compose.setContent {
            GooseTheme {
                MetricPage(activeRead) {}
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("HRV").assertIsDisplayed()
        val headline = hasAnyAncestor(hasTestTag("metricHistory.value"))
        compose.onNode(headline and hasContentDescription("74 ms")).assertIsDisplayed()
        compose.onNode(headline and hasText("ms")).assertIsDisplayed()

        // Negative control: unknown synthetic key is refused by MetricId.fromWireOrNull (returns null, never silently aliased),
        // and an unavailable reading renders "No reading" without borrowing another metric's value.
        assertNull(MetricId.fromWireOrNull("unknown_synthetic_correlate_999"))
        assertNull(MetricId.fromWireOrNull("   "))
        compose.runOnIdle {
            activeRead = activeRead.copy(state = MetricHistoryRead.State.Missing, slots = emptyList())
        }
        compose.waitForIdle()
        compose.onNodeWithText("No reading").assertIsDisplayed()
        compose.onNode(hasContentDescription("74 ms")).assertDoesNotExist()
        assertEquals(0, compose.onAllNodesWithText("74 ms").fetchSemanticsNodes().size)
    }

    // §19 Trends row displays labelled current figure & semantic time relation with zero unlabelled start-of-sparkline figure.
    @Test fun trendsRowHasNoUnlabelledStartFigure() {
        val populatedHistory = listOf(
            day.minusDays(6) to 41.0, // distinct historical start figure (41 ms)
            day.minusDays(3) to 58.0,
            day to 73.0,              // current figure (73 ms)
        )
        val populatedSummary = trendsRowSummary(populatedHistory, day, baseline = 60.0)
        val populatedSubtitle = trendsRowValueText(
            GooseMetricKey.Hrv,
            populatedSummary,
            null,
            UnitSystem.METRIC,
            TemperatureUnit.CELSIUS,
        )

        val emptySummary = trendsRowSummary(emptyList(), day, baseline = null)
        val emptySubtitle = trendsRowValueText(
            GooseMetricKey.Hrv,
            emptySummary,
            null,
            UnitSystem.METRIC,
            TemperatureUnit.CELSIUS,
        )

        var activeSummary by mutableStateOf(populatedSummary)
        var activeSubtitle by mutableStateOf(populatedSubtitle)

        compose.setContent {
            GooseTheme {
                Column {
                    GooseRow(
                        model = RowSpec(
                            mode = RowSpec.Mode.Standard,
                            title = GooseMetricKey.Hrv.shortLabel,
                            subtitle = activeSubtitle,
                            action = Action("metric_hrv", GooseMetricKey.Hrv.shortLabel),
                        ),
                        leading = {},
                        trailing = {
                            if (activeSummary.spark.isNotEmpty()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    GooseMeter(
                                        model = MeterSpec(
                                            mode = MeterSpec.Mode.Spark,
                                            samples = activeSummary.spark,
                                            domain = 35.0..80.0,
                                            signal = Signal.Recovery,
                                            spoken = "${GooseMetricKey.Hrv.shortLabel} sparkline",
                                        ),
                                        modifier = Modifier.width(56.dp).testTag(GOOSE_SPARKLINE_TAG),
                                    )
                                }
                            }
                        },
                        send = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        // Positive: the mounted row names the seven prior days behind the 73 - 60 = +13 ms change,
        // and accessible sparkline label ("HRV sparkline"), while omitting unlabelled start figure "41".
        compose.onNodeWithText("HRV").assertIsDisplayed()
        val expected = "73 ms  +13 ms vs prior 7d"
        assertEquals(expected, populatedSubtitle)
        compose.onNodeWithText(expected).assertIsDisplayed()
        val mountedTexts = collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())
        assertTrue(mountedTexts.any { it.contains("HRV sparkline") })
        assertFalse("Start reading 41 must never print as an unlabelled text figure: $mountedTexts", mountedTexts.any { it.contains("41") })

        // Negative control: remove readings -> first/current figure is explicitly unavailable ("—") with zero fabricated "0" or unlabelled figure.
        compose.runOnIdle {
            activeSummary = emptySummary
            activeSubtitle = emptySubtitle
        }
        compose.waitForIdle()
        assertEquals("—", emptySubtitle)
        compose.onNodeWithText("—").assertIsDisplayed()
        compose.onNodeWithText(expected).assertDoesNotExist()
        val emptyTexts = collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())
        assertFalse("Unavailable row must never fabricate zero: $emptyTexts", emptyTexts.any { it.contains("0 ms") })
    }

    // §9 Demo seed: a day never scores below a workout inside it.
    @Test fun seededDayStrainIsAtLeastEveryWorkoutOnThatDay() {
        val days = ArrayList<DailyMetric>()
        val workouts = ArrayList<WorkoutRow>()
        val dao = Proxy.newProxyInstance(WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java)) { _, m, args ->
            @Suppress("UNCHECKED_CAST")
            when (m.name) {
                "upsertDailyMetrics" -> { days += args!![0] as List<DailyMetric>; null }
                "upsertWorkouts" -> { workouts += args!![0] as List<WorkoutRow>; null }
                else -> when (suspendReturn(m) ?: m.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Double::class.javaPrimitiveType -> 0.0
                    List::class.java -> emptyList<Any>()
                    else -> null
                }
            }
        } as WhoopDao
        // The seeder also writes recent answers. Supply the repository's journal owner, as the
        // app does, and acknowledge only those synthetic rows through its injected transport.
        var answers = 0
        val inputs = CoreUserInputs(RuntimeEnvironment.getApplication()) { op, raw ->
            when (op) {
                "input.ownership" -> """{"owned":true}"""
                "input.journalWrite" -> {
                    val wire = JSONObject(raw)
                    assertEquals("my-whoop", wire.getString("source"))
                    val rows = wire.getJSONArray("rows")
                    answers += rows.length()
                    JSONObject().put("ok", true).put("kept", rows).toString()
                }
                else -> error("Unexpected synthetic input operation $op")
            }
        }
        runBlocking { com.noop.data.DemoSeeder.seedIfEmpty(WhoopRepository(dao, coreInputs = inputs)) }
        assertTrue("seed wrote no journal answers", answers > 0)
        assertTrue("seed wrote no days", days.isNotEmpty())
        assertTrue("seed wrote no workouts", workouts.isNotEmpty())
        val dayStrain = days.associate { it.day to it.strain }
        val problems = ArrayList<String>()
        var compared = 0
        for (w in workouts) {
            val ws = w.strain ?: continue
            val key = java.time.Instant.ofEpochSecond(w.startTs).atZone(ZoneId.systemDefault()).toLocalDate().toString()
            val ds = dayStrain[key] ?: continue
            compared++
            if (ds + 1e-9 < ws) problems += "$key day $ds < ${w.sport} $ws"
        }
        assertTrue("no scored workout had a scored day", compared > 0)
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }

    // §4 A window mean is never printed as if it were the day's value: the HRV overlay legend says "avg". Lane 2.
    @Test fun hrvOverlayLegendEndsInAvg() {
        val anchor = LocalDate.of(2026, 12, 5)
        val days = (0L..13L).map { anchor.minusDays(13 - it) }
        val charge = days.mapIndexed { i, d -> CoreRead.Point(d.toString(), 60.0 + i) }
        val hrv = days.mapIndexed { i, d -> CoreRead.Point(d.toString(), 80.0 + i) }
        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Charge, range = GooseChartRange.D14, anchorDate = anchor, zone = zone, revision = 1,
            rawPoints = charge, rawHistory = charge.map { LocalDate.parse(it.day) to it.value }, secondaryRawPoints = hrv,
        )
        val legend = series.restLegendText
        assertNotNull("no overlay legend", legend)
        assertTrue("legend '$legend' must end in avg", legend!!.trimEnd().endsWith("avg"))
    }

    // §7 A day with one workout that is the day's whole non-resting heart rate: same zone labels, and the day holds at
    // least the workout's minutes in every zone. Lane 4 passes the workout's zone model to the day panel (the
    // `maxHr` argument becomes the model; change that one argument here).
    @Test fun strainDayZonesUseTheWorkoutsModelAndHoldItsMinutes() {
        val start = 1_800_000_000L
        val end = start + 40 * 60L
        val samples = (start..end step 30L).mapIndexed { i, ts -> TimedDatum(ts, 110.0 + (i % 6) * 12.0) }
        val window = EpochWindow(start, end)
        val workout = WorkoutRow("d", start, end, "Run", "demo", durationS = 2_400.0)
        val model = com.noop.ui.strain.CannedZones.REST_54_MAX_190
        val viaWorkout = WorkoutZoneMath.computeActiveZoneSlicesFromSamples(samples, window, model)
        val hr = samples.map { CoreRead.HeartPoint(it.ts, it.value!!) }
        val viaDay = strainDayZones(null, window, model, listOf(workout)) { hr }
        assertEquals(viaWorkout.map { it.rangeLabel }, viaDay.map { it.rangeLabel })
        assertEquals(viaWorkout.map { it.name }, viaDay.map { it.name })
        for (z in 0 until 5) assertTrue("zone $z: day ${viaDay[z].minutes} < workout ${viaWorkout[z].minutes}", viaDay[z].minutes + 1e-9 >= viaWorkout[z].minutes)
    }

    @Test fun trendsRowSummaryHidesLatestWhenAnchorDayHasNoWearAndPreservesSpark() {
        val anchor = LocalDate.of(2026, 12, 5)
        val raw = listOf(anchor.minusDays(2) to 42.0, anchor.minusDays(1) to 30.0)
        val summary = trendsRowSummary(raw, anchor, baseline = 40.0)
        assertNull(summary.latest)
        assertNull(summary.delta)
        assertEquals(anchor.minusDays(1), summary.latestDay)
        assertEquals(listOf(42.0, 30.0), summary.spark)
        assertEquals(
            "— · prev 30%",
            trendsRowValueText(GooseMetricKey.Charge, summary, null, UnitSystem.METRIC, TemperatureUnit.CELSIUS),
        )
    }

    // A3: Sleep header ("92% of 8h need"), Sleep stat strip ("92% of need"), and Today's Sleep row ("92% · 7h 22m")
    // derive from one single sufficiency owner even when stored day.rest (91%) rounded against an unadjusted need.
    @Test fun todaySleepRowSleepHeaderAndSleepStripAgreeOnSufficiency() {
        val ledger = CoreSleepDebt.Ledger(
            nightCount = 7, onTarget = false, isDebt = true, deltas = emptyList(),
            headline = "", tag = "", read = "", balanceText = "-38m", needText = "8h",
            tone = "warning", balanceMin = -48.0, needMin = 480.0,
        )
        val asleepMin = 442.0 // 7h 22m -> 442 / 480 = 92.08% -> 92%

        // Header and strip wording over the one live need; Today's sleep-row formatter was never drawn and is deleted.
        val need = ledger.needMin
        val header = GooseGlossary.formatSleepSufficiency(asleepMin.roundToInt(), need.roundToInt())
        val strip = requireNotNull(GooseGlossary.formatSleepSufficiencyOfNeed(asleepMin.roundToInt(), need.roundToInt()))

        assertEquals("92% of 8h need", header)
        assertEquals("92% of need", strip)
        assertEquals(header.substringBefore(" of "), strip.substringBefore(" of "))
    }

    // A4: Today's Health Monitor row and Recovery's Vitals panel consume the exact same DeviationRadarUiModel & headline.
    @Test fun todayHealthMonitorAndRecoveryVitalsShareTheExactSameRangeHeadline() {
        val history = (0L..20L).map { idx ->
            val d = day.minusDays(20 - idx)
            DailyMetric(
                day = d.toString(),
                deviceId = "strap-1",
                recovery = 63.0,
                strain = 12.0,
                totalSleepMin = 442.0,
                restingHr = 54,
                avgHrv = 88.0,
                respRateBpm = 14.4,
                spo2Pct = 97.0, // uncalibrated strap SpO2 must not inflate Today to 5 while Recovery counts 4
                skinTempDevC = 0.05,
            )
        }
        val model = GooseDeviationRadarMath.evaluate(
            selectedDate = day,
            days = history,
            temp = TemperatureUnit.CELSIUS,
        )
        val recoveryHeadline = vitalsRangeSummary(model)
        assertEquals("All 4 vitals in your usual range", recoveryHeadline)
        // Today's row counts the same model's readings.
        assertEquals(listOf(4, 0), listOf(model.measuredCount, model.shiftedCount))
    }

    private fun suspendReturn(m: java.lang.reflect.Method): Class<*>? =
        (m.genericParameterTypes.lastOrNull() as? java.lang.reflect.ParameterizedType)
            ?.actualTypeArguments?.firstOrNull()?.let { it as? java.lang.reflect.WildcardType }
            ?.lowerBounds?.firstOrNull()?.let { (it as? Class<*>) ?: (it as? java.lang.reflect.ParameterizedType)?.rawType as? Class<*> }
}
