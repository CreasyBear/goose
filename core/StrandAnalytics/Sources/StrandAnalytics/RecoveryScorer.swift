import Foundation
import WhoopProtocol

// RecoveryScorer.swift — resting HR during sleep + a transparent 0–100 recovery score.
//
// Ported from server/ingest/app/analysis/recovery.py.
//
// recovery() is a z-score + logistic composite. It is APPROXIMATE — not
// WHOOP-identical (WHOOP's model is proprietary). It is a transparent,
// HRV-dominant, baseline-normalized proxy.
//
// Weighting (documented, grounded, explainable; this is "Charge" in the UI):
//   higher HRV vs baseline       → higher recovery  (W_HRV       = 0.55, dominant)
//   lower resting HR vs baseline → higher recovery  (W_RHR       = 0.20)
//   higher rest quality (sleep)  → higher recovery  (W_SLEEP     = 0.15)
//   lower resp vs baseline       → higher recovery  (W_RESP      = 0.05)
//   skin-temp deviation from 0   → lower recovery   (W_SKIN_TEMP = 0.05)
//
// The Charge/Effort/Rest redesign folds skin temperature in (illness/overreach
// signal): HRV dropped 0.60 → 0.55 to make room for W_SKIN_TEMP = 0.05, then to 0.50 (Phase B) as
// sleep rose to 0.20. The
// skin-temp term is a SYMMETRIC penalty on the ±°C deviation (−|dev|/scale), so any
// drift away from the personal baseline — hot or cold — lowers Charge. It is added
// ONLY when a skin-temp deviation is supplied; when nil the term drops and the
// weights renormalize, leaving the no-skin-temp score IDENTICAL to before.
//
// Two more OPTIONAL, nil-default terms close the gap to Oura Readiness's 8 contributors (an
// Oura-reference validation found Charge already tracks Oura's readiness at r≈0.71; these are
// the two components Charge lacked):
//   overnight resting-HR DECLINE slope ("Recovery Index")      → W_RECOVERY_INDEX    = 0.05
//   previous-day Effort vs personal baseline ("Activity Balance" /
//   "Previous Day Activity", collapsed into one term)          → W_ACTIVITY_BALANCE  = 0.05
// Both are ADDITIVE and NON-BREAKING: each is nil unless the caller supplies it, in which case
// it folds in with its small weight above; when nil the term drops and the weights renormalize
// exactly like the skin-temp term, so the default score for every existing caller is
// BYTE-IDENTICAL to before either term existed. Recovery Index needs no personal baseline (a
// fixed, documented bpm/hour scale, same style as sleepPerf/skin-temp); Activity Balance needs
// BOTH the previous-day Effort value AND its EWMA baseline (`Baselines.strainCfg`) — supplying
// only one drops the term.
//
// Each metric is standardized to a robust z-score against the personal baseline
// (mean + EWMA-abs-dev spread). Missing terms are dropped and the weights
// renormalized. The composite z is squashed through a logistic anchored so that
// Z = 0 → ~58% (WHOOP's published population-average recovery).
//
// Cold-start: if the HRV baseline (dominant driver) is not yet usable
// (< MIN_NIGHTS_SEED valid nights), recovery() returns nil. Callers may use
// RECOVERY_POPULATION_MEAN (58.0) as a fallback but should flag it.

public enum RecoveryScorer {

    // MARK: - Constants (Phase B constrained weights + soft cap + discordance guard)

    package static let wHRV: Double = 0.50
    package static let wRHR: Double = 0.20
    package static let wResp: Double = 0.05
    package static let wSleep: Double = 0.20
    package static let wSkinTemp: Double = 0.05

    /// Soft z-score saturation scale: `z_sat = c * tanh(z / c)` with `c = 2.5`.
    static let zSaturationC: Double = 2.5
    /// Autonomic discordance guard: when `rhrZ <= -2.0` (RHR >= +2σ elevated) and `hrvZ > 0`,
    /// cap final Recovery score at `<= 66.0` (Yellow ceiling).
    static let discordanceRhrZThreshold: Double = -2.0
    static let discordanceYellowCeiling: Double = 66.0

    /// Versioned logistic calibration curves (`recovery-v1` shipped default; `recovery-v2` gated candidate).
    public struct Calibration: Equatable, Sendable {
        public let id: String
        package let k: Double
        package let z0: Double
        public init(id: String, k: Double, z0: Double) {
            self.id = id; self.k = k; self.z0 = z0
        }
        package static let v1 = Calibration(id: "recovery-v1", k: 1.60, z0: -0.20)
        package static let v2 = Calibration(id: "recovery-v2", k: 1.45, z0: -0.60)
    }

    static func saturateZ(_ z: Double, c: Double = zSaturationC) -> Double {
        guard c > 0 else { return z }
        return c * tanh(z / c)
    }

    /// Zero-lookahead fever gate: triggers skip-and-hold on baseline EWMA updates while still scoring Recovery.
    package static func isFever(skinTempDevC: Double?, rhrZ: Double?, hrvZ: Double?,
                               userLoggedFever: Bool = false) -> Bool {
        if userLoggedFever { return true }
        if let dev = skinTempDevC {
            if dev >= 1.0 { return true }
            if dev >= 0.7, let rhrZ, let hrvZ, rhrZ <= -2.0, hrvZ <= -1.5 { return true }
        }
        return false
    }

    /// True when `hrvBaseline` is in `ln(RMSSD)` space rather than linear ms.
    /// Linear HRV baselines have `floorSpread = 5.0` ms, whereas `ln(RMSSD)` baselines have
    /// `mean ∈ [1.5, 5.6]` (~4.5–270 ms) and `spread < 1.5` (`floorSpread = 0.08`).
    package static func isLogDomainHRVBaseline(_ baseline: DriverBaseline) -> Bool {
        baseline.mean >= 1.5 && baseline.mean <= 5.6 && baseline.spread < 1.5
    }

    /// Compute the HRV z-score, automatically mapping raw ms into `ln(RMSSD)` when `baseline` is in log space.
    package static func hrvZScore(_ hrvMs: Double, baseline: DriverBaseline, isLogDomain: Bool? = nil) -> Double {
        let useLog = isLogDomain ?? isLogDomainHRVBaseline(baseline)
        if useLog {
            let lnHrv = log(max(hrvMs, 1e-6))
            return zScore(lnHrv, mean: baseline.mean, spread: baseline.spread)
        }
        return zScore(hrvMs, mean: baseline.mean, spread: baseline.spread)
    }

    /// Skin-temp penalty scale (°C): a 1 °C deviation from baseline costs ≈1 z-unit of
    /// penalty before weighting. Symmetric — sign of the deviation does not matter.
    static let skinTempScaleC: Double = 1.0

    /// Recovery-Index weight (overnight resting-HR DECLINE slope — Oura's "Recovery Index"
    /// contributor). Small and additive like wSkinTemp: folds in only when a slope is supplied.
    static let wRecoveryIndex: Double = 0.05

    /// Recovery-Index slope scale (bpm/hour): a slope this many bpm/hour steeper than flat (0)
    /// costs/earns ≈1 z-unit before weighting. Resting HR falling through the night is the
    /// physiologically expected, good pattern; flat or rising (illness, alcohol, a late
    /// stimulant, restlessness) is not. The SIGN carries the meaning (negative = declining =
    /// good), unlike skin-temp's symmetric |deviation| penalty.
    static let recoveryIndexScaleBpmPerHr: Double = 2.0

    /// Activity-Balance / previous-day-Effort weight (collapses Oura's "Previous Day Activity"
    /// and "Activity Balance" readiness contributors into one term). Small and additive like
    /// wSkinTemp: folds in only when BOTH a previous-day Effort value and its personal EWMA
    /// baseline (`Baselines.strainCfg`) are supplied.
    static let wActivityBalance: Double = 0.05

    /// Logistic spread: ±2 z-units ≈ full Red–Green band (15%–95%).
    static let logisticK: Double = 1.6
    /// Logistic offset so Z=0 → 58%.
    static let logisticZ0: Double = -0.20
    /// WHOOP-published population-average recovery (%). Cold-start fallback.
    static let populationMean: Double = 58.0

    /// Recovery band thresholds (WHOOP color scheme).
    package static let bandRedMax: Double = 34.0
    static let bandYellowMax: Double = 67.0
    /// The lowest scores a page prints as 34 and as 67. A score is judged by the whole number it is shown as, so the
    /// colour never belongs to another number.
    public static let bandYellowFrom: Double = bandRedMax - 0.5
    public static let bandGreenFrom: Double = bandYellowMax - 0.5

    /// Sleep-performance center ("good night" at ~85% efficiency).
    package static let sleepPerfCenter: Double = 0.85
    /// Sleep-performance scale (±2 z spans the normal range).
    static let sleepPerfScale: Double = 0.12

    // MARK: - Parasympathetic-saturation guard (Charge): DETECTED AND LOGGED, NOT APPLIED
    //
    // A low nightly HRV is normally a fatigue signal, so the HRV term (wHRV = 0.55, the dominant
    // driver) pulls Charge DOWN. There is a CANDIDATE benign pattern the raw z-score may mis-read:
    // parasympathetic (vagal) saturation. In a very fit or very relaxed state the RMSSD-HRV response
    // can saturate and read LOW while resting HR reads LOW too, and the two DECOUPLE. On such a night
    // the dominant HRV penalty tanks Charge even though the person is well rested.
    //
    // The candidate discriminator is the SIGN of the resting-HR term versus the HRV term. recovery()
    // builds the HRV term as (hrv - mu)/sigma (NEGATIVE when HRV is below baseline = the penalty) and
    // the RHR term as (mu - rhr)/sigma (POSITIVE when resting HR is below baseline = recovery-good). In
    // a normally-coupled autonomic response a low HRV travels WITH a HIGH resting HR (sympathetic
    // drive), so both terms point the SAME way (down). When instead the HRV term points "bad" while the
    // resting-HR term points "good", the expected HRV<->RHR coupling has broken.
    //
    // ── WHY THE EASING IS COMPUTED BUT DELIBERATELY NOT APPLIED ─────────────────────────────────
    //
    // This code DETECTS the signature and REPORTS the easing it would apply, but `recovery(...)` does
    // NOT consume it: the Charge number is byte-identical to pre-guard behaviour. Two reasons, both
    // currently unresolved:
    //
    //   1. VALIDATION GAP. The real-data validation behind this guard recorded ZERO firings over ~2
    //      weeks. That is evidence the gate does not OVER-fire; it is NOT evidence that the easing is
    //      the right size, or right at all, on a real saturation night, because no real saturation
    //      night was ever observed. Every night that would actually move Charge is covered by
    //      synthetic fixtures only (see RecoverySaturationGuardTests).
    //   2. CONTESTED PREMISE. Low HRV + low resting HR is ALSO a reported signature of parasympathetic
    //      (non-functional) OVERREACHING, which is genuinely maladaptive. From the HRV/RHR pair alone,
    //      benign saturation and overreaching are not distinguishable, and they want OPPOSITE Charge
    //      corrections. Easing the penalty on an overreaching night would hide a real problem.
    //
    // So the guard ships INSTRUMENT-FIRST: detection is live and surfaces in the Charge trace (the
    // "charge saturation active ... wouldRaiseCharge=N" line) and in the ChargeDrivers HRV verdict, so
    // real low-HRV + low-RHR nights accumulate and can be checked against ground truth. Enabling the
    // easing is a follow-up gated on confirmed real firings, not on the synthetic fixtures.
    //
    // TO ENABLE LATER: feed `easedHrvZ` into the HRV term at the marked call site in `recovery(...)`,
    // and flip the tests that currently pin the score as UNCHANGED.

    /// Personal-sigma units BOTH the low-HRV arm and the low-resting-HR arm must clear before the
    /// guard engages. 0.5 sigma keeps it OFF marginal / noise nights: a night must be clearly low on
    /// HRV AND clearly low on resting HR (each at least half a personal standard deviation into its
    /// saturation direction) before any easing applies.
    static let satEnterZ: Double = 0.5

    /// Personal-sigma units at which the saturation signal reaches FULL strength. Between satEnterZ
    /// and this the easing ramps linearly from 0 to satMaxDampFraction; at/above it the easing is
    /// capped. 1.5 sigma means "both HRV and resting HR a clear 1.5 SD below baseline" is treated as
    /// unambiguous saturation.
    static let satFullZ: Double = 1.5

    /// Maximum fraction of the low-HRV penalty the easing would ever credit back. 0.5 = at most HALF
    /// the penalty would be eased, so a genuinely low-HRV night would NEVER be scored as if HRV sat at
    /// baseline: at least half of the low-HRV penalty would always survive. The core conservatism knob
    /// for when the easing is enabled; today it only bounds the reported would-be delta.
    static let satMaxDampFraction: Double = 0.5

    /// Outcome of the parasympathetic-saturation check for one night.
    ///
    /// COUNTERFACTUAL, not applied: `easedHrvZ` / `dampFraction` describe the easing this guard WOULD
    /// apply. `recovery(...)` does not consume them (see the MARK header for why). Today they exist to
    /// be logged by the Charge trace and to flag the ChargeDrivers HRV verdict, so that real firings
    /// can be counted before the easing is ever allowed to move the score.
    struct ParasympatheticSaturation: Equatable, Sendable {
        /// The HRV z the easing WOULD use: the input z shrunk toward 0 (never past it), lightening the
        /// low-HRV penalty. Equals the input hrvZ when the guard is inactive. NOT fed to the score.
        let easedHrvZ: Double
        /// True iff the saturation regime was detected, i.e. the guard WOULD have eased the penalty.
        /// The Charge number is the same either way.
        let active: Bool
        /// Fraction of the HRV penalty the easing WOULD credit back, in [0, satMaxDampFraction].
        /// 0 when inactive.
        let dampFraction: Double
    }

    /// Detect parasympathetic saturation from tonight's HRV and resting-HR z-scores and compute the
    /// easing that WOULD be applied to the low-HRV penalty (shrinking its negative z toward 0).
    ///
    /// This is pure detection + a counterfactual. It has no effect on Charge: `recovery(...)` scores
    /// the raw HRV z regardless of what this returns. See the MARK header for the validation gap and
    /// the contested premise that keep the easing switched off.
    ///
    /// - Parameters:
    ///   - hrvZ: the HRV term as recovery() builds it, (hrv - mu)/sigma. Higher is better; a
    ///     NEGATIVE value means HRV is below baseline (the penalty direction).
    ///   - rhrZ: the resting-HR term as recovery() builds it, (mu - rhr)/sigma. Higher is better; a
    ///     POSITIVE value means resting HR is below baseline (the recovery-good direction). Pass nil
    ///     when there is no resting-HR baseline (no RHR term) — with nothing to corroborate the low
    ///     HRV, the guard refuses to guess and never fires.
    /// - Returns: whether the signature fired, plus the eased HRV z and damp fraction it would imply.
    static func parasympatheticSaturation(hrvZ: Double, rhrZ: Double?) -> ParasympatheticSaturation {
        // Without a resting-HR term there is nothing to corroborate the low HRV: benign saturation
        // and real fatigue are indistinguishable from HRV alone, so report no saturation.
        guard let rhrZ = rhrZ else {
            return ParasympatheticSaturation(easedHrvZ: hrvZ, active: false, dampFraction: 0)
        }
        // Saturation SIGNATURE, in personal-sigma units:
        //   hrvLow  > 0  <=> HRV below baseline (the penalty we might ease)
        //   rhrLow  > 0  <=> resting HR below baseline (the corroborating "also low" signal)
        // Both must clear satEnterZ, so only a clear low-HRV + low-RHR decoupling is ever eased and a
        // low-HRV + HIGH-RHR fatigue night (rhrLow < 0) can never qualify.
        let hrvLow = -hrvZ
        let rhrLow = rhrZ
        guard hrvLow >= satEnterZ, rhrLow >= satEnterZ else {
            return ParasympatheticSaturation(easedHrvZ: hrvZ, active: false, dampFraction: 0)
        }
        // Strength is driven by the WEAKER of the two arms (min), normalized from the entry gate to
        // satFullZ and clamped to [0, 1]. Using the weaker arm is deliberately conservative: full
        // easing requires HRV clearly low AND resting HR clearly low; a very low HRV paired with only
        // a mildly low resting HR is limited by the resting-HR arm.
        let couplingStrength = min(hrvLow, rhrLow)
        let s = max(0.0, min(1.0, (couplingStrength - satEnterZ) / (satFullZ - satEnterZ)))
        let dampFraction = satMaxDampFraction * s
        // The easing this WOULD apply: shrink the (negative) HRV z toward 0. (1 - dampFraction) stays
        // in [1 - satMaxDampFraction, 1], so the penalty would only ever be REDUCED — never removed,
        // never sign-flipped into a bonus. Computed for reporting only; recovery() ignores it.
        let easedHrvZ = hrvZ * (1.0 - dampFraction)
        return ParasympatheticSaturation(easedHrvZ: easedHrvZ,
                                         active: dampFraction > 0,
                                         dampFraction: dampFraction)
    }

    // MARK: - Recovery band

    public enum RecoveryBand: String, Sendable { case red, yellow, green }

    /// Typed optional recovery band for a finite score; nil or nonfinite yields nil so missing scores never colour green.
    public static func band(_ score: Double?) -> RecoveryBand? {
        guard let score, score.isFinite else { return nil }
        if score < bandYellowFrom { return .red }
        if score < bandGreenFrom { return .yellow }
        return .green
    }

    /// WHOOP-style color band wire adapter for legacy nonoptional callers.
    public static func band(_ score: Double) -> String {
        band(Optional(score))?.rawValue ?? ""
    }

    // MARK: - Cold-start calibration progress

    /// The recovery baseline's real seed count while it still cold-starts — the honest
    /// "Calibrating — N of <seed> nights" progress the dashboard shows in place of a bare empty state;
    /// nil once recovery exists or the baseline has crossed the seed gate. N is the HRV baseline's
    /// `nValid` from folding the SAME day-keyed, epoch-aware history the recovery engine folds
    /// (`Baselines.foldHistory(_:dayKeys:cfg:baselineEpoch:)`), NOT a looser per-night bounds count.
    ///
    /// The old count advanced on every in-range night, including nights the engine's fold DROPS after a
    /// manual "Recalibrate HRV baseline" (each night dated before the epoch is discarded, not
    /// skip-and-held). A genuinely-calibrating user who had ≥ seed old in-range nights therefore read
    /// `count ≥ seed → nil` here, and the Today score side fell through to "Needs the strap" while the
    /// post-recalibration baseline was still seeding (Bug B, #393 follow-up). `nValid` is the exact count
    /// `Baselines.computeStatus` gates CALIBRATING on, so N now tracks the baseline the Charge ring rides
    /// and can never over-state it. Never claims "calibrating" at/above the seed gate (a nil recovery
    /// there is some other gap). `baselineEpoch` nil reads the persisted HRV epoch from UserDefaults,
    /// exactly like the engine's fold. Mirrors Android TodayScreen.recoveryCalibrationNights
    /// (RecoveryCalibrationTest is the oracle).
    static func calibrationNights(nightlyHrv: [Double?],
                                         dayKeys: [String],
                                         hasRecovery: Bool,
                                         seed: Int = Baselines.minNightsSeed,
                                         cfg: MetricCfg = Baselines.hrvCfg,
                                         baselineEpoch: Double? = nil) -> Int? {
        guard !hasRecovery else { return nil }
        let n = Baselines.foldHistory(nightlyHrv, dayKeys: dayKeys, cfg: cfg,
                                      baselineEpoch: baselineEpoch).nValid
        // Include 0: a brand-new user (no banked nights yet) should read "Calibrating — 0 of N" on the
        // Charge ring, not a bare "No data" that looks broken (#335). Past days are gated to nil by the
        // caller; >= seed (recovery should exist) still returns nil.
        return (0..<seed).contains(n) ? n : nil
    }

    // MARK: - Recovery score

    /// A baseline driver: mean + spread (internal abs-dev units, as in BaselineState).
    package struct DriverBaseline: Equatable, Sendable {
        package let mean: Double
        package let spread: Double
        package init(mean: Double, spread: Double) {
            self.mean = mean; self.spread = spread
        }
        package init(_ state: BaselineState) {
            self.mean = state.baseline; self.spread = state.spread
        }
    }

    /// Robust z-score using EWMA spread: (value − mean) / (1.253 × spread).
    package static func zScore(_ value: Double, mean: Double, spread: Double) -> Double {
        let sigma = max(1.253 * spread, 1e-9)
        return (value - mean) / sigma
    }

    /// Z-score + logistic recovery score in [0, 100]. APPROXIMATE.
    ///
    /// Returns nil when the HRV baseline (dominant driver) is not yet usable, or
    /// no valid driver is available at all.
    ///
    /// - Parameters:
    ///   - hrv: tonight's HRV (RMSSD, ms).
    ///   - rhr: tonight's resting HR (bpm).
    ///   - resp: tonight's respiration (raw or calibrated — z is scale-invariant);
    ///           nil drops the term.
    ///   - hrvBaseline: HRV baseline (required for a score — nil returns nil).
    ///   - rhrBaseline: resting-HR baseline; nil drops the RHR term. On the `BaselineState` overload an
    ///     UNUSABLE baseline (#1988) is treated as nil, so a synthetic cold-start midpoint never scores.
    ///   - respBaseline: respiration baseline; nil drops the resp term.
    ///   - sleepPerf: Rest quality (Rest composite ÷100, 0..1; was raw efficiency);
    ///     nil drops the term.
    ///   - skinTempDev: skin-temperature deviation from the personal baseline (±°C,
    ///     `DailyMetric.skinTempDevC`). Entered as a SYMMETRIC penalty −|dev|/scale,
    ///     weight wSkinTemp. nil drops the term and the weights renormalize so the
    ///     no-skin-temp score is identical to before.
    ///   - hrvBaselineUsable: whether the HRV baseline has enough nights
    ///     (BaselineState.usable). When false, returns nil (cold-start).
    ///   - recoveryIndexSlope: overnight resting-HR DECLINE slope (bpm/hour), supplied by the
    ///     caller. Negative (declining) supports recovery;
    ///     positive (rising) limits it, weight wRecoveryIndex. nil (the default) drops the
    ///     term and the weights renormalize, so the no-slope score is IDENTICAL to before
    ///     this parameter existed.
    ///   - effortBaseline: personal EWMA baseline of daily Effort/strain (`Baselines.strainCfg`).
    ///     Needs `priorDayEffort` too — supplying only one drops the term.
    ///   - priorDayEffort: yesterday's Effort/strain (0-100, `StrainScorer.strain`). Lower vs
    ///     `effortBaseline` supports recovery, same "lower is better" direction as RHR/resp,
    ///     weight wActivityBalance. nil (the default, like effortBaseline) drops the term and
    ///     the weights renormalize, so the no-effort score is IDENTICAL to before either
    ///     parameter existed.
    package static func recovery(hrv: Double,
                                rhr: Double,
                                resp: Double?,
                                hrvBaseline: DriverBaseline?,
                                rhrBaseline: DriverBaseline?,
                                respBaseline: DriverBaseline?,
                                sleepPerf: Double?,
                                skinTempDev: Double? = nil,
                                hrvBaselineUsable: Bool = true,
                                recoveryIndexSlope: Double? = nil,
                                effortBaseline: DriverBaseline? = nil,
                                priorDayEffort: Double? = nil,
                                calibration: Calibration = .v1) -> Double? {
        if !hrvBaselineUsable { return nil }
        guard let hrvB = hrvBaseline else { return nil }

        var terms: [(z: Double, w: Double)] = []

        let rawHrvZ = hrvZScore(hrv, baseline: hrvB)
        terms.append((saturateZ(rawHrvZ), wHRV))

        var rawRhrZ: Double? = nil
        if let b = rhrBaseline {
            let z = zScore(b.mean, mean: rhr, spread: b.spread)
            rawRhrZ = z
            terms.append((saturateZ(z), wRHR))
        }
        if let r = resp, let b = respBaseline {
            terms.append((saturateZ(zScore(b.mean, mean: r, spread: b.spread)), wResp))
        }
        if let sp = sleepPerf {
            terms.append((saturateZ((sp - sleepPerfCenter) / sleepPerfScale), wSleep))
        }
        if let dev = skinTempDev {
            terms.append((saturateZ(-abs(dev) / skinTempScaleC), wSkinTemp))
        }
        if let slope = recoveryIndexSlope {
            terms.append((saturateZ(-slope / recoveryIndexScaleBpmPerHr), wRecoveryIndex))
        }
        if let e = priorDayEffort, let b = effortBaseline {
            terms.append((saturateZ(zScore(b.mean, mean: e, spread: b.spread)), wActivityBalance))
        }

        guard !terms.isEmpty else { return nil }
        let totalWeight = terms.reduce(0) { $0 + $1.w }
        guard totalWeight > 0 else { return nil }

        let z = terms.reduce(0) { $0 + $1.z * $1.w } / totalWeight
        var score = logisticScore(compositeZ: z, calibration: calibration)
        // Autonomic Discordance Guard (EXP-B1 / W2 T-1): elevated RHR (>= +2σ, rhrZ <= -2.0)
        // paired with elevated HRV (hrvZ > 0) caps Recovery at the Yellow ceiling (<= 66.0).
        if let rhrZ = rawRhrZ, rhrZ <= discordanceRhrZThreshold, rawHrvZ > 0 {
            score = min(score, discordanceYellowCeiling)
        }
        return score
    }

    static func logisticScore(compositeZ z: Double, calibration: Calibration = .v1) -> Double {
        let score = 100.0 / (1.0 + exp(-calibration.k * (z - calibration.z0)))
        return max(0.0, min(100.0, score))
    }

    /// Convenience overload taking BaselineState directly. HRV must be usable for a score;
    /// unusable optional personal baselines are omitted before weight renormalization.
    package static func recovery(hrv: Double,
                                rhr: Double,
                                resp: Double?,
                                hrvBaseline: BaselineState,
                                rhrBaseline: BaselineState?,
                                respBaseline: BaselineState?,
                                sleepPerf: Double?,
                                skinTempDev: Double? = nil,
                                recoveryIndexSlope: Double? = nil,
                                effortBaseline: BaselineState? = nil,
                                priorDayEffort: Double? = nil,
                                calibration: Calibration = .v1) -> Double? {
        recovery(hrv: hrv,
                 rhr: rhr,
                 resp: resp,
                 hrvBaseline: DriverBaseline(hrvBaseline),
                 rhrBaseline: rhrBaseline.flatMap { $0.usable ? $0 : nil }.map(DriverBaseline.init),
                 respBaseline: respBaseline.flatMap { $0.usable ? $0 : nil }.map(DriverBaseline.init),
                 sleepPerf: sleepPerf,
                 skinTempDev: skinTempDev,
                 hrvBaselineUsable: hrvBaseline.usable,
                 recoveryIndexSlope: recoveryIndexSlope,
                 effortBaseline: effortBaseline.flatMap { $0.usable ? $0 : nil }.map(DriverBaseline.init),
                 priorDayEffort: priorDayEffort,
                 calibration: calibration)
    }
}
