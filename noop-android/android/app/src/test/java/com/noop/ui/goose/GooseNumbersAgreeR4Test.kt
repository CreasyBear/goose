package com.noop.ui.goose


import com.noop.ui.GooseLogic
import com.noop.ui.designsystem.buildNamedWeek
import com.noop.ui.today.GooseTodayScreen
import com.noop.ui.trends.GooseBaselines
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.ui.strain.GooseWorkoutHrMath
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.analytics.EffortScore
import com.noop.analytics.SleepDebt
import com.noop.data.DailyMetric
import com.noop.data.NamedWeekRange
import com.noop.data.SleepWeekRecords
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.ui.trends.TrendsRowSummary
import com.noop.ui.trends.trendsRowSummary
import com.noop.ui.trends.trendsRowValueText
import java.io.File
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.noop.ui.sleep.GooseSleepCircadianMath
import com.noop.ui.sleep.sleepHeaderSufficiency
import com.noop.ui.sleep.sleepStripSufficiencySub
import com.noop.ui.sleep.sleepWeekAverageMinutes
import com.noop.ui.sleep.sleepWeekSeries
import com.noop.ui.today.chargeComparisonLine
import com.noop.ui.today.formatTodayHealthMonitorRow
import com.noop.ui.today.formatTodayQuietMeterDeltas
import com.noop.ui.today.formatTodaySleepTrailing

/**
 * R4 lane 8: one figure, two screens, equal. Every test builds the two screens' model values from one synthetic day
 * through the same functions the screens call, and compares what they would print. The native core cannot run on the
 * JVM (`SwiftCore.readDay/readSeries` are JNI), so "the core's answer" is a fixture shaped like the core's JSON rows;
 * the core-side halves (Today's Effort floor, the per-day ledger, Food time zone) are asserted in NoopCoreCheck.
 */
class GooseNumbersAgreeR4Test {
    private val day = LocalDate.of(2026, 12, 5)
    private val zone = ZoneId.of("UTC")
    private val monday = LocalDate.of(2026, 11, 30)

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

    // §1 One core Effort for today prints the same strain on Today's hero, the Trends row and the Strain week, at the
    // rounding edges too (a reader that converts or rounds on its own diverges here).
    @Test fun todayTrendsAndStrainWeekPrintTheSameStrain() {
        for (effort in listOf(0.0, 0.4, 45.7, 47.1, 47.5, 47.62, 99.9, 100.0)) {
            val point = CoreRead.Point(day.toString(), effort)
            val todayHero = GooseLogic.formatStrainFromEffort(coreDay(effort).effort)
            val trendsRow = GooseMetricKey.Strain.formatValue(
                trendsRowSummary(listOf(day to GooseLogic.effortToWhoopStrain(point.value)!!), day, null).latest,
            )
            val week = buildNamedWeek(NamedWeekRange.containing(day, zone), day, listOf(point), emptyList(), emptyList(), emptyList())
                .days.first { it.date == day }.strain
            assertEquals("effort $effort: Today vs Trends", todayHero, trendsRow)
            assertEquals("effort $effort: Today vs Strain week", todayHero, GooseMetricKey.Strain.formatValue(week))
        }
    }

    // §1 Lane 3 and 4 deleted the Kotlin live-effort overlay; nothing may bring a second Effort read back.
    @Test fun noKotlinReaderFloorsEffortWithItsOwnLiveRead() {
        val dir = gooseMain("GooseTheme.kt").parentFile.parentFile.parentFile // .../com/noop
        val offenders = dir.walkTopDown().filter { it.extension == "kt" }
            .filter { Regex("""CoreLiveEffort|preserveLiveEffort|scoredEffort""").containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertTrue("live effort overlay is back in $offenders", offenders.isEmpty())
    }

    // §2 "vs prior 7d": the Today baseline and the Trends baseline are one number, from the same core window
    // (shown day left out, day -7 in, day -8 out), and the delta stays on the strain scale.
    @Test fun strainDeltaIsTheSameNumberOnTodayAndTrends() {
        val effortByDay = (0L..9L).map { day.minusDays(it) to (10.0 + it * 5.0) }.toMap() // day 0 = 10 ... day -9 = 55
        val all = effortByDay.toList()
        val coreWindow = coreSeries(all, day.minusDays(7), day.minusDays(1))
        val todayBase = GooseBaselines.baselineFromPoints(CoreRead.Metric.Effort, coreWindow)!!
        val strainSeries = all.map { it.first to GooseLogic.effortToWhoopStrain(it.second)!! }
        val trendsBase = GooseBaselines.sevenDayBaseline(strainSeries, day)!!
        assertEquals(todayBase, trendsBase, 1e-9)
        val expected = (1L..7L).map { GooseLogic.effortToWhoopStrain(effortByDay[day.minusDays(it)])!! }.average()
        assertEquals("window is days -7..-1", expected, todayBase, 1e-9)
        val live = 47.1
        val todayDelta = formatTodayQuietMeterDeltas(coreDay(live), mapOf(CoreRead.Metric.Effort to todayBase)).strainDelta7d!!
        val trendsSeries = strainSeries.filter { it.first != day } + (day to GooseLogic.effortToWhoopStrain(live)!!)
        val summary = trendsRowSummary(trendsSeries, day, GooseBaselines.sevenDayBaseline(trendsSeries, day))
        assertEquals(signedNumber(todayDelta), signedNumber(GooseMetricKey.Strain.formatDelta(summary.delta)!!), 0.0)
        assertTrue("delta ${summary.delta}", summary.delta!! in -21.0..21.0)
        assertTrue(todayDelta.endsWith(GooseBaselines.SEVEN_DAY_LABEL))
    }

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
    @Test fun hrvDeltaOnTodayAndTrendsIsValueMinusTheSevenDaysBefore() {
        val prior = (1L..7L).map { day.minusDays(it) to 80.0 + it } // 81..87, mean 84
        val all = prior + listOf(day.minusDays(8) to 200.0, day to 104.0)
        val core = GooseBaselines.baselineFromPoints(CoreRead.Metric.Hrv, coreSeries(all, day.minusDays(7), day.minusDays(1)))!!
        val values = GooseBaselines.sevenDayBaseline(all, day)!!
        assertEquals(84.0, core, 1e-9)
        assertEquals(core, values, 1e-9)
        assertEquals(20.0, signedNumber(GooseMetricKey.Hrv.formatDelta(104.0 - values)!!), 0.0)
    }

    // §13 The Sleep week row and the page it opens print one average, for a calendar week that is not the last 7 days.
    @Test fun sleepWeekRowEqualsThePageAverage() {
        val thursday = LocalDate.of(2026, 12, 3)
        val monday = LocalDate.of(2026, 11, 30)
        val pts = (0L..13L).map { thursday.minusDays(it) }.map { it to if (it >= monday) 380.0 + (it.dayOfMonth % 3) * 30 else 470.0 }
        val points = pts.sortedBy { it.first }.map { CoreRead.Point(it.first.toString(), it.second) }
        val page = sleepWeekSeries(SleepWeekRecords(emptyList(), points, emptyList(), emptyMap()),
            NamedWeekRange.containing(thursday, zone), performance = false, revision = 1)
        val row = sleepWeekAverageMinutes(points, thursday, zone)!!
        val inWeek = pts.filter { it.first >= monday }.map { it.second }
        val rolling7 = pts.filter { it.first > thursday.minusDays(7) }.map { it.second }.average()
        assertEquals("row vs independent calendar-week mean", inWeek.average(), row, 1e-9)
        assertNotEquals("data must separate the calendar week from the rolling 7 days", rolling7, row, 1.0)
        assertEquals(page.restSummaryValue, GooseLogic.formatDurationMinutes(row))
    }

    // §15 Charge: Today's "prior 7d" figure and Trends' delta come from one baseline (64 - 23 = 41), and Trends' headline
    // is a different, window-including mean that the two screens do not call the same thing.
    @Test fun chargeSevenDayOnTodayMatchesTheBaselineBehindTheTrendsDelta() {
        val prior = (1L..7L).map { day.minusDays(it) to 41.0 + (if (it % 2 == 0L) 3.0 else -3.0) * (if (it == 7L) 0.0 else 1.0) }
        val all = prior + (day to 64.0)
        val base = GooseBaselines.baselineFromPoints(CoreRead.Metric.Charge, coreSeries(all, day.minusDays(7), day.minusDays(1)))!!
        val line = chargeComparisonLine(yesterday = all.first { it.first == day.minusDays(1) }.second, sevenDay = base)!!
        val summary = trendsRowSummary(all, day, GooseBaselines.sevenDayBaseline(all, day))
        val trendsBase = summary.latest!! - summary.delta!!
        assertEquals(trendsBase, base, 1e-9)
        assertTrue(line, line.contains("prior 7d ${GooseLogic.formatPercent(trendsBase)}"))
        assertTrue(GooseBaselines.SEVEN_DAY_LABEL.contains("prior 7d"))
        val chart = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Charge, range = GooseChartRange.D7, anchorDate = day, zone = zone, revision = 1,
            rawPoints = all.map { CoreRead.Point(it.first.toString(), it.second) }, rawHistory = all,
        )
        val windowAvg = chart.windowStats!!.avg
        assertEquals("headline mean includes today", all.filter { it.first > day.minusDays(7) }.map { it.second }.average(), windowAvg, 1e-9)
        assertNotEquals("window mean and prior-7d are different figures", windowAvg, trendsBase, 0.01)
    }

    // §16 Every catalogKey exists in the core catalog (read from the catalog source, not copied), so no metric lists itself as a correlate.
    @Test fun everyCatalogKeyIsAnIdTheCoreCatalogDeclares() {
        val swift = findUp("Strand/Data/MetricCatalog.swift").readText()
        val coreIds = Regex("""\bd\("([a-z0-9_]+)"""").findAll(swift).map { it.groupValues[1] }.toSet()
        assertTrue("no ids parsed from MetricCatalog.swift", coreIds.size > 20)
        val keyed = GooseMetricKey.entries.mapNotNull { k -> k.catalogKey?.let { k to it } }
        assertTrue(keyed.isNotEmpty())
        val missing = keyed.filter { it.second !in coreIds }.map { "${it.first.name}=${it.second}" }
        assertTrue("catalogKey not in the core catalog: $missing", missing.isEmpty())
        for ((metric, key) in keyed) assertEquals(metric, GooseMetricKey.fromWire(key))
    }

    // §19 The Trends row no longer prints an unlabelled start-of-sparkline figure.
    @Test fun trendsRowHasNoUnlabelledStartFigure() {
        val dir = File(gooseMain("GooseTheme.kt").parentFile.parentFile, "trends")
        val offenders = dir.listFiles { f -> f.extension == "kt" }!!.filter { it.readText().contains("sparkStart") }.map { it.name }
        assertTrue("sparkStart is back in $offenders", offenders.isEmpty())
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
        runBlocking { com.noop.data.DemoSeeder.seedIfEmpty(WhoopRepository(dao)) }
        assertTrue("seed wrote no days", days.isNotEmpty())
        assertTrue("seed wrote no workouts", workouts.isNotEmpty())
        val dayStrain = days.associate { it.day to it.strain }
        val problems = ArrayList<String>()
        for (w in workouts) {
            val ws = w.strain ?: continue
            val key = java.time.Instant.ofEpochSecond(w.startTs).atZone(ZoneId.systemDefault()).toLocalDate().toString()
            val ds = dayStrain[key] ?: continue
            if ((ds ?: 0.0) + 1e-9 < ws) problems += "$key day $ds < ${w.sport} $ws"
        }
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
        val model = GooseWorkoutHrMath.zoneModelFor(null, 190, 54.0)
        val viaWorkout = WorkoutZoneMath.computeActiveZoneSlicesFromSamples(samples, window, model)
        val hr = samples.map { CoreRead.HeartPoint(it.ts, it.value!!) }
        val viaDay = strainDayZones(null, window, model, listOf(workout)) { hr }
        assertEquals(viaWorkout.map { it.rangeLabel }, viaDay.map { it.rangeLabel })
        assertEquals(viaWorkout.map { it.name }, viaDay.map { it.name })
        for (z in 0 until 5) assertTrue("zone $z: day ${viaDay[z].minutes} < workout ${viaWorkout[z].minutes}", viaDay[z].minutes + 1e-9 >= viaWorkout[z].minutes)
    }

    @Test fun zoneModelForUsesTheCoreResolvedMax() {
        val gellishEffort = EffortScore.EffortResult(
            recipeId = "r", value = 10.0, refusal = null, load = null,
            hrMax = 186.0, hrMaxSource = "gellish",
            restingHR = 52.0, restingHRSource = "night",
            samplesTotal = 10, samplesDistinct = 10, samplesUsed = 10,
            rejectedKnown = 0, excludedUnknown = 0, ungatedSamples = 0, rejected = emptyMap(),
            uncountedLowIntensity = 0, creditedSeconds = 600L, coveredSeconds = 600L, windowSeconds = 600L,
            creditedMinutes = 10.0, coveredMinutes = 10.0, gapCount = 0, uncreditedGapSeconds = 0L,
            uncreditedGapMinutes = 0.0, coverage = 1.0, lowCoverage = false,
            zoneScheme = EffortScore.ZoneScheme.HRR50.raw, zoneSeconds = null, zoneMinutes = null,
        )
        assertEquals(186.0, GooseWorkoutHrMath.zoneModelFor(gellishEffort, fallbackMaxHr = 187, fallbackRestingHr = 52.0).maxHr, 0.0)
        assertEquals(200.0, GooseWorkoutHrMath.zoneModelFor(gellishEffort.copy(hrMax = 200.0, hrMaxSource = "override"), fallbackMaxHr = 187, fallbackRestingHr = 52.0).maxHr, 0.0)
        for (invalid in listOf(0.0, Double.NaN)) {
            assertEquals(187.0, GooseWorkoutHrMath.zoneModelFor(gellishEffort.copy(hrMax = invalid), fallbackMaxHr = 187, fallbackRestingHr = 52.0).maxHr, 0.0)
        }
        assertEquals(187.0, GooseWorkoutHrMath.zoneModelFor(null, fallbackMaxHr = 187, fallbackRestingHr = 52.0).maxHr, 0.0)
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

    // §11 + §12 Tonight's need and repayment come from the ledger's numbers, not from its display text. Lane 6.
    @Test fun tonightNeedReadsTheLedgerNumbersAndNamesTheDebt() {
        fun ledger(balance: Double, need: Double, debt: Boolean) = CoreSleepDebt.Ledger(
            nightCount = 7, onTarget = !debt, isDebt = debt, deltas = emptyList(), headline = "?", tag = "?", read = "",
            balanceText = "?", needText = "?", tone = "warning", balanceMin = balance, needMin = need,
        )
        val nights = (0L..6L).map {
            val wake = LocalDate.of(2026, 12, 5).minusDays(6 - it)
            GooseSleepCircadianMath.NightWindowInput(wake, wake.atStartOfDay(zone).toEpochSecond() - 3_600L, wake.atStartOfDay(zone).toEpochSecond() + 6 * 3_600L)
        }
        val debtModel = GooseSleepCircadianMath.evaluate(LocalDate.of(2026, 12, 5), nights, zone, sleepDebt = ledger(-87.0, 480.0, true))
        assertEquals("need 480 + a third of the 87 min debt", 509, debtModel.tonightNeedMinutes)
        assertTrue(debtModel.targetBedtimeReasonText, debtModel.targetBedtimeReasonText.replace(" ", "").contains("1h27m"))
        val onTarget = GooseSleepCircadianMath.evaluate(LocalDate.of(2026, 12, 5), nights, zone, sleepDebt = ledger(0.0, 450.0, false))
        assertEquals("the ledger's own need", 450, onTarget.tonightNeedMinutes)
    }

    // §17 The same values give the same "usual" range on the Sleep week page and the Every night page. Lane 6 (week page) with lane 0's `rollingPriorBands`.
    @Test fun sleepWeekAndEveryNightPrintTheSameUsualRange() {
        val range = NamedWeekRange.containing(monday, zone)
        val prior = (1L..28L).map { monday.minusDays(it) to 380.0 + ((it * 37) % 90) }
        val points = (prior + (monday to 420.0)).sortedBy { it.first }.map { CoreRead.Point(it.first.toString(), it.second) }
        val week = sleepWeekSeries(SleepWeekRecords(emptyList(), points, emptyList(), emptyMap()), range, performance = false, revision = 1)
        val every = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.SleepMinutes, range = GooseChartRange.D30, anchorDate = monday, zone = zone, revision = 1,
            rawPoints = points, rawHistory = points.map { LocalDate.parse(it.day) to it.value },
        )
        val a = week.baselineBand ?: error("week page has no usual range")
        val b = every.baselineBand?.let { it.low to it.high } ?: every.perPointBands.lastOrNull { it != null } ?: error("every-night page has no usual range")
        assertEquals("low", b.first, a.low, 1e-6)
        assertEquals("high", b.second, a.high, 1e-6)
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
        val storedRest = 91.0

        val header = sleepHeaderSufficiency(asleepMin, storedRest, ledger)!!
        val strip = sleepStripSufficiencySub(asleepMin, storedRest, ledger)!!
        val todayRow = formatTodaySleepTrailing(asleepMin, storedRest, ledger.needMin)

        assertEquals("92% of 8h need", header)
        assertEquals("92% of need", strip)
        assertEquals("92% · 7h 22m", todayRow)
        assertEquals(header.substringBefore(" of "), strip.substringBefore(" of "))
        assertEquals(header.substringBefore(" of "), todayRow.substringBefore(" · "))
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
        val (todaySubtitle, todayTrailing) = formatTodayHealthMonitorRow(model)

        assertEquals("All 4 vitals in your usual range", recoveryHeadline)
        assertEquals(recoveryHeadline, todaySubtitle)
        assertEquals("4/4", todayTrailing)
    }

    private fun suspendReturn(m: java.lang.reflect.Method): Class<*>? =
        (m.genericParameterTypes.lastOrNull() as? java.lang.reflect.ParameterizedType)
            ?.actualTypeArguments?.firstOrNull()?.let { it as? java.lang.reflect.WildcardType }
            ?.lowerBounds?.firstOrNull()?.let { (it as? Class<*>) ?: (it as? java.lang.reflect.ParameterizedType)?.rawType as? Class<*> }

    companion object {
        /** A file under `noop-android/` found by walking up from the test's working directory. */
        fun findUp(relative: String): File {
            var dir: File? = File("").absoluteFile
            while (dir != null) {
                val hit = File(dir, relative)
                if (hit.isFile) return hit
                dir = dir.parentFile
            }
            error("$relative not found above ${File("").absolutePath}")
        }

        fun gooseMain(name: String): File = findUp("android/app/src/main/java/com/noop/ui/goose/$name")
    }
}
