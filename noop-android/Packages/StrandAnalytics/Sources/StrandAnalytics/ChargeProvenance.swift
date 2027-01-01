import Foundation
import WhoopStore

// ChargeProvenance.swift — Typed per-night Charge provenance, missing-Charge reasons,
// confidence/low-cause flags, and zero-migration metricSeries codec (W5.4, #68).
//
// Pure and database-free. Kotlin twin: `com.noop.analytics.ChargeProvenance`.

/// Provenance origin state for a calendar day (orthogonal to `ChargeReason`).
public enum ChargeProvenanceState: String, Codable, Equatable, Sendable {
    case stored
    case legacy
    case imported
    case external
    case none
}

/// Canonical Charge outcome / missing-Charge reason. The codes are stored; the order they are asked in is that of
/// `ChargeProvenanceBuilder.build`.
public enum ChargeReason: Int, Codable, Equatable, Sendable {
    case scored = 0
    case invalidInput = 1
    case offWrist = 2
    case noSleep = 3
    case sleepUnsettled = 4
    case hrvRefusedOvercount = 5
    case lowConfidence = 6
    case hrvMissing = 7
    case rhrMissing = 8
    case hrvBaselineCalibrating = 9
    case hrvBaselineRecalibrating = 10
    case refusedOther = 11
    /// Goose scored the night from beats, and they are too few for an HRV (`MeasuredEnough.nightWindows`).
    case hrvTooFewBeats = 12
    /// The same for the readings of the resting heart rate.
    case rhrTooFewReadings = 13
    /// Only a watch measured the night. Its HRV is an SDNN, which makes no Recovery (`AppleHealthDay`). No pass stores this one.
    case watchOnly = 14

    public var wire: String {
        switch self {
        case .scored: return "scored"
        case .invalidInput: return "invalid_input"
        case .offWrist: return "off_wrist"
        case .noSleep: return "no_sleep"
        case .sleepUnsettled: return "sleep_unsettled"
        case .hrvRefusedOvercount: return "hrv_refused_overcount"
        case .lowConfidence: return "low_confidence"
        case .hrvMissing: return "hrv_missing"
        case .rhrMissing: return "rhr_missing"
        case .hrvBaselineCalibrating: return "hrv_baseline_calibrating"
        case .hrvBaselineRecalibrating: return "hrv_baseline_recalibrating"
        case .refusedOther: return "refused_other"
        case .hrvTooFewBeats: return "hrv_too_few_beats"
        case .rhrTooFewReadings: return "rhr_too_few_readings"
        case .watchOnly: return "watch_only"
        }
    }

    static func fromStorageCode(_ code: Int) -> ChargeReason {
        ChargeReason(rawValue: code) ?? .refusedOther
    }
}

/// Canonical Charge confidence tier (`0..4`).
public enum ChargeConfidence: Int, Codable, Equatable, Sendable {
    case none = 0
    case calibrating = 1
    case building = 2
    case solid = 3
    case low = 4

    public var wire: String {
        switch self {
        case .none: return "none"
        case .calibrating: return "calibrating"
        case .building: return "building"
        case .solid: return "solid"
        case .low: return "low"
        }
    }

    static func fromStorageCode(_ code: Int) -> ChargeConfidence {
        ChargeConfidence(rawValue: code) ?? .none
    }
}

/// Bitmask of annotation-only low-confidence causes (`charge_low_causes`).
package enum LowConfidenceCauses {
    static let hrvWindowsBelowFloor: Int = 1 << 0       // 1
    static let stagingCoverageBelowFloor: Int = 1 << 1  // 2
    static let correctedBeatsAboveCap: Int = 1 << 2     // 4
    static let hrvOvercountDiagnostic: Int = 1 << 3     // 8
    package static let respEstimated: Int = 1 << 4              // 16
    static let baselineStale: Int = 1 << 5              // 32
    static let importSeeded: Int = 1 << 6               // 64

    static let orderedPairs: [(bit: Int, wire: String)] = [
        (hrvWindowsBelowFloor, "hrv_windows_below_floor"),
        (stagingCoverageBelowFloor, "staging_coverage_below_floor"),
        (correctedBeatsAboveCap, "corrected_beats_above_cap"),
        (hrvOvercountDiagnostic, "hrv_overcount_diagnostic"),
        (respEstimated, "resp_estimated"),
        (baselineStale, "baseline_stale"),
        (importSeeded, "import_seeded"),
    ]

    static func names(from mask: Int) -> [String] {
        orderedPairs.compactMap { (mask & $0.bit) != 0 ? $0.wire : nil }
    }
}

/// Bitmask of night-level guard, fever, and fallback flags (`charge_flags`).
enum ChargeFlags {
    static let discordancePredicateTrue: Int = 1 << 0    // 1
    static let discordanceCapApplied: Int = 1 << 1       // 2
    static let feverDetected: Int = 1 << 2               // 4
    static let feverUserLogged: Int = 1 << 3             // 8
    static let feverExcludedFromBaseline: Int = 1 << 4   // 16
    static let restUsedEfficiencyFallback: Int = 1 << 5  // 32
    static let sleepHrOnly: Int = 1 << 6                 // 64

    static let orderedPairs: [(bit: Int, wire: String)] = [
        (discordancePredicateTrue, "discordance_predicate_true"),
        (discordanceCapApplied, "discordance_cap_applied"),
        (feverDetected, "fever_detected"),
        (feverUserLogged, "fever_user_logged"),
        (feverExcludedFromBaseline, "fever_excluded_from_baseline"),
        (restUsedEfficiencyFallback, "rest_used_efficiency_fallback"),
        (sleepHrOnly, "sleep_hr_only"),
    ]

    static func names(from mask: Int) -> [String] {
        orderedPairs.compactMap { (mask & $0.bit) != 0 ? $0.wire : nil }
    }
}

/// Optional already-persisted quality evidence passed into provenance building.
/// Absent evidence stays `nil` (unknown, never fabricated as a pass).
public struct ChargeEvidence: Codable, Equatable, Sendable {
    let hrvWindowsValid: Int?
    let stagingCoverage: Double?
    let correctedBeatFrac: Double?

    public init(
        hrvWindowsValid: Int? = nil,
        stagingCoverage: Double? = nil,
        correctedBeatFrac: Double? = nil
    ) {
        self.hrvWindowsValid = hrvWindowsValid.flatMap { $0 >= 0 ? $0 : nil }
        self.stagingCoverage = stagingCoverage.flatMap { (0.0...1.0).contains($0) ? $0 : nil }
        self.correctedBeatFrac = correctedBeatFrac.flatMap { (0.0...1.0).contains($0) ? $0 : nil }
    }

    public static let empty = ChargeEvidence()
}

/// Detail for calibrating / recalibrating unscored nights.
public struct ChargeReasonDetail: Codable, Equatable, Sendable {
    public let have: Int
    public let need: Int
    public let epochDay: String?

    public init(have: Int, need: Int, epochDay: String? = nil) {
        self.have = have
        self.need = need
        self.epochDay = epochDay
    }
}

/// Per-term baseline provenance serialized on RPC & CSV.
public struct ChargeTermBaselineProvenance: Codable, Equatable, Sendable {
    let meanFold: Double
    public let meanDisplay: Double
    public let spread: Double
    let sigmaFold: Double
    let sigmaDisplayPlus: Double
    public let domain: String
    public let nightsUsed: Int
    let ageDays: Int
    public let status: String

    public init(_ baseline: TermBaseline, constants: ChargeModelConstants = .v1) {
        self.meanFold = baseline.mean
        self.meanDisplay = baseline.displayMean
        self.spread = baseline.spread
        self.sigmaFold = baseline.sigma(constants: constants)
        self.sigmaDisplayPlus = baseline.displayPlus1Sigma(constants: constants)
        self.domain = baseline.domain.rawValue
        self.nightsUsed = baseline.nValid
        self.ageDays = baseline.nightsSinceUpdate
        self.status = baseline.status.wire
    }
}

/// Per-term provenance payload (fixed order: `hrv`, `rhr`, `rest`, `resp`, `skin`).
public struct ChargeTermProvenance: Codable, Equatable, Sendable {
    public let id: String
    public let unit: String
    package let quality: String
    let qualityCode: Int
    public let value: Double?
    public let baseline: ChargeTermBaselineProvenance?
    let rawZ: Double?
    let saturatedZ: Double?
    let nominalWeight: Double
    let effectiveWeight: Double?
    let sensitivity: ChargeTermSensitivity?
    let refusalSubreason: String?

    public init(
        id: String,
        unit: String,
        quality: String,
        qualityCode: Int,
        value: Double?,
        baseline: ChargeTermBaselineProvenance?,
        rawZ: Double?,
        saturatedZ: Double?,
        nominalWeight: Double,
        effectiveWeight: Double?,
        sensitivity: ChargeTermSensitivity?,
        refusalSubreason: String? = nil
    ) {
        self.id = id
        self.unit = unit
        self.quality = quality
        self.qualityCode = qualityCode
        self.value = value
        self.baseline = baseline
        self.rawZ = rawZ
        self.saturatedZ = saturatedZ
        self.nominalWeight = nominalWeight
        self.effectiveWeight = effectiveWeight
        self.sensitivity = sensitivity
        self.refusalSubreason = refusalSubreason
    }
}

/// Isolated shadow challenger summaries persisted beside Charge provenance (never alter headline).
public struct ChargeChallengerSummary: Codable, Equatable, Sendable {
    public struct LnRmssd7v60: Codable, Equatable, Sendable {
        public let z: Double
        public let band: String
        let bandCode: Int
        let n7: Int
        let n60: Int
        let m7: Double
        let m60: Double
        let sd60: Double

        public init(z: Double, band: String, bandCode: Int, n7: Int, n60: Int, m7: Double, m60: Double, sd60: Double) {
            self.z = z
            self.band = band
            self.bandCode = bandCode
            self.n7 = n7
            self.n60 = n60
            self.m7 = m7
            self.m60 = m60
            self.sd60 = sd60
        }
    }

    public struct MadDeadzone: Codable, Equatable, Sendable {
        public let z: Double
        let shadowScore: Double
        let nHrv: Int
        let nRhr: Int
        let nResp: Int

        public init(z: Double, shadowScore: Double, nHrv: Int, nRhr: Int, nResp: Int) {
            self.z = z
            self.shadowScore = shadowScore
            self.nHrv = nHrv
            self.nRhr = nRhr
            self.nResp = nResp
        }
    }

    package let lnRmssd7v60: LnRmssd7v60?
    package let madDeadzone: MadDeadzone?

    public init(lnRmssd7v60: LnRmssd7v60? = nil, madDeadzone: MadDeadzone? = nil) {
        self.lnRmssd7v60 = lnRmssd7v60
        self.madDeadzone = madDeadzone
    }
}

/// Snapshot of baseline centers recorded when a recalibration epoch changes (`coreHostState["charge.baselines.recalSnapshot"]`).
public struct ChargeRecalSnapshot: Codable, Equatable, Sendable {
    public struct Metric: Codable, Equatable, Sendable {
        let mu: Double
        package let sd: Double
        package let n: Int
        let st: String

        public init(mu: Double, sd: Double, n: Int, st: String) {
            self.mu = mu
            self.sd = sd
            self.n = n
            self.st = st
        }
    }

    public let epochDay: String
    public let hrv: Metric?
    package let rhr: Metric?
    public let resp: Metric?
    public let skin: Metric?

    public init(epochDay: String, hrv: Metric?, rhr: Metric?, resp: Metric?, skin: Metric?) {
        self.epochDay = epochDay
        self.hrv = hrv
        self.rhr = rhr
        self.resp = resp
        self.skin = skin
    }
}

/// Immutable per-day Charge provenance record returned by RPCs, encoded to `metricSeries`, and exported to CSV.
public struct ChargeProvenance: Codable, Equatable, Sendable {
    package var saturationEvidence: ChargeSaturationEvidence.Summary?
    public let day: String
    public let state: String
    package let modelVersion: String?
    let modelOrdinal: Int?
    let constantsFingerprint: String?
    package let scoreRaw: Double?
    let preCapRaw: Double?
    package let displayInt: Int?
    public let band: String?
    public let reason: String
    let reasonCode: Int
    public let reasonDetail: ChargeReasonDetail?
    public let confidence: String
    let confidenceCode: Int
    let lowCausesMask: Int
    let lowCauses: [String]
    let flagsMask: Int
    package let flags: [String]
    package let compositeZ: Double?
    package let anchorDay: String?
    let hrvEpochDay: String?
    let recoveryEpochDay: String?
    public let evidence: ChargeEvidence
    public let terms: [ChargeTermProvenance]
    let challengers: ChargeChallengerSummary?
    let recalSnapshot: ChargeRecalSnapshot?

    public init(
        day: String,
        state: ChargeProvenanceState,
        modelVersion: String?,
        modelOrdinal: Int?,
        constantsFingerprint: String?,
        scoreRaw: Double?,
        preCapRaw: Double?,
        displayInt: Int?,
        band: String?,
        reason: ChargeReason,
        reasonDetail: ChargeReasonDetail?,
        confidence: ChargeConfidence,
        lowCausesMask: Int,
        flagsMask: Int,
        compositeZ: Double?,
        anchorDay: String?,
        hrvEpochDay: String?,
        recoveryEpochDay: String?,
        evidence: ChargeEvidence,
        terms: [ChargeTermProvenance],
        challengers: ChargeChallengerSummary?,
        recalSnapshot: ChargeRecalSnapshot? = nil
    ) {
        self.day = day
        self.state = state.rawValue
        self.modelVersion = modelVersion
        self.modelOrdinal = modelOrdinal
        self.constantsFingerprint = constantsFingerprint
        self.scoreRaw = scoreRaw
        self.preCapRaw = preCapRaw
        self.displayInt = displayInt
        self.band = band
        self.reason = reason.wire
        self.reasonCode = reason.rawValue
        self.reasonDetail = reasonDetail
        self.confidence = confidence.wire
        self.confidenceCode = confidence.rawValue
        self.lowCausesMask = lowCausesMask
        self.lowCauses = LowConfidenceCauses.names(from: lowCausesMask)
        self.flagsMask = flagsMask
        self.flags = ChargeFlags.names(from: flagsMask)
        self.compositeZ = compositeZ
        self.anchorDay = anchorDay
        self.hrvEpochDay = hrvEpochDay
        self.recoveryEpochDay = recoveryEpochDay
        self.evidence = evidence
        self.terms = terms
        self.challengers = challengers
        self.recalSnapshot = recalSnapshot
    }

    package func withRecalSnapshot(_ snapshot: ChargeRecalSnapshot?) -> ChargeProvenance {
        guard snapshot != nil else { return self }
        return ChargeProvenance(
            day: day,
            state: ChargeProvenanceState(rawValue: state) ?? .none,
            modelVersion: modelVersion,
            modelOrdinal: modelOrdinal,
            constantsFingerprint: constantsFingerprint,
            scoreRaw: scoreRaw,
            preCapRaw: preCapRaw,
            displayInt: displayInt,
            band: band,
            reason: ChargeReason.fromStorageCode(reasonCode),
            reasonDetail: reasonDetail,
            confidence: ChargeConfidence.fromStorageCode(confidenceCode),
            lowCausesMask: lowCausesMask,
            flagsMask: flagsMask,
            compositeZ: compositeZ,
            anchorDay: anchorDay,
            hrvEpochDay: hrvEpochDay,
            recoveryEpochDay: recoveryEpochDay,
            evidence: evidence,
            terms: terms,
            challengers: challengers,
            recalSnapshot: snapshot
        )
    }
}

/// Pure provenance builder matching `RecoveryScorer.recovery` bit-for-bit on scored v1 nights.
package enum ChargeProvenanceBuilder {
    package struct Context: Equatable, Sendable {
        package let day: String
        package let anchorDay: String?
        package let inputs: ChargeInputs
        package let model: ChargeModelVersion
        let hasSleepSession: Bool
        package let sleepSettled: Bool
        let offWristVeto: Bool
        /// The windows counted in the night, for the reason of a missing HRV or resting heart rate.
        package let nightReadings: NightReadings
        package let hrvRefusedOvercount: Bool
        let hrvRefusedLowConfidence: Bool
        let hrvOvercountDiagnostic: Bool
        package let seededByImport: Bool
        let feverDetected: Bool
        let feverUserLogged: Bool
        let feverExcludedFromBaseline: Bool
        package let sleepHrOnly: Bool
        let hrvEpochDay: String?
        let recoveryEpochDay: String?
        package let evidence: ChargeEvidence
        let challengers: ChargeChallengerSummary?

        package init(
            day: String,
            anchorDay: String? = nil,
            inputs: ChargeInputs,
            model: ChargeModelVersion = .shippedDefault,
            hasSleepSession: Bool = true,
            sleepSettled: Bool = true,
            offWristVeto: Bool = false,
            nightReadings: NightReadings = .notCounted,
            hrvRefusedOvercount: Bool = false,
            hrvRefusedLowConfidence: Bool = false,
            hrvOvercountDiagnostic: Bool = false,
            seededByImport: Bool = false,
            feverDetected: Bool = false,
            feverUserLogged: Bool = false,
            feverExcludedFromBaseline: Bool = false,
            sleepHrOnly: Bool = false,
            hrvEpochDay: String? = nil,
            recoveryEpochDay: String? = nil,
            evidence: ChargeEvidence = .empty,
            challengers: ChargeChallengerSummary? = nil
        ) {
            self.day = day
            self.anchorDay = anchorDay
            self.inputs = inputs
            self.model = model
            self.hasSleepSession = hasSleepSession
            self.sleepSettled = sleepSettled
            self.offWristVeto = offWristVeto
            self.nightReadings = nightReadings
            self.hrvRefusedOvercount = hrvRefusedOvercount
            self.hrvRefusedLowConfidence = hrvRefusedLowConfidence
            self.hrvOvercountDiagnostic = hrvOvercountDiagnostic
            self.seededByImport = seededByImport
            self.feverDetected = feverDetected
            self.feverUserLogged = feverUserLogged
            self.feverExcludedFromBaseline = feverExcludedFromBaseline
            self.sleepHrOnly = sleepHrOnly
            self.hrvEpochDay = hrvEpochDay
            self.recoveryEpochDay = recoveryEpochDay
            self.evidence = evidence
            self.challengers = challengers
        }
    }

    package static func build(_ ctx: Context) -> (provenance: ChargeProvenance, points: [MetricPoint]) {
        let constants = ctx.model.constants
        let eval = ChargeModel.score(inputs: ctx.inputs, constants: constants)

        // Exact precedence order (`w54_converged_spec.md` §2.2). hrv_too_few_beats and rhr_too_few_readings stand
        // where hrv_missing and rhr_missing do, and say more:
        // 1 invalid_input, 2 off_wrist, 3 no_sleep, 4 sleep_unsettled, 5 hrv_refused_overcount,
        // 6 low_confidence, 7 hrv_missing, 8 rhr_missing, 9 hrv_baseline_calibrating,
        // 10 hrv_baseline_recalibrating, 11 refused_other, 0 scored.
        let reason: ChargeReason
        var reasonDetail: ChargeReasonDetail? = nil
        var scored = false

        if eval.status == .invalidInput {
            reason = .invalidInput
        } else if ctx.offWristVeto {
            reason = .offWrist
        } else if !ctx.hasSleepSession && ctx.sleepSettled {
            reason = .noSleep
        } else if !ctx.sleepSettled {
            reason = .sleepUnsettled
        } else if ctx.hrvRefusedOvercount && ctx.inputs.hrvMs == nil {
            reason = .hrvRefusedOvercount
        } else if ctx.hrvRefusedLowConfidence {
            reason = .lowConfidence
        } else if ctx.inputs.hrvMs == nil {
            reason = MeasuredEnough.whyNoHRV(windows: ctx.nightReadings.hrvWindows) == .tooFewCleanBeats
                ? .hrvTooFewBeats : .hrvMissing
        } else if ctx.inputs.rhrBpm == nil {
            reason = MeasuredEnough.whyNoRestingHeartRate(windows: ctx.nightReadings.heartRateWindows) == .tooFewReadings
                ? .rhrTooFewReadings : .rhrMissing
        } else if ctx.inputs.hrvBaseline == nil || !(ctx.inputs.hrvBaseline!.usable) {
            if ctx.inputs.hrvBaseline?.status == .stale {
                reason = .lowConfidence
            } else {
                let have = ctx.inputs.hrvBaseline?.nValid ?? 0
                let need = constants.minNightsSeed
                if let epochDay = ctx.hrvEpochDay, !epochDay.isEmpty {
                    reason = .hrvBaselineRecalibrating
                    reasonDetail = ChargeReasonDetail(have: have, need: need, epochDay: epochDay)
                } else {
                    reason = .hrvBaselineCalibrating
                    reasonDetail = ChargeReasonDetail(have: have, need: need, epochDay: nil)
                }
            }
        } else if eval.status == .scored {
            reason = .scored
            scored = true
        } else {
            reason = .refusedOther
        }

        // Low-confidence causes bitmask (annotation-only under v1)
        var lowMask = 0
        if let w = ctx.evidence.hrvWindowsValid, w < constants.minHrvWindows {
            lowMask |= LowConfidenceCauses.hrvWindowsBelowFloor
        }
        if let cov = ctx.evidence.stagingCoverage, cov.isFinite, cov < constants.minStagingCoverage {
            lowMask |= LowConfidenceCauses.stagingCoverageBelowFloor
        }
        if let frac = ctx.evidence.correctedBeatFrac, frac.isFinite, frac > constants.maxCorrectedBeatFrac {
            lowMask |= LowConfidenceCauses.correctedBeatsAboveCap
        }
        if ctx.hrvOvercountDiagnostic {
            lowMask |= LowConfidenceCauses.hrvOvercountDiagnostic
        }
        if ctx.inputs.respEstimated, ctx.inputs.respBpm != nil {
            lowMask |= LowConfidenceCauses.respEstimated
        }
        if ctx.inputs.hrvBaseline?.status == .stale {
            lowMask |= LowConfidenceCauses.baselineStale
        }
        if ctx.seededByImport {
            lowMask |= LowConfidenceCauses.importSeeded
        }

        // Confidence tier
        let confidence: ChargeConfidence
        if scored {
            if lowMask != 0 {
                confidence = .low
            } else if ctx.inputs.hrvBaseline?.status == .provisional {
                confidence = .building
            } else {
                confidence = .solid
            }
        } else {
            if reason == .hrvBaselineCalibrating || reason == .hrvBaselineRecalibrating {
                confidence = .calibrating
            } else {
                confidence = .none
            }
        }

        // Night-level flags bitmask
        var flagsMask = 0
        if scored && eval.discordancePredicate { flagsMask |= ChargeFlags.discordancePredicateTrue }
        if scored && eval.discordanceCapApplied { flagsMask |= ChargeFlags.discordanceCapApplied }
        if ctx.feverDetected { flagsMask |= ChargeFlags.feverDetected }
        if ctx.feverUserLogged { flagsMask |= ChargeFlags.feverUserLogged }
        if ctx.feverExcludedFromBaseline { flagsMask |= ChargeFlags.feverExcludedFromBaseline }
        if ctx.inputs.restUsedEfficiencyFallback && ctx.inputs.restQuality != nil {
            flagsMask |= ChargeFlags.restUsedEfficiencyFallback
        }
        if ctx.sleepHrOnly { flagsMask |= ChargeFlags.sleepHrOnly }

        // Sensitivity (only when scored)
        let sensByTerm: [String: ChargeTermSensitivity]
        if scored, let raw = eval.scoreRaw {
            sensByTerm = ChargeModel.sensitivity(inputs: ctx.inputs, constants: constants, baseRaw: raw,
                                                 activeMask: Set(eval.terms.filter(\.included).map(\.id)))
        } else {
            sensByTerm = [:]
        }

        let baselinesById: [String: TermBaseline?] = [
            "hrv": ctx.inputs.hrvBaseline,
            "rhr": ctx.inputs.rhrBaseline,
            "rest": nil,
            "resp": ctx.inputs.respBaseline,
            "skin": ctx.inputs.skinTempBaseline,
        ]
        let unitsById: [String: String] = [
            "hrv": "ms",
            "rhr": "bpm",
            "rest": "ratio",
            "resp": "br/min",
            "skin": "degC",
        ]

        let terms: [ChargeTermProvenance] = eval.terms.map { t in
            let bProv = baselinesById[t.id].flatMap { $0 }.flatMap { baseline -> ChargeTermBaselineProvenance? in
                guard baseline.isValidContract, t.id == "hrv" || baseline.domain == .linear else { return nil }
                let p = ChargeTermBaselineProvenance(baseline, constants: constants)
                return p.meanDisplay.isFinite && p.sigmaDisplayPlus.isFinite ? p : nil
            }
            return ChargeTermProvenance(
                id: t.id,
                unit: unitsById[t.id] ?? "",
                quality: t.quality.wire,
                qualityCode: t.quality.rawValue,
                value: t.input,
                baseline: bProv,
                rawZ: scored ? t.rawZ : nil,
                saturatedZ: scored ? t.saturatedZ : nil,
                nominalWeight: t.nominalWeight,
                effectiveWeight: scored ? t.effectiveWeight : nil,
                sensitivity: scored && t.included ? sensByTerm[t.id] : nil,
                refusalSubreason: t.refusalSubreason
            )
        }

        let provenance = ChargeProvenance(
            day: ctx.day,
            state: .stored,
            modelVersion: ctx.model.rawValue,
            modelOrdinal: ctx.model.ordinal,
            constantsFingerprint: constants.fingerprint,
            scoreRaw: scored ? eval.scoreRaw : nil,
            preCapRaw: scored ? eval.preCapRaw : nil,
            displayInt: scored ? eval.displayInt : nil,
            band: scored ? eval.band : nil,
            reason: reason,
            reasonDetail: reasonDetail,
            confidence: confidence,
            lowCausesMask: lowMask,
            flagsMask: flagsMask,
            compositeZ: scored ? eval.compositeZ : nil,
            anchorDay: ctx.anchorDay,
            hrvEpochDay: ctx.hrvEpochDay,
            recoveryEpochDay: ctx.recoveryEpochDay,
            evidence: ctx.evidence,
            terms: terms,
            challengers: ctx.challengers
        )

        return (provenance, ChargeProvenanceKeys.encode(provenance))
    }
}

/// Zero-migration `metricSeries` key catalog and deterministic encoder/decoder (`w54_converged_spec.md` §2.3).
package enum ChargeProvenanceKeys {
    static let termIds: [String] = ["hrv", "rhr", "rest", "resp", "skin"]
    static let baselineTermIds: [String] = ["hrv", "rhr", "resp", "skin"]

    static let nightKeys: [String] = [
        "charge_model",
        "charge_reason",
        "charge_reason_have",
        "charge_reason_need",
        "charge_conf",
        "charge_low_causes",
        "charge_flags",
        "charge_score_raw",
        "charge_pre_cap_raw",
        "charge_composite_z",
        "charge_anchor_day_num",
        "charge_hrv_epoch_day",
        "charge_rec_epoch_day",
        "charge_ev_hrv_windows",
        "charge_ev_staging_cov",
        "charge_ev_corr_frac",
    ]

    static let termKeys: [String] = {
        var keys: [String] = []
        for t in termIds {
            keys.append("charge_\(t)_x")
            keys.append("charge_\(t)_q")
            keys.append("charge_\(t)_z")
            keys.append("charge_\(t)_w")
        }
        for t in baselineTermIds {
            keys.append("charge_\(t)_mu")
            keys.append("charge_\(t)_sd")
            keys.append("charge_\(t)_n")
            keys.append("charge_\(t)_st")
            keys.append("charge_\(t)_age")
            keys.append("charge_\(t)_dom")
        }
        return keys
    }()

    static let challengerKeys: [String] = [
        "challenger_lnrmssd_7v60_z",
        "challenger_lnrmssd_7v60_band",
        "challenger_lnrmssd_7v60_n7",
        "challenger_lnrmssd_7v60_n60",
        "challenger_lnrmssd_7v60_m7",
        "challenger_lnrmssd_7v60_m60",
        "challenger_lnrmssd_7v60_sd60",
        "challenger_mad_dz_z",
        "challenger_mad_dz_score",
        "challenger_mad_dz_n_hrv",
        "challenger_mad_dz_n_rhr",
        "challenger_mad_dz_n_resp",
    ]

    /// Complete key set passed to `persistComputedScores(replaceMetricKeys:)` so stale rows clear atomically.
    package static let all: [String] = nightKeys + termKeys + challengerKeys

    // MARK: - Strict TZ-free civil day <-> Unix epoch-day conversion (Howard Hinnant)

    package static func isoEpochDay(_ iso: String) -> Int? {
        let parts = iso.split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 3,
              parts[0].count == 4, parts[1].count == 2, parts[2].count == 2,
              iso.utf8.allSatisfy({ $0 == 45 || (48...57).contains($0) }),
              let y = Int(parts[0]), let m = Int(parts[1]), let d = Int(parts[2]),
              y >= 1, (1...12).contains(m), d >= 1 else {
            return nil
        }
        let maxDay: Int
        switch m {
        case 1, 3, 5, 7, 8, 10, 12: maxDay = 31
        case 4, 6, 9, 11: maxDay = 30
        case 2:
            let leap = (y % 4 == 0 && y % 100 != 0) || (y % 400 == 0)
            maxDay = leap ? 29 : 28
        default: return nil
        }
        guard d <= maxDay else { return nil }
        let yy = m <= 2 ? y - 1 : y
        let era = (yy >= 0 ? yy : yy - 399) / 400
        let yoe = yy - era * 400
        let doy = (153 * (m > 2 ? m - 3 : m + 9) + 2) / 5 + d - 1
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    package static func isoDay(fromEpochDay z: Int) -> String {
        let z2 = z + 719_468
        let era = (z2 >= 0 ? z2 : z2 - 146_096) / 146_097
        let doe = z2 - era * 146_097
        let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        let y = yoe + era * 400
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        let mp = (5 * doy + 2) / 153
        let d = doy - (153 * mp + 2) / 5 + 1
        let m = mp < 10 ? mp + 3 : mp - 9
        let year = m <= 2 ? y + 1 : y
        return String(format: "%04d-%02d-%02d", locale: Locale(identifier: "en_US_POSIX"), year, m, d)
    }

    // MARK: - Encode

    package static func encode(_ p: ChargeProvenance) -> [MetricPoint] {
        var pts: [MetricPoint] = []
        func emit(_ key: String, _ value: Double?) {
            guard let value, value.isFinite else { return }
            pts.append(MetricPoint(day: p.day, key: key, value: value))
        }

        if let ord = p.modelOrdinal { emit("charge_model", Double(ord)) }
        emit("charge_reason", Double(p.reasonCode))
        if let det = p.reasonDetail {
            emit("charge_reason_have", Double(det.have))
            emit("charge_reason_need", Double(det.need))
        }
        emit("charge_conf", Double(p.confidenceCode))
        emit("charge_low_causes", Double(p.lowCausesMask))
        emit("charge_flags", Double(p.flagsMask))
        emit("charge_score_raw", p.scoreRaw)
        emit("charge_pre_cap_raw", p.preCapRaw)
        emit("charge_composite_z", p.compositeZ)
        if let anchor = p.anchorDay, let d = isoEpochDay(anchor) {
            emit("charge_anchor_day_num", Double(d))
        }
        if let hrvEp = p.hrvEpochDay, let d = isoEpochDay(hrvEp) {
            emit("charge_hrv_epoch_day", Double(d))
        }
        if let recEp = p.recoveryEpochDay, let d = isoEpochDay(recEp) {
            emit("charge_rec_epoch_day", Double(d))
        }
        if let w = p.evidence.hrvWindowsValid { emit("charge_ev_hrv_windows", Double(w)) }
        emit("charge_ev_staging_cov", p.evidence.stagingCoverage)
        emit("charge_ev_corr_frac", p.evidence.correctedBeatFrac)

        for t in p.terms {
            emit("charge_\(t.id)_x", t.value)
            emit("charge_\(t.id)_q", Double(t.qualityCode))
            emit("charge_\(t.id)_z", t.rawZ)
            emit("charge_\(t.id)_w", t.effectiveWeight)
            if let b = t.baseline, baselineTermIds.contains(t.id) {
                emit("charge_\(t.id)_mu", b.meanFold)
                emit("charge_\(t.id)_sd", b.spread)
                emit("charge_\(t.id)_n", Double(b.nightsUsed))
                let stCode: Int
                switch b.status {
                case "provisional": stCode = BaselineStatusCode.provisional.rawValue
                case "trusted": stCode = BaselineStatusCode.trusted.rawValue
                case "stale": stCode = BaselineStatusCode.stale.rawValue
                default: stCode = BaselineStatusCode.calibrating.rawValue
                }
                emit("charge_\(t.id)_st", Double(stCode))
                emit("charge_\(t.id)_age", Double(b.ageDays))
                let domCode = b.domain == BaselineDomain.lnMs.rawValue ? 1 : 0
                emit("charge_\(t.id)_dom", Double(domCode))
            }
        }

        if let ch = p.challengers {
            if let a = ch.lnRmssd7v60 {
                emit("challenger_lnrmssd_7v60_z", a.z)
                emit("challenger_lnrmssd_7v60_band", Double(a.bandCode))
                emit("challenger_lnrmssd_7v60_n7", Double(a.n7))
                emit("challenger_lnrmssd_7v60_n60", Double(a.n60))
                emit("challenger_lnrmssd_7v60_m7", a.m7)
                emit("challenger_lnrmssd_7v60_m60", a.m60)
                emit("challenger_lnrmssd_7v60_sd60", a.sd60)
            }
            if let b = ch.madDeadzone {
                emit("challenger_mad_dz_z", b.z)
                emit("challenger_mad_dz_score", b.shadowScore)
                emit("challenger_mad_dz_n_hrv", Double(b.nHrv))
                emit("challenger_mad_dz_n_rhr", Double(b.nRhr))
                emit("challenger_mad_dz_n_resp", Double(b.nResp))
            }
        }
        return pts
    }

    // MARK: - Decode

    package static func decode(day: String, points: [MetricPoint]) -> ChargeProvenance? {
        var map: [String: Double] = [:]
        for pt in points where pt.day == day && pt.value.isFinite {
            map[pt.key] = pt.value
        }
        return decode(day: day, valuesByKey: map)
    }

    package static func decode(day: String, valuesByKey map: [String: Double]) -> ChargeProvenance? {
        guard map["charge_model"] != nil || map["charge_reason"] != nil else {
            return nil
        }

        func optInt(_ key: String) -> Int? {
            guard let v = map[key], let i = Int32(exactly: v) else { return nil }
            return Int(i)
        }
        func optDouble(_ key: String) -> Double? {
            guard let v = map[key], v.isFinite else { return nil }
            return v
        }

        let rawOrdinal = optInt("charge_model")
        let model = rawOrdinal.flatMap(ChargeModelVersion.fromOrdinal)
        let state: ChargeProvenanceState = model != nil ? .stored : .legacy
        let constants = model?.constants ?? .v1

        let reasonCode = optInt("charge_reason") ?? ChargeReason.refusedOther.rawValue
        let reason = ChargeReason.fromStorageCode(reasonCode)
        let confCode = optInt("charge_conf") ?? ChargeConfidence.none.rawValue
        let confidence = ChargeConfidence.fromStorageCode(confCode)
        let lowMask = optInt("charge_low_causes") ?? 0
        let flagsMask = optInt("charge_flags") ?? 0

        func optDay(_ key: String) -> String? {
            guard let n = optInt(key), (-719_162...2_932_896).contains(n) else { return nil }
            return isoDay(fromEpochDay: n)
        }
        let anchorDay = optDay("charge_anchor_day_num")
        let hrvEpochDay = optDay("charge_hrv_epoch_day")
        let recEpochDay = optDay("charge_rec_epoch_day")

        let reasonDetail: ChargeReasonDetail? = {
            guard let have = optInt("charge_reason_have"), let need = optInt("charge_reason_need") else {
                return nil
            }
            return ChargeReasonDetail(have: have, need: need,
                                      epochDay: reason == .hrvBaselineRecalibrating ? hrvEpochDay : nil)
        }()

        let evidence = ChargeEvidence(
            hrvWindowsValid: optInt("charge_ev_hrv_windows"),
            stagingCoverage: optDouble("charge_ev_staging_cov"),
            correctedBeatFrac: optDouble("charge_ev_corr_frac")
        )

        func decodeBaseline(_ id: String) -> TermBaseline? {
            guard baselineTermIds.contains(id),
                  let mu = optDouble("charge_\(id)_mu"),
                  let sd = optDouble("charge_\(id)_sd"),
                  sd > 0.0,
                  let code = optInt("charge_\(id)_dom"), code == 0 || (id == "hrv" && code == 1) else {
                return nil
            }
            let n = optInt("charge_\(id)_n") ?? 0
            let st = BaselineStatusCode.fromStorageCode(optInt("charge_\(id)_st") ?? 0)
            let age = optInt("charge_\(id)_age") ?? 0
            let baseline = TermBaseline(mean: mu, spread: sd, nValid: n, nightsSinceUpdate: age,
                                        status: st, domain: BaselineDomain.fromStorageCode(code))
            let display = ChargeTermBaselineProvenance(baseline, constants: constants)
            return baseline.isValidContract && display.meanDisplay.isFinite && display.sigmaDisplayPlus.isFinite
                ? baseline : nil
        }

        let hrvBase = decodeBaseline("hrv")
        let rhrBase = decodeBaseline("rhr")
        let respBase = decodeBaseline("resp")
        let skinBase = decodeBaseline("skin")

        let scoreRaw = reason == .scored ? optDouble("charge_score_raw").flatMap {
            (0.0...100.0).contains($0) ? $0 : nil
        } : nil
        let preCapRaw = scoreRaw != nil ? optDouble("charge_pre_cap_raw") : nil
        let compositeZ = scoreRaw != nil ? optDouble("charge_composite_z") : nil

        // Score only counterfactual inputs, holding the issued score and term mask fixed.
        let respQCode = optInt("charge_resp_q") ?? TermQuality.absent.rawValue
        let respQuality = TermQuality.fromStorageCode(respQCode)
        let sensByTerm: [String: ChargeTermSensitivity]
        let activeMask = Set(termIds.filter { optDouble("charge_\($0)_w") != nil })
        if state == .stored, let scoreRaw, activeMask.contains("hrv") {
            let reconstructedInputs = ChargeInputs(
                hrvMs: optDouble("charge_hrv_x"),
                rhrBpm: optDouble("charge_rhr_x"),
                respBpm: respQuality == .refused ? nil : optDouble("charge_resp_x"),
                restQuality: optDouble("charge_rest_x"),
                skinTempDevC: optDouble("charge_skin_x"),
                hrvBaseline: hrvBase,
                rhrBaseline: rhrBase,
                respBaseline: respBase,
                skinTempBaseline: skinBase,
                respEstimated: respQuality == .estimatedRr,
                respRrCoverageFailed: false,
                restUsedEfficiencyFallback: (flagsMask & ChargeFlags.restUsedEfficiencyFallback) != 0
            )
            sensByTerm = ChargeModel.sensitivity(inputs: reconstructedInputs, constants: constants,
                                                baseRaw: scoreRaw, activeMask: activeMask)
        } else {
            sensByTerm = [:]
        }

        let nominalById: [String: Double] = [
            "hrv": constants.wHrv,
            "rhr": constants.wRhr,
            "rest": constants.wRest,
            "resp": constants.wResp,
            "skin": constants.wSkin,
        ]
        let unitsById: [String: String] = [
            "hrv": "ms",
            "rhr": "bpm",
            "rest": "ratio",
            "resp": "br/min",
            "skin": "degC",
        ]
        let baselinesById: [String: TermBaseline?] = [
            "hrv": hrvBase,
            "rhr": rhrBase,
            "rest": nil,
            "resp": respBase,
            "skin": skinBase,
        ]

        let terms: [ChargeTermProvenance] = termIds.map { id in
            let q = TermQuality.fromStorageCode(optInt("charge_\(id)_q") ?? TermQuality.absent.rawValue)
            let x = optDouble("charge_\(id)_x")
            let z = scoreRaw != nil ? optDouble("charge_\(id)_z") : nil
            let w = scoreRaw != nil ? optDouble("charge_\(id)_w") : nil
            let satZ = z.map { ChargeModel.saturateZ($0, cap: constants.tanhCap) }
            let bProv = baselinesById[id]!.map { ChargeTermBaselineProvenance($0, constants: constants) }
            return ChargeTermProvenance(
                id: id,
                unit: unitsById[id] ?? "",
                quality: q.wire,
                qualityCode: q.rawValue,
                value: x,
                baseline: bProv,
                rawZ: z,
                saturatedZ: satZ,
                nominalWeight: nominalById[id] ?? 0.0,
                effectiveWeight: w,
                sensitivity: (w != nil) ? sensByTerm[id] : nil,
                refusalSubreason: nil
            )
        }

        let chA: ChargeChallengerSummary.LnRmssd7v60? = {
            guard let z = optDouble("challenger_lnrmssd_7v60_z"),
                  let bandCode = optInt("challenger_lnrmssd_7v60_band"),
                  let n7 = optInt("challenger_lnrmssd_7v60_n7"),
                  let n60 = optInt("challenger_lnrmssd_7v60_n60"),
                  let m7 = optDouble("challenger_lnrmssd_7v60_m7"),
                  let m60 = optDouble("challenger_lnrmssd_7v60_m60"),
                  let sd60 = optDouble("challenger_lnrmssd_7v60_sd60"), (-1...1).contains(bandCode) else {
                return nil
            }
            let bandWire: String
            switch bandCode {
            case -1: bandWire = "below"
            case 1: bandWire = "above"
            default: bandWire = "within"
            }
            return ChargeChallengerSummary.LnRmssd7v60(
                z: z, band: bandWire, bandCode: bandCode, n7: n7, n60: n60, m7: m7, m60: m60, sd60: sd60
            )
        }()

        let chB: ChargeChallengerSummary.MadDeadzone? = {
            guard let z = optDouble("challenger_mad_dz_z"),
                  let score = optDouble("challenger_mad_dz_score"),
                  let nHrv = optInt("challenger_mad_dz_n_hrv") else {
                return nil
            }
            return ChargeChallengerSummary.MadDeadzone(
                z: z,
                shadowScore: score,
                nHrv: nHrv,
                nRhr: optInt("challenger_mad_dz_n_rhr") ?? 0,
                nResp: optInt("challenger_mad_dz_n_resp") ?? 0
            )
        }()

        let challengers: ChargeChallengerSummary? = (chA != nil || chB != nil)
            ? ChargeChallengerSummary(lnRmssd7v60: chA, madDeadzone: chB)
            : nil

        return ChargeProvenance(
            day: day,
            state: state,
            modelVersion: model?.rawValue,
            modelOrdinal: model?.ordinal,
            constantsFingerprint: model?.constants.fingerprint,
            scoreRaw: scoreRaw,
            preCapRaw: preCapRaw,
            displayInt: scoreRaw.map(ChargeModel.roundHalfAway),
            band: scoreRaw.map(RecoveryScorer.band),
            reason: reason,
            reasonDetail: reasonDetail,
            confidence: confidence,
            lowCausesMask: lowMask,
            flagsMask: flagsMask,
            compositeZ: compositeZ,
            anchorDay: anchorDay,
            hrvEpochDay: hrvEpochDay,
            recoveryEpochDay: recEpochDay,
            evidence: evidence,
            terms: terms,
            challengers: challengers
        )
    }
}
