import Foundation
import WhoopProtocol
import WhoopStore

// SleepProvenance.swift — Pure per-night sleep provenance, occupied-seconds stream coverage,
// forward-backward posterior confidence, R18 epoch exclusion, deterministic RLE epoch sidecar,
// clock/DST assignment, binary nap staging, Phillips SRI / circular midsleep, and A/B diffing
// (W5.3, #67).
//
// Pure and database-free. Kotlin twin: `com.noop.analytics.SleepProvenance`.
// Clean-room implementations from published papers:
//   - Rabiner (1989) log-sum-exp forward-backward HMM posteriors
//   - Phillips et al. (2017) Sleep Regularity Index (SRI)
//   - Standard circular statistics (Mardia & Jupp) for midsleep

/// Active W5.3 sleep provenance schema & engine revision constants.
public enum SleepProvenanceConstants {
    package static let schemaVersion: Int = 1
    package static let activeEngine: Int = 5300
    package static let activeMethod: String = "v3"
    package static let sidecarMaxCount: Int = 120
    package static let rangeCapDays: Int = 400
    static let unsureThreshold: Double = 0.60
    static let unsureEpsilon: Double = 1e-12
    static let unscoredMinEpochs: Int = 20
    public static let sriMinPairs: Int = 240
    static let midsleepMinNights: Int = 2
    static let midsleepMinR: Double = 1e-9
}

/// Origin / binding state of a night's sleep provenance record.
public enum SleepProvenanceState: String, Codable, Equatable, Sendable {
    case stored
    case edited
    case manual
    case stale
    case legacy
    case imported
    case none
}

/// Clock provenance classification for a night's underlying sensor timestamps.
public enum SleepClockSource: Int, Codable, Equatable, Sendable {
    case unknownLegacy = 0
    case phoneReceipt = 1
    case strapClockCorrected = 2
    case strapClockRaw = 3
    case imported = 4
    case mixed = 5
    case unverified = 6
    case badClock = 7

    public var wire: String {
        switch self {
        case .unknownLegacy: return "unknown-legacy"
        case .phoneReceipt: return "phone-receipt"
        case .strapClockCorrected: return "strap-clock-corrected"
        case .strapClockRaw: return "strap-clock-raw"
        case .imported: return "imported"
        case .mixed: return "mixed"
        case .unverified: return "unverified"
        case .badClock: return "bad-clock"
        }
    }

    package static func fromRaw(_ raw: String) -> SleepClockSource {
        switch raw {
        case "phone-receipt": return .phoneReceipt
        case "strap-clock-corrected": return .strapClockCorrected
        case "strap-clock-raw": return .strapClockRaw
        case "imported": return .imported
        case "mixed": return .mixed
        case "unverified": return .unverified
        case "bad-clock": return .badClock
        default: return .unknownLegacy
        }
    }
}

/// Band sleep_state wake-veto state recorded on a night.
public enum SleepBandVeto: Int, Codable, Equatable, Sendable {
    case off = 0
    case shadow = 1
    case applied = 2

    public var wire: String {
        switch self {
        case .off: return "off"
        case .shadow: return "shadow"
        case .applied: return "applied"
        }
    }
}

/// Per-epoch quality & abstention classification.
public enum SleepEpochKind: Int, Codable, Equatable, Sendable {
    case scored = 0
    case unsure = 1
    case excludedOffWrist = 5
    case excludedHrFlag = 6
    case excludedRrOvercount = 7
    case excludedOnWrist = 8
    case unscored = 9

    public var wire: String {
        switch self {
        case .scored: return "scored"
        case .unsure: return "unsure"
        case .excludedOffWrist: return "excluded_off_wrist"
        case .excludedHrFlag: return "excluded_hr_flag"
        case .excludedRrOvercount: return "excluded_rr_overcount"
        case .excludedOnWrist: return "excluded_on_wrist"
        case .unscored: return "unscored"
        }
    }

    public var isExcluded: Bool {
        rawValue >= 5 && rawValue <= 8
    }
}

/// Bitmask flags stored in `slp_flags`.
enum SleepProvenanceFlags {
    static let gravitySparse: Int = 1 << 0          // 1  (4 * N_gravity <= D, inclusive)
    static let hrOnly: Int = 1 << 1                 // 2
    static let clockBad: Int = 1 << 2               // 4
    static let hasUnscored: Int = 1 << 3            // 8
    static let rrOvercount: Int = 1 << 4            // 16
    static let auxExpired: Int = 1 << 5             // 32
    static let holedTimeline: Int = 1 << 6          // 64
    static let napAccepted: Int = 1 << 7            // 128
    static let legacyDetectionSparse: Int = 1 << 8  // 256 (separate 0.50 / 1200s bridge flag)
}

/// Shared math utilities pinned across Swift and Kotlin.
package enum SleepProvenanceMath {
    /// Round half away from zero to nearest integer.
    static func roundHalfAway(_ value: Double) -> Int {
        guard value.isFinite else { return 0 }
        return value >= 0 ? Int(floor(value + 0.5)) : -Int(floor(-value + 0.5))
    }

    /// FNV-1a 64-bit hash over UTF-8 bytes.
    static func fnv1a64(_ text: String) -> UInt64 {
        var h: UInt64 = 0xcbf29ce484222325
        let prime: UInt64 = 0x100000001b3
        for b in text.utf8 {
            h ^= UInt64(b)
            h &*= prime
        }
        return h
    }

    /// Lowercase 16-character zero-padded hex string of a 64-bit value.
    static func hex64(_ v: UInt64) -> String {
        let s = String(v, radix: 16, uppercase: false)
        return s.count < 16 ? String(repeating: "0", count: 16 - s.count) + s : s
    }

    /// Numerically stable log-sum-exp over finite log-weights.
    static func logSumExp(_ xs: [Double]) -> Double {
        var m = -Double.infinity
        for x in xs where x > m { m = x }
        if !m.isFinite { return -Double.infinity }
        var sum = 0.0
        for x in xs {
            if x.isFinite { sum += exp(x - m) }
        }
        return m + log(sum)
    }

    /// Floor-modulo into [0, modulus).
    static func floorMod(_ x: Double, _ modulus: Double) -> Double {
        let r = x.truncatingRemainder(dividingBy: modulus)
        return r < 0 ? r + modulus : r
    }

    /// Floor-division for integer timestamps (handles negative timestamps cleanly).
    package static func floorDiv(_ a: Int, _ b: Int) -> Int {
        precondition(b > 0)
        let q = a / b
        let r = a % b
        return (r < 0) ? (q - 1) : q
    }

    /// Civil date string `yyyy-MM-dd` from an epoch second and signed UTC offset in seconds.
    /// Uses Howard Hinnant's civil-from-days algorithm (pure, calendar-independent).
    static func civilDay(utcEpoch: Int, offsetSec: Int) -> String {
        let local = utcEpoch + offsetSec
        let z = floorDiv(local, 86_400) + 719_468
        let era = floorDiv(z, 146_097)
        let doe = z - era * 146_097
        let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        let y = yoe + era * 400
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        let mp = (5 * doy + 2) / 153
        let d = doy - (153 * mp + 2) / 5 + 1
        let m = mp + (mp < 10 ? 3 : -9)
        let year = y + (m <= 2 ? 1 : 0)
        let ys = year < 1000 ? String(repeating: "0", count: max(0, 4 - String(year).count)) + String(year) : String(year)
        let ms = m < 10 ? "0\(m)" : "\(m)"
        let ds = d < 10 ? "0\(d)" : "\(d)"
        return "\(ys)-\(ms)-\(ds)"
    }
}

// MARK: - Stream Coverage (S01)

/// Occupied-seconds per-stream coverage over a half-open night window `[start, end)`.
///
/// Numerator for each stream is the cardinality of distinct corrected integer seconds in `[start, end)`
/// holding at least one independently valid observation:
///   - HR: 25...240 bpm
///   - Gravity: finite (x, y, z) with non-zero L2 norm
///   - R-R: 300...2000 ms inclusive
///   - Skin temp: finite °C in [5, 45]
///   - Band state: any observed code in [start, end)
///
/// `isGravitySparse` is strictly `4 * gravitySeconds <= expectedSeconds` (25.0% inclusive!).
public struct SleepStreamCoverage: Equatable, Codable, Sendable {
    public let expectedSeconds: Int
    public let hrSeconds: Int
    public let gravitySeconds: Int
    public let rrSeconds: Int
    public let skinTempSeconds: Int
    let bandSeconds: Int

    public init(
        expectedSeconds: Int,
        hrSeconds: Int,
        gravitySeconds: Int,
        rrSeconds: Int,
        skinTempSeconds: Int,
        bandSeconds: Int = 0
    ) {
        self.expectedSeconds = max(0, expectedSeconds)
        self.hrSeconds = max(0, hrSeconds)
        self.gravitySeconds = max(0, gravitySeconds)
        self.rrSeconds = max(0, rrSeconds)
        self.skinTempSeconds = max(0, skinTempSeconds)
        self.bandSeconds = max(0, bandSeconds)
    }

    /// True iff gravity covers at most 25.0% of expected seconds (inclusive: `4 * N_gravity <= D`).
    package var isGravitySparse: Bool {
        expectedSeconds > 0 && (4 * gravitySeconds <= expectedSeconds)
    }

    /// Rounded whole percent (half away from zero), nil when `expectedSeconds == 0`.
    public func percent(_ coveredSeconds: Int) -> Int? {
        guard expectedSeconds > 0 else { return nil }
        return SleepProvenanceMath.roundHalfAway(100.0 * Double(coveredSeconds) / Double(expectedSeconds))
    }

    /// One-decimal percent (rounded half away), nil when `expectedSeconds == 0`.
    func percentTenth(_ coveredSeconds: Int) -> Double? {
        guard expectedSeconds > 0 else { return nil }
        return Double(SleepProvenanceMath.roundHalfAway(1000.0 * Double(coveredSeconds) / Double(expectedSeconds))) / 10.0
    }

    /// Formatted one-decimal percent string (e.g. `"25.0%"`), or nil when `expectedSeconds == 0`.
    func percentText(_ coveredSeconds: Int) -> String? {
        guard let tenths = expectedSeconds > 0
            ? SleepProvenanceMath.roundHalfAway(1000.0 * Double(coveredSeconds) / Double(expectedSeconds))
            : nil else { return nil }
        let whole = tenths / 10
        let frac = abs(tenths % 10)
        return "\(whole).\(frac)%"
    }

    /// Compute coverage from raw typed sensor observations over `[start, end)`.
    public static func compute(
        start: Int,
        end: Int,
        hr: [(ts: Int, bpm: Int)],
        gravity: [(ts: Int, x: Double, y: Double, z: Double)],
        rr: [(ts: Int, rrMs: Int)],
        skinTemp: [(ts: Int, celsius: Double)],
        bandTs: [Int] = []
    ) -> SleepStreamCoverage {
        let d = max(0, end - start)
        guard d > 0 else {
            return SleepStreamCoverage(expectedSeconds: 0, hrSeconds: 0, gravitySeconds: 0,
                                       rrSeconds: 0, skinTempSeconds: 0, bandSeconds: 0)
        }
        var hrSet = Set<Int>()
        for s in hr where s.ts >= start && s.ts < end && s.bpm >= 25 && s.bpm <= 240 {
            hrSet.insert(s.ts)
        }
        var gravSet = Set<Int>()
        for g in gravity where g.ts >= start && g.ts < end
            && g.x.isFinite && g.y.isFinite && g.z.isFinite
            && (g.x * g.x + g.y * g.y + g.z * g.z) > 0.0 {
            gravSet.insert(g.ts)
        }
        var rrSet = Set<Int>()
        for r in rr where r.ts >= start && r.ts < end && r.rrMs >= 300 && r.rrMs <= 2000 {
            rrSet.insert(r.ts)
        }
        var skinSet = Set<Int>()
        for t in skinTemp where t.ts >= start && t.ts < end && t.celsius.isFinite && t.celsius >= 5.0 && t.celsius <= 45.0 {
            skinSet.insert(t.ts)
        }
        var bandSet = Set<Int>()
        for b in bandTs where b >= start && b < end {
            bandSet.insert(b)
        }
        return SleepStreamCoverage(
            expectedSeconds: d,
            hrSeconds: hrSet.count,
            gravitySeconds: gravSet.count,
            rrSeconds: rrSet.count,
            skinTempSeconds: skinSet.count,
            bandSeconds: bandSet.count
        )
    }

    /// Convenience overload taking already-validated integer timestamps.
    static func computeFromValidTimestamps(
        start: Int,
        end: Int,
        hrTs: [Int],
        gravityTs: [Int],
        rrTs: [Int],
        skinTs: [Int],
        bandTs: [Int] = []
    ) -> SleepStreamCoverage {
        let d = max(0, end - start)
        guard d > 0 else {
            return SleepStreamCoverage(expectedSeconds: 0, hrSeconds: 0, gravitySeconds: 0,
                                       rrSeconds: 0, skinTempSeconds: 0, bandSeconds: 0)
        }
        func count(_ xs: [Int]) -> Int {
            var s = Set<Int>()
            for t in xs where t >= start && t < end { s.insert(t) }
            return s.count
        }
        return SleepStreamCoverage(
            expectedSeconds: d,
            hrSeconds: count(hrTs),
            gravitySeconds: count(gravityTs),
            rrSeconds: count(rrTs),
            skinTempSeconds: count(skinTs),
            bandSeconds: count(bandTs)
        )
    }
}

// MARK: - Epoch Confidence & R18 Quality Exclusion (S02, S03, S05)

/// Per-epoch posterior & quality/abstention classification.
public struct SleepEpochConfidence: Equatable, Sendable {
    static let unsureThreshold: Double = SleepProvenanceConstants.unsureThreshold
    static let unsureEpsilon: Double = SleepProvenanceConstants.unsureEpsilon
    public static let unscoredMinEpochs: Int = SleepProvenanceConstants.unscoredMinEpochs
    static let stageOrder: [String] = ["awake", "light", "deep", "rem"]

    /// Per-epoch forward-backward posterior result.
    package struct PosteriorResult: Equatable, Sendable {
        package let conf: Double?
        package let margin: Double?
        let binaryAsleepProb: Double?
        package let gamma: [String: Double]?

        package init(conf: Double?, margin: Double?, binaryAsleepProb: Double?, gamma: [String: Double]?) {
            self.conf = conf
            self.margin = margin
            self.binaryAsleepProb = binaryAsleepProb
            self.gamma = gamma
        }
    }

    package let kinds: [SleepEpochKind]
    public let confidence: [Double?]
    let binaryAsleepProb: [Double?]
    package let excludedOffWrist: Int
    package let excludedOnWrist: Int
    let excludedHrFlag: Int
    let excludedRrOvercount: Int
    let excludedRrCount: Int

    public init(
        kinds: [SleepEpochKind],
        confidence: [Double?],
        binaryAsleepProb: [Double?] = [],
        excludedOffWrist: Int = 0,
        excludedOnWrist: Int = 0,
        excludedHrFlag: Int = 0,
        excludedRrOvercount: Int = 0,
        excludedRrCount: Int = 0
    ) {
        self.kinds = kinds
        self.confidence = confidence
        self.binaryAsleepProb = binaryAsleepProb.count == kinds.count
            ? binaryAsleepProb
            : [Double?](repeating: nil, count: kinds.count)
        self.excludedOffWrist = excludedOffWrist
        self.excludedOnWrist = excludedOnWrist
        self.excludedHrFlag = excludedHrFlag
        self.excludedRrOvercount = excludedRrOvercount
        self.excludedRrCount = excludedRrCount
    }

    public var total: Int { kinds.count }
    public var scored: Int { kinds.filter { $0 == .scored || $0 == .unsure }.count }
    var unsure: Int { kinds.filter { $0 == .unsure }.count }
    public var unscored: Int { kinds.filter { $0 == .unscored }.count }
    var excludedUnion: Int { kinds.filter(\.isExcluded).count }

    /// Unsure fraction over scorable epochs (`unsure / scorable`), nil when `scorable == 0`.
    var unsureFraction: Double? {
        scored > 0 ? Double(unsure) / Double(scored) : nil
    }

    /// Unscored + excluded fraction over all epochs (`(unscored + excluded) / total`), nil when `total == 0`.
    var unscoredFraction: Double? {
        total > 0 ? Double(unscored + excludedUnion) / Double(total) : nil
    }

    /// Preserve the decoded stages on observed time; never carry a label across a long sensor hole.
    static func abstainInHoles(_ stages: [StageSegment], start: Int, end: Int,
                               hr: [HRSample], gravity: [GravitySample]) -> [StageSegment] {
        guard end > start else { return [] }
        return masking(stages, from: start, ranges: holes(start: start, end: end, hr: hr, gravity: gravity))
    }

    /// The parts of the time between two blocks of a night in which nothing was read. THE answer to what is awake there and what is
    /// not known. A gap shorter than the shortest hole is awake.
    public static func unread(in gap: Range<Int>, hr: [HRSample], gravity: [GravitySample]) -> [Range<Int>] {
        gap.count < 30 * unscoredMinEpochs ? [] : holes(start: gap.lowerBound, end: gap.upperBound, hr: hr, gravity: gravity)
    }

    /// The stretches of `unscoredMinEpochs` or more without a heart rate or a movement reading, or all of it when there is none.
    private static func holes(start: Int, end: Int, hr: [HRSample], gravity: [GravitySample]) -> [Range<Int>] {
        let n = (end - start + 29) / 30
        var seen = [Bool](repeating: false, count: n)
        for h in hr where h.ts >= start && h.ts < end && (25...240).contains(h.bpm) {
            seen[(h.ts - start) / 30] = true
        }
        for g in gravity where g.ts >= start && g.ts < end && g.x.isFinite && g.y.isFinite && g.z.isFinite
            && (g.x != 0 || g.y != 0 || g.z != 0) {
            seen[(g.ts - start) / 30] = true
        }
        var holes: [Range<Int>] = []
        var i = 0
        while i < n {
            if seen[i] { i += 1; continue }
            let first = i
            while i < n && !seen[i] { i += 1 }
            if i - first >= unscoredMinEpochs || i - first == n {
                holes.append((start + first * 30)..<min(end, start + i * 30))
            }
        }
        return holes
    }

    package static func excludingR18Cells(_ session: SleepSession, masked: [Bool]) -> SleepSession {
        let start = session.start, end = session.end, n = masked.count
        var ranges: [Range<Int>] = []
        var i = 0
        while i < n {
            if !masked[i] { i += 1; continue }
            let lo = i
            while i < n && masked[i] { i += 1 }
            ranges.append((start + lo * 30)..<min(end, start + i * 30))
        }
        guard !ranges.isEmpty else { return session }
        let stages = masking(session.stages, from: start, ranges: ranges)
        return SleepSession(start: start, end: end, efficiency: SleepStager.efficiency(start: start, end: end, stages: stages),
                            stages: stages, restingHR: session.restingHR, avgHRV: session.avgHRV, hrOnly: session.hrOnly,
                            readings: session.readings)
    }

    static func masking(_ stages: [StageSegment], from start: Int, ranges: [Range<Int>]) -> [StageSegment] {
        guard !ranges.isEmpty else { return stages }
        var out: [StageSegment] = []
        var iStage = 0
        var cursor = start
        for hole in ranges {
            while iStage < stages.count && stages[iStage].start < hole.lowerBound {
                let stage = stages[iStage]
                let s = max(stage.start, cursor), e = min(stage.end, hole.lowerBound)
                if e > s { out.append(StageSegment(start: s, end: e, stage: stage.stage)) }
                if stage.end > hole.lowerBound { break }
                iStage += 1
            }
            out.append(StageSegment(start: hole.lowerBound, end: hole.upperBound, stage: "unscored"))
            cursor = hole.upperBound
        }
        for stage in stages.dropFirst(iStage) where stage.end > cursor {
            out.append(StageSegment(start: max(stage.start, cursor), end: stage.end, stage: stage.stage))
        }
        return out
    }

    /// Mean confidence of scorable epochs × 1000, rounded half away; nil when none have confidence.
    var meanConfidenceQ: Int? {
        var sum = 0.0, count = 0
        for i in kinds.indices where kinds[i] == .scored || kinds[i] == .unsure {
            if let c = confidence[i], c.isFinite {
                sum += c
                count += 1
            }
        }
        guard count > 0 else { return nil }
        return SleepProvenanceMath.roundHalfAway((sum / Double(count)) * 1000.0)
    }

    /// Exact log-sum-exp forward–backward posterior over HMM emissions and transition matrix (Rabiner 1989).
    ///
    /// Decodes each maximal contiguous valid block independently (resetting transitions across gaps).
    /// `transition[from][to]` are probabilities in `[0, 1]` (`0` maps to `-infinity`, or `log(1e-9)` when
    /// `floorZeroTransitions` is true to match `SleepStagerV2.viterbi`'s exact lattice).
    /// `logPrior[s]` are log initial probabilities (uniform `0.0` if omitted for a state).
    static func posterior(
        emissions: [[String: Double]],
        transition: [String: [String: Double]],
        logPrior: [String: Double],
        labels: [String],
        validMask: [Bool]? = nil,
        floorZeroTransitions: Bool = false
    ) -> [PosteriorResult] {
        let n = emissions.count
        guard n > 0 else { return [] }
        let mask = validMask ?? [Bool](repeating: true, count: n)
        let states = stageOrder
        let kCount = states.count

        var logA = [[Double]](repeating: [Double](repeating: -Double.infinity, count: kCount), count: kCount)
        for r in 0..<kCount {
            let row = transition[states[r]] ?? [:]
            for c in 0..<kCount {
                let p = row[states[c]] ?? 0.0
                if floorZeroTransitions {
                    logA[r][c] = log(max(p, 1e-9))
                } else {
                    logA[r][c] = p > 0.0 ? log(p) : -Double.infinity
                }
            }
        }
        let pi = states.map { logPrior[$0] ?? 0.0 }

        var results = [PosteriorResult](repeating: PosteriorResult(conf: nil, margin: nil, binaryAsleepProb: nil, gamma: nil), count: n)

        var idx = 0
        while idx < n {
            if !mask[idx] { idx += 1; continue }
            var endIdx = idx
            while endIdx < n && mask[endIdx] { endIdx += 1 }
            let len = endIdx - idx

            // Forward pass in log space.
            var alpha = [[Double]](repeating: [Double](repeating: -Double.infinity, count: kCount), count: len)
            for s in 0..<kCount {
                let em = emissions[idx][states[s]] ?? -Double.infinity
                alpha[0][s] = pi[s] + em
            }
            if len > 1 {
                for t in 1..<len {
                    let eMap = emissions[idx + t]
                    for s in 0..<kCount {
                        let em = eMap[states[s]] ?? -Double.infinity
                        var terms = [Double](repeating: -Double.infinity, count: kCount)
                        for r in 0..<kCount {
                            terms[r] = alpha[t - 1][r] + logA[r][s]
                        }
                        alpha[t][s] = em + SleepProvenanceMath.logSumExp(terms)
                    }
                }
            }

            // Backward pass in log space.
            var beta = [[Double]](repeating: [Double](repeating: 0.0, count: kCount), count: len)
            if len > 1 {
                for t in stride(from: len - 2, through: 0, by: -1) {
                    let eNext = emissions[idx + t + 1]
                    for r in 0..<kCount {
                        var terms = [Double](repeating: -Double.infinity, count: kCount)
                        for s in 0..<kCount {
                            let em = eNext[states[s]] ?? -Double.infinity
                            terms[s] = logA[r][s] + em + beta[t + 1][s]
                        }
                        beta[t][r] = SleepProvenanceMath.logSumExp(terms)
                    }
                }
            }

            // Posterior gamma_t(s) and confidence on the decoded path label.
            for t in 0..<len {
                var logPost = [Double](repeating: -Double.infinity, count: kCount)
                for s in 0..<kCount {
                    logPost[s] = alpha[t][s] + beta[t][s]
                }
                let denom = SleepProvenanceMath.logSumExp(logPost)
                var probs = [Double](repeating: 0.0, count: kCount)
                if denom.isFinite {
                    for s in 0..<kCount {
                        let v = exp(logPost[s] - denom)
                        probs[s] = min(max(v, 0.0), 1.0)
                    }
                }
                var gammaMap: [String: Double] = [:]
                for s in 0..<kCount { gammaMap[states[s]] = probs[s] }

                let rawLabel = (idx + t < labels.count) ? labels[idx + t].lowercased() : "light"
                let canonical = (rawLabel == "wake") ? "awake" : rawLabel
                let conf = gammaMap[canonical] ?? probs.max() ?? 0.0
                let sortedP = probs.sorted(by: >)
                let margin = sortedP.count >= 2 ? max(0.0, sortedP[0] - sortedP[1]) : 1.0
                let asleepProb = min(max((gammaMap["light"] ?? 0.0) + (gammaMap["deep"] ?? 0.0) + (gammaMap["rem"] ?? 0.0), 0.0), 1.0)
                results[idx + t] = PosteriorResult(conf: conf, margin: margin, binaryAsleepProb: asleepProb, gamma: gammaMap)
            }
            idx = endIdx
        }
        return results
    }

    /// Classify every epoch in a session according to R18 quality rules, data-hole unscored runs,
    /// and posterior confidence `< 0.60` (tolerance `1e-12`).
    public static func classify(
        posterior: [Double?]?,
        binaryAsleepProb: [Double?]? = nil,
        hrPresent: [Bool],
        gravityPresent: [Bool],
        offWrist: [Bool],
        onWristBad: [Bool]? = nil,
        hrFlagBad: [Bool]? = nil,
        rrCountBad: [Bool]? = nil,
        rrBeatTimeMs: [Int]? = nil,
        epochDurationS: [Int]? = nil,
        explicitUnscored: [Bool]? = nil,
        rrOvercountNight: Bool = false,
        auxExpired: Bool = false,
        unscoredMinEpochs: Int = SleepEpochConfidence.unscoredMinEpochs
    ) -> SleepEpochConfidence {
        let n = max(hrPresent.count, gravityPresent.count)
        guard n > 0 else {
            return SleepEpochConfidence(kinds: [], confidence: [])
        }
        func at(_ arr: [Bool]?, _ i: Int) -> Bool {
            guard let arr, i < arr.count else { return false }
            return arr[i]
        }

        // First mark R18 & off-wrist exclusions (tracking per-cause counts independently and union via kinds).
        var kinds = [SleepEpochKind](repeating: .scored, count: n)
        var cOffWrist = 0, cOnWrist = 0, cHrFlag = 0, cRrOver = 0, cRrCount = 0

        for i in 0..<n {
            let isOff = at(offWrist, i)
            let isOnBad = at(onWristBad, i)
            let isHrBad = at(hrFlagBad, i)
            let isCountBad = at(rrCountBad, i)
            let d = (epochDurationS != nil && i < epochDurationS!.count) ? epochDurationS![i] : 30
            let beatMs = (rrBeatTimeMs != nil && i < rrBeatTimeMs!.count) ? rrBeatTimeMs![i] : 0
            let isRrOver = beatMs > 1100 * d

            if isOff { cOffWrist += 1 }
            if isOnBad { cOnWrist += 1 }
            if isHrBad { cHrFlag += 1 }
            if isCountBad { cRrCount += 1 }
            if isRrOver { cRrOver += 1 }

            // Assign single primary kind code in precedence order: offWrist > onWrist > hrFlag/rrCount > rrOvercount.
            if isOff {
                kinds[i] = .excludedOffWrist
            } else if isOnBad {
                kinds[i] = .excludedOnWrist
            } else if isHrBad || isCountBad {
                kinds[i] = .excludedHrFlag
            } else if isRrOver {
                kinds[i] = .excludedRrOvercount
            }
        }

        // Mark explicit unscored cells.
        if let exp = explicitUnscored {
            for i in 0..<min(n, exp.count) where exp[i] && !kinds[i].isExcluded {
                kinds[i] = .unscored
            }
        }

        // Mark maximal contiguous runs of >= unscoredMinEpochs epochs with neither HR nor gravity as unscored.
        var i = 0
        while i < n {
            let empty = !kinds[i].isExcluded && !at(hrPresent, i) && !at(gravityPresent, i)
            if !empty { i += 1; continue }
            var j = i
            while j < n && !kinds[j].isExcluded && !at(hrPresent, j) && !at(gravityPresent, j) {
                j += 1
            }
            if (j - i) >= unscoredMinEpochs || j - i == n {
                for k in i..<j { kinds[k] = .unscored }
            }
            i = j
        }

        // Apply posterior confidence on scorable epochs (unsure iff conf + eps < 0.60; equality >= 0.60 scores).
        var confOut = [Double?](repeating: nil, count: n)
        var binOut = [Double?](repeating: nil, count: n)
        for idx in 0..<n {
            guard kinds[idx] == .scored else { continue }
            if let bp = binaryAsleepProb, idx < bp.count { binOut[idx] = bp[idx] }
            if let post = posterior, idx < post.count, let c = post[idx], c.isFinite {
                let clamped = min(max(c, 0.0), 1.0)
                confOut[idx] = clamped
                if clamped + unsureEpsilon < unsureThreshold {
                    kinds[idx] = .unsure
                }
            }
        }

        return SleepEpochConfidence(
            kinds: kinds,
            confidence: confOut,
            binaryAsleepProb: binOut,
            excludedOffWrist: cOffWrist,
            excludedOnWrist: cOnWrist,
            excludedHrFlag: cHrFlag,
            excludedRrOvercount: cRrOver,
            excludedRrCount: cRrCount
        )
    }
}

// MARK: - Deterministic RLE Epoch Sidecar (Lane B)

/// Compact, deterministic run-length encoded epoch sidecar stored in `coreHostState`
/// (`sleep.epochs.v1:<computedId>:<startTs>`), bound to `stagesJSON` via FNV-1a 64 signature.
package struct SleepEpochSidecar: Equatable, Codable, Sendable {
    package let v: Int
    package let s: Int
    package let e: Int
    package let g: Int
    package let m: Int
    package let eng: Int
    let sig: String
    package let n: Int
    package let r: [[Int]]

    package init(v: Int = 1, s: Int, e: Int, g: Int = 30, m: Int, eng: Int, sig: String, n: Int, r: [[Int]]) {
        self.v = v
        self.s = s
        self.e = e
        self.g = g
        self.m = m
        self.eng = eng
        self.sig = sig
        self.n = n
        self.r = r
    }

    /// FNV-1a 64-bit signature of `stagesJSON` UTF-8 bytes.
    package static func signature(_ stagesJSON: String) -> UInt64 {
        SleepProvenanceMath.fnv1a64(stagesJSON)
    }

    /// Encode epoch kinds & confidences into a deterministic sorted-keys JSON string.
    /// Codes `0...19` carry a confidence decile; `100`/`101` mean scored/unsure with absent confidence.
    package static func encode(
        start: Int,
        end: Int,
        method: Int,
        engine: Int,
        stagesJSON: String,
        epochs: SleepEpochConfidence,
        gridSeconds: Int = 30
    ) -> String {
        var runs: [[Int]] = []
        for i in epochs.kinds.indices {
            let k = epochs.kinds[i]
            let code: Int
            if k == .scored || k == .unsure {
                if let c = epochs.confidence[i], c.isFinite {
                    code = k.rawValue * 10 + min(9, max(0, Int(floor(c * 10.0))))
                } else {
                    code = 100 + k.rawValue
                }
            } else {
                code = k.rawValue * 10
            }
            if let last = runs.last, last[0] == code {
                runs[runs.count - 1][1] = last[1] + 1
            } else {
                runs.append([code, 1])
            }
        }
        let sidecar = SleepEpochSidecar(
            v: 1,
            s: start,
            e: end,
            g: gridSeconds,
            m: method,
            eng: engine,
            sig: SleepProvenanceMath.hex64(signature(stagesJSON)),
            n: epochs.kinds.count,
            r: runs
        )
        let enc = JSONEncoder()
        enc.outputFormatting = [.sortedKeys]
        guard let data = try? enc.encode(sidecar),
              let text = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return text
    }

    /// Decode and verify signature and run-length sum; returns `nil` on any mismatch or corruption.
    package static func decode(_ text: String, expectingStagesJSON: String) -> SleepEpochSidecar? {
        guard let data = text.data(using: .utf8),
              let sc = try? JSONDecoder().decode(SleepEpochSidecar.self, from: data) else {
            return nil
        }
        guard sc.v == 1, sc.n >= 0 else { return nil }
        let expectedSig = SleepProvenanceMath.hex64(signature(expectingStagesJSON))
        guard sc.sig == expectedSig else { return nil }
        var total = 0
        for run in sc.r {
            guard run.count == 2, run[1] > 0, run[1] <= sc.n - total else { return nil }
            let code = run[0]
            guard (0..<20).contains(code) || code == 100 || code == 101
                || (code >= 0 && code % 10 == 0 && SleepEpochKind(rawValue: code / 10)?.isExcluded == true)
                || code == 90 else { return nil }
            total += run[1]
        }
        guard total == sc.n else { return nil }
        return sc
    }

    /// Expand RLE into parallel `(kinds, approxConfQ)` arrays (`confQ = decile * 100 + 50`, or `-1` when absent).
    package func expand(hasConfidenceBasis: Bool = true) -> (kinds: [SleepEpochKind], confQ: [Int]) {
        var kinds: [SleepEpochKind] = []
        var confQ: [Int] = []
        kinds.reserveCapacity(n)
        confQ.reserveCapacity(n)
        for run in r {
            let code = run[0], len = run[1]
            let kindRaw = code >= 100 ? code - 100 : code / 10
            let decile = code % 10
            let kind = SleepEpochKind(rawValue: kindRaw) ?? .scored
            let q = (code < 100 && hasConfidenceBasis && (kind == .scored || kind == .unsure))
                ? (decile * 100 + 50)
                : -1
            for _ in 0..<len {
                kinds.append(kind)
                confQ.append(q)
            }
        }
        return (kinds, confQ)
    }
}

// MARK: - Clock Offset & DST Wake-Day Assignment (S06)

/// Pure clock offset estimation, bad-clock quarantine, and per-instant DST wake-day assignment.
enum SleepClock {
    struct Anchor: Equatable, Codable, Sendable {
        let strapUnix: Int
        let wallUnix: Int
        init(strapUnix: Int, wallUnix: Int) {
            self.strapUnix = strapUnix
            self.wallUnix = wallUnix
        }
    }

    /// Pure UTC-transition timezone table so Swift & Kotlin evaluate identical DST rules.
    struct ZoneRule: Equatable, Codable, Sendable {
        struct Transition: Equatable, Codable, Sendable {
            let utcEpoch: Int
            let offsetSec: Int
            init(utcEpoch: Int, offsetSec: Int) {
                self.utcEpoch = utcEpoch
                self.offsetSec = offsetSec
            }
        }

        let defaultOffsetSec: Int
        let transitions: [Transition]

        init(defaultOffsetSec: Int = 0, transitions: [Transition] = []) {
            self.defaultOffsetSec = defaultOffsetSec
            self.transitions = transitions.sorted { $0.utcEpoch < $1.utcEpoch }
        }

        /// Resolve UTC offset in seconds at exact instant `utcEpoch`.
        func offsetSec(at utcEpoch: Int) -> Int {
            var off = defaultOffsetSec
            for tr in transitions {
                if utcEpoch >= tr.utcEpoch {
                    off = tr.offsetSec
                } else {
                    break
                }
            }
            return off
        }
    }

    struct Result: Equatable, Codable, Sendable {
        let startTs: Int?
        let endTs: Int?
        let durationS: Int
        let fullEpochs30: Int
        let appliedOffsetS: Int
        let clockSource: SleepClockSource
        let wakeDay: String?
        let badClock: Bool
        let rejectedCount: Int
    }

    static let maxAnchorJitterS: Int = 2
    static let minPlausibleUnix: Int = 1_577_836_800 // 2020-01-01T00:00:00Z

    /// Apply median anchor offset once (never double-shift), verify anchor consistency (`<= 2 s`),
    /// and assign local wake day from the exclusive `endTs` instant using per-instant `zone` rules.
    static func assign(
        rawStart: Int,
        rawEnd: Int,
        anchors: [Anchor],
        zone: ZoneRule,
        alreadyCorrected: Bool = false
    ) -> Result {
        guard rawEnd > rawStart else {
            return Result(startTs: nil, endTs: nil, durationS: 0, fullEpochs30: 0,
                          appliedOffsetS: 0, clockSource: .badClock, wakeDay: nil,
                          badClock: true, rejectedCount: 1)
        }
        if alreadyCorrected {
            let dur = rawEnd - rawStart
            let day = SleepProvenanceMath.civilDay(utcEpoch: rawEnd, offsetSec: zone.offsetSec(at: rawEnd))
            return Result(startTs: rawStart, endTs: rawEnd, durationS: dur, fullEpochs30: dur / 30,
                          appliedOffsetS: 0, clockSource: .strapClockCorrected, wakeDay: day,
                          badClock: false, rejectedCount: 0)
        }
        if anchors.count < 2 {
            // Absent or insufficient anchors: keep plausible raw as unverified.
            if rawStart < minPlausibleUnix || rawEnd < minPlausibleUnix {
                return Result(startTs: nil, endTs: nil, durationS: 0, fullEpochs30: 0,
                              appliedOffsetS: 0, clockSource: .badClock, wakeDay: nil,
                              badClock: true, rejectedCount: 1)
            }
            let dur = rawEnd - rawStart
            let day = SleepProvenanceMath.civilDay(utcEpoch: rawEnd, offsetSec: zone.offsetSec(at: rawEnd))
            return Result(startTs: rawStart, endTs: rawEnd, durationS: dur, fullEpochs30: dur / 30,
                          appliedOffsetS: 0, clockSource: .unverified, wakeDay: day,
                          badClock: false, rejectedCount: 0)
        }

        // Check monotonicity of anchors.
        for i in 1..<anchors.count {
            if anchors[i].strapUnix < anchors[i - 1].strapUnix || anchors[i].wallUnix < anchors[i - 1].wallUnix {
                return Result(startTs: nil, endTs: nil, durationS: 0, fullEpochs30: 0,
                              appliedOffsetS: 0, clockSource: .badClock, wakeDay: nil,
                              badClock: true, rejectedCount: 1)
            }
        }

        let diffs = anchors.map { $0.wallUnix - $0.strapUnix }.sorted()
        let mid = diffs.count / 2
        let offsetDouble = (diffs.count % 2 == 1)
            ? Double(diffs[mid])
            : Double(diffs[mid - 1] + diffs[mid]) / 2.0
        let o = SleepProvenanceMath.roundHalfAway(offsetDouble)

        // Require max |diff - o| <= 2 s.
        for d in diffs where abs(d - o) > maxAnchorJitterS {
            return Result(startTs: nil, endTs: nil, durationS: 0, fullEpochs30: 0,
                          appliedOffsetS: 0, clockSource: .badClock, wakeDay: nil,
                          badClock: true, rejectedCount: 1)
        }

        let start = rawStart + o
        let end = rawEnd + o
        guard start >= minPlausibleUnix, end > start else {
            return Result(startTs: nil, endTs: nil, durationS: 0, fullEpochs30: 0,
                          appliedOffsetS: 0, clockSource: .badClock, wakeDay: nil,
                          badClock: true, rejectedCount: 1)
        }
        let dur = end - start
        let src: SleepClockSource = (o != 0) ? .strapClockCorrected : .strapClockRaw
        let day = SleepProvenanceMath.civilDay(utcEpoch: end, offsetSec: zone.offsetSec(at: end))
        return Result(startTs: start, endTs: end, durationS: dur, fullEpochs30: dur / 30,
                      appliedOffsetS: o, clockSource: src, wakeDay: day,
                      badClock: false, rejectedCount: 0)
    }
}

// MARK: - Binary Nap Staging & Candidate Resolution (S07)

/// Resolved daytime nap candidate for review UI & lifecycle verification.
public struct SleepNapCandidate: Equatable, Codable, Sendable {
    public enum State: String, Codable, Equatable, Sendable {
        case pending
        case accepted
        case dismissed
    }

    public let id: String
    public let start: Int
    public let end: Int
    package let meanHr: Int?
    package let order: Double
    public let state: State
    /// The share of the nap's minutes that have a heart rate, and why there is no mean of it.
    package let heartRatePercent: Int?
    let meanHrMissing: MissingFigure?

    public init(id: String, start: Int, end: Int, meanHr: Int?, order: Double, state: State, heartRatePercent: Int? = nil) {
        self.id = id
        self.start = start
        self.end = end
        self.meanHr = meanHr
        self.order = order
        self.state = state
        self.heartRatePercent = heartRatePercent
        meanHrMissing = meanHr != nil ? nil : heartRatePercent.flatMap { MeasuredEnough.whyNoAverage(percent: $0) }
    }

    static func idFor(start: Int, end: Int) -> String { "\(start)|\(end)" }

    /// Overlap >= 50% of shorter duration: `2 * intersection >= min(durA, durB)`.
    static func overlapsHalf(_ a: (start: Int, end: Int), _ b: (start: Int, end: Int)) -> Bool {
        let ov = min(a.end, b.end) - max(a.start, b.start)
        guard ov > 0 else { return false }
        let shorter = min(max(1, a.end - a.start), max(1, b.end - b.start))
        return 2 * ov >= shorter
    }

    /// Resolve a candidate against accepted windows and dismissed ids/windows.
    public static func resolve(
        start: Int,
        end: Int,
        meanHr: Int?,
        order: Double,
        acceptedWindows: [(start: Int, end: Int)],
        dismissedIds: Set<String>,
        dismissedWindows: [(start: Int, end: Int)] = [],
        heartRatePercent: Int? = nil
    ) -> SleepNapCandidate {
        let cid = idFor(start: start, end: end)
        let span = (start: start, end: end)
        let state: State
        if acceptedWindows.contains(where: { overlapsHalf(span, $0) }) {
            state = .accepted
        } else if dismissedIds.contains(cid) || dismissedWindows.contains(where: { overlapsHalf(span, $0) }) {
            state = .dismissed
        } else {
            state = .pending
        }
        return SleepNapCandidate(id: cid, start: start, end: end, meanHr: meanHr, order: order, state: state,
                                 heartRatePercent: heartRatePercent)
    }

    public static func resolve(
        _ c: NapDetector.Candidate,
        acceptedWindows: [(start: Int, end: Int)],
        dismissedIds: Set<String>,
        dismissedWindows: [(start: Int, end: Int)] = []
    ) -> SleepNapCandidate {
        resolve(start: c.start, end: c.end, meanHr: c.meanHr, order: c.confidence,
                acceptedWindows: acceptedWindows, dismissedIds: dismissedIds, dismissedWindows: dismissedWindows,
                heartRatePercent: c.heartRatePercent)
    }
}

/// Clean-room binary (`"asleep"` / `"wake"`) nap stager (S07).
///
/// Never fabricates Light/Deep/REM and never falls back to all-`"wake"` on an accepted manual nap
/// when raw streams are absent (which would make the nap disappear and zero its sleep-debt credit).
package enum SleepNapStaging {
    static let stillDeltaMaxG: Double = 0.01
    static let hrDipMult: Double = 0.90
    package static let epochS: Int = 30
    static let minAdjacentGravPairs: Int = 15
    static let minHrSecondsPerCell: Int = 15

    package struct Result: Equatable, Sendable {
        package let segments: [StageSegment]
        let asleepSeconds: Int
        let wakeSeconds: Int
        let unscoredSeconds: Int
        package let anchorBpm: Double?
        package let qualifiedSuggestion: Bool
    }

    /// Stage a nap window `[start, end)` into strictly `"asleep"` / `"wake"` (or `"unscored"` on deficient cells).
    /// When `allowNoRawFallback` is true and neither HR nor gravity is available in `[start, end)`,
    /// emits a single `"asleep"` segment over `[start, end)` so an accepted/manual nap retains its asleep credit.
    package static func twoClass(
        start: Int,
        end: Int,
        gravity: [GravitySample],
        hr: [HRSample],
        awakeAnchorBpm: Double? = nil,
        allowNoRawFallback: Bool = true
    ) -> Result {
        guard end > start else {
            return Result(segments: [], asleepSeconds: 0, wakeSeconds: 0, unscoredSeconds: 0,
                          anchorBpm: awakeAnchorBpm, qualifiedSuggestion: false)
        }
        let inGrav = gravity.filter { $0.ts >= start && $0.ts < end && $0.x.isFinite && $0.y.isFinite && $0.z.isFinite
            && ($0.x != 0 || $0.y != 0 || $0.z != 0) }
        let inHr = hr.filter { $0.ts >= start && $0.ts < end && $0.bpm >= 25 && $0.bpm <= 240 }

        if inGrav.isEmpty && inHr.isEmpty {
            if allowNoRawFallback {
                return Result(
                    segments: [StageSegment(start: start, end: end, stage: "asleep")],
                    asleepSeconds: end - start, wakeSeconds: 0, unscoredSeconds: 0,
                    anchorBpm: awakeAnchorBpm, qualifiedSuggestion: false
                )
            } else {
                return Result(
                    segments: [StageSegment(start: start, end: end, stage: "unscored")],
                    asleepSeconds: 0, wakeSeconds: 0, unscoredSeconds: end - start,
                    anchorBpm: awakeAnchorBpm, qualifiedSuggestion: false
                )
            }
        }

        // Resolve awake anchor: explicit parameter, or median of valid HR in preceding 4h [start-14400, start).
        let anchor: Double? = awakeAnchorBpm ?? {
            let preHr = hr.filter { $0.ts >= start - 14_400 && $0.ts < start && $0.bpm >= 25 && $0.bpm <= 240 }
            let bySec = Dictionary(grouping: preHr, by: \.ts).mapValues { Double($0.map(\.bpm).reduce(0, +)) / Double($0.count) }
            guard bySec.count >= 1800 else { return nil }
            let vals = bySec.values.sorted()
            let m = vals.count / 2
            return vals.count % 2 == 1 ? vals[m] : 0.5 * (vals[m - 1] + vals[m])
        }()

        // Index gravity and HR by integer second inside [start, end).
        var gravBySec: [Int: (Double, Double, Double)] = [:]
        for g in inGrav { gravBySec[g.ts] = (g.x, g.y, g.z) }
        var hrBySec: [Int: Double] = [:]
        for (ts, list) in Dictionary(grouping: inHr, by: \.ts) {
            hrBySec[ts] = Double(list.map(\.bpm).reduce(0, +)) / Double(list.count)
        }

        var rawSegments: [StageSegment] = []
        var asleepS = 0, wakeS = 0, unscoredS = 0
        var maxContigAsleepS = 0, curAsleepS = 0

        var t = start
        while t < end {
            let cellEnd = min(end, t + epochS)
            let dur = cellEnd - t

            // Gravity immobility check (adjacent 1-s pairs).
            var adjPairs = 0
            var maxDelta = 0.0
            for s in t..<(cellEnd - 1) {
                if let a = gravBySec[s], let b = gravBySec[s + 1] {
                    let dx = a.0 - b.0, dy = a.1 - b.1, dz = a.2 - b.2
                    let delta = (dx * dx + dy * dy + dz * dz).squareRoot()
                    adjPairs += 1
                    if delta > maxDelta { maxDelta = delta }
                }
            }
            let hrVals: [Double] = (t..<cellEnd).compactMap { hrBySec[$0] }.sorted()

            let stage: String
            if let anc = anchor {
                let minHrNeed = min(minHrSecondsPerCell, max(1, (dur + 1) / 2))
                let minGravNeed = min(minAdjacentGravPairs, max(1, (dur - 1) / 2))
                if hrVals.count < minHrNeed || (!allowNoRawFallback && adjPairs < minGravNeed) {
                    stage = "unscored"
                } else {
                    let mid = hrVals.count / 2
                    let medHr = hrVals.count % 2 == 1 ? hrVals[mid] : 0.5 * (hrVals[mid - 1] + hrVals[mid])
                    let gravStill = adjPairs < minGravNeed || maxDelta <= stillDeltaMaxG
                    stage = (gravStill && medHr <= anc * hrDipMult) ? "asleep" : "wake"
                }
            } else {
                if !allowNoRawFallback {
                    stage = "unscored"
                } else if adjPairs == 0 {
                    stage = "asleep"
                } else {
                    stage = maxDelta <= stillDeltaMaxG ? "asleep" : "wake"
                }
            }

            switch stage {
            case "asleep":
                asleepS += dur
                curAsleepS += dur
                if curAsleepS > maxContigAsleepS { maxContigAsleepS = curAsleepS }
            case "wake":
                wakeS += dur
                curAsleepS = 0
            default:
                unscoredS += dur
                curAsleepS = 0
            }

            if let last = rawSegments.last, last.stage == stage {
                rawSegments[rawSegments.count - 1].end = cellEnd
            } else {
                rawSegments.append(StageSegment(start: t, end: cellEnd, stage: stage))
            }
            t = cellEnd
        }

        let span = end - start
        let qualified = (anchor != nil) && (maxContigAsleepS >= 20 * 60) && (Double(asleepS) >= 0.8 * Double(span))
        return Result(
            segments: rawSegments,
            asleepSeconds: asleepS,
            wakeSeconds: wakeS,
            unscoredSeconds: unscoredS,
            anchorBpm: anchor,
            qualifiedSuggestion: qualified
        )
    }
}

// MARK: - Phillips SRI & Circular Midsleep (S09, S10)

/// Clean-room Phillips et al. (2017) Sleep Regularity Index and circular mean midsleep.
/// Strictly separate from legacy `SleepTimingConsistency` and `SleepStageTotals.habitualMidsleepSec`.
public struct SleepRegularity: Equatable, Codable, Sendable {
    public struct SriEpoch: Equatable, Codable, Sendable {
        public let ts: Int
        public let asleep: Bool
        public init(ts: Int, asleep: Bool) { self.ts = ts; self.asleep = asleep }
    }

    public struct SriResult: Equatable, Codable, Sendable {
        public let sri: Double?
        package let matchedPairs: Int
        let agreedPairs: Int
        public init(sri: Double?, matchedPairs: Int, agreedPairs: Int) {
            self.sri = sri
            self.matchedPairs = matchedPairs
            self.agreedPairs = agreedPairs
        }
    }

    package struct NightSpan: Equatable, Codable, Sendable {
        package let day: String
        let asleepStartTs: Int
        let asleepEndTs: Int
        package init(day: String, asleepStartTs: Int, asleepEndTs: Int) {
            self.day = day
            self.asleepStartTs = asleepStartTs
            self.asleepEndTs = asleepEndTs
        }
    }

    package struct MidsleepResult: Equatable, Codable, Sendable {
        let meanSec: Int?
        package let meanMin: Int?
        package let sdMin: Double?
        package let nightsUsed: Int
        let resultantLength: Double?
        package init(meanSec: Int?, meanMin: Int?, sdMin: Double?, nightsUsed: Int, resultantLength: Double?) {
            self.meanSec = meanSec
            self.meanMin = meanMin
            self.sdMin = sdMin
            self.nightsUsed = nightsUsed
            self.resultantLength = resultantLength
        }
    }

    public let sri: Double?
    package let matchedPairs: Int
    let dayPairs: Int
    let midsleepMin: Int?
    let midsleepMeanMin: Int?
    let midsleepSdMin: Double?
    public let nightsUsed: Int

    public init(
        sri: Double?,
        matchedPairs: Int,
        dayPairs: Int,
        midsleepMin: Int?,
        midsleepMeanMin: Int?,
        midsleepSdMin: Double?,
        nightsUsed: Int = 0
    ) {
        self.sri = sri
        self.matchedPairs = matchedPairs
        self.dayPairs = dayPairs
        self.midsleepMin = midsleepMin
        self.midsleepMeanMin = midsleepMeanMin
        self.midsleepSdMin = midsleepSdMin
        self.nightsUsed = nightsUsed
    }

    /// Phillips (2017) SRI on canonical 30-s UTC known-worn pairs `(t, t + 86400)`.
    ///
    /// - Contradictory duplicate observations at the same `ts` become unknown (excluded).
    /// - Identical duplicate observations are idempotent.
    /// - Unobserved/unscored timestamps are NEVER treated as wake.
    /// - Unclamped `[-100, 100]`; returns `nil` when `matchedPairs < minPairs` (default 240).
    public static func sri(
        epochs: [SriEpoch],
        minPairs: Int = SleepProvenanceConstants.sriMinPairs
    ) -> SriResult {
        var stateByTs: [Int: Bool] = [:]
        var conflicted = Set<Int>()
        for ep in epochs {
            if conflicted.contains(ep.ts) { continue }
            if let existing = stateByTs[ep.ts] {
                if existing != ep.asleep {
                    stateByTs.removeValue(forKey: ep.ts)
                    conflicted.insert(ep.ts)
                }
            } else {
                stateByTs[ep.ts] = ep.asleep
            }
        }
        var matched = 0
        var agreed = 0
        for (ts, st) in stateByTs {
            if let nextSt = stateByTs[ts + 86_400] {
                matched += 1
                if st == nextSt { agreed += 1 }
            }
        }
        guard matched >= minPairs else {
            return SriResult(sri: nil, matchedPairs: matched, agreedPairs: agreed)
        }
        let val = 200.0 * Double(agreed) / Double(matched) - 100.0
        return SriResult(sri: val, matchedPairs: matched, agreedPairs: agreed)
    }

    /// Circular mean midsleep across eligible main nights using per-instant DST offset at each midpoint.
    ///
    /// - Preserves `.5` s midpoint precision (`start + (end - start) / 2.0`).
    /// - Converts each midpoint using `offsetSecFor(Int(floor(midUtc)))`.
    /// - Requires `nights.count >= 2` and resultant length `R >= 1e-9`; `00:00` (`0`) is valid, never nil.
    package static func midsleep(
        nights: [NightSpan],
        offsetSecFor: (Int) -> Int
    ) -> MidsleepResult {
        let valid = nights.filter { $0.asleepEndTs > $0.asleepStartTs }.sorted { $0.day < $1.day }
        guard valid.count >= SleepProvenanceConstants.midsleepMinNights else {
            return MidsleepResult(meanSec: nil, meanMin: nil, sdMin: nil, nightsUsed: valid.count, resultantLength: nil)
        }
        var sumC = 0.0, sumS = 0.0
        for n in valid {
            let midUtc = Double(n.asleepStartTs) + Double(n.asleepEndTs - n.asleepStartTs) / 2.0
            let off = offsetSecFor(Int(floor(midUtc)))
            let u = SleepProvenanceMath.floorMod(midUtc + Double(off), 86_400.0)
            let theta = 2.0 * Double.pi * u / 86_400.0
            sumC += cos(theta)
            sumS += sin(theta)
        }
        let cnt = Double(valid.count)
        let c = sumC / cnt
        let s = sumS / cnt
        let r = hypot(c, s)
        guard r >= SleepProvenanceConstants.midsleepMinR else {
            return MidsleepResult(meanSec: nil, meanMin: nil, sdMin: nil, nightsUsed: valid.count, resultantLength: r)
        }
        let frac = SleepProvenanceMath.floorMod(atan2(s, c) / (2.0 * Double.pi), 1.0)
        let meanSec = SleepProvenanceMath.roundHalfAway(86_400.0 * frac) % 86_400
        let meanMin = SleepProvenanceMath.roundHalfAway(Double(meanSec) / 60.0) % 1440
        let clampedR = min(max(r, 1e-12), 1.0)
        let sdRad = sqrt(max(0.0, -2.0 * log(clampedR)))
        let sdMin = sdRad * 1440.0 / (2.0 * Double.pi)
        return MidsleepResult(meanSec: meanSec, meanMin: meanMin, sdMin: sdMin, nightsUsed: valid.count, resultantLength: r)
    }

    /// Local minute of day `0...1439` for a single night's midpoint.
    package static func nightMidsleepMinute(asleepStartTs: Int, asleepEndTs: Int, offsetSecFor: (Int) -> Int) -> Int? {
        guard asleepEndTs > asleepStartTs else { return nil }
        let midUtc = Double(asleepStartTs) + Double(asleepEndTs - asleepStartTs) / 2.0
        let off = offsetSecFor(Int(floor(midUtc)))
        let u = SleepProvenanceMath.floorMod(midUtc + Double(off), 86_400.0)
        return SleepProvenanceMath.roundHalfAway(u / 60.0) % 1440
    }
}

// MARK: - Read-Only A/B Comparison (S12)

/// Pure read-only A/B comparison across stager arms (V2, V3, challengers). Never mutates storage.
public struct SleepAbComparison: Equatable, Codable, Sendable {
    public struct Arm: Equatable, Codable, Sendable {
        public let method: String
        package let tstMin: Double
        public let deepMin: Double
        public let remMin: Double
        public let lightMin: Double
        let wakeMin: Double
        package let unscoredMin: Double
        let onsetTs: Int?
        let finalWakeTs: Int?

        public init(
            method: String,
            tstMin: Double,
            deepMin: Double,
            remMin: Double,
            lightMin: Double,
            wakeMin: Double,
            unscoredMin: Double = 0.0,
            onsetTs: Int? = nil,
            finalWakeTs: Int? = nil
        ) {
            self.method = method
            self.tstMin = tstMin
            self.deepMin = deepMin
            self.remMin = remMin
            self.lightMin = lightMin
            self.wakeMin = wakeMin
            self.unscoredMin = unscoredMin
            self.onsetTs = onsetTs
            self.finalWakeTs = finalWakeTs
        }
    }

    public struct Delta: Equatable, Codable, Sendable {
        public let method: String
        package let tstMin: Double
        public let deepMin: Double
        public let remMin: Double
        public let lightMin: Double
        let wakeMin: Double
        package let unscoredMin: Double
        let onsetMin: Double?
        let finalWakeMin: Double?
    }

    public let day: String
    public let state: String // "ok" | "raw_unavailable" | "edited" | "no_night"
    package let reference: Arm?
    public let arms: [Arm]
    public let deltas: [Delta]

    public init(day: String, state: String, reference: Arm?, arms: [Arm], deltas: [Delta]) {
        self.day = day
        self.state = state
        self.reference = reference
        self.arms = arms
        self.deltas = deltas
    }

    /// Build an `Arm` from stage segments (handling wake, light, deep, rem, asleep, unscored).
    public static func arm(method: String, stages: [StageSegment]) -> Arm {
        var wakeS = 0, lightS = 0, deepS = 0, remS = 0, asleepOnlyS = 0, unscoredS = 0
        var onset: Int? = nil
        var finalWake: Int? = nil
        for seg in stages where seg.end > seg.start {
            let dur = seg.end - seg.start
            let name = seg.stage.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            switch name {
            case "wake", "awake":
                wakeS += dur
            case "light":
                lightS += dur
                if onset == nil || seg.start < onset! { onset = seg.start }
                if finalWake == nil || seg.end > finalWake! { finalWake = seg.end }
            case "deep":
                deepS += dur
                if onset == nil || seg.start < onset! { onset = seg.start }
                if finalWake == nil || seg.end > finalWake! { finalWake = seg.end }
            case "rem":
                remS += dur
                if onset == nil || seg.start < onset! { onset = seg.start }
                if finalWake == nil || seg.end > finalWake! { finalWake = seg.end }
            case "asleep":
                asleepOnlyS += dur
                if onset == nil || seg.start < onset! { onset = seg.start }
                if finalWake == nil || seg.end > finalWake! { finalWake = seg.end }
            default:
                unscoredS += dur
            }
        }
        let tstS = lightS + deepS + remS + asleepOnlyS
        return Arm(
            method: method,
            tstMin: Double(tstS) / 60.0,
            deepMin: Double(deepS) / 60.0,
            remMin: Double(remS) / 60.0,
            lightMin: Double(lightS) / 60.0,
            wakeMin: Double(wakeS) / 60.0,
            unscoredMin: Double(unscoredS) / 60.0,
            onsetTs: onset,
            finalWakeTs: finalWake
        )
    }

    /// Signed minute deltas (`arm - reference`) for each arm.
    /// On identical windows, `wakeMin + lightMin + deepMin + remMin + unscoredMin` sums to `0`.
    package static func diff(reference: Arm, arms: [Arm]) -> [Delta] {
        arms.map { a in
            let onsetDelta: Double? = (a.onsetTs != nil && reference.onsetTs != nil)
                ? Double(a.onsetTs! - reference.onsetTs!) / 60.0 : nil
            let wakeDelta: Double? = (a.finalWakeTs != nil && reference.finalWakeTs != nil)
                ? Double(a.finalWakeTs! - reference.finalWakeTs!) / 60.0 : nil
            return Delta(
                method: a.method,
                tstMin: a.tstMin - reference.tstMin,
                deepMin: a.deepMin - reference.deepMin,
                remMin: a.remMin - reference.remMin,
                lightMin: a.lightMin - reference.lightMin,
                wakeMin: a.wakeMin - reference.wakeMin,
                unscoredMin: a.unscoredMin - reference.unscoredMin,
                onsetMin: onsetDelta,
                finalWakeMin: wakeDelta
            )
        }
    }
}

// MARK: - Per-Night Sleep Provenance & Zero-Migration Lane A Codec

/// Immutable per-night sleep provenance record persisted in Lane A (`metricSeries` `slp_*`)
/// and returned by `read.sleepProvenance` / `read.sleepProvenanceRange`.
public struct SleepNightProvenance: Equatable, Codable, Sendable {
    public let day: String
    public let state: SleepProvenanceState
    package let originCode: Int           // 1 detector, 2 edited-restaged, 3 edited-reclipped, 4 manual
    public let method: String?
    package let engine: Int?
    public let startTs: Int?
    public let endTs: Int?
    let fragments: Int
    public let coverage: SleepStreamCoverage?
    let flagsMask: Int
    package let excludedOffWrist: Int
    let excludedHrFlag: Int
    let excludedRrOvercount: Int
    package let excludedOnWrist: Int
    let excludedRrCount: Int?
    let excludedEpochUnion: Int?
    let epochsScored: Int
    package let epochsUnscored: Int
    package let epochsUnsure: Int
    package let confidenceBasis: Int      // 0 none, 1 forward-backward posterior
    let meanConfidenceQ: Int?
    public let clock: SleepClockSource
    let clockOffsetS: Int
    let bandVeto: SleepBandVeto
    public let detectorStartTs: Int?
    public let detectorEndTs: Int?
    let regularity: SleepRegularity?
    let challenger: SleepAbComparison.Arm?

    public init(
        day: String,
        state: SleepProvenanceState,
        originCode: Int = 1,
        method: String? = nil,
        engine: Int? = nil,
        startTs: Int? = nil,
        endTs: Int? = nil,
        fragments: Int = 0,
        coverage: SleepStreamCoverage? = nil,
        flagsMask: Int = 0,
        excludedOffWrist: Int = 0,
        excludedHrFlag: Int = 0,
        excludedRrOvercount: Int = 0,
        excludedOnWrist: Int = 0,
        excludedRrCount: Int? = nil,
        excludedEpochUnion: Int? = nil,
        epochsScored: Int = 0,
        epochsUnscored: Int = 0,
        epochsUnsure: Int = 0,
        confidenceBasis: Int = 0,
        meanConfidenceQ: Int? = nil,
        clock: SleepClockSource = .unknownLegacy,
        clockOffsetS: Int = 0,
        bandVeto: SleepBandVeto = .off,
        detectorStartTs: Int? = nil,
        detectorEndTs: Int? = nil,
        regularity: SleepRegularity? = nil,
        challenger: SleepAbComparison.Arm? = nil
    ) {
        self.day = day
        self.state = state
        self.originCode = originCode
        self.method = method
        self.engine = engine
        self.startTs = startTs
        self.endTs = endTs
        self.fragments = fragments
        self.coverage = coverage
        self.flagsMask = flagsMask
        self.excludedOffWrist = excludedOffWrist
        self.excludedHrFlag = excludedHrFlag
        self.excludedRrOvercount = excludedRrOvercount
        self.excludedOnWrist = excludedOnWrist
        self.excludedRrCount = excludedRrCount
        self.excludedEpochUnion = excludedEpochUnion
        self.epochsScored = epochsScored
        self.epochsUnscored = epochsUnscored
        self.epochsUnsure = epochsUnsure
        self.confidenceBasis = confidenceBasis
        self.meanConfidenceQ = meanConfidenceQ
        self.clock = clock
        self.clockOffsetS = clockOffsetS
        self.bandVeto = bandVeto
        self.detectorStartTs = detectorStartTs
        self.detectorEndTs = detectorEndTs
        self.regularity = regularity
        self.challenger = challenger
    }

    var excludedEpochs: Int {
        excludedEpochUnion ?? (excludedOffWrist + excludedHrFlag + excludedRrOvercount + excludedOnWrist + (excludedRrCount ?? 0))
    }

    package var isGravitySparse: Bool {
        (flagsMask & SleepProvenanceFlags.gravitySparse) != 0
    }

    package var unsurePercent: Int? {
        guard confidenceBasis > 0, epochsScored > 0 else { return nil }
        return SleepProvenanceMath.roundHalfAway(100.0 * Double(epochsUnsure) / Double(epochsScored))
    }

    var unsureFraction: Double? {
        guard confidenceBasis > 0, epochsScored > 0 else { return nil }
        return Double(epochsUnsure) / Double(epochsScored)
    }

    package func withState(_ newState: SleepProvenanceState) -> SleepNightProvenance {
        SleepNightProvenance(
            day: day, state: newState, originCode: originCode, method: method, engine: engine,
            startTs: startTs, endTs: endTs, fragments: fragments, coverage: coverage,
            flagsMask: flagsMask, excludedOffWrist: excludedOffWrist, excludedHrFlag: excludedHrFlag,
            excludedRrOvercount: excludedRrOvercount, excludedOnWrist: excludedOnWrist,
            excludedRrCount: excludedRrCount, excludedEpochUnion: excludedEpochUnion,
            epochsScored: epochsScored, epochsUnscored: epochsUnscored, epochsUnsure: epochsUnsure,
            confidenceBasis: confidenceBasis, meanConfidenceQ: meanConfidenceQ, clock: clock,
            clockOffsetS: clockOffsetS, bandVeto: bandVeto, detectorStartTs: detectorStartTs,
            detectorEndTs: detectorEndTs, regularity: regularity, challenger: challenger
        )
    }
}

/// Zero-migration Lane A (`metricSeries`) key definitions and deterministic codec.
package enum SleepProvenanceKeys {
    package static let all: [String] = [
        "slp_schema", "slp_state", "slp_method", "slp_engine",
        "slp_start_ts", "slp_end_ts", "slp_fragments", "slp_sig_hi", "slp_sig_lo",
        "slp_cov_exp_s", "slp_cov_hr_s", "slp_cov_grav_s", "slp_cov_rr_s", "slp_cov_skin_s", "slp_cov_band_s",
        "slp_flags",
        "slp_excl_offwrist", "slp_excl_hrflag", "slp_excl_rrover", "slp_excl_onwrist",
        "slp_excl_rrcount", "slp_excl_union",
        "slp_ep_unscored", "slp_ep_scored", "slp_ep_unsure",
        "slp_conf_mean_q", "slp_conf_basis",
        "slp_clock", "slp_clock_off_s", "slp_band_veto",
        "slp_det_start_ts", "slp_det_end_ts",
        "slp_sri_q", "slp_sri_days", "slp_sri_pairs", "slp_mid_min", "slp_mid_mean_min", "slp_mid_sd_min",
        "slp_ch_id", "slp_ch_tst", "slp_ch_deep", "slp_ch_rem", "slp_ch_light", "slp_ch_wake",
    ]

    static func methodCode(_ method: String?) -> Int {
        switch method {
        case "v1": return 1
        case "v2": return 2
        case "v3": return 3
        case "adaptive-zangle-v1": return 10
        case "nap2": return 20
        default: return 0
        }
    }

    package static func methodName(_ code: Int) -> String? {
        switch code {
        case 1: return "v1"
        case 2: return "v2"
        case 3: return "v3"
        case 10: return "adaptive-zangle-v1"
        case 20: return "nap2"
        default: return nil
        }
    }

    /// Encode a `SleepNightProvenance` record + binding signature into `metricSeries` points.
    package static func encode(_ p: SleepNightProvenance, signature: UInt64) -> [MetricPoint] {
        var pts: [MetricPoint] = []
        func add(_ k: String, _ v: Double) {
            if v.isFinite { pts.append(MetricPoint(day: p.day, key: k, value: v)) }
        }
        add("slp_schema", Double(SleepProvenanceConstants.schemaVersion))
        add("slp_state", Double(p.originCode))
        add("slp_method", Double(methodCode(p.method)))
        if let eng = p.engine { add("slp_engine", Double(eng)) }
        if let s = p.startTs { add("slp_start_ts", Double(s)) }
        if let e = p.endTs { add("slp_end_ts", Double(e)) }
        add("slp_fragments", Double(p.fragments))
        add("slp_sig_hi", Double(signature >> 32))
        add("slp_sig_lo", Double(signature & 0xffff_ffff))

        if let cov = p.coverage {
            add("slp_cov_exp_s", Double(cov.expectedSeconds))
            add("slp_cov_hr_s", Double(cov.hrSeconds))
            add("slp_cov_grav_s", Double(cov.gravitySeconds))
            add("slp_cov_rr_s", Double(cov.rrSeconds))
            add("slp_cov_skin_s", Double(cov.skinTempSeconds))
            add("slp_cov_band_s", Double(cov.bandSeconds))
        }

        add("slp_flags", Double(p.flagsMask))
        add("slp_excl_offwrist", Double(p.excludedOffWrist))
        add("slp_excl_hrflag", Double(p.excludedHrFlag))
        add("slp_excl_rrover", Double(p.excludedRrOvercount))
        add("slp_excl_onwrist", Double(p.excludedOnWrist))
        if let count = p.excludedRrCount { add("slp_excl_rrcount", Double(count)) }
        if let count = p.excludedEpochUnion { add("slp_excl_union", Double(count)) }
        add("slp_ep_unscored", Double(p.epochsUnscored))
        add("slp_ep_scored", Double(p.epochsScored))
        add("slp_ep_unsure", Double(p.epochsUnsure))
        if let mcq = p.meanConfidenceQ { add("slp_conf_mean_q", Double(mcq)) }
        add("slp_conf_basis", Double(p.confidenceBasis))
        add("slp_clock", Double(p.clock.rawValue))
        add("slp_clock_off_s", Double(p.clockOffsetS))
        add("slp_band_veto", Double(p.bandVeto.rawValue))

        if let ds = p.detectorStartTs { add("slp_det_start_ts", Double(ds)) }
        if let de = p.detectorEndTs { add("slp_det_end_ts", Double(de)) }

        if let reg = p.regularity {
            if let sri = reg.sri { add("slp_sri_q", Double(SleepProvenanceMath.roundHalfAway(sri * 10.0))) }
            add("slp_sri_days", Double(reg.dayPairs))
            add("slp_sri_pairs", Double(reg.matchedPairs))
            if let mm = reg.midsleepMin { add("slp_mid_min", Double(mm)) }
            if let mmm = reg.midsleepMeanMin { add("slp_mid_mean_min", Double(mmm)) }
            if let msd = reg.midsleepSdMin { add("slp_mid_sd_min", Double(SleepProvenanceMath.roundHalfAway(msd))) }
        }

        if let ch = p.challenger {
            add("slp_ch_id", Double(methodCode(ch.method)))
            add("slp_ch_tst", Double(SleepProvenanceMath.roundHalfAway(ch.tstMin)))
            add("slp_ch_deep", Double(SleepProvenanceMath.roundHalfAway(ch.deepMin)))
            add("slp_ch_rem", Double(SleepProvenanceMath.roundHalfAway(ch.remMin)))
            add("slp_ch_light", Double(SleepProvenanceMath.roundHalfAway(ch.lightMin)))
            add("slp_ch_wake", Double(SleepProvenanceMath.roundHalfAway(ch.wakeMin)))
        }
        return pts
    }

    /// Decode a `metricSeries` day map back into `(SleepNightProvenance, signature)`.
    package static func decode(day: String, valuesByKey: [String: Double]) -> (provenance: SleepNightProvenance, signature: UInt64)? {
        guard let schema = valuesByKey["slp_schema"], Int(schema) == SleepProvenanceConstants.schemaVersion else {
            return nil
        }
        func intVal(_ k: String) -> Int? { valuesByKey[k].map { SleepProvenanceMath.roundHalfAway($0) } }
        let originCode = intVal("slp_state") ?? 1
        let state: SleepProvenanceState = {
            switch originCode {
            case 2, 3: return .edited
            case 4: return .manual
            default: return .stored
            }
        }()
        let method = methodName(intVal("slp_method") ?? 0)
        let engine = intVal("slp_engine")
        let startTs = intVal("slp_start_ts")
        let endTs = intVal("slp_end_ts")
        let fragments = intVal("slp_fragments") ?? 0
        let sigHi = UInt64(max(0, intVal("slp_sig_hi") ?? 0))
        let sigLo = UInt64(max(0, intVal("slp_sig_lo") ?? 0))
        let sig = (sigHi << 32) | (sigLo & 0xffff_ffff)

        let cov: SleepStreamCoverage? = intVal("slp_cov_exp_s").map { expS in
            SleepStreamCoverage(
                expectedSeconds: expS,
                hrSeconds: intVal("slp_cov_hr_s") ?? 0,
                gravitySeconds: intVal("slp_cov_grav_s") ?? 0,
                rrSeconds: intVal("slp_cov_rr_s") ?? 0,
                skinTempSeconds: intVal("slp_cov_skin_s") ?? 0,
                bandSeconds: intVal("slp_cov_band_s") ?? 0
            )
        }

        let reg: SleepRegularity? = (valuesByKey["slp_sri_q"] != nil || valuesByKey["slp_sri_days"] != nil
            || valuesByKey["slp_mid_min"] != nil || valuesByKey["slp_mid_mean_min"] != nil)
            ? SleepRegularity(
                sri: valuesByKey["slp_sri_q"].map { $0 / 10.0 },
                matchedPairs: intVal("slp_sri_pairs") ?? 0,
                dayPairs: intVal("slp_sri_days") ?? 0,
                midsleepMin: intVal("slp_mid_min"),
                midsleepMeanMin: intVal("slp_mid_mean_min"),
                midsleepSdMin: valuesByKey["slp_mid_sd_min"],
                nightsUsed: 0
            ) : nil

        let ch: SleepAbComparison.Arm? = intVal("slp_ch_id").flatMap { cid in
            guard let name = methodName(cid) else { return nil }
            return SleepAbComparison.Arm(
                method: name,
                tstMin: Double(intVal("slp_ch_tst") ?? 0),
                deepMin: Double(intVal("slp_ch_deep") ?? 0),
                remMin: Double(intVal("slp_ch_rem") ?? 0),
                lightMin: Double(intVal("slp_ch_light") ?? 0),
                wakeMin: Double(intVal("slp_ch_wake") ?? 0)
            )
        }

        let prov = SleepNightProvenance(
            day: day,
            state: state,
            originCode: originCode,
            method: method,
            engine: engine,
            startTs: startTs,
            endTs: endTs,
            fragments: fragments,
            coverage: cov,
            flagsMask: intVal("slp_flags") ?? 0,
            excludedOffWrist: intVal("slp_excl_offwrist") ?? 0,
            excludedHrFlag: intVal("slp_excl_hrflag") ?? 0,
            excludedRrOvercount: intVal("slp_excl_rrover") ?? 0,
            excludedOnWrist: intVal("slp_excl_onwrist") ?? 0,
            excludedRrCount: intVal("slp_excl_rrcount"),
            excludedEpochUnion: intVal("slp_excl_union"),
            epochsScored: intVal("slp_ep_scored") ?? 0,
            epochsUnscored: intVal("slp_ep_unscored") ?? 0,
            epochsUnsure: intVal("slp_ep_unsure") ?? 0,
            confidenceBasis: intVal("slp_conf_basis") ?? 0,
            meanConfidenceQ: intVal("slp_conf_mean_q"),
            clock: SleepClockSource(rawValue: intVal("slp_clock") ?? 0) ?? .unknownLegacy,
            clockOffsetS: intVal("slp_clock_off_s") ?? 0,
            bandVeto: SleepBandVeto(rawValue: intVal("slp_band_veto") ?? 0) ?? .off,
            detectorStartTs: intVal("slp_det_start_ts"),
            detectorEndTs: intVal("slp_det_end_ts"),
            regularity: reg,
            challenger: ch
        )
        return (prov, sig)
    }

    package static func decode(day: String, points: [MetricPoint]) -> (provenance: SleepNightProvenance, signature: UInt64)? {
        var map: [String: Double] = [:]
        for p in points where p.day == day { map[p.key] = p.value }
        return decode(day: day, valuesByKey: map)
    }
}

// MARK: - SleepProvenanceBuilder

/// Builds Lane A `metricSeries` points and Lane B RLE epoch sidecars from pure inputs.
public enum SleepProvenanceBuilder {
    package struct SessionInput: Sendable {
        package let detectedStartTs: Int
        package let effectiveStartTs: Int
        package let endTs: Int
        package let stagesJSON: String
        package let epochs: SleepEpochConfidence
        package init(detectedStartTs: Int, effectiveStartTs: Int, endTs: Int, stagesJSON: String, epochs: SleepEpochConfidence) {
            self.detectedStartTs = detectedStartTs
            self.effectiveStartTs = effectiveStartTs
            self.endTs = endTs
            self.stagesJSON = stagesJSON
            self.epochs = epochs
        }
    }

    package struct Context: Sendable {
        package let day: String
        package let originCode: Int
        package let method: String?
        package let engine: Int
        package let sessions: [SessionInput]
        package let coverage: SleepStreamCoverage?
        package let hrOnly: Bool
        let legacyDetectionSparse: Bool
        let rrOvercountNight: Bool
        let auxExpired: Bool
        let holedTimeline: Bool
        let napAccepted: Bool
        package let clock: SleepClockSource
        let clockOffsetS: Int
        let clockBad: Bool
        let bandVeto: SleepBandVeto
        package let confidenceBasis: Int
        package let detectorStartTs: Int?
        package let detectorEndTs: Int?
        let regularity: SleepRegularity?
        let challenger: SleepAbComparison.Arm?

        package init(
            day: String,
            originCode: Int = 1,
            method: String? = SleepProvenanceConstants.activeMethod,
            engine: Int = SleepProvenanceConstants.activeEngine,
            sessions: [SessionInput],
            coverage: SleepStreamCoverage?,
            hrOnly: Bool = false,
            legacyDetectionSparse: Bool = false,
            rrOvercountNight: Bool = false,
            auxExpired: Bool = false,
            holedTimeline: Bool = false,
            napAccepted: Bool = false,
            clock: SleepClockSource = .strapClockRaw,
            clockOffsetS: Int = 0,
            clockBad: Bool = false,
            bandVeto: SleepBandVeto = .off,
            confidenceBasis: Int = 1,
            detectorStartTs: Int? = nil,
            detectorEndTs: Int? = nil,
            regularity: SleepRegularity? = nil,
            challenger: SleepAbComparison.Arm? = nil
        ) {
            self.day = day
            self.originCode = originCode
            self.method = method
            self.engine = engine
            self.sessions = sessions
            self.coverage = coverage
            self.hrOnly = hrOnly
            self.legacyDetectionSparse = legacyDetectionSparse
            self.rrOvercountNight = rrOvercountNight
            self.auxExpired = auxExpired
            self.holedTimeline = holedTimeline
            self.napAccepted = napAccepted
            self.clock = clock
            self.clockOffsetS = clockOffsetS
            self.clockBad = clockBad
            self.bandVeto = bandVeto
            self.confidenceBasis = confidenceBasis
            self.detectorStartTs = detectorStartTs
            self.detectorEndTs = detectorEndTs
            self.regularity = regularity
            self.challenger = challenger
        }
    }

    public struct Built: Sendable {
        public let provenance: SleepNightProvenance
        public let signature: UInt64
        public let points: [MetricPoint]
        public let sidecars: [(startTs: Int, json: String)]
    }

    /// Deterministic signature of a group of sessions (ascending `detectedStartTs`).
    package static func groupSignature(_ stagesJSONs: [String]) -> UInt64 {
        SleepProvenanceMath.fnv1a64(stagesJSONs.joined(separator: "\n"))
    }

    package static func build(_ ctx: Context) -> Built {
        let ordered = ctx.sessions.sorted { $0.detectedStartTs < $1.detectedStartTs }
        let startTs = ordered.map(\.effectiveStartTs).min()
        let endTs = ordered.map(\.endTs).max()
        let sig = groupSignature(ordered.map(\.stagesJSON))

        var exOff = 0, exOn = 0, exHr = 0, exRr = 0
        var exRrCount = 0, exUnion = 0
        var epScored = 0, epUnscored = 0, epUnsure = 0
        var confSum = 0.0, confCount = 0
        var sidecars: [(startTs: Int, json: String)] = []
        let mCode = SleepProvenanceKeys.methodCode(ctx.method)

        for s in ordered {
            exOff += s.epochs.excludedOffWrist
            exOn += s.epochs.excludedOnWrist
            exHr += s.epochs.excludedHrFlag
            exRrCount += s.epochs.excludedRrCount
            exUnion += s.epochs.excludedUnion
            exRr += s.epochs.excludedRrOvercount
            epScored += s.epochs.scored
            epUnscored += s.epochs.unscored
            epUnsure += s.epochs.unsure
            for idx in s.epochs.kinds.indices where s.epochs.kinds[idx] == .scored || s.epochs.kinds[idx] == .unsure {
                if let c = s.epochs.confidence[idx], c.isFinite {
                    confSum += c
                    confCount += 1
                }
            }
            let scJson = SleepEpochSidecar.encode(
                start: s.effectiveStartTs,
                end: s.endTs,
                method: mCode,
                engine: ctx.engine,
                stagesJSON: s.stagesJSON,
                epochs: s.epochs
            )
            sidecars.append((startTs: s.detectedStartTs, json: scJson))
        }

        let meanConfQ: Int? = (ctx.confidenceBasis > 0 && confCount > 0)
            ? SleepProvenanceMath.roundHalfAway((confSum / Double(confCount)) * 1000.0)
            : nil

        var flags = 0
        if ctx.coverage?.isGravitySparse == true { flags |= SleepProvenanceFlags.gravitySparse }
        if ctx.hrOnly { flags |= SleepProvenanceFlags.hrOnly }
        if ctx.clockBad || ctx.clock == .badClock || ctx.clock == .mixed || ctx.clock == .unverified {
            flags |= SleepProvenanceFlags.clockBad
        }
        if epUnscored > 0 { flags |= SleepProvenanceFlags.hasUnscored }
        if ctx.rrOvercountNight { flags |= SleepProvenanceFlags.rrOvercount }
        if ctx.auxExpired { flags |= SleepProvenanceFlags.auxExpired }
        if ctx.holedTimeline { flags |= SleepProvenanceFlags.holedTimeline }
        if ctx.napAccepted { flags |= SleepProvenanceFlags.napAccepted }
        if ctx.legacyDetectionSparse { flags |= SleepProvenanceFlags.legacyDetectionSparse }

        let state: SleepProvenanceState = {
            switch ctx.originCode {
            case 2, 3: return .edited
            case 4: return .manual
            default: return .stored
            }
        }()

        let prov = SleepNightProvenance(
            day: ctx.day,
            state: state,
            originCode: ctx.originCode,
            method: ctx.method,
            engine: ctx.engine,
            startTs: startTs,
            endTs: endTs,
            fragments: ordered.count,
            coverage: ctx.coverage,
            flagsMask: flags,
            excludedOffWrist: exOff,
            excludedHrFlag: exHr,
            excludedRrOvercount: exRr,
            excludedOnWrist: exOn,
            excludedRrCount: exRrCount,
            excludedEpochUnion: exUnion,
            epochsScored: epScored,
            epochsUnscored: epUnscored,
            epochsUnsure: epUnsure,
            confidenceBasis: ctx.confidenceBasis,
            meanConfidenceQ: meanConfQ,
            clock: ctx.clock,
            clockOffsetS: ctx.clockOffsetS,
            bandVeto: ctx.bandVeto,
            detectorStartTs: ctx.detectorStartTs,
            detectorEndTs: ctx.detectorEndTs,
            regularity: ctx.regularity,
            challenger: ctx.challenger
        )
        let points = SleepProvenanceKeys.encode(prov, signature: sig)
        return Built(provenance: prov, signature: sig, points: points, sidecars: sidecars)
    }
}
