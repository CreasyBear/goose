import Foundation

package enum ObservatoryMetric: String, Codable, Sendable, CodingKeyRepresentable {
    case hrvMs, rhrBpm, sleepMinutes, deepMinutes, remMinutes, recoveryPct, strain, respRate, skinTempC
}

package struct ObservatoryDayRow: Codable, Sendable {
    package let day: String
    package let metricValues: [ObservatoryMetric: Double]
    package let exposures: Set<String>
    package let confounders: Set<String>
    package let metrologyEpochId: String?
    package let isReliable: Bool

    package init(day: String, metricValues: [ObservatoryMetric: Double], exposures: Set<String>,
                confounders: Set<String> = [], metrologyEpochId: String? = nil, isReliable: Bool = true) {
        self.day = day
        self.metricValues = metricValues
        self.exposures = exposures
        self.confounders = confounders
        self.metrologyEpochId = metrologyEpochId
        self.isReliable = isReliable
    }
}

package struct ObservatoryQueryRequest: Codable, Sendable {
    package let metric: ObservatoryMetric
    package let exposure: String
    package let windowDays: Int
    package let excludeConfounders: Set<String>
    package let minSampleSizePerArm: Int
    package let requireSingleMetrologyEpoch: Bool

    package init(metric: ObservatoryMetric, exposure: String, windowDays: Int,
                excludeConfounders: Set<String> = [], minSampleSizePerArm: Int = 5,
                requireSingleMetrologyEpoch: Bool = false) {
        self.metric = metric
        self.exposure = observatoryKey(exposure)
        self.windowDays = max(1, windowDays)
        self.excludeConfounders = Set(excludeConfounders.map(observatoryKey))
        self.minSampleSizePerArm = max(2, minSampleSizePerArm)
        self.requireSingleMetrologyEpoch = requireSingleMetrologyEpoch
    }

    package init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        try self.init(metric: values.decode(ObservatoryMetric.self, forKey: .metric),
                      exposure: values.decode(String.self, forKey: .exposure),
                      windowDays: values.decode(Int.self, forKey: .windowDays),
                      excludeConfounders: values.decodeIfPresent(Set<String>.self, forKey: .excludeConfounders) ?? [],
                      minSampleSizePerArm: values.decodeIfPresent(Int.self, forKey: .minSampleSizePerArm) ?? 5,
                      requireSingleMetrologyEpoch: values.decodeIfPresent(Bool.self, forKey: .requireSingleMetrologyEpoch) ?? false)
    }
}

package struct ObservatoryArmStats: Codable, Sendable, Equatable {
    package let n: Int
    package let mean: Double?
    package let median: Double?
    package let sampleStdDev: Double?
    package let standardError: Double?
    package let ci95Low: Double?
    package let ci95High: Double?
    package let days: [String]

    fileprivate init(_ samples: [(day: String, value: Double)]) {
        n = samples.count
        days = samples.map(\.day)
        let values = samples.map(\.value).sorted()
        guard let first = values.first, let last = values.last else {
            (mean, median, sampleStdDev, standardError, ci95Low, ci95High) = (nil, nil, nil, nil, nil, nil)
            return
        }
        let middle = values[n / 2]
        if n.isMultiple(of: 2) {
            let lower = values[n / 2 - 1]
            median = lower.sign == middle.sign ? lower + (middle - lower) / 2 : (lower + middle) / 2
        } else {
            median = middle
        }
        // Scale before summing or squaring to keep finite measurements from overflowing intermediates.
        let scale = max(abs(first), abs(last))
        let divisor = scale == 0 ? 1 : scale
        let center = values.reduce(0) { $0 + $1 / divisor } / Double(n)
        let average = center * divisor
        mean = average
        guard n > 1 else {
            (sampleStdDev, standardError, ci95Low, ci95High) = (nil, nil, nil, nil)
            return
        }
        let squares = values.reduce(0) { sum, value in
            let offset = value / divisor - center
            return sum + offset * offset
        }
        let deviation = sqrt(squares / Double(n - 1))
        let error = deviation / sqrt(Double(n)) * divisor
        sampleStdDev = finite(deviation * divisor)
        standardError = finite(error)
        (ci95Low, ci95High) = confidenceInterval(average, error, degreesOfFreedom: Double(n - 1))
    }
}

package struct ObservatoryQueryResult: Codable, Sendable, Equatable {
    package enum Status: Sendable, Equatable {
        case ok
        case insufficientEvidence(reason: String)
    }

    private enum StatusCode: String, Codable, Sendable {
        case ok, insufficientEvidence
    }

    private let statusCode: StatusCode
    private let reason: String?
    package var status: Status {
        statusCode == .ok ? .ok : .insufficientEvidence(reason: reason ?? "unspecified")
    }
    package let exposedArm: ObservatoryArmStats
    package let controlArm: ObservatoryArmStats
    package let deltaMean: Double?
    package let deltaStandardError: Double?
    package let deltaCi95Low: Double?
    package let deltaCi95High: Double?
    package let excludedConfoundedDays: [String]
    package let excludedUnreliableDays: [String]
    package let metrologyEpochsObserved: [String]
    package let warnings: [String]

    private enum CodingKeys: String, CodingKey {
        case statusCode = "status"
        case reason, exposedArm, controlArm, deltaMean, deltaStandardError, deltaCi95Low, deltaCi95High
        case excludedConfoundedDays, excludedUnreliableDays, metrologyEpochsObserved, warnings
    }

    fileprivate init(reason: String?, exposed: ObservatoryArmStats, control: ObservatoryArmStats,
                     confounded: [String], unreliable: [String], epochs: [String], warnings: [String]) {
        exposedArm = exposed
        controlArm = control
        excludedConfoundedDays = confounded
        excludedUnreliableDays = unreliable
        metrologyEpochsObserved = epochs
        self.warnings = warnings

        if let reason {
            self.reason = reason
        } else if let exposedMean = exposed.mean, let controlMean = control.mean,
                  let exposedError = exposed.standardError, let controlError = control.standardError {
            let delta = exposedMean - controlMean
            let error = hypot(exposedError, controlError)
            // Normalize the variance weights before squaring to avoid overflow in Welch–Satterthwaite df.
            let scale = max(exposedError, controlError)
            let exposedWeight = scale == 0 ? 0 : pow(exposedError / scale, 2)
            let controlWeight = scale == 0 ? 0 : pow(controlError / scale, 2)
            let degreesOfFreedom = scale == 0 ? 1 : pow(exposedWeight + controlWeight, 2)
                / (pow(exposedWeight, 2) / Double(exposed.n - 1) + pow(controlWeight, 2) / Double(control.n - 1))
            let interval = confidenceInterval(delta, error, degreesOfFreedom: degreesOfFreedom)
            if let low = interval.0, let high = interval.1 {
                self.reason = nil
                statusCode = .ok
                (deltaMean, deltaStandardError, deltaCi95Low, deltaCi95High) = (delta, error, low, high)
                return
            }
            self.reason = "comparisonOutsideNumericRange"
        } else {
            self.reason = "comparisonOutsideNumericRange"
        }
        statusCode = .insufficientEvidence
        (deltaMean, deltaStandardError, deltaCi95Low, deltaCi95High) = (nil, nil, nil, nil)
    }
}

package enum ObservatoryQuery {
    /// Uses the newest valid supplied day as the inclusive UTC calendar window end, even if that day is excluded.
    package static func evaluate(_ request: ObservatoryQueryRequest, rows: [ObservatoryDayRow]) -> ObservatoryQueryResult {
        let isoDay = Date.ISO8601FormatStyle(timeZone: .gmt).year().month().day().dateSeparator(.dash)
        let dated = rows.compactMap { row -> (ObservatoryDayRow, Date)? in
            guard row.day.utf8.count == 10, let date = try? isoDay.parse(row.day),
                  isoDay.format(date) == row.day else { return nil }
            return (row, date)
        }
        let newest = dated.max { $0.1 < $1.1 }?.1
        var confounded: Set<String> = []
        var unreliable: Set<String> = []
        var invalidMetric: Set<String> = []
        var duplicates: Set<String> = []
        var eligible: [String: (value: Double, exposed: Bool, epoch: String?)] = [:]
        if let newest {
            let windowSeconds = Double(request.windowDays) * 86_400
            for (row, date) in dated where newest.timeIntervalSince(date) < windowSeconds {
                let isConfounded = row.confounders.contains { request.excludeConfounders.contains(observatoryKey($0)) }
                if isConfounded { confounded.insert(row.day) }
                if !row.isReliable { unreliable.insert(row.day) }
                guard row.isReliable, !isConfounded, let value = row.metricValues[request.metric] else { continue }
                guard value.isFinite else {
                    invalidMetric.insert(row.day)
                    continue
                }
                let exposed = row.exposures.contains { observatoryKey($0) == request.exposure }
                if eligible.updateValue((value, exposed, row.metrologyEpochId), forKey: row.day) != nil {
                    duplicates.insert(row.day)
                }
            }
        }
        var exposed: [(String, Double)] = []
        var control: [(String, Double)] = []
        var epochs: Set<String> = []
        for day in eligible.keys.sorted() where !duplicates.contains(day) {
            guard let sample = eligible[day] else { continue }
            if sample.exposed { exposed.append((day, sample.value)) }
            else { control.append((day, sample.value)) }
            if let epoch = sample.epoch { epochs.insert(epoch) }
        }
        let observed = epochs.sorted()
        var warnings: [String] = []
        if dated.count < rows.count { warnings.append("invalidDay: ignored \(rows.count - dated.count) row(s)") }
        if !invalidMetric.isEmpty { warnings.append("nonFiniteMetric: \(invalidMetric.sorted().joined(separator: ", "))") }
        if !duplicates.isEmpty { warnings.append("duplicateDay: \(duplicates.sorted().joined(separator: ", "))") }
        if observed.count > 1 { warnings.append("metrologyEpochSplit: \(observed.joined(separator: ", "))") }

        let reason: String?
        if request.requireSingleMetrologyEpoch, observed.count > 1 { reason = "metrologyEpochSplit" }
        else if !duplicates.isEmpty { reason = "duplicateDay" }
        else if request.exposure.isEmpty { reason = "missingExposure" }
        else if exposed.count < request.minSampleSizePerArm || control.count < request.minSampleSizePerArm {
            reason = "minimumSampleSizePerArm: requires \(request.minSampleSizePerArm), found \(exposed.count) exposed and \(control.count) control"
        } else { reason = nil }
        return ObservatoryQueryResult(reason: reason, exposed: ObservatoryArmStats(exposed),
                                      control: ObservatoryArmStats(control), confounded: confounded.sorted(),
                                      unreliable: unreliable.sorted(), epochs: observed, warnings: warnings)
    }
}

private func observatoryKey(_ key: String) -> String {
    key.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
}

private func finite(_ value: Double) -> Double? {
    value.isFinite ? value : nil
}

// Two-sided Student t multipliers, rounded up; floor fractional degrees of freedom and cap at 30 conservatively.
private let t95: [Double] = [12.7063, 4.3027, 3.1825, 2.7765, 2.5706, 2.4470, 2.3647, 2.3061, 2.2622, 2.2282,
                             2.2010, 2.1789, 2.1604, 2.1448, 2.1315, 2.1200, 2.1099, 2.1010, 2.0931, 2.0860,
                             2.0797, 2.0739, 2.0687, 2.0639, 2.0596, 2.0556, 2.0519, 2.0485, 2.0453, 2.0423]

private func confidenceInterval(_ center: Double, _ error: Double, degreesOfFreedom: Double) -> (Double?, Double?) {
    let index = Int(min(Double(t95.count), max(1, degreesOfFreedom))) - 1
    let margin = t95[index] * error
    guard let low = finite(center - margin), let high = finite(center + margin) else { return (nil, nil) }
    return (low, high)
}
