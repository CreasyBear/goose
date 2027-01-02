import Foundation
import GooseBiohack

/// R6-01b-5 cross-platform parity: recomputes every trace of the Kotlin-generated pack
/// (`Tools/parity_cases/biohack/traces_1000.json`, written by `Biohack1000TraceParityGenTest.kt`) through the Swift PK,
/// stats and twin engines and compares the result with Kotlin's by value (R6 §1.6 H7): every discrete output exactly,
/// every continuous `Double` to `|Δ| < 5e-7` or relative `<= 1e-12`, every `Float` within 1 ULP. A discrete mismatch in a
/// section Kotlin flagged as sitting within 1e-9 of a threshold is reported in `boundaryWatch`, not failed.
/// Lives in its own `GooseBiohackParity` library (not the test target, not `GooseBiohack`) so `NoopCoreCheck biohack` runs the
/// same checker on the Android-SDK side while `libNoopCore.so` does not ship it.
package enum BiohackTraceParity {
    package struct Report: Sendable {
        package var traces = 0
        package var passedTraces = 0
        package var comparedValues = 0
        package var maxAbs = 0.0
        package var maxRel = 0.0
        package var maxFloatUlp: Int64 = 0
        package var discreteMismatches: [String] = []
        package var continuousFailures: [String] = []
        package var boundaryWatch: [String] = []

        package var passed: Bool { traces > 0 && passedTraces == traces && discreteMismatches.isEmpty && continuousFailures.isEmpty }

        package var summary: String {
            "parity \(passedTraces)/\(traces) maxAbs=\(String(format: "%.6f", maxAbs)) (\(String(format: "%.3e", maxAbs))) "
                + "maxRel=\(String(format: "%.3e", maxRel)) maxFloatUlp=\(maxFloatUlp) values=\(comparedValues) "
                + "discreteMismatches=\(discreteMismatches.count) continuousFailures=\(continuousFailures.count) "
                + "boundaryWatch=\(boundaryWatch.count)"
        }
    }

    package static func check(fixtureText: String) throws -> Report {
        let root = try OrgJson.parseObject(fixtureText)
        let ctx = try Context(root.obj("enums"), root.arr("zones"))
        var report = Report()
        for (index, item) in try root.arr("traces").enumerated() {
            let trace = try item.obj()
            let failuresBefore = report.discreteMismatches.count + report.continuousFailures.count
            let bw = Set(try trace.arr("bw").map { try $0.str() })
            let kotlin = try trace.obj("out")
            let swift = try evaluate(try trace.obj("in"), ctx)
            if kotlin.keys != swift.map(\.0) {
                report.discreteMismatches.append("t\(index): sections \(kotlin.keys) vs \(swift.map(\.0))")
            }
            for (section, value) in swift {
                let watched = bw.contains(section == "pk" || section == "overlaps" ? "pk" : "st")
                compare("t\(index).\(section)", kotlin.opt(section) ?? .null, value, watched: watched, &report)
            }
            report.traces += 1
            if report.discreteMismatches.count + report.continuousFailures.count == failuresBefore { report.passedTraces += 1 }
        }
        return report
    }

    // MARK: - Values

    indirect enum PV {
        case d(Double), i(Int64), f(Float), s(String), b(Bool), null, a([PV])
    }

    static func d(_ x: Double?) -> PV { x.map(PV.d) ?? .null }
    static func i<T: BinaryInteger>(_ x: T?) -> PV { x.map { .i(Int64($0)) } ?? .null }
    static func f(_ x: Float?) -> PV { x.map(PV.f) ?? .null }
    static func s(_ x: String?) -> PV { x.map(PV.s) ?? .null }

    /// Kotlin `String.hashCode()` over UTF-16, as `[length, hash]`.
    static func hash(_ text: String?) -> PV {
        guard let text else { return .null }
        var h: Int32 = 0
        for u in text.utf16 { h = h &* 31 &+ Int32(u) }
        return .a([.i(Int64(text.utf16.count)), .i(Int64(h))])
    }

    static func guarded(_ body: () throws -> PV) -> PV { (try? body()) ?? .s("ERR") }

    static func compare(_ path: String, _ k: OrgJson, _ s: PV, watched: Bool, _ r: inout Report) {
        func discrete(_ why: String) {
            if watched { r.boundaryWatch.append("\(path): \(why)") } else { r.discreteMismatches.append("\(path): \(why)") }
        }
        switch s {
        case .a(let items):
            guard case .array(let ks) = k, ks.count == items.count else { return discrete("Kotlin \(k) vs Swift array of \(items.count)") }
            for (n, (kv, sv)) in zip(ks, items).enumerated() { compare("\(path)[\(n)]", kv, sv, watched: watched, &r) }
        case .d(let x):
            r.comparedValues += 1
            guard let y = k.asDouble, !k.isTextual || y.isNaN || y.isInfinite else { return discrete("Kotlin \(k) vs Swift \(x)") }
            if x.bitPattern == y.bitPattern || (x.isNaN && y.isNaN) { return }
            guard x.isFinite, y.isFinite else { return discrete("Kotlin \(y) vs Swift \(x)") }
            let delta = abs(x - y)
            let rel = delta / max(abs(x), abs(y))
            r.maxAbs = max(r.maxAbs, delta)
            r.maxRel = max(r.maxRel, rel)
            if !(delta < 5e-7 || rel <= 1e-12) { r.continuousFailures.append("\(path): Kotlin \(y) vs Swift \(x)") }
        case .f(let x):
            r.comparedValues += 1
            guard let bits = k.integer else { return discrete("Kotlin \(k) vs Swift Float \(x)") }
            let y = Float(bitPattern: UInt32(truncatingIfNeeded: bits))
            let ulps = ulpDistance(x, y)
            r.maxFloatUlp = max(r.maxFloatUlp, ulps)
            if ulps > 1 { discrete("Kotlin Float \(y) vs Swift \(x) (\(ulps) ulp)") }
        case .i(let x):
            r.comparedValues += 1
            if k.integer != x { discrete("Kotlin \(k) vs Swift \(x)") }
        case .s(let x):
            r.comparedValues += 1
            if k != .string(x) { discrete("Kotlin \(k) vs Swift \"\(x)\"") }
        case .b(let x):
            r.comparedValues += 1
            if k != .bool(x) { discrete("Kotlin \(k) vs Swift \(x)") }
        case .null:
            r.comparedValues += 1
            if k != .null { discrete("Kotlin \(k) vs Swift null") }
        }
    }

    /// Distance in representable floats (`-0` and `+0` are 0 apart; NaN only matches NaN).
    static func ulpDistance(_ a: Float, _ b: Float) -> Int64 {
        if a.isNaN || b.isNaN { return a.isNaN && b.isNaN ? 0 : .max }
        func ordered(_ f: Float) -> Int64 {
            let bits = Int64(f.bitPattern & 0x7FFF_FFFF)
            return f.sign == .minus ? -bits : bits
        }
        return abs(ordered(a) - ordered(b))
    }

    // MARK: - Context

    struct Context {
        let names: [String: [String]]
        let units: [DoseUnit]
        let routes: [Route]
        let forms: [Formulation]
        let feds: [FedState]
        let catalog: [PkCompoundSpec]
        let zones: [PkZone]

        init(_ enums: OrgJsonObject, _ zones: [OrgJson]) throws {
            var names: [String: [String]] = [:]
            for key in enums.keys { names[key] = try enums.arr(key).map { try $0.str() } }
            self.names = names
            func table<E: RawRepresentable>(_ key: String) throws -> [E] where E.RawValue == String {
                try (names[key] ?? []).map { guard let e = E(rawValue: $0) else { throw OrgJsonError("unknown \(key) \($0)") }; return e }
            }
            units = try table("unit")
            routes = try table("route")
            forms = try table("form")
            feds = try table("fed")
            catalog = try (names["compound"] ?? []).map { id in
                guard let spec = PkCompoundCatalog.all.first(where: { $0.id == id }) else { throw OrgJsonError("unknown compound \(id)") }
                return spec
            }
            self.zones = try zones.map { z in
                let row = try z.arr()
                return PkZone.transitions(initialOffsetSec: try row[1].int(), try row[2].arr().map {
                    let t = try $0.arr()
                    return PkZone.Transition(epochSec: try t[0].long(), offsetSec: try t[1].int())
                })
            }
        }

        /// The Kotlin ordinal of `e`, looked up by name in the pack's enum table (never by Swift case order).
        func ord<E: RawRepresentable>(_ e: E?, _ key: String) -> PV where E.RawValue == String {
            guard let e else { return .null }
            return i(names[key]?.firstIndex(of: e.rawValue) ?? -1)
        }
    }

    // MARK: - One trace

    static func evaluate(_ input: OrgJsonObject, _ ctx: Context) throws -> [(String, PV)] {
        let catalog = ctx.catalog
        let seed = try input.long("seed")
        let zone = ctx.zones[try input.int("z")]
        let t0 = try input.long("t0")
        let days = try input.long("days")
        let span = days * 86_400
        let subset = try input.arr("sub").map { try $0.int() }
        let ovr = try input.v("ovr")
        let override: (Int, Double)? = ovr == .null ? nil : (try ovr.arr()[0].int(), try ovr.arr()[1].double())
        var specs: [Int: PkCompoundSpec] = [:]
        for c in subset {
            specs[c] = override?.0 == c ? try catalog[c].withUserOverrideHalfLife(override!.1) : catalog[c]
        }
        let kineticIdx = subset.filter {
            switch catalog[$0].model { case .bateman1Comp, .bimodalRelease: true; default: false }
        }
        let schedules = try input.arr("sch").map { try $0.arr() }
        let doseInputs = try input.arr("doses").enumerated().map { k, raw in
            let d = try raw.arr()
            func opt(_ n: Int) -> OrgJson { n < d.count ? d[n] : .null }
            return try PkDoseInput(
                id: "d\(k)", compoundId: catalog[try d[0].int()].id,
                quantity: DoseQuantity(try d[2].double(), ctx.units[try d[3].int()]),
                takenAtEpochSec: t0 + (try d[1].long()) * 60, route: ctx.routes[try d[4].int()], formulation: ctx.forms[try d[5].int()],
                fedState: ctx.feds[try d[6].int()], doseUnknown: try d[7].int() == 1,
                overrideHalfLifeHours: opt(8) == .null ? nil : try opt(8).double(),
                scheduleId: opt(10) == .null ? nil : "sch\(try opt(10).int())", utcOffsetSeconds: opt(9) == .null ? nil : try opt(9).int())
        }
        let meals = try input.arr("meals").map { t0 + (try $0.long()) * 60 }
        let bedtime: Int64? = try input.v("bed") == .null ? nil : try input.long("bed")
        var byCompound: [Int: [PkDoseInput]] = [:]
        for c in subset { byCompound[c] = doseInputs.filter { $0.compoundId == catalog[c].id } }

        // PK
        let start = t0, end = t0 + span + 86_400
        let step = max(60, (end - start + 510) / 511)
        var curves: [(String, PkCurveResult)] = []
        let pk = PV.a(subset.map { c in
            guarded {
                let spec = specs[c]!
                let curve = try PkEngine.evaluateCurve(compound: spec, doses: byCompound[c]!, startEpochSec: start, endEpochSec: end,
                                                       stepSec: step, mealEpochsSec: meals,
                                                       routeKineticsMode: .legacyDefaultModel)
                curves.append((spec.id, curve))
                return curveJson(curve)
            }
        })
        let half = days / 2 * 86_400
        let multi = guarded {
            let m = try PkEngine.evaluateMultiCompound24h(subset.map { (specs[$0]!, byCompound[$0]!) }, startEpochSec: t0 + half,
                                                          endEpochSec: t0 + half + 86_400, stepSec: 900, mealEpochsSec: meals,
                                                          routeKineticsMode: .legacyDefaultModel)
            return .a([.s(m.yAxisMode.rawValue), .a(m.series.map { srs in
                var sum = 0.0
                for p in srs.points { sum += p.value }
                return .a([.s(srs.compoundId), s(srs.displayUnit?.rawValue), .d(srs.peakValue), i(srs.points.count), .d(sum)])
            })])
        }
        let overlaps = guarded {
            let events = try doseInputs.map { d in
                let spec = catalog.first { $0.id == d.compoundId }!
                return try DoseEvent(d.id, d.compoundId, spec.name, d.quantity.toCanonical(), d.takenAtEpochSec, spec.halfLifeHours ?? 0.0,
                                     doseAmount: d.quantity.amount, doseUnit: d.quantity.unit, route: d.route, formulation: d.formulation,
                                     fedState: d.fedState, scheduleId: d.scheduleId, doseUnknown: d.doseUnknown,
                                     utcOffsetSeconds: d.utcOffsetSeconds)
            }
            return .a(try PkOverlapNotes.findOverlapsFromCurves(events, curvesByCompoundId: curves, bedtimeEpochSec: bedtime).map {
                .a([i($0.kind.rawValue), .a($0.compoundIds.map(PV.s)), .i($0.overlapStartEpochSec), .i($0.overlapEndEpochSec),
                    .s($0.headline), hash($0.detail), hash($0.citation)])
            })
        }
        let forecast = PV.a(try schedules.enumerated().map { k, sch in
            let c = try sch[0].int()
            let spec = specs[c] ?? catalog[c]
            return guarded {
                let steps = try sch[3].arr().enumerated().map { n, raw in
                    let st = try raw.arr()
                    return TitrationStep(stepIndex: n, doseQuantity: DoseQuantity(try st[0].double(), ctx.units[try st[1].int()]),
                                         intervalHours: try st[2].double(), durationDays: try st[3].int(), label: "S\(n)")
                }
                let schedule = try DoseSchedule(id: "sch\(k)", compoundId: spec.id, startEpochSec: try sch[1].long(),
                                                active: try sch[2].int() == 1, steps: steps, route: spec.defaultRoute,
                                                formulation: spec.defaultFormulation)
                guard let tail = try PkForecast.legacyFixedStepAdherentTail(
                    compound: spec, confirmedDoses: byCompound[c] ?? [], schedule: schedule, asOfEpochSec: t0 + span - 3_600,
                    horizonDays: 7, stepSec: 3_600, mealEpochsSec: meals) else { return .null }
                return .a([.i(tail.startEpochSec - t0), .i(tail.endEpochSec - t0), i(tail.plannedDoseEpochsSec.count),
                           i(tail.plannedDoseEpochsSec.first.map { $0 - t0 }), .i(tail.plannedDoseEpochsSec.reduce(0) { $0 + ($1 - t0) }),
                           sampleSums(tail.points)])
            }
        })

        let j0 = try PkLocalDate(iso: try input.str("j0")).orThrow("j0")
        let hrv = try input.arr("hrv").map { try $0.int() }
        let rhr = try input.arr("rhr").map { try $0.int() }
        let slp = try input.arr("slp").map { try $0.int() }
        let n = hrv.count
        let dates = (0..<n).map { j0.plusDays(Int64($0)) }
        let overlay: PV = kineticIdx.first.map { c in
            guarded {
                var rhrMap: [String: Double] = [:], hrvMap: [String: Double] = [:]
                for k in 0..<n { rhrMap[dates[k].description] = Double(rhr[k]); hrvMap[dates[k].description] = Double(hrv[k]) }
                let o = try PkEngine.evaluateBiometricOverlay(
                    compound: specs[c]!, confirmedDoses: byCompound[c]!, dailyRhrBpm: rhrMap, dailyHrvMs: hrvMap,
                    windowStartDayIso: PkLocalDate(epochSec: t0, zone: zone).description,
                    windowEndDayIso: PkLocalDate(epochSec: t0 + span, zone: zone).description, mealEpochsSec: meals, zone: zone,
                    routeKineticsMode: .legacyDefaultModel)
                var mean = 0.0, peak = 0.0, trough = 0.0
                for p in o.days { mean += p.pkMeanCanonical; peak += p.pkPeakCanonical; trough += p.pkTroughCanonical }
                return .a([i(o.days.count), s(o.days.first?.dayIso), s(o.days.last?.dayIso), .d(mean), .d(peak), .d(trough),
                           .a(o.days.compactMap { p in p.titrationStepLabel.map { .a([.s(p.dayIso), .s($0)]) } }),
                           d(o.preStartBaselineRhrBpm), d(o.recent14dMeanRhrBpm), d(o.deltaRhrBpm), d(o.preStartBaselineHrvMs),
                           d(o.recent14dMeanHrvMs), d(o.deltaHrvMs)])
            }
        } ?? .null
        let night = PV.a(doseInputs.map { dose in
            let wake = DoseNight.wakeDate(takenAtEpochSec: dose.takenAtEpochSec, zone: zone).epochDay
            return .i((wake - j0.epochDay) * 4 + (wake - DoseNight.eveningDate(takenAtEpochSec: dose.takenAtEpochSec, zone: zone).epochDay) * 2
                + (DoseNight.isPostMidnightPreSleep(takenAtEpochSec: dose.takenAtEpochSec, zone: zone) ? 1 : 0))
        })
        let advice = PV.a(subset.map { c in
            guarded {
                let a = try PkSteadyState.adviseTrialProtocol(compoundId: catalog[c].id, customSpec: override?.0 == c ? specs[c] : nil)
                return .a([i(a.recommendedWashoutDays), d(a.exactWashoutHours), i(a.steadyStateRampDays), .b(a.isTissueStored),
                           .b(a.isNonKinetic), hash(a.rationale)])
            }
        })

        // Stats
        let bx = Array(try input.str("bx").utf8), by = Array(try input.str("by").utf8)
        let fever = Set(try input.arr("fever").map { dates[try $0.int()] })
        let iterations = try input.int("B")
        func answer(_ c: UInt8) -> Bool? { c == UInt8(ascii: "y") ? true : (c == UInt8(ascii: "n") ? false : nil) }
        var rows: [JournalBehaviorRow] = []
        for (key, chars) in [("x", bx), ("y", by)] {
            for k in 0..<n { rows.append(JournalBehaviorRow(date: dates[k], canonical: key, answeredYes: answer(chars[k]), displayName: key.uppercased())) }
        }
        func dateMap(_ v: [Int]) -> [PkLocalDate: Double] {
            var out: [PkLocalDate: Double] = [:]
            for k in 0..<n { out[dates[k]] = Double(v[k]) }
            return out
        }
        let impactRows = try? JournalImpactEngine.evaluate(
            outcomesByName: ["hrv": dateMap(hrv), "rhr": dateMap(rhr)], journalRows: rows, feverDays: fever, seed: seed,
            bootstrapIterations: iterations, fdrQ: 0.10, covariates: [.sleepMinutes: dateMap(slp)])
        let impact: PV = impactRows.map { list in
            .a(list.map { x in
                let ranked: Bool = if case .ranked = x.status { true } else { false }
                return .a([.s(x.canonical + x.outcome), i(x.nYes), i(x.nNo), i(x.lagDays), d(x.effectDelta), d(x.ciLow), d(x.ciHigh),
                           .b(x.excludesZero), .b(x.fdrSignificant), i(x.feverDaysExcluded), .b(ranked), d(x.pValue), d(x.adjustedP),
                           .b(x.byRejected), s(x.balance.driver?.covariate.rawValue), d(x.balance.measures.last?.smd)])
            })
        } ?? .s("ERR")
        let halfN = n / 2
        let detrended = guarded {
            bootJson(try BlockBootstrapStats.estimateDetrendedEffect(
                fullSeries: (0..<n).map { DatedMetric(date: dates[$0].description, value: Double(hrv[$0])) },
                baselineDates: Set(dates[..<halfN].map(\.description)), activeDates: Set(dates[halfN...].map(\.description)),
                metric: .hrvMs, iterations: iterations, seed: seed, feverDates: Set(fever.map(\.description))))
        }
        let moving = guarded {
            bootJson(try BlockBootstrapStats.movingBlockBootstrap(
                baselineResiduals: hrv[..<halfN].map(Double.init), activeResiduals: hrv[halfN...].map(Double.init), metric: .rhrBpm,
                blockLengthDays: try input.int("block"), iterations: iterations, seed: seed))
        }
        func tab(_ key: String, _ v: [Int], _ polarity: MetricPolarity) -> InterferometerTabSeries {
            InterferometerTabSeries(metricKey: key, withSamples: (0..<n).filter { bx[$0] == UInt8(ascii: "y") }.map { Float(v[$0]) },
                                    withoutSamples: (0..<n).filter { bx[$0] != UInt8(ascii: "y") }.map { Float(v[$0]) },
                                    polarity: polarity, chronologicalSeries: (0..<n).map { ChronoSample(Int64($0), Float(v[$0])) })
        }
        let tabs = [tab("hrv", hrv, .higherIsFavorable), tab("rhr", rhr, .lowerIsFavorable), tab("slp", slp, .higherIsFavorable)]
        let adjusted = CausalInterferometerMath.computeAdjustedInterferometerEffects(tabs)
        let interf = PV.a(tabs.compactMap { t in
            adjusted[t.metricKey].map { e in
                let w = e.welch
                return .a([.s(t.metricKey), .f(w.meanWith), .f(w.meanWithout), .f(w.ciLow), i(w.nWith), i(w.nWithout), .s(w.tone.rawValue),
                           .f(e.lag1Rho), .f(e.ar1Vif), .f(e.adjustedCiLow), .f(e.adjustedCiHigh), .d(e.rawTwoSidedP), .d(e.holmAdjustedP),
                           .b(e.isPowered), .s(e.tone.rawValue)])
            }
        })
        let samples = hrv.map(Float.init)
        let grid = (0..<8).map { 20 + Float($0) * 14 }
        let kde = PV.a([.f(CausalInterferometerMath.silvermanBandwidth(samples)),
                        .a(CausalInterferometerMath.evaluateSilvermanKde(samples, grid: grid).map(PV.f))])
        let ps = (impactRows?.compactMap(\.pValue) ?? []) + tabs.compactMap { adjusted[$0.metricKey]?.rawTwoSidedP }
        let byq = FalseDiscoveryRate.benjaminiYekutieli(ps, q: 0.10)
        let fdr = PV.a([.a(byq.adjusted.map(PV.d)), .s(String(byq.rejected.map { $0 ? "1" : "0" }.joined())),
                        .a(CausalInterferometerMath.holmOrder(ps).map { i($0) })])

        // Twin
        let archive = (0..<n).map { k -> ArchiveDayRecord in
            let h = hrv[k], rh = rhr[k], sl = slp[k]
            return ArchiveDayRecord(
                civilDateIso: dates[k].description, wristValid: sl % 7 != 0, chargePct: k % 4 == 0 ? nil : Double(h % 100),
                hrvRmssdMs: Double(h), restingHrBpm: rh, sleepMinutes: Double(sl), editedSleep: k % 11 == 5,
                sleepHrCoverage: k % 3 == 0 ? nil : Double(sl % 100) / 100.0, dayStrain: Double(rh % 21) + 0.5,
                restModeHonored: bx[k] == UInt8(ascii: "n") && k % 5 == 0, bedtimeCaffeineMg: Double(h % 45),
                hasConfirmedPkDose: by[k] == UInt8(ascii: "y"), awake01to05Excursion: k % 13 == 0,
                sailingLoadScore: k % 6 == 0 ? Double(sl % 80) : 0.0)
        }
        let ledger = ActivityUnlockLedger.evaluate(archive)
        let rolls = PV.a((0..<2).map { k in
            .a([.i(SplitMix64.mix(seed: seed, index: Int64(k))), .d(SplitMix64.unitDouble(seed: seed, index: Int64(k)))])
        })
        var machine: PV = .s("ERR"), schmitt: PV = .s("ERR"), landmarksOut: PV = .s("ERR"), pond0: PV = .s("ERR"), pond: PV = .s("ERR")
        do {
            var mem = TwinMachineMemory()
            var now: Int64 = 0, honk: Int64 = 0
            var snap: GooseTwinSignalSnapshot?
            var plan: TwinRenderPlan?
            var hi = false, lo = false
            var hiBits = "", loBits = ""
            var stepsOut: [PV] = []
            for (k, raw) in try input.arr("steps").enumerated() {
                let st = try raw.arr()
                now += try st[0].long()
                honk += try st[5].long()
                let wall = t0 + now / 1000
                let caff = try st[2].int()
                let sn = try GooseTwinSignalSnapshot(
                    monotonicElapsedMs: now, wallEpochSec: wall, civilDateIso: PkLocalDate(epochSec: wall, zone: zone).description,
                    localMinuteOfDay: try st[1].int(), inSleepWindow: try st[6].int() == 1,
                    chargePct: st[4] == .null ? nil : Double(try st[4].int()), hrvRmssdMs: Double(hrv[0]), hrvBaseline7dMs: Double(hrv[1]),
                    restingHrBpm: rhr[0], rhrBaseline7dBpm: Double(rhr[1]), sleepMinutes: Double(slp[0]), dayStrain: Double(rhr[0] % 21),
                    liveBpm: st[3] == .null ? nil : try st[3].int(), z4ThresholdBpm: 152,
                    caffeineActiveNowMg: Double(caff), caffeineAtBedtimeMg: Double(caff / 2),
                    lastMealEpochSec: st[7] == .null ? nil : wall - (try st[7].long()), honkTapImpulseId: honk)
                let out = GooseTwinStateMachine.evaluate(mem, sn)
                mem = out.memory
                snap = sn
                plan = out.plan
                hi = try SchmittHysteresisResolver.schmittHigh(prev: hi, value: Double(caff), enterAtOrAbove: 28.0, exitAtOrBelow: 22.0)
                lo = try SchmittHysteresisResolver.schmittLow(prev: lo, value: Double(hrv[k % n]) / 2.0, enterBelow: 34.0, exitAtOrAbove: 36.0)
                hiBits += hi ? "1" : "0"
                loBits += lo ? "1" : "0"
                let p = out.plan
                var mask: Int64 = 0
                for prop in p.stackedProps {
                    if case .i(let o) = ctx.ord(prop, "prop") { mask += 1 << o }
                }
                stepsOut.append(.a([ctx.ord(p.state, "state"), ctx.ord(p.backdrop, "backdrop"), ctx.ord(p.loop, "loop"), .i(p.framePeriodMs),
                                    ctx.ord(p.eyeOverlay, "prop"), ctx.ord(p.piezoCueOnTransition, "piezo"), .b(p.honkBurstActive), .i(mask),
                                    .i(mem.stateEnteredAtMs)]))
            }
            machine = .a(stepsOut)
            schmitt = .a([.s(hiBits), .s(loBits)])
            if let snap, let plan {
                let inputs = PondLandmarkUnlockInputs(ledger: ledger, activeStackCount: subset.count % 3, trialCount: n % 3,
                                                      sailingSessionCount: n % 13, hasCustomCaffeineHalfLife: override != nil)
                let pondSeed = GoosePondWorldEngine.parseVaultSeed(try input.str("seedHex"))
                let landmarks = GoosePondWorldEngine.projectLandmarks(inputs, snap)
                let state0 = GoosePondWorldEngine.initialState(snap, plan, landmarks, vaultSeed: pondSeed)
                var state = state0
                for _ in 0..<24 { state = GoosePondWorldEngine.step(state, snap, plan, landmarks, vaultSeed: pondSeed) }
                let sorted = landmarks.values.sorted { (ctx.names["landmark"]?.firstIndex(of: $0.id.rawValue) ?? -1)
                    < (ctx.names["landmark"]?.firstIndex(of: $1.id.rawValue) ?? -1) }
                landmarksOut = .a([.a(sorted.map { .a([ctx.ord($0.id, "landmark"), i($0.tier)]) }),
                                   hash(sorted.map { "\($0.isAutoKindled)\($0.metricSummary)" }.joined(separator: "|"))])
                pond0 = .a([.f(state0.gooseX), .f(state0.gooseY), ctx.ord(state0.mode, "mode"), ctx.ord(state0.cameoSpecies, "cameo")])
                pond = stateJson(state, ctx)
            }
        } catch {
            // Kotlin never throws here, so the "ERR" markers left above surface as discrete mismatches.
        }

        return [
            ("pk", pk), ("multi", multi), ("overlaps", overlaps), ("forecast", forecast), ("overlay", overlay), ("night", night),
            ("advice", advice), ("impact", impact), ("detrended", detrended), ("moving", moving), ("interf", interf), ("kde", kde),
            ("fdr", fdr), ("ledger", ledgerJson(ledger, ctx)), ("rolls", rolls), ("machine", machine), ("schmitt", schmitt),
            ("landmarks", landmarksOut), ("pond0", pond0), ("pond", pond),
        ]
    }

    // MARK: - Encoders (mirror the Kotlin generator)

    /// Sequential (index-order) sums, the same loop as Kotlin, so the totals agree to the last ulp.
    static func sampleSums(_ points: [PkSamplePoint]) -> PV {
        var c = 0.0, t = 0.0, lo = 0.0, hi = 0.0, ribbon = 0, proj = 0
        var peak: Double?
        for p in points {
            c += p.centralCanonical
            t += p.totalCanonical
            if let l = p.centralLowCanonical { lo += l; ribbon += 1 }
            if let h = p.centralHighCanonical { hi += h }
            if p.isProjected { proj += 1 }
            if peak.map({ kotlinDoubleLess($0, p.centralCanonical) }) ?? true { peak = p.centralCanonical }
        }
        let q = points.count
        return .a([i(q), .d(c), .d(t), .d(lo), .d(hi), i(ribbon), i(proj), d(peak),
                   .a([q / 4, q / 2, 3 * q / 4].filter { $0 < q }.map { .d(points[$0].centralCanonical) })])
    }

    static func curveJson(_ curve: PkCurveResult) -> PV {
        switch curve {
        case .systemicMass(let c):
            return .a([.s("S"), .s(c.displayUnit.rawValue), .d(c.peakCanonical), i(c.clearBelowThresholdEpochSec), i(c.clearBelowLowEpochSec),
                       i(c.clearBelowHighEpochSec), .b(c.hasUnknownDose), .s(c.provenanceTier.rawValue),
                       c.halfLifeRangeHoursUsed.map { .a([.d($0.lowerBound), .d($0.upperBound)]) } ?? .null, .b(c.isRibbonCollapsed),
                       sampleSums(c.points),
                       c.steadyStateEstimate.map { s in
                           .a([.d(s.intervalHours), .d(s.accumulationRatio), .d(s.steadyStateTmaxHours), .d(s.steadyStateTroughCanonical),
                               .d(s.steadyStatePeakCanonical), .d(s.hoursTo90Pct), .d(s.hoursTo95Pct), .d(s.hoursTo97Pct),
                               .d(s.exactWashoutHoursTo3Pct), d(s.currentFractionOfSteadyStatePeak)])
                       } ?? .null])
        case .ethanolBac(let c):
            var zo = 0.0, mm = 0.0, lo = 0.0, hi = 0.0
            for p in c.points { zo += p.zeroOrderGdL; mm += p.michaelisMentenGdL; lo += p.mmLowGdL ?? 0.0; hi += p.mmHighGdL ?? 0.0 }
            return .a([.s("E"), i(c.points.count), .d(c.peakZeroOrderBacGdL), .d(c.peakMichaelisMentenBacGdL), i(c.zeroOrderClearedByEpochSec),
                       i(c.michaelisMentenClearedByEpochSec), i(c.clearedByEpochSec), i(c.clearedByFastEpochSec), i(c.clearedBySlowEpochSec),
                       .b(c.hasUnknownDose), .d(zo), .d(mm), .d(lo), .d(hi), hash(c.disclaimer)])
        case .saturationTimeline(let c):
            var sum = 0.0
            for f in c.dailySaturationFraction { sum += f.fraction }
            return .a([.s("T"), .d(c.currentSaturationPct), i(c.estimatedWashoutDays), .b(c.hasUnknownDose), i(c.dailySaturationFraction.count),
                       s(c.dailySaturationFraction.first?.dayIso), s(c.dailySaturationFraction.last?.dayIso), .d(sum)])
        case .nonKinetic(let c):
            return .a([.s("N"), hash(c.reason), s(c.linkedBiomarkerKey), s(c.linkedTelemetry),
                       c.absorptionWindowHours.map { .a([.d($0.lowerBound), .d($0.upperBound)]) } ?? .null, d(c.halfLifeHours)])
        case .phaseEnvelope(let c):
            return .a([.s("P"), .d(c.peakIntensity), sampleSums(c.points)])
        }
    }

    static func bootJson(_ b: BlockBootstrapResult) -> PV {
        .a([.s(b.metric.rawValue), .d(b.pointEstimate), .d(b.ciLower95), .d(b.ciUpper95), .d(b.baselineMeanResidual),
            .d(b.activeMeanResidual), i(b.baselineCount), i(b.activeCount), i(b.blockLengthDays), i(b.bootstrapIterations),
            .d(b.practicalThreshold), .b(b.isConfirmedFor(.increase)), .b(b.isNegativeFor(.decrease))])
    }

    static func ledgerJson(_ e: UnlockLedgerEvaluation, _ ctx: Context) -> PV {
        let first = e.firstUnlockedDateByProp.map { (ctx.names["prop"]?.firstIndex(of: $0.key.rawValue) ?? -1, $0.value) }
            .sorted { $0.0 < $1.0 }
        return .a([i(e.daysScanned), i(e.wornDaysCount), .i(e.lifetimeXp), i(e.level), .i(e.unlockedGearMask),
                   .a(first.map { .a([i($0.0), .s($0.1)]) }),
                   .a([e.verifiedSailingDays, e.verifiedRunningDays, e.verifiedCyclingDays, e.verifiedTriathlonDays, e.verifiedStrengthDays,
                       e.honoredRestDays, e.verifiedSleepNights, e.confirmedPkDays, e.popperNullVerdictCount, e.confirmedTrialCount].map { i($0) })])
    }

    static func stateJson(_ s: PondWorldState, _ ctx: Context) -> PV {
        .a([i(s.tick), .f(s.gooseX), .f(s.gooseY), .f(s.targetX), .f(s.targetY), i(s.facingDir), ctx.ord(s.mode, "mode"),
            i(s.modeTicksRemaining), ctx.ord(s.activeLoop, "loop"), .b(s.isSwimming), ctx.ord(s.nearLandmark, "landmark"), f(s.tapRippleX),
            f(s.tapRippleY), i(s.tapRippleTicksLeft), .f(s.dinghyX), .f(s.dinghyY), i(s.dinghyDir), ctx.ord(s.cameoSpecies, "cameo"),
            .f(s.cameoX), .f(s.cameoY), i(s.cameoFacingDir), hash(s.cameoFieldNote), .b(s.hasCompanionFrog), .f(s.companionFrogX),
            .f(s.companionFrogY)])
    }
}

// MARK: - Fixture reading

private extension OrgJson {
    var isTextual: Bool { if case .string = self { true } else { false } }

    var integer: Int64? {
        switch self {
        case .int(let v): return Int64(v)
        case .long(let v): return v
        default: return nil
        }
    }

    func arr() throws -> [OrgJson] {
        guard case .array(let a) = self else { throw OrgJsonError("not an array: \(self)") }
        return a
    }

    func obj() throws -> OrgJsonObject {
        guard case .object(let o) = self else { throw OrgJsonError("not an object: \(self)") }
        return o
    }

    func long() throws -> Int64 {
        guard let v = integer else { throw OrgJsonError("not an integer: \(self)") }
        return v
    }

    func int() throws -> Int { Int(try long()) }

    func double() throws -> Double {
        guard let d = asDouble else { throw OrgJsonError("not a number: \(self)") }
        return d
    }

    func str() throws -> String {
        guard case .string(let s) = self else { throw OrgJsonError("not a string: \(self)") }
        return s
    }
}

private extension OrgJsonObject {
    func v(_ key: String) throws -> OrgJson {
        guard let value = opt(key) else { throw OrgJsonError("missing key \(key)") }
        return value
    }

    func arr(_ key: String) throws -> [OrgJson] { try v(key).arr() }
    func obj(_ key: String) throws -> OrgJsonObject { try v(key).obj() }
    func long(_ key: String) throws -> Int64 { try v(key).long() }
    func int(_ key: String) throws -> Int { try v(key).int() }
    func str(_ key: String) throws -> String { try v(key).str() }
}

private extension Optional {
    func orThrow(_ what: String) throws -> Wrapped {
        guard let value = self else { throw OrgJsonError("bad \(what)") }
        return value
    }
}
