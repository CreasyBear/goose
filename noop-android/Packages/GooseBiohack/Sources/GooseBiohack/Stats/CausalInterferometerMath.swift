import Foundation
import enum StrandAnalytics.MeanStretch

// `biohack-core` `CausalInterferometerMath.kt` (moved down from the app's `CausalInterferometer` composable): Welch
// interval, AR(1)-VIF, Holm–Bonferroni step-down and the Silverman KDE. `Float` stays `Float` wherever Kotlin uses it and
// every operation keeps Kotlin's order (R6 §1.6 H6); the Holm order is `Double.compareTo` plus index (H4).

public enum MetricPolarity: String, Sendable, Hashable, CaseIterable, Codable {
    case higherIsFavorable = "HIGHER_IS_FAVORABLE", lowerIsFavorable = "LOWER_IS_FAVORABLE"
}

public enum EffectSignalTone: String, Sendable, Hashable, CaseIterable, Codable {
    case neutralSilver = "NEUTRAL_SILVER", favorableEmerald = "FAVORABLE_EMERALD", unfavorableAmber = "UNFAVORABLE_AMBER"
}

public struct WelchEffectSummary: Sendable, Hashable {
    public var meanWith: Float
    public var meanWithout: Float
    public var meanDiff: Float
    public var ciLow: Float
    public var ciHigh: Float
    public var nWith: Int
    public var nWithout: Int
    public var tone: EffectSignalTone
}

/// One `(day or epoch second, value)` point of `InterferometerTabSeries.chronologicalSeries`.
public struct ChronoSample: Sendable, Hashable {
    public var key: Int64
    public var value: Float

    public init(_ key: Int64, _ value: Float) {
        self.key = key
        self.value = value
    }
}

public struct InterferometerTabSeries: Sendable, Hashable {
    public var metricKey: String
    public var withSamples: [Float]
    public var withoutSamples: [Float]
    public var polarity: MetricPolarity
    public var chronologicalSeries: [ChronoSample]

    public init(metricKey: String, withSamples: [Float], withoutSamples: [Float], polarity: MetricPolarity,
                chronologicalSeries: [ChronoSample] = []) {
        self.metricKey = metricKey
        self.withSamples = withSamples
        self.withoutSamples = withoutSamples
        self.polarity = polarity
        self.chronologicalSeries = chronologicalSeries
    }
}

public struct AdjustedInterferometerEffect: Sendable, Hashable {
    public var welch: WelchEffectSummary
    public var lag1Rho: Float
    public var ar1Vif: Float
    public var adjustedCiLow: Float
    public var adjustedCiHigh: Float
    public var rawTwoSidedP: Double
    public var holmAdjustedP: Double
    public var isPowered: Bool
    public var tone: EffectSignalTone
}

/// Median + quartiles summary exposed alongside raw jitter points once calibrated (`CAP-51`).
public struct DistributionSummary: Codable, Sendable, Hashable {
    public var median: Float
    public var q1: Float
    public var q3: Float
    public var iqr: Float

    public init(median: Float, q1: Float, q3: Float, iqr: Float) {
        self.median = median
        self.q1 = q1
        self.q3 = q3
        self.iqr = iqr
    }
}

/// Honest gated interferometer output (`CAP-51`): suppresses `meanDiff`, `adjustedCiLow`, `adjustedCiHigh`,
/// `rawTwoSidedP`, `holmAdjustedP`, and KDE to `nil` until there are enough nights on both sides (`ComparedNights`, `BUILDING n/14`).
/// Zero-variance arms suppress `rawTwoSidedP` to `nil` rather than fabricating `0.0` or `1.0`.
package struct HonestInterferometerEffect: Sendable, Hashable {
    package var metricKey: String
    package var polarity: MetricPolarity
    package var nWith: Int
    package var nWithout: Int
    package var isCalibrated: Bool
    package var status: String
    package var progressLabel: String
    package var meanWith: Float?
    package var meanWithout: Float?
    package var meanDiff: Float?
    package var lag1Rho: Float?
    package var ar1Vif: Float?
    package var adjustedCiLow: Float?
    package var adjustedCiHigh: Float?
    package var rawTwoSidedP: Double?
    package var holmAdjustedP: Double?
    package var tone: EffectSignalTone
    package var withPoints: [Float]
    package var withoutPoints: [Float]
    package var withSummary: DistributionSummary?
    package var withoutSummary: DistributionSummary?
}

/// The nights with a compound and those without it, set against each other. Every page that compares them asks here whether there are enough,
/// and has no number of its own.
public struct ComparedNights: Sendable, Hashable {
    public let nWith: Int
    public let nWithout: Int

    /// With the compound: the nights that are enough for any mean.
    public static let neededWith = CausalInterferometerMath.minNights
    /// Without it: a side is never fewer than the fewest nights that a mean rests on, also when the days are not in a row (`MeanStretch`).
    public static let neededWithout = MeanStretch(days: 0).daysNeeded

    public init(nWith: Int, nWithout: Int) {
        self.nWith = nWith
        self.nWithout = nWithout
    }

    public var isEnough: Bool { nWith >= Self.neededWith && nWithout >= Self.neededWithout }
    /// The side that is waited for: the nights with it first, and once there are enough, those without.
    public var isShortWithout: Bool { nWith >= Self.neededWith && nWithout < Self.neededWithout }
    public var have: Int { isShortWithout ? nWithout : nWith }
    public var need: Int { isShortWithout ? Self.neededWithout : Self.neededWith }
}

public enum CausalInterferometerMath {
    public static let minNights = 14
    private static let bandwidthMinFloor: Float = 1e-4
    private static let z975 = 1.959963984540054
    private static let maxLag1Rho: Float = 0.85

    /// Silverman's rule of thumb `0.9 * min(sd, iqr / 1.34) * n^(-1/5)`, floored at `1e-4` for constant or tiny samples.
    public static func silvermanBandwidth(_ samples: [Float]) -> Float {
        let finite = samples.filter(\.isFinite).map(Double.init).sorted(by: kotlinDoubleLess)
        let n = finite.count
        if n < 2 { return bandwidthMinFloor }

        var sum = 0.0
        for v in finite { sum += v }
        let mean = sum / Double(n)
        var sumSq = 0.0
        for v in finite {
            let d = v - mean
            sumSq += d * d
        }
        let sd = (sumSq / Double(n - 1)).squareRoot()
        let q1 = quantileSorted(finite, 0.25)
        let q3 = quantileSorted(finite, 0.75)
        let iqr = (q3 - q1).coerceAtLeast(0.0)
        let iqrScaled = iqr / 1.34

        let spread: Double
        if sd > 0.0 && iqrScaled > 0.0 {
            spread = kotlinMin(sd, iqrScaled)
        } else if sd > 0.0 {
            spread = sd
        } else if iqrScaled > 0.0 {
            spread = iqrScaled
        } else {
            spread = 0.0
        }
        if spread <= 0.0 { return bandwidthMinFloor }

        let h = 0.9 * spread * pow(Double(n), -0.2)
        guard h.isFinite else { return bandwidthMinFloor }
        let f = Float(h)
        return f < bandwidthMinFloor ? bandwidthMinFloor : f
    }

    /// Gaussian KDE of `samples` at every `grid` point with `silvermanBandwidth`: finite values `>= 0`.
    public static func evaluateSilvermanKde(_ samples: [Float], grid: [Float]) -> [Float] {
        if grid.isEmpty { return [] }
        let finiteSamples = samples.filter(\.isFinite).map(Double.init)
        if finiteSamples.isEmpty { return [Float](repeating: 0, count: grid.count) }

        let rawBandwidth = Double(silvermanBandwidth(samples))
        let isDegenerate = finiteSamples.count < 2 || finiteSamples.allSatisfy { $0 == finiteSamples[0] }
        let gridStep = estimatePositiveGridStep(grid)
        let bandwidth = isDegenerate && gridStep > 0.0 ? kotlinMax(rawBandwidth, gridStep * 0.75) : rawBandwidth

        let norm = 1.0 / (Double(finiteSamples.count) * bandwidth * (2.0 * Double.pi).squareRoot())
        var out = [Float](repeating: 0, count: grid.count)
        for j in grid.indices {
            let x = Double(grid[j])
            if !x.isFinite { continue }
            var acc = 0.0
            for s in finiteSamples {
                let z = (x - s) / bandwidth
                acc += exp(-0.5 * z * z)
            }
            let density = Float(norm * acc)
            out[j] = density.isFinite && density >= 0 ? density : 0
        }
        return out
    }

    /// Hard-gated Silverman KDE (`CAP-51`): returns `nil` while either side is too short (`ComparedNights`).
    package static func evaluateSilvermanKdeIfCalibrated(
        withSamples: [Float],
        withoutSamples: [Float],
        grid: [Float]
    ) -> (densityWith: [Float], densityWithout: [Float], bandwidthWith: Float)? {
        let w = withSamples.filter(\.isFinite)
        let wo = withoutSamples.filter(\.isFinite)
        guard ComparedNights(nWith: w.count, nWithout: wo.count).isEnough, grid.count >= 2 else { return nil }
        let bw = silvermanBandwidth(w)
        return (evaluateSilvermanKde(w, grid: grid), evaluateSilvermanKde(wo, grid: grid), bw)
    }

    static func summarizeDistribution(_ samples: [Float]) -> DistributionSummary? {
        let sorted = samples.filter(\.isFinite).map(Double.init).sorted(by: kotlinDoubleLess)
        guard !sorted.isEmpty else { return nil }
        let q1 = quantileSorted(sorted, 0.25)
        let med = quantileSorted(sorted, 0.50)
        let q3 = quantileSorted(sorted, 0.75)
        return DistributionSummary(median: Float(med), q1: Float(q1), q3: Float(q3), iqr: Float((q3 - q1).coerceAtLeast(0.0)))
    }

    /// Honest CAP-51 evaluation: hard-gates `meanDiff`, `adjustedCiLow`, `adjustedCiHigh`, `rawTwoSidedP`,
    /// and `holmAdjustedP` to `nil` while either side is too short (`ComparedNights`), and exposes raw jitter points
    /// plus median/IQR when calibrated. Zero-variance arms suppress `rawTwoSidedP` to `nil`.
    package static func computeHonestInterferometerEffects(
        _ tabs: [InterferometerTabSeries],
        alpha: Double = 0.05
    ) -> [String: HonestInterferometerEffect] {
        let raw = computeAdjustedInterferometerEffects(tabs, alpha: alpha)
        var out: [String: HonestInterferometerEffect] = [:]
        for tab in tabs {
            guard let effect = raw[tab.metricKey] else { continue }
            let w = tab.withSamples.filter(\.isFinite)
            let wo = tab.withoutSamples.filter(\.isFinite)
            let nights = ComparedNights(nWith: w.count, nWithout: wo.count), calibrated = nights.isEnough
            let wVarZero = w.count >= 2 && w.allSatisfy { $0 == w[0] }
            let woVarZero = wo.count >= 2 && wo.allSatisfy { $0 == wo[0] }
            let zeroVariance = wVarZero && woVarZero
            let progressLabel = "\(calibrated ? "CALIBRATED" : "BUILDING") \(nights.have)/\(nights.need)" + (nights.isShortWithout ? " WITHOUT" : "")
            if calibrated {
                out[tab.metricKey] = HonestInterferometerEffect(
                    metricKey: tab.metricKey,
                    polarity: tab.polarity,
                    nWith: w.count,
                    nWithout: wo.count,
                    isCalibrated: true,
                    status: "CALIBRATED",
                    progressLabel: progressLabel,
                    meanWith: effect.welch.meanWith,
                    meanWithout: effect.welch.meanWithout,
                    meanDiff: effect.welch.meanDiff,
                    lag1Rho: effect.lag1Rho,
                    ar1Vif: effect.ar1Vif,
                    adjustedCiLow: zeroVariance ? nil : effect.adjustedCiLow,
                    adjustedCiHigh: zeroVariance ? nil : effect.adjustedCiHigh,
                    rawTwoSidedP: zeroVariance ? nil : (effect.rawTwoSidedP.isFinite ? effect.rawTwoSidedP : nil),
                    holmAdjustedP: zeroVariance ? nil : (effect.holmAdjustedP.isFinite ? effect.holmAdjustedP : nil),
                    tone: zeroVariance ? .neutralSilver : effect.tone,
                    withPoints: w,
                    withoutPoints: wo,
                    withSummary: summarizeDistribution(w),
                    withoutSummary: summarizeDistribution(wo)
                )
            } else {
                out[tab.metricKey] = HonestInterferometerEffect(
                    metricKey: tab.metricKey,
                    polarity: tab.polarity,
                    nWith: w.count,
                    nWithout: wo.count,
                    isCalibrated: false,
                    status: "BUILDING",
                    progressLabel: progressLabel,
                    meanWith: nil,
                    meanWithout: nil,
                    meanDiff: nil,
                    lag1Rho: nil,
                    ar1Vif: nil,
                    adjustedCiLow: nil,
                    adjustedCiHigh: nil,
                    rawTwoSidedP: nil,
                    holmAdjustedP: nil,
                    tone: .neutralSilver,
                    withPoints: [],
                    withoutPoints: [],
                    withSummary: nil,
                    withoutSummary: nil
                )
            }
        }
        return out
    }

    /// Welch's unequal-variance 95% interval for `meanWith - meanWithout` (Welch–Satterthwaite df, exact Student-t
    /// critical value). The tone is neutral whenever `ciLow <= 0 && ciHigh >= 0`, including `n < 2`.
    public static func computeWelchEffect(withDose: [Float], withoutDose: [Float], polarity: MetricPolarity) -> WelchEffectSummary {
        let w = withDose.filter(\.isFinite).map(Double.init)
        let wo = withoutDose.filter(\.isFinite).map(Double.init)
        let n1 = w.count
        let n2 = wo.count

        if n1 < 2 || n2 < 2 {
            let mean1: Float = n1 > 0 ? Float(kotlinAverage(w)) : 0
            let mean2: Float = n2 > 0 ? Float(kotlinAverage(wo)) : 0
            let diff: Float = n1 > 0 && n2 > 0 ? Float(kotlinAverage(w) - kotlinAverage(wo)) : 0
            let bound = Swift.abs(diff)
            return WelchEffectSummary(meanWith: mean1, meanWithout: mean2, meanDiff: diff, ciLow: -bound, ciHigh: bound, nWith: n1,
                                      nWithout: n2, tone: .neutralSilver)
        }

        let mean1 = kotlinAverage(w)
        let mean2 = kotlinAverage(wo)
        let diff = mean1 - mean2
        let se1Sq = sampleVariance(w, mean1) / Double(n1)
        let se2Sq = sampleVariance(wo, mean2) / Double(n2)
        let seSq = se1Sq + se2Sq

        let ciLow: Float, ciHigh: Float
        if seSq <= 1e-18 {
            ciLow = Float(diff)
            ciHigh = Float(diff)
        } else {
            let se = seSq.squareRoot()
            let dfNum = seSq * seSq
            let dfDen = (se1Sq * se1Sq) / Double(n1 - 1) + (se2Sq * se2Sq) / Double(n2 - 1)
            let df = dfDen > 0.0 ? kotlinMax(1.0, dfNum / dfDen) : Double(n1 + n2 - 2)
            let halfWidth = studentTCritical975(df) * se
            ciLow = Float(diff - halfWidth)
            ciHigh = Float(diff + halfWidth)
        }
        return WelchEffectSummary(meanWith: Float(mean1), meanWithout: Float(mean2), meanDiff: Float(diff), ciLow: ciLow, ciHigh: ciHigh,
                                  nWith: n1, nWithout: n2, tone: classifyEffectTone(ciLow, ciHigh, polarity))
    }

    /// Multi-tab inference adjusted for AR(1) lag-1 autocorrelation (`VIF = (1 + rho) / (1 - rho)`, `rho` in
    /// `[0, 0.85]`), Holm–Bonferroni step-down across all tabs (p-values and simultaneous intervals), and the
    /// power gate (`ComparedNights`). Keyed by `metricKey` (a later duplicate key replaces an earlier one, as in Kotlin).
    public static func computeAdjustedInterferometerEffects(
        _ tabs: [InterferometerTabSeries], minWithNights: Int = ComparedNights.neededWith,
        minWithoutNights: Int = ComparedNights.neededWithout, alpha: Double = 0.05
    ) -> [String: AdjustedInterferometerEffect] {
        if tabs.isEmpty { return [:] }
        let safeAlpha = alpha.isFinite && alpha > 0.0 && alpha < 1.0 ? alpha : 0.05
        let m = tabs.count

        var welchList: [WelchEffectSummary] = []
        var rhoList = [Float](repeating: 0, count: m)
        var vifList = [Float](repeating: 0, count: m)
        var diffs = [Double](repeating: 0, count: m)
        var seSqList = [Double](repeating: 0, count: m)
        var seAdjList = [Double](repeating: 0, count: m)
        var dfList = [Double](repeating: 0, count: m)
        var rawPList = [Double](repeating: 0, count: m)
        var validSampleFlags = [Bool](repeating: false, count: m)

        for (i, tab) in tabs.enumerated() {
            let welch = computeWelchEffect(withDose: tab.withSamples, withoutDose: tab.withoutSamples, polarity: tab.polarity)
            welchList.append(welch)
            let rho = estimateLag1Autocorrelation(tab.chronologicalSeries, tab.withoutSamples)
            let vif = (1 + rho) / (1 - rho)
            rhoList[i] = rho
            vifList[i] = vif

            let w = tab.withSamples.filter(\.isFinite).map(Double.init)
            let wo = tab.withoutSamples.filter(\.isFinite).map(Double.init)
            let n1 = w.count
            let n2 = wo.count

            if n1 >= 2 && n2 >= 2 {
                validSampleFlags[i] = true
                let mean1 = kotlinAverage(w)
                let mean2 = kotlinAverage(wo)
                let diff = mean1 - mean2
                let se1Sq = sampleVariance(w, mean1) / Double(n1)
                let se2Sq = sampleVariance(wo, mean2) / Double(n2)
                let seSq = se1Sq + se2Sq
                let dfNum = seSq * seSq
                let dfDen = (se1Sq * se1Sq) / Double(n1 - 1) + (se2Sq * se2Sq) / Double(n2 - 1)
                let df = seSq > 1e-18 && dfDen > 0.0 ? kotlinMax(1.0, dfNum / dfDen) : Double(n1 + n2 - 2)
                let seAdj = seSq > 1e-18 ? seSq.squareRoot() * Double(vif).squareRoot() : 0.0
                let absT: Double
                if seAdj > 1e-18 {
                    absT = Swift.abs(diff) / seAdj
                } else if Swift.abs(diff) <= 1e-12 {
                    absT = 0.0
                } else {
                    absT = .infinity
                }
                diffs[i] = diff
                seSqList[i] = seSq
                seAdjList[i] = seAdj
                dfList[i] = df
                rawPList[i] = absT.isInfinite ? 0.0 : JournalImpactEngine.studentTTwoSidedP(absT, df)
            } else {
                diffs[i] = Double(welch.meanDiff)
                seSqList[i] = 0.0
                seAdjList[i] = 0.0
                dfList[i] = 1.0
                rawPList[i] = 1.0
            }
        }

        var holmPList = [Double](repeating: 0, count: m)
        var adjCiLowList = [Float](repeating: 0, count: m)
        var adjCiHighList = [Float](repeating: 0, count: m)
        var prevHolmP = 0.0
        var stopRank = -1
        for (rank, idx) in holmOrder(rawPList).enumerated() {
            let rankMultiplier = m - rank
            let stepP = kotlinMin(1.0, rawPList[idx] * Double(rankMultiplier))
            let holmP = kotlinMax(prevHolmP, stepP)
            prevHolmP = holmP
            holmPList[idx] = holmP

            if stopRank < 0 && holmP >= safeAlpha { stopRank = rank }
            let effectiveMultiplier = stopRank < 0 ? rankMultiplier : m - stopRank
            let ciAlpha = (safeAlpha / Double(effectiveMultiplier)).coerceIn(1e-9, 1.0)

            if !validSampleFlags[idx] {
                adjCiLowList[idx] = welchList[idx].ciLow
                adjCiHighList[idx] = welchList[idx].ciHigh
            } else if seSqList[idx] <= 1e-18 {
                let d = Float(diffs[idx])
                adjCiLowList[idx] = d
                adjCiHighList[idx] = d
            } else {
                let halfWidth = studentTCritical(ciAlpha, dfList[idx]) * seAdjList[idx]
                adjCiLowList[idx] = Float(diffs[idx] - halfWidth)
                adjCiHighList[idx] = Float(diffs[idx] + halfWidth)
            }
        }

        var result: [String: AdjustedInterferometerEffect] = [:]
        for (i, tab) in tabs.enumerated() {
            let welch = welchList[i]
            let isPowered = welch.nWith >= max(2, minWithNights) && welch.nWithout >= max(2, minWithoutNights)
            let ciLow = adjCiLowList[i]
            let ciHigh = adjCiHighList[i]
            let holmP = holmPList[i]
            let tone = !isPowered || holmP >= safeAlpha ? EffectSignalTone.neutralSilver : classifyEffectTone(ciLow, ciHigh, tab.polarity)
            result[tab.metricKey] = AdjustedInterferometerEffect(
                welch: welch, lag1Rho: rhoList[i], ar1Vif: vifList[i], adjustedCiLow: ciLow, adjustedCiHigh: ciHigh,
                rawTwoSidedP: rawPList[i], holmAdjustedP: holmP, isPowered: isPowered, tone: tone)
        }
        return result
    }

    /// Holm step-down order: ascending raw p by Kotlin `Double.compareTo` (`-0.0 < 0.0`, NaN last), ties by tab index.
    package static func holmOrder(_ rawP: [Double]) -> [Int] {
        Array(rawP.indices).sorted { a, b in
            if kotlinDoubleLess(rawP[a], rawP[b]) { return true }
            if kotlinDoubleLess(rawP[b], rawP[a]) { return false }
            return a < b
        }
    }

    static func estimateLag1Autocorrelation(_ chronologicalSeries: [ChronoSample], _ withoutSamples: [Float]) -> Float {
        let chronoPairs = buildConsecutiveChronoPairs(chronologicalSeries)
        let pairs: [(Double, Double)]
        if chronoPairs.count >= 3 {
            pairs = chronoPairs
        } else {
            let wo = withoutSamples.filter(\.isFinite).map(Double.init)
            pairs = wo.count >= 4 ? (1..<wo.count).map { (wo[$0 - 1], wo[$0]) } : []
        }
        if pairs.count < 3 { return 0 }

        var sumA = 0.0
        var sumB = 0.0
        for (a, b) in pairs {
            sumA += a
            sumB += b
        }
        let meanA = sumA / Double(pairs.count)
        let meanB = sumB / Double(pairs.count)
        var cov = 0.0
        var varA = 0.0
        var varB = 0.0
        for (a, b) in pairs {
            let da = a - meanA
            let db = b - meanB
            cov += da * db
            varA += da * da
            varB += db * db
        }
        let denom = (varA * varB).squareRoot()
        if !denom.isFinite || denom <= 1e-12 { return 0 }
        let rho = cov / denom
        guard rho.isFinite else { return 0 }
        let f = Float(rho)
        return f < 0 ? 0 : (f > maxLag1Rho ? maxLag1Rho : f)
    }

    private static func buildConsecutiveChronoPairs(_ series: [ChronoSample]) -> [(Double, Double)] {
        var seenKeys = Set<Int64>()
        let clean = series.filter(\.value.isFinite).kotlinSortedBy { $0.key < $1.key }.filter { seenKeys.insert($0.key).inserted }
        if clean.count < 4 { return [] }

        let unitDayDiffs = (1..<clean.count).contains { clean[$0].key &- clean[$0 - 1].key == 1 }
        var out: [(Double, Double)] = []
        for i in 1..<clean.count {
            let diff = clean[i].key &- clean[i - 1].key
            let isConsecutive = unitDayDiffs ? diff == 1 : (82_800...90_000).contains(diff)
            if isConsecutive { out.append((Double(clean[i - 1].value), Double(clean[i].value))) }
        }
        return out
    }

    private static func classifyEffectTone(_ ciLow: Float, _ ciHigh: Float, _ polarity: MetricPolarity) -> EffectSignalTone {
        if !ciLow.isFinite || !ciHigh.isFinite { return .neutralSilver }
        if ciLow <= 0 && ciHigh >= 0 { return .neutralSilver }
        if polarity == .higherIsFavorable { return ciLow > 0 ? .favorableEmerald : .unfavorableAmber }
        return ciHigh < 0 ? .favorableEmerald : .unfavorableAmber
    }

    private static func quantileSorted(_ sorted: [Double], _ p: Double) -> Double {
        let n = sorted.count
        if n == 0 { return 0.0 }
        if n == 1 { return sorted[0] }
        let pos = p * Double(n - 1)
        let lo = Swift.min(Swift.max(pos.kotlinToInt, 0), n - 1)
        let hi = Swift.min(Swift.max(lo + 1, 0), n - 1)
        let frac = pos - Double(lo)
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
    }

    /// `(last - first) / (count - 1)` over the sorted grid with duplicates removed by `Double.equals` (bit equality).
    private static func estimatePositiveGridStep(_ grid: [Float]) -> Double {
        var finite: [Double] = []
        for v in grid.filter(\.isFinite).map(Double.init).sorted(by: kotlinDoubleLess)
        where finite.last.map({ $0.bitPattern != v.bitPattern }) ?? true {
            finite.append(v)
        }
        if finite.count < 2 { return 0.0 }
        return (finite[finite.count - 1] - finite[0]) / Double(finite.count - 1)
    }

    private static func sampleVariance(_ values: [Double], _ mean: Double) -> Double {
        var sumSq = 0.0
        for v in values {
            let d = v - mean
            sumSq += d * d
        }
        return sumSq / Double(values.count - 1)
    }

    private static func studentTCritical975(_ df: Double) -> Double {
        if !df.isFinite || df >= 1000.0 {
            return z975 + (z975 * z975 * z975 + z975) / (4.0 * df.coerceAtLeast(1000.0))
        }
        return studentTCritical(0.05, df)
    }

    static func studentTCritical(_ twoSidedAlpha: Double, _ df: Double) -> Double {
        let safeAlpha = twoSidedAlpha.coerceIn(1e-9, 0.999999)
        let safeDf = df.isFinite && df > 0.0 ? df : 1000.0
        var lo = 0.0
        var hi = 10.0
        while JournalImpactEngine.studentTTwoSidedP(hi, safeDf) > safeAlpha && hi < 1_000_000.0 { hi *= 2.0 }
        for _ in 0..<60 {
            let mid = 0.5 * (lo + hi)
            if JournalImpactEngine.studentTTwoSidedP(mid, safeDf) > safeAlpha { lo = mid } else { hi = mid }
        }
        return 0.5 * (lo + hi)
    }
}
