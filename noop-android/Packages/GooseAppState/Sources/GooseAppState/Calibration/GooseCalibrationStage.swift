import GooseBiohack

/// Where the personal baseline stands, from the count of valid nights and the nights since the last one. The
/// thresholds are `Baselines`' own (StrandAnalytics `Baselines.swift`, Android `analytics/Baselines.kt`); this package
/// cannot import either, so `GooseCalibrationStageTests` reads both files and fails when a number drifts.
/// `today/GooseCalibrationStage.kt` is the Kotlin twin: same stages, same thresholds, same words.
public enum GooseCalibrationStage: String, Codable, Sendable, Hashable, CaseIterable {
    case day0Empty = "DAY0_EMPTY", seeding = "SEEDING", provisional = "PROVISIONAL", refining = "REFINING",
         calibrated = "CALIBRATED", stale = "STALE"

    /// `Baselines.minNightsSeed`: valid nights before a baseline is usable and Recovery may be shown.
    public static let seedNights = 4
    /// `Baselines.earlyAdaptNights`: valid nights before the baseline leaves its fast early adaptation.
    public static let refineNights = 8
    /// `Baselines.minNightsTrust`: valid nights before the baseline is fully trusted.
    public static let trustNights = 14
    /// `Baselines.vitalCarryDays`: days a nightly vital may be carried forward and still read as the latest.
    public static let vitalCarryDays = 7
    /// `Baselines.staleDays`: nights without a valid one after which a usable baseline is stale.
    public static let staleNights = 14

    /// `Baselines.computeStatus` with its provisional band split at `refineNights` and zero nights named.
    public static func resolve(validNights: Int, nightsSinceUpdate: Int = 0) -> GooseCalibrationStage {
        let nights = max(0, validNights)
        if nightsSinceUpdate > staleNights && nights >= seedNights { return .stale }
        if nights == 0 { return .day0Empty }
        if nights < seedNights { return .seeding }
        if nights < refineNights { return .provisional }
        if nights < trustNights { return .refining }
        return .calibrated
    }

    /// True only with a usable baseline (`BaselineState.usable`): never while empty, seeding or stale.
    public var canShowRecoveryPct: Bool { self == .provisional || self == .refining || self == .calibrated }
}

/// A stage with the two counts it was resolved from, and the words for it.
public struct GooseCalibrationStatus: Codable, Sendable, Hashable {
    public let stage: GooseCalibrationStage
    public let validNights: Int
    public let nightsSinceUpdate: Int

    public init(validNights: Int, nightsSinceUpdate: Int = 0) {
        self.validNights = max(0, validNights)
        self.nightsSinceUpdate = max(0, nightsSinceUpdate)
        stage = GooseCalibrationStage.resolve(validNights: self.validNights, nightsSinceUpdate: self.nightsSinceUpdate)
    }

    public var canShowRecoveryPct: Bool { stage.canShowRecoveryPct }

    /// A scored Recovery for display: nil until the baseline is usable, whatever the scorer handed over.
    public func displayedRecoveryPct(_ scored: Double?) -> Double? {
        guard canShowRecoveryPct, let scored, scored.isFinite else { return nil }
        return scored
    }

    /// True while a vital from the last valid night may still be shown as the latest reading.
    public var canCarryVitals: Bool { validNights > 0 && nightsSinceUpdate <= GooseCalibrationStage.vitalCarryDays }

    /// Valid nights still needed before Recovery is shown.
    public var nightsUntilRecovery: Int { max(0, GooseCalibrationStage.seedNights - validNights) }

    /// One factual line, for example `Night 2 of 4 · Calibrating HRV & RHR`.
    public var progressDescriptor: String {
        switch stage {
        case .day0Empty: "No nights yet · Recovery needs \(GooseCalibrationStage.seedNights) nights"
        case .seeding: "Night \(validNights) of \(GooseCalibrationStage.seedNights) · Calibrating HRV & RHR"
        case .provisional: "Night \(validNights) of \(GooseCalibrationStage.trustNights) · Provisional baseline"
        case .refining: "Night \(validNights) of \(GooseCalibrationStage.trustNights) · Refining baseline"
        case .calibrated: "Baseline calibrated · \(validNights) nights"
        case .stale: "Baseline stale · No valid night in \(nightsSinceUpdate) nights"
        }
    }

    /// The twin's one-line readout: a past day, the calibration state while Recovery is withheld, or the live `SM-25`
    /// state.
    public func twinReadout(isPastDay: Bool, liveState: TwinStateId,
                            signals: TwinStateReadout.Signals = TwinStateReadout.Signals()) -> TwinStateReadout {
        if isPastDay { return .pastDay(signals) }
        switch stage {
        case .day0Empty: return .day0Empty
        case .seeding: return .calibrating(night: validNights, of: GooseCalibrationStage.seedNights)
        case .stale: return .stale(nightsSinceUpdate: nightsSinceUpdate)
        case .provisional, .refining, .calibrated: return .live(liveState, signals)
        }
    }
}
