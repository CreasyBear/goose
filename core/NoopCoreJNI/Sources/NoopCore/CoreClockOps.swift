import Foundation
import StrandCore
import WhoopStore

/// The clock's operations, behind `CoreCall`: which day it is, which day a moment is on, when a day begins and ends, and which
/// moment a time on a day is. A page asks once for all its rows and compares numbers after that. No host works a day out.
///
/// `clock.answer`, about the clock of a strap, is another matter (`CoreDataOps`).
enum CoreClockOps {
    static let ops: Set<String> = ["clock.note", "clock.today", "clock.days", "clock.ranges", "clock.moment"]

    private struct AskNow: Decodable {
        /// Left out for the time it is.
        let now: Int?
    }

    private struct AskDays: Decodable {
        let moments: [Int]
        /// Where each happened, in seconds east of UTC, for records that say so. Null, or left out, for those that do not.
        let offsets: [Int?]?
    }

    private struct AskRanges: Decodable {
        /// The first and the last day, both included.
        let from: String, to: String
    }

    private struct AskMoment: Decodable {
        let day: String
        /// Seconds after midnight. Before 04:00 it is the morning after `day`.
        let clock: Int
    }

    private struct Refused: Encodable { let error: String; var field: String? }
    private struct Noted: Encodable { let ok: Bool, zoneId: String, offsetSec: Int, stays: Int }
    private struct IsToday: Encodable {
        let day: String, turnsAt: Int, lastNight: String, nightBefore: String, tonight: String, zoneId: String, offsetSec: Int
    }
    private struct Days: Encodable { let days: [String] }
    private struct Ranges: Encodable {
        struct Day: Encodable { let day: String, ranges: [[Int]] }
        let days: [Day]
    }
    private struct Moment: Encodable {
        /// `once`, `twice` or `never`.
        let answer: String
        /// The moment. With `twice` the earlier one, with `never` the one at which the clock jumped over the time.
        let at: Int
        /// With `twice`: the later one.
        var again: Int?
    }

    /// Twenty years. More is a mistake of the caller.
    private static let mostDays = 7_320

    static func run(_ op: String, json: String, store: WhoopStore?, snapshot: GooseClock.Snapshot) async -> String {
        let data = Data(json.utf8), decoder = JSONDecoder(), clock = Int(clamping: snapshot.epochSeconds)
        guard let store else { return refuse("noStore") }
        do {
            switch op {
            case "clock.note":
                let now = try decoder.decode(AskNow.self, from: data).now ?? clock, zone = ZoneRules.phone(at: now)
                guard let history = try? await ZoneHistory.note(zone, seenAt: now, in: store) else { return refuse("notSaved") }
                HostTimeZone.use(history)
                return CoreRead.json(Noted(ok: true, zoneId: zone.id, offsetSec: zone.offset(at: now), stays: history.stays.count))
            case "clock.today":
                let now = try decoder.decode(AskNow.self, from: data).now ?? clock
                guard let places = try? await places(store, now: clock) else { return refuse("notRead") }
                let today = Today(at: now, in: places)
                return CoreRead.json(IsToday(day: today.day.iso, turnsAt: today.turnsAt, lastNight: today.lastNight.wakeDate.iso,
                                             nightBefore: today.nightBefore.wakeDate.iso, tonight: today.tonight.wakeDate.iso,
                                             zoneId: today.zoneId, offsetSec: today.offsetSec))
            case "clock.days":
                let asked = try decoder.decode(AskDays.self, from: data)
                let offsets = asked.offsets ?? asked.moments.map { _ in nil }
                guard offsets.count == asked.moments.count else { return refuse("invalidRequest", "offsets") }
                guard let places = try? await places(store, now: clock) else { return refuse("notRead") }
                return CoreRead.json(Days(days: zip(asked.moments, offsets).map { moment, offset in
                    GooseDay(of: moment, offset: offset ?? places.offset(at: moment)).iso
                }))
            case "clock.ranges":
                let asked = try decoder.decode(AskRanges.self, from: data)
                guard let from = GooseDay(iso: asked.from), let to = GooseDay(iso: asked.to), from <= to,
                      from.date.days(to: to.date) < mostDays else { return refuse("invalidRequest", "from") }
                guard let places = try? await places(store, now: clock) else { return refuse("notRead") }
                let days = (0...from.date.days(to: to.date)).compactMap { from.date.addingDays($0).flatMap(GooseDay.init(_:)) }
                return CoreRead.json(Ranges(days: days.map { day in
                    Ranges.Day(day: day.iso, ranges: day.ranges(in: places).map { [$0.lowerBound, $0.upperBound] })
                }))
            case "clock.moment":
                let asked = try decoder.decode(AskMoment.self, from: data)
                guard let day = GooseDay(iso: asked.day) else { return refuse("invalidRequest", "day") }
                guard (0..<86_400).contains(asked.clock) else { return refuse("invalidRequest", "clock") }
                guard let places = try? await places(store, now: clock) else { return refuse("notRead") }
                switch day.moment(clock: asked.clock, in: places) {
                case .once(let at): return CoreRead.json(Moment(answer: "once", at: at))
                case .twice(let first, let second): return CoreRead.json(Moment(answer: "twice", at: first, again: second))
                case .never(let jumpedAt): return CoreRead.json(Moment(answer: "never", at: jumpedAt))
                }
            default:
                return refuse("unknownOp")
            }
        } catch {
            return refuse("invalidRequest")
        }
    }

    /// The list of the store. Before the first note, the zone the phone is in holds for all time, as it did before there was a list.
    private static func places(_ store: WhoopStore, now: Int) async throws -> ZoneHistory {
        try await ZoneHistory.read(store) ?? ZoneHistory(phone: .phone(at: now), now: now)
    }

    private static func refuse(_ error: String, _ field: String? = nil) -> String {
        CoreRead.json(Refused(error: error, field: field))
    }
}
