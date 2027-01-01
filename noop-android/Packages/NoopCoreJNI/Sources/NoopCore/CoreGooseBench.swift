#if NOOP_BENCH
import Foundation
import GooseBiohack
import StrandCore
import WhoopStore

/// `goose.benchSnapshot` (R6-02a): the honest-floor latency bench for the five `GooseAppState` screens (R6 §2.4).
/// It builds each screen's snapshot from a deterministic demo-scale scenario (20 compounds × 21 days of doses, 90 days of
/// journal and biometrics) through the real `GooseBiohack` engines, encodes it the way R6-02b will send it, and reports
/// the Swift compute and encode time. Read-only: no store, no `CoreDefaults`, no ambient zone (UTC throughout).
///
/// Args: `{"screen": "today|substances|doseDetail|foodDay|trends", "encoding": "json|base64_f32", "cold": Bool, "bump": Int}`.
/// Warm reuses the process's cached scenario inputs; cold rebuilds them (seed `bump`) before the snapshot, the
/// "data bump" case. Either way the snapshot itself is recomputed: nothing is memoised.
/// Answer: `{"screen","encoding","computeNs","encodeNs","bytes","phasesNs":{…},"snapshot":<payload>}`.
/// Compiled only into bench builds (`NOOP_BENCH=1`, see Package.swift): production libNoopCore.so has no bench op.
enum CoreGooseBench {
    static let screens = ["today", "substances", "doseDetail", "foodDay", "trends"]
    static let samples = 512
    static let channels = 12

    static func run(_ argsJSON: String) -> String {
        let args = (try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]) ?? [:]
        let screen = args["screen"] as? String ?? ""
        let encoding = args["encoding"] as? String ?? "json"
        guard screens.contains(screen), encoding == "json" || encoding == "base64_f32" else {
            return #"{"error":"invalid arguments"}"#
        }
        let cold = args["cold"] as? Bool ?? false
        let bump = (args["bump"] as? NSNumber)?.uint64Value ?? 1
        do {
            var phases = Phases()
            let t0 = DispatchTime.now().uptimeNanoseconds
            let scenario = if cold { try phases.time("scenario") { try Scenario(seed: 0x6007_5E ^ bump) } } else { try Scenario.shared() }
            let snapshot: any Encodable
            switch screen {
            case "today": snapshot = try today(scenario, &phases)
            case "substances": snapshot = try substances(scenario, &phases)
            case "doseDetail": snapshot = try doseDetail(scenario, &phases)
            case "foodDay": snapshot = try foodDay(scenario, &phases)
            default: snapshot = try trends(scenario, &phases)
            }
            let t1 = DispatchTime.now().uptimeNanoseconds
            let encoder = JSONEncoder()
            encoder.userInfo[F32.base64Key] = encoding == "base64_f32"
            let payload = String(decoding: try encoder.encode(snapshot), as: UTF8.self)
            let t2 = DispatchTime.now().uptimeNanoseconds
            return #"{"screen":"\#(screen)","encoding":"\#(encoding)","cold":\#(cold),"computeNs":\#(t1 - t0),"#
                + #""encodeNs":\#(t2 - t1),"bytes":\#(payload.utf8.count),"phasesNs":\#(phases.json),"snapshot":"#
                + payload + "}"
        } catch {
            return CoreRead.json(["error": "\(error)"])
        }
    }

    // MARK: - Wire

    /// A sample array: JSON numbers, or base64 of little-endian `Float32` (the §2.4 fallback encoding).
    struct F32: Encodable {
        static let base64Key = CodingUserInfoKey(rawValue: "goose.f32.base64")!
        var values: [Float]
        init(_ values: [Float]) { self.values = values }
        init(_ values: [Double]) { self.values = values.map(Float.init) }

        func encode(to encoder: Encoder) throws {
            var c = encoder.singleValueContainer()
            if encoder.userInfo[Self.base64Key] as? Bool == true {
                var bytes = [UInt8](repeating: 0, count: values.count * 4)
                for (i, v) in values.enumerated() {
                    let b = v.bitPattern.littleEndian
                    bytes[i * 4] = UInt8(truncatingIfNeeded: b)
                    bytes[i * 4 + 1] = UInt8(truncatingIfNeeded: b >> 8)
                    bytes[i * 4 + 2] = UInt8(truncatingIfNeeded: b >> 16)
                    bytes[i * 4 + 3] = UInt8(truncatingIfNeeded: b >> 24)
                }
                try c.encode(Data(bytes).base64EncodedString())
            } else {
                try c.encode(values)
            }
        }
    }

    struct Phases {
        var ns: [(String, UInt64)] = []
        mutating func time<T>(_ name: String, _ body: () throws -> T) rethrows -> T {
            let start = DispatchTime.now().uptimeNanoseconds
            defer { ns.append((name, DispatchTime.now().uptimeNanoseconds - start)) }
            return try body()
        }
        var json: String { "{" + ns.map { #""\#($0.0)":\#($0.1)"# }.joined(separator: ",") + "}" }
    }

    // MARK: - Scenario (DemoPkScenarios scale: 20 compounds × 21 days)

    struct Scenario: Sendable {
        static let day: Int64 = 86_400
        static let defaultScenario = Result<Scenario, any Error> { try Scenario(seed: 0x6007_5E) }
        static func shared() throws -> Scenario { try defaultScenario.get() }

        let now: Int64
        let todayStart: Int64
        let windowStart: Int64
        let specs: [PkCompoundSpec]
        let channelSpecs: [PkCompoundSpec]
        let doses: [String: [PkDoseInput]]
        let schedules: [(PkCompoundSpec, DoseSchedule)]
        let meals: [Int64]
        let bedtime: Int64
        let journalStart: PkLocalDate
        let hrv: [Int], rhr: [Int], sleep: [Int]
        let behaviours: [String: [Bool?]]
        let food: [FoodLogEntry]

        init(seed: UInt64) throws {
            var rng = SplitMix(seed)
            let today = PkLocalDate(year: 2026, month: 11, day: 20)!
            todayStart = today.epochDay * Self.day
            now = todayStart + 14 * 3_600 + 1_234
            windowStart = todayStart - 20 * Self.day
            specs = PkCompoundCatalog.all
            channelSpecs = Array(specs.filter {
                switch $0.model { case .bateman1Comp, .bimodalRelease: true; default: false }
            }.prefix(channels))
            var meals: [Int64] = []
            for d in 0..<21 {
                for hour in [8.0, 12.5, 19.0] { meals.append(windowStart + Int64(d) * Self.day + Int64((hour + rng.next() - 0.5) * 3_600)) }
            }
            self.meals = meals
            var doses: [String: [PkDoseInput]] = [:]
            var schedules: [(PkCompoundSpec, DoseSchedule)] = []
            for (k, spec) in specs.enumerated() {
                let interval = spec.titrationCadence.first?.intervalHours ?? (k % 3 == 0 ? 12 : 24)
                var list: [PkDoseInput] = []
                var t = windowStart + Int64((7 + rng.next() * 3) * 3_600)
                var n = 0
                while t < now {
                    list.append(try PkDoseInput(id: "\(spec.id)-\(n)", compoundId: spec.id, quantity: spec.defaultDose, takenAtEpochSec: t,
                                                route: spec.defaultRoute, formulation: spec.defaultFormulation,
                                                fedState: n % 2 == 0 ? .fed : .fasted, scheduleId: k % 4 == 0 ? "sch-\(spec.id)" : nil))
                    n += 1
                    t += Int64(interval * 3_600) + Int64((rng.next() - 0.5) * 1_800)
                }
                doses[spec.id] = list
                if k % 4 == 0 {
                    let steps = spec.titrationCadence.isEmpty
                        ? [TitrationStep(stepIndex: 0, doseQuantity: spec.defaultDose, intervalHours: interval, durationDays: 28)]
                        : spec.titrationCadence
                    schedules.append((spec, try DoseSchedule(id: "sch-\(spec.id)", compoundId: spec.id, startEpochSec: windowStart,
                                                             steps: steps, route: spec.defaultRoute, formulation: spec.defaultFormulation)))
                }
            }
            self.doses = doses
            self.schedules = schedules
            bedtime = todayStart + 22 * 3_600 + 1_800
            journalStart = today.plusDays(-89)
            var hrv: [Int] = [], rhr: [Int] = [], sleep: [Int] = []
            var behaviours: [String: [Bool?]] = ["caffeine_late": [], "alcohol": [], "magnesium": [], "late_meal": []]
            for d in 0..<90 {
                let late = rng.next() < 0.4, alcohol = rng.next() < 0.2
                hrv.append(Int(62 + 9 * sin(Double(d) / 6) - (alcohol ? 8 : 0) - (late ? 3 : 0) + rng.next() * 6))
                rhr.append(Int(52 + 3 * cos(Double(d) / 9) + (alcohol ? 4 : 0) + rng.next() * 3))
                sleep.append(Int(410 + 40 * sin(Double(d) / 4) - (late ? 25 : 0) + rng.next() * 30))
                behaviours["caffeine_late"]!.append(d % 9 == 4 ? nil : late)
                behaviours["alcohol"]!.append(alcohol)
                behaviours["magnesium"]!.append(d % 2 == 0)
                behaviours["late_meal"]!.append(rng.next() < 0.3)
            }
            (self.hrv, self.rhr, self.sleep, self.behaviours) = (hrv, rhr, sleep, behaviours)
            var food: [FoodLogEntry] = []
            for d in 0..<7 {
                let dayKey = today.plusDays(Int64(d - 6)).description
                for (m, name) in ["oat porridge", "lentil salad", "salmon rice bowl", "cold brew", "apple", "craft ipa"].enumerated() {
                    let at = Int(todayStart + Int64(d - 6) * Self.day) + [28_800, 45_000, 68_400, 36_000, 54_000, 72_000][m]
                    let grams = 150 + rng.next() * 200
                    let totals: [String: Double] = [
                        "energy_kcal": grams * [1.3, 1.1, 1.6, 0.02, 0.5, 0.45][m], "protein_g": grams * [0.05, 0.09, 0.12, 0, 0.003, 0.005][m],
                        "carbs_g": grams * [0.2, 0.15, 0.18, 0, 0.13, 0.04][m], "fat_g": grams * [0.03, 0.02, 0.06, 0, 0.002, 0][m],
                        "fiber_g": grams * [0.04, 0.08, 0.01, 0, 0.024, 0][m], "sodium_mg": grams * [0.1, 2.0, 3.0, 0.05, 0.01, 0.04][m],
                        "alcohol_g": m == 5 ? grams * 0.05 : 0,
                    ]
                    food.append(FoodLogEntry(id: "f\(d)-\(m)", loggedAt: at, day: dayKey, foodId: ["en:oats", "en:lentils", "en:salmon",
                                                                                                    "en:coffee", "en:apple", "en:beer"][m],
                                             name: name, grams: grams, per100g: nil, totals: totals, origin: .search,
                                             createdAt: at, updatedAt: at))
                }
            }
            self.food = food
        }
    }

    struct SplitMix {
        var state: UInt64
        init(_ seed: UInt64) { state = seed }
        mutating func next() -> Double {
            state &+= 0x9E37_79B9_7F4A_7C15
            var z = state
            z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
            z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
            return Double((z ^ (z >> 31)) >> 11) * 0x1p-53
        }
    }

    // MARK: - Shared math

    struct Channel: Encodable {
        let compoundId: String
        let slot: Int
        let weight: Double
        let samples: F32
        let rawCanonicalSamples: F32
    }

    /// One compound's central and total canonical series over `[start, start + 511·step]`, padded or cut to 512.
    static func series(_ spec: PkCompoundSpec, _ s: Scenario, start: Int64, step: Int64) throws -> (PkCurveResult, [Double], [Double]) {
        let curve = try PkEngine.evaluateCurve(compound: spec, doses: s.doses[spec.id] ?? [], startEpochSec: start,
                                               endEpochSec: start + step * Int64(samples - 1), stepSec: step, mealEpochsSec: s.meals)
        var central: [Double] = [], total: [Double] = []
        switch curve {
        case .systemicMass(let c):
            central = c.points.map(\.centralCanonical)
            total = c.points.map(\.totalCanonical)
        case .ethanolBac(let c):
            central = c.points.map(\.zeroOrderGdL)
            total = c.points.map(\.michaelisMentenGdL)
        default: break
        }
        func fit(_ a: [Double]) -> [Double] { a.count >= samples ? Array(a.prefix(samples)) : a + Array(repeating: a.last ?? 0, count: samples - a.count) }
        return (curve, fit(central), fit(total))
    }

    static func channels(_ s: Scenario, start: Int64, step: Int64, _ phases: inout Phases) throws -> ([Channel], [(String, PkCurveResult)]) {
        try phases.time("pkChannels") {
            var out: [Channel] = [], curves: [(String, PkCurveResult)] = []
            for (slot, spec) in s.channelSpecs.enumerated() {
                let (curve, central, total) = try series(spec, s, start: start, step: step)
                let peak = central.max() ?? 0
                out.append(Channel(compoundId: spec.id, slot: slot, weight: peak > 0 ? 1 : 0,
                                   samples: F32(central.map { peak > 0 ? $0 / peak : 0 }), rawCanonicalSamples: F32(total)))
                curves.append((spec.id, curve))
            }
            return (out, curves)
        }
    }

    static func twin(_ s: Scenario, _ phases: inout Phases) throws -> [Float] {
        try phases.time("twinPond") {
            let archive = (0..<s.hrv.count).map { (k: Int) -> ArchiveDayRecord in
                ArchiveDayRecord(civilDateIso: s.journalStart.plusDays(Int64(k)).description, wristValid: k % 7 != 0,
                                 hrvRmssdMs: Double(s.hrv[k]), restingHrBpm: s.rhr[k], sleepMinutes: Double(s.sleep[k]),
                                 dayStrain: Double(s.rhr[k] % 21), hasConfirmedPkDose: k % 2 == 0)
            }
            let ledger = ActivityUnlockLedger.evaluate(archive)
            let snap = try GooseTwinSignalSnapshot(
                monotonicElapsedMs: 60_000, wallEpochSec: s.now, civilDateIso: PkLocalDate(epochSec: s.now, zone: .utc).description,
                localMinuteOfDay: Int((s.now - s.todayStart) / 60), hrvRmssdMs: Double(s.hrv.last!), hrvBaseline7dMs: 60,
                restingHrBpm: s.rhr.last!, rhrBaseline7dBpm: 53, sleepMinutes: Double(s.sleep.last!), dayStrain: 9,
                caffeineActiveNowMg: 80, caffeineAtBedtimeMg: 30, lastMealEpochSec: s.meals.last { $0 < s.now })
            let step = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap)
            let landmarks = GoosePondWorldEngine.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger, activeStackCount: 3), snap)
            let seed = GoosePondWorldEngine.parseVaultSeed("60075e")
            var state = GoosePondWorldEngine.initialState(snap, step.plan, landmarks, vaultSeed: seed)
            for _ in 0..<24 { state = GoosePondWorldEngine.step(state, snap, step.plan, landmarks, vaultSeed: seed) }
            return [state.gooseX, state.gooseY, Float(state.tick), Float(ledger.level)]
        }
    }

    // MARK: - Today

    struct TodaySnapshot: Encodable {
        struct Milestone: Encodable { let kind: String; let epochSec: Int64 }
        struct CheckIn: Encodable { let slotKey: String; let compoundId: String; let dueEpochSec: Int64 }
        let streamWindowStart: Int64
        let sampleStepSec: Int64
        let channels: [Channel]
        let milestones: [Milestone]
        let sleepArc: [Int64]
        let dueCheckIns: [CheckIn]
        let twin: F32
    }

    static func today(_ s: Scenario, _ phases: inout Phases) throws -> TodaySnapshot {
        let step = Scenario.day / Int64(samples - 1)
        let (chans, _) = try channels(s, start: s.todayStart, step: step, &phases)
        let milestones = phases.time("milestones") { () -> [TodaySnapshot.Milestone] in
            var load = [Double](repeating: 0, count: samples)
            for c in chans { for (i, v) in c.samples.values.enumerated() { load[i] += Double(v) } }
            let bedIndex = Int((s.bedtime - s.todayStart) / step)
            let nadir = (bedIndex..<samples).min { load[$0] < load[$1] } ?? bedIndex
            return [.init(kind: "now", epochSec: s.now), .init(kind: "bed", epochSec: s.bedtime),
                    .init(kind: "nadir", epochSec: s.todayStart + Int64(nadir) * step)]
        }
        let checkIns = phases.time("checkIns") {
            s.schedules.flatMap { spec, schedule -> [TodaySnapshot.CheckIn] in
                let interval = Int64((schedule.steps.first?.intervalHours ?? 24) * 3_600)
                var due: [TodaySnapshot.CheckIn] = []
                var t = schedule.startEpochSec
                while t < s.todayStart + Scenario.day {
                    if t >= s.todayStart { due.append(.init(slotKey: "sched:\(schedule.id):slot_\(due.count)", compoundId: spec.id, dueEpochSec: t)) }
                    t += interval
                }
                return due
            }
        }
        return TodaySnapshot(streamWindowStart: s.todayStart, sampleStepSec: step, channels: chans, milestones: milestones,
                             sleepArc: [s.bedtime, s.bedtime + 8 * 3_600], dueCheckIns: checkIns, twin: F32(try twin(s, &phases)))
    }

    // MARK: - Substances

    struct SubstancesSnapshot: Encodable {
        struct Schedule: Encodable { let id: String; let compoundId: String; let plannedDoseEpochs: [Int64]; let forecast: F32 }
        struct OnBoard: Encodable { let compoundId: String; let canonicalNow: Double; let clearBelowEpochSec: Int64? }
        struct Overlap: Encodable { let compoundIds: [String]; let start: Int64; let end: Int64; let headline: String }
        let riverStart: Int64
        let sampleStepSec: Int64
        let rivers: [Channel]
        let schedules: [Schedule]
        let onBoard: [OnBoard]
        let overlaps: [Overlap]
    }

    static func substances(_ s: Scenario, _ phases: inout Phases) throws -> SubstancesSnapshot {
        let step = (s.now + Scenario.day - s.windowStart) / Int64(samples - 1)
        let (rivers, curves) = try channels(s, start: s.windowStart, step: step, &phases)
        let schedules = try phases.time("forecast") {
            try s.schedules.map { spec, schedule in
                let tail = try PkEngine.projectAdherentForecast(compound: spec, confirmedDoses: s.doses[spec.id] ?? [], schedule: schedule,
                                                                asOfEpochSec: s.now, horizonDays: 7, stepSec: 3_600, mealEpochsSec: s.meals,
                                                                zone: .utc)
                return SubstancesSnapshot.Schedule(id: schedule.id, compoundId: spec.id, plannedDoseEpochs: tail?.plannedDoseEpochsSec ?? [],
                                                   forecast: F32(tail?.points.map(\.centralCanonical) ?? []))
            }
        }
        let onBoard = phases.time("onBoard") {
            curves.map { id, curve -> SubstancesSnapshot.OnBoard in
                guard case .systemicMass(let c) = curve else { return .init(compoundId: id, canonicalNow: 0, clearBelowEpochSec: nil) }
                let nowPoint = c.points.last { $0.epochSec <= s.now }
                return .init(compoundId: id, canonicalNow: nowPoint?.centralCanonical ?? 0, clearBelowEpochSec: c.clearBelowThresholdEpochSec)
            }
        }
        let overlaps = try phases.time("overlaps") {
            let events = try s.channelSpecs.flatMap { spec in
                try (s.doses[spec.id] ?? []).suffix(6).map { d in
                    try DoseEvent(d.id, spec.id, spec.name, d.quantity.toCanonical(), d.takenAtEpochSec, spec.halfLifeHours ?? 0,
                                  doseAmount: d.quantity.amount, doseUnit: d.quantity.unit, route: d.route, formulation: d.formulation,
                                  fedState: d.fedState, scheduleId: d.scheduleId)
                }
            }
            return try PkOverlapNotes.findOverlapsFromCurves(events, curvesByCompoundId: curves, bedtimeEpochSec: s.bedtime).map {
                SubstancesSnapshot.Overlap(compoundIds: $0.compoundIds, start: $0.overlapStartEpochSec, end: $0.overlapEndEpochSec,
                                           headline: $0.headline)
            }
        }
        return SubstancesSnapshot(riverStart: s.windowStart, sampleStepSec: step, rivers: rivers, schedules: schedules, onBoard: onBoard,
                                  overlaps: overlaps)
    }

    // MARK: - Dose detail

    struct DoseDetailSnapshot: Encodable {
        struct Effect: Encodable {
            let metricKey: String, meanWith: Float, meanWithout: Float, lag1Rho: Float, ar1Vif: Float
            let adjustedCiLow: Float, adjustedCiHigh: Float, rawP: Double, holmP: Double, powered: Bool, tone: String
        }
        struct Impact: Encodable {
            let canonical: String, outcome: String, nYes: Int, nNo: Int, lagDays: Int
            let effectDelta: Double?, ciLow: Double?, ciHigh: Double?, pValue: Double?, adjustedP: Double?, byRejected: Bool
        }
        let compoundId: String
        let effects: [Effect]
        let kdeBandwidth: Float
        let kdeGrid: F32
        let kdeWith: F32
        let kdeWithout: F32
        let impact: [Impact]
        let byAdjusted: [Double]
    }

    static func doseDetail(_ s: Scenario, _ phases: inout Phases) throws -> DoseDetailSnapshot {
        let n = s.hrv.count
        let taken = s.behaviours["magnesium"]!.map { $0 == true }
        func tab(_ key: String, _ v: [Int], _ polarity: MetricPolarity) -> InterferometerTabSeries {
            InterferometerTabSeries(metricKey: key, withSamples: (0..<n).filter { taken[$0] }.map { Float(v[$0]) },
                                    withoutSamples: (0..<n).filter { !taken[$0] }.map { Float(v[$0]) }, polarity: polarity,
                                    chronologicalSeries: (0..<n).map { ChronoSample(Int64($0), Float(v[$0])) })
        }
        let tabs = [tab("hrv", s.hrv, .higherIsFavorable), tab("rhr", s.rhr, .lowerIsFavorable), tab("sleep", s.sleep, .higherIsFavorable)]
        let adjusted = phases.time("welchVifHolm") {
            CausalInterferometerMath.computeAdjustedInterferometerEffects(tabs, minWithNights: CausalInterferometerMath.minNights, alpha: 0.05)
        }
        let effects = tabs.compactMap { t in
            adjusted[t.metricKey].map { e in
                DoseDetailSnapshot.Effect(metricKey: t.metricKey, meanWith: e.welch.meanWith, meanWithout: e.welch.meanWithout,
                                          lag1Rho: e.lag1Rho, ar1Vif: e.ar1Vif, adjustedCiLow: e.adjustedCiLow,
                                          adjustedCiHigh: e.adjustedCiHigh, rawP: e.rawTwoSidedP, holmP: e.holmAdjustedP,
                                          powered: e.isPowered, tone: e.tone.rawValue)
            }
        }
        let grid = (0..<128).map { 30 + Float($0) * 0.5 }
        let (bw, kdeWith, kdeWithout) = phases.time("kde") {
            (CausalInterferometerMath.silvermanBandwidth(tabs[0].withSamples),
             CausalInterferometerMath.evaluateSilvermanKde(tabs[0].withSamples, grid: grid),
             CausalInterferometerMath.evaluateSilvermanKde(tabs[0].withoutSamples, grid: grid))
        }
        // The app's own defaults (`JournalImpactInputs.evaluate`): 2,000 moving-block bootstrap iterations, BY at q 0.10.
        let rows = try phases.time("impactTable") { () -> [JournalImpactRow] in
            var journal: [JournalBehaviorRow] = []
            for (key, answers) in s.behaviours.sorted(by: { $0.key < $1.key }) {
                for (k, a) in answers.enumerated() { journal.append(JournalBehaviorRow(date: s.journalStart.plusDays(Int64(k)), canonical: key, answeredYes: a)) }
            }
            func byDate(_ v: [Int]) -> [PkLocalDate: Double] {
                Dictionary(uniqueKeysWithValues: v.enumerated().map { (s.journalStart.plusDays(Int64($0.offset)), Double($0.element)) })
            }
            return try JournalImpactEngine.evaluate(outcomesByName: ["hrv": byDate(s.hrv), "rhr": byDate(s.rhr)], journalRows: journal,
                                                    covariates: [.sleepMinutes: byDate(s.sleep)])
        }
        let by = phases.time("by") {
            FalseDiscoveryRate.benjaminiYekutieli(rows.compactMap(\.pValue) + effects.map(\.rawP), q: 0.10).adjusted
        }
        return DoseDetailSnapshot(
            compoundId: "magnesium_glycinate", effects: effects, kdeBandwidth: bw, kdeGrid: F32(grid), kdeWith: F32(kdeWith),
            kdeWithout: F32(kdeWithout),
            impact: rows.map { .init(canonical: $0.canonical, outcome: $0.outcome, nYes: $0.nYes, nNo: $0.nNo, lagDays: $0.lagDays,
                                     effectDelta: $0.effectDelta, ciLow: $0.ciLow, ciHigh: $0.ciHigh, pValue: $0.pValue,
                                     adjustedP: $0.adjustedP, byRejected: $0.byRejected) },
            byAdjusted: by)
    }

    // MARK: - Food day

    struct FoodDaySnapshot: Encodable {
        struct MacroRow: Encodable { let entryId: String; let loggedAt: Int; let kcal: Double; let proteinG: Double; let carbsG: Double; let fatG: Double }
        struct Derived: Encodable { let compoundId: String; let canonicalSamples: F32 }
        let day: String
        let sampleStepSec: Int64
        let energyFlux: F32
        let macroRows: [MacroRow]
        let derivedDoses: [Derived]
        let aheiScore: Double?
        let aheiParts: [Double]
    }

    static func foodDay(_ s: Scenario, _ phases: inout Phases) throws -> FoodDaySnapshot {
        let step = Scenario.day / Int64(samples - 1)
        let dayKey = PkLocalDate(epochSec: s.now, zone: .utc).description
        let todays = s.food.filter { $0.day == dayKey }
        // Thermal flux: each entry's energy released over a gamma(2) kernel per macro (carbs fast, protein mid, fat slow).
        let flux = phases.time("thermalFlux") { () -> [Double] in
            var out = [Double](repeating: 0, count: samples)
            for e in todays {
                let parts = [(e.totals["carbs_g"] ?? 0) * 4, (e.totals["protein_g"] ?? 0) * 4, (e.totals["fat_g"] ?? 0) * 9]
                for (macro, tau) in zip(parts, [2_700.0, 5_400.0, 10_800.0]) where macro > 0 {
                    for i in 0..<samples {
                        let dt = Double(s.todayStart + Int64(i) * step - Int64(e.loggedAt))
                        if dt > 0 { out[i] += macro * dt / (tau * tau) * exp(-dt / tau) * 3_600 }
                    }
                }
            }
            return out
        }
        let derived = try phases.time("foodPk") { () -> [FoodDaySnapshot.Derived] in
            let doses = try todays.flatMap { e in
                try CoreFoodPkExtractor.extract(entryId: e.id, loggedAtEpochSec: Int64(e.loggedAt), name: e.name, brand: e.brand,
                                            grams: e.grams, alcoholGrams: e.totals["alcohol_g"])
            }
            return try Dictionary(grouping: doses, by: \.compoundId).sorted { $0.key < $1.key }.compactMap { id, list in
                guard let spec = PkCompoundCatalog.all.first(where: { $0.id == id }) else { return nil }
                let inputs = try list.enumerated().map { k, d in
                    try PkDoseInput(id: "food-\(id)-\(k)", compoundId: id, quantity: d.quantity, takenAtEpochSec: d.takenAtEpochSec)
                }
                let curve = try PkEngine.evaluateCurve(compound: spec, doses: inputs, startEpochSec: s.todayStart,
                                                       endEpochSec: s.todayStart + step * Int64(samples - 1), stepSec: step, mealEpochsSec: s.meals)
                let values: [Double] = switch curve {
                case .systemicMass(let c): c.points.map(\.centralCanonical)
                case .ethanolBac(let c): c.points.map(\.michaelisMentenGdL)
                default: []
                }
                return .init(compoundId: id, canonicalSamples: F32(values))
            }
        }
        let score = phases.time("ahei") { FoodScore.week(entries: s.food, lastDay: dayKey, male: nil) }
        return FoodDaySnapshot(
            day: dayKey, sampleStepSec: step, energyFlux: F32(flux),
            macroRows: todays.map { .init(entryId: $0.id, loggedAt: $0.loggedAt, kcal: $0.totals["energy_kcal"] ?? 0,
                                          proteinG: $0.totals["protein_g"] ?? 0, carbsG: $0.totals["carbs_g"] ?? 0,
                                          fatG: $0.totals["fat_g"] ?? 0) },
            derivedDoses: derived, aheiScore: score?.score, aheiParts: score?.parts.map(\.points) ?? [])
    }

    // MARK: - Trends

    struct TrendsSnapshot: Encodable {
        struct Series: Encodable { let key: String; let days: Int; let values: F32; let rolling7: F32 }
        struct Overlay: Encodable { let compoundId: String; let days: Int; let pkMean: F32; let deltaRhrBpm: Double?; let deltaHrvMs: Double? }
        let endDay: String
        let series: [Series]
        let overlays: [Overlay]
    }

    static func trends(_ s: Scenario, _ phases: inout Phases) throws -> TrendsSnapshot {
        let series = phases.time("series") {
            [("hrv", s.hrv), ("rhr", s.rhr), ("sleep", s.sleep)].flatMap { key, raw in
                [21, 90].map { days -> TrendsSnapshot.Series in
                    let v = raw.suffix(days).map(Double.init)
                    let rolling = v.indices.map { i in v[max(0, i - 6)...i].reduce(0, +) / Double(i - max(0, i - 6) + 1) }
                    return .init(key: key, days: days, values: F32(v), rolling7: F32(rolling))
                }
            }
        }
        let overlays = try phases.time("biometricOverlay") {
            var rhr: [String: Double] = [:], hrv: [String: Double] = [:]
            for k in 0..<s.hrv.count {
                let iso = s.journalStart.plusDays(Int64(k)).description
                rhr[iso] = Double(s.rhr[k])
                hrv[iso] = Double(s.hrv[k])
            }
            let end = PkLocalDate(epochSec: s.now, zone: .utc)
            return try s.channelSpecs.prefix(4).flatMap { spec in
                try [21, 90].map { days in
                    let o = try PkEngine.evaluateBiometricOverlay(
                        compound: spec, confirmedDoses: s.doses[spec.id] ?? [], dailyRhrBpm: rhr, dailyHrvMs: hrv,
                        windowStartDayIso: end.plusDays(Int64(1 - days)).description, windowEndDayIso: end.description,
                        mealEpochsSec: s.meals, zone: .utc)
                    return TrendsSnapshot.Overlay(compoundId: spec.id, days: days, pkMean: F32(o.days.map(\.pkMeanCanonical)),
                                                  deltaRhrBpm: o.deltaRhrBpm, deltaHrvMs: o.deltaHrvMs)
                }
            }
        }
        return TrendsSnapshot(endDay: PkLocalDate(epochSec: s.now, zone: .utc).description, series: series, overlays: overlays)
    }
}
#endif
