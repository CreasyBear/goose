// `BlockBootstrapStats.kt`: strictly causal calendar-day detrending (`cal_day_ex_active`) and the 3-day moving-block
// bootstrap (B = 2000, `kotlin.random.Random(seed)` via `KotlinXorWow`, R6 §1.6 H1). The value types (`PrimaryMetric`,
// `BlockBootstrapResult`, ...) are the store's (`Store/BiohackStoreModels.swift`); this file adds their behaviour.

extension PrimaryMetric {
    public var displayName: String {
        switch self {
        case .hrvMs: "HRV (RMSSD)"
        case .rhrBpm: "Resting HR"
        case .deepSleepMin: "Deep Sleep"
        case .recoveryPct: "Recovery"
        }
    }

    public var unit: String {
        switch self {
        case .hrvMs: "ms"
        case .rhrBpm: "bpm"
        case .deepSleepMin: "min"
        case .recoveryPct: "%"
        }
    }

    /// Practical minimum effect, so statistically tiny shifts are never overstated.
    public var practicalThreshold: Double {
        switch self {
        case .hrvMs: 3.0
        case .rhrBpm: 1.5
        case .deepSleepMin: 10.0
        case .recoveryPct: 5.0
        }
    }

    public var higherIsUsuallyBetter: Bool { self != .rhrBpm }
}

package struct DatedMetric: Sendable, Hashable {
    package var date: String
    package var value: Double

    package init(date: String, value: Double) {
        self.date = date
        self.value = value
    }
}

struct DetrendedPoint: Sendable, Hashable {
    var date: String
    var rawValue: Double
    var causalBaseline: Double
    var residual: Double
    var abstained: Bool = false
    var priorCount: Int = 0
    var usedFallbackWindow: Bool = false
}

extension BlockBootstrapResult {
    var ciExcludesZero: Bool { ciLower95 > 0.0 || ciUpper95 < 0.0 }

    var meetsPracticalThreshold: Bool { Swift.abs(pointEstimate) >= practicalThreshold }

    package func isConfirmedFor(_ direction: EffectDirection) -> Bool {
        switch direction {
        case .increase: ciLower95 > 0.0 && pointEstimate >= practicalThreshold
        case .decrease: ciUpper95 < 0.0 && pointEstimate <= -practicalThreshold
        }
    }

    /// True when the 95% CI rules out a practically meaningful benefit in the expected direction.
    package func isNegativeFor(_ direction: EffectDirection) -> Bool {
        switch direction {
        case .increase:
            ciUpper95 < practicalThreshold && (ciUpper95 < 0.0 || pointEstimate <= 0.0 || ciUpper95 < practicalThreshold * 0.5)
        case .decrease:
            ciLower95 > -practicalThreshold && (ciLower95 > 0.0 || pointEstimate >= 0.0 || ciLower95 > -practicalThreshold * 0.5)
        }
    }
}

package enum BlockBootstrapStats {
    static let defaultTrailingWindowDays = 30
    static let defaultFallbackWindowDays = 60
    static let defaultMinPriorDays = 7
    static let defaultBlockLengthDays = 3
    static let defaultIterations = 2000

    /// Calendar-day trailing rolling-median residuals over `[d - windowDays, d - 1]`, excluding
    /// `excludedBaselineDates`; widens to `fallbackWindowDays` without crossing a wear gap over `maxGapDays`, and abstains
    /// below `minPriorDays`.
    static func detrendCausalTrailingMedian(
        _ series: [DatedMetric],
        windowDays: Int = defaultTrailingWindowDays,
        excludedBaselineDates: Set<String> = [],
        fallbackWindowDays: Int = defaultFallbackWindowDays,
        minPriorDays: Int = defaultMinPriorDays,
        maxGapDays: Int? = nil
    ) throws -> [DetrendedPoint] {
        let maxGapDays = maxGapDays ?? windowDays
        try pkRequire(windowDays >= 1, "windowDays must be >= 1, got \(windowDays)")
        try pkRequire(fallbackWindowDays >= windowDays,
                      "fallbackWindowDays (\(fallbackWindowDays)) must be >= windowDays (\(windowDays))")
        try pkRequire(minPriorDays >= 1, "minPriorDays must be >= 1, got \(minPriorDays)")
        if series.isEmpty { return [] }

        let sorted = series.kotlinSortedBy { String.kotlinLess($0.date, $1.date) }.map { ($0, PkLocalDate(iso: $0.date)) }
        var result: [DetrendedPoint] = []
        result.reserveCapacity(sorted.count)
        var primaryBuf: [Double] = []
        var fallbackBuf: [Double] = []

        for i in sorted.indices {
            let (cur, curDate) = sorted[i]
            primaryBuf.removeAll(keepingCapacity: true)
            fallbackBuf.removeAll(keepingCapacity: true)

            if let curDate {
                var prevObservedDate = curDate
                var j = i - 1
                while j >= 0 {
                    defer { j -= 1 }
                    let (prev, prevDateOrNil) = sorted[j]
                    guard let prevDate = prevDateOrNil else { continue }
                    let stepGap = prevObservedDate.epochDay - prevDate.epochDay
                    if stepGap > Int64(maxGapDays) { break }
                    let ageDays = curDate.epochDay - prevDate.epochDay
                    if ageDays <= 0 { continue }
                    if ageDays > Int64(fallbackWindowDays) { break }
                    prevObservedDate = prevDate
                    if excludedBaselineDates.contains(prev.date) || !prev.value.isFinite { continue }
                    fallbackBuf.append(prev.value)
                    if ageDays <= Int64(windowDays) { primaryBuf.append(prev.value) }
                }
            } else {
                var j = i - 1
                while j >= 0 {
                    defer { j -= 1 }
                    let dist = i - j
                    if dist > fallbackWindowDays { break }
                    let prev = sorted[j].0
                    if excludedBaselineDates.contains(prev.date) || !prev.value.isFinite { continue }
                    fallbackBuf.append(prev.value)
                    if dist <= windowDays { primaryBuf.append(prev.value) }
                }
            }

            if primaryBuf.count >= minPriorDays {
                let baseline = median(primaryBuf)
                result.append(DetrendedPoint(date: cur.date, rawValue: cur.value, causalBaseline: baseline, residual: cur.value - baseline,
                                             abstained: false, priorCount: primaryBuf.count, usedFallbackWindow: false))
            } else if fallbackBuf.count >= minPriorDays {
                let baseline = median(fallbackBuf)
                result.append(DetrendedPoint(date: cur.date, rawValue: cur.value, causalBaseline: baseline, residual: cur.value - baseline,
                                             abstained: false, priorCount: fallbackBuf.count, usedFallbackWindow: true))
            } else {
                result.append(DetrendedPoint(date: cur.date, rawValue: cur.value, causalBaseline: cur.value, residual: 0.0,
                                             abstained: true, priorCount: fallbackBuf.count, usedFallbackWindow: false))
            }
        }
        return result
    }

    /// 3-day moving-block bootstrap of `mean(active) - mean(baseline)`; a fixed `seed` makes it reproducible.
    package static func movingBlockBootstrap(
        baselineResiduals: [Double],
        activeResiduals: [Double],
        metric: PrimaryMetric,
        blockLengthDays: Int = defaultBlockLengthDays,
        iterations: Int = defaultIterations,
        seed: Int64 = 42
    ) throws -> BlockBootstrapResult {
        try pkRequire(!baselineResiduals.isEmpty, "baselineResiduals must not be empty")
        try pkRequire(!activeResiduals.isEmpty, "activeResiduals must not be empty")
        try pkRequire(blockLengthDays >= 1, "blockLengthDays must be >= 1")
        try pkRequire(iterations >= 100, "iterations must be >= 100 for stable 95% CI")
        try pkRequireKotlinInt(blockLengthDays, iterations)

        let baseMean = kotlinAverage(baselineResiduals)
        let actMean = kotlinAverage(activeResiduals)
        let pointEstimate = actMean - baseMean

        var rng = KotlinXorWow(seed: seed)
        var deltas = [Double](repeating: 0.0, count: iterations)
        for iter in 0..<iterations {
            let bSampleMean = try sampleMovingBlockMean(baselineResiduals, blockLengthDays, &rng)
            let aSampleMean = try sampleMovingBlockMean(activeResiduals, blockLengthDays, &rng)
            deltas[iter] = aSampleMean - bSampleMean
        }
        deltas.sort(by: kotlinDoubleLess)

        return BlockBootstrapResult(
            metric: metric, pointEstimate: pointEstimate, ciLower95: try percentileSorted(deltas, 0.025),
            ciUpper95: try percentileSorted(deltas, 0.975), baselineMeanResidual: baseMean, activeMeanResidual: actMean,
            baselineCount: baselineResiduals.count, activeCount: activeResiduals.count, blockLengthDays: blockLengthDays,
            bootstrapIterations: iterations, practicalThreshold: metric.practicalThreshold)
    }

    /// Detrends `fullSeries` (excluding active and fever days from the baseline), drops abstained days, and bootstraps
    /// the baseline vs active residuals.
    package static func estimateDetrendedEffect(
        fullSeries: [DatedMetric],
        baselineDates: Set<String>,
        activeDates: Set<String>,
        metric: PrimaryMetric,
        windowDays: Int = defaultTrailingWindowDays,
        blockLengthDays: Int = defaultBlockLengthDays,
        iterations: Int = defaultIterations,
        seed: Int64 = 42,
        feverDates: Set<String> = []
    ) throws -> BlockBootstrapResult {
        let detrended = try detrendCausalTrailingMedian(fullSeries, windowDays: windowDays,
                                                        excludedBaselineDates: activeDates.union(feverDates))
        let baseRes = detrended.filter { !$0.abstained && baselineDates.contains($0.date) && !feverDates.contains($0.date) }.map(\.residual)
        let actRes = detrended.filter { !$0.abstained && activeDates.contains($0.date) && !feverDates.contains($0.date) }.map(\.residual)
        return try movingBlockBootstrap(baselineResiduals: baseRes, activeResiduals: actRes, metric: metric,
                                        blockLengthDays: blockLengthDays, iterations: iterations, seed: seed)
    }

    static func median(_ values: [Double]) -> Double {
        // Callers only pass non-empty buffers (Kotlin `require`s it).
        let copy = values.sorted(by: kotlinDoubleLess)
        let mid = copy.count / 2
        return copy.count % 2 == 1 ? copy[mid] : (copy[mid - 1] + copy[mid]) / 2.0
    }

    static func percentileSorted(_ sorted: [Double], _ p: Double) throws -> Double {
        try pkRequire(!sorted.isEmpty, "Failed requirement.")
        let clamped = p.coerceIn(0.0, 1.0)
        let idx = clamped * Double(sorted.count - 1)
        let lo = idx.rounded(.down).kotlinToInt
        let hi = idx.rounded(.up).kotlinToInt
        if lo == hi { return sorted[lo] }
        let frac = idx - Double(lo)
        return sorted[lo] + frac * (sorted[hi] - sorted[lo])
    }

    static func sampleMovingBlockMean(_ values: [Double], _ blockLength: Int, _ rng: inout KotlinXorWow) throws -> Double {
        let n = values.count
        let effLen = Swift.min(blockLength, n)
        let maxStart = n - effLen
        var sum = 0.0
        var count = 0
        while count < n {
            let start = maxStart == 0 ? 0 : try rng.nextInt(until: maxStart + 1)
            let take = Swift.min(n - count, effLen)
            for k in 0..<take { sum += values[start + k] }
            count += take
        }
        return sum / Double(n)
    }
}

/// Kotlin `average()` on a `List<Double>` / `DoubleArray`: a left-to-right sum over the count, NaN when empty.
func kotlinAverage(_ values: [Double]) -> Double {
    var sum = 0.0
    for v in values { sum += v }
    return values.isEmpty ? .nan : sum / Double(values.count)
}
