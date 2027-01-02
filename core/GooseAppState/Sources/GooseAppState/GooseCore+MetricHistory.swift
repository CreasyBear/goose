import Foundation
import GooseBiohack
import StrandAnalytics
import StrandCore

/// An admitted reader and a single capture of the session clock. Dates are logical
/// day keys, never midnight instants reconstructed using the viewer's current zone.
public struct MetricHistoryQuery: Sendable {
    public let reader: StoreReader
    public let metric: MetricDescriptor
    public let through: PkLocalDate
    public let days: Int
    public let now: Date
    public let timeZone: TimeZone
    public let personalBaseline: Bool
    public let doseDays: Set<PkLocalDate>

    public init(reader: StoreReader, metric: MetricDescriptor, through: PkLocalDate, days: Int,
                now: Date, timeZone: TimeZone, personalBaseline: Bool = true, doseDays: Set<PkLocalDate> = []) {
        self.reader = reader
        self.metric = metric
        self.through = through
        self.days = days
        self.now = now
        self.timeZone = timeZone
        self.personalBaseline = personalBaseline
        self.doseDays = doseDays
    }
}

public struct MetricHistoryRead: Sendable {
    public let metric: MetricDescriptor
    public let through: PkLocalDate
    public let days: Int
    public let timeZone: TimeZone
    public let points: [CoreRead.Point]
    public let recovery: [String: Double]
    public let doseDays: Set<PkLocalDate>
    public let mean: Double?
    public let changeFromWeek: Double?
    public let usual: UsualRange?
    public let highest: CoreRead.Point?
    public let lowest: CoreRead.Point?
    public let comparisonUnavailable: Bool

    private init(metric: MetricDescriptor, through: PkLocalDate, days: Int, timeZone: TimeZone,
                 series: [CoreRead.Point], recovery: [CoreRead.Point], doseDays: Set<PkLocalDate>,
                 exclusions: Set<String>?) {
        self.metric = metric
        self.through = through
        self.days = days
        self.timeZone = timeZone
        let first = through.plusDays(1 - Int64(days))
        let end = through.description
        let window = first.description...end
        self.doseDays = doseDays.filter { (first...through).contains($0) }
        self.recovery = Dictionary(recovery.filter { window.contains($0.day) && $0.value.isFinite }
            .map { ($0.day, $0.value) }, uniquingKeysWith: { _, last in last })

        // Keep one point per date even after replay. A gap never pulls an older
        // reading into the displayed window, or substitutes for its final day.
        let dated = Dictionary(series.filter {
            $0.day <= end && PkLocalDate(iso: $0.day) != nil && $0.value.isFinite
        }.map { ($0.day, $0) }, uniquingKeysWith: { _, last in last })
        var history = dated.values.sorted { $0.day < $1.day }
        if metric.key == "skin_temp", let latest = history.last {
            let kind = SkinTempDisplay.kind(of: latest.value)
            history = history.filter { SkinTempDisplay.kind(of: $0.value) == kind }
        }
        points = history.filter { window.contains($0.day) }
        highest = points.max { $0.value < $1.value }
        lowest = points.min { $0.value < $1.value }
        comparisonUnavailable = exclusions == nil
        guard let exclusions else {
            mean = nil
            changeFromWeek = nil
            usual = nil
            return
        }
        let finished = history.filter { !$0.isOpen && !exclusions.contains($0.day) }
        func average(from: String, through: String, length: Int) -> Double? {
            let stretch: MeanStretch = MetricCatalog.measuredByHand.contains(metric.key)
                ? .byHand(days: length) : .byStrap(days: length)
            return stretch.mean(finished.filter { (from...through).contains($0.day) }.map(\.value))
        }
        mean = average(from: first.description, through: end, length: days)
        let week = average(from: through.plusDays(-7).description, through: through.plusDays(-1).description, length: 7)
        changeFromWeek = dated[end].flatMap { point in week.map { point.value - $0 } }
        usual = metric.key == "spo2" ? nil : GooseBaselineStats.usualRange(
            finished.map { (day: $0.day, value: $0.value) }, before: end
        )
    }

    /// Only for a storeless preview. A missing live read must never fall back to a snapshot.
    public static func preview(_ input: TrendsInputs, metric: MetricDescriptor, through: PkLocalDate,
                               days: Int, timeZone: TimeZone) throws -> Self {
        try validate(through: through, days: days)
        let points = input.days.compactMap { row -> CoreRead.Point? in
            guard metric.source == "my-whoop" else { return nil }
            let value: Double? = switch metric.key {
            case "hrv": row.hrvMs
            case "rhr": row.restingHrBpm
            case "recovery": row.recoveryPct
            case "strain": row.dayStrain.map { $0 / UnitFormatter.effortScaleFactor }
            case "sleep_total_min": row.sleepMinutes
            case "sleep_deep_min": row.deepMinutes
            case "sleep_rem_min": row.remMinutes
            case "sleep_efficiency": row.sleepEfficiencyPct
            case "spo2": row.spo2Pct
            case "skin_temp": row.skinTempC
            case "resp_rate": row.respRateBpm
            default: nil
            }
            return value.map { .init(day: row.dayIso, value: $0,
                                      isOpen: metric.key == "strain" ? row.strainIsOpen : row.nightIsOpen,
                                      source: metric.key == "strain" ? row.strainSource :
                                        (metric.key == "recovery" ? row.recoverySource : nil)) }
        }
        let recovery = input.days.compactMap { row in
            row.recoveryPct.map { CoreRead.Point(day: row.dayIso, value: $0) }
        }
        return Self(metric: metric, through: through, days: days, timeZone: timeZone, series: points,
                    recovery: recovery, doseDays: Set(input.doses.map { $0.logicalDay(or: .timeZone(timeZone)) }),
                    exclusions: input.leavingOut)
    }

    private static func validate(through: PkLocalDate, days: Int) throws {
        guard (1...3650).contains(days), PkLocalDate.validEpochDayRange.contains(through.epochDay),
              through.epochDay >= PkLocalDate.minEpochDay + Int64(max(days, 29)) else {
            throw CoreMetricDetail.SeriesError.invalidRange
        }
    }

    package static func load(_ query: MetricHistoryQuery) async throws -> Self {
        try validate(through: query.through, days: query.days)
        let end = query.through.description
        let start = query.through.plusDays(1 - Int64(query.days)).description
        let comparisonStart = min(start, query.through.plusDays(-Int64(GooseBaselineStats.usualRangeNights)).description)
        // Health Monitor takes the last 28 eligible readings, which can precede even the longest
        // chart. Read the stored series once and let the projection clip only the chart and means.
        let from = switch query.metric.id {
        case "my-whoop:hrv", "my-whoop:rhr", "my-whoop:resp_rate", "my-whoop:skin_temp": UsualRange.historyStart
        default: comparisonStart
        }
        let points = try await CoreMetricDetail.series(reader: query.reader, metric: query.metric,
            from: from, to: end, now: query.now, personalBaseline: query.personalBaseline)
        try Task.checkCancellation()
        let exclusionStart = min(comparisonStart, points.first?.day ?? comparisonStart)
        let excluded = try? await CoreRead.daysLeftOut(from: exclusionStart, to: end, reader: query.reader)
        let recovery = query.metric.id == "my-whoop:recovery" ? points :
            (try? await CoreRead.seriesChecked(.charge, from: start, to: end, reader: query.reader, now: query.now)) ?? []
        try Task.checkCancellation()
        return Self(metric: query.metric, through: query.through, days: query.days, timeZone: query.timeZone,
                    series: points, recovery: recovery, doseDays: query.doseDays, exclusions: excluded)
    }
}

public func metricHistory(_ query: MetricHistoryQuery) async throws -> MetricHistoryRead {
    try await MetricHistoryRead.load(query)
}
