import Foundation
import StrandAnalytics
import WhoopStore

/// The one sleep-debt ledger of both phones: the last 14 nights of the calendar against the wearer's need
/// (`SleepDebt.ledger`), naps credited, edited nights applied. Every line a page shows arrives worded.
public enum CoreSleepDebt {
    public static let windowDays = 120

    /// The ledger's balance as of the end of [day] (negative = debt), the figure the headline would have shown then.
    public struct DayBalance: Encodable, Equatable {
        public var day: String
        public var balanceMin: Double
        /// The sleep need (minutes) that applied to [day], the one its balance was measured against.
        public var needMin: Double
        /// The counted nights and per-night shortfalls the ledger held at the end of [day].
        public var nightCount: Int
        public var deltas: [Double]
    }

    /// Why there is no balance.
    public enum Reason: String, Encodable, Sendable { case noNights, tooFewNights, readFailed }

    public struct Output: Encodable {
        /// The nights the figure rests on.
        public var nightCount: Int
        /// nil when there is no figure; `reason` says why.
        public var balanceMin: Double?
        public var needMin: Double
        public var magnitudeMin: Double?
        public var isDebt: Bool
        public var onTarget: Bool
        public var deltas: [Double]
        public var headline: String
        public var tag: String
        public var read: String
        public var balanceText: String
        public var needText: String
        /// "positive", "warning" or "critical" (`debtBalanceColor`), "neutral" when there is no figure.
        public var tone: String
        /// One entry per day of the calendar that has a figure, oldest first; the last equals `balanceMin`.
        public var balanceByDay: [DayBalance]
        public var reason: Reason? = nil
        /// The first and the last night the ledger looks at ("yyyy-MM-dd"), and how many between them have no data.
        public var firstDay: String? = nil, lastDay: String? = nil
        public var nightsWithoutData: Int = 0
        /// `needMin` is the need for everybody and not this wearer's own: too few nights are known (SLEEP-032).
        public var needIsDefault: Bool = false
    }

    /// `readChecked`, for a caller that cannot throw. A failed read has the reason `readFailed` and no figure.
    public static func read(reader: StoreReader, now: Date = Date(), historyFrom: String? = nil) async -> Output {
        if let read = try? await readChecked(reader: reader, now: now, historyFrom: historyFrom) { return read }
        let need = AnalyticsEngine.Rest.Inputs.coldStart.needHours * 60
        var output = Self.output(SleepDebtLedger(balanceMin: nil, nights: [], needMin: need), needIsDefault: true)
        output.reason = .readFailed
        output.headline = String(localized: "Not loaded")
        output.read = String(localized: "Your sleep could not be read, so there is no debt to show.")
        return output
    }

    /// The ledger as of `day`, or as of now. Throws when the nights could not be read.
    ///
    /// [historyFrom] ("yyyy-MM-dd") widens the per-day `balanceByDay` series back to that day when it is older than
    /// the 120-day window; the headline ledger itself is the same either way.
    public static func readChecked(reader: StoreReader, now: Date = Date(), historyFrom: String? = nil,
                                   day asked: String? = nil) async throws -> Output {
        let nowTs = Int(now.timeIntervalSince1970)
        let windowFrom = HealthspanWindow.dayKey(StoreReader.localDayKey(now), plus: -windowDays)
        let askedFrom = asked.map { HealthspanWindow.dayKey($0, plus: -windowDays) } ?? windowFrom
        let from = min(windowFrom, historyFrom ?? windowFrom, askedFrom)
        let fromTs = (HostTimeZone.startOfDayEpoch(forDayKey: from) ?? nowTs - windowDays * 86_400) - 2 * 86_400
        let to = StoreReader.localDayKey(now.addingTimeInterval(86_400))
        let sessions = try await reader.allSleepSessionsChecked(from: fromTs, to: nowTs + 86_400)
        let days = StoreReader.applyingEditedSleepSessions(sessions, to: StoreReader.mergeDaily(
            imported: try await reader.unionDailyMetricsChecked(from: from, to: to),
            computed: try await reader.unionComputedDailyMetricsChecked(from: from, to: to),
            userEditedDays: StoreReader.userEditedDays(sessions)), unread: try await reader.unreadPartsOfEditedNights(sessions))
        let habitual = try await reader.habitualMidsleepSecChecked(from: nowTs - 4000 * 86_400, to: nowTs + 86_400,
                                                                   offsetSec: HostTimeZone.offsetSec(forEpoch: nowTs))
        // What the day's naps add to its night, each minute once.
        let blocksByDay = SleepNight.days(sessions).filter { !$0.isEmpty }.map { blocks in
            (blocks: blocks, main: SleepNight.mainGroup(blocks, offsetSec: HostTimeZone.offsetSec(forEpoch: blocks[0].endTs),
                                                        habitualMidsleepSec: habitual))
        }
        let nights = blocksByDay.flatMap { $0.main }
        var naps: [String: Double] = [:]
        for day in blocksByDay {
            naps[StoreReader.sleepEndDayKey(day.blocks[0].endTs)] =
                SleepNight.naps(day.blocks, mainGroup: day.main, nights: nights).reduce(0) { $0 + $1.countedMinutes }
        }
        let series = days.map { (day: $0.day, totalSleepMin: SleepDebt.creditedSleepMin(mainSleepMin: $0.totalSleepMin,
                                                                                         napSleepMin: naps[$0.day] ?? 0)) }
        // Today by the app's day, or the day of a night that ended before 04:00.
        let newest = series.last { $0.totalSleepMin != nil && $0.day <= StoreReader.localDayKey(now) }?.day ?? ""
        let through = asked ?? max(LogicalDay.key(now), newest)
        let shown = series.filter { $0.day <= through }

        // The newest night's stored need (AI-34), the one its Rest was scored with and the iPhone's Sleep
        // screen measures the ledger against (`SleepModel.currentNeedMin`).
        let traits = try await reader.restTraitsChecked(from: from, to: to)
        let needDay = shown.last?.day ?? through
        let learnedFrom = HealthspanWindow.dayKey(needDay, plus: -AnalyticsEngine.Rest.needWindowDays)
        let learned = shown.filter { $0.totalSleepMin != nil && learnedFrom <= $0.day && $0.day < needDay }.count
        let need = traits.inputs(forDay: needDay)
        let ledger = SleepDebt.ledger(series: shown, needHours: need.needHours, through: through)
        return output(ledger, balanceByDay: balancesByDay(series: shown, through: through) { day in
            day == through ? need.needHours : traits.inputs(forDay: day).needHours
        }, needIsDefault: learned < AnalyticsEngine.Rest.minNeedNights
            || !traits.needMinByDay.keys.contains { $0 <= needDay })
    }

    /// The same ledger as of each day of the calendar, with that day's own need, so day N's balance is what the ledger
    /// said at the end of N. A day it had no figure for is left out.
    public static func balancesByDay(series: [(day: String, totalSleepMin: Double?)], through lastDay: String? = nil,
                                     needHoursForDay: (String) -> Double) -> [DayBalance] {
        var rows: [Int: (day: String, totalSleepMin: Double?)] = [:]
        for row in series {
            if let day = ChargeProvenanceKeys.isoEpochDay(row.day) { rows[day] = row }
        }
        guard let first = rows.keys.min(),
              let last = lastDay.flatMap({ ChargeProvenanceKeys.isoEpochDay($0) }) ?? rows.keys.max(), first <= last
        else { return [] }
        return (first...last).compactMap { epoch -> DayBalance? in
            let day = ChargeProvenanceKeys.isoDay(fromEpochDay: epoch)
            let window = (epoch - SleepDebt.defaultWindowNights + 1...epoch).compactMap { rows[$0] }
            let l = SleepDebt.ledger(series: window, needHours: needHoursForDay(day), through: day)
            return l.balanceMin.map { DayBalance(day: day, balanceMin: $0, needMin: l.needMin, nightCount: l.nightCount,
                                                 deltas: l.nights.map(\.deltaMin)) }
        }
    }

    /// The card's wording and colour.
    public static func output(_ ledger: SleepDebtLedger, balanceByDay: [DayBalance] = [],
                              needIsDefault: Bool = false) -> Output {
        let nights = ledger.nightCount, window = nights + ledger.nightsWithoutData
        var output = Output(nightCount: nights, balanceMin: ledger.balanceMin, needMin: ledger.needMin,
                            magnitudeMin: ledger.magnitudeMin, isDebt: ledger.isDebt, onTarget: false,
                            deltas: ledger.nights.map(\.deltaMin), headline: "", tag: "", read: "", balanceText: "—",
                            needText: duration(ledger.needMin), tone: "neutral", balanceByDay: balanceByDay,
                            firstDay: ledger.firstDay, lastDay: ledger.lastDay,
                            nightsWithoutData: ledger.nightsWithoutData, needIsDefault: needIsDefault)
        guard let balance = ledger.balanceMin, let magnitude = ledger.magnitudeMin else {
            if nights == 0 {
                output.reason = .noNights
                output.headline = String(localized: "No nights yet")
                output.read = String(localized: "There is no sleep in the last \(max(window, SleepDebt.defaultWindowNights)) nights, so there is no debt to show.")
            } else {
                output.reason = .tooFewNights
                output.headline = String(localized: "Too few nights")
                output.read = String(localized: "A sleep debt needs \(SleepDebt.minimumNights) nights with data. The last \(window) have \(nights).")
            }
            return output
        }
        let span = ledger.nightsWithoutData == 0 ? String(localized: "the last \(nights) nights")
            : String(localized: "the \(nights) nights with data in the last \(window)")
        output.onTarget = magnitude < SleepDebt.onTargetBandMin
        output.balanceText = signed(balance)
        if output.onTarget || !ledger.isDebt {
            output.tone = "positive"
            output.tag = String(localized: "balanced")
            output.read = String(localized: "You've effectively met your current sleep need across \(span).")
        } else {
            output.tone = magnitude < 180 ? "warning" : "critical"
            output.tag = String(localized: "sleep debt")
            output.read = String(localized: "Sleep about \(duration(magnitude)) more than your need tonight and this debt is gone. It rests on \(span). Short nights from longer ago count for less than recent ones.")
        }
        output.headline = output.onTarget ? String(localized: "On target") : "≈\(duration(magnitude))"
        return output
    }

    /// `debtSigned`: "+1h 20m", "−2h 10m", "0m".
    public static func signed(_ minutes: Double) -> String {
        if abs(minutes) < 1 { return String(localized: "0m") }
        return "\(minutes >= 0 ? "+" : "−")\(duration(abs(minutes)))"
    }

    /// `durationText`: "Xm" or "Yh Zm".
    public static func duration(_ minutes: Double) -> String {
        let m = max(0, Int(minutes.rounded()))
        if m < 60 { return String(localized: "\(m)m") }
        return String(localized: "\(m / 60)h \(m % 60)m")
    }
}
