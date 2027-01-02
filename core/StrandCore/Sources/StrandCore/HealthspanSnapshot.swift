import Foundation
import StrandAnalytics

public protocol HealthspanSeriesReading: Sendable {
    func healthspanSeries(key: String, days: Int?) async -> [(day: String, value: Double)]
}

public struct HealthspanWeek: Sendable {
    public let day: String
    public let inputs: HealthspanEngine.Inputs
    public let recentInputs: HealthspanEngine.Inputs?
    public let result: HealthspanEngine.Result
    public let pace: Double?
    public let coveredDays: Int
    public let vo2Source: HealthspanVO2.Source?
    public var counts: [HealthspanEngine.Component: Int] = [:]
    public var vo2Day: String? = nil
    public var bodyFatDay: String? = nil
    public var vo2Floor: Double? = nil

    public var isProvisional: Bool { coveredDays < HealthspanWindow.ageWindowDays }

    public func basis(_ c: HealthspanEngine.Component, today: String) -> HealthspanBasis.Line? {
        HealthspanBasis.line(c, count: counts[c], coveredDays: coveredDays, vo2Source: vo2Source,
                             latestDay: c == .vo2max ? vo2Day : c == .leanMass ? bodyFatDay : nil,
                             weekEnd: min(HealthspanWindow.dayKey(day, plus: 6), today))
    }

    public var recentResult: HealthspanEngine.Result? { recentInputs.flatMap(HealthspanEngine.compute) }
    public var levers: [HealthspanEngine.Lever] { HealthspanEngine.levers(inputs) }
}

public struct HealthspanSnapshot: Sendable {
    public let weeks: [HealthspanWeek]
    public var today: String = StoreReader.localDayKey(Date())
    public var latest: HealthspanWeek { weeks[weeks.count - 1] }

    public static func weekInputs(_ series: [HealthspanEngine.Component: [String: Double]], day: String, age: Int,
                                  sex: HealthspanEngine.Sex) -> HealthspanEngine.Inputs? {
        var x = HealthspanEngine.Inputs(age: Double(age), sex: sex)
        var any = false
        for c in HealthspanEngine.Component.allCases {
            let v = series[c]?[day]
            x.set(c, v)
            any = any || v != nil
        }
        return any ? x : nil
    }

    @MainActor
    public static func latestInputs(repo: any HealthspanSeriesReading, age: Int, sex: HealthspanEngine.Sex) async -> HealthspanEngine.Inputs? {
        guard let newest = await repo.healthspanSeries(key: DailyAnalysis.healthspanAgeKey, days: nil)
            .map(\.day).max() else { return nil }
        let daysBack = HealthspanSnapshot.date(newest).map { Int(Date().timeIntervalSince($0) / 86_400) } ?? 0
        var window: [HealthspanEngine.Component: [String: Double]] = [:]
        for c in HealthspanEngine.Component.allCases {
            window[c] = Dictionary(await repo.healthspanSeries(key: DailyAnalysis.healthspanInputKey(c), days: daysBack + 7).map { ($0.day, $0.value) },
                                   uniquingKeysWith: { _, b in b })
        }
        if let x = weekInputs(window, day: newest, age: age, sex: sex), HealthspanEngine.compute(x) != nil { return x }
        return await load(repo: repo, age: age, sex: sex)?.latest.inputs
    }

    @MainActor
    public static func load(repo: any HealthspanSeriesReading, age: Int, sex: HealthspanEngine.Sex) async -> HealthspanSnapshot? {
        func byDay(_ key: String) async -> [String: Double] {
            Dictionary(await repo.healthspanSeries(key: key, days: nil).map { ($0.day, $0.value) },
                       uniquingKeysWith: { _, b in b })
        }
        let days = await repo.healthspanSeries(key: DailyAnalysis.healthspanAgeKey, days: nil).map(\.day)
        var window: [HealthspanEngine.Component: [String: Double]] = [:]
        var recent: [HealthspanEngine.Component: [String: Double]] = [:]
        for c in HealthspanEngine.Component.allCases {
            window[c] = await byDay(DailyAnalysis.healthspanInputKey(c))
            recent[c] = await byDay(DailyAnalysis.healthspanRecentInputKey(c))
        }
        let paces = await byDay(DailyAnalysis.healthspanPaceKey)
        let covered = await byDay(DailyAnalysis.healthspanCoveredDaysKey)
        let vo2Sources = await byDay(DailyAnalysis.healthspanVO2SourceKey)
        let vo2Days = await byDay(DailyAnalysis.healthspanVO2DayKey)
        let bodyFatDays = await byDay(DailyAnalysis.healthspanBodyFatDayKey)
        let vo2Floors = await byDay(DailyAnalysis.healthspanVO2FloorKey)
        var counts: [HealthspanEngine.Component: [String: Double]] = [:]
        for c in HealthspanEngine.Component.allCases {
            counts[c] = await byDay(DailyAnalysis.healthspanCountKey(c))
        }
        func inputs(_ series: [HealthspanEngine.Component: [String: Double]], _ day: String) -> HealthspanEngine.Inputs? {
            weekInputs(series, day: day, age: age, sex: sex)
        }
        let weeks = days.compactMap { day -> HealthspanWeek? in
            guard let x = inputs(window, day), let result = HealthspanEngine.compute(x) else { return nil }
            return HealthspanWeek(day: day, inputs: x, recentInputs: inputs(recent, day), result: result,
                                  pace: paces[day], coveredDays: Int(covered[day] ?? 0),
                                  vo2Source: vo2Sources[day].flatMap { HealthspanVO2.Source(rawValue: Int($0)) },
                                  counts: counts.compactMapValues { $0[day].map { Int($0) } },
                                  vo2Day: vo2Days[day].flatMap { HealthspanBasis.dayKey(number: $0) },
                                  bodyFatDay: bodyFatDays[day].flatMap { HealthspanBasis.dayKey(number: $0) },
                                  vo2Floor: vo2Floors[day])
        }
        return weeks.isEmpty ? nil : HealthspanSnapshot(weeks: weeks)
    }

    @MainActor
    public static func gap(repo: any HealthspanSeriesReading) async -> HealthspanWindow.Gap? {
        guard let nights = await repo.healthspanSeries(key: DailyAnalysis.healthspanGapNightsKey, days: 14).max(by: { $0.day < $1.day }) else { return nil }
        let mask = await repo.healthspanSeries(key: DailyAnalysis.healthspanGapMissingKey, days: 14)
            .first { $0.day == nights.day }?.value ?? 0
        return HealthspanWindow.Gap(nights: Int(nights.value), missingMask: mask)
    }

    /// A stored day key as a local-midnight `Date` (DST-safe via `HostTimeZone`).
    public static func date(_ day: String) -> Date? {
        HostTimeZone.startOfDayEpoch(forDayKey: day).map { Date(timeIntervalSince1970: TimeInterval($0)) }
    }
}
