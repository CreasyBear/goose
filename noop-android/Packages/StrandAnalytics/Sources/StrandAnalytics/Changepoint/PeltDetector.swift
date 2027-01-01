import Foundation

package struct PeltSegment: Sendable, Equatable {
    package let start: Int
    package let end: Int
    package let mean: Double
    /// Population standard deviation within this segment.
    package let stdDev: Double
    package var count: Int { end - start }
}

package struct PeltResult: Sendable, Equatable {
    /// Zero-based indices of the first sample in each new segment (excluding index zero).
    package let changepointIndices: [Int]
    /// Half-open `[start, end)` sample ranges in chronological order.
    package let segments: [PeltSegment]
    /// Penalty per changepoint, in squared sample units.
    package let penalty: Double
    package let prunedCount: Int
}

/// Killick, Fearnhead & Eckley (JASA 2012), using residual sum of squares for a Gaussian
/// mean shift with common variance. Exact penalized segmentation; expected linear time
/// under PELT's pruning assumptions, quadratic in the worst case, with linear storage.
package enum PeltDetector {
    /// Pass a finite, nonnegative penalty to override the default BIC penalty
    /// `log(n) × variance`, where the noise variance is estimated from first differences.
    /// Lengths below five use five. Short, constant, or invalid series return no segments.
    package static func detect(_ series: [Double], penalty: Double? = nil,
                              minSegmentLength: Int = 5) -> PeltResult {
        let empty = PeltResult(changepointIndices: [], segments: [], penalty: 0, prunedCount: 0)
        let n = series.count
        let minimum = max(5, minSegmentLength)
        guard minimum <= n / 2 else { return empty }
        if let penalty, !penalty.isFinite || penalty < 0 { return empty }

        var low = series[0], high = low
        for sample in series {
            guard sample.isFinite else { return empty }
            low = min(low, sample)
            high = max(high, sample)
        }
        guard low < high else { return empty }

        // Center and scale before squaring to keep the prefix cost well-conditioned.
        let center = low * 0.5 + high * 0.5
        let scale = max(center - low, high - center)
        var sum = [0.0], sumSq = [0.0], differences: [Double] = []
        sum.reserveCapacity(n + 1)
        sumSq.reserveCapacity(n + 1)
        if penalty == nil { differences.reserveCapacity(n - 1) }
        var total = 0.0, totalSq = 0.0, last = 0.0
        var sumError = 0.0, squareError = 0.0
        for (index, sample) in series.enumerated() {
            let x = (sample - center) / scale
            sum.append(accumulate(x, total: &total, error: &sumError))
            sumSq.append(accumulate(x * x, total: &totalSq, error: &squareError))
            if penalty == nil, index > 0 { differences.append(abs(x - last)) }
            last = x
        }

        let beta: Double
        let reportedPenalty: Double
        if let penalty {
            // No split can save more than n (normalized samples have magnitude at most one).
            beta = min(penalty / scale / scale, Double(n))
            reportedPenalty = penalty
        } else {
            // Median(|x[i] − x[i-1]|) / (sqrt(2) * Φ⁻¹(0.75)) estimates Gaussian noise σ.
            // First differences keep isolated jumps from inflating the noise variance.
            let sigma = medianMagnitude(&differences) / 0.9538725524089398
            beta = log(Double(n)) * max(sigma * sigma, Double.ulpOfOne)
            reportedPenalty = beta * scale * scale
            guard reportedPenalty.isFinite else { return empty }
        }

        var optimum = Array(repeating: 0.0, count: n + 1)
        var previous = Array(repeating: 0, count: n + 1)
        var candidates = [Candidate(start: 0)]
        var pruned = 0
        for end in minimum...n {
            let newStart = end - minimum
            if newStart >= minimum { candidates.append(Candidate(start: newStart)) }

            var best = Double.infinity
            for i in candidates.indices where candidates[i].retireAt > end {
                let start = candidates[i].start
                let cost = segmentCost(sum: sum, sumSq: sumSq, start: start, end: end)
                let bound = start == 0 ? cost - beta : optimum[start] + cost
                candidates[i].bound = bound
                let objective = start == 0 ? cost : bound + beta
                if objective < best {
                    best = objective
                    previous[end] = start
                }
            }
            optimum[end] = best

            var kept = 0
            let rounding = 8 * Double.ulpOfOne * sumSq[end]
            for i in candidates.indices {
                var candidate = candidates[i]
                if candidate.retireAt <= end { continue }
                // K = 0: SSE on a whole segment is at least the sum of the split SSEs.
                // A new last split at `end` can only dominate from `end + minimum` onward.
                if candidate.retireAt == Int.max, end <= n - minimum, candidate.bound > best + rounding {
                    candidate.retireAt = end + minimum
                }
                candidates[kept] = candidate
                kept += 1
            }
            pruned += candidates.count - kept
            candidates.removeLast(candidates.count - kept)
        }

        var changes: [Int] = [], segments: [PeltSegment] = []
        var end = n
        while end > 0 {
            let start = previous[end]
            let count = Double(end - start)
            let mean = center + scale * ((sum[end] - sum[start]) / count)
            let variance = segmentCost(sum: sum, sumSq: sumSq, start: start, end: end) / count
            segments.append(PeltSegment(start: start, end: end, mean: min(high, max(low, mean)),
                                        stdDev: scale * min(1, variance.squareRoot())))
            if start > 0 { changes.append(start) }
            end = start
        }
        return PeltResult(changepointIndices: changes.reversed(), segments: segments.reversed(),
                          penalty: reportedPenalty, prunedCount: pruned)
    }

    private struct Candidate {
        let start: Int
        var bound = 0.0
        var retireAt = Int.max
    }

    private static func accumulate(_ value: Double, total: inout Double, error: inout Double) -> Double {
        let corrected = value - error
        let next = total + corrected
        error = (next - total) - corrected
        total = next
        return next
    }

    private static func segmentCost(sum: [Double], sumSq: [Double], start: Int, end: Int) -> Double {
        let d = sum[end] - sum[start]
        return max(0, (sumSq[end] - sumSq[start]).addingProduct(-d, d / Double(end - start)))
    }

    /// Select by radix to avoid sorting in the default penalty. Positive Double bit patterns
    /// sort in numeric order; each pass consumes at least one bit of the median's prefix.
    private static func medianMagnitude(_ values: inout [Double]) -> Double {
        let middle = values.count / 2
        var low = 0, high = values.count
        while high - low > 1 {
            var minBits = UInt64.max, maxBits: UInt64 = 0
            for i in low..<high {
                let bits = values[i].bitPattern
                minBits = min(minBits, bits)
                maxBits = max(maxBits, bits)
            }
            let varying = minBits ^ maxBits
            if varying == 0 { break }
            let mask = UInt64(1) << (63 - varying.leadingZeroBitCount)
            var boundary = low
            for i in low..<high where values[i].bitPattern & mask == 0 {
                if i != boundary { values.swapAt(i, boundary) }
                boundary += 1
            }
            if middle < boundary { high = boundary } else { low = boundary }
        }
        let upper = values[middle]
        return values.count.isMultiple(of: 2) ? (values[..<middle].max()! + upper) * 0.5 : upper
    }
}
