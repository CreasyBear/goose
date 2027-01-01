import Foundation

/// "~X days left" for a strap, worked out from its battery state-of-charge (SoC) history (#713). Neither
/// the WHOOP app nor WHOOP's API ever give you a runtime estimate, but NOOP already banks a SoC time
/// series from the strap over BLE, so no manual logging is needed. We fit the recent DISCHARGE slope and
/// divide the current charge by it. When the discharge run is too short or too flat to trust, we fall back
/// to the device's typical full-charge life for its generation.
///
/// The measured slope already bakes in how the user actually runs their strap (HR broadcast, strain,
/// recording), so there are no hand-tuned usage multipliers. The discharge curve IS the personalisation.
///
/// Honest about the limits: battery drain is non-linear (faster near full and near empty) and the strap
/// reports SoC sparsely, so this is an estimate, not a guarantee. Pure value type with no I/O. The Kotlin
/// twin is BatteryEstimator.kt, kept behaviour-identical (same fixtures, same numbers).
public struct BatteryTimeline: Equatable, Sendable {
    public struct Point: Equatable, Sendable {
        public let ts: Int
        public let soc: Double
    }

    public let last: Point
    public let trough: Point?
    public let peak: Point?
    package let isCharging: Bool
    public let estimate: BatteryEstimator.Estimate?
    public let readings: [Point]
    public let estimatedTail: [Point]
    public let start: Int
    public let end: Int
    public static let longestSilence = 14 * 86_400
    package let silent: Bool
}

public enum BatteryEstimator {
    /// Epoch seconds throughout. A later correction at the same second supersedes the earlier sample.
    /// Never extend a charging curve, a future reading or a gap longer than the retained history.
    public static func timeline(samples: [(ts: Int, soc: Double)], ratedHours: Double, now: Int,
                                isCharging: Bool) -> BatteryTimeline? {
        guard ratedHours.isFinite, ratedHours > 0, now >= 0, now < Int.max / 4 else { return nil }
        var levels: [Int: Double] = [:]
        for sample in samples where sample.ts >= 0 && sample.ts <= now && (0...100).contains(sample.soc) {
            levels[sample.ts] = sample.soc
        }
        let points = levels.map { BatteryTimeline.Point(ts: $0.key, soc: $0.value) }.sorted { $0.ts < $1.ts }
        guard let last = points.last else { return nil }
        var bottom = 0
        var partial: (Int, Int)?, full: (Int, Int)?
        for i in points.indices.dropFirst() {
            let level = points[i].soc
            if level < points[i - 1].soc { bottom = i }
            if level > points[i - 1].soc, level - points[bottom].soc > chargeStepPct {
                partial = (bottom, i)
                if level >= nearFullPct { full = partial }
            }
        }
        let charge = full ?? partial
        let top = charge?.1 ?? 0
        let start = points[top].ts
        let silent = now - last.ts > BatteryTimeline.longestSilence
        let estimate = isCharging || silent ? nil : Self.estimate(samples: points.map { ($0.ts, $0.soc) }, ratedHours: ratedHours)
        let seconds = min(Double(Int.max / 4), (estimate?.remainingHours ?? 0) * 3600)
        let empty = last.ts + Int(seconds)
        let end = max(now + 3600, min(empty, now + max(86_400, 2 * (now - start))))
        var tail: [BatteryTimeline.Point] = []
        if empty > last.ts {
            for ts in Set([now, min(empty, end)]).sorted() where ts > last.ts {
                let fraction = max(0, 1 - Double(ts - last.ts) / Double(empty - last.ts))
                tail.append(.init(ts: ts, soc: last.soc * fraction))
            }
        }
        return BatteryTimeline(last: last, trough: charge.map { points[$0.0] },
                               peak: charge != nil || points[0].soc == 100 ? points[top] : nil,
                               isCharging: isCharging, estimate: estimate, readings: Array(points[top...]),
                               estimatedTail: tail, start: start, end: end, silent: silent)
    }


    // MARK: - Rated full-charge life (the cold-start fallback)

    /// Typical full-charge life in hours per WHOOP generation, used before enough of the user's own
    /// discharge has been seen to fit a slope. WHOOP 4.0 is about 4.5 days, WHOOP 5.0 / MG about 12 days
    /// (the figures cited in #713). The caller maps its connected strap to one of these.
    public static let ratedLifeHoursWhoop4: Double = 108   // 4.5 days
    public static let ratedLifeHoursWhoop5: Double = 288   // 12 days

    /// A discharge run has to span at least this long AND drop at least this much before its measured
    /// slope is trusted over the rated fallback. Short or noisy spans produce wild rates.
    static let minSpanHours: Double = 2.0
    static let minDropPct: Double = 2.0

    /// A SoC rise larger than this (percentage points) between two consecutive readings marks a CHARGE.
    /// The discharge run restarts after it, so we never fit a rate across a charge.
    static let chargeStepPct: Double = 1.0

    /// A charge only ANCHORS a fresh discharge run when it returns the strap NEAR FULL (#8). A mere partial
    /// top-up (e.g. 40% -> 55% on a quick desk charge) used to reset the run exactly like a 0% -> 100%
    /// charge, discarding the long clean discharge history before it and inflating "days left" off the short
    /// post-top-up tail. So a rise is treated as a run-reset anchor only when the post-rise SoC reaches this;
    /// a partial top-up is instead stepped over, and the fit prefers the longer pre-top-up discharge segment.
    static let nearFullPct: Double = 90.0

    // MARK: - Output

    /// Where the drain rate came from: the user's own measured discharge, or the rated fallback.
    public enum Source: String, Equatable, Sendable { case measured, rated }

    public struct Estimate: Equatable, Sendable {
        /// Estimated hours of runtime left at the latest reading.
        public let remainingHours: Double
        public let source: Source
        /// The latest SoC the estimate is anchored to, in percent.
        let currentSoc: Double

        public init(remainingHours: Double, source: Source, currentSoc: Double) {
            self.remainingHours = remainingHours
            self.source = source
            self.currentSoc = currentSoc
        }

        /// Convenience for callers that just want the days figure.
        var daysRemaining: Double { remainingHours / 24 }
        /// Mirror so callers can read either name.
        var hoursRemaining: Double { remainingHours }
    }

    // MARK: - Estimate

    /// Estimate remaining runtime from a SoC series.
    ///
    /// - Parameters:
    ///   - samples: `(unix-seconds, SoC%)` pairs in any order. The caller drops nil-SoC rows and maps the
    ///     banked battery series into this shape.
    ///   - ratedHours: the strap's typical full-charge life, one of the `ratedLifeHours…` constants,
    ///     chosen by the caller from the connected strap's generation.
    /// - Returns: an estimate, or nil when there isn't a single reading to anchor to.
    public static func estimate(samples: [(ts: Int, soc: Double)], ratedHours: Double) -> Estimate? {
        let sorted = samples.sorted { $0.ts < $1.ts }
        guard let last = sorted.last else { return nil }
        let current = last.soc

        // The discharge segment whose slope we fit: anchored at the most recent NEAR-FULL charge, and ending
        // before any later partial top-up, so neither a charge earlier in the buffer nor a quick desk top-up
        // distorts the fitted slope (#8).
        let run = dischargeFitWindow(sorted)

        // Fit the discharge slope over the segment as a simple endpoints rate (%/h). The series is short and
        // monotone-ish within a segment, so endpoints are as good as a least-squares line and far cheaper,
        // and they keep the test fixtures exact. nil when it's too short, too flat, or not discharging. The
        // estimate stays anchored to `current` (the latest SoC), even when the fit window ends earlier.
        let measuredRate = fitRunRatePctPerHour(run)

        let rate = measuredRate ?? (100.0 / max(ratedHours, 1))
        let remaining = max(0, current) / rate
        // #99: cap scaled to the CURRENT SoC, not a flat multiple of the FULL rated life. The old
        // `ratedHours * 1.5` ignored SoC, so a too-slow measured slope at low charge (idle/off-wrist spans,
        // sparse 5/MG SoC readings) extrapolated 9% to ~3 days — more than a full 12-day MG charge. You can't
        // realistically stretch the rated per-% runtime past ~1.5x, so bound to that scaled to `current`%.
        let clamped = min(remaining, ratedHours * 1.5 * (max(0, current) / 100.0))
        return Estimate(remainingHours: clamped,
                        source: measuredRate != nil ? .measured : .rated,
                        currentSoc: current)
    }

    /// Uncapped discharge slope (%/h) fitted from the active discharge segment using the exact
    /// `dischargeFitWindow` + endpoints math that `estimate` uses internally. Returns nil when the segment
    /// is too short (< `minSpanHours`), too flat (< `minDropPct`), or not discharging.
    package static func measuredRatePctPerHour(samples: [(ts: Int, soc: Double)]) -> Double? {
        let sorted = samples.sorted { $0.ts < $1.ts }
        return fitRunRatePctPerHour(dischargeFitWindow(sorted))
    }

    private static func fitRunRatePctPerHour(_ run: [(ts: Int, soc: Double)]) -> Double? {
        guard run.count >= 2, let first = run.first, let lastRun = run.last else { return nil }
        let spanHours = (Double(lastRun.ts) - Double(first.ts)) / 3600.0
        let drop = first.soc - lastRun.soc
        guard spanHours >= minSpanHours, drop >= minDropPct else { return nil }
        let rate = drop / spanHours
        return rate.isFinite && rate > 0 ? rate : nil
    }

    /// The slice of the sorted SoC series whose endpoints we fit the discharge slope on (#8). Two rules,
    /// both keyed off "is this rise a real charge or a partial top-up":
    ///   1. START at the most recent NEAR-FULL charge: the most recent rise > chargeStepPct that LANDS at
    ///      >= nearFullPct. A partial top-up (rise that doesn't reach near-full) is NOT an anchor: the scan
    ///      steps over it and keeps looking further back, so a quick 40->55 desk charge no longer throws away
    ///      the long clean discharge before it. If there is no near-full charge in the buffer, start = 0.
    ///   2. END before the most recent partial top-up that falls AFTER the start anchor, so the fitted slope
    ///      is the longer pre-top-up discharge segment, never the short, slope-flattening post-top-up tail.
    /// `current` (the latest SoC the estimate is anchored to) is taken by the caller from the series end, not
    /// from this window, so trimming the tail changes only the slope, never the SoC the runtime divides into.
    /// Pure; the Kotlin twin is `dischargeFitWindow`.
    static func dischargeFitWindow(_ sorted: [(ts: Int, soc: Double)]) -> [(ts: Int, soc: Double)] {
        guard sorted.count >= 2 else { return sorted }

        // 1. Most recent NEAR-FULL charge anchors the run start; partial top-ups are stepped over.
        var startIdx = 0
        for i in stride(from: sorted.count - 1, through: 1, by: -1)
        where sorted[i].soc > sorted[i - 1].soc + chargeStepPct && sorted[i].soc >= nearFullPct {
            startIdx = i
            break
        }

        // 1b. #919: with no near-full (>=90%) charge to anchor on - common on a 12-day WHOOP 5.0 that rarely
        //     tops past 90% between charges - anchor at the HIGHEST SoC (the top of the most recent
        //     discharge) rather than the oldest reading, which can sit below a later charge and net to a
        //     NON-discharge window (drop < 0 -> stuck on `rated`). The max is >= every later reading, so the
        //     window can only discharge; the >=minDropPct gate still rejects a flat run. Preserves #8: its
        //     buffer starts at the max, so this stays index 0 there. Last occurrence of the max (>=), for
        //     parity with the Kotlin twin.
        //     #99: that max search used to scan the WHOLE buffer, so a strap that tops up short of full
        //     every day (never tripping rule 1) could anchor on a peak several CYCLES back, netting the fit
        //     across multiple undetected intermediate top-ups and flattening the slope into something that
        //     no longer reflects how the strap is actually draining "today" - e.g. reporting days left off
        //     a week-old segment while it's actually burning through a charge in hours. Bounding the search
        //     to at most the last two charge-step cycles keeps it anchored to the CURRENT usage pattern; a
        //     buffer with 0 or 1 charge-steps searches from the start exactly as before (#8, #919 unaffected).
        if startIdx == 0 {
            var chargeStepIdxs: [Int] = []
            for i in 1..<sorted.count where sorted[i].soc > sorted[i - 1].soc + chargeStepPct {
                chargeStepIdxs.append(i)
            }
            let searchFloor = chargeStepIdxs.count >= 2 ? chargeStepIdxs[chargeStepIdxs.count - 2] : 0
            var maxIdx = searchFloor
            for i in searchFloor..<sorted.count where sorted[i].soc >= sorted[maxIdx].soc { maxIdx = i }
            startIdx = maxIdx
        }

        // 2. End before the most recent PARTIAL top-up after the start anchor (a rise > chargeStepPct that
        //    does NOT reach near-full), so the fit prefers the longer pre-top-up discharge segment.
        var endIdx = sorted.count - 1
        if endIdx - startIdx >= 1 {
            for i in stride(from: sorted.count - 1, through: startIdx + 1, by: -1)
            where sorted[i].soc > sorted[i - 1].soc + chargeStepPct && sorted[i].soc < nearFullPct {
                endIdx = i - 1
                break
            }
        }
        guard endIdx > startIdx else { return Array(sorted[startIdx...]) }
        return Array(sorted[startIdx...endIdx])
    }

    /// Side-effect-free diagnostic twin of `estimate`: returns the SAME `Estimate` plus a list of trace
    /// lines describing the full (t, soc) series, the detected charge step(s), the trailing discharge run
    /// start/span/drop, the fitted slope, and which gate (minSpanHours / minDropPct) decided source =
    /// measured vs rated. The Battery test mode gates this behind TestCentre.active(.battery) and feeds the
    /// lines to append(log:domain:.battery); when the mode is off it is never called, so there is zero
    /// cost. Pure: no clock, no I/O, so fixtures stay exact. The Kotlin twin is BatteryEstimator.estimateTrace.
    static func estimateTrace(samples: [(ts: Int, soc: Double)], ratedHours: Double)
        -> (estimate: Estimate?, trace: [String]) {
        let sorted = samples.sorted { $0.ts < $1.ts }
        guard let last = sorted.last, let first0 = sorted.first else {
            return (nil, ["battery series=0 readings, no reading to anchor to"])
        }
        var lines: [String] = []
        lines.append("battery series=\(sorted.count) readings span \(first0.ts)..\(last.ts)s")
        for s in sorted { lines.append("battery read t=\(s.ts)s soc=\(socText(s.soc))") }

        // The most recent NEAR-FULL charge anchors the run start (same scan as estimate, #8); a partial
        // top-up does NOT anchor and is reported separately below.
        var startIdx = 0
        if sorted.count >= 2 {
            for i in stride(from: sorted.count - 1, through: 1, by: -1)
            where sorted[i].soc > sorted[i - 1].soc + chargeStepPct && sorted[i].soc >= nearFullPct {
                startIdx = i
                let rise = sorted[i].soc - sorted[i - 1].soc
                lines.append("battery chargeStep at t=\(sorted[i].ts)s +\(socText(rise))pp "
                    + "(>chargeStepPct \(socText(chargeStepPct)))")
                break
            }
        }
        // The most recent PARTIAL top-up after the anchor (a rise that does NOT reach near-full): the fit
        // ends before it and prefers the longer pre-top-up discharge segment (#8).
        if sorted.count >= 2, startIdx < sorted.count - 1 {
            for i in stride(from: sorted.count - 1, through: startIdx + 1, by: -1)
            where sorted[i].soc > sorted[i - 1].soc + chargeStepPct && sorted[i].soc < nearFullPct {
                let rise = sorted[i].soc - sorted[i - 1].soc
                lines.append("battery partialTopUp at t=\(sorted[i].ts)s +\(socText(rise))pp "
                    + "(<nearFullPct \(socText(nearFullPct))) -> fit pre-top-up segment")
                break
            }
        }
        let run = dischargeFitWindow(sorted)

        var spanPass = false
        var dropPass = false
        let fittedRate = fitRunRatePctPerHour(run)
        if run.count >= 2, let runFirst = run.first, let runLast = run.last {
            let spanHours = Double(runLast.ts - runFirst.ts) / 3600.0
            let drop = runFirst.soc - runLast.soc
            lines.append("battery dischargeRun start=\(runFirst.ts)s "
                + "span=\(hoursText(spanHours))h drop=\(socText(drop))pp")
            spanPass = spanHours >= minSpanHours
            dropPass = drop >= minDropPct
            if let rate = fittedRate {
                lines.append("battery slope=\(slopeText(rate))pct/h fitted from run endpoints")
            }
        } else {
            lines.append("battery dischargeRun too short to fit (run=\(run.count) readings)")
        }

        let measured = fittedRate != nil
        lines.append("battery gate minSpanHours \(hoursText(minSpanHours)) "
            + "\(spanPass ? "PASS" : "FAIL"), minDropPct \(socText(minDropPct)) "
            + "\(dropPass ? "PASS" : "FAIL") -> source=\(measured ? "measured" : "rated")")

        return (estimate(samples: samples, ratedHours: ratedHours), lines)
    }

    private static func socText(_ v: Double) -> String { String(format: "%.1f", v) }
    private static func hoursText(_ v: Double) -> String { String(format: "%.1f", v) }
    private static func slopeText(_ v: Double) -> String { String(format: "%.1f", v) }

    /// Display rule from #713: show hours under 48h ("~14h"), days above ("~4.5 days"). Unit text only,
    /// the caller adds the "left" / "remaining" copy. Locale-free so the tests stay stable; the UI
    /// localises the number when it renders.
    static func label(hours: Double) -> String {
        if hours < 48 { return "~\(Int(hours.rounded()))h" }
        return "~\(String(format: "%.1f", hours / 24)) days"
    }

    // MARK: - Predictive low-battery alert policy

    /// Fire the runtime alert when the estimate drops to this many hours of remaining life. A fixed
    /// SoC threshold gives wildly different lead time per strap generation (15% is ~16 h on a 4.0 but
    /// ~1.8 days on a 5.0/MG); a runtime threshold means the same "charge it tonight" warning for both.
    static let runtimeAlertHours: Double = 24
    /// Re-arm only when the estimate recovers to this. The 12 h hysteresis band means jitter in the
    /// fitted slope around the alert line can't re-fire; only a genuine charge opens the gate again.
    static let runtimeRearmHours: Double = 36

    /// Crossing-with-hysteresis decision for the predictive alert, mirroring
    /// `BatteryNotifier.BatteryAlertPolicy.evaluate`'s shape: PERSISTED `alerted` gate in, fire
    /// decision plus next gate state out. Pure so it's `swift test`-covered here (the SoC policy
    /// lives in the app target where only xcodebuild tests reach it).
    ///
    /// `charging == nil` means unknown — the alert still fires (only a confirmed `true` suppresses
    /// it), the same null-tolerant rule as the SoC low alert: the strap reports its charge bit only
    /// every ~8 min, and a strap that never reports one should still warn.
    static func runtimeAlert(remainingHours: Double,
                                    charging: Bool?,
                                    alerted: Bool) -> (fire: Bool, newAlerted: Bool) {
        var armedOff = alerted
        if remainingHours >= runtimeRearmHours { armedOff = false }
        let fire = !armedOff && remainingHours <= runtimeAlertHours && charging != true
        if fire { armedOff = true }
        return (fire, armedOff)
    }

    // MARK: - The ~10% hardware cutoff

    /// The strap stops sampling and drops the link NEAR THIS SoC, not at 0%. Measured on a WHOOP 5.0
    /// running R22 deep-data + high-rate IMU capture: the SoC series ran 13.1% → 10.9% over 80 min and
    /// the last HR sample of the session landed 27 min after that 10.9% reading, with no reading below
    /// 10.9% ever banked. At that run's 1.65 %/h those 27 min are ~0.7 pp — the strap went dark at ~10%
    /// with ~10 pp of nominal charge still showing.
    ///
    /// This matters because `estimate` divides the FULL current SoC by the drain rate, so its
    /// `remainingHours` is time-to-**0%** and overstates usable life by `cutoffSocPct / rate` — ~6 h for
    /// that user. Any consumer asking "will the strap survive the next N hours" must ask
    /// `usableRemainingHours(…)`, never `Estimate.remainingHours`.
    ///
    /// Deliberately NOT folded into `estimate` itself: `remainingHours` feeds the Today "~X left" badge
    /// and the Kotlin twin's shared fixtures, so re-anchoring it there would change a displayed number
    /// and break documented Swift/Kotlin parity in the same commit. Kept additive instead.
    static let cutoffSocPct: Double = 10.0

    /// Runtime left before the strap goes dark at `cutoffSocPct`, derived from an estimate's
    /// time-to-0% figure. Algebraically `(currentSoc - cutoff) / rate` where `rate = currentSoc /
    /// remainingHours`, rearranged so the rate is never recovered explicitly — which also carries the
    /// #99 clamp through CONSERVATIVELY: that clamp only ever lowers `remainingHours`, so the usable
    /// figure derived from it can only be pessimistic, never optimistic. 0 at or below the cutoff.
    static func usableRemainingHours(remainingHours: Double, currentSoc: Double) -> Double {
        guard currentSoc > 0, remainingHours > 0 else { return 0 }
        return max(0, remainingHours * (currentSoc - cutoffSocPct) / currentSoc)
    }

    /// `usableRemainingHours` for a whole `Estimate` — the form callers holding `live.batteryEstimate` want.
    static func usableRemainingHours(_ estimate: Estimate) -> Double {
        usableRemainingHours(remainingHours: estimate.remainingHours, currentSoc: estimate.currentSoc)
    }

    // MARK: - Critical low-battery alert (the escalation the 15% alert can't give)

    /// SoC at which the CRITICAL "charge it now" alert fires — a second crossing below
    /// `BatteryNotifier.BatteryAlertPolicy.lowThreshold` (15%), with its own gate.
    ///
    /// Derived from `cutoffSocPct`, not picked round. The strap goes dark at ~10%, so the ENTIRE usable
    /// alert band is (10%, 15%]. A conventional 5% critical threshold is unreachable on this hardware —
    /// the strap is long dead — and even 10% is a coin flip (the lowest reading ever banked on the
    /// reference run was 10.9%, and SoC reaches this policy already rounded to an Int). 12% sits
    /// mid-band, was reliably reported on the reference run (12.4 / 12.1 / 11.9 / 11.6 / 11.4 / 11.1,
    /// the first of which rounds to 12), and still clears the 15% line by 3 pp, so it is a genuinely
    /// separate crossing rather than jitter around the same threshold.
    ///
    /// Lead time scales with how hard the user drives the strap, which is the point: at the reference
    /// run's 1.65 %/h (R22 deep-data + high-rate IMU) 12% is ~1.2 h of warning before the cutoff; on a
    /// stock 5.0 sipping ~0.35 %/h it is ~5.7 h. The 15% alert already carries the "plan to charge"
    /// message — this one carries "you are about to lose data", which is worth sending even when the
    /// runway is short.
    static let criticalSocPct = 12

    /// Re-arm the critical gate on the same genuine recovery the 15% alert uses
    /// (`BatteryAlertPolicy.lowRearmAbove` = 25), so one charge re-arms both and 11↔12% jitter can't
    /// re-fire. Its own constant so the two policies stay independently tunable.
    static let criticalRearmAbovePct = 25

    /// Crossing-with-hysteresis decision for the CRITICAL low alert, mirroring
    /// `BatteryAlertPolicy.evaluate`'s shape: persisted gate in, fire decision plus next gate state out.
    ///
    /// Deliberately a SEPARATE policy with its OWN persisted flag rather than a second branch of
    /// `BatteryAlertPolicy.evaluate`, because the failure this fixes IS the latch: the 15% alert fires
    /// once and sets `lowAlerted = true` until SoC recovers to 25%, so on the reference incident the
    /// user got one warning at 15% and then total silence across the ~3 h it took to reach the cutoff.
    /// A latched `lowAlerted` must never be able to suppress this one.
    ///
    /// `charging == nil` (unknown) still fires — only a confirmed `true` suppresses — matching the SoC
    /// low alert's null-tolerant rule: the strap reports its charge bit only every ~8 min.
    public static func criticalAlert(pct: Int,
                                     charging: Bool?,
                                     alerted: Bool) -> (fire: Bool, newAlerted: Bool) {
        var armedOff = alerted
        if pct >= criticalRearmAbovePct { armedOff = false }
        let fire = !armedOff && pct <= criticalSocPct && charging != true
        if fire { armedOff = true }
        return (fire, armedOff)
    }

    // MARK: - Bedtime night-guard ("this won't last the night")

    /// How long before habitual bedtime the night-guard window opens. Wide enough that the strap's
    /// ~8-minute battery cadence lands several readings inside it even with link churn, and that the
    /// user can still act; narrow enough that the question is genuinely about TONIGHT.
    static let bedtimeLeadHours: Double = 3.0

    /// Safety margin added on top of "wait until bedtime + tonight's sleep". Covers the slope fit's
    /// error and the gap between the learned habitual night and any given night running long.
    static let bedtimeMarginHours: Double = 1.0

    /// Floor on the number of nights behind `typicalSleepHours`. The midsleep learner's own
    /// `SleepStageTotals.habitualMinDays` (14) already gates the whole night-guard — with no learned
    /// midsleep there is no bedtime and `bedtimeAlert` returns silently — so this is a local
    /// belt-and-braces bound ensuring the duration median itself is never taken off a night or two.
    static let bedtimeMinNights = 7

    /// What tonight demands of the strap versus what it has. Returned by `bedtimeAlert` so the notifier
    /// can word the alert from real numbers and the tests can assert the arithmetic, not just the Bool.
    struct NightRunway: Equatable, Sendable {
        let hoursUntilBedtime: Double
        let sleepHours: Double
        /// `hoursUntilBedtime + sleepHours + bedtimeMarginHours`.
        let requiredHours: Double
        /// Cutoff-aware runtime (`usableRemainingHours`), NOT the raw time-to-0% estimate.
        let usableHours: Double

        init(hoursUntilBedtime: Double, sleepHours: Double,
                    requiredHours: Double, usableHours: Double) {
            self.hoursUntilBedtime = hoursUntilBedtime
            self.sleepHours = sleepHours
            self.requiredHours = requiredHours
            self.usableHours = usableHours
        }

        /// How far short the strap falls, in hours. 0 when it makes it.
        var shortfallHours: Double { max(0, requiredHours - usableHours) }
    }

    /// Typical night length (hours) for the night-guard: the MEDIAN of the recent per-night sleep
    /// durations the sleep learner already produces — `IntelligenceEngine.computeHabitualSleep`'s
    /// `nightlyHours` (TST of the longest block per LOCAL day, so naps drop out). Median rather than
    /// mean so one all-nighter, or one night the strap itself died at 0.4 h, can't shrink tonight's
    /// budget. nil under `minNights` — cold-start stays honest rather than inventing a night length.
    static func typicalSleepHours(nightlyHours: [Double],
                                         minNights: Int = bedtimeMinNights) -> Double? {
        let valid = nightlyHours.filter { $0 > 0 }
        guard valid.count >= minNights else { return nil }
        let sorted = valid.sorted()
        let n = sorted.count
        return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2
    }

    /// Decide whether to tell the user, BEFORE they go to bed, that the strap won't survive the night.
    ///
    /// This is the alert the reference incident actually needed. That user's strap had already fired
    /// both the 24 h "recharge tonight" runtime alert AND the 15% SoC alert — the device's persisted
    /// flags confirm both — and both then LATCHED, so nothing spoke again through the final descent to
    /// the cutoff, and a night of biometrics was lost. This policy is independent of both gates: it
    /// asks a different question ("does the strap clear tonight specifically?") at a moment when the
    /// answer is still actionable, so an earlier generic warning can never suppress it.
    ///
    /// Bedtime is derived from the sleep model the app ALREADY learns (#547) — `habitualMidsleepSec`
    /// minus half the typical night — never from a fixed clock band, which would fire at the wrong hour
    /// for exactly the shift/late sleepers that learner exists to serve.
    ///
    /// - Parameters:
    ///   - nowSecOfDay: local time-of-day seconds in [0, 86400).
    ///   - habitualMidsleepSec: learned midsleep as local seconds-of-day; nil at cold-start (< 14 nights).
    ///   - typicalSleepHours: from `typicalSleepHours(nightlyHours:)`; nil at cold-start.
    ///   - usableRemainingHours: cutoff-aware runtime; nil when there is no estimate at all.
    ///   - alerted: the PERSISTED once-per-night gate.
    static func bedtimeAlert(nowSecOfDay: Int,
                                    habitualMidsleepSec: Int?,
                                    typicalSleepHours: Double?,
                                    usableRemainingHours: Double?,
                                    charging: Bool?,
                                    alerted: Bool)
        -> (fire: Bool, newAlerted: Bool, runway: NightRunway?) {
        // Cold start: no learned midsleep or no duration history → there is NO honest bedtime to test
        // against. Inventing one (a fixed 23:00) would fire at the wrong hour for the late/shift
        // sleepers #547 exists for. Stay silent and leave the gate untouched; the 15% and critical SoC
        // alerts remain the safety net.
        guard let midsleep = habitualMidsleepSec,
              let sleepHours = typicalSleepHours,
              sleepHours > 0,
              (0..<secondsPerDay).contains(midsleep),
              (0..<secondsPerDay).contains(nowSecOfDay) else {
            return (false, alerted, nil)
        }
        let bedtimeSec = self.bedtimeSec(midsleepSec: midsleep, sleepHours: sleepHours)
        let hoursUntilBedtime = Double(floorMod(bedtimeSec - nowSecOfDay, secondsPerDay)) / 3600.0
        // Outside the pre-bed window — including the moment bedtime passes, when `hoursUntilBedtime`
        // wraps to ~24 — the gate RE-ARMS. That wrap is what makes this once-per-NIGHT rather than
        // once-per-discharge: each evening's window is a fresh crossing, so unlike the 15%/24 h alerts
        // this one can speak again tomorrow without needing a charge to re-arm it.
        guard hoursUntilBedtime <= bedtimeLeadHours else { return (false, false, nil) }
        // No estimate at all (no banked SoC history yet) → nothing to judge; hold the gate.
        guard let usable = usableRemainingHours else { return (false, alerted, nil) }
        // The strap must survive the wait until bedtime AND the night itself, plus the margin.
        // Anchoring to `hoursUntilBedtime` rather than a flat `sleepHours` is what keeps the whole lead
        // window honest: firing 3 h before bed genuinely demands 3 h more runtime than firing at bed.
        let required = hoursUntilBedtime + sleepHours + bedtimeMarginHours
        let runway = NightRunway(hoursUntilBedtime: hoursUntilBedtime, sleepHours: sleepHours,
                                 requiredHours: required, usableHours: usable)
        let fire = !alerted && usable < required && charging != true
        // Charging suppression must NOT consume the gate: unplug still inside the window and the alert
        // must still be able to fire (mirrors `runtimeAlert`'s contract).
        return (fire, fire ? true : alerted, runway)
    }

    /// Pre-resolved bedtime plan handed down from `GooseBedtime` so `BatteryEstimator` consumes
    /// the resolved bedtime, sleep need, and missing reason without inventing fallback arithmetic.
    struct ResolvedBedtimePlan: Equatable, Sendable {
        let bedtimeSecOfDay: Int?
        let sleepNeedHours: Double?
        let missingReason: String?

        init(bedtimeSecOfDay: Int?, sleepNeedHours: Double?, missingReason: String? = nil) {
            self.bedtimeSecOfDay = bedtimeSecOfDay
            self.sleepNeedHours = sleepNeedHours
            self.missingReason = missingReason
        }
    }

    /// Consume a pre-resolved `GooseBedtime` plan; returns nil whenever a missing reason is recorded
    /// or the resolved bedtime/need is absent, with zero fallback bedtime arithmetic.
    static func bedtimeSec(plan: ResolvedBedtimePlan) -> Int? {
        guard plan.missingReason == nil,
              let sleepHours = plan.sleepNeedHours, sleepHours.isFinite, sleepHours > 0,
              let sec = plan.bedtimeSecOfDay else {
            return nil
        }
        return floorMod(sec, secondsPerDay)
    }

    /// Pre-bed battery runway check consuming a resolved `GooseBedtime` plan directly.
    static func bedtimeAlert(nowSecOfDay: Int,
                                    plan: ResolvedBedtimePlan,
                                    usableRemainingHours: Double?,
                                    charging: Bool?,
                                    alerted: Bool)
        -> (fire: Bool, newAlerted: Bool, runway: NightRunway?) {
        guard (0..<secondsPerDay).contains(nowSecOfDay),
              let bedtime = bedtimeSec(plan: plan),
              let sleepHours = plan.sleepNeedHours else {
            return (false, alerted, nil)
        }
        let hoursUntilBedtime = Double(floorMod(bedtime - nowSecOfDay, secondsPerDay)) / 3600.0
        guard hoursUntilBedtime <= bedtimeLeadHours else { return (false, false, nil) }
        guard let usable = usableRemainingHours else { return (false, alerted, nil) }
        let required = hoursUntilBedtime + sleepHours + bedtimeMarginHours
        let runway = NightRunway(hoursUntilBedtime: hoursUntilBedtime, sleepHours: sleepHours,
                                 requiredHours: required, usableHours: usable)
        let fire = !alerted && usable < required && charging != true
        return (fire, fire ? true : alerted, runway)
    }

    /// Half the typical night in whole seconds: the distance from learned midsleep to bedtime, and from
    /// midsleep to wake. The ONE place that rounding lives, so every reader of the learned night
    /// (`bedtimeSec`, `NightStandDown.band`) derives the same edges. Callers guard `sleepHours > 0`;
    /// the Kotlin twin is `BatteryEstimator.halfNightSec`.
    static func halfNightSec(sleepHours: Double) -> Int {
        Int((sleepHours * 1800).rounded())
    }

    /// Learned bedtime as local seconds-of-day: constructs a `ResolvedBedtimePlan` for surviving
    /// learned-night callers (`NightStandDown.band`, `bedtimeAlert` compatibility header) and routes
    /// through `bedtimeSec(plan:)`.
    static func bedtimeSec(midsleepSec: Int, sleepHours: Double) -> Int {
        let resolved = floorMod(midsleepSec - halfNightSec(sleepHours: sleepHours), secondsPerDay)
        let plan = ResolvedBedtimePlan(
            bedtimeSecOfDay: resolved,
            sleepNeedHours: sleepHours > 0 ? sleepHours : nil,
            missingReason: sleepHours > 0 ? nil : "missing_sleep_need"
        )
        return bedtimeSec(plan: plan) ?? resolved
    }

    private static let secondsPerDay = 86_400

    /// Floored modulo — correct for negative operands, unlike Swift's `%`. Bedtime arithmetic wraps
    /// midnight in both directions.
    private static func floorMod(_ a: Int, _ n: Int) -> Int {
        let r = a % n
        return r < 0 ? r + n : r
    }
}
