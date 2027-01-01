import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// The nights up to one day, for the page of them all. It asks the store itself, so the page holds its last day while the user opens a
/// night and comes back. The twin of `SleepHistoryRead.kt`.
struct SleepHistoryRead: Sendable {
    /// One day of the calendar, with its night or without one.
    struct Night: Sendable, Identifiable {
        let day: PkLocalDate
        /// Minutes. Nothing for a day without a night.
        var asleep: Double?
        /// The share of what was needed, in percent.
        var performance: Double?
        /// The night is still arriving, so nothing of it is final.
        var isOpen = false
        var isImported = false
        var isBeingWorkedOut = false
        var id: PkLocalDate { day }
    }

    /// What the core says is owed, or why there is no figure.
    struct Debt: Sendable {
        /// Minutes, 0 for none.
        let owed: Double?
        let missing: GooseMissing?
        /// The nights it rests on, and the first and the last day it looks at.
        let nights: Int
        let first: PkLocalDate?
        let last: PkLocalDate?
        /// The need it is held against when that is the one for everybody.
        let defaultNeed: Double?
    }

    static let days = 90

    /// Every day of the last 90, from the oldest to the newest.
    var nights: [Night] = []
    var stages: [GooseNightStageKind: [String: Double]] = [:]
    var usual: [GooseNightStageKind: UsualRange] = [:]
    var usualPerformance: UsualRange = .tooFew(nights: 0, needed: GooseBaselineStats.usualRangeMinimum)
    /// The rest and sick days, which no average takes in.
    var leftOut: Set<String> = []
    var needed: Double?
    var debt: Debt
    /// The night of the last day, when its hours are known.
    var last: CoreRead.Night?
    /// Seconds after midnight, and how many nights with their hours there are.
    var usualBed: Int64?
    var usualUp: Int64?
    var nightsWithHours = 0
    /// How alike the last seven nights were, from 0 to 100.
    var consistency: Double?
    var recorded = 0
    var firstNight: PkLocalDate?

    static func read(through day: PkLocalDate, zone: PkZone, reader: StoreReader, now: Date) async throws -> SleepHistoryRead {
        let iso = day.description, first = day.plusDays(-Int64(days - 1)), from = first.description
        let owed = try await CoreSleepDebt.readChecked(reader: reader, now: now, day: iso)
        var read = SleepHistoryRead(debt: debt(owed))
        read.needed = owed.needMin > 0 ? owed.needMin : nil
        read.leftOut = try await CoreRead.daysLeftOut(from: from, to: iso, reader: reader)
        let asleep = Dictionary(try await CoreRead.seriesChecked(.sleepMinutes, from: from, to: iso, reader: reader, now: now).map { ($0.day, $0) },
                                uniquingKeysWith: { $1 })
        let scored = Dictionary(try await CoreRead.seriesChecked(.rest, from: from, to: iso, reader: reader, now: now).map { ($0.day, $0) },
                                uniquingKeysWith: { $1 })
        read.nights = (0..<Int64(days)).map { offset in
            let day = first.plusDays(offset), night = asleep[day.description], score = scored[day.description]
            return Night(day: day, asleep: night?.value, performance: score?.value, isOpen: night?.isOpen == true || score?.isOpen == true,
                         isImported: score?.source == .imported, isBeingWorkedOut: score?.isBeingWorkedOut == true)
        }
        let stages = try await SleepNightRead.stages(from: from, through: day, zone: zone, reader: reader)
        for kind in GooseNightStageKind.allCases {
            let values = stages[kind] ?? []
            read.usual[kind] = GooseBaselineStats.usualRange(values, before: iso, leavingOut: read.leftOut)
            read.stages[kind] = Dictionary(values.compactMap { row in row.value.map { (row.day, $0) } }, uniquingKeysWith: { $1 })
        }
        read.usualPerformance = try await UsualRange.read(.rest, before: iso, reader: reader)
        read.last = try await CoreRead.night(of: iso, reader: reader)
        let bed = try await GooseBedtime.read(on: day, zone: zone, logged: nil, planned: nil, reader: reader)
        if bed.source == .usual { read.usualBed = secondOfDay(bed.epochSec, zone) }
        let hours = try await CoreRead.nightsChecked(from: Int(first.atStartOfDay(zone)), to: Int(day.plusDays(1).atStartOfDay(zone)), reader: reader)
            .filter { $0.dayIso <= iso }
        read.nightsWithHours = hours.count
        read.usualUp = CoreBedtime.usual(hours.suffix(CoreBedtime.nights).map { secondOfDay(Int64($0.endTs), zone) })
        read.consistency = try await CoreRead.sleepRegularityChecked(day: iso, reader: reader).sri
        read.recorded = try await CoreRead.nightsRecorded(through: iso, reader: reader)
        read.firstNight = try await all(through: day, reader: reader, now: now).last?.day
        return read
    }

    /// Every night of the store up to `day`, the newest first.
    static func all(through day: PkLocalDate, reader: StoreReader, now: Date) async throws -> [Night] {
        let first = "0001-01-01", iso = day.description
        let scored = Dictionary(try await CoreRead.seriesChecked(.rest, from: first, to: iso, reader: reader, now: now).map { ($0.day, $0) },
                                uniquingKeysWith: { $1 })
        return try await CoreRead.seriesChecked(.sleepMinutes, from: first, to: iso, reader: reader, now: now)
            .sorted { $0.day > $1.day }
            .compactMap { point in
                PkLocalDate(iso: point.day).map {
                    Night(day: $0, asleep: point.value, performance: scored[point.day]?.value, isOpen: point.isOpen)
                }
            }
    }

    private static func secondOfDay(_ moment: Int64, _ zone: PkZone) -> Int64 { zone.localSeconds(atEpoch: moment) % 86_400 }

    static func debt(_ owed: CoreSleepDebt.Output) -> Debt {
        let missing: GooseMissing? = switch owed.reason {
        case .noNights: .noNights
        case .tooFewNights: .tooFewNights(have: owed.nightCount, need: SleepDebt.minimumNights)
        case .readFailed: .notLoaded
        case nil: owed.balanceMin == nil ? .notLoaded : nil
        }
        return Debt(owed: owed.balanceMin == nil ? nil : owed.isDebt && !owed.onTarget ? owed.magnitudeMin ?? 0 : 0, missing: missing,
                    nights: owed.nightCount, first: owed.firstDay.flatMap { PkLocalDate(iso: $0) }, last: owed.lastDay.flatMap { PkLocalDate(iso: $0) },
                    defaultNeed: owed.needIsDefault && owed.needMin > 0 ? owed.needMin : nil)
    }
}

/// Which of the formatter's words belongs to what the core answered about the nights. No number is made here.
extension SleepWords {
    static func shown(_ night: SleepHistoryRead.Night) -> GooseShown {
        if night.isOpen { return .missing(.settling) }
        return night.asleep.map { .value(GooseFormatter.duration(minutes: $0)) } ?? .missing(night.isBeingWorkedOut ? .beingWorkedOut : .noSleep)
    }

    /// The columns of the last `count` days and the line of what was needed, on one scale.
    static func columns(_ read: SleepHistoryRead, count: Int) -> (columns: [GooseNight], guides: [GooseGuide]) {
        let nights = read.nights.suffix(count)
        let top = max(plotMinutes, nights.compactMap(\.asleep).max() ?? 0, read.needed ?? 0)
        return (nights.map { GooseNight(day: $0.day, shown: shown($0), height: ($0.asleep ?? 0) / top) },
                read.needed.map { [GooseGuide(at: $0 / top, label: GooseFormatter.need(minutes: $0))] } ?? [])
    }

    /// The nights of the last `count` days that an average may take in.
    private static func compared(_ read: SleepHistoryRead, count: Int) -> [SleepHistoryRead.Night] {
        read.nights.suffix(count).filter { !$0.isOpen && $0.asleep != nil && !read.leftOut.contains($0.day.description) }
    }

    /// `7 nights scored, average 6h 59m`, and what the average leaves out, as under the plot of a night.
    static func summary(_ read: SleepHistoryRead, count: Int) -> [String] {
        let nights = compared(read, count: count), own = nights.filter { !$0.isImported }
        let averaged = own.isEmpty ? nights : own, stretch = MeanStretch(days: count)
        var lines: [String] = []
        if let mean = stretch.mean(averaged.compactMap(\.asleep)) {
            lines.append(GooseFormatter.nights(scored: averaged.count, average: GooseFormatter.duration(minutes: mean),
                                               imported: nights.count - averaged.count))
        } else {
            lines.append(GooseMissing.tooFewNights(have: averaged.count, need: stretch.daysNeeded).text)
        }
        let leftOut = read.nights.suffix(count).filter { $0.asleep != nil && !$0.isOpen && read.leftOut.contains($0.day.description) }.count
        if let words = GooseFormatter.restOrSickLeftOut(leftOut) { lines.append(words) }
        return lines
    }

    /// The average of one stage over the last `count` days, by the core's rule.
    static func average(_ kind: GooseNightStageKind, _ read: SleepHistoryRead, count: Int) -> GooseShown {
        let nights = Set(compared(read, count: count).map(\.day.description))
        let values = (read.stages[kind] ?? [:]).filter { nights.contains($0.key) }.map(\.value), stretch = MeanStretch(days: count)
        return stretch.mean(values).map { .value(GooseFormatter.duration(minutes: $0)) }
            ?? .missing(.tooFewNights(have: values.count, need: stretch.daysNeeded))
    }

    static func averagePerformance(_ read: SleepHistoryRead, count: Int) -> GooseShown {
        let values = compared(read, count: count).compactMap(\.performance), stretch = MeanStretch(days: count)
        return stretch.mean(values).map { .value(GooseFormatter.percent($0)) } ?? .missing(.tooFewNights(have: values.count, need: stretch.daysNeeded))
    }

    static func usual(_ range: UsualRange?, _ words: (Double, Double) -> GooseReadout) -> String {
        switch range {
        case .range(let low, let high, _): GooseFormatter.usual(words(max(0, low), high), difference: nil)
        case .tooFew(let nights, let needed): GooseMissing.tooFewNights(have: nights, need: needed).text
        case nil: GooseMissing.notLoaded.text
        }
    }

    static func debt(_ debt: SleepHistoryRead.Debt) -> GooseShown {
        debt.owed.map { .value(GooseFormatter.duration(minutes: $0)) } ?? .missing(debt.missing ?? .notLoaded)
    }

    /// The nights the debt rests on: `12 nights, 9 to 22 Dec`. Nothing without a figure.
    static func debtNights(_ debt: SleepHistoryRead.Debt, today: PkLocalDate) -> String? {
        guard debt.owed != nil, let first = debt.first, let last = debt.last else { return nil }
        return GooseFormatter.nightsAmong(debt.nights, first: first, last: last, today: today)
    }
}
