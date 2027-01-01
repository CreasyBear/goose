import Foundation
import WhoopStore

extension FoodLog {
    /// The seven days of the Food page's week strip, oldest first (`DC-OWN-140`, `DC-OWN-141`).
    /// The strip ends today while the shown day lies within the last seven days, else on the shown day,
    /// so tapping a day of the strip never moves the strip.
    public static func weekDays(shown: String, today: String, calendar: Calendar = HostTimeZone.calendar) -> [String] {
        guard let shownDate = HostTimeZone.noon(forDayKey: shown, calendar: calendar), let todayDate = HostTimeZone.noon(forDayKey: today, calendar: calendar) else { return [] }
        let span = FoodScore.window - 1
        let weekStart = calendar.date(byAdding: .day, value: -span, to: todayDate) ?? todayDate
        let last = shownDate >= weekStart && shownDate <= todayDate ? todayDate : shownDate
        return rollingDays(endingOn: last, calendar: calendar)
    }

    private static func rollingDays(endingOn last: Date, calendar: Calendar) -> [String] {
        (0..<FoodScore.window).reversed().compactMap { calendar.date(byAdding: .day, value: -$0, to: last) }
            .map { isoDay(for: $0, calendar: calendar) }
    }

    /// Monday-first seven-day calendar week containing `anchor`, oldest first (`DC-P3FBW-111`).
    public static func calendarWeekDays(anchor: String, calendar: Calendar = HostTimeZone.calendar) -> [String] {
        var mondayCal = calendar
        mondayCal.firstWeekday = 2
        guard let anchorDate = HostTimeZone.noon(forDayKey: anchor, calendar: mondayCal) else { return [] }
        let weekday = mondayCal.component(.weekday, from: anchorDate)
        let offsetFromMonday = (weekday + 5) % 7
        guard let monday = mondayCal.date(byAdding: .day, value: -offsetFromMonday, to: anchorDate) else { return [] }
        return (0..<FoodScore.window).compactMap { mondayCal.date(byAdding: .day, value: $0, to: monday) }
            .map { isoDay(for: $0, calendar: mondayCal) }
    }

    /// Food Week uses the selected Journal date as its end date (FOOD-041). Highlighting a
    /// column within that range is separate from choosing a new range or using the Day strip.
    public static func weekWindow(
        shown: String,
        today: String,
        calendarWeek: Bool,
        calendar: Calendar = HostTimeZone.calendar
    ) -> [String] {
        let anchor = min(shown, today)
        if calendarWeek { return calendarWeekDays(anchor: anchor, calendar: calendar) }
        guard let last = HostTimeZone.noon(forDayKey: anchor, calendar: calendar) else { return [] }
        return rollingDays(endingOn: last, calendar: calendar)
    }

    /// Evaluates 7 dated intake/burn/target rows, keeping unlogged days as `nil` (never `0.0`) while preserving
    /// confirmed zero-intake days (`0.0`), and computing `measuredDays` + `meanKcal` strictly over logged days (`DC-P3FBW-111`).
    public struct WeekSeriesEvaluation: Equatable, Sendable {
        public let days: [String]
        public let kcal: [Double?]
        public let burnKcal: [Double?]
        public let targetsKcal: [Double?]
        public let complete: [Bool]
        public let measuredDays: Int32
        public let meanKcal: Double?

        public init(
            days: [String],
            kcal: [Double?],
            burnKcal: [Double?],
            targetsKcal: [Double?],
            complete: [Bool],
            measuredDays: Int32,
            meanKcal: Double?
        ) {
            self.days = days
            self.kcal = kcal
            self.burnKcal = burnKcal
            self.targetsKcal = targetsKcal
            self.complete = complete
            self.measuredDays = measuredDays
            self.meanKcal = meanKcal
        }
    }

    public static func evaluateWeekSeries(
        days: [String],
        intakeByDay: [String: Double],
        burnByDay: [String: Double],
        targetsByDay: [String: Double],
        completeDays: Set<String>
    ) -> WeekSeriesEvaluation {
        let kcalSeries: [Double?] = days.map { day in
            guard let v = intakeByDay[day], v.isFinite, v >= 0 else { return nil }
            return v
        }
        let burnSeries: [Double?] = days.map { day in
            guard let v = burnByDay[day], v.isFinite, v > 0 else { return nil }
            return v
        }
        let targetSeries: [Double?] = days.map { day in
            guard let v = targetsByDay[day], v.isFinite, v > 0 else { return nil }
            return v
        }
        let completeSeries = days.map { completeDays.contains($0) }
        let logged = kcalSeries.compactMap { $0 }
        let mean: Double? = logged.isEmpty ? nil : logged.reduce(0, +) / Double(logged.count)
        return WeekSeriesEvaluation(
            days: days,
            kcal: kcalSeries,
            burnKcal: burnSeries,
            targetsKcal: targetSeries,
            complete: completeSeries,
            measuredDays: Int32(logged.count),
            meanKcal: mean
        )
    }

    private static func isoDay(for date: Date, calendar: Calendar) -> String {
        let comps = calendar.dateComponents([.year, .month, .day], from: date)
        guard let y = comps.year, let m = comps.month, let d = comps.day else {
            return StoreReader.localDayKey(date)
        }
        return String(format: "%04d-%02d-%02d", y, m, d)
    }
}
