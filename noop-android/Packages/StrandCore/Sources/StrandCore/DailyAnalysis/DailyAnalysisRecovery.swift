import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    /// The stored traits of a night's Rest score (AI-34): `sleep_need_min` in minutes and
    /// `sleep_consistency` in percent, the units the WHOOP import already stores them in, under the computed
    /// id so they never shadow an imported night's own figures. A regularity still learning writes nothing.
    nonisolated static func restTraitPoints(day: String, inputs: AnalyticsEngine.Rest.Inputs) -> [MetricPoint] {
        var points = [MetricPoint(day: day, key: "sleep_need_min", value: inputs.needHours * 60.0)]
        if let consistency = inputs.consistency {
            points.append(MetricPoint(day: day, key: "sleep_consistency", value: consistency * 100.0))
        }
        return points
    }

    /// Pass 1 has no seeded skin baseline. Attach the deviation before scoring so the score,
    /// explanation, trace and persisted row all consume the same temperature. Internal for regression tests.
    public static func recomputeRecoveryDaily(_ daily: DailyMetric, nightlySkinTempC: Double?,
                                       baselines: AnalyticsEngine.ProfileBaselines,
                                       restInputs: AnalyticsEngine.Rest.Inputs) -> DailyMetric {
        let skinDev = recomputeSkinTempDev(nightlySkinTempC, baselines.skinTemp)
        let input = daily.with(recovery: daily.recovery, skinTempDevC: skinDev, skinTempC: nightlySkinTempC)
        return input.with(recovery: recomputeRecovery(input, baselines, restInputs: restInputs), skinTempDevC: skinDev,
                          skinTempC: nightlySkinTempC)
    }

    /// Re-score ONLY the recovery composite for a day against a (re-seeded) baseline. Every other field
    /// in `daily` is baseline-independent and already final from pass 1. Returns nil until the HRV
    /// baseline is usable (RecoveryScorer gates on `hrvBaseline.usable`, i.e. ≥ minNightsSeed valid
    /// nights) , so the honest null-until-4-nights cold-start is free. Mirrors AnalyticsEngine's own
    /// recovery call + Android DailyAnalysis.recomputeRecovery. (#78)
    private static func recomputeRecovery(_ daily: DailyMetric, _ baselines: AnalyticsEngine.ProfileBaselines,
                                          restInputs: AnalyticsEngine.Rest.Inputs) -> Double? {
        guard let hrvVal = daily.avgHrv, let rhrVal = daily.restingHr, let hrvBase = baselines.hrv else { return nil }
        // Charge enrichment: feed the Rest COMPOSITE (÷100) as the sleep-quality term instead of raw
        // efficiency, and fold in the night's skin-temp deviation. Both come from the persisted daily
        // fields (the raw streams are gone in pass 2). (Charge/Effort/Rest scoring redesign.) The composite
        // uses the night's own traits (AI-34), the same ones its stored Rest score was computed with.
        let restQuality = AnalyticsEngine.Rest.composite(daily: daily, inputs: restInputs).map { $0 / 100.0 }
            ?? daily.efficiency
        return RecoveryScorer.recovery(hrv: hrvVal, rhr: Double(rhrVal), resp: daily.respRateBpm,
                                       hrvBaseline: hrvBase, rhrBaseline: baselines.restingHR,
                                       respBaseline: baselines.resp, sleepPerf: restQuality,
                                       skinTempDev: daily.skinTempDevC)
    }

    /// The ordered "what shaped it" Charge driver list for one day (SHARED CONTRACT). Pure: it feeds the
    /// SAME inputs `recomputeRecovery` reads (the SAME `restQuality` derivation) into
    /// `RecoveryScorer.chargeDrivers`, whose per-term deltas come from `RecoveryScorer.recovery` verbatim, so
    /// the rows can never diverge from the Charge number written for the day. Empty when a hard input
    /// (HRV / RHR / HRV-baseline) is missing or the baseline isn't usable yet, mirroring `recomputeRecovery`'s
    /// own early-nil so a cold-start night shows the calibrating state rather than fabricated rows.
    func recomputeChargeDrivers(_ daily: DailyMetric,
                                        _ baselines: AnalyticsEngine.ProfileBaselines,
                                        restInputs: AnalyticsEngine.Rest.Inputs) -> [ChargeDriver] {
        guard let hrvVal = daily.avgHrv, let rhrVal = daily.restingHr, let hrvBase = baselines.hrv else {
            return []
        }
        let restQuality = AnalyticsEngine.Rest.composite(daily: daily, inputs: restInputs).map { $0 / 100.0 }
            ?? daily.efficiency
        return RecoveryScorer.chargeDrivers(hrv: hrvVal, rhr: Double(rhrVal), resp: daily.respRateBpm,
                                            hrvBaseline: hrvBase, rhrBaseline: baselines.restingHR,
                                            respBaseline: baselines.resp, sleepPerf: restQuality,
                                            skinTempDev: daily.skinTempDevC)
    }

    /// The Charge term-breakdown trace lines for one day (Recovery test mode, Group G). Pure: it feeds the
    /// SAME inputs `recomputeRecovery` does (the SAME `restQuality` derivation) into RecoveryScorer's
    /// side-effect-free `recoveryTrace`, whose returned score IS `RecoveryScorer.recovery` verbatim, so the
    /// trace can never diverge from the Charge number written for the day. Empty when a hard input
    /// (HRV / RHR / HRV-baseline) is missing, mirroring `recomputeRecovery`'s own early-nil. Only CALLED
    /// when `TestCentre.active(.recovery)` is true, so it costs nothing when the mode is off.
    func recoveryTraceLines(_ daily: DailyMetric, _ baselines: AnalyticsEngine.ProfileBaselines,
                                    restInputs: AnalyticsEngine.Rest.Inputs) -> [String] {
        guard let hrvVal = daily.avgHrv, let rhrVal = daily.restingHr, let hrvBase = baselines.hrv else {
            return ["charge day=\(daily.day) nilScore reason=missingInput "
                + "(hrv/rhr/hrvBaseline required)"]
        }
        let restQuality = AnalyticsEngine.Rest.composite(daily: daily, inputs: restInputs).map { $0 / 100.0 }
            ?? daily.efficiency
        let (_, trace) = RecoveryScorer.recoveryTrace(
            hrv: hrvVal, rhr: Double(rhrVal), resp: daily.respRateBpm,
            hrvBaseline: hrvBase, rhrBaseline: baselines.restingHR,
            respBaseline: baselines.resp, sleepPerf: restQuality,
            skinTempDev: daily.skinTempDevC)
        // Prefix each line with the day key so a multi-night export stays parseable, matching the sleep
        // trace's per-day shape. Strip ONLY the leading "charge " token the trace builder writes (every
        // line starts with it), then re-emit as "charge day=<day> ...".
        return trace.map { line in
            let body = line.hasPrefix("charge ") ? String(line.dropFirst("charge ".count)) : line
            return "charge day=\(daily.day) " + body
        }
    }

    /// One day's Recovery from another device's daily figures.
    public struct ImportScoredDay: Equatable {
        public let day: String
        public let recovery: Double?
        public let confidence: ScoreConfidence
    }

    /// The Recovery of the days that only an import measured, `rows` being all days of one source. Each is compared with the days
    /// before it in the same source (`ImportRecovery`), so it never sees its own value, and it stays nil and `.calibrating` until
    /// there are enough of them. The days in `scoredDays` have an owner already and are left out.
    ///
    /// Every row's `avgHrv` is an RMSSD: a watch's SDNN is not in it (`AppleHealthDay`).
    public nonisolated static func importRecoveries(rows: [DailyMetric], scoredDays: Set<String> = []) -> [ImportScoredDay] {
        let rows = rows.sorted { $0.day < $1.day }
        return rows.enumerated().filter { !scoredDays.contains($0.element.day) }.map { index, row in
            let before = rows[..<index]
            let result = ImportRecovery.compute(todayHRV: row.avgHrv, todayRHR: row.restingHr,
                                                hrvHistory: before.compactMap { $0.avgHrv },
                                                rhrHistory: before.compactMap { $0.restingHr.map(Double.init) })
            return ImportScoredDay(day: row.day, recovery: result.recovery, confidence: result.confidence)
        }
    }

    /// Re-derive the skin-temperature deviation (°C) for a night against the freshly-seeded personal
    /// baseline, mirroring the avgHrv→recovery re-score. Nil when the night had no wear-gated mean or
    /// the skin-temp baseline isn't usable yet (< minNightsSeed) , honest cold-start. Rounded to 2 dp
    /// to match the imported/demo precision. APPROXIMATE.
    private static func recomputeSkinTempDev(_ nightly: Double?, _ base: BaselineState?) -> Double? {
        guard let v = nightly, let b = base, b.usable else { return nil }
        return Baselines.roundedDelta2dp(v, state: b)
    }
}

extension DailyMetric {
    /// Rebuild the immutable DailyMetric with a substituted recovery + skin-temp deviation
    /// (the struct has no `copy()`). (#78)
    public func with(recovery r: Double?, skinTempDevC sd: Double?, skinTempC sa: Double?) -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: totalSleepMin, efficiency: efficiency, deepMin: deepMin,
                    remMin: remMin, lightMin: lightMin, disturbances: disturbances, restingHr: restingHr,
                    avgHrv: avgHrv, recovery: r, strain: strain, exerciseCount: exerciseCount,
                    spo2Pct: spo2Pct, skinTempDevC: sd, respRateBpm: respRateBpm,
                    steps: steps, activeKcalEst: activeKcalEst,
                    spo2Red: spo2Red, spo2Ir: spo2Ir, avgSdnn: avgSdnn,
                    energyCoverageSeconds: energyCoverageSeconds, skinTempC: sa,
                    sleepHrOnly: sleepHrOnly)
    }

    /// Rebuild with substituted sleep-derived fields (a user-corrected wake window), leaving every
    /// non-sleep field untouched. Used by `sleepEditedDaily` so Rest/recovery score the edited sleep. (#318)
    public func with(totalSleepMin tsm: Double?, efficiency eff: Double?,
              deepMin dm: Double?, remMin rm: Double?, lightMin lm: Double?) -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: tsm, efficiency: eff, deepMin: dm, remMin: rm, lightMin: lm,
                    disturbances: disturbances, restingHr: restingHr, avgHrv: avgHrv, recovery: recovery,
                    strain: strain, exerciseCount: exerciseCount, spo2Pct: spo2Pct,
                    skinTempDevC: skinTempDevC, respRateBpm: respRateBpm, steps: steps,
                    activeKcalEst: activeKcalEst, spo2Red: spo2Red, spo2Ir: spo2Ir, avgSdnn: avgSdnn,
                    energyCoverageSeconds: energyCoverageSeconds, skinTempC: skinTempC,
                    sleepHrOnly: sleepHrOnly)
    }
}

/// Raised by a data delete while a pass runs; read by the pass's day loop, which runs off the main actor,
