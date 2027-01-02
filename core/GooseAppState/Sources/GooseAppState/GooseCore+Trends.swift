import Foundation
import GooseBiohack
import StrandAnalytics

/// Window domains deliberately do not share a raw day-count parameter.
public enum TrendsSpan: Int, Sendable { case short = 21, long = 90 }
public enum ExposureSpan: Int, Sendable { case month = 30, quarter = 90 }
public enum DoseSpan: Int, Sendable { case week = 7, month = 30 }

public struct TrendsQuery: Sendable {
    public let input: TrendsInputs
    public let snapshot: TrendsSnapshot
    public let window: TrendsSpan
    public let compoundId: String?

    public init(input: TrendsInputs, snapshot: TrendsSnapshot, window: TrendsSpan, compoundId: String?) {
        self.input = input
        self.snapshot = snapshot
        self.window = window
        self.compoundId = compoundId.map(DoseDueSlots.canonicalCompoundId)
    }
}

public struct TrendsRead: Sendable {
    public let window: TrendsSpan
    public let endDayIso: String
    public let compoundId: String?
    public let lanes: [TrendsSnapshot.Lane]
    public let strain: TrendsSnapshot.Series?
    public let overlays: [TrendsSnapshot.Overlay]
    public let comparisonsAvailable: Bool
    public let weekMinimum: Int
    public let alignment: AlignedNightsSnapshot?
}

public func trends(_ request: TrendsQuery) async throws -> TrendsRead {
    let input = request.input, snapshot = request.snapshot
    guard input.endDayIso == snapshot.endDayIso, let end = PkLocalDate(iso: input.endDayIso) else {
        throw GooseSnapshotError.invalid("Trends anchor")
    }
    let days = request.window.rawValue
    let first = end.plusDays(Int64(1 - days))
    let range = first.description...end.description
    let lanes = snapshot.lanes(days: days)
    guard lanes.allSatisfy({ $0.startDayIso == first.description && $0.values.values.count == days && $0.rolling7.values.count == days })
    else { throw GooseSnapshotError.invalid("Trends series") }
    let excluded = input.daysLeftOutUnread ? nil : snapshot.daysLeftOut.map(Set.init)
    let alignment = request.compoundId.map { id in
        // Slice by the morning assessed, including the dose on the eve of the first day.
        let doses = input.doses.filter {
            range.contains(DoseDueSlots.nightDay(afterDoseOn: $0.logicalDay(or: input.zone.pkZone)).description)
        }
        let byDay = Dictionary(input.days.filter { range.contains($0.dayIso) }.map { ($0.dayIso, $0) },
                               uniquingKeysWith: { _, later in later })
        return AlignedNightsSnapshot.build(compoundId: id, doses: doses, days: Array(byDay.values),
                                           zone: input.zone.pkZone, leavingOut: excluded?.filter { range.contains($0) })
    }
    return TrendsRead(window: request.window, endDayIso: input.endDayIso, compoundId: request.compoundId,
                      lanes: lanes, strain: snapshot.series.first { $0.metric == .strain && $0.days == days },
                      overlays: snapshot.overlays.filter { $0.days == days },
                      comparisonsAvailable: excluded != nil, weekMinimum: MeanStretch.week.daysNeeded, alignment: alignment)
}

public struct ExposureQuery: Sendable {
    public let input: TrendsInputs
    public let window: ExposureSpan
    public let compoundId: String
    public init(input: TrendsInputs, window: ExposureSpan, compoundId: String) {
        self.input = input
        self.window = window
        self.compoundId = DoseDueSlots.canonicalCompoundId(compoundId)
    }
}

public struct ExposureRead: Sendable {
    public let window: ExposureSpan
    public let endDayIso: String
    public let compoundId: String
    public let summary: PkBiometricOverlaySummary?
    public let comparisonsAvailable: Bool
}

public func levelsAgainstMeasurements(_ request: ExposureQuery) async throws -> ExposureRead {
    let input = request.input
    guard let end = PkLocalDate(iso: input.endDayIso), !request.compoundId.isEmpty else {
        throw GooseSnapshotError.invalid("Exposure request")
    }
    let resolver = GooseCompoundResolver(customCompounds: input.customCompounds, compoundOverrides: input.compoundOverrides)
    let doses = try input.doses.map { try $0.pkInput() }
    let groups = GoosePkSampling.groupByCompound(doses, customCompounds: resolver.customCompounds, compoundOverrides: resolver.overrides)
    let group = groups.first { $0.spec.id == resolver.canonicalId(request.compoundId) && GoosePkSampling.isDrawn($0.spec) }
    let summary = try group.map { group in
        try TrendsSnapshot.biometricOverlay(input, spec: group.spec, doses: group.doses,
                                            from: end.plusDays(Int64(1 - request.window.rawValue)), through: end)
    }
    return ExposureRead(window: request.window, endDayIso: input.endDayIso, compoundId: request.compoundId,
                        summary: summary, comparisonsAvailable: !input.daysLeftOutUnread)
}

public struct DoseWeekQuery: Sendable {
    public let input: TrendsInputs
    public let window: DoseSpan
    public let compoundId: String?
    public init(input: TrendsInputs, window: DoseSpan, compoundId: String?) {
        self.input = input
        self.window = window
        self.compoundId = compoundId.map(DoseDueSlots.canonicalCompoundId)
    }
}

public struct DoseWeekRead: Sendable {
    public struct Entry: Sendable {
        public let doseDay: String
        public let doses: [GooseDoseRecord]
        public let nightDay: String
        public let outcome: TrendsInputs.Day?
        public let pending: Bool
        public let excluded: Bool
    }
    public let window: DoseSpan
    public let compoundId: String?
    public let entries: [Entry]
    public let comparisonsAvailable: Bool
}

public func nightsAfterDoses(_ request: DoseWeekQuery) async throws -> DoseWeekRead {
    let input = request.input
    guard let end = PkLocalDate(iso: input.endDayIso) else { throw GooseSnapshotError.invalid("Dose week anchor") }
    let days = Dictionary(input.days.map { ($0.dayIso, $0) }, uniquingKeysWith: { _, later in later })
    let doses = Dictionary(grouping: input.doses) { $0.logicalDay(or: input.zone.pkZone).description }
    let entries = DoseNights.window(endingOn: end, days: request.window.rawValue).map { day in
        let night = DoseDueSlots.nightDay(afterDoseOn: day).description
        let pending = night > input.endDayIso || days[night]?.nightIsOpen == true
        let excluded = input.daysLeftOut.contains(night)
        return DoseWeekRead.Entry(doseDay: day.description, doses: doses[day.description] ?? [], nightDay: night,
                                  outcome: pending || excluded || input.daysLeftOutUnread ? nil : days[night]?.finished,
                                  pending: pending, excluded: excluded)
    }
    return DoseWeekRead(window: request.window, compoundId: request.compoundId, entries: entries,
                        comparisonsAvailable: !input.daysLeftOutUnread)
}

public struct NightComparisonQuery: Sendable {
    public let selection: TrendsQuery
    public let span: DoseSpan
    public let sdnnMs: [String: Double]
    public init(selection: TrendsQuery, span: DoseSpan = .month, sdnnMs: [String: Double] = [:]) {
        self.selection = selection
        self.span = span
        self.sdnnMs = sdnnMs
    }
}

public struct NightComparisonRead: Sendable {
    public struct Series: Sendable {
        public let lane: GooseTrendLane
        public let isSDNN: Bool
        public let values: [Float]
        public let shifts: [RegimeShifts.Shift]
    }
    public let selection: TrendsRead
    public let series: [Series]
    public let changes: [GooseTrendLane: MonthChange]
}

public func nightComparisons(_ request: NightComparisonQuery) async throws -> NightComparisonRead {
    let selection = try await trends(request.selection)
    let input = request.selection.input
    guard let end = PkLocalDate(iso: input.endDayIso) else { throw GooseSnapshotError.invalid("Comparison anchor") }
    let axis = DoseNights.window(endingOn: end, days: selection.window.rawValue)
    let open = Set(input.days.filter(\.nightIsOpen).map(\.dayIso))
    var series: [NightComparisonRead.Series] = []
    var changes: [GooseTrendLane: MonthChange] = [:]
    for lane in selection.lanes where selection.comparisonsAvailable {
        let key = lane.lane
        let compared = request.selection.snapshot.compared(lane.values.values, from: lane.startDayIso)
        let readings = axis.enumerated().map { index, day -> Float in
            open.contains(day.description) ? .nan : compared[index]
        }
        if let metric = key.metric {
            let sdnn = axis.map { request.sdnnMs[$0.description].map { Float($0) } ?? .nan }
            let split = key == .hrv && sdnn.contains(where: \.isFinite)
            let excluded = Set(input.daysLeftOut)
            for alternate in split ? [false, true] : [false] {
                let values = readings.indices.map { i -> Float in
                    guard split else { return readings[i] }
                    if !alternate { return sdnn[i].isFinite ? .nan : readings[i] }
                    let day = axis[i].description
                    return open.contains(day) || excluded.contains(day) ? .nan : sdnn[i]
                }
                series.append(.init(lane: key, isSDNN: alternate, values: values,
                                    shifts: RegimeShifts.detect(values: values, metric: metric, maxShifts: .max)))
            }
        }
        let values = input.days.map { row in
            (day: row.dayIso, value: key.metric.map { $0.value(row.finished) } ?? TrendsSnapshot.spo2(row.finished))
        }
        changes[key] = MonthChange.over(values, through: input.endDayIso, leavingOut: Set(input.daysLeftOut),
                                         recent: request.span == .week ? .week : .month,
                                         earlier: request.span == .week ? .month : .quarter)
    }
    return NightComparisonRead(selection: selection, series: series, changes: changes)
}
