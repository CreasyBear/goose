import Foundation

/// Friel aerobic decoupling using synchronous, quality-screened one-second observations.
package enum WorkoutDecoupling {
    package struct Sample: Sendable {
        package let timestampSec: Int
        package let value: Double
        package init(timestampSec: Int, value: Double) {
            self.timestampSec = timestampSec
            self.value = value
        }
    }

    package enum Workload: Sendable {
        /// Speed in m/s (higher is faster).
        case paceMetersPerSec([Sample])
        case powerWatts([Sample])
    }
    package enum Reason: Equatable, Sendable {
        case missingWorkload, invalidWindow, insufficientDuration, insufficientCoverage, dropout, variableWorkload
        case unrepresentableEfficiency
    }
    package enum Band: Equatable, Sendable { case wellCoupled, moderateDrift, significantDecoupling }
    package struct Evidence: Equatable, Sendable {
        package let window: Range<Int>
        package let efFirstHalf: Double
        package let efSecondHalf: Double
        package let decouplingPct: Double
        package let band: Band
        package let firstHalfCoveragePct: Double
        package let secondHalfCoveragePct: Double
    }
    package enum Result: Equatable, Sendable { case unavailable(Reason), available(Evidence) }

    /// Both streams use the same integer-second clock. A conflicting duplicate invalidates that
    /// second; identical duplicates count once. No interpolation or last-value carry forward.
    private static func seconds(_ samples: [Sample], in window: Range<Int>, valid: (Double) -> Bool) -> [Int: Double] {
        var values = [Int: Double]()
        for sample in samples where window.contains(sample.timestampSec) && valid(sample.value) {
            if let existing = values[sample.timestampSec], existing != sample.value {
                values[sample.timestampSec] = .nan
            } else {
                values[sample.timestampSec] = sample.value
            }
        }
        return values
    }

    // Each accepted binary64 input is an integer significand times 2^unitExponent.
    // Normal and subnormal values share a common exact unit in each aligned stream.
    private static func unitExponent(_ value: Double) -> Int {
        max(1, Int(value.exponentBitPattern)) - 1075
    }

    private static func significand(_ value: Double) -> AnalyticsMagnitude {
        let implicitBit: UInt64 = value.isNormal ? 1 << 52 : 0
        return AnalyticsMagnitude(value.significandBitPattern | implicitBit)
    }

    private struct Half {
        let count: AnalyticsMagnitude
        var loadSum: AnalyticsMagnitude = 0
        var hrSum: AnalyticsMagnitude = 0
        var squareSum: AnalyticsMagnitude = 0

        init(times: ArraySlice<Int>, heartRate: [Int: Double], workload: [Int: Double],
             loadUnit: Int, hrUnit: Int) {
            count = AnalyticsMagnitude(UInt64(times.count))
            for t in times {
                let load = workload[t]!, hr = heartRate[t]!
                let mantissa = significand(load)
                let shift = unitExponent(load) - loadUnit
                loadSum += mantissa.shifted(shift)
                squareSum += (mantissa * mantissa).shifted(2 * shift)
                hrSum += significand(hr).shifted(unitExponent(hr) - hrUnit)
            }
        }

        // Rearrangement of population CV² <= 9/400.
        var steady: Bool { 400 * count * squareSum <= 409 * loadSum * loadSum }
    }

    /// Half-open workout bounds are supplied independently of the sensor data so missing edges
    /// remain measurable. Split elapsed time at the whole-second midpoint after trimming warmup.
    package static func evaluate(heartRate: [Sample], workload: Workload?, window: Range<Int>, warmupSec: Int = 0) -> Result {
        guard let workload else { return .unavailable(.missingWorkload) }
        let (span, overflow) = window.upperBound.subtractingReportingOverflow(window.lowerBound)
        guard !overflow, warmupSec >= 0, warmupSec <= span else { return .unavailable(.invalidWindow) }
        let duration = span - warmupSec
        guard duration >= 1200 else { return .unavailable(.insufficientDuration) }
        let trimmed = (window.lowerBound + warmupSec)..<window.upperBound
        let split = trimmed.lowerBound + duration / 2
        let samples: [Sample]
        switch workload {
        case .paceMetersPerSec(let series), .powerWatts(let series): samples = series
        }
        let hr = seconds(heartRate, in: trimmed) { (30...220).contains($0) }
        let load = seconds(samples, in: trimmed) { $0.isFinite && $0 > 0 }
        let aligned = hr.keys.filter { hr[$0]!.isFinite && load[$0]?.isFinite == true }.sorted()
        guard let last = aligned.last else { return .unavailable(.insufficientCoverage) }

        var previous = trimmed.lowerBound
        let maxGap = Int(StrainScorer.maxSampleGapMin * 60)
        for t in aligned {
            guard t - previous <= maxGap else { return .unavailable(.dropout) }
            previous = t
        }
        guard trimmed.upperBound - 1 - last <= maxGap else { return .unavailable(.dropout) }
        let middle = aligned.firstIndex { $0 >= split } ?? aligned.endIndex
        let firstTimes = aligned[..<middle], secondTimes = aligned[middle...]
        let coverage1 = 100 * Double(firstTimes.count) / Double(duration / 2)
        let coverage2 = 100 * Double(secondTimes.count) / Double(duration - duration / 2)
        guard min(coverage1, coverage2) >= 80 else { return .unavailable(.insufficientCoverage) }
        // Compare the exact IEEE-754 inputs. 2.5 -> 2.875 and 100 -> 115 are exactly
        // 15%; the Double literal 3.45 is above the exact 15% limit starting at 3.
        let loadUnit = aligned.lazy.map { unitExponent(load[$0]!) }.min()!
        let hrUnit = aligned.lazy.map { unitExponent(hr[$0]!) }.min()!
        let first = Half(times: firstTimes, heartRate: hr, workload: load, loadUnit: loadUnit, hrUnit: hrUnit)
        let second = Half(times: secondTimes, heartRate: hr, workload: load, loadUnit: loadUnit, hrUnit: hrUnit)
        let mean1 = first.loadSum * second.count
        let mean2 = second.loadSum * first.count
        guard first.steady, second.steady, 17 * mean1 <= 20 * mean2, 20 * mean2 <= 23 * mean1 else {
            return .unavailable(.variableWorkload)
        }

        // EF2 / EF1 = b/a. Common binary scales cancel before any conversion to Double.
        let a = first.loadSum * second.hrSum
        let b = second.loadSum * first.hrSum
        let aboveFive = 20 * b < 19 * a
        let belowTen = 10 * b > 9 * a
        let band: Band
        let drift: Double
        if 20 * b == 19 * a {
            (band, drift) = (.moderateDrift, 5)
        } else if 10 * b == 9 * a {
            (band, drift) = (.moderateDrift, 10)
        } else {
            band = !aboveFive ? .wellCoupled : belowTen ? .moderateDrift : .significantDecoupling
            let difference = max(a, b) - min(a, b)
            let magnitude = (100 * difference).ratio(to: a)
            let rounded = a >= b ? magnitude : -magnitude
            // A strict neighbor can round to the boundary itself; report the adjacent
            // representable value on its exact side to preserve the published band.
            if rounded == 5 { drift = aboveFive ? rounded.nextUp : rounded.nextDown }
            else if rounded == 10 { drift = belowTen ? rounded.nextDown : rounded.nextUp }
            else { drift = rounded }
        }
        let ef1 = first.loadSum.ratio(to: first.hrSum, scale: loadUnit - hrUnit)
        let ef2 = second.loadSum.ratio(to: second.hrSum, scale: loadUnit - hrUnit)
        guard ef1 > 0, ef2 > 0, ef1.isFinite, ef2.isFinite else { return .unavailable(.unrepresentableEfficiency) }
        return .available(Evidence(window: trimmed, efFirstHalf: ef1, efSecondHalf: ef2,
                                   decouplingPct: drift, band: band, firstHalfCoveragePct: coverage1,
                                   secondHalfCoveragePct: coverage2))
    }
}

/// Nonnegative, little-endian base-2^32 integer for exact count and binary64 cross-products.
/// A word product, one existing word and the carry fit in a UInt64 (at most 2^64 - 1).
struct AnalyticsMagnitude: Comparable, ExpressibleByIntegerLiteral {
    private var words: [UInt32]

    private init(words: [UInt32]) {
        self.words = words
        while self.words.last == 0 { self.words.removeLast() }
    }

    init(_ n: UInt64) {
        self.init(words: [UInt32(truncatingIfNeeded: n), UInt32(n >> 32)])
    }

    init(integerLiteral n: UInt64) { self.init(n) }

    static func < (lhs: Self, rhs: Self) -> Bool {
        if lhs.words.count != rhs.words.count { return lhs.words.count < rhs.words.count }
        return lhs.words.reversed().lexicographicallyPrecedes(rhs.words.reversed())
    }

    static func += (lhs: inout Self, rhs: Self) {
        if lhs.words.count < rhs.words.count {
            lhs.words.append(contentsOf: repeatElement(0, count: rhs.words.count - lhs.words.count))
        }
        var carry: UInt64 = 0
        for i in lhs.words.indices {
            if i >= rhs.words.count && carry == 0 { break }
            let addend = i < rhs.words.count ? UInt64(rhs.words[i]) : 0
            let sum = UInt64(lhs.words[i]) + addend + carry
            lhs.words[i] = UInt32(truncatingIfNeeded: sum)
            carry = sum >> 32
        }
        if carry != 0 { lhs.words.append(UInt32(carry)) }
    }

    // Callers order the operands before subtraction.
    static func - (lhs: Self, rhs: Self) -> Self {
        precondition(lhs >= rhs)
        var words = lhs.words
        var borrow: UInt32 = 0
        for i in words.indices {
            let other = i < rhs.words.count ? rhs.words[i] : 0
            let (difference, borrowed) = words[i].subtractingReportingOverflow(other)
            let (result, borrowedCarry) = difference.subtractingReportingOverflow(borrow)
            words[i] = result
            borrow = borrowed || borrowedCarry ? 1 : 0
        }
        return Self(words: words)
    }

    static func * (lhs: Self, rhs: Self) -> Self {
        var words = [UInt32](repeating: 0, count: lhs.words.count + rhs.words.count)
        for (i, a) in lhs.words.enumerated() where a != 0 {
            var carry: UInt64 = 0
            for (j, b) in rhs.words.enumerated() {
                let value = UInt64(a) * UInt64(b) + UInt64(words[i + j]) + carry
                words[i + j] = UInt32(truncatingIfNeeded: value)
                carry = value >> 32
            }
            words[i + rhs.words.count] = UInt32(carry)
        }
        return Self(words: words)
    }

    func shifted(_ bits: Int) -> Self {
        precondition(bits >= 0)
        guard bits > 0, !words.isEmpty else { return self }
        var result = [UInt32](repeating: 0, count: bits / 32)
        var carry: UInt64 = 0
        for word in words {
            let value = (UInt64(word) << (bits % 32)) | carry
            result.append(UInt32(truncatingIfNeeded: value))
            carry = value >> 32
        }
        if carry != 0 { result.append(UInt32(carry)) }
        return Self(words: result)
    }

    private var bitCount: Int {
        guard let top = words.last else { return 0 }
        return 32 * words.count - top.leadingZeroBitCount
    }

    /// Round (self / denominator) × 2^scale once, ties to even, including subnormal results.
    func ratio(to denominator: Self, scale: Int = 0) -> Double {
        precondition(!denominator.words.isEmpty)
        guard !words.isEmpty else { return 0 }
        var exponent = bitCount - denominator.bitCount
        if shifted(max(0, -exponent)) < denominator.shifted(max(0, exponent)) { exponent -= 1 }
        let unit = max(-1074, exponent + scale - 52)
        var remainder = shifted(max(0, scale - unit))
        let divisor = denominator.shifted(max(0, unit - scale))
        var significand: UInt64 = 0
        // The choice of unit bounds the quotient to 53 bits.
        for bit in stride(from: remainder.bitCount - divisor.bitCount, through: 0, by: -1) {
            let place = divisor.shifted(bit)
            if remainder >= place {
                remainder = remainder - place
                significand |= 1 << bit
            }
        }
        let twice = remainder.shifted(1)
        if twice > divisor || (twice == divisor && !significand.isMultiple(of: 2)) { significand += 1 }
        return Double(sign: .plus, exponent: unit, significand: Double(significand))
    }
}
