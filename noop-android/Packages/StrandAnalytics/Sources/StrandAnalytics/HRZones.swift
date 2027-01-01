import Foundation
import WhoopProtocol

// HRZones.swift: the five heart-rate zones. Their limits are made here and nowhere else.
//
// A zone is a share of the room between the resting and the maximum heart rate (the heart-rate reserve), the same
// shares the strain score uses: zone 1 starts at 50 % of the room, then 60, 70, 80 and 90. With a resting rate of 60
// and a maximum of 190, zone 3 starts at 151. A rate has one zone on a day, whether it shows live, in a session, in
// the day's minutes, in a cue or in a detected workout: they all ask `number` or a set `zones` made.
//
// Both ends are the wearer's: `RestingHeartRate` and `MaxHeartRate`. Without either there are no zones.
//
// Healthspan's published method starts zone 1 at 40 %. That is the second scheme (`StrainScorer.ZoneScheme.hrr40`),
// asked for by name and only there.

/// One heart-rate zone.
public struct HRZone: Equatable, Sendable, Encodable {
    /// 1 to 5.
    public let number: Int
    /// Where it starts (bpm), inclusive, and where the next one does. Zone 5 ends at the maximum and holds
    /// everything above it too.
    public let lower: Double, upper: Double
    /// The same limits as shares of the room between resting and maximum heart rate.
    let lowerPct: Double, upperPct: Double
    /// The first and the last whole beat of the zone, for a page that shows its range.
    public let firstBpm: Int, lastBpm: Int
}

/// The five zones of one day, with the two rates they were made from.
public struct HRZoneSet: Equatable, Sendable, Encodable {
    /// Zone 1 to zone 5.
    public let zones: [HRZone]
    public let restingHR: Double
    public let maxHR: Double

    /// The zone (1 to 5) of a heart rate, 0 below zone 1.
    public func zoneNumber(forBPM bpm: Double) -> Int {
        (zones.last { HRZones.reaches(bpm, $0.lower) })?.number ?? 0
    }
}

extension WorkoutRecordingTimeline {
    /// A recording that counts its time in these zones. Without them (`CoreRead.heartRateZones` found no resting or no
    /// maximum heart rate) it counts none, and its page has no zones to show.
    public init(splitLengthM: Double? = nil, zones: HRZoneSet?) {
        self.init(splitLengthM: splitLengthM, zoneUpperBPM: zones?.zones.map(\.upper) ?? [],
                  zoneLowerBPM: zones?.zones.map(\.lower))
    }
}

/// Time spent in each zone (seconds), including below-Zone-1 time as `belowZone1`.
package struct TimeInZone: Equatable, Sendable {
    /// Seconds in each of the five zones, indexed z1...z5 (zone[0] == Zone 1).
    package let seconds: [Double]
    /// Seconds spent below zone 1.
    let belowZone1: Double

    package init(seconds: [Double], belowZone1: Double) {
        self.seconds = seconds
        self.belowZone1 = belowZone1
    }

    /// Total counted seconds (Zone 1...5 plus below-Zone-1).
    package var total: Double { seconds.reduce(0, +) + belowZone1 }

    /// Seconds in a specific zone (1...5); 0 for out-of-range zone numbers.
    package func seconds(inZone zone: Int) -> Double {
        guard zone >= 1 && zone <= 5 else { return 0 }
        return seconds[zone - 1]
    }
}

package enum HRZonePolicy { case percentMax, reserve, custom([Int]) }
package struct ValidatedHRProfile {
    package let restingHR: Double
    package let maxHR: Double
    package init(restingHR: Double, maxHR: Double) {
        precondition(restingHR.isFinite && maxHR.isFinite && restingHR >= 0 && maxHR > restingHR,
                     "ValidatedHRProfile requires finite bounds with maxHR > restingHR")
        self.restingHR = restingHR
        self.maxHR = maxHR
    }
    package init?(validatingRestingHR restingHR: Double?, maxHR: Double?, requirePositiveResting: Bool = true) {
        guard let restingHR, let maxHR,
              restingHR.isFinite, maxHR.isFinite,
              requirePositiveResting ? restingHR > 0 : restingHR >= 0,
              maxHR > restingHR else {
            return nil
        }
        self.init(restingHR: restingHR, maxHR: maxHR)
    }
}

extension HRZonePolicy: Equatable, Sendable {}
extension ValidatedHRProfile: Equatable, Sendable {}

package enum HRZones {
    typealias Policy = HRZonePolicy
    typealias Profile = ValidatedHRProfile

    /// Validate custom 5-zone lower edges (`0 < z1 < z2 < z3 < z4 < z5 <= round(maxHR)`), returning nil when unordered or out of range.
    static func validatedCustomPolicy(edges: [Int], maxHR: Double) -> HRZonePolicy? {
        guard edges.count == 5, maxHR.isFinite, maxHR > 0 else { return nil }
        let top = Int(maxHR.rounded())
        guard let first = edges.first, first > 0, let last = edges.last, last <= top else { return nil }
        guard zip(edges, edges.dropFirst()).allSatisfy({ $0 < $1 }) else { return nil }
        return .custom(edges)
    }

    package static func scheme(_ policy: HRZonePolicy, profile: ValidatedHRProfile) -> HRZoneSet {
        switch policy {
        case .reserve:
            precondition(profile.restingHR > 0 && profile.maxHR > profile.restingHR,
                         "Reserve HR zones require restingHR > 0 and maxHR > restingHR")
            let shares = StrainScorer.ZoneScheme.hrr50.thresholds + [1]
            let limits = shares.map { limit($0, restingHR: profile.restingHR, reserve: profile.maxHR - profile.restingHR) }
            return buildZoneSet(limits: limits, shares: shares, restingHR: profile.restingHR, maxHR: profile.maxHR)
        case .percentMax:
            precondition(profile.maxHR > 0, "Percent-max HR zones require maxHR > 0")
            let shares = StrainScorer.ZoneScheme.hrr50.thresholds + [1]
            let limits = shares.map { $0 * profile.maxHR }
            return buildZoneSet(limits: limits, shares: shares, restingHR: profile.restingHR, maxHR: profile.maxHR)
        case .custom(let edges):
            precondition(Self.validatedCustomPolicy(edges: edges, maxHR: profile.maxHR) != nil,
                         "Custom HR zones require 5 strictly increasing positive edges within maxHR")
            let lowerLimits = edges.map(Double.init)
            let upperBound = max(profile.maxHR, lowerLimits.last ?? profile.maxHR)
            let limits = lowerLimits + [upperBound]
            let denom = max(1.0, upperBound)
            let shares = limits.map { min(1.0, max(0.0, $0 / denom)) }
            return buildZoneSet(limits: limits, shares: shares, restingHR: profile.restingHR, maxHR: profile.maxHR)
        }
    }

    private static func buildZoneSet(limits: [Double], shares: [Double], restingHR: Double, maxHR: Double) -> HRZoneSet {
        func beat(_ limit: Double) -> Int { Int((limit - edgeEpsilon).rounded(.up)) }
        let zones = (0..<5).map { i in
            HRZone(number: i + 1, lower: limits[i], upper: limits[i + 1], lowerPct: shares[i], upperPct: shares[i + 1],
                   firstBpm: beat(limits[i]), lastBpm: i == 4 ? Int(maxHR.rounded()) : beat(limits[i + 1]) - 1)
        }
        return HRZoneSet(zones: zones, restingHR: restingHR, maxHR: maxHR)
    }

    /// Checked compatibility adapter for surviving external callers and `.hrr40` Healthspan queries.
    static func zones(restingHR: Double?, maxHR: Double?,
                             scheme: StrainScorer.ZoneScheme = .hrr50) -> HRZoneSet? {
        guard let profile = ValidatedHRProfile(validatingRestingHR: restingHR, maxHR: maxHR) else {
            return nil
        }
        switch scheme {
        case .hrr50:
            return Self.scheme(.reserve, profile: profile)
        case .hrr40:
            let shares = scheme.thresholds + [1]
            let limits = shares.map { limit($0, restingHR: profile.restingHR, reserve: profile.maxHR - profile.restingHR) }
            return buildZoneSet(limits: limits, shares: shares, restingHR: profile.restingHR, maxHR: profile.maxHR)
        }
    }

    /// The zone (1 to 5) of one heart rate, 0 below zone 1: bound to the same validated reserve limits as `scheme(.reserve, profile:)`,
    /// for a scorer that asks once a second. `reserve` is the maximum less the resting rate and must be above 0.
    static func number(forBPM bpm: Double, restingHR: Double, reserve: Double,
                              scheme: StrainScorer.ZoneScheme = .hrr50) -> Int {
        guard bpm.isFinite, restingHR.isFinite, reserve.isFinite, restingHR >= 0, reserve > 0 else { return 0 }
        let shares = scheme.thresholds
        for i in stride(from: shares.count - 1, through: 0, by: -1)
        where reaches(bpm, limit(shares[i], restingHR: restingHR, reserve: reserve)) { return i + 1 }
        return 0
    }

    /// THE limit of a zone, in beats.
    private static func limit(_ share: Double, restingHR: Double, reserve: Double) -> Double {
        restingHR + share * reserve
    }

    /// Whether a heart rate has reached a limit. A limit is not exact in binary (0.55 × 200 is a hair above 110), so a
    /// rate standing on it counts as reaching it. The tolerance is far below one beat and far above that error.
    static func reaches(_ bpm: Double, _ limit: Double) -> Bool { bpm >= limit - edgeEpsilon }
    static let edgeEpsilon = 1e-9

    /// Compute time-in-zone (seconds) from a time-ordered HR stream.
    ///
    /// Each sample is credited with the duration until the next sample (the
    /// "hold until next reading" convention). The final sample is credited with
    /// the median inter-sample interval (so a constant-rate stream is fully
    /// accounted for). Samples are sorted defensively by ts.
    ///
    /// - Parameters:
    ///   - hr: time-ordered (or unordered) `[HRSample]`.
    ///   - zoneSet: the zone definitions to bucket against.
    package static func timeInZone(_ hr: [HRSample], zoneSet: HRZoneSet) -> TimeInZone {
        let sorted = hr.sorted { $0.ts < $1.ts }
        var zoneSeconds = [Double](repeating: 0, count: 5)
        var below: Double = 0

        guard !sorted.isEmpty else {
            return TimeInZone(seconds: zoneSeconds, belowZone1: 0)
        }

        // Tail sample gets the median inter-sample gap so the series is fully counted.
        let tailDuration = medianInterval(sorted)

        for i in 0..<sorted.count {
            let dur: Double
            if i < sorted.count - 1 {
                let gap = Double(sorted[i + 1].ts - sorted[i].ts)
                // Guard against zero/negative or pathological gaps; cap at the median
                // so a single huge wall-clock gap doesn't blow up one bucket.
                dur = (gap > 0) ? min(gap, tailDuration) : tailDuration
            } else {
                dur = tailDuration
            }
            let z = zoneSet.zoneNumber(forBPM: Double(sorted[i].bpm))
            if z >= 1 {
                zoneSeconds[z - 1] += dur
            } else {
                below += dur
            }
        }
        return TimeInZone(seconds: zoneSeconds, belowZone1: below)
    }

    /// Median spacing between consecutive timestamps, restricted to plausible
    /// (0, 300 s] gaps. Falls back to 1.0 s when no plausible gap exists.
    static func medianInterval(_ sorted: [HRSample]) -> Double {
        guard sorted.count >= 2 else { return 1.0 }
        var gaps: [Double] = []
        for i in 1..<sorted.count {
            let g = Double(sorted[i].ts - sorted[i - 1].ts)
            if g > 0 && g < 300 { gaps.append(g) }
        }
        guard !gaps.isEmpty else { return 1.0 }
        gaps.sort()
        return max(gaps[gaps.count / 2], 1.0)
    }
}
