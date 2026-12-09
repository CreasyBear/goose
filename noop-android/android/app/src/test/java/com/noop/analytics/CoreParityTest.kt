package com.noop.analytics

import com.noop.data.HrSample
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Fork (DX23876), Android without Room (`docs/fork/android/CORE-ONLY-PLAN.md`): the Kotlin copies Android's screens
 * still run, checked against the Swift code iOS runs. `CoreParityOracleTests.swift` writes generated inputs with the
 * Swift answers to `core_parity/`; this runs the Kotlin copy over the same inputs. Every oracle on disk needs a
 * runner here, so a new one cannot be skipped.
 */
class CoreParityTest {
    private fun hr(a: JSONArray?): List<HrSample> = (0 until (a?.length() ?: 0)).map {
        val p = a!!.getJSONArray(it)
        HrSample(deviceId = "parity", ts = p.getLong(0), bpm = p.getInt(1))
    }

    /** A daily row from its Codable-shaped JSON. */
    private fun daily(o: JSONObject): com.noop.data.DailyMetric {
        fun d(k: String) = if (!o.has(k) || o.isNull(k)) null else o.getDouble(k)
        return com.noop.data.DailyMetric(deviceId = "parity", day = o.getString("day"), totalSleepMin = d("totalSleepMin"),
            recovery = d("recovery"), avgHrv = d("avgHrv"), restingHr = d("restingHr")?.toInt(), strain = d("strain"),
            respRateBpm = d("respRateBpm"), skinTempDevC = d("skinTempDevC"))
    }
    private fun dailies(a: JSONArray) = (0 until a.length()).map { daily(a.getJSONObject(it)) }

    private fun doubles(a: JSONArray) = (0 until a.length()).map { a.getDouble(it) }
    private fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }
    private fun bools(a: JSONArray) = (0 until a.length()).map { a.getBoolean(it) }
    private fun obj(vararg pairs: Pair<String, Any?>): Map<String, Any?> = mapOf(*pairs)

    /** A Kotlin SCREAMING_CASE name as the Swift case name it mirrors (`NO_DATA` → `noData`). */
    private fun camel(name: String): String = name.lowercase().split('_')
        .mapIndexed { k, w -> if (k == 0) w else w.replaceFirstChar { it.uppercase() } }.joinToString("")

    /** Each oracle's Kotlin runner: the input as JSON, the answer as plain values (maps, lists, numbers, null). */
    private val runners: Map<String, (JSONObject) -> Any?> = mapOf(
        "StagePercentages.wholePercentages" to { i -> StagePercentages.wholePercentages(doubles(i.getJSONArray("parts"))) },
        "HeartRateRecovery.calculate" to { i ->
            HeartRateRecovery.calculate(hr(i.getJSONArray("hr")), i.getLong("start"), i.getLong("end"), i.getDouble("maxHr"))
                ?.let { obj("endHr" to it.endHr, "after1Minute" to it.after1Minute, "after2Minutes" to it.after2Minutes,
                            "after5Minutes" to it.after5Minutes) }
        },
        "StreakCalculator.streaks" to { i ->
            StreakCalculator.streaks(strings(i.getJSONArray("days")), bools(i.getJSONArray("qualified")), i.getString("today"))
                .let { obj("current" to it.current, "longest" to it.longest) }
        },
        "CircadianEngine.bodyClock" to { i ->
            val t = i.getDouble("tempMin")
            val w = CircadianEngine.idealSleepWindow(t, i.getDouble("duration"))
            obj("chronotype" to CircadianEngine.chronotype(t).raw, "bed" to w?.bedHour, "wakeHour" to w?.wakeHour,
                "offset" to CircadianEngine.sleepWindowOffsetHours(t, i.getDouble("wake")))
        },
        "ActivityHeatmap.build" to { i ->
            val v = i.getJSONObject("values")
            val values = v.keys().asSequence().associateWith { v.getDouble(it) }
            val g = ActivityHeatmap.build(values, i.getString("today"), i.getInt("weeks"))
            obj("weeks" to g.weeks, "scale" to g.scale,
                "columns" to g.columns.map { col -> col.map { c -> obj("day" to c.day, "value" to c.value, "level" to c.level) } })
        },
        "SleepDebt" to { i ->
            val rows = i.getJSONArray("series")
            val series = (0 until rows.length()).map { k ->
                val row = rows.getJSONObject(k)
                row.getString("day") to (if (row.isNull("min")) null else row.getDouble("min"))
            }
            val need = i.getDouble("need")
            val window = i.getInt("window")
            val imp = i.getJSONObject("imported")
            val ledger = SleepDebt.ledger(series, need, window)
            obj("credited" to SleepDebt.creditedSleepMin(if (i.isNull("main")) null else i.getDouble("main"), i.getDouble("nap")),
                "series" to SleepDebt.debtSeries(series, need, imp.keys().asSequence().associateWith { imp.getDouble(it) }, window)
                    .map { obj("day" to it.first, "value" to it.second) },
                "balance" to ledger.balanceMin, "needMin" to ledger.needMin,
                "nights" to ledger.nights.map { obj("day" to it.day, "slept" to it.sleptMin, "delta" to it.deltaMin) })
        },
        "StressIndex.components" to { i ->
            StressIndex.componentsRaw(doubles(i.getJSONArray("rr")))
                ?.let { obj("mo" to it.moSec, "amo" to it.aMoPercent, "mxdmn" to it.mxDMnSec, "si" to it.si) }
        },
        "VitalityEngine" to { i ->
            fun d(k: String) = if (i.isNull(k)) null else i.getDouble(k)
            val inputs = VitalityEngine.Inputs(i.getDouble("age"), d("rhr"), d("vo2"), d("evo2"), d("sleep"), d("cons"),
                                               d("rmssd"), d("rnorm"), d("steps"))
            obj("norm" to VitalityEngine.rmssdNorm(i.getDouble("age")),
                "consistency" to VitalityEngine.sleepConsistency(doubles(i.getJSONArray("nightly"))),
                "contributions" to VitalityEngine.contributions(inputs).map { obj("key" to it.key, "label" to it.label, "lnHazard" to it.lnHazard) },
                "result" to VitalityEngine.compute(inputs)?.let {
                    obj("vitality" to it.vitality, "bodyAge" to it.bodyAge, "deltaYears" to it.deltaYears, "bandYears" to it.bandYears)
                })
        },
        "FitnessAgeEngine" to { i ->
            val age = i.getDouble("age"); val sex = i.getString("sex"); val rhr = i.getDouble("rhr")
            val pa = FitnessAgeEngine.physicalActivityIndexFromStrain(i.getInt("days"), i.getDouble("strain"))
            obj("bmi" to FitnessAgeEngine.bmi(i.getDouble("weight"), i.getDouble("height")), "pa" to pa,
                "vo2" to FitnessAgeEngine.estimateVO2max(age, sex, i.getDouble("waist"), rhr, pa),
                "fitnessAge" to FitnessAgeEngine.fitnessAge(age, sex, rhr, pa),
                "nightsUntilReady" to FitnessAgeEngine.nightsUntilReady(i.getInt("rhrDays")))
        },
        "HRZones" to { i ->
            val set = HrZones.zones(maxHR = i.getDouble("maxHR"))
            val t = HrZones.timeInZone(hr(i.getJSONArray("hr")), set)
            obj("zones" to set.zones.map { obj("n" to it.number, "lower" to it.lower, "upper" to it.upper, "pct" to it.lowerPct) },
                "maxHR" to set.maxHR, "seconds" to t.seconds, "below" to t.belowZone1)
        },
        "HRVAnalyzer.rmssdRaw" to { i -> HrvAnalyzer.rmssdRaw(doubles(i.getJSONArray("nn"))) },
        "DaytimeStress.analyze" to { i ->
            val rrRows = i.getJSONArray("rr")
            val rr = (0 until rrRows.length()).map { k ->
                val p = rrRows.getJSONArray(k)
                com.noop.data.RrInterval(deviceId = "parity", ts = p.getLong(0), rrMs = p.getInt(1))
            }
            val res = DaytimeStress.analyze(hr(i.getJSONArray("hr")), rr, tzOffsetSeconds = i.getLong("tz"))
            obj("hours" to res.hours.map { obj("hour" to it.hour, "startTs" to it.startTs, "level" to it.level,
                                               "meanHR" to it.meanHr, "rmssd" to it.rmssd) },
                "sustainedHigh" to res.sustainedHigh, "sustainedRun" to res.sustainedRun, "dayMean" to res.dayMean,
                "peakHour" to res.peak?.hour)
        },
        "TrainingLoadEngine.evaluate" to { i ->
            val rows = i.getJSONArray("days")
            val days = (0 until rows.length()).map { k ->
                val row = rows.getJSONObject(k)
                TrainingLoadEngine.DailyLoad(row.getString("day"), if (row.isNull("load")) null else row.getDouble("load"))
            }
            val res = TrainingLoadEngine.evaluate(days)
            obj("state" to res.state.name.lowercase(), "reason" to res.unavailableReason?.name?.let(::camel),
                "contiguous" to res.contiguousDays, "start" to res.startDay, "end" to res.endDay,
                "points" to res.points.map { obj("day" to it.day, "load" to it.load, "ctl" to it.chronicLoad,
                                                 "atl" to it.acuteLoad, "balance" to it.balance) })
        },
        "BatteryEstimator.estimate" to { i ->
            val rows = i.getJSONArray("samples")
            val samples = (0 until rows.length()).map { k -> rows.getJSONArray(k).let { it.getDouble(0).toLong() to it.getDouble(1) } }
            BatteryEstimator.estimate(samples, i.getDouble("rated"))
                ?.let { obj("remaining" to it.remainingHours, "source" to it.source.name.lowercase(), "soc" to it.currentSoc) }
        },
        "RecoveryForecaster.forecast" to { i ->
            RecoveryForecaster.forecast(doubles(i.getJSONArray("charge")), doubles(i.getJSONArray("effort")),
                if (i.isNull("today")) null else i.getDouble("today"), i.getDouble("planned"),
                if (i.isNull("need")) null else i.getDouble("need"), i.getInt("needNights"))
                ?.let { obj("charge" to it.charge, "band" to it.band, "baseline" to it.baseline, "planned" to it.plannedSleepHours) }
        },
        "Baselines" to { i ->
            val cfg = when (i.getString("kind")) { "hrv" -> Baselines.hrvCfg; "rhr" -> Baselines.restingHRCfg; else -> Baselines.respCfg }
            val days = strings(i.getJSONArray("days")); val today = i.getString("today")
            val raw = i.getJSONArray("values")
            val values = (0 until raw.length()).map { if (raw.isNull(it)) null else raw.getDouble(it) }
            fun state(s: BaselineState) = obj("baseline" to s.baseline, "spread" to s.spread, "n" to s.nValid,
                                              "since" to s.nightsSinceUpdate, "status" to s.status.name.lowercase())
            val coverage = Baselines.recentHrvCoverage(days, values, today)
            obj("fold" to state(Baselines.foldHistory(values, cfg)),
                "foldEpoch" to state(Baselines.foldHistory(values, days, cfg, i.getDouble("epoch"))),
                "cutoff" to Baselines.cutoffKey(today, i.getInt("carry")),
                "observed" to coverage.observed, "missing" to coverage.missing,
                "since" to Baselines.nightsSinceNewestValidNight(days, values, today))
        },
        "StepsCounter.stepsInWindow" to { i ->
            val rows = i.getJSONArray("rows")
            StepsCounter.stepsInWindow((0 until rows.length()).map { k ->
                val r = rows.getJSONObject(k)
                com.noop.data.StepSample(deviceId = "parity", ts = r.getLong("ts"), counter = r.getInt("counter"),
                                         activityClass = if (r.isNull("cls")) null else r.getInt("cls"))
            })
        },
        "HRVReadiness.evaluate" to { i ->
            val raw = i.getJSONArray("hrv")
            HRVReadiness.evaluate((0 until raw.length()).map { if (raw.isNull(it)) null else raw.getDouble(it) })
                ?.let { obj("tier" to camel(it.tier.name), "baseline" to it.baseline7Ms, "low" to it.normalLowMs, "high" to it.normalHighMs) }
        },
        "StepsEstimateEngine.estimate" to { i ->
            StepsEstimateEngine.estimate(i.getDouble("motion"),
                StepsEstimateEngine.Calibration(coefficient = i.getDouble("coefficient"), sampleDays = 10, confidence = 0.5, manual = false))
        },
        "SleepStageTotals.mainNightIndex" to { i ->
            val b = i.getJSONArray("blocks")
            SleepStageTotals.mainNightIndex((0 until b.length()).map { k -> b.getJSONArray(k).let { SleepStageTotals.NightBlock(it.getLong(0), it.getLong(1)) } },
                i.getLong("offset"), if (i.isNull("habitual")) null else i.getLong("habitual"))
        },
        "RhythmScreener" to { i ->
            val w = i.getJSONArray("windows")
            val results = (0 until w.length()).map { k ->
                val x = w.getJSONObject(k)
                RhythmScreener.screenWindow(RhythmScreener.WindowInput(
                    rrMs = doubles(x.getJSONArray("rr")),
                    ts = x.getJSONArray("ts").let { a -> (0 until a.length()).map { a.getInt(it) } },
                    ppgIBIms = if (x.isNull("ppg")) null else doubles(x.getJSONArray("ppg")),
                    motionStill = x.getBoolean("still"), meanHR = x.getDouble("hr")))
            }
            val night = RhythmScreener.summarizeNight(results)
            obj("windows" to results.map { obj("label" to it.label.raw, "sd1" to it.sd1, "sd2" to it.sd2, "ratio" to it.sd1sd2,
                                               "norm" to it.normRmssd, "tpr" to it.turningPointRate, "ectopic" to it.ectopicFraction,
                                               "n" to it.nBeats, "confidence" to it.confidence.name.lowercase(),
                                               "agreed" to it.agreedAcrossSources) },
                "readable" to night.readableWindows, "steady" to night.steadyWindows, "occasional" to night.occasionalWindows,
                "varied" to night.variedWindows, "recurred" to night.variationRecurred, "overall" to night.overall.raw)
        },
        "CoachSuggestions.suggestions" to { i ->
            CoachSuggestions.suggestions(if (i.isNull("today")) null else daily(i.getJSONObject("today")), dailies(i.getJSONArray("recent")))
        },
        "EffectRanker.rank" to { i ->
            fun sets(o: JSONObject) = o.keys().asSequence().associateWith { k -> strings(o.getJSONArray(k)).toSet() }
            val out = i.getJSONObject("outcome")
            EffectRanker.rank(sets(i.getJSONObject("behaviors")), sets(i.getJSONObject("controls")),
                              out.keys().asSequence().associateWith { out.getDouble(it) }, "charge").map {
                obj("behavior" to it.behavior, "lag" to it.lag, "delta" to it.effect.delta, "d" to it.effect.cohensD,
                    "p" to it.effect.pApprox, "n" to it.effect.nWith, "nWithout" to it.effect.nWithout,
                    "adjustedP" to it.adjustedP, "fdr" to it.fdrSignificant, "confidence" to it.confidence.raw)
            }
        },
        "StrapComparison.compare" to { i ->
            // Swift spells the case `restingHR`; every other kind is the plain camel case.
            fun swiftName(kind: MetricArbitrationPolicy.MetricKind) =
                if (kind == MetricArbitrationPolicy.MetricKind.RESTING_HR) "restingHR" else camel(kind.name)
            fun kinds(o: JSONObject) = o.keys().asSequence().mapNotNull { k ->
                MetricArbitrationPolicy.MetricKind.entries.firstOrNull { swiftName(it) == k }?.let { it to o.getDouble(k) }
            }.toMap()
            StrapComparison.compare(kinds(i.getJSONObject("a")), kinds(i.getJSONObject("b"))).map {
                obj("metric" to swiftName(it.metric), "a" to it.a, "b" to it.b, "agreement" to camel(it.agreement.name))
            }
        },
        "HypnogramCoverage.isHoled" to { i ->
            HypnogramCoverage.isHoled(if (i.isNull("stages")) null else i.getString("stages"), i.getDouble("span"))
        },
        "SleepWindowReclip.reclip" to { i ->
            SleepWindowReclip.reclip(i.getString("stages"), i.getLong("start"), i.getLong("oldEnd"), i.getLong("newStart"),
                                     i.getLong("newEnd"))?.let(::canonical)
        },
        "DaytimeBaselines" to { i ->
            val tz = i.getLong("tz")
            val days = i.getJSONArray("days")
            val aggregates = (0 until days.length()).map { k ->
                val d = days.getJSONObject(k)
                val rr = d.getJSONArray("rr").let { a -> (0 until a.length()).map { a.getJSONArray(it).let { p ->
                    com.noop.data.RrInterval(deviceId = "parity", ts = p.getLong(0), rrMs = p.getInt(1)) } } }
                DaytimeBaselines.dayDaytimeAggregate(hr(d.getJSONArray("hr")), rr, tz)
            }
            val mode: Any = when (val m = DaytimeBaselines.scoringModeFromAggregates(aggregates)) {
                is DaytimeStress.ScoringMode.BaselineRelative ->
                    obj("hr" to m.hr.baseline, "hrSpread" to m.hr.spread, "rmssd" to m.rmssd?.baseline, "rmssdSpread" to m.rmssd?.spread)
                else -> "dayRelative"
            }
            obj("aggregates" to aggregates.map { obj("hr" to it.hr, "rmssd" to it.rmssd) }, "mode" to mode)
        },
        "ActivityCostEngine.evaluate" to { i ->
            val sp = i.getJSONObject("sports"); val rec = i.getJSONObject("recovery")
            ActivityCostEngine.evaluate(sp.keys().asSequence().associateWith { strings(sp.getJSONArray(it)).toSet() },
                                        rec.keys().asSequence().associateWith { rec.getDouble(it) }).map {
                obj("sport" to it.sport, "delta" to it.delta, "next" to it.meanNextMorning, "base" to it.baselineMean)
            }
        },
        "SleepEdits" to { i ->
            fun session(a: JSONArray) = com.noop.data.SleepSession(deviceId = "parity", startTs = a.getLong(0), endTs = a.getLong(1),
                startTsAdjusted = a.getLong(2).takeIf { it >= 0 })
            val x = session(i.getJSONArray("a")); val y = session(i.getJSONArray("b"))
            val w = SleepEditGuard.clampedEditWindow(x.startTs, x.endTs, i.getLong("now"))
            val g = SleepGroupEdit.groupWindow(listOf(x, y))
            obj("duplicate" to SleepSessionDedup.isDuplicate(x, y),
                "keyed" to SleepSessionDedup.safeKeyedStart(i.getLong("onset"), x.startTs, x.endTs),
                "edit" to w?.let { listOf(it.first, it.second) }, "group" to g?.let { listOf(it.first, it.second) })
        },
        "StressOnsetDetector" to { i ->
            val config = StressOnsetDetector.Config(enabled = i.getBoolean("enabled"), autoNudge = i.getBoolean("auto"),
                                                    quietHoursEnabled = i.getBoolean("quiet"))
            var state = StressOnsetDetector.State()
            val steps = i.getJSONArray("steps")
            (0 until steps.length()).map { k ->
                val st = steps.getJSONObject(k)
                val rr = st.getJSONArray("rr").let { a -> (0 until a.length()).map { a.getInt(it) } }
                val d = StressOnsetDetector.evaluate(rr, if (st.isNull("hr")) null else st.getDouble("hr"),
                    if (st.isNull("motion")) null else st.getDouble("motion"), st.getBoolean("session"), state, config,
                    st.getLong("now"), i.getLong("tz"))
                state = d.nextState
                obj("nudge" to d.shouldNudge, "reason" to camel(d.reason.name), "fast" to d.fastRMSSD, "baseline" to d.baselineRMSSD,
                    "stateBaseline" to state.baselineRMSSD, "below" to state.wasBelow, "last" to state.lastFireAt,
                    "pending" to state.pendingEdgeAt)
            }
        },
        "SedentaryDetector" to { i ->
            val config = SedentaryConfig(enabled = true, notificationsMasterOn = true, thresholdMinutes = i.getInt("threshold"))
            var state = SedentaryState()
            val steps = i.getJSONArray("steps")
            (0 until steps.length()).map { k ->
                val st = steps.getJSONObject(k)
                val g = st.getJSONArray("g").let { a -> (0 until a.length()).map { a.getJSONArray(it).let { p ->
                    com.noop.data.GravitySample(deviceId = "parity", ts = p.getDouble(0).toLong(), x = p.getDouble(1),
                                                y = p.getDouble(2), z = p.getDouble(3)) } } }
                val d = SedentaryDetector.evaluate(g, state, config, st.getBoolean("worn"), st.getLong("now"), i.getLong("tz"))
                state = d.nextState
                obj("buzz" to d.shouldBuzz, "bout" to d.bout?.let { listOf(it.start, it.end) },
                    "processed" to state.lastProcessedGravityTs, "lastBuzz" to state.lastBuzzAt)
            }
        },
        "FusionResolver.resolve" to { i ->
            val raw = i.getJSONArray("inputs")
            val inputs = (0 until raw.length()).map { k -> raw.getJSONObject(k).let { o ->
                FusionInput(FusionSource.entries.first { it.id == o.getString("source") }, o.getDouble("value")) } }
            FusionResolver.resolve(i.getString("key"), inputs)?.let { p ->
                obj("value" to p.value, "winner" to p.winningSource.id, "agreement" to camel(p.agreement.name),
                    "contributors" to p.contributors.map { obj("source" to it.source.id, "value" to it.value, "tier" to it.tier,
                                                               "priority" to it.sourcePriority, "reason" to it.reason) })
            }
        },
        "WeeklyDigestEngine.build" to { i ->
            val raw = i.getJSONObject("by")
            val by = raw.keys().asSequence().associate { k ->
                WeeklyMetric.entries.first { it.key == k } to raw.getJSONObject(k).let { o -> o.keys().asSequence().associateWith { o.getDouble(it) } }
            }
            val d = WeeklyDigestEngine.build(by, i.getString("anchor"), i.getDouble("factor"))
            obj("start" to d.weekStart, "end" to d.weekEnd, "days" to d.daysWithData, "sleepSD" to d.sleepConsistencySD,
                "balance" to d.balance.name.lowercase(), "focal" to d.focalPoints,
                "metrics" to d.metrics.map { obj("metric" to it.metric.key, "mean" to it.thisWeek.mean, "median" to it.thisWeek.median,
                                                 "delta" to it.weekOverWeek.delta, "baseline" to it.baselineMean, "vs" to it.vsBaseline) })
        },
        "ChargeBaselines.resolve" to { i ->
            val res = ChargeBaselines.resolve(dailies(i.getJSONArray("imported")), dailies(i.getJSONArray("own")), i.getString("scoredDay"),
                                              i.getDouble("hrvEpoch"), i.getDouble("recEpoch"))
            fun st(s: BaselineState) = obj("baseline" to s.baseline, "spread" to s.spread, "n" to s.nValid, "status" to s.status.name.lowercase())
            fun hist(h: ChargeBaselines.History) = obj("days" to h.dayKeys, "values" to h.values)
            obj("hrv" to st(res.hrv), "rhr" to st(res.restingHR), "resp" to st(res.resp), "hrvHistory" to hist(res.hrvHistory),
                "rhrHistory" to hist(res.restingHRHistory), "respHistory" to hist(res.respHistory))
        },
        "ChargeDrivers.chargeDrivers" to { i ->
            fun b(k: String): BaselineState? = if (i.isNull(k)) null else i.getJSONArray(k).let { v ->
                BaselineState(baseline = v.getDouble(0), spread = v.getDouble(1), nValid = v.getInt(2), nightsSinceUpdate = 0,
                              status = if (v.getInt(2) >= 14) BaselineStatus.TRUSTED else BaselineStatus.PROVISIONAL)
            }
            RecoveryDrivers.chargeDrivers(i.getDouble("hrv"), i.getDouble("rhr"), if (i.isNull("resp")) null else i.getDouble("resp"),
                b("hrvB")!!, b("rhrB"), b("respB"), if (i.isNull("sleep")) null else i.getDouble("sleep"),
                if (i.isNull("skin")) null else i.getDouble("skin")).map { it.deltaPoints }
        },
        "BreathPacer.schedule" to { i ->
            BreathPacer.schedule(i.getDouble("bpm"), i.getDouble("inhale"), i.getInt("cycles"))
                .map { obj("offset" to it.offsetMs, "phase" to it.phase.name.lowercase(), "loops" to it.loops, "label" to it.label) }
        },
        "ImuFeatureExtractor.extract" to { i ->
            val raw = i.getJSONArray("samples")
            val f = ImuFeatureExtractor.extract((0 until raw.length()).map { k -> raw.getJSONArray(k).let {
                com.noop.protocol.RawImuSample(it.getDouble(0), it.getDouble(1), it.getDouble(2), it.getDouble(3), it.getDouble(4), it.getDouble(5)) } },
                i.getInt("hz"))
            obj("accel" to f.accelEnergyG, "gyro" to f.gyroEnergyDps, "jerk" to f.jerkRms, "cadence" to f.cadenceHz,
                "strength" to f.cadenceStrength, "n" to f.sampleCount)
        },
        "DoseResponseEngine.estimate" to { i ->
            val dose = i.getJSONObject("dose"); val out = i.getJSONObject("outcome")
            DoseResponseEngine.estimate(DosedBehavior.entries.first { it.raw == i.getString("behavior") },
                dose.keys().asSequence().associateWith { dose.getInt(it) }, out.keys().asSequence().associateWith { out.getDouble(it) })
                ?.let { d -> obj("perUnit" to d.perUnit, "user" to d.userSlope, "prior" to d.priorSlope, "weight" to d.weight, "n" to d.nUser,
                                 "priorDominated" to d.priorDominated, "contradicts" to d.contradictsPrior, "confidence" to d.confidence.raw,
                                 "curve" to d.curve.map { it.dose }) }
        },
        "HRVFreqDomain.freqDomain" to { i ->
            HrvFreqDomain.freqDomainRaw(doubles(i.getJSONArray("rr")))
                ?.let { obj("lf" to it.lf, "hf" to it.hf, "lfhf" to it.lfhf, "total" to it.totalPower) }
        },
        "HydrationGoal.dailyGoal" to { i ->
            HydrationGoal.dailyGoalMl(i.getString("sex"), if (i.isNull("effort")) null else i.getDouble("effort"))
        },
        "SleepStageTotals.groups" to { i ->
            val b = i.getJSONArray("blocks")
            val blocks = (0 until b.length()).map { k -> b.getJSONArray(k).let { SleepStageTotals.NightBlock(it.getLong(0), it.getLong(1)) } }
            val off = i.getLong("offset")
            obj("groups" to SleepStageTotals.bridgedNightGroups(blocks, off).map { g ->
                    obj("indices" to g.indices, "gaps" to g.gaps.map { listOf(it.first, it.second) }) },
                "main" to SleepStageTotals.mainNightGroupIndices(blocks, off, if (i.isNull("habitual")) null else i.getLong("habitual")),
                "clamped" to SleepStageTotals.clampStagesToOnset(if (i.isNull("stages")) null else i.getString("stages"), i.getLong("onset"))
                    ?.let(::canonical))
        },
        "WorkoutDetector.activitySeries" to { i ->
            val g = i.getJSONArray("g")
            WorkoutDetector.activitySeries((0 until g.length()).map { k -> g.getJSONArray(k).let {
                com.noop.data.GravitySample(deviceId = "parity", ts = it.getDouble(0).toLong(), x = it.getDouble(1), y = it.getDouble(2), z = it.getDouble(3)) } })
                .map { listOf(it.ts, it.intensity) }
        },
        "IllnessSignalEngine.evaluate" to { i ->
            fun reading(k: String) = if (i.isNull(k)) null else IllnessSignalEngine.SignalReading(i.getDouble(k))
            val c = i.getJSONArray("ctx").let { a -> (0 until a.length()).map { a.getBoolean(it) } }
            val res = IllnessSignalEngine.evaluate(
                IllnessSignalEngine.Inputs(reading("rhr"), reading("skin"), reading("hrv"), reading("resp")),
                IllnessSignalEngine.Context(c[0], c[1], c[2], c[3], c[4], c[5], c[6]))
            // The Kotlin copy has no typed suppression reasons (Swift added them for its own wording); the
            // labels in suppressedBy carry the same facts, so the reasons are left out of the comparison.
            obj("score" to res.score, "level" to res.level.raw, "fired" to res.firedSignals, "suppressedBy" to res.suppressedBy)
        },
        "HRVAnalyzer.hrv_rhr" to { i ->
            when (val kind = i.getString("kind")) {
                "arithmetic" -> {
                    val nn = doubles(i.getJSONArray("nn"))
                    val contig = bools(i.getJSONArray("contiguous"))
                    obj(
                        "rmssd" to HrvAnalyzer.rmssdGapAware(nn, contig),
                        "sdnn" to HrvAnalyzer.sdnnRaw(nn),
                        "pnn50" to HrvAnalyzer.pnn50GapAware(nn, contig),
                        "jitterR1" to HrvArtefacts.lag1DiffAutocorrelation(nn, contig),
                    )
                }
                "features" -> {
                    val qs = doubles(i.getJSONArray("quantileSample"))
                    val rr = doubles(i.getJSONArray("rr"))
                    val idxsArr = i.getJSONArray("indices")
                    val idxs = (0 until idxsArr.length()).map { idxsArr.getInt(it) }
                    val feat = HrvArtefacts.computeFeatures(rr)
                    obj(
                        "q25" to HrvArtefacts.linearQuantile(qs, 0.25),
                        "q75" to HrvArtefacts.linearQuantile(qs, 0.75),
                        "m" to idxs.map { feat.m[it] },
                        "th1" to idxs.map { feat.th1[it] },
                        "th2" to idxs.map { feat.th2[it] },
                    )
                }
                "artefacts" -> {
                    val rr = doubles(i.getJSONArray("rr"))
                    val dropOnly = i.optBoolean("dropOnly", false)
                    val res = if (i.has("overrideClasses") && !i.isNull("overrideClasses")) {
                        val ovArr = i.getJSONArray("overrideClasses")
                        val classes = (0 until ovArr.length()).map { HrvArtefacts.BeatClass.fromRaw(ovArr.getInt(it)) }
                        HrvArtefacts.correct(rr, classes, dropOnly)
                    } else {
                        HrvArtefacts.clean(rr, dropOnly)
                    }
                    obj(
                        "classes" to res.classes.map { it.rawValue },
                        "nn" to res.series.nn,
                        "contiguous" to res.series.contiguous,
                        "isObserved" to res.isObserved,
                        "rmssd" to HrvAnalyzer.rmssdGapAware(res.series.nn, res.series.contiguous),
                        "elapsedSum" to res.series.nn.sum(),
                        "counts" to obj(
                            "nInput" to res.counts.nInput,
                            "nObservedNormal" to res.counts.nObservedNormal,
                            "nReconstructed" to res.counts.nReconstructed,
                            "nEctopic" to res.counts.nEctopic,
                            "nMissed" to res.counts.nMissed,
                            "nExtra" to res.counts.nExtra,
                            "nLongShort" to res.counts.nLongShort,
                            "nRangeRejected" to res.counts.nRangeRejected,
                            "affectedOriginalCount" to res.counts.affectedOriginalCount,
                        ),
                    )
                }
                "nightly" -> {
                    val sessArr = i.getJSONArray("sessions")
                    val sessions = (0 until sessArr.length()).map { k ->
                        val row = sessArr.getJSONArray(k)
                        DetectedSleep(
                            start = row.getLong(0), end = row.getLong(1),
                            efficiency = 0.9, stages = emptyList(), restingHR = null, avgHRV = null,
                            hrOnly = row.getBoolean(2),
                        )
                    }
                    val rrArr = i.getJSONArray("rr")
                    val rr = (0 until rrArr.length()).map { k ->
                        val row = rrArr.getJSONArray(k)
                        com.noop.data.RrInterval(
                            deviceId = "parity",
                            ts = row.getLong(0),
                            rrMs = row.getInt(1),
                            ord = if (row.isNull(2)) null else row.getInt(2),
                            srcChannel = if (row.isNull(3)) null else row.getInt(3),
                            tsSuspect = if (row.length() > 4 && !row.isNull(4)) row.getInt(4) else null,
                        )
                    }
                    val hrSamples = hr(i.getJSONArray("hr"))
                    val auxArr = i.getJSONArray("aux")
                    val aux = (0 until auxArr.length()).map { k ->
                        val row = auxArr.getJSONArray(k)
                        com.noop.data.V18AuxRow(
                            ts = row.getLong(0),
                            hrQualityFlags = if (row.isNull(1)) null else row.getLong(1),
                            opticalBaselineA = if (row.isNull(4)) null else row.getLong(4),
                            opticalBaselineB = if (row.isNull(5)) null else row.getLong(5),
                            opticalAmpA = if (row.isNull(2)) null else row.getLong(2),
                            opticalAmpB = if (row.isNull(3)) null else row.getLong(3),
                        )
                    }
                    val ssArr = i.getJSONArray("sleepState")
                    val sleepState = (0 until ssArr.length()).map { k ->
                        val row = ssArr.getJSONArray(k)
                        NightlyVitals.SleepStateInput(
                            ts = row.getLong(0),
                            state = row.getInt(1),
                            rawByte = if (row.isNull(2)) null else row.getInt(2),
                        )
                    }
                    val woArr = i.getJSONArray("wristOff")
                    val wristOff = (0 until woArr.length()).map { k ->
                        val row = woArr.getJSONArray(k)
                        row.getLong(0) to row.getLong(1)
                    }
                    val mask = NightlyVitals.HardwareQuality.mask(
                        aux = aux, sleepState = sleepState, wristOff = wristOff,
                        start = i.getLong("maskStart"), end = i.getLong("maskEnd"),
                    )
                    val rule = when (i.getString("rule")) {
                        "lt-v1-strict" -> NightlyVitals.Rule.LT_V1_STRICT
                        "lt-v1-ticks" -> NightlyVitals.Rule(id = "lt-v1-ticks", version = 1, rrScale = 1000.0 / 1024.0)
                        "lt-v1-e07" -> NightlyVitals.Rule(id = "lt-v1-e07", version = 1, minCleanBeats = 4, minLegalPairs = 2, minNormalSumMs = 0.0, minValidWindows = 1, requireHalfFullBins = false)
                        "malik-v1" -> NightlyVitals.Rule.MALIK_V1
                        else -> NightlyVitals.Rule.LT_V1
                    }
                    val res = NightlyVitals.evaluate(sessions = sessions, rr = rr, hr = hrSamples, mask = mask, rule = rule, evidence = SleepEvidence(aux))
                    val a = res.audit
                    obj(
                        "hrvMs" to res.hrvMs,
                        "hrvReason" to res.hrvReason.rawValue,
                        "rhrLow5" to res.rhrLow5,
                        "rhrLow30" to res.rhrLow30,
                        "rhrReason" to res.rhrReason.rawValue,
                        "audit" to obj(
                            "ruleId" to a.ruleId,
                            "ruleVersion" to a.ruleVersion,
                            "rrScale" to a.rrScale,
                            "beatsIn" to a.beatsIn,
                            "beatsUsed" to a.beatsUsed,
                            "affectedOriginals" to a.affectedOriginals,
                            "artefactFraction" to a.artefactFraction,
                            "nEctopic" to a.nEctopic,
                            "nMissed" to a.nMissed,
                            "nExtra" to a.nExtra,
                            "nLongShort" to a.nLongShort,
                            "nRangeRejected" to a.nRangeRejected,
                            "nHardwareGated" to a.nHardwareGated,
                            "nHrRrMismatch" to a.nHrRrMismatch,
                            "nFillRejected" to a.nFillRejected,
                            "windowsValid" to a.windowsValid,
                            "windowsTotal" to a.windowsTotal,
                            "gatedSeconds" to a.gatedSeconds,
                            "maskCoverage" to a.maskCoverage,
                            "bit7ClearSeconds" to a.bit7ClearSeconds,
                            "wristOffSeconds" to a.wristOffSeconds,
                            "opticalMarker128Seconds" to a.opticalMarker128Seconds,
                            "opticalInconsistentSeconds" to a.opticalInconsistentSeconds,
                            "notOnWristSeconds" to a.notOnWristSeconds,
                            "jitterR1" to a.jitterR1,
                            "rrHrRatio" to a.rrHrRatio,
                        ),
                    )
                }
                else -> error("Unknown hrv_rhr kind: $kind")
            }
        },
        "StrainScorer.strain" to { i ->
            val winArr = if (i.isNull("window")) null else i.getJSONArray("window")
            val winStart = winArr?.getLong(0)
            val winEnd = winArr?.getLong(1)
            val maxHr = if (i.isNull("maxHr")) null else i.getDouble("maxHr")
            val rhr = i.getDouble("restingHr")
            val counted = i.getBoolean("counted")
            val spansArr = i.getJSONArray("spans")
            val spans = (0 until spansArr.length()).mapNotNull { k ->
                val p = spansArr.getJSONArray(k)
                val s = p.getLong(0); val e = p.getLong(1)
                if (s < e) s until e else null
            }
            val lowIntensity = if (counted) EffortScore.LowIntensity.Counted else EffortScore.LowIntensity.CountedIn(spans)
            val validity = EffortScore.Validity.entries.first { it.raw == i.getString("validity") }
            val scheme = EffortScore.ZoneScheme.entries.first { it.raw == i.getString("zoneScheme") }
            val ev = parseValidityEvidence(if (i.isNull("evidence")) null else i.getJSONObject("evidence"))
            val r = EffortScore.score(
                hr = hr(i.getJSONArray("hr")),
                windowStart = winStart,
                windowEnd = winEnd,
                maxHR = maxHr,
                maxHRSource = if (maxHr != null) "provided" else "default",
                restingHR = rhr,
                restingHRSource = "daily",
                lowIntensity = lowIntensity,
                strengthLoad = i.getDouble("strengthLoad"),
                validity = validity,
                zoneScheme = scheme,
                validityEvidence = ev,
            )
            obj(
                "recipeId" to r.recipeId,
                "value" to r.value,
                "refusal" to r.refusal?.raw,
                "load" to r.load,
                "samplesTotal" to r.samplesTotal,
                "samplesDistinct" to r.samplesDistinct,
                "samplesUsed" to r.samplesUsed,
                "rejectedKnown" to r.rejectedKnown,
                "excludedUnknown" to r.excludedUnknown,
                "ungatedSamples" to r.ungatedSamples,
                "rejected" to r.rejected,
                "uncountedLowIntensity" to r.uncountedLowIntensity,
                "creditedSeconds" to r.creditedSeconds,
                "coveredSeconds" to r.coveredSeconds,
                "windowSeconds" to r.windowSeconds,
                "gapCount" to r.gapCount,
                "uncreditedGapSeconds" to r.uncreditedGapSeconds,
                "coverage" to r.coverage,
                "lowCoverage" to r.lowCoverage,
                "zoneScheme" to r.zoneScheme,
                "zoneSeconds" to r.zoneSeconds,
            )
        },
        "StrainScorer.sustainedPeak" to { i ->
            StrainScorer.sustainedPeakDetail(hr(i.getJSONArray("hr")))?.let {
                obj("bpm" to it.bpm, "span" to it.span, "endTs" to it.endTs)
            }
        },
        "HeartRateRecovery.strict60" to { i ->
            val outcome = HeartRateRecovery.assessStrict60(
                samples = hr(i.getJSONArray("hr")),
                workoutStart = i.getLong("workoutStart"),
                cessationTs = i.getLong("cessationTs"),
                maxHr = i.getDouble("maxHr"),
                isAuthoritativeCessation = i.getBoolean("isAuthoritativeCessation"),
                resumedAtTs = if (i.isNull("resumedAtTs")) null else i.getLong("resumedAtTs"),
                hasContinuousContact = i.getBoolean("hasContinuousContact"),
                validityEvidence = parseValidityEvidence(if (i.isNull("evidence")) null else i.getJSONObject("evidence")),
            )
            if (i.has("refusalReason") && !i.isNull("refusalReason")) {
                assertEquals(i.getString("refusalReason"), (outcome as? HeartRateRecovery.Strict60Refusal)?.raw)
            }
            (outcome as? HeartRateRecovery.Strict60Result)?.let {
                obj("endHr" to it.endHr, "post60MedianHr" to it.post60MedianHr,
                    "hrr60Bpm" to it.hrr60Bpm, "supportCount" to it.supportCount)
            }
        },
        "WorkoutTrim.trim" to { i ->
            val r = WorkoutTrim.trim(
                hr = hr(i.getJSONArray("hr")),
                windowStart = i.getLong("start"),
                windowEnd = i.getLong("end"),
                restingHR = i.getDouble("restingHr"),
            )
            obj("start" to r.start, "end" to r.end, "trimmed" to r.trimmed)
        },
        "ChargeModel.recoveryV1" to { i ->
            fun parseBase(key: String): TermBaseline? {
                if (!i.has(key) || i.isNull(key)) return null
                val b = i.getJSONObject(key)
                return TermBaseline(
                    mean = b.getDouble("mean"),
                    spread = b.getDouble("spread"),
                    nValid = b.getInt("nValid"),
                    nightsSinceUpdate = b.optInt("nightsSinceUpdate", 0),
                    status = BaselineStatusCode.fromWire(b.getString("status")),
                    domain = BaselineDomain.fromWire(b.getString("domain")),
                )
            }
            fun optDbl(key: String): Double? = if (!i.has(key) || i.isNull(key)) null else i.getDouble(key)
            val inputs = ChargeInputs(
                hrvMs = optDbl("hrvMs"),
                rhrBpm = optDbl("rhrBpm"),
                respBpm = optDbl("respBpm"),
                restQuality = optDbl("restQuality"),
                skinTempDevC = optDbl("skinTempDevC"),
                hrvBaseline = parseBase("hrvBaseline"),
                rhrBaseline = parseBase("rhrBaseline"),
                respBaseline = parseBase("respBaseline"),
                respEstimated = i.optBoolean("respEstimated", false),
                respRrCoverageFailed = i.optBoolean("respRrCoverageFailed", false),
            )
            val r = ChargeModel.score(inputs, ChargeModelConstants.V1)
            val sens = ChargeModel.sensitivity(inputs, ChargeModelConstants.V1)
            obj(
                "status" to r.status.wire,
                "scoreRaw" to r.scoreRaw,
                "preCapRaw" to r.preCapRaw,
                "displayInt" to r.displayInt,
                "band" to r.band,
                "compositeZ" to r.compositeZ,
                "totalWeight" to r.totalWeight,
                "discordancePredicate" to r.discordancePredicate,
                "discordanceCapApplied" to r.discordanceCapApplied,
                "fingerprint" to ChargeModelConstants.V1.fingerprint,
                "sensitivity" to ChargeModel.TERM_ORDER.associateWith { tid ->
                    val s = sens[tid]!!
                    obj(
                        "plus1Sigma" to s.plus1Sigma,
                        "minus1Sigma" to s.minus1Sigma,
                        "plusReason" to s.plusReason,
                        "minusReason" to s.minusReason,
                    )
                },
            )
        },
        "ChargeProvenance.build" to { i ->
            if (i.optString("kind") == "decode_raw") {
                val ptsObj = i.getJSONObject("points")
                val map = ptsObj.keys().asSequence().associateWith { ptsObj.getDouble(it) }
                val decoded = ChargeProvenanceKeys.decode(i.getString("day"), map)!!
                obj(
                    "state" to decoded.state,
                    "reason" to decoded.reason,
                    "reasonCode" to decoded.reasonCode,
                    "confidence" to decoded.confidence,
                    "confidenceCode" to decoded.confidenceCode,
                    "lowCausesMask" to decoded.lowCausesMask,
                    "flagsMask" to decoded.flagsMask,
                    "scoreRaw" to decoded.scoreRaw,
                    "displayInt" to decoded.displayInt,
                    "band" to decoded.band,
                    "roundTripEqual" to false,
                )
            } else {
                fun parseBase(key: String): TermBaseline? {
                    if (!i.has(key) || i.isNull(key)) return null
                    val b = i.getJSONObject(key)
                    return TermBaseline(
                        mean = b.getDouble("mean"),
                        spread = b.getDouble("spread"),
                        nValid = b.getInt("nValid"),
                        nightsSinceUpdate = b.optInt("nightsSinceUpdate", 0),
                        status = BaselineStatusCode.fromWire(b.getString("status")),
                        domain = BaselineDomain.fromWire(b.getString("domain")),
                    )
                }
                fun optDbl(key: String): Double? = if (!i.has(key) || i.isNull(key)) null else i.getDouble(key)
                fun optIntVal(key: String): Int? = if (!i.has(key) || i.isNull(key)) null else i.getInt(key)
                fun optStr(key: String): String? = if (!i.has(key) || i.isNull(key)) null else i.getString(key)

                val inputs = ChargeInputs(
                    hrvMs = optDbl("hrvMs"),
                    rhrBpm = optDbl("rhrBpm"),
                    respBpm = optDbl("respBpm"),
                    restQuality = optDbl("restQuality"),
                    skinTempDevC = optDbl("skinTempDevC"),
                    hrvBaseline = parseBase("hrvBaseline"),
                    rhrBaseline = parseBase("rhrBaseline"),
                    respBaseline = parseBase("respBaseline"),
                    respEstimated = i.optBoolean("respEstimated", false),
                    respRrCoverageFailed = i.optBoolean("respRrCoverageFailed", false),
                )
                val ev = ChargeEvidence(
                    hrvWindowsValid = optIntVal("hrvWindowsValid"),
                    stagingCoverage = optDbl("stagingCoverage"),
                    correctedBeatFrac = optDbl("correctedBeatFrac"),
                )
                val built = ChargeProvenanceBuilder.build(
                    ChargeProvenanceBuilder.Context(
                        day = i.getString("day"),
                        anchorDay = optStr("anchorDay"),
                        inputs = inputs,
                        hasSleepSession = i.optBoolean("hasSleepSession", true),
                        sleepSettled = i.optBoolean("sleepSettled", true),
                        offWristVeto = i.optBoolean("offWristVeto", false),
                        hrvRefusedOvercount = i.optBoolean("hrvRefusedOvercount", false),
                        hrvRefusedLowConfidence = i.optBoolean("hrvRefusedLowConfidence", false),
                        hrvOvercountDiagnostic = i.optBoolean("hrvOvercountDiagnostic", false),
                        seededByImport = i.optBoolean("seededByImport", false),
                        feverDetected = i.optBoolean("feverDetected", false),
                        feverUserLogged = i.optBoolean("feverUserLogged", false),
                        feverExcludedFromBaseline = i.optBoolean("feverExcludedFromBaseline", false),
                        hrvEpochDay = optStr("hrvEpochDay"),
                        evidence = ev,
                    ),
                )
                val decoded = ChargeProvenanceKeys.decode(built.provenance.day, built.points)
                val roundTripOk = decoded != null && ChargeProvenanceKeys.encode(decoded) == built.points
                val out = linkedMapOf<String, Any?>(
                    "state" to built.provenance.state,
                    "reason" to built.provenance.reason,
                    "reasonCode" to built.provenance.reasonCode,
                    "confidence" to built.provenance.confidence,
                    "confidenceCode" to built.provenance.confidenceCode,
                    "lowCausesMask" to built.provenance.lowCausesMask,
                    "flagsMask" to built.provenance.flagsMask,
                    "scoreRaw" to built.provenance.scoreRaw,
                    "displayInt" to built.provenance.displayInt,
                    "band" to built.provenance.band,
                    "roundTripEqual" to roundTripOk,
                )
                built.provenance.reasonDetail?.let { det ->
                    out["reasonHave"] = det.have
                    out["reasonNeed"] = det.need
                }
                out
            }
        },
        "ChargeChallengers.lnRmssd7v60" to { i ->
            val arr = i.getJSONArray("priorNights")
            val nights = (0 until arr.length()).map { k ->
                val o = arr.getJSONObject(k)
                ChallengerNightInput(
                    day = o.getString("day"),
                    hrvMs = if (!o.has("hrvMs") || o.isNull("hrvMs")) null else o.getDouble("hrvMs"),
                    isFever = o.optBoolean("isFever", false),
                )
            }
            val r = ChargeChallengers.lnRmssd7v60(i.getString("day"), nights)
            obj(
                "available" to r.available,
                "reason" to r.reason,
                "n7" to r.n7,
                "n60" to r.n60,
                "m7" to r.m7,
                "m60" to r.m60,
                "sd60" to r.sd60,
                "lowerEdge" to r.lowerEdge,
                "upperEdge" to r.upperEdge,
                "z" to r.z,
                "band" to r.band?.wire,
            )
        },
        "ChargeChallengers.madDeadzone" to { i ->
            val arr = i.getJSONArray("priorNights")
            val nights = (0 until arr.length()).map { k ->
                val o = arr.getJSONObject(k)
                ChallengerNightInput(
                    day = o.getString("day"),
                    hrvMs = if (!o.has("hrvMs") || o.isNull("hrvMs")) null else o.getDouble("hrvMs"),
                    rhrBpm = if (!o.has("rhrBpm") || o.isNull("rhrBpm")) null else o.getDouble("rhrBpm"),
                    respBpm = if (!o.has("respBpm") || o.isNull("respBpm")) null else o.getDouble("respBpm"),
                    isFever = o.optBoolean("isFever", false),
                )
            }
            val to = i.getJSONObject("today")
            val today = ChallengerTodayInput(
                hrvMs = if (!to.has("hrvMs") || to.isNull("hrvMs")) null else to.getDouble("hrvMs"),
                rhrBpm = if (!to.has("rhrBpm") || to.isNull("rhrBpm")) null else to.getDouble("rhrBpm"),
                respBpm = if (!to.has("respBpm") || to.isNull("respBpm")) null else to.getDouble("respBpm"),
                restQuality = if (!to.has("restQuality") || to.isNull("restQuality")) null else to.getDouble("restQuality"),
                skinTempDevC = if (!to.has("skinTempDevC") || to.isNull("skinTempDevC")) null else to.getDouble("skinTempDevC"),
            )
            val r = ChargeChallengers.madDeadzone(i.getString("day"), nights, today)
            obj(
                "available" to r.available,
                "reason" to r.reason,
                "nHrv" to r.nHrv,
                "nRhr" to r.nRhr,
                "nResp" to r.nResp,
                "hrvMedian" to r.hrvMedian,
                "hrvMad" to r.hrvMad,
                "hrvSigma" to r.hrvSigma,
                "rawHrvZ" to r.rawHrvZ,
                "dzHrvZ" to r.dzHrvZ,
                "compositeZ" to r.compositeZ,
                "shadowScore" to r.shadowScore,
                "displayInt" to r.displayInt,
                "band" to r.band,
                "discordanceCapApplied" to r.discordanceCapApplied,
            )
        },
        "SleepStreamCoverage.compute" to { i ->
            val hrArr = i.getJSONArray("hr")
            val hrList = (0 until hrArr.length()).map { k ->
                val p = hrArr.getJSONArray(k)
                p.getLong(0) to p.getInt(1)
            }
            val gArr = i.getJSONArray("gravity")
            val gList = (0 until gArr.length()).map { k ->
                val p = gArr.getJSONArray(k)
                Triple(p.getLong(0), doubleArrayOf(p.getDouble(1), p.getDouble(2), p.getDouble(3)), true)
            }
            val rrArr = i.getJSONArray("rr")
            val rrList = (0 until rrArr.length()).map { k ->
                val p = rrArr.getJSONArray(k)
                p.getLong(0) to p.getInt(1)
            }
            val skArr = i.getJSONArray("skinTemp")
            val skList = (0 until skArr.length()).map { k ->
                val p = skArr.getJSONArray(k)
                p.getLong(0) to p.getDouble(1)
            }
            val bArr = i.getJSONArray("bandTs")
            val bList = (0 until bArr.length()).map { bArr.getLong(it) }
            val cov = SleepStreamCoverage.compute(
                start = i.getLong("start"),
                end = i.getLong("end"),
                hr = hrList,
                gravity = gList,
                rr = rrList,
                skinTemp = skList,
                bandTs = bList,
            )
            obj(
                "expectedSeconds" to cov.expectedSeconds,
                "hrSeconds" to cov.hrSeconds,
                "gravitySeconds" to cov.gravitySeconds,
                "rrSeconds" to cov.rrSeconds,
                "skinTempSeconds" to cov.skinTempSeconds,
                "bandSeconds" to cov.bandSeconds,
                "isGravitySparse" to cov.isGravitySparse,
                "hrText" to cov.percentText(cov.hrSeconds),
                "gravityText" to cov.percentText(cov.gravitySeconds),
                "rrText" to cov.percentText(cov.rrSeconds),
                "skinText" to cov.percentText(cov.skinTempSeconds),
            )
        },
        "SleepEpochConfidence.posterior" to { i ->
            val emArr = i.getJSONArray("emissions")
            val emissions = (0 until emArr.length()).map { k ->
                val o = emArr.getJSONObject(k)
                o.keys().asSequence().associateWith { o.getDouble(it) }
            }
            val trObj = i.getJSONObject("transition")
            val transition = trObj.keys().asSequence().associateWith { r ->
                val row = trObj.getJSONObject(r)
                row.keys().asSequence().associateWith { row.getDouble(it) }
            }
            val piObj = i.getJSONObject("logPrior")
            val logPrior = piObj.keys().asSequence().associateWith { piObj.getDouble(it) }
            val labels = strings(i.getJSONArray("labels"))
            val mask = if (!i.has("validMask") || i.isNull("validMask")) null else bools(i.getJSONArray("validMask"))
            val res = SleepEpochConfidence.posterior(emissions, transition, logPrior, labels, mask)
            if (i.getString("id") == "underflow_safe_200") {
                obj("firstConf" to res.first().conf, "midConf" to res[100].conf, "lastConf" to res.last().conf)
            } else {
                obj("epochs" to res.map { obj("conf" to it.conf, "margin" to it.margin, "binaryAsleepProb" to it.binaryAsleepProb) })
            }
        },
        "SleepEpochConfidence.classify" to { i ->
            fun optBools(k: String): List<Boolean>? =
                if (!i.has(k) || i.isNull(k)) null else bools(i.getJSONArray(k))
            fun optInts(k: String): List<Int>? = if (!i.has(k) || i.isNull(k)) null else {
                val a = i.getJSONArray(k)
                (0 until a.length()).map { a.getInt(it) }
            }
            val postArr = i.optJSONArray("posterior")
            val post = postArr?.let { a -> (0 until a.length()).map { if (a.isNull(it)) null else a.getDouble(it) } }
            val r = SleepEpochConfidence.classify(
                posterior = post,
                hrPresent = bools(i.getJSONArray("hrPresent")),
                gravityPresent = bools(i.getJSONArray("gravityPresent")),
                offWrist = bools(i.getJSONArray("offWrist")),
                onWristBad = optBools("onWristBad"),
                hrFlagBad = optBools("hrFlagBad"),
                rrCountBad = optBools("rrCountBad"),
                rrBeatTimeMs = optInts("rrBeatTimeMs"),
                epochDurationS = optInts("epochDurationS"),
                explicitUnscored = optBools("explicitUnscored"),
            )
            val id = i.getString("id")
            when (id) {
                "s03_r18_five_excluded_one_clean" -> obj(
                    "scored" to r.scored,
                    "unsure" to r.unsure,
                    "unscored" to r.unscored,
                    "excludedUnion" to r.excludedUnion,
                    "excludedOffWrist" to r.excludedOffWrist,
                    "excludedOnWrist" to r.excludedOnWrist,
                    "excludedHrFlag" to r.excludedHrFlag,
                    "excludedRrCount" to r.excludedRrCount,
                    "excludedRrOvercount" to r.excludedRrOvercount,
                    "kinds" to r.kinds.map { it.code },
                )
                "s03_beat_time_33000_vs_33001" -> obj(
                    "scored" to r.scored,
                    "unsure" to r.unsure,
                    "unscored" to r.unscored,
                    "excludedUnion" to r.excludedUnion,
                    "kinds" to r.kinds.map { it.code },
                )
                "s05_boundary_0_60_and_all_unscored", "s05_all_unscored_nil_fraction" -> obj(
                    "scored" to r.scored,
                    "unsure" to r.unsure,
                    "unscored" to r.unscored,
                    "excludedUnion" to r.excludedUnion,
                    "unsureFraction" to r.unsureFraction,
                    "kinds" to r.kinds.map { it.code },
                )
                else -> obj(
                    "scored" to r.scored,
                    "unsure" to r.unsure,
                    "unscored" to r.unscored,
                    "excludedUnion" to r.excludedUnion,
                    "unsureFraction" to r.unsureFraction,
                )
            }
        },
        "SleepEpochSidecar.codec" to { i ->
            val kindsArr = i.getJSONArray("kinds")
            val kinds = (0 until kindsArr.length()).map { SleepEpochKind.fromCode(kindsArr.getInt(it)) }
            val confArr = i.getJSONArray("conf")
            val conf = (0 until confArr.length()).map { if (confArr.isNull(it)) null else confArr.getDouble(it) }
            val ep = SleepEpochConfidence(kinds, conf)
            val stages = i.getString("stagesJSON")
            val enc = SleepEpochSidecar.encode(
                start = i.getLong("start"),
                end = i.getLong("end"),
                method = i.getInt("method"),
                engine = i.getInt("engine"),
                stagesJson = stages,
                epochs = ep,
            )
            val decOk = SleepEpochSidecar.decode(enc, stages) != null
            val wrongSig = SleepEpochSidecar.decode(enc, "$stages ") != null
            val badSum = SleepEpochSidecar.decode(enc.replace("\"n\":4", "\"n\":5"), stages) != null
            obj(
                "encoded" to enc,
                "decodedValid" to decOk,
                "wrongSigValid" to wrongSig,
                "badSumValid" to badSum,
                "sigHex" to SleepProvenanceMath.hex64(SleepEpochSidecar.signature(stages)),
            )
        },
        "SleepProvenance.build" to { i ->
            val kindsArr = i.getJSONArray("kinds")
            val kinds = (0 until kindsArr.length()).map { SleepEpochKind.fromCode(kindsArr.getInt(it)) }
            val confArr = i.getJSONArray("conf")
            val conf = (0 until confArr.length()).map { if (confArr.isNull(it)) null else confArr.getDouble(it) }
            val ep = SleepEpochConfidence(
                kinds = kinds,
                confidence = conf,
                excludedOffWrist = kinds.count { it == SleepEpochKind.EXCLUDED_OFF_WRIST },
            )
            val cov = if (i.has("covExp")) {
                SleepStreamCoverage(
                    expectedSeconds = i.getInt("covExp"),
                    hrSeconds = i.getInt("covHr"),
                    gravitySeconds = i.getInt("covGrav"),
                    rrSeconds = i.getInt("covRr"),
                    skinTempSeconds = i.getInt("covSkin"),
                    bandSeconds = i.getInt("covBand"),
                )
            } else null
            val reg = if (i.has("sri")) {
                SleepRegularity(
                    sri = i.getDouble("sri"),
                    matchedPairs = i.getInt("sriPairs"),
                    dayPairs = i.getInt("sriDays"),
                    midsleepMin = i.getInt("midMin"),
                    midsleepMeanMin = i.getInt("midMean"),
                    midsleepSdMin = i.getDouble("midSd"),
                )
            } else null
            val ch = if (i.has("chMethod")) {
                SleepAbComparison.Arm(
                    method = i.getString("chMethod"),
                    tstMin = i.getDouble("chTst"),
                    deepMin = i.getDouble("chDeep"),
                    remMin = i.getDouble("chRem"),
                    lightMin = i.getDouble("chLight"),
                    wakeMin = i.getDouble("chWake"),
                )
            } else null
            val built = SleepProvenanceBuilder.build(
                SleepProvenanceBuilder.Context(
                    day = i.getString("day"),
                    originCode = i.getInt("originCode"),
                    method = if (!i.has("method") || i.isNull("method")) null else i.getString("method"),
                    engine = i.getInt("engine"),
                    sessions = listOf(
                        SleepProvenanceBuilder.SessionInput(
                            detectedStartTs = i.getLong("start"),
                            effectiveStartTs = i.getLong("start"),
                            endTs = i.getLong("end"),
                            stagesJson = i.getString("stagesJSON"),
                            epochs = ep,
                        ),
                    ),
                    coverage = cov,
                    clock = SleepClockSource.fromCode(i.getInt("clock")),
                    clockOffsetS = i.getInt("clockOffsetS"),
                    bandVeto = SleepBandVeto.fromCode(i.getInt("bandVeto")),
                    confidenceBasis = i.optInt("confidenceBasis", 1),
                    detectorStartTs = if (i.has("detectorStartTs")) i.getLong("detectorStartTs") else null,
                    detectorEndTs = if (i.has("detectorEndTs")) i.getLong("detectorEndTs") else null,
                    regularity = reg,
                    challenger = ch,
                ),
            )
            val decoded = SleepProvenanceKeys.decode(built.provenance.day, built.points)
            val rtOk = decoded != null &&
                decoded.second == built.signature &&
                SleepProvenanceKeys.encode(decoded.first, decoded.second) == built.points
            obj(
                "state" to built.provenance.state.wire,
                "isGravitySparse" to built.provenance.isGravitySparse,
                "flagsMask" to built.provenance.flagsMask,
                "epochsScored" to built.provenance.epochsScored,
                "epochsUnsure" to built.provenance.epochsUnsure,
                "epochsUnscored" to built.provenance.epochsUnscored,
                "excludedOffWrist" to built.provenance.excludedOffWrist,
                "unsurePercent" to built.provenance.unsurePercent,
                "roundTripEqual" to rtOk,
                "sigHex" to SleepProvenanceMath.hex64(built.signature),
            )
        },
        "SleepClock.assign" to { i ->
            val zObj = i.getJSONObject("zone")
            val trArr = zObj.getJSONArray("transitions")
            val trs = (0 until trArr.length()).map { k ->
                val t = trArr.getJSONObject(k)
                SleepClock.Transition(t.getLong("utcEpoch"), t.getInt("offsetSec"))
            }
            val zone = SleepClock.ZoneRule(zObj.getInt("defaultOffsetSec"), trs)
            val aArr = i.getJSONArray("anchors")
            val anchors = (0 until aArr.length()).map { k ->
                val p = aArr.getJSONArray(k)
                SleepClock.Anchor(p.getLong(0), p.getLong(1))
            }
            val r = SleepClock.assign(
                rawStart = i.getLong("rawStart"),
                rawEnd = i.getLong("rawEnd"),
                anchors = anchors,
                zone = zone,
                alreadyCorrected = i.getBoolean("alreadyCorrected"),
            )
            obj(
                "startTs" to r.startTs,
                "endTs" to r.endTs,
                "durationS" to r.durationS,
                "fullEpochs30" to r.fullEpochs30,
                "appliedOffsetS" to r.appliedOffsetS,
                "clockSource" to r.clockSource.wire,
                "wakeDay" to r.wakeDay,
                "badClock" to r.badClock,
            )
        },
        "SleepRegularity.sri" to { i ->
            val epArr = i.getJSONArray("epochs")
            val eps = (0 until epArr.length()).map { k ->
                val p = epArr.getJSONArray(k)
                SleepRegularity.SriEpoch(p.getLong(0), p.getBoolean(1))
            }
            val r = SleepRegularity.sri(eps)
            obj("sri" to r.sri, "matchedPairs" to r.matchedPairs, "agreedPairs" to r.agreedPairs)
        },
        "SleepRegularity.midsleep" to { i ->
            val zObj = i.getJSONObject("zone")
            val trArr = zObj.getJSONArray("transitions")
            val trs = (0 until trArr.length()).map { k ->
                val t = trArr.getJSONObject(k)
                SleepClock.Transition(t.getLong("utcEpoch"), t.getInt("offsetSec"))
            }
            val zone = SleepClock.ZoneRule(zObj.getInt("defaultOffsetSec"), trs)
            val nArr = i.getJSONArray("nights")
            val nights = (0 until nArr.length()).map { k ->
                val o = nArr.getJSONObject(k)
                SleepRegularity.NightSpan(o.getString("day"), o.getLong("start"), o.getLong("end"))
            }
            val r = SleepRegularity.midsleep(nights) { ts -> zone.offsetSec(ts) }
            obj(
                "meanSec" to r.meanSec,
                "meanMin" to r.meanMin,
                "nightsUsed" to r.nightsUsed,
                "resultantLength" to r.resultantLength,
            )
        },
        "SleepAbComparison.diff" to { i ->
            fun parseSegs(a: JSONArray) = (0 until a.length()).map { k ->
                val s = a.getJSONObject(k)
                StageSegment(s.getLong("start"), s.getLong("end"), s.getString("stage"))
            }
            val refArm = SleepAbComparison.arm("stored", parseSegs(i.getJSONArray("reference")))
            val armsArr = i.getJSONArray("arms")
            val arms = (0 until armsArr.length()).map { k ->
                val a = armsArr.getJSONObject(k)
                SleepAbComparison.arm(a.getString("method"), parseSegs(a.getJSONArray("stages")))
            }
            val deltas = SleepAbComparison.diff(refArm, arms)
            obj(
                "deltas" to deltas.map { d ->
                    obj(
                        "method" to d.method,
                        "tstMin" to d.tstMin,
                        "deepMin" to d.deepMin,
                        "remMin" to d.remMin,
                        "lightMin" to d.lightMin,
                        "wakeMin" to d.wakeMin,
                        "unscoredMin" to d.unscoredMin,
                        "onsetMin" to d.onsetMin,
                        "finalWakeMin" to d.finalWakeMin,
                    )
                },
            )
        },
        "SleepNapStaging.twoClass" to { i ->
            if (i.has("candStart")) {
                val accArr = i.getJSONArray("accepted")
                val accepted = (0 until accArr.length()).map { k ->
                    val p = accArr.getJSONArray(k)
                    p.getLong(0) to p.getLong(1)
                }
                val dismissed = strings(i.getJSONArray("dismissed")).toSet()
                val resolved = SleepNapCandidate.resolve(
                    start = i.getLong("candStart"),
                    end = i.getLong("candEnd"),
                    meanHr = 65,
                    order = 0.8,
                    acceptedWindows = accepted,
                    dismissedIds = dismissed,
                )
                obj("id" to resolved.id, "state" to resolved.state.wire)
            } else {
                val start = i.getLong("start")
                val dur = i.getLong("durationS")
                val hasRaw = i.getBoolean("hasRaw")
                val grav = if (hasRaw) (0L until dur).map { com.noop.data.GravitySample("p", start + it, 0.0, 0.0, 1.0) } else emptyList()
                val hrList = if (hasRaw) {
                    val wRange = i.getJSONArray("wakeOffsetRange")
                    val wLo = wRange.getLong(0)
                    val wHi = wRange.getLong(1)
                    val aBpm = i.getInt("asleepBpm")
                    val wBpm = i.getInt("wakeBpm")
                    (0L until dur).map { off ->
                        HrSample("p", start + off, if (off in wLo until wHi) wBpm else aBpm)
                    }
                } else emptyList()
                val anchor = if (!i.has("anchorBpm") || i.isNull("anchorBpm")) null else i.getDouble("anchorBpm")
                val r = SleepNapStaging.twoClass(start, start + dur, grav, hrList, anchor, allowNoRawFallback = true)
                obj(
                    "asleepSeconds" to r.asleepSeconds,
                    "wakeSeconds" to r.wakeSeconds,
                    "unscoredSeconds" to r.unscoredSeconds,
                    "qualifiedSuggestion" to r.qualifiedSuggestion,
                    "binaryOnly" to r.segments.all { it.stage == "asleep" || it.stage == "wake" },
                    "segmentStages" to r.segments.map { it.stage },
                )
            }
        },
    )

    private fun parseValidityEvidence(o: JSONObject?): Map<Long, EffortScore.HrValidityEvidence>? {
        if (o == null || o.length() == 0) return null
        val out = HashMap<Long, EffortScore.HrValidityEvidence>(o.length())
        for (k in o.keys()) {
            val ts = k.toLongOrNull() ?: continue
            val arr = o.getJSONArray(k)
            if (arr.length() < 5) continue
            fun optInt(idx: Int): Int? = if (arr.isNull(idx)) null else arr.getInt(idx)
            out[ts] = EffortScore.HrValidityEvidence(
                hrQualityFlags = optInt(0),
                opticalBaselineA = optInt(1),
                opticalBaselineB = optInt(2),
                sleepStateRawByte = optInt(3),
                corruptOrAmbiguous = arr.getBoolean(4),
            )
        }
        return out
    }

    /** A JSON text as plain values, so key order and number spelling cannot differ between encoders. */
    private fun canonical(text: String): Any? = plain(if (text.trimStart().startsWith("[")) JSONArray(text) else JSONObject(text))

    private fun plain(v: Any?): Any? = when (v) {
        is JSONArray -> (0 until v.length()).map { plain(v.opt(it)) }
        is JSONObject -> v.keys().asSequence().associateWith { plain(v.opt(it)) }
        JSONObject.NULL -> null
        else -> v
    }

    private fun oracleDir(): File {
        val url = javaClass.classLoader!!.getResource("core_parity") ?: error("core_parity oracles not on the test classpath")
        return File(url.toURI())
    }

    private val effortOracles = setOf("StrainScorer.strain", "StrainScorer.sustainedPeak",
        "HeartRateRecovery.strict60", "WorkoutTrim.trim")

    private val chargeOracles = setOf(
        "ChargeModel.recoveryV1",
        "ChargeProvenance.build",
        "ChargeChallengers.lnRmssd7v60",
        "ChargeChallengers.madDeadzone",
    )

    private val sleepOracles = setOf(
        "SleepStreamCoverage.compute",
        "SleepEpochConfidence.posterior",
        "SleepEpochConfidence.classify",
        "SleepEpochSidecar.codec",
        "SleepProvenance.build",
        "SleepClock.assign",
        "SleepRegularity.sri",
        "SleepRegularity.midsleep",
        "SleepAbComparison.diff",
        "SleepNapStaging.twoClass",
    )

    @Test
    fun effortOraclesCannotDisappear() {
        for (name in effortOracles) {
            val oracle = JSONObject(oracleDir().resolve("$name.json").readText())
            val cases = oracle.getJSONArray("cases")
            val ids = (0 until cases.length()).map { cases.getJSONObject(it).getJSONObject("input").getString("id") }
            assertTrue("$name needs nonempty, distinct case IDs", ids.isNotEmpty() && ids.toSet().size == ids.size)
        }
    }

    @Test
    fun chargeOraclesCannotDisappear() {
        for (name in chargeOracles) {
            val oracle = JSONObject(oracleDir().resolve("$name.json").readText())
            val cases = oracle.getJSONArray("cases")
            val ids = (0 until cases.length()).map { cases.getJSONObject(it).getJSONObject("input").getString("id") }
            assertTrue("$name needs nonempty, distinct case IDs", ids.isNotEmpty() && ids.toSet().size == ids.size)
        }
        assertEquals(
            "4b093721ad662ce3400f56c770b53d891d1fd093dfeb791a176c5829c14423b3",
            ChargeModelConstants.V1.fingerprint,
        )
    }

    @Test
    fun sleepOraclesCannotDisappear() {
        for (name in sleepOracles) {
            val oracle = JSONObject(oracleDir().resolve("$name.json").readText())
            val cases = oracle.getJSONArray("cases")
            val ids = (0 until cases.length()).map { cases.getJSONObject(it).getJSONObject("input").getString("id") }
            assertTrue("$name needs nonempty, distinct case IDs", ids.isNotEmpty() && ids.toSet().size == ids.size)
        }
        assertEquals(44, SleepProvenanceKeys.ALL.size)
        assertEquals(5300, SleepProvenanceConstants.ACTIVE_ENGINE)
    }

    @Test
    fun stagedWindowDoesNotBridgeSensorHole() {
        val start = 1_700_000_010L
        val grav = (0 until 1560).mapNotNull { i ->
            if (i < 30 || i >= 1530) com.noop.data.GravitySample("parity", start + i, 0.0, 0.0, 1.0) else null
        }
        val stages = SleepStagerV2.stageSession(start, start + 1560L, grav, emptyList(), emptyList(), emptyList())
        assertEquals(listOf(StageSegment(start + 30L, start + 1530L, "unscored")), stages.filter { it.stage == "unscored" })
    }

    @Test
    fun theKotlinCopiesGiveTheSwiftAnswers() {
        val files = oracleDir().listFiles { f -> f.name.endsWith(".json") }!!.sortedBy { it.name }
        assertTrue("no oracles found", files.isNotEmpty())
        assertTrue("W5.2 oracle missing", files.any { it.name == "HRVAnalyzer.hrv_rhr.json" })
        val failures = mutableListOf<String>()
        for (file in files) {
            val oracle = JSONObject(file.readText())
            val name = oracle.getString("function")
            val w55 = name in effortOracles
            val run = runners[name] ?: run { failures += "$name: no Kotlin runner"; null } ?: continue
            val cases = oracle.getJSONArray("cases")
            val w52 = name == "HRVAnalyzer.hrv_rhr"
            val ids = mutableSetOf<String>()
            check(!w52 || cases.length() > 0) { "Empty W5.2 oracle" }
            for (k in 0 until cases.length()) {
                val c = cases.getJSONObject(k)
                val input = c.getJSONObject("input")
                val id = if (w52) input.getString("id") else input.optString("id", "$k")
                check(!w52 || ids.add(id)) { "Duplicate W5.2 case ID: $id" }
                val result = runCatching { run(input) }
                val thrown = result.exceptionOrNull()
                if (thrown != null) {
                    failures += "$name case $id threw ${thrown.javaClass.simpleName}: ${thrown.message}"
                    continue
                }
                val diff = differ(if (w52) c.get("output") else c.opt("output"), result.getOrNull(), "", w52 = w52, w55 = w55)
                if (diff != null) failures += "$name case $id: $diff"
            }
        }
        if (failures.isNotEmpty()) fail("${failures.size} differences:\n" + failures.take(40).joinToString("\n"))
    }

    @Test
    fun effortWrapperRetainsSpanAndInvalidReserveSemantics() {
        val samples = (0L until 600L).map { HrSample("synthetic", it, 108) }
        val spans = EffortScore.LowIntensity.CountedIn(listOf(120L until 300L))
        assertEquals(4.27, StrainScorer.strain(samples, 180.0, 60.0, lowIntensity = spans)!!, 0.0)
        assertEquals(4.27, StrainScorer.strain(samples, 180.0, 60.0, diag = {}, lowIntensity = spans)!!, 0.0)
        assertEquals(null, StrainScorer.strain(samples, Double.NaN, 60.0, strengthLoad = 10.0))
        assertEquals(null, StrainScorer.strain(samples, 180.0, Double.POSITIVE_INFINITY, strengthLoad = 10.0))
    }

    @Test
    fun recoveryRejectsPostStopSamplesFromAnotherSensor() {
        val samples = (150L..365L).map { ts ->
            HrSample(if (ts >= 300L) "second-sensor" else "first-sensor", ts, if (ts >= 300L) 120 else 160)
        }
        val outcome = HeartRateRecovery.assessStrict60(samples, 150L, 300L, 180.0,
            isAuthoritativeCessation = true, hasContinuousContact = true)
        assertEquals(HeartRateRecovery.Strict60Refusal.DISCONTINUOUS_TRACE, outcome)
    }

    /** The first place [expected] (JSON) and [actual] (Kotlin values) disagree, numbers to a relative 1e-9; null if none. */
    private fun differ(expected: Any?, actual: Any?, path: String, w52: Boolean = false, w55: Boolean = false): String? {
        val e = if (expected == JSONObject.NULL) null else expected
        val a = if (actual is Enum<*>) actual.name else actual
        if (e == null || a == null) return if (e == null && a == null) null else "$path: expected $e, got $a"
        if (e is Number || a is Number) {
            if (e is Int && a is Int) return if (e == a) null else "$path: expected $e, got $a"
            if (e is Int && a is Long) return if (e.toLong() == a) null else "$path: expected $e, got $a"
            if (e is Long && a is Long) return if (e == a) null else "$path: expected $e, got $a"
            if (e is Long && a is Int) return if (e == a.toLong()) null else "$path: expected $e, got $a"
            val x = (e as? Number)?.toDouble() ?: return "$path: expected $e, got $a"
            val y = (a as? Number)?.toDouble() ?: return "$path: expected $e, got $a"
            val equal = when {
                w52 && (a is Int || a is Long) -> x == y
                w52 -> kotlin.math.abs(x - y) <= 1e-6
                w55 -> when (path) {
                    ".load", ".coverage" -> kotlin.math.abs(x - y) <= 1e-6
                    ".value" -> kotlin.math.round(x * 100) == kotlin.math.round(y * 100) && kotlin.math.abs(x - y) <= 1e-9
                    else -> x == y
                }
                else -> kotlin.math.abs(x - y) <= 1e-9 * maxOf(1.0, kotlin.math.abs(x))
            }
            return if (equal) null else "$path: expected $x, got $y"
        }
        if (e is JSONArray) {
            val list = (a as? List<*>) ?: return "$path: expected a list, got $a"
            if (list.size != e.length()) return "$path: expected ${e.length()} items, got ${list.size}"
            for (idx in list.indices) differ(e.opt(idx), list[idx], "$path[$idx]", w52 = w52, w55 = w55)?.let { return it }
            return null
        }
        if (e is JSONObject) {
            val map = (a as? Map<*, *>) ?: return "$path: expected an object, got $a"
            val expectedKeys = e.keys().asSequence().toSet()
            val actualKeys = map.keys.mapNotNull { it as? String }.toSet()
            if (expectedKeys != actualKeys) {
                return "$path: keys differ expected=${expectedKeys.sorted()} actual=${actualKeys.sorted()}"
            }
            for (key in expectedKeys) differ(e.opt(key), map[key], "$path.$key", w52 = w52, w55 = w55)?.let { return it }
            return null
        }
        return if (e == a) null else "$path: expected $e, got $a"
    }

    @Test
    fun theDifferenceCheckSeesADifference() {
        assertEquals(null, differ(JSONArray("[1, 2.5]"), listOf(1, 2.5), ""))
        assertTrue(differ(JSONArray("[1, 2.5]"), listOf(1, 2.6), "") != null)
    }
}
