import Foundation

/// Within-night dropout telemetry. The caller supplies one night's beats, with one optional
/// categorical label per beat. Transitions between different labels contribute only to overall.
package enum NightlyRrGapAudit {
    package struct Beat: Sendable {
        package let timestampSec: Double
        package let rrMs: Double
        let stratum: String?

        /// Proven within-timestamp sequence number, when available.
        package let ordinal: Int?

        package init(timestampSec: Double, rrMs: Double, stratum: String? = nil, ordinal: Int? = nil) {
            self.timestampSec = timestampSec
            self.rrMs = rrMs
            self.stratum = stratum
            self.ordinal = ordinal
        }
    }

    package struct Summary: Equatable, Sendable {
        package let observedBeatCount: Int
        package let estimatedMissingBeats: Int
        package var expectedBeatCount: Int { observedBeatCount + estimatedMissingBeats }
        package var missingFraction: Double? {
            expectedBeatCount > 0 ? Double(estimatedMissingBeats) / Double(expectedBeatCount) : nil
        }
        package fileprivate(set) var mnarRiskFlag = false
        package let exposureSec: Double
        package let gapRunCount: Int
        package let gapDurationSecTotal: Double
        package let gapDurationSecMax: Double
        package let gapDurationP50Sec: Double?
        package let gapDurationP95Sec: Double?
    }

    package struct Result: Equatable, Sendable {
        /// Number of withheld adjacent-beat edges touching an unresolved timestamp group,
        /// including same-timestamp edges. All valid beat events still count as observed.
        package let ambiguousEdgeCount: Int
        package let overall: Summary
        package let strata: [String: Summary]
        /// At least two strata with >=300 s of within-label exposure, differing by >=10 percentage
        /// points in estimated missing fraction. A screening signal, not identification of MNAR.
        package var mnarRiskFlag: Bool { overall.mnarRiskFlag }
    }

    private struct Bucket {
        var observed = 0
        var missing = 0
        var exposure = 0.0
        var gaps = [Double]()

        mutating func add(step: Double, gap: Double, beats: Int) {
            exposure += step
            if gap > 0 {
                gaps.append(gap)
                missing += beats
            }
        }

        var summary: Summary {
            let sorted = gaps.sorted()
            return Summary(observedBeatCount: observed, estimatedMissingBeats: missing, exposureSec: exposure,
                           gapRunCount: gaps.count, gapDurationSecTotal: gaps.reduce(0, +),
                           gapDurationSecMax: sorted.last ?? 0, gapDurationP50Sec: sorted.isEmpty ? nil : StrainScorer.percentile(sorted, 50),
                           gapDurationP95Sec: sorted.isEmpty ? nil : StrainScorer.percentile(sorted, 95))
        }
    }

    /// Count valid beat events (including distinct beats stamped in the same second). Times are
    /// sorted; only finite timestamps in the Int64 epoch-second domain and 300...2000 ms RR enter.
    /// Gap duration excludes the observed closing RR. Divide by the median RR of the two flanking
    /// beats and round down; cap imputation at 24 h per gap while preserving elapsed gap seconds.
    package static func evaluate(_ beats: [Beat]) -> Result {
        let valid = beats.filter {
            abs($0.timestampSec) < Double(Int64.max) && (300...2000).contains($0.rrMs)
        }.sorted {
            if $0.timestampSec != $1.timestampSec { return $0.timestampSec < $1.timestampSec }
            return ($0.ordinal ?? Int.min) < ($1.ordinal ?? Int.min)
        }
        var unresolvedTimes = Set<Double>()
        for (a, b) in zip(valid, valid.dropFirst()) where a.timestampSec == b.timestampSec {
            if a.ordinal == nil || b.ordinal == nil || a.ordinal == b.ordinal {
                unresolvedTimes.insert(a.timestampSec)
            }
        }
        var ambiguousEdgeCount = 0
        var overall = Bucket()
        var strata = [String: Bucket]()
        var previous: Beat?
        for beat in valid {
            overall.observed += 1
            if let label = beat.stratum { strata[label, default: Bucket()].observed += 1 }
            defer { previous = beat }
            if let prev = previous {
                if unresolvedTimes.contains(prev.timestampSec) || unresolvedTimes.contains(beat.timestampSec) {
                    ambiguousEdgeCount += 1
                    continue
                }
                let step = beat.timestampSec - prev.timestampSec
                let rr = beat.rrMs / 1000
                let gap = step > max(3, rr + 2) ? step - rr : 0
                let medianSec = (prev.rrMs + beat.rrMs) / 2000
                let missing = Int(min(gap, 86400) / medianSec)
                overall.add(step: step, gap: gap, beats: missing)
                if let label = beat.stratum, label == prev.stratum {
                    strata[label, default: Bucket()].add(step: step, gap: gap, beats: missing)
                }
            }
        }
        var summaries = strata.mapValues { $0.summary }
        let eligible = summaries.filter { $0.value.exposureSec >= 300 }.mapValues {
            (missing: AnalyticsMagnitude(UInt64($0.estimatedMissingBeats)),
             expected: AnalyticsMagnitude(UInt64($0.expectedBeatCount)))
        }
        if let lowest = eligible.values.min(by: { $0.missing * $1.expected < $1.missing * $0.expected }) {
            for (label, counts) in eligible {
                let excess = counts.missing * lowest.expected - lowest.missing * counts.expected
                summaries[label]?.mnarRiskFlag = 10 * excess >= counts.expected * lowest.expected
            }
        }
        var night = overall.summary
        night.mnarRiskFlag = summaries.values.contains(where: \.mnarRiskFlag)
        return Result(ambiguousEdgeCount: ambiguousEdgeCount, overall: night, strata: summaries)
    }
}
