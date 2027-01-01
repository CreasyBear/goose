import Foundation

// `JournalImpactEngine.kt`: longitudinal journal-impact estimator. Fever days are excluded on both the behaviour day `d`
// and the outcome day `d + L` (`L` in 0, 1, 2), and the app hands in every rest and sick day as one (`CoreRead.daysLeftOut`);
// outcomes are detrended with `BlockBootstrapStats`; each (behaviour,
// outcome, lag) gets a moving-block bootstrap CI (B = 2000, seed per pair) and a Newey-West lag-1 HAC Student-t p-value;
// effects rank only at `min(nYes, nNo) >= 10`, and Benjamini–Yekutieli at q = 0.10 runs over the whole family.

/// Three-state journal observation: explicit Yes vs No; `answeredYes == nil` (unlogged) days are dropped, never No.
package struct JournalBehaviorRow: Sendable, Hashable {
    package var date: PkLocalDate
    package var canonical: String
    package var answeredYes: Bool?
    package var displayName: String

    package init(date: PkLocalDate, canonical: String, answeredYes: Bool?, displayName: String? = nil) {
        self.date = date
        self.canonical = canonical
        self.answeredYes = answeredYes
        self.displayName = displayName ?? canonical
    }
}

package enum JournalImpactStatus: Sendable, Hashable {
    case building(nYes: Int, nNo: Int, target: Int)
    case ranked
}

/// Disclosure tier enforcing the `min(nYes, nNo) >= 10` effect-withholding gate and Benjamini–Yekutieli FDR significance (`DC-P3FBW-182`).
package enum JournalImpactDisclosure: String, Codable, Sendable, Hashable {
    case withheldBuilding
    case noClearDifference
    case significantEffect
}

package struct JournalImpactRow: Sendable, Hashable {
    package var canonical: String
    package var displayName: String
    package var outcome: String
    package var nYes: Int
    package var nNo: Int
    package var lagDays: Int
    package var effectDelta: Double?
    package var ciLow: Double?
    package var ciHigh: Double?
    package var excludesZero: Bool
    package var fdrSignificant: Bool
    package var feverDaysExcluded: Int
    package var status: JournalImpactStatus
    package var pValue: Double?
    package var adjustedP: Double?
    package var balance: JournalCovariateBalance
    package var byRejected: Bool

    package init(canonical: String, displayName: String, outcome: String, nYes: Int, nNo: Int, lagDays: Int, effectDelta: Double?,
                ciLow: Double?, ciHigh: Double?, excludesZero: Bool, fdrSignificant: Bool, feverDaysExcluded: Int,
                status: JournalImpactStatus? = nil, pValue: Double? = nil, adjustedP: Double? = nil,
                balance: JournalCovariateBalance = JournalCovariateBalance(measures: [], driver: nil), byRejected: Bool? = nil) {
        self.canonical = canonical
        self.displayName = displayName
        self.outcome = outcome
        self.nYes = nYes
        self.nNo = nNo
        self.lagDays = lagDays
        self.effectDelta = effectDelta
        self.ciLow = ciLow
        self.ciHigh = ciHigh
        self.excludesZero = excludesZero
        self.fdrSignificant = fdrSignificant
        self.feverDaysExcluded = feverDaysExcluded
        self.status = status ?? (effectDelta != nil ? .ranked : .building(nYes: nYes, nNo: nNo, target: JournalImpactEngine.minGroupSize))
        self.pValue = pValue
        self.adjustedP = adjustedP
        self.balance = balance
        self.byRejected = byRejected ?? fdrSignificant
    }

    package var isWithheldBelowMinGroup: Bool {
        Swift.min(nYes, nNo) < JournalImpactEngine.minGroupSize || status != .ranked
    }

    package var disclosure: JournalImpactDisclosure {
        if isWithheldBelowMinGroup { return .withheldBuilding }
        return fdrSignificant ? .significantEffect : .noClearDifference
    }
}

package enum JournalImpactEngine {
    static let lagSet = [0, 1, 2]
    package static let minGroupSize = 10
    static let blockLengthDays = BlockBootstrapStats.defaultBlockLengthDays

    private struct CandidateEval {
        var lagDays: Int
        var nYes: Int
        var nNo: Int
        var feverDaysExcluded: Int
        var effectDelta: Double
        var ciLow: Double
        var ciHigh: Double
        var excludesZero: Bool
        var tStat: Double
        var pValue: Double
        var balance: JournalCovariateBalance
    }

    private struct BuildingCandidate {
        var lagDays: Int
        var nYes: Int
        var nNo: Int
        var feverDaysExcluded: Int
        var balance: JournalCovariateBalance
    }

    /// `feverDays` nil says that nobody could read them. It throws `DaysNotLoaded` then, because an empty list means "no finding".
    package static func evaluate(
        outcomesByName: [String: [PkLocalDate: Double]],
        journalRows: [JournalBehaviorRow],
        feverDays: Set<PkLocalDate>? = [],
        seed: Int64 = 42,
        bootstrapIterations: Int = 2000,
        fdrQ: Double = 0.10,
        covariates: [JournalCovariate: [PkLocalDate: Double]] = [:],
        imbalanceThreshold: Double = 0.35,
        followingNightOnly: Bool = false
    ) throws -> [JournalImpactRow] {
        guard let feverDays else { throw DaysNotLoaded() }
        try pkRequire(imbalanceThreshold.isFinite && imbalanceThreshold >= 0.0, "Failed requirement.")
        if outcomesByName.isEmpty || journalRows.isEmpty { return [] }

        // Drop unlogged rows; the last write wins per (canonical, date).
        var displayByCanonical: [String: String] = [:]
        var answersByCanonical: [String: [PkLocalDate: Bool]] = [:]
        for row in journalRows {
            guard let answer = row.answeredYes else { continue }
            displayByCanonical[row.canonical] = row.displayName
            answersByCanonical[row.canonical, default: [:]][row.date] = answer
        }
        if answersByCanonical.isEmpty { return [] }

        let feverIso = Set(feverDays.map(\.description))
        let sortedOutcomes = outcomesByName.keys.sorted(by: String.kotlinLess)
        let sortedCanonicals = answersByCanonical.keys.sorted(by: String.kotlinLess)

        var perPairRanked: [(canonical: String, outcome: String, cands: [CandidateEval])] = []
        var perPairBuilding: [String: [String: BuildingCandidate]] = [:]
        var familyP: [Double] = []

        for outcome in sortedOutcomes {
            let rawSeries = outcomesByName[outcome] ?? [:]
            if rawSeries.isEmpty { continue }
            let datedSeries = datedFinite(rawSeries)
            if datedSeries.isEmpty { continue }

            for canonical in sortedCanonicals {
                let answers = answersByCanonical[canonical] ?? [:]
                let yesDates = answers.filter { $0.value }.keys.sorted()
                let noDates = answers.filter { !$0.value }.keys.sorted()
                let residualByDate = try residuals(datedSeries, activeIso: Set(yesDates.map(\.description)).union(feverIso))

                var rankedCands: [CandidateEval] = []
                var bestBuilding: BuildingCandidate?

                // Constrain the candidate family before ranking and multiple-comparison adjustment.
                for lag in lagSet where !followingNightOnly || lag == 1 {
                    var feverExcluded = Set<PkLocalDate>()
                    func pairs(_ dates: [PkLocalDate]) -> [(PkLocalDate, Double)] {
                        var out: [(PkLocalDate, Double)] = []
                        for d in dates {
                            let outDate = d.plusDays(Int64(lag))
                            if feverDays.contains(d) || feverDays.contains(outDate) {
                                feverExcluded.insert(d)
                                continue
                            }
                            guard let res = residualByDate[outDate] else { continue }
                            out.append((d, res))
                        }
                        return out
                    }
                    let yesPairs = pairs(yesDates)
                    let noPairs = pairs(noDates)
                    let nYes = yesPairs.count
                    let nNo = noPairs.count
                    let balance = JournalCovariateBalance.evaluate(yesDates: yesPairs.map(\.0), noDates: noPairs.map(\.0),
                                                                   series: covariates, threshold: imbalanceThreshold)
                    if Swift.min(nYes, nNo) >= minGroupSize {
                        let yesVals = yesPairs.map(\.1)
                        let noVals = noPairs.map(\.1)
                        let delta = kotlinAverage(yesVals) - kotlinAverage(noVals)
                        let (ciLow, ciHigh) = try movingBlockCi95(noVals: noVals, yesVals: yesVals, blockLengthDays: blockLengthDays,
                                                                  iterations: bootstrapIterations,
                                                                  seed: deterministicSeed(seed, canonical, outcome, lag))
                        let (tStat, pVal) = neweyWestStudentT(yesPairs, noPairs)
                        rankedCands.append(CandidateEval(lagDays: lag, nYes: nYes, nNo: nNo, feverDaysExcluded: feverExcluded.count,
                                                         effectDelta: delta, ciLow: ciLow, ciHigh: ciHigh,
                                                         excludesZero: ciLow > 0.0 || ciHigh < 0.0, tStat: tStat, pValue: pVal,
                                                         balance: balance))
                        familyP.append(pVal)
                    } else if nYes > 0 || nNo > 0 {
                        let cand = BuildingCandidate(lagDays: lag, nYes: nYes, nNo: nNo, feverDaysExcluded: feverExcluded.count,
                                                     balance: balance)
                        if let cur = bestBuilding {
                            let candMin = Swift.min(cand.nYes, cand.nNo)
                            let curMin = Swift.min(cur.nYes, cur.nNo)
                            if candMin > curMin || (candMin == curMin && cand.nYes + cand.nNo > cur.nYes + cur.nNo) { bestBuilding = cand }
                        } else {
                            bestBuilding = cand
                        }
                    }
                }

                perPairRanked.append((canonical, outcome, rankedCands))
                if rankedCands.isEmpty, let bestBuilding { perPairBuilding[canonical, default: [:]][outcome] = bestBuilding }
            }
        }

        let by = FalseDiscoveryRate.benjaminiYekutieli(familyP, q: fdrQ)

        var rows: [JournalImpactRow] = []
        var offset = 0
        for (canonical, outcome, cands) in perPairRanked {
            let displayName = displayByCanonical[canonical] ?? canonical
            if !cands.isEmpty {
                var bestIdx = 0
                for i in 1..<cands.count {
                    let c = cands[i], b = cands[bestIdx]
                    if Swift.abs(c.tStat) > Swift.abs(b.tStat) || (Swift.abs(c.tStat) == Swift.abs(b.tStat) && c.lagDays < b.lagDays) {
                        bestIdx = i
                    }
                }
                let best = cands[bestIdx]
                let famIdx = offset + bestIdx
                rows.append(JournalImpactRow(
                    canonical: canonical, displayName: displayName, outcome: outcome, nYes: best.nYes, nNo: best.nNo,
                    lagDays: best.lagDays, effectDelta: best.effectDelta, ciLow: best.ciLow, ciHigh: best.ciHigh,
                    excludesZero: best.excludesZero, fdrSignificant: by.rejected[famIdx] && best.excludesZero,
                    feverDaysExcluded: best.feverDaysExcluded, status: .ranked, pValue: best.pValue, adjustedP: by.adjusted[famIdx],
                    balance: best.balance, byRejected: by.rejected[famIdx]))
                offset += cands.count
            } else if let b = perPairBuilding[canonical]?[outcome] {
                rows.append(JournalImpactRow(
                    canonical: canonical, displayName: displayName, outcome: outcome, nYes: b.nYes, nNo: b.nNo, lagDays: b.lagDays,
                    effectDelta: nil, ciLow: nil, ciHigh: nil, excludesZero: false, fdrSignificant: false,
                    feverDaysExcluded: b.feverDaysExcluded, status: .building(nYes: b.nYes, nNo: b.nNo, target: minGroupSize),
                    pValue: nil, adjustedP: nil, balance: b.balance))
            }
        }

        return rows.kotlinSortedBy { a, b in
            if a.fdrSignificant != b.fdrSignificant { return a.fdrSignificant }
            let aRanked = a.status == .ranked, bRanked = b.status == .ranked
            if aRanked != bRanked { return aRanked }
            let aAbs = Swift.abs(a.effectDelta ?? 0.0), bAbs = Swift.abs(b.effectDelta ?? 0.0)
            if kotlinDoubleLess(bAbs, aAbs) { return true }
            if kotlinDoubleLess(aAbs, bAbs) { return false }
            if a.outcome != b.outcome { return String.kotlinLess(a.outcome, b.outcome) }
            return String.kotlinLess(a.canonical, b.canonical)
        }
    }

    private static func movingBlockCi95(noVals: [Double], yesVals: [Double], blockLengthDays: Int, iterations: Int,
                                        seed: Int64) throws -> (Double, Double) {
        try pkRequire(iterations >= 0, "Negative array size: \(iterations)")
        var rng = KotlinXorWow(seed: seed)
        var deltas = [Double](repeating: 0.0, count: iterations)
        for i in 0..<iterations {
            let noMean = try BlockBootstrapStats.sampleMovingBlockMean(noVals, blockLengthDays, &rng)
            let yesMean = try BlockBootstrapStats.sampleMovingBlockMean(yesVals, blockLengthDays, &rng)
            deltas[i] = yesMean - noMean
        }
        deltas.sort(by: kotlinDoubleLess)
        return (try BlockBootstrapStats.percentileSorted(deltas, 0.025), try BlockBootstrapStats.percentileSorted(deltas, 0.975))
    }

    /// Newey-West lag-1 HAC variance (Bartlett `w_1 = 0.5`) over consecutive calendar days, Welch–Satterthwaite degrees
    /// of freedom, and the exact two-sided Student-t p-value. Returns `(t, p)`.
    static func neweyWestStudentT(_ yesPairs: [(PkLocalDate, Double)], _ noPairs: [(PkLocalDate, Double)]) -> (Double, Double) {
        let n1 = yesPairs.count
        let n2 = noPairs.count
        if n1 < 2 || n2 < 2 { return (0.0, 1.0) }

        var s1 = 0.0
        for p in yesPairs { s1 += p.1 }
        var s2 = 0.0
        for p in noPairs { s2 += p.1 }
        let m1 = s1 / Double(n1)
        let m2 = s2 / Double(n2)
        let se1Sq = neweyWestLag1Variance(yesPairs, m1) / Double(n1)
        let se2Sq = neweyWestLag1Variance(noPairs, m2) / Double(n2)
        let seSq = se1Sq + se2Sq
        if seSq <= 1e-18 {
            return Swift.abs(m1 - m2) < 1e-12 ? (0.0, 1.0) : (.infinity, 0.0)
        }
        let t = (m1 - m2) / seSq.squareRoot()
        let dfNum = seSq * seSq
        let dfDen = (se1Sq * se1Sq) / Double(n1 - 1) + (se2Sq * se2Sq) / Double(n2 - 1)
        let df = dfDen > 0.0 ? kotlinMax(1.0, dfNum / dfDen) : Double(n1 + n2 - 2)
        return (t, studentTTwoSidedP(Swift.abs(t), df))
    }

    private static func neweyWestLag1Variance(_ series: [(PkLocalDate, Double)], _ mean: Double) -> Double {
        let n = series.count
        if n < 2 { return 0.0 }
        var sumSq = 0.0
        var lag1Cov = 0.0
        for i in 0..<n {
            let e = series[i].1 - mean
            sumSq += e * e
            if i > 0 && series[i].0.epochDay - series[i - 1].0.epochDay == 1 {
                lag1Cov += e * (series[i - 1].1 - mean)
            }
        }
        let gamma0 = sumSq / Double(n - 1)
        let gamma1 = lag1Cov / Double(n - 1)
        // Bartlett weight at lag 1 is 0.5, so 2 * 0.5 * gamma1 = gamma1; floored at gamma0 to stay conservative.
        return kotlinMax(gamma0, gamma0 + gamma1)
    }

    /// Exact two-sided Student-t p-value via the regularized incomplete beta `I_{df/(df + t^2)}(df/2, 1/2)`.
    static func studentTTwoSidedP(_ absT: Double, _ df: Double) -> Double {
        if !absT.isFinite || !df.isFinite || df <= 0.0 { return 1.0 }
        if absT == 0.0 { return 1.0 }
        let x = df / (df + absT * absT)
        return regularizedIncompleteBeta(x, df * 0.5, 0.5).coerceIn(0.0, 1.0)
    }

    private static func regularizedIncompleteBeta(_ x: Double, _ a: Double, _ b: Double) -> Double {
        if x <= 0.0 { return 0.0 }
        if x >= 1.0 { return 1.0 }
        let bt = exp(logGamma(a + b) - logGamma(a) - logGamma(b) + a * log(x) + b * log(1.0 - x))
        if x < (a + 1.0) / (a + b + 2.0) {
            return bt * betaContinuedFraction(x, a, b) / a
        }
        return 1.0 - bt * betaContinuedFraction(1.0 - x, b, a) / b
    }

    /// Modified Lentz continued fraction for the incomplete beta (Numerical Recipes).
    private static func betaContinuedFraction(_ x: Double, _ a: Double, _ b: Double) -> Double {
        let maxIter = 200
        let eps = 3.0e-12
        let fpMin = 1.0e-30
        let qab = a + b
        let qap = a + 1.0
        let qam = a - 1.0
        var c = 1.0
        var d = 1.0 - qab * x / qap
        if Swift.abs(d) < fpMin { d = fpMin }
        d = 1.0 / d
        var h = d
        for mi in 1...maxIter {
            let m = Double(mi)
            let m2 = Double(2 * mi)
            var aa = m * (b - m) * x / ((qam + m2) * (a + m2))
            d = 1.0 + aa * d
            if Swift.abs(d) < fpMin { d = fpMin }
            c = 1.0 + aa / c
            if Swift.abs(c) < fpMin { c = fpMin }
            d = 1.0 / d
            h *= d * c
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
            d = 1.0 + aa * d
            if Swift.abs(d) < fpMin { d = fpMin }
            c = 1.0 + aa / c
            if Swift.abs(c) < fpMin { c = fpMin }
            d = 1.0 / d
            let del = d * c
            h *= del
            if Swift.abs(del - 1.0) < eps { break }
        }
        return h
    }

    /// Lanczos log-Gamma (`g = 7`).
    private static func logGamma(_ z: Double) -> Double {
        let coeffs: [Double] = [
            0.99999999999980993, 676.5203681218851, -1259.1392167224028, 771.32342877765313, -176.61502916214059,
            12.507343278686905, -0.13857109526572012, 9.9843695780195716e-6, 1.5056327351493116e-7,
        ]
        let x = z - 1.0
        var ag = coeffs[0]
        for i in 1..<coeffs.count { ag += coeffs[i] / (x + Double(i)) }
        let t = x + 7.5
        return 0.5 * log(2.0 * Double.pi) + (x + 0.5) * log(t) - t + log(ag)
    }

    package struct ObservationPoint: Sendable, Hashable {
        package var behaviorDate: PkLocalDate
        package var outcomeDate: PkLocalDate
        package var answeredYes: Bool
        package var rawValue: Double
        package var residualValue: Double
    }

    package struct ObservationSet: Sendable, Hashable {
        package var canonical: String
        package var displayName: String
        package var outcome: String
        package var lagDays: Int
        package var observations: [ObservationPoint]
        package var feverExcludedDates: Set<PkLocalDate>
        package var nYes: Int
        package var nNo: Int
        package var meanYesResidual: Double?
        package var meanNoResidual: Double?
        package var effectDelta: Double?
    }

    /// The observations behind one `evaluate` cell, through the same detrending, lag and fever path, so drill-downs match
    /// its `nYes`, `nNo` and `effectDelta`.
    package static func extractObservations(
        outcomeSeries: [PkLocalDate: Double],
        journalRows: [JournalBehaviorRow],
        canonical: String,
        outcome: String,
        lagDays: Int,
        feverDays: Set<PkLocalDate>? = []
    ) throws -> ObservationSet {
        guard let feverDays else { throw DaysNotLoaded() }
        var displayName = canonical
        var answers: [PkLocalDate: Bool] = [:]
        for row in journalRows where row.canonical == canonical {
            guard let answer = row.answeredYes else { continue }
            displayName = row.displayName
            answers[row.date] = answer
        }
        let datedSeries = datedFinite(outcomeSeries)
        if datedSeries.isEmpty || answers.isEmpty {
            return ObservationSet(canonical: canonical, displayName: displayName, outcome: outcome, lagDays: lagDays, observations: [],
                                  feverExcludedDates: [], nYes: 0, nNo: 0, meanYesResidual: nil, meanNoResidual: nil, effectDelta: nil)
        }
        let feverIso = Set(feverDays.map(\.description))
        let yesDates = answers.filter { $0.value }.keys.sorted()
        let noDates = answers.filter { !$0.value }.keys.sorted()
        let residualByDate = try residuals(datedSeries, activeIso: Set(yesDates.map(\.description)).union(feverIso))

        var obs: [ObservationPoint] = []
        var feverExcluded = Set<PkLocalDate>()
        var yesSum = 0.0, yesCount = 0, noSum = 0.0, noCount = 0
        for (dates, yes) in [(yesDates, true), (noDates, false)] {
            for d in dates {
                let outDate = d.plusDays(Int64(lagDays))
                if feverDays.contains(d) || feverDays.contains(outDate) {
                    feverExcluded.insert(d)
                    continue
                }
                guard let res = residualByDate[outDate], let raw = outcomeSeries[outDate], raw.isFinite else { continue }
                obs.append(ObservationPoint(behaviorDate: d, outcomeDate: outDate, answeredYes: yes, rawValue: raw, residualValue: res))
                if yes { yesSum += res; yesCount += 1 } else { noSum += res; noCount += 1 }
            }
        }
        obs = obs.kotlinSortedBy { $0.outcomeDate < $1.outcomeDate }
        let meetsMinGroup = yesCount >= minGroupSize && noCount >= minGroupSize
        let meanYes = meetsMinGroup ? yesSum / Double(yesCount) : nil
        let meanNo = meetsMinGroup ? noSum / Double(noCount) : nil
        let delta = meanYes.flatMap { y in meanNo.map { y - $0 } }
        return ObservationSet(canonical: canonical, displayName: displayName, outcome: outcome, lagDays: lagDays, observations: obs,
                              feverExcludedDates: feverExcluded, nYes: yesCount, nNo: noCount, meanYesResidual: meanYes,
                              meanNoResidual: meanNo, effectDelta: delta)
    }

    /// `entries.filter { finite }.sortedBy { it.key }.map { DatedMetric(it.key.toString(), it.value) }`.
    private static func datedFinite(_ series: [PkLocalDate: Double]) -> [DatedMetric] {
        series.filter { $0.value.isFinite }.sorted { $0.key < $1.key }.map { DatedMetric(date: $0.key.description, value: $0.value) }
    }

    /// Non-abstained, finite residuals by date, detrended with active (Yes) and fever days excluded from the baseline.
    private static func residuals(_ datedSeries: [DatedMetric], activeIso: Set<String>) throws -> [PkLocalDate: Double] {
        let detrended = try BlockBootstrapStats.detrendCausalTrailingMedian(
            datedSeries, windowDays: BlockBootstrapStats.defaultTrailingWindowDays, excludedBaselineDates: activeIso,
            fallbackWindowDays: BlockBootstrapStats.defaultFallbackWindowDays, minPriorDays: BlockBootstrapStats.defaultMinPriorDays,
            maxGapDays: BlockBootstrapStats.defaultTrailingWindowDays)
        var out: [PkLocalDate: Double] = [:]
        for pt in detrended where !pt.abstained && pt.residual.isFinite {
            if let d = PkLocalDate(iso: pt.date) { out[d] = pt.residual }
        }
        return out
    }

    /// `h = h * 31 + ch.code` over UTF-16 code units, with Kotlin `Long` wrap-around.
    static func deterministicSeed(_ baseSeed: Int64, _ canonical: String, _ outcome: String, _ lag: Int) -> Int64 {
        var h = baseSeed
        for ch in canonical.utf16 { h = h &* 31 &+ Int64(ch) }
        h = h &* 31 &+ 7
        for ch in outcome.utf16 { h = h &* 31 &+ Int64(ch) }
        return h &* 31 &+ Int64(lag)
    }
}
