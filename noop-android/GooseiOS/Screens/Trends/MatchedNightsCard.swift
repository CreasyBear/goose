import GooseAppState
import GooseBiohack
import SwiftUI

/// Matched Nights: nights after a dose of the compound against nights in the same window with none before them, or before
/// the night before, as the core splits them (`DoseNightSplit`). Cohort sizes are always printed; a delta is
/// printed only when both cohorts reach Core's event threshold and the baseline is calibrated. Means are Core's
/// (`GooseBaselineStats`). Observational, not a trial.
struct MatchedNightsReading: Sendable {
    enum Status: Equatable, Sendable {
        case ready
        /// No Core dose-day series for this compound in this window.
        case noSeries
        case insufficient(exposed: Int, matched: Int, required: Int)
        case calibrating(nights: Int, required: Int)
        /// The rest and sick days could not be read, so no night is split.
        case notLoaded
    }

    struct Row: Sendable, Identifiable {
        let key: String
        let title: String
        let lane: GooseTrendLane
        let exposed: GooseBaselineStats
        let matched: GooseBaselineStats
        let delta: Double?
        var id: String { key }
        var deltaText: String { delta.map { GooseTrendLaneWords.delta($0, lane) } ?? GooseFormat.missing }
    }

    static let required = AlignedNightsSnapshot.requiredEvents
    static let lanes: [GooseTrendLane] = [.hrv, .restingHr, .sleep, .recovery]

    let compoundId: String?
    let days: Int
    let exposedNights: Int
    let matchedNights: Int
    /// The nights of rest and sick days, in neither cohort, as the core lists them.
    var leftOutNights = 0
    let rows: [Row]
    let status: Status

    init(model: ExposurePhysiologyModel, compoundId: String?, doses: [GooseDoseRecord], zone: PkZone, calibration: CalibrationSnapshot,
         leavingOut: Set<String>? = []) {
        self.compoundId = compoundId.map(TrendsCompoundColors.key)
        days = model.days
        guard let compoundId, model.series(compoundId) != nil,
              let split = DoseNightSplit.build(compoundId: compoundId, doses: doses, startDayIso: model.startDay.description,
                                               days: model.count, zone: zone, leavingOut: leavingOut) else {
            (exposedNights, matchedNights, rows, status) = (0, 0, [], .noSeries)
            return
        }
        guard let leftOut = split.leftOut else {
            (exposedNights, matchedNights, rows, status) = (0, 0, [], .notLoaded)
            return
        }
        leftOutNights = leftOut.count
        let exposedIdx = split.exposed, matchedIdx = split.unexposed
        exposedNights = exposedIdx.count
        matchedNights = matchedIdx.count
        let calibrated = calibration.isCalibrated
        rows = Self.lanes.compactMap { lane in
            guard let physio = model.physiology.first(where: { $0.lane == lane }) else { return nil }
            func stats(_ idx: [Int]) -> GooseBaselineStats {
                .over(idx.map { physio.values[$0].isFinite ? Double(physio.values[$0]) : nil })
            }
            let exposed = stats(exposedIdx), matched = stats(matchedIdx)
            let enough = exposed.count >= Self.required && matched.count >= Self.required
            let delta = calibrated && enough ? exposed.mean.flatMap { e in matched.mean.map { e - $0 } } : nil
            return Row(key: lane.rawValue, title: GooseTrendLaneWords.shortLabel(lane), lane: lane, exposed: exposed,
                       matched: matched, delta: delta)
        }
        let maxExposed = rows.map(\.exposed.count).max() ?? 0, maxMatched = rows.map(\.matched.count).max() ?? 0
        if !rows.contains(where: { $0.exposed.count >= Self.required && $0.matched.count >= Self.required }) {
            status = .insufficient(exposed: maxExposed, matched: maxMatched, required: Self.required)
        } else if !calibrated {
            status = .calibrating(nights: calibration.currentNights, required: calibration.requiredNights)
        } else {
            status = .ready
        }
    }

    /// `N exposed = 12 · N matched = 7`, nights in the window before any metric is dropped.
    var cohortText: String {
        if status == .notLoaded { return GooseMissing.notLoaded.text }
        return ["N exposed = \(exposedNights) · N matched = \(matchedNights)", GooseFormatter.restOrSickLeftOut(leftOutNights)]
            .compactMap { $0 }.joined(separator: " · ")
    }

    var statusText: String {
        switch status {
        case .ready: "\(days)d matched cohorts"
        case .noSeries: "No doses logged"
        case .insufficient(let e, let m, let r): "Insufficient matches · \(e)/\(r) · \(m)/\(r)"
        case .calibrating(let n, let r): "Calibrating · \(n)/\(r)"
        case .notLoaded: GooseMissing.notLoaded.text
        }
    }
}

struct MatchedNightsCard: View {
    let reading: MatchedNightsReading

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            GooseNumeral(value: "Matched Nights", unit: nil,
                         type: .cardTitle(primary: "Matched Nights",
                                          secondary: reading.compoundId.map(TrendsCompoundColors.name) ?? ""),
                         spoken: "Matched Nights")
            GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                    Text(reading.cohortText).gooseType(.tabularSmall, color: .contentPrimary)
                        .accessibilityIdentifier("matchedNights.cohorts")
                    calibrationOrEmpty
                    if reading.status != .noSeries, !reading.rows.isEmpty { table }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(GooseSpacing.s16)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("trends.matchedNights")
    }

    @ViewBuilder
    private var calibrationOrEmpty: some View {
        switch reading.status {
        case .ready, .notLoaded:
            EmptyView()
        case .noSeries:
            GooseState(model: StateSpec(kind: .empty, message: "No doses logged",
                                        compact: true, emptyHint: "No doses logged")) { _ in }
                .accessibilityIdentifier("matchedNights.status")
        case .insufficient(let exposed, let matched, let required):
            GooseState(model: StateSpec(
                kind: .statusBanner(.calibration),
                message: "Matched nights",
                compact: true,
                calibration: CoreCalibrationProgress(
                    current: min(exposed, matched),
                    required: required,
                    isMet: false,
                    arms: CoreCalibrationArms(withCount: exposed, withoutCount: matched),
                    labelKind: .alignedEvents
                )
            )) { _ in }
            .accessibilityIdentifier("matchedNights.status")
        case .calibrating(let nights, let required):
            GooseState(model: StateSpec(
                kind: .statusBanner(.calibration),
                message: "Calibrating",
                compact: true,
                calibration: CoreCalibrationProgress(current: nights, required: required, isMet: false,
                                                     labelKind: .baselineNights)
            )) { _ in }
            .accessibilityIdentifier("matchedNights.status")
        }
    }

    private var table: some View {
        GooseRow<EmptyView, EmptyView>.group(reading.rows.map(\.id)) { rowId in
            let row = reading.rows.first { $0.id == rowId }!
            let exposedMean = GooseTrendLaneWords.compact(row.exposed.mean, row.lane) ?? GooseFormat.missing
            let matchedMean = GooseTrendLaneWords.compact(row.matched.mean, row.lane) ?? GooseFormat.missing
            let maxSpan = max(1.0, abs(row.delta ?? 0) * 1.5)
            GooseRow(model: RowSpec(
                mode: .compact,
                title: row.title,
                subtitle: "Exposed \(exposedMean) (n=\(row.exposed.count)) · Matched \(matchedMean) (n=\(row.matched.count))",
                accessory: .value(row.deltaText),
                microTrack: .delta(value: row.delta, domain: -maxSpan...maxSpan, neutralZero: 0,
                                   signal: GooseSeriesTint(role: TrendsScreen.role(row.lane))),
                disclosureDetail: "Observational: nights matched by window and washout in the same \(reading.days)-day window."
            )) { EmptyView() } trailing: { EmptyView() } send: { _ in }
            .accessibilityIdentifier("matchedNights.row.\(row.key)")
        }
    }
}
