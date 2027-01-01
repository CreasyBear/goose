@testable import GooseBiohack
import Testing

// `stats_golden.json`: FDR, block bootstrap (B = 2000), detrending, covariate balance, journal impact (Newey-West HAC +
// BY), the N-of-1 lifecycle, the biomarker vault and the dose debit, all computed by the Kotlin `biohack-core` sources.
// Discrete outputs (orders, flags, counts, states, strings) exact; doubles to R6 §1.6 H7.

private func metric(_ s: String) throws -> PrimaryMetric {
    guard let m = PrimaryMetric(rawValue: s) else { throw FixtureError("metric \(s)") }
    return m
}

private func expectBootstrap(_ r: BlockBootstrapResult, _ e: OrgJsonObject, _ label: String) throws {
    #expect(r.metric.rawValue == (try e.str("metric")), "\(label) metric")
    for (name, v) in [("pointEstimate", r.pointEstimate), ("ciLower95", r.ciLower95), ("ciUpper95", r.ciUpper95),
                      ("baselineMeanResidual", r.baselineMeanResidual), ("activeMeanResidual", r.activeMeanResidual),
                      ("practicalThreshold", r.practicalThreshold)] {
        let ev = try e.dbl(name)
        #expect(parityClose(v, ev), "\(label) \(name) \(v) vs Kotlin \(ev)")
    }
    #expect(try r.baselineCount == (try e.int("baselineCount")) && r.activeCount == (try e.int("activeCount")), "\(label) counts")
    #expect(try r.blockLengthDays == (try e.int("blockLengthDays")) && r.bootstrapIterations == (try e.int("bootstrapIterations")))
    #expect(r.isConfirmedFor(.increase) == (try e.bool("isConfirmedIncrease")), "\(label) confirmed+")
    #expect(r.isConfirmedFor(.decrease) == (try e.bool("isConfirmedDecrease")), "\(label) confirmed-")
    #expect(r.isNegativeFor(.increase) == (try e.bool("isNegativeIncrease")), "\(label) negative+")
    #expect(r.isNegativeFor(.decrease) == (try e.bool("isNegativeDecrease")), "\(label) negative-")
}

private func expectBalance(_ b: JournalCovariateBalance, _ e: OrgJsonObject, _ label: String) throws {
    let measures = try e.arr("measures").map { try $0.object() }
    #expect(b.measures.count == measures.count, "\(label) measures")
    for (m, em) in zip(b.measures, measures) {
        #expect(m.covariate.rawValue == (try em.str("covariate")), "\(label) covariate")
        #expect(try m.yesCovered == (try em.int("yesCovered")) && m.noCovered == (try em.int("noCovered")), "\(label) \(m.covariate) covered")
        #expect(parityClose(m.smd, try em.optDbl("smd")), "\(label) \(m.covariate) smd \(String(describing: m.smd))")
    }
    #expect(b.driver?.covariate.rawValue == (try e.optStr("driver")), "\(label) driver")
}

private func covariates(_ json: OrgJsonObject) throws -> [JournalCovariate: [PkLocalDate: Double]] {
    var out: [JournalCovariate: [PkLocalDate: Double]] = [:]
    for key in json.keys {
        guard let c = JournalCovariate(rawValue: key) else { throw FixtureError("covariate \(key)") }
        out[c] = try dateSeries(try json.v(key))
    }
    return out
}

private func impactRow(_ e: OrgJsonObject) throws -> JournalImpactRow {
    let status: JournalImpactStatus
    if case .string = try e.v("status") {
        status = .ranked
    } else {
        let b = try e.obj("status").arr("building").map { try $0.int() }
        status = .building(nYes: b[0], nNo: b[1], target: b[2])
    }
    return JournalImpactRow(
        canonical: try e.str("canonical"), displayName: try e.str("displayName"), outcome: try e.str("outcome"), nYes: try e.int("nYes"),
        nNo: try e.int("nNo"), lagDays: try e.int("lagDays"), effectDelta: try e.optDbl("effectDelta"), ciLow: try e.optDbl("ciLow"),
        ciHigh: try e.optDbl("ciHigh"), excludesZero: try e.bool("excludesZero"), fdrSignificant: try e.bool("fdrSignificant"),
        feverDaysExcluded: try e.int("feverDaysExcluded"), status: status, pValue: try e.optDbl("pValue"),
        adjustedP: try e.optDbl("adjustedP"), byRejected: try e.bool("byRejected"))
}

@Test func falseDiscoveryRateMatchesKotlin() throws {
    let cases = try statsFixture("stats_golden.json").arr("fdr").map { try $0.object() }
    #expect(cases.count == 14)
    for c in cases {
        let p = try c.doubles("p"), q = try c.dbl("q")
        let by = FalseDiscoveryRate.benjaminiYekutieli(p, q: q)
        #expect(by.rejected == (try c.arr("byRejected").map { try $0.bool() }), "BY rejected \(p)")
        #expect(FalseDiscoveryRate.rejected(p, q: q) == (try c.arr("bhRejected").map { try $0.bool() }), "BH rejected \(p)")
        for (a, e) in zip(by.adjusted, try c.doubles("byAdjusted")) { #expect(parityClose(a, e), "BY adjusted \(p)") }
        for (a, e) in zip(FalseDiscoveryRate.adjusted(p), try c.doubles("bhAdjusted")) { #expect(parityClose(a, e), "BH adjusted \(p)") }
    }
}

@Test func movingBlockBootstrapAndDetrendingMatchKotlin() throws {
    let f = try statsFixture("stats_golden.json")
    for (i, c) in try f.arr("bootstrap").map({ try $0.object() }).enumerated() {
        let r = try BlockBootstrapStats.movingBlockBootstrap(
            baselineResiduals: try c.doubles("base"), activeResiduals: try c.doubles("act"), metric: try metric(try c.str("metric")),
            blockLengthDays: try c.int("blockLength"), iterations: try c.int("iterations"), seed: try c.long("seed"))
        try expectBootstrap(r, try c.obj("result"), "bootstrap[\(i)]")
    }
    for (i, c) in try f.arr("detrend").map({ try $0.object() }).enumerated() {
        let series = try c.arr("series").map { p -> DatedMetric in
            let pair = try p.array()
            return DatedMetric(date: try pair[0].string(), value: try pair[1].double())
        }
        let points = try BlockBootstrapStats.detrendCausalTrailingMedian(
            series, windowDays: try c.int("windowDays"), excludedBaselineDates: Set(try c.strings("excluded")),
            fallbackWindowDays: try c.int("fallbackWindowDays"), minPriorDays: try c.int("minPriorDays"), maxGapDays: try c.int("maxGapDays"))
        let expected = try c.arr("points").map { try $0.object() }
        #expect(points.count == expected.count, "detrend[\(i)] size")
        for (p, e) in zip(points, expected) {
            let label = "detrend[\(i)] \(p.date)"
            #expect(try p.date == (try e.str("date")) && p.abstained == (try e.bool("abstained")), "\(label) order / abstained")
            #expect(try p.priorCount == (try e.int("priorCount")) && p.usedFallbackWindow == (try e.bool("usedFallbackWindow")), "\(label)")
            #expect(sameBits(p.rawValue, try e.dbl("rawValue")), "\(label) raw")
            #expect(try parityClose(p.causalBaseline, try e.dbl("causalBaseline")) && parityClose(p.residual, try e.dbl("residual")), "\(label)")
        }
    }
    for (i, c) in try f.arr("estimate").map({ try $0.object() }).enumerated() {
        let series = try c.arr("series").map { p -> DatedMetric in
            let pair = try p.array()
            return DatedMetric(date: try pair[0].string(), value: try pair[1].double())
        }
        let r = try BlockBootstrapStats.estimateDetrendedEffect(
            fullSeries: series, baselineDates: Set(try c.strings("baselineDates")), activeDates: Set(try c.strings("activeDates")),
            metric: try metric(try c.str("metric")), seed: try c.long("seed"), feverDates: Set(try c.strings("feverDates")))
        try expectBootstrap(r, try c.obj("result"), "estimate[\(i)]")
    }
}

@Test func covariateBalanceMatchesKotlin() throws {
    let cases = try statsFixture("stats_golden.json").arr("balance").map { try $0.object() }
    #expect(cases.count == 12)
    for (i, c) in cases.enumerated() {
        let b = JournalCovariateBalance.evaluate(yesDates: try c.strings("yes").map(isoDate), noDates: try c.strings("no").map(isoDate),
                                                 series: try covariates(try c.obj("series")), threshold: try c.dbl("threshold"))
        try expectBalance(b, try c.obj("result"), "balance[\(i)]")
    }
}

@Test func journalImpactMatchesKotlinNeweyWestBootstrapAndBy() throws {
    let cases = try statsFixture("stats_golden.json").arr("impact").map { try $0.object() }
    #expect(cases.count == 3)
    for (ci, c) in cases.enumerated() {
        var outcomes: [String: [PkLocalDate: Double]] = [:]
        let outcomesJson = try c.obj("outcomes")
        for name in outcomesJson.keys { outcomes[name] = try dateSeries(try outcomesJson.v(name)) }
        let rows = try c.arr("rows").map { r -> JournalBehaviorRow in
            let a = try r.array()
            return JournalBehaviorRow(date: try isoDate(try a[0].string()), canonical: try a[1].string(), answeredYes: try a[2].optionalBool(),
                                      displayName: try a[3].string())
        }
        let fever = Set(try c.strings("fever").map(isoDate))
        let result = try JournalImpactEngine.evaluate(
            outcomesByName: outcomes, journalRows: rows, feverDays: fever, seed: try c.long("seed"), bootstrapIterations: try c.int("iterations"),
            fdrQ: try c.dbl("fdrQ"), covariates: try covariates(try c.obj("covariates")), imbalanceThreshold: try c.dbl("threshold"))
        let expected = try c.arr("result").map { try $0.object() }
        #expect(result.count == expected.count, "impact[\(ci)] rows")
        for (k, (r, e)) in zip(result, expected).enumerated() {
            let label = "impact[\(ci)] row \(k) \(r.canonical)/\(r.outcome)"
            let er = try impactRow(e)
            #expect(r.canonical == er.canonical && r.displayName == er.displayName && r.outcome == er.outcome, "\(label) order")
            #expect(r.nYes == er.nYes && r.nNo == er.nNo && r.lagDays == er.lagDays && r.feverDaysExcluded == er.feverDaysExcluded, "\(label)")
            #expect(r.status == er.status && r.excludesZero == er.excludesZero, "\(label) status")
            #expect(r.fdrSignificant == er.fdrSignificant && r.byRejected == er.byRejected, "\(label) FDR")
            #expect(parityClose(r.effectDelta, er.effectDelta) && parityClose(r.ciLow, er.ciLow) && parityClose(r.ciHigh, er.ciHigh),
                    "\(label) effect / CI")
            #expect(parityClose(r.pValue, er.pValue) && parityClose(r.adjustedP, er.adjustedP), "\(label) p")
            try expectBalance(r.balance, try e.obj("balance"), "\(label)")
        }

        for o in try c.arr("observations").map({ try $0.object() }) {
            let name = try o.str("outcome"), canonical = try o.str("canonical"), lag = try o.int("lag")
            let label = "impact[\(ci)] observations \(canonical)/\(name)/lag \(lag)"
            let set = try JournalImpactEngine.extractObservations(outcomeSeries: outcomes[name] ?? [:], journalRows: rows,
                                                                  canonical: canonical, outcome: name, lagDays: lag, feverDays: fever)
            #expect(try set.displayName == (try o.str("displayName")) && set.nYes == (try o.int("nYes")) && set.nNo == (try o.int("nNo")), "\(label)")
            #expect(parityClose(set.meanYesResidual, try o.optDbl("meanYesResidual")), "\(label)")
            #expect(parityClose(set.meanNoResidual, try o.optDbl("meanNoResidual")), "\(label)")
            #expect(parityClose(set.effectDelta, try o.optDbl("effectDelta")), "\(label)")
            #expect(set.feverExcludedDates == Set(try o.strings("feverExcludedDates").map(isoDate)), "\(label)")
            let points = try o.arr("points").map { try $0.array() }
            #expect(set.observations.count == points.count, "\(label)")
            for (p, e) in zip(set.observations, points) {
                #expect(try p.behaviorDate.description == (try e[0].string()) && p.outcomeDate.description == (try e[1].string()), "\(label)")
                #expect(try p.answeredYes == (try e[2].bool()) && sameBits(p.rawValue, try e[3].double()), "\(label)")
                #expect(parityClose(p.residualValue, try e[4].double()), "\(label)")
            }
            let (on, off) = (set.observations.filter(\.answeredYes), set.observations.filter { !$0.answeredYes })
            let (t, pValue) = JournalImpactEngine.neweyWestStudentT(on.map { ($0.behaviorDate, $0.residualValue) },
                                                                     off.map { ($0.behaviorDate, $0.residualValue) })
            #expect(try parityClose(t, try o.dbl("neweyWestT")) && parityClose(pValue, try o.dbl("neweyWestP")), "\(label) Newey-West")
        }
    }
}

private func observation(_ e: OrgJsonObject) throws -> DailyTrialObservation {
    DailyTrialObservation(
        date: try e.str("date"), metricValue: try e.dbl("value"), doseTaken: try e.v("doseTaken").optionalBool(),
        confounders: try e.arr("confounders").map { c in
            guard let t = ConfounderType(rawValue: try c.string()) else { throw FixtureError("confounder") }
            return t
        })
}

private func expectTrial(_ t: TrialRecord, _ e: OrgJsonObject, _ label: String) throws {
    #expect(t.state.rawValue == (try e.str("state")), "\(label) state")
    let p = t.protocolSpec
    #expect(try p.trialId == (try e.str("trialId")) && p.hypothesisId == (try e.str("hypothesisId")), "\(label)")
    #expect(p.hypothesisStatement == (try e.str("hypothesisStatement")), "\(label) statement")
    #expect(try p.competingHypothesis == (try e.str("competingHypothesis")) && p.compound == (try e.str("compound")), "\(label)")
    #expect(try p.doseMg == (try e.dbl("doseMg")) && p.timingRule == (try e.str("timingRule")) && p.notes == (try e.str("notes")), "\(label) protocol")
    #expect(try p.primaryMetric.rawValue == (try e.str("primaryMetric")) && p.expectedDirection.rawValue == (try e.str("expectedDirection")), "\(label)")
    #expect(t.washoutBreachCount == (try e.int("washoutBreachCount")), "\(label) breaches")
    #expect(parityClose(t.adherencePct, try e.dbl("adherencePct")), "\(label) adherence")
    #expect(parityClose(t.baselineConfounderOverlapPct, try e.dbl("baselineConfounderOverlapPct")), "\(label)")
    #expect(parityClose(t.activeConfounderOverlapPct, try e.dbl("activeConfounderOverlapPct")), "\(label)")
    #expect(t.consecutiveCleanWashoutDays == (try e.int("consecutiveCleanWashoutDays")), "\(label) clean days")
    #expect(t.baselineObservations.map(\.date) == (try e.strings("baselineDates")), "\(label) baseline order")
    #expect(t.activeObservations.map(\.date) == (try e.strings("activeDates")), "\(label) active order")
    #expect(t.washoutObservations.map(\.date) == (try e.strings("washoutDates")), "\(label) washout order")
    let transitions = try e.arr("transitions").map { try $0.object() }
    #expect(t.transitions.count == transitions.count, "\(label) transitions")
    for (a, x) in zip(t.transitions, transitions) {
        #expect(try a.from.rawValue == (try x.str("from")) && a.to.rawValue == (try x.str("to")), "\(label) transition")
        #expect(try a.timestampSec == (try x.long("timestampSec")) && a.note == (try x.str("note")), "\(label) note \(a.note)")
    }
    if case .null = try e.v("evidence") {
        #expect(t.evidence == nil, "\(label) evidence")
        return
    }
    let ev = try e.obj("evidence")
    let a = try #require(t.evidence, "\(label) evidence")
    #expect(try a.evidenceId == (try ev.str("evidenceId")) && a.verdict.rawValue == (try ev.str("verdict")), "\(label) verdict")
    try expectBootstrap(a.effect, try ev.obj("effect"), "\(label) effect")
    #expect(try parityClose(a.adherencePct, try ev.dbl("adherencePct")) && parityClose(a.confounderOverlapPct, try ev.dbl("confounderOverlapPct")))
    #expect(a.observedConfounders == Set(try ev.strings("observedConfounders").compactMap(ConfounderType.init(rawValue:))), "\(label)")
    #expect(try a.washoutCleanDays == (try ev.int("washoutCleanDays")) && a.auditedAtEpochSec == (try ev.long("auditedAtEpochSec")), "\(label)")
    #expect(a.rationale == (try ev.str("rationale")), "\(label) rationale \(a.rationale)")
    #expect(try a.singleBlockWarning == (try ev.bool("singleBlockWarning")) && a.requiresCrossover == (try ev.bool("requiresCrossover")), "\(label)")
}

@Test func washoutBreachCountUsesLatestObservationPerDay() throws {
    var trial = try Nof1ProtocolEngine.createFrozenTrial(
        trialId: "T-1", hypothesisId: "H-1", hypothesisStatement: "Test", competingHypothesis: "H0",
        compound: "Test compound", doseMg: 100.0, timingRule: "Pre-bed",
        primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: 1)
    trial.state = .washout
    let breach = DailyTrialObservation(date: "2025-02-06", metricValue: 50.0, doseTaken: true)
    for _ in 0..<3 { trial = try Nof1ProtocolEngine.recordObservation(trial, breach) }
    #expect(trial.washoutBreachCount == 1)

    let correction = DailyTrialObservation(date: breach.date, metricValue: breach.metricValue, doseTaken: false)
    trial = try Nof1ProtocolEngine.recordObservation(trial, correction)
    #expect(trial.washoutBreachCount == 0)
    #expect(trial.consecutiveCleanWashoutDays == 1)
}

@Test func nof1LifecycleAndVerdictsMatchKotlin() throws {
    let cases = try statsFixture("stats_golden.json").arr("nof1").map { try $0.object() }
    #expect(cases.count == 9)
    for (si, c) in cases.enumerated() {
        // The generator's inputs: ids, dose and clocks derive from the scenario index.
        let name = try c.str("name")
        var t = try Nof1ProtocolEngine.createFrozenTrial(
            trialId: "T-\(101 + si)", hypothesisId: "H-\(101 + si)", hypothesisStatement: "Test \(name)", competingHypothesis: "H0",
            compound: "Compound \(name)", doseMg: 100.0 + Double(si), timingRule: "Pre-bed", primaryMetric: try metric(try c.str("metric")),
            expectedDirection: try c.str("direction") == "INCREASE" ? .increase : .decrease, baselineDaysRequired: 14,
            activeDaysRequired: try c.int("activeDaysRequired"), washoutDays: 7, minAdherencePct: 80.0,
            maxConfounderOverlapPct: try c.dbl("maxConfounderOverlapPct"), frozenAtEpochSec: 1_760_000_000 + Int64(si), notes: "",
            crossoverBlocks: try c.int("crossoverBlocks"))
        var now: Int64 = 1_760_000_000 + Int64(si) * 1000
        t = try Nof1ProtocolEngine.beginBaselineGate(t, nowSec: now)
        for o in try c.arr("baseline") { t = try Nof1ProtocolEngine.recordObservation(t, try observation(try o.object())) }
        t = try Nof1ProtocolEngine.recordObservation(t, try observation(try c.obj("baselineFix")))
        now += 1
        t = try Nof1ProtocolEngine.startActiveStack(t, nowSec: now)
        for o in try c.arr("active").reversed() { t = try Nof1ProtocolEngine.recordObservation(t, try observation(try o.object())) }
        now += 1
        t = try Nof1ProtocolEngine.beginWashout(t, nowSec: now)
        for o in try c.arr("washout") { t = try Nof1ProtocolEngine.recordObservation(t, try observation(try o.object())) }
        now += 1
        t = try Nof1ProtocolEngine.enterVerdictAudit(t, nowSec: now)
        now += 1
        let history = try c.arr("history").map { p -> DatedMetric in
            let pair = try p.array()
            return DatedMetric(date: try pair[0].string(), value: try pair[1].double())
        }
        t = try Nof1ProtocolEngine.finalizeVerdict(t, evidenceId: "E-\(101 + si)", fullHistorySeries: history, nowSec: now, seed: try c.long("seed"))
        try expectTrial(t, try c.obj("trial"), "nof1 \(name)")
    }
}

@Test func journalPromotionAndIdsMatchKotlin() throws {
    let f = try statsFixture("stats_golden.json")
    let cases = try f.arr("promote").map { try $0.object() }
    #expect(cases.count == 16)
    for (i, c) in cases.enumerated() {
        let row = try impactRow(try c.obj("row"))
        let label = "promote[\(i)] \(row.outcome)"
        let result = Result {
            try Nof1ProtocolEngine.promoteFromJournalImpact(row, trialId: "T-301", hypothesisId: "H-301", frozenAtEpochSec: 1_760_000_000,
                                                            timingRule: try c.optStr("timingRule"), openBaselineGate: try c.bool("openBaselineGate"))
        }
        if let message = try c.optStr("error") {
            #expect(throws: PkInvalidArgument(message), "\(label)") { try result.get() }
        } else {
            try expectTrial(try result.get(), try c.obj("trial"), "\(label)")
        }
    }

    let ids = try f.obj("nof1Ids")
    let trials = try ids.arr("trialIds").map { pair in
        let p = try pair.array()
        return try Nof1ProtocolEngine.createFrozenTrial(
            trialId: try p[0].string(), hypothesisId: try p[1].string(), hypothesisStatement: "s", competingHypothesis: "c", compound: "x",
            doseMg: 1.0, timingRule: "r", primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: 1)
    }
    let next = [
        Nof1ProtocolEngine.nextMonotonicIdNumber(trials: Array(trials.prefix(1)), evidence: []),
        Nof1ProtocolEngine.nextMonotonicIdNumber(trials: trials, evidence: []),
        Nof1ProtocolEngine.nextMonotonicIdNumber(trials: [], evidence: []),
        Nof1ProtocolEngine.nextMonotonicIdNumber(trials: [], evidence: [], floor: 5),
    ]
    #expect(next == (try ids.arr("next").map { try $0.int() }))
    for pair in try ids.arr("outcomes").map({ try $0.array() }) {
        let outcome = try pair[0].string()
        #expect(Nof1ProtocolEngine.primaryMetricForJournalOutcome(outcome)?.rawValue == (try pair[1].optionalString()), "outcome '\(outcome)'")
    }
}

private func reading(_ json: OrgJson) throws -> BiomarkerReading {
    let a = try json.array()
    return BiomarkerReading(markerKey: try a[0].string(), displayName: try a[1].string(), value: try a[2].double(), unit: try a[3].string(),
                            date: try a[4].string(), labName: try a[5].string(), qualifier: try a[6].string())
}

private func panels(_ json: [OrgJson]) throws -> [BiomarkerPanel] {
    try json.map { try $0.object() }.map { p in
        BiomarkerPanel(panelId: try p.str("panelId"), date: try p.str("date"), labName: try p.str("labName"),
                       readings: try p.arr("readings").map(reading))
    }
}

private func expectPanels(_ actual: [BiomarkerPanel], _ expected: [OrgJson], _ label: String) throws {
    let e = try panels(expected)
    #expect(actual.count == e.count, "\(label) panels")
    for (a, x) in zip(actual, e) {
        #expect(a.panelId == x.panelId && a.date == x.date && a.labName == x.labName, "\(label) panel \(a.panelId)")
        #expect(a.readings.count == x.readings.count, "\(label) \(a.panelId) readings")
        for (r, xr) in zip(a.readings, x.readings) {
            #expect(r.markerKey == xr.markerKey && r.displayName == xr.displayName && r.unit == xr.unit && r.date == xr.date, "\(label) \(r)")
            #expect(r.labName == xr.labName && r.qualifier == xr.qualifier && sameBits(r.value, xr.value), "\(label) \(r)")
        }
    }
}

private func expectDeltas(_ actual: [BiomarkerLongitudinalDelta], _ expected: [OrgJson], _ label: String) throws {
    let e = try expected.map { try $0.object() }
    #expect(actual.count == e.count, "\(label) deltas")
    for (a, x) in zip(actual, e) {
        #expect(try a.markerKey == (try x.str("markerKey")) && a.displayName == (try x.str("displayName")) && a.unit == (try x.str("unit")), "\(label)")
        #expect(try a.latestDate == (try x.str("latestDate")) && sameBits(a.latestValue, try x.dbl("latestValue")), "\(label) \(a.markerKey)")
        #expect(try a.latestBand.rawValue == (try x.str("latestBand")) && a.spec?.key == (try x.optStr("specKey")), "\(label) \(a.markerKey)")
        #expect(try a.previousDate == (try x.optStr("previousDate")) && parityClose(a.previousValue, try x.optDbl("previousValue")), "\(label)")
        #expect(try parityClose(a.absoluteDelta, try x.optDbl("absoluteDelta")) && parityClose(a.percentDelta, try x.optDbl("percentDelta")), "\(label)")
    }
}

@Test func biomarkerVaultMatchesKotlin() throws {
    let v = try statsFixture("stats_golden.json").obj("vault")
    for k in try v.arr("keys").map({ try $0.array() }) {
        let input = try k[0].string()
        #expect(BiomarkerVault.canonicalMarkerKey(input) == (try k[1].string()), "canonicalMarkerKey '\(input)'")
        #expect(BiomarkerVault.specFor(input)?.key == (try k[2].optionalString()), "specFor '\(input)'")
        #expect(BiomarkerVault.normalizedMarkerIdentity(input) == (try k[3].string()), "identity '\(input)'")
    }
    for u in try v.arr("units").map({ try $0.array() }) {
        let input = try u[0].string()
        #expect(BiomarkerVault.canonicalUnitToken(input) == (try u[1].string()), "unit '\(input)'")
        #expect(BiomarkerVault.areUnitsCompatible(input, "mg/dL") == (try u[2].bool()), "unit '\(input)'")
        #expect(BiomarkerVault.areUnitsCompatible(input, "ug/dl") == (try u[3].bool()), "unit '\(input)'")
    }
    for c in try v.arr("classify").map({ try $0.array() }) {
        #expect(BiomarkerVault.classify(try c[0].string(), try c[1].double()).rawValue == (try c[2].string()))
    }
    for f in try v.arr("format").map({ try $0.array() }) {
        let range = ReferenceRange(min: try f[0].optionalDouble(), max: try f[1].optionalDouble())
        #expect(range.format(try f[2].string()) == (try f[3].string()), "format \(range)")
    }
    for d in try v.arr("dedup").map({ try $0.array() }) {
        #expect(BiomarkerVault.readingDedupKey(try reading(d[0])) == (try d[1].string()))
    }
    for (i, c) in try v.arr("csv").map({ try $0.object() }).enumerated() {
        let parsed = BiomarkerVault.parseCsv(try c.str("text"))
        try expectPanels(parsed, try c.arr("panels"), "csv[\(i)]")
        try expectDeltas(BiomarkerVault.computeLongitudinalDeltas(parsed), try c.arr("deltas"), "csv[\(i)]")
    }
    let m = try v.obj("merge")
    let primary = try panels(try m.arr("primary")), secondary = try panels(try m.arr("secondary"))
    let merged = BiomarkerVault.mergePanelsUnitSafe(primaryPanels: primary, secondaryPanels: secondary)
    try expectPanels(merged, try m.arr("merged"), "merge")
    try expectPanels(BiomarkerVault.mergePanelsUnitSafe(primaryPanels: merged, secondaryPanels: secondary), try m.arr("remerged"), "remerge")
    try expectDeltas(BiomarkerVault.computeLongitudinalDeltas(merged), try m.arr("deltas"), "merge")
}
