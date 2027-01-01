import GooseAppState
import GooseBiohack
import GooseCore
import SwiftUI

/// Aligned Nights for one compound, any compound: Core's `AlignedNightsSnapshot` read as `Night -2 … 0 … +2` on the
/// `04:00` biological night, with the sample count always printed and every delta withheld below the Core threshold.
/// The trigger is a plain compound id from the wearer's history; there is no list of "supported" compounds.
struct AlignedNightsCompoundReading: Sendable {
    enum Status: Equatable, Sendable {
        case ready
        /// Fewer dose nights than Core requires: nothing is drawn and no delta is printed.
        case insufficient(events: Int, required: Int)
        /// Enough dose nights, but the personal baseline is still seeding: values only, no deltas.
        case calibrating(nights: Int, required: Int)
        /// The rest and sick days could not be read, so no night is compared.
        case notLoaded
    }

    struct Row: Sendable, Identifiable {
        let key: String
        let title: String
        let lane: GooseTrendLane
        /// One value per offset in `offsets`, `nil` where no dose night carried one.
        let values: [Double?]
        let delta: Double?
        var id: String { key }
        var deltaText: String { delta.map { GooseTrendLaneWords.delta($0, lane) } ?? GooseFormat.missing }
    }

    static let offsets = Array(-AlignedNightsSnapshot.radius...AlignedNightsSnapshot.radius)
    static let dayMs: Int64 = 86_400_000

    let compoundId: String
    let snapshot: AlignedNightsSnapshot
    let status: Status
    let latest: (epochSec: Int64, night: PkLocalDate)?
    let timeZone: TimeZone

    init(history: TrendsHistory, compoundId: String) {
        self.compoundId = TrendsCompoundColors.key(compoundId)
        snapshot = history.aligned(compoundId)
        latest = history.latestNightZero(compoundId)
        timeZone = history.timeZone
        if history.nightsNotLoaded {
            status = .notLoaded
        } else if snapshot.isAbstained || snapshot.eventCount < snapshot.requiredEvents {
            status = .insufficient(events: snapshot.eventCount, required: snapshot.requiredEvents)
        } else if !history.calibration.isCalibrated {
            status = .calibrating(nights: history.calibration.currentNights, required: history.calibration.requiredNights)
        } else {
            status = .ready
        }
    }

    var name: String { TrendsCompoundColors.name(compoundId) }

    /// `n = 40 dose nights · needs 3`: always printed, whatever the status.
    var countText: String {
        if status == .notLoaded { return GooseMissing.notLoaded.text }
        return "n = \(snapshot.eventCount) dose \(snapshot.eventCount == 1 ? "night" : "nights") · needs \(snapshot.requiredEvents)"
    }

    /// The nights around a dose night that the core left out, as it counts them; nil when none were.
    var leftOutText: String? { snapshot.leftOut.flatMap(GooseFormatter.restOrSickLeftOut) }

    var statusText: String {
        switch status {
        case .ready: "Night 0 vs prior nights"
        case .notLoaded: GooseMissing.notLoaded.text
        case .insufficient(let events, let required):
            "Insufficient events · \(events)/\(required)"
        case .calibrating(let nights, let required):
            "Calibrating · \(nights)/\(required)"
        }
    }

    /// `Last dose 8 Mar 02:15 · Night 0 = 8 Mar`: the day the first sleep after the latest dose ended.
    var nightZeroText: String? {
        guard let latest else { return nil }
        let day = GooseFormat.isoDay(latest.night.description)
        return "Last dose \(GooseFormat.day(latest.epochSec, timeZone)) \(GooseFormat.clock24(latest.epochSec, timeZone)) · Night 0 = \(day) (first sleep after it)"
    }

    /// The table rows; empty while abstaining. Deltas only once the baseline is calibrated.
    var rows: [Row] {
        if case .insufficient = status { return [] }
        if status == .notLoaded { return [] }
        guard !snapshot.nights.isEmpty else { return [] }
        let ready = status == .ready
        func values(_ path: KeyPath<AlignedNightsSnapshot.Night, Double?>) -> [Double?] {
            Self.offsets.map { offset in snapshot.nights.first { $0.offset == offset }?[keyPath: path] }
        }
        return [
            Row(key: "hrv", title: GooseTrendLaneWords.shortLabel(.hrv), lane: .hrv, values: values(\.hrvMs),
                delta: ready ? snapshot.hrvDeltaMs : nil),
            Row(key: "rhr", title: GooseTrendLaneWords.shortLabel(.restingHr), lane: .restingHr,
                values: values(\.restingHrBpm), delta: ready ? snapshot.rhrDeltaBpm : nil),
            Row(key: "sleep", title: GooseTrendLaneWords.shortLabel(.sleep), lane: .sleep, values: values(\.sleepMinutes),
                delta: ready ? snapshot.sleepDeltaMinutes : nil),
            Row(key: "recovery", title: GooseTrendLaneWords.shortLabel(.recovery), lane: .recovery,
                values: values(\.recoveryPct), delta: nil),
        ]
    }

    var scoredText: String {
        let counts = Self.offsets.map { offset in snapshot.nights.first { $0.offset == offset }?.scoredEvents ?? 0 }
        return "scored per night " + counts.map(String.init).joined(separator: " · ")
    }

    /// The aligned curves; nil while abstaining, so no ribbon is ever drawn through too few nights.
    func plotSpec(role: GooseSeriesTint) -> CompositePlotSpec? {
        let rows = rows
        guard !rows.isEmpty else { return nil }
        let domain = Int64(Self.offsets.first ?? -2) * Self.dayMs...Int64(Self.offsets.last ?? 2) * Self.dayMs
        let lanes = rows.filter { $0.lane != .recovery }.map { row -> CompositePlotSpec.Lane in
            let samples = zip(Self.offsets, row.values).map { offset, value in
                PlotSpec.Sample(utcMs: Int64(offset) * Self.dayMs, value: value, source: row.key, unit: GooseTrendLaneWords.unit(row.lane))
            }
            let signal: GooseColorRole = row.lane == .restingHr ? .signalNeutralSilver : TrendsScreen.role(row.lane)
            // A fixed minimum span per metric keeps a ±0.1 ms wobble from being stretched to the full lane height.
            let finite = row.values.compactMap { $0 }
            let centre = GooseBaselineStats.mean(finite) ?? 0
            let floor = Self.minimumSpan(row.lane) / 2
            let span = Swift.max(floor, ((finite.max() ?? centre) - (finite.min() ?? centre)) / 2)
            let scale = PlotSpec.EnvelopeBand(points: [.init(epochMs: domain.lowerBound, low: centre - span, high: centre + span),
                                                       .init(epochMs: domain.upperBound, low: centre - span, high: centre + span)],
                                              signal: signal, alpha: 0.001)
            return CompositePlotSpec.Lane(id: row.key, title: row.title, plot: PlotSpec(
                mode: .line, domain: domain, lanes: [PlotSpec.Lane(samples: samples, signal: signal, showsEndpoint: false)],
                spoken: row.title, envelopeBands: [scale]))
        }
        return CompositePlotSpec(
            domain: domain, lanes: lanes,
            markers: [PlotSpec.VerticalMarker(epochMs: 0, label: "Night 0 · \(name)", tint: role, dashed: true, pillAtTop: true)],
            axisFormat: .calendarDays, axisLabels: Self.offsets.map { $0 == 0 ? "0" : ($0 > 0 ? "+\($0)" : "\($0)") },
            timeZone: .gmt, spoken: "\(name) aligned nights, \(countText)")
    }

    /// The smallest vertical span a lane is drawn over: HRV 20 ms, RHR 10 bpm, sleep 90 min, recovery 20 %.
    static func minimumSpan(_ lane: GooseTrendLane) -> Double {
        switch lane {
        case .hrv: 20
        case .restingHr: 10
        case .sleep: 90
        case .recovery, .spo2: 20
        }
    }

    /// A table cell: sleep as `6:56` so five nights fit one row at 375 pt; the rest as the lane words them.
    static func cell(_ value: Double?, _ lane: GooseTrendLane) -> String {
        guard let value, value.isFinite else { return GooseFormatter.noValue }
        switch lane {
        case .sleep: return GooseFormatter.compactSleep(minutes: value)
        case .recovery, .spo2: return GooseFormatter.percent(value).text
        case .hrv: return GooseFormatter.hrv(ms: value).parts[0].number
        case .restingHr: return GooseFormatter.heartRate(bpm: value).parts[0].number
        }
    }

    static func offsetLabel(_ offset: Int) -> String { offset == 0 ? "0" : (offset > 0 ? "+\(offset)" : "\(offset)") }
}
