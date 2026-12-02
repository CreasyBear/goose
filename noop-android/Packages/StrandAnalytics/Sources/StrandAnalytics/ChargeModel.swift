import Foundation

// ChargeModel.swift — Frozen versioned Recovery/Charge model contract (W5.4, #68).
//
// Pure, database-free, platform-neutral (no CryptoKit/CommonCrypto imports so Android NDK
// Swift cross-compilation works identically to macOS/Linux).
// Kotlin twin: `com.noop.analytics.ChargeModel`.

/// Explicit domain of a personal baseline — never guessed from numeric range heuristics.
public enum BaselineDomain: String, Codable, Equatable, Sendable {
    case linear = "linear"
    case lnMs = "ln"

    public var storageCode: Int {
        switch self {
        case .linear: return 0
        case .lnMs: return 1
        }
    }

    public static func fromStorageCode(_ code: Int) -> BaselineDomain {
        code == 1 ? .lnMs : .linear
    }
}

/// Stable integer-backed baseline status codes matching `BaselineStatus`.
public enum BaselineStatusCode: Int, Codable, Equatable, Sendable {
    case calibrating = 0
    case provisional = 1
    case trusted = 2
    case stale = 3

    public var wire: String {
        switch self {
        case .calibrating: return "calibrating"
        case .provisional: return "provisional"
        case .trusted: return "trusted"
        case .stale: return "stale"
        }
    }

    public var usable: Bool {
        self == .provisional || self == .trusted
    }

    public init(_ status: BaselineStatus) {
        switch status {
        case .calibrating: self = .calibrating
        case .provisional: self = .provisional
        case .trusted: self = .trusted
        case .stale: self = .stale
        }
    }

    public static func fromStorageCode(_ code: Int) -> BaselineStatusCode {
        BaselineStatusCode(rawValue: code) ?? .calibrating
    }
}

/// Per-term measurement & eligibility quality code (`0..5`).
public enum TermQuality: Int, Codable, Equatable, Sendable {
    case absent = 0
    case measured = 1
    case estimatedRr = 2
    case estimatedStages = 3
    case noBaseline = 4
    case refused = 5

    public var wire: String {
        switch self {
        case .absent: return "absent"
        case .measured: return "measured"
        case .estimatedRr: return "estimated_rr"
        case .estimatedStages: return "estimated_stages"
        case .noBaseline: return "no_baseline"
        case .refused: return "refused"
        }
    }

    public static func fromStorageCode(_ code: Int) -> TermQuality {
        TermQuality(rawValue: code) ?? .absent
    }
}

/// Versioned Charge scoring model identifier.
public enum ChargeModelVersion: String, CaseIterable, Codable, Equatable, Sendable {
    /// Frozen canonical Swift Phase B formula (shipped default).
    case recoveryV1 = "recovery-v1"
    /// Shadow-only curve candidate (never shipped default without promotion gate).
    case recoveryV2Shadow = "recovery-v2-shadow"

    public static let shippedDefault: ChargeModelVersion = .recoveryV1

    public var ordinal: Int {
        switch self {
        case .recoveryV1: return 1
        case .recoveryV2Shadow: return 2
        }
    }

    public var constants: ChargeModelConstants {
        switch self {
        case .recoveryV1: return .v1
        case .recoveryV2Shadow: return .v2Shadow
        }
    }

    public static func fromOrdinal(_ ordinal: Int) -> ChargeModelVersion? {
        switch ordinal {
        case 1: return .recoveryV1
        case 2: return .recoveryV2Shadow
        default: return nil
        }
    }
}

/// Immutable, fingerprinted constants of one Charge model version.
public struct ChargeModelConstants: Equatable, Sendable {
    public let versionId: String
    public let ordinal: Int

    // Weights
    public let wHrv: Double
    public let wRhr: Double
    public let wRest: Double
    public let wResp: Double
    public let wSkin: Double

    // Curve & saturation
    public let logisticK: Double
    public let logisticZ0: Double
    public let tanhCap: Double

    // Autonomic discordance guard
    public let discordanceRhrZ: Double
    public let discordanceHrvZ: Double
    public let discordanceCap: Double

    // Band cut points (raw score)
    public let redUpper: Double
    public let greenLower: Double

    // Fixed scales
    public let restCenter: Double
    public let restScale: Double
    public let skinScaleC: Double
    public let spreadToSigma: Double

    // Baseline gates
    public let minNightsSeed: Int
    public let minNightsTrust: Int
    public let windowDays: Int

    // Physical ingress bounds
    public let hrvMinMs: Double
    public let hrvMaxMs: Double
    public let rhrMinBpm: Double
    public let rhrMaxBpm: Double
    public let respMinBpm: Double
    public let respMaxBpm: Double
    public let restMin: Double
    public let restMax: Double
    public let skinDevMinC: Double
    public let skinDevMaxC: Double

    // Annotation-only quality floors under v1
    public let minHrvWindows: Int
    public let minStagingCoverage: Double
    public let maxCorrectedBeatFrac: Double

    /// Deterministic lowercase 64-char SHA-256 hex digest of canonical UTF-8 `key=value\n` lines.
    public let fingerprint: String

    public init(
        versionId: String,
        ordinal: Int,
        wHrv: Double,
        wRhr: Double,
        wRest: Double,
        wResp: Double,
        wSkin: Double,
        logisticK: Double,
        logisticZ0: Double,
        tanhCap: Double,
        discordanceRhrZ: Double,
        discordanceHrvZ: Double,
        discordanceCap: Double,
        redUpper: Double,
        greenLower: Double,
        restCenter: Double,
        restScale: Double,
        skinScaleC: Double,
        spreadToSigma: Double,
        minNightsSeed: Int,
        minNightsTrust: Int,
        windowDays: Int,
        hrvMinMs: Double,
        hrvMaxMs: Double,
        rhrMinBpm: Double,
        rhrMaxBpm: Double,
        respMinBpm: Double,
        respMaxBpm: Double,
        restMin: Double,
        restMax: Double,
        skinDevMinC: Double,
        skinDevMaxC: Double,
        minHrvWindows: Int,
        minStagingCoverage: Double,
        maxCorrectedBeatFrac: Double
    ) {
        self.versionId = versionId
        self.ordinal = ordinal
        self.wHrv = wHrv
        self.wRhr = wRhr
        self.wRest = wRest
        self.wResp = wResp
        self.wSkin = wSkin
        self.logisticK = logisticK
        self.logisticZ0 = logisticZ0
        self.tanhCap = tanhCap
        self.discordanceRhrZ = discordanceRhrZ
        self.discordanceHrvZ = discordanceHrvZ
        self.discordanceCap = discordanceCap
        self.redUpper = redUpper
        self.greenLower = greenLower
        self.restCenter = restCenter
        self.restScale = restScale
        self.skinScaleC = skinScaleC
        self.spreadToSigma = spreadToSigma
        self.minNightsSeed = minNightsSeed
        self.minNightsTrust = minNightsTrust
        self.windowDays = windowDays
        self.hrvMinMs = hrvMinMs
        self.hrvMaxMs = hrvMaxMs
        self.rhrMinBpm = rhrMinBpm
        self.rhrMaxBpm = rhrMaxBpm
        self.respMinBpm = respMinBpm
        self.respMaxBpm = respMaxBpm
        self.restMin = restMin
        self.restMax = restMax
        self.skinDevMinC = skinDevMinC
        self.skinDevMaxC = skinDevMaxC
        self.minHrvWindows = minHrvWindows
        self.minStagingCoverage = minStagingCoverage
        self.maxCorrectedBeatFrac = maxCorrectedBeatFrac

        let canonical = Self.canonicalString(
            versionId: versionId, ordinal: ordinal,
            wHrv: wHrv, wRhr: wRhr, wRest: wRest, wResp: wResp, wSkin: wSkin,
            logisticK: logisticK, logisticZ0: logisticZ0, tanhCap: tanhCap,
            discordanceRhrZ: discordanceRhrZ, discordanceHrvZ: discordanceHrvZ, discordanceCap: discordanceCap,
            redUpper: redUpper, greenLower: greenLower,
            restCenter: restCenter, restScale: restScale, skinScaleC: skinScaleC, spreadToSigma: spreadToSigma,
            minNightsSeed: minNightsSeed, minNightsTrust: minNightsTrust, windowDays: windowDays,
            hrvMinMs: hrvMinMs, hrvMaxMs: hrvMaxMs, rhrMinBpm: rhrMinBpm, rhrMaxBpm: rhrMaxBpm,
            respMinBpm: respMinBpm, respMaxBpm: respMaxBpm, restMin: restMin, restMax: restMax,
            skinDevMinC: skinDevMinC, skinDevMaxC: skinDevMaxC,
            minHrvWindows: minHrvWindows, minStagingCoverage: minStagingCoverage, maxCorrectedBeatFrac: maxCorrectedBeatFrac
        )
        self.fingerprint = ChargeModelHash.sha256Hex(canonical)
    }

    /// Frozen `recovery-v1` constants built by reference from canonical `RecoveryScorer`/`ChargeBaselines`/`Baselines`.
    public static let v1 = ChargeModelConstants(
        versionId: ChargeModelVersion.recoveryV1.rawValue,
        ordinal: ChargeModelVersion.recoveryV1.ordinal,
        wHrv: RecoveryScorer.wHRV,
        wRhr: RecoveryScorer.wRHR,
        wRest: RecoveryScorer.wSleep,
        wResp: RecoveryScorer.wResp,
        wSkin: RecoveryScorer.wSkinTemp,
        logisticK: RecoveryScorer.Calibration.v1.k,
        logisticZ0: RecoveryScorer.Calibration.v1.z0,
        tanhCap: RecoveryScorer.zSaturationC,
        discordanceRhrZ: RecoveryScorer.discordanceRhrZThreshold,
        discordanceHrvZ: 0.0,
        discordanceCap: RecoveryScorer.discordanceYellowCeiling,
        redUpper: RecoveryScorer.bandRedMax,
        greenLower: RecoveryScorer.bandYellowMax,
        restCenter: RecoveryScorer.sleepPerfCenter,
        restScale: RecoveryScorer.sleepPerfScale,
        skinScaleC: RecoveryScorer.skinTempScaleC,
        spreadToSigma: 1.253,
        minNightsSeed: Baselines.minNightsSeed,
        minNightsTrust: Baselines.minNightsTrust,
        windowDays: ChargeBaselines.windowDays,
        hrvMinMs: 8.0,
        hrvMaxMs: 250.0,
        rhrMinBpm: 30.0,
        rhrMaxBpm: 120.0,
        respMinBpm: 8.0,
        respMaxBpm: 25.0,
        restMin: 0.0,
        restMax: 1.0,
        skinDevMinC: -5.0,
        skinDevMaxC: 5.0,
        minHrvWindows: 5,
        minStagingCoverage: 0.80,
        maxCorrectedBeatFrac: 0.15
    )

    /// Shadow-only `recovery-v2-shadow` curve candidate (never default).
    public static let v2Shadow = ChargeModelConstants(
        versionId: ChargeModelVersion.recoveryV2Shadow.rawValue,
        ordinal: ChargeModelVersion.recoveryV2Shadow.ordinal,
        wHrv: RecoveryScorer.wHRV,
        wRhr: RecoveryScorer.wRHR,
        wRest: RecoveryScorer.wSleep,
        wResp: RecoveryScorer.wResp,
        wSkin: RecoveryScorer.wSkinTemp,
        logisticK: RecoveryScorer.Calibration.v2.k,
        logisticZ0: RecoveryScorer.Calibration.v2.z0,
        tanhCap: RecoveryScorer.zSaturationC,
        discordanceRhrZ: RecoveryScorer.discordanceRhrZThreshold,
        discordanceHrvZ: 0.0,
        discordanceCap: RecoveryScorer.discordanceYellowCeiling,
        redUpper: RecoveryScorer.bandRedMax,
        greenLower: RecoveryScorer.bandYellowMax,
        restCenter: RecoveryScorer.sleepPerfCenter,
        restScale: RecoveryScorer.sleepPerfScale,
        skinScaleC: RecoveryScorer.skinTempScaleC,
        spreadToSigma: 1.253,
        minNightsSeed: Baselines.minNightsSeed,
        minNightsTrust: Baselines.minNightsTrust,
        windowDays: ChargeBaselines.windowDays,
        hrvMinMs: 8.0,
        hrvMaxMs: 250.0,
        rhrMinBpm: 30.0,
        rhrMaxBpm: 120.0,
        respMinBpm: 8.0,
        respMaxBpm: 25.0,
        restMin: 0.0,
        restMax: 1.0,
        skinDevMinC: -5.0,
        skinDevMaxC: 5.0,
        minHrvWindows: 5,
        minStagingCoverage: 0.80,
        maxCorrectedBeatFrac: 0.15
    )

    private static func f6(_ v: Double) -> String {
        String(format: "%.6f", locale: Locale(identifier: "en_US_POSIX"), v)
    }

    private static func canonicalString(
        versionId: String, ordinal: Int,
        wHrv: Double, wRhr: Double, wRest: Double, wResp: Double, wSkin: Double,
        logisticK: Double, logisticZ0: Double, tanhCap: Double,
        discordanceRhrZ: Double, discordanceHrvZ: Double, discordanceCap: Double,
        redUpper: Double, greenLower: Double,
        restCenter: Double, restScale: Double, skinScaleC: Double, spreadToSigma: Double,
        minNightsSeed: Int, minNightsTrust: Int, windowDays: Int,
        hrvMinMs: Double, hrvMaxMs: Double, rhrMinBpm: Double, rhrMaxBpm: Double,
        respMinBpm: Double, respMaxBpm: Double, restMin: Double, restMax: Double,
        skinDevMinC: Double, skinDevMaxC: Double,
        minHrvWindows: Int, minStagingCoverage: Double, maxCorrectedBeatFrac: Double
    ) -> String {
        let lines = [
            "discordanceCap=\(f6(discordanceCap))",
            "discordanceHrvZ=\(f6(discordanceHrvZ))",
            "discordanceRhrZ=\(f6(discordanceRhrZ))",
            "greenLower=\(f6(greenLower))",
            "hrvMaxMs=\(f6(hrvMaxMs))",
            "hrvMinMs=\(f6(hrvMinMs))",
            "logisticK=\(f6(logisticK))",
            "logisticZ0=\(f6(logisticZ0))",
            "maxCorrectedBeatFrac=\(f6(maxCorrectedBeatFrac))",
            "minHrvWindows=\(minHrvWindows)",
            "minNightsSeed=\(minNightsSeed)",
            "minNightsTrust=\(minNightsTrust)",
            "minStagingCoverage=\(f6(minStagingCoverage))",
            "ordinal=\(ordinal)",
            "redUpper=\(f6(redUpper))",
            "respMaxBpm=\(f6(respMaxBpm))",
            "respMinBpm=\(f6(respMinBpm))",
            "restCenter=\(f6(restCenter))",
            "restMax=\(f6(restMax))",
            "restMin=\(f6(restMin))",
            "restScale=\(f6(restScale))",
            "rhrMaxBpm=\(f6(rhrMaxBpm))",
            "rhrMinBpm=\(f6(rhrMinBpm))",
            "skinDevMaxC=\(f6(skinDevMaxC))",
            "skinDevMinC=\(f6(skinDevMinC))",
            "skinScaleC=\(f6(skinScaleC))",
            "spreadToSigma=\(f6(spreadToSigma))",
            "tanhCap=\(f6(tanhCap))",
            "versionId=\(versionId)",
            "wHrv=\(f6(wHrv))",
            "wResp=\(f6(wResp))",
            "wRest=\(f6(wRest))",
            "wRhr=\(f6(wRhr))",
            "wSkin=\(f6(wSkin))",
            "windowDays=\(windowDays)",
        ]
        return lines.joined(separator: "\n") + "\n"
    }
}

/// Explicit personal baseline state tagged with its fold domain.
public struct TermBaseline: Codable, Equatable, Sendable {
    public let mean: Double
    public let spread: Double
    public let nValid: Int
    public let nightsSinceUpdate: Int
    public let status: BaselineStatusCode
    public let domain: BaselineDomain

    public init(
        mean: Double,
        spread: Double,
        nValid: Int,
        nightsSinceUpdate: Int = 0,
        status: BaselineStatusCode,
        domain: BaselineDomain
    ) {
        self.mean = mean
        self.spread = spread
        self.nValid = nValid
        self.nightsSinceUpdate = nightsSinceUpdate
        self.status = status
        self.domain = domain
    }

    public init(_ state: BaselineState, domain: BaselineDomain) {
        self.mean = state.baseline
        self.spread = state.spread
        self.nValid = state.nValid
        self.nightsSinceUpdate = state.nightsSinceUpdate
        self.status = BaselineStatusCode(state.status)
        self.domain = domain
    }

    public var usable: Bool { status.usable }

    public var isValidContract: Bool {
        mean.isFinite && spread.isFinite && spread > 0.0 && nValid >= 0 && nightsSinceUpdate >= 0
    }

    public func sigma(constants: ChargeModelConstants = .v1) -> Double {
        max(constants.spreadToSigma * spread, 1e-9)
    }

    /// Mean in human display domain (`exp(mean)` ms for `.lnMs`, `mean` for `.linear`).
    public var displayMean: Double {
        domain == .lnMs ? exp(mean) : mean
    }

    /// Single-side +1σ width in display units (`exp(mu) * (exp(sigma) - 1)` for `.lnMs`).
    public func displayPlus1Sigma(constants: ChargeModelConstants = .v1) -> Double {
        let s = sigma(constants: constants)
        return domain == .lnMs ? exp(mean) * (exp(s) - 1.0) : s
    }
}

/// Typed physical inputs for one night's Charge evaluation.
public struct ChargeInputs: Equatable, Sendable {
    public let hrvMs: Double?
    public let rhrBpm: Double?
    public let respBpm: Double?
    public let restQuality: Double?
    public let skinTempDevC: Double?

    public let hrvBaseline: TermBaseline?
    public let rhrBaseline: TermBaseline?
    public let respBaseline: TermBaseline?
    public let skinTempBaseline: TermBaseline?

    public let respEstimated: Bool
    public let respRrCoverageFailed: Bool
    public let restUsedEfficiencyFallback: Bool

    public init(
        hrvMs: Double?,
        rhrBpm: Double?,
        respBpm: Double? = nil,
        restQuality: Double? = nil,
        skinTempDevC: Double? = nil,
        hrvBaseline: TermBaseline?,
        rhrBaseline: TermBaseline? = nil,
        respBaseline: TermBaseline? = nil,
        skinTempBaseline: TermBaseline? = nil,
        respEstimated: Bool = false,
        respRrCoverageFailed: Bool = false,
        restUsedEfficiencyFallback: Bool = false
    ) {
        self.hrvMs = hrvMs
        self.rhrBpm = rhrBpm
        self.respBpm = respBpm
        self.restQuality = restQuality
        self.skinTempDevC = skinTempDevC
        self.hrvBaseline = hrvBaseline
        self.rhrBaseline = rhrBaseline
        self.respBaseline = respBaseline
        self.skinTempBaseline = skinTempBaseline
        self.respEstimated = respEstimated
        self.respRrCoverageFailed = respRrCoverageFailed
        self.restUsedEfficiencyFallback = restUsedEfficiencyFallback
    }
}

/// Outcome of scoring one night under `ChargeModel.score`.
public struct ChargeScoreResult: Equatable, Sendable {
    public enum Status: String, Codable, Equatable, Sendable {
        case scored
        case invalidInput = "invalid_input"
        case missingHrv = "hrv_missing"
        case missingRhr = "rhr_missing"
        case hrvBaselineUnusable = "hrv_baseline_unusable"
    }

    public struct TermResult: Equatable, Sendable {
        public let id: String
        public let input: Double?
        public let quality: TermQuality
        public let rawZ: Double?
        public let saturatedZ: Double?
        public let nominalWeight: Double
        public let effectiveWeight: Double?
        public let included: Bool
        public let refusalSubreason: String?
    }

    public let status: Status
    public let scoreRaw: Double?
    public let preCapRaw: Double?
    public let displayInt: Int?
    public let band: String?
    public let compositeZ: Double?
    public let totalWeight: Double?
    public let discordancePredicate: Bool
    public let discordanceCapApplied: Bool
    public let saturationDetected: Bool
    public let terms: [TermResult]
}

/// Two-sided finite-perturbation ±1σ sensitivity for one term, in raw Charge points.
public struct ChargeTermSensitivity: Codable, Equatable, Sendable {
    public let plus1Sigma: Double?
    public let minus1Sigma: Double?
    public let plusReason: String?
    public let minusReason: String?

    public init(
        plus1Sigma: Double?,
        minus1Sigma: Double?,
        plusReason: String? = nil,
        minusReason: String? = nil
    ) {
        self.plus1Sigma = plus1Sigma
        self.minus1Sigma = minus1Sigma
        self.plusReason = plusReason
        self.minusReason = minusReason
    }
}

/// Pure, versioned Charge scorer and finite-perturbation sensitivity engine.
public enum ChargeModel {
    public static let termOrder: [String] = ["hrv", "rhr", "rest", "resp", "skin"]

    public static func saturateZ(_ z: Double, cap: Double) -> Double {
        guard cap > 0.0 else { return z }
        return cap * tanh(z / cap)
    }

    public static func logisticScore(compositeZ z: Double, k: Double, z0: Double) -> Double {
        let raw = 100.0 / (1.0 + exp(-k * (z - z0)))
        return max(0.0, min(100.0, raw))
    }

    public static func band(_ rawScore: Double, constants: ChargeModelConstants = .v1) -> String {
        if rawScore < constants.redUpper { return "red" }
        if rawScore < constants.greenLower { return "yellow" }
        return "green"
    }

    public static func roundHalfAway(_ x: Double) -> Int {
        Int(x.rounded(.toNearestOrAwayFromZero))
    }

    public static func score(
        inputs: ChargeInputs,
        constants: ChargeModelConstants = .v1
    ) -> ChargeScoreResult {
        scoreInternal(inputs: inputs, constants: constants, fixedMask: nil)
    }

    /// Two-sided finite-perturbation ±1σ sensitivity: perturbs each active input by ±1σ (or fixed
    /// model scale for Rest/Skin) in input domain while holding baselines, active term mask, and
    /// renormalization fixed, and re-evaluates `ChargeModel.score` including `tanh` and both arms
    /// of the autonomic discordance guard.
    public static func sensitivity(
        inputs: ChargeInputs,
        constants: ChargeModelConstants = .v1
    ) -> [String: ChargeTermSensitivity] {
        let base = score(inputs: inputs, constants: constants)
        guard base.status == .scored, let baseRaw = base.scoreRaw else {
            return Dictionary(uniqueKeysWithValues: termOrder.map {
                ($0, ChargeTermSensitivity(plus1Sigma: nil, minus1Sigma: nil,
                                           plusReason: "unscored", minusReason: "unscored"))
            })
        }
        return sensitivity(inputs: inputs, constants: constants, baseRaw: baseRaw,
                           activeMask: Set(base.terms.filter(\.included).map(\.id)))
    }

    static func sensitivity(inputs: ChargeInputs, constants: ChargeModelConstants,
                            baseRaw: Double, activeMask: Set<String>) -> [String: ChargeTermSensitivity] {
        var out: [String: ChargeTermSensitivity] = [:]

        for id in termOrder {
            guard activeMask.contains(id) else {
                out[id] = ChargeTermSensitivity(
                    plus1Sigma: nil, minus1Sigma: nil,
                    plusReason: "term_omitted", minusReason: "term_omitted"
                )
                continue
            }

            func evalDelta(_ perturbed: ChargeInputs?, inDomain: Bool) -> (Double?, String?) {
                guard inDomain, let p = perturbed else { return (nil, "outside_domain") }
                let r = scoreInternal(inputs: p, constants: constants, fixedMask: activeMask)
                guard r.status == .scored, let raw = r.scoreRaw, raw.isFinite else {
                    return (nil, "outside_domain")
                }
                return (raw - baseRaw, nil)
            }

            switch id {
            case "hrv":
                guard let hrv = inputs.hrvMs, let hb = inputs.hrvBaseline else {
                    out["hrv"] = ChargeTermSensitivity(plus1Sigma: nil, minus1Sigma: nil,
                                                       plusReason: "term_omitted", minusReason: "term_omitted")
                    continue
                }
                let sigma = hb.sigma(constants: constants)
                let plusVal = hb.domain == .lnMs ? hrv * exp(sigma) : hrv + sigma
                let minusVal = hb.domain == .lnMs ? hrv * exp(-sigma) : hrv - sigma
                let plusOk = plusVal.isFinite && plusVal >= constants.hrvMinMs && plusVal <= constants.hrvMaxMs
                let minusOk = minusVal.isFinite && minusVal >= constants.hrvMinMs && minusVal <= constants.hrvMaxMs
                let (pDelta, pReason) = evalDelta(withHrv(inputs, plusVal), inDomain: plusOk)
                let (mDelta, mReason) = evalDelta(withHrv(inputs, minusVal), inDomain: minusOk)
                out["hrv"] = ChargeTermSensitivity(plus1Sigma: pDelta, minus1Sigma: mDelta,
                                                   plusReason: pReason, minusReason: mReason)

            case "rhr":
                guard let rhr = inputs.rhrBpm, let rb = inputs.rhrBaseline else {
                    out["rhr"] = ChargeTermSensitivity(plus1Sigma: nil, minus1Sigma: nil,
                                                       plusReason: "term_omitted", minusReason: "term_omitted")
                    continue
                }
                let sigma = rb.sigma(constants: constants)
                let plusVal = rhr + sigma
                let minusVal = rhr - sigma
                let plusOk = plusVal.isFinite && plusVal >= constants.rhrMinBpm && plusVal <= constants.rhrMaxBpm
                let minusOk = minusVal.isFinite && minusVal >= constants.rhrMinBpm && minusVal <= constants.rhrMaxBpm
                let (pDelta, pReason) = evalDelta(withRhr(inputs, plusVal), inDomain: plusOk)
                let (mDelta, mReason) = evalDelta(withRhr(inputs, minusVal), inDomain: minusOk)
                out["rhr"] = ChargeTermSensitivity(plus1Sigma: pDelta, minus1Sigma: mDelta,
                                                   plusReason: pReason, minusReason: mReason)

            case "rest":
                guard let rest = inputs.restQuality else {
                    out["rest"] = ChargeTermSensitivity(plus1Sigma: nil, minus1Sigma: nil,
                                                        plusReason: "term_omitted", minusReason: "term_omitted")
                    continue
                }
                let plusVal = rest + constants.restScale
                let minusVal = rest - constants.restScale
                let plusOk = plusVal.isFinite && plusVal >= constants.restMin && plusVal <= constants.restMax
                let minusOk = minusVal.isFinite && minusVal >= constants.restMin && minusVal <= constants.restMax
                let (pDelta, pReason) = evalDelta(withRest(inputs, plusVal), inDomain: plusOk)
                let (mDelta, mReason) = evalDelta(withRest(inputs, minusVal), inDomain: minusOk)
                out["rest"] = ChargeTermSensitivity(plus1Sigma: pDelta, minus1Sigma: mDelta,
                                                    plusReason: pReason, minusReason: mReason)

            case "resp":
                guard let resp = inputs.respBpm, let rb = inputs.respBaseline else {
                    out["resp"] = ChargeTermSensitivity(plus1Sigma: nil, minus1Sigma: nil,
                                                        plusReason: "term_omitted", minusReason: "term_omitted")
                    continue
                }
                let sigma = rb.sigma(constants: constants)
                let plusVal = resp + sigma
                let minusVal = resp - sigma
                let plusOk = plusVal.isFinite && plusVal >= constants.respMinBpm && plusVal <= constants.respMaxBpm
                let minusOk = minusVal.isFinite && minusVal >= constants.respMinBpm && minusVal <= constants.respMaxBpm
                let (pDelta, pReason) = evalDelta(withResp(inputs, plusVal), inDomain: plusOk)
                let (mDelta, mReason) = evalDelta(withResp(inputs, minusVal), inDomain: minusOk)
                out["resp"] = ChargeTermSensitivity(plus1Sigma: pDelta, minus1Sigma: mDelta,
                                                    plusReason: pReason, minusReason: mReason)

            case "skin":
                guard let dev = inputs.skinTempDevC else {
                    out["skin"] = ChargeTermSensitivity(plus1Sigma: nil, minus1Sigma: nil,
                                                        plusReason: "term_omitted", minusReason: "term_omitted")
                    continue
                }
                let plusVal = dev + constants.skinScaleC
                let minusVal = dev - constants.skinScaleC
                let plusOk = plusVal.isFinite && plusVal >= constants.skinDevMinC && plusVal <= constants.skinDevMaxC
                let minusOk = minusVal.isFinite && minusVal >= constants.skinDevMinC && minusVal <= constants.skinDevMaxC
                let (pDelta, pReason) = evalDelta(withSkin(inputs, plusVal), inDomain: plusOk)
                let (mDelta, mReason) = evalDelta(withSkin(inputs, minusVal), inDomain: minusOk)
                out["skin"] = ChargeTermSensitivity(plus1Sigma: pDelta, minus1Sigma: mDelta,
                                                    plusReason: pReason, minusReason: mReason)

            default:
                break
            }
        }
        return out
    }

    private static func scoreInternal(
        inputs: ChargeInputs,
        constants: ChargeModelConstants,
        fixedMask: Set<String>?
    ) -> ChargeScoreResult {
        // 1. Validate required present inputs (non-finite / out-of-range -> invalidInput, never NaN/trap).
        if let h = inputs.hrvMs {
            if !h.isFinite || h < constants.hrvMinMs || h > constants.hrvMaxMs {
                return unscored(.invalidInput, inputs: inputs, constants: constants)
            }
        }
        if let r = inputs.rhrBpm {
            if !r.isFinite || r < constants.rhrMinBpm || r > constants.rhrMaxBpm {
                return unscored(.invalidInput, inputs: inputs, constants: constants)
            }
        }
        if let hb = inputs.hrvBaseline, !hb.isValidContract {
            return unscored(.invalidInput, inputs: inputs, constants: constants)
        }

        // 2. Presence and HRV baseline usability gates.
        guard let hrvMs = inputs.hrvMs else {
            return unscored(.missingHrv, inputs: inputs, constants: constants)
        }
        guard let rhrBpm = inputs.rhrBpm else {
            return unscored(.missingRhr, inputs: inputs, constants: constants)
        }
        guard let hrvBase = inputs.hrvBaseline, hrvBase.usable else {
            return unscored(.hrvBaselineUnusable, inputs: inputs, constants: constants)
        }

        // 3. Evaluate all 5 terms with explicit domain tagging and optional-term omission.
        let hrvObs = hrvBase.domain == .lnMs ? log(hrvMs) : hrvMs
        let rawHrvZ = (hrvObs - hrvBase.mean) / hrvBase.sigma(constants: constants)
        guard rawHrvZ.isFinite else { return unscored(.invalidInput, inputs: inputs, constants: constants) }
        let satHrvZ = saturateZ(rawHrvZ, cap: constants.tanhCap)

        // RHR (baseline optional)
        var rawRhrZ: Double? = nil
        var satRhrZ: Double? = nil
        let rhrQuality: TermQuality
        var rhrSubreason: String? = nil
        let allowRhr = fixedMask == nil || fixedMask!.contains("rhr")
        if allowRhr, let rb = inputs.rhrBaseline {
            if !rb.isValidContract || rb.domain != .linear {
                rhrQuality = .refused
                rhrSubreason = "invalid_baseline"
            } else if !rb.usable {
                rhrQuality = .noBaseline
            } else {
                let z = (rb.mean - rhrBpm) / rb.sigma(constants: constants)
                rawRhrZ = z.isFinite ? z : nil
                satRhrZ = rawRhrZ.map { saturateZ($0, cap: constants.tanhCap) }
                rhrQuality = z.isFinite ? .measured : .refused
                if !z.isFinite { rhrSubreason = "invalid_baseline" }
            }
        } else {
            rhrQuality = .noBaseline
        }

        // Rest quality (optional, fixed center/scale)
        var rawRestZ: Double? = nil
        var satRestZ: Double? = nil
        let restQualityCode: TermQuality
        var restSubreason: String? = nil
        let allowRest = fixedMask == nil || fixedMask!.contains("rest")
        if !allowRest || inputs.restQuality == nil {
            restQualityCode = .absent
        } else if let sp = inputs.restQuality {
            if !sp.isFinite || sp < constants.restMin || sp > constants.restMax {
                restQualityCode = .refused
                restSubreason = "out_of_bounds"
            } else {
                let z = (sp - constants.restCenter) / constants.restScale
                rawRestZ = z
                satRestZ = saturateZ(z, cap: constants.tanhCap)
                restQualityCode = .estimatedStages
            }
        } else {
            restQualityCode = .absent
        }

        // Respiration (optional, personal baseline, physical bounds + RR coverage gate)
        var rawRespZ: Double? = nil
        var satRespZ: Double? = nil
        let respQualityCode: TermQuality
        var respSubreason: String? = nil
        let allowResp = fixedMask == nil || fixedMask!.contains("resp")
        if !allowResp || inputs.respBpm == nil {
            respQualityCode = .absent
        } else if let r = inputs.respBpm {
            if !r.isFinite || r < constants.respMinBpm || r > constants.respMaxBpm {
                respQualityCode = .refused
                respSubreason = "out_of_bounds"
            } else if inputs.respRrCoverageFailed {
                respQualityCode = .refused
                respSubreason = "rr_coverage_failed"
            } else if let rb = inputs.respBaseline {
                if !rb.isValidContract || rb.domain != .linear {
                    respQualityCode = .refused
                    respSubreason = "invalid_baseline"
                } else if !rb.usable {
                    respQualityCode = .noBaseline
                } else {
                    let z = (rb.mean - r) / rb.sigma(constants: constants)
                    rawRespZ = z.isFinite ? z : nil
                    satRespZ = rawRespZ.map { saturateZ($0, cap: constants.tanhCap) }
                    respQualityCode = z.isFinite ? (inputs.respEstimated ? .estimatedRr : .measured) : .refused
                    if !z.isFinite { respSubreason = "invalid_baseline" }
                }
            } else {
                respQualityCode = .noBaseline
            }
        } else {
            respQualityCode = .absent
        }

        // Skin temperature deviation (optional, symmetric penalty)
        var rawSkinZ: Double? = nil
        var satSkinZ: Double? = nil
        let skinQualityCode: TermQuality
        var skinSubreason: String? = nil
        let allowSkin = fixedMask == nil || fixedMask!.contains("skin")
        if !allowSkin || inputs.skinTempDevC == nil {
            skinQualityCode = .absent
        } else if let dev = inputs.skinTempDevC {
            if !dev.isFinite || dev < constants.skinDevMinC || dev > constants.skinDevMaxC {
                skinQualityCode = .refused
                skinSubreason = "out_of_bounds"
            } else {
                let z = -abs(dev) / constants.skinScaleC
                rawSkinZ = z
                satSkinZ = saturateZ(z, cap: constants.tanhCap)
                skinQualityCode = .measured
            }
        } else {
            skinQualityCode = .absent
        }

        // 4. Weight renormalization over included terms (canonical Swift Phase B order).
        var weightedSum = satHrvZ * constants.wHrv
        var totalWeight = constants.wHrv
        if let z = satRhrZ { weightedSum += z * constants.wRhr; totalWeight += constants.wRhr }
        if let z = satRespZ { weightedSum += z * constants.wResp; totalWeight += constants.wResp }
        if let z = satRestZ { weightedSum += z * constants.wRest; totalWeight += constants.wRest }
        if let z = satSkinZ { weightedSum += z * constants.wSkin; totalWeight += constants.wSkin }

        let compositeZ = weightedSum / totalWeight
        let preCapRaw = logisticScore(compositeZ: compositeZ, k: constants.logisticK, z0: constants.logisticZ0)

        // Autonomic Discordance Guard on raw (pre-saturation) z-scores
        let discordancePred = (rawRhrZ != nil && rawRhrZ! <= constants.discordanceRhrZ && rawHrvZ > constants.discordanceHrvZ)
        let scoreRaw = discordancePred ? min(preCapRaw, constants.discordanceCap) : preCapRaw
        let discordanceApplied = discordancePred && preCapRaw > constants.discordanceCap

        // Parasympathetic saturation diagnostic (instrument-only, never applied)
        let satDetected = RecoveryScorer.parasympatheticSaturation(hrvZ: rawHrvZ, rhrZ: rawRhrZ).active

        let termResults: [ChargeScoreResult.TermResult] = [
            .init(id: "hrv", input: hrvMs, quality: .measured, rawZ: rawHrvZ, saturatedZ: satHrvZ,
                  nominalWeight: constants.wHrv, effectiveWeight: constants.wHrv / totalWeight,
                  included: true, refusalSubreason: nil),
            .init(id: "rhr", input: rhrBpm, quality: rhrQuality, rawZ: rawRhrZ, saturatedZ: satRhrZ,
                  nominalWeight: constants.wRhr,
                  effectiveWeight: satRhrZ != nil ? constants.wRhr / totalWeight : nil,
                  included: satRhrZ != nil, refusalSubreason: rhrSubreason),
            .init(id: "rest", input: inputs.restQuality.flatMap { $0.isFinite ? $0 : nil }, quality: restQualityCode, rawZ: rawRestZ, saturatedZ: satRestZ,
                  nominalWeight: constants.wRest,
                  effectiveWeight: satRestZ != nil ? constants.wRest / totalWeight : nil,
                  included: satRestZ != nil, refusalSubreason: restSubreason),
            .init(id: "resp", input: inputs.respBpm.flatMap { $0.isFinite ? $0 : nil }, quality: respQualityCode, rawZ: rawRespZ, saturatedZ: satRespZ,
                  nominalWeight: constants.wResp,
                  effectiveWeight: satRespZ != nil ? constants.wResp / totalWeight : nil,
                  included: satRespZ != nil, refusalSubreason: respSubreason),
            .init(id: "skin", input: inputs.skinTempDevC.flatMap { $0.isFinite ? $0 : nil }, quality: skinQualityCode, rawZ: rawSkinZ, saturatedZ: satSkinZ,
                  nominalWeight: constants.wSkin,
                  effectiveWeight: satSkinZ != nil ? constants.wSkin / totalWeight : nil,
                  included: satSkinZ != nil, refusalSubreason: skinSubreason),
        ]

        return ChargeScoreResult(
            status: .scored,
            scoreRaw: scoreRaw,
            preCapRaw: preCapRaw,
            displayInt: roundHalfAway(scoreRaw),
            band: band(scoreRaw, constants: constants),
            compositeZ: compositeZ,
            totalWeight: totalWeight,
            discordancePredicate: discordancePred,
            discordanceCapApplied: discordanceApplied,
            saturationDetected: satDetected,
            terms: termResults
        )
    }

    private static func unscored(
        _ status: ChargeScoreResult.Status,
        inputs: ChargeInputs,
        constants: ChargeModelConstants
    ) -> ChargeScoreResult {
        func finiteOrNil(_ x: Double?) -> Double? {
            guard let x, x.isFinite else { return nil }
            return x
        }
        let hrvQ: TermQuality = {
            guard let h = inputs.hrvMs else { return .absent }
            if !h.isFinite || h < constants.hrvMinMs || h > constants.hrvMaxMs { return .refused }
            if let hb = inputs.hrvBaseline {
                if !hb.isValidContract { return .refused }
                return hb.usable ? .measured : .noBaseline
            }
            return .noBaseline
        }()
        let rhrQ: TermQuality = {
            guard let r = inputs.rhrBpm else { return .absent }
            if !r.isFinite || r < constants.rhrMinBpm || r > constants.rhrMaxBpm { return .refused }
            if let rb = inputs.rhrBaseline, rb.isValidContract, rb.usable { return .measured }
            return .noBaseline
        }()
        let restQ: TermQuality = {
            guard let sp = inputs.restQuality else { return .absent }
            if !sp.isFinite || sp < constants.restMin || sp > constants.restMax { return .refused }
            return .estimatedStages
        }()
        let respQ: TermQuality = {
            guard let r = inputs.respBpm else { return .absent }
            if !r.isFinite || r < constants.respMinBpm || r > constants.respMaxBpm || inputs.respRrCoverageFailed {
                return .refused
            }
            if let rb = inputs.respBaseline, rb.isValidContract, rb.usable {
                return inputs.respEstimated ? .estimatedRr : .measured
            }
            return .noBaseline
        }()
        let skinQ: TermQuality = {
            guard let d = inputs.skinTempDevC else { return .absent }
            if !d.isFinite || d < constants.skinDevMinC || d > constants.skinDevMaxC { return .refused }
            return .measured
        }()
        let terms: [ChargeScoreResult.TermResult] = [
            .init(id: "hrv", input: finiteOrNil(inputs.hrvMs), quality: hrvQ, rawZ: nil, saturatedZ: nil,
                  nominalWeight: constants.wHrv, effectiveWeight: nil, included: false, refusalSubreason: nil),
            .init(id: "rhr", input: finiteOrNil(inputs.rhrBpm), quality: rhrQ, rawZ: nil, saturatedZ: nil,
                  nominalWeight: constants.wRhr, effectiveWeight: nil, included: false, refusalSubreason: nil),
            .init(id: "rest", input: finiteOrNil(inputs.restQuality), quality: restQ, rawZ: nil, saturatedZ: nil,
                  nominalWeight: constants.wRest, effectiveWeight: nil, included: false, refusalSubreason: nil),
            .init(id: "resp", input: finiteOrNil(inputs.respBpm), quality: respQ, rawZ: nil, saturatedZ: nil,
                  nominalWeight: constants.wResp, effectiveWeight: nil, included: false, refusalSubreason: nil),
            .init(id: "skin", input: finiteOrNil(inputs.skinTempDevC), quality: skinQ, rawZ: nil, saturatedZ: nil,
                  nominalWeight: constants.wSkin, effectiveWeight: nil, included: false, refusalSubreason: nil),
        ]
        return ChargeScoreResult(
            status: status,
            scoreRaw: nil,
            preCapRaw: nil,
            displayInt: nil,
            band: nil,
            compositeZ: nil,
            totalWeight: nil,
            discordancePredicate: false,
            discordanceCapApplied: false,
            saturationDetected: false,
            terms: terms
        )
    }

    private static func withHrv(_ i: ChargeInputs, _ v: Double) -> ChargeInputs {
        ChargeInputs(hrvMs: v, rhrBpm: i.rhrBpm, respBpm: i.respBpm, restQuality: i.restQuality,
                     skinTempDevC: i.skinTempDevC, hrvBaseline: i.hrvBaseline, rhrBaseline: i.rhrBaseline,
                     respBaseline: i.respBaseline, skinTempBaseline: i.skinTempBaseline,
                     respEstimated: i.respEstimated, respRrCoverageFailed: i.respRrCoverageFailed,
                     restUsedEfficiencyFallback: i.restUsedEfficiencyFallback)
    }

    private static func withRhr(_ i: ChargeInputs, _ v: Double) -> ChargeInputs {
        ChargeInputs(hrvMs: i.hrvMs, rhrBpm: v, respBpm: i.respBpm, restQuality: i.restQuality,
                     skinTempDevC: i.skinTempDevC, hrvBaseline: i.hrvBaseline, rhrBaseline: i.rhrBaseline,
                     respBaseline: i.respBaseline, skinTempBaseline: i.skinTempBaseline,
                     respEstimated: i.respEstimated, respRrCoverageFailed: i.respRrCoverageFailed,
                     restUsedEfficiencyFallback: i.restUsedEfficiencyFallback)
    }

    private static func withRest(_ i: ChargeInputs, _ v: Double) -> ChargeInputs {
        ChargeInputs(hrvMs: i.hrvMs, rhrBpm: i.rhrBpm, respBpm: i.respBpm, restQuality: v,
                     skinTempDevC: i.skinTempDevC, hrvBaseline: i.hrvBaseline, rhrBaseline: i.rhrBaseline,
                     respBaseline: i.respBaseline, skinTempBaseline: i.skinTempBaseline,
                     respEstimated: i.respEstimated, respRrCoverageFailed: i.respRrCoverageFailed,
                     restUsedEfficiencyFallback: i.restUsedEfficiencyFallback)
    }

    private static func withResp(_ i: ChargeInputs, _ v: Double) -> ChargeInputs {
        ChargeInputs(hrvMs: i.hrvMs, rhrBpm: i.rhrBpm, respBpm: v, restQuality: i.restQuality,
                     skinTempDevC: i.skinTempDevC, hrvBaseline: i.hrvBaseline, rhrBaseline: i.rhrBaseline,
                     respBaseline: i.respBaseline, skinTempBaseline: i.skinTempBaseline,
                     respEstimated: i.respEstimated, respRrCoverageFailed: i.respRrCoverageFailed,
                     restUsedEfficiencyFallback: i.restUsedEfficiencyFallback)
    }

    private static func withSkin(_ i: ChargeInputs, _ v: Double) -> ChargeInputs {
        ChargeInputs(hrvMs: i.hrvMs, rhrBpm: i.rhrBpm, respBpm: i.respBpm, restQuality: i.restQuality,
                     skinTempDevC: v, hrvBaseline: i.hrvBaseline, rhrBaseline: i.rhrBaseline,
                     respBaseline: i.respBaseline, skinTempBaseline: i.skinTempBaseline,
                     respEstimated: i.respEstimated, respRrCoverageFailed: i.respRrCoverageFailed,
                     restUsedEfficiencyFallback: i.restUsedEfficiencyFallback)
    }
}

/// Pure FIPS 180-4 SHA-256 implementation (zero platform crypto imports; works on macOS, Linux, Android NDK).
public enum ChargeModelHash {
    private static let k: [UInt32] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    ]

    public static func sha256Hex(_ text: String) -> String {
        var bytes = Array(text.utf8)
        let bitLen = UInt64(bytes.count) &* 8
        bytes.append(0x80)
        while bytes.count % 64 != 56 {
            bytes.append(0x00)
        }
        for shift in stride(from: 56, through: 0, by: -8) {
            bytes.append(UInt8((bitLen >> shift) & 0xff))
        }

        var h0: UInt32 = 0x6a09e667
        var h1: UInt32 = 0xbb67ae85
        var h2: UInt32 = 0x3c6ef372
        var h3: UInt32 = 0xa54ff53a
        var h4: UInt32 = 0x510e527f
        var h5: UInt32 = 0x9b05688c
        var h6: UInt32 = 0x1f83d9ab
        var h7: UInt32 = 0x5be0cd19

        @inline(__always) func rotr(_ x: UInt32, _ n: UInt32) -> UInt32 {
            (x >> n) | (x << (32 - n))
        }

        var w = [UInt32](repeating: 0, count: 64)
        for chunkStart in stride(from: 0, to: bytes.count, by: 64) {
            for i in 0..<16 {
                let j = chunkStart + i * 4
                w[i] = (UInt32(bytes[j]) << 24) | (UInt32(bytes[j + 1]) << 16)
                    | (UInt32(bytes[j + 2]) << 8) | UInt32(bytes[j + 3])
            }
            for i in 16..<64 {
                let s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3)
                let s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10)
                w[i] = w[i - 16] &+ s0 &+ w[i - 7] &+ s1
            }

            var a = h0, b = h1, c = h2, d = h3, e = h4, f = h5, g = h6, h = h7
            for i in 0..<64 {
                let s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)
                let ch = (e & f) ^ ((~e) & g)
                let temp1 = h &+ s1 &+ ch &+ k[i] &+ w[i]
                let s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)
                let maj = (a & b) ^ (a & c) ^ (b & c)
                let temp2 = s0 &+ maj

                h = g
                g = f
                f = e
                e = d &+ temp1
                d = c
                c = b
                b = a
                a = temp1 &+ temp2
            }

            h0 = h0 &+ a
            h1 = h1 &+ b
            h2 = h2 &+ c
            h3 = h3 &+ d
            h4 = h4 &+ e
            h5 = h5 &+ f
            h6 = h6 &+ g
            h7 = h7 &+ h
        }

        let digest = [h0, h1, h2, h3, h4, h5, h6, h7]
        let hexChars: [Character] = Array("0123456789abcdef")
        var out = String()
        out.reserveCapacity(64)
        for word in digest {
            for shift in stride(from: 28, through: 0, by: -4) {
                out.append(hexChars[Int((word >> shift) & 0xf)])
            }
        }
        return out
    }
}
