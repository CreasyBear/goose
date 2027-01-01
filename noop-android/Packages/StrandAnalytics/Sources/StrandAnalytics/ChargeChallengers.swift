import Foundation

// ChargeChallengers.swift — Isolated shadow challengers for Charge evaluation (W5.4, #68).
//
// Strictly shadow-only: never modifies headline `dailyMetric.recovery`.
// Pure, deterministic, zero-lookahead over calendar windows `[D-W, D)`.
// Kotlin twin: `com.noop.analytics.ChargeChallengers`.

/// One historical night's input for shadow challengers.
package struct ChallengerNightInput: Equatable, Sendable {
    package let day: String
    package let hrvMs: Double?
    package let rhrBpm: Double?
    package let respBpm: Double?
    package let isFever: Bool

    package init(
        day: String,
        hrvMs: Double? = nil,
        rhrBpm: Double? = nil,
        respBpm: Double? = nil,
        isFever: Bool = false
    ) {
        self.day = day
        self.hrvMs = hrvMs
        self.rhrBpm = rhrBpm
        self.respBpm = respBpm
        self.isFever = isFever
    }
}

/// Today's physical readings for Challenger B (`madDeadzone`).
package struct ChallengerTodayInput: Equatable, Sendable {
    package let hrvMs: Double?
    package let rhrBpm: Double?
    package let respBpm: Double?
    package let restQuality: Double?
    package let skinTempDevC: Double?

    package init(
        hrvMs: Double? = nil,
        rhrBpm: Double? = nil,
        respBpm: Double? = nil,
        restQuality: Double? = nil,
        skinTempDevC: Double? = nil
    ) {
        self.hrvMs = hrvMs
        self.rhrBpm = rhrBpm
        self.respBpm = respBpm
        self.restQuality = restQuality
        self.skinTempDevC = skinTempDevC
    }
}

/// Band classification for Challenger A (`lnRmssd7v60`).
package enum ChallengerBand: Int, Codable, Equatable, Sendable {
    case below = -1
    case within = 0
    case above = 1

    package var wire: String {
        switch self {
        case .below: return "below"
        case .within: return "within"
        case .above: return "above"
        }
    }
}

/// Result of Challenger A: strictly prior 7-day vs 60-day `ln(RMSSD)` SWC band.
package struct LnRmssd7v60Result: Codable, Equatable, Sendable {
    package let available: Bool
    package let reason: String?
    let n7: Int
    let n60: Int
    let m7: Double?
    let m60: Double?
    let sd60: Double?
    let lowerEdge: Double?
    let upperEdge: Double?
    package let z: Double?
    package let band: ChallengerBand?

    var displayM7Ms: Double? { m7.map(exp) }
    var displayLowerMs: Double? { lowerEdge.map(exp) }
    var displayUpperMs: Double? { upperEdge.map(exp) }

    package var summary: ChargeChallengerSummary.LnRmssd7v60? {
        guard available, let z, let band, let m7, let m60, let sd60 else { return nil }
        return ChargeChallengerSummary.LnRmssd7v60(
            z: z, band: band.wire, bandCode: band.rawValue, n7: n7, n60: n60, m7: m7, m60: m60, sd60: sd60
        )
    }
}

/// Result of Challenger B: strictly prior 60-day median/MAD + continuous dead-zone composite.
package struct MadDeadzoneResult: Codable, Equatable, Sendable {
    package let available: Bool
    package let reason: String?
    let nHrv: Int
    let nRhr: Int
    let nResp: Int
    let hrvMedian: Double?
    let hrvMad: Double?
    let hrvSigma: Double?
    let rawHrvZ: Double?
    let dzHrvZ: Double?
    package let compositeZ: Double?
    let shadowScore: Double?
    package let displayInt: Int?
    package let band: String?
    let discordanceCapApplied: Bool

    package var summary: ChargeChallengerSummary.MadDeadzone? {
        guard available, let compositeZ, let shadowScore else { return nil }
        return ChargeChallengerSummary.MadDeadzone(
            z: compositeZ, shadowScore: shadowScore, nHrv: nHrv, nRhr: nRhr, nResp: nResp
        )
    }
}

package enum ChargeChallengers {
    // Challenger A constants
    static let aShortWindowDays: Int = 7
    package static let aLongWindowDays: Int = 60
    static let aMinN7: Int = 4
    static let aMinN60: Int = 14
    static let aSdFloorLn: Double = 0.08
    static let aSwcK: Double = 0.5

    // Challenger B constants
    static let bWindowDays: Int = 60
    static let bMinN: Int = 14
    static let bMadToSigma: Double = 1.4826
    static let bFloorHrvLn: Double = 0.12
    static let bFloorRhrBpm: Double = 2.0
    static let bFloorRespBpm: Double = 0.6
    static let bDeadZoneWidth: Double = 0.25

    /// Continuous dead-zone shrink: `dz(z) = sign(z) * max(|z| - width, 0)` (exact 0 on `[-width, +width]`).
    static func deadZone(_ z: Double, width: Double = bDeadZoneWidth) -> Double {
        let mag = abs(z) - width
        if mag <= 0.0 { return 0.0 }
        return z > 0.0 ? mag : -mag
    }

    /// Exact median (average of two middle elements for even counts). Caller supplies non-empty array.
    static func median(_ values: [Double]) -> Double {
        let s = values.sorted()
        let n = s.count
        precondition(n > 0)
        if n % 2 == 1 {
            return s[n / 2]
        }
        return 0.5 * (s[n / 2 - 1] + s[n / 2])
    }

    /// Robust median/MAD scale: `sigma = max(1.4826 * median(|x - m|), floor)`.
    static func medianMadSigma(_ values: [Double], floor: Double) -> (median: Double, mad: Double, sigma: Double) {
        let m = median(values)
        let absDevs = values.map { abs($0 - m) }
        let mad = median(absDevs)
        let sigma = max(bMadToSigma * mad, floor)
        return (m, mad, sigma)
    }

    /// Challenger A: strictly prior calendar windows `[D-7, D)` and `[D-60, D)` over non-fever own RMSSD.
    package static func lnRmssd7v60(
        day: String,
        priorNights: [ChallengerNightInput],
        constants: ChargeModelConstants = .v1
    ) -> LnRmssd7v60Result {
        guard let targetDayNum = ChargeProvenanceKeys.isoEpochDay(day) else {
            return LnRmssd7v60Result(available: false, reason: "invalid_day", n7: 0, n60: 0,
                                     m7: nil, m60: nil, sd60: nil, lowerEdge: nil, upperEdge: nil,
                                     z: nil, band: nil)
        }

        // Deduplicate by civil day (last wins for identical day key) and admit `[D-60, D)` samples through `Baselines.foldHistory`.
        var byDayNum: [Int: ChallengerNightInput] = [:]
        for n in priorNights {
            guard let d = ChargeProvenanceKeys.isoEpochDay(n.day) else { continue }
            if d >= targetDayNum - aLongWindowDays && d < targetDayNum {
                byDayNum[d] = n
            }
        }

        let hrvAdmissionCfg = MetricCfg(
            minVal: constants.hrvMinMs,
            maxVal: constants.hrvMaxMs,
            floorSpread: Baselines.hrvCfg.floorSpread,
            halfLifeB: Baselines.hrvCfg.halfLifeB,
            halfLifeS: Baselines.hrvCfg.halfLifeS
        )
        let sortedDays = byDayNum.keys.sorted()
        let feverDays = Set(sortedDays.compactMap { d -> String? in
            guard let n = byDayNum[d], n.isFever else { return nil }
            return ChargeProvenanceKeys.isoDay(fromEpochDay: d)
        })
        let entries = sortedDays.map { d -> (day: String, value: Double?) in
            let n = byDayNum[d]!
            return (day: ChargeProvenanceKeys.isoDay(fromEpochDay: d), value: n.hrvMs)
        }
        let admitted = Baselines.admitDatedSamples(
            entries,
            through: day,
            cfg: hrvAdmissionCfg,
            leavingOut: feverDays,
            minimumCount: aMinN60,
            baselineEpoch: 0,
            rejectHardOutliers: false
        )

        var w7: [Double] = []
        var w60: [Double] = []
        for sample in admitted.samples {
            let lnVal = log(sample.value)
            w60.append(lnVal)
            if let d = ChargeProvenanceKeys.isoEpochDay(sample.day), d >= targetDayNum - aShortWindowDays {
                w7.append(lnVal)
            }
        }

        let n7 = w7.count
        let n60 = w60.count
        guard admitted.missingReason == nil, n7 >= aMinN7 && n60 >= aMinN60 else {
            return LnRmssd7v60Result(available: false, reason: "shadow_insufficient_history",
                                     n7: n7, n60: n60, m7: nil, m60: nil, sd60: nil,
                                     lowerEdge: nil, upperEdge: nil, z: nil, band: nil)
        }

        let m7 = w7.reduce(0.0, +) / Double(n7)
        let m60 = w60.reduce(0.0, +) / Double(n60)
        let sumSq = w60.reduce(0.0) { $0 + ($1 - m60) * ($1 - m60) }
        let sampleSd = sqrt(sumSq / Double(n60 - 1))
        let sd60 = max(aSdFloorLn, sampleSd)
        let lowerEdge = m60 - aSwcK * sd60
        let upperEdge = m60 + aSwcK * sd60

        let band: ChallengerBand
        if m7 > upperEdge {
            band = .above
        } else if m7 < lowerEdge {
            band = .below
        } else {
            band = .within
        }
        let z = (m7 - m60) / sd60

        return LnRmssd7v60Result(
            available: true,
            reason: nil,
            n7: n7,
            n60: n60,
            m7: m7,
            m60: m60,
            sd60: sd60,
            lowerEdge: lowerEdge,
            upperEdge: upperEdge,
            z: z,
            band: band
        )
    }

    /// Challenger B: strictly prior `[D-60, D)` median/MAD standardization with continuous dead zone (`0.25σ`),
    /// canonical `T(z)` once, canonical weights/renorm/v1 logistic, and pre-dead-zone discordance guard.
    package static func madDeadzone(
        day: String,
        priorNights: [ChallengerNightInput],
        today: ChallengerTodayInput,
        constants: ChargeModelConstants = .v1
    ) -> MadDeadzoneResult {
        guard let targetDayNum = ChargeProvenanceKeys.isoEpochDay(day) else {
            return unavailableB(reason: "invalid_day", nHrv: 0, nRhr: 0, nResp: 0)
        }

        var byDayNum: [Int: ChallengerNightInput] = [:]
        for n in priorNights {
            guard let d = ChargeProvenanceKeys.isoEpochDay(n.day) else { continue }
            if d >= targetDayNum - bWindowDays && d < targetDayNum {
                byDayNum[d] = n
            }
        }

        var hrvLnVals: [Double] = []
        var rhrVals: [Double] = []
        var respVals: [Double] = []

        for d in byDayNum.keys.sorted() {
            let n = byDayNum[d]!
            guard !n.isFever else { continue }
            if let h = n.hrvMs, h.isFinite, h >= constants.hrvMinMs && h <= constants.hrvMaxMs {
                hrvLnVals.append(log(h))
            }
            if let r = n.rhrBpm, r.isFinite, r >= constants.rhrMinBpm && r <= constants.rhrMaxBpm {
                rhrVals.append(r)
            }
            if let resp = n.respBpm, resp.isFinite, resp >= constants.respMinBpm && resp <= constants.respMaxBpm {
                respVals.append(resp)
            }
        }

        let nHrv = hrvLnVals.count
        let nRhr = rhrVals.count
        let nResp = respVals.count

        // Required today inputs (HRV + RHR) and HRV baseline support (>= 14)
        guard let todayHrv = today.hrvMs, todayHrv.isFinite,
              todayHrv >= constants.hrvMinMs && todayHrv <= constants.hrvMaxMs,
              let todayRhr = today.rhrBpm, todayRhr.isFinite,
              todayRhr >= constants.rhrMinBpm && todayRhr <= constants.rhrMaxBpm else {
            return unavailableB(reason: "invalid_or_missing_input", nHrv: nHrv, nRhr: nRhr, nResp: nResp)
        }
        guard nHrv >= bMinN else {
            return unavailableB(reason: "shadow_insufficient_history", nHrv: nHrv, nRhr: nRhr, nResp: nResp)
        }

        let hrvStats = medianMadSigma(hrvLnVals, floor: bFloorHrvLn)
        let rawHrvZ = (log(todayHrv) - hrvStats.median) / hrvStats.sigma
        let dzHrvZ = deadZone(rawHrvZ)
        let satHrvZ = ChargeModel.saturateZ(dzHrvZ, cap: constants.tanhCap)

        var weightedSum = satHrvZ * constants.wHrv
        var totalWeight = constants.wHrv

        // Optional RHR baseline (participates iff nRhr >= 14)
        var rawRhrZ: Double? = nil
        if nRhr >= bMinN {
            let rhrStats = medianMadSigma(rhrVals, floor: bFloorRhrBpm)
            let rz = (rhrStats.median - todayRhr) / rhrStats.sigma
            rawRhrZ = rz
            let satRz = ChargeModel.saturateZ(deadZone(rz), cap: constants.tanhCap)
            weightedSum += satRz * constants.wRhr
            totalWeight += constants.wRhr
        }

        // Optional Resp baseline (participates iff nResp >= 14 and today resp valid)
        if nResp >= bMinN, let todayResp = today.respBpm, todayResp.isFinite,
           todayResp >= constants.respMinBpm && todayResp <= constants.respMaxBpm {
            let respStats = medianMadSigma(respVals, floor: bFloorRespBpm)
            let rz = (respStats.median - todayResp) / respStats.sigma
            let satRz = ChargeModel.saturateZ(deadZone(rz), cap: constants.tanhCap)
            weightedSum += satRz * constants.wResp
            totalWeight += constants.wResp
        }

        // Optional Rest quality (no dead zone, fixed production center/scale)
        if let rest = today.restQuality, rest.isFinite,
           rest >= constants.restMin && rest <= constants.restMax {
            let z = (rest - constants.restCenter) / constants.restScale
            let satZ = ChargeModel.saturateZ(z, cap: constants.tanhCap)
            weightedSum += satZ * constants.wRest
            totalWeight += constants.wRest
        }

        // Optional Skin temp deviation (no dead zone, fixed symmetric penalty)
        if let dev = today.skinTempDevC, dev.isFinite,
           dev >= constants.skinDevMinC && dev <= constants.skinDevMaxC {
            let z = -abs(dev) / constants.skinScaleC
            let satZ = ChargeModel.saturateZ(z, cap: constants.tanhCap)
            weightedSum += satZ * constants.wSkin
            totalWeight += constants.wSkin
        }

        let compositeZ = weightedSum / totalWeight
        let preCap = ChargeModel.logisticScore(compositeZ: compositeZ, k: constants.logisticK, z0: constants.logisticZ0)
        let discordancePred = (rawRhrZ != nil && rawRhrZ! <= constants.discordanceRhrZ && rawHrvZ > constants.discordanceHrvZ)
        let shadowScore = discordancePred ? min(preCap, constants.discordanceCap) : preCap
        let capApplied = discordancePred && preCap > constants.discordanceCap

        return MadDeadzoneResult(
            available: true,
            reason: nil,
            nHrv: nHrv,
            nRhr: nRhr,
            nResp: nResp,
            hrvMedian: hrvStats.median,
            hrvMad: hrvStats.mad,
            hrvSigma: hrvStats.sigma,
            rawHrvZ: rawHrvZ,
            dzHrvZ: dzHrvZ,
            compositeZ: compositeZ,
            shadowScore: shadowScore,
            displayInt: ChargeModel.roundHalfAway(shadowScore),
            band: RecoveryScorer.band(Optional(shadowScore))?.rawValue,
            discordanceCapApplied: capApplied
        )
    }

    private static func unavailableB(reason: String, nHrv: Int, nRhr: Int, nResp: Int) -> MadDeadzoneResult {
        MadDeadzoneResult(
            available: false,
            reason: reason,
            nHrv: nHrv,
            nRhr: nRhr,
            nResp: nResp,
            hrvMedian: nil,
            hrvMad: nil,
            hrvSigma: nil,
            rawHrvZ: nil,
            dzHrvZ: nil,
            compositeZ: nil,
            shadowScore: nil,
            displayInt: nil,
            band: nil,
            discordanceCapApplied: false
        )
    }
}
