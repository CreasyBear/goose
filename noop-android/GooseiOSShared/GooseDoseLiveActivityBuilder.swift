import Foundation
import GooseAppState
import GooseBiohack

/// The Dose Live Activity's payload (arch §4.4), built where the store is open and free of ActivityKit, so every rule here
/// runs under unit tests on any host: the latest logged dose's on-board curve as 48 normalised samples, the next due
/// window from `DoseDueSlots`, and the same redaction the dose widget uses. The renderer only draws what this precomputed;
/// nothing on the Lock Screen or in the Dynamic Island needs a timer or a further update until the next local change.
/// With names hidden, the curve's shape and length (up to 6 half-lives) still show: a weak kinetic hint, accepted (arch §4.4).
enum GooseDoseLiveActivityBuilder {
    struct Payload: Sendable, Equatable {
        let attributes: GooseDoseActivityAttributes
        let state: GooseDoseActivityAttributes.ContentState

        /// Older activities can outlive a preference change or a process. Apply
        /// privacy before any region can use their labels, tint or Log parameters.
        func presented(hidden: Bool, isStale: Bool) -> Payload {
            let privateDisplay = hidden || attributes.compoundId.isEmpty
            var body = state
            if privateDisplay {
                if body.scheduleId?.hasPrefix("dose-") != true {
                    body.scheduleId = nil
                    body.dayIso = nil
                }
                body.peakCanonical = 0
                body.unitSymbol = ""
                body.dueLabel = nil
                body.notice = GooseTakeNotice.allCases.first { $0.text == body.notice }?.text
            }
            if isStale || privateDisplay || body.dueLabel?.isEmpty != false || body.dueCard?.isEmpty != false ||
                body.scheduleId?.isEmpty != false || body.dayIso?.isEmpty != false || !body.isWithinPayloadBudget {
                body.dueCard = nil
                body.dueLabel = nil
            }
            let safe = GooseDoseActivityAttributes(compoundId: "", colorSlot: 0, doseLabel: hiddenLabel)
            return Payload(attributes: privateDisplay ? safe : attributes, state: body)
        }
    }

    /// `doseLabel` while names are hidden (the default): no compound, amount or schedule id leaves the store.
    static let hiddenLabel = "Scheduled dose"
    /// `doseLabel` is cut to this many characters and this many UTF-8 bytes, whichever binds first, so a long custom
    /// compound name (or one of heavily combined graphemes) cannot make the attributes too large for `Activity.request`.
    static let maxLabelCharacters = 64
    static let maxLabelUTF8Bytes = 128
    /// The curve ends where the on-board amount falls back below this share of its peak.
    static let tailFraction = 0.05
    /// The engine's sampling step before resampling to `GooseDoseActivityAttributes.curvePoints`.
    static let stepSec: Int64 = 300
    /// The curve is evaluated over 6 half-lives, at least an hour and at most three days. A longer one is cut there (`ContentState.isCut`).
    static let minHorizonSec: Int64 = 3_600
    static let maxHorizonSec: Int64 = 72 * 3_600

    /// The payload for the latest dose at or before `nowSec` whose compound has a systemic curve (Bateman or bimodal);
    /// nil when there is none or its curve has already faded (`nowSec >= curveEnd`). Earlier doses of the same compound
    /// stay in the curve, so a second dose lifts it. `token` is `GooseDosePrefs.scheduleToken` and `card` its `card`; `compoundPlaces` is the
    /// store's, which gives the curve its colour on every page.
    static func build(doses: [PkDoseInput], spec: (String) -> PkCompoundSpec?, nowSec: Int64, due: DoseDueState?,
                      hideCompoundNames hide: Bool, token: (String) -> String, card: (DueDose) -> String, compoundPlaces: [String: Int] = [:],
                      notice: GooseTakeNotice? = nil, generation: Int64? = nil) -> Payload? {
        // A dose whose amount the model cannot use is in no curve and names none (`PkCompoundSpec.usable`). One of 0 has no curve either,
        // and would take away the one of the dose before it (doses-128).
        func solved(_ dose: PkDoseInput) -> PkDoseInput? {
            spec(dose.compoundId).flatMap { $0.usable([dose]).doses.first }.flatMap { $0.quantity.amount > 0 ? $0 : nil }
        }
        let taken = doses.filter { $0.takenAtEpochSec <= nowSec && solved($0) != nil }
        guard let primary = taken.filter({ spec($0.compoundId).map(isSystemic) ?? false }).max(by: { $0.takenAtEpochSec < $1.takenAtEpochSec }),
              let compound = spec(primary.compoundId) else { return nil }
        let same = taken.filter { spec($0.compoundId)?.id == compound.id }.compactMap(solved)
        let start = primary.takenAtEpochSec
        let span = (compound.halfLifeHours ?? 12) * 6 * 3_600
        guard span.isFinite, start <= Int64.max - maxHorizonSec else { return nil }
        let horizon = Int64(min(max(span.rounded(), Double(minHorizonSec)), Double(maxHorizonSec)))
        guard case .systemicMass(let curve)? = try? PkEngine.evaluateCurve(compound: compound, doses: same, startEpochSec: start,
                                                                          endEpochSec: start + horizon, stepSec: stepSec,
                                                                          clearBelowThresholdCanonical: .none) else { return nil }
        let points = curve.points.map { (sec: $0.epochSec, value: $0.centralCanonical) }
        guard let end = tailEnd(points), nowSec < end else { return nil }
        let window = points.filter { $0.sec <= end }
        // The peak is the curve's own. The samples stand half an hour and more apart, and can miss it.
        guard let (samples, _) = normalized(resample(window, from: start, to: end)),
              let peak = window.map(\.value).filter(\.isFinite).max(), let last = points.last else { return nil }
        let isCut = horizon == maxHorizonSec && last.value.isFinite && last.value >= peak * tailFraction

        var state = GooseDoseActivityAttributes.ContentState(
            onBoardCurve: samples, curveStart: date(start), curveEnd: date(end),
            peakCanonical: hide ? 0 : peak, unitSymbol: hide ? "" : canonicalUnit(compound.unitFamily).symbol,
            isCut: isCut ? true : nil)
        if let due {
            if let takeable = due.takeable, due.unreadable.isEmpty {
                state.nextWindowStart = date(takeable.dueAtSec)
                state.nextWindowEnd = date(takeable.dueAtSec + DoseDueSlots.overdueAfterSec)
                state.scheduleId = token(takeable.scheduleId)
                state.dayIso = due.dayIso
                state.dueLabel = hide ? nil : label(takeable.compoundName, takeable.quantity)
                // A hidden dose is not on the card, so the card cannot log it.
                state.dueCard = hide ? nil : card(takeable)
                if state.dueCard?.isEmpty == true { state.dueCard = nil; state.dueLabel = nil }
            } else if let at = due.due.first?.dueAtSec ?? due.next?.atSec {
                state.nextWindowStart = date(at)
                state.nextWindowEnd = date(at + DoseDueSlots.overdueAfterSec)
            }
        }
        state.sourceGeneration = generation
        state.notice = notice?.text
        let attributes = hide
            ? GooseDoseActivityAttributes(compoundId: "", colorSlot: 0, doseLabel: hiddenLabel)
            : GooseDoseActivityAttributes(compoundId: compound.id, colorSlot: compoundPlaces[compound.id],
                                          doseLabel: label(compound.name, primary.quantity))
        return fitted(state).map { Payload(attributes: attributes, state: $0) }
    }

    /// `values` scaled so the largest is 65535 (rounded half up), with its peak; nil when nothing is above zero. Negative,
    /// NaN and infinite samples count as 0.
    static func normalized(_ values: [Double]) -> (curve: [UInt16], peak: Double)? {
        let clean = values.map { $0.isFinite && $0 > 0 ? $0 : 0 }
        guard let peak = clean.max(), peak > 0 else { return nil }
        return (clean.map { UInt16(min(($0 / peak * 65_535).rounded(.toNearestOrAwayFromZero), 65_535)) }, peak)
    }

    /// `GooseDoseActivityAttributes.curvePoints` evenly spaced samples of `points` from `start` to `end`, linearly
    /// interpolated (0 outside the sampled span).
    static func resample(_ points: [(sec: Int64, value: Double)], from start: Int64, to end: Int64,
                         count: Int = GooseDoseActivityAttributes.curvePoints) -> [Double] {
        guard count > 1, end > start, !points.isEmpty else { return Array(repeating: 0, count: max(count, 0)) }
        var j = 0
        return (0..<count).map { k in
            let t = Double(start) + Double(end - start) * Double(k) / Double(count - 1)
            while j + 1 < points.count, Double(points[j + 1].sec) < t { j += 1 }
            let a = points[j]
            guard Double(a.sec) <= t else { return 0 }
            guard j + 1 < points.count else { return Double(a.sec) == t ? a.value : 0 }
            let b = points[j + 1]
            let f = (t - Double(a.sec)) / Double(b.sec - a.sec)
            return a.value + (b.value - a.value) * f
        }
    }

    /// The last sample at or above `tailFraction` of the peak, or nil when the curve never rises.
    static func tailEnd(_ points: [(sec: Int64, value: Double)]) -> Int64? {
        guard let peak = points.map(\.value).filter(\.isFinite).max(), peak > 0, let first = points.first else { return nil }
        let last = points.last { $0.value.isFinite && $0.value >= peak * tailFraction } ?? first
        return max(last.sec, first.sec + stepSec)
    }

    /// Drops the optional window fields, then shortens the unit, if the state would ever exceed the payload budget.
    static func fitted(_ state: GooseDoseActivityAttributes.ContentState) -> GooseDoseActivityAttributes.ContentState? {
        var state = state
        if state.isWithinPayloadBudget { return state }
        state.nextWindowStart = nil
        state.nextWindowEnd = nil
        state.scheduleId = nil
        state.dayIso = nil
        state.dueLabel = nil
        state.dueCard = nil
        state.notice = nil
        if state.isWithinPayloadBudget { return state }
        state.unitSymbol = String(state.unitSymbol.prefix(8))
        return state.isWithinPayloadBudget ? state : nil
    }

    /// "Caffeine · 200 mg", the name shortened with an ellipsis, whole graphemes only, so the label stays within
    /// `maxLabelCharacters` and `maxLabelUTF8Bytes`. The amount is kept whenever it fits beside the ellipsis; a grapheme
    /// too large for the room left is dropped rather than split.
    static func label(_ name: String, _ quantity: DoseQuantity) -> String {
        func fits(_ s: String) -> Bool { s.count <= maxLabelCharacters && s.utf8.count <= maxLabelUTF8Bytes }
        let amount = " · \(quantity.exactText)"
        if fits(name + amount) { return name + amount }
        let keepsAmount = fits("…" + amount)
        let tail = keepsAmount ? "…" + amount : "…"
        var head = ""
        for grapheme in keepsAmount ? name : name + amount {
            guard fits(head + String(grapheme) + tail) else { break }
            head.append(grapheme)
        }
        return head + tail
    }

    private static func isSystemic(_ spec: PkCompoundSpec) -> Bool {
        switch spec.model {
        case .bateman1Comp, .bimodalRelease: true
        default: false
        }
    }

    private static func canonicalUnit(_ family: UnitFamily) -> DoseUnit {
        switch family {
        case .mass: .mg
        case .volume: .ml
        case .activity: .iu
        }
    }

    private static func date(_ sec: Int64) -> Date { Date(timeIntervalSince1970: TimeInterval(sec)) }
}
