import Foundation
import WhoopProtocol

/// Pure analytics-only workout onset/end trim (`#69`, W5.5).
///
/// Identifies the active core of a recorded workout window `[start, end)` bounded on each trimmed
/// edge by continuous, valid subthreshold heart rate. Fail-closed: returns the original `(start, end)`
/// with `trimmed = false` whenever the resting HR is invalid, no elevated run qualifies, or any
/// removed margin has an invalid sample or `> 10 s` gap.
///
/// Display/analytics only: NEVER modifies persisted `workout` rows or the HRR cessation anchor.
/// Kotlin twin: `com.noop.analytics.WorkoutTrim`.
public enum WorkoutTrim {

    public struct Result: Equatable, Sendable, Encodable {
        public let start: Int
        public let end: Int
        public let trimmed: Bool

        public init(start: Int, end: Int, trimmed: Bool) {
            self.start = start
            self.end = end
            self.trimmed = trimmed
        }
    }

    /// Elevated threshold above resting HR (bpm): `bpm >= restingHR + 30`.
    public static let elevatedAboveRestingBpm: Double = 30.0
    /// Maximum adjacent observation gap (seconds) inside qualified runs and trimmed margins.
    public static let maxGapSeconds: Int = 10
    /// Minimum duration `lastTs - firstTs` (seconds) for a qualified elevated run.
    public static let minQualifiedRunSeconds: Int = 30

    private struct Obs {
        let ts: Int
        let bpm: Int
        let valid: Bool
    }

    public static func trim(
        hr: [HRSample],
        window: Range<Int>,
        restingHR: Double,
        validityEvidence: [Int: StrainScorer.HrValidityEvidence]? = nil
    ) -> Result {
        let untrimmed = Result(start: window.lowerBound, end: window.upperBound, trimmed: false)
        guard window.lowerBound < window.upperBound, restingHR.isFinite, restingHR > 0 else {
            return untrimmed
        }

        let threshold = restingHR + elevatedAboveRestingBpm
        let inWindow = hr
            .filter { $0.ts >= window.lowerBound && $0.ts < window.upperBound }
            .sorted { lhs, rhs in lhs.ts == rhs.ts ? lhs.bpm < rhs.bpm : lhs.ts < rhs.ts }
        guard !inWindow.isEmpty else { return untrimmed }

        // Deduplicate by timestamp: identical duplicates collapse, conflicting same-second BPMs become invalid barriers.
        var obs: [Obs] = []
        obs.reserveCapacity(inWindow.count)
        var i = 0
        while i < inWindow.count {
            let ts = inWindow[i].ts
            let bpm = inWindow[i].bpm
            var j = i + 1
            var conflict = false
            while j < inWindow.count && inWindow[j].ts == ts {
                if inWindow[j].bpm != bpm { conflict = true }
                j += 1
            }
            let v = StrainScorer.evaluateSampleValidity(bpm: bpm, evidence: validityEvidence?[ts], hasConflict: conflict)
            obs.append(Obs(ts: ts, bpm: bpm, valid: !v.knownReject && !v.isUnknown))
            i = j
        }

        // Find maximal runs of valid elevated samples (`bpm >= restingHR + 30`) with adjacent gaps <= 10 s.
        var firstQualifiedStartIdx: Int? = nil
        var lastQualifiedEndIdx: Int? = nil

        var runStartIdx: Int? = nil
        var runEndIdx: Int? = nil

        func closeRun() {
            if let s = runStartIdx, let e = runEndIdx {
                if obs[e].ts - obs[s].ts >= minQualifiedRunSeconds {
                    if firstQualifiedStartIdx == nil { firstQualifiedStartIdx = s }
                    lastQualifiedEndIdx = e
                }
            }
            runStartIdx = nil
            runEndIdx = nil
        }

        for k in obs.indices {
            let o = obs[k]
            let elevated = o.valid && Double(o.bpm) >= threshold
            if !elevated {
                closeRun()
                continue
            }
            if let prevIdx = runEndIdx {
                if o.ts - obs[prevIdx].ts <= maxGapSeconds {
                    runEndIdx = k
                } else {
                    closeRun()
                    runStartIdx = k
                    runEndIdx = k
                }
            } else {
                runStartIdx = k
                runEndIdx = k
            }
        }
        closeRun()

        guard let startIdx = firstQualifiedStartIdx, let endIdx = lastQualifiedEndIdx else {
            return untrimmed
        }

        let candStart = obs[startIdx].ts
        let candEnd = min(window.upperBound, obs[endIdx].ts + 1)
        guard candStart >= window.lowerBound, candEnd <= window.upperBound, candStart < candEnd else {
            return untrimmed
        }
        if candStart == window.lowerBound && candEnd == window.upperBound {
            return untrimmed
        }

        // Validate leading removed margin [window.lowerBound, candStart) when trimming the start.
        if candStart > window.lowerBound {
            // Must have an accepted subthreshold observation immediately preceding startIdx within <= 10 s.
            guard startIdx > 0 else { return untrimmed }
            let prev = obs[startIdx - 1]
            guard prev.valid, Double(prev.bpm) < threshold, candStart - prev.ts <= maxGapSeconds else {
                return untrimmed
            }
            // Margin must start within <= 10 s of window start, have no invalid samples, and no > 10 s gaps.
            guard obs[0].ts - window.lowerBound <= maxGapSeconds else { return untrimmed }
            for k in 0..<startIdx {
                guard obs[k].valid else { return untrimmed }
                if obs[k + 1].ts - obs[k].ts > maxGapSeconds { return untrimmed }
            }
        }

        // Validate trailing removed margin [candEnd, window.upperBound) when trimming the end.
        if candEnd < window.upperBound {
            // Must have an accepted subthreshold observation immediately following endIdx within <= 10 s.
            guard endIdx + 1 < obs.count else { return untrimmed }
            let next = obs[endIdx + 1]
            guard next.valid, Double(next.bpm) < threshold, next.ts - obs[endIdx].ts <= maxGapSeconds else {
                return untrimmed
            }
            // Margin must reach within <= 10 s of window end, have no invalid samples, and no > 10 s gaps.
            guard window.upperBound - obs[obs.count - 1].ts <= maxGapSeconds else { return untrimmed }
            for k in (endIdx + 1)..<obs.count {
                guard obs[k].valid else { return untrimmed }
                if obs[k].ts - obs[k - 1].ts > maxGapSeconds { return untrimmed }
            }
        }

        return Result(start: candStart, end: candEnd, trimmed: true)
    }
}
