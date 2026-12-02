import CoreFoundation
import Foundation
import CoreFoundation
import XCTest
import WhoopProtocol
import WhoopStore
@testable import StrandAnalytics

/// Fork (DX23876), Android without Room (`docs/fork/android/CORE-ONLY-PLAN.md`): synthetic cross-checks of the Kotlin
/// copies Android's screens still run against the Swift code iOS runs. Each oracle holds generated inputs and the
/// Swift answers, under `android/app/src/test/resources/core_parity/`; `CoreParityTest.kt` runs the Kotlin copy over
/// the same inputs and compares. This test fails when Swift no longer gives the committed answers, so a change on
/// either side breaks one of the two. Rewrite the oracles with `NOOP_WRITE_PARITY=1 swift test --filter CoreParity`.
final class CoreParityOracleTests: XCTestCase {
    /// SplitMix64: the same numbers on every run.
    struct Rand {
        var state: UInt64
        mutating func next() -> UInt64 {
            state &+= 0x9E37_79B9_7F4A_7C15
            var z = state
            z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
            z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
            return z ^ (z >> 31)
        }
        mutating func int(_ range: ClosedRange<Int>) -> Int {
            range.lowerBound + Int(next() % UInt64(range.upperBound - range.lowerBound + 1))
        }
        mutating func double(_ range: ClosedRange<Double>) -> Double {
            let unit = Double(next() >> 11) / Double(1 << 53)
            return (range.lowerBound + unit * (range.upperBound - range.lowerBound) * 1000).rounded() / 1000
        }
        mutating func chance(_ p: Double) -> Bool { double(0...1) < p }
    }

    struct Oracle {
        let name: String
        let inputs: [[String: Any]]
        let run: ([String: Any]) -> Any
    }

    static let dir = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().deletingLastPathComponent()
        .appendingPathComponent("android/app/src/test/resources/core_parity", isDirectory: true)

    static func day(_ epochDay: Int) -> String {
        let date = Date(timeIntervalSince1970: TimeInterval(epochDay) * 86_400)
        let f = DateFormatter()
        f.calendar = Calendar(identifier: .gregorian); f.timeZone = TimeZone(identifier: "UTC")
        f.locale = Locale(identifier: "en_US_POSIX"); f.dateFormat = "yyyy-MM-dd"
        return f.string(from: date)
    }

    static func hrSeries(_ r: inout Rand, from: Int, seconds: Int, step: Int, base: Int) -> [[Int]] {
        stride(from: from, to: from + seconds, by: step).map { [$0, max(35, min(220, base + r.int(-25...25)))] }
    }

    /// An optional as JSON: the value or null.
    static func nn(_ v: Any?) -> Any { v ?? NSNull() }

    static func hr(_ any: Any?) -> [HRSample] {
        (any as? [[Int]] ?? []).map { HRSample(ts: $0[0], bpm: $0[1]) }
    }

    /// A daily row as JSON in `DailyMetric`'s Codable shape, with gaps.
    static func dailyRow(_ r: inout Rand, day d: String) -> [String: Any] {
        func maybe(_ range: ClosedRange<Double>) -> Any { r.chance(0.2) ? NSNull() : r.double(range) }
        return ["day": d, "totalSleepMin": maybe(180...600), "recovery": maybe(1...99), "avgHrv": maybe(15...150),
                "restingHr": r.chance(0.2) ? NSNull() : r.int(40...85), "strain": maybe(0...100),
                "respRateBpm": maybe(11...20), "skinTempDevC": maybe(-1.5...1.5)]
    }

    static func dailyRows(_ any: Any?) -> [DailyMetric] {
        guard let any, let data = try? JSONSerialization.data(withJSONObject: any) else { return [] }
        return (try? JSONDecoder().decode([DailyMetric].self, from: data)) ?? []
    }

    /// A stage list in the stored `stagesJSON` array shape: `[{"start":…,"end":…,"stage":…}]`, with gaps.
    static func stagesJSON(_ r: inout Rand, from: Int, to: Int) -> String {
        var t = from, rows: [String] = []
        while t < to {
            let len = r.int(60...2_400), end = min(to, t + len)
            if r.chance(0.85) {
                rows.append("{\"start\":\(t),\"end\":\(end),\"stage\":\"\(["light", "deep", "rem", "awake"][r.int(0...3)])\"}")
            }
            t = end + (r.chance(0.2) ? r.int(60...3_600) : 0)
        }
        return "[" + rows.joined(separator: ",") + "]"
    }

    /// A JSON text re-encoded with sorted keys, so two encoders' key orders cannot differ.
    static func canonicalJSON(_ text: String) -> Any {
        (try? JSONSerialization.jsonObject(with: Data(text.utf8))) ?? text
    }

    static func cases(_ count: Int, seed: UInt64, _ make: (inout Rand) -> [String: Any]) -> [[String: Any]] {
        var r = Rand(state: seed)
        return (0..<count).map { _ in make(&r) }
    }

    static let oracles: [Oracle] = [
        Oracle(name: "StagePercentages.wholePercentages",
               inputs: cases(60, seed: 1) { r in ["parts": (0..<r.int(1...5)).map { _ in r.double(-10...300) }] },
               run: { nn(StagePercentages.wholePercentages($0["parts"] as! [Double])) }),
        Oracle(name: "HeartRateRecovery.calculate",
               inputs: cases(40, seed: 2) { r in
                   let start = 1_760_000_000 + r.int(0...86_400), end = start + r.int(600...5_400)
                   return ["hr": hrSeries(&r, from: start, seconds: end - start + 900, step: r.int(1...30), base: 140),
                           "start": start, "end": end, "maxHr": r.double(150...205)]
               },
               run: { a in
                   guard let res = HeartRateRecovery.calculate(samples: hr(a["hr"]), workoutStart: a["start"] as! Int,
                                                               workoutEnd: a["end"] as! Int, maxHR: a["maxHr"] as! Double)
                   else { return NSNull() }
                   return ["endHr": res.endHR, "after1Minute": nn(res.after1Minute),
                           "after2Minutes": nn(res.after2Minutes), "after5Minutes": nn(res.after5Minutes)]
               }),
        Oracle(name: "StreakCalculator.streaks",
               inputs: cases(40, seed: 3) { r in
                   let start = 20_000 + r.int(0...300), n = r.int(0...60)
                   let days = (0..<n).map { day(start + $0) }
                   return ["days": days, "qualified": days.map { _ in r.chance(0.7) },
                           "today": day(start + n - 1 + r.int(0...2))]
               },
               run: { a in
                   let s = StreakCalculator.streaks(dayKeys: a["days"] as! [String], qualified: a["qualified"] as! [Bool],
                                                    today: a["today"] as! String)
                   return ["current": s.current, "longest": s.longest]
               }),
        Oracle(name: "CircadianEngine.bodyClock",
               inputs: cases(60, seed: 4) { r in
                   ["tempMin": r.double(0...23.99), "duration": r.double(-1...25), "wake": r.double(0...23.99)]
               },
               run: { a in
                   let t = a["tempMin"] as! Double
                   let w = CircadianEngine.idealSleepWindow(tempMinHour: t, durationHours: a["duration"] as! Double)
                   return ["chronotype": CircadianEngine.chronotype(tempMinHour: t).rawValue,
                           "bed": nn(w?.bedHour), "wakeHour": nn(w?.wakeHour),
                           "offset": CircadianEngine.sleepWindowOffsetHours(tempMinHour: t, actualWakeHour: a["wake"] as! Double)]
               }),
        Oracle(name: "ActivityHeatmap.build",
               inputs: cases(20, seed: 5) { r in
                   let today = 20_100 + r.int(0...400)
                   var values: [String: Double] = [:]
                   for d in 0..<r.int(0...120) where r.chance(0.6) { values[day(today - d)] = r.double(0...1500) }
                   return ["values": values, "today": day(today), "weeks": r.int(1...20)]
               },
               run: { a in
                   let g = ActivityHeatmap.build(values: a["values"] as! [String: Double], today: a["today"] as! String,
                                                 weeks: a["weeks"] as! Int)
                   return ["weeks": g.weeks, "scale": g.scale,
                           "columns": g.columns.map { col in col.map { c in
                               ["day": nn(c.day), "value": nn(c.value), "level": c.level] as [String: Any]
                           } }]
               }),
        Oracle(name: "SleepDebt",
               inputs: cases(40, seed: 6) { r in
                   let start = 20_200 + r.int(0...200)
                   let series: [[String: Any]] = (0..<r.int(0...30)).map { d in
                       ["day": day(start + d), "min": r.chance(0.15) ? NSNull() : r.double(0...700)]
                   }
                   var imported: [String: Double] = [:]
                   for row in series where r.chance(0.2) { imported[row["day"] as! String] = r.double(-200...400) }
                   return ["series": series, "need": r.double(4...10), "window": r.int(1...21), "imported": imported,
                           "main": r.chance(0.2) ? NSNull() : r.double(-50...600), "nap": r.double(-20...120)]
               },
               run: { a in
                   let series = (a["series"] as! [[String: Any]]).map {
                       (day: $0["day"] as! String, totalSleepMin: $0["min"] as? Double)
                   }
                   let need = a["need"] as! Double, window = a["window"] as! Int
                   let ledger = SleepDebt.ledger(series: series, needHours: need, window: window)
                   return ["credited": nn(SleepDebt.creditedSleepMin(mainSleepMin: a["main"] as? Double,
                                                                     napSleepMin: a["nap"] as! Double)),
                           "series": SleepDebt.debtSeries(series: series, needHours: need,
                                                          importedDebtMin: a["imported"] as! [String: Double],
                                                          window: window).map { ["day": $0.day, "value": $0.value] },
                           "balance": ledger.balanceMin, "needMin": ledger.needMin,
                           "nights": ledger.nights.map { ["day": $0.day, "slept": $0.sleptMin, "delta": $0.deltaMin] }]
               }),
        Oracle(name: "StressIndex.components",
               inputs: cases(40, seed: 7) { r in
                   let base = r.double(500...1200)
                   return ["rr": (0..<r.int(0...300)).map { _ in r.chance(0.05) ? r.double(200...2500) : base + r.double(-120...120) }]
               },
               run: { a in
                   guard let c = StressIndex.components(rawRR: a["rr"] as! [Double]) else { return NSNull() }
                   return ["mo": c.moSec, "amo": c.aMoPercent, "mxdmn": c.mxDMnSec, "si": c.si]
               }),
        Oracle(name: "VitalityEngine",
               inputs: cases(40, seed: 8) { r in
                   func maybe(_ range: ClosedRange<Double>) -> Any { r.chance(0.25) ? NSNull() : r.double(range) }
                   return ["age": r.double(18...85), "rhr": maybe(40...90), "vo2": maybe(20...60), "evo2": maybe(25...50),
                           "sleep": maybe(4...10), "cons": maybe(0...1), "rmssd": maybe(10...120), "rnorm": maybe(20...80),
                           "steps": maybe(1000...20000),
                           "nightly": (0..<r.int(0...14)).map { _ in r.double(3...11) }]
               },
               run: { a in
                   let inputs = VitalityEngine.Inputs(
                       chronoAge: a["age"] as! Double, restingHR: a["rhr"] as? Double, vo2max: a["vo2"] as? Double,
                       expectedVO2max: a["evo2"] as? Double, sleepHours: a["sleep"] as? Double,
                       sleepConsistency: a["cons"] as? Double, rmssd: a["rmssd"] as? Double,
                       rmssdNorm: a["rnorm"] as? Double, steps: a["steps"] as? Double)
                   let result = VitalityEngine.compute(inputs)
                   return ["norm": VitalityEngine.rmssdNorm(forAge: a["age"] as! Double),
                           "consistency": nn(VitalityEngine.sleepConsistency(nightlyHours: a["nightly"] as! [Double])),
                           "contributions": VitalityEngine.contributions(inputs).map {
                               ["key": $0.key, "label": $0.label, "lnHazard": $0.lnHazard] },
                           "result": nn(result.map { ["vitality": $0.vitality, "bodyAge": $0.bodyAge,
                                                       "deltaYears": $0.deltaYears, "bandYears": $0.bandYears] })]
               }),
        Oracle(name: "FitnessAgeEngine",
               inputs: cases(50, seed: 9) { r in
                   ["age": r.double(18...85), "sex": ["male", "female", "nonbinary"][r.int(0...2)],
                    "waist": r.double(60...130), "rhr": r.double(40...95), "days": r.int(0...7),
                    "strain": r.double(0...100), "weight": r.double(45...150), "height": r.double(150...205),
                    "rhrDays": r.int(0...30)]
               },
               run: { a in
                   let age = a["age"] as! Double, sex = a["sex"] as! String, rhr = a["rhr"] as! Double
                   let pa = FitnessAgeEngine.physicalActivityIndexFromStrain(activeDaysPerWeek: a["days"] as! Int,
                                                                            meanActiveStrain: a["strain"] as! Double)
                   return ["bmi": FitnessAgeEngine.bmi(weightKg: a["weight"] as! Double, heightCm: a["height"] as! Double),
                           "pa": pa,
                           "vo2": FitnessAgeEngine.estimateVO2max(age: age, sex: sex, waistCm: a["waist"] as! Double,
                                                                  restingHR: rhr, paIndex: pa),
                           "fitnessAge": FitnessAgeEngine.fitnessAge(age: age, sex: sex, restingHR: rhr, paIndex: pa),
                           "nightsUntilReady": FitnessAgeEngine.nightsUntilReady(rhrDays: a["rhrDays"] as! Int)]
               }),
        Oracle(name: "HRZones",
               inputs: cases(40, seed: 10) { r in
                   let start = 1_760_000_000
                   return ["maxHR": r.double(140...210),
                           "hr": hrSeries(&r, from: start, seconds: r.int(60...3_600), step: r.int(1...20), base: 120)]
               },
               run: { a in
                   let set = HRZones.zones(maxHR: a["maxHR"] as! Double)
                   let t = HRZones.timeInZone(hr(a["hr"]), zoneSet: set)
                   return ["zones": set.zones.map { ["n": $0.number, "lower": $0.lower, "upper": $0.upper, "pct": $0.lowerPct] },
                           "maxHR": set.maxHR, "seconds": t.seconds, "below": t.belowZone1]
               }),
        Oracle(name: "HRVAnalyzer.rmssdRaw",
               inputs: cases(50, seed: 11) { r in
                   let base = r.double(500...1300)
                   return ["nn": (0..<r.int(0...200)).map { _ in base + r.double(-150...150) }]
               },
               run: { a in nn(HRVAnalyzer.rmssdRaw(a["nn"] as! [Double])) }),
        Oracle(name: "DaytimeStress.analyze",
               inputs: cases(12, seed: 12) { r in
                   let start = 1_760_000_000 - 1_760_000_000 % 86_400 + r.int(0...6) * 3_600
                   let hrRows = hrSeries(&r, from: start, seconds: r.int(4...16) * 3_600, step: r.int(5...60), base: 75)
                   var ts = start, rr: [[Int]] = []
                   while ts < start + 12 * 3_600 {
                       if r.chance(0.8) { rr.append([ts, r.int(600...1100)]) }
                       ts += r.int(1...4)
                   }
                   return ["hr": hrRows, "rr": rr, "tz": [0, 3_600, -18_000, 19_800][r.int(0...3)]]
               },
               run: { a in
                   let rr = (a["rr"] as! [[Int]]).map { RRInterval(ts: $0[0], rrMs: $0[1]) }
                   let res = DaytimeStress.analyze(hr: hr(a["hr"]), rr: rr, tzOffsetSeconds: a["tz"] as! Int)
                   return ["hours": res.hours.map { ["hour": $0.hour, "startTs": $0.startTs, "level": nn($0.level),
                                                     "meanHR": nn($0.meanHR), "rmssd": nn($0.rmssd)] },
                           "sustainedHigh": res.sustainedHigh, "sustainedRun": res.sustainedRun,
                           "dayMean": nn(res.dayMean), "peakHour": nn(res.peak?.hour)]
               }),
        Oracle(name: "TrainingLoadEngine.evaluate",
               inputs: cases(30, seed: 13) { r in
                   let start = 20_000 + r.int(0...300)
                   let days: [[String: Any]] = (0..<r.int(0...90)).compactMap { d in
                       r.chance(0.9) ? ["day": day(start + d), "load": r.chance(0.1) ? NSNull() : r.double(0...150)] : nil
                   }
                   return ["days": days]
               },
               run: { a in
                   let days = (a["days"] as! [[String: Any]]).map {
                       TrainingLoadEngine.DailyLoad(day: $0["day"] as! String, load: $0["load"] as? Double)
                   }
                   let res = TrainingLoadEngine.evaluate(days: days)
                   return ["state": String(describing: res.state), "reason": nn(res.unavailableReason.map { String(describing: $0) }),
                           "contiguous": res.contiguousDays, "start": nn(res.startDay), "end": nn(res.endDay),
                           "points": res.points.map { ["day": $0.day, "load": $0.load, "ctl": $0.chronicLoad,
                                                       "atl": $0.acuteLoad, "balance": $0.balance] }]
               }),
        Oracle(name: "BatteryEstimator.estimate",
               inputs: cases(40, seed: 14) { r in
                   var ts = 1_760_000_000, soc = r.double(20...100)
                   var rows: [[Double]] = []
                   for _ in 0..<r.int(0...60) {
                       ts += r.int(300...7_200)
                       soc = r.chance(0.05) ? r.double(80...100) : max(0, soc - r.double(0...2))
                       rows.append([Double(ts), soc])
                   }
                   return ["samples": rows, "rated": r.double(48...200)]
               },
               run: { a in
                   let samples = (a["samples"] as! [[Double]]).map { (ts: Int($0[0]), soc: $0[1]) }
                   guard let e = BatteryEstimator.estimate(samples: samples, ratedHours: a["rated"] as! Double)
                   else { return NSNull() }
                   return ["remaining": e.remainingHours, "source": e.source.rawValue, "soc": e.currentSoc]
               }),
        Oracle(name: "RecoveryForecaster.forecast",
               inputs: cases(40, seed: 15) { r in
                   ["charge": (0..<r.int(0...30)).map { _ in r.double(0...100) },
                    "effort": (0..<r.int(0...30)).map { _ in r.double(0...100) },
                    "today": r.chance(0.2) ? NSNull() : r.double(0...100), "planned": r.double(3...11),
                    "need": r.chance(0.3) ? NSNull() : r.double(6...10), "needNights": r.int(0...14)]
               },
               run: { a in
                   guard let f = RecoveryForecaster.forecast(
                       recentCharge: a["charge"] as! [Double], recentEffort: a["effort"] as! [Double],
                       todayEffort: a["today"] as? Double, plannedSleepHours: a["planned"] as! Double,
                       needHours: a["need"] as? Double, needNights: a["needNights"] as! Int) else { return NSNull() }
                   return ["charge": f.charge, "band": f.band, "baseline": f.baseline, "planned": f.plannedSleepHours]
               }),
        Oracle(name: "Baselines",
               inputs: cases(40, seed: 16) { r in
                   let start = 20_300 + r.int(0...100), n = r.int(0...60)
                   let kind = ["hrv", "rhr", "resp"][r.int(0...2)]
                   let range: ClosedRange<Double> = kind == "hrv" ? 5...250 : kind == "rhr" ? 30...110 : 8...30
                   return ["kind": kind, "days": (0..<n).map { day(start + $0) },
                           "values": (0..<n).map { _ in r.chance(0.2) ? NSNull() as Any : r.double(range) as Any },
                           "today": day(start + n + r.int(0...5)), "epoch": r.chance(0.5) ? 0.0 : Double(start + n / 2) * 86_400,
                           "carry": r.int(0...10)]
               },
               run: { a in
                   let kind = a["kind"] as! String
                   let cfg = kind == "hrv" ? Baselines.hrvCfg : kind == "rhr" ? Baselines.restingHRCfg : Baselines.respCfg
                   let days = a["days"] as! [String], today = a["today"] as! String
                   let values = (a["values"] as! [Any]).map { $0 as? Double }
                   func state(_ s: BaselineState) -> [String: Any] {
                       ["baseline": s.baseline, "spread": s.spread, "n": s.nValid, "since": s.nightsSinceUpdate,
                        "status": s.status.rawValue]
                   }
                   let coverage = Baselines.recentHrvCoverage(dayKeys: days, nightlyHrv: values, today: today)
                   return ["fold": state(Baselines.foldHistory(values, cfg: cfg)),
                           "foldEpoch": state(Baselines.foldHistory(values, dayKeys: days, cfg: cfg,
                                                                    baselineEpoch: a["epoch"] as? Double)),
                           "cutoff": Baselines.cutoffKey(todayKey: today, carryDays: a["carry"] as! Int),
                           "observed": coverage.observed, "missing": coverage.missing,
                           "since": nn(Baselines.nightsSinceNewestValidNight(dayKeys: days, nightlyHrv: values, today: today))]
               }),
        Oracle(name: "StepsCounter.stepsInWindow",
               inputs: cases(40, seed: 17) { r in
                   var ts = 1_760_000_000, counter = r.int(0...65_535)
                   let classes = r.chance(0.5)
                   let rows: [[String: Any]] = (0..<r.int(0...80)).map { _ in
                       ts += r.int(1...120); counter = (counter + r.int(0...40)) & 0xFFFF
                       return ["ts": ts, "counter": counter, "cls": classes && r.chance(0.9) ? r.int(0...6) as Any : NSNull()]
                   }
                   return ["rows": rows]
               },
               run: { a in
                   nn(StepsCounter.stepsInWindow((a["rows"] as! [[String: Any]]).map {
                       StepSample(ts: $0["ts"] as! Int, counter: $0["counter"] as! Int, activityClass: $0["cls"] as? Int)
                   }))
               }),
        Oracle(name: "HRVReadiness.evaluate",
               inputs: cases(50, seed: 18) { r in
                   let base = r.double(20...120)
                   return ["hrv": (0..<r.int(0...40)).map { _ in r.chance(0.15) ? NSNull() as Any : base + r.double(-30...30) as Any }]
               },
               run: { a in
                   guard let res = HRVReadiness.evaluate(avgHrv: (a["hrv"] as! [Any]).map { $0 as? Double }) else { return NSNull() }
                   return ["tier": String(describing: res.tier), "baseline": res.baseline7Ms, "low": res.normalLowMs,
                           "high": res.normalHighMs]
               }),
        Oracle(name: "StepsEstimateEngine.estimate",
               inputs: cases(50, seed: 19) { r in
                   ["motion": r.double(-10...20_000), "coefficient": r.double(-1...3)]
               },
               run: { a in
                   nn(StepsEstimateEngine.estimate(motion: a["motion"] as! Double, calibration: .init(
                       coefficient: a["coefficient"] as! Double, sampleDays: 10, confidence: 0.5, manual: false)))
               }),
        Oracle(name: "SleepStageTotals.mainNightIndex",
               inputs: cases(50, seed: 20) { r in
                   var t = 1_760_000_000 + r.int(0...86_400)
                   let blocks: [[Int]] = (0..<r.int(0...6)).map { _ in
                       t += r.int(600...30_000); let start = t; t += r.int(600...36_000); return [start, t]
                   }
                   return ["blocks": blocks, "offset": [0, 3_600, -18_000, 32_400][r.int(0...3)],
                           "habitual": r.chance(0.5) ? NSNull() : r.int(0...86_399)]
               },
               run: { a in
                   nn(SleepStageTotals.mainNightIndex((a["blocks"] as! [[Int]]).map { .init(start: $0[0], end: $0[1]) },
                                                      offsetSec: a["offset"] as! Int, habitualMidsleepSec: a["habitual"] as? Int))
               }),
        Oracle(name: "RhythmScreener",
               inputs: cases(30, seed: 21) { r in
                   let windows: [[String: Any]] = (0..<r.int(1...8)).map { _ in
                       let base = r.double(600...1200), irregular = r.chance(0.3)
                       var ts = 1_760_000_000
                       let rr: [Double] = (0..<r.int(0...150)).map { _ in
                           irregular ? r.double(350...1600) : (r.chance(0.03) ? base * 0.6 : base + r.double(-40...40))
                       }
                       let stamps: [Int] = rr.map { v in ts += max(1, Int(v / 1000)); return ts }
                       return ["rr": rr, "ts": stamps, "still": r.chance(0.85), "hr": 60_000 / base,
                               "ppg": r.chance(0.3) ? rr.map { $0 + r.double(-15...15) } as Any : NSNull()]
                   }
                   return ["windows": windows]
               },
               run: { a in
                   let results = (a["windows"] as! [[String: Any]]).map {
                       RhythmScreener.screenWindow(.init(rrMs: $0["rr"] as! [Double], ts: $0["ts"] as! [Int],
                                                         ppgIBIms: $0["ppg"] as? [Double], motionStill: $0["still"] as! Bool,
                                                         meanHR: $0["hr"] as! Double))
                   }
                   let night = RhythmScreener.summarizeNight(results)
                   return ["windows": results.map { ["label": $0.label.rawValue, "sd1": nn($0.sd1), "sd2": nn($0.sd2),
                                                     "ratio": nn($0.sd1sd2), "norm": nn($0.normRmssd),
                                                     "tpr": nn($0.turningPointRate), "ectopic": nn($0.ectopicFraction),
                                                     "n": $0.nBeats, "confidence": $0.confidence.rawValue,
                                                     "agreed": $0.agreedAcrossSources] },
                           "readable": night.readableWindows, "steady": night.steadyWindows,
                           "occasional": night.occasionalWindows, "varied": night.variedWindows,
                           "recurred": night.variationRecurred, "overall": night.overall.rawValue]
               }),
        Oracle(name: "CoachSuggestions.suggestions",
               inputs: cases(60, seed: 22) { r in
                   let start = 20_400 + r.int(0...50)
                   return ["today": r.chance(0.1) ? NSNull() : dailyRow(&r, day: day(start + 30)),
                           "recent": (0..<r.int(0...30)).map { dailyRow(&r, day: day(start + $0)) }]
               },
               run: { a in
                   CoachSuggestions.suggestions(for: (a["today"] is NSNull) ? nil : dailyRows([a["today"]!]).first,
                                                recent: dailyRows(a["recent"]))
               }),
        Oracle(name: "EffectRanker.rank",
               inputs: cases(25, seed: 23) { r in
                   let start = 20_500, n = r.int(10...80)
                   let days = (0..<n).map { day(start + $0) }
                   var behaviors: [String: [String]] = [:], controls: [String: [String]] = [:]
                   for name in ["alcohol", "caffeine", "late meal", "stretching"].prefix(r.int(1...4)) {
                       behaviors[name] = days.filter { _ in r.chance(0.35) }
                       controls[name] = days.filter { d in !(behaviors[name]!.contains(d)) && r.chance(0.8) }
                   }
                   var outcome: [String: Double] = [:]
                   for d in days where r.chance(0.9) { outcome[d] = r.double(20...95) }
                   return ["behaviors": behaviors, "controls": controls, "outcome": outcome]
               },
               run: { a in
                   let toSets = { (any: Any?) in (any as! [String: [String]]).mapValues(Set.init) }
                   return EffectRanker.rank(behaviors: toSets(a["behaviors"]), controls: toSets(a["controls"]),
                                            outcomeByDay: a["outcome"] as! [String: Double], outcome: "charge").map {
                       ["behavior": $0.behavior, "lag": $0.lag, "delta": $0.effect.delta, "d": $0.effect.cohensD,
                        "p": $0.effect.pApprox, "n": $0.effect.nWith, "nWithout": $0.effect.nWithout,
                        "adjustedP": nn($0.adjustedP), "fdr": $0.fdrSignificant, "confidence": $0.confidence.rawValue]
                   }
               }),
        Oracle(name: "StrapComparison.compare",
               inputs: cases(40, seed: 24) { r in
                   func side() -> [String: Double] {
                       var m: [String: Double] = [:]
                       for k in ["restingHR", "heartRate", "hrv", "spo2", "skinTemp", "steps", "sleep", "calories"] where r.chance(0.6) {
                           m[k] = r.double(0...200)
                       }
                       return m
                   }
                   return ["a": side(), "b": side()]
               },
               run: { a in
                   func kinds(_ any: Any?) -> [MetricArbitrationPolicy.MetricKind: Double] {
                       Dictionary(uniqueKeysWithValues: (any as! [String: Double]).compactMap { k, v in
                           MetricArbitrationPolicy.MetricKind.allCases.first { "\($0)" == k }.map { ($0, v) }
                       })
                   }
                   return StrapComparison.compare(kinds(a["a"]), kinds(a["b"])).map {
                       ["metric": "\($0.metric)", "a": nn($0.a), "b": nn($0.b), "agreement": $0.agreement.rawValue]
                   }
               }),
        Oracle(name: "HypnogramCoverage.isHoled",
               inputs: cases(50, seed: 25) { r in
                   let from = 1_760_000_000, to = from + r.int(1_800...36_000)
                   return ["stages": r.chance(0.1) ? NSNull() : stagesJSON(&r, from: from, to: to) as Any,
                           "span": Double(to - from) * r.double(0.5...1.5)]
               },
               run: { a in HypnogramCoverage.isHoled(stagesJSON: a["stages"] as? String, spanSeconds: a["span"] as! Double) }),
        Oracle(name: "SleepWindowReclip.reclip",
               inputs: cases(50, seed: 26) { r in
                   let from = 1_760_000_000, to = from + r.int(3_600...36_000)
                   let newStart = from + r.int(-3_600...7_200), newEnd = to + r.int(-7_200...3_600)
                   return ["stages": stagesJSON(&r, from: from, to: to), "start": from, "oldEnd": to,
                           "newStart": newStart, "newEnd": max(newStart + 60, newEnd)]
               },
               run: { a in
                   nn(SleepWindowReclip.reclip(stagesJSON: a["stages"] as? String, sessionStart: a["start"] as! Int,
                                               oldEnd: a["oldEnd"] as! Int, newStart: a["newStart"] as! Int,
                                               newEnd: a["newEnd"] as! Int).map(CoreParityOracleTests.canonicalJSON))
               }),
        Oracle(name: "DaytimeBaselines",
               inputs: cases(10, seed: 27) { r in
                   let days: [[String: Any]] = (0..<r.int(0...16)).map { d in
                       let start = 1_760_000_000 - 1_760_000_000 % 86_400 + d * 86_400 + 7 * 3_600
                       let hrRows = hrSeries(&r, from: start, seconds: r.int(2...12) * 3_600, step: r.int(10...120), base: 72)
                       var ts = start, rr: [[Int]] = []
                       while ts < start + 6 * 3_600 { if r.chance(0.6) { rr.append([ts, r.int(650...1050)]) }; ts += r.int(1...8) }
                       return ["hr": hrRows, "rr": rr]
                   }
                   return ["days": days, "tz": [0, 3_600, -18_000][r.int(0...2)]]
               },
               run: { a in
                   let tz = a["tz"] as! Int
                   let aggregates = (a["days"] as! [[String: Any]]).map { d in
                       DaytimeStress.dayDaytimeAggregate(hr: hr(d["hr"]), rr: (d["rr"] as! [[Int]]).map { RRInterval(ts: $0[0], rrMs: $0[1]) },
                                                         tzOffsetSeconds: tz)
                   }
                   let mode: Any
                   switch DaytimeStress.scoringModeFromAggregates(aggregates) {
                   case .dayRelative: mode = "dayRelative"
                   case .baselineRelative(let h, let rm):
                       mode = ["hr": h.baseline, "hrSpread": h.spread, "rmssd": nn(rm?.baseline), "rmssdSpread": nn(rm?.spread)]
                   }
                   return ["aggregates": aggregates.map { ["hr": nn($0.hr), "rmssd": nn($0.rmssd)] }, "mode": mode]
               }),
        Oracle(name: "ActivityCostEngine.evaluate",
               inputs: cases(25, seed: 28) { r in
                   let start = 20_600, n = r.int(10...90)
                   var sports: [String: [String]] = [:]
                   for s in ["running", "cycling", "strength"].prefix(r.int(1...3)) {
                       sports[s] = (0..<n).filter { _ in r.chance(0.2) }.map { day(start + $0) }
                   }
                   var rec: [String: Double] = [:]
                   for d in 0..<n where r.chance(0.85) { rec[day(start + d)] = r.double(10...99) }
                   return ["sports": sports, "recovery": rec]
               },
               run: { a in
                   ActivityCostEngine.evaluate(activityDaysBySport: (a["sports"] as! [String: [String]]).mapValues(Set.init),
                                               recoveryByDay: a["recovery"] as! [String: Double]).map {
                       ["sport": $0.sport, "delta": $0.delta, "next": $0.meanNextMorning, "base": $0.baselineMean]
                   }
               }),
        Oracle(name: "SleepEdits",
               inputs: cases(60, seed: 29) { r in
                   let s1 = 1_760_000_000 + r.int(0...3_600), e1 = s1 + r.int(600...36_000)
                   let s2 = s1 + r.int(-20_000...20_000), e2 = s2 + r.int(600...36_000)
                   return ["a": [s1, e1, r.chance(0.3) ? s1 + r.int(0...1_200) : -1], "b": [s2, e2, -1],
                           "now": e1 + r.int(-7_200...7_200), "onset": s1 + r.int(-1_200...1_200)]
               },
               run: { a in
                   func session(_ v: [Int]) -> CachedSleepSession {
                       CachedSleepSession(startTs: v[0], endTs: v[1], efficiency: nil, restingHr: nil, avgHrv: nil,
                                          stagesJSON: nil, startTsAdjusted: v[2] < 0 ? nil : v[2])
                   }
                   let x = session(a["a"] as! [Int]), y = session(a["b"] as! [Int])
                   let w = SleepEditGuard.clampedEditWindow(start: x.startTs, end: x.endTs, now: a["now"] as! Int)
                   let g = SleepGroupEdit.groupWindow([x, y])
                   return ["duplicate": SleepSessionDedup.isDuplicate(x, y),
                           "keyed": nn(SleepSessionDedup.safeKeyedStart(onset: a["onset"] as! Int, mapped: x)),
                           "edit": nn(w.map { [$0.start, $0.end] }), "group": nn(g.map { [$0.start, $0.end] })]
               }),
        Oracle(name: "StressOnsetDetector",
               inputs: cases(15, seed: 30) { r in
                   let steps: [[String: Any]] = (0..<r.int(1...40)).map { k in
                       let base = r.double(400...1100), calm = r.chance(0.6)
                       return ["rr": (0..<r.int(0...120)).map { _ in Int(base + (calm ? r.double(-80...80) : r.double(-10...10))) },
                               "hr": r.chance(0.1) ? NSNull() : r.double(50...150),
                               "motion": r.chance(0.2) ? NSNull() : r.double(0...0.6),
                               "session": r.chance(0.1), "now": 1_760_000_000 + k * r.int(30...600)]
                   }
                   return ["steps": steps, "enabled": r.chance(0.9), "auto": r.chance(0.9), "quiet": r.chance(0.3),
                           "tz": [0, 3_600, -18_000][r.int(0...2)]]
               },
               run: { a in
                   let config = StressOnsetDetector.Config(enabled: a["enabled"] as! Bool, autoNudge: a["auto"] as! Bool,
                                                           quietHoursEnabled: a["quiet"] as! Bool)
                   var state = StressOnsetDetector.State()
                   return (a["steps"] as! [[String: Any]]).map { step -> [String: Any] in
                       let d = StressOnsetDetector.evaluate(rrBuffer: step["rr"] as! [Int], currentHR: step["hr"] as? Double,
                                                            recentMotionG: step["motion"] as? Double,
                                                            sessionActive: step["session"] as! Bool, state: state,
                                                            config: config, nowSec: step["now"] as! Int,
                                                            tzOffsetSec: a["tz"] as! Int)
                       state = d.nextState
                       return ["nudge": d.shouldNudge, "reason": "\(d.reason)", "fast": nn(d.fastRMSSD),
                               "baseline": nn(d.baselineRMSSD), "stateBaseline": state.baselineRMSSD,
                               "below": state.wasBelow, "last": state.lastFireAt, "pending": state.pendingEdgeAt]
                   }
               }),
        Oracle(name: "SedentaryDetector",
               inputs: cases(12, seed: 31) { r in
                   var ts = 1_760_000_000 - 1_760_000_000 % 86_400 + 8 * 3_600
                   let steps: [[String: Any]] = (0..<r.int(1...12)).map { _ in
                       let moving = r.chance(0.4)
                       let g: [[Double]] = (0..<r.int(10...120)).map { _ in
                           ts += r.int(10...60)
                           return [Double(ts), moving ? r.double(-1...1) : 0.01, moving ? r.double(-1...1) : 0.02, 1]
                       }
                       return ["g": g, "worn": r.chance(0.9), "now": ts]
                   }
                   return ["steps": steps, "threshold": r.int(10...60), "tz": [0, 3_600, -18_000][r.int(0...2)]]
               },
               run: { a in
                   var config = SedentaryConfig(enabled: true, notificationsMasterOn: true)
                   config.thresholdMinutes = a["threshold"] as! Int
                   var state = SedentaryState()
                   return (a["steps"] as! [[String: Any]]).map { step -> [String: Any] in
                       let g = (step["g"] as! [[Double]]).map { GravitySample(ts: Int($0[0]), x: $0[1], y: $0[2], z: $0[3]) }
                       let d = SedentaryDetector.evaluate(g, state: state, config: config, worn: step["worn"] as! Bool,
                                                          nowSec: step["now"] as! Int, tzOffsetSec: a["tz"] as! Int)
                       state = d.nextState
                       return ["buzz": d.shouldBuzz, "bout": nn(d.bout.map { [$0.start, $0.end] }),
                               "processed": state.lastProcessedGravityTs, "lastBuzz": state.lastBuzzAt]
                   }
               }),
        Oracle(name: "FusionResolver.resolve",
               inputs: cases(60, seed: 32) { r in
                   let keys = ["rhr", "avg_hr", "hrv", "spo2", "skin_temp", "steps", "sleep_total", "active_kcal", "weight"]
                   let sources = FusionSource.allCases.map(\.rawValue)
                   return ["key": keys[r.int(0...keys.count - 1)],
                           "inputs": (0..<r.int(0...4)).map { _ in ["source": sources[r.int(0...sources.count - 1)],
                                                                     "value": r.double(0...200)] }]
               },
               run: { a in
                   let inputs = (a["inputs"] as! [[String: Any]]).map {
                       FusionInput(source: FusionSource(rawValue: $0["source"] as! String)!, value: $0["value"] as! Double)
                   }
                   guard let p = FusionResolver.resolve(metricKey: a["key"] as! String, inputs: inputs) else { return NSNull() }
                   return ["value": p.value, "winner": p.winningSource.rawValue, "agreement": p.agreement.rawValue,
                           "contributors": p.contributors.map { ["source": $0.source.rawValue, "value": $0.value,
                                                                 "tier": $0.tier, "priority": $0.sourcePriority,
                                                                 "reason": $0.reason] }]
               }),
        Oracle(name: "WeeklyDigestEngine.build",
               inputs: cases(25, seed: 33) { r in
                   let anchor = 20_700 + r.int(0...300)
                   var by: [String: [String: Double]] = [:]
                   for (m, range) in [("charge", 1.0...99.0), ("effort", 0.0...100.0), ("rest", 20.0...100.0),
                                      ("rhr", 40.0...80.0), ("hrv", 15.0...140.0)] where r.chance(0.85) {
                       var series: [String: Double] = [:]
                       for d in 0..<r.int(0...70) where r.chance(0.8) { series[day(anchor - d)] = r.double(range) }
                       by[m] = series
                   }
                   return ["by": by, "anchor": day(anchor), "factor": [1.0, 0.21][r.int(0...1)]]
               },
               run: { a in
                   var by: [WeeklyMetric: [String: Double]] = [:]
                   for (k, v) in a["by"] as! [String: [String: Double]] { by[WeeklyMetric(rawValue: k)!] = v }
                   let d = WeeklyDigestEngine.build(byMetric: by, anchorDay: a["anchor"] as! String,
                                                    effortDisplayFactor: a["factor"] as! Double)
                   return ["start": d.weekStart, "end": d.weekEnd, "days": d.daysWithData,
                           "sleepSD": nn(d.sleepConsistencySD), "balance": d.balance.rawValue, "focal": d.focalPoints,
                           "metrics": d.metrics.map { ["metric": $0.metric.rawValue, "mean": $0.thisWeek.mean,
                                                       "median": $0.thisWeek.median, "delta": $0.weekOverWeek.delta,
                                                       "baseline": nn($0.baselineMean), "vs": nn($0.vsBaseline)] }]
               }),
        Oracle(name: "ChargeBaselines.resolve",
               inputs: cases(25, seed: 34) { r in
                   let start = 20_800
                   return ["imported": (0..<r.int(0...40)).map { dailyRow(&r, day: day(start + $0)) },
                           "own": (0..<r.int(0...40)).map { dailyRow(&r, day: day(start + 20 + $0)) },
                           "scoredDay": day(start + r.int(30...70)),
                           "hrvEpoch": r.chance(0.5) ? 0.0 : Double(start + 35) * 86_400,
                           "recEpoch": r.chance(0.5) ? 0.0 : Double(start + 25) * 86_400]
               },
               run: { a in
                   let res = ChargeBaselines.resolve(imported: dailyRows(a["imported"]), own: dailyRows(a["own"]),
                                                     scoredDay: a["scoredDay"] as! String, hrvEpoch: a["hrvEpoch"] as! Double,
                                                     recoveryEpoch: a["recEpoch"] as! Double)
                   func st(_ s: BaselineState) -> [String: Any] {
                       ["baseline": s.baseline, "spread": s.spread, "n": s.nValid, "status": s.status.rawValue]
                   }
                   func hist(_ h: ChargeBaselines.History) -> [String: Any] {
                       ["days": h.dayKeys, "values": h.values.map { nn($0) }]
                   }
                   return ["hrv": st(res.hrv), "rhr": st(res.restingHR), "resp": st(res.resp),
                           "hrvHistory": hist(res.hrvHistory), "rhrHistory": hist(res.restingHRHistory),
                           "respHistory": hist(res.respHistory)]
               }),
        Oracle(name: "ChargeDrivers.chargeDrivers",
               inputs: cases(60, seed: 35) { r in
                   ["hrv": r.double(15...150), "rhr": r.double(40...85), "resp": r.chance(0.2) ? NSNull() : r.double(11...20),
                    "hrvB": [r.double(30...100), r.double(3...25), r.int(0...40)],
                    "rhrB": r.chance(0.2) ? NSNull() : [r.double(45...70), r.double(1...6), r.int(0...40)] as Any,
                    "respB": r.chance(0.3) ? NSNull() : [r.double(13...17), r.double(0.3...2), r.int(0...40)] as Any,
                    "sleep": r.chance(0.2) ? NSNull() : r.double(30...100), "skin": r.chance(0.5) ? NSNull() : r.double(-1...1)]
               },
               run: { a in
                   func b(_ any: Any?) -> BaselineState? {
                       guard let v = (any as? [Any])?.compactMap({ ($0 as? NSNumber)?.doubleValue }), v.count == 3
                       else { return nil }
                       return BaselineState(baseline: v[0], spread: v[1], nValid: Int(v[2]), nightsSinceUpdate: 0,
                                            status: Int(v[2]) >= 14 ? .trusted : .provisional)
                   }
                   return RecoveryScorer.chargeDrivers(hrv: a["hrv"] as! Double, rhr: a["rhr"] as! Double, resp: a["resp"] as? Double,
                                                      hrvBaseline: b(a["hrvB"])!, rhrBaseline: b(a["rhrB"]), respBaseline: b(a["respB"]),
                                                      sleepPerf: a["sleep"] as? Double, skinTempDev: a["skin"] as? Double)
                       .map(\.deltaPoints)
               }),
        Oracle(name: "BreathPacer.schedule",
               inputs: cases(40, seed: 36) { r in ["bpm": r.double(1...20), "inhale": r.double(0...1), "cycles": r.int(-1...12)] },
               run: { a in
                   BreathPacer.schedule(bpm: a["bpm"] as! Double, inhaleFraction: a["inhale"] as! Double, cycles: a["cycles"] as! Int)
                       .map { ["offset": $0.offsetMs, "phase": $0.phase.rawValue, "loops": $0.loops, "label": nn($0.label)] }
               }),
        Oracle(name: "ImuFeatureExtractor.extract",
               inputs: cases(30, seed: 37) { r in
                   let hz = [0, 25, 50, 100][r.int(0...3)], f = r.double(0.5...3)
                   let samples: [[Double]] = (0..<r.int(0...400)).map { k in
                       let t = Double(k) / Double(max(hz, 1))
                       return [sin(2 * .pi * f * t) * 0.4 + r.double(-0.05...0.05), r.double(-0.1...0.1), 1 + r.double(-0.05...0.05),
                               r.double(-30...30), r.double(-30...30), r.double(-30...30)]
                   }
                   return ["samples": samples, "hz": hz]
               },
               run: { a in
                   let f = ImuFeatureExtractor.extract((a["samples"] as! [[Double]]).map {
                       RawImuSample(ax: $0[0], ay: $0[1], az: $0[2], gx: $0[3], gy: $0[4], gz: $0[5]) }, sampleRateHz: a["hz"] as! Int)
                   return ["accel": f.accelEnergyG, "gyro": f.gyroEnergyDps, "jerk": f.jerkRms, "cadence": nn(f.cadenceHz),
                           "strength": f.cadenceStrength, "n": f.sampleCount]
               }),
        Oracle(name: "DoseResponseEngine.estimate",
               inputs: cases(30, seed: 38) { r in
                   let start = 20_900
                   var dose: [String: Int] = [:], outcome: [String: Double] = [:]
                   for d in 0..<r.int(0...90) {
                       if r.chance(0.8) { dose[day(start + d)] = r.int(0...3) }
                       if r.chance(0.85) { outcome[day(start + d + 1)] = r.double(20...95) }
                   }
                   return ["behavior": ["alcohol", "caffeine"][r.int(0...1)], "dose": dose, "outcome": outcome]
               },
               run: { a in
                   guard let d = DoseResponseEngine.estimate(behavior: DosedBehavior(rawValue: a["behavior"] as! String)!,
                                                             doseByDay: a["dose"] as! [String: Int],
                                                             outcomeByDay: a["outcome"] as! [String: Double]) else { return NSNull() }
                   return ["perUnit": d.perUnit, "user": nn(d.userSlope), "prior": d.priorSlope, "weight": d.weight, "n": d.nUser,
                           "priorDominated": d.priorDominated, "contradicts": d.contradictsPrior, "confidence": d.confidence.rawValue,
                           "curve": d.curve.map { $0.dose }]
               }),
        Oracle(name: "HRVFreqDomain.freqDomain",
               inputs: cases(30, seed: 39) { r in
                   let base = r.double(600...1100), resp = r.double(0.15...0.35)
                   var t = 0.0
                   let rr: [Double] = (0..<r.int(0...500)).map { _ in
                       let v = base + 60 * sin(2 * .pi * resp * t) + 25 * sin(2 * .pi * 0.1 * t) + r.double(-15...15)
                       t += v / 1000; return r.chance(0.01) ? v * 1.8 : v
                   }
                   return ["rr": rr]
               },
               run: { a in
                   guard let b = HRVFreqDomain.freqDomain(rawRR: a["rr"] as! [Double]) else { return NSNull() }
                   return ["lf": nn(b.lf), "hf": b.hf, "lfhf": nn(b.lfhf), "total": b.totalPower]
               }),
        Oracle(name: "HydrationGoal.dailyGoal",
               inputs: cases(40, seed: 40) { r in
                   ["sex": ["male", "female", "nonbinary", ""][r.int(0...3)], "effort": r.chance(0.2) ? NSNull() : r.double(0...100)]
               },
               run: { a in HydrationGoal.dailyGoalML(sex: a["sex"] as! String, effort: a["effort"] as? Double) }),
        Oracle(name: "SleepStageTotals.groups",
               inputs: cases(50, seed: 41) { r in
                   var t = 1_760_000_000 + r.int(0...86_400)
                   let blocks: [[Int]] = (0..<r.int(0...7)).map { _ in
                       t += r.int(60...20_000); let s = t; t += r.int(600...30_000); return [s, t]
                   }
                   let onset = (blocks.first?[0] ?? 0) + r.int(-1_800...3_600)
                   return ["blocks": blocks, "offset": [0, 3_600, -18_000, 32_400][r.int(0...3)],
                           "habitual": r.chance(0.5) ? NSNull() : r.int(0...86_399),
                           "stages": blocks.isEmpty ? NSNull() as Any : stagesJSON(&r, from: blocks[0][0], to: blocks[0][1]) as Any,
                           "onset": onset]
               },
               run: { a in
                   let blocks = (a["blocks"] as! [[Int]]).map { SleepStageTotals.NightBlock(start: $0[0], end: $0[1]) }
                   let off = a["offset"] as! Int
                   return ["groups": SleepStageTotals.bridgedNightGroups(blocks, offsetSec: off).map {
                               ["indices": $0.indices, "gaps": $0.gaps.map { [$0.start, $0.end] }] },
                           "main": nn(SleepStageTotals.mainNightGroupIndices(blocks, offsetSec: off,
                                                                             habitualMidsleepSec: a["habitual"] as? Int)),
                           "clamped": nn(SleepStageTotals.clampStagesToOnset(a["stages"] as? String, onsetSec: a["onset"] as! Int)
                                            .map(CoreParityOracleTests.canonicalJSON))]
               }),
        Oracle(name: "WorkoutDetector.activitySeries",
               inputs: cases(30, seed: 42) { r in
                   var ts = 1_760_000_000
                   return ["g": (0..<r.int(0...80)).map { _ -> [Double] in
                       ts += r.int(1...30); return [Double(ts), r.double(-1...1), r.double(-1...1), r.double(-1...1)] }]
               },
               run: { a in
                   WorkoutDetector.activitySeries((a["g"] as! [[Double]]).map {
                       GravitySample(ts: Int($0[0]), x: $0[1], y: $0[2], z: $0[3]) }).map { [$0.ts, $0.intensity] as [Any] }
               }),
        Oracle(name: "IllnessSignalEngine.evaluate",
               inputs: cases(80, seed: 43) { r in
                   func z() -> Any { r.chance(0.25) ? NSNull() : r.double(-3...4) }
                   return ["rhr": z(), "skin": z(), "hrv": z(), "resp": z(),
                           "ctx": (0..<7).map { k in k == 6 ? r.chance(0.8) : r.chance(0.12) }]
               },
               run: { a in
                   func reading(_ k: String) -> IllnessSignalEngine.SignalReading? {
                       (a[k] as? Double).map { IllnessSignalEngine.SignalReading(zIllnessward: $0) }
                   }
                   let c = a["ctx"] as! [Bool]
                   let res = IllnessSignalEngine.evaluate(
                       .init(restingHR: reading("rhr"), skinTemp: reading("skin"), hrv: reading("hrv"), respiration: reading("resp")),
                       context: .init(alcohol: c[0], stress: c[1], sauna: c[2], hardOrLateWorkout: c[3], travelPhaseJump: c[4],
                                      alreadyUnwell: c[5], baselineTrusted: c[6]))
                   return ["score": res.score, "level": res.level.rawValue, "fired": res.firedSignals,
                           "suppressedBy": res.suppressedBy]
               }),
        Oracle(name: "StrainScorer.strain",
               inputs: w55StrainCases(),
               run: { a in runW55StrainOracle(a) }),
        Oracle(name: "StrainScorer.sustainedPeak",
               inputs: w55SustainedPeakCases(),
               run: { a in runW55SustainedPeakOracle(a) }),
        Oracle(name: "HeartRateRecovery.strict60",
               inputs: w55Strict60Cases(),
               run: { a in runW55Strict60Oracle(a) }),
        Oracle(name: "WorkoutTrim.trim",
               inputs: w55WorkoutTrimCases(),
               run: { a in runW55WorkoutTrimOracle(a) }),
    ]

    // W5.2 expectations are fixed controls; generic oracle regeneration must not overwrite them.
    func testW52CommittedOracle() throws {
        let data = try Data(contentsOf: Self.dir.appendingPathComponent("HRVAnalyzer.hrv_rhr.json"))
        let fixture = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        let cases = try XCTUnwrap(fixture["cases"] as? [[String: Any]])
        XCTAssertFalse(cases.isEmpty)
        for row in cases {
            let input = try XCTUnwrap(row["input"] as? [String: Any])
            let expected = try XCTUnwrap(row["output"])
            let actualData = try JSONSerialization.data(withJSONObject: ["v": Self.runHrvRhrCase(input)])
            let actual = try XCTUnwrap(JSONSerialization.jsonObject(with: actualData) as? [String: Any])["v"]
            if let issue = Self.differ(expected, Self.nn(actual), "") {
                XCTFail("\(input["id"] ?? "<missing ID>"): \(issue)")
            }
        }
    }

    static func runHrvRhrCase(_ input: [String: Any]) -> Any {
        let kind = input["kind"] as! String
        switch kind {
        case "arithmetic":
            let nnArr = (input["nn"] as! [NSNumber]).map(\.doubleValue)
            let contig = input["contiguous"] as! [Bool]
            return [
                "rmssd": nn(HRVAnalyzer.rmssdGapAware(nnArr, contig)),
                "sdnn": nn(HRVAnalyzer.sdnnRaw(nnArr)),
                "pnn50": nn(HRVAnalyzer.pnn50GapAware(nnArr, contig)),
                "jitterR1": nn(HRVArtefacts.lag1DiffAutocorrelation(nnArr, contig)),
            ]
        case "features":
            let qs = (input["quantileSample"] as! [NSNumber]).map(\.doubleValue)
            let rr = (input["rr"] as! [NSNumber]).map(\.doubleValue)
            let idxs = (input["indices"] as! [NSNumber]).map(\.intValue)
            let feat = HRVArtefacts.computeFeatures(rr)
            return [
                "q25": HRVArtefacts.linearQuantile(qs, p: 0.25),
                "q75": HRVArtefacts.linearQuantile(qs, p: 0.75),
                "m": idxs.map { feat.m[$0] },
                "th1": idxs.map { feat.th1[$0] },
                "th2": idxs.map { feat.th2[$0] },
            ]
        case "artefacts":
            let rr = (input["rr"] as! [NSNumber]).map(\.doubleValue)
            let dropOnly = input["dropOnly"] as? Bool ?? false
            let res: HRVArtefacts.CleanResult
            if let rawOv = input["overrideClasses"] as? [NSNumber] {
                let classes = rawOv.map { HRVArtefacts.BeatClass(rawValue: $0.intValue)! }
                res = HRVArtefacts.correct(rr, classes: classes, dropOnly: dropOnly)
            } else {
                res = HRVArtefacts.clean(rr, dropOnly: dropOnly)
            }
            return [
                "classes": res.classes.map(\.rawValue),
                "nn": res.series.nn,
                "contiguous": res.series.contiguous,
                "isObserved": res.isObserved,
                "rmssd": nn(HRVAnalyzer.rmssdGapAware(res.series.nn, res.series.contiguous)),
                "elapsedSum": res.series.nn.reduce(0.0, +),
                "counts": [
                    "nInput": res.counts.nInput,
                    "nObservedNormal": res.counts.nObservedNormal,
                    "nReconstructed": res.counts.nReconstructed,
                    "nEctopic": res.counts.nEctopic,
                    "nMissed": res.counts.nMissed,
                    "nExtra": res.counts.nExtra,
                    "nLongShort": res.counts.nLongShort,
                    "nRangeRejected": res.counts.nRangeRejected,
                    "affectedOriginalCount": res.counts.affectedOriginalCount,
                ],
            ]
        case "nightly":
            let sessions = (input["sessions"] as! [[Any]]).map { row -> SleepSession in
                SleepSession(
                    start: (row[0] as! NSNumber).intValue,
                    end: (row[1] as! NSNumber).intValue,
                    efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil,
                    hrOnly: (row[2] as! Bool)
                )
            }
            var quarantined: [Int] = []
            let rr = (input["rr"] as! [[Any]]).compactMap { row -> RRInterval? in
                let ts = (row[0] as! NSNumber).intValue
                if row.count > 4, (row[4] as? NSNumber)?.intValue == 1 {
                    quarantined.append(ts)
                    return nil
                }
                let ms = (row[1] as! NSNumber).intValue
                let ord = (row[2] as? NSNumber)?.intValue
                let ch = (row[3] as? NSNumber).flatMap { RRSourceChannel(rawValue: $0.intValue) }
                return RRInterval(ts: ts, rrMs: ms, srcChannel: ch, ord: ord)
            }
            let hrSamples = hr(input["hr"])
            let aux = (input["aux"] as! [[Any]]).map { row -> V18AuxSample in
                V18AuxSample(
                    ts: (row[0] as! NSNumber).intValue,
                    hrQualityFlags: (row[1] as? NSNumber)?.intValue,
                    opticalBaselineA: row.count > 4 ? (row[4] as? NSNumber)?.intValue : nil,
                    opticalBaselineB: row.count > 5 ? (row[5] as? NSNumber)?.intValue : nil,
                    opticalAmpA: (row[2] as? NSNumber)?.intValue,
                    opticalAmpB: (row[3] as? NSNumber)?.intValue
                )
            }
            let sleepState = (input["sleepState"] as! [[Any]]).map { row -> SleepStateSample in
                SleepStateSample(
                    ts: (row[0] as! NSNumber).intValue,
                    state: (row[1] as! NSNumber).intValue,
                    rawByte: (row[2] as? NSNumber)?.intValue
                )
            }
            let wristOff = (input["wristOff"] as! [[NSNumber]]).map {
                (start: $0[0].intValue, end: $0[1].intValue)
            }
            let maskStart = (input["maskStart"] as! NSNumber).intValue
            let maskEnd = (input["maskEnd"] as! NSNumber).intValue
            let mask = NightlyVitals.HardwareQuality.mask(
                aux: aux, sleepState: sleepState, wristOff: wristOff, start: maskStart, end: maskEnd
            )
            let ruleName = input["rule"] as! String
            let rule: NightlyVitals.Rule
            switch ruleName {
            case "lt-v1-strict": rule = .ltV1Strict
            case "lt-v1-ticks": rule = NightlyVitals.Rule(id: "lt-v1-ticks", version: 1, rrScale: 1000.0 / 1024.0)
            case "lt-v1-e07": rule = NightlyVitals.Rule(id: "lt-v1-e07", version: 1, minCleanBeats: 4, minLegalPairs: 2, minNormalSumMs: 0.0, minValidWindows: 1, requireHalfFullBins: false)
            case "malik-v1": rule = .malikV1
            default: rule = .ltV1
            }
            let res = NightlyVitals.evaluate(sessions: sessions, rr: rr, hr: hrSamples, mask: mask,
                                             rule: rule, quarantinedRRSeconds: quarantined, evidence: SleepEvidence(aux))
            let a = res.audit
            return [
                "hrvMs": nn(res.hrvMs),
                "hrvReason": res.hrvReason.rawValue,
                "rhrLow5": nn(res.rhrLow5),
                "rhrLow30": nn(res.rhrLow30),
                "rhrReason": res.rhrReason.rawValue,
                "audit": [
                    "ruleId": a.ruleId,
                    "ruleVersion": a.ruleVersion,
                    "rrScale": a.rrScale,
                    "beatsIn": a.beatsIn,
                    "beatsUsed": a.beatsUsed,
                    "affectedOriginals": a.affectedOriginals,
                    "artefactFraction": a.artefactFraction,
                    "nEctopic": a.nEctopic,
                    "nMissed": a.nMissed,
                    "nExtra": a.nExtra,
                    "nLongShort": a.nLongShort,
                    "nRangeRejected": a.nRangeRejected,
                    "nHardwareGated": a.nHardwareGated,
                    "nHrRrMismatch": a.nHrRrMismatch,
                    "nFillRejected": a.nFillRejected,
                    "windowsValid": a.windowsValid,
                    "windowsTotal": a.windowsTotal,
                    "gatedSeconds": a.gatedSeconds,
                    "maskCoverage": a.maskCoverage,
                    "bit7ClearSeconds": a.bit7ClearSeconds,
                    "wristOffSeconds": a.wristOffSeconds,
                    "opticalMarker128Seconds": a.opticalMarker128Seconds,
                    "opticalInconsistentSeconds": a.opticalInconsistentSeconds,
                    "notOnWristSeconds": a.notOnWristSeconds,
                    "jitterR1": nn(a.jitterR1),
                    "rrHrRatio": nn(a.rrHrRatio),
                ],
            ]
        default:
            fatalError("Unknown hrv_rhr kind: \(kind)")
        }
    }

    // MARK: - W5.5 Deterministic Falsifier Oracles (E01-E16)

    static func dense(_ a: Int, _ b: Int, _ bpm: Int) -> [[Int]] {
        guard a <= b else { return [] }
        return (a...b).map { [$0, bpm] }
    }

    static func evDict(_ map: [Int: [Any]]) -> [String: [Any]] {
        var out: [String: [Any]] = [:]
        for (k, v) in map { out[String(k)] = v }
        return out
    }

    static func parseEvidence(_ any: Any?) -> [Int: StrainScorer.HrValidityEvidence]? {
        guard let raw = any as? [String: [Any]], !raw.isEmpty else { return nil }
        var out: [Int: StrainScorer.HrValidityEvidence] = [:]
        for (k, arr) in raw {
            guard let ts = Int(k), arr.count >= 5 else { continue }
            func optInt(_ i: Int) -> Int? { (arr[i] as? NSNumber).map(\.intValue) }
            let corrupt = (arr[4] as? Bool) ?? false
            out[ts] = StrainScorer.HrValidityEvidence(
                hrQualityFlags: optInt(0),
                opticalBaselineA: optInt(1),
                opticalBaselineB: optInt(2),
                sleepStateRawByte: optInt(3),
                corruptOrAmbiguous: corrupt
            )
        }
        return out
    }

    static func strainCase(
        id: String,
        hr: [[Int]],
        window: [Int]? = nil,
        maxHr: Double? = 180.0,
        restingHr: Double = 60.0,
        counted: Bool = false,
        spans: [[Int]] = [],
        strengthLoad: Double = 0.0,
        validity: String = "report",
        zoneScheme: String = "hrr50",
        evidence: [String: [Any]]? = nil
    ) -> [String: Any] {
        [
            "id": id,
            "hr": hr,
            "window": window ?? NSNull(),
            "maxHr": maxHr ?? NSNull(),
            "restingHr": restingHr,
            "counted": counted,
            "spans": spans,
            "strengthLoad": strengthLoad,
            "validity": validity,
            "zoneScheme": zoneScheme,
            "evidence": evidence ?? NSNull(),
        ]
    }

    static func w55StrainCases() -> [[String: Any]] {
        var out: [[String: Any]] = []
        // E01: Dense 1 Hz + quiet control (0.0, not nil)
        out.append(strainCase(id: "E01_dense_1hz", hr: dense(0, 599, 132), window: [0, 600]))
        out.append(strainCase(id: "E01_quiet_control", hr: dense(0, 599, 60), window: [0, 600]))
        // E02: Sparse 30 s 21 samples (accepted) vs 20 samples over 570 s (refused)
        out.append(strainCase(id: "E02_sparse_21_accepted", hr: (0...20).map { [$0 * 30, 132] }, window: [0, 630]))
        out.append(strainCase(id: "E02_sparse_20_refused", hr: (0..<20).map { [$0 * 30, 132] }, window: [0, 600]))
        // E03: 121 s dropout gap (0 credit) vs 120 s boundary (120 s credit)
        out.append(strainCase(id: "E03_gap_121s", hr: dense(0, 299, 132) + dense(420, 719, 132), window: [0, 720]))
        out.append(strainCase(id: "E03_gap_120s", hr: dense(0, 299, 132) + dense(419, 718, 132), window: [0, 720]))
        // E04: R18 startup zero at t=0 under .enforce
        let e04Base: [[Int]] = [[0, 0]] + (1...20).map { [$0 * 30, 132] }
        out.append(strainCase(id: "E04_startup_zero_refused", hr: e04Base, window: [0, 660], validity: "enforce"))
        out.append(strainCase(id: "E04_startup_zero_positive", hr: e04Base + [[630, 132]], window: [0, 660], validity: "enforce"))
        // E05: Invalid reserve (HRmax <= RHR) even with strengthLoad > 0
        out.append(strainCase(id: "E05_invalid_reserve_eq", hr: dense(0, 599, 132), window: [0, 600], maxHr: 60.0, restingHr: 60.0, strengthLoad: 10.0))
        out.append(strainCase(id: "E05_invalid_reserve_lt", hr: dense(0, 599, 132), window: [0, 600], maxHr: 59.0, restingHr: 60.0))
        // E06: Low-intensity workout span gate (180 s / 0 s / 600 s)
        out.append(strainCase(id: "E06_workout_span_180s", hr: dense(0, 599, 108), window: [0, 600], spans: [[120, 300]]))
        out.append(strainCase(id: "E06_no_workout_0s", hr: dense(0, 599, 108), window: [0, 600], spans: []))
        out.append(strainCase(id: "E06_whole_workout_600s", hr: dense(0, 599, 108), window: [0, 600], counted: true))
        // E07: R18 validity gating (.report vs .enforce, fail-open missing aux vs corrupt barrier)
        var e07Ev: [Int: [Any]] = [:]
        for t in 0...600 { e07Ev[t] = [0x80, 101, 111, 0x00, false] }
        e07Ev[100] = [0x00, 101, 111, 0x00, false]
        e07Ev[200] = [0x00, 0, 0, 0x00, false]
        e07Ev[300] = [0x80, 101, 111, 0x01, false]
        e07Ev.removeValue(forKey: 400)
        e07Ev[500] = [0x80, 0, 128, 0x00, false]
        out.append(strainCase(id: "E07_r18_report_failopen", hr: dense(0, 600, 132), window: [0, 601], validity: "report", evidence: evDict(e07Ev)))
        out.append(strainCase(id: "E07_r18_enforce_failopen", hr: dense(0, 600, 132), window: [0, 601], validity: "enforce", evidence: evDict(e07Ev)))
        var e07Corrupt = e07Ev
        e07Corrupt[400] = [NSNull(), NSNull(), NSNull(), NSNull(), true]
        out.append(strainCase(id: "E07_r18_enforce_corrupt", hr: dense(0, 600, 132), window: [0, 601], validity: "enforce", evidence: evDict(e07Corrupt)))
        // E08: DST 23h spring-forward NY 2025-03-09 [1741496400, 1741579200) + outside sentinels
        let sSpring = 1_741_496_400, eSpring = 1_741_579_200
        let hrSpring = [[sSpring - 1, 220]] + (0..<1380).map { [sSpring + $0 * 60, 132] } + [[eSpring, 220]]
        out.append(strainCase(id: "E08_dst_23h_spring", hr: hrSpring, window: [sSpring, eSpring]))
        // E09: DST 25h fall-back NY 2025-11-02 [1762056000, 1762146000) + outside sentinels
        let sFall = 1_762_056_000, eFall = 1_762_146_000
        let hrFall = [[sFall - 1, 220]] + (0..<1500).map { [sFall + $0 * 60, 132] } + [[eFall, 220]]
        out.append(strainCase(id: "E09_dst_25h_fall", hr: hrFall, window: [sFall, eFall]))
        // E10: Overlapping + clipped workout spans (exact 270 s priced)
        out.append(strainCase(id: "E10_overlap_spans", hr: dense(0, 599, 108), window: [0, 600],
                              spans: [[-30, 30], [60, 180], [120, 240], [420, 480]]))
        // E11: 50% vs 49.9% lowCoverage boundary + empty-evidence control
        out.append(strainCase(id: "E11_cov_50pct_false", hr: dense(0, 299, 132) + dense(898, 1197, 132), window: [0, 1200]))
        out.append(strainCase(id: "E11_cov_49pct_true", hr: dense(0, 299, 132) + dense(899, 1198, 132), window: [0, 1200]))
        out.append(strainCase(id: "E11_empty_evidence", hr: [], window: [0, 600]))
        // E15: %HRR zones (.hrr40 Karvonen + fractional edge 108.6 + .hrr50 comparison)
        let e15Hr = [107, 108, 131, 132, 144, 156, 168, 180].enumerated().map { [$0.offset * 10, $0.element] }
        out.append(strainCase(id: "E15_zones_hrr40", hr: e15Hr, window: [0, 80], maxHr: 180.0, restingHr: 60.0, counted: true, zoneScheme: "hrr40"))
        out.append(strainCase(id: "E15_zones_hrr50", hr: e15Hr, window: [0, 80], maxHr: 180.0, restingHr: 60.0, counted: true, zoneScheme: "hrr50"))
        let e15Frac = [[0, 108], [10, 109]]
        out.append(strainCase(id: "E15_zones_fractional_edge", hr: e15Frac, window: [0, 20], maxHr: 181.5, restingHr: 60.0, counted: true, zoneScheme: "hrr40"))
        return out
    }

    static func runW55StrainOracle(_ a: [String: Any]) -> Any {
        let samples = hr(a["hr"])
        let winArr = a["window"] as? [Int]
        let window: Range<Int>? = (winArr != nil && winArr!.count == 2) ? (winArr![0]..<winArr![1]) : nil
        let maxHr = (a["maxHr"] as? NSNumber)?.doubleValue
        let restingHr = (a["restingHr"] as? NSNumber)?.doubleValue ?? StrainScorer.defaultRestingHR
        let counted = (a["counted"] as? Bool) ?? false
        let spans = (a["spans"] as? [[Int]] ?? []).compactMap { p -> Range<Int>? in
            p.count == 2 && p[0] < p[1] ? (p[0]..<p[1]) : nil
        }
        let lowIntensity: StrainScorer.LowIntensity = counted ? .counted : .countedIn(spans)
        let strengthLoad = (a["strengthLoad"] as? NSNumber)?.doubleValue ?? 0.0
        let validity = StrainScorer.Validity(rawValue: a["validity"] as? String ?? "report") ?? .report
        let scheme = StrainScorer.ZoneScheme(rawValue: a["zoneScheme"] as? String ?? "hrr50") ?? .hrr50
        let ev = parseEvidence(a["evidence"])
        let r = StrainScorer.score(
            samples,
            window: window,
            maxHR: maxHr,
            maxHRSource: maxHr != nil ? "provided" : "default",
            restingHR: restingHr,
            restingHRSource: "daily",
            lowIntensity: lowIntensity,
            strengthLoad: strengthLoad,
            validity: validity,
            zoneScheme: scheme,
            validityEvidence: ev
        )
        return [
            "recipeId": r.recipeId,
            "value": nn(r.value),
            "refusal": nn(r.refusal?.rawValue),
            "load": nn(r.load),
            "samplesTotal": r.samplesTotal,
            "samplesDistinct": r.samplesDistinct,
            "samplesUsed": r.samplesUsed,
            "rejectedKnown": r.rejectedKnown,
            "excludedUnknown": r.excludedUnknown,
            "ungatedSamples": r.ungatedSamples,
            "rejected": r.rejected,
            "uncountedLowIntensity": r.uncountedLowIntensity,
            "creditedSeconds": r.creditedSeconds,
            "coveredSeconds": r.coveredSeconds,
            "windowSeconds": r.windowSeconds,
            "gapCount": r.gapCount,
            "uncreditedGapSeconds": r.uncreditedGapSeconds,
            "coverage": nn(r.coverage),
            "lowCoverage": r.lowCoverage,
            "zoneScheme": r.zoneScheme,
            "zoneSeconds": nn(r.zoneSeconds),
        ] as [String: Any]
    }

    static func w55SustainedPeakCases() -> [[String: Any]] {
        var spikeBase = (0..<20).map { [$0, 145] }
        spikeBase[5] = [5, 220]
        spikeBase[12] = [12, 220]
        spikeBase[13] = [13, 220]
        var plateau = (0..<20).map { [$0, 145] }
        for t in 7...11 { plateau[t] = [t, 169] }
        return [
            ["id": "E14_spikes_rejected", "hr": spikeBase],
            ["id": "E14_plateau_169", "hr": plateau],
            ["id": "E14_duplicate_ts_nil", "hr": [[100, 220], [100, 220], [100, 220], [100, 220], [100, 220]]],
            ["id": "E14_gap_15s_ok", "hr": (0..<5).map { [$0 * 15, 169] }],
            ["id": "E14_gap_16s_nil", "hr": (0..<5).map { [$0 * 16, 169] }],
            ["id": "E14_sparse_30s_nil", "hr": (0..<10).map { [$0 * 30, 170] }],
            ["id": "E14_out_of_range_breaks_run", "hr": [[0, 180], [1, 180], [2, 0], [3, 180], [4, 180], [5, 180]]],
            ["id": "E14_tie_longest_span_earliest_end",
             "hr": [[0, 170], [1, 170], [2, 170], [3, 170], [4, 170],
                    [100, 170], [110, 170], [120, 170], [130, 170], [140, 170]]],
        ]
    }

    static func runW55SustainedPeakOracle(_ a: [String: Any]) -> Any {
        guard let d = StrainScorer.sustainedPeakDetail(hr(a["hr"])) else { return NSNull() }
        return ["bpm": d.bpm, "span": d.span, "endTs": d.endTs]
    }

    static func w55Strict60Cases() -> [[String: Any]] {
        let tMid = 1_762_041_580
        func baseSamples(postWinBpm: [Int] = [119, 119, 119, 119, 119, 120, 121, 121, 121, 121, 121]) -> [[Int]] {
            var s: [[Int]] = []
            for dt in (-150)...(-1) {
                s.append([tMid + dt, dt == -2 ? 220 : 160])
            }
            for dt in 0...54 {
                s.append([tMid + dt, dt == 54 ? 230 : 130])
            }
            for (k, bpm) in postWinBpm.enumerated() {
                s.append([tMid + 55 + k, bpm])
            }
            s.append([tMid + 66, 230])
            return s
        }
        func makeCase(
            id: String,
            hr: [[Int]],
            isAuth: Bool = true,
            resumedAt: Int? = nil,
            contact: Bool = true,
            evidence: [String: [Any]]? = nil
        ) -> [String: Any] {
            [
                "id": id,
                "hr": hr,
                "workoutStart": tMid - 300,
                "cessationTs": tMid,
                "maxHr": 180.0,
                "isAuthoritativeCessation": isAuth,
                "resumedAtTs": resumedAt ?? NSNull(),
                "hasContinuousContact": contact,
                "evidence": evidence ?? NSNull(),
            ]
        }

        let clean = baseSamples()
        let dropped = clean.filter { let dt = $0[0] - tMid; return !(dt >= 20 && dt <= 30) }
        let dup60 = clean.filter { let dt = $0[0] - tMid; return !(dt >= 55 && dt <= 65) }
            + [[tMid + 60, 120], [tMid + 60, 120], [tMid + 60, 120]]
        let preDip = clean.map { $0[0] == tMid - 80 ? [$0[0], 120] : $0 }
        let sparse30 = stride(from: -180, through: 90, by: 30).map { [tMid + $0, $0 < 0 ? 160 : 120] }
        let negClean = baseSamples(postWinBpm: Array(repeating: 165, count: 11))
        let zeroClean = baseSamples(postWinBpm: Array(repeating: 160, count: 11))
        let r18Invalid = evDict([tMid + 20: [0x00, 100, 100, 0x00, false]])
        let compactHrr = [170, 180, 190, 200, 210, 220, 230, 240, 250, 260, 270, 275, 280, 285, 290]
            .map { [$0, 160] } + [300, 310, 320, 330, 340, 350].map { [$0, 130] }
            + [[355, 159], [359, 160], [360, 161], [365, 162]]
        func compactHrrCase(id: String, hr: [[Int]], resume: Int? = nil, refusal: String? = nil) -> [String: Any] {
            ["id": id, "hr": hr, "workoutStart": 150, "cessationTs": 300, "maxHr": 180.0,
             "isAuthoritativeCessation": true, "resumedAtTs": resume as Any? ?? NSNull(),
             "hasContinuousContact": true, "evidence": NSNull(), "refusalReason": refusal as Any? ?? NSNull()]
        }

        return [
            makeCase(id: "E12_clean_midnight_plus40", hr: clean),
            makeCase(id: "E13_clean_true_zero", hr: zeroClean),
            makeCase(id: "E13_clean_negative_minus5", hr: negClean),
            makeCase(id: "E13_resume_at_66_allowed", hr: clean, resumedAt: tMid + 66),
            makeCase(id: "E13_contact_loss_veto", hr: clean, contact: false),
            makeCase(id: "E13_gap_11s_veto", hr: dropped),
            makeCase(id: "E13_resume_at_60_veto", hr: clean, resumedAt: tMid + 60),
            makeCase(id: "E13_resume_at_65_veto", hr: clean, resumedAt: tMid + 65),
            makeCase(id: "E13_three_duplicates_at_60_veto", hr: dup60),
            makeCase(id: "E13_pre_end_dip_veto", hr: preDip),
            makeCase(id: "E13_non_authoritative_csv_veto", hr: clean, isAuth: false),
            makeCase(id: "E13_sparse_30s_veto", hr: sparse30),
            makeCase(id: "E13_r18_invalid_in_chain_veto", hr: clean, evidence: r18Invalid),
            compactHrrCase(id: "E13_exact_chain_half_bpm", hr: compactHrr),
            compactHrrCase(id: "E13_exact_gap_11s_veto", hr: compactHrr.map { $0[0] == 320 ? [321, $0[1]] : $0 },
                           refusal: "discontinuousTrace"),
            compactHrrCase(id: "E13_duplicates_only_two_distinct", hr: compactHrr.filter { ![359, 365].contains($0[0]) }
                + [[360, 161], [360, 161], [370, 130]], refusal: "insufficientMedianSupport"),
            compactHrrCase(id: "E13_resume_at_61_veto", hr: compactHrr, resume: 361, refusal: "resumedActivity"),
            compactHrrCase(id: "E13_invalid_between_anchor_and_stop", hr: compactHrr + [[291, 0], [295, 160]],
                           refusal: "discontinuousTrace"),
        ]
    }

    static func runW55Strict60Oracle(_ a: [String: Any]) -> Any {
        guard let res = HeartRateRecovery.calculateStrict60(
            samples: hr(a["hr"]),
            workoutStart: a["workoutStart"] as! Int,
            cessationTs: a["cessationTs"] as! Int,
            maxHR: (a["maxHr"] as! NSNumber).doubleValue,
            isAuthoritativeCessation: (a["isAuthoritativeCessation"] as? Bool) ?? true,
            resumedAtTs: (a["resumedAtTs"] as? NSNumber)?.intValue,
            hasContinuousContact: (a["hasContinuousContact"] as? Bool) ?? true,
            validityEvidence: parseEvidence(a["evidence"])
        ) else { return NSNull() }
        return [
            "endHr": res.endHR,
            "post60MedianHr": res.post60MedianHR,
            "hrr60Bpm": res.hrr60Bpm,
            "supportCount": res.supportCount,
        ]
    }

    static func w55WorkoutTrimCases() -> [[String: Any]] {
        var clean: [[Int]] = []
        for t in 0..<200 {
            let bpm: Int
            if t == 10 || t == 11 { bpm = 220 }
            else if t >= 40 && t <= 160 { bpm = 145 }
            else { bpm = 80 }
            clean.append([t, bpm])
        }
        let missingMargin = clean.filter { !($0[0] >= 25 && $0[0] <= 39) }
        let neverElevated = (0..<200).map { [$0, 78] }
        let allElevated = (0..<100).map { [$0, 145] }
        var invalidInMargin = clean
        invalidInMargin[20] = [20, 0]
        return [
            ["id": "E16_clean_trim", "hr": clean, "start": 0, "end": 200, "restingHr": 60.0],
            ["id": "E16_missing_margin_fails_closed", "hr": missingMargin, "start": 0, "end": 200, "restingHr": 60.0],
            ["id": "E16_invalid_rhr_fails_closed", "hr": clean, "start": 0, "end": 200, "restingHr": 0.0],
            ["id": "E16_never_elevated_fails_closed", "hr": neverElevated, "start": 0, "end": 200, "restingHr": 60.0],
            ["id": "E16_all_elevated_untrimmed", "hr": allElevated, "start": 0, "end": 100, "restingHr": 60.0],
            ["id": "E16_invalid_sample_in_margin_fails_closed", "hr": invalidInMargin, "start": 0, "end": 200, "restingHr": 60.0],
            ["id": "E16_empty", "hr": [[Int]](), "start": 0, "end": 80, "restingHr": 60.0],
            ["id": "E16_all_invalid", "hr": [[0, 0], [10, 251], [20, 29]], "start": 0, "end": 80, "restingHr": 60.0],
            ["id": "E16_short_bout", "hr": [[0, 80], [10, 150], [20, 150], [30, 150], [31, 80]],
             "start": 0, "end": 40, "restingHr": 60.0],
        ]
    }

    static func runW55WorkoutTrimOracle(_ a: [String: Any]) -> Any {
        let r = WorkoutTrim.trim(
            hr: hr(a["hr"]),
            window: (a["start"] as! Int)..<(a["end"] as! Int),
            restingHR: (a["restingHr"] as! NSNumber).doubleValue
        )
        return ["start": r.start, "end": r.end, "trimmed": r.trimmed]
    }

    // MARK: - W5.4 Charge Provenance & Shadow Challenger Oracle Helpers (#68)

    static func runW54ChargeModelOracle(_ i: [String: Any]) -> Any {
        func parseBase(_ raw: Any?) -> TermBaseline? {
            guard let d = raw as? [String: Any] else { return nil }
            let stWire = d["status"] as? String ?? "calibrating"
            let st: BaselineStatusCode = {
                switch stWire {
                case "provisional": return .provisional
                case "trusted": return .trusted
                case "stale": return .stale
                default: return .calibrating
                }
            }()
            let dom: BaselineDomain = (d["domain"] as? String) == "ln" ? .lnMs : .linear
            return TermBaseline(
                mean: (d["mean"] as! NSNumber).doubleValue,
                spread: (d["spread"] as! NSNumber).doubleValue,
                nValid: (d["nValid"] as! NSNumber).intValue,
                nightsSinceUpdate: (d["nightsSinceUpdate"] as? NSNumber)?.intValue ?? 0,
                status: st,
                domain: dom
            )
        }
        let inputs = ChargeInputs(
            hrvMs: (i["hrvMs"] as? NSNumber)?.doubleValue,
            rhrBpm: (i["rhrBpm"] as? NSNumber)?.doubleValue,
            respBpm: (i["respBpm"] as? NSNumber)?.doubleValue,
            restQuality: (i["restQuality"] as? NSNumber)?.doubleValue,
            skinTempDevC: (i["skinTempDevC"] as? NSNumber)?.doubleValue,
            hrvBaseline: parseBase(i["hrvBaseline"]),
            rhrBaseline: parseBase(i["rhrBaseline"]),
            respBaseline: parseBase(i["respBaseline"]),
            respEstimated: (i["respEstimated"] as? Bool) ?? false,
            respRrCoverageFailed: (i["respRrCoverageFailed"] as? Bool) ?? false
        )
        let r = ChargeModel.score(inputs: inputs, constants: .v1)
        let sens = ChargeModel.sensitivity(inputs: inputs, constants: .v1)
        var sensDict: [String: Any] = [:]
        for tid in ChargeModel.termOrder {
            let s = sens[tid]!
            sensDict[tid] = [
                "plus1Sigma": s.plus1Sigma as Any? ?? NSNull(),
                "minus1Sigma": s.minus1Sigma as Any? ?? NSNull(),
                "plusReason": s.plusReason as Any? ?? NSNull(),
                "minusReason": s.minusReason as Any? ?? NSNull(),
            ]
        }
        return [
            "status": r.status.rawValue,
            "scoreRaw": r.scoreRaw as Any? ?? NSNull(),
            "preCapRaw": r.preCapRaw as Any? ?? NSNull(),
            "displayInt": r.displayInt as Any? ?? NSNull(),
            "band": r.band as Any? ?? NSNull(),
            "compositeZ": r.compositeZ as Any? ?? NSNull(),
            "totalWeight": r.totalWeight as Any? ?? NSNull(),
            "discordancePredicate": r.discordancePredicate,
            "discordanceCapApplied": r.discordanceCapApplied,
            "fingerprint": ChargeModelConstants.v1.fingerprint,
            "sensitivity": sensDict,
        ]
    }

    static func runW54LnRmssd7v60Oracle(_ i: [String: Any]) -> Any {
        let nights = (i["priorNights"] as! [[String: Any]]).map { o in
            ChallengerNightInput(
                day: o["day"] as! String,
                hrvMs: (o["hrvMs"] as? NSNumber)?.doubleValue,
                isFever: (o["isFever"] as? Bool) ?? false
            )
        }
        let r = ChargeChallengers.lnRmssd7v60(day: i["day"] as! String, priorNights: nights)
        return [
            "available": r.available,
            "reason": r.reason as Any? ?? NSNull(),
            "n7": r.n7,
            "n60": r.n60,
            "m7": r.m7 as Any? ?? NSNull(),
            "m60": r.m60 as Any? ?? NSNull(),
            "sd60": r.sd60 as Any? ?? NSNull(),
            "lowerEdge": r.lowerEdge as Any? ?? NSNull(),
            "upperEdge": r.upperEdge as Any? ?? NSNull(),
            "z": r.z as Any? ?? NSNull(),
            "band": r.band?.wire as Any? ?? NSNull(),
        ]
    }

    static func runW54MadDeadzoneOracle(_ i: [String: Any]) -> Any {
        let nights = (i["priorNights"] as! [[String: Any]]).map { o in
            ChallengerNightInput(
                day: o["day"] as! String,
                hrvMs: (o["hrvMs"] as? NSNumber)?.doubleValue,
                rhrBpm: (o["rhrBpm"] as? NSNumber)?.doubleValue,
                respBpm: (o["respBpm"] as? NSNumber)?.doubleValue,
                isFever: (o["isFever"] as? Bool) ?? false
            )
        }
        let to = i["today"] as! [String: Any]
        let today = ChallengerTodayInput(
            hrvMs: (to["hrvMs"] as? NSNumber)?.doubleValue,
            rhrBpm: (to["rhrBpm"] as? NSNumber)?.doubleValue,
            respBpm: (to["respBpm"] as? NSNumber)?.doubleValue,
            restQuality: (to["restQuality"] as? NSNumber)?.doubleValue,
            skinTempDevC: (to["skinTempDevC"] as? NSNumber)?.doubleValue
        )
        let r = ChargeChallengers.madDeadzone(day: i["day"] as! String, priorNights: nights, today: today)
        return [
            "available": r.available,
            "reason": r.reason as Any? ?? NSNull(),
            "nHrv": r.nHrv,
            "nRhr": r.nRhr,
            "nResp": r.nResp,
            "hrvMedian": r.hrvMedian as Any? ?? NSNull(),
            "hrvMad": r.hrvMad as Any? ?? NSNull(),
            "hrvSigma": r.hrvSigma as Any? ?? NSNull(),
            "rawHrvZ": r.rawHrvZ as Any? ?? NSNull(),
            "dzHrvZ": r.dzHrvZ as Any? ?? NSNull(),
            "compositeZ": r.compositeZ as Any? ?? NSNull(),
            "shadowScore": r.shadowScore as Any? ?? NSNull(),
            "displayInt": r.displayInt as Any? ?? NSNull(),
            "band": r.band as Any? ?? NSNull(),
            "discordanceCapApplied": r.discordanceCapApplied,
        ]
    }

    /// The first place two JSON values disagree, numbers to a relative 1e-9; nil when they agree.
    static func differ(_ expected: Any, _ actual: Any, _ path: String) -> String? {
        switch (expected, actual) {
        case (is NSNull, is NSNull): return nil
        case (let e as NSNumber, let a as NSNumber):
            if CFGetTypeID(e) == CFBooleanGetTypeID() || CFGetTypeID(a) == CFBooleanGetTypeID() {
                return e.boolValue == a.boolValue ? nil : "\(path): expected \(e), got \(a)"
            }
            let x = e.doubleValue, y = a.doubleValue
            return abs(x - y) <= 1e-9 * max(1, abs(x)) ? nil : "\(path): expected \(x), got \(y)"
        case (let e as String, let a as String): return e == a ? nil : "\(path): expected \(e), got \(a)"
        case (let e as [Any], let a as [Any]):
            guard e.count == a.count else { return "\(path): expected \(e.count) items, got \(a.count)" }
            for (k, pair) in zip(e, a).enumerated() { if let d = differ(pair.0, pair.1, "\(path)[\(k)]") { return d } }
            return nil
        case (let e as [String: Any], let a as [String: Any]):
            guard Set(e.keys) == Set(a.keys) else { return "\(path): keys differ" }
            for (k, v) in e { if let d = differ(v, a[k]!, "\(path).\(k)") { return d } }
            return nil
        default: return "\(path): expected \(expected), got \(actual)"
        }
    }

    func testEveryOracleMatchesTheSwiftCode() throws {
        let write = ProcessInfo.processInfo.environment["NOOP_WRITE_PARITY"] == "1"
        try FileManager.default.createDirectory(at: Self.dir, withIntermediateDirectories: true)
        for oracle in Self.oracles {
            let url = Self.dir.appendingPathComponent("\(oracle.name).json")
            if write {
                let cases = oracle.inputs.map { ["input": $0, "output": oracle.run($0)] }
                let data = try JSONSerialization.data(withJSONObject: ["function": oracle.name, "cases": cases],
                                                      options: [.prettyPrinted, .sortedKeys])
                try data.write(to: url)
                continue
            }
            let data = try Data(contentsOf: url)
            let file = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
            let cases = try XCTUnwrap(file["cases"] as? [[String: Any]])
            XCTAssertEqual(cases.count, oracle.inputs.count, oracle.name)
            for (i, c) in cases.enumerated() {
                let input = try XCTUnwrap(c["input"] as? [String: Any])
                // Through JSON on both sides, then compared as values: a number read back from the file can be
                // spelled differently from the one just computed (89.05 against 89.049999999999997).
                let actualData = try JSONSerialization.data(withJSONObject: ["v": oracle.run(input)])
                let actual = try XCTUnwrap(JSONSerialization.jsonObject(with: actualData) as? [String: Any])["v"]
                if let diff = Self.differ(Self.nn(c["output"] ?? nil), actual ?? NSNull(), "") {
                    XCTFail("\(oracle.name) case \(i): Swift no longer gives the committed answer: \(diff)")
                }
            }
        }
    }
}
