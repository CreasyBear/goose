import Foundation
import WhoopProtocol

/// Heart-rate recovery after a sufficiently intense workout (#516).
///
/// The engine deliberately works from the recorded HR stream rather than the workout's editable summary
/// fields. It looks for sustained Zone-3-or-higher effort near the end of the session, takes the highest
/// recorded HR in the final 30 seconds as the cessation value, then compares it with robust median readings
/// around 1, 2 and 5 minutes after the workout ended.
///
/// Missing post-workout coverage stays nil. The engine never interpolates across a gap or turns a missing
/// reading into zero, which is important when a strap disconnects as the workout ends.
public enum HeartRateRecovery {
    public struct Result: Equatable, Sendable {
        public let endHR: Int
        public let after1Minute: Int?
        public let after2Minutes: Int?
        public let after5Minutes: Int?

        public init(endHR: Int, after1Minute: Int?, after2Minutes: Int?, after5Minutes: Int?) {
            self.endHR = endHR
            self.after1Minute = after1Minute
            self.after2Minutes = after2Minutes
            self.after5Minutes = after5Minutes
        }

        public var hasMeasurement: Bool {
            after1Minute != nil || after2Minutes != nil || after5Minutes != nil
        }
    }

    /// Zone 3 starts at 70% HRmax in NOOP's display-zone model.
    public static let eligibilityFractionOfMaxHR = 0.70
    /// The high-intensity effort must be sustained, not a single optical spike.
    public static let minimumHighIntensitySeconds = 120
    /// Eligibility is intentionally tied to the end of the workout: HRR is meaningful only when exercise
    /// cessation, rather than a long cool-down, anchors the recovery clock.
    public static let eligibilityLookbackSeconds = 300
    public static let cessationWindowSeconds = 30
    public static let measurementToleranceSeconds = 15
    public static let minimumSamplesPerReading = 3
    public static let maximumContinuousGapSeconds = 10

    public static func calculate(samples: [HRSample], workoutStart: Int, workoutEnd: Int,
                                 maxHR: Double) -> Result? {
        guard workoutStart > 0, workoutEnd > workoutStart, maxHR > 0 else { return nil }
        let lowerBound = max(workoutStart, workoutEnd - eligibilityLookbackSeconds)
        let upperBound = workoutEnd + 5 * 60 + measurementToleranceSeconds
        let sorted = samples
            .filter { $0.ts >= lowerBound && $0.ts <= upperBound && (30...250).contains($0.bpm) }
            .sorted { lhs, rhs in lhs.ts == rhs.ts ? lhs.bpm < rhs.bpm : lhs.ts < rhs.ts }
        guard sorted.count >= minimumSamplesPerReading else { return nil }

        let beforeEnd = sorted.filter { $0.ts <= workoutEnd }
        let threshold = maxHR * eligibilityFractionOfMaxHR
        guard sustainedSeconds(atOrAbove: threshold, in: beforeEnd) >= minimumHighIntensitySeconds else {
            return nil
        }

        let cessation = beforeEnd
            .filter { $0.ts >= workoutEnd - cessationWindowSeconds }
            .map(\.bpm)
        guard cessation.count >= minimumSamplesPerReading, let endHR = cessation.max() else { return nil }

        func recovery(at minutes: Int) -> Int? {
            let target = workoutEnd + minutes * 60
            let values = sorted
                .filter { abs($0.ts - target) <= measurementToleranceSeconds }
                .map(\.bpm)
            guard values.count >= minimumSamplesPerReading, let reading = median(values) else { return nil }
            return endHR - reading
        }

        let result = Result(
            endHR: endHR,
            after1Minute: recovery(at: 1),
            after2Minutes: recovery(at: 2),
            after5Minutes: recovery(at: 5)
        )
        return result.hasMeasurement ? result : nil
    }

    private static func sustainedSeconds(atOrAbove threshold: Double, in samples: [HRSample]) -> Int {
        guard samples.count >= 2 else { return 0 }
        var currentSeconds = 0
        var longestSeconds = 0
        for i in 0..<(samples.count - 1) {
            let gap = samples[i + 1].ts - samples[i].ts
            guard gap > 0 else { continue }
            guard gap <= maximumContinuousGapSeconds else {
                currentSeconds = 0
                continue
            }
            guard Double(samples[i].bpm) >= threshold else {
                currentSeconds = 0
                continue
            }
            currentSeconds += gap
            longestSeconds = max(longestSeconds, currentSeconds)
        }
        return longestSeconds
    }

    private static func median(_ values: [Int]) -> Int? {
        guard !values.isEmpty else { return nil }
        let sorted = values.sorted()
        let middle = sorted.count / 2
        if sorted.count.isMultiple(of: 2) {
            return Int((Double(sorted[middle - 1] + sorted[middle]) / 2.0).rounded())
        }
        return sorted[middle]
    }

    // MARK: - Strict Post-Workout HRR-60s (W5.5, #69)

    /// Exact signed 60-second heart-rate recovery after authoritative exercise cessation.
    /// Allows negative values (HR rose) and true `0.0`; missing/ineligible returns `nil`, NEVER `0`.
    public struct Strict60Result: Equatable, Sendable, Encodable {
        public let endHR: Double
        public let post60MedianHR: Double
        public let hrr60Bpm: Double
        public let supportCount: Int

        public init(endHR: Double, post60MedianHR: Double, hrr60Bpm: Double, supportCount: Int) {
            self.endHR = endHR
            self.post60MedianHR = post60MedianHR
            self.hrr60Bpm = hrr60Bpm
            self.supportCount = supportCount
        }
    }

    public enum Strict60Refusal: String, Error, Sendable {
        case nonAuthoritativeCessation, unverifiedContact, invalidInputs, resumedActivity
        case insufficientEffort, noHeldPeak, discontinuousTrace, insufficientMedianSupport
    }

    public static let strict60TargetSeconds = 60
    public static let strict60ToleranceSeconds = 5
    public static let strict60ChainMaxEndpointSeconds = 70

    /// Strict post-workout HRR-60s with authoritative cessation, spike-suppressed `endHR`,
    /// continuous contact & accepted-chain verification through `T + 65`, distinct-second median in
    /// `[T + 55, T + 65]` straddling `T + 60`, and resume veto in `[T, T + 65]`.
    ///
    /// Kotlin twin: `HeartRateRecovery.calculateStrict60`.
    public static func calculateStrict60(
        samples: [HRSample],
        workoutStart: Int,
        cessationTs: Int,
        maxHR: Double,
        isAuthoritativeCessation: Bool = false,
        resumedAtTs: Int? = nil,
        hasContinuousContact: Bool = false,
        validityEvidence: [Int: StrainScorer.HrValidityEvidence]? = nil
    ) -> Strict60Result? {
        try? assessStrict60(samples: samples, workoutStart: workoutStart, cessationTs: cessationTs,
                           maxHR: maxHR, isAuthoritativeCessation: isAuthoritativeCessation,
                           resumedAtTs: resumedAtTs, hasContinuousContact: hasContinuousContact,
                           validityEvidence: validityEvidence).get()
    }

    public static func assessStrict60(
        samples: [HRSample], workoutStart: Int, cessationTs: Int, maxHR: Double,
        isAuthoritativeCessation: Bool, resumedAtTs: Int? = nil, hasContinuousContact: Bool,
        validityEvidence: [Int: StrainScorer.HrValidityEvidence]? = nil
    ) -> Swift.Result<Strict60Result, Strict60Refusal> {
        guard isAuthoritativeCessation else { return .failure(.nonAuthoritativeCessation) }
        guard hasContinuousContact else { return .failure(.unverifiedContact) }
        guard workoutStart > 0, cessationTs > workoutStart,
              cessationTs <= Int.max - strict60ChainMaxEndpointSeconds,
              maxHR.isFinite, maxHR > 0 else { return .failure(.invalidInputs) }

        let windowEnd = cessationTs + strict60TargetSeconds + strict60ToleranceSeconds
        if let r = resumedAtTs, r >= cessationTs && r <= windowEnd {
            return .failure(.resumedActivity)
        }

        let lowerBound = max(workoutStart, cessationTs - eligibilityLookbackSeconds)
        let upperBound = cessationTs + strict60ChainMaxEndpointSeconds
        let inRange = samples
            .filter { $0.ts >= lowerBound && $0.ts <= upperBound }
            .sorted { lhs, rhs in lhs.ts == rhs.ts ? lhs.bpm < rhs.bpm : lhs.ts < rhs.ts }
        guard !inRange.isEmpty else { return .failure(.insufficientEffort) }

        struct Obs { let ts: Int; let bpm: Int; let valid: Bool }
        var obs: [Obs] = []
        obs.reserveCapacity(inRange.count)
        var i = 0
        while i < inRange.count {
            let ts = inRange[i].ts
            let bpm = inRange[i].bpm
            var j = i + 1
            var conflict = false
            while j < inRange.count && inRange[j].ts == ts {
                if inRange[j].bpm != bpm { conflict = true }
                j += 1
            }
            let v = StrainScorer.evaluateSampleValidity(bpm: bpm, evidence: validityEvidence?[ts], hasConflict: conflict)
            obs.append(Obs(ts: ts, bpm: bpm, valid: !v.knownReject && !v.isUnknown))
            i = j
        }

        // 1. Pre-end effort: contiguous >= 120 s run of valid >= 0.70 * maxHR inside
        //    [max(workoutStart, T - 300), T) with adjacent gaps <= 10 s, ending >= T - 10.
        let threshold = maxHR * eligibilityFractionOfMaxHR
        let preEnd = obs.prefix { $0.ts < cessationTs }
        var qualifiedPreEnd = false
        var runStartTs: Int? = nil
        var runLastTs: Int? = nil
        for o in preEnd {
            if !o.valid || Double(o.bpm) < threshold {
                runStartTs = nil
                runLastTs = nil
                continue
            }
            if let prev = runLastTs, let start = runStartTs, o.ts - prev <= maximumContinuousGapSeconds {
                runLastTs = o.ts
                if o.ts - start >= minimumHighIntensitySeconds && o.ts >= cessationTs - maximumContinuousGapSeconds {
                    qualifiedPreEnd = true
                }
            } else {
                runStartTs = o.ts
                runLastTs = o.ts
            }
        }
        guard qualifiedPreEnd else { return .failure(.insufficientEffort) }

        // 2. Spike-suppressed endHR inside [max(workoutStart, T - 30), T).
        let cessationLower = max(workoutStart, cessationTs - cessationWindowSeconds)
        let cessationRaw = samples.filter { $0.ts >= cessationLower && $0.ts < cessationTs }
        guard let endHR = StrainScorer.sustainedPeakDetail(
            cessationRaw, validityEvidence: validityEvidence
        )?.bpm else { return .failure(.noHeldPeak) }

        // 3. Continuous accepted chain from anchor in [T - 10, T) through >= T + 65 (up to T + 70),
        //    with no adjacent gap > 10 s and no rejected/unknown sample along the chain.
        let anchorMin = cessationTs - maximumContinuousGapSeconds
        guard let anchorIdx = obs.firstIndex(where: { $0.ts >= anchorMin && $0.ts < cessationTs && $0.valid }) else {
            return .failure(.discontinuousTrace)
        }
        // Any invalid observation strictly between anchor and cessationTs also breaks continuity.
        var prevTs = obs[anchorIdx].ts
        var reachedEnd = false
        var cursor = anchorIdx + 1
        while cursor < obs.count {
            let cur = obs[cursor]
            guard cur.valid, cur.ts - prevTs <= maximumContinuousGapSeconds else {
                return .failure(.discontinuousTrace)
            }
            prevTs = cur.ts
            if cur.ts >= windowEnd {
                reachedEnd = true
                break
            }
            cursor += 1
        }
        guard reachedEnd else { return .failure(.discontinuousTrace) }

        // 4. Closed measurement window [T + 55, T + 65]: >= 3 distinct accepted seconds straddling T + 60.
        let target = cessationTs + strict60TargetSeconds
        let winLo = target - strict60ToleranceSeconds
        let winHi = target + strict60ToleranceSeconds
        let windowObs = obs.filter { $0.valid && $0.ts >= winLo && $0.ts <= winHi }
        guard windowObs.count >= minimumSamplesPerReading,
              windowObs.contains(where: { $0.ts <= target }),
              windowObs.contains(where: { $0.ts >= target }) else { return .failure(.insufficientMedianSupport) }

        let bpms = windowObs.map(\.bpm).sorted()
        let mid = bpms.count / 2
        let postMedian: Double = bpms.count.isMultiple(of: 2)
            ? Double(bpms[mid - 1] + bpms[mid]) / 2.0
            : Double(bpms[mid])

        return .success(Strict60Result(
            endHR: endHR,
            post60MedianHR: postMedian,
            hrr60Bpm: endHR - postMedian,
            supportCount: windowObs.count
        ))
    }
}
