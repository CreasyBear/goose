import Foundation
import WhoopProtocol

// StepsEstimateEngine+Trace.swift - the Steps test-mode diagnostic traces.
//
// calibrationTrace(...) - the WHOOP-4 motion-volume path. Reports each calibration day's motion VOLUME and phone reference count, then
// the fitted (or manual) calibration state (k / sampleDays / confidence / manual) by reusing StepsEstimateEngine.calibrate VERBATIM, so
// the trace can never disagree with the coefficient the Settings/Steps screen shows. When the fit is withheld it names the status (the
// "Need N more days" reason), the same status the tile renders. What a strap with a counter counted is told by `DayActivityWorker`.
//
// No clock, no I/O, no PII (counts and ratios only). A fixture pins the exact lines. The Steps test mode
// gates each call behind TestCentre.active(.steps) at the call site; when the mode is off it is never called.

extension StepsEstimateEngine {

    /// The WHOOP-4 motion-volume calibration trace. Given the per-day calibration points (each a motion
    /// volume + a phone reference step count) and the optional manual override, it logs:
    ///   - one `stepsCal point` line per usable day (the day's motion volume and phone reference count, plus
    ///     the implied steps/motion ratio that votes in the fit),
    ///   - the calibration outcome line, built by reusing `calibrate(...)` VERBATIM (so k / sampleDays /
    ///     confidence / manual are exactly what the Settings screen reads), or the `status(...)` line naming
    ///     why the fit was withheld (e.g. needsMoreDays have/need).
    ///
    /// Every number is the SAME expression the production fit uses, and the reported coefficient IS
    /// `calibrate(...)`'s, so the trace can never diverge from the headline. The Kotlin twin is
    /// `StepsEstimateEngineTrace.calibrationTrace`.
    package static func calibrationTrace(points: [CalibrationPoint],
                                        manualOverride: Double? = nil) -> [String] {
        func r2(_ x: Double) -> Double { (x * 100.0).rounded() / 100.0 }

        var lines: [String] = []

        // Per-usable-day points: the SAME filter the fit applies (motion >= minMotionForFit && steps > 0),
        // so the trace shows exactly the days that voted. Phone reference count is the calibration anchor.
        let usable = points.filter(isUsableCalibrationPoint)
        for p in usable {
            let ratio = p.motion > 0 ? p.steps / p.motion : 0
            lines.append("stepsCal point motion=\(r2(p.motion)) phoneRef=\(Int(p.steps)) "
                + "ratio=\(r2(ratio)) (steps/motion votes weighted by motion)")
        }

        // The calibration outcome, read from calibrate(...) verbatim so it matches the stored coefficient.
        if let cal = calibrate(points, manualOverride: manualOverride), usable.count >= minCalibrationDays || cal.manual {
            let source = cal.manual ? "user-set k" : "k = motion-weighted median of steps/motion"
            lines.append("stepsCal fit k=\(r2(cal.coefficient)) sampleDays=\(cal.sampleDays) "
                + "confidence=\(r2(cal.confidence)) manual=\(cal.manual) "
                + "(\(source))")
        } else {
            // Withheld: name the status the tile shows (the "need N more days" reason), via status(...)
            // verbatim so the trace explains the blank tile with the SAME usable-day filter.
            let status = self.status(points, manualOverride: manualOverride)
            switch status {
            case let .needsMoreDays(have, need):
                lines.append("stepsCal withheld reason=needsMoreDays have=\(have) need=\(need) "
                    + "(no usable auto-fit and no manual k)")
            case let .manual(k, sampleDays):
                lines.append("stepsCal fit k=\(r2(k)) sampleDays=\(sampleDays) "
                    + "confidence=1.0 manual=true (user-set k)")
            case let .calibrated(k, sampleDays, confidence):
                lines.append("stepsCal fit k=\(r2(k)) sampleDays=\(sampleDays) "
                    + "confidence=\(r2(confidence)) manual=false (k = motion-weighted median of steps/motion)")
            }
        }
        return lines
    }
}
