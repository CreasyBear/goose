import Foundation

// ImportRecovery.swift: Recovery from the daily figures of another device (Oura, Garmin, Health Connect).
//
// A strap gives dense overnight beats. An import gives one HRV and one resting heart rate for a day, and that is all there is to
// score. We do not invent a formula for it: Recovery compares HRV and resting heart rate with the person's own usual ones. So
// both baselines are built with `Baselines` and go into the same `RecoveryScorer.recovery(...)` as the strap's, and the two land
// on one scale. Breathing, sleep and skin temperature are not supplied, and the scorer gives their weight to the other two.
//
// The HRV is an RMSSD. A watch's SDNN never comes here (`AppleHealthDay` in WhoopStore).
//
// There is no score while today's HRV is missing, or the baseline is not usable yet, or it has accepted fewer than
// `minBaselineNights` nights. The confidence is that of the strap's (`ScoreConfidence.charge`).
package enum ImportRecovery {

    package struct Result: Equatable, Sendable {
        /// Recovery in [0, 100], or nil while there is no honest score.
        package let recovery: Double?
        package let confidence: ScoreConfidence

        package init(recovery: Double?, confidence: ScoreConfidence) {
            self.recovery = recovery
            self.confidence = confidence
        }
    }

    /// The nights the baseline has to have accepted (`BaselineState.nValid`) before a day is scored, not the days there are. It is
    /// more than the baseline's own `Baselines.minNightsSeed`: one figure for a night deserves a longer warm-up than its beats.
    static let minBaselineNights = 7

    /// - Parameters:
    ///   - todayHRV: the day's RMSSD in ms, or nil without one.
    ///   - todayRHR: the day's resting heart rate, or nil to leave its term out. It is also left out while `rhrHistory` has not
    ///     given a usable baseline.
    ///   - hrvHistory: the RMSSD of the days before, oldest first.
    ///   - rhrHistory: the resting heart rate of the days before, oldest first.
    package static func compute(todayHRV: Double?, todayRHR: Int?,
                               hrvHistory: [Double], rhrHistory: [Double]) -> Result {
        let hrvBase = Baselines.foldHistory(hrvHistory.map { Optional($0) }, cfg: Baselines.hrvCfg)
        let rhrBase = Baselines.foldHistory(rhrHistory.map { Optional($0) }, cfg: Baselines.restingHRCfg)
        let conf = ScoreConfidence.charge(recovery: todayHRV, hrvBaseline: hrvBase)

        // The week is counted in nights the baseline accepted: an impossible reading is skipped by `Baselines.update`, so it must
        // not buy a score a week early.
        guard let hrv = todayHRV,
              hrvBase.usable,
              hrvBase.nValid >= minBaselineNights else {
            return Result(recovery: nil, confidence: .calibrating)
        }

        // An empty or impossible resting history folds to the middle of the allowed range (75 bpm), which is nobody's rate. Scoring
        // against it would move the score on a made-up baseline, so the term needs both today's rate and a usable baseline.
        let recovery = RecoveryScorer.recovery(
            hrv: hrv,
            rhr: todayRHR.map(Double.init) ?? rhrBase.baseline,
            resp: nil,
            hrvBaseline: hrvBase,
            rhrBaseline: (todayRHR != nil && rhrBase.usable) ? rhrBase : nil,
            respBaseline: nil,
            sleepPerf: nil
        )
        guard let recovery else { return Result(recovery: nil, confidence: .calibrating) }
        return Result(recovery: recovery, confidence: conf)
    }
}
