import Foundation
import WhoopProtocol

// StrainScorer+Provenance.swift — single-source-of-truth Effort scoring with evidence-backed
// R18 validity reporting/enforcement, observed-envelope coverage, and optional %HRR zone schemes.
//
// Clean-room implementation for W5.5 (#69). Preserves all #2438 curve constants verbatim.
// Kotlin twin: `com.noop.analytics.EffortScore`.

extension StrainScorer {

    /// Canonical recipe identifier for the #2438 continuous Effort curve. v2: v1's curve unchanged, plus readings
    /// below 50 %HRR outside workouts at `effortOutsideWorkoutSubFloorWeight` on a day (v1 dropped them).
    package static let effortRecipeId = "effort.curve2438.v2"

    /// Maximum adjacent timestamp gap (seconds) for a credited interval (120 s = 2 min).
    package static let maxSampleGapSeconds: Int = 120

    /// Validity handling policy.
    /// - `.report`: counts would-be rejections/unknowns without dropping samples from scoring (default).
    /// - `.enforce`: drops rejected and unknown seconds before interval accounting so adjacent intervals
    ///   are never bridged across invalid seconds.
    package enum Validity: String, Equatable, Sendable, Encodable {
        case report
        case enforce
    }

    /// The shares of the heart-rate reserve at which the zones start. `HRZones` makes the limits from them.
    /// - `.hrr50`: 50/60/70/80/90 %. The zones of the whole app.
    /// - `.hrr40`: 40/60/70/80/90 %. Healthspan's published method only.
    public enum ZoneScheme: String, Equatable, Sendable, Encodable {
        case hrr50
        case hrr40

        private static let edges50 = [0.50, 0.60, 0.70, 0.80, 0.90]
        private static let edges40 = [0.40, 0.60, 0.70, 0.80, 0.90]

        /// Five ascending %HRR fractional thresholds `[z1, z2, z3, z4, z5]`.
        var thresholds: [Double] {
            self == .hrr50 ? Self.edges50 : Self.edges40
        }
    }

    /// Why an Effort score could not be produced (`value == nil`). A day without a single reading says
    /// `noHeartRate` before anything about the body: the strap was off, and entering an age would not help.
    public enum Refusal: String, Equatable, Sendable, Codable {
        case noHeartRate
        /// There is no maximum heart rate: none was set, and there is no age to work one out from.
        case noMaximumHeartRate
        /// No night has a resting heart rate, neither the day's own nor one around it (`RestingHeartRate`).
        case noRestingHeartRate
        case tooFewReadings
        case invalidReserve
        case noCreditedTime
    }

    /// Optional per-second R18 validity bytes sourced from existing `v18AuxSample` (slots 3/12/13)
    /// and `sleepStateSample.rawByte` (@81), with zero schema migrations.
    ///
    /// - `@36` (`hrQualityFlags`): bit 7 (`& 0x80`) clear -> known reject (`qualityClear`).
    /// - `@106` & `@107` (`opticalBaselineA`/`B`): no skin contact by `SkinContact` -> known reject (`opticalOff`).
    ///   Single zero or `128` does NOT veto.
    /// - `@81` (`sleepStateRawByte`): `(@81 & 0x03) == 0` is neutral (neither off-wrist nor proof of wear);
    ///   `(@81 & 0x03) != 0` is counted honestly as `unknownWristCode` (excluded under `.enforce`).
    /// - Absent aux/sleepState fails open and increments `ungatedSamples`.
    public struct HrValidityEvidence: Equatable, Sendable, Codable {
        package let hrQualityFlags: Int?
        package let opticalBaselineA: Int?
        package let opticalBaselineB: Int?
        let sleepStateRawByte: Int?
        let corruptOrAmbiguous: Bool

        public init(hrQualityFlags: Int? = nil,
                    opticalBaselineA: Int? = nil,
                    opticalBaselineB: Int? = nil,
                    sleepStateRawByte: Int? = nil,
                    corruptOrAmbiguous: Bool = false) {
            self.hrQualityFlags = hrQualityFlags
            self.opticalBaselineA = opticalBaselineA
            self.opticalBaselineB = opticalBaselineB
            self.sleepStateRawByte = sleepStateRawByte
            self.corruptOrAmbiguous = corruptOrAmbiguous
        }

        var isAllAbsent: Bool {
            hrQualityFlags == nil && opticalBaselineA == nil && opticalBaselineB == nil
                && sleepStateRawByte == nil && !corruptOrAmbiguous
        }
    }

    /// Structured Effort score, validity counters, observed-envelope coverage, and %HRR zone buckets.
    public struct EffortResult: Equatable, Sendable, Encodable {
        public let recipeId: String
        public let value: Double?
        public let refusal: Refusal?
        public let load: Double?
        /// The maximum heart rate the score was taken against, 0 when there is none (`refusal` says so).
        public let hrMax: Double
        let hrMaxSource: String
        /// The resting heart rate the score was taken against, 0 when there is none (`refusal` says so).
        /// `restingHRSource` tells the day's own night (`night`) from the nights around it (`nightsAround`).
        public let restingHR: Double
        let restingHRSource: String
        package let samplesTotal: Int
        let samplesDistinct: Int
        package let samplesUsed: Int
        let rejectedKnown: Int
        let excludedUnknown: Int
        package let ungatedSamples: Int
        public let rejected: [String: Int]
        /// Readings below 50 %HRR outside every workout span of a day. Since v2 they count at
        /// `effortOutsideWorkoutSubFloorWeight` rather than not at all; the name stays for the wire.
        package let uncountedLowIntensity: Int
        public let creditedSeconds: Int
        let coveredSeconds: Int
        package let windowSeconds: Int
        let creditedMinutes: Double
        package let coveredMinutes: Double
        public let gapCount: Int
        let uncreditedGapSeconds: Int
        let uncreditedGapMinutes: Double
        public let coverage: Double?
        let lowCoverage: Bool
        public let zoneScheme: String
        public private(set) var zoneSeconds: [Int]?
        package private(set) var zoneMinutes: [Double]?

        /// The same score, of a heart rate that covers too little of the session for its zones (`MeasuredEnough`).
        package func withoutZones() -> EffortResult {
            var result = self
            result.zoneSeconds = nil; result.zoneMinutes = nil
            return result
        }

        public init(recipeId: String,
                    value: Double?,
                    refusal: Refusal?,
                    load: Double?,
                    hrMax: Double,
                    hrMaxSource: String,
                    restingHR: Double,
                    restingHRSource: String,
                    samplesTotal: Int,
                    samplesDistinct: Int,
                    samplesUsed: Int,
                    rejectedKnown: Int,
                    excludedUnknown: Int,
                    ungatedSamples: Int,
                    rejected: [String: Int],
                    uncountedLowIntensity: Int,
                    creditedSeconds: Int,
                    coveredSeconds: Int,
                    windowSeconds: Int,
                    creditedMinutes: Double,
                    coveredMinutes: Double,
                    gapCount: Int,
                    uncreditedGapSeconds: Int,
                    uncreditedGapMinutes: Double,
                    coverage: Double?,
                    lowCoverage: Bool,
                    zoneScheme: String,
                    zoneSeconds: [Int]?,
                    zoneMinutes: [Double]?) {
            self.recipeId = recipeId
            self.value = value
            self.refusal = refusal
            self.load = load
            self.hrMax = hrMax
            self.hrMaxSource = hrMaxSource
            self.restingHR = restingHR
            self.restingHRSource = restingHRSource
            self.samplesTotal = samplesTotal
            self.samplesDistinct = samplesDistinct
            self.samplesUsed = samplesUsed
            self.rejectedKnown = rejectedKnown
            self.excludedUnknown = excludedUnknown
            self.ungatedSamples = ungatedSamples
            self.rejected = rejected
            self.uncountedLowIntensity = uncountedLowIntensity
            self.creditedSeconds = creditedSeconds
            self.coveredSeconds = coveredSeconds
            self.windowSeconds = windowSeconds
            self.creditedMinutes = creditedMinutes
            self.coveredMinutes = coveredMinutes
            self.gapCount = gapCount
            self.uncreditedGapSeconds = uncreditedGapSeconds
            self.uncreditedGapMinutes = uncreditedGapMinutes
            self.coverage = coverage
            self.lowCoverage = lowCoverage
            self.zoneScheme = zoneScheme
            self.zoneSeconds = zoneSeconds
            self.zoneMinutes = zoneMinutes
        }
    }

    /// Bucket index (0...5) for `bpm`: its zone, 0 below zone 1 (`HRZones.number`, bound to the validated reserve scheme).
    static func zoneBucket(_ bpm: Double, restingHR: Double, hrReserve: Double,
                                  scheme: ZoneScheme = .hrr50) -> Int {
        guard ValidatedHRProfile(
            validatingRestingHR: restingHR,
            maxHR: restingHR + hrReserve,
            requirePositiveResting: false
        ) != nil else {
            return 0
        }
        return HRZones.number(forBPM: bpm, restingHR: restingHR, reserve: hrReserve, scheme: scheme)
    }

    /// Evaluate R18 validity for a single `(bpm, evidence)` observation.
    /// Returns `(knownReject, isUnknown, isUngated)` and increments matching reason counters.
    internal static func evaluateSampleValidity(
        bpm: Int,
        evidence: HrValidityEvidence?,
        hasConflict: Bool
    ) -> (knownReject: Bool, isUnknown: Bool, isUngated: Bool,
          nonPositive: Bool, outOfRange: Bool, qualityClear: Bool,
          opticalOff: Bool, unknownWristCode: Bool, corruptEvidence: Bool) {
        let nonPositive = bpm <= 0
        let outOfRange = !nonPositive && (bpm < 30 || bpm > 250)
        var knownReject = nonPositive || outOfRange
        var isUnknown = hasConflict
        var qualityClear = false
        var opticalOff = false
        var unknownWristCode = false
        var corruptEvidence = false
        let isUngated = evidence?.corruptOrAmbiguous != true
            && (evidence?.hrQualityFlags == nil || evidence?.opticalBaselineA == nil
                || evidence?.opticalBaselineB == nil || evidence?.sleepStateRawByte == nil)

        if let ev = evidence, !ev.isAllAbsent {
            if let q = ev.hrQualityFlags, (q & 0x80) == 0 {
                qualityClear = true
                knownReject = true
            }
            if !SkinContact(opticalBaselines: ev.opticalBaselineA, ev.opticalBaselineB).hasHeart {
                opticalOff = true
                knownReject = true
            }
            if let raw = ev.sleepStateRawByte, (raw & 0x03) != 0 {
                unknownWristCode = true
                isUnknown = true
            }
            if ev.corruptOrAmbiguous {
                corruptEvidence = true
                isUnknown = true
            }
        }
        return (knownReject, isUnknown, isUngated, nonPositive, outOfRange,
                qualityClear, opticalOff, unknownWristCode, corruptEvidence)
    }

    /// Canonical single-pass Effort scorer with provenance, validity gating, observed-envelope coverage,
    /// and %HRR zone bucketing.
    ///
    /// - Parameters:
    ///   - hr: raw HR samples (need not be pre-sorted; clipped to `window` when non-nil).
    ///   - window: explicit half-open `[S, E)` UTC epoch-second bounds, or `nil` for unbounded series.
    ///   - maxHR: the resolved maximum heart rate (`MaxHeartRate`). nil or 0 → `.noMaximumHeartRate`.
    ///   - maxHRSource: provenance label (`override`, `measured`, `gellish`, `provided`).
    ///   - restingHR: the day's resting heart rate (`RestingHeartRate`). nil or 0 → `.noRestingHeartRate`.
    ///   - restingHRSource: provenance label (`RestingHeartRate.Source`, or `provided`).
    ///   - lowIntensity: where readings below 50 %HRR count (`.counted` or `.countedIn(spans)`).
    ///   - strengthLoad: additive rated strength load before the #2438 curve.
    ///   - validity: `.report` (default) or `.enforce`.
    ///   - zoneScheme: `.hrr50` (default) or `.hrr40`.
    ///   - validityEvidence: optional per-second R18 aux/sleepState evidence keyed by epoch second.
    package static func score(
        _ hr: [HRSample],
        window: Range<Int>? = nil,
        maxHR: Double? = nil,
        maxHRSource: String = "provided",
        restingHR: Double? = nil,
        restingHRSource: String = "provided",
        lowIntensity: LowIntensity = .countedIn([]),
        strengthLoad: Double = 0,
        validity: Validity = .report,
        zoneScheme: ZoneScheme = .hrr50,
        validityEvidence: [Int: HrValidityEvidence]? = nil
    ) -> EffortResult {
        let effMax = maxHR ?? 0
        let hasMaximum = effMax.isFinite && effMax > 0
        let resolvedMaxSource = hasMaximum ? maxHRSource : MaxHeartRate.Source.missing.rawValue
        let effResting = restingHR ?? 0
        let hasResting = effResting.isFinite && effResting > 0
        let resolvedRestingSource = hasResting ? restingHRSource : "missing"
        let validReserve = hasMaximum && hasResting && effMax > effResting
        let safeMax = hasMaximum ? effMax : 0.0
        let safeResting = hasResting ? effResting : 0.0

        // 1. Clip to half-open [S, E) when provided.
        let clipped: [HRSample]
        let windowSeconds: Int
        if let w = window {
            windowSeconds = max(0, w.upperBound - w.lowerBound)
            clipped = hr.filter { $0.ts >= w.lowerBound && $0.ts < w.upperBound }
        } else {
            windowSeconds = 0
            clipped = hr
        }

        // 2. Sort deterministically by (ts, bpm) and group same-second duplicates.
        var nonPositiveCount = 0
        var outOfRangeCount = 0
        var duplicateTsCount = 0
        var qualityClearCount = 0
        var opticalOffCount = 0
        var unknownWristCodeCount = 0
        var corruptEvidenceCount = 0
        var rejectedKnown = 0
        var excludedUnknown = 0
        var ungatedSamples = 0

        let candidates = effortCandidates(clipped, validity: validity, validityEvidence: validityEvidence) { v, groupSize in
            if groupSize > 1 {
                duplicateTsCount += (groupSize - 1)
            }
            if v.nonPositive { nonPositiveCount += 1 }
            if v.outOfRange { outOfRangeCount += 1 }
            if v.qualityClear { qualityClearCount += 1 }
            if v.opticalOff { opticalOffCount += 1 }
            if v.unknownWristCode { unknownWristCodeCount += 1 }
            if v.corruptEvidence { corruptEvidenceCount += 1 }
            if v.isUngated { ungatedSamples += 1 }
            if v.knownReject {
                rejectedKnown += 1
            } else if v.isUnknown {
                excludedUnknown += 1
            }
        }

        let rejectedMap: [String: Int] = [
            "corruptEvidence": corruptEvidenceCount,
            "duplicateTs": duplicateTsCount,
            "nonPositive": nonPositiveCount,
            "opticalOff": opticalOffCount,
            "outOfRange": outOfRangeCount,
            "qualityClear": qualityClearCount,
            "unknownWristCode": unknownWristCodeCount,
        ]

        // 3. Observed-envelope interval accounting in exact integer seconds.
        let m = candidates.count
        var perSampleCreditedSec = [Int](repeating: 0, count: m)
        var gapCount = 0
        var uncreditedGapSeconds = 0
        var coveredSeconds = 0

        if m >= 1 {
            if m >= 2 {
                for i in 0..<(m - 1) {
                    let delta = candidates[i + 1].ts - candidates[i].ts
                    if candidates[i].passes && candidates[i + 1].passes && delta > 0 && delta <= maxSampleGapSeconds {
                        perSampleCreditedSec[i] = delta
                    } else {
                        perSampleCreditedSec[i] = 0
                        if delta > maxSampleGapSeconds {
                            gapCount += 1
                            uncreditedGapSeconds += delta
                        }
                    }
                }
            }
            // Last candidate nominal tail: immediately preceding positive spacing <= 120s (when predecessor passed),
            // else 1s (including singleton), clipped to half-open window end E.
            var nominalTail = 1
            if m >= 2 && candidates[m - 2].passes {
                let prevGap = candidates[m - 1].ts - candidates[m - 2].ts
                if prevGap > 0 && prevGap <= maxSampleGapSeconds {
                    nominalTail = prevGap
                }
            }
            let rawEnd = candidates[m - 1].ts + nominalTail
            let clippedEnd = window.map { min($0.upperBound, rawEnd) } ?? rawEnd
            let tailCredited = max(0, clippedEnd - candidates[m - 1].ts)
            if candidates[m - 1].passes {
                perSampleCreditedSec[m - 1] = tailCredited
            }
            coveredSeconds = max(0, clippedEnd - candidates[0].ts)
        }

        let creditedSeconds = perSampleCreditedSec.reduce(0, +)
        let coverage: Double? = coveredSeconds > 0 ? Double(creditedSeconds) / Double(coveredSeconds) : nil
        let lowCoverage = coveredSeconds > 0 && (2 * creditedSeconds < coveredSeconds)

        var samplesUsed = 0
        var firstValidTs: Int? = nil
        var lastValidTs: Int? = nil
        for c in candidates where c.passes {
            samplesUsed += 1
            if firstValidTs == nil { firstValidTs = c.ts }
            lastValidTs = c.ts
        }
        let validSpan = (firstValidTs != nil && lastValidTs != nil) ? (lastValidTs! - firstValidTs!) : 0
        let enoughData = samplesUsed >= minReadings || (samplesUsed >= minSparseReadings && validSpan >= minSpanSeconds)

        // 4. Without a reserve there is no score and no zone breakdown (even with strengthLoad > 0).
        if !validReserve {
            let refusal: Refusal
            if m == 0 { refusal = .noHeartRate }
            else if !hasMaximum { refusal = .noMaximumHeartRate }
            else if !hasResting { refusal = .noRestingHeartRate }
            else { refusal = .invalidReserve }
            return EffortResult(
                recipeId: effortRecipeId,
                value: nil,
                refusal: refusal,
                load: nil,
                hrMax: safeMax,
                hrMaxSource: resolvedMaxSource,
                restingHR: safeResting,
                restingHRSource: resolvedRestingSource,
                samplesTotal: clipped.count,
                samplesDistinct: m,
                samplesUsed: samplesUsed,
                rejectedKnown: rejectedKnown,
                excludedUnknown: excludedUnknown,
                ungatedSamples: ungatedSamples,
                rejected: rejectedMap,
                uncountedLowIntensity: 0,
                creditedSeconds: creditedSeconds,
                coveredSeconds: coveredSeconds,
                windowSeconds: windowSeconds,
                creditedMinutes: Double(creditedSeconds) / 60.0,
                coveredMinutes: Double(coveredSeconds) / 60.0,
                gapCount: gapCount,
                uncreditedGapSeconds: uncreditedGapSeconds,
                uncreditedGapMinutes: Double(uncreditedGapSeconds) / 60.0,
                coverage: coverage,
                lowCoverage: lowCoverage,
                zoneScheme: zoneScheme.rawValue,
                zoneSeconds: nil,
                zoneMinutes: nil
            )
        }

        let hrReserve = effMax - effResting

        // 5. Compute exact integer zone seconds over credited time (Σ Z0..Z5 == creditedSeconds).
        var zoneSec = [Int](repeating: 0, count: 6)
        for i in 0..<m where candidates[i].passes {
            let sec = perSampleCreditedSec[i]
            if sec > 0 {
                let bucket = zoneBucket(Double(candidates[i].bpm), restingHR: effResting,
                                        hrReserve: hrReserve, scheme: zoneScheme)
                zoneSec[bucket] += sec
            }
        }
        let zoneMin = zoneSec.map { Double($0) / 60.0 }

        // 6. Eligibility gate.
        let refusal: Refusal?
        if m == 0 {
            refusal = .noHeartRate
        } else if !enoughData {
            refusal = .tooFewReadings
        } else if creditedSeconds <= 0 {
            refusal = .noCreditedTime
        } else {
            refusal = nil
        }

        if let refusal {
            return EffortResult(
                recipeId: effortRecipeId,
                value: nil,
                refusal: refusal,
                load: nil,
                hrMax: safeMax,
                hrMaxSource: resolvedMaxSource,
                restingHR: safeResting,
                restingHRSource: resolvedRestingSource,
                samplesTotal: clipped.count,
                samplesDistinct: m,
                samplesUsed: samplesUsed,
                rejectedKnown: rejectedKnown,
                excludedUnknown: excludedUnknown,
                ungatedSamples: ungatedSamples,
                rejected: rejectedMap,
                uncountedLowIntensity: 0,
                creditedSeconds: creditedSeconds,
                coveredSeconds: coveredSeconds,
                windowSeconds: windowSeconds,
                creditedMinutes: Double(creditedSeconds) / 60.0,
                coveredMinutes: Double(coveredSeconds) / 60.0,
                gapCount: gapCount,
                uncreditedGapSeconds: uncreditedGapSeconds,
                uncreditedGapMinutes: Double(uncreditedGapSeconds) / 60.0,
                coverage: coverage,
                lowCoverage: lowCoverage,
                zoneScheme: zoneScheme.rawValue,
                zoneSeconds: zoneSec,
                zoneMinutes: zoneMin
            )
        }

        // 7. Continuous #2438 load accumulation with left-endpoint workout gating.
        let activeSpans: [Range<Int>]?
        switch lowIntensity {
        case .counted:
            activeSpans = nil
        case .countedIn(let spans):
            activeSpans = spans.filter { $0.lowerBound < $0.upperBound }
        }

        var load = 0.0
        var uncountedLowIntensity = 0
        for i in 0..<m where candidates[i].passes {
            let x = pctHRR(Double(candidates[i].bpm), restingHR: effResting, hrReserve: hrReserve)
            let (weight, subFloor) = effortLoadWeight(pctHRR: x, ts: candidates[i].ts, spans: activeSpans)
            if subFloor { uncountedLowIntensity += 1 }
            let durMin = Double(perSampleCreditedSec[i]) / 60.0
            if durMin > 0 {
                load += weight * durMin
            }
        }
        let safeStrength = strengthLoad.isFinite ? max(0.0, strengthLoad) : 0.0
        let totalLoad = load + safeStrength
        let value = effortValue(load: totalLoad)

        return EffortResult(
            recipeId: effortRecipeId,
            value: value,
            refusal: nil,
            load: totalLoad,
            hrMax: safeMax,
            hrMaxSource: resolvedMaxSource,
            restingHR: safeResting,
            restingHRSource: resolvedRestingSource,
            samplesTotal: clipped.count,
            samplesDistinct: m,
            samplesUsed: samplesUsed,
            rejectedKnown: rejectedKnown,
            excludedUnknown: excludedUnknown,
            ungatedSamples: ungatedSamples,
            rejected: rejectedMap,
            uncountedLowIntensity: uncountedLowIntensity,
            creditedSeconds: creditedSeconds,
            coveredSeconds: coveredSeconds,
            windowSeconds: windowSeconds,
            creditedMinutes: Double(creditedSeconds) / 60.0,
            coveredMinutes: Double(coveredSeconds) / 60.0,
            gapCount: gapCount,
            uncreditedGapSeconds: uncreditedGapSeconds,
            uncreditedGapMinutes: Double(uncreditedGapSeconds) / 60.0,
            coverage: coverage,
            lowCoverage: lowCoverage,
            zoneScheme: zoneScheme.rawValue,
            zoneSeconds: zoneSec,
            zoneMinutes: zoneMin
        )
    }

    /// One distinct second of a series as `score` reads it: its lowest bpm, and whether it passes `validity`.
    struct EffortCandidate {
        let ts: Int
        let bpm: Int
        let passes: Bool
    }

    /// `hr` sorted by (ts, bpm), one candidate per second; `observe` sees each second's validity and group size.
    static func effortCandidates(
        _ hr: [HRSample],
        validity: Validity,
        validityEvidence: [Int: HrValidityEvidence]?,
        observe: (_ validity: (knownReject: Bool, isUnknown: Bool, isUngated: Bool,
                               nonPositive: Bool, outOfRange: Bool, qualityClear: Bool,
                               opticalOff: Bool, unknownWristCode: Bool, corruptEvidence: Bool),
                  _ groupSize: Int) -> Void = { _, _ in }
    ) -> [EffortCandidate] {
        let sorted = hr.sorted { lhs, rhs in
            lhs.ts == rhs.ts ? lhs.bpm < rhs.bpm : lhs.ts < rhs.ts
        }
        var candidates: [EffortCandidate] = []
        candidates.reserveCapacity(sorted.count)
        var idx = 0
        while idx < sorted.count {
            let ts = sorted[idx].ts
            var end = idx + 1
            var conflict = false
            let firstBpm = sorted[idx].bpm
            while end < sorted.count && sorted[end].ts == ts {
                if sorted[end].bpm != firstBpm { conflict = true }
                end += 1
            }
            let v = evaluateSampleValidity(bpm: firstBpm, evidence: validityEvidence?[ts], hasConflict: conflict)
            observe(v, end - idx)
            let passes = (validity == .report) ? true : (!v.knownReject && !v.isUnknown)
            candidates.append(EffortCandidate(ts: ts, bpm: firstBpm, passes: passes))
            idx = end
        }
        return candidates
    }

    /// `score(hr, window: start..<t, …).value ?? 0` for each `t` of `cuts` (ascending, each after `start`), in one
    /// forward pass instead of one score per cut (D31). Empty when there is no reserve to score against: a curve of
    /// zeros would read as a day worn and still.
    ///
    /// A prefix `[start, t)` holds the day's first `m` distinct seconds. Each of its readings but the last is credited
    /// the gap to its successor, exactly as in the whole day, so their load is a running sum in `score`'s own order.
    /// Only the last reading differs: the prefix credits it its preceding valid gap (else 1 s) clipped at `t`, where
    /// the whole day credits the gap to a successor at or past `t`. Each cut adds that tail in O(1), so every point
    /// equals the independent prefix score bit for bit (NoopCoreCheck `R5-14c` property).
    package static func effortCurve(
        _ hr: [HRSample],
        start: Int,
        cuts: [Int],
        maxHR: Double? = nil,
        restingHR: Double? = nil,
        lowIntensity: LowIntensity = .countedIn([]),
        strengthLoad: Double = 0,
        validity: Validity = .report,
        validityEvidence: [Int: HrValidityEvidence]? = nil
    ) -> [Double] {
        guard let effMax = maxHR, let restingHR, effMax.isFinite, restingHR.isFinite, restingHR > 0, effMax > restingHR,
              let last = cuts.last else { return [] }
        let hrReserve = effMax - restingHR
        let spans: [Range<Int>]?
        switch lowIntensity {
        case .counted: spans = nil
        case .countedIn(let all): spans = all.filter { $0.lowerBound < $0.upperBound }
        }
        let c = effortCandidates(hr.filter { $0.ts >= start && $0.ts < last },
                                 validity: validity, validityEvidence: validityEvidence)
        let safeStrength = strengthLoad.isFinite ? max(0.0, strengthLoad) : 0.0
        func weight(_ i: Int) -> Double {
            effortLoadWeight(pctHRR: pctHRR(Double(c[i].bpm), restingHR: restingHR, hrReserve: hrReserve),
                             ts: c[i].ts, spans: spans).weight
        }

        // Over `c[0..<m-1]`: their load and credited seconds as `score` sums them.
        var m = 0, load = 0.0, credited = 0, used = 0
        var firstValid: Int? = nil, lastValid = 0
        return cuts.map { t in
            while m < c.count && c[m].ts < t {
                if m > 0 {
                    let i = m - 1, delta = c[m].ts - c[i].ts
                    if c[i].passes && c[m].passes && delta > 0 && delta <= maxSampleGapSeconds {
                        credited += delta
                        load += weight(i) * (Double(delta) / 60.0)
                    }
                }
                if c[m].passes {
                    used += 1
                    if firstValid == nil { firstValid = c[m].ts }
                    lastValid = c[m].ts
                }
                m += 1
            }
            guard m > 0 else { return 0 }
            let i = m - 1
            var nominalTail = 1
            if m >= 2 && c[i - 1].passes {
                let prevGap = c[i].ts - c[i - 1].ts
                if prevGap > 0 && prevGap <= maxSampleGapSeconds { nominalTail = prevGap }
            }
            let tail = c[i].passes ? max(0, min(t, c[i].ts + nominalTail) - c[i].ts) : 0
            let span = firstValid.map { lastValid - $0 } ?? 0
            let enough = used >= minReadings || (used >= minSparseReadings && span >= minSpanSeconds)
            guard enough, credited + tail > 0 else { return 0 }
            var total = load
            if tail > 0 { total += weight(i) * (Double(tail) / 60.0) }
            return effortValue(load: total + safeStrength)
        }
    }
}
