import Foundation
import WhoopProtocol

// SleepChallengers.swift — Clean-room shadow sleep-staging challengers & read-only A/B runner (W5.3, #67).
//
// `SleepStager.Challenger` is strictly separate from `SleepStager.Method` (`{v2, v3}`),
// so no stored preference can accidentally select an unpromoted challenger. Challengers run ONLY through
// pure `SleepStager.shadow(_:...)` / `read.sleepAbCompare` and NEVER mutate stored sleep sessions.
//
// Clean-room implementation inspired by van Hees et al. (2018) z-angle / HDCZA statistics
// (DOI: 10.1038/s41598-018-31266-z); no third-party source code or weights copied.

extension SleepStager {
    /// Shadow sleep-staging challengers (not selectable as shipped default `Method`).
    package enum Challenger: String, CaseIterable, Codable, Sendable {
        /// Clean-room adaptive 5-second z-angle window detector paired with V2 phase staging.
        case hdczaWindow = "adaptive-zangle-v1"
    }

    /// Output of the adaptive z-angle window detector (`S12`).
    package struct AdaptiveZAngleWindowResult: Equatable, Sendable {
        package let q10Deg: Double?
        package let thresholdDeg: Double?
        package let runs: [(start: Int, end: Int)]

        package static func == (lhs: AdaptiveZAngleWindowResult, rhs: AdaptiveZAngleWindowResult) -> Bool {
            lhs.q10Deg == rhs.q10Deg
                && lhs.thresholdDeg == rhs.thresholdDeg
                && lhs.runs.count == rhs.runs.count
                && zip(lhs.runs, rhs.runs).allSatisfy { $0.start == $1.start && $0.end == $1.end }
        }
    }

    /// Clean-room van Hees (2018) 5-second z-angle adaptive threshold window detector (`S12`).
    ///
    /// - Bins admissible gravity seconds (`finite`, non-zero norm) into contiguous UTC 5-s cells `[5k, 5(k+1))`,
    ///   requiring `>= 3` admissible seconds per cell.
    /// - Computes component-wise median `(gx, gy, gz)` and `z_j = atan2(gz, hypot(gx, gy)) * 180 / pi`.
    /// - Computes `v_j = |z_j - z_{j-1}|` ONLY for adjacent valid cells `k` and `k-1` (no missing bridges).
    /// - Rolling 5-minute median `m_j = median(v_{j-59}...v_j)` over present values (`>= 30`), requiring current cell valid.
    /// - Requires `>= 30` numeric `m_j`; nearest-rank `q10 = m_sorted[ceil(0.10 * n) - 1]`;
    ///   `theta = clamp(15 * q10, 0.13°, 0.50°)`.
    /// - Emits maximal contiguous runs with `m_j <= theta` and duration `>= 60 min` (`3600 s`),
    ///   ranked longest then earliest start.
    package static func detectAdaptiveZAngleWindows(
        gravity: [GravitySample],
        minDurationS: Int = 3600
    ) -> AdaptiveZAngleWindowResult {
        guard !gravity.isEmpty else {
            return AdaptiveZAngleWindowResult(q10Deg: nil, thresholdDeg: nil, runs: [])
        }
        // Group admissible gravity seconds by integer second, then into UTC 5-s cells.
        var bySec: [Int: (Double, Double, Double)] = [:]
        for g in gravity where g.x.isFinite && g.y.isFinite && g.z.isFinite {
            let norm2 = g.x * g.x + g.y * g.y + g.z * g.z
            if norm2 > 0.0 {
                bySec[g.ts] = (g.x, g.y, g.z)
            }
        }
        var byCell: [Int: [(Double, Double, Double)]] = [:]
        for (ts, v) in bySec {
            let cell = SleepProvenanceMath.floorDiv(ts, 5)
            byCell[cell, default: []].append(v)
        }
        func medianOf(_ xs: [Double]) -> Double {
            let s = xs.sorted()
            let n = s.count
            return n % 2 == 1 ? s[n / 2] : 0.5 * (s[n / 2 - 1] + s[n / 2])
        }

        // Compute z_j for cells with >= 3 admissible gravity seconds.
        var zByCell: [Int: Double] = [:]
        for (cell, vals) in byCell where vals.count >= 3 {
            let gx = medianOf(vals.map(\.0))
            let gy = medianOf(vals.map(\.1))
            let gz = medianOf(vals.map(\.2))
            let norm2 = gx * gx + gy * gy + gz * gz
            guard norm2 > 0.0 else { continue }
            zByCell[cell] = atan2(gz, hypot(gx, gy)) * 180.0 / Double.pi
        }
        guard !zByCell.isEmpty else {
            return AdaptiveZAngleWindowResult(q10Deg: nil, thresholdDeg: nil, runs: [])
        }

        // v_j = |z_j - z_{j-1}| only for adjacent valid cells.
        var vByCell: [Int: Double] = [:]
        for (cell, z) in zByCell {
            if let prev = zByCell[cell - 1] {
                vByCell[cell] = abs(z - prev)
            }
        }
        guard !vByCell.isEmpty else {
            return AdaptiveZAngleWindowResult(q10Deg: nil, thresholdDeg: nil, runs: [])
        }

        let sortedCells = vByCell.keys.sorted()
        // Rolling 60-cell (5-min) median m_j over [cell - 59 ... cell], requiring >= 30 present values and current valid.
        var mByCell: [Int: Double] = [:]
        for cell in sortedCells {
            var windowVals: [Double] = []
            windowVals.reserveCapacity(60)
            for k in (cell - 59)...cell {
                if let v = vByCell[k] { windowVals.append(v) }
            }
            if windowVals.count >= 30 {
                mByCell[cell] = medianOf(windowVals)
            }
        }
        guard mByCell.count >= 30 else {
            return AdaptiveZAngleWindowResult(q10Deg: nil, thresholdDeg: nil, runs: [])
        }

        let mSorted = mByCell.values.sorted()
        let qIdx = max(0, min(mSorted.count - 1, Int(ceil(0.10 * Double(mSorted.count))) - 1))
        let q10 = mSorted[qIdx]
        let theta = min(max(15.0 * q10, 0.13), 0.50)

        // Maximal contiguous runs of adjacent valid 5-s cells with m_j <= theta.
        let mCells = mByCell.keys.sorted()
        var qualified: [(start: Int, end: Int)] = []
        var runStartCell: Int? = nil
        var prevCell: Int? = nil

        func closeRun() {
            if let sCell = runStartCell, let eCell = prevCell {
                let startTs = sCell * 5
                let endTs = (eCell + 1) * 5
                if endTs - startTs >= minDurationS {
                    qualified.append((start: startTs, end: endTs))
                }
            }
            runStartCell = nil
            prevCell = nil
        }

        for cell in mCells {
            let val = mByCell[cell]!
            if val <= theta {
                if let p = prevCell, cell == p + 1 {
                    prevCell = cell
                } else {
                    closeRun()
                    runStartCell = cell
                    prevCell = cell
                }
            } else {
                closeRun()
            }
        }
        closeRun()

        // Rank longest duration first, then earliest start.
        qualified.sort {
            let d0 = $0.end - $0.start, d1 = $1.end - $1.start
            return d0 != d1 ? d0 > d1 : $0.start < $1.start
        }
        return AdaptiveZAngleWindowResult(q10Deg: q10, thresholdDeg: theta, runs: qualified)
    }

    /// Pure shadow runner for a challenger over raw streams. Never writes to any store.
    package static func shadow(
        _ challenger: Challenger,
        hr: [HRSample],
        rr: [RRInterval] = [],
        resp: [RespSample] = [],
        gravity: [GravitySample],
        tzOffsetSeconds: Int = 0,
        wristOff: [(start: Int, end: Int)] = [],
        bandSleepState: [(ts: Int, state: Int)] = []
    ) -> [SleepSession] {
        switch challenger {
        case .hdczaWindow:
            let hrS = hr.sorted { $0.ts < $1.ts }
            // Positive wear gate (S04 / S12): require valid HR evidence; empty HR -> no sessions.
            guard !hrS.isEmpty else { return [] }
            let detected = detectAdaptiveZAngleWindows(gravity: gravity)
            guard !detected.runs.isEmpty else { return [] }
            let baseline = hrBaseline(hrS)
            var sessions: [SleepSession] = []
            for run in detected.runs {
                let p = Period(stage: "sleep", start: run.start, end: run.end)
                guard (p.end - p.start) <= maxMainSleepSpanS else { continue }
                guard hasPositiveWear(p, hr: hrS, wristOff: wristOff) else { continue }
                guard confirmSleepWithHR(p, hr: hrS, baseline: baseline, grav: gravity) else { continue }
                let offFrac = offWristFraction(p, hr: hrS, wristOff: wristOff)
                guard offFrac < maxOffWristSleepFraction else { continue }
                let resting = sessionRestingHR(start: p.start, end: p.end, hr: hrS)
                if isDaytimeCenter(p, tzOffsetSeconds: tzOffsetSeconds) {
                    guard passesDaytimeGuard(p, restingHR: resting, baseline: baseline) else { continue }
                }
                let stages = SleepStagerV2.stageSession(
                    start: p.start, end: p.end, grav: gravity, hr: hrS, rr: rr, resp: resp
                )
                let eff = efficiency(start: p.start, end: p.end, stages: stages)
                let figures = nightFigures(start: p.start, end: p.end, hr: hrS, rr: rr)
                sessions.append(SleepSession(
                    start: p.start, end: p.end, efficiency: eff, stages: stages,
                    restingHR: figures.restingHR, avgHRV: figures.avgHRV, readings: figures.readings
                ))
            }
            return sessions.sorted { $0.start < $1.start }
        }
    }
}
