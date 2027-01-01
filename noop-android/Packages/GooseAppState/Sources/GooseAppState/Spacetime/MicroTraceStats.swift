import Foundation

// The R-R page's resampler and its full-trace statistics. Both sat in SwiftUI files (`GooseRROscilloscopePlot.envelope`
// and `RRAutonomicFacts`) until Gate 1 R3 P0-1: a chart's min/max/mean buckets and a night's mean interval are
// aggregation maths, and the oracle allows none of it in a view. The views draw and format what these return.

/// One slice of a run as it is drawn: when it starts and ends, the shortest, longest and mean interval in it, and how
/// many beats it stands for.
public struct MicroEnvelopeBucket: Equatable, Sendable {
    public let startOffsetSec: Double
    public let endOffsetSec: Double
    public let lowMs: Double
    public let highMs: Double
    public let meanMs: Double
    public let count: Int

    public init(startOffsetSec: Double, endOffsetSec: Double, lowMs: Double, highMs: Double, meanMs: Double, count: Int) {
        self.startOffsetSec = startOffsetSec
        self.endOffsetSec = endOffsetSec
        self.lowMs = lowMs
        self.highMs = highMs
        self.meanMs = meanMs
        self.count = count
    }

    /// The middle of the slice, where a line through the means places its point.
    public var midOffsetSec: Double { (startOffsetSec + endOffsetSec) * 0.5 }
}

/// What one night's hour of R-R says, taken over every beat before any thinning, so the drawing never changes a fact.
/// Every value with nothing behind it is `nil`, never `0`.
public struct MicroTraceSummary: Equatable, Sendable {
    public let beatCount: Int
    /// Mean of every beat-to-beat interval.
    public let meanRrMs: Double?
    /// Heart rate at the longest and the shortest plausible interval (300–2,500 ms).
    public let lowHeartRateBpm: Double?
    public let highHeartRateBpm: Double?
    /// Share of beats inside deep and REM epochs; `nil` when no epoch in the hour was staged.
    public let deepShare: Double?
    public let remShare: Double?
    public let gapCount: Int
    /// Seconds of the window inside a signal gap.
    public let totalGapSec: Double
    /// The observed share of the window, `0...1`.
    public let coverageFraction: Double
}

extension GooseSpacetimeMicroEngine {
    /// The shortest and longest intervals that count towards the heart-rate range.
    public static let plausibleRrMs: ClosedRange<Double> = 300...2_500

    /// The beats as runs of continuous signal: a new run starts after every gap longer than `gapThresholdSec`.
    public static func runs(_ beats: [MicroRrBeat]) -> [[MicroRrBeat]] {
        guard let first = beats.first else { return [] }
        var runs: [[MicroRrBeat]] = []
        var current = [first]
        for beat in beats.dropFirst() {
            if let previous = current.last, beat.offsetSec - previous.offsetSec > gapThresholdSec {
                runs.append(current)
                current = [beat]
            } else {
                current.append(beat)
            }
        }
        runs.append(current)
        return runs
    }

    /// How many of `maxPoints` a run of `runBeats` out of `totalBeats` gets: its share, never fewer than `minimum`.
    public static func envelopeBudget(runBeats: Int, totalBeats: Int, maxPoints: Int, minimum: Int = 4) -> Int {
        Swift.max(Int(Double(maxPoints) * Double(runBeats) / Double(Swift.max(totalBeats, 1))), minimum)
    }

    /// A run as at most `maxBuckets` slices of consecutive beats, in order: each slice's range and mean.
    public static func envelope(_ run: [MicroRrBeat], maxBuckets: Int) -> [MicroEnvelopeBucket] {
        guard !run.isEmpty else { return [] }
        let size = Swift.max(Int((Double(run.count) / Double(Swift.max(maxBuckets, 1))).rounded(.up)), 1)
        return stride(from: 0, to: run.count, by: size).map { index in
            let slice = run[index..<Swift.min(index + size, run.count)]
            var low = Double.infinity, high = -Double.infinity, sum = 0.0
            for beat in slice {
                low = Swift.min(low, beat.rrMs)
                high = Swift.max(high, beat.rrMs)
                sum += beat.rrMs
            }
            return MicroEnvelopeBucket(
                startOffsetSec: slice[slice.startIndex].offsetSec,
                endOffsetSec: slice[slice.endIndex - 1].offsetSec,
                lowMs: low,
                highMs: high,
                meanMs: sum / Double(slice.count),
                count: slice.count
            )
        }
    }

    /// The full-trace facts, in one `O(n)` pass over the beats and the epochs.
    public static func summary(of trace: MicroNightTrace) -> MicroTraceSummary {
        let beats = trace.beats
        let duration = Swift.max(trace.windowDurationSec, 1)
        let totalGapSec = trace.gaps.reduce(0.0) { acc, gap in
            acc + Swift.max(Swift.min(gap.endOffsetSec, duration) - Swift.max(gap.startOffsetSec, 0), 0)
        }
        guard !beats.isEmpty else {
            return MicroTraceSummary(beatCount: 0, meanRrMs: nil, lowHeartRateBpm: nil, highHeartRateBpm: nil,
                                     deepShare: nil, remShare: nil, gapCount: trace.gaps.count,
                                     totalGapSec: totalGapSec, coverageFraction: 0)
        }
        let epochs = trace.epochs
        let staged = epochs.contains { $0.stage != .unknown }
        var epochIndex = 0
        var sumRr = 0.0
        var shortest = Double.infinity
        var longest = -Double.infinity
        var deepBeats = 0
        var remBeats = 0
        for beat in beats {
            let rr = beat.rrMs
            sumRr += rr
            if plausibleRrMs.contains(rr) {
                shortest = Swift.min(shortest, rr)
                longest = Swift.max(longest, rr)
            }
            guard staged, !epochs.isEmpty else { continue }
            while epochIndex + 1 < epochs.count,
                  epochs[epochIndex].offsetSec + epochs[epochIndex].durationSec <= beat.offsetSec {
                epochIndex += 1
            }
            let epoch = epochs[epochIndex]
            if beat.offsetSec >= epoch.offsetSec && beat.offsetSec < epoch.offsetSec + epoch.durationSec {
                if epoch.stage == .deep { deepBeats += 1 } else if epoch.stage == .rem { remBeats += 1 }
            }
        }
        let count = Double(beats.count)
        let hasRange = shortest.isFinite && longest.isFinite && longest > 0
        let firstOffset = Swift.max(beats.first?.offsetSec ?? 0, 0)
        let lastOffset = Swift.min(beats.last?.offsetSec ?? 0, duration)
        let observed = Swift.max(lastOffset - firstOffset - totalGapSec, 0)
        let coverage = beats.count == 1 ? 1.0 / duration : Swift.min(Swift.max(observed / duration, 0), 1)
        return MicroTraceSummary(
            beatCount: beats.count,
            meanRrMs: sumRr / count,
            lowHeartRateBpm: hasRange ? 60_000.0 / longest : nil,
            highHeartRateBpm: hasRange ? 60_000.0 / shortest : nil,
            deepShare: staged ? Double(deepBeats) / count : nil,
            remShare: staged ? Double(remBeats) / count : nil,
            gapCount: trace.gaps.count,
            totalGapSec: totalGapSec,
            coverageFraction: coverage
        )
    }
}
