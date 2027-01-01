// `twin/WorkoutProvenanceVerifier.kt`: the `G1..G4` multi-factor sensor-provenance gates. `source == "manual"` is never
// trusted or rejected on its own: a live strap workout carries strain, HR stats and optical coverage, a hand-typed one
// does not.

enum ProvenanceRejection: String, Sendable, Hashable, CaseIterable {
    case durationTooShort = "DURATION_TOO_SHORT", unverifiedManualEntry = "UNVERIFIED_MANUAL_ENTRY",
         flatlineSyntheticHr = "FLATLINE_SYNTHETIC_HR", velocityImplausible = "VELOCITY_IMPLAUSIBLE",
         suppressedLowCharge = "SUPPRESSED_LOW_CHARGE"
}

enum WorkoutProvenanceResult: Sendable, Hashable {
    case verified(modality: TwinModality, tierLabel: String)
    case rejected(ProvenanceRejection)
}

/// Pure-value workout projected from a workout row, a stored sailing session and optional HR coverage.
package struct ArchiveWorkoutInput: Sendable, Hashable {
    package var sport: String
    package var source: String
    package var startEpochSec: Int64
    package var endEpochSec: Int64
    package var durationSec: Double
    package var avgHr: Int?
    package var maxHr: Int?
    package var strain: Double?
    package var distanceMeters: Double?
    package var hasZonesJson: Bool
    package var hasRoutePolyline: Bool
    package var hrSampleCoverage: Double?
    package var hrStdDevBpm: Double?
    package var hasSailingTelemetryReport: Bool

    package init(sport: String, source: String, startEpochSec: Int64, endEpochSec: Int64, durationSec: Double, avgHr: Int? = nil,
                maxHr: Int? = nil, strain: Double? = nil, distanceMeters: Double? = nil, hasZonesJson: Bool = false,
                hasRoutePolyline: Bool = false, hrSampleCoverage: Double? = nil, hrStdDevBpm: Double? = nil,
                hasSailingTelemetryReport: Bool = false) {
        self.sport = sport
        self.source = source
        self.startEpochSec = startEpochSec
        self.endEpochSec = endEpochSec
        self.durationSec = durationSec
        self.avgHr = avgHr
        self.maxHr = maxHr
        self.strain = strain
        self.distanceMeters = distanceMeters
        self.hasZonesJson = hasZonesJson
        self.hasRoutePolyline = hasRoutePolyline
        self.hrSampleCoverage = hrSampleCoverage
        self.hrStdDevBpm = hrStdDevBpm
        self.hasSailingTelemetryReport = hasSailingTelemetryReport
    }
}

enum WorkoutProvenanceVerifier {
    static let minOpticalHrCoverage = 0.65
    static let redChargeThresholdPct = SchmittHysteresisResolver.lowChargeEnterPct
    static let redDayMaxStrengthStrain = 8.0
    static let brickMaxTransitionGapSec: Int64 = 1_800

    private static let runningSports: Set<String> = ["running", "treadmill run", "trail running"]
    private static let cyclingSports: Set<String> = ["cycling", "indoor cycle", "spinning", "mountain biking", "biking"]
    private static let swimSports: Set<String> = ["open-water swim", "pool swim", "swimming"]
    private static let strengthSports: Set<String> = [
        "strength", "strength training", "traditional strength training", "functional strength training", "strength_training",
        "weight training", "weight_training", "weightlifting", "powerlifting", "bodybuilding", "calisthenics", "crossfit",
    ]
    private static let externalTrustedGpsSources: Set<String> = ["workout-files", "apple-health", "health-connect", "my-whoop"]
    private static let redDaySuppressedModalities: Set<TwinModality> = [.running, .cycling, .triathlon, .sailing, .otherAerobic]

    static func classifyModality(_ sportRaw: String) -> TwinModality? {
        let norm = sportRaw.kotlinTrim().lowercasedUS
        if norm == "sailing" { return .sailing }
        if norm == "triathlon" || norm == "multisport" { return .triathlon }
        if runningSports.contains(norm) { return .running }
        if cyclingSports.contains(norm) { return .cycling }
        if strengthSports.contains(norm) { return .strength }
        if norm == "meditation" || norm == "breathwork" { return .breathwork }
        if swimSports.contains(norm) || norm == "rowing" || norm == "hiking" { return .otherAerobic }
        return nil
    }

    static func minDurationSecFor(_ modality: TwinModality) -> Double {
        switch modality {
        case .sailing: 40.0 * 60.0
        case .cycling, .triathlon: 30.0 * 60.0
        case .running: 20.0 * 60.0
        case .strength: 15.0 * 60.0
        case .breathwork: 5.0 * 60.0
        case .otherAerobic: 20.0 * 60.0
        }
    }

    static func verify(_ workout: ArchiveWorkoutInput, morningChargePct: Double?) -> WorkoutProvenanceResult {
        guard let modality = classifyModality(workout.sport) else { return .rejected(.unverifiedManualEntry) }

        if !workout.durationSec.isFinite || workout.durationSec < minDurationSecFor(modality) {
            return .rejected(.durationTooShort)
        }

        // Fail closed on non-finite strain or distance
        let validStrain = workout.strain.flatMap { $0.isFinite && $0 >= 0.0 ? $0 : nil }
        if workout.strain != nil && validStrain == nil { return .rejected(.unverifiedManualEntry) }
        let finiteDistance = workout.distanceMeters.flatMap { $0.isFinite && $0 > 0.0 ? $0 : nil }
        if let d = workout.distanceMeters, !d.isFinite { return .rejected(.velocityImplausible) }

        // G4: never reward high-strain workouts on Red recovery days
        if let charge = morningChargePct, charge.isFinite, charge < redChargeThresholdPct {
            let highStrainStrength = modality == .strength && (validStrain.map { $0 >= redDayMaxStrengthStrain } ?? false)
            if redDaySuppressedModalities.contains(modality) || highStrainStrength { return .rejected(.suppressedLowCharge) }
        }

        // G2: GPS / velocity envelope whenever a route and distance are attached
        if workout.hasRoutePolyline, let finiteDistance {
            let speedMps = finiteDistance / workout.durationSec
            let plausible = switch modality {
            case .running: (1.5...7.2).contains(speedMps)
            case .cycling, .triathlon: (2.8...17.5).contains(speedMps)
            case .sailing: (0.6...16.0).contains(speedMps)
            default: speedMps <= 20.0
            }
            if !plausible { return .rejected(.velocityImplausible) }
        }

        // G3: structured strength import
        if modality == .strength && workout.source.equalsIgnoreCase("lifting") && workout.durationSec <= 10_800.0 {
            return .verified(modality: .strength, tierLabel: "TIER_B_HEVY_LIFTING")
        }

        // G1: cardiac continuity and anti-flatline
        let hasHrStats = workout.avgHr != nil && workout.maxHr != nil
        if workout.durationSec >= 1_200.0 {
            let flatlineStdDev = workout.hrStdDevBpm.map { !$0.isFinite || $0 < 1.5 } ?? false
            let flatlineRange = hasHrStats && (Int32(truncatingIfNeeded: workout.maxHr!) &- Int32(truncatingIfNeeded: workout.avgHr!) < 4)
            if flatlineRange || flatlineStdDev { return .rejected(.flatlineSyntheticHr) }
        }

        // An inspected coverage below 0.65 means optical continuity failed
        let coverageSufficientIfMeasured = workout.hrSampleCoverage.map { $0.isFinite && $0 >= minOpticalHrCoverage } ?? true
        let hasOpticalTelemetry = coverageSufficientIfMeasured && (
            (validStrain != nil && hasHrStats)
                || workout.hasZonesJson
                || ((workout.hrSampleCoverage.map { $0 >= minOpticalHrCoverage } ?? false) && hasHrStats)
                || (modality == .sailing && workout.hasSailingTelemetryReport && hasHrStats))

        let hasVerifiedExternalGps = externalTrustedGpsSources.contains(workout.source.lowercasedUS)
            && workout.hasRoutePolyline && (finiteDistance ?? 0.0) >= 1_500.0

        if hasOpticalTelemetry { return .verified(modality: modality, tierLabel: "TIER_A_OPTICAL_HR") }
        if hasVerifiedExternalGps { return .verified(modality: modality, tierLabel: "TIER_B_EXTERNAL_GPS") }
        return .rejected(.unverifiedManualEntry)
    }

    /// Verified modalities for one day, adding `TRIATHLON` for a cycling + running brick with a `<= 30 min` transition.
    static func resolveDayModalities(_ workouts: [ArchiveWorkoutInput], morningChargePct: Double?) -> Set<TwinModality> {
        var verifiedRows: [(TwinModality, ArchiveWorkoutInput)] = []
        for w in workouts {
            if case .verified(let modality, _) = verify(w, morningChargePct: morningChargePct) { verifiedRows.append((modality, w)) }
        }
        var result = Set(verifiedRows.map(\.0))
        let bikes = verifiedRows.filter { $0.0 == .cycling }.map(\.1)
        let runs = verifiedRows.filter { $0.0 == .running }.map(\.1)
        let hasBrick = bikes.contains { b in
            runs.contains { r in
                min(kotlinAbs(r.startEpochSec &- b.endEpochSec), kotlinAbs(b.startEpochSec &- r.endEpochSec)) <= brickMaxTransitionGapSec
            }
        }
        if hasBrick { result.insert(.triathlon) }
        return result
    }
}

/// Kotlin `abs(Long)`: `Long.MIN_VALUE` stays negative instead of trapping.
@inline(__always) func kotlinAbs(_ v: Int64) -> Int64 { v < 0 ? 0 &- v : v }
