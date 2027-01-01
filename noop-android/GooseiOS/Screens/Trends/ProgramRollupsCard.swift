import GooseAppState
import GooseBiohack
import SwiftUI

/// Program Rollups: each program's window against its own 14-day pre-program baseline (Core's
/// `ProgramResponseRollup`), mounted on the shared `ProgramCard`, then one tabular row per metric with both sides'
/// sample counts. Body weight is always a row: a measured `Δ kg (%)`, or `—` when either side has no weight log.
struct ProgramRollupReading: Sendable, Identifiable {
    struct Row: Sendable, Identifiable {
        let key: String
        let title: String
        let baseline: String
        let program: String
        let delta: String
        let counts: String
        let abstained: Bool
        /// A second line under the change (weight's percent of baseline).
        var deltaNote: String? = nil
        var id: String { key }
    }

    static let baselineDays = ProgramResponseRollup.defaultBaselineDays

    let rollup: ProgramRollupSnapshot
    let v4: ProgramRollupSnapshotV4?
    var id: String { rollup.programId }

    init(rollup: ProgramRollupSnapshot, v4: ProgramRollupSnapshotV4? = nil) {
        self.rollup = rollup
        self.v4 = v4
    }

    var kind: ProgramCardSpec.Kind {
        if rollup.trialStatusBadge != nil { return .nOf1Trial }
        let banner = (rollup.progressBanner ?? "").lowercased()
        if banner.contains("step") { return .steppedTitration }
        if banner.contains("cycle") || banner.contains("off") { return .onOffCycle }
        return .dailyStack
    }

    var cardSpec: ProgramCardSpec { ProgramCardSpec(rollup: rollup, kind: kind) }

    /// `14 days before 27 Jan 2026 · 4 days scored`.
    var baselineText: String {
        "\(Self.baselineDays) days before \(GooseFormat.isoDay(rollup.startDayIso)) · \(rollup.preProgramBaselineDays) days scored"
    }

    var adherenceText: String {
        let pct = rollup.adherencePct.flatMap { GooseFormat.number($0) }.map { "\($0)%" } ?? GooseFormat.missing
        return "Adherence \(pct) · \(rollup.dosesTaken)/\(rollup.dosesPlanned) doses · \(rollup.onProgramMetricDays) program days scored"
    }

    /// The body-weight change, kg and percent of the baseline; `nil` when either side has no logged weight.
    var weightDeltaKg: Double? { rollup.bodyWeightDelta.isAbstained ? nil : rollup.bodyWeightDeltaKg }

    var weightDeltaText: String {
        guard let kg = weightDeltaKg, let text = GooseFormat.signed(kg, digits: 1) else { return GooseFormat.missing }
        return "\(text) kg" + (weightPercentText.map { " (\($0))" } ?? "")
    }

    /// `-0.6%` of the baseline weight; nil without a measured change.
    var weightPercentText: String? {
        guard let kg = weightDeltaKg, let base = rollup.bodyWeightDelta.baselineMean, base > 0 else { return nil }
        return GooseFormat.signed(kg / base * 100, digits: 1).map { "\($0)%" }
    }

    var rows: [Row] {
        func row(_ key: String, _ title: String, _ m: MetricDeltaSnapshot, _ lane: GooseTrendLane?,
                 deltaText: String? = nil, value: (Double?) -> String?) -> Row {
            let delta = m.isAbstained ? nil : m.deltaMean
            let text = deltaText ?? (lane.map { GooseTrendLaneWords.delta(delta, $0) } ?? GooseFormat.missing)
            return Row(key: key, title: title, baseline: value(m.baselineMean) ?? GooseFormat.missing,
                       program: value(m.onProgramMean) ?? GooseFormat.missing,
                       delta: m.isAbstained ? GooseFormat.missing : text,
                       counts: "\(m.baselineSampleCount)/\(m.onProgramSampleCount)", abstained: m.isAbstained)
        }
        let kg: (Double?) -> String? = { $0.flatMap { GooseFormat.number($0, digits: 1) }.map { "\($0) kg" } }
        var out: [Row] = [
            row("hrv", GooseTrendLaneWords.shortLabel(.hrv), rollup.hrvDelta, .hrv) { GooseTrendLaneWords.compact($0, .hrv) },
            row("rhr", GooseTrendLaneWords.shortLabel(.restingHr), rollup.rhrDelta, .restingHr) {
                GooseTrendLaneWords.compact($0, .restingHr) },
            row("recovery", GooseTrendLaneWords.shortLabel(.recovery), rollup.recoveryDelta, .recovery) {
                GooseTrendLaneWords.compact($0, .recovery) },
            row("deep", GooseGlossary.stageDeep, rollup.deepDelta, .sleep) { GooseTrendLaneWords.compact($0, .sleep) },
            row("rem", GooseGlossary.stageRem, rollup.remDelta, .sleep) { GooseTrendLaneWords.compact($0, .sleep) },
        ]
        if let v4 {
            let stressFmt: (Double?) -> String? = { $0.flatMap { GooseFormat.number($0, digits: 1) } }
            let stressDelta = v4.overallStressDelta.isAbstained ? nil : v4.overallStressDelta.deltaMean.flatMap { GooseFormat.signed($0, digits: 1) }
            out.append(row("stress", "Stress", v4.overallStressDelta, nil, deltaText: stressDelta, value: stressFmt))
            let minFmt: (Double?) -> String? = { $0.flatMap { GooseFormat.number($0, digits: 0) }.map { "\($0)m" } }
            let shiftDelta = v4.overallHrNadirShiftMinDelta.isAbstained ? nil : v4.overallHrNadirShiftMinDelta.deltaMean.flatMap { GooseFormat.signed($0, digits: 0) }.map { "\($0)m" }
            out.append(row("nadirShift", "HR nadir shift", v4.overallHrNadirShiftMinDelta, nil, deltaText: shiftDelta, value: minFmt))
        }
        var weight = row("weight", "Weight", rollup.bodyWeightDelta, nil,
                         deltaText: weightDeltaKg.flatMap { GooseFormat.signed($0, digits: 1) }.map { "\($0) kg" }, value: kg)
        weight.deltaNote = weightPercentText
        out.append(weight)
        return out
    }

    var peakVsTroughSummary: String? {
        guard let pvt = v4?.peakDaysVsTroughDays else { return nil }
        var parts = ["Peak \(GooseFormatter.count(pvt.peakDayCount))d vs Trough \(GooseFormatter.count(pvt.troughDayCount))d"]
        if let ph = pvt.peakHrvMean, let th = pvt.troughHrvMean, ph.isFinite, th.isFinite {
            parts.append("HRV \(GooseFormatter.hrv(ms: ph).parts[0].number)/\(GooseFormatter.hrv(ms: th).parts[0].number) ms")
        }
        if let pr = pvt.peakRhrMean, let tr = pvt.troughRhrMean, pr.isFinite, tr.isFinite {
            parts.append("RHR \(GooseFormatter.heartRate(bpm: pr).parts[0].number)/\(GooseFormatter.heartRate(bpm: tr).parts[0].number)")
        }
        if let pc = pvt.peakRecoveryMean, let tc = pvt.troughRecoveryMean, pc.isFinite, tc.isFinite {
            parts.append("Rec \(GooseFormatter.percent(pc).parts[0].number)/\(GooseFormatter.percent(tc).parts[0].number)%")
        }
        return parts.joined(separator: " · ")
    }

    var stepRollups: [ProgramStepRollupSnapshotV4] { v4?.stepRollups ?? [] }

    var hasAnyMeasuredDelta: Bool { rows.contains { !$0.abstained } }
}

struct ProgramRollupsCard: View {
    let readings: [ProgramRollupReading]
    var onOpenProgram: ((String) -> Void)?

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            GooseNumeral(value: "Program Rollups", unit: nil,
                         type: .cardTitle(primary: "Program Rollups", secondary: "vs 14d baseline"),
                         spoken: "Program Rollups vs 14d baseline")
            if readings.isEmpty {
                GooseState(model: StateSpec(kind: .empty, message: "No programs",
                                            compact: true, emptyHint: "No programs")) { _ in }
            }
            ForEach(readings) { reading in
                VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                    ProgramCard(spec: reading.cardSpec) { _ in onOpenProgram?(reading.id) }
                    ProgramRollupTable(reading: reading)
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("trends.programRollups")
    }
}

private struct ProgramRollupTable: View {
    let reading: ProgramRollupReading

    var body: some View {
        GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
            VStack(alignment: .leading, spacing: 4) {
                Text(reading.baselineText).gooseType(.coordinate, color: .contentSecondary).monospacedDigit()
                Text(reading.adherenceText).gooseType(.coordinate, color: .contentSecondary).monospacedDigit()
                    .fixedSize(horizontal: false, vertical: true)
                HStack(spacing: 0) {
                    Text("Metric").frame(maxWidth: .infinity, alignment: .leading)
                    Text("14d base").frame(width: 66, alignment: .trailing)
                    Text("Program").frame(width: 66, alignment: .trailing)
                    Text("Δ").frame(width: 86, alignment: .trailing)
                }
                .gooseType(.coordinate, color: .contentTertiary)
                .padding(.top, 6)
                ForEach(reading.rows) { row in
                    HStack(spacing: 0) {
                        VStack(alignment: .leading, spacing: 0) {
                            Text(row.title).gooseType(.coordinate, color: .contentPrimary)
                            Text("n \(row.counts)").gooseType(.coordinate, color: .contentTertiary).monospacedDigit()
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        Text(row.baseline).frame(width: 66, alignment: .trailing)
                        Text(row.program).frame(width: 66, alignment: .trailing)
                        VStack(alignment: .trailing, spacing: 0) {
                            Text(row.abstained ? "Calibrating" : row.delta)
                            if let note = row.deltaNote, !row.abstained {
                                Text(note).gooseType(.coordinate, color: .contentSecondary).monospacedDigit()
                            }
                        }
                        .frame(width: 86, alignment: .trailing)
                    }
                    .gooseType(.tabularSmall)
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
                    .frame(minHeight: 36)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel("\(row.title): baseline \(row.baseline), program \(row.program), change \(row.abstained ? "calibrating" : row.delta), readings \(row.counts)")
                    .accessibilityIdentifier("programRollup.\(reading.id).\(row.key)")
                }
                if let pvt = reading.peakVsTroughSummary {
                    Text(pvt).gooseType(.coordinate, color: .contentSecondary).monospacedDigit()
                        .padding(.top, 4)
                }
                if !reading.stepRollups.isEmpty {
                    ForEach(reading.stepRollups, id: \.stepIndex) { step in
                        let adh = step.adherencePct.flatMap { GooseFormat.number($0) }.map { "\($0)%" } ?? GooseFormat.missing
                        Text("\(step.stepLabel) · \(step.daysInPhase)d · \(step.dosesTaken)/\(step.dosesPlanned) (\(adh))")
                            .gooseType(.coordinate, color: .contentTertiary)
                            .monospacedDigit()
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(GooseSpacing.s16)
        }
    }
}
